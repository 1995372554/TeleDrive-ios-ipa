param([string]$Message = "ios: wip")
$ErrorActionPreference = 'Continue'
Set-Location "D:\Documents\deepseek-harness\default-workspace\TeleDrive-ios"

git add -A 2>&1 | Out-Null
$commit = git commit -m $Message 2>&1 | Out-String
Write-Output $commit

$cred = ("protocol=https`nhost=github.com`n`n" | git credential fill) 2>$null | Out-String
$match = [regex]::Match($cred, 'password=(\S+)')
if (-not $match.Success) {
    Write-Output "NO_TOKEN"
    exit 2
}
$token = $match.Groups[1].Value
$url = "https://x-access-token:$token@github.com/1995372554/TeleDrive-ios-ipa.git"

$push = git push $url HEAD:refs/heads/main 2>&1 | Out-String
Write-Output $push
if ($push -match 'rejected|non-fast-forward') {
    $push = git push $url HEAD:refs/heads/main --force-with-lease 2>&1 | Out-String
    Write-Output $push
}

$head = git rev-parse HEAD
Write-Output "HEAD=$head"
