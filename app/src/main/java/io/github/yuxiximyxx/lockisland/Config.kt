package io.github.yuxiximyxx.lockisland

import java.io.File

/** 跨进程配置：设置 App 经 MediaStore 写 Download/HonorLockIsland/stamp.txt，
 *  SystemUI 侧文件 IO 读（HonorShadeClock 同款已实证通道）。
 *  格式逐行（向后兼容旧 5 行格式）：
 *  0: enabled / 1: hideOriginal / 2: musicPriority / 3: shortcuts / 4: stamp / 5: disableFingerprintAvoidance */
object Config {
    val BASE_DIR = File("/sdcard/Download/HonorLockIsland")
    val STAMP_FILE = File(BASE_DIR, "stamp.txt")
    const val REL_DIR = "Download/HonorLockIsland"
    const val STAMP_NAME = "stamp.txt"

    data class Cfg(
        val enabled: Boolean = true,
        val hideOriginal: Boolean = true,
        val musicPriority: Boolean = true,
        val shortcuts: Boolean = true,
        val disableFingerprintAvoidance: Boolean = true,
    )

    fun format(c: Cfg, stamp: Long): String =
        "${if (c.enabled) 1 else 0}\n${if (c.hideOriginal) 1 else 0}\n" +
            "${if (c.musicPriority) 1 else 0}\n${if (c.shortcuts) 1 else 0}\n" +
            "$stamp\n${if (c.disableFingerprintAvoidance) 1 else 0}\n"

    fun read(): Cfg {
        return try {
            val files = BASE_DIR.listFiles()?.filter {
                it.isFile && Regex("""stamp( \(\d+\))?\.txt""").matches(it.name)
            } ?: return Cfg()
            var best: Cfg? = null; var bestStamp = -1L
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
                    )
                }
            }
            best ?: Cfg()
        } catch (t: Throwable) { Cfg() }
    }
}
