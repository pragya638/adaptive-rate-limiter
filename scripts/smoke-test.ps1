[CmdletBinding()]
param(
    [string]$FrontendPort = "",
    [string]$SmokeClientId = "smoke",
    [string]$SmokeApiKey = "",
    [string]$SharedSmokeApiKey = ""
)

$ErrorActionPreference = "Stop"
$results = [System.Collections.Generic.List[string]]::new()
$failed = 0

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

if ([string]::IsNullOrWhiteSpace($FrontendPort)) { $FrontendPort = $env:FRONTEND_PORT }
if ([string]::IsNullOrWhiteSpace($FrontendPort)) { $FrontendPort = Get-DotEnvValue "FRONTEND_PORT" }
if ([string]::IsNullOrWhiteSpace($FrontendPort)) { $FrontendPort = "8080" }
$base = "http://127.0.0.1:$FrontendPort"

function Record([string]$name, [bool]$ok, [string]$detail) {
    $status = if ($ok) { "VERIFIED" } else { "FAILED" }
    if (-not $ok) { $script:failed++ }
    $line = "{0,-9} {1,-52} {2}" -f $status, $name, $detail
    $script:results.Add($line)
    Write-Host $line
}

function Compose-Args([bool]$withScaleProfile) {
    $commandArgs = @("compose")
    if ($withScaleProfile) { $commandArgs += @("--profile", "scale-test") }
    return ,$commandArgs
}

function Wait-Healthy([string]$service, [int]$timeoutSeconds = 300, [bool]$withScaleProfile = $false) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $composeArgs = Compose-Args $withScaleProfile
        $composeArgs += @("ps", "--format", "json")
        $raw = & docker @composeArgs 2>$null
        $items = @()
        foreach ($line in @($raw)) {
            if ([string]::IsNullOrWhiteSpace($line)) { continue }
            try {
                $parsed = $line | ConvertFrom-Json
                if ($parsed -is [array]) { $items += $parsed } else { $items += $parsed }
            } catch {
                continue
            }
        }
        $state = $items | Where-Object { $_.Service -eq $service } | Select-Object -First 1
        if ($state -and (($state.Health -eq "healthy") -or
                ([string]::IsNullOrWhiteSpace($state.Health) -and $state.State -eq "running"))) {
            return $true
        }
        Start-Sleep -Seconds 3
    }
    return $false
}

function As-Long($value, [long]$default = 0) {
    if ($null -eq $value) { return $default }
    try { return [long]$value } catch { return $default }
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

function Get-Status([string]$url, [hashtable]$headers = @{}, [int]$timeoutSeconds = 10) {
    try {
        $response = Invoke-WebRequest -Uri $url -UseBasicParsing -Headers $headers -TimeoutSec $timeoutSeconds
        return @{
            Status = [int]$response.StatusCode
            Body = [string]$response.Content
            Headers = $response.Headers
        }
    } catch {
        $errorResponse = $_.Exception.Response
        if ($errorResponse) {
            $stream = $errorResponse.GetResponseStream()
            $reader = [System.IO.StreamReader]::new($stream)
            $body = $reader.ReadToEnd()
            $reader.Dispose()
            return @{
                Status = [int]$errorResponse.StatusCode
                Body = $body
                Headers = $errorResponse.Headers
            }
        }
        return @{
            Status = 0
            Body = "request failed: $($_.Exception.Message)"
            Headers = @{}
        }
    }
}

function Compose-Exec([string]$service, [string]$url, [string]$clientId, [string]$apiKey,
        [bool]$withScaleProfile = $false) {
    $composeArgs = Compose-Args $withScaleProfile
    $composeArgs += @("exec", "-T", $service, "curl", "-sS", "-o", "/dev/null", "-w", "%{http_code}",
        "-H", "X-Client-Id: $clientId", "-H", "X-API-Key: $apiKey", $url)
    $output = & docker @composeArgs 2>$null
    return (($output | Select-Object -Last 1) -as [string]).Trim()
}

function Compose-Get([string]$service, [string]$url, [bool]$withScaleProfile = $false) {
    $composeArgs = Compose-Args $withScaleProfile
    $composeArgs += @("exec", "-T", $service, "curl", "-sS", $url)
    $output = & docker @composeArgs 2>$null
    return (($output | Out-String).Trim())
}

if (-not (Test-Path -LiteralPath ".env")) {
    Write-Error "Create .env from .env.example first. No secrets are stored in Git."
    exit 2
}

& docker info --format '{{.ServerVersion}}' 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Error "Docker daemon is not running. Container smoke tests are BLOCKED."
    exit 2
}

if ([string]::IsNullOrWhiteSpace($SmokeApiKey)) { $SmokeApiKey = $env:SMOKE_API_KEY }
if ([string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) { $SharedSmokeApiKey = $env:SHARED_SMOKE_API_KEY }
if ([string]::IsNullOrWhiteSpace($SmokeApiKey)) { $SmokeApiKey = Get-DotEnvValue "SMOKE_API_KEY" }
if ([string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) { $SharedSmokeApiKey = Get-DotEnvValue "SHARED_SMOKE_API_KEY" }
if ([string]::IsNullOrWhiteSpace($SmokeApiKey) -or [string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) {
    Write-Error "Provide -SmokeApiKey and -SharedSmokeApiKey (SMOKE_API_KEY / SHARED_SMOKE_API_KEY in .env)."
    exit 2
}

if ($env:SMOKE_SKIP_COMPOSE_UP -eq "1") {
    Write-Host "Using the already-running compose stack..."
    $composeUpExit = 0
} else {
    Write-Host "Starting the private compose stack..."
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & docker compose up -d --build 2>&1 | ForEach-Object { [string]$_ } | Out-Host
        $composeUpExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
}
if ($composeUpExit -ne 0) { Write-Error "docker compose up failed."; exit 1 }

foreach ($service in @("redis", "ml", "backend", "frontend")) {
    Record "Health: $service" (Wait-Healthy $service) "Container healthcheck passed within timeout."
}

$frontend = Get-Status "$base/"
Record "Frontend serves React build" ($frontend.Status -eq 200 -and -not [string]::IsNullOrWhiteSpace($frontend.Body)) `
    "GET / -> $($frontend.Status)"

$live = Get-Status "$base/livez"
Record "Frontend proxy liveness" ($live.Status -eq 200 -and $live.Body -match '"status"\s*:\s*"UP"') `
    "GET /livez -> $($live.Status)"

$ready = Get-Status "$base/readyz"
Record "Backend readiness via proxy" ($ready.Status -eq 200 -and $ready.Body -match '"status"\s*:\s*"READY"') `
    "GET /readyz -> $($ready.Status)"

$health = Get-Status "$base/api/health"
$healthValid = $health.Status -eq 200 -and $health.Body -match '"status"\s*:\s*"UP"'
Record "Backend health via /api" $healthValid "GET /api/health -> $($health.Status)"

$mlHealth = Get-Status "$base/ml/health"
$mlValid = $mlHealth.Status -eq 200 -and $mlHealth.Body -match '"model_ready"\s*:\s*true'
Record "ML health via /ml" $mlValid "GET /ml/health -> $($mlHealth.Status); model_ready=$mlValid"

$authHeaders = @{ "X-Client-Id" = $SmokeClientId; "X-API-Key" = $SmokeApiKey }
$demo = Get-Status "$base/api/demo" $authHeaders
if ($demo.Status -eq 429) {
    Write-Host "Waiting for the smoke rate-limit window to reset..."
    Start-Sleep -Seconds 31
    $demo = Get-Status "$base/api/demo" $authHeaders
}
$demoValid = $demo.Status -eq 200 -and $demo.Body -match '"message"'
Record "GET /api/demo (authorized)" $demoValid "status=$($demo.Status); message body=$($demo.Body -match '"message"')"

$untrusted = Get-Status "$base/api/demo" @{ "X-Client-Id" = "test-client" }
Record "Missing API key rejected" ($untrusted.Status -eq 401) "test-client -> $($untrusted.Status) (expected 401)"

$invalid = Get-Status "$base/api/demo" @{ "X-Client-Id" = $SmokeClientId; "X-API-Key" = "not-a-valid-key" }
Record "Invalid API key rejected" ($invalid.Status -eq 401) "status=$($invalid.Status) (expected 401)"

$limitSeen = $false
$remainingSeen = $false
$tooMany = $false
$okSeen = $false
$statuses = @()
for ($attempt = 0; $attempt -lt 3; $attempt++) {
    $statuses = @()
    $tooMany = $false
    $okSeen = $false
    for ($i = 1; $i -le 12; $i++) {
        $response = Get-Status "$base/api/demo" $authHeaders
        $statuses += $response.Status
        if ($null -ne (Get-HeaderValue $response.Headers "X-RateLimit-Limit")) { $limitSeen = $true }
        if ($null -ne (Get-HeaderValue $response.Headers "X-RateLimit-Remaining")) { $remainingSeen = $true }
        if ($response.Status -eq 200) { $okSeen = $true }
        if ($response.Status -eq 429) { $tooMany = $true; break }
    }
    if ($okSeen -and $tooMany) { break }
    if ($attempt -lt 2) {
        Write-Host "Waiting for the smoke rate-limit window to reset..."
        Start-Sleep -Seconds 31
    }
}
$validLimitStatuses = ($statuses | Where-Object { $_ -ne 200 -and $_ -ne 429 }).Count -eq 0
Record "Rate-limit headers" ($limitSeen -and $remainingSeen) `
    "X-RateLimit-Limit=$limitSeen; X-RateLimit-Remaining=$remainingSeen"
Record "Rate-limit enforcement (429)" ($tooMany -and $okSeen -and $validLimitStatuses) `
    "statuses=$($statuses -join ',') (expected 200s then 429)"

$metrics = Get-Status "$base/api/metrics"
$metricsValid = $false
if ($metrics.Status -eq 200) {
    try {
        $metricsJson = $metrics.Body | ConvertFrom-Json
        $metricsValid = $null -ne $metricsJson.totalRequests -and $null -ne $metricsJson.windowSequence
    } catch {
        $metricsValid = $false
    }
}
Record "GET /api/metrics" $metricsValid "status=$($metrics.Status); valid metrics JSON=$metricsValid"

$adaptive = Get-Status "$base/api/adaptive/status"
$adaptiveValid = $false
if ($adaptive.Status -eq 200) {
    try {
        $adaptiveJson = $adaptive.Body | ConvertFrom-Json
        $adaptiveValid = $null -ne $adaptiveJson.currentLimit -and $null -ne $adaptiveJson.statusSource
    } catch {
        $adaptiveValid = $false
    }
}
Record "GET /api/adaptive/status" $adaptiveValid "status=$($adaptive.Status); valid adaptive JSON=$adaptiveValid"

$system = Get-Status "$base/api/system-status"
$systemValid = $false
$redisConnected = $false
if ($system.Status -eq 200) {
    try {
        $systemJson = $system.Body | ConvertFrom-Json
        $systemValid = $null -ne $systemJson.store -and $null -ne $systemJson.ml -and $null -ne $systemJson.rateLimiter
        $redisConnected = $systemJson.store.available -eq $true
    } catch {
        $systemValid = $false
    }
}
Record "GET /api/system-status" $systemValid "status=$($system.Status); store+ml+rateLimiter=$systemValid"
Record "Backend Redis connectivity" $redisConnected "system-status store.available=$redisConnected"

$redisPing = & docker compose exec -T redis sh -c 'if [ -n "$REDIS_PASSWORD" ]; then REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli ping; else redis-cli ping; fi' 2>$null
$redisPong = (($redisPing | Out-String).Trim() -eq "PONG")
Record "Redis PING" $redisPong "response=$(if ($redisPong) { 'PONG' } else { 'NOT PONG' })"

Write-Host "Starting second backend (scale-test profile) for shared-state verification..."
$previousErrorActionPreference = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    & docker compose --profile scale-test up -d backend-2 2>&1 | ForEach-Object { [string]$_ } | Out-Host
    $backend2UpExit = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $previousErrorActionPreference
}
if ($backend2UpExit -ne 0) { Write-Error "Could not start backend-2."; exit 1 }
Record "Health: backend-2" (Wait-Healthy "backend-2" 300 $true) "Container healthcheck passed within timeout."

$canUseScaleProfile = $true
$sharedClient = "sharedsmoke"
$probe = Compose-Exec "backend" "http://127.0.0.1:8080/api/demo" $sharedClient $SharedSmokeApiKey $canUseScaleProfile
if ($probe -eq "429") {
    Write-Host "Waiting for the shared-smoke rate-limit window to reset..."
    Start-Sleep -Seconds 31
}

$first = @()
foreach ($i in 1..12) {
    $code = Compose-Exec "backend" "http://127.0.0.1:8080/api/demo" $sharedClient $SharedSmokeApiKey $canUseScaleProfile
    $first += $code
    if ($code -eq "429") { break }
}
$second = @()
foreach ($i in 1..5) {
    $second += Compose-Exec "backend-2" "http://127.0.0.1:8080/api/demo" $sharedClient $SharedSmokeApiKey $canUseScaleProfile
}
$allSharedStatuses = @($probe) + $first + $second
$sharedAllowed = $allSharedStatuses -contains "200"
$shared429 = ($allSharedStatuses | Where-Object { $_ -eq "429" }).Count -gt 0
$firstReachedLimit = $first -contains "429"
$secondReachedLimit = $second -contains "429"
$crossProcessLimit = (-not $firstReachedLimit) -or $secondReachedLimit
$sharedUnexpected = @($allSharedStatuses | Where-Object { $_ -ne "200" -and $_ -ne "429" })
Record "Shared counter across two backends" ($sharedAllowed -and $shared429 -and $crossProcessLimit -and $sharedUnexpected.Count -eq 0) `
    "probe=$probe backend=$($first -join ',') backend-2=$($second -join ',')"

$sharedAdaptive = $false
$sharedDetail = "shared adaptive status did not converge"
for ($attempt = 1; $attempt -le 18; $attempt++) {
    $status1Raw = Compose-Get "backend" "http://127.0.0.1:8080/api/adaptive/status" $canUseScaleProfile
    $status2Raw = Compose-Get "backend-2" "http://127.0.0.1:8080/api/adaptive/status" $canUseScaleProfile
    try {
        $status1 = $status1Raw | ConvertFrom-Json
        $status2 = $status2Raw | ConvertFrom-Json
        $seq1 = As-Long $status1.trafficWindow.sequence
        $seq2 = As-Long $status2.trafficWindow.sequence
        $sameLimit = $status1.currentLimit -eq $status2.currentLimit
        $sameSource = $status1.statusSource -eq $status2.statusSource
        $sameSequence = $seq1 -gt 0 -and $seq1 -eq $seq2
        $sharedSource = $status1.statusSource -eq "REDIS_SHARED" -and $status2.statusSource -eq "REDIS_SHARED"
        $sharedAdaptive = $sameLimit -and $sameSource -and $sameSequence -and $sharedSource
        $sharedDetail = "limit=$($status1.currentLimit)/$($status2.currentLimit) source=$($status1.statusSource)/$($status2.statusSource) sequence=$seq1/$seq2"
        if ($sharedAdaptive) { break }
    } catch {
        $sharedDetail = "invalid adaptive status JSON"
    }
    Start-Sleep -Seconds 5
}
Record "Shared adaptive status across backends" $sharedAdaptive $sharedDetail

Write-Host ""
Write-Host "SMOKE TEST SUMMARY"
$results | ForEach-Object { Write-Host $_ }
Write-Host ""
if ($failed -gt 0) {
    Write-Host "$failed check(s) failed." -ForegroundColor Red
    exit 1
}
Write-Host "All container smoke checks passed."
