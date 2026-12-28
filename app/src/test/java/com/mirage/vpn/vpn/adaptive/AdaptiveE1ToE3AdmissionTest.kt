package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.CoreValidationResult
import com.mirage.vpn.core.adaptive.AdaptivePlan
import com.mirage.vpn.core.adaptive.AdaptivePlanResult
import com.mirage.vpn.core.adaptive.ProfileCapabilities
import com.mirage.vpn.core.adaptive.ProjectionResult
import com.mirage.vpn.core.adaptive.StrategyProjector
import com.mirage.vpn.core.adaptive.TlsFragmentProjection
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.withExperimentsConsent
import com.mirage.vpn.parser.ShareLinkParsers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-12 acceptance unit tests for limited E1–E3 admission:
 * - Only TLS_RECORD_1, TCP_WRITE_1, and TLS_FP_FIREFOX are in debugFieldExperimentalStrategies.
 * - Requires DEBUG build + adaptiveRecovery + versioned experiments consent.
 * - Rejects REALITY, explicit fingerprint for Firefox, and incompatible transports.
 * - Never mixes strategies.
 * - Produces equal probe and admit plans on eligible inputs.
 */
class AdaptiveE1ToE3AdmissionTest {

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)
        AdaptiveRuntimeFeatures.setTcpWriteForTest(false)
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(false)
        AdaptiveRuntimeFeatures.setAllowEndpointDnsForTest(false)
        AdaptiveRuntimeFeatures.setGeckoXrayForTest(false)
        AdaptiveRuntimeFeatures.setHy2NoParrotForTest(false)
    }

    private fun parse(uri: String) =
        requireNotNull(ShareLinkParsers.parseUri(uri, 0)) { "Failed to parse URI: $uri" }

    private fun debugConsentedSettings(): AppSettings =
        AppSettings(adaptiveRecovery = true).withExperimentsConsent(true)

    @Test
    fun debugFieldAllowlistIsStrictlyE1ToE3AndRequiresConsent() {
        assertEquals(
            setOf(StrategyId.TLS_RECORD_1, StrategyId.TCP_WRITE_1, StrategyId.TLS_FP_FIREFOX),
            AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies,
        )
        assertTrue(AdaptiveFeatures.approvedExperiments.isEmpty())
        assertFalse(AdaptiveFeatures.showExperimentsSetting)
        assertEquals(1, AdaptiveFeatures.maxProbeSlots)
        assertFalse(AdaptiveFeatures.automaticNativeHy2Enabled)

        val consented = debugConsentedSettings()
        val noRecovery = AppSettings(adaptiveRecovery = false).withExperimentsConsent(true)
        val legacyOnly = AppSettings(adaptiveRecovery = true, adaptiveExperiments = true)

        for (strategy in StrategyId.entries) {
            val isE1ToE3 = strategy in AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies
            val isBase = strategy == StrategyId.BASE

            val policyDebug = AdaptiveEffectivePolicy.resolve(consented, isDebugBuild = true)
            val policyRelease = AdaptiveEffectivePolicy.resolve(consented, isDebugBuild = false)
            val policyNoRecovery = AdaptiveEffectivePolicy.resolve(noRecovery, isDebugBuild = true)
            val policyLegacy = AdaptiveEffectivePolicy.resolve(legacyOnly, isDebugBuild = true)

            assertEquals(
                "debug+consent isStrategyAllowedForBuild($strategy)",
                isBase || isE1ToE3,
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(true, strategy, consented, emptySet()),
            )
            assertEquals(
                "debug+consent policy.isStrategyAllowed($strategy)",
                isBase || isE1ToE3,
                policyDebug.isStrategyAllowed(strategy, isDebugBuild = true, labOverrides = emptySet()),
            )
            assertEquals(
                "release isStrategyAllowedForBuild($strategy)",
                isBase,
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(false, strategy, consented, emptySet()),
            )
            assertEquals(
                "release policy.isStrategyAllowed($strategy)",
                isBase,
                policyRelease.isStrategyAllowed(strategy, isDebugBuild = false, labOverrides = emptySet()),
            )
            assertEquals(
                "noRecovery isStrategyAllowedForBuild($strategy)",
                isBase,
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(true, strategy, noRecovery, emptySet()),
            )
            assertEquals(
                "noRecovery policy.isStrategyAllowed($strategy)",
                isBase,
                policyNoRecovery.isStrategyAllowed(strategy, isDebugBuild = true, labOverrides = emptySet()),
            )
            assertEquals(
                "legacyOnly isStrategyAllowedForBuild($strategy)",
                isBase,
                AdaptiveRuntimeFeatures.isStrategyAllowedForBuild(true, strategy, legacyOnly, emptySet()),
            )
            assertEquals(
                "legacyOnly policy.isStrategyAllowed($strategy)",
                isBase,
                policyLegacy.isStrategyAllowed(strategy, isDebugBuild = true, labOverrides = emptySet()),
            )
        }
    }

    @Test
    fun labFlagsStayIsolatedPerStrategy() {
        AdaptiveRuntimeFeatures.setTlsRecordForTest(true)
        assertEquals(if (BuildConfig.DEBUG) setOf(StrategyId.TLS_RECORD_1) else emptySet(), AdaptiveRuntimeFeatures.activeExperimentalStrategies)
        AdaptiveRuntimeFeatures.setTlsRecordForTest(false)

        AdaptiveRuntimeFeatures.setTcpWriteForTest(true)
        assertEquals(if (BuildConfig.DEBUG) setOf(StrategyId.TCP_WRITE_1) else emptySet(), AdaptiveRuntimeFeatures.activeExperimentalStrategies)
        AdaptiveRuntimeFeatures.setTcpWriteForTest(false)

        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(true)
        assertEquals(if (BuildConfig.DEBUG) setOf(StrategyId.TLS_FP_FIREFOX) else emptySet(), AdaptiveRuntimeFeatures.activeExperimentalStrategies)
        AdaptiveRuntimeFeatures.setTlsFpFirefoxForTest(false)
    }

    @Test
    fun rejectsRealityExplicitFingerprintAndIncompatibleTransports() {
        val settings = debugConsentedSettings()
        val reality = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=reality&sni=example.org&pbk=pubk&sid=1234&type=tcp#r",
        )
        val explicitFp = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&fp=chrome&type=tcp#fp",
        )
        val ws = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=ws&path=/ws#ws",
        )
        val grpc = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=grpc&serviceName=svc#grpc",
        )
        val httpHeader = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=tcp&headerType=http&host=cdn.example.com#hdr",
        )
        val visionFlow = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=tcp&flow=xtls-rprx-vision#flow",
        )
        val alpn = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=tcp&alpn=h2,http/1.1#alpn",
        )
        val hy2 = parse("hy2://secret-auth@hy2.example.com:443?sni=hy2.example.com#hy2")
        val ss = parse("ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@ss.example.com:8388#ss")

        val allRejectedForE1ToE3 = listOf(reality, ws, grpc, httpHeader, visionFlow, alpn, hy2, ss)
        for (profile in allRejectedForE1ToE3) {
            val inspection = ProfileCapabilities.inspect(profile, settings)
            for (strategy in AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies) {
                assertFalse(
                    "Strategy $strategy must be disallowed for ${profile.name}",
                    strategy in inspection.allowedStrategies,
                )
                assertTrue(
                    "Strategy $strategy must be rejected by StrategyProjector for ${profile.name}",
                    StrategyProjector.project(profile, strategy, settings = settings) is ProjectionResult.Rejected,
                )
            }
        }

        // Explicit fingerprint must be rejected for TLS_FP_FIREFOX.
        val fpInspection = ProfileCapabilities.inspect(explicitFp, settings)
        assertFalse(StrategyId.TLS_FP_FIREFOX in fpInspection.allowedStrategies)
        assertTrue(
            StrategyProjector.project(explicitFp, StrategyId.TLS_FP_FIREFOX, settings = settings) is ProjectionResult.Rejected,
        )
    }

    @Test
    fun strategiesAreNotMixedAndProduceEqualProbeAndAdmitPlans() = runBlocking {
        val settings = debugConsentedSettings()
        val eligible = parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example.com:443" +
                "?encryption=none&security=tls&sni=entry.example.com&type=tcp#ok",
        )
        val auth = SocksCredentials.generate(24301)

        val inspection = ProfileCapabilities.inspect(eligible, settings)
        if (!BuildConfig.DEBUG) {
            assertEquals(setOf(StrategyId.BASE), inspection.allowedStrategies)
            for (strategy in AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies) {
                val result = AdaptivePlan.build(eligible, settings, auth, strategy) { error("Unexpected validation") }
                assertEquals(AdaptivePlanResult.Rejected("strategy_disallowed:" + strategy.name), result)
            }
            return@runBlocking
        }
        assertEquals(
            setOf(StrategyId.BASE, StrategyId.TLS_RECORD_1, StrategyId.TCP_WRITE_1, StrategyId.TLS_FP_FIREFOX),
            inspection.allowedStrategies,
        )

        val projectedProfiles = mutableMapOf<StrategyId, com.mirage.vpn.data.VpnProfile>()
        for (strategy in AdaptiveRuntimeFeatures.debugFieldExperimentalStrategies) {
            val probePlan = AdaptivePlan.build(
                profile = eligible,
                settings = settings,
                auth = auth,
                strategy = strategy,
                isolateControlTargets = true,
                requireAdaptiveRecovery = true,
            ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready

            val admitPlan = AdaptivePlan.build(
                profile = eligible,
                settings = settings,
                auth = auth,
                strategy = strategy,
                isolateControlTargets = true,
                requireAdaptiveRecovery = true,
                expectedKey = probePlan.candidateKey,
            ) { CoreValidationResult(true, "ok") } as AdaptivePlanResult.Ready

            assertEquals(EngineKind.XRAY, probePlan.engineKind)
            assertEquals(strategy, probePlan.candidateKey.strategyId)
            assertEquals(probePlan.candidateKey, admitPlan.candidateKey)
            assertEquals(probePlan.engineKind, admitPlan.engineKind)
            assertEquals(probePlan.primaryOutboundTag, admitPlan.primaryOutboundTag)
            assertEquals(probePlan.config, admitPlan.config)

            val stream = JSONObject(probePlan.config)
                .getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings")
            val tls = stream.getJSONObject("tlsSettings")

            when (strategy) {
                StrategyId.TLS_RECORD_1 -> {
                    assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(probePlan.config, strategy))
                    assertFalse("TLS_RECORD_1 must not inject fingerprint", tls.has("fingerprint"))
                }
                StrategyId.TCP_WRITE_1 -> {
                    assertTrue(TlsFragmentProjection.verifySanitizedMaskPreserved(probePlan.config, strategy))
                    assertFalse("TCP_WRITE_1 must not inject fingerprint", tls.has("fingerprint"))
                }
                StrategyId.TLS_FP_FIREFOX -> {
                    assertFalse("TLS_FP_FIREFOX must not inject finalmask", stream.has("finalmask"))
                    assertEquals("firefox", tls.getString("fingerprint"))
                }
                else -> error("Unexpected strategy $strategy")
            }

            projectedProfiles[strategy] = (
                StrategyProjector.project(eligible, strategy, settings = settings) as ProjectionResult.Accepted
            ).profile
        }

        // Stacking/mixing masks or applying Firefox over a masked profile must be rejected.
        val e1Profile = projectedProfiles.getValue(StrategyId.TLS_RECORD_1)
        val e2Profile = projectedProfiles.getValue(StrategyId.TCP_WRITE_1)
        assertTrue(StrategyProjector.project(e1Profile, StrategyId.TCP_WRITE_1, settings = settings) is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(e2Profile, StrategyId.TLS_RECORD_1, settings = settings) is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(e1Profile, StrategyId.TLS_FP_FIREFOX, settings = settings) is ProjectionResult.Rejected)
        assertTrue(StrategyProjector.project(e2Profile, StrategyId.TLS_FP_FIREFOX, settings = settings) is ProjectionResult.Rejected)
    }
}
