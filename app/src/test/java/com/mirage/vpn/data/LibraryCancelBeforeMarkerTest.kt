package com.mirage.vpn.data

import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.SubscriptionFetcher
import com.mirage.vpn.work.SubscriptionAutoUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Приёмочные тесты А-04:
 * - барьер после staging (до публикации `.library.commit`): отмена оставляет целую A и 0 эффектов;
 * - барьер сразу после маркера: отмена завершает целую B и даёт однократные эффекты даже при перезапуске.
 */
class LibraryCancelBeforeMarkerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private enum class WriterKind {
        WORKER,
        MANUAL_REFRESH,
        BATCH,
    }

    private fun makeProfile(uri: String, index: Int = 0): VpnProfile =
        ShareLinkParsers.parseUri(uri, index)!!.let {
            it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson))
        }

    private fun seedStateA(
        filesDir: File,
        noBackupDir: File,
        url: String,
    ): Triple<List<SubscriptionGroup>, List<VpnProfile>, AppSettings> {
        val store = LibraryFileStore()
        val profileA = makeProfile(
            "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#StateA",
        )
        store.editLibrary(
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            replacementSettings = AppSettings(autoUpdateEnabled = true),
        ) {
            SubscriptionManager.upsertUrlSubscription(
                LibraryState(emptyList(), emptyList(), null),
                FetchedSubscription("", SubscriptionInfo(url = url, title = "SubA", lastUpdatedMs = 100L)),
                listOf(profileA),
            ).first
        }
        store.updatePendingEffects(filesDir, noBackupDir) { emptyList() }
        return store.readLibrary(filesDir, noBackupDir)
    }

    private fun fetchedStateB(url: String): FetchedSubscriptionProfiles =
        FetchedSubscriptionProfiles(
            fetched = FetchedSubscription("", SubscriptionInfo(url = url, title = "SubB", lastUpdatedMs = 500L)),
            profiles = listOf(
                makeProfile(
                    "vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#StateB",
                ),
            ),
            usedUserAgent = SubscriptionFetcher.DEFAULT_USER_AGENT,
        )

    private fun markEffectDelivered(
        store: LibraryFileStore,
        filesDir: File,
        noBackupDir: File,
        operationId: String?,
    ) {
        if (operationId == null) return
        store.updatePendingEffects(filesDir, noBackupDir) { list ->
            list.map { effect ->
                if (effect.operationId == operationId) {
                    effect.copy(notifyLibraryUpdated = false)
                } else {
                    effect
                }
            }
        }
    }

    private suspend fun runWriter(
        kind: WriterKind,
        store: LibraryFileStore,
        filesDir: File,
        noBackupDir: File,
        url: String,
        groupA: SubscriptionGroup,
        expectedResetGeneration: Long,
        onDirectNotify: () -> Unit,
    ) {
        val committedOpId = AtomicReference<String?>(null)
        when (kind) {
            WriterKind.WORKER -> {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(filesDir, noBackupDir).third },
                    readSubscriptions = { store.readLibrary(filesDir, noBackupDir).first },
                    fetchSubscription = { fetchedStateB(url) },
                    editLibrary = { canCommit, transform ->
                        val edit = store.editLibrary(
                            filesDir = filesDir,
                            noBackupDir = noBackupDir,
                            recordLibraryUpdatedEffect = true,
                            canCommitBeforeMarker = canCommit,
                            transform = transform,
                        )
                        if (edit.changed) {
                            committedOpId.set(edit.operationId)
                        }
                    },
                    updateSettings = { transform ->
                        store.withFileLock(filesDir, noBackupDir, "library") {
                            val current = store.readLibrary(filesDir, noBackupDir).third
                            val updated = transform(current)
                            if (updated != current) {
                                store.saveSettingsUnlocked(filesDir, noBackupDir, updated)
                            }
                        }
                    },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = {
                        onDirectNotify()
                        markEffectDelivered(store, filesDir, noBackupDir, committedOpId.get())
                    },
                    nowMs = { 5_000L },
                )
            }

            WriterKind.MANUAL_REFRESH -> {
                SubscriptionRefreshCoordinator.run(
                    group = groupA,
                    expectedResetGeneration = expectedResetGeneration,
                    fetchSubscription = { fetchedStateB(url) },
                    readCurrentResetGeneration = { store.readLibrary(filesDir, noBackupDir).third.adaptiveResetGeneration },
                    editLibrary = { canCommit, transform ->
                        store.editLibrary(
                            filesDir = filesDir,
                            noBackupDir = noBackupDir,
                            recordLibraryUpdatedEffect = true,
                            canCommitBeforeMarker = canCommit,
                            transform = transform,
                        )
                    },
                    onCommittedAfterEdit = { saved ->
                        onDirectNotify()
                        markEffectDelivered(store, filesDir, noBackupDir, saved.operationId)
                    },
                )
            }

            WriterKind.BATCH -> {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(filesDir, noBackupDir).third },
                    readSubscriptions = { store.readLibrary(filesDir, noBackupDir).first },
                    fetchUrl = { fetchedStateB(url) },
                    editLibrary = { canCommit, transform ->
                        val edit = store.editLibrary(
                            filesDir = filesDir,
                            noBackupDir = noBackupDir,
                            recordLibraryUpdatedEffect = true,
                            canCommitBeforeMarker = canCommit,
                            transform = transform,
                        )
                        if (edit.changed) {
                            committedOpId.set(edit.operationId)
                        }
                    },
                    onCommittedAfterEdit = {
                        onDirectNotify()
                        markEffectDelivered(store, filesDir, noBackupDir, committedOpId.get())
                    },
                )
            }
        }
    }

    @Test
    fun a04_cancelAtBarrierAfterStagingBeforeMarkerPreservesWholeAAndZeroEffectsForAllWriters() = runBlocking {
        for (kind in WriterKind.entries) {
            val filesDir = folder.newFolder("a04_pre_${kind.name.lowercase()}")
            val noBackupDir = folder.newFolder("a04_pre_nb_${kind.name.lowercase()}")
            val url = "https://a04-pre.example/${kind.name.lowercase()}"
            val (subsA, profilesA, settingsA) = seedStateA(filesDir, noBackupDir, url)
            val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)

            val reachedAfterStaging = CompletableDeferred<Unit>()
            val releaseBarrier = CountDownLatch(1)
            val directNotifies = AtomicInteger(0)
            val caught = AtomicReference<Throwable?>(null)

            val barrierOps = object : LibraryFileOps {
                override fun writeText(file: File, content: String) {
                    RealLibraryFileOps.writeText(file, content)
                    // Все .pending уже записаны; останавливаемся прямо перед публикацией маркера.
                    if (file.name == "${LibraryFileStore.COMMIT_MARKER_NAME}.tmp") {
                        reachedAfterStaging.complete(Unit)
                        assertTrue("Barrier timeout for $kind", releaseBarrier.await(5, TimeUnit.SECONDS))
                    }
                }

                override fun moveAtomic(from: File, to: File) = RealLibraryFileOps.moveAtomic(from, to)
                override fun delete(file: File): Boolean = RealLibraryFileOps.delete(file)
            }
            val store = LibraryFileStore(fileOps = barrierOps)

            val job = launch(Dispatchers.IO) {
                try {
                    runWriter(
                        kind = kind,
                        store = store,
                        filesDir = filesDir,
                        noBackupDir = noBackupDir,
                        url = url,
                        groupA = subsA.single(),
                        expectedResetGeneration = settingsA.adaptiveResetGeneration,
                        onDirectNotify = { directNotifies.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                    throw t
                }
            }

            withTimeout(5_000L) { reachedAfterStaging.await() }
            job.cancel()
            releaseBarrier.countDown()
            withTimeout(5_000L) { job.join() }

            assertTrue("Expected CancellationException for $kind, got ${caught.get()}", caught.get() is CancellationException)
            assertFalse("Marker must not exist for $kind", File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
            for (name in LibraryFileStore.COMMIT_FILES) {
                assertFalse("Staged $name.pending must be cleaned for $kind", File(filesDir, "$name.pending").exists())
            }
            assertEquals("Direct notify must not fire before marker ($kind)", 0, directNotifies.get())

            // Независимый владелец (перезапуск) видит полностью старую библиотеку A и 0 эффектов.
            val restartedStore = LibraryFileStore()
            val (readSubs, readProfiles, readSettings) = restartedStore.readLibrary(filesDir, noBackupDir)
            assertEquals("Subscriptions must remain A ($kind)", subsA, readSubs)
            assertEquals("Profiles must remain A ($kind)", profilesA, readProfiles)
            assertEquals("Settings must remain A ($kind)", settingsA, readSettings)
            assertEquals("Stamp must not rotate before marker ($kind)", stampBefore, AdaptiveLibraryStamp.read(noBackupDir))
            assertTrue("Pending effects must be empty ($kind)", restartedStore.readPendingEffects(filesDir, noBackupDir).isEmpty())

            val reconciledNotifies = AtomicInteger(0)
            val report = LibraryEffectsReconciler(
                store = restartedStore,
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                notifyLibraryUpdated = {
                    reconciledNotifies.incrementAndGet()
                    true
                },
            ).reconcile()
            assertTrue(report.allSucceeded)
            assertEquals("Reconcile must emit 0 effects ($kind)", 0, reconciledNotifies.get())
        }
    }

    @Test
    fun a04_cancelAtBarrierRightAfterMarkerCompletesWholeBAndSingleEffectAcrossRestartForAllWriters() = runBlocking {
        for (kind in WriterKind.entries) {
            val filesDir = folder.newFolder("a04_post_${kind.name.lowercase()}")
            val noBackupDir = folder.newFolder("a04_post_nb_${kind.name.lowercase()}")
            val url = "https://a04-post.example/${kind.name.lowercase()}"
            val (subsA, _, settingsA) = seedStateA(filesDir, noBackupDir, url)
            val stampBefore = AdaptiveLibraryStamp.readOrInit(noBackupDir)

            val reachedAfterMarker = CompletableDeferred<Unit>()
            val releaseBarrier = CountDownLatch(1)
            val directNotifies = AtomicInteger(0)
            val caught = AtomicReference<Throwable?>(null)

            val barrierOps = object : LibraryFileOps {
                override fun writeText(file: File, content: String) = RealLibraryFileOps.writeText(file, content)

                override fun moveAtomic(from: File, to: File) {
                    RealLibraryFileOps.moveAtomic(from, to)
                    // Маркер уже опубликован на диске (точка невозврата пройдена), до completeCommit.
                    if (to.name == LibraryFileStore.COMMIT_MARKER_NAME) {
                        reachedAfterMarker.complete(Unit)
                        assertTrue("Barrier timeout for $kind", releaseBarrier.await(5, TimeUnit.SECONDS))
                    }
                }

                override fun delete(file: File): Boolean = RealLibraryFileOps.delete(file)
            }
            val store = LibraryFileStore(fileOps = barrierOps)

            val job = launch(Dispatchers.IO) {
                try {
                    runWriter(
                        kind = kind,
                        store = store,
                        filesDir = filesDir,
                        noBackupDir = noBackupDir,
                        url = url,
                        groupA = subsA.single(),
                        expectedResetGeneration = settingsA.adaptiveResetGeneration,
                        onDirectNotify = { directNotifies.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                    throw t
                }
            }

            withTimeout(5_000L) { reachedAfterMarker.await() }
            job.cancel()
            releaseBarrier.countDown()
            withTimeout(5_000L) { job.join() }

            assertTrue("Expected CancellationException for $kind, got ${caught.get()}", caught.get() is CancellationException)
            assertFalse("Marker must be removed after commit ($kind)", File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
            assertEquals("Obligation must execute once after marker ($kind)", 1, directNotifies.get())

            // Независимый владелец (перезапуск) видит целую B и не дублирует уже выполненный эффект.
            val restartedStore = LibraryFileStore()
            val (readSubs, readProfiles, readSettings) = restartedStore.readLibrary(filesDir, noBackupDir)
            assertEquals("Subscription title must be B ($kind)", "SubB", readSubs.single().name)
            assertEquals("Subscription timestamp must be B ($kind)", 500L, readSubs.single().lastUpdatedMs)
            assertEquals("Profiles must be whole B ($kind)", listOf("StateB"), readProfiles.map { it.name })
            org.junit.Assert.assertNull("Unmatched replacement in B must not silently auto-pick first profile ($kind)", readSettings.selectedProfileId)
            assertNotEquals("Stamp must rotate after marker ($kind)", stampBefore, AdaptiveLibraryStamp.read(noBackupDir))
            assertTrue("Pending effects must already be cleared ($kind)", restartedStore.readPendingEffects(filesDir, noBackupDir).isEmpty())

            val reconciledNotifies = AtomicInteger(0)
            val report = LibraryEffectsReconciler(
                store = restartedStore,
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                notifyLibraryUpdated = {
                    reconciledNotifies.incrementAndGet()
                    true
                },
            ).reconcile()
            assertTrue(report.allSucceeded)
            assertEquals("Restart reconcile must not duplicate effect ($kind)", 0, reconciledNotifies.get())
            assertEquals("Total effects across commit + restart must be 1 ($kind)", 1, directNotifies.get() + reconciledNotifies.get())
        }
    }

    @Test
    fun a04_crashRightAfterMarkerCompletesWholeBAndDeliversEffectOnceOnRestart() = runBlocking {
        for (kind in WriterKind.entries) {
            val filesDir = folder.newFolder("a04_crash_${kind.name.lowercase()}")
            val noBackupDir = folder.newFolder("a04_crash_nb_${kind.name.lowercase()}")
            val url = "https://a04-crash.example/${kind.name.lowercase()}"
            val (subsA, _, settingsA) = seedStateA(filesDir, noBackupDir, url)

            val reachedAfterMarker = CompletableDeferred<Unit>()
            val releaseBarrier = CountDownLatch(1)
            val directNotifies = AtomicInteger(0)
            val caught = AtomicReference<Throwable?>(null)

            val crashAfterMarkerOps = object : LibraryFileOps {
                override fun writeText(file: File, content: String) = RealLibraryFileOps.writeText(file, content)

                override fun moveAtomic(from: File, to: File) {
                    if (to.name == "profiles.json") {
                        throw IOException("Simulated crash during completeCommit for $kind")
                    }
                    RealLibraryFileOps.moveAtomic(from, to)
                    if (to.name == LibraryFileStore.COMMIT_MARKER_NAME) {
                        reachedAfterMarker.complete(Unit)
                        assertTrue("Barrier timeout for $kind", releaseBarrier.await(5, TimeUnit.SECONDS))
                    }
                }

                override fun delete(file: File): Boolean = RealLibraryFileOps.delete(file)
            }
            val store = LibraryFileStore(fileOps = crashAfterMarkerOps, completeCommitRetries = 1)

            val job = launch(Dispatchers.IO) {
                try {
                    runWriter(
                        kind = kind,
                        store = store,
                        filesDir = filesDir,
                        noBackupDir = noBackupDir,
                        url = url,
                        groupA = subsA.single(),
                        expectedResetGeneration = settingsA.adaptiveResetGeneration,
                        onDirectNotify = { directNotifies.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                }
            }

            withTimeout(5_000L) { reachedAfterMarker.await() }
            job.cancel()
            releaseBarrier.countDown()
            withTimeout(5_000L) { job.join() }

            assertTrue(
                "Expected LibraryCommitPendingException for $kind, got ${caught.get()}",
                caught.get() is LibraryCommitPendingException,
            )
            assertEquals("Direct notify must not fire before completeCommit ($kind)", 0, directNotifies.get())
            assertTrue("Marker must remain until restart finishes commit ($kind)", File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())

            // Перезапуск новым владельцем завершает B и доставляет эффект ровно 1 раз.
            val restartedStore = LibraryFileStore(fileOps = RealLibraryFileOps)
            val (readSubs, readProfiles, readSettings) = restartedStore.readLibrary(filesDir, noBackupDir)
            assertFalse("Marker must be removed after restart ($kind)", File(filesDir, LibraryFileStore.COMMIT_MARKER_NAME).exists())
            assertEquals("SubB", readSubs.single().name)
            assertEquals(listOf("StateB"), readProfiles.map { it.name })
            org.junit.Assert.assertNull(readSettings.selectedProfileId)

            val reconciledNotifies = AtomicInteger(0)
            val reconciler = LibraryEffectsReconciler(
                store = restartedStore,
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                notifyLibraryUpdated = {
                    reconciledNotifies.incrementAndGet()
                    true
                },
            )
            val firstReport = reconciler.reconcile()
            val secondReport = reconciler.reconcile()
            assertTrue(firstReport.allSucceeded)
            assertTrue(secondReport.allSucceeded)
            assertEquals("Restart must deliver effect exactly once ($kind)", 1, reconciledNotifies.get())
            assertTrue(restartedStore.readPendingEffects(filesDir, noBackupDir).isEmpty())
        }
    }
}
