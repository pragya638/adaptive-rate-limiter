[CmdletBinding()]
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$ClientId = "p6a-smoke",
    [string]$ApiKey = "",
    [int]$ExpectedLimit = 5,
    [switch]$SkipMlHealth
)

$ErrorActionPreference = "Stop"
$base = $BaseUrl.TrimEnd("/")
$results = [System.Collections.Generic.List[string]]::new()
$failed = 0

function Record([string]$name, [bool]$ok, [string]$detail) {
    $status = if ($ok) { "VERIFIED" } else { "FAILED" }
    if (-not $ok) { $script:failed++ }
    $line = "{0,-9} {1,-48} {2}" -f $status, $name, $detail
    $script:results.Add($line)
    Write-Host $line
}

function Get-Status([string]$url, [hashtable]$headers = @{}) {
    try {
        $response = Invoke-WebRequest -Uri $url -UseBasicParsing -Headers $headers -TimeoutSec 10
        return @{ Status = [int]$response.StatusCode; Body = $response.Content }
    } catch {
        if ($_.Exception.Response) {
            $reader = [System.IO.StreamReader]::new($_.Exception.Response.GetResponseStream())
            $body = $reader.ReadToEnd()
            $reader.Dispose()
            return @{ Status = [int]$_.Exception.Response.StatusCode; Body = $body }
        }
        throw
    }
}

if ([string]::IsNullOrWhiteSpace($ApiKey)) {
    Write-Error "Provide -ApiKey (a key injected into the backend via RATE_LIMIT_CLIENT_IDENTITY_API_KEYS_*)."
    exit 2
}

$headers = @{ "X-Client-Id" = $ClientId; "X-API-Key" = $ApiKey }

$live = Get-Status "$base/livez"
Record "Liveness /livez" ($live.Status -eq 200 -and $live.Body -match '"status"\s*:\s*"UP"') "HTTP $($live.Status)"

$ready = Get-Status "$base/readyz"
Record "Readiness /readyz" ($ready.Status -eq 200 -and $ready.Body -match '"status"\s*:\s*"READY"') "HTTP $($ready.Status)"

$health = Get-Status "$base/api/health"
Record "Health /api/health" ($health.Status -eq 200) "HTTP $($health.Status)"

$demo = Get-Status "$base/api/demo" $headers
Record "Authorized /api/demo" ($demo.Status -eq 200) "HTTP $($demo.Status)"

$untrusted = Get-Status "$base/api/demo" @{ "X-Client-Id" = $ClientId }
Record "Missing API key rejected" ($untrusted.Status -eq 401) "HTTP $($untrusted.Status) (expected 401)"

$tooMany = $false
for ($i = 1; $i -le ($ExpectedLimit + 3); $i++) {
    $response = Get-Status "$base/api/demo" $headers
    if ($response.Status -eq 429) { $tooMany = $true; break }
}
Record "Rate limit enforcement" $tooMany "429 after at most $($ExpectedLimit + 3) requests"

$metrics = Get-Status "$base/api/metrics"
Record "Metrics /api/metrics" ($metrics.Status -eq 200 -and $metrics.Body -match '"windows"') "HTTP $($metrics.Status)"

$adaptive = Get-Status "$base/api/adaptive/status"
Record "Adaptive /api/adaptive/status" ($adaptive.Status -eq 200) "HTTP $($adaptive.Status)"

$system = Get-Status "$base/api/system-status"
$systemValid = $system.Status -eq 200 -and $system.Body -match '"store"' -and $system.Body -match '"ml"'
Record "System /api/system-status" $systemValid "HTTP $($system.Status)"

if (-not $SkipMlHealth) {
    $ml = Get-Status "$base/ml/health"
    Record "ML /ml/health (same origin)" ($ml.Status -eq 200 -and $ml.Body -match '"model_ready"\s*:\s*true') "HTTP $($ml.Status)"
}

Write-Host ""
$results | ForEach-Object { Write-Host $_ }
Write-Host ""
if ($failed -gt 0) {
    Write-Error "$failed check(s) failed."
    exit 1
}
Write-Host "All local smoke checks passed."
