param(
    [ValidateSet('up', 'down', 'status', 'logs')]
    [string]$Action = 'up'
)

$ErrorActionPreference = 'Stop'
Remove-Item Env:SPEC_AGENT_TAVILY_API_KEY -ErrorAction SilentlyContinue
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..')).Path
$bench = Join-Path $root 'target\p5-bench-env'
$logDir = Join-Path $bench 'logs'
New-Item -ItemType Directory -Force -Path $bench, $logDir | Out-Null

$envFile = Join-Path $bench 'p5.env'
if (-not (Test-Path $envFile)) {
    Push-Location (Join-Path $root 'ai-collab-ai-worker')
    try { uv run python (Join-Path $PSScriptRoot 'p5_env.py') | Out-Null }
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
            $_.CommandLine -match 'p5_mock_llm' -or
            ($_.Name -eq 'python.exe' -and $_.CommandLine -match 'run_worker_selector') -or
            $_.CommandLine -match 'com\.shitulelv\.aicollab\.AiCollabBackendApplication' -or
            ($_.CommandLine -match 'ai-collab-backend' -and $_.Name -match 'java|mvn|cmd')) } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

switch ($Action) {
    'down' {
        Stop-StackProcesses
        docker rm -f p5-postgres p5-redis p5-minio 2>$null | Out-Null
        Write-Host 'P5 隔离栈已停止'
        return
    }
    'status' {
        docker ps --filter 'name=p5-' --format '{{.Names}}\t{{.Status}}\t{{.Ports}}'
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
docker rm -f p5-postgres p5-redis p5-minio 2>$null | Out-Null
docker run -d --name p5-postgres `
    -e POSTGRES_PASSWORD=$($cfg['POSTGRES_PASSWORD']) -e POSTGRES_DB=ai_collab `
    -p 26432:5432 pgvector/pgvector:pg17 | Out-Null
docker run -d --name p5-redis `
    -p 26439:6379 redis:7-alpine redis-server --requirepass $($cfg['REDIS_PASSWORD']) | Out-Null
docker run -d --name p5-minio `
    -e MINIO_ROOT_USER=$($cfg['MINIO_ROOT_USER']) -e MINIO_ROOT_PASSWORD=$($cfg['MINIO_ROOT_PASSWORD']) `
    -p 29200:9000 -p 29201:9001 `
    cgr.dev/chainguard/minio:latest server /data | Out-Null

$deadline = (Get-Date).AddSeconds(120)
do {
    Start-Sleep -Seconds 1
    $pg = docker inspect -f '{{.State.Running}}' p5-postgres 2>$null
    $rd = docker inspect -f '{{.State.Running}}' p5-redis 2>$null
    $mn = docker inspect -f '{{.State.Running}}' p5-minio 2>$null
} until (($pg -eq 'true' -and $rd -eq 'true' -and $mn -eq 'true') -or (Get-Date) -gt $deadline)
if ($pg -ne 'true' -or $rd -ne 'true' -or $mn -ne 'true') { throw 'P5 基础设施未就绪' }
Start-Sleep -Seconds 2

docker cp (Join-Path $root 'ai-collab-deploy\postgres\db-init.sql') p5-postgres:/tmp/db-init.sql | Out-Null
docker exec -e APP_DB_PASSWORD=$($cfg['APP_DB_PASSWORD']) `
    -e AI_WORKER_DB_PASSWORD=$($cfg['AI_WORKER_DB_PASSWORD']) `
    p5-postgres psql -U postgres -d ai_collab -v ON_ERROR_STOP=1 -f /tmp/db-init.sql
if ($LASTEXITCODE -ne 0) { throw 'db-init 失败' }

$workerPython = Join-Path $root 'ai-collab-ai-worker\.venv\Scripts\python.exe'
$mockPython = if (Test-Path $workerPython) { $workerPython } else { 'python' }
Start-Background -Name 'mock-llm' -File $mockPython `
    -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
    -Arguments @((Join-Path $PSScriptRoot 'run_mock.py')) `
    -Environment @{ P5_MOCK_PORT = '19092'; P5_MOCK_DELAY_MS = '150' } | Out-Null
if (-not (Wait-Http 'http://127.0.0.1:19092/healthz' 60)) {
    throw 'mock LLM 未就绪，见 target/p5-bench-env/logs/mock-llm.err.log'
}

$internalEnv = @{
    INTERNAL_AI_ED25519_PRIVATE_KEY = $cfg['INTERNAL_AI_ED25519_PRIVATE_KEY']
    INTERNAL_AI_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    INTERNAL_AI_ED25519_KID = $cfg['INTERNAL_AI_ED25519_KID']
    SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:26432/ai_collab'
    SPRING_DATASOURCE_USERNAME = 'ai_collab_app'
    SPRING_DATASOURCE_PASSWORD = $cfg['APP_DB_PASSWORD']
    SPRING_DATA_REDIS_HOST = '127.0.0.1'
    SPRING_DATA_REDIS_PORT = '26439'
    SPRING_DATA_REDIS_PASSWORD = $cfg['REDIS_PASSWORD']
    STORAGE_MINIO_ENDPOINT = 'http://127.0.0.1:29200'
    STORAGE_MINIO_ACCESS_KEY = $cfg['MINIO_ROOT_USER']
    STORAGE_MINIO_SECRET_KEY = $cfg['MINIO_ROOT_PASSWORD']
    SECURITY_JWT_SECRET = $cfg['JWT_SECRET']
    MODEL_CONFIG_MASTER_KEY = $cfg['MODEL_CONFIG_MASTER_KEY']
    AI_OUTBOUND_LOCAL_ALLOWED_TARGETS = '127.0.0.1:19092,127.0.0.1:11434'
    KNOWLEDGE_SEARCH_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    AI_INDEX_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    QUERY_PLAN_WORKER_BASE_URL = 'http://127.0.0.1:19102'
    PLANNING_ENABLED = 'true'
    PLANNING_DISPATCH_LEASE_DURATION = 'PT30S'
    PLANNING_DISPATCH_QUEUED_STALE_AFTER = '5s'
    PLANNING_DISPATCH_COMPENSATION_INTERVAL = '5s'
    PLANNING_DISPATCH_COMPENSATION_INITIAL_DELAY = '1s'
    PLANNING_DISPATCH_MAX_RECOVERIES = '5'
    SERVER_PORT = '18082'
    MANAGEMENT_SERVER_PORT = '18092'
    AGENT_ENABLED = 'true'
    DOCUMENT_MQ_ENABLED = 'false'
    MQ_ENABLED = 'false'
    DEMO_OWNER_USERNAME = 'p5admin'
    DEMO_OWNER_PASSWORD = $cfg['P5_ADMIN_PASSWORD']
}
$javaArgs = @(
    '-B', '-ntp', 'spring-boot:run',
    "-Dspring-boot.run.profiles=local"
)
Start-Background -Name 'java-a' -File '.\mvnw.cmd' `
    -WorkDir (Join-Path $root 'ai-collab-backend') -Arguments $javaArgs `
    -Environment $internalEnv | Out-Null
if (-not (Wait-Http 'http://127.0.0.1:18092/actuator/health' 300)) {
    throw 'Java 未就绪，见 target/p5-bench-env/logs/java-a.err.log'
}
Start-Sleep -Seconds 2
$dbVersion = (@(docker exec p5-postgres psql -U postgres -d ai_collab -At -c `
    "select version from flyway_schema_history order by installed_rank desc limit 1;") -join "`n").Trim()
$javaLog = Get-Content (Join-Path $logDir 'java-a.out.log') -Raw
if ($dbVersion -ne '109' -or $javaLog -notmatch 'jdbc:postgresql://127\.0\.0\.1:26432/ai_collab') {
    Stop-StackProcesses
    throw "JDBC 目标核对失败：flyway=$dbVersion；拒绝在该库上继续验收"
}

Start-Background -Name 'worker' -File $workerPython `
    -WorkDir (Join-Path $root 'ai-collab-ai-worker') `
    -Arguments @('run_worker_selector.py') `
    -Environment @{
        REDIS_URL = "redis://:$($cfg['REDIS_PASSWORD'])@127.0.0.1:26439/0"
        JAVA_INTERNAL_BASE_URL = 'http://127.0.0.1:18082'
        AI_INDEX_DATABASE_URL = "postgresql://ai_worker:$($cfg['AI_WORKER_DB_PASSWORD'])@127.0.0.1:26432/ai_collab"
        AI_TASK_CONCURRENCY = '2'
        AI_WORKER_HOST = '127.0.0.1'
        AI_WORKER_PORT = '19102'
        AI_WORKER_PLANNING_JOB_DEADLINE_MS = '120000'
        PYTHONUTF8 = '1'
        PYTHONIOENCODING = 'utf-8'
        AI_WORKER_ED25519_PUBLIC_KEYS = $cfg['INTERNAL_AI_ED25519_PUBLIC_KEYS']
    } | Out-Null
if (-not (Wait-Http 'http://127.0.0.1:19102/readyz' 180)) {
    throw 'worker 未就绪，见 target/p5-bench-env/logs/worker.err.log'
}

Write-Host 'P5 隔离栈就绪：Java=18082 worker=19102 mock=19092 PG=26432 Redis=26439'
Write-Host "日志目录：$logDir"
