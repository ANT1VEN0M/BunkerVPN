package com.v2ray.ang.ui.main

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PrimaryConnectionActionTest {

    @Test
    fun primaryButtonStartsWhenVpnIsStopped() {
        assertEquals(PrimaryConnectionAction.CONNECT, primaryConnectionAction(isRunning = false))
    }

    @Test
    fun primaryButtonStopsWhenVpnIsRunning() {
        assertEquals(PrimaryConnectionAction.DISCONNECT, primaryConnectionAction(isRunning = true))
    }
}
