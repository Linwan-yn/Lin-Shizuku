package moe.shizuku.privileged.api.util

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import moe.shizuku.privileged.api.core.DiagnosticLog
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException

/**
 * 1.1.1 v5.2：MulticastSocket 直听 mDNS 通道（配对端口 + 连接端口双发现）。
 *
 * 修复根因（用户 Termux python-zeroconf 实测：同一环境 _adb-tls-pairing /
 * _adb-tls-connect 都能 mDNS 发现——组播没被 VPN 掐死，是 App 侧问题）：
 *  1) **MulticastLock**：Android 对 WiFi 接口组播接收做过滤，不持
 *     WifiManager.MulticastLock 就收不到 mDNS 组播响应（adbd 响应走
 *     WiFi 接口）——这是 App mDNS 一直"超时"的真正原因，此前误判为
 *     "VPN 掐组播"而弃用 mDNS 去搞盲扫，越走越偏；
 *  2) **双服务发现**：同时查询 _adb-tls-pairing（配对端口）与
 *     _adb-tls-connect（连接端口）——连接端口官方系同样靠 mDNS 获取，
 *     此前 App 只查配对服务、连接端口靠系统属性/盲扫（二次跑偏）。
 *
 * 本类直接：
 *  1) 加入 mDNS 组播组 224.0.0.251:5353（持 MulticastLock）；
 *  2) 周期交替发送两个 PTR 查询（配对 + 连接）；
 *  3) 解析响应 DNS 报文中的 SRV 记录，按服务名区分回调类型。
 *
 * auto_pair.py 持续监听版：查询不设上限、配对端口命中后不退出——配对弹窗
 * 重开端口轮换时靠 lastPairPort 变化检测重新回调；持续运行直到 stop()。
 * onTimeout 参数保留仅作调用方兼容，不再主动触发。
 */
class RawMdnsPortFinder(
    private val context: Context,
    private val onFound: (host: String, port: Int, isPairing: Boolean, serviceName: String) -> Unit,
    private val onTimeout: (() -> Unit)? = null
) {

    @Volatile
    private var running = false
    /** 已发现配对端口（MulticastSocket 无 lost 事件，仅作状态记录） */
    @Volatile
    private var pairingFound = false
    /** 最近一次回调的配对端口：端口变化（弹窗关闭重开）时重新回调 */
    @Volatile
    private var lastPairPort = 0
    private var thread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        if (running) return
        running = true
        // v5.2：Android WiFi 组播过滤——不持锁收不到组播响应（Termux 的
        // python-zeroconf 能收是因为 Termux 应用持有锁/网络栈差异）
        var lockOk = false
        runCatching {
            val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("lin-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            lockOk = true
        }
        DiagnosticLog.append("[mDNS诊断] Raw MulticastLock 获取=${lockOk}")
        thread = Thread(::runLoop, "raw-mdns-finder").apply { isDaemon = true; start() }
        DiagnosticLog.append("[mDNS诊断] Raw 监听线程已启动")
    }

    private fun runLoop() {
        var socket: MulticastSocket? = null
        try {
            val group = InetAddress.getByName(MDNS_GROUP)
            socket = try {
                MulticastSocket(MDNS_PORT).apply { reuseAddress = true }
            } catch (_: Exception) {
                // 5353 被系统 mDNS 占用时用随机端口（加入组后仍可收组播）
                MulticastSocket(0).apply { reuseAddress = true }
            }
            // v5.4（用户 15:30 实测端口不显示）：joinGroup(null) 只绑默认路由接口
            // （VPN 常开时 = 虚拟接口，收不到 WiFi 接口的 mDNS 组播）——对齐
            // Termux python-zeroconf 的 InterfaceChoice.All，枚举本机所有非回环
            // 接口逐一 joinGroup，WiFi 接口的组播响应才能进 socket。
            val ifaces = runCatching {
                java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.filter { it.isUp && !it.isLoopback } ?: emptyList()
            }.getOrDefault(emptyList())
            DiagnosticLog.append("[mDNS诊断] Raw 可加入组播接口数=${ifaces.size} ${ifaces.joinToString { it.name }}")
            if (ifaces.isEmpty()) {
                socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null)
            } else {
                ifaces.forEach { iface ->
                    runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), iface) }
                }
                // 兜底默认接口（含 VPN 接口，双网卡都收）
                runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null) }
            }
            socket.soTimeout = RECEIVE_TIMEOUT_MILLIS

            val pairingQuery = buildPtrQuery("_adb-tls-pairing")
            val connectQuery = buildPtrQuery("_adb-tls-connect")
            var queryCount = 0
            var rxCount = 0
            val buf = ByteArray(4096)

            // auto_pair.py 同款：持续查询直到 stop()，不设上限。
            // 配对端口已找到后仍继续发配对查询——MulticastSocket 无 lost 事件，
            // 弹窗重开端口轮换时靠 lastPairPort != 新端口 检测并重新回调。
            while (running) {
                queryCount++
                Log.v(TAG, "发送 mDNS 查询 (第 $queryCount 次)")
                runCatching { socket.send(DatagramPacket(pairingQuery, pairingQuery.size, group, MDNS_PORT)) }
                runCatching { socket.send(DatagramPacket(connectQuery, connectQuery.size, group, MDNS_PORT)) }
                // 收到响应或超时（超时则重发查询）
                while (running) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val foundList = parseSrvPort(packet.data, packet.length)
                        rxCount++
                        if (rxCount <= 3) {
                            DiagnosticLog.append("[mDNS诊断] Raw 收到报文 len=${packet.length} 命中SRV=${foundList.isNotEmpty()}")
                        }
                        // 四-b：同一报文可能同时含配对 + 连接 SRV，逐个回调，不漏后一个
                        for (found in foundList) {
                            val port = found.first
                            val isPair = found.second
                            val srvName = found.third
                            // 组播报文发送方真实局域网 IP（本机 adbd 响应），回环时退 127.0.0.1
                            val host = packet.address?.hostAddress ?: "127.0.0.1"
                            if (isPair) {
                                // 配对端口：端口变化才回调（弹窗重开端口轮换可再发现）
                                if (port != lastPairPort) {
                                    lastPairPort = port
                                    pairingFound = true
                                    Log.i(TAG, "MulticastSocket 发现配对端口 $host:$port ($srvName)")
                                    onFound(host, port, true, srvName)
                                }
                            } else {
                                Log.i(TAG, "MulticastSocket 发现连接端口 $host:$port ($srvName)")
                                onFound(host, port, false, srvName)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        break // 超时 → 重发查询
                    }
                }
                Thread.sleep(QUERY_INTERVAL_MILLIS.toLong())
            }
        } catch (e: Exception) {
            DiagnosticLog.append("[mDNS诊断] Raw 监听异常: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "MulticastSocket 监听异常", e)
        } finally {
            runCatching { socket?.leaveGroup(InetAddress.getByName(MDNS_GROUP)) }
            runCatching { socket?.close() }
            releaseLock()
            running = false
        }
    }

    private fun releaseLock() {
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        releaseLock()
    }

    /** 构建 mDNS PTR 查询：header + QNAME(<service>._tcp.local) + QTYPE=PTR(12) + QCLASS=IN(1) */
    private fun buildPtrQuery(serviceName: String): ByteArray {
        val out = ByteArrayOutputStream()
        val id = (System.currentTimeMillis() and 0xFFFF).toInt()
        out.write((id shr 8) and 0xFF); out.write(id and 0xFF)
        // flags=0x0000（标准查询）
        out.write(0); out.write(0)
        // QDCOUNT=1, AN/NS/AR=0
        out.write(0); out.write(1)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        // QNAME: <service>._tcp.local
        writeLabel(out, serviceName)
        writeLabel(out, "_tcp")
        writeLabel(out, "local")
        out.write(0)
        // QTYPE=PTR(12), QCLASS=IN(1)
        out.write(0); out.write(12)
        out.write(0); out.write(1)
        return out.toByteArray()
    }

    private fun writeLabel(out: ByteArrayOutputStream, label: String) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        out.write(bytes.size)
        out.write(bytes)
    }

    /**
     * 解析 DNS-SD 响应：找 SRV(Type=33) 记录，返回 (端口, 是否配对服务)。
     * 记录名含 _adb-tls-pairing → 配对；含 _adb-tls-connect → 连接。
     */
    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun parseSrvPort(data: ByteArray, length: Int): List<Triple<Int, Boolean, String>> {
        if (length < 12) return emptyList()
        var pos = 12
        val qd = u16(data, 4)
        // D12：DNS-SD 典型响应 PTR 在 Answer，SRV/TXT/A 在 Additional(AR)；
        // 旧实现只遍历 ANCOUNT，AR 里的 SRV 永远读不到（收到报文但命中 SRV=false）。
        // 这里按 AN + NS + AR 全段遍历。
        val answers = u16(data, 6) + u16(data, 8) + u16(data, 10)
        if (answers == 0) return emptyList()
        // 跳过 question 区
        repeat(qd.coerceAtMost(4)) {
            pos = skipName(data, pos) ?: return emptyList()
            pos += 4 // QTYPE + QCLASS
        }
        // 四-b：遍历收集全部命中的 SRV。配对/连接服务可能合并到同一个响应报文，
        // 命中第一个就 return 会漏掉后一个；这里不提前返回，全部收集后逐个回调。
        val results = mutableListOf<Triple<Int, Boolean, String>>()
        repeat(answers.coerceAtMost(96)) {
            val nameInfo = readName(data, pos) ?: return results
            pos = nameInfo.first
            if (pos + 10 > length) return results
            val type = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2
            pos += 2 // class
            pos += 4 // ttl
            val rdlen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2
            if (pos + rdlen > length) return results
            val name = nameInfo.second
            if (type == 33 && rdlen >= 6 &&
                (name.contains("_adb-tls-pairing") || name.contains("_adb-tls-connect"))
            ) {
                // SRV RDATA: priority(2) weight(2) port(2) target
                val port = ((data[pos + 4].toInt() and 0xFF) shl 8) or (data[pos + 5].toInt() and 0xFF)
                if (port in 1..65535) {
                    results.add(Triple(port, name.contains("_adb-tls-pairing"), name))
                }
            }
            pos += rdlen
        }
        return results
    }

    /** 跳过（不展开）一个压缩名，返回结束位置（含指针/终止符）。 */
    private fun skipName(data: ByteArray, start: Int): Int? {
        var pos = start
        var guard = 0
        while (pos < data.size && guard++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if (len and 0xC0 == 0xC0) return pos + 2
            pos += 1 + len
        }
        return null
    }

    /** 展开压缩名，返回 (结束位置, 完整名字)。支持 0xC0 指针（最多跳一次）。 */
    private fun readName(data: ByteArray, start: Int): Pair<Int, String>? {
        var pos = start
        var end = -1
        var jumped = false
        val labels = ArrayList<String>(4)
        var guard = 0
        while (pos < data.size && guard++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                if (end == -1) end = pos + 1
                break
            }
            if (len and 0xC0 == 0xC0) {
                if (pos + 1 >= data.size) return null
                val off = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (end == -1) end = pos + 2
                if (jumped || off >= data.size) break
                jumped = true
                pos = off
                continue
            }
            if (pos + 1 + len > data.size) return null
            if (end == -1) end = pos + 1 + len
            labels.add(String(data, pos + 1, len, Charsets.US_ASCII))
            pos += 1 + len
        }
        return end to labels.joinToString(".")
    }

    companion object {
        const val TAG = "RawMdnsPortFinder"
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val RECEIVE_TIMEOUT_MILLIS = 2000
        const val QUERY_INTERVAL_MILLIS = 2000
    }
}
