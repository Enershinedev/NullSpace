package com.mirage.vpn.vpn

import com.mirage.vpn.BuildConfig

/**
 * Безопасная экспериментальная основа диагностики и подбора MTU.
 *
 * Жёсткие инварианты:
 *  - [adaptiveMtuExperimentalEnabled] по умолчанию выключен (`false`) и принудительно запрещён в Release;
 *  - ручное пользовательское значение MTU никогда не перезаписывается без явного согласия;
 *  - работающий TUN не пересоздаётся ради эксперимента;
 *  - при включённом IPv6 MTU никогда не опускается ниже 1280 (RFC 8200);
 *  - медленная загрузка сама по себе НЕ считается проблемой MTU.
 */
internal object AdaptiveMtuPolicy {
    const val IPV6_MIN_MTU = 1280
    const val IPV4_MIN_MTU = 1200
    const val MAX_MTU = 1500
    const val DEFAULT_MTU = 1240

    /** Экспериментальный флаг. В Release всегда `false`. */
    const val adaptiveMtuExperimentalEnabled: Boolean = false

    fun isAutoMtuAllowed(
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        experimentalFlag: Boolean = adaptiveMtuExperimentalEnabled,
        userManualMtuSet: Boolean = false,
        userConsentGranted: Boolean = false,
        activeTunRunning: Boolean = false,
    ): Boolean = isDebugBuild &&
        experimentalFlag &&
        userConsentGranted &&
        !userManualMtuSet &&
        !activeTunRunning

    fun safeClamp(mtu: Int, ipv6Enabled: Boolean): Int {
        val floor = if (ipv6Enabled) IPV6_MIN_MTU else IPV4_MIN_MTU
        return mtu.coerceIn(floor, MAX_MTU)
    }

    fun recommendedNextLowerMtu(currentMtu: Int, ipv6Enabled: Boolean): Int? {
        val clamped = safeClamp(currentMtu, ipv6Enabled)
        val steps = if (ipv6Enabled) listOf(1400, 1340, 1280) else listOf(1400, 1340, 1280, 1240, 1200)
        return steps.firstOrNull { it < clamped }
    }
}

internal data class MtuDiagnosticEvidence(
    val coreHealthy: Boolean,
    val dnsOk: Boolean,
    val tlsOk: Boolean,
    val smallProbesSucceeded: Int,
    val largePayloadStalls: Int,
    val activeTxObserved: Boolean,
    val slowDownloadOnly: Boolean = false,
)

internal enum class MtuDiagnosticVerdict {
    NO_ISSUE,
    INSUFFICIENT_EVIDENCE,
    SUSPECTED_BLACKHOLE,
}

internal object MtuDiagnosticEvaluator {
    private const val MIN_SMALL_PROBES = 2
    private const val MIN_LARGE_STALLS = 2

    fun evaluate(evidence: MtuDiagnosticEvidence): MtuDiagnosticVerdict {
        if (!evidence.coreHealthy || !evidence.dnsOk || !evidence.tlsOk) {
            return MtuDiagnosticVerdict.INSUFFICIENT_EVIDENCE
        }
        if (evidence.slowDownloadOnly || !evidence.activeTxObserved) {
            return MtuDiagnosticVerdict.NO_ISSUE
        }
        return if (evidence.smallProbesSucceeded >= MIN_SMALL_PROBES &&
            evidence.largePayloadStalls >= MIN_LARGE_STALLS
        ) {
            MtuDiagnosticVerdict.SUSPECTED_BLACKHOLE
        } else {
            MtuDiagnosticVerdict.NO_ISSUE
        }
    }
}
