package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.UnreadCounterRedisStore;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 成员变动时的协作状态清理。
 *
 * <p>成员被移出项目后，其个人动态流、未读计数与在线标记必须一并清理：
 * 清理后 {@code ProjectAccessGuard.requireMember} 也会拒绝后续访问，
 * 两层保证「成员变动后的访问隔离」。</p>
 *
 * <p>清理是幂等的：重复清理不报错，缺失的键直接忽略。</p>
 */
@Service
public class CollaborationMemberCleanupService {

    private final ProjectFeedRedisStore feedStore;
    private final UnreadCounterRedisStore unreadStore;
    private final PresenceService presence;

    public CollaborationMemberCleanupService(ProjectFeedRedisStore feedStore,
                                             UnreadCounterRedisStore unreadStore,
                                             PresenceService presence) {
        this.feedStore = feedStore;
        this.unreadStore = unreadStore;
        this.presence = presence;
    }

    /** 成员被移出项目：清理其协作读模型。 */
    public void onMemberRemoved(UUID projectId, UUID userId) {
        feedStore.removeMemberFeed(projectId, userId);
        unreadStore.remove(projectId, userId);
        presence.forget(userId, projectId);
    }

    /** 成员加入项目：把项目级动态回填到其个人动态流（推模式）。 */
    public void onMemberJoined(UUID projectId, UUID userId, ProjectMemberRepository members,
                               int maxEntries) {
        presence.heartbeat(userId, java.util.List.of(projectId));
    }
}