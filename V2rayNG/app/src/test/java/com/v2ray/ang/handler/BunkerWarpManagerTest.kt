package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BunkerWarpManagerTest {
    @Test
    fun warpEndpointsAreUniqueCloudflareEdges() {
        val endpoints = BunkerWarpManager.warpEndpoints()
        assertEquals(endpoints.size, endpoints.distinct().size)
        assertTrue(endpoints.contains("162.159.192.1"))
        assertTrue(endpoints.all { it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) })
    }

    @Test
    fun warpPortsContainStealthAndStandardPorts() {
        val ports = BunkerWarpManager.warpPorts()
        assertTrue(ports.containsAll(listOf("880", "2408", "443", "500", "1701", "4500")))
    }

    @Test
    fun pickedEndpointAndPortComeFromPools() {
        repeat(20) {
            val (endpoint, port) = BunkerWarpManager.pickWarpEndpointAndPort()
            assertTrue(endpoint in BunkerWarpManager.warpEndpoints())
            assertTrue(port in BunkerWarpManager.warpPorts())
        }
    }
}
