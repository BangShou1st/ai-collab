# AI Collab 全站前端统一改造与上线级 AI 服务验收 TODO 清单

> **2026-12-03 最新执行结果：T8 新草稿已 `READY v4`，三栈全量门禁通过；原规划 `248d28ea` 仍为 `READY_WITH_ISSUES`，没有被标为通过。** 新规划未确认、正式任务数未增加。外置 T8 成功截图 SHA-256 与门禁数字见 [收官验收记录](../../acceptance-evidence/2026-12-02/full-site-and-ai-readiness/report.md)。当前工作仍在 `dev`；最终提交与推送状态以本次交付回报为准。

> 对应设计蓝图：[full-site-ui-unification-and-ai-readiness-2026-12-02.md](../../design/full-site-ui-unification-and-ai-readiness-2026-12-02.md)<br>
> 协作模式：**中心 Agent**（编排、划界、审查、门禁与最终交付）+ **子 Agent**（多路并行实现与并行实测验收）

---

## Phase 0 · 前置初始化与基线核对（中心 Agent）

- [x] 核对 `git status`、当前分支 `dev` 与工作区既有改造（保留 `V112`–`V114` 与已通过门禁的后端/前端改造）。
- [x] 读取 `C:\Users\32962\.gemini\config\skills\impeccable\SKILL.md` 并执行 `impeccable` 上下文初始化，前端子 Agent 动工前必读 `reference/craft-floor.md`。
- [x] 恢复本地运行环境：`APP_DB_PASSWORD` / `AI_WORKER_DB_PASSWORD` / Ed25519 密钥补齐；后端 `8090`、前端 `5173`、Worker `9100`、PostgreSQL、Redis、MinIO、RocketMQ 6 消费者全部在线；额外修复 4 个隐藏后端/RAG Bug（`listAdminProviders`、`system_embedding_config.generation_id`、QA 令牌 `QUERY_PLAN`、TXT/RST/PDF 切块）。

---

## Wave 1 · 后端隐藏 Bug 清零与全局外壳统一（双路并行 · 初版已完成）

### Sub-A · 后端与 Python 协议隐藏 Bug 修复
- [x] **[P0-流式事件对齐]** Python `graph.py` 补齐 `MODEL_COMPLETED` payload 字段并通过单测。
- [x] **[P0-个人上下文窗口透传]** 修复 `AgentRunContextService.java:258` 透传 `contextWindowTokens`。
- [x] **[P1-消息真实模型]** 复核 `AgentMessageResponse` / `AgentRepository` 按 `runId` 关联真实模型名。
- [x] 跑通定向后端测试 + Python `pytest` / `ruff` / `mypy --strict`。

### Sub-B · 统一导航外壳与基础组件
- [x] **[初版完成，需在 Wave 2.5 深度抛光]** 合并 `AdminShell.vue` 进入 `AppShell.vue`、升级 `EmptyState.vue`、建立 `element-overrides.css` 基础样式。

---

## Wave 2 · 全站 6 批次 UI 初版改造（初版已落地，中心门禁未过且实机暴露系统性缺陷）

- [x] 初版代码已合入工作区，`<el-empty>` 与 `<el-alert>` 已静态清零。
- [ ] **转入 Wave 2.5 深度返工后统一通过中心审查门禁 2.5**。

---

## Wave 2.5 · 全站视觉统一与深度交互返工（已完成代码实现、门禁与 `bsk` 抽验）

> 严格依据设计文档 [§7 Wave 2.5](../../design/full-site-ui-unification-and-ai-readiness-2026-12-02.md#7-wave-25实机验收暴露的深度-ui--交互缺陷与强制返工规范2026-12-02-增补) 与 `impeccable` `craft-floor.md` 执行；**每个子 Agent 完成后必须用 `bsk` 打开自己负责的真实页面检查视觉与交互，严禁盲交代码！**

### Sub-R1 · 全局基底、暖纸标题卡头与侧边导航栏重构（`shared/`, `styles/`）
- [x] **统一容器与暖纸表面**：完成全站宽度、暖纸表面和对话页布局统一；保留必要的窄屏适配。
- [x] **统一暖纸标题卡头**：全站页面标题卡头与副标题、右侧操作区已实现并完成页面截图抽验。
- [x] **重构 `AppShell.vue` 侧边栏**：
  - 将丑陋实心 `<CaretBottom />` 换成纤细线性 `<ArrowRight />`（展开平滑旋转 `90deg`），统一 `.side-parent-row` 整行圆角交互与 hover 反馈；
  - 强化父级激活高亮：子项激活时，父分组行在展开态呈现柔和钴蓝底纹 + 左侧竖条，在收起态呈现清晰主高亮底色，彻底解决收起时找不到定位的问题；
  - 删除「工作区」内重复的「管理后台」入口（仅保留顶部「工作台 / 管理台」分段切换器），品牌副标题保持稳定不跳变，修复 `switchWorkspaceMode` 用 `route.fullPath` 比较。

### Sub-R2 · RAG 知识问答页 1:1 复刻 `AgentView` 样板 + AI 规划抛光（`modules/knowledge/`, `modules/planning/`）
- [x] **重写 `KnowledgeView.vue` 样式与结构**：完成双栏、暖纸层级与工具工作区布局，并通过 BSK 桌面/窄屏检查。
- [x] **修复滚动条与消息区**：已完成消息区滚动、历史阅读与新内容提示交互。
- [x] **重构左侧会话栏**：完成会话分组、折叠、创建与菜单交互。
- [x] **修复新建会话与首问体验**：完成草稿会话、乐观消息、静默自动命名和文档聚焦胶囊。
- [x] **抛光 `PlanningView.vue`**：完成标题、副标题、展开状态与暖纸卡片层级。

### Sub-R3 · AI 设置多列卡片重构 + `CapabilitySuitePanel` 探针 Bug 修复 + 管理端 5 页统一（`modules/ai/`, `modules/admin/`）
- [x] **重构 `UserAiSettingsView.vue`**：按 V114 连接/模型边界完成响应式设置、检测抽屉与表单状态；现存模型配置数据保留。
- [x] **修复 `CapabilitySuitePanel.vue` Bug 与交互**：
  - 修复 `watch([provider.id, provider.updatedAt])` 在 `emit('completed')` 刷新列表后立即清空刚完成的检测结果的 Bug；
  - 去除每次点击必弹的 `ElMessageBox.confirm` 阻塞弹窗；
  - 卡片内仅放紧凑一行能力摘要点 + 「检测」/「报告」入口，点击弹出侧滑 `<el-drawer>` 呈现平滑进度条、旋转加载态、步进动画与完整证据表，保持外部多列网格整齐等高。
- [x] **统一管理端 5 页**：完成标题、副标题、全宽容器及暖纸卡片层级。

### Sub-R4 · 全站其余业务页底色分层/副标题补齐 + PostgreSQL PDF PITR 检索排序修复（`modules/{home,dashboard,project,work,document,knowledge-source,account,notification,audit}/` + Python/Java RAG 检索）
- [x] **业务页底色与副标题全量过筛**：全站组件路由和二级状态均已 BSK 截图抽查；项目概览补回项目名称标题，任务/审批编辑状态均完成额外实机复核。
- [x] **[后端/Worker RAG 专项]** 修复 Java 只读正文工具引用未进入最终 citations 的路径并补单测；实际 PITR 重跑受上游限流阻断，引用覆盖仍需待 provider 恢复后补验，见收官报告。

### 中心 Agent 审查门禁 2.5（Wave 2.5 收口）
- [x] 全仓核验：结构与标题改造完成，组件路由和重要状态均通过 BSK 抽验。
- [x] 全量门禁：`pnpm lint/typecheck/test/build`、Worker pytest/ruff/format/mypy、后端 `mvnw verify` 均通过；impeccable 仅有既有 Inter 警告。
- [x] 中心 Agent BSK 抽验：项目标题、任务编辑/删除、审批卡、知识/Agent 工作区及目标状态可见性均已核验。

---

## Wave 3 · 本地真机双路并行验收（服务已就绪，门禁 2.5 通过后立即并发）

### Sub-G · 上线级 AI 服务稳定性与简历级指标实测（使用 `shitulelv` +「全站体验验收」，先恢复全站共享“书生”或明确记录模型来源与限流观测）

> 当前实测：「书生」连接探针 HTTP 429（额度不足，0/4 能力验证）；共享发布 HTTP 400，被服务端准入门禁拒绝，全站共享数仍为 0。Worker 9100 已受控重启。ModelScope 首个只读 Agent run 以 `AGENT_COMPLETE_FAILED` 结束：8/8 工具成功、0 次 `SEARCH_REJECTED`、5 次有 provider latency，TTFT 未测；根因是后端 `AgentRunFinishService.verifyCitations` 页码类型转换 `ClassCastException`，不是已证实的上游限流。修复与定向 PostgreSQL 回归已通过，待修复后重跑。
- [ ] **Agent 多轮稳定性 & 工具指标**：实跑多轮只读、并发工具与失败恢复，从 DB `agent_tool_invocation` 与事件流核算工具成功率、工具失败率、重复执行数（目标 0）及 UI 活动一致性。
- [ ] **人工介入率与审批闭环**：实跑至少 2 次写操作审批（1 次批准→恰好 1 条写入 + 动态流带 Agent 标识 + 未读更新；1 次拒绝→0 写入）、1 次澄清回复、1 次暂停后输入“继续”续跑，核算人工介入率与恢复成功率 100%。
- [ ] **流式连续性与个人上下文窗口**：实测流式回答首帧→落库零闪烁、回复下显示真实模型名；验证个人上下文窗口透传、`budget` 下发、Prompt Cache 命中率、Observation Masking / `CONTEXT_COMPACTED` 与 TTFT P50/P95。
- [x] **项目记忆架构 & RocketMQ 双向闭环**：使用 DeepSeek 验证 L1 记忆注入与 Redis 缓存命中；删除来源文档触发 `ai-memory-invalidation` 自动置 `SOURCE_REVOKED` 且下轮不召回；`ai-memory-extraction` 复用 run 模型生成防抖候选。此项不要求 Anthropic/Claude 服务商。
- [ ] **RAG & AI 规划真实流程**：实跑 RAG 多语料检索（含 Django TXT 与修复后的 PostgreSQL 17 PDF PITR 章节命中）、原文高亮引用、单文档聚焦胶囊、转交 Agent；实跑规划两阶段真实草稿生成与预览（不落库任务）。

### Sub-H · `bsk`（Edge）全站 36 个页面组件路由 / 二级页 / 弹窗 / 抽屉逐页截图审查（不抽样）
- [ ] **管理台 5 页 + 弹窗/Tab**：5 个页面及 Chat / Embedding / Reranker Tab 已截图；`/admin/users` 新建账号弹窗和模型编辑弹窗已检查。Reranker 测试弹窗因没有可测试档案未打开；管理台/工作台切换及侧栏状态仍待完整交互复核。
- [ ] **工作台、AI 设置与账号 6 页**：`/home`、`/settings/ai`（多列卡片 + 探针检测抽屉 + 共用编辑弹窗）、`/account`、`/notifications`、`/projects`（+ 新建弹窗）、`/invite/:code`。
- [ ] **项目域全页（20 页面组件路由 + 抽屉/弹窗）**：20 个路由均有桌面截图；已覆盖任务新建、文档上传/详情、知识引用、Agent 检查器/记忆/历史等二级态。项目当前 0 任务，`TaskDetailDrawer` 与编辑弹窗无法从现有数据打开；审批卡、飞书交互及部分空态/成功态仍待实测。
- [x] **公开认证 5 页 + 邀请页及窄屏视角**：6 个公开路由已在 InPrivate 中打开并截图；重置/验证页使用无 token 失效态，邀请页以无效占位码验证失败态；7 个核心页面 390×844 响应式截图已完成。有效邀请成功加入状态未实测。
- [x] 本轮已捕获的截图保存在 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots` 并逐张计算 SHA-256：58 张路由/二级截图 + 15 张既有补充图，共 73 张；中心复核 73/73 匹配。

---

## Wave 4 · 2026-12-03 初次交接状态（本轮重跑前）

本节记录本轮开始前的交接状态；后续修复、全量门禁和 T8 结果见 Wave 5。

- [x] **保留 AI 配置**：按用户要求保留全部个人与共享模型配置；验收未新增、删除、撤销或覆盖模型配置。用户自行更新了现有 ModelScope Key。
- [ ] 中心 Agent 逐项复核 Sub-G 真实指标与 Sub-H 全部截图（发现任何 UI 瑕疵、悬浮文字、滚动条异常、交互卡顿直接打回修复并补截）。
- [ ] 最终三栈门禁：前端全量通过（lint 0 errors / 46 warnings、typecheck、621 tests、build）；Worker 全量通过（1,070 passed / 4 skipped、Ruff、239 文件格式、mypy strict）；最新后端 `mvnw verify` 为 1,944 tests、0 failures、2 errors、423 skipped，错误来自 Testcontainers Docker 环境检测。需恢复 Java Testcontainers 对 Docker Desktop WSL socket 的连接后重跑后端全量门禁。
- [x] 同步更新 `README.md`、`docs/architecture.md`、`docs/capability-matrix.md`；在 `docs/acceptance-evidence/2026-12-02/full-site-and-ai-readiness/report.md` 落盘脱敏验收报告与外置截图 SHA-256 清单。T8 骨架成功，细节生成仍 `PLANNING_INTERNAL`，未确认或创建正式任务。
- [ ] 清理所有临时日志文件（含 `ai-collab-frontend/target/` 等未跟踪临时产物）、核对根目录无无关临时文件、验证工作区与提交历史无明文密码/密钥。
- [ ] 按 Conventional Commits 提交并推送 `dev`（严禁合并 `main`、严禁 force push）。

## Wave 5 · 2026-12-03 T8 修复、三栈门禁与交付收口

- [x] Worker 规划 REPAIR 将集合范围排序后序列化；Java 规划 attempt 租约校验绑定 `plid/aid` 与当前有效 attempt；Agent 活动统计不再把终态未启动的 `TOOL_CALL_PROPOSED` 计作失败。定向回归测试全部通过。
- [x] T8 新规划 `e5558ebd-9412-49a3-90aa-d0708099a5dd` 生成并保存为 `READY v4`；4 项负责人建议已采纳、未分配 0、active attempt=false、confirmed=false、确认记录 0。旧规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 仍为 `READY_WITH_ISSUES`。正式任务未创建。
- [x] 外置 T8 状态卡截图：`E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots\t8-planning-ready.png`，SHA-256 `ADC4E4588CCDE22EB617A9D403D0F2ECEDA9EED67437DB624CD28D2FA8CE0C3D`；BSK 会话已关闭。
- [x] README 所引用 12 张展示图均由 BSK 从当前 UI 重截并逐张散列，记录在 `docs/acceptance-evidence/2026-12-02/full-site-and-ai-readiness/ui-routes.md`。`/integrations` 是当前可用的项目 MCP 页面，README 图注已与实际页面一致。
- [x] 后端 Windows PowerShell 全量 `mvnw verify`：1,951 tests、0 failures、0 errors、23 skipped，`BUILD SUCCESS`。首轮 Redis Testcontainer 瞬时端口冲突后，定向测试 13/13 与第二轮完整 verify 均通过。
- [x] Worker：1,071 passed / 4 skipped；Ruff check、239 文件格式检查、strict mypy（106 个源文件）通过。前端：lint 0 errors / 46 warnings、typecheck 通过、92 个测试文件 / 622 tests 通过、build 成功。
- [x] T8 Worker 日志 9 个文件中 `lease_forbidden` / `TypeError` 命中数均为 0；模型配置保持不变，V1–V113 历史迁移无修改。
- [ ] 清理收尾：已移除 142 个 `target/**/*.log`、`PRODUCT.md`、Worker 临时启动器及 `.impeccable` 下文件；5 个历史非 UTF-8 日志和空目录壳的直接删除被自动审查按策略拒绝，均未暂存。凭据扫描命中 0、验收目录二进制文件 0、V1–V113 改动 0。
- [x] 本地实现提交 `29e2ce87` 已创建在 `dev`；它包含当时已暂存的 381 个路径。为遵守不改写历史要求，未拆分该提交。
- [x] 文档收尾提交 `3251c823` 已推送到 `origin/dev`；本轮没有合并 `main` 或 force push。
