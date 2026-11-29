# P4 Agent 服务化收尾验收（2026-11-29）

> 分支 `ai-service-split`（基线 `df774041`），隔离栈：PostgreSQL 17 + pgvector @25432、
> Redis 7 @25439、MinIO @29000、Java A @18080 / B @18081（management 18090/18091）、
> worker @19100、mock LLM @19090、Ollama `qwen3-embedding:0.6b` @11434。
> 全部容器名 `p4-*`，密钥只落 `target/bench-env/`（git 忽略），未触碰仓库根 `.env`。

## 1. 三个阻断项修复与验证

| 阻断项 | 修复要点 | 实测证据 |
| --- | --- | --- |
| 审批写工具先执行 | 审批写只走 `proposeOnly`，`execute` 永不在提案阶段被调用；提案→账本→挂起三段各自提交，回放按 `proposalId` 精确命中 | `e3-crash-run.json` 的 `approvals[0]`：审批前任务 0 行、批准后 1 行、提案 APPROVED、账本 SUCCEEDED、run SUCCEEDED |
| 挂起确认门禁与工具账本收口 | 事件/挂起收口放行 `WAITING_*`（工具调用仍严格限 `RUNNING`）；`reservation_epoch` 支持崩溃接管；`settleResolvedProposals` 在 claim 边界补齐 | 同上 `approvals[1]`：拒绝后 0 行、提案 REJECTED、账本 REJECTED、run SUCCEEDED（模型收到拒绝继续推理） |
| Agent run 代际 Embedding 授权 | `CredentialLeaseService` 接受 `rid/ep` 绑定的 Agent run scope，校验项目/请求人/活跃状态，拒绝 run+taskId 混用 | `agent-search.json`：本项目 run 的租借为 `AGENT` + `EMBEDDING`（均带 `run_id`），检索到真实引用；空项目同题 0 引用 |

审批链路是**真实链路**：Python `interrupt` → Java `WAITING_FOR_APPROVAL` → 人工审批端点
（`nonce` + `expectedRevision` + `Idempotency-Key`）→ `claim_version+1` 重派发 →
LangGraph checkpoint 恢复 → `SUCCEEDED`，事件序完整（14 条，含 `APPROVAL_APPROVED/REJECTED`）。

## 2. E3：崩溃恢复（20 轮）

| 指标 | 实测 |
| --- | --- |
| 成功率 | **20/20 SUCCEEDED** |
| 真实注入崩溃 | **20/20**（`crashedWhileActive=true`，按数据库事实确认 kill 发生在活跃态） |
| 恢复耗时 P50 / P99 | **19.97s / 22.08s**（租约 PT20S、补偿 5s，隔离栈配置） |
| 工具重复执行 | **0**（以 `agent_step` 实际执行记录 + 账本结算双口径判定） |
| 每轮恰好执行 1 次工具 | **20/20** |

覆盖阶段：工具执行前 7 轮、执行中 7 轮、执行后 6 轮。事件攒批间隔在隔离栈降到 50ms，
确保 kill 命中真实活跃窗口（默认 500ms 时事件晚到，会漏测）。

## 3. E4：100 SSE 客户端跨实例（A 订阅 / B 写入）

| 指标 | 实测 |
| --- | --- |
| 客户端完成 | **100/100**（全部收到终态并正常收口） |
| 丢失事件 | **0**（101/101 条持久事件全覆盖） |
| 重复投递 | **0** |
| 断线重连 | **144 次 / 100 客户端全部断线并 `Last-Event-ID` 续读** |
| 实时增量延迟 P50 / P99 | **330.83ms / 26296.79ms** |
| 断线重放延迟 P50 / P99 | **34592.44ms / 38601.71ms** |
| 总时长 | 66.59s |

实时/重放按「事件落库时刻 vs 本次连接建立时刻」区分：连接建立后产生的算实时增量，
建立前已存在的算补发。重放延迟天然包含事件产生到重连之间的空窗，不与实时混算。

## 4. E9：知识问答 TTFT（当前中继链路）

| 指标 | 实测 |
| --- | --- |
| 轮次 | 10（5 个问题循环） |
| TTFT P50 / P99 | **330.4ms / 760.4ms** |
| 失败数 | **0** |

环境：真实语料 6 篇（`tests/fixtures/documents/p9-rag-generalization-01` 的 A/B/C 组）
经生产管线解析、分块、真实 Ollama embedding 索引到 READY；Chat 使用隔离栈 mock provider。

**基线偏差（如实记录）**：迁移前 Java 生成路径（`ed8a0218` worktree）未在本机同环境启动，
按契约 §8.2 只报告当前绝对值，不虚构对比数字。

## 5. 收尾期间发现并修复的真实缺陷

| # | 缺陷 | 影响 | 修复 |
| --- | --- | --- | --- |
| 1 | `createRun`/`createRetryRun` 未写 `claim_version` | 新 run 永远 claim 不到（卡 QUEUED） | INSERT 显式写 0 |
| 2 | 补偿任务对 `claim_version IS NULL` 存量行 NPE | 整轮补偿扫描中断，租约过期不恢复 | `COALESCE(claim_version,0)` |
| 3 | `sessionBudget.level` 下发内部枚举 `NONE/FINALIZE` | worker 契约校验失败，run 直接 `AGENT_CONTEXT_INVALID` | 边界映射到冻结契约 `OK/SOFT/EXHAUSTED` |
| 4 | `pendingResume` 下发 `null` | 同上，契约要求对象 | 无载荷时下发 `{"kind":"NONE"}` |
| 5 | `DeltaWire.finalFrame` 与线上字段 `final` 不匹配 | 事件/增量整批 400 静默丢弃 | `@JsonProperty("final")` |
| 6 | 挂起期事件与挂起收口被 409 拒绝 | 挂起态与 checkpoint 无法对齐 | 事件/complete 放行 `WAITING_*`（工具调用仍严格） |
| 7 | 终态后重连的连接永不关闭 | 100 并发下连接泄漏（实测 83 条悬挂） | 终态且游标追平即收口 |
| 8 | SSE 首帧前不提交响应头 | 客户端认为「未建连」，重连风暴 | 订阅建立即发注释帧 |
| 9 | 逐事件/逐帧重开可见性事务（5 条 `FOR SHARE`） | 100 订阅把 run 从 2.77s 拖到 113s | 批级门禁 + 订阅级 5s 有界缓存 |
| 10 | `p4_env.psql` 用系统默认编码解码 | 中文正文触发 `UnicodeDecodeError` | 显式 UTF-8 |
| 11 | `claim` 提前清空 `pending_resume` | worker 先 claim 再取 context，审批续跑载荷在读取前被抹掉 | 改为执行窗口收口时消费（`finishSuccess`/`completeSuspend`/`fail`），并补回归测试 |
| 12 | 审批账本收口用 `REQUIRES_NEW` | 业务写回滚时账本已 SUCCEEDED，恢复会回放不存在的写结果 | 改回加入审批事务，保证"业务写与账本"同生共死 |
| 13 | E3 每轮复用固定 `tool_call_id` | 上一轮崩溃留下的 `UNKNOWN` 账本行被幂等回放，后续轮次假失败 | 每轮派生唯一调用身份 |
| 14 | mock 启动脚本恒注入 `E4_MOCK_TOOL_ROUNDS=12` | E3 实际走 E4 多轮分支，工具参数固定为 `E4-round-N`，审批用例全废 | 按场景注入（E3 为 0） |
| 15 | `uv run uvicorn` 启动 mock 产生包装子进程 | kill 后端口仍被旧进程占用，新配置永不生效 | 改为 venv 解释器直接运行 `run_mock.py` |
| 16 | E3 长跑中途 JWT 过期 | 后段轮次 401，样本作废 | 每 5 分钟真实登录换发令牌 |

## 6. 证据文件

| 文件 | 说明 | SHA-256 |
| --- | --- | --- |
| `e3-crash-run.json` | E3 20 轮 + 审批两用例原始数据 | `083831BA484EE4F75F8788C282D508CF23D3D2244E5F40A43A1800BB9A1A3AE7` |
| `e4-sse-run.json` | E4 100 客户端压测原始数据 | `DE45DFAA437D68604BF18295C3B9A7DFD0319A8AFC647215B92FB2FC76822D03` |
| `e9-ttft-run.json` | E9 TTFT 10 轮原始数据 | `6C2C6524E8B57896C92F4F155CF80C908746474D7DA0DCF669668EF836BA69D8` |
| `agent-search.json` | Agent 知识检索 + 项目隔离 | `9836AEF2EE1FF3D402D9B457D58A40F11FC7A5780C3A2471AEBC930014E79008` |

外置归档：`E:\project\_archive\ai-collab-archive\2026-11-29\p4-agent-service-split-closeout\`
（本次无截图/录屏，全部为文本证据）。

## 7. 环境事故与恢复（如实披露）

早期重启脚本的 JVM 参数顺序有误，隔离栈的 Java 实例一度连到开发库
`localhost:5433`（容器 `ai-collab-postgres`），并对其执行了本分支的 Flyway
`V104`–`V108`。影响面与处置：

- 五个迁移全部是本分支的**纯增量**变更（新列/新索引/新表约束），没有删改历史迁移，
  也没有破坏性 DDL 或数据改写；
- 开发库当前 schema 版本为 `V108`，与本分支代码一致，不构成"代码领先库"的漂移；
- 事故未触碰仓库根 `.env`、未写入任何凭据，压测密钥始终只在 `target/bench-env/`；
- 后续所有 E3/E4/E9 实测均已切回隔离栈 `p4-postgres`（25432），报告数字不受影响。

复现脚本 `p4_stack.ps1` 已修正为显式 `--management.server.port=18090/18091`、
按实例区分 MQ consumer/producer group，并补齐宿主机 worker 中继与 Ollama/MQ 参数；
Java 的启动方式仍依赖本机 Maven，若 `Start-Process` 路径解析失败，可直接用
`target/bench-env/start_java.py` 拉起同一组参数。

## 8. 复现入口

```bash
# 隔离栈（PG/Redis/MinIO/双 Java/worker/mock）
pwsh docs/benchmark/2026-11-28-ai-service-split/scripts/p4_stack.ps1 up
# 真实登录 + 项目 + 共享模型 + 打开 Agent 开关
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e3_seed.py
# E3（20 轮崩溃 + 审批两用例）
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e3_crash_driver.py --runs 20 --out e3.json
# E4（100 客户端；先 seed 再 driver，driver 放行 mock 闸门）
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e4_seed.py
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e4_sse_driver.py --clients 100 --out e4.json
# E9（真实语料 + 真实 embedding）
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e9_seed.py --max-documents 6
uv run python docs/benchmark/2026-11-28-ai-service-split/scripts/e9_ttft_driver.py --rounds 10 --out e9.json
```
