-- P7：删除 P0–P6 迁移后已无运行时引用的废弃表。
--
-- 背景：上位设计 §11「做减法清单」要求在 P7 统一删除旧 Java 检索 / 索引 / 规划 / 评测表；
-- V106 的迁移注释也写明「document_chunk 保留到 P7」。
--
-- 前置事实（已在隔离库核对，见 docs/acceptance-evidence/2026-11-30/p7-cleanup-closeout/）：
--   * 全部候选表在 src/main 的 Java 代码与 Python worker 中均无运行时 SQL 引用；
--   * 业务侧真值表 document_body / document_body_chunk（Java 侧正文分块，供 Python 建索引）
--     与 ai_index.chunk（Python 侧向量索引）不受影响；
--   * knowledge_citation 的历史 chunk_id 外键已在 V106 删除，引用身份已回填
--     （document_id / chunk_no / content_hash），删除 document_chunk 不会级联删除引用。
--
-- 只增不改：不修改任何历史迁移；本迁移可重复执行（IF EXISTS 保护）。

-- 1) 系统 Embedding 配置不再指向 Java 侧索引代次（代次已迁到 ai_index.generation）。
ALTER TABLE system_embedding_config DROP COLUMN IF EXISTS generation_id;

-- 2) 旧 Java 检索链的分块表（P2 起正文块写入 document_body_chunk，向量写入 ai_index.chunk）。
--    必须先于 embedding_index_generation 删除：document_chunk.generation_id 仍是指向它的外键。
DROP TABLE IF EXISTS document_chunk;

-- 3) Java 侧向量索引代次与成员表（Python ai_index 取代）。
DROP TABLE IF EXISTS embedding_index_document;
DROP TABLE IF EXISTS embedding_index_generation;

-- 4) 项目级 Embedding 配置（V2 起统一走系统 Embedding 配置，代码标注为 deprecated）。
DROP TABLE IF EXISTS project_embedding_config;

-- 5) 早期知识库评测表。
DROP TABLE IF EXISTS knowledge_eval_result;
DROP TABLE IF EXISTS knowledge_eval_run;

-- 6) 早期 Agent 评测表。
DROP TABLE IF EXISTS agent_evaluation_result;
DROP TABLE IF EXISTS agent_evaluation_run;
DROP TABLE IF EXISTS agent_evaluation_case;
DROP TABLE IF EXISTS agent_evaluation_template;

-- 7) 旧定时 Agent 调度表（能力由外部调度器承担）。
DROP TABLE IF EXISTS agent_schedule_fire;
DROP TABLE IF EXISTS agent_schedule;

-- 8) 旧模型配置表（V42 已把数据迁到 user_ai_provider / user_model_purpose_assignment）。
DROP TABLE IF EXISTS model_purpose_assignment;
DROP TABLE IF EXISTS model_configuration;

-- 9) 旧项目级 MCP 绑定表（现由 agent_mcp_connection + agent_mcp_provider_admission 承载）。
DROP TABLE IF EXISTS agent_project_mcp_binding;

-- 10) Phase08 旧 temp_key 规划表（规划真值在 ai_task_plan_version / ai_task_plan_attempt）。
DROP TABLE IF EXISTS ai_task_plan_dependency;
DROP TABLE IF EXISTS ai_task_plan_task;
DROP TABLE IF EXISTS ai_task_plan_milestone;

-- 11) 早期幂等表（现由 ai_job / idempotency_record 之外的业务唯一约束承担）。
DROP TABLE IF EXISTS idempotency_record;