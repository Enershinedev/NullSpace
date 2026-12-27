package com.mirage.vpn.vpn.adaptive

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object ProbeProtocol {
    const val VERSION = 1
    const val MSG_RUN = 1
    const val MSG_CANCEL = 2
    const val MSG_DONE = 3

    const val MAX_PAYLOAD_BYTES = 4096
    const val MAX_ID_LENGTH = 128
    const val MAX_DIGEST_LENGTH = 128
    const val MAX_NONCE_LENGTH = 64
    const val MIN_DIGEST_LENGTH = 16
    const val MIN_NONCE_LENGTH = 16

    const val TOTAL_PROBE_TIMEOUT_MS = 8_000L
    const val BIND_TIMEOUT_MS = 1_500L
    const val SOCKS_TIMEOUT_MS = 1_500L
    const val HTTP_TARGET_TIMEOUT_MS = 3_000L
    const val CLEANUP_TIMEOUT_MS = 2_000L

    private const val KEY_REQUEST_ID = "req_id"
    private const val KEY_PROFILE_ID = "prof_id"
    private const val KEY_STRATEGY_ID = "strat"
    private const val KEY_CONFIG_DIGEST = "cfg_dig"
    private const val KEY_SETTINGS_DIGEST = "set_dig"
    private const val KEY_NONCE = "nonce"
    private const val KEY_NET_HANDLE = "net_h"
    private const val KEY_EXPIRES_ELAPSED = "exp_ms"
    private const val KEY_ADDRESS_BYTES = "addr_b"

    private const val KEY_OUTCOME = "outcome"
    private const val KEY_ACTUAL_ENGINE = "engine"
    private const val KEY_ELAPSED_BUCKET = "elapsed_b"
    private const val KEY_FINISHED_ELAPSED = "fin_ms"

    fun elapsedBucketOf(elapsedMs: Long): Int {
        if (elapsedMs <= 0L) return 0
        val bucketed = ((elapsedMs + 49L) / 50L) * 50L
        return bucketed.coerceIn(50L, 60_000L).toInt()
    }

    fun isSendingUidAllowed(sendingUid: Int, myUid: Int): Boolean =
        sendingUid >= 0 && sendingUid == myUid

    fun validateRunRequest(request: ProbeRunRequest, nowElapsedMs: Long): String? {
        if (request.protocolVersion != VERSION) return "bad_version"
        if (request.requestId <= 0L) return "bad_request_id"
        if (request.profileId.isBlank() || request.profileId.length > MAX_ID_LENGTH) return "bad_profile_id"
        if (request.expectedConfigDigest.length !in MIN_DIGEST_LENGTH..MAX_DIGEST_LENGTH) return "bad_config_digest"
        if (request.settingsDigest.length !in MIN_DIGEST_LENGTH..MAX_DIGEST_LENGTH) return "bad_settings_digest"
        if (request.nonce.length !in MIN_NONCE_LENGTH..MAX_NONCE_LENGTH) return "bad_nonce"
        if (request.expiresElapsedMs <= nowElapsedMs) return "expired"
        val addr = request.addressBytes
        when (request.strategyId) {
            StrategyId.DNS_V4 -> if (addr == null || addr.size != 4) return "bad_address_v4"
            StrategyId.DNS_V6 -> if (addr == null || addr.size != 16) return "bad_address_v6"
            else -> if (addr != null) return "unexpected_address"
        }
        val estimatedBytes = estimateRunPayloadBytes(request)
        if (estimatedBytes > MAX_PAYLOAD_BYTES) return "payload_too_large"
        return null
    }

    fun estimateRunPayloadBytes(request: ProbeRunRequest): Int =
        request.profileId.toByteArray(StandardCharsets.UTF_8).size +
            request.strategyId.name.length +
            request.expectedConfigDigest.length +
            request.settingsDigest.length +
            request.nonce.length +
            (request.addressBytes?.size ?: 0) +
            128 // overhead for numeric fields and bundle keys

    fun encodeRunMessage(request: ProbeRunRequest, replyTo: Messenger): Message {
        val bundle = Bundle().apply {
            putLong(KEY_REQUEST_ID, request.requestId)
            putString(KEY_PROFILE_ID, request.profileId)
            putString(KEY_STRATEGY_ID, request.strategyId.name)
            putString(KEY_CONFIG_DIGEST, request.expectedConfigDigest)
            putString(KEY_SETTINGS_DIGEST, request.settingsDigest)
            putString(KEY_NONCE, request.nonce)
            putLong(KEY_NET_HANDLE, request.networkHandle)
            putLong(KEY_EXPIRES_ELAPSED, request.expiresElapsedMs)
            request.addressBytes?.let { putByteArray(KEY_ADDRESS_BYTES, it.copyOf()) }
        }
        return Message.obtain(null, MSG_RUN, request.protocolVersion, 0).apply {
            data = bundle
            this.replyTo = replyTo
        }
    }

    fun decodeRunMessage(msg: Message): ProbeRunRequest? {
        if (msg.what != MSG_RUN) return null
        val version = msg.arg1
        val bundle = msg.peekData() ?: return null
        val requestId = bundle.getLong(KEY_REQUEST_ID, -1L)
        val profileId = bundle.getString(KEY_PROFILE_ID) ?: return null
        val strategyName = bundle.getString(KEY_STRATEGY_ID) ?: return null
        val strategyId = StrategyId.parseOrNull(strategyName) ?: return null
        val configDigest = bundle.getString(KEY_CONFIG_DIGEST) ?: return null
        val settingsDigest = bundle.getString(KEY_SETTINGS_DIGEST) ?: return null
        val nonce = bundle.getString(KEY_NONCE) ?: return null
        val networkHandle = bundle.getLong(KEY_NET_HANDLE, 0L)
        val expiresElapsedMs = bundle.getLong(KEY_EXPIRES_ELAPSED, 0L)
        val addressBytes = bundle.getByteArray(KEY_ADDRESS_BYTES)?.copyOf()
        return ProbeRunRequest(
            protocolVersion = version,
            requestId = requestId,
            profileId = profileId,
            strategyId = strategyId,
            expectedConfigDigest = configDigest,
            settingsDigest = settingsDigest,
            nonce = nonce,
            networkHandle = networkHandle,
            expiresElapsedMs = expiresElapsedMs,
            addressBytes = addressBytes,
        )
    }

    fun encodeCancelMessage(requestId: Long): Message {
        val bundle = Bundle().apply {
            putLong(KEY_REQUEST_ID, requestId)
        }
        return Message.obtain(null, MSG_CANCEL, VERSION, 0).apply {
            data = bundle
        }
    }

    fun decodeCancelMessage(msg: Message): ProbeCancelRequest? {
        if (msg.what != MSG_CANCEL) return null
        val bundle = msg.peekData() ?: return null
        val requestId = bundle.getLong(KEY_REQUEST_ID, -1L)
        if (msg.arg1 != VERSION || requestId <= 0L) return null
        return ProbeCancelRequest(protocolVersion = msg.arg1, requestId = requestId)
    }

    fun encodeDoneMessage(response: ProbeDoneResponse): Message {
        val bundle = Bundle().apply {
            putLong(KEY_REQUEST_ID, response.requestId)
            putString(KEY_OUTCOME, response.outcome.name)
            response.actualEngine?.let { putString(KEY_ACTUAL_ENGINE, it.name) }
            putInt(KEY_ELAPSED_BUCKET, response.elapsedBucket)
            putLong(KEY_FINISHED_ELAPSED, response.finishedElapsedMs)
        }
        return Message.obtain(null, MSG_DONE, response.protocolVersion, 0).apply {
            data = bundle
        }
    }

    fun decodeDoneMessage(msg: Message): ProbeDoneResponse? {
        if (msg.what != MSG_DONE) return null
        if (msg.arg1 != VERSION) return null
        val bundle = msg.peekData() ?: return null
        val requestId = bundle.getLong(KEY_REQUEST_ID, -1L)
        if (requestId <= 0L) return null
        val outcomeName = bundle.getString(KEY_OUTCOME) ?: return null
        val outcome = AdaptiveOutcome.entries.firstOrNull { it.name == outcomeName } ?: return null
        val engineName = bundle.getString(KEY_ACTUAL_ENGINE)
        val actualEngine = if (engineName == null) {
            null
        } else {
            EngineKind.entries.firstOrNull { it.name == engineName } ?: return null
        }
        val elapsedBucket = bundle.getInt(KEY_ELAPSED_BUCKET, 0).coerceAtLeast(0)
        val finishedElapsedMs = bundle.getLong(KEY_FINISHED_ELAPSED, 0L)
        return ProbeDoneResponse(
            protocolVersion = msg.arg1,
            requestId = requestId,
            outcome = outcome,
            actualEngine = actualEngine,
            elapsedBucket = elapsedBucket,
            finishedElapsedMs = finishedElapsedMs,
        )
    }
}

internal data class ProbeRunRequest(
    val protocolVersion: Int = ProbeProtocol.VERSION,
    val requestId: Long,
    val profileId: String,
    val strategyId: StrategyId,
    val expectedConfigDigest: String,
    val settingsDigest: String,
    val nonce: String,
    val networkHandle: Long,
    val expiresElapsedMs: Long,
    val addressBytes: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProbeRunRequest) return false
        return protocolVersion == other.protocolVersion &&
            requestId == other.requestId &&
            profileId == other.profileId &&
            strategyId == other.strategyId &&
            expectedConfigDigest == other.expectedConfigDigest &&
            settingsDigest == other.settingsDigest &&
            nonce == other.nonce &&
            networkHandle == other.networkHandle &&
            expiresElapsedMs == other.expiresElapsedMs &&
            addressBytes.contentEquals(other.addressBytes)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + requestId.hashCode()
        result = 31 * result + profileId.hashCode()
        result = 31 * result + strategyId.hashCode()
        result = 31 * result + expectedConfigDigest.hashCode()
        result = 31 * result + settingsDigest.hashCode()
        result = 31 * result + nonce.hashCode()
        result = 31 * result + networkHandle.hashCode()
        result = 31 * result + expiresElapsedMs.hashCode()
        result = 31 * result + (addressBytes?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "ProbeRunRequest(v=$protocolVersion, req=$requestId, strat=$strategyId, " +
            "net=$networkHandle, exp=$expiresElapsedMs, hasAddr=${addressBytes != null})"
}

internal data class ProbeCancelRequest(
    val protocolVersion: Int = ProbeProtocol.VERSION,
    val requestId: Long,
)

internal data class ProbeDoneResponse(
    val protocolVersion: Int = ProbeProtocol.VERSION,
    val requestId: Long,
    val outcome: AdaptiveOutcome,
    val actualEngine: EngineKind?,
    val elapsedBucket: Int,
    val finishedElapsedMs: Long,
    val slotAcquired: Boolean = true,
    val startedElapsedMs: Long? = null,
) {
    override fun toString(): String =
        "ProbeDoneResponse(v=$protocolVersion, req=$requestId, outcome=$outcome, " +
            "engine=$actualEngine, bucket=$elapsedBucket, fin=$finishedElapsedMs)"
}

/**
 * Cross-process deterministic HMAC keyed by per-request [nonce].
 * Allows `:vpn` and `:adaptiveN` to verify profile and settings integrity from disk
 * without sharing process-local keys or sending raw config JSON across Binder.
 */
internal object ProbeDigest {
    private val random = SecureRandom()

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun profileConfigDigest(nonce: String, profile: VpnProfile): String = hmacHex(
        nonce,
        "probe_profile_v1",
        profile.id,
        profile.subscriptionId,
        profile.protocol.name,
        profile.address,
        profile.port.toString(),
        profile.configJson,
    )

    fun settingsDigest(
        nonce: String,
        settings: AppSettings,
        strategyListVersion: Int = AttemptToken.STRATEGY_LIST_VERSION,
    ): String {
        val policy = AdaptivePolicySnapshot.capture(settings)
        val grants = listOf(
            policy.autoFailoverEnabled, policy.adaptiveOtherGroups, policy.adaptiveExperiments,
            policy.dualSlotConsent, policy.autoNativeHy2Consent, policy.adaptiveRemember, policy.adaptiveCarrierHint,
        ).joinToString("") { if (it) "1" else "0" }
        val digest = hmacHex(nonce, "probe_settings_v3", grants,
            *AdaptiveEffectivePolicy.canonicalDigestParts(settings, strategyListVersion))
        return "$grants:$digest"
    }

    // Intersect the session's grants with disk before recomputing the entire digest.
    // A revocation, generation change or different tunnel config must still reject RUN.
    fun admittedSettings(request: ProbeRunRequest, disk: AppSettings): AppSettings? {
        val grants = request.settingsDigest.substringBefore(':')
        if (grants.length != 7 || grants.any { it != '0' && it != '1' }) return null
        val effective = AdaptivePolicySnapshot.capture(disk).copy(
            autoFailoverEnabled = grants[0] == '1',
            adaptiveOtherGroups = grants[1] == '1',
            adaptiveExperiments = grants[2] == '1',
            dualSlotConsent = grants[3] == '1',
            autoNativeHy2Consent = grants[4] == '1',
            adaptiveRemember = grants[5] == '1',
            adaptiveCarrierHint = grants[6] == '1',
        ).toEffectiveSettings(disk)
        return effective.takeIf { settingsDigest(request.nonce, it) == request.settingsDigest }
    }

    private fun hmacHex(nonce: String, vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(nonce.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        parts.forEachIndexed { index, part ->
            if (index > 0) mac.update(0.toByte())
            mac.update(part.toByteArray(StandardCharsets.UTF_8))
        }
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }
}
