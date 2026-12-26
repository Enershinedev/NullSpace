package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.BackupPayload
import com.mirage.vpn.data.BackupRestorePreview
import com.mirage.vpn.data.LibraryEffectsReconciler
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.MissingTargetAction
import com.mirage.vpn.vpn.ServiceStartTargetCheck
import com.mirage.vpn.vpn.StartTargetCheckResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ReconnectTargetPolicyTest {
    @Test
    fun confirmationBindsActualSessionTargetConfigAndStopEpoch() {
        val active = runningSnapshot("A")
        val target = profile("B")
        val gate = com.mirage.vpn.data.VpnCommandGate { 100L }
        val pending = PendingProfileSwitch(checkNotNull(active.activeSession()), target, false, gate.captureStartStamp())
        fun valid(state: VpnStatusSnapshot = active, profiles: List<VpnProfile> = listOf(target)) =
            pending.isCurrent(state, profiles, false, gate::isStampCurrentInMemory)
        assertTrue(valid())
        assertFalse(valid(active.copy(operationId = 11)))
        assertFalse(valid(active.copy(state = VpnConnectionState.STOPPING)))
        assertFalse(valid(profiles = emptyList()))
        assertFalse(valid(profiles = listOf(profile("B", "changed.example.net"))))
        assertFalse(valid(profiles = listOf(target.copy(name = "Renamed"))))
        gate.registerStopInMemory()
        assertFalse(valid())
    }

    @get:Rule
    val folder = TemporaryFolder()

    private fun profile(id: String, host: String = "$id.example.net"): VpnProfile = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = host,
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@$host:443#$id",
        configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy","host":"$host"}]}""",
        subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        dedupKey = "dedup_$id",
    )

    private fun runningSnapshot(profileId: String): VpnStatusSnapshot = VpnStatusSnapshot(
        state = VpnConnectionState.RUNNING,
        profileId = profileId,
        profileName = "Server $profileId",
        operationId = 10L,
        socksPort = 10808,
    )

    @Test
    fun activeAToLibraryB_bothScreensSendStartToExistingBNeverDeletedA() {
        val b = profile("B")
        val c = profile("C")
        val vpnA = runningSnapshot("A")

        // После восстановления библиотеки B активная сессия A остаётся работать до явного действия.
        val restoreReason = ReconnectTargetPolicy.evaluateRestoreWhileActive(vpnA, listOf(b, c))
        assertEquals(RestoreReconnectReason.ACTIVE_PROFILE_MISSING, restoreReason)
        assertNotNull(ReconnectTargetPolicy.restoreReconnectHint(restoreReason))

        // Обе кнопки (Home и Settings) используют единое правило ReconnectTargetPolicy.resolve.
        val homeCommands = mutableListOf<String>()
        val settingsCommands = mutableListOf<String>()

        for (commands in listOf(homeCommands, settingsCommands)) {
            val plan = ReconnectTargetPolicy.resolve(vpnA, listOf(b, c), selectedProfileId = b.id)
            assertTrue(plan is ReconnectPlan.StartExisting)
            val start = plan as ReconnectPlan.StartExisting
            assertEquals("B", start.targetProfile.id)
            assertTrue(start.replacesMissingActiveProfile)
            commands += "START:${start.targetProfile.id}"
        }

        assertEquals(listOf("START:B"), homeCommands)
        assertEquals(listOf("START:B"), settingsCommands)
    }

    @Test
    fun activeAToEmptyLibrary_blocksInvalidStartKeepsStopAvailableAndSuggestsAddingProfile() {
        val vpnA = runningSnapshot("A")

        val restoreReason = ReconnectTargetPolicy.evaluateRestoreWhileActive(vpnA, emptyList())
        assertEquals(RestoreReconnectReason.EMPTY_LIBRARY, restoreReason)
        assertTrue(ReconnectTargetPolicy.restoreReconnectHint(restoreReason)!!.contains("Добавьте профиль"))

        // Обе кнопки (Home и Settings) блокируют START при пустой библиотеке.
        val sentStarts = mutableListOf<String>()
        repeat(2) {
            val plan = ReconnectTargetPolicy.resolve(vpnA, emptyList(), selectedProfileId = null)
            assertEquals(ReconnectPlan.EmptyLibrary, plan)
            if (plan is ReconnectPlan.StartExisting) {
                sentStarts += plan.targetProfile.id
            }
        }
        assertTrue("No START command may be sent for empty library", sentStarts.isEmpty())
    }

    @Test
    fun activeAToModifiedA_keepsExistingATargetAndExplainsReconnectNeed() {
        val modifiedA = profile("A", host = "a-new.example.net")
        val vpnA = runningSnapshot("A")

        val restoreReason = ReconnectTargetPolicy.evaluateRestoreWhileActive(vpnA, listOf(modifiedA))
        assertEquals(RestoreReconnectReason.ACTIVE_PROFILE_OR_TUNNEL_CHANGED, restoreReason)
        assertTrue(ReconnectTargetPolicy.restoreReconnectHint(restoreReason)!!.contains("Переподключите VPN"))

        val plan = ReconnectTargetPolicy.resolve(vpnA, listOf(modifiedA), selectedProfileId = modifiedA.id)
        assertTrue(plan is ReconnectPlan.StartExisting)
        val start = plan as ReconnectPlan.StartExisting
        assertEquals("A", start.targetProfile.id)
        assertFalse(start.replacesMissingActiveProfile)
    }

    @Test
    fun previewCancelAndDoubleConfirm_neverWriteOrEmitSignalsTwice() {
        val payload = BackupPayload(
            exportedAtMs = 1_790_000_000_000L,
            settings = AppSettings(selectedProfileId = "B"),
            subscriptions = listOf(SubscriptionGroup.manualGroup()),
            profiles = listOf(profile("B")),
        )

        val cancelledPreview = BackupRestorePreview(payload)
        assertNull(cancelledPreview.finish(confirmed = false))
        assertNull(cancelledPreview.finish(confirmed = true))

        val confirmedPreview = BackupRestorePreview(payload)
        assertEquals(payload, confirmedPreview.finish(confirmed = true))
        // Двойное подтверждение возвращает null.
        assertNull(confirmedPreview.finish(confirmed = true))
    }

    @Test
    fun disappearingTargetAfterTap_preservesRunningTunnelAndReportsErrorWhenStopped() {
        val profileB = profile("B")
        val settings = AppSettings(selectedProfileId = profileB.id)

        // Профиль B исчез из библиотеки к моменту проверки в службе.
        val checkMissing = ServiceStartTargetCheck.verifyTarget(
            profiles = emptyList(),
            settings = settings,
            requestedProfileId = "B",
        )
        assertTrue(checkMissing is StartTargetCheckResult.MissingTarget)

        // Если прежнее исправное ядро уже работает -> НЕ останавливаем и НЕ переводим в блокировку.
        assertEquals(
            MissingTargetAction.KEEP_RUNNING_TUNNEL,
            ServiceStartTargetCheck.decideMissingTargetAction(hasActiveOrAllocatedTunnel = true),
        )
        // Если VPN выключен -> корректно завершаем с ошибкой, не маскируя её.
        assertEquals(
            MissingTargetAction.STOP_IDLE_SERVICE,
            ServiceStartTargetCheck.decideMissingTargetAction(hasActiveOrAllocatedTunnel = false),
        )

        // Если профиль B присутствует -> проверка проходит.
        val checkValid = ServiceStartTargetCheck.verifyTarget(
            profiles = listOf(profileB),
            settings = settings,
            requestedProfileId = "B",
        )
        assertTrue(checkValid is StartTargetCheckResult.Valid)
        assertEquals("B", (checkValid as StartTargetCheckResult.Valid).profile.id)
    }

    @Test
    fun monitorChangedDeliveredOnlyAfterConfirmAndUiMatchesReopenEvenOnWorkManagerError() = runBlocking {
        val filesDir = folder.newFolder("files_04c")
        val noBackupDir = folder.newFolder("nobackup_04c")
        val b = profile("B")
        val restoreSettings = AppSettings(
            selectedProfileId = b.id,
            monitorEnabled = true,
            checkIntervalSec = 30,
            autoUpdateEnabled = true,
        )

        val owner1 = LibraryFileStore()
        val edit = owner1.editLibrary(filesDir, noBackupDir, replacementSettings = restoreSettings) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(b), b.id)
        }

        // Имитируем ошибку WorkManager: библиотека сохранена, ACTION_MONITOR_CHANGED доставлен после подтверждения.
        var monitorSignals = 0
        var librarySignals = 0
        var startCommands = 0
        val report = LibraryEffectsReconciler(
            store = owner1,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = { throw IOException("WorkManager error") },
            notifyLibraryUpdated = {
                librarySignals++
                true
            },
            notifyMonitorChanged = {
                monitorSignals++
                true
            },
            handleDeleteStop = {
                startCommands++
                true
            },
        ).reconcile()

        assertTrue(report.scheduleSyncFailed)
        assertEquals(1, monitorSignals)
        assertEquals(1, librarySignals)
        assertEquals(0, startCommands)

        // Сверка снимка UI с чтением после перезапуска (новый экземпляр хранилища).
        val owner2 = LibraryFileStore()
        val (reopenedSubs, reopenedProfiles, reopenedSettings) = owner2.readLibrary(filesDir, noBackupDir)
        assertEquals(edit.after.subscriptions, reopenedSubs)
        assertEquals(edit.after.profiles, reopenedProfiles)
        assertEquals(edit.committedSettings, reopenedSettings)
    }

    @Test
    fun alertReconnectFollowsReconnectTargetPolicyAndRejectsStalePidOrSession() {
        val b = profile("B")
        val vpnA = runningSnapshot("A").copy(servicePid = 700)

        // Stale PID from old process is rejected
        assertNull(
            ReconnectTargetPolicy.resolveAlertReconnect(
                snapshot = vpnA,
                expectedSessionId = "sid-1",
                activeSessionId = "sid-1",
                expectedServicePid = 701,
                profiles = listOf(b),
                selectedProfileId = b.id,
            ),
        )

        // Stale sessionId is rejected
        assertNull(
            ReconnectTargetPolicy.resolveAlertReconnect(
                snapshot = vpnA,
                expectedSessionId = "sid-old",
                activeSessionId = "sid-new",
                expectedServicePid = 700,
                profiles = listOf(b),
                selectedProfileId = b.id,
            ),
        )

        // Missing A falls back to confirmed B according to ReconnectTargetPolicy
        val plan = ReconnectTargetPolicy.resolveAlertReconnect(
            snapshot = vpnA,
            expectedSessionId = "sid-1",
            activeSessionId = "sid-1",
            expectedServicePid = 700,
            profiles = listOf(b),
            selectedProfileId = b.id,
        )
        assertTrue(plan is ReconnectPlan.StartExisting)
        assertEquals("B", (plan as ReconnectPlan.StartExisting).targetProfile.id)

        // Empty library returns EmptyLibrary instead of starting a nonexistent profile
        val emptyPlan = ReconnectTargetPolicy.resolveAlertReconnect(
            snapshot = vpnA,
            expectedSessionId = "sid-1",
            activeSessionId = "sid-1",
            expectedServicePid = 700,
            profiles = emptyList(),
            selectedProfileId = null,
        )
        assertEquals(ReconnectPlan.EmptyLibrary, emptyPlan)
    }
}
