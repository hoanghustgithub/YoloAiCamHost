package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteTunnelUrlParserTest {
    @Test
    fun ignoresDashboardUrlAndExtractsRealPinggyTunnelUrl() {
        val sample = """
            \u001B[32mDashboard: https://dashboard.pinggy.io\u001B[0m
            http://bgdpe-42-118-229-204.run.pinggy-free.link
            https://bgdpe-42-118-229-204.run.pinggy-free.link
        """.trimIndent()
        assertEquals(
            "https://bgdpe-42-118-229-204.run.pinggy-free.link",
            RemoteTunnelManager.extractTunnelUrl(sample)
        )
    }

    @Test
    fun returnsNullWhenOnlyDashboardPresent() {
        assertNull(RemoteTunnelManager.extractTunnelUrl("Visit https://dashboard.pinggy.io for stats"))
    }
}
