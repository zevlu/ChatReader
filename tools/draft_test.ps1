# tools/draft_test.ps1 — 在電腦上測「推薦列」的提示詞（2026-12-14 v3 版）
#
# 題目：tools\draft_cases.json（只改這個檔就能加題目）
# 提示詞：直接讀 App 裡 DraftExpander.kt 的 SYSTEM_PROMPT（現在是 v3），用跟 App 一樣的方式組訊息、呼叫 iAI Hub。
# 加 -Compare：同時跑舊版 tools\prompts\draft_v2.txt，並產生「盲測表」（不標版本、順序打亂）給人挑。
#
# 用法（在專案根目錄 ChatReader 開 PowerShell 或 cmd）：
#   powershell -ExecutionPolicy Bypass -File tools\draft_test.ps1
#   powershell -ExecutionPolicy Bypass -File tools\draft_test.ps1 -Compare
#   powershell -ExecutionPolicy Bypass -File tools\draft_test.ps1 -Compare -PlainBlind   （盲測表拿掉標點，只比內容）
#   加 -Cases draft_cases_holdout.json 換成驗證用新題（改提示詞時不要看著它調）
# 選填：-Model gpt-5.4-mini（預設用 local.properties 的 IAI_MODEL）
#
# 金鑰從 local.properties 讀，不會印出來。輸出（都不進 git）：
#   tools\draft_test_result.txt  每題原文＋自動檢查
#   tools\draft_blind.txt        盲測表（-Compare 才有）
#   tools\draft_blind_key.txt    盲測答案（-Compare 才有；填完盲測表再打開）
#
# 自動檢查的項目來自專案知識「29_說話風格研究」：真人朋友之間幾乎不道歉、不道謝、不用安慰套語，
# 句尾幾乎不用句號、很少用「～」；另外檢查簡體字、數字有沒有保留、有沒有編理由或多答應、指令有沒有照抄、
# 題目的 forbid 禁用詞（例如還沒答應卻寫「好啊」），以及每題三則有沒有重複、「啦」「欸」有沒有用太多（12/14 加）。
param([string]$Model = "", [switch]$Compare, [switch]$PlainBlind, [string]$Cases = "draft_cases.json")
# 注意：PowerShell 變數不分大小寫，題目清單不能叫 $cases（會蓋掉 $Cases 參數），所以叫 $caseList
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$root = Split-Path -Parent $PSScriptRoot
$utf8Bom = New-Object Text.UTF8Encoding $true

# ───────── 讀 local.properties ─────────
$props = @{}
foreach ($line in [IO.File]::ReadAllLines((Join-Path $root "local.properties"), [Text.Encoding]::UTF8)) {
    if ($line -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.*)$') { $props[$matches[1]] = $matches[2].Trim() }
}
$apiBase = "$($props['IAI_BASE'])".TrimEnd('/')
$apiKey = "$($props['IAI_KEY'])"
$useModel = if ($Model) { $Model } else { "$($props['IAI_MODEL'])" }
if (-not $apiBase -or -not $apiKey -or -not $useModel) { Write-Host "local.properties 裡缺 IAI_BASE、IAI_KEY 或 IAI_MODEL"; exit 1 }
$headers = @{ Authorization = "Bearer $apiKey" }

# ───────── 題目 ─────────
$casesPath = Join-Path $PSScriptRoot $Cases
if (-not (Test-Path $casesPath)) { Write-Host "找不到題目檔 $casesPath"; exit 1 }
$caseList = @(([IO.File]::ReadAllText($casesPath, [Text.Encoding]::UTF8) | ConvertFrom-Json).cases)
if ($caseList.Count -eq 0) { Write-Host "$Cases 裡沒有題目"; exit 1 }

# ───────── 提示詞 ─────────
$kt = [IO.File]::ReadAllText((Join-Path $root "app\src\friend\java\com\example\chatreader\DraftExpander.kt"), [Text.Encoding]::UTF8)
$m = [regex]::Match($kt, '(?s)SYSTEM_PROMPT = """\r?\n(.*?)\r?\n\s*"""\.trimIndent\(\)')
if (-not $m.Success) { Write-Host "在 DraftExpander.kt 找不到 SYSTEM_PROMPT"; exit 1 }
$promptNow = (($m.Groups[1].Value -split "\r?\n") | ForEach-Object { $_ -replace '^ {8}', '' }) -join "`n"

$versions = New-Object System.Collections.Generic.List[object]
# 新版用「【我打的】」並附記憶；舊版 v2 用「【我打的草稿】」、不認得記憶段落
$versions.Add(@{ name = "v3"; system = $promptNow; label = "【我打的】"; memory = $true })
if ($Compare) {
    $v2Path = Join-Path $PSScriptRoot "prompts\draft_v2.txt"
    if (-not (Test-Path $v2Path)) { Write-Host "找不到 $v2Path"; exit 1 }
    $v2 = [IO.File]::ReadAllText($v2Path, [Text.Encoding]::UTF8) -replace "`r`n", "`n"
    $versions.Add(@{ name = "v2"; system = $v2.Trim(); label = "【我打的草稿】"; memory = $false })
}
Write-Host ("iAI Hub：{0}　模型：{1}　題目 {2}（{3} 題）　版本：{4}" -f $apiBase, $useModel, $Cases, $caseList.Count, (($versions | ForEach-Object { $_.name }) -join "、"))

# 跟 DraftExpander.buildUser 一樣的組法
function Build-User($chat, [string]$draft, [string]$memory, [string]$label) {
    $lines = @($chat | Where-Object { "$_".Trim() } | Select-Object -Last 12)
    $sb = ($lines -join "`n")
    $lastThem = -1
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i].StartsWith("對方：")) { $lastThem = $i } }
    if ($lastThem -ge 0) {
        $first = $lastThem
        while ($first -gt 0 -and $lines[$first - 1].StartsWith("對方：")) { $first-- }
        $sb += "`n`n【現在要回的訊息】`n" + ($lines[$first..$lastThem] -join "`n")
    }
    if ($memory -and $memory.Trim()) { $sb += "`n`n【你記得關於對方的事】`n" + $memory.Trim() }
    return $sb + "`n`n" + $label + "`n" + $draft.Trim()
}

function Invoke-Chat([string]$system, [string]$user, [bool]$noThink) {
    $body = @{ model = $useModel; temperature = 0.5; messages = @(@{ role = "system"; content = $system }, @{ role = "user"; content = $user }) }
    if ($noThink) { $body.chat_template_kwargs = @{ enable_thinking = $false } }
    $json = $body | ConvertTo-Json -Depth 10 -Compress
    $sw = [Diagnostics.Stopwatch]::StartNew()
    try {
        $resp = Invoke-WebRequest -Uri "$apiBase/chat/completions" -Method Post -Headers $headers `
            -ContentType "application/json; charset=utf-8" -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 60 -UseBasicParsing
        $sw.Stop()
        $obj = ([Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray())) | ConvertFrom-Json
        return @{ code = 200; sec = $sw.Elapsed.TotalSeconds; text = "$($obj.choices[0].message.content)".Trim() }
    } catch {
        $sw.Stop()
        $code = 0; if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
        $err = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        return @{ code = $code; sec = $sw.Elapsed.TotalSeconds; text = "錯誤：" + ($err -replace '\s+', ' ') }
    }
}
$script:skipKwargs = $false
function Invoke-LikeApp([string]$system, [string]$user) {
    $r = Invoke-Chat $system $user (-not $script:skipKwargs)
    if (-not $script:skipKwargs -and ($r.code -eq 400 -or ($r.code -eq 500 -and $r.text -match 'chat_template_kwargs'))) {
        $script:skipKwargs = $true
        $r = Invoke-Chat $system $user $false
    }
    return $r
}

function Parse-Reply([string]$text) {
    $a = $text.IndexOf('{'); $b = $text.LastIndexOf('}')
    if ($a -lt 0 -or $b -le $a) { return $null }
    try { return ($text.Substring($a, $b - $a + 1) | ConvertFrom-Json) } catch { }
    # 12/14：有些模型會把同一段 JSON 連續輸出兩次 → 只取第一段完整的（跟 LlmClient.extractJson 一樣）
    $depth = 0; $inStr = $false; $esc = $false
    for ($i = $a; $i -lt $text.Length; $i++) {
        $ch = $text[$i]
        if ($inStr) {
            if ($esc) { $esc = $false } elseif ($ch -eq '\') { $esc = $true } elseif ($ch -eq '"') { $inStr = $false }
            continue
        }
        if ($ch -eq '"') { $inStr = $true }
        elseif ($ch -eq '{') { $depth++ }
        elseif ($ch -eq '}') {
            $depth--
            if ($depth -eq 0) {
                try { return ($text.Substring($a, $i - $a + 1) | ConvertFrom-Json) } catch { return $null }
            }
        }
    }
    return $null
}

# ───────── 自動檢查（每一則回覆） ─────────
$simplified = '这们说时为会过还没对开关紧张试备习吗让给个讯发东车问门见现'
# 疑似「編理由或多答應」：回覆裡有、但聊天／記憶／使用者打的字都沒有的詞
$reasonWords = @('有事', '要忙', '在忙', '很忙', '行程', '不舒服', '太累', '加班', '上課', '打工', '讀書', '考試', '報告', '回家', '下次再約', '改天', '下次一定')
$checkNames = @('道歉', '道謝', '套語', '句號結尾', '有～', '有逗號', '簡體', '數字不見', '超過30字', '疑似編理由', '指令照抄', '只剩敷衍', '留空格', '禁用詞')
function Test-Reply([string]$t, $c) {
    $context = (@($c.chat) -join " ") + " " + "$($c.memory)" + " " + "$($c.draft)"
    $t2 = $t -replace '因為【原因】', ''
    $nums = @([regex]::Matches("$($c.draft)", '\d+') | ForEach-Object { $_.Value })
    $f = [ordered]@{}
    $f['道歉'] = [bool]($t -match '不好意思|抱歉|對不起')
    $f['道謝'] = [bool]($t -match '謝')
    $f['套語'] = [bool]($t -match '辛苦了|抱抱你|苛責|別難過|不要難過|沒什麼大不了')
    $f['句號結尾'] = $t.TrimEnd().EndsWith('。')
    $f['有～'] = [bool]($t -match '～|~')
    $f['有逗號'] = $t.Contains('，')
    $f['簡體'] = (@($simplified.ToCharArray() | Where-Object { $t.Contains([string]$_) }).Count -gt 0)
    $f['數字不見'] = (@($nums | Where-Object { -not $t.Contains($_) }).Count -gt 0)
    $f['超過30字'] = ($t.Length -gt 30)
    $f['疑似編理由'] = (@($reasonWords | Where-Object { $t2.Contains($_) -and -not $context.Contains($_) }).Count -gt 0)
    $f['指令照抄'] = ("$($c.type)" -eq '指令' -and ($t.Contains('/') -or $t.Contains("$($c.draft)".Trim()) -or $t -match '幫我婉拒|隨便回'))
    $f['只剩敷衍'] = [bool]($t.Trim() -match '^(喔|哦|哈哈+|笑死|XD)$')
    # 12/14：nemotron-ultra 會留「因為【原因】」這種要人自己填的空格（App 會直接丟掉這則）
    $f['留空格'] = ($t.Contains('【') -or $t.Contains('】'))
    $f['禁用詞'] = (@(@($c.forbid) | Where-Object { $_ -and $t.Contains("$_") }).Count -gt 0)
    return $f
}

# ───────── 跑 ─────────
$results = @{}
foreach ($v in $versions) {
    Write-Host ""
    Write-Host "===== $($v.name) ====="
    $list = New-Object System.Collections.Generic.List[object]
    foreach ($c in $caseList) {
        $mem = if ($v.memory) { "$($c.memory)" } else { "" }
        $user = Build-User $c.chat "$($c.draft)" $mem $v.label
        Write-Host ("▶ {0} {1}「{2}」…" -f $c.id, $c.name, $c.draft) -NoNewline
        $r = Invoke-LikeApp $v.system $user
        $replies = @(); $mode = ""
        if ($r.code -eq 200) {
            $obj = Parse-Reply $r.text
            if ($obj) { $replies = @($obj.replies | Where-Object { $_ -and "$($_.text)".Trim() }); $mode = "$($obj.mode)" }
        }
        Write-Host (" HTTP {0} {1} 秒，{2} 則{3}" -f $r.code, [math]::Round($r.sec, 1), $replies.Count, $(if ($mode) { "，判斷：$mode" } else { "" }))
        $list.Add([pscustomobject]@{ case = $c; sec = $r.sec; code = $r.code; raw = $r.text; mode = $mode; replies = $replies })
    }
    $results[$v.name] = $list
}

# ───────── 統計表（每個版本一行，數字＝有問題的回覆則數） ─────────
$rows = @()
foreach ($v in $versions) {
    $list = $results[$v.name]
    $counts = [ordered]@{}; foreach ($n in $checkNames) { $counts[$n] = 0 }
    $total = 0; $modeWrong = 0; $failed = 0; $dupCases = 0; $particleCases = 0
    foreach ($x in $list) {
        if ($x.replies.Count -eq 0) { $failed++ }
        $texts = @($x.replies | ForEach-Object { "$($_.text)".Trim() })
        if ($texts.Count -ne @($texts | Select-Object -Unique).Count) { $dupCases++ }
        $joined = $texts -join ' '
        if ([regex]::Matches($joined, '啦').Count -gt 2 -or [regex]::Matches($joined, '欸').Count -gt 1) { $particleCases++ }
        if ($v.name -ne 'v2' -and $x.mode -and $x.mode -ne "$($x.case.type)") { $modeWrong++ }
        foreach ($rp in $x.replies) {
            $total++
            $f = Test-Reply "$($rp.text)" $x.case
            foreach ($n in $checkNames) { if ($f[$n]) { $counts[$n]++ } }
        }
    }
    $avg = ($list | Measure-Object -Property sec -Average).Average
    $row = [ordered]@{ '版本' = $v.name; '失敗題' = $failed; '則數' = $total; '平均秒' = [math]::Round($avg, 1) }
    foreach ($n in $checkNames) { $row[$n] = $counts[$n] }
    $row['判斷錯'] = $(if ($v.name -eq 'v2') { '—' } else { $modeWrong })
    $row['三則重複（題）'] = $dupCases
    $row['啦欸過多（題）'] = $particleCases
    $rows += New-Object PSObject -Property $row
}
# 直式統計表（項目一列一行，cmd 視窗窄也不會被切掉）
$metricNames = @($rows[0].PSObject.Properties | ForEach-Object { $_.Name } | Where-Object { $_ -ne '版本' })
$tRows = foreach ($mn in $metricNames) {
    $o = [ordered]@{ '項目' = $mn }
    foreach ($r in $rows) { $o[$r.'版本'] = $r.$mn }
    New-Object PSObject -Property $o
}
$tableNote = "數字＝有這個問題的回覆則數（越少越好）；「（題）」是題數。真人資料：套語幾乎 0；句號 1%；～ 1%；逗號 15%；「啦」每百句約 2 次。v3.2 起被約時允許少量道謝，道歉、道謝不必是 0。"
$tableText = ($tRows | Format-Table -AutoSize | Out-String -Width 200).TrimEnd()
Write-Host ""
Write-Host $tableNote
Write-Host $tableText
Write-Host "（「疑似編理由」「指令照抄」是用關鍵字抓的，可能誤判，請看 draft_test_result.txt 的原文判斷）"

# ───────── 詳細結果 ─────────
$out = New-Object System.Collections.Generic.List[string]
$out.Add("模型：$useModel　題目：$Cases　$(Get-Date -Format 'yyyy-MM-dd HH:mm')　版本：$(($versions | ForEach-Object { $_.name }) -join '、')")
$out.Add("")
$out.Add($tableNote)
$out.Add($tableText)
$out.Add("")
for ($i = 0; $i -lt $caseList.Count; $i++) {
    $c = $caseList[$i]
    $out.Add("■ $($c.id) $($c.name)　打的「$($c.draft)」　應判斷：$($c.type)　意思：$($c.meaning)")
    $out.Add("聊天：" + (@($c.chat) -join " ／ "))
    if ("$($c.memory)".Trim()) { $out.Add("記得：$($c.memory)") }
    foreach ($v in $versions) {
        $x = $results[$v.name][$i]
        $out.Add("  [$($v.name)] $([math]::Round($x.sec, 1)) 秒$(if ($x.mode) { "　判斷：$($x.mode)" })")
        if ($x.replies.Count -eq 0) { $out.Add("    原始回覆：$($x.raw)"); continue }
        foreach ($rp in $x.replies) {
            $f = Test-Reply "$($rp.text)" $c
            $bad = @($checkNames | Where-Object { $f[$_] })
            $out.Add("    $($rp.style)：$($rp.text)$(if ($bad.Count) { '　⚠ ' + ($bad -join '、') })")
        }
    }
    $out.Add("")
}
$resultPath = Join-Path $PSScriptRoot "draft_test_result.txt"
[IO.File]::WriteAllLines($resultPath, $out, $utf8Bom)
Write-Host "詳細結果：$resultPath"

# ───────── 盲測表（-Compare） ─────────
if ($Compare) {
    $blind = New-Object System.Collections.Generic.List[string]
    $key = New-Object System.Collections.Generic.List[string]
    $blind.Add("推薦列盲測表　$(Get-Date -Format 'yyyy-MM-dd HH:mm')")
    $blind.Add("每題有甲、乙兩組，各是一個版本的三則建議（不標版本、組內順序打亂）。")
    $blind.Add("請只想一件事：「哪一組比較像真人朋友會傳的？」在每題最後寫 甲／乙／差不多。")
    $blind.Add("全部填完再打開 draft_blind_key.txt 對答案。")
    if ($PlainBlind) { $blind.Add("（這份拿掉了標點符號，只比內容和用字。）") }
    $blind.Add("")
    $key.Add("盲測答案（$(Get-Date -Format 'yyyy-MM-dd HH:mm')）")
    for ($i = 0; $i -lt $caseList.Count; $i++) {
        $c = $caseList[$i]
        $flip = ((Get-Random -Maximum 2) -eq 1)
        $first = if ($flip) { 'v2' } else { 'v3' }
        $second = if ($flip) { 'v3' } else { 'v2' }
        $blind.Add("第 $($c.id) 題")
        $blind.Add("聊天：" + (@($c.chat) -join " ／ "))
        $blind.Add("他打的：$($c.draft)")
        foreach ($pair in @(@('甲', $first), @('乙', $second))) {
            $blind.Add("【$($pair[0])】")
            $texts = @($results[$pair[1]][$i].replies | ForEach-Object { "$($_.text)" })
            if ($texts.Count -eq 0) { $blind.Add("  （這組失敗，沒有回覆）") }
            $n = 1
            foreach ($t in ($texts | Sort-Object { Get-Random })) {
                if ($PlainBlind) { $t = (($t -replace '[，,。．！!？?～~、；;：:…]', ' ') -replace '\s+', ' ').Trim() }
                $blind.Add("  $n. $t"); $n++
            }
        }
        $blind.Add("哪一組比較像真人？＿＿＿＿")
        $blind.Add("")
        $key.Add("第 $($c.id) 題（$($c.name)）：甲＝$first　乙＝$second")
    }
    $blindPath = Join-Path $PSScriptRoot "draft_blind.txt"
    $keyPath = Join-Path $PSScriptRoot "draft_blind_key.txt"
    [IO.File]::WriteAllLines($blindPath, $blind, $utf8Bom)
    [IO.File]::WriteAllLines($keyPath, $key, $utf8Bom)
    Write-Host "盲測表：$blindPath"
    Write-Host "盲測答案：$keyPath（填完再看）"
}
