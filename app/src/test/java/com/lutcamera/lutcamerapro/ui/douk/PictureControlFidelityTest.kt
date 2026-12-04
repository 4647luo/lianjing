package com.lutcamera.lutcamerapro.ui.douk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureControlFidelityTest {
    private val linear = FloatArray(PictureControlCodec.LUT_POINTS) { i -> i / 255f }

    private fun putBe(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value shr 8) and 0xFF).toByte()
        buf[off + 1] = (value and 0xFF).toByte()
    }

    @Test
    fun `parameter readback keeps step scale`() {
        val pc = PictureControl(
            "TEST",
            linear,
            PictureControlParams(sharp = 1.25f, midSharp = -1.5f, clarity = 2f, saturation = 1.5f)
        )
        val parsed = PictureControlCodec.parse(pc.toPayload())
        assertNotNull(parsed)
        assertEquals(1.25f, parsed!!.params.sharp, 0.01f)
        assertEquals(-1.5f, parsed.params.midSharp, 0.01f)
        assertEquals(2f, parsed.params.clarity, 0.01f)
        assertEquals(1.5f, parsed.params.saturation, 0.01f)
    }

    @Test
    fun `legacy ncp 638 uses 255 point curve and ignores trailing padding`() {
        val buffer = ByteArray(638)
        buffer[0] = 'N'.code.toByte()
        buffer[1] = 'C'.code.toByte()
        buffer[2] = 'P'.code.toByte()
        val version = "0100"
        for (i in version.indices) buffer[12 + i] = version[i].code.toByte()
        val name = "TEST NCP"
        for (i in name.indices) buffer[16 + i] = name[i].code.toByte()
        for (i in 0 until 255) putBe(buffer, 124 + i * 2, (i * PictureControlCodec.LUT_MAX) / 254)

        val pc = PictureControlCodec.fromNikonBytes(buffer, "fallback")
        assertNotNull(pc)
        assertEquals("TEST_NCP", pc!!.name)
        assertTrue(pc.curve.first() < 0.02f)
        assertTrue(pc.curve[128] in 0.48f..0.52f)
        assertTrue(pc.curve.last() > 0.98f)
    }

    @Test
    fun `flexible color keeps full recipe for preview and normal import rejects it`() {
        val buffer = ByteArray(978)
        buffer[0] = 'N'.code.toByte()
        buffer[1] = 'C'.code.toByte()
        buffer[2] = 'P'.code.toByte()
        buffer[53] = 32
        val name = "FLEX"
        for (i in name.indices) buffer[24 + i] = name[i].code.toByte()
        buffer[391] = 2
        for (i in 0 until 257) putBe(buffer, 460 + i * 2, (i * PictureControlCodec.LUT_MAX) / 256)
        // Color Blender 的红色扇区：R+12、C-8、B+5；Color Grading 阴影 H=210、C=18、B=-4。
        buffer[332] = (128 + 12).toByte()
        buffer[333] = (128 - 8).toByte()
        buffer[334] = (128 + 5).toByte()
        buffer[376] = 0
        buffer[377] = 210.toByte()
        buffer[378] = (128 + 18).toByte()
        buffer[379] = (128 - 4).toByte()

        assertNull(PictureControlCodec.fromNikonBytes(buffer, "FLEX"))
        val preview = PictureControlCodec.fromNikonBytes(buffer, "FLEX", allowFlexible = true)
        assertNotNull(preview)
        assertEquals("Flexible Color", preview!!.origin)
        assertTrue(preview.curve[128] in 0.48f..0.52f)
        val flexible = preview.flexible
        assertNotNull(flexible)
        assertEquals(12f, flexible!!.blender[0].hue, 0.01f)
        assertEquals(-8f, flexible.blender[0].chroma, 0.01f)
        assertEquals(5f, flexible.blender[0].brightness, 0.01f)
        assertEquals(210f, flexible.grading[2].hue, 0.01f)
        assertEquals(18f, flexible.grading[2].chroma, 0.01f)
        assertEquals(-4f, flexible.grading[2].brightness, 0.01f)
    }

    @Test
    fun `flexible color without tone curve is also recognized`() {
        val buffer = ByteArray(392)
        buffer[0] = 'N'.code.toByte()
        buffer[1] = 'C'.code.toByte()
        buffer[2] = 'P'.code.toByte()
        buffer[53] = 32
        "FLEX392".forEachIndexed { i, c -> buffer[24 + i] = c.code.toByte() }
        assertTrue(PictureControlCodec.isFlexibleColor(buffer))

        val preview = PictureControlCodec.fromNikonBytes(buffer, "FLEX392", allowFlexible = true)
        assertNotNull(preview)
        assertEquals("Flexible Color", preview!!.origin)
        assertNotNull(preview.flexible)
        assertTrue(!preview.flexible!!.hasToneCurve)
    }
}
