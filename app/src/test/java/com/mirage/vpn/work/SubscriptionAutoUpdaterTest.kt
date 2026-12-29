package com.mirage.vpn.work

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryCommitPendingException
import com.mirage.vpn.data.LibraryFileOps
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.RealLibraryFileOps
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.ShareLinkParsers
import com.mirage.vpn.parser.SubscriptionFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SubscriptionAutoUpdaterTest {

    @Test fun queuedUrlsAreRevalidatedAfterEveryNetworkWait() = runBlocking {
        for (change in listOf("disable", "reset", "delete", "edit", "refresh", "rename")) {
            var settings = AppSettings(autoUpdateEnabled = true)
            val first = SubscriptionGroup("a", "first", "https://a.example.test/list")
            val second = SubscriptionGroup("b", "second", "https://b.example.test/list")
            var groups = listOf(first, second)
            val requested = mutableListOf<String>()
            val result = SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                trigger = "test", allowRetry = true,
                readSettings = { settings },
                readSubscriptions = { groups },
                fetchSubscription = { current ->
                    requested += current.id
                    if (current.id == first.id) {
                        when (change) {
                            "disable" -> settings = settings.copy(autoUpdateEnabled = false)
                            "reset" -> settings = settings.copy(adaptiveResetGeneration = settings.adaptiveResetGeneration + 1)
                            "delete" -> groups = listOf(first)
                            "edit" -> groups = listOf(first, second.copy(url = second.url + "/new"))
                            "refresh" -> groups = listOf(first, second.copy(lastUpdatedMs = 10))
                            "rename" -> groups = listOf(first, second.copy(name = "new"))
                        }
                    }
                    throw IOException("offline")
                },
                editLibrary = { _, _ -> error("no successful downloads") },
                updateSettings = { error("no schedule write while retrying") },
                syncDailySchedule = { _, _ -> error("no schedule write while retrying") },
                notifyLibraryUpdated = { error("no library change") },
            )
            assertEquals(change, if (change == "rename") listOf("a", "b") else listOf("a"), requested)
            assertEquals(change, change == "disable" || change == "reset", result.skipped)
            assertEquals(change, !result.skipped, result.retry)
        }
    }

    private fun makeProfile(uri: String, index: Int = 0): VpnProfile =
        ShareLinkParsers.parseUri(uri, index)!!.let {
            it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson))
        }

    private suspend fun withTempStore(
        fileOps: LibraryFileOps = RealLibraryFileOps,
        block: suspend (File, File, LibraryFileStore) -> Unit,
    ) {
        val dir = Files.createTempDirectory("ns-autoupdate-files").toFile()
        val nb = Files.createTempDirectory("ns-autoupdate-nb").toFile()
        try {
            block(dir, nb, LibraryFileStore(fileOps))
        } finally {
            dir.deleteRecursively()
            nb.deleteRecursively()
        }
    }

    private fun updateStoreSettings(
        store: LibraryFileStore,
        dir: File,
        nb: File,
        transform: (AppSettings) -> AppSettings,
    ) {
        store.withFileLock(dir, nb, "library") {
            val current = store.readLibrary(dir, nb).third
            val updated = transform(current)
            if (updated != current) {
                store.writeAtomic(
                    File(dir, "settings.json"),
                    com.mirage.vpn.data.LibraryJsonCodec.serializeSettings(updated, includeRuntimeTimestamps = true).toString(),
                    staged = false,
                )
            }
        }
    }

    private fun seedInitialLibrary(
        store: LibraryFileStore,
        dir: File,
        nb: File,
        url: String = "https://sub.example.test/list",
        lastUpdatedMs: Long = 100L,
        profileUri: String = "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Initial",
        autoUpdateEnabled: Boolean = true,
    ): SubscriptionGroup {
        store.editLibrary(
            filesDir = dir,
            noBackupDir = nb,
            replacementSettings = AppSettings(autoUpdateEnabled = autoUpdateEnabled),
        ) { _ ->
            SubscriptionManager.upsertUrlSubscription(
                LibraryState(emptyList(), emptyList(), null),
                FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = lastUpdatedMs)),
                listOf(makeProfile(profileUri)),
            ).first
        }
        return store.readLibrary(dir, nb).first.single()
    }

    @Test
    fun cancelledFetchBeforeCommitPerformsZeroWritesAndPropagatesCancellation() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/cancel"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)

            val fetchStarted = CompletableDeferred<Unit>()
            val ioDisconnected = AtomicBoolean(false)
            val libraryWrites = AtomicInteger(0)
            val settingsWrites = AtomicInteger(0)
            val scheduleSyncs = AtomicInteger(0)
            val notifications = AtomicInteger(0)

            var caught: Throwable? = null
            val job = launch {
                try {
                    SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                        trigger = "workmanager",
                        allowRetry = true,
                        readSettings = { store.readLibrary(dir, nb).third },
                        readSubscriptions = { store.readLibrary(dir, nb).first },
                        fetchSubscription = { sub ->
                            val blocker = CompletableDeferred<Unit>()
                            fetchStarted.complete(Unit)
                            try {
                                blocker.await()
                            } catch (c: CancellationException) {
                                ioDisconnected.set(true)
                                throw c
                            }
                            FetchedSubscriptionProfiles(
                                FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 200L)),
                                listOf(makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Late")),
                                SubscriptionFetcher.DEFAULT_USER_AGENT,
                            )
                        },
                        editLibrary = { canCommit, transform ->
                            libraryWrites.incrementAndGet()
                            store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform)
                        },
                        updateSettings = { transform ->
                            settingsWrites.incrementAndGet()
                            updateStoreSettings(store, dir, nb, transform = transform)
                        },
                        syncDailySchedule = { s, _ ->
                            scheduleSyncs.incrementAndGet()
                            s
                        },
                        notifyLibraryUpdated = { notifications.incrementAndGet() },
                        nowMs = { 5_000L },
                    )
                } catch (t: Throwable) {
                    caught = t
                    throw t
                }
            }

            fetchStarted.await()
            job.cancelAndJoin()

            assertTrue("Expected CancellationException, got: $caught", caught is CancellationException)
            assertTrue(ioDisconnected.get())
            assertEquals(0, libraryWrites.get())
            assertEquals(0, settingsWrites.get())
            assertEquals(0, scheduleSyncs.get())
            assertEquals(0, notifications.get())
            val (_, profiles, settings) = store.readLibrary(dir, nb)
            assertEquals("Initial", profiles.single().name)
            assertEquals(0L, settings.lastAutoUpdateMs)
        }
    }

    @Test
    fun delayedResponseAfterDeleteManualRefreshRestoreOrDisableDoesNotOverwrite() = runBlocking {
        // 1. Удаление группы во время fetch
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/delete"
            val group = seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val notifications = AtomicInteger(0)

            val task = async {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Zombie")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = { notifications.incrementAndGet() },
                    nowMs = { 5_000L },
                )
            }

            fetchStarted.await()
            store.editLibrary(dir, nb) { SubscriptionManager.deleteSubscription(it, group.id) }
            allowReturn.complete(Unit)

            val res = task.await()
            assertEquals(0, res.updatedCount)
            assertEquals(0, notifications.get())
            val (subs, profiles, _) = store.readLibrary(dir, nb)
            assertTrue(subs.isEmpty())
            assertTrue(profiles.isEmpty())
        }

        // 2. Ручное обновление поверх фонового (изменило lastUpdatedMs)
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/manual"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()

            val task = async {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 150L)),
                            listOf(makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#StaleBg")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            }

            fetchStarted.await()
            store.editLibrary(dir, nb) { state ->
                SubscriptionManager.upsertUrlSubscription(
                    state,
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 300L)),
                    listOf(makeProfile("vless://33333333-3333-3333-3333-333333333333@198.51.100.3:443?security=tls#FreshManual")),
                ).first
            }
            allowReturn.complete(Unit)

            val res = task.await()
            assertEquals(0, res.updatedCount)
            assertEquals("FreshManual", store.readLibrary(dir, nb).second.single().name)
        }

        // 3. Новая библиотека с тем же ID, URL и lastUpdatedMs (восстановление копии увеличило adaptiveResetGeneration)
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/same-id"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val settingsWrites = AtomicInteger(0)

            val task = async {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#StaleFromOldLib")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform ->
                        settingsWrites.incrementAndGet()
                        updateStoreSettings(store, dir, nb, transform = transform)
                    },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            }

            fetchStarted.await()
            // Восстановление новой библиотеки с тем же URL и тем же lastUpdatedMs = 100L
            seedInitialLibrary(
                store, dir, nb, url = url, lastUpdatedMs = 100L,
                profileUri = "vless://44444444-4444-4444-4444-444444444444@198.51.100.4:443?security=tls#RestoredBackupNode",
            )
            allowReturn.complete(Unit)

            val res = task.await()
            assertTrue(res.skipped)
            assertEquals(0, res.updatedCount)
            assertEquals(0, settingsWrites.get())
            assertEquals("RestoredBackupNode", store.readLibrary(dir, nb).second.single().name)
        }

        // 4. Выключение автообновления во время fetch -> 0 записей и 0 изменений расписания
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/disable"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val settingsWrites = AtomicInteger(0)
            val scheduleSyncs = AtomicInteger(0)
            val notifications = AtomicInteger(0)

            val task = async {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#DisabledUpdate")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform ->
                        settingsWrites.incrementAndGet()
                        updateStoreSettings(store, dir, nb, transform = transform)
                    },
                    syncDailySchedule = { s, _ ->
                        scheduleSyncs.incrementAndGet()
                        s
                    },
                    notifyLibraryUpdated = { notifications.incrementAndGet() },
                    nowMs = { 5_000L },
                )
            }

            fetchStarted.await()
            updateStoreSettings(store, dir, nb) { it.copy(autoUpdateEnabled = false, nextAutoUpdateMs = 0L) }
            allowReturn.complete(Unit)

            val res = task.await()
            assertTrue(res.skipped)
            assertEquals(0, res.updatedCount)
            assertEquals(0, settingsWrites.get())
            assertEquals(0, scheduleSyncs.get())
            assertEquals(0, notifications.get())
            val (_, profiles, settings) = store.readLibrary(dir, nb)
            assertEquals("Initial", profiles.single().name)
            assertFalse(settings.autoUpdateEnabled)
            assertEquals(0L, settings.lastAutoUpdateMs)
            assertEquals(0L, settings.nextAutoUpdateMs)
        }
    }

    @Test
    fun postCommitFailureFollowsChat04RulesAndReconcilesOnNextRead() = runBlocking {
        var failDeleteMarker = false
        val ops = object : LibraryFileOps {
            override fun writeText(file: File, content: String) = RealLibraryFileOps.writeText(file, content)
            override fun moveAtomic(from: File, to: File) = RealLibraryFileOps.moveAtomic(from, to)
            override fun delete(file: File): Boolean {
                if (failDeleteMarker && file.name == LibraryFileStore.COMMIT_MARKER_NAME) {
                    return false
                }
                return RealLibraryFileOps.delete(file)
            }
        }
        withTempStore(fileOps = ops) { dir, nb, store ->
            val url = "https://sub.example.test/post-commit"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)

            failDeleteMarker = true
            var caught: Throwable? = null
            try {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 250L)),
                            listOf(makeProfile("vless://55555555-5555-5555-5555-555555555555@198.51.100.5:443?security=tls#CommittedNode")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue("Expected LibraryCommitPendingException, got: $caught", caught is LibraryCommitPendingException)

            // Следующее чтение после снятия сбоя завершает применение по правилам чата 04
            failDeleteMarker = false
            val (_, profiles, _) = store.readLibrary(dir, nb)
            assertEquals("CommittedNode", profiles.single().name)
        }
    }

    @Test
    fun d04_unusableXrayJsonThroughFetchAndParseLeavesTwoWorkingProfilesByteIdentical() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/broken-xray"
            val p1 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Work-1", 0)
            val p2 = makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Work-2", 1)
            store.editLibrary(
                filesDir = dir,
                noBackupDir = nb,
                replacementSettings = AppSettings(autoUpdateEnabled = true),
            ) { _ ->
                SubscriptionManager.upsertUrlSubscription(
                    LibraryState(emptyList(), emptyList(), null),
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Working", lastUpdatedMs = 100L)),
                    listOf(p1, p2),
                ).first
            }
            val before = store.readLibrary(dir, nb)
            val beforeConfigs = before.second.map { it.configJson }

            val brokenBody = """{"remarks":"Broken","outbounds":[{"protocol":"vless","settings":{}}]}"""
            val res = SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                trigger = "workmanager",
                allowRetry = false,
                readSettings = { store.readLibrary(dir, nb).third },
                readSubscriptions = { store.readLibrary(dir, nb).first },
                fetchSubscription = { sub ->
                    SubscriptionFetcher.fetchAndParse(
                        url = sub.url,
                        fallbackUserAgents = listOf("Fallback/1.0"),
                        fetcher = { u, _ -> FetchedSubscription(brokenBody, SubscriptionInfo(url = u, lastUpdatedMs = 500L)) },
                    )
                },
                editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                syncDailySchedule = { s, _ -> s },
                notifyLibraryUpdated = {},
                nowMs = { 5_000L },
            )

            assertEquals(0, res.updatedCount)
            assertEquals(1, res.failedCount)
            val after = store.readLibrary(dir, nb)
            assertEquals(beforeConfigs, after.second.map { it.configJson })
            assertEquals(100L, after.first.single().lastUpdatedMs)
            assertEquals(before.third.selectedProfileId, after.third.selectedProfileId)
        }
    }

    @Test
    fun d10_workerCancelledAfterCommitBeforeNotifyStillDeliversNotificationOnReconcileWithoutOldUi() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/cancel-after-commit"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            store.updatePendingEffects(dir, nb) { emptyList() }

            var directNotifyCalls = 0
            var caught: Throwable? = null
            try {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 500L)),
                            listOf(makeProfile("vless://33333333-3333-3333-3333-333333333333@198.51.100.3:443?security=tls#WorkerCommitted")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform ->
                        store.editLibrary(dir, nb, recordLibraryUpdatedEffect = true, canCommitBeforeMarker = canCommit, transform = transform)
                    },
                    updateSettings = {
                        // Имитируем отмену worker сразу после фиксации библиотеки до notifyLibraryUpdated.
                        throw CancellationException("worker cancelled after library commit")
                    },
                    syncDailySchedule = { s, _ -> s },
                    notifyLibraryUpdated = { directNotifyCalls++ },
                    nowMs = { 5_000L },
                )
            } catch (c: CancellationException) {
                caught = c
            }

            assertTrue(caught is CancellationException)
            assertEquals(0, directNotifyCalls)

            // Новый владелец без прежнего UI видит обновлённую библиотеку и доставляет уведомление через reconciler.
            val freshStore = LibraryFileStore()
            assertEquals("WorkerCommitted", freshStore.readLibrary(dir, nb).second.single().name)
            val pending = freshStore.readPendingEffects(dir, nb)
            assertEquals(1, pending.size)
            assertEquals(com.mirage.vpn.data.PendingEffectKind.LIBRARY_UPDATED, pending.single().kind)

            var reconciledNotifyCalls = 0
            val report = com.mirage.vpn.data.LibraryEffectsReconciler(
                store = freshStore,
                filesDir = dir,
                noBackupDir = nb,
                notifyLibraryUpdated = {
                    reconciledNotifyCalls++
                    true
                },
            ).reconcile()
            assertTrue(report.allSucceeded)
            assertEquals(1, reconciledNotifyCalls)
            assertTrue(freshStore.readPendingEffects(dir, nb).isEmpty())
        }
    }

    @Test
    fun k08_parallelLibraryReadDoesNotWaitForDailyScheduleSyncUnderFileLock() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/k08-lock"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            updateStoreSettings(store, dir, nb) {
                it.copy(
                    autoUpdateEnabled = true,
                    autoUpdateMode = com.mirage.vpn.data.AutoUpdateMode.DAILY_TIME,
                    autoUpdateDailyHour = 5,
                    autoUpdateDailyMinute = 30,
                )
            }

            val enteredScheduler = java.util.concurrent.CountDownLatch(1)
            val releaseScheduler = java.util.concurrent.CountDownLatch(1)
            val parallelReadDone = java.util.concurrent.CountDownLatch(1)
            val parallelReadError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

            val workerJob = launch(kotlinx.coroutines.Dispatchers.IO) {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 500L)),
                            listOf(makeProfile("vless://44444444-4444-4444-4444-444444444444@198.51.100.4:443?security=tls#K08Node")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ ->
                        enteredScheduler.countDown()
                        releaseScheduler.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        s.copy(nextAutoUpdateMs = 99_999L)
                    },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            }

            assertTrue("Scheduler did not start", enteredScheduler.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Параллельное чтение вторым экземпляром store должно завершиться ДО освобождения планировщика!
            val readerThread = Thread {
                try {
                    val (_, profiles, _) = LibraryFileStore().readLibrary(dir, nb)
                    assertEquals("K08Node", profiles.single().name)
                    parallelReadDone.countDown()
                } catch (t: Throwable) {
                    parallelReadError.set(t)
                }
            }
            readerThread.start()

            val readCompletedWhileSchedulerBlocked = parallelReadDone.await(1, java.util.concurrent.TimeUnit.SECONDS)
            releaseScheduler.countDown()
            readerThread.join(5000)
            workerJob.join()

            assertTrue("Parallel read error: ${parallelReadError.get()}", parallelReadError.get() == null)
            assertTrue(
                "Parallel library read was blocked by syncDailySchedule holding the library file lock",
                readCompletedWhileSchedulerBlocked,
            )
            assertEquals(99_999L, LibraryFileStore().readLibrary(dir, nb).third.nextAutoUpdateMs)
        }
    }

    @Test
    fun k08_staleDailyScheduleCallbackDoesNotOverwriteDisabledScheduleAndResyncs() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/k08-stale"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            updateStoreSettings(store, dir, nb) {
                it.copy(
                    autoUpdateEnabled = true,
                    autoUpdateMode = com.mirage.vpn.data.AutoUpdateMode.DAILY_TIME,
                    autoUpdateDailyHour = 4,
                    autoUpdateDailyMinute = 0,
                )
            }

            val schedulerStarted = CompletableDeferred<Unit>()
            val allowSchedulerFinish = CompletableDeferred<Unit>()
            val scheduleCalls = mutableListOf<Pair<Boolean, Int>>()

            val workerJob = launch(kotlinx.coroutines.Dispatchers.IO) {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 500L)),
                            listOf(makeProfile("vless://55555555-5555-5555-5555-555555555555@198.51.100.5:443?security=tls#K08Stale")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ ->
                        scheduleCalls += (s.autoUpdateEnabled to s.autoUpdateDailyHour)
                        if (scheduleCalls.size == 1) {
                            schedulerStarted.complete(Unit)
                            allowSchedulerFinish.await()
                        }
                        s.copy(nextAutoUpdateMs = if (s.autoUpdateEnabled) 88_888L else 0L)
                    },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            }

            schedulerStarted.await()
            // Пока планировщик работал, пользователь выключил автообновление и поменял DNS.
            updateStoreSettings(store, dir, nb) {
                it.copy(autoUpdateEnabled = false, nextAutoUpdateMs = 0L, dnsServer = "9.9.9.9")
            }
            allowSchedulerFinish.complete(Unit)
            workerJob.join()

            val finalSettings = LibraryFileStore().readLibrary(dir, nb).third
            assertFalse(finalSettings.autoUpdateEnabled)
            assertEquals(0L, finalSettings.nextAutoUpdateMs)
            assertEquals("9.9.9.9", finalSettings.dnsServer)
            // Второй (компенсационный) вызов синхронизировал выключенное расписание, не воскресив старую работу.
            assertEquals(listOf(true to 4, false to 4), scheduleCalls)
        }
    }

    @Test
    fun k08_concurrentDnsOrThemeEditDoesNotBlockValidDailyScheduleAcceptance() = runBlocking {
        withTempStore { dir, nb, store ->
            val url = "https://sub.example.test/k08-dns"
            seedInitialLibrary(store, dir, nb, url = url, lastUpdatedMs = 100L)
            updateStoreSettings(store, dir, nb) {
                it.copy(
                    autoUpdateEnabled = true,
                    autoUpdateMode = com.mirage.vpn.data.AutoUpdateMode.DAILY_TIME,
                    autoUpdateDailyHour = 6,
                    autoUpdateDailyMinute = 15,
                )
            }

            val schedulerStarted = CompletableDeferred<Unit>()
            val allowSchedulerFinish = CompletableDeferred<Unit>()

            val workerJob = launch(kotlinx.coroutines.Dispatchers.IO) {
                SubscriptionAutoUpdater.runAutoUpdateWithDependencies(
                    trigger = "workmanager",
                    allowRetry = false,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchSubscription = { sub ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = sub.url, lastUpdatedMs = 500L)),
                            listOf(makeProfile("vless://66666666-6666-6666-6666-666666666666@198.51.100.6:443?security=tls#K08Dns")),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                    updateSettings = { transform -> updateStoreSettings(store, dir, nb, transform = transform) },
                    syncDailySchedule = { s, _ ->
                        schedulerStarted.complete(Unit)
                        allowSchedulerFinish.await()
                        s.copy(nextAutoUpdateMs = 77_777L)
                    },
                    notifyLibraryUpdated = {},
                    nowMs = { 5_000L },
                )
            }

            schedulerStarted.await()
            // Параллельная правка DNS и темы не меняет график автообновления.
            updateStoreSettings(store, dir, nb) {
                it.copy(dnsServer = "8.8.4.4", accent = 2, amoled = true)
            }
            allowSchedulerFinish.complete(Unit)
            workerJob.join()

            val finalSettings = LibraryFileStore().readLibrary(dir, nb).third
            assertEquals("8.8.4.4", finalSettings.dnsServer)
            assertEquals(2, finalSettings.accent)
            assertTrue(finalSettings.amoled)
            assertEquals(77_777L, finalSettings.nextAutoUpdateMs)
        }
    }
}
