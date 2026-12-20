package com.example.chatreader

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 鍵盤上方的 AI 推薦列（2026-12-10 v1）
 *
 * 使用者用自己的注音鍵盤在 Messenger 打幾個字（例如「不要」），停 1 秒 →
 * 讀聊天前後文 → DraftExpander 補成三種語氣 → 在輸入框正上方疊三顆建議按鈕。
 * 點一顆 → 換掉輸入框的字（不會自動送出，送出鍵還是使用者自己按）；想換另一個就點另一顆。
 * 繼續打字、清空輸入框、收起鍵盤 → 建議消失。
 *
 * 開關：Messenger 聊天室點 🧚 →「✨ 開啟推薦列」／「✨ 關閉推薦列」。
 * 可行性已在 12/10 用 KeyboardProbe 驗證（鍵盤位置、讀輸入框、換字都可以）。
 * 看 Log：Logcat 搜尋 tag:SuggestStrip（含每次 AI 花幾毫秒）。
 */
object SuggestStrip {
    private const val TAG = "SuggestStrip"
    private const val IDLE_MS = 1000L      // 停多久才問 AI
    private const val POLL_MS = 400L       // 多久檢查一次鍵盤、輸入框位置
    private const val MAX_DRAFT = 30       // 草稿超過這個長度就不推薦（已經是完整句子了）

    private val main = Handler(Looper.getMainLooper())

    @Volatile var running = false
        private set

    private var service: ChatReaderService? = null
    private var wm: WindowManager? = null
    private var box: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private var dp = 1f

    private var kbTop: Int? = null          // 鍵盤上緣（null = 鍵盤收起）
    private var draft = ""                   // 輸入框目前的字
    private var shownFor: String? = null     // 目前畫面上的建議是針對哪個草稿
    private var applied: String? = null      // 剛剛替使用者填進去的字（收到它的打字事件不要重新觸發）
    private var seq = 0                      // 每次問 AI 加 1；回來時對不上就丟掉（使用者已經改字了）

    fun toggle(s: ChatReaderService) = if (running) stop() else start(s)

    fun start(s: ChatReaderService) {
        if (running) return
        KeyboardProbe.stop()   // 兩個都用 keyboardHook，不能同時開
        service = s
        running = true
        dp = s.resources.displayMetrics.density
        kbTop = null; draft = ""; shownFor = null; applied = null
        addBox(s)
        ChatReaderService.keyboardHook = { e -> onEvent(e) }
        main.post(poll)
        Log.i(TAG, "開啟")
        FriendBubble.say("推薦列已開啟：打幾個字、停一下，輸入框上面會出現建議")
    }

    fun stop() {
        if (!running) return
        running = false
        seq++
        ChatReaderService.keyboardHook = null
        main.removeCallbacks(poll)
        main.removeCallbacks(trigger)
        box?.let { v -> runCatching { wm?.removeView(v) } }
        box = null; lp = null; wm = null; service = null
        Log.i(TAG, "關閉")
        FriendBubble.say("推薦列已關閉")
    }

    // ───────────────────────── 打字 → 停 1 秒 → 問 AI ─────────────────────────

    private fun onEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
        if (e.packageName?.toString() != FriendBubble.MESSENGER) return
        val src = e.source
        if (src != null && !src.isEditable) return
        // 輸入框空的時候，有些 App 會把提示字（例如「Aa」）當成 text 回報
        val text = if (src?.isShowingHintText == true) "" else (src?.text?.toString() ?: e.text.joinToString(""))
        onDraft(text)
    }

    private fun onDraft(text: String) {
        if (applied != null && text.trim() == applied!!.trim()) { draft = text; return }   // 是我們自己填的字
        draft = text
        applied = null
        main.removeCallbacks(trigger)
        if (shownFor != null && text != shownFor) hideChips()
        if (text.isBlank() || text.length > MAX_DRAFT) return
        main.postDelayed(trigger, IDLE_MS)
    }

    private val trigger = Runnable { request(draft) }

    private fun request(d: String) {
        val s = service ?: return
        if (kbTop == null || d.isBlank()) return
        val root = s.rootInActiveWindow ?: return
        if (root.packageName?.toString() != FriendBubble.MESSENGER) return
        val width = Rect().also { root.getBoundsInScreen(it) }.width()
        val snap = MessengerParser.parse(root, width)
        val chatText = snap.messages.joinToString("\n") { "${it.speaker}：${it.text}" }
        val my = ++seq
        showLoading(d)
        Log.i(TAG, "問 AI：草稿「$d」，聊天 ${snap.messages.size} 則，對象=${snap.partnerName}")
        Thread {
            val t0 = SystemClock.elapsedRealtime()
            val result = runCatching { DraftExpander.expand(chatText, d) }
            val ms = SystemClock.elapsedRealtime() - t0
            main.post {
                if (!running || my != seq || draft != d) {
                    Log.i(TAG, "AI 回來了（${ms} 毫秒），但草稿已經改了，丟掉")
                    return@post
                }
                result.onSuccess { list ->
                    Log.i(TAG, "AI 花 ${ms} 毫秒：" + list.joinToString("／") { "${it.style}=${it.text}" })
                    showChips(d, list)
                }.onFailure { err ->
                    Log.w(TAG, "AI 失敗（${ms} 毫秒）", err)
                    showError(err.message ?: "AI 沒有回應")
                }
            }
        }.start()
    }

    // ───────────────────────── 建議按鈕 ─────────────────────────

    private fun addBox(s: ChatReaderService) {
        val w = s.getSystemService(WindowManager::class.java)
        val v = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            visibility = View.GONE
        }
        // 12/14：建議換行變兩行時，量到的高度跟實際畫出來的不一樣，最下面那顆會蓋住輸入框
        // → 實際排版後高度一變就重新定位（place 會改用實際高度）
        v.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) place()
        }
        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or          // 不搶焦點，鍵盤才不會收起來
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or   // y 用整個螢幕的座標，跟輸入框位置對得上
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = 0
        }
        if (runCatching { w.addView(v, params) }.isSuccess) { wm = w; box = v; lp = params }
        else Log.w(TAG, "加不上推薦列視窗")
    }

    private fun chip(text: String, color: String, onClick: (() -> Unit)?): TextView {
        val b = box!!
        return TextView(b.context).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.WHITE)
            maxLines = 2
            maxWidth = (b.resources.displayMetrics.widthPixels * 0.88).toInt()
            val h = (14 * dp).toInt(); val v = (8 * dp).toInt()
            setPadding(h, v, h, v)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(color))
                cornerRadius = 18 * dp
            }
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    private fun setChips(views: List<TextView>) {
        val b = box ?: return
        b.removeAllViews()
        views.forEach { c ->
            b.addView(c, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() })
        }
        b.visibility = if (views.isEmpty()) View.GONE else View.VISIBLE
        place()
    }

    /** 「想一下…」也記住是哪個草稿的：等 AI 時使用者清空、送出或改字，就跟建議一樣馬上收掉（12/14 修：之前會卡住） */
    private fun showLoading(d: String) {
        if (box == null) return
        shownFor = d
        setChips(listOf(chip("✨ 想一下…", "#C06A4BC4", null)))
    }

    private fun showChips(d: String, list: List<ReplyOption>) {
        if (box == null) return
        shownFor = d
        val chips = mutableListOf<TextView>()
        list.forEach { opt ->
            lateinit var c: TextView
            c = chip("${opt.style}｜${opt.text}", "#F06A4BC4") { fill(opt.text, c, chips) }
            chips.add(c)
        }
        setChips(chips)
    }

    private fun showError(msg: String) {
        if (box == null) return
        shownFor = draft
        setChips(listOf(chip("⚠️ 推薦失敗：${msg.take(30)}", "#E0505050", null)))
    }

    private fun hideChips() {
        shownFor = null
        setChips(emptyList())
    }

    /** 點建議：換掉輸入框的字，游標移到最後；不送出 */
    private fun fill(text: String, picked: TextView, all: List<TextView>) {
        val s = service ?: return
        val root = s.rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val edit = focused?.takeIf { it.isEditable } ?: findEditable(root)
        if (edit == null) {
            Log.w(TAG, "找不到輸入框")
            FriendBubble.say("找不到輸入框")
            return
        }
        applied = text
        val ok = edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        edit.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
        })
        Log.i(TAG, "填入（成功=$ok）：$text")
        // 選中的那顆加白框，其他的保留（想換可以再點）
        all.forEach { c ->
            (c.background as? GradientDrawable)?.setStroke(if (c === picked) (2 * dp).toInt() else 0, Color.WHITE)
        }
        main.postDelayed({ place() }, 200)   // 輸入框可能變成兩行，位置要跟著調
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) findEditable(node.getChild(i))?.let { return it }
        return null
    }

    // ───────────────────────── 位置：跟著鍵盤和輸入框 ─────────────────────────

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            checkKeyboard()
            place()
            main.postDelayed(this, POLL_MS)
        }
    }

    private fun checkKeyboard() {
        val s = service ?: return
        val win = runCatching { s.windows }.getOrNull()
            ?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val top = win?.let { w -> Rect().also { w.getBoundsInScreen(it) }.top }
        if (top == kbTop) return
        kbTop = top
        if (top == null) {
            Log.i(TAG, "鍵盤收起 → 清掉建議")
            main.removeCallbacks(trigger)
            seq++
            hideChips()
        }
    }

    /** 放在 Messenger 輸入框的正上方；鍵盤收起或不在 Messenger 就藏起來 */
    private fun place() {
        val b = box ?: return
        val p = lp ?: return
        val s = service ?: return
        val kb = kbTop
        val root = runCatching { s.rootInActiveWindow }.getOrNull()
        val front = root?.packageName?.toString()
        if (root == null || b.childCount == 0 || kb == null || front != FriendBubble.MESSENGER) {
            if (b.visibility != View.GONE) b.visibility = View.GONE
            return
        }
        if (b.visibility != View.VISIBLE) b.visibility = View.VISIBLE
        val edit = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        val anchor = edit?.let { n -> Rect().also { n.getBoundsInScreen(it) }.top } ?: kb
        // 已經排版好就用實際高度；剛換內容、還沒排版才先用量的（排版後 OnLayoutChange 會再叫一次 place 修正）
        val h = if (b.isLaidOut && !b.isLayoutRequested) b.height else {
            val screenW = b.resources.displayMetrics.widthPixels
            b.measure(
                View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            b.measuredHeight
        }
        val y = (anchor - h - (6 * dp).toInt()).coerceAtLeast(0)
        if (y != p.y) {
            p.y = y
            runCatching { wm?.updateViewLayout(b, p) }
        }
    }
}
