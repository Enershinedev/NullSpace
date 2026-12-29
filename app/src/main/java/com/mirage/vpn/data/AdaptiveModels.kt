package com.mirage.vpn.data

import com.mirage.vpn.BuildConfig
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object AdaptiveFeatures {
    /**
     * Stable BASE adaptive recovery (single `:adaptive0` slot, opt-in via
     * `AppSettings.adaptiveRecovery`, default false) is enabled in both Debug and Release.
     * Experimental strategies, dual-slot probing, and automatic native Hy2 remain Debug-only.
     */
    const val enabled: Boolean = true

    /**
     * Card 11: second slot (`:adaptive1`) is implemented, but stays disabled (`maxProbeSlots = 1`)
     * until 30 paired trials (>= 20% p95 reduction) and PSS limits pass on device stand.
     */
    const val maxProbeSlots: Int = 1

    /** Only BASE strategy is allowed in card 10. */
    val allowedStrategies: Set<StrategyId> = setOf(StrategyId.BASE)

    /** Approved experiments list for release builds (empty until E-stages pass). */
    val approvedExperiments: Set<StrategyId> = emptySet()

    val showExperimentsSetting: Boolean
        get() = approvedExperiments.isNotEmpty()

    /**
     * Automatic background native Hysteria 2 probes stay disabled until orphan-child
     * termination on parent death is verified on the target arm64 device stand (spec 8.1, 14).
     */
    const val automaticNativeHy2Enabled: Boolean = false

    /**
     * Separate gate for non-BASE strategies running on native Hysteria 2 (e.g. native HY2_NO_PARROT).
     * Stays disabled even if automatic native BASE is enabled.
     */
    const val automaticNativeNonBaseEnabled: Boolean = false
}

internal const val ADAPTIVE_CONSENT_SCHEMA_VERSION: Int = 1

internal fun AppSettings.hasValidAdaptiveConsentVersion(): Boolean =
    adaptiveConsentVersion == ADAPTIVE_CONSENT_SCHEMA_VERSION

internal fun AppSettings.hasDualSlotConsent(): Boolean =
    hasValidAdaptiveConsentVersion() && adaptiveDualSlotConsent

internal fun AppSettings.hasAutoNativeHy2Consent(): Boolean =
    hasValidAdaptiveConsentVersion() && adaptiveAutoNativeHy2Consent

internal fun AppSettings.hasExperimentsConsent(): Boolean =
    hasValidAdaptiveConsentVersion() && adaptiveExperimentsConsent

internal fun AppSettings.withDualSlotConsent(enabled: Boolean): AppSettings {
    val valid = hasValidAdaptiveConsentVersion()
    return copy(
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveDualSlotConsent = enabled,
        adaptiveAutoNativeHy2Consent = if (valid) adaptiveAutoNativeHy2Consent else false,
        adaptiveExperimentsConsent = if (valid) adaptiveExperimentsConsent else false,
        adaptiveExperiments = if (valid) adaptiveExperimentsConsent else false,
    )
}

internal fun AppSettings.withAutoNativeHy2Consent(enabled: Boolean): AppSettings {
    val valid = hasValidAdaptiveConsentVersion()
    return copy(
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveDualSlotConsent = if (valid) adaptiveDualSlotConsent else false,
        adaptiveAutoNativeHy2Consent = enabled,
        adaptiveExperimentsConsent = if (valid) adaptiveExperimentsConsent else false,
        adaptiveExperiments = if (valid) adaptiveExperimentsConsent else false,
    )
}

internal fun AppSettings.withExperimentsConsent(enabled: Boolean): AppSettings {
    val valid = hasValidAdaptiveConsentVersion()
    return copy(
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveDualSlotConsent = if (valid) adaptiveDualSlotConsent else false,
        adaptiveAutoNativeHy2Consent = if (valid) adaptiveAutoNativeHy2Consent else false,
        adaptiveExperimentsConsent = enabled,
        adaptiveExperiments = enabled,
    )
}

enum class StrategyId {
    BASE,
    TLS_RECORD_1,
    TCP_WRITE_1,
    TLS_FP_FIREFOX,
    DNS_V4,
    DNS_V6,
    GECKO_XRAY,
    HY2_NO_PARROT,
    CHAIN_LAB;

    companion object {
        fun parseOrNull(value: String?): StrategyId? =
            if (value.isNullOrBlank()) null else entries.firstOrNull { it.name == value }
    }
}

enum class AdaptivePhase {
    OFF,
    WATCH,
    CONFIRM,
    SEARCH,
    SWITCH,
    VERIFY,
    BACKOFF,
    HELD,
    WAIT_LINK,
    REPAIR,
    BLOCKED_LOCAL;

    companion object {
        fun parseOrNull(value: String?): AdaptivePhase? =
            if (value.isNullOrBlank()) null else entries.firstOrNull { it.name == value }
    }
}

enum class AdaptiveReason {
    NONE,
    UNVALIDATED,
    ROUTE_UNKNOWN,
    PORTAL,
    NO_LINK,
    IDLE,
    PATH_FAILURE,
    TARGET,
    LOCAL,
    NO_CANDIDATES,
    BUDGET,
    CLEANUP,
    POLICY_CHANGED,
    WORKER_UNAVAILABLE;

    companion object {
        fun parseOrNull(value: String?): AdaptiveReason? =
            if (value.isNullOrBlank()) null else entries.firstOrNull { it.name == value }
    }
}

internal fun nextAdaptiveResetGeneration(current: Long): Long =
    if (current < 0L || current == Long.MAX_VALUE) 1L else current + 1L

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
