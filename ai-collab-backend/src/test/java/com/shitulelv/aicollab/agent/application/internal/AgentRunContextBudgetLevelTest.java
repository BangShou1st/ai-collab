package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.domain.policy.AgentSessionBudgetPolicy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 契约 §3.5 会话预算水位的跨服务映射回归：领域枚举（NONE|FINALIZE|EXHAUSTED）必须
 * 映射到 OK|FINALIZE|EXHAUSTED，不能把内部 NONE 命名泄漏给 Python worker
 * （曾导致 worker 侧 AGENT_CONTEXT_INVALID 直接失败）。
 */
class AgentRunContextBudgetLevelTest {

    @Test
    void mapsDomainLevelsToFrozenContractValues() {
        assertThat(AgentRunContextService.contractBudgetLevel(AgentSessionBudgetPolicy.Level.NONE))
                .isEqualTo("OK");
        assertThat(AgentRunContextService.contractBudgetLevel(AgentSessionBudgetPolicy.Level.FINALIZE))
                .isEqualTo("FINALIZE");
        assertThat(AgentRunContextService.contractBudgetLevel(AgentSessionBudgetPolicy.Level.EXHAUSTED))
                .isEqualTo("EXHAUSTED");
    }

    @Test
    void javaContextBudgetJsonUsesPythonSessionBudgetEnumValues() {
        ObjectMapper json = new ObjectMapper();
        var context = json.createObjectNode();
        var budget = context.putObject("budget");
        budget.put("sessionBudgetLevel", AgentRunContextService.contractBudgetLevel(
                AgentSessionBudgetPolicy.Level.FINALIZE));
        context.putObject("sessionBudget").put("level", AgentRunContextService.contractBudgetLevel(
                AgentSessionBudgetPolicy.Level.FINALIZE));

        assertThat(context.path("budget").path("sessionBudgetLevel").asText()).isEqualTo("FINALIZE");
        assertThat(context.path("sessionBudget").path("level").asText()).isEqualTo("FINALIZE");
    }
}
