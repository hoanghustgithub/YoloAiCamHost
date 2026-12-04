package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspDigestProxyTest {

    @Test
    fun injectAuthHeader_insertsAuthorizationBeforeBodySeparator() {
        val req = "OPTIONS rtsp://192.168.194.185:554/ RTSP/1.0\r\nCSeq: 1\r\n\r\n"
        val updated = RtspDigestProxy.injectAuthHeader(req, "Digest username=\"admin\"")
        assertTrue(updated.contains("Authorization: Digest username=\"admin\"\r\n\r\n"))
        assertEquals(
            "Digest realm=\"test\"",
            RtspDigestProxy.extractHeader("RTSP/1.0 401\r\nWWW-Authenticate: Digest realm=\"test\"\r\n\r\n", "WWW-Authenticate")
        )
    }
}
