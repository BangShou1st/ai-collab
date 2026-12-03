# AI Collab 全站前端统一改造与上线级 AI 服务验收设计

> **状态**：已定稿待实施（2026-12-02）<br>
> **基线**：`dev @ df3a9672` + 当前工作区改造（含 `V112`、`V113`、`AgentMessageResponse.modelName` 等）<br>
> **执行模式**：新对话采用 **「中心 Agent（编排 + 严格审查）+ 子 Agent（多路并行实现 + 并行实测/截图）」** 方式一轮做完；前端全程遵循 **`impeccable` skill**；全量校验后交付 `dev`（不动 `main`）。

> **后续架构说明**：本设计中的 AI 设置用途分配方案已被 [V114 多模型设计](ai-provider-multi-model-and-final-acceptance-2026-12-02.md)取代；当前设置页只管理服务商连接和模型，业务页面显式选择模型。

---

## §1 现状基线、前置条件与核心约束

### 1.1 当前代码与门禁基线
截至 2026-12-02 交接点，三端自动化门禁已验证通过：
- **后端**：`.\mvnw.cmd -B -ntp verify` 通过（332 套件 / 1914 项测试，0 failures / 0 errors / 23 skipped，`BUILD SUCCESS`）。
- **AI Worker**：`pytest` 1042 passed / 4 skipped（剔除宿主禁止变量后），`ruff format --check`、`ruff check`、`mypy --strict` 全通过。
- **前端**：`pnpm test` 79 文件 / 565 项通过 + 邮箱验证定向 2 项通过；`pnpm lint` 0 errors（64 warnings）；`pnpm build`（含 `vue-tsc -b`）通过。

### 1.2 本地后端恢复前置（强约束）
- 前序会话重启监听 `8090` 的本地后端时，因 `.env` 中 `APP_DB_PASSWORD` 为空/占位，且当前环境缺少 `INTERNAL_AI_ED25519_PRIVATE_KEY`，后端尚未拉起（`5173` Vite、PostgreSQL、Redis、MinIO 正常）。
- **工程红线**：静态代码修复、前端全站重构与单测可先行推进，**但真实模型实跑与 `bsk` 全站成功态截图验收必须在用户恢复本地有效配置拉起后端后执行**。绝不允许伪造签名密钥、改写用户 `.env`、覆盖现有业务数据或删容器卷。

### 1.3 验收环境与数据隔离约束
- **唯一验收账号**：系统管理员 `shitulelv`（显示名「诗途乐旅」；密码仅内存/安全通道使用，绝不写入仓库、报告或日志）。
- **唯一模型路由**：个人 AI 设置将 `KNOWLEDGE_CHAT`、`PLANNING`、`AGENT` 映射到全站共享「书生」（`deepseek-v4.1-flash-1017`），不改全站共享供应商配置。
- **唯一隔离项目**：仅使用中文验收项目「全站体验验收」，不触碰其他已有业务项目；Agent 实测主要验证只读、审批提案与安全写闭环（或在独立测试数据上验证后清理），规划只生成/预览草稿不误污染任务表。

---

## §2 上线级 AI 服务实测与简历级评估体系（核心验收重点）

本节定义上线前必须以**真实“书生”模型 + 真实 PG / Redis / RocketMQ / Python Worker / Java 控制面**跑稳并采集的 6 组核心指标。数据必须从真实库表（`agent_run`、`agent_tool_invocation`、`agent_message`、`agent_memory`、`project_event`、`ai_model_usage`）与运行日志直接核算，作为上线准入依据和简历可核验实测数据。

| 评估维度 | 核心指标（必测） | 真实数据核对口径与目标门槛 |
| --- | --- | --- |
| **1. 工具调用可靠性** | • 工具调用成功率 / 工具失败率<br>• 工具重复执行次数<br>• 账本与 UI 展示一致性 | • 连续执行 ≥ 10 轮多工具混合任务（只读 + 审批写 + 检索）<br>• 工具真实失败率（排除模型业务参数纠正）< 5%，账本 `agent_tool_invocation` **重复执行 = 0**<br>• UI 活动条数严格等于真实 invocation 数，不存在同调用拆成多行或终态误报失败 |
| **2. 人工介入率与审批安全** | • 写操作审批拦截率<br>• 审批前/后落库一致性<br>• 澄清与暂停-继续恢复率 | • 写业务数据工具 100% 触发 `WAITING_FOR_APPROVAL`（审批前目标表 **0 写入**）<br>• 批准后 **恰好写入 1 次**，拒绝后 **0 写入**<br>• `WAITING_FOR_USER_INPUT` 澄清回复与 `PAUSED` 输入“继续” 100% 从同 `runId` / LangGraph checkpoint 续跑成功；统计本轮样本的人工介入率（审批 + 澄清占比） |
| **3. 上下文与 Token 成本治理** | • Prompt Cache 命中率<br>• Observation Masking 生效<br>• `H/T/L` Compaction 效果<br>• TTFT P50/P95 与总耗时 | • `agent_run.cached_input_tokens / input_tokens_used` 实测并记录多轮增益<br>• 验证超过 2 轮的历史 `ToolMessage` 被折叠、超 2000 token 输出截断<br>• 在个人或档案配置较低窗口触发 `CONTEXT_COMPACTED`：记录压缩前/后 token 对比、检查器压缩次数展示与跨轮对话连贯性<br>• 实测流式首字延迟（TTFT）P50/P95 与单轮端到端耗时 |
| **4. 记忆与 RocketMQ 闭环** | • L1 记忆注入与 Redis 命中<br>• 来源变更自动失效延迟<br>• 自动候选抽取防抖 | • 确认 `agent_run.injected_memory_ids` 非空且 Redis `ai:memory:l1:{projectId}` 命中<br>• 更新/删除记忆来源文档 → `ai-memory-invalidation` 自动置 `STALE` / `SOURCE_REVOKED`、写修订审计并清除 L1 缓存 → 下一轮 Agent 不再召回（实测耗时）<br>• `AGENT_RUN_COMPLETED` 触发 `ai-memory-extraction` 15 分钟冷却锁生效且生成待审候选 |
| **5. RAG 知识问答真实质量** | • 检索引用忠实度<br>• 单文档聚焦胶囊切换<br>• 一键转交 Agent 接力 | • 在「全站体验验收」上传测试文档并建索引 READY<br>• 全项目流式问答正确返回带 `[S1]` 行内引用与原文高亮抽屉，无泄漏<br>• 从文档详情页跳入显示单文档聚焦胶囊，关闭后恢复全项目检索；尾部“转交 Agent”带入上下文 |
| **6. AI 任务规划真实闭环** | • 两阶段生成稳定性<br>• 校验与局部重生成 | • 使用“书生”完成骨架 → 细节两阶段真实生成，记录端到端耗时与 Schema 终检通过率<br>• 预览与局部编辑/版本保存正常；严格止步于草稿验收（不确认落库或仅在可控单测验证落库） |

---

## §3 后端与前后端协议隐藏 Bug 深度审查清单（实跑前清零）

> 以下命令与文件位置已对照当前源码实锤验证。

### Bug 1（P0）：Agent 生成过程文字“若隐若现” / 流式切换闪烁
- **根因 1 · 字段名错配**：Python [graph.py](file:///E:/project/ai-collab/ai-collab-ai-worker/src/ai_collab_worker/agent/graph.py#L457-L464) 发射 `MODEL_COMPLETED` 时键名为 **`toolCalls`**，而前端 [use-agent-workspace.ts](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/agent/use-agent-workspace.ts#L188) 与 [agent-activity.ts](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/agent/agent-activity.ts#L202) 读取 **`toolCallCount`**，导致 `finalAnswerReady` 恒为 `false`、中间思考活动识别失败。
- **根因 2 · 流式到持久消息竞态**：[use-agent-workspace.ts](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/agent/use-agent-workspace.ts#L191-L197) 与 [L785-L791](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/agent/use-agent-workspace.ts#L785-L791) 在终态到达后、持久 `ASSISTANT` 消息尚未合入 `messages.value` 时即清空 `contentPreview`，导致回复“先出现 → 突然消失 → 拉完接口又闪回”。
- **根因 3 · 整屏遮罩白屏**：首次恢复会话时 `v-loading="busy"` 覆盖整个工作区，导致骨架屏失效、整屏闪白。
- **根治方案**：
  1. Python `graph.py` 在 `MODEL_COMPLETED` payload 同时输出 `toolCallCount`（保留 `toolCalls` 向后兼容）、`provider`、`model`、`stepsUsed`、`toolCallsUsed`；
  2. 前端 `use-agent-workspace.ts` 与 `agent-activity.ts` 双字段兼容读取 `payload.toolCallCount ?? payload.toolCalls ?? 0`；
  3. 成功态 (`SUCCEEDED`) 下**严禁在持久 `ASSISTANT` 消息到达并写入 `messages.value` 前清空 `contentPreview`**；只有 `messages` watch 或 `loadMessages()` 确认包含 `runId` 对应的 `ASSISTANT` 消息后，才在同一个微任务周期原子释放 `contentPreview`；失败/取消/暂停仅当无最终持久回答时清预览；
  4. 流式预览卡片与持久 `ASSISTANT` 消息使用完全一致的白底消息卡片结构与间距，彻底去掉 `busy` 全屏遮罩，改为局部骨架屏。

### Bug 2（P0）：个人上下文窗口未传入 `AgentRunContextService`（刚核实真 Bug）
- **根因**：`V113__personal_ai_context_window.sql` 已给 `user_ai_provider` 加了 `context_window_tokens`，[ModelWindowResolver.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/runtime/ModelWindowResolver.java#L34-L39) 也写了 5 参重载 `resolve(..., personalContextWindowTokens)`，**但 [AgentRunContextService.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/application/internal/AgentRunContextService.java#L258-L259) 仍只调用了 4 参 `modelWindows.resolve(providerType, baseUrl, apiPath, modelName)`！** 导致用户在个人 AI 设置配置的上下文窗口在真实 Agent 运行中完全未生效，始终回落 50,000 保守模式。
- **根治方案**：检查 `UserAiProvider` 实体/投影是否已携带 `contextWindowTokens()`，修正 `AgentRunContextService.contextBudget(...)` 传入 `provider.contextWindowTokens()`，并补充集成/单元测试验证“个人配置窗口优先于保守回退并正确下发 `H/T/L`”。

### Bug 3（P1）：历史助手消息真实模型名展示
- 删除 Agent 顶部与 `activeRun` 绑定的全局模型状态芯片（含“模型未读取”文案）；
- 核实后端 `AgentMessageResponse.modelName`（见 [AgentMessageResponse.java](file:///E:/project/ai-collab/ai-collab-backend/src/main/java/com/shitulelv/aicollab/agent/api/dto/AgentMessageResponse.java#L17)）按各条消息关联的 `runId` 从持久化快照/模型账本返回真实模型名，并在每条 `ASSISTANT` 白底消息卡底部稳定展示（绝不拿当前选中模型代填历史回复）。

### Bug 4（P1）：Agent 样板页剩余细节收口
- **键盘与弹层**：`Enter` 发送、`Shift+Enter` 换行（IME 中文输入法 `isComposing` 期间不误发）；点击外部区域自动关闭 `/` 与 `@` 弹层；
- **状态与澄清去重**：等待用户输入（`WAITING_FOR_USER_INPUT`）时在主对话流直接显示 Agent 实际提出的澄清问题（解析控制标记），删除底部重复蓝色横幅与标题旁重复蓝色阶段词；顶部失败横幅收紧为独立、紧凑的暖朱红主题状态条；
- **执行过程分层**：运行中展开、进入终态自动收起，视觉层级与间距对齐 Codex 风格。

---

## §4 全站设计语言、`impeccable` 前端 Skill 规范与三大核心痛点根治

### 4.1 Agent 样板页确立的全站设计 DNA
- **色彩基调**（见 [tokens.css](file:///E:/project/ai-collab/ai-collab-frontend/src/styles/tokens.css)）：暖纸白画布 `#ece8de`、主表面 `#f8f5ed`、抬升卡片 `#fffdf7`、石墨文字 `#1c1d1a` / 次级 `#55574f`、藏蓝主操作 `#2457a8`、暖朱红危险/失败 `#b63128`（柔和底 `#f7e5e1` / 边框 `#d4aaa2`）、`1px solid #d4cfc1` 细边。
- **空间与组件原则**：`--radius-card: 12px`、`--radius-dialog: 14px`、低对比精细滚动条、适度页面留白与清晰对齐；删除重复的项目名眉题和“用户一眼就懂”的说明书式冗余文案；**全局禁止使用老式大块蓝底提示与古早灰色空白插画**。

### 4.2 强制 `impeccable` 前端 Skill 工作流
1. 开工前主线与所有前端子 Agent 必须阅读 `C:\Users\32962\.gemini\config\skills\impeccable\SKILL.md`；
2. 执行 `& "C:\Users\32962\.gemini\config\skills\impeccable\scripts\impeccable.cmd" context` 加载项目上下文（若 launcher 报错，按技能降级规范先声明后直接读 `PRODUCT.md` 与 surface brief）；
3. 操作型工作台/表单页加载 `Operate` 规范，文档/对话阅读区加载 `Read` 规范；每次 UI 编辑前必须阅读 `reference/craft-floor.md`；
4. 所有前端页面改完后运行一次 `impeccable` detector 扫描并解决可处理问题，同时按 `AGENTS.md §9` 在最终提交前妥善处理根目录临时产出（确保不把未批准的杂项留在代码库）。

### 4.3 三大核心前端痛点根治方案

#### 痛点 1 · 合并 `AppShell.vue` 与 `AdminShell.vue`，根治管理员导航割裂
- **现状根因**：[App.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/App.vue#L34-L39) 根据路径前缀硬切换 `AdminShell.vue`（`240px` 不可折叠、顶部带蓝渐变 `Admin` 徽章）与 `AppShell.vue`（`248px` 可折叠、带工作区/智能/项目导航），来回点击导致整棵布局树销毁闪烁。
- **统一改造**：
  - 将 `AdminShell.vue` 能力收编进唯一的连续外壳 `AppShell.vue`（`App.vue` 统一渲染 `AppShell`）；
  - 当 `auth.currentUser?.systemAdmin` 为 `true` 时，在侧栏顶部渲染清晰的 **「工作台 / 管理台」分段切换器**；点击仅在侧栏内部平滑切换菜单组（管理员菜单：`平台概览`、`账号管理`、`AI 供应商`、`通知中心`、`系统设置`），侧栏宽度（`248px` / 折叠 `72px`）、纸白表面、用户底栏 **100% 原地保留不重建**；
  - 彻底移除 `AdminShell.vue` 的蓝渐变 `Admin` 徽章、独立移动顶栏与重复退出逻辑。

#### 痛点 2 · 彻底重做 AI 设置页并统一用户 / 管理员 Provider 配置
- **源码实锤问题**：
  1. [ProviderFormDialog.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/ai/ProviderFormDialog.vue#L382-L413) 把 `上下文窗口`、`单次输出上限`、`温度`、`服务地址`、`接口路径`、`能力` 全部埋进默认折叠的「高级设置」最下面，用户添加模型根本注意不到能配上下文窗口；
  2. [AdminAiProvidersView.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/admin/AdminAiProvidersView.vue#L539-L680) 单独维护了一套 140 行的冗长 `<el-dialog>`，充斥英文括号（`Max Output Tokens`、`Context Window Tokens`）与大段解释文案，和个人弹窗两套逻辑两套样式；
  3. [UserAiSettingsView.vue](file:///E:/project/ai-collab/ai-collab-frontend/src/modules/ai/UserAiSettingsView.vue#L376-L455) 存在默认 `<el-empty>`（L376）、裸输出 `OPENAI_COMPATIBLE` 和原始能力码 `CHAT`/`NATIVE_TOOLS`（L388/L393/L435，未用 `capabilityLabel`）、个人模型行看不到已配的上下文窗口、底部存在古早蓝色 `i` 图标 `<el-alert show-icon>`（L450）。
- **统一方案**：
  - **一套共享 `ProviderFormDialog`（个人与管理员共用）**：
    - 第 1 区「基础接入」：名称、服务商、API Key、模型 ID + 一键发现模型；
    - 第 2 区「模型容量与能力」（**默认显式展开，两列紧凑布局**）：**上下文窗口**（支持手填 + `32K / 64K / 128K / 200K` 快捷预设芯片）、**单次输出上限**、**采样温度**、中文能力标签勾选；
    - 第 3 区「端点高级配置」（默认折叠）：服务地址、接口路径、重复 `/v1` 警告与一键修正；
    - 管理员模式仅通过 `mode="admin"` prop 追加「窗口核实来源」字段与对应保存适配器，其余校验/样式/元数据自动填充 100% 统一；
  - **页面重排**：`UserAiSettingsView.vue` 与 `AdminAiProvidersView.vue`（含 `EmbeddingAdminContent.vue`、`RerankerAdminContent.vue`）全面改用统一暖纸白卡片、中文能力徽标、显式上下文窗口徽章（如 `128K 上下文`），彻底清零裸英文枚举、`el-empty` 与蓝底 `el-alert`。

#### 痛点 3 · 全站“古老样式”全量清扫实锤清单（100% 排查结果）
1. **升级 `shared/EmptyState.vue`，100% 消灭全站 14 处古早灰蓝 `<el-empty>`**：
   - 将 `EmptyState.vue` 升级为暖纸白主题极简空态（克制细线几何图标 + 居中标题 + 简洁副文案 + 可选主行动按钮，零 Element 默认灰蓝卡通盒子）；
   - 全量替换以下 **12 个文件 / 14 处** `<el-empty>`：
     `DashboardView.vue`（×3）、`UserAiSettingsView.vue`、`AuditLogView.vue`、`KnowledgeSourceView.vue`、`NotificationView.vue`、`ProjectActivityView.vue`、`DependencyGraphView.vue`、`GanttView.vue`、`MemberLoadView.vue`、`PlanComparisonView.vue`、`TaskDetailDrawer.vue`、`WeeklyReportView.vue`。
2. **全量审查整改 21 个文件 / 42 处 `<el-alert>` 与古早蓝色 `i` 标志提示**：
   - **禁止**再出现 Element Plus 默认蓝色圆形 `i` 图标 + 大块浅蓝背景条；
   - 新增或统一暖纸白轻量提示条样式（中性信息提示用 `--color-surface-raised` + `--color-border` 细边 + 克制文字；警告用 `--color-warning-soft`；危险/错误用暖朱红 `--color-danger-soft` + `--color-danger-border`）；
   - 逐个清理/替换：
     `AccountView.vue`(3)、`AdminAiProvidersView.vue`(1)、`EmbeddingAdminContent.vue`(1)、`AgentMemoryDrawer.vue`(3)、`RunStatusCard.vue`(1)、`CapabilitySuitePanel.vue`(2)、`ProviderFormDialog.vue`(2)、`UserAiSettingsView.vue`(1)、`ForgotPasswordView.vue`(1)、`LoginView.vue`(1)、`RegisterView.vue`(2)、`ResetPasswordView.vue`(4)、`VerifyEmailView.vue`(2)、`DocumentView.vue`(4)、`KnowledgeView.vue`(1)、`KnowledgeSourceView.vue`(3)、`PlanningView.vue`(3)、`InvitationAcceptView.vue`(1)、`ProjectActivityView.vue`(1)、`ProjectIntegrationsView.vue`(1)、`ProjectListView.vue`(1)、`ProjectMembersView.vue`(1)、`MemberLoadView.vue`(1)、`MilestoneView.vue`(1)、`PlanComparisonView.vue`(1)、`TaskCenterView.vue`(3)、`TaskDetailDrawer.vue`(2)。
3. **清理残留装饰渐变与网格背景**：
   - 清理 `AuthLayout.vue:56,94`、`auth-card.css:27,128,139`、`OnboardingGuideCard.vue:228,246,278,339`、`AdminShell.vue:290`、`MaintenanceView.vue:60`、`styles.css:326`，统一为暖纸白纸面与克制实色强调。
4. **全站 22 个 `<el-dialog>` / `<el-drawer>` 规范统一**：
   - 在 `element-overrides.css` 统一弹窗/抽屉圆角（`14px`）、暖纸白表面、头部分割线、顶部对齐表单与底部操作区间距，确保所有二级弹窗、抽屉在桌面与窄屏下视觉同源。

---

## §5 全站 35 个页面组件路由 / 67 组件 6 批次全覆盖清单（不抽样）

| 批次 | 覆盖范围（全部视图、二级子视图、Tab、弹窗与抽屉） |
| --- | --- |
| **Batch 1 · 外壳与通用基础件** | `App.vue`、合并 `AppShell.vue` + `AdminShell.vue`、`EmptyState.vue`、`PageHeader.vue`、`ToolWorkspaceHeader.vue`、`StatusBadge.vue`、`MaintenanceAdminBanner.vue`、`MaintenanceView.vue`、`element-overrides.css`、`styles.css`、`v211.css` |
| **Batch 2 · AI 核心工作台（样板对齐）** | `AgentView.vue` + 全套子组件（`ActivitySummaryBar` / `ActivityGroupList` / `AgentApprovalCard` / `AgentContextChips` / `AgentMemoryDrawer` / `AgentPlanningCards` / `RunStatusCard`）、`KnowledgeView.vue`（完全复用 Agent 工作区骨架/Composer/白底消息卡 + 引用抽屉）、`PlanningView.vue` + `PlanningEventTimeline` / `PlanningIssuePanel` / `PlanningReflectPanel` + 创建/保存版本弹窗 |
| **Batch 3 · AI 设置与管理员全 5 页** | 统一 `ProviderFormDialog.vue`、`UserAiSettingsView.vue`、`CapabilitySuitePanel.vue`、`AdminOverviewView.vue`、`AdminUsersView.vue`（+ 新建账号弹窗）、`AdminAiProvidersView.vue`（+ 弹窗 + `EmbeddingAdminContent` + `RerankerAdminContent` + Reranker 测试弹窗）、`AdminNotificationsView.vue`、`AdminSettingsView.vue` |
| **Batch 4 · 工作台与项目治理（7 页）** | `HomeView.vue` + `OnboardingGuideCard.vue`、`ProjectListView.vue`（+ 新建/编辑弹窗）、`DashboardView.vue`（3 个空态 + 加载/重试）、`ProjectMembersView.vue`（+ 邀请弹窗）、`ProjectActivityView.vue`、`ProjectIntegrationsView.vue`（+ MCP 配置弹窗）、`AuditLogView.vue` |
| **Batch 5 · 任务执行与分析洞察（10 视图）** | `TaskCenterView.vue`（看板 `TaskBoardCard` / 列表 `TaskListView` / 甘特 `GanttView` / 日历 `CalendarView` / 依赖图 `DependencyGraphView` + 新建/编辑/批量弹窗）、`MilestoneView.vue`（+ 里程碑弹窗）、`TaskDetailDrawer.vue`、`MemberLoadView.vue`、`WeeklyReportView.vue`、`RiskAnalysisView.vue`、`PlanComparisonView.vue` |
| **Batch 6 · 文档、知识源、账号与认证（11 页）** | `DocumentView.vue`（+ 上传弹窗 + 文档详情抽屉 + `DocumentBodyReader`）、`KnowledgeSourceView.vue`（+ 飞书源/连接弹窗 + 已同步文档抽屉）、`AccountView.vue`、`NotificationView.vue`、`LoginView.vue`、`RegisterView.vue`、`ForgotPasswordView.vue`、`ResetPasswordView.vue`、`VerifyEmailView.vue`、`InvitationAcceptView.vue` + `AuthLayout` / `AuthBrandSide` / `AuthIllustration` |

---

## §6 「中心 Agent + 子 Agent」4 波次并行编排与交付门槛

新对话采用 **中心 Agent 编排审查 + 子 Agent 并行实施/实测**，严格按文件所有权边界划界，杜绝并发改写同一文件：

| 波次 | 并行分工（零文件冲突） | 中心 Agent 审查与放行门禁 |
| --- | --- | --- |
| **Wave 1 · 底座修 Bug 与外壳统一** | • **Sub-A（后端 & Worker 协议修复）**：修 Python `graph.py` `MODEL_COMPLETED` 的 `toolCallCount`/模型/步数上报；修 Java `AgentRunContextService.java:258` 个人上下文窗口透传；核实 `AgentMessageResponse.modelName`；补单测并跑后端定向测试 + Python 全量 `pytest`/`ruff`/`mypy`。<br>• **Sub-B（全局外壳 & 基础件）**：先跑 `impeccable context` 并读 `craft-floor.md`；合并 `AppShell` + `AdminShell`；升级 `EmptyState.vue`、暖纸白提示条样式与 `element-overrides.css` 弹窗/抽屉覆写；清理 `styles.css` 残留网格。 | 核对 `Sub-A` 单测/契约测试全绿；在浏览器或本地 `vite` 实测管理员/普通工作台切换无割裂。放行 Wave 2。 |
| **Wave 2 · 4 路并行全站统一重构** | • **Sub-C（AI 工作台）**：收官 `AgentView` 流式零闪烁与剩余交互 + `KnowledgeView` 与 `AgentView` 同构 + `PlanningView` 统一（文件限定 `modules/agent/`、`modules/knowledge/`、`modules/planning/`）。<br>• **Sub-D（AI 设置 & 管理员）**：统一共享 `ProviderFormDialog` + `UserAiSettingsView` + `Admin*` 5 页与子组件（文件限定 `modules/ai/`、`modules/admin/`）。<br>• **Sub-E（工作台、项目治理与任务洞察）**：改造 Batch 4 + Batch 5 全量页面与弹窗抽屉（文件限定 `modules/home/`、`modules/project/`、`modules/dashboard/`、`modules/audit/`、`modules/work/`）。<br>• **Sub-F（文档、知识源、账号与认证）**：改造 Batch 6 全量页面与弹窗抽屉（文件限定 `modules/document/`、`modules/knowledge-source/`、`modules/account/`、`modules/notification/`、`modules/auth/`）。 | ① 全局检索 `<el-empty` 必须 **0 命中**；② 检查全部 `<el-alert>` 已去除古早蓝色 `i` 标志；③ 跑 `pnpm lint`（0 error）+ `pnpm typecheck` + `pnpm test` + `pnpm build` 全绿；④ 跑 `impeccable` detector 复核；⑤ 确认全部相关路由 Vitest 同步更新通过。 |
| **Wave 3 · 并行实机验收（待后端 8090 恢复后）** | • **Sub-G（上线级 AI 服务实测与评估）**：以 `shitulelv` + 共享“书生” +「全站体验验收」实跑 §2 的 6 组 AI 核心场景（多轮工具、审批写闭环、澄清/暂停继续、Cache 与 Compaction、RocketMQ 记忆保鲜、RAG、规划草稿），从 DB 账本提取工具失败率、人工介入率、TTFT 等真实指标。<br>• **Sub-H（`bsk` 全站逐页截图审查）**：根据源 `router.ts` 覆盖 **35 个带组件的路由条目（29 个登录态页面、6 个公开页）+ 单独记录的任务视图状态 + 二级视图 + 全部可达弹窗/抽屉 + 窄屏视角**，检查排版/状态/留白/文案/控制台报错并外置截图。 | 中心 Agent 亲自逐张检视关键页面截图（AI 设置、管理员切换、Agent 流式/审批/检查器、RAG、任务看板/抽屉、空态/错误态）及数据库账本，不达标直接打回对应子 Agent 重修重测。 |
| **Wave 4 · 终极门禁与 `dev` 交付** | 中心 Agent 统一执行：清理临时测试个人模型并恢复全站共享「书生」→ 复跑三端全量最终门禁（`.\mvnw.cmd -B -ntp verify` / Python / 前端四连）→ 同步 `README.md`、`docs/architecture.md`、`docs/capability-matrix.md` → 文本验收报告落盘 `docs/acceptance-evidence/2026-12-02/full-site-and-ai-readiness/report.md`（截图外置 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots` 并登记 SHA-256）→ 清理临时产物与日志 → 提交并推送 `dev`（不动 `main`）。 | 一切数据只写实测观察值，不伪造未验证结论。 |

---

## 7. Wave 2.5：实机验收暴露的深度 UI / 交互缺陷与强制返工规范（2026-12-02 增补）

Wave 2 初版仅通过了静态模块测试，在真机浏览器（`http://localhost:5173`）肉眼验收中暴露出 **5 大系统性视觉与交互缺陷**。本节作为 **Wave 2.5（必须在 Wave 3 最终截图前全部闭环）** 的硬标准，任何子 Agent 交付前必须通过 `bsk` 真机截图自查。

### 7.1 全站表面层级、页头与容器宽度统一（彻底消除“文字悬浮在最底色上”与“右侧大面积留白”）

- **根因诊断**：
  1. `AgentView.vue` 采用全宽布局（`padding: 16px 24px; gap: 12px;`）+ 独立暖白圆角标题栏（`.tool-workspace-header`：`border: 1px solid var(--color-border); border-radius: var(--radius-card); background: var(--color-surface);`）+ 暖纸主体工作区卡片，视觉精致且层次分明。
  2. 其余 25+ 页面仍沿用裸浮在 `--color-page`（`#ece8de`）上的无背景 `.page-header`（且 `UserAiSettingsView`、`DashboardView`、`PlanningView`、`CalendarView`、`TaskCenterView` 等甚至缺失副标题解释）；`styles/v211.css:62-72` 还将 `.dashboard-section.el-card` 与 `.stats-card.el-card` 强制改为 `background: transparent; border: 0;`，导致大段文字与表格直接裸浮在最低底色上。
  3. 容器宽度全站分裂为 5 套标准：`AgentView`（100%）、`.workspace-page`（`1240px`）、`UserAiSettingsView` 的 `.ai-settings-narrow`（`styles.css:202` `max-width: 960px` 且左对齐不居中，导致 1440px/1920px 宽屏下右侧凭空空出 300–600px）、管理端 5 页混用 `1000px` / `1200px` / `1320px` 且全部绕过 `PageHeader` 手写 `.page-head` / `.overview-header`。
- **强制规范**：
  1. **统一页宽与外围留白**：全站工作区（含管理台）统一采用 `padding: 16px 24px 32px` 与 `width: 100%; max-width: 1440px; margin: 0 auto`（全屏对话型工作台 `AgentView` / `KnowledgeView` 使用 `width: 100%; max-width: none; padding: 16px 24px`）；**彻底删除 `.ai-settings-narrow` 及管理端各页私自写死的 `1000px`/`1200px` 窄容器**。
  2. **统一「暖纸标题卡头」**：升级 `shared/PageHeader.vue` 使其与 `AgentView` 的 `ToolWorkspaceHeader` 保持完全一致的暖纸圆角卡片头语言（`min-height: 58px; padding: 12px 18px; border: 1px solid var(--color-border); border-radius: var(--radius-card); background: var(--color-surface);`；主标题 `18px` 粗体 + 副标题一句话解释 `13.5px` 次级灰 + 右侧主操作区）。**全站所有一级与二级页面（含全部 5 个管理端页面）统一改用 `PageHeader` / `ToolWorkspaceHeader`，每个页面必须提供精准的一句话副标题解释**。
  3. **消除裸浮文字**：移除 `v211.css:62-72` 对 `.dashboard-section.el-card` / `.stats-card.el-card` 的去底色规则；所有页面的数据区、摘要区、筛选条、表格区、列表区均须落在 `--color-surface`（`#f8f5ed`）或 `--color-surface-raised`（`#fffdf7`）+ `1px solid var(--color-border)` 圆角卡片内，绝不允许正文/列表/表单项直接悬浮在 `--color-page` 底色上。

### 7.2 RAG 知识问答页（`KnowledgeView.vue` + `use-knowledge-view.ts`）与 `AgentView` 1:1 架构对齐

- **根因诊断**：
  1. `KnowledgeView.vue` 的 `<style scoped>` 堆叠了 3 层不同时期的互殴覆盖补丁（L308–421 / L423–447 / L449–511），L423 覆盖成 `padding: 0; height: 100dvh;`，外围留白与圆角卡片头荡然无存。
  2. **滚动条位置错误**：L427/L472 将 `overflow-y: auto` 与 `max-width: 1040px; margin: 0 auto` 写在同一 `.message-area` 容器上，导致宽屏滚动条悬在页面中间而非贴紧右边缘。
  3. **左侧会话栏粗糙**：不能折叠、未按时间分组（今天 / 7 天内 / 更早）、新建按钮藏在标题右侧且 `v-if="sessions.length"` 才出现、每行 hover 直接裸露「重命名 / 删除」按钮。
  4. **新建会话与首问交互缺陷**：无会话时不能像 Agent 那样直接输入提问（被迫先点“创建问答会话”）；提问时未把用户问题乐观上屏，且首问结束后 `renameSession()`（`use-knowledge-view.ts:432`）每次都弹突兀的 `ElMessage.success('会话已重命名')` 提示。
- **强制规范**：
  1. **清理 3 层补丁 CSS，1:1 复用 `AgentView` 工作台骨架**：`padding: 16px 24px; gap: 12px;` + 暖纸圆角 `ToolWorkspaceHeader` + 圆角双栏主体（左 `240px` 可折叠会话栏 + 右对话主区）。
  2. **修复滚动容器结构**：严格采用外层 `.messages-wrap > .messages { width: 100%; overflow-y: auto; }`（滚动条紧贴右边界 + 细滚动条）+ 内层 `.messages-content { width: min(100%, 1040px); margin: 0 auto; }`（消息居中限宽），补齐「向上翻看历史不强制拉回 + `查看新内容 ↓` 胶囊」。
  3. **左侧会话栏 1:1 对齐 Agent**：顶部标题 + `Fold`/`Expand` 收起按钮 + 全宽 `+ 新建会话` 按钮 + 时间分组（今天 / 7 天内 / 更早）+ 每行采用 `MoreFilled` 下拉溢出菜单（重命名 / 删除）。
  4. **真·草稿模式（首条消息才落库）与丝滑提问**：首次进入或点击「新建会话」直接进入草稿态并展示居中欢迎区 + 直接可用的底部输入框；用户发送首条消息时**先乐观渲染用户气泡与流式回复卡**，静默创建会话并自动命名（**静默更新标题，绝不弹“会话已重命名” toast**）。
  5. **文档聚焦体验对齐**：在输入卡左下角提供 `@` 文档聚焦选择器 + 顶部聚焦文档胶囊（支持从文档详情页「问此文档」直达），与 Agent 保持完全一致的交互习惯。

### 7.3 侧边导航栏（`AppShell.vue` + `styles.css` + `v211.css`）精致化与层级高亮重构

- **根因诊断**：
  1. 分组展开图标使用实心粗三角 `<CaretBottom />`（`AppShell.vue:415`），视觉陈旧；父项左侧跳转与右侧箭头被拆成两个割裂热区。
  2. 父级激活态（`v211.css:33`）仅改变文字颜色，无任何背景底纹或左侧标识；当分组收起而子路由处于激活态时，整棵侧边栏看不见任何高亮定位块。
  3. 顶部已有「工作台 / 管理台」分段切换器，但 `AppShell.vue:378-384` 在「工作区」内又重复渲染了一个「管理后台」入口，底部用户下拉菜单（L475–476）再次重复；`switchWorkspaceMode`（L102）用 `route.path` 与含 query 的 `lastWorkspacePath`（`route.fullPath`）比较存在边界缺陷。
- **强制规范**：
  1. **精致展开指示器与统一行容器**：将 `CaretBottom` 替换为纤细线性 `ArrowRight`（13px，展开态平滑旋转 `90deg`）；将 `.side-parent-row` 作为完整圆角交互行统一 hover 背景与高亮态，消除文字与箭头间的割裂感。
  2. **清晰的父子两级高亮层次**：
     - 当子项命中当前路由时：父分组行（`.side-parent-row`）显示明确但柔和的次级高亮（展开态：淡钴蓝底纹 `rgba(36, 87, 168, 0.07)` + 左侧 `2.5px` 钴蓝竖条 + 图标/文字着 `--color-primary-hover`；收起态：升级为主高亮 `--color-primary-soft`，确保无论展开还是收起，用户一眼就能定位当前所属大类）。
     - 激活子项保持 `--color-primary-soft` 胶囊主高亮 + 粗体，与父级形成清晰主次层次。
  3. **清理重复入口与路径比较修复**：删除工作区导航中重复的「管理后台」菜单项（顶部「工作台 / 管理台」分段切换器为唯一主切换入口；品牌副标题保持恒定不跳变）；修复 `switchWorkspaceMode` 统一使用 `route.fullPath` 比较。

### 7.4 AI 设置页（`UserAiSettingsView.vue` / `AdminAiProvidersView.vue`）多列网格重构与 `CapabilitySuitePanel` 探针 Bug 修复

- **根因诊断**：
  1. `UserAiSettingsView.vue:322` 套用 `.ai-settings-narrow`（`960px` 左对齐）且全站共享模型（`.shared-provider-cards`）与个人模型（`.model-rows`）全部单列纵向堆叠，右侧大面积空白、单行拉得极长、视觉松散。`AdminAiProvidersView.vue` 同样单列堆叠且未用统一页头。
  2. **`CapabilitySuitePanel.vue` 致命交互 Bug**：L36–46 `watch(() => [props.provider.id, props.provider.updatedAt], ...)` 监听 `updatedAt` 并调用 `suite.reset()`。当检测完成后 `emit('completed')` 触发父级 `userAiApi.list()`，由于后端写回能力声明更新了 `updatedAt`，`watch` **立即触发 `suite.reset()` 把刚刚自动展开的检测结果瞬间清空消失**！
  3. **探针动效与空间占用糟糕**：每次点击「检测并配置」都要弹出 `ElMessageBox.confirm` 阻塞确认；检测过程无流畅进度条/旋转加载态，展开后把一张臃肿的原始 HTML 表格硬塞在卡片里，严重破坏卡片网格高度一致性。
- **强制规范**：
  1. **响应式多列卡片网格**：
     - 去除 `.ai-settings-narrow`，占满统一工作区宽度；
     - 此处旧版「用途分配」设计已由 V114 多模型方案取代；AI 设置只维护服务商连接与下属模型，问答/规划/Agent 页面显式选模。
     - 「全站共享模型」、「你的模型」及管理端「对话模型」统一改为 **响应式多列卡片网格**（`grid-template-columns: repeat(auto-fill, minmax(340px, 1fr)); gap: 14px;`），桌面宽屏一行展示 2–3 张等高对齐的精炼卡片，卡片信息分层清晰（头部：名称 + 协议/共享/启用徽章；中部：模型 ID + 上下文窗口 + 能力标签 + 紧凑探针摘要点；底部：主次分明的操作栏）。
  2. **修复 `CapabilitySuitePanel` 闪清 Bug 并重做交互动效**：
     - 修复 `watch`：仅在 `props.provider.id` 变化（或当前未展示本轮刚完成的结果且非刚完成回流）时重置，**绝不允许刚完成的检测结果被 `updatedAt` 刷新清空**；
     - 移除每次点击必弹的阻塞式 `ElMessageBox.confirm`，改为点击即启动（或轻提示），配合**流畅平滑进度条 + 旋转状态图标 + 逐项步进过渡动画**；
     - 卡片内仅保留紧凑一行能力摘要（4 个能力状态点 + 一键「检测」/「查看报告」按钮），点击后在右侧轻量 `<el-drawer>` 中展示完整实时步进过程、首字延迟与落库证据，保持外部多列网格始终整齐美观。

### 7.5 其他二级页、弹窗与交互全局扫雷（以 `bsk` 真机截图为准）

- `PlanningView.vue`：替换原始 `▼`/`▶` 字符为线性旋转 `ArrowRight` 图标；摘要/假设/风险与里程碑任务树全部归入清晰的暖纸表面分层。
- 全部 5 个管理端页（`AdminOverviewView`、`AdminUsersView`、`AdminAiProvidersView`、`AdminNotificationsView`、`AdminSettingsView`）：全部改用统一 `PageHeader`（含副标题）与统一全宽容器，彻底消除管理台与工作台的视觉割裂。
- 全部列表/表格/详情抽屉/新建弹窗（任务中心、甘特、日历、依赖图、里程碑、项目概览、项目列表、文档库、知识源、成员、集成、日志、通知、账号）：逐页用 `bsk` 实机打开并检查底色分层、留白节奏、空态、筛选条、滚动条、hover/active 交互与弹窗表单对齐，发现任何一处割裂或交互卡顿当场修复。

### 7.6 RAG 检索排序专项修复（PostgreSQL 17 PDF PITR 问答）

- 定位并修复 PostgreSQL 17 官方 PDF 中 PITR 问答未能稳定命中正确章节的检索排序/召回问题（排查混合检索向量/BM25 权重、Reranker 阈值/分数归一化、PDF 切块上下文边界或 Query Planning 改写丢词），补充回归测试并通过实机问答验证命中准确章节与真实引用。
