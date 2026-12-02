package lin.server

import android.os.IBinder.DeathRecipient
import android.os.RemoteException
import com.lin.server.ILinApplication
import moe.shizuku.server.IShizukuApplication
import lin.LinApiConstants.PERMISSION_LIN
import lin.server.util.Logger
import java.util.concurrent.ConcurrentHashMap

open class ClientManager(
    val configManager: ConfigManager
) {
    private val clientsByKey = ConcurrentHashMap<Long, ClientRecord>()
    private val clientsByUid = ConcurrentHashMap<Int, MutableSet<ClientRecord>>()

    private fun makeKey(uid: Int, pid: Int): Long = (uid.toLong() shl 32) or (pid.toLong() and 0xFFFFFFFFL)

    fun findClients(uid: Int): List<ClientRecord> = clientsByUid[uid]?.toList() ?: emptyList()

    fun allClients(): List<ClientRecord> = clientsByKey.values.toList()

    fun findClient(uid: Int, pid: Int): ClientRecord? = clientsByKey[makeKey(uid, pid)]

    private fun addToMaps(record: ClientRecord) {
        clientsByKey[makeKey(record.uid, record.pid)] = record
        clientsByUid.getOrPut(record.uid) { ConcurrentHashMap.newKeySet() }.add(record)
    }

    private fun removeFromMaps(record: ClientRecord) {
        clientsByKey.remove(makeKey(record.uid, record.pid))
        clientsByUid[record.uid]?.remove(record)
        // 移除即失效：清空会话内允许位与单次授权标记，避免死亡通知丢失后残留记录
        // 被新进程复用时携带旧的放行状态（仅此一次跨进程仍放行的漏洞）。
        record.allowedMap.clear()
        record.onetimeMap.clear()
    }

    fun getOrCreateClient(uid: Int, pid: Int, packageName: String, apiVersion: Int = 0): ClientRecord {
        findClient(uid, pid)?.let { return it }

        val record = ClientRecord(uid, pid, null, packageName, apiVersion)

        configManager.find(uid)?.let { entry ->
            for (permission in entry.permissions) {
                record.allowedMap[permission.key] = permission.value == ConfigManager.FLAG_GRANTED
            }
        }

        addToMaps(record)
        LOGGER.i("创建 Shizuku 客户端记录: uid=%d, pid=%d, package=%s", uid, pid, packageName)
        return record
    }

    fun attachShizukuApplication(uid: Int, pid: Int, application: IShizukuApplication, packageName: String, apiVersion: Int = 0): ClientRecord {
        val record = getOrCreateClient(uid, pid, packageName, apiVersion)
        // 1.1.2：客户端重发 attach 事务时，同一 binder 会被重复挂死亡回调，
        // 日志里同一 pid 的「Shizuku 客户端死亡」会打印两遍（还会重复移除记录）。
        // 已经挂过同一个 binder 就直接复用，不再重复 linkToDeath。
        val alreadyLinked = runCatching {
            record.shizukuApplication?.asBinder() === application.asBinder()
        }.getOrDefault(false)
        if (alreadyLinked) return record
        record.shizukuApplication = application

        try {
            application.asBinder().linkToDeath({
                LOGGER.i("Shizuku 客户端死亡: uid=%d, pid=%d", uid, pid)
                record.shizukuApplication = null
                if (record.client == null) {
                    removeFromMaps(record)
                }
            }, 0)
        } catch (e: RemoteException) {
            LOGGER.w(e, "attachShizukuApplication: linkToDeath 失败")
        }

        LOGGER.i("附加 Shizuku 应用: uid=%d, pid=%d", uid, pid)
        return record
    }

    @JvmOverloads
    fun requireClient(
        callingUid: Int,
        callingPid: Int,
        requiresPermission: Boolean = false
    ): ClientRecord {
        val clientRecord = findClient(callingUid, callingPid)
            ?: throw IllegalStateException("非已连接的客户端").also {
                LOGGER.w("Caller (uid %d, pid %d) is not an attached client", callingUid, callingPid)
            }
        if (requiresPermission && clientRecord.allowedMap[PERMISSION_LIN] != true) {
            throw SecurityException("调用者没有权限")
        }
        return clientRecord
    }

    fun addClient(
        uid: Int,
        pid: Int,
        client: ILinApplication,
        packageName: String,
        apiVersion: Int,
        isManager: Boolean = false
    ): ClientRecord? {
        val clientRecord = ClientRecord(uid, pid, client, packageName, apiVersion)

        if (isManager) {
            // 管理器自身不进持久授权表：attach 层对管理器豁免权限校验，自身也不该出现在
            // 授权列表、不该被改成询问/拒绝。顺带清理历史版本误落的自身条目。
            configManager.remove(uid)
            LOGGER.i("管理器 attach，跳过持久配置: uid=%d, package=%s", uid, packageName)
        } else {
            val oldConfig = configManager.findOldConfigByPackageName(uid, packageName)
            if (oldConfig != null) {
                val (oldUid, _) = oldConfig
                LOGGER.i("检测到应用重装: %s 的 UID 从 %d 变为 %d，删除旧配置并创建新配置", packageName, oldUid, uid)
                configManager.remove(oldUid)
            }

            var entry = configManager.find(uid)
            if (entry == null) {
                LOGGER.i("为新 UID 创建配置: uid=%d, package=%s", uid, packageName)
                configManager.createConfigWithAllPermissions(uid, packageName)
                entry = configManager.find(uid)
            }

            LOGGER.i("addClient: uid=%d, pid=%d, package=%s, configEntry=%s",
                uid, pid, packageName, if (entry != null) "found" else "null")
            if (entry != null) {
                LOGGER.i("加载权限配置: uid=%d, permissions=%s", uid, entry.permissions.toString())
                for (permission in entry.permissions) {
                    clientRecord.allowedMap[permission.key] = permission.value == ConfigManager.FLAG_GRANTED
                }
            } else {
                LOGGER.w("未找到 uid=%d 的配置条目，需要重新申请权限", uid)
            }
        }
        LOGGER.i("客户端记录创建完成: uid=%d, allowedMap=%s", uid, clientRecord.allowedMap.toString())

        val binder = client.asBinder()
        val deathRecipient = DeathRecipient {
            LOGGER.i("客户端死亡回调: uid=%d, pid=%d, package=%s", uid, pid, packageName)
            removeFromMaps(clientRecord)
        }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (e: RemoteException) {
            LOGGER.w(e, "addClient: linkToDeath 失败")
            return null
        }

        addToMaps(clientRecord)
        LOGGER.i("客户端记录已添加: uid=%d, pid=%d, 当前客户端总数=%d", uid, pid, clientsByKey.size)
        return clientRecord
    }

    companion object {
        protected val LOGGER: Logger = Logger("ClientManager")
    }
}
