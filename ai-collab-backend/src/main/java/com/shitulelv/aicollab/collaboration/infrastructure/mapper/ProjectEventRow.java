package com.shitulelv.aicollab.collaboration.infrastructure.mapper;

import java.util.UUID;

/** 项目事件行（MyBatis 映射）。 */
public record ProjectEventRow(
        UUID id,
        UUID projectId,
        UUID actorId,
        String eventType,
        String entityType,
        UUID entityId,
        String title,
        String payloadJson,
        long occurredAtMillis
) {
}
