package com.example.chatreader

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 實驗 B：「錄一段」（2026-12-07）
 *
 * 使用者在 Facebook／Instagram 按泡泡選單的「⏺ 錄一段」後，正常滑 FB；
 * 每次滑動停下來（0.7 秒沒有再捲動），就存一組：節點樹、畫面文字、原解析度截圖。
 * **全程不呼叫 AI**，只存檔；之後在電腦上重播，比較「每次都送整張圖」和「四層架構」差多少。
 *
 * - 再點一下泡泡（或長按）就停止；最多錄 90 秒，時間到自動停止。
 * - 離開 FB／IG 時不存（偵測模式的原則：只在 FB、IG 裡）。
 * - 檔案在 /sdcard/Android/data/<套件>/files/rec/<開始時間>/
 *   001_<時:分:秒毫秒>_tree.txt、_text.txt、_shot.jpg，加一份 index.csv（每張的時間、原因、中間捲動了幾次）。
 *   拉回電腦：adb pull /sdcard/Android/data/com.example.chatreader.friend/files/rec .
 * - 只留最近 5 段，舊的自動刪掉。
 * - 截圖前會把泡泡藏起來（跟「看看這個人」一樣），截完再顯示。
 * - 需要 accessibility_service_config.xml 的 typeViewScrolled（改完要把無障礙服務關掉再打開）。
 */
object SessionRecorder {
    private const val TAG = "Recorder"
    private const val SETTLE_MS = 700L        // 停止捲動多久才算「停下來」
    private const val MIN_GAP_MS = 400L       // 兩次截圖至少間隔（系統限制每秒最多 3 次截圖）
    private const val MAX_MS = 90_000L        // 最多錄 90 秒
    private const val HIDE_WAIT_MS = 250L     // 藏泡泡後等多久再截圖
    private const val KEEP_SESSIONS = 5

    @Volatile var recording = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val clock = SimpleDateFormat("HHmmssSSS", Locale.US)

    private var service: ChatReaderService? = null
    private var dir: File? = null
    private var startAt = 0L
    private var lastShotAt = 0L
    @Volatile private var count = 0
    @Volatile private var capturing = false
    private var scrollsSinceShot = 0
    private val index = StringBuilder()

    private val settle = Runnable { capture("停下來") }

    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val ms = SystemClock.elapsedRealtime() - startAt
            if (ms >= MAX_MS) { stop("時間到（${MAX_MS / 1000} 秒）"); return }
            FriendBubble.say("⏺ 錄製中 ${ms / 1000} 秒・已存 $count 張（點我停止）")
            main.postDelayed(this, 1000)
        }
    }

    /** 從主執行緒呼叫 */
    fun start(s: ChatReaderService) {
        if (recording) return
        val base = s.getExternalFilesDir(null) ?: run { FriendBubble.say("找不到存檔的位置"); return }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val d = File(base, "rec/$stamp").apply { mkdirs() }
        service = s
        dir = d
        startAt = SystemClock.elapsedRealtime()
        lastShotAt = 0L
        count = 0
        scrollsSinceShot = 0
        index.setLength(0)
        index.append("idx,ms_since_start,clock,reason,scrolls_since_last,shot_ok,text_chars,package,stable\n")
        recording = true
        ChatReaderService.eventHook = { e -> onEvent(e) }
        FriendBubble.setRecording(true)
        Log.i(TAG, "開始錄製：${d.absolutePath}")
        capture("開始")          // 先存目前的畫面
        main.post(tick)
    }

    /** 從主執行緒呼叫 */
    fun stop(reason: String) {
        if (!recording) return
        recording = false
        ChatReaderService.eventHook = null
        main.removeCallbacks(settle)
        main.removeCallbacks(tick)
        val d = dir
        val n = count
        // 等最後一張存完再寫 index
        worker.execute {
            runCatching { if (d != null) File(d, "index.csv").writeText(index.toString()) }
                .onFailure { Log.w(TAG, "寫 index.csv 失敗", it) }
            runCatching { if (d != null) prune(d.parentFile) }
            main.post {
                FriendBubble.setRecording(false)
                FriendBubble.say("⏹ $reason：存了 $n 張（rec/${d?.name}）")
            }
            Log.i(TAG, "停止錄製（$reason）：$n 張")
        }
    }

    /** ChatReaderService 收到事件時呼叫（主執行緒） */
    private fun onEvent(e: AccessibilityEvent) {
        if (!recording) return
        val pkg = e.packageName?.toString()
        if (pkg != FriendBubble.FACEBOOK && pkg != FriendBubble.INSTAGRAM) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (e.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) scrollsSinceShot++
                main.removeCallbacks(settle)
                main.postDelayed(settle, SETTLE_MS)
            }
        }
    }

    /** 存一組（主執行緒呼叫，實際工作在背景執行緒） */
    private fun capture(reason: String) {
        if (!recording) return
        val s = service ?: return
        val d = dir ?: return
        val now = SystemClock.elapsedRealtime()
        val wait = MIN_GAP_MS - (now - lastShotAt)
        if (capturing || wait > 0) {
            // 上一張還在存，或離上一張太近：晚一點再試
            main.removeCallbacks(settle)
            main.postDelayed(settle, maxOf(wait, 200L))
            return
        }
        capturing = true
        lastShotAt = now
        val scrolls = scrollsSinceShot
        scrollsSinceShot = 0
        worker.execute {
            try {
                val root = s.rootInActiveWindow
                val pkg = root?.packageName?.toString()
                if (root == null || (pkg != FriendBubble.FACEBOOK && pkg != FriendBubble.INSTAGRAM)) {
                    Log.i(TAG, "目前不在 FB／IG（$pkg），這次不存")
                    return@execute
                }
                val idx = count + 1
                val name = "%03d_%s".format(idx, clock.format(Date()))
                // 2026-12-07：先讀一次節點樹 → 截圖 → 截圖後馬上再讀一次。
                // FB 慣性滑動還沒停時，兩次會不一樣；存「截圖後」那一次（跟截圖比較接近），並在 index.csv 記下 stable=false
                val before = ScreenTools.treeText(root, name)
                main.post { FriendBubble.setVisible(false) }   // 截圖前藏泡泡
                Thread.sleep(HIDE_WAIT_MS)
                val shot: Bitmap? = try {
                    ScreenTools.screenshotSync(s) ?: run { Thread.sleep(400); ScreenTools.screenshotSync(s) }
                } finally {
                    main.post { FriendBubble.setVisible(true) }
                }
                val root2 = s.rootInActiveWindow ?: root
                val tree = ScreenTools.treeText(root2, name)
                val text = ScreenTools.visibleText(root2)
                val stable = before == tree
                File(d, "${name}_tree.txt").writeText(tree)
                File(d, "${name}_text.txt").writeText(text)
                if (shot != null) {
                    File(d, "${name}_shot.jpg").outputStream().use { shot.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                }
                count = idx
                val ms = SystemClock.elapsedRealtime() - startAt
                index.append("$idx,$ms,${name.substringAfter('_')},$reason,$scrolls,${shot != null},${text.length},$pkg,$stable\n")
                Log.i(TAG, "存第 $idx 張（$reason，中間捲動 $scrolls 次，截圖 ${if (shot != null) "成功" else "失敗"}，畫面${if (stable) "穩定" else "還在動"}）")
            } catch (t: Throwable) {
                Log.w(TAG, "存檔失敗", t)
            } finally {
                capturing = false
            }
        }
    }

    /** 只留最近 KEEP_SESSIONS 段錄製 */
    private fun prune(recRoot: File?) {
        val sessions = recRoot?.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return
        if (sessions.size <= KEEP_SESSIONS) return
        sessions.take(sessions.size - KEEP_SESSIONS).forEach { it.deleteRecursively() }
    }
}
