# tools/draft_test.ps1 — 在電腦上測「推薦列」的提示詞（2026-12-10）
#
# 直接讀 App 裡 DraftExpander.kt 的 SYSTEM_PROMPT，用跟 App 一樣的方式組訊息、呼叫 iAI Hub，
# 跑幾個「只打幾個字」的情境，檢查：JSON 對不對、是不是三則、字數、簡體字、草稿裡的數字有沒有保留、
# 有沒有偷編理由（出現「因為」「有事」「要忙」等字眼）。
#
# 用法（在專案根目錄 ChatReader 開 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File tools\draft_test.ps1
# 選填：-Model gpt-5.4-mini（預設用 local.properties 的 IAI_MODEL）
#
# 金鑰從 local.properties 讀，不會印出來。詳細結果存到 tools\draft_test_result.txt。
param([string]$Model = "")
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$root = Split-Path -Parent $PSScriptRoot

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

# ───────── 從 DraftExpander.kt 取出提示詞 ─────────
$kt = [IO.File]::ReadAllText((Join-Path $root "app\src\friend\java\com\example\chatreader\DraftExpander.kt"), [Text.Encoding]::UTF8)
$m = [regex]::Match($kt, '(?s)SYSTEM_PROMPT = """\r?\n(.*?)\r?\n\s*"""\.trimIndent\(\)')
if (-not $m.Success) { Write-Host "在 DraftExpander.kt 找不到 SYSTEM_PROMPT"; exit 1 }
$system = (($m.Groups[1].Value -split "\r?\n") | ForEach-Object { $_ -replace '^ {8}', '' }) -join "`n"
Write-Host "iAI Hub：$apiBase　模型：$useModel　提示詞 $($system.Length) 字"

# 跟 DraftExpander.buildUser 一樣的組法
function Build-User([string[]]$chat, [string]$draft) {
    $lines = @($chat | Where-Object { $_.Trim() } | Select-Object -Last 12)
    $sb = ($lines -join "`n")
    $lastThem = -1
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i].StartsWith("對方：")) { $lastThem = $i } }
    if ($lastThem -ge 0) {
        $first = $lastThem
        while ($first -gt 0 -and $lines[$first - 1].StartsWith("對方：")) { $first-- }
        $sb += "`n`n【現在要回的訊息】`n" + ($lines[$first..$lastThem] -join "`n")
    }
    return $sb + "`n`n【我打的草稿】`n" + $draft.Trim()
}

function Invoke-Chat($user, [bool]$noThink) {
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
function Invoke-LikeApp($user) {
    $r = Invoke-Chat $user (-not $script:skipKwargs)
    if (-not $script:skipKwargs -and ($r.code -eq 400 -or ($r.code -eq 500 -and $r.text -match 'chat_template_kwargs'))) {
        $script:skipKwargs = $true
        $r = Invoke-Chat $user $false
    }
    return $r
}

$simplified = '这们说时为会过还没对开关紧张试备习吗让给个讯发东车问门见现'
$madeUpReason = '因為|有事|要忙|在忙|行程|身體不舒服|太累|加班|要上課|下次再約|改天'

# ───────── 情境：聊天紀錄＋使用者只打的幾個字 ─────────
$cases = @(
    @{ name = "拒絕邀約";   draft = "不要";          chat = @("對方：我週末想去旗津騎腳踏車，要一起嗎？") },
    @{ name = "答應＋時間"; draft = "好啊 7點";      chat = @("對方：晚上要不要一起吃拉麵？") },
    @{ name = "還沒準備";   draft = "還沒";          chat = @("我：你明天考試嗎", "對方：對啊明天早八微積分小考", "對方：你準備好了嗎") },
    @{ name = "安慰";       draft = "抱抱";          chat = @("對方：今天報告被老師電爆", "對方：覺得自己好廢") },
    @{ name = "答應借東西"; draft = "可以 明天給你"; chat = @("對方：欸你微積分筆記可以借我嗎") },
    @{ name = "否認";       draft = "沒有啦";        chat = @("我：好", "對方：你是不是在生我的氣") },
    @{ name = "反問";       draft = "去哪";          chat = @("對方：這週六要不要出去走走") },
    @{ name = "婉拒幫忙";   draft = "不太方便";      chat = @("對方：你這週可以幫我代班嗎", "對方：週五晚上") }
)

$out = New-Object Collections.Generic.List[string]
$rows = @()
foreach ($c in $cases) {
    $user = Build-User $c.chat $c.draft
    Write-Host ("▶ {0}「{1}」…" -f $c.name, $c.draft) -NoNewline
    $r = Invoke-LikeApp $user
    $replies = @()
    $a = $r.text.IndexOf('{'); $b = $r.text.LastIndexOf('}')
    if ($r.code -eq 200 -and $a -ge 0 -and $b -gt $a) {
        try { $replies = @(($r.text.Substring($a, $b - $a + 1) | ConvertFrom-Json).replies) } catch { $replies = @() }
    }
    $texts = @($replies | ForEach-Object { "$($_.text)" })
    $tooLong = @($texts | Where-Object { $_.Length -gt 35 }).Count
    $simp = @($texts | Where-Object { $t = $_; ($simplified.ToCharArray() | Where-Object { $t.Contains([string]$_) }).Count -gt 0 }).Count
    $nums = @([regex]::Matches($c.draft, '\d+') | ForEach-Object { $_.Value })
    $numLost = @($texts | Where-Object { $t = $_; @($nums | Where-Object { -not $t.Contains($_) }).Count -gt 0 }).Count
    $reason = @($texts | Where-Object { $_ -match $madeUpReason }).Count
    Write-Host (" HTTP {0} {1} 秒，{2} 則" -f $r.code, [math]::Round($r.sec, 1), $texts.Count)
    $rows += [pscustomobject]@{
        情境 = $c.name; 草稿 = $c.draft; 秒 = [math]::Round($r.sec, 1); 則數 = $texts.Count
        超過35字 = $tooLong; 簡體 = $simp; 數字不見 = $numLost; 疑似編理由 = $reason
    }
    $out.Add("■ $($c.name)　草稿「$($c.draft)」　$([math]::Round($r.sec,1)) 秒")
    $out.Add("聊天：" + ($c.chat -join " ／ "))
    if ($texts.Count -gt 0) { foreach ($x in $replies) { $out.Add("  $($x.style)：$($x.text)") } } else { $out.Add("  原始回覆：$($r.text)") }
    $out.Add("")
}

Write-Host ""
$rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
Write-Host "（「疑似編理由」是用關鍵字抓的，可能誤判，請看下面的原文判斷）"
Write-Host ""
$out | ForEach-Object { Write-Host $_ }
$resultPath = Join-Path $PSScriptRoot "draft_test_result.txt"
[IO.File]::WriteAllLines($resultPath, @("模型：$useModel　$(Get-Date -Format 'yyyy-MM-dd HH:mm')", "") + $out, (New-Object Text.UTF8Encoding $true))
Write-Host "詳細結果：$resultPath"
