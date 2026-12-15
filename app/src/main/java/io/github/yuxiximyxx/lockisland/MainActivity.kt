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
    try {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, Config.STAMP_NAME)
            put(MediaStore.Downloads.RELATIVE_PATH, Config.REL_DIR)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        var uri: Uri? = null
        resolver.query(collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
            arrayOf(Config.STAMP_NAME, Config.REL_DIR + "/"), null)?.use { c ->
            if (c.moveToFirst()) {
                uri = Uri.withAppendedPath(collection, c.getLong(0).toString())
            }
        }
        if (uri == null) uri = resolver.insert(collection, values)
        uri?.let {
            resolver.openOutputStream(it, "wt")?.use { out ->
                out.write(Config.format(cfg, System.currentTimeMillis()).toByteArray())
            }
        }
    } catch (t: Throwable) {
        // 写失败不崩设置页；SystemUI 侧读不到时用默认配置
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", true)) }
    var hideOriginal by remember { mutableStateOf(prefs.getBoolean("hideOriginal", true)) }
    var musicPriority by remember { mutableStateOf(prefs.getBoolean("musicPriority", true)) }
    var shortcuts by remember { mutableStateOf(prefs.getBoolean("shortcuts", true)) }

    fun save() {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("hideOriginal", hideOriginal)
            .putBoolean("musicPriority", musicPriority)
            .putBoolean("shortcuts", shortcuts)
            .apply()
        writeStamp(context, Config.Cfg(enabled, hideOriginal, musicPriority, shortcuts))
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
                    summary = "锁屏通知收纳到底部胶囊，点按展开列表。作用域勾选系统界面后强停一次生效",
                    checked = enabled,
                    onCheckedChange = { enabled = it; save() },
                )
                SuperSwitch(
                    title = "隐藏原锁屏通知列表",
                    summary = "开：通知只在岛里显示；关：原列表与岛并存（回退）",
                    checked = hideOriginal,
                    onCheckedChange = { hideOriginal = it; save() },
                )
                SuperSwitch(
                    title = "音乐优先占岛",
                    summary = "有媒体播放时胶囊显示曲目与播放/暂停，通知计数在右侧",
                    checked = musicPriority,
                    onCheckedChange = { musicPriority = it; save() },
                )
                SuperSwitch(
                    title = "手电与相机圆钮",
                    summary = "胶囊两侧显示手电、相机快捷圆钮",
                    checked = shortcuts,
                    onCheckedChange = { shortcuts = it; save() },
                )
            }
            Spacer(Modifier.height(12.dp))
            SmallTitle("关于")
            Card {
                Column(Modifier.padding(16.dp)) {
                    Text("版本 ${BuildConfig.VERSION_NAME}", fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "探针日志在 Download/lockisland_probe.log。通知内容遵循系统锁屏隐私设置。",
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(112.dp))
        }
    }
}
