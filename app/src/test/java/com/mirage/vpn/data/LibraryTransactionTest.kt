package com.mirage.vpn.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LibraryTransactionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FaultyFileOps(
        private val onWrite: (File) -> Unit = {},
        private val onMove: (File, File) -> Unit = { _, _ -> },
        private val onDelete: (File) -> Boolean? = { null },
    ) : LibraryFileOps {
        override fun writeText(file: File, content: String) {
            onWrite(file)
            RealLibraryFileOps.writeText(file, content)
        }

        override fun moveAtomic(from: File, to: File) {
            onMove(from, to)
            RealLibraryFileOps.moveAtomic(from, to)
        }

        override fun delete(file: File): Boolean {
            onDelete(file)?.let { return it }
            return RealLibraryFileOps.delete(file)
        }
    }

    private fun seedInitialLibrary(filesDir: File, noBackupDir: File): Triple<List<SubscriptionGroup>, List<VpnProfile>, AppSettings> {
        val store = LibraryFileStore()
        val oldSub = SubscriptionGroup(id = "sub_old", name = "Old Group", url = "https://old.example/sub")
        val oldProfile = VpnProfile(
            id = "prof_old",
            name = "Old Server",
            protocol = ProfileProtocol.VLESS,
            address = "old.example.net",
            port = 443,
            rawUri = "vless://11111111-1111-1111-1111-111111111111@old.example.net:443#Old",
            configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""",
            subscriptionId = oldSub.id,
        )
        val oldSettings = AppSettings(
            selectedProfileId = oldProfile.id,
            mtu = 1380,
            dnsServer = "8.8.8.8",
            adaptiveResetGeneration = 2L,
        )
        store.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = oldSettings,
        ) {
            LibraryState(listOf(oldSub), listOf(oldProfile), oldProfile.id)
        }
        // Сбросим служебный эффект от seed, чтобы старт тестов был чистым.
        store.updatePendingEffects(filesDir, noBackupDir) { emptyList() }
        return store.readLibrary(filesDir, noBackupDir)
    }

    private fun newLibraryPayload(): Triple<List<SubscriptionGroup>, List<VpnProfile>, AppSettings> {
        val newSub = SubscriptionGroup(id = "sub_new", name = "New Group", url = "https://new.example/sub")
        val newProfile = VpnProfile(
            id = "prof_new",
            name = "New Server",
            protocol = ProfileProtocol.TROJAN,
            address = "new.example.net",
            port = 8443,
            rawUri = "trojan://secret-pass@new.example.net:8443#New",
            configJson = """{"outbounds":[{"protocol":"trojan","tag":"proxy"}]}""",
            subscriptionId = newSub.id,
            dedupKey = "dedup_new_1",
        )
        val newSettings = AppSettings(
            selectedProfileId = newProfile.id,
            mtu = 1420,
            dnsServer = "9.9.9.9",
            adaptiveRecovery = true,
            adaptiveOtherGroups = true,
        )
        return Triple(listOf(newSub), listOf(newProfile), newSettings)
    }

    @Test
    fun failureBeforeMarkerAtEveryStagingStepPreservesOldLibraryAndStampAndHistory() {
        val failureTargets = listOf(
            "subscriptions.json.pending",
            "profiles.json.pending",
            "settings.json.pending",
            ".library.effects.json.pending",
            ".library.commit",
        )

        for (targetName in failureTargets) {
            val filesDir = folder.newFolder("files_pre_${targetName.replace('.', '_')}")
            val noBackupDir = folder.newFolder("nobackup_pre_${targetName.replace('.', '_')}")
            val (oldSubs, oldProfiles, oldSettings) = seedInitialLibrary(filesDir, noBackupDir)
            val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)
            val historyFile = File(noBackupDir, AdaptiveLibraryStamp.HISTORY_FILE_NAME).apply {
                writeText("""{"v":1,"reset":3,"entries":[]}""")
            }
            val (newSubs, newProfiles, newSettings) = newLibraryPayload()

            val faultyStore = LibraryFileStore(
                fileOps = FaultyFileOps(
                    onMove = { _, to ->
                        if (to.name == targetName) {
                            throw IOException("Injected pre-marker failure on $targetName")
                        }
                    },
                ),
            )

            var thrown: Throwable? = null
            try {
                faultyStore.editLibrary(
                    filesDir = filesDir,
                    noBackupDir = noBackupDir,
                    replacementSettings = newSettings,
                ) {
                    LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
                }
            } catch (err: Throwable) {
                thrown = err
            }

            assertNotNull("Expected failure for $targetName", thrown)
            assertFalse(
                "Pre-marker failure on $targetName must not be LibraryCommitPendingException",
                thrown is LibraryCommitPendingException,
            )
            assertFalse(
                "Commit marker must not exist on pre-marker failure ($targetName)",
                File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists(),
            )

            // Второй независимый владелец читает полностью старую библиотеку.
            val secondOwner = LibraryFileStore()
            val (readSubs, readProfiles, readSettings) = secondOwner.readLibrary(filesDir, noBackupDir)
            assertEquals("Subscriptions changed on $targetName", oldSubs, readSubs)
            assertEquals("Profiles changed on $targetName", oldProfiles, readProfiles)
            assertEquals("Settings changed on $targetName", oldSettings, readSettings)
            assertEquals("Stamp rotated before marker on $targetName", stampBefore, AdaptiveLibraryStamp.read(noBackupDir))
            assertTrue("History deleted before marker on $targetName", historyFile.exists())
            assertTrue("Effects mutated before marker on $targetName", secondOwner.readPendingEffects(filesDir, noBackupDir).isEmpty())
        }
    }

    @Test
    fun failureAfterMarkerAtEveryCommitStepReturnsCommitPendingAndSecondOwnerCompletesCleanly() {
        val postMarkerTargets = listOf(
            "subscriptions.json",
            "profiles.json",
            "settings.json",
            ".library.effects.json",
            ".library.commit",
        )

        for (targetName in postMarkerTargets) {
            val filesDir = folder.newFolder("files_post_${targetName.replace('.', '_')}")
            val noBackupDir = folder.newFolder("nobackup_post_${targetName.replace('.', '_')}")
            seedInitialLibrary(filesDir, noBackupDir)
            val (newSubs, newProfiles, newSettings) = newLibraryPayload()

            val persistentFault = FaultyFileOps(
                onMove = { _, to ->
                    if (targetName != ".library.commit" && to.name == targetName) {
                        throw IOException("Injected post-marker move failure on $targetName")
                    }
                },
                onDelete = { file ->
                    if (targetName == ".library.commit" && file.name == ".library.commit") {
                        false
                    } else {
                        null
                    }
                },
            )
            val owner1 = LibraryFileStore(fileOps = persistentFault, completeCommitRetries = 2)

            var thrown: Throwable? = null
            try {
                owner1.editLibrary(
                    filesDir = filesDir,
                    noBackupDir = noBackupDir,
                    replacementSettings = newSettings,
                ) {
                    LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
                }
            } catch (err: Throwable) {
                thrown = err
            }

            assertTrue(
                "Post-marker failure on $targetName must throw LibraryCommitPendingException, got $thrown",
                thrown is LibraryCommitPendingException,
            )
            val pendingEx = thrown as LibraryCommitPendingException
            assertNotNull("Operation ID should be present for $targetName", pendingEx.operationId)
            assertTrue(
                "Marker must still exist while failure persists ($targetName)",
                File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists(),
            )

            // При сохраняющемся отказе ФС повторное чтение НЕ возвращает смешанную библиотеку.
            var readThrown: Throwable? = null
            try {
                owner1.readLibrary(filesDir, noBackupDir)
            } catch (err: Throwable) {
                readThrown = err
            }
            assertTrue(
                "Persistent fault must keep throwing LibraryCommitPendingException on read ($targetName)",
                readThrown is LibraryCommitPendingException,
            )

            // Новый экземпляр хранилища (второй владелец / перезапуск) завершает применение.
            val owner2 = LibraryFileStore(fileOps = RealLibraryFileOps)
            val (readSubs, readProfiles, readSettings) = owner2.readLibrary(filesDir, noBackupDir)
            assertFalse(
                "Marker must be removed after second owner completes ($targetName)",
                File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists(),
            )
            assertEquals("Subscriptions mismatch after recovery ($targetName)", newSubs, readSubs)
            assertEquals("Profiles mismatch after recovery ($targetName)", newProfiles, readProfiles)
            assertEquals("Selected profile mismatch ($targetName)", newSettings.selectedProfileId, readSettings.selectedProfileId)
            assertEquals("MTU mismatch ($targetName)", newSettings.mtu, readSettings.mtu)
            assertEquals("DNS mismatch ($targetName)", newSettings.dnsServer, readSettings.dnsServer)
            assertFalse("Adaptive recovery must be forced off on restore ($targetName)", readSettings.adaptiveRecovery)
            assertFalse("Adaptive other groups must be forced off on restore ($targetName)", readSettings.adaptiveOtherGroups)
            assertEquals("Reset generation must advance ($targetName)", 2L, readSettings.adaptiveResetGeneration)

            val effects = owner2.readPendingEffects(filesDir, noBackupDir)
            assertEquals("Pending effect must survive commit ($targetName)", 1, effects.size)
            assertEquals(PendingEffectKind.BACKUP_RESTORE, effects.single().kind)
            assertEquals(2L, effects.single().historyResetGeneration)
            assertTrue(effects.single().syncSchedule)
            assertTrue(effects.single().notifyLibraryUpdated)
            assertTrue(effects.single().notifyMonitorChanged)
        }
    }

    @Test
    fun transientFailureAfterMarkerRetriesUnderSameLockAndSucceeds() {
        val filesDir = folder.newFolder("files_retry")
        val noBackupDir = folder.newFolder("nobackup_retry")
        seedInitialLibrary(filesDir, noBackupDir)
        val (newSubs, newProfiles, newSettings) = newLibraryPayload()

        var failOnce = true
        val store = LibraryFileStore(
            fileOps = FaultyFileOps(
                onMove = { _, to ->
                    if (to.name == "profiles.json" && failOnce) {
                        failOnce = false
                        throw IOException("Transient move error")
                    }
                },
            ),
            completeCommitRetries = 3,
        )

        val edit = store.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = newSettings,
        ) {
            LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
        }

        assertEquals(newProfiles, edit.after.profiles)
        assertFalse(File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
        val (_, readProfiles, _) = LibraryFileStore().readLibrary(filesDir, noBackupDir)
        assertEquals(newProfiles, readProfiles)
    }

    @Test
    fun legacyReadyMarkerCompletesCommitAndRepeatsSafely() {
        val filesDir = folder.newFolder("files_legacy_marker")
        val noBackupDir = folder.newFolder("nobackup_legacy_marker")
        val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)

        File(filesDir, "subscriptions.json").writeText("[]")
        File(filesDir, "profiles.json").writeText("[]")
        File(filesDir, "profiles.json.pending").writeText("[]")
        File(filesDir, "settings.json.pending").writeText(
            LibraryJsonCodec.serializeSettings(AppSettings(mtu = 1444), includeRuntimeTimestamps = true).toString(),
        )
        File(filesDir, ".library.commit").writeText("ready")

        val owner = LibraryFileStore()
        val (_, _, settings) = owner.readLibrary(filesDir, noBackupDir)
        assertEquals(1444, settings.mtu)
        assertFalse(File(filesDir, ".library.commit").exists())
        assertNotEquals(stampBefore, AdaptiveLibraryStamp.read(noBackupDir))

        // Повторное завершение идемпотентно.
        owner.completeCommit(filesDir, noBackupDir)
        assertEquals(1444, owner.readLibrary(filesDir, noBackupDir).third.mtu)
    }

    @Test
    fun noOpEditDoesNotCreateMarkerRotateStampOrAddEffects() {
        val filesDir = folder.newFolder("files_noop")
        val noBackupDir = folder.newFolder("nobackup_noop")
        seedInitialLibrary(filesDir, noBackupDir)
        val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)

        val store = LibraryFileStore()
        val edit = store.editLibrary(filesDir, noBackupDir) { it }
        assertFalse(edit.changed)
        assertFalse(File(filesDir, ".library.commit").exists())
        assertEquals(stampBefore, AdaptiveLibraryStamp.read(noBackupDir))
        assertTrue(store.readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun nextWritePreservesPreviousPendingEffectWithoutLoss() {
        val filesDir = folder.newFolder("files_preserve_effects")
        val noBackupDir = folder.newFolder("nobackup_preserve_effects")
        seedInitialLibrary(filesDir, noBackupDir)
        val (newSubs, newProfiles, newSettings) = newLibraryPayload()

        val store = LibraryFileStore()
        store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings) {
            LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
        }
        val activeSession = VpnSession(
            profileId = newProfiles.single().id,
            servicePid = 42,
            operationId = 7L,
            commandId = 9L,
        )
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = activeSession) { current ->
            current.copy(profiles = emptyList(), selectedProfileId = null)
        }

        val effects = LibraryFileStore().readPendingEffects(filesDir, noBackupDir)
        assertEquals(2, effects.size)
        assertEquals(PendingEffectKind.BACKUP_RESTORE, effects[0].kind)
        assertEquals(PendingEffectKind.DELETE_SESSION_STOP, effects[1].kind)
        assertEquals(activeSession, effects[1].stopSession)

        // В служебном файле нет URI, хостов и секретов.
        val rawEffects = File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME).readText()
        assertFalse(rawEffects.contains("secret-pass"))
        assertFalse(rawEffects.contains("new.example.net"))
        assertFalse(rawEffects.contains("trojan://"))
    }

    @Test
    fun cancellationAfterMarkerDeletionStillAllowsReconcileOnReopenWithoutOldUi() = runBlocking {
        val filesDir = folder.newFolder("files_cancel_after_commit")
        val noBackupDir = folder.newFolder("nobackup_cancel_after_commit")
        seedInitialLibrary(filesDir, noBackupDir)
        val (newSubs, newProfiles, newSettings) = newLibraryPayload()

        val owner1 = LibraryFileStore()
        var cancelled = false
        try {
            owner1.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings) {
                LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
            }
            // Имитируем отмену сразу после удаления маркера до возврата/оповещения.
            throw CancellationException("caller cancelled after commit")
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)

        // Переоткрытие вторым владельцем без участия прежнего UI.
        val owner2 = LibraryFileStore()
        val (subsAfter, profilesAfter, settingsAfter) = owner2.readLibrary(filesDir, noBackupDir)
        assertEquals(newSubs, subsAfter)
        assertEquals(newProfiles, profilesAfter)
        assertEquals(newSettings.mtu, settingsAfter.mtu)

        val steps = mutableListOf<String>()
        val reconciler = LibraryEffectsReconciler(
            store = owner2,
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            resetHistory = { gen ->
                steps += "history:$gen"
                true
            },
            syncSchedule = { s ->
                steps += "schedule:${s.adaptiveResetGeneration}"
                true
            },
            notifyLibraryUpdated = {
                steps += "notifyLibrary"
                true
            },
            notifyMonitorChanged = {
                steps += "notifyMonitor"
                true
            },
        )
        val report = reconciler.reconcile()
        assertTrue(report.allSucceeded)
        assertEquals(listOf("history:2", "schedule:2", "notifyLibrary", "notifyMonitor"), steps)
        assertTrue(owner2.readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun d08_corruptedEffectsJournalIsNotOverwrittenBySubsequentRestore() {
        val filesDir = folder.newFolder("files_d08_corrupt")
        val noBackupDir = folder.newFolder("nobackup_d08_corrupt")
        seedInitialLibrary(filesDir, noBackupDir)
        val (newSubs, newProfiles, newSettings) = newLibraryPayload()

        val store = LibraryFileStore()
        store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings) {
            LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
        }
        val effectsFile = File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME)
        assertTrue(effectsFile.exists())
        // Повреждаем только журнал последствий
        effectsFile.writeText("{corrupted-json", Charsets.UTF_8)

        // Вторая замена не должна молча затирать повреждённый журнал
        var caught: Throwable? = null
        try {
            store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings.copy(mtu = 1440)) {
                LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
            }
        } catch (err: Throwable) {
            caught = err
        }
        assertTrue("Expected failure on corrupted effects journal, got: $caught", caught is IOException)
        assertEquals("{corrupted-json", effectsFile.readText(Charsets.UTF_8))
    }

    @Test
    fun d08_invalidEntryAmongTwoValidEntriesFailsStrictParse() {
        val raw = """
            {
              "v": 1,
              "effects": [
                {"opId":"op-1","kind":"BACKUP_RESTORE","notifyLibraryUpdated":true},
                {"opId":"","kind":"UNKNOWN_KIND"},
                {"opId":"op-2","kind":"HISTORY_RESET","historyResetGeneration":3}
              ]
            }
        """.trimIndent()
        var caught: Throwable? = null
        try {
            PendingLibraryEffectsCodec.parse(raw)
        } catch (err: Throwable) {
            caught = err
        }
        assertTrue("Expected strict parse failure on invalid entry, got: $caught", caught != null)
    }

    @Test
    fun d08_parallelReadBySecondIndependentStoreInstanceDoesNotThrowOverlappingLock() {
        val filesDir = folder.newFolder("files_d08_parallel")
        val noBackupDir = folder.newFolder("nobackup_d08_parallel")
        seedInitialLibrary(filesDir, noBackupDir)

        val insideWrite = java.util.concurrent.CountDownLatch(1)
        val releaseWrite = java.util.concurrent.CountDownLatch(1)
        val writerStore = LibraryFileStore()
        val readerStore = LibraryFileStore()

        val writerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val readerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

        val writer = Thread {
            try {
                writerStore.editLibrary(filesDir, noBackupDir) { state ->
                    insideWrite.countDown()
                    releaseWrite.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    state.copy(
                        profiles = state.profiles.map { it.copy(name = "Renamed") },
                    )
                }
            } catch (t: Throwable) {
                writerError.set(t)
            }
        }
        val reader = Thread {
            try {
                assertTrue(insideWrite.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val (_, profiles, _) = readerStore.readLibrary(filesDir, noBackupDir)
                assertEquals("Renamed", profiles.single().name)
            } catch (t: Throwable) {
                readerError.set(t)
            }
        }
        writer.start()
        reader.start()
        assertTrue(insideWrite.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // Ждём, чтобы reader дошёл до ожидания блокировки, затем отпускаем writer
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100)
        while (reader.state == Thread.State.RUNNABLE && System.nanoTime() < deadline) {
            Thread.yield()
        }
        releaseWrite.countDown()
        writer.join(5000)
        reader.join(5000)

        assertTrue("Writer error: ${writerError.get()}", writerError.get() == null)
        assertTrue("Reader error: ${readerError.get()}", readerError.get() == null)
    }

    @Test
    fun d08_transientEffectsReadFailurePreservesJournalAndRecoversAfterIoFix() = runBlocking {
        val filesDir = folder.newFolder("files_d08_transient_io")
        val noBackupDir = folder.newFolder("nobackup_d08_transient_io")
        seedInitialLibrary(filesDir, noBackupDir)
        val (newSubs, newProfiles, newSettings) = newLibraryPayload()

        var failEffectsRead = false
        val store = LibraryFileStore(
            fileOps = object : LibraryFileOps {
                override fun readText(file: File): String {
                    if (failEffectsRead && file.name == LibraryFileStore.EFFECTS_FILE_NAME) {
                        throw IOException("Transient read error on effects journal")
                    }
                    return RealLibraryFileOps.readText(file)
                }

                override fun writeText(file: File, content: String) = RealLibraryFileOps.writeText(file, content)
                override fun moveAtomic(from: File, to: File) = RealLibraryFileOps.moveAtomic(from, to)
                override fun delete(file: File): Boolean = RealLibraryFileOps.delete(file)
            },
        )

        store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings) {
            LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
        }
        val journalBefore = File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME).readText(Charsets.UTF_8)

        // Временный отказ чтения журнала: reconcile сообщает об ошибке чтения и не трогает файл,
        // а вторая замена отказывает до маркера и сохраняет первый эффект.
        failEffectsRead = true
        val failedReport = LibraryEffectsReconciler(store, filesDir, noBackupDir).reconcile()
        assertTrue(failedReport.effectsReadFailed)
        assertEquals(PendingEffectsErrorReason.IO_ERROR, failedReport.effectsReadErrorReason)
        assertFalse(failedReport.allSucceeded)

        var secondRestoreError: Throwable? = null
        try {
            store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings.copy(mtu = 1460)) {
                LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
            }
        } catch (err: Throwable) {
            secondRestoreError = err
        }
        assertTrue(secondRestoreError is PendingEffectsReadException)
        assertEquals(journalBefore, File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME).readText(Charsets.UTF_8))

        // После исправления I/O второй restore сохраняет оба эффекта, и reconcile завершает всё.
        failEffectsRead = false
        store.editLibrary(filesDir, noBackupDir, replacementSettings = newSettings.copy(mtu = 1460)) {
            LibraryState(newSubs, newProfiles, newSettings.selectedProfileId)
        }
        val freshOwner = LibraryFileStore()
        assertEquals(2, freshOwner.readPendingEffects(filesDir, noBackupDir).size)

        val reportAfterFix = LibraryEffectsReconciler(freshOwner, filesDir, noBackupDir).reconcile()
        assertTrue(reportAfterFix.allSucceeded)
        assertEquals(2, reportAfterFix.processedOperations)
        assertTrue(freshOwner.readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun d10_libraryUpdatedEffectIsMinimalAndPingBatchDoesNotTouchEffectsJournal() = runBlocking {
        val filesDir = folder.newFolder("files_d10_minimal")
        val noBackupDir = folder.newFolder("nobackup_d10_minimal")
        seedInitialLibrary(filesDir, noBackupDir)

        val store = LibraryFileStore()
        // Пакет пинга (recordLibraryUpdatedEffect = false) не создаёт файл эффектов.
        store.editLibrary(filesDir, noBackupDir) { state ->
            state.copy(profiles = state.profiles.map { it.copy(latencyMs = 42L) })
        }
        assertFalse(File(filesDir, LibraryFileStore.EFFECTS_FILE_NAME).exists())

        // Импорт / обновление (recordLibraryUpdatedEffect = true) создаёт минимальный LIBRARY_UPDATED.
        store.editLibrary(filesDir, noBackupDir, recordLibraryUpdatedEffect = true) { state ->
            state.copy(profiles = state.profiles.map { it.copy(name = "Updated Server") })
        }
        val effects = LibraryFileStore().readPendingEffects(filesDir, noBackupDir)
        assertEquals(1, effects.size)
        val effect = effects.single()
        assertEquals(PendingEffectKind.LIBRARY_UPDATED, effect.kind)
        assertTrue(effect.notifyLibraryUpdated)
        assertFalse(effect.notifyMonitorChanged)
        assertFalse(effect.syncSchedule)
        assertEquals(null, effect.historyResetGeneration)
        assertEquals(null, effect.stopSession)

        var historyCalls = 0
        var scheduleCalls = 0
        var stopCalls = 0
        var notifyCalls = 0
        val report = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            resetHistory = { historyCalls++; true },
            syncSchedule = { scheduleCalls++; true },
            handleDeleteStop = { stopCalls++; true },
            notifyLibraryUpdated = { notifyCalls++; true },
        ).reconcile()
        assertTrue(report.allSucceeded)
        assertEquals(1, notifyCalls)
        assertEquals(0, historyCalls)
        assertEquals(0, scheduleCalls)
        assertEquals(0, stopCalls)
    }

    @Test
    fun d10_deleteSessionStopPolicyDistinguishesDeletedPresentMismatchAndReadError() {
        val target = VpnSession(profileId = "prof_a", servicePid = 100, operationId = 10L, commandId = 20L)
        val profileA = VpnProfile(
            id = "prof_a",
            name = "A",
            protocol = ProfileProtocol.VLESS,
            address = "a.example.net",
            port = 443,
            rawUri = "vless://11111111-1111-1111-1111-111111111111@a.example.net:443#A",
            configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""",
        )

        // 1. Удалён A, живая сессия совпадает полностью -> STOP_SESSION
        assertEquals(
            DeleteStopDecision.STOP_SESSION,
            DeleteSessionStopPolicy.evaluate(
                targetSession = target,
                readActiveSession = { Result.success(target) },
                readProfilesStrict = { Result.success(emptyList()) },
            ),
        )

        // 2. A снова есть в библиотеке -> SKIP_PROFILE_PRESENT
        assertEquals(
            DeleteStopDecision.SKIP_PROFILE_PRESENT,
            DeleteSessionStopPolicy.evaluate(
                targetSession = target,
                readActiveSession = { Result.success(target) },
                readProfilesStrict = { Result.success(listOf(profileA)) },
            ),
        )

        // 3. Другой PID -> SKIP_SESSION_MISMATCH
        assertEquals(
            DeleteStopDecision.SKIP_SESSION_MISMATCH,
            DeleteSessionStopPolicy.evaluate(
                targetSession = target,
                readActiveSession = { Result.success(target.copy(servicePid = 101)) },
                readProfilesStrict = { Result.success(emptyList()) },
            ),
        )

        // 4. Другая операция (новая сессия с тем же ID) -> SKIP_SESSION_MISMATCH
        assertEquals(
            DeleteStopDecision.SKIP_SESSION_MISMATCH,
            DeleteSessionStopPolicy.evaluate(
                targetSession = target,
                readActiveSession = { Result.success(target.copy(operationId = 11L)) },
                readProfilesStrict = { Result.success(emptyList()) },
            ),
        )

        // 5. Ошибка чтения профилей (не означает пустую библиотеку!) -> RETRY_READ_ERROR
        assertEquals(
            DeleteStopDecision.RETRY_READ_ERROR,
            DeleteSessionStopPolicy.evaluate(
                targetSession = target,
                readActiveSession = { Result.success(target) },
                readProfilesStrict = { Result.failure(IOException("profiles.json unreadable")) },
            ),
        )
    }

    @Test
    fun parseCommitMarkerDistinguishesLegacyReadyValidV2AndInvalidFormats() {
        assertEquals(CommitMarkerState.LegacyReady, LibraryFileStore.parseCommitMarkerText("ready"))
        assertEquals(CommitMarkerState.LegacyReady, LibraryFileStore.parseCommitMarkerText("  ready \n"))

        val validV2 = LibraryFileStore.formatCommitMarker("op-123")
        assertEquals(
            CommitMarkerState.ValidV2("op-123"),
            LibraryFileStore.parseCommitMarkerText(validV2),
        )

        val invalidSamples = listOf(
            "",
            "   \n\t  ",
            """{"v":2,"status":"ready","opI""",
            "unknown",
            """{"v":1,"status":"ready","opId":"op-1"}""",
            """{"v":3,"status":"ready","opId":"op-1"}""",
            """{"v":"2","status":"ready","opId":"op-1"}""",
            """{"v":2,"status":"pending","opId":"op-1"}""",
            """{"v":2,"status":"ready","opId":""}""",
            """{"v":2,"status":"ready","opId":"   "}""",
            """{"v":2,"status":"ready"}""",
            """{"v":2,"status":"ready","opId":42}""",
            """["ready"]""",
        )
        for (sample in invalidSamples) {
            val state = LibraryFileStore.parseCommitMarkerText(sample)
            assertTrue("Expected Invalid for <$sample>, got $state", state is CommitMarkerState.Invalid)
        }
    }

    @Test
    fun completeCommitDoesNotAdvancePendingForEmptyTruncatedOrUnreadableMarker() {
        val cases = listOf(
            "empty" to "",
            "truncated" to """{"v":2,"status":"ready","opId":"op-1""",
            "unknown_status" to """{"v":2,"status":"preparing","opId":"op-1"}""",
            "unreadable" to "ready",
        )
        for ((name, content) in cases) {
            val filesDir = folder.newFolder("files_marker_invalid_$name")
            val noBackupDir = folder.newFolder("nobackup_marker_invalid_$name")
            val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)
            val profiles = File(filesDir, "profiles.json").apply { writeText("old-profiles") }
            val pending = File(filesDir, "profiles.json.pending").apply { writeText("new-profiles") }
            val marker = File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).apply { writeText(content) }

            val store = if (name == "unreadable") {
                LibraryFileStore(
                    fileOps = object : LibraryFileOps {
                        override fun readText(file: File): String {
                            if (file.name == LibraryFileStore.COMMIT_MARKER_NAME) {
                                throw IOException("Simulated unreadable marker")
                            }
                            return RealLibraryFileOps.readText(file)
                        }

                        override fun writeText(file: File, content: String) = RealLibraryFileOps.writeText(file, content)
                        override fun moveAtomic(from: File, to: File) = RealLibraryFileOps.moveAtomic(from, to)
                        override fun delete(file: File): Boolean = RealLibraryFileOps.delete(file)
                    },
                )
            } else {
                LibraryFileStore()
            }

            var thrown: Throwable? = null
            try {
                store.completeCommit(filesDir, noBackupDir)
            } catch (err: Throwable) {
                thrown = err
            }

            assertTrue("Expected LibraryCommitPendingException for $name, got $thrown", thrown is LibraryCommitPendingException)
            assertEquals("Original file must remain untouched for $name", "old-profiles", profiles.readText(Charsets.UTF_8))
            assertTrue("Pending file must remain intact for $name", pending.exists())
            assertTrue("Invalid marker must remain on disk for $name", marker.exists())
            assertEquals("Stamp must not rotate on invalid marker ($name)", stampBefore, AdaptiveLibraryStamp.read(noBackupDir))
        }
    }

    @Test
    fun completeCommitAcceptsValidV2MarkerAndRepeatIsIdempotent() {
        val filesDir = folder.newFolder("files_valid_v2_marker")
        val noBackupDir = folder.newFolder("nobackup_valid_v2_marker")
        val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)
        val profiles = File(filesDir, "profiles.json").apply { writeText("old-profiles") }
        val pending = File(filesDir, "profiles.json.pending").apply { writeText("new-profiles") }
        val marker = File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).apply {
            writeText(LibraryFileStore.formatCommitMarker("op-v2-ok"))
        }

        val store = LibraryFileStore()
        store.completeCommit(filesDir, noBackupDir)
        assertEquals("new-profiles", profiles.readText(Charsets.UTF_8))
        assertFalse(pending.exists())
        assertFalse(marker.exists())
        val stampAfter = AdaptiveLibraryStamp.read(noBackupDir)
        assertNotEquals(stampBefore, stampAfter)

        // Повторное завершение идемпотентно и не меняет метку и файл.
        store.completeCommit(filesDir, noBackupDir)
        assertEquals("new-profiles", profiles.readText(Charsets.UTF_8))
        assertEquals(stampAfter, AdaptiveLibraryStamp.read(noBackupDir))
    }
}
