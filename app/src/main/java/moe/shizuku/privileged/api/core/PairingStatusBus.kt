package moe.shizuku.privileged.api.core

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 配对流程阶段枚举：页内 [PairingViewModel] 与通知栏 [moe.shizuku.manager.adb.AdbPairingService]
 * 共享同一份阶段快照，保证通知文案与真实流程状态同步，不再各写各的、出现通知滞后于页面。
 */
enum class PairingStage {
    /** 正在搜索配对服务（初始态）。 */
    SEARCHING,

    /** 已获取配对端点（_adb-tls-pairing host:port）。 */
    PAIR_ENDPOINT_FOUND,

    /** 已获取连接端点（_adb-tls-connect host:port）。 */
    CONNECT_ENDPOINT_FOUND,

    /** 已识别到 6 位配对码（无障碍抓取）。 */
    CODE_CAPTURED,

    /** 配对码已写入待发握手。 */
    CODE_WRITTEN,

    /** 正在向配对服务发起连接。 */
    CONNECTING,

    /** TLS + SPAKE2 配对握手进行中。 */
    WORKING,

    /** 配对成功。 */
    SUCCESS,

    /** 配对失败。 */
    FAILED
}

/** 一条配对阶段快照：标题/正文/两端点，供通知渲染与日志排障。 */
data class PairingStatus(
    val stage: PairingStage,
    val title: String,
    val text: String,
    val pairHost: String = "127.0.0.1",
    val pairPort: Int = 0,
    val connectHost: String = "127.0.0.1",
    val connectPort: Int = 0
)

/**
 * 进程内（同 APK）阶段总线：ViewModel 各阶段调用 [update] 写快照并回调监听者；
 * AdbPairingService 注册监听后按阶段刷新通知。同进程直接内存回调，不发广播，避免异步窗口。
 */
object PairingStatusBus {

    @Volatile
    var current: PairingStatus = PairingStatus(
        PairingStage.SEARCHING,
        "正在搜索配对服务",
        ""
    )
        private set

    private val listeners = CopyOnWriteArrayList<(PairingStatus) -> Unit>()

    /** 写入新阶段快照并立即通知全部监听者；注册时也会回灌当前快照，不丢首帧。 */
    fun update(status: PairingStatus) {
        current = status
        listeners.forEach { runCatching { it(status) } }
    }

    /** 注册阶段监听，返回解绑函数；注册回调立即收到当前快照。 */
    fun register(listener: (PairingStatus) -> Unit): () -> Unit {
        listeners.add(listener)
        runCatching { listener(current) }
        return { listeners.remove(listener) }
    }
}
