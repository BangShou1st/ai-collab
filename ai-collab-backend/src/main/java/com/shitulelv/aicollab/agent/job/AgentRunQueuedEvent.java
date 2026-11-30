package com.shitulelv.aicollab.agent.job;

import java.util.Objects;
import java.util.UUID;

/**
 * Agent 运行派发事件（P4 契约 §3.2）：业务事务内发布、{@code AFTER_COMMIT} 后由
 * {@link AgentRunDispatchPublisher} XADD。与 P1 的 {@code AiJobQueuedEvent} 同一模式：
 * 回滚的事务绝不产生派发消息；XADD 失败由 {@link AgentRunCompensationJob} 兜底。
 *
 * @param projectId 项目（令牌 pid）
 * @param runId     运行（taskId=runId）
 * @param epoch     派发时的 {@code claim_version}
 * @param userId    运行发起人（令牌 uid）
 */
public record AgentRunQueuedEvent(UUID projectId, UUID runId, long epoch, UUID userId) {

    public AgentRunQueuedEvent {
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(userId, "userId");
    }
}
