package com.shitulelv.aicollab.collaboration.infrastructure.repository;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectUnreadMapper;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.UnreadCounterRow;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 未读计数仓储。
 *
 * <p>所有变更方法都必须在调用方的事务里执行：计数行用 {@code SELECT ... FOR UPDATE} 锁定，
 * 「已计未读」标记用唯一约束去重，两者共同保证重复投递不会重复计数。</p>
 */
@Repository
public class ProjectUnreadRepository {

    private final ProjectUnreadMapper mapper;

    public ProjectUnreadRepository(ProjectUnreadMapper mapper) {
        this.mapper = mapper;
    }

    public void ensureCounter(UUID projectId, UUID userId) {
        mapper.ensureCounter(projectId, userId);
    }

    public Optional<UnreadCounterRow> lockCounter(UUID projectId, UUID userId) {
        return Optional.ofNullable(mapper.lockCounter(projectId, userId));
    }

    public boolean markEventCounted(UUID eventId, UUID projectId, UUID userId, long occurredAtMillis) {
        return mapper.markEventCounted(eventId, projectId, userId, occurredAtMillis) == 1;
    }

    public boolean bumpCounter(UUID projectId, UUID userId, long occurredAtMillis) {
        return mapper.bumpCounter(projectId, userId, occurredAtMillis) == 1;
    }

    public boolean clearCounter(UUID projectId, UUID userId, long watermarkMillis) {
        return mapper.clearCounter(projectId, userId, watermarkMillis) == 1;
    }

    public Optional<UnreadCounterRow> findCounter(UUID projectId, UUID userId) {
        return Optional.ofNullable(mapper.findCounter(projectId, userId));
    }

    public void ensureCounters(UUID projectId, List<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        mapper.ensureCounters(projectId, userIds);
    }

    public List<UnreadCounterRow> lockCounters(UUID projectId, List<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return mapper.lockCounters(projectId, userIds);
    }

    public List<UUID> markEventsCounted(UUID eventId, UUID projectId, List<UUID> userIds,
                                        long occurredAtMillis) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return mapper.markEventsCounted(eventId, projectId, userIds, occurredAtMillis);
    }

    public int bumpCounters(UUID projectId, List<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        return mapper.bumpCounters(projectId, userIds);
    }

    public List<UnreadCounterRow> readCounters(UUID projectId, List<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return mapper.readCounters(projectId, userIds);
    }
    public List<UnreadCounterRow> listAllCounters(int limit) {
        return mapper.listAllCounters(limit);
    }
    public List<UnreadCounterRow> listByUser(UUID userId) {
        return mapper.listByUser(userId);
    }
}

