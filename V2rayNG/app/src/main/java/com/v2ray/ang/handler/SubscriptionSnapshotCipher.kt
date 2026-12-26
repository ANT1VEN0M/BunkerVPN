package com.v2ray.ang.handler

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.tencent.mmkv.MMKV
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun interface SnapshotKeyProvider {
    fun getOrCreateKey(): SecretKey
}

internal object SnapshotKeyPolicy {
    fun canCreateKey(aliasExists: Boolean, initializationMarkerExists: Boolean, hasStoredSnapshots: Boolean): Boolean {
        return aliasExists || (!initializationMarkerExists && !hasStoredSnapshots)
    }
}

/**
 * Encrypts subscription snapshots before they are written to persistent storage.
 *
 * The subscription ID and slot are authenticated as AAD, so a valid blob cannot be
 * copied to another subscription or slot and then successfully decrypted.
 */
internal class SubscriptionSnapshotCipher(
    private val keyProvider: SnapshotKeyProvider,
) {
    fun encrypt(subscriptionId: String, slot: String, plaintext: ByteArray): ByteArray {
        require(subscriptionId.isNotBlank()) { "Subscription ID must not be blank" }
        require(slot == SLOT_A || slot == SLOT_B) { "Unknown snapshot slot" }
        require(plaintext.isNotEmpty() && plaintext.size <= MAX_PLAINTEXT_BYTES) {
            "Snapshot payload is empty or exceeds the size limit"
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
        cipher.updateAAD(associatedData(subscriptionId, slot))
        val encrypted = cipher.doFinal(plaintext)
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Unexpected AES-GCM IV size" }

        return ByteBuffer.allocate(HEADER_BYTES + iv.size + encrypted.size)
            .putInt(MAGIC)
            .put(VERSION.toByte())
            .put(iv.size.toByte())
            .put(iv)
            .put(encrypted)
            .array()
    }

    @Throws(GeneralSecurityException::class)
    fun decrypt(subscriptionId: String, slot: String, blob: ByteArray): ByteArray {
        require(subscriptionId.isNotBlank()) { "Subscription ID must not be blank" }
        require(slot == SLOT_A || slot == SLOT_B) { "Unknown snapshot slot" }
        require(blob.size in (HEADER_BYTES + GCM_IV_BYTES + GCM_TAG_BYTES)..MAX_BLOB_BYTES) {
            "Snapshot blob has an invalid size"
        }

        val buffer = ByteBuffer.wrap(blob)
        require(buffer.int == MAGIC) { "Snapshot magic does not match" }
        val version = buffer.get().toInt() and 0xff
        require(version == VERSION) { "Unsupported snapshot version: $version" }
        val ivLength = buffer.get().toInt() and 0xff
        require(ivLength == GCM_IV_BYTES && buffer.remaining() > ivLength + GCM_TAG_BYTES) {
            "Snapshot header is invalid"
        }
        val iv = ByteArray(ivLength).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(associatedData(subscriptionId, slot))
        return cipher.doFinal(ciphertext)
    }

    private fun associatedData(subscriptionId: String, slot: String): ByteArray =
        "$AAD_PREFIX|$VERSION|$subscriptionId|$slot".toByteArray(StandardCharsets.UTF_8)

    companion object {
        const val SLOT_A = "A"
        const val SLOT_B = "B"
        const val MAX_PLAINTEXT_BYTES = 2 * 1024 * 1024
        private const val MAX_BLOB_BYTES = MAX_PLAINTEXT_BYTES + 128
        private const val MAGIC = 0x424B5350 // BKSP
        private const val VERSION = 1
        private const val HEADER_BYTES = 6
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AAD_PREFIX = "bunker-subscription-snapshot"
    }
}

/**
 * Android Keystore-backed key provider. An existing but unusable key is never silently
 * replaced: doing so would make existing snapshots appear to be recoverable when they are not.
 */
internal class AndroidKeystoreSnapshotKeyProvider(
    private val snapshotStorage: MMKV,
) : SnapshotKeyProvider {
    override fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) {
            val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                ?: throw GeneralSecurityException("Existing snapshot key is unavailable")
            if (!snapshotStorage.containsKey(KEY_INITIALIZED)) {
                if (!snapshotStorage.encode(KEY_INITIALIZED, true)) {
                    throw GeneralSecurityException("Could not persist snapshot key state")
                }
            }
            return existingKey
        }

        val hasStoredSnapshots = snapshotStorage.allKeys().orEmpty()
            .any { it.startsWith(SNAPSHOT_KEY_PREFIX) }
        if (!SnapshotKeyPolicy.canCreateKey(
                aliasExists = false,
                initializationMarkerExists = snapshotStorage.containsKey(KEY_INITIALIZED),
                hasStoredSnapshots = hasStoredSnapshots,
            )
        ) {
            throw GeneralSecurityException(
                "Snapshot encryption key is missing; refusing to replace the key and invalidate backups"
            )
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        val generatedKey = generator.generateKey()
        if (!snapshotStorage.encode(KEY_INITIALIZED, true)) {
            keyStore.deleteEntry(KEY_ALIAS)
            throw GeneralSecurityException("Could not persist snapshot key state")
        }
        return generatedKey
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "bunker_subscription_snapshot_v1"
        const val KEY_INITIALIZED = "bunker_snapshot_key_initialized"
        const val SNAPSHOT_KEY_PREFIX = "bunker_subscription_snapshot_"
    }
}
