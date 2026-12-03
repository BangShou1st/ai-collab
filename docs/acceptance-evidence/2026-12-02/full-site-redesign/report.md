# 全站前端改造验收记录（2026-12-02）

## 本轮检查范围

本记录区分自动化代码检查与真实应用验收。用户要求以保护现有代码、配置和数据为前提，充分运行测试；不得把未实跑的 Agent、RAG 或规划描述为已验收。

## 自动化检查

- 前端 `pnpm lint`：0 errors、64 warnings。warning 分布在现有页面、测试组件未注册提示、`v-html` 静态规则及模板格式等；Agent 本轮拆改遗留的未使用导入/变量已清理。Markdown 渲染走 `knowledge-render` 净化函数。
- 前端 `pnpm test`：79 个测试文件、565 项通过；之后邮箱验证页面定向测试 2 项通过。
- 前端 `pnpm build`：最终改动后再次通过（构建流程先执行 `vue-tsc -b`）；Rollup 提示 VueUse 的纯函数注释位置和主 JS chunk 约 1.72 MB，构建成功。
- AI Worker `ruff format --check src tests`：198 个文件格式通过。
- AI Worker `ruff check .`：通过。
- AI Worker `mypy --strict src`：通过。
- AI Worker `pytest`：1042 passed、4 skipped。原始宿主环境含有 Worker 明确禁止的额外环境变量，首次全量启动被环境 allowlist 拒绝；只在测试子进程中移除该变量后全量测试通过，没有修改用户/系统环境，也没有输出该变量的值。
- 后端 Agent 工具事件重复修复的定向 Testcontainers 集成测试通过；全量 `./mvnw -B -ntp verify` 已完成，Maven 退出码为 0、`BUILD SUCCESS`，本轮报告统计 332 个测试套件、1914 项，0 failures、0 errors、23 skipped，耗时约 29:11。
- `git diff --check` 通过；只有 Git 对两个 Vue 文件换行符的提示。

Maven 输出另有 JaCoCo 执行数据与部分新编译类不匹配的 warning；本轮按测试结果判定，未把该覆盖率报告当作有效证据，也没有运行 `clean` 删除现有构建目录。

## Agent 工具调用核对

此前一次真实运行的数据库调用账本有 3 个不同 invocation ID，全部为 `SUCCEEDED`，`tool_calls_used=3`，没有真实工具重复执行。旧界面出现多条相同工具记录，是 Worker、Java 服务和事件记录器为同一次调用写了不同 ID 的生命周期事件，且服务层重复追加完成/失败事件，导致展示层误报重复与失败。本轮修复统一事件调用别名、去掉服务层重复完成事件，并加入“同一工具连续调用两次仍呈现两条活动”的前端回归；定向 Testcontainers 测试与活动聚合测试均通过。

由于修复版后端当前不能启动，以上真实账本只能说明历史运行没有重复执行；尚不能证明修复版在线运行的 Agent 工具调用错误率或流式 UI 行为。

## 浏览器证据与限制

截图存放在仓库外，避免二进制验收证据进入 Git：

`E:\project\_archive\ai-collab-archive\2026-12-02\full-site-redesign\screenshots`

| 文件 | SHA-256 | 说明 |
| --- | --- | --- |
| `admin-overview-backend-unavailable.png` | `956AF9E98E95F08195A399120092539F14EB913D1AEC973BE305F7F24EFB35CE` | 管理员概览后端不可用状态 |
| `admin-overview-error-state.png` | `5E5863F1D44BF227B08198BD37641DFC6AB21B07B4A7FCA2F87401D88B0E48B5` | 管理员概览页内错误与重试状态 |
| `agent-backend-unavailable.png` | `902EC45C95D9A73415B897C8892AB33D97DCAC2D8674FD501B527062CA1E5126` | Agent 后端不可用状态 |
| `ai-settings-backend-unavailable.png` | `41B3C495A2476D3F55206C11A647B218F7037063F3F0CA92F93F646070F89D64` | AI 设置后端不可用状态 |
| `dashboard-backend-unavailable.png` | `578FE46E5180EEB486E3226CA16AB8079F84B6291AF404521F7F7F2700525084` | 项目概览后端不可用状态 |
| `dashboard-error-state.png` | `8481099AB76125D42AA3583C810546B29B75C749B886EBA9EC59B0888AFED659` | 项目概览页内错误与重试状态 |

这些截图只证明页面在 API 不可用时有明确错误态和恢复入口，不能用于宣称成功态的视觉验收，也不能替代 Agent/RAG/规划真实流程验收。Impeccable detector 扫描发现了若干旧式边缘强调、装饰网格、渐变字和通用字体提示；此结果用于设计复核，不构成运行错误。

## 本机服务状态

为了加载修复后的后端源码，我停止了原来监听 `8090` 的本仓库 `local` 实例。之后直接 Maven 启动因缺少签名密钥失败，`dev.ps1 start` 又因 `.env` 的 `APP_DB_PASSWORD` 空/占位而拒绝。当前 `dev.ps1 status` 确认 Vite `5173`、PostgreSQL、Redis、MinIO 正常，后端 `8090` 和 `8082` 无监听进程；当前进程、用户和机器环境均未提供 `APP_DB_PASSWORD` 或 `INTERNAL_AI_ED25519_PRIVATE_KEY`。因此无法用现有本机配置安全恢复后端，也无法用当前修复版服务进行真实模型验收。

没有改写 `.env`、生成替代签名密钥、修改共享模型配置、触碰已有业务项目或清理容器卷。恢复服务需要使用用户原本有效的本机数据库密码和内部签名密钥；不要把这些值粘贴到聊天或提交到仓库。

## 仍需完成的真实验收

- 在使用现有有效配置恢复后端后，用 `shitulelv` 和隔离验收项目运行 Agent、RAG、AI 规划的完整流程。
- 核对 Agent 流式消息稳定切换、暂停/继续、工具事件数量与调用账本一致，并排查实际工具错误率。
- 使用 `bsk` 逐路由检查管理员与普通用户的所有页面、深层页面、弹窗、抽屉和关键交互；当前后端不可用时不能完成这部分。
