package io.github.yuxiximyxx.lockisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.widget.TextView

/**
 * 仿华为 Live View Kit 锁屏沉浸实况窗大卡（纯 Kotlin + 荣耀原生真液态玻璃）：
 * - 复用 v0.6.8 动态 setLayerBackdrop 规则，保证普通锁屏采壁纸、音乐锁屏采封面背景
 * - 支持：手电筒调光、个人热点实时速率、免打扰快捷开关、时钟倒计时/秒表、录音实时声波、
 *   音乐大封面播控、导航转向/沉浸地图容器、外卖配送进度与外部实况通道
 * - 从底部胶囊精确锚点水滴变形展开，下滑跟手收起回底部胶囊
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
    private val radiusPx = 26f * density
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(66, 255, 255, 255)
    }
    private val rect = RectF()
    private var lastGlassSig = ""
    private var glassMode = 0

    init {
        setWillNotDraw(false)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        clipToOutline = true
    }

    fun refreshGlass(force: Boolean = false) {
        if (width <= 0 || height <= 0) return
        val sig = "${width}x$height:${actions.isDarkForeground()}:${actions.getBackplaneColor()}"
        if (!force && sig == lastGlassSig && glassMode != 0) return
        glassMode = actions.onApplyGlass(this, radiusPx.toInt())
        lastGlassSig = sig
        val bp = actions.getBackplaneColor()
        val rawA = Color.alpha(bp).coerceIn(32, 168)
        val a = if (glassMode != 0) rawA.coerceAtMost(38) else rawA.coerceAtLeast(145)
        bodyPaint.color = Color.argb(a, Color.red(bp), Color.green(bp), Color.blue(bp))
        borderPaint.color = if (actions.isDarkForeground()) Color.argb(44, 24, 24, 28) else Color.argb(66, 255, 255, 255)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post { refreshGlass(force = false) }
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radiusPx, radiusPx, bodyPaint)
        super.onDraw(canvas)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)
    }
}

class LiveWindowPanel(
    private val ctx: Context,
    private val actions: LiveWindowActions,
) {
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * density

    private val easeOut = PathInterpolator(0.20f, 0.90f, 0.28f, 1f)
    private val easeInOut = PathInterpolator(0.32f, 0.04f, 0.22f, 1f)
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop

    val overlayRoot: FrameLayout = FrameLayout(ctx).apply {
        visibility = View.GONE
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false
    }

    private val dropletHolder = DropletClipLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
    }

    private val glassCard = LiveGlassCardView(ctx, actions)
    private val contentCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(16))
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

    // 动态内容区（按卡片种类切换）
    private val dynamicBody = FrameLayout(ctx)
    private val handleBar = View(ctx)

    // 复用子组件
    private var flashlightSlider: FlashlightSliderView? = null
    private var flashlightPctTv: TextView? = null
    private var hotspotSpark: HotspotSparkView? = null
    private var hotspotMetaTv: TextView? = null
    private var recorderWave: RecorderWaveView? = null
    private var recorderTimeTv: TextView? = null
    private var clockDial: ClockDialView? = null
    private var clockTimeTv: TextView? = null
    private var navMapSlot: FrameLayout? = null

    private var morphAnim: ValueAnimator? = null
    private var dragDownY = 0f
    private var draggingDismiss = false
    private var lastAnchorRect = Rect()
    private var currentKind: LiveWindowKind? = null
    private var currentModel: LiveCardModel? = null
    var isOpen: Boolean = false
        private set

    init {
        // 顶部图标 + 标题 + 徽章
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

        // 底部下拉提示条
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
        dropletHolder.addView(glassCard, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        ))

        overlayRoot.addView(dropletHolder, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            leftMargin = dp(18)
            rightMargin = dp(18)
        })

        // 点击遮罩空白处收起
        overlayRoot.setOnClickListener {
            if (isOpen) actions.onDismissRequested()
        }
        glassCard.setOnTouchListener { _, ev -> handleCardDragTouch(ev) }
    }

    fun getNaviMapContainer(): FrameLayout? = navMapSlot

    fun bind(model: LiveCardModel) {
        currentModel = model
        val darkFg = actions.isDarkForeground()
        val priColor = if (darkFg) Color.argb(242, 20, 20, 24) else Color.WHITE
        val secColor = if (darkFg) Color.argb(176, 28, 28, 34) else Color.argb(205, 255, 255, 255)

        titleView.text = model.title
        titleView.setTextColor(priColor)
        subtitleView.text = model.subtitle
        subtitleView.setTextColor(secColor)
        subtitleView.visibility = if (model.subtitle.isBlank()) View.GONE else View.VISIBLE

        if (model.iconDrawable != null) {
            iconView.setImageDrawable(model.iconDrawable)
            iconView.visibility = View.VISIBLE
        } else {
            iconView.visibility = View.GONE
        }

        if (model.badge.isNotBlank()) {
            badgeView.text = model.badge
            badgeView.setTextColor(Color.WHITE)
            badgeView.background = GradientDrawable().apply {
                cornerRadius = dpf(12f)
                setColor(Color.argb(215, Color.red(model.accentColor), Color.green(model.accentColor), Color.blue(model.accentColor)))
            }
            badgeView.visibility = View.VISIBLE
        } else {
            badgeView.visibility = View.GONE
        }

        (handleBar.background as? GradientDrawable)?.setColor(
            if (darkFg) Color.argb(72, 24, 24, 28) else Color.argb(96, 255, 255, 255),
        )

        if (currentKind != model.kind) {
            currentKind = model.kind
            rebuildDynamicBody(model, priColor, secColor, darkFg)
        } else {
            updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
        }
        glassCard.refreshGlass(force = false)
    }

    private fun makeActionPill(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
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
        recorderWave = null
        recorderTimeTv = null
        clockDial = null
        clockTimeTv = null
        navMapSlot = null

        val subtleBtnBg = if (darkFg) Color.argb(32, 20, 20, 24) else Color.argb(42, 255, 255, 255)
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
                updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
            }

            LiveWindowKind.HOTSPOT -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val spark = HotspotSparkView(ctx)
                hotspotSpark = spark
                col.addView(spark, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58)))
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
                updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
            }

            LiveWindowKind.DND -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val dnd = model.dnd
                fun addToggleRow(label: String, checked: Boolean, which: DndToggle) {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    val tv = TextView(ctx).apply { text = label; textSize = 13.5f; setTextColor(priColor) }
                    val sw = DndSwitchView(ctx).apply {
                        this.checked = checked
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
                }
                addToggleRow("允许闹钟响铃", dnd?.allowAlarms ?: true, DndToggle.ALARMS)
                addToggleRow("允许媒体内容声音", dnd?.allowMedia ?: true, DndToggle.MEDIA)
                addToggleRow("允许日程提醒", dnd?.allowReminders ?: false, DndToggle.REMINDERS)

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
                    textSize = 28f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(priColor)
                }
                clockTimeTv = timeTv
                row.addView(dial, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(14) })
                row.addView(timeTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                col.addView(row)

                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val toggleLabel = if (model.clock?.running == true) "暂停" else "继续"
                btnRow.addView(
                    makeActionPill(toggleLabel, subtleBtnBg, priColor) { actions.onClockAction("toggle") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
                )
                btnRow.addView(
                    makeActionPill("关闭", dangerBg, Color.WHITE) { actions.onClockAction("close") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                dynamicBody.addView(col)
                updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
            }

            LiveWindowKind.RECORDER -> {
                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val wave = RecorderWaveView(ctx)
                recorderWave = wave
                val timeTv = TextView(ctx).apply {
                    textSize = 24f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(priColor)
                }
                recorderTimeTv = timeTv
                col.addView(timeTv)
                col.addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                    topMargin = dp(8)
                })
                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val toggleLabel = if (model.recorder?.running == true) "暂停" else "继续"
                btnRow.addView(
                    makeActionPill(toggleLabel, subtleBtnBg, priColor) { actions.onRecorderAction("toggle") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
                )
                btnRow.addView(
                    makeActionPill("结束录音", dangerBg, Color.WHITE) { actions.onRecorderAction("stop") },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                dynamicBody.addView(col)
                updateDynamicBodyInPlace(model, priColor, secColor, darkFg)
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
                    if (model.albumArt != null) setImageBitmap(model.albumArt)
                    else if (model.iconDrawable != null) setImageDrawable(model.iconDrawable)
                    setOnClickListener { actions.onMusicCoverTap() }
                }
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
                ctrlRow.addView(
                    makeActionPill(if (model.playing) "暂停" else "播放", model.accentColor, Color.WHITE) { actions.onMusicPlayPause() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply { rightMargin = dp(8) },
                )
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
                val nav = model.nav
                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val arrow = TurnArrowView(ctx).apply {
                    maneuver = nav?.maneuver ?: NavTextParser.MANEUVER_STRAIGHT
                    arrowColor = priColor
                }
                val infoCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                infoCol.addView(TextView(ctx).apply {
                    text = nav?.distance?.ifBlank { model.title } ?: model.title
                    textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(priColor)
                })
                infoCol.addView(TextView(ctx).apply {
                    text = listOfNotNull(nav?.roadName?.takeIf { it.isNotBlank() }, nav?.eta?.takeIf { it.isNotBlank() }).joinToString(" · ")
                    textSize = 12.5f; setTextColor(secColor)
                })
                topRow.addView(arrow, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) })
                topRow.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                col.addView(topRow)

                // 沉浸地图投屏槽（仅当用户开启沉浸导航且高德/百度成功返回 SurfacePackage 时可见）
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
                col.addView(slot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)).apply {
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
                if (model.steps.size >= 2) {
                    val stepper = StepperView(ctx).apply {
                        steps = model.steps
                        activeIndex = model.activeStep
                        accentColor = model.accentColor
                        darkForeground = darkFg
                    }
                    col.addView(stepper, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)))
                } else if (model.progress >= 0f) {
                    val line = ProgressLineView(ctx).apply {
                        progress = model.progress
                        accentColor = model.accentColor
                        darkForeground = darkFg
                    }
                    col.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)))
                }
                col.addView(
                    makeActionPill("查看详情", subtleBtnBg, priColor) { actions.onOpenAppOrNotif(model.pkg) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    },
                )
                dynamicBody.addView(col)
            }
        }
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
                hotspotMetaTv?.text = "实时速率 ${HotspotSupport.formatSpeed(st.speedBps)} · 本次已共享 ${HotspotSupport.formatBytes(st.totalBytes)} · 时长 ${HotspotSupport.formatDuration(st.durationSec)}"
            }
            LiveWindowKind.CLOCK -> {
                val ck = model.clock ?: return
                clockTimeTv?.text = ck.displayTime
                clockTimeTv?.setTextColor(priColor)
                val p = if (ck.totalSec > 0L) (ck.remainSec.toFloat() / ck.totalSec.toFloat()).coerceIn(0f, 1f) else 0.7f
                clockDial?.progress = p
            }
            LiveWindowKind.RECORDER -> {
                val rec = model.recorder ?: return
                recorderTimeTv?.text = rec.displayTime
                recorderTimeTv?.setTextColor(priColor)
                recorderWave?.pushSample(rec.amplitude, rec.running)
            }
            LiveWindowKind.MUSIC, LiveWindowKind.DND, LiveWindowKind.NAVI, LiveWindowKind.DELIVERY, LiveWindowKind.GENERIC -> {
                rebuildDynamicBody(model, priColor, secColor, darkFg)
            }
        }
    }

    /** 从底部胶囊锚点水滴变形展开 */
    fun openFromCapsuleRect(anchorRect: Rect) {
        lastAnchorRect.set(anchorRect)
        isOpen = true
        morphAnim?.cancel()
        overlayRoot.visibility = View.VISIBLE
        overlayRoot.alpha = 1f
        dropletHolder.visibility = View.VISIBLE
        dropletHolder.translationY = 0f
        dropletHolder.scaleX = 1f
        dropletHolder.scaleY = 1f
        dropletHolder.alpha = 1f
        dropletHolder.clearMorphClip()

        dropletHolder.post {
            glassCard.refreshGlass(force = true)
            val cardLoc = IntArray(2)
            dropletHolder.getLocationOnScreen(cardLoc)
            val cw = dropletHolder.width.toFloat().coerceAtLeast(1f)
            val ch = dropletHolder.height.toFloat().coerceAtLeast(1f)
            val startLeft = (anchorRect.left - cardLoc[0]).toFloat().coerceIn(0f, cw * 0.4f)
            val startRight = (anchorRect.right - cardLoc[0]).toFloat().coerceIn(cw * 0.6f, cw)
            val startH = anchorRect.height().toFloat().coerceIn(dpf(42f), ch)
            val startDy = ((anchorRect.centerY() - (cardLoc[1] + ch / 2f))).coerceIn(-dpf(360f), dpf(420f))

            morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = easeOut
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    val l = startLeft * (1f - t)
                    val r = startRight + (cw - startRight) * t
                    val curH = startH + (ch - startH) * t
                    val top = (ch - curH) / 2f
                    val rad = (startH / 2f) + (dpf(26f) - startH / 2f) * t
                    dropletHolder.translationY = startDy * (1f - t)
                    dropletHolder.setMorphClip(l, top, r, top + curH, rad, (78 * (1f - t * 0.3f)).toInt())
                    contentCol.alpha = ((t - 0.15f) / 0.85f).coerceIn(0f, 1f)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        dropletHolder.translationY = 0f
                        dropletHolder.clearMorphClip()
                        contentCol.alpha = 1f
                    }
                })
                start()
            }
        }
    }

    /** 双向镜像收起回底部胶囊锚点 */
    fun closeToCapsuleRect(anchorRect: Rect? = null, onFinished: () -> Unit) {
        if (!isOpen && overlayRoot.visibility != View.VISIBLE) {
            onFinished()
            return
        }
        isOpen = false
        morphAnim?.cancel()
        val target = anchorRect ?: lastAnchorRect
        val cardLoc = IntArray(2)
        dropletHolder.getLocationOnScreen(cardLoc)
        val cw = dropletHolder.width.toFloat().coerceAtLeast(1f)
        val ch = dropletHolder.height.toFloat().coerceAtLeast(1f)
        val endLeft = (target.left - cardLoc[0]).toFloat().coerceIn(0f, cw * 0.4f)
        val endRight = (target.right - cardLoc[0]).toFloat().coerceIn(cw * 0.6f, cw)
        val endH = target.height().toFloat().coerceIn(dpf(42f), ch)
        val startDy = dropletHolder.translationY
        val endDy = (target.centerY() - (cardLoc[1] + ch / 2f)).coerceIn(-dpf(360f), dpf(420f))

        morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230L
            interpolator = easeInOut
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val l = endLeft * t
                val r = cw + (endRight - cw) * t
                val curH = ch + (endH - ch) * t
                val top = (ch - curH) / 2f
                val rad = dpf(26f) + (endH / 2f - dpf(26f)) * t
                dropletHolder.translationY = startDy + (endDy - startDy) * t
                dropletHolder.alpha = (1f - t * 0.85f).coerceIn(0f, 1f)
                dropletHolder.setMorphClip(l, top, r, top + curH, rad, (64 * (1f - t)).toInt())
                contentCol.alpha = (1f - t * 1.4f).coerceIn(0f, 1f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    overlayRoot.visibility = View.GONE
                    dropletHolder.clearMorphClip()
                    dropletHolder.translationY = 0f
                    dropletHolder.alpha = 1f
                    contentCol.alpha = 1f
                    onFinished()
                }
            })
            start()
        }
    }

    fun hideImmediate() {
        isOpen = false
        morphAnim?.cancel()
        overlayRoot.visibility = View.GONE
        dropletHolder.clearMorphClip()
        dropletHolder.translationY = 0f
        dropletHolder.alpha = 1f
        contentCol.alpha = 1f
    }

    private fun handleCardDragTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragDownY = ev.rawY
                draggingDismiss = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.rawY - dragDownY
                if (!draggingDismiss && dy > touchSlop) {
                    draggingDismiss = true
                }
                if (draggingDismiss) {
                    val clamped = dy.coerceAtLeast(0f)
                    val p = (clamped / dpf(160f)).coerceIn(0f, 1f)
                    dropletHolder.translationY = clamped * 0.72f
                    dropletHolder.scaleX = 1f - 0.06f * p
                    dropletHolder.scaleY = 1f - 0.06f * p
                    dropletHolder.alpha = 1f - 0.35f * p
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingDismiss) {
                    val dy = ev.rawY - dragDownY
                    draggingDismiss = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP && dy > dpf(54f)) {
                        actions.onDismissRequested()
                    } else {
                        dropletHolder.animate()
                            .translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(200L).setInterpolator(easeOut).start()
                    }
                    return true
                }
            }
        }
        return false
    }
}
