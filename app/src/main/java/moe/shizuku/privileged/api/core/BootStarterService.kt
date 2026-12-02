package moe.shizuku.privileged.api.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 开机自启载体服务（#117 修复）。
 *
 * 背景：旧实现里 [BootReceiver.onReceive] `goAsync()` 后把整条自启序列
 * （delay 5s → Root 重试 3 次×4s → WiFi 等待 60s → TCP 15s → 无线 20s →
 * 开机脚本）绑在 pendingResult 上，序列跑完才 `finish()`，超过后台广播约 60s 时限，
 * 系统判定广播 ANR（Debug Store 时间线差值 60.8s，trace 无线程卡在业务栈，吻合「pendingResult
 * 持有、序列卡在长等待」）。
 *
 * 修复：广播只负责把本服务拉起并立即返回，不持有 goAsync/pendingResult；完整序列在本服务的
 * IO 协程内执行，序列结束 `stopSelf()` 自毁，不常驻。开机序列不设 START_STICKY——被杀后由
 * 强力保活 / 双进程守护 / 下次配对通道兜底，避免系统粘性重建重放整条长序列。
 */
class BootStarterService : Service() {

    companion object {
        private const val TAG = "BootStarter"
        private const val CHANNEL_ID = "boot_starter"
        private const val NOTIFICATION_ID = 45
        private const val EXTRA_MODE = "boot_mode"

        fun start(ctx: Context, mode: String) {
            val intent = Intent(ctx, BootStarterService::class.java).putExtra(EXTRA_MODE, mode)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (e: Throwable) {
                // 后台限制下 startForegroundService 被拒时退回普通 startService，仍尽力拉起
                Log.w(TAG, "startForegroundService failed, fallback startService", e)
                runCatching { ctx.startService(intent) }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: "开机广播"
        Log.i(TAG, "BootStarterService onStartCommand, mode=$mode, running auto-start sequence in IO coroutine")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                BootReceiver.tryAutoStart(this@BootStarterService, mode = mode)
            } catch (e: Throwable) {
                Log.w(TAG, "boot auto-start failed", e)
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "开机自启动", NotificationManager.IMPORTANCE_MIN
            ).apply { description = "开机后临时拉起服务，完成后自动移除" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setContentTitle("Lin-Shizuku")
            .setContentText("正在开机自启动…")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .build()
    }
}
