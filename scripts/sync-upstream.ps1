param(
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"

$status = git status --porcelain
if ($status) {
    Write-Error "Working tree is not clean. Commit or stash changes before syncing upstream."
    exit 1
}

$currentBranch = git rev-parse --abbrev-ref HEAD
if ($currentBranch -ne "znipetube") {
    Write-Host "Switching to znipetube branch..."
    git checkout znipetube
}

Write-Host "Fetching upstream (MetrolistGroup/Metrolist)..."
git fetch upstream --prune

Write-Host "Fast-forwarding local main to upstream/main..."
git fetch upstream main:main

if (-not $DryRun) {
    Write-Host "Pushing updated main mirror to origin..."
    git push origin main
}

Write-Host "Merging upstream/main into znipetube..."
if ($DryRun) {
    git merge --no-commit --no-ff upstream/main
    Write-Host "Dry-run merge completed. Inspect git status or run 'git merge --abort'."
} else {
    git merge upstream/main --no-edit
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "Merge conflicts detected! Look for conflicts, resolve while preserving // [ZnipeTubeNext] blocks, then run 'git commit' and 'git push origin znipetube'."
        exit $LASTEXITCODE
    }
    Write-Host "Upstream sync succeeded cleanly! Run 'git push origin znipetube' when ready."
}
