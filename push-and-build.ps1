# Push and start the iOS build
#
# Run this once. It pushes the prepared commit to your repository, which is
# enough to trigger .github/workflows/ios.yml because the commit touches
# shared/** and iosApp/**.
#
# You need a GitHub token with `repo` scope (or fine-grained: Contents read+write
# for this repository). Create one at
#   https://github.com/settings/tokens
# Classic token, tick `repo`. It is used once and never stored on disk.

param(
    [Parameter(Mandatory = $true)]
    [string]$Token,
    [string]$Repo = '1995372554/TeleDrive-ios-ipa',
    [string]$Root = 'D:\Documents\deepseek-harness\default-workspace\TeleDrive-ios'
)

$ErrorActionPreference = 'Stop'

Write-Host "Checking the repository is reachable..." -ForegroundColor Cyan
$headers = @{
    'User-Agent'    = 'Mozilla/5.0'
    'Accept'        = 'application/vnd.github+json'
    'Authorization' = "Bearer $Token"
}
$repoJson = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo" -Headers $headers -Method Get
Write-Host ("  {0}  private={1}  size={2} KB" -f $repoJson.full_name, $repoJson.private, $repoJson.size)

if ($repoJson.size -gt 0) {
    Write-Host "  The repository already has content. This script assumes it is empty." -ForegroundColor Yellow
}
if (-not $repoJson.permissions.push) {
    Write-Host "  The token cannot push to this repository. Needs Contents: read and write." -ForegroundColor Red
    exit 1
}

# Push over HTTPS using the token only for this one command, so it is never
# written to .git/config or to a credential store.
Write-Host ""
Write-Host "Pushing to main..." -ForegroundColor Cyan
Push-Location $Root
try {
    $env:GIT_TERMINAL_PROMPT = '0'
    $url = "https://x-access-token:$Token@github.com/$Repo.git"
    # git echoes the remote URL in progress output, so the token would end up in
    # the console. Filter every line through a mask before printing.
    git push $url HEAD:refs/heads/main --force 2>&1 | ForEach-Object {
        "  " + ($_ -replace [regex]::Escape($Token), '***')
    }
    if ($LASTEXITCODE -ne 0) {
        Write-Host "  push failed (exit $LASTEXITCODE)" -ForegroundColor Red
        exit 1
    }
}
finally {
    Pop-Location
    $env:GIT_TERMINAL_PROMPT = $null
}

Write-Host ""
Write-Host "Waiting for the workflow to be registered..." -ForegroundColor Cyan
$run = $null
for ($i = 0; $i -lt 24; $i++) {
    Start-Sleep -Seconds 5
    $runs = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs?per_page=5" -Headers $headers -Method Get
    $run = $runs.workflow_runs | Where-Object { $_.name -eq 'ios' } | Select-Object -First 1
    if ($run) { break }
}

if (-not $run) {
    Write-Host "No 'ios' run appeared after two minutes." -ForegroundColor Yellow
    Write-Host "Open https://github.com/$Repo/actions and press 'ios' -> Run workflow."
    exit 0
}

Write-Host ("  run #{0}  status={1}" -f $run.run_number, $run.status)
Write-Host "  $($run.html_url)"

# Watch it. TDLib compilation dominates the first run, so this takes a while.
Write-Host ""
Write-Host "Watching the build (Ctrl+C is safe, the run continues on GitHub)..." -ForegroundColor Cyan
$lastStatus = ''
for ($i = 0; $i -lt 240; $i++) {
    Start-Sleep -Seconds 15
    $cur = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs/$($run.id)" -Headers $headers -Method Get
    $statusText = "{0}/{1}" -f $cur.status, $cur.conclusion
    if ($statusText -ne $lastStatus) {
        Write-Host ("  [{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $statusText)
        $lastStatus = $statusText
    }
    if ($cur.status -eq 'completed') { break }
}

Write-Host ""
$final = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs/$($run.id)" -Headers $headers -Method Get
Write-Host ("Final: {0}" -f $final.conclusion) -ForegroundColor $(if ($final.conclusion -eq 'success') { 'Green' } else { 'Red' })

if ($final.conclusion -ne 'success') {
    Write-Host "Open the run log to see which step failed:"
    Write-Host "  $($final.html_url)"
    exit 1
}

Write-Host ""
Write-Host "Downloading the ipa..." -ForegroundColor Cyan
$arts = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs/$($run.id)/artifacts" -Headers $headers -Method Get
$art = $arts.artifacts | Where-Object { $_.name -eq 'TeleDrive-unsigned-ipa' } | Select-Object -First 1
if (-not $art) {
    Write-Host "  artifact not found" -ForegroundColor Red
    exit 1
}

$zipPath = Join-Path $Root 'TeleDrive-unsigned-ipa.zip'
Invoke-WebRequest -Uri $art.archive_download_url -Headers $headers -OutFile $zipPath
Expand-Archive -Path $zipPath -DestinationPath $Root -Force

$ipa = Get-ChildItem -Path $Root -Filter '*.ipa' -Recurse | Select-Object -First 1
if ($ipa) {
    Write-Host ""
    Write-Host ("IPA ready: {0} ({1:N1} MB)" -f $ipa.FullName, ($ipa.Length / 1MB)) -ForegroundColor Green
}
else {
    Write-Host "  no .ipa inside the artifact" -ForegroundColor Red
}
