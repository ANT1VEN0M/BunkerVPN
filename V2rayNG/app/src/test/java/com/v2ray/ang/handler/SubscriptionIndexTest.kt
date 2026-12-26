package com.v2ray.ang.handler

import android.util.Log
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockStatic

class SubscriptionIndexTest {
    @Test
    fun duplicateIdsKeepTheirFirstPosition() {
        assertEquals(
            listOf("second", "first", "third"),
            SubscriptionIndexCodec.decode("""["second","first","second","third","first"]"""),
        )
    }

    @Test
    fun staleRemovedIdsAreNotRepublished() {
        assertEquals(
            listOf("active", "next"),
            SubscriptionIndexCodec.filterExisting(
                listOf("removed", "active", "active", "next"),
                setOf("active", "next"),
            ),
        )
    }

    @Test
    fun blankAndEmptyIndexesRemainEmpty() {
        assertEquals(emptyList<String>(), SubscriptionIndexCodec.decode(null))
        listOf("", " ", "[]", "null").forEach { stored ->
            assertEquals(emptyList<String>(), SubscriptionIndexCodec.decode(stored))
        }
    }

    @Test
    fun malformedIndexKeepsTheExistingEmptyFallback() {
        mockStatic(Log::class.java).use {
            assertEquals(emptyList<String>(), SubscriptionIndexCodec.decode("{"))
        }
    }
}
