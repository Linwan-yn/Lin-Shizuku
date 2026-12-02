package lin.server.communication

import android.os.Binder
import rikka.hidden.compat.PackageManagerApis
import lin.server.util.UserHandleCompat.getUserId

/**
 * Binder 调用方上下文。
 *
 * uid/pid 取自内核可信的 [Binder.getCallingUid] / [Binder.getCallingPid]；
 * [packages] 为首次访问时经 PackageManager 懒解析得到的 uid 关联包名集合，
 * 仅用于审计日志与包名一致性核验——解析失败降级为空列表，
 * 不参与放行/拒绝判定，鉴权仍以 uid + 客户端记录 + 授权表双路径为准。
 */
data class CallerContext(
    val uid: Int,
    val pid: Int
) {
    val userId: Int = getUserId(uid)

    val packages: List<String> by lazy {
        runCatching {
            PackageManagerApis.getPackagesForUidNoThrow(uid).toList()
        }.getOrDefault(emptyList())
    }

    /** 主包名（集合首个），无关联包名时为 null。 */
    val packageName: String? get() = packages.firstOrNull()

    companion object {
        fun fromBinder() = CallerContext(
            uid = Binder.getCallingUid(),
            pid = Binder.getCallingPid()
        )
    }
}
