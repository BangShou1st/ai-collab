package com.shitulelv.aicollab.collaboration.infrastructure.mapper;

import java.util.UUID;

/** 未读计数行（MyBatis 映射）。 */
public record UnreadCounterRow(
        UUID projectId,
        UUID userId,
        int unreadCount,
        long version,
        long watermarkMillis
) {
}
