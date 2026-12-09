# Tests the Prometheus setup without starting the stack, with promtool (it comes with the Prometheus image,
# so nothing needs installing):
#   .\scripts\test-alerts.ps1              config and rules are valid, and the alerts behave as
#                                          infra\prometheus\alerts.test.yml says (a few seconds)
#   .\scripts\test-alerts.ps1 -Mutations   also breaks the rules on purpose, one way at a time, and checks
#                                          that a test fails each time: proof the tests guard each part
# Plain ASCII on purpose (Windows PowerShell 5.1 misreads UTF-8 without BOM).
param([switch]$Mutations)

. "$PSScriptRoot\common.ps1"
$rules = Join-Path $ProjectRoot 'infra\prometheus'
# The image docker-compose.yml runs, so the tests use the same promtool version as the stack.
$image = (Select-String -Path (Join-Path $ProjectRoot 'docker-compose.yml') -Pattern 'image: (prom/prometheus:\S+)').Matches[0].Groups[1].Value

# Runs promtool in a throwaway container on $Folder; returns its exit code and output, never throws.
function Invoke-Promtool([string]$Folder, [string[]]$Arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & docker run --rm -v "${Folder}:/etc/prometheus:ro" -w /etc/prometheus --entrypoint promtool $image @Arguments 2>&1 |
            ForEach-Object { "$_" }
        return [pscustomobject]@{ Code = $LASTEXITCODE; Output = $out }
    } finally {
        $ErrorActionPreference = $previous
    }
}

Write-Host "promtool from $image" -ForegroundColor Cyan
$failed = 0
foreach ($check in @(@('check', 'config', 'prometheus.yml'), @('test', 'rules', 'alerts.test.yml'))) {
    $result = Invoke-Promtool $rules $check
    $result.Output | ForEach-Object { Write-Host "  $_" }
    if ($result.Code -ne 0) { $failed++ }
}
if ($failed) { throw "promtool reported $failed failure(s)" }
$tests = (Select-String -Path (Join-Path $rules 'alerts.test.yml') -Pattern '^  - name: ').Count
Write-Host "[ok ] config valid; $tests alert tests pass" -ForegroundColor Green
if (-not $Mutations) { exit 0 }

# Each mutant changes one thing a test should notice. A mutant "survives" when every test still passes:
# then no test checks that part of the rule.
$mutants = @(
    @{ What = 'page at 50 % bad instead of 5 %';                From = '> 0.05';                  To = '> 0.5' },
    @{ What = 'no "at least 3 bad answers" guard';              From = '* 300 >= 3';              To = '* 300 >= 0' },
    @{ What = '5xx answers counted as good';                    From = 'status!~"5..", le="1.0"'; To = 'status!~"none", le="1.0"' },
    @{ What = 'slow answers counted as good (latency ignored)'; From = 'status!~"5..", le="1.0"'; To = 'status!~"5..", le="+Inf"' },
    @{ What = 'no "or vector(0)" for a restart with only 5xx';  From = '[5m])) or vector(0))';    To = '[5m])))' },
    @{ What = 'service down never detected';                    From = 'up{job="payments"} == 0'; To = 'up{job="payments"} == 2' },
    @{ What = 'submissions alert without its 5 minutes';        From = '        for: 5m';         To = '        for: 0m' },
    @{ What = 'stuck after 100 minutes instead of 10';          From = '> 600';                   To = '> 6000' },
    @{ What = 'stuck alert without its 2 minutes';              From = '        for: 2m';         To = '        for: 0m' },
    @{ What = 'sum over instances instead of max';              From = 'max(payments_waiting';    To = 'sum(payments_waiting' }
)
$original = Get-Content -Raw (Join-Path $rules 'alerts.yml')
$work = Join-Path ([IO.Path]::GetTempPath()) "alert-mutants-$PID"
New-Item -ItemType Directory -Force $work | Out-Null
Copy-Item (Join-Path $rules 'alerts.test.yml') $work
$caught = 0
try {
    foreach ($m in $mutants) {
        $count = ([regex]::Matches($original, [regex]::Escape($m.From))).Count
        if ($count -ne 1) { throw "mutant '$($m.What)': '$($m.From)' occurs $count times in alerts.yml, expected once" }
        Set-Content -Path (Join-Path $work 'alerts.yml') -Value $original.Replace($m.From, $m.To) -Encoding ascii -NoNewline
        $result = Invoke-Promtool $work @('test', 'rules', 'alerts.test.yml')
        if ($result.Code -ne 0) {
            $caught++
            # promtool names each failing test ("name: ..., "); show the first one.
            $by = "$($result.Output | Select-String -Pattern '^\s*name: ' | Select-Object -First 1)".Trim() -replace '^name: ', '' -replace ',$', ''
            Write-Host ("[ok ] caught    {0,-48} by: {1}" -f $m.What, $by)
        } else {
            Write-Host ("[BAD] survived  {0}" -f $m.What) -ForegroundColor Yellow
        }
    }
} finally {
    Remove-Item -Recurse -Force $work
}
Write-Host "$caught of $($mutants.Count) broken rules caught by the tests" -ForegroundColor $(if ($caught -eq $mutants.Count) { 'Green' } else { 'Yellow' })
# Explicit exit codes: otherwise the script would end with docker's exit code from the last mutant run.
if ($caught -ne $mutants.Count) { exit 1 }
exit 0
