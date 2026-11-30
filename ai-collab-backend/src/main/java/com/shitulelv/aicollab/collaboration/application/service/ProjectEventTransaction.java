package com.shitulelv.aicollab.collaboration.application.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * 项目事件的本地事务（作为 RocketMQ 事务消息的「本地事务」在事务监听器内执行）。
 *
 * <p><b>事务边界是这里最关键的一条</b>：本方法在 MQ 回调线程上以独立事务执行，
 * 提交完成后才让 {@code executeLocalTransaction} 返回 {@code COMMIT_MESSAGE}。
 * 于是「业务写 + 审计行 + 事件行」要么一起可见、要么一起不可见，
 * 事务回查只需按 {@code eventId} 查 {@code audit_log} 就能裁决。</p>
 *
 * <p>业务写（{@code localWrite}）由调用方提供，与审计、事件同处一个事务。</p>
 */
@Service
public class ProjectEventTransaction {

    private final ProjectEventRepository events;
    private final ObjectMapper objectMapper;

    public ProjectEventTransaction(ProjectEventRepository events, ObjectMapper objectMapper) {
        this.events = events;
        this.objectMapper = objectMapper;
    }

    /**
     * 执行业务写 + 审计 + 事件行（同事务）。
     *
     * @param event     事件消息（含 {@code eventId}）
     * @param detail    审计明细
     * @param localWrite 业务写（与本方法同事务）
     */
    @Transactional
    public void apply(ProjectEventMessage event, Map<String, Object> detail, Runnable localWrite) {
        // 业务写与审计行由 localWrite 内部完成（同一个事务）；
        // 这里补写事件行，作为事务回查的事实源。
        localWrite.run();
        events.insert(event.eventId(), event.projectId(), event.actorId(), event.eventType(),
                event.entityType(), event.entityId(), event.title(), serialize(detail),
                event.occurredAtMillis());
    }

    private String serialize(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException failure) {
            // 明细序列化失败不阻断业务事务：审计与事件的标题已经能表达事实
            return "{}";
        }
    }
}
