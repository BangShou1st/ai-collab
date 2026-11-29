package com.shitulelv.aicollab.planning.infrastructure;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** P5 规划 attempt 的租约/进度/结果索引读写；业务版本写入仍由既有仓储承担。 */
@Repository
public class PlanningAttemptRepository {

    private final JdbcTemplate jdbc;

    public PlanningAttemptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PlanningAttemptRecord> find(UUID planId, UUID attemptId) {
        return jdbc.query("SELECT * FROM ai_task_plan_attempt WHERE plan_id=? AND id=?",
                this::map, planId, attemptId).stream().findFirst();
    }

    public PlanningAttemptRecord require(UUID planId, UUID attemptId) {
        return find(planId, attemptId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_PLAN_NOT_FOUND));
    }

    public PlanningAttemptRecord lock(UUID planId, UUID attemptId) {
        return jdbc.query("""
                SELECT * FROM ai_task_plan_attempt
                WHERE plan_id=? AND id=? FOR UPDATE
                """, this::map, planId, attemptId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_PLAN_NOT_FOUND));
    }

    @Transactional
    public boolean claim(UUID planId, UUID attemptId, long epoch, String workerId,
            OffsetDateTime leaseUntil) {
        return jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET status='RUNNING', lease_owner=?, lease_expires_at=?,
                    started_at=COALESCE(started_at, now()), updated_at=now()
                WHERE id=? AND plan_id=? AND status='QUEUED' AND claim_epoch=?
                  AND cancel_requested=false AND execution_mode='PYTHON'
                """, workerId, leaseUntil, attemptId, planId, epoch) == 1;
    }

    @Transactional
    public boolean heartbeat(UUID planId, UUID attemptId, long epoch, String workerId,
            OffsetDateTime leaseUntil) {
        return jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET lease_expires_at=?, updated_at=now()
                WHERE id=? AND plan_id=? AND status='RUNNING' AND claim_epoch=?
                  AND lease_owner=? AND cancel_requested=false
                  AND lease_expires_at IS NOT NULL AND lease_expires_at > now()
                """, leaseUntil, attemptId, planId, epoch, workerId) == 1;
    }

    @Transactional
    public void saveProgress(UUID planId, UUID attemptId, String progressJson) {
        jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET progress_json=?::jsonb, updated_at=now()
                WHERE id=? AND plan_id=?
                """, progressJson, attemptId, planId);
    }

    @Transactional
    public void finishSuccess(UUID planId, UUID attemptId, String resultHash,
            UUID skeletonVersionId, UUID resultVersionId, String provider, String model,
            Long latencyMs, Integer promptTokens, Integer completionTokens) {
        jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET status='SUCCESS', result_hash=?, skeleton_version_id=COALESCE(?,skeleton_version_id),
                    result_version_id=?, provider=COALESCE(?,provider), model=COALESCE(?,model),
                    latency_ms=COALESCE(?,latency_ms), prompt_tokens=COALESCE(?,prompt_tokens),
                    completion_tokens=COALESCE(?,completion_tokens), error_code=NULL,
                    error_summary=NULL, lease_owner=NULL, lease_expires_at=NULL,
                    finished_at=now(), updated_at=now()
                WHERE id=? AND plan_id=?
                """, resultHash, skeletonVersionId, resultVersionId, provider, model, latencyMs,
                promptTokens, completionTokens, attemptId, planId);
    }

    @Transactional
    public void finishFailure(UUID planId, UUID attemptId, String errorCode,
            String errorSummary) {
        jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET status='FAILED', error_code=?, error_summary=?, lease_owner=NULL,
                    lease_expires_at=NULL, finished_at=now(), updated_at=now()
                WHERE id=? AND plan_id=?
                """, errorCode, errorSummary, attemptId, planId);
    }

    @Transactional
    public void setSkeletonVersion(UUID planId, UUID attemptId, UUID versionId) {
        jdbc.update("""
                UPDATE ai_task_plan_attempt SET skeleton_version_id=?,updated_at=now()
                WHERE id=? AND plan_id=? AND skeleton_version_id IS NULL
                """, versionId, attemptId, planId);
    }

    @Transactional
    public void saveInput(UUID planId, UUID attemptId, String inputJson,
            String repairPreviousStatus) {
        jdbc.update("""
                UPDATE ai_task_plan_attempt
                SET input_json=?::jsonb, repair_previous_status=?, updated_at=now()
                WHERE id=? AND plan_id=?
                """, inputJson, repairPreviousStatus, attemptId, planId);
    }

    private PlanningAttemptRecord map(ResultSet rs, int row) throws SQLException {
        return new PlanningAttemptRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("plan_id", UUID.class),
                rs.getObject("created_by", UUID.class),
                rs.getInt("attempt_no"),
                rs.getLong("generation_seq"),
                rs.getString("stage"),
                rs.getString("status"),
                rs.getBoolean("cancel_requested"),
                rs.getInt("repair_count"),
                rs.getString("execution_mode"),
                rs.getLong("claim_epoch"),
                rs.getString("lease_owner"),
                rs.getObject("lease_expires_at", OffsetDateTime.class),
                rs.getInt("recovery_count"),
                rs.getString("progress_json"),
                rs.getString("input_json"),
                rs.getString("result_hash"),
                rs.getString("repair_previous_status"),
                rs.getObject("skeleton_version_id", UUID.class),
                rs.getObject("result_version_id", UUID.class),
                rs.getString("error_code"),
                rs.getString("error_summary"),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
