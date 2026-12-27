package com.mirage.vpn.core

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionFetcher
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NetworkPolicyIntegrationTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val folder = TemporaryFolder(app.cacheDir)
    private val isolated = object : ContextWrapper(app) {
        override fun getFilesDir(): File = folder.root
        override fun getNoBackupFilesDir(): File = folder.root
    }

    @Test fun oldSettingsDropOnlyRetiredKey() {
        val file = folder.newFile("settings.json")
        file.writeText("""{"bypassRu":true,"mtu":1350,"excludedApps":["com.example.bank"],"custom":42}""")
        val first = NullSpaceStorage.readSettings(isolated)
        assertEquals(1350, first.mtu)
        assertTrue(first.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.EXCLUDE, first.splitTunnelMode)
        assertEquals(setOf("com.example.bank"), first.excludedApps)
        val migrated = JSONObject(file.readText())
        assertFalse(migrated.has("bypassRu"))
        assertEquals(42, migrated.getInt("custom"))
        assertEquals(1, migrated.getJSONArray("excludedApps").length())
        assertEquals("com.example.bank", migrated.getJSONArray("excludedApps").getString(0))
        val reread = NullSpaceStorage.readSettings(isolated)
        assertEquals(1350, reread.mtu)
        assertTrue(reread.splitTunnelEnabled)
        assertEquals(setOf("com.example.bank"), reread.excludedApps)
    }

    @Test fun heldTunAndQueuedStartDeferRefreshBeforeOpeningAnyUrl() {
        fun assertDeferred() {
            // Intentionally invalid. A direct fetch would fail in URL parsing instead.
            val error = runCatching { SubscriptionFetcher.fetchAndParse("invalid", isolated) }.exceptionOrNull()
            assertTrue(error is IllegalStateException && error.message.orEmpty().contains("отложено"))
        }
        NullSpaceStorage.saveVpnState(
            isolated,
            VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = "held_p1",
                servicePid = android.os.Process.myPid(),
                operationId = 1L,
                socksPort = 0,
            ),
        )
        assertDeferred()
        NullSpaceStorage.saveVpnState(isolated, VpnStatusSnapshot())
        folder.newFile("vpn.command").writeText("start:${android.os.SystemClock.elapsedRealtimeNanos()}")
        assertDeferred()
    }
}
