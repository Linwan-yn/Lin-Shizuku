package lin.server.binder

import android.content.IContentProvider
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcelable
import com.lin.api.BinderContainer
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.DeviceIdleControllerApis
import lin.server.ServerConstants.MANAGER_APPLICATION_ID
import lin.server.api.IContentProviderUtils
import lin.server.shizuku.ShizukuApiConstants
import lin.server.shizuku.ShizukuServiceIntercept
import lin.server.util.Logger

object BinderDistributor {
    private val LOGGER = Logger("BinderDistributor")

    /**
     * 管理器进程死亡/尚未就绪、系统服务代理为空时的瞬态异常：
     * 代理空指针、Binder 已失效、凭据存储未解锁。这类属启动/死亡窗口预期情况，
     * 降级为单行 W 日志，不打印整段堆栈；其余未预期错误仍按 E 级附堆栈上报。
     */
    private fun isTransientProxyError(tr: Throwable): Boolean = when (tr) {
        is NullPointerException,
        is DeadObjectException,
        is IllegalStateException -> true
        else -> false
    }

    fun sendBinderToManager(binder: Binder?) {
        sendBinderToManager(binder, 0)
    }

    fun sendBinderToManager(binder: Binder?, userId: Int) {
        sendBinderInternal(
            packageName = MANAGER_APPLICATION_ID,
            userId = userId,
            providerSuffix = ".lin",
            extraKey = "moe.shizuku.privileged.api.intent.extra.BINDER",
            binderContainer = BinderContainer(binder),
            logPrefix = "",
            retry = true,
            onRetry = { sendBinderToManager(binder, userId, retry = false) }
        )
    }

    private fun sendBinderToManager(binder: Binder?, userId: Int, retry: Boolean): Boolean {
        return sendBinderInternal(
            packageName = MANAGER_APPLICATION_ID,
            userId = userId,
            providerSuffix = ".lin",
            extraKey = "moe.shizuku.privileged.api.intent.extra.BINDER",
            binderContainer = BinderContainer(binder),
            logPrefix = "",
            retry = retry,
            onRetry = { sendBinderToManager(binder, userId, retry = false) }
        )
    }

    fun sendBinderToUserApp(
        binder: Binder?,
        packageName: String?,
        userId: Int,
        retry: Boolean = true
    ): Boolean {
        return sendBinderInternal(
            packageName = packageName,
            userId = userId,
            providerSuffix = ".lin",
            extraKey = "moe.shizuku.privileged.api.intent.extra.BINDER",
            binderContainer = BinderContainer(binder),
            logPrefix = "",
            retry = retry,
            onRetry = { sendBinderToUserApp(binder, packageName, userId, false) }
        )
    }

    fun sendShizukuBinderToUserApp(
        shizukuIntercept: ShizukuServiceIntercept?,
        packageName: String?,
        userId: Int,
        retry: Boolean = true
    ): Boolean {
        if (shizukuIntercept == null || packageName == null) return false

        return sendBinderInternal(
            packageName = packageName,
            userId = userId,
            providerSuffix = ".shizuku",
            extraKey = ShizukuApiConstants.EXTRA_BINDER,
            binderContainer = moe.shizuku.api.BinderContainer(shizukuIntercept.asBinder()),
            logPrefix = "Shizuku ",
            retry = retry,
            onRetry = { sendShizukuBinderToUserApp(shizukuIntercept, packageName, userId, false) }
        )
    }

    private fun sendBinderInternal(
        packageName: String?,
        userId: Int,
        providerSuffix: String,
        extraKey: String,
        binderContainer: Parcelable,
        logPrefix: String,
        retry: Boolean,
        onRetry: (() -> Boolean)?
    ): Boolean {
        if (packageName == null) return false

        try {
            DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(
                packageName, 30_000L, userId, 316, "shell"
            )
            LOGGER.v("已将用户 %d 的 %s 加入省电临时白名单 30 秒", userId, packageName)
        } catch (tr: Throwable) {
            if (isTransientProxyError(tr)) {
                LOGGER.w("加入省电临时白名单暂不可用（%s: %s）: %s", tr.javaClass.simpleName, tr.message, packageName)
            } else {
                LOGGER.e(tr, "将用户 %d 的 %s 加入省电临时白名单失败", userId, packageName)
            }
        }

        val name = "$packageName$providerSuffix"
        var provider: IContentProvider? = null
        val token: IBinder? = null

        try {
            provider = ActivityManagerApis.getContentProviderExternal(name, userId, token, name)
            if (provider == null) {
                LOGGER.e("%sProvider 为 null：%s，userId=%d", logPrefix, name, userId)
                return false
            }
            if (!provider.asBinder().pingBinder()) {
                LOGGER.e("%sProvider 已失效：%s，userId=%d", logPrefix, name, userId)
                if (retry && onRetry != null) {
                    LOGGER.w("准备重试向用户 %d 的 %s 发送 %sBinder", userId, packageName, logPrefix)
                    Thread.sleep(300)
                    return onRetry.invoke()
                }
                return false
            }

            val extra = Bundle()
            extra.putParcelable(extraKey, binderContainer)

            val reply = IContentProviderUtils.callCompat(provider, null, name, "sendBinder", null, extra)
            if (reply != null) {
                LOGGER.i("已向用户 %d 的应用 %s 发送 %sBinder", userId, packageName, logPrefix)
                return true
            }

            LOGGER.w("向用户 %d 的应用 %s 发送 %sBinder 失败：Provider 返回 null", userId, packageName, logPrefix)
            if (retry && onRetry != null) {
                LOGGER.w("准备重试向用户 %d 的应用 %s 发送 %sBinder", userId, packageName, logPrefix)
                Thread.sleep(300)
                return onRetry.invoke()
            }
            return false
        } catch (tr: Throwable) {
            if (isTransientProxyError(tr)) {
                LOGGER.w("发送 %sBinder 暂不可用（%s: %s）: %s", logPrefix, tr.javaClass.simpleName, tr.message, packageName)
            } else {
                LOGGER.e(tr, "向用户 %d 的应用 %s 发送 %sBinder 失败", userId, packageName, logPrefix)
            }
            return false
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(name, token)
                } catch (tr: Throwable) {
                    LOGGER.w(tr, "移除 ContentProvider 失败：%s", name)
                }
            }
        }
    }
}
