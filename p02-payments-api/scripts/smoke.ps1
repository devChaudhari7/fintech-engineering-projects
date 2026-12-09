# A guided tour of the running stack: tokens from Keycloak, the main success and error cases, the
# events, the end-of-day job, and the monitoring (Prometheus, alert rules, Grafana).
#   docker compose up -d
#   .\scripts\smoke.ps1
# Every line shows the call, the HTTP status and the time. The script exits 1 if any status is unexpected.

. "$PSScriptRoot\common.ps1"

$secrets = Read-DotEnv
Wait-Http "$ManagementUrl/actuator/health/readiness"
Wait-Http "$KeycloakUrl/realms/payments/.well-known/openid-configuration"

Write-Host "`n== Tokens (client-credentials grant from Keycloak)"
$writer = Get-AccessToken 'payments-client' $secrets['PAYMENTS_CLIENT_SECRET']
$reader = Get-AccessToken 'payments-reader' $secrets['PAYMENTS_READER_SECRET']
foreach ($t in @($writer, $reader)) {
    $c = Get-TokenClaims $t
    Write-Host ("  azp={0}  scope='{1}'  aud={2}  iss={3}  expires in {4} s" -f $c.azp, $c.scope, ($c.aud -join ','),
            $c.iss, ($c.exp - [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()))
}

# Synthetic demo accounts (see DemoData): a made-up bank, valid check digits.
#   FR..0115 = demo account 1 (EUR 1,000,000)   FR..3704 = account 37 (EUR 50.00)   FR..4092 = not held here
#   FR..3801 = account 38, blocked in core banking   FR..3995 = account 39, closed in core banking
function New-Payment([string]$DebtorIban, [string]$Amount) {
    return @{
        debtor                = @{ name = 'Alice Martin'; iban = $DebtorIban; bic = 'LEDGFRPPXXX' }
        creditor              = @{ name = 'Bob Schmidt'; iban = 'DE59999999990000001001'; bic = 'TESTDEFFXXX' }
        instructedAmount      = @{ value = $Amount; currency = 'EUR' }
        remittanceInformation = 'Invoice 2026-0042'
    } | ConvertTo-Json -Depth 5
}
function New-Key { return [guid]::NewGuid().ToString() }
$payment = New-Payment 'FR76 9999 9000 0100 0000 0000 115' '125.50'

Write-Host "`n== Submit and read a payment"
$key = New-Key
$created = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $payment -Headers @{ 'Idempotency-Key' = $key }
Write-Call 'POST /payments (201 booked, or 202 after the 16:00 cut-off)' $created '201|202'
Write-Host ("      status={0} executionDate={1} Location={2} X-Correlation-Id={3}" -f $created.Json.status,
        $created.Json.executionDate, $created.Headers['Location'], $created.Headers['X-Correlation-Id'])
$location = $created.Headers['Location']
$read = Invoke-Api GET "$ApiUrl$location" -Token $reader
Write-Call "GET it as another client (not its payment)" $read '404'
$own = Invoke-Api GET "$ApiUrl$location" -Token $writer
Write-Call "GET it as the owner" $own '200'

Write-Host "`n== Idempotency"
$again = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $payment -Headers @{ 'Idempotency-Key' = $key }
Write-Call 'POST again with the same key and body: the stored answer' $again ([string]$created.Status)
Write-Host ("      Idempotent-Replayed={0}  same paymentId={1}  same body={2}" -f $again.Headers['Idempotent-Replayed'],
        ($again.Json.paymentId -eq $created.Json.paymentId), ($again.Body -eq $created.Body))
$other = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000000115' '99.00') -Headers @{ 'Idempotency-Key' = $key }
Write-Call 'POST again with the same key and another amount' $other '409'
Write-Host "      code=$($other.Json.code)"

Write-Host "`n== Rejections carry ISO 20022 reason codes"
# Core banking is asked on arrival, so a blocked or closed account is refused at once (422), at any hour.
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000003801' '10.00') -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST from an account core banking has blocked' $r '422'
Write-Host "      statusReason=$($r.Json.statusReason)"
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000003995' '10.00') -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST from an account core banking has closed' $r '422'
Write-Host "      statusReason=$($r.Json.statusReason)"
# Funds and the account's existence here are checked when booking. Before the cut-off that is at once
# (422); after it, nothing is booked until the next business day, so these are accepted (202) and fail then.
$booksNow = $created.Status -eq 201
$rejected = if ($booksNow) { '422' } else { '202' }
if (-not $booksNow) { Write-Host "      (after the cut-off: the next two wait for the next business day instead of failing now)" }
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000003704' '50.01') -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST EUR 50.01 from an account holding EUR 50.00' $r $rejected
if ($r.Json.statusReason) { Write-Host "      statusReason=$($r.Json.statusReason)  Location=$($r.Headers['Location'])" }
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000004092' '10.00') -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST from a valid IBAN that this bank does not hold' $r $rejected
if ($r.Json.statusReason) { Write-Host "      statusReason=$($r.Json.statusReason)" }

Write-Host "`n== Core banking outage: the payment waits, then the catch-up job finishes it"
$chaos = Invoke-Api PUT "$CoreBankingUrl/admin/chaos" -Json '{"delayMs":20,"jitterMs":10,"failureRate":1.0}'
Write-Call 'PUT core banking chaos: every call fails (503)' $chaos '200'
try {
    $r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json (New-Payment 'FR7699999000010000000000212' '15.00') -Headers @{ 'Idempotency-Key' = (New-Key) }
    Write-Call 'POST while core banking is down: accepted, not checked yet' $r '202'
    Write-Host "      status=$($r.Json.status)"
} finally {
    $chaos = Invoke-Api PUT "$CoreBankingUrl/admin/chaos" -Json '{"delayMs":20,"jitterMs":10,"failureRate":0.0}'
    Write-Call 'PUT core banking chaos: healthy again' $chaos '200'
}
# The job leaves a payment alone for the 30 s idempotency lease (its request might still be running); it
# looks for waiting payments every 2 s.
$waited = [Diagnostics.Stopwatch]::StartNew()
$finalState = if ($booksNow) { 'BOOKED' } else { 'VALIDATED' }
do {
    Start-Sleep -Seconds 2
    $later = Invoke-Api GET "$ApiUrl$($r.Headers['Location'])" -Token $writer
} while ($later.Json.status -eq 'RECEIVED' -and $waited.Elapsed.TotalSeconds -lt 60)
Write-Call "GET it again until the catch-up job has moved it on" $later '200'
$mark = if ($later.Json.status -eq $finalState) { 'ok ' } else { $Failures++; 'BAD' }
Write-Host ("[{0}] status={1} after {2:N0} s (expected {3})" -f $mark, $later.Json.status, $waited.Elapsed.TotalSeconds, $finalState)

Write-Host "`n== Errors are RFC 9457 problem details"
$bad = $payment.Replace('DE59999999990000001001', 'DE59999999990000001002').Replace('"125.50"', '"12.345"')
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $bad -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST with a bad IBAN checksum and 3 decimals for EUR' $r '400'
$r.Json.errors | ForEach-Object { Write-Host "      $($_.pointer): $($_.detail)" }
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $payment
Write-Call 'POST without an Idempotency-Key' $r '400'
$r = Invoke-Api POST "$ApiUrl/payments" -Json $payment -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST without a token' $r '401'
Write-Host "      WWW-Authenticate: $($r.Headers['WWW-Authenticate'])  code=$($r.Json.code)"
$r = Invoke-Api POST "$ApiUrl/payments" -Token $reader -Json $payment -Headers @{ 'Idempotency-Key' = (New-Key) }
Write-Call 'POST with the read-only client' $r '403'
Write-Host "      code=$($r.Json.code)  correlationId=$($r.Json.correlationId)"

Write-Host "`n== Events: every payment above wrote a PaymentCreated event into the outbox, in its own transaction"
# The relay sends the outbox to Kafka every 500 ms; the reporting consumer counts each event once.
$watch = [Diagnostics.Stopwatch]::StartNew()
do {
    $row = (Invoke-Sql ("select (select count(*) from outbox_event), (select count(*) from outbox_event" +
            " where published_at is null), (select coalesce(sum(payment_count), 0) from payment_daily_totals)")) -split ' '
    $events, $pending, $counted = [int]$row[0], [int]$row[1], [int]$row[2]
    if ($pending -eq 0 -and $counted -eq $events) { break }
    Start-Sleep -Milliseconds 500
} while ($watch.Elapsed.TotalSeconds -lt 30)
$mark = if ($pending -eq 0 -and $counted -eq $events) { 'ok ' } else { $Failures++; 'BAD' }
Write-Host ("[{0}] outbox: {1} event(s), {2} not sent yet; the daily totals count {3} payment(s)" -f $mark, $events,
        $pending, $counted)
Write-Host "      The first event on the topic, read with Kafka's own console consumer (headers, key, value):"
Push-Location $ProjectRoot
try {
    Invoke-Docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:19092 `
            --topic payments.payment-created --from-beginning --max-messages 1 --timeout-ms 15000 `
            --property print.headers=true --property print.key=true |
        Where-Object { $_ -match 'PaymentCreated' } | ForEach-Object { Write-Host "      $_" }
} finally { Pop-Location }

Write-Host "`n== End of day: the same image as a one-shot batch job (scheduled after the 16:00 cut-off; run now as a demo)"
foreach ($run in 'first run', 'second run for the same date') {
    $eod = Invoke-EndOfDay
    $eod.Lines | Where-Object { $_.StartsWith('{') } | ForEach-Object { ($_ | ConvertFrom-Json).message } |
        Where-Object { $_ -like 'end of day*' } | ForEach-Object { Write-Host "      $_" }
    $mark = if ($eod.Code -in 0, 3) { 'ok ' } else { $Failures++; 'BAD' }
    Write-Host ("[{0}] {1}: exit code {2}  (0 day closed, 3 closed but payments still waiting, 1 failed)" -f $mark,
            $run, $eod.Code)
}

Write-Host "`n== Observability: Prometheus scrapes both services and evaluates the alert rules; Grafana shows them"
$prometheus = 'http://localhost:9090'
$grafana = 'http://localhost:3000'
Wait-Http "$prometheus/-/ready"
foreach ($target in (Invoke-RestMethod "$prometheus/api/v1/targets").data.activeTargets) {
    $mark = if ($target.health -eq 'up') { 'ok ' } else { $Failures++; 'BAD' }
    Write-Host ("[{0}] Prometheus scrapes {1,-14} {2}" -f $mark, $target.labels.job, $target.health)
}
foreach ($rule in (Invoke-RestMethod "$prometheus/api/v1/rules?type=alert").data.groups.rules) {
    $mark = if ($rule.health -eq 'ok') { 'ok ' } else { $Failures++; 'BAD' }
    Write-Host ("[{0}] alert rule {1,-25} loaded, now {2}" -f $mark, $rule.name, $rule.state)
}
# The two backlogs the database knows (BacklogMetrics), as Prometheus has them now.
foreach ($q in @(@('payments waiting (due, not booked)', 'max(payments_waiting{job="payments"})'),
                 @('events not on Kafka yet', 'max(payments_outbox_pending{job="payments"})'))) {
    $result = (Invoke-RestMethod "$prometheus/api/v1/query?query=$([uri]::EscapeDataString($q[1]))").data.result
    Write-Host ("      {0}: {1}" -f $q[0], $(if ($result) { $result[0].value[1] } else { 'no data yet' }))
}
Wait-Http "$grafana/api/health"
$board = Invoke-RestMethod "$grafana/api/dashboards/uid/payments"
$mark = if ($board.dashboard.title -eq 'Payments service') { 'ok ' } else { $Failures++; 'BAD' }
Write-Host ("[{0}] Grafana dashboard '{1}', {2} panels, no login needed: {3}/d/payments" -f $mark,
        $board.dashboard.title, @($board.dashboard.panels | Where-Object { $_.type -ne 'row' }).Count, $grafana)

Write-Host ""
if ($Failures -gt 0) { Write-Host "$Failures unexpected result(s)" -ForegroundColor Red; exit 1 }
Write-Host "All calls returned the expected status." -ForegroundColor Green
