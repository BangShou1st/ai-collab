package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.notification.infrastructure.mapper.EventNotificationRow;
import com.shitulelv.aicollab.notification.infrastructure.repository.NotificationRepository;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;
import org.springframework.beans.factory.annotation.Value;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code notification} 消费组：把项目事件写成站内通知。
 *
 * <p>幂等性由数据库保证：唯一约束 {@code (user_id, source_event_id)} 让重复投递
 * 不产生重复通知行（{@code ON CONFLICT DO NOTHING}）。</p>
 */
public class NotificationConsumer extends ProjectEventConsumer {

    /** 项目动态类通知的类型（对应 {@code ck_notification_type} 约束）。 */
    public static final String NOTIFICATION_TYPE = "PROJECT_ACTIVITY";

    private final NotificationRepository notifications;
    private final ProjectMemberRepository members;
    private final boolean excludeActor;
    private final Clock clock;

    public NotificationConsumer(ProjectEventDedupStore dedup, Duration dedupTtl,
                                NotificationRepository notifications, ProjectMemberRepository members,
                                @Value("${collaboration.feed.exclude-actor:true}") boolean excludeActor) {
        super("notification", dedup, dedupTtl);
        this.notifications = notifications;
        this.members = members;
        this.excludeActor = excludeActor;
        this.clock = Clock.systemUTC();
    }

    @Override
    protected void applySideEffect(ProjectEventMqMessage payload) {
        List<UUID> targets = new ArrayList<>();
        for (UUID memberId : members.listMemberIds(payload.projectId())) {
            if (excludeActor && memberId.equals(payload.actorId())) {
                continue;
            }
            targets.add(memberId);
        }
        if (targets.isEmpty()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<EventNotificationRow> rows = new ArrayList<>(targets.size());
        for (UUID userId : targets) {
            rows.add(new EventNotificationRow(
                    UUID.randomUUID(),
                    payload.projectId(),
                    userId,
                    NOTIFICATION_TYPE,
                    payload.title(),
                    payload.title(),
                    payload.entityType(),
                    payload.entityId(),
                    now,
                    payload.eventId(),
                    "evt:" + payload.eventId() + ":" + userId));
        }
        notifications.insertEventRows(rows);
    }
}
