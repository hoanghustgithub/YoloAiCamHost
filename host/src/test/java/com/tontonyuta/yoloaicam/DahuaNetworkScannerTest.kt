package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Test

class DahuaNetworkScannerTest {

    @Test
    fun extractSubnetPrefixes_deduplicatesAndFormats24Prefixes() {
        val prefixes = DahuaNetworkScanner.extractSubnetPrefixes(
            listOf("192.168.194.1", "192.168.194.168", "192.168.0.102", "invalid")
        )
        assertEquals(listOf("192.168.194", "192.168.0"), prefixes)
    }
}
