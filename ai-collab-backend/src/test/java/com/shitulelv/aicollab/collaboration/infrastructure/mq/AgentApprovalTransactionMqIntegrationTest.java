package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentApprovalService;
import com.shitulelv.aicollab.agent.application.internal.AgentRunInternalService;
import com.shitulelv.aicollab.agent.application.internal.AgentToolInvocationService;
import com.shitulelv.aicollab.agent.application.view.AgentApprovalView;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentApprovalRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.job.AgentRunCompensationJob;
import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.application.service.UnreadCounterService;
import com.shitulelv.aicollab.planning.application.TaskPlanRecoveryJob;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.awaitility.Awaitility;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * P6 审批事务一致性回归（真实 PostgreSQL 17 + RocketMQ 5.3.3 + Redis 7）。
 *
 * <p>覆盖用户要求的三条证据：</p>
 * <ol>
 *   <li><b>业务写完成后强制外层回滚</b>：审批入口的事务回滚后，任务、审批结果、账本、审计、
 *       任务事件行必须不可见；已独立提交的提案事件保持可见，半消息不得被消费组处理；</li>
 *   <li><b>正常批准</b>：任务、提案、账本、审计、事件行一起可见，三个消费组真实处理；</li>
 *   <li><b>重试</b>：同 nonce + idempotencyKey 重放不重复执行，业务写恰好一次。</li>
 * </ol>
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
        "project.event.mq.reconnect-interval=5s",
        "collaboration.recovery.interval-ms=3600000",
        "memory.job.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("test")
class AgentApprovalTransactionMqIntegrationTest {

    static final String TOPIC = "project-events";
    static final String PRODUCER_GROUP = "project-events-producer";
    static final String FEED_GROUP = "feed-fanout";
    static final String UNREAD_GROUP = "unread-counter";
    static final String NOTIFICATION_GROUP = "notification";
    static final int BROKER_PORT = chooseBrokerPort();

    static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @Container
    static final GenericContainer<?> NAMESRV = new GenericContainer<>(
            DockerImageName.parse("apache/rocketmq:5.3.3"))
            .withCommand("sh", "mqnamesrv")
            .withEnv("JAVA_OPT_EXT", "-Xms128m -Xmx128m")
            .withNetwork(NETWORK)
            .withNetworkAliases("rocketmq-namesrv")
            .withExposedPorts(9876)
            .waitingFor(Wait.forLogMessage(".*The Name Server boot success.*", 1))
            .withStartupTimeout(Duration.ofMinutes(3));

    @Container
    static final GenericContainer<?> BROKER = new GenericContainer<>(
            DockerImageName.parse("apache/rocketmq:5.3.3"))
            .withCommand("sh", "mqbroker", "-n", "rocketmq-namesrv:9876", "-c", "/conf/broker.conf")
            .withCopyToContainer(Transferable.of("""
                    brokerClusterName = DefaultCluster
                    brokerName = broker-a
                    brokerId = 0
                    brokerIP1 = 127.0.0.1
                    listenPort = %d
                    brokerRole = ASYNC_MASTER
                    flushDiskType = ASYNC_FLUSH
                    autoCreateTopicEnable = false
                    transactionTimeOut = 6000
                    transactionCheckInterval = 5000
                    """.formatted(BROKER_PORT)), "/conf/broker.conf")
            .withEnv("JAVA_OPT_EXT", "-Xms256m -Xmx256m")
            .withNetwork(NETWORK)
            .withNetworkAliases("rocketmq-broker")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                    new com.github.dockerjava.api.model.Ports(
                            new com.github.dockerjava.api.model.PortBinding(
                                    com.github.dockerjava.api.model.Ports.Binding.bindPort(BROKER_PORT),
                                    new com.github.dockerjava.api.model.ExposedPort(BROKER_PORT)))))
            .withExposedPorts(BROKER_PORT)
            .waitingFor(Wait.forLogMessage(".*boot success.*", 1))
            .withStartupTimeout(Duration.ofMinutes(3));

    private static int chooseBrokerPort() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("无法为 RocketMQ 测试分配端口", failure);
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("project.event.mq.enabled", () -> "true");
        registry.add("project.event.mq.namesrv-addr", () -> "127.0.0.1:" + NAMESRV.getMappedPort(9876));
        registry.add("spring.data.redis.host", () -> REDIS.getHost());
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        declareTopics();
    }

    static void declareTopics() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                if (execMqAdmin("updateTopic", "-t", TOPIC)
                        && execMqAdmin("updateSubGroup", "-g", FEED_GROUP)
                        && execMqAdmin("updateSubGroup", "-g", UNREAD_GROUP)
                        && execMqAdmin("updateSubGroup", "-g", NOTIFICATION_GROUP)) {
                    return;
                }
            } catch (Exception exception) {
                if (attempt == 10) {
                    throw new IllegalStateException("测试 topic 声明失败", exception);
                }
            }
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
        throw new IllegalStateException("测试 topic 声明失败：重试耗尽");
    }

    static boolean execMqAdmin(String command, String key, String value) throws Exception {
        var result = BROKER.execInContainer("sh", "mqadmin", command,
                "-n", "rocketmq-namesrv:9876", "-c", "DefaultCluster", key, value);
        String output = result.getStdout() + result.getStderr();
        return output.contains("success");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AgentRepository runs;
    @Autowired AgentApprovalRepository approvals;
    @Autowired AgentApprovalService approvalService;
    @Autowired AgentToolInvocationService tools;
    @Autowired AgentRunInternalService internal;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProjectFeedService feeds;
    @Autowired UnreadCounterService unreadCounters;
    @MockitoBean TaskPlanRecoveryJob taskPlanRecoveryJob;
    @MockitoBean AgentRunCompensationJob agentRunCompensationJob;

    private static final String WORKER = "p6-approval-tx";
    private TransactionTemplate tx;

    private UUID ownerId;
    private UUID memberId;
    private UUID projectId;

    @BeforeAll
    static void relaxAwaitilityDefaults() {
        Awaitility.setDefaultPollInterval(Duration.ofMillis(500));
    }

    @BeforeEach
    void resetDatabase() {
        jdbc.execute("TRUNCATE TABLE app_user CASCADE");
        ownerId = UUID.randomUUID();
        memberId = UUID.randomUUID();
        projectId = UUID.randomUUID();
        jdbc.update("insert into app_user(id, username, password_hash, display_name) values (?,?,?,?)",
                ownerId, "own-" + ownerId.toString().substring(0, 8), "hash", "所有者");
        jdbc.update("insert into app_user(id, username, password_hash, display_name) values (?,?,?,?)",
                memberId, "mem-" + memberId.toString().substring(0, 8), "hash", "成员");
        jdbc.update("""
                insert into project(id, name, owner_id, created_by, status, type)
                values (?, '审批事务项目', ?, ?, 'ACTIVE', 'OTHER')
                """, projectId, ownerId, ownerId);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?,?,'OWNER')",
                projectId, ownerId);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?,?,'MEMBER')",
                projectId, memberId);
        tx = new TransactionTemplate(transactions);
    }

    @Test
    void rollbackAfterBusinessWriteLeavesNoRowsAndNoConsumedEvent() {
        Pending proposal = propose("回滚前写入的任务");
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(feeds.read(projectId, memberId, null, 20).items())
                    .anyMatch(item -> "AGENT_APPROVAL_PROPOSED".equals(item.eventType()));
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(1);
            assertThat(notificationCount(memberId)).isEqualTo(1);
        });
        var feedBeforeApproval = feeds.read(projectId, memberId, null, 20).items();
        int unreadBeforeApproval = unreadCounters.count(projectId, memberId);
        int notificationsBeforeApproval = notificationCount(memberId);
        int eventCountBeforeApproval = eventCount();
        UUID approvalId = proposal.approval().id();
        UUID invocationId = proposal.invocationId();
        UUID idempotency = UUID.randomUUID();

        tx.executeWithoutResult(status -> {
            approvalService.approve(projectId, approvalId, ownerId,
                    proposal.approval().nonce(), idempotency, proposal.approval().revision());
            // 业务写已在同一事务里执行；这里模拟外层流程在写完成后失败
            assertThat(taskCount("回滚前写入的任务")).isEqualTo(1);
            status.setRollbackOnly();
        });

        // 事务回滚后，业务行、提案、账本、审计、事件行必须一起不可见
        assertThat(taskCount("回滚前写入的任务")).isZero();
        assertThat(approvalStatus(approvalId)).isEqualTo("PENDING");
        assertThat(ledgerStatus(invocationId)).isEqualTo("PENDING");
        assertThat(auditCount()).isZero();
        assertThat(eventCount()).isEqualTo(eventCountBeforeApproval);
        assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(unreadBeforeApproval);
        assertThat(notificationCount(memberId)).isEqualTo(notificationsBeforeApproval);
        assertThat(feeds.read(projectId, memberId, null, 20).items())
                .containsExactlyElementsOf(feedBeforeApproval);

        // 半消息不能被消费：Broker 回查按 project_event 不存在裁决回滚
        await().during(Duration.ofSeconds(8)).atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(notificationCount(memberId)).isEqualTo(notificationsBeforeApproval);
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(unreadBeforeApproval);
            assertThat(feeds.read(projectId, memberId, null, 20).items())
                    .containsExactlyElementsOf(feedBeforeApproval);
        });
    }

    @Test
    void approvedWriteIsVisibleAndConsumedExactlyOnceAcrossRetries() {
        Pending proposal = propose("正常批准的任务");
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(feeds.read(projectId, memberId, null, 20).items())
                    .anyMatch(item -> "AGENT_APPROVAL_PROPOSED".equals(item.eventType()));
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(1);
            assertThat(notificationCount(memberId)).isEqualTo(1);
        });
        var feedBeforeApproval = feeds.read(projectId, memberId, null, 20).items();
        int unreadBeforeApproval = unreadCounters.count(projectId, memberId);
        int notificationsBeforeApproval = notificationCount(memberId);
        int eventCountBeforeApproval = eventCount();
        UUID approvalId = proposal.approval().id();
        UUID invocationId = proposal.invocationId();
        UUID idempotency = UUID.randomUUID();

        approvalService.approve(projectId, approvalId, ownerId,
                proposal.approval().nonce(), idempotency, proposal.approval().revision());

        assertThat(taskCount("正常批准的任务")).isEqualTo(1);
        assertThat(approvalStatus(approvalId)).isEqualTo("APPROVED");
        assertThat(ledgerStatus(invocationId)).isEqualTo("SUCCEEDED");
        assertThat(auditCount()).isEqualTo(1);
        assertThat(eventCount()).isEqualTo(eventCountBeforeApproval + 1);
        // 契约 §12：审计行保留自己的 action 语义，不强制 audit_log.id = eventId；
        // 回查事实源是 project_event。这里校验审计与事件指向同一任务。
        assertThat(auditAction()).isEqualTo("TASK_CREATED");
        assertThat(projectEventEntityId()).isEqualTo(auditEntityId());

        // 三个消费组真实处理：动态流、未读、通知
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(feeds.read(projectId, memberId, null, 20).items())
                    .hasSize(feedBeforeApproval.size() + 1)
                    .anyMatch(item -> "TASK_CREATED".equals(item.eventType()));
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(unreadBeforeApproval + 1);
            assertThat(notificationCount(memberId)).isEqualTo(notificationsBeforeApproval + 1);
        });

        // 重试：同 nonce + idempotencyKey 重放不重复执行业务写
        approvalService.approve(projectId, approvalId, ownerId,
                proposal.approval().nonce(), idempotency, proposal.approval().revision());
        assertThat(taskCount("正常批准的任务")).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(1);
        assertThat(eventCount()).isEqualTo(eventCountBeforeApproval + 1);
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(notificationCount(memberId)).isEqualTo(notificationsBeforeApproval + 1);
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(unreadBeforeApproval + 1);
        });
    }

    // ---------- 辅助 ----------

    private record Pending(AgentApprovalView approval, UUID invocationId) {
    }

    /** 走真实的提案入口，拿到 PENDING 提案（不执行写）。 */
    private Pending propose(String title) {
        var session = runs.createSession(projectId, ownerId, "审批事务测试");
        AgentRunView run = runs.createRun(projectId, session.id(), ownerId, "审批事务测试",
                false, "MEETING_TO_TASKS", null);
        internal.claim(projectId, run.id(), WORKER, 0).orElseThrow();
        run = runs.findRun(projectId, run.id()).orElseThrow();
        AgentToolInvocationService.Outcome outcome = tools.invoke(run, 0,
                "call-" + UUID.randomUUID(), 1, 1, "create_task_after_approval",
                json.createObjectNode().put("title", title));
        assertThat(outcome.status()).isEqualTo("PENDING_APPROVAL");
        UUID proposalId = UUID.fromString(outcome.proposalId());
        AgentApprovalView approval = approvals.find(projectId, proposalId).orElseThrow();
        assertThat(approval.status()).isEqualTo("PENDING");
        UUID invocationId = jdbc.queryForObject("""
                select invocation_id from agent_tool_invocation where proposal_id=?
                """, UUID.class, proposalId);
        return new Pending(approval, invocationId);
    }

    private int taskCount(String title) {
        Integer count = jdbc.queryForObject(
                "select count(*) from project_task where project_id=? and title=?",
                Integer.class, projectId, title);
        return count == null ? 0 : count;
    }

    private String approvalStatus(UUID approvalId) {
        return jdbc.queryForObject("select status from agent_approval where id=?",
                String.class, approvalId);
    }

    private String ledgerStatus(UUID invocationId) {
        return jdbc.queryForObject("select status from agent_tool_invocation where invocation_id=?",
                String.class, invocationId);
    }

    private int auditCount() {
        Integer count = jdbc.queryForObject(
                "select count(*) from audit_log where project_id=?", Integer.class, projectId);
        return count == null ? 0 : count;
    }

    private int eventCount() {
        Integer count = jdbc.queryForObject(
                "select count(*) from project_event where project_id=?", Integer.class, projectId);
        return count == null ? 0 : count;
    }

    private String auditAction() {
        return jdbc.queryForObject("select action from audit_log where project_id=?",
                String.class, projectId);
    }

    private UUID auditEntityId() {
        return jdbc.queryForObject("select entity_id from audit_log where project_id=?",
                UUID.class, projectId);
    }

    private UUID projectEventEntityId() {
        return jdbc.queryForObject("""
                select entity_id from project_event where project_id=? and event_type='TASK_CREATED'
                """, UUID.class, projectId);
    }

    private int notificationCount(UUID userId) {
        Integer count = jdbc.queryForObject("""
                select count(*) from notification
                where project_id=? and user_id=? and source_event_id is not null
                """, Integer.class, projectId, userId);
        return count == null ? 0 : count;
    }
}
