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

    /** 预订账本行；返回 false 表示 invocationId 已被预订（并发重复）。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean reserve(UUID runId, UUID invocationId, int turnSequence, int ordinal,
            String toolName, JsonNode arguments) {
        int inserted = jdbc.update("""
                INSERT INTO agent_tool_invocation(
                    run_id, turn_sequence, ordinal, invocation_id, tool_call_id, tool_name,
                    arguments_json, status)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'PENDING')
                ON CONFLICT (invocation_id) DO NOTHING
                """, runId, turnSequence, ordinal, invocationId, invocationId.toString(),
                toolName, arguments == null ? "{}" : arguments.toString());
        return inserted == 1;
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
                SELECT status, result_json, proposal_id FROM agent_tool_invocation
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
                        : UUID.fromString(row.get("proposal_id").toString())));
    }

    /** 有界等待预订行收口（并发重复场景）；超时返回 empty。 */
    public Optional<Stored> awaitTerminal(UUID invocationId) {
        long deadline = System.nanoTime() + RESERVATION_WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<Stored> stored = find(invocationId);
            if (stored.isPresent() && stored.get().terminal()) {
                return stored;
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

    /** 账本行只读投影。 */
    public record Stored(String status, String resultJson, UUID proposalId) {
        public boolean terminal() {
            return !"PENDING".equals(status);
        }
    }
}
