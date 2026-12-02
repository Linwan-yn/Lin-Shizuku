package moe.shizuku.manager.adb

import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

/**
 * 配对握手结果分类（重构收口）。
 *
 * 旧实现把所有握手失败混在 `SocketException` 一刀切分支，统一提示「非配对服务」，
 * 实测会把「本机无人监听的死端口（ECONNREFUSED）」误标成「打到连接端口」。
 * 这里按异常类型细分，分别给出中文提示与是否允许自动重试的策略。
 */
sealed interface PairingOutcome {

    object Success : PairingOutcome

    /** 配对码错误：换端口无用，绝不自动重试。 */
    object InvalidCode : PairingOutcome

    /** 连接被拒 / 本机无监听：端口是已关闭的死端口，重试同端口无用。 */
    object RefusedDeadPort : PairingOutcome

    /** 连接被关闭 / 复位：打到了连接端口或其它非配对服务。 */
    object NotPairingService : PairingOutcome

    /** 连接 / TLS 握手超时：弹窗大概率已关或端口过期，等用户重开弹窗。 */
    object Timeout : PairingOutcome

    /** TLS 握手失败。 */
    object TlsFailure : PairingOutcome

    /** 配对加密/密钥材料/native 处理失败（非配对码错误，不提示用户重输正确码）。 */
    object CryptoFailure : PairingOutcome

    /** 配对 native 库（libadb）缺失/未加载/ABI 不匹配。 */
    object NativeLibraryMissing : PairingOutcome

    data class Unknown(val message: String) : PairingOutcome

    /**
     * 是否允许在「弹窗重开 + mDNS 拿到新端口」后自动重试。
     * 仅打到非配对服务这一类允许；死端口 / 码错 / 超时 / TLS 失败不自动重试。
     */
    val autoRetryOnNewPort: Boolean
        get() = this is NotPairingService

    fun displayMessage(): String = when (this) {
        Success -> "配对成功"
        InvalidCode -> "配对码错误，请重新输入"
        RefusedDeadPort -> "配对端口已失效（本机无监听）：请保持系统配对弹窗显示后重试；若弹窗已关闭，请重新点「使用配对码配对设备」"
        NotPairingService -> "该端口不是配对服务（可能为连接端口），请保持系统配对弹窗显示后重试"
        Timeout -> "连接配对服务超时：请保持系统「配对码」弹窗显示（不要关闭），再点「开始配对」重试；若弹窗已消失请重新点「使用配对码配对设备」"
        TlsFailure -> "配对加密握手失败，请重试或重新打开配对弹窗"
        CryptoFailure -> "配对密钥协商异常（非配对码错误）：请保持系统配对弹窗显示后重试；若反复出现，请重新点「使用配对码配对设备」"
        NativeLibraryMissing -> "配对所需本地库缺失或与设备架构不匹配，请重装应用后重试"
        is Unknown -> "配对失败：$message"
    }

    companion object {
        /** 把握手阶段抛出的异常映射为结构化结果。 */
        fun fromThrowable(e: Throwable): PairingOutcome = when (e) {
            // native 库缺失/符号未加载（含 UnsatisfiedLinkError 等 LinkageError）先归类，
            // 避免被 catch(Throwable) 收成笼统 Unknown、误显示「配对失败：…」
            is AdbNativeLibraryException,
            is UnsatisfiedLinkError -> NativeLibraryMissing
            // 加密/密钥材料/native 处理失败：与配对码错误分开，避免误导反复重输正确码
            is AdbPairingCryptoException -> CryptoFailure
            // 注意顺序：ConnectException 是 SocketException 子类，必须先于它匹配
            is AdbInvalidPairingCodeException -> InvalidCode
            is SocketTimeoutException -> Timeout
            is ConnectException -> RefusedDeadPort
            is SocketException -> NotPairingService
            is SSLException -> TlsFailure
            else -> Unknown(e.message ?: e.javaClass.simpleName)
        }
    }
}
