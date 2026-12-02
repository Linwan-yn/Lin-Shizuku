package lin.server.grant

import android.Manifest
import android.content.pm.PackageManager
import android.provider.Settings
import rikka.hidden.compat.PermissionManagerApis
import lin.server.ServerConstants.MANAGER_APPLICATION_ID
import lin.server.util.Logger
import java.io.File

object ManagerGrantHelper {
    private val LOGGER = Logger("ManagerGrantHelper")

    /**
     * 当前进程是否可提权授予权限：uid=0（root），或系统里存在可执行 su。
     * 纯 shell(2000) 且无 su 时，shell 域无权授予 WRITE_SECURE_SETTINGS，
     * pm grant 必然 SecurityException，su 兜底也找不到二进制。
     */
    private fun canElevate(): Boolean {
        if (android.os.Process.myUid() == 0) return true
        return listOf("/system/bin/su", "/system/xbin/su", "/system/sbin/su", "/sbin/su")
            .any { runCatching { File(it).exists() }.getOrDefault(false) }
    }

    fun grantWriteSecureSettings(managerAppId: Int) {
        try {
            if (isGranted(managerAppId)) {
                LOGGER.i("Manager already has WRITE_SECURE_SETTINGS")
                return
            }

            // 1.1.6 降噪：shell 身份且无 root/su 时直接跳过——不再刷两轮必败的 pm grant
            // 与找不到二进制的 su 兜底。该权限只影响系统开关/无障碍/保活，不影响已建立的服务。
            if (!canElevate()) {
                LOGGER.w("无 root/su（shell 身份），跳过 WRITE_SECURE_SETTINGS 授予；不影响已建立的服务")
                return
            }

            LOGGER.i("Granting WRITE_SECURE_SETTINGS to manager...")
            var granted = false
            var lastResult = ""

            if (android.os.Process.myUid() == 0) {
                // root 域直接授予；以系统复核为准，不看 pm 退出码
                val (code, out) = execGrant(
                    "/system/bin/pm", "grant", MANAGER_APPLICATION_ID,
                    Manifest.permission.WRITE_SECURE_SETTINGS
                )
                lastResult = "exit=$code ${out.take(120)}"
                granted = isGranted(managerAppId)
            } else {
                // shell + 存在 su：跳过 shell 域必败的 pm grant，直接 su 提权授予
                val (code, out) = execGrant(
                    "/system/bin/su", "-c",
                    "/system/bin/pm grant $MANAGER_APPLICATION_ID ${Manifest.permission.WRITE_SECURE_SETTINGS}"
                )
                lastResult = "exit=$code ${out.take(120)}"
                granted = isGranted(managerAppId)
                if (!granted) LOGGER.w("su grant 未生效: exit=%d %s", code, out.take(120))
            }

            if (granted) LOGGER.i("WRITE_SECURE_SETTINGS grant completed")
            else LOGGER.w("WRITE_SECURE_SETTINGS grant 未生效: %s", lastResult)
        } catch (e: Throwable) {
            // 降级为 WARN 提示，不再以 E 级堆栈刷屏；授权失败不阻断已建立的服务
            LOGGER.w(e, "Failed to grant WRITE_SECURE_SETTINGS（非致命）")
        }
    }

    /** 当前是否已持有权限（授权后重新查询，避免只信退出码）。 */
    private fun isGranted(uid: Int): Boolean = try {
        PermissionManagerApis.checkPermission(
            Manifest.permission.WRITE_SECURE_SETTINGS, uid
        ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    /** 执行命令并取回退出码与合并输出（redirectErrorStream 防止读取死锁）。 */
    private fun execGrant(vararg cmd: String): Pair<Int, String> {
        val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText().trim()
        return process.waitFor() to out
    }

    fun grantAccessibilityService() {
        try {
            // 90ba：服务名必须与 AndroidManifest 实际注册的无障碍服务一致。
            // 旧值 .service.LinAccessibilityService 是不存在的类——写入后系统
            // 不会启用任何无障碍服务，「无障碍自启」配置开了也无效。
            val serviceName = "$MANAGER_APPLICATION_ID/.core.LinAccessibilityService"

            val process = Runtime.getRuntime().exec(
                arrayOf(
                    "settings", "get", "secure",
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            )
            val currentServices = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()

            val services = currentServices
                .split(":")
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "null" }
                .toMutableSet()

            if (services.contains(serviceName)) {
                LOGGER.i("Accessibility service already enabled")
                return
            }

            services.add(serviceName)
            val newServices = services.joinToString(":")

            LOGGER.i("Granting accessibility service...")
            Runtime.getRuntime().exec(
                arrayOf(
                    "settings", "put", "secure",
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    newServices
                )
            ).waitFor()
            Runtime.getRuntime().exec(
                arrayOf(
                    "settings", "put", "secure",
                    "accessibility_enabled",
                    "1"
                )
            ).waitFor()
            LOGGER.i("Accessibility service granted")
        } catch (e: Throwable) {
            LOGGER.e(e, "Failed to grant accessibility service")
        }
    }
}
