package com.mirage.vpn.vpn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HeldTunRecoveryTest {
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
}
