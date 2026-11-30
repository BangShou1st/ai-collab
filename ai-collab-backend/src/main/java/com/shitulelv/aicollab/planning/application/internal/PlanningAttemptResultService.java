package com.shitulelv.aicollab.planning.application.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shitulelv.aicollab.common.retrieval.EvidenceRef;
import com.shitulelv.aicollab.common.retrieval.SeedEvidenceInput;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.planning.api.internal.PlanningAttemptResultRequest;
import com.shitulelv.aicollab.planning.api.internal.PlanningSkeletonRequest;
import com.shitulelv.aicollab.planning.application.GenerationOutcomeDecider;
import com.shitulelv.aicollab.planning.application.GenerationResult;
import com.shitulelv.aicollab.planning.application.TaskPlanContextAssembler;
import com.shitulelv.aicollab.planning.application.TaskPlanRepairPatchApplier;
import com.shitulelv.aicollab.planning.application.TaskPlanRepairPatchParser;
import com.shitulelv.aicollab.planning.application.TaskPlanVersionCommitService;
import com.shitulelv.aicollab.planning.domain.PlanSource;
import com.shitulelv.aicollab.planning.domain.ReflectIssue;
import com.shitulelv.aicollab.planning.domain.ReflectIssueSeverity;
import com.shitulelv.aicollab.planning.domain.RepairScope;
import com.shitulelv.aicollab.planning.domain.StructuredValidationIssue;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraft;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftNormalizer;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftValidator;
import com.shitulelv.aicollab.planning.domain.TaskPlanRepairPatch;
import com.shitulelv.aicollab.planning.domain.TaskPlanStatus;
import com.shitulelv.aicollab.planning.domain.TaskPlanVersionSource;
import com.shitulelv.aicollab.planning.domain.ValidationAssessment;
import com.shitulelv.aicollab.planning.domain.ValidationContext;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRecord;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanVersionRecord;
import com.shitulelv.aicollab.retrieval.application.EvidenceVerificationService;
import com.shitulelv.aicollab.retrieval.query.DocumentFilterCriteria;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * P5 规划结果终检与落库（契约 §7、§8）。
 *
 * <p>模型输出不是事实：来源先按数据库重验，草稿再经 Java Validator / 业务规则终检；通过后
 * 才在单个事务里写版本。任何失败都不留下半成品版本。</p>
 */
@Service
public class PlanningAttemptResultService {

    private static final int MAX_SOURCES = 12;
    private static final int MAX_VISIBLE_DOCUMENTS = 5_000;

    private final TaskPlanRepository plans;
    private final PlanningAttemptRepository attempts;
    private final PlanningAttemptInternalService internal;
    private final EvidenceVerificationService evidence;
    private final DocumentRepository documents;
    private final TaskPlanDraftValidator validator;
    private final TaskPlanDraftNormalizer normalizer;
    private final GenerationOutcomeDecider outcomes;
    private final TaskPlanVersionCommitService commits;
    private final TaskPlanContextAssembler contexts;
    private final TaskPlanRepairPatchParser patchParser;
    private final TaskPlanRepairPatchApplier patchApplier;
    private final ObjectMapper json;

    public PlanningAttemptResultService(TaskPlanRepository plans,
            PlanningAttemptRepository attempts, PlanningAttemptInternalService internal,
            EvidenceVerificationService evidence, DocumentRepository documents,
            TaskPlanDraftValidator validator, TaskPlanDraftNormalizer normalizer,
            GenerationOutcomeDecider outcomes, TaskPlanVersionCommitService commits,
            TaskPlanContextAssembler contexts,
            TaskPlanRepairPatchParser patchParser, TaskPlanRepairPatchApplier patchApplier,
            ObjectMapper json) {
        this.plans = plans;
        this.attempts = attempts;
        this.internal = internal;
        this.evidence = evidence;
        this.documents = documents;
        this.validator = validator;
        this.normalizer = normalizer;
        this.outcomes = outcomes;
        this.commits = commits;
        this.contexts = contexts;
        this.patchParser = patchParser;
        this.patchApplier = patchApplier;
        this.json = json;
    }

    @Transactional
    public Map<String, Object> accept(UUID projectId, UUID planId, UUID attemptId,
            long epoch, String workerId, PlanningAttemptResultRequest request) {
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        if ("SUCCESS".equals(attempt.status())) {
            return acceptedReplay(attempt);
        }
        requireWritable(plan, attempt, epoch, workerId);
        String expectedMode = modeOf(attempt.stage());
        if (request.mode() == null || !expectedMode.equals(request.mode())) {
            throw new PlanningResultRejectedException("PLANNING_MODE_MISMATCH", List.of());
        }
        if (request.schemaVersion() == null || request.schemaVersion() != 1) {
            throw new PlanningResultRejectedException("PLANNING_SCHEMA_VERSION_UNSUPPORTED", List.of());
        }
        String resultHash = resultHash(request);
        Map<String, Object> response = switch (expectedMode) {
            case "PARTIAL_REPAIR" -> commitPartial(projectId, plan, attempt, request, resultHash);
            case "RETRY_DETAIL" -> commitDetailRetry(projectId, plan, attempt, request, resultHash);
            default -> commitFull(projectId, plan, attempt, request, resultHash);
        };
        appendResultDiagnostic(planId, attemptId, request);
        return response;
    }

    /**
     * 骨架阶段提前落版本：细节失败时 latest_version 保持 AI_SKELETON，retry-detail 可沿用同一
     * 任务身份继续。重复回调返回同一版本，不再写第二份。
     */
    @Transactional
    public Map<String, Object> acceptSkeleton(UUID projectId, UUID planId,
            UUID attemptId, PlanningSkeletonRequest request) {
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        if (attempt.skeletonVersionId() != null) {
            return skeletonReplay(attempt.skeletonVersionId());
        }
        if (request.epoch() == null || request.workerId() == null) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        requireWritable(plan, attempt, request.epoch(), request.workerId());
        if (!"SKELETON".equals(attempt.stage())) {
            throw new PlanningResultRejectedException("PLANNING_SKELETON_STAGE_INVALID", List.of());
        }
        if (request.skeleton() == null || !request.skeleton().isObject()) {
            throw new PlanningResultRejectedException("PLAN_SKELETON_SHAPE_INVALID", List.of());
        }
        TaskPlanDraft skeleton = normalize(parseDraft(request.skeleton(), List.of()),
                "PLAN_SKELETON_SHAPE_INVALID");
        ValidationAssessment assessment = validator.assess(plans.validationContext(plan),
                skeleton, TaskPlanDraftValidator.ValidationMode.AI_SKELETON, false);
        rejectHard(assessment);
        TaskPlanVersionRecord version = commits.commitGenerated(plan, plan.generationSeq(),
                attempt.id(), plan.status(), skeleton, TaskPlanVersionSource.AI_SKELETON,
                assessment, TaskPlanStatus.DETAIL_GENERATING, "PLAN_SKELETON_GENERATED",
                plan.createdBy(), null);
        if (version == null) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        attempts.setSkeletonVersion(planId, attemptId, version.id());
        return skeletonReplay(version.id());
    }

    private Map<String, Object> commitFull(UUID projectId, TaskPlanRecord plan,
            PlanningAttemptRecord attempt, PlanningAttemptResultRequest request, String resultHash) {
        if (request.draft() == null || !request.draft().isObject()
                || (attempt.skeletonVersionId() == null
                    && (request.skeleton() == null || !request.skeleton().isObject()))) {
            throw new PlanningResultRejectedException("PLANNING_DRAFT_REQUIRED", List.of());
        }
        List<PlanSource> sources = verifyAndCanonicalizeSources(
                projectId, plan.createdBy(), request.sources());
        TaskPlanDraft draft = normalize(parseDraft(request.draft(), sources),
                "PLAN_DRAFT_SHAPE_INVALID");
        ValidationContext context = plans.validationContext(plan);
        ValidationAssessment assessment = validator.assess(
                context, draft, TaskPlanDraftValidator.ValidationMode.COMPLETE, true);
        rejectHard(assessment);
        List<ReflectIssue> reflectIssues = parseReflectIssues(request.issues());
        TaskPlanStatus finalStatus = finalStatus(assessment, reflectIssues);

        TaskPlanVersionRecord skeletonVersion;
        TaskPlanRecord afterSkeleton;
        if (attempt.skeletonVersionId() != null) {
            skeletonVersion = plans.requireVersion(projectId, plan.id(),
                    attempt.skeletonVersionId());
            plan = plans.lock(projectId, plan.id());
            attempt = attempts.lock(plan.id(), attempt.id());
            requireWritable(plan, attempt, request.epoch(), request.workerId());
            afterSkeleton = plan;
            if (!validator.validateSkeletonPreserved(
                    plans.draft(skeletonVersion), draft).valid()) {
                throw new PlanningResultRejectedException("PLAN_SKELETON_MUTATED", List.of());
            }
        } else {
            TaskPlanDraft skeleton = normalize(parseDraft(request.skeleton(), List.of()),
                    "PLAN_SKELETON_SHAPE_INVALID");
            ValidationAssessment skeletonAssessment = validator.assess(
                    context, skeleton, TaskPlanDraftValidator.ValidationMode.AI_SKELETON, false);
            rejectHard(skeletonAssessment);
            skeletonVersion = commits.commitGenerated(plan, plan.generationSeq(),
                    attempt.id(), plan.status(), skeleton, TaskPlanVersionSource.AI_SKELETON,
                    skeletonAssessment, TaskPlanStatus.DETAIL_GENERATING,
                    "PLAN_SKELETON_GENERATED", plan.createdBy(), null);
            if (skeletonVersion == null) {
                throw new PlanningAttemptInternalService.StalePlanningAttemptException();
            }
            attempts.setSkeletonVersion(plan.id(), attempt.id(), skeletonVersion.id());
            afterSkeleton = plans.require(projectId, plan.id());
        }
        TaskPlanVersionRecord finalVersion = commits.commitGenerated(afterSkeleton,
                plan.generationSeq(), attempt.id(), afterSkeleton.status(), draft,
                TaskPlanVersionSource.AI_COMPLETE, assessment, reflectIssues, finalStatus,
                "PLAN_GENERATED", plan.createdBy(), skeletonVersion.id());
        if (finalVersion == null) throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        finish(attempt, resultHash, skeletonVersion.id(), finalVersion.id(), request.metrics());
        return success(finalVersion.id(), skeletonVersion.id());
    }

    private Map<String, Object> commitDetailRetry(UUID projectId, TaskPlanRecord plan,
            PlanningAttemptRecord attempt, PlanningAttemptResultRequest request, String resultHash) {
        if (request.draft() == null || !request.draft().isObject()) {
            throw new PlanningResultRejectedException("PLANNING_DRAFT_REQUIRED", List.of());
        }
        if (!plans.latestVersionIsSkeleton(plan.id(), plan.latestVersionId())) {
            throw new PlanningResultRejectedException("PLANNING_SKELETON_BASELINE_MISSING", List.of());
        }
        TaskPlanVersionRecord base = plans.requireVersion(
                projectId, plan.id(), plan.latestVersionId());
        TaskPlanDraft baseDraft = plans.draft(base);
        List<PlanSource> sources = verifyAndCanonicalizeSources(
                projectId, plan.createdBy(), request.sources());
        TaskPlanDraft draft = normalize(parseDraft(request.draft(), sources),
                "PLAN_DRAFT_SHAPE_INVALID");
        if (!validator.validateSkeletonPreserved(baseDraft, draft).valid()) {
            throw new PlanningResultRejectedException("PLAN_SKELETON_MUTATED", List.of());
        }
        ValidationAssessment assessment = validator.assess(
                plans.validationContext(plan), draft,
                TaskPlanDraftValidator.ValidationMode.COMPLETE, true);
        rejectHard(assessment);
        List<ReflectIssue> reflectIssues = parseReflectIssues(request.issues());
        TaskPlanStatus finalStatus = finalStatus(assessment, reflectIssues);
        TaskPlanVersionRecord version = commits.commitGenerated(plan, plan.generationSeq(),
                attempt.id(), plan.status(), draft, TaskPlanVersionSource.AI_COMPLETE,
                assessment, reflectIssues, finalStatus, "PLAN_DETAIL_GENERATED",
                plan.createdBy(), base.id());
        if (version == null) throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        finish(attempt, resultHash, base.id(), version.id(), request.metrics());
        return success(version.id(), base.id());
    }

    private Map<String, Object> commitPartial(UUID projectId, TaskPlanRecord plan,
            PlanningAttemptRecord attempt, PlanningAttemptResultRequest request, String resultHash) {
        if (request.patch() == null || !request.patch().isObject()) {
            throw new PlanningResultRejectedException("PLANNING_PATCH_REQUIRED", List.of());
        }
        PlanningAttemptContextService.AttemptInput input = attemptInput(attempt);
        if (input.baseVersionId() == null || input.repairScope() == null
                || input.expectedVersionNo() == null) {
            throw new PlanningResultRejectedException("PLANNING_REPAIR_INPUT_MISSING", List.of());
        }
        if (!input.baseVersionId().equals(plan.latestVersionId())
                || input.expectedVersionNo() != plan.latestVersionNo()) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        TaskPlanVersionRecord base = plans.requireVersion(
                projectId, plan.id(), input.baseVersionId());
        TaskPlanDraft baseDraft = plans.draft(base);
        List<PlanSource> newSources = verifyAndCanonicalizeSources(
                projectId, plan.createdBy(), request.sources());
        List<PlanSource> mergedSources = mergeSources(baseDraft.sources(), newSources);
        TaskPlanRepairPatch patch;
        try {
            patch = patchParser.parse(write(request.patch()));
        } catch (IllegalArgumentException invalid) {
            throw new PlanningResultRejectedException("PLAN_REPAIR_PATCH_INVALID", List.of());
        }
        Set<UUID> members = plans.validationContext(plan).projectMemberIds();
        Set<String> refs = mergedSources.stream().map(PlanSource::ref)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        TaskPlanDraft repaired;
        try {
            repaired = patchApplier.apply(baseDraft, patch, input.repairScope(), members, refs);
        } catch (RuntimeException rejected) {
            throw new PlanningResultRejectedException("PLAN_REPAIR_PATCH_REJECTED", List.of());
        }
        repaired = new TaskPlanDraft(repaired.summary(), repaired.assumptions(), repaired.risks(),
                repaired.milestones(), repaired.tasks(), mergedSources);
        repaired = normalizer.normalize(repaired);
        ValidationAssessment assessment = validator.assess(
                plans.validationContext(plan), repaired,
                TaskPlanDraftValidator.ValidationMode.COMPLETE, false);
        rejectHard(assessment);
        TaskPlanStatus finalStatus = outcomes.decideStatus(assessment);
        GenerationResult metrics = generationMetrics(request.metrics());
        TaskPlanVersionRecord version = commits.commitPartialRepair(plan, repaired, assessment,
                finalStatus, plan.createdBy(), input.baseVersionId(), metrics);
        if (version == null) throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        finish(attempt, resultHash, null, version.id(), request.metrics());
        return success(version.id(), null);
    }

    private void requireWritable(TaskPlanRecord plan, PlanningAttemptRecord attempt,
            long epoch, String workerId) {
        if (!plan.id().equals(attempt.planId())
                || !attempt.id().equals(plan.activeAttemptId())
                || plan.generationSeq() != attempt.generationSeq()
                || attempt.claimEpoch() != epoch
                || !workerId.equals(attempt.leaseOwner())
                || !"RUNNING".equals(attempt.status())
                || attempt.cancelRequested()
                || attempt.leaseExpiresAt() == null
                || !attempt.leaseExpiresAt().isAfter(OffsetDateTime.now())
                || !PlanningAttemptInternalService.GENERATING_STATUSES.contains(plan.status())) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
    }

    private List<PlanSource> verifyAndCanonicalizeSources(UUID projectId, UUID userId,
            List<PlanningAttemptResultRequest.SourceWire> requested) {
        if (requested.size() > MAX_SOURCES) {
            throw new PlanningResultRejectedException("PLAN_SOURCE_LIMIT_EXCEEDED", List.of());
        }
        if (requested.isEmpty()) return List.of();
        Map<SourceKey, PlanningAttemptResultRequest.SourceWire> byKey = new LinkedHashMap<>();
        Set<String> refs = new HashSet<>();
        for (var source : requested) {
            if (source == null || source.ref() == null
                    || !source.ref().matches("^S([1-9]|1[0-2])$")
                    || !refs.add(source.ref())
                    || source.documentId() == null || source.chunkNo() == null
                    || source.chunkNo() < 0 || source.contentHash() == null
                    || !source.contentHash().matches("(?i)^[0-9a-f]{64}$")) {
                throw new PlanningResultRejectedException("PLAN_SOURCE_INVALID", List.of());
            }
            SourceKey key = new SourceKey(source.documentId(), source.chunkNo());
            if (byKey.putIfAbsent(key, source) != null) {
                throw new PlanningResultRejectedException("PLAN_SOURCE_DUPLICATE", List.of());
            }
        }
        Set<UUID> visible = visibleDocumentIds(projectId);
        if (requested.stream().anyMatch(source -> !visible.contains(source.documentId()))) {
            throw new PlanningResultRejectedException("PLAN_SOURCE_OUT_OF_SCOPE", List.of());
        }
        List<SeedEvidenceInput> candidates = requested.stream().map(source ->
                new SeedEvidenceInput(source.documentId(), source.chunkNo(),
                        source.contentHash(), source.similarity(), "PYTHON_PLANNING",
                        source.bodySnapshotId())).toList();
        List<EvidenceRef> verified = evidence.verifySeedEvidence(
                projectId, userId, candidates, MAX_SOURCES);
        Map<SourceKey, EvidenceRef> verifiedByKey = new HashMap<>();
        for (EvidenceRef ref : verified) {
            verifiedByKey.put(new SourceKey(ref.documentId(), ref.chunkNo()), ref);
        }
        int remaining = contexts.sourceCodepointBudget();
        List<PlanSource> result = new ArrayList<>();
        for (var entry : byKey.entrySet()) {
            EvidenceRef canonical = verifiedByKey.get(entry.getKey());
            var source = entry.getValue();
            if (canonical == null
                    || !canonical.contentHash().equalsIgnoreCase(source.contentHash())
                    || (source.bodySnapshotId() != null
                        && !source.bodySnapshotId().equals(canonical.bodySnapshotId()))) {
                throw new PlanningResultRejectedException("PLAN_SOURCE_VERIFICATION_FAILED", List.of());
            }
            String excerpt = canonical.excerpt() == null ? "" : canonical.excerpt();
            if (remaining <= 0) {
                excerpt = "";
            } else if (excerpt.codePointCount(0, excerpt.length()) > remaining) {
                excerpt = excerpt.substring(0, excerpt.offsetByCodePoints(0, remaining));
            }
            remaining -= excerpt.codePointCount(0, excerpt.length());
            result.add(new PlanSource(source.ref(), canonical.documentId(),
                    canonical.filename(), canonical.chunkId(), canonical.heading(),
                    canonical.similarity(), excerpt, canonical.contentHash()));
        }
        result.sort((left, right) -> Integer.compare(refNumber(left.ref()), refNumber(right.ref())));
        return List.copyOf(result);
    }

    private Set<UUID> visibleDocumentIds(UUID projectId) {
        List<DocumentEntity> rows = documents.listVisibleForRetrieval(projectId,
                List.of(), List.of(), new DocumentFilterCriteria(),
                MAX_VISIBLE_DOCUMENTS + 1);
        return rows.stream().limit(MAX_VISIBLE_DOCUMENTS)
                .map(DocumentEntity::getId).collect(java.util.stream.Collectors.toSet());
    }

    private TaskPlanDraft parseDraft(JsonNode node, List<PlanSource> sources) {
        try {
            ObjectNode copy = (ObjectNode) node.deepCopy();
            copy.set("sources", json.valueToTree(sources));
            return json.treeToValue(copy, TaskPlanDraft.class);
        } catch (RuntimeException | JsonProcessingException invalid) {
            throw new PlanningResultRejectedException("PLAN_DRAFT_SHAPE_INVALID", List.of());
        }
    }

    private TaskPlanDraft normalize(TaskPlanDraft draft, String code) {
        if (draft == null) throw new PlanningResultRejectedException(code, List.of());
        return normalizer.normalize(draft);
    }

    private void rejectHard(ValidationAssessment assessment) {
        if (!assessment.hasHardIssues()) return;
        throw new PlanningResultRejectedException("PLAN_VALIDATION_FAILED",
                assessment.issues().stream().filter(StructuredValidationIssue::isHard)
                        .limit(50).map(this::issueMap).toList());
    }

    private Map<String, Object> issueMap(StructuredValidationIssue issue) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("code", issue.code());
        value.put("severity", issue.severity().name());
        value.put("targetType", issue.targetType());
        value.put("targetTempKey", issue.targetTempKey());
        value.put("field", issue.field());
        return value;
    }

    private List<ReflectIssue> parseReflectIssues(List<PlanningAttemptResultRequest.IssueWire> values) {
        List<ReflectIssue> result = new ArrayList<>();
        for (var value : values) {
            if (value == null) continue;
            ReflectIssueSeverity severity;
            try {
                severity = ReflectIssueSeverity.valueOf(
                        value.severity() == null ? "SOFT" : value.severity().toUpperCase());
            } catch (IllegalArgumentException invalid) {
                throw new PlanningResultRejectedException("PLAN_REFLECT_ISSUE_INVALID", List.of());
            }
            String targetType = value.targetType() == null ? "PLAN" : value.targetType().toUpperCase();
            if (!Set.of("PLAN", "MILESTONE", "TASK").contains(targetType)) {
                throw new PlanningResultRejectedException("PLAN_REFLECT_ISSUE_INVALID", List.of());
            }
            String suggestion = value.suggestion() == null ? "" : value.suggestion().strip();
            if (suggestion.length() > 300) suggestion = suggestion.substring(0, 300);
            result.add(new ReflectIssue(severity, targetType,
                    safeKey(value.targetTempKey()), safeKey(value.field()), suggestion));
        }
        return List.copyOf(result);
    }

    private static String safeKey(String value) {
        if (value == null || value.isBlank() || !value.matches("[A-Za-z0-9_.-]{1,100}")) {
            return null;
        }
        return value;
    }

    private TaskPlanStatus finalStatus(ValidationAssessment assessment,
            List<ReflectIssue> issues) {
        TaskPlanStatus status = outcomes.decideStatus(assessment);
        if (status == TaskPlanStatus.READY && !issues.isEmpty()) {
            return TaskPlanStatus.READY_WITH_ISSUES;
        }
        return status;
    }

    private void finish(PlanningAttemptRecord attempt, String resultHash,
            UUID skeletonVersionId, UUID resultVersionId,
            PlanningAttemptResultRequest.MetricsWire metrics) {
        GenerationResult value = generationMetrics(metrics);
        attempts.finishSuccess(attempt.planId(), attempt.id(), resultHash,
                skeletonVersionId, resultVersionId, value.provider(), value.model(),
                value.latencyMs(), value.promptTokens(), value.completionTokens());
    }

    private GenerationResult generationMetrics(PlanningAttemptResultRequest.MetricsWire metrics) {
        if (metrics == null) return new GenerationResult("", null, null, 0, 0, 0);
        return new GenerationResult("", safe(metrics.provider(), 64), safe(metrics.model(), 256),
                metrics.latencyMs() == null ? 0 : Math.max(0, metrics.latencyMs()),
                nonNegative(metrics.promptTokens()), nonNegative(metrics.completionTokens()));
    }

    private static Integer nonNegative(Integer value) {
        return value == null ? 0 : Math.max(0, value);
    }

    private static String safe(String value, int max) {
        if (value == null) return null;
        String stripped = value.strip();
        if (stripped.isEmpty()) return null;
        return stripped.length() > max ? stripped.substring(0, max) : stripped;
    }

    private PlanningAttemptContextService.AttemptInput attemptInput(PlanningAttemptRecord attempt) {
        if (attempt.inputJson() == null || attempt.inputJson().isBlank()) {
            return new PlanningAttemptContextService.AttemptInput(
                    null, null, null, null, null, List.of());
        }
        try {
            return json.readValue(attempt.inputJson(),
                    PlanningAttemptContextService.AttemptInput.class);
        } catch (JsonProcessingException invalid) {
            throw new PlanningResultRejectedException("PLANNING_REPAIR_INPUT_INVALID", List.of());
        }
    }

    private List<PlanSource> mergeSources(List<PlanSource> base, List<PlanSource> additional) {
        Map<String, PlanSource> merged = new LinkedHashMap<>();
        for (PlanSource source : base) merged.put(source.ref(), source);
        for (PlanSource source : additional) {
            PlanSource existing = merged.get(source.ref());
            if (existing != null
                    && (!existing.documentId().equals(source.documentId())
                    || !existing.contentHash().equalsIgnoreCase(source.contentHash()))) {
                throw new PlanningResultRejectedException("PLAN_SOURCE_REF_CONFLICT", List.of());
            }
            merged.put(source.ref(), source);
        }
        return List.copyOf(merged.values());
    }

    private void appendResultDiagnostic(UUID planId, UUID attemptId,
            PlanningAttemptResultRequest request) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", "PYTHON_RESULT");
        entry.put("sourceCount", request.sources().size());
        entry.put("issueCount", request.issues().size());
        if (request.metrics() != null) {
            entry.put("latencyMs", request.metrics().latencyMs());
            entry.put("promptTokens", request.metrics().promptTokens());
            entry.put("completionTokens", request.metrics().completionTokens());
        }
        plans.appendAttemptDiagnostic(planId, attemptId, entry);
    }

    private Map<String, Object> success(UUID versionId, UUID skeletonVersionId) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("status", "SUCCESS");
        value.put("versionId", versionId);
        value.put("skeletonVersionId", skeletonVersionId);
        return value;
    }

    private Map<String, Object> skeletonReplay(UUID versionId) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("status", "SUCCESS");
        value.put("skeletonVersionId", versionId);
        return value;
    }

    private Map<String, Object> acceptedReplay(PlanningAttemptRecord attempt) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("status", "SUCCESS");
        value.put("versionId", attempt.resultVersionId());
        value.put("skeletonVersionId", attempt.skeletonVersionId());
        return value;
    }

    private String resultHash(PlanningAttemptResultRequest request) {
        try {
            byte[] bytes = json.writeValueAsBytes(request);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte value : hash) out.append(String.format("%02x", value));
            return out.toString();
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Unable to hash planning result", failure);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new PlanningResultRejectedException("PLAN_PAYLOAD_SERIALIZATION_FAILED", List.of());
        }
    }

    private static String modeOf(String stage) {
        return switch (stage) {
            case "DETAIL" -> "RETRY_DETAIL";
            case "REPAIR" -> "PARTIAL_REPAIR";
            default -> "FULL_GENERATION";
        };
    }

    private static int refNumber(String ref) {
        return Integer.parseInt(ref.substring(1));
    }

    private record SourceKey(UUID documentId, int chunkNo) {
    }
}
