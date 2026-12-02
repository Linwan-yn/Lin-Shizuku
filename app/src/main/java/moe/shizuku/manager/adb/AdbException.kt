package moe.shizuku.manager.adb

@Suppress("NOTHING_TO_INLINE")
inline fun adbError(message: Any): Nothing = throw AdbException(message.toString())

open class AdbException : Exception {

    constructor(message: String, cause: Throwable?) : super(message, cause)
    constructor(message: String) : super(message)
    constructor(cause: Throwable) : super(cause)
    constructor()
}

class AdbInvalidPairingCodeException : AdbException()

class AdbKeyException(cause: Throwable) : AdbException(cause)

/**
 * 配对加密/密钥材料/native 处理失败。
 *
 * 与「配对码错误」区分：解密为 null 既可能是配对码不对，也可能是
 * keying material 导出异常、Conscrypt 版本/native 错误；后者不该被提示成
 * 「配对码错误」误导用户反复重输正确码，单独归类由上层给出中性提示。
 */
class AdbPairingCryptoException : AdbException {
    constructor(message: String) : super(message)
    constructor(message: String, cause: Throwable?) : super(message, cause)
}

/** 配对 native 库（libadb）缺失、未加载或 ABI 不匹配。 */
class AdbNativeLibraryException : AdbException {
    constructor(message: String) : super(message)
    constructor(message: String, cause: Throwable?) : super(message, cause)
}
