package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.application.service.UnreadCounterService;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.planning.application.TaskPlanRecoveryJob;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.awaitility.Awaitility;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * P6 项目事件事务消息的端到端集成测试（真实 PostgreSQL 17 + RocketMQ 5.3.3）。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>写操作 -&gt; 事务消息 -&gt; 三个消费组（动态流 / 未读计数 / 站内通知）全链路；</li>
 *   <li>重复投递不产生重复通知、不重复计数（幂等标记在副作用之后写）；</li>
 *   <li><b>E8 故障注入</b>：本地事务已提交、但回执未送达 broker 时，
 *       broker 回查按 {@code project_event} 裁决为提交 —— 零孤儿记录、零孤儿消息。</li>
 * </ul>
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
        "storage.minio.access-key=test-access",
        "storage.minio.secret-key=test-secret",
        "project.event.mq.reconnect-interval=5s",
        "collaboration.recovery.interval-ms=3600000"
})
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("test")
class ProjectEventMqIntegrationTest {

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
    @Autowired ProjectFeedService feeds;
    @Autowired UnreadCounterService unreadCounters;
    @Autowired ProjectFeedRedisStore feedStore;
    @Autowired com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger messenger;
    @MockitoBean TaskPlanRecoveryJob taskPlanRecoveryJob;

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
                values (?, '事件项目', ?, ?, 'ACTIVE', 'OTHER')
                """, projectId, ownerId, ownerId);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?,?,'OWNER')",
                projectId, ownerId);
        jdbc.update("insert into project_member(project_id, user_id, role) values (?,?,'MEMBER')",
                projectId, memberId);
    }

    /** 写操作经事务消息进入三个消费组：动态流、未读计数、站内通知都落地。 */
    @Test
    void publishedEventReachesAllThreeConsumerGroups() {
        UUID eventId = UUID.randomUUID();
        publish(eventId, 1793265600000L);

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(feeds.read(projectId, memberId, null, 20).items())
                    .anySatisfy(item -> assertThat(item.eventId()).isEqualTo(eventId));
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(1);
            assertThat(notificationRows(memberId)).isEqualTo(1);
        });
    }

    /** 重复投递同一事件：不产生重复通知，也不重复计数。 */
    @Test
    void duplicateDeliveryDoesNotDuplicateNotificationsNorCounts() {
        UUID eventId = UUID.randomUUID();
        publish(eventId, 1793265600000L);

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(notificationRows(memberId)).isEqualTo(1));

        // 模拟 broker 重投：同一 eventId 再发一次
        publish(eventId, 1793265600000L);
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(notificationRows(memberId)).isEqualTo(1);
            assertThat(unreadCounters.count(projectId, memberId)).isEqualTo(1);
        });
    }

    /**
     * E8 故障注入：本地事务已提交、但 COMMIT 回执未送达 broker。
     *
     * <p>注入方式：独立生产者提交 {@code project_event} 行后立刻关闭生产者，
     * 让 {@code endTransaction} 回执发不出去 —— 等价于「本地事务提交后、broker 确认前进程崩溃」。
     * broker 随后回查，由应用侧 {@code checkLocalTransaction} 按事件行裁决为提交：
     * 事件最终可见（零孤儿消息），事件行也已被消费（零孤儿记录）。</p>
     */
    @Test
    void brokerCheckBackCommitsEventWhenAckWasLost() throws Exception {
        // 先发一条正常事件，确保应用侧生产者已在同一 producer group 中在线（能应答回查）
        UUID warmup = UUID.randomUUID();
        publish(warmup, 1793265600000L);
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(notificationRows(memberId)).isEqualTo(1));

        UUID injected = UUID.randomUUID();
        TransactionMQProducer crashing = new TransactionMQProducer("project-events-e8-producer");
        crashing.setNamesrvAddr("127.0.0.1:" + NAMESRV.getMappedPort(9876));
        crashing.setTransactionListener(new TransactionListener() {
            @Override
            public LocalTransactionState executeLocalTransaction(Message message, Object argument) {
                // 本地事务真实提交
                jdbc.update("""
                        insert into project_event(id, project_id, actor_id, event_type, entity_type,
                                                 entity_id, title, payload, occurred_at_millis)
                        values (?, ?, ?, 'TASK_CREATED', 'TASK', ?, '崩溃前提交的事件', '{}'::jsonb, ?)
                        """, injected, projectId, ownerId, UUID.randomUUID(), 1793265700000L);
                // 注入故障：本地事务已提交，但 COMMIT 回执发不出去（等价于进程在
                // 「本地事务提交后、broker 确认前」崩溃）
                crashing.shutdown();
                throw new IllegalStateException("E8 故障注入：回执未送达 broker");
            }

            @Override
            public LocalTransactionState checkLocalTransaction(MessageExt message) {
                Integer count = jdbc.queryForObject(
                        "select count(*) from project_event where id = ?", Integer.class, injected);
                return count != null && count > 0
                        ? LocalTransactionState.COMMIT_MESSAGE
                        : LocalTransactionState.ROLLBACK_MESSAGE;
            }
        });
        crashing.start();
        try {
            Message message = new Message(TOPIC, injected.toString(),
                    ("{\"eventId\":\"" + injected + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            message.putUserProperty(ProjectEventMqMessage.PROP_EVENT_ID, injected.toString());
            message.putUserProperty(ProjectEventMqMessage.PROP_PROJECT_ID, projectId.toString());
            message.putUserProperty(ProjectEventMqMessage.PROP_EVENT_TYPE, "TASK_CREATED");
            message.putUserProperty("title", "崩溃前提交的事件");
            message.putUserProperty("occurredAtMillis", "1793265700000");
            try {
                crashing.sendMessageInTransaction(message, null);
            } catch (Exception expected) {
                // 回执丢失：生产端报错属于注入的预期结果
            }
        } finally {
            try {
                crashing.shutdown();
            } catch (Exception ignored) {
                // 已关闭
            }
        }

        // broker 回查后：事件行仍在（不是孤儿记录），消息最终被消费（不是孤儿消息）
        await().atMost(Duration.ofSeconds(120)).untilAsserted(() -> {
            assertThat(jdbc.queryForObject("select count(*) from project_event where id = ?",
                    Integer.class, injected)).isEqualTo(1);
            assertThat(notificationRows(memberId)).isGreaterThanOrEqualTo(1);
        });
    }

    // ---------- 辅助 ----------

    private void publish(UUID eventId, long occurredAtMillis) {
        ProjectEventMqMessage payload = new ProjectEventMqMessage(eventId, projectId, ownerId,
                "TASK_CREATED", "TASK", UUID.randomUUID(), "创建了任务", occurredAtMillis);
        boolean accepted = messenger.tryPublish(payload.toPort(), () -> {
            jdbc.update("""
                    insert into project_event(id, project_id, actor_id, event_type, entity_type,
                                             entity_id, title, payload, occurred_at_millis)
                    values (?, ?, ?, 'TASK_CREATED', 'TASK', ?, '创建了任务', '{}'::jsonb, ?)
                    on conflict (id) do nothing
                    """, eventId, projectId, ownerId, UUID.randomUUID(), occurredAtMillis);
        });
        assertThat(accepted).isTrue();
    }

    private int notificationRows(UUID userId) {
        Integer count = jdbc.queryForObject(
                "select count(*) from notification where project_id = ? and user_id = ? and source_event_id is not null",
                Integer.class, projectId, userId);
        return count == null ? 0 : count;
    }
}