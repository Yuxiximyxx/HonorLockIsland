package io.github.yuxiximyxx.lockisland

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 维护与诊断工具（一键重启 SystemUI + 一键导出分享诊断日志快照）：
 * - SystemUI 侧注册 ACTION_RESTART_SYSTEMUI 广播接收器，触发时自我温和退出让系统拉起刷新作用域；
 *   若模块尚未载入，则设置页回退使用 su -c "pkill -f com.android.systemui"。
 * - 导出日志把 Download/lockisland_probe.log 与当前配置快照汇总写入 Download/HonorLockIsland/，并返回可分享 Uri。
 */
data class LogExportResult(
    val ok: Boolean,
    val fileName: String,
    val uri: Uri?,
    val message: String,
)

object MaintenanceTools {
    const val ACTION_RESTART_SYSTEMUI = "io.github.yuxiximyxx.lockisland.action.RESTART_SYSTEMUI"
    private val PROBE_LOG = File("/sdcard/Download/lockisland_probe.log")

    fun requestRestartSystemUi(ctx: Context): String {
        return try {
            // 先发广播通知已注入的 SystemUI 自我重启（无需 Root）
            val intent = Intent(ACTION_RESTART_SYSTEMUI).setPackage("com.android.systemui")
            ctx.sendBroadcast(intent)
            // 同时尝试 Root 兜底（防止模块首次启用尚未进入 SystemUI）
            Thread {
                try {
                    Thread.sleep(350L)
                    Runtime.getRuntime().exec(arrayOf("su", "-c", "killall com.android.systemui || pkill -f com.android.systemui"))
                } catch (_: Throwable) {}
            }.start()
            "已发送重启指令，系统界面稍候自动恢复"
        } catch (t: Throwable) {
            "重启触发失败：${t.message}"
        }
    }

    fun exportDiagnosticLog(ctx: Context): LogExportResult {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "lockisland_diag_$ts.log"
        val cfg = Config.read()
        val body = buildString {
            appendLine("=== HonorLockIsland Diagnostic Snapshot ===")
            appendLine("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("config: $cfg")
            appendLine()
            appendLine("--- lockisland_probe.log (tail) ---")
            val logText = try {
                if (PROBE_LOG.exists() && PROBE_LOG.canRead()) {
                    val all = PROBE_LOG.readLines()
                    all.takeLast(600).joinToString("\n")
                } else {
                    "(probe log not found or unreadable at ${PROBE_LOG.absolutePath})"
                }
            } catch (t: Throwable) {
                "(failed to read probe log: ${t.message})"
            }
            appendLine(logText)
        }

        // 优先通过 MediaStore 写入 Download/HonorLockIsland/，以便直接获得可分享 Content Uri
        try {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Config.REL_DIR)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = resolver.insert(collection, values)
            if (uri != null) {
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(body.toByteArray(Charsets.UTF_8))
                }
                return LogExportResult(true, name, uri, "已保存到 ${Config.REL_DIR}/$name")
            }
        } catch (_: Throwable) {}

        // 回落直接文件写入
        return try {
            Config.BASE_DIR.mkdirs()
            val out = File(Config.BASE_DIR, name)
            out.writeText(body, Charsets.UTF_8)
            LogExportResult(true, name, null, "已保存到 ${out.absolutePath}")
        } catch (t: Throwable) {
            LogExportResult(false, name, null, "导出失败：${t.message}")
        }
    }
}

class LogBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String = "text/plain"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
