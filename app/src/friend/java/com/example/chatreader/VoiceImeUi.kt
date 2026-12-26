package com.example.chatreader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.provider.Settings
import android.view.View
import android.view.animation.OvershootInterpolator

/**
 * 12/24：語音鍵盤外觀「方向 A 水滴透鏡」。
 * 只放顏色、透鏡麥克風、線條圖示；鍵盤的流程與邏輯都在 VoiceIme.kt，沒有改。
 * 記憶點只有一個：麥克風是一顆玻璃透鏡，錄音時邊緣跟著音量擴開；其他按鍵保持素淨。
 */
object Ink {
    val BG = Color.parseColor("#F2F3F0")        // 霧白：鍵盤底色
    val KEY = Color.parseColor("#FFFFFF")       // 按鍵
    val KEY_DOWN = Color.parseColor("#E4E6E1")  // 按下去
    val LINE = Color.parseColor("#C9CCC4")      // 按鍵框線
    val HAIR = Color.parseColor("#DCDED8")      // 鍵盤頂端細線
    val TEXT = Color.parseColor("#1C1F24")      // 墨：主要文字
    val SUB = Color.parseColor("#565C66")       // 次要文字（對霧白 6:1 以上）
    val MIST = Color.parseColor("#868C96")      // 霧灰：待機的狀態點
    val COBALT = Color.parseColor("#2443C9")    // 鈷藍：透鏡、聆聽中
    val AMBER = Color.parseColor("#B8740F")     // 琥珀：失敗、要注意

    /** 按鍵底：白底、細框、按下變灰 */
    fun keyBackground(radiusPx: Float, strokePx: Int): StateListDrawable {
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
            setStroke(strokePx, LINE)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(KEY_DOWN))
            addState(intArrayOf(), shape(KEY))
        }
    }

    /** 上方設定列的膠囊：選中＝淡鈷藍底＋鈷藍框；沒選＝白底細框 */
    fun chip(radiusPx: Float, strokePx: Int, on: Boolean) = GradientDrawable().apply {
        setColor(if (on) CHIP_ON else KEY)
        cornerRadius = radiusPx
        setStroke(strokePx, if (on) COBALT else LINE)
    }

    val CHIP_ON = Color.parseColor("#E3E8F8")

    fun dot(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

/**
 * 透鏡麥克風。
 * IDLE：中間鈷藍圓＋麥克風線條；LISTENING：中間變成停止方塊，透鏡外圈跟著音量擴開；
 * WORKING：辨識、整理中，外圈有一段弧線在轉，中間三個點。完成時呼叫 drop()，透鏡縮一下再彈回。
 */
class LensMicView(ctx: Context) : View(ctx) {
    enum class State { IDLE, LISTENING, WORKING }

    var state = State.IDLE
        set(v) {
            field = v
            contentDescription = when (v) {
                State.IDLE -> "開始說話"
                State.LISTENING -> "結束說話"
                State.WORKING -> "處理中"
            }
            t0 = System.currentTimeMillis()
            invalidate()
        }

    /** 錄音時回傳目前音量（0～32767），由 VoiceIme 接上 WavRecorder.level */
    var levelSource: () -> Int = { 0 }

    private val d = resources.displayMetrics.density
    private val reduceMotion = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ink.BG
    }
    private val oval = RectF()
    private val path = Path()
    private var smooth = 0f
    private var squeeze = 1f
    private var t0 = System.currentTimeMillis()

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "開始說話"
    }

    /** 完成時的回饋：透鏡縮成水滴再彈回 */
    fun drop() {
        if (reduceMotion) return
        ValueAnimator.ofFloat(0.84f, 1f).apply {
            duration = 420
            interpolator = OvershootInterpolator(3f)
            addUpdateListener { squeeze = it.animatedValue as Float; invalidate() }
        }.start()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val press = if (isPressed) 0.95f else 1f
        val r = (minOf(width, height) / 2f - 13 * d) * squeeze * press
        val now = System.currentTimeMillis()

        // 音量平滑一下，透鏡邊緣才不會亂跳
        val target = if (state == State.LISTENING) Math.sqrt(levelSource() / 12000.0).coerceAtMost(1.0).toFloat() else 0f
        smooth += (target - smooth) * 0.22f

        // 1. 聆聽中：外圈跟著音量擴開＋一圈慢慢往外散的漣漪
        if (state == State.LISTENING) {
            ring.strokeWidth = 1.6f * d
            ring.color = Color.argb((70 + 150 * smooth).toInt(), 36, 67, 201)
            c.drawCircle(cx, cy, r + 3 * d + smooth * 9 * d, ring)
            if (!reduceMotion) {
                val p = ((now - t0) % 1600) / 1600f
                ring.color = Color.argb((80 * (1 - p)).toInt(), 36, 67, 201)
                c.drawCircle(cx, cy, r + 3 * d + p * 10 * d, ring)
            }
        }

        // 2. 處理中：外圈一段弧線在轉
        if (state == State.WORKING) {
            ring.strokeWidth = 2.4f * d
            ring.strokeCap = Paint.Cap.ROUND
            ring.color = Ink.COBALT
            val a = if (reduceMotion) 0f else ((now - t0) % 1100) / 1100f * 360f
            oval.set(cx - r - 5 * d, cy - r - 5 * d, cx + r + 5 * d, cy + r + 5 * d)
            c.drawArc(oval, a - 90f, 80f, false, ring)
            ring.strokeCap = Paint.Cap.BUTT
        }

        // 3. 底下柔和的影子
        fill.shader = RadialGradient(
            cx, cy + 6 * d, r + 9 * d,
            intArrayOf(Color.argb(46, 28, 31, 36), Color.argb(0, 28, 31, 36)),
            floatArrayOf(0.72f, 1f), Shader.TileMode.CLAMP,
        )
        c.drawCircle(cx, cy + 6 * d, r + 9 * d, fill)

        // 4. 玻璃本體：左上亮、邊緣帶一點鈷藍
        fill.shader = RadialGradient(
            cx - r * 0.25f, cy - r * 0.35f, r * 1.45f,
            intArrayOf(Color.argb(252, 255, 255, 255), Color.parseColor("#E1E6F5")),
            null, Shader.TileMode.CLAMP,
        )
        c.drawCircle(cx, cy, r, fill)
        fill.shader = null
        ring.strokeWidth = 1f * d
        ring.color = Color.argb(50, 36, 67, 201)
        c.drawCircle(cx, cy, r - 0.5f * d, ring)

        // 5. 中間的鈷藍圓
        val ir = r * 0.56f
        fill.color = Ink.COBALT
        c.drawCircle(cx, cy, ir, fill)

        // 6. 高光（玻璃反光）
        c.save()
        val hx = cx - r * 0.36f
        val hy = cy - r * 0.64f
        c.rotate(-24f, hx, hy)
        fill.color = Color.argb(225, 255, 255, 255)
        oval.set(hx - r * 0.40f, hy - r * 0.15f, hx + r * 0.40f, hy + r * 0.15f)
        c.drawOval(oval, fill)
        c.restore()

        // 7. 圖示
        val g = ir / 24f // 圖示用 48 格寬
        when (state) {
            State.IDLE -> drawMic(c, cx, cy, g)
            State.LISTENING -> {
                fill.color = Ink.BG
                val h = ir * 0.30f
                oval.set(cx - h, cy - h, cx + h, cy + h)
                c.drawRoundRect(oval, h * 0.25f, h * 0.25f, fill)
            }
            State.WORKING -> {
                for (i in -1..1) {
                    val ph = if (reduceMotion) 1f else (0.45f + 0.55f * Math.abs(Math.sin((now - t0) / 260.0 + i * 0.9)).toFloat())
                    fill.color = Color.argb((255 * ph).toInt(), 242, 243, 240)
                    c.drawCircle(cx + i * ir * 0.30f, cy, ir * 0.075f, fill)
                }
            }
        }

        if (state != State.IDLE || smooth > 0.01f) postInvalidateOnAnimation()
    }

    /** 麥克風線條（照 24 格的圖示放大：膠囊＋U 形＋腳） */
    private fun drawMic(c: Canvas, cx: Float, cy: Float, g: Float) {
        val u = g * 1.55f
        glyph.strokeWidth = 1.9f * u
        oval.set(cx - 3 * u, cy - 9 * u, cx + 3 * u, cy + 2 * u)
        c.drawRoundRect(oval, 3 * u, 3 * u, glyph)
        oval.set(cx - 7 * u, cy - 8 * u, cx + 7 * u, cy + 6 * u)
        path.reset()
        path.addArc(oval, 0f, 180f)
        c.drawPath(path, glyph)
        c.drawLine(cx, cy + 6 * u, cx, cy + 9 * u, glyph)
    }
}

/** 線條圖示，取代 emoji（🌐、⌫）。照 24 格畫。 */
class LineIcon(private val kind: Kind, color: Int, private val sizePx: Int) : Drawable() {
    enum class Kind { GLOBE, BACKSPACE, RETURN, SCAN }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.7f
        this.color = color
    }
    private val path = Path()
    private val r = RectF()

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(c: Canvas) {
        val b = bounds
        val s = b.width() / 24f
        c.save()
        c.translate(b.left.toFloat(), b.top.toFloat())
        c.scale(s, s)
        path.reset()
        when (kind) {
            Kind.GLOBE -> {
                c.drawCircle(12f, 12f, 9f, p)
                c.drawLine(3f, 12f, 21f, 12f, p)
                r.set(7.5f, 3f, 16.5f, 21f)
                c.drawOval(r, p)
            }
            Kind.BACKSPACE -> {
                path.moveTo(9f, 5f); path.lineTo(20f, 5f); path.lineTo(20f, 19f)
                path.lineTo(9f, 19f); path.lineTo(3f, 12f); path.close()
                c.drawPath(path, p)
                c.drawLine(12.5f, 9.5f, 16.5f, 14.5f, p)
                c.drawLine(16.5f, 9.5f, 12.5f, 14.5f, p)
            }
            Kind.SCAN -> {
                // 讀截圖：四個角＋中間一條掃描線
                path.moveTo(4f, 9f); path.lineTo(4f, 4f); path.lineTo(9f, 4f)
                path.moveTo(15f, 4f); path.lineTo(20f, 4f); path.lineTo(20f, 9f)
                path.moveTo(20f, 15f); path.lineTo(20f, 20f); path.lineTo(15f, 20f)
                path.moveTo(9f, 20f); path.lineTo(4f, 20f); path.lineTo(4f, 15f)
                path.moveTo(7f, 12f); path.lineTo(17f, 12f)
                c.drawPath(path, p)
            }
            Kind.RETURN -> {
                path.moveTo(19f, 5f); path.lineTo(19f, 11f)
                r.set(13f, 8f, 19f, 14f)
                path.arcTo(r, 0f, 90f)
                path.lineTo(5f, 14f)
                path.moveTo(9f, 10f); path.lineTo(5f, 14f); path.lineTo(9f, 18f)
                c.drawPath(path, p)
            }
        }
        c.restore()
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
