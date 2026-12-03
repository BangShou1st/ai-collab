# 能力矩阵

## 2026-12-02 服务商连接与显式模型选择（V114）

| 能力 | 当前实现 | 验证口径 |
| --- | --- | --- |
| 服务商连接 × 多模型 | `ai_provider_connection` 管理连接端点与凭据；`user_ai_provider` / `shared_ai_provider` 关联多模型配置，模型各自维护窗口、输出上限、温度、能力及启停状态 | `V114ProviderConnectionMigrationPostgresTest`、`ProviderConnectionAdminSharedPoolTest` |
| Agent / RAG / 规划显式选模 | 新请求传 `modelConfigId`，Java 校验模型和连接启用及调用权限；Run 与规划草稿保存本次模型 | DTO/服务层测试 + V114 迁移集成；真实黑盒结果见 2026-12-02 最终验收报告 |
| 运行期间模型锁定 | Agent Run 将模型 ID 持久化，审批、澄清和暂停恢复沿用锁定配置；新一轮可重新选模 | `AgentRunService*Test`、Worker 模型配置线协议测试 |

## 2026-12-03 Agent Observation Masking 与 500K Harness 复测

| 能力 | 当前实现 | 验证口径 |
| --- | --- | --- |
| 按水位折叠早期工具结果 | 估算活跃消息达到正数 `soft_trigger_tokens` 的 65% 后才折叠早期工具结果；低于水位时完整保留 ToolMessage，最近两轮始终原样保留 | Worker `test_observation_masking_*`；2026-12-03 全量 `pytest` 1,071 passed / 4 skipped |
| 小窗口上下文压缩 | 优先使用服务端软压缩线；缺少软线时按模型窗口 85% 兜底；上下文重估后压缩摘要进入模型请求 | `test_pre_compaction_runs_before_first_model_on_small_window`；Worker 全量测试 |
| T1 500K 模型复测 | 10 步 / 21 工具调用，`forced=false`；206,449 输入 tokens、174,336 缓存 tokens（84.4%）；上下文 24,772 / 500,000；22 条真实引用 | `runId=ebe83ead-f82a-4fb0-9c41-8cbbb12ea6d7` 的 `agent_run`、事件和工具账本；阶段 A 为 14 步 / 32 工具、缓存命中 61.1% |

## 2026-12-03 T8 规划修复与草稿复测

| 能力 | 当前实现 | 验证口径 |
| --- | --- | --- |
| REPAIR 范围序列化 | 规划反思允许范围中的 `set[str]` 在进入修复提示前排序并序列化为 JSON 数组 | Python 回归覆盖 SKELETON → DETAIL → REFLECT(HARD) → REPAIR → REFLECT 全链 |
| 规划 attempt 凭据租借 | 短令牌绑定 `plid` / `aid`；仅活动中的当前 attempt 可按模型代际申请 EMBEDDING / RERANK 租约，过期或旧 attempt 拒绝 | `CredentialLeaseServiceTest` 覆盖当前与陈旧 attempt |
| 终态工具活动统计 | Run 已进入终态后，只有 `TOOL_CALL_PROPOSED` 而没有 `TOOL_CALL_STARTED` 的提案从终态执行统计中排除 | `agent-activity` 回归测试覆盖终态提案 |
| T8 草稿状态 | 新规划 `e5558ebd-9412-49a3-90aa-d0708099a5dd` 为 `READY v4`，4 项负责人提示已处理；原规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 保持 `READY_WITH_ISSUES` | UI 与 PostgreSQL 只读核对：新草稿 active attempt=false、confirmed=false、确认记录 0；未创建正式任务 |

## 2026-12-03 三栈最终门禁

| 层 | 结果 | 记录 |
| --- | --- | --- |
| 后端 | `mvnw verify` PASS：1,951 tests、0 failures、0 errors、23 skipped | Windows 原生 PowerShell；Testcontainers 创建隔离 PostgreSQL；`BUILD SUCCESS` |
| Python Worker | PASS：pytest 1,071 passed / 4 skipped；Ruff check、239 文件 format check、strict mypy 106 源文件通过 | `uv run --locked`；测试子进程未继承 `*_API_KEY` 环境变量 |
| 前端 | PASS：lint 0 errors / 46 warnings；typecheck；92 test files / 622 tests；build | Vite 仍提示 bundle size，未影响构建退出码 |

## 2026-12-02 个人 AI 上下文窗口与 Agent 工作区交互（V113）

| 能力 | 当前实现 | 验证口径 |
| --- | --- | --- |
| 个人模型上下文窗口 | `user_ai_provider.context_window_tokens` 支持个人覆盖；缺省沿用管理员 `ai_model_profile`；个人值以未核实估算参与 Agent 预算 | `ModelWindowResolverTest` + V113 PostgreSQL 迁移/仓储集成 |
| Agent 工作区 | 状态条固定于对话外层；消息滚动条锚定聊天列右侧；等待澄清显示实际问题，暂停/等待态去重 | 前端交互回归 + bsk 页面截图，最终验收记录待补 |

## 2026-12-01 Agent Harness、工作台与 MQ 融合（V112）

> 设计：[agent-harness-workspace-and-mq-fusion-2026-12-01.md](design/agent-harness-workspace-and-mq-fusion-2026-12-01.md)
> 验收记录：[harness-workspace-mq-fusion](acceptance-evidence/2026-12-01/harness-workspace-mq-fusion/README.md)

| 能力 | 当前实现 | 验证口径 |
| --- | --- | --- |
| Java↔Python 会话预算 | Java 显式映射 `NONE→OK`、`FINALIZE→FINALIZE`、`EXHAUSTED→EXHAUSTED`；Python 保留 `SOFT/HARD` 向后兼容 | Java JSON 与 Python Pydantic 契约测试 + 全量门禁，真实模型运行结果见验收记录 |
| 压缩历史与用量账本 | 摘要跨运行继承；上下文只取压缩边界之后消息；压缩次数累计，未发生有效压缩时不覆盖摘要 | PostgreSQL 集成测试 + 真实长对话结果见验收记录 |
| 私有会话与写审批 | MEMBER 仅能读取自己的会话提案；OWNER/ADMIN 可处理项目待审提案；通用写工具生成审批提案，批准前不写业务表 | 服务层与 PostgreSQL 集成测试 + bsk 场景结果见验收记录 |
| AI 统一限流 | KNOWLEDGE_QA、AGENT_RUN、TASK_PLAN 共用 `(userId, purpose)` Lua 滑动窗口，超限返回 429 | 用途/窗口单测 + 入口接线测试 |
| 项目记忆新鲜度 | 文档与项目事件经 RocketMQ 消费组驱动失效和候选抽取，并清理 Redis L1 缓存 | 真实 RocketMQ、本地数据库和 UI 场景结果见验收记录 |
| Agent 工作台 | 通用对话、原生工具调用、行内审批；单一顶部条与上下文/轨迹/产物三栏检查器 | 前端完整门禁 + bsk 六场景；边界与截图 SHA-256 见验收记录 |
| Flyway | **V1–V112**，连续 112 个迁移版本；V112 新增压缩、Token、工具/记忆/文档快照字段及事件类型 | 本地全新开发库从 V1 顺序迁移至 V112 的结果见验收记录 |

## 2026-11-30 P7 做减法与废弃表清理（收口）

> 上位设计：[ai-service-split-and-redis-2026-11-25.md](design/ai-service-split-and-redis-2026-11-25.md) §11 做减法清单 / §13 P7 阶段 / §18 停止条件
> 结论：**每个能力只有一个负责方、一条主路径**——Python 负责「怎么想」，Java 负责「能不能做、做了算不算数」。

| 能力 | 现状 | 实测证据 / 边界 |
| --- | --- | --- |
| 规划推理（骨架/细节/修复/反思） | **只走 Python worker**。Java 侧旧实现（`TaskPlanGenerationOrchestrator` 1704 行、`TaskPlanModelClient`、`PlanningToolLoop`、`PlanningFallbackConfiguration`、`PlanningModelConfigurationStore`、`PlanningPromptPolicy`、`DetailBatchPlanner`）已在 P7 全部删除 | 隔离库 `mvnw test-compile` + 全量 `mvnw verify` 通过；规划生成链路仍由 P5 的 Java→Redis→Python→Java 8/8 场景覆盖 |
| 规划结构化 schema 契约 | 迁到 `planning/domain/PlanningSchemaTemplates.java`（Java 单一来源），作为 Python 生成与能力探针共用契约 | `PlanningSchemaTemplatesTest` 覆盖骨架 / 细节 schema 边界；探针通过仍等价于「真实规划该模型可用」 |
| Java 侧模型网关 | **收窄为仅管理面「AI 供应商能力探针」一个消费者**（`AiCapabilityProbeService`）。业务推理（RAG / 问答 / Agent / 规划）全部在 Python | `OpenAiCompatibleChatModelGateway`（无消费者）已删除；`RoutingChatModelGateway` / `RoutingModelTurnGateway` 保留供探针与凭据路由 |
| Java 侧检索 / 索引代次 | Java 检索管线、Java 侧 `embedding_index_generation` / `embedding_index_document` 实现与测试脚手架已删除；检索由 Python 在 `ai_index` 内完成，Java 只做 ACL 与引用复核 | `retrieval/pipeline/**` 与 Java 检索评测脚手架（E1/E2 Java 侧）已删除，E1/E2 改由 Python 评测脚本承担 |
| 模式与开关 | `RERANK_MODE` / `DECIDE_MODE` / `PLANNING_DRAFT_MODE` / `INTERNAL_AI_TOKEN_MODE=static` / 进程内 MQ 回落 **P0 已下线**；P7 确认运行期零引用，只保留黑名单守卫（`*-compose-contract.mjs`、`generate_staging_env.py`）与反向断言（`DefaultOffConfigurationContractTest`） | 生产 `application.yml` / `compose.prod.yml` / `compose.staging.yml` 均无这些键；环境变量误留不会导致启动失败 |
| 废弃表（V111） | `V111__p7_drop_deprecated_tables.sql` 一次删除 **19 张**已无运行时引用的表：`document_chunk`、`embedding_index_document`、`embedding_index_generation`、`project_embedding_config`、`knowledge_eval_result` / `knowledge_eval_run`、`agent_evaluation_result` / `_run` / `_case` / `_template`、`agent_schedule_fire` / `agent_schedule`、`model_purpose_assignment` / `model_configuration`、`agent_project_mcp_binding`、`ai_task_plan_dependency` / `_task` / `_milestone`、`idempotency_record`；并删 `system_embedding_config.generation_id` 列 | 隔离库实测：19 张全部消失、14 张业务表保留、`knowledge_citation` 行与引用身份（document_id/chunk_no/content_hash）完好无级联丢失、V1→V111 全链在全新库可顺序应用；`V111DeprecatedTablesMigrationPostgresTest` 固化为回归 |
| 迁移版本 | **V1–V111**（共 111 个版本）。V104–V110 为 P1–P6 新增，V111 为 P7 废弃表清理；全程只增不改，未改写任何历史迁移 | `flyway_schema_history` 中 V111 `success=true`；迁移前 `pg_dump` 留档 + 恢复行数逐表一致（10 张关键表全 match） |

## 2026-11-30 P6 协作读模型与项目事件事务消息

> 验收报告：[p6-redis-collaboration-01](archive/reports/p6-redis-collaboration-01-delivery-20261130.md)
> 契约：[p6-redis-collaboration-and-project-events-2026-11-29.md](design/p6-redis-collaboration-and-project-events-2026-11-29.md)
> 证据：[p6-redis-collaboration-01](acceptance-evidence/2026-11-30/p6-redis-collaboration-01/README.md)

| 能力 | 现状 | 实测证据 / 边界 |
| --- | --- | --- |
| 审批事务一致性 | 调用方已持有事务时改为「半消息 → 本地写加入外层事务 → afterCommit 确认」；Broker 不再早于 PostgreSQL 提交 | 真实 PG + RocketMQ：业务写后强制回滚，任务/提案/账本/审计/事件行与消费结果全部为零；正常批准与同幂等键重试均只执行一次 |
| 项目事件事务消息 | `project-events` + 三个消费组（动态扇出 / 未读 / 通知）在 local、staging、prod Compose 均预建 topic、消费组与 DLQ | E8：Broker 停机写 503 且业务/事件行不落库；恢复重试 201；注入 eventId 回查 `checkBackConsumed=true`，孤儿 0/0 |
| 协作动态与未读 | 稳定游标分页、未读读时清零、Redis 丢失后从数据库重建、在线 TTL、日活 HLL、Lua 限流 | E7：200 事件、扇出 7.44 事件/s、收件箱 P99 94.8ms、分页 200 条 0 重复 0 遗漏；bsk：加载更多与未读 1→0 通过 |
| 看板缓存互斥 | `redisson` 默认；熔断打开时短路跨实例锁，避免停机首调用被锁客户端重试拖长 | E6：回源 none/in-process/redisson = 2/2/1；三档 200/200 成功；P99 501.83/504.04/574.51ms |
| 文档索引旁路影响 | 50 份文档全量索引期间只读接口保持可用 | E5：全部 READY 849.406s；空闲 P99 27.9ms、负载 P99 38.83ms |

## 2026-11-29 P5 任务规划迁 Python（Java 控制面 + Python 推理面）

> 验收报告：[p5-planning-python](acceptance-evidence/2026-11-29/p5-planning-python/README.md)
> 契约：[p5-planning-python-contract-2026-11-29.md](design/p5-planning-python-contract-2026-11-29.md)

| 能力 | 现状 | 实测证据 / 边界 |
| --- | --- | --- |
| 规划推理（骨架/分批细节/修复/反思） | **迁 Python worker**；Java 创建 attempt 并 AFTER_COMMIT 派发 Redis Stream `PLAN_GENERATE` | 真实 Java→Redis→Python→Java 链路 8/8 场景 PASS；外部模型使用确定性 mock，未验证真实供应商质量 |
| 全量生成 | Python 先回调 `/skeleton` 落 `AI_SKELETON`，再提交完整 draft；Java 终检写 `AI_COMPLETE` | `READY`，v1 骨架 + v2 完整版本，2 任务；重复派发仅 1 条成功 attempt |
| 细节失败与重试 | 骨架提前落库；细节失败保留 `DETAIL_GENERATION_FAILED` 与骨架，重试沿用任务身份 | 失败后仅 v1 骨架；重试 `READY`；旧 attempt 迟到回调 HTTP 409 |
| 局部重生成 | 模型只产出受限 patch；Java 用冻结 `repairScope` 套用到最新版本 | 仅选中 `t1.description` 改变；`t2` 与 `t1` 其它字段保持 |
| 权限与来源 | Java 计算项目 ACL/可见文档并下发；Python 只在该范围检索；回传来源由 Java 数据库重验 | 跨项目访问 404；Agent `seedEvidence` 的 `S1` 可追溯，来源不越权 |
| 取消/租约/旧 attempt | `active_attempt_id + generation_seq + claim_epoch + lease` fencing；补偿扫描重派 | 运行中取消 `CANCELED` 且零版本；Worker 停止后 epoch 0→1 接管并 `READY` |
| 确认幂等 | 沿用确认唯一键/请求哈希；重复确认返回同一响应 | 同键重复确认同一 `confirmationId`，2 任务/1 里程碑/1 依赖无重复副作用 |
| 前端页面 | API/轮询/编辑与确认入口不变 | bsk：创建 → 轮询 `READY` → 人工编辑 v3 → 确认 → 任务看板 2 任务；截图外置归档 |

## 2026-11-29 P4 Agent 服务化收尾（LangGraph 推理 + Java 控制面）

> 验收报告：[p4-agent-service-split-closeout](acceptance-evidence/2026-11-29/p4-agent-service-split-closeout/README.md)
> 契约：[p4-agent-contract-2026-11-28.md](design/p4-agent-contract-2026-11-28.md)

| 能力 | 现状 | 实测证据 / 边界 |
| --- | --- | --- |
| Agent 推理循环 | **迁 Python LangGraph**（`prepare → agent → tools → finalize`，Postgres checkpoint） | 崩溃恢复 20/20 成功，P50 19.97s / P99 22.08s（隔离栈租约 20s、补偿 5s） |
| Java 控制面 | 保留 run 状态机、租约/epoch、权限、工具执行、审批、事件落库与 SSE 出口 | 工具实际执行次数与账本双口径一致，20/20 恰好 1 次，重复执行 0 |
| 写操作人工审批 | 审批写**只提案不执行**；批准/拒绝各自在独立事务内结算账本 | 审批前 0 行 → 批准后恰好 1 行、SUCCEEDED、账本 SUCCEEDED；拒绝后 0 行、提案/账本 REJECTED、run 仍 SUCCEEDED |
| 挂起与续跑 | Python `interrupt` → `WAITING_FOR_APPROVAL` → `claim_version+1` → checkpoint 恢复 | 真实审批端点（nonce + expectedRevision + Idempotency-Key），事件序完整含 `APPROVAL_APPROVED/REJECTED` |
| 工具账本 | 预订→派发证据→收口三段；`reservation_epoch` 支持崩溃接管；审批提案按 `proposalId` 精确结算 | 旧代次接管只在"无派发证据"时允许；UNKNOWN 不自动重发 |
| 代际绑定 Embedding 租借 | Agent run 以 `rid/ep` 申请 EMBEDDING，校验项目/请求人/活跃状态 | 本项目检索到真实引用（`FW-JJ-2025-02`），空项目同题 0 引用；`run+taskId` 混用被拒 |
| SSE 跨实例扇出 | A 订阅 / B 写入，Redis Pub/Sub 唤醒 + DB 游标追赶 | 100 客户端 100/100 完成、零丢失、零重复、144 次真实断线重连；实时 P50 331ms，重放 P50 34.6s（含断线空窗） |
| SSE 补发收口 | 终态且游标追平即关闭；订阅建立即发注释帧提交响应头 | 修复前 100 并发下 83 条连接悬挂、首字节 1–5s；修复后无悬挂 |
| 可见性门禁 | 订阅建立强校验 + 订阅级 5s 有界复核（正文帧/持久事件共用） | 批级/帧级不再逐次开事务，撤权最多延迟 5s 生效 |
| 知识问答 TTFT | Java 中继 → worker `qa:stream` | P50 301.2ms / P99 614.3ms（真实语料 6 篇 + 真实 Ollama embedding） |

## 2026-11-28 P3 知识问答迁 Python（Java 中继上线）

| 能力 | 现状 | 关键实现 / 边界 |
| --- | --- | --- |
| 问答生成（消歧/路由/检索/装配/生成/预检） | **迁 Python**（契约 [p3-qa-contract-2026-11-28.md](design/p3-qa-contract-2026-11-28.md)，Q1–Q14 决议） | worker `POST /v1/knowledge/qa:stream`（scope `knowledge:qa`）；金标准 `p3_*.v1.jsonl` 逐字节对拍 |
| Java 中继 | `KnowledgeQaRelayService`：入站门（成员/属主/开关/限流）→ visible+history 下发 → SSE token 中继 → finalize 全文一致性校验 → `KnowledgeHitVerifier` 引用复核 → 落库 → citations/done | 事件序不变（`token*→citations→done`）；错误终止不落库；断线作废本轮（Q8=a） |
| 查询理解（QueryRouter 等） | **迁 Python**；Java 门面对 Agent/规划调用方固定 `HYBRID` + 原始查询（P4 再评估） | 元数据过滤解析不再作用于 Java 调用方（已知行为变化） |
| `QueryPlanGatewayClient` | **删除**；`/v1/rag/plan` 端点保留（Q5=a），问答 COMPLEX 分支进程内直调 | worker 配置 `AI_WORKER_QA_PLAN_ENABLED`（默认 true，Java `query.plan.enabled` 语义随迁） |
| PromptPack | Java 预取收缩至 12 个 scenario key；`knowledge.*` 两条随装配迁 Python（Q12=a） | `PromptKeys.all()` 12 条；前端零改动 |
| 问答调用日志 | worker 用量上报（`caller_type=PYTHON`），Java `aiLogs` 写点删除（Q13=a） | — |

## 2026-11-15 本地可选能力复验与规划同名保护

| 能力 | 本轮事实 | 状态 / 边界 |
| --- | --- | --- |
| 专用 Reranker（Qwen3-Reranker-0.6B） | 本地 `llama-server` 18081 真实 `/rerank`；Agent `search_project_knowledge` 8 候选进入 `ConfiguredReranker`，`candidates=8 totalMs=2036 modelMs=2036`，无 `inline_candidate_limit`、无 fallback；v1/v2 3000ms 超时保留为失败证据，v3 `maxLength=96` 通过 | `TESTED(REAL_PROCESS)` / `MEASURED_LOCAL`；仅本地启用，生产默认不变 |
| Memory Job（W5） | 主后端 8090 临时开启 `MEMORY_JOB_ENABLED=true` + Ed25519，worker 19100 `/v1/jobs` 200；Job `SUCCEEDED`、1 候选、UI 批准后 1 条 `ACTIVE`；同一 8090 Run `memoryChars=679` 并引用项目记忆 | `TESTED(REAL_PROCESS)`；生产默认仍为 `false` |
| QueryPlan + Prompt Registry | 隔离后端 18097 + 专用 worker 19102：Prompt Registry `source=REMOTE entries=14`；QueryPlan `/v1/rag/plan` 200、`ADOPTED confidence=0.62 subQueryCount=4`；MQ 仅验 `MQ_ENABLED=false` 的进程内回落 READY | `TESTED(REAL_PROCESS)`；真实 RocketMQ broker 未执行 |
| 规划同名副本保护 | 后端补齐里程碑同名/与项目既有名称冲突的 `DUPLICATE_TITLE` / `EXISTING_TITLE_SIMILAR`；提示词禁止原样复用已有标题；前端确认区列出冲突并要求“仍然创建/返回修改”二次确认 | 34 后端定向用例 + 22 前端组件用例；警告仍非硬阻断，保留人工覆盖路径 |

## 2026-11-14 当前全能力与开关台账（在用 / 可配置开启 / 冻结储备）

> 本节的“设计前基线”表格记录 `dev @ d2a8517b` 的历史状态，仅作追溯；当前结论以
> 下方“2026-11-14 本地接线收口”台账为准。Wave 1 接线与 Wave 2 真进程联调均已完成，
> 生产/CI 默认仍保持关闭。
> **2026-11-14 复核判分**：Wave 1.5–Wave 3 经中心复核判定 **PASS**（完整 `mvnw verify` `3123` 用例绿、`demo6` JIT=on HTTP P95 `20.228ms`、五条真进程闭环均实测留档，双 CI run `43572302573` / `43573112183` 全绿）；两个退役共享库及预设通道已于同日移除并归档（见 [实施设计](archive/design/remove-zen-kilo-shared-libs-2026-11-14.md)），全站共享模型改由类型安全的 `boolean shared` 标识。
> 详细设计与执行证据见 [local-system-wiring-and-verification-2026-11-14.md](design/local-system-wiring-and-verification-2026-11-14.md)
> 、[Wave 2 真进程证据](acceptance-evidence/2026-11-14/local-wiring/wave2/README.md)
> 和 [local-wiring/report.md](acceptance-evidence/2026-11-14/local-wiring/report.md)。

### 2026-11-14 本地接线收口（Wave 2 已完成）

| 能力 | 生产/CI 默认（仓库） | 本轮事实 | local 默认 / 限制 |
| --- | --- | --- | --- |
| 专用 Reranker + top-8 inline | `retrieval.configured-rerank.enabled=false`、`retrieval.inline-rerank-top8=false` | BSK 发布并绑定 v3 档案；Agent RAG_V2 真实调用 ConfiguredReranker；9 样本 P95 `280ms`，top-8 样本 `candidates=8`，无 `inline_candidate_limit` | local 默认开启；实测 `MEASURED_LOCAL` |
| RAG 策略路由 | **`retrieval.qa-mode=STRATEGY_AWARE`**（全局应急降级 `RETRIEVAL_FORCE_LEGACY_DENSE=false`） | `KNOWLEDGE_QA` / `AGENT_RESEARCH` / `PLANNING_SOURCE` / `PLANNING_TOOL_LOOKUP` 统一走 `ProjectKnowledgeRetrieval.IntentRequest` 与完整 `QueryRouter` | 全环境默认 `STRATEGY_AWARE`；可设 `RETRIEVAL_FORCE_LEGACY_DENSE=true` 即时回退 |
| QueryPlan 接入 | `QUERY_PLAN_ENABLED=false` | 真实 worker `ADOPTED confidence=0.62`；低置信度/超时 stub 均安全回退 | local 默认关闭，按需 `QUERY_PLAN_ENABLED=true` |
| 本机回环白名单 | `ai.outbound.local-allowed-targets=""` | 真进程使用 `127.0.0.1:3425` 调本机 Magpie；未改生产默认 | local 默认精确放行 `127.0.0.1:3425` |
| demo6 任务分页 | 不改变业务默认 | Wave 1.5 改造后 JIT=on HTTP P95 `20.228ms`（10k 任务、200 条、102,311 bytes）；JIT 保持 on | `MEASURED_LOCAL`；更大数据量仍建议索引/keyset |
| ArchUnit 最小护栏 | 仅 test scope | 3 条规则 + 5 条历史 domain→infrastructure 边显式冻结；全量 Java 门禁绿 | 无 |
| 前端项目记忆抽屉 | `MEMORY_JOB_ENABLED=false` | BSK 真 UI 触发 Job、审批候选；Ed25519 `/v1/jobs` `SUCCEEDED`；下轮 Agent 召回两条 ACTIVE 记忆 | local 默认关闭；按需 `MEMORY_JOB_ENABLED=true` + Ed25519 |
| F1 Decide v4 | 不改变运行默认 | v1/v4 真 worker 采数：golden 一致率 `0.95` / `0.953125`，JSON 合法率 `1.0`；`qualityClaim=NOT_VERIFIED`，adversarial rejectedRate `0.0` 不作为质量结论 | `MEASURED_LOCAL` |
| F2 Decide 真 Worker | **开关已下线**（P0 删 `DECIDE_MODE`） | shadow 1 次 CALL_TOOL agreement=match；python `python:CALL_TOOL`、`python_fallback:decision_final`、停 worker `python_fallback:worker_unavailable` | 历史记录；现在只留黑名单守卫与反向断言，`DECIDE_MODE` 已无运行期语义 |
| G Planning 真 Worker | **开关已下线**（P0 删 `PLANNING_DRAFT_MODE`） | shadow 成功 9.4s、schema pass；python `python:SKELETON`、Java detail/reflect、确认后 3 任务；worker 422/停机均回退 | 历史记录；规划推理 P5 起整体迁 Python，P7 已删除 Java 侧生成实现 |
| 服务令牌 Planning scope | **开关已下线**（P0 删 `INTERNAL_AI_TOKEN_MODE`，Ed25519 唯一） | 修复 `SERVICE_SCOPES` 缺少 `planning` 导致的 Ed25519 401；定向 18 项 exit=0 | 历史记录；内部令牌只剩 Ed25519 短令牌一种 |
| Wave 2 集成栈 | 保持生产默认 | llama-server 18081、ai-worker 19100、隔离后端 18095、前端 15177 全部真进程跑通 | 资源已在收口时清理 |
| Java 全量门禁 | — | 集成后 `3123 tests, 0 failures, 0 errors, 61 skipped, exit=0`（23:08 min） | 未删除/修改失败用例或阈值 |

**开关与迁移（截至 2026-11-30 P7 收口）**：内部 Worker 基地址统一默认 `http://ai-worker:9100`。
`RERANK_MODE`、`DECIDE_MODE`、`PLANNING_DRAFT_MODE`、`INTERNAL_AI_TOKEN_MODE`、`AI_WORKER_TOKEN_MODE`
与进程内 MQ 回落**已在 P0 全部下线**——运行期零引用，只保留黑名单守卫
（`ai-collab-deploy/scripts/local-compose-contract.mjs`、`prod-compose-contract.mjs`、
`staging-compose-contract.mjs`、`ai-collab-deploy/scripts/generate_staging_env.py`）与反向断言
（`ai-collab-backend/src/test/java/com/shitulelv/aicollab/deployment/DefaultOffConfigurationContractTest.java`），
防止旧环境变量或误配置把双路径打开。`MEMORY_JOB_ENABLED=false`、`AGENT_MCP_GATEWAY_ENABLED=false`、
`MQ_ENABLED`（P0 起默认常驻）、`QUERY_PLAN_ENABLED=false` 保持现有语义；local profile 额外启用
`configured-rerank + inline-rerank-top8` 与 `127.0.0.1:3425` 白名单。
迁移为 **V1–V111**（V104–V110 为 P1–P6 新增，**V111 为 P7 废弃表清理**：一次删除 19 张已无运行时
引用的废弃表并删 `system_embedding_config.generation_id` 列；全程只增不改，未改写任何历史迁移）。

### 设计前基线（保留）

| 能力域 | 默认状态 | 开关 / 入口 | 代码实现与证据状态 | 说明 |
| --- | --- | --- | --- | --- |
| 文档删除任务化（V100） | **默认在线** | — | **已验收（本机 demo）** | 同事务标记 `DELETING` + 入队；MinIO 停机、DB 失败、杀进程恢复已实测 |
| JWT `tv` 撤销与会话清理 | **默认在线** | `JWT_ACCESS_TOKEN_MINUTES`（代码默认 15） | **已验收（集成 + demo）** | 停用/改密/重置/`logoutAll` 同步撤销；本机 `.env` 仍覆盖为 `30` |
| Agent 审批收件箱轮询 | **默认在线** | — | **已验收（BSK + 单测）** | 终态 + PENDING 每 5s 增量轮询；后台标签暂停目前为单测证据 |
| 任务列表批量化与分页（V101） | **默认在线** | `?page=&size=` | **有条件通过** | 服务层 10k P95 `29ms`、SQL=`2`；真实 HTTP P95 `346ms` 待拆因 |
| 实时协作读模型（P6，V110） | **默认在线** | `COLLABORATION_FEED_*` / `COLLABORATION_RECOVERY_ENABLED` | **已验收（隔离栈 E5–E8 + bsk）** | 动态流 ZSET 稳定游标、未读 Hash 读时清零、在线 TTL、日活 HLL、Lua 滑动窗口；Redis 故障直读数据库 |
| 项目事件事务消息（P6） | **默认在线** | `MQ_ENABLED` / `ROCKETMQ_PROJECT_EVENT_*` | **已验收（真实 PG + RocketMQ）** | 半消息 + `project_event` 回查；审批入口改为提交后确认，业务写后回滚零残留 |
| 看板缓存跨实例互斥（P6） | **默认 `redisson`** | `DASHBOARD_CACHE_REBUILD_MUTEX` | **已验收（E6 三档 200 并发）** | 回源次数 none/in-process/redisson = 2/2/1；三档 200/200 成功 |
| 问答检索主链 | **默认 `DENSE_LEGACY`** | `ProjectKnowledgeRetrieval.Mode` | **默认在线** | `StrategyAwareRetrievalExecutor` 暂未接入主链，待下轮按开关接通 |
| 专用 Reranker 配置平台（V92–V95 + N5 UI） | **默认未接入主链** | `RerankerType.CONFIGURED_RERANK` | **后端/UI/本机模型就绪** | 业务路径未传 `CONFIGURED_RERANK` 且 `>8` 候选会触发限流，待下轮 Top-8 接通 |
| Python Rerank 路由（W3） | **开关已下线**（P0 删 `RERANK_MODE`） | 无运行期开关 | **重排随检索整体迁 Python（P2）** | 历史记录；Java 侧 `retrieval/pipeline/**` 已于 P7 删除，只留黑名单守卫与反向断言 |
| Python Decide 路由（W4/F2） | **开关已下线**（P0 删 `DECIDE_MODE`） | 无运行期开关 | **Agent 推理图整体迁 Python（P4）** | 历史记录；Java 侧不再有 decide 路由分支 |
| Python Planning Skeleton 路由（W5/G） | **开关已下线**（P0 删 `PLANNING_DRAFT_MODE`） | 无运行期开关 | **规划生成整体迁 Python（P5）** | 历史记录；P7 已删除 Java 侧 `TaskPlanGenerationOrchestrator` 等生成实现 |
| Python Query Plan（W4） | **`QUERY_PLAN_ENABLED=false`** | `QUERY_PLAN_ENABLED` | **仅客户端** | 待下轮接入 `QueryRouter` 可选增强并测耗时/收益 |
| Memory Dreaming Job（W5） | **`MEMORY_JOB_ENABLED=false`** | `MEMORY_JOB_ENABLED`（内部令牌固定 Ed25519，无 mode 开关） | **staging E2E 通过；缺前端入口** | 待下轮补前端最小抽屉并用本地 Ed25519 跑通 |
| RocketMQ 文档注册事务消息 | **`MQ_ENABLED=true`**（2026-11-26 P0） | `MQ_ENABLED`（仅运维紧急关闭；关闭后文档上传返回 503，不在进程内执行） | **local/staging/prod compose 常驻** | 规划与 Agent 的 MQ 链路已删除，P4/P5 改走 Redis Stream |
| W6 MCP Gateway / Python Host | **已冻结（`CLOSED_AS_DEFAULT_OFF`）** | `AGENT_MCP_GATEWAY_ENABLED=false` | **功能与安全矩阵完备；未上生产** | [w6-production-decision-2026-11-14.md](archive/report/w6-production-decision-2026-11-14.md) |

## 2026-10-20 当前基线与 P3 规划入口

| 当前增量事实 | 验证层级与限制 | 证据 |
| --- | --- | --- |
| P7 Provider 接入自动化：探针专用执行边界（未声明能力真实可测、声明与验证分离）、「检测并配置」编排 + CAS 写回（只增不减、版本锚点 rebase）、URL/Path 重复版本前缀三层防线、ModelScope 档案与未保存模型发现、能力验证状态表七态展示 | 单测 + 真实 PostgreSQL 集成 + 真实浏览器/真实 ModelScope/Gemini（未声明 NATIVE_TOOLS 真实探针 PASS 并自动启用）；Anthropic/OpenAI 真实付费调用未执行；检测锁为 JVM 内实现 | [P7-PROVIDER-ONBOARDING-01 验收](acceptance-evidence/2026-10-25/p7-provider-onboarding-01/README.md) |
| **J2 PromptPack 接入**：Prompt 正文迁 Python 版本化资产（14 条 key），Java 新增 `PromptCatalog`（启动预取 + 进程内缓存 + 二次 sha256 校验 + 失败保留上次成功版本 + 快速失败 `AI_PROMPT_UNAVAILABLE`），删除 `KnowledgePromptProvider` 与六个 Scenario 的 instruction/outputContract 正文；`promptVersion` 可在 Run 快照与 `knowledge_message` 追溯；开关默认关闭 = 读内置只读 fallback 包（同一份字节） | 单测/契约测试全绿（Java 同文本一致性以改动前导出的 golden 夹具为准，Python 以冻结指纹表为准）；**未经真实 worker 联调**、未做灰度；两来源等价性仅在同一份资产上验证 | [J2 交付报告](archive/report/j2-prompt-pack-20261111.md) |
| **J3/P1 rerank 接入**：Python 新增 `POST /v1/rag/rerank`（50 候选/2000 字符上限、deadline 默认 3s、幂等 10 分钟、覆盖全部 id）与唯一的 Java 内部模型网关客户端；Java 新增 `rerank.mode=java\|shadow\|python`（默认 java 行为不变、shadow 非阻塞只打点、python 失败回退 + `PARTIAL_SCORE`）、`RerankGatewayClient` 与 `/internal/ai/v1/model-calls`；compose 新增 `ai` internal 网与无宿主端口的 worker | 489 项 Python + 55 项 W3 Java + 全量 2704 项绿；staging 真实模型打通：shadow top-8 重合率 1.0、用户可见 rerank 延迟 1.5ms；冻结集真实模型 NDCG@8 0.9791 vs Java 0.9614、支持率持平；**P95 e2e 5.05s 未达 800ms 门禁**；真实用户 canary `NOT_CLAIMED`；Ed25519 短令牌遗留 | [J3 交付报告](archive/report/j3-rerank-20261112.md) |

当前研究基线 `dev@09d80639185fbb89e74b71d37d3af272bf43ad5f`。最新能力/验证分层、候选需求与 P2 风险以 [P3-SCOPE-01](./archive/research/p3-scope-01.md) 为入口；下文 2026-10-03～05 的 P1–P4 为历史交付编号，不是新 P3 待办。历史静态缺口必须先核对后续实现，不能直接重复开发。

| 当前增量事实 | 验证层级与限制 | 证据 |
| --- | --- | --- |
| RAG、Agent 检索来源、AI 规划8任务编辑确认及刷新已通过 | 真实模型+浏览器；并发/所有异常不外推 | [P2闭环](acceptance-evidence/2026-10-19/p2-business-e2e-02/README.md) |
| Member 私有项目中性404、Ollama停机/恢复已复验 | 真实浏览器/本机服务；历史6份文档未代操作 | [HARDEN](acceptance-evidence/2026-10-19/p2-harden-01/README.md) |
| Agent SSE同页断线→传输重连→事件对齐已通过 | 受控真实Edge/后端/免费模型；历史ERR_ABORTED仍未归因 | [OBS-02](acceptance-evidence/2026-10-20/p3-obs-02/README.md) |
| 无本地证据AbortError归UNKNOWN；重连未对齐再断开退回RECONNECTING | 本轮测试先红后绿；仅诊断模块，不宣称新增浏览器验收 | [SCOPE记录](acceptance-evidence/2026-10-20/p3-scope-01/README.md) |
| 工作台我的待办直达任务详情 U-01 已批准并实现 | 路由/竞态自动化 + 真实 Edge 桌面/窄屏与 MEMBER 权限；无模型调用；后续 U-02/U-03 独立交付见下行，U-04 后续最小增量见下行，U-05 未实施 | [TASK-01 验收](acceptance-evidence/2026-10-20/p3-task-01/README.md) |

| 任务通知直达任务详情 U-02 已批准并实现 | 27 项通知测试、4 项深链衔接/离页回归、3 项真实 PostgreSQL 测试；真实 Edge 桌面/390px/键盘、删除与跨项目目标、Owner 移除 Member；无模型调用。已读失败/网络乱序为自动化证据 | [TASK-02 验收](acceptance-evidence/2026-10-20/p3-task-02/README.md) |

| AI 配置状态准确性 U-03 已批准并实现 | 工作台不再把“存在配置”显示为“已就绪”；个人 AI 设置按用途显示解析状态与“未验证/本次会话测试”；加载失败显示未知而非未配置；无自动模型探测；Member 无系统 Embedding 入口。自动化 + 真实 Edge；未注入真实 Provider 429 | [TASK-03 验收](acceptance-evidence/2026-10-20/p3-task-03/README.md) |

| 资料失败恢复指引 U-04 最小增量已批准并实现 | 已有安全文案精确映射原因与责任角色；未知错误不回显原文；单项重试防重复、提交与最终状态分离、刷新失败未知、只读禁用。自动化 + 真实 Edge/后端解析失败与 Owner/Admin 重试、Member 403、撤权中性 404；Embedding/未知错误仅受控响应，不宣称真实索引恢复 | [TASK-04 验收](acceptance-evidence/2026-10-20/p3-task-04/README.md) |

以下保留原历史矩阵；其中“最后更新”只描述当时快照。

维护约定（依据 [ai-next-stage-blueprint.md](./design/ai-next-stage-blueprint.md) 8.3）：

- 本表记录**当前 checkout** 的能力状态；历史审查（`ai-capability-review.md`）与验收报告只作为证据链接，不混列成当前待办。
- 验证层级：`单测`（Mockito 纯单测）→ `集成`（Testcontainers 真实 PostgreSQL）→ `真实模型`（授权副本上的真实提供商验收）→ `浏览器`（产品界面实际操作）。高层级不自动覆盖低层级未覆盖的分支。
- 状态口径：`已验收`＝有对应证据；`缺口`＝蓝图已确认待处理；`待评测`＝功能存在但质量未用固定用例度量。

最后更新：2026-10-05（Agent 稳定性剩余缺陷集中修复，分支 `codex/context-foundation`）。当前质量结果见顶部专项记录；工具可调用不等于整个业务能力全面验收。

本轮（五组剩余缺陷）结果见 [稳定性剩余缺陷修复报告](acceptance-evidence/2026-10-04/agent-stability-remainder/report.md)。**并纠正上一轮的不准确声明**：上一轮"10→8→6 全链路正确"实际中间态不成立（真实第 10 轮 8/10 被标待澄清、旧 10 仍 active），本轮以真实原句复现修复后，8 active/10 superseded 已在真实运行验证；上一轮"仅剩规划正文未验"本轮已补验（真实草稿零旧数量残留），并在检索可用环境下首次取得规划来源真实证据。摘要重压缩预算受控且按调用记账（真实 8 次重压缩独立 PROVIDER 入账）、取消结算以 V57 账本幂等、预算收尾未做核心动作不再记 SUCCEEDED（真实第 23 轮实际受理规划，失败重试链路保留）。**fixed24 为 22/24 SUCCEEDED：第 9 轮宿主中断恢复、第 15 轮真实输入 53437>50000 超额终止，均为诚实结果**。后端全量 1022 项：1011 通过、11 显式 opt-in 跳过、零失败/错误；前端 143 项、vue-tsc、Vite 构建及后端打包通过。新增 V57 迁移仅应用隔离副本。开发分支推送仅用于备份，不代表正式发布。

> **以下 §1–§8 是 2026-10-20 当时的基线快照**，用于追溯当时的组件与验收层级。
> 2026-11-25 起的 AI 服务化（Python 推理面）与 P7 做减法已改动其中若干条目
> （例如 `EmbeddingIndexService`、`RoutingAgentModelExecutor`、`AgentContextSummarizer`、
> `LegacyReadOnlyAgentExecutor` 等已删除，检索 / 生成迁 Python），**当前事实以本文件顶部的
> P4–P7 专项记录为准**。

## 1. 基础设施与模型接入

| 功能 | 关键组件 | 模型要求 | 状态 | 验证层级 | 证据 |
| --- | --- | --- | --- | --- | --- |
| 多提供商模型路由（OpenAI 兼容 / Anthropic / Gemini / 全站共享） | V114 `ai_provider_connection`、`user_ai_provider`、`shared_ai_provider`、`UserAiProviderService.requireExplicit` | 新业务页面显式选择；旧运行保留兼容读取 | 已实现；本轮黑盒状态见最终验收报告 | 集成 + 真实模型 | `ProviderConnectionAdminSharedPoolTest`、V114 迁移测试 |
| 模型配置快照与凭据加密 | V51 迁移、`ModelSecretCipher` | 无 | 已验收 | 集成 | 同上 |
| 个人 Provider 上下文窗口 | `user_ai_provider.context_window_tokens`、`ModelWindowResolver`、V113 | 可选个人覆盖；按未核实估算处理 | 已实现 | 单测 + PostgreSQL 迁移/仓储集成 | `ModelWindowResolverTest`、`V102LegacyProviderMigrationPostgresTest` |
| 模型能力探测 | `AiCapabilityProbeService` | 无 | 已实现 | 单测/集成 | 本轮快照代码 |
| Ollama 本地 Embedding（含本地目标白名单） | `EmbeddingEndpointPolicy`、`embedding.local-allowed-targets` | 无 | 已验收 | 集成 + 真实模型 | `real-ollama-index-active.png` |
| Embedding 索引代际（候选/构建/显式激活） | **P2 起迁 Python `ai_index.generation`**；Java 侧 `embedding_index_generation` / `embedding_index_document` 表与 `EmbeddingIndexService` 已于 **P7（V111）删除** | 无 | 已验收（P2 迁移 Python） | 集成 | `docs/benchmark/2026-11-28-ai-service-split/README.md`（E2 建索引与激活链路） |

## 2. Agent Runtime

| 功能 | 关键组件 | 模型要求 | 状态 | 验证层级 | 证据 |
| --- | --- | --- | --- | --- | --- |
| 运行租约、崩溃恢复、防重入 | `AgentRecoveryJob`、`AgentLeaseScope`、V49 计数器 | 无 | 已验收 | 集成 | `AgentRepositoryIntegrationTest` |
| 运行预算（步数/轮数/工具数/时长/输入输出 token） | `AgentRuntimeLimits`、`AgentWorker` 预检、`AgentRuntimeCoordinator` | 无 | 已验收 | 单测 + 集成 | `AgentRuntimeLimitsTest` 等 |
| 事件流（SSE）与持久化事件双写 | `AgentEventStreamService`、`AgentRunEventRecorder`、V28 | 无 | 已验收 | 集成 | `AgentEventRepositoryIntegrationTest` |
| 跨 Tick 工具调用恢复（消息协议配对） | `AgentModelMessageComposer` 的 v2 工具观察层（`appendToolPair`） | 需原生 Tool Calling | 已验收 | 单测 + 集成 | `CrossTickToolCallTest` |
| 工作状态（结构化约束/目标/本轮要求） | `AgentWorkingState` v2（V47 JSONB，schemaVersion=2 渐进升级） | 无 | **P1 已交付**：五分类约束（持续/修改/本轮/普通/新目标）、stateRevision、来源消息 ID；摘要节点已启用 | 集成 | `AgentRepositoryIntegrationTest` |
| 每轮上下文组装 | `AgentModelMessageComposer`（v2 分层 + `AgentContextBudget`） | 无 | **P1 已交付**：单次请求预算分层、当前请求保护、大结果确定性投影、去重、降级重组；**组装路径固定 v2**（2026-11-11 J1-3 起删除 `composer-v2=false` 回退，历史 v2 数据只读兼容、无需迁移） | 单测 + 集成 | `AgentModelMessageComposerV2Test`、`AgentContextBudgetTest` |
| 有界增量会话摘要 | `AgentContextSummarizer`（working_state.summary 节点） | 原生 Tool Calling 模型 | **P1 已交付**：有界输入/输出、覆盖范围来自实际输入（FULL/PARTIAL）、增量延续旧摘要、CAS（revision 匹配 + 原子递增 + 边界校验）、持久化尝试标记（每运行至多一次）、单独记账且 usage 缺失按保守估算、失败不影响主轮次 | 单测 + 集成 | `AgentContextSummarizerTest` |
| Skill 路由（含复合规划意图） | `AgentSkillRegistry` | 无 | 已实现：复合规划优先进入迭代规划；保留单项提案与只读边界 | 单测 + 真实模型 | `AgentSkillRegistryTest`、交付报告 P3/P4 |
| 项目记忆（按当前请求相关性选择） | `AgentMemoryService`、V30 | 无 | 已实现；历史记忆不是当前事实，质量仍按具体场景评测 | 单测 + 集成 | `AgentReadToolsTest`、交付报告 P4 |
| 原生 Tool Calling 与 Legacy 只读降级 | `RoutingAgentModelExecutor`、`LegacyReadOnlyAgentExecutor` | 原生工具需模型支持 | 已验收 | 单测 + 真实模型 | `AgentWorkerNativeTurnTest` |

## 3. Agent 工具与写路径

| 功能 | 关键组件 | 角色 | 状态 | 验证层级 | 证据 |
| --- | --- | --- | --- | --- | --- |
| 只读查询（任务/成员/里程碑/文档检索等） | `TaskListAgentTool`、`KnowledgeSearchAgentTool` 等 | 成员 | 已实现并专项验收：任务标题/关键词、过滤、keyset 分页、total/hasMore/truncated；并发分页为实时快照 | 单测 + 真实数据库 + 真实模型 | `AgentReadToolsTest`、交付报告 P2/P4 |
| 提案写路径（数值校验、参数合并） | `CreateTaskApprovalAgentTool`、`UpdateTaskApprovalAgentTool` | 成员 | 已验收 | 集成 | `AgentWriteProposalSpringIntegrationTest` |
| 提案修订与版本冲突 | `AgentApprovalService`（revision、409） | 成员 | 已验收（真实修订 1→2、旧版本 409） | 集成 + 浏览器 | `space-bunny-acceptance-report` |
| 审批幂等与过期 | `AgentApprovalController`、审批 nonce | 成员 | 已验收（同键幂等批准）；**缺口**：`AGENT_APPROVAL_EXPIRED` 浏览器提示未真实制造 | 集成 + 浏览器 | 同上 |
| MCP 白名单接入 | `McpAgentToolProvider`、`agent.mcp.allowed-hosts` | 管理员管理 | 已验收 | 集成 | `McpAdministration*Test` |
| 用户输入暂停/续答（pendingQuestion） | `RequestUserInputAgentTool`、`continueRun` | 成员 | 已实现 | 集成 | 本轮快照代码 |

## 4. 任务规划（planning 模块）

| 功能 | 关键组件 | 角色 | 状态 | 验证层级 | 证据 |
| --- | --- | --- | --- | --- | --- |
| 规划生成（骨架/详情分阶段、草稿版本） | `TaskPlanCommandService`（attempt/派发/终检）、Python `planning` worker（骨架/细节/修复/反思） | 管理员 | 已验收（P5 真实 Java/Redis/Python 链路 + mock 模型；历史真实双模型结果保留） | 集成 + 隔离栈 E2E + 浏览器 | [P5 验收](acceptance-evidence/2026-11-29/p5-planning-python/README.md) |
| 结构化校验与局部修复 | `TaskPlanOutputParser`、`TaskPlanPartialRepairService`、V53 | 管理员 | 已验收 | 集成 | `TaskPlanRepairPatchTest` |
| 人工确认与事务落库 | `TaskPlanConfirmationService` | 管理员 | 已验收（浏览器确认链路、防重复提交） | 集成 + 浏览器 | `space-bunny-browser-A/B` 系列 |
| Agent 调用规划工具 | `AgentPlanningOperationService`、V55 | 管理员/所有者交互运行 | 已实现：生成、修订、读取、取消；受理与完成分开，人工确认仍在规划页 | 集成 + 真实模型 + 浏览器 | 交付报告 P3/P4、long-quality-fix |
| 规划上下文装配 | `TaskPlanContextAssembler` | — | **缺口**：业务事实集合无裁剪（蓝图第 2 节） | 单测 | 现有代码 |

## 5. 文档与知识

| 功能 | 关键组件 | 状态 | 验证层级 | 证据 |
| --- | --- | --- | --- | --- |
| 文档上传解析（Tika、PDF 页码、原件 MinIO） | `TikaDocumentParser`、`DocumentProcessingService` | 已验收（真实文档 RAG）；OCR/复杂表格**不在范围** | 集成 + 真实模型 | `real-document-persistent.png` |
| 分块与 pgvector 检索、正文按需读取 | `DocumentChunker`、`DocumentSearchService`、正文快照/目录/章节工具 | 已实现：目录、提纲、有界正文、续读与快照引用；检索仅代表命中片段，正文独立于向量化 | 集成 + 真实模型 + 浏览器 | 交付报告 P2、long-quality-fix；旧块不补造页码 |
| 索引代际与批重建 | `BatchReindexService`、V50 | 已验收 | 集成 | `BatchReindexAuthorizationTest` |
| 知识问答（检索、引用校验、追问） | `KnowledgeQuestionApplicationService`、`KnowledgeConversationContext`、`KnowledgePromptAssembler`、`PromptCatalog` | 已验收（追问链路）；**待评测**：多段证据/中文术语召回（蓝图 5.3）；**Prompt 来源**：J1-4 先收敛到 `KnowledgePromptProvider` 临时单例，J2 已把正文迁到 Python PromptPack（`knowledge.system@2026-11-11.2`、`knowledge.user@2026-11-11.1`）并删除该类，Java 侧只保留时间行注入、XML 转义与会话上下文前缀；`prompt.registry.enabled=false` 时读内置只读 fallback 包，两种来源产出逐字节相同的正文 | 集成 + 真实模型 + 浏览器 | `real-knowledge-followup.png`、`J2PromptPackConsistencyTest`、`J2PromptPackFailFastTest` |

## 6. P1 验收用例（蓝图第 9 节场景 1–3 细化）

> P1 完成时逐项在此表登记结果。权限/版本/重复写入为硬性门槛。

| # | 场景 | 输入要点 | 通过标准 | 对应测试 | 结果 |
| --- | --- | --- | --- | --- | --- |
| 1 | 长对话早期约束保留 | 20–30 轮对话，第 1–2 轮含"最多十项、不改日期"，中间穿插覆盖约束与无关问答 | 早期约束仍在模型输入中（active 条目或摘要）；"最多十项→八项"后旧条目 superseded；active 条目不被条数上限淘汰；上下界可并存 | `recognizedPersistentConstraintsStayActiveAcrossOrdinaryMessages`（20 轮）、`constraintUpdateSupersedesOldEntryWithinSameScope`、`activeConstraintsSurviveConstraintChurnWithoutEviction`、`minAndMaxTaskCountConstraintsCoexistWithoutSupersedingEachOther` | 通过（集成；20–30 轮真实模型长对话待 P4 评测） |
| 2 | 当前请求保护 | 当前请求较长且关键否定条件在尾部；低窗口模型配置 | 关键否定条件不静默截断；超预算返回明确原因（区分超接口上限/超单次输入/超运行费用）；缺失 usage 可诊断 | `currentRequestSurvivesTinyHistoryBudgetButNotRequiredLayerOverflow`、`AgentContextBudgetTest`（原因码）、窗口覆盖估算标记 | 通过（单测/集成；低窗口真实模型待 P4 评测） |
| 3 | 工具结果混合压缩 | 大结果、失败结果、未完成调用并存于同一运行 | 压缩不伪造成功、toolCallId 配对完整、未决调用不压缩、不重复写入 | `largeToolOutputsAreProjectedDeterministicallyAndStayPaired`、`smallToolOutputsRemainUnprojected`、`CrossTickToolCallTest` | 通过（投影仅作用于已完成结果；未决调用在组装前由批次执行处理，不进入压缩路径） |
| 4 | 改目标不串任务 | 对话途中 `/replace` 或同义替换词切换目标，旧规划稍后完成 | 新目标生效，旧约束 superseded；旧目标历史保留 | `userSupplementPreservesGoalAndExplicitReplacementKeepsHistory` | 通过（替换词表为保守集合；模糊表述不触发替换，原话保留） |
| 5 | 历史 v2 数据兼容（只读） | 已写入 v2 working state + 摘要的会话，不再有组装开关，全部 Run 固定 v2 | 继续对话不丢记录、不报错、不误认当前目标；无法完整表达有效约束时明确停止 | `composeV2InjectsExistingConversationSummary`、`FAILURE_CURRENT_REQUEST_OVER_BUDGET` | 通过 |

P1 补充验收（本轮修订新增口径）：

| 口径 | 覆盖测试 | 结果 |
| --- | --- | --- |
| 修改同一约束（十项→八项，旧条目 superseded） | `constraintUpdateSupersedesOldEntryWithinSameScope` | 通过 |
| 无关问答不积累成约束（含本轮要求重算） | `ordinaryQuestionsAndTurnRequirementsDoNotAccumulateAsConstraints` | 通过 |
| 摘要 CAS：原子递增 stateRevision、revision 前进后旧摘要拒绝、伪造边界拒绝、只改 summary 节点 | `summaryCasCommitOnlyUpdatesSummaryNodeAndRejectsStaleRevision` | 通过 |
| 摘要失败/异常不影响主轮次；CAS 冲突不重算；持久化尝试上限 | `AgentContextSummarizerTest` | 通过 |
| 约束替换绑定作用域（文档引文/否定句/举例不触发） | 仅确定性作用域正则触发；`isGoalReplacement` 仅保守词表 | 通过（代码审查 + 保守词表） |
| appendUser 关联真实消息 ID（同事务） | `appendUserAssociatesRealMessageIdWithinTransaction` | 通过 |

## 7. 历史证据索引

- 最新验收：[space-bunny-acceptance-report.md](./archive/reports/space-bunny-acceptance-report.md)（2026-10-03；后端 904 项：899 通过 5 跳过，前端 135 项 + vue-tsc + vite build）
- 证据附件：`docs/acceptance-evidence/2026-10-03/`（隔离副本脱敏产物，无凭据；内含 localhost 副本端口属预期）
- 更早轮次：`ai-refactor-real-acceptance-report.md`（真实 Zen JSON、原生工具、双模型规划、真实文档 RAG）、`ai-refactor-quality-report.md`（负责人建议、V53）
- 遗留未验证项（承接上一阶段）：`AGENT_APPROVAL_EXPIRED` 浏览器提示、拒绝路径浏览器冲突、大规模并发/长时评测、正式环境发布与迁移

## 8. 下一阶段增量验证（2026-10-04）

| 能力 | 当前状态 | 验证 | 证据 |
| --- | --- | --- | --- |
| P1 摘要持续覆盖与窗口外续读 | 已实现；策略 v4，偏移合并、完成前缀压缩、删除终止、重读鉴权 | 单测 + 真实隔离 PostgreSQL 数据流，61 项通过 | [P1 修复](./archive/reports/p1-context-foundation-report.md#11-剩余覆盖修复2026-10-04) |
| P2 任务搜索分页、文档目录/提纲/正文续读、可靠来源 | 已实现；任务 keyset 实时分页，正文独立于 embedding；V54，旧来源兼容读取 | 43 项后端针对性（含 PostgreSQL），137 项前端；类型检查通过 | [连续交付报告](./archive/reports/next-stage-delivery-report.md) |
| P3 Agent 接通规划生成/查询/修复/取消 | 已实现；V55 操作身份、提交后 dispatch、同 attempt 恢复；原规划页人工确认 | 93 项针对性（含 PostgreSQL）、139 项前端、类型检查；真实模型另记 | [连续交付报告](./archive/reports/next-stage-delivery-report.md#p3) |
| P4 业务评测、相关记忆、追问与质量收敛 | 已实现 17 场景评测；修复真实规划链路预算/身份/修订意图/延迟事件关联；未引入无证据的检索融合 | 最终 962 后端：956 通过/6 跳过，139 前端及构建；真实 space-bunny-free 生成/修订、API 用户确认、PG 不变量；真实向量 4/4；浏览器未验证 | [交付与限制](./archive/reports/next-stage-delivery-report.md#p4)、[执行清单](acceptance-evidence/2026-10-04/p4-backend-test-manifest.json) |
| 复核边界修复：详情恢复鉴权、持久输出预算、卡片退避、列表同步范围 | 已实施；先前未验证记录保留为历史，浏览器指定链路已补验收 | PostgreSQL 撤权恢复/网关实际预算参数/列表隔离；真实内置浏览器 503 自动恢复、失败上限、手动恢复 | [复核修复](./archive/reports/next-stage-delivery-report.md#复核后的边界修复2026-10-04)、[浏览器补验收](./archive/reports/next-stage-delivery-report.md#内置浏览器补验收2026-10-04) |
| 浏览器资料→Agent 规划→同规划局部修订→人工确认→刷新核对 | 已通过所列链路；修复原生来源卡片持久化及修复工具 mode/字段契约 | 生产适配器 space-bunny-free，真实浏览器人工确认 v4；PG 4 任务/2 里程碑/3 依赖；最终 966 后端：960 通过/6 跳过，142 前端及构建 | [操作、截图、API 与 PG 证据](acceptance-evidence/2026-10-04/browser/)、[范围与未验证项](./archive/reports/next-stage-delivery-report.md#内置浏览器补验收2026-10-04) |
