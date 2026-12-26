package com.example.chatreader

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.InputType
import android.util.Log
import android.view.inputmethod.EditorInfo

/**
 * B5（2026-12-24）：在 Android 上模擬 iOS 鍵盤的限制（老師：「先在安卓上做看看 iOS 限制的樣子」）。
 * 鍵盤上方切成「iOS 模擬」時，VoiceIme 只用 iOS 鍵盤也做得到的事。依據見專案文件 30 第 11b、11c 節：
 *
 * 1. 不能用無障礙、讀不到別的 App 的畫面：iOS 鍵盤擴充讀不到別的 App（Apple 論壇 thread 857176），
 *    iOS 26.4 起也拿不到目前是哪個 App（thread 826851）→ 不呼叫 readChat()，不看 packageName。
 * 2. 讀聊天只能靠「使用者自己截圖 → 鍵盤按『讀截圖』讀相簿最新一張」（老師選的方法 2；
 *    Typeback、rizz 等 iOS 鍵盤這樣做；要「完整取用」＋相片權限）。鍵盤不能自己截圖。
 * 3. 鍵盤記憶體很緊（約 30～48 MB，論壇回報）→ 截圖先縮小再送（最長邊 1280）。
 * 4. 收音：照 iOS 的「藏網頁只收音」，聲音還是送我們的 whisper（跟 Wispr Flow 一樣網頁只收音）→ 錄音流程不變。
 * 5. 密碼欄：iOS 會自動換回系統鍵盤 → 這裡直接不給用。
 * 6. 讀游標前的字最多約 200 字（documentContextBeforeInput）→ 目前的流程沒用到，留常數備用。
 * 模擬不了的：App 整個擋第三方鍵盤、Apple 實際的記憶體上限、藏網頁會不會被 Apple 擋、鎖定模式。
 */
object IosSim {
    private const val TAG = "IosSim"
    private const val PREFS = "voice_ime"
    const val BEFORE_CURSOR_MAX = 200
    /** 12/25：只讀 2 分鐘內的截圖（原本 10 分鐘，換聊天室後會讀到上一個聊天室的截圖） */
    const val SHOT_MAX_AGE_SEC = 120
    const val SHOT_VALID_MIN = 10

    data class Shot(val uri: Uri, val id: Long, val ageSec: Long)

    fun isIos(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("ios", false)
    fun setIos(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("ios", on).apply()

    /** 「原文先出」：辨識完先把 whisper 原文放出來，整理好再換掉（ASR、LM 兩段分開看哪種體驗好） */
    fun rawFirst(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("rawFirst", false)
    fun setRawFirst(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("rawFirst", on).apply()

    /** iOS 在密碼欄會換回系統鍵盤 */
    fun isPasswordField(info: EditorInfo?): Boolean {
        val t = info?.inputType ?: return false
        val cls = t and InputType.TYPE_MASK_CLASS
        val v = t and InputType.TYPE_MASK_VARIATION
        return (cls == InputType.TYPE_CLASS_TEXT && (v == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (cls == InputType.TYPE_CLASS_NUMBER && v == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    /** 讀相片要的權限（Android 13 起分開） */
    fun photoPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun hasPhotoPermission(ctx: Context) =
        ctx.checkSelfPermission(photoPermission()) == PackageManager.PERMISSION_GRANTED

    /** 找相簿裡最新一張截圖（Screenshots 資料夾），太舊（超過 SHOT_MAX_AGE_SEC 秒）就當作沒有 */
    fun latestScreenshot(ctx: Context): Shot? {
        val coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val (sel, args) = if (Build.VERSION.SDK_INT >= 29) {
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?" to arrayOf("%Screenshots%")
        } else {
            "${MediaStore.Images.Media.DATA} LIKE ?" to arrayOf("%Screenshots%") // 舊版 Android 用路徑找（DATA 已棄用，只有警告）
        }
        val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED)
        ctx.contentResolver.query(coll, proj, sel, args, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
            if (!c.moveToFirst()) return null
            val id = c.getLong(0)
            val added = c.getLong(1) // 秒
            val ageSec = System.currentTimeMillis() / 1000 - added
            Log.i(TAG, "最新截圖 id=$id，$ageSec 秒前")
            if (ageSec > SHOT_MAX_AGE_SEC) return null
            return Shot(ContentUris.withAppendedId(coll, id), id, ageSec.coerceAtLeast(0))
        }
        return null
    }

    private const val SHOT_SYSTEM = """你會看到一張手機聊天 App 的截圖。把畫面上的聊天訊息照由上到下的順序列出，每則一行：
- 對方傳的（泡泡靠左）寫成「對方：內容」
- 我傳的（泡泡靠右）寫成「我：內容」
規則：
1. 只列訊息本身；不要列時間、日期、名字、已讀、按鈕、輸入框裡正在打的字。
2. 字照畫面抄，用繁體中文；看不清楚的字照看到的寫，不要猜、不要補。
3. 圖片、貼圖、按讚寫成「（圖片）」「（貼圖）」「（讚）」。
4. 畫面上沒有聊天就只回「（沒有聊天）」。
5. 不要加任何說明或標題。"""

    /**
     * 讀截圖：縮小（模擬 iOS 鍵盤記憶體限制）→ 交給看圖模型（IAI_MODEL，inkling 可看圖）→ 回傳「對方：…」「我：…」一行一則。
     * 在背景執行緒呼叫。
     */
    fun readChatFromShot(ctx: Context, uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= 1280) sample *= 2
        val bmp = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("截圖打不開")
        val b64 = LlmClient.encodeJpeg(bmp, maxSide = 1280, quality = 80)
        bmp.recycle()
        val out = LlmClient.chatWithImages(SHOT_SYSTEM, "列出這張截圖裡的聊天訊息。", listOf(b64), temperature = 0.1)
        val lines = out.lines().map { it.trim() }
            .filter { it.startsWith("對方：") || it.startsWith("我：") }
            .takeLast(12)
        Log.i(TAG, "截圖讀到 ${lines.size} 則：\n${lines.joinToString("\n")}\n（模型原文 ${out.take(300)}）")
        return lines.joinToString("\n")
    }
}
