package com.shitulelv.aicollab.agent.infrastructure.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.agent.domain.tool.AgentTool;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolContext;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolDefinition;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolExecutionSafety;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Claude 风格 L2 记忆深读：模型先看 L1 目录，再按需读取单条完整正文。 */
@Component
public class GetProjectMemoryAgentTool implements AgentTool {

    private final AgentMemoryService memories;
    private final ObjectMapper json;

    public GetProjectMemoryAgentTool(AgentMemoryService memories, ObjectMapper json) {
        this.memories = memories;
        this.json = json;
    }

    @Override
    public String name() {
        return "get_project_memory";
    }

    @Override
    public boolean writesBusinessData() {
        return false;
    }

    @Override
    public AgentToolExecutionSafety executionSafety() {
        return AgentToolExecutionSafety.SAFE_READ;
    }

    @Override
    public AgentToolDefinition definition() {
        return AgentToolDefinition.fromJson(name(),
                "按 memoryId 深读当前项目的一条召回安全记忆（完整正文、来源类型与来源 ID）",
                """
                {"type":"object","additionalProperties":false,
                 "required":["memoryId"],
                 "properties":{"memoryId":{"type":"string","format":"uuid"}}}
                """, false);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
        UUID memoryId;
        try {
            memoryId = UUID.fromString(arguments.path("memoryId").asText());
        } catch (RuntimeException invalid) {
            return AgentToolResult.failed("INVALID_ARGUMENTS", "memoryId 必须是 UUID", false);
        }
        return memories.findForMember(context.projectId(), memoryId, context.userId())
                .map(memory -> new AgentToolResult(json.valueToTree(memory), List.of(), List.of()))
                .orElseGet(() -> AgentToolResult.failed(
                        "AGENT_MEMORY_NOT_FOUND", "记忆不存在、不可召回或不属于当前项目", false));
    }
}
