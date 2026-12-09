# Helpers shared by the scripts in this folder. Dot-source it: . "$PSScriptRoot\common.ps1"
# Works in Windows PowerShell 5.1 and PowerShell 7. Plain ASCII on purpose (5.1 misreads UTF-8 without BOM).

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http

$script:ProjectRoot = Split-Path -Parent $PSScriptRoot
$script:ApiUrl = 'http://localhost:8080'
$script:ManagementUrl = 'http://localhost:9091'
$script:KeycloakUrl = 'http://localhost:8180'
$script:CoreBankingUrl = 'http://localhost:8099'
$script:Http = [System.Net.Http.HttpClient]::new()
$script:Http.Timeout = [TimeSpan]::FromSeconds(30)

# Reads KEY=VALUE lines from .env (the file docker compose uses), so scripts and containers share secrets.
function Read-DotEnv {
    $path = Join-Path $script:ProjectRoot '.env'
    if (-not (Test-Path $path)) { throw ".env not found: run  Copy-Item .env.example .env  in $script:ProjectRoot first" }
    $values = @{}
    foreach ($line in Get-Content $path) {
        if ($line -match '^\s*([A-Z0-9_]+)=(.*)$') { $values[$Matches[1]] = $Matches[2].Trim() }
    }
    return $values
}

# Client-credentials grant: the client proves who it is with its secret and gets a short-lived JWT.
function Get-AccessToken([string]$ClientId, [string]$Secret) {
    $body = @{ grant_type = 'client_credentials'; client_id = $ClientId; client_secret = $Secret }
    $uri = "$script:KeycloakUrl/realms/payments/protocol/openid-connect/token"
    return (Invoke-RestMethod -Method Post -Uri $uri -Body $body).access_token
}

# The claims inside a JWT (its middle part is base64url-encoded JSON). For display only: no checks.
function Get-TokenClaims([string]$Token) {
    $payload = $Token.Split('.')[1].Replace('-', '+').Replace('_', '/')
    switch ($payload.Length % 4) { 2 { $payload += '==' } 3 { $payload += '=' } }
    return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($payload)) | ConvertFrom-Json
}

# One HTTP call. Returns status, headers and body, and never throws on 4xx/5xx (those are results here).
function Invoke-Api {
    param(
        [Parameter(Mandatory)][string]$Method,
        [Parameter(Mandatory)][string]$Url,
        [string]$Token,
        [string]$Json,
        [hashtable]$Headers = @{}
    )
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $Url)
    if ($Token) { $request.Headers.Authorization = [System.Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $Token) }
    foreach ($name in $Headers.Keys) { [void]$request.Headers.TryAddWithoutValidation($name, [string]$Headers[$name]) }
    if ($Json) { $request.Content = [System.Net.Http.StringContent]::new($Json, [Text.Encoding]::UTF8, 'application/json') }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $response = $script:Http.SendAsync($request).GetAwaiter().GetResult()
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $watch.Stop()
    $headerMap = @{}
    foreach ($h in $response.Headers) { $headerMap[$h.Key] = ($h.Value -join ', ') }
    foreach ($h in $response.Content.Headers) { $headerMap[$h.Key] = ($h.Value -join ', ') }
    return [pscustomobject]@{
        Status  = [int]$response.StatusCode
        Headers = $headerMap
        Body    = $body
        Json    = $(if ($body -and $body.TrimStart().StartsWith('{')) { $body | ConvertFrom-Json } else { $null })
        Millis  = $watch.ElapsedMilliseconds
    }
}

# Polls a URL until it answers 200 or the time runs out.
function Wait-Http([string]$Url, [int]$Seconds = 120) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = $script:Http.GetAsync($Url).GetAwaiter().GetResult()
            if ([int]$r.StatusCode -eq 200) { return }
        } catch { }
        Start-Sleep -Seconds 2
    }
    throw "$Url did not answer 200 within $Seconds s (is the stack up? docker compose ps)"
}

# Runs one SQL statement in the Compose PostgreSQL; returns the rows as lines, columns separated by a space.
function Invoke-Sql([string]$Sql) {
    Push-Location $script:ProjectRoot
    try { Invoke-Docker compose exec -T postgres psql -U payments -d payments -tA -F ' ' -c $Sql }
    finally { Pop-Location }
}

# Runs the end-of-day job once (the "eod" service) and returns its exit code and output lines. Not
# Invoke-Docker: exit code 3 ("closed, payments still waiting") is an answer here, not a failure.
function Invoke-EndOfDay {
    Push-Location $script:ProjectRoot
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $lines = & docker compose --profile tools run --rm eod 2>&1 | ForEach-Object { "$_" }
        return [pscustomobject]@{ Code = $LASTEXITCODE; Lines = $lines }
    } finally {
        $ErrorActionPreference = $previous
        Pop-Location
    }
}

# Runs docker with the given arguments and throws if it fails. Docker writes its progress lines to stderr;
# Windows PowerShell 5.1 turns redirected stderr lines into errors (which stop a script running with
# ErrorActionPreference Stop), so here they are passed on as plain text instead.
function Invoke-Docker {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & docker @args 2>&1 | ForEach-Object { "$_" }
    } finally {
        $ErrorActionPreference = $previous
    }
    if ($LASTEXITCODE -ne 0) { throw "docker $($args -join ' ') failed with exit code $LASTEXITCODE" }
}

# Prints one line per call: what was sent and what came back. $Expected may list choices: '201|202'.
function Write-Call([string]$Label, $Result, [string]$Expected) {
    $mark = if ([string]$Result.Status -match "^($Expected)$") { 'ok ' } else { 'BAD' }
    Write-Host ("[{0}] {1,-58} -> {2} ({3} ms)" -f $mark, $Label, $Result.Status, $Result.Millis)
    if ($mark -eq 'BAD') { Write-Host "      expected $Expected, body: $($Result.Body)" -ForegroundColor Yellow; $script:Failures++ }
}
$script:Failures = 0
