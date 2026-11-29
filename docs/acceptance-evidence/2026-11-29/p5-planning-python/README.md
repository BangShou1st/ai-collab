# P5 任务规划迁 Python 验收（2026-11-29）

> 契约：[p5-planning-python-contract-2026-11-29.md](../../../design/p5-planning-python-contract-2026-11-29.md)
> 基线：`dev @ 93be4eb3`（P4 已交付）。本文只记录 P5 本轮实测事实；未执行项明确标注。

## 1. 隔离栈与启动前核对

| 组件 | 地址 | 说明 |
| --- | --- | --- |
| PostgreSQL 17 + pgvector | `127.0.0.1:26432/ai_collab` | 容器 `p5-postgres`；迁移头 `V109` |
| Redis 7 | `127.0.0.1:26439` | 容器 `p5-redis`，Stream `aicollab:ai:tasks` |
| MinIO | `127.0.0.1:29200` / 控制台 `29201` | 容器 `p5-minio` |
| Java 控制面 | `18082`，management `18092` | `SPRING_DATASOURCE_URL` 显式指向 26432 |
| Python worker | `19102` | `run_worker_selector.py`，`AI_TASK_CONCURRENCY=2` |
| mock LLM | `19092` | 确定性 OpenAI 兼容 mock，仅用于本轮规划推理 |
| 前端 | `5173` | 本地 Vite，代理到 18082 |

启动脚本 `p5_java.ps1` 在启动后断言日志包含
`jdbc:postgresql://127.0.0.1:26432/ai_collab`，并校验 Flyway `109`，避免 P4 早期误连开发库
`localhost:5433` 的事故重演。全部密钥只落 `target/p5-bench-env/p5.env`（git 忽略），
未读写仓库根 `.env`。

验收配置将规划租约缩短为 `PT30S`、补偿 5s，用于在可接受时间内触发停止/重启接管；
生产默认仍为 3 分钟租约。

## 2. 真实链路 E2E（8/8 PASS）

链路是真实 Java API → PostgreSQL attempt → Redis Stream → Python worker → Java 内部回调，
不是进程内 mock；只有外部模型供应商替换为确定性 mock LLM，因此验证的是调度、状态机、
权限、终检、落库与幂等，不是模型质量。

原始结果：[`e2e-results.json`](e2e-results.json)，SHA-256
`B9570CB792CC800B7DF2210761F892BBFA7BE1945323BBC3B284C8CA0E68791B`。

| # | 场景 | 断言结果 |
| --- | --- | --- |
| 1 | 全量生成 + 重复派发 | `READY`；`AI_SKELETON v1` + `AI_COMPLETE v2`；2 个任务；成功 attempt 恰 1 条 |
| 2 | 细节失败保留骨架 + 细节重试 + 旧回调 | 失败后 `DETAIL_GENERATION_FAILED` 且只剩骨架；重试后 `READY`；旧 attempt 迟到回调 HTTP 409 |
| 3 | 局部重生成范围 | 仅 `t1.description` 变为 `P5 局部重生成描述`；`t2` 全字段、`t1` 其它字段不变 |
| 4 | 人工编辑后确认 + 重复确认 | 人工版本可确认；重复确认返回同一 `confirmationId`；2 任务 / 1 里程碑 / 1 依赖，无重复副作用 |
| 5 | 运行中取消 | plan `CANCELED`，版本数 0 |
| 6 | Worker 停止/重启 + 租约接管 | 旧 epoch 0 → 新 epoch 1，最终 `READY` |
| 7 | 跨项目隔离 | 另一项目用户访问返回 HTTP 404 |
| 8 | Agent `seedEvidence` | Agent 启动规划后 `READY`；来源 `S1` 可追溯到种子 `documentId` |

E2E 种子项目：`063fbd88-d083-4a84-84ef-77bb3d80732b`；Agent run
`c75ef7b0-3c99-45a5-a1a8-fc7ea684294e`。

## 3. 页面验收（bsk）

使用 `bsk` 从正常页面入口完成「创建规划 → 轮询就绪 → 人工编辑保存 v3 → 勾选确认 → 任务看板」。
数据库终态为 `CONFIRMED`、`active_attempt_id=NULL`，2 个 `TODO` 任务落库。详细步骤、SQL
结果与截图归档见 [`ui-acceptance.md`](ui-acceptance.md)。

截图位于仓库外：
`E:\project\_archive\ai-collab-archive\2026-11-29\p5-planning-python\screenshots\p5-ui-confirm-task-board.png`
（SHA-256 `FC4CF36A12DB4BF0A3B8695EDA035FA97F9456A8B66991378C6F39A599DE84A1`）。

## 4. 自动化门禁

| 门禁 | 结果 |
| --- | --- |
| P5 Java 控制面 Testcontainers | `PlanningAttemptControlPlanePostgresIntegrationTest` 4/4 PASS |
| Java `mvnw -B -ntp verify` | **2101 tests, 0 failures, 0 errors, 53 skipped — BUILD SUCCESS**（19:34 min） |
| Python `uv run pytest -q` | **1038 passed, 4 skipped**（4 个 golden replay 因缺外部夹具/数据库显式跳过） |
| Python `uv run mypy --strict src` | **Success: no issues found in 106 source files** |
| Python 本轮改动文件 `ruff check` / `ruff format --check` | 全部通过 |
| 前端 `pnpm lint` | 0 error（66 条既有 warning） |
| 前端 `pnpm typecheck` | 通过 |
| 前端 `pnpm test` | **74 files / 541 tests passed** |
| 前端 `pnpm build` | 通过（仅既有 chunk 体积提示） |

说明：`uv run ruff check .` 在 P5 基线 `93be4eb3` 上同样报 18 项既有问题（`agent/graph.py`
的未使用参数、`retrieval/pipeline.py` 缺 `uuid` 导入等），因此 CI 的 `ruff check .` 在本轮
之前即为红；本轮只保证新增/修改文件的 lint 与 format 干净，未把无关修复夹带进 P5。

旧 Java 推理链路的等待态测试已按 P5 切换禁用；这些用例断言的是已被 Python 取代的
Java 异步模型调用，不再属于当前运行时契约。其余校验、编辑、确认与数据库不变量仍保留。

### 4.1 Java 全量 verify

首轮全量 `verify` 结果：`Tests run: 2101, Failures: 1, Errors: 0, Skipped: 53`，唯一失败是
`TaskPlanRepositoryIntegrationTest.createReturnsDispatchableRecord` 仍在断言旧
`TaskPlanGenerationOrchestrator.dispatch` 调用。该用例已按 P5 语义改为断言
`PlanningAttemptQueuedEvent`（plan/attempt/project/user/epoch），单跑 4/4 通过。

最终结果：`Tests run: 2101, Failures: 0, Errors: 0, Skipped: 53`，`BUILD SUCCESS`（19 分 34 秒）。

过程披露：中途两次 `verify` 被清理脚本误杀——`p5_java.ps1 stop` 按命令行匹配
`ai-collab-backend`，会连带终止本机 Maven 测试 JVM。该脚本只用于隔离栈，跑全量门禁时不要
并行执行；最终这次是在隔离栈完全停止后独立跑完的。

## 5. 限制与未覆盖项

- **未调用真实外部模型供应商**：模型质量、真实延迟与供应商差异不在本轮结论内；只验证
  Java/Redis/Python/PostgreSQL 的真实编排与业务副作用。
- **Worker 重启场景使用隔离栈缩短租约**：生产 3 分钟租约下的 P50/P99 恢复时延未测。
- **旧 Java 推理类仍在代码库**：主链已不调用（创建/重试/重生成只派发 Python，
  局部修复不再调用模型），但历史类与单测仍保留，后续可单独清理；当前不构成运行时回退路径。
- **外部对象存储/真实知识库规模**：本地检索使用种子文档验证 ACL 与来源核验，
  未做大规模索引性能评估。

## 6. 复现入口

```powershell
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_stack.ps1 up
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_java.ps1 start
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_worker.ps1 start
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_mock.ps1 start
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_frontend.ps1 start
cd ai-collab-ai-worker
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p5\scripts\p5_seed.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p5\scripts\p5_e2e.py
```

运行 pytest 前先移除宿主 `SPEC_AGENT_TAVILY_API_KEY`，避免其污染 worker 的密钥白名单测试。
