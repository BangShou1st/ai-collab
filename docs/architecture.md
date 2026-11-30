# AI Collab 系统架构

## 1. 架构概览

AI Collab 采用模块化单体架构，后端为 Spring Boot 模块化单体，前端为 Vue 3 SPA，通过 REST API 和 SSE 通信。

```
┌─────────────────────────────────────────────────────────────┐
│                      Vue 3 Frontend                         │
└─────────────────────────┬───────────────────────────────────┘
                          │
                          ▼
┌─────────────────────────────────────────────────────────────┐
│                    Spring Boot Backend                       │
│  ┌──────────────────────────────────────────────────────┐   │
│  │                     API Layer                        │   │
│  │   Controller → DTO → Validation → Response           │   │
│  └──────────────────────────────────────────────────────┘   │
│  ┌──────────────────────────────────────────────────────┐   │
│  │                 Application Layer                    │   │
│  │   Application Service → View / Command               │   │
│  └──────────────────────────────────────────────────────┘   │
│  ┌──────────────────────────────────────────────────────┐   │
│  │                   Domain Layer                       │   │
│  │   Domain Model → Policy → Repository Interface       │   │
│  └──────────────────────────────────────────────────────┘   │
│  ┌──────────────────────────────────────────────────────┐   │
│  │                Infrastructure Layer                  │   │
│  │   Mapper → Entity → External Service Adapter         │   │
│  └──────────────────────────────────────────────────────┘   │
└─────────────────────────┬───────────────────────────────────┘
                           │  ① 长任务派发（Redis Stream）
                           │  ② 同步流式 HTTP（问答中继）
                           ▼
 ┌─────────────────────────────────────────────────────────────┐
 │                Python AI Worker (FastAPI + LangGraph)       │
 │   模型调用 · 切块向量化 · 检索重排 · Agent 图 · 规划生成      │
 │   凭据按次向 Java 租借（Ed25519 短令牌，仅存内存）           │
 └─────────────────────────┬───────────────────────────────────┘
                           │  ③ 回调 Java 控制面（工具 / 事件 / 结果）
                           │
           ┌───────────────┼───────────────┐
           ▼               ▼               ▼
    ┌─────────────┐ ┌─────────────┐ ┌─────────────┐
    │ PostgreSQL  │ │    Redis    │ │    MinIO    │
    │ 业务 schema  │ │ Stream/缓存 │ │  文档原件   │
    │ ai_index    │ │ Pub/Sub/ZSET│ │             │
    │ ai_runtime  │ └─────────────┘ └─────────────┘
    └─────────────┘
```

**职责边界（2026-11-25 设计 §0 / P0–P7 落地）**：Python 决定「怎么想」，Java 决定
「能不能做、做了算不算数」。RAG 检索与向量化、问答生成、Agent 推理图、规划生成全部在
Python；权限、状态机、租约与 epoch、工具执行、写操作审批、事件落库与 SSE 对外出口全部
在 Java。Java 侧不再保留任何业务推理实现（见 §10 与「P7 做减法」）。

## 2. 后端模块

| 模块 | 职责 | 主要 Controller |
|---|---|---|
| `auth` | 认证、JWT、Refresh Token | `AuthController` |
| `user` | 用户管理、系统管理员 | `UserController`, `AdminController` |
| `project` | 项目、成员、邀请、审计 | `ProjectController`, `InvitationController`, `AuditLogController` |
| `work` | 任务、里程碑、依赖、可视化 | `TaskController`, `MilestoneController`, `WorkVisualizationController` |
| `document` | 文档上传、正文解析、派发索引任务 | `DocumentController` |
| `knowledge` | RAG 问答（Java 中继 + SSE 输出）、会话与反馈 | `KnowledgeController`、`KnowledgeQaRelayService` |
| `planning` | AI 任务规划生成、确认 | `TaskPlanController` |
| `agent` | 协作 Agent、Tool Calling、审批与记忆、MCP | `AgentSessionController`, `AgentApprovalController`, `AgentMemoryController`, `ProjectMcpController` |
| `notification` | 站内通知 | `NotificationController` |
| `common` | 公共组件、异常处理、持久化转换 | `GlobalExceptionHandler` |
| `infrastructure` | AI 网关 (OpenAI/Claude/Gemini/Zen)、存储与配置 | `UserAiProviderController`, `UserAiProviderPresetController`, `SystemEmbeddingAdminController` |

### 调用链路

```
Controller (HTTP)
    ↓
Application Service (业务逻辑、权限、事务)
    ↓
Domain Policy (纯业务规则)
    ↓
Repository Interface
    ↓
Mapper / Gateway (数据访问、外部服务)
    ↓
PostgreSQL / Redis / MinIO / AI Model
```

Controller 不直接访问 Mapper。Application Service 是事务和权限边界。

### 知识索引与检索

Java 在同一事务中保存正文快照并创建索引任务，提交后通过 Redis Stream 派发。Python AI worker
用自己的数据库角色写入 `ai_index`。检索时，Java 计算当前项目可见文档，Python 在该集合内排序，
Java 再以当前正文快照、块序号及内容哈希复核命中。

全站重建任务把候选 Embedding 配置绑定到新代际。旧代际继续使用自己的模型提供查询，常规上传分别向
ACTIVE 和 BUILDING 代际写入对应模型的向量。代际完成对账后由补偿任务激活。

## 3. 认证与授权

### JWT 认证

- Access Token：JWT 格式，默认 15 分钟；`tv` claim 与 `app_user.token_version` 逐请求校验
- Refresh Token：HttpOnly Cookie，轮换式；换发时校验用户状态与内嵌会话版本
- 停用、改密、重置密码、`logoutAll` 统一递增 `token_version`、撤销全部 Refresh Token 并清理状态缓存
- 登录/注册强制校验 Origin/Referer

### 项目角色

| 角色 | 权限 |
|---|---|
| OWNER | 完全控制：修改、删除项目，管理成员，管理 AI |
| ADMIN | 管理成员、任务、文档、AI 规划 |
| MEMBER | 查看、使用知识问答、管理自己任务 |

所有项目资源后端校验 `projectId + userId`。

## 4. 任务与依赖

### 任务状态

```
TODO → IN_PROGRESS → DONE
        ↓
      BLOCKED
        ↓
      CANCELED
```

### 依赖管理

- 支持任务间依赖关系
- Kahn 拓扑排序环检测
- 跨项目依赖校验
- 依赖替换原子操作

## 5. 文档处理流水线

```
Upload (校验类型、大小)
    ↓
MinIO 存储原文件
    ↓
Tika 提取文本
    ↓
清洗、分块 (按标题、段落)
    ↓
Embedding (向量化)
    ↓
pgvector 存储
    ↓
状态: READY
```

状态流转：`UPLOADED → PARSING → INDEXING → READY / FAILED`

RocketMQ 消费和进程内派发共享数据库认领。只有成功将 `UPLOADED` 条件更新为 `PARSING` 的执行者进入解析。处理心跳供恢复任务判断是否重新派发，处理令牌限制旧执行者写入新代次的结果。认领前发生系统异常时，MQ 可重投，仍待认领或心跳超时的文档也可由恢复任务接手。

## 6. RAG 问答流程（P3 起：Java 中继 + Python 生成）

```
用户问题
    ↓
Java 入站门：成员校验 → 会话属主 → 系统开关 → 限流（拒绝发生在分配资源前）
    ↓
Java 计算 visible 文档集合 + history 快照，签发 knowledge:qa 令牌
    ↓
POST /v1/knowledge/qa:stream（worker）：
    多轮消歧 → 规则路由（COMPLEX 可选进程内 query plan）
    → 进程内检索（ai_index）→ 证据装配 → 提示词装配 → 流式生成
    → k-gram 泄漏预检（发送侧，留 K_GRAM-1 尾码点缓冲）
    ↓
SSE token* 中继（不缓冲）
    ↓
finalize：全文一致性校验（token 拼接逐字节相等，不等即 error 不落库）
    ↓
引用复核（visible + P2 §6 六条，KnowledgeHitVerifier）
    ↓
保存消息和引用（whileVisible 短锁 + insertScoped 写时复核）
    ↓
SSE 推送 citations/done（done 前必落库）
```

- 事件序固定 `token* → citations → done`；`error` 终止且不落库。
- 断线/取消即本轮作废，不持久化未完成的交换（已知限制，续传待 P4 再议）。
- 会话 CRUD / 反馈 / 限流 / 系统开关永久留在 Java；worker 不读写业务 schema。
- 问答链路的模型调用日志由 worker 用量上报（`caller_type=PYTHON`）。

### 检索配置

- 仅检索当前项目 READY 文档（visible 集合由 Java 下发，空集合即证据不足）
- 默认 Top K=8；证据装配 5 源 / 2500 token / 单文档 2 名额（冻结常量见
  `GET /v1/knowledge/qa/capabilities`）

## 7. AI 任务规划

### 两阶段生成

1. **骨架生成**：基于需求生成任务列表结构
2. **细节填充**：为每个任务补充描述、依赖、工时

### 流程

```
用户需求 + 参考文档
    ↓
Redis Stream 派发 PLAN_GENERATE → Python worker 生成结构化输出 (JSON)
    ↓
Java 终检：Schema 校验
    ↓
业务校验 (日期、依赖、工时)
    ↓
保存不可变版本
    ↓
前端预览、人工编辑
    ↓
用户确认 (幂等键)
    ↓
事务创建里程碑、任务、依赖
```
 
P5 起骨架 / 分批细节 / 修复 / 反思与提示词全部由 Python worker 生成，Java 只保留
attempt、租约与 epoch、权限、Schema 与业务规则终检、人工编辑与幂等确认落库；
P7 已删除 Java 侧的规划生成 / 修复 / 反思实现（`TaskPlanGenerationOrchestrator` 等）。

## 8. Agent 系统

### 架构

```
AgentSessionController
    ↓
AgentRuntimeCoordinator
    ↓
AgentPromptFactory (系统提示、Scenario 选择)
    ↓
Model Turn Gateway (原生 Tool Calling)
    ↓
Tool Registry / Approval Service
    ↓
AgentRepository (持久化步骤、事件)
    ↓
AgentEventStreamService (SSE 推送)
```

### 核心组件

| 组件 | 职责 |
|---|---|
| AgentRuntimeCoordinator | 运行时协调、循环控制 |
| NativeToolCallingExecutor | 原生 Tool Calling 执行 |
| AgentApprovalService | 写操作审批 |
| AgentMemoryService | 项目记忆管理 |
| McpAgentToolProvider | MCP 工具提供 |

### 6 个固定 Scenario

| Scenario | 功能 |
|---|---|
| ProjectHealth | 项目健康分析 |
| ProjectResearch | 项目研究 |
| WeeklyReport | 周报生成 |
| DeliveryReadiness | 交付就绪检查 |
| IterationPlanning | 迭代规划 |
| MeetingToTasks | 会议转任务 |

### MCP 集成

- 仅支持只读工具
- 双层白名单：连接级 + 项目级
- HTTPS + DNS 私网阻断
- Schema Hash 校验
- 不可信结果清洗

## 9. 存储设计

### PostgreSQL

- 主业务数据库
- pgvector 扩展用于向量存储
- Flyway 管理迁移，文件位于 `ai-collab-backend/src/main/resources/db/migration/`；截至 2026-11-30（P7），仓库包含连续的 V1–V111，共 111 个版本迁移文件，最高版本为 V111（`V111__p7_drop_deprecated_tables.sql` 删除 19 张废弃表）
- 仓库文件版本不代表各环境实际已执行版本；须分别核对各环境的 `flyway_schema_history`，不能认定所有环境均已迁移到最高版本
- `ai_index` / `ai_runtime` 两个 schema 由 Python worker 自行迁移（`ai-collab-ai-worker/src/ai_collab_worker/index/migrations.py`），**不走 Flyway**；业务 schema 与 Java 同库不同属主，Python 以非超级角色 `ai_worker` 访问

### Redis

- 限流计数器
- 辅助状态缓存
- 可降级为进程内实现

### MinIO

- 文档原文件存储
- 预签名下载
- 兼容 S3 API

## 10. AI 模型网关（收窄：仅管理面能力探针）

### 统一抽象

```
RoutingChatModelGateway
    ↓
ModelBridgeProviderAdapter
    ↓
AI Model Bridge core (v0.2.0)
    ├── OpenAI-compatible
    ├── Anthropic Messages
    └── Gemini generateContent / streamGenerateContent
```

`RoutingChatModelGateway` / `RoutingModelTurnGateway` 按数据库中的用户或共享 Provider
选择模型；`ModelBridgeProviderAdapter` 只负责把本项目的 `ChatCompletionCommand` /
`ModelTurnCommand` 映射为桥接库合同，并把结果、usage、finish reason 与错误码映射回来。
桥接库只以 core 依赖引入，其 YAML starter 与独立 OpenAI 兼容网关均不参与本系统运行。

> **P7 后的边界**：Java 侧模型网关**不再承担任何业务推理**。P1–P6 已把 RAG 检索与向量化、
> 问答生成、Agent 推理图、规划生成整体迁到 Python worker（P5 起规划生成与工具循环也在
> Python），Java 只保留 Provider 配置管理、凭据加密保管与按次租借、以及管理面
> **「AI 供应商能力探针」**（`AiCapabilityProbeService`）这唯一一个直接出站调用模型的
> 消费者——探针属于控制面治理而非业务推理。P7 已删除 Java 侧规划模型客户端
> （`TaskPlanModelClient`）、进程内检索与规划编排、以及 `OpenAiCompatibleChatModelGateway`
> 这类无消费者的实现。

### 凭据租借（Java → Python）

Python 不持有主密钥，也不持有任何长期 API Key：每次调用模型前通过内部网关
`POST /internal/ai/credentials/lease` 按 run / plan / index 用途向 Java 租借短期凭据
（Ed25519 短令牌鉴权，TTL ≤ 5 分钟），凭据只存在进程内存、不落盘、不进 checkpoint、
不进日志。用量由 Python 批量回报，Java 幂等写入 `ai_call_log`。

### 用户级路由（V2）

```
AiInvocationContext(userId, projectId, purpose)
  → UserAiProviderService.resolve(userId, purpose)
    → purpose assignment 优先，否则 is_default，否则未配置
```

| 调用方 | Credential 归属 |
|---|---|
| 知识问答 | 提问用户 |
| AI 规划 | actor |
| Agent | run.requesterId（重试/继续/审批后不变） |

projectId 仅为业务上下文，不决定 Credential 归属。

### 配置归属

| 域 | 管理者 |
|---|---|
| 个人 LLM（问答/规划/Agent） | 用户本人（`/settings/ai`） |
| Embedding 基础设施 | 系统管理员（管理中心 AI Infrastructure） |
| MCP / 集成 | 项目管理员（项目设置 → 集成与 MCP） |

向量语义指纹 `sha256(provider|model|dimensions)`；不同空间绝不混合检索；
语义变更且存在旧索引时拒绝静默修改，须经重建通道。旧项目级模型配置表（`project_embedding_config`）
与旧项目模型表（`model_configuration` / `model_purpose_assignment`）已在 P7 由 V111 删除，
配置统一收敛到系统级 `system_embedding_config` 与用户级 `user_ai_provider`。

### P7 做减法清单（2026-11-30）

上位设计 `docs/design/ai-service-split-and-redis-2026-11-25.md` §11 要求「每个能力只有一个
负责方、一条主路径，不再保留 java/python 二选一开关和 shadow 对比」。P0–P6 已完成主链路
切换，P7 负责删除随之失效的旧实现：

| 类别 | P7 删除内容 |
|---|---|
| 规划侧 Java 推理 | `TaskPlanGenerationOrchestrator`（1704 行：骨架 / 分批细节 / 修复 / 反思）、`TaskPlanModelClient`、`PlanningToolLoop`、`PlanningFallbackConfiguration`、`PlanningModelConfigurationStore`、`PlanningPromptPolicy`、`DetailBatchPlanner` |
| Java 侧检索 / 索引代次 | `retrieval/pipeline/**`（Java 检索管线）、Java 侧 `embedding_index_generation` / `embedding_index_document` 对应实现与测试脚手架 |
| 进程内模型调用 | `OpenAiCompatibleChatModelGateway`（无消费者）、`AgentTracing` 等零引用类 |
| 模式开关 | `RERANK_MODE` / `DECIDE_MODE` / `PLANNING_DRAFT_MODE` / `INTERNAL_AI_TOKEN_MODE=static` / 进程内 MQ 回落（P0 已下线，P7 确认只剩黑名单守卫与反向断言） |
| 废弃表（V111） | `document_chunk`、`embedding_index_document`、`embedding_index_generation`、`project_embedding_config`、`knowledge_eval_run` / `knowledge_eval_result`、`agent_evaluation_*`、`agent_schedule` / `agent_schedule_fire`、`model_configuration` / `model_purpose_assignment`、`agent_project_mcp_binding`、`ai_task_plan_task` / `_milestone` / `_dependency`、`idempotency_record`（共 19 张） |

删除前后的不变式：

- 规划结构化 schema 契约不在被删代码里——已迁到 `planning/domain/PlanningSchemaTemplates.java`，
  作为 Python 生成与能力探针的**单一来源**，探针通过仍等价于「真实规划该模型可用」；
- 引用身份不依赖 `document_chunk`——V106 已把 `knowledge_citation` 的历史引用回填为
  `document_id` / `chunk_no` / `content_hash` 并删除外键，删表不会级联删除引用；
- 正文真值不依赖 `document_chunk`——Java 侧正文块写在 `document_body_chunk`，向量索引在
  Python 侧的 `ai_index.chunk`；
- 回滚方式：废弃表删除不可逆，回滚 = 回滚代码 + 整库恢复（迁移前必须 `pg_dump` 留档，
  历史 `document_chunk` 正文是唯一副本）。

## 11. 前端架构

### 路由

| 路径 | 页面 |
|---|---|
| `/login` | 登录 |
| `/home` | 个人工作台 |
| `/projects` | 项目列表 |
| `/projects/:id/dashboard` | 项目概览 |
| `/projects/:id/board` | 任务看板 |
| `/projects/:id/gantt` | 甘特图 |
| `/projects/:id/documents` | 文档管理 |
| `/projects/:id/knowledge` | 知识问答 |
| `/projects/:id/ai-planning` | AI 规划 |
| `/projects/:id/agent` | 协作 Agent |
| `/projects/:id/model-settings` | 旧项目模型配置（已废弃，只读兼容） |
| `/projects/:id/integrations` | 项目集成与 MCP |
| `/settings/ai` | 个人 AI 设置 |
| `/admin` | 系统管理 |
| `/admin/embedding` | AI Infrastructure（系统 Embedding） |

### 状态管理

- `auth-store`：认证状态
- `project-context-store`：当前项目和角色

### API 客户端

- Axios 封装
- 统一 `ApiResult<T>` 响应
- 错误映射

## 12. API 设计

### 统一响应

```json
{
  "code": "SUCCESS",
  "message": "操作成功",
  "data": {}
}
```

### 错误响应

```json
{
  "code": "ERROR_CODE",
  "message": "中文错误描述"
}
```

### 路径规范

- 项目资源：`/api/v1/projects/{projectId}/...`
- 全局资源：`/api/v1/...`

详细 API 契约见 [api/openapi.yaml](api/openapi.yaml)。

## 13. 安全设计

- 密码、Token、API Key 不进入日志
- MCP 凭据加密存储
- 文档内容不注入系统权限
- 项目资源强制隔离
- SQL 参数化查询
