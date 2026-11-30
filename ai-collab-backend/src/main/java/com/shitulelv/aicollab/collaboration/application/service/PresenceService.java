package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.redis.PresenceRedisStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 在线状态服务（TTL 心跳）。
 *
 * <p>心跳由认证后的请求刷新；TTL 到期即视为离线，无需后台清理任务。
 * 在线状态没有事实源：Redis 数据丢失后由后续心跳自然重建，期间在线人数偏低。</p>
 */
@Service
public class PresenceService {

    private final PresenceRedisStore store;
    private final Duration ttl;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public PresenceService(PresenceRedisStore store,
                           @Value("${collaboration.presence.ttl-seconds:60}") long ttlSeconds) {
        this(store, Duration.ofSeconds(Math.max(1, ttlSeconds)), Clock.systemUTC());
    }

    PresenceService(PresenceRedisStore store, Duration ttl, Clock clock) {
        this.store = store;
        this.ttl = ttl;
        this.clock = clock;
    }

    /** 刷新心跳。 */
    public void heartbeat(UUID userId, Collection<UUID> projectIds) {
        store.heartbeat(userId, projectIds, ttl, clock.millis());
    }

    /** 用户是否在线。 */
    public boolean isOnline(UUID userId) {
        return store.isOnline(userId);
    }

    /** 项目内在线成员。 */
    public List<UUID> onlineMembers(UUID projectId) {
        return store.onlineMembers(projectId, ttl, clock.millis());
    }

    /** 清理在线标记（成员被移除时调用）。 */
    public void forget(UUID userId, UUID projectId) {
        store.remove(userId);
        store.removeFromProject(projectId, userId);
    }
}
