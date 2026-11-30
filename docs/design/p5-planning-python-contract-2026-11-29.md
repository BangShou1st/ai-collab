# P5 任务规划迁 Python：Java 控制面 ↔ Python 推理面契约（FROZEN v1）

> **状态**：FROZEN v1（2026-11-29 编制并冻结；常规设计取舍由实现方依据上位设计与代码事实决定并记录在 §12，需要用户裁决的事项单独暂停）
> **日期**：2026-11-29
> **上位设计**：[ai-service-split-and-redis-2026-11-25.md](ai-service-split-and-redis-2026-11-25.md) §4、§6、§8、§11、§13、§14
> **沿用契约**：[p1-ai-kernel-contract-2026-11-26.md](p1-ai-kernel-contract-2026-11-26.md)（Ed25519 短令牌、凭据租借、用量回报、Stream 消费）、[p2-rag-contract-2026-11-27.md](p2-rag-contract-2026-11-27.md) §4.4（检索语义）、[p3-qa-contract-2026-11-28.md](p3-qa-contract-2026-11-28.md)（worker 本地检索）、[p4-agent-contract-2026-11-28.md](p4-agent-contract-2026-11-28.md)（长任务 transport 与幂等回调）
> **代码基线**：`dev @ 93be4eb3`（P4 已交付），Flyway 头 `V108`，P5 Java 迁移为 `V109`。
> **本文与上位设计冲突时以上位设计为准**；实现化修订集中在 §12。

---

## 0. P5 范围

| 做 | 不做 |
|---|---|
| 骨架生成、按批细节生成、局部修复、反思全部迁 Python；提示词、模型调用、批处理与检索编排在 worker | 不改变前端 API、轮询协议、按钮与状态标签 |
| Java 创建 attempt，事务提交后经 Redis Stream 派发 `PLAN_GENERATE` | 不再保留 Java 进程内规划生成 / 修复 / 反思的运行时回退 |
| Java 保留权限、attempt/版本状态、Schema 与业务规则终检、人工编辑、确认落库 | 不新增规划写表路径；Python 不确认、不写业务表 |
| worker 用 Java 下发的可见文档范围执行本地检索，沿用 `seedEvidence` 契约 | 不让 Python 自行扩大文档范围，不接受模型编造的来源 |
| 旧 attempt / 已取消 attempt / 越界 epoch 在回调时拒收；重复派发、回调与确认幂等 | 不保证"重复模型推理不产生模型费用"；保证的是业务副作用至多一次 |

## 1. 现状盘点（只读结论，行号为 `93be4eb3`）

| # | 事实 | 证据 |
|---|---|---|
| 1 | `TaskPlanGenerationOrchestrator` 在 Java 内完成骨架、分批细节、修复、反思，约 1800 行；模型调用经 `TaskPlanModelClient`，工具经 `PlanningToolLoop` | `planning/application/TaskPlanGenerationOrchestrator.java` |
| 2 | `TaskPlanPartialRepairService` 在 Java 内构造修复范围、调用模型、解析 patch、应用 patch；`repair_job_json` 保存恢复意图 | `planning/application/TaskPlanPartialRepairService.java` |
| 3 | `TaskPlanConfirmationService` 已有事务、幂等键、请求哈希、唯一约束、落地副作用与重放响应 | `planning/application/TaskPlanConfirmationService.java` |
| 4 | `ai_task_plan` 已用 `generation_seq + active_attempt_id` 做身份；版本表不可变；attempt 已有 `reward/status/repair_count/cancel_requested/diagnostics_json` | Flyway `V5`、`V53`、`V55`、`V84` |
| 5 | 规划上下文由 Java 组装：项目事实、成员、已有任务/里程碑、项目记忆、`S1..S12` 来源；检索当前经 Java 门面转 worker | `TaskPlanContextAssembler`、`ProjectKnowledgeRetrieval` |
| 6 | 四个只读规划工具已有权限校验、有界查询和 `PlanningToolResultSanitizer` | `planning/infrastructure/tool/**`、`PlanningToolResultSanitizer` |
| 7 | Agent 入口 `start_task_plan` 会核验 `seedEvidence` 后交给规划命令服务；`seedEvidence` 上限 20，规划来源上限 12 | `AgentPlanningOperationService`、`TaskPlanCommandService`、`EvidenceVerificationService` |
| 8 | Redis Stream 消费框架、claim/heartbeat/result/fail、XAUTOCLAIM、补偿、凭据租借和用量回报已由 P1/P4 提供 | `tasks/stream.py`、`clients/java_internal.py`、`AgentRunTransport` |
| 9 | 前端规划轮询只依赖 plan/version/events 路径和状态字段，不需要感知 attempt 调度实现 | `ai-collab-frontend/src/modules/planning/**` |

## 2. 职责划分

| 能力 | P5 归属 |
|---|---|
| 权限、项目成员、文档 ACL、可见文档计算 | **Java** |
| attempt 创建、`active_attempt_id + generation_seq`、租约/epoch、取消、补偿 | **Java** |
| 版本写入、Schema/业务规则终检、问题落库、人工编辑/恢复、确认落库 | **Java** |
| 提示词、模型调用、骨架、分批细节、patch 修复、反思 | **Python** |
| 知识检索编排 | **Python**，输入只使用 Java 下发的可见文档范围 + 已核验种子证据 |
| 只读项目事实工具 | **Java 执行**；Python 编排调用，权限、范围、清洗语义不变 |
| 用量上报 | Python 模型内核沿用 P1；租借 `purpose=PLANNING/EMBEDDING/RERANK` |

## 3. 令牌、消息与路径

### 3.1 短令牌

- scope：`plan:attempt:{attemptId}`。
- claims：`uid`、`pid`、`plid`（planId）、`aid`（attemptId）、`ep`（attempt claim epoch）、`purp=["PLANNING","EMBEDDING","RERANK"]`。
- 另带 `credentials:lease usage:report`，沿用 P1；TTL ≤ 300s。
- 路径必须同时绑定 `plid` 与 `aid`；任一不匹配即 401。

### 3.2 Redis Stream

复用 `aicollab:ai:tasks`、消费组 `ai-worker`、`MAXLEN ~10000`：

```text
taskType = PLAN_GENERATE
taskId   = attemptId
epoch    = ai_task_plan_attempt.claim_epoch
token    = plan:attempt:{attemptId} 短令牌
```

Java 在创建/推进 attempt 的业务事务 **AFTER_COMMIT** 后 XADD；XADD 失败由补偿扫描重派。消息只是通知，状态以 Java 数据库为准。

### 3.3 内部路径

```text
POST /internal/ai/plans/{planId}/attempts/{attemptId}/claim
POST /internal/ai/plans/{planId}/attempts/{attemptId}/heartbeat
GET  /internal/ai/plans/{planId}/attempts/{attemptId}/context
POST /internal/ai/plans/{planId}/attempts/{attemptId}/progress
POST /internal/ai/plans/{planId}/attempts/{attemptId}/skeleton
POST /internal/ai/plans/{planId}/attempts/{attemptId}/tool-invocations
POST /internal/ai/plans/{planId}/attempts/{attemptId}/result
POST /internal/ai/plans/{planId}/attempts/{attemptId}/fail
```

全部要求 §3.1 scope 与路径绑定；未登记路径默认 401。

`skeleton` 是 P5 实现化补充的回调：`FULL_GENERATION` 在骨架完成、细节生成开始前，由
Python 提交仅含身份字段的骨架。Java 先按 `AI_SKELETON` 校验并落版本，再返回
`{status:"SUCCESS", skeletonVersionId}`；重复回调返回同一版本。这样细节阶段失败时
`latest_version_id` 仍指向可重试的骨架，而不是要求 worker 在失败前再次提交完整结果。

## 4. attempt 与租约

### 4.1 模式

| mode | Java 创建时机 | plan 初始状态 | stage |
|---|---|---|---|
| `FULL_GENERATION` | `create` / `regenerate` | `SKELETON_GENERATING` | `SKELETON` |
| `RETRY_DETAIL` | `retry-detail` | `DETAIL_GENERATING` | `DETAIL` |
| `PARTIAL_REPAIR` | `partial-regenerate` | `REPAIRING` | `REPAIR` |

- `FULL_GENERATION` 与 `RETRY_DETAIL` 一次 attempt 内完成 Python 的骨架/细节/反思/修复；Java 不再为每个阶段各建 attempt。
- `PARTIAL_REPAIR` 只接受受限 patch，由 Java 套用到发起时的最新版本。
- 所有新 attempt 写 `execution_mode='PYTHON'`、`claim_epoch=0`。

### 4.2 认领/心跳

- claim 条件更新：`attempt.status='QUEUED' AND attempt.claim_epoch=:ep`，且 `plan.active_attempt_id=:attemptId AND plan.generation_seq=attempt.generation_seq AND plan.status` 为生成态、`attempt.cancel_requested=false`。
- 成功：attempt `RUNNING`、`lease_owner=workerId`、`lease_expires_at=now()+3min`；返回新令牌。
- heartbeat：`status='RUNNING' AND lease_owner=:workerId AND claim_epoch=:ep AND lease_expires_at>now()`；续租并返回 `cancelRequested`。身份不符返回 409。
- 生产默认租约 3 分钟、worker 心跳 20 秒；隔离验收可缩短，报告须注明。

### 4.3 进度与状态

`progress` 请求：

```json
{"epoch":0,"workerId":"host-pid","stage":"SKELETON|DETAIL|REFLECT|REPAIR",
 "completed":1,"total":4,"message":"safe short text"}
```

Java 将进度写入 `attempt.progress_json`，并按允许的阶段推进 plan 状态：

- 首次 `DETAIL` → `DETAIL_GENERATING`；
- 首次 `REFLECT` → `REFLECTING`；
- 首次 `REPAIR` → `REPAIRING`；
- 不改变 attempt 身份、不写版本、不结束租约。

`message` 仅允许稳定短文案，不回显模型正文、文档正文或密钥。

## 5. 上下文

`GET context`（只读、幂等、无检索副作用）：

```json
{
  "schemaVersion": 1,
  "planId": "uuid", "attemptId": "uuid", "projectId": "uuid", "userId": "uuid",
  "mode": "FULL_GENERATION|RETRY_DETAIL|PARTIAL_REPAIR",
  "title": "...", "goal": "...", "constraints": "...",
  "planStartDate": "YYYY-MM-DD", "planDueDate": "YYYY-MM-DD", "maxTaskCount": 10,
  "selectedDocumentIds": ["uuid"],
  "visibleDocumentIds": ["uuid"],
  "seedSources": [
    {"ref":"S1","documentId":"uuid","chunkNo":0,"contentHash":"64hex",
     "bodySnapshotId":"uuid|null","filename":"...","heading":"...|null",
     "similarity":0.9,"excerpt":"..."}
  ],
  "project": {"name":"...","description":"...","startDate":"...","dueDate":"..."},
  "members": [{"userId":"uuid","displayName":"...","role":"..."}],
  "existingMilestones": [{"name":"...","targetDate":"...","status":"..."}],
  "existingTasks": [{"title":"...","status":"...","dueDate":"..."}],
  "projectMemories": ["..."] | [],
  "baseVersion": {"versionId":"uuid","versionNo":2,"draft":{...}} | null,
  "repairScope": {
    "targetTempKeys":["t1"],
    "allowedFields":{"t1":["description","sourceRefs"]},
    "lockedFields":["tempId","title","objective","sortOrder"]
  } | null,
  "issues": [{"code":"...","severity":"HARD|SOFT","targetType":"...",
              "targetTempKey":"...|null","field":"...|null","suggestion":"..."}],
  "tools": [{"name":"query_project_tasks","description":"...","parametersSchema":{...}}],
  "limits": {"maxSources":12,"sourceCodepointBudget":16000,
             "maxDetailBatchSize":4,"maxToolCalls":6,"deadlineMs":300000},
  "timeContext": "北京时间行"
}
```

- `visibleDocumentIds` 由 Java 按当前用户/项目 ACL 计算，空集合表示无可见文档，**不等于全项目**。
- `seedSources` 是 Java 按 `seedEvidence` 重新核验后的权威来源，编号从 `S1` 开始；Agent 入口的 `seedEvidence` 契约不变（documentId + chunkNo + contentHash，可选 bodySnapshotId/similarity/origin）。
- `retry-detail` 的 `baseVersion` 指向调用时最新的 `AI_SKELETON` 版本。
- `partial-repair` 的 `baseVersion` 与 `repairScope` 在 Java 创建 attempt 时冻结进 `attempt.input_json`；结果回调若发现 base 已不再是 plan 的最新版本，返回 409/422，不覆盖人工编辑。

## 6. 只读工具

沿用四个工具及其 Java 执行语义：

| 工具 | 执行位置 | 说明 |
|---|---|---|
| `query_project_tasks` | Java | `TaskApplicationService` 查询口径，成员校验，最多 50 条 |
| `get_member_workload` | Java | `WorkVisualizationService`，估算工时口径 |
| `get_project_milestones` | Java | `MilestoneApplicationService`，最多 50 条 |
| `search_project_knowledge` | Python | 本地 `KnowledgeSearchPipeline`，输入只取 context 的可见文档范围 |

Java 工具调用请求：

```json
{"epoch":0,"workerId":"...","toolName":"query_project_tasks","arguments":{}}
```

响应：

```json
{"status":"OK|FAILED","result":{...},"error":{"code":"..."} | null}
```

- 只允许上表中的三个 Java 工具；`search_project_knowledge` 由 Python 本地执行后自行进入工具结果，不经 Java 工具端点。
- Java 结果经 `PlanningToolResultSanitizer` 清洗后才返回；Python 对本地检索结果执行同等字段脱敏、字符串/数组截断与总量上限。
- 工具调用记录写入 `attempt.diagnostics_json`（kind=`TOOL_CALL`），不含文档全文、密钥或内部异常。

## 7. 结果与失败

### 7.1 全量 / 细节重试结果

```json
{
  "schemaVersion": 1, "mode": "FULL_GENERATION|RETRY_DETAIL",
  "skeleton": {"summary":"...","assumptions":[],"risks":[],
               "milestones":[...],"tasks":[...]},
  "draft": {"summary":"...","assumptions":[],"risks":[],
            "milestones":[...],"tasks":[...],"sources":[...]},
  "sources": [{"ref":"S1","documentId":"uuid","chunkNo":0,"contentHash":"64hex",
               "bodySnapshotId":"uuid|null","filename":"...","heading":"...",
               "similarity":0.9,"excerpt":"..."}],
  "issues": [{"severity":"HARD|SOFT","targetType":"MILESTONE|TASK|PLAN",
              "targetTempKey":"...|null","field":"...|null","suggestion":"..."}],
  "metrics": {"provider":"openai-compatible","model":"...","latencyMs":123,
              "promptTokens":100,"completionTokens":200},
  "diagnostics": {"stages":["SKELETON","DETAIL","REFLECT"],"toolCalls":0}
}
```

- `skeleton` 只允许身份字段；`draft` 为合并后的完整草稿。
- `FULL_GENERATION` 的 `skeleton` 允许先经 `/skeleton` 提前落库；此时最终 `/result`
  只要求 `draft`，Java 会校验最终草稿保留该骨架的任务/里程碑身份、标题、目标与排序。
  若未提前回调 `/skeleton`，`/result` 仍可携带 `skeleton` 并在同一事务内补写两个版本。
- 提前落库的 `AI_SKELETON` 使细节失败后可进入 `DETAIL_GENERATION_FAILED` 并沿用同一
  任务身份执行 `RETRY_DETAIL`；重复 `/skeleton` 与重复 `/result` 均不产生第二份版本。
- Java 以数据库中的文档正文重新核验 `sources`（项目、READY、可读、documentId/chunkNo/contentHash/bodySnapshotId 全匹配），把来源正文、文件名、标题、哈希替换为权威值；最多 12 条，`excerpt` 总码点受预算约束。
- Java 重跑 `AI_SKELETON` / `COMPLETE` 校验、规范化和数据范围规则；任何 HARD 问题 → HTTP 422，不写版本。
- 通过后全量生成在同一事务内写 `AI_SKELETON` 与 `AI_COMPLETE` 两个版本，最后 attempt `SUCCESS`；细节重试校验 `baseVersion` 身份保持后只写 `AI_COMPLETE`。
- `issues` 仅作诊断/前端展示与后续修复输入，不改变 Java 的 HARD 判定权威。

### 7.2 局部重生成结果

```json
{
  "schemaVersion": 1, "mode": "PARTIAL_REPAIR",
  "patch": {"milestonePatches":[...],"taskPatches":[...]},
  "sources": [...],
  "metrics": {...},
  "diagnostics": {...}
}
```

- Java 重新读取 `input_json` 中冻结的 baseVersionId/expectedVersionNo/RepairScope，并锁定 plan。
- 若 baseVersionId 不等于当前 `latest_version_id` 或 expectedVersionNo 不等于当前 `latest_version_no`，返回 409，不覆盖人工编辑。
- Java 在最新版本草稿上套用 patch；未选中字段、未选中实体、`assigneeId`、标题/目标/排序等始终保留。patch 目标或字段越界 → 422。
- 通过后写 `AI_PARTIAL_REPAIR` 版本、恢复/设置最终状态、attempt `SUCCESS`。

### 7.3 失败

```json
{"epoch":0,"workerId":"...","errorCode":"SCHEMA_VIOLATION","retryable":false,
 "stage":"SKELETON|DETAIL|REFLECT|REPAIR"}
```

- `FULL_GENERATION` 失败：若已有骨架版本且失败发生在细节/反思阶段，plan=`DETAIL_GENERATION_FAILED`（可重试细节）；否则 plan=`FAILED`（可重新生成）。
- `RETRY_DETAIL` 失败：plan=`DETAIL_GENERATION_FAILED`。
- `PARTIAL_REPAIR` 失败：恢复 `repair_previous_status`（默认 READY/READY_WITH_ISSUES），清空 active attempt。
- attempt `FAILED`；错误码/摘要经限长与脱敏，不含模型正文、文档正文、令牌或密钥。
- 取消与 epoch 过期优先于失败：已取消 attempt 的 fail 幂等返回 200/409，不复活 plan。

## 8. fencing 与幂等

### 8.1 回调门禁

所有回调按以下顺序校验（同一读/写事务或条件更新）：

1. 令牌 scope / plid / aid；
2. attempt 属于路径 plan；
3. `attempt.claim_epoch == token.ep`（heartbeat/result 请求体 epoch 也必须一致）；
4. `plan.active_attempt_id == attemptId`；
5. `plan.generation_seq == attempt.generation_seq`；
6. attempt 未取消/未丢弃；plan 仍处于该模式的生成态；
7. result 额外校验 baseVersion / plan status / 租约；
8. progress/tool-invocation/heartbeat 额外校验租约未过期。

失败返回 409（身份/取消/租约）或 422（Schema/业务规则/来源），响应只给稳定错误码。

### 8.2 重复请求

- 重复 claim：只有首个条件更新成功；其余 409 并 XACK 丢弃。
- 重复进度/工具调用：可重复执行，进度覆盖为最新；工具只读，无业务写副作用。
- 重复 result：attempt 已 `SUCCESS` 时返回同一 versionId / status，200，不再写版本。
- result 传输失败后 worker 重试：`attempt.result_hash`（payload canonical JSON 的 SHA-256）若已存在且未成功，可继续处理；成功后按 8.2 返回。
- 重复确认：沿用 `ai_task_plan_confirmation(project_id,idempotency_key)` 唯一约束与 request hash；同键同请求重放同一响应，同键不同请求 409。

### 8.3 补偿扫描

新增 `PlanningAttemptCompensationJob`（Redisson 锁 `aicollab:lock:planning-attempt-compensation`）：

1. `QUEUED` 超过 60 秒 → 同 epoch 重派发；
2. `RUNNING` 且租约过期 → `claim_epoch+1`、状态回 `QUEUED`、清 lease，重派发；旧 epoch 的所有回调被拒；
3. 超过重试上限（5 次）→ attempt `FAILED`，按 §7.3 收口 plan。

## 9. 数据库

Java Flyway `V109__p5_planning_python_dispatch.sql`：

- `ai_task_plan_attempt` 增：`execution_mode`、`claim_epoch`、`lease_owner`、`lease_expires_at`、`progress_json`、`input_json`、`result_hash`；
- 增 RUNNING 租约扫描索引；
- **一次性收口**：把迁移前仍 `QUEUED/RUNNING` 的 Java 时代 attempt 标为 `DISCARDED`、`cancel_requested=true`；对应 plan 的 `generation_seq+1`、清 `active_attempt_id`，按原状态置为可重试的 `DETAIL_GENERATION_FAILED` / `FAILED` / 原 READY 状态，错误码 `PLANNING_LEGACY_ATTEMPT_SETTLED`。旧实例此后任何迟到结果都会因子代身份不匹配被拒。
- 不改历史迁移；不删除 attempt/version/confirmation 表。

Worker 无新增业务表；检索使用现有 `ai_index` schema。

## 10. 切换与回滚

1. 先部署 P5 Java（迁移 V109 会收口旧 attempt；新请求只派发 Stream，不再走 Java 生成）。
2. 部署 P5 worker（注册 `PLAN_GENERATE` 与 transport）。
3. 若 worker 未就绪：Java 创建 attempt 后 XADD 仍成功，消息留在 Stream；worker 上线后按 claim 条件领取；补偿扫描在 60 秒后重派。
4. 若需回滚 Java：迁移只增列、不回退数据；旧 Java 代码仍可读 attempt/version。已收口的旧 attempt 需用户手工重试/重新生成，不自动恢复。
5. 前端无改动；轮询期间 plan 状态按 progress 推进，终态仍为 READY/READY_WITH_ISSUES/DETAIL_GENERATION_FAILED/FAILED/CANCELED/CONFIRMED。

## 11. 验收门

必须全部通过：

1. 全量生成（mock 模型 + 真实 Java/Redis/worker）→ `READY`，两个版本（AI_SKELETON/AI_COMPLETE）。
2. 细节重试：首次细节失败保留骨架，重试成功且 task 身份不漂移。
3. 局部重生成：只改选中字段；未选字段与人工编辑不变。
4. Agent `seedEvidence`：Agent 启动规划后来源可追溯，S 编号与种子内容一致。
5. 人工编辑后确认：版本/状态/副作用正确。
6. 重复确认：同幂等键返回同一响应，不重复创建 milestone/task/dependency。
7. 取消：queued/running 均收口 CANCELED；迟到回调 409。
8. 旧 attempt 迟到回调 409；重复派发只执行一次。
9. Worker 重启 / 租约过期：新 epoch 接管，旧回调拒收。
10. 跨项目权限隔离：内部令牌/路径/工具/来源均不能越项目。
11. 前端页面（bsk）用正常入口完成创建、轮询、编辑、重试/局部修复、确认。

## 12. 实现化取舍与修订记录

- **R-1（attempt 粒度）**：上位设计写"骨架 → 分批细节 → 修复 → 反思"但未规定每阶段 attempt。P5 采用每个用户操作一条 attempt，阶段通过 progress 表达；Java 仍负责版本与最终身份。这样取消、租约与重复派发只有一个 fencing 主语，避免阶段切换产生多个 active_attempt。
- **R-2（版本数量）**：全量生成仍写 `AI_SKELETON` + `AI_COMPLETE` 两个版本，以保留细节重试基线与前端版本历史；细节重试只写 `AI_COMPLETE`。
- **R-3（局部重生成）**：模型只返回受限 patch；Java 在最新版本上套用并做 scope 校验。即使模型返回整份草稿也不接受，以避免未选中内容被覆盖。
- **R-4（来源核验）**：Python 本地检索来源必须回传 `documentId/chunkNo/contentHash`，由 Java `EvidenceVerificationService` 重新核验；Java 不接受模型直接编造的 `sources`。
- **R-5（搜索工具位置）**：总方案要求检索在 Python；P5 将 `search_project_knowledge` 放在 worker 本地执行（受 `visibleDocumentIds` 限制），其余三个规划工具仍由 Java 执行以复用权限与数据口径。
- **R-6（旧 attempt 收口）**：迁移时直接收口 Java 时代未完成 attempt，并递增 plan generation_seq 作为 fencing；用户通过既有的重试细节 / 重新生成入口恢复，不做隐式重放。
- **R-7（租约）**：worker 现成心跳节奏是 20 秒；规划单次模型批次可能较长，生产默认租约取 3 分钟并在每次心跳续租；验收栈可缩短并如实记录。
- **R-8（骨架提前落库）**：`FULL_GENERATION` 采用 `/skeleton` 提前写 `AI_SKELETON`，再把
  plan 推进到 `DETAIL_GENERATING`。这不改变"一次用户操作一条 attempt"和最终 `AI_COMPLETE`
  终检；只把骨架从"随最终结果一起提交"改成"可独立重试的已校验基线"。骨架回调与最终结果
  均受同一 `active_attempt_id + generation_seq + claim_epoch + lease` 门禁。

