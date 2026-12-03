<div align="center">

# AI Collab

### AI 驱动的项目协作与知识管理平台

<p align="center">
  <a href="https://github.com/BangShou1st/ai-collab/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/BangShou1st/ai-collab/ci.yml?branch=main&label=CI%20Build&logo=github" alt="CI Status" />
  </a>
  <img src="https://img.shields.io/badge/Java-21-orange.svg?logo=openjdk" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen.svg?logo=springboot" alt="Spring Boot 4.1" />
  <img src="https://img.shields.io/badge/Python-3.13-3776AB.svg?logo=python&logoColor=white" alt="Python 3.13" />
  <img src="https://img.shields.io/badge/LangGraph-Agent-1C3C3C.svg" alt="LangGraph" />
  <img src="https://img.shields.io/badge/Vue-3.5-4FC08D.svg?logo=vuedotjs" alt="Vue 3.5" />
  <img src="https://img.shields.io/badge/PostgreSQL-17%20%2B%20pgvector-336791.svg?logo=postgresql" alt="PostgreSQL 17" />
  <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License" />
</p>

<p align="center">
  <b>融合敏捷项目管理 · 溯源式 RAG 知识库 · 两阶段 AI 任务规划 · 人工审批协作 Agent 的一体化研发协作平台</b>
</p>

<p align="center">
  <a href="https://ai-collab-web.pages.dev" target="_blank">
    <img src="https://img.shields.io/badge/🚀%20在线演示%20Live%20Demo-ai--collab--web.pages.dev-0052FF?style=for-the-badge&logo=cloudflare-pages&logoColor=white" alt="Live Demo" />
  </a>
</p>

---

[在线演示](https://ai-collab-web.pages.dev) • [界面预览](#-界面预览) • [核心功能](#-核心功能) • [系统架构](#-系统架构) • [技术栈](#-技术栈) • [快速开始](#-快速开始) • [AI 模型接入](#-ai-模型接入) • [文档导航](#-项目结构与文档)

</div>

<br />

> [!TIP]
> 🚀 **在线演示站**：**[https://ai-collab-web.pages.dev](https://ai-collab-web.pages.dev)**  
> 开放完整产品体验，涵盖协作工作台、敏捷看板与甘特图、带原文溯源的 RAG 知识库、两阶段 AI 任务规划以及带人工审批的协作 Agent。

## 📖 项目简介

团队在产品研发、客户交付或研究探索中，往往面临四个常见割裂：

- **工具分散**：需求、文档、任务看板与排期散落在不同系统中，难以掌握项目全貌。
- **知识难沉淀**：架构方案、规格书、会议纪要和参考资料各自为政，新人和协作者检索成本高。
- **规划难落地**：从目标拆解到里程碑、工期和依赖关系耗时费力，容易遗漏关键阻塞点。
- **AI 难管控**：通用聊天工具缺乏项目上下文，而直接让 AI 修改项目数据又缺少权限边界与人工确认。

**AI Collab** 将**敏捷项目协作**、**基于 pgvector 的 RAG 知识库**、**两阶段 AI 任务规划**与**受控协作 Agent** 整合在同一工作台内：AI 可以读取项目任务与知识库给出有据可查的建议，而所有真正改动项目数据的写操作都必须经过人工审批确认后才会生效。

---

## 📸 界面预览

<div align="center">

| 协作工作台 | 敏捷任务看板 |
| :---: | :---: |
| <img src="docs/images/01-workbench-home.png" alt="协作工作台" width="100%" /> | <img src="docs/images/02-task-board.png" alt="敏捷任务看板" width="100%" /> |
| **甘特图排期与里程碑** | **两阶段 AI 任务规划** |
| <img src="docs/images/03-tasks-gantt.png" alt="甘特图排期与里程碑" width="100%" /> | <img src="docs/images/04-task-planning.png" alt="两阶段 AI 任务规划" width="100%" /> |
| **受控协作 Agent 与审批流** | **AI 智能周报与项目洞察** |
| <img src="docs/images/05-agent-workspace.png" alt="受控协作 Agent 与审批流" width="100%" /> | <img src="docs/images/06-weekly-report.png" alt="AI 智能周报与项目洞察" width="100%" /> |
| **RAG 知识库溯源问答** | **飞书知识库连接器** |
| <img src="docs/images/07-knowledge-rag.png" alt="RAG 知识库溯源问答" width="100%" /> | <img src="docs/images/08-feishu-connector.png" alt="飞书知识库连接器" width="100%" /> |
| **项目级只读 MCP 集成** | **多服务商 AI 模型配置** |
| <img src="docs/images/09-storage-connector.png" alt="项目级只读 MCP 集成" width="100%" /> | <img src="docs/images/10-ai-settings.png" alt="多服务商 AI 模型配置" width="100%" /> |
| **延期与依赖风险预警** | **文档资产与切片管理** |
| <img src="docs/images/11-risk-analysis.png" alt="延期与依赖风险预警" width="100%" /> | <img src="docs/images/12-document-assets.png" alt="文档资产与切片管理" width="100%" /> |

</div>

---

## ✨ 核心功能

### 1. 🎯 全景项目协作
- **项目与权限治理**：支持项目全生命周期管理（活跃、归档、完成等）及 `OWNER` / `ADMIN` / `MEMBER` 三级服务端 RBAC 权限控制，并提供邀请链接协作入组。
- **敏捷看板与统一任务中心**：支持任务拖拽流转、批量编辑、筛选检索，内置有向无环图（DAG）环检测与拓扑排序，杜绝循环依赖。
- **甘特图与日历排期**：直观呈现里程碑时间线、任务工期与临期/超期高亮。
- **实时动态与审计追踪**：提供项目动态流、成员未读计数、站内通知与语义化的中文操作审计日志。

### 2. 📚 企业级 RAG 知识库与数据连接器
- **多格式文档解析**：集成 Apache Tika，支持 PDF、DOCX、Markdown、TXT 等常见文档自动解析、清洗与结构化切片。
- **混合检索与原文溯源**：结合 PostgreSQL + `pgvector` 向量检索与全文匹配，通过 SSE 流式输出回答，并在每条结论旁展示可点击核验的原文引用卡片。
- **飞书云文档连接器**：支持标准 OAuth 2.0 PKCE 授权，映射飞书知识空间与文件夹，自动同步文档并在撤权时安全隔离。
- **对象存储连接器**：支持接入 S3 / MinIO 存储桶，按需增量扫描导入项目文档资产。

### 3. 🧠 两阶段 AI 任务规划
- **骨架先行，细节下钻**：先结合项目目标与知识库资料生成里程碑骨架，再逐级细化任务说明、优先级、工期估算与前置依赖。
- **交互式审校与局部重生成**：支持在草稿态自由增删改、采纳负责人建议，或对单个里程碑单独发起细化展开。
- **结构化校验与一键落库**：强 Schema 校验降低幻觉风险，人工确认后以事务方式幂等写入项目任务体系。

### 4. 🤖 受控协作 Agent
- **按需调用的研发技能**：在统一对话工作台中直接发起需求，Agent 自动按需调用内置研发工作流——覆盖项目健康诊断、技术与背景调研、周报起草、发布就绪核验、迭代排期与会议纪要转任务。
- **人工审批与 Semantic Diff（Human-in-the-Loop）**：所有会产生数据变更的写操作（新建/更新任务、调整里程碑、写入项目记忆等）都会被服务端拦截，以字段级变更对比卡片呈现给用户，**经用户批准后才真正落库**。
- **演进式项目长期记忆**：自动沉淀并跨会话召回团队约定、架构决策与项目约束，文档删除或更新时同步触发记忆失效保鲜。
- **流式追踪与只读 MCP 扩展**：实时展示思考过程、工具调用轨迹与断线续传；支持按项目接入外部 MCP（Model Context Protocol）只读工具白名单。

### 5. 📊 项目多维智能洞察
- **AI 智能周报**：自动汇总周期内已完成、进行中与受阻任务，一键生成结构化阶段汇报。
- **风险多维预警**：结合任务依赖拓扑与截止时间识别关键路径阻塞和延期风险。
- **团队负载分析**：按成员维度直观查看任务分布与工作负荷，辅助合理排期。

---

## 🏗️ 系统架构

AI Collab 采用 **控制面（Java）与推理面（Python）分离** 的双平面架构：

```mermaid
flowchart TB
  UI["Vue 3 + TypeScript<br/>工作台 · 看板 · 知识库 · 规划 · Agent"]

  subgraph Control["控制面 · Java 21 + Spring Boot"]
    API["REST API · SSE 流式出口"]
    Guard["身份认证 · RBAC 权限 · 状态机"]
    Approval["写操作审批守卫 · Semantic Diff"]
    Vault["模型凭据加密保管 · 短期令牌签发"]
  end

  subgraph Inference["推理面 · Python 3.13 + FastAPI + LangGraph"]
    Worker["RAG 检索问答 · Agent 推理循环 · AI 规划引擎"]
    Context["上下文分层治理 · 按需 Skill · 动态压缩"]
  end

  subgraph Infra["数据与中间件"]
    PG[("PostgreSQL 17 + pgvector<br/>业务数据 · 向量索引 · 运行态")]
    Redis[("Redis 7<br/>缓存 · 分布式锁 · 任务流")]
    MQ{{"RocketMQ<br/>事务消息与异步事件"}}
    MinIO[("MinIO<br/>原始文档与附件")]
  end

  Model["大模型服务<br/>OpenAI 兼容 · Anthropic · Gemini · ModelScope · Ollama"]

  UI -->|"REST / SSE"| API
  API --> Guard
  Guard --> PG
  Guard -->|"任务派发"| Redis
  Redis --> Worker
  Worker --> Context
  Worker -->|"短期令牌租借凭据"| Vault
  Worker -->|"模型推理"| Model
  Worker -->|"向量与全文检索"| PG
  Worker -->|"工具调用与事件回调"| API
  API --> Approval
  API --> MinIO
  Guard -->|"事件驱动"| MQ
```

- **Java 控制面**：负责用户认证、项目级 RBAC、业务数据事务、人工审批拦截、SSE 实时推送以及 API Key 的加密保管，保证所有业务状态变更都可审计、可回溯。
- **Python 推理面**：专注文档索引、混合检索、LangGraph Agent 推理编排、长上下文压缩与两阶段任务规划；推理服务不持有持久密钥，也不直接修改业务表。

### Agent 人工审批执行流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Control as 控制面 (Java)
    participant Worker as 推理引擎 (Python / LangGraph)
    participant Model as 大模型服务
    participant DB as 数据库 (PostgreSQL)

    User->>Control: 发送协作指令（如“把未完成任务顺延到下一里程碑”）
    Control->>Worker: 派发运行任务并签发短期凭据
    Worker->>Model: 结合项目上下文与工具定义进行推理
    Model-->>Worker: 发起写操作工具调用
    Worker->>Control: 回调工具请求
    Control->>Control: 审批守卫拦截并生成 Semantic Diff 提案
    Control-->>User: SSE 推送待审批卡片（挂起等待确认）
    alt 用户同意
        User->>Control: 确认批准
        Control->>DB: 校验权限并在事务内落库变更
        Control->>Worker: 回传执行结果并恢复推理
        Worker->>Model: 汇总结果并生成最终回复
        Control-->>User: SSE 流式输出完成答复
    else 用户拒绝
        User->>Control: 拒绝该提案
        Control->>Worker: 回传拒绝结果
        Worker->>Model: 调整方案或说明已取消
        Control-->>User: SSE 输出取消说明
    end
```

> 更多架构细节、数据模型与模块设计请参阅 [系统架构总览](docs/architecture.md) 与 [功能能力矩阵](docs/capability-matrix.md)。

---

## 🛠️ 技术栈

| 层次 | 技术选型 | 说明 |
| --- | --- | --- |
| **前端** | Vue 3.5 · TypeScript 5.8 · Vite 7 · Pinia 3 · Element Plus | 组合式 API、严格类型检查、暖纸风格一体化工作台 |
| **后端控制面** | Java 21 · Spring Boot 4.1 · Spring Security · MyBatis-Plus · Flyway · Apache Tika | 核心业务、RBAC 权限、人工审批、文档解析与 SSE 网关 |
| **AI 推理面** | Python 3.13 · FastAPI · LangGraph · Pydantic v2 · uv | RAG 索引与问答、Agent 推理循环、两阶段任务规划 |
| **数据与向量** | PostgreSQL 17 · pgvector · pg_trgm | 业务数据持久化、向量相似度与关键词混合检索 |
| **缓存与消息** | Redis 7 · Redisson · RocketMQ 5 | 缓存、分布式锁、实时动态流、异步索引与记忆更新 |
| **对象存储** | MinIO | 原始文档、附件与资产对象存储 |
| **工程质量** | JUnit 5 · Testcontainers · Vitest · pytest | 三端自动化单元、契约与集成测试 |

---

## 🚀 快速开始

### 方式一：Docker 一键部署（推荐快速体验）

如果只需要直接部署使用（无需安装 JDK / Node / Python），安装 **Docker Desktop**（或 Linux Docker Engine）后执行：

```powershell
# Windows (PowerShell)
.\ai-collab-deploy\install.ps1 install
.\ai-collab-deploy\install.ps1 bootstrap-admin
```

```bash
# Linux / macOS
./ai-collab-deploy/install.sh install
./ai-collab-deploy/install.sh bootstrap-admin
```

> 详细部署步骤、服务器 HTTPS 安装与备份恢复请参阅 [本地一键安装指南](docs/deployment/local-install.md) 与 [服务器部署指南](docs/deployment/server-install.md)。

---

### 方式二：本地源码开发

#### 环境要求

- **JDK** 21+
- **Node.js** 22+ & **pnpm** 11+
- **Python** 3.13+ & **uv**
- **Docker Desktop**（提供 PostgreSQL、Redis、MinIO、RocketMQ 基础设施）

#### 1. 克隆仓库并初始化配置

```bash
git clone https://github.com/BangShou1st/ai-collab.git
cd ai-collab

# Linux / macOS
cp .env.example .env

# Windows (PowerShell)
Copy-Item .env.example .env
```

打开根目录 `.env`，按注释替换其中的占位密码与密钥（数据库密码、JWT 密钥、`MODEL_CONFIG_MASTER_KEY` 等）。

#### 2. 启动本地服务

**Windows 一键启动脚本：**

```powershell
# 首次安装前端依赖
cd ai-collab-frontend && pnpm install --frozen-lockfile && cd ..

# 启动基础设施 + Java 后端 + Vue 前端
.\dev.ps1 start

# 另开终端启动 Python AI Worker（环境变量注入方式见 docs/local-development.md）
cd ai-collab-ai-worker && uv sync --frozen && uv run --locked python run_worker_selector.py
```

**跨平台手动启动：**

```bash
# 1. 启动基础设施容器
docker compose --env-file .env -f ai-collab-deploy/docker-compose.yml up -d --no-deps --no-recreate postgres redis minio

# 2. 启动后端服务
cd ai-collab-backend && ./mvnw spring-boot:run -Dspring-boot.run.profiles=local

# 3. 启动前端开发服务器
cd ai-collab-frontend && pnpm install --frozen-lockfile && pnpm dev --port 5173 --strictPort
```

#### 3. 默认访问地址

| 服务 | 默认地址 | 说明 |
| --- | --- | --- |
| **Web 应用** | `http://localhost:5173` | 前端工作台（默认开放注册，或使用管理员账号 `owner` 登录） |
| **后端 API** | `http://localhost:8080` | 端口可在 `.env` 中通过 `SERVER_PORT` 调整 |
| **Python Worker** | `http://localhost:9100/healthz` | AI 推理服务健康探针 |
| **MinIO 控制台** | `http://localhost:9001` | 凭据见 `.env` 中的 `MINIO_ROOT_USER` / `MINIO_ROOT_PASSWORD` |

> 关于 Windows 下 Worker 环境变量组装、端口自定义、系统网络代理配置与常见问题排查，请参阅 [本地开发与维护指南](docs/local-development.md)。

---

## 🤖 AI 模型接入

AI Collab 不绑定单一模型厂商，支持在 Web 界面中灵活接入个人或团队共享模型：

- **服务商连接 × 多模型管理**：支持 **OpenAI 兼容接口**（DeepSeek、ModelScope、Ollama 等）、**Anthropic Claude** 与 **Google Gemini**。同一服务商连接下可维护多个模型并独立配置上下文窗口、输出上限与能力标签；系统管理员可将模型发布至全站共享池。
- **业务页按次选模**：知识库问答、协作 Agent 与 AI 任务规划均支持在各自页面直接选择本次使用的模型；Embedding 向量模型由管理员在系统设置中统一配置。
- **密钥安全与只读扩展**：所有 API Key 均通过 `MODEL_CONFIG_MASTER_KEY` 以 AES-GCM 加密入库，界面不回显明文、日志不打印凭据；外部 MCP 服务仅开放项目级只读工具白名单。

> 如需配置本机网络代理或厂商扩展思考参数（如 `enable_thinking` / Gemini `thinkingConfig`），请参阅 [模型网络代理指南](docs/development/model-network-proxy.md) 与 [模型请求参数调优](docs/development/model-request-tuning.md)。

---

## 📂 项目结构与文档

```text
ai-collab/
├── ai-collab-backend/     # Spring Boot 后端控制面（业务、权限、审批、Flyway 迁移）
├── ai-collab-frontend/    # Vue 3 + TypeScript 前端应用
├── ai-collab-ai-worker/   # Python FastAPI + LangGraph AI 推理服务
├── ai-collab-deploy/      # Docker Compose、一键安装与生产部署脚本
├── docs/                  # 架构设计、部署运维、开发规范与验收文档
├── dev.ps1                # Windows 本地开发启停脚本
└── .env.example           # 环境变量配置模板
```

| 文档 | 内容 |
| --- | --- |
| [系统架构总览](docs/architecture.md) | 控制面 / 推理面分层、核心模块与数据流设计 |
| [功能能力矩阵](docs/capability-matrix.md) | 四大业务域能力清单与现状说明 |
| [本地开发与维护](docs/local-development.md) | 本地启动、Worker 配置、代理诊断与故障排查 |
| [生产部署与恢复](docs/deployment/production-foundation.md) | 生产拓扑、环境变量、备份与灾备恢复 |
| [分支与提交规范](docs/development/branch-policy.md) | 分支管理、Conventional Commits 与协作流程 |
| [完整文档导航](docs/README.md) | 全部模块设计、接口契约与技术资料索引 |

---

## 📄 开源许可证

本项目采用 [MIT 许可证](LICENSE)，欢迎交流、反馈与二次开发。
