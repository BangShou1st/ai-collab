# P4 协作 Agent 迁 Python LangGraph：Java 控制面 ↔ Python 推理面接口契约（FROZEN v1）

> **状态**：FROZEN v1（2026-11-28 编制并冻结；常规设计取舍由实现方依据上位设计与代码事实决定并记录在 §9，需要用户裁决的事项单独暂停）
> **实施补充（2026-12-03）**：仅新增 PAUSED_CONTINUATION 恢复载荷的现代码事实与边界说明（§3.5、§5.5）；原审批/澄清 wire 形状保持不变。
> **日期**：2026-11-28
> **上位设计**：[ai-service-split-and-redis-2026-11-25.md](ai-service-split-and-redis-2026-11-25.md) §6（Stream 派发）、§7（Agent 图 + 控制面）、§11（删除清单）、§13 P4、§14 用例 2–5、§15（E3/E4）、§16
> **沿用契约**：[p1-ai-kernel-contract-2026-11-26.md](p1-ai-kernel-contract-2026-11-26.md)（令牌、scope、租借、用量、错误体、casCancel 备注）与 [p2-rag-contract-2026-11-27.md](p2-rag-contract-2026-11-27.md) §4.4（检索接口）、[p3-qa-contract-2026-11-28.md](p3-qa-contract-2026-11-28.md)（中继范本、qa 管线复用）
> **代码基线**：分支 `ai-service-split` @ `6cce6b89`（P3 已合入，尚未合 dev），Flyway 头 **`V106`**，P4 Java 迁移从 **`V107`** 起；worker 自研 SQL 迁移从 **`0003`** 起。
> **本文与上位设计冲突时以上位设计为准**；对上位设计/P1 的修订集中在 §9.1 汇总。

---

## 0. P4 范围

| 做 | 不做 |
|---|---|
| Agent 推理循环整体迁 Python LangGraph（`prepare → agent → tools → finalize`，Postgres checkpoint，审批 interrupt/resume，取消，文档调研子 Agent Send 并行） | 规划生成（P5）；记忆抽取/索引任务（P1/P2 已迁，不动） |
| Java 保留控制面：run 状态机与租约/epoch、项目权限、工具执行、写操作人工审批、三级配额、事件落库与 SSE 出口、配额与预算记账 | 会话/审批/记忆/规划的 CRUD 归属变更（留 Java） |
| 派发改 Redis Stream（`AGENT_RUN`），补偿扫描 + epoch fencing + invocationId 幂等 | 委派子运行（depth=1 child run）继续存在——改图内 Send，child run 不再创建（§5.6） |
| 跨实例 SSE：Pub/Sub 实时 + per-run Stream 重放 + DB 兜底，前端契约不变 | 前端任何改动（SSE 路径/事件形状/轮询规划全部不变） |
| 删除 §7 清单中的 Java 推理代码（整体切换，不留开关与回落） | `agent_step`/`agent_run_event`/`agent_tool_invocation`/`agent_approval` 等表结构与历史数据（保留并继续写入） |

## 1. 现状盘点（只读调研结论，行号为 6cce6b89）

| # | 事实 | 证据 |
|---|---|---|
| 1 | `AgentRuntimeCoordinator`（1646 行）是推理循环宿主：上下文组装+预算核算 :304-590、收敛判定 :359-380、软阈值提示 :1380-1422、模型出站与结算 :592-757、证据兜底 :1491-1541；终态经 `AgentRunEventRecorder` CAS（`WHERE version AND status='RUNNING'`）落库，跃迁合法性由 `AgentStateMachine.TRANSITIONS`（domain/policy/AgentStateMachine.java:21-41）校验 | application/runtime/AgentRuntimeCoordinator.java |
| 2 | 租约：`agent_run.lease_owner/lease_expires_at/claim_version`（V47），lease 6min（AgentRuntimeJob.java:36），模型调用期间 `AgentLeaseRenewer`（2min 续期）经 `renewLease`（AgentRepository:607）续；claim 为 DB `FOR UPDATE SKIP LOCKED` 轮询（AgentRepository.claimNext:526-571，`claim_version=version+1`） | infrastructure/repository/AgentRepository.java |
| 3 | 事件：`agent_run_event`（V28，`UNIQUE(run_id, sequence_no)`，type CHECK 现 28 值），seq 由 `UPDATE agent_run SET last_event_sequence=last_event_sequence+1 RETURNING` 原子分配（AgentEventRepository.append:27-53）；SSE `AgentEventStreamService` 纯进程内：登记订阅 → 按游标从 DB 批量追赶（500/批）→ `publish` 只做唤醒；事件 id=sequence_no，终态事件（RUN_SUCCEEDED/FAILED/CANCELED/BUDGET_EXCEEDED、APPROVAL_REQUESTED 非 RUNNING 态、WAITING_FOR_USER_INPUT）关流；MODEL_CONTENT 临时正文帧不落库不占 seq、最新快照语义 | application/runtime/AgentEventStreamService.java:104-302 |
| 4 | 前端消费：fetch-stream + `Last-Event-ID` 头 + `?afterSequence=`；`AgentRunEvent{id,projectId,runId,sequence,type,payload,createdAt}`；`MODEL_CONTENT` 帧名 + `{modelCallId,revision,text,final}`；终态后忽略后续 | ai-collab-frontend/src/modules/agent/agent-event-stream.ts:6-44 |
| 5 | 工具幂等账本已存在：`agent_tool_invocation`（V47，PK (run_id,turn_sequence,ordinal)、`invocation_id UUID UNIQUE`、`tool_call_id`、status CHECK PENDING/SUCCEEDED/FAILED/REJECTED/CANCELED/SKIPPED/UNKNOWN、result_json、proposal_id） | db/migration/V47__agent_execution_identity.sql |
| 6 | 配额：`AgentToolScheduler(16,4,2,64)`（全局/用户/run/队列），MCP 15s、内部工具 10s deadline（AgentToolCallExecutor:672-677）；审批流：`AgentApprovalService.proposeOrRevise`（:70-128）建 `agent_approval` 提案，`approve`（:334-386）行锁+revision+nonce→`writeTool.revalidate`→`writeTool.execute`→APPROVAL_APPROVED 事件，与 run 解耦 | application/runtime/AgentToolCallExecutor.java、AgentApprovalService.java |
| 7 | P1 Stream 派发基础设施齐全：`AiTaskStreamPublisher`（`aicollab:ai:tasks`、组 `ai-worker`、MAXLEN 10000、AFTER_COMMIT XADD、字段 taskType/taskId/epoch/token）、`AiJobService` claim/heartbeat/result/fail（ai_job 表）、`AiTaskCompensationJob`（Redisson 锁 30s） | agent/job/AiTaskStreamPublisher.java、AiJobService.java、AiTaskCompensationJob.java |
| 8 | Agent 运行时目前完全不用 Redis；委派=child run + 进程内唤醒（AgentImmediateWakeListener）；`delegate_document_research` 建 depth=1 子运行（`documentResearchDelegationResult` 幂等键 invocationId，AgentRepository:838-841） | — |
| 9 | 令牌：`InternalTokenIssuer` claims uid/pid/purp/tid/ep，TTL≤300s；`InternalAiTokenFilter.PATH_SCOPES` 未登记路径默认拒绝；`LeasePurpose.AGENT` 与 `CredentialLeaseService.Request.runId` 已预留 | internal/ai/token/、internal/ai/credential/CredentialLeaseService.java:106 |
| 10 | worker：`ModelKernel.complete/complete_stream`（lease→LangChain→UsageCallback→AppError 分类）、`LeaseCache`（`(purpose,uid,pid,taskId|runId)` 键、-30s 失效、SecretStr、反序列化拒绝）、`UsageReporter` 攒批重试、`tasks/stream.py` 消费框架（XREADGROUP/claim/heartbeat 20s/XAUTOCLAIM 120s/优雅停机/并发 4）、`qa/pipeline.py` 进程内直调检索范例；**无 langgraph 依赖、无 ai_runtime 表** | ai-collab-ai-worker/src/ai_collab_worker/** |
| 11 | `ai_runtime` schema 已由 db-init.sql:96 建好（属主 ai_worker，业务角色无权限）；worker 自研迁移管线（NNNN_name.sql + SHA-256 锁定 + pg_advisory_lock）在 ai_index.schema_migrations | ai-collab-deploy/postgres/db-init.sql:94-105、ai-collab-ai-worker/src/ai_collab_worker/index/migrations.py |
| 12 | 禁用依赖门禁：alembic/sqlalchemy/pgvector/numpy 不得进入 worker 依赖 | tests/unit/test_forbidden_dependencies.py:261 |
| 13 | P3 中继范本：`KnowledgeQaRelayService` + `KnowledgeQaStreamClient`（令牌签发、错误码映射、finalize 一致性校验） | knowledge/application/service/KnowledgeQaRelayService.java:145-176 |

## 2. 职责划分

| # | 能力 | 现状 | P4 归属 |
|---|---|---|---|
| 1 | 推理循环（上下文预算、消息组装、模型调用、收敛/无进展判定、软阈值提示、子 Agent 编排） | Java `AgentRuntimeCoordinator`/`NativeToolCallingExecutor`/`LegacyReadOnlyAgentExecutor`/`AgentModelMessageComposer`/`AgentContextSummarizer`(模型调用)/`AgentConvergencePolicy`/`AgentLoopGuard` | **迁 Python LangGraph**（§5.1）；Java 侧删除（§7） |
| 2 | run 状态机、租约与 epoch、崩溃恢复补偿 | Java（DB SKIP LOCKED 轮询） | **留 Java**，改 Stream 派发 + 条件更新 claim（§5.2/§5.3） |
| 3 | 项目权限（requireMember、可见文档 ACL） | Java 入站 | **留 Java**：内部端点按 run 校验，可见范围随 context 下发（§3.5） |
| 4 | 工具执行（只读 17 + 审批写 5 + 受控写 3 + request_user_input）与 MCP | Java `AgentToolCallExecutor` | **留 Java**，作用点改为 tool-invocations 端点（§3.6）；配额 16/4/2/64 与 Sanitizer 原样生效 |
| 5 | 写操作人工审批 | Java `AgentApprovalService` | **留 Java**；审批通过/拒绝后触发续跑派发（§5.4） |
| 6 | 事件落库与 SSE 出口 | Java（进程内） | **留 Java**，改「入库 + per-run Stream + Pub/Sub」（§3.7/§3.8） |
| 7 | `search_project_knowledge` 检索 | Java 调 worker HTTP | **Python 本地直调** `KnowledgeSearchPipeline`（§7.1 唯一例外），`visibleDocumentIds` 由 Java 在 context 下发 |
| 8 | 凭据租借 / 用量回报 | P1 链路 | 沿用；purpose=AGENT（purp 含 AGENT/EMBEDDING/RERANK，§3.2） |
| 9 | 场景提示词组装（system/user、输出契约） | Java `AgentModelMessageComposer` + RemotePromptCatalog 拉 scenario.* | **迁 Python**（提示词资产本就在 worker；Java `RemotePromptCatalog` 的 scenario/decide 预取项随删除收缩，§7） |
| 10 | 会话消息/最终答案落库、会话摘要 | Java recordFinal/agent_message | **留 Java**：complete 端点承载（§3.7） |
| 11 | 委派账本 `agent_delegation_ledger` | Java | **停用**（不写不读新数据），P7 删表（§5.6） |

## 3. 接口清单

### 3.1 令牌与 scope（P1 §1 / P2 §4.1 / P3 §3.1 基础上扩展）

| scope | 方向 | 允许访问 | 额外 claim |
|---|---|---|---|
| **`agent:run:{runId}`（新增）** | Java → Python | `/internal/ai/agent/runs/{runId}/**` 全部端点 | `uid`、`pid`、`rid`（=runId）、`ep`（=claim_version）、`purp=["AGENT","EMBEDDING","RERANK"]` |
| `task:{taskId}` 等 | 双向 | 沿用 P1/P2/P3 | 不变 |

- 派发消息里的令牌：`scope="agent:run:{runId} credentials:lease usage:report"`、`rid/ep/uid/pid/purp`。认领成功后 Java 换发新令牌（对齐 P1 §9.3 heartbeat 语义）。
- `InternalAiTokenFilter.PATH_SCOPES` 登记 `/internal/ai/agent/runs/{runId}/**` → `agent:run:{runId}`，且校验令牌 `rid` == 路径 runId；未登记默认拒绝不变。
- `InternalTokenIssuer` 新增 `issueAgentRunToken(userId, projectId, runId, epoch)`；`agent:run:{runId}` scope 常量登记进 scope 表。
- worker 校验：`TokenVerifier` 校 scope；`peek_claims` 读 rid/ep/uid/pid 供路由；**Python 不校验会话属主/项目成员**（Java 入站已校验，P2 隔离约束延伸）。

### 3.2 派发消息（Redis Stream，§6）

- 流/组/字段与 P1 完全一致：`aicollab:ai:tasks`、组 `ai-worker`、MAXLEN ~10000、`XADD` 在业务事务 AFTER_COMMIT 之后。新增 `taskType=AGENT_RUN`，`taskId=agent_run.id`（runId），`epoch=claim_version`，`token=agent:run:{runId}` 令牌。
- 触发点（全部 AFTER_COMMIT）：① 用户提交消息/定时触发建 run（`QUEUED`）；② 审批通过/拒绝收口写操作（`WAITING_FOR_APPROVAL` → `QUEUED`，§5.4）；③ 用户回答澄清（`WAITING_FOR_USER_INPUT` → `QUEUED`）；④ resume/retry/continue 端点（终态重跑或 `FAILED_RETRYABLE`/`PAUSED` → `QUEUED`）；⑤ 补偿扫描重派发（§5.3）。
- 消息只做通知：任务状态以 `agent_run` 为准；XADD 失败仅记指标 `ai_task_dispatch_failures_total`（复用），由补偿扫描兜底。
- 旧 Java 轮询入口（`AgentRuntimeJob` tick / `AgentRecoveryJob` / `AgentImmediateWakeListener`）删除，DB 轮询领取路径不再存在。

### 3.3 认领 / 心跳 / 失败（新增，操作 `agent_run`，不复用 ai_job 端点）

| 接口 | 语义 |
|---|---|
| `POST /internal/ai/agent/runs/{runId}/claim` `{workerId}` | 条件更新 `status='QUEUED' AND claim_version=:ep`（ep 取令牌）→ `RUNNING`、`lease_owner=workerId`、`lease_expires_at=now()+6min`、`started_at=coalesce`。成功 200 `{epoch, leaseExpiresAt, token(新签), eventSeqBase}`；不满足 409 `AGENT_RUN_CLAIM_CONFLICT`（含终态：任务令牌仍有效但 run 已被取消/完成） |
| `POST /internal/ai/agent/runs/{runId}/heartbeat` `{epoch, workerId}` | 校验 `status='RUNNING' AND lease_owner=:workerId AND claim_version=:ep AND lease_expires_at>now()`；续租到 now+6min，换发新令牌。200 `{leaseExpiresAt, cancelRequested, pauseRequested, token}`；不符 409 `AGENT_RUN_EPOCH_STALE` / 404 |
| `POST /internal/ai/agent/runs/{runId}/fail` `{epoch, workerId, errorCode, retryable}` | retryable 且 `retry_count<10` → `FAILED_RETRYABLE`（`retry_after=now()+30s`，由补偿扫描重派发）；否则 `FAILED`。终态幂等：同 epoch+worker 重复提交 200 状态不变；epoch 不符 409 |

- 租约时长/心跳：**生产默认租约 6min、worker 心跳 20s**（比总方案的"心跳 2min"更密，复用 stream 框架现成节奏，防长 GC/暂停误判；可配 `agent.run.lease-duration`、`agent.run.heartbeat-*`）。首次心跳不改变 RUNNING 态（claim 已置 RUNNING）。
- 认领即开始计费语义不变：`claim_version=version+1`（V47 口径），旧 epoch 的一切回调（heartbeat/context/tool-invocations/events/complete/fail）返回 409。

### 3.4 结束上报

| 接口 | 语义 |
|---|---|
| `POST /internal/ai/agent/runs/{runId}/complete` `{epoch, workerId, outcome, finalMessage?, citations?, stepsUsed, tokens{input,output}, model{provider,name}, error?}` | `outcome ∈ SUCCEEDED | CANCELED | PAUSED | WAITING_APPROVAL_SUSPENDED | WAITING_INPUT_SUSPENDED`。前三个为终态/暂停：按 AgentStateMachine 落 `SUCCEEDED/CANCELED/PAUSED`（RUNNING→全部 ✓），SUCCEEDED 时持久化最终助手消息（agent_message ASSISTANT 行 + recordFinal 等价物）+ `RUN_SUCCEEDED` 事件 + per-run Stream `EXPIRE 1h`；`CANCELED` 补 `RUN_CANCELED`；`PAUSED` 补 `RUN_PAUSED`。后两个为挂起态收口：run 已由 tool-invocations 置 `WAITING_FOR_APPROVAL/WAITING_FOR_USER_INPUT`，此调用只确认"worker 已挂起、checkpoint 已提交"，不改状态（幂等 200）。终态/挂起后 worker 调用方 XACK 消息 |
| `POST /internal/ai/agent/runs/{runId}/events` `{epoch, workerId, events[], deltas[]}` | 见 §3.7 |

- `complete` 对已终态 run 幂等（200 不变）；epoch 不符 409。
- `stepsUsed/tokens` 用于回填 `agent_run.steps_used / input_tokens_used / output_tokens_used`（上限裁剪沿用 CHECK 约束）。
- 最终 `citations[]` 可来自 Python 本地知识检索及成功的 Java 只读正文工具实际返回的引用身份（例如 `read_document_section`）；Worker 去重后保留最新 50 条，Java 仍按文档、chunk、content hash 与 snapshot 身份逐条复核，不能接受模型编造来源。

### 3.5 运行上下文

```
GET /internal/ai/agent/runs/{runId}/context
```

响应（只读，无副作用）：

```json
{
  "schemaVersion": 1,
  "runId": "uuid", "sessionId": "uuid", "projectId": "uuid", "userId": "uuid",
  "goal": "run 目标（≤4000）",
  "scenario": { "key": "...", "writeEnabled": true, "allowExternalTools": false },
  "messages": [ { "role": "USER|ASSISTANT|SYSTEM", "content": "...", "citations": [] } ],
  "plan": { } | null,
  "visibleDocumentIds": ["uuid≤5000"],
  "tools": [ { "name": "...", "description": "...", "parametersSchema": {...},
               "kind": "READ_ONLY|APPROVAL_WRITE|CONTROLLED_WRITE|USER_INPUT" } ],
  "mcpTools": [ { "name": "...", "description": "...", "parametersSchema": {...} } ],
  "limits": { "maxSteps": 12, "maxToolCalls": 8, "maxChildren": 3,
              "maxInputTokens": 50000, "maxOutputTokens": 20000,
              "stepsUsed": 0, "toolCallsUsed": 0, "childrenUsed": 0 },
  "sessionBudget": { "level": "OK|SOFT|HARD|EXHAUSTED" },
  "pendingResume": { "kind": "NONE|APPROVAL|USER_INPUT|PAUSED_CONTINUATION",
                     "proposalId": "uuid|null", "proposalStatus": "APPROVED|REJECTED|null",
                     "proposalResult": {...}|null, "userMessageId": "uuid|null", "userAnswer": "...|null" },
  "eventSeqBase": 12,
  "timeContext": "北京时间行（现状 TimeContext 格式）"
}
```

- `scenario` 由 Java 解析，优先采用显式选择，其次采用已保存的页面路由映射，缺省时使用只读的 `PROJECT_RESEARCH`。上下文载荷与 Java 执行工具时使用同一解析规则。
- `messages` 由 Java 从会话消息表读取后下发（对齐 P3 history 快照口径：Python 过程中不读业务表）。多轮上限裁剪逻辑随上下文组装迁 Python（原 `AgentContextAssembler` 预算逻辑的等价移植，5 turn/字符预算类常量冻结进 worker）。
- `visibleDocumentIds`：Java 计算（成员可见 + 现有可见性语义），**空集合 ≠ 全项目**（P2 §4.4 口径）；上限 5000，超过 Java 截断到 5000 并在 diagnostics 记录（Agent 工具语义与问答一致：超限走 DB 侧收窄后下发，不报错）。
- `tools[].parametersSchema` 即现 `AgentToolRegistry.definitionsFor` 的 JSON Schema（模型已消费同源 schema，无新增翻译面）。
- `pendingResume`：审批 resume 时由 approve 流程写入（提案状态与写执行结果摘要），等待澄清的回答由消息提交流程写入；Python 对这两种 interrupt 使用 `Command(resume=...)`。暂停运行收到同一目标内的窄范围补充续跑指令时，Java 持久化 USER 消息并写 `PAUSED_CONTINUATION`，Python 以带原消息 ID 的 `HumanMessage` 追加到 checkpoint；不改写 `working_state` 的原目标、约束或 `latestRequest`。
- `timeContext`：沿用 Java `TimeContext.beijingTimeContext()` 生成随 context 下发（P3 同款决定：时间语义单点在 Java）。

### 3.6 工具调用

```
POST /internal/ai/agent/runs/{runId}/tool-invocations
{ "epoch": 3, "workerId": "host-pid", "invocationId": "uuid或确定性派生",
  "turnSequence": 5, "ordinal": 1, "toolName": "list_tasks", "arguments": {...} }
```

1. 校验 `epoch == claim_version`、租约有效、`cancel_requested_at IS NULL`（取消后拒绝新工具调用，§5.5）。
2. **按 `invocationId` 查重**（`agent_tool_invocation` UNIQUE，§1.5）：已有终态记录直接返回 `{status, result, executed:false}`——同一调用不会执行两次。`turnSequence/ordinal` 仅入账本与 `agent_step` 诊断，不参与幂等判定。
3. 配额准入：`AgentToolScheduler`（16/4/2/64）在端点生效；deadline 内部 10s / MCP 15s（现状值不变）。
4. 只读工具：`AgentToolRegistry` 执行 → `AgentToolResultSanitizer` 清洗 → 落 `agent_tool_invocation(SUCCEEDED/FAILED)` + `agent_step(TOOL_CALL_COMPLETED)` → 返回 `{status:"OK", result:{...}, executed:true}`。工具内部业务异常返回 `{status:"FAILED", error:{code,message}, executed:true}`（HTTP 仍 200，工具失败是正常结果而非传输错误）。
5. 写工具（APPROVAL_WRITE/CONTROLLED_WRITE）：走 `proposeOrRevise` 现有审批流 → 落账本 `PENDING` + `proposal_id` → **run 置 `WAITING_FOR_APPROVAL`** + `APPROVAL_REQUESTED` 事件 → 返回 `{status:"PENDING_APPROVAL", proposalId}`。Python 收到后 `interrupt()` 挂起（§5.4）。
6. `request_user_input`：落账本 + run 置 `WAITING_FOR_USER_INPUT` + 事件 → 返回 `{status:"PENDING_USER_INPUT", question}`。Python `interrupt()` 挂起。
7. 状态冲突（run 非 RUNNING、提案容量超限等）→ `{status:"REJECTED", error}` 或 409，语义对齐现状 `AgentToolCallExecutor` 的守卫（场景写开关、write batch limit、loopGuard 判据迁移到 Python 侧）。
8. MCP 工具：连接与密钥仍在 Java，作为一类工具走同一接口（§7.3.7），`mcpTools` 由 context 下发。

### 3.7 事件与增量上报

```
POST /internal/ai/agent/runs/{runId}/events
{ "epoch": 3, "workerId": "...",
  "events":  [ { "seq": 13, "type": "MODEL_STARTED", "payload": {...} }, ... ],
  "deltas":  [ { "modelCallId": "uuid", "revision": 7, "text": "累计快照", "final": false } ] }
```

- **去重键**：`agent_run_event` 新增 `client_seq bigint NULL` + 部分唯一索引 `UNIQUE(run_id, client_seq) WHERE client_seq IS NOT NULL`（V107）。`seq` 是 Python 侧 checkpoint 内单调计数（`eventSeqBase` 起），**恢复重跑时同批事件 seq 不变** → 重复上报被 `(run_id, client_seq)` 去重跳过；Java 单点原子分配 `sequence_no`（现状机制不变），Java 自产事件（审批、取消、终态）`client_seq=NULL`。两源共用同一序空间，前端 `sequence`/`afterSequence` 契约不变。对上位 §7.4"Java 按 (runId, seq) 去重"的实现化修订见 §9.1 R-3。
- 允许 Python 上报的事件类型（白名单，Java 侧校验，未知 type 拒收整批 400）：`MODEL_STARTED, MODEL_COMPLETED, TOOL_CALL_PROPOSED, TOOL_CALL_STARTED, TOOL_CALL_COMPLETED, TOOL_CALL_FAILED, PLAN_CREATED, PLAN_UPDATED, DELEGATION_REQUESTED, DELEGATION_COMPLETED, DELEGATION_FAILED, WAITING_FOR_USER_INPUT, RESULT_VERIFIED`。payload 形状与现有 recorder 构造一致（§1.3 前端消费面），未知/缺字段按现状宽容渲染。
- 处理序：校验 epoch/租约 → 逐条落库（去重）→ **全部事件（含 deltas）XADD** `aicollab:agent:run:{runId}`（MAXLEN ~2000，entry 携带 `kind=DURABLE|DELTA`、`seq`、`type`、`payloadJson`）→ `PUBLISH aicollab:agent:run:{runId}:live {entryId}`。
- deltas 不落库、不占 seq（与现状 MODEL_CONTENT 一致）；`text` 为自包含累计快照（旧帧可丢弃）；`final=true` 表示该次模型调用流结束。
- 批量上限：events ≤100/批、deltas ≤50/批；超出 400。

### 3.8 SSE 出口（跨实例，前端契约不变）

路径与协议不变：`GET /api/v1/projects/{projectId}/agent/runs/{runId}/events`，游标 = max(`?afterSequence`, `Last-Event-ID`)，权限校验（requireMember + 可见性）不变。

处理序（对齐总方案 §7.4"先订阅再补发"）：

1. **登记本地订阅 → SUBSCRIBE** `aicollab:agent:run:{runId}:live`（Redis Pub/Sub）；
2. **XRANGE 补发**：按游标读 per-run Stream，`DURABLE` 事件按 `seq` 有序写出（SSE id=sequence_no，事件名=type），`DELTA` 帧仅对每个 `modelCallId` 补发**最新一帧**（最新快照语义，id 不参与游标）；
3. Stream key 不存在（未写入/已过期）→ **回退 DB 重放**（`agent_run_event` 按游标查询，现状 `events.list`）；deltas 不重放；
4. 实时转发：Pub/Sub 通知 → 增量 XRANGE（从上次已发 entryId 之后）→ **按 entryId 去重**（消除"订阅与补发交界"窗口）→ 写出；durable 事件成功写出后推进游标，终态事件关流；
5. 心跳 20s 不变；慢订阅者保护（专用发送线程、非阻塞唤醒）保留现状模型。

- run 结束（终态）时 `EXPIRE aicollab:agent:run:{runId} 3600`；期间无 TTL。
- 双实例：SSE 连 A、事件由 B 写（Python 回调 B）→ B XADD+PUBLISH → A 经 Pub/Sub 收到通知 → XRANGE 增量 → 客户端完整收到（E4 验证）。

## 4. 数据库

### 4.1 Java Flyway（V107 起，不改历史迁移）

| 版本 | 内容 |
|---|---|
| `V107__p4_agent_stream_dispatch.sql` | ① `agent_run_event` 加 `client_seq bigint NULL` + 部分唯一索引 `(run_id, client_seq) WHERE client_seq IS NOT NULL`；② `agent_run.status` CHECK 无需变更（11 值已齐，核对 V35/V61 后如缺补加）；③ 索引：`agent_run(status, claim_version)` 部分索引（QUEUED 补偿扫描用）；④ 无新表 |

### 4.2 worker 自研迁移（ai_runtime schema）

- **LangGraph checkpoint 表由 `AsyncPostgresSaver.setup()` 自建**（`checkpoints`/`checkpoint_blobs`/`checkpoint_writes`），连接 `search_path=ai_runtime`，属主 `ai_worker`。不纳入 checksum 锁定迁移清单（库管表随 langgraph 版本演化），在 README 登记表清单与版本对应关系。
- 复用 `AI_INDEX_DATABASE_URL`（同库同角色 ai_worker）；新增独立小连接池（min 0 / max 4），不复用 ai_index 池。
- checkpoint 内容红线：图状态只含消息文本、工具参数/结果 JSON、计数器、引用身份；**凭据（Lease/apiKey）不可进入**——Lease 已禁止序列化（lease.py:219-235），checkpoint 序列化遇 Lease 直接抛错即为防线，另有断言测试（§8.3）。

## 5. 状态机、恢复与竞态

### 5.1 图结构（Python）

```text
prepare → agent ⇄ tools → finalize
             └─（delegate_document_research 时）Send → research 子 Agent ×N(≤3) → 汇合回父图
```

- `prepare`：拉 context（消息裁剪、预算核算、`sessionBudget=EXHAUSTED` 时剥空工具列表——现状 AgentSessionBudgetPolicy 语义）；超输入预算时先做上下文摘要（AgentContextSummarizer 等价移植）。
- `agent`：LLM 绑定工具清单（含 MCP），流式产出 → deltas 上报（MODEL_CONTENT）；每轮 `MODEL_STARTED/MODEL_COMPLETED` 事件。
- `tools`：逐 tool_call 经 Java tool-invocations（并发上限 run=2 由 Java 配额兜底）；`search_project_knowledge` 在 Python 本地直调检索管线（visible 范围约束）；`delegate_document_research` 拦截转 Send；写工具 `PENDING_APPROVAL/PENDING_USER_INPUT` → `interrupt()`。
- `finalize`：产出最终消息、引用身份、usage 汇总。
- Checkpointer：`AsyncPostgresSaver`，`thread_id=runId`；子图命名空间由 LangGraph 管理。
- 循环护栏（等价移植）：无进展判定（AgentLoopGuard 判据）、收敛/强制收尾（AgentConvergencePolicy 语义）、steps/toolCalls/输入输出 token 上限（limits 下发）。参数超限 → run `FAILED`（error=AGENT_NO_PROGRESS 等，对齐现状错误码）。

### 5.2 run 生命周期（Java，`agent_run` 沿用）

```text
QUEUED → RUNNING(claim, epoch=claim_version, 租约 6min, 心跳 20s)
  → WAITING_FOR_APPROVAL → (approve/reject) → QUEUED(epoch+1) → RUNNING
  → WAITING_FOR_USER_INPUT → (用户回答) → QUEUED(epoch+1) → RUNNING
  → PAUSED → (resume) → QUEUED(epoch+1) → RUNNING
  → SUCCEEDED | FAILED | FAILED_RETRYABLE(→QUEUED) | CANCELED | BUDGET_EXCEEDED
```

- 跃迁合法性沿用 `AgentStateMachine`（含 `WAITING_FOR_APPROVAL→QUEUED`、`WAITING_FOR_USER_INPUT→QUEUED`、`RUNNING→QUEUED` 现有边，无新增跃迁）。
- 终态 `BUDGET_EXCEEDED`：会话预算 EXHAUSTED 且强制收尾仍超限 → Java 侧在 complete/工具调用校验中判定（现状语义保留）。

### 5.3 补偿扫描（崩溃恢复）

新 `AgentRunCompensationJob`（Redisson 锁 `aicollab:lock:agent-run-compensation`，默认 15s，可配）：

1. `status='QUEUED' AND updated_at < now()-60s` → 同 epoch 重派发（重复消息无害，claim 条件更新）。
2. `status='RUNNING' AND lease_expires_at < now()` → **`claim_version+1`、`status='QUEUED'`、`retry_count+1`** → 重派发；`retry_count ≥ 10` → `FAILED`（error=AGENT_RECOVERY_EXHAUSTED）。新 worker 从最新 checkpoint 续跑。
3. `status='FAILED_RETRYABLE' AND retry_after <= now()` → 回 QUEUED 重派发（原 epoch 语义由条件更新保证）。

- 租约过期不丢业务：checkpoint 在 ai_runtime，新 claim 后从最近 checkpoint 继续；`agent_tool_invocation` 幂等兜底"已执行未提交"（§5.7）。

### 5.4 审批 interrupt / resume

1. 写工具调用返回 `PENDING_APPROVAL` → Java 置 `WAITING_FOR_APPROVAL` → Python `interrupt()` → checkpoint 提交 → 上报 `complete(WAITING_APPROVAL_SUSPENDED)` → worker 释放消息（XACK）。
2. 用户 `POST .../approvals/{approvalId}/approve|reject`（现有端点）：行锁 + revision + nonce + `writeTool.revalidate` → **APPROVED：Java 执行写**（`writeTool.execute`，事务内）→ 提案结果写入 run 的 pendingResume（`proposalStatus=APPROVED` + 结果摘要）→ **run 置 `QUEUED`（epoch+1）+ XADD 派发**；REJECTED：只写 pendingResume → 同样重派发。审批事件（APPROVAL_APPROVED/REJECTED）Java 侧照常记录。
3. 新 worker claim → context 读 `pendingResume` → `Command(resume={status, result})` 从 checkpoint 续跑 → tools 节点返回审批结果 → 图继续。
4. 审批与 run 解耦不变：run 已终态仍可审批（现状 :452-464）；此时 run 不再重派发（状态机不允许），审批结果独立落库。
5. 审批过期（24h，现状 AgentApprovalService:249）：APPROVAL_EXPIRED 事件 + pendingResume 置过期 → 重派发一次让 Python 收尾（提案过期按拒绝语义进入图）。

### 5.5 取消 / 暂停

- 取消（对齐 P1 §10.2 casCancel 备注）：`QUEUED` → 直接 `CANCELED`；`RUNNING` → 仅置 `cancel_requested_at`（**保留租约与 epoch**），此后 tool-invocations/context 的新调用全拒（409/REJECTED），心跳响应 `cancelRequested=true` → Python 在下一个边界（节点完成/checkpoint）停止 → `complete(CANCELED)`；`WAITING_*` → `CANCELED`。`RUN_CANCELED` 事件 Java 侧记录。
- 暂停：`RUNNING` → `pause_requested` 信号（复用 cancel 通道的并列字段 `pauseRequested`，不入状态机）；Python 停止并 `complete(PAUSED)` → `RUNNING→PAUSED`（状态机 ✓）+ checkpoint 保留。恢复：`PAUSED→QUEUED`（epoch+1）重派发，从 checkpoint 续跑。除了纯续跑表达，当前还接受明确限定为同一目标内补充/聚焦且以续跑收尾的窄句式（例如“重点补上 K8s 部分，继续吧”）；新项目、新任务、询问或更宽的新要求仍须澄清，不静默创建运行。
- 取消与工具执行竞态：工具已在执行中（配额池内）→ 执行完成后照常落账本并返回，但 Python 已收到 cancelRequested 不会再发起下一轮；取消后新 invocation 一律拒绝。已建提案不受影响（解耦）。

### 5.6 子 Agent（文档调研）

- `delegate_document_research(objectives[])` 触发图内 `Send`，每个 objective 一个并行子 Agent 节点，**默认上限 3**（`limits.maxChildren`，超限截断并记录）。
- 子 Agent 工具集：只读集合 + `search_project_knowledge`；经同一 Java tool-invocations 端点，配额（用户/run）天然生效。`invocationId` 加子 Agent 命名空间前缀（`sub:{i}:{toolCallId}`）避免与父图冲突。
- **不再创建 depth=1 child agent_run 行**、不再写 `agent_delegation_ledger`（停用）；`children_used` 保持 0。时间线用 `DELEGATION_REQUESTED`（payload 含 objectives）与 `DELEGATION_COMPLETED/FAILED`（payload 含子结果摘要/失败原因）事件维持前端展示。
- 深度约束：根 run 非 scheduled 才允许委派（现状 AgentToolRegistry:195-196 判据随迁 Python，context 的 `scenario`/`scheduled` 字段承载）。

### 5.7 幂等与"工具已执行、checkpoint 未提交"恢复

- **invocationId 确定性**：优先取 checkpoint 内 AI message 的 `tool_call.id`（provider 生成、随 checkpoint 持久，恢复后不变）；provider 无 id 时取 `sha256(runId|turnSequence|ordinal|toolName|canonicalArgumentsJson)`。`turnSequence/ordinal` 由 checkpoint 状态携带（图状态计数器），恢复后重算结果一致。
- 恢复路径：kill 后新 worker 从 checkpoint 续跑 → tools 节点重发**相同 invocationId** → Java 命中账本 → 返回已存结果 `executed:false` → 业务写不重复执行（E3 断言工具重复执行次数=0：以 `agent_tool_invocation` 中 status 完成态且非 UNKNOWN 的执行计数为准）。
- 写工具幂等：`proposeOrRevise` 已有 idempotencyKey/content-hash 幂等（AgentApprovalService:249 附近），同 invocation 重发返回同一 proposalId。
- **结果未知处理**：Java 端点内部执行异常（事务回滚）→ 账本记 `UNKNOWN` → 返回 `{status:"UNKNOWN", error}` → Python 按"结果未知"处理：不得当作已验证事实进入上下文，重试同 invocationId 一次，仍 UNKNOWN → 终止该工具并把失败语义交给模型（对齐 AGENTS.md §6"失败要可区分"红线）。

### 5.8 旧 epoch 回调与重复派发矩阵

| 场景 | 行为 |
|---|---|
| 旧 epoch heartbeat/tool-invocations/events/complete/fail | 409 `AGENT_RUN_EPOCH_STALE`；Python 收到后放弃该 run 的一切后续回调并 XACK |
| 重复派发（同 epoch 消息重复消费） | claim 条件更新只成功一次；失败者 XACK 丢弃 |
| 补偿扫描与新 worker 并发 | 条件更新 + epoch 单调递增保证至多一个有效租约 |
| 取消与审批竞争 | 取消 WAITING_FOR_APPROVAL 直接置 CANCELED（现状 requestCancel 语义）→ 审批被 `requireExecutableRun` 拒（AGENT_RUN_CANCELED），不产生 resume 派发；审批先落 → 写已执行 + run 已 QUEUED(epoch+1)，取消按 QUEUED 分支直接 CANCELED（写不回滚，审批解耦语义与现状一致） |
| 取消与 complete 竞争 | complete 的终态 CAS（`status='RUNNING' AND claim_version AND lease_owner`）与 cancel 的 CANCELED CAS 互斥，至多一个生效；后到者按条件更新失败/幂等返回处理 |

## 6. 切换方案（一次性，不留开关）

1. 部署前置：worker `/readyz` 通过（含 ai_runtime checkpoint 表就绪）；Java 含新端点与 scope；`.env` 无新增必填项（`AI_RUNTIME` 复用 `AI_INDEX_DATABASE_URL`）。
2. 代码合入即切换：run 创建路径改 XADD 派发；旧推理入口与轮询 Job 在同版本删除（§7），无回落、无 shadow。
3. 冒烟清单：正常问答 run（事件流 token→终态）、写工具审批 interrupt→approve→resume、拒绝 resume、取消（RUNNING 与 QUEUED 两态）、暂停/恢复、崩溃恢复（kill 后续跑）、子 Agent 调研、MCP 工具、预算超限收尾。
4. 回滚：整体回退到 P3 基线提交（无不可逆数据变更；checkpoint 表残留无害）。

## 7. P4 删除清单（Java）

**推理循环（§11 P4 部分）**
- `NativeToolCallingExecutor`、`LegacyReadOnlyAgentExecutor`、`RoutingAgentModelExecutor`、`AgentRuntimeCoordinator` 推理编排（advance 及模型出站/结算/收敛/软阈值/证据兜底）、`AgentModelMessageComposer`、`AgentContextSummarizer`（模型调用本体；裁剪规则等价移植 Python）、`AgentConvergencePolicy`、`AgentLoopGuard`、`AgentLeaseRenewer`、`AgentContextBudget` 模型面。
- `AgentToolCallExecutor` 拆解：模型轮次编排删除；工具执行核心（注册表解析、配额、Sanitizer、审批分支、落账本）迁入新 `AgentToolInvocationService` 供内部端点使用。

**派发与恢复旧路径**
- `AgentRuntimeJob`（tick 轮询）、`AgentWorker`（单 run 执行编排）、`AgentRecoveryJob`、`AgentImmediateWakeListener`、`AgentWorkerConcurrencyManager`、委派唤醒（`AgentDelegationWakeEvent`）。
- `AgentDelegationRecorder` 新写入点停用（账本类保留到 P7 删表）。

**令牌与提示词面**
- `RemotePromptCatalog` 中 `scenario.*`/`decide.*` 预取项与 `PromptKeys` 对应项（`knowledge.*` 已在 P3 删）；worker prompts 资产为唯一来源。
- `InternalTokenIssuer.issueQueryPlanToken` 等不变；新增 agentRun 签发。

**grep 断言（对齐 P3 §7 风格）**：`src/main` 不再出现 `NativeToolCallingExecutor`、`AgentRuntimeCoordinator.advance`、`AgentLeaseRenewer`、`AgentImmediateWakeListener`、`LegacyReadOnlyAgentExecutor`、`AgentConvergencePolicy`、`AgentLoopGuard`。

## 8. 验收（P4 门）

### 8.1 集成测试矩阵（对应总方案 §14 用例 2/3/4/5）

| # | 用例 | 断言 |
|---|---|---|
| 1 | 并发认领 | 20 线程并发 claim 同一 run，仅 1 个 200，其余 409 |
| 2 | 旧 epoch fencing | 旧 epoch 的 heartbeat/tool-invocations/events/complete 全部 409，且不产生任何写副作用 |
| 3 | 补偿扫描 | RUNNING 租约过期 → epoch+1 重派发；QUEUED 超时重派发；retry_count 超限 → FAILED；双扫描器并发同一 run 只推进一次 |
| 4 | invocationId 幂等 | 同一 invocationId 重复调用只执行一次（executed=false），写工具返回同一 proposalId |
| 5 | 写审批 interrupt/resume | PENDING_APPROVAL → run WAITING_FOR_APPROVAL + interrupt 挂起 → approve 执行写 → epoch+1 重派发 → Command(resume) 续跑至 SUCCEEDED；reject 同理；审批与取消竞态至多一个终态 |
| 6 | 取消 | RUNNING 中取消 → 心跳带 cancelRequested → complete(CANCELED)；取消后工具调用被拒 |
| 7 | 崩溃恢复（checkpoint） | 工具执行前/中/后三点 kill worker，均从 checkpoint 续跑，工具重复执行 0 次 |
| 8 | 子 Agent | Send 并行 ≤3、工具走 Java、配额不超限、DELEGATION 事件齐 |
| 9 | 事件去重与 SSE | (runId, client_seq) 去重；订阅与补发交界不漏不重（含 deltas）；Stream 过期 DB 重放；跨实例（A 订阅 B 写）完整 |
| 10 | 凭据红线 | checkpoint 无凭据（序列化断言）；租借purpose=AGENT 越权项目 403；日志无密钥 |
| 11 | 配额 | run 并发 2 生效于 tool-invocations；全站 16/用户 4 不超 |

### 8.2 压测（总方案 §15，产出 `docs/benchmark/2026-11-28-ai-service-split/`）

| 编号 | 场景 | 指标（只写实测值） |
|---|---|---|
| **E3** | 真实栈（Java+worker+PG+Redis）Agent run 中 kill worker × 20，覆盖工具执行前/中/后 | 恢复耗时 P50/P99（kill → 新 worker 从 checkpoint 恢复并产出下一事件）、工具重复执行次数（账本口径）、最终成功率 |
| **E4** | 100 SSE 客户端连实例 A，事件由实例 B 写入（Python 回调 B），随机断线重连（Last-Event-ID） | 丢失数、重复数、增量端到端延迟 P99 |
| **E9**（P3 门补测） | 知识问答首 token 延迟：现中继链路 TTFT P50/P99，与迁移前（P2 基线 Java 生成路径）同环境对比 | TTFT P50/P99 |

- E3/E4 隔离栈沿用 target/e2-env 模式（独立端口、一次性密钥），租约/补偿间隔用测试配置缩短（如租约 20s、补偿 5s），生产默认不变，报告如实记录配置。
- E9 对比口径：迁移前路径在 `ai-service-split` 的 P3 前基线提交（`ed8a0218`）以 worktree 方式构建运行，同库同模型同题集；若该基线不可运行，如实记录偏差并只报告当前绝对值（不虚构对比数字）。

### 8.3 其他

- 后端 `mvnw verify`、worker 全量 pytest、前端 `lint/typecheck/test/build` 全绿；`test_forbidden_dependencies.py` 白名单不放宽（langgraph 入依赖需同步核对禁用清单，langgraph 及其 postgres saver 不含 alembic/sqlalchemy）。
- 前端零改动断言：`ai-collab-frontend/src/modules/agent/` 在 P4 提交中 diff 为空（事件流契约不变）。

## 9. 设计取舍与修订记录

### 9.1 对上位设计的实现化修订（意图不变）

| # | 上位设计原文 | P4 实现化 | 理由 |
|---|---|---|---|
| R-1 | §7.4"Java 按 (runId, seq) 去重" | 去重键实现为 `agent_run_event.client_seq`（Python checkpoint 稳定序），`sequence_no` 仍由 Java 单点原子分配；Java/Python 事件共用同一序空间 | Java 自产事件（审批/取消/终态）与 Python 事件并发分配同一计数器会产生合法冲突；单点分配 + client_seq 去重同时满足"恢复重跑不重复"与"前端 sequence 契约不变" |
| R-2 | §4.1 scope 示例 `agent:run:{runId}` / P1 `task:{taskId}` | 采用 `agent:run:{runId}`（不走 `task:{runId}`） | run 不是 ai_job 行；避免 task scope 语义混载 agent_run 的 rid/ep 校验 |
| R-3 | §7.2"心跳 2min" | worker 心跳 20s（框架现成节奏），租约 6min 不变 | 复用 stream 框架统一心跳；更密的心跳只会更早发现失联，无正确性影响 |
| R-4 | §7.1"委派账本停用" | 子 Agent 完全图内化，child run 行不再创建 | 总方案明示图内 Send；保留 child run 需要跨 run 租约/恢复编排，与图内并行语义冲突 |
| R-5 | §7.3"用户审批后……再 XADD AGENT_RESUME" | resume 复用同一 `AGENT_RUN` taskType（不含独立 AGENT_RESUME 消息类型） | resume 本质是"回到 QUEUED 再派发"，claim 条件更新与 epoch 已承载全部 fencing；独立消息类型徒增分支 |
| R-6 | §7.4 deltas 全部 XADD | deltas 只进 per-run Stream（MAXLEN 2000 + 终态 EXPIRE 1h），不落库 | 与现状 MODEL_CONTENT"最新快照、断线不重放"语义一致；落库会引入无 seq 事件的存储歧义 |
| R-7 | §7.1"PostgresSaver（ai_runtime）" | `AsyncPostgresSaver.setup()` 自建表，search_path=ai_runtime，不纳入 checksum 迁移清单 | 库管表 DDL 随 langgraph 版本演化；checksum 锁定反而制造升级障碍，README 登记替代 |

### 9.2 P4-R1（实现期修订，随实现追加）

（预留）

## 10. 决议记录

- **P4-D1（2026-11-28，用户授权范围）**：常规设计取舍依据总方案与代码事实自行决定并记录；仅"确实需要用户裁决或授权的事项"暂停对应步骤。本契约按此编制，§9.1 七项均为实现化修订而非方向变更，不再单独请示。
