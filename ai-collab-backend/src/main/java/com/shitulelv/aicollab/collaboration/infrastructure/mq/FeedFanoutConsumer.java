package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * {@code feed-fanout} 消费组：把项目事件写进动态流 ZSET。
 *
 * <p>幂等性：{@code ZADD} 同 member 同 score 是覆盖写，重复投递不会产生重复条目。</p>
 *
 * <p>推 / 拉策略：成员数 &le; 阈值（默认 200）时展开写每个成员的个人 ZSET（写扩散）；
 * 超过阈值只写项目级 ZSET，读时拉取合并（读扩散）。</p>
 */
public class FeedFanoutConsumer extends ProjectEventConsumer {

    private final ProjectFeedRedisStore feedStore;
    private final ProjectMemberRepository members;
    private final ProjectFeedService feedService;
    private final int maxEntries;

    public FeedFanoutConsumer(ProjectEventDedupStore dedup, Duration dedupTtl,
                               ProjectFeedRedisStore feedStore, ProjectMemberRepository members,
                               ProjectFeedService feedService,
                               int maxEntries) {
        super("feed-fanout", dedup, dedupTtl);
        this.feedStore = feedStore;
        this.members = members;
        this.feedService = feedService;
        this.maxEntries = Math.max(1, maxEntries);
    }

    @Override
    protected void applySideEffect(ProjectEventMqMessage payload) {
        String eventId = payload.eventId().toString();
        feedStore.appendToProject(payload.projectId(), eventId, payload.occurredAtMillis(), maxEntries);
        if (!feedService.pushMode(payload.projectId())) {
            // 读扩散模式：只维护项目级 ZSET
            return;
        }
        List<UUID> memberIds = members.listMemberIds(payload.projectId());
        feedStore.appendToMembers(payload.projectId(), memberIds, eventId, payload.occurredAtMillis(),
                maxEntries);
    }
}
