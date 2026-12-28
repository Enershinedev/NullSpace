package com.mirage.vpn.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FailoverDecisionTest {
    private val wifi = PhysicalLink("wifi", "WIFI", true)
    private val cell = PhysicalLink("cell", "CELLULAR", true)

    @Test fun registeredManualStartWinsEvenBeforeItReplacesTheRunningOperation() = runBlocking {
        val commands = TunnelCommands(this)
        val recovery = RecoveryCoordinator { 0L }.also { it.update(wifi) }
        val outage = Outage()
        commands.submit { }
        val decision = FailoverDecision(recovery, recovery.take(), "primary", outage.tried)
        val pending = checkNotNull(commands.registerPendingStart(2, 20L) { })
        try {
            assertFalse(decision.commitIfCurrent(commands, 1, recovery, "primary", outage) {
                fail("A delayed failover cannot overtake the manual command")
            })
            assertTrue(commands.isPendingCurrent(pending))
            assertTrue(commands.isCurrent(1))
            assertTrue(outage.canTryAlternative())
        } finally {
            commands.close()
        }
    }

    @Test fun delayedSelectionIsDiscardedAfterHandoffOrLossOfValidation() = runBlocking {
        val transitions = listOf(
            wifi to listOf(cell),
            cell to listOf(wifi),
            wifi to listOf(cell, wifi),
            wifi to listOf(wifi.copy(validated = false)),
        )
        for ((initial, changes) in transitions) {
            val recovery = RecoveryCoordinator { 0L }
            val outage = Outage()
            val commands = TunnelCommands(this)
            commands.submit { }
            recovery.update(initial)
            val decision = FailoverDecision(recovery, recovery.take(), "primary", outage.tried)
            val reading = CompletableDeferred<Unit>()
            val profilesReady = CompletableDeferred<Unit>()
            val selection = launch {
                reading.complete(Unit)
                profilesReady.await()
                for (candidate in listOf("backup", null)) {
                    assertFalse(decision.commitIfCurrent(commands, 1, recovery, "primary", outage) {
                        fail("Stale decision applied: candidate=$candidate")
                    })
                }
            }
            reading.await()
            changes.forEach { recovery.update(it) }
            profilesReady.complete(Unit)
            selection.join()
            assertTrue(commands.isCurrent(1))
            assertTrue(outage.canTryAlternative())

            recovery.update(wifi)
            val fresh = FailoverDecision(recovery, recovery.take(), "primary", outage.tried)
            val operation = Job()
            assertTrue(fresh.commitIfCurrent(commands, 1, recovery, "primary", outage) {
                assertEquals(2L, commands.adopt(1, operation) { })
                outage.switched(setOf("primary"))
            })
            assertFalse(fresh.commitIfCurrent(commands, 2, recovery, "primary", outage) {
                fail("A second alternative was accepted")
            })
            commands.close()
            assertTrue(operation.isCancelled)
        }
    }

    @Test fun manualSuccessorAndLocalFaultInvalidatePendingDecision() = runBlocking {
        val recovery = RecoveryCoordinator { 0L }
        val outage = Outage()
        val commands = TunnelCommands(this)
        commands.submit { }
        recovery.update(wifi)
        val decision = FailoverDecision(recovery, recovery.take(), "primary", outage.tried)
        val replacement = RecoveryCoordinator { 0L }.also { it.update(wifi) }
        assertFalse(decision.commitIfCurrent(commands, 1, replacement, "primary", outage) { fail() })
        assertFalse(decision.commitIfCurrent(commands, 1, recovery, "other", outage) { fail() })

        assertFalse(recovery.update(wifi))
        assertTrue(decision.commitIfCurrent(commands, 1, recovery, "primary", outage) { })
        recovery.localSignal()
        assertFalse(decision.commitIfCurrent(commands, 1, recovery, "primary", outage) { fail() })
        recovery.take()

        commands.submit { } // Manual STOP or START.
        assertFalse(decision.commitIfCurrent(commands, 1, recovery, "primary", outage) { fail() })
        assertTrue(outage.canTryAlternative())
        commands.close()
    }

    @Test fun mismatchedOperationIdIsRejectedWithoutConsumingAlternative() = runBlocking {
        val recovery = RecoveryCoordinator { 0L }
        val outage = Outage()
        val commands = TunnelCommands(this)
        commands.submit { }
        recovery.update(wifi)
        val decision = FailoverDecision(recovery, recovery.take(), "primary", outage.tried)

        assertFalse(decision.commitIfCurrent(commands, 999L, recovery, "primary", outage) { fail() })
        assertTrue(outage.canTryAlternative())
        commands.close()
    }
}
