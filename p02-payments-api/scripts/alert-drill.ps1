# Alert drill: makes each 3 a.m. alert fire in the running stack, records when, then repairs the fault.
#   docker compose up -d
#   .\scripts\alert-drill.ps1          (about 20 minutes; leave the stack alone meanwhile)
#
# 1. PaymentsStuck. Core banking fails every call; one payment is accepted (202) and waits as RECEIVED.
#    Expected: pending once the payment has waited 10 minutes, firing 2 minutes later. Then core banking
#    recovers, the catch-up job finishes the payment, and the alert resolves.
# 2. PaymentSubmissionsFailing. The payments service is stopped. Expected: pending at the first failed
#    scrape, firing 5 minutes later. Then the service starts again and the alert resolves.
#
# The promtool tests (test-alerts.ps1) prove the rules' logic on made-up series; this drill proves the
# whole chain on the real stack: the service's metrics, the scrape, the recording and alert rules.
# Prints a timeline and writes results\alert-drill.md.
# Plain ASCII on purpose (Windows PowerShell 5.1 misreads UTF-8 without BOM).

. "$PSScriptRoot\common.ps1"
Set-Location $ProjectRoot
$secrets = Read-DotEnv
$prometheus = 'http://localhost:9090'
New-Item -ItemType Directory -Force (Join-Path $ProjectRoot 'results') | Out-Null
Wait-Http "$ManagementUrl/actuator/health/readiness"
Wait-Http "$prometheus/-/ready"

$timeline = New-Object System.Collections.Generic.List[string]
$Failures = 0 # steps that did not reach the expected state in time; the script exits 1 if any did
function Write-Event([Diagnostics.Stopwatch]$Clock, [string]$Text) {
    $line = '{0:mm\:ss}  {1}' -f $Clock.Elapsed, $Text
    $timeline.Add($line)
    Write-Host $line
}

# "inactive", "pending" or "firing", as Prometheus sees the alert now, with its description when firing.
function Get-AlertState([string]$Name) {
    $alerts = @((Invoke-RestMethod "$prometheus/api/v1/alerts").data.alerts | Where-Object { $_.labels.alertname -eq $Name })
    if ($alerts.Count -eq 0) { return [pscustomobject]@{ State = 'inactive'; Description = '' } }
    $firing = @($alerts | Where-Object { $_.state -eq 'firing' })
    $alert = if ($firing) { $firing[0] } else { $alerts[0] }
    return [pscustomobject]@{ State = $alert.state; Description = $alert.annotations.description }
}

# Polls every 5 s until the alert is in state $Until or $Limit seconds have passed; writes each change.
function Watch-Alert([Diagnostics.Stopwatch]$Clock, [string]$Name, [string]$Until, [int]$Limit) {
    $last = (Get-AlertState $Name).State
    $deadline = (Get-Date).AddSeconds($Limit)
    while ((Get-Date) -lt $deadline) {
        $now = Get-AlertState $Name
        if ($now.State -ne $last) {
            $detail = if ($now.State -eq 'firing') { ". $($now.Description)" } else { '' }
            Write-Event $Clock "$Name $($now.State)$detail"
            $last = $now.State
        }
        if ($last -eq $Until) { return $true }
        Start-Sleep -Seconds 5
    }
    Write-Event $Clock "$Name still $last after $Limit s: giving up"
    $script:Failures++
    return $false
}

function Set-Chaos([string]$FailureRate) {
    $r = Invoke-Api PUT "$CoreBankingUrl/admin/chaos" -Json ('{"delayMs":20,"jitterMs":10,"failureRate":' + $FailureRate + '}')
    if ($r.Status -ne 200) { throw "core banking chaos: HTTP $($r.Status)" }
}

foreach ($name in 'PaymentsStuck', 'PaymentSubmissionsFailing') {
    $state = (Get-AlertState $name).State
    if ($state -ne 'inactive') { throw "$name is $state before the drill: wait until it is inactive" }
}

# --- Drill 1 -----------------------------------------------------------------------------------------
Write-Host "`n== Drill 1: core banking down, a payment waits -> PaymentsStuck" -ForegroundColor Cyan
$timeline.Add('Drill 1: PaymentsStuck')
$clock = [Diagnostics.Stopwatch]::StartNew()
try {
    Set-Chaos '1.0'
    Write-Event $clock 'core banking fails every call (chaos failureRate 1.0)'
    $token = Get-AccessToken 'payments-client' $secrets['PAYMENTS_CLIENT_SECRET']
    # Synthetic demo account 3 (DemoData): funded EUR account at the made-up bank 99999.
    $payment = @{
        debtor                = @{ name = 'Demo Customer'; iban = 'FR7699999000010000000000309'; bic = 'LEDGFRPPXXX' }
        creditor              = @{ name = 'Bob Schmidt'; iban = 'DE59999999990000001001'; bic = 'TESTDEFFXXX' }
        instructedAmount      = @{ value = '7.00'; currency = 'EUR' }
        remittanceInformation = 'alert drill'
    } | ConvertTo-Json -Depth 5
    $r = Invoke-Api POST "$ApiUrl/payments" -Token $token -Json $payment -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() }
    if ($r.Status -ne 202) { throw "expected 202 while core banking is down, got $($r.Status): $($r.Body)" }
    $paymentId = $r.Json.paymentId
    Write-Event $clock "payment $paymentId accepted: 202, status $($r.Json.status)"
    $null = Watch-Alert $clock 'PaymentsStuck' 'firing' 900
} finally {
    Set-Chaos '0.0' # whatever happened, leave core banking healthy
}
Write-Event $clock 'core banking healthy again'
$watch = [Diagnostics.Stopwatch]::StartNew()
do {
    Start-Sleep -Seconds 2
    $status = "$(Invoke-Sql "select status from payment where id = '$paymentId'")".Trim()
} while ($status -in 'RECEIVED', '' -and $watch.Elapsed.TotalSeconds -lt 120)
Write-Event $clock "payment $paymentId now $status (moved on by the catch-up job)"
$null = Watch-Alert $clock 'PaymentsStuck' 'inactive' 120

# --- Drill 2 -----------------------------------------------------------------------------------------
Write-Host "`n== Drill 2: the payments service is stopped -> PaymentSubmissionsFailing" -ForegroundColor Cyan
$timeline.Add('Drill 2: PaymentSubmissionsFailing')
$clock = [Diagnostics.Stopwatch]::StartNew()
try {
    Invoke-Docker compose stop payments | Out-Null
    Write-Event $clock 'payments service stopped (docker compose stop payments)'
    $null = Watch-Alert $clock 'PaymentSubmissionsFailing' 'firing' 480
} finally {
    Invoke-Docker compose start payments | Out-Null
}
Write-Event $clock 'payments service started again'
Wait-Http "$ManagementUrl/actuator/health/readiness"
Write-Event $clock 'payments service ready'
$null = Watch-Alert $clock 'PaymentSubmissionsFailing' 'inactive' 120

$report = "# Alert drill ($(Get-Date -Format 'yyyy-MM-dd HH:mm'))`n`nmm:ss since the fault was made. Prometheus " +
    "evaluates the rules every 5 s; the backlog gauge is refreshed every 10 s.`n`n" + '```' + "`n" +
    ($timeline -join "`n") + "`n" + '```' + "`n"
$path = Join-Path $ProjectRoot 'results\alert-drill.md'
Set-Content -Path $path -Value $report -Encoding utf8
Write-Host "`nWritten to $path"
if ($Failures -gt 0) { Write-Host "$Failures step(s) did not reach the expected state" -ForegroundColor Red; exit 1 }
Write-Host 'Both alerts fired and resolved.' -ForegroundColor Green
exit 0
