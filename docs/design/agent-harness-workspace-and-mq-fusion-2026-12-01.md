# AI Collab 下一代架构设计：Agent Harness × 现代工作台 × Redis/MQ 融合与开关治理

> **状态**：已定稿待实施（2026-12-01）<br>
> **基线**：`dev @ df3a9672`（最新数据库迁移：`V111__p7_drop_deprecated_tables.sql`）<br>
> **实施模式**：纯本地开发与本地全链路验收（不涉及云端/InstaBox/Cloudflare 部署）；本地大改直接重建干净本地 PostgreSQL 开发库（保留 Docker 环境本身）。

---

## §1 背景、基线与核心产品决策

前序 P0–P7 已完成 AI 推理能力从 Java 向 Python Worker 的拆分，并落地了 P6 的 Redis 协作读模型与 RocketMQ `project-events` 事务消息，但线上真实模型复测与全链路排查暴露出三类结构性割裂：

1. **Agent Harness 在迁移中失焦**：Java 原本的 `AgentContextBudget`（`H/T/L` 软压缩预算）与 `AgentMemoryService`（Claude 风格来源核验、状态机、`SUPERSEDE` 替代链）未接入 Python 主循环；Python 退化为 5 轮 / 3500 字符硬截断，且因场景大小写错配退回旧单轮 `decide.system` 提示词，把原生 Tool Calling 退化成正文 `CALL_TOOL` JSON。
2. **前后端交互与控制脱节**：强制六选一场景导致心智沉重且工具权限分裂；Agent 会话误按项目共享而非成员私有；右栏运行详情大量 UUID/静态模板文字堆砌，待审批卡片被藏在右栏；RAG 主页顶部存在过时的 20 文档手动多选下拉框。
3. **AI 服务与 Redis/RocketMQ 各自为战**：P6 事务消息尚未覆盖 AI 关键节点（审批提案、规划确认、文档就绪/更新/删除、Agent 收口），也未反向驱动项目记忆的自动保鲜与抽取；Redis 尚未缓存 L1 记忆目录。

### 已拍板核心决策（不可偏离）

| 决策项 | 最终裁决 | 原因与约束 |
| --- | --- | --- |
| **会话级附件** | **暂不做** | 避免另建孤立的私密附件上传/解析/清理子系统并破坏 Token 成本治理；短文本直接贴入输入框，长文件统一进项目文档库。 |
| **Agent 场景与权限** | **取消强制六选一，改为通用对话 + 按需 Skill** | 写操作权限统一由 Java 项目 RBAC + 人工审批决定，不再由场景开关拦截。 |
| **RAG 手动选文档** | **彻底删除主页面 20 文档多选框** | 默认永远全项目智能检索；仅保留从「文档详情页 → 问此文档」跳转进入时的可关闭单文档聚焦胶囊。 |
| **记忆自动抽取** | **默认开启，不加新开关** | RocketMQ `ai-memory-extraction` 消费组与 `AiJobAdminService` 抽取任务默认常开（15 分钟项目冷却防抖），禁止再增默认关闭开关。 |
| **配置开关治理** | **清理僵尸与过度防御过渡开关** | 详见 §8，消除历史迁移遗留的无效/阻塞开关。 |
| **验收环境** | **全本地闭环验收** | 本地重建开发库迁至 V112，接真实模型 + 真实 Redis/RocketMQ/PostgreSQL + `bsk`（Edge）完成端到端实测。 |

---

## §2 企业级 Java vs Python 黄金分工与通信契约

### 2.1 顶层架构边界

```text
┌──────────────────────────────────────────────────────────────────────────┐
│                        Vue 3 现代 AI 协作工作台                            │
│   Agent（通用入口 + /Skill + 行内审批 + 3-Tab 检查器） · RAG（免选文档）     │
└───────────────────────────────────┬──────────────────────────────────────┘
                                    │ REST + SSE (Last-Event-ID 断线续传)
                                    ▼
┌──────────────────────────────────────────────────────────────────────────┐
│                 Java 控制面 & 业务真相源 (Spring Boot 4)                   │
│  • 认证 / 项目 RBAC / 成员私有会话隔离 / 模型密钥托管与短时租约             │
│  • 工具权限同源裁决（内置 + 只读 MCP）/ 写操作人工审批与事务落库            │
│  • 记忆治理（来源核验 / VERIFIED·STALE·SUPERSEDE / 审核）                  │
│  • Token 账本与会话预算 / RocketMQ 事务事件发起方                          │
└───────────────┬─────────────────────────────────────────┬────────────────┘
                │ ① 实时控制与流式通道                      │ ② 事务级领域事件总线
                ▼                                         ▼
┌───────────────────────────────┐         ┌────────────────────────────────┐
│   Redis（实时热层 & 控制面）     │         │ RocketMQ（强一致事件 & AI旁路） │
│ • Stream: AGENT_RUN/PLAN/INDEX│         │ • project-events 事务消息       │
│ • Pub/Sub: 跨实例 SSE + 取消信号│         │   ├─ 协作组: 动态/未读/通知      │
│ • Cache: L1 记忆目录 / 看板     │         │   └─ AI旁路组: 记忆保鲜 + 自动抽取│
│ • Lua: 用户×用途 滑动窗口限流   │         │ • document-registered 文档流水线 │
└───────────────┬───────────────┘         └────────────────────────────────┘
                │ 消费长任务 / 推送流式帧 / 回调控制面
                ▼
┌──────────────────────────────────────────────────────────────────────────┐
│               Python AI Harness 引擎 (FastAPI + LangGraph)               │
│  • 5 层缓存友好上下文装配 · 通用 Agent Loop · 按需 Skill 注入              │
│  • Claude 风格 L1/L2 记忆使用 · Observation Masking · H/T/L 动态压缩      │
│  • 多模型适配（含 cached_tokens）/ RAG 混合检索与 Rerank / 规划生成        │
│  • PostgreSQL ai_index（向量）& ai_runtime（LangGraph Checkpoint）        │
└──────────────────────────────────────────────────────────────────────────┘
```

**分工铁律**：
- **Java 决定“能不能做、做了算不算数”**：负责认证鉴权、成员私有会话隔离、模型密钥托管与短时 Ed25519 租借、工具授权下发与执行前同源复核、写操作审批提案与业务事务落库、Token 账本、RocketMQ 事务事件发布。Java 不再保留业务 Prompt 拼接与推理编排。
- **Python 决定“怎么想、怎么检索、怎么调模型”**：负责 5 层 Prompt 装配、Skill 按需加载、Observation Masking、`H/T/L` 动态软压缩（Compaction）、LangGraph 推理与 Checkpoint 续跑、多模型流式与 `cached_tokens` 提取、RAG 检索重排与规划生成。Python 绝不直连业务表写入业务数据。

### 2.2 跨服务契约升级清单

#### (1) 下发上下文 `GET /internal/ai/agent/runs/{runId}/context`
Java `AgentRunContextService`（[AgentRunContextService.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/internal/AgentRunContextService.java)）与 Python `AgentRunContext`（[agent_run.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/contract/agent_run.py)）统一扩展以下字段（Java → Python 方向 `extra="ignore"`）：

| 字段 | 类型 / 结构 | 职责与口径 |
| --- | --- | --- |
| `budget` | `{ modelWindowTokens, hardInputTokens, softTriggerTokens, compactionTargetTokens, conservativeMode, sessionBudgetLevel, sessionTokensUsed, sessionTokenCap }` | 由 Java `AgentContextBudget` 基于当前锁定模型窗口计算 `H/T/L` 并下发；`sessionBudgetLevel` 对齐 `OK \| FINALIZE \| EXHAUSTED`（兼容旧字段 `sessionBudget.level`）。 |
| `memoryIndex` | `[{ id, type, verificationState, title, summary, updatedAt }]` | L1 项目记忆精简目录（`recallSafe()` 过滤，≤ 800 token，优先走 Redis `ai:memory:l1:{projectId}`）。 |
| `compactionSummary` | `string \| null` | 来自 `agent_session.compaction_summary`，用于在新建 run 时继承上一轮压缩后的对话摘要。 |
| `focusedDocuments` | `[{ id, filename, contentType, chunkCount }]` | 前端单文档聚焦或页面上下文传入的文档指针元信息（不传全文）；同时 Java 按此列表裁剪 `visibleDocumentIds`。 |
| `activeSkill` | `{ code, displayName } \| null` | 可选：用户显式触发 `/指令` 时透传，否则为 `null`（走通用模式 + 模型按需加载）。 |
| `tools` | `ToolDefinition[]` | 必须由 `AgentToolRegistry` 单一权威方法生成，包含有权限的内置工具与已启用只读 MCP 工具。 |

#### (2) 完成回调 `POST /internal/ai/agent/runs/{runId}/complete`
彻底消除 `AgentRunInternalController.CompleteRequest`（平铺字段）与 Python `tasks/agent_run.py`（嵌套 `tokens` / `model`）的不一致（见 [AgentRunInternalController.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/api/controller/AgentRunInternalController.java#L338) 与 [agent_run.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/tasks/agent_run.py#L312)）。**统一约定为标准结构化形状**（同步修改两端契约模型与测试）：
- `epoch`, `workerId`, `outcome`, `finalMessage`, `citations`, `stepsUsed`
- `inputTokens`, `outputTokens`, `cachedTokens`（多轮累加总和，非最后一轮覆盖）
- `modelProvider`, `modelName`
- `contextTokensUsed`（最后一轮活跃上下文估算 token）, `contextWindowTokens`（`H`）, `compactionCount`, `compactionSummary`（如本轮触发过压缩则回传最新摘要，Java 同步更新 `agent_session`）

#### (3) 新增运行事件类型
- 在 Java [AgentEventType.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/domain/model/AgentEventType.java) 与 Python `ALLOWED_EVENT_TYPES`（[agent_run.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/contract/agent_run.py#L30)）中同步新增 `CONTEXT_COMPACTED`，payload 包含 `{ beforeTokens, afterTokens, targetTokens, summaryChars }`。

---

## §3 四项 P4 迁移回归根治清单

| # | 回归缺陷 | 根因定位 | 根治方案 |
| --- | --- | --- | --- |
| **1** | **场景码大小写错配导致 `CALL_TOOL` 输出成正文** | Java 下发大写 `ITERATION_PLANNING`，Python [prompts.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/agent/prompts.py#L82) 查找小写 `scenario.iteration_planning.*` 失败，落入 `decide.system` 单轮 JSON 文本工具模板。 | ① **直接删除 `decide.system` 伪文本工具回退路径**；② 所有运行默认走通用原生 Tool Calling Harness 系统提示词；③ 即使模型偶发在正文输出 `CALL_TOOL` JSON，Worker 一律视为普通文本绝不触发工具调用。 |
| **2** | **「模型未读取」且会话累计 Token 漏记** | Python 发送嵌套 `tokens`/`model`，Java 读平铺字段全部落空；且 `AgentRunFinishService.finishSuccess` 只更新 `agent_run`，未累加回 `agent_session.aggregate_tokens_used`。 | ① 统一 `complete` 线协议，补齐 `modelProvider`/`modelName`/`inputTokens`/`outputTokens`/`cachedTokens` 多轮累加；② `AgentRunFinishService` 同步更新 `agent_run` 与 `agent_session` 的累计 Token 及最近一次上下文水位字段。 |
| **3** | **「仅限当前文档」未透传到 Worker** | 前端开关与 `SubmitAgentMessageRequest` 未穿透到 Java `AgentRunContextService` 的检索文档范围计算。 | `SubmitAgentMessageRequest` 新增可选 `focusedDocumentIds`（校验属于当前项目且已就绪）；开启聚焦或传入指定文档时，`visibleDocumentIds` 严格收敛到该集合，并在 Layer 4 向模型提供文档指针元数据。 |
| **4** | **工具下发与执行门禁分裂 & MCP 未接入** | `AgentRunContextService` 调用旧 `definitionsFor(AgentToolContext)` 未过滤写工具开关与 MCP，且 `run.role` 为 `SUPERVISOR` 时误过滤 `start_task_plan`；`AgentToolInvocationService` 执行时又用另一套规则校验。 | 在 [AgentToolRegistry.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/infrastructure/tool/AgentToolRegistry.java) 抽出单一权威方法 `resolveEffectiveTools(...)`（使用用户**真实项目 RBAC 角色**并纳入已启用的只读 `McpAgentToolProvider`）；**`AgentRunContextService` 下发与 `AgentToolInvocationService` 执行校验必须调用同一方法**，彻底杜绝“模型看得到却无权调用”。 |

---

## §4 Harness 工程内核设计（上下文 × 记忆 × Token × Skill）

### 4.1 5 层 Prompt Caching 友好上下文结构

Python `AgentPromptComposer` 按“前缀最稳定、尾部最动态”的顺序装配发往模型的消息序列，最大化命中 OpenAI / DeepSeek / Claude / Gemini 的 Prompt Cache：

```text
[Layer 0 · 静态系统内核（全项目/全轮稳定，命中前缀缓存）]
  ├─ 通用 Agent Harness 行为准则（原生 Tool Calling 纪律、基于工具证据作答、写操作自动走审批、禁止伪 JSON 工具文本）
  └─ 本轮可用工具 Schema（按 tool.name 字典序稳定排列）

[Layer 1 · 项目 L1 记忆目录（高度稳定，Redis 缓存 + 失效即删）]
  └─ 仅注入 recallSafe() 的精简目录（≤ 800 token）：[id | type | VERIFIED/UNVERIFIED | title | 80字摘要]

[Layer 2 · 按需激活的 Skill SOP（仅在触发时追加）]
  └─ 用户显式选择 /指令 或模型在推理中调用只读元工具 load_skill(skill_code) 后注入对应 SOP 与输出结构

[Layer 3 · 对话轨迹与压缩摘要（受 H/T/L 治理）]
  ├─ 会话历史摘要（agent_session.compaction_summary 或本轮新压缩摘要）
  └─ 近期活跃消息 + 经 Observation Masking 处理的工具消息

[Layer 4 · 动态尾层（每轮变化，置尾不破坏前面层的缓存前缀）]
  └─ 当前时间 TimeContext + 本轮聚焦文档指针摘要 + 本轮用户请求
```

### 4.2 Claude 风格分层记忆系统（L1 目录 + L2 深读 + 审核 + 保鲜）

保留并盘活 Java 侧 [AgentMemoryService.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/AgentMemoryService.java) 已有资产（`VERIFIED / UNVERIFIED / STALE / CONFLICTED / SOURCE_REVOKED`、`SUPERSEDE` 不可逆替代链、来源核验与修订历史）：

1. **L1 常驻精简目录（≤ 800 token）**：
   - Java 通过 `recallSafe()` 过滤（只包含 `VERIFIED` 与标注 `[未复核]` 的 `UNVERIFIED`，排除 `STALE/CONFLICTED/SOURCE_REVOKED` 及已被替代记录），按 `PREFERENCE` 优先 + `updated_at DESC` 截断在 800 token 内；
   - 优先读取 Redis 缓存 `ai:memory:l1:{projectId}`，作为 Layer 1 下发给 Python。
2. **L2 按需深读**：
   - 新增精细只读工具 `get_project_memory(memoryId)`（返回完整 `content`、来源类型与 `sourceId`），配合已有 `list_project_memories`；模型从 L1 目录判断某条记忆相关时再按需深读，不把整库记忆塞进系统提示词。
3. **写记忆与自动候选闭环**：
   - 对话中模型可调用 `create_project_memory` 提交审批提案，批准后入库并失效 Redis L1 缓存；
   - 后台通过 RocketMQ 消费组（§6.2）自动派发 `MEMORY_EXTRACTION` 产出候选，管理员审核转正；来源文档/任务变更则由 RocketMQ 消费组自动标 `STALE/SOURCE_REVOKED` 并失效缓存。

### 4.3 三道 Token 成本治理引擎（复活 `H / T / L`）

彻底移除 Python [state.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/agent/state.py#L24-L26) 中的 `HISTORY_MAX_TURNS = 5` 与 `HISTORY_CHAR_BUDGET = 3500` 硬编码截断，全面对接 Java [AgentContextBudget.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/runtime/AgentContextBudget.java)：

1. **第一道 · 单步微治理（Python `tools` 节点）**：
   - **Tool Output Truncation**：单次工具响应正文超出 `2,000 token` 时进行头尾保留截断，并附带过滤提示引导模型精确查询；
   - **Observation Masking**：循环进入第 `N` 轮时，自动把 `N - 2` 步之前的旧 `ToolMessage` 原始内容替换为 1 行紧凑占位摘要（`[已折叠早期工具结果: {toolName}, 共 {chars} 字符]`），消除多轮循环的 $O(N^2)$ Token 膨胀。
2. **第二道 · `H / T / L` 动态软压缩（LangGraph 新增 `compact` 节点）**：
   - 在进入 `agent` 节点调模型前估算当前活跃消息总 Token `activeTokens`；
   - 当 `activeTokens >= T`（`0.85 * H`）时，路由至 `compact` 节点调用当前租借模型生成结构化摘要（保留：核心目标、已核实事实与引用 ID、已批准/待审批提案、剩余待办），把早期轮次归并进 `compaction_summary` 直至回到目标线 `L`（`0.50 * T`）以下；
   - 发出 `CONTEXT_COMPACTED` 事件并在 `complete` 时回传最新 `compactionSummary` 持久化到 `agent_session`。
3. **第三道 · 精确账本与分级熔断（`OK → FINALIZE → EXHAUSTED`）**：
   - Python [model.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/agent/model.py) 统一提取 OpenAI / DeepSeek / Claude / Gemini 的 `input_tokens`、`output_tokens` 与 `cached_tokens`（兼容 `usage_metadata.input_token_details.cache_read` 等字段）；
   - Java 在单轮与会话维度精确累计；当会话预算进入 `FINALIZE` 时仅保留必要收敛能力并引导收尾，进入 `EXHAUSTED` 时阻止继续调用工具。

### 4.4 通用 Agent Loop + 按需 Skill + 成员私有会话 + 首发建会话

1. **Skill 体系取代 6 场景**：
   - 保留 `GET /api/v1/projects/{projectId}/agent/skills` 返回轻量 Skill 目录（`/周报` `weekly_report`、`/纪要转任务` `meeting_to_tasks`、`/迭代规划` `iteration_planning`、`/健康检查` `health_check`、`/交付检查` `delivery_readiness`、`/项目研究` `project_research`）；
   - Python 提供只读内置元工具 `load_skill(skill_code)`，从 PromptPack 按需读取对应 SOP（支持直接输入 `/` 指令触发或模型自主按需加载）。
2. **成员私有会话隔离（严格校验 `creator_id`）**：
   - 修正当前仅校验项目成员导致全员互看 Agent 会话的问题：在 `AgentRunService` 的**全部**读/写/SSE/关联查询入口（`listSessions`, `listSessionSummaries`, `getSession`, `listMessages`, `latestRun`, `getRun`, `runEvents`, `runApprovals`, `cancel`, `pause`, `resume`, `submit`）以及 `AgentEventController` SSE 订阅入口中，强制校验 `session.creatorId().equals(userId)`；
   - `AgentRepository.listSessions` / `listSessionSummaries` SQL 直接过滤 `WHERE project_id = ? AND creator_id = ?`。
   - 经审批创建的任务、里程碑与转正的项目记忆仍按项目成员权限共享。
3. **空白草稿与原子首发接口**：
   - 新增 `POST /api/v1/projects/{projectId}/agent/sessions/start`（接收首条消息、可选 `skillCode`、`focusedDocumentIds`）：在**单个数据库事务**内自动截取首句摘要作为会话标题创建 `agent_session` → 写入首条 `USER` 消息 → 创建 `agent_run` → `AFTER_COMMIT` 派发 Redis Stream；
   - 保留已有 `/sessions/{sessionId}/messages` 供多轮续聊使用，前端新建会话不再提前空建会话记录。

---

## §5 数据库迁移设计（`V112`）

在 `ai-collab-backend/src/main/resources/db/migration/` 新增 **`V112__harness_context_memory_and_ai_events.sql`**（严禁修改 V1–V111 历史迁移）：

1. **`agent_session` 扩展**：
   - 新增列：`compaction_summary TEXT`、`compaction_count INTEGER NOT NULL DEFAULT 0`、`compacted_at TIMESTAMPTZ`；
   - 新增索引：`CREATE INDEX IF NOT EXISTS idx_agent_session_project_creator ON agent_session (project_id, creator_id, updated_at DESC, id DESC);`。
2. **`agent_run` 扩展**：
   - 新增列：`cached_input_tokens BIGINT NOT NULL DEFAULT 0`、`context_tokens_used INTEGER`、`context_window_tokens INTEGER`、`compaction_count INTEGER NOT NULL DEFAULT 0`、`active_skill_code VARCHAR(64)`、`injected_memory_ids JSONB`、`focused_document_ids JSONB`。
3. **`agent_run_event` CHECK 约束扩展**：
   - 若存在事件类型 CHECK 约束，放行 `CONTEXT_COMPACTED`。
4. **`project_event` CHECK 约束扩展（对接 P6 RocketMQ）**：
   - 扩展 `event_type` 约束，新增：`DOCUMENT_READY`、`DOCUMENT_UPDATED`、`DOCUMENT_DELETED`、`AGENT_APPROVAL_PROPOSED`、`AGENT_RUN_COMPLETED`、`TASK_PLAN_CONFIRMED`。
5. **`system_config` 默认值调整**：
   - 若已存在默认记录 `00000000-0000-0000-0000-000000000001`，将其 `agent_enabled`、`chat_enabled` 更新为 `true`（同步修改 Java `SystemConfig.createDefault()` 默认值为 `true`）。

---

## §6 AI 服务 × Redis / RocketMQ 深度融合

### 6.1 Redis（AI 实时控制面 + 上下文热缓存）

| 融合能力 | Key / Channel | 设计细节 |
| --- | --- | --- |
| **L1 记忆目录缓存** | `ai:memory:l1:{projectId}`（TTL 10m） | Cache Aside：`AgentRunContextService` 优先读取；`AgentMemoryService` 增/改/禁/替及 RocketMQ 保鲜消费组置 `STALE/SOURCE_REVOKED` 后在事务提交后精准删 Key。 |
| **毫秒级实时取消** | `ai:agent:cancel:{runId}` | 前端点停止 → Java 置 `cancel_requested_at` 并向 Redis 发布取消信号；Python `KernelModelCaller.call()` 与图执行循环监听取消任务句柄，立即中断 `astream` 并按 `CANCELED` 收口，避免浪费输出 Token。 |
| **AI 统一滑动窗口限流** | 复用 [SlidingWindowRateLimiter.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/redis/SlidingWindowRateLimiter.java) | 对 `KNOWLEDGE_QA`、`AGENT_RUN`、`TASK_PLAN` 统一按 `(userId, purpose)` 执行 Lua 滑动窗口限流，超限返回标准 `429`。 |

### 6.2 RocketMQ `project-events` 事务消息（双向闭环）

沿用 P6 `RocketMqProjectEventMessenger` + `ProjectEventTransactionListener`（与 PG 业务写同事务落库 `project_event` → Broker 回查兜底 → 消费端严格保证**副作用先行、Redis 去重标记后置**）：

1. **正向事件接入（AI 关键节点 → 协作生态）**：
   - `AgentToolInvocationService.proposeOnly()` → 同事务写入 `AGENT_APPROVAL_PROPOSED` → `unread-counter` 与 `notification` 消费组向有审批权限的成员推送未读提醒与站内通知；
   - `AgentApprovalService.approve()` → 业务写触发的 `TASK_CREATED/UPDATED`、`MILESTONE_CREATED/UPDATED` 在 `payload_json` 标注 `actorSource: "AGENT_APPROVED"`，在项目动态流清晰标识“由 Agent 审批创建”；
   - `TaskPlanConfirmationService.confirm()` → 同事务写入 `TASK_PLAN_CONFIRMED`；
   - `DocumentProcessingService` / 删除流程 → 在文档就绪、更新内容、删除时分别写入 `DOCUMENT_READY`、`DOCUMENT_UPDATED`、`DOCUMENT_DELETED`；
   - `AgentRunFinishService.finishSuccess()` → 同事务写入 `AGENT_RUN_COMPLETED`（含 `stepsUsed`、`sessionId`）。
2. **新增两条 AI 异步旁路消费组**（注册进 `ProjectEventMqProperties`、`ProjectEventMqConfiguration` 及全部 Compose RocketMQ topic/consumer-group 初始化脚本）：
   - **消费组 1：`ai-memory-invalidation`（记忆自动保鲜）**
     - 订阅 `DOCUMENT_UPDATED`、`DOCUMENT_DELETED`、`TASK_DELETED`（及 `TASK_UPDATED` 中状态变为 `CANCELED`）；
     - 查询 `agent_memory` 中关联该 `source_id` 的 `ACTIVE` 记录：文档更新置为 `STALE`，文档/任务删除置为 `SOURCE_REVOKED`，写入 `agent_memory_revision` 审计并**删除 Redis `ai:memory:l1:{projectId}`**。
   - **消费组 2：`ai-memory-extraction`（记忆自动候选抽取，默认开启）**
     - 订阅 `AGENT_RUN_COMPLETED`（如 `stepsUsed >= 2`）与 `MILESTONE_UPDATED`（状态变为已完成）；
     - 经 Redis 冷却锁 `ai:memory:extract:cooldown:{projectId}`（TTL 15 分钟）防抖后，调用 `AiJobService.create()` 派发 `MEMORY_EXTRACTION` 到 Redis Stream，由 Python Worker 异步抽取候选入 `agent_memory_candidate` 供管理员审核转正。

---

## §7 前端 Agent & RAG 现代工作台重做规范

遵循 `src/styles/tokens.css` 视觉变量体系与高可读性排版原则，彻底重写 Agent 页面并同步焕新 RAG 问答页面。

### 7.1 Agent 页面彻底重写（[AgentView.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/agent/AgentView.vue) 及相关组件）

1. **沉浸式三栏骨架（无顶栏按钮堆叠）**：
   - 移除页面顶部占高度的 `PageHeader` 按钮堆叠，工作区铺满主视口；
   - **左栏（240px，默认展开）**：头部「协作 Agent」+ 原地收起图标；「+ 新建会话」按钮；按时间分组（今天 / 7 天内 / 更早）的**本人私有会话列表**（悬停更多操作）；底部固定轻量入口「项目记忆（活跃/待审徽标）」。左栏收起后仅在中栏左上角留一个带 tooltip 的展开图标。
   - **中栏（对话主区，内容居中 `max-width: 780px`）**：
     - 极简顶部细条（48px）：左栏展开钮（收起时出现）+ 会话标题 + 当前模型胶囊（如 `● deepseek-v3`）+ 右上角原地「运行检查器」图标按钮；
     - **空态欢迎页（本地草稿态）**：点击「新建会话」只切换本地草稿，**不调用后端创建会话**；提供 4 张快捷意图卡片（周报、纪要转任务、风险检查、迭代规划）；发送首条消息调用 `/sessions/start` 原子建会话；
     - **对话流三大核心组件**：
       1. 用户消息（右对齐克制气泡）；
       2. **思考与工具折叠条**：运行中显示动态单行步骤胶囊，完成后自动折叠为单行摘要条（`✓ 已完成 N 步 · 工具摘要 · 耗时 ▸`），点击展开精简步骤明细；
       3. **行内交互式审批卡片（从右栏迁回对话流正中）**：清晰展示操作类型、目标字段对比与风险提示，直接提供「拒绝 / 批准执行」按钮；批准后原地变为绿色已生效回执卡（可跳转任务/里程碑）；
     - **现代一体化固定底部输入卡**：
       - 圆角融合卡片容器，吸附于对话区底部；
       - 文本域**固定高度（约 84px，`resize: none`，禁止拖拽，超长内容内部滚动）**；
       - 卡片上方按需展示可关闭的聚焦胶囊（`@ 文档名 ×`、`/ 技能名 ×`）；
       - 底部工具栏：左下角 `/` 快捷指令浮层 + `@` 项目文档指针选择器；右下角圆形动态主按钮（空内容禁用、有内容显示发送 ↑、运行中切换停止 ■）。
   - **右栏 · 3-Tab 结构化检查器（320px，默认收起）**：
     - 彻底删除假“参考步骤（来自 Skill 模板）”、50 条裸任务列表及 UUID 纯文本诊断墙；
     - 头部标题 + 原地关闭图标 `×`，内部拆为 3 个清晰 Tab：
       1. **上下文**：上下文窗口水位进度条（显示 `18.4k / 128k`、标注 85% `T` 线与是否触发压缩）+ **2×2 KPI 卡片**（输入 Token、输出 Token、缓存命中、模型与耗时）+ 本轮注入的 L1/L2 记忆胶囊（点击可看记忆详情）+ 聚焦文档与当前 Skill；
       2. **轨迹**：干净的垂直节点时间轴（图标 + 中文工具名 + 状态 + 耗时胶囊），点击单步展开精简入参/结果；异常时展示结构化 SSE 断线重连状态卡；
       3. **产物**：集中汇总本会话所有待审批/已处理提案及关联的任务规划草稿卡片。

### 7.2 RAG 知识问答页同步优化（[KnowledgeView.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/knowledge/KnowledgeView.vue)）

1. **彻底移除顶部「手动多选 20 份文档」下拉框**（`selectedDocumentIds` 仅在由文档详情页带路由参数跳入时启用）；
2. 顶部简化为会话标题 + 全项目智能检索状态胶囊（`全项目检索 · 已就绪 N 份文档`）；从文档详情跳转时，仅在输入框上方显示可一键关闭的轻量胶囊 `仅聚焦：{filename} ×`；
3. 与 Agent 页面对齐交互规范：**新建问答会话纯本地草稿首发落库**、**底部固定高度不可拉伸一体化输入框**、行内引用角标点击展开右侧原文高亮抽屉、回答尾部保留「转交 Agent 继续执行」一键接力入口。

---

## §8 配置与开关治理清单

结合全仓 `application.yml`、`application-local.yml`、`SystemConfig`、Java `@Value`/`@ConditionalOnProperty` 与 Python `config.py` 扫描结果，按四类统一治理（同步更新 `DefaultOffConfigurationContractTest` 等配置合同测试与 `.env.example`）：

### 8.1 彻底删除（僵尸开关，主代码已 0 引用或已失效）
- `query.plan.enabled` 及整块 `query.plan.*`（P3 已内化进 Python）；
- `agent.scheduling-enabled`、`agent.worker-concurrency`（旧 Java Agent 轮询遗物）；
- `chat.*`（含 `chat.enabled`）、`embedding.*`（含 `embedding.enabled`）、`planning.provider|base-url|path|api-key|model`（已统一走页面模型配置与 Python 凭据租借；保留 `planning.max-output-tokens`、`max-sources`、`source-codepoint-budget`、`retrieval-threshold`、`generation-limit-per-user-hour`、`recovery-delay-ms` 等运行时参数）；
- `SystemConfig` 中 Python 不再消费的旧轮询参数展示与校验清理（`workerConcurrency`、`workerDelayMs`、`scheduleDelayMs`，数据库表列若为保留历史迁移兼容可维持可空/默认值，应用层与管理 UI 不再暴露）。

### 8.2 移除开关并固化为默认常开（消除过度防御导致的静默失效）
- `memory.job.enabled` + `knowledge.index.jobs-enabled`：移除开关判断，`AiJobConfiguration`、`AiJobAdminService`、`AgentRunCompensationJob`、`AiIndexPruneJob`、`AiTaskCompensationJob` 默认常开（测试 profile 只通过已有调度开关控制定时扫描）；
- `planning.enabled`：移除，`PlanningAttemptCompensationJob` 默认常开；
- `prompt.registry.enabled`：随 6 场景与 Java Prompt 残留清理一并移除；
- `agent.context.relevant-memory`（`AgentMemoryService`）：移除，始终走相关性排序；
- `agent.capabilities.document-reading` / `agent.capabilities.planning`：移除，统一归口 `AgentToolRegistry` RBAC 裁决；
- `SystemConfig.createDefault()`：`agentEnabled`、`chatEnabled` 默认值由 `false` 改为 `true`；
- Python `config.py`：`qa_plan_enabled`、`planning_reflect_enabled` 移除环境变量开关并固化为 `True`。

### 8.3 收敛实验/压测开关
- `dashboard.cache.rebuild-mutex`：默认固定 `redisson`，移除对外配置文档推广（仅测试可覆写）；
- `agent.mcp.gateway.enabled`、`connector.recovery.replay-enabled`：保持内部静默默认关闭，本次不扩展也不新建任何默认关闭开关。

### 8.4 明确保留的企业级必需开关
- `app.mail.enabled`（本地降级日志 vs 真实 SMTP）；
- `auth.public-registration.enabled` 与 `SystemConfig.systemMaintenanceMode`（运营/运维安全门禁）；
- `MQ_ENABLED`（`document.mq.enabled` / `project.event.mq.enabled`）与 `dashboard.cache.enabled`（中间件熔断与集成测试隔离）；
- `security.refresh-token.cookie-secure|allow-insecure-cookie`、`ai.outbound.local-allowed-targets`、`agent.mcp.test-loopback-enabled`（本地 HTTP / 本机 Magpie 与生产隔离）；
- `ai.provider-extension-params`、`ai.gemini-thinking`（厂商参数适配）。

---

## §9 一次性实施顺序、门禁与本地端到端验收标准

### 9.1 串行实施路线
1. **DB 与跨服务契约**：新建 `V112__harness_context_memory_and_ai_events.sql`；同步 Java/Python 的 `context`、`complete`、`CONTEXT_COMPACTED` 契约与 DTO。
2. **开关清理与 Java 控制面**：按 §8 清理配置与合同测试；落地 `AgentRunService` 私有会话隔离 + `/sessions/start` 原子首发接口；统一 `AgentToolRegistry` 单一权威裁决并接入只读 MCP；补齐 `AgentRunContextService` L1 记忆 + Redis 缓存与 `H/T/L` 预算下发；补齐 `AgentRunFinishService` 会话级 Token/缓存/压缩账本及 AI 滑动窗口限流。
3. **Python Harness 内核**：移除 `decide.system` 伪工具回退；实现 5 层缓存友好 Prompt、按需 Skill（`/` + `load_skill`）、L2 `get_project_memory`、Tool Output 截断与 Observation Masking、`compact` 节点动态 `H/T/L` 软压缩、实时取消信号监听、`cached_tokens` 提取与多轮准确累加。
4. **RocketMQ 双向闭环**：扩展 `ProjectEventType` 与 Compose topic/group 初始化；接入 6 类 AI/文档正向事务事件；实现 `ai-memory-invalidation` 与 `ai-memory-extraction` 两个消费组及单测/集成测试。
5. **前端工作台重做**：重写 `AgentView.vue` 及检查器/输入卡/行内审批卡/私有草稿会话；改造 `KnowledgeView.vue` 移除手动文档多选框、统一本地草稿与固定底部输入体验并接通转交 Agent。
6. **本地重建库 + 全量门禁 + 真实模型端到端验收**：
   - 清空并重建本地 PostgreSQL 开发库，验证 Flyway `V1 → V112` 干净通过；
   - **后端全量校验**：Windows 必须运行 `cd ai-collab-backend && .\mvnw.cmd -B -ntp verify`（确保 Testcontainers 容器测试全部真实执行，不可用 WSL `bash ./mvnw` 导致静默跳过）；
   - **Python 全量校验**：运行 `pytest` + `ruff check` + `mypy --strict`（运行前需确认进程环境无宿主机 `*_API_KEY` 以符合 `config.py` P0 allowlist 门禁）；
   - **前端全量校验**：`cd ai-collab-frontend && pnpm lint && pnpm typecheck && pnpm test && pnpm build`；
   - **真实模型 + `bsk`（Edge）本地 6 大场景实测**：
     1. 成员 A 新建空白会话取消不落库，首发消息原子建会话；成员 B 登录后看不到成员 A 私有会话；
     2. 无需选场景直接下达写任务指令 → 原生 Tool Calling 生成提案 → 对话流内展示审批卡（批准前 DB 零写入）→ 批准后恰好创建 1 条任务 → 项目动态流（带 Agent 标识）与未读数实时更新；
     3. 右侧 3-Tab 检查器准确展示模型名、上下文水位条、输入/输出/缓存 Token、注入的 `VERIFIED` 记忆标签及干净时间轴；
     4. 更新/删除记忆关联文档 → RocketMQ `ai-memory-invalidation` 自动将该记忆标为 `STALE/SOURCE_REVOKED` 并清 Redis 缓存，下一轮 Agent 不再召回；
     5. 长对话/大工具输出触发 Observation Masking 与 `H/T/L` 动态软压缩（`CONTEXT_COMPACTED`），检查器可见压缩次数且对话连贯；
     6. RAG 页面无顶部手动多选框，默认全项目流式问答带行内引用与原文高亮，文档详情跳入可见单文档聚焦胶囊且可一键关闭，并可转交 Agent 继续执行。
