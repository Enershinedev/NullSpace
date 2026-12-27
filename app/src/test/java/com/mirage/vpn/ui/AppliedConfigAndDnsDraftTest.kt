package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.vpn.VpnStateSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppliedConfigAndDnsDraftTest {

    @Test
    fun appliedConfigDigestTracksAllTunnelSettingsWithoutLeakingRawValues() {
        val base = AppSettings(
            mtu = 1240,
            dnsServer = NetworkValidators.DEFAULT_DNS_STRING,
            ipv6Enabled = false,
            bypassLan = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.example.alpha", "com.example.beta"),
            allowedApps = setOf("com.example.gamma"),
            hy2ViaXray = true,
        )
        val baseDigest = base.appliedTunnelConfigDigest()
        assertTrue(baseDigest.startsWith("tc1:"))
        // Digest must never expose package names or raw DNS strings.
        assertFalse(baseDigest.contains("com.example"))
        assertFalse(baseDigest.contains("1.1.1.1"))

        // Order of app sets and whitespace in DNS do not change canonical digest.
        val equivalent = base.copy(
            dnsServer = "1.1.1.1,8.8.8.8",
            excludedApps = setOf("com.example.beta", "com.example.alpha"),
        )
        assertEquals(baseDigest, equivalent.appliedTunnelConfigDigest())

        // Every tunnel-affecting field changes the digest.
        assertNotEquals(baseDigest, base.copy(mtu = 1300).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(dnsServer = "9.9.9.9").appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(ipv6Enabled = true).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(bypassLan = false).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(splitTunnelEnabled = true).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(splitTunnelMode = SplitTunnelMode.INCLUDE).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(excludedApps = setOf("com.example.alpha")).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(allowedApps = setOf("com.example.gamma", "com.example.delta")).appliedTunnelConfigDigest())
        assertNotEquals(baseDigest, base.copy(hy2ViaXray = false).appliedTunnelConfigDigest())

        // Unrelated settings must NOT change the digest.
        val unrelated = base.copy(
            accent = 2,
            amoled = true,
            favoritesCollapsed = true,
            autoConnectOnBoot = true,
            monitorEnabled = false,
            notifyLoss = false,
            notifyRecovery = false,
            checkIntervalSec = 60,
            adaptiveMonitoring = true,
            qualityDiagnosticsEnabled = true,
            autoUpdateEnabled = true,
            autoUpdateMode = AutoUpdateMode.DAILY_TIME,
            autoUpdateIntervalMinutes = 720,
            selectedProfileId = "p2",
        )
        assertEquals(baseDigest, unrelated.appliedTunnelConfigDigest())
    }

    @Test
    fun newViewModelDetectsChangedMtuRevertFailedAndSuccessfulRestartAndLegacyIpc() {
        val appliedSettings = AppSettings(mtu = 1240, dnsServer = "1.1.1.1, 8.8.8.8")
        val liveSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            mtu = 1240,
            socksPort = 10808,
            appliedConfigDigest = appliedSettings.appliedTunnelConfigDigest(),
        )

        // Fresh ViewModel after process recreation with changed MTU on disk.
        val modifiedSettings = appliedSettings.copy(mtu = 1320)
        assertTrue(VpnStateSync.needsVpnReconnect(liveSnapshot, modifiedSettings))

        // Reverting MTU back to actually running configuration clears reconnect requirement.
        assertFalse(VpnStateSync.needsVpnReconnect(liveSnapshot, appliedSettings))

        // Failed restart that holds old TUN keeps old appliedConfigDigest -> still needs reconnect.
        val heldAfterFailedRestart = liveSnapshot.copy(
            socksPort = 0,
            errorMessage = "Трафик заблокирован. Ошибка запуска",
        )
        assertTrue(VpnStateSync.needsVpnReconnect(heldAfterFailedRestart, modifiedSettings))

        // Successful restart publishes new appliedConfigDigest -> clears reconnect requirement.
        val restartedSnapshot = liveSnapshot.copy(
            mtu = 1320,
            operationId = 2L,
            appliedConfigDigest = modifiedSettings.appliedTunnelConfigDigest(),
        )
        assertFalse(VpnStateSync.needsVpnReconnect(restartedSnapshot, modifiedSettings))

        // Failover and adaptive reconnect checks remain preserved.
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                restartedSnapshot.copy(failoverActive = false),
                modifiedSettings.copy(autoFailoverEnabled = true),
            ),
        )
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                restartedSnapshot.copy(adaptiveActive = false, strategy = StrategyId.BASE),
                modifiedSettings.copy(adaptiveRecovery = true),
                featureEnabled = true,
            ),
        )

        // Legacy IPC / disk snapshot without appliedConfigDigest falls back to MTU + fallback flag.
        val legacySnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            mtu = 1240,
            socksPort = 10808,
            appliedConfigDigest = null,
        )
        assertTrue(VpnStateSync.needsVpnReconnect(legacySnapshot, modifiedSettings))
        assertFalse(VpnStateSync.needsVpnReconnect(legacySnapshot, appliedSettings))
        assertTrue(VpnStateSync.needsVpnReconnect(legacySnapshot, appliedSettings, fallbackConfigChanged = true))

        // Codec & IPC round-trip preserve appliedConfigDigest and accept legacy snapshots without it.
        val jsonWithDigest = LibraryJsonCodec.serializeVpnState(restartedSnapshot)
        assertEquals(restartedSnapshot.appliedConfigDigest, LibraryJsonCodec.parseVpnState(jsonWithDigest).appliedConfigDigest)

        val legacyJson = LibraryJsonCodec.serializeVpnState(legacySnapshot).apply { remove("appliedConfigDigest") }
        assertNull(LibraryJsonCodec.parseVpnState(legacyJson).appliedConfigDigest)

        val ipcParsed = VpnIpc.parseSnapshotFields(
            VpnIpc.RawVpnSnapshotFields(
                stateName = VpnConnectionState.RUNNING.name,
                mtu = 1320,
                socksPort = 10808,
                appliedConfigDigest = restartedSnapshot.appliedConfigDigest,
            ),
        )!!
        assertEquals(restartedSnapshot.appliedConfigDigest, ipcParsed.snapshot.appliedConfigDigest)

        val ipcLegacy = VpnIpc.parseSnapshotFields(
            VpnIpc.RawVpnSnapshotFields(
                stateName = VpnConnectionState.RUNNING.name,
                mtu = 1240,
                socksPort = 10808,
                appliedConfigDigest = null,
            ),
        )!!
        assertNull(ipcLegacy.snapshot.appliedConfigDigest)
    }

    @Test
    fun dnsDraftRejectsPartialAndEmptyOnDebounceDoneRotationAndLeaveScreen() {
        val controller = DnsDraftController(initialDns = NetworkValidators.DEFAULT_DNS_STRING)
        val committed = mutableListOf<DnsCommitPayload>()

        // Partial DNS input: never commits on debounce (450 ms) or Done.
        controller.onInputChanged("9.9.9.")
        assertFalse(controller.isValid)
        controller.onDebounceElapsed()?.let(committed::add)
        controller.onDone()?.let(committed::add)
        assertTrue(committed.isEmpty())

        // Rotation preserves draft without writing to storage.
        controller.onLeaveScreen(isConfigurationChange = true)?.let(committed::add)
        assertTrue(committed.isEmpty())
        assertEquals("9.9.9.", controller.draft)

        // Empty input: never commits on debounce, Done, or real screen leave; leaving reverts draft to confirmed.
        controller.onInputChanged("   ")
        assertFalse(controller.isValid)
        controller.onDebounceElapsed()?.let(committed::add)
        controller.onDone()?.let(committed::add)
        controller.onLeaveScreen(isConfigurationChange = false)?.let(committed::add)
        assertTrue(committed.isEmpty())
        assertEquals(NetworkValidators.DEFAULT_DNS_STRING, controller.draft)

        // Valid input commits on debounce (450 ms) and normalizes spacing.
        controller.onInputChanged("9.9.9.9,1.1.1.1")
        assertTrue(controller.isValid)
        val validCommit = controller.onDebounceElapsed()
        assertEquals(DnsCommitPayload("9.9.9.9, 1.1.1.1", dnsCustomSet = true), validCommit)
        controller.syncFromConfirmed(validCommit!!.dnsServer)

        // Explicit reset returns to default DNS with dnsCustomSet = false.
        val resetCommit = controller.resetToDefault()
        assertEquals(DnsCommitPayload(NetworkValidators.DEFAULT_DNS_STRING, dnsCustomSet = false), resetCommit)
        assertEquals(NetworkValidators.DEFAULT_DNS_STRING, controller.draft)
    }

    @Test
    fun dnsDraftDebounceRespects450msAndSaveFailureRestoresConfirmedSettings() = runBlocking {
        val edits = SettingsEdits()
        val initial = AppSettings(dnsServer = NetworkValidators.DEFAULT_DNS_STRING)
        edits.confirm(initial)
        val controller = DnsDraftController(initial.dnsServer)
        val writes = mutableListOf<String>()

        // Simulate 450 ms debounce with valid input vs partial input.
        controller.onInputChanged("8.8.8.")
        var debounceJob = launch {
            delay(DnsDraftController.DEBOUNCE_MS)
            controller.onDebounceElapsed()?.let { writes.add(it.dnsServer) }
        }
        debounceJob.join()
        assertTrue("Partial DNS must not be written after 450 ms", writes.isEmpty())

        controller.onInputChanged("9.9.9.9")
        debounceJob = launch {
            delay(DnsDraftController.DEBOUNCE_MS)
            controller.onDebounceElapsed()?.let { payload ->
                val updated = edits.value.copy(dnsServer = payload.dnsServer, dnsCustomSet = payload.dnsCustomSet)
                val rev = edits.stage(updated)
                val result = edits.save(rev) { throw IOException("disk full") }
                if (result.isFailure) {
                    controller.syncFromConfirmed(edits.confirmed.dnsServer, force = true)
                } else {
                    writes.add(payload.dnsServer)
                }
            }
        }
        debounceJob.join()

        assertTrue("Save failure must set saveFailed", edits.saveFailed)
        assertEquals("Confirmed DNS must stay unchanged on save failure", initial.dnsServer, edits.confirmed.dnsServer)
        assertEquals("Draft must revert to confirmed DNS on save failure", initial.dnsServer, controller.draft)
        assertTrue(writes.isEmpty())

        edits.acknowledgeFailure()
        assertFalse(edits.saveFailed)
    }

    @Test
    fun n07_staleSuccessOrFailureOrUnrelatedErrorNeverOverwritesNewerDnsDraftAndAvoidsDuplicateCommit() {
        val controller = DnsDraftController(NetworkValidators.DEFAULT_DNS_STRING)

        // Вводим валидный A и отправляем после 450 мс
        controller.onInputChanged("9.9.9.9")
        val commitA = controller.onDebounceElapsed()
        assertEquals(DnsCommitPayload("9.9.9.9", dnsCustomSet = true), commitA)
        val revA = controller.lastSubmittedEditRevision

        // Повторный Done или уход с экрана для той же ревизии A не создаёт вторую запись
        assertNull(controller.onDone())
        assertNull(controller.onLeaveScreen(isConfigurationChange = false))

        // Пока запись A в полёте, пользователь начинает вводить черновик B
        controller.onInputChanged("8.8.4.")
        assertEquals("8.8.4.", controller.draft)

        // Возвращается success(A) -> подтверждённый DNS обновился, но черновик B не затёрт!
        controller.onCommitResult(revA, "9.9.9.9", success = true)
        assertEquals("8.8.4.", controller.draft)

        // Ошибка несвязанной настройки (syncFromConfirmed force=false) не стирает B
        controller.syncFromConfirmed("9.9.9.9", force = false)
        assertEquals("8.8.4.", controller.draft)

        // Дописываем B до валидного адреса, отправляем, затем приходит failure(A) — B сохранён
        controller.onInputChanged("8.8.4.4")
        val commitB = controller.onDebounceElapsed()
        assertEquals(DnsCommitPayload("8.8.4.4", dnsCustomSet = true), commitB)
        val revB = controller.lastSubmittedEditRevision
        controller.onCommitResult(revA, "9.9.9.9", success = false)
        assertEquals("8.8.4.4", controller.draft)

        // Подтверждение B
        controller.onCommitResult(revB, "8.8.4.4", success = true)
        assertEquals("8.8.4.4", controller.draft)
        assertFalse(controller.isDirty)

        // Явное восстановление другой библиотеки (force = true) обновляет черновик
        controller.onInputChanged("77.88.8.")
        controller.syncFromConfirmed("1.1.1.1, 8.8.8.8", force = true)
        assertEquals("1.1.1.1, 8.8.8.8", controller.draft)
    }

    @Test
    fun d15_appliedProfileDigestSurvivesUiRecreationAndHandlesRenameRestoreBackupAndDelete() {
        val baseJson = """{"remarks":"Old","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""
        val renamedJson = """{"remarks":"New","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""
        val changedPortJson = """{"remarks":"Old","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.10","port":8443,"users":[{"id":"11111111-1111-1111-1111-111111111111"}]}]}}]}"""

        val settings = AppSettings(selectedProfileId = "p1", hy2ViaXray = false)
        val profileA = com.mirage.vpn.data.VpnProfile(
            id = "p1",
            name = "Old",
            protocol = com.mirage.vpn.data.ProfileProtocol.XRAY_JSON,
            address = "198.51.100.10",
            port = 443,
            rawUri = "",
            configJson = baseJson,
        )
        val runningA = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            appliedConfigDigest = settings.appliedTunnelConfigDigest(),
            appliedProfileDigest = profileA.connectionConfigDigest(settings.hy2ViaXray),
            mtu = settings.mtu,
            socksPort = 10808,
        )

        // Round-trip через LibraryJsonCodec (имитация пересоздания ViewModel / гибели процесса UI)
        val restoredSnapshot = com.mirage.vpn.data.LibraryJsonCodec.parseVpnState(
            com.mirage.vpn.data.LibraryJsonCodec.serializeVpnState(runningA),
        )
        assertEquals(runningA.appliedProfileDigest, restoredSnapshot.appliedProfileDigest)

        // 1. Восстановлена конфигурация B с тем же ID и прежними настройками туннеля -> требуется переподключение
        val profileB = profileA.copy(port = 8443, configJson = changedPortJson)
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                snapshot = restoredSnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = false,
                profiles = listOf(profileB),
            ),
        )

        // 2. Безвредное переименование / remarks / избранное -> переподключение НЕ требуется
        val profileRenamed = profileA.copy(name = "Renamed", isFavorite = true, configJson = renamedJson)
        assertFalse(
            VpnStateSync.needsVpnReconnect(
                snapshot = restoredSnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = false,
                profiles = listOf(profileRenamed),
            ),
        )

        // 3. Возврат старой конфигурации A -> переподключение НЕ требуется
        assertFalse(
            VpnStateSync.needsVpnReconnect(
                snapshot = restoredSnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = false,
                profiles = listOf(profileA),
            ),
        )

        // 4. Удалённый профиль / пустая библиотека -> требуется переподключение
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                snapshot = restoredSnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = false,
                profiles = emptyList(),
            ),
        )

        // 5. Временно работающий резерв (profileId = "backup", selectedProfileId = "p1")
        val backupProfile = profileA.copy(id = "backup", address = "198.51.100.20")
        val runningBackup = runningA.copy(
            profileId = "backup",
            appliedProfileDigest = backupProfile.connectionConfigDigest(settings.hy2ViaXray),
        )
        assertFalse(
            VpnStateSync.needsVpnReconnect(
                snapshot = runningBackup,
                confirmedSettings = settings,
                profiles = listOf(profileB, backupProfile),
            ),
        )
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                snapshot = runningBackup,
                confirmedSettings = settings,
                profiles = listOf(profileA, backupProfile.copy(port = 9443, configJson = changedPortJson)),
            ),
        )

        // 6. Старый IPC без appliedConfigDigest и appliedProfileDigest сохраняет совместимость
        val legacySnapshot = runningA.copy(appliedConfigDigest = null, appliedProfileDigest = null)
        assertFalse(
            VpnStateSync.needsVpnReconnect(
                snapshot = legacySnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = false,
                profiles = listOf(profileB),
            ),
        )
        assertTrue(
            VpnStateSync.needsVpnReconnect(
                snapshot = legacySnapshot,
                confirmedSettings = settings,
                fallbackConfigChanged = true,
                profiles = listOf(profileB),
            ),
        )
    }
}
