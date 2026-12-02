package moe.shizuku.privileged.api.util

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import moe.shizuku.privileged.api.core.DiagnosticLog
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 1.1.1 v5.6：mDNS 端口发现（配对 + 连接双服务）——NsdManager 主通道 + MulticastSocket 兜底。
 *
 * 依据（用户 Stellar 对照实测 17:58/17:59）：无线调试打开（不点「使用配对码配对设备」）
 * 即应显示连接端口 46501 可用——Stellar 用 NsdManager discoverServices(_adb-tls-connect)
 * 秒级发现。历史「NsdManager 弹窗」结论用户已澄清非 NsdManager 本身（早期可能传非标准
 * serviceType 触发系统列表弹窗）；本版照 Stellar 标准 DNS-SD 格式（PROTOCOL_DNS_SD +
 * _adb-tls-connect._tcp / _adb-tls-pairing._tcp）实现，并加 isLocalService 本机过滤
 * + ServerSocket 验活，规避无关服务/弹窗。
 *
 * 双通道（任一命中即可）：
 *  - NsdManager 主通道：系统级 mDNS（Stellar 实证有效）；
 *  - RawMdnsPortFinder 兜底：MulticastSocket（v5.4 多接口绑定，规避个别 ROM 的
 *    NsdManager 异常）。
 *
 * 回调语义（auto_pair.py 持续监听版）：
 *  - 配对端口命中 → onFound(host to port)，端口变化（弹窗重开轮换）才重复回调；
 *    配对 listener 常驻，靠 onServiceLost 重置 serviceFound 重新等待；
 *  - 连接端口命中 → onConnectFound(host to port)，持续刷新保持最新（配对后可能轮换）；
 *  - 监听约 100 秒 → onMaxRefresh 仅提示（不停止、不转盲扫）——持续监听直到 stop()。
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val serviceType: String,
    private val onFound: (Pair<String, Int>) -> Unit,
    private val onConnectFound: ((Pair<String, Int>) -> Unit)? = null,
    private val onMaxRefresh: (() -> Unit)? = null
) {

    @Volatile
    private var running = false
    /** pairing / connect 各自独立的 resolve 单飞标志，避免并发 resolve 互相阻塞串扰 */
    @Volatile
    private var pairResolving = false
    @Volatile
    private var connectResolving = false
    @Volatile
    private var pairFound = false
    /** 最近一次回调的配对端口：端口变化（弹窗关闭重开）时重新回调 */
    @Volatile
    private var lastPairPort = 0
    private var refreshCount = 0

    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)
    private var pairListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null
    private var rawFinder: RawMdnsPortFinder? = null

    /** resolve 单飞超时复位任务：NsdManager 既不回调 resolved 也不回调 failed 时兜底解锁。 */
    private var pairResolveReset: Runnable? = null
    private var connectResolveReset: Runnable? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 周期兜底检查（NsdManager 常驻不重启，避免每次 discover 都弹系统弹窗）。 */
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            refreshCount++
            // NsdManager listener 常驻，不 stop/start——Android 15+ 每次 discoverServices 都会弹系统弹窗

            // auto_pair.py 同款：监听窗口必须覆盖用户点开配对弹窗的时刻。
            // 达到阈值只提示，不停止——发现逻辑持续运行直到 stop()。
            if (refreshCount == MAX_REFRESH_COUNT) {
                Log.i(TAG, "mDNS 已持续监听约 ${MAX_REFRESH_COUNT * CHECK_INTERVAL_MILLIS / 1000}s，继续等待配对弹窗")
                onMaxRefresh?.invoke()
            }
            mainHandler.postDelayed(this, CHECK_INTERVAL_MILLIS)
        }
    }

    fun start() {
        if (running) return
        running = true
        refreshCount = 0
        pairFound = false
        pairResolving = false
        connectResolving = false
        DiagnosticLog.append("[mDNS诊断] AdbMdns 实例启动")
        runCatching {
            val lines = ArrayList<String>()
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val ia = ni.inetAddresses
                while (ia.hasMoreElements()) {
                    val addr = ia.nextElement()
                    lines.add("${ni.name}=${addr.hostAddress}")
                }
            }
            DiagnosticLog.append("[mDNS诊断] 启动 mDNS 监听 本机接口=${lines.joinToString(", ")}")
        }
        startDiscoveryInternal()
        mainHandler.postDelayed(refreshRunnable, INITIAL_DELAY_MILLIS)
        // MulticastSocket 兜底（v5.4 多接口绑定）——与 NsdManager 双通道互备
        if (rawFinder == null) {
            DiagnosticLog.append("[mDNS诊断] 启动 Raw 组播兜底通道")
            rawFinder = RawMdnsPortFinder(
                context = context,
                onFound = raw@{ host, port, isPairing, srvName ->
                    if (!running) return@raw
                    // 预检在 IO 线程做，避免阻塞主线程；通过后再回主线程回填
                    executor.execute {
                        if (!running) return@execute
                        if (isPairing) {
                            // pairing 端口只做本地 bind 验活，不做 TCP 裸连：
                            // 裸连 pairing 服务后不发 TLS ClientHello，部分 ROM 会当异常连接
                            // 关闭配对弹窗；被 RST 时还会把可用端口误丢弃。SRV 解析到即有效。
                            val alive = isPortAvailable(port)
                            DiagnosticLog.append("[mDNS诊断] Raw 收到配对端口 $host:$port srv=$srvName 验活=$alive（跳过TCP预检）")
                            if (alive) {
                                Log.i(TAG, "MulticastSocket 发现配对服务 $host:$port")
                                mainHandler.post { if (running) onFound(host to port) }
                            } else {
                                Log.v(TAG, "MulticastSocket 配对端口 $port 未被监听，忽略")
                            }
                        } else {
                            val reachable = isTcpConnectable(port)
                            DiagnosticLog.append("[mDNS诊断] Raw 收到连接端口 $host:$port srv=$srvName TCP预检=$reachable")
                            if (reachable) {
                                Log.i(TAG, "MulticastSocket 发现连接服务端口 $host:$port")
                                mainHandler.post { if (running) onConnectFound?.invoke(host to port) }
                            }
                        }
                    }
                },
                onTimeout = {
                    Log.v(TAG, "MulticastSocket 查询超时，转 NsdManager 单通道")
                    // NsdManager 仍在跑，无需额外动作
                }
            ).also { it.start() }
        }
    }

    /** 启动 NsdManager 双服务发现（配对 + 连接）。两个 listener 都常驻，只启动一次不重启。 */
    private fun startDiscoveryInternal() {
        if (!running) return

        // 配对服务：listener 常驻
        if (pairListener == null) {
            pairListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    DiagnosticLog.append("[mDNS诊断] Nsd 发现配对服务 name=${info.serviceName}")
                    resolve(info, true)
                }
                override fun onServiceLost(info: NsdServiceInfo) {
                    pairFound = false
                    lastPairPort = 0
                    pairResolving = false
                    Log.i(TAG, "配对服务消失，重新等待发现")
                }
                override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                    DiagnosticLog.append("[mDNS诊断] Nsd 配对发现启动失败 code=$errorCode")
                }
                override fun onStopDiscoveryFailed(type: String, errorCode: Int) {}
            }
            DiagnosticLog.append("[mDNS诊断] 调用 discoverServices pairing")
            runCatching {
                nsdManager.discoverServices(TLS_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairListener)
            }.onFailure {
                DiagnosticLog.append("[mDNS诊断] pairing discoverServices 调用异常: ${it.javaClass.simpleName}: ${it.message}")
                Log.v(TAG, "配对服务发现启动失败")
            }
        }

        // 连接服务：listener 常驻（只启动一次，不反复 stop/start——避免每次 discover 都弹系统弹窗）
        if (connectListener == null) {
            connectListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    DiagnosticLog.append("[mDNS诊断] Nsd 发现连接服务 name=${info.serviceName}")
                    resolve(info, false)
                }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                    DiagnosticLog.append("[mDNS诊断] Nsd 连接发现启动失败 code=$errorCode")
                }
                override fun onStopDiscoveryFailed(type: String, errorCode: Int) {}
            }
            DiagnosticLog.append("[mDNS诊断] 调用 discoverServices connect")
            runCatching {
                nsdManager.discoverServices(TLS_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener)
            }.onFailure {
                DiagnosticLog.append("[mDNS诊断] connect discoverServices 调用异常: ${it.javaClass.simpleName}: ${it.message}")
                Log.v(TAG, "连接服务发现启动失败")
            }
        }
    }

    /** resolve 服务并校验：本机地址 + 端口本机监听中 + TCP 可连 → 回调。 */
    private fun resolve(info: NsdServiceInfo, isPairing: Boolean) {
        if (!running) return
        // 单飞只挡并发 resolve；不再用 pairFound 硬拦截后续 SRV——
        // 弹窗重开端口轮换时旧服务的 onServiceLost 可能迟到/缺失，硬拦截会挡掉新端口；
        // 同端口重复由回调处 lastPairPort 去重，新端口/新服务名照常 resolve。
        if (isPairing) {
            if (pairResolving) return
            pairResolving = true
            scheduleResolveReset(true)
        } else {
            if (connectResolving) return
            connectResolving = true
            scheduleResolveReset(false)
        }
        runCatching {
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    clearResolveReset(isPairing)
                    if (isPairing) pairResolving = false else connectResolving = false
                    DiagnosticLog.append("[mDNS诊断] Nsd resolve 失败 type=${if (isPairing) "pairing" else "connect"} code=$errorCode")
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    clearResolveReset(isPairing)
                    if (isPairing) pairResolving = false else connectResolving = false
                    executor.execute {
                        val host = resolved.host?.hostAddress ?: run {
                            DiagnosticLog.append("[mDNS诊断] Nsd resolve 结果 host 为空 type=${if (isPairing) "pairing" else "connect"}")
                            return@execute
                        }
                        val port = resolved.port
                        val local = isLocalService(host)
                        if (!local) {
                            DiagnosticLog.append("[mDNS诊断] Nsd 非本机 host=$host 忽略 type=${if (isPairing) "pairing" else "connect"}")
                            return@execute
                        }
                        if (port !in 1..65535) {
                            DiagnosticLog.append("[mDNS诊断] Nsd 端口非法 port=$port type=${if (isPairing) "pairing" else "connect"}")
                            return@execute
                        }
                        val alive = isPortAvailable(port)
                        if (!alive) {
                            DiagnosticLog.append("[mDNS诊断] Nsd 端口 $port 验活未过（bind 127.0.0.1 成功判空闲）type=${if (isPairing) "pairing" else "connect"}")
                            return@execute
                        }
                        if (!isPairing) {
                            // 连接端口保留 TCP 预检：bind 验活不可靠（通配监听/复用端口会误判），
                            // 回填前再试连一次，拦截本机无人监听的死端口。
                            val reachable = isTcpConnectable(port)
                            if (!reachable) {
                                DiagnosticLog.append("[mDNS诊断] Nsd 端口 $port TCP 预检未过（127.0.0.1 连不上）type=connect")
                                return@execute
                            }
                        } else {
                            // pairing 端口不做 TCP 裸连：SRV 解析到即说明配对服务在发布；
                            // 裸连后不发 TLS ClientHello 会被部分 ROM 当异常连接关闭弹窗。
                            DiagnosticLog.append("[mDNS诊断] Nsd pairing 端口 $port 跳过 TCP 预检")
                        }
                        DiagnosticLog.append("[mDNS诊断] Nsd 通过 host=$host port=$port type=${if (isPairing) "pairing" else "connect"}")
                        mainHandler.post {
                            if (!running) return@post
                            if (isPairing) {
                                // 端口变化（弹窗重开/轮换）时重新回调；同端口不重复
                                if (port != lastPairPort) {
                                    lastPairPort = port
                                    pairFound = true
                                    Log.i(TAG, "NsdManager 发现配对服务 $host:$port")
                                    onFound(host to port)
                                }
                            } else {
                                Log.i(TAG, "NsdManager 发现连接服务 $host:$port")
                                onConnectFound?.invoke(host to port)
                            }
                        }
                    }
                }
            })
        }.onFailure {
            clearResolveReset(isPairing)
            if (isPairing) pairResolving = false else connectResolving = false
        }
    }

    /** 单飞标志超时兜底复位：NsdManager 既不回调 resolved 也不回调 failed 时，到点强制解锁。 */
    private fun scheduleResolveReset(isPairing: Boolean) {
        val r = Runnable {
            if (isPairing) pairResolving = false else connectResolving = false
            DiagnosticLog.append("[mDNS诊断] resolve 单飞超时复位 type=${if (isPairing) "pairing" else "connect"}")
        }
        if (isPairing) pairResolveReset = r else connectResolveReset = r
        mainHandler.postDelayed(r, RESOLVE_RESET_MS)
    }

    private fun clearResolveReset(isPairing: Boolean) {
        val r = if (isPairing) pairResolveReset else connectResolveReset
        r?.let { mainHandler.removeCallbacks(it) }
    }

    /** host 是否为本机任一接口地址（无线调试服务 adbd 监听本机）。 */
    private fun isLocalService(host: String): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { ni ->
            ni.inetAddresses.asSequence().any { host == it.hostAddress }
        } ?: false
    } catch (_: Exception) {
        false
    }

    /** 端口已被本机监听（ServerSocket bind 失败）→ 有效 adb 服务端口。 */
    private fun isPortAvailable(port: Int): Boolean = try {
        ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port), 1); false }
    } catch (_: IOException) {
        true
    }

    /** TCP 预检：2 秒内能否连上本机 127.0.0.1:port，连得上才算可回填的活端口。 */
    private fun isTcpConnectable(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 2000); true }
    } catch (_: IOException) {
        false
    }

    fun stop() {
        if (!running) return
        running = false
        mainHandler.removeCallbacks(refreshRunnable)
        pairResolveReset?.let { mainHandler.removeCallbacks(it) }
        connectResolveReset?.let { mainHandler.removeCallbacks(it) }
        pairListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        connectListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        pairListener = null
        connectListener = null
        runCatching { rawFinder?.stop() }
        rawFinder = null
    }

    fun destroy() {
        stop()
        executor.shutdown()
    }

    companion object {
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TAG = "AdbMdns"
        const val CHECK_INTERVAL_MILLIS = 2000L
        const val INITIAL_DELAY_MILLIS = 500L
        const val MAX_REFRESH_COUNT = 50
        const val RESOLVE_RESET_MS = 5_000L
    }
}
