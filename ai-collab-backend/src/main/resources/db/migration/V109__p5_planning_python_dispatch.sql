-- P5：任务规划生成迁 Python（契约 docs/design/p5-planning-python-contract-2026-11-29.md）
--
-- 1) attempt 增加 Python 调度所需的租约/epoch/进度/冻结输入与幂等结果指纹。
-- 2) 迁移时一次性收口 Java 时代仍 QUEUED/RUNNING 的 attempt：
--    - attempt 标记 DISCARDED + cancel_requested；
--    - plan generation_seq + 1（fencing 旧 Java 进程的迟到写入）、清 active_attempt_id；
--    - plan 回到用户可操作的状态（可重试细节或重新生成），不自动重放旧推理。

ALTER TABLE ai_task_plan_attempt
    ADD COLUMN execution_mode varchar(16) NOT NULL DEFAULT 'LEGACY_JAVA',
    ADD COLUMN claim_epoch bigint NOT NULL DEFAULT 0,
    ADD COLUMN lease_owner varchar(128),
    ADD COLUMN lease_expires_at timestamptz,
    ADD COLUMN recovery_count integer NOT NULL DEFAULT 0,
    ADD COLUMN progress_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN input_json jsonb,
    ADD COLUMN result_hash char(64);

ALTER TABLE ai_task_plan_attempt
    ADD CONSTRAINT ck_ai_task_plan_attempt_execution_mode
        CHECK (execution_mode IN ('LEGACY_JAVA', 'PYTHON')),
    ADD CONSTRAINT ck_ai_task_plan_attempt_claim_epoch
        CHECK (claim_epoch >= 0),
    ADD CONSTRAINT ck_ai_task_plan_attempt_recovery_count
        CHECK (recovery_count >= 0),
    ADD CONSTRAINT ck_ai_task_plan_attempt_progress_object
        CHECK (jsonb_typeof(progress_json) = 'object');

COMMENT ON COLUMN ai_task_plan_attempt.execution_mode IS
    'LEGACY_JAVA = P5 前的进程内执行；PYTHON = Redis Stream + Python 推理面';
COMMENT ON COLUMN ai_task_plan_attempt.claim_epoch IS
    'worker 租约代次；补偿扫描接管时 +1，旧 epoch 回调一律拒收';
COMMENT ON COLUMN ai_task_plan_attempt.input_json IS
    'P5 创建 attempt 时冻结的非敏感输入摘要（mode/baseVersion/RepairScope），不含凭据或文档正文';
COMMENT ON COLUMN ai_task_plan_attempt.result_hash IS
    '规范化结果 payload 的 SHA-256，用于回调重试幂等诊断';

CREATE INDEX idx_ai_task_plan_attempt_running_lease
    ON ai_task_plan_attempt(lease_expires_at)
    WHERE status = 'RUNNING';

CREATE INDEX idx_ai_task_plan_attempt_queued_updated
    ON ai_task_plan_attempt(updated_at)
    WHERE status = 'QUEUED';

CREATE TEMP TABLE p5_legacy_active ON COMMIT DROP AS
SELECT a.id AS attempt_id,
       a.plan_id,
       a.repair_previous_status,
       p.status AS plan_status,
       p.latest_version_id,
       EXISTS (
           SELECT 1
           FROM ai_task_plan_version v
           WHERE v.id = p.latest_version_id
             AND v.source_type = 'AI_SKELETON'
       ) AS has_skeleton
FROM ai_task_plan_attempt a
JOIN ai_task_plan p ON p.id = a.plan_id
WHERE p.active_attempt_id = a.id
  AND a.status IN ('QUEUED', 'RUNNING')
  AND a.execution_mode = 'LEGACY_JAVA';

UPDATE ai_task_plan_attempt a
SET status = 'DISCARDED',
    cancel_requested = true,
    error_code = 'PLANNING_LEGACY_ATTEMPT_SETTLED',
    error_summary = 'P5 cutover settled a legacy Java planning attempt',
    finished_at = now(),
    lease_owner = NULL,
    lease_expires_at = NULL,
    updated_at = now()
FROM p5_legacy_active l
WHERE a.id = l.attempt_id;

UPDATE ai_task_plan p
SET status = CASE
        WHEN l.plan_status NOT IN (
            'SKELETON_GENERATING', 'DETAIL_GENERATING', 'REFLECTING', 'REPAIRING'
        ) THEN l.plan_status
        WHEN l.plan_status = 'REPAIRING'
             AND l.repair_previous_status IN ('READY', 'READY_WITH_ISSUES')
            THEN l.repair_previous_status
        WHEN l.has_skeleton THEN 'DETAIL_GENERATION_FAILED'
        ELSE 'FAILED'
    END,
    generation_seq = p.generation_seq + 1,
    active_attempt_id = NULL,
    last_error_code = 'PLANNING_LEGACY_ATTEMPT_SETTLED',
    last_error_summary = 'P5 cutover settled the previous Java attempt; retry detail or regenerate',
    updated_at = now()
FROM p5_legacy_active l
WHERE p.id = l.plan_id;

