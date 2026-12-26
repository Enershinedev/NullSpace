package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.NativeProbeTypedResult
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProbePoolRecreationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleProfile(id: String = "P2") = VpnProfile(
        id = id,
        name = "Test",
        protocol = ProfileProtocol.VLESS,
        address = "entry.example",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@entry.example:443?encryption=none&security=tls&sni=entry.example&type=tcp#Test",
        configJson = """{"protocol":"vless"}""",
    )

    private fun validRequest(requestId: Long): ProbeRunRequest {
        val nonce = ProbeDigest.generateNonce()
        val profile = sampleProfile()
        val settings = AppSettings()
        return ProbeRunRequest(
            protocolVersion = ProbeProtocol.VERSION,
            requestId = requestId,
            profileId = profile.id,
            strategyId = StrategyId.BASE,
            expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, profile),
            settingsDigest = ProbeDigest.settingsDigest(nonce, settings),
            nonce = nonce,
            networkHandle = 42L,
            expiresElapsedMs = 10_000L,
        )
    }

    private fun key(id: String) = CandidateKey("fp-$id", StrategyId.BASE, EngineKind.XRAY)

    private fun candidate(id: String, ordinal: Int = 0) = PlannedCandidate(
        key = key(id),
        profileId = id,
        groupId = "g1",
        outer = OuterTransport.TCP,
        endpointKey = "ep-$id",
        credentialKey = "cred-$id",
        ordinal = ordinal,
    )

    private fun startSession(controller: AdaptiveController, now: Long = 1_000L): AdaptiveState =
        controller.reduce(
            AdaptiveState(),
            AdaptiveEvent.StartSession(
                sessionEpoch = 1L,
                ownerEpoch = 1L,
                rootProfileId = "A",
                rootGroupId = "g1",
                activeProfileId = "A",
                activeKey = key("A"),
                adaptiveAllowed = true,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = now,
            ),
            now,
        ).state

    @Test
    fun closeBusyRecreateLoseBinderPropagatesLateUnconfirmedCleanupAndBlocksLinkChange() = runBlocking {
        val runSent = CompletableDeferred<Unit>()
        val callbacksRef = AtomicReference<ProbeBinderCallbacks?>(null)
        val gen1CloseCount = AtomicInteger(0)
        val gen2RunCount = AtomicInteger(0)
        val stateChanges = AtomicInteger(0)
        val generation = AtomicInteger(0)

        val holder = ProbePoolHolder {
            val gen = generation.incrementAndGet()
            // Distinct ProbeAdmission per generation proves cross-generation blocking comes from ProbePoolHolder.
            val dir = tempFolder.newFolder("gen-$gen")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val backend: ProbeSlotBackend = if (gen == 1) {
                BoundProbeSlotBackend(
                    transport = object : ProbeBinderTransport {
                        override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                            callbacksRef.set(callbacks)
                            callbacks.onConnected(
                                object : ProbeBoundEndpoint {
                                    override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                                    override fun sendRun(request: ProbeRunRequest) {
                                        runSent.complete(Unit)
                                    }
                                    override fun sendCancel(requestId: Long) {
                                        throw RuntimeException("Binder lost")
                                    }
                                },
                            )
                            return AutoCloseable {}
                        }

                        override fun close() {
                            gen1CloseCount.incrementAndGet()
                        }
                    },
                    nowElapsedMs = { 100L },
                    bindTimeoutMs = 500L,
                    cleanupTimeoutMs = 80L,
                )
            } else {
                object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                        gen2RunCount.incrementAndGet()
                        return ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.VERIFIED,
                            actualEngine = EngineKind.XRAY,
                            elapsedBucket = 1,
                            finishedElapsedMs = 200L,
                        )
                    }

                    override fun hasUnconfirmedCleanup(): Boolean = false
                    override fun close() {}
                }
            }
            CandidateProbePool(
                admission = admission,
                xrayBackends = listOf(backend),
                nativeProbe = NativeCandidateProbe("test-gen-$gen"),
                nativeHy2Allowed = { true },
                maxConcurrentSlots = { 1 },
                nowElapsedMs = { 100L },
            )
        }
        holder.addOnStateChangedListener { stateChanges.incrementAndGet() }

        // 1. Start BUSY probe on generation 1.
        val pool1 = holder.getOrCreate()
        val gen1Job = async { pool1.runSingleXrayProbe(validRequest(1L)) }
        runSent.await()
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())
        assertFalse(holder.isAllSlotsClean())

        // 2. Close BUSY holder (and verify double closeAndClear is safe and does not drop retiring generation).
        holder.closeAndClear()
        holder.closeAndClear()
        assertNull(holder.getOrNull())
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())
        assertFalse(holder.isAllSlotsClean())
        assertEquals("Gen 1 backend must remain open until active slot drains", 0, gen1CloseCount.get())

        // 3. Recreate pool generation 2 while generation 1 is still BUSY.
        val pool2 = holder.getOrCreate()
        assertNotSame(pool1, pool2)
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())
        assertEquals(ProbeCleanupState.BUSY, pool2.cleanupState())
        assertFalse(pool2.isAllSlotsClean())
        assertNull("Wave must stay blocked while retiring generation is BUSY", pool2.openWave())

        val busyXray = pool2.runSingleXrayProbe(validRequest(2L))
        assertEquals(AdaptiveOutcome.BUSY, busyXray.outcome)
        assertFalse(busyXray.slotAcquired)
        assertEquals(0, gen2RunCount.get())

        val busyNative = pool2.runSingleNativeHy2Probe(
            requestId = 3L,
            binaryFile = File(tempFolder.root, "hy2"),
            cacheDir = tempFolder.root,
            rawConfigJson = "{}",
            expiresElapsedMs = 10_000L,
            runner = { _, _ -> NativeProbeTypedResult(AdaptiveOutcome.VERIFIED) },
        )
        assertEquals(AdaptiveOutcome.BUSY, busyNative.outcome)
        assertFalse(busyNative.slotAcquired)

        // 4. Lose Binder on generation 1 without DeathRecipient -> late CLEANUP_FAILED.
        callbacksRef.get()!!.onServiceDisconnected()
        val gen1Res = gen1Job.await()
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, gen1Res.outcome)
        assertEquals("Gen 1 backend must close exactly once after drain", 1, gen1CloseCount.get())
        // Double close on already-closed pool1 must remain a safe no-op.
        pool1.close()
        pool1.close()
        assertEquals(1, gen1CloseCount.get())

        // 5. Late UNCONFIRMED_CLEANUP must propagate to holder, generation 2, and generation 3.
        assertTrue(holder.hasUnconfirmedCleanup())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, holder.cleanupState())
        assertFalse(holder.isAllSlotsClean())
        assertTrue(pool2.hasUnconfirmedCleanup())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, pool2.cleanupState())
        assertFalse(pool2.isAllSlotsClean())
        assertNull(pool2.openWave())
        assertTrue(stateChanges.get() > 0)

        val blockedGen2 = pool2.runSingleXrayProbe(validRequest(4L))
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, blockedGen2.outcome)
        assertFalse(blockedGen2.slotAcquired)
        assertEquals(0, gen2RunCount.get())

        val blockedNative = pool2.runSingleNativeHy2Probe(
            requestId = 5L,
            binaryFile = File(tempFolder.root, "hy2"),
            cacheDir = tempFolder.root,
            rawConfigJson = "{}",
            expiresElapsedMs = 10_000L,
            runner = { _, _ -> NativeProbeTypedResult(AdaptiveOutcome.VERIFIED) },
        )
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, blockedNative.outcome)
        assertFalse(blockedNative.slotAcquired)

        holder.closeAndClear()
        val pool3 = holder.getOrCreate()
        assertTrue(pool3.hasUnconfirmedCleanup())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, pool3.cleanupState())
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, pool3.runSingleXrayProbe(validRequest(6L)).outcome)

        // 6. Controller receives CLEANUP_FAILED -> enters BLOCKED_LOCAL; link change must NOT lift block.
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candidate("B")), 0, false, null, true) },
        )
        var state = startSession(controller, now = 1_000L)
        state = controller.reduce(state, AdaptiveEvent.CleanupFailed(waveIndex = null), 2_000L).state
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, state.phase)
        assertEquals(AdaptiveReason.CLEANUP, state.reason)

        val linkLost = controller.reduce(
            state,
            AdaptiveEvent.LinkChanged(
                usable = false,
                validated = false,
                reason = AdaptiveReason.NO_LINK,
                linkEpoch = 2L,
                stableAtElapsedMs = 3_000L,
            ),
            3_000L,
        )
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, linkLost.state.phase)
        assertEquals(AdaptiveReason.CLEANUP, linkLost.state.reason)
        assertTrue(linkLost.effects.isEmpty())

        val linkRestored = controller.reduce(
            linkLost.state,
            AdaptiveEvent.LinkChanged(
                usable = true,
                validated = true,
                reason = AdaptiveReason.NONE,
                linkEpoch = 3L,
                stableAtElapsedMs = 4_000L,
            ),
            4_000L,
        )
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, linkRestored.state.phase)
        assertEquals(AdaptiveReason.CLEANUP, linkRestored.state.reason)
        assertTrue(linkRestored.effects.isEmpty())

        holder.closeAndClear()
    }

    @Test
    fun closeBusyRecreateUnblocksOnlyAfterConfirmedCleanStop() = runBlocking {
        val runSent = CompletableDeferred<Unit>()
        val callbacksRef = AtomicReference<ProbeBinderCallbacks?>(null)
        val gen1CloseCount = AtomicInteger(0)
        val gen2RunCount = AtomicInteger(0)
        val stateChanges = AtomicInteger(0)
        val generation = AtomicInteger(0)

        val holder = ProbePoolHolder {
            val gen = generation.incrementAndGet()
            val dir = tempFolder.newFolder("clean-gen-$gen")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val backend: ProbeSlotBackend = if (gen == 1) {
                BoundProbeSlotBackend(
                    transport = object : ProbeBinderTransport {
                        override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                            callbacksRef.set(callbacks)
                            callbacks.onConnected(
                                object : ProbeBoundEndpoint {
                                    override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                                    override fun sendRun(request: ProbeRunRequest) {
                                        runSent.complete(Unit)
                                    }
                                    override fun sendCancel(requestId: Long) {}
                                },
                            )
                            return AutoCloseable {}
                        }

                        override fun close() {
                            gen1CloseCount.incrementAndGet()
                        }
                    },
                    nowElapsedMs = { 100L },
                    bindTimeoutMs = 500L,
                    cleanupTimeoutMs = 150L,
                )
            } else {
                object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                        gen2RunCount.incrementAndGet()
                        return ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.VERIFIED,
                            actualEngine = EngineKind.XRAY,
                            elapsedBucket = 1,
                            finishedElapsedMs = 200L,
                        )
                    }

                    override fun hasUnconfirmedCleanup(): Boolean = false
                    override fun close() {}
                }
            }
            CandidateProbePool(admission, backend, nowElapsedMs = { 100L })
        }
        holder.addOnStateChangedListener { stateChanges.incrementAndGet() }

        val pool1 = holder.getOrCreate()
        val gen1Job = async { pool1.runSingleXrayProbe(validRequest(10L)) }
        runSent.await()

        holder.closeAndClear()
        val pool2 = holder.getOrCreate()
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())
        assertEquals(AdaptiveOutcome.BUSY, pool2.runSingleXrayProbe(validRequest(11L)).outcome)
        assertEquals(0, gen2RunCount.get())

        // Confirmed clean DONE on gen 1 releases retiring pool and unblocks gen 2.
        callbacksRef.get()!!.onDone(
            ProbeDoneResponse(
                requestId = 10L,
                outcome = AdaptiveOutcome.CANCELLED,
                actualEngine = null,
                elapsedBucket = 1,
                finishedElapsedMs = 150L,
            ),
        )
        assertEquals(AdaptiveOutcome.CANCELLED, gen1Job.await().outcome)
        assertEquals(1, gen1CloseCount.get())
        assertFalse(holder.hasUnconfirmedCleanup())
        assertEquals(ProbeCleanupState.CLEAN, holder.cleanupState())
        assertTrue(holder.isAllSlotsClean())
        assertTrue(pool2.isAllSlotsClean())
        assertTrue(stateChanges.get() > 0)

        val gen2Res = pool2.runSingleXrayProbe(validRequest(12L))
        assertEquals(AdaptiveOutcome.VERIFIED, gen2Res.outcome)
        assertTrue(gen2Res.slotAcquired)
        assertEquals(1, gen2RunCount.get())

        holder.closeAndClear()
    }

    @Test
    fun doubleCloseAndThrowingBackendCloseAreSafe() = runBlocking {
        val dir = tempFolder.newFolder("double-close")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val closeCalls0 = AtomicInteger(0)
        val closeCalls1 = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()

        val backend0 = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                started.complete(Unit)
                gate.await()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 1,
                    finishedElapsedMs = 120L,
                )
            }

            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {
                closeCalls0.incrementAndGet()
                throw IllegalStateException("Simulated backend close error")
            }
        }
        val backend1 = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = error("unused")
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {
                closeCalls1.incrementAndGet()
            }
        }

        val holder = ProbePoolHolder {
            CandidateProbePool(
                admission = admission,
                xrayBackends = listOf(backend0, backend1),
                maxConcurrentSlots = { 2 },
                nowElapsedMs = { 100L },
            )
        }

        val pool = holder.getOrCreate()
        val job = async { pool.runSingleXrayProbe(validRequest(20L)) }
        started.await()

        pool.close()
        pool.close()
        holder.closeAndClear()
        holder.closeAndClear()
        assertEquals(0, closeCalls0.get())
        assertEquals(0, closeCalls1.get())
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())

        gate.complete(Unit)
        job.await()

        // Both backends must have been closed exactly once despite backend0 throwing.
        assertEquals(1, closeCalls0.get())
        assertEquals(1, closeCalls1.get())
        assertEquals(ProbeCleanupState.CLEAN, holder.cleanupState())
        assertTrue(holder.isAllSlotsClean())

        // Subsequent close calls remain idempotent no-ops.
        pool.close()
        holder.closeAndClear()
        assertEquals(1, closeCalls0.get())
        assertEquals(1, closeCalls1.get())
    }

    @Test
    fun blockedLocalIsNotLiftedByLinkDozeLibraryOrLocalFaultEvenWhenHeld() {
        val controller = AdaptiveController(
            planWave = { _, _ -> PlannedWave(listOf(candidate("B")), 0, false, null, true) },
        )
        val initial = startSession(controller, now = 1_000L)
        // Simulate BLOCKED_LOCAL while held = true (e.g. Repair HOLD or failed switch with unconfirmed cleanup).
        val blockedHeld = initial.copy(
            phase = AdaptivePhase.BLOCKED_LOCAL,
            reason = AdaptiveReason.CLEANUP,
            held = true,
            trafficHeld = true,
        )

        val afterLinkDown = controller.reduce(
            blockedHeld,
            AdaptiveEvent.LinkChanged(
                usable = false,
                validated = false,
                reason = AdaptiveReason.NO_LINK,
                linkEpoch = 2L,
                stableAtElapsedMs = 2_000L,
            ),
            2_000L,
        )
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterLinkDown.state.phase)
        assertEquals(AdaptiveReason.CLEANUP, afterLinkDown.state.reason)
        assertTrue(afterLinkDown.effects.isEmpty())

        val afterLinkUp = controller.reduce(
            afterLinkDown.state,
            AdaptiveEvent.LinkChanged(
                usable = true,
                validated = true,
                reason = AdaptiveReason.NONE,
                linkEpoch = 3L,
                stableAtElapsedMs = 3_000L,
            ),
            3_000L,
        )
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterLinkUp.state.phase)
        assertEquals(AdaptiveReason.CLEANUP, afterLinkUp.state.reason)
        assertTrue(afterLinkUp.effects.isEmpty())

        val afterDozeEnter = controller.reduce(afterLinkUp.state, AdaptiveEvent.DozeChanged(true), 4_000L)
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterDozeEnter.state.phase)
        assertTrue(afterDozeEnter.effects.isEmpty())

        val afterDozeExit = controller.reduce(afterDozeEnter.state, AdaptiveEvent.DozeChanged(false), 5_000L)
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterDozeExit.state.phase)
        assertTrue(afterDozeExit.effects.isEmpty())

        val afterLibrary = controller.reduce(afterDozeExit.state, AdaptiveEvent.LibraryChanged(setOf("fp-B")), 6_000L)
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterLibrary.state.phase)
        assertTrue(afterLibrary.effects.isEmpty())

        val afterLocalFault = controller.reduce(afterLibrary.state, AdaptiveEvent.LocalFault(cleanupConfirmed = true), 7_000L)
        assertEquals(AdaptivePhase.BLOCKED_LOCAL, afterLocalFault.state.phase)
        assertEquals(AdaptiveReason.CLEANUP, afterLocalFault.state.reason)
        assertTrue(afterLocalFault.effects.isEmpty())

        // Only explicit StopOrManualStart exits BLOCKED_LOCAL.
        val afterStop = controller.reduce(afterLocalFault.state, AdaptiveEvent.StopOrManualStart, 8_000L)
        assertEquals(AdaptivePhase.OFF, afterStop.state.phase)
    }

    @Test
    fun holderAlsoPropagatesLateUnconfirmedCleanupFromCancelledBusyProbe() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        val dirty = AtomicBoolean(false)
        val generation = AtomicInteger(0)

        val holder = ProbePoolHolder {
            val gen = generation.incrementAndGet()
            val dir = tempFolder.newFolder("cancel-gen-$gen")
            val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
            val backend: ProbeSlotBackend = if (gen == 1) {
                object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                        started.complete(Unit)
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                releaseCancel.await()
                                dirty.set(true)
                            }
                        }
                    }

                    override fun hasUnconfirmedCleanup(): Boolean = dirty.get()
                    override fun close() {}
                }
            } else {
                object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse =
                        ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.VERIFIED,
                            actualEngine = EngineKind.XRAY,
                            elapsedBucket = 1,
                            finishedElapsedMs = 200L,
                        )

                    override fun hasUnconfirmedCleanup(): Boolean = false
                    override fun close() {}
                }
            }
            CandidateProbePool(admission, backend, nowElapsedMs = { 100L })
        }

        val pool1 = holder.getOrCreate()
        val job = async { pool1.runSingleXrayProbe(validRequest(30L)) }
        started.await()

        // Simulate onDestroy order: cancel active probe, closeAndClear holder, then recreate holder.
        job.cancel()
        holder.closeAndClear()
        val pool2 = holder.getOrCreate()
        assertEquals(ProbeCleanupState.BUSY, holder.cleanupState())
        assertEquals(AdaptiveOutcome.BUSY, pool2.runSingleXrayProbe(validRequest(31L)).outcome)

        // Late cleanup failure finishes in NonCancellable finally of gen 1.
        releaseCancel.complete(Unit)
        job.join()

        assertTrue(holder.hasUnconfirmedCleanup())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, holder.cleanupState())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, pool2.cleanupState())
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, pool2.runSingleXrayProbe(validRequest(32L)).outcome)
        holder.closeAndClear()
    }
}
