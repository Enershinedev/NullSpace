package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.NetworkValidators
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunPolicyResolution
import com.mirage.vpn.vpn.TunnelConfigReconnectStatus
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.vpn.adaptive.AdaptiveEffectivePolicy
import com.mirage.vpn.vpn.adaptive.AttemptToken
import com.mirage.vpn.vpn.adaptive.InMemoryHistoryKeyProvider
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.StrategyHistory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
        val uids = mapOf(
            "com.example.alpha" to 10001,
            "com.example.beta" to 10002,
            "com.example.gamma" to 10003,
            "com.example.delta" to 10004,
        )
        val offWithBothLists = AppSettings(
            mtu = 1240,
            dnsServer = NetworkValidators.DEFAULT_DNS_STRING,
            ipv6Enabled = false,
            bypassLan = true,
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.example.alpha", "com.example.beta"),
            allowedApps = setOf("com.example.gamma"),
            hy2ViaXray = true,
        )
        val offDigest = offWithBothLists.appliedTunnelConfigDigest(uids)
        assertTrue(offDigest.startsWith("tc2:"))
        // Digest must never expose package names, UIDs or raw DNS strings.
        assertFalse(offDigest.contains("com.example"))
        assertFalse(offDigest.contains("10001"))
        assertFalse(offDigest.contains("1.1.1.1"))

        // OFF canonicalizes as empty EXCLUDE regardless of dormant lists or dormant splitTunnelMode.
        assertEquals(
            offDigest,
            offWithBothLists.copy(excludedApps = emptySet(), allowedApps = emptySet()).appliedTunnelConfigDigest(uids),
        )
        assertEquals(
            offDigest,
            offWithBothLists.copy(splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("com.example.delta")).appliedTunnelConfigDigest(uids),
        )
        // OFF <-> empty EXCLUDE are equivalent.
        assertEquals(
            offDigest,
            offWithBothLists.copy(
                splitTunnelEnabled = true,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = emptySet(),
                allowedApps = setOf("com.example.gamma", "com.example.delta"),
            ).appliedTunnelConfigDigest(uids),
        )

        // Enabling split-tunnel with real apps changes digest; dormant list edits do NOT.
        val enabledExclude = offWithBothLists.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE)
        val excludeDigest = enabledExclude.appliedTunnelConfigDigest(uids)
        assertNotEquals(offDigest, excludeDigest)
        assertEquals(
            excludeDigest,
            TunPolicy.resolve(enabledExclude, ownUid = 9999) { uids[it] }.appliedTunnelConfigDigest(enabledExclude.hy2ViaXray),
        )
        // Reordering, whitespace, duplicates, and dormant allowedApps do NOT change EXCLUDE digest.
        assertEquals(
            excludeDigest,
            enabledExclude.copy(
                dnsServer = "1.1.1.1,8.8.8.8",
                excludedApps = linkedSetOf("com.example.beta", " com.example.alpha ", "com.example.alpha", "  "),
                allowedApps = setOf("com.example.delta", "com.example.uninstalled"),
            ).appliedTunnelConfigDigest(uids),
        )
        // Active EXCLUDE list change changes digest.
        assertNotEquals(excludeDigest, enabledExclude.copy(excludedApps = setOf("com.example.alpha")).appliedTunnelConfigDigest(uids))

        // Switching to active INCLUDE changes digest; dormant excludedApps edits do NOT.
        val enabledInclude = enabledExclude.copy(splitTunnelMode = SplitTunnelMode.INCLUDE)
        val includeDigest = enabledInclude.appliedTunnelConfigDigest(uids)
        assertNotEquals(excludeDigest, includeDigest)
        assertNotEquals(offDigest, includeDigest)
        assertEquals(
            includeDigest,
            enabledInclude.copy(excludedApps = setOf("com.example.delta")).appliedTunnelConfigDigest(uids),
        )
        assertNotEquals(
            includeDigest,
            enabledInclude.copy(allowedApps = setOf("com.example.gamma", "com.example.delta")).appliedTunnelConfigDigest(uids),
        )

        // Effective MTU, DNS, IPv6, LAN, Hy2 all change digest.
        assertNotEquals(excludeDigest, enabledExclude.copy(mtu = 1300).appliedTunnelConfigDigest(uids))
        assertEquals(
            enabledExclude.copy(ipv6Enabled = true, mtu = 1240).appliedTunnelConfigDigest(uids),
            enabledExclude.copy(ipv6Enabled = true, mtu = 1280).appliedTunnelConfigDigest(uids),
        )
        assertNotEquals(excludeDigest, enabledExclude.copy(dnsServer = "9.9.9.9").appliedTunnelConfigDigest(uids))
        assertNotEquals(excludeDigest, enabledExclude.copy(ipv6Enabled = true).appliedTunnelConfigDigest(uids))
        assertNotEquals(excludeDigest, enabledExclude.copy(bypassLan = false).appliedTunnelConfigDigest(uids))
        assertNotEquals(excludeDigest, enabledExclude.copy(hy2ViaXray = false).appliedTunnelConfigDigest(uids))

        // Unrelated settings must NOT change the digest.
        val unrelated = enabledExclude.copy(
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
        assertEquals(excludeDigest, unrelated.appliedTunnelConfigDigest(uids))
    }

    @Test
    fun newViewModelDetectsChangedMtuRevertFailedAndSuccessfulRestartAndLegacyIpc() {
        val appliedSettings = AppSettings(mtu = 1240, dnsServer = "1.1.1.1, 8.8.8.8")
        val liveSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            mtu = 1240,
            socksPort = 10808,
            appliedConfigDigest = appliedSettings.appliedTunnelConfigDigest(emptyMap()),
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

        // Successful restart publishes new tc2 appliedConfigDigest -> clears reconnect requirement.
        val restartedSnapshot = liveSnapshot.copy(
            mtu = 1320,
            operationId = 2L,
            appliedConfigDigest = modifiedSettings.appliedTunnelConfigDigest(emptyMap()),
        )
        assertFalse(VpnStateSync.needsVpnReconnect(restartedSnapshot, modifiedSettings))

        // Failover, adaptive, and BASE return checks remain preserved.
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
        assertTrue(
            VpnStateSync.needsBaseReturnAction(
                restartedSnapshot.copy(strategy = StrategyId.TLS_RECORD_1),
                modifiedSettings.copy(adaptiveRecovery = false),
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

        // Codec & IPC round-trip preserve tc2/tc1 appliedConfigDigest and handle missing/null cleanly without leaking lists.
        val jsonWithDigest = LibraryJsonCodec.serializeVpnState(restartedSnapshot)
        assertEquals(restartedSnapshot.appliedConfigDigest, LibraryJsonCodec.parseVpnState(jsonWithDigest).appliedConfigDigest)
        assertFalse(jsonWithDigest.has("excludedApps"))
        assertFalse(jsonWithDigest.has("allowedApps"))

        val legacyJson = LibraryJsonCodec.serializeVpnState(legacySnapshot).apply { remove("appliedConfigDigest") }
        assertNull(LibraryJsonCodec.parseVpnState(legacyJson).appliedConfigDigest)

        val nullJson = LibraryJsonCodec.serializeVpnState(legacySnapshot).apply {
            put("appliedConfigDigest", JSONObject.NULL)
            put("appliedProfileDigest", JSONObject.NULL)
        }
        assertNull(LibraryJsonCodec.parseVpnState(nullJson).appliedConfigDigest)
        assertNull(LibraryJsonCodec.parseVpnState(nullJson).appliedProfileDigest)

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
            appliedConfigDigest = settings.appliedTunnelConfigDigest(emptyMap()),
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

    @Test
    fun s4_splitTunnelBannerMatrix_uidChanges_pendingNotConfirmed_invalidInclude_andStates() = runBlocking {
        val ownUid = 9999
        val installed = linkedMapOf(
            "com.app.a" to 10001,
            "com.app.b" to 10002,
        )
        val settingsA = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.app.a"),
            allowedApps = setOf("com.app.b"),
        )
        val policyA = TunPolicy.resolve(settingsA, ownUid) { installed[it] }
        val runningA = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            mtu = settingsA.mtu,
            socksPort = 10808,
            operationId = 10L,
            servicePid = 42,
            appliedConfigDigest = policyA.appliedTunnelConfigDigest(settingsA.hy2ViaXray),
        )

        // Banner only for RUNNING (never STOPPED, STARTING, STOPPING).
        val settingsB = settingsA.copy(excludedApps = setOf("com.app.b"))
        val policyB = TunPolicy.resolve(settingsB, ownUid) { installed[it] }
        for (state in listOf(VpnConnectionState.STOPPED, VpnConnectionState.STARTING, VpnConnectionState.STOPPING)) {
            val snap = runningA.copy(state = state)
            assertEquals(
                TunnelConfigReconnectStatus.UP_TO_DATE,
                VpnStateSync.evaluateTunnelConfigReconnect(snap, settingsB, TunPolicyResolution.Resolved(policyB)),
            )
            assertFalse(
                VpnStateSync.needsVpnReconnect(snap, settingsB, tunPolicyResolution = TunPolicyResolution.Resolved(policyB)),
            )
        }

        // Pending / refreshInFlight must NOT turn into false UP_TO_DATE confirmation.
        assertEquals(
            TunnelConfigReconnectStatus.CHECKING,
            VpnStateSync.evaluateTunnelConfigReconnect(runningA, settingsA, TunPolicyResolution.Pending),
        )
        assertEquals(
            TunnelConfigReconnectStatus.CHECKING,
            VpnStateSync.evaluateTunnelConfigReconnect(
                runningA,
                settingsA,
                TunPolicyResolution.Resolved(policyA),
                refreshInFlight = true,
            ),
        )
        // Known mismatch stays RECONNECT_REQUIRED even during refreshInFlight (no banner flicker).
        assertEquals(
            TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(
                runningA,
                settingsB,
                TunPolicyResolution.Resolved(policyB),
                refreshInFlight = true,
            ),
        )

        // Applied A -> saved B: banner visible until successful B or revert to A.
        assertTrue(VpnStateSync.needsVpnReconnect(runningA, settingsB, tunPolicyResolution = TunPolicyResolution.Resolved(policyB)))
        // Dormant list edit (allowedApps in EXCLUDE) does NOT trigger banner.
        val dormantEdited = settingsA.copy(allowedApps = setOf("com.app.a", "com.app.other"))
        val policyDormant = TunPolicy.resolve(dormantEdited, ownUid) { installed[it] }
        assertFalse(VpnStateSync.needsVpnReconnect(runningA, dormantEdited, tunPolicyResolution = TunPolicyResolution.Resolved(policyDormant)))
        // Reordering active list does NOT trigger banner.
        val settingsAB = settingsA.copy(excludedApps = linkedSetOf("com.app.a", "com.app.b"))
        val policyAB = TunPolicy.resolve(settingsAB, ownUid) { installed[it] }
        val runningAB = runningA.copy(appliedConfigDigest = policyAB.appliedTunnelConfigDigest(settingsAB.hy2ViaXray))
        val reorderedBA = settingsA.copy(excludedApps = linkedSetOf("com.app.b", "com.app.a"))
        val policyBA = TunPolicy.resolve(reorderedBA, ownUid) { installed[it] }
        assertFalse(VpnStateSync.needsVpnReconnect(runningAB, reorderedBA, tunPolicyResolution = TunPolicyResolution.Resolved(policyBA)))

        // Failed start keeps old fd digest A -> still needs reconnect for B; successful start publishes B -> clears.
        val failedRestart = runningA.copy(socksPort = 0, operationId = 11L, errorMessage = "Трафик заблокирован")
        assertTrue(VpnStateSync.needsVpnReconnect(failedRestart, settingsB, tunPolicyResolution = TunPolicyResolution.Resolved(policyB)))
        val successRestart = runningA.copy(operationId = 12L, appliedConfigDigest = policyB.appliedTunnelConfigDigest(settingsB.hy2ViaXray))
        assertFalse(VpnStateSync.needsVpnReconnect(successRestart, settingsB, tunPolicyResolution = TunPolicyResolution.Resolved(policyB)))
        // Revert to A on runningA clears banner.
        assertFalse(VpnStateSync.needsVpnReconnect(runningA, settingsA, tunPolicyResolution = TunPolicyResolution.Resolved(policyA)))

        // Package UID change -> needs restart.
        val reinstalledPolicyA = TunPolicy.resolve(settingsA, ownUid) { pkg ->
            if (pkg == "com.app.a") 10999 else installed[pkg]
        }
        assertTrue(VpnStateSync.needsVpnReconnect(runningA, settingsA, tunPolicyResolution = TunPolicyResolution.Resolved(reinstalledPolicyA)))

        // Previously unavailable package appears -> needs restart.
        val withPendingPkg = settingsA.copy(excludedApps = setOf("com.app.a", "com.app.later"))
        val policyBeforeInstall = TunPolicy.resolve(withPendingPkg, ownUid) { installed[it] }
        val runningBeforeInstall = runningA.copy(appliedConfigDigest = policyBeforeInstall.appliedTunnelConfigDigest(withPendingPkg.hy2ViaXray))
        assertFalse(VpnStateSync.needsVpnReconnect(runningBeforeInstall, withPendingPkg, tunPolicyResolution = TunPolicyResolution.Resolved(policyBeforeInstall)))
        val policyAfterInstall = TunPolicy.resolve(withPendingPkg, ownUid) { pkg ->
            if (pkg == "com.app.later") 10555 else installed[pkg]
        }
        assertTrue(VpnStateSync.needsVpnReconnect(runningBeforeInstall, withPendingPkg, tunPolicyResolution = TunPolicyResolution.Resolved(policyAfterInstall)))

        // Invalid INCLUDE (empty list or all packages uninstalled) -> INVALID_INCLUDE (prompt to fix list).
        val emptyInclude = settingsA.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = emptySet())
        assertEquals(
            TunnelConfigReconnectStatus.INVALID_INCLUDE,
            VpnStateSync.evaluateTunnelConfigReconnect(runningA, emptyInclude),
        )
        assertFalse(VpnStateSync.needsVpnReconnect(runningA, emptyInclude))
        val uninstalledInclude = settingsA.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("com.removed"))
        assertEquals(
            TunnelConfigReconnectStatus.INVALID_INCLUDE,
            VpnStateSync.evaluateTunnelConfigReconnect(
                runningA,
                uninstalledInclude,
                TunPolicyResolution.InvalidInclude(TunPolicy.EMPTY_INCLUDE_ERROR),
            ),
        )

        // Failed disk write keeps confirmed settings A -> no banner!
        val edits = SettingsEdits()
        edits.confirm(settingsA)
        val rev = edits.stage(settingsB)
        val writeResult = edits.save(rev) { throw IOException("disk full") }
        assertTrue(writeResult.isFailure)
        assertEquals(settingsA, edits.confirmed)
        assertFalse(VpnStateSync.needsVpnReconnect(runningA, edits.confirmed, tunPolicyResolution = TunPolicyResolution.Resolved(policyA)))
    }

    @Test
    fun s4_splitTunnelPolicyMonitor_discardsStaleResult_andRefreshesOnResumeAndPackageChange() = runBlocking {
        val ownUid = 9999
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var currentUids = mapOf("com.app.a" to 10001, "com.app.b" to 10002)
        var callCount = 0

        val monitor = SplitTunnelPolicyMonitor(
            scope = this,
            ioDispatcher = Dispatchers.Default,
            resolvePolicy = { target ->
                val call = ++callCount
                if (call == 1) {
                    firstStarted.complete(Unit)
                    runBlocking { releaseFirst.await() }
                }
                TunPolicy.resolve(target, ownUid) { currentUids[it] }
            },
        )

        val settingsA = AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = setOf("com.app.a"))
        val settingsB = AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = setOf("com.app.b"))

        // Start slow request 1 for A.
        monitor.onConfirmedSettings(settingsA)
        assertEquals(TunPolicyResolution.Pending, monitor.resolution)
        assertTrue(monitor.refreshInFlight)
        firstStarted.await()

        // Supersede with fast request 2 for B before request 1 finishes.
        monitor.onConfirmedSettings(settingsB)
        while (monitor.refreshInFlight) delay(5)
        val resolvedB = monitor.resolution as TunPolicyResolution.Resolved
        assertEquals(mapOf("com.app.b" to 10002), resolvedB.policy.apps)

        // Now release slow request 1 -> its stale result for A MUST be discarded.
        releaseFirst.complete(Unit)
        delay(30)
        val stillB = monitor.resolution as TunPolicyResolution.Resolved
        assertEquals(mapOf("com.app.b" to 10002), stillB.policy.apps)

        // Unrelated package change does not invalidate active B.
        monitor.onPackageChanged("com.unrelated.pkg")
        assertFalse(monitor.refreshInFlight)

        // Active package UID changes -> onPackageChanged re-resolves off UI thread.
        currentUids = mapOf("com.app.a" to 10001, "com.app.b" to 10999)
        monitor.onPackageChanged("com.app.b")
        while (monitor.refreshInFlight) delay(5)
        assertEquals(mapOf("com.app.b" to 10999), (monitor.resolution as TunPolicyResolution.Resolved).policy.apps)

        // onResume refreshes UIDs even without package broadcast.
        currentUids = mapOf("com.app.a" to 10001, "com.app.b" to 11000)
        monitor.onResume()
        while (monitor.refreshInFlight) delay(5)
        assertEquals(mapOf("com.app.b" to 11000), (monitor.resolution as TunPolicyResolution.Resolved).policy.apps)
    }

    @Test
    fun sectionHintsRequireMatchedRunningSessionAndEffectiveChange() {
        val tracker = AppliedTunnelSections()
        val settings = AppSettings(mtu = 1247, ipv6Enabled = true)
        val policy = TunPolicy.resolve(settings, 10000) { null }
        val running = VpnStatusSnapshot(state = VpnConnectionState.RUNNING, socksPort = 10808,
            appliedConfigDigest = policy.appliedTunnelConfigDigest(true))
        fun changes(p: TunPolicy, state: VpnStatusSnapshot = running) =
            tracker.changed(state, TunPolicyResolution.Resolved(p), true)
        val changedNetwork = policy.copy(mtu = 1400)
        val changedApps = policy.copy(apps = mapOf("com.example" to 123))
        tracker.observe(running, changedNetwork, true)
        assertEquals(ReconnectSections(), changes(changedNetwork))
        tracker.observe(running, policy, true)
        assertEquals(ReconnectSections(network = true), changes(changedNetwork))
        assertEquals(ReconnectSections(apps = true), changes(changedApps))
        assertEquals(ReconnectSections(true, true), changes(changedApps.copy(mtu = 1400)))
        assertEquals(ReconnectSections(), changes(policy))
        assertEquals(ReconnectSections(), changes(TunPolicy.resolve(
            settings.copy(mtu = 1250, autoFailoverEnabled = !settings.autoFailoverEnabled), 10000) { null }))
        assertEquals(ReconnectSections(), changes(changedApps, running.copy(socksPort = 0)))
        assertEquals(ReconnectSections(), changes(changedApps, running.copy(state = VpnConnectionState.STARTING)))
        tracker.observe(running.copy(state = VpnConnectionState.STOPPED), null, true)
        assertEquals(ReconnectSections(), changes(changedApps))
    }

    @Test
    fun resumeRefreshUsesLatestConfirmedNetworkFieldsAndFreshUid() {
        val tasks = java.util.ArrayDeque<Runnable>()
        val io = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                tasks.add(block)
            }
        }
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        var uid = 10001
        var delivered: AppSettings? = null
        val monitor = SplitTunnelPolicyMonitor(scope, io,
            resolvePolicy = { TunPolicy.resolve(it, 10000) { uid } },
            onResolved = { settings, _ -> delivered = settings },
        )
        val a = AppSettings(mtu = 1240, splitTunnelEnabled = true, excludedApps = setOf("a.example"))
        monitor.onConfirmedSettings(a)
        tasks.remove().run()
        val original = (monitor.resolution as TunPolicyResolution.Resolved).policy
        monitor.onResume()
        assertTrue(monitor.refreshInFlight)
        val b = a.copy(mtu = 1400, dnsServer = "9.9.9.9", bypassLan = !a.bypassLan, ipv6Enabled = true)
        monitor.onConfirmedSettings(b)
        uid++
        tasks.remove().run()
        assertEquals(b, delivered)
        assertEquals(TunPolicyResolution.Resolved(TunPolicy.resolve(b, 10000) { uid }), monitor.resolution)
        assertFalse(monitor.refreshInFlight)
        val running = VpnStatusSnapshot(state = VpnConnectionState.RUNNING,
            appliedConfigDigest = original.appliedTunnelConfigDigest(a.hy2ViaXray))
        assertEquals(TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(running, b, monitor.resolution))
        monitor.onResume()
        val paused = b.copy(splitTunnelEnabled = false)
        monitor.onConfirmedSettings(paused)
        tasks.remove().run()
        assertEquals(paused, delivered)
        assertEquals(TunPolicy.resolveImmediateOrNull(paused), monitor.resolution)
    }

    @Test
    fun s4_tc1Compatibility_noPauseRule_uncertaintyReconnect_andTransitionToTc2() {
        val ownUid = 9999
        val uids = mapOf("com.app.a" to 10001, "com.app.b" to 10002)

        // 1. Old client had EXCLUDE with empty list -> upgraded to OFF (splitTunnelEnabled = false).
        val oldEmptyExclude = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = emptySet(),
            allowedApps = emptySet(),
        )
        val tc1Empty = oldEmptyExclude.legacyTc1TunnelConfigDigest()
        assertTrue(tc1Empty.startsWith("tc1:"))
        val runningTc1Empty = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            mtu = oldEmptyExclude.mtu,
            socksPort = 10808,
            appliedConfigDigest = tc1Empty,
        )
        assertEquals(
            TunnelConfigReconnectStatus.UP_TO_DATE,
            VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Empty, oldEmptyExclude),
        )

        // 2. Old client had EXCLUDE with com.app.a (no pause existed). User pauses (splitTunnelEnabled = false) -> MUST reconnect!
        val activeExclude = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.app.a"),
            allowedApps = emptySet(),
        )
        val tc1Active = activeExclude.legacyTc1TunnelConfigDigest()
        val runningTc1Active = runningTc1Empty.copy(appliedConfigDigest = tc1Active)
        val resolvedActive = TunPolicyResolution.Resolved(TunPolicy.resolve(activeExclude, ownUid) { uids[it] })
        assertEquals(
            TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Active, activeExclude, resolvedActive),
        )
        for (uid in listOf(19501, null)) {
            val refreshed = TunPolicyResolution.Resolved(TunPolicy.resolve(activeExclude, ownUid) { uid })
            assertEquals(
                TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
                VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Active, activeExclude, refreshed),
            )
        }
        assertEquals(
            TunnelConfigReconnectStatus.UP_TO_DATE,
            VpnStateSync.evaluateTunnelConfigReconnect(
                runningTc1Active.copy(appliedConfigDigest = resolvedActive.policy.appliedTunnelConfigDigest(activeExclude.hy2ViaXray)),
                activeExclude, resolvedActive,
            ),
        )
        val pausedExclude = activeExclude.copy(splitTunnelEnabled = false)
        assertEquals(
            TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Active, pausedExclude),
        )

        // 3. Uncertainty on tc1 (dormant allowedApps edited while on tc1) -> requests one reconnect; after restart -> tc2 ignores dormant edits.
        val dormantEdited = activeExclude.copy(allowedApps = setOf("com.app.b"))
        val resolvedDormant = TunPolicyResolution.Resolved(TunPolicy.resolve(dormantEdited, ownUid) { uids[it] })
        assertEquals(
            TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Active, dormantEdited, resolvedDormant),
        )
        val restartedTc2 = runningTc1Active.copy(
            operationId = 2L,
            appliedConfigDigest = resolvedDormant.policy.appliedTunnelConfigDigest(dormantEdited.hy2ViaXray),
        )
        assertTrue(restartedTc2.appliedConfigDigest!!.startsWith("tc2:"))
        assertEquals(
            TunnelConfigReconnectStatus.UP_TO_DATE,
            VpnStateSync.evaluateTunnelConfigReconnect(restartedTc2, dormantEdited, resolvedDormant),
        )
        // Further dormant edits on tc2 no longer trigger reconnect.
        val dormantEditedAgain = dormantEdited.copy(allowedApps = setOf("com.app.c"))
        assertEquals(
            TunnelConfigReconnectStatus.UP_TO_DATE,
            VpnStateSync.evaluateTunnelConfigReconnect(restartedTc2, dormantEditedAgain, resolvedDormant),
        )

        // Unknown digest prefix -> uncertainty -> reconnect required.
        assertEquals(
            TunnelConfigReconnectStatus.RECONNECT_REQUIRED,
            VpnStateSync.evaluateTunnelConfigReconnect(runningTc1Empty.copy(appliedConfigDigest = "tc9:deadbeef"), oldEmptyExclude),
        )
    }

    @Test
    fun s4_legacySessionTracker_handlesRevertRestoreFailedStartUidChange_withoutStickyFlag() {
        val ownUid = 9999
        val uids = mapOf("com.app.a" to 10001, "com.app.b" to 10002)
        val profileA = VpnProfile(
            id = "p1",
            name = "Node A",
            protocol = ProfileProtocol.XRAY_JSON,
            address = "198.51.100.10",
            port = 443,
            rawUri = "",
            configJson = """{"remarks":"Node A","outbounds":[]}""",
        )
        val settingsA = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.app.a"),
            allowedApps = setOf("com.app.b"),
        )
        val policyA = TunPolicy.resolve(settingsA, ownUid) { uids[it] }
        val legacyRunning = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            mtu = settingsA.mtu,
            socksPort = 10808,
            servicePid = 100,
            operationId = 1L,
            appliedConfigDigest = null,
            appliedProfileDigest = null,
        )

        val tracker = LegacySessionTracker()
        tracker.onVpnState(legacyRunning, settingsA, listOf(profileA), libraryLoaded = true, resolvedPolicy = policyA)

        // Dormant edit & reorder do NOT trigger legacy reconnect.
        val dormantEdit = settingsA.copy(allowedApps = setOf("com.other"))
        assertFalse(tracker.isTunnelConfigChanged(legacyRunning, dormantEdit, TunPolicyResolution.Resolved(policyA)))

        // Real edit A -> B triggers reconnect; revert B -> A clears (no sticky flag!).
        val settingsB = settingsA.copy(excludedApps = setOf("com.app.b"))
        val policyB = TunPolicy.resolve(settingsB, ownUid) { uids[it] }
        assertTrue(tracker.isTunnelConfigChanged(legacyRunning, settingsB, TunPolicyResolution.Resolved(policyB)))
        assertFalse(tracker.isTunnelConfigChanged(legacyRunning, settingsA, TunPolicyResolution.Resolved(policyA)))

        // Restore with renamed profile (same config) -> NO reconnect; changed/deleted profile -> reconnect; revert -> clears.
        val renamedProfile = profileA.copy(name = "Renamed", configJson = """{"remarks":"Renamed","outbounds":[]}""")
        assertFalse(tracker.isProfileConfigChanged(legacyRunning, settingsA, listOf(renamedProfile)))
        val modifiedProfile = profileA.copy(port = 8443)
        assertTrue(tracker.isProfileConfigChanged(legacyRunning, settingsA, listOf(modifiedProfile)))
        assertTrue(tracker.isProfileConfigChanged(legacyRunning, settingsA, emptyList()))
        assertFalse(tracker.isProfileConfigChanged(legacyRunning, settingsA, listOf(profileA)))

        // UID change on legacy IPC is detected via baseline resolvedPolicyDigest.
        val uidChangedPolicyA = TunPolicy.resolve(settingsA, ownUid) { if (it == "com.app.a") 10999 else uids[it] }
        assertTrue(tracker.isTunnelConfigChanged(legacyRunning, settingsA, TunPolicyResolution.Resolved(uidChangedPolicyA)))

        // Failed reconnect (STARTING op=2 -> holdOrStop RUNNING socksPort=0 op=3) preserves baseline A -> B still needs reconnect.
        tracker.onVpnState(legacyRunning.copy(state = VpnConnectionState.STARTING, operationId = 2L), settingsB, listOf(profileA), libraryLoaded = true, resolvedPolicy = policyB)
        val heldAfterFail = legacyRunning.copy(state = VpnConnectionState.RUNNING, socksPort = 0, operationId = 3L)
        tracker.onVpnState(heldAfterFail, settingsB, listOf(profileA), libraryLoaded = true, resolvedPolicy = policyB)
        assertTrue(tracker.isTunnelConfigChanged(heldAfterFail, settingsB, TunPolicyResolution.Resolved(policyB)))

        // Successful reconnect (RUNNING socksPort=10808 op=4) advances baseline to B -> clears.
        val startedB = legacyRunning.copy(state = VpnConnectionState.RUNNING, socksPort = 10808, operationId = 4L)
        tracker.onVpnState(startedB, settingsB, listOf(profileA), libraryLoaded = true, resolvedPolicy = policyB)
        assertFalse(tracker.isTunnelConfigChanged(startedB, settingsB, TunPolicyResolution.Resolved(policyB)))
    }

    @Test
    fun s4_adaptiveKeysAndProbeAdmission_shareCanonicalEffectiveRuleAndIgnoreDormantLists() {
        val keyProvider = InMemoryHistoryKeyProvider(ByteArray(32) { 7 })
        val offWithDormant = AppSettings(
            adaptiveRecovery = true,
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            excludedApps = setOf("com.a"),
            allowedApps = setOf("com.b"),
        )
        val offEmpty = offWithDormant.copy(splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = emptySet(), allowedApps = emptySet())
        val emptyExclude = offEmpty.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, allowedApps = setOf("com.dormant"))

        // OFF with dormant lists == OFF empty == enabled empty EXCLUDE across all adaptive keys and probe admission.
        assertEquals(AttemptToken.settingsDigest(offWithDormant), AttemptToken.settingsDigest(offEmpty))
        assertEquals(AttemptToken.settingsDigest(offEmpty), AttemptToken.settingsDigest(emptyExclude))
        assertEquals(
            StrategyHistory.policyKey(keyProvider, offWithDormant, true),
            StrategyHistory.policyKey(keyProvider, emptyExclude, true),
        )

        val nonce = ProbeDigest.generateNonce()
        val reqOff = ProbeRunRequest(
            requestId = 1L,
            profileId = "p1",
            strategyId = StrategyId.BASE,
            expectedConfigDigest = "prof",
            settingsDigest = ProbeDigest.settingsDigest(nonce, offWithDormant),
            nonce = nonce,
            networkHandle = 1L,
            expiresElapsedMs = 10_000L,
        )
        assertTrue(ProbeDigest.admittedSettings(reqOff, offEmpty) != null)
        assertTrue(ProbeDigest.admittedSettings(reqOff, emptyExclude) != null)

        // Enabling active EXCLUDE with an app changes all keys and rejects probe admission.
        val activeExclude = offWithDormant.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = setOf("com.a"))
        assertNotEquals(AttemptToken.settingsDigest(offWithDormant), AttemptToken.settingsDigest(activeExclude))
        assertNotEquals(
            StrategyHistory.policyKey(keyProvider, offWithDormant, true),
            StrategyHistory.policyKey(keyProvider, activeExclude, true),
        )
        assertNull(ProbeDigest.admittedSettings(reqOff, activeExclude))

        // Dormant list edit in active EXCLUDE keeps keys and admits probe; active list edit rejects.
        val reqActive = reqOff.copy(settingsDigest = ProbeDigest.settingsDigest(nonce, activeExclude))
        val dormantInExclude = activeExclude.copy(allowedApps = setOf("com.changed.dormant"))
        assertEquals(
            AdaptiveEffectivePolicy.canonicalDigestParts(activeExclude).toList(),
            AdaptiveEffectivePolicy.canonicalDigestParts(dormantInExclude).toList(),
        )
        assertEquals(
            StrategyHistory.policyKey(keyProvider, activeExclude, true),
            StrategyHistory.policyKey(keyProvider, dormantInExclude, true),
        )
        assertTrue(ProbeDigest.admittedSettings(reqActive, dormantInExclude) != null)
        assertNull(ProbeDigest.admittedSettings(reqActive, activeExclude.copy(excludedApps = setOf("com.a", "com.z"))))
        assertNull(ProbeDigest.admittedSettings(reqActive, activeExclude.copy(splitTunnelMode = SplitTunnelMode.INCLUDE)))
    }
}
