<#
.SYNOPSIS
  P4 压测隔离栈（E3/E4/E9）：PG / Redis / MinIO / mock LLM / 双 Java / worker。

.DESCRIPTION
  - 独立容器名 ``p4-*``、独立端口（PG 25432 / Redis 25439 / MinIO 29000 / Java 18080+18081 /
    worker 19100 / mock LLM 19090），不复用用户 dev 环境与仓库根 ``.env``；
  - 一次性密钥与 Ed25519 密钥由 ``p4_env.py`` 生成到 ``target/bench-env/p4.env``（git 忽略）；
  - 数据库先执行仓库的 ``db-init.sql``（角色/schema/隔离），再由 Java Flyway 迁移到 V108；
  - 短租约配置：``agent.run.lease-duration=PT20S``、``agent.run.compensation-interval=5s``
    （仅隔离栈，生产默认不变；报告如实记录）。
  - 宿主机跑 worker（19100）：Java 的检索/索引/问答中继必须指向 ``127.0.0.1:19100``，
    否则会去解析容器名 ``ai-worker:9100`` 而全部连不上。
  - E9 需要真实文档上传与真实 embedding：复用本机 RocketMQ（``127.0.0.1:39876``）
    与本机 Ollama（``127.0.0.1:11434``），outbound 白名单必须同时放行 mock 与 Ollama。

.PARAMETER Action
  up | down | status | logs
#>
param(
    [ValidateSet('up', 'down', 'status', 'logs')]
    [string]$Action = 'up',
    [switch]$SkipWorker
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\bench-env'
$logDir = Join-Path $bench 'logs'
New-Item -ItemType Directory -Force -Path $bench, $logDir | Out-Null

$envFile = Join-Path $bench 'p4.env'
if (-not (Test-Path $envFile)) {
    Push-Location (Join-Path $root 'ai-collab-ai-worker')
    try { & uv run python (Join-Path $PSScriptRoot 'p4_env.py') | Out-Null }
    finally { Pop-Location }
}
$cfg = @{}
foreach ($line in Get-Content $envFile) {
    if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
    $k, $v = $line.Split('=', 2)
    $cfg[$k.Trim()] = $v.Trim()
}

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

function Wait-Container([string]$Name, [int]$TimeoutSeconds = 120) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $status = docker inspect -f '{{.State.Health.Status}}' $Name 2>$null
        if ($status -eq 'healthy') { return $true }
        $running = docker inspect -f '{{.State.Running}}' $Name 2>$null
        if ($status -eq '' -and $running -eq 'true') { return $true }
        Start-Sleep -Seconds 1
    }
    return $false
}

function Stop-StackProcesses {
    Get-CimInstance Win32_Process |
        Where-Object { $_.CommandLine -and (
            $_.CommandLine -match 'ai-collab-ai-worker.*uvicorn' -or
            $_.CommandLine -match 'e3_mock_llm' -or
            $_.CommandLine -match 'server.port=18080' -or
            $_.CommandLine -match 'server.port=18081') } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

function Start-Background([string]$Name, [string]$File, [string[]]$Arguments, [string]$WorkDir,
                         [hashtable]$Environment) {
    if (-not [System.IO.Path]::IsPathRooted($File)) {
        $candidate = Join-Path $WorkDir $File
        if (Test-Path $candidate) { $File = (Resolve-Path $candidate).Path }
    }
    if (-not (Test-Path $File) -and -not $File.Contains('\') -and -not $File.Contains('/')) {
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
        $process = Start-Process -FilePath $File -ArgumentList $Arguments -WorkingDirectory $WorkDir `
            -RedirectStandardOutput $out -RedirectStandardError $err -WindowStyle Hidden -PassThru
        Set-Content -Path (Join-Path $bench "$Name.pid") -Value $process.Id
        return $process
    } finally {
        foreach ($key in $Environment.Keys) {
            [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
        }
    }
}

switch ($Action) {
    'down' {
        Stop-StackProcesses
        docker rm -f p4-postgres p4-redis p4-minio 2>$null | Out-Null
        Write-Host 'P4 隔离栈已停止（保留 target/bench-env 密钥与日志）'
        return
    }
    'status' {
        docker ps --filter 'name=p4-' --format '{{.Names}}\t{{.Status}}\t{{.Ports}}'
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

# ---------------------------------------------------------------- up
Stop-StackProcesses

docker rm -f p4-postgres p4-redis p4-minio 2>$null | Out-Null
docker run -d --name p4-postgres `
    -e POSTGRES_PASSWORD=$($cfg['POSTGRES_PASSWORD']) -e POSTGRES_DB=ai_collab `
    -p 25432:5432 pgvector/pgvector:pg17 | Out-Null
docker run -d --name p4-redis `
    -p 25439:6379 redis:7-alpine redis-server --requirepass $($cfg['REDIS_PASSWORD']) | Out-Null
docker run -d --name p4-minio `
    -e MINIO_ROOT_USER=$($cfg['MINIO_ROOT_USER']) -e MINIO_ROOT_PASSWORD=$($cfg['MINIO_ROOT_PASSWORD']) `
    -p 29000:9000 -p 29001:9001 `
    cgr.dev/chainguard/minio:latest server /data | Out-Null

if (-not (Wait-Container 'p4-postgres' 120)) { throw 'p4-postgres 未就绪' }
if (-not (Wait-Container 'p4-redis' 60)) { throw 'p4-redis 未就绪' }
Start-Sleep -Seconds 3

# db-init：角色 / schema / 隔离（超级用户执行一次）；PS 不支持 `<`，先 docker cp 再 -f。
docker cp (Join-Path $root 'ai-collab-deploy\postgres\db-init.sql') p4-postgres:/tmp/db-init.sql | Out-Null
docker exec -e APP_DB_PASSWORD=$($cfg['APP_DB_PASSWORD']) `
    -e AI_WORKER_DB_PASSWORD=$($cfg['AI_WORKER_DB_PASSWORD']) `
    p4-postgres psql -U postgres -d ai_collab -v ON_ERROR_STOP=1 -f /tmp/db-init.sql
if ($LASTEXITCODE -ne 0) { throw 'db-init 失败' }

# MinIO 桶由 Java 启动时 ensurePrivateBucket 自建（manage-bucket 默认 true）。

$internalEnv = @{
    INTERNAL_AI_ED25519_PRIVATE_KEY = $cfg['INTERNAL_AI_ED25519_PRIVATE_KEY']
    INTERNAL_AI_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    INTERNAL_AI_ED25519_KID        = $cfg['INTERNAL_AI_ED25519_KID']
}

$workerPython = Join-Path $root 'ai-collab-ai-worker\.venv\Scripts\python.exe'
$mockPython = if (Test-Path $workerPython) { $workerPython } else { 'python' }
# 直接跑 venv 解释器：`uv run` 会再派生一层 python，kill 包装进程后端口仍被占用。
$mock = Start-Background -Name 'mock-llm' -File $mockPython -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
    -Arguments @((Join-Path $PSScriptRoot 'run_mock.py')) `
    -Environment @{
        E3_MOCK_MODE = 'tool_two_round'
        E3_MOCK_FINAL_TEXT = 'P4 E3 最终回答：任务已核对完毕。'
        # E3 需要在"推理中"注入崩溃：给每轮模型响应留出真实时间窗口。
        E3_MOCK_MODEL_DELAY_MS = '1500'
        P4_MOCK_PORT = '19090'
    }
if (-not (Wait-Http 'http://127.0.0.1:19090/docs' 120)) {
    throw 'mock LLM 未就绪，见 target/bench-env/logs/mock-llm.err.log'
}

$javaBase = @(
    "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:25432/ai_collab",
    "-Dspring.datasource.username=ai_collab_app",
    "-Dspring.datasource.password=$($cfg['APP_DB_PASSWORD'])",
    "-Dspring.data.redis.host=127.0.0.1",
    "-Dspring.data.redis.port=25439",
    "-Dspring.data.redis.password=$($cfg['REDIS_PASSWORD'])",
    "-Dstorage.minio.endpoint=http://127.0.0.1:29000",
    "-Dstorage.minio.access-key=$($cfg['MINIO_ROOT_USER'])",
    "-Dstorage.minio.secret-key=$($cfg['MINIO_ROOT_PASSWORD'])",
    "-Dsecurity.jwt.secret=$($cfg['JWT_SECRET'])",
    "-Dmodel.config.master-key=$($cfg['MODEL_CONFIG_MASTER_KEY'])",
    "-Dagent.run.lease-duration=PT20S",
    "-Dagent.run.compensation-interval=5s",
    # mock LLM(19090) + 本机 Ollama Embedding(11434)：E9 需要真实 embedding 租借。
    "-Dai.outbound.local-allowed-targets=127.0.0.1:19090,127.0.0.1:11434",
    # 宿主机 worker 中继（默认 ai-worker:9100 在宿主机不可解析）。
    "-Dknowledge.search.worker-base-url=http://127.0.0.1:19100",
    "-Dai.index.worker-base-url=http://127.0.0.1:19100",
    "-Dquery.plan.worker-base-url=http://127.0.0.1:19100",
    # 本机 RocketMQ（brokerIP1=127.0.0.1）：文档上传走真实解析/索引链路。
    "-Ddocument.mq.namesrv-addr=127.0.0.1:39876",
    "-Dagent.enabled=true",
    "-Ddemo.owner.username=p4admin",
    "-Ddemo.owner.password=$($cfg['P4_ADMIN_PASSWORD'])"
)
$javaCmd = { param($port, $extraJvm, $appArgs) @(
    '-B', '-ntp', 'spring-boot:run',
    "-Dspring-boot.run.profiles=local",
    "-Dspring-boot.run.jvmArguments=$((@($javaBase + $extraJvm) -join ' '))",
    # 端口与 MQ 组必须是 application 参数（JVM -D 对 Spring 的 server.port 不生效）。
    "-Dspring-boot.run.arguments=--server.port=$port $appArgs"
) }

$javaA = Start-Background -Name 'java-a' -File '.\mvnw.cmd' -WorkDir (Join-Path $root 'ai-collab-backend') `
    -Arguments (& $javaCmd 18080 @() '--management.server.port=18090 --document.mq.consumer-group=p4-doc-consumer-18080 --document.mq.producer-group=p4-doc-producer-18080') -Environment $internalEnv
if (-not (Wait-Http 'http://127.0.0.1:18090/actuator/health' 300)) {
    throw 'Java A 未就绪，见 target/bench-env/logs/java-a.err.log'
}

$javaB = Start-Background -Name 'java-b' -File '.\mvnw.cmd' -WorkDir (Join-Path $root 'ai-collab-backend') `
    -Arguments (& $javaCmd 18081 @('-Dagent.run.compensation-initial-delay=1h') '--management.server.port=18091 --document.mq.consumer-group=p4-doc-consumer-18081 --document.mq.producer-group=p4-doc-producer-18081') -Environment $internalEnv
if (-not (Wait-Http 'http://127.0.0.1:18091/actuator/health' 300)) {
    throw 'Java B 未就绪，见 target/bench-env/logs/java-b.err.log'
}

if (-not $SkipWorker) {
    $worker = Start-Background -Name 'worker' -File 'uv' -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
        -Arguments @('run', 'python', 'run_worker_selector.py') `
        -Environment @{
            REDIS_URL = "redis://:$($cfg['REDIS_PASSWORD'])@127.0.0.1:25439/0"
            JAVA_INTERNAL_BASE_URL = 'http://127.0.0.1:18080'
            AI_INDEX_DATABASE_URL = "postgresql://ai_worker:$($cfg['AI_WORKER_DB_PASSWORD'])@127.0.0.1:25432/ai_collab"
            AI_TASK_CONCURRENCY = '2'
            AI_WORKER_HOST = '127.0.0.1'
            AI_WORKER_PORT = '19100'
            PYTHONUTF8 = '1'
            PYTHONIOENCODING = 'utf-8'
            INTERNAL_AI_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
        }
    if (-not (Wait-Http 'http://127.0.0.1:19100/readyz' 180)) {
        throw 'worker 未就绪，见 target/bench-env/logs/worker.err.log'
    }
}

Write-Host 'P4 隔离栈就绪：Java A=18080 B=18081 worker=19100 mock=19090'
Write-Host "日志目录：$logDir"
