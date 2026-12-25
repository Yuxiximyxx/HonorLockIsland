package io.github.yuxiximyxx.lockisland

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.view.View

/**
 * 纯 SystemUI 作用域免打扰 / 专注模式实况支持：
 * - 读取 NotificationManager.currentInterruptionFilter & notificationPolicy
 * - 识别荣耀场景（睡眠 / 工作 / 驾车 / 阅读 / 个人 / 自定义 / 免打扰）
 * - 支持在沉浸实况窗大卡内一键切换允许闹钟、允许媒体声音、允许日程提醒，以及一键关闭免打扰
 */
enum class DndToggle { ALARMS, MEDIA, REMINDERS }

data class DndPolicyState(
    val active: Boolean,
    val scenario: String,
    val accentColor: Int,
    val allowAlarms: Boolean,
    val allowMedia: Boolean,
    val allowReminders: Boolean,
    val ruleId: String? = null,
)

object DndSupport {
    fun accentColor(scenario: String): Int = when {
        scenario.contains("睡眠") -> Color.parseColor("#FF5856D6")
        scenario.contains("工作") -> Color.parseColor("#FF0A84FF")
        scenario.contains("驾车") -> Color.parseColor("#FF30D158")
        scenario.contains("阅读") -> Color.parseColor("#FFFF9F0A")
        else -> Color.parseColor("#FF7E6BFF")
    }

    fun read(ctx: Context, notifScenarioHint: String = ""): DndPolicyState {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return DndPolicyState(false, "免打扰", accentColor("免打扰"), true, true, false)
            val filter = nm.currentInterruptionFilter
            val active = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
            if (!active) {
                return DndPolicyState(false, "免打扰", accentColor("免打扰"), true, true, false)
            }
            val policy: NotificationManager.Policy? = try {
                nm.consolidatedNotificationPolicy
            } catch (_: Throwable) {
                try { nm.notificationPolicy } catch (_: Throwable) { null }
            }
            val cats = policy?.priorityCategories ?: 0
            val allowAlarms = (cats and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) != 0
            val allowMedia = (cats and NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA) != 0
            val allowReminders = (cats and NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS) != 0

            val scenario = when {
                notifScenarioHint.contains("睡眠") -> "睡眠"
                notifScenarioHint.contains("工作") -> "工作"
                notifScenarioHint.contains("驾车") -> "驾车"
                notifScenarioHint.contains("阅读") -> "阅读"
                notifScenarioHint.contains("个人") -> "个人"
                notifScenarioHint.isNotBlank() && notifScenarioHint.length <= 10 -> notifScenarioHint
                else -> "免打扰"
            }
            DndPolicyState(
                active = true,
                scenario = scenario,
                accentColor = accentColor(scenario),
                allowAlarms = allowAlarms,
                allowMedia = allowMedia,
                allowReminders = allowReminders,
            )
        } catch (_: Throwable) {
            DndPolicyState(false, "免打扰", accentColor("免打扰"), true, true, false)
        }
    }

    fun toggle(ctx: Context, which: DndToggle): Boolean {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            val cur = nm.notificationPolicy ?: return false
            val flag = when (which) {
                DndToggle.ALARMS -> NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS
                DndToggle.MEDIA -> NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA
                DndToggle.REMINDERS -> NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS
            }
            val newCats = cur.priorityCategories xor flag
            val updated = NotificationManager.Policy(
                newCats,
                cur.priorityCallSenders,
                cur.priorityMessageSenders,
                cur.suppressedVisualEffects,
                cur.priorityConversationSenders,
            )
            nm.notificationPolicy = updated
            true
        } catch (t: Throwable) {
            LockIslandHook.diag("dnd: toggle($which) failed: ${t.message}")
            false
        }
    }

    fun disableDnd(ctx: Context): Boolean {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            true
        } catch (t: Throwable) {
            LockIslandHook.diag("dnd: disable failed: ${t.message}")
            false
        }
    }

    fun openDndSettingsIntent(): Intent = Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** 轻量胶囊开关（用于免打扰大卡快捷项） */
class DndSwitchView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    var checked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var accentColor: Int = Color.parseColor("#FF7E6BFF")
        set(value) {
            field = value
            invalidate()
        }
    var darkForeground: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        trackPaint.color = if (checked) accentColor
        else if (darkForeground) Color.argb(46, 24, 24, 28) else Color.argb(56, 255, 255, 255)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        val pad = 2.5f * density
        val knobR = (h / 2f - pad).coerceAtLeast(2f)
        val cx = if (checked) w - pad - knobR else pad + knobR
        canvas.drawCircle(cx, h / 2f, knobR, thumbPaint)
    }
}

/** 矢量免打扰月亮图标 */
class DndMoonGlyphDrawable(private val color: Int = Color.parseColor("#FF7E6BFF")) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@DndMoonGlyphDrawable.color
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = Math.min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        val r = s * 0.36f
        val outer = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        val cut = Path().apply { addCircle(cx + r * 0.42f, cy - r * 0.24f, r * 0.82f, Path.Direction.CW) }
        outer.op(cut, Path.Op.DIFFERENCE)
        canvas.drawPath(outer, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
