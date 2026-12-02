package moe.shizuku.manager.adb

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.adb.PairingOutcome
import moe.shizuku.privileged.api.MainActivity
import moe.shizuku.privileged.api.R
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.core.PairingStage
import moe.shizuku.privileged.api.core.PairingStatus
import moe.shizuku.privileged.api.core.PairingStatusBus
import moe.shizuku.privileged.api.util.AdbWirelessHelper
import moe.shizuku.privileged.api.util.EnvironmentUtils
import moe.shizuku.privileged.api.util.MdnsDiscovery
import rikka.shizuku.Shizuku

@TargetApi(Build.VERSION_CODES.R)
class AdbPairingService : Service() {

    companion object {
        const val notificationChannel = "adb_pairing"
        private const val tag = "AdbPairingService"
        private const val notificationId = 1
        private const val replyRequestId = 1
        private const val stopRequestId = 2
        private const val contentRequestId = 3
        private const val startAction = "start"
        private const val stopAction = "stop"
        private const val replyAction = "reply"
        private const val remoteInputResultKey = "paring_code"
        private const val portKey = "pair_port"

        /** 通知栏配对成功后广播，应用内配对页据此自动继续启动流程。 */
        const val ACTION_ADB_PAIR_SUCCESS = "moe.shizuku.privileged.api.action.ADB_PAIR_SUCCESS"

        fun startIntent(context: Context): Intent =
            Intent(context, AdbPairingService::class.java).setAction(startAction)

        /** 修复：公开停止接口——配对成功/页面退出时由 PairingViewModel 主动停止服务，
         *  避免前台服务通知「已找到配对服务」常驻通知中心。
         *  D15：旧实现用 startService(stopAction) 经 onStartCommand 走 stopSelf；后台启动
         *  Service 在 Android 8+ 抛 IllegalStateException 被 runCatching 吞掉，服务静默停不掉。
         *  直接 stopService 直达销毁路径。 */
        fun stop(context: Context) {
            runCatching {
                context.stopService(stopIntent(context))
            }
        }

        private fun stopIntent(context: Context): Intent =
            Intent(context, AdbPairingService::class.java).setAction(stopAction)

        private fun replyIntent(context: Context, port: Int): Intent =
            Intent(context, AdbPairingService::class.java).setAction(replyAction).putExtra(portKey, port)
    }

    private val handler = Handler(Looper.getMainLooper())

    /** 90ar：最近一次配对端点（配对成功后自动启动服务用；1.1.1 起取自应用内手动输入并落盘） */
    private var lastPairHost = "127.0.0.1"
    private var lastPairPort = -1

    /** v5.2：mDNS 发现的连接端点（_adb-tls-connect）。 */
    private var mdnConnectHost = "127.0.0.1"
    private var mdnConnectPort = -1

    /** 90ar：自动启动服务防重入锁（配对成功多通道/重复配对只启动一次） */
    private val serviceStartLocked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 缺口③：握手互斥锁——通知栏与页内可能同时发起配对，AOSP 配对服务一次只收一条，
     *  并发握手双方都会被 reset。CAS 占位，异常/收尾一律释放。 */
    private val pairingInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** ConnectException 自动重试用：最多重试 1 次，避免无限循环 */
    private var connectRetryCount = 0

    /** 服务内协程作用域：握手挂本作用域，onDestroy 统一取消，不再用 GlobalScope。 */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 三-1：自动启动独立作用域，**不随 serviceScope 在 onDestroy 被取消**。
     * 自动启动链路（发现连接端口最多 3s + 等待端口 15s + 重试 + shell 60s）远超
     * 服务短生命周期；旧实现把自动启动挂 serviceScope，8s 后 stopSelf → onDestroy
     * → cancel，正在跑的启动被掐断、服务实际起不来。
     */
    private val autoStartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 120s 兜底退出 Runnable 句柄：成功/自动启动收尾时定向移除，避免与收尾 stopSelf 重复执行。 */
    private var fallbackRunnable: Runnable? = null

    /** mDNS 监听解绑句柄。 */
    private var pairListenerHandle: (() -> Unit)? = null
    private var connectListenerHandle: (() -> Unit)? = null

    /** 配对阶段总线监听解绑句柄：ViewModel 阶段变化时同步刷新本服务通知。 */
    private var statusBusHandle: (() -> Unit)? = null

    /** 本服务是否已占用共享 mDNS 引用计数（保证 start/stop 各一次，配平不泄漏）。 */
    private var svcMdnsHeld = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                notificationChannel, "ADB配对", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null)
                setShowBadge(false)
            }
        )
        // 注册配对阶段总线：页内 ViewModel 各阶段写入后，这里主线程同步刷新通知，
        // 避免通知文案滞后于真实配对流程（异步各写各的）。
        statusBusHandle = PairingStatusBus.register { status ->
            handler.post { renderStageNotification(status) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = when (intent?.action) {
            startAction -> onStart()
            replyAction -> {
                // 三-6：trim 后必须是 6 位数字；空串/短码/带空格/非数字不进握手，
                // 直接回到输入通知提示重输，避免发空密码或脏字符。
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(remoteInputResultKey)?.toString()?.trim() ?: ""
                val port = intent.getIntExtra(portKey, -1)
                if (code.length != 6 || !code.all { it.isDigit() }) {
                    Log.w(tag, "配对码格式非法（len=${code.length}），不进入握手")
                    createInputNotification(port.coerceAtLeast(0))
                } else if (port != -1) {
                    onInput(code, port)
                } else {
                    onStart()
                }
            }
            stopAction -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                // 普通通知（配对结果）也一并移除
                runCatching { getSystemService(NotificationManager::class.java).cancel(notificationId) }
                // 90at：short-service 必须主动退出，否则系统超时强杀并写 ANR trace；
                // 缺口⑥：按 startId 精确停止，避免旧 startId 的排队请求误取消本次服务。
                stopSelfResult(startId)
                null
            }
            else -> return START_NOT_STICKY
        }
        if (notification != null) {
            try {
                // 通知被手动滑掉后旧通知记录可能残留，先移除再挂新通知，
                // 避免同 notificationId 重挂时系统不刷新通知面板。
                runCatching {
                    getSystemService(NotificationManager::class.java).cancel(notificationId)
                }
                // 77 轮：Android 14+ 要求前台服务类型；用 MANIFEST 类型让系统采用清单声明的 shortService
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(notificationId, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
                } else {
                    startForeground(notificationId, notification)
                }
            } catch (e: Throwable) {
                Log.e(tag, "startForeground failed", e)
                // 前台挂通知失败仍兜底普通通知，保证配对入口不丢失
                runCatching {
                    getSystemService(NotificationManager::class.java).notify(notificationId, notification)
                }
            }
        }
        // 修复：START_REDELIVER_INTENT 会导致服务被系统杀死后自动重启，
        // 通知「已找到配对服务」反复出现。改为 START_NOT_STICKY，
        // 服务被杀后不重启，配对流程由 App 内 PairingViewModel 主导。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseMdnsDiscovery()
        statusBusHandle?.invoke(); statusBusHandle = null
        serviceScope.cancel()
        // 三-1：autoStartScope 不在此 cancel——正在跑的自动启动链路不能被服务销毁掐断；
        // 其协程持有 applicationContext，启动出结果后自行收尾，120s 兜底防挂死。
        super.onDestroy()
    }

    /** 释放共享 mDNS 引用与监听（start/stop 配平）。 */
    private fun releaseMdnsDiscovery() {
        pairListenerHandle?.invoke(); pairListenerHandle = null
        connectListenerHandle?.invoke(); connectListenerHandle = null
        if (svcMdnsHeld) {
            runCatching { MdnsDiscovery.stop() }
            svcMdnsHeld = false
        }
    }

    /** 120s 兜底退出（防配对/启动挂死泄漏）；重复调用先移除旧句柄再重排。 */
    private fun scheduleFallbackStop() {
        fallbackRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            Log.i(tag, "Fallback: pairing not completed within 120s, stopping self")
            stopForeground(STOP_FOREGROUND_REMOVE)
            runCatching { getSystemService(NotificationManager::class.java).cancel(notificationId) }
            stopSelf()
        }
        fallbackRunnable = r
        handler.postDelayed(r, 120_000L)
    }

    /**
     * 三-1：自动启动走完（成功/失败/无端口/已运行任一出口）后再收尾退出服务。
     * 先移除 120s 兜底，短延迟 stopSelf 给结果通知留出发出时间；不再用固定 8s
     * 硬停把在跑的自动启动掐断。
     */
    private fun scheduleStopSelfAfterAutoStart() {
        fallbackRunnable?.let { handler.removeCallbacks(it) }
        fallbackRunnable = null
        handler.postDelayed({
            stopForeground(STOP_FOREGROUND_REMOVE)
            runCatching { getSystemService(NotificationManager::class.java).cancel(notificationId) }
            stopSelf()
        }, 1000)
    }

    /** 标准时序（官方 Shizuku 同款）：
     *  点配对 → 「正在搜索配对服务」（停止搜索）→ 用户开无线调试 → mDNS 真发现
     *  _adb-tls-pairing → 「已找到配对服务」（输入配对码）→ 输码 → 配对成功 → 自动启动服务。
     *  端口来源：① 无障碍刚抓取的配对端口（pendingPairPort，弹窗确实出现、真实有效）
     *           ② mDNS 动态发现（_adb-tls-pairing）
     *  不再使用记忆端口（last_pairing_port）冒充「已找到配对服务」——无线调试未开启时
     *  记忆端口已过期，误导用户（实测：无线调试没开也显示「已找到配对服务」）。 */
    private fun onStart(): Notification {
        // 注意：这里不复位总线快照——页内全自动配对拉起本服务时，bus 里可能已是
        // 「已识别码/配对中」等进行中阶段，强制复位搜索态会把刚写入的进展覆盖掉。
        // 跨轮残留结果态由页面 resetState 复位总线兜底。
        // 无论端口来源是无障碍残留还是 mDNS，都先占用共享发现并注册连接监听，
        // 保证配对成功后自动启动能拿到 mDNS 连接端口（避免 pendingPort 路径下
        // 连接端口 mDNS 通道整段缺失）。
        startMdnsDiscovery()
        val pendingPort = Prefs.pendingPairPort.toIntOrNull()
        if (pendingPort != null && pendingPort in 1..65535) {
            Prefs.pendingPairPort = ""
            lastPairPort = pendingPort
            Log.i(tag, "Pairing service port: $pendingPort (from accessibility)")
            // 90at：前台服务兜底——120 秒内未完成配对自动退出，防泄漏
            scheduleFallbackStop()
            return createInputNotification(pendingPort)
        }
        Log.i(tag, "No pairing port yet, searching for pairing service...")
        return searchingNotification
    }

    /** v4.5：mDNS 动态发现配对端口（官方系机制，Stellar 健壮实现移植）。
     *  发现后更新通知为「已找到配对服务」并启动 120 秒兜底（防泄漏）。 */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
    private fun startMdnsDiscovery() {
        runCatching {
            // 共享发现层：全进程单一 mDNS 订阅，本服务只占用引用计数一次（start/stop 配平）。
            if (!svcMdnsHeld) {
                MdnsDiscovery.start(this)
                svcMdnsHeld = true
            }
            if (pairListenerHandle == null) {
                pairListenerHandle = MdnsDiscovery.registerPairListener { (host, port) ->
                    if (port in 1..65535) {
                        lastPairHost = host
                        lastPairPort = port
                        Log.i(tag, "mDNS discovered pairing endpoint: $host:$port")
                        // 取消之前的 120 秒兜底，避免 mDNS 多次发现导致兜底计时反复重置
                        fallbackRunnable?.let { handler.removeCallbacks(it) }
                        // 写阶段总线，通知由总线监听统一刷新（避免此处与页面链路各写各的）
                        PairingStatusBus.update(
                            PairingStatus(
                                PairingStage.PAIR_ENDPOINT_FOUND,
                                "已找到配对服务",
                                "配对端点 $host:$port",
                                pairHost = host,
                                pairPort = port
                            )
                        )
                        scheduleFallbackStop()
                    }
                }
            }
            if (connectListenerHandle == null) {
                connectListenerHandle = MdnsDiscovery.registerConnectListener { (host, port) ->
                    if (port in 1..65535) {
                        mdnConnectHost = host
                        mdnConnectPort = port
                        Log.i(tag, "mDNS discovered connect endpoint: $host:$port")
                    }
                }
            }
        }
    }

    private fun onInput(code: String, port: Int): Notification {
        // 三-2：通知栏直接输码路径也要占用共享 mDNS 并注册 connect 监听。
        // 旧实现只有 onStart 路径调 startMdnsDiscovery，reply 路径未占引用、未注册
        // connect 监听 → 配对成功后 discoverConnectPort 的 mDNS 双源全空。
        // startMdnsDiscovery 内部 svcMdnsHeld 幂等挡重复。
        startMdnsDiscovery()

        // 三-3：候选端口按 lastPairPort → pendingPort → intent port 收集；
        // TCP 预检在 IO 协程内逐个做（预检阻塞不能放主线程，否则死端口 2s×候选卡 UI）。
        // 预检阶段不清空 pendingPort——选不中/握手失败时端口仍保留可重试。
        val pendingPort = Prefs.pendingPairPort.toIntOrNull()
        val candidates = LinkedHashSet<Int>()
        lastPairPort.takeIf { it in 1..65535 }?.let { candidates.add(it) }
        pendingPort?.takeIf { it in 1..65535 }?.let { candidates.add(it) }
        port.takeIf { it in 1..65535 }?.let { candidates.add(it) }
        if (candidates.isEmpty()) {
            Log.w(tag, "onInput 无可用候选端口，回到搜索通知")
            return searchingNotification
        }
        serviceScope.launch(Dispatchers.IO) {
            // 缺口③：握手互斥——通知栏与页内并发建连时只放一条进配对服务，避免双方都被 reset。
            if (!pairingInFlight.compareAndSet(false, true)) {
                Log.w(tag, "已有配对握手进行中，本次输入忽略")
                return@launch
            }
            try {
                // 候选全是 pairing 端口：不再先 TCP 裸连预选（裸连 pairing 服务不发 TLS
                // ClientHello，部分 ROM 会当异常连接关闭弹窗）。直接取首候选，握手层报错再回退。
                val actualPort = candidates.first()
                // 仅当无障碍 pendingPort 被选中采用后才清空；未采用保留，避免失败后端口直接丢
                if (pendingPort != null && actualPort == pendingPort) Prefs.pendingPairPort = ""
                // 优先用 mDNS 发现的真实局域网 IP，缺失才退回回环地址。
                val actualHost = if (lastPairPort in 1..65535) lastPairHost else "127.0.0.1"
                Log.i(tag, "Pairing with: $actualHost:$actualPort (mDNS: $lastPairHost:$lastPairPort, intent: $port, a11y: ${pendingPort ?: -1})")
                PairingStatusBus.update(
                    PairingStatus(
                        PairingStage.WORKING,
                        "正在配对...",
                        "正在向 $actualHost:$actualPort 发起配对请求",
                        pairHost = actualHost,
                        pairPort = actualPort
                    )
                )
                val key = try {
                    AdbKey(PreferenceAdbKeyStore(getSharedPreferences("adb_key", MODE_PRIVATE)), "Lin-Shizuku")
                } catch (e: Throwable) {
                    // D16：密钥构造异常不能静默 return@launch——否则通知/页面一直卡在「正在配对」，
                    // 必须走失败回执让结果通知落「配对失败：密钥存储错误」。
                    Log.e(tag, "AdbKey 构造失败", e)
                    handleResult(false, e)
                    return@launch
                }
                // auto_pair.py 同款：端口来自 mDNS 广播，失败直接提示，不盲扫
                val outcome = try {
                    val ok = AdbPairingClient(actualHost, actualPort, code, key).use { it.start() }
                    if (ok) null else RuntimeException("配对协议交换失败")
                } catch (e: Throwable) {
                    e
                }
                handleResult(outcome == null, outcome)
            } finally {
                pairingInFlight.set(false)
            }
        }
        return workingNotification
    }

    private fun handleResult(success: Boolean, exception: Throwable?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        // 收尾前先撤掉 120s 配对兜底定时器，避免半死状态下定时器游荡重复 stopSelf。
        fallbackRunnable?.let { handler.removeCallbacks(it) }
        fallbackRunnable = null
        // 同步结果阶段到总线：页内链路据此与通知保持一致；结果通知仍由本方法专属渲染。
        PairingStatusBus.update(
            PairingStatus(
                if (success) PairingStage.SUCCESS else PairingStage.FAILED,
                if (success) "配对成功" else "配对失败",
                exception?.message ?: ""
            )
        )
        val title: String
        val text: String?
        if (success) {
            Log.i(tag, "Pair succeed")
            title = "配对成功"
            text = "您现在可以启动 Shizuku 服务了。"
            // ① 落盘配对成功标记：应用晚进入（小窗/新页面/后台恢复）时读取后自动继续，
            //    解决「只发一次广播、晚注册的 ViewModel 收不到」导致需手动点「配对完成，继续」
            runCatching {
                getSharedPreferences("pair_state", MODE_PRIVATE).edit()
                    .putBoolean("pair_success", true)
                    .putLong("pair_success_time", System.currentTimeMillis())
                    .apply()
            }
            // ② 即时广播（前台场景立即推进）。四-d：显式 setPackage 限定本应用，
            // 不发隐式广播，规避 Android 8+ 对隐式广播的限制与跨应用收到风险。
            runCatching { sendBroadcast(Intent(ACTION_ADB_PAIR_SUCCESS).setPackage(packageName)) }
            // ③ 延迟重发（覆盖 ViewModel 晚注册 / 进程晚恢复的窗口）
            handler.postDelayed({
                runCatching { sendBroadcast(Intent(ACTION_ADB_PAIR_SUCCESS).setPackage(packageName)) }
            }, 2000)
            handler.postDelayed({
                runCatching { sendBroadcast(Intent(ACTION_ADB_PAIR_SUCCESS).setPackage(packageName)) }
            }, 6000)
            // 三-5：配对成功先移除 120s 配对兜底（保留上方两条延迟重发），
            // 避免兜底回调在收尾 stopSelf 后又重复执行一次 stopSelf。
            fallbackRunnable?.let { handler.removeCallbacks(it) }
            fallbackRunnable = null
            // 90ar：配对成功后自动启动服务（让服务进入「正在运行中」），启动完成（或已运行）跳转首页。
            // 三-1：自动启动挂独立 autoStartScope；服务收尾 stopSelf 由自动启动各出口回调触发，
            // 不再用固定 8s 硬停把在跑的启动协程掐断。
            autoStartServiceAndOpenHome()
        } else {
            title = "配对失败"
            val outcome = exception?.let { PairingOutcome.fromThrowable(it) }
            text = when {
                exception is AdbKeyException -> "密钥存储错误"
                outcome != null -> outcome.displayMessage()
                else -> null
            }
            if (exception != null) Log.w(tag, "Pair failed", exception)
            // 1.1.1：不再 mDNS 自动重发现端口——端口由用户手动输入/记忆。
            // 失败时提示用户回无线调试页重新点「使用配对码配对设备」，并更新端口后重试。
            // 失败不留「活着但无前台通知」的残留实例：结果通知发出后短延迟退出服务，
            // 重试由配对页/通知重新拉起服务。
            handler.postDelayed({
                stopForeground(STOP_FOREGROUND_REMOVE)
                runCatching { getSystemService(NotificationManager::class.java).cancel(notificationId) }
                stopSelf()
            }, 2000)
        }
        // 全系统标准结果通知（折叠/展开统一，action 行可见可点）
        val builder = Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text ?: ""))
            .addAction(Notification.Action.Builder(null, "知道了", stopPendingIntent).build())
        // 配对成功点击通知直达应用首页（配对已完成，流程页不再需要；服务状态在首页可见）
        if (success) builder.setContentIntent(homePendingIntent())
        getSystemService(NotificationManager::class.java).notify(notificationId, builder.build())
    }

    /**
     * 90ar：配对成功后自动启动服务 → 服务「正在运行中」→ 跳转 Lin-Shizuku 首页。
     *
     * 覆盖场景：通过通知栏（RemoteInput）完成配对、应用未停留在配对页时，
     * 配对页 ViewModel 收不到广播、也没有人点「启动」，服务不会自动拉起。
     * 这里在配对服务侧直接走 ADB 启动通道（复用 AdbWirelessHelper 全流程：
     * TCP 固定端口切换 / su 提权），服务启动完成（或检测到已在运行）后
     * 打开 MainActivity 首页，由首页状态区显示「正在运行」。
     *
     * 90bi：lastPairPort 是「配对端口」（_adb-tls-pairing），只接受配对握手
     * （PairingClient），普通 ADB 连接（A_CNXN/TLS）打过去会被 adbd 直接
     * RST → 通知弹「服务启动失败 Connection reset」。自动启动必须先重新发现
     * 「连接端口」（_adb-tls-connect），绝不能用配对端口连接。
     */
    private fun autoStartServiceAndOpenHome() {
        if (!serviceStartLocked.compareAndSet(false, true)) return
        val ctx = applicationContext
        // 120s 兜底：自动启动链路若挂死（端口等待/握手卡死），超时后仍退出服务防泄漏；
        // 各正常出口会在收尾时定向移除该兜底。
        scheduleFallbackStop()
        // 服务已在运行 → 直接跳首页（无需重复启动）
        if (Shizuku.pingBinder()) {
            handler.post {
                openHome()
                scheduleStopSelfAfterAutoStart()
            }
            return
        }
        // 三-1：自动启动挂独立 autoStartScope，不随 serviceScope 在 onDestroy 被取消
        autoStartScope.launch(Dispatchers.IO) {
            // 配对成功瞬间连接端口可能刚轮换、mDNS 广播在途：先给一个短等待窗口，
            // 再回退系统属性，避免拿不到最新连接端口导致自动启动失败。
            val (connectHost, connectPort) = discoverConnectEndpoint()
            if (connectPort > 0) {
                PairingStatusBus.update(
                    PairingStatus(
                        PairingStage.CONNECT_ENDPOINT_FOUND,
                        "已获取连接端点",
                        "连接端点 $connectHost:$connectPort，用于启动服务",
                        connectHost = connectHost,
                        connectPort = connectPort
                    )
                )
            }
            if (connectPort <= 0) {
                // 连接端口未发现（异常路径）→ 仍回首页，由首页显示当前状态
                handler.post {
                    openHome()
                    scheduleStopSelfAfterAutoStart()
                }
                return@launch
            }
            runCatching { Prefs.init(ctx) }
            val helper = AdbWirelessHelper()
            helper.startShizukuViaAdb(
                ctx = ctx,
                host = connectHost,
                port = connectPort,
                coroutineScope = autoStartScope,
                onOutput = { /* 启动过程保持通知原文「正在自动启动服务」 */ },
                onError = { e ->
                    Log.w(tag, "90as 自动启动服务失败", e)
                    val detail = e.message ?: e.javaClass.simpleName
                    handler.post {
                        showResultNotification("服务启动失败", detail, homePendingIntent())
                        openHome()
                        scheduleStopSelfAfterAutoStart()
                    }
                },
                onSuccess = {
                    handler.post {
                        showResultNotification("服务已启动", "点击进入首页查看运行状态", homePendingIntent())
                        openHome()
                        scheduleStopSelfAfterAutoStart()
                    }
                },
                tcpMode = Prefs.tcpMode,
                tcpPort = Prefs.tcpPort,
                useSu = Prefs.wirelessSu
            )
        }
    }

    /**
     * 直读无线调试「连接端点」——优先级：mDNS 发现（_adb-tls-connect，本地缓存 > 共享快照）
     * > 系统属性（service.adb.wifi.tcp.port / adb_wifi_port）。mDNS 在途时短等最多 3 秒。
     * 返回 Pair<host, port>；host 为真实局域网 IP，缺失退 127.0.0.1。
     */
    private suspend fun discoverConnectEndpoint(): Pair<String, Int> {
        repeat(6) {
            val cached = mdnConnectPort.takeIf { it in 1..65535 }
            val snapshot = MdnsDiscovery.connectPort.takeIf { it in 1..65535 }
            if (cached != null) {
                Log.i(tag, "Connect endpoint (mDNS cache): $mdnConnectHost:$cached")
                return mdnConnectHost to cached
            }
            if (snapshot != null) {
                Log.i(tag, "Connect endpoint (snapshot): ${MdnsDiscovery.connectHost}:$snapshot")
                return MdnsDiscovery.connectHost to snapshot
            }
            delay(500)
        }
        val sysPort = EnvironmentUtils.getAdbTcpPort()
        Log.i(tag, "Connect endpoint (system fallback): 127.0.0.1:$sysPort")
        return "127.0.0.1" to sysPort
    }

    /** 打开应用首页（非配对页；配对完成自动启动场景直达首页）。 */
    private fun openHome() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
        }
    }

    /**
     * 90as：启动结果通知（自动跳转被系统后台 Activity 限制拦截时，
     * 通知即兜底入口——点击直达首页查看运行状态/诊断日志）。
     */
    private fun showResultNotification(title: String, text: String, contentIntent: PendingIntent) {
        runCatching {
            val builder = Notification.Builder(this, notificationChannel)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .addAction(Notification.Action.Builder(null, "知道了", stopPendingIntent).build())
            getSystemService(NotificationManager::class.java).notify(notificationId, builder.build())
        }
    }

    /** 打开应用并直达首页（配对完成/启动结果通知主点击，不带配对页标记） */
    private fun homePendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this, contentRequestId, intent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 打开应用并直达配对页（搜索/配对中通知主点击） */
    private fun openAppPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_GO_PAIRING, true)
        return PendingIntent.getActivity(
            this, contentRequestId, intent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private val stopPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this, stopRequestId, stopIntent(this),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
        )
    }

    private val stopNotificationAction: Notification.Action by lazy {
        Notification.Action.Builder(null, "停止搜索", stopPendingIntent).build()
    }

    /** 通知栏内联输入：RemoteInput 定义（系统 action「输入配对码」点击弹出输入框） */
    private val remoteInput: RemoteInput by lazy {
        RemoteInput.Builder(remoteInputResultKey)
            .setLabel("输入6位配对码")
            .build()
    }

    private fun replyPendingIntent(port: Int): PendingIntent =
        PendingIntent.getForegroundService(
            this, replyRequestId, replyIntent(this, port),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun replyNotificationAction(port: Int): Notification.Action {
        return Notification.Action.Builder(null, "输入配对码", replyPendingIntent(port))
            .addRemoteInput(remoteInput)
            .build()
    }

    private val searchingNotification: Notification by lazy {
        // 标准时序通知：点配对 → 无条件先显示「正在搜索配对服务」+ 停止搜索按钮；
        // 用户开启无线调试/弹出配对弹窗后，mDNS 发现 _adb-tls-pairing 即更新为
        // 「已找到配对服务」。不再依赖记忆端口，避免无线调试未开启时误报。
        Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("正在搜索配对服务")
            .setContentText("请在系统「开发者选项 → 无线调试」开启并保持「使用配对码配对设备」弹窗显示，发现后自动进入配对")
            .setContentIntent(openAppPendingIntent())
            .setStyle(Notification.BigTextStyle().bigText("正在搜索配对服务。请在系统「开发者选项 → 无线调试」开启，并点「使用配对码配对设备」保持弹窗显示；App 通过 mDNS 持续监听，发现配对服务后本通知自动更新为「已找到配对服务」。"))
            .addAction(stopNotificationAction)
            .build()
    }

    private fun createInputNotification(port: Int, status: PairingStatus? = null): Notification {
        // 全系统标准通知：展开态 action「输入配对码」触发系统 RemoteInput 内联输入框
        // 不使用自定义布局（自定义布局在该机型上会导致输入框弹出即收 + 折叠/展开样式割裂）
        // v5.4（用户 15:30 实测「通知中心端口错误」）：端口来自 mDNS/盲扫发现的
        // lastPairPort，弹窗轮换后端口会过期（实测显示旧值 37863 误导）。通知不再
        // 展示具体端口号，只引导查看系统弹窗并输入配对码——端口永远以系统弹窗为准。
        val pairEndpoint = if (status != null && status.pairPort in 1..65535) {
            "配对端点 ${status.pairHost}:${status.pairPort}。"
        } else ""
        val fallbackText = "已找到配对服务。$pairEndpoint 配对端口以系统「与设备配对」弹窗为准（弹窗关闭后端口即失效），点击「输入配对码」在通知内输入 6 位配对码完成配对。"
        // 标题/正文优先采用总线阶段快照（全自动配对各阶段文案），无快照时回落兜底引导文案。
        val title = status?.title?.takeIf { it.isNotBlank() } ?: "已找到配对服务"
        val body = status?.text?.takeIf { it.isNotBlank() } ?: fallbackText
        val bigText = if (body !== fallbackText && pairEndpoint.isNotBlank()) "$body $pairEndpoint" else body
        return Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openAppPendingIntent())
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .addAction(replyNotificationAction(port))
            .build()
    }

    private val workingNotification: Notification by lazy {
        // 全系统标准通知（配对中）
        Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("正在配对...")
            .setContentText("正在向设备发起配对请求，请稍候…")
            .setContentIntent(openAppPendingIntent())
            .setStyle(Notification.BigTextStyle().bigText("正在向设备发起配对请求，请稍候…"))
            .build()
    }

    /**
     * 按阶段总线快照渲染并刷新前台通知。SUCCESS/FAILED 结果态由 [handleResult] 专属渲染，
     * 这里不覆盖；其余阶段（搜索 / 已找到服务 / 识别到码 / 连接端点 / 发起配对 / 配对中）
     * 每次阶段变化都 notify，保证通知与页面流程同步。
     */
    private fun renderStageNotification(status: PairingStatus) {
        // 结果态走专属结果通知，不进下方阶段通知赋值。
        when (status.stage) {
            PairingStage.SUCCESS -> {
                renderResultNotification("配对成功", "您现在可以启动 Shizuku 服务了。", true)
                return
            }
            PairingStage.FAILED -> {
                renderResultNotification("配对失败", status.text.ifBlank { "配对失败" }, false)
                return
            }
            else -> Unit
        }
        val notification = when (status.stage) {
            PairingStage.SEARCHING -> searchingNotification
            PairingStage.PAIR_ENDPOINT_FOUND,
            PairingStage.CODE_CAPTURED,
            PairingStage.CODE_WRITTEN -> createInputNotification(status.pairPort, status)
            PairingStage.CONNECT_ENDPOINT_FOUND -> createStageNotification(
                "已获取连接端点",
                "连接端点 ${status.connectHost}:${status.connectPort}，配对成功后用于启动服务",
                false, 0
            )
            PairingStage.CONNECTING,
            PairingStage.WORKING -> workingNotification
            PairingStage.SUCCESS,
            PairingStage.FAILED -> return
        }
        runCatching { getSystemService(NotificationManager::class.java).notify(notificationId, notification) }
    }

    /** 总线回灌的结果通知：页面链路成功/失败时，通知中心同步推对应结果（与 handleResult 渲染一致）。 */
    private fun renderResultNotification(title: String, text: String?, success: Boolean) {
        val builder = Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text ?: ""))
            .addAction(Notification.Action.Builder(null, "知道了", stopPendingIntent).build())
        if (success) builder.setContentIntent(homePendingIntent())
        runCatching { getSystemService(NotificationManager::class.java).notify(notificationId, builder.build()) }
    }

    /** 通用阶段通知：withReply 为 true 时挂「输入配对码」RemoteInput 动作。 */
    private fun createStageNotification(
        title: String,
        text: String,
        withReply: Boolean,
        port: Int
    ): Notification {
        val builder = Notification.Builder(this, notificationChannel)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppPendingIntent())
            .setStyle(Notification.BigTextStyle().bigText(text))
        if (withReply) builder.addAction(replyNotificationAction(port))
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
