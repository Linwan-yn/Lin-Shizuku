package moe.shizuku.privileged.api.util

import android.content.Context
import java.io.File
import moe.shizuku.privileged.api.R
import moe.shizuku.privileged.api.core.DiagnosticLog

object Starter {

    /**
     * 启动命令（重启 / root / 守护 / 配对 / 无线调试通道共用）。
     *
     * #139 定性：外部 `start.sh` 落在 `/storage/emulated/0/Android/data/<pkg>/`，Android 11+
     * 分区存储对其他 uid（含 Shell uid 2000）在 FUSE/挂载/SELinux 层隔离；App 视图看到的
     * DAC 755 在 shell 进程视图不生效，`chmod 755 exit=0` 也解除不了隔离 → shell 读不到脚本，
     * 报 `sh: …/start.sh: Permission denied`（exit 127）。同机实证：`/data/app/<pkg>/lib/…`
     * 下的内嵌素材不在隔离范围，shell 可读可执行，三次 native 命令均成功拉起服务。
     *
     * 因此执行链路默认直接使用内嵌自包含命令（native `liblin.so --apk=` 优先，app_process
     * 长命令兜底），不引用外部脚本；外部脚本仍由 [writeSdcardFiles] 刷新，仅供首页卡片展示与
     * 手动复制参考（见 [getSdcardScriptCommand]）。
     *
     * 选定分支后把「走 native / app_process 兜底」与最终命令行写入诊断日志，覆盖 root、重启、
     * 守护、配对、无线调试全部通道（其余通道此前不落命令行，真机无法判别分支）。执行身份由各
     * 通道外层决定——无线调试 / 终端为 Shell(uid 2000)，Root 通道经 `su`，降权选项再经
     * `setpriv` / `su 2000` 切到 Shell(2000)。
     */
    fun getSdcardCommand(context: Context): String {
        // 刷新外部脚本：仅用于卡片展示 / 手动参考，不参与本次执行链路。
        runCatching { writeSdcardFiles(context) }

        val native = nativeStarterCommand(context)
        val branch: String
        val launch: String
        if (native != null) {
            branch = "内嵌 native(liblin.so)"
            launch = native
        } else {
            branch = "内嵌 app_process 兜底"
            launch = fallbackCommand(context)
        }
        val cmd = "$launch; $ADB_GRANT_SUFFIX"

        val script = scriptPath(context)
        DiagnosticLog.append(
            "[启动链路] 分支=$branch, nativeSo=${native != null}, 外部脚本(仅展示)=$script"
        )
        DiagnosticLog.append("[启动链路] 最终命令: $cmd")
        return cmd
    }

    /**
     * 无线调试（adb shell）启动命令：与 [getSdcardCommand] 同一内嵌命令。
     * 这里不带 `adb shell ` 前缀——调用方已在 adb shell 会话内执行（`client.shellCommand`）。
     */
    fun getAdbShellCommand(context: Context): String = getSdcardCommand(context)

    /**
     * 首页卡片展示 / 手动复制命令（本地 shell 形式）。仅展示纯脚本路径命令；App 内各启动通道
     * 走 [getSdcardCommand]（内嵌命令），不受此静态展示命令限制。
     */
    fun getSdcardScriptCommand(context: Context): String = "sh ${scriptPath(context)}"

    /** 外部 start.sh 绝对路径；外部目录不可用时回退固定前缀。 */
    fun scriptPath(context: Context): String {
        return sdcardScriptFile(context)?.absolutePath
            ?: "/storage/emulated/0/Android/data/${context.packageName}/start.sh"
    }

    /** 外部 start.sh 文件（与 [writeSdcardFiles] 同一目录）；外部目录不可用时返回 null。 */
    private fun sdcardScriptFile(context: Context): File? = try {
        val dir = context.getExternalFilesDir(null)?.parentFile ?: return null
        File(dir, "start.sh")
    } catch (_: Throwable) {
        null
    }

    /** native 启动器命令；liblin.so 不可用时返回 null。APK 缺省可由 starter 从 /proc/self/exe 反推。 */
    private fun nativeStarterCommand(context: Context): String? = try {
        val starterFile = File(context.applicationInfo.nativeLibraryDir, "liblin.so")
        if (!starterFile.exists()) return null
        val apk = context.applicationInfo.sourceDir ?: ""
        if (apk.isNotEmpty()) "$starterFile --apk=$apk" else starterFile.absolutePath
    } catch (_: Throwable) {
        null
    }

    /** 生成/刷新 Android/data/moe.shizuku.privileged.api/start.sh，并放开权限。 */
    fun writeSdcardFiles(context: Context): Boolean {
        val baseApk = runCatching { context.applicationInfo.sourceDir }.getOrNull()
        return try {
            val content = buildScriptContent(context)
            if (content == null) {
                DiagnosticLog.append("[启动脚本] 脚本内容生成失败（sourceDir 为空或模板读取异常），start.sh 未刷新")
                return false
            }
            val filesDir = runCatching { context.getExternalFilesDir(null) }.getOrNull()
            if (filesDir == null) {
                DiagnosticLog.append("[启动脚本] 外部专属目录不可用(getExternalFilesDir=null)，start.sh 未刷新")
                return false
            }
            val dir = filesDir.parentFile
            if (dir == null) {
                DiagnosticLog.append("[启动脚本] 外部目录 parentFile 为空，start.sh 未刷新")
                return false
            }
            if (!dir.exists() && !dir.mkdirs()) {
                DiagnosticLog.append("[启动脚本] 目录创建失败: $dir")
                return false
            }
            val sh = File(dir, "start.sh")
            // 旧文件可能属主/权限不同（曾被 root/shell 创建）直接 truncate 覆盖被拒；
            // 先删除再新建，绕过对已存在只读/异主文件的覆盖写。
            if (sh.exists()) {
                val canWrite = runCatching { sh.canWrite() }.getOrDefault(false)
                val deleted = sh.delete()
                DiagnosticLog.append("[启动脚本] 旧脚本 exists=true, canWrite=$canWrite, delete=$deleted, mtime=${runCatching { sh.lastModified() }.getOrNull()}")
            }
            sh.writeText(content)
            // 回读校验：脚本里必须带当前安装包 base.apk 路径；否则说明写入的仍是旧副本/路径不一致。
            val readBack = runCatching { sh.readText() }.getOrNull()
            if (baseApk != null && (readBack == null || !readBack.contains(baseApk))) {
                DiagnosticLog.append("[启动脚本] 回读校验不一致：脚本未包含当前 APK 路径 $baseApk")
            }
            // #139：脚本仅用于卡片展示 / 手动参考，执行链路已改走内嵌命令（见 getSdcardCommand）。
            // 这里 chmod 755 并回读权限位留痕：Android 11+ 分区存储隔离不由 DAC 权限位解除，
            // stat 结果仅用于核对脚本在 App 视图下的属主/权限，供真机回归比对，不作为执行前置条件。
            try {
                val chmodProc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "chmod 755 \"$dir\" \"$sh\""))
                val chmodExit = chmodProc.waitFor()
                val lsProc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "ls -ld \"$dir\" \"$sh\" 2>/dev/null"))
                val lsOut = lsProc.inputStream.bufferedReader().readText().trim().replace(Regex("\\s+"), " ")
                DiagnosticLog.append("[启动脚本] chmod exit=$chmodExit, canRead=${sh.canRead()}, canExecute=${sh.canExecute()}, stat=$lsOut")
            } catch (e: Throwable) {
                DiagnosticLog.append("[启动脚本] chmod/stat 异常: ${e::class.java.simpleName}: ${e.message}")
            }
            true
        } catch (e: Throwable) {
            DiagnosticLog.append("[启动脚本] 写 start.sh 异常: ${e::class.java.simpleName}: ${e.message}")
            false
        }
    }

    /** 生成脚本内容：模板 + 本应用 base.apk 路径。 */
    private fun buildScriptContent(context: Context): String? {
        return try {
            val baseApk = context.applicationInfo.sourceDir
            if (baseApk.isEmpty()) return null
            // P2-10：静态引用 R.raw.start（原 getIdentifier 动态引用在 shrinkResources 下会被误删，
            // 且省去一次运行时资源查找）
            val input = context.resources.openRawResource(R.raw.start)
            val template = input.bufferedReader().readText()
            input.close()
            template.replace("%%%APK_PATH%%%", baseApk)
        } catch (_: Throwable) {
            null
        }
    }

    /** 授权命令片段（绝对路径 pm，避免 app_process/shell 环境 PATH 差异）。 */
    private const val ADB_GRANT_SUFFIX =
        "/system/bin/pm grant moe.shizuku.privileged.api " +
            "android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1"

    /** 兜底：native starter 不可用时的内嵌 app_process 长命令；apk 材料不足时回显失败。 */
    private fun fallbackCommand(context: Context): String {
        return try {
            val baseApk = context.applicationInfo.sourceDir
            if (baseApk.isEmpty()) {
                // #129：拿不到 base.apk 且 native starter 不可用时，不再回退外部 /sdcard/start.sh；
                // 直接回显 START-FAILED，交由调用方按失败处理，避免引用一条不可控的外部脚本路径。
                return "echo START-FAILED"
            }
            // v3（MT 授权超时修复）：pgrep 同时匹配历史版本进程名 Lin_server/Stellar_server
            // （覆盖升级后旧服务端进程不随应用退出而残留，导致协议错配、第三方授权确认丢失），
            // 先启后停：启动当前 LinService 并清理旧协议进程，保证管理器与服务端协议一致。
            // 1.1.1：兜底命令补齐 setsid（与 res/raw/start.sh 模板 90bb 轮对齐）——
            // 无线调试启动时经 adb shell 执行本命令，若无 setsid 则服务进程仍在 adb 会话/
            // 进程组内，系统关闭开发者选项「无线调试」时按 shell 会话/进程组清理会连坐杀掉
            // 服务进程（用户反馈"关无线调试服务也跟着关、进程消失"）。setsid 使其脱离会话。
            // v4.16：注入 APK 路径（旧版引用未赋值的 \$baseApk → CLASSPATH 空 → 启动必败）。
            // v4.17：app_process 参数对齐官方 starter.cpp（-Djava.class.path 替代 CLASSPATH env）。
            // P3-1 修复：进程差集改用逐 pid case 匹配（原 grep -v \"\$OLD\" 有两个缺陷：
            // ① OLD 为空时 grep -v \"\" 吞掉所有行 → NEW 恒空 → 首启误报 START-FAILED；
            // ② OLD 为空格分隔多 pid 时是单模式带空格串，几乎排不掉任何行 → 把旧进程
            // 也算进 NEW。同时排除执行本命令的 sh 包装进程自身（其命令行含匹配模式，
            // 原实现 OLD 会误含 \$\$，kill -9 会杀掉正在执行的 shell 导致结果丢失）。
            "APK=\"$baseApk\"; OLD=\$(pgrep -f \"Lin_server|Stellar_server\" 2>/dev/null); " +
                "OLD=\$(for p in \$OLD; do [ \"\$p\" != \"\$\$\" ] && echo \"\$p\"; done); " +
                "mkdir -p /data/local/tmp/Lin-Shizuku/Lin/log && chmod 0777 /data/local/tmp/Lin-Shizuku /data/local/tmp/Lin-Shizuku/Lin && " +
                "setsid nohup app_process -Djava.class.path=\"\$APK\" /system/bin --nice-name=Lin_server lin.server.LinService >/data/local/tmp/Lin-Shizuku/Lin/log/Lin_server_launch.log 2>&1 & " +
                "sleep 2; NEW=\$(pgrep -f \"Lin_server|Stellar_server\" 2>/dev/null); " +
                "NEW=\$(for p in \$NEW; do [ \"\$p\" = \"\$\$\" ] && continue; case \" \$OLD \" in *\" \$p \"*) ;; *) echo \"\$p\";; esac; done); " +
                "if [ -n \"\$NEW\" ]; then kill -9 \$OLD 2>/dev/null; echo RUNNING-OK; else echo START-FAILED; fi"
        } catch (_: Throwable) {
            "echo START-FAILED"
        }
    }
}
