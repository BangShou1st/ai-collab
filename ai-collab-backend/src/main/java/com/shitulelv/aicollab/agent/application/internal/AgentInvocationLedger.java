package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 工具调用幂等账本（契约 §3.6.2、§5.7）：{@code agent_tool_invocation}（V47）上以
 * {@code invocation_id UNIQUE} 做"预订 → 执行 → 收口"三段账。
 *
 * <p><b>预订与收口都是 REQUIRES_NEW 独立事务</b>：工具执行在无事务状态下进行（配额池等待 +
 * 工具自身的业务事务），收口失败/回滚绝不能连带撤销预订行——否则"工具已执行、账本未收口"
 * 的崩溃会在恢复后重复执行业务写（E3 断言工具重复执行次数为 0 的前提）。</p>
 *
 * <p>状态机：{@code PENDING → SUCCEEDED | FAILED | REJECTED | CANCELED | SKIPPED | UNKNOWN}；
 * 预订已被他人持有（并发重复，崩溃交接窗口）时由 {@link #awaitTerminal} 有界等待后按
 * "结果未知"处理。</p>
 *
 * <p><b>崩溃接管</b>：上一代 worker 在<b>派发工具之前</b>崩溃留下的 PENDING 行没有副作用
 * 证据，新代次（epoch 更大）可以原子接管后重新执行（业务副作用仍为 0 次）；已登记派发证据
 * 的 PENDING 行不可接管——工具可能已执行，一律按 {@code UNKNOWN} 交给模型，绝不重发
 * （AGENTS.md §6"失败要可区分"）。</p>
 *
 * <p><b>挂起收口</b>：审批写 / 用户澄清的 PENDING 行在人工批准、拒绝或用户回答时由
 * {@link #settleProposal}/{@link #settlePendingForRun} 收口；否则终态收口的
 * "无 PENDING 调用"门禁会永久拒绝 SUCCEEDED（契约 §3.4）。</p>
 */
@Service
public class AgentInvocationLedger {

    /** 同 invocationId 并发重复（崩溃交接窗口）的等待上限。 */
    public static final Duration RESERVATION_WAIT = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(AgentInvocationLedger.class);
    private final JdbcTemplate jdbc;

    public AgentInvocationLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 预订账本行；返回 false 表示 invocationId 已被占用且不可接管。
     *
     * @param epoch           本次 claim 的代次（写入 {@code reservation_epoch} 供接管判定）
     * @param dispatchEvidence 是否在预订时即登记"工具可能已派发"（仅受控写/副作用工具；
     *                         审批写在提案阶段绝无副作用，必须为 false）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean reserve(UUID runId, UUID invocationId, String toolCallId, int turnSequence,
            int ordinal, String toolName, JsonNode arguments, long epoch,
            boolean dispatchEvidence) {
        String safety = dispatchEvidence ? "UNCONFIRMABLE_SIDE_EFFECT" : null;
        Integer dispatchEpoch = dispatchEvidence ? (int) epoch : null;
        int inserted = jdbc.update("""
                INSERT INTO agent_tool_invocation(
                    run_id, turn_sequence, ordinal, invocation_id, tool_call_id, tool_name,
                    arguments_json, status, reservation_epoch,
                    dispatch_started_at, dispatch_claim_version, execution_safety)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'PENDING', ?, ?, ?, ?)
                ON CONFLICT (invocation_id) DO UPDATE
                SET turn_sequence=EXCLUDED.turn_sequence, ordinal=EXCLUDED.ordinal,
                    reservation_epoch=EXCLUDED.reservation_epoch,
                    updated_at=now()
                WHERE agent_tool_invocation.status='PENDING'
                  AND agent_tool_invocation.dispatch_started_at IS NULL
                  AND agent_tool_invocation.reservation_epoch IS NOT NULL
                  AND agent_tool_invocation.reservation_epoch < EXCLUDED.reservation_epoch
                """, runId, turnSequence, ordinal, invocationId,
                toolCallId == null ? invocationId.toString() : toolCallId,
                toolName, arguments == null ? "{}" : arguments.toString(), epoch,
                dispatchEvidence ? java.time.OffsetDateTime.now() : null, dispatchEpoch, safety);
        return inserted == 1;
    }

    /**
     * 登记"工具即将执行"的派发证据（受控写：执行前调用）。失败不阻断执行——收口时
     * 仍按账本状态判定；但登记成功后该 invocation 永不被自动重发。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markDispatched(UUID invocationId, long epoch, String executionSafety) {
        jdbc.update("""
                UPDATE agent_tool_invocation
                SET dispatch_started_at=COALESCE(dispatch_started_at, now()),
                    dispatch_claim_version=COALESCE(dispatch_claim_version, ?::int),
                    execution_safety=COALESCE(execution_safety, ?),
                    updated_at=now()
                WHERE invocation_id=? AND status='PENDING'
                """, epoch, executionSafety, invocationId);
    }

    /** 收口（PENDING → 终态）；返回收口后状态，预订行已被并发收口时返回 UNKNOWN。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public String finalize(UUID invocationId, String status, JsonNode resultJson, UUID proposalId) {
        int updated = jdbc.update("""
                UPDATE agent_tool_invocation SET status=?, result_json=?::jsonb,
                    proposal_id=COALESCE(?, proposal_id), updated_at=now()
                WHERE invocation_id=? AND status='PENDING'
                """, status, resultJson == null ? "{}" : resultJson.toString(),
                proposalId, invocationId);
        if (updated == 0) {
            log.warn("invocation ledger finalize raced: invocation_id={} -> UNKNOWN", invocationId);
            return "UNKNOWN";
        }
        return status;
    }

    /** 查询已存账本行。 */
    public Optional<Stored> find(UUID invocationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT status, result_json, proposal_id, dispatch_started_at
                FROM agent_tool_invocation
                WHERE invocation_id=?
                """, invocationId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        return Optional.of(new Stored(
                (String) row.get("status"),
                row.get("result_json") == null ? null : row.get("result_json").toString(),
                row.get("proposal_id") == null ? null
                        : UUID.fromString(row.get("proposal_id").toString()),
                row.get("dispatch_started_at") != null));
    }

    /** 有界等待预订行收口（并发重复场景）；超时返回 empty。 */
    public Optional<Stored> awaitTerminal(UUID invocationId) {
        long deadline = System.nanoTime() + RESERVATION_WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<Stored> stored = find(invocationId);
            if (stored.isPresent() && stored.get().terminal()) {
                return stored;
            }
            if (stored.isPresent() && stored.get().dispatched()) {
                // 已有副作用证据：等待没有意义，按"结果未知"返回（不得重发）。
                return Optional.empty();
            }
            try {
                TimeUnit.MILLISECONDS.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * 审批结果收口：按提案号把 PENDING 行结算为批准/拒绝（恰好一次，重复收口幂等）。
     *
     * <p>必须加入调用方事务（{@code REQUIRED}）：审批通过时业务写在同一个事务里，
     * 若账本单独提交而业务写随后回滚，就会出现"账本 SUCCEEDED、业务零写入"的不可恢复
     * 不一致（下一次恢复还会按账本回放这个不存在的结果）。</p>
     */
    @Transactional
    public int settleProposal(UUID runId, UUID proposalId, String status, JsonNode resultJson) {
        return jdbc.update("""
                UPDATE agent_tool_invocation SET status=?, result_json=?::jsonb, updated_at=now()
                WHERE run_id=? AND proposal_id=? AND status='PENDING'
                """, status, resultJson == null ? "{}" : resultJson.toString(), runId, proposalId);
    }

    /** 用户澄清收口：把该运行上等待输入的 PENDING 行结算为 SUCCEEDED（无提案的行）。 */
    @Transactional
    public int settlePendingForRun(UUID runId, JsonNode resultJson) {
        return jdbc.update("""
                UPDATE agent_tool_invocation SET status='SUCCEEDED', result_json=?::jsonb,
                    updated_at=now()
                WHERE run_id=? AND status='PENDING' AND proposal_id IS NULL
                """, resultJson == null ? "{}" : resultJson.toString(), runId);
    }

    /**
     * 恢复收口：审批已决（APPROVED/REJECTED/EXPIRED）但账本仍 PENDING 的行按提案结果结算。
     *
     * <p>Python 从 checkpoint 续跑时<b>不会重发</b>已 interrupt 的工具调用（图直接返回
     * resume 值），因此这条 PENDING 行只能由 Java 在 claim 边界补齐；否则终态收口的
     * "无 PENDING 调用"门禁会永久拒绝 SUCCEEDED（契约 §3.4）。</p>
     */
    @Transactional
    public int settleResolvedProposals(UUID runId) {
        return jdbc.update("""
                UPDATE agent_tool_invocation i
                SET status=CASE WHEN a.status='APPROVED' THEN 'SUCCEEDED'
                                WHEN a.status='REJECTED' THEN 'REJECTED'
                                ELSE 'REJECTED' END,
                    result_json=COALESCE(a.result_json, jsonb_build_object(
                        'status', a.status, 'reason', COALESCE(a.rejection_reason, ''))),
                    updated_at=now()
                FROM agent_approval a
                WHERE i.run_id=? AND i.status='PENDING' AND i.proposal_id=a.id
                  AND a.status IN ('APPROVED','REJECTED','EXPIRED','CONFLICTED')
                """, runId);
    }

    /** 账本行只读投影。 */
    public record Stored(String status, String resultJson, UUID proposalId, boolean dispatched) {
        public boolean terminal() {
            return !"PENDING".equals(status);
        }
    }
}
