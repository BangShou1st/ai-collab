<#
.SYNOPSIS
  P6 协作能力压测隔离栈（E5/E6/E7/E8）：PG / Redis / MinIO / RocketMQ / mock LLM / worker / 双 Java。

.DESCRIPTION
  - 独立容器名 ``p6-*``、独立端口（PG 27432 / Redis 27439 / MinIO 29300 / Nameserver 39880 /
    Broker 40920 / Java 18094+18096 / worker 19104 / mock 19094），不复用用户 dev 环境与仓库根 ``.env``；
  - RocketMQ 是**隔离实例**：namesrv 与 broker 都是 p6-* 容器，主题与消费组在验收前预建；
  - 一次性密钥由 ``p6_env.py`` 生成到 ``target/p6-bench-env/p6.env``（git 忽略）；
  - 启动后**核对 JDBC / Redis / RocketMQ 指向**再继续：任一指向不符立即中止，
    避免把故障注入打到用户 dev 栈上；
  - E6 需要两个 Java 实例（跨实例互斥重建对照），E5 需要 worker + 本机 Ollama embedding。

.PARAMETER Action
  up | down | status | logs
#>
param(
    [ValidateSet('up', 'down', 'status', 'logs')]
    [string]$Action = 'up'
)

$ErrorActionPreference = 'Stop'
Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY -ErrorAction SilentlyContinue
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p6-bench-env'
$logDir = Join-Path $bench 'logs'
New-Item -ItemType Directory -Force -Path $bench, $logDir | Out-Null

$envFile = Join-Path $bench 'p6.env'
if (-not (Test-Path $envFile)) {
    Push-Location (Join-Path $root 'ai-collab-ai-worker')
    try { uv run python (Join-Path $PSScriptRoot 'p6_env.py') | Out-Null }
    finally { Pop-Location }
}
$cfg = @{}
foreach ($line in Get-Content $envFile) {
    if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
    $k, $v = $line.Split('=', 2)
    $cfg[$k.Trim()] = $v.Trim()
}

$PG_PORT = 27432
$REDIS_PORT = 27439
$MINIO_PORT = 29300
$MINIO_CONSOLE_PORT = 29301
$NAMESRV_PORT = 39880
$BROKER_PORT = 40920
$JAVA_A_PORT = 18094
$JAVA_A_MGMT_PORT = 18095
$JAVA_B_PORT = 18096
$JAVA_B_MGMT_PORT = 18097
$WORKER_PORT = 19104
$MOCK_PORT = 19094

function Wait-Http([string]$Url, [int]$TimeoutSeconds = 180) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 3 $Url
            if ($r.StatusCode -eq 200) { return $true }
        } catch { }
        Start-Sleep -Seconds 1
    }
    return $false
}

function Start-Background([string]$Name, [string]$File, [string[]]$Arguments,
                         [string]$WorkDir, [hashtable]$Environment) {
    if (-not [System.IO.Path]::IsPathRooted($File)) {
        $candidate = Join-Path $WorkDir $File
        if (Test-Path $candidate) { $File = (Resolve-Path $candidate).Path }
    }
    if (-not (Test-Path $File) -and -not $File.Contains('\')) {
        $resolved = (Get-Command $File -ErrorAction SilentlyContinue).Source
        if (-not $resolved -and $File -eq 'uv') {
            foreach ($candidate in @('E:\DevTools\uv\bin\uv.exe',
                                     (Join-Path $env:USERPROFILE '.local\bin\uv.exe'))) {
                if (Test-Path $candidate) { $resolved = $candidate; break }
            }
        }
        if ($resolved) { $File = $resolved }
    }
    $previous = @{}
    foreach ($key in $Environment.Keys) {
        $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
        [Environment]::SetEnvironmentVariable($key, $Environment[$key], 'Process')
    }
    try {
        $out = Join-Path $logDir "$Name.out.log"
        $err = Join-Path $logDir "$Name.err.log"
        $process = Start-Process -FilePath $File -ArgumentList $Arguments `
            -WorkingDirectory $WorkDir -RedirectStandardOutput $out `
            -RedirectStandardError $err -WindowStyle Hidden -PassThru
        Set-Content -Path (Join-Path $bench "$Name.pid") -Value $process.Id
        return $process
    } finally {
        foreach ($key in $Environment.Keys) {
            [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
        }
    }
}

function Stop-StackProcesses {
    Get-CimInstance Win32_Process |
        Where-Object { $_.CommandLine -and (
            $_.CommandLine -match 'p5_mock_llm|p6_mock_llm' -or
            ($_.Name -eq 'python.exe' -and $_.CommandLine -match 'run_worker_selector') -or
            $_.CommandLine -match 'com\.shitulelv\.aicollab\.AiCollabBackendApplication' -or
            ($_.CommandLine -match 'ai-collab-backend' -and $_.Name -match 'java|mvn|cmd')) } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

switch ($Action) {
    'down' {
        Stop-StackProcesses
        docker rm -f p6-postgres p6-redis p6-minio p6-rocketmq-namesrv p6-rocketmq-broker 2>$null | Out-Null
        docker network rm p6-net 2>$null | Out-Null
        Write-Host 'P6 隔离栈已停止'
        return
    }
    'status' {
        docker ps --filter 'name=p6-' --format '{{.Names}}\t{{.Status}}\t{{.Ports}}'
        Get-ChildItem (Join-Path $bench '*.pid') -ErrorAction SilentlyContinue | ForEach-Object {
            $pidValue = Get-Content $_.FullName
            $alive = Get-Process -Id $pidValue -ErrorAction SilentlyContinue
            "{0} pid={1} running={2}" -f $_.BaseName, $pidValue, [bool]$alive
        }
        return
    }
    'logs' {
        Get-ChildItem $logDir -Filter '*.log' | ForEach-Object {
            "===== $($_.Name) ====="
            Get-Content $_.FullName -Tail 40
        }
        return
    }
}

Stop-StackProcesses
docker rm -f p6-postgres p6-redis p6-minio p6-rocketmq-namesrv p6-rocketmq-broker 2>$null | Out-Null
docker network rm p6-net 2>$null | Out-Null

# ---------- 基础设施 ----------
docker run -d --name p6-postgres `
    -e POSTGRES_PASSWORD=$($cfg['POSTGRES_PASSWORD']) -e POSTGRES_DB=ai_collab `
    -p ${PG_PORT}:5432 pgvector/pgvector:pg17 | Out-Null
docker run -d --name p6-redis `
    -p ${REDIS_PORT}:6379 redis:7-alpine redis-server --requirepass $($cfg['REDIS_PASSWORD']) | Out-Null
docker run -d --name p6-minio `
    -e MINIO_ROOT_USER=$($cfg['MINIO_ROOT_USER']) -e MINIO_ROOT_PASSWORD=$($cfg['MINIO_ROOT_PASSWORD']) `
    -p ${MINIO_PORT}:9000 -p ${MINIO_CONSOLE_PORT}:9001 `
    cgr.dev/chainguard/minio:latest server /data | Out-Null

# RocketMQ：namesrv 与 broker 都是隔离实例；broker 以 127.0.0.1:$BROKER_PORT 注册，
# 宿主机 Java 客户端可直连，容器内 namesrv 通过网络别名互访。
$brokerConf = Join-Path $bench 'broker.conf'
@"
brokerClusterName = DefaultCluster
brokerName = broker-p6
brokerId = 0
brokerIP1 = 127.0.0.1
listenPort = $BROKER_PORT
brokerRole = ASYNC_MASTER
flushDiskType = ASYNC_FLUSH
autoCreateTopicEnable = false
transactionTimeOut = 6000
transactionCheckInterval = 5000
"@ | Set-Content -Path $brokerConf -Encoding utf8

# RocketMQ 需要自定义网络：network alias 只在用户自定义网络可用（默认 bridge 不支持）。
docker network create p6-net 2>$null | Out-Null
docker run -d --name p6-rocketmq-namesrv `
    -e JAVA_OPT_EXT='-Xms128m -Xmx128m' `
    -p "127.0.0.1:${NAMESRV_PORT}:9876" `
    --network p6-net --network-alias p6-rocketmq-namesrv `
    apache/rocketmq:5.3.3 sh mqnamesrv | Out-Null
docker run -d --name p6-rocketmq-broker `
    -e JAVA_OPT_EXT='-Xms256m -Xmx512m' `
    -p "127.0.0.1:${BROKER_PORT}:${BROKER_PORT}" `
    -v "${brokerConf}:/home/rocketmq/conf/broker.conf:ro" `
    --network p6-net --network-alias p6-rocketmq-broker `
    apache/rocketmq:5.3.3 sh mqbroker -n p6-rocketmq-namesrv:9876 -c /home/rocketmq/conf/broker.conf | Out-Null

$deadline = (Get-Date).AddSeconds(180)
do {
    Start-Sleep -Seconds 2
    $pg = docker inspect -f '{{.State.Running}}' p6-postgres 2>$null
    $rd = docker inspect -f '{{.State.Running}}' p6-redis 2>$null
    $mn = docker inspect -f '{{.State.Running}}' p6-minio 2>$null
    $ns = docker inspect -f '{{.State.Running}}' p6-rocketmq-namesrv 2>$null
    $bk = docker inspect -f '{{.State.Running}}' p6-rocketmq-broker 2>$null
} until (($pg -eq 'true' -and $rd -eq 'true' -and $mn -eq 'true' -and $ns -eq 'true' -and $bk -eq 'true') -or (Get-Date) -gt $deadline)
if ($pg -ne 'true' -or $rd -ne 'true' -or $mn -ne 'true' -or $ns -ne 'true' -or $bk -ne 'true') {
    throw 'P6 基础设施未就绪'
}
Start-Sleep -Seconds 3

docker cp (Join-Path $root 'ai-collab-deploy\postgres\db-init.sql') p6-postgres:/tmp/db-init.sql | Out-Null
docker exec -e APP_DB_PASSWORD=$($cfg['APP_DB_PASSWORD']) `
    -e AI_WORKER_DB_PASSWORD=$($cfg['AI_WORKER_DB_PASSWORD']) `
    p6-postgres psql -U postgres -d ai_collab -v ON_ERROR_STOP=1 -f /tmp/db-init.sql
if ($LASTEXITCODE -ne 0) { throw 'db-init 失败' }

# ---------- RocketMQ 主题与消费组 ----------
function Invoke-MqAdmin([string[]]$Arguments) {
    $result = docker exec p6-rocketmq-broker sh mqadmin @Arguments 2>&1
    return ($result | Out-String)
}
$topics = @(
    @('updateTopic', '-t', 'project-events'),
    @('updateTopic', '-t', 'document-processing'),
    @('updateSubGroup', '-g', 'feed-fanout'),
    @('updateSubGroup', '-g', 'unread-counter'),
    @('updateSubGroup', '-g', 'notification'),
    @('updateSubGroup', '-g', 'document-processing-consumer')
)
$deadline = (Get-Date).AddSeconds(120)
$declared = $false
while ((Get-Date) -lt $deadline) {
    $declared = $true
    foreach ($topic in $topics) {
        $output = Invoke-MqAdmin (@($topic[0], '-n', 'p6-rocketmq-namesrv:9876', '-c', 'DefaultCluster') + $topic[1..($topic.Length - 1)])
        if ($output -notmatch 'success') { $declared = $false; break }
    }
    if ($declared) { break }
    Start-Sleep -Seconds 3
}
if (-not $declared) { throw 'RocketMQ 主题/消费组声明失败' }

# ---------- mock LLM ----------
$workerPython = Join-Path $root 'ai-collab-ai-worker\.venv\Scripts\python.exe'
$mockPython = if (Test-Path $workerPython) { $workerPython } else { 'python' }
Start-Background -Name 'mock-llm' -File $mockPython `
    -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
    -Arguments @((Join-Path $PSScriptRoot 'run_mock.py')) `
    -Environment @{ P5_MOCK_PORT = "$MOCK_PORT"; P5_MOCK_DELAY_MS = '150' } | Out-Null
if (-not (Wait-Http "http://127.0.0.1:$MOCK_PORT/healthz" 60)) {
    throw 'mock LLM 未就绪，见 target/p6-bench-env/logs/mock-llm.err.log'
}

# ---------- Java 实例 ----------
function Java-Environment([int]$Port, [int]$MgmtPort, [hashtable]$Overrides) {
    $base = @{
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
        QUERY_PLAN_WORKER_BASE_URL = "http://127.0.0.1:$WORKER_PORT"
        SERVER_PORT = "$Port"
        MANAGEMENT_SERVER_PORT = "$MgmtPort"
        # 隔离栈开放 metrics 端点：E6 需要读 dashboard.cache.operations 的 source_load 计数
        MANAGEMENT_ENDPOINTS_EXPOSURE = 'health,info,metrics'
        DASHBOARD_CACHE_REBUILD_MUTEX = 'redisson'
        DASHBOARD_CACHE_TTL_SECONDS = '5'
        # 隔离栈放宽动态流读取限流（E7 密集读同一个用户）；生产默认 120 次/分钟不变
        COLLABORATION_FEED_RATE_LIMIT_PER_MINUTE = '6000'
        # 关闭 devtools 的热重启：devtools 会在子 JVM 里拉起应用，杀掉子 JVM 会被它复活，
        # 导致「重启后档位没生效」。隔离栈要的是确定的进程生命周期。
        SPRING_DEVTOOLS_RESTART_ENABLED = 'false'
        AGENT_ENABLED = 'false'
        CHAT_ENABLED = 'false'
        PLANNING_ENABLED = 'false'
        EMBEDDING_ENABLED = 'true'
        # P6：项目事件事务消息走隔离 RocketMQ
        MQ_ENABLED = 'true'
        DOCUMENT_MQ_ENABLED = 'true'
        ROCKETMQ_NAMESRV_ADDR = "127.0.0.1:${NAMESRV_PORT}"
        ROCKETMQ_DOCUMENT_TOPIC = 'document-processing'
        ROCKETMQ_CONSUMER_GROUP = 'document-processing-consumer'
        ROCKETMQ_PROJECT_EVENT_TOPIC = 'project-events'
        ROCKETMQ_PROJECT_EVENT_FEED_GROUP = 'feed-fanout'
        ROCKETMQ_PROJECT_EVENT_UNREAD_GROUP = 'unread-counter'
        ROCKETMQ_PROJECT_EVENT_NOTIFICATION_GROUP = 'notification'
        # 认证端点校验来源：隔离栈放行前端验收用的两个来源
        AUTH_ALLOWED_ORIGINS = 'http://localhost:5173,http://localhost:5174'
        DEMO_OWNER_USERNAME = $cfg['P6_ADMIN_USER']
        DEMO_OWNER_PASSWORD = $cfg['P6_ADMIN_PASSWORD']
    }
    foreach ($key in $Overrides.Keys) { $base[$key] = $Overrides[$key] }
    return $base
}

$jar = Join-Path $root 'ai-collab-backend\target\ai-collab-backend-0.0.1-SNAPSHOT.jar'
if (-not (Test-Path $jar)) { throw '缺少打包产物，请先执行 bash ./mvnw -B -ntp package -DskipTests' }
Start-Background -Name 'java-a' -File 'java' `
    -WorkDir (Join-Path $root 'ai-collab-backend') `
    -Arguments @('-jar', $jar, '--spring.profiles.active=local') `
    -Environment (Java-Environment $JAVA_A_PORT $JAVA_A_MGMT_PORT @{}) | Out-Null
Start-Background -Name 'java-b' -File 'java' `
    -WorkDir (Join-Path $root 'ai-collab-backend') `
    -Arguments @('-jar', $jar, '--spring.profiles.active=local') `
    -Environment (Java-Environment $JAVA_B_PORT $JAVA_B_MGMT_PORT @{}) | Out-Null
if (-not (Wait-Http "http://127.0.0.1:$JAVA_A_MGMT_PORT/actuator/health" 300)) {
    throw 'Java A 未就绪，见 target/p6-bench-env/logs/java-a.err.log'
}
if (-not (Wait-Http "http://127.0.0.1:$JAVA_B_MGMT_PORT/actuator/health" 300)) {
    throw 'Java B 未就绪，见 target/p6-bench-env/logs/java-b.err.log'
}

# ---------- 启动前核对：JDBC / Redis / RocketMQ 指向 ----------
$dbVersion = (@(docker exec p6-postgres psql -U postgres -d ai_collab -At -c `
    "select version from flyway_schema_history order by installed_rank desc limit 1;") -join "`n").Trim()
$javaLog = (Get-Content (Join-Path $logDir 'java-a.out.log') -Raw) + `
    (Get-Content (Join-Path $logDir 'java-b.out.log') -Raw)
if ($dbVersion -ne '110') {
    Stop-StackProcesses
    throw "Flyway 版本核对失败：$dbVersion（期望 110）；拒绝继续验收"
}
if ($javaLog -notmatch "jdbc:postgresql://127\.0\.0\.1:${PG_PORT}/ai_collab") {
    Stop-StackProcesses
    throw "JDBC 指向核对失败：拒绝在未知库上继续验收"
}
if ($javaLog -notmatch "127\.0\.0\.1:${REDIS_PORT}") {
    Stop-StackProcesses
    throw 'Redis 指向核对失败：拒绝继续验收'
}
if ($javaLog -notmatch "${NAMESRV_PORT}") {
    Stop-StackProcesses
    throw 'RocketMQ 指向核对失败：拒绝继续验收'
}
$redisPing = docker exec p6-redis redis-cli -a $cfg['REDIS_PASSWORD'] ping 2>$null
if (($redisPing | Out-String) -notmatch 'PONG') {
    Stop-StackProcesses
    throw 'Redis 隔离实例核对失败：拒绝继续验收'
}

# ---------- worker（E5 真实索引需要） ----------
Start-Background -Name 'worker' -File $workerPython `
    -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
    -Arguments @('run_worker_selector.py') `
    -Environment @{
        REDIS_URL = "redis://:$($cfg['REDIS_PASSWORD'])@127.0.0.1:${REDIS_PORT}/0"
        JAVA_INTERNAL_BASE_URL = "http://127.0.0.1:$JAVA_A_PORT"
        AI_INDEX_DATABASE_URL = "postgresql://ai_worker:$($cfg['AI_WORKER_DB_PASSWORD'])@127.0.0.1:${PG_PORT}/ai_collab"
        AI_TASK_CONCURRENCY = '2'
        AI_WORKER_HOST = '127.0.0.1'
        AI_WORKER_PORT = "$WORKER_PORT"
        PYTHONUTF8 = '1'
        PYTHONIOENCODING = 'utf-8'
        AI_WORKER_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    } | Out-Null
if (-not (Wait-Http "http://127.0.0.1:$WORKER_PORT/readyz" 180)) {
    throw 'worker 未就绪，见 target/p6-bench-env/logs/worker.err.log'
}

Write-Host "P6 隔离栈就绪：Java-A=$JAVA_A_PORT Java-B=$JAVA_B_PORT worker=$WORKER_PORT mock=$MOCK_PORT"
Write-Host "PG=$PG_PORT Redis=$REDIS_PORT MinIO=$MINIO_PORT Nameserver=$NAMESRV_PORT Broker=$BROKER_PORT"
Write-Host "日志目录：$logDir"
Write-Host '（Java-B 供 E6 双实例使用：p6_java.ps1 -Instance B start）'
