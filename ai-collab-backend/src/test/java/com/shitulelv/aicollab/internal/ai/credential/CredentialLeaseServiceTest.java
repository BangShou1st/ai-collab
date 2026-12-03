package com.shitulelv.aicollab.internal.ai.credential;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.job.AiJobRecord;
import com.shitulelv.aicollab.agent.job.AiJobRepository;
import com.shitulelv.aicollab.agent.job.AiJobStatus;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelPurpose;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelSecretCipher;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProviderRepository;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService;
import com.shitulelv.aicollab.internal.ai.InternalAiClaims;
import com.shitulelv.aicollab.internal.ai.InternalAiTokenFilter;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenVerifier;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import com.shitulelv.aicollab.project.domain.model.ProjectRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 凭据租借（契约 §2、R1 §9.4）的非 Docker 单元测试：校验矩阵、purpose 映射、路由复用与共享模型兜底、
 * 响应形状与 no-store、日志不含明文 apiKey。真库审计行与 OutputCapture 端到端见
 * {@code CredentialLeaseIntegrationTest}（需要 Docker）。
 */
class CredentialLeaseServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final UUID USER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PROJECT = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TASK = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID PROVIDER = UUID.fromString("55555555-5555-5555-5555-555555555555");
    /** 明文哨兵：拼接构造，避免出现在任何扫描规则里。 */
    private static final String SECRET = "sk-test-" + "lease-sentinel-" + "7f3a9c2e41b8d605";
    private static final String CIPHERTEXT = "enc:opaque-ciphertext";

    private UserAiProviderService userProviders;
    private ModelSecretCipher secrets;
    private ProjectAccessGuard access;
    private AiJobRepository jobs;
    private CredentialLeaseRepository leases;
    private SharedAiProviderRepository shared;
    private CredentialLeaseService service;

    @BeforeEach
    void setUp() {
        userProviders = mock(UserAiProviderService.class);
        secrets = mock(ModelSecretCipher.class);
        access = mock(ProjectAccessGuard.class);
        jobs = mock(AiJobRepository.class);
        leases = mock(CredentialLeaseRepository.class);
        shared = mock(SharedAiProviderRepository.class);
        service = new CredentialLeaseService(userProviders, secrets, access, jobs, leases, shared, CLOCK);
        when(access.requireMember(PROJECT, USER)).thenReturn(ProjectRole.MEMBER);
        when(secrets.decrypt(CIPHERTEXT)).thenReturn(SECRET);
    }

    @Test
    void purposeMappingMatchesLegacyModelCallRoutes() {
        // P1 之前：query plan 不传 purpose → KNOWLEDGE_CHAT；记忆抽取显式传 AGENT。
        assertThat(LeasePurpose.QUERY_PLAN.routingPurpose()).contains(ModelPurpose.KNOWLEDGE_CHAT);
        assertThat(LeasePurpose.MEMORY_EXTRACTION.routingPurpose()).contains(ModelPurpose.AGENT);
        assertThat(LeasePurpose.KNOWLEDGE_CHAT.routingPurpose()).contains(ModelPurpose.KNOWLEDGE_CHAT);
        assertThat(LeasePurpose.AGENT.routingPurpose()).contains(ModelPurpose.AGENT);
        assertThat(LeasePurpose.PLANNING.routingPurpose()).contains(ModelPurpose.PLANNING);
        assertThat(LeasePurpose.EMBEDDING.routingPurpose()).isEmpty();
        assertThat(LeasePurpose.parse("query_plan")).isEmpty();
        assertThat(LeasePurpose.parse("QUERY_PLAN")).contains(LeasePurpose.QUERY_PLAN);
    }

    @Test
    void queryPlanLeaseResolvesUserRouteAndRecordsAuditRowWithoutSecret() {
        UserAiProvider provider = provider(ModelProviderType.ANTHROPIC, false);
        when(userProviders.resolve(USER, ModelPurpose.KNOWLEDGE_CHAT)).thenReturn(provider);

        CredentialLeaseService.Grant grant = service.lease(
                new CredentialLeaseService.Request(LeasePurpose.QUERY_PLAN, USER, PROJECT, null, null),
                queryPlanClaims());

        assertThat(grant.protocol()).isEqualTo("ANTHROPIC_MESSAGES");
        assertThat(grant.providerType()).isEqualTo("ANTHROPIC");
        assertThat(grant.apiKey()).isEqualTo(SECRET);
        assertThat(grant.model()).isEqualTo("model-x");
        assertThat(grant.capabilities()).containsExactly("STREAMING", "JSON");
        assertThat(grant.expiresAt()).isEqualTo(OffsetDateTime.ofInstant(Instant.ofEpochSecond(NOW + 300), ZoneOffset.UTC));
        assertThat(grant.toString()).doesNotContain(SECRET);
        verify(userProviders).requireSnapshotAuthorized(provider);

        ArgumentCaptor<CredentialLeaseRepository.LeaseRecord> row =
                ArgumentCaptor.forClass(CredentialLeaseRepository.LeaseRecord.class);
        verify(leases).insert(row.capture());
        assertThat(row.getValue().id()).isEqualTo(grant.leaseId());
        assertThat(row.getValue().providerId()).isEqualTo(PROVIDER);
        assertThat(row.getValue().providerType()).isEqualTo("ANTHROPIC");
        assertThat(row.getValue().purpose()).isEqualTo(LeasePurpose.QUERY_PLAN);
        assertThat(row.getValue().toString()).doesNotContain(SECRET).doesNotContain(CIPHERTEXT);
    }

    @Test
    void fallsBackToFirstPublishedSharedProviderLikeLegacyGateway() {
        when(userProviders.resolve(USER, ModelPurpose.AGENT))
                .thenThrow(new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE));
        SharedAiProvider embeddingOnly = shared(UUID.randomUUID(), EnumSet.of(ModelCapability.RERANK));
        SharedAiProvider chat = shared(PROVIDER, EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING));
        when(shared.findAllPublished()).thenReturn(List.of(embeddingOnly, chat));
        when(jobs.find(TASK)).thenReturn(Optional.of(job(AiJobStatus.RUNNING, 2L)));

        CredentialLeaseService.Grant grant = service.lease(
                new CredentialLeaseService.Request(LeasePurpose.MEMORY_EXTRACTION, USER, PROJECT, TASK, null),
                taskClaims(2L));

        assertThat(grant.protocol()).isEqualTo("OPENAI_CHAT");
        assertThat(grant.capabilities()).containsExactly("STREAMING");
        verify(userProviders).requireSnapshotAuthorized(any());
    }

    @Test
    void everyAuthorizationFailureIsForbiddenAndNeverTouchesCredentials() {
        when(jobs.find(TASK)).thenReturn(Optional.of(job(AiJobStatus.RUNNING, 2L)));
        UUID stranger = UUID.randomUUID();

        List<Runnable> attempts = List.of(
                // purpose 不在 purp 内
                () -> service.lease(req(LeasePurpose.AGENT, USER, PROJECT, null), queryPlanClaims()),
                // userId != uid
                () -> service.lease(req(LeasePurpose.QUERY_PLAN, stranger, PROJECT, null), queryPlanClaims()),
                // projectId != pid
                () -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, UUID.randomUUID(), null), queryPlanClaims()),
                // 缺 credentials:lease scope 由过滤器 401 拦截（契约 R2 §10.1），见 InternalAiP1ScopeFilterTest
                // purpose 非法
                () -> service.lease(req(null, USER, PROJECT, null), queryPlanClaims()),
                // taskId 与 tid 不一致
                () -> service.lease(req(LeasePurpose.MEMORY_EXTRACTION, USER, PROJECT, UUID.randomUUID()),
                        taskClaims(2L)),
                // epoch 不一致
                () -> service.lease(req(LeasePurpose.MEMORY_EXTRACTION, USER, PROJECT, TASK), taskClaims(1L)));
        for (Runnable attempt : attempts) {
            assertThatThrownBy(attempt::run).isInstanceOfSatisfying(CredentialLeaseException.class,
                    failure -> assertThat(failure.kind()).isEqualTo(CredentialLeaseException.Kind.FORBIDDEN));
        }

        // 任务不在 LEASED/RUNNING
        when(jobs.find(TASK)).thenReturn(Optional.of(job(AiJobStatus.QUEUED, 2L)));
        assertForbidden(() -> service.lease(req(LeasePurpose.MEMORY_EXTRACTION, USER, PROJECT, TASK), taskClaims(2L)));
        // 不是项目成员
        doThrow(new BusinessException(ErrorCode.PROJECT_NOT_FOUND)).when(access).requireMember(PROJECT, USER);
        assertForbidden(() -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, PROJECT, null), queryPlanClaims()));

        verify(secrets, never()).decrypt(any());
        verify(leases, never()).insert(any());
    }

    @Test
    void unresolvableProviderIsUnavailable() {
        when(userProviders.resolve(USER, ModelPurpose.KNOWLEDGE_CHAT))
                .thenThrow(new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE));
        when(shared.findAllPublished()).thenReturn(List.of());
        assertUnavailable(() -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, PROJECT, null), queryPlanClaims()));

        InternalAiClaims embedding = new InternalAiClaims(USER, PROJECT, Set.of("EMBEDDING"), null, null,
                Set.of(InternalTokenIssuer.SCOPE_CREDENTIALS_LEASE));
        assertUnavailable(() -> service.lease(req(LeasePurpose.EMBEDDING, USER, PROJECT, null), embedding));

        UserAiProvider revoked = provider(ModelProviderType.OPENAI_COMPATIBLE, false);
        doReturn(revoked).when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        doThrow(new BusinessException(ErrorCode.AI_MODEL_CREDENTIAL_INVALID))
                .when(userProviders).requireSnapshotAuthorized(revoked);
        assertUnavailable(() -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, PROJECT, null), queryPlanClaims()));
        verify(leases, never()).insert(any());
    }

    @Test
    void activePlanningAttemptCanLeaseGenerationEmbeddingAndRerank() {
        UUID planId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID generationId = UUID.randomUUID();
        long epoch = 4L;
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        NonChatLeaseRouter router = mock(NonChatLeaseRouter.class);
        service = new CredentialLeaseService(
                userProviders, secrets, access, jobs, leases, shared, router, jdbc, CLOCK);
        when(jdbc.queryForObject(any(String.class), eq(Boolean.class), any(Object[].class)))
                .thenReturn(Boolean.TRUE);
        when(jobs.findEmbeddingConfigForGeneration(generationId)).thenReturn(Optional.of(PROVIDER));
        NonChatLeaseRouter.Route route = new NonChatLeaseRouter.Route(
                PROVIDER, "OLLAMA", "OPENAI_EMBEDDINGS", "http://127.0.0.1:11434", null,
                "embedding-model", null, Map.of("dimensions", 1024, "batchSize", 32), List.of("EMBEDDING"));
        when(router.route(any(LeasePurpose.class), eq(PROJECT))).thenReturn(route);
        when(router.embedding(PROVIDER)).thenReturn(route);
        InternalAiClaims planningAttempt = InternalAiClaims.from(Map.of(
                InternalTokenIssuer.CLAIM_UID, USER.toString(),
                InternalTokenIssuer.CLAIM_PID, PROJECT.toString(),
                InternalTokenIssuer.CLAIM_PURP, List.of("PLANNING", "EMBEDDING", "RERANK"),
                InternalTokenIssuer.CLAIM_PLID, planId.toString(),
                InternalTokenIssuer.CLAIM_AID, attemptId.toString(),
                InternalTokenIssuer.CLAIM_EP, epoch,
                "scope", InternalTokenIssuer.planAttemptScope(attemptId) + " credentials:lease"));

        service.lease(new CredentialLeaseService.Request(
                LeasePurpose.EMBEDDING, USER, PROJECT, null, null, generationId), planningAttempt);
        service.lease(req(LeasePurpose.RERANK, USER, PROJECT, null), planningAttempt);

        verify(router).embedding(PROVIDER);
        verify(router).route(LeasePurpose.RERANK, PROJECT);
        verify(leases, org.mockito.Mockito.times(2)).insert(any());
        verify(jdbc, org.mockito.Mockito.times(2))
                .queryForObject(any(String.class), eq(Boolean.class), any(Object[].class));
    }

    @Test
    void stalePlanningAttemptCannotLeaseEmbeddingOrRerank() {
        UUID attemptId = UUID.randomUUID();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        NonChatLeaseRouter router = mock(NonChatLeaseRouter.class);
        service = new CredentialLeaseService(
                userProviders, secrets, access, jobs, leases, shared, router, jdbc, CLOCK);
        when(jdbc.queryForObject(any(String.class), eq(Boolean.class), any(Object[].class)))
                .thenReturn(Boolean.FALSE);
        InternalAiClaims planningAttempt = InternalAiClaims.from(Map.of(
                InternalTokenIssuer.CLAIM_UID, USER.toString(),
                InternalTokenIssuer.CLAIM_PID, PROJECT.toString(),
                InternalTokenIssuer.CLAIM_PURP, List.of("PLANNING", "EMBEDDING", "RERANK"),
                InternalTokenIssuer.CLAIM_PLID, UUID.randomUUID().toString(),
                InternalTokenIssuer.CLAIM_AID, attemptId.toString(),
                InternalTokenIssuer.CLAIM_EP, 4L,
                "scope", InternalTokenIssuer.planAttemptScope(attemptId) + " credentials:lease"));

        assertForbidden(() -> service.lease(
                req(LeasePurpose.RERANK, USER, PROJECT, null), planningAttempt));

        verify(router, never()).route(any(LeasePurpose.class), any());
        verify(leases, never()).insert(any());
    }

    @Test
    void outOfRangeGenerationParamsAreUnavailableNotClamped() {
        // 边界内：0、2、maxOutputTokens=1 都合法。
        CredentialLeaseService.requireParamsInRange(0.0, 1);
        CredentialLeaseService.requireParamsInRange(2.0, 4096);
        for (double badTemperature : new double[] {-0.01, 2.01, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertUnavailable(() -> CredentialLeaseService.requireParamsInRange(badTemperature, 4096));
        }
        for (int badMax : new int[] {0, -1}) {
            assertUnavailable(() -> CredentialLeaseService.requireParamsInRange(0.2, badMax));
        }

        // 走完整租借：越界提供商 → 503，且不解密、不落租借记录。
        UserAiProvider hot = withParams(provider(ModelProviderType.ANTHROPIC, false), 2.5, 4096);
        doReturn(hot).when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        assertThatThrownBy(() -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, PROJECT, null), queryPlanClaims()))
                .isInstanceOfSatisfying(CredentialLeaseException.class, failure -> {
                    assertThat(failure.kind()).isEqualTo(CredentialLeaseException.Kind.UNAVAILABLE);
                    assertThat(failure.getMessage()).contains("provider_params_invalid");
                });
        UserAiProvider zeroTokens = withParams(provider(ModelProviderType.ANTHROPIC, false), 0.2, 0);
        doReturn(zeroTokens).when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        assertUnavailable(() -> service.lease(req(LeasePurpose.QUERY_PLAN, USER, PROJECT, null), queryPlanClaims()));
        verify(secrets, never()).decrypt(any());
        verify(leases, never()).insert(any());
    }

    private static UserAiProvider withParams(UserAiProvider base, double temperature, int maxOutputTokens) {
        return new UserAiProvider(base.id(), base.userId(), base.name(), base.providerType(), base.baseUrl(),
                base.apiPath(), base.encryptedApiKey(), base.modelName(), base.enabled(), temperature,
                maxOutputTokens, base.capabilities(), base.isDefault(), base.createdAt(), base.updatedAt(),
                base.shared(), base.capabilityConfigVersion());
    }

    @Test
    void controllerReturnsCamelCaseNoStoreAndNeverLogsTheKey() throws Exception {
        when(userProviders.resolve(USER, ModelPurpose.KNOWLEDGE_CHAT))
                .thenReturn(provider(ModelProviderType.GEMINI, false));
        KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        InternalTokenIssuer issuer = new InternalTokenIssuer(keyPair.getPrivate(), "k1", 300, CLOCK);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CredentialLeaseController(service))
                .addFilters(new InternalAiTokenFilter(
                        new InternalTokenVerifier(Map.of("k1", keyPair.getPublic()), 60, CLOCK), new ObjectMapper()))
                .build();
        String token = issuer.issueQueryPlanToken(USER, PROJECT);
        String body = "{\"purpose\":\"QUERY_PLAN\",\"userId\":\"" + USER + "\",\"projectId\":\"" + PROJECT
                + "\",\"taskId\":null,\"runId\":null}";

        ListAppender<ILoggingEvent> appender = attach(CredentialLeaseService.class, CredentialLeaseController.class,
                InternalAiTokenFilter.class);
        MvcResult ok;
        try {
            ok = mvc.perform(post("/internal/ai/credentials/lease").header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                    .andExpect(jsonPath("$.protocol").value("GEMINI_GENERATE_CONTENT"))
                    .andExpect(jsonPath("$.providerType").value("GEMINI"))
                    .andExpect(jsonPath("$.baseUrl").value("https://api.example.test"))
                    .andExpect(jsonPath("$.apiKey").value(SECRET))
                    .andExpect(jsonPath("$.params.maxOutputTokens").value(4096))
                    .andExpect(jsonPath("$.expiresAt").value("2027-01-15T08:05:00Z"))
                    .andReturn();
            // 错 purpose → 403 LEASE_FORBIDDEN，同样 no-store。
            mvc.perform(post("/internal/ai/credentials/lease").header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON).content(body.replace("QUERY_PLAN", "AGENT")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("LEASE_FORBIDDEN"))
                    .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        } finally {
            detach(appender, CredentialLeaseService.class, CredentialLeaseController.class,
                    InternalAiTokenFilter.class);
        }
        assertThat(ok.getResponse().getContentAsString()).contains("\"leaseId\"");
        String logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertThat(logs).contains("leaseId=").contains("purpose=QUERY_PLAN").contains("model=model-x");
        assertThat(logs).doesNotContain(SECRET).doesNotContain(CIPHERTEXT).doesNotContain(token);
    }

    @Test
    void controllerMapsParamsInvalidToNonRetryable503WithoutLeakingValues() throws Exception {
        KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        InternalTokenIssuer issuer = new InternalTokenIssuer(keyPair.getPrivate(), "k1", 300, CLOCK);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CredentialLeaseController(service))
                .addFilters(new InternalAiTokenFilter(
                        new InternalTokenVerifier(Map.of("k1", keyPair.getPublic()), 60, CLOCK), new ObjectMapper()))
                .build();
        String token = issuer.issueQueryPlanToken(USER, PROJECT);
        String body = "{\"purpose\":\"QUERY_PLAN\",\"userId\":\"" + USER + "\",\"projectId\":\"" + PROJECT
                + "\",\"taskId\":null,\"runId\":null}";

        // temperature 越界（取一个不会偶然出现在固定文案里的值）→ 503 AI_PROVIDER_PARAMS_INVALID，retryable=false。
        doReturn(withParams(provider(ModelProviderType.ANTHROPIC, false), 2.75, 4096))
                .when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        MvcResult hot = mvc.perform(post("/internal/ai/credentials/lease").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_PROVIDER_PARAMS_INVALID"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andReturn();
        assertThat(hot.getResponse().getContentAsString())
                .doesNotContain("2.75").doesNotContain("4096").doesNotContain("provider_params_invalid")
                .doesNotContain(SECRET).doesNotContain(CIPHERTEXT).doesNotContain("apiKey");

        // maxOutputTokens 越界 → 同一错误码，不带参数值。
        doReturn(withParams(provider(ModelProviderType.ANTHROPIC, false), 0.2, -7))
                .when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        MvcResult zero = mvc.perform(post("/internal/ai/credentials/lease").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_PROVIDER_PARAMS_INVALID"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andReturn();
        assertThat(zero.getResponse().getContentAsString())
                .doesNotContain("-7").doesNotContain("0.2").doesNotContain(SECRET).doesNotContain(CIPHERTEXT);

        // 其他 503 原样保留：AI_PROVIDER_UNAVAILABLE + retryable=true。
        doThrow(new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE))
                .when(userProviders).resolve(USER, ModelPurpose.KNOWLEDGE_CHAT);
        when(shared.findAllPublished()).thenReturn(List.of());
        mvc.perform(post("/internal/ai/credentials/lease").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_PROVIDER_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true));

        assertThat(CredentialLeaseController.errorCodeOf(CredentialLeaseException.unavailable("provider_unusable")))
                .isEqualTo(com.shitulelv.aicollab.internal.ai.InternalAiErrorCode.AI_PROVIDER_UNAVAILABLE);
        assertThat(CredentialLeaseController.errorCodeOf(CredentialLeaseException.forbidden("provider_params_invalid")))
                .isEqualTo(com.shitulelv.aicollab.internal.ai.InternalAiErrorCode.LEASE_FORBIDDEN);
        verify(secrets, never()).decrypt(any());
        verify(leases, never()).insert(any());
    }

    // ---------- helpers ----------

    private static CredentialLeaseService.Request req(LeasePurpose purpose, UUID user, UUID project, UUID task) {
        return new CredentialLeaseService.Request(purpose, user, project, task, null);
    }

    private static InternalAiClaims queryPlanClaims() {
        return new InternalAiClaims(USER, PROJECT, Set.of("QUERY_PLAN"), null, null,
                Set.of("plan", "credentials:lease", "usage:report"));
    }

    private static InternalAiClaims taskClaims(long epoch) {
        return new InternalAiClaims(USER, PROJECT, Set.of("MEMORY_EXTRACTION"), TASK, epoch,
                Set.of("task:" + TASK, "credentials:lease", "usage:report"));
    }

    private static UserAiProvider provider(ModelProviderType type, boolean sharedFlag) {
        return new UserAiProvider(PROVIDER, USER, "p", type, "https://api.example.test", null, CIPHERTEXT,
                "model-x", true, 0.2, 4096,
                EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING, ModelCapability.STRUCTURED_OUTPUT),
                true, OffsetDateTime.now(CLOCK), OffsetDateTime.now(CLOCK), sharedFlag);
    }

    private static SharedAiProvider shared(UUID id, EnumSet<ModelCapability> capabilities) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        return new SharedAiProvider(id, UUID.randomUUID(), UUID.randomUUID(), "shared",
                ModelProviderType.OPENAI_COMPATIBLE, "https://shared.example.test", null, CIPHERTEXT, "model-x",
                true, SharedAiProvider.STATUS_PUBLISHED, 0.3, 2048, capabilities, 1L, now, now, now);
    }

    private static AiJobRecord job(AiJobStatus status, long epoch) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        return new AiJobRecord(TASK, PROJECT, "MEMORY_EXTRACTION", status, 1, "{}", 3, 1, epoch,
                UUID.randomUUID(), now.plusSeconds(60), null, null, null, USER, now, now, 1);
    }

    private static void assertForbidden(Runnable attempt) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(CredentialLeaseException.class,
                failure -> assertThat(failure.kind()).isEqualTo(CredentialLeaseException.Kind.FORBIDDEN));
    }

    private static void assertUnavailable(Runnable attempt) {
        assertThatThrownBy(attempt::run).isInstanceOfSatisfying(CredentialLeaseException.class,
                failure -> assertThat(failure.kind()).isEqualTo(CredentialLeaseException.Kind.UNAVAILABLE));
    }

    private static ListAppender<ILoggingEvent> attach(Class<?>... types) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        for (Class<?> type : types) {
            ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
        }
        return appender;
    }

    private static void detach(ListAppender<ILoggingEvent> appender, Class<?>... types) {
        for (Class<?> type : types) {
            ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
        }
    }
}
