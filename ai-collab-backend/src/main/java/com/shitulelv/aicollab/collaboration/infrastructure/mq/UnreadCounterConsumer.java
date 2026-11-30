package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.collaboration.application.service.ProjectUnreadCounterService;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;
import org.springframework.beans.factory.annotation.Value;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code unread-counter} 消费组：把项目事件计入成员的未读计数。
 *
 * <p>幂等性由数据库保证：唯一约束 {@code (event_id, user_id)} 的幂等标记表挡住重复投递，
 * 计数本身由条件更新驱动。Redis 只是缓存，标记丢失只会多做一次幂等计数。</p>
 */
public class UnreadCounterConsumer extends ProjectEventConsumer {

    private final ProjectUnreadCounterService counterService;
    private final ProjectMemberRepository members;
    private final boolean excludeActor;

    public UnreadCounterConsumer(ProjectEventDedupStore dedup, Duration dedupTtl,
                                 ProjectUnreadCounterService counterService,
                                 ProjectMemberRepository members,
                                 @Value("${collaboration.feed.exclude-actor:true}") boolean excludeActor) {
        super("unread-counter", dedup, dedupTtl);
        this.counterService = counterService;
        this.members = members;
        this.excludeActor = excludeActor;
    }

    @Override
    protected void applySideEffect(ProjectEventMqMessage payload) {
        List<UUID> targets = new ArrayList<>();
        for (UUID memberId : members.listMemberIds(payload.projectId())) {
            if (excludeActor && memberId.equals(payload.actorId())) {
                // 触发者自己的操作不产生未读
                continue;
            }
            targets.add(memberId);
        }
        counterService.countEvent(payload.eventId(), payload.projectId(), targets,
                payload.occurredAtMillis());
    }
}
