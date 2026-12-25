package io.github.yuxiximyxx.lockisland

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.TextView
import java.io.File
import kotlin.math.abs

/**
 * 荣耀时钟（倒计时 / 秒表）与录音机实况支持：
 * - 时钟：解析 com.hihonor.deskclock 通知与可选跨进程状态，支持表盘进度 ClockDialView
 * - 录音机：解析 com.hihonor.soundrecorder 通知 + 读取跨进程实时音频振幅文件（由录音机作用域 Hook 写入），
 *   渲染动态声波 RecorderWaveView
 */
data class DeskClockInfo(
    val isTimer: Boolean, // true=倒计时, false=秒表
    val running: Boolean,
    val displayTime: String,
    val remainSec: Long,
    val totalSec: Long,
    val label: String,
)

object DeskClockText {
    private val TIME_RE = Regex("""\b(\d{1,2})[:：](\d{2})(?:[:：](\d{2}))?\b""")

    fun isDeskClockPkg(pkg: String): Boolean =
        pkg == "com.hihonor.deskclock" || pkg == "com.android.deskclock"

    fun parse(title: String, subtitle: String): DeskClockInfo? {
        val full = "$title $subtitle".trim()
        val isTimer = full.contains("倒计时") || full.contains("计时器") || full.contains("Timer", ignoreCase = true)
        val isStopwatch = full.contains("秒表") || full.contains("Stopwatch", ignoreCase = true)
        if (!isTimer && !isStopwatch) return null
        val running = !full.contains("暂停") && !full.contains("已结束") && !full.contains("时间到")
        val m = TIME_RE.find(full)
        val display = m?.value?.replace('：', ':') ?: if (full.contains("时间到")) "00:00" else title.ifBlank { "00:00" }
        val sec = parseSeconds(display)
        return DeskClockInfo(
            isTimer = isTimer,
            running = running,
            displayTime = display,
            remainSec = sec,
            totalSec = sec.coerceAtLeast(60L),
            label = if (isTimer) (if (running) "正在倒计时" else "已暂停") else (if (running) "正在计时" else "已暂停"),
        )
    }

    fun parseSeconds(timeStr: String): Long {
        val parts = timeStr.replace('：', ':').split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            2 -> parts[0] * 60L + parts[1]
            else -> 0L
        }
    }
}

/** 时钟倒计时/秒表环形表盘视图 */
class ClockDialView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val bgRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(45, 255, 255, 255)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFFF9F0A")
    }
    private val rect = RectF()
    var progress: Float = 0.72f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var accentColor: Int = Color.parseColor("#FFFF9F0A")
        set(value) {
            field = value
            arcPaint.color = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val s = Math.min(width, height).toFloat()
        if (s <= 0f) return
        val sw = 4.5f * density
        bgRingPaint.strokeWidth = sw
        arcPaint.strokeWidth = sw
        val pad = sw / 2f + 1f
        rect.set((width - s) / 2f + pad, (height - s) / 2f + pad, (width + s) / 2f - pad, (height + s) / 2f - pad)
        canvas.drawOval(rect, bgRingPaint)
        canvas.drawArc(rect, -90f, 360f * progress, false, arcPaint)
    }
}

/** 录音机实时振幅跨进程共享通道（录音机进程写入 / SystemUI 进程低开销读取） */
object RecorderAmp {
    private val AMP_FILE = File(Config.BASE_DIR, "rec_amp.txt")
    @Volatile private var lastWriteAt = 0L

    fun writePeak(normalized01: Float) {
        val now = System.currentTimeMillis()
        if (now - lastWriteAt < 55L) return
        lastWriteAt = now
        try {
            Config.BASE_DIR.mkdirs()
            AMP_FILE.writeText("${normalized01.coerceIn(0f, 1f)}:$now")
        } catch (_: Throwable) {}
    }

    fun readRecentPeak(maxAgeMs: Long = 1200L): Float? {
        return try {
            if (!AMP_FILE.exists()) return null
            val parts = AMP_FILE.readText().trim().split(':')
            if (parts.size < 2) return null
            val ts = parts[1].toLongOrNull() ?: return null
            if (System.currentTimeMillis() - ts > maxAgeMs) return null
            parts[0].toFloatOrNull()?.coerceIn(0f, 1f)
        } catch (_: Throwable) {
            null
        }
    }

    fun peakFromPcmBytes(buf: ByteArray, len: Int): Float {
        val n = len.coerceAtMost(buf.size)
        if (n < 2) return 0f
        var maxSample = 0
        var i = 0
        while (i + 1 < n) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val a = abs(sample)
            if (a > maxSample) maxSample = a
            i += 2
        }
        return (maxSample / 18000f).coerceIn(0f, 1f)
    }
}

data class RecorderInfo(
    val running: Boolean,
    val displayTime: String,
    val statusText: String,
    val amplitude: Float,
)

object RecorderSupport {
    private val TIME_RE = Regex("""^\d{1,2}[:：]\d{2}(?::\d{2})?$""")

    fun isRecorderPkg(pkg: String): Boolean =
        pkg == "com.hihonor.soundrecorder" || pkg == "com.android.soundrecorder"

    fun parse(title: String, subtitle: String, rowView: View? = null): RecorderInfo {
        var foundTime = ""
        if (rowView != null) {
            fun walk(v: View) {
                if (foundTime.isNotEmpty()) return
                if (v is Chronometer) {
                    val t = v.text?.toString()?.trim().orEmpty()
                    if (TIME_RE.matches(t)) { foundTime = t; return }
                } else if (v is TextView) {
                    val t = v.text?.toString()?.trim().orEmpty()
                    if (TIME_RE.matches(t)) { foundTime = t; return }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(rowView)
        }
        val full = "$title $subtitle"
        val paused = full.contains("暂停")
        val timeText = foundTime.ifEmpty {
            Regex("""\d{1,2}[:：]\d{2}(?::\d{2})?""").find(full)?.value?.replace('：', ':') ?: "00:00"
        }
        val amp = if (paused) 0.06f else (RecorderAmp.readRecentPeak() ?: 0.35f)
        return RecorderInfo(
            running = !paused,
            displayTime = timeText,
            statusText = if (paused) "录音已暂停" else "正在录音",
            amplitude = amp,
        )
    }
}

/** 录音机动态声波视图 */
class RecorderWaveView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF3B30")
        style = Paint.Style.FILL
    }
    private val bars = FloatArray(22) { 0.14f }
    private val rect = RectF()
    private var phase = 0f

    fun pushSample(amp: Float, running: Boolean) {
        System.arraycopy(bars, 1, bars, 0, bars.size - 1)
        phase += 0.45f
        val v = if (!running) {
            0.10f
        } else {
            val jitter = (Math.sin(phase.toDouble()).toFloat() * 0.14f + 0.14f)
            (amp * 0.85f + jitter).coerceIn(0.12f, 1f)
        }
        bars[bars.size - 1] = v
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val n = bars.size
        val gap = 3f * density
        val barW = ((w - gap * (n - 1)) / n).coerceAtLeast(2f * density)
        val cy = h / 2f
        val r = barW / 2f
        for (i in 0 until n) {
            val bh = (h * 0.88f * bars[i]).coerceAtLeast(barW)
            val x = i * (barW + gap)
            rect.set(x, cy - bh / 2f, x + barW, cy + bh / 2f)
            canvas.drawRoundRect(rect, r, r, barPaint)
        }
    }
}

/** 矢量时钟图标 */
class ClockGlyphDrawable(private val color: Int = Color.parseColor("#FFFF9F0A")) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@ClockGlyphDrawable.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = Math.min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        val r = s * 0.36f
        paint.strokeWidth = s * 0.09f
        canvas.drawCircle(cx, cy, r, paint)
        canvas.drawLine(cx, cy, cx, cy - r * 0.56f, paint)
        canvas.drawLine(cx, cy, cx + r * 0.44f, cy + r * 0.18f, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 矢量录音麦克风图标 */
class RecorderGlyphDrawable(private val color: Int = Color.parseColor("#FFFF3B30")) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@RecorderGlyphDrawable.color
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@RecorderGlyphDrawable.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = Math.min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        stroke.strokeWidth = s * 0.085f
        val micW = s * 0.26f
        val micH = s * 0.44f
        canvas.drawRoundRect(
            RectF(cx - micW / 2f, cy - micH * 0.65f, cx + micW / 2f, cy + micH * 0.35f),
            micW / 2f, micW / 2f, paint,
        )
        val arcR = s * 0.25f
        canvas.drawArc(RectF(cx - arcR, cy - arcR * 0.55f, cx + arcR, cy + arcR * 1.15f), 0f, 180f, false, stroke)
        canvas.drawLine(cx, cy + arcR * 1.15f, cx, cy + arcR * 1.55f, stroke)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; stroke.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; stroke.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
