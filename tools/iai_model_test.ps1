# tools/iai_model_test.ps1 — 測 iAI Hub 各個對話模型現在能不能用（2026-12-02）
#
# 測三件事（跟交友大師 App 的呼叫方式一樣，都會加 enable_thinking=false）：
#   1. 文字：給一段聊天，要它只輸出 JSON → 看 HTTP 狀態、秒數、JSON 對不對、有沒有簡體字
#   2. 看圖：送一張圖（預設自動畫「紅色圓形＋生日快樂」），問顏色、形狀、圖裡的字
#   3. 如果加 enable_thinking 被拒絕（HTTP 400），會自動不加再試一次，並標記出來
#
# 用法（在專案根目錄 ChatReader 開 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File tools\iai_model_test.ps1
# 選填：
#   -ImagePath 截圖.jpg         用真的 FB 截圖測看圖（只會看回答，不判斷對錯）
#   -Models "gemma-4-31b","qwen-3.8-27b"   只測這幾個（名稱要跟伺服器一樣）
#   -Base https://xxx/c217/v1   暫時換另一台 iAI Hub（不用改 local.properties）
#   -KeyName IAI51_KEY          用 local.properties 裡另一把金鑰（例如 eric51 的金鑰只能在 eric51 用）
#
# 金鑰從 local.properties 讀，不會印出來。結果會存到 tools\iai_model_test_result.txt。

param(
    [string]$Base = "",
    [string]$KeyName = "IAI_KEY",
    [string]$ImagePath = "",
    [string[]]$Models = @()
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$root = Split-Path -Parent $PSScriptRoot

# ───────── 讀 local.properties ─────────
$props = @{}
Get-Content (Join-Path $root "local.properties") -Encoding UTF8 | ForEach-Object {
    if ($_ -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') { $props[$matches[1]] = $matches[2].Trim() }
}
# -Base 可以暫時換另一台（例如 eric51）。注意 PowerShell 變數不分大小寫：$Base 和 $base 是同一個，
# 所以要在同一行決定，不能先讀 local.properties 再覆蓋
$base = if ($Base) { $Base.TrimEnd('/') } else { "$($props['IAI_BASE'])".TrimEnd('/') }
$key = "$($props[$KeyName])"
if (-not $base -or -not $key) { Write-Host "local.properties 裡沒有 IAI_BASE 或 $KeyName"; exit 1 }
$headers = @{ Authorization = "Bearer $key" }
Write-Host "iAI Hub：$base"

# ───────── 共用函式 ─────────
function Read-Body($resp) { [Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray()) }

function Read-ErrBody($ex) {
    try {
        $reader = New-Object IO.StreamReader($ex.Response.GetResponseStream(), [Text.Encoding]::UTF8)
        $reader.ReadToEnd()
    } catch { $ex.Message }
}

function Invoke-Chat($model, $system, $userContent, [bool]$noThink, [int]$timeoutSec) {
    $body = @{
        model       = $model
        temperature = 0.3
        messages    = @(
            @{ role = "system"; content = $system },
            @{ role = "user"; content = $userContent }
        )
    }
    if ($noThink) { $body.chat_template_kwargs = @{ enable_thinking = $false } }
    $json = $body | ConvertTo-Json -Depth 10 -Compress
    $sw = [Diagnostics.Stopwatch]::StartNew()
    try {
        $resp = Invoke-WebRequest -Uri "$base/chat/completions" -Method Post -Headers $headers `
            -ContentType "application/json; charset=utf-8" -Body ([Text.Encoding]::UTF8.GetBytes($json)) `
            -TimeoutSec $timeoutSec -UseBasicParsing
        $sw.Stop()
        $obj = (Read-Body $resp) | ConvertFrom-Json
        return @{ code = [int]$resp.StatusCode; sec = $sw.Elapsed.TotalSeconds; text = "$($obj.choices[0].message.content)".Trim() }
    } catch {
        $sw.Stop()
        $code = 0
        if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
        # PowerShell 5 會把錯誤內容放在 ErrorDetails，讀不到才去讀回應串流
        $err = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { Read-ErrBody $_.Exception }
        return @{ code = $code; sec = $sw.Elapsed.TotalSeconds; text = "錯誤：" + ($err -replace '\s+', ' ') }
    }
}

# App 的做法：加 enable_thinking=false；被拒絕（400）就不加再試一次
function Invoke-LikeApp($model, $system, $userContent) {
    $r = Invoke-Chat $model $system $userContent $true 60
    $r.thinkFlag = "OK"
    # 400，或 500 而且錯誤訊息提到 chat_template_kwargs（例如 inkling-2-small）→ 不加參數再試
    if ($r.code -eq 400 -or ($r.code -eq 500 -and $r.text -match 'chat_template_kwargs')) {
        $r2 = Invoke-Chat $model $system $userContent $false 60
        if ($r2.code -eq 200) { $r2.thinkFlag = "要拿掉"; return $r2 }
    }
    return $r
}

function Get-JsonText($s) {
    $a = $s.IndexOf('{'); $b = $s.LastIndexOf('}')
    if ($a -lt 0 -or $b -le $a) { return $null }
    try { return ($s.Substring($a, $b - $a + 1) | ConvertFrom-Json) } catch { return $null }
}

# 常見的「只有簡體才有」的字，出現就標記
$simplified = '这们说时为会过还没对开关紧张试备习吗让给个讯发东车问门见现'
function Test-Simplified($s) { foreach ($c in $simplified.ToCharArray()) { if ($s.Contains([string]$c)) { return $true } }; return $false }

# ───────── 要測的模型 ─────────
# 從 cmd 用 -File 執行時，"a","b" 會變成一個字串 "a,b"：用逗號拆開
$Models = @($Models | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
if ($Models.Count -eq 0) {
    $all = @()
    try {
        $r = Invoke-WebRequest -Uri "$base/models" -Headers $headers -UseBasicParsing -TimeoutSec 20
        $all = @(((Read-Body $r) | ConvertFrom-Json).data | ForEach-Object { $_.id })
        Write-Host "伺服器上的模型（$($all.Count) 個）：$($all -join ', ')"
    } catch {
        Write-Host "讀不到 /models：$(Read-ErrBody $_.Exception)"
    }
    # 只測對話模型：跳過語音、向量、畫圖、寫程式專用
    $skip = 'asr|whisper|fish|speech|tts|bge|embed|flux|z-image|coder'
    $Models = @($all | Where-Object { $_ -notmatch $skip })
    if ($Models.Count -eq 0) {
        Write-Host "改用預設清單"
        $Models = @("qwen3.8-flash-next", "qwen-3.8-27b", "gemma-4-31b", "nemotron-omni-30b",
                    "nemotron-3-super-120b", "nvidia-nemotron-3-ultra-550b-a55b")
    }
}

# ───────── 測試圖片 ─────────
$checkImage = $true
if ($ImagePath) {
    $bytes = [IO.File]::ReadAllBytes((Resolve-Path $ImagePath))
    $mime = if ($ImagePath -match '\.png$') { "image/png" } else { "image/jpeg" }
    $imgB64 = [Convert]::ToBase64String($bytes)
    $checkImage = $false
    Write-Host "看圖用：$ImagePath（$([int]($bytes.Length / 1024)) KB）"
} else {
    Add-Type -AssemblyName System.Drawing
    $bmp = New-Object Drawing.Bitmap 480, 320
    $g = [Drawing.Graphics]::FromImage($bmp)
    $g.Clear([Drawing.Color]::White)
    $g.FillEllipse([Drawing.Brushes]::Red, 30, 60, 200, 200)
    $font = New-Object Drawing.Font("Microsoft JhengHei", 34, [Drawing.FontStyle]::Bold)
    $g.DrawString("生日快樂", $font, [Drawing.Brushes]::Black, 245, 135)
    $g.Dispose()
    $ms = New-Object IO.MemoryStream
    $bmp.Save($ms, [Drawing.Imaging.ImageFormat]::Jpeg)
    $imgB64 = [Convert]::ToBase64String($ms.ToArray())
    $mime = "image/jpeg"
}

# ───────── 題目 ─────────
$sysText = "你是測試助手。使用繁體中文與台灣口語，絕對不要出現簡體字。只輸出 JSON，不要加任何說明，不要用 markdown 程式碼區塊包起來。"
$userText = '朋友傳來：「我禮拜六要考微積分，好緊張」。幫我想一句 20 字以內關心他的話，並判斷他的情緒。輸出格式：{"emotion":"情緒","line":"一句話"}'
$userImage = @(
    @{ type = "text"; text = '這張圖裡有什麼？輸出格式：{"color":"主要圖形的顏色","shape":"形狀","text":"圖裡的字（沒有就空白）","describe":"一句話描述"}' },
    @{ type = "image_url"; image_url = @{ url = "data:$mime;base64,$imgB64" } }
)

# ───────── 開始測 ─────────
$rows = @()
$details = @()
foreach ($m in $Models) {
    Write-Host ""
    Write-Host "▶ $m：文字…" -NoNewline
    $t = Invoke-LikeApp $m $sysText $userText
    Write-Host " HTTP $($t.code) $([math]::Round($t.sec,1)) 秒；看圖…" -NoNewline
    $i = Invoke-LikeApp $m $sysText $userImage
    Write-Host " HTTP $($i.code) $([math]::Round($i.sec,1)) 秒"

    $tj = if ($t.code -eq 200) { Get-JsonText $t.text } else { $null }
    $ij = if ($i.code -eq 200) { Get-JsonText $i.text } else { $null }
    $imgOk = "-"
    if ($i.code -eq 200 -and $checkImage) {
        $hits = @(@("紅", "圓", "生日") | Where-Object { $i.text.Contains($_) }).Count
        $imgOk = "$hits/3"
    }
    $rows += [PSCustomObject]@{
        模型       = $m
        文字HTTP   = $t.code
        文字秒     = [math]::Round($t.sec, 1)
        JSON       = if ($tj) { "OK" } elseif ($t.code -eq 200) { "壞" } else { "-" }
        簡體       = if ($t.code -eq 200 -and (Test-Simplified $t.text)) { "有" } else { "" }
        看圖HTTP   = $i.code
        看圖秒     = [math]::Round($i.sec, 1)
        看圖JSON   = if ($ij) { "OK" } elseif ($i.code -eq 200) { "壞" } else { "-" }
        看圖答對   = $imgOk
        thinking參數 = $t.thinkFlag
    }
    $details += "=== $m ==="
    $details += "[文字] HTTP $($t.code)，$([math]::Round($t.sec,1)) 秒：$($t.text)"
    $details += "[看圖] HTTP $($i.code)，$([math]::Round($i.sec,1)) 秒：$($i.text)"
    $details += ""
}

$table = $rows | Format-Table -AutoSize | Out-String -Width 300
Write-Host ""
Write-Host $table
Write-Host "看圖答對 = 回答裡有沒有提到「紅」「圓」「生日」（用 -ImagePath 時不判斷）"

$out = Join-Path $PSScriptRoot "iai_model_test_result.txt"
@("iAI Hub 模型測試 $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')", "", $table, "", "【每個模型的原始回答】", "") + $details |
    Out-File -FilePath $out -Encoding utf8
Write-Host "完整結果存在：$out"
