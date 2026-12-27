package com.v2ray.ang.handler

import com.tencent.mmkv.MMKV
import java.security.MessageDigest

internal interface SnapshotBlobStore {
    fun read(key: String): ByteArray?
    fun write(key: String, value: ByteArray): Boolean
    fun remove(key: String)
}

internal class MmkvSnapshotBlobStore(
    private val storage: MMKV,
) : SnapshotBlobStore {
    override fun read(key: String): ByteArray? = storage.decodeBytes(key)

    override fun write(key: String, value: ByteArray): Boolean = storage.encode(key, value)

    override fun remove(key: String) {
        storage.remove(key)
    }
}

/**
 * Stores two independently encrypted snapshots per subscription. Writes replace the older
 * slot only after the new blob can be read back, authenticated, decoded, and validated.
 *
 * Callers must serialize access with the profile-index lock so updates from the main and
 * background processes cannot race while choosing the next generation/slot.
 */
internal class SubscriptionSnapshotRepository(
    private val store: SnapshotBlobStore,
    private val cipher: SubscriptionSnapshotCipher,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun save(snapshot: SubscriptionSnapshot, protectedSlot: String? = null): Boolean {
        if (!snapshot.validate(snapshot.subscriptionId)) return false
        val current = readSlots(snapshot.subscriptionId)
        val maxGeneration = current.maxOfOrNull { it.snapshot.generation } ?: 0L
        if (maxGeneration == Long.MAX_VALUE) return false

        val next = snapshot.copy(generation = maxGeneration + 1L)
        // A pending restore marker pins its source slot/generation until restore completes.
        // Never overwrite that slot during an intervening subscription refresh.
        val writableSlots = listOf(
            SubscriptionSnapshotCipher.SLOT_A,
            SubscriptionSnapshotCipher.SLOT_B,
        ).filter { it != protectedSlot }
        val targetSlot = writableSlots.firstOrNull { slot ->
            current.none { it.slot == slot }
        } ?: current
            .filter { it.slot in writableSlots }
            .minByOrNull { it.snapshot.generation }
            ?.slot
            ?: return false

        val encrypted = runCatching {
            cipher.encrypt(
                subscriptionId = next.subscriptionId,
                slot = targetSlot,
                plaintext = SubscriptionSnapshotCodec.serialize(next),
            )
        }.getOrNull() ?: return false

        val key = storageKey(next.subscriptionId, targetSlot)
        val written = runCatching { store.write(key, encrypted) }.getOrDefault(false)
        if (!written) return false

        val verified = readSlot(next.subscriptionId, targetSlot)
        if (verified?.snapshot != next) {
            runCatching { store.remove(key) }
            return false
        }
        return true
    }

    /** Returns true when either encrypted slot exists, even if its payload is no longer readable. */
    fun hasAny(subscriptionId: String): Boolean {
        if (subscriptionId.isBlank()) return false
        return runCatching {
            store.read(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_A)) != null ||
                store.read(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_B)) != null
        }.getOrDefault(true)
    }

    fun loadLatest(subscriptionId: String): SubscriptionSnapshot? {
        if (subscriptionId.isBlank()) return null
        return latestStoredSnapshot(subscriptionId)?.snapshot
    }

    fun loadLatestSlot(subscriptionId: String): String? {
        if (subscriptionId.isBlank()) return null
        return latestStoredSnapshot(subscriptionId)?.slot
    }

    fun loadExact(
        subscriptionId: String,
        slot: String,
        generation: Long,
    ): SubscriptionSnapshot? {
        if (subscriptionId.isBlank() || slot !in setOf(SubscriptionSnapshotCipher.SLOT_A, SubscriptionSnapshotCipher.SLOT_B)) {
            return null
        }
        return readSlot(subscriptionId, slot, enforceAge = false)
            ?.takeIf { it.snapshot.generation == generation }
            ?.snapshot
    }

    private fun latestStoredSnapshot(subscriptionId: String): StoredSnapshot? =
        readSlots(subscriptionId)
            .maxWithOrNull(compareBy<StoredSnapshot> { it.snapshot.generation }.thenBy { it.snapshot.createdAtMillis })

    /** Deletes both slots and verifies that neither encrypted blob remains. */
    fun delete(subscriptionId: String): Boolean {
        if (subscriptionId.isBlank()) return false
        return runCatching {
            store.remove(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_A))
            store.remove(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_B))
            store.read(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_A)) == null &&
                store.read(storageKey(subscriptionId, SubscriptionSnapshotCipher.SLOT_B)) == null
        }.getOrDefault(false)
    }

    private fun readSlots(subscriptionId: String): List<StoredSnapshot> =
        listOf(SubscriptionSnapshotCipher.SLOT_A, SubscriptionSnapshotCipher.SLOT_B)
            .mapNotNull { slot -> readSlot(subscriptionId, slot) }

    private fun readSlot(
        subscriptionId: String,
        slot: String,
        enforceAge: Boolean = true,
    ): StoredSnapshot? {
        val blob = runCatching { store.read(storageKey(subscriptionId, slot)) }.getOrNull() ?: return null
        val plaintext = runCatching { cipher.decrypt(subscriptionId, slot, blob) }.getOrNull() ?: return null
        val snapshot = SubscriptionSnapshotCodec.deserialize(plaintext, subscriptionId) ?: return null
        // A pinned generation belongs to an in-flight recovery transaction. Its TTL must not
        // invalidate the transaction halfway through; normal "latest" selection still enforces TTL.
        if (enforceAge) {
            val age = nowMillis() - snapshot.createdAtMillis
            if (age < -MAX_FUTURE_SKEW_MILLIS || age > MAX_AGE_MILLIS) return null
        }
        return StoredSnapshot(slot, snapshot)
    }

    private fun storageKey(subscriptionId: String, slot: String): String =
        "$KEY_PREFIX${sha256(subscriptionId)}_$slot"

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    private data class StoredSnapshot(
        val slot: String,
        val snapshot: SubscriptionSnapshot,
    )

    private companion object {
        const val KEY_PREFIX = "bunker_subscription_snapshot_"
        const val MAX_AGE_MILLIS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_FUTURE_SKEW_MILLIS = 5L * 60L * 1000L
    }
}
