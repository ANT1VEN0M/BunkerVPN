package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Proxy

class BunkerSpeedtestManagerTest {

    @Test
    fun `positive port creates local HTTP proxy`() {
        val proxy = BunkerSpeedtestManager.createHttpProxy(10809)

        assertEquals(Proxy.Type.HTTP, proxy?.type())
        assertEquals(InetSocketAddress("127.0.0.1", 10809), proxy?.address())
    }

    @Test
    fun `zero port keeps direct connection mode`() {
        assertNull(BunkerSpeedtestManager.createHttpProxy(0))
    }

    @Test
    fun `negative port keeps direct connection mode`() {
        assertNull(BunkerSpeedtestManager.createHttpProxy(-1))
    }
}
