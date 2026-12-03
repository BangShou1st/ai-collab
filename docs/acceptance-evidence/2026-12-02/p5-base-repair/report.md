# P5 底座修复与定向核验

- 日期：2026-12-02（Asia/Shanghai）
- 分支：`dev`
- 范围：设计文档 §5 底座修复、管理员共享池权限补充、模型选择器定宽与对齐，以及定向 `bsk` 验收。未提交、未推送，也未展开 Phase 3 全站验收。

## 修改摘要

- Worker 对 `SearchRejectedError` 按检索错误码返回可读提示，并记录错误原因；Java 知识问答修正告警日志字段，并支持创建会话时传入可选标题。
- Agent 新增会话级运行事件聚合读取接口，按会话一次查询历史事件并复用现有属主/项目访问校验；未新增数据库迁移。
- 知识问答与 Agent 前端按会话隔离草稿、文档焦点、技能、模型和流式状态；知识问答首问直接命名，空会话失败时可清理并重试；Agent 历史轮次显示独立的可折叠执行过程。
- 管理员可互相管理共享池中的共享模型。个人私有模型仍由 owner 管理；连接中存在未共享模型时，其他管理员只能编辑共享模型，不能修改或删除整条连接。
- 模型选择器固定为 220px，长模型名省略显示；内联选择器的当前值和占位文字右对齐。

## 自动化门禁

| 层 | 校验 | 结果 |
|---|---|---|
| Worker | `uv run --locked pytest` | 1056 passed，4 skipped |
| Worker | Ruff、`mypy --strict` | 均通过 |
| Backend | `mvnw.cmd -B -ntp verify` | `BUILD SUCCESS`；1940 tests，0 failures，0 errors，23 skipped；耗时 22:45 |
| Frontend | `pnpm lint` | 0 errors，46 warnings |
| Frontend | `pnpm typecheck` | 通过 |
| Frontend | `pnpm test` | 91 files，608 tests passed |
| Frontend | `pnpm build` | 通过 |

后端完整验证也覆盖了管理员共享池测试：`ProviderConnectionAdminSharedPoolTest` 4/4、`AdminAiProviderServiceSharedVisibilityTest` 5/5、`AdminAiProviderSecurityTest` 1/1、`V114ProviderConnectionMigrationPostgresTest` 1/1 均通过。Testcontainers 关闭期间有 Redis/RocketMQ 连接清理日志，未造成测试失败；JaCoCo 对 `TaskPlanRepository$1` 报执行数据与 class 文件不匹配警告，构建仍成功。前端 lint/build 保留既有 warning，包括 Rollup chunk-size 提示。

Impeccable 扫描只报告 `src/styles/tokens.css:2` 使用 Inter 的既有 `overused-font` 警告；该全局字体行不属于本次改动，未修改。

## 定向浏览器验收

- 知识问答：对 `transactions.txt` 提问后返回基于资料的回答和 `[S1]`、`[S3]` 引用；新会话标题为问题前 24 字符“根据 transactions.txt，Djan”，未报“内部错误”。
- 知识问答会话隔离：A 会话生成时切到 B，B 的输入和全项目检索状态独立；回到 A 时停止按钮仍显示、聚焦文档仍保留。A/B 草稿、文档焦点和本地模型状态经切换检查后已清理测试草稿。
- 一条要求约 800 字的后续问题最终显示“问答流未完成”。后端 `KnowledgeQaStreamClient` 对 Worker 在 `finalize` 前结束的流映射为 `AI_MODEL_TIMEOUT`。浏览器记录该 POST 为 HTTP 200；日志不足以确定上游结束的具体原因。该长回答不计为成功；第一次短问答及切换过程检查通过。
- 追加并发切换核验：A 会话启动 8 点回答后切到 B，B 成功提交 3 点问题；切回 A 时仍能看到 A 的运行态。随后 A、B 两条流都显示“问答超过 deadline”，界面确认问题未保存；因此只验证了会话切换和 B 的提交入口，不能将并发回答记为成功，具体超时原因仍未确定。
- Agent：历史执行过程默认折叠，展开后能看到项目概览、仪表盘、成员、任务四项只读调用。该历史 run 的持久事件没有 `durationMs`，所以此样本中未显示耗时；有耗时字段的活动会由组件显示。
- Agent 活动过程：通过本地模型实际发起一轮只读请求，运行中观察到展开的“正在分析”步骤和 0 次工具调用；随后请求正常完成，返回 8 条使用说明。完成后的页面截图归档为 `agent-read-only-run-completed.png`。
- Agent 会话隔离：在持久会话 A 设置未发送草稿、`@` 聚焦 Django 文档和 `/项目研究` 技能；切到 B 后输入为空且没有文档/技能；切回 A 后三项恢复。验证后清空了草稿和临时标签。新建草稿仍使用 `验收临时-Ollama · qwen3.5:4b` 偏好，浏览旧会话没有覆盖该偏好。
- 管理员共享池：使用当前系统管理员打开另一管理员来源的“书生”模型编辑表单，确认模型级编辑入口可用；未保存任何设置。验收时管理台显示该模型状态为“共享已撤销”，当前全站共享数为 0；本轮没有重新发布或更改其状态。
- 模型选择器：桌面与 390px 窄屏均确认固定宽度、右对齐、长名称截断和箭头位置正常，没有横向溢出。

## 截图归档

二进制截图保存在仓库外：

`E:\project\_archive\ai-collab-archive\2026-12-02\p5-base-repair\screenshots`

| 文件 | SHA-256 | 说明 |
|---|---|---|
| `admin-shared-model-edit.png` | `D59B492FB5D05615AA7765DF62C8219C1532DBE16D4B0A8336EEF290EA03800D` | 管理员共享模型编辑表单，未保存 |
| `agent-history-expanded.png` | `54F06A5559F9FEACE0BC670966553208C40281891443B5C7AB961B5A4353D11D` | Agent 历史执行过程展开 |
| `agent-model-220.png` | `7FB30FD656D8E4A3E0F413E306090581565D8E96CF4CAA625058E222F4297140` | 桌面固定宽度与右对齐 |
| `agent-model-220-mobile.png` | `FF5F5E16715181BCDECED3C7F5CF7B69FF89395E6BA675C2E234683C4160771A` | 390×844 窄屏 |
| `agent-read-only-run-completed.png` | `B4EFB7B92AC3B7470F184D82F76AB5D5A1CF4CB1FB97FA8AA369DDF513C96FFD` | 只读 Agent 请求正常完成，0 次工具调用 |
| `knowledge-model-right-aligned-desktop.png` | `6F502AEA5C5FC317EA63ECB1C6BD24B701A7193E52369D2F8951F2F3903FB70A` | 知识问答回答、引用与右对齐选择器 |
| `knowledge-model-right-aligned-mobile.png` | `B95665D99F2C3B9EE44C2B6A98D015CA77892D39C655F7708DF4781FC34AE5BB` | 390×844 窄屏选择器 |
| `knowledge-route-transition-baseline.png` | `40C75E82B51DB0191203F867BAB88BD61C5F8D3D95E4603064FA7CAB06A1366C` | 早期路由切换过程截帧，不作为验收依据 |

## 环境与交付状态

- `dev.ps1 status`：后端 8090、前端 5173、PostgreSQL、Redis、MinIO 均健康。
- Worker 9100 仅 1 个监听进程，`/healthz` 返回 `ok`；Ollama 标签中有 `qwen3-embedding:0.6b`。
- 保留工作区现有未提交内容；未提交、未推送。
