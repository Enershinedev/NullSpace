package com.mirage.vpn.data

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object AdaptiveFeatures {
    const val enabled: Boolean = false
}

internal enum class StrategyId {
    BASE,
    TLS_RECORD_1,
    TCP_WRITE_1,
    TLS_FP_FIREFOX,
    DNS_V4,
    DNS_V6,
    GECKO_XRAY,
    HY2_NO_PARROT,
    CHAIN_LAB,
}

internal enum class EngineKind {
    XRAY,
    XRAY_HY2,
    NATIVE_HY2,
}

internal enum class OuterTransport {
    TCP,
    QUIC_UDP,
    UNKNOWN,
}

internal enum class AdaptiveOutcome {
    VERIFIED,
    TRANSPORT,
    TARGET,
    LOCAL,
    REJECTED,
    BUSY,
    TIMEOUT,
    CANCELLED,
    STALE,
    CLEANUP_FAILED,
    NEEDS_NATIVE,
}

internal data class CandidateKey(
    val fingerprint: String,
    val strategyId: StrategyId,
    val engineKind: EngineKind,
    val ephemeralAddressKey: String? = null,
) {
    override fun toString(): String {
        val fpShort = fingerprint.take(12)
        val ephShort = ephemeralAddressKey?.take(8)
        return "CandidateKey(fp=$fpShort, strategy=$strategyId, engine=$engineKind, eph=$ephShort)"
    }
}

internal object AdaptiveHmac {
    private val sessionKey: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    fun macHex(vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sessionKey, "HmacSHA256"))
        parts.forEachIndexed { index, part ->
            if (index > 0) mac.update(0.toByte())
            mac.update(part.toByteArray(StandardCharsets.UTF_8))
        }
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    fun profileFingerprint(profile: VpnProfile): String = macHex(
        profile.id,
        profile.subscriptionId,
        profile.protocol.name,
        profile.address,
        profile.port.toString(),
        profile.configJson,
    )
}
