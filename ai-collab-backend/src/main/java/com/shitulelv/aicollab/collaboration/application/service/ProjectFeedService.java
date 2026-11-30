package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.application.view.ProjectFeedItemView;
import com.shitulelv.aicollab.collaboration.application.view.ProjectFeedPageView;
import com.shitulelv.aicollab.collaboration.domain.model.FeedCursor;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventRow;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectEventRepository;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目动态（Feed）读服务。
 *
 * <h3>推 / 拉策略</h3>
 * 成员数 &le; {@code collaboration.feed.push-threshold}（默认 200）用**推模式**：事件写入时
 * 展开到每个成员的个人 ZSET，读时只读自己的那份。成员数超过阈值改用**拉模式**：只维护项目级
 * ZSET，读时从项目级拉取后合并。阈值写进配置，不做功能开关组合。
 *
 * <h3>访问隔离</h3>
 * 权限校验在**读 Redis 之前**执行（{@code requireMember}），缓存命中不构成越权；
 * 个人 ZSET 的 key 含 {@code userId}，不存在跨用户串用；成员被移除时其个人 ZSET 与未读计数
 * 会被清理，此后 {@code requireMember} 直接拒绝。
 *
 * <h3>Redis 故障</h3>
 * Redis 不可用时直接读数据库 {@code project_event}，游标语义与 Redis 端一致
 * （{@code (score, member)} 严格降序）。
 */
@Service
public class ProjectFeedService {

    private final ProjectAccessGuard access;
    private final ProjectMemberRepository members;
    private final ProjectEventRepository events;
    private final ProjectFeedRedisStore feedStore;
    private final int pushThreshold;
    private final int maxEntries;

    public ProjectFeedService(ProjectAccessGuard access,
                              ProjectMemberRepository members,
                              ProjectEventRepository events,
                              ProjectFeedRedisStore feedStore,
                              @Value("${collaboration.feed.push-threshold:200}") int pushThreshold,
                              @Value("${collaboration.feed.max-entries:1000}") int maxEntries) {
        this.access = access;
        this.members = members;
        this.events = events;
        this.feedStore = feedStore;
        this.pushThreshold = Math.max(1, pushThreshold);
        this.maxEntries = Math.max(1, maxEntries);
    }

    /** 项目成员数（对外暴露给接口做展示）。 */
    public long memberCount(UUID projectId) {
        return members.countMembers(projectId);
    }

    /** 项目成员 ID（恢复任务的推模式动态流重建用）。 */
    public List<UUID> memberIds(UUID projectId) {
        return members.listMemberIds(projectId);
    }

    /** 当前项目使用的推 / 拉模式。 */
    public boolean pushMode(UUID projectId) {
        return members.countMembers(projectId) <= pushThreshold;
    }

    /**
     * 读一页动态。
     *
     * @param cursor 上一页返回的游标；null 表示首页
     * @param limit  页大小
     */
    @Transactional(readOnly = true)
    public ProjectFeedPageView read(UUID projectId, UUID userId, String cursor, int limit) {
        // 权限先于任何读操作：命中缓存也不绕过鉴权
        access.requireMember(projectId, userId);
        int pageSize = Math.min(Math.max(limit, 1), 100);
        FeedCursor position = FeedCursor.decode(cursor);
        boolean push = pushMode(projectId);
        String zsetKey = push
                ? ProjectFeedRedisStore.memberKey(projectId, userId)
                : ProjectFeedRedisStore.projectKey(projectId);

        List<ProjectFeedRedisStore.FeedEntry> entries = feedStore.page(zsetKey, position, pageSize + 1);
        if (entries.isEmpty() && !position.isFirst()) {
            // Redis 里没有更多数据：可能是 ZSET 被裁剪或数据未同步，回落到数据库
            return readFromDatabase(projectId, position, pageSize);
        }
        boolean hasMore = entries.size() > pageSize;
        List<ProjectFeedRedisStore.FeedEntry> page = hasMore
                ? entries.subList(0, pageSize)
                : entries;
        List<ProjectFeedItemView> items = render(page);
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            ProjectFeedRedisStore.FeedEntry last = page.get(page.size() - 1);
            nextCursor = new FeedCursor(last.score(), last.member()).encode();
        }
        return new ProjectFeedPageView(items, nextCursor, hasMore);
    }

    /** 数据库降级路径：Redis 不可用或读模型缺失时直接按游标读 {@code project_event}。 */
    @Transactional(readOnly = true)
    public ProjectFeedPageView readFromDatabase(UUID projectId, FeedCursor cursor, int pageSize) {
        List<ProjectEventRow> rows = cursor.isFirst()
                ? events.listRecent(projectId, pageSize + 1)
                : events.listBefore(projectId, cursor.score(), UUID.fromString(cursor.member()), pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        List<ProjectEventRow> page = hasMore ? rows.subList(0, pageSize) : rows;
        List<ProjectFeedItemView> items = new ArrayList<>(page.size());
        for (ProjectEventRow row : page) {
            items.add(new ProjectFeedItemView(row.id(), row.projectId(), row.actorId(), null,
                    row.eventType(), row.entityType(), row.entityId(), row.title(),
                    row.occurredAtMillis()));
        }
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            ProjectEventRow last = page.get(page.size() - 1);
            nextCursor = new FeedCursor(last.occurredAtMillis(), last.id().toString()).encode();
        }
        return new ProjectFeedPageView(items, nextCursor, hasMore);
    }

    /** 用数据库里的事件内容渲染 Redis 给出的条目（保持 Redis 的排序）。 */
    private List<ProjectFeedItemView> render(List<ProjectFeedRedisStore.FeedEntry> page) {
        if (page.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = page.stream().map(ProjectFeedRedisStore.FeedEntry::member)
                .map(value -> {
                    try {
                        return UUID.fromString(value);
                    } catch (IllegalArgumentException malformed) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .toList();
        Map<UUID, ProjectEventRow> byId = new LinkedHashMap<>();
        for (ProjectEventRow row : events.listByIds(ids)) {
            byId.put(row.id(), row);
        }
        List<ProjectFeedItemView> items = new ArrayList<>(page.size());
        for (ProjectFeedRedisStore.FeedEntry entry : page) {
            UUID id;
            try {
                id = UUID.fromString(entry.member());
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            ProjectEventRow row = byId.get(id);
            if (row == null) {
                // ZSET 里的事件行已不存在（例如事件被级联删除）：跳过，不阻塞整页
                continue;
            }
            items.add(new ProjectFeedItemView(row.id(), row.projectId(), row.actorId(), null,
                    row.eventType(), row.entityType(), row.entityId(), row.title(),
                    entry.score()));
        }
        return items;
    }
}
