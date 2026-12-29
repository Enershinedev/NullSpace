package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.Hysteria2XrayConverter
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
import com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION
import com.mirage.vpn.data.AdaptiveFeatures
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
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.TunPolicy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-13 acceptance tests for E5 (`GECKO_XRAY`) and E5b (`HY2_NO_PARROT`):
 * - Engine is resolved per strategy (never inherits BASE `preferredEngine` blindly).
 * - `GECKO_XRAY` requires `allowGeckoInXray=true` and `EngineKind.XRAY_HY2`.
 * - `HY2_NO_PARROT` requires matching `disableChromeParrot` (`quicParams` for XH, `quic` for native)
 *   and never silently falls back from XH to native.
 * - Native non-BASE stays closed unless explicitly admitted by separate gate `automaticNativeNonBaseEnabled`.
 * - Single active profile on live path allows eligible non-BASE projections while strictly excluding
 *   the active profile's BASE (and active key) without bypassing current-ID exclusion.
 * - D8 parity across planner, probe plan, and pre-adopt plan for every admissible E5/E5b projection.
 */
class AdaptiveE5ProjectionsTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(false)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(false)
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(null)
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(null)
    }

    private fun group(id: String = "g1") = SubscriptionGroup(id = id, name = "Main")

    private fun hy2Plain(id: String = "h1", host: String = "plain.example.org"): VpnProfile =
        SubscriptionParser.parse("hysteria2://secret-auth@$host:443?sni=$host#$id")
            .single()
            .copy(id = id, subscriptionId = "g1")

    private fun hy2Salamander(id: String = "hs1", host: String = "sal.example.org"): VpnProfile =
        SubscriptionParser.parse("hysteria2://secret-auth@$host:443?sni=$host&obfs=salamander&obfs-password=salpass123#$id")
            .single()
            .copy(id = id, subscriptionId = "g1")

    private fun hy2Gecko(id: String = "hg1", host: String = "gecko.example.org"): VpnProfile =
        SubscriptionParser.parse("hysteria2://secret-auth@$host:443?sni=$host&obfs=gecko&obfs-password=geckopass123#$id")
            .single()
            .copy(id = id, subscriptionId = "g1")

    private fun hy2HoppingGecko(id: String = "hgh1", host: String = "hopgecko.example.org"): VpnProfile =
        SubscriptionParser.parse("hysteria2://secret-auth@$host:443?sni=$host&mport=8443&obfs=gecko&obfs-password=geckopass123#$id")
            .single()
            .copy(id = id, subscriptionId = "g1")

    private fun hy2PinnedGecko(id: String = "hgp1", host: String = "pingecko.example.org"): VpnProfile {
        val pin = "ab".repeat(32)
        return SubscriptionParser.parse("hysteria2://secret-auth@$host:443?sni=$host&pinSHA256=$pin&obfs=gecko&obfs-password=geckopass123#$id")
            .single()
            .copy(id = id, subscriptionId = "g1")
    }

    private fun settingsFor(
        selectedProfileId: String,
        hy2ViaXray: Boolean,
        autoFailover: Boolean = true,
        nativeConsent: Boolean = false,
    ): AppSettings = AppSettings(
        adaptiveRecovery = true,
        autoFailoverEnabled = autoFailover,
        hy2ViaXray = hy2ViaXray,
        selectedProfileId = selectedProfileId,
        adaptiveConsentVersion = if (nativeConsent) ADAPTIVE_CONSENT_SCHEMA_VERSION else 0,
        adaptiveAutoNativeHy2Consent = nativeConsent,
    )

    private fun tunPolicy(settings: AppSettings): TunPolicy =
        TunPolicy.resolve(settings, ownUid = 42) { null }

    private fun buildDecision(
        activeProfile: VpnProfile,
        targetProfile: VpnProfile,
        strategy: StrategyId,
        engine: EngineKind,
        settings: AppSettings,
        nativeHy2Allowed: Boolean,
    ): Pair<AdaptiveDecision, AdaptivePreAdoptInput> {
        val g = group()
        val policy = AdaptivePolicySnapshot.capture(settings)
        val recovery = RecoveryCoordinator { 2_000L }
        recovery.update(PhysicalLink("wifi-1", "WIFI", true))
        val ticket = recovery.peek()
        val key = CandidateKey(
            fingerprint = AdaptiveHmac.profileFingerprint(targetProfile),
            strategyId = strategy,
            engineKind = engine,
        )
        val candidate = PlannedCandidate(
            key = key,
            profileId = targetProfile.id,
            groupId = g.id,
            outer = OuterTransport.QUIC_UDP,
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
            sourceFingerprint = AdaptiveHmac.profileFingerprint(activeProfile),
            selectedAtPlan = settings.selectedProfileId,
            candidateKey = key,
            requestId = 77L,
        )
        val decision = AdaptiveDecision(
            token = token,
            candidate = candidate,
            trialFinishedElapsedMs = 1_000L,
            rootProfileId = activeProfile.id,
            rootGroupId = g.id,
            activeProfileId = activeProfile.id,
            expectedPolicy = policy,
            expectedNetworkHandle = 100L,
            coordinator = recovery,
            ticket = ticket,
            acceptedCommandId = 10L,
            wasValidated = true,
        )
        val lib = AdaptiveLibrarySnapshot(
            subscriptions = listOf(g),
            profiles = listOf(activeProfile, targetProfile).distinctBy { it.id },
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
            nativeHy2Allowed = nativeHy2Allowed,
            hasPendingStart = false,
        )
        return decision to input
    }

    @Test
    fun geckoXrayResolvesXrayHy2EngineAcrossPlannerAndPlanWhileRejectingNativeOnlyAndHy2ViaXrayFalse() = runBlocking {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)
        assertFalse(AdaptiveFeatures.automaticNativeNonBaseEnabled)

        val gecko = hy2Gecko()
        val hoppingGecko = hy2HoppingGecko()
        val pinnedGecko = hy2PinnedGecko()
        val viaXray = settingsFor(gecko.id, hy2ViaXray = true, nativeConsent = false)
        val viaNative = settingsFor(gecko.id, hy2ViaXray = false, nativeConsent = true)
        val auth = SocksCredentials.generate(24601)

        // Base preferredEngine for Gecko is NATIVE_HY2, but GECKO_XRAY resolves to XRAY_HY2 when hy2ViaXray=true.
        val inspXray = ProfileCapabilities.inspect(gecko, viaXray)
        assertEquals(EngineKind.NATIVE_HY2, inspXray.preferredEngine)
        if (!BuildConfig.DEBUG) {
            assertEquals(setOf(StrategyId.BASE), inspXray.allowedStrategies)
            assertTrue(AdaptivePlan.build(gecko, viaXray, auth, StrategyId.GECKO_XRAY) { error("Unexpected validation") } is AdaptivePlanResult.Rejected)
            return@runBlocking
        }
        assertTrue(StrategyId.GECKO_XRAY in inspXray.allowedStrategies)
        assertEquals(
            EngineKind.XRAY_HY2,
            ProfileCapabilities.resolveEngineForStrategy(gecko, StrategyId.GECKO_XRAY, viaXray, EngineKind.NATIVE_HY2),
        )
        assertFalse(CandidateProbePool.shouldRouteDirectlyToNativeHy2(gecko, viaXray, StrategyId.GECKO_XRAY))
        assertTrue(CandidateProbePool.shouldRouteDirectlyToNativeHy2(gecko, viaXray, StrategyId.BASE))

        // When hy2ViaXray=false, GECKO_XRAY is disallowed everywhere.
        val inspNative = ProfileCapabilities.inspect(gecko, viaNative)
        assertFalse(StrategyId.GECKO_XRAY in inspNative.allowedStrategies)
        assertNull(ProfileCapabilities.resolveEngineForStrategy(gecko, StrategyId.GECKO_XRAY, viaNative, EngineKind.NATIVE_HY2))
        assertTrue(StrategyProjector.project(gecko, StrategyId.GECKO_XRAY, settings = viaNative) is ProjectionResult.Rejected)

        // Native-only incompatible Gecko variants (hopping, pinSHA256) remain rejected for GECKO_XRAY.
        for (ineligible in listOf(hoppingGecko, pinnedGecko)) {
            assertFalse(StrategyId.GECKO_XRAY in ProfileCapabilities.inspect(ineligible, viaXray).allowedStrategies)
            assertTrue(StrategyProjector.project(ineligible, StrategyId.GECKO_XRAY, settings = viaXray) is ProjectionResult.Rejected)
        }

        // No silent engine substitution when Xray validation fails for GECKO_XRAY.
        val failedXray = AdaptivePlan.build(
            profile = gecko,
            settings = viaXray,
            auth = auth,
            strategy = StrategyId.GECKO_XRAY,
            requireAdaptiveRecovery = true,
        ) { CoreValidationResult(false, "xray rejected gecko") } as AdaptivePlanResult.Rejected
        assertEquals("gecko_xray_fallback_rejected", failedXray.reason)
    }

    @Test
    fun nativeNonBaseRequiresSeparateGateAcrossPlannerPlanHelperAndDecision() = runBlocking {
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(true)
        // Separate native non-BASE gate stays false by default!
        assertFalse(AdaptiveRuntimeFeatures.automaticNativeNonBaseEnabled)

        val plain = hy2Plain("h_active")
        val backup = hy2Salamander("h_backup")
        val nativeSettings = settingsFor(plain.id, hy2ViaXray = false, nativeConsent = true)
        val policyWithoutNonBase = AdaptiveEffectivePolicy.resolve(
            settings = nativeSettings,
            nativeHy2GateEnabled = true,
            nativeNonBaseGateEnabled = false,
        )
        assertEquals(BuildConfig.DEBUG, policyWithoutNonBase.isEngineAllowedForStrategy(EngineKind.NATIVE_HY2, StrategyId.BASE))
        assertFalse(policyWithoutNonBase.isEngineAllowedForStrategy(EngineKind.NATIVE_HY2, StrategyId.HY2_NO_PARROT))

        // 1) Planner emits native BASE for backup, NEVER native HY2_NO_PARROT without separate gate.
        val wave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(plain, backup),
                groups = listOf(group()),
                settings = nativeSettings,
                rootProfileId = plain.id,
                rootGroupId = "g1",
                activeProfileId = plain.id,
                pingContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = false, nowMs = 10_000L),
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 2,
                effectivePolicy = policyWithoutNonBase,
            ),
            SearchLedger(),
        )
        if (!BuildConfig.DEBUG) {
            assertTrue("Release must not emit native Hy2 candidates", wave.candidates.isEmpty())
            assertFalse(wave.anyEligibleInScope)
            return@runBlocking
        }
        assertEquals(1, wave.candidates.size)
        assertEquals(backup.id, wave.candidates.single().profileId)
        assertEquals(StrategyId.BASE, wave.candidates.single().key.strategyId)
        assertEquals(EngineKind.NATIVE_HY2, wave.candidates.single().key.engineKind)

        // 2) AdaptivePlan.build rejects native HY2_NO_PARROT when requireAdaptiveRecovery=true without separate gate.
        val planRejected = AdaptivePlan.build(
            profile = plain,
            settings = nativeSettings,
            auth = SocksCredentials.generate(24602),
            strategy = StrategyId.HY2_NO_PARROT,
            effectivePolicy = policyWithoutNonBase,
            requireAdaptiveRecovery = true,
        ) { error("Native path must not invoke Xray validator") } as AdaptivePlanResult.Rejected
        assertEquals("native_non_base_disabled", planRejected.reason)

        // 3) AdaptiveNativeTrialPlanHelper rejects native HY2_NO_PARROT without separate gate.
        val nativeNoParrotCandidate = PlannedCandidate(
            key = CandidateKey(AdaptiveHmac.profileFingerprint(plain), StrategyId.HY2_NO_PARROT, EngineKind.NATIVE_HY2),
            profileId = plain.id,
            groupId = "g1",
            outer = OuterTransport.QUIC_UDP,
            endpointKey = plain.address,
            credentialKey = "cred-h",
            ordinal = 0,
        )
        val helperRejected = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
            candidate = nativeNoParrotCandidate,
            profile = plain,
            group = group(),
            settings = nativeSettings,
            effectivePolicy = policyWithoutNonBase,
            verifiedNeedsNativeFingerprints = emptySet(),
        ) as NativeTrialPlanResult.Rejected
        assertEquals(AdaptiveOutcome.REJECTED, helperRejected.outcome)
        assertEquals("native_non_base_disabled", helperRejected.reason)

        // 4) AdaptiveDecision rejects native HY2_NO_PARROT without separate gate.
        val (decision, preInput) = buildDecision(
            activeProfile = plain,
            targetProfile = plain,
            strategy = StrategyId.HY2_NO_PARROT,
            engine = EngineKind.NATIVE_HY2,
            settings = nativeSettings,
            nativeHy2Allowed = true,
        )
        val preRejected = decision.validateBeforeNetworkLock(preInput) as AdaptivePreAdoptResult.Rejected
        assertEquals(AdaptiveSwitchRejection.NATIVE_HY2_DISABLED, preRejected.rejection)

        // 5) With explicit separate gate enabled, native HY2_NO_PARROT is admitted and sets quic.disableChromeParrot=true.
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(true)
        val policyWithNonBase = AdaptiveEffectivePolicy.resolve(
            settings = nativeSettings,
            nativeHy2GateEnabled = true,
            nativeNonBaseGateEnabled = true,
        )
        assertTrue(policyWithNonBase.isEngineAllowedForStrategy(EngineKind.NATIVE_HY2, StrategyId.HY2_NO_PARROT))
        val helperReady = AdaptiveNativeTrialPlanHelper.prepareNativeTrial(
            candidate = nativeNoParrotCandidate,
            profile = plain,
            group = group(),
            settings = nativeSettings,
            effectivePolicy = policyWithNonBase,
            verifiedNeedsNativeFingerprints = emptySet(),
        ) as NativeTrialPlanResult.Ready
        assertTrue(JSONObject(helperReady.rawConfigJson).getJSONObject("quic").getBoolean("disableChromeParrot"))
    }

    @Test
    fun singleActiveProfileNeverBypassesCurrentIdExclusionOnLivePathAndPlansByStrategyInHeld() {
        val g = group()
        val gecko = hy2Gecko("solo_gecko")
        val plain = hy2Plain("solo_plain")
        val pingXray = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = 10_000L)
        val pingNative = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = false, nowMs = 10_000L)

        // 1) Live path (!isHeld): single active profile MUST remain excluded even when E5/E5b are enabled.
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(true)

        val geckoXraySettings = settingsFor(gecko.id, hy2ViaXray = true, autoFailover = false, nativeConsent = false)
        val plainXraySettings = settingsFor(plain.id, hy2ViaXray = true, autoFailover = false, nativeConsent = false)
        val plainNativeSettings = settingsFor(plain.id, hy2ViaXray = false, autoFailover = false, nativeConsent = true)

        for ((profile, s, ping) in listOf(
            Triple(gecko, geckoXraySettings, pingXray),
            Triple(plain, plainXraySettings, pingXray),
            Triple(plain, plainNativeSettings, pingNative),
        )) {
            val liveWave = CandidatePlanner.nextWave(
                PlannerInput(
                    profiles = listOf(profile),
                    groups = listOf(g),
                    settings = s,
                    rootProfileId = profile.id,
                    rootGroupId = g.id,
                    activeProfileId = profile.id,
                    pingContext = ping,
                    nowEpochSec = 100L,
                    nowElapsedMs = 1_000L,
                    isHeld = false,
                ),
                SearchLedger(),
            )
            assertTrue("Live path must not bypass activeProfileId exclusion for ${profile.id}", liveWave.candidates.isEmpty())
            assertFalse(liveWave.anyEligibleInScope)
        }

        // 2) HELD path (isHeld=true) with single active Gecko profile (hy2ViaXray=true, autoNativeHy2=false):
        // BASE is NATIVE_HY2 (disallowed), so GECKO_XRAY resolves to XRAY_HY2 without native permission!
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(false)
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(false)
        val heldGeckoWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(gecko),
                groups = listOf(g),
                settings = geckoXraySettings,
                rootProfileId = gecko.id,
                rootGroupId = g.id,
                activeProfileId = gecko.id,
                pingContext = pingXray,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                isHeld = true,
            ),
            SearchLedger(),
        )
        if (!BuildConfig.DEBUG) {
            assertTrue("Release must not emit experimental GECKO_XRAY or native Hy2", heldGeckoWave.candidates.isEmpty())
            assertFalse(heldGeckoWave.anyEligibleInScope)
            return
        }
        assertEquals(1, heldGeckoWave.candidates.size)
        val geckoCand = heldGeckoWave.candidates.single()
        assertEquals(gecko.id, geckoCand.profileId)
        assertEquals(StrategyId.GECKO_XRAY, geckoCand.key.strategyId)
        assertEquals(EngineKind.XRAY_HY2, geckoCand.key.engineKind)

        // 3) HELD path with single active plain Hy2 profile (hy2ViaXray=false, autoNativeHy2=true):
        // without separate native non-BASE gate, after BASE is attempted, HY2_NO_PARROT is NOT emitted.
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(false)
        val baseNativeKey = CandidateKey(AdaptiveHmac.profileFingerprint(plain), StrategyId.BASE, EngineKind.NATIVE_HY2)
        val ledgerAfterBase = SearchLedger().recordProbeLaunch(baseNativeKey, 500L)
        val heldNativeBlocked = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(plain),
                groups = listOf(g),
                settings = plainNativeSettings,
                rootProfileId = plain.id,
                rootGroupId = g.id,
                activeProfileId = plain.id,
                pingContext = pingNative,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                isHeld = true,
            ),
            ledgerAfterBase,
        )
        assertTrue(heldNativeBlocked.candidates.isEmpty())

        // With explicit separate native non-BASE gate, HELD emits HY2_NO_PARROT on NATIVE_HY2 after BASE.
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(true)
        val heldNativeAllowed = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(plain),
                groups = listOf(g),
                settings = plainNativeSettings,
                rootProfileId = plain.id,
                rootGroupId = g.id,
                activeProfileId = plain.id,
                pingContext = pingNative,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                isHeld = true,
            ),
            ledgerAfterBase,
        )
        assertEquals(1, heldNativeAllowed.candidates.size)
        assertEquals(StrategyId.HY2_NO_PARROT, heldNativeAllowed.candidates.single().key.strategyId)
        assertEquals(EngineKind.NATIVE_HY2, heldNativeAllowed.candidates.single().key.engineKind)
    }

    @Test
    fun d8ParityForEveryAdmissibleE5AndE5bProjection() = runBlocking {
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(true)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeHy2ForTest(true)
        AdaptiveRuntimeFeatures.setAutomaticNativeNonBaseForTest(true)

        val g = group()
        val auth = SocksCredentials.generate(24603)

        data class ProjectionCase(
            val label: String,
            val activeProfile: VpnProfile,
            val targetProfile: VpnProfile,
            val strategy: StrategyId,
            val settings: AppSettings,
            val expectedEngine: EngineKind,
            val nativeHy2Allowed: Boolean,
        )

        val active = hy2Plain("d8_active", "active.example.org")
        val gecko = hy2Gecko("d8_gecko", "gecko.example.org")
        val sal = hy2Salamander("d8_sal", "sal.example.org")
        val plain = hy2Plain("d8_plain", "plain2.example.org")

        val cases = listOf(
            ProjectionCase(
                label = "E5 GECKO_XRAY (hy2ViaXray=true)",
                activeProfile = active,
                targetProfile = gecko,
                strategy = StrategyId.GECKO_XRAY,
                settings = settingsFor(active.id, hy2ViaXray = true, autoFailover = true, nativeConsent = false),
                expectedEngine = EngineKind.XRAY_HY2,
                nativeHy2Allowed = false,
            ),
            ProjectionCase(
                label = "E5b HY2_NO_PARROT XH (hy2ViaXray=true)",
                activeProfile = active,
                targetProfile = sal,
                strategy = StrategyId.HY2_NO_PARROT,
                settings = settingsFor(active.id, hy2ViaXray = true, autoFailover = true, nativeConsent = false),
                expectedEngine = EngineKind.XRAY_HY2,
                nativeHy2Allowed = false,
            ),
            ProjectionCase(
                label = "E5b HY2_NO_PARROT Native (hy2ViaXray=false + separate gate)",
                activeProfile = active,
                targetProfile = plain,
                strategy = StrategyId.HY2_NO_PARROT,
                settings = settingsFor(active.id, hy2ViaXray = false, autoFailover = true, nativeConsent = true),
                expectedEngine = EngineKind.NATIVE_HY2,
                nativeHy2Allowed = true,
            ),
        )

        for (c in cases) {
            val originalJson = c.targetProfile.configJson

            // Mark target BASE as already attempted so planner advances to the non-BASE projection on live path.
            val baseEngine = if (c.expectedEngine == EngineKind.NATIVE_HY2 || c.strategy == StrategyId.GECKO_XRAY) {
                EngineKind.NATIVE_HY2
            } else {
                EngineKind.XRAY_HY2
            }
            val ledger = SearchLedger().recordProbeLaunch(
                CandidateKey(AdaptiveHmac.profileFingerprint(c.targetProfile), StrategyId.BASE, baseEngine),
                500L,
            )

            // 1) Planner produces exact strategy + engine key on live path without touching activeProfile.
            val wave = CandidatePlanner.nextWave(
                PlannerInput(
                    profiles = listOf(c.activeProfile, c.targetProfile),
                    groups = listOf(g),
                    settings = c.settings,
                    rootProfileId = c.activeProfile.id,
                    rootGroupId = g.id,
                    activeProfileId = c.activeProfile.id,
                    pingContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = c.settings.hy2ViaXray, nowMs = 10_000L),
                    nowEpochSec = 1_790_000_000L,
                    nowElapsedMs = 1_000L,
                    isHeld = false,
                ),
                ledger,
            )
            if (!BuildConfig.DEBUG) {
                assertTrue(
                    "Release must never emit experimental ${c.strategy}",
                    wave.candidates.none { it.key.strategyId == c.strategy },
                )
                continue
            }
            val planned = wave.candidates.singleOrNull { it.key.strategyId == c.strategy && it.profileId == c.targetProfile.id }
                ?: error("${c.label}: planner did not emit ${c.strategy} for ${c.targetProfile.id}, got ${wave.candidates}")
            assertEquals("${c.label}: planner engine", c.expectedEngine, planned.key.engineKind)

            // 2) Probe build vs pre-adopt verifyPlanBeforeAdopt produce identical engine, key, and config.
            val probePlan = AdaptivePlan.build(
                profile = c.targetProfile,
                settings = c.settings,
                auth = auth,
                strategy = c.strategy,
                group = g,
                nowEpochSec = 1_790_000_000L,
                isolateControlTargets = true,
                requireAdaptiveRecovery = true,
                validate = {
                    if (c.expectedEngine == EngineKind.NATIVE_HY2) error("${c.label}: native must not validate in Xray")
                    CoreValidationResult(true, "ok")
                },
            ) as AdaptivePlanResult.Ready

            val (decision, preInput) = buildDecision(
                activeProfile = c.activeProfile,
                targetProfile = c.targetProfile,
                strategy = c.strategy,
                engine = planned.key.engineKind,
                settings = c.settings,
                nativeHy2Allowed = c.nativeHy2Allowed,
            )
            val validPre = decision.validateBeforeNetworkLock(preInput) as AdaptivePreAdoptResult.Valid
            val adoptPlan = decision.verifyPlanBeforeAdopt(validPre, auth = auth) {
                if (c.expectedEngine == EngineKind.NATIVE_HY2) error("${c.label}: native adopt must not validate in Xray")
                CoreValidationResult(true, "ok")
            } as AdaptivePreAdoptPlanResult.Ready

            assertEquals("${c.label}: key parity", planned.key, probePlan.candidateKey)
            assertEquals("${c.label}: adopt key parity", probePlan.candidateKey, adoptPlan.plan.candidateKey)
            assertEquals("${c.label}: engine parity", c.expectedEngine, adoptPlan.plan.engineKind)
            assertEquals("${c.label}: config parity", probePlan.config, adoptPlan.plan.config)
            assertEquals("${c.label}: source profile immutable", originalJson, c.targetProfile.configJson)

            // 3) Verify exact projection payload invariants.
            when (c.strategy) {
                StrategyId.GECKO_XRAY -> {
                    val mask = JSONObject(adoptPlan.plan.config)
                        .getJSONArray("outbounds").getJSONObject(0)
                        .getJSONObject("streamSettings").getJSONObject("finalmask")
                        .getJSONArray("udp").getJSONObject(0)
                        .getJSONObject("settings")
                    assertEquals(Hysteria2XrayConverter.GECKO_DEFAULT_PACKET_SIZE, mask.getString("packetSize"))
                }
                StrategyId.HY2_NO_PARROT -> {
                    if (c.expectedEngine == EngineKind.XRAY_HY2) {
                        val qp = JSONObject(adoptPlan.plan.config)
                            .getJSONArray("outbounds").getJSONObject(0)
                            .getJSONObject("streamSettings").getJSONObject("finalmask")
                            .getJSONObject("quicParams")
                        assertTrue(qp.getBoolean("disableChromeParrot"))
                    } else {
                        assertTrue(JSONObject(adoptPlan.plan.config).getJSONObject("quic").getBoolean("disableChromeParrot"))
                    }
                }
                else -> error("Unexpected strategy ${c.strategy}")
            }
        }
    }
}
