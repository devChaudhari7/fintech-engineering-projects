# A guided tour of the running API: tokens from Keycloak, then the main success and error cases.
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

# Synthetic accounts (made-up bank codes, valid check digits).
$payment = @{
    debtor                = @{ name = 'Alice Martin'; iban = 'FR76 9999 9000 0100 0000 0000 115'; bic = 'LEDGFRPPXXX' }
    creditor              = @{ name = 'Bob Schmidt'; iban = 'DE59999999990000001001'; bic = 'TESTDEFFXXX' }
    instructedAmount      = @{ value = '125.50'; currency = 'EUR' }
    remittanceInformation = 'Invoice 2026-0042'
} | ConvertTo-Json -Depth 5

Write-Host "`n== Submit and read a payment"
$key = [guid]::NewGuid().ToString()
$created = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $payment -Headers @{ 'Idempotency-Key' = $key }
Write-Call 'POST /payments' $created '202'
Write-Host ("      status={0} executionDate={1} Location={2} X-Correlation-Id={3}" -f $created.Json.status,
        $created.Json.executionDate, $created.Headers['Location'], $created.Headers['X-Correlation-Id'])
$location = $created.Headers['Location']
$read = Invoke-Api GET "$ApiUrl$location" -Token $reader
Write-Call "GET $location as another client (not its payment)" $read '404'
$own = Invoke-Api GET "$ApiUrl$location" -Token $writer
Write-Call "GET $location as the owner" $own '200'

Write-Host "`n== Errors are RFC 9457 problem details"
$bad = $payment.Replace('DE59999999990000001001', 'DE59999999990000001002').Replace('"125.50"', '"12.345"')
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $bad -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() }
Write-Call 'POST with a bad IBAN checksum and 3 decimals for EUR' $r '400'
$r.Json.errors | ForEach-Object { Write-Host "      $($_.pointer): $($_.detail)" }
$r = Invoke-Api POST "$ApiUrl/payments" -Token $writer -Json $payment
Write-Call 'POST without an Idempotency-Key' $r '400'
$r = Invoke-Api POST "$ApiUrl/payments" -Json $payment -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() }
Write-Call 'POST without a token' $r '401'
Write-Host "      WWW-Authenticate: $($r.Headers['WWW-Authenticate'])  code=$($r.Json.code)"
$r = Invoke-Api POST "$ApiUrl/payments" -Token $reader -Json $payment -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() }
Write-Call 'POST with the read-only client' $r '403'
Write-Host "      code=$($r.Json.code)  correlationId=$($r.Json.correlationId)"

Write-Host ""
if ($Failures -gt 0) { Write-Host "$Failures unexpected result(s)" -ForegroundColor Red; exit 1 }
Write-Host "All calls returned the expected status." -ForegroundColor Green
