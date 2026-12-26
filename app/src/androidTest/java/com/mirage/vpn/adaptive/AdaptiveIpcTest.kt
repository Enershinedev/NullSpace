package com.mirage.vpn.adaptive

import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AdaptiveLibraryStamp
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdaptiveIpcTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun intentRoundTripMatchesDiskAndRejectsUnknownEnumsWithoutSecrets() {
        val snapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            profileName = "TestNode",
            engineName = "Xray",
            socksPort = 10808,
            servicePid = 4321,
            updatedAtMs = 12_345L,
            operationId = 7L,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.SEARCH,
            adaptiveReason = AdaptiveReason.PATH_FAILURE,
            strategy = StrategyId.BASE,
            attemptCount = 2,
            nextRetryAtElapsedMs = 88_000L,
            trafficHeld = false,
        )

        val intent = VpnIpc.buildStateChangedIntent(context.packageName, snapshot)
        val parsed = checkNotNull(VpnIpc.parseSnapshotWithMeta(intent))
        assertFalse(parsed.requiresRefresh)
        assertEquals(snapshot, parsed.snapshot)

        val extras = checkNotNull(intent.extras)
        val adaptiveKeys = extras.keySet().filter { "adaptive" in it || "traffic_held" in it }
        assertEquals(7, adaptiveKeys.size)
        for (key in adaptiveKeys) {
            val value = extras.get(key)?.toString().orEmpty()
            assertFalse("Unexpected secret in $key", value.contains("://") || value.contains("password"))
        }

        val unknownIntent = Intent(intent).putExtra("extra_adaptive_phase", "UNKNOWN_FUTURE")
        val unknownParsed = checkNotNull(VpnIpc.parseSnapshotWithMeta(unknownIntent))
        assertTrue(unknownParsed.requiresRefresh)
        assertEquals(AdaptivePhase.OFF, unknownParsed.snapshot.adaptivePhase)
        assertEquals(StrategyId.BASE, unknownParsed.snapshot.strategy)
        assertFalse(unknownParsed.snapshot.adaptiveActive)
        assertEquals(0L, unknownParsed.snapshot.nextRetryAtElapsedMs)
    }

    @Test
    fun storageStampTracksLibraryMutationsButIgnoresVpnStateWrites() {
        val baseSettings = AppSettings(selectedProfileId = "adaptive_ipc_base_p0")
        val baseProfile = VpnProfile(
            id = "adaptive_ipc_base_p0",
            name = "BaseSynthetic",
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.10",
            port = 443,
            rawUri = "",
            configJson = "{}",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        )
        IsolatedStorageFixture.seedSyntheticLibrary(context) {
            IsolatedStorageFixture.SyntheticLibrarySeed(
                profiles = listOf(baseProfile),
                selectedProfileId = baseProfile.id,
                settings = baseSettings,
                payload = Unit,
            )
        }

        val initial = NullSpaceStorage.readLibraryWithStamp(context)
        assertNotNull(initial.stamp)

        NullSpaceStorage.saveVpnState(
            context,
            VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 10808,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.WATCH,
            ),
        )
        val afterVpnWrite = NullSpaceStorage.readLibraryStamp(context)
        assertEquals(initial.stamp, afterVpnWrite)

        val profile = VpnProfile(
            id = "adaptive_ipc_test_p1",
            name = "Test",
            protocol = ProfileProtocol.VLESS,
            address = "198.51.100.1",
            port = 443,
            rawUri = "",
            configJson = "{}",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        )
        NullSpaceStorage.editLibrary(context) { cur ->
            cur.copy(
                subscriptions = if (cur.subscriptions.any { it.id == SubscriptionGroup.MANUAL_GROUP_ID }) {
                    cur.subscriptions
                } else {
                    cur.subscriptions + SubscriptionGroup.manualGroup()
                },
                profiles = cur.profiles.filterNot { it.id == profile.id } + profile,
                selectedProfileId = profile.id,
            )
        }
        val afterLibraryEdit = NullSpaceStorage.readLibraryStamp(context)
        assertNotNull(afterLibraryEdit)
        assertNotEquals(initial.stamp, afterLibraryEdit)

        val historyFile = File(context.noBackupFilesDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME)
        historyFile.writeText("""{"v":1,"reset":3,"entries":[]}""")
        NullSpaceStorage.saveSettings(
            context,
            baseSettings.copy(adaptiveRecovery = true, adaptiveResetGeneration = 3L),
        )
        val stampBeforeRestore = NullSpaceStorage.readLibraryStamp(context)
        val trustedMinBefore = com.mirage.vpn.vpn.adaptive.StrategyHistoryStore(context.noBackupFilesDir)
            .readTrustedMinGeneration()
            .getOrDefault(0L)
        val expectedResetGen = maxOf(3L, trustedMinBefore) + 1L
        NullSpaceStorage.editLibrary(
            context,
            replacementSettings = baseSettings.copy(adaptiveRecovery = true),
        ) {
            LibraryState(initial.subscriptions, initial.profiles, initial.settings.selectedProfileId)
        }
        val restored = NullSpaceStorage.readSettings(context)
        assertFalse(restored.adaptiveRecovery)
        assertEquals(expectedResetGen, restored.adaptiveResetGeneration)
        assertFalse(historyFile.exists())
        assertNotEquals(stampBeforeRestore, NullSpaceStorage.readLibraryStamp(context))
    }
}
