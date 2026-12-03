-- V112：Agent Harness 上下文/记忆账本、AI 项目事件与默认配置收口。
--
-- 本迁移只做增量扩展：
--   1) 会话持久化压缩摘要与次数；
--   2) 运行持久化缓存 Token、上下文水位、压缩、技能、记忆/文档注入快照；
--   3) 放行 CONTEXT_COMPACTED 与 AI/文档项目事件；
--   4) Agent/Chat 默认开启（历史默认关闭只作为迁移前安全基线）。

ALTER TABLE agent_session
    ADD COLUMN compaction_summary TEXT,
    ADD COLUMN compaction_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN compacted_at TIMESTAMPTZ;

ALTER TABLE agent_session
    ADD CONSTRAINT ck_agent_session_compaction_count CHECK (compaction_count >= 0);

CREATE INDEX IF NOT EXISTS idx_agent_session_project_creator
    ON agent_session (project_id, creator_id, updated_at DESC, id DESC);

ALTER TABLE agent_run
    ADD COLUMN cached_input_tokens BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN context_tokens_used INTEGER,
    ADD COLUMN context_window_tokens INTEGER,
    ADD COLUMN compaction_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN active_skill_code VARCHAR(64),
    ADD COLUMN injected_memory_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN focused_document_ids JSONB NOT NULL DEFAULT '[]'::jsonb;

ALTER TABLE agent_run
    ADD CONSTRAINT ck_agent_run_cached_input_tokens CHECK (cached_input_tokens >= 0),
    ADD CONSTRAINT ck_agent_run_context_tokens CHECK (
        context_tokens_used IS NULL OR context_tokens_used >= 0),
    ADD CONSTRAINT ck_agent_run_context_window CHECK (
        context_window_tokens IS NULL OR context_window_tokens > 0),
    ADD CONSTRAINT ck_agent_run_compaction_count CHECK (compaction_count >= 0);

ALTER TABLE agent_run_event DROP CONSTRAINT IF EXISTS ck_agent_run_event_type;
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
    'WAITING_FOR_USER_INPUT','CONTEXT_COMPACTED'
));

ALTER TABLE project_event DROP CONSTRAINT IF EXISTS ck_project_event_type;
ALTER TABLE project_event ADD CONSTRAINT ck_project_event_type CHECK (event_type IN (
    'TASK_CREATED', 'TASK_UPDATED', 'TASK_DELETED',
    'MILESTONE_CREATED', 'MILESTONE_UPDATED', 'MILESTONE_DELETED',
    'MEMBER_JOINED',
    'DOCUMENT_READY', 'DOCUMENT_UPDATED', 'DOCUMENT_DELETED',
    'AGENT_APPROVAL_PROPOSED', 'AGENT_RUN_COMPLETED', 'TASK_PLAN_CONFIRMED'
));

-- 兼容唯一默认行；无记录时 Runtime 会通过 SystemConfig.createDefault() 初始化。
UPDATE system_configuration
   SET agent_enabled = TRUE,
       chat_enabled = TRUE,
       updated_at = now(),
       version = version + 1
 WHERE id = '00000000-0000-0000-0000-000000000001'
   AND (agent_enabled = FALSE OR chat_enabled = FALSE);

COMMENT ON COLUMN agent_session.compaction_summary IS
    'Harness 最近一次压缩后的结构化对话摘要；新 run 继承。';
COMMENT ON COLUMN agent_run.injected_memory_ids IS
    '本 run 注入到 L1 记忆目录的 memory id（诊断与检查器展示）。';
COMMENT ON COLUMN agent_run.focused_document_ids IS
    '本 run 的显式聚焦文档集合；非空时 visibleDocumentIds 严格收敛到该集合。';
