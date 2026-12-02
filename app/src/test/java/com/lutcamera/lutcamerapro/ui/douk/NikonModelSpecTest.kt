package com.lutcamera.lutcamerapro.ui.douk

import com.lutcamera.lutcamerapro.network.NikonPtpClient
import com.lutcamera.lutcamerapro.network.NikonSessionRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NikonModelSpecTest {

    @Test fun z5iicAliasesToZ5iiAndKeepsBleGps() {
        val spec = NikonModelSpec.of("Nikon Z 5 IIC")
        assertEquals("Z5II", spec?.label)
        assertTrue(spec?.bleGps == true)
        assertTrue(spec?.gen == NikonModelSpec.Gen.THIRD)
    }

    @Test fun z8AndZrAreNewZWithSta() {
        listOf("Z 8", "Z_8", "ZR").forEach { model ->
            val spec = NikonModelSpec.of(model)
            assertTrue("$model 应识别为新 Z", spec?.gen == NikonModelSpec.Gen.THIRD)
            assertTrue("$model 应支持 STA", spec?.sta == true)
        }
    }

    @Test fun oldZLocalNetworkPlansComputerSessionButCameraApStaysSmartDevice() {
        val spec = NikonModelSpec.of("Z 6II")
        assertEquals(
            NikonSessionRole.COMPUTER,
            NikonModelSpec.sessionRole(spec, NikonPtpClient.ConnectionMode.ROUTER)
        )
        assertEquals(
            NikonSessionRole.COMPUTER,
            NikonModelSpec.sessionRole(spec, NikonPtpClient.ConnectionMode.PHONE_HOTSPOT)
        )
        assertEquals(
            NikonSessionRole.SMART_DEVICE,
            NikonModelSpec.sessionRole(spec, NikonPtpClient.ConnectionMode.CAMERA_AP)
        )
    }

    @Test fun newZLocalNetworkPlansSmartDeviceSession() {
        val spec = NikonModelSpec.of("Z8")
        assertEquals(
            NikonSessionRole.SMART_DEVICE,
            NikonModelSpec.sessionRole(spec, NikonPtpClient.ConnectionMode.ROUTER)
        )
    }

    @Test fun d810AndD850AreDslrWithoutCameraAp() {
        listOf("D810", "D850").forEach { model ->
            val spec = NikonModelSpec.of(model)
            assertTrue("$model 应识别为单反", spec?.gen == NikonModelSpec.Gen.DSLR)
            assertTrue("$model 不应有相机热点", spec?.ap == false)
        }
    }

    @Test fun oldZBleGpsIsNotBlockedButWifiSessionIsLimited() {
        val spec = NikonModelSpec.of("Z6II")
        assertEquals(null, NikonModelSpec.blocked(spec, ConnectMode.BLUETOOTH))
        assertTrue(NikonModelSpec.summary(spec!!).contains("电脑受限会话"))
        assertTrue(NikonModelSpec.summary(spec).contains("相机热点会话"))
    }
}
