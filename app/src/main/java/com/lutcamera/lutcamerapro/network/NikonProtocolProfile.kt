package com.lutcamera.lutcamerapro.network

/**
 * 按机身型号分派的协议档案。
 *
 * 尼康不同代、不同机身的 PTP 行为并不一致，差异不在「解析格式」而在几条关键命令：
 * 有的机型拒绝空参数 AdvancedTransfer（0x9010 → 0x2006），有的只认旧取景取图命令
 * （0x9203 而非 0x9428），有的根本不接受「全部存储」式的句柄请求。把这些差异集中成
 * 一份可查的档案，协议路径只按档案走，就不用在代码里到处 `startsWith("Z 30")`。
 *
 * 重要原则：**没有真机证据的机型，一律落到 [GENERIC]**。通用档案就是当前线上行为，
 * 新增档案必须有日志或抓包支撑，并在 [NikonProtocolProfile.note] 里写明依据，
 * 否则宁可不加。
 */
enum class TransferPolicy {
    /**
     * 按需发 0x9010。当前实现因 Z 6Ⅱ 日志实证的「超时后响应错位」已全局停发，
     * 这个值只保留档案语义，方便以后有真机证据时单独放开某台机型。
     */
    AUTO,

    /** 空参数 0x9010 实测被拒（0x2006），直接跳过，不占队列。 */
    SKIP_NO_PARAM
}

enum class LiveViewFrameOp {
    /** 先 0x9428（GetLiveViewImageEx），失败回落 0x9203。Z 系默认。 */
    EX_THEN_LEGACY,

    /** 直接用 0x9203，不发 0x9428。老机身/单反只认这一条。 */
    LEGACY_ONLY
}

/**
 * 一台机型的协议行为。字段都是「开关」而非实现，真正的命令逻辑仍在 NikonPtpClient，
 * 这样档案表可以被单测覆盖，也不会把协议细节散落到 UI 层。
 */
data class NikonProtocolProfile(
    val id: String,
    val label: String,
    /** 用于匹配的归一化机型片段（小写、去空格下划线）。 */
    val tokens: List<String>,
    val transfer: TransferPolicy = TransferPolicy.AUTO,
    val liveViewFrame: LiveViewFrameOp = LiveViewFrameOp.EX_THEN_LEGACY,
    /** 是否接受 0x1007(-1,0,0) 一次拿全部句柄；不接受时仍会回落到逐目录枚举。 */
    val fastStorageHandles: Boolean = true,
    /** 依据：哪台机、什么固件、什么日志/抓包得出的结论。 */
    val note: String = ""
) {
    /** 是否就是通用档案：界面/诊断用它区分「专用协议」和「按通用走」。 */
    val isGeneric: Boolean get() = id == NikonProtocols.GENERIC.id

    /** 取景循环从哪条命令开始，避免两个客户端各写一份。 */
    val firstLiveViewOpcode: Int
        get() = when (liveViewFrame) {
            LiveViewFrameOp.LEGACY_ONLY -> 0x9203
            LiveViewFrameOp.EX_THEN_LEGACY -> 0x9428
        }

    /** 档案是否允许尝试 0x9428；LEGACY_ONLY 的机身不升级命令，免得反复被拒。 */
    val allowsExtendedLiveView: Boolean
        get() = liveViewFrame == LiveViewFrameOp.EX_THEN_LEGACY
}

object NikonProtocols {

    /** 默认档案 = 线上一直跑的行为。任何未登记机型都用它。 */
    val GENERIC = NikonProtocolProfile(
        id = "generic",
        label = "通用尼康 PTP",
        tokens = emptyList(),
        note = "未登记机型：按当前已验证的通用路径执行（0x9010 已因错位风险全局停发、0x9428 优先并失败回落 0x9203、先试全域句柄）"
    )

    private val profiles: List<NikonProtocolProfile> = listOf(
        NikonProtocolProfile(
            id = "z30",
            label = "Z 30",
            tokens = listOf("z30"),
            transfer = TransferPolicy.SKIP_NO_PARAM,
            note = "Z 30 上空参数 0x9010 实测返回 0x2006（InvalidParameter），见 1.2.x 日志 ADVANCED_TRANSFER"
        ),
        NikonProtocolProfile(
            id = "dslr-usb",
            label = "D6 / D780 / D810 / D850（单反，USB PTP）",
            tokens = listOf("d6", "d780", "d810", "d850"),
            liveViewFrame = LiveViewFrameOp.LEGACY_ONLY,
            note = "单反没有 0x9428（GetLiveViewImageEx）；USB PTP 取景只认 0x9203。D810/D850 的 RAW/JPEG 组合码也不同"
        ),
        NikonProtocolProfile(
            id = "nikon1",
            label = "Nikon 1 / COOLPIX 老机身",
            tokens = listOf("j5", "j4", "j3", "s2", "s1", "aw1", "coolpix", "p900", "p7800"),
            liveViewFrame = LiveViewFrameOp.LEGACY_ONLY,
            fastStorageHandles = false,
            note = "一代无线栈机型不实现 0x9428；取景与句柄请求都按最保守路径走"
        )
    )

    /** 罗马数字写法 → PTP 数字写法。必须长别名先匹配，避免 `z6ii` 抢走 `z6iii`。 */
    private val romanAliases = listOf(
        "z50ii" to "z502",
        "z5iic" to "z52",
        "z5ii" to "z52",
        "z6iii" to "z63",
        "z6ii" to "z62",
        "z7ii" to "z72"
    )

    /** 机型名归一：`Z 6_2 · V1.70` → `z62v170`，`Z50II` → `z502`。 */
    private fun normalize(model: String): String {
        var key = model.lowercase()
            .removePrefix("nikon")
            .filter { it.isLetterOrDigit() }
        romanAliases.sortedByDescending { it.first.length }
            .firstOrNull { (alias, _) -> key.contains(alias) }
            ?.let { (alias, id) -> key = key.replace(alias, id) }
        return key
    }

    /**
     * 片段匹配必须落在数字边界上，否则 `z5` 会把 `z50`、`z502` 抢走，
     * `d6` 会把 `d610`、`d600` 混在一起。
     *
     * 只检查 token 后面的字符：`Nikon 1 J5` 归一成 `1j5`，`j5` 前面是系列号 `1`，
     * 不应该因此漏掉这台机器；真正会认错机型的是后面紧跟数字的情况。
     */
    private fun containsToken(key: String, token: String): Boolean {
        var start = key.indexOf(token)
        while (start >= 0) {
            val after = if (start + token.length < key.length) key[start + token.length] else null
            if (after == null || !after.isDigit()) return true
            start = key.indexOf(token, start + 1)
        }
        return false
    }

    /**
     * 解析机型对应档案。返回的一定非空：识别不出就走 [GENERIC]，
     * 调用方不需要再写 `?:` 兜底。
     */
    fun of(model: String?): NikonProtocolProfile {
        if (model.isNullOrBlank()) return GENERIC
        val key = normalize(model)
        if (key.isBlank()) return GENERIC
        // 长片段优先，避免 z5 抢 z50、d6 抢 d780 这类前缀包含
        return profiles
            .mapNotNull { p ->
                val hit = p.tokens.filter { containsToken(key, it) }.maxByOrNull { it.length }
                if (hit == null) null else p to hit.length
            }
            .maxByOrNull { it.second }
            ?.first
            ?: GENERIC
    }
}
