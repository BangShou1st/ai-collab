package com.shitulelv.aicollab.agent.infrastructure.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shitulelv.aicollab.agent.domain.model.AgentExecutionContext;
import com.shitulelv.aicollab.agent.domain.model.AgentScenario;
import com.shitulelv.aicollab.agent.domain.tool.AgentTool;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolContext;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolDefinition;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class AgentToolRegistry {
    private static final Set<String> WRITE_PROPOSAL_ROLES = Set.of(
            "OWNER", "ADMIN", "MEMBER", "SUPERVISOR");
    /** 供执行校验（P4 起 tool-invocations 端点）与测试复核暴露/执行一致性。 */
    public static Set<String> baseReadOnlyTools() {
        return Set.copyOf(BASE_READ_ONLY_TOOLS);
    }

    /** 受限子研究场景判定（原协调器的 childScope 识别逻辑内联，供执行端授予集合复核使用）。 */
    public static boolean isChildResearchScenario(com.shitulelv.aicollab.agent.domain.model.AgentScenario scenario) {
        return scenario != null && scenario.childScope();
    }
    private final Map<String, AgentTool> tools;
    private final List<AgentToolProvider> providers;

    public AgentToolRegistry(List<AgentTool> tools) {
        this(tools, List.of());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentToolRegistry(List<AgentTool> tools, List<AgentToolProvider> providers) {
        Map<String, AgentTool> indexed = new LinkedHashMap<>();
        for (AgentTool tool : tools) {
            if (tool == null || tool.name() == null || tool.name().isBlank()
                    || indexed.putIfAbsent(tool.name(), tool) != null) {
                throw new IllegalArgumentException("Agent 工具名不能为空或重复");
            }
        }
        this.tools = Map.copyOf(indexed);
        this.providers = List.copyOf(providers);
    }

    public Optional<AgentTool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public Optional<AgentTool> find(String name, AgentExecutionContext context) {
        AgentTool internal = tools.get(name);
        if (internal != null) return Optional.of(internal);
        return providers.stream().flatMap(provider -> provider.tools(context).stream())
                .filter(tool -> tool.name().equals(name)).findFirst();
    }

    public Set<String> names() {
        return tools.keySet();
    }

    /**
     * 返回所有注册工具名（用于测试断言）。
     */
    public Set<String> registeredToolNames() {
        return tools.keySet();
    }

    public Set<String> namesFor(AgentToolContext context) {
        return tools.values().stream()
                .filter(tool -> allowed(tool, context))
                .map(AgentTool::name)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public List<AgentToolDefinition> definitionsFor(AgentToolContext context) {
        return tools.values().stream()
                .filter(tool -> allowed(tool, context))
                .map(AgentToolRegistry::definitionFor)
                .sorted(java.util.Comparator.comparing(AgentToolDefinition::name))
                .toList();
    }

    /**
     * 跨场景基础只读集合：所有 Scenario 的有效工具集合 = 基础只读集合 ∪ Scenario 追加授予。
     * 场景自动选择只决定提示与建议工具，不再因为命中某个场景就阻断必要的跨资料只读；
     * 业务写工具与外部工具仍按场景、角色、协议与运行范围过滤。
     */
    private static final Set<String> BASE_READ_ONLY_TOOLS = java.util.Set.of(
            "get_project_overview", "get_project_dashboard",
            "list_tasks", "get_task", "list_milestones", "list_project_members",
            "list_task_plans", "get_task_plan", "get_task_plan_progress",
            "list_project_documents", "get_document_outline", "read_document_section",
            "search_project_knowledge",
            "list_project_memories", "get_project_memory", "analyze_project_risks", "check_project_progress",
            "list_recent_audit_summaries", "draft_weekly_report",
            DocumentResearchDelegateAgentTool.NAME);

    /**
     * 获取 Scenario 允许且角色有权限的工具定义。
     * 主运行有效集合 = （基础只读集合 ∪ Scenario 追加授予 ∪ 澄清工具）∩ 角色/运行范围允许。
     * 受限子研究场景（depth>0 委派）不并入基础只读集合：子运行严格按自己的授予集合暴露，
     * 基础集合只为扩大主运行跨场景资料能力，不允许把任务/记忆/统计工具重新带给子运行。
     * 暴露与执行校验共用本入口（tool-invocations 以同一 exposed 列表校验），
     * 不存在“模型看得到、执行阶段同一静态规则却拒绝”的契约漂移。
     */
    public List<AgentToolDefinition> definitionsFor(AgentExecutionContext context, AgentScenario scenario) {
        return definitionsFor(context, scenario, null);
    }

    /**
     * 单一权威工具裁决：根运行按真实项目 RBAC 暴露全部内置工具 + 已启用的只读 MCP；
     * 受限子运行只暴露 Scenario 授予的只读工具。写工具仍由执行端审批/受控写约束。
     *
     * <p>Context 下发与 tool-invocations 执行校验必须同时调用本方法/本方法的对象版本，
     * 不再按 Scenario 白名单裁剪根运行（修复 SUPERVISOR 与通用 Agent 误过滤）。</p>
     */
    public List<AgentTool> resolveEffectiveToolObjects(
            AgentExecutionContext context, AgentScenario scenario) {
        AgentToolContext toolCtx = toToolContext(context);
        boolean child = context.depth() > 0 || (scenario != null && scenario.childScope());
        java.util.stream.Stream<AgentTool> internal = tools.values().stream()
                .filter(tool -> allowed(tool, toolCtx))
                .filter(tool -> !child || (!tool.writesBusinessData()
                        && scenario != null && scenario.grantedTools().contains(tool.name())));
        java.util.stream.Stream<AgentTool> external = child
                ? java.util.stream.Stream.empty()
                : providers.stream()
                        .flatMap(provider -> provider.tools(context).stream())
                        .filter(tool -> !tool.writesBusinessData());
        return java.util.stream.Stream.concat(internal, external)
                .collect(java.util.stream.Collectors.toMap(
                        AgentTool::name, tool -> tool, (left, right) -> left,
                        java.util.LinkedHashMap::new))
                .values().stream()
                .sorted(java.util.Comparator.comparing(AgentTool::name))
                .toList();
    }

    public List<AgentToolDefinition> resolveEffectiveTools(
            AgentExecutionContext context, AgentScenario scenario) {
        return resolveEffectiveToolObjects(context, scenario).stream()
                .map(AgentToolRegistry::definitionFor)
                .toList();
    }

    public Optional<AgentTool> resolveEffectiveTool(
            String name, AgentExecutionContext context, AgentScenario scenario) {
        return resolveEffectiveToolObjects(context, scenario).stream()
                .filter(tool -> tool.name().equals(name))
                .findFirst();
    }

    public void checkEffectivePolicy(AgentTool tool, AgentExecutionContext context,
            AgentScenario scenario) {
        checkPolicy(tool, toToolContext(context));
        boolean exposed = resolveEffectiveToolObjects(context, scenario).stream()
                .anyMatch(candidate -> candidate.name().equals(tool.name()));
        if (!exposed) {
            throw new IllegalArgumentException("当前 Agent 运行未授权该工具");
        }
    }

    public List<AgentToolDefinition> definitionsFor(
            AgentExecutionContext context, AgentScenario scenario, String explicitScenarioCode) {
        AgentToolContext toolCtx = toToolContext(context);
        boolean explicitIterationPlanning = "ITERATION_PLANNING".equals(explicitScenarioCode)
                && "ITERATION_PLANNING".equals(scenario.code());
        boolean childResearchScenario = scenario != null && scenario.childScope();
        java.util.stream.Stream<AgentTool> internal = tools.values().stream()
                .filter(tool -> allowed(tool, toolCtx))
                .filter(tool -> !(tool instanceof com.shitulelv.aicollab.agent.domain.tool.ControlledWriteAgentTool)
                        || explicitIterationPlanning)
                .filter(tool -> childResearchScenario
                        ? scenario.grantedTools().contains(tool.name())
                        : BASE_READ_ONLY_TOOLS.contains(tool.name())
                                || scenario.grantedTools().contains(tool.name())
                                || RequestUserInputAgentTool.NAME.equals(tool.name()));
        java.util.stream.Stream<AgentTool> external = allowsExternal(scenario)
                ? providers.stream().flatMap(provider -> provider.tools(context).stream())
                : java.util.stream.Stream.empty();
        return java.util.stream.Stream.concat(internal, external)
                .map(AgentToolRegistry::definitionFor)
                .sorted(java.util.Comparator.comparing(AgentToolDefinition::name))
                .toList();
    }

    private static boolean allowsExternal(AgentScenario scenario) {
        return scenario.allowExternalTools();
    }

    private static AgentToolDefinition definitionFor(AgentTool tool) {
        AgentToolDefinition definition = tool.definition();
        if (!(tool instanceof com.shitulelv.aicollab.agent.domain.tool.ApprovalWriteAgentTool)
                || !definition.inputSchema().isObject()) {
            return definition;
        }
        ObjectNode schema = (ObjectNode) definition.inputSchema().deepCopy();
        schema.put("x-approval-patch", true);
        ObjectNode properties = schema.withObject("properties");
        if (!properties.has("approvalId")) {
            ObjectNode approvalId = properties.putObject("approvalId");
            approvalId.put("type", "string");
            approvalId.put("format", "uuid");
            approvalId.put("description", "仅修订可信上下文中的 PENDING 提案时填写；新建时不要填写");
        }
        return new AgentToolDefinition(
                definition.name(), definition.description(), schema, definition.writesBusinessData());
    }

    /**
     * 检查工具是否允许使用。
     */
    public void checkPolicy(AgentTool tool, AgentToolContext context) {
        if (tool == null || context == null) {
            throw new IllegalArgumentException("工具或上下文为空");
        }
        if (!allowed(tool, context)) {
            throw new IllegalArgumentException("当前 Agent 运行不允许业务写工具");
        }
    }

    /**
     * 将 AgentExecutionContext 转换为 AgentToolContext。
     */
    public static AgentToolContext toToolContext(AgentExecutionContext ctx) {
        return new AgentToolContext(
                ctx.runId(),
                ctx.projectId(),
                ctx.requesterId(),
                ctx.projectRole(),
                ctx.scheduled(),
                ctx.depth(),
                null,
                null,
                ctx.page());
    }

    private static boolean allowed(AgentTool tool, AgentToolContext context) {
        if (tool instanceof com.shitulelv.aicollab.agent.domain.tool.ControlledWriteAgentTool)
            return context.depth()==0 && !context.scheduled() && Set.of("OWNER","ADMIN").contains(context.role());
        // document_research 委派不是业务写，但只允许根运行的非定时调用发起：
        // 子运行（depth>0）不得再委派（最多一层），定时运行不自动派生子运行
        if (tool instanceof DocumentResearchDelegateAgentTool)
            return context.depth()==0 && !context.scheduled();
        return !tool.writesBusinessData()
                || (context.depth() == 0 && WRITE_PROPOSAL_ROLES.contains(context.role()));
    }
}
