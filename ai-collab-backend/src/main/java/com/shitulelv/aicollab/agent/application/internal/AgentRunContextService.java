package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.view.AgentMessageView;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.domain.model.AgentScenario;
import com.shitulelv.aicollab.agent.domain.model.AgentScenarioRegistry;
import com.shitulelv.aicollab.agent.domain.policy.AgentSessionBudgetPolicy;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolContext;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolDefinition;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.infrastructure.tool.AgentToolRegistry;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.common.ai.TimeContext;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 运行上下文装配（契约 §3.5）：GET /internal/ai/agent/runs/{runId}/context 的载荷。
 *
 * <p>职责来源：消息/计划/工具清单/预算级别/限制沿用旧 {@code AgentContextAssembler} 的
 * 上下文语义（推理面已随 P4 迁 Python，装配的控制面材料仍在 Java）；可见文档集合口径与
 * {@code KnowledgeQaRelayService.buildInbound} 一致（{@code listVisibleForRetrieval}，
 * 空集合 ≠ 全项目）；{@code pendingResume} 来自 run 行（审批/澄清续跑载荷，§5.4）；
 * {@code timeContext} 沿用 Java {@code TimeContext}（时间语义单点在 Java，P3 同款决定）。</p>
 */
@Service
public class AgentRunContextService {

    /** 可见文档上限（与 P2/P3 检索一致）。 */
    static final int MAX_VISIBLE_DOCUMENTS = 5_000;
    /** 下发的会话消息条数上限（多轮裁剪在 Python 侧按预算执行）。 */
    static final int MAX_MESSAGES = 40;

    private final AgentRepository repository;
    private final AgentEventRepository eventRepository;
    private final AgentToolRegistry registry;
    private final AgentScenarioRegistry scenarios;
    private final com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository documents;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public AgentRunContextService(AgentRepository repository, AgentEventRepository eventRepository,
            AgentToolRegistry registry, AgentScenarioRegistry scenarios,
            com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository documents,
            JdbcTemplate jdbc, ObjectMapper json) {
        this.repository = repository;
        this.eventRepository = eventRepository;
        this.registry = registry;
        this.scenarios = scenarios;
        this.documents = documents;
        this.jdbc = jdbc;
        this.json = json;
    }

    public JsonNode buildContext(AgentRunView run) {
        AgentScenario scenario = scenarios.require(run.skillCode());
        Map<String, Object> sessionBudgetRow = jdbc.queryForMap(
                "SELECT COALESCE(max_aggregate_tokens,0) AS max_tokens, aggregate_tokens_used "
                        + "FROM agent_session WHERE id=?", run.sessionId());
        long maxAggregate = ((Number) sessionBudgetRow.get("max_tokens")).longValue();
        long usedAggregate = ((Number) sessionBudgetRow.get("aggregate_tokens_used")).longValue();
        AgentSessionBudgetPolicy.Level budgetLevel = AgentSessionBudgetPolicy.evaluate(
                usedAggregate, maxAggregate > 0 ? maxAggregate : null);

        var context = json.createObjectNode();
        context.put("schemaVersion", 1);
        context.put("runId", run.id().toString());
        context.put("sessionId", run.sessionId().toString());
        context.put("projectId", run.projectId().toString());
        context.put("userId", run.requesterId().toString());
        context.put("goal", run.goal());
        context.put("scheduled", run.scheduled());

        var scenarioNode = context.putObject("scenario");
        scenarioNode.put("key", run.skillCode() == null ? scenario.code() : run.skillCode());
        scenarioNode.put("writeEnabled", scenario.allowWriteTools());
        scenarioNode.put("allowExternalTools", scenario.allowExternalTools());

        // 会话消息（Java 读取后下发；Python 过程中不读业务表）。
        var messages = context.putArray("messages");
        List<AgentMessageView> history = repository.listMessages(run.projectId(), run.sessionId(), MAX_MESSAGES);
        for (AgentMessageView message : history) {
            var node = messages.addObject();
            node.put("role", message.role());
            node.put("content", message.content());
            node.set("citations", message.citations() == null
                    ? json.createArrayNode() : json.valueToTree(message.citations()));
        }

        // 计划（run 行 plan_json）。
        String planJson = jdbc.queryForObject(
                "SELECT COALESCE(plan_json::text, 'null') FROM agent_run WHERE project_id=? AND id=?",
                String.class, run.projectId(), run.id());
        try {
            context.set("plan", json.readTree(planJson == null ? "null" : planJson));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            context.set("plan", json.createObjectNode());
        }

        // 可见文档集合（契约 §3.5：空集合 ≠ 全项目；上限 5000 截断并记录）。
        List<DocumentEntity> visibleEntities = documents.listVisibleForRetrieval(
                run.projectId(), List.of(), List.of(),
                new com.shitulelv.aicollab.retrieval.query.DocumentFilterCriteria(),
                MAX_VISIBLE_DOCUMENTS + 1);
        var visible = context.putArray("visibleDocumentIds");
        int truncated = Math.max(0, visibleEntities.size() - MAX_VISIBLE_DOCUMENTS);
        visibleEntities.stream().limit(MAX_VISIBLE_DOCUMENTS)
                .forEach(document -> visible.add(document.getId().toString()));
        context.put("visibleDocumentTruncated", truncated > 0);

        // 工具清单（注册表同源 schema；MCP 由 provider 注入）。
        AgentToolContext toolCtx = new AgentToolContext(run.id(), run.projectId(),
                run.requesterId(), run.role(), run.scheduled(), run.depth());
        var tools = context.putArray("tools");
        for (AgentToolDefinition definition : registry.definitionsFor(toolCtx)) {
            var node = tools.addObject();
            node.put("name", definition.name());
            node.put("description", definition.description());
            node.set("parametersSchema", definition.inputSchema());
            node.put("kind", definition.writesBusinessData()
                    ? (definition.name().startsWith("start_task_plan")
                       || definition.name().startsWith("repair_task_plan")
                       || definition.name().startsWith("cancel_task_plan_generation")
                            ? "CONTROLLED_WRITE" : "APPROVAL_WRITE")
                    : ("request_user_input".equals(definition.name())
                            ? "USER_INPUT" : "READ_ONLY"));
        }

        // 限制与用量（Python 循环护栏判据）。
        var limits = context.putObject("limits");
        limits.put("maxSteps", run.maxSteps());
        limits.put("maxToolCalls", run.maxToolCalls());
        limits.put("maxChildren", run.maxChildren());
        if (run.maxInputTokens() != null) {
            limits.put("maxInputTokens", run.maxInputTokens());
        }
        if (run.maxOutputTokens() != null) {
            limits.put("maxOutputTokens", run.maxOutputTokens());
        }
        limits.put("stepsUsed", run.stepsUsed());
        limits.put("toolCallsUsed", run.toolCallsUsed());
        limits.put("childrenUsed", run.childrenUsed());
        limits.put("inputTokensUsed", run.inputTokensUsed());
        limits.put("outputTokensUsed", run.outputTokensUsed());

        var budget = context.putObject("sessionBudget");
        // 契约 §3.5 冻结为 OK|SOFT|HARD|EXHAUSTED；领域策略的内部枚举是
        // NONE|FINALIZE|EXHAUSTED（预算治理 v3 命名），在此边界显式映射，
        // 不改动策略语义，也不让内部命名泄漏到跨服务契约。
        budget.put("level", contractBudgetLevel(budgetLevel));

        // 续跑载荷（审批/澄清结果，契约 §5.4）。
        String pendingResume = jdbc.queryForObject(
                "SELECT COALESCE(pending_resume::text, 'null') FROM agent_run WHERE project_id=? AND id=?",
                String.class, run.projectId(), run.id());
        try {
            // 契约 §3.5：pendingResume 恒为对象（无续跑载荷时 kind=NONE）；
            // 下发 JSON null 会被 worker 的严格响应校验判为契约违规（AGENT_CONTEXT_INVALID）。
            var resume = json.readTree(pendingResume == null ? "null" : pendingResume);
            context.set("pendingResume", resume == null || resume.isNull()
                    ? json.createObjectNode().put("kind", "NONE") : resume);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            context.set("pendingResume", json.createObjectNode().put("kind", "NONE"));
        }

        context.put("eventSeqBase", eventRepository.lastSequence(run.projectId(), run.id()));
        context.put("timeContext", TimeContext.beijingTimeContext());
        return context;
    }

    /** run 视图加载：不存在抛业务异常（端点 404）。 */
    public AgentRunView requireRun(UUID projectId, UUID runId) {
        return repository.findRun(projectId, runId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_RUN_NOT_FOUND));
    }

    /**
     * 会话预算水位：领域枚举 → 契约枚举（§3.5 {@code OK|SOFT|HARD|EXHAUSTED}）。
     *
     * <p>{@code NONE} 映射 {@code OK}；{@code FINALIZE}（剩余低于收尾预留、只注入收敛提示）
     * 映射 {@code SOFT}。契约里的 {@code HARD} 在现状策略中没有对应分级，因此不会产出。</p>
     */
    static String contractBudgetLevel(AgentSessionBudgetPolicy.Level level) {
        return switch (level) {
            case NONE -> "OK";
            case FINALIZE -> "SOFT";
            case EXHAUSTED -> "EXHAUSTED";
        };
    }
}
