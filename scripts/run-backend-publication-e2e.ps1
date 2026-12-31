param([switch]$AgentWorkerResume)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$testName = if ($AgentWorkerResume) { 'BackendAgentWorkerResumeIT' } else { 'BackendPublicationE2EIT' }
$runName = 'vc-isolated-it-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$secret = 'E2e-' + [guid]::NewGuid().ToString('N')
$containers = [System.Collections.Generic.List[string]]::new()
$savedEnvironment = @{}

function Start-TestContainer {
    param([string]$Service, [int]$Port, [string[]]$Options,
        [string]$Image, [string[]]$Command = @())
    $name = "$runName-$Service"
    $id = & docker run -d --name $name -p "127.0.0.1::$Port" @Options $Image @Command
    if ($LASTEXITCODE -ne 0) { throw "Could not start isolated $Service container" }
    $containers.Add($id.Trim())
    $mapping = & docker port $id.Trim() "$Port/tcp"
    if ($LASTEXITCODE -ne 0 -or $mapping -notmatch '^127\.0\.0\.1:(\d+)$') {
        throw "Could not resolve isolated $Service port"
    }
    return [int]$Matches[1]
}

function Wait-TestService {
    param([string]$Service, [scriptblock]$Ready)
    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt 120) {
        if (& $Ready) { return }
        Start-Sleep -Seconds 1
    }
    throw "Isolated $Service did not become ready"
}

$maven = Get-Command mvn.cmd -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty Source
if (-not $maven) {
    $maven = Get-ChildItem -LiteralPath "$env:USERPROFILE\.m2\wrapper\dists" `
        -Recurse -Filter mvn.cmd -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $maven) { throw 'Maven not found' }


try {
    $mysql = Start-TestContainer 'mysql' 3306 @(
        '-e', 'MYSQL_DATABASE=videocheak_e2e', '-e', 'MYSQL_USER=videocheak',
        '-e', "MYSQL_PASSWORD=$secret", '-e', 'MYSQL_RANDOM_ROOT_PASSWORD=yes'
    ) 'mysql:8.4'
    Wait-TestService 'MySQL' {
        $ErrorActionPreference = 'Continue'
        & docker exec -e "MYSQL_PWD=$secret" "$runName-mysql" mysql --protocol=TCP '--host=127.0.0.1' --user=videocheak videocheak_e2e -e 'SELECT 1' *> $null
        $LASTEXITCODE -eq 0
    }
    $redis = Start-TestContainer 'redis' 6379 @() 'redis:7.4' @(
        'redis-server', '--requirepass', $secret
    )
    $rabbit = Start-TestContainer 'rabbit' 5672 @(
        '-e', 'RABBITMQ_DEFAULT_USER=videocheak', '-e', "RABBITMQ_DEFAULT_PASS=$secret"
    ) 'rabbitmq:4-management'
    $minio = Start-TestContainer 'minio' 9000 @(
        '-e', 'MINIO_ROOT_USER=videocheak', '-e', "MINIO_ROOT_PASSWORD=$secret"
    ) 'ghcr.io/projekt-manager-org/minio:RELEASE.2025-09-07T16-13-09Z' @(
        'server', '/data'
    )

    Wait-TestService 'Redis' {
        $ErrorActionPreference = 'Continue'
        & docker exec -e "REDISCLI_AUTH=$secret" "$runName-redis" redis-cli ping *> $null
        $LASTEXITCODE -eq 0
    }
    Wait-TestService 'RabbitMQ' {
        $client = [Net.Sockets.TcpClient]::new()
        try {
            $client.Connect('127.0.0.1', $rabbit)
            $true
        } catch {
            $false
        } finally {
            $client.Dispose()
        }
    }
    Wait-TestService 'MinIO' {
        try {
            $response = Invoke-WebRequest -UseBasicParsing -TimeoutSec 3 -Uri "http://127.0.0.1:$minio/minio/health/ready"
            $response.StatusCode -eq 200
        } catch {
            $false
        }
    }

    $testEnvironment = @{
        VC_PUBLICATION_E2E = '0'
        VC_AGENT_WORKER_RESUME_IT = '0'
        DB_URL = "jdbc:mysql://127.0.0.1:$mysql/videocheak_e2e?allowPublicKeyRetrieval=true&sslMode=DISABLED&serverTimezone=UTC"
        DB_USER = 'videocheak'
        DB_PASSWORD = $secret
        REDIS_HOST = '127.0.0.1'
        REDIS_PORT = "$redis"
        REDIS_PASSWORD = $secret
        RABBITMQ_HOST = '127.0.0.1'
        RABBITMQ_PORT = "$rabbit"
        RABBITMQ_USER = 'videocheak'
        RABBITMQ_PASSWORD = $secret
        MINIO_ENDPOINT = "http://127.0.0.1:$minio"
        MINIO_BUCKET = 'videocheak-e2e'
        MINIO_ACCESS_KEY = 'videocheak'
        MINIO_SECRET_KEY = $secret
        VIDEO_PART_SIZE_BYTES = '5242880'
        BOOTSTRAP_ADMIN_USERNAME = 'e2e_admin'
        BOOTSTRAP_ADMIN_PASSWORD = $secret
    }
    if ($AgentWorkerResume) {
        $testEnvironment.VC_AGENT_WORKER_RESUME_IT = '1'
    } else {
        $testEnvironment.VC_PUBLICATION_E2E = '1'
        $testEnvironment.FFMPEG_PATH = (Get-Command ffmpeg -ErrorAction Stop).Source
        $testEnvironment.FFPROBE_PATH = (Get-Command ffprobe -ErrorAction Stop).Source
    }
    foreach ($name in $testEnvironment.Keys) {
        $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $testEnvironment[$name], 'Process')
    }

    Write-Host "Running $testName in $runName"
    & $maven "-Dmaven.repo.local=$(Join-Path $root '.m2')" -f (Join-Path $root 'server/pom.xml') `
        "-Dtest=$testName" test
    if ($LASTEXITCODE -ne 0) { throw "$testName failed" }
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
    $cleanupFailed = $false
    foreach ($id in $containers) {
        & docker rm -fv $id | Out-Null
        if ($LASTEXITCODE -ne 0) {
            $cleanupFailed = $true
            Write-Warning "Could not remove test container $id"
        }
    }
    if ($cleanupFailed) { throw "Could not clean up all containers for $runName" }
}
