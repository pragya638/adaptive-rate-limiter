[CmdletBinding()]
param(
    [string]$SmokeApiKey = "",
    [string]$SharedSmokeApiKey = "",
    [int]$LockTtlSeconds = 5,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$composeFiles = @("-f", "docker-compose.yml", "-f", "docker-compose.test.yml")
$profileArgs = @("--profile", "scale-test")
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

function Record([string]$name, [bool]$ok, [string]$detail) {
    $status = if ($ok) { "VERIFIED" } else { "FAILED" }
    if (-not $ok) { $script:failed++ }
    $line = "{0,-9} {1,-52} {2}" -f $status, $name, $detail
    $script:results.Add($line)
    Write-Host $line
}

function Invoke-Compose([string[]]$extra, [bool]$withProfile = $true) {
    $commandArgs = @("compose") + $script:composeFiles
    if ($withProfile) { $commandArgs += $script:profileArgs }
    $commandArgs += $extra
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        return (& docker @commandArgs 2>&1)
    } finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
}

function Compose-Required([string[]]$extra, [bool]$withProfile = $true) {
    $output = Invoke-Compose $extra $withProfile
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose $($extra -join ' ') failed with exit code $LASTEXITCODE"
    }
    return $output
}

function Wait-Healthy([string]$service, [int]$timeoutSeconds = 300) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $raw = Invoke-Compose @("ps", "--format", "json") $true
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

function Get-ContainerStartedAt([string]$service) {
    $id = (Compose-Required @("ps", "-q", $service) $true | Select-Object -First 1)
    if ([string]::IsNullOrWhiteSpace($id)) { return $null }
    $value = & docker inspect --format '{{.State.StartedAt}}' $id 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return ($value | Out-String).Trim()
}

function Compose-Exec([string]$service, [string]$url, [string]$clientId, [string]$apiKey) {
    $output = Invoke-Compose @("exec", "-T", $service, "curl", "-sS", "--max-time", "10",
        "-o", "/dev/null", "-w", "%{http_code}",
        "-H", "X-Client-Id: $clientId", "-H", "X-API-Key: $apiKey", $url) $true
    return (($output | Select-Object -Last 1) -as [string]).Trim()
}

function Compose-Get([string]$service, [string]$url) {
    $output = Invoke-Compose @("exec", "-T", $service, "curl", "-sS", "--max-time", "15", $url) $true
    return (($output | Out-String).Trim())
}

function Compose-Http([string]$service, [string]$method, [string]$url, [string]$jsonBody = "") {
    $extra = @("exec", "-T", $service, "curl", "-sS", "--max-time", "15", "-X", $method,
        "-w", "__HTTP_STATUS__%{http_code}")
    if (-not [string]::IsNullOrWhiteSpace($jsonBody)) {
        $extra += @("-H", "Content-Type: application/json", "-d", $jsonBody)
    }
    $extra += $url
    $output = Invoke-Compose $extra $true
    $text = ($output | Out-String)
    $parts = $text -split "__HTTP_STATUS__", 2
    $status = 0
    if ($parts.Count -eq 2) {
        $status = [int](($parts[1] | Out-String).Trim())
    }
    return @{ Status = $status; Body = $parts[0].Trim() }
}

function Get-Json([string]$service, [string]$url) {
    $raw = Compose-Get $service $url
    if ([string]::IsNullOrWhiteSpace($raw)) { return $null }
    try {
        return $raw | ConvertFrom-Json
    } catch {
        return $null
    }
}

function Get-Coordination([string]$service) {
    return Get-Json $service "http://127.0.0.1:8080/test/coordination"
}

function Send-Traffic([string]$service, [int]$count = 6, [string]$clientId = "smoke", [string]$apiKey = "") {
    if ([string]::IsNullOrWhiteSpace($apiKey)) { $apiKey = $script:SmokeApiKey }
    $codes = @()
    for ($i = 0; $i -lt $count; $i++) {
        $codes += Compose-Exec $service "http://127.0.0.1:8080/api/demo" $clientId $apiKey
    }
    return $codes
}

function Wait-For([scriptblock]$condition, [int]$timeoutSeconds, [int]$intervalSeconds = 2) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            if (& $condition) { return $true }
        } catch {
        }
        Start-Sleep -Seconds $intervalSeconds
    }
    return $false
}

function As-Long($value, [long]$default = 0) {
    if ($null -eq $value) { return $default }
    try { return [long]$value } catch { return $default }
}

function Get-SharedDetail($left, $right) {
    if ($null -eq $left -or $null -eq $right) { return "missing coordination response" }
    return "source=$($left.statusSource)/$($right.statusSource) sequence=$($left.sharedStatusSequence)/$($right.sharedStatusSequence) fence=$($left.sharedStatusFence)/$($right.sharedStatusFence) evaluator=$($left.sharedStatusEvaluatorInstanceId)/$($right.sharedStatusEvaluatorInstanceId)"
}

if ([string]::IsNullOrWhiteSpace($SmokeApiKey)) { $SmokeApiKey = $env:SMOKE_API_KEY }
if ([string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) { $SharedSmokeApiKey = $env:SHARED_SMOKE_API_KEY }
if ([string]::IsNullOrWhiteSpace($SmokeApiKey)) { $SmokeApiKey = Get-DotEnvValue "SMOKE_API_KEY" }
if ([string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) { $SharedSmokeApiKey = Get-DotEnvValue "SHARED_SMOKE_API_KEY" }
if ([string]::IsNullOrWhiteSpace($SmokeApiKey) -or [string]::IsNullOrWhiteSpace($SharedSmokeApiKey)) {
    Write-Error "Provide -SmokeApiKey and -SharedSmokeApiKey (SMOKE_API_KEY / SHARED_SMOKE_API_KEY in .env)."
    exit 2
}

if (-not (Test-Path -LiteralPath ".env")) {
    Write-Error "Create .env from .env.example first. No secrets are stored in Git."
    exit 2
}

& docker info --format '{{.ServerVersion}}' 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Error "Docker daemon is not running. Phase D verification is BLOCKED."
    exit 2
}

# Isolate every Phase D run in Redis. No FLUSHDB/FLUSHALL and no manual key
# deletion are used; a fresh prefix provides a clean distributed state.
$suffix = [DateTime]::UtcNow.ToString("yyyyMMddHHmmss") + (Get-Random -Minimum 100 -Maximum 999)
$env:REDIS_KEY_PREFIX = "phd$suffix"
$env:REDIS_FAILURE_MODE = "open"
$env:ADAPTIVE_EVALUATION_LOCK_TTL_SECONDS = [string]$LockTtlSeconds
Write-Host "Phase D Redis key prefix: $($env:REDIS_KEY_PREFIX)"

$configOutput = Invoke-Compose @("config", "--quiet") $true
Record "D1 compose config valid" ($LASTEXITCODE -eq 0) "docker-compose.yml + docker-compose.test.yml"

$upArgs = @("up", "-d", "--force-recreate")
if (-not $SkipBuild) { $upArgs += "--build" }
$upArgs += @("redis", "ml", "backend", "backend-2")
try {
    Compose-Required $upArgs $true | Out-Null
    Record "D1 test profile stack started" $true "redis, ml, backend, backend-2"
} catch {
    Record "D1 test profile stack started" $false $_.Exception.Message
    Write-Host $_.Exception.Message -ForegroundColor Red
    exit 1
}

foreach ($service in @("redis", "ml", "backend", "backend-2")) {
    Record "D1 health: $service" (Wait-Healthy $service) "Container healthcheck passed within timeout."
}

$initialA = Get-Coordination "backend"
$initialB = Get-Coordination "backend-2"
$distinctEvaluators = $null -ne $initialA -and $null -ne $initialB -and
    -not [string]::IsNullOrWhiteSpace($initialA.evaluatorInstanceId) -and
    -not [string]::IsNullOrWhiteSpace($initialB.evaluatorInstanceId) -and
    $initialA.evaluatorInstanceId -ne $initialB.evaluatorInstanceId
Record "D2 distinct evaluator identities" $distinctEvaluators `
    "backend=$($initialA.evaluatorInstanceId) backend-2=$($initialB.evaluatorInstanceId)"

$d2Converged = $false
$d2Detail = "shared status did not converge"
for ($i = 0; $i -lt 30; $i++) {
    Send-Traffic "backend" 6 "smoke" $SmokeApiKey | Out-Null
    Send-Traffic "backend-2" 6 "smoke" $SmokeApiKey | Out-Null
    $a = Get-Coordination "backend"
    $b = Get-Coordination "backend-2"
    if ($null -ne $a -and $null -ne $b) {
        $same = $a.sharedStatusSequence -eq $b.sharedStatusSequence -and
            $a.sharedStatusFence -eq $b.sharedStatusFence -and
            $a.sharedStatusCurrentLimit -eq $b.sharedStatusCurrentLimit -and
            $a.sharedStatusEvaluatorInstanceId -eq $b.sharedStatusEvaluatorInstanceId
        $shared = $a.statusSource -eq "REDIS_SHARED" -and $b.statusSource -eq "REDIS_SHARED" -and
            (As-Long $a.sharedStatusSequence) -gt 0
        $d2Detail = Get-SharedDetail $a $b
        if ($same -and $shared) {
            $d2Converged = $true
            break
        }
    }
    Start-Sleep -Seconds 3
}
Record "D2 shared adaptive status converged" $d2Converged $d2Detail

$drained = Wait-For {
    $a = Get-Coordination "backend"
    $b = Get-Coordination "backend-2"
    $null -ne $a -and $null -ne $b -and
        (As-Long $a.outboxPending) -eq 0 -and (As-Long $b.outboxPending) -eq 0 -and
        (As-Long $a.queueSize) -eq 0 -and (As-Long $b.queueSize) -eq 0
} 45 2
$drainA = Get-Coordination "backend"
$drainB = Get-Coordination "backend-2"
Record "D2 outbox and queue drained" $drained `
    "outbox=$($drainA.outboxPending)/$($drainB.outboxPending) queue=$($drainA.queueSize)/$($drainB.queueSize)"

$historyA = Get-Json "backend" "http://127.0.0.1:8080/api/history"
$historyB = Get-Json "backend-2" "http://127.0.0.1:8080/api/history"
$sequencesA = @($historyA.decisions | ForEach-Object { As-Long $_.windowSequence })
$sequencesB = @($historyB.decisions | ForEach-Object { As-Long $_.windowSequence })
$allSequences = @($sequencesA + $sequencesB)
$duplicateSequences = @($allSequences | Group-Object | Where-Object { $_.Count -gt 1 })
$internalA = @($sequencesA | Group-Object | Where-Object { $_.Count -gt 1 })
$internalB = @($sequencesB | Group-Object | Where-Object { $_.Count -gt 1 })
$historyValid = $allSequences.Count -gt 0 -and $duplicateSequences.Count -eq 0 -and
    $internalA.Count -eq 0 -and $internalB.Count -eq 0
Record "D2 no duplicate evaluation history" $historyValid `
    "backend=$($sequencesA.Count) backend-2=$($sequencesB.Count) crossDuplicates=$($duplicateSequences.Count)"
Record "D6 history sequences bounded and unique" $historyValid `
    "internalDuplicates=$($internalA.Count)/$($internalB.Count)"

Compose-Required @("stop", "backend-2") $true | Out-Null
Start-Sleep -Seconds ($LockTtlSeconds + 2)
$backendCoord = Get-Coordination "backend"
$backendOnly = Wait-For {
    $c = Get-Coordination "backend"
    $null -ne $c -and $c.statusSource -eq "REDIS_SHARED" -and
        $c.sharedStatusEvaluatorInstanceId -eq $c.evaluatorInstanceId
} 45 2
if (-not $backendOnly) {
    Send-Traffic "backend" 10 "smoke" $SmokeApiKey | Out-Null
    $backendOnly = Wait-For {
        $c = Get-Coordination "backend"
        $null -ne $c -and $c.statusSource -eq "REDIS_SHARED" -and
            $c.sharedStatusEvaluatorInstanceId -eq $c.evaluatorInstanceId
    } 45 2
}
$backendCoord = Get-Coordination "backend"
Record "D3 sole leader established" $backendOnly `
    "evaluator=$($backendCoord.evaluatorInstanceId) shared=$($backendCoord.sharedStatusEvaluatorInstanceId)"

Compose-Required @("start", "backend-2") $true | Out-Null
Record "D3 second process healthy before failover" (Wait-Healthy "backend-2") "backend-2 restarted"

$preFailA = Get-Coordination "backend"
$preFailB = Get-Coordination "backend-2"
$preFailEpoch = As-Long $preFailA.epoch
$preFailFence = As-Long $preFailA.sharedStatusFence
$preFailSequence = As-Long $preFailA.sharedStatusSequence
Record "D3 failover baseline captured" ($null -ne $preFailA -and $null -ne $preFailB) `
    "epoch=$preFailEpoch fence=$preFailFence sequence=$preFailSequence"

Compose-Required @("stop", "backend") $true | Out-Null
Start-Sleep -Seconds ($LockTtlSeconds + 1)
$failover = $false
$failoverDetail = "backend-2 did not take over"
for ($i = 0; $i -lt 40; $i++) {
    Send-Traffic "backend-2" 6 "smoke" $SmokeApiKey | Out-Null
    Start-Sleep -Seconds 2
    $c = Get-Coordination "backend-2"
    if ($null -ne $c) {
        $newEpoch = As-Long $c.epoch
        $newFence = As-Long $c.sharedStatusFence
        $newSequence = As-Long $c.sharedStatusSequence
        $isNewLeader = $c.statusSource -eq "REDIS_SHARED" -and
            $c.sharedStatusEvaluatorInstanceId -eq $c.evaluatorInstanceId -and
            $newEpoch -gt $preFailEpoch -and $newFence -gt $preFailFence -and
            $newSequence -ge $preFailSequence
        $failoverDetail = "epoch=$newEpoch/$preFailEpoch fence=$newFence/$preFailFence sequence=$newSequence/$preFailSequence evaluator=$($c.sharedStatusEvaluatorInstanceId)"
        if ($isNewLeader) {
            $failover = $true
            break
        }
    }
}
Record "D3 failover after leader stop" $failover $failoverDetail

Compose-Required @("start", "backend") $true | Out-Null
Record "D3 old leader restarted healthy" (Wait-Healthy "backend") "backend restarted"

$postFailA = Get-Coordination "backend"
$postFailB = Get-Coordination "backend-2"
$postFailFence = As-Long $postFailB.sharedStatusFence
$postFailSequence = As-Long $postFailB.sharedStatusSequence
$noRegression = $true
$regressionDetail = ""
for ($i = 0; $i -lt 8; $i++) {
    Start-Sleep -Seconds 2
    $a = Get-Coordination "backend"
    $b = Get-Coordination "backend-2"
    if ($null -eq $a -or $null -eq $b) {
        $noRegression = $false
        $regressionDetail = "missing coordination response"
        break
    }
    $aSeq = As-Long $a.sharedStatusSequence
    $bSeq = As-Long $b.sharedStatusSequence
    $aFence = As-Long $a.sharedStatusFence
    $bFence = As-Long $b.sharedStatusFence
    if ($aSeq -lt $postFailSequence -or $bSeq -lt $postFailSequence -or
            $aFence -lt $postFailFence -or $bFence -lt $postFailFence -or
            $a.statusSource -ne "REDIS_SHARED" -or $b.statusSource -ne "REDIS_SHARED") {
        $noRegression = $false
        $regressionDetail = "seq=$aSeq/$bSeq fence=$aFence/$bFence source=$($a.statusSource)/$($b.statusSource)"
        break
    }
    $regressionDetail = "seq=$aSeq/$bSeq fence=$aFence/$bFence source=REDIS_SHARED"
}
Record "D3 restarted old leader cannot regress shared state" $noRegression $regressionDetail

Compose-Required @("stop", "backend-2") $true | Out-Null
Start-Sleep -Seconds ($LockTtlSeconds + 1)
Wait-Healthy "backend" | Out-Null

foreach ($mode in @("EVALUATION", "BEFORE_ACK", "AFTER_ACK")) {
    $startedBefore = Get-ContainerStartedAt "backend"
    $before = Get-Coordination "backend"
    $preCrashSequence = As-Long $before.sharedStatusSequence
    $arm = Compose-Http "backend" "POST" "http://127.0.0.1:8080/test/fault-injection/arm?mode=$mode"
    $armed = $arm.Status -eq 200

    $restarted = $false
    if ($armed) {
        for ($i = 0; $i -lt 30; $i++) {
            Send-Traffic "backend" 8 "smoke" $SmokeApiKey | Out-Null
            Start-Sleep -Seconds 2
            $startedNow = Get-ContainerStartedAt "backend"
            if (-not [string]::IsNullOrWhiteSpace($startedNow) -and
                    -not [string]::IsNullOrWhiteSpace($startedBefore) -and
                    $startedNow -ne $startedBefore) {
                $restarted = $true
                break
            }
        }
    }

    if ($restarted) {
        Wait-Healthy "backend" | Out-Null
        Compose-Http "backend" "POST" "http://127.0.0.1:8080/test/fault-injection/disarm" | Out-Null
    }

    $recovered = $false
    $recoveryDetail = "not recovered"
    if ($restarted) {
        for ($i = 0; $i -lt 30; $i++) {
            $c = Get-Coordination "backend"
            if ($null -ne $c) {
                $seq = As-Long $c.sharedStatusSequence
                $outbox = As-Long $c.outboxPending
                $queue = As-Long $c.queueSize
                $recoveryDetail = "sequence=$seq/$preCrashSequence outbox=$outbox queue=$queue source=$($c.statusSource)"
                if ($c.statusSource -eq "REDIS_SHARED" -and $seq -ge $preCrashSequence -and
                        $outbox -eq 0 -and $queue -eq 0) {
                    $recovered = $true
                    break
                }
            }
            Send-Traffic "backend" 6 "smoke" $SmokeApiKey | Out-Null
            Start-Sleep -Seconds 2
        }
    }
    Record "D4 $mode independent-process crash recovery" ($armed -and $restarted -and $recovered) `
        "armed=$armed restarted=$restarted $recoveryDetail"
}

Compose-Required @("start", "backend-2") $true | Out-Null
Record "D7 second process healthy before outage" (Wait-Healthy "backend-2") "backend-2 restarted"
Wait-Healthy "backend" | Out-Null

$preOutageConverged = Wait-For {
    $a = Get-Coordination "backend"
    $b = Get-Coordination "backend-2"
    $null -ne $a -and $null -ne $b -and $a.statusSource -eq "REDIS_SHARED" -and
        $b.statusSource -eq "REDIS_SHARED" -and
        $a.sharedStatusSequence -eq $b.sharedStatusSequence -and
        (As-Long $a.sharedStatusSequence) -gt 0
} 60 3
if (-not $preOutageConverged) {
    Send-Traffic "backend" 8 "smoke" $SmokeApiKey | Out-Null
    Send-Traffic "backend-2" 8 "smoke" $SmokeApiKey | Out-Null
    $preOutageConverged = Wait-For {
        $a = Get-Coordination "backend"
        $b = Get-Coordination "backend-2"
        $null -ne $a -and $null -ne $b -and $a.statusSource -eq "REDIS_SHARED" -and
            $b.statusSource -eq "REDIS_SHARED" -and
            $a.sharedStatusSequence -eq $b.sharedStatusSequence -and
            (As-Long $a.sharedStatusSequence) -gt 0
    } 60 3
}
$preOutageA = Get-Coordination "backend"
$preOutageB = Get-Coordination "backend-2"
$preOutageSequence = As-Long $preOutageA.sharedStatusSequence
$preOutageFence = As-Long $preOutageA.sharedStatusFence
Record "D7 pre-outage shared baseline" $preOutageConverged `
    "sequence=$preOutageSequence fence=$preOutageFence source=$($preOutageA.statusSource)/$($preOutageB.statusSource)"

Compose-Required @("stop", "redis") $true | Out-Null
Start-Sleep -Seconds 4

$systemA = Get-Json "backend" "http://127.0.0.1:8080/api/system-status"
$systemB = Get-Json "backend-2" "http://127.0.0.1:8080/api/system-status"
$adaptiveA = Get-Json "backend" "http://127.0.0.1:8080/api/adaptive/status"
$adaptiveB = Get-Json "backend-2" "http://127.0.0.1:8080/api/adaptive/status"
$fallbackValid = $null -ne $systemA -and $null -ne $systemB -and
    $systemA.store.available -eq $false -and $systemB.store.available -eq $false -and
    $adaptiveA.statusSource -eq "LOCAL_FALLBACK" -and $adaptiveB.statusSource -eq "LOCAL_FALLBACK"
Record "D7 Redis outage local fallback provenance" $fallbackValid `
    "store=$($systemA.store.available)/$($systemB.store.available) source=$($adaptiveA.statusSource)/$($adaptiveB.statusSource)"

$outageA = Send-Traffic "backend" 6 "smoke" $SmokeApiKey
$outageB = Send-Traffic "backend-2" 6 "smoke" $SmokeApiKey
$outageCodes = @($outageA + $outageB)
$outageServed = @($outageCodes | Where-Object { $_ -ne "200" -and $_ -ne "429" }).Count -eq 0 -and
    @($outageCodes | Where-Object { $_ -eq "200" }).Count -gt 0
Record "D7 configured OPEN fallback serves during outage" $outageServed `
    "backend=$($outageA -join ',') backend-2=$($outageB -join ',')"

Compose-Required @("start", "redis") $true | Out-Null
$redisRestored = Wait-Healthy "redis" 120
$reconciled = $false
$reconcileDetail = "shared status did not recover"
if ($redisRestored) {
    for ($i = 0; $i -lt 30; $i++) {
        $a = Get-Coordination "backend"
        $b = Get-Coordination "backend-2"
        if ($null -ne $a -and $null -ne $b) {
            $aSeq = As-Long $a.sharedStatusSequence
            $bSeq = As-Long $b.sharedStatusSequence
            $aFence = As-Long $a.sharedStatusFence
            $bFence = As-Long $b.sharedStatusFence
            $reconcileDetail = "seq=$aSeq/$bSeq fence=$aFence/$bFence source=$($a.statusSource)/$($b.statusSource) outbox=$($a.outboxPending)/$($b.outboxPending)"
            if ($a.statusSource -eq "REDIS_SHARED" -and $b.statusSource -eq "REDIS_SHARED" -and
                    $aSeq -ge $preOutageSequence -and $bSeq -ge $preOutageSequence -and
                    $aFence -ge $preOutageFence -and $bFence -ge $preOutageFence -and
                    (As-Long $a.outboxPending) -eq 0 -and (As-Long $b.outboxPending) -eq 0) {
                $reconciled = $true
                break
            }
        }
        Send-Traffic "backend" 4 "smoke" $SmokeApiKey | Out-Null
        Send-Traffic "backend-2" 4 "smoke" $SmokeApiKey | Out-Null
        Start-Sleep -Seconds 3
    }
}
Record "D7 Redis restoration and reconciliation" ($redisRestored -and $reconciled) $reconcileDetail

Write-Host ""
Write-Host "PHASE D VERIFICATION SUMMARY"
$results | ForEach-Object { Write-Host $_ }
Write-Host ""
if ($failed -gt 0) {
    Write-Host "$failed check(s) failed." -ForegroundColor Red
    exit 1
}
Write-Host "All Phase D checks passed."
