package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventIngestService;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.application.view.AgentMessageView;
import com.shitulelv.aicollab.agent.application.AgentApprovalService;
import com.shitulelv.aicollab.agent.application.view.AgentApprovalView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.domain.model.AgentRunStatus;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.job.AgentRunCompensationJob;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4 控制面集成测试（契约 §8.1 用例 1/2/3/4/9，真实 PostgreSQL + Redis）：
 * 认领竞争、旧 epoch fencing、invocationId 幂等账本、事件 (runId, client_seq) 去重、
 * 审批重排队（epoch+1 + pendingResume）、终态收口与引用复核、补偿扫描重派发。
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "embedding.enabled=false",
        "chat.enabled=false",
        "planning.enabled=false",
        "memory.job.enabled=true",
        "security.jwt.secret=test-only-secret-with-at-least-thirty-two-characters",
        "model.config.master-key=test-only-master-key-for-integration-tests",
        "security.jwt.access-token-minutes=30",
        "agent.run.lease-duration=PT6M",
        // 该测试只验证控制面/审批事务语义，不启动 Broker：关闭 MQ 让测试门面接管，
        // 避免真实 RocketMQ 生产者连不上导致写操作 503。
        "project.event.mq.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("test")
class AgentRunControlPlanePostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final String MINIO_ACCESS_KEY = "p4-access";
    private static final String MINIO_SECRET_KEY = "p4-secret-key";

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> MINIO =
            new GenericContainer<>(com.shitulelv.aicollab.common.testing.MinioTestImage.IMAGE)
                    .withExposedPorts(9000)
                    .withEnv("MINIO_ROOT_USER", MINIO_ACCESS_KEY)
                    .withEnv("MINIO_ROOT_PASSWORD", MINIO_SECRET_KEY)
                    .withCommand("server", "/data")
                    .waitingFor(org.testcontainers.containers.wait.strategy.Wait
                            .forHttp("/minio/health/ready").forPort(9000));

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("storage.minio.endpoint",
                () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        registry.add("storage.minio.access-key", () -> MINIO_ACCESS_KEY);
        registry.add("storage.minio.secret-key", () -> MINIO_SECRET_KEY);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AgentRepository repository;
    @Autowired AgentRunInternalService internal;
    @Autowired AgentRunContextService context;
    @Autowired AgentRunFinishService finish;
    @Autowired AgentRunEventIngestService ingest;
    @Autowired AgentEventRepository eventRepository;
    @Autowired AgentInvocationLedger ledger;
    @Autowired AgentRunCompensationJob compensation;
    @Autowired AgentToolInvocationService tools;
    @Autowired AgentApprovalService approvals;
    @Autowired com.shitulelv.aicollab.agent.infrastructure.repository.AgentApprovalRepository approvalRepository;

    private static final String WORKER = "worker-p4-test";

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM agent_run_event");
        jdbc.update("DELETE FROM agent_tool_invocation");
        jdbc.update("DELETE FROM agent_run");
        jdbc.update("DELETE FROM agent_session");
        jdbc.update("DELETE FROM project_member");
        jdbc.update("DELETE FROM project");
        jdbc.update("DELETE FROM app_user");
    }

    /** 建用户/项目/会话/QUEUED 运行，返回 run（claim_version 初始 0）。 */
    private AgentRunView seedQueuedRun() {
        return seedQueuedRun("PROJECT_RESEARCH", "OWNER");
    }

    private AgentRunView seedQueuedRun(String skillCode, String role) {
        UUID ownerId = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, password_hash, display_name) VALUES (?, ?, ?, ?)",
                ownerId, "owner-" + ownerId.toString().substring(0, 8), "test-hash", "控制面测试用户");
        UUID projectId = UUID.randomUUID();
        jdbc.update("INSERT INTO project(id, name, owner_id, status, created_by) VALUES (?, ?, ?, 'PREPARING', ?)",
                projectId, "P4 控制面测试", ownerId, ownerId);
        jdbc.update("INSERT INTO project_member(project_id, user_id, role) VALUES (?, ?, ?)",
                projectId, ownerId, role);
        UUID sessionId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO agent_session(id, project_id, creator_id, title)
                VALUES (?, ?, ?, 'P4 控制面测试会话')
                """, sessionId, projectId, ownerId);
        jdbc.update("""
                INSERT INTO agent_run(id, session_id, project_id, requester_id, goal, status, skill_code,
                    claim_version)
                VALUES (?, ?, ?, ?, '调研风险', 'QUEUED', ?, 0)
                """, UUID.randomUUID(), sessionId, projectId, ownerId, skillCode);
        UUID runId = jdbc.queryForObject(
                "SELECT id FROM agent_run WHERE session_id=?", UUID.class, sessionId);
        return repository.findRun(projectId, runId).orElseThrow();
    }

    @Test
    void automaticScenarioWithoutPageContextAllowsApprovalWritesWithoutApplyingThem() throws Exception {
        AgentRunView run = claimFresh(seedQueuedRun(null, "OWNER"));

        JsonNode wireContext = context.buildContext(run);
        exportPythonContextContract(wireContext);
        JsonNode scenario = wireContext.path("scenario");
        assertThat(scenario.path("key").asText()).isEqualTo("PROJECT_RESEARCH");
        assertThat(scenario.path("writeEnabled").asBoolean()).isTrue();

        var read = tools.invoke(run, 0, "automatic-read", 1, 1, "get_project_overview",
                json.createObjectNode());
        assertThat(read.status()).isEqualTo("OK");
        assertThat(read.executed()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM agent_run_event
                WHERE run_id=? AND type IN ('TOOL_CALL_COMPLETED','TOOL_CALL_FAILED')
                """, Integer.class, run.id())).isEqualTo(1);
        JsonNode startedPayload = json.readTree(jdbc.queryForObject("""
                SELECT payload_json::text FROM agent_run_event
                WHERE run_id=? AND type='TOOL_CALL_STARTED'
                """, String.class, run.id()));
        JsonNode completedPayload = json.readTree(jdbc.queryForObject("""
                SELECT payload_json::text FROM agent_run_event
                WHERE run_id=? AND type='TOOL_CALL_COMPLETED'
                """, String.class, run.id()));
        assertThat(startedPayload.path("toolCallId").asText()).isEqualTo("automatic-read");
        assertThat(startedPayload.path("invocationId").asText()).isNotBlank();
        assertThat(completedPayload.path("callId").asText()).isEqualTo("automatic-read");
        assertThat(completedPayload.path("invocationId").asText())
                .isEqualTo(startedPayload.path("invocationId").asText());
        assertThat(completedPayload.path("status").asText()).isEqualTo("SUCCEEDED");

        // 同一模型调用恢复重放只回放账本结果；不得再次执行工具或追加第二条完成事件。
        var replayedRead = tools.invoke(run, 0, "automatic-read", 1, 1, "get_project_overview",
                json.createObjectNode());
        assertThat(replayedRead.status()).isEqualTo("OK");
        assertThat(replayedRead.executed()).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM agent_run_event
                WHERE run_id=? AND type IN ('TOOL_CALL_COMPLETED','TOOL_CALL_FAILED')
                """, Integer.class, run.id())).isEqualTo(1);

        AgentRunView currentRun = repository.findRun(run.projectId(), run.id()).orElseThrow();
        var write = tools.invoke(currentRun, 0, "automatic-write", 2, 1, "create_task_after_approval",
                json.createObjectNode().put("title", "审批前不得写入"));
        assertThat(write.status()).isEqualTo("PENDING_APPROVAL");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM project_task WHERE project_id=? AND title=?",
                Integer.class, run.projectId(), "审批前不得写入")).isZero();
    }

    @Test
    void requestUserInputRejectsAnEmptyQuestionAndPersistsThePromptWhenPresent() {
        AgentRunView invalidRun = claimFresh(seedQueuedRun());
        AgentToolInvocationService.Outcome invalid = tools.invoke(invalidRun, 0,
                "empty_user_question", 1, 1, "request_user_input",
                json.createObjectNode().put("question", "  "));

        assertThat(invalid.status()).isEqualTo("FAILED");
        assertThat(repository.findRun(invalidRun.projectId(), invalidRun.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.RUNNING);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM agent_run_event WHERE run_id=? AND type='WAITING_FOR_USER_INPUT'
                """, Integer.class, invalidRun.id())).isZero();

        AgentRunView validRun = claimFresh(seedQueuedRun());
        String question = "请补充任务截止日期。";
        AgentToolInvocationService.Outcome waiting = tools.invoke(validRun, 0,
                "valid_user_question", 1, 1, "request_user_input",
                json.createObjectNode().put("question", question));

        assertThat(waiting.status()).isEqualTo("PENDING_USER_INPUT");
        assertThat(waiting.question()).isEqualTo(question);
        assertThat(repository.findRun(validRun.projectId(), validRun.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.WAITING_FOR_USER_INPUT);
        assertThat(jdbc.queryForObject("""
                SELECT payload_json->>'question' FROM agent_run_event
                WHERE run_id=? AND type='WAITING_FOR_USER_INPUT'
                """, String.class, validRun.id())).isEqualTo(question);
    }

    /** Export the real Java context built from PostgreSQL so the worker contract gate validates it. */
    private void exportPythonContextContract(JsonNode wireContext) throws Exception {
        Path output = Path.of("target", "contracts", "agent-run-context-wire.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output, json.writeValueAsString(wireContext), StandardCharsets.UTF_8);
    }

    @Test
    void automaticScenarioUsesSavedPageRouteAndExplicitChoiceTakesPrecedence() {
        AgentRunView automatic = seedQueuedRun("", "OWNER");
        AgentRunView explicit = seedQueuedRun("WEEKLY_REPORT", "OWNER");
        jdbc.update("UPDATE agent_run SET page_context_json = CAST(? AS jsonb) WHERE id IN (?, ?)",
                "{\"route\":\"TASK_BOARD\"}", automatic.id(), explicit.id());

        JsonNode automaticScenario = context.buildContext(claimFresh(automatic)).path("scenario");
        assertThat(automaticScenario.path("key").asText()).isEqualTo("ITERATION_PLANNING");
        assertThat(automaticScenario.path("writeEnabled").asBoolean()).isTrue();

        JsonNode explicitScenario = context.buildContext(claimFresh(explicit)).path("scenario");
        assertThat(explicitScenario.path("key").asText()).isEqualTo("WEEKLY_REPORT");
        assertThat(explicitScenario.path("writeEnabled").asBoolean()).isTrue();
    }

    @Test
    void memberCannotSeeAnotherMembersPrivateApprovalProposal() {
        AgentRunView run = claimFresh(seedQueuedRun("MEETING_TO_TASKS", "OWNER"));
        var proposal = tools.invoke(run, 0, "private-proposal", 1, 1,
                "create_task_after_approval", json.createObjectNode().put("title", "私有会话提案"));
        assertThat(proposal.status()).isEqualTo("PENDING_APPROVAL");

        UUID memberId = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, password_hash, display_name) VALUES (?, ?, ?, ?)",
                memberId, "member-" + memberId.toString().substring(0, 8), "test-hash", "成员 B");
        jdbc.update("INSERT INTO project_member(project_id, user_id, role) VALUES (?, ?, 'MEMBER')",
                run.projectId(), memberId);

        assertThat(approvals.inbox(run.projectId(), memberId, null, null).items()).isEmpty();
        assertThat(approvals.inbox(run.projectId(), run.requesterId(), null, null).items())
                .hasSize(1);
    }

    @Test
    void finalAnswerCommitsWhenProjectEventBrokerIsUnavailable() {
        AgentRunView run = claimFresh(seedQueuedRun());
        ProjectEventPublicationService original = (ProjectEventPublicationService)
                ReflectionTestUtils.getField(finish, "projectEvents");
        ProjectEventPublicationService unavailable = org.mockito.Mockito.mock(
                ProjectEventPublicationService.class);
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE))
                .when(unavailable).publish(
                        org.mockito.ArgumentMatchers.any(ProjectEventDraft.class),
                        org.mockito.ArgumentMatchers.any(Runnable.class));
        ReflectionTestUtils.setField(finish, "projectEvents", unavailable);
        try {
            assertThat(finish.finishSuccess(run.projectId(), run.id(), 0, WORKER,
                    "MQ 不可用时仍保留的最终答案", json.createArrayNode(), 1,
                    10L, 5L, null, null)).isPresent();
            assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                    .isEqualTo(AgentRunStatus.SUCCEEDED);
            assertThat(jdbc.queryForObject(
                    "SELECT content FROM agent_message WHERE run_id=? AND role='ASSISTANT'",
                    String.class, run.id())).isEqualTo("MQ 不可用时仍保留的最终答案");
        } finally {
            ReflectionTestUtils.setField(finish, "projectEvents", original);
        }
    }

    // ------------------------------------------------------------- 用例 1：认领竞争

    @Test
    void claimRaceOnlyOneWinner() throws Exception {
        AgentRunView run = seedQueuedRun();
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        List<java.util.concurrent.Future<Boolean>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int workerIndex = i;
            futures.add(pool.submit(() -> {
                start.await();
                String workerId = WORKER + "-" + workerIndex;
                var claimed = internal.claim(run.projectId(), run.id(), workerId, 0);
                if (claimed.isPresent()) {
                    winners.incrementAndGet();
                    return true;
                }
                return false;
            }));
        }
        start.countDown();
        for (var future : futures) {
            future.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertThat(winners.get()).isEqualTo(1);
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.RUNNING);
    }

    // ---------------------------------------------------------- 用例 2：旧 epoch fencing

    @Test
    void staleEpochCallbacksAreRejected() {
        AgentRunView run = seedQueuedRun();
        long oldEpoch = internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow().epoch();
        // 补偿扫描语义：租约过期 → epoch+1 回 QUEUED，另一个 worker 认领
        jdbc.update("""
                UPDATE agent_run SET status='QUEUED', claim_version=claim_version+1,
                    lease_owner=NULL, lease_expires_at=NULL, updated_at=now(), version=version+1
                WHERE id=?
                """, run.id());
        long newEpoch = repository.claimVersionOf(run.projectId(), run.id());
        assertThat(newEpoch).isEqualTo(oldEpoch + 1);
        internal.claim(run.projectId(), run.id(), WORKER + "-new", newEpoch).orElseThrow();

        // 旧 epoch 的一切回调被拒（空 Optional = 409）
        assertThat(internal.heartbeat(run.projectId(), run.id(), oldEpoch, WORKER)).isEmpty();
        assertThat(internal.fail(run.projectId(), run.id(), oldEpoch, WORKER, "X", false)).isEmpty();
        assertThat(internal.completeSuspend(run.projectId(), run.id(), oldEpoch, WORKER,
                "WAITING_APPROVAL_SUSPENDED")).isEmpty();
        assertThat(internal.completeTerminal(run.projectId(), run.id(), oldEpoch, WORKER, "CANCELED")).isEmpty();
        // 新 worker 的回调仍正常
        assertThat(internal.heartbeat(run.projectId(), run.id(), newEpoch, WORKER + "-new")).isPresent();
    }

    // --------------------------------------------------- 用例 4：invocationId 幂等账本

    @Test
    void invocationLedgerDeduplicates() {
        AgentRunView run = seedQueuedRun();
        UUID invocationId = UUID.randomUUID();
        JsonNode arguments = json.createObjectNode().put("status", "OPEN");
        assertThat(ledger.reserve(run.id(), invocationId, invocationId.toString(), 1, 1,
                "list_tasks", arguments, 0, false)).isTrue();
        // 并发重复预订（唯一约束裁决）
        assertThat(ledger.reserve(run.id(), invocationId, invocationId.toString(), 1, 1,
                "list_tasks", arguments, 0, false)).isFalse();
        ledger.finalize(invocationId, "SUCCEEDED", json.createObjectNode().put("answer", "ok"), null);
        assertThat(ledger.find(invocationId).orElseThrow().status()).isEqualTo("SUCCEEDED");
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM agent_tool_invocation WHERE invocation_id=?", Integer.class, invocationId);
        assertThat(rows).isEqualTo(1);
    }

    // ----------------------------------------------- 用例 9：事件 (runId, client_seq) 去重

    @Test
    void eventIngestDeduplicatesRecoveryReplay() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        var payload = json.createObjectNode().put("modelCallId", "mc1");
        var batch = List.of(
                new AgentRunEventIngestService.ReportedEvent(1, AgentEventType.MODEL_STARTED, payload),
                new AgentRunEventIngestService.ReportedEvent(2, AgentEventType.MODEL_COMPLETED, payload));
        var first = ingest.ingest(run.projectId(), run.id(), batch, List.of());
        assertThat(first.persistedEvents()).isEqualTo(2);
        // 崩溃恢复重跑：同 client_seq 重放 → 去重跳过，不产生重复事件
        var replay = ingest.ingest(run.projectId(), run.id(), batch, List.of());
        assertThat(replay.persistedEvents()).isZero();
        // Java 单点分配的 sequence_no 仍单调
        var events = eventRepository.list(run.projectId(), run.id(), 0, 100);
        assertThat(events).hasSize(2);
        assertThat(events.get(0).sequence()).isLessThan(events.get(1).sequence());
    }

    // ---------------------------------------------------- 用例：审批重排队（契约 §5.4）

    /**
     * 挂起门禁边界：审批提案受理后 run 已是 WAITING_FOR_APPROVAL，worker 仍需
     * 上报 interrupt 之前缓存的事件并提交挂起收口；但工具调用必须继续被拒绝。
     */
    @Test
    void suspendedRunAcceptsEventsAndSuspendCompleteButRejectsToolInvocation() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        internal.markWaitingForApproval(run.projectId(), run.id());

        // 严格门禁（工具调用）拒绝挂起态
        assertThat(internal.gateMatches(run.projectId(), run.id(), 0, WORKER)).isFalse();
        // 挂起感知门禁（事件/挂起收口）放行同一 epoch 与租约
        assertThat(internal.gateMatchesSuspending(run.projectId(), run.id(), 0, WORKER)).isTrue();
        // 仍要求 epoch 与 worker 精确匹配：旧代次/其他 worker 不得写入
        assertThat(internal.gateMatchesSuspending(run.projectId(), run.id(), 1, WORKER)).isFalse();
        assertThat(internal.gateMatchesSuspending(run.projectId(), run.id(), 0, "other")).isFalse();

        var outcome = internal.completeSuspend(run.projectId(), run.id(), 0, WORKER,
                "WAITING_APPROVAL_SUSPENDED").orElseThrow();
        assertThat(outcome.acknowledged()).isTrue();
        assertThat(outcome.status()).isEqualTo(AgentRunStatus.WAITING_FOR_APPROVAL);
        // 挂起原因不一致时不确认（交回 worker 重新判定）
        assertThat(internal.completeSuspend(run.projectId(), run.id(), 0, WORKER,
                "WAITING_INPUT_SUSPENDED").orElseThrow().acknowledged()).isFalse();
    }

    @Test
    void approvalRequeueBumpsEpochAndWritesPendingResume() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        internal.markWaitingForApproval(run.projectId(), run.id());
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.WAITING_FOR_APPROVAL);

        var pendingResume = json.createObjectNode()
                .put("kind", "APPROVAL")
                .put("proposalId", UUID.randomUUID().toString())
                .put("proposalStatus", "APPROVED");
        var requeued = internal.requeueForDispatch(run.projectId(), run.id(),
                AgentRunStatus.WAITING_FOR_APPROVAL, pendingResume);
        assertThat(requeued).isPresent();
        assertThat(requeued.get().epoch()).isEqualTo(1L);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT pending_resume::text AS pr FROM agent_run WHERE id=?", run.id());
        assertThat((String) row.get("pr")).contains("APPROVED");

        // 已取消的运行重排队被拒（条件更新 0 行）
        jdbc.update("UPDATE agent_run SET status='CANCELED', finished_at=now() WHERE id=?", run.id());
        assertThat(internal.requeueForDispatch(run.projectId(), run.id(),
                AgentRunStatus.WAITING_FOR_APPROVAL, pendingResume)).isEmpty();
    }

    // ---------------------------------------------------------- 用例：终态收口与引用复核

    @Test
    void finishSuccessPersistsFinalMessageAndDropsUnverifiableCitations() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        var citations = json.createArrayNode();
        var citation = citations.addObject();
        citation.put("documentId", UUID.randomUUID().toString()); // 不存在的文档 → 复核丢弃
        citation.put("chunkNo", 1);
        citation.put("contentHash", "a".repeat(64));
        citation.put("bodySnapshotId", UUID.randomUUID().toString());
        var session = finish.finishSuccess(run.projectId(), run.id(), 0, WORKER,
                "最终回答。", citations, 3, 100L, 50L, "ollama", "qwen2.5:7b-instruct");
        assertThat(session).isPresent();
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.SUCCEEDED);
        Integer messages = jdbc.queryForObject(
                "SELECT count(*) FROM agent_message WHERE run_id=? AND role='ASSISTANT'",
                Integer.class, run.id());
        assertThat(messages).isEqualTo(1);
        Integer citationCount = jdbc.queryForObject(
                "SELECT jsonb_array_length(citations_json) FROM agent_message WHERE run_id=? AND role='ASSISTANT'",
                Integer.class, run.id());
        assertThat(citationCount).isZero(); // 不可验证身份全部丢弃
        // 终态幂等：重复收口 CAS 失败返回 empty
        assertThat(finish.finishSuccess(run.projectId(), run.id(), 0, WORKER,
                "重复收口", citations, 1, 0L, 0L, null, null)).isEmpty();
    }

    @Test
    void finishSuccessPersistsWorkerToolCountAndFiveHundredKContextWindow() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();

        var session = finish.finishSuccess(run.projectId(), run.id(), 0, WORKER,
                "已基于项目风险和文档证据给出完整回答。", json.createArrayNode(),
                4, 3, 12_000L, 2_000L, 0L,
                "MODAO", "deepseek-ai/DeepSeek-V4.1-Flash-1017",
                98_000, 500_000, 0, null);

        assertThat(session).isPresent();
        AgentRunView finished = repository.findRun(run.projectId(), run.id()).orElseThrow();
        assertThat(finished.toolCallsUsed()).isEqualTo(3);
        assertThat(finished.contextWindowTokens()).isEqualTo(500_000);
    }

    @Test
    void finishSuccessParsesPageNumberFromJsonMetadataText() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();

        UUID documentId = UUID.randomUUID();
        UUID snapshotId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        String contentHash = "b".repeat(64);
        jdbc.update("""
                INSERT INTO project_document(
                    id, project_id, display_name, original_filename, mime_type,
                    size_bytes, object_key, status, uploaded_by)
                VALUES (?, ?, 'PITR 资料', 'pitr.pdf', 'application/pdf',
                        512, ?, 'READY', ?)
                """, documentId, run.projectId(), "agent-citation-test-" + documentId,
                run.requesterId());
        jdbc.update("""
                INSERT INTO document_body(document_id, snapshot_id, original_content_hash, parse_version)
                VALUES (?, ?, ?, 'citation-test')
                """, documentId, snapshotId, contentHash);
        jdbc.update("""
                INSERT INTO document_body_chunk(
                    id, document_id, chunk_no, heading, content, content_hash, metadata)
                VALUES (?, ?, 1, '恢复目标', '恢复流程资料', ?, '{"pageNumber":7}'::jsonb)
                """, chunkId, documentId, contentHash);

        var citations = json.createArrayNode();
        citations.addObject()
                .put("documentId", documentId.toString())
                .put("chunkNo", 1)
                .put("contentHash", contentHash)
                .put("bodySnapshotId", snapshotId.toString())
                .put("quote", "恢复目标")
                .put("similarity", 0.91);

        assertThat(finish.finishSuccess(run.projectId(), run.id(), 0, WORKER,
                "恢复前先核对归档。", citations, 2, 80L, 20L, "openai", "test-model"))
                .isPresent();
        assertThat(jdbc.queryForObject("""
                SELECT citations_json -> 0 ->> 'pageNumber'
                FROM agent_message WHERE run_id=? AND role='ASSISTANT'
                """, String.class, run.id())).isEqualTo("7");
        assertThat(jdbc.queryForObject("""
                SELECT jsonb_typeof(citations_json -> 0 -> 'pageNumber')
                FROM agent_message WHERE run_id=? AND role='ASSISTANT'
                """, String.class, run.id())).isEqualTo("number");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE id=?", String.class, run.id()))
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void compactionAccountingAccumulatesAndContextOmitsSummarizedMessages() {
        AgentRunView first = seedQueuedRun();
        internal.claim(first.projectId(), first.id(), WORKER, 0).orElseThrow();
        assertThat(finish.finishSuccess(first.projectId(), first.id(), 0, WORKER,
                "第一轮总结", json.createArrayNode(), 1, 100L, 50L, 12L,
                "openai", "test-model", 200, 128_000, 1, "第一轮压缩摘要"))
                .isPresent();

        UUID sessionId = first.sessionId();
        assertThat(jdbc.queryForObject(
                "SELECT compaction_count FROM agent_session WHERE id=?", Integer.class, sessionId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT compaction_summary FROM agent_session WHERE id=?", String.class, sessionId))
                .isEqualTo("第一轮压缩摘要");

        AgentRunView second = repository.createRun(
                first.projectId(), sessionId, first.requesterId(), "后续补充问题", false, null, null);
        internal.claim(second.projectId(), second.id(), WORKER, 0).orElseThrow();
        assertThat(finish.finishSuccess(second.projectId(), second.id(), 0, WORKER,
                "第二轮回答", json.createArrayNode(), 1, 80L, 30L, 8L,
                "openai", "test-model", 180, 128_000, 1, "第二轮压缩摘要"))
                .isPresent();

        assertThat(jdbc.queryForObject(
                "SELECT compaction_count FROM agent_session WHERE id=?", Integer.class, sessionId))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT compaction_summary FROM agent_session WHERE id=?", String.class, sessionId))
                .isEqualTo("第二轮压缩摘要");

        AgentRunView third = repository.createRun(
                first.projectId(), sessionId, first.requesterId(), "压缩后新增问题", false, null, null);
        internal.claim(third.projectId(), third.id(), WORKER, 0).orElseThrow();
        assertThat(finish.finishSuccess(third.projectId(), third.id(), 0, WORKER,
                "压缩后的回答", json.createArrayNode(), 1, 60L, 20L, 4L,
                "openai", "test-model", 120, 128_000, 0, null))
                .isPresent();

        assertThat(jdbc.queryForObject(
                "SELECT compaction_count FROM agent_session WHERE id=?", Integer.class, sessionId))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT compaction_summary FROM agent_session WHERE id=?", String.class, sessionId))
                .isEqualTo("第二轮压缩摘要");
        List<AgentMessageView> activeMessages = repository.listMessagesForContext(
                first.projectId(), sessionId, 40);
        assertThat(activeMessages).extracting(AgentMessageView::content)
                .containsExactly("压缩后新增问题", "压缩后的回答")
                .doesNotContain("第一轮回答", "第二轮回答");
    }

    // ---------------------------------------------------------- 用例 3：补偿扫描

    @Test
    void compensationRequeuesExpiredLeaseWithEpochBump() {
        AgentRunView run = seedQueuedRun();
        long epoch = internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow().epoch();
        jdbc.update("UPDATE agent_run SET lease_expires_at=now() - interval '1 minute' WHERE id=?", run.id());
        var summary = compensation.scan();
        assertThat(summary.recovered()).isGreaterThanOrEqualTo(1);
        long bumped = repository.claimVersionOf(run.projectId(), run.id());
        assertThat(bumped).isEqualTo(epoch + 1);
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.QUEUED);
        assertThat(internal.claim(run.projectId(), run.id(), WORKER + "-2", bumped)).isPresent();
    }

    // ------------------------------- 阻断项 1：审批写只能在人工批准后执行，且恰好一次

    /** 提案阶段必须零业务写入：任务表无新行，账本只到 PENDING + proposalId。 */
    @Test
    void approvalWriteProposalHasZeroBusinessWrites() {
        AgentRunView run = claimFresh(seedQueuedRun("MEETING_TO_TASKS", "OWNER"));
        Integer before = jdbc.queryForObject(
                "SELECT count(*) FROM project_task WHERE project_id=?", Integer.class, run.projectId());

        AgentToolInvocationService.Outcome outcome = tools.invoke(run, 0,
                "call_proposal_only_1", 1, 1, "create_task_after_approval",
                json.createObjectNode().put("title", "审批前不得写入"));

        assertThat(outcome.status()).isEqualTo("PENDING_APPROVAL");
        assertThat(outcome.proposalId()).isNotBlank();
        Integer after = jdbc.queryForObject(
                "SELECT count(*) FROM project_task WHERE project_id=?", Integer.class, run.projectId());
        assertThat(after).isEqualTo(before);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT status, proposal_id, dispatch_started_at FROM agent_tool_invocation
                WHERE invocation_id=?""", ledgerInvocationId("call_proposal_only_1"));
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("proposal_id")).isNotNull();
        assertThat(row.get("dispatch_started_at")).isNull();
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.WAITING_FOR_APPROVAL);

        // 恢复重发同一 invocationId：回放 PENDING_APPROVAL，不产生第二个提案、不执行写
        AgentToolInvocationService.Outcome replay = tools.invoke(run, 0,
                "call_proposal_only_1", 1, 1, "create_task_after_approval",
                json.createObjectNode().put("title", "审批前不得写入"));
        assertThat(replay.status()).isEqualTo("PENDING_APPROVAL");
        assertThat(replay.executed()).isFalse();
        Integer proposals = jdbc.queryForObject(
                "SELECT count(*) FROM agent_approval WHERE run_id=?", Integer.class, run.id());
        assertThat(proposals).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM project_task WHERE project_id=?", Integer.class, run.projectId()))
                .isEqualTo(before);
    }

    /** 人工批准后恰好一次：业务写 1 行、账本收口、run 重排队（epoch+1）并写 pendingResume。 */
    @Test
    void approvalExecutesExactlyOnceAndResumesRun() {
        AgentRunView run = claimFresh(seedQueuedRun("MEETING_TO_TASKS", "OWNER"));
        AgentToolInvocationService.Outcome pending = tools.invoke(run, 0,
                "call_approve_once_1", 1, 1, "create_task_after_approval",
                json.createObjectNode().put("title", "批准后创建的任务"));
        AgentApprovalView proposal = approvalRepository.find(run.projectId(), UUID.fromString(pending.proposalId()))
                .orElseThrow();

        UUID idempotency = UUID.randomUUID();
        approvals.approve(run.projectId(), proposal.id(), run.requesterId(), proposal.nonce(),
                idempotency, proposal.revision());

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM project_task WHERE project_id=? AND title='批准后创建的任务'
                """, Integer.class, run.projectId())).isEqualTo(1);
        assertThat(ledger.find(ledgerInvocationId("call_approve_once_1")).orElseThrow().status())
                .isEqualTo("SUCCEEDED");
        Map<String, Object> resumed = jdbc.queryForMap("""
                SELECT status, claim_version, pending_resume::text AS pending FROM agent_run WHERE id=?
                """, run.id());
        assertThat(resumed.get("status")).isEqualTo("QUEUED");
        assertThat(((Number) resumed.get("claim_version")).longValue()).isEqualTo(1L);
        assertThat((String) resumed.get("pending")).contains("APPROVED");

        // 同一批准请求重放（同 nonce + idempotencyKey）不重复执行业务写
        AgentApprovalView again = approvals.approve(run.projectId(), proposal.id(), run.requesterId(),
                proposal.nonce(), idempotency, proposal.revision());
        assertThat(again.status()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM project_task WHERE project_id=? AND title='批准后创建的任务'
                """, Integer.class, run.projectId())).isEqualTo(1);
    }

    /** 拒绝后零写入：业务表无新行、账本 REJECTED、run 重排队并携带 REJECTED 续跑载荷。 */
    @Test
    void rejectionHasZeroWritesAndResumesRun() {
        AgentRunView run = claimFresh(seedQueuedRun("MEETING_TO_TASKS", "OWNER"));
        Integer before = jdbc.queryForObject(
                "SELECT count(*) FROM project_task WHERE project_id=?", Integer.class, run.projectId());
        AgentToolInvocationService.Outcome pending = tools.invoke(run, 0,
                "call_reject_1", 1, 1, "create_task_after_approval",
                json.createObjectNode().put("title", "被拒绝的任务"));
        AgentApprovalView proposal = approvalRepository.find(run.projectId(), UUID.fromString(pending.proposalId()))
                .orElseThrow();

        approvals.reject(run.projectId(), proposal.id(), run.requesterId(), proposal.nonce(),
                UUID.randomUUID(), "不符合发布范围", proposal.revision());

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM project_task WHERE project_id=?", Integer.class, run.projectId()))
                .isEqualTo(before);
        assertThat(ledger.find(ledgerInvocationId("call_reject_1")).orElseThrow().status())
                .isEqualTo("REJECTED");
        Map<String, Object> resumed = jdbc.queryForMap("""
                SELECT status, pending_resume::text AS pending FROM agent_run WHERE id=?
                """, run.id());
        assertThat(resumed.get("status")).isEqualTo("QUEUED");
        assertThat((String) resumed.get("pending")).contains("REJECTED");
    }

    /** 挂起收口门禁：状态与 outcome 不一致时不确认，一致时幂等确认且不改状态。 */
    @Test
    void suspendAcknowledgementRequiresMatchingState() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        // 仍是 RUNNING：声明"审批挂起"必须被拒（不得把 RUNNING 误报为已挂起）
        assertThat(internal.completeSuspend(run.projectId(), run.id(), 0, WORKER,
                "WAITING_APPROVAL_SUSPENDED").orElseThrow().acknowledged()).isFalse();
        internal.markWaitingForApproval(run.projectId(), run.id());
        assertThat(internal.completeSuspend(run.projectId(), run.id(), 0, WORKER,
                "WAITING_APPROVAL_SUSPENDED").orElseThrow().acknowledged()).isTrue();
        assertThat(internal.completeSuspend(run.projectId(), run.id(), 0, WORKER,
                "WAITING_APPROVAL_SUSPENDED").orElseThrow().acknowledged()).isTrue();
        assertThat(repository.findRun(run.projectId(), run.id()).orElseThrow().status())
                .isEqualTo(AgentRunStatus.WAITING_FOR_APPROVAL);
    }

    /**
     * 契约 §5.4.3 顺序：claim → context 读 pendingResume。claim 不得提前清空载荷，
     * 否则 worker 拿到的是 {@code kind=NONE}，审批结果在读取前就丢失。
     */
    @Test
    void claimKeepsPendingResumeUntilExecutionWindowCloses() {
        AgentRunView run = seedQueuedRun();
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        internal.markWaitingForApproval(run.projectId(), run.id());
        var pendingResume = json.createObjectNode()
                .put("kind", "APPROVAL")
                .put("proposalStatus", "APPROVED");
        assertThat(internal.requeueForDispatch(run.projectId(), run.id(),
                AgentRunStatus.WAITING_FOR_APPROVAL, pendingResume)).isPresent();

        long nextEpoch = internal.claim(run.projectId(), run.id(), WORKER, 1)
                .orElseThrow().epoch();
        assertThat(jdbc.queryForObject(
                "SELECT pending_resume::text FROM agent_run WHERE id=?", String.class, run.id()))
                .contains("APPROVED");

        // 执行窗口正常收口后一次性消费，避免崩溃恢复重放已执行的审批结果。
        assertThat(finish.finishSuccess(run.projectId(), run.id(), nextEpoch, WORKER,
                "已完成。", json.createArrayNode(), 1, 0L, 0L, null, null)).isPresent();
        assertThat(jdbc.queryForObject(
                "SELECT pending_resume::text FROM agent_run WHERE id=?", String.class, run.id()))
                .isNull();
    }

    @Test
    void pausedContinuationPersistsMessageAndResumePayloadWithoutChangingGoalState() throws Exception {
        AgentRunView run = claimFresh(seedQueuedRun());
        assertThat(internal.completeTerminal(run.projectId(), run.id(), 0, WORKER, "PAUSED"))
                .get().extracting(AgentRunInternalService.CompleteOutcome::status)
                .isEqualTo(AgentRunStatus.PAUSED);

        String workingStateBefore = jdbc.queryForObject(
                "SELECT working_state::text FROM agent_session WHERE id=?", String.class, run.sessionId());
        AgentRunView queued = repository.requestResume(run.projectId(), run.id());
        String continuation = "重点补上 K8s 和 SkyWalking 部分，继续吧";
        UUID messageId = repository.recordPausedContinuation(
                run.projectId(), run.sessionId(), run.id(), continuation);

        assertThat(queued.status()).isEqualTo(AgentRunStatus.QUEUED);
        assertThat(jdbc.queryForObject(
                "SELECT content FROM agent_message WHERE id=? AND role='USER'", String.class, messageId))
                .isEqualTo(continuation);
        JsonNode pending = json.readTree(jdbc.queryForObject(
                "SELECT pending_resume::text FROM agent_run WHERE id=?", String.class, run.id()));
        assertThat(pending.path("kind").asText()).isEqualTo("PAUSED_CONTINUATION");
        assertThat(pending.path("userMessageId").asText()).isEqualTo(messageId.toString());
        assertThat(pending.path("userAnswer").asText()).isEqualTo(continuation);
        assertThat(repository.hasPendingPausedContinuation(run.projectId(), run.id(), continuation)).isTrue();

        String workingStateAfter = jdbc.queryForObject(
                "SELECT working_state::text FROM agent_session WHERE id=?", String.class, run.sessionId());
        assertThat(workingStateAfter).isEqualTo(workingStateBefore);
        JsonNode workerContext = context.buildContext(repository.findRun(run.projectId(), run.id()).orElseThrow());
        assertThat(workerContext.path("pendingResume").path("kind").asText())
                .isEqualTo("PAUSED_CONTINUATION");
        assertThat(workerContext.path("pendingResume").path("userMessageId").asText())
                .isEqualTo(messageId.toString());
    }

    /** 崩溃接管：未派发的旧代 PENDING 行可被新代原子接管；已派发的不接管。 */
    @Test
    void ledgerReservationTakeoverOnlyWithoutDispatchEvidence() {
        AgentRunView run = seedQueuedRun();
        UUID invId = UUID.randomUUID();
        assertThat(ledger.reserve(run.id(), invId, invId.toString(), 1, 1, "list_tasks",
                json.createObjectNode(), 1, false)).isTrue();
        assertThat(ledger.reserve(run.id(), invId, invId.toString(), 1, 1, "list_tasks",
                json.createObjectNode(), 1, false)).isFalse();
        assertThat(ledger.reserve(run.id(), invId, invId.toString(), 1, 1, "list_tasks",
                json.createObjectNode(), 2, false)).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT reservation_epoch FROM agent_tool_invocation WHERE invocation_id=?",
                Integer.class, invId)).isEqualTo(2);

        UUID dispatched = UUID.randomUUID();
        assertThat(ledger.reserve(run.id(), dispatched, dispatched.toString(), 2, 2,
                "start_task_plan", json.createObjectNode(), 2, true)).isTrue();
        assertThat(ledger.reserve(run.id(), dispatched, dispatched.toString(), 2, 2,
                "start_task_plan", json.createObjectNode(), 3, false)).isFalse();
    }

    private UUID ledgerInvocationId(String key) {
        List<UUID> rows = jdbc.queryForList("""
                SELECT invocation_id FROM agent_tool_invocation WHERE tool_call_id=?
                """, UUID.class, key);
        return rows.getFirst();
    }

    /** claim 后重读运行行（版本/状态已推进，提案校验需要最新 version）。 */
    private AgentRunView claimFresh(AgentRunView run) {
        internal.claim(run.projectId(), run.id(), WORKER, 0).orElseThrow();
        return repository.findRun(run.projectId(), run.id()).orElseThrow();
    }
}
