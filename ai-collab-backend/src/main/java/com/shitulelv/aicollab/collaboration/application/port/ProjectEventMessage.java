package com.shitulelv.aicollab.collaboration.application.port;

import java.util.UUID;

/**
 * 项目事件消息（应用层端口契约，与传输格式解耦）。
 *
 * <p>{@code eventId} 同时是 {@code audit_log.id} 与 {@code project_event.id}：
 * 事务回查按它查 {@code audit_log} 裁决半消息提交还是回滚。</p>
 *
 * @param eventId           事件 ID（= audit_log.id = project_event.id）
 * @param projectId        项目 ID
 * @param actorId           触发者；系统触发时为 null
 * @param eventType        事件类型名（{@code ProjectEventType}）
 * @param entityType       关联实体类型
 * @param entityId         关联实体 ID
 * @param title            动态文案
 * @param occurredAtMillis 事件发生时刻（毫秒），Feed 的 score 与水位比较都用它
 */
public record ProjectEventMessage(
        UUID eventId,
        UUID projectId,
        UUID actorId,
        String eventType,
        String entityType,
        UUID entityId,
        String title,
        long occurredAtMillis
) {
}
