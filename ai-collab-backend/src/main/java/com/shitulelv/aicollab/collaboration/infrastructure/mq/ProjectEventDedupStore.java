package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * 消费去重标记（{@code SET aicollab:evt:{group}:{eventId} 1 NX EX 86400}）。
 *
 * <h3>关键顺序：标记在副作用<b>之后</b>写</h3>
 * <p>若先写标记再执行副作用，一旦副作用失败，消息被重投时会被标记拦下，
 * 事件将<b>永久漏处理</b>。因此本类只提供两个操作：</p>
 * <ul>
 *   <li>{@link #alreadyProcessed} —— 纯读取的快速路径判断（命中即跳过，只是优化）；</li>
 *   <li>{@link #markProcessed} —— 在副作用成功之后调用，写入去重标记。</li>
 * </ul>
 *
 * <p>正确性由各消费组自身的幂等副作用保证（ZSET 覆盖写、唯一约束、幂等标记表），
 * 去重标记只是避免重复做无用功；Redis 数据被清空只会导致多做一次幂等副作用，
 * 不会导致漏处理。</p>
 */
@Component
public class ProjectEventDedupStore {

    static final String KEY_PREFIX = "aicollab:evt:";

    private final ObjectProvider<StringRedisTemplate> redis;

    public ProjectEventDedupStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    public static String key(String group, UUID eventId) {
        return KEY_PREFIX + group + ":" + eventId;
    }

    /** 是否已处理（纯读取，Redis 不可用时返回 false，交由幂等副作用兜底）。 */
    public boolean alreadyProcessed(String group, UUID eventId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(template.hasKey(key(group, eventId)));
        } catch (RuntimeException redisFailure) {
            // Redis 故障：当作未处理，走幂等副作用路径
            return false;
        }
    }

    /** 标记已处理（副作用成功之后调用）。 */
    public void markProcessed(String group, UUID eventId, Duration ttl) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        try {
            template.opsForValue().setIfAbsent(key(group, eventId), "1", ttl);
        } catch (RuntimeException redisFailure) {
            // 标记失败不影响正确性：重复投递会被幂等副作用吸收
            log.warn("项目事件去重标记写入失败，重复投递由幂等副作用兜底，group={}，eventId={}", group, eventId);
        }
    }

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ProjectEventDedupStore.class);
}
