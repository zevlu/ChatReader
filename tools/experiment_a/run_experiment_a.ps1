# tools/experiment_a/run_experiment_a.ps1 — 實驗 A：四種送法比較（2026-12-06）
#
# 用里程碑 1 收集的 fb_dumps（節點樹＋畫面文字＋原解析度截圖）在電腦上「重播」給 AI，不用改 App。
#   A 整張彩色：畫面文字＋整張截圖（現在 App 的做法）
#   B 整張灰階：畫面文字＋整張灰階截圖
#   C 只有文字：畫面文字（第 ① 層）
#   D 文字＋裁照片：畫面文字＋依節點 bounds 裁出來的照片（第 ①＋④ 層）
# 圖片規格跟 App 一樣（最長邊 1280、JPEG 75）；D 的裁圖用跟 A 相同的縮放比例，只比「有沒有裁」。
# 提示詞用 scan_prompt.txt（從 FriendBrain.kt 的 SCAN_PROMPT 原封不動取出），日期對照固定用收集那天。
# 每次請求加不同編號避開伺服器快取；逾時不重試，直接記成失敗。
#
# 用法（在專案根目錄 ChatReader 開 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File tools\experiment_a\run_experiment_a.ps1
# 選填：
#   -Runs 3                      每個畫面 × 每種送法跑幾次（預設 3）
#   -Methods "A","C"             只跑某幾種送法
#   -Only "20261206_164813"      只跑某幾個畫面（試跑用）
#   -Model gpt-6-luna            換模型（預設用 local.properties 的 IAI_MODEL）
#   -Base https://...  -KeyName IAI51_KEY   換伺服器／金鑰（預設用 local.properties 的 IAI_BASE、IAI_KEY）
# 結果在 tools\experiment_a\out\：funnel_log_<時間>.csv、summary_<時間>.txt、raw_<時間>.txt、crops\（D 的裁圖）

param(
    [int]$Runs = 3,
    [string[]]$Methods = @("A", "B", "C", "D"),
    [string[]]$Only = @(),
    [string]$Model = "",
    [string]$Base = "",
    [string]$KeyName = "IAI_KEY",
    [string]$DumpDir = "fb_dumps",
    [int]$TimeoutSec = 90
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
Add-Type -AssemblyName System.Drawing

# 從 cmd 用 -File 執行時，"a","b" 會變成一個字串 "a,b"：用逗號拆開
$Methods = @($Methods | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim().ToUpper() } | Where-Object { $_ })
$Only = @($Only | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

$here = $PSScriptRoot
$root = Split-Path -Parent (Split-Path -Parent $here)
$outDir = Join-Path $here "out"
$cropDir = Join-Path $outDir "crops"
New-Item -ItemType Directory -Force -Path $cropDir | Out-Null

# ───────── 設定（注意：PowerShell 變數不分大小寫，內部一律用 $api… 開頭，避免跟參數撞名）─────────
$props = @{}
Get-Content (Join-Path $root "local.properties") -Encoding UTF8 | ForEach-Object {
    if ($_ -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') { $props[$matches[1]] = $matches[2].Trim() }
}
$apiBase = if ($Base) { $Base.TrimEnd('/') } else { "$($props['IAI_BASE'])".TrimEnd('/') }
$apiKey = "$($props[$KeyName])"
$apiModel = if ($Model) { $Model } elseif ($props['IAI_MODEL']) { $props['IAI_MODEL'] } else { "qwen3.8-flash-next" }
if (-not $apiBase -or -not $apiKey) { Write-Host "local.properties 裡沒有 IAI_BASE 或 $KeyName"; exit 1 }
$headers = @{ Authorization = "Bearer $apiKey" }

# 注意：Windows PowerShell 5.1 的 Get-Content 會在字串上附加 PSPath 等隱藏屬性，
# 直接丟進 ConvertTo-Json 會失敗或卡住，所以一律用 .NET 的 ReadAllText 讀成單純的字串
$utf8 = New-Object System.Text.UTF8Encoding $false
function Read-Text([string]$path) { [IO.File]::ReadAllText($path, $utf8).TrimStart([char]0xFEFF) }
$systemPrompt = Read-Text (Join-Path $here "scan_prompt.txt")
$cfg = (Read-Text (Join-Path $here "screens.json")) | ConvertFrom-Json
$screens = @($cfg.screens | Where-Object { $Only.Count -eq 0 -or $Only -contains $_.stamp })
$junkWords = @($cfg.junkWords)

Write-Host "伺服器：$apiBase"
Write-Host "模型：$apiModel　送法：$($Methods -join ',')　畫面：$($screens.Count) 個　每組 $Runs 次 → 共 $($screens.Count * $Methods.Count * $Runs) 次呼叫"

# ───────── 日期對照（跟 App 的 dateContext 一樣，但固定用收集那天）─────────
$weekNames = @("週日", "週一", "週二", "週三", "週四", "週五", "週六")
function Format-Day([datetime]$d) { "{0}（{1}）" -f $d.ToString("yyyy-MM-dd"), $weekNames[[int]$d.DayOfWeek] }
$day0 = [datetime]::ParseExact($cfg.collectDate, "yyyy-MM-dd", $null)
$dateContext = "今天是 $(Format-Day $day0)。`n接下來的日期對照：" + ((1..21 | ForEach-Object { Format-Day $day0.AddDays($_) }) -join "、")

# ───────── 圖片處理 ─────────
$jpegCodec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq "image/jpeg" }
$grayRows = [single[][]](
    [single[]](0.299, 0.299, 0.299, 0, 0),
    [single[]](0.587, 0.587, 0.587, 0, 0),
    [single[]](0.114, 0.114, 0.114, 0, 0),
    [single[]](0, 0, 0, 1, 0),
    [single[]](0, 0, 0, 0, 1)
)

# 把 $src 依比例 $scale 縮小（可選灰階），存成 JPEG 品質 75，回傳 byte[]
function Get-Jpeg([System.Drawing.Bitmap]$src, [double]$scale, [bool]$gray) {
    $nw = [Math]::Max(1, [int][Math]::Round($src.Width * $scale))
    $nh = [Math]::Max(1, [int][Math]::Round($src.Height * $scale))
    $dst = New-Object System.Drawing.Bitmap $nw, $nh
    $g = [System.Drawing.Graphics]::FromImage($dst)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $rect = New-Object System.Drawing.Rectangle 0, 0, $nw, $nh
    if ($gray) {
        $cm = New-Object System.Drawing.Imaging.ColorMatrix -ArgumentList (, $grayRows)
        $ia = New-Object System.Drawing.Imaging.ImageAttributes
        $ia.SetColorMatrix($cm)
        $g.DrawImage($src, $rect, 0, 0, $src.Width, $src.Height, [System.Drawing.GraphicsUnit]::Pixel, $ia)
    } else {
        $g.DrawImage($src, $rect)
    }
    $g.Dispose()
    $ep = New-Object System.Drawing.Imaging.EncoderParameters 1
    $ep.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter ([System.Drawing.Imaging.Encoder]::Quality), ([long]75)
    $ms = New-Object IO.MemoryStream
    $dst.Save($ms, $jpegCodec, $ep)
    $dst.Dispose()
    return , $ms.ToArray()
}

# 從節點樹找照片：desc 以「相片」開頭、看得到、寬高都至少 200 px（太小的是只露出一點點的照片）
function Get-PhotoRects([string]$treePath) {
    $rects = @()
    foreach ($line in ((Read-Text $treePath) -split "`r?`n")) {
        if ($line -match '\[看不到\]') { continue }
        if ($line -match 'desc=相片\S*.*bounds=\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
            $x1 = [int]$matches[1]; $y1 = [int]$matches[2]; $x2 = [int]$matches[3]; $y2 = [int]$matches[4]
            if (($x2 - $x1) -ge 200 -and ($y2 - $y1) -ge 200) { $rects += , @($x1, $y1, $x2, $y2) }
        }
    }
    return , $rects
}

# 每個畫面先把四種送法要用的圖片做好（只做一次）
$prepared = @{}
foreach ($s in $screens) {
    $shotPath = Join-Path $root "$DumpDir\$($s.stamp)_shot.jpg"
    $textPath = Join-Path $root "$DumpDir\$($s.stamp)_text.txt"
    $treePath = Join-Path $root "$DumpDir\$($s.stamp)_tree.txt"
    $src = [System.Drawing.Bitmap]::FromFile($shotPath)
    $scale = [Math]::Min(1.0, 1280.0 / [Math]::Max($src.Width, $src.Height))   # 跟 App 的 encodeJpeg 一樣
    $full = Get-Jpeg $src $scale $false
    $gray = Get-Jpeg $src $scale $true
    $crops = @()
    $i = 0
    foreach ($r in (Get-PhotoRects $treePath)) {
        $i++
        $rect = New-Object System.Drawing.Rectangle $r[0], $r[1], ($r[2] - $r[0]), ($r[3] - $r[1])
        $piece = $src.Clone($rect, $src.PixelFormat)
        $bytes = Get-Jpeg $piece $scale $false
        $piece.Dispose()
        [IO.File]::WriteAllBytes((Join-Path $cropDir "$($s.stamp)_crop$i.jpg"), $bytes)
        $crops += , $bytes
    }
    $src.Dispose()
    $screenText = Read-Text $textPath
    $prepared[$s.stamp] = @{ full = $full; gray = $gray; crops = $crops; text = $screenText.Trim() }
    Write-Host ("準備 {0} {1}：整張 {2} KB、灰階 {3} KB、裁出 {4} 張照片（{5} KB）" -f $s.stamp, $s.name,
        [int]($full.Length / 1024), [int]($gray.Length / 1024), $crops.Count, [int](($crops | Measure-Object -Property Length -Sum).Sum / 1024))
}

# ───────── 呼叫 AI ─────────
$script:skipKwargs = $false

function Invoke-Llm($userContent) {
    $body = @{
        model       = $apiModel
        temperature = 0.3
        messages    = @(
            @{ role = "system"; content = $systemPrompt },
            @{ role = "user"; content = $userContent }
        )
    }
    if (-not $script:skipKwargs) { $body.chat_template_kwargs = @{ enable_thinking = $false } }
    $bytes = [Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Depth 10 -Compress))
    $sw = [Diagnostics.Stopwatch]::StartNew()
    try {
        $resp = Invoke-WebRequest -Uri "$apiBase/chat/completions" -Method Post -Headers $headers `
            -ContentType "application/json; charset=utf-8" -Body $bytes -TimeoutSec $TimeoutSec -UseBasicParsing
        $sw.Stop()
        $obj = ([Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray())) | ConvertFrom-Json
        return @{ code = [int]$resp.StatusCode; sec = $sw.Elapsed.TotalSeconds; reqBytes = $bytes.Length
            text = "$($obj.choices[0].message.content)".Trim()
            pt = $obj.usage.prompt_tokens; ct = $obj.usage.completion_tokens; err = "" }
    } catch {
        $sw.Stop()
        $code = 0
        if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
        $err = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        # 模型不接受 chat_template_kwargs → 記住、不加參數重送（跟 App 一樣）
        if (-not $script:skipKwargs -and ($code -eq 400 -or $code -eq 500) -and $err -match 'chat_template_kwargs') {
            $script:skipKwargs = $true
            Write-Host "（$apiModel 不接受 chat_template_kwargs，之後都不送）"
            return Invoke-Llm $userContent
        }
        return @{ code = $code; sec = $sw.Elapsed.TotalSeconds; reqBytes = $bytes.Length; text = ""; pt = $null; ct = $null
            err = ($err -replace '\s+', ' ') }
    }
}

function New-ImagePart([byte[]]$jpeg) {
    @{ type = "image_url"; image_url = @{ url = "data:image/jpeg;base64," + [Convert]::ToBase64String($jpeg) } }
}

# ───────── 評分 ─────────
function Get-Answer([string]$s) {
    $a = $s.IndexOf('{'); $b = $s.LastIndexOf('}')
    if ($a -lt 0 -or $b -le $a) { return $null }
    try { return ($s.Substring($a, $b - $a + 1) | ConvertFrom-Json) } catch { return $null }
}

function Test-Contains([string]$text, $words) {
    foreach ($w in $words) { if (-not $text.Contains([string]$w)) { return $false } }
    return $true
}

function Measure-Answer($screen, $ans) {
    $factTexts = @()
    $eventList = @()
    if ($ans) {
        foreach ($f in @($ans.facts)) { if ($f -and $f.text) { $factTexts += [string]$f.text } }
        foreach ($e in @($ans.events)) { if ($e) { $eventList += $e } }
    }
    # 事實可以出現在 facts，也可以寫在事件標題或補充裡
    $searchable = @($factTexts) + @($eventList | ForEach-Object { "$($_.title) $($_.note)" })
    $factFound = 0
    foreach ($item in @($screen.facts)) {
        $hit = $false
        foreach ($alt in @($item)) { foreach ($t in $searchable) { if (Test-Contains $t @($alt)) { $hit = $true } } }
        if ($hit) { $factFound++ }
    }
    $eventFound = 0
    foreach ($ev in @($screen.events)) {
        $hit = $false
        foreach ($e in $eventList) {
            if ("$($e.date)" -eq $ev.date) { foreach ($k in @($ev.keywords)) { if ("$($e.title) $($e.note)".Contains([string]$k)) { $hit = $true } } }
        }
        if ($hit) { $eventFound++ }
    }
    $wrong = 0
    foreach ($t in $searchable) { foreach ($w in @($screen.wrong)) { if ($t.Contains([string]$w)) { $wrong++ } } }
    $junk = 0
    foreach ($t in $factTexts) { foreach ($w in $junkWords) { if ($t.Contains([string]$w)) { $junk++; break } } }
    return @{
        factsOut = $factTexts.Count; eventsOut = $eventList.Count
        factsExp = @($screen.facts).Count; factsFound = $factFound
        eventsExp = @($screen.events).Count; eventsFound = $eventFound
        wrong = $wrong; junk = $junk
        nameOk = [bool]($ans -and "$($ans.name)" -match 'Aze')
    }
}

# ───────── 開始跑（每一輪依畫面、送法輪流，避免某種送法都剛好碰到伺服器忙的時段）─────────
$stampNow = Get-Date -Format "yyyyMMdd_HHmmss"
$csvPath = Join-Path $outDir "funnel_log_$stampNow.csv"
$rawPath = Join-Path $outDir "raw_$stampNow.txt"
$rows = New-Object System.Collections.ArrayList
$n = 0
$total = $screens.Count * $Methods.Count * $Runs

for ($run = 1; $run -le $Runs; $run++) {
    foreach ($s in $screens) {
        $p = $prepared[$s.stamp]
        $order = @($Methods)
        if ($run % 2 -eq 0) { [array]::Reverse($order) }   # 偶數輪反過來，避免順序偏差
        foreach ($m in $order) {
            $n++
            $nonce = [guid]::NewGuid().ToString("N").Substring(0, 8)
            $userText = $dateContext + "`n`n【畫面上的文字】`n" + $(if ($p.text) { $p.text } else { "（沒有讀到文字，請看截圖）" })
            $images = @()
            switch ($m) {
                "A" { $images = @(, $p.full) }
                "B" { $images = @(, $p.gray) }
                "C" { $images = @() }
                "D" { $images = @($p.crops); if ($images.Count -gt 0) { $userText += "`n`n（附圖是畫面上的照片裁切，依畫面由上到下的順序）" } }
            }
            $userText += "`n`n（請求編號 $nonce，與內容無關）"
            if ($images.Count -eq 0) {
                $content = $userText
            } else {
                $parts = New-Object System.Collections.ArrayList
                [void]$parts.Add(@{ type = "text"; text = $userText })
                foreach ($img in $images) { [void]$parts.Add((New-ImagePart $img)) }
                $content = $parts.ToArray()
            }
            $imgBytes = 0
            foreach ($img in $images) { $imgBytes += $img.Length }

            $r = Invoke-Llm $content
            $ans = if ($r.code -eq 200) { Get-Answer $r.text } else { $null }
            $sc = Measure-Answer $s $ans
            Write-Host ("[{0}/{1}] 第{2}輪 {3} {4,-16} HTTP {5} {6,5:N1} 秒  事實 {7}/{8}  事件 {9}/{10}  雜訊 {11}  猜錯 {12}" -f
                $n, $total, $run, $m, $s.name, $r.code, $r.sec, $sc.factsFound, $sc.factsExp, $sc.eventsFound, $sc.eventsExp, $sc.junk, $sc.wrong)

            [void]$rows.Add([PSCustomObject]@{
                time = (Get-Date -Format "HH:mm:ss"); model = $apiModel; method = $m; screen = $s.stamp; name = $s.name; run = $run
                http = $r.code; sec = [math]::Round($r.sec, 2); req_kb = [math]::Round($r.reqBytes / 1024, 1)
                img_kb = [math]::Round($imgBytes / 1024, 1); img_count = $images.Count
                prompt_tokens = $r.pt; completion_tokens = $r.ct; json_ok = [bool]$ans; name_ok = $sc.nameOk
                facts_out = $sc.factsOut; events_out = $sc.eventsOut
                facts_expected = $sc.factsExp; facts_found = $sc.factsFound
                events_expected = $sc.eventsExp; events_found = $sc.eventsFound
                junk = $sc.junk; wrong = $sc.wrong; error = $r.err
            })
            Add-Content -Path $rawPath -Encoding UTF8 -Value ("=== 第{0}輪 {1} {2} {3} HTTP {4} {5:N1} 秒 ===`n{6}{7}`n" -f
                $run, $m, $s.stamp, $s.name, $r.code, $r.sec, $r.text, $(if ($r.err) { "錯誤：" + $r.err } else { "" }))
        }
    }
    $rows | Export-Csv -Path $csvPath -NoTypeInformation -Encoding UTF8   # 每輪存一次，中途停掉也有資料
}

# ───────── 整理成比較表 ─────────
function Get-Median($xs) {
    $v = @($xs | Sort-Object)
    if ($v.Count -eq 0) { return $null }
    if ($v.Count % 2 -eq 1) { return $v[[int][Math]::Floor($v.Count / 2)] }
    return ($v[$v.Count / 2 - 1] + $v[$v.Count / 2]) / 2
}

$summary = foreach ($m in $Methods) {
    $all = @($rows | Where-Object { $_.method -eq $m })
    $ok = @($all | Where-Object { $_.http -eq 200 })
    $expSum = ($all | Measure-Object -Property facts_expected -Sum).Sum + ($all | Measure-Object -Property events_expected -Sum).Sum
    $hitSum = ($ok | Measure-Object -Property facts_found -Sum).Sum + ($ok | Measure-Object -Property events_found -Sum).Sum
    [PSCustomObject]@{
        送法 = $m
        次數 = $all.Count
        失敗 = $all.Count - $ok.Count
        秒數中位數 = [math]::Round((Get-Median @($ok | ForEach-Object { $_.sec })), 1)
        平均上傳KB = [math]::Round((($all | Measure-Object -Property req_kb -Average).Average), 1)
        平均輸入token = if ($ok.Count) { [int](($ok | Where-Object { $_.prompt_tokens } | Measure-Object -Property prompt_tokens -Average).Average) } else { 0 }
        JSON正確率 = if ($ok.Count) { "{0:P0}" -f (@($ok | Where-Object { $_.json_ok }).Count / $ok.Count) } else { "-" }
        找到率 = if ($expSum) { "{0:P0}" -f ($hitSum / $expSum) } else { "-" }
        雜訊事實 = ($ok | Measure-Object -Property junk -Sum).Sum
        猜錯 = ($ok | Measure-Object -Property wrong -Sum).Sum
    }
}

$table = $summary | Format-Table -AutoSize | Out-String -Width 300
$summaryPath = Join-Path $outDir "summary_$stampNow.txt"
@("實驗 A　$(Get-Date -Format 'yyyy-MM-dd HH:mm')　模型 $apiModel　伺服器 $apiBase", "",
  "找到率 = 所有畫面的正確事實＋事件，AI 找到幾成（失敗的呼叫算沒找到）",
  "雜訊事實 = 把按鈕文字之類當成事實的條數；猜錯 = 寫出不該有的猜測（例如把路上的貓寫成養貓）", "", $table) |
    Out-File -FilePath $summaryPath -Encoding utf8
Write-Host ""
Write-Host $table
Write-Host "明細：$csvPath"
Write-Host "比較表：$summaryPath"
Write-Host "AI 原始回答：$rawPath"
