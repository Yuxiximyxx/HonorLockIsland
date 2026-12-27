package io.github.yuxiximyxx.lockisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView

/**
 * 仿华为 Live View Kit 锁屏沉浸实况窗大卡（v0.7.1 精确定位 + 纯 GPU 底部中心支点弹性变形）：
 * - 显式像素坐标停靠在底部手电筒/相机快捷按钮上方 18dp 处，左右留 16dp 边距，天然避让锁屏时钟、绝不跑偏；
 * - 去掉易裁没的自定义路径裁剪，改用纯 GPU 硬件变换（pivotX=w/2, pivotY=h）从底部胶囊精确锚点弹性展开与收回；
 * - 下滑收起手势走 onInterceptTouchEvent，点击子按钮/亮度滑块/勿扰开关零冲突；
 * - 内容签名去重 + 原地刷新，杜绝 400ms tick 重复 removeAllViews() 导致闪烁或吞点击。
 */
enum class LiveWindowKind {
    FLASHLIGHT, HOTSPOT, DND, CLOCK, RECORDER, MUSIC, NAVI, DELIVERY, GENERIC
}

data class LiveCardModel(
    val id: String,
    val pkg: String,
    val kind: LiveWindowKind,
    val title: String,
    val subtitle: String,
    val badge: String = "",
    val accentColor: Int = Color.parseColor("#FFFF6A00"),
    val iconDrawable: Drawable? = null,
    val albumArt: Bitmap? = null,
    val playing: Boolean = false,
    val progress: Float = -1f,
    val steps: List<String> = emptyList(),
    val activeStep: Int = 0,
    val flashlight: FlashlightInfo? = null,
    val hotspot: HotspotUiState? = null,
    val dnd: DndPolicyState? = null,
    val clock: DeskClockInfo? = null,
    val recorder: RecorderInfo? = null,
    val nav: NavCollapsedInfo? = null,
)

interface LiveWindowActions {
    fun onDismissRequested()
    fun onMusicPlayPause()
    fun onMusicPrev()
    fun onMusicNext()
    fun onMusicCoverTap()
    fun onOpenAppOrNotif(pkg: String)
    fun onFlashlightPercentChanged(percent: Int)
    fun onFlashlightTurnOff()
    fun onHotspotDisable()
    fun onHotspotSettings()
    fun onDndToggle(toggle: DndToggle)
    fun onDndDisable()
    fun onDndSettings()
    fun onClockAction(actionHint: String)
    fun onRecorderAction(actionHint: String)
    fun onApplyGlass(view: View, cornerRadiusPx: Int): Int
    fun getBackplaneColor(): Int
    fun isDarkForeground(): Boolean
}

class LiveGlassCardView(ctx: Context, private val actions: LiveWindowActions) : FrameLayout(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val radiusPx = 26f * density
    private val easeOut = PathInterpolator(0.20f, 0.90f, 0.28f, 1f)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(72, 255, 255, 255)
    }
    private val rect = RectF()
    private var lastGlassSig = ""
    private var glassMode = 0

    // 下滑收起手势状态（通过 onInterceptTouchEvent 仅拦截明确向下滑动，放行全部子控件点击与横向拖动）
    private var downX = 0f
    private var downY = 0f
    private var draggingDismiss = false
    var onDragDismiss: (() -> Unit)? = null

    init {
        setWillNotDraw(false)
        isClickable = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        clipToOutline = true
        updateFallbackColors()
    }

    private fun updateFallbackColors() {
        val bp = actions.getBackplaneColor()
        val darkFg = actions.isDarkForeground()
        val baseR = if (bp == 0) (if (darkFg) 242 else 28) else Color.red(bp)
        val baseG = if (bp == 0) (if (darkFg) 244 else 32) else Color.green(bp)
        val baseB = if (bp == 0) (if (darkFg) 248 else 42) else Color.blue(bp)
        val rawA = Color.alpha(bp).coerceIn(40, 196)
        val a = if (glassMode != 0) rawA.coerceIn(38, 72) else rawA.coerceAtLeast(188)
        bodyPaint.color = Color.argb(a, baseR, baseG, baseB)
        borderPaint.color = if (darkFg) Color.argb(46, 20, 20, 24) else Color.argb(76, 255, 255, 255)
    }

    fun refreshGlass(force: Boolean = false) {
        if (width <= 0 || height <= 0) {
            updateFallbackColors()
            return
        }
        val sig = "${width}x$height:${actions.isDarkForeground()}:${actions.getBackplaneColor()}"
        if (!force && sig == lastGlassSig && glassMode != 0) return
        glassMode = actions.onApplyGlass(this, radiusPx.toInt())
        lastGlassSig = sig
        updateFallbackColors()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post { refreshGlass(force = true) }
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radiusPx, radiusPx, bodyPaint)
        super.onDraw(canvas)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                draggingDismiss = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (dy > touchSlop && dy > Math.abs(dx) * 1.25f) {
                    draggingDismiss = true
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingDismiss = false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                draggingDismiss = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.rawY - downY
                if (!draggingDismiss && dy > touchSlop) {
                    draggingDismiss = true
                }
                if (draggingDismiss) {
                    val clamped = dy.coerceAtLeast(0f)
                    val p = (clamped / (160f * density)).coerceIn(0f, 1f)
                    translationY = clamped * 0.72f
                    scaleX = 1f - 0.06f * p
                    scaleY = 1f - 0.06f * p
                    alpha = 1f - 0.35f * p
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingDismiss) {
                    val dy = ev.rawY - downY
                    draggingDismiss = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP && dy > 52f * density) {
                        onDragDismiss?.invoke()
                    } else {
                        animate()
                            .translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(200L).setInterpolator(easeOut).start()
                    }
                    return true
                }
            }
        }
        return true
    }
}

class LiveWindowPanel(
    private val ctx: Context,
    private val actions: LiveWindowActions,
) {
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * density

    private val openInterp = PathInterpolator(0.18f, 0.96f, 0.26f, 1f)
    private val closeInterp = PathInterpolator(0.32f, 0.04f, 0.22f, 1f)

    val overlayRoot: FrameLayout = FrameLayout(ctx).apply {
        visibility = View.GONE
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        elevation = dpf(16f)
    }

    private val glassCard = LiveGlassCardView(ctx, actions).apply {
        onDragDismiss = { if (isOpen) actions.onDismissRequested() }
    }

    private val contentCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(14))
    }

    // 通用顶栏
    private val headerRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val iconView = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val titleView = TextView(ctx).apply {
        textSize = 15.5f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val subtitleView = TextView(ctx).apply {
        textSize = 12.5f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val badgeView = TextView(ctx).apply {
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(9), dp(3), dp(9), dp(3))
    }

    private val dynamicBody = FrameLayout(ctx)
    private val handleBar = View(ctx)

    // 复用子组件引用（原地更新，绝不每 400ms removeAllViews）
    private var flashlightSlider: FlashlightSliderView? = null
    private var flashlightPctTv: TextView? = null
    private var hotspotSpark: HotspotSparkView? = null
    private var hotspotMetaTv: TextView? = null
    private var dndAlarmsSw: DndSwitchView? = null
    private var dndMediaSw: DndSwitchView? = null
    private var dndRemindersSw: DndSwitchView? = null
    private var recorderWave: RecorderWaveView? = null
    private var recorderTimeTv: TextView? = null
    private var recorderToggleBtn: TextView? = null
    private var clockDial: ClockDialView? = null
    private var clockTimeTv: TextView? = null
    private var clockToggleBtn: TextView? = null
    private var musicCoverIv: ImageView? = null
    private var musicPlayBtn: TextView? = null
    private var navArrowView: TurnArrowView? = null
    private var navDistTv: TextView? = null
    private var navRoadTv: TextView? = null
    private var navMapSlot: FrameLayout? = null
    private var deliveryStepper: StepperView? = null
    private var genericProgress: ProgressLineView? = null

    private var currentKind: LiveWindowKind? = null
    private var lastContentSig = ""
    private var lastAnchorRect = Rect()
    private var lastCardW = 0
    private var lastCardH = 0
    private var lastTargetLeftScreen = 0
    private var lastTargetTopScreen = 0
    private var lastShortcutTopScreen = 0

    var isOpen: Boolean = false
        private set

    init {
        headerRow.addView(iconView, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12) })
        val titleCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(2) })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(badgeView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(8) })

        contentCol.addView(headerRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        contentCol.addView(dynamicBody, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(14) })

        handleBar.background = GradientDrawable().apply {
            cornerRadius = dpf(3f)
            setColor(Color.argb(95, 255, 255, 255))
        }
        contentCol.addView(handleBar, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(12)
        })

        glassCard.addView(contentCol, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        ))

        overlayRoot.addView(
            glassCard,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
            },
        )

        overlayRoot.setOnClickListener {
            if (isOpen) actions.onDismissRequested()
        }
    }

    fun makeOverlayLayoutParams(parent: ViewGroup): ViewGroup.LayoutParams = when (parent) {
        is FrameLayout -> FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        is RelativeLayout -> RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.MATCH_PARENT,
        )
        else -> ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }

    fun getNaviMapContainer(): FrameLayout? = navMapSlot

    fun bind(model: LiveCardModel) {
        val darkFg = actions.isDarkForeground()
        val sig = buildString {
            append(model.id).append('|').append(model.kind).append('|')
            append(model.title).append('|').append(model.subtitle).append('|')
            append(model.badge).append('|').append(model.playing).append('|')
            append(model.progress).append('|').append(model.activeStep).append('|')
            append(darkFg).append('|').append(model.flashlight?.percent).append('|')
            append(model.hotspot?.detail).append('|').append(model.hotspot?.totalBytes).append('|')
            append(model.hotspot?.durationSec).append('|')
            append(model.dnd?.allowAlarms).append(model.dnd?.allowMedia).append(model.dnd?.allowReminders).append('|')
            append(model.clock?.displayTime).append(model.clock?.running).append('|')
            append(model.recorder?.displayTime).append(model.recorder?.running).append('|')
            append(model.nav?.distance).append('|').append(model.nav?.roadName).append('|').append(model.nav?.eta)
        }
        val kindChanged = currentKind != model.kind
        val needWaveTick = model.kind == LiveWindowKind.RECORDER || model.kind == LiveWindowKind.HOTSPOT
        if (!kindChanged && sig == lastContentSig && !needWaveTick) return
        lastContentSig = sig

        val priColor = if (darkFg) Color.argb(242, 20, 20, 24) else Color.WHITE
        val secColor = if (darkFg) Color.argb(176, 28, 28, 34) else Color.argb(208, 255, 255, 255)

        if (titleView.text?.toString() != model.title) titleView.text = model.title
        titleView.setTextColor(priColor)
        if (subtitleView.text?.toString() != model.subtitle) subtitleView.text = model.subtitle
        subtitleView.setTextColor(secColor)
        subtitleView.visibility = if (model.subtitle.isBlank()) View.GONE else View.VISIBLE

        if (model.iconDrawable != null) {
            iconView.setImageDrawable(model.iconDrawable)
            iconView.visibility = View.VISIBLE
        } else {
            iconView.visibility = View.GONE
        }

        if (model.badge.isNotBlank()) {
            if (badgeView.text?.toString() != model.badge) badgeView.text = model.badge
            badgeView.setTextColor(Color.WHITE)
            badgeView.background = GradientDrawable().apply {
                cornerRadius = dpf(12f)
                setColor(Color.argb(220, Color.red(model.accentColor), Color.green(model.accentColor), Color.blue(model.accentColor)))
            }
            badgeView.visibility = View.VISIBLE
        } else {
            badgeView.visibility = View.GONE
        }

        (handleBar.background as? GradientDrawable)?.setColor(
            if (darkFg) Color.argb(72, 24, 24, 28) else Color.argb(102, 255, 255, 255),
        )

        if (kindChanged) {
            currentKind = model.kind
            rebuildDynamicBody(model, priColor, secColor, darkFg)
        } else {
            updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
        }
        glassCard.refreshGlass(force = false)
        if (isOpen && lastShortcutTopScreen > 0) {
            positionCardAboveShortcuts(lastShortcutTopScreen)
        }
    }

    private fun makeActionPill(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dpf(18f)
                setColor(bgColor)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun rebuildDynamicBody(model: LiveCardModel, priColor: Int, secColor: Int, darkFg: Boolean) {
        dynamicBody.removeAllViews()
        flashlightSlider = null
        flashlightPctTv = null
        hotspotSpark = null
        hotspotMetaTv = null
        dndAlarmsSw = null
        dndMediaSw = null
        dndRemindersSw = null
        recorderWave = null
        recorderTimeTv = null
        recorderToggleBtn = null
        clockDial = null
        clockTimeTv = null
        clockToggleBtn = null
        musicCoverIv = null
        musicPlayBtn = null
        navArrowView = null
        navDistTv = null
        navRoadTv = null
        navMapSlot = null
        deliveryStepper = null
        genericProgress = null

        val subtleBtnBg = if (darkFg) Color.argb(34, 20, 20, 24) else Color.argb(46, 255, 255, 255)
        val dangerBg = Color.parseColor("#E6FF3B30")

        when (model.kind) {
            LiveWindowKind.FLASHLIGHT -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val pctRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val lbl = TextView(ctx).apply { text = "左右滑动调节亮度"; textSize = 12f; setTextColor(secColor) }
                val pctTv = TextView(ctx).apply {
                    textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(priColor)
                }
                flashlightPctTv = pctTv
                pctRow.addView(lbl, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                pctRow.addView(pctTv)
                col.addView(pctRow)

                val slider = FlashlightSliderView(ctx).apply {
                    darkForeground = darkFg
                    onProgressChanged = { p ->
                        val pct = (p * 100f).toInt().coerceIn(5, 100)
                        flashlightPctTv?.text = "$pct%"
                        actions.onFlashlightPercentChanged(pct)
                    }
                }
                flashlightSlider = slider
                col.addView(slider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34)).apply {
                    topMargin = dp(8)
                })
                col.addView(
                    makeActionPill("关闭手电筒", dangerBg, Color.WHITE) { actions.onFlashlightTurnOff() },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    },
                )
                dynamicBody.addView(col)
            }

            LiveWindowKind.HOTSPOT -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val spark = HotspotSparkView(ctx)
                hotspotSpark = spark
                col.addView(spark, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))
                val meta = TextView(ctx).apply { textSize = 12f; setTextColor(secColor) }
                hotspotMetaTv = meta
                col.addView(meta, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                })
                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                btnRow.addView(
                    makeActionPill("关闭热点", dangerBg, Color.WHITE) { actions.onHotspotDisable() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
                )
                btnRow.addView(
                    makeActionPill("热点设置 ›", subtleBtnBg, priColor) { actions.onHotspotSettings() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                dynamicBody.addView(col)
            }

            LiveWindowKind.DND -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                fun addToggleRow(label: String, which: DndToggle): DndSwitchView {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    val tv = TextView(ctx).apply { text = label; textSize = 13.5f; setTextColor(priColor) }
                    val sw = DndSwitchView(ctx).apply {
                        this.accentColor = model.accentColor
                        this.darkForeground = darkFg
                    }
                    row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(sw, LinearLayout.LayoutParams(dp(42), dp(24)))
                    row.setOnClickListener {
                        sw.checked = !sw.checked
                        actions.onDndToggle(which)
                    }
                    col.addView(row)
                    return sw
                }
                dndAlarmsSw = addToggleRow("允许闹钟响铃", DndToggle.ALARMS)
                dndMediaSw = addToggleRow("允许媒体内容声音", DndToggle.MEDIA)
                dndRemindersSw = addToggleRow("允许日程提醒", DndToggle.REMINDERS)

                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                btnRow.addView(
                    makeActionPill("关闭免打扰", dangerBg, Color.WHITE) { actions.onDndDisable() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
                )
                btnRow.addView(
                    makeActionPill("免打扰设置 ›", subtleBtnBg, priColor) { actions.onDndSettings() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                })
                dynamicBody.addView(col)
            }

            LiveWindowKind.CLOCK -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val dial = ClockDialView(ctx).apply { accentColor = model.accentColor }
                clockDial = dial
                val timeTv = TextView(ctx).apply {
                    textSize = 28f; typeface = Typeface.DEFAULT_BOLD; setTextColor(priColor)
                }
                clockTimeTv = timeTv
                row.addView(dial, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(14) })
                row.addView(timeTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                col.addView(row)

                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val tBtn = makeActionPill("暂停", subtleBtnBg, priColor) { actions.onClockAction("toggle") }
                clockToggleBtn = tBtn
                btnRow.addView(tBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                btnRow.addView(
                    makeActionPill("关闭", dangerBg, Color.WHITE) { actions.onClockAction("close") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                dynamicBody.addView(col)
            }

            LiveWindowKind.RECORDER -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val wave = RecorderWaveView(ctx)
                recorderWave = wave
                val timeTv = TextView(ctx).apply {
                    textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(priColor)
                }
                recorderTimeTv = timeTv
                col.addView(timeTv)
                col.addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                    topMargin = dp(8)
                })
                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val tBtn = makeActionPill("暂停", subtleBtnBg, priColor) { actions.onRecorderAction("toggle") }
                recorderToggleBtn = tBtn
                btnRow.addView(tBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                btnRow.addView(
                    makeActionPill("结束录音", dangerBg, Color.WHITE) { actions.onRecorderAction("stop") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                dynamicBody.addView(col)
            }

            LiveWindowKind.MUSIC -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val artRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val cover = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dpf(14f))
                        }
                    }
                    clipToOutline = true
                    setOnClickListener { actions.onMusicCoverTap() }
                }
                musicCoverIv = cover
                val tip = TextView(ctx).apply {
                    text = "点按封面进入荣耀音乐锁屏"
                    textSize = 12f
                    setTextColor(secColor)
                }
                artRow.addView(cover, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(14) })
                artRow.addView(tip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                col.addView(artRow)

                val ctrlRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                ctrlRow.addView(
                    makeActionPill("上一曲", subtleBtnBg, priColor) { actions.onMusicPrev() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
                )
                val pBtn = makeActionPill("播放", model.accentColor, Color.WHITE) { actions.onMusicPlayPause() }
                musicPlayBtn = pBtn
                ctrlRow.addView(pBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply { rightMargin = dp(8) })
                ctrlRow.addView(
                    makeActionPill("下一曲", subtleBtnBg, priColor) { actions.onMusicNext() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(ctrlRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                })
                dynamicBody.addView(col)
            }

            LiveWindowKind.NAVI -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val arrow = TurnArrowView(ctx)
                navArrowView = arrow
                val infoCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val dTv = TextView(ctx).apply { textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(priColor) }
                val rTv = TextView(ctx).apply { textSize = 12.5f; setTextColor(secColor) }
                navDistTv = dTv
                navRoadTv = rTv
                infoCol.addView(dTv)
                infoCol.addView(rTv)
                topRow.addView(arrow, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) })
                topRow.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                col.addView(topRow)

                val slot = FrameLayout(ctx).apply {
                    visibility = View.GONE
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dpf(16f))
                        }
                    }
                    clipToOutline = true
                }
                navMapSlot = slot
                col.addView(slot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(176)).apply {
                    topMargin = dp(10)
                })
                col.addView(
                    makeActionPill("打开导航", subtleBtnBg, priColor) { actions.onOpenAppOrNotif(model.pkg) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    },
                )
                dynamicBody.addView(col)
            }

            LiveWindowKind.DELIVERY, LiveWindowKind.GENERIC -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val stepper = StepperView(ctx)
                deliveryStepper = stepper
                col.addView(stepper, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)))
                val line = ProgressLineView(ctx)
                genericProgress = line
                col.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)))
                col.addView(
                    makeActionPill("查看详情", subtleBtnBg, priColor) { actions.onOpenAppOrNotif(model.pkg) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    },
                )
                dynamicBody.addView(col)
            }
        }
        updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
    }

    private fun updateDynamicBodyInPlace(model: LiveCardModel, priColor: Int, secColor: Int, darkFg: Boolean) {
        when (model.kind) {
            LiveWindowKind.FLASHLIGHT -> {
                val info = model.flashlight ?: return
                flashlightSlider?.darkForeground = darkFg
                flashlightSlider?.progress = info.percent / 100f
                flashlightPctTv?.text = "${info.percent}%"
                flashlightPctTv?.setTextColor(priColor)
            }
            LiveWindowKind.HOTSPOT -> {
                val st = model.hotspot ?: return
                hotspotSpark?.setSamples(st.history)
                hotspotMetaTv?.setTextColor(secColor)
                hotspotMetaTv?.text = "实时速率 ${HotspotSupport.formatSpeed(st.speedBps)} · 已共享 ${HotspotSupport.formatBytes(st.totalBytes)} · 时长 ${HotspotSupport.formatDuration(st.durationSec)}"
            }
            LiveWindowKind.DND -> {
                val d = model.dnd ?: return
                dndAlarmsSw?.apply { checked = d.allowAlarms; accentColor = model.accentColor; darkForeground = darkFg }
                dndMediaSw?.apply { checked = d.allowMedia; accentColor = model.accentColor; darkForeground = darkFg }
                dndRemindersSw?.apply { checked = d.allowReminders; accentColor = model.accentColor; darkForeground = darkFg }
            }
            LiveWindowKind.CLOCK -> {
                val ck = model.clock ?: return
                clockTimeTv?.text = ck.displayTime
                clockTimeTv?.setTextColor(priColor)
                clockToggleBtn?.text = if (ck.running) "暂停" else "继续"
                val p = if (ck.totalSec > 0L) (ck.remainSec.toFloat() / ck.totalSec.toFloat()).coerceIn(0f, 1f) else 0.7f
                clockDial?.progress = p
            }
            LiveWindowKind.RECORDER -> {
                val rec = model.recorder ?: return
                recorderTimeTv?.text = rec.displayTime
                recorderTimeTv?.setTextColor(priColor)
                recorderToggleBtn?.text = if (rec.running) "暂停" else "继续"
                recorderWave?.pushSample(rec.amplitude, rec.running)
            }
            LiveWindowKind.MUSIC -> {
                musicCoverIv?.let { iv ->
                    if (model.albumArt != null) iv.setImageBitmap(model.albumArt)
                    else if (model.iconDrawable != null) iv.setImageDrawable(model.iconDrawable)
                }
                musicPlayBtn?.text = if (model.playing) "暂停" else "播放"
            }
            LiveWindowKind.NAVI -> {
                val nav = model.nav
                navArrowView?.apply {
                    maneuver = nav?.maneuver ?: NavTextParser.MANEUVER_STRAIGHT
                    arrowColor = priColor
                }
                navDistTv?.apply {
                    text = nav?.distance?.ifBlank { model.title } ?: model.title
                    setTextColor(priColor)
                }
                navRoadTv?.apply {
                    text = listOfNotNull(nav?.roadName?.takeIf { it.isNotBlank() }, nav?.eta?.takeIf { it.isNotBlank() }).joinToString(" · ")
                    setTextColor(secColor)
                }
            }
            LiveWindowKind.DELIVERY, LiveWindowKind.GENERIC -> {
                if (model.steps.size >= 2) {
                    deliveryStepper?.apply {
                        visibility = View.VISIBLE
                        steps = model.steps
                        activeIndex = model.activeStep
                        accentColor = model.accentColor
                        darkForeground = darkFg
                    }
                    genericProgress?.visibility = View.GONE
                } else if (model.progress >= 0f) {
                    deliveryStepper?.visibility = View.GONE
                    genericProgress?.apply {
                        visibility = View.VISIBLE
                        progress = model.progress
                        accentColor = model.accentColor
                        darkForeground = darkFg
                    }
                } else {
                    deliveryStepper?.visibility = View.GONE
                    genericProgress?.visibility = View.GONE
                }
            }
        }
    }

    /**
     * 显式像素计算大卡位置：停靠在底部手电筒/相机快捷按钮上方 18dp 处，左右各留 16dp。
     * 先同步 measure 出真实高度，绝不依赖未 layout 时的 post 盲算。
     */
    fun positionCardAboveShortcuts(shortcutTopScreenY: Int) {
        val dm = ctx.resources.displayMetrics
        val parent = overlayRoot.parent as? ViewGroup
        val panelW = (parent?.width ?: 0).takeIf { it > 0 } ?: dm.widthPixels
        val panelH = (parent?.height ?: 0).takeIf { it > 0 } ?: dm.heightPixels
        val panelLoc = IntArray(2)
        parent?.getLocationOnScreen(panelLoc)

        val sideMargin = dp(16)
        val cardW = (panelW - sideMargin * 2).coerceAtLeast(dp(240))
        val maxCardH = (panelH * 0.52f).toInt().coerceAtLeast(dp(220))
        glassCard.measure(
            View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST),
        )
        val cardH = glassCard.measuredHeight.coerceIn(dp(120), maxCardH)

        val shortcutTopInPanel = if (shortcutTopScreenY > 0) {
            (shortcutTopScreenY - panelLoc[1]).coerceIn((panelH * 0.55f).toInt(), panelH - dp(36))
        } else {
            panelH - dp(104)
        }
        val minTop = dp(80)
        val maxTop = (panelH - cardH - dp(24)).coerceAtLeast(minTop)
        val targetTop = (shortcutTopInPanel - dp(18) - cardH).coerceIn(minTop, maxTop)

        val lp = (glassCard.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT)
        if (lp.width != cardW || lp.leftMargin != sideMargin || lp.topMargin != targetTop ||
            lp.gravity != (Gravity.TOP or Gravity.START)
        ) {
            lp.width = cardW
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = sideMargin
            lp.topMargin = targetTop
            glassCard.layoutParams = lp
        }

        lastCardW = cardW
        lastCardH = cardH
        lastTargetLeftScreen = panelLoc[0] + sideMargin
        lastTargetTopScreen = panelLoc[1] + targetTop
        lastShortcutTopScreen = shortcutTopScreenY
    }

    /** 纯 GPU 底部中心支点弹性展开：直接从底部胶囊精确坐标缩放到快捷按钮上方停靠位，零路径裁剪、绝不跑偏 */
    fun openFromCapsuleRect(anchorRect: Rect, shortcutTopScreenY: Int) {
        lastAnchorRect.set(anchorRect)
        isOpen = true
        glassCard.animate().cancel()
        overlayRoot.visibility = View.VISIBLE
        overlayRoot.alpha = 1f
        overlayRoot.bringToFront()

        positionCardAboveShortcuts(shortcutTopScreenY)

        val cw = lastCardW.toFloat().coerceAtLeast(dpf(240f))
        val ch = lastCardH.toFloat().coerceAtLeast(dpf(120f))
        val startScaleX = if (anchorRect.width() > 0) (anchorRect.width().toFloat() / cw).coerceIn(0.32f, 0.92f) else 0.55f
        val startScaleY = if (anchorRect.height() > 0) (anchorRect.height().toFloat() / ch).coerceIn(0.18f, 0.65f) else 0.30f
        val startTx = if (anchorRect.width() > 0) {
            (anchorRect.centerX() - (lastTargetLeftScreen + cw / 2f)).coerceIn(-dpf(80f), dpf(80f))
        } else 0f
        val startTy = if (anchorRect.height() > 0) {
            (anchorRect.bottom - (lastTargetTopScreen + ch)).coerceIn(dpf(14f), dpf(150f))
        } else dpf(54f)

        glassCard.pivotX = cw / 2f
        glassCard.pivotY = ch
        glassCard.scaleX = startScaleX
        glassCard.scaleY = startScaleY
        glassCard.translationX = startTx
        glassCard.translationY = startTy
        glassCard.alpha = 0.25f

        glassCard.animate()
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .alpha(1f)
            .setDuration(260L)
            .setInterpolator(openInterp)
            .withEndAction {
                glassCard.refreshGlass(force = true)
            }
            .start()

        glassCard.post { glassCard.refreshGlass(force = true) }
        LockIslandHook.diag(
            "liveWin: open geom card=${lastCardW}x${lastCardH} target=(${lastTargetLeftScreen},${lastTargetTopScreen}) anchor=$anchorRect shortcutTop=$shortcutTopScreenY",
        )
    }

    /** 纯 GPU 双向镜像收拢回底部胶囊锚点 */
    fun closeToCapsuleRect(anchorRect: Rect? = null, onFinished: () -> Unit) {
        if (!isOpen && overlayRoot.visibility != View.VISIBLE) {
            onFinished()
            return
        }
        isOpen = false
        glassCard.animate().cancel()
        val target = anchorRect?.takeIf { it.width() > 0 && it.height() > 0 } ?: lastAnchorRect
        val cw = (glassCard.width.takeIf { it > 0 } ?: lastCardW).toFloat().coerceAtLeast(dpf(240f))
        val ch = (glassCard.height.takeIf { it > 0 } ?: lastCardH).toFloat().coerceAtLeast(dpf(120f))
        val endScaleX = if (target.width() > 0) (target.width().toFloat() / cw).coerceIn(0.32f, 0.92f) else 0.55f
        val endScaleY = if (target.height() > 0) (target.height().toFloat() / ch).coerceIn(0.18f, 0.65f) else 0.30f
        val endTx = if (target.width() > 0) {
            (target.centerX() - (lastTargetLeftScreen + cw / 2f)).coerceIn(-dpf(80f), dpf(80f))
        } else 0f
        val endTy = if (target.height() > 0) {
            (target.bottom - (lastTargetTopScreen + ch)).coerceIn(dpf(14f), dpf(150f))
        } else dpf(54f)

        glassCard.pivotX = cw / 2f
        glassCard.pivotY = ch
        glassCard.animate()
            .scaleX(endScaleX)
            .scaleY(endScaleY)
            .translationX(endTx)
            .translationY(endTy)
            .alpha(0f)
            .setDuration(200L)
            .setInterpolator(closeInterp)
            .withEndAction {
                overlayRoot.visibility = View.GONE
                glassCard.scaleX = 1f
                glassCard.scaleY = 1f
                glassCard.translationX = 0f
                glassCard.translationY = 0f
                glassCard.alpha = 1f
                onFinished()
            }
            .start()
    }

    fun hideImmediate() {
        isOpen = false
        glassCard.animate().cancel()
        overlayRoot.visibility = View.GONE
        glassCard.scaleX = 1f
        glassCard.scaleY = 1f
        glassCard.translationX = 0f
        glassCard.translationY = 0f
        glassCard.alpha = 1f
    }
}
