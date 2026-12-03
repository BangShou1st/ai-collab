package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.agent.domain.model.AgentMemoryVerificationState;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;

/** {@code ai-memory-invalidation}：来源更新/删除自动让项目记忆失效并清 L1 缓存。 */
public class AiMemoryInvalidationConsumer extends ProjectEventConsumer {

    public static final String GROUP = "ai-memory-invalidation";

    private final AgentMemoryService memories;
    private final JdbcTemplate jdbc;

    public AiMemoryInvalidationConsumer(ProjectEventDedupStore dedup, Duration dedupTtl,
            AgentMemoryService memories, JdbcTemplate jdbc) {
        super(GROUP, dedup, dedupTtl);
        this.memories = memories;
        this.jdbc = jdbc;
    }

    @Override
    protected void applySideEffect(ProjectEventMqMessage payload) {
        if (payload.entityId() == null) {
            return;
        }
        ProjectEventType type;
        try {
            type = ProjectEventType.valueOf(payload.eventType());
        } catch (IllegalArgumentException ignored) {
            return;
        }
        switch (type) {
            case DOCUMENT_UPDATED -> memories.invalidateSource(payload.projectId(), "DOCUMENT",
                    payload.entityId(), AgentMemoryVerificationState.STALE,
                    "来源文档已更新，记忆待复核", payload.actorId());
            case DOCUMENT_DELETED -> memories.invalidateSource(payload.projectId(), "DOCUMENT",
                    payload.entityId(), AgentMemoryVerificationState.SOURCE_REVOKED,
                    "来源文档已删除，记忆来源撤销", payload.actorId());
            case TASK_DELETED -> memories.invalidateSource(payload.projectId(), "TASK",
                    payload.entityId(), AgentMemoryVerificationState.SOURCE_REVOKED,
                    "来源任务已删除，记忆来源撤销", payload.actorId());
            case TASK_UPDATED -> {
                if (taskCanceled(payload.projectId(), payload.entityId())) {
                    memories.invalidateSource(payload.projectId(), "TASK", payload.entityId(),
                            AgentMemoryVerificationState.SOURCE_REVOKED,
                            "来源任务已取消，记忆来源撤销", payload.actorId());
                }
            }
            default -> {
                // 其余事件不属于保鲜范围。
            }
        }
    }

    private boolean taskCanceled(UUID projectId, UUID taskId) {
        var statuses = jdbc.queryForList(
                "SELECT status FROM project_task WHERE project_id=? AND id=?",
                String.class, projectId, taskId);
        return !statuses.isEmpty() && "CANCELED".equals(statuses.getFirst());
    }
}
