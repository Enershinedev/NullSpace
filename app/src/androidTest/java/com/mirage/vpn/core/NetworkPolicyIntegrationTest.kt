package com.mirage.vpn.core

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.NullSpaceStorage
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
        file.writeText("""{"bypassRu":true,"mtu":1350,"custom":42}""")
        assertEquals(1350, NullSpaceStorage.readSettings(isolated).mtu)
        val migrated = JSONObject(file.readText())
        assertFalse(migrated.has("bypassRu"))
        assertEquals(42, migrated.getInt("custom"))
        assertEquals(1350, NullSpaceStorage.readSettings(isolated).mtu)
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
        folder.newFile("vpn.command").writeText("start:123")
        assertDeferred()
    }
}
