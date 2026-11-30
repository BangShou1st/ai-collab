# AI Collab：AI 能力服务化（Java 业务控制面 + Python AI 服务）与 Redis / MQ 收敛设计

> **文档状态**：APPROVED FOR IMPLEMENTATION
> **编制日期**：2026-11-25
> **源码基线**：`dev @ 1aa53991`，Flyway `V1–V103`，下一迁移版本 **`V104`**
> **前置文档**：[architecture-fusion-and-maintenance-2026-11-24.md](architecture-fusion-and-maintenance-2026-11-24.md)（其中「Staging 不运行 RocketMQ」的决定被本设计 §9 推翻）

---

## 0. 一句话

**所有 AI 推理都在 Python，Java 只管业务数据、权限、状态机和 AI 治理。**
Python 决定「怎么想」，Java 决定「能不能做、做了算不算数」。

每个能力只有一个负责方、一条主路径，**不再保留 java/python 二选一开关和 shadow 对比**。

## 1. 现状（2026-11-25 代码盘点）

| 领域 | 现状 | 问题 |
|---|---|---|
| 模型调用 | Java 统一出口 `infrastructure/ai/ChatModelGateway`、`turn/ModelTurnGateway`，四类适配器（OpenAI 兼容、Anthropic、Gemini、ModelBridge），共约 40 个类 | AI 推理和业务混在 Java |
| 密钥 | `ModelSecretCipher`（AES-GCM，`MODEL_CONFIG_MASTER_KEY`）；Python `config.py` 拒绝任何 `*_API_KEY` | Python 只能经 `InternalModelCallController` 回调 Java，而且只支持非流式 `complete` |
| RAG | Java：Tika → `DocumentChunker` → `ProjectEmbeddingGateway` → `document_chunk`（V1，`embedding vector` 不定长，**没有向量索引**） | 精确扫描，规模上去后慢；检索逻辑分散在三条路径 |
| Agent | `AgentRuntimeCoordinator`（1717 行）里推理和租约、恢复、审批、委派混在一起；17 个工具；`NativeToolCallingExecutor` | 推理与控制面耦合 |
| 规划 | `TaskPlanGenerationOrchestrator` 内联四阶段提示词 | 同上 |
| Python worker | FastAPI + httpx，**没有 LangGraph**；端点有 decide / jobs / planning / prompts / query_plan / rerank / MCP host；默认大多走 java 模式或 shadow | 在主链路上几乎不干活 |
| 开关 | `RERANK_MODE`、`DECIDE_MODE`、`PLANNING_DRAFT_MODE`、shadow、`INTERNAL_AI_TOKEN_MODE`（static/ed25519）、MQ 回落等 | 组合多，说不清线上走的是哪条路径 |
| MQ | 只有文档链路用事务消息；规划和 Agent 只发普通通知；staging 没有 RocketMQ | MQ 在线上没有证明过任何东西 |
| 前端 | SSE 两条：知识问答流、Agent 事件流（`Last-Event-ID`）；规划用轮询 | 接口路径本次**保持不变** |
| Staging | `box-aae54f`，8 GB，已用约 2.2 GB；单后端实例 | 多实例相关设计（分布式锁、跨实例 SSE）没有落地基础 |

## 2. 已拍板的决策（实施中不再分叉）

1. **密钥：凭据租借。** Java 继续加密保管；Python 按次向 Java 租用短期凭据，只放在内存里（§4.2）。
2. **RAG 数据：按 schema 划分归属。** Python 独占 `ai_index` schema，用独立数据库角色，读不到业务表；可见范围由 Java 每次传入（§5）。
3. **Agent：** Java 现有推理循环**整体删除**。推理改用 Python LangGraph，Java 只保留控制面（§7）。
4. **规划：** 生成迁到 Python，前端继续轮询（§8）。
5. **Java → Python 任务派发用 Redis Stream**，Java 内部事件用 RocketMQ 事务消息（§6、§9）。
6. **切换策略：** 每个阶段整体切换，同一阶段内删除旧实现，不留并行路径和模式开关。

## 3. 目标架构

```text
浏览器
  │  REST / SSE（路径不变）
  ▼
Nginx ──► Java app-1 / app-2（业务 + AI 控制面）
            │  ├─ PostgreSQL 业务 schema（项目、任务、文档元数据、会话、Agent run、规划、审计）
            │  ├─ Redis（缓存、Redisson、Stream、Pub/Sub、ZSET/Hash/HLL、限流）
            │  ├─ RocketMQ（文档注册、项目事件，均为事务消息）
            │  └─ MinIO（文档原件）
            │
            │  Redis Stream 派发长任务 ▼        ▲ 内部 HTTP（Ed25519 短令牌）
            │                                   │
            └─ 同步流式 HTTP ──► Python ai-worker（FastAPI + LangGraph）
                                   ├─ PostgreSQL ai_index schema（chunk、向量、HNSW）
                                   ├─ PostgreSQL ai_runtime schema（LangGraph checkpoint）
                                   ├─ 模型厂商（凭据由 Java 租借）
                                   └─ reranker（llama.cpp，已有容器）
```

| Python（AI 推理，不碰业务表） | Java（业务 + AI 控制面） |
|---|---|
| 模型客户端：四类厂商、流式、工具调用 | 模型 / 提供商配置的增删改查，密钥加密保管，凭据租借 |
| 切块、向量化、`ai_index` 索引维护 | Tika 解析、文档元数据、正文 `document_body`、权限 |
| 检索（Dense 优先 + 有界回退、词法、RRF）、rerank、查询改写、问答生成 | 问答会话落库、SSE 对外出口、限流、引用复核 |
| Agent 图（LangGraph）、子 Agent、上下文摘要、记忆候选抽取 | run 状态机、租约与 epoch、配额、工具执行、写操作审批、事件落库与重放 |
| 规划生成（骨架 → 细节 → 修复 → 反思） | 规划状态、版本、尝试代次、Schema 校验、确认落库 |
| 提示词（统一由 Python 管理） | 用量与成本记账（`ai_call_log`） |

## 4. Java ↔ Python 契约

### 4.1 鉴权

- 只保留 **Ed25519 短令牌**，删除 static 模式。
- 令牌声明包含 `iss`、`aud`、`exp`（≤ 5 分钟）、`scope`（如 `agent:run:{runId}`、`knowledge:answer`、`plan:attempt:{attemptId}`、`index:document:{docId}`），以及 `userId` 和 `projectId`。
- Java 内部接口按 `scope` 做最小授权，令牌不能跨 run 或跨项目使用。

### 4.2 凭据租借

- `POST /internal/ai/credentials/lease`，请求体 `{purpose, userId, projectId, runId?}`。
- Java 复用现有路由解析：用户自有提供商 → 共享提供商 → 能力分配。校验调用者是项目成员、用途允许后，解密并返回：

  ```text
  {leaseId, provider, baseUrl, model, apiKey, params, expiresAt(≤5min)}
  ```

- Python 侧约束：
  - 凭据只放在进程内存，按 `leaseId` 缓存到过期；
  - 不写盘、不进 LangGraph checkpoint、不进日志（structlog 加脱敏处理器）；
  - 继续拒绝 `*_API_KEY` 环境变量。
- 删除 `InternalModelCallController` 这条模型代理路径。

### 4.3 用量回报

- `POST /internal/ai/usage`，批量上报：

  ```text
  {callId, leaseId, purpose, model, inputTokens, outputTokens, latencyMs, status}
  ```

- Java 写入 `ai_call_log`，按 `callId` 幂等。
- 指标带 `purpose` 和 `caller_type` 标签。

### 4.4 Java 提供给 Python 的内部接口

| 接口 | 用途 |
|---|---|
| `POST /internal/ai/tasks/{taskId}/claim` `{taskType, epoch, workerId}` | 条件更新认领，失败即放弃 |
| `POST /internal/ai/tasks/{taskId}/heartbeat` | 续租；响应里携带 `cancelRequested` |
| `POST /internal/ai/tasks/{taskId}/fail` | 失败上报 |
| `GET /internal/ai/projects/{p}/visible-documents?userId=` | 可见文档 ID 集合（ACL 由 Java 计算） |
| `GET /internal/ai/documents/{id}/body?cursor=` | 分页读取解析后的正文，用于建索引 |
| `GET /internal/ai/agent/runs/{runId}/context` | 会话消息、页面上下文、项目记忆、工具清单（含 JSON Schema） |
| `POST /internal/ai/agent/runs/{runId}/tool-invocations` | 工具调用（§7.3） |
| `POST /internal/ai/agent/runs/{runId}/events` | 批量事件（§7.4） |
| `POST /internal/ai/agent/runs/{runId}/complete` | run 结束 |
| `POST /internal/ai/plans/{planId}/attempts/{attemptId}/progress` · `/result` | 规划进度与结果 |
| `POST /internal/ai/documents/{id}/index-result` | 索引完成或失败 |

### 4.5 Python 提供给 Java 的接口

| 接口 | 用途 |
|---|---|
| `POST /v1/knowledge/answer:stream` | 同步流式问答，NDJSON：`delta` / `sources` / `done` / `error` |
| `GET /healthz` · `/readyz` · `/metrics` | 已有 |

## 5. RAG：迁到 Python，并补上 HNSW

### 5.1 数据归属

- 部署初始化脚本创建两个角色：`ai_worker`（只拥有 `ai_index` 和 `ai_runtime`）和 Java 业务角色（不授予 `ai_index` 权限）。
- Python 用 Alembic 管理自己的表，Java Flyway 不碰这两个 schema。
- `ai_index` 下的表：
  - `index_generation(id, project_id, embedding_model, dimension, status, created_at)`
  - `chunk(id, project_id, document_id, generation_id, chunk_no, chunk_type, parent_id, heading, content, content_hash, embedding vector(1024), created_at)`

  索引：
  - `HNSW (embedding vector_cosine_ops) WITH (m=16, ef_construction=64)`
  - `GIN (content gin_trgm_ops)`
  - `(project_id, document_id)`
- 维度固定为当前 embedding 模型的维度（qwen3-embedding:0.6b → 1024）。换模型时新建 generation 并重建索引。

### 5.2 写入链路

1. RocketMQ `document-registered`（事务消息，已有）→ Java 消费者完成 Tika 解析，写入 `document_body`。
2. Java 在提交后执行 `XADD aicollab:ai:tasks {type=INDEX_DOCUMENT, taskId, epoch}`。
3. Python 认领任务，分页拉取正文，切块（迁移现有 `DocumentChunker` 规则：TARGET=1000、OVERLAP=120、按章节切分），批量向量化，同一事务内替换该文档的旧 chunk，然后调用 `index-result`。
4. Java 把文档状态置为 `READY`，并发送项目事件。

### 5.3 检索链路（Python）

- 每次检索都必须带上 Java 给出的 `visibleDocumentIds`：

  ```sql
  WHERE project_id = $1 AND document_id = ANY($2)
  ```

- 默认采用 **Dense 优先、证据不足时有界回退到 Hybrid**。依据是 DuRetrieval 消融：Dense Recall@10 为 0.809，Hybrid RRF 为 0.729。
- 词法检索沿用修复后的 SQL：`%` 运算符走 GIN，阈值在连接级设置。
- RRF 融合（k=60）之后接 llama.cpp reranker。
- **过滤与 HNSW 的冲突**：带 ACL 过滤时，HNSW 先找近邻再过滤，可能召回不足。
  - 需确认镜像内 pgvector ≥ 0.8，然后开启 `SET hnsw.iterative_scan = relaxed_order` 并设置 `hnsw.max_scan_tuples`；
  - 如果版本低于 0.8，回退为「可见文档占比 < 阈值时走精确扫描」，阈值由压测决定。
- 输出 `sources`，每条带 `documentId`、`chunkId`、`sourceRef`。

### 5.4 切换与清理

- 切换方式：P2 阶段从 `document_body` 对全部 READY 文档重新建索引，校验每个文档的 chunk 数非零后切换。
- 清理：Java 的 `document_chunk`，以及 `embedding_index_generation` 和 `embedding_index_document`，在 P7 通过 V10x 迁移删除。
- 评测迁移：39 题质量评测（dev/holdout）和 DuRetrieval 基准改写为 Python 脚本或 pytest，结果写入 `docs/benchmark/`。

## 6. 长任务派发：Redis Stream

- Stream `aicollab:ai:tasks`，`MAXLEN ~ 10000`，消费组 `ai-worker`。消息只做通知，**任务状态以 Java 数据库为准**。
- Java 在业务事务 AFTER_COMMIT 之后执行 `XADD {taskType, taskId, epoch}`。
- Python 端：
  1. `XREADGROUP BLOCK` 读取消息；
  2. 调用 `claim`（条件更新：`status = QUEUED AND epoch = ?`）；
  3. 认领失败（已被别人拿走或 epoch 过期）就直接 `XACK` 丢弃；
  4. 执行完成后 `XACK`。
- 消费者崩溃：消息留在 pending 列表里，其他消费者用 `XAUTOCLAIM` 接管（空闲超过 2 分钟）。
- 补偿：Java 定时任务（Redisson 锁保证单实例执行）扫描 `QUEUED` 超过 60 秒、或租约过期的任务。租约过期时 `epoch + 1` 后重新 `XADD`。
- 为什么不用 RocketMQ 做这件事：
  - RocketMQ 5.x 的 Python 客户端依赖 Proxy/gRPC，Redis Stream 的 Python 客户端成熟；
  - 派发只是通知，可靠性由「数据库状态 + 补偿扫描 + epoch」保证，用不上事务消息。

## 7. Agent：LangGraph 推理 + Java 控制面

### 7.1 图结构（Python）

- `StateGraph` 的节点：
  - `prepare`：拉取 context，超出预算时先做摘要；
  - `agent`：LLM 绑定工具；
  - `tools`：所有工具调用都经过 Java，唯一例外是 `search_project_knowledge` 在 Python 本地检索，范围仍由 Java 给出；
  - `finalize`。
- 写工具返回 `PENDING_APPROVAL` 时，调用 LangGraph `interrupt()` 挂起。
- 文档调研子 Agent 在图内用 `Send` 并行展开，默认最多 3 个。子 Agent 的工具调用同样经过 Java，配额天然生效。Java 侧的委派账本（delegation ledger）停用，在 P7 删除。
- Checkpointer 使用 `PostgresSaver`（`ai_runtime` schema），`thread_id = runId`。图状态里不放任何凭据。

### 7.2 run 生命周期（Java，沿用现有表）

```text
QUEUED → RUNNING(epoch, 租约 6min, 心跳 2min) → WAITING_APPROVAL → RUNNING → COMPLETED | FAILED | CANCELLED
```

- 准入：沿用现有的 run 并发限制与 `AgentToolScheduler` 三级配额（全局 16 / 用户 4 / 单 run 2，队列 64），作用点改为工具调用接口。
- 取消：用户取消后，Java 置 `CANCEL_REQUESTED`。心跳响应带回取消信号，Python 在下一步停下；Java 同时拒绝该 run 后续的所有工具调用。
- 崩溃恢复：租约过期 → Java 恢复任务（Redisson 锁）执行 `epoch + 1` 并重新派发 → 新 worker 从最新 checkpoint 续跑。旧 epoch 的一切回调都返回 409。

### 7.3 工具调用接口

```text
POST /internal/ai/agent/runs/{runId}/tool-invocations
{epoch, invocationId, toolName, arguments}
```

1. 校验 `epoch == run.epoch`、租约有效、令牌 scope 匹配。
2. 按 `invocationId` 查重：已有结果就直接返回，同一调用不会执行两次。
3. 配额准入。
4. 只读工具：执行后持久化结果并返回。
5. 写工具：通过现有审批服务生成提案，返回 `{status: PENDING_APPROVAL, proposalId}`，run 置为 `WAITING_APPROVAL`。
6. 用户审批后，Java 执行写操作，再 `XADD {type=AGENT_RESUME, runId, epoch, proposalId}`。Python 用 `Command(resume=审批结果)` 从 checkpoint 恢复。
7. MCP 工具：MCP 连接配置和密钥仍在 Java，作为一类工具走同一个接口。

### 7.4 事件与 SSE（跨实例）

- Python 批量上报事件 `{seq, type, payload}`，Java 按 `(runId, seq)` 去重，然后：
  - 非增量事件（步骤、工具调用、审批、最终消息）写入 `agent_run_event`（V28）；
  - 所有事件（含 token delta）`XADD aicollab:agent:run:{runId}`，`MAXLEN ~ 2000`；run 结束后 key 保留 1 小时；
  - `PUBLISH aicollab:agent:run:{runId}:live`。
- SSE 连接处理（前端路径不变）：
  1. **先 SUBSCRIBE**；
  2. 再按 `Last-Event-ID` 执行 `XRANGE` 补发；
  3. 之后转发实时消息，按事件 ID 去重。

  先订阅后补发，是为了消除补发与订阅之间的漏洞窗口。
- Stream key 过期后，按游标从数据库重放。
- 后端 2 个实例时，SSE 连在 A、事件由 B 写入，前端仍能完整收到。

## 8. 规划：迁到 Python

- Java 创建 attempt（`generation_seq`、`active_attempt_id`，行锁 + 幂等键，已有），然后 `XADD {type=PLAN_GENERATE}`。
- Python 依次执行骨架 → 分批细节 → 修复 → 反思（提示词迁到 Python），进度经 `progress` 回报，最后调用 `result`。
- Java 用现有 Schema 校验器把关，拒收过期 attempt，再落库。前端继续轮询。
- 规划所需的知识证据由 Python 本地检索（§5.3），范围由 Java 给出；Agent 传入的 `seedEvidence` 沿用 11-24 的契约。

## 9. RocketMQ：只保留两个事务消息用途

| Topic | 本地事务 | 消费者 | 幂等 |
|---|---|---|---|
| `document-registered`（已有） | 文档记录 | Java 解析消费者 | 状态条件更新 + `processing_token` |
| `project-events`（新增） | 业务写操作与 `audit_log` 写入同一事务；回查按 `eventId` 查 `audit_log` | `feed-fanout`、`unread-counter`、`notification` 三个消费组 | `SET aicollab:evt:{group}:{eventId} 1 NX EX 86400` |

- 删除「MQ 不可用时在进程内直接执行」的回落路径。
- 事务消息发送失败时，接口返回 503，由前端重试。
- Staging 部署 namesrv 和 broker（broker 堆内存 256–512 MB），默认开启。

## 10. Redis 全景（落地后）

| 用法 | 场景 | 八股点 |
|---|---|---|
| Cache Aside + 逻辑过期 + **Redisson 互斥重建** | 看板聚合缓存（替代进程内 SingleFlight） | 缓存击穿、分布式锁、看门狗 |
| Redisson 锁 + 看门狗 | 补偿扫描、恢复任务、未读回刷等定时任务的单实例执行 | 锁续期、主从切换丢锁 → epoch / 唯一约束兜底 |
| Stream + 消费组 | AI 长任务派发；Agent 事件重放缓冲 | XREADGROUP / XACK / XAUTOCLAIM、MAXLEN |
| Pub/Sub | 跨实例 SSE 实时推送 | 至多一次投递，配合 Stream 补发 |
| ZSET | 项目动态流收件箱（score = 时间戳），游标分页 | Feed 推拉模式、重复 score 时的游标处理 |
| Hash | 成员未读计数，读时清零，定期回刷数据库 | 计数器一致性、Redis 丢数据后从数据库重建 |
| String + TTL / HyperLogLog | 在线心跳（TTL 60s）/ 项目日活 | 过期策略、基数估计 |
| Lua 滑动窗口 | 按用户 + 用途限制 AI 调用频率，防止刷模型费用 | Lua 原子性、限流算法 |
| SET NX | MQ 消费幂等 | 幂等设计 |

动态流的推拉策略：成员数 ≤ 200 的项目用推模式（写扩散）；大于 200 时，项目级 ZSET 拉取并合并（读扩散）。阈值写进配置，不做开关组合。

## 11. 做减法清单

**删除**
- 模式与开关：`RERANK_MODE`、`DECIDE_MODE`、`PLANNING_DRAFT_MODE` 及其 shadow 路由，`INTERNAL_AI_TOKEN_MODE=static`，进程内 MQ 回落。
- 模型调用：Java 四类模型适配器、`ChatModelGateway` / `ModelTurnGateway` 的实现、`InternalModelCallController`。
- Agent 推理：`NativeToolCallingExecutor`、`LegacyReadOnlyAgentExecutor`、`AgentContextSummarizer` 的模型调用、`AgentRuntimeCoordinator` 中的推理部分。
- 规划与检索：`TaskPlanGenerationOrchestrator` 的生成 / 修复 / 反思，Java 侧的检索、重排、查询理解（`retrieval/`、`NeuralModelReranker`、`LlamaCppRerankAdapter`、`ProjectEmbeddingGateway`），`document_chunk` 相关表。

规模预估：删除 110–140 个类，新增约 15–20 个薄接口类。

**保留，生产默认开启**
- 总开关 `CHAT_ENABLED`、`AGENT_ENABLED`、`EMBEDDING_ENABLED`、`PLANNING_ENABLED`、`MQ_ENABLED`，只用于运维紧急关闭。

**前端**
- 接口路径和 SSE 协议不变。规划仍然轮询。

## 12. 部署（staging `box-aae54f`）

- `compose.staging.yml` 的变更：
  - 增加 `app-2`，Nginx upstream 改为两个实例，SSE 位置设置 `proxy_buffering off` 和 `proxy_read_timeout 1h`；
  - 增加 `rocketmq-namesrv` 和 `rocketmq-broker`；
  - `ai-worker` 内存上限从 512 MB 调到 1 GB；
  - 初始化脚本创建 `ai_worker` 角色和两个 schema。
- 内存预算：当前约 2.2 GB，加上 app-2（约 0.6）、RocketMQ（约 0.8）、worker 增量（约 0.3），合计约 3.9 GB，8 GB 的机器够用。部署后以 `docker stats` 实测为准。
- 安全：
  - 严禁回显 `/data/ai-collab-staging/config/.env` 中的任何密钥；
  - 先用 `pg_dump` 备份再升级；
  - 验收后确认维护模式已关闭。
- **决策记录（2026-11-27，用户选定）：ai-worker 出网走白名单代理。**
  - 背景：P1 起 Python 租借凭据后直连厂商，但 worker 只在 `data`（`internal: true`）上，staging 实测解析不了厂商域名。
  - 方案：新增 `egress-proxy`（tinyproxy，固定版本），同时接 `data` 与 `edge`；`FilterDefaultDeny Yes` + 域名白名单
    `ai-collab-deploy/egress/allowlist`，只放行 CONNECT 443，只接受 `data` 子网来源，内存上限 64m。worker 仍只接
    `data`，经 `HTTPS_PROXY`/`HTTP_PROXY` 指向代理，`NO_PROXY` 覆盖全部内部主机名。新增厂商时必须同步加白名单。
  - 否决：worker 直接加入 `edge` —— 等于给 Python 进程开放任意公网出口，持有租借密钥的进程可被诱导外发到任意地址，
    且与"出网策略只在受控出口"的红线冲突；只部署 Java（worker 留在 P0）—— P1 的主路径（Stream 派发 → 租借 → Python
    调模型）根本跑不起来，记忆抽取和接管验收都无法进行。

## 13. 阶段与验收门

| 阶段 | 内容 | 验收门（全部满足才进下一阶段） |
|---|---|---|
| P0 | 删除 mode / shadow / static / 进程内回落；部署 RocketMQ 和双实例；Ed25519 统一 | 全量测试通过；staging 双实例健康；现有功能冒烟通过 |
| P1 | Python AI 内核：LangChain 模型客户端（openai / anthropic / google-genai，Ollama 与 ModelBridge 走 OpenAI 兼容）、凭据租借、用量回报、Redis Stream 消费框架 | 四类厂商流式和工具调用的契约测试；凭据不落盘、不进日志的测试 |
| P2 | RAG 迁移、`ai_index`、HNSW、重建索引、删除 Java 检索 | 39 题评测必要事实保留率 ≥ V1 基线 52/54；E1 评测完成 |
| P3 | 知识问答流式改走 Python | 前端问答流、引用、断开取消正常；E9 通过 |
| P4 | Agent：LangGraph 图 + Java 控制面 + Redis Stream / PubSub SSE | 审批 interrupt / resume、取消、崩溃恢复、子 Agent 全部有集成测试；E3、E4 通过 |
| P5 | 规划迁移 | 生成、部分重生成、确认、过期 attempt 拒收测试通过 |
| P6 | Redis 协作功能（§10 中的 Redisson、Feed、未读、在线、日活、限流）+ `project-events` 事务消息 | E5–E8 通过 |
| P7 | 删除死代码和废弃表，更新文档，staging 部署，bsk 端到端验收，补全面试追问卡 | 全量测试和构建通过；bsk 清单全部勾选 |

每个阶段单独提交，只推送到 `dev`，不合并 `main`。

## 14. 测试要求

- Java：Testcontainers（PostgreSQL 17 + pgvector、Redis 7、RocketMQ）。Python：pytest + testcontainers。
- 关键用例：
  1. 凭据租借：越权项目或用途被拒；过期后不可用；日志和 checkpoint 中搜不到密钥。
  2. 任务派发：同一任务并发认领只成功一次；消费者崩溃后经 XAUTOCLAIM 接管；补偿扫描重新派发；旧 epoch 回调返回 409。
  3. 工具调用：同一 `invocationId` 重复调用只执行一次；配额不超限；写工具生成提案后 interrupt，审批后 resume 成功。
  4. 崩溃恢复：在工具调用前、中、后三个点 kill worker，都能从 checkpoint 续跑，工具重复执行次数为 0。
  5. SSE：订阅与补发交界处不漏不重；跨实例完整；Stream 过期后从数据库重放。
  6. RAG：ACL 过滤后结果不越界；引用复核拦截越界的 documentId；HNSW 过滤召回（开 / 关 iterative scan）。
  7. 事务消息：本地事务提交后、提交消息前 kill，回查后孤儿记录为 0、孤儿消息为 0。
  8. 缓存：双实例热 key 过期，Redisson 下只回源一次；Redis 故障时直读数据库。
  9. Feed：不漏不重；未读计数在 Redis 清空后能从数据库重建。
  10. 限流：Lua 滑动窗口在并发下准确。

## 15. 压测与评测（本机 Docker，数字只写实测值）

| 编号 | 场景 | 指标 |
|---|---|---|
| E1 | DuRetrieval 10 万语料：精确扫描 vs HNSW；`ef_search` 取 40 / 80 / 160；ACL 只放 10% 文档时 iterative scan 开 / 关 | Recall@10、P50 / P99 |
| E2 | 39 题质量评测（Python 管线） | 必要事实保留率、空上下文数（如实标注为自建合成题集、字符串匹配判定） |
| E3 | Agent 运行中 kill worker × 20 次 | 恢复耗时 P50 / P99、工具重复执行次数、最终成功率 |
| E4 | 100 个 SSE 客户端连 A 实例、事件由 B 写入，随机断线重连 | 丢失数、重复数、增量端到端延迟 P99 |
| E5 | 一次上传 50 份文档 | 全部索引耗时；期间其他接口 P99 与空闲时对比（削峰效果） |
| E6 | 双实例看板热 key 过期，200 并发：无锁 / 进程内单飞 / Redisson | 回源次数、P99 |
| E7 | 50 人项目每秒写 10 个事件 | 扇出吞吐、收件箱读 P99、分页不漏不重 |
| E8 | 事务消息故障注入 | 孤儿记录 / 孤儿消息数 |
| E9 | 知识问答首 token 延迟（Java → Python 流式中转） | TTFT P50 / P99，与迁移前对比 |

产出目录：`docs/benchmark/2026-11-xx-ai-service-split/`，包含 README、原始数据和环境说明。

## 16. 简历映射（数字由压测填写）

- **LangGraph Agent 与 Java 控制面**：Python 用 LangGraph 实现 Agent 推理与并行调研子 Agent；写操作通过 interrupt 挂起，人工审批后从 checkpoint 恢复。Java 负责工具执行鉴权、三级并发配额、租约与 epoch fencing。Worker 崩溃后用新 epoch 重派、旧 epoch 回调一律拒绝，kill 20 次工具重复执行 0 次，恢复 P99【E3】。
- **AI 服务化与凭据租借**：AI 推理全部迁到 Python 无状态服务。Java 加密保管密钥并按 run 租借短期凭据，凭据只存于内存；索引数据按 schema 隔离，ACL 由 Java 下发、引用由 Java 复核。
- **跨实例 SSE 与任务派发**：长任务经 Redis Stream 消费组派发，XAUTOCLAIM 接管崩溃消费者，补偿扫描兜底。Agent 事件采用「先订阅 Pub/Sub、再 XRANGE 补发」，双实例断线重连丢失 0、重复 0，增量延迟 P99【E4】。
- **事务消息与动态流**：项目事件与审计日志同事务发送 RocketMQ 事务消息，回查保证一致；三个消费组 SET NX 幂等，扇出到成员收件箱 ZSET 游标分页，未读数用 Hash 计数并回刷数据库【E7、E8】。
- **向量检索调优**：补建 HNSW 索引，在 10 万语料上权衡 `ef_search` 的召回与延迟；针对 ACL 过滤导致的 HNSW 召回不足开启 iterative scan。Recall@10 / P99 由【E1】。
- **缓存击穿治理**：看板热 key 用逻辑过期 + Redisson 互斥重建，双实例 200 并发只回源 1 次【E6】。

## 17. 面试追问卡（P7 补全答案与 file:line）

> 本节由 P7 收口：每题给出**边界结论**、**代码位置（file:line）**与**实测证据**。
> 代码基线 `dev`（P7 清理后），Flyway `V1–V111`。
> 证据目录：`docs/acceptance-evidence/2026-11-29/p4-agent-service-split-closeout/`（E3/E4/E9）、
> `docs/benchmark/2026-11-28-ai-service-split/`（E2）、`docs/acceptance-evidence/2026-11-30/p6-redis-collaboration-01/`（E5–E8）。

1. **为什么 AI 放 Python、业务放 Java？边界怎么划？Python 挂了会影响什么？**
   - **边界一句话**：Python 决定"怎么想"，Java 决定"能不能做、做了算不算数"。
     Python 只做**无状态推理**：模型调用、提示词、检索打分、Agent 图、规划生成；它**碰不到业务表**——
     索引数据在独立的 `ai_index` schema（属主 `ai_worker`），checkpoint 在 `ai_runtime` schema，
     业务表（项目/任务/文档/审批）由 Java 的 `ai_collab_app` 角色独占。
     Java 只做**控制面**：权限、ACL、状态机、租约与 epoch、配额、工具执行、写操作审批、事件落库与 SSE 对外出口。
   - **代码位置**：
     - Python 推理面：`ai-collab-ai-worker/src/ai_collab_worker/agent/graph.py:707`（`builder.compile(checkpointer=checkpointer)`，LangGraph 图编译）、
       `ai-collab-ai-worker/src/ai_collab_worker/main.py:132`（FastAPI 装配）。
     - Java 控制面：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/AgentRunService.java:30`、
       `ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/AgentApprovalService.java:37`、
       `ai-collab-backend/src/main/java/com/shitulelv/aicollab/planning/application/internal/PlanningAttemptInternalService.java`。
     - 两侧唯一的契约面（Java 提供给 Python 的内部接口）：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/internal/ai/task/InternalAiTaskController.java:74`、
       `ai-collab-backend/src/main/java/com/shitulelv/aicollab/internal/ai/credential/CredentialLeaseController.java:37`。
   - **Python 挂了会怎样**：**不静默降级**。检索侧 Java 把 Python 的 503 原样映射为业务错误
     （`ai-collab-backend/src/main/java/com/shitulelv/aicollab/retrieval/remote/KnowledgeSearchClient.java:173` → `RETRIEVAL_DENSE_UNAVAILABLE`）；
     Agent / 规划的长任务停在 `QUEUED`/`LEASED`，由补偿扫描在新 epoch 下重派
     （`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/job/AgentRunCompensationJob.java:34`、
     `ai-collab-backend/src/main/java/com/shitulelv/aicollab/planning/job/PlanningAttemptCompensationJob.java:33`）。
     **业务数据与权限判定完全不受影响**：读页面、改任务、审批仍然可用，只是新推理排不上队。
   - **实测证据**：E3 杀掉 worker 20 次，20/20 全部恢复到 `SUCCEEDED`，工具重复执行 **0** 次。

2. **为什么不把主密钥交给 Python？凭据租借怎么防泄漏？**
   - **结论**：主密钥（`MODEL_CONFIG_MASTER_KEY`）只在 Java；Python **永远拿不到长期密钥**，
     只在**一次调用**期间向 Java 租一张**短期凭据**（≤5 分钟），用完即弃。
   - **代码位置**：
     - Java 侧签发：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/internal/ai/credential/CredentialLeaseService.java:145`（`lease(Request, InternalAiClaims)`）、
       `:60`（`LEASE_TTL_SECONDS = InternalTokenIssuer.P1_MAX_TTL_SECONDS`）、`:177`（`expiresAt = issuedAt + TTL`）；
       解密入口 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/infrastructure/ai/model/ModelSecretCipher.java:60`（`decrypt`），
       加密入口同文件 `:41`（`encrypt`）——**接口只写不读**，密文落库、明文不出 Java。
     - Python 侧调用：`ai-collab-ai-worker/src/ai_collab_worker/clients/java_internal.py:67`（`LEASE_PATH = "/internal/ai/credentials/lease"`）、
       `:284`（`async def lease(...)`）；内核侧缓存 `ai-collab-ai-worker/src/ai_collab_worker/models/kernel.py:170`（`async def lease(self, scope)`），
       缓存**在 `expiresAt − 30s` 即失效**（同文件 `:7` 模块说明）。
     - 身份边界：Python 只持 **Ed25519 公钥**验签（`ai-collab-ai-worker/src/ai_collab_worker/auth/token.py:79` `Ed25519KeyRing`，
       `:84` 公钥未配置即拒启动，`:117` 非合法 SPKI DER 直接拒），
       私钥只在 Java（`ai-collab-backend/src/main/java/com/shitulelv/aicollab/internal/ai/token/Ed25519InternalTokenProvider.java`）。
   - **防泄漏的四道闸**：① 凭据只驻留进程内存，不落盘、不进 LangGraph checkpoint；
     ② 短令牌 TTL ≤5 分钟且 scope 绑定（`agent:run:{runId}` / `plan:attempt:{attemptId}` / `knowledge:answer` / `index:document:{docId}`），
     令牌不能跨 run、跨项目复用；③ 租借前 Java 校验调用者是项目成员且用途允许；
     ④ Python 进程配置层拒绝任何 `*_API_KEY` 环境变量。
   - **实测证据**：P1 契约测试覆盖"越权项目或用途被拒""过期后不可用""日志和 checkpoint 中搜不到密钥"；
     P4 实测中 `CredentialLeaseService` 接受 `rid/ep` 绑定的 Agent run scope，**拒绝 run+taskId 混用**
     （`docs/acceptance-evidence/2026-11-29/p4-agent-service-split-closeout/README.md`）。

3. **长任务为什么用 Redis Stream，项目事件为什么用 RocketMQ？两者的可靠性分别靠什么？**
   - **分工**：Redis Stream 承担**可重放的长任务派发**（索引 / Agent run / 规划 attempt）——
     天然是"至少一次"投递 + 消费组 + 挂起列表（PEL），需要的是**崩溃接管**与**补偿重派**；
     RocketMQ 承担**与业务写同事务的项目事件**——需要的是**半消息 + 回查**这一"业务提交与消息可见性原子化"的能力，
     Stream 做不到（Stream 的 XADD 与业务库写在两个系统里，没有分布式事务）。
   - **代码位置**：
     - Stream 发布：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/job/AiTaskStreamPublisher.java:40`
       （`:28-29` 注明 **业务事务 `AFTER_COMMIT` 之后才 XADD**，回滚的任务绝不会被派发；XADD 失败只记指标，由补偿扫描兜底）、
       `ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/job/AgentRunDispatchPublisher.java:34`、
       `ai-collab-backend/src/main/java/com/shitulelv/aicollab/planning/job/PlanningAttemptDispatchPublisher.java:30`。
     - RocketMQ 发布：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/mq/RocketMqProjectEventMessenger.java:69`（`sendMessageInTransaction`）、
       `:107`（`stage`）、`:139`（`confirm`）、`:169`（`abort`）；
       事务编排 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/application/service/ProjectEventPublicationService.java:121`（`stage`）、
       `:130`（`afterCommit` 里 `confirm`）、`:140`（回滚则 `abort`）。
   - **可靠性机制**：
     - Stream：消费组 + PEL + `XAUTOCLAIM` 接管 + **Java 侧补偿扫描重派**（`AgentRunCompensationJob` / `PlanningAttemptCompensationJob`）。
     - RocketMQ：**半消息对消费者不可见**，本地事务提交后 `confirm` 才可见；若 broker 在"业务已提交、消息未确认"窗口挂掉，
       broker **回查**本地状态决定提交还是回滚（见第 11 题）。
   - **实测证据**：E7 扇出吞吐 **7.44 事件/s**（200 事件 / 26.9s），分页 200 条 **0 重复 0 遗漏**；
     E8 事务消息故障注入 **孤儿记录 0 / 孤儿消息 0**。

4. **XREADGROUP、XACK、XAUTOCLAIM 的语义是什么？消息丢了怎么办？**
   - **语义**：
     - `XREADGROUP GROUP <group> <consumer> ...`：把新消息投递给该消费组并**挂到该 consumer 的 PEL（Pending Entries List）**；
       消息**不会**因为投递就消失，只是不再出现在"未投递"流里。
     - `XACK`：把 entry 从 PEL 里摘掉，即"我处理完了"。**XACK 之前崩溃，消息永远留在 PEL**。
     - `XAUTOCLAIM ... MIN-IDLE-TIME <ms>`：把**空闲超时**的、挂在别的（多半已死）consumer 名下的 entry 抢过来，
       连带把 owner 改成自己——这是"消费者崩溃后任务不丢"的关键。
    - **代码位置**：`ai-collab-ai-worker/src/ai_collab_worker/tasks/stream.py:3-17`（完整生命周期注释）、`:463` `xreadgroup`、`:500` `xautoclaim`、`:787` `xack`、`:79` `_claim_rejected`（均在同一文件）。

   - **消息丢了怎么办**——三层兜底：
     ① **不 ACK 即重试**：429/5xx/超时/传输失败/200 但形状不对，**一律不 ACK**，留在 PEL 等 `XAUTOCLAIM` 重投（`ai-collab-ai-worker/src/ai_collab_worker/tasks/stream.py:8`）。
     ② **可判定的失败直接 ACK**：令牌过期、任务已被别人认领、任务已不存在 → 不可重试，直接 ACK 丢弃，由 Java 补偿扫描兜底（`ai-collab-ai-worker/src/ai_collab_worker/tasks/stream.py:7`、`:79-82`）。
     ③ **Java 补偿扫描**：即使 Redis 整个丢消息，Java 侧也能按 `ai_job` / `ai_task_plan_attempt` 的状态把没终态的任务重新 XADD
       （`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/job/AgentRunCompensationJob.java:34`）。**因此 Redis 不是唯一真相源**，数据库才是。
   - **实测证据**：E3 连续 20 次在活跃态 kill worker，全部恢复到 `SUCCEEDED`，**工具重复执行 0 次**。

5. **epoch fencing 解决什么问题？和 Redisson 锁丢失有什么关系？**
   - **epoch fencing 解决"僵尸写"**：任务被重新派发后，旧 worker 可能还在跑并回调结果。
     Java 给每次派发一个单调递增的 `leaseEpoch`（`ai_job.lease_epoch`）或 `claim_epoch`（`ai_task_plan_attempt.claim_epoch`），
     **回调必须带当前 epoch**，不等就 **409** 拒收。fencing token 的语义是"锁的持有者变了就作废旧持有者"，
     它是**持久化的、可校验的**（存在数据库列里），而 Redisson 锁是**易失的**（存在 Redis 里，可能因主从切换丢）。
   - **代码位置**：
     - 回调侧 409 语义：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/internal/ai/task/InternalAiTaskController.java:44-46`
       （claim 条件不满足 → 409 `TASK_CLAIM_CONFLICT`；heartbeat/result/fail 的 epoch 或 leaseToken 不符 → 409 `TASK_EPOCH_STALE`）、
       `:81`（请求体 epoch 必须与令牌内 epoch 一致）。
     - 服务侧校验：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/job/AiJobService.java:379`、`:390`（`current.leaseEpoch() != epoch` 即拒）、
       `:415`（`snapshot` 同样校验 attempt 与 epoch）。
     - epoch 列的来源：`ai-collab-backend/src/main/resources/db/migration/V109__p5_planning_python_dispatch.sql:11`（`claim_epoch bigint NOT NULL DEFAULT 0`）。
   - **和 Redisson 锁丢失的关系**：Redisson 锁**可能丢**（主从切换时锁还没复制过去，原主就挂了）。
     锁丢的后果是"两个实例同时重建同一个缓存"——**这是幂等重建，不是写坏数据**；
     而 epoch fencing 防的是"两次业务执行"，属于**更严重的一类**。
     本项目的做法是**两层都留**：看板缓存用 Redisson 跨实例互斥（可丢，最多重复回源），
     业务写用 epoch fencing（不可丢，由数据库强约束）。缓存层的丢锁兜底见第 14 题。
   - **实测证据**：E3 中 worker 被 kill 后由新 epoch 重派，**旧 epoch 的回调一律 409 拒收**，工具重复执行 **0** 次。

6. **LangGraph 的 interrupt / checkpoint 怎么实现人在环？审批期间 worker 重启怎么办？**
   - **机制**：`interrupt()` 把图**挂起**在某个节点上，把状态写进 checkpoint；
     审批通过后用 `Command(resume=...)` 从同一 `thread_id` **恢复**，图从挂起点继续，而不是从头再跑。
     checkpoint 落在 `ai_runtime` schema（`AsyncPostgresSaver`），**进程内存不持有状态**，所以 worker 重启不丢。
   - **代码位置**：
     - Python：`ai-collab-ai-worker/src/ai_collab_worker/agent/graph.py:769`（写工具 `PENDING_APPROVAL` → `interrupt()`）、
       `:784`（`request_user_input` → `interrupt()`）、`:247`（`resume_command` → `Command(resume=pendingResume)`）、
       `:707`（`builder.compile(checkpointer=checkpointer)`）、`:689`（注释明确 **`thread_id=runId`**）；
       checkpoint 宿主 `ai-collab-ai-worker/src/ai_collab_worker/agent/runtime_db.py:56`（`AsyncPostgresSaver` 池）与 `:90`（`ensure_checkpoint_tables`）。
     - Java 审批侧：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/AgentApprovalService.java:340`（`approve`）、
       `:354`（`requireRevision`：客户端必须带 `expectedRevision`，与当前 `revision` 不符就拒）、
       `:358`（`Idempotency-Key` 幂等去重）、`:484`（`requireRevision` 实现）、
       `:453`（审批通过后把 `WAITING_FOR_APPROVAL` 的 run 重排队并 `AFTER_COMMIT` XADD）。
   - **审批期间 worker 重启怎么办**：checkpoint 在 PostgreSQL 里，**重启后从同一 `thread_id` 恢复**；
     若恢复点已经过期（Stream 过期 / generation 被回收），则由 **epoch fencing + 补偿扫描**按新 attempt 重派，
     业务副作用仍由**至多一次**的幂等键保证（见第 7 题）。
   - **实测证据**：P4 审批链路是**真实链路**——Python `interrupt` → Java `WAITING_FOR_APPROVAL` → 人工审批端点
     （`nonce` + `expectedRevision` + `Idempotency-Key`）→ `claim_version+1` 重派发 → LangGraph checkpoint 恢复 → `SUCCEEDED`，
     事件序完整（14 条，含 `APPROVAL_APPROVED` / `APPROVAL_REJECTED`）。

7. **同一工具调用为什么不会执行两次？**
   - **三层保险**：
     ① **数据库唯一键 + 条件更新**：工具调用在执行前先 `reserve` 一行，`invocation_id` 唯一；
        `ON CONFLICT (invocation_id) DO UPDATE` 只在"未终态"时抢占成功，**抢占成功的行数必须是 1** 才继续执行。
     ② **epoch fencing**：抢占成功后记录 `reservation_epoch`；重派后的旧 epoch 回调被 409 拒收。
     ③ **提案与账本分离**：写工具在提案阶段**永不执行**，先落 `PENDING_APPROVAL` 提案；
        人工批准后才由 Java 侧按 `proposalId` 精确命中执行一次，账本随之结算。
   - **代码位置**：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/internal/AgentInvocationLedger.java:40`（类）、
     `:60`（`reserve(runId, invocationId, toolCallId, turnSequence, ...)`）、`:71`（`ON CONFLICT (invocation_id) DO UPDATE`）、
     `:83`（`inserted == 1` 才算抢占成功）、`:91`（`markDispatched`）、`:104`（`finalize` 落终态）、`:167`（`settleProposal`）；
     服务层 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/internal/AgentToolInvocationService.java`；
     `reservation_epoch` 列见 `ai-collab-backend/src/main/resources/db/migration/V108__p4_invocation_reservation_epoch.sql:4`。
   - **实测证据**：E3 20 轮崩溃，**以 `agent_step` 实际执行记录 + 账本结算双口径判定，工具重复执行 0 次，每轮恰好执行 1 次工具**；
     P4 审批回放中"审批前任务 0 行、批准后 1 行、提案 APPROVED、账本 SUCCEEDED"。

8. **跨实例 SSE 为什么要先订阅再补发？Pub/Sub 和 Stream 各负责什么？**
   - **为什么先订阅**：如果先补发再订阅，两步之间产生的事件会**两头不靠**（补发时还没产生，订阅时已经错过）——这就是"订阅与补发的交界窗口"。
     先订阅（把实时通道挂上）再补发（从 Stream 拉历史），交界窗口内的事件**至少被实时通道收到一次**；
     再按 `entryId` 去重，重复的那条被吃掉，于是**不漏不重**。
   - **两者分工**：
     - **Pub/Sub（Redis）**：负责**实时增量**——`convertAndSend` 把新事件即时广播给所有在线订阅者，延迟最低；**不持久化**，订阅者不在就丢。
     - **Stream（Redis）**：负责**断线补发**——事件先落 `agent_run_event`（DB）并写入 Redis Stream（`MAXLEN 2000` 有界），
       重连时按 `Last-Event-ID`（最大序）之后的 entry 做**增量 XRANGE**。
   - **代码位置**：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/runtime/AgentEventStreamService.java`
     （`:57` 注释写明"**Stream entryId 之后增量 XRANGE → 按 entryId 去重（消除订阅与补发交界窗口）**"、
       `:202` `subscribe(projectId, runId, userId, cursor)`、`:275` 单次投递、`:314` 先订阅后补发）；
     实时广播 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/runtime/AgentRunEventRedisPublisher.java:116`、`:125`、`:127`（`convertAndSend`）。
   - **实测证据**：E4 100 个 SSE 客户端连 A 实例、事件由 B 写入——**丢失 0、重复 0**，144 次断线重连全部带 `Last-Event-ID` 续读成功；
     实时增量延迟 **P50 330.83ms / P99 26296.79ms**；断线重放延迟 P50 34592.44ms / P99 38601.71ms。

9. **HNSW 的原理和参数 m、ef_construction、ef_search 是什么？带过滤条件时召回为什么会下降？**
   - **原理**：HNSW 是**分层可导航小世界图**——上层稀疏、边跨度大，用于快速跳到目标区域；下层稠密、边跨度小，用于精确收敛。
     查询从入口点贪心下降，每层用 `ef_search` 维护一个候选集，只有候选集里最好的 `m` 个"活着"的点才展开邻居。
   - **三个参数**：
     - `m`：**每个节点的最大出边数**（图的分叉度）。越大 → 图更稠密 → 召回更高、建索引更慢、内存更大。
     - `ef_construction`：**建索引时**的候选集大小（越大 → 图质量越好、建索引越慢）。
     - `ef_search`：**查询时**的候选集大小（越大 → 召回越高、延迟越大）。
   - **带过滤条件时召回为什么会下降**：HNSW 的遍历是**先按向量相似度找邻居，再套过滤条件**。
     如果可见文档只占语料的 10%，图搜索为了凑满 `ef_search` 个候选，会**大量走到不可见文档然后被过滤掉**，
     有效候选不够 → 召回下降。**`iterative_scan`** 正是为此而生：让扫描在过滤后**继续往下扩**，
     而不是拿不到足够候选就停。Python 侧默认 `iterative_scan=relaxed_order`。
   - **代码位置**：
     - 索引定义：`ai-collab-ai-worker/src/ai_collab_worker/index/sql/0001_ai_index_schema.sql:55-56`
       （`CREATE INDEX idx_chunk_hnsw ON ai_index.chunk USING hnsw (embedding public.vector_cosine_ops) WITH (m = 16, ef_construction = 64)`）。
     - 参数开关：`ai-collab-ai-worker/src/ai_collab_worker/eval/e1_duretrieval.py:28`（`DEFAULT_EF_SEARCH_VALUES = (40, 80, 160)`）、
       `:204`（构造占语料约 10% 的可见集合）、`:257-259`（`SET LOCAL hnsw.ef_search` / `SET LOCAL hnsw.iterative_scan`）。
     - 契约字段：`ai-collab-ai-worker/src/ai_collab_worker/contract/knowledge_search.py:279`（`iterative_scan: bool`）、`:327`（默认值 `False`）。
   - **实测证据**：staging 实测 **pgvector 0.8.6**（≥0.8，`iterative_scan` 可用），
     HNSW 参数 **m=16, ef_construction=64**；E1 基准按 `ef_search ∈ {40, 80, 160}` 与 iterative scan 开/关两档对照
     （`docs/benchmark/2026-11-28-ai-service-split/`）。

10. **为什么默认 Dense 而不是混合检索？（消融数据）**
    - **结论**：默认走 **Dense**（纯向量），理由是三条：
      ① **零静默降级**：Dense 失败（向量化或租借失败）必须显式 503，绝不能悄悄退化成词面检索把低质量结果当答案返回——
         `ai-collab-ai-worker/src/ai_collab_worker/retrieval/pipeline.py:6`（Dense 失败 → 503 `RETRIEVAL_DENSE_UNAVAILABLE`）、
         `:122`（`DENSE` 分支）、`:68`（`DENSE_ONLY_TOP_K = 20`）。
      ② **语料形态匹配**：本项目的知识库是**有明确事实表述的规范/手册类文档**，dense 的语义召回质量足够；
         混合检索的收益主要出现在"关键词精确匹配 + 语义泛化"并存的语料，而词面层在 `pg_trgm` 上召回噪声大、需要额外调参。
      ③ **混合检索的成本要落在租借与延迟上**：RRF 融合要同时跑 dense 与 lexical 两路，**两次租借、两次模型调用**，
         延迟与费用翻倍；而 P3 的问答 TTFT 实测已经只有 P50 330.4ms（P99 760.4ms），没有必要为边际收益翻倍。
    - **HYBRID 仍然保留在同一管线里**（`ai-collab-ai-worker/src/ai_collab_worker/retrieval/pipeline.py:130`），不是删掉——它作为可选策略存在，融合参数与 Java 基线逐题对齐。
    - **代码位置**：
      - 策略枚举与分支：`ai-collab-ai-worker/src/ai_collab_worker/retrieval/pipeline.py:4-5`（`DENSE` / `HYBRID` / `MULTI_QUERY_HYBRID` / `DENSE_WITH_BOUNDED_FALLBACK`）、`:122`、`:130`。
      - 融合实现：`ai-collab-ai-worker/src/ai_collab_worker/retrieval/fusion.py:24`（`RRF_K = 60`）、`:92`（`_fusion_order`：rrf 降序 → 命中路数降序 → 最好名次升序 → `(documentId, chunkNo)` 升序）。
    - **实测证据**：
      - **夹具层 RRF 逐题比对 132/132 equal**（129 严格相等 + 3 例按 R2-5a 截断边界平局组规则解决），
        端到端层 54 例全部精确相等（`denseMaxAbsDiff=0.0`）——`docs/acceptance-evidence/2026-11-28/p2-switch/README.md`。
      - **E2 质量门**：QA 口径必要事实保留 **52/54**（门槛 ≥52，压线通过），与 P9 Java 基线逐分一致，**Python 检索引擎无回归**；
        生产句子级分块轮廓（821 块 / 23 文档）下为 **50/54**，归因是分块轮廓（句子子块挤占候选池）与评测口径不匹配，**不是检索引擎回归**。
      - **E9 问答 TTFT**：10 轮 **P50 330.4ms / P99 760.4ms**，失败 0。

11. **事务消息的半消息和回查流程？回查查什么？**
    - **半消息**：Broker 收到消息后先存起来，但**对消费者不可见**（消费者拉不到）；
      业务方在本地事务提交成功后调 `confirm`，Broker 才把消息转为可消费；提交前崩溃则 `abort` 回滚。
    - **流程**：
      ① `stage()` → 发**半消息**（`sendMessageInTransaction`）；
      ② 本地业务写**加入调用方事务**（不是另开事务）；
      ③ 事务 `afterCommit` → `confirm()`；回滚 → `abort()`。
      ④ 若在"业务已提交、消息未确认"窗口 broker 挂了，broker **回查**本地状态。
    - **回查查什么**：**查业务库里这条事件到底在不在**——`project_event` 表中是否存在该 `eventId`。
      在 → 提交半消息；不在 → 回滚半消息。**回查本身失败时不能凭空裁决**，
      交回"未知状态"让 broker 稍后重查（回查是幂等的），比错误地提交/回滚更安全。
    - **代码位置**：
      - 发布侧：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/mq/RocketMqProjectEventMessenger.java:69`（`sendMessageInTransaction`）、
        `:103-107`（注释：半消息对消费者不可见，调用方提交事务后必须 `confirm`）、`:139`（`confirm`）、`:169`（`abort`）；
        编排 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/application/service/ProjectEventPublicationService.java:121`、`:130`、`:140`。
      - 回查侧：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/mq/ProjectEventTransactionListener.java:20`（`checkLocalTransaction` 查 `project_event` 中是否存在该 `eventId`）、
        `:56`（回查入口）、`:65`（事件行已存在 → 提交）、`:68`（不存在 → 回滚）、`:71-72`（回查失败 → 交回未知状态）。
      - 消费幂等：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/mq/ProjectEventDedupStore.java:61`（`setIfAbsent`，即 SET NX）。
    - **实测证据**：E8 故障注入——Broker 不可用时写返回 **503**，业务写与事件行**均不落库**；恢复后重试 201；
      注入 `eventId` 的回查 `checkBackConsumed=true`、未读 51 行；**孤儿记录 0 / 孤儿消息 0**。

12. **Feed 推模式和拉模式怎么选？ZSET 游标分页时 score 重复怎么办？**
    - **选型**：**推 + 拉结合**。RocketMQ 事务消息把事件扇出到成员收件箱（推：写 ZSET、推 SSE 实时帧），
      客户端翻页时按游标**拉**（ZSET 游标分页）。
      纯推不行（要补历史、要重连）；纯拉不行（每页都要打 DB，扇出放大）。
      这样"实时"由 SSE 推、"完整历史"由 ZSET 拉，两者共用同一份收件箱数据，不会出现两份事实源。
    - **ZSET score 重复怎么办**：ZSET 的 score 是**事件发生时刻的毫秒值**，member 是事件 ID（UUID）。
      **同一毫秒内的多条事件 score 相同**——只用 score 翻页会在同毫秒边界上漏读或重读。
      解法是**用 `(score, member)` 二元组做游标**：member 天然唯一且稳定，
      翻页由 **Lua 脚本原子完成**（`ZRANGEBYSCORE` 无法在同一个 score 桶内按 member 过滤），
      分两部分取：同 score 桶内 member 严格小于游标 member 的部分（`ZREVRANGEBYSCORE` 对同 score 按 member 逆字典序），
      以及 score 严格小于游标 score 的部分（`ZREVRANGEBYSCORE key (score -inf)`）。
      对外把游标编码成**不透明**的 `base64url("{score}|{member}")`，解析失败一律当作首页。
    - **代码位置**：
      - 游标定义：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/domain/model/FeedCursor.java:8`（`(score, member)` 二元组）、
        `:16`（record）、`:27`（base64url 编码）、`:54`（member 必须是合法 UUID，避免把畸形 member 带进 Lua 比较）。
      - Redis 侧：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/redis/ProjectFeedRedisStore.java:26-28`
        （同毫秒 score 相同 → 必须用二元组；翻页由 Lua 原子完成）、`:44`（**同 member 同 score 的重复 ZADD 是覆盖写 → 天然幂等**，重复投递不会产生重复条目）、
        `:57`、`:65-77`（Lua 脚本）。
      - 扇出消费者：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/mq/FeedFanoutConsumer.java:12`（`feed-fanout` 消费组）、
        `:14`（ZADD 覆盖写幂等）、`:30`。
    - **实测证据**：E7 扇出 200 事件，分页 **8 页、200 条，重复 0、遗漏 0**（`expectedEventIds=200`、`missingFromFeed=0`、`unexpectedInFeed=0`）。

13. **未读计数以 Redis 为准，丢了怎么办？**
    - **结论**：**Redis 是热路径的读缓存，数据库 `project_unread_counter` 才是真相源**。
      Redis 里每个项目一个 Hash（`ai-collab:unread:{projectId}`），成员 → 计数 + 版本号。
    - **丢了怎么办（回刷）**：恢复任务把**数据库计数按版本号 CAS 写回 Redis**——
      之所以要带版本号，是因为回刷期间消费侧可能正在写新值，
      **CAS 能保证"不会把新值改旧"**（旧版本号的回刷被拒），所以回刷是幂等且无损的。
    - **代码位置**：
      - Redis 结构：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/infrastructure/redis/UnreadCounterRedisStore.java:13`（Hash 缓存说明）、
        `:15`（键 `ai-collab:unread:{projectId}`）、`:29`（类）、`:88`（`multiGet`）、`:107`（成员移除时清理）。
      - 回刷：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/application/service/CollaborationRecoveryJob.java:32`
        （把 `project_unread_counter` 的计数按版本号 CAS 写回 Redis）、`:37`（动态流用 ZADD 覆盖写幂等、未读用版本号 CAS 幂等且不会把新值改旧）、`:132`（回刷方法）。
      - 写回：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/collaboration/application/service/UnreadCounterService.java:91`（`publishToCache`：把数据库里的计数写回 Redis）。
    - **实测证据**：E8 注入事件回查后未读计数 **51 行**；P6 页面验收：成员项目未读 1 → 点"标为已读" → 0（数据库计数 0、版本递增）。

14. **Redisson 看门狗原理？主从切换丢锁的后果和兜底？**
    - **看门狗原理**：Redisson 的分布式锁在 `tryLock(waitTime, leaseTime)` 中若把 `leaseTime` 置为 **-1**，
      就**不设固定过期时间**，改由 Redisson 的看门狗线程**周期性续期**（默认每 leaseTime/3 续一次），
      这样业务执行多久锁都不会自然过期；只有持锁进程崩溃、续期停止，锁才在超时后被自动释放。
    - **主从切换丢锁的后果**：Redis 主从是**异步复制**的。持锁客户端连的是原主，
      此时主发生故障切换，新主可能**还没复制到这条锁**——锁在新主上根本不存在，
      于是**两个实例同时认为自己持有锁**。后果是**两个实例同时重建同一个缓存**。
    - **为什么这个后果可接受**：看板缓存的重建是**幂等**的（同样的输入算出同样的值），
      最多是**多回源一次**，不会写坏业务数据。所以项目**接受丢锁**，用 epoch fencing 那一层去防更严重的"两次业务执行"。
      同时显式说明"为什么不用 SETNX + 看门狗"：跨进程互斥的复杂度与故障面不匹配其收益。
    - **代码位置**：`ai-collab-backend/src/main/java/com/shitulelv/aicollab/project/application/service/DashboardCacheService.java`
      （`:77`、`:575` 论述"SETNX + 看门狗 + 崩溃释放"的复杂度与故障面不匹配收益、
        `:109` 类、`:119` 三档互斥强度 `REDISSON`（默认，生产）/ `IN_PROCESS` / `NONE`、
        `:165` `logicalExpireAtMillis` 逻辑过期、`:473` 过期判定、`:657` 跨实例互斥重建、
        `:689` 注释说明 `tryLock(waitTime, leaseTime)` 且 `leaseTime = -1` 启用看门狗、
        `:712` `lock.tryLock(waitMillis, -1L, TimeUnit.MILLISECONDS)`、`:722` 释放失败时等看门狗超时）。
    - **实测证据**：E6 双实例 200 并发打热 key——回源次数 **none 2 / in-process 2 / redisson 1**，
      P99 501.83ms / 504.04ms / 574.51ms，三档成功请求均 **200/200**；Redisson 档跨实例只回源 **1** 次。

15. **做减法：为什么删除 shadow 和 mode 开关？删之前怎么确认没有回归？**
    - **为什么删**：
      ① **一份能力一个负责方**：§0 的原则是"每个能力只有一个负责方、一条主路径"。
         `RERANK_MODE=java|shadow|python`、`DECIDE_MODE`、`PLANNING_DRAFT_MODE` 允许多条路径同时存在，
         于是"线上到底走的哪条"**无法从代码或配置断言**，排障成本极高——历史故障正是"探针用宽松形状判定通过、真实规划却失败"这类。
      ② **shadow 的双跑成本是实打实的**：每次推理翻倍模型调用与延迟，换来的是一份**没人看**的对比数据。
      ③ **开关是永久负债**：删了以后要证明"没有人在用"很难，保留着就永远要维护两条路径、两套提示词、两份契约测试。
      ④ **保留总开关、删除模式开关**：运维紧急关闭只需要 `CHAT_ENABLED` / `AGENT_ENABLED` / `EMBEDDING_ENABLED` /
         `PLANNING_ENABLED` / `MQ_ENABLED` 五个总闸，不需要"切回旧实现"。
    - **删之前怎么确认没有回归**——**四道关**，本轮 P7 就是按这个顺序做的：
      ① **运行期零引用**（`rg`）：先证明被删对象在 `src/main` 与 Python worker 里**没有任何运行时 SQL / bean / 配置引用**，
         只剩注释和测试；本轮据此判定 `document_chunk`、`embedding_index_generation/document`、
         `project_embedding_config` 等 19 张表可删。
      ② **黑名单守卫**：`ai-collab-deploy/scripts/staging-compose-contract.mjs:154`（另有 `ai-collab-deploy/scripts/prod-compose-contract.mjs:74`、`ai-collab-deploy/scripts/local-compose-contract.mjs:85`）
         的 `removedKey` 正则**禁止**这些变量再出现在 compose 里；`ai-collab-deploy/scripts/generate_staging_env.py:26-28` 生成环境文件时主动剔除它们。
      ③ **反向断言**：`ai-collab-backend/src/test/java/com/shitulelv/aicollab/deployment/DefaultOffConfigurationContractTest.java:42-47`
         断言配置里**不得出现** `RERANK_MODE` / `DECIDE_MODE` / `PLANNING_DRAFT_MODE` / `INTERNAL_AI_TOKEN_MODE`。
         （注意：这些名字在仓库里仍能搜到，但只在**黑名单与反向断言**里——不是"开关还在"。）
      ④ **迁移演练 + 全量门禁**：在**隔离库**先做"备份 → 恢复 → 迁移演练"，确认 V1→V111 全链可顺序应用、
         废弃表全部消失、业务表与引用身份完好；再跑全量 `mvnw verify` + Python pytest + 前端 lint/typecheck/test/build。
    - **P7 本轮实际删了什么**：
      - 旧 Java 推理入口：`TaskPlanGenerationOrchestrator`（1704 行 Java 侧规划生成/修复/反思）、`TaskPlanModelClient`、
        `PlanningToolLoop`、`PlanningFallbackConfiguration`、`PlanningModelConfigurationStore`、`PlanningPromptPolicy`、
        `OpenAiCompatibleChatModelGateway`、`DetailBatchPlanner`、`AgentTracing`、`ProjectEmbeddingController` / `ProjectEmbeddingConfigRepository`；
        规划 schema 契约迁到 `ai-collab-backend/src/main/java/com/shitulelv/aicollab/planning/domain/PlanningSchemaTemplates.java`，
        能力探针与规划回调共用同一份。
      - 废弃表：`ai-collab-backend/src/main/resources/db/migration/V111__p7_drop_deprecated_tables.sql`
        （`:16` 删 `system_embedding_config.generation_id` 列、`:20` 删 `document_chunk`、`:56` 删 `idempotency_record`，共 **19 张**）。
      - 守护用例：`ai-collab-backend/src/test/java/com/shitulelv/aicollab/deployment/V111DeprecatedTablesMigrationPostgresTest.java`
        （同时断言 19 张废弃表已消失、14 张业务表仍在）。
    - **实测证据**：隔离库演练——19 张废弃表全部消失，14 张业务表保留，`knowledge_citation` 行与引用身份
      （`document_id` / `chunk_no` / `content_hash`）完好，**V1→V111 全链在全新库可顺序应用**。
## 18. 风险与停止条件

- **E2 不达标**：39 题保留率低于 52/54 时，停在 P2 排查，不进入 P3。
- **staging 资源**：内存或磁盘不足、RocketMQ 无法稳定运行时，暂停部署并报告，不降级回进程内执行。
- **兼容性**：pgvector 版本低于 0.8 时，按 §5.3 的回退方案执行，并在报告中写明。
- **安全**：任何测试或日志中出现明文密钥，立即停下修复。
- **回滚**：每个阶段都在 `dev` 上留有可回退的提交；数据库迁移只增不改，废弃表在 P7 统一删除。
