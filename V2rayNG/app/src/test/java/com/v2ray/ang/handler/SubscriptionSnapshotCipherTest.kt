package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator

class SubscriptionSnapshotCipherTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = SubscriptionSnapshotCipher(SnapshotKeyProvider { key })

    @Test
    fun `does not create a replacement key when snapshot data may already exist`() {
        assertTrue(SnapshotKeyPolicy.canCreateKey(false, false, false))
        assertTrue(SnapshotKeyPolicy.canCreateKey(true, true, true))
        assertTrue(!SnapshotKeyPolicy.canCreateKey(false, true, false))
        assertTrue(!SnapshotKeyPolicy.canCreateKey(false, false, true))
    }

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
    fun `snapshot codec round trips validated payloads`() {
        val snapshot = SubscriptionSnapshot(
            subscriptionId = "sub-1",
            createdAtMillis = 10L,
            serverGuids = listOf("guid-1"),
            profiles = listOf(
                SubscriptionSnapshotProfile("guid-1", """{"configType":"VMESS"}""", "vmess://secret", """{"testDelayMillis":42}"""),
            ),
            selectedGuid = "guid-1",
        )

        val encoded = SubscriptionSnapshotCodec.serialize(snapshot)
        val decoded = SubscriptionSnapshotCodec.deserialize(encoded, "sub-1")

        assertEquals(snapshot, decoded)
        assertNull(SubscriptionSnapshotCodec.deserialize(encoded, "other-sub"))
    }

    @Test
    fun `snapshot codec rejects malformed profile JSON`() {
        val snapshot = SubscriptionSnapshot(
            subscriptionId = "sub-1",
            createdAtMillis = 10L,
            serverGuids = listOf("guid-1"),
            profiles = listOf(SubscriptionSnapshotProfile("guid-1", "{broken", null, null)),
            selectedGuid = null,
        )

        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionSnapshotCodec.serialize(snapshot)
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

    @Test
    fun `repository alternates slots and loads the newest generation`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "first")))
        assertTrue(repository.save(sampleSnapshot(createdAt = 20L, remark = "second")))
        val restored = repository.loadLatest("sub-1")

        assertEquals(2L, restored?.generation)
        assertTrue(restored?.profiles?.first()?.profileJson?.contains("second") == true)
        assertEquals(2, backing.size)
    }

    @Test
    fun `repository keeps the previous verified slot when a new write fails verification`() {
        val backing = mutableMapOf<String, ByteArray>()
        var writes = 0
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                writes++
                backing[key] = if (writes == 2) byteArrayOf(1, 2, 3) else value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "last-good")))
        assertTrue(!repository.save(sampleSnapshot(createdAt = 20L, remark = "unverified")))
        assertEquals(1L, repository.loadLatest("sub-1")?.generation)
        assertTrue(repository.loadLatest("sub-1")?.profiles?.first()?.profileJson?.contains("last-good") == true)
        assertEquals(1, backing.size)
    }

    @Test
    fun `repository can reload the exact pinned generation after a newer backup is saved`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "last-good")))
        val targetSlot = repository.loadLatestSlot("sub-1")
        val target = repository.loadLatest("sub-1")
        assertTrue(repository.save(sampleSnapshot(createdAt = 20L, remark = "intermediate")))

        val pinned = repository.loadExact("sub-1", targetSlot!!, target!!.generation)
        assertTrue(pinned?.profiles?.first()?.profileJson?.contains("last-good") == true)
        assertTrue(repository.loadLatest("sub-1")?.profiles?.first()?.profileJson?.contains("intermediate") == true)
    }

    @Test
    fun `repository never overwrites a slot pinned by an interrupted restore`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "pinned")))
        val pinnedSlot = repository.loadLatestSlot("sub-1")!!
        val pinnedGeneration = repository.loadLatest("sub-1")!!.generation

        assertTrue(repository.save(sampleSnapshot(createdAt = 20L, remark = "refresh"), protectedSlot = pinnedSlot))

        val pinned = repository.loadExact("sub-1", pinnedSlot, pinnedGeneration)
        assertTrue(pinned?.profiles?.first()?.profileJson?.contains("pinned") == true)
        assertTrue(repository.loadLatest("sub-1")?.profiles?.first()?.profileJson?.contains("refresh") == true)
    }

    @Test
    fun `repository falls back to the remaining valid slot after corruption`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "one")))
        assertTrue(repository.save(sampleSnapshot(createdAt = 20L, remark = "two")))
        val newestKey = backing.keys.first { it.endsWith("_B") }
        backing[newestKey] = backing.getValue(newestKey).copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }

        assertEquals(1L, repository.loadLatest("sub-1")?.generation)
    }

    @Test
    fun `repository enforces snapshot expiry and subscription isolation`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        var now = 1L
        val repository = SubscriptionSnapshotRepository(store, cipher) { now }

        assertTrue(repository.save(sampleSnapshot(createdAt = 1L, remark = "expired")))
        now = 8L * 24L * 60L * 60L * 1000L
        assertNull(repository.loadLatest("sub-1"))
        assertNull(repository.loadLatest("sub-2"))
    }

    @Test
    fun `repository detects unreadable orphan snapshot blobs`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "last-good")))
        val slot = repository.loadLatestSlot("sub-1")!!
        val key = backing.keys.first { it.endsWith("_$slot") }
        backing[key] = byteArrayOf(1, 2, 3) // The encrypted blob exists but cannot be decrypted.

        assertTrue(repository.hasAny("sub-1"))
        assertTrue(!repository.hasAny("sub-2"))
    }

    @Test
    fun `repository deletion fails closed when a blob remains after remove`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) {
                if (!key.endsWith("_A")) backing.remove(key)
            }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "keep")))
        assertThrows(IllegalStateException::class.java) {
            repository.delete("sub-1")
        }
        assertTrue(repository.hasAny("sub-1"))
    }

    @Test
    fun `repository deletion fails closed when storage cannot be read back`() {
        val backing = mutableMapOf<String, ByteArray>()
        var failReads = false
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? {
                if (failReads) throw IllegalStateException("simulated MMKV read failure")
                return backing[key]
            }
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) {
                backing.remove(key)
            }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "keep")))
        failReads = true
        assertThrows(IllegalStateException::class.java) {
            repository.delete("sub-1")
        }
    }

    @Test
    fun `repository deletion removes both slots for one subscription only`() {
        val backing = mutableMapOf<String, ByteArray>()
        val store = object : SnapshotBlobStore {
            override fun read(key: String): ByteArray? = backing[key]
            override fun write(key: String, value: ByteArray): Boolean {
                backing[key] = value.copyOf()
                return true
            }
            override fun remove(key: String) { backing.remove(key) }
        }
        val repository = SubscriptionSnapshotRepository(store, cipher) { 100L }

        assertTrue(repository.save(sampleSnapshot(createdAt = 10L, remark = "one")))
        assertTrue(repository.save(sampleSnapshot(subscriptionId = "sub-2", createdAt = 10L, remark = "other")))
        repository.delete("sub-1")

        assertNull(repository.loadLatest("sub-1"))
        assertEquals("sub-2", repository.loadLatest("sub-2")?.subscriptionId)
    }

    private fun sampleSnapshot(
        subscriptionId: String = "sub-1",
        createdAt: Long,
        remark: String,
    ) = SubscriptionSnapshot(
        subscriptionId = subscriptionId,
        createdAtMillis = createdAt,
        serverGuids = listOf("guid-1"),
        profiles = listOf(
            SubscriptionSnapshotProfile(
                guid = "guid-1",
                profileJson = """{"configType":"VMESS","remarks":"$remark"}""",
                rawConfig = "vmess://secret",
                affiliationJson = """{"testDelayMillis":42}""",
            ),
        ),
        selectedGuid = "guid-1",
    )

}
