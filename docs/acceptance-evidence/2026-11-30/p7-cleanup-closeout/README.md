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
| 后端 `mvnw.cmd verify` | **1902 tests, 0 failures, 0 errors, 23 skipped，BUILD SUCCESS**（约 31 min） |
| 后端 `container-test-guard.py` | **1891 tests / 23 skipped / 0 failures / 0 errors / 330 个测试类**，全部必需类通过 |
| Python `pytest` | **1038 passed / 4 skipped**（跳过项为未提供金标准夹具 / 未提供 ai_index + Ollama） |
| Python `ruff check` / `ruff format --check` / `mypy --strict src` | 全绿 |
| 前端 `lint` | 0 error（73 warning，存量） |
| 前端 `typecheck` | 通过 |
| 前端 `test` | 76 文件 / 546 用例通过 |
| 前端 `build` | 通过（chunk 体积告警为存量） |
| GitHub Actions（`dev` push） | **全部 job 成功**：`P0 production configuration and backup contracts` / `Backend tests (shard 1/3、2/3、3/3)` / `Backend (Maven verify)` / `Frontend (pnpm)` / `Python worker`；`Image build & container smoke` 与 `Publish images to GHCR` 按设计仅在 PR / `main` / 版本标签触发，dev push 上为 skipped |

> 本机跑 Python 全量前须 `Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY`：宿主环境里残留的
> `*_API_KEY` 会被 worker 的密钥白名单守卫拒绝（`ai_collab_worker/config.py:268`）。
> CI runner 无此环境变量，不受影响。
>
> **Windows 上后端必须用 `mvnw.cmd` 而不是 `bash ./mvnw`**：后者在 WSL 里用的是 Linux 版 JDK，
> 看不到 Docker Desktop 的命名管道，Testcontainers 会整体退化成「找不到 Docker 环境」——
> 本轮实测 `bash ./mvnw verify` 把 **440 项容器用例静默跳过**（看起来「绿」实则没跑容器），
> `mvnw.cmd verify` 才是真实容器覆盖。判定口径见 README「提交前自检流水线」小节。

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
| 交付提交 | `13940e6c` — `refactor(p7): 删除旧 Java 推理入口与废弃表，统一文档口径并修复 CI 门禁` |
| staging 候选 | 与 `dev` 同一提交（见 P7 部署与验收报告） |
| 证据目录 | `docs/acceptance-evidence/2026-11-30/p7-cleanup-closeout/` |
| 截图 / 录屏 | 不入库；外置归档路径与 SHA-256 登记在 P7 部署与验收报告中 |

### 6.1 分支收口

本地与远端现在都只剩 `main` 与 `dev`：

| 分支 | 处理 | 依据 |
| --- | --- | --- |
| `ai-service-split` | 本地 + 远端删除 | 本地 tip `d954ddd2` 与远端 tip `6cce6b89` 的全部提交都已是 `dev` 的祖先 |
| `p3-golden-fixture` / `p3-java-relay` / `p3-python-qa` | 本地 + 远端删除 | 提交全部并入 `dev` / `main` |
| `p2-switch` | 本地 + 远端删除 | 远端 tip `ca403772` 已并入 `dev`；本地 tip `eb9fc0e6` 是与 `dev` 的 `ed8a0218` 内容等价的重复提交，已先打 **`archive/2026-11-30/p2-switch`** 归档标签（并推送到远端）再删除 |
| `target/p3-baseline-worktree` | 移除 | detached HEAD `ed8a0218`，0 个未并入 `dev`/`main` 的提交，无本地改动 |

`main` 的合并仍由人通过 PR 触发，本轮未触碰 `main`。

### 6.2 本机 Docker 清理与内存实测

| 项 | 清理前 | 清理后 |
| --- | --- | --- |
| 容器总数 | 36 | 26 |
| 本项目退役容器 | `p4-postgres`/`p4-redis`/`p4-minio`、`e2-postgres`/`e2-redis`/`e2-minio`、4 个 Testcontainers 残留容器 | 已删除（含其匿名卷） |
| 孤立 Testcontainers 网络 | 4 个（附着容器数均为 0） | 已删除 |
| 退役镜像 | `ai-collab-p2-check:local`（776 MB） | 已删除 |
| 构建缓存 | 1.543 GB | 940.5 MB（回收 602.1 MB） |
| 保留项 | `ai-collab-postgres` / `ai-collab-redis` / `ai-collab-minio` 及其 3 个命名卷、`ai-collab-ai-worker:dev` 镜像；`geocoupon-*` / `gate6-*` / `drill-*` / `ai-costops-*` 等其它项目容器与卷**一律不动** | 不变 |

内存实测（本机物理内存 16091 MB）：

| 时点 | 已用 | 空闲 | `vmmemWSL` + Docker Desktop 进程工作集 |
| --- | --- | --- | --- |
| 清理前 | 11929 MB | 4163 MB | 951.3 MB + 约 301 MB |
| 退出 Docker Desktop 后 | 10476 MB | **5616 MB** | **0**（`docker-desktop` WSL 发行版已 Stopped，无残留进程） |

**净释放空闲物理内存 +1462 MB**。本地无待运行的 Docker 工作负载，已按规范正常退出 Docker Desktop。

### 6.3 远端（InstaBox `box-aae54f`）——本轮被服务商锁定，未执行写操作

只读核对结论：**staging 独立，不承载正式站、不与正式站共库**，理论上允许部署。
但 2026-11-30 服务商侧对该 box 下发了自动滥用锁定（`cooldownReason=abuse_proxy`，
`cooldownUntil=2026-12-01T01:55:16Z`），`start` 与 `exec` 均返回 `machine_cooldown`，
公网入口 8443 返回 409。已按 skill 指引提交人工复核工单。
解除锁定后的完整执行顺序见同目录 `staging-deploy-runbook.md`（含磁盘回收、备份、
镜像构建、迁移、健康门禁与 `bsk` 验收清单）。

## 7. P7 staging 部署准备（2026-11-30）

- 已核对起始候选：`dev @ c321701dad619764f3680b9101e5672784780e8c`。最终部署构建候选固定为 `dev @ 8667ce1958956198485d27db811406aecb66a1d6`；对应 PR #55 的 merge commit 为 `main @ 6cc4a6a2986ff311407aaa2c4701fb972c941b71`。二者 Git tree 完全相同，runbook 固定核验二者 tree 一致后才允许构建。
- 指定基线 CI：[`46362877522`](https://github.com/BangShou1st/ai-collab/actions/runs/46362877522)，workflow_dispatch，head SHA 为 `c321701dad619764f3680b9101e5672784780e8c`。该 run 的测试、后端镜像构建与容器冒烟均成功；GHCR 发布按非 main 触发规则跳过。
- 最终候选 PR：[#55](https://github.com/BangShou1st/ai-collab/pull/55)，head `8667ce1958956198485d27db811406aecb66a1d6`；PR CI [`46369764376`](https://github.com/BangShou1st/ai-collab/actions/runs/46369764376) 全部成功，包含 required checks、后端三分片、隔离生产拓扑/恢复、镜像构建与容器冒烟。PR 于 2026-11-30 合并。
- main CI 与正式镜像发布：[`46371065890`](https://github.com/BangShou1st/ai-collab/actions/runs/46371065890)，head `6cc4a6a2986ff311407aaa2c4701fb972c941b71`，CI 与 `Publish images to GHCR` 均成功。backend `ghcr.io/bangshou1st/ai-collab/ai-collab-backend:sha-6cc4a6a2986f` digest `sha256:cc9fc889fde638ea6b4c6f7f4d699b554122aaaa970f8e705fd29a5a26685a08`；frontend `ghcr.io/bangshou1st/ai-collab/ai-collab-frontend:sha-6cc4a6a2986f` digest `sha256:c6b3084f0700f1f34f9d0d1f5890a2ba832488957873237afae2fe5a145f6190`。发布任务只推送 GHCR，不部署 staging。
- 部署入口：`box-aae54f` → Compose 项目 `ai-collab-staging`；浏览器入口 <https://8443-agqyc3kteqehqgazwefpmhwulu.instabox.tech/>。完整命令见 [`staging-deploy-runbook.md`](staging-deploy-runbook.md)。
- 本机复核：使用全合成、非真实凭据配置，`docker compose config --quiet`、staging Compose 合同、`backup-safety-contract.sh` 均通过；Runbook 的 15 个 Bash 代码块通过 `bash -n`。未启动 staging 服务或连接真实数据库 / MinIO。
- 独立临时 worktree `c321701dad619764f3680b9101e5672784780e8c` 的前端 frozen install 与 build 通过（只有既有 chunk 大小告警）；worker 镜像构建成功，image ID `e984169200e4`；egress 镜像构建成功，image ID `efd2e48e78fc`。本机后端 Dockerfile `buildx --check` 通过；完整构建在固定 JRE digest 层连续约四分钟无字节进展后停止。本轮指定 CI 的同 SHA 后端镜像构建和容器冒烟成功。未清理 Docker 中其它项目的容器、镜像或数据卷。
- 候选 SHA、PR 与 main CI 链接、GHCR tags/digests 和部署入口均记录如上；逐条执行步骤固定在 staging runbook。
- 服务商恢复后的最新备份、实际部署、V104→V111 核验、bsk 八项验收及远端清理均仍待执行，清单在 staging runbook 末尾；本轮没有对远端 box 发起操作。
