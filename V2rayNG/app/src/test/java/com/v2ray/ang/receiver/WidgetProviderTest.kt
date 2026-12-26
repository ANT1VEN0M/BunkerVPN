package com.v2ray.ang.receiver

import com.v2ray.ang.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WidgetProviderTest {

    @Test
    fun runningStatesAreRecognizedOnlyForExpectedActions() {
        assertEquals(true, WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_RUNNING))
        assertEquals(true, WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_START_SUCCESS))
    }

    @Test
    fun stoppedStatesAreRecognizedOnlyForExpectedActions() {
        assertEquals(false, WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_NOT_RUNNING))
        assertEquals(false, WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_START_FAILURE))
        assertEquals(false, WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_STOP_SUCCESS))
    }

    @Test
    fun unrelatedMessagesDoNotUpdateWidgetState() {
        assertNull(WidgetProvider.resolveWidgetActivityState(0))
        assertNull(WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_START))
        assertNull(WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_STATE_STOP))
        assertNull(WidgetProvider.resolveWidgetActivityState(AppConfig.MSG_MEASURE_DELAY_RESULT))
    }
}
