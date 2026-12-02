package moe.shizuku.privileged.api.core

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一诊断日志：首选写入应用专属外部目录 `<externalFilesDir>/日志.log`，
 * 外部文件异主 / 不可写时回落到内部私有目录 `filesDir/日志.log`，两条路径都失败才放弃该行。
 *
 * 设计约定：
 *  - 不依赖「所有文件访问」权限，也不写公共存储根目录 /storage/emulated/0/日志.log；
 *  - 首选目录 App 是 owner，任意可写，无需额外授权；
 *  - [primaryDir] / [internalDir] 必须在 Application.onCreate 初始化，覆盖主进程、:guard、
 *    开机自启等所有上下文，避免日志在非主界面进程被丢弃。
 *
 * 背景（#125）：旧实现只记一个目录，外部旧文件被 root 身份刷成异主（other 无权限）后，
 * append 打开抛 EACCES 被静默吞掉，既不回落内部目录也不留任何痕迹，表现为「日志.log 断更」。
 * 现改为外部写失败即回落内部，两条路径都失败才打 Log.w 暴露到 logcat。
 *
 * 性能：热路径减载——SimpleDateFormat 复用单例（临界区内使用，线程安全）；
 * 超限检查由 bufferedReader 计数，行数超限才重写文件。
 */
object DiagnosticLog {

    private const val FILE_NAME = "日志.log"
    private const val MAX_LINES = 3000
    private const val TAG = "DiagnosticLog"
    private val lock = Any()

    /** 首选目录（外部专属 files/）；不可用或既有文件不可写时回落 [internalDir]。 */
    private var primaryDir: File? = null

    /** 内部私有 files/ 兜底目录。 */
    private var internalDir: File? = null

    /** 格式化器单例；仅在 [lock] 临界区内使用，线程安全。 */
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    /** 设首选目录（外部专属）；兼容旧调用点。 */
    fun setFallbackDir(dir: File?) {
        primaryDir = dir
    }

    /** 设内部兜底目录（外部不可写时回退到此）。 */
    fun setInternalFallback(dir: File?) {
        internalDir = dir
    }

    private fun fileOf(dir: File?): File? = dir?.let { File(it, FILE_NAME) }

    /**
     * 追加一行（带时间戳）。先写外部专属目录；失败回落内部 files/；均失败打 Log.w，不影响主流程。
     */
    fun append(line: String) {
        val time = timeFormat.format(Date())
        val content = "$time $line\n"
        synchronized(lock) {
            val primary = fileOf(primaryDir)
            if (primary != null && tryWrite(primary, content)) return
            val internal = fileOf(internalDir)
            if (internal != null && tryWrite(internal, content)) return
            Log.w(TAG, "诊断日志写入失败：外部与内部目录均不可用（${line.take(60)}）")
        }
    }

    /**
     * 向指定文件追加一行；成功返回 true，任何异常返回 false（不抛给外层调用方）。
     * 行数超 [MAX_LINES] 才重写截断。
     */
    private fun tryWrite(target: File, content: String): Boolean {
        return try {
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() > 0) {
                var lineCount = 0
                target.bufferedReader().use { r ->
                    while (r.readLine() != null) lineCount++
                }
                if (lineCount > MAX_LINES) {
                    target.writeText(target.readLines().takeLast(MAX_LINES).joinToString("\n") + "\n")
                }
            }
            target.appendText(content)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
