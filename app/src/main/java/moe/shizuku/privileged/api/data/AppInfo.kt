package moe.shizuku.privileged.api.data

import android.graphics.drawable.Drawable

data class AppInfo(
    val packageName: String,
    val name: String,
    val icon: Drawable?,
    val state: Int,  // 0=unknown, 1=granted/running, 2=asking, -1=denied
    val uid: Int,
    /** 所属 Android 用户号：0=主用户，非 0 为双开/分身（如系统应用双开常用 999）。 */
    val userHandle: Int = 0
) {
    val isGranted: Boolean get() = state > 0
    val stateLabel: String
        get() = when (state) {
            1 -> "允许"
            2 -> "询问"
            -1 -> "拒绝"
            else -> "未知"
        }

    /** 是否双开/分身副本（非主用户）。 */
    val isClone: Boolean get() = userHandle != 0

    /** 分身标识文案；主用户返回空串，供副标题拼接。 */
    val profileLabel: String
        get() = if (userHandle != 0) "分身 · 用户 $userHandle" else ""
}
