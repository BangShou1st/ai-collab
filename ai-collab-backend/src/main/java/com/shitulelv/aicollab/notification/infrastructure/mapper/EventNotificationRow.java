package com.shitulelv.aicollab.notification.infrastructure.mapper;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 项目事件驱动的通知行（P6）。
 *
 * <p>{@code sourceEventId} 是消费幂等的载体：唯一约束
 * {@code (user_id, source_event_id)} 让重复投递不会产生重复通知行。</p>
 */
public record EventNotificationRow(
        UUID id,
        UUID projectId,
        UUID userId,
        String type,
        String title,
        String content,
        String entityType,
        UUID entityId,
        OffsetDateTime createdAt,
        UUID sourceEventId,
        String dedupeKey
) {
}
