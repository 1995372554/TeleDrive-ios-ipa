param([string]$Sha = "8af2ab6", [int]$TimeoutMinutes = 45)
$ErrorActionPreference = "Stop"
$Repo = "1995372554/TeleDrive-ios-ipa"
$h = @{ "User-Agent" = "ci-watch"; "Accept" = "application/vnd.github+json" }
$deadline = (Get-Date).AddMinutes($TimeoutMinutes)

$runId = $null
while (-not $runId) {
    $runs = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs?per_page=10" -Headers $h
    $run = $runs.workflow_runs | Where-Object { $_.head_sha -like "$Sha*" } | Select-Object -First 1
    if ($run) {
        $runId = $run.id
        Write-Output ("RUN {0} #{1} head={2}" -f $run.id, $run.run_number, $run.head_sha.Substring(0, 7))
        break
    }
    if ((Get-Date) -gt $deadline) { Write-Output "NO RUN"; exit 1 }
    Start-Sleep -Seconds 10
}

while ($true) {
    $run = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/actions/runs/$runId" -Headers $h
    Write-Output ("STATUS {0} {1}" -f $run.status, $run.conclusion)
    if ($run.status -eq "completed") { break }
    if ((Get-Date) -gt $deadline) { Write-Output "TIMEOUT"; exit 2 }
    Start-Sleep -Seconds 20
}
