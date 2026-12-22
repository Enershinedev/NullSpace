package com.mirage.vpn.adaptive

import android.app.ActivityManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveEnvironmentSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkEligibility
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.ProbeDoneResponse
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.ProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.TrialExecutionResult
import com.mirage.vpn.vpn.adaptive.WouldSwitchRecord
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveSearchTest {

    private fun vlessProfile(id: String, host: String): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = "g1",
        )
    }

    @Test
    fun dryRunSearchWithProbeAdmission_emitsSingleWouldSwitchAndRestoresFlags() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(com.mirage.vpn.BuildConfig.DEBUG, AdaptiveRuntimeFeatures.enabled)
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeHy2Enabled)

        val am = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        AdaptiveRuntimeFeatures.setDryRunSearchForTest(true)
        try {
            assertTrue(AdaptiveRuntimeFeatures.isDryRunSearchEnabled)
            assertTrue(AdaptiveRuntimeFeatures.isAdaptiveRuntimeEnabled)

            val admission = ProbeAdmission(context.noBackupFilesDir)
            val backend = object : ProbeSlotBackend {
                override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 50,
                    finishedElapsedMs = SystemClock.elapsedRealtime(),
                )

                override fun hasUnconfirmedCleanup(): Boolean = false
                override fun close() = Unit
            }
            val pool = CandidateProbePool(admission = admission, xrayBackend = backend)
            try {
                val profileA = vlessProfile("A", "node-a.example.org")
                val profileB = vlessProfile("B", "node-b.example.org")
                val group = SubscriptionGroup(id = "g1", name = "Main")
                val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
                val activeKey = AdaptiveRuntime.buildActiveCandidateKey(profileA, settings)

                var now = SystemClock.elapsedRealtime()
                val session = AdaptiveSession()
                session.startManualSession(
                    rootProfileId = profileA.id,
                    rootGroupId = group.id,
                    activeProfileId = profileA.id,
                    activeKey = activeKey,
                    settings = settings,
                    linkUsable = true,
                    linkValidated = false,
                    linkEpoch = 1L,
                    linkStableAtElapsedMs = now - 2_000L,
                    nowElapsedMs = now,
                )

                val wouldSwitches = mutableListOf<WouldSwitchRecord>()

                val runtime = AdaptiveRuntime(
                    session = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    scope = this,
                    onWake = {},
                    readLibrary = { AdaptiveLibrarySnapshot(listOf(group), listOf(profileA, profileB), settings, "s1") },
                    runControlProbe = { reqId ->
                        val t = SystemClock.elapsedRealtime()
                        RoundEvidence(
                            roundId = reqId,
                            operationId = 1L,
                            revision = 1L,
                            primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 10L),
                            secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 10L),
                            startedElapsedMs = t,
                            finishedElapsedMs = t,
                            probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
                            cancelled = false,
                        )
                    },
                    runTrial = { candidate, profile, _, requestId ->
                        val res = pool.runSingleXrayProbe(
                            ProbeRunRequest(
                                requestId = requestId,
                                profileId = profile.id,
                                strategyId = candidate.key.strategyId,
                                expectedConfigDigest = "0123456789abcdef0123456789abcdef",
                                settingsDigest = "abcdef0123456789abcdef0123456789",
                                nonce = "11223344556677889900aabbccddeeff",
                                networkHandle = 100L,
                                expiresElapsedMs = SystemClock.elapsedRealtime() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                            ),
                        )
                        TrialExecutionResult(res.outcome, res.finishedElapsedMs)
                    },
                    onPublish = {},
                    onWouldSwitch = { wouldSwitches.add(it) },
                    nowElapsedMs = { now },
                    dryRunSwitch = true,
                )

                runtime.syncEnvironment(
                    AdaptiveEnvironmentSnapshot(
                        settings = settings,
                        linkEligibility = AdaptiveLinkEligibility.Eligible(
                            validated = false,
                            reason = AdaptiveReason.UNVALIDATED,
                            networkHandle = 100L,
                            pingNetworkType = PingNetworkType.CELLULAR,
                            weakNetworkHint = true,
                        ),
                        linkSnapshot = AdaptiveLinkSnapshot(
                            registrationEpoch = 1L,
                            linkEpoch = 1L,
                            networkHandle = 100L,
                            changedAtElapsedMs = now - 2_000L,
                        ),
                        dozing = false,
                        screenOffOrPowerSave = false,
                        libraryStamp = "s1",
                    ),
                    now,
                )

                val fail1 = RoundEvidence(
                    roundId = 1L,
                    operationId = 1L,
                    revision = 1L,
                    primary = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 10L),
                    secondary = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, false, false, 10L),
                    startedElapsedMs = now,
                    finishedElapsedMs = now,
                    probe = ActiveProbe.failure(ProbeStage.CONNECT, RuntimeException("transport")),
                    cancelled = false,
                )
                runtime.onMainRoundCompleted(fail1, activeKey, now)
                now += 3_100L
                val fail2 = fail1.copy(roundId = 2L, startedElapsedMs = now, finishedElapsedMs = now)
                runtime.onMainRoundCompleted(fail2, activeKey, now)

                repeat(20) {
                    if (wouldSwitches.isNotEmpty()) return@repeat
                    delay(25L)
                    now = SystemClock.elapsedRealtime()
                    runtime.drainEvents(now)
                }

                assertEquals(1, wouldSwitches.size)
                assertEquals("B", wouldSwitches.single().candidate.profileId)
                assertEquals(AdaptivePhase.BACKOFF, runtime.currentState.phase)
                runtime.stopSession(now)
            } finally {
                pool.close()
            }
        } finally {
            AdaptiveRuntimeFeatures.setDryRunSearchForTest(false)
        }
        assertFalse(AdaptiveRuntimeFeatures.isDryRunSearchEnabled)
    }
}
