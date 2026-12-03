package com.shitulelv.aicollab.agent.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shitulelv.aicollab.agent.application.view.AgentApprovalView;
import com.shitulelv.aicollab.agent.application.view.AgentApprovalInboxView;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.application.runtime.AgentEventService;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.domain.model.AgentDecision;
import com.shitulelv.aicollab.agent.domain.model.AgentProposalFamily;
import com.shitulelv.aicollab.agent.domain.policy.AgentApprovalPolicy;
import com.shitulelv.aicollab.agent.domain.tool.*;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentApprovalRepository;
import com.shitulelv.aicollab.agent.infrastructure.tool.AgentToolRegistry;
import com.shitulelv.aicollab.collaboration.application.port.ProjectActorSource;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.ChatCompletionResult;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelTurnResult;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelToolCall;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelUsage;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import com.shitulelv.aicollab.project.domain.model.ProjectRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class AgentApprovalService {
    private static final Logger log = LoggerFactory.getLogger(AgentApprovalService.class);

    private final AgentApprovalRepository approvals;
    private final AgentToolRegistry tools;
    private final ProjectAccessGuard access;
    private final ObjectMapper json;
    private final Clock clock;
    private org.springframework.jdbc.core.JdbcTemplate invocationJdbc;
    @org.springframework.beans.factory.annotation.Autowired
    void configureInvocations(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.invocationJdbc = jdbc; }
    private final AgentEventService events;
    private final AgentHistoryVisibilityService visibility;
    private final AgentApprovalPolicy policy = new AgentApprovalPolicy();
    /** P4 审批后重排队 + 派发（契约 §5.4）；字段注入保持构造器形状（部分单测直接 new）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.shitulelv.aicollab.agent.application.internal.AgentRunInternalService runInternal;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher dispatchPublisher;
    /** 工具账本收口（与审批同一事务；字段注入保持构造器形状）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.shitulelv.aicollab.agent.application.internal.AgentInvocationLedger invocationLedger;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectEventPublicationService projectEvents;

    public AgentApprovalService(
            AgentApprovalRepository approvals, AgentToolRegistry tools,
            ProjectAccessGuard access, ObjectMapper json, Clock clock, AgentEventService events,
            AgentHistoryVisibilityService visibility) {
        this.approvals = approvals;
        this.tools = tools;
        this.access = access;
        this.json = json;
        this.clock = clock;
        this.events = events;
        this.visibility = visibility;
    }

    /**
     * 提案创建或修订。
     * 根据 approvalId 和兼容候选自动决定是创建新提案还是修订现有提案。
     */
    @Transactional
    public AgentProposalOutcome proposeOrRevise(
            AgentRunView run, ModelTurnResult turn, ModelToolCall call,
            AgentToolContext context, ApprovalWriteAgentTool tool) {
        // P4：审批账本行由 tool-invocations 端点以 invocationId 预订，提案必须绑定同一行，
        // 审批执行/拒绝时才能按 proposal_id 收口（否则 PENDING 永久阻塞 SUCCEEDED）。
        UUID invocationId = context.invocationId();
        if (invocationJdbc != null) {
            com.shitulelv.aicollab.agent.infrastructure.repository.AgentLeaseScope.verify(invocationJdbc, run.projectId(), run.id(), false);
            // 提案受理边界与暂停意图串行化（运行行锁已由租约校验取得）：
            // 意图先落库则不创建/修订提案；受理先提交则原事务完成、保留结果。
            if (Boolean.TRUE.equals(invocationJdbc.queryForObject(
                    "SELECT pause_requested_at IS NOT NULL FROM agent_run WHERE id=?", Boolean.class, run.id()))) {
                throw new BusinessException(ErrorCode.AGENT_RUN_PAUSED, "Agent 运行已请求暂停，不创建新的提案");
            }
            var invocations = invocationJdbc.queryForList("""
                    SELECT invocation_id,proposal_id,proposal_operation,arguments_json::text AS arguments,tool_name
                    FROM agent_tool_invocation WHERE run_id=? AND tool_call_id=? AND status='PENDING'
                      AND turn_sequence=(SELECT max(sequence_no) FROM agent_step WHERE run_id=? AND type='MODEL_TURN') FOR UPDATE
                    """, run.id(), call.id(), run.id());
            if (!invocations.isEmpty()) {
                var invocation = invocations.getFirst();
                try {
                    if (!call.name().equals(invocation.get("tool_name")) || !call.arguments().equals(json.readTree((String)invocation.get("arguments"))))
                        throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT, "调用身份与参数冲突");
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
                if (invocation.get("invocation_id") != null) {
                    invocationId = (UUID) invocation.get("invocation_id");
                }
                if (invocation.get("proposal_id") != null) {
                    AgentApprovalView known = approvals.find(run.projectId(), (UUID)invocation.get("proposal_id")).orElseThrow();
                    return new AgentProposalOutcome(known, AgentProposalOutcome.Operation.valueOf((String)invocation.get("proposal_operation")),
                            known.arguments(), known.arguments(), known.diff());
                }
            }
        }
        UUID explicitApprovalId = extractApprovalId(call.arguments());
        JsonNode patch = withoutApprovalId(call.arguments());
        AgentProposalFamily family = tool.proposalFamily();
        Optional<AgentApprovalView> existing = matchProposal(run, explicitApprovalId);

        if (existing.isPresent()) {
            AgentApprovalView pending = existing.get();
            ApprovalWriteAgentTool revisionTool = revisionTool(pending, tool);
            JsonNode revisionPatch = revisionPatch(pending.proposalFamily(), family, patch);
            JsonNode merged = revisionTool.mergeArguments(pending.arguments(), revisionPatch);
            JsonNode arguments = revisionTool.normalize(context, merged);
            JsonNode diff = revisionTool.diff(context, arguments);
            String argumentsHash = policy.contentHash(canonical(arguments));
            AgentProposalOutcome outcome = reviseProposal(pending, arguments, diff, argumentsHash, run);
            bindInvocation(invocationId, outcome);
            proposalEvent(run,outcome);
            return outcome;
        }

        // 没有可信 approvalId 时始终创建新提案，避免覆盖同一会话中的另一个待审批对象。
        JsonNode arguments = tool.normalize(context, patch);
        JsonNode diff = tool.diff(context, arguments);
        String argumentsHash = policy.contentHash(canonical(arguments));
        Optional<AgentApprovalView> duplicate =
                approvals.findPendingByRunToolArguments(
                        run.projectId(), run.id(), call.name(), argumentsHash);
        if (duplicate.isPresent()) {
            AgentApprovalView known = duplicate.get();
            AgentProposalOutcome outcome = new AgentProposalOutcome(
                    known, AgentProposalOutcome.Operation.UPDATED,
                    known.arguments(), known.arguments(), known.diff());
            bindInvocation(invocationId, outcome);
            return outcome;
        }
        AgentProposalOutcome outcome = createProposal(run, call, arguments, diff, argumentsHash, family, turn);
        bindInvocation(invocationId, outcome);
        proposalEvent(run,outcome);
        return outcome;
    }
    private void proposalEvent(AgentRunView run,AgentProposalOutcome outcome) {
        events.append(run.projectId(),run.id(),outcome.operation()==AgentProposalOutcome.Operation.CREATED ? AgentEventType.APPROVAL_REQUESTED : AgentEventType.APPROVAL_UPDATED,
                json.createObjectNode().put("approvalId",outcome.approval().id().toString()).put("revision",outcome.approval().revision()).put("status","RUNNING"));
        if (projectEvents != null) {
            try {
                projectEvents.publish(new ProjectEventDraft(run.projectId(), run.requesterId(),
                        ProjectEventType.AGENT_APPROVAL_PROPOSED, "AGENT_APPROVAL",
                        outcome.approval().id(), "Agent 提交了一个待审批提案",
                        Map.of("runId", run.id().toString(),
                                "toolName", outcome.approval().toolName())), () -> { });
            } catch (BusinessException unavailable) {
                if (unavailable.getErrorCode() != ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE) {
                    throw unavailable;
                }
                log.warn("项目事件 MQ 不可用，审批提案事件仅保留本地审计: approvalId={}",
                        outcome.approval().id());
            }
        }
    }

    private void bindInvocation(UUID invocationId, AgentProposalOutcome outcome) {
        if (invocationId != null) invocationJdbc.update("UPDATE agent_tool_invocation SET proposal_id=?,proposal_operation=?,updated_at=now() WHERE invocation_id=?",
                outcome.approval().id(), outcome.operation().name(), invocationId);
    }

    /**
     * 匹配提案：
     * 1. 显式 approvalId 先校验项目、会话、请求人、状态和 family
     * 2. 无 ID 时只有唯一兼容候选才自动修订
     * 3. 零候选创建
     * 4. 多候选返回歧义结果（当前简化为创建新提案）
     */
    private Optional<AgentApprovalView> matchProposal(
            AgentRunView run, UUID explicitApprovalId) {
        if (explicitApprovalId != null) {
            // 显式 approvalId：校验归属
            Optional<AgentApprovalView> found = approvals.find(run.projectId(), explicitApprovalId);
            if (found.isEmpty()) {
                throw new BusinessException(ErrorCode.AGENT_APPROVAL_NOT_FOUND);
            }
            AgentApprovalView approval = found.get();
            // 校验会话、请求人、状态和 family
            if (!approval.sessionId().equals(run.sessionId())) {
                throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT,
                        "审批不属于当前会话");
            }
            if (!approval.requesterId().equals(run.requesterId())) {
                throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT,
                        "审批不属于当前请求人");
            }
            if (!"PENDING".equals(approval.status())) {
                throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT,
                        "审批状态不是 PENDING");
            }
            return found;
        }

        return Optional.empty();
    }

    private ApprovalWriteAgentTool revisionTool(
            AgentApprovalView existing, ApprovalWriteAgentTool requestedTool) {
        if (existing.proposalFamily() == requestedTool.proposalFamily()) {
            return requestedTool;
        }
        if (!isCreateRevisionAlias(existing.proposalFamily(), requestedTool.proposalFamily())) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT,
                    "审批工具族不匹配");
        }
        AgentTool original = tools.find(existing.toolName())
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT));
        if (!(original instanceof ApprovalWriteAgentTool writeTool)
                || writeTool.proposalFamily() != existing.proposalFamily()) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT,
                    "原提案工具不可用");
        }
        return writeTool;
    }

    private static boolean isCreateRevisionAlias(
            AgentProposalFamily existing, AgentProposalFamily requested) {
        return (existing == AgentProposalFamily.TASK_CREATE
                && requested == AgentProposalFamily.TASK_UPDATE)
                || (existing == AgentProposalFamily.MILESTONE_CREATE
                && requested == AgentProposalFamily.MILESTONE_UPDATE);
    }

    private JsonNode revisionPatch(
            AgentProposalFamily existing, AgentProposalFamily requested, JsonNode patch) {
        if (existing == requested || patch == null || !patch.isObject()) {
            return patch;
        }
        JsonNode changes = patch.get("changes");
        ObjectNode createPatch = changes != null && changes.isObject()
                ? ((ObjectNode) changes).deepCopy()
                : ((ObjectNode) patch).deepCopy();
        createPatch.remove("version");
        if (requested == AgentProposalFamily.TASK_UPDATE) {
            createPatch.remove("taskId");
        } else if (requested == AgentProposalFamily.MILESTONE_UPDATE) {
            createPatch.remove("milestoneId");
        }
        return createPatch;
    }

    /**
     * 修订现有提案。
     */
    private AgentProposalOutcome reviseProposal(
            AgentApprovalView existing, JsonNode newArguments, JsonNode newDiff,
            String argumentsHash, AgentRunView run) {
        JsonNode previousArguments = existing.arguments();
        AgentApprovalView revised = approvals.revise(
                existing, newArguments, newDiff, argumentsHash, run.id());
        return new AgentProposalOutcome(
                revised, AgentProposalOutcome.Operation.UPDATED,
                previousArguments, newArguments, newDiff);
    }

    /**
     * 创建新提案。
     */
    private AgentProposalOutcome createProposal(
            AgentRunView run, ModelToolCall call,
            JsonNode arguments, JsonNode diff, String argumentsHash,
            AgentProposalFamily family, ModelTurnResult turn) {
        UUID approvalId = UUID.randomUUID();
        ChatCompletionResult completion = toCompletionResult(turn);
        // 转换 ModelToolCall 到 AgentDecision.CallTool
        AgentDecision.CallTool callTool = new AgentDecision.CallTool(
                call.name(), arguments, "");
        AgentApprovalView created = approvals.createProposal(
                approvalId, run, completion, callTool, arguments, diff,
                argumentsHash,
                policy.nonceHash(approvalId.toString()),
                OffsetDateTime.now(clock).plus(Duration.ofHours(24)));

        return new AgentProposalOutcome(
                created, AgentProposalOutcome.Operation.CREATED,
                json.createObjectNode(), arguments, diff);
    }

    private UUID extractApprovalId(JsonNode arguments) {
        JsonNode nodeId = arguments.get("approvalId");
        if (nodeId == null || nodeId.isNull()) return null;
        try {
            return UUID.fromString(nodeId.asText());
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT, "approvalId 不是有效 UUID");
        }
    }

    private JsonNode withoutApprovalId(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) return arguments;
        ObjectNode businessArguments = ((ObjectNode) arguments).deepCopy();
        businessArguments.remove("approvalId");
        return businessArguments;
    }

    private ChatCompletionResult toCompletionResult(ModelTurnResult turn) {
        ModelUsage usage = turn.usage();
        return new ChatCompletionResult(
                turn.content(), turn.provider(), turn.model(),
                usage == null ? null : usage.inputTokens(),
                usage == null ? null : usage.outputTokens(),
                turn.latencyMs());
    }

    public AgentApprovalView propose(
            AgentRunView run, ChatCompletionResult completion,
            AgentDecision.CallTool call, AgentToolContext context,
            ApprovalWriteAgentTool tool) {
        JsonNode arguments = tool.normalize(context, call.arguments());
        JsonNode diff = tool.diff(context, arguments);
        UUID approvalId = UUID.randomUUID();
        return approvals.createProposal(
                approvalId, run, completion, call, arguments, diff,
                policy.contentHash(canonical(arguments)),
                policy.nonceHash(approvalId.toString()),
                OffsetDateTime.now(clock).plus(Duration.ofHours(24)));
    }

    public List<AgentApprovalView> list(UUID projectId, UUID userId, String status) {
        ProjectRole role = access.requireMember(projectId, userId);
        return approvals.list(projectId, status).stream()
                .filter(approval -> canViewInboxEntry(projectId, userId, role, approval)).toList();
    }

    public AgentApprovalInboxView inbox(
            UUID projectId, UUID userId, String status, OffsetDateTime updatedSince) {
        ProjectRole role = access.requireMember(projectId, userId);
        List<AgentApprovalView> visible = approvals.list(projectId, status, updatedSince).stream()
                .filter(approval -> canViewInboxEntry(projectId, userId, role, approval)).toList();
        OffsetDateTime maxUpdatedAt = visible.stream()
                .map(AgentApprovalView::updatedAt)
                .filter(java.util.Objects::nonNull)
                .max(OffsetDateTime::compareTo)
                .orElse(null);
        return new AgentApprovalInboxView(visible, OffsetDateTime.now(clock), maxUpdatedAt);
    }

    private boolean canViewInboxEntry(UUID projectId, UUID userId, ProjectRole role,
            AgentApprovalView approval) {
        if (!visibility.visibleRun(projectId, approval.runId())) {
            return false;
        }
        return role.isAdminOrOwner()
                || visibility.visibleRunCreatedBy(projectId, approval.runId(), userId);
    }

    /**
     * 执行审批。执行前必须重新校验：
     * 1. Approval 存在
     * 2. Approval 属于当前项目
     * 3. Approval 尚未处理
     * 4. nonce 或审批凭证正确
     * 5. 当前审批操作者仍有权限
     * 6. 目标实体仍存在
     * 7. 目标实体 version 与提案时一致
     * 8. 业务前置条件仍然成立
     * 9. 规范化参数仍然有效
     */
    @Transactional
    public AgentApprovalView approve(
            UUID projectId, UUID approvalId, UUID approverId,
            String nonce, UUID idempotencyKey) {
        return approve(projectId, approvalId, approverId, nonce, idempotencyKey, 1);
    }

    @Transactional
    public AgentApprovalView approve(
            UUID projectId, UUID approvalId, UUID approverId,
            String nonce, UUID idempotencyKey, Integer expectedRevision) {
        // 1. Approval 存在 + 2. 属于当前项目
        access.requireAdmin(projectId, approverId);
        AgentApprovalView approval = requireLocked(projectId, approvalId);
        visibility.whileRunVisible(projectId, approval.runId(), () -> { });
        requireRevision(approval, expectedRevision);

        // 3. Approval 尚未处理 + 幂等检查
        if ("APPROVED".equals(approval.status())) {
            if (approvals.matchesIdempotencyKey(projectId, approvalId, idempotencyKey)
                    && approverId.equals(approval.approverId())
                    && approvals.matchesNonceHash(projectId, approvalId, policy.nonceHash(nonce))) {
                return approval;
            }
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT);
        }
        requireExecutableRun(approval);

        // 4. nonce 正确
        requireResolvable(approval, nonce);

        // 5. 工具存在且可执行
        AgentTool found = tools.find(approval.toolName())
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT));
        if (!(found instanceof ApprovalWriteAgentTool writeTool)) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT);
        }

        // 6-9. 执行前重新校验（目标实体存在、版本匹配、业务前置条件、参数有效）
        AgentToolContext toolCtx = context(approval, approverId);
        try {
            writeTool.revalidate(toolCtx, approval.arguments());
        } catch (BusinessException e) {
            log.warn("审批执行前重校验失败: approvalId={}, errorCode={}", approvalId, e.getErrorCode());
            throw e;
        } catch (Exception e) {
            log.warn("审批执行前重校验异常: approvalId={}", approvalId, e);
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_REVALIDATION_FAILED,
                    "审批执行前重校验失败: " + e.getMessage());
        }

        // 执行写操作
        AgentToolResult result = ProjectActorSource.with(
                ProjectActorSource.AGENT_APPROVED,
                () -> writeTool.execute(toolCtx, approval.arguments()));
        AgentApprovalView resolved = approvals.approve(
                approval, approverId, idempotencyKey, json.valueToTree(result));
        // 账本收口与业务写同一事务：恢复重发的同一 invocationId 回放业务结果，
        // 且终态收口的"无 PENDING 调用"门禁不会被这条已批准的提案永久挡住。
        if (invocationLedger != null) {
            invocationLedger.settleProposal(approval.runId(), approvalId, "SUCCEEDED",
                    json.valueToTree(result));
        }
        events.append(projectId, approval.runId(), AgentEventType.APPROVAL_APPROVED,
                json.createObjectNode().put("approvalId", approvalId.toString()));
        // P4 契约 §5.4：审批通过 → 写执行完成 → run 重排队（epoch+1）+ 派发，
        // Python 用 Command(resume=审批结果) 从 checkpoint 续跑。已终态运行不重排队
        // （状态机不允许，requeueForDispatch 条件更新自然拒绝）。
        requeueWaitingRun(projectId, approval.runId(), resolved.id(), "APPROVED",
                json.valueToTree(result), null);
        return resolved;
    }

    @Transactional
    public AgentApprovalView reject(
            UUID projectId, UUID approvalId, UUID approverId,
            String nonce, UUID idempotencyKey, String reason) {
        return reject(projectId, approvalId, approverId, nonce, idempotencyKey, reason, 1);
    }

    @Transactional
    public AgentApprovalView reject(
            UUID projectId, UUID approvalId, UUID approverId,
            String nonce, UUID idempotencyKey, String reason, Integer expectedRevision) {
        access.requireAdmin(projectId, approverId);
        AgentApprovalView approval = requireLocked(projectId, approvalId);
        visibility.whileRunVisible(projectId, approval.runId(), () -> { });
        requireRevision(approval, expectedRevision);
        if ("REJECTED".equals(approval.status())) {
            if (approvals.matchesIdempotencyKey(projectId, approvalId, idempotencyKey)
                    && approverId.equals(approval.approverId())
                    && java.util.Objects.equals(approval.rejectionReason(), reason == null ? "" : reason.trim())
                    && approvals.matchesNonceHash(projectId, approvalId, policy.nonceHash(nonce))) {
                return approval;
            }
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT);
        }
        requireExecutableRun(approval);
        requireResolvable(approval, nonce);
        AgentApprovalView resolved = approvals.reject(
                approval, approverId, idempotencyKey, reason == null ? "" : reason.trim());
        if (invocationLedger != null) {
            invocationLedger.settleProposal(approval.runId(), approvalId, "REJECTED",
                    json.createObjectNode()
                            .put("status", "REJECTED")
                            .put("reason", resolved.rejectionReason()));
        }
        events.append(projectId, approval.runId(), AgentEventType.APPROVAL_REJECTED,
                json.createObjectNode().put("approvalId", approvalId.toString()));
        // P4 契约 §5.4：拒绝同样重排队续跑，Python 收到 REJECTED 继续推理。
        requeueWaitingRun(projectId, approval.runId(), resolved.id(), "REJECTED", null,
                resolved.rejectionReason());
        return resolved;
    }

    /**
     * P4：WAITING_FOR_APPROVAL 运行重排队并派发（AFTER_COMMIT XADD）。
     * 写入 pending_resume（契约 §3.5 pendingResume）；run 非 WAITING（已取消/终态）时静默跳过。
     */
    private void requeueWaitingRun(UUID projectId, UUID runId, UUID approvalId,
            String proposalStatus, JsonNode proposalResult, String rejectionReason) {
        if (runInternal == null || dispatchPublisher == null) {
            return;
        }
        var pendingResume = json.createObjectNode();
        pendingResume.put("kind", "APPROVAL");
        pendingResume.put("proposalId", approvalId.toString());
        pendingResume.put("proposalStatus", proposalStatus);
        if (proposalResult != null) {
            pendingResume.set("proposalResult", proposalResult);
        }
        if (rejectionReason != null) {
            pendingResume.put("rejectionReason", rejectionReason);
        }
        var requeued = runInternal.requeueForDispatch(projectId, runId,
                com.shitulelv.aicollab.agent.domain.model.AgentRunStatus.WAITING_FOR_APPROVAL,
                pendingResume);
        requeued.ifPresent(value -> dispatchPublisher.publishEvent(
                new com.shitulelv.aicollab.agent.job.AgentRunQueuedEvent(
                        projectId, runId, value.epoch(), value.requesterId())));
    }

    private AgentApprovalView requireLocked(UUID projectId, UUID approvalId) {
        return approvals.lock(projectId, approvalId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_APPROVAL_NOT_FOUND));
    }

    private static void requireRevision(AgentApprovalView approval, Integer expectedRevision) {
        if (expectedRevision == null || approval.revision() != expectedRevision) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT, "提案已修订，请刷新并确认当前版本");
        }
    }

    private void requireResolvable(AgentApprovalView approval, String nonce) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        try {
            policy.requirePending(approval.status(), approval.expiresAt(), now);
        } catch (IllegalStateException exception) {
            throw new BusinessException(
                    approval.expiresAt() != null && !approval.expiresAt().isAfter(now)
                            ? ErrorCode.AGENT_APPROVAL_EXPIRED : ErrorCode.AGENT_APPROVAL_CONFLICT);
        }
        if (!approvals.matchesNonceHash(
                approval.projectId(), approval.id(), policy.nonceHash(nonce))) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_NONCE_INVALID);
        }
    }

    /**
     * 审批解耦：Run 成功后仍允许审批解析。
     * 接受 SUCCEEDED 和 WAITING_FOR_APPROVAL（旧数据兼容）状态。
     * 拒绝 CANCELED 和 FAILED 状态。
     */
    private void requireExecutableRun(AgentApprovalView approval) {
        com.shitulelv.aicollab.agent.domain.model.AgentRunStatus status = approvals
                .lockRunStatus(approval.projectId(), approval.runId())
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_RUN_NOT_FOUND));
        if (status == com.shitulelv.aicollab.agent.domain.model.AgentRunStatus.CANCELED) {
            throw new BusinessException(ErrorCode.AGENT_RUN_CANCELED);
        }
        // 新行为：接受 SUCCEEDED 和 WAITING_FOR_APPROVAL
        if (status != com.shitulelv.aicollab.agent.domain.model.AgentRunStatus.SUCCEEDED
                && status != com.shitulelv.aicollab.agent.domain.model.AgentRunStatus.WAITING_FOR_APPROVAL) {
            throw new BusinessException(ErrorCode.AGENT_APPROVAL_CONFLICT);
        }
    }

    private static AgentToolContext context(AgentApprovalView approval, UUID approverId) {
        return new AgentToolContext(
                approval.runId(), approval.projectId(), approverId,
                "SUPERVISOR", false, 0);
    }

    private String canonical(JsonNode node) {
        try { return json.writeValueAsString(node); }
        catch (Exception exception) {
            throw new IllegalArgumentException("审批参数无法序列化", exception);
        }
    }
}
