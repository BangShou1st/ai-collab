<#
.SYNOPSIS
  启动 / 停止 P6 隔离栈里的单个 Java 实例（A 或 B），并可切换看板缓存的互斥档位。

.DESCRIPTION
  E6 需要三组同口径对照：无锁 / 进程内单飞 / Redisson。互斥档位通过
  ``DASHBOARD_CACHE_REBUILD_MUTEX`` 切换（redisson | in-process | none）。
  实例 B 供 E6 的「双实例热 key 过期」场景使用。

  启动方式用**已打好的 JAR**（``java -jar``）而不是 ``mvnw spring-boot:run``：
  - 启动快（十几秒 vs 一分钟以上），E6 要重启 6 次，差别很大；
  - 进程树简单（java -> java），按监听端口停旧实例可靠；
  - 打包产物不含 devtools，不会有「杀掉子 JVM 又被复活」的问题。

  换档位前必须重新打包：``bash ./mvnw -B -ntp package -DskipTests``。

.PARAMETER Instance
  A | B

.PARAMETER RebuildMutex
  redisson | in-process | none

.PARAMETER Action
  start | stop | restart
#>
param(
    [ValidateSet('A', 'B')]
    [string]$Instance = 'A',
    [ValidateSet('redisson', 'in-process', 'none')]
    [string]$RebuildMutex = 'redisson',
    [ValidateSet('start', 'stop', 'restart')]
    [string]$Action = 'restart'
)

$ErrorActionPreference = 'Stop'
Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY -ErrorAction SilentlyContinue
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p6-bench-env'
$logDir = Join-Path $bench 'logs'
$cfg = @{}
foreach ($line in Get-Content (Join-Path $bench 'p6.env')) {
    if ($line -and $line -notmatch '^#' -and $line.Contains('=')) {
        $k, $v = $line.Split('=', 2)
        $cfg[$k.Trim()] = $v.Trim()
    }
}

$PG_PORT = 27432
$REDIS_PORT = 27439
$MINIO_PORT = 29300
$NAMESRV_PORT = 39880
$WORKER_PORT = 19104
$MOCK_PORT = 19094

$ports = if ($Instance -eq 'A') { @{ Port = 18094; Mgmt = 18095 } } else { @{ Port = 18096; Mgmt = 18097 } }
$name = "java-$($Instance.ToLower())"
$pidFile = Join-Path $bench "$name.pid"
$jar = Join-Path $root 'ai-collab-backend\target\ai-collab-backend-0.0.1-SNAPSHOT.jar'

# 按**监听端口**停旧实例：PID 文件里是包装脚本的进程，杀它不会带走真正跑
# spring-boot:run 的 Java 进程，旧实例会继续占用端口，新实例静默启动失败，
# 导致「重启后档位其实没生效」。按端口精确清理才是可靠做法。
foreach ($port in @($ports.Port, $ports.Mgmt)) {
    Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
        ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }
}
if (Test-Path $pidFile) {
    Stop-Process -Id (Get-Content $pidFile) -Force -ErrorAction SilentlyContinue
    Remove-Item $pidFile -ErrorAction SilentlyContinue
}
Start-Sleep -Seconds 3
if ($Action -eq 'stop') { Write-Host "$name 已停止"; return }

$environment = @{
    INTERNAL_AI_ED25519_PRIVATE_KEY = $cfg['INTERNAL_AI_ED25519_PRIVATE_KEY']
    INTERNAL_AI_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    INTERNAL_AI_ED25519_KID = $cfg['INTERNAL_AI_ED25519_KID']
    SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:${PG_PORT}/ai_collab"
    SPRING_DATASOURCE_USERNAME = 'ai_collab_app'
    SPRING_DATASOURCE_PASSWORD = $cfg['APP_DB_PASSWORD']
    SPRING_DATA_REDIS_HOST = '127.0.0.1'
    SPRING_DATA_REDIS_PORT = "$REDIS_PORT"
    SPRING_DATA_REDIS_PASSWORD = $cfg['REDIS_PASSWORD']
    STORAGE_MINIO_ENDPOINT = "http://127.0.0.1:${MINIO_PORT}"
    STORAGE_MINIO_ACCESS_KEY = $cfg['MINIO_ROOT_USER']
    STORAGE_MINIO_SECRET_KEY = $cfg['MINIO_ROOT_PASSWORD']
    SECURITY_JWT_SECRET = $cfg['JWT_SECRET']
    MODEL_CONFIG_MASTER_KEY = $cfg['MODEL_CONFIG_MASTER_KEY']
    AI_OUTBOUND_LOCAL_ALLOWED_TARGETS = "127.0.0.1:$MOCK_PORT,127.0.0.1:11434"
    KNOWLEDGE_SEARCH_WORKER_BASE_URL = "http://127.0.0.1:$WORKER_PORT"
    AI_INDEX_WORKER_BASE_URL = "http://127.0.0.1:$WORKER_PORT"
    SERVER_PORT = "$($ports.Port)"
    MANAGEMENT_SERVER_PORT = "$($ports.Mgmt)"
    # 隔离栈开放 metrics 端点：E6 需要读 dashboard.cache.operations 的 source_load 计数
    MANAGEMENT_ENDPOINTS_EXPOSURE = 'health,info,metrics'
    # 关闭 devtools 的热重启：devtools 会在子 JVM 里拉起应用，杀掉子 JVM 会被它复活，
    # 导致「重启后档位没生效」。隔离栈要的是确定的进程生命周期。
    SPRING_DEVTOOLS_RESTART_ENABLED = 'false'
    AGENT_ENABLED = 'false'
    CHAT_ENABLED = 'false'
    PLANNING_ENABLED = 'false'
    EMBEDDING_ENABLED = 'true'
    MQ_ENABLED = 'true'
    DOCUMENT_MQ_ENABLED = 'true'
    ROCKETMQ_NAMESRV_ADDR = "127.0.0.1:${NAMESRV_PORT}"
    ROCKETMQ_DOCUMENT_TOPIC = 'document-processing'
    ROCKETMQ_CONSUMER_GROUP = 'document-processing-consumer'
    ROCKETMQ_PROJECT_EVENT_TOPIC = 'project-events'
    ROCKETMQ_PROJECT_EVENT_FEED_GROUP = 'feed-fanout'
    ROCKETMQ_PROJECT_EVENT_UNREAD_GROUP = 'unread-counter'
    ROCKETMQ_PROJECT_EVENT_NOTIFICATION_GROUP = 'notification'
    # E6 对照档位
    DASHBOARD_CACHE_REBUILD_MUTEX = $RebuildMutex
    # 5s：逻辑 TTL 带 ±10% 抖动（4.5~5.5s），压测等待 8s 可确定越过逻辑过期
    DASHBOARD_CACHE_TTL_SECONDS = '5'
    # 隔离栈放宽动态流读取限流：E7 的收件箱读压测本身要密集读同一个用户，
    # 默认 120 次/分钟会直接 429（429 语义由后端集成测试覆盖）。生产默认不变。
    COLLABORATION_FEED_RATE_LIMIT_PER_MINUTE = '6000'
    AUTH_ALLOWED_ORIGINS = 'http://localhost:5173,http://localhost:5174'
    DEMO_OWNER_USERNAME = $cfg['P6_ADMIN_USER']
    DEMO_OWNER_PASSWORD = $cfg['P6_ADMIN_PASSWORD']
}
$previous = @{}
foreach ($key in $environment.Keys) {
    $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, $environment[$key], 'Process')
}
try {
    $process = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $jar, '--spring.profiles.active=local') `
        -WorkingDirectory (Join-Path $root 'ai-collab-backend') `
        -RedirectStandardOutput (Join-Path $logDir "$name.out.log") `
        -RedirectStandardError (Join-Path $logDir "$name.err.log") `
        -WindowStyle Hidden -PassThru
    Set-Content -Path $pidFile -Value $process.Id
} finally {
    foreach ($key in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
    }
}
$deadline = (Get-Date).AddSeconds(180)
$ready = $false
while ((Get-Date) -lt $deadline) {
    try {
        $response = Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$($ports.Mgmt)/actuator/health" -TimeoutSec 3
        $ready = $response.StatusCode -eq 200
    } catch { $ready = $false }
    if ($ready) { break }
    Start-Sleep -Seconds 2
}
if (-not $ready) { throw "$name 未就绪，见 $logDir/$name.err.log" }
$log = Get-Content (Join-Path $logDir "$name.out.log") -Raw
if ($log -notmatch "jdbc:postgresql://127\.0\.0\.1:${PG_PORT}/ai_collab") {
    throw "$name 未连接 P6 隔离 JDBC，中止"
}
if ($log -notmatch "${NAMESRV_PORT}") {
    throw "$name 未连接 P6 隔离 RocketMQ，中止"
}
if ($log -notmatch [regex]::Escape("rebuild-mutex=" + ($RebuildMutex -replace '-', '_').ToUpper())) {
    throw "$name 的看板缓存互斥档位未生效（期望 $RebuildMutex），中止"
}
Write-Host "$name ready pid=$($process.Id) port=$($ports.Port) mutex=$RebuildMutex"