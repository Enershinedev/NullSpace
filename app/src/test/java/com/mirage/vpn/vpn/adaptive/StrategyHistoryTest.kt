package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.FailoverPingContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StrategyHistoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleProfile(
        id: String = "p1",
        subId: String = "sub1",
        address: String = "203.0.113.10",
        password: String = "pass-v1",
        protocol: ProfileProtocol = ProfileProtocol.VLESS,
    ): VpnProfile {
        val rawUri = when (protocol) {
            ProfileProtocol.HYSTERIA2 -> "hysteria2://$password@$address:443?sni=example.com#$id"
            else -> "vless://11111111-1111-1111-1111-111111111111@$address:443?security=tls&sni=example.com&type=tcp#$id"
        }
        val configJson = """{"outbounds":[{"protocol":"${protocol.name.lowercase()}","tag":"proxy","secret":"$password"}]}"""
        return VpnProfile(
            id = id,
            name = id,
            protocol = protocol,
            address = address,
            port = 443,
            rawUri = rawUri,
            configJson = configJson,
            subscriptionId = subId,
        )
    }

    private fun wifiLinkSnapshot(privateDns: Boolean = false): AdaptiveLinkSnapshot = AdaptiveLinkSnapshot(
        registrationEpoch = 1L,
        linkEpoch = 1L,
        networkHandle = 100L,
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
            privateDnsActive = privateDns,
            privateDnsServerName = null,
            hasDefaultIpv4Route = true,
            hasDefaultIpv6Route = false,
            mtu = 1500,
        ),
    )

    private fun cellularLinkSnapshot(): AdaptiveLinkSnapshot = AdaptiveLinkSnapshot(
        registrationEpoch = 1L,
        linkEpoch = 2L,
        networkHandle = 200L,
        capabilities = AdaptiveCapabilitiesSnapshot(
            hasInternet = true,
            notVpn = true,
            notSuspended = true,
            hasVpnTransport = false,
            validated = true,
            captivePortal = false,
            notMetered = false,
            transport = AdaptiveTransport.CELLULAR,
        ),
        linkProperties = AdaptiveLinkPropertiesSnapshot(
            interfaceName = "rmnet0",
            addresses = setOf("198.51.100.2"),
            dnsServers = setOf("1.1.1.1"),
            privateDnsActive = false,
            privateDnsServerName = null,
            hasDefaultIpv4Route = true,
            hasDefaultIpv6Route = true,
            mtu = 1400,
        ),
    )

    @Test
    fun stableConfirmationRequiresTwoMainSuccessesAtLeastTenSecondsApartWithoutFailure() {
        val tracker = StableConfirmationTracker()
        val key = CandidateKey("fp1", StrategyId.BASE, EngineKind.XRAY)
        val token = StablePathToken(sessionEpoch = 1L, opId = 10L, linkEpoch = 3L, candidateKey = key)

        assertFalse(tracker.onSuccess(token, 1_000L))
        assertFalse(tracker.onSuccess(token, 10_999L))
        assertTrue(tracker.onSuccess(token, 11_000L))

        // Intermediate failure resets confirmation window.
        tracker.onFailure()
        assertFalse(tracker.onSuccess(token, 25_000L))
        assertFalse(tracker.onSuccess(token, 34_999L))
        assertTrue(tracker.onSuccess(token, 35_000L))

        // Link change resets confirmation window.
        val nextLink = token.copy(linkEpoch = 4L)
        assertFalse(tracker.onSuccess(nextLink, 50_000L))
        assertTrue(tracker.onSuccess(nextLink, 60_000L))
    }

    @Test
    fun disabledRememberNeverCreatesKeystoreKey() {
        val keyProvider = InMemoryHistoryKeyProvider()
        val store = StrategyHistoryStore(
            noBackupDir = tempFolder.newFolder("no_backup"),
            keyProvider = keyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 10_000L },
        )
        val settings = AppSettings(adaptiveRemember = false)
        val profile = sampleProfile()
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!

        assertEquals(emptyMap<CandidateKey, Int>(), store.computeHistoryRanks(listOf(profile), settings, hint, 0L))
        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 120L,
                expectedResetGeneration = 0L,
                readLatestResetGeneration = { 0L },
                readRememberEnabled = { false },
            ),
        )
        assertEquals(0, keyProvider.keyCreatedCount)
    }

    @Test
    fun restartPreservesPriorityAndGeneralNetworkExpiresAfterSixHours() {
        val dir = tempFolder.newFolder("restart_store")
        val keyBytes = ByteArray(32) { (it + 1).toByte() }
        var wallMs = 1_790_000_000_000L
        var monoMs = 1_000L

        val store1 = StrategyHistoryStore(
            noBackupDir = dir,
            keyProvider = InMemoryHistoryKeyProvider(keyBytes),
            fileIo = JvmHistoryFileIO,
            nowWallMs = { wallMs },
            nowElapsedMs = { monoMs },
        )
        val settings = AppSettings(adaptiveRemember = true)
        val profile = sampleProfile(id = "hy2", protocol = ProfileProtocol.HYSTERIA2)
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        assertTrue(hint.isGeneralHint)

        assertTrue(
            store1.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY_HY2,
                strategy = StrategyId.BASE,
                latencyMs = 200L,
                expectedResetGeneration = 0L,
                readLatestResetGeneration = { 0L },
                readRememberEnabled = { true },
            ),
        )

        // Restart: new store instance with same persisted key.
        val store2 = StrategyHistoryStore(
            noBackupDir = dir,
            keyProvider = InMemoryHistoryKeyProvider(keyBytes),
            fileIo = JvmHistoryFileIO,
            nowWallMs = { wallMs },
            nowElapsedMs = { monoMs },
        )
        val expectedKey = CandidateKey(AdaptiveHmac.profileFingerprint(profile), StrategyId.BASE, EngineKind.XRAY_HY2)

        // Within 6h general window -> prioritized.
        wallMs += 5L * 60 * 60 * 1000
        assertEquals(0, store2.computeHistoryRanks(listOf(profile), settings, hint, 0L)[expectedKey])

        // Past 6h general window -> no priority (still within 7d TTL).
        wallMs += 2L * 60 * 60 * 1000
        assertNull(store2.computeHistoryRanks(listOf(profile), settings, hint, 0L)[expectedKey])
    }

    @Test
    fun carrierHintHandlesDualSimInvalidStringsAndSimSwitch() {
        val noSim = NetworkHint.fromLinkSnapshot(
            cellularLinkSnapshot(),
            allowCarrierHint = true,
            carrierSource = object : CarrierHintSource {
                override fun resolveSingleSimOperator(): String? = null
            },
        )!!
        assertTrue(noSim.isGeneralHint)
        assertNull(noSim.carrierMccMnc)

        val nonDigit = NetworkHint.fromLinkSnapshot(
            cellularLinkSnapshot(),
            allowCarrierHint = true,
            carrierSource = object : CarrierHintSource {
                override fun resolveSingleSimOperator(): String = "250AB"
            },
        )!!
        assertTrue(nonDigit.isGeneralHint)

        val sim1 = NetworkHint.fromLinkSnapshot(
            cellularLinkSnapshot(),
            allowCarrierHint = true,
            carrierSource = object : CarrierHintSource {
                override fun resolveSingleSimOperator(): String = "25001"
            },
        )!!
        assertFalse(sim1.isGeneralHint)
        assertEquals("25001", sim1.carrierMccMnc)
        assertFalse("25001" in sim1.toString())

        val sim2 = NetworkHint.fromLinkSnapshot(
            cellularLinkSnapshot(),
            allowCarrierHint = true,
            carrierSource = object : CarrierHintSource {
                override fun resolveSingleSimOperator(): String = "25002"
            },
        )!!

        val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 7 })
        var wallMs = 1_790_000_000_000L
        val store = StrategyHistoryStore(
            noBackupDir = tempFolder.newFolder("sim_switch"),
            keyProvider = keyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { wallMs },
            nowElapsedMs = { 10_000L },
        )
        val settings = AppSettings(adaptiveRemember = true, adaptiveCarrierHint = true)
        val profile = sampleProfile()

        assertTrue(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = sim1,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 180L,
                expectedResetGeneration = 0L,
                readLatestResetGeneration = { 0L },
                readRememberEnabled = { true },
            ),
        )
        // 12 hours later: carrier-scoped hint still has priority (24h window).
        wallMs += 12L * 60 * 60 * 1000
        assertEquals(1, store.computeHistoryRanks(listOf(profile), settings, sim1, 0L).size)
        // After SIM switch to sim2: old sim1 entry is not used.
        assertTrue(store.computeHistoryRanks(listOf(profile), settings, sim2, 0L).isEmpty())
    }

    @Test
    fun clockRollbackCorruptFileOverflowAndPasswordChange() {
        val dir = tempFolder.newFolder("edge_cases")
        val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 3 })
        var wallMs = 1_790_000_000_000L
        var monoMs = 1_000L
        val store = StrategyHistoryStore(
            noBackupDir = dir,
            keyProvider = keyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { wallMs },
            nowElapsedMs = { monoMs },
        )
        val settings = AppSettings(adaptiveRemember = true)
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val profileV1 = sampleProfile(id = "p1", password = "old-password")

        assertTrue(
            store.recordConfirmedSuccess(
                profile = profileV1,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 100L,
                expectedResetGeneration = 0L,
                readLatestResetGeneration = { 0L },
                readRememberEnabled = { true },
            ),
        )

        // Password changed in subscription -> profileKey changes -> old entry ignored.
        val profileV2 = sampleProfile(id = "p1", password = "new-password")
        assertTrue(store.computeHistoryRanks(listOf(profileV2), settings, hint, 0L).isEmpty())

        // Clock rollback -> entry is in the future -> discarded.
        wallMs -= 60_000L
        assertTrue(store.computeHistoryRanks(listOf(profileV1), settings, hint, 0L).isEmpty())
        wallMs += 60_000L

        // Corrupt file -> safely treated as empty without crash.
        dir.resolve("adaptive-history-v1.json").writeText("{corrupt json")
        assertTrue(store.computeHistoryRanks(listOf(profileV1), settings, hint, 0L).isEmpty())

        // Overflow > 128 entries -> oldest evicted, <= 128 and <= 64 KiB preserved.
        val mem = StrategyHistory(0L)
        val netKey = StrategyHistory.networkKey(keyProvider, hint, true)!!
        val polKey = StrategyHistory.policyKey(keyProvider, settings, true)!!
        for (i in 1..150) {
            val pKey = StrategyHistory.profileKey(keyProvider, sampleProfile(id = "p_$i"), true)!!
            mem.recordConfirmedSuccess(
                networkKey = netKey,
                profileKey = pKey,
                policyKey = polKey,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                nowWallMs = wallMs + i * 1_000L,
                resetGen = 0L,
            )
        }
        assertEquals(StrategyHistory.MAX_ENTRIES, mem.snapshot().size)
        val encoded = mem.encode(wallMs + 200_000L)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= StrategyHistory.MAX_FILE_BYTES)
        val decoded = StrategyHistory.decode(encoded, wallMs + 200_000L, 0L)
        assertEquals(StrategyHistory.MAX_ENTRIES, decoded.snapshot().size)
    }

    @Test
    fun resetDuringPendingWritePreventsResurrectionAndDoubleFailureDemotesThenRemoves() {
        val dir = tempFolder.newFolder("reset_race")
        val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 9 })
        var wallMs = 1_790_000_000_000L
        var monoMs = 1_000L
        val store = StrategyHistoryStore(
            noBackupDir = dir,
            keyProvider = keyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { wallMs },
            nowElapsedMs = { monoMs },
        )
        val settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val profile = sampleProfile()

        // Record initial success at gen 1.
        assertTrue(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 200L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, store.readRawEntriesForTest().size)

        // Throttle suppresses equal write within 5 minutes.
        monoMs += 60_000L
        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 200L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            ),
        )

        // 1st double failure removes priority immediately (not throttled).
        assertTrue(
            store.recordConfirmedDoubleFailure(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
            ),
        )
        assertTrue(store.computeHistoryRanks(listOf(profile), settings, hint, 1L).isEmpty())
        assertEquals(1, store.readRawEntriesForTest().single().recentFailures)

        // 2nd double failure removes entry completely.
        assertTrue(
            store.recordConfirmedDoubleFailure(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
            ),
        )
        assertTrue(store.readRawEntriesForTest().isEmpty())

        // Reset advances minResetGeneration to 2 while a stale pending write for gen 1 tries to commit.
        assertTrue(store.clearAndAdvanceReset(2L))
        monoMs += 400_000L
        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L }, // even if caller read stale settings before reset
                readRememberEnabled = { true },
            ),
        )
        assertTrue(store.readRawEntriesForTest().isEmpty())
    }

    @Test
    fun keystoreFailureDegradesGracefullyWithoutDiskMemory() {
        val store = StrategyHistoryStore(
            noBackupDir = tempFolder.newFolder("keystore_fail"),
            keyProvider = InMemoryHistoryKeyProvider(failAll = true),
            fileIo = JvmHistoryFileIO,
        )
        val settings = AppSettings(adaptiveRemember = true)
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val profile = sampleProfile()

        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 120L,
                expectedResetGeneration = 0L,
                readLatestResetGeneration = { 0L },
                readRememberEnabled = { true },
            ),
        )
        assertTrue(store.computeHistoryRanks(listOf(profile), settings, hint, 0L).isEmpty())
    }

    @Test
    fun plannerUsesHistoryRanksWithinSameDiversityClass() {
        val group = SubscriptionGroup(id = "sub1", name = "Main", url = "https://example.com/sub")
        fun validProfile(id: String, address: String): VpnProfile {
            val uri = "vless://11111111-1111-1111-1111-111111111111@$address:443?security=tls&sni=example.com&type=tcp#$id"
            val parsed = com.mirage.vpn.parser.ShareLinkParsers.parseUri(uri, 0)!!
            return parsed.copy(id = id, subscriptionId = group.id)
        }
        val active = validProfile("pA", "93.184.216.34")
        val reserveB = validProfile("pB", "93.184.216.35")
        val reserveC = validProfile("pC", "93.184.216.36")
        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveRemember = true)

        val keyC = CandidateKey(AdaptiveHmac.profileFingerprint(reserveC), StrategyId.BASE, EngineKind.XRAY)
        val wave = CandidatePlanner.nextWave(
            input = PlannerInput(
                profiles = listOf(active, reserveB, reserveC),
                groups = listOf(group),
                settings = settings,
                rootProfileId = active.id,
                rootGroupId = group.id,
                activeProfileId = active.id,
                pingContext = FailoverPingContext(null, settings.hy2ViaXray),
                nowEpochSec = 1_790_000_000L,
                nowElapsedMs = 10_000L,
                maxWaveSize = 1,
                historyRanks = mapOf(keyC to 0),
            ),
            ledger = SearchLedger(),
        )
        assertEquals(1, wave.candidates.size)
        assertEquals("pC", wave.candidates.single().profileId)
        assertNotEquals("pB", wave.candidates.single().profileId)
    }

    @Test
    fun promotionGuardsEnforceBothFingerprintsGroupManualChoiceResetAndDisable() {
        val group = SubscriptionGroup(id = "sub1", name = "Main", url = "https://example.com/sub")
        fun validProfile(id: String, address: String, groupId: String = group.id): VpnProfile {
            val uri = "vless://11111111-1111-1111-1111-111111111111@$address:443?security=tls&sni=example.com&type=tcp#$id"
            val parsed = com.mirage.vpn.parser.ShareLinkParsers.parseUri(uri, 0)!!
            return parsed.copy(id = id, subscriptionId = groupId)
        }
        val pA = validProfile("pA", "93.184.216.34")
        val pB = validProfile("pB", "93.184.216.35")
        val pD = validProfile("pD", "93.184.216.37")
        val settings = AppSettings(
            selectedProfileId = pA.id,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveResetGeneration = 2L,
        )
        val baseState = com.mirage.vpn.data.LibraryState(
            subscriptions = listOf(group),
            profiles = listOf(pA, pB, pD),
            selectedProfileId = pA.id,
        )
        val fpA = AdaptiveHmac.profileFingerprint(pA)
        val fpB = AdaptiveHmac.profileFingerprint(pB)

        // 1. Valid promotion A -> B succeeds.
        val promoted = AdaptiveProfilePromoter.applyPromotionToLibrary(
            state = baseState,
            settings = settings,
            expectedSelectedProfileId = pA.id,
            expectedSourceFingerprint = fpA,
            activeProfileId = pB.id,
            expectedActiveFingerprint = fpB,
            expectedResetGeneration = 2L,
            nowEpochSec = 1_790_000_000L,
        )
        assertEquals(pB.id, promoted.selectedProfileId)

        // A mode change preserves the selected ID. It must still veto a late promotion.
        val auto = settings.copy(
            selectionMode = com.mirage.vpn.data.ServerSelectionMode.AUTO,
            autoSelectGroupId = group.id,
        )
        fun promoteAfter(start: AppSettings, live: AppSettings): String? {
            val policy = AdaptivePolicySnapshot.capture(start).narrowWith(live)
            return AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = baseState,
                settings = live,
                expectedScope = policy.selectionScope,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
            ).selectedProfileId
        }
        assertEquals(pA.id, promoteAfter(settings, auto))
        assertEquals(pA.id, promoteAfter(auto, settings))
        assertEquals(pA.id, promoteAfter(auto, auto.copy(autoSelectGroupId = null)))
        assertEquals(pB.id, promoteAfter(auto, auto))

        // 2. Manual selection D in between blocks promotion (D has priority).
        val withManualD = baseState.copy(selectedProfileId = pD.id)
        assertEquals(
            pD.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = withManualD,
                settings = settings,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )

        // 3. Missing or modified source profile A blocks promotion.
        val missingA = baseState.copy(profiles = listOf(pB, pD))
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = missingA,
                settings = settings,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )
        val modifiedA = baseState.copy(profiles = listOf(pA.copy(port = 8443), pB, pD))
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = modifiedA,
                settings = settings,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )

        // 4. Missing/expired group of B blocks promotion.
        val missingGroup = baseState.copy(subscriptions = emptyList())
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = missingGroup,
                settings = settings,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )

        // 5. Reset generation change, disabled mode, or revoked authorization blocks promotion.
        val afterReset = settings.copy(adaptiveResetGeneration = 3L)
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = baseState,
                settings = afterReset,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )
        val afterDisable = settings.copy(adaptiveRecovery = false)
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = baseState,
                settings = afterDisable,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
            ).selectedProfileId,
        )
        assertEquals(
            pA.id,
            AdaptiveProfilePromoter.applyPromotionToLibrary(
                state = baseState,
                settings = settings,
                expectedSelectedProfileId = pA.id,
                expectedSourceFingerprint = fpA,
                activeProfileId = pB.id,
                expectedActiveFingerprint = fpB,
                expectedResetGeneration = 2L,
                isAuthorized = { false },
            ).selectedProfileId,
        )
    }

    @Test
    fun historyStoreRejectsLateSuccessWhenAuthorizationRevokedOrResetBetweenRounds() {
        val dir = tempFolder.newFolder("auth_revoke_history")
        val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 11 })
        val store = StrategyHistoryStore(
            noBackupDir = dir,
            keyProvider = keyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 1_000L },
        )
        val settings = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = 1L)
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val profile = sampleProfile()

        // Revoked authorization (e.g. adaptiveRecovery turned off or owner changed) rejects write.
        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
                isAuthorized = { false },
            ),
        )
        assertTrue(store.readRawEntriesForTest().isEmpty())

        // Reset generation advanced (e.g. backup restore) rejects late success even if file not cleared yet.
        assertFalse(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
                isAuthorized = { true },
            ),
        )
        assertTrue(store.readRawEntriesForTest().isEmpty())
    }

    @Test
    fun d18_stableConfirmationTracker_boundariesResetGenerationBackupCopyOwnerAndPolicyIsolation() {
        val profileB = sampleProfile(id = "B", address = "node-b.example.org")
        val settingsGen1 = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true, adaptiveResetGeneration = 1L)
        val settingsGen2 = settingsGen1.copy(adaptiveResetGeneration = 2L)
        val keyB = CandidateKey(AdaptiveHmac.profileFingerprint(profileB), StrategyId.BASE, EngineKind.XRAY)
        val digest1 = AttemptToken.settingsDigest(settingsGen1)
        val digest2 = AttemptToken.settingsDigest(settingsGen2)

        // 1. Exact boundaries: 9999ms -> false, 10000ms -> true, 11000ms -> true
        run {
            val tracker = StableConfirmationTracker()
            val token = StablePathToken(
                sessionEpoch = 1L,
                opId = 10L,
                linkEpoch = 1L,
                candidateKey = keyB,
                ownerEpoch = 1L,
                resetGeneration = 1L,
                policyDigest = digest1,
            )
            assertFalse(tracker.onSuccess(token, 0L))
            assertFalse(tracker.onSuccess(token, 9_999L))
            assertTrue(tracker.onSuccess(token, 10_000L))
            assertTrue(tracker.onSuccess(token, 11_000L))
        }

        // 2. Scenario B (D18): success at t=0 (gen 1), history reset (gen 2), success at t=11s -> FALSE;
        //    then second new success at t=21s (gen 2) -> TRUE, allowing exactly one promotion.
        run {
            val tracker = StableConfirmationTracker()
            val tokenGen1 = StablePathToken(
                sessionEpoch = 1L,
                opId = 10L,
                linkEpoch = 1L,
                candidateKey = keyB,
                ownerEpoch = 1L,
                resetGeneration = 1L,
                policyDigest = digest1,
            )
            val tokenGen2 = tokenGen1.copy(resetGeneration = 2L, policyDigest = digest2)
            assertFalse(tracker.onSuccess(tokenGen1, 0L))
            assertFalse("First success after reset MUST NOT confirm or promote", tracker.onSuccess(tokenGen2, 11_000L))
            assertFalse(tracker.onSuccess(tokenGen2, 20_999L))
            assertTrue("Second success >= 10s after reset MUST confirm", tracker.onSuccess(tokenGen2, 21_000L))
            assertTrue(tracker.markPromoted(10L))
            assertFalse("Must allow at most one promotion per opId", tracker.markPromoted(10L))
        }

        // 3. Restoring another backup copy with the SAME profile IDs (different fingerprint or resetGen),
        //    turning off mode (policyDigest), owner transfer, or link change MUST NOT combine rounds.
        run {
            val tracker = StableConfirmationTracker()
            val base = StablePathToken(
                sessionEpoch = 1L,
                opId = 10L,
                linkEpoch = 1L,
                candidateKey = keyB,
                ownerEpoch = 1L,
                resetGeneration = 1L,
                policyDigest = digest1,
            )
            assertFalse(tracker.onSuccess(base, 0L))

            // Same ID "B" but restored backup copy has different host -> different fingerprint in candidateKey
            val restoredB = sampleProfile(id = "B", address = "restored-b.example.org")
            val restoredKeyB = CandidateKey(AdaptiveHmac.profileFingerprint(restoredB), StrategyId.BASE, EngineKind.XRAY)
            assertFalse(tracker.onSuccess(base.copy(candidateKey = restoredKeyB), 11_000L))

            // Owner transfer
            assertFalse(tracker.onSuccess(base.copy(ownerEpoch = 2L), 22_000L))

            // Policy narrowing / mode disabled
            val offDigest = AttemptToken.settingsDigest(settingsGen1.copy(adaptiveRecovery = false))
            assertFalse(tracker.onSuccess(base.copy(policyDigest = offDigest), 33_000L))

            // Link change
            assertFalse(tracker.onSuccess(base.copy(linkEpoch = 2L), 44_000L))
        }
    }

    @Test
    fun k07_confirmedDoubleFailure_barrierBeforeWriteRespectsRememberRecoveryGenerationAndOwner(): Unit = kotlinx.coroutines.runBlocking {
        val profile = sampleProfile(id = "A", address = "node-a.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val carrierSource = object : CarrierHintSource {
            override fun resolveSingleSimOperator(): String? = null
        }

        fun createSeededStore(name: String, gen: Long = 1L): StrategyHistoryStore {
            val dir = tempFolder.newFolder(name)
            val store = StrategyHistoryStore(
                noBackupDir = dir,
                keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 23 }),
                fileIo = JvmHistoryFileIO,
                nowWallMs = { 1_790_000_000_000L },
                nowElapsedMs = { 1_000L },
            )
            val s = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = gen)
            assertTrue(
                store.recordConfirmedSuccess(
                    profile = profile,
                    settings = s,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    latencyMs = 120L,
                    expectedResetGeneration = gen,
                    readLatestResetGeneration = { gen },
                    readRememberEnabled = { true },
                    isAuthorized = { true },
                ),
            )
            assertEquals(1, store.readRawEntriesForTest().size)
            assertEquals(0, store.readRawEntriesForTest().single().recentFailures)
            return store
        }

        // Case 1: Barrier between dispatch and disk write -> adaptiveRemember disabled before write
        run {
            val store = createSeededStore("k07_remember_off")
            val settings = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = 1L)
            val key = AdaptiveRuntime.buildActiveCandidateKey(profile, settings)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = group.id,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            )
            val writeGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            var rememberEnabled = true
            val writerJob = kotlinx.coroutines.Job()
            val writer = StrategyHistoryWriter(
                store = store,
                scope = kotlinx.coroutines.CoroutineScope(coroutineContext + writerJob),
                readLatestResetGeneration = { 1L },
                readRememberEnabled = {
                    kotlinx.coroutines.runBlocking { writeGate.await() }
                    rememberEnabled
                },
            )
            assertTrue(
                AdaptiveHistoryDispatch.dispatchConfirmedDoubleFailure(
                    adaptiveSession = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    activeProfile = profile,
                    activeKey = key,
                    linkSnapshot = wifiLinkSnapshot(),
                    carrierSource = carrierSource,
                    readLiveSettings = { settings },
                    isCommandCurrent = { true },
                    writer = writer,
                ),
            )
            // Revoke adaptiveRemember at barrier before writer executes
            rememberEnabled = false
            writeGate.complete(Unit)
            kotlinx.coroutines.yield()
            kotlinx.coroutines.yield()
            assertEquals(0, store.readRawEntriesForTest().single().recentFailures)
            writerJob.cancel()
        }

        // Case 2: adaptiveRecovery disabled or owner changed at barrier -> must NOT mutate history
        run {
            val store = createSeededStore("k07_recovery_and_owner_off")
            val settings = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = 1L)
            val key = AdaptiveRuntime.buildActiveCandidateKey(profile, settings)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = group.id,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            )
            assertFalse(
                store.recordConfirmedDoubleFailure(
                    profile = profile,
                    settings = settings,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    expectedResetGeneration = 1L,
                    readLatestResetGeneration = { 1L },
                    readRememberEnabled = { true },
                    isAuthorized = { false },
                ),
            )
            assertEquals(0, store.readRawEntriesForTest().single().recentFailures)

            // Generation bumped (1 -> 2) between event and dispatch: MUST NOT substitute gen=2 for old event!
            val bumpedSettings = settings.copy(adaptiveResetGeneration = 2L)
            val writerJob = kotlinx.coroutines.Job()
            val writer = StrategyHistoryWriter(
                store = store,
                scope = kotlinx.coroutines.CoroutineScope(coroutineContext + writerJob),
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
            )
            assertFalse(
                AdaptiveHistoryDispatch.dispatchConfirmedDoubleFailure(
                    adaptiveSession = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch,
                    activeProfile = profile,
                    activeKey = key,
                    linkSnapshot = wifiLinkSnapshot(),
                    carrierSource = carrierSource,
                    readLiveSettings = { bumpedSettings },
                    isCommandCurrent = { true },
                    writer = writer,
                ),
            )
            assertEquals(0, store.readRawEntriesForTest().single().recentFailures)

            // Owner transferred before dispatch -> rejected
            session.transferOwnership()
            assertFalse(
                AdaptiveHistoryDispatch.dispatchConfirmedDoubleFailure(
                    adaptiveSession = session,
                    sessionEpoch = session.sessionEpoch,
                    ownerEpoch = session.ownerEpoch - 1L,
                    activeProfile = profile,
                    activeKey = key,
                    linkSnapshot = wifiLinkSnapshot(),
                    carrierSource = carrierSource,
                    readLiveSettings = { settings },
                    isCommandCurrent = { true },
                    writer = writer,
                ),
            )
            assertEquals(0, store.readRawEntriesForTest().single().recentFailures)
            writerJob.cancel()
        }

        // Case 3: Authorized double failures update recentFailures=1, then remove entry on 2nd failure
        run {
            val store = createSeededStore("k07_authorized_failures")
            val settings = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = 1L)
            assertTrue(
                store.recordConfirmedDoubleFailure(
                    profile = profile,
                    settings = settings,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    expectedResetGeneration = 1L,
                    readLatestResetGeneration = { 1L },
                    readRememberEnabled = { true },
                    isAuthorized = { true },
                ),
            )
            assertEquals(1, store.readRawEntriesForTest().single().recentFailures)

            assertTrue(
                store.recordConfirmedDoubleFailure(
                    profile = profile,
                    settings = settings,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    expectedResetGeneration = 1L,
                    readLatestResetGeneration = { 1L },
                    readRememberEnabled = { true },
                    isAuthorized = { true },
                ),
            )
            assertTrue(store.readRawEntriesForTest().isEmpty())
        }
    }

    @Test
    fun a13_repairAndNetworkRevisionBetween204ResetPair_cleanPairPassesOnce() {
        val tracker = StableConfirmationTracker()
        val key = CandidateKey("fp-b", StrategyId.BASE, EngineKind.XRAY)
        val base = StablePathToken(
            sessionEpoch = 1L,
            opId = 42L,
            linkEpoch = 1L,
            candidateKey = key,
            ownerEpoch = 1L,
            resetGeneration = 1L,
            policyDigest = "digest-1",
            revision = 1L,
            bridgeGeneration = 10L,
        )

        // 1st 204 on (revision=1, bridge=10)
        assertFalse(tracker.onSuccess(base, 1_000L))

        // Local repair bumps bridgeGeneration (10 -> 11): 204 at +11s MUST NOT complete the old pair.
        val afterRepair = base.copy(bridgeGeneration = 11L)
        assertFalse(tracker.onSuccess(afterRepair, 12_000L))

        // Network revision change (1 -> 2, even with same linkEpoch): 204 at +11s MUST NOT complete the pair.
        val afterNetworkChange = afterRepair.copy(revision = 2L)
        assertFalse(tracker.onSuccess(afterNetworkChange, 23_000L))
        assertFalse(tracker.onSuccess(afterNetworkChange, 32_999L))

        // Clean pair on (revision=2, bridge=11) >= 10s apart passes once; promotion is marked once.
        assertTrue(tracker.onSuccess(afterNetworkChange, 33_000L))
        assertTrue(tracker.markPromoted(42L))
        assertFalse(tracker.markPromoted(42L))
    }

    @Test
    fun a13_rememberRevokedAfterMinReset_blocksSuccessAndDoubleFailureWithoutLibraryLock() {
        val profile = sampleProfile(id = "A", address = "node-a.example.org")
        val group = SubscriptionGroup(id = "g1", name = "Main")
        val hint = NetworkHint.fromLinkSnapshot(wifiLinkSnapshot(), allowCarrierHint = false)!!
        val settings = AppSettings(adaptiveRecovery = true, adaptiveRemember = true, adaptiveResetGeneration = 1L)
        val key = AdaptiveRuntime.buildActiveCandidateKey(profile, settings)

        // Case 1: recordConfirmedSuccess — revoke adaptiveRemember strictly AFTER reading minreset file
        run {
            val dir = tempFolder.newFolder("a13_revoke_after_minreset_success")
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = group.id,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            )
            // Pre-create minreset file so readMinResetStrictUnlocked reads it under history lock
            java.io.File(dir, StrategyHistoryStore.MIN_RESET_FILE_NAME).writeText("1")
            var libraryReadsInsideHistoryLock = 0
            var insideMinResetRead = false
            val hookingIo = object : HistoryFileIO {
                override fun readText(file: java.io.File): String? {
                    val content = JvmHistoryFileIO.readText(file)
                    if (file.name == StrategyHistoryStore.MIN_RESET_FILE_NAME) {
                        insideMinResetRead = true
                        // Revoke remember in-memory (no library lock acquired inside history lock)
                        session.narrowPolicy(settings.copy(adaptiveRemember = false))
                    }
                    return content
                }

                override fun writeText(file: java.io.File, content: String) = JvmHistoryFileIO.writeText(file, content)
                override fun delete(file: java.io.File): Boolean = JvmHistoryFileIO.delete(file)
            }
            val store = StrategyHistoryStore(
                noBackupDir = dir,
                keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 31 }),
                fileIo = hookingIo,
                nowWallMs = { 1_790_000_000_000L },
                nowElapsedMs = { 1_000L },
            )
            val historyAuth: () -> Boolean = {
                val p = session.policy
                p != null && p.adaptiveRecovery && p.adaptiveRemember && p.resetGeneration == 1L
            }
            val wrote = store.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 120L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = {
                    if (insideMinResetRead) libraryReadsInsideHistoryLock++
                    1L
                },
                readRememberEnabled = {
                    if (insideMinResetRead) libraryReadsInsideHistoryLock++
                    true
                },
                isAuthorized = historyAuth,
            )
            assertFalse("Success write must abort when remember is revoked after minreset", wrote)
            assertEquals("Must never call library-backed readers inside history lock", 0, libraryReadsInsideHistoryLock)
            assertTrue(store.readRawEntriesForTest().isEmpty())
        }

        // Case 2: recordConfirmedDoubleFailure — revoke adaptiveRemember strictly AFTER reading minreset file
        run {
            val dir = tempFolder.newFolder("a13_revoke_after_minreset_failure")
            val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 32 })
            val seedStore = StrategyHistoryStore(
                noBackupDir = dir,
                keyProvider = keyProvider,
                fileIo = JvmHistoryFileIO,
                nowWallMs = { 1_790_000_000_000L },
                nowElapsedMs = { 1_000L },
            )
            assertTrue(
                seedStore.recordConfirmedSuccess(
                    profile = profile,
                    settings = settings,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    latencyMs = 120L,
                    expectedResetGeneration = 1L,
                    readLatestResetGeneration = { 1L },
                    readRememberEnabled = { true },
                ),
            )
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = group.id,
                activeProfileId = profile.id,
                activeKey = key,
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
            )
            val hookingIo = object : HistoryFileIO {
                override fun readText(file: java.io.File): String? {
                    val content = JvmHistoryFileIO.readText(file)
                    if (file.name == StrategyHistoryStore.MIN_RESET_FILE_NAME) {
                        session.narrowPolicy(settings.copy(adaptiveRemember = false))
                    }
                    return content
                }

                override fun writeText(file: java.io.File, content: String) = JvmHistoryFileIO.writeText(file, content)
                override fun delete(file: java.io.File): Boolean = JvmHistoryFileIO.delete(file)
            }
            val store = StrategyHistoryStore(
                noBackupDir = dir,
                keyProvider = keyProvider,
                fileIo = hookingIo,
                nowWallMs = { 1_790_000_000_000L },
                nowElapsedMs = { 2_000L },
            )
            val authGate: () -> Boolean = {
                val p = session.policy
                p != null && p.adaptiveRecovery && p.adaptiveRemember && p.resetGeneration == 1L
            }
            val mutated = store.recordConfirmedDoubleFailure(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
                isAuthorized = authGate,
            )
            assertFalse("Double-failure write must abort when remember is revoked after minreset", mutated)
            assertEquals(0, seedStore.readRawEntriesForTest().single().recentFailures)
        }

        // Case 3: fail-closed when readLatestResetGeneration returns null (settings unreadable) or minreset is corrupt
        run {
            val dir = tempFolder.newFolder("a13_fail_closed_gen")
            val store = StrategyHistoryStore(
                noBackupDir = dir,
                keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 33 }),
                fileIo = JvmHistoryFileIO,
                nowWallMs = { 1_790_000_000_000L },
                nowElapsedMs = { 1_000L },
            )
            assertFalse(
                store.recordConfirmedSuccess(
                    profile = profile,
                    settings = settings.copy(adaptiveResetGeneration = 0L),
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    latencyMs = 100L,
                    expectedResetGeneration = 0L,
                    readLatestResetGeneration = { null },
                    readRememberEnabled = { true },
                ),
            )
            java.io.File(dir, StrategyHistoryStore.MIN_RESET_FILE_NAME).writeText("corrupt-gen")
            assertFalse(
                store.recordConfirmedSuccess(
                    profile = profile,
                    settings = settings.copy(adaptiveResetGeneration = 0L),
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    latencyMs = 100L,
                    expectedResetGeneration = 0L,
                    readLatestResetGeneration = { 0L },
                    readRememberEnabled = { true },
                ),
            )
            assertTrue(store.readRawEntriesForTest().isEmpty())
        }
    }

    @Test
    fun a13_manualSelectionD_duringPromotionStaging_cancelsBeforeMarkerAndPreservesD() {
        val filesDir = tempFolder.newFolder("a13_staging_files")
        val noBackupDir = tempFolder.newFolder("a13_staging_nobackup")
        val group = SubscriptionGroup(id = "sub1", name = "Main", url = "https://example.com/sub")
        fun validProfile(id: String, address: String): VpnProfile {
            val uri = "vless://11111111-1111-1111-1111-111111111111@$address:443?security=tls&sni=example.com&type=tcp#$id"
            val parsed = com.mirage.vpn.parser.ShareLinkParsers.parseUri(uri, 0)!!
            return parsed.copy(id = id, subscriptionId = group.id)
        }
        val pA = validProfile("pA", "93.184.216.34")
        val pB = validProfile("pB", "93.184.216.35")
        val pD = validProfile("pD", "93.184.216.37")
        val initialSettings = AppSettings(
            selectedProfileId = pA.id,
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveResetGeneration = 2L,
        )

        // Seed library on disk with A selected
        val seedStore = com.mirage.vpn.data.LibraryFileStore()
        seedStore.withFileLock(filesDir, noBackupDir, "library") {
            seedStore.saveSubscriptionsUnlocked(filesDir, noBackupDir, listOf(group))
            seedStore.saveProfilesUnlocked(filesDir, noBackupDir, listOf(pA, pB, pD))
            seedStore.saveSettingsUnlocked(filesDir, noBackupDir, initialSettings)
        }

        // Hook file ops so that when settings.json.pending is staged, manual START(D) revokes authorization!
        var authorized = true
        var sawPendingStage = false
        val stagingStore = com.mirage.vpn.data.LibraryFileStore(
            fileOps = object : com.mirage.vpn.data.LibraryFileOps {
                override fun readText(file: java.io.File): String = file.readText(Charsets.UTF_8)
                override fun writeText(file: java.io.File, content: String) = file.writeText(content, Charsets.UTF_8)
                override fun moveAtomic(from: java.io.File, to: java.io.File) {
                    java.nio.file.Files.move(
                        from.toPath(),
                        to.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                    if (to.name == "settings.json.pending") {
                        sawPendingStage = true
                        // Manual selection of D arrives during staging!
                        authorized = false
                    }
                }
                override fun delete(file: java.io.File): Boolean = !file.exists() || file.delete()
            },
        )

        val promoted = AdaptiveProfilePromoter.promoteIfUnchangedInStore(
            store = stagingStore,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            expectedSelectedProfileId = pA.id,
            expectedSourceFingerprint = AdaptiveHmac.profileFingerprint(pA),
            activeProfileId = pB.id,
            expectedActiveFingerprint = AdaptiveHmac.profileFingerprint(pB),
            expectedResetGeneration = 2L,
            nowEpochSec = 1_790_000_000L,
            isAuthorized = { authorized },
        )

        assertTrue("Test must have reached settings.json.pending staging", sawPendingStage)
        assertFalse("Promotion must be aborted before marker when manual D arrives during staging", promoted)
        assertFalse(java.io.File(filesDir, com.mirage.vpn.data.LibraryFileStore.COMMIT_MARKER_NAME).exists())
        assertFalse(java.io.File(filesDir, "settings.json.pending").exists())

        // Disk must still have A (never overwritten with B), and committing manual D persists D cleanly.
        val afterAbort = seedStore.readLibrary(filesDir, noBackupDir)
        assertEquals(pA.id, afterAbort.third.selectedProfileId)

        seedStore.withFileLock(filesDir, noBackupDir, "library") {
            seedStore.saveSettingsUnlocked(filesDir, noBackupDir, afterAbort.third.copy(selectedProfileId = pD.id))
        }
        assertEquals(pD.id, seedStore.readLibrary(filesDir, noBackupDir).third.selectedProfileId)
    }
}
