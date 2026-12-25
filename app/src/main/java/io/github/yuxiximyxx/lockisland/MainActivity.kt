package io.github.yuxiximyxx.lockisland

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

private fun writeStamp(context: Context, cfg: Config.Cfg) {
    val payload = Config.format(cfg, System.currentTimeMillis()).toByteArray()
    try {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, Config.STAMP_NAME)
            put(MediaStore.Downloads.RELATIVE_PATH, Config.REL_DIR)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        var uri: Uri? = null
        resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
            arrayOf(Config.STAMP_NAME, Config.REL_DIR + "/"), null,
        )?.use { c ->
            if (c.moveToFirst()) {
                uri = Uri.withAppendedPath(collection, c.getLong(0).toString())
            }
        }
        if (uri == null) uri = resolver.insert(collection, values)
        if (uri != null) {
            resolver.openOutputStream(uri, "wt")?.use { out -> out.write(payload) }
            return
        }
    } catch (_: Throwable) {}
    try {
        Config.BASE_DIR.mkdirs()
        Config.STAMP_FILE.writeBytes(payload)
    } catch (_: Throwable) {}
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", true)) }
    var hideOriginal by remember { mutableStateOf(prefs.getBoolean("hideOriginal", true)) }
    var musicPriority by remember { mutableStateOf(prefs.getBoolean("musicPriority", true)) }
    var disableFingerprintAvoidance by remember {
        mutableStateOf(prefs.getBoolean("disableFingerprintAvoidance", true))
    }
    var liveWindowEnabled by remember { mutableStateOf(prefs.getBoolean("liveWindowEnabled", true)) }
    var immersiveNaviEnabled by remember { mutableStateOf(prefs.getBoolean("immersiveNaviEnabled", false)) }
    var bracketStyle by remember { mutableIntStateOf(prefs.getInt("bracketStyle", Config.BRACKET_NONE)) }
    var exporting by remember { mutableStateOf(false) }

    fun save() {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("hideOriginal", hideOriginal)
            .putBoolean("musicPriority", musicPriority)
            .putBoolean("disableFingerprintAvoidance", disableFingerprintAvoidance)
            .putBoolean("liveWindowEnabled", liveWindowEnabled)
            .putBoolean("immersiveNaviEnabled", immersiveNaviEnabled)
            .putInt("bracketStyle", bracketStyle)
            .apply()
        writeStamp(
            context,
            Config.Cfg(
                enabled = enabled,
                hideOriginal = hideOriginal,
                musicPriority = musicPriority,
                shortcuts = false,
                disableFingerprintAvoidance = disableFingerprintAvoidance,
                liveWindowEnabled = liveWindowEnabled,
                bracketStyle = bracketStyle,
                immersiveNaviEnabled = immersiveNaviEnabled,
            ),
        )
    }

    val bracketLabels = listOf("关闭", "双侧弧框", "四角短框")

    Scaffold(topBar = { SmallTopAppBar(title = "荣耀锁屏岛") }) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(Modifier.height(10.dp))
            HeroPreviewCard(enabled = enabled, liveWindowEnabled = liveWindowEnabled)

            Spacer(Modifier.height(14.dp))
            SmallTitle("锁屏岛")
            Card {
                SuperSwitch(
                    title = "启用锁屏岛",
                    summary = "通知收纳到底部胶囊，左右滑动切换，支持黑胶旋转与双向液态展开动画",
                    checked = enabled,
                    onCheckedChange = { enabled = it; save() },
                )
                SuperSwitch(
                    title = "隐藏原锁屏通知列表",
                    summary = "收起态仅显示锁屏岛，点按或上拉流畅展开原厂通知栈",
                    checked = hideOriginal,
                    onCheckedChange = { hideOriginal = it; save() },
                )
                SuperSwitch(
                    title = "音乐优先占岛",
                    summary = "优先级：音乐 > 实况 > 普通通知；点按封面直达荣耀音乐锁屏",
                    checked = musicPriority,
                    onCheckedChange = { musicPriority = it; save() },
                )
                SuperSwitch(
                    title = "关闭锁屏指纹避让",
                    summary = "解除锁屏通知、时钟与主题编辑器的指纹避让，不影响屏下指纹解锁",
                    checked = disableFingerprintAvoidance,
                    onCheckedChange = { disableFingerprintAvoidance = it; save() },
                )
            }

            Spacer(Modifier.height(14.dp))
            SmallTitle("沉浸实况窗与外观")
            Card {
                SuperSwitch(
                    title = "锁屏沉浸实况窗",
                    summary = "点按实况/音乐胶囊水滴展开为居中大卡：支持外卖配送、手电筒调光、热点速率、免打扰、时钟、录音波形与外部实况通道",
                    checked = liveWindowEnabled,
                    onCheckedChange = { liveWindowEnabled = it; save() },
                )
                SuperSwitch(
                    title = "锁屏沉浸导航（高德 / 百度）",
                    summary = "需在 LSPosed 勾选高德地图或百度地图；默认关闭，按需开启以投屏锁屏导航地图",
                    checked = immersiveNaviEnabled,
                    onCheckedChange = { immersiveNaviEnabled = it; save() },
                )
                BasicComponent(
                    title = "胶囊边角装饰框",
                    summary = "当前：${bracketLabels.getOrElse(bracketStyle) { "关闭" }}（点按循环切换）",
                    onClick = {
                        bracketStyle = (bracketStyle + 1) % 3
                        save()
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
            SmallTitle("维护与诊断")
            Card {
                BasicComponent(
                    title = "重启系统界面",
                    summary = "直接重启 SystemUI 刷新模块作用域，无需软重启（模块未载入时请手动强停系统界面）",
                    onClick = {
                        val msg = MaintenanceTools.requestRestartSystemUi(context)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    },
                )
                BasicComponent(
                    title = if (exporting) "正在导出诊断日志…" else "导出并分享诊断日志",
                    summary = "将 Download/lockisland_probe.log 与配置快照保存到 Download/HonorLockIsland",
                    onClick = {
                        if (exporting) return@BasicComponent
                        exporting = true
                        Thread {
                            val res = MaintenanceTools.exportDiagnosticLog(context)
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                exporting = false
                                Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
                                if (res.ok && res.uri != null) {
                                    try {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_STREAM, res.uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "分享诊断日志"))
                                    } catch (_: Throwable) {}
                                }
                            }
                        }.start()
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
            SmallTitle("关于")
            Card {
                Column(Modifier.padding(16.dp)) {
                    Text("荣耀锁屏岛 v${BuildConfig.VERSION_NAME}", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "纯 Kotlin 实现（无外部 .so 依赖），核心作用域 com.android.systemui、com.hihonor.wallpapereditor；录音波形需勾选录音机，沉浸导航需勾选高德/百度；时钟实况只解析通知、无需勾选。实况窗设计致谢华为 Live View Kit 与社区改进。",
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(96.dp))
        }
    }
}

@Composable
private fun HeroPreviewCard(enabled: Boolean, liveWindowEnabled: Boolean) {
    val bgBrush = Brush.linearGradient(
        listOf(Color(0xFF1A2236), Color(0xFF2B3554), Color(0xFF182032)),
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(bgBrush)
            .padding(18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = if (enabled) "已启用 · 实时刷新中" else "未启用",
                        color = if (enabled) Color(0xFF5CF2A0) else Color(0xFFFF8A80),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (liveWindowEnabled) "锁屏沉浸实况 · 胶囊通知收纳" else "胶囊通知收纳 · 液态展开",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0x26FFFFFF))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("v${BuildConfig.VERSION_NAME}", color = Color(0xE6FFFFFF), fontSize = 11.sp)
                }
            }

            // 预览胶囊条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color(0x33FFFFFF))
                    .border(1.dp, Color(0x4DFFFFFF), RoundedCornerShape(99.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFFF9F0A)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("实", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("骑手正在配送中", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("距您 1.2km · 约 8 分钟", color = Color(0xCCFFFFFF), fontSize = 11.sp)
                }
                Text("1/2", color = Color(0xB3FFFFFF), fontSize = 11.sp)
            }
        }
    }
}
