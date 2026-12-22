package com.mirage.vpn.vpn

/**
 * Policy for cold-start configuration failures without an active TUN interface (spec 8.2, card 08c).
 *
 * When adaptive recovery is effectively enabled and there is no live TUN to protect traffic,
 * a cold-start profile configuration error MUST NOT trigger the legacy blind `Outage.next`
 * cascade; instead the service reports the error cleanly without falsely claiming traffic is held.
 * Legacy OFF mode keeps the existing `Outage.next` cascade intact.
 */
internal object ColdStartFailurePolicy {

    fun isAdaptiveColdStartWithoutTun(
        adaptiveRuntimeEnabled: Boolean,
        adaptiveRecoverySetting: Boolean,
        hasLiveTun: Boolean,
        isAdaptiveSwitchDecision: Boolean = false,
    ): Boolean = !isAdaptiveSwitchDecision &&
        adaptiveRuntimeEnabled &&
        adaptiveRecoverySetting &&
        !hasLiveTun

    fun shouldCascadeOutageNext(
        badProfile: Boolean,
        hasBackup: Boolean,
        hasFailedProfile: Boolean,
        adaptiveRuntimeEnabled: Boolean,
        adaptiveRecoverySetting: Boolean,
        hasLiveTun: Boolean,
    ): Boolean {
        if (!badProfile || !hasBackup || !hasFailedProfile) return false
        return !isAdaptiveColdStartWithoutTun(
            adaptiveRuntimeEnabled = adaptiveRuntimeEnabled,
            adaptiveRecoverySetting = adaptiveRecoverySetting,
            hasLiveTun = hasLiveTun,
            isAdaptiveSwitchDecision = false,
        )
    }
}
