[CmdletBinding()]
param(
    [ValidateSet("HeaderOnly", "ApiKey")]
    [string]$AuthMode = "",
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$MlBaseUrl = "http://127.0.0.1:8000",
    [string]$ClientId = "smoke-client",
    [string]$ApiKey = "",
    [string]$GatewayTargetId = "",
    [string]$GatewayPath = "/",
    [int]$ExpectedLimit = 5,
    [switch]$SkipMlHealth,
    [switch]$SkipGateway,
    [string]$ReportPath = "smoke-report.txt"
)

$ErrorActionPreference = "Stop"

function New-SmokeResult([string]$name, [string]$status, [string]$detail) {
    $ts = (Get-Date).ToString("o")
    [pscustomobject]@{ Timestamp = $ts; Status = $status; Check = $name; Detail = $detail }
}

function Add-Result([System.Collections.Generic.List[object]]$results, [ref]$failed, [string]$name, [string]$status, [string]$detail) {
    if ($status -eq "FAIL" -or $status -eq "BLOCKED") { $failed.Value++ }
    $entry = New-SmokeResult $name $status $detail
    $results.Add($entry)
    Write-Host ("{0,-12} {1,-48} {2}" -f $entry.Status, $entry.Check, "[$($entry.Timestamp)] $($entry.Detail)")
}

function Assert-LocalBaseUrl([string]$url) {
    $uri = [System.Uri]$url
    $allowed = @("localhost", "127.0.0.1", "::1")
    if ($uri.Scheme -notin @("http", "https") -or $allowed -notcontains $uri.Host) {
        throw "Refusing non-local BaseUrl '$url'. Use an approved local/test URL only."
    }
}

function Resolve-ReportPath([string]$path) {
    if (Test-Path -LiteralPath $path) {
        throw "Report path '$path' already exists. Provide a new -ReportPath to avoid overwriting existing evidence."
    }
    return $path
}

function Get-AuthHeaders([string]$mode, [string]$clientId, [string]$apiKey) {
    $headers = @{ "X-Client-Id" = $clientId }
    if ($mode -eq "ApiKey") { $headers["X-API-Key"] = $apiKey }
    return $headers
}

function Get-Resp([string]$url, [hashtable]$headers = @{}, [string]$method = "GET", [string]$body = $null) {
    try {
        $params = @{ Uri = $url; UseBasicParsing = $true; Headers = $headers; TimeoutSec = 10; Method = $method }
        if ($null -ne $body) { $params.ContentType = "application/json"; $params.Body = $body }
        $r = Invoke-WebRequest @params
        $h = @{}; try { $r.Headers.Keys | ForEach-Object { $h[$_] = [string]$r.Headers[$_] } } catch {}
        return @{ Status = [int]$r.StatusCode; Body = $r.Content; Headers = $h }
    } catch {
        if ($_.Exception.Response) {
            $reader = [System.IO.StreamReader]::new($_.Exception.Response.GetResponseStream())
            $content = $reader.ReadToEnd(); $reader.Dispose()
            $h = @{}
            try { $_.Exception.Response.Headers.AllKeys | ForEach-Object { $h[$_] = [string]$_.Exception.Response.Headers[$_] } } catch {}
            return @{ Status = [int]$_.Exception.Response.StatusCode; Body = $content; Headers = $h }
        }
        return @{ Status = 0; Body = $_.Exception.Message; Headers = @{}; Error = $_.Exception.Message }
    }
}

function Get-HeaderValue([hashtable]$headers, [string]$name) {
    if ($null -eq $headers) { return $null }
    foreach ($k in $headers.Keys) { if ($k -ieq $name) { return [string]$headers[$k] } }
    return $null
}

function Invoke-SmokeTest {
    param(
        [string]$AuthMode,
        [string]$BaseUrl,
        [string]$MlBaseUrl,
        [string]$ClientId,
        [string]$ApiKey,
        [string]$GatewayTargetId,
        [string]$GatewayPath,
        [int]$ExpectedLimit,
        [switch]$SkipMlHealth,
        [switch]$SkipGateway,
        [string]$ReportPath
    )

    $base = $BaseUrl.TrimEnd("/")
    $results = [System.Collections.Generic.List[object]]::new()
    $failed = 0

    if ($AuthMode -notin @("HeaderOnly", "ApiKey")) { throw "Provide -AuthMode HeaderOnly or ApiKey. Do not infer auth mode." }
    Assert-LocalBaseUrl $base
    $ReportPath = Resolve-ReportPath $ReportPath
    Write-Host "Smoke test (controlled). BaseUrl=$base AuthMode=$AuthMode"
    Write-Host "NOTE: run only against an approved local/test environment. Do not use against active/external endpoints without approval."
    Write-Host "NOTE: state-mutating checks only run when explicitly approved by operator."
    Write-Host ""

    if ([string]::IsNullOrWhiteSpace($ClientId)) {
        Add-Result $results ([ref]$failed) "Precondition: client identity" "BLOCKED" "Provide -ClientId for an approved dedicated test client identity."
    } elseif ($AuthMode -eq "ApiKey" -and [string]::IsNullOrWhiteSpace($ApiKey)) {
        Add-Result $results ([ref]$failed) "Precondition: API key" "BLOCKED" "ApiKey mode requires -ApiKey for an approved dedicated test identity; do not use real user keys."
    } else {
        $headers = Get-AuthHeaders -mode $AuthMode -clientId $ClientId -apiKey $ApiKey

        $live = Get-Resp "$base/livez"
        Add-Result $results ([ref]$failed) "Spring Boot liveness /livez" $(if ($live.Status -eq 200) { "PASS" } else { "FAIL" }) "endpoint=$base/livez http=$($live.Status)"

        $ready = Get-Resp "$base/readyz"
        $readyOk = $false
        if ($ready.Status -eq 200) { try { $rj = $ready.Body | ConvertFrom-Json; $readyOk = $rj.status -eq "READY" } catch { $readyOk = $false } }
        Add-Result $results ([ref]$failed) "Spring Boot readiness /readyz" $(if ($readyOk) { "PASS" } else { "FAIL" }) "endpoint=$base/readyz http=$($ready.Status)"

        $health = Get-Resp "$base/api/health"
        Add-Result $results ([ref]$failed) "Backend health /api/health" $(if ($health.Status -eq 200) { "PASS" } else { "FAIL" }) "endpoint=$base/api/health http=$($health.Status)"

        $demo = Get-Resp "$base/api/demo" $headers
        $demoLimit = Get-HeaderValue $demo.Headers "X-RateLimit-Limit"
        $demoRemaining = Get-HeaderValue $demo.Headers "X-RateLimit-Remaining"
        Add-Result $results ([ref]$failed) "Authorized /api/** request" $(if ($demo.Status -eq 200) { "PASS" } else { "FAIL" }) "endpoint=$base/api/demo http=$($demo.Status) limit=$demoLimit remaining=$demoRemaining authMode=$AuthMode"

        if ($AuthMode -eq "ApiKey") {
            $bad = Get-Resp "$base/api/demo" @{ "X-Client-Id" = $ClientId }
            Add-Result $results ([ref]$failed) "Missing/invalid identity rejected" $(if ($bad.Status -eq 401) { "PASS" } else { "FAIL" }) "endpoint=$base/api/demo http=$($bad.Status) expected=401 (valid only when backend requires API key for this client)"
        } else {
            Add-Result $results ([ref]$failed) "Missing/invalid identity rejected" "NOT VERIFIED" "NOT APPLICABLE for HeaderOnly mode: selected client is configured to authenticate without X-API-Key, so missing-key 401 is not expected."
        }

        $statuses = @()
        $saw429 = $false
        $rateLimitHeader = $null
        $retryAfter = $null
        for ($i = 1; $i -le ($ExpectedLimit + 10); $i++) {
            $r = Get-Resp "$base/api/demo" $headers
            $statuses += $r.Status
            if ($null -eq $rateLimitHeader) { $rateLimitHeader = Get-HeaderValue $r.Headers "X-RateLimit-Limit" }
            if ($r.Status -eq 429) { $saw429 = $true; $retryAfter = Get-HeaderValue $r.Headers "Retry-After"; break }
            if ($r.Status -ne 200) { break }
        }
        Add-Result $results ([ref]$failed) "Static 429 enforcement" $(if ($saw429) { "PASS" } else { "FAIL" }) "endpoint=$base/api/demo expectedLimit=$ExpectedLimit statuses=$($statuses -join ',') limitHeader=$rateLimitHeader retryAfter=$retryAfter"

        $metrics = Get-Resp "$base/api/metrics"
        $metricsOk = $false; $metricsDetail = "endpoint=$base/api/metrics http=$($metrics.Status)"
        if ($metrics.Status -eq 200) {
            try {
                $j = $metrics.Body | ConvertFrom-Json
                $metricsOk = $null -ne $j.totalRequests -and $null -ne $j.allowedRequests -and $null -ne $j.rejectedRequests
                $metricsDetail += " total=$($j.totalRequests) allowed=$($j.allowedRequests) rejected=$($j.rejectedRequests) currentRate=$($j.currentRequestRate)"
            } catch { $metricsDetail += " invalid-json" }
        }
        Add-Result $results ([ref]$failed) "Metrics API correctness" $(if ($metricsOk) { "PASS" } else { "FAIL" }) $metricsDetail

        $status = Get-Resp "$base/api/system-status"
        $statusOk = $false; $statusDetail = "endpoint=$base/api/system-status http=$($status.Status)"
        if ($status.Status -eq 200) {
            try {
                $j = $status.Body | ConvertFrom-Json
                $statusOk = $null -ne $j.store -and $null -ne $j.ml -and $null -ne $j.rateLimiter -and $null -ne $j.monitoring
                $statusDetail += " mode=$($j.rateLimiter.mode) store=$($j.store.type) scheduler=$($j.monitoring.schedulerStatus) ml=$($j.ml.status)"
            } catch { $statusDetail += " invalid-json" }
        }
        Add-Result $results ([ref]$failed) "System/dashboard API correctness" $(if ($statusOk) { "PASS" } else { "FAIL" }) $statusDetail

        $dash = Get-Resp "$base/api/adaptive/status"
        $dashOk = $false; $dashDetail = "endpoint=$base/api/adaptive/status http=$($dash.Status)"
        if ($dash.Status -eq 200) {
            try { $j = $dash.Body | ConvertFrom-Json; $dashOk = $null -ne $j.mode -and $null -ne $j.currentLimit; $dashDetail += " mode=$($j.mode) currentLimit=$($j.currentLimit) anomaly=$($j.latestAnomaly.status)" } catch { $dashDetail += " invalid-json" }
        }
        Add-Result $results ([ref]$failed) "Dashboard adaptive API correctness" $(if ($dashOk) { "PASS" } else { "FAIL" }) $dashDetail

        if ($SkipGateway -or [string]::IsNullOrWhiteSpace($GatewayTargetId)) {
            Add-Result $results ([ref]$failed) "Gateway forwarding (real upstream)" "BLOCKED" "Provide -GatewayTargetId for an approved local registered target; omit -SkipGateway."
        } else {
            $gwPath = if ($GatewayPath.StartsWith("/")) { $GatewayPath } else { "/$GatewayPath" }
            $gw = Get-Resp "$base/gateway/$GatewayTargetId$gwPath" $headers
            $gwOk = $gw.Status -ge 200 -and $gw.Status -lt 300
            $gwErr = Get-HeaderValue $gw.Headers "X-Gateway-Error"
            Add-Result $results ([ref]$failed) "Gateway forwarding (real upstream)" $(if ($gwOk) { "PASS" } elseif ($gw.Status -eq 0) { "FAIL" } else { "FAIL" }) "endpoint=$base/gateway/$GatewayTargetId$gwPath http=$($gw.Status) gatewayError=$gwErr"
        }

        if ($SkipMlHealth) {
            Add-Result $results ([ref]$failed) "ML health" "BLOCKED" "Skipped by operator (-SkipMlHealth)."
        } else {
            Assert-LocalBaseUrl $MlBaseUrl
            $ml = Get-Resp "$($MlBaseUrl.TrimEnd('/'))/health"
            $mlOk = $false; $mlDetail = "endpoint=$($MlBaseUrl.TrimEnd('/'))/health http=$($ml.Status)"
            if ($ml.Status -eq 200) { try { $mj = $ml.Body | ConvertFrom-Json; $mlOk = $mj.status -eq "ok" -or $mj.model_ready -eq $true; $mlDetail += " status=$($mj.status) model_ready=$($mj.model_ready) model=$($mj.model)" } catch { $mlDetail += " invalid-json" } }
            Add-Result $results ([ref]$failed) "ML health" $(if ($mlOk) { "PASS" } else { "FAIL" }) $mlDetail
        }

        Add-Result $results ([ref]$failed) "ML-down fallback scenario" "BLOCKED" "Requires controlled ML stop/start and explicit approval."
        Add-Result $results ([ref]$failed) "Redis-mode connectivity/storage" "BLOCKED" "Requires redis profile/config + restart and explicit approval."
        Add-Result $results ([ref]$failed) "EWMA evaluation (runtime)" "NOT VERIFIED" "Requires controlled traffic/window observation over >= observation interval."
        Add-Result $results ([ref]$failed) "Isolation Forest prediction (runtime)" "NOT VERIFIED" "Requires controlled traffic + ML service and observed prediction update."
        Add-Result $results ([ref]$failed) "Actual adaptive limit change" "BLOCKED" "Requires global adaptive config (`adaptive.enabled=true`) + restart + controlled traffic + approval."
    }

    $report = @()
    $report += "AI-Driven Adaptive API Rate Limiter - Smoke Report"
    $report += "Timestamp: $(Get-Date -Format o)"
    $report += "BaseUrl: $base"
    $report += "AuthMode: $AuthMode"
    $report += "ClientId: $ClientId"
    $report += ""
    $report += ("{0,-24} {1,-12} {2,-48} {3}" -f "TIMESTAMP","STATUS","CHECK","DETAIL")
    $report += ("-" * 160)
    foreach ($r in $results) { $report += ("{0,-24} {1,-12} {2,-48} {3}" -f $r.Timestamp, $r.Status, $r.Check, $r.Detail) }
    $report += ""
    $report += "FAILED: $failed"
    $report | Set-Content -Path $ReportPath -Encoding UTF8
    Write-Host ""
    Write-Host "Report written to $ReportPath"
    if ($failed -gt 0) { exit 1 }
}

if ($MyInvocation.InvocationName -ne '.') {
    Invoke-SmokeTest -AuthMode $AuthMode -BaseUrl $BaseUrl -MlBaseUrl $MlBaseUrl -ClientId $ClientId -ApiKey $ApiKey -GatewayTargetId $GatewayTargetId -GatewayPath $GatewayPath -ExpectedLimit $ExpectedLimit -SkipMlHealth:$SkipMlHealth -SkipGateway:$SkipGateway -ReportPath $ReportPath
}
