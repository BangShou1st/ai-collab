-- V114：服务商连接 × 多模型，以及运行/规划的显式模型选择。
-- 保留既有模型行、探针结果、费用账本、共享发布记录与历史运行关联；不重写 V1–V113。

CREATE TABLE ai_provider_connection (
    id UUID PRIMARY KEY,
    owner_user_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    scope VARCHAR(16) NOT NULL,
    name VARCHAR(80) NOT NULL,
    provider_type VARCHAR(32) NOT NULL,
    base_url VARCHAR(2048) NOT NULL,
    api_path VARCHAR(512) NOT NULL,
    api_key_encrypted TEXT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_ai_provider_connection_scope CHECK (scope IN ('PERSONAL', 'SHARED')),
    CONSTRAINT ck_ai_provider_connection_type CHECK (
        provider_type IN ('OPENAI_COMPATIBLE', 'ANTHROPIC', 'GEMINI', 'LOCAL_CUSTOM')
    ),
    CONSTRAINT ck_ai_provider_connection_endpoint CHECK (
        length(trim(base_url)) > 0 AND length(trim(api_path)) > 0
    )
);

CREATE INDEX idx_ai_provider_connection_owner
    ON ai_provider_connection (owner_user_id, scope, updated_at DESC);

COMMENT ON TABLE ai_provider_connection IS
    '服务商连接：一次保存协议/端点/密钥，其下挂载多个独立模型配置';
COMMENT ON COLUMN ai_provider_connection.api_key_encrypted IS
    'AES-GCM 密文；接口只返回 hasApiKey，不返回明文或密文';

-- 现有个人模型按连接身份聚合。连接名取组内最小模型显示名，仅用于平滑回填；
-- 用户后续可在连接表单中改名。密钥按 IS NOT DISTINCT FROM 分组，避免空值漏配。
CREATE TEMP TABLE v114_personal_connection_map ON COMMIT DROP AS
SELECT
    gen_random_uuid() AS connection_id,
    user_id,
    provider_type,
    base_url,
    api_path,
    encrypted_api_key,
    min(name) AS connection_name
FROM user_ai_provider
GROUP BY user_id, provider_type, base_url, api_path, encrypted_api_key;

INSERT INTO ai_provider_connection (
    id, owner_user_id, scope, name, provider_type, base_url, api_path,
    api_key_encrypted, enabled, created_at, updated_at
)
SELECT
    m.connection_id, m.user_id, 'PERSONAL', m.connection_name, m.provider_type,
    m.base_url, m.api_path, m.encrypted_api_key,
    EXISTS (
        SELECT 1 FROM user_ai_provider p
        WHERE p.user_id = m.user_id
          AND p.provider_type = m.provider_type
          AND p.base_url = m.base_url
          AND p.api_path = m.api_path
          AND p.encrypted_api_key IS NOT DISTINCT FROM m.encrypted_api_key
          AND p.enabled
    ),
    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM v114_personal_connection_map m;

ALTER TABLE user_ai_provider ADD COLUMN connection_id UUID;

UPDATE user_ai_provider p
SET connection_id = m.connection_id
FROM v114_personal_connection_map m
WHERE p.user_id = m.user_id
  AND p.provider_type = m.provider_type
  AND p.base_url = m.base_url
  AND p.api_path = m.api_path
  AND p.encrypted_api_key IS NOT DISTINCT FROM m.encrypted_api_key;

ALTER TABLE user_ai_provider
    ALTER COLUMN connection_id SET NOT NULL,
    ADD CONSTRAINT fk_user_ai_provider_connection
        FOREIGN KEY (connection_id) REFERENCES ai_provider_connection(id) ON DELETE CASCADE;

CREATE INDEX idx_user_ai_provider_connection
    ON user_ai_provider (connection_id, enabled);

-- 共享表保存的是发布快照；chat 共享项关联到源模型的连接，源为空的系统能力 Provider
-- 则按自身身份生成 SHARED 连接（LOCAL_CUSTOM 等同样可被管理，但不进入聊天选择器）。
ALTER TABLE shared_ai_provider ADD COLUMN connection_id UUID;

UPDATE shared_ai_provider s
SET connection_id = p.connection_id
FROM user_ai_provider p
WHERE s.source_provider_id = p.id;

CREATE TEMP TABLE v114_shared_connection_map ON COMMIT DROP AS
SELECT
    gen_random_uuid() AS connection_id,
    publisher_user_id,
    provider_type,
    base_url,
    api_path,
    encrypted_api_key,
    min(name) AS connection_name
FROM shared_ai_provider
WHERE connection_id IS NULL
GROUP BY publisher_user_id, provider_type, base_url, api_path, encrypted_api_key;

INSERT INTO ai_provider_connection (
    id, owner_user_id, scope, name, provider_type, base_url, api_path,
    api_key_encrypted, enabled, created_at, updated_at
)
SELECT
    m.connection_id, m.publisher_user_id, 'SHARED', m.connection_name,
    m.provider_type, m.base_url, m.api_path, m.encrypted_api_key,
    EXISTS (
        SELECT 1 FROM shared_ai_provider s
        WHERE s.publisher_user_id = m.publisher_user_id
          AND s.provider_type = m.provider_type
          AND s.base_url = m.base_url
          AND s.api_path = m.api_path
          AND s.encrypted_api_key IS NOT DISTINCT FROM m.encrypted_api_key
          AND s.enabled
    ),
    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM v114_shared_connection_map m;

UPDATE shared_ai_provider s
SET connection_id = m.connection_id
FROM v114_shared_connection_map m
WHERE s.connection_id IS NULL
  AND s.publisher_user_id = m.publisher_user_id
  AND s.provider_type = m.provider_type
  AND s.base_url = m.base_url
  AND s.api_path = m.api_path
  AND s.encrypted_api_key IS NOT DISTINCT FROM m.encrypted_api_key;

ALTER TABLE shared_ai_provider
    ADD CONSTRAINT fk_shared_ai_provider_connection
        FOREIGN KEY (connection_id) REFERENCES ai_provider_connection(id) ON DELETE SET NULL;

CREATE INDEX idx_shared_ai_provider_connection
    ON shared_ai_provider (connection_id, status, enabled);

-- 每个 agent_run 一旦创建即锁定本轮模型；审批/澄清/暂停续跑沿用同一个值。
ALTER TABLE agent_run ADD COLUMN model_config_id UUID;

UPDATE agent_run
SET model_config_id = model_configuration_id
WHERE model_config_id IS NULL AND model_configuration_id IS NOT NULL;

CREATE INDEX idx_agent_run_model_config
    ON agent_run (model_config_id);

COMMENT ON COLUMN agent_run.model_config_id IS
    '本轮运行锁定的模型配置 ID；个人模型为 user_ai_provider.id，共享模型为 shared_ai_provider.id';

-- 规划草稿同样保留本轮显式选择；重试细节沿用上次选择，前端仍可显式换模后重试。
ALTER TABLE ai_task_plan ADD COLUMN model_config_id UUID;

CREATE INDEX idx_ai_task_plan_model_config
    ON ai_task_plan (model_config_id);

COMMENT ON COLUMN ai_task_plan.model_config_id IS
    '本规划草稿使用的模型配置 ID；创建/换模重试时显式写入';

-- 兼容仍有直接 INSERT user_ai_provider 的旧测试/运维脚本：连接仍保持 NOT NULL，
-- 缺省时由数据库按同一身份即时建一条 PERSONAL 连接，避免把“有模型无连接”写进库。
CREATE FUNCTION v114_ensure_user_ai_provider_connection()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.connection_id IS NULL THEN
        INSERT INTO ai_provider_connection(
            id, owner_user_id, scope, name, provider_type, base_url, api_path,
            api_key_encrypted, enabled, created_at, updated_at)
        VALUES (
            gen_random_uuid(), NEW.user_id, 'PERSONAL', NEW.name, NEW.provider_type,
            NEW.base_url, NEW.api_path, NEW.encrypted_api_key, NEW.enabled,
            CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        RETURNING id INTO NEW.connection_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_v114_user_ai_provider_connection
BEFORE INSERT ON user_ai_provider
FOR EACH ROW EXECUTE FUNCTION v114_ensure_user_ai_provider_connection();
