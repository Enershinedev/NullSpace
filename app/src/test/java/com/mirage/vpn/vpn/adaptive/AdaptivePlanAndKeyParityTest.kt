package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptiveLibrarySnapshot
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Acceptance tests for B-10:
 * - Single plan builder shared between probe and admission (`AdaptivePlan.build`).
 * - Projection, actualEngine, and CandidateKey verification BEFORE stopping core A.
 * - Actual engine and non-BASE strategy propagated to monitor and both history records without BASE reconstruction.
 */
class AdaptivePlanAndKeyParityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun resetFlags() {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(false)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(false)
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
        AdaptiveRuntimeFeatures.setTcpWriteForTest(false)
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(false)
    }

    private fun vlessProfile(id: String = "v1", host: String = "vless.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "vless://11111111-1111-1111-1111-111111111111@$host:443?encryption=none&security=tls&type=tcp&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun hy2PlainProfile(id: String = "h1", host: String = "hy2.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "hysteria2://secret@$host:443?sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun hy2GeckoProfile(id: String = "hg1", host: String = "gecko.example.org", groupId: String = "g1"): VpnProfile {
        val uri = "hysteria2://secret@$host:443?obfs=gecko&obfs-password=longpassword123&sni=$host#$id"
        return SubscriptionParser.parse(uri).single().copy(id = id, subscriptionId = groupId)
    }

    private fun tunPolicy(settings: AppSettings): TunPolicy =
        TunPolicy.resolve(settings, ownUid = 42) { null }

    private fun buildDecision(
        profileA: VpnProfile,
        targetProfile: VpnProfile,
        strategy: StrategyId,
        candidateEngine: EngineKind,
        tokenKeyOverride: CandidateKey? = null,
        settings: AppSettings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            hy2ViaXray = true,
            selectedProfileId = profileA.id,
        ),
    ): Pair<AdaptiveDecision, AdaptivePreAdoptInput> {
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val policy = AdaptivePolicySnapshot.capture(settings)
        val recovery = RecoveryCoordinator { 2_000L }
        recovery.update(PhysicalLink("wifi-1", "WIFI", true))
        val ticket = recovery.peek()
        val candidateKey = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(targetProfile),
            strategyId = strategy,
            engineKind = candidateEngine,
        )
        val candidate = PlannedCandidate(
            key = candidateKey,
            profileId = targetProfile.id,
            groupId = group.id,
            outer = OuterTransport.TCP,
            endpointKey = targetProfile.address,
            credentialKey = "cred-${targetProfile.id}",
            ordinal = 0,
        )
        val token = AttemptToken(
            sessionEpoch = 1L,
            ownerEpoch = 1L,
            opId = 10L,
            registrationEpoch = 1L,
            linkEpoch = 1L,
            coordinatorIdentity = CoordinatorIdentity(recovery),
            ticketRevision = ticket.revision,
            bridgeGeneration = 1L,
            settingsDigest = policy.effectiveSettingsDigest,
            sourceFingerprint = AdaptiveHmac.profileFingerprint(profileA),
            selectedAtPlan = settings.selectedProfileId,
            candidateKey = tokenKeyOverride ?: candidateKey,
            requestId = 99L,
        )
        val decision = AdaptiveDecision(
            token = token,
            candidate = candidate,
            trialFinishedElapsedMs = 1_000L,
            rootProfileId = profileA.id,
            rootGroupId = group.id,
            activeProfileId = profileA.id,
            expectedPolicy = policy,
            expectedNetworkHandle = 100L,
            coordinator = recovery,
            ticket = ticket,
            acceptedCommandId = 10L,
            wasValidated = true,
        )
        val lib = AdaptiveLibrarySnapshot(
            subscriptions = listOf(group),
            profiles = listOf(profileA, targetProfile).distinctBy { it.id },
            settings = settings,
            stamp = "stamp-1",
        )
        val input = AdaptivePreAdoptInput(
            allProbeSlotsClean = true,
            pendingStopId = null,
            lastStartId = 10L,
            library = lib,
            recheckedLibraryStamp = "stamp-1",
            resolvedTunPolicy = tunPolicy(settings),
            tunMatchesCurrent = true,
            runtimeRunningWithSocks = true,
            liveLinkEligibility = AdaptiveLinkEligibility.Eligible(
                validated = true,
                reason = AdaptiveReason.NONE,
                networkHandle = 100L,
                pingNetworkType = PingNetworkType.WIFI,
                weakNetworkHint = false,
            ),
            nowElapsedMs = 2_000L,
            nowEpochSec = 1_790_000_000L,
            nativeHy2Allowed = false,
            hasPendingStart = false,
        )
        return decision to input
    }

    @Test
    fun probeAndAdmissionBuildIdenticalProjectionAndTypedConverterParams() = runBlocking {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)

        val profileA = vlessProfile(id = "A")
        val gecko = hy2GeckoProfile(id = "B")
        val plainHy2 = hy2PlainProfile(id = "C")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            hy2ViaXray = true,
            selectedProfileId = profileA.id,
        )
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val auth = SocksCredentials(port = 10808, username = "u", password = "p")

        // Verify StrategyProjector exposes typed Xray converter flags
        if (!BuildConfig.DEBUG) {
            assertTrue(StrategyProjector.project(gecko, StrategyId.GECKO_XRAY, settings = settings) is ProjectionResult.Rejected)
            assertTrue(StrategyProjector.project(plainHy2, StrategyId.HY2_NO_PARROT, settings = settings) is ProjectionResult.Rejected)
            return@runBlocking
        }
        val geckoProj = StrategyProjector.project(gecko, StrategyId.GECKO_XRAY, settings = settings) as ProjectionResult.Accepted
        assertTrue(geckoProj.allowGeckoInXray)
        assertFalse(geckoProj.disableChromeParrotInXray)

        val noParrotProj = StrategyProjector.project(plainHy2, StrategyId.HY2_NO_PARROT, settings = settings) as ProjectionResult.Accepted
        assertFalse(noParrotProj.allowGeckoInXray)
        assertTrue(noParrotProj.disableChromeParrotInXray)

        // Probe build vs Pre-adopt verifyPlanBeforeAdopt must produce identical engine, key, and Gecko/NoParrot params
        val (geckoDecision, geckoInput) = buildDecision(
            profileA = profileA,
            targetProfile = gecko,
            strategy = StrategyId.GECKO_XRAY,
            candidateEngine = EngineKind.XRAY_HY2,
            settings = settings,
        )
        val validGecko = geckoDecision.validateBeforeNetworkLock(geckoInput) as AdaptivePreAdoptResult.Valid
        val adoptGecko = geckoDecision.verifyPlanBeforeAdopt(validGecko, auth = auth) {
            CoreValidationResult(true, "ok")
        } as AdaptivePreAdoptPlanResult.Ready
        val probeGecko = AdaptivePlan.build(
            profile = gecko,
            settings = settings,
            auth = auth,
            strategy = StrategyId.GECKO_XRAY,
            group = group,
            nowEpochSec = validGecko.nowEpochSec,
            isolateControlTargets = true,
            requireAdaptiveRecovery = true,
            validate = { CoreValidationResult(true, "ok") },
        ) as AdaptivePlanResult.Ready

        assertEquals(probeGecko.engineKind, adoptGecko.plan.engineKind)
        assertEquals(probeGecko.candidateKey, adoptGecko.plan.candidateKey)
        assertEquals(probeGecko.config, adoptGecko.plan.config)
        val geckoMask = JSONObject(adoptGecko.plan.config)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask")
            .getJSONArray("udp").getJSONObject(0)
            .getJSONObject("settings")
        assertEquals(Hysteria2XrayConverter.GECKO_DEFAULT_PACKET_SIZE, geckoMask.getString("packetSize"))

        val (npDecision, npInput) = buildDecision(
            profileA = profileA,
            targetProfile = plainHy2,
            strategy = StrategyId.HY2_NO_PARROT,
            candidateEngine = EngineKind.XRAY_HY2,
            settings = settings,
        )
        val validNp = npDecision.validateBeforeNetworkLock(npInput) as AdaptivePreAdoptResult.Valid
        val adoptNp = npDecision.verifyPlanBeforeAdopt(validNp, auth = auth) {
            CoreValidationResult(true, "ok")
        } as AdaptivePreAdoptPlanResult.Ready
        val quicParams = JSONObject(adoptNp.plan.config)
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("finalmask")
            .getJSONObject("quicParams")
        assertTrue(quicParams.getBoolean("disableChromeParrot"))
    }

    @Test
    fun engineSubstitutionParameterMismatchAndKeySubstitutionRejectedBeforeStoppingA() = runBlocking {
        val profileA = vlessProfile(id = "A")
        val plainHy2 = hy2PlainProfile(id = "H")
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            hy2ViaXray = true,
            selectedProfileId = profileA.id,
        )

        // 1) Engine substitution: candidate expects XRAY_HY2, but Xray validation fails and planEngine falls back to NATIVE_HY2.
        val (engineDecision, engineInput) = buildDecision(
            profileA = profileA,
            targetProfile = plainHy2,
            strategy = StrategyId.BASE,
            candidateEngine = EngineKind.XRAY_HY2,
            settings = settings,
        )
        val validEngine = engineDecision.validateBeforeNetworkLock(engineInput) as AdaptivePreAdoptResult.Valid
        val engineRejected = engineDecision.verifyPlanBeforeAdopt(validEngine) {
            CoreValidationResult(false, "xray test failed")
        } as AdaptivePreAdoptPlanResult.Rejected
        assertEquals(AdaptiveSwitchRejection.ENGINE_MISMATCH, engineRejected.rejection)

        // 2) Key substitution: token.candidateKey != candidate.key rejected before stopping A.
        val forgedTokenKey = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(plainHy2),
            strategyId = StrategyId.TLS_RECORD_1,
            engineKind = EngineKind.XRAY_HY2,
        )
        val (keyDecision, keyInput) = buildDecision(
            profileA = profileA,
            targetProfile = plainHy2,
            strategy = StrategyId.BASE,
            candidateEngine = EngineKind.XRAY_HY2,
            tokenKeyOverride = forgedTokenKey,
            settings = settings,
        )
        val keyRejected = keyDecision.validateBeforeNetworkLock(keyInput) as AdaptivePreAdoptResult.Rejected
        assertEquals(AdaptiveSwitchRejection.KEY_MISMATCH, keyRejected.rejection)

        // 3) Parameter / expectedKey mismatch directly in AdaptivePlan.build
        val wrongEphemeralKey = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(profileA),
            strategyId = StrategyId.BASE,
            engineKind = EngineKind.XRAY,
            ephemeralAddressKey = "deadbeef",
        )
        val planRejected = AdaptivePlan.build(
            profile = profileA,
            settings = settings,
            auth = SocksCredentials(10808, "u", "p"),
            strategy = StrategyId.BASE,
            expectedKey = wrongEphemeralKey,
            validate = { CoreValidationResult(true, "ok") },
        ) as AdaptivePlanResult.Rejected
        assertEquals("candidate_key_mismatch", planRejected.reason)

        // 4) Parameter mismatch for HY2_NO_PARROT XH fallback rejected as ENGINE_MISMATCH before stopping A.
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        val (npDecision, npInput) = buildDecision(
            profileA = profileA,
            targetProfile = plainHy2,
            strategy = StrategyId.HY2_NO_PARROT,
            candidateEngine = EngineKind.XRAY_HY2,
            settings = settings,
        )
        if (!BuildConfig.DEBUG) {
            assertEquals(
                AdaptivePreAdoptResult.Rejected(AdaptiveSwitchRejection.STRATEGY_DISALLOWED),
                npDecision.validateBeforeNetworkLock(npInput),
            )
            return@runBlocking
        }
        val validNp = npDecision.validateBeforeNetworkLock(npInput) as AdaptivePreAdoptResult.Valid
        val npRejected = npDecision.verifyPlanBeforeAdopt(validNp) {
            CoreValidationResult(false, "xray rejected quicParams")
        } as AdaptivePreAdoptPlanResult.Rejected
        assertEquals(AdaptiveSwitchRejection.ENGINE_MISMATCH, npRejected.rejection)
    }

    @Test
    fun historySuccessAndDoubleFailureRecordActualNonBaseStrategyAndActualEngineWithoutBaseReconstruction() = runBlocking {
        val profile = hy2PlainProfile(id = "H1", host = "actual.example.org")
        val otherProfile = vlessProfile(id = "V2", host = "other.example.org")
        val settings = AppSettings(
            adaptiveRecovery = true,
            adaptiveRemember = true,
            adaptiveResetGeneration = 1L,
            hy2ViaXray = true,
        )

        // Actual engine override preserves NATIVE_HY2 even when settings.hy2ViaXray == true
        val nativeFallbackKey = AdaptiveRuntime.buildActiveCandidateKey(
            profile = profile,
            settings = settings,
            actualEngine = EngineKind.NATIVE_HY2,
        )
        assertEquals(EngineKind.NATIVE_HY2, nativeFallbackKey.engineKind)
        assertEquals(StrategyId.BASE, nativeFallbackKey.strategyId)

        // Non-BASE strategy key carried into monitor and both history paths
        val actualNonBaseKey = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(profile),
            strategyId = StrategyId.HY2_NO_PARROT,
            engineKind = EngineKind.XRAY_HY2,
        )
        val store = StrategyHistoryStore(
            noBackupDir = tempFolder.newFolder("b10_history"),
            keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 7 }),
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 1_000L },
        )
        val writerJob = Job()
        val writer = StrategyHistoryWriter(
            store = store,
            scope = CoroutineScope(coroutineContext + writerJob),
            readLatestResetGeneration = { 1L },
            readRememberEnabled = { true },
        )
        val linkSnapshot = AdaptiveLinkSnapshot(
            registrationEpoch = 1L,
            linkEpoch = 1L,
            networkHandle = 55L,
            capabilities = AdaptiveCapabilitiesSnapshot(
                hasInternet = true,
                notVpn = true,
                notSuspended = true,
                hasVpnTransport = false,
                validated = true,
                captivePortal = false,
                notMetered = true,
                transport = AdaptiveTransport.WIFI,
            ),
            linkProperties = AdaptiveLinkPropertiesSnapshot(
                interfaceName = "wlan0",
                addresses = setOf("192.0.2.2"),
                dnsServers = setOf("8.8.8.8"),
                privateDnsActive = false,
                privateDnsServerName = null,
                hasDefaultIpv4Route = true,
                hasDefaultIpv6Route = false,
                mtu = 1500,
            ),
        )
        val carrier = object : CarrierHintSource {
            override fun resolveSingleSimOperator(): String? = null
        }

        // Mismatched fingerprint key must be rejected for success
        assertFalse(
            AdaptiveHistoryDispatch.dispatchConfirmedSuccess(
                activeProfile = otherProfile,
                activeKey = actualNonBaseKey,
                liveSettings = settings,
                linkSnapshot = linkSnapshot,
                carrierSource = carrier,
                latencyMs = 80L,
                expectedResetGeneration = 1L,
                isAuthorized = { true },
                writer = writer,
            ),
        )

        // Confirmed success writes actual HY2_NO_PARROT + XRAY_HY2 (NOT BASE)
        assertTrue(
            AdaptiveHistoryDispatch.dispatchConfirmedSuccess(
                activeProfile = profile,
                activeKey = actualNonBaseKey,
                liveSettings = settings,
                linkSnapshot = linkSnapshot,
                carrierSource = carrier,
                latencyMs = 80L,
                expectedResetGeneration = 1L,
                isAuthorized = { true },
                writer = writer,
            ),
        )
        repeat(40) {
            if (store.readRawEntriesForTest().isNotEmpty()) return@repeat
            delay(10)
        }
        val afterSuccess = store.readRawEntriesForTest()
        assertEquals(1, afterSuccess.size)
        assertEquals(StrategyId.HY2_NO_PARROT, afterSuccess.single().strategy)
        assertEquals(EngineKind.XRAY_HY2, afterSuccess.single().engine)
        assertEquals(0, afterSuccess.single().recentFailures)

        // Confirmed double failure updates the exact same HY2_NO_PARROT + XRAY_HY2 entry
        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = profile.id,
            rootGroupId = profile.subscriptionId,
            activeProfileId = profile.id,
            activeKey = actualNonBaseKey,
            settings = settings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
        )
        assertTrue(
            AdaptiveHistoryDispatch.dispatchConfirmedDoubleFailure(
                adaptiveSession = session,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                activeProfile = profile,
                activeKey = actualNonBaseKey,
                linkSnapshot = linkSnapshot,
                carrierSource = carrier,
                readLiveSettings = { settings },
                isCommandCurrent = { true },
                writer = writer,
            ),
        )
        repeat(40) {
            if (store.readRawEntriesForTest().singleOrNull()?.recentFailures == 1) return@repeat
            delay(10)
        }
        val afterFailure = store.readRawEntriesForTest()
        assertEquals(1, afterFailure.size)
        assertEquals(StrategyId.HY2_NO_PARROT, afterFailure.single().strategy)
        assertEquals(EngineKind.XRAY_HY2, afterFailure.single().engine)
        assertEquals(1, afterFailure.single().recentFailures)

        writerJob.cancel()
    }
}
