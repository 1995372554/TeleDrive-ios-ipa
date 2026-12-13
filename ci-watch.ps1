param(
    [long]$RunId = 0,
    [string]$Repo = '1995372554/TeleDrive-ios-ipa',
    [int]$TimeoutMinutes = 45
)

$ErrorActionPreference = 'Stop'

# Token comes from the credential manager that git push already uses; nothing is stored here.
$cred = "protocol=https`nhost=github.com`n`n" | git credential fill 2>$null
$tok = ($cred | Where-Object { $_ -like 'password=*' }) -replace '^password=', ''
if (-not $tok) { throw 'no cached github credential' }
$headers = @{ Authorization = "Bearer $tok"; 'User-Agent' = 'teledrive-ci'; Accept = 'application/vnd.github+json' }
$base = "https://api.github.com/repos/$Repo"

if ($RunId -eq 0) {
    $runs = Invoke-RestMethod -Headers $headers -Uri "$base/actions/runs?per_page=1"
    $RunId = $runs.workflow_runs[0].id
}
Write-Output "run $RunId"

$deadline = (Get-Date).AddMinutes($TimeoutMinutes)
$status = $null
while ((Get-Date) -lt $deadline) {
    $run = Invoke-RestMethod -Headers $headers -Uri "$base/actions/runs/$RunId"
    $status = $run.status
    Write-Output ("{0:HH:mm:ss} {1} {2}" -f (Get-Date), $run.status, $run.conclusion)
    if ($run.status -eq 'completed') { break }
    Start-Sleep -Seconds 30
}

$run = Invoke-RestMethod -Headers $headers -Uri "$base/actions/runs/$RunId"
Write-Output "CONCLUSION: $($run.conclusion)"

$jobs = Invoke-RestMethod -Headers $headers -Uri "$base/actions/runs/$RunId/jobs"
foreach ($job in $jobs.jobs) {
    Write-Output "JOB $($job.name): $($job.status)/$($job.conclusion)"
    foreach ($step in $job.steps) {
        if ($step.conclusion -and $step.conclusion -ne 'success' -and $step.conclusion -ne 'skipped') {
            Write-Output "  STEP FAILED: $($step.number) $($step.name) -> $($step.conclusion)"
        }
    }
}

if ($run.conclusion -eq 'success') {
    $arts = Invoke-RestMethod -Headers $headers -Uri "$base/actions/runs/$RunId/artifacts"
    foreach ($a in $arts.artifacts) { Write-Output "ARTIFACT $($a.name) $($a.size_in_bytes) $($a.archive_download_url)" }
} else {
    # Only the last chunk of the failing job is useful; the whole log is megabytes.
    $jobId = ($jobs.jobs | Where-Object { $_.conclusion -eq 'failure' } | Select-Object -First 1).id
    if ($jobId) {
        Write-Output "--- log tail of job $jobId ---"
        try {
            $log = Invoke-WebRequest -Headers @{ Authorization = "Bearer $tok"; 'User-Agent' = 'teledrive-ci' } -Uri "$base/actions/jobs/$jobId/logs" -UseBasicParsing
            $lines = $log.Content -split "`n"
            Write-Output ("log lines: {0}" -f $lines.Count)
            ($lines | Select-Object -Last 120) | ForEach-Object { Write-Output $_ }
        } catch {
            Write-Output "could not fetch job log: $($_.Exception.Message)"
        }
    }
}
