# 全站与 AI 服务收官验收记录

- 日期：2026-12-02（Asia/Shanghai；收官更新：2026-12-03）
- 状态：**T8 修复后完整草稿验收通过；后端、Worker 与前端最新全量门禁均通过**。T1–T7 的历史实测边界与 T8 的新旧规划状态分列记录；个人与共享模型配置保持原样。
- 分支：`dev`。所有既有个人与共享模型配置均保留，未改动 `main`。
- 证据范围：本报告、[AI 实测准备与 SQL 核验计划](ai-run-plan.md)、[UI 路由与截图 SHA-256 清单](ui-routes.md)。所有二进制截图均在仓库外。

## 验收摘要

| 项目 | 结果 | 证据 / 限制 |
|---|---|---|
| RAG 长答和流并发加固 | PASS / PARTIAL | Java 截止时间 180 秒、流执行器 16 线程且队列上限 32；Worker provider read timeout 240 秒、15 秒 SSE 注释心跳，并覆盖取消清理。Django 长答、PITR 引用和 A/B 并发已实测成功；PITR 页面执行摘要与数据库 invocation 计数仍有一项差异。 |
| 后端门禁 | PASS（Windows PowerShell 全量复跑） | `mvnw verify`：1,951 tests，0 failures、0 errors、23 skipped，`BUILD SUCCESS`；一次前序复跑的 Redis Testcontainer 端口冲突由目标测试 13/13 及全量复跑确认未复现。 |
| Worker 门禁 | PASS（2026-12-03 全量复跑） | `pytest`：1,071 passed，4 skipped；Ruff check 通过、239 文件格式检查通过、`mypy --strict`（106 个源文件）通过。 |
| 前端门禁 | PASS（2026-12-03 全量复跑） | lint 0 errors / 46 warnings；typecheck 通过；92 个测试文件、622 tests 通过；build 通过（Vite 报告有 bundle size 提示）。 |
| Impeccable detector | 有 1 项既有提示 | `ai-collab-frontend/src/styles/tokens.css:2` 报 `overused-font`（Inter）；与 P5 记录一致。 |
| UI 路由/窄屏 | PASS（个别业务成功态未覆盖） | 覆盖 35 个组件路由、一个额外视图状态、7 张窄屏状态与 8 个二级状态；外置截图及 SHA-256 清单见 `ui-routes.md`。 |
| AI 真实业务验收 | T1–T7 按场景列出；T8 PASS（新草稿） | T2 原 PITR run 的 25/25 工具 invocation 成功；前端对终态未执行提案的计数逻辑已修正并有回归测试。T8 新规划 `e5558ebd-9412-49a3-90aa-d0708099a5dd` 为 `READY v4`、未确认；原规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 仍为 `READY_WITH_ISSUES`。 |

## Step 1 · RAG 超时和并发加固

- Java QA deadline 从 90 秒提升到 180 秒；流执行器固定 16 个线程、队列有界为 32，新增第三条并发流不再等待前两条释放线程的测试。
- Python QA provider read timeout 为 240 秒；Worker 在上游静默期间每 15 秒输出 SSE 注释帧，断连时取消并回收上游读取任务。
- Java 定向测试 10/10 通过；Worker 定向测试 19/19 通过。Worker 全量测试与后端完整 verify 结果见摘要。
- 首个真实 Agent run 暴露引用页码类型转换 `ClassCastException`；已将 PostgreSQL JSON 页码文本安全解析为精确整数，并新增 PostgreSQL 集成回归测试（1/1 通过）。后端已按 `dev.ps1` 重启加载修复。
- 后端已通过 `dev.ps1` 受控重启并运行更新代码；Worker 9100 已由仓库脚本受控重启，PID 15836 于 2026-12-02 21:01:57 启动，`/healthz` 返回 `ok`。
- Ollama 没有加载聊天模型；`qwen3-embedding:0.6b` 保留为向量化用途。本轮没有用本地 4B 模型做聊天或并发实测。

## Step 2 · 共享模型探针与准入

- 已对「书生」模型执行一次连接能力探针。服务端请求返回 HTTP 429，界面提示“模型服务额度不足，请稍后再试”；能力验证为 0/4。
- 随后按请求尝试发布「书生」为全站共享，发布 API 返回 HTTP 400，界面仍显示“共享已撤销”，共享数仍为 0。服务端发布路径要求当前配置存在通过的准入测试记录；未绕过该门禁。
- 2026-12-02 对个人 ModelScope `Qwen/Qwen3.8-Flash-Next` 的初始 run 曾出现 `PROVIDER_ERROR/provider_auth`，本机 `MyKey` 两个槽位直连也均为 401；这是该 Qwen 连接的历史记录，不代表其他配置。2026-12-03 后续阶段已使用现有 DeepSeek 和 Ollama 配置完成部分验收，当前所有配置仍保留，详见文末汇总。
- 本轮没有重试「书生」探针、发布其他模型、修改模型配置或清理个人配置。探针结果可能写入该模型自己的探针记录；项目任务与文档数据未改动。

### AI 实测指标（2026-12-02 初始阶段）

以下记录保留本报告初始阶段的失败与未运行状态；2026-12-03 重测的当前结果以文末“Step 2 场景汇总”为准。

| 场景 | 实测结果 | TTFT / provider latency / 成功率 |
|---|---|---|
| 「书生」连接能力探针 | HTTP 429；额度不足；能力 0/4 | 未取得流式首帧，不适用；未记录 provider latency。 |
| 发布「书生」共享 | HTTP 400；准入未通过；共享数保持 0 | 不适用。 |
| Agent 只读项目风险/多文档 | 首轮 run `0dfb92e4-7504-4326-9bd2-29c02bcd2b69` 终态 `AGENT_COMPLETE_FAILED`：8/8 工具调用成功、重复 0、`SEARCH_REJECTED=0`、审批/任务 0；最终收口的 `ClassCastException` 已修复。修复后 run `9b7917d0-8cba-444b-bd0d-dc20cfdb68e1` 仍以 `MODEL_UNAVAILABLE` 失败；关联 `ai_call_log` 为 `PROVIDER_ERROR/provider_auth`，模型已租借，且未出现 429。 | 首轮 TTFT 未测；5 次 provider latency：3016、6883、5286、3884、2976 ms。修复后 provider_auth 延迟 319 ms；无模型 token，因此 TTFT 未测。 |
| RAG 长回答（目标 ≥800 字） | 尚未运行 | 无数据。 |
| RAG A/B 并发、切换与双流落库 | 尚未运行 | 无数据。 |
| Agent 多文档、审批、澄清、暂停续跑 | 尚未运行 | 无数据。 |
| AI 规划与记忆/RocketMQ 双向场景（2026-12-02 初始记录） | 尚未运行 | 初始阶段验收项目还没有已发布 `agent_memory`，记忆来源生命周期未测。T7 的后续完整结果见文末；“Claude 记忆”指架构参考，不要求 Anthropic 服务商。 |

## Step 3 · UI 覆盖与中心视觉复核

- `router.ts` 实际有 35 个带组件的路由条目，均已在 BSK 中打开；6 个 redirect/alias 已通过只读确认，另单独记录了 `/tasks?view=milestones` 视图状态。重置/验证页在无 token 下显示失效态，邀请页使用无效占位码；有效邀请成功加入流程未验证。
- 外置目录为 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots`。初始路由批次含 58 张路由/二级状态图（51 桌面、7 窄屏）和 15 张既有补充图，共 73 张；当时 SHA-256 为 73/73 匹配、0 mismatch。2026-12-03 新增实测截图另列于 [ui-routes.md](ui-routes.md)。仓库中没有截图或录屏二进制文件。
- 中心查看了全部联系表、7 张 390×844 核心页、6 个公开认证/邀请页面、模型选择器、Agent 历史展开页和新建账号弹窗；未发现明显重叠或横向溢出。新建账号空表单的确认按钮仍显示为可点样式，未提交，校验行为待交互验证。知识问答与 Agent 长内容需在各自区域纵向滚动。
- 初始路由截图阶段项目为 0 个任务、0 个里程碑，因此该轮没有打开 `TaskDetailDrawer`，也没有为截图造数据；后续 T3 审批实测批准后真实新增 1 个任务，并补录详情抽屉与编辑窗截图。能力探针已按 Step 2 触发「书生」连接请求并失败，未再触发其他探针。
- 用户已启用 Edge InPrivate 中的 BrowserSkill 扩展权限，`bsk --incognito` 成功建立隔离窗口；公开页面没有使用或清理已登录窗口的状态。

## Step 4 · 收口状态

1. UI 验收与 T1–T7 的可执行场景均已完成；T2 PITR 的回答、官方 PDF 来源和页码核对成功，但 UI 活动摘要仍显示一项失败，数据库中 25 条 invocation 全部为 `SUCCEEDED` 且无 `TOOL_CALL_FAILED` 事件，需如实保留这项 UI/事件计数差异。T6 未接近压缩水位，T8 的两次后续细节生成尝试仍报 `PLANNING_INTERNAL`，骨架未确认，未创建正式任务。
2. T7 的“Claude 记忆”仅指记忆架构参考，与 Anthropic 服务商无关；使用现有 DeepSeek 500K 配置完成了注入、缓存、文档删除失效和无召回验证。
3. 用户在验收中自行更换了现有 ModelScope 连接的 API Key；Agent 没有新增、删除、撤销或修改任何模型配置。测试记忆保持 `SOURCE_REVOKED` 作为审计证据，临时来源文档和本地文本已清理。
4. 最终交付前清理受控验收日志，核对密钥扫描与仓库二进制文件清单，完成后端全量 verify，再按 Conventional Commits 提交、推送 `dev`；不改写历史、不推送 `main`。

## 2026-12-03 修复与门禁复跑

- 后端修复：抽出共享任务日期顺序策略；审批创建提案时在排队前拒绝开始日期晚于截止日期，并在模型工具 schema 中说明日期边界。暂停运行支持窄范围同目标续跑补充句式：原文写为 USER 消息和一次性 `PAUSED_CONTINUATION` 载荷，重用同一 run/checkpoint/锁定模型，不改写 `working_state` 目标、约束或 `latestRequest`；Worker 将该消息按原消息 ID 追加至 checkpoint。成功 Java 只读正文工具的引用身份也会进入最终收口候选集，Worker 以最新 50 条去重，Java 继续逐条校验真实文档/chunk/hash/snapshot。
- 前端修复：列表行的编辑/删除处理器改为接收该行 `Task`（详情抽屉入口保留）；编辑窗明确显示当前状态、目标状态选择器与清除提示，其他字段载入现值。审批 CREATE 只显示一份人类可读摘要，UPDATE 显示旧值到新值，完整 diff 默认折叠；有可读负责人/里程碑名称时隐藏对应 ID；拒绝成功后恢复会话，并按提案状态收敛未关闭的写工具活动行。
- 前端全量门禁：`pnpm lint` 0 errors/46 warnings，`pnpm typecheck`、`pnpm test`（92 files/621 tests）、`pnpm build` 均通过。Impeccable detector 仅报告既有 `tokens.css:2` Inter 字体 warning。Worker 全量 pytest 为 1,069 passed/4 skipped；全量 Ruff、238 文件格式检查和 strict mypy（106 源文件）通过。
- 后端 `mvnw verify` 第一次复跑因宿主机 SocketException 使两个隔离 Postgres 测试未能连接；停掉本地应用/Worker 后这两类定向测试 22/22 通过，随后完整 `verify` 复跑成功：1,949 tests、0 failures/errors、23 skipped。所有 114 个 Flyway 迁移均由隔离测试执行；未修改历史迁移。
- 模型配置边界：本轮未新增、修改、撤销或删除任何现有个人/共享模型配置；包括既有 ModelScope、Ollama 和已撤销共享配置均保留。
- 外置截图及 SHA-256 见 [UI 路由清单](ui-routes.md) 的 2026-12-03 补充证据。T5 续跑衔接、T2 PITR（限流失败）、T4 旧倒置日期提案处理与已选目标状态编辑窗均有实机/数据库记录。
- T5 修复后实测：对原 PAUSED run `d152bdf0-d0bc-4471-9ed9-4cc0c6f463c2` 的固定续跑句只提交一次，POST 返回 202，新增唯一 USER 消息并记录 `RUN_RESUMED(QUEUED)`，复用同一 run；随后自动重试仍因 `MODEL_RATE_LIMITED` 终态失败，无最终回复（provider latency 2,278/3,268/6,899 ms，TTFT 未测）。这确认了 409/未入库缺陷已修复，模型限流仍阻断业务成功；截图 `t5-resume-rate-limited-post-fix.png` SHA-256 为 `71C082F067406DAF71998EA41E2FA6EC9DB8DD27A7A363EE4BA16FEDE394876C`。
- T2 PITR 修复后复跑：在只读新会话按固定原文运行，run `dd0cf71e-e9af-459b-b52a-30fc53f1c9e6` / session `414db603-c0b2-4751-a5e5-161a24037017` 因 `MODEL_RATE_LIMITED` 终止（`FAILED_RETRYABLE`、retry_count=2），未产生最终回答或 citations；项目任务数仍为 1。故 Worker 新增的 Java 正文引用收集通过单测和类型检查，但该次真实运行未能验证最终引用覆盖。失败截图 `t2b-pitr-post-fix-rate-limited.png` SHA-256 为 `6A7B6C3C35FC4AC303AD636A378DEB2E817C16FFD7345374407FDC27D73EFB6C`；按限流结果停止进一步云端重试。
- T4 日期倒置复核：旧倒置日期提案 `bc7bf895-3834-4c76-b148-4d2491295a65`、`54a62cb5-a6ca-42f1-9a01-38af3337d4ee` 均为 REJECTED；修复后同一 run `a6a84548-5bc8-4c1f-9ae1-d29b4aeea811` 仅出现一项同日有效日期提案 `6a1eff60-bfeb-40ed-8ba5-055bb720cd52`，也由验收方拒绝。该会话 3 个提案全为 REJECTED，未批准/落库，项目任务数保持 1；无新的倒置日期提案。随后 Agent run 因 `MODEL_RATE_LIMITED` 失败，未继续发模型消息。日期边界的确定性门禁由后端单测覆盖；无业务任务写入。T4 最终卡片截图外置于 `E:\project\_archive\ai-collab-archive\2026-12-03\sub-ai-acceptance\screenshots\t4-final-after-fix.png`，SHA-256 `FDD49964A1C837CDDD8162A8A452CC4AA34491C1A8165E686D29327AF32371C1`。
- T7 来源失效修复：实机删除测试来源文档后，RocketMQ `ai-memory-invalidation` 曾连续收到 `DataIntegrityViolationException`；PostgreSQL 日志确认原更新把 `agent_memory.updated_by` 设成 NULL，违反 V30 的 NOT NULL 约束。现改为写入事件操作者，事件操作者缺失时回退到该记忆的创建者；未改历史迁移。新增 PostgreSQL 集成断言覆盖 `SOURCE_REVOKED`、更新者和修订记录，定向测试 1/1 通过；后端重启后原事件重投成功，记忆状态为 `ACTIVE/SOURCE_REVOKED`、修订记录 1 条、文档行已删除，L1 缓存键被清除。
- T7 DeepSeek 实测：来源仍可读时 run `49f5e0d4-a554-4b9a-bbfd-557ab8631f02` 使用 `deepseek-ai/DeepSeek-V4.1-Flash-1017` 成功返回“蓝杉-731”，`injected_memory_ids` 包含测试记忆 `44bb7586-363c-4b75-b71e-d0a317512b84`；Redis L1 目录含同一条记忆。来源文档 `4b7007f3-e249-41c3-97fb-b51b96fea818` 删除后 run `57aae936-5f29-41ac-ab72-810fdf80c734` 的注入 ID 数为 0，模型回答找不到该信息，知识检索也未命中；详见 `ui-routes.md` 的前后截图及 SHA-256。
- T7 抽取与防抖：删除后的 DeepSeek run `57aae936-5f29-41ac-ab72-810fdf80c734` 锁定 `model_config_id=d205fbe8-df3d-492f-886a-9ca056422412`；其完成事件产生 `MEMORY_EXTRACTION` 作业 `2c353e29-1f28-491d-be1b-c2a42242de14`，状态 `SUCCEEDED`，payload 的 `modelConfigId` 与该 run 一致，并新增 1 条 `PENDING_REVIEW` 候选（项目总数 11→12）。Redis 项目级 15 分钟防抖键存在，剩余 TTL 720 秒。没有批准这条新候选。

### Step 2 场景汇总

| 场景 | 状态 | 实测摘要 |
|---|---|---|
| T1 观察遮蔽后只读 Agent | PASS | run `ebe83ead-f82a-4fb0-9c41-8cbbb12ea6d7` SUCCEEDED，10 步/21 工具；206,449 input、174,336 cached（84.4%），上下文 24,772/500K，forced=false，22 citations；命中风险、PITR、Django `on_commit`。 |
| T2 Django 长答 | PASS | run `46df6655-906c-41a8-8dca-294f723a8f00` SUCCEEDED，7 步/11 工具；125,867 input、103,680 cached（82.4%），24 citations，命中 `transactions.txt`。 |
| T2 PITR + 引用 | PASS（保留原 run 结果） | run `66e81edc-7047-4e60-bf3c-48b42d3906a0` SUCCEEDED，DeepSeek 500K，20 步；input 564,782、cached 471,424（83.5%），context 37,634/500K，官方 PDF 第 25.3 节 p.21–31，25 条 invocation 全成功。之后已修复“终态且未开始的工具提案被算作失败”的前端逻辑并补回归测试；没有为此再次调用云端模型。 |
| T2 A/B 并发 | PASS | Django A `d07f0f66-3135-4e2b-9037-b1d7c194325c` 与 Kubernetes B `babc8dad-482b-4f28-8dca-97f17919e8ce` 均 SUCCEEDED、forced=false、引用指向各自文档，无串台。 |
| T3 审批批准/拒绝 | PASS（通知未覆盖） | 批准后项目任务数 0→1，task `acc46dc0-e04b-4650-a3cc-0268723c6075` 有 `TASK_CREATED / actorSource=AGENT_APPROVED`；拒绝提案 `8fa128e5-dc85-4a0f-b3a2-a895786480b1` 后任务数维持 1。单成员项目未观察到操作人之外的未读通知。 |
| T4 澄清与日期边界 | PASS | 更新 Key 后用原始模糊问句重跑，run `3087aa21-f26d-4461-b2c7-a3a4345465c4` 自然进入 `WAITING_FOR_USER_INPUT`；补充四项任务标题、负责人、HIGH 优先级和 12/07–12/10 日期后，同一 run 完成，四项都经审批创建，目标日期 12/11，不创建里程碑。项目任务数 1→5；倒置日期边界仍由后端策略和单测兜底。 |
| T5 暂停/续跑 | PASS | 新 DeepSeek run `8b753b55-81d9-4d4a-be55-2e942f87d89d` 在 12 次工具调用时暂停；固定续跑句仅提交一次，唯一 USER 消息 ID `6d03e761-273b-4dc9-b2e5-af357762be53` 写入同一 run，恢复后 `SUCCEEDED`（10 步/32 工具），答案含 K8s 和 SkyWalking；input 276,249、cached 176,384（63.9%），context 41,182/500K。 |
| T6 小窗口运行 | PARTIAL | 既有 Ollama `qwen3.5:4b` run `e1287d62-52f1-47a6-ba7f-da72028f473f` SUCCEEDED，窗口重算为 32,768、上下文 1,709；未接近软线，`CONTEXT_COMPACTED` 未触发；延迟 47,515ms，TTFT 未测。 |
| T7 记忆架构/RocketMQ（Claude 架构参考） | PASS | DeepSeek run `49f5e0d4-a554-4b9a-bbfd-557ab8631f02` 注入 1 条 L1 记忆并正确引用测试文档；删除来源后 `ai-memory-invalidation` 将记忆置为 `SOURCE_REVOKED`、记录 1 条修订并清 L1。新 run `57aae936-5f29-41ac-ab72-810fdf80c734` 注入 0 条记忆、回答未召回；同一 run 触发的 `MEMORY_EXTRACTION` job `2c353e29-1f28-491d-be1b-c2a42242de14` 成功生成 1 条待审候选，配置 ID 与 run 一致，15 分钟 Redis 防抖键有效。Claude 在此仅指架构参考，无 Anthropic 配置要求。 |
| T8 规划与 handoff | PASS（新建草稿） | 旧规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 保持 `READY_WITH_ISSUES`。新规划 `e5558ebd-9412-49a3-90aa-d0708099a5dd` 通过骨架、细节、反思、修复与来源修订后保存 `READY v4`，采纳 4 个建议负责人，未分配 0；active attempt=false、confirmed=false、确认记录 0，正式任务未创建。 |

- 所有原有个人模型配置仍为 3 个且启用（Qwen 262,144、DeepSeek 500,000、Ollama `qwen3.5:4b` 32,768）；共享“书生”仍存在但 `REVOKED`。用户在验收期间自行更换了既有 ModelScope Key；Agent 未新增、删除、撤销或修改任何配置。
- T8 Key 更新后的补充复测：沿用规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 的 v2 骨架，通过 UI“重试细节”触发 attempt 5（`DETAIL`）；模型生成进入 `REPAIR 0/2`，最终 attempt 状态 `FAILED`、错误码 `PLANNING_INTERNAL`，`diagnostics_json=[]`。没有确认草稿或创建正式任务；外置截图 `t8-planning-detail-retry-internal-error.png` SHA-256 见 [UI 路由清单](ui-routes.md)。Worker 原通用异常日志仅记录异常类名，无法从本次运行记录定位具体源码行。为下一次复测增加了仅记录栈帧函数名/行号、不记录异常文本的日志，并以单测验证不会泄露异常内容；该诊断代码尚未在当前运行 Worker 中加载。

## 2026-12-03 历史交接状态（本轮重新执行前）

- 当时后端 `mvnw verify` 退出码为 1：1,944 tests、0 failures、2 errors、423 skipped。错误来自 Testcontainers 对 Docker 环境的检测；这一结果已由本轮 Windows 原生 PowerShell 全量复跑更新，见下方最新结果。
- 前端全量门禁：lint 0 errors / 46 warnings、typecheck 通过、92 files / 621 tests 通过、build 通过。Worker 全量门禁：1,070 passed / 4 skipped；Ruff、239 文件格式检查、mypy strict（106 个源文件）通过。
- Worker 诊断日志改动和单测已在工作区，但当前 Worker 未加载该代码。Agent 的精确停止/重启命令被自动审批拒绝；用户尝试复制的 PowerShell 命令因校验表达式转义异常未通过，随后新 Worker 启动失败；用仓库脚本前台启动时 PowerShell 返回 `NativeCommandError`，报告曾启动进程 PID 61376，但该进程已退出。
- 最终状态核验：8090、5173、9100 均无监听；`dev.ps1 status` 显示后端、前端已停止，PostgreSQL、Redis、MinIO 健康，Docker 中 5 个容器仍在运行。BSK `t8-investigate` 会话保持打开，按验收未完成规则未关闭。
- 本轮按用户要求停止后续运行时重启、门禁重试和交付操作；工作仍位于 `dev` 工作区，未提交、未推送，临时验收日志尚未清理。所有个人与共享模型配置保留，用户自行更新的 ModelScope Key 未被 Agent 读取或修改。

## 2026-12-03 T8 修复、最终门禁与交付复核

- Worker 规划 `_repair_patch` 将允许范围中的集合按排序后的数组序列化；回归覆盖 `SKELETON → DETAIL → REFLECT(HARD) → REPAIR → REFLECT`。Java 规划 attempt 租约校验绑定 `plid/aid` 并仅允许当前有效 attempt 申请 EMBEDDING / RERANK；前端终态统计排除没有对应 `TOOL_CALL_STARTED` 的 `TOOL_CALL_PROPOSED`。
- Worker 全量门禁：1,071 passed / 4 skipped；Ruff check 通过、239 个文件格式检查通过、strict mypy 106 个源文件通过。前端全量门禁：lint 0 errors / 46 warnings、typecheck 通过、92 个测试文件 / 622 tests 通过、build 成功（有 bundle size 提示）。
- Windows 原生 PowerShell 后端最终全量 `mvnw verify`：1,951 tests、0 failures、0 errors、23 skipped，`BUILD SUCCESS`。前一次全量运行遇到 Redis Testcontainer host port 49200 瞬时占用；目标集成测试单独复跑 13/13 通过，完整复跑再次全部通过。
- T8 UI 与 PostgreSQL 核对：新规划 `e5558ebd-9412-49a3-90aa-d0708099a5dd` 为 `READY v4`，无活动 attempt、未确认、确认记录 0；四个负责人建议已采纳，未分配 0。旧规划 `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` 仍是 `READY_WITH_ISSUES`。没有正式任务落库。
- Worker T8 运行日志核对 9 个 `t8-worker*` 文件，`lease_forbidden` 与 `TypeError` 命中均为 0。T8 成功态截图外置路径为 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots\t8-planning-ready.png`，SHA-256：`ADC4E4588CCDE22EB617A9D403D0F2ECEDA9EED67437DB624CD28D2FA8CE0C3D`。
- README 12 张展示图均从本机页面经 BSK 重截，文件哈希见 [UI 路由清单](ui-routes.md)。第 09 张对应当前可访问的项目 MCP 集成页；应用没有对象存储 Connector 页面。`bsk` 验收会话已关闭，`docs/acceptance-evidence/**` 未新增二进制截图。
- 本轮没有修改个人/共享模型配置、没有修改 V1–V113 历史迁移；Worker `*_API_KEY` 环境变量仅在测试子进程运行期间清除并随后恢复。已移除 142 个 `target/**/*.log`、根目录 `PRODUCT.md`、Worker 临时启动器及 `.impeccable` 下全部文件。5 个历史日志为非 UTF-8 内容，自动审查拒绝了对这些日志及空目录壳的直接删除；它们均在忽略的 `target/` / `.impeccable/` 下，没有进入暂存区。
