package com.shitulelv.aicollab.agent.job;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Agent 运行补偿扫描（P4 契约 §5.3、总方案 §6）。
 *
 * <p>Redisson 锁 {@code aicollab:lock:agent-run-compensation} 保证单实例扫描（{@code tryLock(0,-1)}
 * 不等待 + 看门狗续期）；即使锁丢失，每条推进都是条件更新，同一运行至多被一个实例推进。</p>
 *
 * <p>规则（契约 §5.3）：</p>
 * <ol>
 *   <li>{@code QUEUED} 且 {@code updated_at < now()-60s}：派发消息丢失（XADD 失败/Stream 截断），
 *       同 epoch 重派发（重复消息无害，claim 条件更新）；</li>
 *   <li>{@code RUNNING} 且租约过期：{@code claim_version+1 → QUEUED}（epoch+1）+ retry_count+1
 *       重派发，新 worker 从最新 checkpoint 续跑；{@code retry_count ≥ 10} 置 {@code FAILED}；</li>
 *   <li>{@code FAILED_RETRYABLE} 且 {@code retry_after} 到期：回 QUEUED 重派发。</li>
 * </ol>
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "${memory.job.enabled:false} || ${knowledge.index.jobs-enabled:false}")
public class AgentRunCompensationJob {

    public static final String LOCK_KEY = "aicollab:lock:agent-run-compensation";
    static final int SCAN_LIMIT = 100;

    private static final Logger log = LoggerFactory.getLogger(AgentRunCompensationJob.class);

    private final JdbcTemplate jdbc;
    private final AgentRunDispatchPublisher dispatcher;
    private final RedissonClient redisson;

    public AgentRunCompensationJob(JdbcTemplate jdbc, AgentRunDispatchPublisher dispatcher,
            RedissonClient redisson) {
        this.jdbc = jdbc;
        this.dispatcher = dispatcher;
        this.redisson = redisson;
    }

    @Scheduled(fixedDelayString = "${agent.run.compensation-interval:15s}",
            initialDelayString = "${agent.run.compensation-initial-delay:10s}")
    public void scheduledRun() {
        runOnce();
    }

    /** 拿到锁才扫一轮；Redis 不可用时只记日志。 */
    public Summary runOnce() {
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean locked;
        try {
            locked = lock.tryLock(0, -1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Summary.empty();
        } catch (RuntimeException unavailable) {
            log.warn("agent run compensation skipped: lock unavailable error={}",
                    unavailable.getClass().getSimpleName());
            return Summary.empty();
        }
        if (!locked) {
            return Summary.empty();
        }
        try {
            return scan();
        } finally {
            try {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            } catch (RuntimeException ignored) {
                // 锁已过期或 Redis 断开：下一轮重新竞争，正确性由条件更新保证。
            }
        }
    }

    /** 不经锁直接扫一轮（锁之外的正确性测试入口）。 */
    public Summary scan() {
        int redispatched = redispatchStaleQueued();
        int recovered = recoverExpiredLeases();
        int requeued = requeueFailedRetryable();
        Summary summary = new Summary(redispatched, recovered, requeued);
        if (!summary.idle()) {
            log.info("agent run compensation redispatched={} recovered={} requeued={}",
                    redispatched, recovered, requeued);
        }
        return summary;
    }

    /** 规则 1：QUEUED 超 60s 未被认领 → 同 epoch 重派发。 */
    private int redispatchStaleQueued() {
        List<Map<String, Object>> stale = jdbc.queryForList("""
                SELECT id, COALESCE(claim_version,0) AS claim_version, requester_id, project_id
                FROM agent_run
                WHERE status='QUEUED' AND updated_at < now() - interval '60 seconds'
                ORDER BY updated_at
                LIMIT ?
                """, SCAN_LIMIT);
        int count = 0;
        for (Map<String, Object> row : stale) {
            UUID runId = UUID.fromString(row.get("id").toString());
            UUID projectId = UUID.fromString(row.get("project_id").toString());
            // V47 之前的存量行 claim_version 为 NULL（V107 起新行显式写 0）：
            // 派发 epoch 与 claim 条件都按 0 处理，否则补偿扫描会在历史行上 NPE 中断整轮。
            long epoch = ((Number) row.get("claim_version")).longValue();
            UUID requesterId = UUID.fromString(row.get("requester_id").toString());
            // updated_at 原子推进防重复派发（失败者下轮再试）。
            int marked = jdbc.update("""
                    UPDATE agent_run SET updated_at=now()
                    WHERE id=? AND status='QUEUED' AND COALESCE(claim_version,0)=?
                      AND updated_at < now() - interval '60 seconds'
                    """, runId, epoch);
            if (marked == 1 && dispatcher.publishAgentRun(runId, epoch, requesterId, projectId)) {
                count++;
            }
        }
        return count;
    }

    /** 规则 2：RUNNING 租约过期 → epoch+1 回 QUEUED 重派发（超限 FAILED）。 */
    private int recoverExpiredLeases() {
        List<Map<String, Object>> expired = jdbc.queryForList("""
                SELECT id, COALESCE(claim_version,0) AS claim_version, retry_count,
                       requester_id, project_id
                FROM agent_run
                WHERE status='RUNNING' AND lease_expires_at < now()
                ORDER BY lease_expires_at
                LIMIT ?
                """, SCAN_LIMIT);
        int count = 0;
        for (Map<String, Object> row : expired) {
            UUID runId = UUID.fromString(row.get("id").toString());
            UUID projectId = UUID.fromString(row.get("project_id").toString());
            UUID requesterId = UUID.fromString(row.get("requester_id").toString());
            int retryCount = ((Number) row.get("retry_count")).intValue();
            if (retryCount >= 10) {
                jdbc.update("""
                        UPDATE agent_run SET status='FAILED', error_code='AGENT_RECOVERY_EXHAUSTED',
                            finished_at=now(), lease_owner=NULL, lease_expires_at=NULL,
                            updated_at=now(), version=version+1
                        WHERE id=? AND status='RUNNING' AND lease_expires_at < now()
                        """, runId);
                continue;
            }
            List<Map<String, Object>> requeued = jdbc.queryForList("""
                    UPDATE agent_run SET status='QUEUED',
                        claim_version=COALESCE(claim_version,0)+1, retry_count=retry_count+1,
                        lease_owner=NULL, lease_expires_at=NULL,
                        updated_at=now(), version=version+1
                    WHERE id=? AND status='RUNNING' AND lease_expires_at < now()
                    RETURNING claim_version
                    """, runId);
            if (requeued.isEmpty()) {
                continue;
            }
            long newEpoch = ((Number) requeued.getFirst().get("claim_version")).longValue();
            if (dispatcher.publishAgentRun(runId, newEpoch, requesterId, projectId)) {
                count++;
            }
        }
        return count;
    }

    /** 规则 3：FAILED_RETRYABLE 重试到期 → 回 QUEUED 重派发。 */
    private int requeueFailedRetryable() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE agent_run SET status='QUEUED', retry_after=NULL,
                    claim_version=COALESCE(claim_version,0)+1, lease_owner=NULL, lease_expires_at=NULL,
                    updated_at=now(), version=version+1
                WHERE id IN (
                    SELECT id FROM agent_run
                    WHERE status='FAILED_RETRYABLE' AND retry_after <= now()
                    ORDER BY retry_after
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id, claim_version, requester_id, project_id
                """, SCAN_LIMIT);
        int count = 0;
        for (Map<String, Object> row : rows) {
            UUID runId = UUID.fromString(row.get("id").toString());
            UUID projectId = UUID.fromString(row.get("project_id").toString());
            long epoch = ((Number) row.get("claim_version")).longValue();
            UUID requesterId = UUID.fromString(row.get("requester_id").toString());
            if (dispatcher.publishAgentRun(runId, epoch, requesterId, projectId)) {
                count++;
            }
        }
        return count;
    }

    /** 扫描结果摘要。 */
    public record Summary(int redispatched, int recovered, int requeued) {
        public static Summary empty() {
            return new Summary(0, 0, 0);
        }

        public boolean idle() {
            return redispatched == 0 && recovered == 0 && requeued == 0;
        }
    }
}
