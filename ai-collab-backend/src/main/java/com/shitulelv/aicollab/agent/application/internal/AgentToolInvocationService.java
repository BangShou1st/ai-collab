package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shitulelv.aicollab.agent.application.AgentApprovalService;
import com.shitulelv.aicollab.agent.application.runtime.AgentToolScheduler;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.domain.model.AgentExecutionContext;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.domain.model.AgentPageContext;
import com.shitulelv.aicollab.agent.domain.model.AgentScenario;
import com.shitulelv.aicollab.agent.domain.tool.AgentTool;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolContext;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolResult;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolResultSanitizer;
import com.shitulelv.aicollab.agent.domain.tool.ApprovalWriteAgentTool;
import com.shitulelv.aicollab.agent.domain.tool.ControlledWriteAgentTool;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.infrastructure.tool.AgentToolRegistry;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelToolCall;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelTurnResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * P4 工具调用受理（契约 §3.6）：Python LangGraph 的所有工具调用（除
 * {@code search_project_knowledge} 本地检索外）经此端点执行。
 *
 * <p>承接旧执行器的控制面职责（该类已随 P4 删除），删除其推理编排面：</p>
 * <ul>
 *   <li><b>幂等</b>：按 {@code invocation_id}（V47 UNIQUE）预订/收口三段账
 *       （{@link AgentInvocationLedger}）；invocationId 由 Python 从 checkpoint 内 tool_call
 *       确定性派生，恢复重发命中账本直接返回已存结果（executed=false）。</li>
 *   <li><b>配额</b>：{@link AgentToolScheduler}（全局 16/用户 4/单 run 2/队列 64）。</li>
 *   <li><b>清洗</b>：{@link AgentToolResultSanitizer} 后才返回给模型上下文。</li>
 *   <li><b>审批写</b>：{@code proposeOrRevise}（提案/修订语义与审批解耦不变），并把 run 置
 *       {@code WAITING_FOR_APPROVAL}——旧 Java 流程在提案后直接 SUCCEEDED，P4 由 Python
 *       interrupt 挂起、审批后 resume 续跑（总方案 §7.3.6）。</li>
 * </ul>
 *
 * <p><b>事务边界</b>：本服务的方法不开事务（工具执行期间不持有连接）；账本预订/收口走
 * REQUIRES_NEW（{@link AgentInvocationLedger}）；运行状态跃迁与事件经
 * {@link TransactionTemplate} 短事务提交。</p>
 */
@Service
public class AgentToolInvocationService {

    /** 内部工具 deadline（现状值）；MCP 15s。 */
    private static final Duration INTERNAL_DEADLINE = Duration.ofSeconds(10);
    private static final Duration MCP_DEADLINE = Duration.ofSeconds(15);

    private static final Logger log = LoggerFactory.getLogger(AgentToolInvocationService.class);

    private final AgentRepository repository;
    private final AgentEventRepository events;
    private final AgentToolRegistry registry;
    private final AgentToolScheduler scheduler;
    private final AgentToolResultSanitizer sanitizer;
    private final AgentApprovalService approvals;
    private final AgentRunScenarioResolver scenarios;
    private final AgentRunInternalService internal;
    private final AgentInvocationLedger ledger;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** 真实成员角色用于受控写策略；run.role 是执行角色（SUPERVISOR），不能替代项目 RBAC。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard projectAccess;

    public AgentToolInvocationService(AgentRepository repository,
            AgentEventRepository events, AgentToolRegistry registry, AgentToolScheduler scheduler,
            AgentToolResultSanitizer sanitizer, AgentApprovalService approvals,
            AgentRunScenarioResolver scenarios, AgentRunInternalService internal,
            AgentInvocationLedger ledger, TransactionTemplate transactions, ObjectMapper json) {
        this.repository = repository;
        this.events = events;
        this.registry = registry;
        this.scheduler = scheduler;
        this.sanitizer = sanitizer;
        this.approvals = approvals;
        this.scenarios = scenarios;
        this.internal = internal;
        this.ledger = ledger;
        this.transactions = transactions;
        this.json = json;
    }

    /**
     * 受理一次工具调用。run 视图由调用方按 epoch/租约校验后取得（本方法信任入口校验）。
     */
    public Outcome invoke(AgentRunView run, long epoch, String invocationKey,
            int turnSequence, int ordinal, String toolName, JsonNode arguments) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(invocationKey, "invocationId");
        // 账本列是 UUID（V47），而 provider 的 tool_call.id（如 call_00_xxx）与子 Agent 的
        // sub:{i}:{id} 都不是 UUID。对非 UUID 身份做确定性派生：同一 provider id / 子 Agent
        // 命名空间跨恢复重算得到同一 UUID，幂等语义不变；原始 key 保留在 tool_call_id 列。
        UUID invocationId = invocationUuid(run.id(), invocationKey);
        // 1. 幂等：已终态或已受理待审批的 invocation 直接回放（executed=false 表示未再次执行）。
        //    挂起中的 PENDING（proposalId 已写入）回放 PENDING_APPROVAL/PENDING_USER_INPUT，
        //    而不是去"接管"它——恢复重跑时 Python 需要同一提案号才能正确 interrupt/resume。
        Optional<AgentInvocationLedger.Stored> stored = ledger.find(invocationId);
        if (stored.isPresent() && (stored.get().terminal() || stored.get().proposalId() != null)) {
            // 提案已落库但挂起态尚未提交（提案→账本→挂起三段提交之间的崩溃窗口）：
            // 恢复重放时补写挂起态，否则 completeSuspend/approve 都会因 run 仍是 RUNNING 被拒。
            if ("PENDING".equals(stored.get().status()) && stored.get().proposalId() != null) {
                transactions.executeWithoutResult(status ->
                        internal.markWaitingForApproval(run.projectId(), run.id()));
            } else if ("PENDING".equals(stored.get().status())) {
                JsonNode storedResult = parse(stored.get().resultJson());
                String question = storedResult == null ? "" : storedResult.path("question").asText("");
                transactions.executeWithoutResult(status ->
                        internal.markWaitingForUserInput(run.projectId(), run.id(), question));
            }
            return replayed(stored.get(), toolName);
        }

        // 2. 预订账本行（并发重复：唯一约束裁决，有界等待对方收口）。
        //    审批写工具的预订行代表"提案已受理、尚未人工批准"，执行证据必须保持为空：
        //    写入 execution_safety 会让恢复路径把它当成已派发副作用而拒绝重试。
        boolean reserved = ledger.reserve(run.id(), invocationId, invocationKey, turnSequence,
                ordinal, toolName, arguments, epoch, false);
        if (!reserved) {
            Optional<AgentInvocationLedger.Stored> raced = ledger.awaitTerminal(invocationId);
            return raced.map(s -> replayed(s, toolName))
                    .orElseGet(() -> Outcome.unknown(invocationId));
        }

        // 3. 工具存在性与策略校验：与 context 下发共用 resolveEffectiveTools 的单一权威裁决。
        String projectRole = run.role();
        if (projectAccess != null) {
            projectRole = projectAccess.requireMember(
                    run.projectId(), run.requesterId()).name();
        }
        AgentScenario scenario = scenarios.resolve(run);
        AgentExecutionContext execution = new AgentExecutionContext(
                run.id(), run.sessionId(), run.projectId(), run.requesterId(), projectRole,
                run.scheduled(), pageContext(run),
                com.shitulelv.aicollab.agent.domain.model.AgentRuntimeLimits.forRun(
                        run.contextPolicyVersion(), run.depth(), run.skillCode()),
                run.depth(), List.of());
        Optional<AgentTool> found = registry.resolveEffectiveTool(toolName, execution, scenario);
        if (found.isEmpty()) {
            return finishUnknown(run, invocationId, invocationKey, toolName, "AGENT_TOOL_NOT_FOUND");
        }
        AgentTool tool = found.get();
        AgentToolContext toolCtx = new AgentToolContext(run.id(), run.projectId(), run.requesterId(),
                projectRole, run.scheduled(), run.depth(), invocationId);
        try {
            registry.checkEffectivePolicy(tool, execution, scenario);
        } catch (BusinessException rejection) {
            return finishRejected(run, invocationId, invocationKey, toolName, rejection.getErrorCode().name());
        } catch (IllegalArgumentException rejection) {
            return finishRejected(run, invocationId, invocationKey, toolName, "AGENT_TOOL_FORBIDDEN");
        }

        // 4. 取消检查（取消后拒绝新工具调用，契约 §5.5）。
        if (repository.isCancelRequested(run.projectId(), run.id())) {
            throw new BusinessException(ErrorCode.AGENT_RUN_CANCELED);
        }

        // 5. 写工具分流：审批写只提案、绝不执行（契约 §3.6.5 / §5.4）；受控写在受理前
        //    登记派发证据（结果未知时不得重发）。普通只读工具直接执行。
        if (tool instanceof ApprovalWriteAgentTool writeTool) {
            return proposeOnly(run, invocationId, invocationKey, toolName, arguments, writeTool,
                    toolCtx);
        }
        if (isControlledWrite(tool)) {
            ledger.markDispatched(invocationId, epoch, tool.executionSafety().name());
        }

        // 6. 执行（配额池 + deadline；无事务状态下进行）。
        transactions.executeWithoutResult(status -> emit(run, AgentEventType.TOOL_CALL_STARTED,
                json.createObjectNode()
                        .put("invocationId", invocationId.toString())
                        .put("toolCallId", invocationKey)
                        .put("toolName", toolName)));
        long deadlineNanos = System.nanoTime()
                + (toolName.startsWith("mcp.") ? MCP_DEADLINE : INTERNAL_DEADLINE).toNanos();
        AgentToolResult result;
        try {
            result = scheduler.submit(toolCtx, deadlineNanos, () -> tool.execute(toolCtx, arguments))
                    .get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.RejectedExecutionException quota) {
            return finishFailure(run, invocationId, invocationKey, toolName, arguments, "AGENT_TOOL_QUEUE_FULL");
        } catch (java.util.concurrent.TimeoutException timeout) {
            return finishFailure(run, invocationId, invocationKey, toolName, arguments, "AGENT_TOOL_TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finishFailure(run, invocationId, invocationKey, toolName, arguments, "AGENT_TOOL_INTERRUPTED");
        } catch (java.util.concurrent.ExecutionException e) {
            log.warn("Agent tool execution failed: tool={} error={}", toolName,
                    e.getCause() == null ? "?" : e.getCause().getClass().getSimpleName());
            return finishFailure(run, invocationId, invocationKey, toolName, arguments,
                    "AGENT_TOOL_EXECUTION_FAILED");
        }

        // 8. 分支收口：用户输入 / 普通读写。
        if ("request_user_input".equals(toolName)) {
            String question = extractUserQuestions(arguments);
            if (question.isBlank()) {
                // 空问题无法让用户继续，不能把 Run 留在 WAITING_FOR_USER_INPUT 的死状态；
                // 把校验结果交回模型，让它重新组织明确的问题或直接给出可执行结果。
                return finishFailure(run, invocationId, invocationKey, toolName, arguments,
                        "AGENT_USER_INPUT_QUESTION_EMPTY");
            }
            return finishUserInput(run, invocationId, toolName,
                    question);
        }
        return finishPlain(run, invocationId, invocationKey, toolName, arguments, result);
    }

    /**
     * 结构化澄清工具 schema 使用 {@code questions[]}，而旧调用方/响应消费使用单数
     * {@code question}。两者都接受，并归一为可展示的文本，避免 WAITING_FOR_USER_INPUT
     * 被空问题卡成失败。
     */
    static String extractUserQuestions(JsonNode arguments) {
        if (arguments == null) return "";
        JsonNode questions = arguments.path("questions");
        if (questions.isArray()) {
            List<String> values = new java.util.ArrayList<>();
            for (JsonNode item : questions) {
                String text = item.isTextual() ? item.asText().strip() : "";
                if (!text.isBlank()) values.add(text);
            }
            if (!values.isEmpty()) return String.join("\n", values);
        }
        if (questions.isTextual() && !questions.asText().isBlank()) {
            return questions.asText().strip();
        }
        return arguments.path("question").asText("").strip();
    }

    // ------------------------------------------------------------- finishing

    private Outcome finishPlain(AgentRunView run, UUID invocationId, String invocationKey, String toolName,
            JsonNode arguments, AgentToolResult result) {
        JsonNode sanitized = sanitizer.sanitize(json.valueToTree(result));
        boolean failed = result.status() != AgentToolResult.Status.SUCCEEDED;
        String ledgerStatus = ledger.finalize(invocationId, result.status().name(), sanitized, null);
        if ("UNKNOWN".equals(ledgerStatus)) {
            return Outcome.unknown(invocationId);
        }
        transactions.executeWithoutResult(status -> {
            repository.recordToolResult(run, toolName,
                    eventArguments(arguments, invocationId), sanitized, failed);
        });
        return failed
                ? Outcome.failed(invocationId, sanitized)
                : Outcome.ok(invocationId, sanitized);
    }

    /**
     * 审批写提案（契约 §3.6.5）：只创建/修订提案并把 run 置 {@code WAITING_FOR_APPROVAL}，
     * <b>不调用</b> {@code writeTool.execute}——业务写只发生在人工审批通过后的
     * {@link AgentApprovalService#approve} 事务内，且恰好一次。
     */
    private Outcome proposeOnly(AgentRunView run, UUID invocationId, String invocationKey,
            String toolName, JsonNode arguments, ApprovalWriteAgentTool writeTool,
            AgentToolContext toolCtx) {
        // 提案绑定账本行：用账本 UUID 作 tool_call_id，审批收口时可按 proposal_id 精确结算。
        ModelToolCall call = new ModelToolCall(invocationKey, toolName, arguments, null);
        ModelTurnResult turn = syntheticTurn(call);
        try {
            var outcome = approvals.proposeOrRevise(run, turn, call, toolCtx, writeTool);
            JsonNode toolResult = json.createObjectNode()
                    .put("status", "SUCCEEDED")
                    .put("effect", "PROPOSAL_PENDING")
                    .put("proposalId", outcome.approval().id().toString())
                    .put("revision", outcome.approval().revision());
            ledger.finalize(invocationId, "PENDING", toolResult, outcome.approval().id());
            transactions.executeWithoutResult(status -> {
                repository.recordToolResult(run, toolName,
                        eventArguments(arguments, invocationId), toolResult, false);
                // 契约 §3.6.5：run 置 WAITING_FOR_APPROVAL（Python interrupt 挂起，审批后 resume）。
                internal.markWaitingForApproval(run.projectId(), run.id());
            });
            return Outcome.pendingApproval(invocationId,
                    outcome.approval().id().toString(), outcome.approval().revision());
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == ErrorCode.AGENT_RUN_CANCELED) {
                throw failure;
            }
            JsonNode error = json.createObjectNode().put("code", failure.getErrorCode().name())
                    .put("message", "提案提交未完成");
            ledger.finalize(invocationId, "REJECTED", error, null);
            transactions.executeWithoutResult(status ->
                    emit(run, AgentEventType.TOOL_CALL_FAILED, json.createObjectNode()
                            .put("invocationId", invocationId.toString())
                            .put("callId", invocationKey).put("toolCallId", invocationKey)
                            .put("toolName", toolName)
                            .put("errorCode", failure.getErrorCode().name())));
            return Outcome.rejected(invocationId, error);
        }
    }

    /** 受控写工具：不做人工审批，但结果未知时不得自动重发（AGENTS.md §6）。 */
    private boolean isControlledWrite(AgentTool tool) {
        return tool instanceof ControlledWriteAgentTool;
    }

    private Outcome finishUserInput(AgentRunView run, UUID invocationId,
            String toolName, String question) {
        JsonNode toolResult = json.createObjectNode()
                .put("status", "SUCCEEDED").put("effect", "PENDING_USER_INPUT")
                .put("question", question);
        ledger.finalize(invocationId, "PENDING", toolResult, null);
        transactions.executeWithoutResult(status ->
                internal.markWaitingForUserInput(run.projectId(), run.id(), question));
        return Outcome.pendingUserInput(invocationId, question);
    }

    private Outcome finishFailure(AgentRunView run, UUID invocationId, String invocationKey,
            String toolName, JsonNode arguments, String errorCode) {
        JsonNode error = json.createObjectNode().put("code", errorCode).put("message", errorCode);
        String ledgerStatus = ledger.finalize(invocationId, "FAILED", error, null);
        transactions.executeWithoutResult(status -> {
            repository.recordToolResult(run, toolName, eventArguments(arguments, invocationId), error, true);
        });
        if ("UNKNOWN".equals(ledgerStatus)) {
            return Outcome.unknown(invocationId);
        }
        return Outcome.failed(invocationId, error);
    }

    private Outcome finishRejected(AgentRunView run, UUID invocationId, String invocationKey, String toolName,
            String errorCode) {
        JsonNode error = json.createObjectNode().put("code", errorCode).put("message", errorCode);
        ledger.finalize(invocationId, "REJECTED", error, null);
        transactions.executeWithoutResult(status ->
                emit(run, AgentEventType.TOOL_CALL_FAILED, json.createObjectNode()
                        .put("invocationId", invocationId.toString())
                        .put("callId", invocationKey).put("toolCallId", invocationKey)
                        .put("toolName", toolName)
                        .put("errorCode", errorCode)));
        return Outcome.rejected(invocationId, error);
    }

    private Outcome finishUnknown(AgentRunView run, UUID invocationId, String invocationKey, String toolName,
            String errorCode) {
        JsonNode error = json.createObjectNode().put("code", errorCode).put("message", errorCode);
        ledger.finalize(invocationId, "UNKNOWN", error, null);
        transactions.executeWithoutResult(status ->
                emit(run, AgentEventType.TOOL_CALL_FAILED, json.createObjectNode()
                        .put("invocationId", invocationId.toString())
                        .put("callId", invocationKey).put("toolCallId", invocationKey)
                        .put("toolName", toolName)
                        .put("errorCode", errorCode).put("status", "UNKNOWN")));
        return Outcome.unknown(invocationId);
    }

    /** Attach the internal ledger identity without changing the original tool arguments. */
    private ObjectNode eventArguments(JsonNode arguments, UUID invocationId) {
        ObjectNode payload = arguments != null && arguments.isObject()
                ? ((ObjectNode) arguments).deepCopy()
                : json.createObjectNode();
        if (arguments != null && !arguments.isObject()) payload.set("arguments", arguments.deepCopy());
        payload.put("invocationId", invocationId.toString());
        return payload;
    }

    // ---------------------------------------------------------------- helpers

    private void emit(AgentRunView run, AgentEventType type, JsonNode payload) {
        events.append(run.projectId(), run.id(), type, payload);
    }

    private ModelTurnResult syntheticTurn(ModelToolCall call) {
        return new ModelTurnResult("", List.of(call),
                com.shitulelv.aicollab.infrastructure.ai.turn.ModelFinishReason.TOOL_CALLS,
                null, "internal", "internal", 0, null);
    }

    private Outcome replayed(AgentInvocationLedger.Stored stored, String toolName) {
        JsonNode result = parse(stored.resultJson());
        String status = stored.status();
        return switch (status) {
            case "SUCCEEDED" -> new Outcome("OK", null, null, 0, result, false);
            case "PENDING" -> {
                if (stored.proposalId() != null) {
                    yield new Outcome("PENDING_APPROVAL", stored.proposalId().toString(), null, 0, null, false);
                }
                yield new Outcome("PENDING_USER_INPUT", null,
                        result == null ? "" : result.path("question").asText(""), 0, null, false);
            }
            case "REJECTED" -> new Outcome("REJECTED", null, null, 0, result, false);
            default -> new Outcome("FAILED", null, null, 0, result, false);
        };
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readTree(raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    /**
     * provider/子 Agent 的调用身份 → 账本 UUID。
     *
     * <p>{@code agent_tool_invocation.invocation_id} 是<b>全局</b>唯一列，而 provider 的
     * {@code tool_call.id} 只保证单次响应内唯一（不同 run 可能复用，例如确定性 mock）。
     * 因此派生必须带 runId：同一 run 内恢复重算稳定（幂等前提），不同 run 互不冲突。
     * 已是 UUID 且全局唯一时也统一加 runId 命名空间，避免跨 run 撞键。</p>
     */
    private static UUID invocationUuid(UUID runId, String invocationKey) {
        return UUID.nameUUIDFromBytes(
                ("agent-invocation:" + runId + ":" + invocationKey)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private AgentPageContext pageContext(AgentRunView run) {
        if (run.pageContextJson() == null || run.pageContextJson().isBlank()) {
            return AgentPageContext.empty();
        }
        try {
            return json.readValue(run.pageContextJson(), AgentPageContext.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return AgentPageContext.empty();
        }
    }

    /** 工具调用受理结果（契约 §3.6 响应形状的 Java 侧模型）。 */
    public record Outcome(String status, String proposalId, String question, int revision,
            JsonNode result, boolean executed) {
        public static Outcome ok(UUID invocationId, JsonNode result) {
            return new Outcome("OK", null, null, 0, result, true);
        }

        public static Outcome failed(UUID invocationId, JsonNode error) {
            return new Outcome("FAILED", null, null, 0, error, true);
        }

        public static Outcome rejected(UUID invocationId, JsonNode error) {
            return new Outcome("REJECTED", null, null, 0, error, true);
        }

        public static Outcome unknown(UUID invocationId) {
            return new Outcome("UNKNOWN", null, null, 0, null, false);
        }

        public static Outcome pendingApproval(UUID invocationId, String proposalId, int revision) {
            return new Outcome("PENDING_APPROVAL", proposalId, null, revision, null, true);
        }

        public static Outcome pendingUserInput(UUID invocationId, String question) {
            return new Outcome("PENDING_USER_INPUT", null, question, 0, null, true);
        }
    }
}
