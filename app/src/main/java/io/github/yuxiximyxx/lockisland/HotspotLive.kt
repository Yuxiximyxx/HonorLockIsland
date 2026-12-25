package io.github.yuxiximyxx.lockisland

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.view.View
import java.io.File

/**
 * 纯 SystemUI 作用域个人热点实况支持：
 * - 检测热点是否开启（WifiManager.isWifiApEnabled / 热点通知）
 * - 采样 `/proc/net/dev` 热点网卡（ap0 / wlan1 / swlan0 / softap0 / rndis0）实时吞吐率、累计流量与共享时长
 * - 提供实时速率折线图 HotspotSparkView 与一键关闭热点
 */
data class HotspotUiState(
    val active: Boolean,
    val deviceCount: Int,
    val speedBps: Long,
    val totalBytes: Long,
    val durationSec: Long,
    val history: FloatArray,
    val detail: String,
)

object HotspotSupport {
    private val AP_IFACES = listOf("ap0", "wlan1", "wlan2", "swlan0", "softap0", "ap_br_wlan", "rndis0", "usb0")
    private val DEVICE_RE = Regex("""(\d+)\s*(?:台|个|device)""", RegexOption.IGNORE_CASE)
    private val BYTES_RE = Regex("""(\d+(?:\.\d+)?)\s*(TB|GB|MB|KB|B)\b""", RegexOption.IGNORE_CASE)

    private var startedAt = 0L
    private var baseBytes = -1L
    private var lastBytes = -1L
    private var lastSampleAt = 0L
    private var speedBps = 0L
    private var totalBytes = 0L
    private var peakBps = 64 * 1024L
    private val historyBuf = FloatArray(24)
    private var historyCount = 0

    fun isHotspotActive(ctx: Context, notifTitles: List<String> = emptyList()): Boolean {
        val byWifi = try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val m = wm.javaClass.getMethod("isWifiApEnabled")
                m.invoke(wm) as? Boolean ?: false
            } else false
        } catch (_: Throwable) {
            false
        }
        if (byWifi) return true
        return notifTitles.any {
            it.contains("个人热点") || it.contains("热点网络共享") || it.contains("移动网络共享")
        }
    }

    fun observe(ctx: Context, notifText: String = "", notifPresent: Boolean = false): HotspotUiState {
        val active = notifPresent || isHotspotActive(ctx, if (notifText.isNotBlank()) listOf(notifText) else emptyList())
        val now = System.currentTimeMillis()
        if (!active) {
            reset()
            return HotspotUiState(false, 0, 0L, 0L, 0L, FloatArray(0), "")
        }
        if (startedAt == 0L) startedAt = now

        val devCount = DEVICE_RE.find(notifText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val rawBytes = readProcNetDev()
        if (rawBytes >= 0L) {
            if (baseBytes < 0L) baseBytes = rawBytes
            if (lastBytes >= 0L && now > lastSampleAt) {
                val dt = (now - lastSampleAt).coerceAtLeast(200L)
                val delta = (rawBytes - lastBytes).coerceAtLeast(0L)
                speedBps = (delta * 1000L) / dt
                if (speedBps > peakBps) peakBps = speedBps
            }
            lastBytes = rawBytes
            lastSampleAt = now
            totalBytes = (rawBytes - baseBytes).coerceAtLeast(0L)
        } else {
            // 回落从通知文本解析已用流量
            parseBytes(notifText)?.let { if (it > totalBytes) totalBytes = it }
            speedBps = (speedBps * 7L) / 10L
        }

        // 更新历史采样点（归一化 0..1）
        val norm = (speedBps.toFloat() / peakBps.coerceAtLeast(32 * 1024L).toFloat()).coerceIn(0f, 1f)
        if (historyCount < historyBuf.size) {
            historyBuf[historyCount++] = norm
        } else {
            System.arraycopy(historyBuf, 1, historyBuf, 0, historyBuf.size - 1)
            historyBuf[historyBuf.size - 1] = norm
        }

        val durSec = ((now - startedAt) / 1000L).coerceAtLeast(0L)
        val devStr = if (devCount > 0) "已连接 $devCount 台设备" else "正在共享移动网络"
        val detail = "$devStr · ${formatSpeed(speedBps)}"
        return HotspotUiState(
            active = true,
            deviceCount = devCount,
            speedBps = speedBps,
            totalBytes = totalBytes,
            durationSec = durSec,
            history = historyBuf.copyOf(historyCount),
            detail = detail,
        )
    }

    fun disableHotspot(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                try {
                    val m = cm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
                    m.invoke(cm, 0) // TETHERING_WIFI = 0
                    reset()
                    return true
                } catch (_: Throwable) {}
            }
            val tmCls = Class.forName("android.net.TetheringManager")
            val tm = ctx.getSystemService(tmCls)
            if (tm != null) {
                val m = tmCls.getMethod("stopTethering", Int::class.javaPrimitiveType)
                m.invoke(tm, 0)
                reset()
                return true
            }
            false
        } catch (t: Throwable) {
            LockIslandHook.diag("hotspot: disable failed: ${t.message}")
            false
        }
    }

    fun openHotspotSettingsIntent(): Intent = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun reset() {
        startedAt = 0L
        baseBytes = -1L
        lastBytes = -1L
        lastSampleAt = 0L
        speedBps = 0L
        totalBytes = 0L
        peakBps = 64 * 1024L
        historyCount = 0
    }

    private fun readProcNetDev(): Long {
        return try {
            val lines = File("/proc/net/dev").readLines()
            var sum = -1L
            for (ln in lines) {
                val colon = ln.indexOf(':')
                if (colon <= 0) continue
                val iface = ln.substring(0, colon).trim()
                if (AP_IFACES.any { iface.startsWith(it) }) {
                    val cols = ln.substring(colon + 1).trim().split(Regex("\\s+"))
                    if (cols.size >= 9) {
                        val rx = cols[0].toLongOrNull() ?: 0L
                        val tx = cols[8].toLongOrNull() ?: 0L
                        sum = if (sum < 0L) (rx + tx) else (sum + rx + tx)
                    }
                }
            }
            sum
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun parseBytes(text: String): Long? {
        val m = BYTES_RE.find(text) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        return when (m.groupValues[2].uppercase()) {
            "TB" -> (v * 1024 * 1024 * 1024 * 1024).toLong()
            "GB" -> (v * 1024 * 1024 * 1024).toLong()
            "MB" -> (v * 1024 * 1024).toLong()
            "KB" -> (v * 1024).toLong()
            else -> v.toLong()
        }
    }

    fun formatSpeed(bps: Long): String = when {
        bps >= 1024L * 1024L -> String.format("%.1f MB/s", bps / (1024f * 1024f))
        bps >= 1024L -> String.format("%.0f KB/s", bps / 1024f)
        else -> "${bps.coerceAtLeast(0L)} B/s"
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024f * 1024f * 1024f))
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024f * 1024f))
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024f)
        else -> "${bytes.coerceAtLeast(0L)} B"
    }

    fun formatDuration(sec: Long): String {
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }
}

/** 热点实时速率曲线图 */
class HotspotSparkView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF2FD47B")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePath = Path()
    private val fillPath = Path()
    private var samples = FloatArray(0)

    fun setSamples(data: FloatArray) {
        samples = data
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0) {
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.argb(95, 47, 212, 123), Color.argb(0, 47, 212, 123)),
                null, Shader.TileMode.CLAMP,
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val n = samples.size
        if (n < 2) {
            val y = h * 0.78f
            canvas.drawLine(0f, y, w, y, linePaint)
            return
        }
        val pad = 3f * density
        val step = w / (n - 1).coerceAtLeast(1)
        linePath.reset()
        fillPath.reset()
        for (i in 0 until n) {
            val x = i * step
            val y = h - pad - samples[i].coerceIn(0f, 1f) * (h - pad * 2f)
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h)
        fillPath.close()
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}

/** 矢量个人热点图标 */
class HotspotGlyphDrawable(private val color: Int = Color.parseColor("#FF2FD47B")) : android.graphics.drawable.Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@HotspotGlyphDrawable.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@HotspotGlyphDrawable.color
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = Math.min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        paint.strokeWidth = s * 0.09f
        val r1 = s * 0.22f
        val r2 = s * 0.38f
        canvas.drawArc(RectF(cx - r1, cy - r1, cx + r1, cy + r1), 135f, 270f, false, paint)
        canvas.drawArc(RectF(cx - r2, cy - r2, cx + r2, cy + r2), 145f, 250f, false, paint)
        canvas.drawCircle(cx, cy + s * 0.04f, s * 0.08f, dotPaint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; dotPaint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; dotPaint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
