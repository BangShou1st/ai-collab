# P7 死代码与废弃表清理验收证据（2026-11-30）

> 阶段：P7（上位设计 `docs/design/ai-service-split-and-redis-2026-11-25.md` §11「做减法清单」、
> §13「阶段与验收门」、§18「废弃表在 P7 统一删除」）
> 基线：`dev @ 66b12632`（P6 收口提交），本次交付提交见 §6

---

## 1. 代码清理（按实际调用链）

### 1.1 旧 Java 推理入口（主代码，已删除）

| 删除项 | 判定依据 | 替代归属 |
| --- | --- | --- |
| `planning/application/TaskPlanGenerationOrchestrator.java`（1704 行） | `TaskPlanCommandService` 注入后**全仓无任何 `orchestrator.` 调用点**；`dispatch()` 无人调用 | Python worker（`ai_collab_worker/tasks/planning.py`） |
| `planning/application/TaskPlanModelClient.java` | 仅被上述编排器与已废弃的兼容构造器使用 | Python 模型内核 + 凭据租借 |
| `planning/application/PlanningToolLoop.java` | 仅被上述编排器使用（其余为 javadoc 提及） | Python 侧工具编排，Java 只执行只读工具 |
| `planning/infrastructure/ai/PlanningFallbackConfiguration.java` | `planningFallbackChatModelGateway` bean **零注入点** | — |
| `planning/application/PlanningModelConfigurationStore.java` | 仅 `TaskPlanModelClient` 注入 | — |
| `planning/application/PlanningPromptPolicy.java` | 主代码零引用（仅自身 + 测试） | Python 统一管理提示词 |
| `planning/infrastructure/ai/TaskPlanRuntimeProperties.java` / `PlanningModelConfiguration.java` | 仅上述编排器使用 | — |
| `planning/domain/DetailBatchPlanner.java` | 仅上述编排器使用 | Python 分批细节生成 |
| `infrastructure/ai/OpenAiCompatibleChatModelGateway.java` | 仅上述死 bean 使用 | — |
| `agent/application/runtime/AgentTracing.java` | 仅上述编排器引用 | — |
| `infrastructure/ai/embedding/ProjectEmbeddingController.java` + `ProjectEmbeddingConfigRepository.java` | 端点 `/api/v1/projects/{id}/embedding-config` 已标 `@Deprecated`，前端与 openapi **均无引用** | 系统级 Embedding 配置（`/admin/embedding-config`） |
| `infrastructure/ai/model/api/ModelConfigurationRequest/View.java` | 零引用，`/admin/models` 无后端实现 | — |

**结构化 schema 契约迁移**：骨架 / 细节 schema 从编排器迁到
`ai-collab-backend/src/main/java/com/shitulelv/aicollab/planning/domain/PlanningSchemaTemplates.java`，
能力探针（`AiCapabilityProbeService`）与规划结果回调共用同一份，保持「探针通过 ⇒ 真实规划可用」。

### 1.2 零引用死类（主代码，已删除）

`AgentDecisionParser`、`AgentContentPreviewPublisher`、`AgentToolOutputProjector`、
`DelegatedResearchPromptRenderer`、`DecideSnapshots`、`DynamicFixedDelayTrigger`、
`common/ai/prompt/PromptRenderer`、`common/retrieval/EvidenceBundle`、
`agent/job/AiJobAttemptRecord`、`project/infrastructure/entity/ProjectMemberEntity`。

其中 `AgentDecisionParser` 与 `AgentToolOutputProjector` 仍被两条**活测试**使用，
已从 `src/main` 迁到 `src/test`（同包名），保留测试能力、不再进入生产构建。

### 1.3 旧 Java 检索 / 索引链（测试目录，已删除）

`src/test/java/.../retrieval/pipeline/**`（18 个类）、`retrieval/` 下的 E1/E2/P9/P10 评测与基准 harness、
`rerank/**`、`document/application/service/DocumentIndexWriter` 与 `DocumentSearchService`（旧实现）、
`document/infrastructure/{mapper,repository}/LegacyDocument*`、
`infrastructure/ai/embedding/{EmbeddingIndexService, EmbeddingGenerationIntegrationTest, GeminiEmbeddingABBenchmarkPostgresTest}`。

**替代覆盖**：E1 迁 `ai_collab_worker/eval/e1_duretrieval.py`，E2 迁 `ai_collab_worker/eval/e2_rag.py`，
检索语义与引用复核由 `P2RemoteProjectKnowledgeSearchTest` / `KnowledgeHitVerifierTest` 覆盖。

### 1.4 开关（已于 P0 下线，本轮只做文档口径统一）

`RERANK_MODE`、`DECIDE_MODE`、`PLANNING_DRAFT_MODE`、`INTERNAL_AI_TOKEN_MODE=static`、
进程内 MQ 回落：在主代码与部署脚本中**已无定义**，只剩两处守卫：

- `ai-collab-deploy/scripts/{local,prod,staging}-compose-contract.mjs` 的**禁用键黑名单**；
- `ai-collab-backend/src/test/java/com/shitulelv/aicollab/deployment/DefaultOffConfigurationContractTest.java`
  的**反向断言**（断言这些键不得出现在部署配置里）。

### 1.5 收窄后保留项（须知的边界变化）

`ChatModelGateway` / `ModelTurnGateway` 的实现（`RoutingChatModelGateway`、`RoutingModelTurnGateway`）
在 P7 之后**只剩管理面「AI 供应商能力探针」一个消费者**
（`infrastructure/ai/user/AiCapabilityProbeService.java`）。业务推理（RAG / 问答 / Agent / 规划）全部在 Python。

---

## 2. 废弃表核对与迁移

新增迁移：`ai-collab-backend/src/main/resources/db/migration/V111__p7_drop_deprecated_tables.sql`
（**只增不改历史迁移**，幂等可重复执行）。

### 2.1 运行时引用核对（删除前）

| 表 | 主代码引用 | 测试引用 | 处置 |
| --- | --- | --- | --- |
| `document_chunk` | 仅 3 处注释 | 已随 1.3 的 harness 一并删除 / 迁移到 `document_body_chunk` | DROP |
| `embedding_index_generation` / `embedding_index_document` | 0 | 仅旧索引 harness | DROP |
| `project_embedding_config` | 仅已废弃的 `ProjectEmbeddingConfigRepository` | 已删除 | DROP |
| `knowledge_eval_run` / `knowledge_eval_result` | 0 | 0 | DROP |
| `agent_evaluation_{template,run,case,result}` | 0 | 0 | DROP |
| `agent_schedule` / `agent_schedule_fire` | 0 | 0 | DROP |
| `model_configuration` / `model_purpose_assignment` | 0（`agent_run.model_configuration_id` 是 V47 加的无 FK 裸列，指向 `user_ai_provider`） | 迁移测试在 V41/V42 目标版本插入 | DROP |
| `agent_project_mcp_binding` | 0 | 0 | DROP |
| `ai_task_plan_task` / `_milestone` / `_dependency` | 0 | Phase08 迁移安全测试在 V4/V5 目标版本使用 | DROP |
| `idempotency_record` | 0 | 1 处 MQ 旧占位语义插入 | DROP |

### 2.2 数据保留与引用完整性

- 历史 `knowledge_citation` 的 `chunk_id` 外键已在 **V106** 删除，引用身份（`document_id` / `chunk_no` /
  `content_hash`）已回填 ⇒ 删除 `document_chunk` **不会级联删除历史引用**。
- 业务真值不受影响：`document_body` / `document_body_chunk`（Java 侧正文块，供 Python 建索引）与
  `ai_index.chunk`（Python 侧向量索引）均保留。
- `system_embedding_config.generation_id` 列一并删除（代次已迁到 `ai_index.generation`）。

---

## 3. 隔离库备份 / 恢复验证 / 迁移演练（本轮实测）

隔离环境：独立容器 `p7-rehearsal-pg`（`pgvector/pgvector:pg17`，端口 15444，独立库
`p7_rehearsal` / `p7_restore` / `p7_fullchain`），与本机 dev 栈完全隔离。

| 步骤 | 操作 | 结果 |
| --- | --- | --- |
| 1 | 顺序应用 V1–V110 | 成功，`public` 88 张表 |
| 2 | 灌入代表性数据（用户 / 项目 / 文档 / `document_chunk` 行 / `project_embedding_config` 行 / 会话 / 消息 / 引用） | 成功 |
| 3 | `pg_dump -Fc` 备份 | 333191 字节，SHA-256 `a36257f836cfcbdd2831d74a30f90a2cfa318803cd7fbb926e7311178ef4de72` |
| 4 | `pg_restore` 到第二隔离库 `p7_restore` | 成功 |
| 5 | 逐表行数一致性核验 | **10/10 关键表全部一致**（`app_user` / `project` / `project_document` / `document_chunk` / `project_embedding_config` / `knowledge_session` / `knowledge_message` / `knowledge_citation` / `ai_task_plan` / `audit_log`） |
| 6 | 在恢复库上执行 V111 | 成功 |
| 7 | 废弃表核对 | **19 张全部消失** |
| 8 | 业务表核对 | **14 张全部保留**（`document_body`、`document_body_chunk`、`system_embedding_config`、`ai_job`、`agent_run`、`project_event`、`project_unread_counter` 等） |
| 9 | 引用完整性核对 | `knowledge_citation` 行数不变；引用身份 `document_id=3333…3333 / chunk_no=0` 完好 |
| 10 | 列清理核对 | `system_embedding_config.generation_id` 列数 = 0 |
| 11 | 全链演练：全新库顺序应用 V1–V111 | 成功，`public` 81 张表，**废弃表残留 0** |

演练脚本与临时产物在 `ai-collab-backend/target/p7-db-drill/`（git 忽略，不入库）。

---

## 4. 全量门禁（本轮实测）

| 门禁 | 结果 |
| --- | --- |
| 后端 `mvnw verify` | 见 §6（最终提交的结果） |
| Python `pytest` | **1038 passed / 4 skipped**（跳过项为未提供金标准夹具 / 未提供 ai_index + Ollama） |
| Python `ruff check` / `ruff format --check` / `mypy --strict src` | 全绿 |
| 前端 `lint` | 0 error（73 warning，存量） |
| 前端 `typecheck` | 通过 |
| 前端 `test` | 76 文件 / 546 用例通过 |
| 前端 `build` | 通过（chunk 体积告警为存量） |

> 本机跑 Python 全量前须 `Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY`：宿主环境里残留的
> `*_API_KEY` 会被 worker 的密钥白名单守卫拒绝（`ai_collab_worker/config.py:268`）。
> CI runner 无此环境变量，不受影响。

---

## 5. 顺带修复的 CI 阻断（交付前发现，均为 dev 基线既存问题）

1. **`container-test-guard.py` 引用了 9 个已删除的测试类**（`RetrievalCoveragePostgresTest`、
   `RetrievalQualityHardGatePostgresTest`、`AgentDelegationPostgresTest` 等），
   导致 `Backend (Maven verify)` 聚合 job 自 2026-11-29 起恒定失败。
   已逐条替换为仍然存活、覆盖同一保证的用例，并补入 P1/P4/P5/P6/P7 真实链路用例
   （Stream 派发、凭据租借、规划控制面、项目事件事务消息、Redis 协作、V111 迁移）。
2. **Python `ruff check` 18 项错误 + `ruff format --check` 4 个文件未格式化**，
   导致 `Python worker` job 恒定失败：`pipeline.py` 缺 `uuid` 导入（F821）、
   LangGraph 节点签名的 `config` 未使用（ARG001，改用 `# noqa` 而非改名，避免破坏 LangGraph 的关键字调用）、
   金标准测试的 Yoda 条件与超长行。

---

## 6. 交付与验收

| 项 | 值 |
| --- | --- |
| 交付分支 | `dev`（`main` 的合并仍由人通过 PR 触发） |
| 交付提交 | 见 `git log dev -1` |
| staging 候选 | 与 `dev` 同一提交（见 P7 部署与验收报告） |
| 证据目录 | `docs/acceptance-evidence/2026-11-30/p7-cleanup-closeout/` |
| 截图 / 录屏 | 不入库；外置归档路径与 SHA-256 登记在 P7 部署与验收报告中 |