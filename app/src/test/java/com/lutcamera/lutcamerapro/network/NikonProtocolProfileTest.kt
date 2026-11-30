package com.lutcamera.lutcamerapro.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 协议档案分派：登记机型走专用档案，未登记机型必须无条件落到通用档案。
 * 这里不测 PTP 行为，只保证「不会认错机型」——认错比不认更危险。
 */
class NikonProtocolProfileTest {

    @Test
    fun unknownModelFallsBackToGeneric() {
        assertEquals("generic", NikonProtocols.of("Z 6_2 · V1.70").id)
        assertEquals("generic", NikonProtocols.of("Z50II").id)
        assertEquals("generic", NikonProtocols.of("Z 8").id)
    }

    @Test
    fun blankModelFallsBackToGeneric() {
        assertEquals("generic", NikonProtocols.of(null).id)
        assertEquals("generic", NikonProtocols.of("").id)
        assertEquals("generic", NikonProtocols.of("   ").id)
    }

    @Test
    fun z30SkipsAdvancedTransfer() {
        val p = NikonProtocols.of("Z 30 · V1.20")
        assertEquals("z30", p.id)
        assertEquals(TransferPolicy.SKIP_NO_PARAM, p.transfer)
    }

    @Test
    fun d780UsesLegacyFrameCommand() {
        val p = NikonProtocols.of("D780")
        assertEquals("dslr-usb", p.id)
        assertEquals(LiveViewFrameOp.LEGACY_ONLY, p.liveViewFrame)
    }

    @Test
    fun shortTokenDoesNotStealLongerModel() {
        // z30 不能被 "Z 3" 之类的前缀误命中；d610 不能被 d6 抢走
        assertEquals("generic", NikonProtocols.of("Z 3").id)
        assertEquals("generic", NikonProtocols.of("D610").id)
        assertNotEquals("z30", NikonProtocols.of("Z 50_2").id)
    }
}
