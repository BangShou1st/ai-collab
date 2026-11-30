# P5 任务规划迁 Python：隔离栈与复现脚本（2026-11-29）

> 验收结果见
> [`docs/acceptance-evidence/2026-11-29/p5-planning-python/README.md`](../../acceptance-evidence/2026-11-29/p5-planning-python/README.md)；
> 契约见 [`docs/design/p5-planning-python-contract-2026-11-29.md`](../../design/p5-planning-python-contract-2026-11-29.md)。

本目录只放可复现脚本，不放结果数据。所有密钥由 `p5_env.py` 一次性生成到
`target/p5-bench-env/p5.env`（git 忽略），不读写仓库根 `.env`。

## 端口分配（与 P4 隔离栈并存）

| 组件 | 端口 |
| --- | --- |
| PostgreSQL 17 + pgvector | `26432`（容器 `p5-postgres`） |
| Redis 7 | `26439`（容器 `p5-redis`） |
| MinIO | `29200` / 控制台 `29201` |
| Java 控制面 | `18082`，management `18092` |
| Python worker | `19102` |
| mock LLM | `19092` |
| 前端 Vite | `5173` |

## 脚本

| 脚本 | 用途 |
| --- | --- |
| `p5_env.py` | 生成一次性 PG/Redis/MinIO/JWT/Ed25519 凭据与测试账号 |
| `p5_stack.ps1` | 启停隔离容器（`up` / `down` / `status` / `logs`） |
| `p5_java.ps1` | 启动 Java；启动后断言 JDBC 指向 `127.0.0.1:26432/ai_collab` |
| `p5_worker.ps1` | 启动 worker（`AI_WORKER_PORT=19102`，Windows 下用 SelectorEventLoop） |
| `p5_mock.ps1` / `p5_mock_llm.py` | 确定性 OpenAI 兼容 mock，支持故障注入与 seed 控制 |
| `p5_frontend.ps1` | 以 `VITE_BACKEND_ORIGIN=http://127.0.0.1:18082` 启动 Vite |
| `p5_seed.py` | 真实登录、建项目、发布 mock Provider、写入可检索种子文档 |
| `p5_e2e.py` | 8 个场景的 Java→Redis→Python→Java 链路验收 |

## 顺序

```powershell
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_stack.ps1 up
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_mock.ps1 start
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_java.ps1 start
pwsh docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_worker.ps1 start
cd ai-collab-ai-worker
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p5\scripts\p5_seed.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p5\scripts\p5_e2e.py
```

页面验收再执行 `p5_frontend.ps1 start`，用 `bsk` 访问 `http://localhost:5173`。

## 注意事项

- 宿主环境若存在 `SPEC_AGENT_TAVILY_API_KEY`，会污染 worker 的密钥白名单测试；跑 pytest
  前先 `Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY`。
- 隔离栈把规划租约缩到 `PT30S`、补偿 5s，便于在验收时限内触发停止/重启接管；生产默认
  3 分钟租约不变。
- mock 只替代外部模型供应商，Java、Redis、PostgreSQL 与 Python worker 都是真实进程。
