package com.lutcamera.lutcamerapro.ui.douk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 尼康 Flexible Color（灵活颜色）NP3 的完整配方。
 *
 * 字段偏移来自开源解析库 nikon-flexible-color-picture-control（MIT）：
 * 名称 24..42、锐化 82、清晰度 92、基础影调 272..312、饱和度 322、
 * Color Blender 332..354（红橙黄绿青蓝紫品红 8 组，每组 hue/chroma/brightness），
 * Color Grading 368..386（高光/中间调/阴影 + blending/balance），
 * Tone Curve 在 392 之后的可选扩展里（257 点 u16 大端，0..32767）。
 *
 * 之前 App 只取了曲线和饱和度，Color Blender / Color Grading 被丢掉，
 * 所以同一支 NP3 在 App 里总是“曲线有点像、颜色不对”。这里把剩余字段全部接上。
 */
data class FlexibleColor(
    val name: String,
    val toneCurve: FloatArray,
    val contrast: Float,
    val highlights: Float,
    val shadows: Float,
    val whiteLevel: Float,
    val blackLevel: Float,
    val saturation: Float,
    val blender: Array<ColorBlend>,
    val grading: Array<ColorGrade>,
    val gradingBlending: Float,
    val gradingBalance: Float,
    val hasToneCurve: Boolean
) {
    private val toneLut: IntArray by lazy {
        if (hasToneCurve) {
            IntArray(256) { i ->
                val pos = i / 255f * 256f
                val a = pos.toInt().coerceIn(0, 256)
                val b = (a + 1).coerceAtMost(256)
                val t = pos - a
                val va = toneCurve[a.coerceAtMost(256)]
                val vb = toneCurve[b.coerceAtMost(256)]
                ((va + (vb - va) * t) * 255f).roundToInt().coerceIn(0, 255)
            }
        } else {
            IntArray(256) { i ->
                val t = paramTone(i / 255f)
                (t * 255f).roundToInt().coerceIn(0, 255)
            }
        }
    }

    /** 无曲线 NP2/392 的影调参数压成一条单调曲线；有曲线时曲线优先。 */
    private fun paramTone(input: Float): Float {
        var t = input
        t = 0.5f + (t - 0.5f) * (1f + contrast / 100f * 0.55f)
        if (highlights > 0f) t += highlights / 100f * ((t - 0.5f) / 0.5f).coerceIn(0f, 1f) * 0.18f
        if (shadows > 0f) t += shadows / 100f * ((0.5f - t) / 0.5f).coerceIn(0f, 1f) * 0.18f
        if (whiteLevel != 0f) t += whiteLevel / 100f * t * 0.12f
        if (blackLevel != 0f) t = blackLevel / 100f * 0.08f + t * (1f - blackLevel / 100f * 0.08f)
        return t.coerceIn(0f, 1f)
    }

    /** 单像素上色；r/g/b 为 sRGB 0..1。 */
    fun applyRgb(rIn: Float, gIn: Float, bIn: Float, out: FloatArray, amount: Float = 1f) {
        val lut = toneLut
        var r = lut[(rIn.coerceIn(0f, 1f) * 255f).roundToInt()] / 255f
        var g = lut[(gIn.coerceIn(0f, 1f) * 255f).roundToInt()] / 255f
        var b = lut[(bIn.coerceIn(0f, 1f) * 255f).roundToInt()] / 255f

        // 饱和度是整体色度倍率，先做，避免后面的局部调色把中性灰也染色。
        val satK = (1f + saturation / 100f * 0.55f).coerceAtLeast(0f)
        if (satK != 1f) {
            val gray = 0.2126f * r + 0.7152f * g + 0.0722f * b
            r = gray + (r - gray) * satK
            g = gray + (g - gray) * satK
            b = gray + (b - gray) * satK
        }

        // Color Blender：8 个色相扇区，按角度距离平滑加权。
        var hsl = rgbToHsl(r, g, b)
        val blendOn = blender.any { abs(it.hue) > 0.5f || abs(it.chroma) > 0.5f || abs(it.brightness) > 0.5f }
        if (blendOn) {
            val weights = hueWeights(hsl[0])
            var hueShift = 0f
            var chroma = 1f
            var light = 0f
            for (i in 0 until 8) {
                val w = weights[i]
                if (w <= 0.001f) continue
                val c = blender[i]
                hueShift += c.hue / 100f * 28f * w
                chroma *= 1f + c.chroma / 100f * 0.85f * w
                light += c.brightness / 100f * 0.22f * w
            }
            hsl[0] = (hsl[0] + hueShift + 360f) % 360f
            hsl[1] = (hsl[1] * chroma).coerceIn(0f, 1f)
            hsl[2] = (hsl[2] + light).coerceIn(0f, 1f)
            val c = hslToRgb(hsl[0], hsl[1], hsl[2])
            r = c[0]; g = c[1]; b = c[2]
        }

        // Color Grading：高光 / 中间调 / 阴影三路染色。blending 越低越轻，balance 推中间调重心。
        val gradeOn = grading.any { abs(it.chroma) > 0.5f || abs(it.brightness) > 0.5f } ||
            abs(gradingBlending) > 0.5f
        if (gradeOn) {
            val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
            val shift = gradingBalance / 100f * 0.22f
            val midCenter = (0.5f + shift).coerceIn(0.2f, 0.8f)
            var wShadow = ((midCenter - lum) / midCenter).coerceIn(0f, 1f).let { it * it }
            var wHigh = ((lum - midCenter) / (1f - midCenter)).coerceIn(0f, 1f).let { it * it }
            var wMid = (1f - wShadow - wHigh).coerceIn(0f, 1f)
            val soft = (0.35f + gradingBlending / 100f * 0.65f).coerceIn(0.2f, 1f)
            val total = (wShadow + wMid + wHigh).coerceAtLeast(0.0001f)
            wShadow /= total; wMid /= total; wHigh /= total
            for (i in 0 until 3) {
                val zone = grading[i]
                val w = when (i) { 0 -> wHigh; 1 -> wMid; else -> wShadow } * soft
                if (w <= 0.001f) continue
                val tint = hueToRgb(zone.hue)
                val cK = zone.chroma / 100f * 0.14f * w
                r += tint[0] * cK
                g += tint[1] * cK
                b += tint[2] * cK
                val d = zone.brightness / 100f * 0.18f * w
                r += d; g += d; b += d
            }
        }

        // 强度：向原图线性混回，和编辑器“滤镜强度”语义一致。
        val k = amount.coerceIn(0f, 1f)
        out[0] = (rIn + (r.coerceIn(0f, 1f) - rIn) * k).coerceIn(0f, 1f)
        out[1] = (gIn + (g.coerceIn(0f, 1f) - gIn) * k).coerceIn(0f, 1f)
        out[2] = (bIn + (b.coerceIn(0f, 1f) - bIn) * k).coerceIn(0f, 1f)
    }

    /** 整图渲染，返回新的 ARGB_8888。 */
    fun render(src: Bitmap, amount: Float = 1f): Bitmap {
        val source = asSrgb(src)
        val w = source.width
        val h = source.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val rowOut = IntArray(w)
        val rgb = FloatArray(3)
        for (y in 0 until h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val a = c ushr 24 and 0xFF
                applyRgb(
                    (c shr 16 and 0xFF) / 255f,
                    (c shr 8 and 0xFF) / 255f,
                    (c and 0xFF) / 255f,
                    rgb,
                    amount
                )
                rowOut[x] = (a shl 24) or
                    (rgb[0] * 255f).roundToInt().coerceIn(0, 255).shl(16) or
                    (rgb[1] * 255f).roundToInt().coerceIn(0, 255).shl(8) or
                    (rgb[2] * 255f).roundToInt().coerceIn(0, 255)
            }
            out.setPixels(rowOut, 0, w, 0, y, w, 1)
        }
        if (source !== src) source.recycle()
        return out
    }

    /** 烘成 3D LUT，编辑器现有 GPU/CPU 滤镜链路可直接复用。 */
    internal fun toLut(size: Int = 33): Lut3D {
        val data = FloatArray(size * size * size * 3)
        val rgb = FloatArray(3)
        var idx = 0
        for (bi in 0 until size) {
            val b = bi.toFloat() / (size - 1)
            for (gi in 0 until size) {
                val g = gi.toFloat() / (size - 1)
                for (ri in 0 until size) {
                    val r = ri.toFloat() / (size - 1)
                    applyRgb(r, g, b, rgb, 1f)
                    data[idx++] = rgb[0]
                    data[idx++] = rgb[1]
                    data[idx++] = rgb[2]
                }
            }
        }
        return Lut3D(size, data)
    }

    private fun hueWeights(hue: Float): FloatArray {
        val anchors = HUE_ANCHORS
        val out = FloatArray(8)
        for (i in 0 until 8) {
            val d = abs(((hue - anchors[i] + 540f) % 360f) - 180f)
            // 每个扇区约 ±60° 平滑覆盖，避免出现硬边。
            out[i] = if (d >= 60f) 0f else (1f - d / 60f).let { it * it * (3f - 2f * it) }
        }
        val sum = out.sum()
        if (sum > 0.0001f) for (i in 0 until 8) out[i] /= sum
        return out
    }

    companion object {
        private val HUE_ANCHORS = floatArrayOf(0f, 30f, 60f, 120f, 180f, 240f, 280f, 320f)

        fun parse(bytes: ByteArray): FlexibleColor? {
            if (bytes.size < 392) return null
            if (bytes[0].toInt() != 'N'.code || bytes[1].toInt() != 'C'.code || bytes[2].toInt() != 'P'.code) {
                return null
            }
            val base = 392
            val start = toneCurveStart(bytes)
            val hasCurve = start != null && bytes.size >= start + 586
            val raw = FloatArray(257)
            if (hasCurve) {
                for (i in 0 until 257) {
                    val off = start!! + 68 + i * 2
                    if (off + 1 >= bytes.size) break
                    raw[i] = (((bytes[off].toInt() and 0xFF) shl 8) or
                        (bytes[off + 1].toInt() and 0xFF)) / 32767f
                }
            }
            return FlexibleColor(
                name = readName(bytes),
                toneCurve = raw,
                contrast = (u8(bytes, 272) - 128).toFloat(),
                highlights = (u8(bytes, 282) - 128).toFloat(),
                shadows = (u8(bytes, 292) - 128).toFloat(),
                whiteLevel = (u8(bytes, 302) - 128).toFloat(),
                blackLevel = (u8(bytes, 312) - 128).toFloat(),
                saturation = (u8(bytes, 322) - 128).toFloat(),
                blender = Array(8) { i ->
                    val off = 332 + i * 3
                    ColorBlend(
                        hue = (u8(bytes, off) - 128).toFloat(),
                        chroma = (u8(bytes, off + 1) - 128).toFloat(),
                        brightness = (u8(bytes, off + 2) - 128).toFloat()
                    )
                },
                grading = Array(3) { i ->
                    val off = 368 + i * 4
                    val hue = (((u8(bytes, off) and 15) shl 8) + u8(bytes, off + 1, 0)).toFloat()
                    ColorGrade(
                        hue = hue.coerceIn(0f, 360f),
                        chroma = (u8(bytes, off + 2) - 128).toFloat(),
                        brightness = (u8(bytes, off + 3) - 128).toFloat()
                    )
                },
                gradingBlending = (u8(bytes, 384, 178) - 128).toFloat(),
                gradingBalance = (u8(bytes, 386) - 128).toFloat(),
                hasToneCurve = hasCurve
            )
        }

        private fun u8(bytes: ByteArray, off: Int, default: Int = 128): Int =
            if (off in bytes.indices) bytes[off].toInt() and 0xFF else default

        private fun toneCurveStart(bytes: ByteArray): Int? {
            val base = 392
            if (bytes.size >= base + 8 && bytes[389].toInt() == 1 && bytes[390].toInt() == 1) {
                val len = readU32(bytes, base)
                if (len > 0 && len % 2 == 0) {
                    val start = base + 8 + len
                    if (bytes.size >= start + 586 && readU32(bytes, start - 4) == 2) return start
                }
            }
            if (bytes.size >= base + 586 && bytes[391].toInt() == 2) return base
            return null
        }

        private fun readU32(bytes: ByteArray, off: Int): Int {
            if (off + 3 >= bytes.size) return -1
            return ((bytes[off].toInt() and 0xFF) shl 24) or
                ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                ((bytes[off + 2].toInt() and 0xFF) shl 8) or
                (bytes[off + 3].toInt() and 0xFF)
        }

        private fun readName(bytes: ByteArray): String = buildString {
            for (i in 24 until minOf(43, bytes.size)) {
                val b = bytes[i].toInt() and 0xFF
                if (b == 0) break
                if (b in 0x20..0x7E) append(b.toChar())
            }
        }

        private fun asSrgb(src: Bitmap): Bitmap {
            if (Build.VERSION.SDK_INT < 26) return src
            val cs = runCatching { src.colorSpace }.getOrNull() ?: return src
            if (runCatching { cs.isSrgb }.getOrDefault(true)) return src
            return runCatching {
                val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            }.getOrDefault(src)
        }
    }
}

data class ColorBlend(val hue: Float, val chroma: Float, val brightness: Float)
data class ColorGrade(val hue: Float, val chroma: Float, val brightness: Float)

private fun rgbToHsl(r: Float, g: Float, b: Float): FloatArray {
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val l = (max + min) / 2f
    if (abs(max - min) < 1e-6f) return floatArrayOf(0f, 0f, l)
    val d = max - min
    val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
    val h = when (max) {
        r -> ((g - b) / d + if (g < b) 6f else 0f)
        g -> ((b - r) / d + 2f)
        else -> ((r - g) / d + 4f)
    } * 60f
    return floatArrayOf(h % 360f, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun hslToRgb(h: Float, s: Float, l: Float): FloatArray {
    if (s <= 0f) return floatArrayOf(l, l, l)
    val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
    val p = 2f * l - q
    fun hue(t: Float): Float {
        var x = t
        if (x < 0f) x += 1f
        if (x > 1f) x -= 1f
        return when {
            x < 1f / 6f -> p + (q - p) * 6f * x
            x < 1f / 2f -> q
            x < 2f / 3f -> p + (q - p) * (2f / 3f - x) * 6f
            else -> p
        }
    }
    val hh = (h % 360f + 360f) % 360f / 360f
    return floatArrayOf(hue(hh + 1f / 3f), hue(hh), hue(hh - 1f / 3f))
}

private fun hueToRgb(hue: Float): FloatArray {
    val h = (hue % 360f + 360f) % 360f
    val c = hslToRgb(h, 1f, 0.5f)
    // 只作为染色方向，把亮度归一到 0..1 的偏移，不直接把纯色盖上去。
    return floatArrayOf(c[0] - 0.5f, c[1] - 0.5f, c[2] - 0.5f)
}
