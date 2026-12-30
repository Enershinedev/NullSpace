package com.mirage.vpn.ui

import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.BackupManager
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.ServerSelectionMode
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.adaptiveStatusSubtitle
import com.mirage.vpn.data.canOfferDirectInternetCheck
import com.mirage.vpn.data.connectionStageNotice
import com.mirage.vpn.data.diagnosticDeferralNotice
import com.mirage.vpn.data.formatApproximateRetryWindow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ux10dOutageAndCompatTest {
    private val running = VpnStatusSnapshot(
        state = VpnConnectionState.RUNNING,
        socksPort = 10808,
        updatedAtMs = 1_000L,
    )

    @Test
    fun connectionStageNoticeDistinguishesAllFourStatesAndDegraded() {
        val held = running.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
            trafficHeld = true,
            socksPort = 0,
        )
        assertEquals("Трафик удерживается", held.connectionStageNotice(1_001L))
        assertEquals("Трафик удерживается", running.copy(socksPort = 0).connectionStageNotice(1_001L))

        val offline = running.copy(health = ConnectionHealth.OFFLINE)
        assertEquals("Ожидание сети", offline.connectionStageNotice(1_001L))

        for (reason in listOf(AdaptiveReason.NO_LINK, AdaptiveReason.ROUTE_UNKNOWN, AdaptiveReason.IDLE)) {
            val waitLink = running.copy(
                health = ConnectionHealth.HEALTHY,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.WAIT_LINK,
                adaptiveReason = reason,
            )
            assertEquals("Ожидание сети ($reason)", "Ожидание сети", waitLink.connectionStageNotice(1_001L))
        }

        assertEquals(
            "Проверяем резерв",
            running.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.SEARCH).connectionStageNotice(1_001L),
        )
        assertEquals(
            "Проверяем резерв",
            running.copy(adaptiveActive = true, adaptivePhase = AdaptivePhase.VERIFY).connectionStageNotice(1_001L),
        )
        assertEquals(
            "Проверяем резерв",
            running.copy(health = ConnectionHealth.SWITCHING).connectionStageNotice(1_001L),
        )

        assertEquals(
            "Связь подтверждена",
            running.copy(health = ConnectionHealth.HEALTHY, diagnosticStateName = "HEALTHY").connectionStageNotice(1_001L),
        )
        assertEquals(
            "Связь подтверждена",
            running.copy(health = ConnectionHealth.RESTORED, diagnosticStateName = "").connectionStageNotice(1_001L),
        )
        assertNull(
            running.copy(health = ConnectionHealth.HEALTHY, diagnosticStateName = "PARTIAL").connectionStageNotice(1_001L),
        )
        assertNull(
            running.copy(health = ConnectionHealth.HEALTHY, diagnosticStateName = "DEGRADED").connectionStageNotice(1_001L),
        )
        assertNull(running.copy(state = VpnConnectionState.STOPPED).connectionStageNotice(1_001L))
    }

    @Test
    fun canOfferDirectInternetCheckMatchesContract() {
        val allowed = listOf(
            ConnectionHealth.UNVERIFIED,
            ConnectionHealth.PROBE_ERROR,
            ConnectionHealth.PATH_UNAVAILABLE,
            ConnectionHealth.SERVER_DOWN,
            ConnectionHealth.EXHAUSTED,
        )
        for (health in allowed) {
            assertTrue(
                "Expected true for $health",
                running.copy(health = health, socksPort = 10808, trafficHeld = false).canOfferDirectInternetCheck(1_001L),
            )
        }

        assertFalse(running.copy(health = ConnectionHealth.PROBE_ERROR, trafficHeld = true).canOfferDirectInternetCheck(1_001L))
        assertFalse(running.copy(health = ConnectionHealth.PROBE_ERROR, socksPort = 0).canOfferDirectInternetCheck(1_001L))
        assertFalse(running.copy(health = ConnectionHealth.OFFLINE, socksPort = 10808).canOfferDirectInternetCheck(1_001L))
        assertFalse(running.copy(health = ConnectionHealth.HEALTHY, socksPort = 10808).canOfferDirectInternetCheck(1_001L))
        assertFalse(
            running.copy(state = VpnConnectionState.STOPPED, health = ConnectionHealth.PROBE_ERROR, socksPort = 10808)
                .canOfferDirectInternetCheck(1_001L),
        )
    }

    @Test
    fun approximateRetryWindowAndDiagnosticDeferralNoticeHaveNoSecondCountdown() {
        assertNull(formatApproximateRetryWindow(0L, 1_000L))
        assertNull(formatApproximateRetryWindow(10_000L, -1L))
        assertNull(formatApproximateRetryWindow(10_000L, 10_000L))
        assertNull(formatApproximateRetryWindow(9_000L, 10_000L))

        assertEquals("меньше минуты", formatApproximateRetryWindow(10_000L + 44_000L, 10_000L))
        assertEquals("около 1 мин", formatApproximateRetryWindow(10_000L + 45_000L, 10_000L))
        assertEquals("около 1 мин", formatApproximateRetryWindow(10_000L + 89_000L, 10_000L))
        assertEquals("около 2 мин", formatApproximateRetryWindow(10_000L + 90_000L, 10_000L))
        assertEquals("около 3 мин", formatApproximateRetryWindow(10_000L + 170_000L, 10_000L))

        val backoff = running.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.BACKOFF,
            nextRetryAtElapsedMs = 10_000L + 170_000L,
        )
        assertNull(backoff.adaptiveStatusSubtitle(10_000L))
        val backoffNotice = backoff.diagnosticDeferralNotice(10_000L)
        assertEquals("Отсрочка · Нет доступного резерва (повтор: около 3 мин)", backoffNotice)
        assertFalse(backoffNotice!!.contains(" с"))

        val held = running.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
            trafficHeld = true,
            socksPort = 0,
            nextRetryAtElapsedMs = 10_000L + 20_000L,
        )
        assertNull(held.adaptiveStatusSubtitle(10_000L))
        assertEquals(
            "Отсрочка · Трафик удерживается до проверки резерва (повтор: меньше минуты)",
            held.diagnosticDeferralNotice(10_000L),
        )

        val waitLink = running.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WAIT_LINK,
            adaptiveReason = AdaptiveReason.ROUTE_UNKNOWN,
        )
        assertEquals("Поиск резерва ждёт подтверждения маршрута", waitLink.adaptiveStatusSubtitle(10_000L))
        assertEquals("Отсрочка · Ожидание подтверждения маршрута", waitLink.diagnosticDeferralNotice(10_000L))

        val expiredWatch = running.copy(
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WATCH,
            nextRetryAtElapsedMs = 9_000L,
        )
        assertNull(expiredWatch.diagnosticDeferralNotice(10_000L))
    }

    @Test
    fun legacy110SettingsMigrateWithSafeDefaults() {
        val legacyJson = JSONObject()
            .put("mtu", 1320)
            .put("dnsServer", "9.9.9.9")
            .put("dnsCustomSet", true)
            .put("ipv6Enabled", true)
            .put("bypassLan", false)
            .put("selectedProfileId", "legacy-node-1")
            .put("excludedApps", JSONArray(listOf("com.example.bank")))
            .put("splitTunnelMode", SplitTunnelMode.EXCLUDE.name)
            .put("checkIntervalSec", 30)

        val (settings, _) = LibraryJsonCodec.parseSettings(
            obj = legacyJson,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = true,
        )
        assertEquals(ServerSelectionMode.MANUAL, settings.selectionMode)
        assertEquals("legacy-node-1", settings.selectedProfileId)
        assertFalse(settings.adaptiveRecovery)
        assertTrue(settings.hy2ViaXray)
        assertEquals(1320, settings.mtu)
        assertEquals("9.9.9.9", settings.dnsServer)
        assertTrue(settings.ipv6Enabled)
        assertFalse(settings.bypassLan)
        assertTrue(settings.splitTunnelEnabled)
        assertEquals(setOf("com.example.bank"), settings.excludedApps)
        assertEquals(30, settings.checkIntervalSec)
    }

    @Test
    fun backup110RestoresThroughBackupManager() {
        val validVlessConfig = JSONObject()
            .put("inbounds", JSONArray())
            .put(
                "outbounds",
                JSONArray().put(
                    JSONObject()
                        .put("protocol", "vless")
                        .put("tag", "proxy")
                        .put(
                            "settings",
                            JSONObject().put(
                                "vnext",
                                JSONArray().put(
                                    JSONObject()
                                        .put("address", "198.51.100.10")
                                        .put("port", 443)
                                        .put(
                                            "users",
                                            JSONArray().put(
                                                JSONObject()
                                                    .put("id", "11111111-2222-3333-4444-555555555555")
                                                    .put("encryption", "none"),
                                            ),
                                        ),
                                ),
                            ),
                        ),
                ),
            )
            .toString()

        val legacyBackup = JSONObject()
            .put("backupVersion", BackupManager.BACKUP_VERSION)
            .put("exportedAtMs", 1_700_000_000_000L)
            .put(
                "settings",
                JSONObject()
                    .put("mtu", 1280)
                    .put("dnsServer", "1.1.1.1")
                    .put("dnsCustomSet", true)
                    .put("selectedProfileId", "p-110")
                    .put("excludedApps", JSONArray(listOf("com.example.bypass")))
                    .put("splitTunnelMode", SplitTunnelMode.EXCLUDE.name),
            )
            .put(
                "subscriptions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "sub-110")
                        .put("name", "Legacy Sub")
                        .put("url", "https://example.invalid/sub")
                        .put("isManual", false),
                ),
            )
            .put(
                "profiles",
                JSONArray().put(
                    JSONObject()
                        .put("id", "p-110")
                        .put("name", "Legacy Node")
                        .put("protocol", ProfileProtocol.VLESS.name)
                        .put("address", "198.51.100.10")
                        .put("port", 443)
                        .put("rawUri", "vless://11111111-2222-3333-4444-555555555555@198.51.100.10:443?encryption=none#Legacy")
                        .put("configJson", validVlessConfig)
                        .put("subscriptionId", "sub-110"),
                ),
            )
            .toString()

        val parsed = BackupManager.parseBackupJson(legacyBackup).getOrThrow()
        assertEquals(ServerSelectionMode.MANUAL, parsed.settings.selectionMode)
        assertEquals("p-110", parsed.settings.selectedProfileId)
        assertFalse(parsed.settings.adaptiveRecovery)
        assertTrue(parsed.settings.hy2ViaXray)
        assertEquals(1280, parsed.settings.mtu)
        assertTrue(parsed.settings.splitTunnelEnabled)
        assertEquals(1, parsed.subscriptions.size)
        assertEquals(1, parsed.profiles.size)
        assertEquals("p-110", parsed.profiles.single().id)
    }

    @Test
    fun corruptedOptionalSettingsFieldsFallbackWithoutResettingOtherSettings() {
        val corrupted = JSONObject()
            .put("mtu", 1360)
            .put("dnsServer", "8.8.8.8")
            .put("dnsCustomSet", true)
            .put("ipv6Enabled", true)
            .put("selectedProfileId", "keep-me")
            .put("selectionMode", "INVALID")
            .put("checkIntervalSec", "oops")
            .put("adaptiveResetGeneration", "bad")
            .put("adaptiveRecovery", "not-a-bool")
            .put("autoSelectGroupId", 12345)

        val (settings, _) = LibraryJsonCodec.parseSettings(
            obj = corrupted,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = true,
        )
        assertEquals(ServerSelectionMode.MANUAL, settings.selectionMode)
        assertEquals(15, settings.checkIntervalSec)
        assertEquals(0L, settings.adaptiveResetGeneration)
        assertFalse(settings.adaptiveRecovery)
        assertNull(settings.autoSelectGroupId)
        // Unrelated valid fields must remain intact.
        assertEquals(1360, settings.mtu)
        assertEquals("8.8.8.8", settings.dnsServer)
        assertTrue(settings.dnsCustomSet)
        assertTrue(settings.ipv6Enabled)
        assertEquals("keep-me", settings.selectedProfileId)
    }
}
