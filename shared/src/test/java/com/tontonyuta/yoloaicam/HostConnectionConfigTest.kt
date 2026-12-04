package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HostConnectionConfigTest {
    @Test
    fun parsesPairingJsonCorrectly() {
        val json = """{"lan":"http://192.168.1.50:8080/","remote":"https://abc.pinggy-free.link/","pin":"1234"}"""
        val cfg = HostConnectionConfig.fromInput(json)
        assertNotNull(cfg)
        assertEquals("http://192.168.1.50:8080", cfg?.lanUrl)
        assertEquals("https://abc.pinggy-free.link", cfg?.remoteUrl)
        assertEquals("1234", cfg?.pin)
    }

    @Test
    fun parsesLanAndRemoteUrls() {
        val lan = HostConnectionConfig.fromInput("http://192.168.1.10:8080", "999")
        assertEquals("http://192.168.1.10:8080", lan?.lanUrl)
        assertEquals("", lan?.remoteUrl)
        assertEquals("999", lan?.pin)

        val remote = HostConnectionConfig.fromInput("https://demo.lhr.life/", "999")
        assertEquals("", remote?.lanUrl)
        assertEquals("https://demo.lhr.life", remote?.remoteUrl)
    }

    @Test
    fun rejectsInvalidInput() {
        assertNull(HostConnectionConfig.fromInput("not-a-url"))
        assertNull(HostConnectionConfig.fromInput(""))
    }
}
