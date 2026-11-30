-- P6：Redis 协作能力 + RocketMQ project-events 事务消息
--
-- 数据归属（见 docs/design/p6-redis-collaboration-and-project-events-2026-11-29.md §2）：
--   * project_event         —— 项目事件事实源，eventId = audit_log.id
--   * project_unread_counter—— 未读计数的持久事实（Redis 只是它的缓存）
--   * project_unread_event  —— 「某事件已对某成员计过未读」的持久幂等标记
--   * notification.source_event_id —— 通知行的来源事件，消费幂等靠唯一约束

-- 1) 项目事件：Feed 的重建依据 + 事务回查的辅助表
CREATE TABLE project_event (
    id uuid PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    actor_id uuid REFERENCES app_user(id) ON DELETE SET NULL,
    event_type varchar(60) NOT NULL,
    entity_type varchar(60),
    entity_id uuid,
    title varchar(200) NOT NULL,
    payload jsonb NOT NULL DEFAULT '{}'::jsonb,
    occurred_at_millis bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_project_event_type CHECK (event_type IN (
        'TASK_CREATED', 'TASK_UPDATED', 'TASK_DELETED',
        'MILESTONE_CREATED', 'MILESTONE_UPDATED', 'MILESTONE_DELETED',
        'MEMBER_JOINED'
    ))
);
CREATE INDEX idx_project_event_project_time
    ON project_event(project_id, occurred_at_millis DESC, id DESC);
CREATE INDEX idx_project_event_actor ON project_event(actor_id);

-- 2) 未读计数（持久事实；Redis 里的 Hash 只是它的缓存）
CREATE TABLE project_unread_counter (
    project_id uuid NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    unread_count integer NOT NULL DEFAULT 0,
    -- 单调版本号：Redis 侧用「版本号更大才覆盖」保证乱序回写不会把新值改旧
    version bigint NOT NULL DEFAULT 0,
    -- 未读清零水位：事件时间 <= 水位的不再计入未读
    watermark_millis bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, user_id),
    CONSTRAINT ck_project_unread_count CHECK (unread_count >= 0)
);
CREATE INDEX idx_project_unread_counter_user ON project_unread_counter(user_id);

-- 3) 「已计未读」幂等标记：唯一约束挡住重复投递导致的重复计数
CREATE TABLE project_unread_event (
    event_id uuid NOT NULL,
    project_id uuid NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    occurred_at_millis bigint NOT NULL,
    counted_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, user_id)
);
CREATE INDEX idx_project_unread_event_project_user
    ON project_unread_event(project_id, user_id);

-- 4) 通知：来源事件标识 + 消费幂等唯一约束
ALTER TABLE notification ADD COLUMN source_event_id uuid;
CREATE UNIQUE INDEX uq_notification_source_event
    ON notification(user_id, source_event_id)
    WHERE source_event_id IS NOT NULL;

-- 允许项目动态类通知（既有类型不变，避免影响存量数据与前端契约）
ALTER TABLE notification DROP CONSTRAINT ck_notification_type;
ALTER TABLE notification ADD CONSTRAINT ck_notification_type CHECK (type IN (
    'TASK_ASSIGNED', 'TASK_STATUS_CHANGED', 'TASK_DUE_SOON', 'TASK_OVERDUE',
    'DEPENDENCY_COMPLETED', 'DOCUMENT_PROCESSED', 'DOCUMENT_FAILED',
    'PLAN_CONFIRMED', 'COMMENT_ADDED', 'MILESTONE_COMPLETED',
    'PROJECT_ACTIVITY'
));

-- 未读计数重建需要按 (项目, 用户) 聚合未读行
CREATE INDEX idx_notification_project_user_unread
    ON notification(project_id, user_id)
    WHERE is_read = false;
