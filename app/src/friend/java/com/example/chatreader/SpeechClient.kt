package com.example.chatreader

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * B1（2026-12-23）：語音鍵盤用的「錄音」和「語音轉文字」。
 *
 * 錄音：16 kHz、單聲道、16 bit（語音辨識的標準格式，每秒約 32 KB）。
 * 轉文字：學校 iAI Hub 的 whisper，走 OpenAI 相容的 /audio/transcriptions（上傳檔案）。
 *   12/23 用 tools/test_asr.ps1 實測：8 秒 S1 → 0.5 秒回來，內容全對（但是簡體、留著「呃」，所以後面還要 AI 整理）。
 *   伺服器前面的 nginx 上傳上限約 1 MB → 錄音最多 25 秒（約 800 KB）。
 *   qwen3-asr-1.7b、nemotron-omni-30b 12/23 測試時一個沒有這個入口、一個在冷卻中，之後再測。
 */
object SpeechClient {
    private const val TAG = "SpeechClient"
    const val ASR_MODEL = "whisper"
    private const val MAX_UPLOAD = 1_000_000

    /**
     * 12/24 實測：送 prompt（繁體提示＋英文詞清單）伺服器收了，但 whisper 會鬼打牆（GPt、GPt…、猴猴猴…），
     * 後半句消失、辨識變慢 → 不送 prompt。產品名聽錯交給 VoiceWriter 整理時修正。
     */

    /** 送出一段 WAV，回傳辨識出來的文字。一定要在背景執行緒呼叫。 */
    fun transcribe(wav: ByteArray, language: String = "zh"): String {
        val text = send(wav, language)
        val fixed = collapseRepeats(text)
        if (fixed != text) Log.w(TAG, "whisper 重複輸出，已收掉重複：$text → $fixed")
        return fixed
    }

    /** whisper 偶爾鬼打牆：同一小段（1～6 個字）連續出現 7 次以上（避免把「哈哈哈哈」這種正常的笑也收掉） → 只留一次 */
    private fun collapseRepeats(t: String): String =
        t.replace(Regex("(.{1,6}?)(?:[、,，\\s]*\\1){6,}"), "$1")

    private fun send(wav: ByteArray, language: String): String {
        val base = BuildConfig.IAI_BASE
        val key = BuildConfig.IAI_KEY
        if (base.isBlank() || key.isBlank()) {
            throw LlmException("沒有設定 IAI_BASE／IAI_KEY：請在 local.properties 加上後按 Sync，再重新安裝")
        }
        if (wav.size > MAX_UPLOAD) throw LlmException("錄音太長（${wav.size / 1024} KB），請分段說")

        val boundary = "----ChatReader${System.currentTimeMillis()}"
        val body = ByteArrayOutputStream().apply {
            fun field(name: String, value: String) {
                write("--$boundary\r\n".toByteArray())
                write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
                write(value.toByteArray(Charsets.UTF_8))
                write("\r\n".toByteArray())
            }
            field("model", ASR_MODEL)
            field("language", language)
            field("response_format", "json")
            write("--$boundary\r\n".toByteArray())
            write("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n".toByteArray())
            write("Content-Type: audio/wav\r\n\r\n".toByteArray())
            write(wav)
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()

        val url = URL(base.trimEnd('/') + "/audio/transcriptions")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code：$text")
                throw LlmException("語音辨識失敗 HTTP $code：${text.take(200)}")
            }
            val result = JSONObject(text).optString("text", "").trim()
            Log.i(TAG, "辨識結果：$result")
            return result
        } catch (e: UnknownHostException) {
            throw LlmException("連不到伺服器 ${url.host}，請檢查網路")
        } catch (e: SocketTimeoutException) {
            throw LlmException("語音辨識逾時（30 秒）")
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * 錄音器：start() 開始，stop() 停止並回傳完整的 WAV（含檔頭）。
 * 呼叫前要先確認已經有 RECORD_AUDIO 權限。
 */
class WavRecorder {
    companion object {
        private const val TAG = "WavRecorder"
        const val RATE = 16_000
    }

    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private val pcm = ByteArrayOutputStream()

    /** 錄到的最大音量（0～32767）。stop 後如果還是 0，代表麥克風被擋（錄到的是靜音）。 */
    @Volatile var peak = 0
        private set

    /** 12/24：最近 0.1 秒的音量（0～32767），給鍵盤的透鏡跟著音量動。 */
    @Volatile var level = 0
        private set

    @SuppressLint("MissingPermission")
    fun start() {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, RATE * 2),
        )
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            throw IllegalStateException("麥克風開不起來（可能被別的 App 占用）")
        }
        rec = r
        running = true
        r.startRecording()
        thread = Thread {
            val buf = ByteArray(3200) // 0.1 秒
            while (running) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) {
                    synchronized(pcm) { pcm.write(buf, 0, n) }
                    var i = 0
                    var chunk = 0
                    while (i + 1 < n) {
                        val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
                        val v = Math.abs(s.toShort().toInt())
                        if (v > peak) peak = v
                        if (v > chunk) chunk = v
                        i += 2
                    }
                    level = chunk
                }
            }
        }.also { it.start() }
        Log.i(TAG, "開始錄音")
    }

    /** 停止錄音，回傳 WAV。 */
    fun stop(): ByteArray {
        running = false
        thread?.join(500)
        try { rec?.stop() } catch (_: Exception) {}
        rec?.release()
        rec = null
        val data = synchronized(pcm) { pcm.toByteArray() }
        Log.i(TAG, "停止錄音：${data.size / 2 / RATE.toDouble()} 秒，最大音量 $peak")
        return wav(data)
    }

    /** 秒數（目前錄到多少） */
    fun seconds(): Double = synchronized(pcm) { pcm.size() } / 2.0 / RATE

    private fun wav(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(44 + data.size)
        fun int(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun short(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        out.write("RIFF".toByteArray()); int(36 + data.size)
        out.write("WAVEfmt ".toByteArray()); int(16)
        short(1); short(1); int(RATE); int(RATE * 2); short(2); short(16)
        out.write("data".toByteArray()); int(data.size)
        out.write(data)
        return out.toByteArray()
    }
}
