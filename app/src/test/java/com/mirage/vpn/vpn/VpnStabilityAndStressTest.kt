package com.mirage.vpn.vpn

import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveController
import com.mirage.vpn.vpn.adaptive.AdaptiveEvent
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.vpn.adaptive.PlannedWave
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synthetic VPN stress & stability regressions covering:
 * - VPN-01: strict lock ordering (`networkLock -> TunnelCommands`) under multi-threaded load;
 * - VPN-02: mandatory foreground promotion when `ACTION_START` arrives during `STOPPING`;
 * - VPN-05: single attempt-slot accounting on first `HeldTunRecovery` retry;
 * - 1000+ sequential/concurrent command transitions, cancellations, network flaps, timeouts,
 *   and 24h virtual-time adaptive/recovery simulation.
 */
class VpnStabilityAndStressTest {

    @Test
    fun vpn01_lockOrderStressUnderConcurrentNetworkCallbacksAndCommandCommitsNeverDeadlocks() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val networkLock = Any()
        val recovery = RecoveryCoordinator { System.nanoTime() / 1_000_000L }
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(2)
        val errors = AtomicInteger(0)

        try {
            // Thread A: simulates connectLocked reading repairRevision under networkLock BEFORE commands.commit().
            pool.submit {
                try {
                    repeat(600) { i ->
                        val repairRev = synchronized(networkLock) {
                            recovery.revision.takeIf { recovery.link.ready }
                        }
                        val opRef = AtomicInteger(0)
                        commands.submit(startId = i + 1) { opId ->
                            opRef.set(opId.toInt())
                            commands.commit(opId) {
                                // Must never acquire networkLock here; only consumes precomputed repairRev.
                                check(repairRev == null || repairRev >= 0L)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }

            // Thread B: simulates NetworkCallback + signalLocalFailure acquiring networkLock -> TunnelCommands.
            pool.submit {
                try {
                    repeat(600) { i ->
                        synchronized(networkLock) {
                            recovery.update(
                                PhysicalLink(
                                    id = if (i % 2 == 0) "wifi-1" else "cell-1",
                                    signature = if (i % 2 == 0) "WIFI" else "CELL",
                                    validated = i % 3 != 0,
                                ),
                            )
                            commands.isCurrent(i.toLong())
                            commands.commit(i.toLong()) { }
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }

            assertTrue("Deadlock or stall under concurrent networkLock + TunnelCommands load", done.await(15, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
        } finally {
            commands.close()
            scope.cancel()
            pool.shutdownNow()
        }
    }

    @Test
    fun vpn02_startIntentArrivingDuringNonForegroundStoppingAlwaysPromotesToForeground() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val promotedCount = AtomicInteger(0)
        val stopForegroundCount = AtomicInteger(0)
        var foregroundFlag = false
        var snapshot = VpnStatusSnapshot(state = VpnConnectionState.STOPPING, operationId = 1L)

        try {
            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Default,
                myPid = { 100 },
                currentSnapshot = { snapshot },
                hasActiveTunnel = { false },
                readLatestCommand = { Result.success(VpnCommandRecord(isStop = true, id = 10L, elapsedNs = 1L)) },
                verifyTarget = { _, _ -> ServiceStartVerificationOutcome.Valid(null) },
                promoteToForeground = {
                    foregroundFlag = true
                    promotedCount.incrementAndGet()
                },
                stopForegroundRemove = {
                    foregroundFlag = false
                    stopForegroundCount.incrementAndGet()
                },
                stopSelfResult = { true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { _, _ -> },
                onStopAccepted = { _ -> },
                runStop = { _, _, _ -> },
                isForeground = { foregroundFlag },
            )

            // Cold ACTION_STOP left state in STOPPING with foreground=false; ACTION_START arrives via startForegroundService.
            admission.onStartIntent(
                profileId = "p1",
                expectedConfigDigest = null,
                startId = 2,
                commandId = 9L, // Superseded by latest stop=10L
                receivedNs = 100L,
            )
            assertEquals("Must call startForeground even during STOPPING when !isForeground", 1, promotedCount.get())
            assertTrue(foregroundFlag)

            // Stale commandId while STOPPING and not foreground must also promote.
            foregroundFlag = false
            commands.submit(startId = 3, commandId = 20L, isStop = true) {}
            admission.onStartIntent(
                profileId = "p1",
                expectedConfigDigest = null,
                startId = 4,
                commandId = 5L, // Stale
                receivedNs = 200L,
            )
            assertEquals(2, promotedCount.get())
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun vpn05_heldTunRecoveryDoesNotDoubleChargeFirstAttemptInBackoffWindow() {
        var now = 0L
        val backoff = ReconnectBackoffPolicy(
            baseDelayMs = 1_000L,
            jitterFraction = 0.0,
            maxAttemptsInWindow = 5,
        )
        val gate = HeldTunRecovery(
            failedValidatedNetwork = "wifi",
            maxAttemptsPerNetwork = 3,
            allowRetryOnNewNetwork = true,
            backoff = backoff,
            nowMs = { now },
        )

        // Arming initial delay must not consume a slot in attemptTimestampsMs.
        assertEquals(1_000L, gate.retryDelayMs("wifi", true))
        assertEquals(0, backoff.attemptsInCurrentWindow)

        now = 1_000L
        assertTrue(gate.claim("wifi", true))
        assertEquals("First claim must debit exactly 1 backoff slot, not 2", 1, backoff.attemptsInCurrentWindow)
        assertEquals(2_000L, gate.retryDelayMs("wifi", true))

        now += 2_000L
        assertTrue(gate.claim("wifi", true))
        assertEquals(2, backoff.attemptsInCurrentWindow)
        assertEquals(4_000L, gate.retryDelayMs("wifi", true))

        now += 4_000L
        assertTrue(gate.claim("wifi", true))
        assertEquals(3, backoff.attemptsInCurrentWindow)

        // Switching to a new validated network still has 2 attempts left in the 5-attempt window.
        assertEquals(0L, gate.retryDelayMs("cell", true))
        assertTrue(gate.claim("cell", true))
        assertEquals(4, backoff.attemptsInCurrentWindow)
    }

    @Test
    fun stress1200SequentialAndConcurrentCommandTransitionsStayConsistentAndBounded() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val committed = AtomicInteger(0)
        val lastCommittedOp = AtomicInteger(0)

        try {
            // 100 settled sequential transitions + 1100 rapid alternating START / STOP preemptions = 1200 transitions.
            var lastSubmittedOp = 0L
            for (i in 1..100) {
                val settled = CompletableDeferred<Long>()
                assertTrue(
                    commands.submit(startId = i, commandId = i.toLong(), isStop = (i % 5 == 0)) { opId ->
                        commands.commit(opId) {
                            committed.incrementAndGet()
                            lastCommittedOp.set(opId.toInt())
                            settled.complete(opId)
                        }
                    },
                )
                lastSubmittedOp = withTimeout(5_000L) { settled.await() }
            }
            for (i in 101..1_200) {
                val isStop = (i % 7 == 0)
                val accepted = commands.submit(startId = i, commandId = i.toLong(), isStop = isStop) { opId ->
                    if (i % 5 == 0) delay(1L)
                    commands.commit(opId) {
                        committed.incrementAndGet()
                        lastCommittedOp.set(opId.toInt())
                    }
                }
                assertTrue(accepted)
            }
            // Wait for the final operation to complete cleanly.
            val finalDone = CompletableDeferred<Long>()
            assertTrue(
                commands.submit(startId = 1_201, commandId = 1_201L) { opId ->
                    commands.commit(opId) {
                        committed.incrementAndGet()
                        finalDone.complete(opId)
                    }
                },
            )
            val settledOp = withTimeout(10_000L) { finalDone.await() }
            assertTrue(settledOp > lastSubmittedOp)
            assertTrue(commands.isCurrent(settledOp))
            assertTrue("Expected at least 101 committed transitions", committed.get() >= 101)
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun virtual24HourAdaptiveAndNetworkFlapSimulationNeverLoopsInfinitely() {
        val keyA = CandidateKey("fpA", StrategyId.BASE, EngineKind.XRAY)
        val controller = AdaptiveController(planWave = { _, _ ->
            PlannedWave(emptyList(), 0, passExhausted = true, earliestUnblockAtMs = null, anyEligibleInScope = false)
        })
        var now = 0L
        var state = controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = "A",
                rootGroupId = "g1",
                activeProfileId = "A",
                activeKey = keyA,
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            ),
            now,
        ).state

        var roundId = 0L
        var linkEpoch = 1L
        val twentyFourHoursMs = 24L * 60L * 60L * 1_000L
        var steps = 0

        while (now < twentyFourHoursMs) {
            steps++
            now += 60_000L // 1-minute virtual ticks across 24 hours (1440 steps)
            val hour = (now / 3_600_000L).toInt()
            // Simulate periodic network loss, roaming Wi-Fi <-> Mobile, Doze, and transport errors.
            when {
                steps % 120 == 0 -> {
                    val prevPhase = state.phase
                    state = controller.reduce(state, AdaptiveEvent.DozeChanged(true), now).state
                    assertTrue(state.dozing)
                    assertTrue(state.inFlight.isEmpty())
                    if (prevPhase in setOf(AdaptivePhase.SEARCH, AdaptivePhase.BACKOFF, AdaptivePhase.HELD, AdaptivePhase.VERIFY)) {
                        assertEquals(AdaptivePhase.WAIT_LINK, state.phase)
                    }
                }
                steps % 120 == 30 -> {
                    state = controller.reduce(state, AdaptiveEvent.DozeChanged(false), now).state
                }
                steps % 45 == 0 -> {
                    linkEpoch++
                    state = controller.reduce(
                        state,
                        AdaptiveEvent.LinkChanged(usable = false, validated = false, linkEpoch = linkEpoch, stableAtElapsedMs = now, reason = com.mirage.vpn.data.AdaptiveReason.NO_LINK),
                        now,
                    ).state
                }
                steps % 45 == 5 -> {
                    linkEpoch++
                    state = controller.reduce(
                        state,
                        AdaptiveEvent.LinkChanged(usable = true, validated = hour % 2 == 0, linkEpoch = linkEpoch, stableAtElapsedMs = now, reason = com.mirage.vpn.data.AdaptiveReason.NONE),
                        now,
                    ).state
                }
                state.phase == AdaptivePhase.WATCH || state.phase == AdaptivePhase.CONFIRM -> {
                    roundId++
                    val verdict = if (steps % 9 < 3) ProbeVerdict.TRANSPORT else ProbeVerdict.SUCCESS
                    val probe = if (verdict == ProbeVerdict.SUCCESS) ActiveProbe.success(45L)
                    else ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("drop"))
                    val evidence = RoundEvidence(
                        roundId = roundId,
                        operationId = 1L,
                        revision = linkEpoch,
                        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, verdict, ProbeStage.CONNECT, false, false, 45L),
                        secondary = if (verdict == ProbeVerdict.TRANSPORT) {
                            ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 45L)
                        } else null,
                        startedElapsedMs = now - 45L,
                        finishedElapsedMs = now,
                        probe = probe,
                        cancelled = false,
                    )
                    state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(evidence, keyA), now).state
                }
                state.phase == AdaptivePhase.BACKOFF && state.nextRetryAtElapsedMs in 1L..now -> {
                    state = controller.reduce(state, AdaptiveEvent.TimerWake, now).state
                }
            }
            // Invariants across all 1440 steps: never stuck in SWITCH/REPAIR, budgets bounded.
            assertFalse(state.phase == AdaptivePhase.SWITCH)
            assertTrue(state.ledger.probeStarts.size <= 32)
        }
        assertEquals(1440, steps)
        assertNotNull(state)
    }
}
