package com.shitulelv.aicollab.collaboration;

import com.shitulelv.aicollab.collaboration.application.service.CollaborationRateLimiter;
import com.shitulelv.aicollab.collaboration.application.service.CollaborationRecoveryJob;
import com.shitulelv.aicollab.collaboration.application.service.DailyActiveService;
import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.application.service.ProjectUnreadCounterService;
import com.shitulelv.aicollab.collaboration.application.service.UnreadCounterService;
import com.shitulelv.aicollab.collaboration.application.view.ProjectFeedItemView;
import com.shitulelv.aicollab.collaboration.domain.model.FeedCursor;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P6 协作能力的真实集成测试（真实 PostgreSQL 17 + Redis 7）。
 *
 * <p>覆盖：稳定游标分页（相同时间戳不漏不重）、未读清零与新事件并发、
 * Redis 数据清空后的恢复、成员变动下的访问隔离、Lua 滑动窗口并发限流、日活去重。</p>
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "embedding.enabled=false",
        "chat.enabled=false",
        "planning.enabled=false",
        "security.jwt.secret=test-only-secret-with-at-least-thirty-two-characters",
        "model.config.master-key=test-only-master-key-for-integration-tests",
        "storage.minio.endpoint=http://127.0.0.1:1",
        "storage.minio.access-key=test-access",
        "storage.minio.secret-key=test-secret",
        "storage.minio.bucket=test-bucket",
        "spring.data.redis.timeout=2s",
        // 恢复任务在测试里手动触发，避免后台调度干扰断言
        "collaboration.recovery.interval-ms=3600000",
        "project.event.mq.enabled=false",
        "collaboration.feed.max-entries=1000",
        "collaboration.rate-limit.feed-per-minute=100000"
})
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("test")
class ProjectCollaborationPostgresRedisIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static final UUID OWNER = UUID.fromString("71000000-0000-0000-0000-000000000001");
    private static final UUID MEMBER = UUID.fromString("71000000-0000-0000-0000-000000000002");
    private static final UUID OUTSIDER = UUID.fromString("71000000-0000-0000-0000-000000000003");
    private static final UUID PROJECT = UUID.fromString("72000000-0000-0000-0000-000000000001");

    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate jdbc;
    @Autowired ProjectFeedService feeds;
    @Autowired ProjectFeedRedisStore feedStore;
    @Autowired UnreadCounterService unreadCounters;
    @Autowired ProjectUnreadCounterService unreadCounterService;
    @Autowired CollaborationRecoveryJob recoveryJob;
    @Autowired com.shitulelv.aicollab.collaboration.infrastructure.repository.ProjectEventRepository events;
    @Autowired CollaborationRateLimiter rateLimiter;
    @Autowired DailyActiveService dailyActive;
    @MockitoBean com.shitulelv.aicollab.planning.application.TaskPlanRecoveryJob taskPlanRecoveryJob;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.data.redis.host", () -> REDIS.getHost());
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @BeforeEach
    void seed() {
        var connection = redis.getConnectionFactory().getConnection();
        try {
            connection.serverCommands().flushDb();
        } finally {
            connection.close();
        }
        jdbc.execute("TRUNCATE TABLE app_user CASCADE");
        insertUser(OWNER, "owner", "所有者");
        insertUser(MEMBER, "member", "成员");
        insertUser(OUTSIDER, "outsider", "外部用户");
        jdbc.update("""
                insert into project(id, name, owner_id, created_by, status, type)
                values (?, '协作项目', ?, ?, 'ACTIVE', 'OTHER')
                """, PROJECT, OWNER, OWNER);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?, ?, 'OWNER')",
                PROJECT, OWNER);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?, ?, 'MEMBER')",
                PROJECT, MEMBER);
    }

    // ---------- 稳定游标分页 ----------

    /**
     * 相同时间戳的事件分页：不漏不重。
     *
     * <p>所有事件共用同一个毫秒时间戳，纯 score 游标必然在这个边界上漏读或重读；
     * {@code (score, member)} 二元组游标必须把全部事件恰好读一遍。</p>
     */
    @Test
    void cursorPaginationKeepsAllItemsWhenTimestampsAreIdentical() {
        int total = 25;
        long sameMillis = 1793265600000L;
        List<UUID> ids = new ArrayList<>();
        for (int index = 0; index < total; index++) {
            UUID eventId = UUID.randomUUID();
            ids.add(eventId);
            insertEvent(eventId, sameMillis);
            feedStore.appendToMembers(PROJECT, List.of(MEMBER), eventId.toString(),
                    sameMillis, 1000);
        }

        Set<UUID> seen = new HashSet<>();
        String cursor = null;
        int pages = 0;
        while (true) {
            var page = feeds.read(PROJECT, MEMBER, cursor, 7);
            pages++;
            for (ProjectFeedItemView item : page.items()) {
                assertThat(seen.add(item.eventId()))
                        .as("事件不应重复出现：%s", item.eventId())
                        .isTrue();
            }
            if (!page.hasMore()) {
                break;
            }
            cursor = page.nextCursor();
            assertThat(cursor).isNotNull();
            assertThat(pages).isLessThan(20);
        }

        assertThat(seen).hasSize(total).containsExactlyInAnyOrderElementsOf(ids);
    }

    /** 游标分页在跨页时保持顺序：每页的第一条 score 不大于上一页的最后一条。 */
    @Test
    void cursorPaginationKeepsOrderingAcrossPages() {
        for (int index = 0; index < 10; index++) {
            UUID eventId = UUID.randomUUID();
            long score = 1793265600000L + index;
            insertEvent(eventId, score);
            feedStore.appendToMembers(PROJECT, List.of(MEMBER), eventId.toString(),
                    score, 1000);
        }

        long previous = Long.MAX_VALUE;
        String cursor = null;
        while (true) {
            var page = feeds.read(PROJECT, MEMBER, cursor, 3);
            for (ProjectFeedItemView item : page.items()) {
                assertThat(item.occurredAtMillis()).isLessThanOrEqualTo(previous);
                previous = item.occurredAtMillis();
            }
            if (!page.hasMore()) {
                break;
            }
            cursor = page.nextCursor();
        }
    }

    // ---------- 未读清零与新事件并发 ----------

    /**
     * 未读清零与新事件并发：清零之后到达的事件必须仍然计入未读。
     *
     * <p>清零把水位前移到清零时刻；事件时间晚于水位的才计入未读，
     * 因此「清零与新事件并发」既不会漏掉新事件，也不会把旧事件重复计入。</p>
     */
    @Test
    void clearUnreadAndConcurrentEventKeepsNewEventUnread() {
        UUID first = UUID.randomUUID();
        unreadCounterService.countEvent(first, PROJECT, List.of(MEMBER), 1000L);
        assertThat(unreadCounters.count(PROJECT, MEMBER)).isEqualTo(1);

        // 清零：水位前移到当前时刻（远大于 1000）
        unreadCounters.clear(PROJECT, MEMBER);
        assertThat(unreadCounters.count(PROJECT, MEMBER)).isZero();

        // 清零之后到达的新事件
        UUID second = UUID.randomUUID();
        long afterClear = System.currentTimeMillis();
        unreadCounterService.countEvent(second, PROJECT, List.of(MEMBER), afterClear);

        assertThat(unreadCounters.count(PROJECT, MEMBER)).isEqualTo(1);
        assertThat(unreadCounterServiceCounted(MEMBER)).isEqualTo(1);
    }

    /** 重复投递同一事件不会重复计数（幂等标记表保证）。 */
    @Test
    void duplicateEventDeliveryDoesNotCountTwice() {
        UUID eventId = UUID.randomUUID();
        unreadCounterService.countEvent(eventId, PROJECT, List.of(MEMBER), 1000L);
        unreadCounterService.countEvent(eventId, PROJECT, List.of(MEMBER), 1000L);
        unreadCounterService.countEvent(eventId, PROJECT, List.of(MEMBER), 1000L);

        assertThat(unreadCounters.count(PROJECT, MEMBER)).isEqualTo(1);
    }

    private int unreadCounterServiceCounted(UUID userId) {
        return unreadCounters.count(PROJECT, userId);
    }

    // ---------- Redis 数据清空后的恢复 ----------

    /** Redis 数据被清空后，动态流与未读计数都能从数据库事实源重建。 */
    @Test
    void recoveryRebuildsFeedAndUnreadFromDatabase() {
        UUID eventId = UUID.randomUUID();
        insertEvent(eventId, 1793265600000L);
        feedStore.appendToMembers(PROJECT, List.of(MEMBER), eventId.toString(),
                1793265600000L, 1000);
        unreadCounterService.countEvent(eventId, PROJECT, List.of(MEMBER), 1000L);

        // 清空 Redis：模拟 Redis 数据丢失
        var connection = redis.getConnectionFactory().getConnection();
        try {
            connection.serverCommands().flushDb();
        } finally {
            connection.close();
        }
        assertThat(redis.hasKey(ProjectFeedRedisStore.memberKey(PROJECT, MEMBER))).isFalse();

        // 恢复任务在分布式锁下把 Redis 侧补齐
        assertThat(events.listEventProjects(50)).contains(PROJECT);
        assertThat(events.listAfter(PROJECT, 0, 100)).hasSize(1);
        recoveryJob.recover();

        assertThat(feeds.read(PROJECT, MEMBER, null, 20).items()).hasSize(1);
        assertThat(unreadCounters.count(PROJECT, MEMBER)).isEqualTo(1);
    }

    // ---------- 成员变动下的访问隔离 ----------

    /** 非成员读不到动态流。 */
    @Test
    void outsiderCannotReadProjectFeed() {
        assertThatThrownBy(() -> feeds.read(PROJECT, OUTSIDER, null, 20))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PROJECT_NOT_FOUND));
    }

    /** 成员被移除后：数据库成员关系失效，个人动态流也被清理。 */
    @Test
    void removedMemberLosesAccessAndPersonalFeedIsCleaned() {
        UUID eventId = UUID.randomUUID();
        insertEvent(eventId, 1793265600000L);
        feedStore.appendToMembers(PROJECT, List.of(MEMBER), eventId.toString(), 1793265600000L, 1000);
        assertThat(feeds.read(PROJECT, MEMBER, null, 20).items()).hasSize(1);

        // 移除成员并清理协作读模型
        jdbc.update("delete from project_member where project_id=? and user_id=?", PROJECT, MEMBER);
        feedStore.removeMemberFeed(PROJECT, MEMBER);

        assertThatThrownBy(() -> feeds.read(PROJECT, MEMBER, null, 20))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PROJECT_NOT_FOUND));
        assertThat(redis.hasKey(ProjectFeedRedisStore.memberKey(PROJECT, MEMBER))).isFalse();
    }

    // ---------- Lua 滑动窗口限流 ----------

    /** 并发下 Lua 滑动窗口精确限流：放行数恰好等于阈值。 */
    @Test
    void slidingWindowLimiterRejectsExactlyTheExcessUnderConcurrency() throws Exception {
        int limit = 10;
        int attempts = 60;
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(attempts);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        for (int index = 0; index < attempts; index++) {
            pool.submit(() -> {
                try {
                    start.await();
                    rateLimiter.check(CollaborationRateLimiter.PURPOSE_FEED, MEMBER, limit, 60000L);
                    allowed.incrementAndGet();
                } catch (BusinessException limited) {
                    rejected.incrementAndGet();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        assertThat(allowed.get()).isEqualTo(limit);
        assertThat(rejected.get()).isEqualTo(attempts - limit);
    }

    // ---------- 日活 ----------

    /** 日活：同一用户重复访问不增加基数。 */
    @Test
    void dailyActiveCountsDistinctUsersOnly() {
        dailyActive.record(PROJECT, MEMBER);
        dailyActive.record(PROJECT, MEMBER);
        dailyActive.record(PROJECT, MEMBER);
        long afterMember = dailyActive.activeUsers(PROJECT);

        dailyActive.record(PROJECT, OWNER);
        long afterOwner = dailyActive.activeUsers(PROJECT);

        assertThat(afterOwner).isGreaterThan(afterMember);
    }

    // ---------- 辅助 ----------

    private void insertEvent(UUID eventId, long occurredAtMillis) {
        jdbc.update("""
                insert into project_event(id, project_id, actor_id, event_type, entity_type, entity_id,
                                         title, payload, occurred_at_millis)
                values (?, ?, ?, 'TASK_CREATED', 'TASK', ?, '创建了任务', '{}'::jsonb, ?)
                """, eventId, PROJECT, OWNER, UUID.randomUUID(), occurredAtMillis);
    }

    private void insertUser(UUID id, String username, String displayName) {
        jdbc.update("""
                insert into app_user(id, username, password_hash, display_name, status, token_version)
                values (?, ?, 'hash', ?, 'ACTIVE', 0)
                """, id, username, displayName);
    }

    /** 游标编解码在集成路径上也保持一致（防止实现与测试用不同口径）。 */
    @Test
    void cursorEncodingIsStable() {
        FeedCursor cursor = new FeedCursor(1793265600000L, UUID.randomUUID().toString());
        assertThat(FeedCursor.decode(cursor.encode())).isEqualTo(cursor);
    }
}
