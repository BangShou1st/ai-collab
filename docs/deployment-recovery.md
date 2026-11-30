# 部署与恢复说明

2026-10-05：本轮授权仅开发分支备份推送，验收写入仅隔离副本；不包含部署或正式迁移。最新稳定性剩余缺陷修复复验见 [agent-stability-remainder 报告](acceptance-evidence/2026-10-04/agent-stability-remainder/report.md)，隔离验收入口与停止/恢复约定不变。新增说明：本轮沿用独立容器 `ai-collab-rootfix-pg/redis/minio`（端口 55432/16379/18090，复用隔离卷 `ai-collab-acceptance-20261003`），Flyway 已在隔离副本应用至 V57（`agent_usage_settlement` 孤儿用量结算账本，run_id+call_id 唯一幂等）；复验脚本为 `run-agent-stability-remainder.ps1`（批次 `stability-minimal/fixed24/correction`，证据在 `2026-10-04/agent-stability-remainder/<batch>`），旧 `run-root-cause-repair.ps1`、`run-long-quality.ps1` 与旧证据未改动。宿主分离启动脚本 `start-real-acceptance-host.ps1`（先拉起异常退出的隔离容器再启动宿主）。V57 仅应用隔离副本，正式库迁移另行授权；V56 将历史 actual 用 used 回填属历史下界，与 V57 新增结算行分开解读。

## 隔离验收入口

`AcceptanceDatabaseSupport` 必须显式设置 AI_UPGRADE_REHEARSAL=true，只允许 localhost:55432 的 .env 所指数据库；原业务容器保持停止。真实模型宿主另需 AI_REAL_ACCEPTANCE=true，执行 RealAcceptanceHostTest，使用现有合法配置的 space-bunny-free；停止标记为 ai-collab-backend/target/real-acceptance.stop。每次启动将修改隔离副本模型选择，正常停止 finally 恢复；进程硬杀不能依赖 finally，必须事先保存私有配置快照。

四类质量复验使用 `run-long-quality.ps1`，新批次记录在 `2026-10-04/long-quality-fix`，不覆盖旧 reliability。`fixed24-final` 重建原空项目和同字节蓝图，同一新会话顺序执行原措辞。FAILED_RETRYABLE 仍是后台待恢复状态，必须等待原 run 终态后再提交下一轮；Recover 只重读，不重复发送。宿主专用登录阈值 200 不改变生产限流。额外 `AI_LONG_QUALITY_CAPTURE=true` 才记录实际模型输入/输出（含摘要）到私有 target JSONL，不得提交或直接复制为公开证据；公开证据只保存脱敏范围、usage、判断依据与必要测试业务内容。

故障宿主另需 AI_RELIABILITY_ACCEPTANCE=true，执行 ReliabilityAcceptanceHostTest。它仅允许 127.0.0.1:18082 的测试模型 HTTP 端点，模型输出是受控脚本，不是提供商质量验收。控制文件 ai-collab-backend/target/reliability-fault-control.json 的 queueHold/mode 控制排队与详情响应；停止标记 ai-collab-backend/target/reliability-fault.stop。凭据、配置备份与原始日志仅放 target，不进 Git。

受控端点启动命令为 `node docs/acceptance-evidence/reliability-model-peer.mjs ai-collab-backend/target/reliability-fault-control.json docs/acceptance-evidence/2026-10-04/reliability/fault-peer.jsonl`。NORMAL 返回固定合法骨架/详情；HOLD_DETAIL 在控制文件改为 NORMAL 后释放；TIMEOUT_DETAIL 始终不响应，直到真实网关 3 分钟超时断开。初始 queueHold=true 时执行器真正排队，重启改 false 恢复。不能回写数据库时间冒充重启恢复；运行中断按真实 10 分钟 stale 边界结束。登录 token 由 get-acceptance-auth.ps1 缓存在私有 target；仅故障宿主登录阈值 200，生产限流不变。新宿主首次演练前必须存在可靠的私有 provider 备份文件，且不能和真实模型宿主同时运行。

## 功能关闭与兼容

agent.enabled=false 关闭 Agent；agent.capabilities.planning=false 关闭规划工具；agent.capabilities.document-reading=false 关闭正文工具。上下文组装固定走 v2，`agent.context.composer-v2` 已移除（见下文"上下文组装回退开关移除"）；已有 working_state 可兼容读取（v2 渲染兼容历史旧格式；约束 detail.object 为新增字段，旧条目从 value 前缀渐进解析，无需迁移）。预算收尾语义（2026-10-05 起）：收尾由收敛策略触发时，若当前目标确定性要求核心动作（如规划生成的 start_task_plan）且持久工具结果显示未发生，运行以 BUDGET_EXCEEDED（事件 scope=CORE_ACTION_NOT_PERFORMED）部分完成收场，不以模型文字记成功；事件 MODEL_STARTED 携带 inputBreakdown 供体积审计。此次可靠性修复没有新增迁移，不回退 V54/V55。规划的排队操作保留同一 operation/attempt；运行中进程丢失允许明确失败后由用户对原规划重试，不恢复半截模型输出。正式确认仍只通过原规划服务对指定版本人工执行。

纯文本规划与原生收尾请求不允许模型调用工具；Zen 兼容传输保留保留工具声明，但明确 `tool_choice=none`。解析和业务校验保持严格，失败 attempt 保存阶段/原因，不保存完整提供商正文。零版本骨架失败可在原规划页重新生成；原操作没有结果版本时显示尚未生成，不能借用后来重试的版本。预算预留同时覆盖主请求、摘要和最终回答；保底片段保留已取得信息，但不记为成功。

### 上下文组装回退开关移除（J1-3，2026-11-11）

- `agent.context.composer-v2` / `AGENT_CONTEXT_COMPOSER_V2` **已移除**，设置不再生效：所有 Run 固定走 v2 分层组装。Spring `@ConfigurationProperties` 默认忽略未知字段，旧部署环境里残留该环境变量**不会导致启动失败**。
- 该开关**从未持久化到 `agent_run`**（`AgentRunView`、`AgentRunMappers` 与全部迁移脚本都没有这个字段）：历史 Run 的恢复/续跑按当前代码用 v2 组装，**不需要该开关**。
- 已落库的 v2 working state 与摘要可被 v2 正常读取，**无需数据迁移**；当前请求无法完整放入预算时仍以 `CURRENT_REQUEST_OVER_BUDGET` 明确停止，不静默截断。

## 隔离副本停止与恢复

停止前保存运行/操作/版本与数据库不变量证据。正常停止宿主后核对监听消失，硬杀实验只终止已经核对为验收 JVM 的 18080 监听进程。恢复模型配置时使用验收前私有快照，恢复目的配置、默认标记和配置修改时间；测试提供商须禁用，历史引用保留。停止本轮转发器、模型端点、Ollama 及隔离容器，保留卷。不得启动原业务容器，也不得用隔离副本覆盖原库。

本次停止后执行 `docs/acceptance-evidence/restore-reliability-config.ps1`，它拒绝在 18080 仍监听时恢复，使用事务恢复固定副本并逐行断言配置/用途/修改时间。assert-reliability-database.ps1 读取固定隔离容器，核对原操作唯一、版本数量、历史草稿 hash、终态无 active attempt、零正式任务及确认；相关 API 重读用 run-reliability-fault-api.ps1。专项回归设置 AI_RELIABILITY_ASSERTIONS=true 与 AI_UPGRADE_REHEARSAL=true，执行 ReliabilityOperationDatabaseTest，复用本次私有 fault-state 文件。重跑新的实验应保留旧状态与证据，再创建新会话；脚本拒绝重发已经提交的轮次/案例，Recover 只读取原 run。此次没有新增迁移，操作错误从不可变 attempt 读取，旧误分类取消可兼容纠正。详情重试保留 generation_seq，原卡片固定原详情的状态与失败原因，最新规划状态在规划页查看。

正式部署另行决定：先核对正式 Flyway 版本和未执行编号，备份数据库与对象存储，在另一副本实际恢复并断言，再形成确定启动配置和迁移步骤。本轮隔离库 V55 不代表正式库版本。


### 2026-10-04 四类长对话修复的部署边界

本轮仅备份开发分支，不执行部署。真实固定场景仍存在阻断项，详见 [专项报告](acceptance-evidence/2026-10-04/long-quality-fix/report.md)。不要依据运行计数恰好等于预算上限认定实际 usage 没有超支，应核对步骤及摘要原始 usage 的合计。助手历史全文保留并标记未核验来源；摘要的现行目标、最新请求和有效约束作为有界输入计入预算，不删除历史或未决工具配对。完整固定批次使用 `fixed24-final2`，此前批次保留失败，不覆盖。

## MinIO 服务端镜像（2026-10-09 收口）

### 换镜像的原因（本轮实测，非转述历史结论）

原 `ai-collab-deploy/docker-compose.yml` 固定 `quay.io/minio/minio:latest`。该引用**当前不可用**，
在无 registry 凭据的干净环境下实测：

| 引用 | 本轮实测结果 | 归因 |
| --- | --- | --- |
| `quay.io/minio/minio:latest` | `401 UNAUTHORIZED`（HEAD manifest） | 仓库访问策略：匿名不可拉取，不是本机网络故障 |
| `minio/minio:latest`（Docker Hub） | `pull access denied ... repository does not exist` | 仓库已不存在；同一时刻 `hello-world` 拉取成功，排除网络问题 |
| `cgr.dev/chainguard/minio:latest` | 拉取成功，`linux/amd64`、`linux/arm64` | 可用 |

`401` 出现在 quay 的 `/v2/` ping 上时是 OCI registry 的正常令牌协商，**不能据此判断镜像可拉取**；
判断依据必须是真实 `docker pull` 的结果。MinIO 官方 release 说明已改为
"for container environments, please clone the source and build the latest container"，
即官方不再发布可直接匿名拉取的服务端镜像。因此本项目不自建镜像平台，也不迁移存储产品。

### 采用的镜像与更新方式

- `ai-collab-deploy/docker-compose.yml` 的 minio 服务改为
  `cgr.dev/chainguard/minio:latest@sha256:f74600a1a46330cdbda1ef760d17a96bd6e0f4a6f0a2c49792ca3ee7e4c6fa18`。
  该 digest 对应上游 `minio/minio` 的 `RELEASE.2026-09-22T19-25-18Z`
  （构建 commit `df34868a`，可在 github.com/minio/minio 查到），是**同一服务端**而非替代品。
- Chainguard 免费层只发布 `latest` 标签（`2026-09-22`、`RELEASE.*` 等 tag 均返回
  `MANIFEST_UNKNOWN`），因此版本只能靠 **digest** 固定。
- **digest 更新方式**：`docker buildx imagetools inspect cgr.dev/chainguard/minio:latest`
  或 `docker manifest inspect cgr.dev/chainguard/minio:latest` 取当前 index digest，
  连同其 `RELEASE.*` 版本串一并记录后替换 compose 中的 `@sha256:...`。digest 被回收导致拉取失败时，
  按同法取新 digest；**不要**改用不带 digest 的 `latest` 部署。
- 运行用户为非 root（uid/gid 65532），数据目录 `/data` 可写；compose 新增
  `/minio/health/ready` 语义的健康检查（`mc ready local`），与 postgres/redis 的健康检查风格一致。
- `ai-collab-backend` 的 `MinioTestImage` 仍**独立**固定同一镜像 digest，不反向依赖 compose；
  两者只共享"镜像来源"这一事实，测试不读部署配置。

### 隔离验证结论（2026-10-09）

独立容器 + 独立临时卷 + 非冲突端口（19000/19001），未启动整个业务 compose，
未挂载任何真实业务卷，未删除任何既有镜像、容器或卷。实测通过：镜像可拉取、
`/minio/health/ready` 返回 200、9001 控制台返回 200、匿名访问被拒、错误凭据被拒、
测试凭据可建桶/上传/下载（字节一致）、删除容器后用同一卷重建后桶与对象内容不变。

### 回退边界

- 改动只涉及镜像引用与一条健康检查，**未改**端口映射（9000/9001）、凭据变量名
  （`MINIO_ROOT_USER`/`MINIO_ROOT_PASSWORD`）、数据卷名（`ai_collab_minio_data`）、命令语义
  （`server /data --console-address ":9001"`）与服务依赖关系。
- 回退方式：把 minio 的 `image` 改回原值即可；但原值当前**拉不到**，回退后服务将无法启动，
  故回退只在 quay/Docker Hub 访问恢复的前提下有意义。
- **未验证项**：没有对"旧 MinIO 版本写入的数据卷"做升级兼容验证——旧官方镜像已不可拉取，
  无法取得旧版二进制来产出旧格式数据。上述空卷验证不能代表生产数据兼容。
  正式部署前须用隔离 fixture 单独验证旧数据升级。
- 本轮未执行正式部署、未操作业务数据卷、未改动业务库或用户 AI 配置。

## 备份与恢复工具集（2026-10-24 增补）

`ai-collab-deploy/backup/` 提供可执行、可验证、不触碰业务数据的备份/恢复脚本：
`backup-postgres.sh`（pg_dump -Fc + 完整性校验 + SHA256 + 保留策略）、`backup-minio.sh`
（mc mirror + mc diff 校验 + 清单）、`restore-postgres.sh` / `restore-minio.sh`（显式目标 +
业务容器守卫）、`verify-restore-consistency.sh`（关键表行数 + `project_document.object_key`
↔ 对象文件对应核验）、`run-restore-drill.sh`（一键隔离演练）。用法、配置变量与隔离演练
结论见 `ai-collab-deploy/backup/README.md` 与
`docs/release-readiness/p5-release-readiness-02/backup-restore-runbook.md`。


> **P7 起关键表核验清单已调整**：默认 `VERIFY_KEY_TABLES` 中的 `document_chunk` 已替换为
> `document_body_chunk`（V111 已删除 `document_chunk`）。旧环境变量显式传了
> `document_chunk` 的，核验会因表不存在而失败——升级前先从该变量里去掉 `document_chunk`，
> 或改用仓库默认值。

## 废弃表删除与回滚边界（2026-11-30 增补，P7 / V111）

P7 由新增迁移 `V111__p7_drop_deprecated_tables.sql` 一次性删除 **19 张**已无运行时引用的
废弃表：`document_chunk`、`embedding_index_document`、`embedding_index_generation`、
`project_embedding_config`、`knowledge_eval_result` / `knowledge_eval_run`、
`agent_evaluation_result` / `_run` / `_case` / `_template`、`agent_schedule_fire` /
`agent_schedule`、`model_purpose_assignment` / `model_configuration`、
`agent_project_mcp_binding`、`ai_task_plan_dependency` / `_task` / `_milestone`、
`idempotency_record`；同时删掉 `system_embedding_config.generation_id` 列。

### 迁移前必做

1. **必须先 `pg_dump` 留档**（`backup-postgres.sh`，`pg_dump -Fc` + SHA256 校验 + 保留策略）。
   历史 `document_chunk` 的分块正文是**唯一副本**——P2 之后正文块写入 `document_body_chunk`、
   向量写入 Python 侧 `ai_index.chunk`，但旧 `document_chunk` 行本身不会再被任何代码维护。
2. **核对目标库当前 Flyway 版本**：`SELECT max(version::integer) FROM flyway_schema_history
   WHERE success`。仓库最高版本为 **V111**；各环境实际已执行版本可能落后，
   不能假定所有环境都已到最高版本。
3. 备份必须**在迁移前**完成并校验可恢复；`restore-postgres.sh` / `run-restore-drill.sh`
   的隔离恢复演练要在应用升级前跑通。

### 迁移特性

- **只增不改**：V111 是新增迁移文件，未改写任何历史迁移，因此不会触发 Flyway checksum
  不一致；历史迁移（含 V1–V110）对老库的语义完全不变。
- **幂等**：`DROP TABLE IF EXISTS` / `DROP COLUMN IF EXISTS` 保护，可重复执行。
- **不删业务数据**：删除的 19 张表在当前代码里没有任何运行时读写；引用身份已由 V106 从
  `document_chunk` 回填进 `knowledge_citation`（`document_id` / `chunk_no` / `content_hash`）
  并删除了外键，因此删表**不会级联删除引用行**。
- **业务真值不受影响**：`document_body` / `document_body_chunk`（Java 侧正文）、
  `ai_job*` / `agent_*` / `ai_task_plan*` / `project_event*` / `system_embedding_config` 等
  保留表原样存在；`ai_index` / `ai_runtime` 两个 schema 由 Python worker 自行迁移，不走 Flyway。

### 回滚边界（不可逆）

- **删除表不可逆**：没有 "undo migration"。回滚 V111 只有一条路：**回滚代码 + 整库恢复**
  （用迁移前留档的 dump 覆盖恢复）。仅回滚代码不恢复数据。
- 因此迁移前的 `pg_dump` 留档是硬前置；没有留档就不要升级。
- 若只需要撤销「应用升级」而不需要撤销「删表」，可以只回滚镜像并保留 V111 之后的 schema：
  旧代码已不再读那 19 张表，但引用与正文数据在 `document_body_chunk` / `knowledge_citation` 里完好。
- 升级后建议立即核对：`SELECT to_regclass('document_chunk') IS NULL`（应为 `t`）、
  `SELECT count(*) FROM knowledge_citation`（应与迁移前一致）、以及
  `SELECT count(*) FROM flyway_schema_history WHERE version='111' AND success`（应为 1）。

### 隔离库演练口径（P7 实测）

在隔离 PostgreSQL 上先应用 V1–V110 → 灌入代表性数据 → `pg_dump -Fc` → 恢复到第二个隔离库
→ 逐表比对行数（10 张关键表全部一致）→ 在恢复库上执行 V111 → 确认 19 张废弃表全部消失、
14 张业务表保留、`knowledge_citation` 行与引用身份完好 → 另在全新库上顺序应用 V1–V111
验证全链可跑通。演练结论固化在
`ai-collab-backend/src/test/java/com/shitulelv/aicollab/deployment/V111DeprecatedTablesMigrationPostgresTest.java`。
## 部署环境变量：统一公开地址与邮件（2026-10-31 增补，P7.1）

服务器部署除既有变量外新增以下配置（`docker-compose.yml` 已透传，只改 `.env` 零代码生效）：

| 变量 | 必填 | 语义与约束 |
| --- | --- | --- |
| `APP_PUBLIC_URL` | 是 | 正式前端公开源（仅 origin，无路径/查询参数）。邀请、密码重置、邮箱验证等敏感链接的唯一可信来源；非法值应用拒绝启动。语义上不可用 `AUTH_ALLOWED_ORIGINS`（CORS 白名单）替代。 |
| `MAIL_ENABLED` | 邮件启用时必填 | `true` 启用 SMTP 投递；`false` 降级为记录发送意图（不投递、正文不入日志）。 |
| `MAIL_HOST` / `MAIL_PORT` / `MAIL_FROM` | 同上 | `MAIL_ENABLED=true` 时 `MAIL_HOST` 与 `MAIL_FROM` 缺失将拒绝启动。 |
| `MAIL_USERNAME` / `MAIL_PASSWORD` / `MAIL_STARTTLS` | 可选 | SMTP 认证与 TLS；凭据只写部署环境，禁止进 Git 或日志。 |

行为边界：邮件发送在数据库事务提交后异步执行，SMTP 故障仅记错误日志，不回滚注册/重置等业务事务；
密码重置与邮箱验证令牌只存 SHA-256 哈希、一次性消费、限频并审计（设计细节见
`docs/design/account-lifecycle.md`，验收报告见
`docs/archive/report/P7-1-DEPLOY-CONSISTENCY-ACCOUNT-LIFECYCLE-ACCEPTANCE.md`）。

本地/演练联调可用 Compose 可选 profile 拉起 Mailpit 假 SMTP（`--profile maildev`，SMTP :1025 /
收件箱 UI :8025），配置 `MAIL_ENABLED=true`、`MAIL_HOST=localhost`、`MAIL_PORT=1025`、
`APP_PUBLIC_URL=http://localhost:5173` 即可零外部凭据完整验证邮件闭环；生产严禁启用该 profile。
Cloudflare Pages 生产环境必须显式配置 `BACKEND_ORIGIN` 指向后端网关：缺失时 API 请求返回 503
明确失败（仅预览分支允许回退 Staging），见 `ai-collab-frontend/functions/api/_lib/backend-origin.ts`。
