package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.domain.model.AgentPageContext;
import com.shitulelv.aicollab.agent.domain.model.AgentScenario;
import com.shitulelv.aicollab.agent.domain.model.AgentScenarioRegistry;
import org.springframework.stereotype.Component;

/** 用运行中保存的选择和页面上下文统一解析场景。 */
@Component
class AgentRunScenarioResolver {

    private final AgentScenarioRegistry scenarios;
    private final ObjectMapper json;

    AgentRunScenarioResolver(AgentScenarioRegistry scenarios, ObjectMapper json) {
        this.scenarios = scenarios;
        this.json = json;
    }

    AgentScenario resolve(AgentRunView run) {
        String explicitCode = run.skillCode();
        if (explicitCode != null && !explicitCode.isBlank()) {
            return scenarios.select(explicitCode, null);
        }

        AgentPageContext page = null;
        if (run.pageContextJson() != null) {
            try {
                page = json.readValue(run.pageContextJson(), AgentPageContext.class);
            } catch (JsonProcessingException ignored) {
                // 历史页面快照无法读取时，按缺少页面上下文处理。
            }
        }
        return scenarios.select(null, page);
    }
}
