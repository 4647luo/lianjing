package com.lutcamera.lutcamerapro.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NikonPropOpcodeTest {

    @Test
    fun standardPropertyKeepsStandardOpcodes() {
        val code = 0x500D
        assertFalse(NikonPropOpcode.needsExtended(code))
        assertEquals(0x1014, NikonPropOpcode.desc(code))
        assertEquals(0x1015, NikonPropOpcode.read(code))
        assertEquals(0x1016, NikonPropOpcode.write(code))
        assertEquals(0x500D, NikonPropOpcode.param(code))
    }

    @Test
    fun extendedPropertyUsesExOpcodesAndFullCode() {
        val code = 0x1D005
        assertTrue(NikonPropOpcode.needsExtended(code))
        assertEquals(0x943A, NikonPropOpcode.desc(code))
        assertEquals(0x943B, NikonPropOpcode.read(code))
        assertEquals(0x943C, NikonPropOpcode.write(code))
        // 必须保留高位；旧代码的 toShort() 会把它截成 0xD005。
        assertEquals(0x1D005, NikonPropOpcode.param(code))
    }

    @Test
    fun boundaryIsUnsigned16Bit() {
        assertFalse(NikonPropOpcode.needsExtended(0xFFFF))
        assertTrue(NikonPropOpcode.needsExtended(0x10000))
        assertEquals(0xFFFF, NikonPropOpcode.param(0xFFFF))
    }
}
