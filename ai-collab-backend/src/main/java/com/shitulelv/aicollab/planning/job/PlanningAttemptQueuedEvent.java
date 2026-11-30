package com.shitulelv.aicollab.planning.job;

import java.util.Objects;
import java.util.UUID;

/**
 * 规划 attempt 的 AFTER_COMMIT 派发事件（P5 契约 §3.2）。
 *
 * @param planId   规划
 * @param attemptId 本次 attempt（Stream taskId）
 * @param projectId 项目（令牌 pid）
 * @param userId    发起人（令牌 uid）
 * @param epoch     attempt claim epoch
 */
public record PlanningAttemptQueuedEvent(UUID planId, UUID attemptId, UUID projectId,
        UUID userId, long epoch) {

    public PlanningAttemptQueuedEvent {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(userId, "userId");
        if (epoch < 0) {
            throw new IllegalArgumentException("epoch 不能为负");
        }
    }
}
