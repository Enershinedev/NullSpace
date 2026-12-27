package com.mirage.vpn.vpn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HeldTunRecoveryTest {
    @Test fun stableLinkGetsATimerAndReRegistrationDoesNotRestartBackoff() {
        var time = 0L
        val gate = HeldTunRecovery("wifi", 3, true,
            ReconnectBackoffPolicy(baseDelayMs = 1000, jitterFraction = 0.0), { time })
        assertEquals(1000L, gate.retryDelayMs("wifi", true))
        time = 900
        assertEquals(100L, gate.retryDelayMs("wifi", true))
        assertFalse(gate.claim("wifi", true))
        time = 1000
        assertTrue(gate.claim("wifi", true))
        assertEquals(2000L, gate.retryDelayMs("wifi", true))
        time += 2000
        assertTrue(gate.claim("wifi", true))
        assertEquals(4000L, gate.retryDelayMs("wifi", true))
        time += 4000
        assertTrue(gate.claim("wifi", true))
        assertNull(gate.retryDelayMs("wifi", true))
        gate.cancelByManualStop()
        assertNull(gate.retryDelayMs("cell", true))
        assertFalse(gate.claim("cell", true))
    }

    @Test fun switchWhileTimerPendingRequiresNewValidatedLink() {
        val gate = HeldTunRecovery("wifi", 3, true)
        assertTrue(gate.retryDelayMs("wifi", true)!! > 0)
        assertNull(gate.retryDelayMs("cell", false))
        assertEquals(0L, gate.retryDelayMs("cell", true))
        assertTrue(gate.claim("cell", true))
        assertTrue(gate.retryDelayMs("cell", true)!! > 0)
    }

    @Test fun missingNetworkNeedsValidationAndOneAttemptOnly() {
        val gate = HeldTunRecovery(null)
        assertFalse(gate.claim(null, false))
        assertFalse(gate.claim("wifi", false))
        assertTrue(gate.claim("wifi", true))
        assertFalse(gate.claim("wifi", true))
        assertFalse(gate.claim(null, false))
        assertFalse(gate.claim("mobile", true))
    }

    @Test fun registrationIsNotRecoveryButLossAndRevalidationIs() {
        val gate = HeldTunRecovery("wifi")
        assertFalse(gate.claim("wifi", true))
        assertFalse(gate.claim("wifi", false))
        assertTrue(gate.claim("wifi", true))
        assertTrue(HeldTunRecovery("wifi").claim("mobile", true))
    }

    @Test fun stopSupersedesLateNetworkCallback() = runBlocking {
        val commands = TunnelCommands(this)
        val gate = HeldTunRecovery(null)
        commands.submit { }
        commands.submit { } // STOP
        assertTrue(gate.claim("wifi", true))
        assertFalse(commands.submit(expected = 1) { fail("stale recovery") })
    }

    @Test fun unvalidatedReturnNeverClaimsLegacyHeldTunRecovery() {
        val gate = HeldTunRecovery("wifi")
        assertFalse(gate.claim("mobile", false))
        assertFalse(gate.claim("wifi", false))
        assertTrue(gate.claim("mobile", true))
        assertFalse(gate.claim("mobile", true))
    }

    @Test fun backoffModeAllowsBoundedRetriesAndManualStopCancelsPermanently() {
        val backoff = ReconnectBackoffPolicy(baseDelayMs = 1_000L, jitterFraction = 0.0, maxAttemptsInWindow = 5)
        val gate = HeldTunRecovery(
            failedValidatedNetwork = "wifi-1",
            maxAttemptsPerNetwork = 2,
            allowRetryOnNewNetwork = true,
            backoff = backoff,
        )
        assertFalse(gate.canClaimAt("wifi-1", true, 0L))
        assertTrue(gate.canClaimAt("cell-1", true, 0L))
        // Внутри backoff-интервала повтор запрещён.
        assertFalse(gate.canClaimAt("cell-1", true, 500L))
        assertTrue(gate.canClaimAt("cell-1", true, 1_000L))
        assertFalse(gate.canClaimAt("cell-1", true, 10_000L))

        // Переход на новую сеть разрешает восстановление до ручного STOP.
        assertTrue(gate.canClaimAt("wifi-2", true, 10_000L))
        gate.cancelByManualStop()
        assertTrue(gate.isCancelledByUser)
        assertFalse(gate.canClaimAt("wifi-3", true, 99_000L))
    }
}
