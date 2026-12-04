package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DahuaAuthHelperTest {

    @Test
    fun buildDigestAuthorization_generatesValidRfc2617Header() {
        val challenge = """Digest realm="Login to Dahua", qop="auth", nonce="1234567890", opaque="abc""""
        val header = DahuaAuthHelper.buildDigestAuthorization(
            method = "GET",
            uri = "/cgi-bin/snapshot.cgi?channel=1",
            username = "admin",
            password = "secret",
            wwwAuthenticate = challenge,
            cnonce = "deadbeef",
            nc = "00000001"
        )
        assertNotNull(header)
        assertTrue(header!!.startsWith("Digest "))
        assertTrue(header.contains("""username="admin""""))
        assertTrue(header.contains("""realm="Login to Dahua""""))
        assertTrue(header.contains("""nonce="1234567890""""))
        assertTrue(header.contains("qop=auth"))
        assertTrue(header.contains("""opaque="abc""""))

        val cfg = DahuaConfig(ip = "192.168.1.100", username = "admin", password = "secret")
        assertEquals("http://192.168.1.100:80/cgi-bin/snapshot.cgi?channel=1", cfg.snapshotUrl())
        assertEquals("rtsp://admin:secret@192.168.1.100:554/cam/realmonitor?channel=1&subtype=1", cfg.rtspUrl())
        assertEquals("rtsp://admin:secret@192.168.1.100:554/cam/realmonitor?channel=1&subtype=0", cfg.rtspUrl(DahuaQuality.QHD_2K))
        assertEquals(DahuaQuality.HD_1080P, DahuaQuality.SD_360P.next())
        assertEquals(DahuaQuality.QHD_2K, DahuaQuality.HD_1080P.next())
        assertEquals(DahuaQuality.SD_360P, DahuaQuality.QHD_2K.next())
    }
}
