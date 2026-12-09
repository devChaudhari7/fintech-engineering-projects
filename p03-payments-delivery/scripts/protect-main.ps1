# Applies the branch protection of main from github\main-ruleset.json (creates the ruleset, or updates
# the one with the same name), then prints the rules GitHub now enforces on main.
#
# Usage (gh logged in as an admin of the repository):   .\scripts\protect-main.ps1
#
# What the ruleset says, and why (JSON has no comments, so they live here):
#   deletion, non_fast_forward   nobody can delete main or force-push over its history
#   required_linear_history      main is a straight line of commits: easy to read, bisect and revert
#   pull_request                 every change arrives through a pull request. 0 approvals required:
#                                this is a one-person repository and GitHub never lets you approve your
#                                own pull request, so 1 would block every merge. In a team, set 1 or 2.
#                                Squash merges only: one commit on main per pull request.
#   required_status_checks       the "verify" and "image" jobs must pass, on a branch that is up to date
#                                with main ("strict"), so what was tested is what gets merged.
#                                integration_id 15368 is the GitHub Actions app: only a real Actions run
#                                can satisfy the check, not a status anyone with write access could post.
#   bypass_actors: []            no exceptions, not even for the repository owner.
# Plain ASCII on purpose: Windows PowerShell 5.1 misreads UTF-8 files without a BOM.

$ErrorActionPreference = 'Stop'
$file = Join-Path (Split-Path -Parent $PSScriptRoot) 'github\main-ruleset.json'
$repo = gh repo view --json nameWithOwner -q .nameWithOwner
if ($LASTEXITCODE -ne 0 -or -not $repo) { throw 'Run this inside the repository, with gh logged in (gh auth status).' }

$name = (Get-Content -Raw $file | ConvertFrom-Json).name
$existing = @(gh api "repos/$repo/rulesets" | ConvertFrom-Json) | Where-Object { $_.name -eq $name }
if ($existing) {
    gh api --method PUT "repos/$repo/rulesets/$($existing.id)" --input $file | Out-Null
    Write-Host "Updated ruleset '$name' (id $($existing.id)) on $repo"
} else {
    gh api --method POST "repos/$repo/rulesets" --input $file | Out-Null
    Write-Host "Created ruleset '$name' on $repo"
}
if ($LASTEXITCODE -ne 0) { throw 'GitHub refused the ruleset (see the message above).' }

Write-Host 'Rules GitHub now enforces on main:'
$rules = gh api "repos/$repo/rules/branches/main" | ConvertFrom-Json
foreach ($rule in $rules) {
    $detail = ''
    if ($rule.type -eq 'required_status_checks') {
        $detail = ': ' + (($rule.parameters.required_status_checks | ForEach-Object { $_.context }) -join ', ')
    }
    if ($rule.type -eq 'pull_request') {
        $detail = ": $($rule.parameters.required_approving_review_count) approvals, merge methods $($rule.parameters.allowed_merge_methods -join ', ')"
    }
    Write-Host "  - $($rule.type)$detail"
}
