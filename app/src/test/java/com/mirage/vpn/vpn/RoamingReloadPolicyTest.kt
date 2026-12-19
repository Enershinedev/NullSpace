package com.mirage.vpn.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoamingReloadPolicyTest {

    @Test
    fun firstNetworkAttachment_doesNotReload() {
        assertFalse(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = null,
                previousTransport = "NONE",
                newNetworkId = "425",
                isRunning = true,
            ),
        )
    }

    @Test
    fun directNetworkSwitch_triggersReload() {
        assertTrue(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = "425",
                previousTransport = "CELLULAR",
                newNetworkId = "446",
                isRunning = true,
            ),
        )
    }

    @Test
    fun dropAndReconnectDifferentNetwork_triggersReload() {
        assertTrue(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = "425",
                previousTransport = "NONE",
                newNetworkId = "446",
                isRunning = true,
            ),
        )
    }

    @Test
    fun dropAndReconnectSameNetwork_triggersReload() {
        assertTrue(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = "425",
                previousTransport = "NONE",
                newNetworkId = "425",
                isRunning = true,
            ),
        )
    }

    @Test
    fun networkLossOrStoppedService_doesNotReload() {
        assertFalse(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = "425",
                previousTransport = "CELLULAR",
                newNetworkId = null,
                isRunning = true,
            ),
        )
        assertFalse(
            CoreVpnService.shouldTriggerHotReload(
                lastNonNullNetworkId = "425",
                previousTransport = "NONE",
                newNetworkId = "446",
                isRunning = false,
            ),
        )
    }

    @Test
    fun linkChangeReload_checksSignatureDifferenceAndRunning() {
        assertTrue(
            CoreVpnService.shouldReloadOnLinkChange(
                prevSignature = "rmnet0|10.0.0.1",
                newSignature = "rmnet0|10.0.0.2",
                isRunning = true,
            ),
        )
        assertFalse(
            CoreVpnService.shouldReloadOnLinkChange(
                prevSignature = "rmnet0|10.0.0.1",
                newSignature = "rmnet0|10.0.0.1",
                isRunning = true,
            ),
        )
        assertFalse(
            CoreVpnService.shouldReloadOnLinkChange(
                prevSignature = null,
                newSignature = "rmnet0|10.0.0.2",
                isRunning = true,
            ),
        )
        assertFalse(
            CoreVpnService.shouldReloadOnLinkChange(
                prevSignature = "rmnet0|10.0.0.1",
                newSignature = " ",
                isRunning = true,
            ),
        )
        assertFalse(
            CoreVpnService.shouldReloadOnLinkChange(
                prevSignature = "rmnet0|10.0.0.1",
                newSignature = "rmnet0|10.0.0.2",
                isRunning = false,
            ),
        )
    }

    @Test
    fun stallSuspected_detectsTunOrUidUnidirectionalTraffic() {
        assertTrue(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 5_000L,
                tunRxDelta = 0L,
                uidTxDelta = 0L,
                uidRxDelta = 0L,
            ),
        )
        assertTrue(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 0L,
                tunRxDelta = 128L,
                uidTxDelta = 9_000L,
                uidRxDelta = 0L,
            ),
        )
        assertFalse(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 12_000L,
                tunRxDelta = 256L,
                uidTxDelta = 12_000L,
                uidRxDelta = 256L,
            ),
        )
        assertFalse(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 4_096L,
                tunRxDelta = 0L,
                uidTxDelta = 8_192L,
                uidRxDelta = 0L,
            ),
        )
    }

    @Test
    fun canAttemptAutoRecovery_enforcesCooldownAndMaxAttempts() {
        assertTrue(
            CoreVpnService.canAttemptAutoRecovery(
                consecutiveAttempts = 0,
                lastAttemptMs = 0L,
                nowMs = 10_000L,
            ),
        )
        assertFalse(
            CoreVpnService.canAttemptAutoRecovery(
                consecutiveAttempts = 1,
                lastAttemptMs = 10_000L,
                nowMs = 24_999L,
            ),
        )
        assertTrue(
            CoreVpnService.canAttemptAutoRecovery(
                consecutiveAttempts = 1,
                lastAttemptMs = 10_000L,
                nowMs = 25_000L,
            ),
        )
        assertFalse(
            CoreVpnService.canAttemptAutoRecovery(
                consecutiveAttempts = 2,
                lastAttemptMs = 10_000L,
                nowMs = 60_000L,
            ),
        )
    }
}
