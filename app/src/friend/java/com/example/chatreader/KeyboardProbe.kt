package com.example.chatreader

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView

/**
 * 推薦列測試（2026-12-10，實驗用，不呼叫 AI）
 *
 * 目的：確認「鍵盤上方的 AI 推薦列」在實機上做不做得到，測三件事：
 *   1. 抓得到鍵盤的位置（無障礙服務的視窗清單裡 TYPE_INPUT_METHOD 那個視窗）
 *   2. 讀得到使用者在 Messenger 輸入框打的字（TYPE_VIEW_TEXT_CHANGED）
 *   3. 換得掉輸入框的字（ACTION_SET_TEXT；MessengerAgent 送訊息時已經用過）
 *
 * 用法：Messenger 聊天室點 🧚 →「🧪 推薦列測試」→ 點輸入框、用注音打字。
 * 輸入框正上方會出現一顆紫色測試按鈕，顯示目前輸入框的字；點它 → 輸入框換成測試句。
 * （第一版貼在鍵盤正上方，結果蓋住 Messenger 的輸入框；12/10 改成跟著輸入框、放在它上面，
 *   而且只是一顆小按鈕，不是整條，盡量少擋聊天內容。）
 * 不會自動送出。再點 🧚 →「🧪 停止推薦列測試」結束。
 *
 * 看 Log：Logcat 搜尋 tag:KbProbe
 * ⚠️ 無障礙設定（accessibility_service_config.xml）加了 typeViewTextChanged、typeWindowsChanged，
 *    裝好新版後要到手機的無障礙設定把服務「關掉再打開」才會生效。
 */
object KeyboardProbe {
    private const val TAG = "KbProbe"
    private const val POLL_MS = 400L
    private const val TEST_REPLY = "不好意思，這次先不用了，謝謝你約我～（測試）"

    private val main = Handler(Looper.getMainLooper())

    @Volatile var running = false
        private set

    private var service: ChatReaderService? = null
    private var wm: WindowManager? = null
    private var strip: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var lastKb: Rect? = null       // 上一次看到的鍵盤位置（null = 鍵盤收起）
    private var lastText: String = ""      // 上一次讀到的輸入框文字
    private var stripPx = 0

    fun toggle(s: ChatReaderService) = if (running) stop() else start(s)

    fun start(s: ChatReaderService) {
        if (running) return
        service = s
        running = true
        lastKb = null
        lastText = ""
        addStrip(s)
        ChatReaderService.keyboardHook = { e -> onEvent(e) }
        main.post(poll)
        val dm = s.resources.displayMetrics
        Log.i(TAG, "開始：螢幕 ${dm.widthPixels}x${dm.heightPixels}，density=${dm.density}")
        FriendBubble.say("推薦列測試開始：點輸入框打字看看")
    }

    fun stop() {
        if (!running) return
        running = false
        ChatReaderService.keyboardHook = null
        main.removeCallbacks(poll)
        strip?.let { v -> runCatching { wm?.removeView(v) } }
        strip = null; lp = null; wm = null; service = null
        Log.i(TAG, "停止")
        FriendBubble.say("推薦列測試已停止")
    }

    // ───────────────────────── 事件：打字、視窗變化 ─────────────────────────

    private fun onEvent(e: AccessibilityEvent) {
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onTextChanged(e)
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> checkKeyboard("視窗變化事件")
        }
    }

    private fun onTextChanged(e: AccessibilityEvent) {
        val src = e.source
        val text = src?.text?.toString() ?: e.text.joinToString("")
        Log.i(
            TAG,
            "打字 pkg=${e.packageName} class=${e.className} editable=${src?.isEditable} " +
                "新增=${e.addedCount} 刪除=${e.removedCount} 輸入框現在是「$text」"
        )
        if (e.packageName?.toString() == FriendBubble.MESSENGER) {
            lastText = text
            updateStrip()
        }
    }

    /** 每 0.4 秒看一次鍵盤（以防 typeWindowsChanged 事件被 packageNames 過濾掉，收不到） */
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            checkKeyboard("定時檢查")
            updateStrip()   // 輸入框打很多字會變高，位置要跟著調
            main.postDelayed(this, POLL_MS)
        }
    }

    private fun checkKeyboard(from: String) {
        val s = service ?: return
        val win = runCatching { s.windows }.getOrNull()
            ?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val r = win?.let { w -> Rect().also { w.getBoundsInScreen(it) } }
        if (r == lastKb) return
        lastKb = r
        if (r == null) {
            Log.i(TAG, "鍵盤收起（$from）")
        } else {
            val imePkg = runCatching { win?.root?.packageName }.getOrNull()
            val front = runCatching { s.rootInActiveWindow?.packageName }.getOrNull()
            Log.i(
                TAG,
                "鍵盤出現（$from）位置=$r 高=${r.height()} 鍵盤 App=$imePkg 前景 App=$front"
            )
        }
        updateStrip()
    }

    // ───────────────────────── 測試列：貼在鍵盤正上方 ─────────────────────────

    private fun addStrip(s: ChatReaderService) {
        val w = s.getSystemService(WindowManager::class.java)
        val dp = s.resources.displayMetrics.density
        stripPx = (40 * dp).toInt()
        val v = TextView(s).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F06A4BC4"))
                cornerRadius = 20 * dp
            }
            gravity = Gravity.CENTER_VERTICAL
            val p = (14 * dp).toInt()
            setPadding(p, 0, p, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = (s.resources.displayMetrics.widthPixels * 0.9).toInt()
            visibility = View.GONE
            setOnClickListener { replaceText() }
        }
        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,   // 小按鈕，不是整條
            stripPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or          // 不搶焦點，鍵盤才不會收起來
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or   // y 用整個螢幕的座標，跟鍵盤位置對得上
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = 0
        }
        val ok = runCatching { w.addView(v, params) }.isSuccess
        if (ok) { wm = w; strip = v; lp = params }
        Log.i(TAG, "加測試列 ${if (ok) "成功" else "失敗"}")
    }

    private fun updateStrip() {
        val v = strip ?: return
        val p = lp ?: return
        val kb = lastKb
        val front = runCatching { service?.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (kb == null || front != FriendBubble.MESSENGER) {
            v.visibility = View.GONE
            return
        }
        v.text = "🧪「$lastText」→ 點我換成測試句"
        v.visibility = View.VISIBLE
        // 放在 Messenger 輸入框的正上方（找不到輸入框才退回鍵盤正上方）
        val edit = runCatching { service?.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        val editTop = edit?.takeIf { it.isEditable }?.let { n -> Rect().also { n.getBoundsInScreen(it) }.top }
        val gap = (6 * v.resources.displayMetrics.density).toInt()
        val anchor = editTop ?: kb.top
        val y = (anchor - stripPx - gap).coerceAtLeast(0)
        if (y != p.y) {
            Log.i(TAG, "測試按鈕位置 y=$y（依據：${if (editTop != null) "輸入框上緣 $editTop" else "鍵盤上緣 ${kb.top}"}）")
            p.y = y
            runCatching { wm?.updateViewLayout(v, p) }
        }
    }

    // ───────────────────────── 點測試列：換掉輸入框的字 ─────────────────────────

    private fun replaceText() {
        val s = service ?: return
        val root = s.rootInActiveWindow
        if (root == null) {
            Log.w(TAG, "換字失敗：讀不到前景畫面")
            FriendBubble.say("讀不到畫面")
            return
        }
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val edit = focused?.takeIf { it.isEditable } ?: findEditable(root)
        if (edit == null) {
            Log.w(TAG, "換字失敗：找不到輸入框（pkg=${root.packageName}）")
            FriendBubble.say("找不到輸入框")
            return
        }
        val before = edit.text?.toString()
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, TEST_REPLY)
        }
        val ok = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        // 游標移到最後面，使用者才能接著打字
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, TEST_REPLY.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, TEST_REPLY.length)
        }
        val selOk = edit.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        Log.i(TAG, "換字 結果=$ok 游標移到最後=$selOk 找到方式=${if (focused?.isEditable == true) "焦點" else "搜尋"} 原本「$before」")
        main.postDelayed({
            val after = service?.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text
            Log.i(TAG, "換字 0.3 秒後輸入框是「$after」")
            if (after != null) { lastText = after.toString(); updateStrip() }
        }, 300)
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            findEditable(node.getChild(i))?.let { return it }
        }
        return null
    }
}
