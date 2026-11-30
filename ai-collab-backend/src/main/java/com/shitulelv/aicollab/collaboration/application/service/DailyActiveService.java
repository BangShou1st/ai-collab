package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.redis.DailyActiveRedisStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.UUID;

/**
 * 项目日活服务（HyperLogLog，近似统计）。
 *
 * <p><b>如实声明</b>：HyperLogLog 的标准误差约 0.81%，读数是近似值而非精确计数；
 * Redis 数据被清空后当日之前的历史不可回补。</p>
 */
@Service
public class DailyActiveService {

    private final DailyActiveRedisStore store;
    private final Duration ttl;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public DailyActiveService(DailyActiveRedisStore store,
                              @Value("${collaboration.dau.ttl-hours:72}") long ttlHours) {
        this(store, Duration.ofHours(Math.max(1, ttlHours)), Clock.systemUTC());
    }

    DailyActiveService(DailyActiveRedisStore store, Duration ttl, Clock clock) {
        this.store = store;
        this.ttl = ttl;
        this.clock = clock;
    }

    /** 记录一次活跃访问。 */
    public void record(UUID projectId, UUID userId) {
        store.record(projectId, userId, clock.getZone(), ttl);
    }

    /** 当日活跃用户基数（近似值）。 */
    public long activeUsers(UUID projectId) {
        return store.activeUsers(projectId, clock.getZone());
    }
}
