package io.github.yuxiximyxx.lockisland

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * 荣耀锁屏岛 v0.1.0（探针+第一版）。
 * 已实证类名（HonorShadeClock 反编译核实）：NotificationPanelView、
 * NotificationStackScrollLayout、StatusBarStateControllerImpl.setState
 * 状态值 0=SHADE 1=KEYGUARD 2=SHADE_LOCKED 3=FS_USRSW。
 * 锁屏通知容器/快捷区结构靠运行时探针转储（lockisland_probe.log），不猜。
 * 岛挂在面板底部覆盖层；通知数据从通知栈行反射取 StatusBarNotification；
 * 隐藏原列表可开关回退；异常全回退原锁屏。
 */
class LockIslandHook : IXposedHookLoadPackage {
    companion object {
        private const val TAG = "[LockIsland]"
        private val LOG_FILE = File("/sdcard/Download/lockisland_probe.log")
        const val PANEL_CLASS = "com.android.systemui.statusbar.phone.NotificationPanelView"
        const val STACK_CLASS = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
        const val STATE_CLASS = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
        @Volatile var statusBarState = -1
        fun diag(msg: String) {
            try { XposedBridge.log("$TAG $msg") } catch (t: Throwable) {}
            try { synchronized(LOG_FILE) { LOG_FILE.appendText("$TAG $msg\n") } } catch (t: Throwable) {}
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.systemui") return
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded ===")
        // 状态门控
        try {
            val cls = XposedHelpers.findClass(STATE_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(cls, "setState", Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        // 进入 KEYGUARD 同步预隐藏，赶在亮屏首帧渲染前
                        Island.onStateEntering(p.args[0] as Int)
                    }
                    override fun afterHookedMethod(p: MethodHookParam) {
                        statusBarState = p.args[0] as Int
                        Island.onStateChanged()
                    }
                })
            diag("probe: state controller hooked")
        } catch (t: Throwable) { diag("probe: state controller missing: ${t.message}") }
        // 通知栈挂载点
        try {
            val stackCls = XposedHelpers.findClass(STACK_CLASS, lpparam.classLoader)
            diag("probe: stack class found")
            XposedHelpers.findAndHookMethod(stackCls, "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val stack = p.thisObject as? ViewGroup ?: return
                        Island.attach(stack)
                    }
                })
        } catch (t: Throwable) { diag("probe: stack class missing: ${t.message}") }
        try {
            XposedHelpers.findClass(PANEL_CLASS, lpparam.classLoader)
            diag("probe: panel class found")
        } catch (t: Throwable) { diag("probe: panel class missing: ${t.message}") }
    }
}

private data class NotifItem(val sbn: StatusBarNotification) {
    val title: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
    val text: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
}

private object Island {
    private val controllers = WeakHashMap<ViewGroup, Controller>()
    fun onStateEntering(state: Int) {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.preHide(state) }
    }
    fun onStateChanged() {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.applyGate() }
    }
    fun attach(stack: ViewGroup) {
        synchronized(controllers) {
            if (controllers.containsKey(stack)) return
            try {
                val c = Controller(stack)
                controllers[stack] = c
                c.start()
                LockIslandHook.diag("island attached to stack parent chain")
            } catch (t: Throwable) {
                LockIslandHook.diag("attach failed: ${t.javaClass.name}: ${t.message}")
            }
        }
    }

    private class Controller(private val stack: ViewGroup) {
        private val ctx: Context = stack.context
        private val handler = Handler(Looper.getMainLooper())
        private var root: FrameLayout? = null
        private var capsuleTitle: TextView? = null
        private var capsuleSub: TextView? = null
        private var badge: TextView? = null
        private var playBtn: TextView? = null
        private var expandedBox: LinearLayout? = null
        private var expandedScroll: ScrollView? = null
        private var expanded = false
        private var weHidStack = false // 只恢复自己藏过的，绝不无条件设 VISIBLE 盖系统判定
        @Volatile private var cachedCfg = Config.Cfg()
        private var expandField: java.lang.reflect.Field? = null
        private var expandFieldSearched = false
        private var probed = false
        private var lastSignature = ""
        private var media: MediaController? = null

        private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

        private fun glass(radius: Int, alpha: Int = 90): GradientDrawable =
            GradientDrawable().apply {
                cornerRadius = dp(radius).toFloat()
                setColor(Color.argb(alpha, 30, 30, 34))
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
            }

        private fun label(text: String, size: Float, bold: Boolean = false): TextView =
            TextView(ctx).apply {
                this.text = text; textSize = size; setTextColor(Color.WHITE)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }

        fun preHide(state: Int) {
            try {
                if (state == 1 && cachedCfg.enabled && cachedCfg.hideOriginal && !expanded &&
                    stack.visibility == View.VISIBLE) {
                    stack.visibility = View.INVISIBLE; weHidStack = true
                }
            } catch (t: Throwable) {}
        }

        fun start() {
            // 绘制前拦截：息屏/亮屏系统重置可见性后，首帧渲染前再藏，防闪现原列表
            try {
                stack.viewTreeObserver.addOnPreDrawListener {
                    if (LockIslandHook.statusBarState == 1 && cachedCfg.enabled &&
                        cachedCfg.hideOriginal && !expanded &&
                        stack.visibility == View.VISIBLE) {
                        stack.visibility = View.INVISIBLE; weHidStack = true
                    }
                    true
                }
            } catch (t: Throwable) {}
            handler.post(object : Runnable {
                override fun run() {
                    try { tick() } catch (t: Throwable) {
                        LockIslandHook.diag("tick failed: ${t.javaClass.name}: ${t.message}")
                    }
                    handler.postDelayed(this, 400)
                }
            })
        }

        private fun panelRoot(): ViewGroup? {
            var v: View? = stack
            var fallback: ViewGroup? = stack.parent as? ViewGroup
            while (v != null) {
                if (v.javaClass.name == LockIslandHook.PANEL_CLASS) return v as ViewGroup
                v = v.parent as? View
            }
            return fallback
        }

        // 面板父容器会拦截锁屏手势吞点击：岛内触摸禁止父级拦截
        private fun guardTouch(v: View) {
            v.isClickable = true
            v.setOnTouchListener { view, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    var par = view.parent
                    while (par != null) {
                        par.requestDisallowInterceptTouchEvent(true)
                        par = par.parent
                    }
                }
                false
            }
        }

        private fun ensureRoot(): FrameLayout? {
            root?.let { if (it.parent != null) return it }
            val panel = panelRoot() ?: return null
            if (!probed) { probed = true; probe(panel) }
            val r = FrameLayout(ctx).apply { isClickable = false; isFocusable = false }
            // 展开列表
            expandedBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            expandedScroll = ScrollView(ctx).apply {
                background = glass(24, 150); visibility = View.GONE
                addView(expandedBox)
            }
            expandedScroll?.let { guardTouch(it) }
            r.addView(expandedScroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(320)).apply {
                gravity = Gravity.BOTTOM; leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(104)
            })
            // 只做胶囊：居中，宽度收在系统原手电/相机快捷钮之间避让
            val capsule = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = glass(32); setPadding(dp(16), dp(8), dp(12), dp(8))
                setOnClickListener { expanded = !expanded; lastSignature = ""; tick() }
            }
            guardTouch(capsule)
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            capsuleTitle = label("", 15f, true)
            capsuleSub = label("", 13f).apply { setTextColor(Color.argb(200, 255, 255, 255)) }
            texts.addView(capsuleTitle); texts.addView(capsuleSub)
            capsule.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            badge = label("", 12f, true).apply {
                gravity = Gravity.CENTER; background = glass(12, 160)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            }
            capsule.addView(badge)
            playBtn = label("⏸", 18f).apply {
                gravity = Gravity.CENTER; visibility = View.GONE
                setPadding(dp(10), 0, dp(4), 0)
                setOnClickListener { togglePlay() }
            }
            playBtn?.let { guardTouch(it) }
            capsule.addView(playBtn)
            r.addView(capsule, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(64)).apply {
                gravity = Gravity.BOTTOM; leftMargin = dp(88); rightMargin = dp(88); bottomMargin = dp(28)
            })
            panel.addView(r, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root = r
            return r
        }

        private fun probe(panel: ViewGroup) {
            try {
                val sb = StringBuilder("probe tree:\n")
                fun walk(v: View, depth: Int) {
                    if (depth > 6) return
                    val n = v.javaClass.name
                    if (depth <= 3 || n.contains("Keyguard") || n.contains("Shortcut") ||
                        n.contains("Affordance") || n.contains("Bottom") || n.contains("Notification")) {
                        sb.append("  ".repeat(depth)).append(n)
                            .append(" id=").append(v.id)
                            .append(" vis=").append(v.visibility)
                            .append(" h=").append(v.height).append('\n')
                    }
                    if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
                }
                walk(panel, 0)
                LockIslandHook.diag(sb.toString().take(6000))
            } catch (t: Throwable) { LockIslandHook.diag("probe failed: ${t.message}") }
        }

        /** 只许 KEYGUARD(1) 显示。SHADE_LOCKED(2)=锁屏下拉通知/控制中心，
         *  v0.1.0 误当锁屏导致控制中心叠加错乱、原列表被藏。 */
        private fun locked(): Boolean {
            val s = LockIslandHook.statusBarState
            if (s != -1) return s == 1 && !panelExpanding()
            return try {
                (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked &&
                    !panelExpanding()
            } catch (t: Throwable) { false }
        }

        /** 面板展开度>0 说明正在下拉（状态未切走的过渡帧也退场） */
        private fun panelExpanding(): Boolean {
            val panel = panelRoot() ?: return false
            if (!expandFieldSearched) {
                expandFieldSearched = true
                var cls: Class<*>? = panel.javaClass
                while (cls != null && expandField == null) {
                    for (f in cls.declaredFields) {
                        val n = f.name.lowercase()
                        if ((f.type == Float::class.javaPrimitiveType || f.type == Float::class.java) &&
                            (n.contains("expandedfraction") || n.contains("expansionfraction") ||
                             n.contains("panelfraction"))) {
                            f.isAccessible = true; expandField = f
                            LockIslandHook.diag("probe: panel expand field ${f.name}")
                            break
                        }
                    }
                    cls = cls.superclass
                }
                if (expandField == null) LockIslandHook.diag("probe: panel expand field not found")
            }
            val f = expandField ?: return false
            return try { (f.get(panel) as? Number)?.toFloat()?.let { it > 0.02f } ?: false }
            catch (t: Throwable) { false }
        }

        private fun restoreStackIfWeHid() {
            if (weHidStack) {
                weHidStack = false
                if (stack.visibility == View.INVISIBLE) stack.visibility = View.VISIBLE
            }
        }

        /** 状态变化立即执行门控，不等轮询 */
        fun applyGate() {
            handler.post {
                try {
                    if (!locked()) {
                        root?.visibility = View.GONE
                        expanded = false
                        restoreStackIfWeHid()
                    }
                } catch (t: Throwable) {}
            }
        }

        private fun collectNotifs(): List<NotifItem> {
            val out = LinkedHashMap<String, NotifItem>()
            fun sbnOf(v: View): StatusBarNotification? {
                var cls: Class<*>? = v.javaClass
                while (cls != null) {
                    for (f in cls.declaredFields) {
                        try {
                            f.isAccessible = true
                            val value = f.get(v) ?: continue
                            if (value is StatusBarNotification) return value
                            if (value.javaClass.name.contains("NotificationEntry")) {
                                var ec: Class<*>? = value.javaClass
                                while (ec != null) {
                                    for (ef in ec.declaredFields) {
                                        try {
                                            ef.isAccessible = true
                                            val ev = ef.get(value)
                                            if (ev is StatusBarNotification) return ev
                                        } catch (t: Throwable) {}
                                    }
                                    ec = ec.superclass
                                }
                            }
                        } catch (t: Throwable) {}
                    }
                    cls = cls.superclass
                }
                return null
            }
            fun walk(v: View) {
                val n = v.javaClass.name
                if (n.contains("NotificationRow") || n.contains("ExpandableNotification")) {
                    sbnOf(v)?.let { out[it.key] = NotifItem(it) }
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(stack)
            return out.values.sortedByDescending { it.sbn.postTime }
        }

        private fun activeMedia(): MediaController? {
            return try {
                val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val sessions = msm.getActiveSessions(null)
                sessions.firstOrNull {
                    it.playbackState?.state == PlaybackState.STATE_PLAYING
                } ?: sessions.firstOrNull()
            } catch (t: Throwable) { null }
        }

        private fun hideContent(): Boolean {
            return try {
                Settings.Secure.getInt(ctx.contentResolver,
                    "lock_screen_allow_private_notifications", 1) == 0
            } catch (t: Throwable) { false }
        }

        private fun tick() {
            val cfg = Config.read(); cachedCfg = cfg
            val isLocked = locked()
            if (!cfg.enabled || !isLocked) {
                root?.visibility = View.GONE
                restoreStackIfWeHid()
                expanded = false
                return
            }
            val r = ensureRoot() ?: return
            val notifs = collectNotifs()
            media = if (cfg.musicPriority) activeMedia() else null
            val m = media
            val playing = m?.playbackState?.state == PlaybackState.STATE_PLAYING
            val hasMedia = m != null && (playing || m.metadata != null)
            if (!hasMedia && notifs.isEmpty()) {
                r.visibility = View.GONE
                restoreStackIfWeHid()
                return
            }
            r.visibility = View.VISIBLE
            r.bringToFront()
            if (cfg.hideOriginal && !expanded) {
                if (stack.visibility == View.VISIBLE) {
                    stack.visibility = View.INVISIBLE; weHidStack = true
                }
            } else restoreStackIfWeHid()

            val priv = hideContent()
            val sig = buildString {
                append(notifs.joinToString(",") { it.sbn.key + it.sbn.postTime })
                append('|').append(m?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                append(playing).append(expanded).append(priv)
            }
            if (sig == lastSignature) return
            lastSignature = sig

            if (hasMedia && m != null) {
                val title = m.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "正在播放"
                val artist = m.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
                capsuleTitle?.text = title
                capsuleSub?.text = if (artist.isNotEmpty()) artist else m.packageName
                playBtn?.visibility = View.VISIBLE
                playBtn?.text = if (playing) "⏸" else "▶"
            } else {
                val latest = notifs.first()
                val secret = priv || latest.sbn.notification.visibility == Notification.VISIBILITY_SECRET
                capsuleTitle?.text = if (secret) appLabel(latest.sbn.packageName)
                    else latest.title.ifEmpty { appLabel(latest.sbn.packageName) }
                capsuleSub?.text = if (secret) "通知内容已隐藏" else latest.text
                playBtn?.visibility = View.GONE
            }
            badge?.text = if (notifs.size > 1) "+${notifs.size - 1}" else ""
            badge?.visibility = if (notifs.size > 1) View.VISIBLE else View.GONE
            renderExpanded(notifs, priv)
        }

        private fun appLabel(pkg: String): String = try {
            ctx.packageManager.getApplicationLabel(
                ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (t: Throwable) { pkg }

        private fun renderExpanded(notifs: List<NotifItem>, priv: Boolean) {
            val box = expandedBox ?: return
            expandedScroll?.visibility = if (expanded) View.VISIBLE else View.GONE
            if (!expanded) return
            box.removeAllViews()
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            for (item in notifs.take(20)) {
                val secret = priv ||
                    item.sbn.notification.visibility == Notification.VISIBILITY_SECRET
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                    setOnClickListener {
                        try {
                            item.sbn.notification.contentIntent?.send()
                        } catch (t: Throwable) {
                            LockIslandHook.diag("contentIntent failed: ${t.message}")
                        }
                    }
                }
                guardTouch(row)
                row.addView(label(
                    (if (secret) appLabel(item.sbn.packageName)
                     else item.title.ifEmpty { appLabel(item.sbn.packageName) }) +
                        "  " + fmt.format(Date(item.sbn.postTime)), 14f, true))
                if (!secret && item.text.isNotEmpty()) {
                    row.addView(label(item.text, 13f).apply {
                        maxLines = 2
                        setTextColor(Color.argb(200, 255, 255, 255))
                    })
                }
                box.addView(row)
            }
            if (notifs.isEmpty()) {
                box.addView(label("没有通知", 14f).apply { setPadding(dp(16), dp(12), dp(16), dp(12)) })
            }
        }

        private fun togglePlay() {
            val m = media ?: return
            try {
                if (m.playbackState?.state == PlaybackState.STATE_PLAYING) m.transportControls.pause()
                else m.transportControls.play()
                lastSignature = ""
            } catch (t: Throwable) { LockIslandHook.diag("media toggle failed: ${t.message}") }
        }

    }
}
