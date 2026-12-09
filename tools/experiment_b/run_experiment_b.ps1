# tools/experiment_b/run_experiment_b.ps1 — 實驗 B：連續滑動時「直接送圖」vs「四層架構」（2026-12-07）
#
# 用 App「錄一段」錄下來的紀錄（rec/<時間>/ 裡每次停下來的 tree／text／shot）在電腦上重播：
#   直接送圖：每一張都把「畫面文字＋整張彩色截圖」送雲端（跟現在「看看這個人」一樣），最後再請 AI 合併成一份。
#   四層架構：每一張依序判斷
#     ② 整張畫面跟上一張比（9×8 灰階 dHash）差很少 → 丟掉（沒有真的滑）
#     ① 畫面上沒有照片 → 只留文字，不送雲端
#     ② 照片都看過了（每張照片的 dHash 跟看過的比）→ 只留文字，不送雲端
#     ④ 有新照片 → 只把新照片剪下來（彩色）送雲端描述
#     最後把所有文字（去掉重複的行）和照片描述，一次交給 AI 整理成事實。
#   ③ 手機 OCR 先不做（里程碑 6）。
# 圖片規格同 App（最長邊 1280、JPEG 75；裁圖用同樣的縮放比例）。每次請求加不同編號避開快取。
#
# 用法（在專案根目錄 ChatReader 開 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File tools\experiment_b\run_experiment_b.ps1
# 選填：
#   -Answers session_answers_143324.json   用哪一份正確答案（裡面寫了是哪一段紀錄）
#   -Session 20261207_135838   要重播哪一段（預設用答案檔裡寫的）
#   -Runs 3                    兩條路線各跑幾次（預設 3）
#   -FrameThreshold 5          整張畫面 dHash 差幾格以內算「沒變」（64 格）
#   -PhotoThreshold 10         照片 dHash 差幾格以內算「同一張」
#   -MaxFacts 15               最後整理那一步最多幾條事實（App 的提示詞是 6 條，看一個畫面用；一整段滑動要放寬）
#   -KeepTopPartial            不略過「畫面最上面只露出一截、不知道是哪篇」的照片（第一版的做法）
#   -DryRun                    只算 ①② 的判斷和 dHash 距離，不呼叫 AI（先看門檻合不合理）
#   -Model / -Base / -KeyName  同實驗 A
# 結果在 tools\experiment_b\out\

param(
    [string]$Session = "",
    [string]$Answers = "session_answers.json",
    [int]$Runs = 3,
    [int]$FrameThreshold = 5,
    [int]$PhotoThreshold = 10,
    [int]$MaxFacts = 15,
    [switch]$KeepTopPartial,
    [switch]$DryRun,
    [string]$Model = "",
    [string]$Base = "",
    [string]$KeyName = "IAI_KEY",
    [int]$TimeoutSec = 90
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
Add-Type -AssemblyName System.Drawing

$here = $PSScriptRoot
$root = Split-Path -Parent (Split-Path -Parent $here)
$outDir = Join-Path $here "out"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# 注意：Windows PowerShell 5.1 的 Get-Content 會在字串上附加隱藏屬性，丟進 ConvertTo-Json 會壞掉 → 一律用 ReadAllText
$utf8 = New-Object System.Text.UTF8Encoding $false
function Read-Text([string]$path) { [IO.File]::ReadAllText($path, $utf8).TrimStart([char]0xFEFF) }

# ───────── 設定（內部變數一律 $api… 開頭，避免跟參數撞名：PowerShell 變數不分大小寫）─────────
$props = @{}
foreach ($line in ((Read-Text (Join-Path $root "local.properties")) -split "`r?`n")) {
    if ($line -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') { $props[$matches[1]] = $matches[2].Trim() }
}
$apiBase = if ($Base) { $Base.TrimEnd('/') } else { "$($props['IAI_BASE'])".TrimEnd('/') }
$apiKey = "$($props[$KeyName])"
$apiModel = if ($Model) { $Model } elseif ($props['IAI_MODEL']) { $props['IAI_MODEL'] } else { "qwen3.8-flash-next" }
if (-not $DryRun -and (-not $apiBase -or -not $apiKey)) { Write-Host "local.properties 裡沒有 IAI_BASE 或 $KeyName"; exit 1 }
$headers = @{ Authorization = "Bearer $apiKey" }

$scanPrompt = Read-Text (Join-Path $root "tools\experiment_a\scan_prompt.txt")
$ans = (Read-Text (Join-Path $here $Answers)) | ConvertFrom-Json
$sessionName = if ($Session) { $Session } else { $ans.session }
$recDir = Join-Path $root "rec\$sessionName"
$junkWords = @($ans.junkWords)

$photoPrompt = @"
你是看圖助手。使用者在看一位新朋友的 Facebook，下面是從畫面上剪下來的照片（依由上到下的順序）。
每一張圖用一句繁體中文描述看得到的東西（30 字以內），照片上如果有字就照抄。
一張圖裡如果拼了好幾張照片，就寫在同一句裡（例如「拉麵；海邊的腳踏車；沙灘」）。回傳的句數一定要跟圖的張數一樣。
只描述看得到的，不要猜地點、關係或心情。只輸出 JSON，不要加任何說明：
{"photos":["第一張圖的描述","第二張圖的描述"]}
"@

# 最後一步（兩條路線一樣）：一整段滑動會看到好幾篇，App 原本「最多 6 條」放不下 → 改成 $MaxFacts 條
$finalPrompt = $scanPrompt.Replace("最多 6 條", "最多 $MaxFacts 條")
$mergePrompt = $finalPrompt + @"

【這次的輸入不同】你會收到同一個人好幾次讀取的結果（JSON），請合併成一份：去掉重複的事實和事件，最多 $MaxFacts 條事實，格式跟上面的【輸出】一樣。
"@

# ───────── 日期對照（跟 App 一樣，固定用錄製那天）─────────
$weekNames = @("週日", "週一", "週二", "週三", "週四", "週五", "週六")
function Format-Day([datetime]$d) { "{0}（{1}）" -f $d.ToString("yyyy-MM-dd"), $weekNames[[int]$d.DayOfWeek] }
$day0 = [datetime]::ParseExact($ans.collectDate, "yyyy-MM-dd", $null)
$dateContext = "今天是 $(Format-Day $day0)。`n接下來的日期對照：" + ((1..21 | ForEach-Object { Format-Day $day0.AddDays($_) }) -join "、")

# ───────── 圖片工具 ─────────
$jpegCodec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq "image/jpeg" }

function Get-Jpeg([System.Drawing.Bitmap]$src, [double]$scale) {
    $nw = [Math]::Max(1, [int][Math]::Round($src.Width * $scale))
    $nh = [Math]::Max(1, [int][Math]::Round($src.Height * $scale))
    $dst = New-Object System.Drawing.Bitmap $nw, $nh
    $g = [System.Drawing.Graphics]::FromImage($dst)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.DrawImage($src, (New-Object System.Drawing.Rectangle 0, 0, $nw, $nh))
    $g.Dispose()
    $ep = New-Object System.Drawing.Imaging.EncoderParameters 1
    $ep.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter ([System.Drawing.Imaging.Encoder]::Quality), ([long]75)
    $ms = New-Object IO.MemoryStream
    $dst.Save($ms, $jpegCodec, $ep)
    $dst.Dispose()
    return , $ms.ToArray()
}

# dHash：縮成 9×8 灰階，每一格跟右邊那格比亮暗 → 64 個 0／1（用字串存，方便比）
function Get-DHash([System.Drawing.Bitmap]$src) {
    $small = New-Object System.Drawing.Bitmap 9, 8
    $g = [System.Drawing.Graphics]::FromImage($small)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBilinear
    $g.DrawImage($src, (New-Object System.Drawing.Rectangle 0, 0, 9, 8))
    $g.Dispose()
    $sb = New-Object System.Text.StringBuilder
    for ($y = 0; $y -lt 8; $y++) {
        for ($x = 0; $x -lt 8; $x++) {
            $a = $small.GetPixel($x, $y); $b = $small.GetPixel($x + 1, $y)
            $la = 0.299 * $a.R + 0.587 * $a.G + 0.114 * $a.B
            $lb = 0.299 * $b.R + 0.587 * $b.G + 0.114 * $b.B
            [void]$sb.Append($(if ($la -lt $lb) { "1" } else { "0" }))
        }
    }
    $small.Dispose()
    return $sb.ToString()
}

function Get-Hamming([string]$h1, [string]$h2) {
    $d = 0
    for ($i = 0; $i -lt 64; $i++) { if ($h1[$i] -ne $h2[$i]) { $d++ } }
    return $d
}

# 從節點樹找照片：desc 以「相片」開頭、看得到、寬高都至少 200 px
# 同時算「貼文記號」：貼文 = 內文前 20 字｜相片N／M；限動 = 限動｜發文者｜限時動態N／M；
# 畫面最上面只露出一截、發文者和內文已經捲出去的照片，記號是空的（只能用 dHash 比）
function Get-PhotoRects([string]$treePath) {
    $all = @((Read-Text $treePath) -split "`r?`n" | Where-Object { $_ -notmatch '\[看不到\]' })
    $story = $null
    foreach ($line in $all) {
        if ($line -match 'desc=限時動態(\d+／\d+)') {
            $nm = $matches[1]   # 先存起來：下面的 -match 會蓋掉 $matches
            $who = ""
            foreach ($l2 in $all) { if ($l2 -match 'desc=(.+?)的大頭貼照') { $who = $matches[1]; break } }
            $story = "限動｜$who｜$nm"
            break
        }
    }
    $rects = @()
    $cap = $null; $afterHeader = $false
    foreach ($line in $all) {
        if ($line -match '貼文適用的更多選項') { $cap = $null; $afterHeader = $true; continue }
        if ($afterHeader -and $null -eq $cap -and $line -match 'ViewGroup id=\S+ text=(.+?) desc=.*\[可點\]' -and $matches[1] -notmatch '分享對象') {
            $c = $matches[1]; $cap = $c.Substring(0, [Math]::Min(20, $c.Length)); continue
        }
        if ($line -match 'desc=(相片\S*).*bounds=\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
            $which = $matches[1] -replace '，展開相片', ''
            $x1 = [int]$matches[2]; $y1 = [int]$matches[3]; $x2 = [int]$matches[4]; $y2 = [int]$matches[5]
            if (($x2 - $x1) -ge 200 -and ($y2 - $y1) -ge 200) {
                $key = if ($story) { $story } elseif ($cap) { "$cap｜$which" } else { "" }
                $rects += , @{ r = @($x1, $y1, $x2, $y2); key = $key }
            }
        }
    }
    return , $rects
}

# ───────── 讀入這段紀錄，先把每一張的圖片、dHash 準備好 ─────────
$frames = @()
$shots = @(Get-ChildItem $recDir -Filter "*_shot.jpg" | Sort-Object Name)
if ($shots.Count -eq 0) { Write-Host "找不到 $recDir 裡的截圖"; exit 1 }
$hashWatch = New-Object System.Diagnostics.Stopwatch
$hashCount = 0
foreach ($f in $shots) {
    $name = $f.Name -replace '_shot\.jpg$', ''
    $src = [System.Drawing.Bitmap]::FromFile($f.FullName)
    $scale = [Math]::Min(1.0, 1280.0 / [Math]::Max($src.Width, $src.Height))
    $hashWatch.Start(); $frameHash = Get-DHash $src; $hashWatch.Stop(); $hashCount++
    $photos = @()
    foreach ($pr in (Get-PhotoRects (Join-Path $recDir "${name}_tree.txt"))) {
        $r = $pr.r
        $rect = New-Object System.Drawing.Rectangle $r[0], $r[1], ($r[2] - $r[0]), ($r[3] - $r[1])
        $piece = $src.Clone($rect, $src.PixelFormat)
        $hashWatch.Start(); $ph = Get-DHash $piece; $hashWatch.Stop(); $hashCount++
        $photos += , @{ hash = $ph; key = $pr.key; y1 = $r[1]; jpeg = (Get-Jpeg $piece $scale); rect = "[$($r[0]),$($r[1])][$($r[2]),$($r[3])]" }
        $piece.Dispose()
    }
    $full = Get-Jpeg $src $scale
    $src.Dispose()
    $frames += , @{ name = $name; hash = $frameHash; photos = $photos; full = $full; text = (Read-Text (Join-Path $recDir "${name}_text.txt")).Trim() }
}
$hashMs = $hashWatch.Elapsed.TotalMilliseconds / [Math]::Max(1, $hashCount)
Write-Host ("讀入 {0}：{1} 張，dHash 平均每次 {2:N1} 毫秒（電腦上量的）" -f $sessionName, $frames.Count, $hashMs)

# ───────── 四層架構的判斷（不呼叫 AI，每一輪都一樣）─────────
$plan = @()
$prevHash = $null
$seenPhotos = @()
$seenKeys = New-Object 'System.Collections.Generic.HashSet[string]'
$caughtByKey = 0; $caughtByHash = 0; $skippedTop = 0
foreach ($fr in $frames) {
    $dist = if ($prevHash) { Get-Hamming $fr.hash $prevHash } else { -1 }
    $prevHash = $fr.hash
    $newPhotos = @(); $photoNotes = @()
    if ($dist -ge 0 -and $dist -le $FrameThreshold) {
        $decision = "②丟掉（畫面幾乎沒變）"
    } elseif ($fr.photos.Count -eq 0) {
        $decision = "①只留文字（沒有照片）"
    } else {
        foreach ($p in $fr.photos) {
            $best = 64
            foreach ($s in $seenPhotos) { $d = Get-Hamming $p.hash $s; if ($d -lt $best) { $best = $d } }
            # 畫面最上面只露出一截、發文者和內文已經捲出去：多半是上一張看過的那篇的尾巴，剪下來也多是 FB 介面 → 略過
            if (-not $KeepTopPartial -and -not $p.key -and $p.y1 -le 215) {
                $photoNotes += "$($p.rect) 略過（畫面最上面只露出一截，不知道是哪篇）"; $skippedTop++; continue
            }
            # 先用貼文記號認（同一篇的同一張，換了位置也認得），認不出來才用照片 dHash
            if ($p.key -and $seenKeys.Contains($p.key)) {
                $photoNotes += "$($p.rect) 貼文記號看過（$($p.key)）"; $caughtByKey++; continue
            }
            if ($best -le $PhotoThreshold) {
                $photoNotes += "$($p.rect) dHash 看過（差 $best 格）"; $caughtByHash++
                if ($p.key) { [void]$seenKeys.Add($p.key) }
                continue
            }
            $photoNotes += "$($p.rect) 新照片（$(if ($p.key) { $p.key } else { '不知道是哪篇' })，dHash 最接近差 $best 格）"
            $newPhotos += , $p
            $seenPhotos += $p.hash
            if ($p.key) { [void]$seenKeys.Add($p.key) }
        }
        $decision = if ($newPhotos.Count -eq 0) { "②只留文字（照片都看過了）" } else { "④送新照片 $($newPhotos.Count) 張" }
    }
    $plan += , @{ frame = $fr; dist = $dist; decision = $decision; newPhotos = $newPhotos; notes = ($photoNotes -join "；") }
    Write-Host ("{0}  跟上一張差 {1,2} 格  照片 {2} 張  → {3}  {4}" -f $fr.name, $dist, $fr.photos.Count, $decision, ($photoNotes -join "；"))
}
$stampNow = Get-Date -Format "yyyyMMdd_HHmmss"
$plan | ForEach-Object { [PSCustomObject]@{ frame = $_.frame.name; dist_to_prev = $_.dist; photos = $_.frame.photos.Count; decision = $_.decision; new_photos = $_.newPhotos.Count; notes = $_.notes } } |
    Export-Csv -Path (Join-Path $outDir "plan_$stampNow.csv") -NoTypeInformation -Encoding UTF8
if ($DryRun) { Write-Host "第 ② 層擋掉的照片：用貼文記號認出 $caughtByKey 張、用照片 dHash 認出 $caughtByHash 張、略過最上面一截 $skippedTop 張"; Write-Host "（DryRun：只算判斷，不呼叫 AI）"; exit 0 }

# ───────── 呼叫 AI ─────────
$script:skipKwargs = $false
function Invoke-Llm([string]$system, $userContent) {
    $body = @{
        model = $apiModel; temperature = 0.3
        messages = @(@{ role = "system"; content = $system }, @{ role = "user"; content = $userContent })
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
            text = "$($obj.choices[0].message.content)".Trim(); pt = $obj.usage.prompt_tokens; ct = $obj.usage.completion_tokens; err = "" }
    } catch {
        $sw.Stop()
        $code = 0
        if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
        $err = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        if (-not $script:skipKwargs -and ($code -eq 400 -or $code -eq 500) -and $err -match 'chat_template_kwargs') {
            $script:skipKwargs = $true
            return Invoke-Llm $system $userContent
        }
        return @{ code = $code; sec = $sw.Elapsed.TotalSeconds; reqBytes = $bytes.Length; text = ""; pt = $null; ct = $null; err = ($err -replace '\s+', ' ') }
    }
}

function New-Content([string]$text, $images) {
    $text += "`n`n（請求編號 $([guid]::NewGuid().ToString('N').Substring(0, 8))，與內容無關）"
    if (@($images).Count -eq 0) { return $text }
    $parts = New-Object System.Collections.ArrayList
    [void]$parts.Add(@{ type = "text"; text = $text })
    foreach ($img in $images) { [void]$parts.Add(@{ type = "image_url"; image_url = @{ url = "data:image/jpeg;base64," + [Convert]::ToBase64String($img) } }) }
    return $parts.ToArray()
}

function Get-Json([string]$s) {
    $a = $s.IndexOf('{'); $b = $s.LastIndexOf('}')
    if ($a -lt 0 -or $b -le $a) { return $null }
    try { return ($s.Substring($a, $b - $a + 1) | ConvertFrom-Json) } catch { return $null }
}

function Test-Contains([string]$text, $words) {
    foreach ($w in $words) { if (-not $text.Contains([string]$w)) { return $false } }
    return $true
}

function Measure-Facts($factTexts, $eventList) {
    $searchable = @($factTexts) + @($eventList | ForEach-Object { "$($_.title) $($_.note)" })
    $fFound = 0
    foreach ($item in @($ans.facts)) {
        $hit = $false
        foreach ($alt in @($item)) { foreach ($t in $searchable) { if (Test-Contains $t @($alt)) { $hit = $true } } }
        if ($hit) { $fFound++ }
    }
    $eFound = 0
    foreach ($ev in @($ans.events)) {
        $hit = $false
        foreach ($e in $eventList) { if ("$($e.date)" -eq $ev.date) { foreach ($k in @($ev.keywords)) { if ("$($e.title) $($e.note)".Contains([string]$k)) { $hit = $true } } } }
        if ($hit) { $eFound++ }
    }
    $wrong = 0; foreach ($t in $searchable) { foreach ($w in @($ans.wrong)) { if ($t.Contains([string]$w)) { $wrong++ } } }
    $junk = 0; foreach ($t in $factTexts) { foreach ($w in $junkWords) { if ($t.Contains([string]$w)) { $junk++; break } } }
    return @{ found = $fFound + $eFound; expected = @($ans.facts).Count + @($ans.events).Count; wrong = $wrong; junk = $junk; facts = @($factTexts).Count }
}

function Get-FactsEvents($j) {
    $fs = @(); $es = @()
    if ($j) {
        foreach ($f in @($j.facts)) { if ($f -and $f.text) { $fs += [string]$f.text } }
        foreach ($e in @($j.events)) { if ($e) { $es += $e } }
    }
    return @{ facts = $fs; events = $es }
}

$calls = New-Object System.Collections.ArrayList
$results = New-Object System.Collections.ArrayList
$rawPath = Join-Path $outDir "raw_$stampNow.txt"

function Add-Call($run, $pipeline, $stage, $frameName, $r, [int]$imgCount, [int]$imgBytes) {
    [void]$calls.Add([PSCustomObject]@{ run = $run; pipeline = $pipeline; stage = $stage; frame = $frameName
        http = $r.code; sec = [math]::Round($r.sec, 2); req_kb = [math]::Round($r.reqBytes / 1024, 1)
        img_count = $imgCount; img_kb = [math]::Round($imgBytes / 1024, 1); prompt_tokens = $r.pt; completion_tokens = $r.ct; error = $r.err })
    Add-Content -Path $rawPath -Encoding UTF8 -Value ("=== 第{0}輪 {1} {2} {3} HTTP {4} {5:N1} 秒 ===`n{6}{7}`n" -f $run, $pipeline, $stage, $frameName, $r.code, $r.sec, $r.text, $(if ($r.err) { "錯誤：" + $r.err } else { "" }))
}

for ($run = 1; $run -le $Runs; $run++) {
    # 輪流先跑哪一條，避免某一條都碰到伺服器忙的時段
    $order = if ($run % 2 -eq 1) { @("直接送圖", "四層架構") } else { @("四層架構", "直接送圖") }
    foreach ($pipe in $order) {
        if ($pipe -eq "直接送圖") {
            $perFrame = @()
            foreach ($fr in $frames) {
                $user = $dateContext + "`n`n【畫面上的文字】`n" + $(if ($fr.text) { $fr.text } else { "（沒有讀到文字，請看截圖）" })
                $r = Invoke-Llm $scanPrompt (New-Content $user @(, $fr.full))
                Add-Call $run $pipe "每張送整張截圖" $fr.name $r 1 $fr.full.Length
                Write-Host ("[第{0}輪 直接送圖] {1} HTTP {2} {3:N1} 秒" -f $run, $fr.name, $r.code, $r.sec)
                if ($r.code -eq 200) { $perFrame += $r.text }
            }
            # 不合併：把每張的事實全部加起來（上限，參考用）
            $allF = @(); $allE = @()
            foreach ($t in $perFrame) { $fe = Get-FactsEvents (Get-Json $t); $allF += $fe.facts; $allE += $fe.events }
            $unionScore = Measure-Facts $allF $allE
            # 合併成一份（跟四層架構最後一步對等）
            $user = $dateContext + "`n`n【每次讀取的結果】`n" + ($perFrame -join "`n")
            $r = Invoke-Llm $mergePrompt (New-Content $user @())
            Add-Call $run $pipe "最後合併" "-" $r 0 0
            $fe = Get-FactsEvents (Get-Json $r.text)
            $finalScore = Measure-Facts $fe.facts $fe.events
        } else {
            $lines = New-Object System.Collections.Generic.List[string]
            $seenLines = New-Object 'System.Collections.Generic.HashSet[string]'
            $descs = @()
            foreach ($pl in $plan) {
                if ($pl.decision -like "②丟掉*") { continue }
                foreach ($ln in ($pl.frame.text -split "`r?`n")) { $t = $ln.Trim(); if ($t -and $seenLines.Add($t)) { $lines.Add($t) } }
                if ($pl.newPhotos.Count -gt 0) {
                    $imgs = @($pl.newPhotos | ForEach-Object { , $_.jpeg })
                    $bytesSum = 0; foreach ($i in $imgs) { $bytesSum += $i.Length }
                    $r = Invoke-Llm $photoPrompt (New-Content "請描述這些照片。" $imgs)
                    Add-Call $run $pipe "④描述新照片" $pl.frame.name $r $imgs.Count $bytesSum
                    Write-Host ("[第{0}輪 四層架構] {1} 送 {2} 張新照片 HTTP {3} {4:N1} 秒" -f $run, $pl.frame.name, $imgs.Count, $r.code, $r.sec)
                    $j = Get-Json $r.text
                    if ($j) {
                        # 照片描述跟它所屬的貼文（第 ① 層讀到的內文）綁在一起，AI 才知道這張照片是哪件事
                        $ds = @($j.photos)
                        for ($k = 0; $k -lt $ds.Count; $k++) {
                            if (-not $ds[$k]) { continue }
                            $pk = if ($k -lt $pl.newPhotos.Count) { "$($pl.newPhotos[$k].key)" } else { "" }
                            $kp = $pk -split '｜'
                            $label = if (-not $pk) { "（不知道是哪篇）" }
                                     elseif ($kp[0] -eq "限動") { "$($kp[1]) 的限動（第 $($kp[2]) 則）" }
                                     else { "貼文「$($kp[0])」的$($kp[1])" }
                            $descs += "$label：$($ds[$k])"
                        }
                    }
                }
            }
            $user = $dateContext + "`n`n【畫面上的文字（滑動過程中看到的，已去掉重複）】`n" + ($lines -join "`n") +
                "`n`n【照片描述（依所屬貼文；照片內容也是這個人的事）】`n" + $(if ($descs.Count) { ($descs | ForEach-Object { "- $_" }) -join "`n" } else { "（沒有）" })
            $r = Invoke-Llm $finalPrompt (New-Content $user @())
            Add-Call $run $pipe "最後整理（只送文字）" "-" $r 0 0
            Write-Host ("[第{0}輪 四層架構] 最後整理 HTTP {1} {2:N1} 秒" -f $run, $r.code, $r.sec)
            $fe = Get-FactsEvents (Get-Json $r.text)
            $finalScore = Measure-Facts $fe.facts $fe.events
            $unionScore = $null
        }
        $mine = @($calls | Where-Object { $_.run -eq $run -and $_.pipeline -eq $pipe })
        [void]$results.Add([PSCustomObject]@{
            run = $run; pipeline = $pipe
            calls = $mine.Count; image_calls = @($mine | Where-Object { $_.img_count -gt 0 }).Count
            failed = @($mine | Where-Object { $_.http -ne 200 }).Count
            total_sec = [math]::Round(($mine | Measure-Object -Property sec -Sum).Sum, 1)
            upload_kb = [math]::Round(($mine | Measure-Object -Property req_kb -Sum).Sum, 0)
            prompt_tokens = ($mine | Measure-Object -Property prompt_tokens -Sum).Sum
            found = $finalScore.found; expected = $finalScore.expected; wrong = $finalScore.wrong; junk = $finalScore.junk
            union_found = $(if ($unionScore) { $unionScore.found } else { "" })
        })
        Write-Host ("== 第{0}輪 {1}：呼叫 {2} 次、總共 {3:N1} 秒、上傳 {4} KB、找到 {5}/{6}" -f $run, $pipe, $mine.Count,
            ($mine | Measure-Object -Property sec -Sum).Sum, [int](($mine | Measure-Object -Property req_kb -Sum).Sum), $finalScore.found, $finalScore.expected)
    }
    $calls | Export-Csv -Path (Join-Path $outDir "calls_$stampNow.csv") -NoTypeInformation -Encoding UTF8
    $results | Export-Csv -Path (Join-Path $outDir "results_$stampNow.csv") -NoTypeInformation -Encoding UTF8
}

# ───────── 比較表 ─────────
$summary = foreach ($pipe in @("直接送圖", "四層架構")) {
    $rs = @($results | Where-Object { $_.pipeline -eq $pipe })
    [PSCustomObject]@{
        路線 = $pipe
        送雲端次數 = [math]::Round(($rs | Measure-Object -Property calls -Average).Average, 1)
        其中看圖 = [math]::Round(($rs | Measure-Object -Property image_calls -Average).Average, 1)
        失敗 = ($rs | Measure-Object -Property failed -Sum).Sum
        AI總秒數 = [math]::Round(($rs | Measure-Object -Property total_sec -Average).Average, 1)
        總上傳KB = [math]::Round(($rs | Measure-Object -Property upload_kb -Average).Average, 0)
        總輸入token = [int](($rs | Measure-Object -Property prompt_tokens -Average).Average)
        找到 = "{0:N1}/{1}" -f (($rs | Measure-Object -Property found -Average).Average), $rs[0].expected
        雜訊 = ($rs | Measure-Object -Property junk -Sum).Sum
        猜錯 = ($rs | Measure-Object -Property wrong -Sum).Sum
    }
}
$catchLine = "第 ② 層擋掉的照片：用貼文記號認出 $caughtByKey 張、用照片 dHash 認出 $caughtByHash 張、略過畫面最上面露出一截的 $skippedTop 張"
$layerCount = $plan | Group-Object { ($_.decision -split '（')[0] -replace '\s*\d+\s*張$', '' } | ForEach-Object { "{0}：{1} 張" -f $_.Name, $_.Count }
$table = $summary | Format-Table -AutoSize | Out-String -Width 300
$summaryPath = Join-Path $outDir "summary_$stampNow.txt"
# 注意：-f 的優先順序比逗號低，每個 -f 都要用括號包起來，不然後面整串都會被當成格式參數
$unionAvg = ($results | Where-Object { $_.pipeline -eq '直接送圖' } | Measure-Object -Property union_found -Average).Average
@(
    ("實驗 B　{0}　紀錄 {1}（{2} 張）　模型 {3}　每條路線 {4} 次" -f (Get-Date -Format 'yyyy-MM-dd HH:mm'), $sessionName, $frames.Count, $apiModel, $Runs),
    ("門檻：整張畫面差 ≤ {0} 格算沒變；照片差 ≤ {1} 格算看過（共 64 格）；dHash 每次 {2:N1} 毫秒（電腦上量的）；最後整理最多 {3} 條事實" -f $FrameThreshold, $PhotoThreshold, $hashMs, $MaxFacts),
    "",
    "四層架構每張的判斷：",
    ($layerCount -join "；"),
    $catchLine,
    "",
    ("直接送圖如果不合併、把每張的事實全部加起來，平均找到：{0:N1}" -f $unionAvg),
    "",
    $table
) | Out-File -FilePath $summaryPath -Encoding utf8
Write-Host ""
Write-Host ($layerCount -join "；")
Write-Host $catchLine
Write-Host $table
Write-Host "比較表：$summaryPath"
