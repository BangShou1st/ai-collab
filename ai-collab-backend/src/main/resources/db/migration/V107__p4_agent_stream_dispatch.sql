-- P4 契约（docs/design/p4-agent-contract-2026-11-28.md §4.1）：
-- 1) agent_run_event 增加 client_seq（Python 侧 checkpoint 稳定事件序，恢复重跑去重键）；
--    sequence_no 仍由 Java 单点原子分配，Java/Python 事件共用同一序空间。
-- 2) agent_run 增加 pending_resume：审批通过/拒绝、用户澄清回答后写入的续跑载荷，
--    新 worker claim 后经 context 下发（契约 §3.5 pendingResume）。
-- 3) QUEUED 补偿扫描索引：按状态定位待重派发/待重认领的运行。

ALTER TABLE agent_run_event
    ADD COLUMN client_seq bigint;

-- 去重键：(run_id, client_seq)。Java 自产事件 client_seq 为 NULL（部分唯一索引不约束 NULL）。
CREATE UNIQUE INDEX uq_agent_run_event_client_seq
    ON agent_run_event(run_id, client_seq)
    WHERE client_seq IS NOT NULL;

ALTER TABLE agent_run
    ADD COLUMN pending_resume jsonb;

COMMENT ON COLUMN agent_run.pending_resume IS
    'P4 续跑载荷（契约 §3.5 pendingResume）：APPROVAL 时 {kind,proposalId,proposalStatus,proposalResult}，USER_INPUT 时 {kind,userMessageId,userAnswer}；claim 后清空';

-- 事件类型 CHECK 扩展：P4 子 Agent 调研（图内 Send）需要 DELEGATION_REQUESTED 时间线事件
-- （V82 只补了 COMPLETED/FAILED；step 表 V22 起已有 REQUESTED，此处对齐事件表）。
ALTER TABLE agent_run_event DROP CONSTRAINT ck_agent_run_event_type;
ALTER TABLE agent_run_event ADD CONSTRAINT ck_agent_run_event_type CHECK (type IN (
    'RUN_CREATED','CONTEXT_CAPTURED','SKILL_SELECTED',
    'PLAN_CREATED','PLAN_UPDATED','MODEL_STARTED','MODEL_COMPLETED',
    'TOOL_CALL_PROPOSED','TOOL_CALL_STARTED','TOOL_CALL_COMPLETED','TOOL_CALL_FAILED',
    'APPROVAL_REQUESTED','APPROVAL_APPROVED','APPROVAL_REJECTED',
    'APPROVAL_EXPIRED','APPROVAL_UPDATED',
    'RESULT_VERIFIED','RUN_RETRY_SCHEDULED',
    'RUN_PAUSE_REQUESTED','RUN_PAUSED','RUN_RESUMED',
    'RUN_CANCELED','RUN_SUCCEEDED','RUN_FAILED','RUN_BUDGET_EXCEEDED',
    'DELEGATION_REQUESTED','DELEGATION_COMPLETED','DELEGATION_FAILED',
    'WAITING_FOR_USER_INPUT'
));

-- 补偿扫描（AgentRunCompensationJob）：
-- ① QUEUED 超时重派发；② RUNNING 租约过期 → QUEUED/epoch+1。
CREATE INDEX idx_agent_run_dispatch_scan
    ON agent_run(status, updated_at)
    WHERE status IN ('QUEUED', 'RUNNING');
