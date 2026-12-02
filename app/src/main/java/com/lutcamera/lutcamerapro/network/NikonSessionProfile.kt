package com.lutcamera.lutcamerapro.network

/** PTP/IP 的两种会话角色。相机端菜单决定实际权限，这里只描述连接层的预期。 */
enum class NikonSessionRole(val label: String) {
    SMART_DEVICE("智能设备会话"),
    COMPUTER("电脑受限会话")
}

/**
 * 一次 Wi‑Fi PTP/IP 连接的会话计划。
 *
 * 官方 App 在 SmartDevice 会话里用 5 秒握手预算，在 Computer 会话里给 60 秒；
 * 本应用不照搬这两个数字（旧 Z 的 AP 切服务本来就慢，5 秒会制造误判），
 * 只把「预期角色」和「initiator 名称」带进握手，真实权限仍以相机回的操作码为准。
 */
data class NikonSessionPlan(
    val role: NikonSessionRole,
    val initiatorName: String,
    /** 为什么选这个角色，写诊断日志和界面提示用。 */
    val reason: String
) {
    val expectedRestricted: Boolean get() = role == NikonSessionRole.COMPUTER
    val label: String get() = role.label

    companion object {
        /**
         * initiator 名称固定沿用应用已有的 PTP 身份 `LutCameraPro`。
         *
         * 官方 App 在两种会话里会使用不同的客户端标识，但那些标识属于别的应用。
         * 这里不冒用，也不为了区分会话去改自己的名字：
         * 相机按 host UUID 认已配对设备，名称变化会让机身「已配对设备」列表出现陌生条目。
         * 会话角色只影响连接层是否尝试解锁，实际权限仍以相机回的操作码为准。
         */
        fun forRole(role: NikonSessionRole, reason: String): NikonSessionPlan =
            NikonSessionPlan(
                role = role,
                initiatorName = "LutCameraPro",
                reason = reason
            )

        fun smartDevice(reason: String): NikonSessionPlan =
            forRole(NikonSessionRole.SMART_DEVICE, reason)

        fun computer(reason: String): NikonSessionPlan =
            forRole(NikonSessionRole.COMPUTER, reason)
    }
}
