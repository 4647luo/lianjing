package com.lutcamera.lutcamerapro.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NikonObjectsMetadataParserTest {
    private fun packet(size: Int): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun v1RecordsExposeHandles() {
        val data = packet(8 + 2 * 16)
        data.putInt(0, 1)
        data.putInt(4, 2)
        data.putInt(8, 0x1001)
        data.putInt(8 + 16, 0x1002)
        assertEquals(listOf(0x1001, 0x1002), NikonObjectsMetadataParser.handles(data.array()))
    }

    @Test
    fun v2RecordsExposeHandles() {
        val data = packet(12 + 2 * 24)
        data.putInt(0, 200)
        data.putInt(4, 24)
        data.putInt(8, 2)
        data.putInt(12, 0x2001)
        data.putInt(12 + 24, 0x2002)
        assertEquals(listOf(0x2001, 0x2002), NikonObjectsMetadataParser.handles(data.array()))
    }

    @Test
    fun invalidOrTruncatedPayloadReturnsEmptyList() {
        assertTrue(NikonObjectsMetadataParser.handles(null).isEmpty())
        assertTrue(NikonObjectsMetadataParser.handles(ByteArray(0)).isEmpty())

        val hugeCount = packet(12)
        hugeCount.putInt(0, 200)
        hugeCount.putInt(4, 24)
        hugeCount.putInt(8, 100_001)
        assertTrue(NikonObjectsMetadataParser.handles(hugeCount.array()).isEmpty())

        val shortV2 = packet(12 + 24)
        shortV2.putInt(0, 200)
        shortV2.putInt(4, 24)
        shortV2.putInt(8, 2)
        assertTrue(NikonObjectsMetadataParser.handles(shortV2.array()).isEmpty())

        val badRecordSize = packet(12)
        badRecordSize.putInt(0, 200)
        badRecordSize.putInt(4, 12)
        badRecordSize.putInt(8, 1)
        assertTrue(NikonObjectsMetadataParser.handles(badRecordSize.array()).isEmpty())
    }
}
