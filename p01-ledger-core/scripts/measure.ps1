# Reproduces the "Measured results" table of the README: runs the concurrency simulation several times
# per fee mode and checks every run's transfer log.
#
#   powershell -ExecutionPolicy Bypass -File scripts\measure.ps1            (5 runs each, tiered and none)
#   powershell -ExecutionPolicy Bypass -File scripts\measure.ps1 -Runs 9
#
# Each run is a fresh JVM, so the times include JIT warm-up. They are timings of one laptop, not a benchmark:
# compare them with each other (fees vs no fees), not with numbers from other machines.
param(
    [int]$Runs = 5,
    [string[]]$Fees = @('tiered', 'none')
)
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')   # the project folder, wherever the script is started from
try {
    mvn -q compile
    if ($LASTEXITCODE -ne 0) { throw 'compilation failed' }

    $rows = foreach ($fee in $Fees) {
        foreach ($run in 1..$Runs) {
            $text = mvn -q exec:java "-Dexec.args=--fees $fee" | Out-String
            $exit = $LASTEXITCODE
            $log = Get-Content logs\transfers.log      # rewritten by every run (append=false in logback.xml)
            $elapsed = [regex]::Match($text, 'elapsed\s+: ([\d,.]+) ms \(([\d,]+) requests/s')
            $audits = [regex]::Match($text, 'mid-run audits\s+: ([\d,]+) consistent snapshots, ([\d,]+) differed')
            [pscustomobject]@{
                Fees        = $fee
                Run         = $run
                Exit        = $exit
                Posted      = [regex]::Match($text, 'posted\s+: ([\d,]+)').Groups[1].Value
                RefusedFund = [regex]::Match($text, 'rejected \(funds\) : ([\d,]+)').Groups[1].Value
                RefusedElse = [regex]::Match($text, 'rejected \(other\) : ([\d,]+)').Groups[1].Value
                ElapsedMs   = [double]($elapsed.Groups[1].Value -replace ',', '')
                RequestsSec = $elapsed.Groups[2].Value
                Audits      = $audits.Groups[1].Value
                AuditDiffs  = $audits.Groups[2].Value
                Invariant   = [regex]::Match($text, 'INVARIANT HELD\s+: (\w+)').Groups[1].Value
                LogLines    = $log.Count
                NoCorrId    = @($log | Select-String -SimpleMatch 'corrId=- ').Count
                # A correlation id is a UUID whose last group can be 12 digits by chance, so it is removed
                # before searching for 12-digit account numbers. A from= or to= that is not ****1234 leaks too.
                Leaks       = @($log -replace 'corrId=\S+', '' |
                                Select-String -Pattern '\d{12}|(from|to)=(?!\*{4}\d{4}\b)').Count
            }
        }
    }

    # Two tables with named columns: Format-Table shows only the first 10 properties when none are named.
    $rows | Format-Table Fees, Run, Exit, Posted, RefusedFund, RefusedElse, ElapsedMs, RequestsSec -AutoSize |
        Out-String -Width 200
    $rows | Format-Table Fees, Run, Audits, AuditDiffs, Invariant, LogLines, NoCorrId, Leaks -AutoSize |
        Out-String -Width 200
    foreach ($fee in $Fees) {
        $times = @($rows | Where-Object Fees -eq $fee | ForEach-Object ElapsedMs | Sort-Object)
        $median = $times[[int][math]::Floor($times.Count / 2)]   # the middle value (for an odd number of runs)
        'fees {0}: median {1} ms, fastest {2} ms, slowest {3} ms over {4} runs' -f $fee, $median, $times[0], $times[-1], $times.Count
    }
}
finally {
    Pop-Location
}
