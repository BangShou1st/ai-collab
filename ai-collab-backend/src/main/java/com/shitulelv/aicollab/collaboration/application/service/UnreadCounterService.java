package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.UnreadCounterRow;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.UnreadCounterRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectUnreadRepository;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 未读计数服务。
 *
 * <p>事实源是 {@code project_unread_counter} 表；Redis 里的 Hash 只是它的缓存，
 * 写入用「版本号更大才覆盖」的 CAS 语义，保证乱序回写不会把新值改旧。</p>
 *
 * <h3>读时清零的并发语义</h3>
 * 清零在**同一个数据库事务**里完成两件事：把计数行归零并前移水位、把这个新值写回 Redis。
 * 清零用「覆盖」而不是「递减」，因此与并发到达的新事件不会互相覆盖丢失：
 * 清零之前到达的事件被一并置为已读（不计入未读），清零之后到达的事件正常计入。
 */
@Service
public class UnreadCounterService {

    private final ProjectUnreadRepository unread;
    private final UnreadCounterRedisStore redisStore;
    private final ProjectAccessGuard access;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public UnreadCounterService(ProjectUnreadRepository unread, UnreadCounterRedisStore redisStore,
                                ProjectAccessGuard access) {
        this(unread, redisStore, access, Clock.systemUTC());
    }

    UnreadCounterService(ProjectUnreadRepository unread, UnreadCounterRedisStore redisStore,
                         ProjectAccessGuard access, Clock clock) {
        this.unread = unread;
        this.redisStore = redisStore;
        this.access = access;
        this.clock = clock;
    }

    /**
     * 读某项目的未读计数。
     *
     * <p>Redis 命中直接返回；未命中回落到数据库（Redis 数据被清空后可自行恢复）。</p>
     */
    @Transactional(readOnly = true)
    public int count(UUID projectId, UUID userId) {
        access.requireMember(projectId, userId);
        UnreadCounterRedisStore.CounterValue cached = redisStore.get(projectId, userId);
        if (cached.cached()) {
            return cached.count();
        }
        return unread.findCounter(projectId, userId).map(UnreadCounterRow::unreadCount).orElse(0);
    }

    /**
     * 读时清零：数据库归零 + 水位前移 + Redis 覆盖写回。
     *
     * @return 清零前的未读计数
     */
    @Transactional
    public int clear(UUID projectId, UUID userId) {
        access.requireMember(projectId, userId);
        unread.ensureCounter(projectId, userId);
        long watermark = clock.millis();
        int before = unread.lockCounter(projectId, userId)
                .map(UnreadCounterRow::unreadCount).orElse(0);
        boolean cleared = unread.clearCounter(projectId, userId, watermark);
        if (!cleared) {
            // 计数行在并发下刚被创建：再试一次，仍失败则按数据库实际值兜底
            unread.ensureCounter(projectId, userId);
            unread.clearCounter(projectId, userId, watermark);
        }
        Optional<UnreadCounterRow> after = unread.findCounter(projectId, userId);
        if (after.isPresent()) {
            UnreadCounterRow row = after.get();
            redisStore.apply(projectId, List.of(new UnreadCounterRedisStore.CounterValue(
                    userId, row.unreadCount(), row.version(), true)));
        }
        return before;
    }

    /** 把数据库里的计数写回 Redis（消费侧与回刷任务使用）。 */
    public void publishToCache(UUID projectId, List<UnreadCounterRedisStore.CounterValue> values) {
        redisStore.apply(projectId, values);
    }

    /** 成员被移除时清理其未读计数缓存。 */
    public void forgetMember(UUID projectId, UUID userId) {
        redisStore.remove(projectId, userId);
    }
}
