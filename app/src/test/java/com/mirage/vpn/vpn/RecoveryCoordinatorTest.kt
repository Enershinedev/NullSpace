package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.ConnectionHealth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecoveryCoordinatorTest {
    private var time = 0L
    private val wifi = PhysicalLink("a", "WIFI", true, "if1")
    private val cell = PhysicalLink("b", "CELLULAR", true, "if2")
    private val coordinator = RecoveryCoordinator { time }
    private val budget = RecoveryBudget({ time }, { 100 })
    private val outage = Outage()

    private fun attach() {
        assertTrue(coordinator.update(wifi))
        time += coordinator.delayMs()
        assertFalse(coordinator.take().roaming)
    }

    private fun returnToCellAfterBriefLoss() {
        coordinator.update(cell)
        time += coordinator.delayMs()
        assertFalse(coordinator.take().roaming)
        coordinator.update(PhysicalLink())
        time += 150L
        coordinator.update(cell)
        time += coordinator.delayMs()
    }

    @Test fun singleHandoffProbesBeforeAnyRestart() {
        attach()
        coordinator.update(cell)
        assertEquals(350L, coordinator.delayMs())
        time += 350
        val ticket = coordinator.take()
        assertTrue(ticket.roaming)
        assertNull(RecoveryCoordinator.transportFault(ticket, ProbeVerdict.SUCCESS, false, false))
        assertEquals(1, coordinator.finish(ticket, true)?.get("prevented"))
        assertFalse(coordinator.take().roaming)
    }

    @Test fun refusedFullRestartDoesNotConsumeAnUnusedLocalRepair() {
        var time = 0L
        val budget = RecoveryBudget({ time }, { 0L })
        val outage = Outage()
        assertTrue(budget.claimFull())
        time = 1_000L
        assertFalse(budget.claim(Fault.TUN, Repair.PROFILE, outage))
        time = 16_000L
        assertTrue(budget.claim(Fault.TUN, Repair.PROFILE, outage))
        assertFalse(budget.claim(Fault.TUN, Repair.PROFILE, outage))
    }

    @Test fun queuedWakeCannotCompressTwoFailuresAndHandoffHasItsOwnDeadline() {
        attach()
        val first = coordinator.take()
        assertEquals(3_000L, coordinator.scheduleConfirmation(first))
        // A stall or Doze exit was already queued when the round returned.
        assertEquals(3_000L, coordinator.delayMs())
        time += 200
        assertEquals(2_800L, coordinator.delayMs())
        assertTrue(coordinator.update(cell))
        assertEquals(0L, coordinator.scheduleConfirmation(first))
        assertEquals(350L, coordinator.delayMs())
        time += 350
        val next = coordinator.take()
        assertTrue(next.roaming)
        assertEquals(3_000L, coordinator.scheduleConfirmation(next))
        time += 2_999
        assertEquals(1L, coordinator.delayMs())
        time++
        assertEquals(0L, coordinator.delayMs())
    }

    @Test fun localSignalBypassesButDoesNotConsumeSettleOrConfirmationDelay() {
        attach()
        coordinator.update(cell)
        coordinator.localSignal()
        assertEquals(0L, coordinator.delayMs())
        assertTrue(coordinator.take().local)
        assertEquals(350L, coordinator.delayMs())
        time += 350
        coordinator.scheduleConfirmation(coordinator.take())
        coordinator.localSignal()
        assertEquals(0L, coordinator.delayMs())
        assertTrue(coordinator.take().local)
        assertEquals(3_000L, coordinator.delayMs())
    }

    @Test fun capabilitiesAndInitialAddressesDoNotExtendDeadline() {
        attach()
        coordinator.update(cell.copy(signature = null))
        time += 100
        repeat(20) { assertFalse(coordinator.update(cell)) }
        assertEquals(250L, coordinator.delayMs())
        time += 250
        val ticket = coordinator.take()
        assertEquals(20, coordinator.finish(ticket, true)?.get("merged"))
        assertFalse(coordinator.update(cell))
        assertTrue(coordinator.valid(ticket))
    }

    @Test fun wifiCellWifiRejectsLateProbeEvenOnTheSameNetwork() {
        attach()
        val old = coordinator.take()
        coordinator.update(cell)
        time += 100
        coordinator.update(wifi)
        assertFalse(coordinator.valid(old))
        assertNull(coordinator.finish(old, true))
        time += 350
        assertTrue(coordinator.take().roaming)
    }

    @Test fun linkChurnHasAHardDeadline() {
        attach()
        repeat(11) {
            coordinator.update(wifi.copy(signature = "addr$it"))
            if (it < 10) time += 100
        }
        assertEquals(0L, coordinator.delayMs())
    }

    @Test fun briefLossCancelsOldWorkAndSameWifiIsRechecked() {
        attach()
        val old = coordinator.take()
        coordinator.update(PhysicalLink())
        assertFalse(coordinator.valid(old))
        time += 150
        coordinator.update(wifi)
        assertEquals(350L, coordinator.delayMs())
        time += 350
        assertTrue(coordinator.take().roaming)
    }

    @Test fun noPhysicalNetworkWaitsButUnvalidatedWifiAllowsProbesWithoutFailover() {
        attach()
        coordinator.update(PhysicalLink())
        time += 1000
        assertFalse(coordinator.take().ready)
        assertEquals(Long.MAX_VALUE, coordinator.delayMs())
        time += 86_400_000
        coordinator.update(wifi.copy(validated = false))
        time += 1000
        val ticket = coordinator.take()
        assertFalse(ticket.ready)
        assertTrue(ticket.present)
        assertNull(RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TRANSPORT, true, true))
        assertEquals(0L, coordinator.delayMs())
        assertEquals(Repair.WAIT, RecoveryCoordinator.action(Fault.HY2, false, true))
        coordinator.update(wifi)
        assertEquals(350L, coordinator.delayMs())
    }

    @Test fun eventDuringRepairCannotBeAcknowledgedByOldCompletion() {
        attach()
        coordinator.update(cell)
        time += 350
        val ticket = coordinator.take()
        assertTrue(budget.claim(Fault.ROAMING, Repair.ENGINE, outage))
        coordinator.update(wifi)
        assertNull(coordinator.finish(ticket, false))
        time += 2630
        assertTrue(coordinator.take().roaming)
        assertFalse(budget.claim(Fault.ROAMING, Repair.ENGINE, outage))
    }

    @Test fun localSourcesShareOneWakeAndInvalidateProbe() {
        attach()
        val old = coordinator.take()
        assertTrue(coordinator.localSignal())
        repeat(3) { assertFalse(coordinator.localSignal()) }
        assertFalse(coordinator.valid(old))
        val local = coordinator.take()
        assertTrue(local.local)
        assertFalse(coordinator.take().local)
        assertEquals(3, coordinator.finish(local, false)?.get("prevented"))
    }

    @Test fun bridgeOnlyIfEngineSocksAndDescriptorAreGood() {
        fun fault(tun: Boolean = true, core: Boolean = true, native: Boolean = false,
                  hev: Boolean = true, socks: Boolean = true) =
            RecoveryCoordinator.diagnose(tun, core, native, hev, socks)
        assertNull(fault())
        assertEquals(Fault.TUN, fault(tun = false))
        assertEquals(Fault.XRAY, fault(core = false))
        assertEquals(Fault.HY2, fault(core = false, native = true))
        assertEquals(Fault.HEV, fault(hev = false))
        assertEquals(Fault.SOCKS, fault(socks = false))
        assertEquals(Fault.SOCKS, fault(hev = false, socks = false))
        assertEquals(Repair.BRIDGE, RecoveryCoordinator.action(Fault.HEV, true, true))
        assertEquals(Repair.PROFILE, RecoveryCoordinator.action(Fault.TUN, true, true))
        assertEquals(Repair.PROFILE, RecoveryCoordinator.action(Fault.HY2, true, false))
        for (f in listOf(Fault.XRAY, Fault.HY2, Fault.SOCKS)) {
            assertEquals(Repair.ENGINE, RecoveryCoordinator.action(f, true, true))
        }
    }

    @Test fun unreadableEngineStateIsNotABrokenTunOrAConfirmedShutdown() {
        fun inspect(tun: Boolean = true, hev: Boolean = true, socks: Boolean = true, repair: Boolean = false) =
            RecoveryCoordinator.inspectLocal(tun, false, hev, repair, running = { error("getXrayState") }) {
                assertTrue("SOCKS must be authenticated when the engine query fails", it)
                socks
            }
        assertNull(inspect())
        assertNull(inspect(repair = true))
        assertEquals(Fault.HEV, inspect(hev = false))
        assertEquals(Fault.SOCKS, inspect(socks = false))
        assertEquals(Fault.TUN, inspect(tun = false))
        assertEquals(Fault.XRAY, RecoveryCoordinator.inspectLocal(true, false, true, true, { false }) {
            error("engine already stopped")
        })
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun cancelledLocalInspectionCannotStartRepair() {
        RecoveryCoordinator.inspectLocal(true, false, true, true, { throw kotlinx.coroutines.CancellationException() }) {
            error("stale SOCKS check")
        }
    }

    @Test fun targetFailureNeverRepairsAndStallRequiresConfirmation() {
        attach()
        val regular = coordinator.take()
        assertNull(RecoveryCoordinator.transportFault(regular, ProbeVerdict.TRANSPORT, true, false))
        assertEquals(Fault.STALL, RecoveryCoordinator.transportFault(regular, ProbeVerdict.TRANSPORT, true, true))
        coordinator.update(cell)
        time += 350
        val ticket = coordinator.take()
        assertNull(RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TARGET, true, true))
        assertNull(RecoveryCoordinator.transportFault(ticket, ProbeVerdict.LOCAL, true, true))
        assertNull(RecoveryCoordinator.transportFault(ticket.copy(ready = false), ProbeVerdict.TRANSPORT, true, true))
        for (stall in listOf(false, true)) {
            assertNull(RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TRANSPORT, stall, false))
            assertEquals(Fault.ROAMING, RecoveryCoordinator.transportFault(ticket, ProbeVerdict.TRANSPORT, stall, true))
        }
    }

    @Test fun roamingMissThenSuccessKeepsSession() {
        returnToCellAfterBriefLoss()
        val monitor = ConnectionMonitor()
        val first = coordinator.take()
        assertTrue(first.roaming)
        val miss = monitor.sample(first.revision, coordinator.revision, first.ready, ProbeVerdict.TRANSPORT)
        assertEquals(ConnectionHealth.CHECKING, miss)
        assertNull(RecoveryCoordinator.transportFault(
            first, ProbeVerdict.TRANSPORT, stall = false, confirmed = miss == ConnectionHealth.PATH_UNAVAILABLE,
        ))

        time += 3_000L
        val retry = coordinator.take()
        assertTrue(retry.roaming)
        assertEquals(first.revision, retry.revision)
        val success = monitor.sample(retry.revision, coordinator.revision, retry.ready, ProbeVerdict.SUCCESS)
        assertEquals(ConnectionHealth.HEALTHY, success)
        assertNull(RecoveryCoordinator.transportFault(
            retry, ProbeVerdict.SUCCESS, stall = false, confirmed = success == ConnectionHealth.PATH_UNAVAILABLE,
        ))
        assertNotNull(coordinator.finish(retry, true))
        assertFalse(coordinator.take().roaming)
    }

    @Test fun roamingNeedsTwoTransportRoundsOnOneRevision() {
        returnToCellAfterBriefLoss()
        val monitor = ConnectionMonitor()
        fun assertRound(ticket: RecoveryCoordinator.Ticket, health: ConnectionHealth, fault: Fault?) {
            val result = monitor.sample(ticket.revision, coordinator.revision, ticket.ready, ProbeVerdict.TRANSPORT)
            assertEquals(health, result)
            assertEquals(fault, RecoveryCoordinator.transportFault(
                ticket, ProbeVerdict.TRANSPORT, stall = false, confirmed = result == ConnectionHealth.PATH_UNAVAILABLE,
            ))
        }

        val first = coordinator.take()
        assertRound(first, ConnectionHealth.CHECKING, null)
        time += 3_000L
        assertRound(coordinator.take(), ConnectionHealth.PATH_UNAVAILABLE, Fault.ROAMING)

        monitor.reset()
        val old = coordinator.take()
        assertRound(old, ConnectionHealth.CHECKING, null)
        assertTrue(coordinator.update(cell.copy(signature = "new-address")))
        assertFalse(coordinator.valid(old))
        time += coordinator.delayMs()
        assertRound(coordinator.take(), ConnectionHealth.CHECKING, null)
    }

    @Test fun verifiedSuccessDoesNotBypassMonotonicCooldown() {
        assertTrue(budget.claim(Fault.ROAMING, Repair.ENGINE, outage))
        budget.verified()
        time += 5099
        assertFalse(budget.claim(Fault.ROAMING, Repair.ENGINE, outage))
        time++
        assertTrue(budget.claim(Fault.ROAMING, Repair.ENGINE, outage))
        time += 6000
        assertTrue(budget.claim(Fault.XRAY, Repair.ENGINE, outage))
        time += 20000
        assertFalse(budget.claim(Fault.STALL, Repair.ENGINE, outage))
    }

    @Test fun fullAndHeldLimitsSurviveCallbackRecreation() {
        assertTrue(budget.claimFull())
        time += 14999
        assertFalse(budget.claimFull())
        time++
        assertTrue(budget.claimFull())
        time += 60000
        assertFalse(budget.claimFull())
        assertTrue(budget.claimHeld())
        assertFalse(budget.claimHeld())
        budget.verified()
        assertTrue(budget.claimHeld())
    }

    @Test fun stopWhileOfflineOrSettlingInvalidatesPendingRecovery() = runBlocking {
        attach()
        for (link in listOf(PhysicalLink(), cell)) {
            val commands = TunnelCommands(this)
            val started = CompletableDeferred<Long>()
            commands.submit { started.complete(it) }
            val id = started.await()
            coordinator.update(link)
            commands.submit { }
            time += 5000
            coordinator.update(wifi)
            assertFalse(commands.submit(expected = id) { fail("late recovery after stop") })
        }
    }

    @Test fun stopAndProfileSwitchInterruptRestartAndRejectLatePublication() = runBlocking {
        for (successor in listOf("stop", "new profile")) {
            val commands = TunnelCommands(this)
            val entered = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<String>()
            var worker: Job? = null
            commands.submit { id ->
                commands.commit(id) {
                    worker = launch {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            assertFalse(commands.commit(id) { fail("stale RUNNING") })
                            assertFalse(commands.submit(expected = id) { fail("stale retry") })
                        }
                    }
                }
            }
            entered.await()
            commands.submit(onAccepted = { worker?.cancel() }) { finished.complete(successor) }
            worker?.join()
            assertEquals(successor, finished.await())
        }
    }

    @Test fun physicalLinkEqualityAndReadySemanticsRemainUnchanged() {
        val unvalidated = PhysicalLink("100", "CELLULAR", validated = false, signature = "rmnet0")
        assertFalse(unvalidated.ready)
        assertNull(unvalidated.pingNetworkType)
        assertEquals(unvalidated, PhysicalLink("100", "CELLULAR", validated = false, signature = "rmnet0"))
        val validated = unvalidated.copy(validated = true)
        assertTrue(validated.ready)
        assertEquals(com.mirage.vpn.data.PingNetworkType.CELLULAR, validated.pingNetworkType)
    }
}
