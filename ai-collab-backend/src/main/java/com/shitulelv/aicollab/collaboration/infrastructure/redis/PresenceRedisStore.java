package com.shitulelv.aicollab.collaboration.infrastructure.redis;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 在线状态（String + TTL / ZSET）。
 *
 * <ul>
 *   <li>{@code ai-collab:online:u:{userId}} —— String，TTL 60s，存在即在线（键自动过期，无需清理任务）</li>
 *   <li>{@code ai-collab:online:p:{projectId}} —— ZSET，member = userId，score = 最后心跳毫秒；
 *       读时裁掉过期成员，避免依赖后台清理</li>
 * </ul>
 *
 * <p>在线状态是纯瞬时数据，没有事实源：Redis 数据丢失后由后续心跳自然重建，
 * 期间在线人数偏低，不影响业务正确性。</p>
 */
@Component
public class PresenceRedisStore {

    static final String USER_KEY_PREFIX = "ai-collab:online:u:";
    static final String PROJECT_KEY_PREFIX = "ai-collab:online:p:";

    private final ObjectProvider<StringRedisTemplate> redis;

    public PresenceRedisStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    /** 刷新用户心跳；{@code projectIds} 非空时同时刷新项目内成员心跳。 */
    public void heartbeat(UUID userId, Collection<UUID> projectIds, Duration ttl, long nowMillis) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.opsForValue().set(USER_KEY_PREFIX + userId, Long.toString(nowMillis), ttl);
        if (projectIds == null || projectIds.isEmpty()) {
            return;
        }
        for (UUID projectId : projectIds) {
            template.opsForZSet().add(PROJECT_KEY_PREFIX + projectId, userId.toString(), nowMillis);
        }
    }

    /** 用户是否在线（TTL 未过期即在线）。 */
    public boolean isOnline(UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return false;
        }
        return Boolean.TRUE.equals(template.hasKey(USER_KEY_PREFIX + userId));
    }

    /** 项目内在线成员（裁掉心跳过期者）。 */
    public List<UUID> onlineMembers(UUID projectId, Duration ttl, long nowMillis) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return List.of();
        }
        String key = PROJECT_KEY_PREFIX + projectId;
        long cutoff = nowMillis - ttl.toMillis();
        template.opsForZSet().removeRangeByScore(key, 0, cutoff);
        Set<String> members = template.opsForZSet().rangeByScore(key, cutoff, Double.MAX_VALUE);
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        List<UUID> result = new ArrayList<>(members.size());
        for (String member : members) {
            try {
                result.add(UUID.fromString(member));
            } catch (IllegalArgumentException malformed) {
                // 脏数据直接忽略，不让一个坏成员打断整次在线查询
            }
        }
        return result;
    }

    /** 清除用户的在线标记（成员被移除时调用）。 */
    public void remove(UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.delete(USER_KEY_PREFIX + userId);
    }

    /** 从项目在线集合中移除用户。 */
    public void removeFromProject(UUID projectId, UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.opsForZSet().remove(PROJECT_KEY_PREFIX + projectId, userId.toString());
    }
}
