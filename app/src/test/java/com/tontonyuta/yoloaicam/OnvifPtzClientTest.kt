package com.tontonyuta.yoloaicam

import org.junit.Assert.assertTrue
import org.junit.Test

class OnvifPtzClientTest {

    @Test
    fun buildContinuousMoveEnvelope_containsPanTiltVelocityAndToken() {
        val xml = OnvifSoapBuilder.buildContinuousMoveEnvelope(
            username = "admin",
            passwordDigest = "digest123",
            nonceBase64 = "nonce123",
            createdUtc = "2026-11-27T09:00:00Z",
            profileToken = "MediaProfile000",
            pan = -0.5f,
            tilt = 0.0f
        )
        assertTrue(xml.contains("<ProfileToken>MediaProfile000</ProfileToken>"))
        assertTrue(xml.contains("""<PanTilt x="-0.5" y="0.0""""))
        assertTrue(xml.contains("<wsse:Username>admin</wsse:Username>"))
    }
}
