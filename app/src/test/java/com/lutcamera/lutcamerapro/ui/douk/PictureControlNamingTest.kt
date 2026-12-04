package com.lutcamera.lutcamerapro.ui.douk

import org.junit.Assert.assertEquals
import org.junit.Test

class PictureControlNamingTest {
    private fun curve(): FloatArray = FloatArray(PictureControlCodec.LUT_POINTS) { i ->
        i / (PictureControlCodec.LUT_POINTS - 1f)
    }

    @Test
    fun `default keeps the name written inside the nikon payload`() {
        val payload = PictureControlCodec.build("INTERNAL", curve())
        val pc = PictureControlCodec.fromNikonBytes(payload, "MY FILE")
        assertEquals("INTERNAL", pc?.name)
    }

    @Test
    fun `import to camera prefers the selected file name`() {
        val payload = PictureControlCodec.build("INTERNAL", curve())
        val pc = PictureControlCodec.fromNikonBytes(payload, "MY FILE", preferFileFallback = true)
        assertEquals("MY_FILE", pc?.name)
    }

    @Test
    fun `file name falls back when payload carries no name`() {
        val payload = PictureControlCodec.build("", curve())
        val pc = PictureControlCodec.fromNikonBytes(payload, "MY FILE", preferFileFallback = true)
        assertEquals("MY_FILE", pc?.name)
    }
}
