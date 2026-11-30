package com.shitulelv.aicollab.collaboration.infrastructure.redis;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 未读计数的 Redis 缓存（Hash）。
 *
 * <p>键 {@code ai-collab:unread:{projectId}} 是一个 Hash，每��成员两个字段：</p>
 * <ul>
 *   <li>{@code u:{userId}} —— 未读计数</li>
 *   <li>{@code v:{userId}} —— 计数版本号（单调递增，来自 {@code project_unread_counter.version}）</li>
 * </ul>
 *
 * <h3>为什么需要版本号</h3>
 * Redis 只是缓存，事实源是 {@code project_unread_counter}。多个消费线程可能乱序回写：
 * 后提交的事务算出的计数更大，却可能先写进 Redis。若无条件覆盖，新值会被旧值改回去。
 * 因此写入用「版本号更大才覆盖」的 CAS 语义，保证 Redis 最终收敛到数据库的事实值。
 *
 * <p>事实源被清空（Redis 数据丢失）时，{@code CollaborationRecoveryJob} 从数据库重算并回写。</p>
 */
@Component
public class UnreadCounterRedisStore {

    static final String KEY_PREFIX = "ai-collab:unread:";
    private static final String COUNT_FIELD_PREFIX = "u:";
    private static final String VERSION_FIELD_PREFIX = "v:";

    /**
     * 版本号 CAS 写入（原子）。
     *
     * <p>参数为 {@code (userId, count, version)} 三元组一组；只有当传入版本号严格大于
     * Redis 中记录的版本号时才写入，保证乱序回写不会把新值改旧。</p>
     */
    private static final DefaultRedisScript<Long> APPLY_SCRIPT = new DefaultRedisScript<>("""
            local applied = 0
            for i = 1, #ARGV, 3 do
              local uid = ARGV[i]
              local count = ARGV[i+1]
              local version = tonumber(ARGV[i+2])
              local current = tonumber(redis.call('HGET', KEYS[1], 'v:' .. uid) or '-1')
              if version > current then
                redis.call('HSET', KEYS[1], 'u:' .. uid, count, 'v:' .. uid, version)
                applied = applied + 1
              end
            end
            return applied
            """, Long.class);

    private final ObjectProvider<StringRedisTemplate> redis;

    public UnreadCounterRedisStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    public static String key(UUID projectId) {
        return KEY_PREFIX + projectId;
    }

    /** 批量按版本号 CAS 写入（一次往返）。 */
    public void apply(UUID projectId, List<CounterValue> values) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null || values.isEmpty()) {
            return;
        }
        String[] args = new String[values.size() * 3];
        int index = 0;
        for (CounterValue value : values) {
            args[index++] = value.userId().toString();
            args[index++] = Integer.toString(value.count());
            args[index++] = Long.toString(value.version());
        }
        template.execute(APPLY_SCRIPT, List.of(key(projectId)), (Object[]) args);
    }

    /** 读取缓存计数；未命中返回 {@link CounterValue#missing()}。 */
    public CounterValue get(UUID projectId, UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return CounterValue.missing();
        }
        List<Object> values = template.opsForHash().multiGet(key(projectId),
                List.of(COUNT_FIELD_PREFIX + userId, VERSION_FIELD_PREFIX + userId));
        if (values == null || values.size() < 2 || values.get(0) == null || values.get(1) == null) {
            return CounterValue.missing();
        }
        try {
            return new CounterValue(userId, Integer.parseInt(String.valueOf(values.get(0))),
                    Long.parseLong(String.valueOf(values.get(1))), true);
        } catch (NumberFormatException malformed) {
            return CounterValue.missing();
        }
    }

    /** 删除某成员的计数（成员被移除时清理）。 */
    public void remove(UUID projectId, UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.opsForHash().delete(key(projectId),
                COUNT_FIELD_PREFIX + userId, VERSION_FIELD_PREFIX + userId);
    }

    /** 计数快照。 */
    public record CounterValue(UUID userId, int count, long version, boolean cached) {
        static CounterValue missing() {
            return new CounterValue(null, 0, -1L, false);
        }
    }

    /** 便于测试与日志：展开成 ARGV 数组。 */
    static List<String> toArgs(List<CounterValue> values) {
        List<String> args = new ArrayList<>(values.size() * 3);
        for (CounterValue value : values) {
            args.add(value.userId().toString());
            args.add(Integer.toString(value.count()));
            args.add(Long.toString(value.version()));
        }
        return args;
    }
}
