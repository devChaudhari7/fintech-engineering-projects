# Mutation check: breaks the locking on purpose, one way at a time, and shows that ConcurrencyTest notices.
# A test that still passes when the code is wrong proves nothing; this is the evidence that ours would fail.
#
#   powershell -ExecutionPolicy Bypass -File scripts\mutation-check.ps1             (3 rounds per mutant)
#
# Each mutant changes one line of one source file. The original text is written back in a finally block,
# even when the tests fail, and the real code is compiled again at the end. If the script is killed half-way,
# search src\main for "MUTANT" and undo that line.
param([int]$Rounds = 3)
$ErrorActionPreference = 'Stop'

$mutants = @(
    @{
        Name = 'locks taken in caller order, not ascending account id'
        File = 'src\main\java\com\example\ledger\service\AccountLocks.java'
        From = 'SortedSet<AccountId> ordered = new TreeSet<>(accountIds);'
        To   = 'java.util.Set<AccountId> ordered = new java.util.LinkedHashSet<>(accountIds); // MUTANT'
    },
    @{
        Name = 'no account locks at all'
        File = 'src\main\java\com\example\ledger\service\TransferService.java'
        From = 'return locks.withLocks(changing, () -> postWhileLocked(request, fee, idempotencyKey));'
        To   = 'return postWhileLocked(request, fee, idempotencyKey); // MUTANT'
    }
)

Push-Location (Join-Path $PSScriptRoot '..')   # the project folder, wherever the script is started from
try {
    foreach ($mutant in $mutants) {
        $path = Join-Path (Get-Location) $mutant.File
        $original = [IO.File]::ReadAllText($path)
        if (-not $original.Contains($mutant.From)) { throw "line to mutate not found in $($mutant.File)" }
        [IO.File]::WriteAllText($path, $original.Replace($mutant.From, $mutant.To))   # UTF-8, no BOM
        try {
            foreach ($round in 1..$Rounds) {
                $out = mvn -B -ntp test '-Dtest=ConcurrencyTest'
                $summary = ($out | Select-String 'Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+$' |
                            Select-Object -Last 1).Line
                "MUTANT '{0}', round {1}: {2}" -f $mutant.Name, $round, $summary
                # One line per failed trial: the deadlock message, or the expected and actual total.
                Get-Content target\surefire-reports\com.example.ledger.sim.ConcurrencyTest.txt |
                    Select-String -Pattern 'DEADLOCK|did not finish|expected:|but was:' |
                    ForEach-Object { '    ' + $_.Line.Trim() }
            }
        }
        finally {
            [IO.File]::WriteAllText($path, $original)
        }
    }
}
finally {
    mvn -q compile   # replace the mutant classes in target\ with the real code
    Pop-Location
}
'All mutants undone and the real code compiled again.'
