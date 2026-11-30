package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventRedisPublisher;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.domain.model.AgentRunStatus;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.job.AgentRunDispatchPublisher;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * P4 Agent 运行控制面（契约 §3.3/§3.4/§5.2/§5.3）：供 Python worker 的
 * {@code /internal/ai/agent/runs/{runId}/**} 端点调用的认领/心跳/失败/挂起收口。
 *
 * <p><b>全部写路径都是条件更新</b>：epoch（{@code claim_version}）与租约在 WHERE 中核对，
 * 不满足即 0 行 → 409（旧 epoch 回调与并发竞争的统一拒绝路径）。不经过
 * {@code AgentLeaseScope}（ThreadLocal 是旧 Java 推理循环的进程内 fencing，P4 已删除）。</p>
 *
 * <p>SUCCEEDED 的完整收口（最终消息/证据复核/步骤/事件）在
 * {@link AgentRunFinishService}；本类负责其余 outcome 与"重排队 + 派发"。</p>
 */
@Service
public class AgentRunInternalService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunInternalService.class);

    private final Duration lease;
    private final JdbcTemplate jdbc;
    private final AgentEventRepository events;
    private final AgentRunEventRedisPublisher redisPublisher;
    private final AgentRunDispatchPublisher dispatcher;
    private final InternalTokenIssuer issuer;
    private final AgentInvocationLedger ledger;
    private final ObjectMapper json;

    @Autowired
    public AgentRunInternalService(JdbcTemplate jdbc, AgentEventRepository events,
            AgentRunEventRedisPublisher redisPublisher, AgentRunDispatchPublisher dispatcher,
            InternalTokenIssuer issuer, AgentInvocationLedger ledger, ObjectMapper json,
            org.springframework.core.env.Environment environment) {
        this.jdbc = jdbc;
        this.events = events;
        this.redisPublisher = redisPublisher;
        this.dispatcher = dispatcher;
        this.issuer = issuer;
        this.ledger = ledger;
        this.json = json;
        this.lease = environment.getProperty("agent.run.lease-duration", Duration.class,
                Duration.ofMinutes(6));
    }

    public Duration leaseDuration() {
        return lease;
    }

    // ---------------------------------------------------------------- claim

    /**
     * 认领（契约 §3.3）：条件更新 {@code status='QUEUED' AND claim_version=:epoch} → RUNNING，
     * 清取消/暂停意图（重派发是一次新的执行窗口）。不满足条件返回 empty（409）。
     */
    @Transactional
    public Optional<Claimed> claim(UUID projectId, UUID runId, String workerId, long epoch) {
        // 审批已决但账本仍 PENDING（Python 续跑不重发已 interrupt 的调用）在 claim 边界补齐，
        // 否则本次运行的终态收口会被"无 PENDING 调用"门禁永久拒绝。
        ledger.settleResolvedProposals(runId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE agent_run
                SET status='RUNNING', lease_owner=?, lease_expires_at=now() + (?::int) * interval '1 second',
                    claim_started_at=now(), last_progress_at=NULL,
                    started_at=COALESCE(started_at, now()),
                    cancel_requested_at=NULL, pause_requested_at=NULL,
                    updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status='QUEUED' AND claim_version=?
                RETURNING requester_id, claim_version, last_event_sequence
                """, workerId, (int) lease.toSeconds(), projectId, runId, epoch);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        Object requester = row.get("requester_id");
        return Optional.of(new Claimed(
                ((Number) row.get("claim_version")).longValue(),
                OffsetDateTime.now().plusSeconds(lease.toSeconds()),
                requester == null ? null : UUID.fromString(requester.toString()),
                ((Number) row.get("last_event_sequence")).longValue()));
    }

    /** 认领/心跳成功后的新令牌（契约 §3.3：claim 响应换发）。 */
    public String issueToken(UUID runId, long epoch, UUID userId) {
        return issuer.issueAgentRunToken(runId, epoch, userId, projectIdOf(runId));
    }

    // ------------------------------------------------------------ heartbeat

    /**
     * 心跳续租（契约 §3.3）：校验 RUNNING + 租约所有者 + epoch + 租约未过期；响应携带
     * 取消/暂停信号（P1 §10.2 casCancel 语义：RUNNING 取消只置标记、保租约）。
     */
    @Transactional
    public Optional<Heartbeat> heartbeat(UUID projectId, UUID runId, long epoch, String workerId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE agent_run
                SET lease_expires_at=now() + (?::int) * interval '1 second', updated_at=now()
                WHERE project_id=? AND id=? AND status='RUNNING' AND claim_version=?
                  AND lease_owner=? AND lease_expires_at > now()
                RETURNING cancel_requested_at IS NOT NULL AS cancel_requested,
                          pause_requested_at IS NOT NULL AS pause_requested
                """, (int) lease.toSeconds(), projectId, runId, epoch, workerId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        return Optional.of(new Heartbeat(
                OffsetDateTime.now().plusSeconds(lease.toSeconds()),
                Boolean.TRUE.equals(row.get("cancel_requested")),
                Boolean.TRUE.equals(row.get("pause_requested"))));
    }

    // ----------------------------------------------------------------- fail

    /**
     * 失败上报（契约 §3.3）：可重试 → FAILED_RETRYABLE（retry_after=+30s，补偿扫描重派发），
     * 否则 → FAILED。存在 PENDING 调用（结果未知）时不安排重试（AGENTS §6 红线）。
     * 终态幂等：同 epoch + worker 重复提交返回状态不变。
     */
    @Transactional
    public Optional<FailOutcome> fail(UUID projectId, UUID runId, long epoch, String workerId,
            String errorCode, boolean retryable) {
        if (requireRunning(projectId, runId, epoch, workerId).isEmpty()) {
            return Optional.empty();
        }
        Integer pending = jdbc.queryForObject(
                "SELECT count(*) FROM agent_tool_invocation WHERE run_id=? AND status='PENDING'",
                Integer.class, runId);
        boolean hasUnknown = pending != null && pending > 0;
        Integer retryCount = jdbc.queryForObject(
                "SELECT retry_count FROM agent_run WHERE project_id=? AND id=?",
                Integer.class, projectId, runId);
        boolean effectiveRetryable = retryable && !hasUnknown
                && (retryCount == null || retryCount < 2);
        String effectiveErrorCode = hasUnknown && retryable ? "TOOL_OUTCOME_UNKNOWN" : errorCode;
        String target = effectiveRetryable ? AgentRunStatus.FAILED_RETRYABLE.name()
                : AgentRunStatus.FAILED.name();
        int updated = jdbc.update("""
                UPDATE agent_run SET status=?, error_code=?,
                    retry_count=LEAST(retry_count + 1, 10),
                    retry_after=CASE WHEN ? THEN now() + interval '30 seconds' END,
                    finished_at=CASE WHEN NOT ? THEN now() END,
                    lease_owner=NULL, lease_expires_at=NULL,
                    updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status='RUNNING' AND claim_version=? AND lease_owner=?
                """, target, effectiveErrorCode, effectiveRetryable, effectiveRetryable,
                projectId, runId, epoch, workerId);
        if (updated == 0) {
            return Optional.empty();
        }
        var payload = json.createObjectNode();
        payload.put("status", target);
        payload.put("errorCode", effectiveErrorCode);
        payload.put("retryable", effectiveRetryable);
        events.append(projectId, runId, AgentEventType.RUN_FAILED, payload);
        consumePendingResume(projectId, runId);
        redisPublisher.expireOnFinish(runId);
        return Optional.of(new FailOutcome(target));
    }

    // ------------------------------------------------------------- complete

    /**
     * 挂起/取消/暂停收口（契约 §3.4）。SUCCEEDED 的完整收口在 {@link AgentRunFinishService}。
     * 挂起 outcome 不改变状态——run 已由 tool-invocations 置为 WAITING_*，此处仅确认
     * "worker 已挂起、checkpoint 已提交"（幂等 200）。
     */
    @Transactional
    public Optional<CompleteOutcome> completeSuspend(UUID projectId, UUID runId, long epoch,
            String workerId, String outcome) {
        if (requireRunningOrWaiting(projectId, runId, epoch, workerId).isEmpty()) {
            return Optional.empty();
        }
        AgentRunStatus current = currentStatus(projectId, runId).orElse(AgentRunStatus.RUNNING);
        AgentRunStatus expected = "WAITING_APPROVAL_SUSPENDED".equals(outcome)
                ? AgentRunStatus.WAITING_FOR_APPROVAL
                : AgentRunStatus.WAITING_FOR_USER_INPUT;
        // 挂起收口只确认 worker 已把 checkpoint 提交；状态必须已是对应的挂起态，
        // 否则说明 worker 与 Java 对"为何挂起"理解不一致（例如提案被拒/已取消），
        // 不能把 RUNNING 误报为已挂起——交回 worker 按真实状态重新判定。
        if (current != expected) {
            return Optional.of(new CompleteOutcome(current, false));
        }
        // 续跑载荷随执行窗口结束消费：worker 是 claim 之后才拉 context（契约 §5.4.3），
        // 不能在 claim 处清空，否则审批结果在读取前就被抹掉。
        consumePendingResume(projectId, runId);
        return Optional.of(new CompleteOutcome(current, true));
    }

    @Transactional
    public Optional<CompleteOutcome> completeTerminal(UUID projectId, UUID runId, long epoch,
            String workerId, String outcome) {
        if (!"CANCELED".equals(outcome) && !"PAUSED".equals(outcome)) {
            throw new IllegalArgumentException("未知终态 outcome: " + outcome);
        }
        if (requireRunning(projectId, runId, epoch, workerId).isEmpty()) {
            return Optional.empty();
        }
        int updated = jdbc.update("""
                UPDATE agent_run SET status=?,
                    finished_at=CASE WHEN ? THEN now() END,
                    pause_requested_at=COALESCE(pause_requested_at, CASE WHEN ? THEN now() END),
                    lease_owner=NULL, lease_expires_at=NULL,
                    updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status='RUNNING' AND claim_version=?
                  AND lease_owner=?
                """, outcome, "CANCELED".equals(outcome), "PAUSED".equals(outcome),
                projectId, runId, epoch, workerId);
        if (updated == 0) {
            // 完成与暂停/取消竞争：完成先落库则保持其真实终态（对齐 recordPaused 幂等语义）。
            return Optional.of(new CompleteOutcome(
                    currentStatus(projectId, runId).orElse(AgentRunStatus.RUNNING), false));
        }
        var payload = json.createObjectNode();
        payload.put("status", outcome);
        events.append(projectId, runId,
                "CANCELED".equals(outcome) ? AgentEventType.RUN_CANCELED : AgentEventType.RUN_PAUSED,
                payload);
        consumePendingResume(projectId, runId);
        redisPublisher.expireOnFinish(runId);
        return Optional.of(new CompleteOutcome(
                "CANCELED".equals(outcome) ? AgentRunStatus.CANCELED : AgentRunStatus.PAUSED, true));
    }

    /** 续跑载荷一次性：执行窗口收口后清空，避免崩溃恢复重复投递已消费的结果。 */
    private void consumePendingResume(UUID projectId, UUID runId) {
        jdbc.update("""
                UPDATE agent_run SET pending_resume=NULL
                WHERE project_id=? AND id=? AND pending_resume IS NOT NULL
                """, projectId, runId);
    }

    /**
     * 写工具提案受理后把 run 置为 WAITING_FOR_APPROVAL（契约 §3.6.5）：清租约前保留
     * claim_version（挂起期间 epoch 不变，旧 worker 的回调仍可被识别拒绝）；租约保留到
     * worker 上报挂起收口（completeSuspend）后由补偿扫描自然过期——挂起态不参与认领。
     */
    @Transactional
    public void markWaitingForApproval(UUID projectId, UUID runId) {
        if (markWaiting(projectId, runId, AgentRunStatus.WAITING_FOR_APPROVAL)) {
            events.append(projectId, runId, AgentEventType.APPROVAL_REQUESTED,
                    json.createObjectNode().put("status", "WAITING_FOR_APPROVAL"));
        }
    }

    /** 用户澄清受理后把 run 置为 WAITING_FOR_USER_INPUT（契约 §3.6.6）。 */
    @Transactional
    public void markWaitingForUserInput(UUID projectId, UUID runId, String question) {
        if (markWaiting(projectId, runId, AgentRunStatus.WAITING_FOR_USER_INPUT)) {
            events.append(projectId, runId, AgentEventType.WAITING_FOR_USER_INPUT,
                    json.createObjectNode().put("question", question == null ? "" : question));
        }
    }

    private boolean markWaiting(UUID projectId, UUID runId, AgentRunStatus target) {
        return jdbc.update("""
                UPDATE agent_run SET status=?, updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status='RUNNING'
                """, target.name(), projectId, runId) == 1;
    }

    // -------------------------------------------------------------- requeue

    /**
     * 重排队（契约 §3.2 触发点 ②③④、§5.4）：{@code fromStatus → QUEUED}（epoch+1、清租约），
     * {@code pendingResumeJson} 写入运行行的续跑载荷（审批/澄清结果），调用方在事务提交后
     * 用返回值调 {@link #dispatchQueued}。状态条件更新失败（已被取消/终态）返回 empty。
     */
    @Transactional
    public Optional<Requeued> requeueForDispatch(UUID projectId, UUID runId,
            AgentRunStatus fromStatus, JsonNode pendingResumeJson) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE agent_run SET status='QUEUED',
                    claim_version=COALESCE(claim_version,0)+1,
                    lease_owner=NULL, lease_expires_at=NULL, finished_at=NULL,
                    pending_resume=?::jsonb,
                    updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status=?
                RETURNING claim_version, requester_id
                """, pendingResumeJson == null ? null : pendingResumeJson.toString(),
                projectId, runId, fromStatus.name());
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        return Optional.of(new Requeued(
                ((Number) row.get("claim_version")).longValue(),
                UUID.fromString(row.get("requester_id").toString())));
    }

    /** QUEUED 运行派发（事务提交后调用；XADD 失败由补偿扫描兜底）。 */
    public void dispatchQueued(UUID projectId, UUID runId, long epoch, UUID userId) {
        dispatcher.publishAgentRun(runId, epoch, userId, projectId);
    }

    // -------------------------------------------------------------- helpers

    /**
     * 运行门禁（契约 §3.3 双层 fencing 的控制器侧）：epoch（claim_version）/租约所有者/
     * 状态核对；服务层写路径仍有同条件的 WHERE 兜底。
     */
    public boolean gateMatches(UUID projectId, UUID runId, long epoch, String workerId) {
        return requireRunning(projectId, runId, epoch, workerId).isPresent();
    }

    /**
     * 挂起收口/挂起期事件上报门禁：仍持有该 epoch 与租约的所有者，且 run 未推进到
     * 终态或其他运行分支。
     *
     * <p>为什么需要：审批写提案受理后 Java 已把 run 置为 {@code WAITING_FOR_APPROVAL}
     * （契约 §3.6.5），而 worker 随后还要上报 interrupt 之前缓存的事件与
     * {@code complete(WAITING_APPROVAL_SUSPENDED)}。若沿用只认 {@code RUNNING} 的门禁，
     * 这些收口请求会被 409 拒绝，挂起态与账本就无法与 Python checkpoint 对齐。</p>
     *
     * <p>边界：只额外放行两个挂起态，且仍要求 epoch + lease_owner 精确匹配；
     * 工具调用端点继续使用严格 {@link #gateMatches}（挂起期不得再执行工具）。</p>
     */
    public boolean gateMatchesSuspending(UUID projectId, UUID runId, long epoch, String workerId) {
        return requireRunningOrWaiting(projectId, runId, epoch, workerId).isPresent();
    }

    private UUID projectIdOf(UUID runId) {
        String projectId = jdbc.queryForObject(
                "SELECT project_id FROM agent_run WHERE id=?", String.class, runId);
        return UUID.fromString(projectId);
    }

    private Optional<RunIdentity> requireRunning(UUID projectId, UUID runId, long epoch, String workerId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT retry_count, status FROM agent_run
                WHERE project_id=? AND id=? AND status='RUNNING' AND claim_version=? AND lease_owner=?
                """, projectId, runId, epoch, workerId);
        return rows.isEmpty() ? Optional.empty()
                : Optional.of(new RunIdentity(epoch,
                        ((Number) rows.getFirst().get("retry_count")).intValue(),
                        AgentRunStatus.valueOf((String) rows.getFirst().get("status"))));
    }

    private Optional<RunIdentity> requireRunningOrWaiting(UUID projectId, UUID runId,
            long epoch, String workerId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT retry_count, status FROM agent_run
                WHERE project_id=? AND id=? AND claim_version=? AND lease_owner=?
                  AND status IN ('RUNNING','WAITING_FOR_APPROVAL','WAITING_FOR_USER_INPUT')
                """, projectId, runId, epoch, workerId);
        return rows.isEmpty() ? Optional.empty()
                : Optional.of(new RunIdentity(epoch,
                        ((Number) rows.getFirst().get("retry_count")).intValue(),
                        AgentRunStatus.valueOf((String) rows.getFirst().get("status"))));
    }

    private Optional<AgentRunStatus> currentStatus(UUID projectId, UUID runId) {
        List<String> status = jdbc.queryForList(
                "SELECT status FROM agent_run WHERE project_id=? AND id=?",
                String.class, projectId, runId);
        return status.isEmpty() ? Optional.empty()
                : Optional.of(AgentRunStatus.valueOf(status.getFirst()));
    }

    /** 认领结果（契约 §3.3 200 响应字段子集，令牌在 Controller 层签发）。 */
    public record Claimed(long epoch, OffsetDateTime leaseExpiresAt, UUID requesterId,
            long eventSeqBase) {
    }

    /** 心跳结果。 */
    public record Heartbeat(OffsetDateTime leaseExpiresAt, boolean cancelRequested,
            boolean pauseRequested) {
    }

    /** 失败上报结果。 */
    public record FailOutcome(String status) {
    }

    /** 挂起/取消/暂停收口结果；{@code acknowledged} 表示挂起态与 outcome 一致。 */
    public record CompleteOutcome(AgentRunStatus status, boolean acknowledged) {
    }

    /** 重排队结果：新 epoch 与派发所需身份。 */
    public record Requeued(long epoch, UUID requesterId) {
    }

    /** 运行身份校验通过后的最小视图。 */
    public record RunIdentity(long epoch, int retryCount, AgentRunStatus status) {
    }
}
