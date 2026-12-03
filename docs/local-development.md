# 本地开发维护

在仓库根目录使用 Windows PowerShell 5.1 或 PowerShell 7；需要 JDK 21、Node.js 22+、
Python 3.13、uv、pnpm 11+、Docker Desktop（Compose）。首次在 `ai-collab-frontend` 执行
`pnpm install --frozen-lockfile`。不要使用历史 Agent 验收宿主作为日常启动入口。

```powershell
.\dev.ps1 start
.\dev.ps1 start-dual    # M2 双实例验收：主实例使用 SERVER_PORT/MANAGEMENT_SERVER_PORT（本机 8090/8091），
                        # 第二实例使用 8082/8083，共享同一套基础设施与 MQ 拓扑
.\dev.ps1 status
.\dev.ps1 stop          # 同时停止 start-dual 启动的第二个实例
.\dev.ps1 stop-infra    # 明确独立操作；不删除容器、镜像、卷
.\dev.ps1 diagnose-proxy  # 独立 Java 选路/CONNECT/TLS；不启动应用、不发 Chat
```

`start` 检查配置、依赖、两端端口，复用现有基础设施，等待健康，然后通过现有 Maven wrapper
编译源码/生成运行 classpath，以本机 JVM 的 `local` profile 启动后端，以本机 Node 启动 Vite。
首次解析依赖可能需要网络，进度在 `build.log`。不会启动 compose 的 `app`，不会构建后端容器。
重复执行保留健康进程的 PID；同仓库的既有健康进程可借用，并标为不受本入口管理。
并发入口操作通过文件锁串行化；启动失败保留已启动的进程供诊断，可执行 `stop` 收尾。

知识库索引、检索与问答生成（P3 起）需要 Python AI worker。Windows 本机后端使用
`KNOWLEDGE_SEARCH_WORKER_BASE_URL`（默认 `http://127.0.0.1:9100`），容器编排使用内部
服务名 `http://ai-worker:9100`。问答生成走 worker `POST /v1/knowledge/qa:stream`（Java
中继 + finalize 落库，见 [P3 契约](design/p3-qa-contract-2026-11-28.md)）；worker 不可用时
问答报 503，会话 CRUD 不受影响。索引补偿和清理与 Agent 记忆任务独立启用。
已有知识库首次切换时，先按 [P2 切换契约](design/p2-rag-contract-2026-11-27.md#7-切换方案一次性不留开关)
补齐正文，再由系统管理员提交全量索引重建。

### Windows 本机启动 Python Worker

Worker 进程不读取 `.env`，也不接收 Provider API Key、JWT、Java 私钥或 PostgreSQL 业务用户凭据。
在单独的干净 PowerShell 窗口中，从根 `.env` 仅组装 Worker 白名单变量；密码只进入当前进程环境，
不会写入文件或显示到终端：

```powershell
cd ai-collab-ai-worker
uv sync --frozen
$settings = @{}
Get-Content ..\.env | ForEach-Object {
    if ($_ -match '^\s*([A-Z][A-Z0-9_]*)\s*=(.*)$') { $settings[$matches[1]] = $matches[2].Trim() }
}
$redisPort = if ($settings['AI_COLLAB_REDIS_HOST_PORT']) { $settings['AI_COLLAB_REDIS_HOST_PORT'] } else { '6379' }
$pgPort = if ($settings['AI_COLLAB_PG_HOST_PORT']) { $settings['AI_COLLAB_PG_HOST_PORT'] } else { '5432' }
$env:AI_WORKER_ED25519_PUBLIC_KEYS = $settings['INTERNAL_AI_ED25519_PUBLIC_KEYS']
$env:JAVA_INTERNAL_BASE_URL = 'http://127.0.0.1:8090'
$env:REDIS_URL = 'redis://:' + [Uri]::EscapeDataString($settings['REDIS_PASSWORD']) + '@127.0.0.1:' + $redisPort
$env:AI_INDEX_DATABASE_URL = 'postgresql://ai_worker:' + [Uri]::EscapeDataString($settings['AI_WORKER_DB_PASSWORD']) + '@127.0.0.1:' + $pgPort + '/' + [Uri]::EscapeDataString($settings['POSTGRES_DB'])
$env:AI_WORKER_HOST = '127.0.0.1'
$env:AI_WORKER_PORT = '9100'
uv run --locked python run_worker_selector.py
```

运行后确认 `http://127.0.0.1:9100/healthz` 为 `ok`、`/readyz` 为 `ready`。Python Worker 只使用
`ai_worker` 数据库角色的 `ai_index` / `ai_runtime` schema；不要把 `POSTGRES_*` 或任何 `*_API_KEY`
变量继承到它的进程环境。

Windows 本机启动 worker 请用仓库内的 `ai-collab-ai-worker/run_worker_selector.py`
（`uv run python run_worker_selector.py`）：它在创建连接池前把事件循环切到
`SelectorEventLoop`，因为 psycopg 异步驱动不支持 Windows 默认的 `ProactorEventLoop`。
`src/ai_collab_worker/main.py` 内也有同样的平台守卫，容器与 CI（Linux）行为不变。

新后端 JVM 在启动前启用 `java.net.useSystemProxies=true`，自动使用 JDK 识别的系统代理；
无需在项目中写本机代理端口。旧进程被复用时启动参数不会追溯生效，需按入口管理规则重启一次。
Maven/Surefire 的 fork、IDE VM options、环境变量回退和本地服务排除见[模型网络代理](development/model-network-proxy.md)。
`diagnose-proxy` 不加载 `.env` 或 Provider 凭据，只编译并启动独立诊断程序。

| 服务 | 地址 / 健康检查 |
| --- | --- |
| 前端 | http://localhost:5173（Vite HMR，端口严格固定） |
| 后端 | http://localhost:8090（当前本机 `.env` 的 `SERVER_PORT`）；`/actuator/health` 应为 `UP`（管理端口 http://localhost:8091，由 `MANAGEMENT_SERVER_PORT` 配置） |
| Python AI Worker | http://localhost:9100（`/healthz` 与 `/readyz`） |
| PostgreSQL / Redis | localhost:5432 / localhost:6379（`AI_COLLAB_PG_HOST_PORT` / `AI_COLLAB_REDIS_HOST_PORT` 可覆盖）；容器 health 应为 healthy |
| MinIO | http://localhost:9000/minio/health/ready（`AI_COLLAB_MINIO_HOST_PORT` 可覆盖，`MINIO_ENDPOINT` 需同步）；控制台 http://localhost:9001 |

**端口参数化（与 CostOps 等其他本地栈共存）**：dev.ps1 / compose / `application-local.yml` 的端口由根 `.env` 提供；当前本机业务 API / 管理端口为 `8090/8091`，`.env.example` 中的默认值仍为 `8080/8081`。与本机其他项目端口冲突时，在 `.env` 覆盖 `SERVER_PORT`、`MANAGEMENT_SERVER_PORT`、`AI_COLLAB_PG_HOST_PORT`、`AI_COLLAB_REDIS_HOST_PORT`、`AI_COLLAB_MINIO_HOST_PORT`、`AI_COLLAB_MINIO_CONSOLE_HOST_PORT`、`MINIO_ENDPOINT`，并同步前端 `ai-collab-frontend/.env.development` 的 `VITE_BACKEND_ORIGIN`；postgres 数据卷名可用 `AI_COLLAB_PG_DATA_VOLUME` 指向历史数据卷。

修改 Vue/TS 由 Vite 热更新。修改 Java 后执行 `stop` → `start` 重新编译；入口不监视 Java 源码。
需要 IDE 断点时，先停止入口管理的后端，再由 IDE 使用相同工作目录、`local` profile 和配置启动。
不要同时运行两个后端。入口的 JVM 直接运行 `target/classes`，不依赖陈旧的打包 JAR。

## 配置与数据归属

- 根目录 `.env` 是唯一后端/compose 配置源；后端工作目录为 `ai-collab-backend`，
  `application-local.yml` 通过 `file:../.env[.properties]` 加载。使用模板的 Java properties 格式，
  不写 shell `export` 或给值加 shell 引号。仅在文件不存在时复制 `.env.example`，手动填值。
  入口只检查，不创建、覆盖或更换任何密钥。加密主密钥必须沿用既有值。
- 前端沿用 `vite.config.ts` 与 `.env.development`，本机覆盖放前端 `.env.local`。
 代理目标为 `http://localhost:8090`（需与 `.env` 的 `SERVER_PORT` 一致），API 前缀为 `/api/v1`。
  来源校验沿用后端 `AUTH_ALLOWED_ORIGINS`，需允许 `http://localhost:5173`。
  本入口不提供改端口开关；手动改端口须同步代理和精确来源，禁止通配符放宽。
- `ai-collab-deploy/.env` 不参与本入口。会覆盖配置源的继承环境变量会被入口拒绝，
  提示变量名但不显示值；在干净终端运行或先自行核对。
- PostgreSQL、Redis、MinIO 的现有健康容器优先复用。停止的容器使用 `docker start`，
  不根据 compose 镜像变化重建。新环境创建时只选择 `postgres redis minio`，使用
  `--no-deps --no-recreate`。卷存在而容器缺失时拒绝自动恢复，避免新镜像接到旧数据。
- 旧 MinIO 数据升级须先用旧数据副本验证对象读写、重启留存、非 root 权限与回退。
  [恢复说明](deployment-recovery.md) 中的空卷验证不能替代旧数据验证。本流程不升级 MinIO。
- 用户 LLM 配置留在个人 AI 设置；Embedding 留在系统管理中心；入口不改业务或模型配置，
  不启动 Ollama、不安装模型，也不接入付费服务。

## 日志、停止与故障

私有运行目录为 `ai-collab-backend/target/local-dev/`（Git 忽略）：`processes.json` 记录
PID、创建时间、可执行文件、命令摘要、管理标记与日志位置；`backend/frontend.stdout.log`、
`backend/frontend.stderr.log` 为当前一次启动日志，`build.log` 为编译/依赖解析日志。
`infra-*.log` 在创建/启动失败或健康超时时保存诊断；正常复用不更新它们，旧内容不代表当前状态。
日志可能含业务诊断，禁止直接提交或归档；无需输出 `.env` 或模型密钥。

`stop` 只终止管理标记为 true 且 PID、创建时间、路径、命令摘要仍匹配的 JVM/Node；
不按端口或进程名杀进程，不停止借用进程。启动它们的隐藏命令壳随应用退出。
默认不停止基础设施；`stop-infra` 单独停止三个已核对 compose 身份的服务，保留全部卷。

| 故障 | 处理 |
| --- | --- |
| Docker engine 不可用 | 启动 Docker Desktop 主程序，等待 `docker info` 成功；不启动 Windows 辅助服务 |
| 缺配置 / 占位符 | 按提示变量手动配置；有业务数据时保留原加密主密钥 |
| 8090 / 8091 / 5173 / 9100 被占用 | 按提示的 PID、名称、路径核对；入口不会杀停或自动换端口 |
| 基础设施不健康 | 看 `status`、对应 `infra-*.log`，检查既有容器和凭据；不清卷 |
| 后端失败 / 超时 | 看后端 stdout/stderr 与 `build.log`；检查 DB/Redis 凭据、Flyway、JDK，修复后重试 |
| 依赖变更后旧后端仍占用端口 | `start` 会核对 `pom.xml + classpath.txt` 指纹；只自动重启本入口管理的旧实例，借用进程需人工确认后停止 |
| 前端失败 | 先用锁文件安装依赖，检查 Vite 日志和代理覆盖；不会自动跳到 5174 |
| 状态文件丢失 | 同仓库健康且启动指纹匹配的进程会被借用；无指纹或指纹不符的进程不会自动接管，需人工确认后停止 |

本轮实际验收范围与限制见 [验收记录](./archive/reports/local-development-acceptance.md)。
