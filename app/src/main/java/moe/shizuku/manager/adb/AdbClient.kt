package moe.shizuku.manager.adb

import android.os.Build
import android.util.Log
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_TOKEN
import moe.shizuku.manager.adb.AdbProtocol.A_AUTH
import moe.shizuku.manager.adb.AdbProtocol.A_CLSE
import moe.shizuku.manager.adb.AdbProtocol.A_CNXN
import moe.shizuku.manager.adb.AdbProtocol.A_MAXDATA
import moe.shizuku.manager.adb.AdbProtocol.A_OKAY
import moe.shizuku.manager.adb.AdbProtocol.A_OPEN
import moe.shizuku.manager.adb.AdbProtocol.A_STLS
import moe.shizuku.manager.adb.AdbProtocol.A_STLS_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_WRTE
import moe.shizuku.manager.ktx.logd
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

/** 单帧上限：A_WRTE 正常 ≤ A_MAXDATA(4096)，AUTH token 20，CNXN banner ≤ 4096。
 *  留 8 倍余量，超出即判坏流，避免按畸形 data_length 直接分配大数组 OOM。 */
private const val MAX_FRAME_LENGTH = A_MAXDATA * 8

class AdbClient(private val host: String, private val port: Int, private val key: AdbKey) : Closeable {

    private lateinit var socket: Socket
    private lateinit var plainInputStream: DataInputStream
    private lateinit var plainOutputStream: DataOutputStream

    private var useTls = false

    private lateinit var tlsSocket: SSLSocket
    private lateinit var tlsInputStream: DataInputStream
    private lateinit var tlsOutputStream: DataOutputStream

    /** 每条流独立 local-id：同一条 transport 上先后开多条流（启动命令 / 拉日志 / tcpip）时，
     *  固定 local-id=1 会被 adbd 判 "local-id already in use"，导致帧错配、命令丢失。 */
    private var localIdSeq = 0x40

    private val inputStream get() = if (useTls) tlsInputStream else plainInputStream
    private val outputStream get() = if (useTls) tlsOutputStream else plainOutputStream

    fun connect() {
        // P1-2：connectWithRetry 在同一实例上多次 connect()，旧 socket/流必须先关闭，
        // 否则每次重试泄漏一个句柄（成功的那次也要关门，只有最后一个会进 close()）。
        runCatching { close() }

        val raw = Socket()
        try {
            // 67 轮：TCP 连接加 5 秒超时，TLS 握手加 8 秒读超时——
            // 避免系统「选择要连接的设备」授权弹窗未点击时 connect/handshake 无限期挂起
            raw.connect(InetSocketAddress(host, port), 5000)
            raw.tcpNoDelay = true
            socket = raw
            plainInputStream = DataInputStream(socket.getInputStream())
            plainOutputStream = DataOutputStream(socket.getOutputStream())

            write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

            var message = read()
            if (message.command == A_STLS) {
                // 四-c：sslContext 为 @RequiresApi(R)，版本判断须统一到 R（此前误用 atLeast29）
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    error("Connect to adb with TLS is not supported before Android 11")
                }
                write(A_STLS, A_STLS_VERSION, 0)

                val sslContext = key.sslContext
                tlsSocket = sslContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
                tlsSocket.soTimeout = 8000
                try {
                    tlsSocket.startHandshake()
                } finally {
                    tlsSocket.soTimeout = 0
                }
                Log.d(TAG, "Handshake succeeded.")

                tlsInputStream = DataInputStream(tlsSocket.inputStream)
                tlsOutputStream = DataOutputStream(tlsSocket.outputStream)
                useTls = true

                message = read()
            }

            // D10：TLS 前后都可能回 A_AUTH（密钥未被信任 / 被撤销授权），统一走认证流程，
            // 不能像旧实现那样 TLS 握手后直接要求 A_CNXN。
            if (message.command == A_AUTH) {
                message = authenticate(message)
            }

            if (message.command != A_CNXN) error("not A_CNXN: ${message.toStringShort()}")
            Log.d(TAG, "connected to $host:$port (tls=$useTls)")
        } catch (e: Throwable) {
            runCatching { close() }
            throw e
        }
    }

    /** A_AUTH 认证流程，TLS 前后共用。返回最终的 A_CNXN 帧。 */
    private fun authenticate(first: AdbMessage): AdbMessage {
        var message = first
        if (message.arg0 != ADB_AUTH_TOKEN) error("not A_AUTH ADB_AUTH_TOKEN")
        val token = message.data ?: error("A_AUTH token payload missing")

        write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(token))
        message = read()
        if (message.command == A_CNXN) return message
        if (message.command != A_AUTH) error("unexpected reply after signature: ${message.toStringShort()}")

        // 设备仍要密钥 → 回 RSA 公钥（adbd 会弹「允许 USB 调试吗」）
        write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
        message = read()
        if (message.command != A_CNXN) error("device rejected public key: ${message.toStringShort()}")
        return message
    }

    fun shellCommand(command: String, listener: ((ByteArray) -> Unit)?, timeoutMs: Int = 0) {
        openStream("shell:$command", listener, timeoutMs)
    }

    /**
     * Open a raw ADB transport stream (e.g. `tcpip:5555` to switch adbd into
     * TCP mode — mirrors the official `adb tcpip` command). EOF is normal when
     * adbd restarts itself.
     */
    fun command(command: String, listener: ((ByteArray) -> Unit)? = null, timeoutMs: Int = 0) {
        openStream(command, listener, timeoutMs)
    }

    private fun openStream(stream: String, listener: ((ByteArray) -> Unit)?, timeoutMs: Int = 0) {
        val localId = nextLocalId()
        var remoteId = 0
        var remoteClosed = false

        // 启动命令（exec 常驻进程）不会自然 EOF：设置读超时，超时视为命令已发出、服务已启动
        if (timeoutMs > 0) setReadTimeout(timeoutMs)

        try {
            write(A_OPEN, localId, 0, stream)

            val first = try {
                read()
            } catch (_: java.net.SocketTimeoutException) {
                Log.w(TAG, "open '$stream' timed out, treat as started")
                return  // 启动命令超时：服务通常已启动，结束等待
            }

            when (first.command) {
                A_OKAY -> remoteId = first.arg0
                A_CLSE -> {
                    remoteId = first.arg0
                    remoteClosed = true
                    runCatching { write(A_CLSE, localId, remoteId) }
                    return
                }
                else -> error("not A_OKAY or A_CLSE: ${first.toStringShort()}")
            }

            while (true) {
                val message = read()
                // 只接受属于本流的帧：arg0=remote-id, arg1=local-id
                if (message.arg1 != localId) {
                    Log.w(TAG, "drop frame for other stream: ${message.toStringShort()}")
                    continue
                }
                when (message.command) {
                    A_WRTE -> {
                        message.data?.let { if (it.isNotEmpty()) listener?.invoke(it) }
                        write(A_OKAY, localId, remoteId)
                    }
                    A_CLSE -> {
                        remoteClosed = true
                        runCatching { write(A_CLSE, localId, remoteId) }
                        return
                    }
                    else -> {
                        // adbd 在启动服务时可能发非标准帧：命令已发出、服务已 fork，
                        // 不能判致命，但必须显式结束远端流，否则 local-id 泄漏。
                        Log.w(TAG, "unexpected command 0x${Integer.toHexString(message.command)}, close stream")
                        remoteClosed = true
                        runCatching { write(A_CLSE, localId, remoteId) }
                        return
                    }
                }
            }
        } finally {
            // 异常路径兜底：远端还开着就补一条 A_CLSE，避免 adbd 侧流堆积。
            if (!remoteClosed && remoteId != 0) {
                runCatching { write(A_CLSE, localId, remoteId) }
            }
            if (timeoutMs > 0) setReadTimeout(0)
        }
    }

    private fun nextLocalId(): Int {
        localIdSeq = (localIdSeq + 1) and 0x7FFFFFFF
        if (localIdSeq == 0) localIdSeq = 1
        return localIdSeq
    }

    private fun setReadTimeout(ms: Int) {
        runCatching { socket.soTimeout = ms }
        runCatching { tlsSocket.soTimeout = ms }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
        Log.d(TAG, "write ${message.toStringShort()}")
    }

    private fun read(): AdbMessage {
        val buffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)

        inputStream.readFully(buffer.array(), 0, 24)

        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val dataLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        if (dataLength < 0 || dataLength > MAX_FRAME_LENGTH) {
            error("bad data_length=$dataLength (max=$MAX_FRAME_LENGTH)")
        }
        val data: ByteArray? = if (dataLength > 0) {
            ByteArray(dataLength).also { inputStream.readFully(it, 0, dataLength) }
        } else null
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    override fun close() {
        try {
            plainInputStream.close()
        } catch (e: Throwable) {
        }
        try {
            plainOutputStream.close()
        } catch (e: Throwable) {
        }
        try {
            socket.close()
        } catch (e: Exception) {
        }

        if (useTls) {
            try {
                tlsInputStream.close()
            } catch (e: Throwable) {
            }
            try {
                tlsOutputStream.close()
            } catch (e: Throwable) {
            }
            try {
                tlsSocket.close()
            } catch (e: Exception) {
            }
        }
    }
}