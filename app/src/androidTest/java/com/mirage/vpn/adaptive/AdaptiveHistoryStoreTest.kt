package com.mirage.vpn.adaptive

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.adaptive.AdaptiveCapabilitiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkPropertiesSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveLinkSnapshot
import com.mirage.vpn.vpn.adaptive.AdaptiveProfilePromoter
import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.AndroidKeystoreHistoryKeyProvider
import com.mirage.vpn.vpn.adaptive.NetworkHint
import com.mirage.vpn.vpn.adaptive.StrategyHistoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdaptiveHistoryStoreTest {

    private fun testProfile(id: String, address: String): VpnProfile = VpnProfile(
        id = id,
        name = id,
        protocol = ProfileProtocol.VLESS,
        address = address,
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@$address:443?security=tls&sni=example.com&type=tcp#$id",
        configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""",
        subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
    )

    @Test
    fun keystoreBackedStorePersistsAcrossRestartAndRespectsReset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        IsolatedStorageFixture.requireIsolated(context)
        val dir = File(context.noBackupFilesDir, "test_adaptive_history_store").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val keyProvider = AndroidKeystoreHistoryKeyProvider()
            val store1 = StrategyHistoryStore(dir, keyProvider = keyProvider)
            val profile = testProfile("pB", "203.0.113.20")
            val settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
            val hint = NetworkHint.fromLinkSnapshot(
                AdaptiveLinkSnapshot(
                    registrationEpoch = 1L,
                    linkEpoch = 1L,
                    networkHandle = 1L,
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
                        addresses = setOf("192.0.2.10"),
                        dnsServers = setOf("8.8.8.8"),
                        privateDnsActive = false,
                        privateDnsServerName = null,
                        hasDefaultIpv4Route = true,
                        hasDefaultIpv6Route = false,
                        mtu = 1500,
                    ),
                ),
                allowCarrierHint = false,
            )!!

            val recorded = store1.recordConfirmedSuccess(
                profile = profile,
                settings = settings,
                hint = hint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            )
            assertTrue(recorded)

            // Simulate process restart with new StrategyHistoryStore instance.
            val store2 = StrategyHistoryStore(dir, keyProvider = AndroidKeystoreHistoryKeyProvider())
            val ranks = store2.computeHistoryRanks(listOf(profile), settings, hint, 1L)
            assertEquals(1, ranks.size)

            // Reset clears file and prevents stale gen-1 write from resurrecting.
            assertTrue(store2.clearAndAdvanceReset(2L))
            assertTrue(store2.computeHistoryRanks(listOf(profile), settings.copy(adaptiveResetGeneration = 2L), hint, 2L).isEmpty())
            assertFalse(
                store2.recordConfirmedSuccess(
                    profile = profile,
                    settings = settings,
                    hint = hint,
                    engine = EngineKind.XRAY,
                    strategy = StrategyId.BASE,
                    latencyMs = 150L,
                    expectedResetGeneration = 1L,
                    readLatestResetGeneration = { 1L },
                    readRememberEnabled = { true },
                ),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun promoterProtectsManualSelectionOfCWhenBSucceeds() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (pA, pB, pC) = IsolatedStorageFixture.seedSyntheticLibrary(context) {
            val a = testProfile("pA", "203.0.113.1")
            val b = testProfile("pB", "203.0.113.2")
            val c = testProfile("pC", "203.0.113.3")
            IsolatedStorageFixture.SyntheticLibrarySeed(
                profiles = listOf(a, b, c),
                selectedProfileId = a.id,
                settings = AppSettings(
                    selectedProfileId = a.id,
                    adaptiveRecovery = true,
                    autoFailoverEnabled = true,
                ),
                payload = Triple(a, b, c),
            )
        }

        // Enable adaptive policy via normal settings update (seedSyntheticLibrary uses replacementSettings
        // which intentionally resets adaptiveRecovery like backup restore).
        NullSpaceStorage.updateSettings(context) {
            it.copy(adaptiveRecovery = true, autoFailoverEnabled = true)
        }

        // User manually selects C while B is confirming.
        NullSpaceStorage.selectProfile(context, pC.id)

        val promoted = AdaptiveProfilePromoter.promoteIfUnchanged(
            context = context,
            expectedSelectedProfileId = pA.id,
            expectedSourceFingerprint = AdaptiveHmac.profileFingerprint(pA),
            activeProfileId = pB.id,
            expectedActiveFingerprint = AdaptiveHmac.profileFingerprint(pB),
        )
        assertFalse(promoted)
        assertEquals(pC.id, NullSpaceStorage.readSettings(context).selectedProfileId)

        // When user did not change selection from C, promoting B succeeds.
        val promotedFromC = AdaptiveProfilePromoter.promoteIfUnchanged(
            context = context,
            expectedSelectedProfileId = pC.id,
            expectedSourceFingerprint = AdaptiveHmac.profileFingerprint(pC),
            activeProfileId = pB.id,
            expectedActiveFingerprint = AdaptiveHmac.profileFingerprint(pB),
        )
        assertTrue(promotedFromC)
        assertEquals(pB.id, NullSpaceStorage.readSettings(context).selectedProfileId)
    }
}
