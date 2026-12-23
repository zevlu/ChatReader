# test_asr.ps1  (v3, 2026-12-23)
# Put this file in: ChatReader\tools\test_asr.ps1
# Run from the project folder with a WAV file:
#   powershell -ExecutionPolicy Bypass -File tools\test_asr.ps1 -Audio "C:\Users\user\Desktop\s1.wav"
#
# 1) Converts the WAV to 16 kHz mono 16-bit (speech standard, ~32 KB per second)
#    so it fits under the server's upload limit. The original file is not changed.
# 2) Tries each model in TWO ways and prints the server's raw answer:
#    A) /audio/transcriptions  (upload the file, OpenAI Whisper style)
#    B) /chat/completions with the audio inside the message (input_audio, base64)
# Uses the ACTIVE IAI_BASE / IAI_KEY in local.properties. Never prints the key.

param(
    [Parameter(Mandatory = $true)][string]$Audio,
    [string[]]$Models = @('whisper', 'qwen3-asr-1.7b', 'nemotron-omni-30b'),
    [string]$Language = 'zh'
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path $Audio)) { Write-Host "Audio file not found: $Audio"; exit 1 }
if ([IO.Path]::GetExtension($Audio).ToLower() -ne '.wav') { Write-Host "Please give a .wav file."; exit 1 }
$curl = Get-Command curl.exe -ErrorAction SilentlyContinue
if (-not $curl) { Write-Host "curl.exe not found (it comes with Windows 10/11)."; exit 1 }

# ---------- WAV -> 16 kHz mono 16-bit ----------
Add-Type -TypeDefinition @"
using System;
using System.IO;
public static class WavConv {
    public static string Info = "";
    public static byte[] To16kMono(byte[] w) {
        if (w.Length < 44 || w[0] != 'R' || w[1] != 'I' || w[2] != 'F' || w[3] != 'F')
            throw new Exception("Not a RIFF/WAV file");
        int pos = 12, fmt = 0, ch = 0, rate = 0, bits = 0, dataPos = -1, dataLen = 0;
        while (pos + 8 <= w.Length) {
            string id = System.Text.Encoding.ASCII.GetString(w, pos, 4);
            int len = BitConverter.ToInt32(w, pos + 4);
            if (id == "fmt ") {
                fmt = BitConverter.ToUInt16(w, pos + 8);
                ch = BitConverter.ToUInt16(w, pos + 10);
                rate = BitConverter.ToInt32(w, pos + 12);
                bits = BitConverter.ToUInt16(w, pos + 22);
                if (fmt == 0xFFFE && len >= 40) fmt = BitConverter.ToUInt16(w, pos + 32);
            } else if (id == "data") {
                dataPos = pos + 8;
                dataLen = Math.Min(len, w.Length - dataPos);
                break;
            }
            pos += 8 + len + (len % 2);
        }
        if (dataPos < 0 || ch == 0 || rate == 0) throw new Exception("WAV header not understood");
        Info = string.Format("source: format {0}, {1} ch, {2} Hz, {3} bit", fmt, ch, rate, bits);
        int bps = bits / 8;
        int frames = dataLen / (bps * ch);
        double[] mono = new double[frames];
        for (int i = 0; i < frames; i++) {
            double sum = 0;
            for (int c = 0; c < ch; c++) {
                int p = dataPos + (i * ch + c) * bps;
                double v;
                if (fmt == 3 && bits == 32) v = BitConverter.ToSingle(w, p);
                else if (bits == 16) v = BitConverter.ToInt16(w, p) / 32768.0;
                else if (bits == 24) v = ((w[p] | (w[p + 1] << 8) | ((sbyte)w[p + 2] << 16))) / 8388608.0;
                else if (bits == 32) v = BitConverter.ToInt32(w, p) / 2147483648.0;
                else if (bits == 8) v = (w[p] - 128) / 128.0;
                else throw new Exception("Unsupported bit depth " + bits);
                sum += v;
            }
            mono[i] = sum / ch;
        }
        int outRate = 16000;
        int outFrames = (int)((long)frames * outRate / rate);
        double step = (double)rate / outRate;
        MemoryStream ms = new MemoryStream();
        BinaryWriter bw = new BinaryWriter(ms);
        bw.Write(System.Text.Encoding.ASCII.GetBytes("RIFF")); bw.Write(36 + outFrames * 2);
        bw.Write(System.Text.Encoding.ASCII.GetBytes("WAVEfmt ")); bw.Write(16);
        bw.Write((short)1); bw.Write((short)1); bw.Write(outRate); bw.Write(outRate * 2);
        bw.Write((short)2); bw.Write((short)16);
        bw.Write(System.Text.Encoding.ASCII.GetBytes("data")); bw.Write(outFrames * 2);
        for (int i = 0; i < outFrames; i++) {
            double start = i * step, end = start + step;
            int a = (int)start, b = Math.Min(frames, Math.Max(a + 1, (int)Math.Ceiling(end)));
            double s = 0; for (int k = a; k < b; k++) s += mono[k];
            double v = s / (b - a);
            if (v > 1) v = 1; if (v < -1) v = -1;
            bw.Write((short)Math.Round(v * 32767));
        }
        bw.Flush();
        return ms.ToArray();
    }
}
"@

$srcBytes = [IO.File]::ReadAllBytes($Audio)
$bytes = [WavConv]::To16kMono($srcBytes)
$tmp = Join-Path $env:TEMP 'asr_test_16k.wav'
[IO.File]::WriteAllBytes($tmp, $bytes)
$b64 = [Convert]::ToBase64String($bytes)

# ---------- config ----------
$root  = Split-Path -Parent $PSScriptRoot
$props = Join-Path $root 'local.properties'
$cfg = @{}
foreach ($line in Get-Content $props -Encoding UTF8) {
    $t = $line.Trim()
    if ($t -match '^(IAI_BASE|IAI_KEY)\s*=\s*(.+)$') { $cfg[$Matches[1]] = $Matches[2].Trim() }
}
foreach ($n in 'IAI_BASE','IAI_KEY') {
    if (-not $cfg.ContainsKey($n)) { Write-Host "Missing active line: $n=..."; exit 1 }
}
$base = $cfg.IAI_BASE.TrimEnd('/')

Write-Host "Server: $base"
Write-Host ("Audio:  {0}  ({1:N1} KB)  {2}" -f $Audio, ($srcBytes.Length / 1KB), [WavConv]::Info)
Write-Host ("Sent:   16 kHz mono 16-bit, {0:N1} KB, {1:N1} s" -f ($bytes.Length / 1KB), (($bytes.Length - 44) / 32000.0))
Write-Host ""

function Show-Result($label, $sw, $text) {
    Write-Host ("[{0}] Time: {1:N1} s" -f $label, $sw.Elapsed.TotalSeconds)
    if ($text.Length -gt 1200) { $text = $text.Substring(0, 1200) + ' ...(cut)' }
    Write-Host $text
    Write-Host ""
}

foreach ($m in $Models) {
    Write-Host "================ $m ================"

    # A) /audio/transcriptions
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $out = & curl.exe -s -S -w "`nHTTP_STATUS:%{http_code}" -X POST "$base/audio/transcriptions" `
        -H "Authorization: Bearer $($cfg.IAI_KEY)" `
        -F "file=@$tmp;type=audio/wav" `
        --form-string "model=$m" `
        --form-string "language=$Language" `
        --form-string "response_format=json" 2>&1
    $sw.Stop()
    Show-Result 'A transcriptions' $sw (($out | Out-String).Trim())

    # B) /chat/completions with input_audio
    $payload = @{
        model    = $m
        messages = @(@{
            role    = 'user'
            content = @(
                @{ type = 'input_audio'; input_audio = @{ data = $b64; format = 'wav' } },
                @{ type = 'text'; text = 'Transcribe this audio exactly as spoken (Traditional Chinese). Output only the transcript.' }
            )
        })
    } | ConvertTo-Json -Depth 8 -Compress
    $sw = [Diagnostics.Stopwatch]::StartNew()
    try {
        $r = Invoke-WebRequest -Uri "$base/chat/completions" -Method Post `
            -Headers @{ Authorization = "Bearer $($cfg.IAI_KEY)" } `
            -ContentType 'application/json; charset=utf-8' `
            -Body ([Text.Encoding]::UTF8.GetBytes($payload)) -TimeoutSec 120 -UseBasicParsing
        $sw.Stop()
        $txt = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
        Show-Result "B chat input_audio (HTTP $($r.StatusCode))" $sw $txt
    }
    catch {
        $sw.Stop()
        $code = $null
        if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
        $detail = $_.ErrorDetails.Message
        if (-not $detail) { $detail = $_.Exception.Message }
        Show-Result "B chat input_audio (FAILED HTTP $code)" $sw $detail
    }
}
Remove-Item $tmp -ErrorAction SilentlyContinue