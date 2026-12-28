package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.OuterTransport
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.FailoverPingContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidatePlannerTest {

    private fun vlessProfile(
        id: String,
        host: String,
        port: Int = 443,
        uuid: String = "11111111-1111-1111-1111-111111111111",
        groupId: String = "sub_a",
        network: String = "tcp",
        order: Int = 0,
    ): VpnProfile {
        val uri = "vless://$uuid@$host:$port?encryption=none&security=tls&sni=$host&type=$network#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = groupId,
            originalOrder = order,
        )
    }

    private fun hy2Profile(
        id: String,
        host: String,
        auth: String = "pass-$id",
        groupId: String = "sub_a",
        gecko: Boolean = false,
        order: Int = 0,
    ): VpnProfile {
        val obfs = if (gecko) "&obfs=gecko&obfs-password=secret1234" else ""
        val uri = "hysteria2://$auth@$host:443?sni=$host$obfs#$id"
        return SubscriptionParser.parse(uri).single().copy(
            id = id,
            subscriptionId = groupId,
            originalOrder = order,
        )
    }

    private fun group(id: String, expireEpochSec: Long = 0L) =
        SubscriptionGroup(id = id, name = id, url = "https://example.com/$id", expireEpochSec = expireEpochSec)

    @Test
    fun handlesZeroOneAndFiveHundredProfilesLazily() {
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val g = group("sub_a")
        val pingCtx = FailoverPingContext(PingNetworkType.CELLULAR, hy2ViaXray = true, nowMs = 10_000L)

        // 0 profiles.
        val emptyWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = emptyList(),
                groups = listOf(g),
                settings = settings,
                rootProfileId = "missing",
                rootGroupId = "sub_a",
                activeProfileId = "missing",
                pingContext = pingCtx,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
            ),
            SearchLedger(),
        )
        assertTrue(emptyWave.candidates.isEmpty())
        assertFalse(emptyWave.anyEligibleInScope)

        // 1 profile (only active): empty on live path, root BASE allowed once on HELD.
        val single = vlessProfile("p0", "node0.example.com")
        val liveSingle = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(single),
                groups = listOf(g),
                settings = settings,
                rootProfileId = "p0",
                rootGroupId = "sub_a",
                activeProfileId = "p0",
                pingContext = pingCtx,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                isHeld = false,
            ),
            SearchLedger(),
        )
        assertTrue(liveSingle.candidates.isEmpty())

        val heldSingle = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(single),
                groups = listOf(g),
                settings = settings,
                rootProfileId = "p0",
                rootGroupId = "sub_a",
                activeProfileId = "p0",
                pingContext = pingCtx,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                isHeld = true,
            ),
            SearchLedger(),
        )
        assertEquals(if (BuildConfig.DEBUG) listOf("p0") else emptyList(), heldSingle.candidates.map { it.profileId })

        // 500 profiles: must inspect lazily, far fewer than 500!
        val many = (0 until 500).map { i ->
            vlessProfile(
                id = "p$i",
                host = "node$i.example.com",
                uuid = "%08x-1111-1111-1111-111111111111".format(i + 1),
                order = i,
            )
        }
        var inspectedCount = 0
        val wave500 = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = many,
                groups = listOf(g),
                settings = settings,
                rootProfileId = "p0",
                rootGroupId = "sub_a",
                activeProfileId = "p0",
                pingContext = pingCtx,
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 1,
                allowCandidate = { _, _ -> inspectedCount++; true },
            ),
            SearchLedger(),
        )
        if (!BuildConfig.DEBUG) {
            heldSingle.assertPlanningDenied()
            wave500.assertPlanningDenied()
            assertEquals(0, inspectedCount)
            return
        }
        assertEquals(1, wave500.candidates.size)
        assertEquals("p1", wave500.candidates.single().profileId)
        assertTrue("Expected lazy inspection of <= 5 finalists, got $inspectedCount", inspectedCount <= 5)
    }

    @Test
    fun prefersDifferentOuterTransportExcludesDuplicatesExpiredGroupsAndEnforcesSlotConstraints() {
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
        )
        val dualNativePolicy = AdaptiveEffectivePolicy.resolve(
            settings = settings,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
        )
        val activeHy2 = hy2Profile("active", "entry1.example.com", groupId = "sub_a")
        val sameOuterHy2 = hy2Profile("hy2_alt", "entry2.example.com", groupId = "sub_a", gecko = true)
        val diffOuterTcp = vlessProfile("tcp_alt", "entry3.example.com", uuid = "22222222-2222-2222-2222-222222222222", groupId = "sub_a")
        val duplicateTcp = diffOuterTcp.copy(id = "tcp_dup")
        val unknownXhttp = vlessProfile("xhttp_alt", "entry4.example.com", uuid = "33333333-3333-3333-3333-333333333333", groupId = "sub_a", network = "xhttp")
        val expiredProfile = vlessProfile("exp", "entry5.example.com", uuid = "44444444-4444-4444-4444-444444444444", groupId = "sub_expired")

        val wave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(activeHy2, sameOuterHy2, diffOuterTcp, duplicateTcp, unknownXhttp, expiredProfile),
                groups = listOf(group("sub_a"), group("sub_expired", expireEpochSec = 50L)),
                settings = settings,
                rootProfileId = "active",
                rootGroupId = "sub_a",
                activeProfileId = "active",
                pingContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = 10_000L),
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 2,
                effectivePolicy = dualNativePolicy,
            ),
            SearchLedger(),
        )
        if (!BuildConfig.DEBUG) {
            wave.assertPlanningDenied()
            return
        }
        assertEquals(2, wave.candidates.size)
        // Slot 0: TCP (different outer from active QUIC_UDP). Slot 1: Hy2 alt (different endpoint, same outer; before UNKNOWN xhttp).
        assertEquals("tcp_alt", wave.candidates[0].profileId)
        assertEquals(OuterTransport.TCP, wave.candidates[0].outer)
        assertEquals("hy2_alt", wave.candidates[1].profileId)
        assertEquals(EngineKind.NATIVE_HY2, wave.candidates[1].key.engineKind)

        // Two native Hy2 profiles cannot occupy both slots simultaneously.
        val native1 = hy2Profile("n1", "h1.example.com", auth = "auth1", gecko = true)
        val native2 = hy2Profile("n2", "h2.example.com", auth = "auth2", gecko = true)
        val nativeWave = CandidatePlanner.nextWave(
            PlannerInput(
                profiles = listOf(activeHy2, native1, native2),
                groups = listOf(group("sub_a")),
                settings = settings,
                rootProfileId = "active",
                rootGroupId = "sub_a",
                activeProfileId = "active",
                pingContext = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = 10_000L),
                nowEpochSec = 100L,
                nowElapsedMs = 1_000L,
                maxWaveSize = 2,
                effectivePolicy = dualNativePolicy,
            ),
            SearchLedger(),
        )
        assertEquals(1, nativeWave.candidates.size)
    }

    @Test
    fun otherGroupsDoNotStarveAcrossWaves() {
        val settings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = true,
            adaptiveConsentVersion = com.mirage.vpn.data.ADAPTIVE_CONSENT_SCHEMA_VERSION,
            adaptiveDualSlotConsent = true,
            adaptiveAutoNativeHy2Consent = true,
        )
        val dualNativePolicy = AdaptiveEffectivePolicy.resolve(
            settings = settings,
            configuredMaxSlots = 2,
            nativeHy2GateEnabled = true,
        )
        val profiles = listOf(
            vlessProfile("root0", "r0.example.com", uuid = "10000000-1111-1111-1111-111111111111", groupId = "sub_root"),
            vlessProfile("root1", "r1.example.com", uuid = "10000001-1111-1111-1111-111111111111", groupId = "sub_root"),
            vlessProfile("root2", "r2.example.com", uuid = "10000002-1111-1111-1111-111111111111", groupId = "sub_root"),
            vlessProfile("g1_a", "g1.example.com", uuid = "20000001-1111-1111-1111-111111111111", groupId = "sub_1"),
            vlessProfile("g2_a", "g2.example.com", uuid = "30000001-1111-1111-1111-111111111111", groupId = "sub_2"),
        )
        val groups = listOf(group("sub_root"), group("sub_1"), group("sub_2"))
        val pingCtx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = 10_000L)

        var ledger = SearchLedger()
        val pickedGroups = mutableListOf<String>()
        for (waveIdx in 0 until 3) {
            val wave = CandidatePlanner.nextWave(
                PlannerInput(
                    profiles = profiles,
                    groups = groups,
                    settings = settings,
                    rootProfileId = "root0",
                    rootGroupId = "sub_root",
                    activeProfileId = "root0",
                    pingContext = pingCtx,
                    nowEpochSec = 100L,
                    nowElapsedMs = 1_000L + waveIdx * 10_000L,
                    maxWaveSize = 1,
                    waveIndex = waveIdx,
                ),
                ledger,
            )
            if (!BuildConfig.DEBUG) {
                wave.assertPlanningDenied()
                continue
            }
            val c = wave.candidates.single()
            pickedGroups.add(c.groupId)
            ledger = ledger.recordProbeLaunch(c.key, 1_000L + waveIdx * 10_000L)
                .copy(nextGroupIndex = wave.nextGroupIndex)
        }
        // Wave 0 -> sub_root, Wave 1 -> sub_1 (or sub_2), Wave 2 -> the remaining group. All 3 groups served!
        if (!BuildConfig.DEBUG) {
            assertTrue(pickedGroups.isEmpty())
            return
        }
        assertEquals("sub_root", pickedGroups[0])
        assertEquals(setOf("sub_root", "sub_1", "sub_2"), pickedGroups.toSet())
    }

    @Test
    fun n04_legacyAdaptiveExperimentsFlagNeverPlansExperimentalStrategies() {
        val legacySettings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveExperiments = true,
            hy2ViaXray = true,
        )
        val pRoot = vlessProfile("root", "root.example.com", uuid = "10000000-1111-1111-1111-111111111111")
        val pVless = vlessProfile("alt1", "alt1.example.com", uuid = "10000001-1111-1111-1111-111111111111")
        val pHy2 = hy2Profile("alt2", "alt2.example.com")
        val pingCtx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = 10_000L)

        var ledger = SearchLedger()
        val pickedStrategies = mutableListOf<com.mirage.vpn.data.StrategyId>()
        repeat(6) { idx ->
            val wave = CandidatePlanner.nextWave(
                PlannerInput(
                    profiles = listOf(pRoot, pVless, pHy2),
                    groups = listOf(group("sub_a")),
                    settings = legacySettings,
                    rootProfileId = "root",
                    rootGroupId = "sub_a",
                    activeProfileId = "root",
                    pingContext = pingCtx,
                    nowEpochSec = 100L,
                    nowElapsedMs = 1_000L + idx * 10_000L,
                    maxWaveSize = 1,
                    waveIndex = idx,
                ),
                ledger,
            )
            if (!BuildConfig.DEBUG) wave.assertPlanningDenied()
            val candidate = wave.candidates.firstOrNull() ?: return@repeat
            pickedStrategies.add(candidate.key.strategyId)
            ledger = ledger.recordProbeLaunch(candidate.key, 1_000L + idx * 10_000L)
        }
        assertEquals(BuildConfig.DEBUG, pickedStrategies.isNotEmpty())
        assertTrue(
            "Planner emitted non-BASE strategies: $pickedStrategies",
            pickedStrategies.all { it == com.mirage.vpn.data.StrategyId.BASE },
        )
    }
}
