# The circuit-breaker experiment: reproduce a cascading failure, then show the breaker preventing it.
#   docker compose up -d                    (the stack running, jars built)
#   .\scripts\breaker-experiment.ps1        (about 6 minutes)
#
# The same test runs twice, first with the breaker off, then on. For $Seconds seconds core banking answers
# in $CoreDelayMs ms (after our 2 s timeout) while payments arrive at $PostRate/s and reads of one payment
# at $GetRate/s. k6 (load\breaker-experiment.js) measures what callers see and samples the busy request
# threads. This script restarts the service with the breaker setting, reads the service's own counters
# afterwards, and writes the comparison to results\breaker-experiment.md.
# Plain ASCII on purpose (Windows PowerShell 5.1 misreads UTF-8 without BOM).
param(
    [int]$Seconds = 60,
    [int]$PostRate = 20,
    [int]$GetRate = 5,
    [int]$CoreDelayMs = 3000
)

. "$PSScriptRoot\common.ps1"
Set-Location $ProjectRoot
$secrets = Read-DotEnv
New-Item -ItemType Directory -Force (Join-Path $ProjectRoot 'results') | Out-Null

# The breaker setting is read at startup, so each mode gets a fresh container (and fresh counters).
function Restart-Payments([string]$BreakerEnabled) {
    $env:PAYMENTS_CIRCUIT_BREAKER_ENABLED = $BreakerEnabled
    Invoke-Docker compose up -d --no-deps payments | ForEach-Object { Write-Host $_ }
    Start-Sleep -Seconds 3
    Wait-Http "$ManagementUrl/actuator/health/readiness"
}

function Get-Metrics { return (Invoke-Api GET "$ManagementUrl/actuator/prometheus").Body }

# Adds up every series of a metric in the Prometheus text format, optionally only lines matching $Filter.
function Get-MetricSum([string]$Text, [string]$Name, [string]$Filter = '') {
    $total = 0.0
    foreach ($line in ($Text -split "`n")) {
        if ($line -match "^$Name(\{[^}]*\})? ([0-9.eE+-]+)") {
            $value = [double]$Matches[2]
            if (-not $Filter -or $line -match $Filter) { $total += $value }
        }
    }
    return $total
}

function Get-PaymentCounts([string]$Run) {
    $sql = "select status, count(*) from payment where remittance_information = 'breaker experiment $Run' group by status"
    $counts = @{ RECEIVED = 0; VALIDATED = 0; BOOKED = 0; REJECTED = 0 }
    foreach ($row in (Invoke-Docker compose exec -T postgres psql -U payments -d payments -tA -F ' ' -c $sql)) {
        if ($row -match '^(\w+) (\d+)$') { $counts[$Matches[1]] = [int]$Matches[2] }
    }
    return $counts
}

# Waits until $Condition is true, checking every $Every seconds; returns the seconds it took, or -1.
function Wait-Until([scriptblock]$Condition, [int]$Limit, [int]$Every = 1) {
    $watch = [Diagnostics.Stopwatch]::StartNew()
    while ($watch.Elapsed.TotalSeconds -lt $Limit) {
        if (& $Condition) { return [math]::Round($watch.Elapsed.TotalSeconds) }
        Start-Sleep -Seconds $Every
    }
    return -1
}

$results = @{}
foreach ($mode in @('off', 'on')) {
    Write-Host "`n===== Circuit breaker $($mode.ToUpper()) =====" -ForegroundColor Cyan
    Restart-Payments $(if ($mode -eq 'on') { 'true' } else { 'false' })
    $run = "$mode-$(Get-Date -Format 'HHmmss')"
    $env:TOKEN = Get-AccessToken 'payments-client' $secrets['PAYMENTS_CLIENT_SECRET']

    # The token goes in through the environment (-e TOKEN), not the command line.
    Invoke-Docker compose --profile tools run --rm --no-deps -e TOKEN -e "MODE=$mode" -e "RUN=$run" -e "DURATION=$($Seconds)s" `
        -e "POST_RATE=$PostRate" -e "GET_RATE=$GetRate" -e "CORE_DELAY_MS=$CoreDelayMs" k6 run --quiet /load/breaker-experiment.js |
        Where-Object { $_ -notmatch 'Request Failed' } | ForEach-Object { Write-Host $_ }  # one warning per timeout: k6 counts them anyway
    $loadEnded = [Diagnostics.Stopwatch]::StartNew()

    # Requests whose callers gave up may still be queued in the service: they are still worked on.
    $busyFor = Wait-Until {
        [double](Get-MetricSum (Get-Metrics) 'tomcat_threads_busy_threads' 'name="http-nio-8080"') -eq 0
    } -Limit 600
    $metrics = Get-Metrics
    $k6 = Get-Content (Join-Path $ProjectRoot "results\breaker-$mode.json") -Raw | ConvertFrom-Json
    $transitions = @(Invoke-Docker compose logs payments --no-log-prefix | Select-String 'circuit breaker: State transition').Count
    $stats = [ordered]@{
        k6               = $k6
        coreCalls        = Get-MetricSum $metrics 'payments_corebanking_requests_seconds_count'
        coreTimeouts     = Get-MetricSum $metrics 'payments_corebanking_requests_seconds_count' 'outcome="timeout"'
        notPermitted     = Get-MetricSum $metrics 'resilience4j_circuitbreaker_not_permitted_calls_total'
        transitions      = $transitions
        busyAfterSeconds = $busyFor
    }
    # Payments left RECEIVED (no answer from core banking) wait for the catch-up job: 30 s lease, then 2 s runs.
    $stats.waitingAtEnd = (Get-PaymentCounts $run).RECEIVED
    $drained = Wait-Until { (Get-PaymentCounts $run).RECEIVED -eq 0 } -Limit 600 -Every 2
    $stats.drainSeconds = if ($drained -ge 0) { [math]::Round($loadEnded.Elapsed.TotalSeconds) } else { -1 }
    $stats.final = Get-PaymentCounts $run
    # Every payment of this run, minus the one created by k6's setup, minus those whose caller got 201/202:
    # payments that exist although their caller saw a timeout or an error.
    $created = ($stats.final.Values | Measure-Object -Sum).Sum - 1
    $stats.createdAfterGivingUp = [math]::Max(0, $created - ($k6.posts.sent - $k6.posts.errors))
    $results[$mode] = $stats
    Write-Host ("  service counters: {0} core banking calls ({1} timed out), {2} refused by the open breaker, {3} breaker transitions" -f `
            $stats.coreCalls, $stats.coreTimeouts, $stats.notPermitted, $stats.transitions)
    Write-Host ("  service idle {0} s after k6 finished; {1} payments waiting, all moved on {2} s after k6 finished" -f `
            $busyFor, $stats.waitingAtEnd, $stats.drainSeconds)
    Write-Host ("  payments of this run now: {0}" -f (($stats.final.GetEnumerator() | Sort-Object Name | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', '))
}

# Back to normal: breaker on.
Restart-Payments 'true'
Remove-Item Env:\PAYMENTS_CIRCUIT_BREAKER_ENABLED, Env:\TOKEN -ErrorAction SilentlyContinue

function Format-Calls($s) {
    return "{0} of {1} ({2:N1} %)" -f $s.errors, $s.sent, (100 * $s.errorRate)
}
function Format-Latency($s) {
    return "{0:N0} / {1:N0} ms" -f $s.p95Ms, $s.medianMs
}
function Format-Final($counts) {
    return (($counts.GetEnumerator() | Where-Object { $_.Value -gt 0 } | Sort-Object Name | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', ')
}
$off = $results['off']; $on = $results['on']
$rows = @(
    @('Requests sent: payments / reads (not sent: k6 out of users)',
        ("{0} / {1} ({2})" -f $off.k6.posts.sent, $off.k6.reads.sent, $off.k6.droppedIterations),
        ("{0} / {1} ({2})" -f $on.k6.posts.sent, $on.k6.reads.sent, $on.k6.droppedIterations)),
    @('POST /payments: errors (no answer within 10 s, or 5xx)', (Format-Calls $off.k6.posts), (Format-Calls $on.k6.posts)),
    @('POST /payments: p95 / median', (Format-Latency $off.k6.posts), (Format-Latency $on.k6.posts)),
    @('GET /payments/{id}, which never calls core banking: errors', (Format-Calls $off.k6.reads), (Format-Calls $on.k6.reads)),
    @('GET /payments/{id}: p95 / median', (Format-Latency $off.k6.reads), (Format-Latency $on.k6.reads)),
    @('Busy request threads (of 40): average / median / max',
        ("{0:N1} / {1:N0} / {2:N0}" -f $off.k6.busyThreads.average, $off.k6.busyThreads.median, $off.k6.busyThreads.max),
        ("{0:N1} / {1:N0} / {2:N0}" -f $on.k6.busyThreads.average, $on.k6.busyThreads.median, $on.k6.busyThreads.max)),
    @('Calls that reached core banking (of which timed out)', ("{0} ({1})" -f $off.coreCalls, $off.coreTimeouts), ("{0} ({1})" -f $on.coreCalls, $on.coreTimeouts)),
    @('Calls refused at once by the open breaker', 'n/a', [string]$on.notPermitted),
    @('Breaker state changes', 'n/a', [string]$on.transitions),
    @('Payments created although their caller saw an error', [string]$off.createdAfterGivingUp, [string]$on.createdAfterGivingUp),
    @('Payments still waiting (RECEIVED) when the load ended', [string]$off.waitingAtEnd, [string]$on.waitingAtEnd),
    @('Seconds until the catch-up job had moved them all on', [string]$off.drainSeconds, [string]$on.drainSeconds),
    @('Payments of the run at the end', (Format-Final $off.final), (Format-Final $on.final))
)
$table = @('| Measure | Breaker off | Breaker on |', '|---|---|---|') + ($rows | ForEach-Object { "| $($_[0]) | $($_[1]) | $($_[2]) |" })
$report = @(
    '# Circuit-breaker experiment',
    '',
    ("Measured {0} by scripts/breaker-experiment.ps1: {1} s per mode, {2} payments/s and {3} reads/s, " -f (Get-Date -Format 'yyyy-MM-dd HH:mm'), $Seconds, $PostRate, $GetRate) +
    ("core banking answering in {0} ms (the client gives up after 2 s and retries once), 40 request threads." -f $CoreDelayMs),
    ''
) + $table
$path = Join-Path $ProjectRoot 'results\breaker-experiment.md'
$report | Set-Content -Path $path -Encoding utf8
Write-Host ""
$table | ForEach-Object { Write-Host $_ }
Write-Host "`nWritten to $path"
