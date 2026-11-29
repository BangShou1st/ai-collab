package com.shitulelv.aicollab.planning.job;

import com.shitulelv.aicollab.planning.domain.TaskPlanStatus;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.ai.PlanningDispatchProperties;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * P5 规划 attempt 补偿（契约 §8.3，总方案 §6）。
 *
 * <p>Redisson 锁保证单实例扫描；所有推进都是条件更新。规则：</p>
 * <ol>
 *   <li>QUEUED 超过 queued-stale-after：同 epoch 重派发；</li>
 *   <li>RUNNING 租约过期：claim_epoch+1 → QUEUED 并重派发（旧 epoch 全部失效）；</li>
 *   <li>recovery_count 达到上限：attempt FAILED，plan 按模式收口。</li>
 * </ol>
 */
@Component
@ConditionalOnExpression("${planning.enabled:false}")
public class PlanningAttemptCompensationJob {

    public static final String LOCK_KEY = "aicollab:lock:planning-attempt-compensation";

    private static final Logger log = LoggerFactory.getLogger(PlanningAttemptCompensationJob.class);

    private final JdbcTemplate jdbc;
    private final TaskPlanRepository plans;
    private final PlanningAttemptDispatchPublisher dispatcher;
    private final PlanningDispatchProperties properties;
    private final RedissonClient redisson;

    public PlanningAttemptCompensationJob(JdbcTemplate jdbc, TaskPlanRepository plans,
            PlanningAttemptDispatchPublisher dispatcher,
            PlanningDispatchProperties properties, RedissonClient redisson) {
        this.jdbc = jdbc;
        this.plans = plans;
        this.dispatcher = dispatcher;
        this.properties = properties;
        this.redisson = redisson;
    }

    @Scheduled(fixedDelayString = "${planning.dispatch.compensation-interval:15s}",
            initialDelayString = "${planning.dispatch.compensation-initial-delay:10s}")
    public void scheduledRun() {
        runOnce();
    }

    public Summary runOnce() {
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean locked;
        try {
            locked = lock.tryLock(0, -1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Summary.empty();
        } catch (RuntimeException unavailable) {
            log.warn("planning compensation skipped: lock unavailable error={}",
                    unavailable.getClass().getSimpleName());
            return Summary.empty();
        }
        if (!locked) return Summary.empty();
        try {
            return scan();
        } finally {
            try {
                if (lock.isHeldByCurrentThread()) lock.unlock();
            } catch (RuntimeException ignored) {
                // 锁过期/Redis 闪断：下一轮重新竞争，条件更新保证正确性。
            }
        }
    }

    public Summary scan() {
        int redispatched = redispatchStaleQueued();
        int recovered = recoverExpiredLeases();
        Summary summary = new Summary(redispatched, recovered);
        if (!summary.idle()) {
            log.info("planning compensation redispatched={} recovered={}",
                    redispatched, recovered);
        }
        return summary;
    }

    private int redispatchStaleQueued() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.id AS attempt_id,a.plan_id,p.project_id,p.created_by,a.claim_epoch
                FROM ai_task_plan_attempt a
                JOIN ai_task_plan p ON p.id=a.plan_id
                WHERE a.status='QUEUED' AND a.execution_mode='PYTHON'
                  AND p.active_attempt_id=a.id
                  AND a.updated_at < now() - ?::interval
                ORDER BY a.updated_at
                LIMIT ?
                """, interval(properties.queuedStaleAfter().toMillis()),
                properties.scanLimit());
        int count = 0;
        for (Map<String, Object> row : rows) {
            UUID attemptId = UUID.fromString(row.get("attempt_id").toString());
            UUID planId = UUID.fromString(row.get("plan_id").toString());
            long epoch = ((Number) row.get("claim_epoch")).longValue();
            int marked = jdbc.update("""
                    UPDATE ai_task_plan_attempt SET updated_at=now()
                    WHERE id=? AND plan_id=? AND status='QUEUED' AND claim_epoch=?
                    """, attemptId, planId, epoch);
            if (marked == 1 && dispatcher.publish(planId, attemptId, epoch,
                    UUID.fromString(row.get("created_by").toString()),
                    UUID.fromString(row.get("project_id").toString()))) {
                count++;
            }
        }
        return count;
    }

    private int recoverExpiredLeases() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.id AS attempt_id,a.plan_id,a.stage,a.recovery_count,
                       a.repair_previous_status,a.claim_epoch,
                       p.project_id,p.created_by,p.status AS plan_status,
                       p.latest_version_id
                FROM ai_task_plan_attempt a
                JOIN ai_task_plan p ON p.id=a.plan_id
                WHERE a.status='RUNNING' AND a.execution_mode='PYTHON'
                  AND a.lease_expires_at IS NOT NULL AND a.lease_expires_at < now()
                  AND p.active_attempt_id=a.id
                ORDER BY a.lease_expires_at
                LIMIT ?
                """, properties.scanLimit());
        int count = 0;
        for (Map<String, Object> row : rows) {
            UUID planId = UUID.fromString(row.get("plan_id").toString());
            UUID attemptId = UUID.fromString(row.get("attempt_id").toString());
            UUID projectId = UUID.fromString(row.get("project_id").toString());
            UUID actor = UUID.fromString(row.get("created_by").toString());
            int recoveries = ((Number) row.get("recovery_count")).intValue();
            if (recoveries >= properties.maxRecoveries()) {
                exhaust(projectId, planId, attemptId, row);
                continue;
            }
            List<Map<String, Object>> updated = jdbc.queryForList("""
                    UPDATE ai_task_plan_attempt
                    SET status='QUEUED', claim_epoch=claim_epoch+1,
                        recovery_count=recovery_count+1, lease_owner=NULL,
                        lease_expires_at=NULL, updated_at=now()
                    WHERE id=? AND plan_id=? AND status='RUNNING'
                      AND lease_expires_at IS NOT NULL AND lease_expires_at < now()
                    RETURNING claim_epoch
                    """, attemptId, planId);
            if (updated.isEmpty()) continue;
            long epoch = ((Number) updated.getFirst().get("claim_epoch")).longValue();
            if (dispatcher.publish(planId, attemptId, epoch, actor, projectId)) count++;
        }
        return count;
    }

    private void exhaust(UUID projectId, UUID planId, UUID attemptId,
            Map<String, Object> row) {
        String stage = String.valueOf(row.get("stage"));
        String previous = row.get("repair_previous_status") == null
                ? null : row.get("repair_previous_status").toString();
        String code = "PLANNING_RECOVERY_EXHAUSTED";
        if ("REPAIR".equals(stage)) {
            TaskPlanStatus restore = "READY".equals(previous)
                    ? TaskPlanStatus.READY : TaskPlanStatus.READY_WITH_ISSUES;
            plans.failPartialRepair(projectId, planId, attemptId, restore, code);
            return;
        }
        TaskPlanRecord plan = plans.require(projectId, planId);
        TaskPlanStatus target = "DETAIL".equals(stage)
                ? TaskPlanStatus.DETAIL_GENERATION_FAILED
                : (plans.latestVersionIsSkeleton(planId, plan.latestVersionId())
                        ? TaskPlanStatus.DETAIL_GENERATION_FAILED : TaskPlanStatus.FAILED);
        plans.fail(planId, plan.generationSeq(), attemptId, plan.status(), target, code,
                "PLANNING / " + code);
    }

    private static String interval(long millis) {
        return Math.max(1, millis) + " milliseconds";
    }

    public record Summary(int redispatched, int recovered) {
        public static Summary empty() {
            return new Summary(0, 0);
        }

        public boolean idle() {
            return redispatched == 0 && recovered == 0;
        }
    }
}
