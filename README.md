<div align="center">

# AI Collab

### AI 驱动的项目协作与知识管理平台

<p align="center">
  <a href="https://github.com/BangShou1st/ai-collab/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/BangShou1st/ai-collab/ci.yml?branch=main&label=CI%20Build&logo=github" alt="CI Status" />
  </a>
  <img src="https://img.shields.io/badge/Java-21-orange.svg?logo=openjdk" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-4.1.0-brightgreen.svg?logo=springboot" alt="Spring Boot 4.1.0" />
  <img src="https://img.shields.io/badge/Python-3.13-3776AB.svg?logo=python&logoColor=white" alt="Python 3.13" />
  <img src="https://img.shields.io/badge/FastAPI-inference%20API-009688.svg?logo=fastapi&logoColor=white" alt="FastAPI" />
  <img src="https://img.shields.io/badge/LangGraph-agent%20runtime-1C3C3C.svg" alt="LangGraph" />
  <img src="https://img.shields.io/badge/Vue-3.5-4FC08D.svg?logo=vuedotjs" alt="Vue 3.5" />
  <img src="https://img.shields.io/badge/TypeScript-5.8-blue.svg?logo=typescript" alt="TypeScript 5.8" />
  <img src="https://img.shields.io/badge/PostgreSQL-17%20%2B%20pgvector-336791.svg?logo=postgresql" alt="PostgreSQL 17" />
  <img src="https://img.shields.io/badge/Redis-7-red.svg?logo=redis" alt="Redis 7" />
  <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License" />
</p>

<p align="center">
  <b>融合项目管理 · RAG 知识库 · 两阶段 AI 任务规划 · 受控协作 Agent 的一体化研发协作中枢</b>
</p>

<p align="center">
  <a href="https://ai-collab-web.pages.dev" target="_blank">
    <img src="https://img.shields.io/badge/🚀%20在线演示%20Live%20Demo-https%3A%2F%2Fai--collab--web.pages.dev-0052FF?style=for-the-badge&logo=cloudflare-pages&logoColor=white" alt="Live Demo" />
  </a>
</p>

---

[🌐 在线演示 (Live Demo)](https://ai-collab-web.pages.dev) • [功能特性](#-核心功能) • [界面预览](#-界面预览) • [系统架构](#-系统架构) • [技术栈](#-技术栈) • [快速开始](#-快速开始) • [AI 模型接入](#-ai-模型接入) • [分支与开发规范](#-分支与开发规范)

</div>

<br />

> [!TIP]
> 🚀 **正式站在线演示已就绪**：**[https://ai-collab-web.pages.dev](https://ai-collab-web.pages.dev)**  
> 现已开放全功能公开体验，包含：现代化协作工作台、敏捷任务看板、带段落溯源的 RAG 知识库、两阶段自省式 AI 规划与受控协作 Agent 审批流。

## 📖 项目简介

项目团队在研发协同中常常面临典型痛点：

* **协作工具割裂**：需求、文档、看板分散在不同软件中，难以形成统一的项目全景。
* **团队知识流失**：技术选型、架构决策、论文与规格书散落各处，缺乏结构化沉淀与高效检索手段。
* **任务拆解困难**：经验不足的团队容易漏排核心依赖、估时不准，缺乏科学的任务解构与排期方法。
* **AI 协助无序**：公网大模型仅能提供泛化建议，不了解具体项目上下文；且模型写操作缺乏有效审计与拦截机制。

**AI Collab** 是 AI 驱动的项目协作与知识管理平台，适用于产品研发、客户交付、内部项目与研究探索等多种团队场景。它将**敏捷任务看板**、**基于 pgvector 的企业级 RAG 知识库**、**两阶段自省式 AI 任务规划**以及**带人机审批机制的受控 Agent**无缝融合，提供全流程、可追溯、高可靠的智能协作体验。

---

## 📸 界面预览

<div align="center">

| 现代 SaaS 协作工作台 | 敏捷任务看板与状态流转 |
| :---: | :---: |
| <img src="docs/images/01-workbench-home.png" alt="现代 SaaS 协作工作台" width="100%" /> | <img src="docs/images/02-task-board.png" alt="敏捷任务看板与状态流转" width="100%" /> |
| **甘特图排期与里程碑全景** | **两阶段自省式 AI 任务规划** |
| <img src="docs/images/03-tasks-gantt.png" alt="甘特图排期与里程碑全景" width="100%" /> | <img src="docs/images/04-task-planning.png" alt="两阶段自省式 AI 任务规划" width="100%" /> |
| **受控协作 Agent 运行时与审批流** | **项目深度洞察与 AI 智能周报** |
| <img src="docs/images/05-agent-workspace.png" alt="受控协作 Agent 运行时与审批流" width="100%" /> | <img src="docs/images/06-weekly-report.png" alt="项目深度洞察与 AI 智能周报" width="100%" /> |
| **RAG 知识库精准溯源问答** | **飞书多维知识连接器与 OAuth 授权** |
| <img src="docs/images/07-knowledge-rag.png" alt="RAG 知识库精准溯源问答" width="100%" /> | <img src="docs/images/08-feishu-connector.png" alt="飞书多维知识连接器与 OAuth 授权" width="100%" /> |
| **项目级只读 MCP 集成** | **统一 AI 模型网关与凭据安全** |
| <img src="docs/images/09-storage-connector.png" alt="项目级只读 MCP 工具集成" width="100%" /> | <img src="docs/images/10-ai-settings.png" alt="统一 AI 模型网关与凭据安全" width="100%" /> |
| **项目延期与依赖风险多维预警** | **文档资产与向量切块管理** |
| <img src="docs/images/11-risk-analysis.png" alt="项目延期与依赖风险多维预警" width="100%" /> | <img src="docs/images/12-document-assets.png" alt="文档资产与向量切块管理" width="100%" /> |

</div>

---

## ✨ 核心功能

```mermaid
mindmap
  root((AI Collab))
    全景项目协作
      SaaS 工作台与生命周期
      敏捷看板与 Redis 聚合缓存
      DAG 依赖环检测与拓扑排序
      甘特图排期与日历视图
      中文操作审计追踪流水
    企业级 RAG 知识库与数据连接
      Apache Tika 多源文档解析
      智能分块与 pgvector 语义检索
      段落级溯源与 SSE 流式问答
      飞书云文档与知识库生态连接
      对象存储增量扫描与孤儿清理
    两阶段自省式 AI 任务规划
      骨架生成与细节填充管线
      单里程碑自省式局部展开
      主从交互编辑与结构审校
      严格 Schema 校验防幻觉
      全链路事务性幂等落库
    受控协作 Agent
      多模型原生 Tool Calling
      按需调用内置研发 Skill
      写操作审批流 Semantic Diff
      演进式项目长期记忆
      执行链路追踪与状态可视化
      只读 MCP 工具安全接入
    实时协作能力
      项目动态流与稳定游标分页
      成员未读计数与读时清零
      在线心跳与项目日活
      Lua 滑动窗口限流
      RocketMQ 项目事务消息
    项目多维智能洞察
      AI 智能周报自动归纳
      延期与依赖风险多维预警
      团队成员负载平衡分析
      多项目视图隔离与权限约束
```

### 1. 🎯 全景项目协作 (Project & Work Collaboration)
* **现代 SaaS 工作台与生命周期**：支持 `ACTIVE`、`ARCHIVED`、`COMPLETED`、`DELETED` 四态生命周期管理；基于 `OWNER` / `ADMIN` / `MEMBER` 三级 RBAC 在服务端执行强权限校验。
* **敏捷看板与 Redis 聚合缓存**：支持拖拽流转和批量操作。项目概览缓存任务统计与里程碑进度，相关写入提交后尝试清除缓存。默认在写入缓存 81–99 秒后按需刷新，刷新持续失败时条目最多保留 399 秒。
* **统一任务中心与 DAG 依赖拓扑**：集中化跨里程碑管理任务项，严格内置有向无环图（DAG）环检测算法与拓扑排序，防范循环依赖死锁。
* **甘特图与日历全景**：直观展示项目各里程碑节点与任务时间线，任务超期与临期自动预警高亮。
* **完整操作审计流水**：记录关键业务变更流水，自动生成语义清晰的中文审计摘要与脱敏上下文。
* **实时协作能力（Redis + RocketMQ）**：项目动态流用 ZSET 承载，客户端持有 `(score, member)` 稳定游标翻页（同一毫秒的多条事件不漏不重）；成员未读计数用 Hash 承载并支持读时清零与数据库回刷；在线状态用 TTL 心跳、项目日活用 HyperLogLog 近似统计；成员数 ≤ 200 的项目写扩散、超过阈值改为项目级读扩散；项目写操作经 RocketMQ `project-events` 事务消息投递到动态流 / 未读计数 / 站内通知三个消费组，消费幂等由数据库唯一约束与条件更新保证，去重标记只在副作用成功之后写入。

### 2. 📚 企业级 RAG 知识库与数据连接器 (Knowledge Base & Connectors)
* **多源格式智能解析**：集成 Apache Tika 3.3.0，支持 PDF、DOCX、Markdown、TXT 等格式文档的高保真内容提取与结构化解析。
* **精细化分块与 pgvector 检索**：Java 解析文档、持久化正文并复核引用。Python AI worker 通过 Redis Stream 构建索引，在 PostgreSQL 17、pgvector 和 pg_trgm 上执行向量与关键词检索。
* **段落级流式溯源问答**：基于 Server-Sent Events (SSE) 实时打字机流式输出，每个论断精准关联原始文档切片与可点击跳转的溯源证据卡片。
* **飞书多维知识连接器 (Feishu / Lark Connector)**：支持通过标准 OAuth 2.0 PKCE 流程绑定飞书知识空间与文件夹，一键映射并同步飞书云文档；支持 Webhook 事件驱动的增量更新与细粒度撤权安全隔离，将团队在飞书沉淀的规格书、设计案与会议纪要等无缝汇入 RAG 检索体系。
* **对象存储增量 Connector 与孤儿清理**：内置 S3/MinIO 对象存储数据源连接器，支持按存储桶增量扫描接入文档资产，并提供跨存储不可变对象 Key 隔离、租约心跳失权防护与定时孤儿文件安全收敛。

### 3. 🧠 两阶段自省式 AI 任务规划 (Two-Phase Task Planning)
* **两阶段生成管线**：
  * *阶段一（骨架生成）*：结合项目背景与知识库资产，提炼项目核心里程碑与顶层交付物架构。
  * *阶段二（细节填充）*：基于骨架逐级下钻，细化任务属性、执行周期、优先级与依赖拓扑。
  * *P5 服务化*：Java 保留 attempt/租约/权限/终检/确认，Python worker 承担提示词、模型、检索与分批修复/反思编排。
* **单里程碑局部展开与交互编辑**：支持针对特定里程碑发起局部自省式任务细化与多轮追加，提供主从联动交互编辑面板，支持自由拖拽与增删改。
* **严格 Schema 校验**：强类型结构化 JSON 格式校验器，结合后置断言与修复重试，有效遏制模型幻觉导致的字段缺失或结构错乱。
* **事务性幂等落库**：规划确认落库走全链路数据库事务保护，依托分布式锁与版本校验保障并发下的幂等落库。

### 4. 🤖 受控协作 Agent (Controlled Collaborative Agent)
* **统一原生 Tool Calling**：对齐 OpenAI、Anthropic Claude、Google Gemini 等主流大模型 Function Calling 原生协议，并支持用户自定义兼容端点与管理员发布的全站共享模型。
* **内置研发工作流按需调用**：无需先选 Scenario；通用会话可调用 Skill，所有写操作都由服务端 RBAC 与人工审批把关：
  1. `ProjectHealthScenario`：项目全生命周期健康度诊断与预警。
  2. `ProjectResearchScenario`：项目领域背景、竞品及前沿技术调研。
  3. `WeeklyReportScenario`：基于近期任务与进展自动草拟周报。
  4. `DeliveryReadinessScenario`：发布交付就绪状态核验与缺漏检查。
  5. `IterationPlanningScenario`：迭代排期规划与工作量合理性建议。
  6. `MeetingToTasksScenario`：会议纪要一键结构化提取并转化为待办任务。
* **受控审批流与 Semantic Diff (Human-in-the-Loop)**：所有具有副作用的写操作（创建/修改/删除任务、变更里程碑、更新项目记忆）自动被审批守卫拦截，以 Semantic Diff 形式向用户呈现变更差异，用户在前端确认后方可落库。
* **演进式项目长期记忆 (Project Memory)**：动态沉淀团队架构偏好、技术规范与重要决策约束，在跨会话中持续注入上下文。
* **执行链路追踪与状态可视化**：全流程 SSE 事件推送，展示思考过程、工具调用链、审批等待态与断线重连（`Last-Event-ID`）自愈。
* **安全只读 MCP 扩展**：支持接入外部 Model Context Protocol 服务的只读工具白名单，数据经安全清洗后注入模型。

### 5. 📊 项目多维智能洞察 (Intelligent Project Insights)
* **AI 智能周报自动归纳**：一键聚合周期内已完成、进行中任务与关键进展，自动提炼阶段性总结、遗留问题与下周规划。
* **延期与依赖风险多维预警**：结合 DAG 依赖关系与任务工期实时计算关键路径阻塞点，提前发现延期瓶颈。
* **团队成员负载平衡**：多维度统计成员待办数量、工时负荷与任务分布，辅助负责人合理分配开发精力。
* **跨项目视图隔离与权限收敛**：严格受控于服务端的项目隔离机制，确保跨团队、跨空间数据边界安全。

---

## 🏗️ 系统架构

```mermaid
flowchart TB
  UI["Vue 3 + TypeScript<br/>项目协作 · 知识库 · 规划 · Agent"]

  subgraph Control["Java 21 控制面 · Spring Boot"]
    API["REST API · SSE 出口"]
    Guard["权限 · 状态机 · Run/Plan 租约"]
    Approval["写操作审批 · Semantic Diff"]
    Lease["模型凭据加密保管与按次租借"]
  end

  subgraph Inference["Python 3.13 推理面 · FastAPI + LangGraph"]
    Worker["RAG 检索与问答 · Agent Harness · AI 规划"]
    Context["5 层上下文 · 按需 Skill · H/T/L 压缩 · synthesize 收尾"]
  end

  subgraph Infra["数据与消息"]
    PG[("PostgreSQL 17<br/>业务 · ai_index · ai_runtime")]
    Redis[("Redis 7<br/>缓存 · Stream")]
    MQ{{"RocketMQ 事务消息"}}
    MinIO[("MinIO 文档与附件")]
    Memory["记忆失效与候选抽取消费组"]
  end

  Model["OpenAI 兼容 · Anthropic · Gemini · ModelScope · Ollama"]

  UI -->|"REST / SSE"| API
  API --> Guard
  Guard --> PG
  Guard -->|"Run / Plan 派发"| Redis
  Redis --> Worker
  Worker --> Context
  Worker -->|"Ed25519 短令牌租借"| Lease
  Lease --> Worker
  Worker -->|"按本次模型调用"| Model
  Worker -->|"受限索引与检索"| PG
  Worker -->|"工具 / 事件 / 结果回调"| API
  API --> Approval
  API --> MinIO
  Guard -->|"事务消息"| MQ
  MQ --> Memory
  Memory --> PG
  Memory --> Redis
```

Java 控制面负责身份、权限、状态、租约、人工审批、事件持久化与 SSE；Python 推理面负责检索、
模型调用、Agent 推理和规划生成。业务写操作仍由 Java 在审批后落库。RocketMQ 将已提交的
项目与 Agent 事件送入幂等消费组，驱动项目记忆失效、候选抽取和 Redis L1 缓存刷新。

### Agent 受控审批与执行时序

> **P4 起推理循环已迁 Python LangGraph**：Java 保留控制面（run 状态机/租约/权限/工具执行/
> 审批/事件落库/SSE 出口），Python worker 负责 `prepare → agent → tools → finalize` 与
> Postgres checkpoint。审批挂起由 Python `interrupt` 触发，Java 置 `WAITING_FOR_APPROVAL`，
> 审批后 `claim_version+1` 重派发并从 checkpoint 恢复。实测见
> [P4 收尾验收](docs/acceptance-evidence/2026-11-29/p4-agent-service-split-closeout/README.md)。

> **P5 起任务规划推理已迁 Python**：Java 创建 attempt/租约并通过 Redis Stream 派发
> `PLAN_GENERATE`，Python worker 负责骨架、分批细节、修复、反思、提示词与本地检索；
> Java 继续做权限、`active_attempt_id + generation_seq` fencing、Schema/业务规则终检、
> 人工编辑与幂等确认落库。全量生成、细节重试、局部重生成、Agent `seedEvidence`、
> 取消、Worker 重启和旧 attempt 拒收见
> [P5 验收](docs/acceptance-evidence/2026-11-29/p5-planning-python/README.md)。

> **P7 起做减法**：Java 侧的旧推理入口已全部删除——规划生成 / 修复 / 反思
> （`TaskPlanGenerationOrchestrator` 等）、Java 侧检索与索引代次、进程内模型调用与
> 模式开关（`RERANK_MODE` / `DECIDE_MODE` / `PLANNING_DRAFT_MODE` /
> `INTERNAL_AI_TOKEN_MODE=static`）均已下线，只保留黑名单守卫防止回归。Java 侧模型网关
> （`ChatModelGateway` / `ModelTurnGateway`）收窄为**仅管理面「AI 供应商能力探针」**一个
> 消费者，业务推理（RAG / 问答 / Agent / 规划）全部在 Python worker。规划结构化 schema
> 契约迁到 `planning/domain/PlanningSchemaTemplates.java`，作为 Python 生成与能力探针的
> 单一来源。同时新增 Flyway **V111** 一次性删除 19 张已无运行时引用的废弃表
> （`document_chunk`、`embedding_index_*`、`project_embedding_config` 等）。

> **2026-12-01 Agent Harness 收口（V112）**：通用 Agent 会话按成员隔离，Skill 按需使用，
> 写工具统一生成审批提案；会话预算、压缩摘要与记忆快照进入 Java↔Python 契约，历史消息按
> 压缩边界裁剪，工具 Schema 只通过原生 Tool Calling 下发。项目文档变更、Agent 收口和审批
> 提案事件进入 RocketMQ，记忆失效与自动抽取由独立消费组处理。工作台提供单一顶部条、行内
> 审批和上下文/轨迹/产物三栏检查器。实现与验证证据见
> [Harness Workspace 验收记录](docs/acceptance-evidence/2026-12-01/harness-workspace-mq-fusion/README.md)。

> **V113**：个人 AI Provider 可单独声明上下文窗口；个人值按未核实估算覆盖共享模型档案，留空则沿用管理员档案与保守默认值。

> **V114**：新增服务商连接与连接下多模型配置，并为 Agent Run / 规划草稿保存显式模型 ID；AI 业务页面按次选模，不再使用用途分配或默认模型。

> **Agent 上下文治理**：Worker 仅在未折叠消息估算达到 `soft_trigger_tokens` 的 65%（且软线大于 0）时折叠较早的工具结果；宽裕上下文会保留完整工具证据和稳定的提示词前缀。压缩优先使用服务端软线，未提供时按模型窗口的 85% 作为兜底。

### Agent Harness

Python Worker 将上下文按稳定程度分成 5 层：静态系统内核与工具 Schema、项目记忆目录、按需 Skill、
对话历史与压缩摘要、每轮变化的请求尾部。Observation Masking 只折叠超过水位的早期工具观察；
最近两轮和低于触发线的证据保持原样。`H/T/L` 预算控制动态压缩：到 `T` 时归并较早轮次，压缩到
`L` 以下；会话预算进入 `FINALIZE` 后保留一次禁用工具的 `synthesize` 收尾机会，`EXHAUSTED`
则阻止新的工具调用。

审批提案以 Semantic Diff 展示字段变更；多轮对话沿压缩边界继续恢复，SSE 用 `Last-Event-ID`
重放持久事件并续接。500K DeepSeek 的 T1 实测中，206,449 个输入 token 有 174,336 个缓存 token
（84.4%），完整记录见[全站验收报告](docs/acceptance-evidence/2026-12-02/full-site-and-ai-readiness/report.md)。

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户 (Frontend)
    participant Agent as Agent 控制面 (Backend)
    participant Stream as Redis Stream
    participant Worker as Python AI Worker (LangGraph)
    participant Model as 大模型 (厂商 API)
    participant Guard as 审批与安全守卫 (Guard)
    participant DB as 业务数据库 (Postgres)

    User->>Agent: 发送指令（例如："将本周未完成任务延期至下个里程碑"）
    Agent->>DB: 创建 run / claim_version，落库
    Agent->>Stream: XADD 派发 AgentRun 任务
    Stream->>Worker: 消费任务（claim + 心跳 + epoch fencing）
    Worker->>Agent: 租借短期凭据（Ed25519 短令牌，≤5 分钟）
    Agent-->>Worker: 返回凭据（仅内存，不落盘）
    Worker->>Model: 携带项目上下文与工具定义请求推理
    Model-->>Worker: 触发写工具调用 (UpdateTaskApprovalAgentTool)
    Worker->>Agent: 回调工具调用（invocationId 幂等）
    Agent->>Guard: 拦截工具执行，创建待审批记录
    Guard-->>Agent: 挂起当前步，生成 Approval ID
    Agent-->>User: 通过 SSE 推送审批卡片（含参数对比 Semantic Diff）
    Note over User: 用户审查变动内容与风险
    alt 用户同意审批 (Approve)
        User->>Agent: POST /approvals/{id}/resolve (status=APPROVED)
        Agent->>DB: 开启事务，执行任务写更新
        DB-->>Agent: 更新成功
        Agent->>Worker: 回传工具执行成功结果（claim_version+1 重派发）
        Worker->>Model: 从 checkpoint 继续推理，输出自然语言总结
        Worker->>Agent: 回传最终结果与事件
        Agent-->>User: SSE 流式推送最终完成回答
    else 用户拒绝审批 (Reject)
        User->>Agent: POST /approvals/{id}/resolve (status=REJECTED)
        Agent->>Worker: 回传工具调用被用户拒绝
        Worker->>Model: 调整策略或向用户说明取消
        Agent-->>User: 推送取消结果
    end
```

---

## 🛠️ 技术栈

| 层次 | 核心技术 | 版本 | 核心用途与特性 |
|---|---|---|---|
| **后端运行环境** | Java | `21 (LTS)` | 虚拟线程、强封装、新语言特性 |
| **后端框架** | Spring Boot | `4.1.0` | 核心服务容器、Spring Security、OAuth2 Resource Server |
| **持久层** | MyBatis-Plus | `3.5.17` | 高性能 ORM、条件构造器、分页插件 |
| **数据库版本迁移** | Flyway | - | 连续递增版本迁移脚本（**V1–V114**，共 114 个版本，严禁篡改历史） |
| **文档解析引擎** | Apache Tika | `3.3.0` | 多源文档结构化内容与元数据提取 |
| **模型协议适配** | AI Model Bridge | `0.2.0` | 统一 OpenAI 兼容 / Anthropic / Gemini 的 Chat、SSE、Tool Calling 与错误语义 |
| **Python AI worker** | Python / FastAPI / LangGraph | `3.13` / - | P5 规划推理、P4 Agent 图、P3 问答与检索；Redis Stream 消费、Ed25519 短令牌、PromptPack |
| **前端框架** | Vue | `3.5.18` | Composition API、`<script setup>` 高性能渲染 |
| **类型系统** | TypeScript | `5.8.3` | 全栈严格类型安全，消除隐式 `any` |
| **构建工具** | Vite | `7.1.3` | 秒级热更新、Rollup 生产打包 |
| **状态管理** | Pinia | `3.0.3` | 模块化轻量级 Store，内存态安全令牌机制 |
| **UI 组件库** | Element Plus | `2.10.7` | 现代化后台管理交互组件库 |
| **主数据库** | PostgreSQL | `17` | 关系型业务数据存储 |
| **向量扩展** | pgvector | `0.8+` | 高维向量相似度检索（HNSW / IVFFlat 索引） |
| **缓存/分布式锁** | Redis + Redisson | `7-alpine` / `4.8.0` | 看板 Cache Aside + 逻辑过期 + 跨实例互斥重建；动态流 ZSET、未读计数 Hash、在线心跳 TTL、日活 HyperLogLog、Lua 滑动窗口限流；Agent 租约与协作定时任务分布式锁 |
| **事务消息** | RocketMQ | `5.3.3` | 文档注册、项目协作事件与记忆保鲜/抽取旁路（半消息 + 回查裁决 + 幂等消费组） |
| **对象存储** | MinIO | `RELEASE.2026-09` | 原始文档、附件与资产对象持久化 |
| **测试框架** | Vitest / JUnit 5 / pytest | `3.2.4` / `5.x` / `9.x` | 前端、Java 与 Python Worker 分别执行完整门禁；后端集成测试使用 Testcontainers |

---

## 🚀 快速开始

### 环境依赖

* **JDK**: 21+
* **Node.js**: 22+
* **pnpm**: 11+
* **Python**: 3.13+、`uv`
* **Docker Desktop**: 必须保持后台运行（WSL2 后端），提供 PostgreSQL、Redis、MinIO 容器。

> [!TIP]
> **只是想直接使用（不是二次开发）？** 不需要 JDK/Node/pnpm，安装 Docker Desktop 后一键部署即可：
>
> ```powershell
> .\ai-collab-deploy\install.ps1 install          # Windows
> ./ai-collab-deploy/install.sh install           # Linux / macOS
> .\ai-collab-deploy\install.ps1 bootstrap-admin  # 创建首位管理员（密码仅显示一次）
> ```
>
> 正式镜像发布在 GHCR 且为 Private：匿名拉取失败时脚本自动回退源码构建（仍只需 Docker，耗时数分钟）；
> 有仓库读权限可先 `docker login ghcr.io` 加速。详见 [本地一键安装指南](docs/deployment/local-install.md) 与 [服务器部署指南](docs/deployment/server-install.md)。

---

### 1. 克隆代码与配置环境变量

```bash
git clone https://github.com/BangShou1st/ai-collab.git
cd ai-collab
```

初始化本地开发环境变量配置文件（仓库根目录 `.env` 为本地开发的配置源）：

* **Linux / macOS**:
  ```bash
  [ -e .env ] || cp .env.example .env
  ```
* **Windows (PowerShell)**:
  ```powershell
  if (!(Test-Path .env)) { Copy-Item .env.example .env }
  ```

> [!TIP]
> 打开根目录 `.env`，按需修改各服务的 `change-me` 占位符（如数据库密码、JWT 密钥、AI 模型 Key）。

生产环境使用独立的 [`compose.prod.yml`](ai-collab-deploy/compose.prod.yml)、[配置模板](ai-collab-deploy/prod.env.example)与[部署和恢复指南](docs/deployment/production-foundation.md)。生产默认开放普通用户注册，新账号不自动成为系统管理员；真实秘密保存在仓库外。一键部署工程已通过[最终部署验收](docs/acceptance-evidence/2026-11-01/FINAL-DEPLOY-ACCEPTANCE-01/acceptance-summary.md)（GHCR 镜像发布 + 干净环境部署闭环）；真实公网服务器的端到端验收尚未执行，正式上线前仍须完成。一键服务器安装见 [server-install.md](docs/deployment/server-install.md)，旧部署迁移见 [migration.md](docs/deployment/migration.md)。

生产默认 `MQ_ENABLED=false`，省略 RocketMQ 容器。设为 `true` 时，生产部署脚本自动启用 `mq` profile。手动执行 Compose 命令时加 `--profile mq`。[生产拓扑与切换说明](docs/deployment/production-foundation.md)

---

### 2. 本地开发推荐入口（Windows 首选）

仓库根目录内置了一键开发维护脚本 [`dev.ps1`](dev.ps1)：

```powershell
# 1. 首次进入前端目录安装依赖
cd ai-collab-frontend
pnpm install --frozen-lockfile
cd ..

# 2. 一键启动基础设施容器 + 本机运行后端源码与前端 Vite
.\dev.ps1 start

# 3. 在另一个 PowerShell 窗口启动 Python Worker（先按下方 Worker 配置说明注入白名单变量）
cd ai-collab-ai-worker
uv sync --frozen
uv run --locked python run_worker_selector.py

# 4. 只读环境预检：依赖版本、.env 必填键、端口占用、基础设施健康、
#    飞书 OAuth 回调格式（未配置飞书仅提示，不阻断本地开发）
.\dev.ps1 doctor

# 5. 检查各服务运行与健康探针状态
.\dev.ps1 status

# 6. 开发完成后停止后端与前端进程（保持数据库容器与数据卷不变）
.\dev.ps1 stop

# 7. （可选）完全停止后台 Postgres/Redis/MinIO 容器
.\dev.ps1 stop-infra

# 7b. （可选）M2 双实例验收：本地起两个后端实例（8090/8082，管理端口 8091/8083，
#     第二实例走 local+dual profile），共享同一套基础设施与 MQ 拓扑
.\dev.ps1 start-dual

# 8. （可选）检查实际 Java 代理选路与 CONNECT/TLS，不发送模型请求
.\dev.ps1 diagnose-proxy
```

> **`dev.ps1` 的优势**：
> 1. 后台静默运行后端与前端，不抢占焦点、不弹多余黑窗。
> 2. 自动检查端口占用，自动进行 `/actuator/health` 探针轮询检测。
> 3. 严格复用已有数据容器，防止由于频繁 `down` 导致卷冲突。

后端启动入口和 Maven/Surefire 已默认在 JVM 启动前开启 JDK 系统代理发现，无需每次填写本机代理端口。
IDE 直接运行请设置 VM option `-Djava.net.useSystemProxies=true`；已有 JVM 需重启一次。
优先级、环境变量/NO_PROXY 语法、脱敏诊断和限制见[模型网络代理指南](docs/development/model-network-proxy.md)。

Worker 不读取 `.env`，只接收 `AI_WORKER_ED25519_PUBLIC_KEYS`、`JAVA_INTERNAL_BASE_URL`、
`REDIS_URL` 与 `AI_INDEX_DATABASE_URL` 等白名单变量；配置方式和只读数据库角色说明见
[本地开发指南](docs/local-development.md)。禁止将 Provider API Key、JWT、Java 私钥或 PostgreSQL 业务账号传给 Python Worker。

---

### 3. 手动启动模式（跨平台）

#### 第一步：启动基础设施

```bash
docker compose --env-file .env -f ai-collab-deploy/docker-compose.yml up -d --no-deps --no-recreate postgres redis minio
```

#### 第二步：启动后端

```bash
cd ai-collab-backend
# Linux / macOS
bash ./mvnw spring-boot:run -Dspring-boot.run.profiles=local

# Windows PowerShell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
```

> **Windows 上跑后端测试必须用 `mvnw.cmd`，不要用 `bash ./mvnw`。**
> `bash ./mvnw` 在 WSL 里用的是 **Linux 版 JDK**（`/usr/bin/java`），
> 它看不到 Docker Desktop 的命名管道，Testcontainers 会整体退化成「找不到 Docker 环境」：
> **容器类用例被静默跳过**（P7 实测：`bash ./mvnw verify` = 2131 项里 **440 项跳过**，
> 而 `mvnw.cmd verify` 才是真实的容器覆盖）。
> 识别特征：日志里出现
> `Could not find a valid Docker environment … UnixSocketClientProviderStrategy: /var/run/docker.sock`，
> 且 `Tests run: N, Skipped: N` 的类数量异常偏多。
> **判定口径**：容器类用例被整类跳过不算通过——CI 的 `container-test-guard.py` 就是为此设的门禁。

#### 第三步：启动前端

```bash
cd ai-collab-frontend
pnpm install --frozen-lockfile
pnpm dev --port 5173 --strictPort
```

---

### 4. 服务入口与默认账号

| 服务 | 地址 | 默认凭据 / 说明 |
|---|---|---|
| **前端应用界面** | [http://localhost:5173](http://localhost:5173) | 登录或注册新账号 |
| **后端 API 服务** | [http://localhost:8090](http://localhost:8090) | 当前本地验收配置的 RESTful API 端口；最终以根 `.env` 的 `SERVER_PORT` 为准 |
| **健康检查探针** | [http://localhost:8091/actuator/health](http://localhost:8091/actuator/health) | 当前本地验收配置的独立管理端口；容器部署时仅 compose 内网可达 |
| **Python AI Worker** | [http://localhost:9100/healthz](http://localhost:9100/healthz) | 本机 FastAPI 推理服务；就绪检查 `/readyz` |
| **MinIO 控制台** | [http://localhost:9001](http://localhost:9001) | 用户名/密码见 `.env` 中的 `MINIO_ROOT_USER` |
| **系统管理员账号** | - | 用户名：`owner`，密码见 `.env` 中的 `DEMO_OWNER_PASSWORD` |

> [!NOTE]
> * 本地开发环境下默认开放公开注册（`.env` 中 `AUTH_PUBLIC_REGISTRATION_ENABLED=true`）。
> * 登录和注册接口均内置 IP 与用户名的双重滑动窗口速率限制，保障系统安全。

---

## 🤖 AI 模型接入

V114 后，对话模型按**服务商连接 × 多模型**管理。服务商连接保存协议、Base URL、API Path 和加密后的 API Key；同一连接可挂载多个模型，每个模型独立设置显示名称、模型 ID、上下文窗口、输出上限、温度、能力和启用状态。管理员可将可用模型发布到全站共享池。

个人 AI 设置和管理员 AI 供应商页面只负责连接与模型管理；**知识问答、协作 Agent 和 AI 规划都在各自页面显式选择本次模型**。这些请求携带 `modelConfigId`，服务端校验模型和连接启用状态及调用权限；Agent Run 锁定本轮模型，审批、澄清、暂停后继续都沿用同一模型。新会话从大窗口切换到小窗口时，Worker 按所选模型窗口重算上下文预算，并在需要时先压缩历史。

Observation Masking 按活跃上下文水位触发：只有估算 token 达到正数软触发线的 65% 后，较早的工具观察才会被折叠，最近两轮工具结果始终保留。输入压缩使用服务端软触发线与模型窗口 85% 兜底线中的较低值；当软触发线未配置时，仍按模型窗口 85% 启动压缩。

AI 设置页不再配置「用途分配」或「默认模型」。重试或开始新一轮时可重新选择；正在运行的请求不能切换模型。

API Key 由 `MODEL_CONFIG_MASTER_KEY` 使用 AES-GCM 加密入库，接口只返回是否已配置，日志不记录凭据。Embedding 由管理员在管理中心单独配置，向量维度按所选模型实际输出设置。OpenAI 兼容、Anthropic Messages 与 Gemini 协议由模型适配器处理；MCP 外部工具白名单仍由项目管理员在「项目设置 → 集成与 MCP」管理。

服务商连接和模型的数据库演进位于新增迁移 `V114__provider_connections_and_explicit_model_selection.sql`；历史迁移 V1–V113 不修改。

### 可选的模型请求调优

下列选项影响上游模型请求参数，不改变页面显式选模、审批或凭据租借边界。

#### 关闭 ModelScope 等 OpenAI 兼容模型的 thinking（可选，默认关闭）

该透传默认关闭，`enabled=false` 或未配置模型时请求体与之前完全一致。

```yaml
ai:
  provider-extension-params:
    enabled: true
    models:
      # 列表形式：providerType 大小写不敏感，modelName 去空白后转小写匹配
      - providerType: OPENAI_COMPATIBLE
        modelName: "deepseek-ai/DeepSeek-V4.1-Flash-1017"
        enableThinking: false
        # reasoningEffort: none   # 可选：none / low / medium / high
```

说明：

* 仅对 `OPENAI_COMPATIBLE` 生效，Gemini / Anthropic 适配器行为不变。
* 白名单只允许 `enableThinking`（映射为 `enable_thinking`）与 `reasoningEffort`
  （映射为 `reasoning_effort`，取值 `none/low/medium/high`）；其它字段不存在，非法取值
  忽略，不会进入请求体。
* `models` 使用列表而不是 map：`providerType|modelName` 中的 `|`、`/`、`.` 在 Spring
  属性名绑定中不可靠，列表把两者当普通字符串绑定，更稳定。
* 该配置只影响 provider 请求体的扩展字段，不改变 `messages` / `response_format` / `tools`
  语义，也不改变模型选择与审批链路。

#### Gemini thinking 覆盖（可选，默认关闭）

用于 `gemini-3.5-flash-lite` 等模型：声明 `THINKING` 且完全不发 `thinkingConfig` 时，
3.5 会走默认思考（实测 2.1–12.6s）；而 `thinkingBudget=0` 在 3.5 上会返回 400。
延迟门禁需要显式压掉思考时，用以下环境变量（默认关闭，不改变现有请求体）：

```ini
AI_GEMINI_THINKING_ENABLED=true
AI_GEMINI_THINKING_BUDGET=1
# 或 AI_GEMINI_THINKING_LEVEL=minimal
```

也可在 `application.yml` 中为单个模型覆盖全局值：

```yaml
ai:
  gemini-thinking:
    enabled: true
    budget: 1
    models:
      # key 为 modelName（去首尾空白后小写）
      "gemini-3.5-flash-lite":
        level: minimal
```

优先级：per-model 覆盖全局；同一层内 `budget` 与 `level` 同时配置时 `budget` 优先并告警；
非法 `budget`（不在 0–32768）或 `level`（不在 `minimal/low/medium/high`）忽略并告警。
未配置或未启用时保持原语义（声明 `THINKING` → 不发 `thinkingConfig`；未声明 →
`thinkingBudget=0`）；配置命中时只发一次请求，不触发 400 去字段重试。

---

## 📂 代码库结构与规模事实

```
ai-collab/
├── ai-collab-backend/               # Spring Boot 4.1.0 后端工程（642 主源文件 / 约 5.1 万行）
│   ├── src/main/java/com/shitulelv/aicollab/
│   │   ├── auth/                    # 认证授权、JWT 签发、HttpOnly Cookie 轮换
│   │   ├── user/                    # 用户体系、个人资料、管理员控制中心
│   │   ├── project/                 # 项目管理、成员角色、邀请链接、中文审计日志
│   │   ├── work/                    # 任务看板、里程碑、DAG 依赖环检测、甘特图数据
│   │   ├── document/                # Tika 文档抽取、切块清洗、MinIO 存储
│   │   ├── knowledge/               # 问答中继（Python 生成）、会话与反馈、SSE 流式引用问答
│   │   ├── connector/               # 外部数据连接器（飞书知识库 OAuth/事件流同步、对象存储增量扫描）
│   │   ├── planning/                # 规划控制面：attempt/租约、Python 派发、Schema 终检、幂等确认落库
│   │   ├── agent/                   # 协作 Agent 运行时、按需 Skill、审批拦截器、长期记忆
│   │   ├── notification/            # 站内实时通知与未读计数
│   │   ├── common/                  # 全局统一响应包装、业务异常体系、MyBatis 序列化
│   │   └── infrastructure/          # 多厂商 Provider 管理与能力探针、向量适配器、安全清洗过滤网关
│   ├── src/main/resources/
│   │   ├── db/migration/            # Flyway 迁移脚本（连续递增 V1–V114，共 114 个版本）
│   │   └── application.yml          # 主配置模板与默认参数
│   └── src/test/                    # 完整单元测试与 Testcontainers 集成测试套件（1600+ 单元与集成测试）
├── ai-collab-frontend/              # Vue 3.5 + TypeScript 5.8 前端工程（234 源文件 / 约 3.8 万行）
│   ├── src/
│   │   ├── api/                     # 严格类型定义的 Axios 请求客户端与错误规范化层
│   │   ├── auth/                    # 内存态访问凭证、自动静默续期协调器
│   │   ├── shared/                  # 业务公共组件（AppShell 导航、Diff 对比面板等）
│   │   ├── stores/                  # Pinia 共享状态（authStore, projectContextStore 等）
│   │   ├── router.ts                # 前端路由与导航守卫配置
│   │   └── modules/                 # 按业务域划分的高内聚页面模块（Work, Agent, RAG 等）
│   └── vitest.config.ts             # Vitest 单元与组件交互测试套件（480+ 测试全绿）
├── ai-collab-deploy/                # 生产与开发 Docker Compose 编排
├── ai-collab-ai-worker/             # Python 认知面（P5 规划推理 + P4 Agent LangGraph + P3 问答/检索 + PromptPack）
├── docs/                            # 系统架构、模块设计、接口规范与历史归档（详见 docs/README.md）
├── tests/fixtures/documents/        # 知识库 RAG 评测与端到端测试的标准文档语料
├── dev.ps1                          # Windows 本地开发一键启停运维入口
├── .env.example                     # 完备的环境变量模板与中文配置说明
└── AGENTS.md                        # AI 编码助手的工程规范约束文档
```

---

## 🌿 分支与开发规范

为保证主干代码的生产可用性与严谨交付，本项目严格遵守规范：

```
                ┌────────────────────────────────┐
                │        origin/main             │
                │        (生产稳定发布主干)        │
                └───────────────▲────────────────┘
                                │ PR (CI 全绿 + 人工合并)
                ┌───────────────┴────────────────┐
                │        origin/dev              │
                │        (日常开发唯一分支)        │
                └───────────────▲────────────────┘
                                │ Git Push
                 开发者本地 dev 分支工作区
```

1. **分支职责明确**：
   * **`dev`**：唯一活跃开发分支。所有功能迭代、缺陷修复均直接提交至 `dev`。
   * **`main`**：生产环境受保护分支。**严禁直接 Push 到 `main`**。
2. **晋升合并路径**：
   * `dev` 升级到 `main` 必须通过 GitHub Pull Request（PR）。
   * 触发合并必须满足：**GitHub Actions CI 双矩阵（Backend Verify + Frontend Test）全绿**，由仓库负责人审核确认合入。
3. **提交规范**：
   * 提交信息遵循 [Conventional Commits](https://www.conventionalcommits.org/) 规范：`feat:` / `fix:` / `docs:` / `test:` / `refactor:` / `chore:`。
4. **提交前自检流水线**：
   ```bash
   # 前端代码检查
   cd ai-collab-frontend && pnpm lint && pnpm typecheck && pnpm test && pnpm build

   # 后端代码检查（Windows 用 .\mvnw.cmd；Linux/macOS 用 ./mvnw）
   cd ai-collab-backend && ./mvnw -B -ntp verify
   ```

---

## 📄 开源许可证

本项目采用 [MIT 许可证](LICENSE)。欢迎开发者参与交流与二次构建。

Agent 工具调度使用单 JVM 精确身份配额与有界准入（16 全局 / 4 用户 / 2 Run / 64 等待），详见 [调度设计](docs/design/agent-tool-concurrency.md)。
工具出站前保存执行证据；无法确认的潜在副作用记录为 UNKNOWN 并停止自动推进，受控规划按原 Invocation 查询已受理操作，详见 [远端结果与恢复设计](docs/design/agent-remote-outcome.md)。

Agent 诊断使用低频 PostgreSQL 快照与低基数进程指标，详见 [可观测性设计](docs/design/agent-observability.md) 和 [诊断手册](docs/design/agent-runtime-maintenance.md#21-agent-可靠性诊断p6-c)。
