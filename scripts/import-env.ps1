param([string]$Path = (Join-Path (Split-Path -Parent $PSScriptRoot) '.env'))

$allowed = @('DB_URL', 'DB_USER', 'DB_PASSWORD', 'REDIS_HOST', 'REDIS_PORT', 'REDIS_PASSWORD', 'RABBITMQ_HOST', 'RABBITMQ_PORT', 'RABBITMQ_USER', 'RABBITMQ_PASSWORD', 'REVIEW_RULE_VERSION', 'REVIEW_MAX_ATTEMPTS', 'REVIEW_LEASE_SECONDS', 'REVIEW_GLOBAL_CONCURRENCY', 'REVIEW_PER_VIDEO_CONCURRENCY', 'ANALYSIS_VERSION', 'INFERENCE_URL', 'FFMPEG_PATH', 'EVIDENCE_RETENTION_DAYS', 'AGENT_VERSION', 'AGENT_MODEL_URL', 'AGENT_MODEL_NAME', 'AGENT_API_KEY', 'AGENT_BATCH_SIZE', 'AGENT_MAX_CANDIDATES', 'SESSION_COOKIE_SECURE', 'BOOTSTRAP_ADMIN_USERNAME', 'BOOTSTRAP_ADMIN_PASSWORD', 'LOCAL_ADMIN_PASSWORD', 'MINIO_ENDPOINT', 'MINIO_BUCKET', 'MINIO_ACCESS_KEY', 'MINIO_SECRET_KEY', 'MINIO_CORS_ORIGIN', 'VIDEO_MAX_SIZE_BYTES', 'VIDEO_PART_SIZE_BYTES', 'VIDEO_FAILED_RETENTION_HOURS', 'FFPROBE_PATH')
if (-not (Test-Path -LiteralPath $Path)) { throw "Missing local configuration file: $Path" }
foreach ($line in [System.IO.File]::ReadAllLines((Resolve-Path -LiteralPath $Path).Path)) {
    $trimmed = $line.Trim()
    if ($trimmed.Length -eq 0 -or $trimmed.StartsWith('#')) { continue }
    $separator = $line.IndexOf('=')
    if ($separator -lt 1) { throw "Invalid .env line (expected KEY=VALUE)" }
    $name = $line.Substring(0, $separator).Trim()
    if ($name -in @('MYSQL_ROOT_PASSWORD', 'MINIO_IMAGE')) { continue }
    if ($name -notin $allowed) { throw "Unknown environment variable in .env: $name" }
    [System.Environment]::SetEnvironmentVariable($name, $line.Substring($separator + 1), 'Process')
}
Write-Output 'Local configuration loaded for this PowerShell session.'
