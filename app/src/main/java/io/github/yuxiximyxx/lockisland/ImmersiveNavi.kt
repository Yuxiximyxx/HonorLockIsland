package io.github.yuxiximyxx.lockisland

import android.app.Activity
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 高德 / 百度锁屏沉浸导航支持（默认关闭，需用户在设置页开启「锁屏沉浸导航」且在 LSPosed 勾选高德/百度）：
 * - 复用 OPPO livealert.immersive.card Messenger 协议（msg 11 bind -> msg 21 SurfacePackage）
 * - 高德：com.autonavi.minimap.immersenavi.AMapImmerseNaviService
 * - 百度：com.baidu.baidumaps.oem.mapshare.MapShareService（放行 u() 检查并通过桥接广播返回 Binder）
 * - 所有 Hook 严格做防御性 try-catch，开关关闭时零侵入
 */
object ImmersiveNaviAppHooks {
    const val PKG_AMAP = "com.autonavi.minimap"
    const val PKG_BAIDU = "com.baidu.BaiduMap"
    const val AMAP_SERVICE = "com.autonavi.minimap.immersenavi.AMapImmerseNaviService"
    const val BAIDU_SERVICE = "com.baidu.baidumaps.oem.mapshare.MapShareService"
    const val ACTION_BAIDU_BRIDGE = "io.github.yuxiximyxx.lockisland.action.BAIDU_NAVI_BRIDGE"
    const val ACTION_BAIDU_BRIDGE_STOP = "io.github.yuxiximyxx.lockisland.action.BAIDU_NAVI_BRIDGE_STOP"

    @Volatile private var baiduBridgeRegistered = false

    fun hook(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cfg = Config.read()
        if (!cfg.enabled || !cfg.immersiveNaviEnabled) {
            LockIslandHook.diag("navi: skipped in ${lpparam.packageName} (immersiveNaviEnabled=false)")
            return
        }
        when (lpparam.packageName) {
            PKG_AMAP -> hookAmap(lpparam)
            PKG_BAIDU -> hookBaidu(lpparam)
        }
    }

    private fun hookAmap(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val svcCls = XposedHelpers.findClass(AMAP_SERVICE, lpparam.classLoader)
            XposedBridge.hookAllMethods(svcCls, "onBind", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    LockIslandHook.diag("amap: AMapImmerseNaviService.onBind called")
                }
            })
            hookSurfaceCornerRadius(lpparam.classLoader, "amap")
            LockIslandHook.diag("amap: hooks installed")
        } catch (t: Throwable) {
            LockIslandHook.diag("amap: hook skipped: ${t.message}")
        }
    }

    private fun hookBaidu(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val svcCls = XposedHelpers.findClass(BAIDU_SERVICE, lpparam.classLoader)
            // 放行 OPPO OEM 机型检查
            try {
                XposedBridge.hookAllMethods(svcCls, "u", object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Config.read().immersiveNaviEnabled) {
                            p.result = true
                        }
                    }
                })
            } catch (_: Throwable) {}

            XposedBridge.hookAllMethods(svcCls, "onBind", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val svc = p.thisObject as? Service ?: return
                    registerBaiduBridgeIfNeeded(svc.applicationContext, svcCls)
                }
            })
            hookSurfaceCornerRadius(lpparam.classLoader, "baidu")
            LockIslandHook.diag("baidu: hooks installed")
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: hook skipped: ${t.message}")
        }
    }

    private fun registerBaiduBridgeIfNeeded(appCtx: Context, svcCls: Class<*>) {
        if (baiduBridgeRegistered) return
        baiduBridgeRegistered = true
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    if (intent?.action != ACTION_BAIDU_BRIDGE) return
                    val replyMessenger = intent.getParcelableExtra("reply", Messenger::class.java) ?: return
                    try {
                        val svc = svcCls.getConstructor().newInstance() as Service
                        val bindIntent = Intent("livealert.immersive.card")
                        val binder = svc.onBind(bindIntent)
                        val msg = Message.obtain(null, 21).apply {
                            data = Bundle().apply { putBinder("binder", binder) }
                        }
                        replyMessenger.send(msg)
                    } catch (t: Throwable) {
                        LockIslandHook.diag("baidu: bridge reply failed: ${t.message}")
                    }
                }
            }
            appCtx.registerReceiver(receiver, IntentFilter(ACTION_BAIDU_BRIDGE), Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: bridge register failed: ${t.message}")
        }
    }

    private fun hookSurfaceCornerRadius(cl: ClassLoader, tag: String) {
        try {
            val hostCls = XposedHelpers.findClass("android.view.SurfaceControlViewHost", cl)
            XposedBridge.hookAllMethods(hostCls, "getSurfacePackage", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val pkg = p.result as? SurfaceControlViewHost.SurfacePackage ?: return
                    val sc = try {
                        XposedHelpers.callMethod(pkg, "getSurfaceControl") as? SurfaceControl
                    } catch (_: Throwable) { null } ?: return
                    if (sc.isValid) {
                        try {
                            val tx = SurfaceControl.Transaction()
                            XposedHelpers.callMethod(tx, "setCornerRadius", sc, 44f)
                            tx.apply()
                        } catch (_: Throwable) {}
                    }
                }
            })
        } catch (t: Throwable) {
            LockIslandHook.diag("$tag: corner hook skipped: ${t.message}")
        }
    }
}

/**
 * SystemUI 侧沉浸导航 SurfaceView 宿主：
 * 当用户在沉浸实况窗打开高德/百度导航卡且开启「锁屏沉浸导航」时，绑定服务并把远端 SurfacePackage 挂入地图槽。
 */
class ImmersiveNaviHost(private val ctx: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var boundPkg: String? = null
    private var serviceMessenger: Messenger? = null
    private var currentSurfaceView: SurfaceView? = null
    private var currentPkg: SurfaceControlViewHost.SurfacePackage? = null
    private var currentContainer: FrameLayout? = null
    private var bound = false

    private val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what == 21) {
                val sp = try {
                    msg.data.getParcelable("SurfacePackage", SurfaceControlViewHost.SurfacePackage::class.java)
                } catch (_: Throwable) { null }
                if (sp != null) {
                    attachSurfacePackage(sp)
                }
            }
        }
    })

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            serviceMessenger = Messenger(service)
            sendBindSurfaceRequest()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            bound = false
        }
    }

    fun attachTo(pkg: String, container: FrameLayout) {
        if (pkg != ImmersiveNaviAppHooks.PKG_AMAP && pkg != ImmersiveNaviAppHooks.PKG_BAIDU) return
        if (boundPkg == pkg && currentContainer === container && currentSurfaceView != null) return
        detach()
        boundPkg = pkg
        currentContainer = container

        val sv = SurfaceView(ctx).apply {
            setZOrderOnTop(false)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    currentPkg?.let { attachSurfacePackage(it) } ?: sendBindSurfaceRequest()
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            })
        }
        currentSurfaceView = sv
        container.removeAllViews()
        container.addView(sv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        try {
            val svcClass = if (pkg == ImmersiveNaviAppHooks.PKG_AMAP) ImmersiveNaviAppHooks.AMAP_SERVICE
            else ImmersiveNaviAppHooks.BAIDU_SERVICE
            val intent = Intent("livealert.immersive.card").apply {
                component = ComponentName(pkg, svcClass)
            }
            bound = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            LockIslandHook.diag("naviHost: bindService pkg=$pkg ok=$bound")
        } catch (t: Throwable) {
            LockIslandHook.diag("naviHost: bind failed pkg=$pkg err=${t.message}")
        }
    }

    private fun sendBindSurfaceRequest() {
        val m = serviceMessenger ?: return
        val sv = currentSurfaceView ?: return
        val token = sv.hostToken ?: return
        try {
            val msg = Message.obtain(null, 11).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putBinder("hostToken", token)
                    putInt("width", sv.width.coerceAtLeast(600))
                    putInt("height", sv.height.coerceAtLeast(360))
                }
            }
            m.send(msg)
        } catch (t: Throwable) {
            LockIslandHook.diag("naviHost: send msg 11 failed: ${t.message}")
        }
    }

    private fun attachSurfacePackage(sp: SurfaceControlViewHost.SurfacePackage) {
        currentPkg = sp
        val sv = currentSurfaceView ?: return
        val container = currentContainer ?: return
        mainHandler.post {
            try {
                sv.setChildSurfacePackage(sp)
                container.visibility = View.VISIBLE
                LockIslandHook.diag("naviHost: SurfacePackage attached pkg=$boundPkg")
            } catch (t: Throwable) {
                LockIslandHook.diag("naviHost: setChildSurfacePackage failed: ${t.message}")
            }
        }
    }

    fun detach() {
        if (bound) {
            try { ctx.unbindService(conn) } catch (_: Throwable) {}
            bound = false
        }
        try { currentPkg?.release() } catch (_: Throwable) {}
        currentPkg = null
        serviceMessenger = null
        currentContainer?.let { c ->
            c.removeAllViews()
            c.visibility = View.GONE
        }
        currentSurfaceView = null
        currentContainer = null
        boundPkg = null
    }
}

/** 透明解锁拉起中转页（供锁屏实况大卡安全请求解锁后跳转对应应用或系统设置） */
class UnlockLaunchActivity : Activity() {
    companion object {
        const val EXTRA_TARGET_INTENT = "target_intent"

        fun createLaunchIntent(ctx: Context, target: Intent): Intent =
            Intent(ctx, UnlockLaunchActivity::class.java).apply {
                putExtra(EXTRA_TARGET_INTENT, target)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent?.getParcelableExtra(EXTRA_TARGET_INTENT, Intent::class.java)
        if (target == null) {
            finish()
            return
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    try {
                        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(target)
                    } catch (_: Throwable) {}
                    finish()
                }

                override fun onDismissCancelled() { finish() }
                override fun onDismissError() { finish() }
            })
        } else {
            try {
                target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(target)
            } catch (_: Throwable) {}
            finish()
        }
    }
}
