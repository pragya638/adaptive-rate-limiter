[CmdletBinding()]
param(
    [string]$FrontendPort = "",
    [string]$TargetUrl = "http://127.0.0.1:9090/ping",
    [string]$TargetName = "Local demo upstream (loopback)",
    [int]$LimitMaxRequests = 30,
    [int]$LimitWindowSeconds = 30,
    [int]$LimitBurstCapacity = 30,
    [string]$ClientId = "",
    [string]$ApiKey = "",
    [string]$ManagementKey = "",
    [string]$ManagementKeyHeader = "X-Management-Key",
    [int]$IntervalMs = 900,
    [int]$BurstEverySeconds = 40,
    [int]$BurstSize = 12,
    [int]$FloodEverySeconds = 150,
    [int]$FloodSize = 40,
    [int]$DurationSeconds = 0,
    [string]$PidFile = "",
    [switch]$Quiet,
    [switch]$ResetTarget
)

$ErrorActionPreference = "Stop"

function Get-DotEnvValue([string]$name) {
    if (-not (Test-Path -LiteralPath ".env")) { return $null }
    foreach ($line in Get-Content -LiteralPath ".env") {
        if ($line -match "^\s*$([regex]::Escape($name))\s*=\s*(.*)$") {
            $value = $Matches[1].Trim()
            if ($value.Length -ge 2 -and
                    (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                     ($value.StartsWith("'") -and $value.EndsWith("'")))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            return $value
        }
    }
    return $null
}

if ([string]::IsNullOrWhiteSpace($FrontendPort)) { $FrontendPort = Get-DotEnvValue "FRONTEND_PORT" }
if ([string]::IsNullOrWhiteSpace($FrontendPort)) { $FrontendPort = "18083" }
if ([string]::IsNullOrWhiteSpace($ClientId)) { $ClientId = Get-DotEnvValue "SMOKE_CLIENT_ID" }
if ([string]::IsNullOrWhiteSpace($ClientId)) { $ClientId = "smoke" }
if ([string]::IsNullOrWhiteSpace($ApiKey)) { $ApiKey = Get-DotEnvValue "SMOKE_API_KEY" }
if ([string]::IsNullOrWhiteSpace($ManagementKey)) { $ManagementKey = Get-DotEnvValue "MANAGEMENT_API_KEY" }
if ([string]::IsNullOrWhiteSpace($PidFile)) { $PidFile = Join-Path (Get-Location) ".live-traffic.pid" }

$base = "http://127.0.0.1:$FrontendPort"
$mgmtHeaders = @{}
if (-not [string]::IsNullOrWhiteSpace($ManagementKey)) {
    $mgmtHeaders[$ManagementKeyHeader] = $ManagementKey
}

if ([string]::IsNullOrWhiteSpace($ApiKey)) {
    Write-Error "A client API key is required. Set SMOKE_API_KEY in .env or pass -ApiKey."
    exit 2
}

function Get-HeaderValue($headers, [string]$name) {
    if ($null -eq $headers) { return $null }
    foreach ($key in $headers.Keys) {
        if ($key -ieq $name) {
            $value = $headers[$key]
            if ($value -is [array]) { return [string]$value[0] }
            return [string]$value
        }
    }
    return $null
}

function Ensure-Target {
    try {
        $list = Invoke-RestMethod -Uri "$base/api/apis" -Method Get -Headers $mgmtHeaders -TimeoutSec 10
    } catch {
        Write-Error "Could not reach the management API at $base/api/apis. Is the Docker stack up? ($($_.Exception.Message))"
        exit 1
    }

    $existing = @($list) | Where-Object { $_.name -eq $TargetName } | Select-Object -First 1
    if ($existing -and -not $ResetTarget) { return $existing }

    $payload = @{
        name = $TargetName
        method = "GET"
        url = $TargetUrl
        headers = @{}
        queryParams = @{}
        body = $null
        limit = @{
            algorithm = "FIXED_WINDOW"
            maxRequests = $LimitMaxRequests
            windowSeconds = $LimitWindowSeconds
            burstCapacity = $LimitBurstCapacity
        }
    } | ConvertTo-Json -Depth 6

    if ($existing -and $ResetTarget) {
        return Invoke-RestMethod -Uri "$base/api/apis/$($existing.id)" -Method Put -ContentType "application/json" -Body $payload -Headers $mgmtHeaders -TimeoutSec 10
    }
    return Invoke-RestMethod -Uri "$base/api/apis" -Method Post -ContentType "application/json" -Body $payload -Headers $mgmtHeaders -TimeoutSec 10
}

function Invoke-GatewayRequest([string]$label) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $status = 0
    $headers = @{}
    try {
        $resp = Invoke-WebRequest -Uri $script:gatewayUrl -Method Get -UseBasicParsing -TimeoutSec 15 -Headers @{
            "X-Client-Id" = $ClientId
            "X-API-Key" = $ApiKey
        }
        $status = [int]$resp.StatusCode
        foreach ($k in $resp.Headers.Keys) { $headers[$k] = [string]$resp.Headers[$k] }
    } catch {
        $resp = $_.Exception.Response
        if ($resp) {
            try { $status = [int]$resp.StatusCode } catch { $status = 0 }
            try { foreach ($k in $resp.Headers.Keys) { $headers[$k] = [string]$resp.Headers[$k] } } catch { }
        }
    }
    $sw.Stop()

    $s = $script:stats
    $s.Total++
    if ($status -ge 200 -and $status -lt 300) { $s.Allowed++ }
    elseif ($status -eq 429) { $s.Rejected++ }
    else { $s.Failed++ }
    $s.LatencySum += $sw.Elapsed.TotalMilliseconds

    $remaining = Get-HeaderValue $headers "X-RateLimit-Remaining"
    $limit = Get-HeaderValue $headers "X-RateLimit-Limit"
    $upstream = Get-HeaderValue $headers "X-Gateway-Upstream-Status"
    $gwLatency = Get-HeaderValue $headers "X-Gateway-Latency-Ms"
    $retryAfter = Get-HeaderValue $headers "Retry-After"

    if (-not $Quiet) {
        $color = "Gray"
        if ($status -ge 200 -and $status -lt 300) { $color = "Green" }
        elseif ($status -eq 429) { $color = "Yellow" }
        elseif ($status -eq 0) { $color = "Red" }
        elseif ($status -ge 400) { $color = "Magenta" }

        $parts = @()
        $parts += ("[{0,-5}]" -f $label)
        $parts += ("{0}" -f $status)
        if ($limit) { $parts += ("limit={0}" -f $limit) }
        if ($remaining) { $parts += ("remaining={0}" -f $remaining) }
        if ($upstream) { $parts += ("upstream={0}" -f $upstream) }
        if ($retryAfter) { $parts += ("retryAfter={0}s" -f $retryAfter) }
        $parts += ("lat={0:N0}ms" -f $sw.Elapsed.TotalMilliseconds)
        Write-Host ((Get-Date).ToString("HH:mm:ss") + "  " + ($parts -join "  ")) -ForegroundColor $color
    }

    return [pscustomobject]@{ Status = $status; Headers = $headers; RetryAfter = $retryAfter }
}

$target = Ensure-Target
$script:gatewayUrl = "$base/gateway/$($target.id)"
$script:stats = [pscustomobject]@{
    Total = 0; Allowed = 0; Rejected = 0; Failed = 0; LatencySum = 0.0
}

$existingPid = $null
if (Test-Path -LiteralPath $PidFile) {
    $existingPid = (Get-Content -LiteralPath $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
}
if ($existingPid -and ($existingPid -as [int]) -and (Get-Process -Id ([int]$existingPid) -ErrorAction SilentlyContinue)) {
    Write-Host "Another live-traffic run appears active (PID $existingPid via $PidFile)." -ForegroundColor Yellow
    Write-Host "Stop it first or pass -PidFile with a different path." -ForegroundColor Yellow
    exit 1
}
Set-Content -LiteralPath $PidFile -Value $PID -Encoding ascii

Write-Host "Live traffic generator" -ForegroundColor Cyan
Write-Host ("  gateway      : {0}" -f $script:gatewayUrl)
Write-Host ("  upstream     : {0}" -f $target.url)
Write-Host ("  target       : #{0} {1}  {2}({3}/{4}s)" -f $target.id, $target.name, $target.limit.algorithm, $target.limit.maxRequests, $target.limit.windowSeconds)
Write-Host ("  client       : {0}" -f $ClientId)
Write-Host ("  cadence      : {0}ms baseline, burst {1}x every {2}s, flood {3}x every {4}s" -f $IntervalMs, $BurstSize, $BurstEverySeconds, $FloodSize, $FloodEverySeconds)
Write-Host ("  dashboard    : {0}" -f $base)
Write-Host "  Ctrl+C to stop." -ForegroundColor DarkGray
Write-Host ""

$script:running = $true
$cancelHandler = $null
try {
    $cancelHandler = [ConsoleCancelEventHandler] {
        param($sender, $e)
        $e.Cancel = $true
        $script:running = $false
    }
    [Console]::add_CancelKeyPress($cancelHandler)
} catch { }

$startedAt = Get-Date
$deadline = $null
if ($DurationSeconds -gt 0) { $deadline = $startedAt.AddSeconds($DurationSeconds) }
$lastBurst = Get-Date
$lastFlood = Get-Date

try {
    while ($script:running) {
        if ($deadline -and (Get-Date) -ge $deadline) { break }

        $result = Invoke-GatewayRequest "base"
        if ($result.Status -eq 429 -and $result.RetryAfter) {
            $wait = 0
            if ([int]::TryParse(($result.RetryAfter -split "\.")[0], [ref]$wait)) {
                if ($wait -gt 2) { $wait = 2 }
                if ($wait -gt 0) { Start-Sleep -Seconds $wait }
            }
        }

        if ($BurstEverySeconds -gt 0 -and ((Get-Date) - $lastBurst).TotalSeconds -ge $BurstEverySeconds) {
            $lastBurst = Get-Date
            if (-not $Quiet) { Write-Host ("  -- burst: {0} rapid requests --" -f $BurstSize) -ForegroundColor DarkCyan }
            for ($i = 0; $i -lt $BurstSize; $i++) {
                if ($deadline -and (Get-Date) -ge $deadline) { break }
                [void](Invoke-GatewayRequest "burst")
            }
        }

        if ($FloodEverySeconds -gt 0 -and ((Get-Date) - $lastFlood).TotalSeconds -ge $FloodEverySeconds) {
            $lastFlood = Get-Date
            Write-Host ("  -- flood/incident: {0} rapid requests --" -f $FloodSize) -ForegroundColor Red
            for ($i = 0; $i -lt $FloodSize; $i++) {
                if ($deadline -and (Get-Date) -ge $deadline) { break }
                [void](Invoke-GatewayRequest "flood")
            }
        }

        if ($deadline -and (Get-Date) -ge $deadline) { break }
        Start-Sleep -Milliseconds $IntervalMs
    }
} finally {
    if ($cancelHandler) { try { [Console]::remove_CancelKeyPress($cancelHandler) } catch { } }
    if (Test-Path -LiteralPath $PidFile) { Remove-Item -LiteralPath $PidFile -ErrorAction SilentlyContinue }

    $s = $script:stats
    $elapsed = ((Get-Date) - $startedAt).TotalSeconds
    $avgLatency = if ($s.Total -gt 0) { $s.LatencySum / $s.Total } else { 0 }
    $rps = if ($elapsed -gt 0) { $s.Total / $elapsed } else { 0 }
    $rejectionRate = if ($s.Total -gt 0) { 100.0 * $s.Rejected / $s.Total } else { 0 }
    Write-Host ""
    Write-Host "Live traffic summary" -ForegroundColor Cyan
    Write-Host ("  duration     : {0:N1}s" -f $elapsed)
    Write-Host ("  requests     : {0}  ({1:N2}/s)" -f $s.Total, $rps)
    Write-Host ("  allowed 2xx  : {0}" -f $s.Allowed) -ForegroundColor Green
    Write-Host ("  rejected 429 : {0}  ({1:N1}%)" -f $s.Rejected, $rejectionRate) -ForegroundColor Yellow
    Write-Host ("  other/errors : {0}" -f $s.Failed)
    Write-Host ("  avg latency  : {0:N0}ms" -f $avgLatency)
}
