package com.example.chatreader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * B1（2026-12-23）：交友大師語音鍵盤 v0，照 Typeless 的 Android 鍵盤：
 * 只有麥克風、模式、切換鍵盤、空白、刪除、換行，沒有打字鍵（要打字就切回原本的鍵盤）。
 *
 * 流程：點麥克風開始錄音 → 再點一次結束（最多 25 秒會自動停）
 *       → 學校 iAI Hub 的 whisper 轉文字（SpeechClient）
 *       → AI 依模式整理（VoiceWriter）→ 填進輸入框。
 * 送出一定由使用者自己按：「換行」只會插入換行，不會觸發送出。
 *
 * 版面用程式碼建立，不需要 layout XML。Log：tag VoiceIme、SpeechClient、VoiceWriter、WavRecorder、IosSim。
 *
 * 12/24 外觀「水滴透鏡」（VoiceImeUi.kt）：透鏡麥克風、狀態小圓點（灰＝待機、藍＝聆聽／處理、琥珀＝失敗）。
 *
 * 12/24 下午 B5：最上面一排設定鈕
 * - 「Android 實測｜iOS 模擬」：iOS 模擬只用 iOS 鍵盤做得到的事（規則見 IosSim.kt）：
 *   不用無障礙讀聊天；幫我寫要先自己截圖、再按「讀截圖」；密碼欄不能用。收音一樣是自己錄、送 whisper。
 * 12/25：截圖讀到的聊天在鍵盤收起來時清掉（換聊天室會收鍵盤；iPhone 鍵盤也不知道換了聊天室）；
 *        只讀 2 分鐘內的截圖；上一次打開鍵盤用過的那張不再用。刪除鍵長按會連續刪。
 * - 「原文先出」：whisper 辨識完先放出原文（聽寫：先放進輸入框、帶底線；幫我寫／翻英文：先顯示在狀態列），
 *   整理好再換掉。用來比較 ASR、LM 兩段分開時哪種體驗好（Log 記先出與最後的秒數）。
 */
class VoiceIme : InputMethodService() {
    companion object {
        private const val TAG = "VoiceIme"
        private const val MAX_SEC = 25
    }

    private val main = Handler(Looper.getMainLooper())
    private var mode = VoiceMode.DICTATE
    private var recorder: WavRecorder? = null
    @Volatile private var busy = false

    private enum class Tone { IDLE, LIVE, OK, WARN }

    private lateinit var status: TextView
    private lateinit var statusDot: View
    private lateinit var micBtn: LensMicView
    private lateinit var modeLabel: TextView
    private lateinit var androidChip: TextView
    private lateinit var iosChip: TextView
    private lateinit var rawChip: TextView
    private lateinit var shotChip: View
    private val sideKeys = mutableListOf<View>() // 錄音、處理中變淡的鍵

    // B5：iOS 模擬時，讀截圖得到的聊天（只給同一個輸入框、10 分鐘內用）
    private var shotChat: String? = null
    private var shotKey = ""
    private var shotAt = 0L
    private var session = 0           // 每次鍵盤重新打開 +1
    private var lastShotId = -1L      // 最近讀過的截圖
    private var lastShotSession = -1  // 那張截圖是在第幾次打開時讀的

    private val ios get() = IosSim.isIos(this)

    private val autoStop = Runnable { if (recorder != null) stopAndProcess() }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            setStatus(String.format("我在聽…  %.0f 秒（最多 %d 秒）", r.seconds(), MAX_SEC), Tone.LIVE)
            main.postDelayed(this, 500)
        }
    }

    override fun onCreateInputView(): View {
        sideKeys.clear()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ink.BG)
        }
        // 鍵盤頂端一條細線，跟 App 畫面分開
        root.addView(View(this).apply { setBackgroundColor(Ink.HAIR) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(12))
        }
        root.addView(body)
        // 12/24：Android 15 以上鍵盤會畫到導覽列（收鍵盤的 ∨）底下 → 底部加上導覽列的高度，最下面那排才不會被壓住
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            body.setPadding(dp(10), dp(8), dp(10), dp(12) + nav.bottom)
            insets
        }

        // B5 設定列：Android 實測｜iOS 模擬、原文先出、讀截圖（只在 iOS 模擬出現）
        val settings = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), 0, dp(3), dp(6))
        }
        val segment = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ink.chip(dp(22).toFloat(), dp(1), false)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        androidChip = chipText("Android 實測") { switchPlatform(false) }
        iosChip = chipText("iOS 模擬") { switchPlatform(true) }
        segment.addView(androidChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)))
        segment.addView(iosChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)))
        settings.addView(segment, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        rawChip = chipText("原文先出") { toggleRawFirst() }.apply { setPadding(dp(14), 0, dp(14), 0) }
        settings.addView(rawChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { setMargins(dp(8), 0, 0, 0) })
        shotChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(14), 0)
            isClickable = true
            contentDescription = "讀截圖：讀相簿裡最新一張截圖的聊天"
            addView(ImageView(this@VoiceIme).apply {
                setImageDrawable(LineIcon(LineIcon.Kind.SCAN, Ink.TEXT, dp(18)))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { setMargins(0, 0, dp(6), 0) })
            addView(TextView(this@VoiceIme).apply {
                text = "讀截圖"
                setTextColor(Ink.TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            setOnClickListener { tap(it); onReadShot() }
        }
        settings.addView(shotChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { setMargins(dp(8), 0, 0, 0) })
        body.addView(settings)
        sideKeys += segment
        sideKeys += rawChip
        sideKeys += shotChip

        // 狀態列：小圓點＋文字
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(6), dp(2), dp(6), dp(6))
        }
        statusDot = View(this).apply { background = Ink.dot(Ink.MIST) }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { setMargins(0, dp(7), dp(8), 0) })
        status = TextView(this).apply {
            setTextColor(Ink.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(0f, 1.15f)
            minLines = 2
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusRow.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(statusRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 第一排：模式｜透鏡麥克風｜換鍵盤
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeKey = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = Ink.keyBackground(dp(14).toFloat(), dp(1))
            isClickable = true
            contentDescription = "切換模式"
            addView(TextView(this@VoiceIme).apply {
                text = "模式"
                setTextColor(Ink.SUB)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            })
            modeLabel = TextView(this@VoiceIme).apply {
                text = mode.label
                setTextColor(Ink.TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
            addView(modeLabel)
            setOnClickListener { tap(it); nextMode() }
        }
        micBtn = LensMicView(this).apply {
            levelSource = { recorder?.level ?: 0 }
            setOnClickListener { tap(it); onMic() }
        }
        val switchKey = key("換鍵盤", LineIcon.Kind.GLOBE) { switchKeyboard() }
        row1.addView(modeKey, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        row1.addView(micBtn, LinearLayout.LayoutParams(dp(116), dp(116)))
        row1.addView(switchKey, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        sideKeys += modeKey
        sideKeys += switchKey
        body.addView(row1)

        // 第二排：空白｜刪除｜換行（換行只插入換行，不會送出）
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        row2.addView(key("空白", null) { currentInputConnection?.commitText(" ", 1) }, weight(2f, 56))
        row2.addView(key(null, LineIcon.Kind.BACKSPACE, "刪除") { deleteOnce() }.also { holdToRepeat(it) }, weight(1f, 56))
        row2.addView(key("換行", LineIcon.Kind.RETURN) { currentInputConnection?.commitText("\n", 1) }, weight(1f, 56))
        body.addView(row2)

        refreshSettings()
        setStatus(idleHint(), Tone.IDLE)
        return root
    }

    /** 每次鍵盤出現：沒在錄、沒在處理時把狀態列恢復成提示 */
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!restarting) session++
        if (::status.isInitialized && recorder == null && !busy) {
            refreshSettings()
            if (ios && IosSim.isPasswordField(info)) {
                setStatus("iOS 在密碼欄會自動換回系統鍵盤，這裡不能用（iOS 模擬）", Tone.WARN)
            } else {
                setStatus(idleHint(), Tone.IDLE)
            }
        }
    }

    private fun idleHint(): String = when {
        ios && mode == VoiceMode.WRITE -> "iOS 模擬：讀不到聊天。要用上聊天，先截圖（側鍵＋音量下）再點「讀截圖」"
        ios -> "iOS 模擬：點中間的麥克風開始說話，說完再點一次（${mode.label}）"
        else -> "點中間的麥克風開始說話，說完再點一次（${mode.label}）"
    }

    /** 目前輸入框的識別：哪個 App＋哪個欄位。處理中使用者換了輸入框，就不要把結果填到別的地方 */
    private fun editorKey(): String {
        val e = currentInputEditorInfo ?: return ""
        return "${e.packageName}#${e.fieldId}"
    }

    // ---------------- 設定列 ----------------

    private fun switchPlatform(toIos: Boolean) {
        if (recorder != null || busy) return
        if (toIos == ios) return
        IosSim.setIos(this, toIos)
        shotChat = null
        refreshSettings()
        setStatus(
            if (toIos) "已切到 iOS 模擬：不用無障礙、讀不到聊天；幫我寫要先截圖再點「讀截圖」；密碼欄不能用"
            else "已切到 Android 實測：幫我寫會用無障礙讀 Messenger 的聊天",
            Tone.IDLE,
        )
        Log.i(TAG, "平台切到 ${if (toIos) "iOS 模擬" else "Android 實測"}")
    }

    private fun toggleRawFirst() {
        if (recorder != null || busy) return
        val on = !IosSim.rawFirst(this)
        IosSim.setRawFirst(this, on)
        refreshSettings()
        setStatus(
            if (on) "原文先出：辨識完先放出原文，整理好再換掉（聽寫放進輸入框、其他模式顯示在這裡）"
            else "原文先出關閉：整理好才一次填入",
            Tone.IDLE,
        )
    }

    private fun refreshSettings() {
        if (!::androidChip.isInitialized) return
        val i = ios
        styleSegment(androidChip, !i)
        styleSegment(iosChip, i)
        val raw = IosSim.rawFirst(this)
        rawChip.background = Ink.chip(dp(22).toFloat(), dp(1), raw)
        rawChip.setTextColor(if (raw) Ink.COBALT else Ink.SUB)
        rawChip.contentDescription = if (raw) "原文先出：開" else "原文先出：關"
        shotChip.background = Ink.keyBackground(dp(22).toFloat(), dp(1))
        shotChip.visibility = if (i) View.VISIBLE else View.GONE
    }

    private fun styleSegment(v: TextView, on: Boolean) {
        v.background = if (on) android.graphics.drawable.GradientDrawable().apply {
            setColor(Ink.COBALT)
            cornerRadius = dp(19).toFloat()
        } else null
        v.setTextColor(if (on) Ink.BG else Ink.SUB)
        v.contentDescription = "${v.text}${if (on) "（使用中）" else ""}"
    }

    // ---------------- 按鈕動作 ----------------

    private fun nextMode() {
        if (recorder != null || busy) return
        val all = VoiceMode.values()
        mode = all[(mode.ordinal + 1) % all.size]
        modeLabel.text = mode.label
        setStatus(when (mode) {
            VoiceMode.DICTATE -> "聽寫：說什麼打什麼，幫你去贅字、處理改口"
            VoiceMode.WRITE -> if (ios) "幫我寫（iOS 模擬）：先截圖再點「讀截圖」，就會用上聊天；不讀就只依你說的寫"
                else "幫我寫：說你想表達的意思，例如「跟他說週四可以」"
            VoiceMode.ENGLISH -> "翻英文：用中文說，打出英文"
        }, Tone.IDLE)
    }

    private fun onMic() {
        if (busy) return
        if (recorder == null) {
            if (ios && IosSim.isPasswordField(currentInputEditorInfo)) {
                setStatus("iOS 在密碼欄會自動換回系統鍵盤，這裡不能用（iOS 模擬）", Tone.WARN)
                return
            }
            startRecording()
        } else stopAndProcess()
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus("要先允許麥克風：請在跳出的畫面按「允許」，再回來點麥克風", Tone.WARN)
            askPermission(Manifest.permission.RECORD_AUDIO)
            return
        }
        try {
            recorder = WavRecorder().also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "錄音開不起來", e)
            setStatus("錄音失敗：${e.message}", Tone.WARN)
            recorder = null
            return
        }
        micBtn.state = LensMicView.State.LISTENING
        setSideKeysDimmed(true)
        main.post(ticker)
        main.postDelayed(autoStop, MAX_SEC * 1000L)
    }

    private fun stopAndProcess() {
        main.removeCallbacks(autoStop)
        main.removeCallbacks(ticker)
        val r = recorder ?: return
        recorder = null
        val wav = r.stop()
        resetMic()
        val seconds = (wav.size - 44) / 2.0 / WavRecorder.RATE
        if (seconds < 0.5) { setStatus("太短了，再說一次", Tone.WARN); return }
        if (r.peak == 0) {
            setStatus("錄到的是靜音：麥克風可能被系統擋住，請看 Logcat（WavRecorder）", Tone.WARN)
            return
        }
        busy = true
        micBtn.state = LensMicView.State.WORKING
        setSideKeysDimmed(true)
        val m = mode
        val isIos = ios
        val rawFirst = IosSim.rawFirst(this)
        val target = editorKey()
        // 幫我寫的聊天：Android 實測＝停止這一刻用無障礙讀 Messenger（B3）；iOS 模擬＝只能用剛剛讀的截圖（B5）
        val chat: String? = when {
            m != VoiceMode.WRITE -> null
            isIos -> validShotChat(target) ?: ""
            else -> readChat()
        }
        val chatCount = chat?.lines()?.count { it.isNotBlank() } ?: 0
        setStatus("辨識中…", Tone.LIVE)
        Thread {
            var stage = "語音辨識"
            var raw = ""
            var composing = false
            try {
                val t0 = System.currentTimeMillis()
                raw = SpeechClient.transcribe(wav)
                val t1 = System.currentTimeMillis()
                stage = "AI 整理"
                main.post {
                    when {
                        // 原文先出（聽寫）：先把原文放進輸入框（帶底線的組字），整理好再用 commitText 換掉
                        rawFirst && m == VoiceMode.DICTATE && editorKey() == target && raw.isNotBlank() -> {
                            currentInputConnection?.setComposingText(raw, 1)
                            composing = true
                            setStatus("整理中…（${m.label}）原文已先放進輸入框，馬上換成整理好的", Tone.LIVE)
                        }
                        // 原文先出（幫我寫／翻英文）：原文是指令，不放進輸入框，只顯示在狀態列
                        rawFirst -> setStatus(withHeard("整理中…（${m.label}）", raw.take(40)), Tone.LIVE)
                        else -> setStatus("整理中…（${m.label}）", Tone.LIVE)
                    }
                }
                val out = VoiceWriter.process(m, raw, chat.orEmpty())
                val t2 = System.currentTimeMillis()
                main.post {
                    idleLook()
                    if (editorKey() != target) {
                        if (composing) currentInputConnection?.finishComposingText()
                        setStatus("輸入框換了，沒有填入：${out.take(20)}…", Tone.WARN)
                        Log.i(TAG, "輸入框從 $target 換成 ${editorKey()}，結果不填")
                    } else {
                        currentInputConnection?.commitText(out, 1) // 有組字（原文先出）時會直接取代原文
                        val ctx = when {
                            chat == null -> ""
                            isIos && chatCount > 0 -> "截圖讀到 $chatCount 則；"
                            isIos -> "沒讀截圖，只依你說的寫；"
                            chatCount > 0 -> "讀到 $chatCount 則聊天；"
                            else -> "沒讀到聊天，只依你說的寫；"
                        }
                        val done = String.format("完成：%s辨識 %.1f 秒＋整理 %.1f 秒（還沒送出）", ctx, (t1 - t0) / 1000.0, (t2 - t1) / 1000.0)
                        // 12/24：幫我寫、翻英文會擴寫，聽錯一個字差很多 → 顯示 whisper 聽到的原文，讓使用者送出前檢查
                        setStatus(if (m == VoiceMode.DICTATE) done else withHeard(done, raw.take(40)), Tone.OK)
                        micBtn.drop()
                        micBtn.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
                Log.i(TAG, "[${m.label}｜${if (isIos) "iOS 模擬" else "Android"}｜原文先出 ${if (rawFirst) "開" else "關"}] " +
                    "聊天 $chatCount 則；錄音 ${"%.1f".format(seconds)} 秒；辨識 ${t1 - t0} ms（先出原文的時間點）；整理 ${t2 - t1} ms；共 ${t2 - t0} ms")
            } catch (e: Exception) {
                Log.w(TAG, "$stage 失敗：${e.message}", e)
                // 12/24：聽寫模式下，整理的模型壞了至少把 whisper 聽到的原文打出來（幫我寫、翻英文的原文是指令，不打）
                val fallback = stage == "AI 整理" && m == VoiceMode.DICTATE && raw.isNotBlank()
                main.post {
                    idleLook()
                    if (fallback && editorKey() == target) {
                        if (composing) currentInputConnection?.finishComposingText() else currentInputConnection?.commitText(raw, 1)
                        setStatus("AI 整理失敗，先打出辨識原文（沒整理）：${e.message?.take(60)}", Tone.WARN)
                    } else {
                        if (composing) currentInputConnection?.finishComposingText()
                        setStatus("$stage 失敗：${e.message?.take(90)}（完整內容看 Logcat）", Tone.WARN)
                    }
                }
            } finally {
                busy = false
            }
        }.start()
    }

    /** iOS 模擬：截圖讀到的聊天，只給同一個輸入框、SHOT_VALID_MIN 分鐘內用 */
    private fun validShotChat(target: String): String? {
        val c = shotChat ?: return null
        val fresh = System.currentTimeMillis() - shotAt < IosSim.SHOT_VALID_MIN * 60_000L
        return if (fresh && shotKey == target) c else null
    }

    /**
     * B5（iOS 模擬）：讀相簿裡最新一張截圖 → 看圖模型列出聊天 → 給幫我寫用。
     * iOS 鍵盤不能自己截圖，只能讀使用者截好的（要「完整取用」＋相片權限）；這裡照這個限制做。
     */
    private fun onReadShot() {
        if (recorder != null || busy) return
        if (!IosSim.hasPhotoPermission(this)) {
            setStatus("要先允許讀取相片：請在跳出的畫面選「全部允許」，再回來點「讀截圖」", Tone.WARN)
            askPermission(IosSim.photoPermission())
            return
        }
        val shot = runCatching { IosSim.latestScreenshot(this) }.getOrNull()
        if (shot == null) {
            setStatus("找不到 2 分鐘內的截圖：先按「側鍵＋音量下」截圖，再點「讀截圖」", Tone.WARN)
            return
        }
        // 換聊天室後再點讀截圖，可能讀到上一個聊天室的截圖 → 上一次打開鍵盤時讀過的那張不再用
        if (shot.id == lastShotId && lastShotSession != session) {
            setStatus("這張截圖剛剛在別的地方用過了：請在這個聊天室重新截圖，再點「讀截圖」", Tone.WARN)
            return
        }
        val uri = shot.uri
        busy = true
        micBtn.state = LensMicView.State.WORKING
        setSideKeysDimmed(true)
        val target = editorKey()
        setStatus("讀截圖中…", Tone.LIVE)
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                val chat = IosSim.readChatFromShot(this, uri)
                val ms = System.currentTimeMillis() - t0
                val n = chat.lines().count { it.isNotBlank() }
                main.post {
                    idleLook()
                    if (n == 0) {
                        shotChat = null
                        setStatus("截圖裡沒讀到聊天（%.1f 秒）：確認截到的是聊天畫面".format(ms / 1000.0), Tone.WARN)
                    } else {
                        shotChat = chat
                        shotKey = target
                        shotAt = System.currentTimeMillis()
                        lastShotId = shot.id
                        lastShotSession = session
                        if (mode != VoiceMode.WRITE) {
                            mode = VoiceMode.WRITE
                            modeLabel.text = mode.label
                        }
                        val last = chat.lines().lastOrNull { it.startsWith("對方：") }?.removePrefix("對方：")
                        val head = "截圖（${shot.ageSec} 秒前截的）讀到 $n 則，花 %.1f 秒；已切到幫我寫，點麥克風說話".format(ms / 1000.0)
                        setStatus(if (last != null) withHeard(head, last.take(30), "對方最新：") else head, Tone.OK)
                    }
                }
                Log.i(TAG, "[讀截圖] $n 則，${ms} ms")
            } catch (e: Exception) {
                Log.w(TAG, "讀截圖失敗：${e.message}", e)
                main.post {
                    idleLook()
                    setStatus("讀截圖失敗：${e.message?.take(90)}（完整內容看 Logcat）", Tone.WARN)
                }
            } finally {
                busy = false
            }
        }.start()
    }

    /**
     * B3：讀目前 Messenger 畫面上的聊天，回傳「對方：…」「我：…」一行一則。
     * 不在 Messenger → null（不顯示任何提示）；在 Messenger 但無障礙沒開或讀不到 → 空字串。
     * iOS 模擬不會呼叫這裡。
     */
    private fun readChat(): String? {
        val pkg = currentInputEditorInfo?.packageName
        if (pkg != ChatReaderService.MESSENGER) return null
        val s = ChatReaderService.instance ?: run {
            Log.i(TAG, "無障礙服務沒開，讀不到聊天")
            return ""
        }
        val root = runCatching { s.rootInActiveWindow }.getOrNull() ?: return ""
        if (root.packageName?.toString() != ChatReaderService.MESSENGER) return ""
        val width = Rect().also { root.getBoundsInScreen(it) }.width()
        val snap = runCatching { MessengerParser.parse(root, width) }.getOrNull() ?: return ""
        val text = snap.messages.joinToString("\n") { "${it.speaker}：${it.text}" }
        Log.i(TAG, "讀到聊天 ${snap.messages.size} 則，對象=${snap.partnerName}\n$text")
        return text
    }

    // ---------------- 刪除鍵：長按連續刪 ----------------

    private val repeatDelete = object : Runnable {
        var count = 0
        override fun run() {
            deleteOnce()
            count++
            // 先慢後快：前 10 下每 90 ms，之後每 40 ms
            main.postDelayed(this, if (count < 10) 90L else 40L)
        }
    }

    private fun deleteOnce() {
        val ic = currentInputConnection ?: return
        // 有選取文字就刪選取的；否則刪游標前一個字（表情符號等兩個字元的也整個刪）
        val sel = ic.getSelectedText(0)
        if (!sel.isNullOrEmpty()) ic.commitText("", 1) else sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    /** 按下先刪一次，按住 0.4 秒後開始連續刪，放開就停；無障礙（TalkBack）點擊仍走 onClick 刪一次 */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun holdToRepeat(v: View) {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    tap(view)
                    deleteOnce()
                    repeatDelete.count = 0
                    main.postDelayed(repeatDelete, 400L)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    main.removeCallbacks(repeatDelete)
                }
            }
            true
        }
    }

    private fun askPermission(perm: String) {
        startActivity(
            Intent(this, MicPermissionActivity::class.java)
                .putExtra(MicPermissionActivity.EXTRA_PERM, perm)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun switchKeyboard() {
        if (recorder != null) return
        val switched = if (Build.VERSION.SDK_INT >= 28) switchToPreviousInputMethod() else false
        if (!switched) {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        // 12/25：鍵盤收起來（例如換聊天室）就清掉截圖讀到的聊天，避免拿上一個聊天室的內容回覆
        if (shotChat != null) Log.i(TAG, "鍵盤收起，清掉截圖讀到的聊天")
        shotChat = null
        cancelRecording()
    }

    override fun onDestroy() {
        cancelRecording()
        super.onDestroy()
    }

    private fun cancelRecording() {
        main.removeCallbacks(repeatDelete)
        main.removeCallbacks(autoStop)
        main.removeCallbacks(ticker)
        recorder?.let { try { it.stop() } catch (_: Exception) {} }
        recorder = null
        if (::micBtn.isInitialized) resetMic()
    }

    // ---------------- 版面小工具 ----------------

    /** 錄音結束：透鏡回到待機（還在處理就維持處理中）；兩側按鍵在沒處理時恢復 */
    private fun resetMic() {
        micBtn.state = if (busy) LensMicView.State.WORKING else LensMicView.State.IDLE
        if (!busy) setSideKeysDimmed(false)
    }

    /** 處理完（成功或失敗）：透鏡、兩側按鍵都回到待機 */
    private fun idleLook() {
        micBtn.state = LensMicView.State.IDLE
        setSideKeysDimmed(false)
    }

    private fun setSideKeysDimmed(dim: Boolean) {
        sideKeys.forEach { it.alpha = if (dim) 0.4f else 1f }
    }

    private fun setStatus(text: CharSequence, tone: Tone) {
        status.text = text
        statusDot.background = Ink.dot(
            when (tone) {
                Tone.IDLE -> Ink.MIST
                Tone.LIVE, Tone.OK -> Ink.COBALT
                Tone.WARN -> Ink.AMBER
            }
        )
    }

    /** 第一行訊息＋灰色第二行（預設「聽到：…」），讓使用者送出前對一下有沒有聽錯 */
    private fun withHeard(done: String, heard: String, label: String = "聽到："): CharSequence =
        SpannableStringBuilder(done).apply {
            append("\n")
            val st = length
            append(label).append(heard)
            setSpan(ForegroundColorSpan(Ink.SUB), st, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

    private fun tap(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun weight(w: Float, heightDp: Int) =
        LinearLayout.LayoutParams(0, dp(heightDp), w).apply { setMargins(dp(3), 0, dp(3), 0) }

    /** 設定列的文字鈕 */
    private fun chipText(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Ink.SUB)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        setOnClickListener { tap(it); onClick() }
    }

    /** 一般按鍵：白底細框，可以只有字、只有圖示，或圖示＋字 */
    private fun key(label: String?, icon: LineIcon.Kind?, desc: String? = null, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = Ink.keyBackground(dp(14).toFloat(), dp(1))
            isClickable = true
            contentDescription = desc ?: label
            if (icon != null) {
                addView(ImageView(this@VoiceIme).apply {
                    setImageDrawable(LineIcon(icon, Ink.TEXT, dp(20)))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { if (label != null) setMargins(0, 0, dp(6), 0) })
            }
            if (label != null) {
                addView(TextView(this@VoiceIme).apply {
                    text = label
                    setTextColor(Ink.TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            setOnClickListener { tap(it); onClick() }
        }
}
