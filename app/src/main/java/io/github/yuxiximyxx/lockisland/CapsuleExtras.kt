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
import android.widget.FrameLayout

/**
 * 水滴形态裁剪容器（用于底部胶囊 ↔ 沉浸实况窗大卡的连贯形态变形）。
 */
class DropletClipLayout(ctx: Context) : FrameLayout(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val morphClip = Path()
    private val clipRect = RectF()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        color = Color.argb(64, 255, 255, 255)
    }
    private var clipEnabled = false

    init {
        setWillNotDraw(false)
    }

    fun setMorphClip(left: Float, top: Float, right: Float, bottom: Float, radiusPx: Float, rimAlpha: Int = 64) {
        clipEnabled = true
        clipRect.set(left, top, right, bottom)
        morphClip.reset()
        morphClip.addRoundRect(clipRect, radiusPx, radiusPx, Path.Direction.CW)
        rimPaint.color = Color.argb(rimAlpha.coerceIn(0, 255), 255, 255, 255)
        invalidate()
    }

    fun clearMorphClip() {
        if (clipEnabled) {
            clipEnabled = false
            morphClip.reset()
            invalidate()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!clipEnabled || morphClip.isEmpty) {
            super.dispatchDraw(canvas)
            return
        }
        val save = canvas.save()
        canvas.clipPath(morphClip)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
        canvas.drawPath(morphClip, rimPaint)
    }
}

/** 胶囊双侧弧形装饰括号（bracketStyle == 1） */
class CapsuleBracketView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(120, 255, 255, 255)
    }
    private val rect = RectF()

    fun setDarkForeground(dark: Boolean) {
        paint.color = if (dark) Color.argb(110, 24, 24, 28) else Color.argb(128, 255, 255, 255)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = 1.5f * density
        val r = (h - pad * 2f) / 2f
        // 左侧弧
        rect.set(pad, pad, pad + r * 2f, h - pad)
        canvas.drawArc(rect, 118f, 124f, false, paint)
        // 右侧弧
        rect.set(w - pad - r * 2f, pad, w - pad, h - pad)
        canvas.drawArc(rect, -62f, 124f, false, paint)
    }
}

/** 胶囊四角短框装饰（bracketStyle == 2） */
class CapsuleCornerBracketView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(128, 255, 255, 255)
    }
    private val path = Path()

    fun setDarkForeground(dark: Boolean) {
        paint.color = if (dark) Color.argb(110, 24, 24, 28) else Color.argb(132, 255, 255, 255)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = 2f * density
        val len = 8f * density
        val r = 6f * density
        path.reset()
        // 左上
        path.moveTo(pad, pad + len)
        path.lineTo(pad, pad + r)
        path.quadTo(pad, pad, pad + r, pad)
        path.lineTo(pad + len, pad)
        // 右上
        path.moveTo(w - pad - len, pad)
        path.lineTo(w - pad - r, pad)
        path.quadTo(w - pad, pad, w - pad, pad + r)
        path.lineTo(w - pad, pad + len)
        // 左下
        path.moveTo(pad, h - pad - len)
        path.lineTo(pad, h - pad - r)
        path.quadTo(pad, h - pad, pad + r, h - pad)
        path.lineTo(pad + len, h - pad)
        // 右下
        path.moveTo(w - pad - len, h - pad)
        path.lineTo(w - pad - r, h - pad)
        path.quadTo(w - pad, h - pad, w - pad, h - pad - r)
        path.lineTo(w - pad, h - pad - len)
        canvas.drawPath(path, paint)
    }
}

/** 多通知聚合卡的层叠应用图标 Drawable（最多叠绘 3 枚最近通知图标） */
class NotificationStackDrawable(private val icons: List<Drawable>) : Drawable() {
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 255, 255, 255)
        style = Paint.Style.STROKE
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0 || icons.isEmpty()) return
        val shown = icons.take(3)
        if (shown.size == 1) {
            shown[0].setBounds(b.left, b.top, b.right, b.bottom)
            shown[0].draw(canvas)
            return
        }
        val itemSize = (Math.min(w, h) * 0.72f).toInt().coerceAtLeast(1)
        val stepX = ((w - itemSize) / (shown.size - 1).coerceAtLeast(1)).coerceAtMost(itemSize / 2)
        val stepY = ((h - itemSize) / (shown.size - 1).coerceAtLeast(1)).coerceAtMost(itemSize / 4)
        ringPaint.strokeWidth = (itemSize * 0.055f).coerceAtLeast(1.2f)
        for (i in shown.indices.reversed()) {
            val left = b.left + i * stepX
            val top = b.top + (shown.size - 1 - i) * stepY
            val d = shown[i]
            val clip = Path().apply {
                addRoundRect(
                    RectF(left.toFloat(), top.toFloat(), (left + itemSize).toFloat(), (top + itemSize).toFloat()),
                    itemSize * 0.28f, itemSize * 0.28f, Path.Direction.CW,
                )
            }
            val save = canvas.save()
            canvas.clipPath(clip)
            d.setBounds(left, top, left + itemSize, top + itemSize)
            d.draw(canvas)
            canvas.restoreToCount(save)
            canvas.drawPath(clip, ringPaint)
        }
    }

    override fun setAlpha(alpha: Int) { icons.forEach { it.alpha = alpha } }
    override fun setColorFilter(cf: ColorFilter?) { icons.forEach { it.colorFilter = cf } }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 配送/进度阶段节点条 */
class StepperView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 255, 255, 255)
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF6A00")
        strokeWidth = 3.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * density
        textAlign = Paint.Align.CENTER
        color = Color.argb(200, 255, 255, 255)
    }

    var steps: List<String> = listOf("已接单", "制作中", "配送中", "已送达")
        set(value) { field = if (value.size >= 2) value else field; invalidate() }
    var activeIndex: Int = 2
        set(value) { field = value.coerceAtLeast(0); invalidate() }
    var accentColor: Int = Color.parseColor("#FFFF6A00")
        set(value) { field = value; activePaint.color = value; invalidate() }
    var darkForeground: Boolean = false
        set(value) {
            field = value
            trackPaint.color = if (value) Color.argb(42, 24, 24, 28) else Color.argb(56, 255, 255, 255)
            textPaint.color = if (value) Color.argb(185, 24, 24, 28) else Color.argb(205, 255, 255, 255)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || steps.size < 2) return
        val n = steps.size
        val padX = 22f * density
        val lineY = 10f * density
        val span = (w - padX * 2f).coerceAtLeast(1f)
        val stepW = span / (n - 1)
        val cur = activeIndex.coerceIn(0, n - 1)

        canvas.drawLine(padX, lineY, w - padX, lineY, trackPaint)
        if (cur > 0) {
            canvas.drawLine(padX, lineY, padX + stepW * cur, lineY, activePaint)
        }
        for (i in 0 until n) {
            val cx = padX + stepW * i
            val done = i <= cur
            dotPaint.color = if (done) accentColor else trackPaint.color
            canvas.drawCircle(cx, lineY, if (i == cur) 5.2f * density else 3.8f * density, dotPaint)
            canvas.drawText(steps[i], cx, lineY + 18f * density, textPaint)
        }
    }
}

/** 胶囊/实况大卡线性进度条 */
class ProgressLineView(ctx: Context) : View(ctx) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(52, 255, 255, 255) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFF6A00") }
    private val rect = RectF()
    var progress: Float = 0.5f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var accentColor: Int = Color.parseColor("#FFFF6A00")
        set(value) { field = value; fillPaint.color = value; invalidate() }
    var darkForeground: Boolean = false
        set(value) {
            field = value
            trackPaint.color = if (value) Color.argb(40, 24, 24, 28) else Color.argb(52, 255, 255, 255)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)
        val fw = (w * progress).coerceIn(h, w)
        rect.set(0f, 0f, fw, h)
        canvas.drawRoundRect(rect, r, r, fillPaint)
    }
}

/** 导航转向矢量箭头视图 */
class TurnArrowView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    var maneuver: Int = NavTextParser.MANEUVER_STRAIGHT
        set(value) { field = value; invalidate() }
    var arrowColor: Int = Color.WHITE
        set(value) { field = value; paint.color = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val s = Math.min(width, height).toFloat()
        if (s <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        paint.strokeWidth = (s * 0.11f).coerceAtLeast(2.5f)
        path.reset()
        when (maneuver) {
            NavTextParser.MANEUVER_LEFT -> {
                path.moveTo(cx + s * 0.14f, cy + s * 0.30f)
                path.lineTo(cx + s * 0.14f, cy - s * 0.04f)
                path.quadTo(cx + s * 0.14f, cy - s * 0.16f, cx, cy - s * 0.16f)
                path.lineTo(cx - s * 0.24f, cy - s * 0.16f)
                path.moveTo(cx - s * 0.12f, cy - s * 0.30f)
                path.lineTo(cx - s * 0.26f, cy - s * 0.16f)
                path.lineTo(cx - s * 0.12f, cy - s * 0.02f)
            }
            NavTextParser.MANEUVER_RIGHT -> {
                path.moveTo(cx - s * 0.14f, cy + s * 0.30f)
                path.lineTo(cx - s * 0.14f, cy - s * 0.04f)
                path.quadTo(cx - s * 0.14f, cy - s * 0.16f, cx, cy - s * 0.16f)
                path.lineTo(cx + s * 0.24f, cy - s * 0.16f)
                path.moveTo(cx + s * 0.12f, cy - s * 0.30f)
                path.lineTo(cx + s * 0.26f, cy - s * 0.16f)
                path.lineTo(cx + s * 0.12f, cy - s * 0.02f)
            }
            NavTextParser.MANEUVER_UTURN -> {
                path.moveTo(cx + s * 0.16f, cy + s * 0.28f)
                path.lineTo(cx + s * 0.16f, cy - s * 0.12f)
                path.arcTo(RectF(cx - s * 0.16f, cy - s * 0.28f, cx + s * 0.16f, cy + s * 0.04f), 0f, -180f, false)
                path.lineTo(cx - s * 0.16f, cy + s * 0.22f)
                path.moveTo(cx - s * 0.28f, cy + s * 0.10f)
                path.lineTo(cx - s * 0.16f, cy + s * 0.24f)
                path.lineTo(cx - s * 0.04f, cy + s * 0.10f)
            }
            NavTextParser.MANEUVER_SLIGHT_LEFT -> {
                path.moveTo(cx + s * 0.10f, cy + s * 0.30f)
                path.lineTo(cx + s * 0.10f, cy + s * 0.02f)
                path.lineTo(cx - s * 0.16f, cy - s * 0.24f)
                path.moveTo(cx - s * 0.18f, cy - s * 0.06f)
                path.lineTo(cx - s * 0.18f, cy - s * 0.26f)
                path.lineTo(cx + s * 0.02f, cy - s * 0.26f)
            }
            NavTextParser.MANEUVER_SLIGHT_RIGHT -> {
                path.moveTo(cx - s * 0.10f, cy + s * 0.30f)
                path.lineTo(cx - s * 0.10f, cy + s * 0.02f)
                path.lineTo(cx + s * 0.16f, cy - s * 0.24f)
                path.moveTo(cx + s * 0.18f, cy - s * 0.06f)
                path.lineTo(cx + s * 0.18f, cy - s * 0.26f)
                path.lineTo(cx - s * 0.02f, cy - s * 0.26f)
            }
            else -> {
                path.moveTo(cx, cy + s * 0.30f)
                path.lineTo(cx, cy - s * 0.26f)
                path.moveTo(cx - s * 0.18f, cy - s * 0.08f)
                path.lineTo(cx, cy - s * 0.28f)
                path.lineTo(cx + s * 0.18f, cy - s * 0.08f)
            }
        }
        canvas.drawPath(path, paint)
    }
}
