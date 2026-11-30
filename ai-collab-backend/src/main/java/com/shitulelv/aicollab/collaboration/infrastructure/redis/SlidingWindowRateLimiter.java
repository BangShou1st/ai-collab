package com.shitulelv.aicollab.collaboration.infrastructure.redis;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Lua 滑动窗口限流器（按「用户 + 用途」维度）。
 *
 * <p>键 {@code ai-collab:rl:{purpose}:{userId}} 是一个 ZSET，member 是请求时刻
 * （{@code 毫秒-随机数}），score 是请求时刻毫秒。窗口内的请求数 = {@code ZCARD}。</p>
 *
 * <h3>为什么 member 必须唯一</h3>
 * ZSET 的 member 唯一，score 可以重复。如果 member 只用毫秒时间戳，同一毫秒内的多个请求
 * 会互相覆盖（{@code ZADD} 同 member 是覆盖写），导致窗口计数**少计**，
 * 限流被绕过。追加随机数后每次请求都是独立 member，计数精确。</p>
 *
 * <h3>为什么用 Lua</h3>
 * 「清掉窗口外的记录 → 读计数 → 判断 → 写入 → 设过期」必须原子完成，
 * 否则并发请求会在「读计数」与「写入」之间互相穿透。Lua 在 Redis 内单线程执行，天然原子。</p>
 *
 * <h3>Redis 故障时</h3>
 * Redis 不可用时返回 {@link Decision#allowed}（fail-open），由调用方叠加进程内窗口兜底。
 */
@Component
public class SlidingWindowRateLimiter {

    static final String KEY_PREFIX = "ai-collab:rl:";

    private static final DefaultRedisScript<List> WINDOW_SCRIPT = new DefaultRedisScript<>("""
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
            local count = redis.call('ZCARD', KEYS[1])
            if count >= limit then
              local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
              local retryAfter = 0
              if oldest and oldest[2] then
                retryAfter = (tonumber(oldest[2]) + window) - now
                if retryAfter < 0 then retryAfter = 0 end
              end
              return {0, count, retryAfter}
            end
            redis.call('ZADD', KEYS[1], now, member)
            redis.call('PEXPIRE', KEYS[1], window)
            return {1, count + 1, 0}
            """, List.class);

    private final ObjectProvider<StringRedisTemplate> redis;

    public SlidingWindowRateLimiter(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    public static String key(String purpose, String userKey) {
        return KEY_PREFIX + purpose + ":" + userKey;
    }

    /**
     * 消耗一个配额。
     *
     * @param purpose      用途（qa / agent / planning / feed ...）
     * @param userKey      用户维度键（用户 ID 或其哈希）
     * @param limit        窗口内允许的最大请求数
     * @param windowMillis 窗口长度（毫秒）
     */
    public Decision consume(String purpose, String userKey, int limit, long windowMillis) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            // Redis 不可用：交由调用方的进程内滑动窗口兜底
            return Decision.redisUnavailable(limit);
        }
        long now = System.currentTimeMillis();
        String member = now + "-" + ThreadLocalRandom.current().nextLong(1_000_000L);
        try {
            List<?> raw = template.execute(WINDOW_SCRIPT, List.of(key(purpose, userKey)),
                    Long.toString(now), Long.toString(windowMillis), Integer.toString(limit), member);
            if (raw == null || raw.isEmpty()) {
                return Decision.redisUnavailable(limit);
            }
            boolean allowed = toLong(raw.get(0)) == 1L;
            long count = toLong(raw.get(1));
            long retryAfterMillis = raw.size() > 2 ? toLong(raw.get(2)) : 0L;
            return new Decision(allowed, true, count, limit, Math.max(0L, retryAfterMillis));
        } catch (RuntimeException redisFailure) {
            // Redis 故障：交由调用方的进程内滑动窗口兜底
            return Decision.redisUnavailable(limit);
        }
    }

    private static long toLong(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException malformed) {
            return 0L;
        }
    }

    /** 限流裁决结果。 */
    public record Decision(boolean allowed, boolean redisAvailable, long count, int limit,
                           long retryAfterMillis) {
        static Decision redisUnavailable(int limit) {
            return new Decision(true, false, 0L, limit, 0L);
        }
    }
}

