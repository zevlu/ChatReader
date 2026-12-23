# check_eric51.ps1
# Put this file in: ChatReader\tools\check_eric51.ps1
# Run from the project folder:
#   powershell -ExecutionPolicy Bypass -File tools\check_eric51.ps1
#
# What it does: reads the commented-out (#) eric51 lines in local.properties
# (IAI_BASE / IAI_KEY / IAI_MODEL) and sends ONE tiny request to that server.
# It does not change local.properties and never prints the key.

$ErrorActionPreference = 'Stop'

$root  = Split-Path -Parent $PSScriptRoot
$props = Join-Path $root 'local.properties'
if (-not (Test-Path $props)) { Write-Host "local.properties not found at $props"; exit 1 }

# Collect commented-out IAI_ lines (the eric51 set is the commented one)
$cfg = @{}
foreach ($line in Get-Content $props -Encoding UTF8) {
    $t = $line.Trim()
    if ($t -match '^#\s*(IAI_BASE|IAI_KEY|IAI_MODEL)\s*=\s*(.+)$') {
        $name = $Matches[1]; $value = $Matches[2].Trim()
        if (-not $cfg.ContainsKey($name)) { $cfg[$name] = $value }
    }
}

foreach ($n in 'IAI_BASE','IAI_KEY','IAI_MODEL') {
    if (-not $cfg.ContainsKey($n)) { Write-Host "Missing commented line: #$n=...  (send Claude a screenshot of local.properties with the key lines hidden)"; exit 1 }
}
if ($cfg.IAI_BASE -notmatch 'eric51') {
    Write-Host "The commented IAI_BASE is not eric51: $($cfg.IAI_BASE)"
    Write-Host "Stopped so we don't test the wrong server."
    exit 1
}

$uri = $cfg.IAI_BASE.TrimEnd('/') + '/chat/completions'
Write-Host "Testing server: $($cfg.IAI_BASE)"
Write-Host "Model:          $($cfg.IAI_MODEL)"

$body = @{
    model    = $cfg.IAI_MODEL
    messages = @(@{ role = 'user'; content = 'Reply with the single word: ok' })
} | ConvertTo-Json -Depth 5

try {
    $r = Invoke-WebRequest -Uri $uri -Method Post `
        -Headers @{ Authorization = "Bearer $($cfg.IAI_KEY)" } `
        -ContentType 'application/json' -Body $body -TimeoutSec 60 -UseBasicParsing
    $j = $r.Content | ConvertFrom-Json
    Write-Host ""
    Write-Host "RESULT: HTTP $($r.StatusCode)  ->  eric51 WORKS"
    Write-Host ("Model replied: " + $j.choices[0].message.content)
}
catch {
    $code = $null
    if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
    Write-Host ""
    Write-Host "RESULT: FAILED  (HTTP $code)"
    if ($code -eq 401) { Write-Host "401 = eric51 still not usable. Keep using eric49." }
    $detail = $_.ErrorDetails.Message
    if ($detail) { if ($detail.Length -gt 300) { $detail = $detail.Substring(0,300) }; Write-Host "Server said: $detail" }
    else { Write-Host "Error: $($_.Exception.Message)" }
}