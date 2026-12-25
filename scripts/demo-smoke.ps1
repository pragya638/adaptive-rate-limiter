#requires -Version 5.1
<#
.SYNOPSIS
  End-to-end local demo smoke test for the adaptive rate limiter.

.DESCRIPTION
  Starts the disposable Redis container (unless reused), the FastAPI ML service
  (unless reused), the local demo upstream (unless reused), the Spring Boot
  backend (gateway adaptive + ML enabled, demo targets seeded), and the
  independent traffic clients. It then captures the real gateway telemetry and
  adaptive status to ./demo-output for inspection.

  Everything runs on loopback. No third-party hosts are contacted. All started
  processes and the Redis container are stopped in the finally block.

.PARAMETER DurationSeconds
  How long the demo traffic clients run (default 25s).

.PARAMETER ObservationSeconds
  Observation interval used by both the EWMA controller and gateway ML evaluator
  (default 10s). Two or more windows complete during a 25s run.

.PARAMETER BackendPort
  Port for the backend under test (default 8080). Use a free port to run
  alongside an already running backend.

.PARAMETER SkipRedis
  Use the in-memory limiter store instead of Redis.

.PARAMETER UseExistingRedis
  Reuse a Redis already listening on localhost:6379 instead of starting one.
#>
[CmdletBinding()]
param(
    [int]$DurationSeconds = 25,
    [int]$ObservationSeconds = 10,
    [int]$BackendPort = 8080,
    [string]$MlUrl = "http://127.0.0.1:8000",
    [string]$RedisKeyPrefix = "rl-smoke",
    [switch]$SkipRedis,
    [switch]$UseExistingRedis,
    [switch]$SkipStartMl,
    [switch]$SkipStartUpstream
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root "demo-output"
New-Item -ItemType Directory -Force -Path $out | Out-Null
$gateway = "http://127.0.0.1:$BackendPort"

function Wait-Http {
    param([string]$Url, [int]$TimeoutSeconds, [string]$Name)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $Url -TimeoutSec 3
            if ($response.StatusCode -ge 200 -and $response.StatusCode -lt 500) {
                Write-Host "[smoke] $Name is ready ($Url)"
                return
            }
        } catch {
            Start-Sleep -Milliseconds 800
        }
    }
    throw "$Name did not become ready at $Url within $TimeoutSeconds seconds"
}

function Test-PortFree {
    param([int]$Port)
    try {
        $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
        return (-not $conn)
    } catch {
        return $true
    }
}

if (-not (Test-PortFree -Port $BackendPort)) {
    throw "Backend port $BackendPort is already in use. Pass -BackendPort <free port>."
}
if (-not $SkipStartMl -and -not (Test-PortFree -Port 8000)) {
    throw "Port 8000 is in use. Pass -SkipStartMl to reuse the running ML service."
}
if (-not $SkipStartUpstream -and -not (Test-PortFree -Port 9090)) {
    throw "Port 9090 is in use. Pass -SkipStartUpstream to reuse the running stub."
}

$processes = @()
$redisName = "arl-demo-redis-$([guid]::NewGuid().ToString('N').Substring(0, 8))"

try {
    if ($SkipRedis) {
        $env:RATE_LIMIT_STORE = "memory"
        Write-Host "[smoke] using in-memory limiter store"
    } elseif ($UseExistingRedis) {
        $env:RATE_LIMIT_STORE = "redis"
        Write-Host "[smoke] reusing existing Redis on localhost:6379"
    } else {
        Write-Host "[smoke] starting disposable Redis container $redisName"
        docker run --rm -d --name $redisName -p 6379:6379 redis:7-alpine | Out-Null
        Start-Sleep -Seconds 2
        $env:RATE_LIMIT_STORE = "redis"
    }
    $env:RATE_LIMIT_REDIS_KEY_PREFIX = $RedisKeyPrefix

    if (-not $SkipStartMl) {
        $mlExe = Join-Path $root "ml-service\.venv\Scripts\uvicorn.exe"
        if (-not (Test-Path -LiteralPath $mlExe)) {
            throw "ML virtualenv not found at $mlExe. Create it per ml-service/README.md."
        }
        $ml = Start-Process -FilePath $mlExe `
            -ArgumentList "app.main:app", "--host", "127.0.0.1", "--port", "8000" `
            -WorkingDirectory (Join-Path $root "ml-service") `
            -RedirectStandardOutput (Join-Path $out "ml.out.log") `
            -RedirectStandardError (Join-Path $out "ml.err.log") `
            -PassThru -WindowStyle Hidden
        $processes += $ml
    }

    if (-not $SkipStartUpstream) {
        $upstream = Start-Process -FilePath "node" `
            -ArgumentList (Join-Path $root "scripts\demo-upstream.js") `
            -WorkingDirectory $root `
            -RedirectStandardOutput (Join-Path $out "upstream.out.log") `
            -RedirectStandardError (Join-Path $out "upstream.err.log") `
            -PassThru -WindowStyle Hidden
        $processes += $upstream
    }

    $env:SERVER_PORT = "$BackendPort"
    $env:DB_URL = "jdbc:h2:file:./data/ratelimiter-smoke-$BackendPort;DB_CLOSE_ON_EXIT=FALSE"
    $env:GATEWAY_ADAPTIVE_ENABLED = "true"
    $env:GATEWAY_ADAPTIVE_ML_ENABLED = "true"
    $env:GATEWAY_ADAPTIVE_OBSERVATION_INTERVAL = "${ObservationSeconds}s"
    $env:GATEWAY_ADAPTIVE_COOLDOWN = "5s"
    $env:DEMO_SEED_TARGETS = "true"
    $env:ALLOW_LOCAL_STUB = "true"
    $env:MONITORING_OBSERVATION_INTERVAL = "${ObservationSeconds}s"

    Write-Host "[smoke] starting backend on port $BackendPort (gateway adaptive + ML enabled)"
    $backend = Start-Process -FilePath "cmd.exe" `
        -ArgumentList "/c", ".\mvnw.cmd -q spring-boot:run" `
        -WorkingDirectory $root `
        -RedirectStandardOutput (Join-Path $out "backend.out.log") `
        -RedirectStandardError (Join-Path $out "backend.err.log") `
        -PassThru -WindowStyle Hidden
    $processes += $backend

    Wait-Http -Url "$gateway/api/health" -TimeoutSeconds 240 -Name "backend"
    Wait-Http -Url "$MlUrl/health" -TimeoutSeconds 60 -Name "ml"

    Start-Sleep -Seconds 3
    $targets = Invoke-RestMethod -Uri "$gateway/api/apis" -TimeoutSec 10
    if (-not $targets -or $targets.Count -eq 0) {
        throw "No demo targets were seeded. Check backend logs in $out."
    }
    $target = $targets | Where-Object { $_.name -eq "E-commerce Storefront" } | Select-Object -First 1
    if (-not $target) { $target = $targets | Select-Object -First 1 }
    Write-Host "[smoke] seeded targets: $($targets.Count); primary target id=$($target.id)"

    $env:GATEWAY_URL = $gateway
    $env:DURATION_SECONDS = "$DurationSeconds"
    Write-Host "[smoke] running demo traffic clients for ${DurationSeconds}s"
    $traffic = Start-Process -FilePath "node" `
        -ArgumentList (Join-Path $root "traffic-clients\orchestrate.js") `
        -WorkingDirectory (Join-Path $root "traffic-clients") `
        -RedirectStandardOutput (Join-Path $out "traffic.out.log") `
        -RedirectStandardError (Join-Path $out "traffic.err.log") `
        -PassThru -Wait -WindowStyle Hidden

    Write-Host "[smoke] waiting one observation window for ML evaluation"
    Start-Sleep -Seconds ($ObservationSeconds + 3)

    $telemetry = Invoke-RestMethod -Uri "$gateway/api/gateway/telemetry" -TimeoutSec 10
    $requests = Invoke-RestMethod -Uri "$gateway/api/gateway/requests?page=0&size=25" -TimeoutSec 10
    $gatewayAdaptive = Invoke-RestMethod -Uri "$gateway/api/gateway/adaptive" -TimeoutSec 10
    $metrics = Invoke-RestMethod -Uri "$gateway/api/metrics" -TimeoutSec 10
    $adaptive = Invoke-RestMethod -Uri "$gateway/api/adaptive/status" -TimeoutSec 10

    $telemetry | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out "gateway-telemetry.json")
    $requests | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out "gateway-requests.json")
    $gatewayAdaptive | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out "gateway-adaptive.json")
    $metrics | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out "traffic-metrics.json")
    $adaptive | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out "adaptive-status.json")

    Write-Host ""
    Write-Host "===== Gateway telemetry ====="
    Write-Host ("requests={0} allowed={1} rejected={2} errors={3} anomalyEvents={4} currentRps={5}" -f `
        $telemetry.totalRequests, $telemetry.allowedRequests, $telemetry.rejectedRequests, `
        $telemetry.errorRequests, $telemetry.anomalyEvents, $telemetry.currentRequestsPerSecond)
    Write-Host "clients:"
    foreach ($source in $telemetry.sources) {
        Write-Host ("  {0} [{1}] requests={2} allowed={3} rejected={4} errors={5}" -f `
            $source.clientId, $source.source, $source.requests, $source.allowed, $source.rejected, $source.errors)
    }
    Write-Host ""
    Write-Host "===== Gateway adaptive targets (ML evidence) ====="
    foreach ($t in $gatewayAdaptive.targets) {
        Write-Host ("  target={0} limit={1} rate={2} errorRate={3} anomaly={4} score={5} prediction={6} mlAt={7}" -f `
            $t.targetId, $t.currentLimit, $t.currentRequestRatePerSecond, $t.windowErrorRate, `
            $t.anomaly, $t.anomalyScore, $t.anomalyPrediction, $t.lastAnomalyAt)
    }
    Write-Host ""
    Write-Host "[smoke] artifacts written to $out"
    Write-Host "[smoke] traffic client log: $(Join-Path $out 'traffic.out.log')"
}
finally {
    foreach ($proc in $processes) {
        try {
            & taskkill.exe /PID $proc.Id /T /F 2>$null | Out-Null
        } catch {
            # already exited
        }
    }
    if (-not $SkipRedis -and -not $UseExistingRedis) {
        try { docker rm -f $redisName 2>$null | Out-Null } catch { }
    }
    Write-Host "[smoke] cleanup complete"
}
