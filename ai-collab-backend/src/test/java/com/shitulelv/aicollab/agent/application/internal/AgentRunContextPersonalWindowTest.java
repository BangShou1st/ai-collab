package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.agent.application.runtime.AgentContextBudget;
import com.shitulelv.aicollab.agent.application.runtime.AgentContextProperties;
import com.shitulelv.aicollab.agent.application.runtime.AgentMemoryCacheService;
import com.shitulelv.aicollab.agent.application.runtime.ModelWindowResolver;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.infrastructure.tool.AgentToolRegistry;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.model.profile.ModelProfileService;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * V113 个人上下文窗口透传：{@code AgentRunContextService} 必须把
 * {@code UserAiProvider.contextWindowTokens()} 传给 {@link ModelWindowResolver}，
 * 让用户声明的窗口覆盖 50K 保守回退，并下发同一组 H/T/L。
 */
class AgentRunContextPersonalWindowTest {

    private static final AgentContextProperties PROPERTIES = AgentContextProperties.defaults();

    @Test
    void personalWindowOverridesConservativeFallbackAndDrivesHTL() {
        AgentRunContextService service = service();
        UserAiProvider provider = provider(200_000);

        AgentContextBudget.Budget budget = ReflectionTestUtils.invokeMethod(
                service, "contextBudget", null, provider);

        assertThat(budget).isNotNull();
        assertThat(budget.conservativeMode()).isFalse();
        // H = 200000 - 出站输出预留 1200 - 安全余量 2000
        assertThat(budget.hardInputTokens()).isEqualTo(196_800);
        assertThat(budget.softTriggerTokens()).isEqualTo(167_280);
        assertThat(budget.compactionTargetTokens()).isEqualTo(83_640);
        assertThat(budget.binding()).isEqualTo(AgentContextBudget.BINDING_MODEL_WINDOW);
        assertThat(ReflectionTestUtils.<Integer>invokeMethod(
                service, "modelWindowTokens", provider, budget)).isEqualTo(200_000);
    }

    @Test
    void fiveHundredKWindowIsNotDegradedToFiftyK() {
        AgentRunContextService service = service();
        UserAiProvider provider = provider(500_000);

        AgentContextBudget.Budget budget = ReflectionTestUtils.invokeMethod(
                service, "contextBudget", null, provider);

        assertThat(budget).isNotNull();
        assertThat(budget.conservativeMode()).isFalse();
        assertThat(budget.hardInputTokens()).isEqualTo(496_800);
        assertThat(budget.softTriggerTokens()).isEqualTo(422_280);
        assertThat(budget.compactionTargetTokens()).isEqualTo(211_140);
        assertThat(ReflectionTestUtils.<Integer>invokeMethod(
                service, "modelWindowTokens", provider, budget)).isEqualTo(500_000);
    }

    @Test
    void missingPersonalWindowKeepsFiftyThousandConservativeFallback() {
        AgentRunContextService service = service();
        UserAiProvider provider = provider(null);

        AgentContextBudget.Budget budget = ReflectionTestUtils.invokeMethod(
                service, "contextBudget", null, provider);

        assertThat(budget).isNotNull();
        assertThat(budget.conservativeMode()).isTrue();
        assertThat(budget.hardInputTokens())
                .isEqualTo(AgentContextBudget.UNKNOWN_WINDOW_FALLBACK_TOKENS);
        assertThat(budget.softTriggerTokens()).isEqualTo(42_500);
        assertThat(budget.compactionTargetTokens()).isEqualTo(21_250);
        assertThat(budget.binding()).isEqualTo(AgentContextBudget.BINDING_PER_REQUEST_CAP);
        assertThat(ReflectionTestUtils.<Integer>invokeMethod(
                service, "modelWindowTokens", provider, budget)).isEqualTo(50_000);
    }

    private static AgentRunContextService service() {
        ModelWindowResolver resolver = new ModelWindowResolver(
                mock(ModelProfileService.class), PROPERTIES);
        return new AgentRunContextService(
                mock(AgentRepository.class),
                mock(AgentEventRepository.class),
                mock(AgentToolRegistry.class),
                mock(AgentRunScenarioResolver.class),
                mock(DocumentRepository.class),
                mock(AgentMemoryService.class),
                mock(AgentMemoryCacheService.class),
                PROPERTIES,
                resolver,
                mock(UserAiProviderService.class),
                mock(ProjectAccessGuard.class),
                mock(JdbcTemplate.class),
                new ObjectMapper());
    }

    private static UserAiProvider provider(Integer contextWindowTokens) {
        OffsetDateTime now = OffsetDateTime.now();
        return new UserAiProvider(UUID.randomUUID(), UUID.randomUUID(), "personal",
                ModelProviderType.OPENAI_COMPATIBLE, "https://gateway.example/v1",
                "/chat/completions", "encrypted-key", "gpt-4o", true, 0.2, 1_200,
                EnumSet.of(ModelCapability.CHAT), true, now, now, false, 0,
                contextWindowTokens);
    }
}
