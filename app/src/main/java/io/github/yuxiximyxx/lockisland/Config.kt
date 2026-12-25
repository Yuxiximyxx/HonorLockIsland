package io.github.yuxiximyxx.lockisland

import java.io.File

/**
 * 跨进程配置：设置 App 经 MediaStore 写 Download/HonorLockIsland/stamp.txt，
 * SystemUI / 外部作用域进程直接文件 IO 读取。
 *
 * 行格式（向后兼容旧 5/6 行格式）：
 * 0: enabled (1/0)
 * 1: hideOriginal (1/0)
 * 2: musicPriority (1/0)
 * 3: shortcuts (1/0)
 * 4: stamp (epoch ms)
 * 5: disableFingerprintAvoidance (1/0)
 * 6: liveWindowEnabled (1/0, 默认 1)
 * 7: bracketStyle (0=关, 1=双侧线框, 2=四角框, 默认 0)
 * 8: immersiveNaviEnabled (1/0, 默认 0)
 */
object Config {
    val BASE_DIR = File("/sdcard/Download/HonorLockIsland")
    val STAMP_FILE = File(BASE_DIR, "stamp.txt")
    const val REL_DIR = "Download/HonorLockIsland"
    const val STAMP_NAME = "stamp.txt"

    const val BRACKET_NONE = 0
    const val BRACKET_SIDE = 1
    const val BRACKET_CORNER = 2

    data class Cfg(
        val enabled: Boolean = true,
        val hideOriginal: Boolean = true,
        val musicPriority: Boolean = true,
        val shortcuts: Boolean = false,
        val disableFingerprintAvoidance: Boolean = true,
        val liveWindowEnabled: Boolean = true,
        val bracketStyle: Int = BRACKET_NONE,
        val immersiveNaviEnabled: Boolean = false,
    )

    fun format(c: Cfg, stamp: Long): String = buildString {
        append(if (c.enabled) 1 else 0).append('\n')
        append(if (c.hideOriginal) 1 else 0).append('\n')
        append(if (c.musicPriority) 1 else 0).append('\n')
        append(if (c.shortcuts) 1 else 0).append('\n')
        append(stamp).append('\n')
        append(if (c.disableFingerprintAvoidance) 1 else 0).append('\n')
        append(if (c.liveWindowEnabled) 1 else 0).append('\n')
        append(c.bracketStyle.coerceIn(0, 2)).append('\n')
        append(if (c.immersiveNaviEnabled) 1 else 0).append('\n')
    }

    fun read(): Cfg {
        return try {
            val files = BASE_DIR.listFiles()?.filter {
                it.isFile && Regex("""stamp( \(\d+\))?\.txt""").matches(it.name)
            } ?: return Cfg()
            var best: Cfg? = null
            var bestStamp = -1L
            for (f in files) {
                val lines = f.readText().split('\n').map { it.trim() }
                if (lines.size < 4) continue
                val s = lines.getOrNull(4)?.toLongOrNull() ?: 0L
                if (s >= bestStamp) {
                    bestStamp = s
                    best = Cfg(
                        enabled = lines[0] != "0",
                        hideOriginal = lines[1] != "0",
                        musicPriority = lines[2] != "0",
                        shortcuts = lines[3] != "0",
                        disableFingerprintAvoidance = lines.getOrNull(5) != "0",
                        liveWindowEnabled = lines.getOrNull(6)?.let { it != "0" } ?: true,
                        bracketStyle = lines.getOrNull(7)?.toIntOrNull()?.coerceIn(0, 2) ?: BRACKET_NONE,
                        immersiveNaviEnabled = lines.getOrNull(8) == "1",
                    )
                }
            }
            best ?: Cfg()
        } catch (_: Throwable) {
            Cfg()
        }
    }
}
