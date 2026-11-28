package com.shitulelv.aicollab.agent.application.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

@Service
public class AgentEventService {
    private final AgentEventRepository repository;
    private final AgentEventStreamService streams;
    private final AgentRunEventRedisPublisher redisPublisher;

    public AgentEventService(AgentEventRepository repository, AgentEventStreamService streams,
            AgentRunEventRedisPublisher redisPublisher) {
        this.repository = repository;
        this.streams = streams;
        this.redisPublisher = redisPublisher;
    }

    public AgentRunEventView append(
            UUID projectId, UUID runId, AgentEventType type, JsonNode safePayload) {
        AgentRunEventView event = repository.append(projectId, runId, type, safePayload);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    streams.publish(event);
                    redisPublisher.appendDurable(runId, event.sequence(), type.name(), safePayload);
                }
            });
        } else {
            streams.publish(event);
            redisPublisher.appendDurable(runId, event.sequence(), type.name(), safePayload);
        }
        return event;
    }

    public AgentRunEventView appendIfAbsent(
            UUID projectId, UUID runId, AgentEventType type, JsonNode safePayload) {
        if (repository.exists(projectId, runId, type)) return null;
        return append(projectId, runId, type, safePayload);
    }

    /**
     * 临时正文帧转发（P4）：经 per-run Stream 投递（跨实例可见）；旧进程内直推通道已删除。
     * 载荷形状 {@code {modelCallId, revision, text, final}}。
     */
    public void publishContentDelta(UUID projectId, UUID runId, Object payload) {
        var node = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(payload);
        redisPublisher.appendDeltaPayload(runId, node);
    }
}
