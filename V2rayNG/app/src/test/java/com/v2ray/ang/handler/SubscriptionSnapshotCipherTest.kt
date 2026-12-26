package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.Key
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SubscriptionSnapshotCipherTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = SubscriptionSnapshotCipher(SnapshotKeyProvider { key })

    @Test
    fun `encrypts and decrypts a snapshot`() {
        val plaintext = """{"subscriptionId":"sub-1","serverGuids":["a","b"]}""".toByteArray()

        val encrypted = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, plaintext)
        val restored = cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, encrypted)

        assertArrayEquals(plaintext, restored)
        assertNotEquals(String(plaintext), String(encrypted))
    }

    @Test
    fun `uses a fresh IV for each write`() {
        val plaintext = "same snapshot".toByteArray()

        val first = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, plaintext)
        val second = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, plaintext)

        assertNotEquals(first.toList(), second.toList())
        assertArrayEquals(plaintext, cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, first))
        assertArrayEquals(plaintext, cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, second))
    }

    @Test
    fun `rejects a blob copied to another subscription`() {
        val encrypted = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, byteArrayOf(1, 2, 3))

        assertThrows(Exception::class.java) {
            cipher.decrypt("sub-2", SubscriptionSnapshotCipher.SLOT_A, encrypted)
        }
    }

    @Test
    fun `rejects a blob copied to another slot`() {
        val encrypted = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, byteArrayOf(1, 2, 3))

        assertThrows(Exception::class.java) {
            cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_B, encrypted)
        }
    }

    @Test
    fun `rejects ciphertext tampering`() {
        val encrypted = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, ByteArray(64) { it.toByte() })
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 0x01).toByte()

        assertThrows(Exception::class.java) {
            cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, encrypted)
        }
    }

    @Test
    fun `rejects unsupported envelope version`() {
        val encrypted = cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, byteArrayOf(1, 2, 3))
        encrypted[4] = 2

        assertThrows(IllegalArgumentException::class.java) {
            cipher.decrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, encrypted)
        }
    }

    @Test
    fun `rejects payloads over the configured size cap`() {
        val oversized = ByteArray(SubscriptionSnapshotCipher.MAX_PLAINTEXT_BYTES + 1)

        assertThrows(IllegalArgumentException::class.java) {
            cipher.encrypt("sub-1", SubscriptionSnapshotCipher.SLOT_A, oversized)
        }
    }

    @Test
    fun `snapshot validation rejects cross subscription and dangling selection`() {
        val valid = SubscriptionSnapshot(
            subscriptionId = "sub-1",
            createdAtMillis = 1L,
            serverGuids = listOf("guid-1"),
            profiles = listOf(SubscriptionSnapshotProfile("guid-1", "{}", null, null)),
            selectedGuid = "guid-1",
        )

        assertTrue(valid.validate("sub-1"))
        assertTrue(!valid.validate("sub-2"))
        assertTrue(!valid.copy(selectedGuid = "missing").validate("sub-1"))
    }
}
