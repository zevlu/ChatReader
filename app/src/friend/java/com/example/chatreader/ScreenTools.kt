package com.example.chatreader

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 第二期：讀「任何 App」目前畫面的工具（Facebook、之後的 Instagram）
 *
 * Facebook 的節點結構還沒實測，所以先用通用做法：
 * 把畫面上看得到的文字全部收集起來 ＋ 截一張圖，一起交給 AI 判斷。
 *
 * 除錯檔（都在 /sdcard/Android/data/<套件>/files/）：
 * - fb_tree.txt、fb_text.txt：最近一次（每次會被蓋掉，跟以前一樣）
 * - fb_dumps/<時間>_tree.txt、_text.txt、_shot.jpg：每次都另存一份，不會被蓋掉（2026-12-02 里程碑 1）
 *   三個檔案的時間相同 = 同一次讀取；截圖是原解析度，可以拿來對照節點的 bounds。
 *   最多留 MAX_DUMPS 次，舊的自動刪掉。
 */
object ScreenTools {
    private const val TAG = "ScreenTools"
    private const val MAX_CHARS = 3000
    private const val DUMP_DIR = "fb_dumps"
    private const val MAX_DUMPS = 40

    /** 收集畫面上「使用者看得到」的文字（text 和 contentDescription），去重複，最多 3000 字 */
    fun visibleText(root: AccessibilityNodeInfo): String {
        val seen = LinkedHashSet<String>()
        var total = 0
        fun visit(n: AccessibilityNodeInfo?) {
            if (n == null || total > MAX_CHARS) return
            if (n.isVisibleToUser) {
                listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).forEach { raw ->
                    val t = raw.trim()
                    if (t.length >= 2 && seen.add(t)) total += t.length + 1
                }
            }
            for (i in 0 until n.childCount) visit(n.getChild(i))
        }
        visit(root)
        return seen.joinToString("\n").take(MAX_CHARS)
    }

    /**
     * 存下節點樹和文字（除錯用）。
     * 回傳這次的時間戳記（例如 20261202_172530），之後 saveShot 用同一個戳記存截圖；失敗回傳 null。
     */
    /**
     * 把節點樹寫成文字（一行一個節點：類別、id、text、desc、bounds、看不到、可點）。
     * 第一行是 `# <stamp> package=… screen=…`。dumpForDebug 和 SessionRecorder（錄一段）共用。
     */
    fun treeText(root: AccessibilityNodeInfo, stamp: String): String {
        val screen = Rect().also { root.getBoundsInScreen(it) }
        val sb = StringBuilder()
        sb.append("# ").append(stamp)
            .append(" package=").append(root.packageName ?: "?")
            .append(" screen=").append(screen.toShortString())
            .append('\n')
        fun visit(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            sb.append("  ".repeat(depth))
                .append(n.className?.toString()?.substringAfterLast('.') ?: "?")
                .append(" id=").append(n.viewIdResourceName ?: "-")
                .append(" text=").append(n.text?.toString()?.replace("\n", "⏎") ?: "-")
                .append(" desc=").append(n.contentDescription?.toString()?.replace("\n", "⏎") ?: "-")
                .append(" bounds=").append(r.toShortString())
                .append(if (n.isVisibleToUser) "" else " [看不到]")
                .append(if (n.isClickable) " [可點]" else "")
                .append('\n')
            for (i in 0 until n.childCount) visit(n.getChild(i), depth + 1)
        }
        visit(root, 0)
        return sb.toString()
    }

    fun dumpForDebug(service: AccessibilityService, root: AccessibilityNodeInfo, text: String): String? {
        return runCatching {
            val dir = service.getExternalFilesDir(null) ?: return null
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val tree = treeText(root, stamp)

            // 最近一次（舊的位置，維持相容）
            File(dir, "fb_tree.txt").writeText(tree)
            File(dir, "fb_text.txt").writeText(text)

            // 每次另存一份
            val dumps = File(dir, DUMP_DIR).apply { mkdirs() }
            File(dumps, "${stamp}_tree.txt").writeText(tree)
            File(dumps, "${stamp}_text.txt").writeText(text)
            prune(dumps)
            Log.i(TAG, "已存 $DUMP_DIR/${stamp}_tree.txt（${tree.lines().size} 個節點）")
            stamp
        }.onFailure { Log.w(TAG, "存除錯檔失敗", it) }.getOrNull()
    }

    /** 把這次的截圖存成 fb_dumps/<stamp>_shot.jpg（原解析度，和節點 bounds 對得上） */
    fun saveShot(service: AccessibilityService, stamp: String, bmp: Bitmap) {
        runCatching {
            val dir = service.getExternalFilesDir(null) ?: return
            val dumps = File(dir, DUMP_DIR).apply { mkdirs() }
            val f = File(dumps, "${stamp}_shot.jpg")
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            Log.i(TAG, "已存 $DUMP_DIR/${f.name}（${bmp.width}x${bmp.height}，${f.length() / 1024} KB）")
        }.onFailure { Log.w(TAG, "存截圖失敗", it) }
    }

    /** 只留最近 MAX_DUMPS 次（同一個時間戳記的 tree、text、shot 算一次） */
    private fun prune(dumps: File) {
        // 檔名開頭固定是 15 個字的時間戳記（yyyyMMdd_HHmmss）
        val stamps = dumps.listFiles().orEmpty().map { it.name.take(15) }.distinct().sorted()
        if (stamps.size <= MAX_DUMPS) return
        val old = stamps.take(stamps.size - MAX_DUMPS).toSet()
        dumps.listFiles().orEmpty().filter { it.name.take(15) in old }.forEach { it.delete() }
    }

    /**
     * 截整個螢幕（Android 11 以上），最多等 3 秒；失敗回傳 null。
     * ⚠️ 一定要在背景執行緒呼叫（結果會送到主執行緒，在主執行緒等會卡死）。
     */
    fun screenshotSync(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            service.mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                    result = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    shot.hardwareBuffer.close()
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    // 3 = 呼叫太頻繁
                    Log.w(TAG, "截圖失敗 errorCode=$errorCode")
                    latch.countDown()
                }
            },
        )
        latch.await(3, TimeUnit.SECONDS)
        return result
    }
}
