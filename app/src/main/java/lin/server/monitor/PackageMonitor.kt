package lin.server.monitor

import android.app.ActivityThread
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.FileObserver
import lin.server.ServerConstants
import lin.server.util.Logger
import java.io.File
import kotlin.system.exitProcess

object PackageMonitor {
    private val LOGGER = Logger("PackageMonitor")

    /** 包移除 / 用户移除清扫回调（由 LinService 注入 ConfigManager 清扫逻辑）。 */
    private var sweepCallback: (() -> Unit)? = null
    private var sweepReceiver: BroadcastReceiver? = null

    @Suppress("DEPRECATION")
    fun registerPackageRemovedReceiver(ai: ApplicationInfo) {
        val externalDataDir = File("/storage/emulated/0/Android/data/${ServerConstants.MANAGER_APPLICATION_ID}")

        if (externalDataDir.exists()) {
            val dirObserver = object : FileObserver(
                externalDataDir.absolutePath,
                ALL_EVENTS
            ) {
                override fun onEvent(event: Int, path: String?) {
                    LOGGER.w("外部存储目录事件: event=${eventToString(event)}, path=$path, exists=${externalDataDir.exists()}")

                    if (event and DELETE_SELF != 0 || event and MOVED_FROM != 0) {
                        if (!externalDataDir.exists()) {
                            LOGGER.w("管理器应用外部存储目录已被删除，正在退出...")
                            exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                        }
                    }
                }
            }
            dirObserver.startWatching()
        } else {
            LOGGER.w("外部存储目录不存在，将在下次启动时创建")
        }
    }

    /**
     * 注册系统「包移除 / 用户移除」广播，命中即回调清扫已卸载（含双开副本）的残留授权条目。
     * 服务端常驻期间，副本关闭/卸载不会重启服务端，仅靠启动时清一次不够；广播驱动可在卸载
     * 事件发生后立即清扫并回写持久表，授权页下次扫描即可读到新表，不必等惰性查询节流。
     */
    fun registerPackageRemovedSweepReceiver(sweep: () -> Unit) {
        sweepCallback = sweep
        val context: Context? = runCatching { ActivityThread.systemMain().systemContext }.getOrNull()
        if (context == null) {
            LOGGER.w("服务端无法获取系统 Context，跳过包移除清扫广播注册")
            return
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                LOGGER.i("收到包/用户移除广播: %s", action)
                runCatching { sweepCallback?.invoke() }
                    .onFailure { LOGGER.w(it, "包移除清扫回调失败") }
            }
        }
        sweepReceiver = receiver

        // 包移除广播携带 package: data；用户移除广播无 data scheme，分两个过滤器注册。
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addDataScheme("package")
        }
        // ACTION_USER_REMOVED 为隐藏系统常量，公开 SDK 不暴露，用字面量注册。
        val userFilter = IntentFilter("android.intent.action.USER_REMOVED")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, packageFilter, Context.RECEIVER_EXPORTED)
            context.registerReceiver(receiver, userFilter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, packageFilter)
            context.registerReceiver(receiver, userFilter)
        }
        LOGGER.i("已注册包/用户移除清扫广播")
    }

    private fun eventToString(event: Int): String {
        val events = mutableListOf<String>()
        if (event and FileObserver.ACCESS != 0) events.add("ACCESS")
        if (event and FileObserver.MODIFY != 0) events.add("MODIFY")
        if (event and FileObserver.ATTRIB != 0) events.add("ATTRIB")
        if (event and FileObserver.CLOSE_WRITE != 0) events.add("CLOSE_WRITE")
        if (event and FileObserver.CLOSE_NOWRITE != 0) events.add("CLOSE_NOWRITE")
        if (event and FileObserver.OPEN != 0) events.add("OPEN")
        if (event and FileObserver.MOVED_FROM != 0) events.add("MOVED_FROM")
        if (event and FileObserver.MOVED_TO != 0) events.add("MOVED_TO")
        if (event and FileObserver.CREATE != 0) events.add("CREATE")
        if (event and FileObserver.DELETE != 0) events.add("DELETE")
        if (event and FileObserver.DELETE_SELF != 0) events.add("DELETE_SELF")
        if (event and FileObserver.MOVE_SELF != 0) events.add("MOVE_SELF")
        return if (events.isEmpty()) "UNKNOWN($event)" else events.joinToString("|")
    }
}
