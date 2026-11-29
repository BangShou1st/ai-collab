package com.shitulelv.aicollab.planning.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.planning.api.PartialRegenerateRequest;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptContextService;
import com.shitulelv.aicollab.planning.domain.RepairScope;
import com.shitulelv.aicollab.planning.domain.StructuredValidationIssue;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraft;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftNormalizer;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftValidator;
import com.shitulelv.aicollab.planning.domain.ValidationAssessment;
import com.shitulelv.aicollab.planning.domain.ValidationIssueCatalog;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanIssueRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanVersionRecord;
import com.shitulelv.aicollab.planning.job.PlanningAttemptQueuedEvent;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * P5 局部重生成控制面：只校验范围、创建 attempt、冻结输入并派发；模型与 patch 生成在 Python。
 *
 * <p>Java 在 result 回调时重新套用冻结的 RepairScope，避免模型返回整份草稿时覆盖未选中的
 * 内容；baseVersionId/expectedVersionNo 不再匹配当前最新版本时拒收，保护人工编辑。</p>
 */
@Service
public class TaskPlanPartialRepairService {

    private final ProjectAccessGuard access;
    private final TaskPlanRepository repository;
    private final PlanningAttemptRepository attempts;
    private final TaskPlanIssueRepository issueRepository;
    private final TaskPlanDraftValidator validator;
    private final JdbcTemplate jdbc;
    private final PlanningGenerationQuotaService quota;
    private final PlanningAttemptThrottle throttle;
    private final TaskPlanActionPolicy actionPolicy;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Autowired
    public TaskPlanPartialRepairService(
            ProjectAccessGuard access,
            TaskPlanRepository repository,
            PlanningAttemptRepository attempts,
            TaskPlanIssueRepository issueRepository,
            TaskPlanDraftValidator validator,
            JdbcTemplate jdbc,
            PlanningGenerationQuotaService quota,
            PlanningAttemptThrottle throttle,
            TaskPlanActionPolicy actionPolicy,
            ApplicationEventPublisher events,
            ObjectMapper json) {
        this.access = access;
        this.repository = repository;
        this.attempts = attempts;
        this.issueRepository = issueRepository;
        this.validator = validator;
        this.jdbc = jdbc;
        this.quota = quota;
        this.throttle = throttle;
        this.actionPolicy = actionPolicy;
        this.events = events;
        this.json = json;
    }

    /**
     * @deprecated P5 兼容旧单测装配；生产只使用上面的新构造器。该重载不执行任何 Java 推理，
     * 也不发布兜底事件。
     */
    @Deprecated(since = "P5")
    public TaskPlanPartialRepairService(
            ProjectAccessGuard access,
            TaskPlanRepository repository,
            TaskPlanIssueRepository issueRepository,
            TaskPlanDraftValidator validator,
            JdbcTemplate jdbc,
            PlanningGenerationQuotaService quota,
            PlanningAttemptThrottle throttle,
            TaskPlanDraftNormalizer normalizer,
            GenerationOutcomeDecider outcomeDecider,
            TaskPlanVersionCommitService commitService,
            TaskPlanRepairPatchParser patchParser,
            TaskPlanRepairPatchApplier patchApplier,
            TaskPlanModelClient model,
            ObjectMapper json,
            java.util.concurrent.Executor executor,
            TaskPlanActionPolicy actionPolicy) {
        this(access, repository,
                jdbc == null ? null : new PlanningAttemptRepository(jdbc),
                issueRepository, validator, jdbc, quota, throttle, actionPolicy,
                event -> { }, json);
    }

    public TaskPlanRecord start(UUID projectId, UUID planId,
            PartialRegenerateRequest request, UUID actor) {
        access.requireAdmin(projectId, actor);
        validateMode(request.mode());
        TaskPlanRecord current = repository.require(projectId, planId);
        actionPolicy.require(current.status(), TaskPlanActionPolicy.Action.PARTIAL_REGENERATE);
        if (request.expectedVersionNo() == null
                || !request.baseVersionId().equals(current.latestVersionId())
                || request.expectedVersionNo() != current.latestVersionNo()) {
            throw new BusinessException(ErrorCode.PLAN_VERSION_CONFLICT);
        }
        TaskPlanVersionRecord baseVersion =
                repository.requireVersion(projectId, planId, request.baseVersionId());
        TaskPlanDraft draft = repository.draft(baseVersion);
        List<TaskPlanIssueRepository.PersistedIssue> persisted =
                issueRepository.findUnresolved(planId, request.baseVersionId(), request.issueIds());
        if (!request.issueIds().isEmpty()) {
            int requestedCount = new HashSet<>(request.issueIds()).size();
            int currentUnresolvedCount = persisted.stream()
                    .map(TaskPlanIssueRepository.PersistedIssue::id)
                    .collect(Collectors.toSet()).size();
            if (currentUnresolvedCount != requestedCount) {
                if (issueRepository.countIdsForPlan(planId, request.issueIds()) == requestedCount) {
                    throw new BusinessException(ErrorCode.PLAN_REPAIR_ISSUE_CONFLICT);
                }
                throw new BusinessException(ErrorCode.PLAN_REPAIR_ISSUE_INVALID);
            }
        }
        List<StructuredValidationIssue> issues = persisted.stream()
                .map(TaskPlanIssueRepository.PersistedIssue::issue).toList();
        RepairScope scope = buildScope(request, issues, draft);

        throttle.check(actor);
        quota.checkQuota(actor);
        TaskPlanRepository.PartialRepairStart started = repository.startPartialRepair(
                projectId, planId, request.baseVersionId(), request.expectedVersionNo(), actor);
        PlanningAttemptContextService.AttemptInput input =
                new PlanningAttemptContextService.AttemptInput(
                        "PARTIAL_REPAIR", request.baseVersionId(),
                        request.expectedVersionNo(), started.previousStatus().name(),
                        scope, request.userInstructions(), issueMaps(issues));
        attempts.saveInput(planId, started.attemptId(), write(input),
                started.previousStatus().name());
        events.publishEvent(new PlanningAttemptQueuedEvent(planId, started.attemptId(),
                projectId, actor, 0));
        return started.plan();
    }

    /** @deprecated P5 兼容旧单测；恢复派发已由补偿扫描统一负责。 */
    @Deprecated(since = "P5")
    public void resume(UUID attemptId) {
        // 不再从 attempt.repair_job_json 恢复 Java 推理；等待 P5 补偿扫描重派。
    }

    /** 局部修复复用与手动保存/确认一致的上下文，必须包含项目已有任务与里程碑标题。 */
    ValidationAssessment assessRepair(TaskPlanRecord plan, TaskPlanDraft repaired) {
        return validator.assess(repository.validationContext(plan), repaired,
                TaskPlanDraftValidator.ValidationMode.COMPLETE, false);
    }

    private List<Map<String, Object>> issueMaps(List<StructuredValidationIssue> issues) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (StructuredValidationIssue issue : issues.stream().limit(50).toList()) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("code", issue.code());
            value.put("severity", issue.severity().name());
            value.put("targetType", issue.targetType());
            value.put("targetTempKey", issue.targetTempKey());
            value.put("field", issue.field());
            value.put("suggestion", issue.code());
            values.add(value);
        }
        return List.copyOf(values);
    }

    private RepairScope buildScope(PartialRegenerateRequest request,
                                   List<StructuredValidationIssue> issues,
                                   TaskPlanDraft draft) {
        Set<String> requestedTargets = new HashSet<>(request.targetTempKeys());
        Set<String> validTargets = new HashSet<>();
        draft.tasks().forEach(task -> validTargets.add(task.tempKey()));
        draft.milestones().forEach(milestone -> validTargets.add(milestone.tempKey()));
        if (!validTargets.containsAll(requestedTargets)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "targetTempKeys 包含未知实体");
        }

        Map<String, Set<String>> server = new HashMap<>();
        for (StructuredValidationIssue issue : issues) {
            boolean explicitlySelected = !request.issueIds().isEmpty();
            if (issue.targetTempKey() == null
                    || (!requestedTargets.isEmpty()
                        && !requestedTargets.contains(issue.targetTempKey()))) {
                if (explicitlySelected) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            "所选 issue 的目标与 targetTempKeys 不匹配");
                }
                continue;
            }
            Set<String> fields = new HashSet<>(ValidationIssueCatalog.repairableFields(issue.code()));
            fields.retainAll(modeFields(request.mode()));
            if (fields.isEmpty()) {
                if (explicitlySelected) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            "所选 issue code 与局部修复 mode 不匹配");
                }
                continue;
            }
            server.computeIfAbsent(issue.targetTempKey(), ignored -> new HashSet<>())
                    .addAll(fields);
        }
        if (PartialRegenerateRequest.REGENERATE_SELECTED_TASK_DETAILS.equals(request.mode())
                || PartialRegenerateRequest.RESCHEDULE_UNLOCKED_TASKS.equals(request.mode())) {
            for (String target : requestedTargets) {
                server.computeIfAbsent(target, ignored -> new HashSet<>())
                        .addAll(modeFields(request.mode()));
            }
        }
        if (server.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "没有可安全修复的目标字段");
        }
        if (!request.allowedFields().isEmpty()) {
            for (Set<String> fields : server.values()) {
                fields.retainAll(request.allowedFields());
            }
            server.entrySet().removeIf(entry -> entry.getValue().isEmpty());
            if (server.isEmpty()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "客户端 allowedFields 不在服务器允许范围内");
            }
        }
        Set<String> locked = new HashSet<>(RepairScope.ALWAYS_LOCKED);
        locked.addAll(request.lockedFields());
        server.values().forEach(fields -> fields.removeAll(locked));
        server.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        if (server.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "所有可修复字段均已锁定");
        }
        return new RepairScope(server.keySet(), server, locked);
    }

    private static Set<String> modeFields(String mode) {
        return switch (mode) {
            case PartialRegenerateRequest.REPAIR_DATES_AND_DEPENDENCIES,
                 PartialRegenerateRequest.RESCHEDULE_UNLOCKED_TASKS ->
                    Set.of("startDate", "dueDate", "targetDate", "dependencyTempKeys");
            case PartialRegenerateRequest.REGENERATE_SELECTED_TASK_DETAILS ->
                    Set.of("description", "priority", "estimatedHours",
                            "suggestedAssigneeId", "sourceRefs");
            case PartialRegenerateRequest.REPAIR_ASSIGNMENTS_AND_SOURCES ->
                    Set.of("suggestedAssigneeId", "sourceRefs");
            case PartialRegenerateRequest.REPAIR_ALL_ISSUES,
                 PartialRegenerateRequest.APPLY_UPDATED_CONSTRAINTS ->
                    Set.of("description", "priority", "estimatedHours", "startDate", "dueDate",
                            "targetDate", "suggestedAssigneeId", "dependencyTempKeys",
                            "sourceRefs");
            default -> Set.of();
        };
    }

    private static void validateMode(String mode) {
        if (mode == null || modeFields(mode).isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知的局部修复 mode");
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
