package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.UnreadCounterRow;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.UnreadCounterRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectUnreadRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目事件的未读计数（{@code unread-counter} 消费组的副作用）。
 *
 * <h3>幂等与并发</h3>
 * <ol>
 *   <li>批量确保计数行存在；</li>
 *   <li>{@code SELECT ... FOR UPDATE} 按 user_id 排序锁定计数行（统一加锁顺序，避免死锁）；</li>
 *   <li>批量写「已计未读」幂等标记（唯一约束 {@code (event_id, user_id)}），
 *       返回本次<b>首次</b>计数的成员 —— 重复投递在这一步被挡住；</li>
 *   <li>只对「首次计数」且「事件时间晚于未读水位」的成员计数 +1；</li>
 *   <li>把新计数按版本号 CAS 写回 Redis（提交后执行）。</li>
 * </ol>
 *
 * <p>第 4 步的水位判定让「读时清零与新事件并发」不丢事件：清零前到达的事件已被
 * 计入并随后被清零，清零后到达的事件正常计入。</p>
 */
@Service
public class ProjectUnreadCounterService {

    private final ProjectUnreadRepository unread;
    private final UnreadCounterRedisStore redisStore;

    public ProjectUnreadCounterService(ProjectUnreadRepository unread, UnreadCounterRedisStore redisStore) {
        this.unread = unread;
        this.redisStore = redisStore;
    }

    /**
     * 为一批成员计入一次未读。
     *
     * @param eventId           事件 ID
     * @param projectId         项目 ID
     * @param memberIds         目标成员
     * @param occurredAtMillis  事件发生时刻（与未读水位比较）
     */
    @Transactional
    public void countEvent(UUID eventId, UUID projectId, List<UUID> memberIds,
                           long occurredAtMillis) {
        if (memberIds == null || memberIds.isEmpty()) {
            return;
        }
        unread.ensureCounters(projectId, memberIds);
        List<UnreadCounterRow> locked = unread.lockCounters(projectId, memberIds);
        Map<UUID, Long> watermarks = new HashMap<>();
        for (UnreadCounterRow row : locked) {
            watermarks.put(row.userId(), row.watermarkMillis());
        }
        List<UUID> newlyCounted = unread.markEventsCounted(eventId, projectId, memberIds,
                occurredAtMillis);
        List<UUID> eligible = new ArrayList<>(newlyCounted.size());
        for (UUID userId : newlyCounted) {
            long watermark = watermarks.getOrDefault(userId, 0L);
            if (occurredAtMillis > watermark) {
                eligible.add(userId);
            }
        }
        if (!eligible.isEmpty()) {
            unread.bumpCounters(projectId, eligible);
        }
        List<UnreadCounterRow> counters = unread.readCounters(projectId, memberIds);
        List<UnreadCounterRedisStore.CounterValue> values = new ArrayList<>(counters.size());
        for (UnreadCounterRow row : counters) {
            values.add(new UnreadCounterRedisStore.CounterValue(row.userId(), row.unreadCount(),
                    row.version(), true));
        }
        afterCommit(() -> redisStore.apply(projectId, values));
    }

    /** 事务提交后执行；无事务时立即执行。 */
    static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
