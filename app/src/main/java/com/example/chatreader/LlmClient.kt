package com.example.chatreader

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * 共用核心：呼叫學校 iAI Hub（OpenAI 相容 API）
 *
 * 設定放在專案根目錄的 local.properties（不會上傳 GitHub）：
 *   IAI_BASE=https://xxx/v1
 *   IAI_KEY=你的金鑰
 *
 * 一定要在背景執行緒呼叫（會連網路）。
 *
 * M4（2026-10-22）：加上 chatWithImages()，可以連同圖片一起送（OpenAI 相容的 image_url 格式，
 * 圖片用 data:image/jpeg;base64,… 內嵌）。
 */

/** 一則推薦回覆 */
data class ReplyOption(val style: String, val text: String, val why: String)

/** AI 的判斷結果 */
data class Suggestion(
    val emotion: String,
    val intensity: Int,
    val need: String,
    val reason: String,
    val replies: List<ReplyOption>,
)

/** 由各個 App（flavor）自己實作：給聊天紀錄，回傳建議。交友大師的實作是 FriendAdvisor。 */
interface ReplyAdvisor {
    fun suggest(chatText: String): Suggestion

    /**
     * M4：連同聊天裡的圖片一起判斷。images = JPEG 的 base64 字串，順序和聊天紀錄裡的「[圖片]」一致。
     * 沒有實作看圖的 advisor 會直接忽略圖片。
     */
    fun suggestWithImages(chatText: String, images: List<String>): Suggestion = suggest(chatText)
}

class LlmException(msg: String) : Exception(msg)

object LlmClient {
    private const val TAG = "LlmClient"
    private const val MODEL = "qwen3.8-flash-next"

    /** 連線設定（2026-11-17）：drive 版用 AiSource 切換 iAI Hub ↔ DGX */
    data class Endpoint(val base: String, val key: String, val model: String)

    /** null = 用 local.properties 的 iAI Hub（friend 版一直是 null，行為不變） */
    @Volatile var endpointOverride: Endpoint? = null

    private fun base() = endpointOverride?.base ?: BuildConfig.IAI_BASE
    private fun key() = endpointOverride?.key ?: BuildConfig.IAI_KEY
    /** 2026-12-02：local.properties 可以設 IAI_MODEL 換模型（例如 qwen3.8 掛掉時）；沒設就用 MODEL */
    private fun model() = endpointOverride?.model?.ifBlank { null } ?: BuildConfig.IAI_MODEL.ifBlank { MODEL }

    fun isConfigured() = base().isNotBlank() && key().isNotBlank()

    /**
     * 2026-12-06：有些模型（eric51 的 gpt 系列、eric49 的 inkling）不接受 chat_template_kwargs，
     * 會回 400／500。遇到一次就記住，之後這個 App 執行期間都不送（換模型重開 App 就會重新判斷）。
     */
    @Volatile private var skipTemplateKwargs = false

    /**
     * 送出一次對話，回傳 AI 的回答（已去掉頭尾空白）。
     * thinking = false 會關閉「先思考再回答」，實測約 2 秒（開啟約 5～12 秒）。
     */
    fun chat(system: String, user: String, temperature: Double = 0.7, thinking: Boolean = false): String =
        post(system, user, temperature, thinking, readTimeoutMs = 30_000)

    /**
     * M4：文字＋圖片一起送。images = JPEG 的 base64 字串（不含 data: 開頭），可以是空的。
     * 圖片比較大，等待時間放寬到 60 秒。
     */
    fun chatWithImages(
        system: String,
        user: String,
        images: List<String>,
        temperature: Double = 0.7,
        thinking: Boolean = false,
    ): String {
        if (images.isEmpty()) return chat(system, user, temperature, thinking)
        val content = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", user))
            images.forEach { b64 ->
                put(JSONObject().put("type", "image_url").put(
                    "image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")
                ))
            }
        }
        Log.i(TAG, "連同 ${images.size} 張圖片送出（共約 ${images.sumOf { it.length } / 1024} KB）")
        // 2026-12-06：正常幾秒就回來，偶爾伺服器卡住才會很久 → 等 30 秒，逾時自動重試一次（最多約 60 秒）
        return post(system, content, temperature, thinking, readTimeoutMs = 30_000)
    }

    /** 把圖片縮到最長邊 maxSide 以內，存成 JPEG，回傳 base64（不含 data: 開頭） */
    fun encodeJpeg(bmp: Bitmap, maxSide: Int = 768, quality: Int = 80): String {
        val longest = maxOf(bmp.width, bmp.height)
        val scaled = if (longest > maxSide) {
            val k = maxSide.toFloat() / longest
            Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true)
        } else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** userContent 可以是字串（只有文字）或 JSONArray（文字＋圖片） */
    private fun post(system: String, userContent: Any, temperature: Double, thinking: Boolean, readTimeoutMs: Int, attempt: Int = 0): String {
        if (!isConfigured()) {
            throw LlmException("沒有設定 IAI_BASE／IAI_KEY：請在 local.properties 加上後按 Sync，再重新安裝")
        }
        val body = JSONObject().apply {
            put("model", model())
            put("temperature", temperature)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", system))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
            if (!thinking && !skipTemplateKwargs) put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        }

        val url = URL(base().trimEnd('/') + "/chat/completions")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer ${key()}")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && !thinking && !skipTemplateKwargs &&
                (code == 400 || code == 500) && text.contains("chat_template_kwargs")
            ) {
                Log.i(TAG, "模型 ${model()} 不接受 chat_template_kwargs，之後都不送，重試一次")
                skipTemplateKwargs = true
                conn.disconnect()
                return post(system, userContent, temperature, thinking, readTimeoutMs, attempt)
            }
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code：$text")
                throw LlmException("伺服器回應 HTTP $code：${text.take(300)}")
            }

            val content = JSONObject(text)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "")
                .trim()
            Log.i(TAG, "AI 回答：$content")
            return content
        } catch (e: UnknownHostException) {
            throw LlmException("連不到伺服器 ${url.host}，請檢查網路")
        } catch (e: java.net.ConnectException) {
            throw LlmException("連不到 AI 伺服器 ${url.host}:${url.port}（用 DGX 時要先接 USB 並執行 adb reverse）")
        } catch (e: SocketTimeoutException) {
            if (attempt == 0) {
                Log.w(TAG, "等了 ${readTimeoutMs / 1000} 秒沒有回應，自動重試一次")
                conn.disconnect()
                return post(system, userContent, temperature, thinking, readTimeoutMs, attempt = 1)
            }
            throw LlmException("連線逾時（試了兩次，每次 ${readTimeoutMs / 1000} 秒）")
        } finally {
            conn.disconnect()
        }
    }

    /** 從 AI 的回答中取出 JSON 物件：容忍前後多餘文字或被 ``` 包住 */
    fun extractJson(content: String): JSONObject {
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) throw LlmException("AI 回覆不是 JSON：${content.take(100)}")
        return try {
            JSONObject(content.substring(start, end + 1))
        } catch (e: Exception) {
            // 2026-12-14：有些模型（eric49 的 nemotron-3-ultra）會把同一段 JSON 連續輸出兩次，
            // 「第一個 { 到最後一個 }」就解析不了 → 改成只讀第一段完整的 JSON（JSONTokener 讀完一個值就停）
            try {
                JSONTokener(content.substring(start)).nextValue() as? JSONObject
                    ?: throw LlmException("AI 回覆格式錯誤：${e.message}")
            } catch (e2: LlmException) {
                throw e2
            } catch (e2: Exception) {
                throw LlmException("AI 回覆格式錯誤：${e.message}")
            }
        }
    }
}
