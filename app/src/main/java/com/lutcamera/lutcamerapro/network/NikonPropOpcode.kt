package com.lutcamera.lutcamerapro.network

/**
 * Nikon 设备属性的 opcode 路由。
 *
 * Nikon 的属性码有两段：
 * - `0x0000..0xFFFF`：标准 PTP，`0x1014/15/16`；
 * - `0x10000..0x1FFFF`（例如 `0x1D005` 主体侦测、`0x1D032` 高频防闪）：
 *   必须走 `0x943A/943B/943C`。
 *
 * 旧代码把属性码统一 `toShort()`，`0x1D005` 会被截成 `0xD005`，
 * 读到的其实是另一个属性或直接 `0x2010`。这层路由就是为了避免再次截断。
 */
internal object NikonPropOpcode {

    const val DESC_STANDARD = 0x1014
    const val READ_STANDARD = 0x1015
    const val WRITE_STANDARD = 0x1016

    const val DESC_EX = 0x943A
    const val READ_EX = 0x943B
    const val WRITE_EX = 0x943C

    fun needsExtended(code: Int): Boolean = code > 0xFFFF

    fun desc(code: Int): Int = if (needsExtended(code)) DESC_EX else DESC_STANDARD

    fun read(code: Int): Int = if (needsExtended(code)) READ_EX else READ_STANDARD

    fun write(code: Int): Int = if (needsExtended(code)) WRITE_EX else WRITE_STANDARD

    /**
     * 标准 PTP 的参数只带低 16 位；扩展 opcode 才需要完整 32 位。
     * `0x1D005` 这类码不能先 `toShort()` 再传回来。
     */
    fun param(code: Int): Int = if (needsExtended(code)) code else code and 0xFFFF
}
