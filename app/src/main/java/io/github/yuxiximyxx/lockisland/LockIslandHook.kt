package io.github.yuxiximyxx.lockisland

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 荣耀锁屏岛 v0.5.0。
 * 所有 Hook 点均由 Magic7 Pro (MagicOS 11.0.0.125) SystemUI.apk 反编译与真机日志实证：
 * - NotificationShadeWindowView / NotificationPanelView / NotificationStackScrollLayout
 * - StatusBarStateControllerImpl.setState (0=SHADE 1=KEYGUARD 2=SHADE_LOCKED 3=FS_USRSW)
 * - HnColumeContainer 同级控中/通知中心节点：
 *   HnControlCenterScrollView / HnControlCenterHeader / HnNotificationCenterHeader
 * - 底部快捷区：BottomToolsParentLayout / FlashlightToolLayout / BottomToolsLayout
 * - 时钟避让全链路统一拦截（常驻：收起态不避让、展开态平滑避让）：
 *   HwNotificationAreaCounterImpl.updateTopPosition / HwStackScrollAlgorithmImpl.getNtfTopPosition /
 *   KgInfoViewContainer.isClockNeedScaleInLockScreen & onTopPositionChanged
 * - 锁屏通知指纹避让双点拦截（默认开启「关闭锁屏通知指纹避让」，可在设置页自由开关）：
 *   HwNotificationAreaCounterImpl.countUpperTypeBottom(int, int) & setArea(int, int, boolean)
 * - 音乐锁屏：HnMediaControlPanelImpl (bindPlayer / enterMusicKeyGuard) & MusicKeyguardController (changeMode / forceExitMusicKeyguard)
 * - 荣耀实况卡片（外卖/打车/航班等）：DynamicCardView + NotificationCenterCardManager.dynamicCardMap
 *   (InteractionDynamicCardRecord.displayInfo.capsuleInfo.capsuleData / NotificationDynamicCardRecord.sbn)
 * - 锁屏通知下滑折叠与“数量”胶囊接管：
 *   HwStackScrollAlgorithmImpl.onKeyguardStackDragReleaseTouch / updateKeyguardNtfState
 *   KeyguardNotificationCountView (applyViewState / setAlpha / onTouchEvent)
 *
 * v0.5.0 实况通知接入、下滑收起替换“数量”与音乐锁屏全面接管：
 * 1. 接入荣耀自研 DynamicCardView 实况通知（外卖/打车/航班等）至「音乐 > 实况 > 普通」队列：
 *    主标题展示实时进度，副标题展示来源与状态，左图自动提取实况图标，点胶囊展开原厂通知列表（含完整实况卡）；
 * 2. 展开系统通知后向下滑动触发原厂“数量”折叠时，拦截并平滑收起回锁屏岛，同时移除点空白处收起（避免误触）；
 * 3. 全场景屏蔽原厂 KeyguardNotificationCountView（● N 个通知）；
 * 4. 音乐锁屏界面底部由锁屏岛接管，仅展示「非音乐通知」（实况 > 普通，无则自动隐藏），点击退出音乐锁屏并直接展开通知列表。
 */
class LockIslandHook : IXposedHookLoadPackage {
    companion object {
        private const val TAG = "[LockIsland]"
        private val LOG_FILE = File("/sdcard/Download/lockisland_probe.log")
        const val WINDOW_CLASS = "com.android.systemui.statusbar.phone.NotificationShadeWindowView"
        const val PANEL_CLASS = "com.android.systemui.statusbar.phone.NotificationPanelView"
        const val STACK_CLASS = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
        const val HW_STACK_CLASS = "com.android.systemui.statusbar.notification.stack.HwNotificationStackScrollLayoutImpl"
        const val EXPANDABLE_VIEW_CLASS = "com.android.systemui.statusbar.notification.row.ExpandableView"
        const val STATE_CLASS = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
        const val AREA_COUNTER_CLASS = "com.android.systemui.statusbar.notification.HwNotificationAreaCounterImpl"
        const val STACK_ALGO_CLASS = "com.android.systemui.statusbar.notification.HwStackScrollAlgorithmImpl"
        const val COUNT_VIEW_CLASS = "com.android.systemui.statusbar.notification.keyguard.KeyguardNotificationCountView"
        const val KG_INFO_CONTAINER_CLASS = "com.hihonor.keyguard.view.widget.KgInfoViewContainer"
        const val CLOCK_VIEW_PARENT_CLASS = "com.hihonor.keyguard.view.widget.ClockViewParent"
        const val MARGIN_RECORDER_CLASS = "com.hihonor.keyguard.amazinglockscreen.MarginRecorder"
        const val MEDIA_PANEL_CLASS = "com.android.systemui.media.HnMediaControlPanelImpl"
        const val MUSIC_KEYGUARD_CLASS = "com.hihonor.keyguard.MusicKeyguardController"
        const val KEYGUARD_BLUR_UTILS_CLASS = "com.hihonor.keyguard.util.KeyguardBlurUtils"
        const val VIEW_BLUR_CLASS = "com.hihonor.keyguard.support.ViewBlur"
        const val TRANSPARENCY_UTILS_CLASS = "com.hihonor.keyguard.util.SystemUIEffectsTransparencyUtils"
        const val KEYGUARD_ENGINE_MGR_CLASS = "com.hihonor.keyguard.colorpick.KeyguardEngineManager"
        const val BACKPLANE_PROVIDER_CLASS = "com.hihonor.keyguard.colorpick.viewdataprovider.BottomToolBackplaneDataProvider"
        const val ICON_PROVIDER_CLASS = "com.hihonor.keyguard.colorpick.viewdataprovider.BottomToolIconDataProvider"
        const val DYNAMIC_CARD_VIEW_CLASS = "com.hihonor.systemui.dynamicserver.view.DynamicCardView"
        const val DYNAMIC_CARD_MANAGER_CLASS = "com.hihonor.systemui.dynamicserver.manager.NotificationCenterCardManager"
        const val INTERACTION_CARD_RECORD_CLASS = "com.hihonor.systemui.dynamicserver.record.InteractionDynamicCardRecord"
        const val NOTIF_CARD_RECORD_CLASS = "com.hihonor.systemui.dynamicserver.record.NotificationDynamicCardRecord"
        const val WALLPAPER_EDITOR_PKG = "com.hihonor.wallpapereditor"
        const val SOUND_RECORDER_PKG = "com.hihonor.soundrecorder"
        const val INFO_CENTER_VIEW_CLASS = "com.hihonor.keyguard.view.widget.InfoCenterView"
        const val MAGAZINE_DETAIL_VIEW_CLASS = "com.android.keyguard.hwlockscreen.magazine.MagazineDetailView"
        const val FINGERPRINT_MANAGER_EX_CLASS = "com.hihonor.android.hardware.fingerprint.FingerprintManagerEx"
        const val FINGERPRINT_MANAGER_CLASS = "android.hardware.fingerprint.FingerprintManager"

        @Volatile var statusBarState = -1
        @Volatile var systemUiClassLoader: ClassLoader? = null

        fun diag(msg: String) {
            try { XposedBridge.log("$TAG $msg") } catch (_: Throwable) {}
            try { synchronized(LOG_FILE) { LOG_FILE.appendText("$TAG $msg\n") } } catch (_: Throwable) {}
        }
    }

    private fun findDeclaredDispatchTouch(cls: Class<*>): Class<*>? {
        var c: Class<*>? = cls
        while (c != null && c.name.startsWith("com.android.systemui.")) {
            try {
                c.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                return c
            } catch (_: NoSuchMethodException) {}
            c = c.superclass
        }
        return null
    }

    private fun hookWallpaperEditor(lpparam: XC_LoadPackage.LoadPackageParam) {
        val initCfg = Config.read()
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded in $WALLPAPER_EDITOR_PKG (noFpAvoid=${initCfg.disableFingerprintAvoidance}) ===")
        var cachedCfg = initCfg
        var lastReadMs = System.currentTimeMillis()
        fun shouldBypassFp(): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastReadMs > 500L) {
                cachedCfg = Config.read()
                lastReadMs = now
            }
            return cachedCfg.enabled && cachedCfg.disableFingerprintAvoidance
        }

        // 仅在壁纸/锁屏编辑器进程内拦截 hasEnrolledFingerprints，
        // 让 com.hihonor.gallery.wallpaper.clock.q0.g() 走无指纹避让分支，不影响系统真实指纹解锁与「指纹样式」入口
        try {
            val fpExCls = XposedHelpers.findClass(FINGERPRINT_MANAGER_EX_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(fpExCls, "hasEnrolledFingerprints", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (shouldBypassFp()) {
                        p.result = false
                    }
                }
            })
            diag("probe[we]: FingerprintManagerEx.hasEnrolledFingerprints hooked")
        } catch (t: Throwable) {
            diag("probe[we]: FingerprintManagerEx hook skipped: ${t.message}")
        }

        try {
            val fpCls = XposedHelpers.findClass(FINGERPRINT_MANAGER_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(fpCls, "hasEnrolledFingerprints", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (shouldBypassFp()) {
                        p.result = false
                    }
                }
            })
            diag("probe[we]: FingerprintManager.hasEnrolledFingerprints hooked")
        } catch (t: Throwable) {
            diag("probe[we]: FingerprintManager hook skipped: ${t.message}")
        }
    }

    private fun hookSoundRecorder(lpparam: XC_LoadPackage.LoadPackageParam) {
        diag("=== HonorLockIsland recorder amp hook v${BuildConfig.VERSION_NAME} in ${lpparam.packageName} ===")
        try {
            val recCbCls = XposedHelpers.findClass(
                "com.hihonor.soundrecorder.detail.record.Recorder\$1",
                lpparam.classLoader,
            )
            // 开关门控（审查修 v0.7.0）：锁屏岛/实况窗关时不写振幅文件；
            // 配置 2 秒缓存现读，录音回调高频不逐帧读文件
            var ampGate = false
            var ampGateAt = 0L
            XposedBridge.hookAllMethods(recCbCls, "recordOfByte", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val now = System.currentTimeMillis()
                    if (now - ampGateAt > 2000L) {
                        ampGateAt = now
                        val c = Config.read()
                        ampGate = c.enabled && c.liveWindowEnabled
                    }
                    if (!ampGate) return
                    val buf = p.args.firstOrNull { it is ByteArray } as? ByteArray ?: return
                    val len = (p.args.firstOrNull { it is Int } as? Int) ?: buf.size
                    RecorderAmp.writePeak(RecorderAmp.peakFromPcmBytes(buf, len))
                }
            })
            diag("rec-amp: Recorder\$1.recordOfByte hooked")
        } catch (t: Throwable) {
            diag("rec-amp: Recorder\$1 hook skipped: ${t.message}")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == WALLPAPER_EDITOR_PKG) {
            hookWallpaperEditor(lpparam)
            return
        }
        if (lpparam.packageName == SOUND_RECORDER_PKG) {
            hookSoundRecorder(lpparam)
            return
        }
        if (lpparam.packageName == ImmersiveNaviAppHooks.PKG_AMAP ||
            lpparam.packageName == ImmersiveNaviAppHooks.PKG_BAIDU
        ) {
            ImmersiveNaviAppHooks.hook(lpparam)
            return
        }
        if (lpparam.packageName != "com.android.systemui") return
        systemUiClassLoader = lpparam.classLoader
        Island.globalCfg = Config.read()
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded (noFpAvoid=${Island.globalCfg.disableFingerprintAvoidance} liveWin=${Island.globalCfg.liveWindowEnabled} navi=${Island.globalCfg.immersiveNaviEnabled}) ===")

        // 1. 状态门控
        try {
            val cls = XposedHelpers.findClass(STATE_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                cls, "setState", Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val nextState = p.args[0] as Int
                        statusBarState = nextState
                        Island.onStateEntering(nextState)
                    }
                    override fun afterHookedMethod(p: MethodHookParam) {
                        statusBarState = p.args[0] as Int
                        Island.onStateChanged()
                    }
                }
            )
            diag("probe: state controller hooked")
        } catch (t: Throwable) { diag("probe: state controller missing: ${t.message}") }

        // 2. 窗口顶层触摸分流
        var touchHooked = false
        for (targetName in listOf(WINDOW_CLASS, PANEL_CLASS)) {
            if (touchHooked) break
            try {
                val cls = XposedHelpers.findClass(targetName, lpparam.classLoader)
                val owner = findDeclaredDispatchTouch(cls)
                if (owner != null) {
                    XposedHelpers.findAndHookMethod(
                        owner, "dispatchTouchEvent", MotionEvent::class.java,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(p: MethodHookParam) {
                                val ev = p.args[0] as? MotionEvent ?: return
                                val host = p.thisObject as? View ?: return
                                if (Island.dispatchTouchIfHit(host, ev)) {
                                    p.result = true
                                }
                            }
                        }
                    )
                    touchHooked = true
                    diag("probe: touch dispatch hooked on ${owner.name}")
                }
            } catch (t: Throwable) {
                diag("probe: touch hook skipped for $targetName: ${t.message}")
            }
        }

        // 2b. 锁屏底部原生上滑防误触（屏蔽 InfoCenterView 与杂志底栏在胶囊区的误触拉起）
        try {
            val infoCls = XposedHelpers.findClass(INFO_CENTER_VIEW_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                infoCls, "dispatchTouchEvent", MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.globalCfg.enabled && statusBarState == 1) {
                            p.result = false
                        }
                    }
                },
            )
            diag("probe: InfoCenterView bottom lift touch disabled")
        } catch (t: Throwable) {
            diag("probe: InfoCenterView hook skipped: ${t.message}")
        }
        try {
            val magCls = XposedHelpers.findClass(MAGAZINE_DETAIL_VIEW_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                magCls, "dispatchTouchEvent", MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (!Island.globalCfg.enabled || statusBarState != 1) return
                        val ev = p.args[0] as? MotionEvent ?: return
                        val v = p.thisObject as? View ?: return
                        val h = v.height
                        if (h <= 0) return
                        val liftH = (128f * v.resources.displayMetrics.density).toInt()
                        if (ev.y >= h - liftH) {
                            // 放行杂志控制区内部点击，仅屏蔽底部空区误触上拉
                            val ctrl = try {
                                XposedHelpers.getObjectField(v, "mMagazineControlView") as? View
                            } catch (_: Throwable) { null }
                            if (ctrl != null && ctrl.visibility == View.VISIBLE && ctrl.width > 0 && ctrl.height > 0) {
                                val loc = IntArray(2)
                                ctrl.getLocationOnScreen(loc)
                                if (ev.rawX >= loc[0] && ev.rawX <= loc[0] + ctrl.width &&
                                    ev.rawY >= loc[1] && ev.rawY <= loc[1] + ctrl.height
                                ) return
                            }
                            p.result = false
                        }
                    }
                },
            )
            diag("probe: MagazineDetailView bottom lift guard hooked")
        } catch (t: Throwable) {
            diag("probe: MagazineDetailView hook skipped: ${t.message}")
        }

        // 3. 锁屏通知区：时钟避让 + 屏下指纹避让双点拦截
        try {
            val areaCls = XposedHelpers.findClass(AREA_COUNTER_CLASS, lpparam.classLoader)
            XposedBridge.hookAllConstructors(areaCls, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    Island.bindAreaCounter(p.thisObject)
                }
            })
            XposedHelpers.findAndHookMethod(
                areaCls,
                "updateTopPosition",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onUpdateTopPosition(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                areaCls,
                "countUpperTypeBottom",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onCountUpperTypeBottom(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                areaCls,
                "setArea",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onSetArea(p)
                    }
                }
            )
            diag("probe: HwNotificationAreaCounterImpl hooks installed (top + countUpperTypeBottom + setArea)")
        } catch (t: Throwable) {
            diag("probe: area counter hook failed: ${t.message}")
        }

        try {
            val algoCls = XposedHelpers.findClass(STACK_ALGO_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                algoCls,
                "getNtfTopPosition",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onGetNtfTopPosition(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                algoCls,
                "onKeyguardStackDragReleaseTouch",
                Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onKeyguardStackDragReleaseTouch(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                algoCls,
                "updateKeyguardNtfState",
                Int::class.javaPrimitiveType,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onUpdateKeyguardNtfState(p)
                    }
                }
            )
            try {
                val expViewCls = XposedHelpers.findClass(EXPANDABLE_VIEW_CLASS, lpparam.classLoader)
                XposedHelpers.findAndHookMethod(
                    algoCls,
                    "isResidentRowForNumber",
                    expViewCls,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            val row = p.args[0] as? View ?: return
                            if (Island.shouldFoldNonMediaRowInMusicKeyguard(row)) {
                                p.result = false
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                diag("probe: isResidentRowForNumber hook failed: ${t.message}")
            }
            diag("probe: HwStackScrollAlgorithmImpl hooks installed (top + dragRelease + updateNtfState + residentRow)")
        } catch (t: Throwable) {
            diag("probe: stack algo hook failed: ${t.message}")
        }

        try {
            val hwStackCls = XposedHelpers.findClass(HW_STACK_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                hwStackCls,
                "isNtfFullyFolded",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressClockScaleNow()) {
                            p.result = true
                        }
                    }
                }
            )
            diag("probe: HwNotificationStackScrollLayoutImpl.isNtfFullyFolded hooked")
        } catch (t: Throwable) {
            diag("probe: isNtfFullyFolded hook failed: ${t.message}")
        }

        try {
            val countCls = XposedHelpers.findClass(COUNT_VIEW_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                countCls,
                "setAlpha",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressNativeCountView()) {
                            p.args[0] = 0f
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                countCls,
                "applyViewState",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val v = p.thisObject as? View ?: return
                        if (Island.shouldSuppressNativeCountView()) {
                            v.alpha = 0f
                            v.visibility = View.INVISIBLE
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                countCls,
                "onTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressNativeCountView()) {
                            p.result = false
                        }
                    }
                }
            )
            diag("probe: KeyguardNotificationCountView suppression hooks installed")
        } catch (t: Throwable) {
            diag("probe: KeyguardNotificationCountView hook failed: ${t.message}")
        }

        try {
            val kgInfoCls = XposedHelpers.findClass(KG_INFO_CONTAINER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "isClockNeedScaleInLockScreen",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressClockScaleNow()) {
                            p.result = false
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "getCoefficientInLockScreen",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (!Island.shouldSuppressClockScaleNow()) return
                        try {
                            val clock = XposedHelpers.getObjectField(p.thisObject, "mClockViewContainer")
                            if (clock != null) {
                                val custom = XposedHelpers.callMethod(clock, "getCoefficientCustom") as? Float
                                if (custom != null) p.result = custom
                            }
                        } catch (_: Throwable) {}
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "getClockResetTranslationY",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val isInFsa = p.args.getOrNull(1) as? Boolean ?: false
                        if (!isInFsa && Island.shouldSuppressClockScaleNow()) {
                            p.result = 0f
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "onTopPositionChanged",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onKgInfoTopPositionChanged(p)
                    }
                }
            )
            diag("probe: KgInfoViewContainer clock scale, NoLimitZoom coeff, transY & top hooks installed")
        } catch (t: Throwable) {
            diag("probe: KgInfoViewContainer hook failed: ${t.message}")
        }

        // 3b. 锁屏时钟与百变主题指纹避让解除（不影响实际屏下指纹图标与解锁功能）
        try {
            val clockParentCls = XposedHelpers.findClass(CLOCK_VIEW_PARENT_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                clockParentCls,
                "getPositionY",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onClockGetPositionY(p)
                    }
                }
            )
            diag("probe: ClockViewParent.getPositionY fingerprint-clamp bypass hooked")
        } catch (t: Throwable) {
            diag("probe: ClockViewParent hook failed: ${t.message}")
        }

        try {
            val marginCls = XposedHelpers.findClass(MARGIN_RECORDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                marginCls,
                "addFingerArea",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val cfg = Island.globalCfg
                        if (cfg.enabled && cfg.disableFingerprintAvoidance) {
                            p.result = null
                        }
                    }
                }
            )
            diag("probe: MarginRecorder.addFingerArea bypass hooked")
        } catch (t: Throwable) {
            diag("probe: MarginRecorder hook skipped: ${t.message}")
        }

        // 4. 音乐锁屏模式切换拦截
        try {
            val mkCls = XposedHelpers.findClass(MUSIC_KEYGUARD_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(mkCls, "changeMode", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val modeName = p.args.firstOrNull()?.toString() ?: return
                    Island.onMusicKeyguardModeChanging(modeName)
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    val modeName = p.args.firstOrNull()?.toString() ?: return
                    Island.onMusicKeyguardModeChanged(modeName)
                }
            })
            Island.musicKeyguardHooked = true
            diag("probe: MusicKeyguardController.changeMode hooked")
        } catch (t: Throwable) {
            diag("probe: MusicKeyguardController hook failed: ${t.message}")
        }

        // 5. 捕获荣耀原生媒体面板
        try {
            val mediaCls = XposedHelpers.findClass(MEDIA_PANEL_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(mediaCls, "bindPlayer", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val data = p.args.firstOrNull()
                    Island.onMediaPanelBound(p.thisObject, data)
                }
            })
            diag("probe: HnMediaControlPanelImpl.bindPlayer hooked")
        } catch (t: Throwable) {
            diag("probe: media panel hook failed: ${t.message}")
        }

        // 5b. 同步荣耀锁屏底部快捷按钮（手电筒/相机）的实时壁纸/音乐封面取色与前景色
        try {
            val bpCls = XposedHelpers.findClass(BACKPLANE_PROVIDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                bpCls,
                "onColorUpdated",
                Any::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val reason = p.args[1] as? Int ?: 0
                        if (reason == 100) return
                        Island.onBottomToolBackplaneColorUpdated(p.args[0])
                    }
                }
            )
            val iconCls = XposedHelpers.findClass(ICON_PROVIDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                iconCls,
                "onColorUpdated",
                Any::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val reason = p.args[1] as? Int ?: 0
                        if (reason == 100) return
                        Island.onBottomToolIconColorUpdated(p.args[0])
                    }
                }
            )
            diag("probe: BottomTool color-pick sync hooks installed")
        } catch (t: Throwable) {
            diag("probe: BottomTool color-pick hook skipped: ${t.message}")
        }

        // 6. 通知栈挂载点
        try {
            val stackCls = XposedHelpers.findClass(STACK_CLASS, lpparam.classLoader)
            diag("probe: stack class found")
            XposedHelpers.findAndHookMethod(
                stackCls, "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val stack = p.thisObject as? ViewGroup ?: return
                        Island.attach(stack)
                    }
                }
            )
        } catch (t: Throwable) { diag("probe: stack class missing: ${t.message}") }
    }
}

private enum class CardTier(val priority: Int) {
    MUSIC(0),   // 1. 音乐通知
    LIVE(1),    // 2. 实况通知
    NORMAL(2),  // 3. 普通通知
}

private data class NotifItem(
    val sbn: StatusBarNotification,
    val rowView: View?,
    val rowRedacted: Boolean?,
) {
    val title: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
    val text: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""

    fun isMediaTransport(): Boolean {
        val n = sbn.notification
        if (n.category == Notification.CATEGORY_TRANSPORT) return true
        return try {
            @Suppress("DEPRECATION")
            n.extras?.get("android.mediaSession") != null
        } catch (_: Throwable) { false }
    }

    fun isLiveNotification(): Boolean {
        val n = sbn.notification
        val extras = n.extras
        if ((n.flags and 0x00080000) != 0) return true
        try {
            val promoted = XposedHelpers.callMethod(n, "hasPromotableCharacteristics") as? Boolean
            if (promoted == true) return true
        } catch (_: Throwable) {}
        if (extras != null) {
            try {
                for (k in extras.keySet()) {
                    val lk = k.lowercase()
                    if (lk.contains("capsule") || lk.contains("smart_island") ||
                        lk.contains("live_notification") || lk.contains("promoted_ongoing")
                    ) {
                        return true
                    }
                }
                if (extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) ||
                    extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
                ) return true
            } catch (_: Throwable) {}
        }
        when (n.category) {
            Notification.CATEGORY_NAVIGATION,
            Notification.CATEGORY_CALL,
            Notification.CATEGORY_ALARM,
            Notification.CATEGORY_STOPWATCH,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_WORKOUT,
            Notification.CATEGORY_LOCATION_SHARING -> return true
        }
        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        if (ongoing && extras != null) {
            val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            if (max > 0) return true
        }
        return false
    }
}

private data class DynamicLiveItem(
    val key: String,
    val pkg: String,
    val title: String,
    val subtitle: String,
    val postTime: Long,
    val cardView: View?,
    val icon: android.graphics.drawable.Icon?,
    val brandColor: Int,
    val backingSbnKey: String? = null,
)

private data class IslandCard(
    val id: String,
    val tier: CardTier,
    val pkg: String,
    val title: String,
    val subtitle: String,
    val postTime: Long,
    val media: MediaController? = null,
    val playing: Boolean = false,
    val notif: NotifItem? = null,
    val live: DynamicLiveItem? = null,
    val secret: Boolean = false,
    val liveKind: LiveWindowKind? = null,
    val customIcon: Drawable? = null,
    val accentColor: Int = 0,
    val externalFeed: ExternalLiveFeedItem? = null,
    val flashlight: FlashlightInfo? = null,
    val hotspot: HotspotUiState? = null,
    val dnd: DndPolicyState? = null,
    val clock: DeskClockInfo? = null,
    val recorder: RecorderInfo? = null,
    val nav: NavCollapsedInfo? = null,
    val notifGroup: List<NotifItem> = emptyList(),
)

/**
 * 荣耀原生同源液态玻璃胶囊容器：
 * - 接入荣耀原生 GPU 实时背景毛玻璃（KeyguardBlurUtils.drawBlurEffect -> ViewEx.setHnBlurParameters）；
 * - 实时同步两侧手电筒/相机快捷按钮的壁纸/音乐封面取色底色（BottomToolBackplaneDataProvider）与原厂高光折射描边；
 * - 常态零串色（不叠加冷蓝底色或常驻彩光）；手指按压时呈现柔和触点流光，按压左侧封面/图标时绽放取色光晕（单色图标用纯白柔光）。
 */
private class LiquidGlassCapsuleView(
    context: Context,
    var isFrontRole: Boolean = true,
) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val pillRect = RectF()
    private val clipPath = Path()

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var glowX = 0f
    private var glowY = 0f
    private var glowIntensity = 0f
    private var auraBoost = 0f
    private var rimBoost = 0f
    private var auraColor = Color.WHITE
    private var backplaneColor = Island.nativeBackplaneColor
    private var darkForeground = Island.isDarkForeground
    // 原生玻璃等级：0=未启用 1=KeyguardBlurUtils 2=ViewBlur同参layerBackdrop液态玻璃（自带EdgeLight）
    private var nativeBlurMode = 0
    private var nativeBlurSig = ""
    private var glowAnim: ValueAnimator? = null
    private var auraAnim: ValueAnimator? = null
    private var lastW = 0
    private var lastH = 0
    // 回退真玻璃模式：0=未上（渐变兜底） 1=荣耀 HnMaterial 液态玻璃 2=系统区域背景模糊
    private var glassMode = 0
    private var glassSig = ""

    init {
        setWillNotDraw(false)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
            }
        }
        clipToOutline = true
    }

    fun setAccentColor(color: Int) {
        if (auraColor != color) {
            auraColor = color
            if (auraBoost > 0.01f) invalidate()
        }
    }

    fun setThemeColors(backplane: Int, isDarkFg: Boolean) {
        if (backplaneColor != backplane || darkForeground != isDarkFg) {
            backplaneColor = backplane
            darkForeground = isDarkFg
            if (lastW > 0 && lastH > 0) rebuildFallbackShaders(lastW, lastH)
            invalidate()
        }
    }

    /** 实验模式：双胶囊均挂载同款原生真液态玻璃，支持物理角色互换零瞬移；按锁屏态动态切 window/in-window 采样 */
    fun refreshNativeBlur(force: Boolean = false) {
        if (width > 0 && height > 0) {
            val wb = Island.shouldUseWindowBackdrop(context)
            val sig = "${width}x$height:wb=$wb"
            if (!force && ((nativeBlurMode != 0 && sig == nativeBlurSig) ||
                    (nativeBlurMode == 0 && glassMode != 0 && sig == glassSig))) return
            nativeBlurMode = Island.applyNativeGlassBlur(context, this, height / 2)
            if (nativeBlurMode != 0) {
                nativeBlurSig = sig
            } else {
                if (force) glassSig = ""
                applySystemGlass()
            }
            rebuildFallbackShaders(width, height)
            invalidate()
        }
    }

    fun onPressDown(localX: Float, localY: Float, onIconArea: Boolean) {
        if (!isFrontRole) return
        glowX = localX
        glowY = localY
        animateGlow(1f, 110L)
        if (onIconArea) animateAura(1f, 130L)
    }

    fun onPressMove(localX: Float, localY: Float) {
        if (!isFrontRole) return
        glowX = localX
        glowY = localY
        invalidate()
    }

    fun onPressEnd() {
        animateGlow(0f, 240L)
        animateAura(0f, 260L)
    }

    fun setPullHighlight(progress: Float) {
        rimBoost = progress.coerceIn(0f, 1f)
        invalidate()
    }

    private fun animateGlow(target: Float, durationMs: Long) {
        glowAnim?.cancel()
        glowAnim = ValueAnimator.ofFloat(glowIntensity, target).apply {
            duration = durationMs
            addUpdateListener {
                glowIntensity = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun animateAura(target: Float, durationMs: Long) {
        auraAnim?.cancel()
        auraAnim = ValueAnimator.ofFloat(auraBoost, target).apply {
            duration = durationMs
            addUpdateListener {
                auraBoost = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun rebuildFallbackShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val fh = h.toFloat()
        val r = Color.red(backplaneColor)
        val g = Color.green(backplaneColor)
        val b = Color.blue(backplaneColor)
        val rawA = Color.alpha(backplaneColor).coerceIn(28, 165)
        // 双卡均挂同款真液态玻璃，底色统一压薄避免重复压暗发灰
        val glassOn = nativeBlurMode != 0 || glassMode != 0
        val a = when {
            nativeBlurMode == 2 -> rawA.coerceAtMost(26)
            glassOn -> rawA.coerceAtMost(48)
            else -> rawA
        }
        bodyPaint.shader = null
        bodyPaint.color = Color.argb(a, r, g, b)
        val sheenA = if (darkForeground) 26 else 22
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, fh * 0.52f,
            intArrayOf(Color.argb(sheenA, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null,
            Shader.TileMode.CLAMP
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w
        lastH = h
        if (w > 0 && h > 0) {
            val wb = Island.shouldUseWindowBackdrop(context)
            val sig = "${w}x$h:wb=$wb"
            if (sig != nativeBlurSig || nativeBlurMode == 0) {
                nativeBlurMode = Island.applyNativeGlassBlur(context, this, h / 2)
                if (nativeBlurMode != 0) nativeBlurSig = sig
            }
        }
        rebuildFallbackShaders(w, h)
        if (nativeBlurMode == 0 && w > 0 && h > 0) post { applySystemGlass() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post {
            if (width > 0 && height > 0) {
                val wb = Island.shouldUseWindowBackdrop(context)
                val sig = "${width}x$height:wb=$wb"
                if (sig != nativeBlurSig || nativeBlurMode == 0) {
                    nativeBlurMode = Island.applyNativeGlassBlur(context, this, height / 2)
                    if (nativeBlurMode != 0) nativeBlurSig = sig
                }
            }
            if (nativeBlurMode == 0) applySystemGlass() else {
                rebuildFallbackShaders(width, height); invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        // 材质绑在窗口图层上，脱离后重挂要重新下发
        nativeBlurSig = ""
        glassSig = ""
        super.onDetachedFromWindow()
    }

    private fun applySystemGlass() {
        if (width <= 0 || height <= 0 || !isAttachedToWindow) return
        val wb = Island.shouldUseWindowBackdrop(context)
        val sig = "${width}x$height:wb=$wb"
        if (sig == glassSig && glassMode != 0) return
        val radiusPx = height / 2f
        try {
            val m = "com.hihonor.android.graphics.material."
            val a = m + "atomiceffect."
            fun call(o: Any, name: String, types: Array<Class<*>>, vararg args: Any?) {
                o.javaClass.getMethod(name, *types).invoke(o, *args)
            }
            val mat = Class.forName(m + "HnLiquidGlassMaterial").getConstructor().newInstance()
            val blurCls = Class.forName(a + "BlurParamEx")
            val blur = blurCls.getConstructor().newInstance()
            call(blur, "setRadius", arrayOf(Float::class.javaPrimitiveType!!), 60f)
            call(blur, "setSaturation", arrayOf(Float::class.javaPrimitiveType!!), 1.4f)
            call(
                blur, "setBrightnessParams",
                arrayOf(
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                ), 0f, 0f, 0f, 0f,
            )
            call(
                blur, "setMultiMaskColors",
                arrayOf(IntArray::class.java, Array<BlendMode>::class.java),
                intArrayOf(0x26B3B3B3, 0x00FFFFFF),
                arrayOf(BlendMode.LUMINOSITY, BlendMode.PLUS),
            )
            call(mat, "setBlurParamEx", arrayOf(blurCls), blur)
            val glassCls = Class.forName(a + "GlassParamEx")
            val glass = glassCls.getConstructor().newInstance()
            call(glass, "setRefraction", arrayOf(Float::class.javaPrimitiveType!!), 0.3f)
            call(glass, "setThickness", arrayOf(Float::class.javaPrimitiveType!!), 0.6f)
            call(glass, "setDepth", arrayOf(Float::class.javaPrimitiveType!!), 0.5f)
            call(glass, "setDispersion", arrayOf(Float::class.javaPrimitiveType!!), 0.2f)
            call(mat, "setGlassParamEx", arrayOf(glassCls), glass)
            val edgeCls = Class.forName(a + "EdgeLightParamEx")
            val edge = edgeCls.getConstructor().newInstance()
            call(edge, "setAngle", arrayOf(Int::class.javaPrimitiveType!!), 250)
            call(edge, "setThickness", arrayOf(Float::class.javaPrimitiveType!!), 6f)
            call(edge, "setColor", arrayOf(Int::class.javaPrimitiveType!!), 0x4DFFFFFF)
            call(mat, "setEdgeLightParamEx", arrayOf(edgeCls), edge)
            val shapeCls = Class.forName(a + "ShapeParamEx")
            @Suppress("UNCHECKED_CAST")
            val shapeEnum = Class.forName(a + "ShapeParamEx\$Shape") as Class<out Enum<*>>
            val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), radiusPx)
            call(mat, "setShapeParamEx", arrayOf(shapeCls), shape)
            val opt = Class.forName(m + "HnMaterialOpt").getConstructor().newInstance()
            call(opt, "setClearBackground", arrayOf(Boolean::class.javaPrimitiveType!!), true)
            call(opt, "setLayerBackdrop", arrayOf(Boolean::class.javaPrimitiveType!!), wb)
            val mgr = Class.forName(m + "HnMaterialManager")
            mgr.getMethod(
                "setHnMaterial", View::class.java,
                Class.forName(m + "HnMaterial"), opt.javaClass,
            ).invoke(null, this, mat, opt)
            glassMode = 1
            glassSig = sig
            rebuildFallbackShaders(width, height)
            invalidate()
            LockIslandHook.diag("glass: HnMaterial liquid glass applied $sig")
            return
        } catch (t: Throwable) {
            LockIslandHook.diag("glass: HnMaterial failed: ${t.message}")
        }
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE)
                as? android.view.WindowManager
            if (wm == null || !wm.isCrossWindowBlurEnabled) {
                LockIslandHook.diag("glass: cross-window blur disabled, gradient fallback")
                return
            }
            val vri = View::class.java.getMethod("getViewRootImpl").invoke(this)
                ?: return
            val bd = vri.javaClass.getMethod("createBackgroundBlurDrawable")
                .invoke(vri) as Drawable
            bd.javaClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
                .invoke(bd, (60f * density).toInt())
            bd.javaClass.getMethod(
                "setCornerRadius",
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            ).invoke(bd, radiusPx, radiusPx, radiusPx, radiusPx)
            bd.javaClass.getMethod("setColor", Int::class.javaPrimitiveType)
                .invoke(bd, Color.argb(48, 28, 34, 44))
            background = bd
            glassMode = 2
            glassSig = sig
            rebuildFallbackShaders(width, height)
            invalidate()
            LockIslandHook.diag("glass: region background blur applied $sig")
        } catch (t: Throwable) {
            LockIslandHook.diag("glass: region blur failed: ${t.message}")
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (w != lastW || h != lastH) {
            lastW = w; lastH = h
            val wb = Island.shouldUseWindowBackdrop(context)
            val sig = "${w}x$h:wb=$wb"
            if (sig != nativeBlurSig || nativeBlurMode == 0) {
                nativeBlurMode = Island.applyNativeGlassBlur(context, this, h / 2)
                if (nativeBlurMode != 0) nativeBlurSig = sig
            }
            rebuildFallbackShaders(w, h)
            if (nativeBlurMode == 0) post { applySystemGlass() }
        }
        val fw = w.toFloat()
        val fh = h.toFloat()
        val radius = fh / 2f

        pillRect.set(0f, 0f, fw, fh)
        clipPath.reset()
        clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        // 1. 与手电筒/相机同源的自适应底色（原生玻璃开启时不叠加额外灰罩）
        canvas.drawRoundRect(pillRect, radius, radius, bodyPaint)
        if (nativeBlurMode == 0 && glassMode == 0) {
            canvas.drawRoundRect(pillRect, radius, radius, sheenPaint)
        }

        // 2. 左侧封面/图标取色光晕：常态零串色，仅在按压前卡左侧图标/封面时绽放（单色图标用纯白柔光）
        if (isFrontRole && auraBoost > 0.01f) {
            val auraCx = fh * 0.52f
            val auraCy = fh * 0.5f
            val auraRadius = fh * (0.95f + 0.45f * auraBoost)
            val baseAlpha = (118 * auraBoost).toInt().coerceIn(0, 132)
            val midAlpha = (baseAlpha * 0.42f).toInt()
            val cCenter = Color.argb(baseAlpha, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            val cMid = Color.argb(midAlpha, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            val cEdge = Color.argb(0, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            auraPaint.shader = RadialGradient(
                auraCx, auraCy, auraRadius,
                intArrayOf(cCenter, cMid, cEdge),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(auraCx, auraCy, auraRadius, auraPaint)
        }

        // 3. 通用手指触点径向流光（按压时跟手柔光，中性纯白无冷蓝偏色）
        if (isFrontRole && glowIntensity > 0.01f) {
            val gRadius = fh * 1.45f
            val rgb = if (darkForeground) 0 else 255
            val centerAlpha = ((if (darkForeground) 42 else 108) * glowIntensity).toInt().coerceIn(0, 128)
            val midAlpha = ((if (darkForeground) 16 else 40) * glowIntensity).toInt().coerceIn(0, 60)
            glowPaint.shader = RadialGradient(
                glowX, glowY, gRadius,
                intArrayOf(
                    Color.argb(centerAlpha, rgb, rgb, rgb),
                    Color.argb(midAlpha, rgb, rgb, rgb),
                    Color.argb(0, rgb, rgb, rgb),
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(glowX, glowY, gRadius, glowPaint)
        }

        canvas.restore()

        // 4. 优先用 ViewBlur 原生 EdgeLight（nativeBlurMode==2 时已由材质绘制，避免双描边）；
        // 其余模式调用荣耀原厂液态高光描边，并在按压/上拉时叠加柔和反馈边
        val drewNativeRim = if (nativeBlurMode == 2) {
            true
        } else {
            Island.drawNativeHighlightStroke(canvas, w, h, clipPath)
        }
        val boost = if (isFrontRole) Math.max(glowIntensity * 0.7f, rimBoost) else 0f
        if (!drewNativeRim || boost > 0.02f) {
            val strokeW = (0.95f + 0.35f * boost) * density
            val rimRgb = if (darkForeground) 30 else 255
            val topLeftA = if (drewNativeRim) (78 * boost).toInt() else (128 + (78 * boost).toInt()).coerceAtMost(220)
            val midA = if (drewNativeRim) (28 * boost).toInt() else (36 + (42 * boost).toInt()).coerceAtMost(110)
            val botRightA = if (drewNativeRim) (56 * boost).toInt() else (96 + (64 * boost).toInt()).coerceAtMost(185)
            rimPaint.strokeWidth = strokeW
            rimPaint.shader = LinearGradient(
                0f, 0f, fw, fh,
                intArrayOf(
                    Color.argb(topLeftA, rimRgb, rimRgb, rimRgb),
                    Color.argb(midA, rimRgb, rimRgb, rimRgb),
                    Color.argb(botRightA, rimRgb, rimRgb, rimRgb),
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            val inset = strokeW / 2f
            pillRect.set(inset, inset, fw - inset, fh - inset)
            canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
        }
    }
}

/** 原生质感圆角矢量播放/暂停图标 */
private class PlayPauseDrawable(private var playing: Boolean) : Drawable() {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val path = Path()
    private var lastEffectSize = -1f

    fun setPlaying(isPlaying: Boolean) {
        if (playing != isPlaying) {
            playing = isPlaying
            invalidateSelf()
        }
    }

    fun setTintColor(color: Int) {
        if (barPaint.color != color || playPaint.color != color) {
            barPaint.color = color
            playPaint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val iconSize = Math.min(w, h) * 0.78f
        if (playing) {
            val barW = iconSize * 0.24f
            val barH = iconSize * 0.84f
            val gap = iconSize * 0.26f
            val r = barW * 0.5f
            rect.set(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f)
            canvas.drawRoundRect(rect, r, r, barPaint)
            rect.set(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f)
            canvas.drawRoundRect(rect, r, r, barPaint)
        } else {
            if (Math.abs(iconSize - lastEffectSize) > 0.5f) {
                lastEffectSize = iconSize
                playPaint.pathEffect = CornerPathEffect(iconSize * 0.14f)
            }
            val halfH = iconSize * 0.46f
            val halfW = iconSize * 0.42f
            val offsetX = iconSize * 0.07f
            path.reset()
            path.moveTo(cx - halfW + offsetX, cy - halfH)
            path.lineTo(cx + halfW + offsetX, cy)
            path.lineTo(cx - halfW + offsetX, cy + halfH)
            path.close()
            canvas.drawPath(path, playPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        barPaint.alpha = alpha
        playPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        barPaint.colorFilter = colorFilter
        playPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 零 requestLayout 自绘页码点：切卡只调 invalidate()，避免触发全窗口重排惊动音乐锁屏布局/流光层 */
private class PageDotsView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private var total = 0
    private var active = 0
    private var darkFg = false

    fun update(newTotal: Int, newActive: Int, isDarkFg: Boolean) {
        if (total == newTotal && active == newActive && darkFg == isDarkFg) return
        total = newTotal
        active = newActive
        darkFg = isDarkFg
        val targetVis = if (total > 1) VISIBLE else GONE
        if (visibility != targetVis) visibility = targetVis
        if (total > 1) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (total <= 1 || width <= 0 || height <= 0) return
        val maxDots = Math.min(total, 5)
        val mappedActive = if (total <= 5) active.coerceIn(0, maxDots - 1)
        else ((active * (maxDots - 1)) / (total - 1)).coerceIn(0, maxDots - 1)
        val activeColor = if (darkFg) Color.argb(216, 24, 24, 28) else Color.argb(232, 255, 255, 255)
        val idleColor = if (darkFg) Color.argb(72, 24, 24, 28) else Color.argb(92, 255, 255, 255)
        val activeW = 8f * density
        val idleW = 3f * density
        val dotH = 3f * density
        val gap = 3f * density
        val radius = dotH / 2f
        val totalW = activeW + (maxDots - 1) * idleW + (maxDots - 1) * gap
        var x = (width - totalW) / 2f
        val top = (height - dotH) / 2f
        for (i in 0 until maxDots) {
            val isCur = i == mappedActive
            val w = if (isCur) activeW else idleW
            paint.color = if (isCur) activeColor else idleColor
            rect.set(x, top, x + w, top + dotH)
            canvas.drawRoundRect(rect, radius, radius, paint)
            x += w + gap
        }
    }
}

private object Island {
    private val controllers = WeakHashMap<ViewGroup, Controller>()
    private val sbnFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val entryFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()

    // 通知区 / 时钟与指纹避让 / 锁屏折叠算法状态
    @Volatile private var areaCounterRef: WeakReference<Any>? = null
    @Volatile private var stackAlgoRef: WeakReference<Any>? = null
    @Volatile private var lastRealTop: Int = -1
    @Volatile private var internalTopPush = false
    @Volatile private var internalNtfStateUpdate = false
    @Volatile var globalCfg: Config.Cfg = Config.Cfg()
    @Volatile private var lastLoggedFpArea = ""
    @Volatile private var lastLoggedLiveSig = ""

    // 荣耀音乐锁屏模式状态
    @Volatile var musicKeyguardHooked = false
    @Volatile private var musicKeyguardActive = false

    // 荣耀原生媒体面板状态
    @Volatile private var mediaPanelRef: WeakReference<Any>? = null
    @Volatile private var mediaDataRef: WeakReference<Any>? = null

    // 荣耀原生快捷按钮同步取色（与手电筒/相机同源，默认中性微白毛玻璃，不发蓝发黑）
    @Volatile var nativeBackplaneColor: Int = Color.argb(46, 255, 255, 255)
    @Volatile var nativeIconColor: Int = Color.WHITE
    @Volatile var isDarkForeground: Boolean = false
    @Volatile private var lastLoggedThemeSig = ""
    @Volatile private var lastLoggedGlassSig = ""

    private fun resolvePickedIntColor(colorObj: Any?): Int? {
        if (colorObj == null) return null
        val cl = LockIslandHook.systemUiClassLoader ?: return null
        return try {
            val mgrCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_ENGINE_MGR_CLASS, cl)
            val mgr = XposedHelpers.callStaticMethod(mgrCls, "getInstance") ?: return null
            val svc = XposedHelpers.callMethod(mgr, "getColorPickService") ?: return null
            XposedHelpers.callMethod(svc, "getIntColor", colorObj) as? Int
        } catch (_: Throwable) { null }
    }

    private fun isColorDark(color: Int): Boolean {
        val luma = (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
        return luma < 0.48f
    }

    /**
     * 对齐荣耀原生 KeyguardBusinessDataProvider.isTransparentBg() / GlassEffectStrategy (kge029.c) 规则：
     * - 音乐锁屏下背景由窗口内 MusicKeyguardContainer 绘制，必须关掉跨窗口穿透（setLayerBackdrop(false)），
     *   才能与手电筒/相机一样实时采样当前歌曲封面模糊背景；
     * - 普通锁屏下若为透明窗口壁纸（KeyguardWallpaper.needTransparentBackground() == true），
     *   走 setLayerBackdrop(true) 实时采样底层锁屏壁纸，静态/景深窗内壁纸则同样走窗内采样。
     */
    fun shouldUseWindowBackdrop(ctx: Context): Boolean {
        if (isInMusicKeyguardMode()) return false
        val cl = LockIslandHook.systemUiClassLoader ?: return true
        return try {
            val wpCls = XposedHelpers.findClass("com.hihonor.keyguard.wallpaper.KeyguardWallpaper", cl)
            val inst = XposedHelpers.callStaticMethod(wpCls, "getInst", ctx) ?: return true
            XposedHelpers.callMethod(inst, "needTransparentBackground") as? Boolean ?: true
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * 主胶囊原生玻璃下发：
     * - 返回 2：按荣耀 MagicOS 11 ViewBlur.blurIconBackground / GlassEffectStrategy 同款液态玻璃参数自建 HnMaterial，
     *   HnMaterialOpt 动态跟随 shouldUseWindowBackdrop(ctx) 设置 setLayerBackdrop(wb)（不走 setLayer(true)），
     *   普通锁屏采样实时锁屏壁纸、音乐锁屏实时采样 MusicKeyguardContainer 封面模糊背景，
     *   与两侧手电筒/相机完全同源且避免音乐播控下半部分流光闪烁；
     * - 返回 1：回退 KeyguardBlurUtils.drawBlurEffect 原生 GPU 毛玻璃；
     * - 返回 0：未启用，交由 applySystemGlass() 走 HnMaterial/区域模糊回退。
     */
    fun applyNativeGlassBlur(ctx: Context, view: View, cornerRadiusPx: Int): Int {
        val cl = LockIslandHook.systemUiClassLoader ?: return 0
        try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = try {
                XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            } catch (_: Throwable) { false }
            if (!open) return 0

            // 首选：与手电筒/相机按钮完全同参数的 HnMaterial 液态玻璃 + 动态 layerBackdrop（普通锁屏采壁纸，音乐锁屏采封面背景）
            try {
                val enableGlass = try {
                    XposedHelpers.callStaticMethod(blurCls, "isEnableGlass", ctx) as? Boolean ?: false
                } catch (_: Throwable) { false }
                if (enableGlass && view.height > 0) {
                    val useWindowBackdrop = shouldUseWindowBackdrop(ctx)
                    val mPkg = "com.hihonor.android.graphics.material."
                    val aPkg = mPkg + "atomiceffect."
                    try {
                        val viewBlurCls = XposedHelpers.findClass(LockIslandHook.VIEW_BLUR_CLASS, cl)
                        XposedHelpers.callStaticMethod(viewBlurCls, "removeBlur", view)
                    } catch (_: Throwable) {}

                    val factoryCls = XposedHelpers.findClass(mPkg + "HnMaterialFactory", cl)
                    val mat = XposedHelpers.callStaticMethod(factoryCls, "createMaterial", 2)
                    val isLiquid = try {
                        XposedHelpers.callStaticMethod(blurCls, "isLiquidGlassType", ctx) as? Boolean ?: true
                    } catch (_: Throwable) { true }
                    if (isLiquid) {
                        val glassCls = XposedHelpers.findClass(aPkg + "GlassParamEx", cl)
                        val glass = glassCls.getConstructor(
                            Int::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                        ).newInstance(0, 0f, 0.2f)
                        XposedHelpers.callMethod(glass, "setDepth", 0.5f)
                        XposedHelpers.callMethod(glass, "setDispersion", 0.3f)
                        XposedHelpers.callMethod(glass, "setThickness", 6.0f)
                        XposedHelpers.callMethod(mat, "setGlassParamEx", glass)
                    }

                    val blurParamCls = XposedHelpers.findClass(aPkg + "BlurParamEx", cl)
                    val blurParam = blurParamCls.getConstructor(
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).newInstance(10f, 1.3f, 0f, 2)
                    XposedHelpers.callMethod(blurParam, "setBrightnessParams", 0.08f, 0.08f, 0.08f, 0.08f)
                    XposedHelpers.callMethod(
                        blurParam,
                        "setMultiMaskColors",
                        intArrayOf(0x00FFFFFF, 0x00FFFFFF),
                        arrayOf(BlendMode.SRC_OVER, BlendMode.PLUS),
                    )
                    XposedHelpers.callMethod(mat, "setBlurParamEx", blurParam)

                    val shapeCls = XposedHelpers.findClass(aPkg + "ShapeParamEx", cl)
                    @Suppress("UNCHECKED_CAST")
                    val shapeEnum = XposedHelpers.findClass(aPkg + "ShapeParamEx\$Shape", cl) as Class<out Enum<*>>
                    val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                        .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), view.height / 2f)
                    XposedHelpers.callMethod(mat, "setShapeParamEx", shape)

                    val edgeCls = XposedHelpers.findClass(aPkg + "EdgeLightParamEx", cl)
                    val edge = edgeCls.getConstructor(
                        Int::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    ).newInstance(250, 6.0f)
                    XposedHelpers.callMethod(edge, "setColor", 0x4DFFFFFF)
                    XposedHelpers.callMethod(mat, "setEdgeLightParamEx", edge)

                    val opt = XposedHelpers.findClass(mPkg + "HnMaterialOpt", cl).getConstructor().newInstance()
                    try { XposedHelpers.callMethod(opt, "setClearBackground", true) } catch (_: Throwable) {}
                    XposedHelpers.callMethod(opt, "setLayerBackdrop", useWindowBackdrop)

                    val mgrCls = XposedHelpers.findClass(mPkg + "HnMaterialManager", cl)
                    mgrCls.getMethod(
                        "setHnMaterial",
                        View::class.java,
                        XposedHelpers.findClass(mPkg + "HnMaterial", cl),
                        opt.javaClass,
                    ).invoke(null, view, mat, opt)

                    val gSig = "viewblur-backdrop:${view.width}x${view.height}:wb=$useWindowBackdrop"
                    if (lastLoggedGlassSig != gSig) {
                        lastLoggedGlassSig = gSig
                        LockIslandHook.diag("glass: ViewBlur-matched glass applied (${view.width}x${view.height}, windowBackdrop=$useWindowBackdrop)")
                    }
                    return 2
                }
            } catch (t: Throwable) {
                LockIslandHook.diag("glass: ViewBlur-matched glass fallback: ${t.message}")
            }

            // 次选：KeyguardBlurUtils.drawBlurEffect
            XposedHelpers.callStaticMethod(blurCls, "drawBlurEffect", ctx, view, cornerRadiusPx)
            return 1
        } catch (_: Throwable) {
            return 0
        }
    }

    fun applyNativeGlassBlurRounded(ctx: Context, view: View, cornerRadiusPx: Int): Int {
        val cl = LockIslandHook.systemUiClassLoader ?: return 0
        try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = try {
                XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            } catch (_: Throwable) { false }
            if (!open) return 0
            try {
                val enableGlass = try {
                    XposedHelpers.callStaticMethod(blurCls, "isEnableGlass", ctx) as? Boolean ?: false
                } catch (_: Throwable) { false }
                if (enableGlass && view.height > 0) {
                    val useWindowBackdrop = shouldUseWindowBackdrop(ctx)
                    val mPkg = "com.hihonor.android.graphics.material."
                    val aPkg = mPkg + "atomiceffect."
                    try {
                        val viewBlurCls = XposedHelpers.findClass(LockIslandHook.VIEW_BLUR_CLASS, cl)
                        XposedHelpers.callStaticMethod(viewBlurCls, "removeBlur", view)
                    } catch (_: Throwable) {}
                    val factoryCls = XposedHelpers.findClass(mPkg + "HnMaterialFactory", cl)
                    val mat = XposedHelpers.callStaticMethod(factoryCls, "createMaterial", 2)
                    val glassCls = XposedHelpers.findClass(aPkg + "GlassParamEx", cl)
                    val glass = glassCls.getConstructor(
                        Int::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    ).newInstance(0, 0f, 0.16f)
                    XposedHelpers.callMethod(glass, "setDepth", 0.45f)
                    XposedHelpers.callMethod(glass, "setDispersion", 0.25f)
                    XposedHelpers.callMethod(glass, "setThickness", 5.5f)
                    XposedHelpers.callMethod(mat, "setGlassParamEx", glass)

                    val blurParamCls = XposedHelpers.findClass(aPkg + "BlurParamEx", cl)
                    val blurParam = blurParamCls.getConstructor(
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).newInstance(14f, 1.35f, 0f, 2)
                    XposedHelpers.callMethod(blurParam, "setBrightnessParams", 0.06f, 0.06f, 0.06f, 0.06f)
                    XposedHelpers.callMethod(
                        blurParam,
                        "setMultiMaskColors",
                        intArrayOf(0x00FFFFFF, 0x00FFFFFF),
                        arrayOf(BlendMode.SRC_OVER, BlendMode.PLUS),
                    )
                    XposedHelpers.callMethod(mat, "setBlurParamEx", blurParam)

                    val shapeCls = XposedHelpers.findClass(aPkg + "ShapeParamEx", cl)
                    @Suppress("UNCHECKED_CAST")
                    val shapeEnum = XposedHelpers.findClass(aPkg + "ShapeParamEx\$Shape", cl) as Class<out Enum<*>>
                    val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                        .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), cornerRadiusPx.toFloat())
                    XposedHelpers.callMethod(mat, "setShapeParamEx", shape)

                    val edgeCls = XposedHelpers.findClass(aPkg + "EdgeLightParamEx", cl)
                    val edge = edgeCls.getConstructor(Int::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                        .newInstance(250, 5.5f)
                    XposedHelpers.callMethod(edge, "setColor", 0x4DFFFFFF)
                    XposedHelpers.callMethod(mat, "setEdgeLightParamEx", edge)

                    val opt = XposedHelpers.findClass(mPkg + "HnMaterialOpt", cl).getConstructor().newInstance()
                    try { XposedHelpers.callMethod(opt, "setClearBackground", true) } catch (_: Throwable) {}
                    XposedHelpers.callMethod(opt, "setLayerBackdrop", useWindowBackdrop)

                    val mgrCls = XposedHelpers.findClass(mPkg + "HnMaterialManager", cl)
                    mgrCls.getMethod(
                        "setHnMaterial",
                        View::class.java,
                        XposedHelpers.findClass(mPkg + "HnMaterial", cl),
                        opt.javaClass,
                    ).invoke(null, view, mat, opt)
                    return 2
                }
            } catch (_: Throwable) {}
            XposedHelpers.callStaticMethod(blurCls, "drawBlurEffect", ctx, view, cornerRadiusPx)
            return 1
        } catch (_: Throwable) {
            return 0
        }
    }

    fun drawNativeHighlightStroke(canvas: Canvas, w: Int, h: Int, path: Path): Boolean {
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            if (!open) return false
            val transCls = XposedHelpers.findClass(LockIslandHook.TRANSPARENCY_UTILS_CLASS, cl)
            XposedHelpers.callStaticMethod(transCls, "drawHighLightStroke", canvas, w, h, path)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun onBottomToolBackplaneColorUpdated(colorObj: Any?) {
        val c = resolvePickedIntColor(colorObj) ?: return
        nativeBackplaneColor = c
        notifyAdaptiveAppearanceChanged()
    }

    fun onBottomToolIconColorUpdated(colorObj: Any?) {
        val c = resolvePickedIntColor(colorObj) ?: return
        nativeIconColor = c
        isDarkForeground = isColorDark(c)
        notifyAdaptiveAppearanceChanged()
    }

    /** 首次挂载时直接从右侧相机快捷按钮背景读取当前颜色，确保首帧即对齐两侧按钮 */
    fun seedColorsFromShortcut(shortcut: View?) {
        if (shortcut == null) return
        try {
            val bgView = XposedHelpers.getObjectField(shortcut, "mToolsIconBackground") as? View
            val gd = bgView?.background as? GradientDrawable
            val c = gd?.color?.defaultColor
            if (c != null && c != 0) {
                nativeBackplaneColor = c
            }
        } catch (_: Throwable) {}
    }

    private fun notifyAdaptiveAppearanceChanged() {
        val sig = String.format("bp=#%08X fg=#%08X darkFg=%b", nativeBackplaneColor, nativeIconColor, isDarkForeground)
        if (sig != lastLoggedThemeSig) {
            lastLoggedThemeSig = sig
            LockIslandHook.diag("theme: synced $sig")
        }
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.applyAdaptiveAppearance() }
    }

    private val OVERLAY_SIBLING_CLASSES = setOf(
        "com.android.systemui.controllercenter.HnControlCenterScrollView",
        "com.android.systemui.controllercenter.HnControlCenterHeader",
        "com.android.systemui.statusbar.notification.header.HnNotificationCenterHeader",
    )

    fun bindAreaCounter(counter: Any) {
        areaCounterRef = WeakReference(counter)
    }

    fun bindStackAlgo(algo: Any) {
        stackAlgoRef = WeakReference(algo)
    }

    private fun anyShadeOverlayOpen(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isShadeOverlayOpenPublic() }
    }

    fun shouldSuppressNativeCountView(): Boolean {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return false
        if (LockIslandHook.statusBarState != 1) return false
        if (anyShadeOverlayOpen()) return false
        return true
    }

    /** 音乐锁屏下：放行音乐播放器卡（MediaContainerView），将其余常驻卡（外卖等 DynamicCardView / 新通知）收进锁屏岛 */
    fun shouldFoldNonMediaRowInMusicKeyguard(row: View): Boolean {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return false
        if (LockIslandHook.statusBarState != 1) return false
        if (!isInMusicKeyguardMode()) return false
        if (anyShadeOverlayOpen()) return false
        val name = row.javaClass.name
        return !name.contains("MediaContainer")
    }

    fun resetStackAlgoDragProgress() {
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState")
            if (stateObj != null) {
                XposedHelpers.setFloatField(stateObj, "mKeyguardNtfTranslationProgress", 0f)
            }
            val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
            if (hwStack != null) {
                XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
            }
        } catch (_: Throwable) {}
    }

    /** 展开锁屏通知前，确保 HwStackScrollAlgorithmImpl 不停留在 NUMBER(2) 数量态 */
    fun unfoldKeyguardStackIfNeeded(preferList: Boolean = false) {
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val curState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
            if (curState == 2) {
                val style = try {
                    val ctrl = XposedHelpers.getObjectField(algo, "mKeyguardNtfController")
                    if (ctrl != null) XposedHelpers.callMethod(ctrl, "getKeyguardNtfStyle") as? Int ?: 1
                    else 1
                } catch (_: Throwable) { 1 }
                val target = if (!preferList && style == 3) 3 else 1
                internalNtfStateUpdate = true
                try {
                    XposedHelpers.callMethod(algo, "updateKeyguardNtfState", target, "lockisland expand")
                    XposedHelpers.setFloatField(stateObj, "mKeyguardNtfTranslationProgress", 0f)
                    val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
                    if (hwStack != null) {
                        XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
                    }
                    LockIslandHook.diag("fold: unfolded keyguard stack 2 -> $target (sysStyle=$style)")
                } finally {
                    internalNtfStateUpdate = false
                }
            }
        } catch (t: Throwable) {
            LockIslandHook.diag("unfoldKeyguardStackIfNeeded failed: ${t.message}")
        }
    }

    fun onKeyguardStackDragReleaseTouch(p: XC_MethodHook.MethodHookParam) {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1 || isInMusicKeyguardMode()) return
        val algo = p.thisObject
        val deltaY = p.args[0] as? Float ?: return
        val velocityY = p.args[1] as? Int ?: return
        if (deltaY <= 0f) return

        val expandedCtrls = synchronized(controllers) {
            controllers.values.filter { it.isExpandedOnNormalLockscreen() }
        }
        if (expandedCtrls.isEmpty()) return

        try {
            val distThresh = XposedHelpers.getFloatField(algo, "mKeyguardNtfChangeStateSlideDistanceThreshold")
            val velThresh = XposedHelpers.getFloatField(algo, "mKeyguardNtfChangeStateVelocityThreshold")
            val metThreshold = Math.abs(deltaY) > distThresh || Math.abs(velocityY.toFloat()) > velThresh
            if (!metThreshold) return

            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val ntfState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")

            val willFoldToNumber = when (ntfState) {
                3 -> true // 堆叠态下滑 -> 原厂折叠为数量(2)
                1 -> {
                    val amb = XposedHelpers.getObjectField(algo, "mAmbientState")
                    val scrollY = if (amb != null) XposedHelpers.getIntField(amb, "mScrollY") else 0
                    val childCount = XposedHelpers.getIntField(algo, "mKeyguardListStyleChildCount")
                    scrollY <= 0 && childCount <= 1
                }
                else -> false
            }
            if (!willFoldToNumber) return

            XposedHelpers.setBooleanField(algo, "mNotifyTouchUp", true)
            LockIslandHook.diag("fold: intercepted swipe-down (state=$ntfState dy=$deltaY vy=$velocityY) -> collapse to island")
            expandedCtrls.forEach { it.onNativeSwipeDownFoldToIsland() }
            p.result = true
        } catch (t: Throwable) {
            LockIslandHook.diag("onKeyguardStackDragReleaseTouch hook err: ${t.message}")
        }
    }

    private fun anyExpandingFromMusicKeyguard(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isExpandingFromMusicKeyguardPublic() }
    }

    /** 音乐锁屏下强制切入 NUMBER(2) 折叠态，配合 isResidentRowForNumber 让所有非音乐通知（含睡眠/微信/外卖）统一收进锁屏岛 */
    fun collapseStackForMusicKeyguard() {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1 || !isInMusicKeyguardMode()) return
        if (anyShadeOverlayOpen() || anyExpandingFromMusicKeyguard()) return
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val curState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
            if (curState != 2) {
                internalNtfStateUpdate = true
                try {
                    XposedHelpers.callMethod(algo, "updateKeyguardNtfState", 2, "lockisland music keyguard")
                    val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
                    if (hwStack != null) {
                        XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
                    }
                    LockIslandHook.diag("mk: collapsed keyguard stack $curState -> 2 (dedup non-media notifs)")
                } finally {
                    internalNtfStateUpdate = false
                }
            }
        } catch (t: Throwable) {
            LockIslandHook.diag("collapseStackForMusicKeyguard failed: ${t.message}")
        }
    }

    fun onUpdateKeyguardNtfState(p: XC_MethodHook.MethodHookParam) {
        if (internalNtfStateUpdate) return
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1) return
        val newState = p.args[0] as? Int ?: return
        val reason = p.args[1] as? String ?: return

        // 音乐锁屏期间：阻止系统将通知栈从 NUMBER(2) 展开为 STACK(3)/LIST(1)（避免与底部锁屏岛重复展示）
        if (isInMusicKeyguardMode()) {
            if (newState != 2 && !anyExpandingFromMusicKeyguard() && !anyShadeOverlayOpen()) {
                p.result = null
            }
            return
        }

        if (newState != 2) return

        val expandedCtrls = synchronized(controllers) {
            controllers.values.filter { it.isExpandedOnNormalLockscreen() }
        }
        if (expandedCtrls.isEmpty()) return

        if (reason == "slide down list or stack") {
            LockIslandHook.diag("fold: intercepted updateKeyguardNtfState(2, '$reason') -> collapse to island")
            expandedCtrls.forEach { it.onNativeSwipeDownFoldToIsland() }
            p.result = null
        } else if (reason == "click Blank to be closed") {
            // 用户要求移除点击空白处收起（避免误触），拦截原厂空白点击折叠为数量
            LockIslandHook.diag("fold: blocked native blank-tap collapse ('$reason')")
            p.result = null
        }
    }

    private fun isAreaCounterDreaming(counter: Any?): Boolean {
        if (counter == null) return false
        return try {
            XposedHelpers.getBooleanField(counter, "mIsDreaming")
        } catch (_: Throwable) { false }
    }

    private fun readLiveEmptyTop(counter: Any?): Int {
        if (counter == null) return -1
        return try {
            val areas = XposedHelpers.callMethod(counter, "getNotificationArea") as? IntArray
            areas?.getOrNull(1) ?: -1
        } catch (_: Throwable) { -1 }
    }

    private fun resolveNoFingerBottomPx(counter: Any, styleType: Int = 0): Int {
        val res = try {
            XposedHelpers.getObjectField(counter, "mResources") as? Resources
        } catch (_: Throwable) { null } ?: return -1
        val resName = if (styleType == 103) "upper_style_no_finger_big_bottom" else "upper_style_no_finger_bottom"
        val id = res.getIdentifier(resName, "dimen", "com.android.systemui")
        return if (id != 0) res.getDimensionPixelSize(id) else (108f * res.displayMetrics.density).toInt()
    }

    fun onCountUpperTypeBottom(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        try {
            val styleType = p.args.getOrNull(1) as? Int ?: 0
            val bottom = resolveNoFingerBottomPx(p.thisObject, styleType)
            if (bottom > 0) p.result = bottom
        } catch (_: Throwable) {}
    }

    fun onSetArea(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        if (isAreaCounterDreaming(p.thisObject)) return
        try {
            val top = p.args[0] as? Int ?: return
            val bottom = p.args[1] as? Int ?: return
            val res = XposedHelpers.getObjectField(p.thisObject, "mResources") as? Resources ?: return
            val screenH = res.displayMetrics.heightPixels
            val styleType = try { XposedHelpers.getIntField(p.thisObject, "mStyleType") } catch (_: Throwable) { 0 }
            val noFingerBottom = resolveNoFingerBottomPx(p.thisObject, styleType)
            if (screenH <= 0 || noFingerBottom <= 0) return
            val targetBottom = screenH - noFingerBottom
            if (bottom in (top + 1) until targetBottom) {
                p.args[1] = targetBottom
                val sig = "setArea:$top,$bottom->$targetBottom"
                if (sig != lastLoggedFpArea) {
                    lastLoggedFpArea = sig
                    LockIslandHook.diag("fpAvoid: $sig (screenH=$screenH noFpMargin=$noFingerBottom)")
                }
            }
        } catch (_: Throwable) {}
    }

    /** 解除锁屏实际渲染时 ClockViewParent.getPositionY() 的指纹高度夹紧，保留用户在编辑器里拖放的原始 Y 位置 */
    fun onClockGetPositionY(p: XC_MethodHook.MethodHookParam) {
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        try {
            val self = p.thisObject
            val curDefault = XposedHelpers.getBooleanField(self, "mCurDefaultClock")
            val padTop = XposedHelpers.getIntField(self, "mPaddingTop")
            if (curDefault && padTop != 0) return // 默认时钟无指纹夹紧，交原逻辑

            var posY = XposedHelpers.getIntField(self, "mPositionY")
            if (posY == 0) {
                val factory = XposedHelpers.getObjectField(self, "mFactory")
                if (factory != null) {
                    posY = XposedHelpers.callMethod(factory, "getPositionY") as? Int ?: 0
                    XposedHelpers.setIntField(self, "mPositionY", posY)
                }
            }
            p.result = posY
        } catch (_: Throwable) {}
    }

    fun triggerAreaRefreshForFingerprintToggle() {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        try {
            XposedHelpers.callMethod(counter, "refreshArea", false, false)
            val areas = XposedHelpers.callMethod(counter, "getNotificationArea") as? IntArray
            LockIslandHook.diag(
                "fpAvoid: refreshArea done -> disableFpAvoid=${globalCfg.disableFingerprintAvoidance} areas=${areas?.contentToString()}"
            )
        } catch (t: Throwable) {
            LockIslandHook.diag("fpAvoid refresh failed: ${t.message}")
        }
    }

    private fun anyControllerSuppressingClock(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isSuppressingClockAvoidance() }
    }

    fun shouldSuppressClockScaleNow(): Boolean {
        val counter = areaCounterRef?.get()
        if (isAreaCounterDreaming(counter)) return false
        return anyControllerSuppressingClock()
    }

    fun onUpdateTopPosition(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        if (internalTopPush) return
        val incomingTop = p.args[0] as? Int ?: return
        val emptyTop = readLiveEmptyTop(p.thisObject)
        lastRealTop = incomingTop
        if (emptyTop > 0 && anyControllerSuppressingClock() && incomingTop < emptyTop) {
            p.args[0] = emptyTop
        }
    }

    fun onGetNtfTopPosition(p: XC_MethodHook.MethodHookParam) {
        val returned = p.result as? Int ?: return
        if (!anyControllerSuppressingClock()) return
        val counter = try {
            XposedHelpers.getObjectField(p.thisObject, "mNotificationAreaCounter")
        } catch (_: Throwable) { null } ?: areaCounterRef?.get() ?: return
        areaCounterRef = WeakReference(counter)
        val emptyTop = readLiveEmptyTop(counter)
        if (emptyTop > 0 && returned < emptyTop) {
            p.result = emptyTop
        }
    }

    fun onKgInfoTopPositionChanged(p: XC_MethodHook.MethodHookParam) {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        if (!anyControllerSuppressingClock()) return
        val incomingTop = p.args[0] as? Int ?: return
        val emptyTop = readLiveEmptyTop(counter)
        if (emptyTop > 0 && incomingTop < emptyTop) {
            p.args[0] = emptyTop
        }
    }

    fun pushClockTop(suppressAvoidance: Boolean, animate: Boolean = true) {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        val emptyTop = readLiveEmptyTop(counter)
        val target = if (suppressAvoidance) {
            if (emptyTop > 0) emptyTop else return
        } else {
            if (lastRealTop > 0) lastRealTop else return
        }
        try {
            internalTopPush = true
            XposedHelpers.callMethod(counter, "updateTopPosition", target, animate, 0L)
        } catch (t: Throwable) {
            LockIslandHook.diag("pushClockTop failed: ${t.message}")
        } finally {
            internalTopPush = false
        }
    }

    fun onMusicKeyguardModeChanging(modeName: String) {
        val entering = modeName != "NORMAL"
        musicKeyguardActive = entering
        LockIslandHook.diag("mk: changeMode -> $modeName (entering=$entering)")
        val list = synchronized(controllers) { controllers.values.toList() }
        if (entering) {
            list.forEach { it.onEnteringMusicKeyguard() }
        } else {
            list.forEach { it.onExitingMusicKeyguardImmediate() }
        }
    }

    fun onMusicKeyguardModeChanged(modeName: String) {
        val entering = modeName != "NORMAL"
        musicKeyguardActive = entering
        if (!entering) {
            val list = synchronized(controllers) { controllers.values.toList() }
            list.forEach { it.onExitedMusicKeyguard() }
        }
    }

    fun onMediaPanelBound(panel: Any, mediaData: Any?) {
        mediaPanelRef = WeakReference(panel)
        if (mediaData != null) mediaDataRef = WeakReference(mediaData)
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.invalidateSignature() }
    }

    fun getNativeAlbumDrawable(): Drawable? {
        val panel = mediaPanelRef?.get() ?: return null
        return try {
            val holder = XposedHelpers.callMethod(panel, "getMediaViewHolder") ?: return null
            val album = XposedHelpers.getObjectField(holder, "albumView") as? ImageView ?: return null
            album.drawable?.constantState?.newDrawable()?.mutate() ?: album.drawable
        } catch (_: Throwable) { null }
    }

    fun getNativePlayPauseDrawable(): Drawable? {
        val panel = mediaPanelRef?.get() ?: return null
        return try {
            val holder = XposedHelpers.callMethod(panel, "getMediaViewHolder") ?: return null
            val candidates = listOf("action0", "action1", "action2", "action3", "action4").mapNotNull { name ->
                try { XposedHelpers.getObjectField(holder, name) as? ImageButton } catch (_: Throwable) { null }
            }
            val matched = candidates.firstOrNull { btn ->
                btn.visibility == View.VISIBLE && btn.drawable != null &&
                    btn.contentDescription?.toString()?.let { d ->
                        d.contains("播放") || d.contains("暂停") ||
                            d.contains("play", true) || d.contains("pause", true)
                    } == true
            }
            matched?.drawable?.constantState?.newDrawable()?.mutate()
        } catch (_: Throwable) { null }
    }

    fun isInMusicKeyguardMode(): Boolean {
        if (musicKeyguardHooked) return musicKeyguardActive
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val cls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
            val inst = XposedHelpers.callStaticMethod(cls, "getInstance") ?: return false
            XposedHelpers.callMethod(inst, "isInMusicKeyguardMode") as? Boolean ?: false
        } catch (_: Throwable) { false }
    }

    fun exitNativeMusicKeyguard(): Boolean {
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val mkCls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
            val mkInst = XposedHelpers.callStaticMethod(mkCls, "getInstance") ?: return false
            XposedHelpers.callMethod(mkInst, "forceExitMusicKeyguard")
            LockIslandHook.diag("mk: forceExitMusicKeyguard invoked from island tap")
            true
        } catch (t: Throwable) {
            LockIslandHook.diag("forceExitMusicKeyguard failed: ${t.message}")
            false
        }
    }

    fun enterNativeMusicKeyguard(): Boolean {
        val panel = mediaPanelRef?.get()
        val data = mediaDataRef?.get()
        if (panel != null) {
            try {
                val finalData = data ?: try {
                    val cl = LockIslandHook.systemUiClassLoader
                    val mkCls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
                    val mkInst = XposedHelpers.callStaticMethod(mkCls, "getInstance")
                    XposedHelpers.callMethod(mkInst, "getMediaData")
                } catch (_: Throwable) { null }
                XposedHelpers.callMethod(panel, "enterMusicKeyGuard", finalData, true)
                LockIslandHook.diag("tap: albumCover -> enterMusicKeyGuard invoked")
                return true
            } catch (t: Throwable) {
                LockIslandHook.diag("enterMusicKeyGuard failed: ${t.message}")
            }
        }
        return false
    }

    fun onStateEntering(state: Int) {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.onStateEntering(state) }
    }

    fun onStateChanged() {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.applyGate() }
    }

    fun dispatchTouchIfHit(host: View, ev: MotionEvent): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        for (c in list) {
            if (c.dispatchTouchIfHit(host, ev)) return true
        }
        return false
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
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        private val easeInOut = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        private val jellyBounce = OvershootInterpolator(1.35f)

        private class CardSlotViews(
            val root: LinearLayout,
            val artWrap: FrameLayout,
            val art: ImageView,
            val artRing: View,
            val liveDot: View,
            val title: TextView,
            val sub: TextView,
            val badge: TextView,
            val playBtn: ImageView,
            val playPauseVector: PlayPauseDrawable,
            var lastArtIsMusic: Boolean? = null,
            var artTrackKey: String = "",
            var artRotAnim: ObjectAnimator? = null,
        )

        private var root: FrameLayout? = null
        private var capsuleHost: FrameLayout? = null
        private var backCapsule: LiquidGlassCapsuleView? = null
        private var backSlot: CardSlotViews? = null
        private var capsule: LiquidGlassCapsuleView? = null
        private var frontSlot: CardSlotViews? = null
        private var capsuleContent: LinearLayout? = null
        private var artWrap: FrameLayout? = null
        private var pageDots: PageDotsView? = null
        private var sideBracketView: CapsuleBracketView? = null
        private var cornerBracketView: CapsuleCornerBracketView? = null
        private var liveWindowPanel: LiveWindowPanel? = null
        private var livePanelMounted = false
        private var activeLiveCardId: String? = null
        private val naviHost: ImmersiveNaviHost by lazy { ImmersiveNaviHost(ctx) }
        private var restartReceiverInstalled = false
        private var lastKnownNotifKeys: Set<String> = emptySet()
        private var mountedInBottomTools = false
        private var backPreviewIndex = -1
        private var backPreviewSig = ""

        private var expanded = false
        private var weHidStack = false
        @Volatile private var shouldHideStack = false
        @Volatile private var animatingCollapse = false
        @Volatile private var animatingCapsule = false
        @Volatile private var animatingDeckSwitch = false
        @Volatile private var expandAfterMusicKeyguardExit = false
        @Volatile private var cachedCfg = Config.Cfg()
        private var lastDisableFpAvoid: Boolean? = null
        private var lastClockSuppressed = false
        private var overlaySiblings: List<View>? = null
        private var leftShortcut: View? = null
        private var rightShortcut: View? = null
        private var shortcutSynced = false
        private var probed = false
        private var lastSignature = ""
        private var lastDiagState = ""

        // 多通知优先级队列与左右滑动切换状态
        private var cards: List<IslandCard> = emptyList()
        private var activeCardIndex = 0
        private var pinnedCardId: String? = null
        private var activeMediaCtrl: MediaController? = null
        private var showingMusic = false

        // 触摸、按压光晕、左右果冻切卡与上拉展开手势状态
        private var islandOwnsTouch = false
        private var capsuleDownX = 0f
        private var capsuleDownY = 0f
        private var swipingCard = false
        private var pullingExpand = false
        private var swipeDetentFired = false
        private var pullDetentFired = false
        private val tmpLoc = IntArray(2)

        private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
        private fun dpf(v: Float): Float = v * ctx.resources.displayMetrics.density

        private val backRestScale = 0.92f
        private val backRestAlpha = 0.56f
        private val backRestContentAlpha = 0.62f
        private fun backRestTy(): Float = dpf(5f)

        private fun applyRoleInteractivity(cap: LiquidGlassCapsuleView, slot: CardSlotViews, isFront: Boolean) {
            cap.isFrontRole = isFront
            cap.isClickable = isFront
            slot.artWrap.isClickable = isFront
            slot.playBtn.isClickable = isFront
            if (!isFront) {
                cap.onPressEnd()
                cap.setPullHighlight(0f)
            }
        }

        /** 双真玻璃物理角色互换：已升至中位的原底层卡原地成为新主卡（零瞬移、零换壳），旧主卡退居背后成为新背板 */
        private fun swapDeckRoles() {
            val oldFront = capsule ?: return
            val oldFrontSlot = frontSlot ?: return
            val newFront = backCapsule ?: return
            val newFrontSlot = backSlot ?: return

            capsule = newFront
            frontSlot = newFrontSlot
            capsuleContent = newFrontSlot.root
            artWrap = newFrontSlot.artWrap

            backCapsule = oldFront
            backSlot = oldFrontSlot

            applyRoleInteractivity(oldFront, oldFrontSlot, isFront = false)
            applyRoleInteractivity(newFront, newFrontSlot, isFront = true)

            newFront.bringToFront()
            pageDots?.bringToFront()
            sideBracketView?.bringToFront()
            cornerBracketView?.bringToFront()
        }

        fun isSuppressingClockAvoidance(): Boolean =
            shouldHideStack && !expanded && cachedCfg.enabled && cachedCfg.hideOriginal && isNormalKeyguardLocked()

        fun isShadeOverlayOpenPublic(): Boolean = isShadeOverlayOpen()

        fun isExpandedOnNormalLockscreen(): Boolean =
            expanded && cachedCfg.enabled && cachedCfg.hideOriginal && isNormalKeyguardLocked()

        fun isExpandingFromMusicKeyguardPublic(): Boolean =
            expandAfterMusicKeyguardExit || expanded

        fun onNativeSwipeDownFoldToIsland() {
            runOnMainSyncOrPost {
                if (!expanded || !isNormalKeyguardLocked()) return@runOnMainSyncOrPost
                haptic(HapticFeedbackConstants.CLOCK_TICK)
                animateCollapseToIsland(resetAlgoProgressAfter = true)
            }
        }

        fun invalidateSignature() {
            lastSignature = ""
        }

        private fun haptic(constant: Int) {
            try {
                (capsule ?: root)?.performHapticFeedback(
                    constant,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
            } catch (_: Throwable) {}
        }

        /** 从专辑封面/通知图标提取主色调用于按压左侧图标时的氛围光（单色白/灰图标返回纯白，绝不兜底冷蓝） */
        private fun sampleVibrantColor(drawable: Drawable?, bitmap: Bitmap? = null): Int {
            val fallback = Color.WHITE
            val bmp: Bitmap = try {
                if (bitmap != null && !bitmap.isRecycled) {
                    Bitmap.createScaledBitmap(bitmap, 16, 16, true)
                } else if (drawable != null) {
                    val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                    val c = Canvas(b)
                    val old = drawable.copyBounds()
                    drawable.setBounds(0, 0, 16, 16)
                    drawable.draw(c)
                    drawable.bounds = old
                    b
                } else return fallback
            } catch (_: Throwable) { return fallback }

            return try {
                var rSum = 0f; var gSum = 0f; var bSum = 0f; var wSum = 0f
                val hsv = FloatArray(3)
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        val px = bmp.getPixel(x, y)
                        val a = Color.alpha(px)
                        if (a < 100) continue
                        Color.colorToHSV(px, hsv)
                        // 过滤纯黑白灰（如白色睡眠单色图标），仅对真正有彩色的图标取主色
                        if (hsv[1] < 0.18f || hsv[2] < 0.14f) continue
                        val weight = (0.15f + hsv[1] * hsv[1] * 2.5f) * (0.4f + hsv[2] * 0.6f)
                        rSum += Color.red(px) * weight
                        gSum += Color.green(px) * weight
                        bSum += Color.blue(px) * weight
                        wSum += weight
                    }
                }
                if (wSum <= 0.01f) fallback else {
                    val avg = Color.rgb(
                        (rSum / wSum).toInt().coerceIn(0, 255),
                        (gSum / wSum).toInt().coerceIn(0, 255),
                        (bSum / wSum).toInt().coerceIn(0, 255),
                    )
                    // 适度提亮保鲜，保证按压时呈现柔和彩光
                    Color.colorToHSV(avg, hsv)
                    hsv[1] = hsv[1].coerceAtLeast(0.35f).coerceAtMost(0.88f)
                    hsv[2] = hsv[2].coerceAtLeast(0.76f).coerceAtMost(0.96f)
                    Color.HSVToColor(hsv)
                }
            } catch (_: Throwable) {
                fallback
            } finally {
                try { if (bmp !== bitmap) bmp.recycle() } catch (_: Throwable) {}
            }
        }

        /** 实时同步两侧快捷按钮的底色与文字亮暗极性（适配深色/暖色/极浅纯白壁纸与专辑封面） */
        fun applyAdaptiveAppearance() {
            runOnMainSyncOrPost {
                val bp = Island.nativeBackplaneColor
                val darkFg = Island.isDarkForeground
                capsule?.setThemeColors(bp, darkFg)
                backCapsule?.setThemeColors(bp, darkFg)

                val primaryFg = if (darkFg) Color.argb(235, 24, 24, 28) else Color.argb(248, 255, 255, 255)
                val subFg = if (darkFg) Color.argb(175, 24, 24, 28) else Color.argb(198, 255, 255, 255)
                val pillBg = if (darkFg) Color.argb(28, 0, 0, 0) else Color.argb(56, 255, 255, 255)
                val btnBg = if (darkFg) Color.argb(26, 0, 0, 0) else Color.argb(42, 255, 255, 255)
                val ringColor = if (darkFg) Color.argb(56, 0, 0, 0) else Color.argb(74, 255, 255, 255)

                val ringStroke = Math.max(1, (0.65f * ctx.resources.displayMetrics.density).toInt())
                for (slot in listOfNotNull(frontSlot, backSlot)) {
                    slot.title.setTextColor(primaryFg)
                    slot.sub.setTextColor(subFg)
                    slot.badge.setTextColor(primaryFg)
                    (slot.badge.background as? GradientDrawable)?.setColor(pillBg)
                    (slot.playBtn.background as? GradientDrawable)?.setColor(btnBg)
                    slot.playPauseVector.setTintColor(primaryFg)
                    slot.playBtn.drawable?.let { drw ->
                        if (drw !== slot.playPauseVector) drw.setTint(primaryFg)
                    }
                    (slot.artRing.background as? GradientDrawable)?.setStroke(ringStroke, ringColor)
                }
                if (cards.size > 1) renderPageDots(cards.size, activeCardIndex)
                sideBracketView?.setDarkForeground(darkFg)
                cornerBracketView?.setDarkForeground(darkFg)
                refreshBracketVisibility()
            }
        }

        private fun refreshBracketVisibility() {
            val style = cachedCfg.bracketStyle
            val show = !expanded && liveWindowPanel?.isOpen != true
            setVisIfChanged(sideBracketView, if (show && style == Config.BRACKET_SIDE) View.VISIBLE else View.GONE)
            setVisIfChanged(cornerBracketView, if (show && style == Config.BRACKET_CORNER) View.VISIBLE else View.GONE)
        }

        /** 音乐封面黑胶缓慢旋转（播放转、暂停定格、切歌/切非音乐归零） */
        private fun updateMusicArtRotation(slot: CardSlotViews, card: IslandCard) {
            if (card.tier != CardTier.MUSIC) {
                slot.artRotAnim?.cancel()
                slot.artRotAnim = null
                slot.artTrackKey = ""
                slot.art.rotation = 0f
                return
            }
            val trackKey = "${card.pkg}|${card.title}|${card.subtitle}"
            if (slot.artTrackKey != trackKey) {
                slot.artRotAnim?.cancel()
                slot.artRotAnim = null
                slot.artTrackKey = trackKey
                slot.art.rotation = 0f
            }
            if (card.playing) {
                val anim = slot.artRotAnim
                if (anim == null) {
                    val startRot = slot.art.rotation % 360f
                    slot.artRotAnim = ObjectAnimator.ofFloat(slot.art, View.ROTATION, startRot, startRot + 360f).apply {
                        duration = 18_000L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = LinearInterpolator()
                        start()
                    }
                } else if (anim.isPaused) {
                    anim.resume()
                } else if (!anim.isStarted) {
                    anim.start()
                }
            } else {
                slot.artRotAnim?.pause()
            }
        }

        private fun pauseAllArtRotation() {
            frontSlot?.artRotAnim?.pause()
            backSlot?.artRotAnim?.pause()
        }

        /** 新通知入岛时的轻量 Q 弹到达动效 */
        private fun playNewNotificationPop() {
            val host = capsuleHost ?: return
            if (expanded || animatingCapsule || animatingDeckSwitch || swipingCard || liveWindowPanel?.isOpen == true) return
            if (root?.visibility != View.VISIBLE) return
            host.animate().cancel()
            host.animate()
                .scaleX(1.055f)
                .scaleY(0.945f)
                .translationY(-dpf(5f))
                .setDuration(110L)
                .setInterpolator(easeOut)
                .withEndAction {
                    host.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationY(0f)
                        .setDuration(220L)
                        .setInterpolator(jellyBounce)
                        .start()
                }
                .start()
        }

        private fun label(text: String, size: Float, medium: Boolean = false): TextView =
            TextView(ctx).apply {
                this.text = text
                textSize = size
                includeFontPadding = false
                setTextColor(Color.argb(248, 255, 255, 255))
                typeface = if (medium) Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else Typeface.create("sans-serif", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

        private fun runOnMainSyncOrPost(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block()
            else handler.post(block)
        }

        private fun resetStackAnimProps() {
            stack.animate().cancel()
            stack.alpha = 1f
            stack.translationY = 0f
            stack.scaleX = 1f
            stack.scaleY = 1f
        }

        /** 音乐锁屏下主卡切为窗口内采样，静止态暂隐下层卡片文字/图标（只留底部玻璃沿），防止下层内容透过主卡玻璃重影 */
        private fun currentBackRestContentAlpha(): Float =
            if (Island.isInMusicKeyguardMode()) 0f else backRestContentAlpha

        private fun refreshDeckGlassBlur(force: Boolean = false) {
            capsule?.refreshNativeBlur(force)
            backCapsule?.refreshNativeBlur(force)
        }

        private fun resetDeckRestState() {
            animatingDeckSwitch = false
            capsule?.let { cap ->
                cap.animate().cancel()
                cap.translationX = 0f
                cap.translationY = 0f
                cap.rotation = 0f
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
                cap.onPressEnd()
            }
            capsuleContent?.let { content ->
                content.animate().cancel()
                content.alpha = 1f
                content.translationX = 0f
            }
            backCapsule?.let { back ->
                back.animate().cancel()
                back.translationX = 0f
                back.translationY = backRestTy()
                back.scaleX = backRestScale
                back.scaleY = backRestScale
                back.alpha = backRestAlpha
            }
            backSlot?.root?.let { bc ->
                bc.animate().cancel()
                bc.alpha = currentBackRestContentAlpha()
                bc.translationX = 0f
            }
        }

        private fun resetCapsuleAnimProps() {
            val host = capsuleHost ?: return
            host.animate().cancel()
            host.alpha = 1f
            host.translationY = 0f
            host.scaleX = 1f
            host.scaleY = 1f
            resetDeckRestState()
        }

        private fun isPointInView(v: View?, rawX: Float, rawY: Float, slopPx: Int = 0): Boolean {
            if (v == null || v.visibility != View.VISIBLE || v.alpha < 0.05f || v.width <= 0 || v.height <= 0) {
                return false
            }
            v.getLocationOnScreen(tmpLoc)
            val l = tmpLoc[0] - slopPx
            val t = tmpLoc[1] - slopPx
            val r = tmpLoc[0] + v.width + slopPx
            val b = tmpLoc[1] + v.height + slopPx
            return rawX >= l && rawX <= r && rawY >= t && rawY <= b
        }

        private fun isEffectivelyVisible(v: View?): Boolean {
            var cur = v
            var a = 1f
            while (cur != null) {
                if (cur.visibility != View.VISIBLE) return false
                a *= cur.alpha
                if (a < 0.1f) return false
                cur = cur.parent as? View
            }
            return true
        }

        /** 绑定底层背板到指定下标的通知卡（1:1 完整镜像主卡排版，避免重复绑定） */
        private fun ensureBackPreviewCard(targetIdx: Int) {
            if (cards.size <= 1) return
            val slot = backSlot ?: return
            val safeIdx = ((targetIdx % cards.size) + cards.size) % cards.size
            val card = cards[safeIdx]
            val sig = buildString {
                append(safeIdx).append('/').append(cards.size).append('|')
                append(card.id).append('|').append(card.tier).append('|')
                append(card.title).append('|').append(card.subtitle).append('|')
                append(card.playing).append('|').append(card.secret)
            }
            if (safeIdx == backPreviewIndex && sig == backPreviewSig) return
            backPreviewIndex = safeIdx
            backPreviewSig = sig
            bindCardToSlot(slot, card, safeIdx, cards.size, isFront = false)
        }

        /** 左右抽卡推开：上层主胶囊横向拉开露出真实底层通知卡，底层按方向实时预显目标卡并同步上浮放大变清晰（主胶囊全程 alpha=1、rotation=0 防音乐锁屏流光闪烁） */
        private fun applyHorizontalJellyDrag(dx: Float) {
            val cap = capsule ?: return
            val content = capsuleContent
            val back = backCapsule
            val backContent = backSlot?.root
            val multi = cards.size > 1
            val maxSlide = Math.max(cap.width * 0.52f, dpf(116f))
            val progress = (Math.abs(dx) / maxSlide).coerceIn(0f, 1f)

            cap.animate().cancel()
            content?.animate()?.cancel()
            if (multi) {
                // 根据当前拖动方向实时预览将要切到的那一条通知（左滑下一条 / 右滑上一条）
                val previewDelta = if (dx <= 0f) 1 else -1
                ensureBackPreviewCard(activeCardIndex + previewDelta)

                cap.translationX = (dx * 0.85f).coerceIn(-maxSlide, maxSlide)
                cap.rotation = 0f
                cap.alpha = 1f
                // 轴对齐果冻形变：沿拖动方向微微拉长、垂直微压扁
                cap.scaleX = 1f + 0.038f * progress
                cap.scaleY = 1f - 0.044f * progress
                content?.alpha = (1f - 0.18f * progress).coerceIn(0.82f, 1f)

                if (back != null && back.visibility == View.VISIBLE) {
                    back.animate().cancel()
                    val bScale = backRestScale + (1f - backRestScale) * progress
                    back.scaleX = bScale
                    back.scaleY = bScale
                    back.translationY = backRestTy() * (1f - progress)
                    back.alpha = backRestAlpha + (1f - backRestAlpha) * progress
                    backContent?.animate()?.cancel()
                    val restContentAlpha = currentBackRestContentAlpha()
                    val reveal = if (restContentAlpha < 0.01f) {
                        // 音乐锁屏下静止态隐藏，手指一推动就迅速渐显，保证拉开时下层通知立刻清晰
                        (progress * 1.85f).coerceIn(0f, 1f)
                    } else {
                        restContentAlpha + (1f - restContentAlpha) * progress
                    }
                    backContent?.alpha = reveal
                }
                val crossed = Math.abs(dx) >= dp(28)
                if (crossed && !swipeDetentFired) {
                    swipeDetentFired = true
                    haptic(HapticFeedbackConstants.CLOCK_TICK)
                } else if (!crossed && swipeDetentFired) {
                    swipeDetentFired = false
                }
            } else {
                // 单卡横向橡皮筋微形变，松手 Q 弹归位
                cap.translationX = (dx * 0.22f).coerceIn(-dpf(22f), dpf(22f))
                cap.rotation = 0f
                cap.alpha = 1f
                cap.scaleX = 1f + 0.035f * progress
                cap.scaleY = 1f - 0.035f * progress
            }
        }

        /** 向上轻拉胶囊：液态水滴拉伸抬升形变，达到临界轻震提示，松手即展开原厂系统通知栈 */
        private fun applyVerticalPullExpand(dy: Float) {
            val cap = capsule ?: return
            val back = backCapsule
            val upward = (-dy).coerceAtLeast(0f)
            val p = (upward / dpf(88f)).coerceIn(0f, 1f)

            cap.animate().cancel()
            cap.translationY = -dpf(24f) * p
            cap.scaleX = 1f + 0.075f * p
            cap.scaleY = 1f + 0.14f * p
            cap.setPullHighlight(p)

            if (back != null && back.visibility == View.VISIBLE) {
                back.animate().cancel()
                back.translationY = backRestTy() * (1f - p * 0.8f) - dpf(10f) * p
                back.alpha = (backRestAlpha * (1f - 0.55f * p)).coerceIn(0.2f, 1f)
            }

            val crossed = upward >= dp(32)
            if (crossed && !pullDetentFired) {
                pullDetentFired = true
                haptic(HapticFeedbackConstants.CLOCK_TICK)
            } else if (!crossed && pullDetentFired) {
                pullDetentFired = false
            }
        }

        /** 未达阈值：果冻 Q 弹归位（带轻微 Overshoot），并将背板恢复默认预显下一条 */
        private fun springDeckBackToRest() {
            capsule?.let { cap ->
                cap.setPullHighlight(0f)
                cap.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .rotation(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(230L)
                    .setInterpolator(jellyBounce)
                    .start()
            }
            capsuleContent?.animate()
                ?.alpha(1f)
                ?.translationX(0f)
                ?.setDuration(180L)
                ?.setInterpolator(easeOut)
                ?.start()
            backSlot?.root?.animate()
                ?.alpha(currentBackRestContentAlpha())
                ?.setDuration(200L)
                ?.setInterpolator(easeOut)
                ?.start()
            backCapsule?.animate()
                ?.translationY(backRestTy())
                ?.scaleX(backRestScale)
                ?.scaleY(backRestScale)
                ?.alpha(backRestAlpha)
                ?.setDuration(210L)
                ?.setInterpolator(easeOut)
                ?.withEndAction {
                    if (!swipingCard && !animatingDeckSwitch && cards.size > 1) {
                        ensureBackPreviewCard(activeCardIndex + 1)
                    }
                }
                ?.start()
        }

        /** 越过阈值：双真玻璃物理角色互换——底层同款真玻璃原地升至中位成为新主卡（零瞬移、零换壳、零明暗微闪），旧主卡柔滑退至背后变新背板 */
        private fun commitDeckCardSwitch(delta: Int) {
            if (cards.size <= 1) {
                springDeckBackToRest()
                return
            }
            val oldFront = capsule ?: return
            val oldContent = capsuleContent
            val risingBack = backCapsule ?: return
            val risingContent = backSlot?.root
            val nextIdx = (activeCardIndex + delta + cards.size) % cards.size
            ensureBackPreviewCard(nextIdx)

            animatingDeckSwitch = true
            val slideDist = Math.max(oldFront.width * 0.58f, dpf(126f))
            val exitX = if (delta > 0) -slideDist else slideDist

            risingBack.animate().cancel()
            risingBack.animate()
                .translationX(0f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(155L)
                .setInterpolator(easeInOut)
                .start()

            risingContent?.animate()?.cancel()
            risingContent?.animate()
                ?.alpha(1f)
                ?.setDuration(135L)
                ?.setInterpolator(easeOut)
                ?.start()

            oldContent?.animate()?.cancel()
            oldContent?.animate()
                ?.alpha(0f)
                ?.setDuration(125L)
                ?.setInterpolator(easeInOut)
                ?.start()

            oldFront.animate().cancel()
            oldFront.rotation = 0f
            oldFront.animate()
                .translationX(exitX)
                .scaleX(0.90f)
                .scaleY(0.88f)
                .alpha(0f)
                .setDuration(155L)
                .setInterpolator(easeInOut)
                .withEndAction {
                    // 动画期间 tick 仍会重建 cards（守卫只拦 render），通知增减时预计算的 nextIdx 可能越界
                    if (cards.isEmpty()) {
                        oldFront.translationX = 0f
                        oldFront.scaleX = 1f
                        oldFront.scaleY = 1f
                        oldFront.alpha = 1f
                        oldContent?.alpha = 1f
                        risingBack.alpha = backRestAlpha
                        risingContent?.alpha = backRestContentAlpha
                        animatingDeckSwitch = false
                        return@withEndAction
                    }
                    val safeIdx = nextIdx.coerceIn(0, cards.size - 1)
                    activeCardIndex = safeIdx
                    pinnedCardId = cards[safeIdx].id
                    LockIslandHook.diag(
                        "swipe: dual-glass role swap -> $safeIdx/${cards.size} tier=${cards[safeIdx].tier} pkg=${cards[safeIdx].pkg}"
                    )

                    // 物理互换角色：已在中位的 risingBack 原地直接成为新主卡，不移动不重绘不换壳！
                    swapDeckRoles()
                    val curCard = cards[safeIdx]
                    showingMusic = curCard.tier == CardTier.MUSIC && curCard.media != null
                    activeMediaCtrl = if (showingMusic) curCard.media else null
                    renderPageDots(cards.size, activeCardIndex)

                    // 同步下一条新签名，防止 400ms tick 重复重绘刚接班的新主卡
                    val nextUp = if (cards.size > 1) cards[(activeCardIndex + 1) % cards.size] else null
                    lastSignature = buildString {
                        if (Island.isInMusicKeyguardMode()) append("mk|")
                        append(activeCardIndex).append('/').append(cards.size).append('|')
                        append(curCard.id).append('|').append(curCard.tier).append('|')
                        append(curCard.title).append('|').append(curCard.subtitle).append('|')
                        if (!Island.isInMusicKeyguardMode()) append(curCard.playing).append('|')
                        append(curCard.secret)
                        if (nextUp != null) {
                            append("|next:").append(nextUp.id).append('|').append(nextUp.title).append('|')
                                .append(nextUp.subtitle)
                            if (!Island.isInMusicKeyguardMode()) append('|').append(nextUp.playing)
                        }
                    }

                    // 动画期间 cards 增减导致 safeIdx 偏离预演的 nextIdx 时，升起的卡内容已对不上，清空签名让 tick 重绘纠正
                    if (safeIdx != nextIdx) lastSignature = ""

                    // 退居背后的旧主卡（现已成为新 backCapsule）换上再下一条预览，从更深层柔和浮出到待命位
                    backPreviewIndex = -1
                    backPreviewSig = ""
                    val newBack = backCapsule
                    val newBackContent = backSlot?.root
                    if (newBack != null && cards.size > 1) {
                        ensureBackPreviewCard(activeCardIndex + 1)
                        newBack.visibility = View.VISIBLE
                        newBack.translationX = 0f
                        newBack.translationY = dpf(10f)
                        newBack.rotation = 0f
                        newBack.scaleX = 0.87f
                        newBack.scaleY = 0.87f
                        newBack.alpha = 0f
                        newBackContent?.animate()?.cancel()
                        newBackContent?.alpha = currentBackRestContentAlpha()
                        newBack.animate()
                            .translationY(backRestTy())
                            .scaleX(backRestScale)
                            .scaleY(backRestScale)
                            .alpha(backRestAlpha)
                            .setDuration(200L)
                            .setInterpolator(easeOut)
                            .withEndAction { animatingDeckSwitch = false }
                            .start()
                    } else {
                        animatingDeckSwitch = false
                    }
                }
                .start()
        }

        private fun dispatchCancelToRoot(r: FrameLayout, ev: MotionEvent) {
            val cancelEv = MotionEvent.obtain(ev)
            try {
                cancelEv.action = MotionEvent.ACTION_CANCEL
                r.getLocationOnScreen(tmpLoc)
                cancelEv.setLocation(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                r.dispatchTouchEvent(cancelEv)
            } finally {
                cancelEv.recycle()
            }
        }

        fun dispatchTouchIfHit(host: View, ev: MotionEvent): Boolean {
            val r = root ?: return false
            if (!r.isAttachedToWindow) {
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }
            var p: View? = r
            var belongs = false
            while (p != null) {
                if (p === host) { belongs = true; break }
                p = p.parent as? View
            }
            if (!belongs) return false

            val action = ev.actionMasked

            // 若沉浸实况窗大卡处于开启态，所有触摸优先交由大卡遮罩处理
            liveWindowPanel?.let { lwp ->
                if (lwp.isOpen && lwp.overlayRoot.visibility == View.VISIBLE) {
                    val copy = MotionEvent.obtain(ev)
                    try {
                        lwp.overlayRoot.getLocationOnScreen(tmpLoc)
                        copy.setLocation(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                        lwp.overlayRoot.dispatchTouchEvent(copy)
                    } finally {
                        copy.recycle()
                    }
                    return true
                }
            }

            if (expanded) {
                // 展开态不再响应点击空白处收起（避免误触），仅由锁屏通知下滑手势触发收起回锁屏岛
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }

            if (!isEffectivelyVisible(capsule)) {
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }

            val cap = capsule ?: return false

            if (action == MotionEvent.ACTION_DOWN) {
                islandOwnsTouch = !animatingDeckSwitch && isPointInView(cap, ev.rawX, ev.rawY, dp(6))
                swipingCard = false
                pullingExpand = false
                swipeDetentFired = false
                pullDetentFired = false
                if (islandOwnsTouch) {
                    capsuleDownX = ev.rawX
                    capsuleDownY = ev.rawY
                    // 触发按压微缩 + 触点液态玻璃柔光（落在图标/封面区则绽放取色氛围光）
                    cap.getLocationOnScreen(tmpLoc)
                    val localX = ev.rawX - tmpLoc[0]
                    val localY = ev.rawY - tmpLoc[1]
                    val onIcon = isPointInView(artWrap, ev.rawX, ev.rawY, dp(6))
                    cap.onPressDown(localX, localY, onIcon)
                    cap.animate().cancel()
                    cap.animate()
                        .scaleX(0.96f)
                        .scaleY(0.96f)
                        .setDuration(110L)
                        .setInterpolator(easeOut)
                        .start()
                }
            }
            if (!islandOwnsTouch) return false

            if (action == MotionEvent.ACTION_MOVE) {
                val dx = ev.rawX - capsuleDownX
                val dy = ev.rawY - capsuleDownY
                if (!swipingCard && !pullingExpand) {
                    cap.getLocationOnScreen(tmpLoc)
                    cap.onPressMove(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        swipingCard = true
                        cap.onPressEnd()
                        dispatchCancelToRoot(r, ev)
                    } else if (dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                        pullingExpand = true
                        cap.onPressEnd()
                        dispatchCancelToRoot(r, ev)
                    }
                }
                if (swipingCard) {
                    applyHorizontalJellyDrag(dx)
                    return true
                }
                if (pullingExpand) {
                    applyVerticalPullExpand(dy)
                    return true
                }
            }

            if ((swipingCard || pullingExpand) && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                val dx = ev.rawX - capsuleDownX
                val dy = ev.rawY - capsuleDownY
                val wasSwiping = swipingCard
                val wasPulling = pullingExpand
                swipingCard = false
                pullingExpand = false
                islandOwnsTouch = false
                cap.onPressEnd()

                if (wasSwiping) {
                    if (action == MotionEvent.ACTION_UP && cards.size > 1 && Math.abs(dx) >= dp(28)) {
                        if (!swipeDetentFired) haptic(HapticFeedbackConstants.CLOCK_TICK)
                        commitDeckCardSwitch(if (dx < 0) 1 else -1)
                    } else {
                        springDeckBackToRest()
                    }
                } else if (wasPulling) {
                    if (action == MotionEvent.ACTION_UP && -dy >= dp(32)) {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        LockIslandHook.diag("pull: capsule pulled up -> expand native notifications")
                        animateExpandToNative()
                    } else {
                        springDeckBackToRest()
                    }
                }
                return true
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                cap.onPressEnd()
                cap.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(jellyBounce)
                    .start()
            }

            val copy = MotionEvent.obtain(ev)
            try {
                r.getLocationOnScreen(tmpLoc)
                copy.setLocation(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                r.dispatchTouchEvent(copy)
            } finally {
                copy.recycle()
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    islandOwnsTouch = false
                    swipingCard = false
                    pullingExpand = false
                }
            }
            return true
        }

        private fun ensureLiveWindowPanel(): LiveWindowPanel? {
            val panel = panelRoot() ?: return null
            val existing = liveWindowPanel
            if (existing != null && livePanelMounted && existing.overlayRoot.parent != null) {
                return existing
            }
            val lwp = existing ?: LiveWindowPanel(ctx, object : LiveWindowActions {
                override fun onDismissRequested() { closeLiveWindow() }
                override fun onMusicPlayPause() { togglePlay() }
                override fun onMusicPrev() {
                    try { activeMediaCtrl?.transportControls?.skipToPrevious() } catch (_: Throwable) {}
                }
                override fun onMusicNext() {
                    try { activeMediaCtrl?.transportControls?.skipToNext() } catch (_: Throwable) {}
                }
                override fun onMusicCoverTap() {
                    closeLiveWindow(immediate = true)
                    onEnteringMusicKeyguard()
                    if (!Island.enterNativeMusicKeyguard()) onExitedMusicKeyguard()
                }
                override fun onOpenAppOrNotif(pkg: String) {
                    closeLiveWindow(immediate = true)
                    launchAppFromKeyguard(pkg)
                }
                override fun onFlashlightPercentChanged(percent: Int) {
                    FlashlightSupport.setPercent(percent)
                }
                override fun onFlashlightTurnOff() {
                    FlashlightSupport.turnOff()
                    closeLiveWindow()
                }
                override fun onHotspotDisable() {
                    HotspotSupport.disableHotspot(ctx)
                    closeLiveWindow()
                }
                override fun onHotspotSettings() {
                    closeLiveWindow(immediate = true)
                    launchIntentFromKeyguard(HotspotSupport.openHotspotSettingsIntent())
                }
                override fun onDndToggle(toggle: DndToggle) {
                    DndSupport.toggle(ctx, toggle)
                    handler.postDelayed({ tick() }, 120L)
                }
                override fun onDndDisable() {
                    DndSupport.disableDnd(ctx)
                    closeLiveWindow()
                }
                override fun onDndSettings() {
                    closeLiveWindow(immediate = true)
                    launchIntentFromKeyguard(DndSupport.openDndSettingsIntent())
                }
                override fun onClockAction(actionHint: String) {
                    val c = cards.firstOrNull { it.id == activeLiveCardId }
                    val rv = c?.notif?.rowView
                    if (rv != null && clickRowActionButton(rv, actionHint)) {
                        if (actionHint == "close") closeLiveWindow()
                        handler.postDelayed({ tick() }, 120L)
                    } else {
                        closeLiveWindow(immediate = true)
                        launchAppFromKeyguard("com.hihonor.deskclock")
                    }
                }
                override fun onRecorderAction(actionHint: String) {
                    val c = cards.firstOrNull { it.id == activeLiveCardId }
                    val rv = c?.notif?.rowView
                    if (rv != null && clickRowActionButton(rv, actionHint)) {
                        if (actionHint == "stop") closeLiveWindow()
                        handler.postDelayed({ tick() }, 120L)
                    } else {
                        closeLiveWindow(immediate = true)
                        launchAppFromKeyguard("com.hihonor.soundrecorder")
                    }
                }
                override fun onApplyGlass(view: View, cornerRadiusPx: Int): Int =
                    Island.applyNativeGlassBlurRounded(ctx, view, cornerRadiusPx)
                override fun getBackplaneColor(): Int = Island.nativeBackplaneColor
                override fun isDarkForeground(): Boolean = Island.isDarkForeground
            })
            if (lwp.overlayRoot.parent !== panel) {
                (lwp.overlayRoot.parent as? ViewGroup)?.removeView(lwp.overlayRoot)
                panel.addView(lwp.overlayRoot, lwp.makeOverlayLayoutParams(panel))
            }
            liveWindowPanel = lwp
            livePanelMounted = true
            return lwp
        }

        private fun clickRowActionButton(row: View, hint: String): Boolean {
            val targets = when (hint) {
                "close", "stop" -> listOf("关闭", "结束", "停止", "取消", "delete", "stop", "close")
                else -> listOf("暂停", "继续", "恢复", "开始", "pause", "resume", "play")
            }
            var clicked = false
            fun walk(v: View) {
                if (clicked) return
                val text = ((v as? TextView)?.text?.toString() ?: "") + " " + (v.contentDescription?.toString() ?: "")
                val low = text.lowercase()
                if (v.isClickable && targets.any { low.contains(it) }) {
                    v.performClick()
                    clicked = true
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(row)
            return clicked
        }

        private fun toLiveCardModel(card: IslandCard): LiveCardModel {
            val kind = card.liveKind ?: when {
                card.tier == CardTier.MUSIC -> LiveWindowKind.MUSIC
                card.flashlight != null -> LiveWindowKind.FLASHLIGHT
                card.hotspot != null -> LiveWindowKind.HOTSPOT
                card.dnd != null -> LiveWindowKind.DND
                card.clock != null -> LiveWindowKind.CLOCK
                card.recorder != null -> LiveWindowKind.RECORDER
                card.nav != null -> LiveWindowKind.NAVI
                card.externalFeed?.kind == "delivery" -> LiveWindowKind.DELIVERY
                card.title.contains("配送") || card.title.contains("骑手") || card.subtitle.contains("送达") -> LiveWindowKind.DELIVERY
                else -> LiveWindowKind.GENERIC
            }
            val accent = when {
                card.accentColor != 0 -> card.accentColor
                card.live != null && card.live.brandColor != 0 -> card.live.brandColor
                kind == LiveWindowKind.FLASHLIGHT -> Color.parseColor("#FFFFC542")
                kind == LiveWindowKind.HOTSPOT -> Color.parseColor("#FF2FD47B")
                kind == LiveWindowKind.DND -> card.dnd?.accentColor ?: Color.parseColor("#FF7E6BFF")
                kind == LiveWindowKind.CLOCK -> Color.parseColor("#FFFF9F0A")
                kind == LiveWindowKind.RECORDER -> Color.parseColor("#FFFF3B30")
                kind == LiveWindowKind.NAVI -> Color.parseColor("#FF0A84FF")
                else -> Color.parseColor("#FFFF6A00")
            }
            val iconDrw = card.customIcon ?: frontSlot?.art?.drawable
            val albumBmp = if (card.media != null) extractAlbumBitmap(card.media.metadata) else null
            val feed = card.externalFeed
            val steps = when {
                feed != null && feed.steps.isNotEmpty() -> feed.steps
                kind == LiveWindowKind.DELIVERY -> listOf("已接单", "制作中", "配送中", "已送达")
                else -> emptyList()
            }
            val activeStep = when {
                feed != null -> feed.activeStep
                card.title.contains("送达") -> 3
                card.title.contains("配送") || card.title.contains("骑手") -> 2
                card.title.contains("制作") || card.title.contains("出餐") -> 1
                else -> 0
            }
            val badge = feed?.badge?.ifBlank { null } ?: when (kind) {
                LiveWindowKind.FLASHLIGHT -> "照明中"
                LiveWindowKind.HOTSPOT -> "热点"
                LiveWindowKind.DND -> "专注"
                LiveWindowKind.CLOCK -> if (card.clock?.isTimer == true) "倒计时" else "秒表"
                LiveWindowKind.RECORDER -> "录音"
                LiveWindowKind.MUSIC -> if (card.playing) "播放中" else "已暂停"
                LiveWindowKind.NAVI -> "导航中"
                LiveWindowKind.DELIVERY -> "配送中"
                LiveWindowKind.GENERIC -> "实况"
            }
            return LiveCardModel(
                id = card.id,
                pkg = card.pkg,
                kind = kind,
                title = card.title,
                subtitle = card.subtitle,
                badge = badge,
                accentColor = accent,
                iconDrawable = iconDrw,
                albumArt = albumBmp,
                playing = card.playing,
                progress = feed?.progress ?: -1f,
                steps = steps,
                activeStep = activeStep,
                flashlight = card.flashlight,
                hotspot = card.hotspot,
                dnd = card.dnd,
                clock = card.clock,
                recorder = card.recorder,
                nav = card.nav,
            )
        }

        private fun capsuleScreenRect(): Rect {
            val c = capsule ?: capsuleHost ?: return Rect()
            val loc = IntArray(2)
            c.getLocationOnScreen(loc)
            return Rect(loc[0], loc[1], loc[0] + c.width, loc[1] + c.height)
        }

        private fun shortcutAnchorTopScreenY(): Int {
            val dm = ctx.resources.displayMetrics
            val minY = (dm.heightPixels * 0.55f).toInt()
            var best = Int.MAX_VALUE
            val loc = IntArray(2)
            for (v in listOfNotNull(findCircleButton(leftShortcut), findCircleButton(rightShortcut), capsule)) {
                if (v.isAttachedToWindow && v.width > 0 && v.height > 0) {
                    v.getLocationOnScreen(loc)
                    if (loc[1] in minY until dm.heightPixels) {
                        if (loc[1] < best) best = loc[1]
                    }
                }
            }
            return if (best != Int.MAX_VALUE) best else (dm.heightPixels - dp(104))
        }

        private fun openLiveWindow(card: IslandCard) {
            val lwp = ensureLiveWindowPanel() ?: return
            activeLiveCardId = card.id
            val model = toLiveCardModel(card)
            lwp.bind(model)
            val anchor = capsuleScreenRect()
            val shortcutTop = shortcutAnchorTopScreenY()
            capsuleHost?.animate()?.cancel()
            capsuleHost?.animate()?.alpha(0f)?.scaleX(1.06f)?.scaleY(0.92f)?.setDuration(150L)?.start()
            lwp.overlayRoot.bringToFront()
            lwp.openFromCapsuleRect(anchor, shortcutTop)
            refreshBracketVisibility()

            if (model.kind == LiveWindowKind.NAVI && cachedCfg.immersiveNaviEnabled) {
                lwp.getNaviMapContainer()?.let { slot -> naviHost.attachTo(card.pkg, slot) }
            } else {
                naviHost.detach()
            }
            LockIslandHook.diag("liveWin: opened kind=${model.kind} id=${card.id}")
        }

        private fun closeLiveWindow(immediate: Boolean = false) {
            naviHost.detach()
            val lwp = liveWindowPanel
            activeLiveCardId = null
            if (lwp == null) return
            if (immediate) {
                lwp.hideImmediate()
                capsuleHost?.alpha = 1f
                capsuleHost?.scaleX = 1f
                capsuleHost?.scaleY = 1f
                refreshBracketVisibility()
                return
            }
            lwp.closeToCapsuleRect(capsuleScreenRect()) {
                capsuleHost?.animate()?.cancel()
                capsuleHost?.animate()
                    ?.alpha(1f)?.scaleX(1f)?.scaleY(1f)
                    ?.setDuration(190L)?.setInterpolator(jellyBounce)?.start()
                refreshBracketVisibility()
            }
        }

        private fun launchIntentFromKeyguard(target: Intent) {
            try {
                val launch = UnlockLaunchActivity.createLaunchIntent(ctx, target)
                ctx.startActivity(launch)
            } catch (_: Throwable) {
                try {
                    target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(target)
                } catch (_: Throwable) {}
            }
        }

        private fun launchAppFromKeyguard(pkg: String) {
            val launch = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null }
            if (launch != null) {
                launchIntentFromKeyguard(launch)
            }
        }

        /** 单应用普通通知点击直达原厂通知行（失败则回退展开原厂通知栈） */
        private fun tryLaunchSingleAppNotificationFromCapsule(card: IslandCard): Boolean {
            val item = card.notif ?: return false
            try {
                val row = item.rowView
                if (row != null && row.isAttachedToWindow) {
                    LockIslandHook.diag("tap: single-app capsule -> native notification click pkg=${card.pkg}")
                    row.performClick()
                    return true
                }
            } catch (_: Throwable) {}
            try {
                val pi = item.sbn.notification.contentIntent
                if (pi != null) {
                    pi.send()
                    return true
                }
            } catch (_: Throwable) {}
            return false
        }

        /** 胶囊主区域点按分流：实况/音乐中区 -> 沉浸大卡；单应用普通通知 -> 直达；聚合多通知 -> 双向液态展开原厂栈 */
        private fun handleCapsulePrimaryTap() {
            val cur = cards.getOrNull(activeCardIndex)
            if (cur == null) {
                animateExpandToNative()
                return
            }
            val inMk = Island.isInMusicKeyguardMode()
            if (cachedCfg.liveWindowEnabled && !inMk &&
                (cur.tier == CardTier.LIVE || cur.tier == CardTier.MUSIC)
            ) {
                openLiveWindow(cur)
                return
            }
            if (!inMk && cur.tier == CardTier.NORMAL && cur.notifGroup.size <= 1 && cur.notif != null) {
                if (tryLaunchSingleAppNotificationFromCapsule(cur)) return
            }
            LockIslandHook.diag("tap: capsule -> expand native notifications")
            animateExpandToNative()
        }

        /** 收集通知栈内当前可见的通知/媒体/实况子卡，用于双向错峰液态过渡动画 */
        private fun collectVisibleStackRows(): List<View> {
            val out = ArrayList<View>(8)
            for (i in 0 until stack.childCount) {
                val c = stack.getChildAt(i)
                if (c.visibility == View.VISIBLE && c.height > 0) {
                    val n = c.javaClass.name
                    if (n.contains("NotificationRow") || n.contains("ExpandableNotification") ||
                        n.contains("MediaContainer") || n == LockIslandHook.DYNAMIC_CARD_VIEW_CLASS
                    ) {
                        out.add(c)
                    }
                }
            }
            out.sortBy { it.y }
            return out
        }

        private fun clearStackRowsAnimProps(rows: List<View>) {
            for (v in rows) {
                v.animate().cancel()
                v.translationY = 0f
                v.scaleX = 1f
                v.scaleY = 1f
                v.alpha = 1f
            }
        }

        /** 锁屏岛胶囊 → 展开原厂通知栈：液态锚点向上舒展 + 原厂通知自下而上逐卡错峰弹入 */
        private fun animateExpandToNative() {
            closeLiveWindow(immediate = true)
            val fromMusicKeyguard = Island.isInMusicKeyguardMode()
            expanded = true
            shouldHideStack = false
            animatingCollapse = false
            refreshBracketVisibility()

            val r = root
            val host = capsuleHost
            if (host != null && r != null && r.visibility == View.VISIBLE) {
                animatingCapsule = true
                host.animate().cancel()
                host.animate()
                    .alpha(0f)
                    .scaleX(1.18f)
                    .scaleY(0.90f)
                    .translationY(-dpf(34f))
                    .setDuration(190L)
                    .setInterpolator(easeOut)
                    .withEndAction {
                        animatingCapsule = false
                        if (expanded) {
                            host.visibility = View.GONE
                            r.visibility = View.GONE
                        }
                        resetCapsuleAnimProps()
                    }
                    .start()
            } else {
                r?.visibility = View.GONE
                host?.visibility = View.GONE
            }

            if (fromMusicKeyguard) {
                // 在音乐锁屏中点击底部胶囊：直接退出音乐锁屏并保持展开原生通知列表
                expandAfterMusicKeyguardExit = true
                weHidStack = false
                stack.visibility = View.VISIBLE
                resetStackAnimProps()
                Island.unfoldKeyguardStackIfNeeded(preferList = false)
                if (!Island.exitNativeMusicKeyguard()) {
                    expandAfterMusicKeyguardExit = false
                }
                updateClockAvoidanceState(false, animate = true)
                lastSignature = ""
                LockIslandHook.diag("anim: musicKeyguard island tap -> exit MusicKeyguard & expand native stack")
                return
            }

            // 展开前确保 HwStackScrollAlgorithmImpl 未处于 NUMBER(2) 数量态
            Island.unfoldKeyguardStackIfNeeded(preferList = false)

            stack.animate().cancel()
            weHidStack = false
            stack.visibility = View.VISIBLE
            val rows = collectVisibleStackRows()
            val leadShift = dpf(54f)
            stack.alpha = 0f
            stack.translationY = leadShift
            stack.scaleX = 0.93f
            stack.scaleY = 0.94f
            stack.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(300L)
                .setInterpolator(easeOut)
                .withEndAction {
                    resetStackAnimProps()
                    clearStackRowsAnimProps(rows)
                }
                .start()

            // 子卡错峰自底部领衔弹入（最靠近锁屏岛的底卡先行，上方卡片错峰 20ms 舒展）
            val maxAnimRows = rows.size.coerceAtMost(6)
            for (idx in 0 until maxAnimRows) {
                val row = rows[rows.size - 1 - idx]
                row.animate().cancel()
                row.alpha = 0f
                row.translationY = dpf(24f + idx * 6f)
                row.scaleX = 0.95f
                row.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .setStartDelay(idx * 20L)
                    .setDuration(255L)
                    .setInterpolator(easeOut)
                    .start()
            }

            updateClockAvoidanceState(false, animate = true)
            lastSignature = ""
            LockIslandHook.diag("anim: liquid anchor expand -> native stack (rows=${rows.size})")
        }

        /** 原厂通知栈 → 收拢回锁屏岛：双向镜像收敛 + 底部胶囊弹性接住 */
        private fun animateCollapseToIsland(resetAlgoProgressAfter: Boolean = false) {
            closeLiveWindow(immediate = true)
            expanded = false
            shouldHideStack = cachedCfg.hideOriginal

            if (shouldHideStack && stack.visibility == View.VISIBLE) {
                animatingCollapse = true
                val rows = collectVisibleStackRows()
                val maxAnimRows = rows.size.coerceAtMost(6)
                for (idx in 0 until maxAnimRows) {
                    val row = rows[idx]
                    row.animate().cancel()
                    row.animate()
                        .alpha(0f)
                        .translationY(dpf(32f + (maxAnimRows - idx) * 4f))
                        .scaleX(0.93f)
                        .setStartDelay(idx * 14L)
                        .setDuration(190L)
                        .setInterpolator(easeInOut)
                        .start()
                }
                stack.animate().cancel()
                stack.animate()
                    .alpha(0f)
                    .translationY(dpf(48f))
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(215L)
                    .setInterpolator(easeInOut)
                    .withEndAction {
                        animatingCollapse = false
                        clearStackRowsAnimProps(rows)
                        if (shouldHideStack && !expanded && isNormalKeyguardLocked()) {
                            stack.visibility = View.INVISIBLE
                            weHidStack = true
                        }
                        resetStackAnimProps()
                        if (resetAlgoProgressAfter) {
                            Island.resetStackAlgoDragProgress()
                        }
                    }
                    .start()
            } else if (resetAlgoProgressAfter) {
                Island.resetStackAlgoDragProgress()
            }

            updateClockAvoidanceState(shouldHideStack, animate = true)
            animateCapsuleIn(fromOffsetY = -dpf(20f), durationMs = 285L)
            lastSignature = ""
            tick()
            LockIslandHook.diag("anim: liquid mirror collapse -> island")
        }

        private fun animateCapsuleIn(fromOffsetY: Float, durationMs: Long) {
            val r = root ?: return
            val host = capsuleHost ?: return
            r.visibility = View.VISIBLE
            host.visibility = View.VISIBLE
            resetDeckRestState()
            refreshBracketVisibility()
            animatingCapsule = true
            host.animate().cancel()
            host.alpha = 0f
            host.scaleX = 1.14f
            host.scaleY = 0.86f
            host.translationY = fromOffsetY
            host.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(durationMs)
                .setInterpolator(jellyBounce)
                .withEndAction {
                    animatingCapsule = false
                    resetCapsuleAnimProps()
                }
                .start()
        }

        private fun updateClockAvoidanceState(suppress: Boolean, animate: Boolean) {
            if (lastClockSuppressed != suppress) {
                lastClockSuppressed = suppress
                Island.pushClockTop(suppress, animate)
            }
        }

        fun onEnteringMusicKeyguard() {
            runOnMainSyncOrPost {
                shouldHideStack = false
                expanded = false
                expandAfterMusicKeyguardExit = false
                animatingCollapse = false
                animatingCapsule = false
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                pinnedCardId = null
                activeCardIndex = 0
                resetCapsuleAnimProps()
                resetStackAnimProps()
                restoreStackIfWeHid()
                lastClockSuppressed = false
                lastSignature = ""
                // 音乐锁屏下主动切入 NUMBER(2) 折叠态：仅留音乐播放器卡，所有非音乐通知（睡眠/微信/外卖等）统一收进底部锁屏岛
                root?.visibility = View.GONE
                refreshDeckGlassBlur()
                Island.collapseStackForMusicKeyguard()
                Island.resetStackAlgoDragProgress()
                handler.postDelayed({
                    Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
                    applyAdaptiveAppearance()
                    refreshDeckGlassBlur()
                    Island.collapseStackForMusicKeyguard()
                    Island.resetStackAlgoDragProgress()
                    tick()
                }, 120L)
            }
        }

        fun onExitingMusicKeyguardImmediate() {
            runOnMainSyncOrPost {
                if (expandAfterMusicKeyguardExit) {
                    expanded = true
                    shouldHideStack = false
                    animatingCollapse = false
                    weHidStack = false
                    resetStackAnimProps()
                    stack.visibility = View.VISIBLE
                    root?.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                    lastClockSuppressed = false
                    Island.unfoldKeyguardStackIfNeeded(preferList = false)
                    return@runOnMainSyncOrPost
                }
                if (LockIslandHook.statusBarState == 1 && cachedCfg.enabled && cachedCfg.hideOriginal &&
                    !isShadeOverlayOpen()
                ) {
                    expanded = false
                    shouldHideStack = true
                    animatingCollapse = false
                    resetStackAnimProps()
                    if (stack.visibility == View.VISIBLE) {
                        stack.visibility = View.INVISIBLE
                        weHidStack = true
                    }
                    lastClockSuppressed = true
                }
                refreshDeckGlassBlur()
            }
        }

        fun onExitedMusicKeyguard() {
            runOnMainSyncOrPost {
                if (!isNormalKeyguardLocked() || !cachedCfg.enabled) {
                    expandAfterMusicKeyguardExit = false
                    return@runOnMainSyncOrPost
                }
                if (expandAfterMusicKeyguardExit) {
                    expandAfterMusicKeyguardExit = false
                    expanded = true
                    shouldHideStack = false
                    weHidStack = false
                    stack.visibility = View.VISIBLE
                    root?.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                    Island.unfoldKeyguardStackIfNeeded(preferList = false)
                    updateClockAvoidanceState(false, animate = true)
                    lastSignature = ""
                    tick()
                    return@runOnMainSyncOrPost
                }
                expanded = false
                pinnedCardId = null
                activeCardIndex = 0
                shouldHideStack = cachedCfg.hideOriginal
                if (shouldHideStack && stack.visibility == View.VISIBLE) {
                    stack.visibility = View.INVISIBLE
                    weHidStack = true
                }
                Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
                applyAdaptiveAppearance()
                refreshDeckGlassBlur()
                lastSignature = ""
                tick()
                if (root?.visibility == View.VISIBLE) {
                    animateCapsuleIn(fromOffsetY = -dpf(12f), durationMs = 240L)
                }
            }
        }

        private fun getOverlaySiblings(): List<View> {
            overlaySiblings?.let { return it }
            val parent = stack.parent as? ViewGroup ?: return emptyList()
            val found = mutableListOf<View>()
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                if (child.javaClass.name in OVERLAY_SIBLING_CLASSES) {
                    found.add(child)
                }
            }
            if (found.isNotEmpty()) overlaySiblings = found
            return found
        }

        private fun isShadeOverlayOpen(): Boolean {
            val siblings = getOverlaySiblings()
            for (v in siblings) {
                if (v.visibility == View.VISIBLE && v.alpha > 0.01f) return true
            }
            return false
        }

        fun onStateEntering(state: Int) {
            try {
                if (state == 1) {
                    expanded = false
                    expandAfterMusicKeyguardExit = false
                    animatingCollapse = false
                    pinnedCardId = null
                    activeCardIndex = 0
                    if (cachedCfg.enabled && cachedCfg.hideOriginal && !isShadeOverlayOpen() &&
                        !Island.isInMusicKeyguardMode()
                    ) {
                        shouldHideStack = true
                        resetStackAnimProps()
                        if (stack.visibility == View.VISIBLE) {
                            stack.visibility = View.INVISIBLE
                            weHidStack = true
                        }
                    }
                } else {
                    shouldHideStack = false
                    runOnMainSyncOrPost { exitIslandImmediate() }
                }
            } catch (_: Throwable) {}
        }

        private fun exitIslandImmediate() {
            closeLiveWindow(immediate = true)
            pauseAllArtRotation()
            shouldHideStack = false
            animatingCollapse = false
            animatingCapsule = false
            expandAfterMusicKeyguardExit = false
            islandOwnsTouch = false
            swipingCard = false
            pullingExpand = false
            expanded = false
            pinnedCardId = null
            activeCardIndex = 0
            resetCapsuleAnimProps()
            resetStackAnimProps()
            root?.visibility = View.GONE
            restoreStackIfWeHid()
            updateClockAvoidanceState(false, animate = false)
        }

        private fun installRestartSystemUiReceiver() {
            if (restartReceiverInstalled) return
            restartReceiverInstalled = true
            try {
                val r = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent?) {
                        if (intent?.action == MaintenanceTools.ACTION_RESTART_SYSTEMUI) {
                            LockIslandHook.diag("maint: ACTION_RESTART_SYSTEMUI received -> restarting SystemUI")
                            handler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 120L)
                        }
                    }
                }
                // 签名权限门控：只有本模块（同签名）能触发重启，
                // 防任意应用发广播杀 SystemUI（审查修 v0.7.0）
                ctx.applicationContext.registerReceiver(
                    r,
                    IntentFilter(MaintenanceTools.ACTION_RESTART_SYSTEMUI),
                    MaintenanceTools.PERMISSION_RESTART,
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            } catch (t: Throwable) {
                LockIslandHook.diag("maint: restart receiver skipped: ${t.message}")
            }
        }

        fun start() {
            installRestartSystemUiReceiver()
            FlashlightSupport.ensureStarted(ctx) {
                handler.post {
                    lastSignature = ""
                    try { tick() } catch (_: Throwable) {}
                }
            }
            try {
                stack.viewTreeObserver.addOnPreDrawListener {
                    try {
                        if (!isKeyguardBaseLocked()) {
                            if (weHidStack || root?.visibility == View.VISIBLE || expanded) {
                                exitIslandImmediate()
                            }
                        } else if (isNormalKeyguardLocked() && shouldHideStack && !expanded && !animatingCollapse &&
                            cachedCfg.enabled && cachedCfg.hideOriginal &&
                            stack.visibility == View.VISIBLE
                        ) {
                            stack.visibility = View.INVISIBLE
                            weHidStack = true
                        }
                    } catch (_: Throwable) {}
                    true
                }
            } catch (_: Throwable) {}
            handler.postDelayed({
                val cfg = Config.read()
                cachedCfg = cfg
                Island.globalCfg = cfg
                lastDisableFpAvoid = cfg.disableFingerprintAvoidance
                if (cfg.enabled && cfg.disableFingerprintAvoidance) {
                    Island.triggerAreaRefreshForFingerprintToggle()
                }
            }, 600L)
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
            val fallback: ViewGroup? = stack.parent as? ViewGroup
            while (v != null) {
                if (v.javaClass.name == LockIslandHook.PANEL_CLASS) return v as ViewGroup
                v = v.parent as? View
            }
            return fallback
        }

        private fun findShortcuts(panel: ViewGroup) {
            if (leftShortcut != null && rightShortcut != null) return
            fun walk(v: View) {
                when (v.javaClass.name) {
                    "com.hihonor.keyguard.view.FlashlightToolLayout" -> leftShortcut = v
                    "com.hihonor.keyguard.view.BottomToolsLayout" -> rightShortcut = v
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(panel)
        }

        private fun findCircleButton(container: View?): View? {
            if (container == null) return null
            var best: View? = null
            fun walk(v: View) {
                if (v.visibility == View.VISIBLE && v.width in dp(32)..dp(72) && v.height in dp(32)..dp(72)) {
                    if (Math.abs(v.width - v.height) <= dp(8)) {
                        if (best == null || v.width < best!!.width) best = v
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(container)
            return best ?: container
        }

        private fun syncCapsuleToShortcuts(host: ViewGroup) {
            val cHost = capsuleHost ?: return
            val cap = capsule ?: return
            val back = backCapsule ?: return
            if (shortcutSynced) return
            val panel = panelRoot() ?: host
            findShortcuts(panel)
            val lBtn = findCircleButton(leftShortcut)
            val rBtn = findCircleButton(rightShortcut)
            if (lBtn == null || rBtn == null || lBtn.width <= 0 || rBtn.width <= 0 || host.height <= 0) return

            val hostLoc = IntArray(2)
            val lLoc = IntArray(2)
            val rLoc = IntArray(2)
            host.getLocationOnScreen(hostLoc)
            lBtn.getLocationOnScreen(lLoc)
            rBtn.getLocationOnScreen(rLoc)

            val lLeft = lLoc[0] - hostLoc[0]
            val lRight = lLeft + lBtn.width
            val rLeft = rLoc[0] - hostLoc[0]
            val lCenterY = (lLoc[1] - hostLoc[1]) + lBtn.height / 2
            val btnH = Math.min(lBtn.height, rBtn.height).coerceIn(dp(44), dp(54))
            val gap = dp(12)
            val sideMargin = Math.max(lRight + gap, (host.width - rLeft) + gap).coerceIn(dp(72), dp(112))
            val extraStackSpace = dp(6)
            val bottomMargin = (host.height - lCenterY - btnH / 2 - extraStackSpace).coerceIn(dp(10), dp(96))

            val hostLp = cHost.layoutParams as? FrameLayout.LayoutParams ?: return
            hostLp.height = btnH + extraStackSpace
            hostLp.leftMargin = sideMargin
            hostLp.rightMargin = sideMargin
            hostLp.bottomMargin = bottomMargin
            cHost.layoutParams = hostLp

            // 紧贴底部的容器高度，绝不向上覆盖音乐播控卡片区域
            val rootH = bottomMargin + btnH + extraStackSpace + dp(28)
            root?.let { r ->
                when (val rLp = r.layoutParams) {
                    is RelativeLayout.LayoutParams -> {
                        if (rLp.height != rootH) {
                            rLp.height = rootH
                            rLp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                            r.layoutParams = rLp
                        }
                    }
                    is FrameLayout.LayoutParams -> {
                        if (rLp.height != rootH) {
                            rLp.height = rootH
                            rLp.gravity = Gravity.BOTTOM
                            r.layoutParams = rLp
                        }
                    }
                }
            }

            (cap.layoutParams as? FrameLayout.LayoutParams)?.let { capLp ->
                capLp.height = btnH
                cap.layoutParams = capLp
            }
            (back.layoutParams as? FrameLayout.LayoutParams)?.let { bLp ->
                bLp.height = btnH
                back.layoutParams = bLp
            }
            (pageDots?.layoutParams as? FrameLayout.LayoutParams)?.let { dLp ->
                dLp.topMargin = (btnH - dp(7)).coerceAtLeast(0)
                pageDots?.layoutParams = dLp
            }
            (sideBracketView?.layoutParams as? FrameLayout.LayoutParams)?.let { sLp ->
                sLp.height = btnH
                sideBracketView?.layoutParams = sLp
            }
            (cornerBracketView?.layoutParams as? FrameLayout.LayoutParams)?.let { cLp ->
                cLp.height = btnH
                cornerBracketView?.layoutParams = cLp
            }
            Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
            applyAdaptiveAppearance()
            cap.refreshNativeBlur(force = true)
            back.refreshNativeBlur(force = true)
            resetDeckRestState()

            shortcutSynced = true
            LockIslandHook.diag(
                "probe: shortcut synced in ${host.javaClass.simpleName} -> capsule h=$btnH side=$sideMargin bottom=$bottomMargin"
            )
        }

        private fun applyArtStyle(slot: CardSlotViews, isMusic: Boolean) {
            if (slot.lastArtIsMusic == isMusic) {
                if (isMusic) {
                    slot.art.setPadding(0, 0, 0, 0)
                    slot.art.background = null
                }
                return
            }
            slot.lastArtIsMusic = isMusic
            val wrap = slot.artWrap
            val art = slot.art
            val ring = slot.artRing
            val lp = wrap.layoutParams as? LinearLayout.LayoutParams ?: return
            if (isMusic) {
                val sz = dp(38)
                if (lp.width != sz || lp.leftMargin != 0) {
                    lp.width = sz; lp.height = sz; lp.leftMargin = 0
                    wrap.layoutParams = lp
                }
                art.scaleType = ImageView.ScaleType.CENTER_CROP
                art.setPadding(0, 0, 0, 0)
                art.background = null
                art.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                art.clipToOutline = true
                art.invalidateOutline()
                ring.visibility = View.VISIBLE
            } else {
                val sz = dp(32)
                val ml = dp(4)
                if (lp.width != sz || lp.leftMargin != ml) {
                    lp.width = sz; lp.height = sz; lp.leftMargin = ml
                    wrap.layoutParams = lp
                }
                art.scaleType = ImageView.ScaleType.FIT_CENTER
                art.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dpf(8f))
                    }
                }
                art.clipToOutline = true
                art.invalidateOutline()
                ring.visibility = View.GONE
            }
        }

        /** 构建 1:1 像素对齐的胶囊内部排版（主胶囊可交互，底层背板纯展示预览） */
        private fun buildCardSlotViews(interactive: Boolean): CardSlotViews {
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
                if (!interactive) {
                    isClickable = false
                    isFocusable = false
                    alpha = backRestContentAlpha
                }
            }

            val wrap = FrameLayout(ctx).apply {
                isClickable = interactive
                isFocusable = false
                if (interactive) {
                    setOnClickListener {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        if (showingMusic) {
                            LockIslandHook.diag("tap: albumCover -> opening Honor MusicKeyguard")
                            onEnteringMusicKeyguard()
                            if (!Island.enterNativeMusicKeyguard()) {
                                animateExpandToNative()
                            }
                        } else {
                            animateExpandToNative()
                        }
                    }
                }
            }
            val art = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }
            wrap.addView(
                art,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            val ring = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(Math.max(1, (0.65f * ctx.resources.displayMetrics.density).toInt()), Color.argb(74, 255, 255, 255))
                }
            }
            wrap.addView(
                ring,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            content.addView(wrap, LinearLayout.LayoutParams(dp(38), dp(38)))

            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val lDot = View(ctx).apply {
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(235, 76, 217, 100))
                }
            }
            titleRow.addView(lDot, LinearLayout.LayoutParams(dp(5), dp(5)).apply {
                rightMargin = dp(4)
            })
            val titleTv = label("", 12.5f, medium = true)
            titleRow.addView(
                titleTv,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            texts.addView(titleRow)

            val subTv = label("", 10.5f, medium = false).apply {
                setTextColor(Color.argb(185, 255, 255, 255))
            }
            texts.addView(
                subTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            )
            content.addView(
                texts,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(9)
                    rightMargin = dp(4)
                }
            )

            val badgeTv = label("", 10f, medium = true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dpf(9f)
                    setColor(Color.argb(66, 255, 255, 255))
                }
                setPadding(dp(6), dp(3), dp(6), dp(3))
            }
            content.addView(badgeTv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) })

            val ppVec = PlayPauseDrawable(true)
            val pBtn = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(42, 255, 255, 255))
                }
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setImageDrawable(ppVec)
                isClickable = interactive
                isFocusable = false
                if (interactive) {
                    setOnClickListener {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        LockIslandHook.diag("tap: playBtn")
                        togglePlay()
                    }
                }
            }
            content.addView(pBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

            return CardSlotViews(
                root = content,
                artWrap = wrap,
                art = art,
                artRing = ring,
                liveDot = lDot,
                title = titleTv,
                sub = subTv,
                badge = badgeTv,
                playBtn = pBtn,
                playPauseVector = ppVec,
            )
        }

        private fun makeRootLayoutParams(host: ViewGroup, heightPx: Int): ViewGroup.LayoutParams = when (host) {
            is RelativeLayout -> RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                heightPx
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            }
            is FrameLayout -> FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                heightPx
            ).apply {
                gravity = Gravity.BOTTOM
            }
            else -> ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        private fun ensureRoot(): FrameLayout? {
            root?.let { existing ->
                if (existing.parent != null) {
                    if (!mountedInBottomTools) {
                        val panel = panelRoot()
                        if (panel != null) {
                            findShortcuts(panel)
                            val toolsHost = leftShortcut?.parent as? ViewGroup
                            if (toolsHost != null && toolsHost !== existing.parent) {
                                (existing.parent as? ViewGroup)?.removeView(existing)
                                toolsHost.addView(existing, makeRootLayoutParams(toolsHost, dp(120)))
                                mountedInBottomTools = true
                                shortcutSynced = false
                            }
                        }
                    }
                    return existing
                }
            }
            val panel = panelRoot() ?: return null
            if (!probed) { probed = true; probe(panel) }
            findShortcuts(panel)
            val mountHost: ViewGroup = (leftShortcut?.parent as? ViewGroup)?.also {
                mountedInBottomTools = true
            } ?: panel

            val r = FrameLayout(ctx).apply {
                isClickable = false
                isFocusable = false
                clipChildren = false
                clipToPadding = false
            }

            val initH = dp(50)
            val cHost = FrameLayout(ctx).apply {
                clipChildren = false
                clipToPadding = false
            }
            capsuleHost = cHost

            // 双真玻璃对等胶囊（均可互换为主卡/背板，支持原地无瞬移角色互换）
            fun createGlassDeck(isFront: Boolean): Pair<LiquidGlassCapsuleView, CardSlotViews> {
                val deck = LiquidGlassCapsuleView(ctx, isFrontRole = isFront).apply {
                    elevation = 0f
                    outlineAmbientShadowColor = Color.TRANSPARENT
                    outlineSpotShadowColor = Color.TRANSPARENT
                    setOnClickListener {
                        if (!isFrontRole) return@setOnClickListener
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        handleCapsulePrimaryTap()
                    }
                }
                val slot = buildCardSlotViews(interactive = true)
                slot.root.alpha = if (isFront) 1f else currentBackRestContentAlpha()
                applyRoleInteractivity(deck, slot, isFront)
                deck.addView(
                    slot.root,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                return deck to slot
            }

            val (back, bSlot) = createGlassDeck(isFront = false)
            back.apply {
                visibility = View.GONE
                scaleX = backRestScale
                scaleY = backRestScale
                translationY = backRestTy()
                alpha = backRestAlpha
            }
            backCapsule = back
            backSlot = bSlot
            cHost.addView(
                back,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                }
            )

            val (cap, fSlot) = createGlassDeck(isFront = true)
            capsule = cap
            frontSlot = fSlot
            capsuleContent = fSlot.root
            artWrap = fSlot.artWrap

            cHost.addView(
                cap,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                }
            )

            pageDots = PageDotsView(ctx).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            cHost.addView(
                pageDots,
                FrameLayout.LayoutParams(dp(44), dp(5)).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    topMargin = initH - dp(7)
                }
            )

            sideBracketView = CapsuleBracketView(ctx).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            cHost.addView(
                sideBracketView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                }
            )
            cornerBracketView = CapsuleCornerBracketView(ctx).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            cHost.addView(
                cornerBracketView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                }
            )

            r.addView(cHost, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, initH + dp(6)
            ).apply {
                gravity = Gravity.BOTTOM; leftMargin = dp(84); rightMargin = dp(84); bottomMargin = dp(26)
            })
            mountHost.addView(r, makeRootLayoutParams(mountHost, initH + dp(60)))
            LockIslandHook.diag("probe: root mounted into ${mountHost.javaClass.simpleName} (inBottomTools=$mountedInBottomTools)")
            root = r
            Island.seedColorsFromShortcut(rightShortcut)
            applyAdaptiveAppearance()
            return r
        }

        private fun probe(panel: ViewGroup) {
            try {
                getOverlaySiblings()
                findShortcuts(panel)
            } catch (t: Throwable) { LockIslandHook.diag("probe failed: ${t.message}") }
        }

        private fun isKeyguardBaseLocked(): Boolean {
            if (isShadeOverlayOpen()) return false
            val s = LockIslandHook.statusBarState
            if (s != -1) return s == 1
            return try {
                (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
            } catch (_: Throwable) { false }
        }

        private fun isNormalKeyguardLocked(): Boolean =
            isKeyguardBaseLocked() && !Island.isInMusicKeyguardMode()

        private fun restoreStackIfWeHid() {
            if (weHidStack) {
                weHidStack = false
                if (stack.visibility == View.INVISIBLE) stack.visibility = View.VISIBLE
            }
        }

        fun applyGate() {
            runOnMainSyncOrPost {
                try {
                    if (!isKeyguardBaseLocked()) {
                        exitIslandImmediate()
                    } else {
                        tick()
                    }
                } catch (_: Throwable) {}
            }
        }

        private fun fieldsForSbn(cls: Class<*>): List<Field> = sbnFieldCache.computeIfAbsent(cls) {
            val priority = mutableListOf<Field>()
            val others = mutableListOf<Field>()
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java && c != View::class.java && c != ViewGroup::class.java) {
                for (f in c.declaredFields) {
                    val t = f.type
                    if (t.isPrimitive || t == String::class.java || t.isArray) continue
                    try {
                        f.isAccessible = true
                        if (StatusBarNotification::class.java.isAssignableFrom(t) ||
                            t.name.contains("NotificationEntry")
                        ) priority.add(f) else others.add(f)
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            priority + others
        }

        private fun fieldsForEntry(cls: Class<*>): List<Field> = entryFieldCache.computeIfAbsent(cls) {
            val priority = mutableListOf<Field>()
            val others = mutableListOf<Field>()
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    val t = f.type
                    if (t.isPrimitive || t == String::class.java || t.isArray) continue
                    try {
                        f.isAccessible = true
                        if (StatusBarNotification::class.java.isAssignableFrom(t)) priority.add(f)
                        else others.add(f)
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            priority + others
        }

        private fun readRowRedacted(row: View): Boolean? {
            try {
                val hwPublic = XposedHelpers.callMethod(row, "isHwShowingPublic") as? Boolean
                if (hwPublic != null) return hwPublic
            } catch (_: Throwable) {}
            try {
                return XposedHelpers.getBooleanField(row, "mShowingPublic")
            } catch (_: Throwable) {}
            return null
        }

        private fun collectNotifs(): List<NotifItem> {
            val out = LinkedHashMap<String, NotifItem>()
            fun sbnOf(v: View): StatusBarNotification? {
                for (f in fieldsForSbn(v.javaClass)) {
                    try {
                        val value = f.get(v) ?: continue
                        if (value is StatusBarNotification) return value
                        if (value.javaClass.name.contains("NotificationEntry")) {
                            for (ef in fieldsForEntry(value.javaClass)) {
                                try {
                                    val ev = ef.get(value)
                                    if (ev is StatusBarNotification) return ev
                                } catch (_: Throwable) {}
                            }
                        }
                    } catch (_: Throwable) {}
                }
                return null
            }
            fun walk(v: View) {
                val n = v.javaClass.name
                if (n.contains("NotificationRow") || n.contains("ExpandableNotification")) {
                    sbnOf(v)?.let { sbn ->
                        out[sbn.key] = NotifItem(sbn, v, readRowRedacted(v))
                    }
                    return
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
            } catch (_: Throwable) { null }
        }

        private fun hideContent(): Boolean {
            return try {
                Settings.Secure.getInt(
                    ctx.contentResolver,
                    "lock_screen_allow_private_notifications", 1
                ) == 0
            } catch (_: Throwable) { false }
        }

        private fun extractAlbumBitmap(meta: MediaMetadata?): Bitmap? {
            if (meta == null) return null
            meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)?.let { return it }
            meta.getBitmap(MediaMetadata.METADATA_KEY_ART)?.let { return it }
            meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)?.let { return it }
            for (key in listOf(
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
            )) {
                val uriStr = meta.getString(key) ?: continue
                try {
                    ctx.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.let { return it }
                    }
                } catch (_: Throwable) {}
            }
            return null
        }

        private fun bindMusicArtwork(iv: ImageView?, m: MediaController, updateAccent: Boolean = true) {
            if (iv == null) return
            Island.getNativeAlbumDrawable()?.let { drw ->
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
                return
            }
            extractAlbumBitmap(m.metadata)?.let { bmp ->
                iv.setImageBitmap(bmp)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(null, bmp))
                return
            }
            setAppIcon(iv, m.packageName, updateAccent)
        }

        private fun isBitmapMonochromeWhite(bmp: Bitmap): Boolean {
            return try {
                var visiblePx = 0
                var colorfulPx = 0
                var brightPx = 0
                val hsv = FloatArray(3)
                val stepX = Math.max(1, bmp.width / 16)
                val stepY = Math.max(1, bmp.height / 16)
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        val px = bmp.getPixel(x, y)
                        if (Color.alpha(px) >= 100) {
                            visiblePx++
                            Color.colorToHSV(px, hsv)
                            if (hsv[1] >= 0.20f) colorfulPx++
                            if (hsv[2] >= 0.72f) brightPx++
                        }
                        x += stepX
                    }
                    y += stepY
                }
                visiblePx > 0 && colorfulPx == 0 && brightPx >= visiblePx * 0.7f
            } catch (_: Throwable) { false }
        }

        private fun isDrawableMonochromeWhite(drawable: Drawable): Boolean {
            val bmp = try {
                val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                val c = Canvas(b)
                val old = drawable.copyBounds()
                drawable.setBounds(0, 0, 16, 16)
                drawable.draw(c)
                drawable.bounds = old
                b
            } catch (_: Throwable) { return false }
            return try {
                isBitmapMonochromeWhite(bmp)
            } finally {
                try { bmp.recycle() } catch (_: Throwable) {}
            }
        }

        private fun bitmapHasVisibleContent(bmp: Bitmap): Boolean {
            return try {
                val stepX = Math.max(1, bmp.width / 12)
                val stepY = Math.max(1, bmp.height / 12)
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        if (Color.alpha(bmp.getPixel(x, y)) >= 40) return true
                        x += stepX
                    }
                    y += stepY
                }
                false
            } catch (_: Throwable) { false }
        }

        private fun readOriginalIconColor(v: ImageView): Int {
            return try {
                val c = XposedHelpers.callMethod(v, "getOriginalIconColor") as? Int ?: 0
                // CachingIconView.COLOR_DEFAULT == 1
                if (c == 0 || c == 1 || c == Color.WHITE || Color.alpha(c) < 60) 0 else c
            } catch (_: Throwable) { 0 }
        }

        private fun findRowIconView(row: View?): ImageView? {
            if (row == null) return null
            var visibleMatch: ImageView? = null
            var anyMatch: ImageView? = null
            fun walk(v: View, branchVisible: Boolean) {
                if (visibleMatch != null) return
                val curVis = branchVisible && v.visibility == View.VISIBLE
                if (v is ImageView && v.id == android.R.id.icon && v.drawable != null) {
                    if (curVis) {
                        visibleMatch = v
                        return
                    } else if (anyMatch == null) {
                        anyMatch = v
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i), curVis)
                }
            }
            try {
                if (row is ViewGroup) {
                    for (i in 0 until row.childCount) walk(row.getChildAt(i), true)
                }
            } catch (_: Throwable) {}
            return visibleMatch ?: anyMatch
        }

        /** 像素级直采原厂通知图标 View（原样保留 backgroundTintList / ColorFilter / padding / imageTintList，零失真） */
        private fun captureIconViewBitmap(iconView: ImageView): Bitmap? {
            var target: View = iconView
            if (iconView.background == null && iconView.alpha > 0.9f) {
                val p = iconView.parent as? ViewGroup
                if (p != null && p.background != null &&
                    p.width in dp(20)..dp(52) && p.height in dp(20)..dp(52) &&
                    Math.abs(p.width - p.height) <= dp(4)
                ) {
                    var visChildren = 0
                    for (i in 0 until p.childCount) {
                        if (p.getChildAt(i).visibility == View.VISIBLE) visChildren++
                    }
                    if (visChildren <= 1) target = p
                }
            }
            val tw = target.width
            val th = target.height
            if (tw <= 0 || th <= 0) return null
            val outSz = dp(36).coerceAtLeast(36)
            return try {
                val bmp = Bitmap.createBitmap(outSz, outSz, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.scale(outSz.toFloat() / tw.toFloat(), outSz.toFloat() / th.toFloat())
                target.draw(canvas)
                if (bitmapHasVisibleContent(bmp)) bmp else {
                    bmp.recycle()
                    null
                }
            } catch (_: Throwable) { null }
        }

        private fun cloneIconDrawableWithTint(v: ImageView): Drawable? {
            val src = v.drawable ?: return null
            val d = src.constantState?.newDrawable()?.mutate() ?: src
            try {
                v.colorFilter?.let { d.colorFilter = it }
                v.imageTintList?.let { d.setTintList(it) }
                v.imageTintMode?.let { d.setTintMode(it) }
            } catch (_: Throwable) {}
            return d
        }

        private fun bindNotificationIcon(iv: ImageView?, item: NotifItem, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null

            val iconView = findRowIconView(item.rowView)
            if (iconView != null) {
                val resolvedAccent = readOriginalIconColor(iconView).takeIf { it != 0 }
                    ?: item.sbn.notification.color.takeIf { it != 0 && it != Color.WHITE } ?: 0

                // 1. 优先像素级直采已布局的原厂图标（含青色底睡眠图标与全部第三方应用图标，零 tint 丢失/零误加 padding）
                captureIconViewBitmap(iconView)?.let { bmp ->
                    if (resolvedAccent != 0 && isBitmapMonochromeWhite(bmp)) {
                        iv.background = GradientDrawable().apply {
                            cornerRadius = dpf(8f)
                            setColor(resolvedAccent)
                        }
                        iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                        iv.setImageBitmap(bmp)
                        iv.visibility = View.VISIBLE
                        if (updateAccent) capsule?.setAccentColor(resolvedAccent)
                        return
                    }
                    iv.setImageBitmap(bmp)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(null, bmp))
                    return
                }

                // 2. 尚未完成布局时的安全 Drawable 回退（同步保留原厂 ColorFilter/TintList，不扒丢 tint 的 background）
                cloneIconDrawableWithTint(iconView)?.let { drw ->
                    if (resolvedAccent != 0 && isDrawableMonochromeWhite(drw)) {
                        iv.background = GradientDrawable().apply {
                            cornerRadius = dpf(8f)
                            setColor(resolvedAccent)
                        }
                        iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                        iv.setImageDrawable(drw)
                        iv.visibility = View.VISIBLE
                        if (updateAccent) capsule?.setAccentColor(resolvedAccent)
                        return
                    }
                    iv.setImageDrawable(drw)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
                    return
                }
            }
            try {
                val large = item.sbn.notification.getLargeIcon()?.loadDrawable(ctx)
                if (large != null) {
                    iv.setImageDrawable(large)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(large))
                    return
                }
            } catch (_: Throwable) {}
            try {
                val small = item.sbn.notification.smallIcon?.loadDrawable(ctx)?.mutate()
                if (small != null) {
                    val accent = item.sbn.notification.color.takeIf { it != 0 }
                        ?: Color.argb(64, 255, 255, 255)
                    iv.background = GradientDrawable().apply {
                        cornerRadius = dpf(8f)
                        setColor(accent)
                    }
                    iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                    small.setTint(Color.WHITE)
                    iv.setImageDrawable(small)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) {
                        capsule?.setAccentColor(
                            if (item.sbn.notification.color != 0) item.sbn.notification.color
                            else Color.WHITE
                        )
                    }
                    return
                }
            } catch (_: Throwable) {}
            setAppIcon(iv, item.sbn.packageName, updateAccent)
        }

        private fun bindPlayPauseIcon(iv: ImageView?, vector: PlayPauseDrawable, playing: Boolean) {
            if (iv == null) return
            val fg = if (Island.isDarkForeground) Color.argb(235, 24, 24, 28) else Color.argb(245, 255, 255, 255)
            val nativeDrw = Island.getNativePlayPauseDrawable()
            if (nativeDrw != null) {
                nativeDrw.setTint(fg)
                iv.setImageDrawable(nativeDrw)
            } else {
                vector.setTintColor(fg)
                vector.setPlaying(playing)
                iv.setImageDrawable(vector)
            }
        }

        private fun collectVisibleTexts(v: View?, out: MutableList<String>, limit: Int = 6) {
            if (v == null || out.size >= limit) return
            if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim()?.replace("\n", " ") ?: ""
                if (t.length >= 2 && !out.contains(t)) {
                    out.add(t)
                }
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    collectVisibleTexts(v.getChildAt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }

        private fun extractCardViewIconDrawable(cardView: View?): Drawable? {
            if (cardView == null) return null
            val contentRoot = try {
                XposedHelpers.callMethod(cardView, "getCardContentView") as? View
            } catch (_: Throwable) { null } ?: cardView
            var best: Drawable? = null
            var bestScore = Int.MIN_VALUE
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
                if (v is ImageView && v.drawable != null) {
                    val w = v.width
                    val h = v.height
                    // 优先选择正方形中等尺寸的应用/服务图标，避开背景大图或极小装饰点
                    val minSide = dp(16)
                    val maxSide = dp(64)
                    val score = if (w in minSide..maxSide && h in minSide..maxSide) {
                        val sqPenalty = Math.abs(w - h)
                        1000 - sqPenalty
                    } else if (w == 0 || h == 0) {
                        val dw = v.drawable.intrinsicWidth
                        val dh = v.drawable.intrinsicHeight
                        if (dw in 24..256 && dh in 24..256 && Math.abs(dw - dh) <= 32) 500 else -100
                    } else -200
                    if (score > bestScore) {
                        bestScore = score
                        best = v.drawable.constantState?.newDrawable()?.mutate() ?: v.drawable
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            try { walk(contentRoot) } catch (_: Throwable) {}
            return if (bestScore > 0) best else null
        }

        private fun parseDynamicCardRecord(record: Any?, view: View?): DynamicLiveItem? {
            if (record == null && view == null) return null
            try {
                val cardView = view ?: try {
                    XposedHelpers.getObjectField(record, "dynamicCardView") as? View
                } catch (_: Throwable) { null }
                if (cardView != null && cardView.visibility == View.GONE) return null
                // 过滤悬浮横幅态，避免锁屏重复
                val isHeadsUp = try {
                    cardView != null && XposedHelpers.getBooleanField(cardView, "mIsHeadsUp")
                } catch (_: Throwable) { false }
                if (isHeadsUp && cardView?.parent !== stack) return null

                val rec = record ?: try {
                    if (cardView != null) XposedHelpers.getObjectField(cardView, "mDynamicCardRecord") else null
                } catch (_: Throwable) { null } ?: return null

                val recClassName = rec.javaClass.name
                val rawKey = try { XposedHelpers.getObjectField(rec, "key") as? String } catch (_: Throwable) { null }
                    ?: try { if (cardView != null) XposedHelpers.callMethod(cardView, "getRecordKey") as? String else null } catch (_: Throwable) { null }
                    ?: "dyn:${System.identityHashCode(rec)}"
                val recPkg = try { XposedHelpers.getObjectField(rec, "packageName") as? String } catch (_: Throwable) { null } ?: ""
                val recService = try { XposedHelpers.getObjectField(rec, "serviceName") as? String } catch (_: Throwable) { null } ?: ""
                val recSmallIcon = try { XposedHelpers.getObjectField(rec, "smallIcon") as? android.graphics.drawable.Icon } catch (_: Throwable) { null }
                val recTs = try { XposedHelpers.getLongField(rec, "cardStartShowTimeStamp") } catch (_: Throwable) { 0L }
                val recBrand = try {
                    val custom = XposedHelpers.getIntField(rec, "customBrandColor")
                    if (custom != 0) custom else XposedHelpers.getIntField(rec, "brandColor")
                } catch (_: Throwable) { 0 }

                // 子类 1：通知型实况卡（NotificationDynamicCardRecord，自带 StatusBarNotification）
                if (recClassName == LockIslandHook.NOTIF_CARD_RECORD_CLASS) {
                    val sbn = try {
                        XposedHelpers.getObjectField(rec, "sbn") as? StatusBarNotification
                    } catch (_: Throwable) { null }
                    if (sbn != null) {
                        val pkg = sbn.packageName.ifEmpty { recPkg }
                        val appName = appLabel(pkg).ifEmpty { recService }
                        val extras = sbn.notification.extras
                        val nTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
                        val nText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
                        val viewTexts = mutableListOf<String>()
                        val contentV = try {
                            if (cardView != null) XposedHelpers.callMethod(cardView, "getCardContentView") as? View else null
                        } catch (_: Throwable) { null } ?: cardView
                        collectVisibleTexts(contentV, viewTexts)
                        val title = nTitle.ifEmpty { viewTexts.firstOrNull() ?: appName }
                        val sub = when {
                            nText.isNotEmpty() && nText != title -> nText
                            viewTexts.size >= 2 && viewTexts[1] != title -> viewTexts[1]
                            appName.isNotEmpty() && appName != title -> appName
                            else -> "实况通知"
                        }
                        val icon = sbn.notification.getLargeIcon() ?: recSmallIcon ?: sbn.notification.smallIcon
                        val color = sbn.notification.color.takeIf { it != 0 } ?: recBrand
                        return DynamicLiveItem(
                            key = rawKey,
                            pkg = pkg,
                            title = title,
                            subtitle = sub,
                            postTime = if (sbn.postTime > 0L) sbn.postTime else if (recTs > 0L) recTs else System.currentTimeMillis(),
                            cardView = cardView,
                            icon = icon,
                            brandColor = color,
                            backingSbnKey = sbn.key,
                        )
                    }
                }

                // 子类 2：交互型实况卡（InteractionDynamicCardRecord：外卖/打车/航班等灵动胶囊卡）
                var pkg = recPkg
                var serviceName = recService
                var capsuleIcon: android.graphics.drawable.Icon? = null
                var brandColor = recBrand
                val capsuleParts = mutableListOf<String>()

                if (recClassName == LockIslandHook.INTERACTION_CARD_RECORD_CLASS) {
                    val displayInfo = try {
                        XposedHelpers.getObjectField(rec, "displayInfo")
                    } catch (_: Throwable) { null }
                    if (displayInfo != null) {
                        try {
                            val hp = XposedHelpers.callMethod(displayInfo, "getHostPackageName") as? String
                            if (!hp.isNullOrBlank()) pkg = hp
                        } catch (_: Throwable) {}
                        try {
                            val sn = XposedHelpers.callMethod(displayInfo, "getServiceName") as? String
                            if (!sn.isNullOrBlank()) serviceName = sn
                        } catch (_: Throwable) {}
                        try {
                            val capInfo = XposedHelpers.callMethod(displayInfo, "getCapsuleInfo")
                            val capData = if (capInfo != null) XposedHelpers.callMethod(capInfo, "getCapsuleData") else null
                            if (capData != null) {
                                try {
                                    val mt = XposedHelpers.callMethod(capData, "getMainText")?.toString()?.trim()
                                    if (!mt.isNullOrBlank() && !capsuleParts.contains(mt)) capsuleParts.add(mt)
                                } catch (_: Throwable) {}
                                try {
                                    @Suppress("UNCHECKED_CAST")
                                    val mc = XposedHelpers.callMethod(capData, "getMainContent") as? Array<String>
                                    mc?.forEach { s ->
                                        val t = s.trim()
                                        if (t.isNotEmpty() && !capsuleParts.contains(t)) capsuleParts.add(t)
                                    }
                                } catch (_: Throwable) {}
                                try {
                                    @Suppress("UNCHECKED_CAST")
                                    val sc = XposedHelpers.callMethod(capData, "getSubContent") as? Array<String>
                                    sc?.forEach { s ->
                                        val t = s.trim()
                                        if (t.isNotEmpty() && !capsuleParts.contains(t)) capsuleParts.add(t)
                                    }
                                } catch (_: Throwable) {}
                                try {
                                    capsuleIcon = XposedHelpers.callMethod(capData, "getFirstIcon") as? android.graphics.drawable.Icon
                                } catch (_: Throwable) {}
                                if (brandColor == 0) {
                                    try {
                                        val cb = XposedHelpers.callMethod(capData, "getCustomBrandColor") as? Int ?: 0
                                        val b = XposedHelpers.callMethod(capData, "getBrandColor") as? Int ?: 0
                                        brandColor = if (cb != 0) cb else b
                                    } catch (_: Throwable) {}
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }

                val appName = if (pkg.isNotEmpty()) appLabel(pkg) else serviceName
                val viewTexts = mutableListOf<String>()
                val contentV = try {
                    if (cardView != null) XposedHelpers.callMethod(cardView, "getCardContentView") as? View else null
                } catch (_: Throwable) { null } ?: cardView
                collectVisibleTexts(contentV, viewTexts)

                // 过滤出实时状态/进度文案（剔除纯应用名，保留如「已接单 / 骑手距您 300m / 预计 12:45 送达」）
                val isSystemHost = pkg == "com.hihonor.assistant" || pkg == "com.hihonor.android.launcher" ||
                    pkg == "com.android.systemui" || appName.contains("YOYO", ignoreCase = true)
                val statusParts = capsuleParts.filter { it != appName && it != pkg }
                val detailParts = viewTexts.filter { it != appName && it != pkg }

                val title: String
                val subtitle: String
                when {
                    detailParts.isNotEmpty() -> {
                        title = detailParts[0]
                        val extra = detailParts.getOrNull(1)
                            ?: statusParts.firstOrNull { it != title && !title.contains(it) }
                        subtitle = when {
                            extra != null && (isSystemHost || extra.length >= 8 || appName.isEmpty() || extra.contains(appName)) -> extra
                            extra != null -> "$appName · $extra"
                            !isSystemHost && appName.isNotEmpty() -> appName
                            else -> "实况通知"
                        }
                    }
                    statusParts.isNotEmpty() -> {
                        title = statusParts[0]
                        val extra = statusParts.getOrNull(1)
                        subtitle = when {
                            extra != null && (isSystemHost || extra.length >= 8 || appName.isEmpty() || extra.contains(appName)) -> extra
                            extra != null -> "$appName · $extra"
                            !isSystemHost && appName.isNotEmpty() -> appName
                            else -> "实况通知"
                        }
                    }
                    appName.isNotEmpty() -> {
                        title = appName
                        subtitle = serviceName.takeIf {
                            it.isNotEmpty() && it != appName && it.any { ch -> ch.code > 127 }
                        } ?: "实况通知"
                    }
                    else -> return null
                }

                return DynamicLiveItem(
                    key = rawKey,
                    pkg = pkg,
                    title = title,
                    subtitle = subtitle,
                    postTime = if (recTs > 0L) recTs else System.currentTimeMillis(),
                    cardView = cardView,
                    icon = capsuleIcon ?: recSmallIcon,
                    brandColor = brandColor,
                )
            } catch (_: Throwable) {
                return null
            }
        }

        private fun collectDynamicLiveItems(): List<DynamicLiveItem> {
            val out = LinkedHashMap<String, DynamicLiveItem>()
            // 1. 直接遍历锁屏通知栈内的 DynamicCardView
            fun walk(v: View) {
                if (v.javaClass.name == LockIslandHook.DYNAMIC_CARD_VIEW_CLASS) {
                    parseDynamicCardRecord(null, v)?.let { item -> out[item.key] = item }
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            try { walk(stack) } catch (_: Throwable) {}

            // 2. 补充读取 NotificationCenterCardManager.dynamicCardMap（确保音乐锁屏或折叠态同样可见）
            try {
                val cl = LockIslandHook.systemUiClassLoader
                if (cl != null) {
                    val mgrCls = XposedHelpers.findClass(LockIslandHook.DYNAMIC_CARD_MANAGER_CLASS, cl)
                    val mgr = XposedHelpers.getStaticObjectField(mgrCls, "mNotificationCenterCardManager")
                    if (mgr != null) {
                        val map = XposedHelpers.getObjectField(mgr, "dynamicCardMap") as? Map<*, *>
                        map?.values?.forEach { rec ->
                            parseDynamicCardRecord(rec, null)?.let { item ->
                                if (!out.containsKey(item.key)) out[item.key] = item
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            val list = out.values.sortedByDescending { it.postTime }
            val sig = list.joinToString(";") { "${it.pkg}:${it.title}|${it.subtitle}" }
            if (sig != Island.lastLoggedLiveSig) {
                Island.lastLoggedLiveSig = sig
                if (list.isNotEmpty()) {
                    LockIslandHook.diag("liveCard: count=${list.size} -> $sig")
                }
            }
            return list
        }

        private fun bindLiveIcon(iv: ImageView?, live: DynamicLiveItem, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null

            // 1. 优先用实况胶囊/记录自带图标（如淘宝外卖骑手图标）
            try {
                val drw = live.icon?.loadDrawable(ctx)?.mutate()
                if (drw != null) {
                    iv.setImageDrawable(drw)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) {
                        val aura = if (live.brandColor != 0) live.brandColor else sampleVibrantColor(drw)
                        capsule?.setAccentColor(aura)
                    }
                    return
                }
            } catch (_: Throwable) {}

            // 2. 次选用 DynamicCardView 卡片内图标
            extractCardViewIconDrawable(live.cardView)?.let { drw ->
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) {
                    val aura = if (live.brandColor != 0) live.brandColor else sampleVibrantColor(drw)
                    capsule?.setAccentColor(aura)
                }
                return
            }

            // 3. 兜底使用宿主应用图标
            if (live.pkg.isNotEmpty()) {
                setAppIcon(iv, live.pkg, updateAccent)
                if (updateAccent && live.brandColor != 0) capsule?.setAccentColor(live.brandColor)
            } else {
                iv.visibility = View.GONE
            }
        }

        private fun buildPriorityCards(
            notifs: List<NotifItem>,
            dynamicLives: List<DynamicLiveItem>,
            m: MediaController?,
            hasMedia: Boolean,
            playing: Boolean,
            privSetting: Boolean,
        ): List<IslandCard> {
            val musicCards = mutableListOf<IslandCard>()
            val liveCards = mutableListOf<IslandCard>()
            val normalCards = mutableListOf<IslandCard>()

            if (hasMedia && m != null) {
                val title = m.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "正在播放"
                val artist = m.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
                musicCards.add(
                    IslandCard(
                        id = "media:${m.packageName}",
                        tier = CardTier.MUSIC,
                        pkg = m.packageName,
                        title = title,
                        subtitle = if (artist.isNotEmpty()) artist else appLabel(m.packageName),
                        postTime = Long.MAX_VALUE,
                        media = m,
                        playing = playing,
                    )
                )
            }

            // 1. 内置系统级实况卡：手电筒 / 个人热点 / 免打扰 / 外部实况通道
            if (FlashlightSupport.isOn()) {
                val fi = FlashlightSupport.currentInfo()
                liveCards.add(
                    IslandCard(
                        id = "sys:flashlight",
                        tier = CardTier.LIVE,
                        pkg = "com.android.systemui",
                        title = "手电筒已开启",
                        subtitle = if (fi.adjustable) "亮度 ${fi.percent}% · 点按调节" else "正在照明 · 点按关闭",
                        postTime = Long.MAX_VALUE - 10L,
                        liveKind = LiveWindowKind.FLASHLIGHT,
                        customIcon = FlashlightGlyphDrawable(),
                        accentColor = Color.parseColor("#FFFFC542"),
                        flashlight = fi,
                    )
                )
            }

            val hotspotNotif = notifs.firstOrNull { n ->
                val txt = "${n.title} ${n.text}"
                txt.contains("个人热点") || txt.contains("热点网络共享") || txt.contains("移动网络共享")
            }
            val hsState = HotspotSupport.observe(
                ctx,
                notifText = hotspotNotif?.let { "${it.title} ${it.text}" } ?: "",
                notifPresent = hotspotNotif != null,
            )
            if (hsState.active) {
                liveCards.add(
                    IslandCard(
                        id = "sys:hotspot",
                        tier = CardTier.LIVE,
                        pkg = hotspotNotif?.sbn?.packageName ?: "com.android.systemui",
                        title = "个人热点",
                        subtitle = hsState.detail,
                        postTime = Long.MAX_VALUE - 20L,
                        notif = hotspotNotif,
                        liveKind = LiveWindowKind.HOTSPOT,
                        customIcon = HotspotGlyphDrawable(),
                        accentColor = Color.parseColor("#FF2FD47B"),
                        hotspot = hsState,
                    )
                )
            }

            val dndNotif = notifs.firstOrNull { n ->
                n.sbn.tag?.contains("zenmode") == true ||
                    n.title.contains("免打扰") || n.title.contains("睡眠") ||
                    n.text.contains("已开启“睡眠”") || n.text.contains("勿扰")
            }
            val dndState = DndSupport.read(ctx, notifScenarioHint = dndNotif?.title ?: "")
            if (dndState.active) {
                liveCards.add(
                    IslandCard(
                        id = "sys:dnd",
                        tier = CardTier.LIVE,
                        pkg = dndNotif?.sbn?.packageName ?: "android",
                        title = dndState.scenario,
                        subtitle = "专注模式已开启 · 点按管理",
                        postTime = Long.MAX_VALUE - 30L,
                        notif = dndNotif,
                        liveKind = LiveWindowKind.DND,
                        customIcon = DndMoonGlyphDrawable(dndState.accentColor),
                        accentColor = dndState.accentColor,
                        dnd = dndState,
                    )
                )
            }

            LiveFeed.readActive()?.let { feed ->
                liveCards.add(
                    IslandCard(
                        id = "feed:${feed.id}",
                        tier = CardTier.LIVE,
                        pkg = feed.pkg,
                        title = feed.title,
                        subtitle = feed.subtitle,
                        postTime = feed.updatedAt,
                        liveKind = when (feed.kind) {
                            "delivery" -> LiveWindowKind.DELIVERY
                            "nav" -> LiveWindowKind.NAVI
                            else -> LiveWindowKind.GENERIC
                        },
                        accentColor = feed.accentColor,
                        externalFeed = feed,
                    )
                )
            }

            // 2. 荣耀自研 DynamicCardView 实况通知（外卖/打车/航班/导航等），并记录对应 sbnKey 防重复
            val dynamicSbnKeys = HashSet<String>()
            hotspotNotif?.sbn?.key?.let { dynamicSbnKeys.add(it) }
            dndNotif?.sbn?.key?.let { dynamicSbnKeys.add(it) }
            for (live in dynamicLives) {
                live.backingSbnKey?.let { dynamicSbnKeys.add(it) }
                val isNav = NavTextParser.looksLikeNavTexts(live.pkg, listOf(live.title, live.subtitle))
                val navInfo = if (isNav) NavTextParser.parse(live.title, live.subtitle) else null
                liveCards.add(
                    IslandCard(
                        id = "live:${live.key}",
                        tier = CardTier.LIVE,
                        pkg = live.pkg,
                        title = live.title,
                        subtitle = live.subtitle,
                        postTime = live.postTime,
                        live = live,
                        liveKind = if (isNav) LiveWindowKind.NAVI else null,
                        nav = navInfo,
                    )
                )
            }

            val mediaPkg = if (hasMedia) m?.packageName else null
            val rawNormals = mutableListOf<IslandCard>()
            for (item in notifs) {
                if (item.sbn.key in dynamicSbnKeys) continue
                if (mediaPkg != null && item.sbn.packageName == mediaPkg && item.isMediaTransport()) {
                    continue
                }
                val vis = item.sbn.notification.visibility
                val secret = when {
                    vis == Notification.VISIBILITY_PUBLIC -> false
                    item.rowRedacted != null -> item.rowRedacted
                    else -> privSetting || vis == Notification.VISIBILITY_SECRET
                }
                val title = if (secret) appLabel(item.sbn.packageName)
                else item.title.ifEmpty { appLabel(item.sbn.packageName) }
                val sub = if (secret) "通知内容已隐藏" else item.text

                // 识别荣耀时钟 / 录音机 / 地图导航实况通知
                val clockInfo = if (!secret && DeskClockText.isDeskClockPkg(item.sbn.packageName)) {
                    DeskClockText.parse(title, sub)
                } else null
                val recInfo = if (!secret && RecorderSupport.isRecorderPkg(item.sbn.packageName)) {
                    RecorderSupport.parse(title, sub, item.rowView)
                } else null
                val navInfo = if (!secret && NavTextParser.looksLikeNavTexts(item.sbn.packageName, listOf(title, sub))) {
                    NavTextParser.parse(title, sub)
                } else null

                val isLive = clockInfo != null || recInfo != null || navInfo != null || item.isLiveNotification()
                val card = IslandCard(
                    id = "notif:${item.sbn.key}",
                    tier = if (isLive) CardTier.LIVE else CardTier.NORMAL,
                    pkg = item.sbn.packageName,
                    title = when {
                        clockInfo != null -> clockInfo.displayTime
                        recInfo != null -> "${recInfo.statusText} ${recInfo.displayTime}"
                        else -> title
                    },
                    subtitle = when {
                        clockInfo != null -> clockInfo.label
                        recInfo != null -> "点按展开实时声波与控制"
                        else -> sub
                    },
                    postTime = item.sbn.postTime,
                    notif = item,
                    secret = secret,
                    liveKind = when {
                        clockInfo != null -> LiveWindowKind.CLOCK
                        recInfo != null -> LiveWindowKind.RECORDER
                        navInfo != null -> LiveWindowKind.NAVI
                        isLive -> LiveWindowKind.GENERIC
                        else -> null
                    },
                    customIcon = when {
                        clockInfo != null -> ClockGlyphDrawable()
                        recInfo != null -> RecorderGlyphDrawable()
                        else -> null
                    },
                    accentColor = when {
                        clockInfo != null -> Color.parseColor("#FFFF9F0A")
                        recInfo != null -> Color.parseColor("#FFFF3B30")
                        navInfo != null -> Color.parseColor("#FF0A84FF")
                        else -> 0
                    },
                    clock = clockInfo,
                    recorder = recInfo,
                    nav = navInfo,
                )
                if (isLive) liveCards.add(card) else rawNormals.add(card)
            }

            liveCards.sortByDescending { it.postTime }
            rawNormals.sortByDescending { it.postTime }

            // 3. 普通通知智能聚合：超过 1 条时收口为「N 条通知」堆叠图标卡，保持锁屏岛清爽
            if (rawNormals.size > 1) {
                val lead = rawNormals.first()
                val groupItems = rawNormals.mapNotNull { it.notif }
                val stackIcons = groupItems.mapNotNull { ni ->
                    try { ctx.packageManager.getApplicationIcon(ni.sbn.packageName) } catch (_: Throwable) { null }
                }.distinctBy { it.constantState }.take(3)
                normalCards.add(
                    IslandCard(
                        id = "notifstack:${rawNormals.size}:${lead.id}",
                        tier = CardTier.NORMAL,
                        pkg = lead.pkg,
                        title = "${rawNormals.size} 条通知",
                        subtitle = if (lead.secret) "${appLabel(lead.pkg)} 等新消息" else "${lead.title} · ${lead.subtitle}".trimEnd(' ', '·'),
                        postTime = lead.postTime,
                        notif = lead.notif,
                        secret = lead.secret,
                        customIcon = if (stackIcons.isNotEmpty()) NotificationStackDrawable(stackIcons) else null,
                        notifGroup = groupItems,
                    )
                )
            } else {
                normalCards.addAll(rawNormals)
            }
            return musicCards + liveCards + normalCards
        }

        private fun renderPageDots(total: Int, active: Int) {
            pageDots?.update(total, active, Island.isDarkForeground)
        }

        private fun setVisIfChanged(v: View?, vis: Int) {
            if (v != null && v.visibility != vis) v.visibility = vis
        }

        private fun bindCardToSlot(
            slot: CardSlotViews,
            card: IslandCard,
            cardIndex: Int,
            total: Int,
            isFront: Boolean,
        ) {
            val multi = total > 1
            if (card.tier == CardTier.MUSIC && card.media != null) {
                if (isFront) {
                    showingMusic = true
                    activeMediaCtrl = card.media
                }
                applyArtStyle(slot, isMusic = true)
                setVisIfChanged(slot.liveDot, View.GONE)
                if (slot.title.text?.toString() != card.title) slot.title.text = card.title
                if (slot.sub.text?.toString() != card.subtitle) slot.sub.text = card.subtitle
                setVisIfChanged(slot.sub, if (card.subtitle.isEmpty()) View.GONE else View.VISIBLE)
                bindMusicArtwork(slot.art, card.media, updateAccent = isFront)
                updateMusicArtRotation(slot, card)
                setVisIfChanged(slot.playBtn, View.VISIBLE)
                bindPlayPauseIcon(slot.playBtn, slot.playPauseVector, card.playing)
                setVisIfChanged(slot.badge, View.GONE)
            } else {
                if (isFront) {
                    showingMusic = false
                    activeMediaCtrl = null
                }
                applyArtStyle(slot, isMusic = false)
                updateMusicArtRotation(slot, card)
                setVisIfChanged(slot.liveDot, if (card.tier == CardTier.LIVE) View.VISIBLE else View.GONE)
                if (slot.title.text?.toString() != card.title) slot.title.text = card.title
                if (slot.sub.text?.toString() != card.subtitle) slot.sub.text = card.subtitle
                setVisIfChanged(slot.sub, if (card.subtitle.isEmpty()) View.GONE else View.VISIBLE)
                val live = card.live
                val notif = card.notif
                val customDrw = card.customIcon
                when {
                    customDrw != null -> {
                        slot.art.setPadding(0, 0, 0, 0)
                        slot.art.background = null
                        slot.art.setImageDrawable(customDrw)
                        slot.art.visibility = View.VISIBLE
                        if (isFront && card.accentColor != 0) capsule?.setAccentColor(card.accentColor)
                    }
                    live != null -> bindLiveIcon(slot.art, live, updateAccent = isFront)
                    notif != null -> bindNotificationIcon(slot.art, notif, updateAccent = isFront)
                    else -> setAppIcon(slot.art, card.pkg, updateAccent = isFront)
                }
                setVisIfChanged(slot.playBtn, View.GONE)
                if (multi) {
                    val bText = "${cardIndex + 1}/$total"
                    if (slot.badge.text?.toString() != bText) slot.badge.text = bText
                    setVisIfChanged(slot.badge, View.VISIBLE)
                } else {
                    setVisIfChanged(slot.badge, View.GONE)
                }
            }
        }

        private fun renderFrontCardOnly() {
            if (cards.isEmpty()) return
            if (activeCardIndex >= cards.size) activeCardIndex = 0
            val card = cards[activeCardIndex]
            val multi = cards.size > 1
            setVisIfChanged(backCapsule, if (multi) View.VISIBLE else View.GONE)
            renderPageDots(cards.size, activeCardIndex)
            frontSlot?.let { slot ->
                bindCardToSlot(slot, card, activeCardIndex, cards.size, isFront = true)
            }
        }

        private fun renderCurrentCard() {
            if (cards.isEmpty()) return
            renderFrontCardOnly()
            if (cards.size > 1) {
                ensureBackPreviewCard(activeCardIndex + 1)
            } else {
                backPreviewIndex = -1
                backPreviewSig = ""
            }
        }

        private fun logStateIfChanged(isLocked: Boolean, liveCount: Int, normalCount: Int, hasMedia: Boolean) {
            val cur = "st=${LockIslandHook.statusBarState} locked=$isLocked ov=${isShadeOverlayOpen()} " +
                "mk=${Island.isInMusicKeyguardMode()} root=${root?.visibility} stack=${stack.visibility} " +
                "weHid=$weHidStack clkSup=$lastClockSuppressed noFpAvoid=${cachedCfg.disableFingerprintAvoidance} " +
                "m=$hasMedia live=$liveCount norm=$normalCount idx=$activeCardIndex/${cards.size} exp=$expanded"
            if (cur != lastDiagState) {
                lastDiagState = cur
                LockIslandHook.diag("gate: $cur")
            }
        }

        private fun tick() {
            val cfg = Config.read()
            cachedCfg = cfg
            Island.globalCfg = cfg
            if (lastDisableFpAvoid != null && lastDisableFpAvoid != cfg.disableFingerprintAvoidance) {
                Island.triggerAreaRefreshForFingerprintToggle()
            }
            lastDisableFpAvoid = cfg.disableFingerprintAvoidance

            val baseLocked = isKeyguardBaseLocked()
            if (!cfg.enabled || !baseLocked) {
                exitIslandImmediate()
                logStateIfChanged(baseLocked, 0, 0, false)
                return
            }

            val inMusicKeyguard = Island.isInMusicKeyguardMode()
            val r = ensureRoot() ?: return
            val host = r.parent as? ViewGroup
            if (host != null) syncCapsuleToShortcuts(host)

            val notifs = collectNotifs()
            val dynamicLives = collectDynamicLiveItems()
            val m = if (cfg.musicPriority) activeMedia() else null
            val playing = m?.playbackState?.state == PlaybackState.STATE_PLAYING
            val hasMedia = m != null && (playing || m.metadata != null)
            val priv = hideContent()

            val allCards = buildPriorityCards(notifs, dynamicLives, m, hasMedia, playing, priv)

            // 同步已打开的沉浸实况大卡（实时刷新数值/声波/速率；若对应实况已结束则自动优雅收回）
            val openLiveId = activeLiveCardId
            val lwp = liveWindowPanel
            if (openLiveId != null && lwp != null && lwp.isOpen) {
                val updatedLive = allCards.firstOrNull { it.id == openLiveId }
                if (updatedLive == null || !cfg.liveWindowEnabled || inMusicKeyguard) {
                    closeLiveWindow()
                } else {
                    lwp.bind(toLiveCardModel(updatedLive))
                }
            }

            // 检测新通知到达，触发轻量 Q 弹到达动效
            val curNotifKeys = notifs.map { it.sbn.key }.toSet()
            val hasBrandNewNotif = lastKnownNotifKeys.isNotEmpty() && curNotifKeys.any { it !in lastKnownNotifKeys }
            lastKnownNotifKeys = curNotifKeys
            refreshBracketVisibility()

            // 音乐锁屏下：强制通知栈停留在 NUMBER(2) 折叠态，底部锁屏岛取代原厂卡片与「● N 个通知」，仅展示非音乐通知
            if (inMusicKeyguard) {
                if (!expanded && !expandAfterMusicKeyguardExit) {
                    Island.collapseStackForMusicKeyguard()
                }
                val nonMusicCards = allCards.filter { it.tier != CardTier.MUSIC }
                cards = nonMusicCards
                shouldHideStack = false
                restoreStackIfWeHid()
                lastClockSuppressed = false
                val liveCount = nonMusicCards.count { it.tier == CardTier.LIVE }
                val normalCount = nonMusicCards.count { it.tier == CardTier.NORMAL }
                if (nonMusicCards.isEmpty() || expanded) {
                    if (!animatingCapsule) {
                        r.visibility = View.GONE
                        capsuleHost?.visibility = View.GONE
                    }
                    logStateIfChanged(true, liveCount, normalCount, hasMedia)
                    return
                }
                activeCardIndex = pinnedCardId?.let { pid ->
                    nonMusicCards.indexOfFirst { it.id == pid }.takeIf { it >= 0 }
                } ?: 0
                if (pinnedCardId != null && nonMusicCards.none { it.id == pinnedCardId }) {
                    pinnedCardId = null
                }
                r.visibility = View.VISIBLE
                capsuleHost?.visibility = View.VISIBLE
                refreshDeckGlassBlur()
                if (!swipingCard && !animatingDeckSwitch) {
                    backSlot?.root?.let { bc ->
                        if (bc.alpha > 0.01f) bc.alpha = 0f
                    }
                }
                if (host != null && host.childCount > 0 && host.getChildAt(host.childCount - 1) !== r) {
                    r.bringToFront()
                }
                logStateIfChanged(true, liveCount, normalCount, hasMedia)

                val curCard = nonMusicCards[activeCardIndex]
                val nextCard = if (nonMusicCards.size > 1) nonMusicCards[(activeCardIndex + 1) % nonMusicCards.size] else null
                val sig = buildString {
                    append("mk|").append(activeCardIndex).append('/').append(nonMusicCards.size).append('|')
                    append(curCard.id).append('|').append(curCard.tier).append('|')
                    append(curCard.title).append('|').append(curCard.subtitle).append('|')
                    append(curCard.secret)
                    if (nextCard != null) {
                        append("|next:").append(nextCard.id).append('|').append(nextCard.title).append('|').append(nextCard.subtitle)
                    }
                }
                if (swipingCard || animatingDeckSwitch) return
                if (sig == lastSignature) return
                lastSignature = sig
                renderCurrentCard()
                return
            }

            cards = allCards
            if (allCards.isEmpty()) {
                exitIslandImmediate()
                logStateIfChanged(true, 0, 0, false)
                return
            }

            activeCardIndex = pinnedCardId?.let { pid ->
                allCards.indexOfFirst { it.id == pid }.takeIf { it >= 0 }
            } ?: 0
            if (pinnedCardId != null && allCards.none { it.id == pinnedCardId }) {
                pinnedCardId = null
            }

            val liveCount = allCards.count { it.tier == CardTier.LIVE }
            val normalCount = allCards.count { it.tier == CardTier.NORMAL }

            if (expanded) {
                shouldHideStack = false
                if (!animatingCapsule) {
                    r.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                }
                restoreStackIfWeHid()
                updateClockAvoidanceState(false, animate = true)
                logStateIfChanged(true, liveCount, normalCount, hasMedia)
                return
            }

            r.visibility = View.VISIBLE
            capsuleHost?.visibility = View.VISIBLE
            refreshDeckGlassBlur()
            if (!swipingCard && !animatingDeckSwitch) {
                backSlot?.root?.let { bc ->
                    if (Math.abs(bc.alpha - backRestContentAlpha) > 0.01f) bc.alpha = backRestContentAlpha
                }
            }
            if (host != null && host.childCount > 0 && host.getChildAt(host.childCount - 1) !== r) {
                r.bringToFront()
            }
            shouldHideStack = cfg.hideOriginal
            if (shouldHideStack) {
                if (!animatingCollapse && stack.visibility == View.VISIBLE) {
                    stack.visibility = View.INVISIBLE
                    weHidStack = true
                }
                updateClockAvoidanceState(true, animate = true)
            } else {
                restoreStackIfWeHid()
                updateClockAvoidanceState(false, animate = true)
            }
            logStateIfChanged(true, liveCount, normalCount, hasMedia)

            val curCard = allCards[activeCardIndex]
            val nextCard = if (allCards.size > 1) allCards[(activeCardIndex + 1) % allCards.size] else null
            val sig = buildString {
                append(activeCardIndex).append('/').append(allCards.size).append('|')
                append(curCard.id).append('|').append(curCard.tier).append('|')
                append(curCard.title).append('|').append(curCard.subtitle).append('|')
                append(curCard.playing).append('|').append(curCard.secret)
                if (nextCard != null) {
                    append("|next:").append(nextCard.id).append('|').append(nextCard.title).append('|')
                        .append(nextCard.subtitle).append('|').append(nextCard.playing)
                }
            }
            if (swipingCard || animatingDeckSwitch) return
            if (sig == lastSignature) return
            lastSignature = sig

            renderCurrentCard()
            if (hasBrandNewNotif) playNewNotificationPop()
        }

        private fun setAppIcon(iv: ImageView?, pkg: String, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null
            try {
                val drw = ctx.packageManager.getApplicationIcon(pkg)
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
            } catch (_: Throwable) {
                iv.visibility = View.GONE
            }
        }

        private fun appLabel(pkg: String): String = try {
            ctx.packageManager.getApplicationLabel(
                ctx.packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (_: Throwable) { pkg }

        private fun togglePlay() {
            val m = activeMediaCtrl ?: return
            try {
                if (m.playbackState?.state == PlaybackState.STATE_PLAYING) m.transportControls.pause()
                else m.transportControls.play()
                lastSignature = ""
                handler.postDelayed({ tick() }, 80)
            } catch (t: Throwable) { LockIslandHook.diag("media toggle failed: ${t.message}") }
        }
    }
}
