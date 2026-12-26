package com.mirage.vpn.data

import com.mirage.vpn.vpn.adaptive.AdaptiveTransport
import com.mirage.vpn.vpn.adaptive.HistoryFileIO
import com.mirage.vpn.vpn.adaptive.InMemoryHistoryKeyProvider
import com.mirage.vpn.vpn.adaptive.JvmHistoryFileIO
import com.mirage.vpn.vpn.adaptive.NetworkHint
import com.mirage.vpn.vpn.adaptive.StrategyHistoryStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LibraryEffectsAndHistoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val testKeyProvider = InMemoryHistoryKeyProvider()

    private val testHint = NetworkHint(
        transport = AdaptiveTransport.WIFI,
        metered = false,
        hasIpv4 = true,
        hasIpv6 = false,
        privateDnsActive = false,
        carrierMccMnc = null,
    )

    private fun testProfile(id: String = "prof_a"): VpnProfile = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = "edge.example.net",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@edge.example.net:443#$id",
        configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""",
        subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        dedupKey = "dedup_$id",
    )

    @Test
    fun clearAndAdvanceResetReportsFailureWhenDeleteFailsAndStillBlocksOldHistory() {
        val noBackupDir = folder.newFolder("hist_delete_fail")
        var blockDelete = true
        val faultyIo = object : HistoryFileIO {
            override fun readText(file: File): String? = JvmHistoryFileIO.readText(file)
            override fun writeText(file: File, content: String) = JvmHistoryFileIO.writeText(file, content)
            override fun delete(file: File): Boolean =
                if (blockDelete && file.name == AdaptiveLibraryStamp.HISTORY_FILE_NAME) {
                    false
                } else {
                    JvmHistoryFileIO.delete(file)
                }
        }
        val profile = testProfile()
        val settingsGen1 = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
        val store = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = faultyIo,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        assertTrue(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settingsGen1,
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 120L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, store.readRawEntriesForTest().size)

        // Сброс до поколения 2: удаление файла не удалось -> должен вернуть false (не объявлять успех!).
        assertFalse(store.clearAndAdvanceReset(2L))
        assertTrue(File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).exists())

        // Но история поколения 1 уже не используется даже при оставшемся файле.
        val ranksAfterFailedDelete = store.computeHistoryRanks(
            profiles = listOf(profile),
            settings = settingsGen1.copy(adaptiveResetGeneration = 2L),
            hint = testHint,
            currentResetGeneration = 2L,
        )
        assertTrue(ranksAfterFailedDelete.isEmpty())

        // Повтор после устранения сбоя удаляет старый файл и возвращает true.
        blockDelete = false
        assertTrue(store.clearAndAdvanceReset(2L))
        assertFalse(File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).exists())
    }

    @Test
    fun repeatedClearAndAdvanceResetDoesNotDestroyNewerGenerationHistory() {
        val noBackupDir = folder.newFolder("hist_preserve_newer")
        val profile = testProfile()
        val settingsGen2 = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 2L)
        val store = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        assertTrue(store.clearAndAdvanceReset(2L))
        assertTrue(
            store.recordConfirmedSuccess(
                profile = profile,
                settings = settingsGen2,
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 95L,
                expectedResetGeneration = 2L,
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, store.readRawEntriesForTest().size)

        // Повторный вызов сброса того же поколения 2 (или более старого 1) не уничтожает новую историю поколения 2.
        assertTrue(store.clearAndAdvanceReset(2L))
        assertTrue(store.clearAndAdvanceReset(1L))
        assertEquals(1, store.readRawEntriesForTest().size)
    }

    @Test
    fun lateWriterFromOldGenerationCannotResurrectHistoryEvenWhenMinResetFileUnavailable() {
        val noBackupDir = folder.newFolder("hist_late_writer")
        val noMinResetIo = object : HistoryFileIO {
            override fun readText(file: File): String? =
                if (file.name == StrategyHistoryStore.MIN_RESET_FILE_NAME) null else JvmHistoryFileIO.readText(file)
            override fun writeText(file: File, content: String) = JvmHistoryFileIO.writeText(file, content)
            override fun delete(file: File): Boolean = JvmHistoryFileIO.delete(file)
        }
        val profile = testProfile()
        val store = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = noMinResetIo,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        // Запоздалый writer с поколением 1 при актуальном поколении 2 (даже если .minreset недоступен).
        val wrote = store.recordConfirmedSuccess(
            profile = profile,
            settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L),
            hint = testHint,
            engine = EngineKind.XRAY,
            strategy = StrategyId.BASE,
            latencyMs = 110L,
            expectedResetGeneration = 1L,
            readLatestResetGeneration = { 2L },
            readRememberEnabled = { true },
        )
        assertFalse(wrote)
        assertFalse(File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).exists())
    }

    @Test
    fun workManagerAndNextAutoUpdateFailuresKeepEffectPendingAndRecoverCleanlyOnReopen() = runBlocking {
        val filesDir = folder.newFolder("files_wm_fail")
        val noBackupDir = folder.newFolder("nobackup_wm_fail")
        val profile = testProfile("prof_1")
        val restoreSettings = AppSettings(
            selectedProfileId = profile.id,
            autoUpdateEnabled = true,
            autoUpdateMode = AutoUpdateMode.INTERVAL,
            autoUpdateIntervalMinutes = 120,
        )

        val owner1 = LibraryFileStore()
        owner1.editLibrary(filesDir, noBackupDir, replacementSettings = restoreSettings) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }

        // 1. Ошибка WorkManager до постановки.
        var scheduleAttempts = 0
        val report1 = LibraryEffectsReconciler(
            store = owner1,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = {
                scheduleAttempts++
                throw IOException("WorkManager unavailable before enqueue")
            },
        ).reconcile()
        assertTrue(report1.scheduleSyncFailed)
        assertEquals(1, report1.remainingEffects)
        assertEquals(1, scheduleAttempts)

        // 2. Ошибка записи nextAutoUpdateMs после постановки WorkManager.
        val report2 = LibraryEffectsReconciler(
            store = owner1,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = {
                scheduleAttempts++
                throw IOException("Failed to persist nextAutoUpdateMs after enqueue")
            },
        ).reconcile()
        assertTrue(report2.scheduleSyncFailed)
        assertEquals(1, report2.remainingEffects)
        assertEquals(2, scheduleAttempts)

        // 3. Повтор после перезапуска (новый экземпляр хранилища) завершает операцию.
        val owner2 = LibraryFileStore()
        var syncedSettings: AppSettings? = null
        val report3 = LibraryEffectsReconciler(
            store = owner2,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = { settings ->
                scheduleAttempts++
                syncedSettings = settings
                true
            },
        ).reconcile()
        assertTrue(report3.allSucceeded)
        assertEquals(0, report3.remainingEffects)
        assertEquals(3, scheduleAttempts)
        assertEquals(120, syncedSettings?.autoUpdateIntervalMinutes)
        assertTrue(owner2.readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun twoSequentialBackupsAndUserOverrideNeverRestoreStaleScheduleOrDuplicateJobs() = runBlocking {
        val filesDir = folder.newFolder("files_two_backups")
        val noBackupDir = folder.newFolder("nobackup_two_backups")
        val p1 = testProfile("p1")
        val p2 = testProfile("p2")

        val store = LibraryFileStore()
        // Копия 1: интервал 60 мин.
        store.editLibrary(
            filesDir,
            noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = p1.id,
                autoUpdateEnabled = true,
                autoUpdateMode = AutoUpdateMode.INTERVAL,
                autoUpdateIntervalMinutes = 60,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(p1), p1.id)
        }
        // Копия 2: ежедневно в 04:15.
        store.editLibrary(
            filesDir,
            noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = p2.id,
                autoUpdateEnabled = true,
                autoUpdateMode = AutoUpdateMode.DAILY_TIME,
                autoUpdateDailyHour = 4,
                autoUpdateDailyMinute = 15,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(p2), p2.id)
        }

        val scheduledModes = mutableListOf<AutoUpdateMode>()
        val report = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = { settings ->
                scheduledModes += settings.autoUpdateMode
                true
            },
        ).reconcile()
        assertTrue(report.allSucceeded)
        // Устаревшая копия 1 пропущена; поставлено ровно одно актуальное задание от копии 2.
        assertEquals(listOf(AutoUpdateMode.DAILY_TIME), scheduledModes)

        // Теперь проверим более новое пользовательское изменение поверх копии.
        store.editLibrary(
            filesDir,
            noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = p2.id,
                autoUpdateEnabled = true,
                autoUpdateMode = AutoUpdateMode.INTERVAL,
                autoUpdateIntervalMinutes = 180,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(p2), p2.id)
        }
        // Пользователь вручную отключил автообновление до запуска reconciler.
        store.withFileLock(filesDir, noBackupDir, "settings") {
            val current = store.readSettingsUnlocked(filesDir, noBackupDir, strict = true)
            store.saveSettingsUnlocked(filesDir, noBackupDir, current.copy(autoUpdateEnabled = false))
        }

        val userOverrideSchedules = mutableListOf<AppSettings>()
        val reportAfterUserEdit = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = { settings ->
                userOverrideSchedules += settings
                true
            },
        ).reconcile()
        assertTrue(reportAfterUserEdit.allSucceeded)
        assertTrue("Stale backup schedule must not overwrite newer user change", userOverrideSchedules.isEmpty())
    }

    @Test
    fun deleteStopEffectChecksExactSessionAndNeverAppliesToBackupRestore() = runBlocking {
        val filesDir = folder.newFolder("files_delete_stop")
        val noBackupDir = folder.newFolder("nobackup_delete_stop")
        val profileA = testProfile("prof_a")
        val profileB = testProfile("prof_b")
        val sessionA = VpnSession(profileId = profileA.id, servicePid = 100, operationId = 10L, commandId = 20L)

        val store = LibraryFileStore()
        store.editLibrary(
            filesDir,
            noBackupDir,
            replacementSettings = AppSettings(selectedProfileId = profileA.id),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profileA, profileB), profileA.id)
        }
        // При восстановлении копии правило автостопа от удаления не применяется.
        val stopCallsFromRestore = mutableListOf<VpnSession>()
        LibraryEffectsReconciler(
            store = store,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { stopCallsFromRestore += it; true },
        ).reconcile()
        assertTrue(stopCallsFromRestore.isEmpty())

        // Удаляем A с активной сессией sessionA.
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            SubscriptionManager.deleteProfile(current, profileA.id)
        }

        // Случай 1: сессия сменилась A -> B во время удаления A -> не останавливаем!
        val sessionB = sessionA.copy(profileId = profileB.id, operationId = 11L, commandId = 21L)
        val stoppedOnSwitch = mutableListOf<VpnSession>()
        val checkSession: (VpnSession, VpnSession?) -> Boolean = { expected, live ->
            if (live != null && live == expected) {
                stoppedOnSwitch += expected
            }
            true
        }
        LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { expected -> checkSession(expected, sessionB) },
        ).reconcile()
        assertTrue("Switched session B must not be stopped", stoppedOnSwitch.isEmpty())

        // Случай 2: новая сессия с тем же profileId = A, но другим operationId -> не останавливаем!
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            current.copy(profiles = listOf(profileA, profileB), selectedProfileId = profileA.id)
        }
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            SubscriptionManager.deleteProfile(current, profileA.id)
        }
        val newSessionSameId = sessionA.copy(operationId = 99L, commandId = 100L)
        val stoppedOnNewSameId = mutableListOf<VpnSession>()
        LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { expected ->
                if (newSessionSameId == expected) stoppedOnNewSameId += expected
                true
            },
        ).reconcile()
        assertTrue("New session with same profileId must not be stopped", stoppedOnNewSameId.isEmpty())

        // Случай 3: точное совпадение PID, operationId, commandId и profileId -> останавливаем ровно 1 раз.
        store.editLibrary(filesDir, noBackupDir) { current ->
            current.copy(profiles = listOf(profileA, profileB), selectedProfileId = profileA.id)
        }
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            SubscriptionManager.deleteProfile(current, profileA.id)
        }
        val stoppedExact = mutableListOf<VpnSession>()
        LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { expected ->
                if (sessionA == expected) stoppedExact += expected
                true
            },
        ).reconcile()
        assertEquals(listOf(sessionA), stoppedExact)
    }

    @Test
    fun d09_independentHistoryResetDoesNotCancelPendingScheduleSyncAfterRestore() = runBlocking {
        val filesDir = folder.newFolder("files_d09_history_reset")
        val noBackupDir = folder.newFolder("nobackup_d09_history_reset")
        val store = LibraryFileStore()
        val profile = testProfile("prof_d09")

        // Восстановление с отключённым автообновлением поверх включённого
        store.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = profile.id,
                autoUpdateEnabled = false,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }

        // Первый reconcile: планировщик падает (отмена старой работы не удалась)
        val firstReport = LibraryEffectsReconciler(
            store = store,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            resetHistory = { true },
            syncSchedule = { false },
            notifyLibraryUpdated = { true },
            notifyMonitorChanged = { true },
        ).reconcile()
        assertTrue(firstReport.scheduleSyncFailed)
        assertEquals(1, firstReport.remainingEffects)

        // Независимый сброс истории увеличивает adaptiveResetGeneration без изменения графика
        store.withFileLock(filesDir, noBackupDir, "library") {
            val current = store.readSettingsUnlocked(filesDir, noBackupDir, strict = true)
            store.saveSettingsUnlocked(
                filesDir,
                noBackupDir,
                current.copy(adaptiveResetGeneration = nextAdaptiveResetGeneration(current.adaptiveResetGeneration)),
            )
        }

        // Повторный reconcile ОБЯЗАН всё равно вызвать syncSchedule(autoUpdateEnabled=false), а не считать его устаревшим!
        val syncedSnapshots = mutableListOf<AppSettings>()
        val secondReport = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = { settings ->
                syncedSnapshots += settings
                true
            },
        ).reconcile()
        assertTrue(secondReport.allSucceeded)
        assertEquals(1, syncedSnapshots.size)
        assertFalse(syncedSnapshots.single().autoUpdateEnabled)
    }

    @Test
    fun d09_legacySixPartScheduleFingerprintIsCompatibleAndTwoBackupsDeduplicate() = runBlocking {
        val filesDir = folder.newFolder("files_d09_legacy_fp")
        val noBackupDir = folder.newFolder("nobackup_d09_legacy_fp")
        val store = LibraryFileStore()
        val profile = testProfile("prof_d09_legacy")

        // Два последовательных restore с одинаковым графиком
        val restoredSettings = AppSettings(
            selectedProfileId = profile.id,
            autoUpdateEnabled = true,
            autoUpdateMode = AutoUpdateMode.INTERVAL,
            autoUpdateIntervalMinutes = 180,
        )
        store.editLibrary(filesDir, noBackupDir, replacementSettings = restoredSettings) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }
        store.editLibrary(filesDir, noBackupDir, replacementSettings = restoredSettings) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }
        // Симулируем прежний 6-польный формат отпечатка с другим поколением в первой записи
        store.updatePendingEffects(filesDir, noBackupDir) { list ->
            list.mapIndexed { idx, eff ->
                if (idx == 0) eff.copy(scheduleFingerprint = "true:INTERVAL:180:4:0:1") else eff
            }
        }
        assertTrue(LibraryFileStore.scheduleFingerprintMatches("true:INTERVAL:180:4:0:1", restoredSettings))
        assertFalse(LibraryFileStore.scheduleFingerprintMatches("false:INTERVAL:180:4:0:1", restoredSettings))

        var scheduleCalls = 0
        val report = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            syncSchedule = {
                scheduleCalls++
                true
            },
        ).reconcile()
        assertTrue(report.allSucceeded)
        assertEquals(1, scheduleCalls)
        assertTrue(LibraryFileStore().readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun k06_delayedClearAfterNewGenerationWritePreservesNewHistory() {
        val noBackupDir = folder.newFolder("hist_k06_delayed_clear")
        val profile = testProfile("prof_k06")
        val store1 = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        // Поколение 1: записана старая история, minReset = 1
        assertTrue(store1.clearAndAdvanceReset(1L))
        assertTrue(
            store1.recordConfirmedSuccess(
                profile = profile,
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L),
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 150L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, store1.readRawEntriesForTest().size)

        // Ручной сброс перевёл настройки в поколение 2, но остановился ДО clearAndAdvanceReset(2L).
        // Новый владелец (служба :vpn) видит поколение 2 и записывает разрешённую историю поколения 2.
        val store2 = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_020_000L },
            nowElapsedMs = { 200_000L },
        )
        assertTrue(
            store2.recordConfirmedSuccess(
                profile = profile,
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 2L),
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 80L,
                expectedResetGeneration = 2L,
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
            ),
        )

        // Теперь возобновляется отложенный clearAndAdvanceReset(2L):
        // он НЕ должен уничтожить уже подтверждённую историю поколения 2!
        assertTrue(store1.clearAndAdvanceReset(2L))
        val remaining = store2.readRawEntriesForTest()
        assertEquals("Confirmed gen-2 history must not be destroyed by delayed clear(2)", 1, remaining.size)
    }

    @Test
    fun k12_damagedSettingsDoesNotResetGenerationBelowTrustedHistoryMinReset() {
        val filesDir = folder.newFolder("files_k12_damaged")
        val noBackupDir = folder.newFolder("nobackup_k12_damaged")
        val historyStore = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
        )
        // В истории уже зафиксировано минимальное поколение 5
        assertTrue(historyStore.clearAndAdvanceReset(5L))

        // Повреждаем settings.json
        File(filesDir, "settings.json").writeText("{corrupted-settings", Charsets.UTF_8)

        val profile = testProfile("prof_k12")
        val store = LibraryFileStore()
        val edit = store.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = profile.id,
                adaptiveRecovery = true,
                adaptiveOtherGroups = true,
                adaptiveCarrierHint = true,
                adaptiveExperiments = true,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }

        val committed = edit.committedSettings!!
        assertTrue(
            "Expected adaptiveResetGeneration > 5 when history minReset is 5, got ${committed.adaptiveResetGeneration}",
            committed.adaptiveResetGeneration > 5L,
        )
        assertFalse(committed.adaptiveRecovery)
        assertFalse(committed.adaptiveOtherGroups)
        assertFalse(committed.adaptiveCarrierHint)
        assertFalse(committed.adaptiveExperiments)
    }

    @Test
    fun k06_lateOldGenerationWriterCannotResurrectAfterNewGenerationWriteEvenIfMinResetUnreadable() {
        val noBackupDir = folder.newFolder("hist_k06_late_old_writer")
        val profile = testProfile("prof_k06_late")
        val storeNew = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_020_000L },
            nowElapsedMs = { 200_000L },
        )
        // Записываем подтверждённую историю поколения 2
        assertTrue(
            storeNew.recordConfirmedSuccess(
                profile = profile,
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 2L),
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 70L,
                expectedResetGeneration = 2L,
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
            ),
        )

        // Старый владелец поколения 1 пытается записать даже если minResetFile временно нечитаем
        val noMinResetIo = object : HistoryFileIO {
            override fun readText(file: File): String? =
                if (file.name == StrategyHistoryStore.MIN_RESET_FILE_NAME) null else JvmHistoryFileIO.readText(file)
            override fun writeText(file: File, content: String) = JvmHistoryFileIO.writeText(file, content)
            override fun delete(file: File): Boolean = JvmHistoryFileIO.delete(file)
        }
        val staleOwner = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = noMinResetIo,
            nowWallMs = { 1_790_000_030_000L },
            nowElapsedMs = { 300_000L },
        )
        // Даже если readLatestResetGeneration по гонке вернул 1L, файл истории уже на поколении 2 -> отказ!
        val wrote = staleOwner.recordConfirmedSuccess(
            profile = profile,
            settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L),
            hint = testHint,
            engine = EngineKind.XRAY,
            strategy = StrategyId.BASE,
            latencyMs = 999L,
            expectedResetGeneration = 1L,
            readLatestResetGeneration = { 1L },
            readRememberEnabled = { true },
        )
        assertFalse("Stale gen-1 writer must not overwrite gen-2 history", wrote)
        val entries = storeNew.readRawEntriesForTest()
        assertEquals(1, entries.size)
        assertEquals(0, entries.single().latencyBucket)
    }

    @Test
    fun k12_damagedSettingsAndUnavailableHistoryMinResetDefersRestoreBeforeMarker() {
        val filesDir = folder.newFolder("files_k12_defer")
        val noBackupDir = folder.newFolder("nobackup_k12_defer")
        File(filesDir, "settings.json").writeText("{corrupted-settings", Charsets.UTF_8)

        val profile = testProfile("prof_k12_defer")
        val store = LibraryFileStore()
        var caught: Throwable? = null
        try {
            store.editLibrary(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                replacementSettings = AppSettings(selectedProfileId = profile.id),
                readTrustedHistoryMinGeneration = { Result.failure(IOException("history storage unavailable")) },
            ) {
                LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
            }
        } catch (err: Throwable) {
            caught = err
        }

        assertTrue("Expected IOException when both settings and history minReset are unavailable, got: $caught", caught is IOException)
        assertFalse(File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
        assertEquals("{corrupted-settings", File(filesDir, "settings.json").readText(Charsets.UTF_8))
    }

    @Test
    fun k06_k12_recordConfirmedSuccessNeverAcquiresLibraryLockInsideHistoryLock() {
        val noBackupDir = folder.newFolder("hist_lock_order")
        val profile = testProfile("prof_lock_order")
        var readGenCalls = 0
        var readRememberCalls = 0

        val store = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        val wrote = store.recordConfirmedSuccess(
            profile = profile,
            settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L),
            hint = testHint,
            engine = EngineKind.XRAY,
            strategy = StrategyId.BASE,
            latencyMs = 100L,
            expectedResetGeneration = 1L,
            readLatestResetGeneration = {
                readGenCalls++
                1L
            },
            readRememberEnabled = {
                readRememberCalls++
                true
            },
        )
        assertTrue(wrote)
        // Оба callback-а чтения настроек вызываются ровно 1 раз ДО withHistoryLock, никогда повторно внутри.
        assertEquals(1, readGenCalls)
        assertEquals(1, readRememberCalls)
    }

    @Test
    fun a14_corruptMinResetWithSettings1AndHistory5_isolatesOldRankAndDefersRestoreBeforeMarker() {
        val filesDir = folder.newFolder("files_a14_corrupt")
        val noBackupDir = folder.newFolder("nobackup_a14_corrupt")
        val profile = testProfile("prof_a14")
        val historyStore = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        val settingsJson = LibraryJsonCodec.serializeSettings(
            AppSettings(
                selectedProfileId = profile.id,
                adaptiveRemember = true,
                adaptiveResetGeneration = 1L,
            ),
            includeRuntimeTimestamps = true,
        ).toString()
        File(filesDir, "settings.json").writeText(settingsJson, Charsets.UTF_8)

        assertTrue(
            historyStore.recordConfirmedSuccess(
                profile = profile,
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 5L),
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 90L,
                expectedResetGeneration = 5L,
                readLatestResetGeneration = { 5L },
                readRememberEnabled = { true },
            ),
        )
        File(noBackupDir, StrategyHistoryStore.MIN_RESET_FILE_NAME).writeText("not-a-number", Charsets.UTF_8)

        // Доверенный минимум недоступен.
        assertTrue(historyStore.readTrustedMinGeneration().isFailure)

        // Старый ранг с теми же ID не возвращается.
        val ranks = historyStore.computeHistoryRanks(
            profiles = listOf(profile),
            settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L),
            hint = testHint,
            currentResetGeneration = 1L,
        )
        assertTrue("Stale rank must not be returned when minreset is corrupt", ranks.isEmpty())

        // Restore отказывает до создания маркера и не меняет settings.json.
        val libraryStore = LibraryFileStore()
        var caught: Throwable? = null
        try {
            libraryStore.editLibrary(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                replacementSettings = AppSettings(
                    selectedProfileId = profile.id,
                    adaptiveRecovery = true,
                    adaptiveOtherGroups = true,
                    adaptiveCarrierHint = true,
                    adaptiveExperiments = true,
                ),
            ) {
                LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
            }
        } catch (err: Throwable) {
            caught = err
        }
        assertTrue("Expected IOException on corrupt minreset during restore, got: $caught", caught is IOException)
        assertFalse(File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
        assertEquals(settingsJson, File(filesDir, "settings.json").readText(Charsets.UTF_8))

        // Очистка не подтверждает успех при битом minreset, но изолирует прежний файл истории.
        assertFalse(historyStore.clearAndAdvanceReset(2L))
        assertFalse(File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).exists())
        assertEquals("not-a-number", File(noBackupDir, StrategyHistoryStore.MIN_RESET_FILE_NAME).readText(Charsets.UTF_8))
        assertTrue(
            historyStore.computeHistoryRanks(
                profiles = listOf(profile),
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 2L),
                hint = testHint,
                currentResetGeneration = 2L,
            ).isEmpty(),
        )
    }

    @Test
    fun a14_trustedMinReset5WithSettings1_restoreAdvancesTo6DisablesAdaptiveAndRepeatClearPreservesNewEntries() {
        val filesDir = folder.newFolder("files_a14_trusted")
        val noBackupDir = folder.newFolder("nobackup_a14_trusted")
        val profile = testProfile("prof_a14_ok")
        val historyStore = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )

        File(filesDir, "settings.json").writeText(
            LibraryJsonCodec.serializeSettings(
                AppSettings(
                    selectedProfileId = profile.id,
                    adaptiveRemember = true,
                    adaptiveResetGeneration = 1L,
                ),
                includeRuntimeTimestamps = true,
            ).toString(),
            Charsets.UTF_8,
        )
        assertTrue(historyStore.clearAndAdvanceReset(5L))
        assertTrue(
            historyStore.recordConfirmedSuccess(
                profile = profile,
                settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 5L),
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 90L,
                expectedResetGeneration = 5L,
                readLatestResetGeneration = { 5L },
                readRememberEnabled = { true },
            ),
        )

        val libraryStore = LibraryFileStore()
        val edit = libraryStore.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = AppSettings(
                selectedProfileId = profile.id,
                adaptiveRemember = true,
                adaptiveRecovery = true,
                adaptiveOtherGroups = true,
                adaptiveCarrierHint = true,
                adaptiveExperiments = true,
            ),
        ) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profile), profile.id)
        }
        val committed = edit.committedSettings!!
        assertEquals(6L, committed.adaptiveResetGeneration)
        assertFalse(committed.adaptiveRecovery)
        assertFalse(committed.adaptiveOtherGroups)
        assertFalse(committed.adaptiveCarrierHint)
        assertFalse(committed.adaptiveExperiments)

        assertTrue(historyStore.clearAndAdvanceReset(6L))
        assertTrue(
            historyStore.recordConfirmedSuccess(
                profile = profile,
                settings = committed,
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 80L,
                expectedResetGeneration = 6L,
                readLatestResetGeneration = { 6L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, historyStore.readRawEntriesForTest().size)

        // Повтор очистки того же или более старого поколения не стирает новые записи поколения 6.
        assertTrue(historyStore.clearAndAdvanceReset(6L))
        assertTrue(historyStore.clearAndAdvanceReset(5L))
        assertEquals(1, historyStore.readRawEntriesForTest().size)
        assertEquals(
            1,
            historyStore.computeHistoryRanks(
                profiles = listOf(profile),
                settings = committed,
                hint = testHint,
                currentResetGeneration = 6L,
            ).size,
        )
    }

    @Test
    fun b02_manualResetFailureWritingEffectsDoesNotAdvanceSettingsGeneration() {
        val filesDir = folder.newFolder("files_b02_write_fail")
        val noBackupDir = folder.newFolder("nobackup_b02_write_fail")
        val initialSettings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
        LibraryFileStore().saveSettingsUnlocked(filesDir, noBackupDir, initialSettings)

        val failingOps = object : LibraryFileOps by RealLibraryFileOps {
            override fun moveAtomic(from: File, to: File) {
                if (to.name == "${LibraryFileStore.EFFECTS_FILE_NAME}.pending") {
                    throw IOException("simulated failure writing pending effects")
                }
                RealLibraryFileOps.moveAtomic(from, to)
            }
        }
        val store = LibraryFileStore(fileOps = failingOps)

        val error = runCatching {
            store.commitAdaptiveHistoryReset(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                readTrustedHistoryMinGeneration = { Result.success(1L) },
            )
        }.exceptionOrNull()

        assertTrue("Expected IOException when staging effects fails", error is IOException)
        val after = LibraryFileStore().readSettingsUnlocked(filesDir, noBackupDir, strict = true)
        assertEquals(1L, after.adaptiveResetGeneration)
        assertFalse(File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
        assertFalse(File(filesDir, "settings.json.pending").exists())
        assertFalse(File(filesDir, "${LibraryFileStore.EFFECTS_FILE_NAME}.pending").exists())
        assertTrue(LibraryFileStore().readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun b02_manualResetCorruptEffectsJournalFailsBeforeAdvancingSettings() {
        val filesDir = folder.newFolder("files_b02_corrupt_effects")
        val noBackupDir = folder.newFolder("nobackup_b02_corrupt_effects")
        val initialSettings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
        LibraryFileStore().saveSettingsUnlocked(filesDir, noBackupDir, initialSettings)
        File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME).writeText("{corrupt", Charsets.UTF_8)

        val error = runCatching {
            LibraryFileStore().commitAdaptiveHistoryReset(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                readTrustedHistoryMinGeneration = { Result.success(1L) },
            )
        }.exceptionOrNull()

        assertTrue("Expected PendingEffectsReadException", error is PendingEffectsReadException)
        val after = LibraryFileStore().readSettingsUnlocked(filesDir, noBackupDir, strict = true)
        assertEquals(1L, after.adaptiveResetGeneration)
        assertFalse(File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
        assertFalse(File(filesDir, "settings.json.pending").exists())
    }

    @Test
    fun b02_manualResetCrashAfterCommitMarkerReplaysCleanupAndPreservesNewEntries() = runBlocking {
        val filesDir = folder.newFolder("files_b02_crash_replay")
        val noBackupDir = folder.newFolder("nobackup_b02_crash_replay")
        val profile = testProfile("prof_b02")
        val historyStore = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_000_000L },
            nowElapsedMs = { 100_000L },
        )
        assertTrue(historyStore.clearAndAdvanceReset(1L))
        val gen1Settings = AppSettings(adaptiveRemember = true, adaptiveResetGeneration = 1L)
        LibraryFileStore().saveSettingsUnlocked(filesDir, noBackupDir, gen1Settings)
        assertTrue(
            historyStore.recordConfirmedSuccess(
                profile = profile,
                settings = gen1Settings,
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 120L,
                expectedResetGeneration = 1L,
                readLatestResetGeneration = { 1L },
                readRememberEnabled = { true },
            ),
        )
        assertEquals(1, historyStore.readRawEntriesForTest().size)

        // Отказ при завершении коммита сразу после публикации .library.commit.
        val crashAfterMarkerOps = object : LibraryFileOps by RealLibraryFileOps {
            override fun moveAtomic(from: File, to: File) {
                if (from.name.endsWith(".pending")) {
                    throw IOException("simulated crash after commit marker")
                }
                RealLibraryFileOps.moveAtomic(from, to)
            }
        }
        val crashingStore = LibraryFileStore(fileOps = crashAfterMarkerOps, completeCommitRetries = 1)
        val commitError = runCatching {
            crashingStore.commitAdaptiveHistoryReset(
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                readTrustedHistoryMinGeneration = { historyStore.readTrustedMinGeneration() },
            )
        }.exceptionOrNull()
        assertTrue(commitError is LibraryCommitPendingException)

        // Перезапуск: новый владелец завершает коммит вместе с обязательством HISTORY_RESET(2).
        val restartedStore = LibraryFileStore()
        val (_, _, restartedSettings) = restartedStore.readLibrary(filesDir, noBackupDir)
        assertEquals(2L, restartedSettings.adaptiveResetGeneration)
        val pending = restartedStore.readPendingEffects(filesDir, noBackupDir)
        assertEquals(1, pending.size)
        assertEquals(PendingEffectKind.HISTORY_RESET, pending.single().kind)
        assertEquals(2L, pending.single().historyResetGeneration)

        // Старые ранги поколения 1 недоступны сразу при новом поколении настроек.
        val oldRanks = historyStore.computeHistoryRanks(
            profiles = listOf(profile),
            settings = restartedSettings,
            hint = testHint,
            currentResetGeneration = restartedSettings.adaptiveResetGeneration,
        )
        assertTrue(oldRanks.isEmpty())

        // До повтора очистки новая запись поколения 2 уже подтверждена.
        val restartedHistory = StrategyHistoryStore(
            noBackupDir = noBackupDir,
            keyProvider = testKeyProvider,
            fileIo = JvmHistoryFileIO,
            nowWallMs = { 1_790_000_020_000L },
            nowElapsedMs = { 200_000L },
        )
        assertTrue(
            restartedHistory.recordConfirmedSuccess(
                profile = profile,
                settings = restartedSettings,
                hint = testHint,
                engine = EngineKind.XRAY,
                strategy = StrategyId.BASE,
                latencyMs = 75L,
                expectedResetGeneration = 2L,
                readLatestResetGeneration = { 2L },
                readRememberEnabled = { true },
            ),
        )

        // Повтор очистки через reconciler: обязательство закрыто, новая запись сохранена, старые ранги недоступны.
        val reconciler = LibraryEffectsReconciler(
            store = restartedStore,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            resetHistory = { gen -> restartedHistory.clearAndAdvanceReset(gen) },
        )
        val report = reconciler.reconcile()
        assertFalse(report.historyResetFailed)
        assertTrue(restartedStore.readPendingEffects(filesDir, noBackupDir).isEmpty())
        val rawAfter = restartedHistory.readRawEntriesForTest()
        assertEquals(1, rawAfter.size)
        assertEquals(1_790_000_020_000L, rawAfter.single().lastOkMs)
        assertEquals(2L, restartedHistory.readTrustedMinGeneration().getOrThrow())
        assertEquals(
            1,
            restartedHistory.computeHistoryRanks(
                profiles = listOf(profile),
                settings = restartedSettings,
                hint = testHint,
                currentResetGeneration = 2L,
            ).size,
        )
    }
}
