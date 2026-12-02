package com.lutcamera.lutcamerapro.network.nikon.gps

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class NikonPtpGpsPayloadTest {

    private val epoch = Instant.parse("2026-11-30T10:00:00Z").toEpochMilli()

    @Test
    fun clockMatchesTenByteLayout() {
        val bytes = NikonPtpGpsPayload.clock(epoch, zoneOffsetHours = 8)
        assertEquals(10, bytes.size)
        assertArrayEquals(
            hex("EA 07 0B 1E 0A 00 00 00 08 00"),
            bytes
        )
    }

    @Test
    fun gpsMatchesReferenceSample() {
        val bytes = NikonPtpGpsPayload.gps(
            latitude = 23.1234,
            longitude = 113.4567,
            altitudeMeters = 12.0,
            epochMillis = epoch
        )
        assertEquals(41, bytes.size)
        assertArrayEquals(
            hex("7B 00 4E 17 07 28 28 45 71 1B 28 14 00 50 0C 00 " +
                "EA 07 0B 1E 0A 00 00 00 01 57 47 53 2D 38 34 00 " +
                "00 00 00 00 00 00 00 00 00"),
            bytes
        )
    }

    @Test
    fun negativeAltitudeUsesPtpLegacyFlagAndN() {
        val bytes = NikonPtpGpsPayload.gps(
            latitude = -23.1234,
            longitude = -113.4567,
            altitudeMeters = -12.0,
            epochMillis = epoch
        )
        assertEquals('S'.code.toByte(), bytes[2])
        assertEquals('W'.code.toByte(), bytes[7])
        assertEquals(1, bytes[12].toInt())
        assertEquals('N'.code.toByte(), bytes[13])
    }

    private fun hex(text: String): ByteArray =
        text.split(" ").filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()
}
