# AI 服务商多模型体系、工作台对齐与真人黑盒验收设计（2026-12-02）

> 本文档在 [`full-site-ui-unification-and-ai-readiness-2026-12-02.md`](full-site-ui-unification-and-ai-readiness-2026-12-02.md) 基础上，吸收真机体验与 Wave 3 初次实测暴露出的真实缺陷，冻结最终收官阶段的架构设计与验收规范。

---

## 1. AI 服务商 × 多模型体系与页内直选（类 Codex / Cursor 范式）

### 1.1 核心产品原则
1. **一个服务商连接（Provider Connection），挂载多个模型**：
   - 一次配置「服务商名称 + 协议类型 + 网关地址（Base URL）+ 接口路径（API Path）+ API Key」，即可在该服务商下通过「拉取模型列表」或手动输入添加任意多个模型。
   - **每个模型独立拥有完整配置**：显示名称、模型 ID、上下文窗口（`contextWindowTokens`）、最大输出上限（`maxOutputTokens`）、采样温度（`temperature`）、能力声明（默认全选）、独立启用开关、独立能力检测（探针）以及管理员侧的独立「发布为全站共享 / 撤销共享」。
   - **用户端与管理员端同构**：表单样式、交互逻辑完全一致；管理员端另外提供「全站共享发布 / 撤销」控制，不再维护两套割裂配置。
   - **管理员共同管理共享池**：所有系统管理员均可编辑/删除已共享的模型；跨管理员的连接级修改只在该连接下模型全部已共享时开放。混有未共享模型的连接仅显示共享模型并保持连接设置只读，避免连带改动或删除其他管理员的私有配置；个人端仍仅允许 owner 操作。
   - **去掉繁琐的「窗口核实来源」表单项**：能从模型元数据自动读取上下文窗口/最大输出时自动填充，否则直接使用用户填写值生效（后端按实际来源静默记录，不暴露多余下拉框）。
2. **彻底取消「用途分配」与「默认模型」**：
   - 「AI 设置」与「AI 供应商」页面**不再出现**「用途分配（知识问答 / 规划 / Agent）」卡片和「设为默认」按钮，只专注于管理服务商连接及其下属模型。
   - 真实使用 AI 时（**协作 Agent、知识问答、AI 任务规划**），直接在对应页面的输入区/操作区通过紧凑的**模型选择器**显式选择本次要使用的模型（按「全站共享 / 我的模型」或服务商分组，展示模型名与上下文窗口如 `128K`）。
   - 前端仅用非敏感本地偏好记住用户上次选中的 `modelConfigId`（若该模型已被停用/删除则清空并提示重新选择）；**没有后端隐式默认模型**，未选可用模型时给出明确引导前往 AI 设置。

### 1.2 数据库平滑演进（`V114__provider_connections_and_explicit_model_selection.sql`）
- **保留历史迁移 `V1–V113` 绝对不动**，新增 `V114`：
  1. 新建 `ai_provider_connection` 表：`id (UUID PK)`、`owner_user_id (UUID NOT NULL)`、`scope (VARCHAR(16): 'PERSONAL' | 'SHARED')`、`name`、`provider_type`、`base_url`、`api_path`、`api_key_encrypted`、`enabled (BOOLEAN DEFAULT TRUE)`、`created_at`、`updated_at`。
  2. 给 `user_ai_provider` 新增 `connection_id UUID REFERENCES ai_provider_connection(id) ON DELETE CASCADE`；在迁移 SQL 中按 `(user_id, is_shared, provider_type, base_url, api_path, api_key_encrypted)` 自动聚合生成现有服务商连接并回填 `connection_id`（设为 `NOT NULL`），100% 保留原有模型行（含全站共享「书生」）、探针记录 `user_ai_provider_probe_result`、费用账本与历史运行关联。
  3. 给 `agent_run` 新增 `model_config_id UUID`（记录本次运行锁定的具体模型配置 ID）；知识问答流式提问与规划创建/重试请求 DTO 增加显式 `modelConfigId`。

### 1.3 运行中禁切模型 + 大切小上下文保护（硬规则）
- **服务端权限与可用性强制校验**：每次发起 Agent 运行、知识问答、规划生成时，后端校验显式传入的 `modelConfigId` 存在、自身与所属 `ai_provider_connection` 均已启用，且调用者有权使用（个人名下模型，或已发布且启用的全站共享模型）；越权或不可用直接返回明确 `BusinessException`。
- **严禁运行中途切换模型**：
  - 前端：Agent 处于 `QUEUED / RUNNING / WAITING_FOR_APPROVAL / WAITING_FOR_USER_INPUT`、知识问答流式回答中、规划生成中时，模型选择器必须锁定禁用（tooltip 说明「当前运行进行中，结束后可切换模型」）。
  - 后端：同一 `agent_run` 生命周期（含审批恢复、澄清恢复、暂停后继续）始终锁定 `agent_run.model_config_id`，不接受中途变更；**仅在开启新一轮消息/新 Run 时**允许切换模型。
- **大模型切换为小模型的上下文安全保障**：
  1. 新一轮消息选用不同模型时，`AgentRunContextService` 按**本轮锁定模型的真实 `contextWindowTokens`** 重新计算 `budget（H/T/L）` 并下发 Python Worker。
  2. Python Worker `graph.py` 在进入首次 `agent` 模型推理前增加 **`pre_compact` 前置窗口守卫**：若估算当前会话历史 + 系统提示词已超过新模型 85% 软压缩线，**先自动执行一次 `compact` 节点产出 `CONTEXT_COMPACTED` 摘要压缩**，再调用小模型推理，避免直接触发上下文超限错误。
  3. 前端在用户选定比当前会话已用上下文更紧张的小模型（估算 > 80%）时，在输入区上方显示柔和提示：「当前会话较长，发送时将自动压缩早期对话以适配目标模型窗口」。
- **无 UI 异步任务（如 `AiMemoryExtractionConsumer`）模型解析**：
  - 直接复用触发该抽取任务的 `agent_run.model_config_id`；若消费时该模型已被删除或停用，记录可控诊断日志并优雅跳过，不抛 500、不触发重试风暴。

### 1.4 表单与设置页视觉规范（`ProviderFormDialog` & 服务商管理页）
- **彻底告别丑陋的纯白折叠栏与杂乱排版**：
  - 弹窗与卡片统一采用全站暖纸色体系（`--color-surface` / `--color-surface-raised` / `--color-border`），**禁止纯白 `#ffffff` 割裂底色**。
  - **两步极简结构**（或弹窗/抽屉内默认全部展开，不藏在丑陋折叠盒里）：
    1. **服务商连接表单**（新建/编辑服务商）：名称、服务商协议、网关地址（Base URL）、接口路径（API Path）、API Key（密钥只写不读）、启用开关。
    2. **模型配置表单**（在服务商下添加/编辑单个模型，默认全展开）：
       - 顶部：模型 ID（带一键拉取服务商模型列表下拉/搜索 + 手动输入）+ 显示名称；
       - 第 1 行（一左一右等宽两列）：**上下文窗口**（带 `32K/64K/128K/200K` 紧凑快捷胶囊） | **最大输出上限**；
       - 第 2 行（一左一右）：**采样温度** | **启用状态**（管理员可在此服务商列表对每个模型一键发布/撤销全站共享）；
       - 第 3 行（通栏）：**模型能力**——**默认全选**，采用精致的暖纸/钴蓝圆角胶囊卡片式多选（替代丑陋的原生 checkbox）。
- **页面布局**：
  - 个人「AI 设置」页与管理员「AI 供应商 → 对话模型」页按**服务商连接分组卡片**展示，每个服务商卡片内以**多列紧凑模型子卡**呈现已添加模型（单模型独立展示窗口/温度/能力徽章/启用开关/单独检测入口/编辑/删除，管理员多一个共享开关）。
  - 能力探针检测沿用侧滑抽屉展现实时步进与完整证据，并确保已修复 `updatedAt` 刷新清空检测结果的 Bug。

---

## 2. Agent 与知识问答（RAG）交互细节互鉴与对齐

1. **修复「交给 Agent」不建新对话**：
   - 在 `use-agent-workspace.ts` 中，当路由携带 `?document=` / `?task=` / `?plan=` / `?milestone=` 或知识问答转交标记进入 Agent 页时，**自动切换为新的本地草稿会话（`draftMode = true`，首条消息才落库）**并保留对应上下文胶囊，不再把新意图混入上次停留的历史会话。
2. **修复 RAG 页面底部 116px 超级大间隙**：
   - 将 `KnowledgeView.vue:410` 的 `height: calc(100dvh - var(--project-shell-offset))` 修正为与 `AgentView.vue` 一致的 **`height: 100dvh`**（桌面端），彻底铺满视口、消除底部多余空白。
3. **Agent 与知识问答会话栏互相借鉴、统一规范**：
   - 统一两者的会话栏组件/样式：
     - 借鉴知识问答的精致行交互：平时隐藏、hover/focus 才浮现的三点菜单按钮（`MoreFilled`）、柔和选中态、**行内就地重命名输入框**（Enter 保存 / Esc 取消，替代笨重弹窗）；
     - 保留 Agent 的清晰信息架构：顶部 `Fold/Expand` 收起按钮、全宽 `+ 新建会话` 按钮、时间分组（今天 / 7 天内 / 更早）、静默首问自动命名（不弹「会话已重命名」toast）、以及 Agent 特有的状态圆点。

---

## 3. Wave 3 已暴露的 4 个真实 AI 后端/Worker 缺陷根治清单

1. **Agent 知识搜索 5 连败（`SEARCH_REJECTED`）**：
   - 排查 `ai-collab-ai-worker/src/ai_collab_worker/agent/graph.py:1291-1299` 与 `retrieval/pipeline.py`、`CredentialLeaseService.java`：定位为什么 `SearchIntent.AGENT_RESEARCH` 被拒（重点核对内部令牌租约用途是否缺少 `EMBEDDING` / `KNOWLEDGE_SEARCH` 或可见文档/策略校验），修复并把 `SearchRejectedError.reason` 透传进受控日志与测试断言。
2. **一次发送产生 2 个相同待审批提案**：
   - 排查 `AgentToolInvocationService.proposeOnly`、`graph.py` 工具批次调用与前端发送防抖：查明同轮产生双相同提案的根因，在服务端增加同 Run 同工具同参数语义的幂等防重保护，补集成测试保证“单次审批恰好落库 1 条记录”。
3. **结构化澄清工具（`request_user_input`）失败**：
   - 排查 `RequestUserInputAgentTool`、`AgentToolInvocationService.java:212-222` 与 `graph.py` 的 `WAITING_FOR_USER_INPUT` 中断/恢复协议，确保模型调用结构化澄清工具时能稳定进入 `WAITING_FOR_USER_INPUT`、前端清晰渲染待确认问题、用户回复后无缝恢复执行。
4. **PostgreSQL 17 PDF PITR 检索排序修复 + Worker 真实重启验证**：
   - 确认修复代码已加载到**实际运行的 Python Worker 9100 进程**（修改 Worker 后必须受控重启进程再测，严禁对着旧进程跑验收！），并实测验证自然语言询问 PostgreSQL PITR 时稳定命中正确章节与真实引用。

---

## 4. 模拟真人的黑盒验收协议（严禁“指挥 AI 调工具”的作弊提示词）

### 4.1 真实自然语言测试脚本规范
- **硬规则**：所有 Agent / RAG / Planning 真机验收输入**必须模拟真实产品用户自然表达**，**严禁在提问中出现任何内部工具名（如 `search_documents`、`propose_create_task`、`request_user_input` 等）或内部协议词**。
- **必测真人场景矩阵**（在隔离项目「全站体验验收」中，选定目标模型执行）：
  1. **只读项目分析 + 文档检索**：「帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。」→ 验证自动调只读工具与知识搜索（0 次 `SEARCH_REJECTED`）、引用真实来源、无重复工具执行。
  2. **写操作人工审批闭环**：
     - 批准路径：「根据刚才查到的风险，帮我新建一个本周内要完成的高优先级任务，标题叫“复核数据库 PITR 演练方案”，简述下关键步骤。」→ 验证**只生成 1 个待审批提案** → 人工点击「批准」→ 数据库恰好写入 1 条任务 + 项目动态流带 Agent 标识 + 未读更新；
     - 拒绝路径：「再帮我顺手建一个下周的低优先级任务“清理历史草稿”。」→ 人工点击「拒绝」→ 数据库 0 新增。
  3. **自然触发结构化澄清**：「帮我把下周上线要做的几个任务都建一下。」（故意不给具体模块、负责人和截止日期）→ 验证 Agent 触发结构化澄清进入 `WAITING_FOR_USER_INPUT` → 前端清晰展示追问 → 用户补充信息回复后恢复完成。
  4. **暂停后继续**：「帮我通读项目里全部技术文档，整理一份给新成员的后端避坑手册，再对照项目现有任务看漏了哪些项。」→ 执行中途人工点「暂停」→ 进入 `PAUSED` → 输入「重点补充下 K8s 和 SkyWalking 部分，继续吧」→ 无缝续跑完成。
  5. **页内切模型（运行中禁切 + 大切小自动压缩）**：
     - 运行中验证模型选择器被锁定禁用（且后端拒绝中途变更）；
     - 空闲状态下将长会话切换到小窗口模型，验证前置自动压缩 `CONTEXT_COMPACTED` 或预算重算正常工作，流式回复零闪烁且回复下显示真实模型名。
  6. **项目记忆架构 × RocketMQ 双向闭环**（“Claude”仅作架构参考，不要求 Anthropic 服务商）：
     - 验证 L1 记忆注入与 Redis 缓存命中；按真实用户操作去「项目文档」修改/删除一份来源文档 → 观察 RocketMQ `ai-memory-invalidation` 自动把相关记忆标为 `STALE`/`SOURCE_REVOKED` 且下一轮不再召回；验证 `ai-memory-extraction` 防抖生成候选（复用该 Run 的 `model_config_id`）。
  7. **RAG 与「交给 Agent」联动**：
     - 在知识问答页选模型提问 Django `transaction.on_commit` 与 PostgreSQL 17 PITR（均验证高质量回答 + 准确章节引用 + 原文抽屉高亮）；
     - 从文档详情页点「问此文档」验证聚焦胶囊；从知识问答/文档/任务/规划点击「交给 Agent」验证**自动开启新草稿对话并带上下文胶囊**；
     - 在 AI 规划页选模型生成两阶段草稿预览（不落库任务）。

### 4.2 全站页面实机截图（含无登录态认证页）与收口交付
- `router.ts` 当前实际包含 **35 个带组件的路由条目**：29 个登录态页面（管理台 5、工作台/账号/通知/项目列表 5、项目域 19）和 6 个公开页面（登录、注册、忘记密码、重置密码、验证邮箱、邀请）；另有 6 个重定向/别名。使用 `bsk` 覆盖全部页面、关键二级抽屉/弹窗及核心页窄屏视角；另单独记录 `/tasks?view=milestones` 状态，不计作额外 router.ts 路由。认证公开页需在未登录隔离 `--scope auth` 窗口截图，避免被现有登录态重定向。截图外置归档至 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots` 并生成 SHA-256 清单。
- **Wave 4 交付前环境收尾**：删除 `shitulelv` 下临时个人测试配置（ModelScope / Ollama），确保全站共享「书生」在新的服务商连接 × 多模型体系下处于可用已发布状态；跑通后端 `.\mvnw.cmd -B -ntp verify`、Worker 全量 `pytest` + `ruff` + `mypy --strict`、前端四连 + `impeccable` detector；落盘脱敏验收报告 `docs/acceptance-evidence/2026-12-02/full-site-and-ai-readiness/report.md` 并同步 `README.md` / `docs/architecture.md` / `docs/capability-matrix.md`；清理临时产物后提交并推送 `dev`（严禁合并 `main`）。

---

## 5. 会话状态严格独立、RAG 报错透明化与 Agent 全轮次执行过程（2026-12-02 审查增补）

> 在进入全面黑盒验收前，必须先将以下 5 项底层状态与可观测缺口一次性修透并验证通过。

### 5.1 RAG 检索报错透明化 & 本地向量服务自检
1. **Python Worker 显式捕获 `SearchRejectedError`**：
   - 在 `ai-collab-ai-worker/src/ai_collab_worker/qa/pipeline.py` 的 `stream_events` 异常分支中显式捕获 `SearchRejectedError`，禁止落入 `except Exception` 吞成无意义的 `INTERNAL_ERROR / 内部错误`。
   - 按错误码输出前端可读提示：
     - `RETRIEVAL_DENSE_UNAVAILABLE` → 「知识库向量检索服务暂不可用，请确认向量模型服务已启动并可用」
     - `RETRIEVAL_LEXICAL_UNAVAILABLE` → 「知识库全文检索暂不可用，请稍后重试」
     - `RERANK_UNAVAILABLE` → 「重排模型服务暂不可用，请检查管理台重排配置」
     - `INDEX_GENERATION_UNAVAILABLE` → 「项目文档索引尚未就绪，请先确认文档已解析完成」
     - 其余 → 透传 `rejected.message` 或安全兜底提示，同时记录 `logger.warning(... code=%s reason=%s status=%d)`。
2. **修复 Java 中继告警日志错位**：
   - 修正 `KnowledgeQaRelayService.java:221` 将 `error.getErrorCode()` 误打给 `requestId={}` 的日志格式化问题，改为准确记录 `sessionId`、`errorCode`、`error`。
3. **本地运行环境保留 `qwen3-embedding:0.6b`**：
   - 不改动系统向量模型配置；本地启动前确认本机 `D:\Ollama\ollama.exe` 服务在线（`http://127.0.0.1:11434/api/tags` 可达且包含 `qwen3-embedding:0.6b`）。

### 5.2 RAG 会话状态严格独立 + 首问防僵尸空会话 + 必生效自动命名
1. **按 `sessionKey`（`sessionId || '__draft__'`）独立隔离前端状态**：
   - 在 `use-knowledge-view.ts` 中维护 `Map<string, KnowledgeSessionUiState>`，以下状态严格按会话独立保存、切换互不串台：
     - `question`（输入框未发送草稿）
     - `selectedDocumentIds`（`@` 聚焦文档列表）
     - `selectedModelConfigId`（本会话选定模型；仅新建草稿时初始化为全局最近偏好）
     - `streamError`、`lastQuestion`、`retryableLastQuestion`（错误与重试态绝不串到其他会话）
     - `optimisticQuestion`、`streamingMessage`、`submitting`、`abortController`、`streamPinnedToBottom`、`hasNewContent`
   - **流式回答期间允许自由切换会话**：移除 `selectSession()` 中 `if (submitting.value || streamingMessage.value) return` 的全局死锁；会话 A 流式生成时用户可随时切去 B 查看历史或发新问，切回 A 实时看到 A 的最新流式进度或结果；仅在当前会话自己 `submitting` 时禁用当前会话的提交与模型选择器。
2. **首问直接带标题建会话 + 失败不留僵尸空壳**：
   - 后端 `KnowledgeController.java:56-62` 的 `POST /sessions` 接收可选 `@RequestBody(required = false) CreateKnowledgeSessionRequest request` 并透传给 `sessions.create(projectId, request, userId(jwt))`（兼容不传 body 的旧调用）。
   - 前端首次从草稿发起提问时，直接用首条问题规范化后的前 24 字符作为 `title` 创建会话，避免默认先叫「新会话」再等流结束才二次重命名；若仍遇到标题为「新会话」的旧空会话，首问同样静默更新标题。
   - 若**新建会话的首次提问失败且刷新详情确认 0 条消息落库**，前端自动静默删除该空壳会话并回退到草稿态（保留 `streamError` 与 `lastQuestion` 供一键重试），彻底杜绝左侧残留一堆空「新会话」。

### 5.3 Agent 全轮次历史执行过程展示（零新迁移）
1. **后端按会话批量返回各轮运行事件**：
   - 后端数据库已完整持久化每轮 `agent_run` 与 `agent_run_event`；在 `AgentSessionController` / `AgentRunService` / `AgentRepository` 新增只读聚合接口（例如 `GET /api/v1/projects/{projectId}/agent/sessions/{sessionId}/run-events`，复用 `findSessionOwned` 强制校验属主与项目权限），一次查询按 `runId` 分组返回该会话全部历史轮次的持久事件列表（零 N+1、零新数据库迁移）。
2. **前端每轮对话都展示可折叠「执行过程」卡片**：
   - 升级 `conversation-blocks.ts`、`use-agent-workspace.ts` 与 `AgentView.vue`：
     - `buildConversationBlocks` 改为接收按 `runId` 索引的各轮活动集合 `activitiesByRunId: Record<string, AgentActivity[]>`；
     - 每一轮 `USER → ASSISTANT` 之间（按消息的 `runId` 绑定）均渲染独立的「执行过程（N 步）」折叠卡片：
       - **历史已结束轮次默认折叠**（清爽不刷屏，点击随时展开查看该轮调了哪些工具、耗时与摘要）；
       - **当前正在运行的活跃轮次默认展开**；
     - 同步支持将右侧检查器切换查看历史轮次或保持指向当前活跃轮次（不破坏既有运行检查器体验）。

### 5.4 Agent 会话状态严格独立 + `AiModelSelector` 不污染全局偏好
1. **Agent 前端会话级隔离**：
   - 在 `use-agent-workspace.ts` 中按 `sessionKey = sessionId || '__draft__'` 独立保存各会话的未发送草稿 `question`、`focusedDocuments`（`@` 聚焦文档）、`selectedSkillCode`（`/` 技能）以及未发起时的 `modelConfigId`，切会话时保存当前会话态并恢复目标会话态，彻底消除跨会话串台；
   - `sending` 锁绑定发起作用域，避免在会话切换边界误锁新会话。
2. **修复 `AiModelSelector.vue` 悄悄覆写全局偏好的 Bug**：
   - 删除 `AiModelSelector.vue:140-148` 在 `watch(() => props.modelValue)` 中无条件调用 `writeModelSelection(value)` 的逻辑；
   - **仅在用户显式手动切换模型（`selectModel`）时**写入全局最近偏好，恢复/浏览历史会话时绝不篡改用户的新建默认模型偏好。

### 5.5 RAG 长问答超时、流式并发线程池加固与验收模型隔离
1. **放宽问答总 deadline 并排查长流中断**：
   - 将 `KnowledgeQaRelayService.java:77` 的 `QA_DEADLINE_MS` 从 `90_000` 调整为 `180_000`（严格位于 Worker `QA_STREAM_DEADLINE_MS_CAP = 300_000` 与 Java `SseEmitter` 300s 上限内），避免思考型模型或 800 字以上长回答在正常输出中途被 90s 硬切；
   - Python Worker 为知识问答模型流设置 240s provider read timeout，长于 Java 180s 请求 deadline；在检索或模型首 token 静默期间每 15s 发 SSE 注释保活帧。Java `KnowledgeQaStreamClient` 仅对响应头设置 10s 获取超时，收到流响应后按事件读取；注释帧不进入业务事件，补充单测覆盖 timeout 覆盖、心跳与取消清理。
2. **消除全站 2 线程并发瓶颈**：
   - `streamExecutor` 固定为 16 个工作线程，待处理队列有界为 32；单测用三个同时挂起的流验证第 3 条不会排在 2 线程池后等待。
3. **本地向量与对话算力分离**：
   - 本地 Ollama 仅专职承载 `qwen3-embedding:0.6b` 向量化；长问答、A/B 并发切换及 Phase 3 真实黑盒验收统一使用高速云端模型（管理台重新测试并发布全站共享「书生」或稳定云端模型），避免本地 4B 推理与 Embedding 互相抢占拖垮延迟。

---

## 6. Agent Harness 状态机与预算契约重构 & 标准化黑盒测试剧本（2026-12-02 增补）

### 6.1 Harness 4 项核心缺陷根治（阶段 A 范围）

1. **消除 Python 隐式 `50,000` 累计输入上限暗坑**：
   - V2 Run 数据库 `agent_run.max_input_tokens` / `max_output_tokens` 为 `NULL`（不限单轮累计输入，由单次请求上下文窗口 `H/T/L` + 压缩 + 会话预算 + 步数/工具预算治理）。
   - 修改 `ai-collab-ai-worker/src/ai_collab_worker/contract/agent_run.py`：`RunLimits.max_input_tokens` 与 `max_output_tokens` 默认值改为 `None`（`int | None = None`），不再偷偷回退 `50_000` / `20_000`；`graph.py` 仅当 `spec["max_input_tokens"]` / `spec["max_output_tokens"]` 为非空正整数（如 V1 兼容 Run）时才执行累计上限判定。
2. **修复 500K 模型上下文窗口退化为 `50,000`**：
   - 排查并修复 `AgentRunContextService.java`、`ModelWindowResolver.java`、`AgentRepository` 及 `tasks/agent_run.py` / `AgentRunFinishService.java`，确保个人或共享模型配置的 `context_window_tokens`（如 `500,000`）准确透传进 `budget.modelWindowTokens`、`hardInputTokens`、`softTriggerTokens` 并最终回写到 `agent_run.context_window_tokens = 500000`，绝不错误落入 `50,000` 保守回退。
3. **新增 `synthesize`（无工具纯合成收尾态）+ 健康默认步数/工具预算**：
   - 将 V2 单轮默认预算调整为 **`V2_ROOT_MAX_STEPS = 20`、`V2_ROOT_MAX_TOOL_CALLS = 32`**（同步更新对应单元测试），既覆盖复杂多目标分析，又防止死循环空耗。
   - 重构 `graph.py` 收敛状态机，将「禁止继续调工具」与「允许模型总结答案」解耦：
     - 当 `tool_calls_used >= max_tool_calls`、或 `steps_used >= max_steps - 1`、或 `session_budget_level in ("FINALIZE", "EXHAUSTED")`、或 V1 累计 token 达限时，路由至 **`synthesize` 节点**（不再跳过模型直接返回固定空模板）；
     - `synthesize` 节点强制以 `tools=()` 调用最后 1 次纯文本流式模型推理，并注入系统收敛指令：「已达到本轮工具调用或步数上限，禁止继续调用任何工具。请立即基于目前已收集的所有项目事实与文档证据给出完整、结构化的最终回答；对尚未核实的部分如实说明，不得虚构。」；
     - 合成结果进入 `finalize` 正常交付用户（`RESULT_VERIFIED.forced = true` 保留供观测统计）；**仅当纯合成调用异常或输出为空时**才兜底 `FORCED_FINAL_TEXT`。
4. **消除工具事件双写乱序 + 补齐本地检索工具记账**：
   - 梳理 `graph.py` 与 Java `AgentToolInvocationService.java` 的事件写入边界：
     - Worker 在执行 `tools` 节点回调 Java 工具前，先 `await deps.emitter.flush()` 确保 `MODEL_COMPLETED` 与 `TOOL_CALL_PROPOSED` 严格先于工具执行事件落库；
     - 统一 `TOOL_CALL_STARTED` / `TOOL_CALL_COMPLETED` / `TOOL_CALL_FAILED` 的单一写入责任方（对经 Java 回调执行的工具，Python 不重复发 `TOOL_CALL_STARTED/COMPLETED`；进程内工具如 `search_project_knowledge` 由 Python 单一写入），彻底消灭同一 `toolCallId` 双写与时序倒置；
   - 修复 `agent_run.tool_calls_used` 结算，确保进程内执行的 `search_project_knowledge` 同样准确计入 `agent_run.tool_calls_used`（并与事件流/UI 活动数完全一致）。
5. **Observation Masking 按预算水位按需触发（消除大窗口“金鱼失忆”与 KV Cache 前缀失效）**：
   - 修改 `ai-collab-ai-worker/src/ai_collab_worker/agent/graph.py` 的 `_model_messages` / `_mask_observations`：不再无条件只保留最近 2 轮工具输出；仅当未折叠活跃消息总估算 token `>= floor(0.65 * soft_trigger_tokens)`（且 `soft_trigger_tokens > 0`）时才对早期工具输出执行 Observation Masking；
   - 在充裕上下文窗口（如 500K / 128K 且当前活跃 token 远低于 65% 软压缩线）内完整保留本轮所有工具结果，既杜绝模型反复重查同一只读工具、大幅降低步数/工具数与 Token 消耗，又保护 Prompt Cache 前缀稳定命中；小窗口触达 65% 水位后自动启用 Masking，85% 水位自动触发 `compact`。

> **收尾配置保留原则**：最终验收与交付收口时，**保留 `shitulelv` 与管理台现有的全部模型配置（不删除 ModelScope / DeepSeek / Ollama / 书生等任何已配置项）**；仅清理测试过程中遗留的脏审批提案或未跟踪临时日志文件。

### 6.2 标准化黑盒测试剧本（T1–T8，适配低级执行 Agent + 500K 魔搭 DeepSeek）

> **执行铁律**：被测模型统一选用 500K 魔搭 DeepSeek（`deepseek-ai/DeepSeek-V4.1-Flash-1017`）；下列提问原文**一字不许改写、严禁夹带任何内部工具名或“最多调用几次工具”等白盒指令**；每条用例独立记录 `runId / sessionId`、页面截图、固定 SQL 核验值与 `PASS / FAIL`，遇 `FAIL` 立刻停止上报，绝不偷换简单问题绕过。

| 编号 | 阶段 | 场景 | 固定真人自然语言输入（一字不改） | 客观通过判据（UI + DB） |
| --- | --- | --- | --- | --- |
| **T1** | 阶段 A | Agent 宽问题综合分析 | 「帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。」 | `status=SUCCEEDED`，`context_window_tokens=500000`，`forced=false`（或若触上限必经 `synthesize` 产出完整三部分答案，绝非空洞上限提示）；回答覆盖项目风险 + PITR + Django `on_commit` 且附真实引用；DB `agent_run_event` 无同一 `toolCallId` 双写、无乱序、`tool_calls_used` 与实际调用数一致。 |
| **T2** | 阶段 B | RAG 长答 + PITR 命中 + A/B 并发切换 | ① Django 800 字长答：「请结合项目资料详细说明 Django `transaction.on_commit` 的执行时机、回滚行为、嵌套 savepoint、测试环境 `captureOnCommitCallbacks` 以及常见生产坑，约 800 字。」<br>② PG PITR 问答：「PostgreSQL 17 做时间点恢复（PITR）需要配置哪些关键参数，完整恢复步骤和注意事项是什么？」<br>③ A/B 并发：会话 A 发 ① 后立刻切去会话 B 发「总结项目文档中 Kubernetes 的核心注意点」，再切回 A 观察。 | ①② 均完整流式落库并命中正确文档章节与真实引用（无超时、无“问答流未完成”）；③ A、B 两条流双双成功落库且状态零串台。 |
| **T3** | 阶段 B | 写操作审批闭环（批准 + 拒绝） | ①「根据项目现状，帮我新建一个本周内要完成的高优先级任务，标题叫“复核数据库 PITR 演练方案”，简述关键检查项。」→ 人工点「批准」<br>②「再帮我顺手建一个下周的低优先级任务“清理历史草稿”。」→ 人工点「拒绝」 | ① **只生成 1 个提案**，批准后 DB `task` 表恰好 +1、项目动态流出现带 Agent 标识的记录、通知未读更新；② 拒绝后 DB `task` 表 +0。 |
| **T4** | 阶段 B | 自然触发结构化澄清 | 「帮我把下周上线要做的几个任务都建一下。」（故意不给模块、负责人与截止日期）→ 收到追问后自然补充详情并回复 | 触发 `WAITING_FOR_USER_INPUT`（前端展示清晰待确认问题）→ 回复后无缝恢复完成。 |
| **T5** | 阶段 B | 暂停与续跑 | 「帮我通读项目里全部技术文档，整理一份给新成员的后端避坑手册，再对照项目现有任务看漏了哪些项。」→ 执行中途人工点「暂停」→ 输入「重点补上 K8s 和 SkyWalking 部分，继续吧」 | 成功进入 `PAUSED` → 续跑 `SUCCEEDED`，最终输出完整包含 K8s 与 SkyWalking。 |
| **T6** | 阶段 B | 页内切模型（禁切 + 大切小压缩） | ① 运行中观察模型选择器与后端拒切；② 空闲将长会话切换至小窗口模型后继续追问 | ① 运行中选择器禁用且后端拒绝中途换模；② 空闲切小窗口按新窗口重算预算或触发 `CONTEXT_COMPACTED` 并正常完成，回复下显示真实模型名、流式零闪烁。 |
| **T7** | 阶段 B | 项目记忆架构 × RocketMQ 双向闭环 | 在项目文档页真实修改/删除一份被记忆引用的来源文档 → 回 Agent 问相关业务问题 | L1 注入与 Redis 缓存命中；文档变更触发 `ai-memory-invalidation` 自动标 `STALE`/`SOURCE_REVOKED` 且下轮不召回；验证 `ai-memory-extraction` 防抖候选生成。原“Claude 记忆”仅指架构参考，不要求 Anthropic 服务商；可用通过验收的模型执行。 |
| **T8** | 阶段 B | AI 规划 + 「交给 Agent」+ 路由截图 | ① AI 规划选 DeepSeek 生成两阶段草稿预览（不落库任务）；② 文档/问答点击「交给 Agent」；③ `bsk` 覆盖源代码中全部带组件的路由、额外任务视图状态、二级抽屉/弹窗、窄屏与 `--scope auth` 未登录认证页 | ① 草稿生成成功；② 自动开新草稿对话并带上下文胶囊；③ 当前源 `router.ts` 的 35 个组件路由条目、额外任务里程碑视图状态与二级/窄屏证据全部外置归档并登记 SHA-256。 |

### 6.3 审批卡片去重与批准/拒绝续跑状态同步（2026-12-03 中途审查增补）
1. **消除审批卡片重复字段与裸 UUID 泄漏**：
   - `SemanticDiff.vue`：当 `before` / `after` / 扁平字段中已存在可读名称（如 `assigneeName` / `assigneeDisplayName`、`milestoneName`）时，自动过滤掉对应的内部 ID 字段（`assigneeId`、`milestoneId`），禁止同一概念渲染两行及向用户暴露裸 UUID；行 `:key` 使用唯一键避免碰撞。
   - `AgentApprovalCard.vue`：
     - **新建提案（CREATE，无 `before`）**：主体只保留一份清晰的人类可读字段摘要（标题、状态、优先级、负责人姓名、日期、预计工时与可折叠/限行的描述预览），不再把整块 `未设置 → xxx` 的 `SemanticDiff` 重复铺开一遍；
     - **修改提案（UPDATE，存在 `before` 与 `after`）**：展示精简的 `旧值 → 新值` 差异；
     - 完整结构化 diff 统一收纳在卡片底部的默认折叠 `<details><summary>技术详情</summary>` 中。
2. **修复拒绝/批准后上一步状态与自动续跑衔接**：
   - `use-agent-workspace.ts`：`reject()` 成功后补齐 `await restoreSession(sessionId.value)`（与 `approve()` 对齐），确保后端 `requeueWaitingRun` 唤醒 Worker 后，前端立即同步 run 状态、重连 SSE 实时承接 Agent 拒绝后的确认回复，不再僵在 `WAITING_FOR_APPROVAL` 等待手动刷新。
   - `agent-activity.ts`：当某条审批写工具在收到 `APPROVAL_APPROVED` / `APPROVAL_REJECTED`（或 `APPROVAL_EXPIRED`）收口时，同步收敛对应未关闭的写工具活动行状态，避免出现「提案已处理，但上面那一步工具状态仍停在等待/进行中」的割裂观感。
   - 补充对应前端单元测试，并在 T3 审批实测中顺带验证批准与拒绝后均自动唤醒 Agent 续跑并实时更新状态与卡片视觉。

**实施记录（2026-12-03）**：以上前端改动已落地。前端目标测试 6 个文件 99 项通过；全量 pnpm lint/typecheck/test/build 通过（lint 0 errors、621 tests）。审批卡片实机图和哈希见 [ui-routes.md](../acceptance-evidence/2026-12-02/full-site-and-ai-readiness/ui-routes.md) 的 2026-12-03 补充证据。
