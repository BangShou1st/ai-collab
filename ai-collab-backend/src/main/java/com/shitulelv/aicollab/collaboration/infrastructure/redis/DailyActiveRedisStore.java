package com.shitulelv.aicollab.collaboration.infrastructure.redis;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 项目日活（HyperLogLog）。
 *
 * <p>键 {@code ai-collab:dau:p:{projectId}:{yyyyMMdd}}，{@code PFADD userId} 记录当日活跃用户，
 * {@code PFCOUNT} 读基数。TTL 默认 3 天（跨天自动过期）。</p>
 *
 * <p><b>如实声明：HyperLogLog 是近似统计</b>，标准误差约 0.81%，不是精确 DAU；
 * Redis 数据被清空后当日之前的历史不可回补。它适合「今天有多少人来过」这类趋势判断，
 * 不适合做精确计费或考核口径。</p>
 */
@Component
public class DailyActiveRedisStore {

    static final String KEY_PREFIX = "ai-collab:dau:p:";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final ObjectProvider<StringRedisTemplate> redis;

    public DailyActiveRedisStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    /** 记录一次活跃；同一用户重复访问不会增加基数。 */
    public void record(UUID projectId, UUID userId, ZoneId zoneId, Duration ttl) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        String key = key(projectId, zoneId);
        template.opsForHyperLogLog().add(key, userId.toString());
        template.expire(key, ttl);
    }

    /** 当日活跃用户基数（近似值）。 */
    public long activeUsers(UUID projectId, ZoneId zoneId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return 0L;
        }
        Long count = template.opsForHyperLogLog().size(key(projectId, zoneId));
        return count == null ? 0L : count;
    }

    static String key(UUID projectId, ZoneId zoneId) {
        return KEY_PREFIX + projectId + ":" + java.time.LocalDate.now(zoneId).format(DAY);
    }
}
