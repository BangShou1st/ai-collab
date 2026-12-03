package com.shitulelv.aicollab.planning.application.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.common.retrieval.EvidenceRef;
import com.shitulelv.aicollab.common.retrieval.SeedEvidenceInput;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.planning.application.TaskPlanContextAssembler;
import com.shitulelv.aicollab.planning.domain.PlanSource;
import com.shitulelv.aicollab.planning.domain.RepairScope;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraft;
import com.shitulelv.aicollab.planning.domain.TaskPlanStatus;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRecord;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanIssueRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.ai.PlanningDispatchProperties;
import com.shitulelv.aicollab.retrieval.application.EvidenceVerificationService;
import com.shitulelv.aicollab.retrieval.query.DocumentFilterCriteria;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 组装 Python 规划上下文（P5 契约 §5）。
 *
 * <p>只做读取与投影：可见文档 ACL 在 Java 计算，seedEvidence 重新核验，来源正文使用数据库
 * 权威值；不执行检索，也不调用模型。</p>
 */
@Service
public class PlanningAttemptContextService {

    private static final int MAX_VISIBLE_DOCUMENTS = 5_000;
    private static final int MAX_PROJECT_MEMORIES = 10;
    private static final int MAX_MEMORY_CODEPOINTS = 2_000;
    private static final int MAX_EVENT_CONTEXT = 2_000;

    private final TaskPlanRepository plans;
    private final PlanningAttemptRepository attempts;
    private final PlanningAttemptInternalService internal;
    private final DocumentRepository documents;
    private final EvidenceVerificationService evidence;
    private final TaskPlanContextAssembler contexts;
    private final TaskPlanIssueRepository issues;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final PlanningDispatchProperties properties;

    @Autowired(required = false)
    private AgentMemoryService memories;

    public PlanningAttemptContextService(TaskPlanRepository plans,
            PlanningAttemptRepository attempts, PlanningAttemptInternalService internal,
            DocumentRepository documents, EvidenceVerificationService evidence,
            TaskPlanContextAssembler contexts, TaskPlanIssueRepository issues,
            JdbcTemplate jdbc, ObjectMapper json, PlanningDispatchProperties properties) {
        this.plans = plans;
        this.attempts = attempts;
        this.internal = internal;
        this.documents = documents;
        this.evidence = evidence;
        this.contexts = contexts;
        this.issues = issues;
        this.jdbc = jdbc;
        this.json = json;
        this.properties = properties;
    }

    public Map<String, Object> context(UUID projectId, UUID planId, UUID attemptId,
            long epoch) {
        PlanningAttemptRecord attempt = internal.requireActive(
                projectId, planId, attemptId, epoch, null, true);
        TaskPlanRecord plan = plans.require(projectId, planId);
        List<UUID> selected = selectedDocumentIds(plan);
        List<UUID> visible = visibleDocumentIds(projectId);
        List<Map<String, Object>> seedSources = verifiedSeedSources(plan);
        AttemptInput input = input(attempt);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schemaVersion", 1);
        response.put("planId", planId);
        response.put("attemptId", attemptId);
        response.put("projectId", projectId);
        response.put("userId", plan.createdBy());
        response.put("modelConfigId", plans.modelConfigIdOf(projectId, planId).orElse(null));
        response.put("mode", modeOf(attempt));
        response.put("title", plan.title());
        response.put("goal", plan.goal());
        response.put("constraints", plan.constraints());
        response.put("planStartDate", plan.planStartDate().toString());
        response.put("planDueDate", plan.planDueDate().toString());
        response.put("maxTaskCount", plan.maxTaskCount());
        response.put("selectedDocumentIds", selected);
        response.put("visibleDocumentIds", visible);
        response.put("seedSources", seedSources);
        response.put("project", projectFacts(projectId));
        response.put("members", members(projectId));
        response.put("existingMilestones", existingMilestones(projectId));
        response.put("existingTasks", existingTasks(projectId));
        response.put("projectMemories", projectMemories(projectId));
        response.put("tools", toolDefinitions());
        response.put("timeContext", com.shitulelv.aicollab.common.ai.TimeContext
                .beijingTimeContext());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("maxSources", contexts.effectiveMaxSources());
        limits.put("sourceCodepointBudget", contexts.sourceCodepointBudget());
        limits.put("maxDetailBatchSize", properties.detailBatchSize());
        limits.put("maxToolCalls", 6);
        limits.put("deadlineMs", properties.jobDeadlineMs());
        response.put("limits", limits);

        if (attempt.stage().equals("DETAIL") || attempt.stage().equals("REPAIR")) {
            UUID baseId = input.baseVersionId() != null ? input.baseVersionId()
                    : plan.latestVersionId();
            if (baseId == null) {
                throw new com.shitulelv.aicollab.common.exception.BusinessException(
                        com.shitulelv.aicollab.common.exception.ErrorCode.PLAN_VERSION_CONFLICT);
            }
            var version = plans.requireVersion(projectId, planId, baseId);
            TaskPlanDraft draft = plans.draft(version);
            Map<String, Object> base = new LinkedHashMap<>();
            base.put("versionId", version.id());
            base.put("versionNo", version.versionNo());
            base.put("draft", json.valueToTree(draft));
            response.put("baseVersion", base);
        } else {
            response.put("baseVersion", null);
        }

        if (attempt.stage().equals("REPAIR")) {
            if (input.repairScope() == null || input.baseVersionId() == null) {
                throw new com.shitulelv.aicollab.common.exception.BusinessException(
                        com.shitulelv.aicollab.common.exception.ErrorCode.TASK_PLAN_STATE_CONFLICT);
            }
            response.put("repairScope", repairScopeMap(input.repairScope()));
            response.put("issues", input.issues());
            response.put("userInstructions", input.userInstructions());
        } else {
            response.put("repairScope", null);
            response.put("issues", List.of());
            response.put("userInstructions", null);
        }
        return response;
    }

    private List<UUID> selectedDocumentIds(TaskPlanRecord plan) {
        try {
            List<UUID> values = json.readValue(plan.selectedDocumentIdsJson(),
                    new TypeReference<List<UUID>>() {});
            return values == null ? List.of() : List.copyOf(values);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid selected planning documents", invalid);
        }
    }

    private List<UUID> visibleDocumentIds(UUID projectId) {
        List<DocumentEntity> rows = documents.listVisibleForRetrieval(
                projectId, List.of(), List.of(), new DocumentFilterCriteria(),
                MAX_VISIBLE_DOCUMENTS + 1);
        if (rows.size() > MAX_VISIBLE_DOCUMENTS) {
            rows = rows.subList(0, MAX_VISIBLE_DOCUMENTS);
        }
        return rows.stream().map(DocumentEntity::getId).toList();
    }

    private List<Map<String, Object>> verifiedSeedSources(TaskPlanRecord plan) {
        List<SeedEvidenceInput> inputs = parseSeeds(plan.seedEvidenceJson());
        if (inputs.isEmpty()) return List.of();
        List<EvidenceRef> refs = evidence.verifySeedEvidence(
                plan.projectId(), plan.createdBy(), inputs, contexts.effectiveMaxSources());
        List<Map<String, Object>> sources = new ArrayList<>();
        int remaining = contexts.sourceCodepointBudget();
        for (EvidenceRef ref : refs) {
            if (sources.size() >= contexts.effectiveMaxSources() || remaining <= 0) break;
            String excerpt = ref.excerpt() == null ? "" : ref.excerpt();
            int codepoints = excerpt.codePointCount(0, excerpt.length());
            if (codepoints > remaining) {
                excerpt = excerpt.substring(0, excerpt.offsetByCodePoints(0, remaining));
                codepoints = remaining;
            }
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("ref", "S" + (sources.size() + 1));
            source.put("documentId", ref.documentId());
            source.put("chunkId", ref.chunkId());
            source.put("chunkNo", ref.chunkNo());
            source.put("contentHash", ref.contentHash());
            source.put("bodySnapshotId", ref.bodySnapshotId());
            source.put("filename", ref.filename());
            source.put("heading", ref.heading());
            source.put("similarity", ref.similarity());
            source.put("excerpt", excerpt);
            sources.add(source);
            remaining -= codepoints;
        }
        return List.copyOf(sources);
    }

    private List<SeedEvidenceInput> parseSeeds(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<SeedEvidenceInput> parsed = json.readValue(raw,
                    new TypeReference<List<SeedEvidenceInput>>() {});
            return parsed == null ? List.of() : parsed;
        } catch (JsonProcessingException invalid) {
            return List.of();
        }
    }

    private Map<String, Object> projectFacts(UUID projectId) {
        return jdbc.queryForMap("""
                SELECT name,description,start_date,due_date FROM project WHERE id=?
                """, projectId);
    }

    private List<Map<String, Object>> members(UUID projectId) {
        return jdbc.queryForList("""
                SELECT u.id AS user_id,u.display_name,pm.role
                FROM project_member pm JOIN app_user u ON u.id=pm.user_id
                WHERE pm.project_id=? ORDER BY u.id
                """, projectId);
    }

    private List<Map<String, Object>> existingMilestones(UUID projectId) {
        return jdbc.queryForList("""
                SELECT name,target_date,status FROM milestone
                WHERE project_id=? ORDER BY sort_order, id LIMIT 100
                """, projectId);
    }

    private List<Map<String, Object>> existingTasks(UUID projectId) {
        return jdbc.queryForList("""
                SELECT title,status,due_date FROM project_task
                WHERE project_id=? AND status NOT IN ('DONE','CANCELED')
                ORDER BY created_at, id LIMIT 200
                """, projectId);
    }

    private List<String> projectMemories(UUID projectId) {
        if (memories == null) return List.of();
        var values = memories.context(projectId);
        if (values == null || values.isEmpty()) return List.of();
        List<String> result = new ArrayList<>();
        int remaining = MAX_MEMORY_CODEPOINTS;
        for (var value : values) {
            if (result.size() >= MAX_PROJECT_MEMORIES || remaining <= 0) break;
            String title = value.title() == null ? "" : value.title().strip();
            String content = value.content() == null ? "" : value.content().strip();
            if (title.isEmpty() && content.isEmpty()) continue;
            String line = "- [" + (value.type() == null ? "MEMORY" : value.type())
                    + "] " + title + (content.isEmpty() ? "" : "：" + content);
            if (line.codePointCount(0, line.length()) > remaining) {
                line = line.substring(0, line.offsetByCodePoints(0, remaining));
            }
            remaining -= line.codePointCount(0, line.length());
            result.add(line);
        }
        return List.copyOf(result);
    }

    private List<Map<String, Object>> toolDefinitions() {
        return List.of(
                tool("query_project_tasks",
                        "查询项目现有任务（标题/状态/负责人/里程碑/日期/工时），用于避免重复或冲突。",
                        Map.of("type", "object", "additionalProperties", false,
                                "properties", Map.of(
                                        "status", Map.of("type", "string",
                                                "enum", List.of("TODO", "IN_PROGRESS", "BLOCKED",
                                                        "DONE", "CANCELED")),
                                        "limit", Map.of("type", "integer", "minimum", 1,
                                                "maximum", 50)))),
                tool("get_member_workload",
                        "查询项目成员当前负载（未完成任务数、估算工时、逾期任务数）。",
                        Map.of("type", "object", "additionalProperties", false,
                                "properties", Map.of())),
                tool("get_project_milestones",
                        "列出项目现有里程碑（名称/状态/目标日期），避免重复并对齐日期。",
                        Map.of("type", "object", "additionalProperties", false,
                                "properties", Map.of())),
                tool("search_project_knowledge",
                        "在 Java 下发的可见文档范围内检索项目知识，返回相关摘录。",
                        Map.of("type", "object", "additionalProperties", false,
                                "required", List.of("query"),
                                "properties", Map.of(
                                        "query", Map.of("type", "string", "minLength", 1,
                                                "maxLength", 500),
                                        "limit", Map.of("type", "integer", "minimum", 1,
                                                "maximum", 8))))
        );
    }

    private static Map<String, Object> tool(String name, String description,
            Map<String, Object> schema) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", name);
        value.put("description", description);
        value.put("parametersSchema", schema);
        return value;
    }

    private static Map<String, Object> repairScopeMap(RepairScope scope) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("targetTempKeys", scope.targetTempKeys());
        value.put("allowedFields", scope.allowedFields());
        value.put("lockedFields", scope.lockedFields());
        return value;
    }

    private AttemptInput input(PlanningAttemptRecord attempt) {
        if (attempt.inputJson() == null || attempt.inputJson().isBlank()) {
            return new AttemptInput(null, null, null, null, null, null, List.of());
        }
        try {
            return json.readValue(attempt.inputJson(), AttemptInput.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Stored planning attempt input is invalid", invalid);
        }
    }

    private static String modeOf(PlanningAttemptRecord attempt) {
        return switch (attempt.stage()) {
            case "DETAIL" -> "RETRY_DETAIL";
            case "REPAIR" -> "PARTIAL_REPAIR";
            default -> "FULL_GENERATION";
        };
    }

    /** Java 在创建 attempt 时冻结的局部修复/细节上下文。 */
    public record AttemptInput(
            String mode,
            UUID baseVersionId,
            Integer expectedVersionNo,
            String previousStatus,
            RepairScope repairScope,
            String userInstructions,
            List<Map<String, Object>> issues) {

        public AttemptInput {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

        public AttemptInput(UUID baseVersionId, Integer expectedVersionNo,
                String previousStatus, RepairScope repairScope,
                String userInstructions, List<Map<String, Object>> issues) {
            this(null, baseVersionId, expectedVersionNo, previousStatus, repairScope,
                    userInstructions, issues);
        }
    }
}
