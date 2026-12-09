# The load test of POST /payments (load\payments-load.js): a 20 s warm-up at 10/s, then 60 s at 50/s.
#   docker compose up -d
#   .\scripts\load-test.ps1               (about 2 minutes)
#   .\scripts\load-test.ps1 -Rate 100     (another rate)
# Prints the latency callers saw (k6), the service's own view of the same minute (Prometheus), and what
# became of the payments (database). Writes results\load-test.md.
# Plain ASCII on purpose (Windows PowerShell 5.1 misreads UTF-8 without BOM).
param([int]$Rate = 50, [int]$Seconds = 60)

. "$PSScriptRoot\common.ps1"
Set-Location $ProjectRoot
$secrets = Read-DotEnv
New-Item -ItemType Directory -Force (Join-Path $ProjectRoot 'results') | Out-Null
Wait-Http "$ManagementUrl/actuator/health/readiness"
$prometheus = 'http://localhost:9090'

# One instant query; returns the first value as a number, or $null when there is no data.
function Get-PromValue([string]$Query) {
    $result = (Invoke-RestMethod "$prometheus/api/v1/query?query=$([uri]::EscapeDataString($Query))").data.result
    if ($result) { return [double]$result[0].value[1] } else { return $null }
}

$run = Get-Date -Format 'yyyyMMdd-HHmmss'
$env:TOKEN = Get-AccessToken 'payments-client' $secrets['PAYMENTS_CLIENT_SECRET']
Write-Host "Load test ${run}: 20 s warm-up at 10/s, then $Seconds s at $Rate/s" -ForegroundColor Cyan
# The token goes in through the environment (-e TOKEN), never on the command line. Not Invoke-Docker: k6
# exits with 99 when a threshold fails, and that is a result to report, not a reason to stop.
$previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & docker compose --profile tools run --rm --no-deps -e TOKEN -e "RUN=$run" -e "RATE=$Rate" -e "DURATION=$($Seconds)s" `
        k6 run --quiet /load/payments-load.js 2>&1 | ForEach-Object { Write-Host "$_" }
    $k6Exit = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $previous
    Remove-Item Env:TOKEN
}
$k6 = Get-Content (Join-Path $ProjectRoot 'results\load-test.json') -Raw | ConvertFrom-Json

# The service's view of the measured minute. Prometheus scrapes every 5 s: wait for the last scrape.
Start-Sleep -Seconds 6
$window = "[$($Seconds)s]"
$post = 'job="payments", method="POST", uri="/payments"'
$server = [ordered]@{
    p95Ms       = 1000 * (Get-PromValue "histogram_quantile(0.95, sum by (le) (increase(http_server_requests_seconds_bucket{$post}$window)))")
    busyMax     = Get-PromValue "max_over_time(tomcat_threads_busy_threads{job=`"payments`"}$window)"
    waitingMax  = Get-PromValue "max_over_time(payments_waiting{job=`"payments`"}$window)"
    conflicts   = Get-PromValue "sum(increase(payments_booking_conflicts_total{job=`"payments`"}$window))"
    corePerCall = 1000 * (Get-PromValue ("sum(increase(payments_corebanking_requests_seconds_sum{job=`"payments`"}$window))" +
                  " / sum(increase(payments_corebanking_requests_seconds_count{job=`"payments`"}$window))"))
}

# What became of the payments: all should end BOOKED (a booking that lost every optimistic-locking retry is
# left VALIDATED and booked by the catch-up job within about 30 s).
$sql = "select status, count(*) from payment where remittance_information = 'load test $run' group by status order by status"
$watch = [Diagnostics.Stopwatch]::StartNew()
do {
    $rows = @(Invoke-Sql $sql)
    $unfinished = @($rows | Where-Object { $_ -match '^(RECEIVED|VALIDATED) ' }).Count
    if ($unfinished -eq 0) { break }
    Start-Sleep -Seconds 2
} while ($watch.Elapsed.TotalSeconds -lt 90)
$statuses = ($rows | ForEach-Object { $_ -replace ' ', ': ' }) -join ', '

$m = $k6.measured
$report = @"
# Load test of POST /payments ($run)

Measured phase: $Seconds s at $Rate payments/s, after a 20 s warm-up at 10/s (not counted). k6 runs inside
the Compose network; core banking (the fake) answers in 20 to 30 ms. Laptop, all containers on one machine.

| Caller side (k6) | |
|---|---|
| Requests | $($m.requests), failed $([math]::Round(100 * $m.failedRate, 2)) %, dropped $($k6.droppedIterations) |
| Median | $([math]::Round($m.medianMs, 1)) ms |
| p90 | $([math]::Round($m.p90Ms, 1)) ms |
| **p95** | **$([math]::Round($m.p95Ms, 1)) ms** |
| p99 | $([math]::Round($m.p99Ms, 1)) ms |
| Max | $([math]::Round($m.maxMs, 1)) ms |
| Answers, both phases | $($k6.allPhases.booked) booked (201), $($k6.allPhases.acceptedWaiting) accepted and waiting (202) |
| Thresholds (p95 < 500 ms, < 1 % failed) | $(if ($k6.thresholdsPassed) { 'passed' } else { 'FAILED' }) |

| Service side (Prometheus, last $Seconds s) | |
|---|---|
| p95 estimated from the latency buckets | $([math]::Round($server.p95Ms, 1)) ms |
| Request threads busy, max | $($server.busyMax) of 40 |
| Payments waiting, max | $($server.waitingMax) |
| Optimistic-locking conflicts retried | $($server.conflicts) |
| Core banking, mean time per call | $([math]::Round($server.corePerCall, 1)) ms |

Payments of this run in the database afterwards: $statuses.
"@
$path = Join-Path $ProjectRoot 'results\load-test.md'
Set-Content -Path $path -Value $report -Encoding utf8
Write-Host ""
Write-Host $report
Write-Host "Written to $path"
if ($k6Exit -ne 0) { Write-Host "k6 exit code $k6Exit (a threshold failed)" -ForegroundColor Yellow; exit 1 }
