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
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/**
 * 纯 SystemUI 作用域手电筒实况支持（零额外作用域）：
 * - 监听 CameraManager.TorchCallback 获取手电筒开关与多档强度等级（Android 13+ / API 34+）
 * - 支持多档亮度调节（turnOnTorchWithStrengthLevel）与一键关闭（setTorchMode(false)）
 */
data class FlashlightInfo(
    val on: Boolean,
    val level: Int,
    val maxLevel: Int,
    val percent: Int,
    val adjustable: Boolean,
)

object FlashlightSupport {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var started = false
    @Volatile private var cameraMgr: CameraManager? = null
    @Volatile private var cameraId: String? = null
    @Volatile private var torchOn = false
    @Volatile private var maxLevel = 1
    @Volatile private var defaultLevel = 1
    @Volatile private var currentLevel = 1
    @Volatile private var lastPercent = 100
    @Volatile private var lastAppliedAt = 0L
    @Volatile private var listener: (() -> Unit)? = null

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(camId: String, enabled: Boolean) {
            if (cameraId != null && camId != cameraId) return
            if (cameraId == null) cameraId = camId
            torchOn = enabled
            if (enabled) {
                currentLevel = readTorchLevel(camId)
                lastPercent = levelToPercent(currentLevel, maxLevel)
            }
            emit()
        }

        override fun onTorchStrengthLevelChanged(camId: String, newStrengthLevel: Int) {
            if (cameraId != null && camId != cameraId) return
            currentLevel = newStrengthLevel.coerceIn(1, maxLevel.coerceAtLeast(1))
            lastPercent = levelToPercent(currentLevel, maxLevel)
            emit()
        }
    }

    fun ensureStarted(ctx: Context, onChanged: (() -> Unit)? = null) {
        if (onChanged != null) listener = onChanged
        if (started) return
        started = true
        try {
            val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            cameraMgr = mgr
            var pickedId: String? = null
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                pickedId = id
                if (Build.VERSION.SDK_INT >= 33) {
                    maxLevel = (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1).coerceAtLeast(1)
                    defaultLevel = (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: 1).coerceIn(1, maxLevel)
                    currentLevel = defaultLevel
                    lastPercent = levelToPercent(currentLevel, maxLevel)
                }
                if (facing == CameraCharacteristics.LENS_FACING_BACK) break
            }
            cameraId = pickedId
            mgr.registerTorchCallback(torchCallback, mainHandler)
            LockIslandHook.diag("flashlight: ready camera=$cameraId maxLevel=$maxLevel default=$defaultLevel")
        } catch (t: Throwable) {
            LockIslandHook.diag("flashlight: init failed: ${t.message}")
        }
    }

    private fun readTorchLevel(id: String): Int {
        if (Build.VERSION.SDK_INT < 33) return 1
        return try {
            (cameraMgr?.getTorchStrengthLevel(id) ?: defaultLevel).coerceIn(1, maxLevel.coerceAtLeast(1))
        } catch (_: Throwable) {
            defaultLevel
        }
    }

    private fun levelToPercent(lv: Int, max: Int): Int {
        if (max <= 1) return 100
        return ((lv.toFloat() / max.toFloat()) * 100f).toInt().coerceIn(5, 100)
    }

    fun isOn(): Boolean = torchOn

    fun currentInfo(): FlashlightInfo = FlashlightInfo(
        on = torchOn,
        level = currentLevel.coerceIn(1, maxLevel.coerceAtLeast(1)),
        maxLevel = maxLevel.coerceAtLeast(1),
        percent = if (maxLevel > 1) levelToPercent(currentLevel, maxLevel) else 100,
        adjustable = maxLevel > 1 && Build.VERSION.SDK_INT >= 33,
    )

    fun setPercent(percent: Int) {
        val id = cameraId ?: return
        val mgr = cameraMgr ?: return
        val p = percent.coerceIn(5, 100)
        if (maxLevel <= 1 || Build.VERSION.SDK_INT < 33) return
        val targetLv = Math.round((p / 100f) * maxLevel).coerceIn(1, maxLevel)
        val now = System.currentTimeMillis()
        if (targetLv == currentLevel && now - lastAppliedAt < 45L) return
        lastAppliedAt = now
        try {
            mgr.turnOnTorchWithStrengthLevel(id, targetLv)
            torchOn = true
            currentLevel = targetLv
            lastPercent = levelToPercent(targetLv, maxLevel)
            emit()
        } catch (t: Throwable) {
            LockIslandHook.diag("flashlight: setLevel($targetLv) failed: ${t.message}")
        }
    }

    fun turnOff() {
        val id = cameraId ?: return
        val mgr = cameraMgr ?: return
        try {
            mgr.setTorchMode(id, false)
            torchOn = false
            emit()
        } catch (t: Throwable) {
            LockIslandHook.diag("flashlight: turnOff failed: ${t.message}")
        }
    }

    private fun emit() {
        listener?.let { cb -> mainHandler.post { cb() } }
    }
}

/** 手电筒亮度滑块（沉浸大卡内使用，支持横拖无级调光） */
class FlashlightSliderView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 255, 255, 255) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFFC542") }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()
    private val fillRect = RectF()

    var progress: Float = 1f
        set(value) {
            val c = value.coerceIn(0.05f, 1f)
            if (Math.abs(field - c) > 0.002f) {
                field = c
                invalidate()
            }
        }
    var darkForeground: Boolean = false
        set(value) {
            field = value
            trackPaint.color = if (value) Color.argb(38, 24, 24, 28) else Color.argb(48, 255, 255, 255)
            invalidate()
        }
    var onProgressChanged: ((Float) -> Unit)? = null

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val trackH = 12f * density
        val top = (h - trackH) / 2f
        val r = trackH / 2f
        rect.set(0f, top, w, top + trackH)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        val fillW = (w * progress).coerceIn(trackH, w)
        fillRect.set(0f, top, fillW, top + trackH)
        canvas.drawRoundRect(fillRect, r, r, fillPaint)

        val knobR = 9f * density
        val knobX = fillW.coerceIn(knobR, w - knobR)
        canvas.drawCircle(knobX, h / 2f, knobR, knobPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        if (w <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val p = (event.x / w).coerceIn(0.05f, 1f)
                progress = p
                onProgressChanged?.invoke(p)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/** 矢量手电筒实况图标 */
class FlashlightGlyphDrawable(private val color: Int = Color.parseColor("#FFFFC542")) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@FlashlightGlyphDrawable.color
        style = Paint.Style.FILL
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = Color.argb(145, Color.red(this@FlashlightGlyphDrawable.color), Color.green(this@FlashlightGlyphDrawable.color), Color.blue(this@FlashlightGlyphDrawable.color))
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.centerX().toFloat()
        // 顶部光束扇形
        val beam = Path().apply {
            moveTo(cx - w * 0.24f, b.top + h * 0.14f)
            lineTo(cx + w * 0.24f, b.top + h * 0.14f)
            lineTo(cx + w * 0.16f, b.top + h * 0.30f)
            lineTo(cx - w * 0.16f, b.top + h * 0.30f)
            close()
        }
        canvas.drawPath(beam, beamPaint)
        // 灯头 + 手柄
        val head = RectF(cx - w * 0.19f, b.top + h * 0.32f, cx + w * 0.19f, b.top + h * 0.48f)
        canvas.drawRoundRect(head, w * 0.06f, w * 0.06f, paint)
        val body = RectF(cx - w * 0.12f, b.top + h * 0.45f, cx + w * 0.12f, b.top + h * 0.86f)
        canvas.drawRoundRect(body, w * 0.07f, w * 0.07f, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; beamPaint.alpha = (alpha * 0.56f).toInt() }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; beamPaint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
