package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.AdaptiveRouteStaleException
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.DeepProfileProbe
import com.mirage.vpn.core.EnginePlan
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.NativeProbeTypedResult
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeRoundResult
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.core.ProxyCoreEngine
import com.mirage.vpn.core.planEngine
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.StartOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Acceptance tests for B-11 (Automatic native BASE):
 * - Single `NativeCandidateProbe` in `:vpn` surviving pool recreation.
 * - Native-only and `NEEDS_NATIVE` (after confirmed Xray cleanup) require a separate verified attempt,
 *   permissions, live network, and probe budget.
 * - Network timeout, dirty stop (`CLEANUP_FAILED`), and budget exhaustion exclude fallback.
 * - `X+H` concurrent wave is allowed; `H+H` is forbidden in both planner and pool.
 * - Unverified primary fallback is forbidden on adaptive paths while manual Hy2 in OFF is preserved.
 */
class AdaptiveNativeBaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun resetOverrides() {
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(null)
        AdaptiveRuntimeFeatures.setMaxProbeSlotsForTest(null)
    }

    private fun vlessProfile(id: String, host: String = "$id.example.org", groupId: String = "g1"): VpnProfile {
        val tail = id.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }.padEnd(12, 'a').take(12)
        val uri = "vless://11111111-1111-1111-1111-$tail@$host:443?encryption=none&security=tls&sni=$host&type=tcp#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun hy2PlainProfile(id: String, host: String = "$id.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "hysteria2://secret-$id@$host:443?sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun hy2GeckoProfile(id: String, host: String = "$id.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "hysteria2://secret-$id@$host:443?sni=$host&obfs=gecko&obfs-password=longpassword123#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun nativeAllowedSettings(
        selectedProfileId: String,
        hy2ViaXray: Boolean = true,
        dualSlot: Boolean = false,
    ): AppSettings = AppSettings(
        adaptiveRecovery = true,
        autoFailoverEnabled = true,
        hy2ViaXray = hy2ViaXray,
        selectedProfileId = selectedProfileId,
        adaptiveConsentVersion = ADAPTIVE_CONSENT_SCHEMA_VERSION,
        adaptiveAutoNativeHy2Consent = true,
        adaptiveDualSlotConsent = dualSlot,
    )

    private fun transportEvidence(roundId: Long, nowMs: Long): RoundEvidence = RoundEvidence(
        roundId = roundId,
        operationId = 1L,
        revision = 1L,
        primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 120L),
        secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 120L),
        startedElapsedMs = nowMs - 200L,
        finishedElapsedMs = nowMs,
        probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
        cancelled = false,
    )

    private fun fakeBinary(): File = File(tempFolder.root, "libhysteria2.so").apply {
        if (!exists()) writeText("hy2-stub")
    }

    private class FakeSlotBackend(
        private val onExecute: suspend (ProbeRunRequest) -> ProbeDoneResponse,
        private val cleanupFailed: AtomicBoolean = AtomicBoolean(false),
    ) : ProbeSlotBackend {
        val executions = AtomicInteger(0)

        override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
            executions.incrementAndGet()
            return onExecute(request)
        }

        override fun hasUnconfirmedCleanup(): Boolean = cleanupFailed.get()
        override fun close() {}
    }

    private fun confirmDoubleFailure(
        runtime: AdaptiveRuntime,
        activeKey: CandidateKey,
        clock: AtomicLong,
    ) {
        runtime.onMainRoundCompleted(transportEvidence(1L, clock.get()), activeKey, clock.get())
        clock.addAndGet(3_500L)
        runtime.onMainRoundCompleted(transportEvidence(2L, clock.get()), activeKey, clock.get())
    }

    @Test
    fun nativeOnlyProfileRoutesDirectlyToNativeCandidateProbeAndAdmitsNativeKey() = runBlocking {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("a1", "a1.example.org")
        val geckoH = hy2GeckoProfile("h1", "h1.example.org")
        val settings = nativeAllowedSettings(selectedProfileId = profileA.id, hy2ViaXray = true)
        val clock = AtomicLong(10_000L)
        val session = AdaptiveSession()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = clock.get(),
        )

        val dir = tempFolder.newFolder("native-only")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val xrayBackend = FakeSlotBackend({ error("Xray backend must never run for native-only Gecko BASE") })
        val nativeProbe = NativeCandidateProbe("adaptive")
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(xrayBackend),
            nativeProbe = nativeProbe,
            nativeHy2Allowed = { true },
            maxConcurrentSlots = { 1 },
            nowElapsedMs = clock::get,
        )

        val admitted = CompletableDeferred<PlannedCandidate>()
        val wakeSignal = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var nativeCalls = 0
        try {
            lateinit var runtime: AdaptiveRuntime
            runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = scope,
                onWake = { wakeSignal.complete(Unit) },
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, geckoH), settings, "s1") },
                runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                runTrial = { candidate, profile, effSettings, reqId ->
                    assertEquals(EngineKind.NATIVE_HY2, candidate.key.engineKind)
                    val effPolicy = session.policy!!.toEffectivePolicy(configuredMaxSlots = 1, nativeHy2GateEnabled = true)
                    val plan = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
                        candidate = candidate,
                        profile = profile,
                        group = group,
                        settings = effSettings,
                        effectivePolicy = effPolicy,
                        verifiedNeedsNativeFingerprints = session.state.ledger.nativeFallbackFingerprints,
                    ) as NativeTrialPlanResult.Ready
                    val done = pool.runSingleNativeHy2Probe(
                        requestId = reqId,
                        binaryFile = fakeBinary(),
                        cacheDir = dir,
                        rawConfigJson = plan.rawConfigJson,
                        expiresElapsedMs = clock.get() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                        runner = { _, _ ->
                            nativeCalls++
                            NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 40L, finishedElapsedMs = clock.get())
                        },
                        onSlotAcquired = { id, started -> runtime.onTrialSlotAcquired(id, started) },
                    )
                    TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs, actualEngine = done.actualEngine)
                },
                onPublish = {},
                onAdmitSwitch = { cand, _, _ -> admitted.complete(cand) },
                nativeHy2Allowed = { true },
                maxProbeSlots = { 1 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = clock::get,
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            confirmDoubleFailure(runtime, activeKey, clock)
            if (!BuildConfig.DEBUG) {
                assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
                assertEquals(AdaptiveReason.NO_CANDIDATES, runtime.currentState.reason)
                assertEquals(0, nativeCalls)
                assertTrue(pool.isAllSlotsClean())
                runtime.closeOwner()
                return@runBlocking
            }
            withTimeout(3_000L) {
                while (!admitted.isCompleted) {
                    runtime.drainEvents(clock.get())
                    kotlinx.coroutines.delay(10L)
                }
            }
            val winner = admitted.await()
            assertEquals(geckoH.id, winner.profileId)
            assertEquals(StrategyId.BASE, winner.key.strategyId)
            assertEquals(EngineKind.NATIVE_HY2, winner.key.engineKind)
            assertEquals(0, xrayBackend.executions.get())
            assertEquals(1, nativeCalls)
            assertEquals(1, session.state.ledger.probeStarts.size)
            assertTrue(pool.isAllSlotsClean())
        } finally {
            pool.close()
            scope.finishTestJobs()
        }
    }

    @Test
    fun needsNativeAfterCleanXrayLaunchesSeparateVerifiedNativeAttemptAndDebitsBothProbes() = runBlocking {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("a1", "a1.example.org")
        val plainHy2 = hy2PlainProfile("h1", "h1.example.org")
        val settings = nativeAllowedSettings(selectedProfileId = profileA.id, hy2ViaXray = true)
        val clock = AtomicLong(20_000L)
        val session = AdaptiveSession()
        val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
        session.startManualSession(
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            activeKey = activeKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = clock.get(),
        )

        val dir = tempFolder.newFolder("needs-native-flow")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val xrayReqIds = CopyOnWriteArrayList<Long>()
        val nativeReqIds = CopyOnWriteArrayList<Long>()
        val xrayBackend = FakeSlotBackend({ req ->
            xrayReqIds.add(req.requestId)
            ProbeDoneResponse(
                requestId = req.requestId,
                outcome = AdaptiveOutcome.NEEDS_NATIVE,
                actualEngine = EngineKind.NATIVE_HY2,
                elapsedBucket = 50,
                finishedElapsedMs = clock.get(),
            )
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(xrayBackend),
            nativeProbe = NativeCandidateProbe("adaptive"),
            nativeHy2Allowed = { true },
            maxConcurrentSlots = { 1 },
            nowElapsedMs = clock::get,
        )

        val admitted = CompletableDeferred<PlannedCandidate>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            lateinit var runtime: AdaptiveRuntime
            runtime = AdaptiveRuntime(
                session = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                scope = scope,
                onWake = {},
                readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), settings, "s1") },
                runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                runTrial = { candidate, profile, effSettings, reqId ->
                    if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                        // Xray slot must be completely clean before native attempt starts.
                        assertTrue("Xray cleanup must be confirmed before native probe", pool.isAllSlotsClean())
                        val effPolicy = session.policy!!.toEffectivePolicy(configuredMaxSlots = 1, nativeHy2GateEnabled = true)
                        val plan = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
                            candidate = candidate,
                            profile = profile,
                            group = group,
                            settings = effSettings,
                            effectivePolicy = effPolicy,
                            verifiedNeedsNativeFingerprints = session.state.ledger.nativeFallbackFingerprints,
                        ) as NativeTrialPlanResult.Ready
                        val done = pool.runSingleNativeHy2Probe(
                            requestId = reqId,
                            binaryFile = fakeBinary(),
                            cacheDir = dir,
                            rawConfigJson = plan.rawConfigJson,
                            expiresElapsedMs = clock.get() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                            runner = { _, _ ->
                                nativeReqIds.add(reqId)
                                NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 60L, finishedElapsedMs = clock.get())
                            },
                            onSlotAcquired = { id, started -> runtime.onTrialSlotAcquired(id, started) },
                        )
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs, actualEngine = done.actualEngine)
                    } else {
                        val req = ProbeRunRequest(
                            requestId = reqId,
                            profileId = profile.id,
                            strategyId = candidate.key.strategyId,
                            expectedConfigDigest = "1234567890abcdef",
                            settingsDigest = "1234567890abcdef",
                            nonce = "1234567890abcdef",
                            networkHandle = 1L,
                            expiresElapsedMs = clock.get() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                        )
                        val done = pool.runSingleXrayProbe(req) { id, started -> runtime.onTrialSlotAcquired(id, started) }
                        TrialExecutionResult(done.outcome, done.finishedElapsedMs, done.slotAcquired, done.startedElapsedMs, actualEngine = done.actualEngine)
                    }
                },
                onPublish = {},
                onAdmitSwitch = { cand, _, _ -> admitted.complete(cand) },
                nativeHy2Allowed = { true },
                maxProbeSlots = { 1 },
                probeCleanupState = { pool.cleanupState() },
                nowElapsedMs = clock::get,
                jitter = { 0.0 },
                dryRunSwitch = false,
            )

            confirmDoubleFailure(runtime, activeKey, clock)
            if (!BuildConfig.DEBUG) {
                // BASE Xray probe may run in Release, but automatic native Hy2 fallback stays closed.
                withTimeout(3_000L) {
                    while (runtime.isSearchInFlight()) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                assertTrue(nativeReqIds.isEmpty())
                assertTrue(pool.isAllSlotsClean())
                runtime.closeOwner()
                return@runBlocking
            }
            withTimeout(3_000L) {
                while (!admitted.isCompleted) {
                    runtime.drainEvents(clock.get())
                    kotlinx.coroutines.delay(10L)
                }
            }
            val winner = admitted.await()
            assertEquals(plainHy2.id, winner.profileId)
            assertEquals(EngineKind.NATIVE_HY2, winner.key.engineKind)
            assertEquals(1, xrayReqIds.size)
            assertEquals(1, nativeReqIds.size)
            assertNotEquals("Native attempt must have its own separate requestId", xrayReqIds.single(), nativeReqIds.single())
            assertEquals("Both Xray and Native attempts must debit probe budget", 2, session.state.ledger.probeStarts.size)
        } finally {
            pool.close()
            scope.finishTestJobs()
        }
    }

    @Test
    fun networkTimeoutDirtyStopAndBudgetExhaustionExcludeNativeFallback() = runBlocking {
        // 1. Network timeout during Xray probe -> NEVER triggers native fallback.
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("a1", "a1.example.org")
        val plainHy2 = hy2PlainProfile("h1", "h1.example.org")
        val settings = nativeAllowedSettings(selectedProfileId = profileA.id, hy2ViaXray = true)
        val fpHy2 = AdaptiveHmac.profileFingerprint(plainHy2)

        run {
            val clock = AtomicLong(30_000L)
            val session = AdaptiveSession()
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = clock.get(),
            )
            var nativeCalls = 0
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), settings, "s1") },
                    runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                    runTrial = { candidate, _, _, _ ->
                        if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                            nativeCalls++
                            error("Native fallback must not launch after network timeout")
                        }
                        TrialExecutionResult(AdaptiveOutcome.TIMEOUT, clock.get(), slotAcquired = true, startedElapsedMs = clock.get(), actualEngine = EngineKind.XRAY_HY2)
                    },
                    onPublish = {},
                    nativeHy2Allowed = { true },
                    maxProbeSlots = { 1 },
                    nowElapsedMs = clock::get,
                    jitter = { 0.0 },
                    dryRunSwitch = false,
                )
                confirmDoubleFailure(runtime, activeKey, clock)
                withTimeout(3_000L) {
                    while (session.state.phase != AdaptivePhase.BACKOFF) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                assertEquals(0, nativeCalls)
                assertFalse(fpHy2 in session.state.ledger.nativeFallbackFingerprints)
            } finally {
                scope.finishTestJobs()
            }
        }

        // 2. Dirty stop (CLEANUP_FAILED) during Xray probe -> BLOCKED_LOCAL, zero native fallback.
        run {
            val clock = AtomicLong(40_000L)
            val session = AdaptiveSession()
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = clock.get(),
            )
            val dirty = AtomicBoolean(false)
            var nativeCalls = 0
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), settings, "s1") },
                    runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                    runTrial = { candidate, _, _, _ ->
                        if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                            nativeCalls++
                            error("Native fallback must not launch after dirty stop")
                        }
                        dirty.set(true)
                        // Even if a buggy worker reported NEEDS_NATIVE alongside unconfirmed cleanup, runtime forces CLEANUP_FAILED.
                        TrialExecutionResult(AdaptiveOutcome.NEEDS_NATIVE, clock.get(), slotAcquired = true, startedElapsedMs = clock.get(), actualEngine = EngineKind.NATIVE_HY2)
                    },
                    onPublish = {},
                    nativeHy2Allowed = { true },
                    maxProbeSlots = { 1 },
                    probeCleanupState = { if (dirty.get()) ProbeCleanupState.UNCONFIRMED_CLEANUP else ProbeCleanupState.CLEAN },
                    nowElapsedMs = clock::get,
                    jitter = { 0.0 },
                    dryRunSwitch = false,
                )
                confirmDoubleFailure(runtime, activeKey, clock)
                if (!BuildConfig.DEBUG) {
                    // Automatic native Hy2 stays disabled in Release.
                    withTimeout(3_000L) {
                        while (runtime.isSearchInFlight()) {
                            runtime.drainEvents(clock.get())
                            kotlinx.coroutines.delay(10L)
                        }
                    }
                    assertEquals(0, nativeCalls)
                    runtime.closeOwner()
                    return@run
                }
                withTimeout(3_000L) {
                    while (session.state.phase != AdaptivePhase.BLOCKED_LOCAL) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                assertEquals(AdaptiveReason.CLEANUP, session.state.reason)
                assertEquals(0, nativeCalls)
                assertFalse(fpHy2 in session.state.ledger.nativeFallbackFingerprints)
            } finally {
                scope.finishTestJobs()
            }
        }

        // 3. Budget exhaustion after Xray NEEDS_NATIVE -> BACKOFF(BUDGET), zero native fallback.
        run {
            val clock = AtomicLong(100_000L)
            val session = AdaptiveSession()
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = clock.get(),
            )
            // Pre-fill 5 of 6 probes in the 2-minute window so Xray NEEDS_NATIVE consumes the 6th (last) probe.
            val almostFullLedger = session.state.ledger.copy(
                probeStarts = listOf(90_000L, 91_000L, 92_000L, 93_000L, 94_000L),
            )
            session.updateState(session.sessionEpoch, session.ownerEpoch, session.state.copy(ledger = almostFullLedger))

            var nativeCalls = 0
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                lateinit var runtime: AdaptiveRuntime
                runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), settings, "s1") },
                    runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                    runTrial = { candidate, _, _, reqId ->
                        if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                            nativeCalls++
                            error("Native fallback must not launch when probe budget is exhausted")
                        }
                        runtime.onTrialSlotAcquired(reqId, clock.get())
                        TrialExecutionResult(AdaptiveOutcome.NEEDS_NATIVE, clock.get(), slotAcquired = true, startedElapsedMs = clock.get(), actualEngine = EngineKind.NATIVE_HY2)
                    },
                    onPublish = {},
                    nativeHy2Allowed = { true },
                    maxProbeSlots = { 1 },
                    nowElapsedMs = clock::get,
                    jitter = { 0.0 },
                    dryRunSwitch = false,
                )
                confirmDoubleFailure(runtime, activeKey, clock)
                withTimeout(3_000L) {
                    while (session.state.phase != AdaptivePhase.BACKOFF) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                assertEquals(0, nativeCalls)
                assertEquals(AdaptiveReason.BUDGET, session.state.reason)
                assertEquals(SearchLedger.MAX_PROBES_2M, session.state.ledger.probeStarts.size)
            } finally {
                scope.finishTestJobs()
            }
        }
    }

    @Test
    fun deepProfileProbeNeedsNativeOnStartConfigFailureRequiresCleanStopAndExcludesTimeoutAndStaleRoute() = runBlocking {
        val auth = SocksCredentials.generate(22345)

        // 1. Explicit Xray config failure in start() + clean stopChecked() -> NEEDS_NATIVE.
        run {
            var stops = 0
            val engine = object : ProxyCoreEngine {
                override val name = "Xray"
                var running = false
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override fun isRunning() = running
                override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                    running = true
                    return Result.failure(IllegalStateException("failed to load config: unsupported hy2 option"))
                }
                override suspend fun stop(): Result<Unit> {
                    stops++
                    running = false
                    return Result.success(Unit)
                }
            }
            val res = DeepProfileProbe().runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY_HY2,
                prepare = { EnginePlan("cfg", nativeHy2 = false) },
                awaitSocks = { _, _ -> error("must not await socks") },
                probeRound = { _, _ -> error("must not probe") },
                requireDirectRoute = {},
                openPort = { it(auth) },
                allowNativeFallbackOnStartConfigFailure = true,
            )
            assertEquals(AdaptiveOutcome.NEEDS_NATIVE, res.outcome)
            assertEquals(EngineKind.NATIVE_HY2, res.actualEngine)
            assertEquals(1, stops)
            assertFalse(engine.running)
        }

        // 2. Explicit Xray config failure in start() + dirty stopChecked() -> CLEANUP_FAILED (never NEEDS_NATIVE).
        run {
            val engine = object : ProxyCoreEngine {
                override val name = "Xray"
                var running = false
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override fun isRunning() = running
                override suspend fun start(config: String, socksPort: Int): Result<Unit> {
                    running = true
                    return Result.failure(IllegalStateException("failed to load config: bad"))
                }
                override suspend fun stop(): Result<Unit> = Result.failure(IllegalStateException("stuck"))
            }
            val res = DeepProfileProbe().runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY_HY2,
                prepare = { EnginePlan("cfg", nativeHy2 = false) },
                awaitSocks = { _, _ -> error("unused") },
                probeRound = { _, _ -> error("unused") },
                requireDirectRoute = {},
                openPort = { it(auth) },
                allowNativeFallbackOnStartConfigFailure = true,
            )
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res.outcome)
        }

        // 3. Timeout during prepare() returning nativeHy2=true -> TIMEOUT (never NEEDS_NATIVE).
        run {
            var now = 1_000L
            val engine = object : ProxyCoreEngine {
                override val name = "Xray"
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override fun isRunning() = false
                override suspend fun start(config: String, socksPort: Int) = Result.success(Unit)
                override suspend fun stop() = Result.success(Unit)
            }
            val res = DeepProfileProbe().runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY_HY2,
                prepare = {
                    now += 9_000L
                    EnginePlan("native", nativeHy2 = true, fallbackReason = "timeout")
                },
                awaitSocks = { _, _ -> error("unused") },
                probeRound = { _, _ -> error("unused") },
                requireDirectRoute = {},
                nowElapsedMs = { now },
                totalTimeoutMs = 8_000L,
                openPort = { it(auth) },
            )
            assertEquals(AdaptiveOutcome.TIMEOUT, res.outcome)
        }

        // 4. Stale route during prepare() returning nativeHy2=true -> STALE (never NEEDS_NATIVE).
        run {
            var routeChecks = 0
            val engine = object : ProxyCoreEngine {
                override val name = "Xray"
                override suspend fun version() = "test"
                override suspend fun validateConfig(config: String) = CoreValidationResult(true, "ok")
                override fun isRunning() = false
                override suspend fun start(config: String, socksPort: Int) = Result.success(Unit)
                override suspend fun stop() = Result.success(Unit)
            }
            val res = DeepProfileProbe().runTyped(
                engine = engine,
                engineKindForXray = EngineKind.XRAY_HY2,
                prepare = { EnginePlan("native", nativeHy2 = true, fallbackReason = "gecko") },
                awaitSocks = { _, _ -> error("unused") },
                probeRound = { _, _ -> error("unused") },
                requireDirectRoute = {
                    if (++routeChecks >= 2) throw AdaptiveRouteStaleException("network switched")
                },
                openPort = { it(auth) },
            )
            assertEquals(AdaptiveOutcome.STALE, res.outcome)
        }
    }

    @Test
    fun xPlusHIsAllowedAndHPlusHIsForbiddenInPlannerAndPool() = runBlocking {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val activeA = vlessProfile("a1", "a1.example.org")
        val h1 = hy2GeckoProfile("h1", "h1.example.org")
        val h2 = hy2GeckoProfile("h2", "h2.example.org")
        val x1 = vlessProfile("x1", "x1.example.org")
        val settings = nativeAllowedSettings(selectedProfileId = activeA.id, hy2ViaXray = true, dualSlot = true)
        val policy = AdaptiveEffectivePolicy.resolve(
            settings = settings,
            isDebugBuild = true,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
        )

        // Planner with [H1, H2, X1] picks X+H (1 native + 1 Xray), never H+H.
        val waveXH = CandidatePlanner.nextWave(
            input = PlannerInput(
                profiles = listOf(activeA, h1, h2, x1),
                groups = listOf(group),
                settings = settings,
                rootProfileId = activeA.id,
                rootGroupId = group.id,
                activeProfileId = activeA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_790_000_000L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 2,
                effectivePolicy = policy,
            ),
            ledger = SearchLedger(),
        )
        assertEquals(2, waveXH.candidates.size)
        assertEquals(1, waveXH.candidates.count { it.key.engineKind == EngineKind.NATIVE_HY2 })
        assertEquals(1, waveXH.candidates.count { it.key.engineKind == EngineKind.XRAY })

        // Planner with ONLY [H1, H2] picks at most 1 native (H+H forbidden).
        val waveHH = CandidatePlanner.nextWave(
            input = PlannerInput(
                profiles = listOf(activeA, h1, h2),
                groups = listOf(group),
                settings = settings,
                rootProfileId = activeA.id,
                rootGroupId = group.id,
                activeProfileId = activeA.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, true),
                nowEpochSec = 1_790_000_000L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 2,
                effectivePolicy = policy,
            ),
            ledger = SearchLedger(),
        )
        assertEquals(1, waveHH.candidates.size)
        assertEquals(EngineKind.NATIVE_HY2, waveHH.candidates.single().key.engineKind)

        // Pool enforces X+H concurrent execution and rejects H+H with BUSY.
        val dir = tempFolder.newFolder("xh-hh-pool")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val xrayStarted = CompletableDeferred<Unit>()
        val nativeStarted = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<Unit>()
        val xrayBackend = FakeSlotBackend({ req ->
            xrayStarted.complete(Unit)
            releaseAll.await()
            ProbeDoneResponse(
                requestId = req.requestId,
                outcome = AdaptiveOutcome.VERIFIED,
                actualEngine = EngineKind.XRAY,
                elapsedBucket = 50,
                finishedElapsedMs = 2_000L,
            )
        })
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackends = listOf(xrayBackend, FakeSlotBackend({ error("slot 1 unused") })),
            nativeProbe = NativeCandidateProbe("adaptive"),
            nativeHy2Allowed = { true },
            maxConcurrentSlots = { 2 },
            nowElapsedMs = { 1_000L },
        )
        try {
            val xrayJob = async {
                pool.runSingleXrayProbe(
                    ProbeRunRequest(
                        requestId = 1L,
                        profileId = x1.id,
                        strategyId = StrategyId.BASE,
                        expectedConfigDigest = "1234567890abcdef",
                        settingsDigest = "1234567890abcdef",
                        nonce = "1234567890abcdef",
                        networkHandle = 1L,
                        expiresElapsedMs = 60_000L,
                    ),
                )
            }
            xrayStarted.await()
            val native1Job = async {
                pool.runSingleNativeHy2Probe(
                    requestId = 2L,
                    binaryFile = fakeBinary(),
                    cacheDir = dir,
                    rawConfigJson = h1.configJson,
                    expiresElapsedMs = 60_000L,
                    runner = { _, _ ->
                        nativeStarted.complete(Unit)
                        releaseAll.await()
                        NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 40L, finishedElapsedMs = 2_000L)
                    },
                )
            }
            nativeStarted.await()
            assertEquals("X+H must run concurrently on 2 slots", 2, pool.activeSlotCount())

            // Second concurrent native probe must be rejected (H+H forbidden even if maxConcurrentSlots=2).
            val native2Res = pool.runSingleNativeHy2Probe(
                requestId = 3L,
                binaryFile = fakeBinary(),
                cacheDir = dir,
                rawConfigJson = h2.configJson,
                expiresElapsedMs = 60_000L,
                runner = { _, _ -> error("H+H must never acquire slot") },
            )
            assertEquals(AdaptiveOutcome.BUSY, native2Res.outcome)
            assertFalse(native2Res.slotAcquired)

            releaseAll.complete(Unit)
            assertEquals(AdaptiveOutcome.VERIFIED, xrayJob.await().outcome)
            assertEquals(AdaptiveOutcome.VERIFIED, native1Job.await().outcome)
            assertTrue(pool.isAllSlotsClean())
        } finally {
            pool.close()
        }
    }

    @Test
    fun singleNativeProbePreservesUnconfirmedCleanupAcrossPoolRecreation() = runBlocking {
        val dir = tempFolder.newFolder("single-native-holder")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val sharedNativeProbe = NativeCandidateProbe("adaptive")
        val stuckProcess = object : Process() {
            override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
            override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = false
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun destroy() {}
            override fun destroyForcibly(): Process = this
            override fun isAlive(): Boolean = true
        }
        val holder = ProbePoolHolder {
            CandidateProbePool(
                admission = admission,
                xrayBackends = listOf(FakeSlotBackend({ error("unused") })),
                nativeProbe = sharedNativeProbe,
                nativeHy2Allowed = { true },
                maxConcurrentSlots = { 1 },
                nowElapsedMs = { 1_000L },
            )
        }

        val h1 = hy2GeckoProfile("h1", "h1.example.org")
        val pool1 = holder.getOrCreate()
        val first = pool1.runSingleNativeHy2Probe(
            requestId = 1L,
            binaryFile = fakeBinary(),
            cacheDir = dir,
            rawConfigJson = h1.configJson,
            expiresElapsedMs = 60_000L,
            runner = { probe, _ ->
                probe.runTyped(
                    binaryFile = fakeBinary(),
                    cacheDir = dir,
                    rawConfigJson = h1.configJson,
                    startProcess = { _, _ -> stuckProcess },
                    checkSocksReady = {},
                    probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(10L), null, null, 1L, 11L) },
                    terminate = { _, _ -> },
                )
            },
        )
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, first.outcome)
        assertTrue(sharedNativeProbe.hasPendingStops())
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, holder.cleanupState())

        // Recreate pool via closeAndClear() -> single NativeCandidateProbe still keeps UNCONFIRMED_CLEANUP!
        holder.closeAndClear()
        val pool2 = holder.getOrCreate()
        assertEquals(ProbeCleanupState.UNCONFIRMED_CLEANUP, pool2.cleanupState())
        val second = pool2.runSingleNativeHy2Probe(
            requestId = 2L,
            binaryFile = fakeBinary(),
            cacheDir = dir,
            rawConfigJson = h1.configJson,
            expiresElapsedMs = 60_000L,
            runner = { _, _ -> error("Must not launch after unconfirmed cleanup") },
        )
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, second.outcome)
        assertFalse(second.slotAcquired)
    }

    @Test
    fun primaryFallbackIsForbiddenOnAdaptivePathsAndManualHy2InOffIsPreserved() = runBlocking {
        // Default release/debug gate remains closed.
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeHy2Enabled)

        // Adaptive switch and adaptive internal recovery from Xray forbid unverified primary fallback.
        assertFalse(
            PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
                isAdaptiveAdmission = true,
                origin = StartOrigin.ADAPTIVE_SWITCH,
                isSessionAdaptive = true,
                activeSessionEngine = EngineKind.XRAY_HY2,
            ),
        )
        assertFalse(
            PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
                isAdaptiveAdmission = false,
                origin = StartOrigin.INTERNAL_RECOVERY,
                isSessionAdaptive = true,
                activeSessionEngine = EngineKind.XRAY_HY2,
            ),
        )
        assertFalse(
            PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
                isAdaptiveAdmission = false,
                origin = StartOrigin.INTERNAL_RECOVERY,
                isSessionAdaptive = true,
                activeSessionEngine = EngineKind.XRAY,
            ),
        )

        // Manual Hy2 in OFF (both direct hy2ViaXray=false and hy2ViaXray=true fallback) stays preserved.
        assertTrue(
            PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
                isAdaptiveAdmission = false,
                origin = StartOrigin.USER_MANUAL,
                isSessionAdaptive = false,
                activeSessionEngine = null,
            ),
        )
        assertTrue(
            PrimaryNativeFallbackPolicy.allowUnverifiedPrimaryFallback(
                isAdaptiveAdmission = false,
                origin = StartOrigin.INTERNAL_RECOVERY,
                isSessionAdaptive = false,
                activeSessionEngine = null,
            ),
        )

        val plainHy2 = hy2PlainProfile("h-off", "hoff.example.org")
        val geckoHy2 = hy2GeckoProfile("h-gecko", "hgecko.example.org")
        val offSettingsNative = AppSettings(adaptiveRecovery = false, hy2ViaXray = false)
        val offSettingsXray = AppSettings(adaptiveRecovery = false, hy2ViaXray = true)

        val directNative = planEngine(plainHy2, offSettingsNative, null) { error("validate must not run when hy2ViaXray=false") }
        assertTrue(directNative.nativeHy2)

        val geckoFallback = planEngine(geckoHy2, offSettingsXray, null) { error("validate must not run on converter fallback") }
        assertTrue(geckoFallback.nativeHy2)

        val validationFallback = planEngine(plainHy2, offSettingsXray, null) { CoreValidationResult(false, "unsupported") }
        assertTrue(validationFallback.nativeHy2)

        // Unverified hy2ViaXray=true profile NOT in verifiedNeedsNativeFingerprints is rejected by AdaptiveNativeTrialPlanHelper.
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val adaptiveSettings = nativeAllowedSettings(selectedProfileId = "a1", hy2ViaXray = true)
        val policy = AdaptiveEffectivePolicy.resolve(adaptiveSettings, isDebugBuild = true, nativeHy2GateEnabled = true)
        val fp = AdaptiveHmac.profileFingerprint(plainHy2)
        val fakeNativeCandidate = PlannedCandidate(
            key = CandidateKey(fp, StrategyId.BASE, EngineKind.NATIVE_HY2),
            profileId = plainHy2.id,
            groupId = group.id,
            outer = com.mirage.vpn.data.OuterTransport.QUIC_UDP,
            endpointKey = "ep",
            credentialKey = "cred",
            ordinal = 0,
        )
        val rejected = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
            candidate = fakeNativeCandidate,
            profile = plainHy2,
            group = group,
            settings = adaptiveSettings,
            effectivePolicy = policy,
            verifiedNeedsNativeFingerprints = emptySet(),
        )
        assertTrue("Unverified hy2ViaXray=true must not silently resolve to native", rejected is NativeTrialPlanResult.Rejected)

        // Once verified via NEEDS_NATIVE fingerprint, prepareNativeTrial succeeds.
        val accepted = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
            candidate = fakeNativeCandidate,
            profile = plainHy2,
            group = group,
            settings = adaptiveSettings,
            effectivePolicy = policy,
            verifiedNeedsNativeFingerprints = setOf(fp),
        )
        assertTrue("Verified NEEDS_NATIVE fingerprint must resolve to native plan", accepted is NativeTrialPlanResult.Ready)
    }

    @Test
    fun rightsRevocationOrNetworkChangeAfterNeedsNativeExcludesNativeFallback() = runBlocking {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val profileA = vlessProfile("a1", "a1.example.org")
        val plainHy2 = hy2PlainProfile("h1", "h1.example.org")

        // 1. Auto native Hy2 consent revoked between Xray NEEDS_NATIVE and Wave 2 -> zero native probes.
        run {
            val initialSettings = nativeAllowedSettings(selectedProfileId = profileA.id, hy2ViaXray = true)
            var currentSettings = initialSettings
            val clock = AtomicLong(50_000L)
            val session = AdaptiveSession()
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, initialSettings, actualEngine = EngineKind.XRAY)
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = initialSettings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = clock.get(),
            )
            var nativeCalls = 0
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), currentSettings, "s1") },
                    runControlProbe = { reqId -> transportEvidence(reqId, clock.get()) },
                    runTrial = { candidate, _, _, _ ->
                        if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                            nativeCalls++
                            error("Native fallback must not run after consent revocation")
                        }
                        // Revoke native Hy2 consent right before returning NEEDS_NATIVE.
                        currentSettings = initialSettings.copy(adaptiveAutoNativeHy2Consent = false)
                        TrialExecutionResult(AdaptiveOutcome.NEEDS_NATIVE, clock.get(), slotAcquired = true, startedElapsedMs = clock.get(), actualEngine = EngineKind.NATIVE_HY2)
                    },
                    onPublish = {},
                    nativeHy2Allowed = { true },
                    maxProbeSlots = { 1 },
                    nowElapsedMs = clock::get,
                    jitter = { 0.0 },
                    dryRunSwitch = false,
                )
                confirmDoubleFailure(runtime, activeKey, clock)
                withTimeout(3_000L) {
                    while (session.state.phase != AdaptivePhase.BACKOFF && session.state.phase != AdaptivePhase.WATCH) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                assertEquals(0, nativeCalls)
            } finally {
                scope.finishTestJobs()
            }
        }

        // 2. Network change (LinkChanged) during Wave 1 after NEEDS_NATIVE -> cancels Wave 1, zero native fallback.
        run {
            val settings = nativeAllowedSettings(selectedProfileId = profileA.id, hy2ViaXray = true)
            val clock = AtomicLong(60_000L)
            val session = AdaptiveSession()
            val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings, actualEngine = EngineKind.XRAY)
            session.startManualSession(
                rootProfileId = profileA.id,
                rootGroupId = group.id,
                activeProfileId = profileA.id,
                activeKey = activeKey,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = clock.get(),
            )
            val controlHold = CompletableDeferred<Unit>()
            val trialDone = CompletableDeferred<Unit>()
            var nativeCalls = 0
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = scope,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, plainHy2), settings, "s1") },
                    runControlProbe = { reqId ->
                        controlHold.await()
                        transportEvidence(reqId, clock.get())
                    },
                    runTrial = { candidate, _, _, _ ->
                        if (candidate.key.engineKind == EngineKind.NATIVE_HY2) {
                            nativeCalls++
                            error("Native fallback must not run after network change")
                        }
                        trialDone.complete(Unit)
                        TrialExecutionResult(AdaptiveOutcome.NEEDS_NATIVE, clock.get(), slotAcquired = true, startedElapsedMs = clock.get(), actualEngine = EngineKind.NATIVE_HY2)
                    },
                    onPublish = {},
                    nativeHy2Allowed = { true },
                    maxProbeSlots = { 1 },
                    nowElapsedMs = clock::get,
                    jitter = { 0.0 },
                    dryRunSwitch = false,
                )
                confirmDoubleFailure(runtime, activeKey, clock)
                if (!BuildConfig.DEBUG) {
                    // Automatic native Hy2 stays disabled in Release.
                    controlHold.complete(Unit)
                    withTimeout(3_000L) {
                        while (runtime.isSearchInFlight()) {
                            runtime.drainEvents(clock.get())
                            kotlinx.coroutines.delay(10L)
                        }
                    }
                    assertEquals(0, nativeCalls)
                    runtime.closeOwner()
                    return@run
                }
                runtime.awaitSignal(trialDone, "trialDone")
                withTimeout(2_000L) {
                    while (!session.state.waveHadNeedsNative) {
                        runtime.drainEvents(clock.get())
                        kotlinx.coroutines.delay(10L)
                    }
                }
                // Simulate link change before Wave 1 finishes.
                runtime.syncEnvironment(
                    AdaptiveEnvironmentSnapshot(
                        settings = settings,
                        linkEligibility = AdaptiveLinkEligibility.Eligible(true, AdaptiveReason.NONE, 200L, PingNetworkType.CELLULAR, false),
                        linkSnapshot = AdaptiveLinkSnapshot(registrationEpoch = 1L, linkEpoch = 2L, networkHandle = 200L, changedAtElapsedMs = clock.get()),
                        dozing = false,
                        screenOffOrPowerSave = false,
                        libraryStamp = "s1",
                    ),
                    clock.get(),
                )
                controlHold.complete(Unit)
                runtime.drainEvents(clock.get())
                assertEquals(AdaptivePhase.WATCH, session.state.phase)
                assertFalse(session.state.waveHadNeedsNative)
                assertEquals(0, nativeCalls)
            } finally {
                scope.finishTestJobs()
            }
        }
    }
}
