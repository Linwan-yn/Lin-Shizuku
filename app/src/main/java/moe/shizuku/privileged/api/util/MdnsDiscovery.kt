package moe.shizuku.privileged.api.util

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import moe.shizuku.privileged.api.core.DiagnosticLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程内共享的 mDNS 端口发现层（重构去重）。
 *
 * 旧实现：配对页 [PairingViewModel] 与通知栏 [moe.shizuku.manager.adb.AdbPairingService]
 * 各自 new 一个 [AdbMdns]，重复订阅 Nsd 双通道、各自起 RawFinder、端口状态互不同步，
 * 实例反复新建会放大发现不稳定。
 *
 * 现收口为单一订阅 + 内存快照：
 *  - 唯一 [AdbMdns] 实例由本对象持有；
 *  - 调用方 [start] / [stop] 做引用计数，最后一个释放方才真正销毁；
 *  - [pairPort] / [connectPort] 为最新快照；新端口到达时通过注册回调通知调用方。
 *
 * 时序修正（本轮）：
 *  - 注册监听时立即回灌当前快照：调用方晚于首次发现注册时，不会错过首帧端口；
 *  - 销毁后置 [disposed] 标志，丢弃销毁前已在途的迟到回调，旧端口不再污染新快照；
 *  - 新实例启动时清空上一轮残留快照；
 *  - 引用计数由各占用方保证 start/stop 各一次，内部不重复累加。
 */
@RequiresApi(Build.VERSION_CODES.R)
object MdnsDiscovery {

    /** 最新发现的配对端点（_adb-tls-pairing）。 */
    @Volatile
    var pairHost: String = "127.0.0.1"
        private set

    @Volatile
    var pairPort: Int = 0
        private set

    /** 最新发现的连接端点（_adb-tls-connect）。 */
    @Volatile
    var connectHost: String = "127.0.0.1"
        private set

    @Volatile
    var connectPort: Int = 0
        private set

    /** D13：快照写入时间戳。注册监听回灌快照时校验新鲜度，避免把很久以前的旧端口
     *  （弹窗关闭、端口已轮换）回灌给新 listener 冒充当前端口。 */
    @Volatile
    private var pairPortTime = 0L

    @Volatile
    private var connectPortTime = 0L

    /** 快照新鲜度上限：超过该时长的旧端口不再回灌（交由实时发现/手动兜底）。 */
    private const val SNAPSHOT_TTL_MS = 30_000L

    private var mdns: AdbMdns? = null
    private var refCount = 0
    private val lock = Any()

    /** 销毁标志：true 后丢弃一切在途回调，防止旧端口回填快照。 */
    @Volatile
    private var disposed = false

    private val pairListeners = CopyOnWriteArrayList<(Pair<String, Int>) -> Unit>()
    private val connectListeners = CopyOnWriteArrayList<(Pair<String, Int>) -> Unit>()

    /** 占用一次发现订阅；幂等，重复调用只累加引用计数（占用方需保证 start/stop 配平）。 */
    fun start(context: Context) = synchronized(lock) {
        refCount++
        if (mdns == null) {
            // 新订阅：清掉上一轮残留快照与作废标志
            disposed = false
            pairHost = "127.0.0.1"
            pairPort = 0
            connectHost = "127.0.0.1"
            connectPort = 0
            pairPortTime = 0L
            connectPortTime = 0L
            try {
                mdns = AdbMdns(
                    context = context.applicationContext,
                    serviceType = AdbMdns.TLS_PAIRING,
                    onFound = { (host, port) ->
                        if (disposed) return@AdbMdns
                        pairHost = host
                        pairPort = port
                        pairPortTime = System.currentTimeMillis()
                        pairListeners.forEach { it(host to port) }
                    },
                    onConnectFound = { (host, port) ->
                        if (disposed) return@AdbMdns
                        connectHost = host
                        connectPort = port
                        connectPortTime = System.currentTimeMillis()
                        connectListeners.forEach { it(host to port) }
                    },
                    onMaxRefresh = { /* 持续监听等待弹窗，不盲扫 */ }
                ).also { it.start() }
                DiagnosticLog.append("[mDNS诊断] 共享发现已启动(ref=$refCount,新建实例)")
            } catch (e: Throwable) {
                DiagnosticLog.append("[mDNS诊断] 共享发现启动异常 ref=$refCount: ${e.javaClass.simpleName}: ${e.message}")
                // 构造/启动失败不留半成实例；引用计数回退，避免占用卡死在不存活状态
                refCount = (refCount - 1).coerceAtLeast(0)
                mdns = null
            }
        } else {
            DiagnosticLog.append("[mDNS诊断] 复用共享发现(ref=$refCount)")
        }
    }

    /** 释放一次订阅；计数归零时才真正销毁底层发现实例并清快照。 */
    fun stop() = synchronized(lock) {
        refCount = (refCount - 1).coerceAtLeast(0)
        DiagnosticLog.append("[mDNS诊断] 释放共享发现 ref=$refCount")
        if (refCount == 0) {
            disposed = true
            mdns?.destroy()
            mdns = null
            pairHost = "127.0.0.1"
            pairPort = 0
            connectHost = "127.0.0.1"
            connectPort = 0
            pairPortTime = 0L
            connectPortTime = 0L
            // 三-4：引用归零销毁后清空监听列表。否则下次 start 时旧 listener（调用方已
            // 销毁但漏了解绑句柄）仍会收到回调，造成泄漏 + 回调到已销毁对象。
            pairListeners.clear()
            connectListeners.clear()
            DiagnosticLog.append("[mDNS诊断] 发现实例已销毁(引用归零)")
        }
    }

    /** 注册配对端点监听，返回解绑函数；注册时立即回灌当前快照（>0），不丢首帧。 */
    fun registerPairListener(listener: (Pair<String, Int>) -> Unit): () -> Unit {
        pairListeners.add(listener)
        val snapshot = pairPort
        // D13：超龄快照（弹窗关闭/端口已轮换）不回灌，避免旧端口被当成当前端口握手。
        if (snapshot in 1..65535 && System.currentTimeMillis() - pairPortTime <= SNAPSHOT_TTL_MS) {
            listener(pairHost to snapshot)
        }
        return { pairListeners.remove(listener) }
    }

    /** 注册连接端点监听，返回解绑函数；注册时立即回灌当前快照（>0 且新鲜），不丢首帧。 */
    fun registerConnectListener(listener: (Pair<String, Int>) -> Unit): () -> Unit {
        connectListeners.add(listener)
        val snapshot = connectPort
        if (snapshot in 1..65535 && System.currentTimeMillis() - connectPortTime <= SNAPSHOT_TTL_MS) {
            listener(connectHost to snapshot)
        }
        return { connectListeners.remove(listener) }
    }
}
