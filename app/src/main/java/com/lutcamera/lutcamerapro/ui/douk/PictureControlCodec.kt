package com.lutcamera.lutcamerapro.ui.douk

import android.graphics.Bitmap
import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 尼康自定义优化校准（Picture Control）配方。
 *
 * 真机验证（Z 50II / V1.11）后的结论：
 *  - 自定义槽 itemCode 0xC9..0xD1 对应 C-1..C-9；
 *  - 写入必须 614 字节完整配方，36 字节「仅参数」形态对空槽一律 0x201D；
 *  - 614 字节里 0x066 起 512 字节是 256 × u16 大端曲线（0..32767），这是成像真值；
 *  - 0x018..0x01E 是快速锐化/锐化/中等锐化/清晰度/对比度/亮度/饱和度。
 * 有了曲线时对比度、亮度会被机身禁用，所以恒写 0。
 *
 * 本文件只做「风格 → 614 字节」的换算，不碰相机通信。
 */
data class PictureControlParams(
    val quickSharp: Float = 0f,
    val sharp: Float = 0f,
    val midSharp: Float = 0f,
    val clarity: Float = 0f,
    val contrast: Float = 0f,
    val brightness: Float = 0f,
    val saturation: Float = 0f
)

data class PictureControl(
    /** 相机上显示的名字，只允许 ASCII，最长 19 字符 */
    val name: String,
    /** 256 点曲线，值域 0..1，从暗到亮 */
    val curve: FloatArray,
    val params: PictureControlParams = PictureControlParams(),
    val family: Int = PictureControlCodec.FAMILY_DEFAULT,
    /** 来源说明，仅用于界面展示，不写进相机 */
    val origin: String = ""
) {
    fun toPayload(): ByteArray = PictureControlCodec.build(name, curve, params, family)
}

internal object PictureControlCodec {

    const val PAYLOAD_SIZE = 614
    const val LUT_OFFSET = 0x066
    const val LUT_POINTS = 256
    const val LUT_MAX = 32767
    private const val NAME_OFFSET = 0x002
    private const val NAME_LEN = 20
    const val FAMILY_DEFAULT = 0x05

    /** 参数偏移与步长（真机回读定位），顺序与机身菜单一致。 */
    private val paramOffset = linkedMapOf(
        "quickSharp" to 0x018,
        "sharp" to 0x019,
        "midSharp" to 0x01A,
        "clarity" to 0x01B,
        "contrast" to 0x01C,
        "brightness" to 0x01D,
        "saturation" to 0x01E
    )
    private val paramStep = mapOf(
        "quickSharp" to 1.0f,
        "sharp" to 0.25f,
        "midSharp" to 0.25f,
        "clarity" to 0.25f,
        "contrast" to 0.25f,
        "brightness" to 0.25f,
        "saturation" to 0.25f
    )

    // ===== 组装 =====

    fun build(
        name: String,
        curve: FloatArray,
        params: PictureControlParams = PictureControlParams(),
        family: Int = FAMILY_DEFAULT
    ): ByteArray {
        val p = ByteArray(PAYLOAD_SIZE)
        p[0x000] = 0x02
        p[0x001] = 0x00
        // 名称：ASCII 大写，NUL 补齐
        val safe = asciiName(name).toByteArray(Charsets.US_ASCII)
        for (i in safe.indices) if (i < NAME_LEN) p[NAME_OFFSET + i] = safe[i]
        // 参数区：有自定义曲线时对比度/亮度机身禁用，这里恒 0
        p[paramOffset["quickSharp"]!!] = encode(params.quickSharp, "quickSharp")
        p[paramOffset["sharp"]!!] = encode(params.sharp, "sharp")
        p[paramOffset["midSharp"]!!] = encode(params.midSharp, "midSharp")
        p[paramOffset["clarity"]!!] = encode(params.clarity, "clarity")
        p[paramOffset["contrast"]!!] = 0
        p[paramOffset["brightness"]!!] = 0
        p[paramOffset["saturation"]!!] = encode(params.saturation, "saturation")
        // 标志位与机型标记
        p[0x023] = 0x01
        p[0x024] = 'I'.code.toByte()
        p[0x025] = '0'.code.toByte()
        p[0x027] = 0xFF.toByte()
        p[0x029] = 0xFF.toByte()
        p[0x02A] = 0x01
        p[0x02B] = 0x0F
        p[0x02C] = family.toByte()
        // 4 组控制点（只影响机身 LCD 画曲线）
        val xs = intArrayOf(51, 102, 153, 204)
        for (i in xs.indices) {
            val t = xs[i] / 255.0
            val y = curveAt(curve, t)
            p[0x02F + i * 2] = xs[i].toByte()
            p[0x02F + i * 2 + 1] = (y * 255.0).roundToInt().coerceIn(0, 255).toByte()
        }
        // 512 字节 LUT
        var off = LUT_OFFSET
        for (i in 0 until LUT_POINTS) {
            val v = (curveAt(curve, i / 255.0) * LUT_MAX).roundToInt().coerceIn(0, LUT_MAX)
            p[off] = ((v shr 8) and 0xFF).toByte()
            p[off + 1] = (v and 0xFF).toByte()
            off += 2
        }
        return p
    }

    fun encode(value: Float, key: String): Byte {
        val step = paramStep[key] ?: 0.25f
        val v = (value / step).roundToInt() and 0xFF
        return v.toByte()
    }

    fun decode(raw: Int): Float {
        val v = if (raw > 127) raw - 256 else raw
        return v.toFloat()
    }

    /** 解析一份 614 字节配方（读回校验与界面展示都走它）。 */
    fun parse(bytes: ByteArray): PictureControl? {
        if (bytes.size < PAYLOAD_SIZE) return null
        val name = buildString {
            for (i in 0 until NAME_LEN) {
                val b = bytes[NAME_OFFSET + i].toInt() and 0xFF
                if (b == 0) break
                if (b in 0x20..0x7E) append(b.toChar()) else break
            }
        }
        val curve = FloatArray(LUT_POINTS)
        for (i in 0 until LUT_POINTS) {
            val hi = bytes[LUT_OFFSET + i * 2].toInt() and 0xFF
            val lo = bytes[LUT_OFFSET + i * 2 + 1].toInt() and 0xFF
            curve[i] = ((hi shl 8) or lo) / LUT_MAX.toFloat()
        }
        val params = PictureControlParams(
            quickSharp = decode(bytes[0x018].toInt() and 0xFF),
            sharp = decode(bytes[0x019].toInt() and 0xFF),
            midSharp = decode(bytes[0x01A].toInt() and 0xFF),
            clarity = decode(bytes[0x01B].toInt() and 0xFF),
            contrast = decode(bytes[0x01C].toInt() and 0xFF),
            brightness = decode(bytes[0x01D].toInt() and 0xFF),
            saturation = decode(bytes[0x01E].toInt() and 0xFF)
        )
        return PictureControl(name, curve, params, bytes[0x02C].toInt() and 0xFF, "机身配方")
    }

    /**
     * 机身内置优化校准（itemCode 1..11）真机只回 36 字节的索引与名称，不含 614 的曲线段，
     * 拿不到官方曲线。这里按各档的取向给一条 App 侧的近似曲线当底子（界面上会标「近似」），
     * 黑白三档（单色 / 平直单色 / 深色调单色）没法用色彩曲线表达，返回 null。
     */
    fun approximateBuiltin(item: Int, cameraName: String? = null): PictureControl? {
        val spec = when (item) {
            1 -> floatArrayOf(0f, 12f, 0f)
            2 -> floatArrayOf(0f, 0f, -15f)
            3 -> floatArrayOf(0f, 32f, 45f)
            5 -> floatArrayOf(2f, 14f, 10f)
            6 -> floatArrayOf(0f, 26f, 22f)
            7 -> floatArrayOf(0f, 0f, 0f)
            8 -> floatArrayOf(0f, 10f, 0f)
            0x0B -> floatArrayOf(3f, 18f, 14f)
            else -> return null
        }
        val ascii = cameraName?.takeIf { it.isNotBlank() }?.let { asciiName(it) } ?: asciiName("BUILTIN$item")
        val pc = fromLook(ascii, spec[0], spec[1], spec[2], 0f)
        val extra = when (item) {
            6 -> pc.params.copy(sharp = 0.5f, clarity = 0.5f)
            5, 0x0B -> pc.params.copy(sharp = -0.25f)
            else -> pc.params
        }
        return pc.copy(params = extra, origin = "内置近似")
    }

    /** 读回校验：只比 LUT 段与名字，参数区按相机自己的取整规则解释。 */
    fun sameCurve(a: ByteArray, b: ByteArray, tolerance: Int = 0): Boolean {
        if (a.size < PAYLOAD_SIZE || b.size < PAYLOAD_SIZE) return false
        for (i in 0 until LUT_POINTS) {
            val va = ((a[LUT_OFFSET + i * 2].toInt() and 0xFF) shl 8) or (a[LUT_OFFSET + i * 2 + 1].toInt() and 0xFF)
            val vb = ((b[LUT_OFFSET + i * 2].toInt() and 0xFF) shl 8) or (b[LUT_OFFSET + i * 2 + 1].toInt() and 0xFF)
            if (kotlin.math.abs(va - vb) > tolerance) return false
        }
        return true
    }

    /** 空槽判定：读回的 36 字节全零就是没内容。 */
    fun isEmptySlot(bytes: ByteArray?): Boolean =
        bytes == null || bytes.isEmpty() || bytes.all { it.toInt() == 0 }

    /** 相机上显示的槽名：数据体 +0x002 起 ASCII。 */
    fun slotName(bytes: ByteArray?): String {
        if (bytes == null || bytes.size < 22) return ""
        val sb = StringBuilder()
        for (i in 2 until minOf(bytes.size, 22)) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) break
            if (b in 0x20..0x7E) sb.append(b.toChar()) else break
        }
        return sb.toString()
    }

    fun curveAt(curve: FloatArray, t: Double): Double {
        if (curve.isEmpty()) return t
        val x = t.coerceIn(0.0, 1.0) * (curve.size - 1)
        val i0 = x.toInt().coerceIn(0, curve.size - 1)
        val i1 = (i0 + 1).coerceAtMost(curve.size - 1)
        val f = x - i0
        return (curve[i0] * (1 - f) + curve[i1] * f).toDouble().coerceIn(0.0, 1.0)
    }

    // ===== 来源一：App 内置滤镜 =====

    /**
     * 把编辑器的滤镜参数换成优化校准。
     * 曝光（亮度）、对比度、褪色映射成曲线；饱和度写进参数；色温/色调无法用曲线表达。
     */
    fun fromLook(
        name: String,
        exposure: Float,
        contrast: Float,
        saturation: Float,
        fade: Float
    ): PictureControl {
        val curve = FloatArray(LUT_POINTS)
        val gamma = (1f + exposure / 100f * 0.55f).coerceIn(0.6f, 1.6f)
        val k = (1f + contrast / 100f * 0.55f).coerceIn(0.6f, 1.7f)
        val lift = (fade / 100f * 0.10f).coerceIn(0f, 0.10f)
        for (i in 0 until LUT_POINTS) {
            var t = i / 255f
            t = t.pow(1f / gamma)
            t = 0.5f + (t - 0.5f) * k
            t = lift + t * (1f - lift)
            curve[i] = t.coerceIn(0f, 1f)
        }
        enforceMonotonic(curve)
        val params = PictureControlParams(saturation = (saturation / 100f * 3f).coerceIn(-3f, 3f))
        return PictureControl(name, curve, params, origin = "App 滤镜")
    }

    // ===== 来源二：LUT 文件（.cube / .3dl / .look） =====

    /** 沿灰阶取 LUT 的亮度响应，得到一条 256 点曲线；再估计饱和度偏移。 */
    fun fromLut(lut: Lut3D, name: String): PictureControl {
        val n = lut.size
        val gray = FloatArray(n)
        val out = FloatArray(3)
        for (i in 0 until n) {
            val g = i / (n - 1f)
            lut.map(g, g, g, out)
            gray[i] = 0.2126f * out[0] + 0.7152f * out[1] + 0.0722f * out[2]
        }
        val curve = FloatArray(LUT_POINTS)
        for (i in 0 until LUT_POINTS) {
            val pos = i / 255f * (n - 1)
            val a = pos.toInt().coerceIn(0, n - 1)
            val b = (a + 1).coerceAtMost(n - 1)
            val f = pos - a
            curve[i] = (gray[a] * (1 - f) + gray[b] * f).coerceIn(0f, 1f)
        }
        enforceMonotonic(curve)
        // 饱和度：拿几个高饱和输入比较输出色度与输入色度
        var ratioSum = 0f
        var count = 0
        val probes = arrayOf(
            floatArrayOf(0.85f, 0.20f, 0.20f),
            floatArrayOf(0.20f, 0.80f, 0.25f),
            floatArrayOf(0.25f, 0.30f, 0.85f),
            floatArrayOf(0.80f, 0.75f, 0.15f)
        )
        for (p in probes) {
            lut.map(p[0], p[1], p[2], out)
            val inChroma = p.max() - p.min()
            val outChroma = out.max() - out.min()
            if (inChroma > 0.01f) ratioSum += outChroma / inChroma
            count++
        }
        val sat = if (count > 0) ((ratioSum / count - 1f) * 3f).coerceIn(-2.5f, 2.5f) else 0f
        return PictureControl(name, curve, PictureControlParams(saturation = sat), origin = "LUT")
    }

    // ===== 来源三：尼康 NP3 / NCP / NP2 文件 =====

    /**
     * 从尼康优化校准文件里取配方。
     * 顺序：614 字节原样配方 → 文件里找 512 字节曲线块（大端/小端都试）→ 找不到就返回 null。
     */
    fun fromNikonFile(file: File, fallbackName: String): PictureControl? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        return fromNikonBytes(bytes, fallbackName)
    }

    fun fromNikonBytes(bytes: ByteArray, fallbackName: String): PictureControl? {
        // 0) 标准 NP3：NCP\0 容器 + 392 字节参数区 + 可选 586 字节曲线扩展。
        //    24Look 这类「灵活颜色」文件就是 978 字节，曲线 257 点、从 460 开始。
        fromNp3Bytes(bytes, fallbackName)?.let { return it }
        // 1) 文件本身就是一份 614 字节配方
        val direct = payloadAt(bytes, 0)
        if (direct != null) recipeFromBytes(direct, fallbackName)?.let { return it }
        // 2) 配方套在容器里（NP3 的 96 字节头 + 配方 + 尾部）：按偏移找 02 00 开头且曲线成立的块
        val limit = minOf(bytes.size, 4 * 1024 * 1024) - PAYLOAD_SIZE
        var off = 1
        while (off <= limit) {
            val found = payloadAt(bytes, off)
            if (found != null) recipeFromBytes(found, fallbackName)?.let { return it }
            off++
        }
        // 3) 兜底：直接扫 512 字节曲线块
        val curve = findCurveBlock(bytes) ?: return null
        val nm = asciiName(fallbackName)
        return PictureControl(nm, curve, PictureControlParams(), origin = "尼康文件")
    }

    /**
     * 解析尼康 NP3 的 392 字节参数区 + 257 点曲线，转成 App 的 256 点配方。
     * 24Look 的曲线从 460 开始；有注释块时起点会后移，按库的规则算。
     */
    private fun fromNp3Bytes(bytes: ByteArray, fallbackName: String): PictureControl? {
        if (bytes.size < 392) return null
        if (bytes[0].toInt() != 'N'.code || bytes[1].toInt() != 'C'.code || bytes[2].toInt() != 'P'.code) {
            return null
        }
        // 只认带 257 点曲线扩展的 NP3；392 字节的无曲线版本交给后面的 614/曲线扫描分支。
        val hasToneCurve = bytes.size >= 392 + 586 && np3ToneCurveStart(bytes) >= 0
        if (!hasToneCurve) return null
        val rawName = buildString {
            for (i in 24 until minOf(43, bytes.size)) {
                val b = bytes[i].toInt() and 0xFF
                if (b == 0) break
                if (b in 0x20..0x7E) append(b.toChar())
            }
        }
        val sharp = ((bytes[82].toInt() and 0xFF) - 128) / 4f
        val clarity = ((bytes[92].toInt() and 0xFF) - 128) / 4f
        val midSharp = ((bytes[242].toInt() and 0xFF) - 128) / 4f
        val saturation = ((bytes[322].toInt() and 0xFF) - 128) / 100f * 3f
        val curve = readNp3Curve(bytes)
        val params = PictureControlParams(
            sharp = sharp.coerceIn(-3f, 9f),
            midSharp = midSharp.coerceIn(-5f, 5f),
            clarity = clarity.coerceIn(-5f, 5f),
            saturation = saturation.coerceIn(-3f, 3f)
        )
        val nm = asciiName(rawName.ifBlank { fallbackName })
        return PictureControl(nm, curve, params, origin = "尼康 NP3")
    }

    private fun np3ToneCurveStart(bytes: ByteArray): Int {
        val base = 392
        if (bytes.size >= base + 8 && bytes[389].toInt() == 1 && bytes[390].toInt() == 1) {
            val len = readU32Be(bytes, base)
            if (len > 0 && len % 2 == 0) {
                val start = base + 8 + len
                if (bytes.size >= start + 586 && readU32Be(bytes, start - 4) == 2) return start
            }
        }
        if (bytes.size >= base + 586 && bytes[391].toInt() == 2) return base
        return -1
    }

    private fun readNp3Curve(bytes: ByteArray): FloatArray {
        val start = np3ToneCurveStart(bytes)
        val delta = if (start > 0) start - 392 else 0
        val vals = IntArray(257)
        for (i in 0 until 257) {
            val off = 460 + delta + i * 2
            if (off + 1 >= bytes.size) break
            vals[i] = ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
        }
        val curve = FloatArray(LUT_POINTS)
        for (i in 0 until LUT_POINTS) {
            val pos = i * 256f / 255f
            val a = pos.toInt().coerceIn(0, 256)
            val b = (a + 1).coerceAtMost(256)
            val f = pos - a
            val v = vals[a] * (1f - f) + vals[b] * f
            curve[i] = (v / LUT_MAX).coerceIn(0f, 1f)
        }
        return curve
    }

    private fun readU32Be(bytes: ByteArray, off: Int): Int {
        if (off + 3 >= bytes.size) return -1
        return ((bytes[off].toInt() and 0xFF) shl 24) or
            ((bytes[off + 1].toInt() and 0xFF) shl 16) or
            ((bytes[off + 2].toInt() and 0xFF) shl 8) or
            (bytes[off + 3].toInt() and 0xFF)
    }

    private fun recipeFromBytes(payload: ByteArray, fallbackName: String): PictureControl? {
        val pc = parse(payload) ?: return null
        val nm = asciiName(pc.name.ifBlank { fallbackName })
        return pc.copy(name = nm, origin = "尼康文件")
    }

    /** 判断某个偏移上是不是一份能用的 614 字节配方：版本字节、可读名字、单调曲线都要对。 */
    private fun payloadAt(bytes: ByteArray, offset: Int): ByteArray? {
        if (offset < 0 || offset + PAYLOAD_SIZE > bytes.size) return null
        if (bytes[offset].toInt() != 0x02 || bytes[offset + 1].toInt() != 0x00) return null
        var chars = 0
        for (i in NAME_OFFSET until NAME_OFFSET + NAME_LEN) {
            val b = bytes[offset + i].toInt() and 0xFF
            if (b == 0) break
            if (b !in 0x20..0x7E) return null
            chars++
        }
        if (chars < 3) return null
        var prev = -1
        var rise = 0
        for (i in 0 until LUT_POINTS) {
            val v = ((bytes[offset + LUT_OFFSET + i * 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + LUT_OFFSET + i * 2 + 1].toInt() and 0xFF)
            if (prev >= 0) {
                if (v + 2 < prev) return null
                if (v > prev) rise++
            }
            prev = v
        }
        if (rise < 60 || prev < LUT_MAX * 0.6f) return null
        return bytes.copyOfRange(offset, offset + PAYLOAD_SIZE)
    }

    /**
     * 在容器里找 256 点曲线：512 字节、单调不减、从近 0 走到近满量程。
     * 大端与小端各扫一遍，取单调性最好的那一段。
     */
    private fun findCurveBlock(bytes: ByteArray): FloatArray? {
        if (bytes.size < 512) return null
        var best: FloatArray? = null
        var bestScore = -1f
        for (bigEndian in booleanArrayOf(true, false)) {
            val limit = bytes.size - 512
            var off = 0
            while (off <= limit) {
                val ok = scanWindow(bytes, off, bigEndian)
                if (ok != null) {
                    val score = ok.last() - ok.first()
                    if (score > bestScore) {
                        bestScore = score
                        best = ok
                    }
                }
                off += 1
            }
            if (best != null) break
        }
        return best
    }

    private fun scanWindow(bytes: ByteArray, off: Int, bigEndian: Boolean): FloatArray? {
        val vals = IntArray(LUT_POINTS)
        var prev = -1
        var strict = 0
        var maxV = 0
        for (i in 0 until LUT_POINTS) {
            val b0 = bytes[off + i * 2].toInt() and 0xFF
            val b1 = bytes[off + i * 2 + 1].toInt() and 0xFF
            val v = if (bigEndian) (b0 shl 8) or b1 else (b1 shl 8) or b0
            if (prev >= 0) {
                if (v < prev - 2) return null
                if (v > prev) strict++
            }
            vals[i] = v
            if (v > maxV) maxV = v
            prev = v
        }
        // 满量程按实际位深推断：10 / 12 / 15 / 16 bit 都有人用
        val scale = when {
            maxV <= 1023 -> 1023
            maxV <= 4095 -> 4095
            maxV <= LUT_MAX -> LUT_MAX
            else -> 65535
        }
        if (vals[0] > scale * 0.15f) return null
        if (vals[LUT_POINTS - 1] < scale * 0.85f) return null
        if (strict < 180) return null
        return FloatArray(LUT_POINTS) { (vals[it].toFloat() / scale).coerceIn(0f, 1f) }
    }

    // ===== 来源四：一张参考照片 =====

    /**
     * 从照片统计亮度分布，拟合成影调曲线。
     * strength 越大越接近这张照片的直方图形态（0.4 轻微 / 0.6 标准 / 0.85 强烈）。
     */
    fun fromPhoto(bitmap: Bitmap, name: String, strength: Float): PictureControl {
        val scale = minOf(1f, 320f / maxOf(bitmap.width, bitmap.height).toFloat())
        val w = (bitmap.width * scale).toInt().coerceAtLeast(8)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(8)
        val small = if (w == bitmap.width && h == bitmap.height) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, true)
        val bins = IntArray(LUT_POINTS)
        var chromaSum = 0f
        var total = 0
        val px = IntArray(w)
        for (y in 0 until h) {
            small.getPixels(px, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = px[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (0.299f * r + 0.587f * g + 0.114f * b)
                bins[lum.toInt().coerceIn(0, 255)]++
                val mx = maxOf(r, maxOf(g, b))
                val mn = minOf(r, minOf(g, b))
                chromaSum += (mx - mn) / 255f
                total++
            }
        }
        if (small !== bitmap) runCatching { small.recycle() }
        if (total == 0) return PictureControl(name, FloatArray(LUT_POINTS) { it / 255f }, origin = "参考照片")

        // 去两端各 0.6% 的离群值，避免死黑/死白把曲线拉爆
        val lowCut = (total * 0.006f).toInt()
        val highCut = (total * 0.994f).toInt()
        var cum = 0
        var lo = 0
        var hi = 255
        for (i in 0 until LUT_POINTS) {
            cum += bins[i]
            if (cum >= lowCut) { lo = i; break }
        }
        cum = 0
        for (i in 0 until LUT_POINTS) {
            cum += bins[i]
            if (cum >= highCut) { hi = i; break }
        }
        if (hi - lo < 12) { lo = 0; hi = 255 }

        // 归一化后的累积分布
        val cdf = FloatArray(LUT_POINTS)
        var acc = 0
        for (i in 0 until LUT_POINTS) {
            if (i in lo..hi) acc += bins[i]
            cdf[i] = if (acc == 0) 0f else acc.toFloat()
        }
        val cdfMax = cdf[hi].coerceAtLeast(1f)
        for (i in 0 until LUT_POINTS) cdf[i] = (cdf[i] / cdfMax).coerceIn(0f, 1f)

        val curve = FloatArray(LUT_POINTS)
        for (i in 0 until LUT_POINTS) {
            val t = i / 255f
            val pos = (t * 255f - lo) / (hi - lo).toFloat()
            val eq = if (pos <= 0f) 0f else if (pos >= 1f) 1f else cdf[(pos * 255f).toInt().coerceIn(0, 255)]
            curve[i] = (t * (1f - strength) + eq * strength).coerceIn(0f, 1f)
        }
        smooth(curve, passes = 2)
        enforceMonotonic(curve)
        // 端点固定，避免全黑/全白
        curve[0] = 0f
        curve[LUT_POINTS - 1] = 1f
        val meanChroma = chromaSum / total
        val sat = ((meanChroma - 0.30f) * 4f).coerceIn(-1.5f, 1.5f)
        return PictureControl(name, curve, PictureControlParams(saturation = sat), origin = "参考照片")
    }

    // ===== 曲线工具 =====

    fun smooth(curve: FloatArray, passes: Int) {
        repeat(passes) {
            val src = curve.copyOf()
            for (i in 1 until src.size - 1) {
                curve[i] = (src[i - 1] + src[i] * 2f + src[i + 1]) / 4f
            }
        }
    }

    fun enforceMonotonic(curve: FloatArray) {
        var last = 0f
        for (i in curve.indices) {
            if (curve[i] < last) curve[i] = last
            last = curve[i]
        }
    }

    /** 相机只认 ASCII 名字：去掉非 ASCII，转大写，空格换下划线，最长 19。 */
    fun asciiName(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' -> sb.append(ch.uppercaseChar())
                ch == ' ' || ch == '-' || ch == '_' -> sb.append('_')
                else -> Unit
            }
        }
        val out = sb.toString().trim('_').take(19)
        return out.ifBlank { "LENS" }
    }

    /** 给界面用的一句话说明：这条曲线改了什么。 */
    fun describe(pc: PictureControl): String {
        val c = pc.curve
        val mid = c[128]
        val dark = c[32]
        val bright = c[224]
        val lift = dark - (32 / 255f)
        val shoulder = bright - (224 / 255f)
        val parts = mutableListOf<String>()
        parts += if (mid > 0.53f) "中间调偏亮" else if (mid < 0.47f) "中间调偏暗" else "中间调中性"
        if (lift > 0.02f) parts += "提亮暗部"
        if (lift < -0.02f) parts += "压暗暗部"
        if (shoulder > 0.02f) parts += "提亮高光"
        if (shoulder < -0.02f) parts += "压高光"
        if (pc.params.saturation > 0.3f) parts += "加饱和"
        if (pc.params.saturation < -0.3f) parts += "降饱和"
        parts += "曲线 ${(c.first() * 100f).roundToInt()}→${(c.last() * 100f).roundToInt()}%"
        return parts.joinToString(" · ")
    }
}

/**
 * 槽位备份：写相机前先把目标槽原有内容存到手机里，写坏了还能按原样写回去。
 * 空槽（36 字节全零）只记一条「原本为空」，回滚时直接删槽。
 */
internal object PicCtrlBackupStore {

    private fun dir(context: android.content.Context): File =
        File(context.filesDir, "picctrl-backup").apply { mkdirs() }

    private fun rawFile(context: android.content.Context, slot: Int): File =
        File(dir(context), "c$slot.raw")

    private fun metaFile(context: android.content.Context, slot: Int): File =
        File(dir(context), "c$slot.txt")

    fun save(context: android.content.Context, slot: Int, raw: ByteArray?, name: String, atMillis: Long) {
        val empty = PictureControlCodec.isEmptySlot(raw)
        runCatching {
            if (empty) rawFile(context, slot).delete()
            else rawFile(context, slot).writeBytes(raw!!)
            metaFile(context, slot).writeText(
                buildString {
                    appendLine(if (empty) "EMPTY" else "RAW")
                    appendLine(name)
                    appendLine(atMillis)
                }
            )
        }
    }

    fun load(context: android.content.Context, slot: Int): ByteArray? {
        val f = rawFile(context, slot)
        if (!f.isFile) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    /** 有没有备份、备份的是什么，给界面一行字。 */
    fun describe(context: android.content.Context, slot: Int): String {
        val meta = metaFile(context, slot)
        if (!meta.isFile) return ""
        val lines = runCatching { meta.readLines() }.getOrDefault(emptyList())
        if (lines.isEmpty()) return ""
        val kind = lines[0]
        val name = lines.getOrNull(1).orEmpty()
        val at = lines.getOrNull(2)?.toLongOrNull() ?: 0L
        val stamp = if (at > 0) {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))
        } else ""
        return if (kind == "EMPTY") "备份：原本为空 · $stamp"
        else "备份：${name.ifBlank { "未知名称" }} · $stamp"
    }

    fun hasBackup(context: android.content.Context, slot: Int): Boolean =
        rawFile(context, slot).isFile || (metaFile(context, slot).isFile &&
            runCatching { metaFile(context, slot).readLines().firstOrNull() }.getOrNull() == "EMPTY")
}
