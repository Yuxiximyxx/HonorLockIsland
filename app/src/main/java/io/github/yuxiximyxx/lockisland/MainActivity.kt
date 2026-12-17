package io.github.yuxiximyxx.lockisland

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
            arrayOf(Config.STAMP_NAME, Config.REL_DIR + "/"), null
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
    // 回落直写（兼容已授存储权限场景）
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

    fun save() {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("hideOriginal", hideOriginal)
            .putBoolean("musicPriority", musicPriority)
            .putBoolean("disableFingerprintAvoidance", disableFingerprintAvoidance)
            .apply()
        writeStamp(
            context,
            Config.Cfg(
                enabled = enabled,
                hideOriginal = hideOriginal,
                musicPriority = musicPriority,
                shortcuts = false,
                disableFingerprintAvoidance = disableFingerprintAvoidance,
            )
        )
    }

    Scaffold(topBar = { SmallTopAppBar(title = "荣耀锁屏岛") }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(12.dp))
            SmallTitle("锁屏岛")
            Card {
                SuperSwitch(
                    title = "启用锁屏岛",
                    summary = "锁屏通知收纳到底部胶囊，左右滑动切换多条，点按展开原厂通知。作用域勾选系统界面后强停一次生效",
                    checked = enabled,
                    onCheckedChange = { enabled = it; save() },
                )
                SuperSwitch(
                    title = "隐藏原锁屏通知列表",
                    summary = "开：收起态仅显示锁屏岛，点按展开原列表；关：原列表与岛并存（回退）",
                    checked = hideOriginal,
                    onCheckedChange = { hideOriginal = it; save() },
                )
                SuperSwitch(
                    title = "音乐优先占岛",
                    summary = "展示优先级：音乐通知 > 实况通知 > 普通通知；点击音乐封面直达荣耀音乐锁屏",
                    checked = musicPriority,
                    onCheckedChange = { musicPriority = it; save() },
                )
                SuperSwitch(
                    title = "关闭锁屏指纹避让",
                    summary = "开：统一解除锁屏通知、锁屏时钟位置与主题锁屏编辑器（需在 LSPosed 勾选「主题编辑」）的指纹避让，不影响屏下指纹解锁；关：恢复系统默认",
                    checked = disableFingerprintAvoidance,
                    onCheckedChange = { disableFingerprintAvoidance = it; save() },
                )
            }
            Spacer(Modifier.height(12.dp))
            SmallTitle("关于")
            Card {
                Column(Modifier.padding(16.dp)) {
                    Text("版本 ${BuildConfig.VERSION_NAME}", fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "探针日志在 Download/lockisland_probe.log。通知内容遵循系统锁屏隐私与人脸解锁状态。",
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(112.dp))
        }
    }
}
