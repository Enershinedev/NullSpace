package com.mirage.vpn.vpn.adaptive

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Provides domain-separated HMAC-SHA256 digests for persistent strategy history (spec 9.1).
 *
 * When persistent history is disabled (`adaptiveRemember == false`), callers must never
 * pass `createIfMissing = true` so no Keystore key is created.
 * Any Keystore failure degrades gracefully to `null` (operate without disk memory).
 */
internal interface HistoryKeyProvider {
    fun macHex(purpose: String, fields: List<String>, createIfMissing: Boolean): String?

    companion object {
        const val KEYSTORE_ALIAS = "nullspace.adaptive.history.v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val HMAC_ALGORITHM = "HmacSHA256"

        internal fun encodeDomainSeparated(purpose: String, fields: List<String>): ByteArray {
            val purposeBytes = purpose.toByteArray(StandardCharsets.UTF_8)
            val fieldBytes = fields.map { it.toByteArray(StandardCharsets.UTF_8) }
            val totalSize = 4 + purposeBytes.size + fieldBytes.sumOf { 4 + it.size }
            val buf = ByteBuffer.allocate(totalSize)
            buf.putInt(purposeBytes.size)
            buf.put(purposeBytes)
            for (bytes in fieldBytes) {
                buf.putInt(bytes.size)
                buf.put(bytes)
            }
            return buf.array()
        }

        internal fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Android Keystore backed HMAC-SHA256 key provider using alias `nullspace.adaptive.history.v1`.
 */
internal class AndroidKeystoreHistoryKeyProvider : HistoryKeyProvider {
    private val lock = Any()

    override fun macHex(purpose: String, fields: List<String>, createIfMissing: Boolean): String? =
        runCatching {
            val key = getOrCreateKey(createIfMissing) ?: return null
            val mac = Mac.getInstance(HistoryKeyProvider.HMAC_ALGORITHM)
            mac.init(key)
            val payload = HistoryKeyProvider.encodeDomainSeparated(purpose, fields)
            HistoryKeyProvider.bytesToHex(mac.doFinal(payload))
        }.getOrNull()

    private fun getOrCreateKey(createIfMissing: Boolean): SecretKey? = synchronized(lock) {
        val ks = KeyStore.getInstance(HistoryKeyProvider.ANDROID_KEYSTORE)
        ks.load(null)
        if (ks.containsAlias(HistoryKeyProvider.KEYSTORE_ALIAS)) {
            return@synchronized ks.getKey(HistoryKeyProvider.KEYSTORE_ALIAS, null) as? SecretKey
        }
        if (!createIfMissing) {
            return@synchronized null
        }
        val keyGen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
            HistoryKeyProvider.ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            HistoryKeyProvider.KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_SIGN,
        ).build()
        keyGen.init(spec)
        keyGen.generateKey()
    }
}

/**
 * In-memory HMAC-SHA256 key provider for pure JVM tests.
 */
internal class InMemoryHistoryKeyProvider(
    initialKey: ByteArray? = null,
    private val failAll: Boolean = false,
) : HistoryKeyProvider {
    private var secretKey: SecretKey? = initialKey?.let { SecretKeySpec(it.copyOf(), HistoryKeyProvider.HMAC_ALGORITHM) }
    var keyCreatedCount: Int = 0
        private set

    override fun macHex(purpose: String, fields: List<String>, createIfMissing: Boolean): String? {
        if (failAll) return null
        val key = secretKey ?: if (createIfMissing) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            keyCreatedCount++
            SecretKeySpec(bytes, HistoryKeyProvider.HMAC_ALGORITHM).also { secretKey = it }
        } else {
            return null
        }
        return runCatching {
            val mac = Mac.getInstance(HistoryKeyProvider.HMAC_ALGORITHM)
            mac.init(key)
            val payload = HistoryKeyProvider.encodeDomainSeparated(purpose, fields)
            HistoryKeyProvider.bytesToHex(mac.doFinal(payload))
        }.getOrNull()
    }
}
