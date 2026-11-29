package com.shitulelv.aicollab.planning.application.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import com.shitulelv.aicollab.planning.domain.TaskPlanStatus;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRecord;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.ai.PlanningDispatchProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * P5 规划 attempt 的认领、租约、进度与失败收口（契约 §4、§7.3、§8）。
 *
 * <p>所有写路径先锁 plan 再锁 attempt，统一按 active_attempt_id + generation_seq + claim_epoch
 * fencing；任何身份不符都返回空 Optional，由控制器映射 409。</p>
 */
@Service
public class PlanningAttemptInternalService {

    static final Set<TaskPlanStatus> GENERATING_STATUSES = Set.of(
            TaskPlanStatus.SKELETON_GENERATING,
            TaskPlanStatus.DETAIL_GENERATING,
            TaskPlanStatus.REFLECTING,
            TaskPlanStatus.REPAIRING);

    private final TaskPlanRepository plans;
    private final PlanningAttemptRepository attempts;
    private final PlanningDispatchProperties properties;
    private final InternalTokenIssuer tokens;
    private final ObjectMapper json;

    public PlanningAttemptInternalService(TaskPlanRepository plans,
            PlanningAttemptRepository attempts, PlanningDispatchProperties properties,
            InternalTokenIssuer tokens, ObjectMapper json) {
        this.plans = plans;
        this.attempts = attempts;
        this.properties = properties;
        this.tokens = tokens;
        this.json = json;
    }

    public record ClaimResult(long epoch, OffsetDateTime leaseExpiresAt, String token) {
    }

    public record HeartbeatResult(OffsetDateTime leaseExpiresAt, boolean cancelRequested,
            String token) {
    }

    @Transactional
    public Optional<ClaimResult> claim(UUID projectId, UUID planId, UUID attemptId,
            String workerId, long tokenEpoch) {
        if (workerId == null || workerId.isBlank() || workerId.length() > 128) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "workerId 非法");
        }
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        if (!identityMatches(plan, attempt) || !attempt.python()
                || attempt.claimEpoch() != tokenEpoch
                || !GENERATING_STATUSES.contains(plan.status())
                || attempt.cancelRequested() || !"QUEUED".equals(attempt.status())) {
            return Optional.empty();
        }
        OffsetDateTime leaseUntil = OffsetDateTime.now().plus(properties.leaseDuration());
        if (!attempts.claim(planId, attemptId, tokenEpoch, workerId.strip(), leaseUntil)) {
            return Optional.empty();
        }
        return Optional.of(new ClaimResult(tokenEpoch, leaseUntil,
                tokens.issuePlanAttemptToken(planId, attemptId, tokenEpoch,
                        plan.createdBy(), projectId)));
    }

    @Transactional
    public Optional<HeartbeatResult> heartbeat(UUID projectId, UUID planId, UUID attemptId,
            long epoch, String workerId) {
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        if (!identityMatches(plan, attempt) || attempt.claimEpoch() != epoch
                || !"RUNNING".equals(attempt.status())
                || !workerId.equals(attempt.leaseOwner())
                || attempt.leaseExpiresAt() == null
                || !attempt.leaseExpiresAt().isAfter(OffsetDateTime.now())
                || !GENERATING_STATUSES.contains(plan.status())) {
            return Optional.empty();
        }
        OffsetDateTime leaseUntil = OffsetDateTime.now().plus(properties.leaseDuration());
        if (!attempts.heartbeat(planId, attemptId, epoch, workerId, leaseUntil)) {
            return Optional.empty();
        }
        return Optional.of(new HeartbeatResult(leaseUntil, attempt.cancelRequested(),
                tokens.issuePlanAttemptToken(planId, attemptId, epoch,
                        plan.createdBy(), projectId)));
    }

    /**
     * 校验一次 worker 写回调的身份与租约；只读 context 也走同一门禁。
     */
    public PlanningAttemptRecord requireActive(UUID projectId, UUID planId, UUID attemptId,
            long epoch, String workerId, boolean requireLease) {
        TaskPlanRecord plan = plans.require(projectId, planId);
        PlanningAttemptRecord attempt = attempts.require(planId, attemptId);
        if (!identityMatches(plan, attempt) || attempt.claimEpoch() != epoch
                || !"RUNNING".equals(attempt.status())
                || !GENERATING_STATUSES.contains(plan.status())) {
            throw new StalePlanningAttemptException();
        }
        if (workerId != null && !workerId.equals(attempt.leaseOwner())) {
            throw new StalePlanningAttemptException();
        }
        if (requireLease && (attempt.leaseExpiresAt() == null
                || !attempt.leaseExpiresAt().isAfter(OffsetDateTime.now()))) {
            throw new StalePlanningAttemptException();
        }
        return attempt;
    }

    @Transactional
    public void progress(UUID projectId, UUID planId, UUID attemptId, long epoch,
            String workerId, String stage, int completed, int total, String message) {
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        requireWritable(plan, attempt, epoch, workerId);
        String normalizedStage = stage == null ? "" : stage.strip().toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("SKELETON", "DETAIL", "REFLECT", "REPAIR").contains(normalizedStage)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知规划阶段");
        }
        if ("PARTIAL_REPAIR".equals(modeOf(attempt)) && !"REPAIR".equals(normalizedStage)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "局部重生成阶段非法");
        }
        if (completed < 0 || total < 0 || completed > Math.max(total, 1_000_000)
                || total > 1_000_000) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "进度数值非法");
        }
        String safeMessage = safeText(message, 200);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("stage", normalizedStage);
        value.put("completed", completed);
        value.put("total", total);
        if (safeMessage != null) value.put("message", safeMessage);
        value.put("updatedAt", OffsetDateTime.now().toString());
        attempts.saveProgress(planId, attemptId, write(value));
        advancePlanForStage(plan, normalizedStage);
    }

    /**
     * 失败上报：同 epoch 的重复失败幂等；身份不符返回空（409）；已取消返回 200 CANCELED。
     */
    @Transactional
    public Optional<String> fail(UUID projectId, UUID planId, UUID attemptId, long epoch,
            String workerId, String errorCode, boolean retryable, String stage) {
        TaskPlanRecord plan = plans.lock(projectId, planId);
        PlanningAttemptRecord attempt = attempts.lock(planId, attemptId);
        if (!sameAttempt(plan, attempt) || attempt.claimEpoch() != epoch
                || !workerId.equals(attempt.leaseOwner())) {
            return Optional.empty();
        }
        if ("SUCCESS".equals(attempt.status())) return Optional.of("SUCCESS");
        if ("CANCELED".equals(attempt.status())
                || "DISCARDED".equals(attempt.status())
                || plan.status() == TaskPlanStatus.CANCELED) {
            return Optional.of("CANCELED");
        }
        if ("FAILED".equals(attempt.status())
                && attempt.errorCode() != null && attempt.errorCode().equals(errorCode)) {
            return Optional.of("FAILED");
        }
        if (!GENERATING_STATUSES.contains(plan.status())) {
            return Optional.empty();
        }
        String code = errorCode(errorCode);
        String summary = safeSummary(code, retryable, stage);
        String mode = modeOf(attempt);
        if ("PARTIAL_REPAIR".equals(mode)) {
            TaskPlanStatus previous = previousStatus(attempt);
            plans.failPartialRepair(projectId, planId, attemptId, previous, code);
        } else {
            TaskPlanStatus target = "RETRY_DETAIL".equals(mode)
                    ? TaskPlanStatus.DETAIL_GENERATION_FAILED
                    : (plans.latestVersionIsSkeleton(planId, plan.latestVersionId())
                            ? TaskPlanStatus.DETAIL_GENERATION_FAILED : TaskPlanStatus.FAILED);
            plans.fail(planId, plan.generationSeq(), attemptId, plan.status(), target, code, summary);
        }
        return Optional.of("FAILED");
    }

    private void requireWritable(TaskPlanRecord plan, PlanningAttemptRecord attempt,
            long epoch, String workerId) {
        if (!identityMatches(plan, attempt) || attempt.claimEpoch() != epoch
                || !"RUNNING".equals(attempt.status())
                || !workerId.equals(attempt.leaseOwner())
                || attempt.leaseExpiresAt() == null
                || !attempt.leaseExpiresAt().isAfter(OffsetDateTime.now())
                || !GENERATING_STATUSES.contains(plan.status())) {
            throw new StalePlanningAttemptException();
        }
    }

    private void advancePlanForStage(TaskPlanRecord plan, String stage) {
        TaskPlanStatus target = switch (stage) {
            case "DETAIL" -> TaskPlanStatus.DETAIL_GENERATING;
            case "REFLECT" -> TaskPlanStatus.REFLECTING;
            case "REPAIR" -> TaskPlanStatus.REPAIRING;
            default -> null;
        };
        if (target == null || plan.status() == target) return;
        List<TaskPlanStatus> expected = switch (stage) {
            case "DETAIL" -> List.of(TaskPlanStatus.SKELETON_GENERATING);
            case "REFLECT" -> List.of(TaskPlanStatus.DETAIL_GENERATING,
                    TaskPlanStatus.REFLECTING, TaskPlanStatus.REPAIRING);
            case "REPAIR" -> List.of(TaskPlanStatus.DETAIL_GENERATING,
                    TaskPlanStatus.REFLECTING, TaskPlanStatus.REPAIRING);
            default -> List.of();
        };
        plans.advancePlanStatus(plan.id(), plan.generationSeq(), plan.activeAttemptId(),
                expected, target);
    }

    private static boolean identityMatches(TaskPlanRecord plan, PlanningAttemptRecord attempt) {
        return sameAttempt(plan, attempt)
                && plan.generationSeq() == attempt.generationSeq();
    }

    private static boolean sameAttempt(TaskPlanRecord plan, PlanningAttemptRecord attempt) {
        return plan.id().equals(attempt.planId())
                && attempt.id().equals(plan.activeAttemptId())
                && !attempt.cancelRequested();
    }

    private static String modeOf(PlanningAttemptRecord attempt) {
        return switch (attempt.stage()) {
            case "DETAIL" -> "RETRY_DETAIL";
            case "REPAIR" -> "PARTIAL_REPAIR";
            default -> "FULL_GENERATION";
        };
    }

    private static TaskPlanStatus previousStatus(PlanningAttemptRecord attempt) {
        if ("READY".equals(attempt.repairPreviousStatus())) return TaskPlanStatus.READY;
        return TaskPlanStatus.READY_WITH_ISSUES;
    }

    private static String errorCode(String value) {
        String normalized = value == null || value.isBlank()
                ? "PLANNING_FAILED"
                : value.strip().toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        return normalized.length() > 64 ? normalized.substring(0, 64) : normalized;
    }

    private static String safeSummary(String code, boolean retryable, String stage) {
        String safeStage = stage == null ? "PLANNING"
                : safeText(stage.toUpperCase(java.util.Locale.ROOT), 20);
        return (safeStage == null ? "PLANNING" : safeStage) + " / " + code
                + (retryable ? " (retryable)" : "");
    }

    static String safeText(String value, int max) {
        if (value == null) return null;
        String stripped = value.strip().replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "");
        if (stripped.length() > max) stripped = stripped.substring(0, max);
        return stripped.isBlank() ? null : stripped;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialize planning progress", failure);
        }
    }

    /** 身份/租约/取消门禁失败；控制器映射 409。 */
    public static final class StalePlanningAttemptException extends RuntimeException {
        public StalePlanningAttemptException() {
            super("PLANNING_ATTEMPT_EPOCH_STALE");
        }
    }
}
