package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventRow;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.UnreadCounterRow;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.UnreadCounterRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectEventRepository;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectUnreadRepository;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 协作读模型的恢复与回刷任务（P6）。
 *
 * <h3>为什么需要它</h3>
 * Redis 是读模型，可能被清空（运维清库、Redis 故障切换、内存淘汰）。本任务在
 * Redisson 分布式锁下把 Redis 侧的数据从 PostgreSQL 事实源补齐：
 * <ul>
 *   <li><b>动态流</b>：项目级 ZSET 落后于 {@code project_event} 时补齐缺失条目；</li>
 *   <li><b>未读计数</b>：把 {@code project_unread_counter} 的计数按版本号 CAS 写回 Redis。</li>
 * </ul>
 *
 * <h3>分布式锁语义</h3>
 * 锁只保证「不并发执行」，不保证「一定执行」。因此本任务的所有动作都必须<b>幂等</b>：
 * 动态流用 ZADD 覆盖写（幂等），未读计数用版本号 CAS（幂等且不会把新值改旧）。
 * 抢不到锁就跳过本轮，锁丢失最多导致重复扫描，不会导致数据错误。
 */
@Component
public class CollaborationRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(CollaborationRecoveryJob.class);
    static final String LOCK_KEY = "aicollab:lock:collaboration-recovery";

    private final ObjectProvider<RedissonClient> redisson;
    private final ProjectEventRepository events;
    private final ProjectUnreadRepository unread;
    private final ProjectFeedRedisStore feedStore;
    private final UnreadCounterRedisStore unreadStore;
    private final ProjectFeedService feeds;
    private final int maxProjectsPerRun;
    private final int maxEventsPerProject;
    private final int maxCountersPerRun;

    public CollaborationRecoveryJob(ObjectProvider<RedissonClient> redisson,
                                    ProjectEventRepository events,
                                    ProjectUnreadRepository unread,
                                    ProjectFeedRedisStore feedStore,
                                    UnreadCounterRedisStore unreadStore,
                                    ProjectFeedService feeds,
                                    @Value("${collaboration.recovery.max-projects-per-run:50}") int maxProjectsPerRun,
                                    @Value("${collaboration.recovery.max-events-per-project:500}") int maxEventsPerProject,
                                    @Value("${collaboration.recovery.max-counters-per-run:2000}") int maxCountersPerRun) {
        this.redisson = redisson;
        this.events = events;
        this.unread = unread;
        this.feedStore = feedStore;
        this.unreadStore = unreadStore;
        this.feeds = feeds;
        this.maxProjectsPerRun = Math.max(1, maxProjectsPerRun);
        this.maxEventsPerProject = Math.max(1, maxEventsPerProject);
        this.maxCountersPerRun = Math.max(1, maxCountersPerRun);
    }

    @Scheduled(fixedDelayString = "${collaboration.recovery.interval-ms:60000}")
    public void recover() {
        RedissonClient client = redisson.getIfAvailable();
        if (client == null) {
            // 没有 Redisson 客户端：本任务不执行（读模型靠消费侧自愈）
            return;
        }
        RLock lock = client.getLock(LOCK_KEY);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(0, -1L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (RuntimeException lockFailure) {
            log.debug("协作恢复任务获取分布式锁失败，跳过本轮：{}", lockFailure.getClass().getSimpleName());
            return;
        }
        if (!acquired) {
            // 别的实例正在执行：跳过本轮
            return;
        }
        try {
            recoverFeeds();
            recoverUnreadCounters();
        } catch (RuntimeException failure) {
            log.warn("协作读模型恢复失败，下一轮重试：{}", failure.getClass().getSimpleName(), failure);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /** 动态流补齐：Redis 的项目级 ZSET 落后于数据库时补写缺失条目。 */
    void recoverFeeds() {
        for (UUID projectId : events.listEventProjects(maxProjectsPerRun)) {
            long cached = feedStore.maxScore(ProjectFeedRedisStore.projectKey(projectId));
            List<UUID> projectMemberIds = feeds.pushMode(projectId)
                    ? feeds.memberIds(projectId)
                    : List.of();
            // 先取缺失集合再写：写 ZSET 会改变 maxScore，边写边读会把同批事件跳过。
            // listAfter 是严格大于，Redis 被清空（cached=0）时用 0 起点即可覆盖所有正时间戳；
            // 同一毫秒内的事件由 ZADD 覆盖写保证幂等，不会重复。
            List<ProjectEventRow> missing = events.listAfter(projectId, cached, maxEventsPerProject);
            for (ProjectEventRow row : missing) {
                feedStore.appendToProject(projectId, row.id().toString(), row.occurredAtMillis(),
                        maxEventsPerProject);
                if (!projectMemberIds.isEmpty()) {
                    feedStore.appendToMembers(projectId, projectMemberIds,
                            row.id().toString(), row.occurredAtMillis(), maxEventsPerProject);
                }
            }
        }
    }

    /** 未读计数回刷：把数据库计数按版本号 CAS 写回 Redis。 */
    void recoverUnreadCounters() {
        List<UnreadCounterRow> counters = unread.listAllCounters(maxCountersPerRun);
        Map<UUID, List<UnreadCounterRedisStore.CounterValue>> byProject = new LinkedHashMap<>();
        for (UnreadCounterRow row : counters) {
            byProject.computeIfAbsent(row.projectId(), ignored -> new ArrayList<>())
                    .add(new UnreadCounterRedisStore.CounterValue(row.userId(), row.unreadCount(),
                            row.version(), true));
        }
        byProject.forEach(unreadStore::apply);
    }
}
