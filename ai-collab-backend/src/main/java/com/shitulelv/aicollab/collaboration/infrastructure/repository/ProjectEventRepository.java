package com.shitulelv.aicollab.collaboration.infrastructure.repository;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventMapper;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventRow;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** 项目事件仓储（{@code project_event} 表）。 */
@Repository
public class ProjectEventRepository {

    private final ProjectEventMapper mapper;

    public ProjectEventRepository(ProjectEventMapper mapper) {
        this.mapper = mapper;
    }

    public void insert(UUID id, UUID projectId, UUID actorId, String eventType,
                       String entityType, UUID entityId, String title, String payloadJson,
                       long occurredAtMillis) {
        mapper.insert(id, projectId, actorId, eventType, entityType, entityId, title, payloadJson,
                occurredAtMillis);
    }

    public List<ProjectEventRow> listRecent(UUID projectId, int limit) {
        return mapper.listRecent(projectId, limit);
    }

    public List<ProjectEventRow> listAfter(UUID projectId, long afterMillis, int limit) {
        return mapper.listAfter(projectId, afterMillis, limit);
    }

    public List<ProjectEventRow> listByIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.listByIds(ids);
    }

    public List<ProjectEventRow> listBefore(UUID projectId, long score, UUID member, int limit) {
        return mapper.listBefore(projectId, score, member, limit);
    }
    public List<UUID> listEventProjects(int limit) {
        return mapper.listEventProjects(limit);
    }
}

