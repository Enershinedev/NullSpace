package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey

/**
 * Reference-identity wrapper for `RecoveryCoordinator` (or any coordinator object in `:vpn`).
 * Prevents two distinct coordinator instances that happen to share the same `revision` number
 * from matching each other.
 */
internal class CoordinatorIdentity(private val coordinator: Any) {
    fun matches(other: Any?): Boolean = coordinator === other

    override fun equals(other: Any?): Boolean =
        other is CoordinatorIdentity && coordinator === other.coordinator

    override fun hashCode(): Int = System.identityHashCode(coordinator)

    override fun toString(): String = "CoordinatorIdentity@${System.identityHashCode(coordinator).toString(16)}"
}

/**
 * Immutable cancellation & admission token for an adaptive probe or verification round.
 * Never exposes secrets or raw endpoint strings in `toString()`.
 */
internal data class AttemptToken(
    val sessionEpoch: Long,
    val ownerEpoch: Long,
    val opId: Long,
    val registrationEpoch: Long,
    val linkEpoch: Long,
    val coordinatorIdentity: CoordinatorIdentity,
    val ticketRevision: Long,
    val bridgeGeneration: Long,
    val settingsDigest: String,
    val sourceFingerprint: String,
    val selectedAtPlan: String?,
    val candidateKey: CandidateKey,
    val requestId: Long,
) {
    fun isCurrent(
        sessionEpoch: Long,
        ownerEpoch: Long,
        opId: Long,
        registrationEpoch: Long,
        linkEpoch: Long,
        coordinator: Any,
        ticketRevision: Long,
        bridgeGeneration: Long,
        settingsDigest: String,
        sourceFingerprint: String,
        selectedAtPlan: String?,
    ): Boolean =
        this.sessionEpoch == sessionEpoch &&
            this.ownerEpoch == ownerEpoch &&
            this.opId == opId &&
            this.registrationEpoch == registrationEpoch &&
            this.linkEpoch == linkEpoch &&
            this.coordinatorIdentity.matches(coordinator) &&
            this.ticketRevision == ticketRevision &&
            this.bridgeGeneration == bridgeGeneration &&
            this.settingsDigest == settingsDigest &&
            this.sourceFingerprint == sourceFingerprint &&
            this.selectedAtPlan == selectedAtPlan

    override fun toString(): String =
        "AttemptToken(session=$sessionEpoch, owner=$ownerEpoch, op=$opId, reg=$registrationEpoch, " +
            "link=$linkEpoch, rev=$ticketRevision, bridge=$bridgeGeneration, req=$requestId, " +
            "candidate=$candidateKey)"

    companion object {
        const val STRATEGY_LIST_VERSION = 1

        /**
         * Computes a session-scoped HMAC digest covering search permissions, reset generation,
         * engine selection, DNS, MTU, IPv6, bypassLan, split-tunnel mode/apps, and strategy list version.
         */
        fun settingsDigest(
            settings: AppSettings,
            strategyListVersion: Int = STRATEGY_LIST_VERSION,
        ): String = AdaptiveHmac.macHex(
            "settings_digest_v1",
            settings.adaptiveRecovery.toString(),
            settings.autoFailoverEnabled.toString(),
            settings.adaptiveOtherGroups.toString(),
            settings.adaptiveExperiments.toString(),
            settings.adaptiveResetGeneration.toString(),
            settings.hy2ViaXray.toString(),
            settings.dnsServer.trim(),
            settings.mtu.toString(),
            settings.ipv6Enabled.toString(),
            settings.bypassLan.toString(),
            settings.splitTunnelMode.name,
            settings.excludedApps.sorted().joinToString(","),
            settings.allowedApps.sorted().joinToString(","),
            strategyListVersion.toString(),
        )
    }
}
