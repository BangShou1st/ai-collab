package com.shitulelv.aicollab.planning.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.retrieval.SeedEvidenceInput;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import com.shitulelv.aicollab.planning.api.CreateTaskPlanRequest;
import com.shitulelv.aicollab.planning.api.PartialRegenerateRequest;
import com.shitulelv.aicollab.planning.api.internal.PlanningAttemptResultRequest;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptInternalService;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptResultService;
import com.shitulelv.aicollab.planning.domain.PlanMilestone;
import com.shitulelv.aicollab.planning.domain.PlanTask;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraft;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftNormalizer;
import com.shitulelv.aicollab.planning.domain.TaskPlanDraftValidator;
import com.shitulelv.aicollab.planning.domain.TaskPlanStatus;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanEventRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanIssueRepository;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.ai.PlanningDispatchProperties;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P5 规划控制面真库测试：认领/进度/终检落库/取消 fencing/局部 patch 保留未选中字段。
 */
@Testcontainers(disabledWithoutDocker = true)
class PlanningAttemptControlPlanePostgresIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    static JdbcTemplate jdbc;
    static ObjectMapper json;
    static TaskPlanRepository plans;
    static PlanningAttemptRepository attempts;
    static TaskPlanIssueRepository issues;
    static TaskPlanVersionCommitService commits;
    static TaskPlanDraftValidator validator;
    static TaskPlanDraftNormalizer normalizer;
    static PlanningAttemptInternalService internal;
    static PlanningAttemptResultService results;
    static TaskPlanPartialRepairService partial;
    static InternalTokenIssuer tokens;
    static TransactionTemplate tx;

    @BeforeAll
    static void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        json = new ObjectMapper().findAndRegisterModules();
        plans = new TaskPlanRepository(jdbc, json);
        attempts = new PlanningAttemptRepository(jdbc);
        issues = new TaskPlanIssueRepository(jdbc, json);
        commits = new TaskPlanVersionCommitService(plans, issues,
                new TaskPlanEventRepository(jdbc, json));
        validator = new TaskPlanDraftValidator();
        normalizer = new TaskPlanDraftNormalizer();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        var pair = generator.generateKeyPair();
        tokens = new InternalTokenIssuer(pair.getPrivate(), "k1", 300);
        PlanningDispatchProperties properties = new PlanningDispatchProperties(
                Duration.ofMinutes(3), Duration.ofMinutes(10), Duration.ofSeconds(60),
                Duration.ofSeconds(15), Duration.ofSeconds(10), 5, 100, 4);
        internal = new PlanningAttemptInternalService(
                plans, attempts, properties, tokens, json);
        TaskPlanContextAssembler contexts = mock(TaskPlanContextAssembler.class);
        when(contexts.effectiveMaxSources()).thenReturn(12);
        when(contexts.sourceCodepointBudget()).thenReturn(16_000);
        results = new PlanningAttemptResultService(plans, attempts, internal,
                mock(com.shitulelv.aicollab.retrieval.application.EvidenceVerificationService.class),
                mock(DocumentRepository.class), validator, normalizer,
                new GenerationOutcomeDecider(), commits, contexts,
                new TaskPlanRepairPatchParser(json), new TaskPlanRepairPatchApplier(), json);
        ProjectAccessGuard access = mock(ProjectAccessGuard.class);
        partial = new TaskPlanPartialRepairService(access, plans, attempts, issues,
                validator, jdbc, mock(PlanningGenerationQuotaService.class),
                mock(PlanningAttemptThrottle.class), new TaskPlanActionPolicy(),
                event -> { }, json);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    void fullResultWritesTwoVersionsAndDuplicateCallbackIsIdempotent() {
        Fixture fixture = fixture("full");
        TaskPlanRecord plan = createPlan(fixture);
        UUID attemptId = plan.activeAttemptId();
        assertThat(internal.claim(fixture.projectId(), plan.id(), attemptId, "worker", 0))
                .isPresent();

        PlanningAttemptResultRequest request = resultRequest(
                "FULL_GENERATION", "worker", 0, skeleton(), completeDraft(), null);
        Map<String, Object> first = results.accept(fixture.projectId(), plan.id(),
                attemptId, 0, "worker", request);
        Map<String, Object> second = results.accept(fixture.projectId(), plan.id(),
                attemptId, 0, "worker", request);

        TaskPlanRecord finished = plans.require(fixture.projectId(), plan.id());
        assertThat(finished.status()).isEqualTo(TaskPlanStatus.READY);
        assertThat(finished.activeAttemptId()).isNull();
        assertThat(first).isEqualTo(second);
        assertThat(plans.versions(fixture.projectId(), plan.id())).hasSize(2);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ai_task_plan_attempt
                WHERE plan_id=? AND status='SUCCESS'
                """, Integer.class, plan.id())).isEqualTo(1);
    }

    @Test
    void progressAdvancesPlanAndHeartbeatExposesCancellation() {
        Fixture fixture = fixture("progress");
        TaskPlanRecord plan = createPlan(fixture);
        UUID attemptId = plan.activeAttemptId();
        assertThat(internal.claim(fixture.projectId(), plan.id(), attemptId, "worker", 0))
                .isPresent();
        internal.progress(fixture.projectId(), plan.id(), attemptId, 0, "worker",
                "DETAIL", 1, 2, "batch 1");
        assertThat(plans.require(fixture.projectId(), plan.id()).status())
                .isEqualTo(TaskPlanStatus.DETAIL_GENERATING);
        assertThat(internal.heartbeat(fixture.projectId(), plan.id(), attemptId,
                0, "worker")).isPresent();
    }

    @Test
    void canceledAttemptRejectsLateResult() {
        Fixture fixture = fixture("cancel");
        TaskPlanRecord plan = createPlan(fixture);
        UUID attemptId = plan.activeAttemptId();
        assertThat(internal.claim(fixture.projectId(), plan.id(), attemptId, "worker", 0))
                .isPresent();
        plans.cancel(fixture.projectId(), plan.id());

        assertThatThrownBy(() -> results.accept(fixture.projectId(), plan.id(), attemptId,
                0, "worker", resultRequest("FULL_GENERATION", "worker", 0,
                        skeleton(), completeDraft(), null)))
                .isInstanceOf(PlanningAttemptInternalService.StalePlanningAttemptException.class);
        assertThat(plans.require(fixture.projectId(), plan.id()).status())
                .isEqualTo(TaskPlanStatus.CANCELED);
        assertThat(plans.versions(fixture.projectId(), plan.id())).isEmpty();
    }

    @Test
    void partialPatchKeepsUnselectedFieldsAndRejectsStaleBase() {
        Fixture fixture = fixture("partial");
        TaskPlanRecord plan = createPlan(fixture);
        UUID skeletonVersion = plans.appendGeneratedVersion(fixture.projectId(), plan.id(),
                plan.generationSeq(), plan.activeAttemptId(),
                TaskPlanStatus.SKELETON_GENERATING, "AI_SKELETON", null,
                domainDraft(), fixture.userId(), validator.validate(
                        plans.validationContext(plan), domainDraft(),
                        TaskPlanDraftValidator.ValidationMode.AI_SKELETON),
                TaskPlanStatus.DETAIL_GENERATING);
        assertThat(skeletonVersion).isNotNull();
        jdbc.update("""
                UPDATE ai_task_plan SET status='READY',active_attempt_id=NULL
                WHERE id=?
                """, plan.id());

        PartialRegenerateRequest request = new PartialRegenerateRequest(
                skeletonVersion, 1, List.of("t1"), java.util.Set.of("description"),
                java.util.Set.of(), List.of(),
                PartialRegenerateRequest.REGENERATE_SELECTED_TASK_DETAILS);
        TaskPlanRecord repairing = tx.execute(status -> partial.start(
                fixture.projectId(), plan.id(), request, fixture.userId()));
        UUID attemptId = repairing.activeAttemptId();
        assertThat(internal.claim(fixture.projectId(), plan.id(), attemptId, "worker", 0))
                .isPresent();

        ObjectNode patch = json.createObjectNode();
        patch.putArray("milestonePatches");
        patch.putArray("taskPatches").addObject()
                .put("tempKey", "t1")
                .put("description", "只改描述");
        PlanningAttemptResultRequest result = new PlanningAttemptResultRequest(
                1, 0L, "worker", "PARTIAL_REPAIR", null, null, patch,
                List.of(), List.of(), metrics(), json.createObjectNode());
        results.accept(fixture.projectId(), plan.id(), attemptId, 0, "worker", result);

        TaskPlanRecord after = plans.require(fixture.projectId(), plan.id());
        TaskPlanDraft draft = plans.draft(plans.requireVersion(
                fixture.projectId(), plan.id(), after.latestVersionId()));
        PlanTask task = draft.tasks().getFirst();
        assertThat(task.description()).isEqualTo("只改描述");
        assertThat(task.title()).isEqualTo("任务一");
        assertThat(task.objective()).isEqualTo("目标一");
        assertThat(task.startDate()).isEqualTo(LocalDate.now().plusDays(2));
        assertThat(task.dueDate()).isEqualTo(LocalDate.now().plusDays(5));

        assertThat(results.accept(fixture.projectId(), plan.id(), attemptId,
                0, "worker", result)).containsEntry("status", "SUCCESS");
    }

    private static Fixture fixture(String tag) {
        UUID userId = insertUser(tag);
        UUID projectId = insertProject(tag, userId);
        insertMember(projectId, userId, "OWNER");
        return new Fixture(projectId, userId);
    }

    private static TaskPlanRecord createPlan(Fixture fixture) {
        return plans.create(fixture.projectId(), fixture.userId(),
                new CreateTaskPlanRequest("规划 " + UUID.randomUUID(), "发布计划目标",
                        "两周内完成", LocalDate.now().plusDays(1),
                        LocalDate.now().plusDays(30), 10, List.of()));
    }

    private static PlanningAttemptResultRequest resultRequest(String mode, String worker,
            long epoch, JsonNode skeleton, JsonNode draft, JsonNode patch) {
        return new PlanningAttemptResultRequest(1, epoch, worker, mode, skeleton, draft,
                patch, List.of(), List.of(), metrics(), json.createObjectNode());
    }

    private static PlanningAttemptResultRequest.MetricsWire metrics() {
        return new PlanningAttemptResultRequest.MetricsWire(
                "fake-provider", "fake-model", 12L, 20, 30);
    }

    private static JsonNode skeleton() {
        ObjectNode root = json.createObjectNode();
        root.put("summary", "发布计划");
        root.putArray("assumptions");
        root.putArray("risks");
        ArrayNode milestones = root.putArray("milestones");
        milestones.addObject().put("tempKey", "m1").put("title", "发布准备")
                .put("objective", "完成上线准备")
                .put("targetDate", LocalDate.now().plusDays(20).toString())
                .put("sortOrder", 0);
        ArrayNode tasks = root.putArray("tasks");
        tasks.addObject().put("tempKey", "t1").put("milestoneTempKey", "m1")
                .put("title", "任务一").put("objective", "目标一").put("sortOrder", 0);
        return root;
    }

    private static JsonNode completeDraft() {
        ObjectNode root = (ObjectNode) skeleton();
        ObjectNode milestone = (ObjectNode) root.withArray("milestones").get(0);
        milestone.put("description", "发布准备阶段");
        milestone.putArray("sourceRefs");
        ObjectNode task = (ObjectNode) root.withArray("tasks").get(0);
        task.put("description", "原始任务描述");
        task.put("priority", "HIGH");
        task.put("estimatedHours", new BigDecimal("4"));
        task.put("startDate", LocalDate.now().plusDays(2).toString());
        task.put("dueDate", LocalDate.now().plusDays(5).toString());
        task.putNull("suggestedAssigneeId");
        task.putArray("dependencyTempKeys");
        task.putArray("sourceRefs");
        root.putArray("sources");
        return root;
    }

    private static TaskPlanDraft domainDraft() {
        PlanMilestone milestone = new PlanMilestone("m1", "发布准备", "完成上线准备",
                "发布准备阶段", LocalDate.now().plusDays(20), 0, List.of());
        PlanTask task = new PlanTask("t1", "m1", "任务一", "目标一",
                "原始任务描述", "HIGH", new BigDecimal("4"),
                LocalDate.now().plusDays(2), LocalDate.now().plusDays(5),
                null, null, List.of(), List.of(), 0);
        return new TaskPlanDraft("发布计划", List.of(), List.of(),
                List.of(milestone), List.of(task), List.of());
    }

    private static UUID insertUser(String tag) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO app_user(id,username,password_hash,display_name)
                VALUES (?,?,?,?)
                """, id, "p5-" + tag + "-" + id.toString().substring(0, 8),
                "test-only-hash", "P5 " + tag);
        return id;
    }

    private static UUID insertProject(String name, UUID ownerId) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO project(id,name,owner_id,created_by,start_date,due_date)
                VALUES (?,?,?,?,?,?)
                """, id, "P5 " + name, ownerId, ownerId,
                LocalDate.now().minusDays(10), LocalDate.now().plusDays(60));
        return id;
    }

    private static void insertMember(UUID projectId, UUID userId, String role) {
        jdbc.update("""
                INSERT INTO project_member(project_id,user_id,role)
                VALUES (?,?,?)
                """, projectId, userId, role);
    }

    private record Fixture(UUID projectId, UUID userId) {
    }
}
