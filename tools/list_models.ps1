# list_models.ps1
# Put this file in: ChatReader\tools\list_models.ps1
# Run from the project folder:
#   powershell -ExecutionPolicy Bypass -File tools\list_models.ps1
#
# What it does: reads the ACTIVE (not commented) IAI_BASE / IAI_KEY lines in
# local.properties, asks the server for its model list (GET /models), and
# prints every model id. Models whose name looks like speech-to-text
# (whisper / asr / audio / speech / transcribe / parakeet / sensevoice) are marked.
# It does not change local.properties and never prints the key.

$ErrorActionPreference = 'Stop'

$root  = Split-Path -Parent $PSScriptRoot
$props = Join-Path $root 'local.properties'
if (-not (Test-Path $props)) { Write-Host "local.properties not found at $props"; exit 1 }

$cfg = @{}
foreach ($line in Get-Content $props -Encoding UTF8) {
    $t = $line.Trim()
    if ($t -match '^(IAI_BASE|IAI_KEY|IAI_MODEL)\s*=\s*(.+)$') {
        $cfg[$Matches[1]] = $Matches[2].Trim()
    }
}
foreach ($n in 'IAI_BASE','IAI_KEY') {
    if (-not $cfg.ContainsKey($n)) { Write-Host "Missing active line: $n=..."; exit 1 }
}

$uri = $cfg.IAI_BASE.TrimEnd('/') + '/models'
Write-Host "Server: $($cfg.IAI_BASE)"
Write-Host ""

try {
    $r = Invoke-WebRequest -Uri $uri -Method Get `
        -Headers @{ Authorization = "Bearer $($cfg.IAI_KEY)" } `
        -TimeoutSec 60 -UseBasicParsing
    $j = $r.Content | ConvertFrom-Json
    $ids = @($j.data | ForEach-Object { $_.id }) | Sort-Object
    $speech = 'whisper|asr|audio|speech|transcri|parakeet|sensevoice|tts'
    Write-Host "HTTP $($r.StatusCode)  -  $($ids.Count) models:"
    foreach ($id in $ids) {
        if ($id -match $speech) { Write-Host "  [SPEECH?] $id" } else { Write-Host "            $id" }
    }
    Write-Host ""
    if (@($ids | Where-Object { $_ -match $speech }).Count -eq 0) {
        Write-Host "No speech-looking model found on this server."
    }
}
catch {
    $code = $null
    if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
    Write-Host "FAILED  (HTTP $code)"
    $detail = $_.ErrorDetails.Message
    if ($detail) { if ($detail.Length -gt 300) { $detail = $detail.Substring(0,300) }; Write-Host "Server said: $detail" }
    else { Write-Host "Error: $($_.Exception.Message)" }
}
