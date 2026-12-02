package lin.server.communication

import android.os.Binder
import android.system.Os
import lin.LinApiConstants
import lin.server.ClientManager
import lin.server.ConfigManager
import lin.server.util.Logger
import lin.server.util.OsUtils
import lin.server.util.UserHandleCompat.getAppId

class PermissionEnforcer(
    private val clientManager: ClientManager,
    private val configManager: ConfigManager,
    private val managerAppId: Int
) {
    companion object {
        private val LOGGER = Logger("PermissionEnforcer")
    }

    fun isManager(caller: CallerContext): Boolean = getAppId(caller.uid) == managerAppId

    fun isSelf(caller: CallerContext): Boolean = caller.uid == OsUtils.uid || caller.pid == Os.getpid()

    /** 调用方描述：包名集合仅在被拒/告警路径触达懒解析，放行路径不产生 PackageManager 查询。 */
    private fun describe(caller: CallerContext): String {
        val pkgs = caller.packages.joinToString(",")
        return "pid=${caller.pid}, uid=${caller.uid}, packages=[$pkgs]"
    }

    fun hasPermission(
        caller: CallerContext,
        permission: String = LinApiConstants.PERMISSION_LIN
    ): Boolean {
        if (isSelf(caller) || isManager(caller)) return true

        val clientRecord = clientManager.findClient(caller.uid, caller.pid) ?: return false

        if (LinApiConstants.isRuntimePermission(permission)) {
            // 会话允许位 + 仅此一次单次标记，任一命中即放行；与 PermissionChecker /
            // attach 握手放行口径保持一致，避免单次授权在本道前置闸被误拒。
            return clientRecord.allowedMap[permission] == true ||
                clientRecord.onetimeMap[permission] == true
        }

        // 90bp：非 runtime 权限走无锁只读缓存（getPermissionFlag），避免高频 Binder 调用阻塞配置锁
        return configManager.getPermissionFlag(caller.uid, permission) == ConfigManager.FLAG_GRANTED
    }

    fun enforceManager(caller: CallerContext, func: String) {
        if (isSelf(caller) || isManager(caller)) return

        val msg = "Permission Denial: $func from ${describe(caller)} is not manager"
        LOGGER.w(msg)
        throw SecurityException(msg)
    }

    fun enforcePermission(
        caller: CallerContext,
        func: String,
        permission: String = LinApiConstants.PERMISSION_LIN
    ) {
        if (isSelf(caller) || isManager(caller)) return

        val clientRecord = clientManager.findClient(caller.uid, caller.pid)
        if (clientRecord == null) {
            val msg = "Permission Denial: $func from ${describe(caller)} is not an attached client"
            LOGGER.w(msg)
            throw SecurityException(msg)
        }

        // 登记包名与当前 uid 实际包名集合交叉核验：不一致仅告警不阻断，
        // 兼容多包名应用、重装换包名、客户端记录缓存边界等场景，避免误杀已授权应用。
        if (caller.packages.isNotEmpty() && !caller.packages.contains(clientRecord.packageName)) {
            LOGGER.w("客户端记录包名 %s 不在 uid %d 实际包名集合 %s 中（%s）",
                clientRecord.packageName, caller.uid, caller.packages, func)
        }

        if (clientRecord.allowedMap[permission] != true &&
            clientRecord.onetimeMap[permission] != true
        ) {
            val msg = "Permission Denial: $func from ${describe(caller)} requires permission $permission"
            LOGGER.w(msg)
            throw SecurityException(msg)
        }
    }
}
