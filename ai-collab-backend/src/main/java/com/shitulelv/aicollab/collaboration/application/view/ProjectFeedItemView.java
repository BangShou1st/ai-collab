package com.shitulelv.aicollab.collaboration.application.view;

import java.util.UUID;

/** Feed 条目视图。 */
public record ProjectFeedItemView(
        UUID eventId,
        UUID projectId,
        UUID actorId,
        String actorName,
        String eventType,
        String entityType,
        UUID entityId,
        String title,
        long occurredAtMillis
) {
}
