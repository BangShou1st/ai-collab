# Harness 阶段 A 验收报告

- 执行日期：2026-12-03（归档目录按任务约定使用 2026-12-02）
- 范围：仅阶段 A 的 4 项 Harness 修复 + 自动化门禁 + 受控重启 + T1
- 未执行：T2–T8、全站 32 路由截图、临时模型删除、Git 提交与推送

## 1. 结论

**T1 PASS**

最终有效运行：

- sessionId：`cce9af5b-19b3-4e56-a10a-8539c6cdba02`
- runId：`57bc515e-f1a9-4680-b155-88938941bd4c`
- 提问原文未改写，未包含工具名或工具次数提示：
  `帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。`

## 2. 门禁结果

| 栈 | 命令 | 结果 |
| --- | --- | --- |
| 后端 | `.\mvnw.cmd -B -ntp verify` | 1945 tests / 0 failures / 0 errors / 23 skipped；BUILD SUCCESS |
| Worker | 清除 `*_API_KEY` 后 `uv run --locked pytest` | 1064 passed / 4 skipped |
| Worker | `uv run --locked ruff check` | 通过 |
| Worker | `uv run --locked ruff format --check` | 238 files already formatted |
| Worker | `uv run --locked mypy --strict` | Success: no issues found in 106 source files |
| 前端 | `pnpm typecheck && pnpm test` | 91 files / 608 tests passed |

后端完整日志：`ai-collab-backend/target/verify-stage-a-final.log`（本地临时日志，不提交）。

## 3. 受控重启与健康

- 后端业务端口：`8090`
- 后端管理健康：`http://127.0.0.1:8091/actuator/health` = `UP`
- Worker：`http://127.0.0.1:9100/healthz` = `ok`；`/readyz` = `ready`
- 9100 监听进程数：1
- Ollama：`qwen3-embedding:0.6b` 存在

## 4. T1 SQL 核验

### `agent_run`

| 字段 | 值 |
| --- | --- |
| status | `SUCCEEDED` |
| steps_used / max_steps | `14 / 20` |
| tool_calls_used / max_tool_calls | `32 / 32` |
| input_tokens_used | `167862` |
| context_tokens_used / context_window_tokens | `5164 / 500000` |
| model_name | `deepseek-ai/DeepSeek-V4.1-Flash-1017` |

### `agent_run_event`

| 检查 | 值 |
| --- | --- |
| 同一 toolCallId 的 STARTED/COMPLETED/FAILED 重复数 | `0` |
| `TOOL_CALL_PROPOSED` 前缺少 `MODEL_COMPLETED` 的数量 | `0` |
| `TOOL_CALL_COMPLETED/FAILED` 前缺少对应 `TOOL_CALL_STARTED` 的数量 | `0` |
| 实际执行的唯一 toolCallId 数 | `32` |

合成收尾发生在工具上限之后：

- `124 MODEL_STARTED`（`...:mc14`）
- `125 MODEL_COMPLETED`（`stepsUsed=14`、`toolCallsUsed=32`）
- `126 RESULT_VERIFIED`（`forced=true`）
- `127 RUN_SUCCEEDED`

### `agent_message`

| 检查 | 值 |
| --- | --- |
| 正文字符数 | `5388` |
| 引用数 | `38` |
| 覆盖项目风险/阻塞 | 是 |
| 覆盖 PostgreSQL PITR | 是 |
| 覆盖 Django `on_commit` | 是 |
| 是否为资源上限空模板 | 否 |

## 5. 截图

- 路径：`E:\project\_archive\ai-collab-archive\2026-12-02\harness-stage-a\screenshots\t1-wide-question.png`
- SHA-256：`52D78A11DD47BBD2025A566D97CF1224CC78F362D70C2042DFDB9B9267C191EE`
- 文件尺寸：2397×1263

## 6. 前置失败与修复记录

修复前第一次 T1 运行 `fb2697b8-48ac-4e4a-8510-410e240c11a0` 已满足窗口与事件规则，但
`synthesize` 调用只返回 500 output tokens、正文为空，最终退回固定资源上限文案，因此首轮判为 FAIL。

随后在保持“仅一次、`tools=()`”的前提下：

- 向最后一次合成调用追加明确的“只输出最终回答正文”指令；
- 保留流式累计文本作为消息合并的回退来源；
- 重启 Worker 后使用同一固定问题重新从“新建会话”执行 T1。

最终运行 `57bc515e-f1a9-4680-b155-88938941bd4c` 通过全部判据。
