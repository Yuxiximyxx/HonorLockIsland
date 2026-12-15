package io.github.yuxiximyxx.lockisland

import java.io.File

/** 跨进程配置：设置 App 经 MediaStore 写 Download/HonorLockIsland/stamp.txt，
 *  SystemUI 侧文件 IO 读（HonorShadeClock 同款已实证通道）。
 *  格式逐行：enabled / hideOriginal / musicPriority / shortcuts / stamp */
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
    )

    fun format(c: Cfg, stamp: Long): String =
        "${if (c.enabled) 1 else 0}\n${if (c.hideOriginal) 1 else 0}\n" +
            "${if (c.musicPriority) 1 else 0}\n${if (c.shortcuts) 1 else 0}\n$stamp\n"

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
                    best = Cfg(lines[0] != "0", lines[1] != "0", lines[2] != "0", lines[3] != "0")
                }
            }
            best ?: Cfg()
        } catch (t: Throwable) { Cfg() }
    }
}
