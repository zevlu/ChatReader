package com.example.chatreader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * B1（2026-12-23）：交友大師語音鍵盤 v0，照 Typeless 的 Android 鍵盤：
 * 只有 🎤、模式、切換鍵盤、空白、刪除、換行，沒有打字鍵（要打字就切回原本的鍵盤）。
 *
 * 流程：點 🎤 開始錄音 → 再點一次結束（最多 25 秒會自動停）
 *       → 學校 iAI Hub 的 whisper 轉文字（SpeechClient）
 *       → AI 依模式整理（VoiceWriter）→ 填進輸入框。
 * 送出一定由使用者自己按：「換行」只會插入換行，不會觸發送出。
 *
 * 版面用程式碼建立，不需要 layout XML。Log：tag VoiceIme、SpeechClient、VoiceWriter、WavRecorder。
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

    private lateinit var status: TextView
    private lateinit var micBtn: Button
    private lateinit var modeBtn: Button

    private val autoStop = Runnable { if (recorder != null) stopAndProcess() }
    private val ticker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            status.text = String.format("聽著…  %.0f 秒（最多 %d 秒）", r.seconds(), MAX_SEC)
            main.postDelayed(this, 500)
        }
    }

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#ECEFF4"))
            setPadding(dp(8), dp(8), dp(8), dp(10))
        }
        // 12/24：Android 15 以上鍵盤會畫到導覽列（收鍵盤的 ∨）底下 → 底部加上導覽列的高度，最下面那排才不會被壓住
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(dp(8), dp(8), dp(8), dp(10) + nav.bottom)
            insets
        }
        status = TextView(this).apply {
            text = "點 🎤 開始說話，說完再點一次"
            setTextColor(Color.parseColor("#3C4A5E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minLines = 2
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val row1 = row()
        modeBtn = key("模式：${mode.label}", "#FFFFFF", "#14213D") { nextMode() }
        micBtn = key("🎤", "#2563A8", "#FFFFFF", sizeSp = 32f) { onMic() }
        val switchBtn = key("🌐 換鍵盤", "#FFFFFF", "#14213D") { switchKeyboard() }
        row1.addView(modeBtn, weight(1f, 84))
        row1.addView(micBtn, weight(1.6f, 84))
        row1.addView(switchBtn, weight(1f, 84))
        root.addView(row1)

        val row2 = row()
        row2.addView(key("空白", "#FFFFFF", "#14213D") { currentInputConnection?.commitText(" ", 1) }, weight(2f, 64))
        row2.addView(key("⌫", "#FFFFFF", "#14213D") { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }, weight(1f, 64))
        row2.addView(key("換行", "#FFFFFF", "#14213D") { currentInputConnection?.commitText("\n", 1) }, weight(1f, 64))
        root.addView(row2)
        return root
    }

    /** 每次鍵盤出現：沒在錄、沒在處理時把狀態列恢復成提示 */
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (::status.isInitialized && recorder == null && !busy) {
            status.text = "點 🎤 開始說話，說完再點一次（模式：${mode.label}）"
        }
    }

    /** 目前輸入框的識別：哪個 App＋哪個欄位。處理中使用者換了輸入框，就不要把結果填到別的地方 */
    private fun editorKey(): String {
        val e = currentInputEditorInfo ?: return ""
        return "${e.packageName}#${e.fieldId}"
    }

    // ---------------- 按鈕動作 ----------------

    private fun nextMode() {
        if (recorder != null || busy) return
        val all = VoiceMode.values()
        mode = all[(mode.ordinal + 1) % all.size]
        modeBtn.text = "模式：${mode.label}"
        status.text = when (mode) {
            VoiceMode.DICTATE -> "聽寫：說什麼打什麼，幫你去贅字、處理改口"
            VoiceMode.WRITE -> "幫我寫：說你想表達的意思，例如「跟他說週四可以」"
            VoiceMode.ENGLISH -> "翻英文：用中文說，打出英文"
        }
    }

    private fun onMic() {
        if (busy) return
        if (recorder == null) startRecording() else stopAndProcess()
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "要先允許麥克風：請在跳出的畫面按「允許」，再回來點 🎤"
            startActivity(Intent(this, MicPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        try {
            recorder = WavRecorder().also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "錄音開不起來", e)
            status.text = "錄音失敗：${e.message}"
            recorder = null
            return
        }
        micBtn.text = "⏹ 說完點我"
        micBtn.background = rounded("#C2410C")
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
        if (seconds < 0.5) { status.text = "太短了，再說一次"; return }
        if (r.peak == 0) {
            status.text = "錄到的是靜音：麥克風可能被系統擋住，請看 Logcat（WavRecorder）"
            return
        }
        busy = true
        val m = mode
        val target = editorKey()
        status.text = "辨識中…"
        Thread {
            var stage = "語音辨識"
            var raw = ""
            try {
                val t0 = System.currentTimeMillis()
                raw = SpeechClient.transcribe(wav)
                val t1 = System.currentTimeMillis()
                stage = "AI 整理"
                main.post { status.text = "整理中…（${m.label}）" }
                val out = VoiceWriter.process(m, raw)
                val t2 = System.currentTimeMillis()
                main.post {
                    if (editorKey() != target) {
                        status.text = "輸入框換了，沒有填入：${out.take(20)}…"
                        Log.i(TAG, "輸入框從 $target 換成 ${editorKey()}，結果不填")
                    } else {
                        currentInputConnection?.commitText(out, 1)
                        status.text = String.format("完成：辨識 %.1f 秒＋整理 %.1f 秒（還沒送出）", (t1 - t0) / 1000.0, (t2 - t1) / 1000.0)
                    }
                }
                Log.i(TAG, "[${m.label}] 錄音 ${"%.1f".format(seconds)} 秒；辨識 ${t1 - t0} ms；整理 ${t2 - t1} ms")
            } catch (e: Exception) {
                Log.w(TAG, "$stage 失敗：${e.message}", e)
                // 12/24：聽寫模式下，整理的模型壞了至少把 whisper 聽到的原文打出來（幫我寫、翻英文的原文是指令，不打）
                val fallback = stage == "AI 整理" && m == VoiceMode.DICTATE && raw.isNotBlank()
                main.post {
                    if (fallback && editorKey() == target) {
                        currentInputConnection?.commitText(raw, 1)
                        status.text = "AI 整理失敗，先打出辨識原文（沒整理）：${e.message?.take(60)}"
                    } else {
                        status.text = "$stage 失敗：${e.message?.take(90)}（完整內容看 Logcat）"
                    }
                }
            } finally {
                busy = false
            }
        }.start()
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
        cancelRecording()
    }

    override fun onDestroy() {
        cancelRecording()
        super.onDestroy()
    }

    private fun cancelRecording() {
        main.removeCallbacks(autoStop)
        main.removeCallbacks(ticker)
        recorder?.let { try { it.stop() } catch (_: Exception) {} }
        recorder = null
        if (::micBtn.isInitialized) resetMic()
    }

    // ---------------- 版面小工具 ----------------

    private fun resetMic() {
        micBtn.text = "🎤"
        micBtn.background = rounded("#2563A8")
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun weight(w: Float, heightDp: Int) =
        LinearLayout.LayoutParams(0, dp(heightDp), w).apply { setMargins(dp(3), 0, dp(3), 0) }

    private fun rounded(bg: String) = GradientDrawable().apply {
        setColor(Color.parseColor(bg))
        cornerRadius = dp(10).toFloat()
    }

    private fun key(text: String, bg: String, fg: String, sizeSp: Float = 18f, onClick: () -> Unit) =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.parseColor(fg))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(bg)
            stateListAnimator = null
            setOnClickListener { onClick() }
        }
}
