package com.shitulelv.aicollab.collaboration.api.controller;

import com.shitulelv.aicollab.collaboration.api.view.ProjectPresenceView;
import com.shitulelv.aicollab.collaboration.application.service.CollaborationRateLimiter;
import com.shitulelv.aicollab.collaboration.application.service.DailyActiveService;
import com.shitulelv.aicollab.collaboration.application.service.PresenceService;
import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.application.service.UnreadCounterService;
import com.shitulelv.aicollab.collaboration.application.view.ProjectFeedPageView;
import com.shitulelv.aicollab.common.api.ApiResponse;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目协作能力入口（P6）：动态流、未读计数、在线与日活。
 *
 * <p>权限一律后端强制：所有接口都先经 {@code ProjectAccessGuard.requireMember}，
 * Redis 命中不构成越权。</p>
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/activity")
public class ProjectActivityController {

    private final ProjectFeedService feeds;
    private final UnreadCounterService unread;
    private final PresenceService presence;
    private final DailyActiveService dailyActive;
    private final CollaborationRateLimiter rateLimiter;
    private final int feedRateLimit;
    private final long feedRateWindowMillis;

    public ProjectActivityController(ProjectFeedService feeds, UnreadCounterService unread,
                                     PresenceService presence, DailyActiveService dailyActive,
                                     CollaborationRateLimiter rateLimiter,
                                     @Value("${collaboration.rate-limit.feed-per-minute:120}") int feedRateLimit,
                                     @Value("${collaboration.rate-limit.feed-window-ms:60000}") long feedRateWindowMillis) {
        this.feeds = feeds;
        this.unread = unread;
        this.presence = presence;
        this.dailyActive = dailyActive;
        this.rateLimiter = rateLimiter;
        this.feedRateLimit = feedRateLimit;
        this.feedRateWindowMillis = feedRateWindowMillis;
    }

    /** 读一页项目动态（游标分页）。 */
    @GetMapping
    public ApiResponse<ProjectFeedPageView> read(
            @PathVariable UUID projectId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal Jwt jwt) {
        UUID userId = userId(jwt);
        rateLimiter.check(CollaborationRateLimiter.PURPOSE_FEED, userId, feedRateLimit,
                feedRateWindowMillis);
        dailyActive.record(projectId, userId);
        return ApiResponse.success(feeds.read(projectId, userId, cursor, size));
    }

    /** 读未读计数。 */
    @GetMapping("/unread-count")
    public ApiResponse<Map<String, Integer>> unreadCount(
            @PathVariable UUID projectId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(Map.of("count", unread.count(projectId, userId(jwt))));
    }

    /** 读时清零：把未读归零并前移未读水位。 */
    @PostMapping("/read")
    public ResponseEntity<Void> markRead(
            @PathVariable UUID projectId,
            @AuthenticationPrincipal Jwt jwt) {
        unread.clear(projectId, userId(jwt));
        return ResponseEntity.noContent().build();
    }

    /** 项目在线成员与当日日活。 */
    @GetMapping("/presence")
    public ApiResponse<ProjectPresenceView> presence(
            @PathVariable UUID projectId,
            @AuthenticationPrincipal Jwt jwt) {
        UUID userId = userId(jwt);
        dailyActive.record(projectId, userId);
        List<UUID> online = presence.onlineMembers(projectId);
        return ApiResponse.success(new ProjectPresenceView(online, online.size(),
                dailyActive.activeUsers(projectId), true));
    }

    private static UUID userId(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getSubject());
        } catch (RuntimeException exception) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED);
        }
    }
}