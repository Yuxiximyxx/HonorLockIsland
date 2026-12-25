package io.github.yuxiximyxx.lockisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 外部实况通道（纯 Kotlin 实现，替代参考包中的 Rust feed 读取）：
 * - 支持通过广播 `io.github.yuxiximyxx.lockisland.action.PUSH` / `STOP` 或写入
 *   `/sdcard/Download/HonorLockIsland/feed.json` 推送自定义实况。
 */
data class ExternalLiveFeedItem(
    val id: String,
    val pkg: String,
    val kind: String, // delivery / nav / music / timer / generic
    val title: String,
    val subtitle: String,
    val badge: String,
    val accentColor: Int,
    val progress: Float, // 0..1, <0 表示无进度条
    val steps: List<String>,
    val activeStep: Int,
    val expiresAt: Long,
    val updatedAt: Long,
)

object LiveFeed {
    const val ACTION_PUSH = "io.github.yuxiximyxx.lockisland.action.PUSH"
    const val ACTION_STOP = "io.github.yuxiximyxx.lockisland.action.STOP"

    val BASE_DIR: File get() = Config.BASE_DIR
    val FEED_FILE: File get() = File(BASE_DIR, "feed.json")

    private var cachedMtime = -1L
    private var cachedItem: ExternalLiveFeedItem? = null

    fun parseColor(raw: String?, fallback: Int = Color.parseColor("#FF6A00")): Int {
        if (raw.isNullOrBlank()) return fallback
        return try {
            Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun strList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    fun parse(jsonText: String): ExternalLiveFeedItem? {
        if (jsonText.isBlank()) return null
        return try {
            val o = JSONObject(jsonText)
            if (o.optBoolean("stopped", false)) return null
            val title = o.optString("title", "").trim()
            if (title.isEmpty()) return null
            val now = System.currentTimeMillis()
            val expiresAt = o.optLong("expiresAt", now + 30 * 60_000L)
            if (expiresAt > 0L && now > expiresAt) return null
            ExternalLiveFeedItem(
                id = o.optString("id", "external:feed").ifBlank { "external:feed" },
                pkg = o.optString("pkg", "io.github.yuxiximyxx.lockisland"),
                kind = o.optString("kind", "generic").lowercase(),
                title = title,
                subtitle = o.optString("subtitle", "").trim(),
                badge = o.optString("badge", "").trim(),
                accentColor = parseColor(o.optString("accentColor", "")),
                progress = o.optDouble("progress", -1.0).toFloat(),
                steps = strList(o.optJSONArray("steps")),
                activeStep = o.optInt("activeStep", 0).coerceAtLeast(0),
                expiresAt = expiresAt,
                updatedAt = o.optLong("updatedAt", now),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun readActive(nowMs: Long = System.currentTimeMillis()): ExternalLiveFeedItem? {
        val f = FEED_FILE
        if (!f.exists() || !f.isFile) {
            cachedMtime = -1L
            cachedItem = null
            return null
        }
        val mt = f.lastModified()
        if (mt == cachedMtime) {
            val c = cachedItem
            if (c != null && c.expiresAt > 0L && nowMs > c.expiresAt) {
                cachedItem = null
                return null
            }
            return c
        }
        cachedMtime = mt
        val parsed = try {
            parse(f.readText())
        } catch (_: Throwable) {
            null
        }
        cachedItem = parsed
        return parsed
    }

    fun writeFromIntent(intent: Intent) {
        try {
            BASE_DIR.mkdirs()
            if (intent.action == ACTION_STOP) {
                FEED_FILE.writeText(JSONObject().put("stopped", true).toString())
                return
            }
            val now = System.currentTimeMillis()
            val ttlSec = intent.getLongExtra("ttlSec", 1800L).coerceIn(10L, 12 * 3600L)
            val o = JSONObject().apply {
                put("id", intent.getStringExtra("id") ?: "external:feed")
                put("pkg", intent.getStringExtra("pkg") ?: "io.github.yuxiximyxx.lockisland")
                put("kind", intent.getStringExtra("kind") ?: "generic")
                put("title", intent.getStringExtra("title") ?: "")
                put("subtitle", intent.getStringExtra("subtitle") ?: "")
                put("badge", intent.getStringExtra("badge") ?: "")
                put("accentColor", intent.getStringExtra("accentColor") ?: "#FF6A00")
                put("progress", intent.getFloatExtra("progress", -1f).toDouble())
                put("activeStep", intent.getIntExtra("activeStep", 0))
                put("updatedAt", now)
                put("expiresAt", now + ttlSec * 1000L)
                val stepsArr = intent.getStringArrayListExtra("steps")
                    ?: intent.getStringExtra("steps")?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }
                if (!stepsArr.isNullOrEmpty()) {
                    put("steps", JSONArray(stepsArr))
                }
            }
            FEED_FILE.writeText(o.toString())
        } catch (_: Throwable) {}
    }
}

class LiveFeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (intent.action == LiveFeed.ACTION_PUSH || intent.action == LiveFeed.ACTION_STOP) {
            LiveFeed.writeFromIntent(intent)
        }
    }
}

/**
 * 纯 Kotlin 导航文案解析器（替代参考包 libhonorlive_core.so 中的 nativeLooksLikeNavTexts / nativeNavParse）。
 * 从高德/百度/腾讯地图等导航通知文本中提取转向方向、距离、道路名、剩余里程与预计到达时间。
 */
data class NavCollapsedInfo(
    val maneuver: Int, // 0=直行 1=左转 2=右转 3=左前 4=右前 5=掉头 6=到达
    val distance: String,
    val roadName: String,
    val eta: String,
    val remaining: String,
)

object NavTextParser {
    const val MANEUVER_STRAIGHT = 0
    const val MANEUVER_LEFT = 1
    const val MANEUVER_RIGHT = 2
    const val MANEUVER_SLIGHT_LEFT = 3
    const val MANEUVER_SLIGHT_RIGHT = 4
    const val MANEUVER_UTURN = 5
    const val MANEUVER_ARRIVE = 6

    private val NAV_PACKAGES = setOf(
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.tencent.map",
        "com.hihonor.maps",
    )

    private val DIST_RE = Regex("""(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)\b""", RegexOption.IGNORE_CASE)
    private val ETA_RE = Regex("""(?:预计\s*)?(\d{1,2}[:：]\d{2})\s*到达|剩余\s*([0-9一二三四五六七八九十]+(?:小时|分|分钟)[^，,·|]*)""")
    private val ROAD_RE = Regex("""(?:进入|沿|前往|驶入|靠[左右]进入)\s*([\u4e00-\u9fa5A-Za-z0-9\-·（）()]{2,20})""")
    private val NAV_HINT_RE = Regex("""(左转|右转|直行|掉头|环岛|高架|出口|前方\d|进入|预计.*到达|剩余.*公里|剩余.*分钟|导航中)""")

    fun isNavPackage(pkg: String): Boolean = pkg in NAV_PACKAGES

    fun looksLikeNavTexts(pkg: String, texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val joined = texts.joinToString(" ")
        if (isNavPackage(pkg)) {
            return DIST_RE.containsMatchIn(joined) || NAV_HINT_RE.containsMatchIn(joined)
        }
        return DIST_RE.containsMatchIn(joined) && NAV_HINT_RE.containsMatchIn(joined)
    }

    fun parse(title: String, subtitle: String): NavCollapsedInfo {
        val full = "$title $subtitle".trim()
        val maneuver = when {
            full.contains("到达") || full.contains("终点") -> MANEUVER_ARRIVE
            full.contains("掉头") -> MANEUVER_UTURN
            full.contains("左前方") || full.contains("靠左") || full.contains("向左前方") -> MANEUVER_SLIGHT_LEFT
            full.contains("右前方") || full.contains("靠右") || full.contains("向右前方") -> MANEUVER_SLIGHT_RIGHT
            full.contains("左转") || full.contains("向左") -> MANEUVER_LEFT
            full.contains("右转") || full.contains("向右") -> MANEUVER_RIGHT
            else -> MANEUVER_STRAIGHT
        }
        val distMatch = DIST_RE.find(title) ?: DIST_RE.find(subtitle)
        val distance = distMatch?.let { m ->
            val num = m.groupValues[1]
            val unit = when (m.groupValues[2].lowercase()) {
                "km", "千米" -> "公里"
                "m" -> "米"
                else -> m.groupValues[2]
            }
            "$num$unit"
        } ?: ""

        val roadMatch = ROAD_RE.find(full)
        val roadName = roadMatch?.groupValues?.getOrNull(1)?.trim().orEmpty().ifEmpty {
            title.replace(DIST_RE, "").replace(Regex("""^[前方距后约\s]+"""), "").trim()
        }

        val etaMatch = ETA_RE.find(full)
        val eta = when {
            etaMatch == null -> ""
            etaMatch.groupValues[1].isNotEmpty() -> "预计 ${etaMatch.groupValues[1]} 到达"
            etaMatch.groupValues[2].isNotEmpty() -> "剩余 ${etaMatch.groupValues[2].trim()}"
            else -> ""
        }

        val allDists = DIST_RE.findAll(subtitle).map { it.value }.toList()
        val remaining = if (allDists.size >= 2) allDists.last() else allDists.firstOrNull().orEmpty()

        return NavCollapsedInfo(
            maneuver = maneuver,
            distance = distance,
            roadName = roadName.ifEmpty { title },
            eta = eta,
            remaining = remaining,
        )
    }
}
