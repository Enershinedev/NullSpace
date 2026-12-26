package com.mirage.vpn.parser

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.RealLibraryFileOps
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.SubscriptionBatchImporter
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SubscriptionConcurrencyTest {

    private fun makeProfile(uri: String, index: Int = 0): VpnProfile =
        ShareLinkParsers.parseUri(uri, index)!!.let {
            it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson))
        }

    private suspend fun withTempStore(block: suspend (File, File, LibraryFileStore) -> Unit) {
        val dir = Files.createTempDirectory("ns-sub-concurrency-files").toFile()
        val nb = Files.createTempDirectory("ns-sub-concurrency-nb").toFile()
        try {
            block(dir, nb, LibraryFileStore(RealLibraryFileOps))
        } finally {
            dir.deleteRecursively()
            nb.deleteRecursively()
        }
    }

    @Test
    fun d07_cancelDuringBlockingDirectHttpReadDisconnectsPromptlyWithoutFallback() = runBlocking {
        val accepted = CompletableDeferred<Unit>()
        val releaseServer = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { sock ->
                    accepted.complete(Unit)
                    runBlocking { releaseServer.await() }
                    sock.close()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val url = "http://127.0.0.1:${server.localPort}/hang"
            val caught = AtomicReference<Throwable?>(null)
            val job = async(Dispatchers.IO) {
                try {
                    SubscriptionFetcher.fetchAndParseCancellableInternal(
                        url = url,
                        fallbackUserAgents = listOf("FallbackUA/1.0"),
                        cancellableFetcher = { u, ua, handle ->
                            attempts.incrementAndGet()
                            SubscriptionFetcher.fetchDirect(u, ua, cancelHandle = handle)
                        },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                    throw t
                }
            }

            withTimeout(3_000L) { accepted.await() }
            withTimeout(2_000L) { job.cancelAndJoin() }

            assertTrue("Expected CancellationException, got: ${caught.get()}", caught.get() is CancellationException)
            assertEquals("Cancelled request must not attempt fallback UA", 1, attempts.get())
        } finally {
            releaseServer.complete(Unit)
            runCatching { server.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun d07_cancelDuringBlockingSocksReadClosesSocketPromptlyWithoutFallback() = runBlocking {
        val accepted = CompletableDeferred<Unit>()
        val releaseServer = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { sock ->
                    accepted.complete(Unit)
                    runBlocking { releaseServer.await() }
                    sock.close()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val creds = SocksCredentials(port = server.localPort, username = "u", password = "p")
            val caught = AtomicReference<Throwable?>(null)
            val job = async(Dispatchers.IO) {
                try {
                    SubscriptionFetcher.fetchAndParseCancellableInternal(
                        url = "https://sub.example.test/via-socks",
                        fallbackUserAgents = listOf("FallbackUA/1.0"),
                        cancellableFetcher = { u, ua, handle ->
                            attempts.incrementAndGet()
                            SubscriptionFetcher.fetchViaSocks(u, creds, ua, cancelHandle = handle)
                        },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                    throw t
                }
            }

            withTimeout(3_000L) { accepted.await() }
            withTimeout(2_000L) { job.cancelAndJoin() }

            assertTrue("Expected CancellationException, got: ${caught.get()}", caught.get() is CancellationException)
            assertEquals("Cancelled SOCKS request must not attempt fallback UA", 1, attempts.get())
        } finally {
            releaseServer.complete(Unit)
            runCatching { server.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun d07_cancelBeforeConnectAtRegistrationAndBetweenFallbacks_andOldHandlerNeverClosesNewResource() = runBlocking {
        // 1. Отмена до подключения
        val calls = AtomicInteger(0)
        val preCancelled = async {
            SubscriptionFetcher.fetchAndParseCancellableInternal(
                url = "https://example.test/sub",
                cancellableFetcher = { _, _, _ ->
                    calls.incrementAndGet()
                    error("Must not run")
                },
            )
        }
        preCancelled.cancel()
        preCancelled.join()
        assertEquals(0, calls.get())

        // 2. Регистрация ресурса на уже отменённом handle немедленно закрывает ресурс и бросает CancellationException
        val handle = RequestCancelHandle()
        handle.cancel()
        val closedImmediately = AtomicBoolean(false)
        val regErr = runCatching {
            handle.register { closedImmediately.set(true) }
        }.exceptionOrNull()
        assertTrue(closedImmediately.get())
        assertTrue(regErr is CancellationException)

        // 3. Отмена при смене fallback не вызывает второй UA
        val seenUas = mutableListOf<String>()
        val firstFinished = CompletableDeferred<Unit>()
        val proceedAfterFirst = CompletableDeferred<Unit>()
        val caughtFallback = AtomicReference<Throwable?>(null)
        val job = async(Dispatchers.IO) {
            try {
                SubscriptionFetcher.fetchAndParseCancellableInternal(
                    url = "https://example.test/fallback",
                    fallbackUserAgents = listOf("Fallback-1", "Fallback-2"),
                    cancellableFetcher = { u, ua, h ->
                        seenUas.add(ua)
                        if (ua == SubscriptionFetcher.DEFAULT_USER_AGENT) {
                            firstFinished.complete(Unit)
                            runBlocking { proceedAfterFirst.await() }
                            h.checkCancelled()
                            FetchedSubscription("<html>not a sub</html>", SubscriptionInfo(url = u))
                        } else {
                            error("Fallback must not be invoked after cancel")
                        }
                    },
                )
            } catch (t: Throwable) {
                caughtFallback.set(t)
                throw t
            }
        }
        withTimeout(2_000L) { firstFinished.await() }
        job.cancel()
        proceedAfterFirst.complete(Unit)
        job.join()
        assertTrue(caughtFallback.get() is CancellationException)
        assertEquals(listOf(SubscriptionFetcher.DEFAULT_USER_AGENT), seenUas)

        // 4. Завершённый старый handle не закрывает ресурс нового запроса
        val oldHandle = RequestCancelHandle()
        val newHandle = RequestCancelHandle()
        val oldClosed = AtomicBoolean(false)
        val newClosed = AtomicBoolean(false)
        val oldReg = oldHandle.register { oldClosed.set(true) }
        oldReg.close()
        newHandle.register { newClosed.set(true) }
        oldHandle.cancel()
        assertFalse(oldClosed.get())
        assertFalse(newClosed.get())
    }

    @Test
    fun d06_importBatchProtectsDeletedUpdatedSameTickRestoredAndMixedPartialState() = runBlocking {
        // 1. Удаление существующей группы во время загрузки -> не воскрешает удалённую подписку; ручной ключ из смешанного batch применяется.
        withTempStore { dir, nb, store ->
            val url = "https://batch-delete.example/sub"
            val initialNode = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Init", 0)
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { _ ->
                SubscriptionManager.upsertUrlSubscription(
                    LibraryState(emptyList(), emptyList(), null),
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
                    listOf(initialNode),
                ).first
            }
            val groupId = store.readLibrary(dir, nb).first.single().id

            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val manualUri = "vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#ManualKey"

            val task = async {
                SubscriptionBatchImporter.run(
                    rawInput = "$url\n$manualUri",
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://33333333-3333-3333-3333-333333333333@198.51.100.3:443?security=tls#Zombie", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                )
            }

            fetchStarted.await()
            store.editLibrary(dir, nb) { SubscriptionManager.deleteSubscription(it, groupId) }
            allowReturn.complete(Unit)

            val res = task.await()
            assertEquals(0, res.updatedSubs)
            assertEquals(0, res.addedSubs)
            assertEquals(1, res.staleSubs)
            assertEquals(1, res.addedManual)
            val (subs, profiles, _) = store.readLibrary(dir, nb)
            assertEquals(listOf(com.mirage.vpn.data.SubscriptionGroup.MANUAL_GROUP_ID), subs.map { it.id })
            assertEquals(listOf("ManualKey"), profiles.map { it.name })
        }

        // 2. Два ответа в одном такте часов (lastUpdatedMs = 100L) -> более старый не перезаписывает уже применённый.
        withTempStore { dir, nb, store ->
            val url = "https://batch-same-tick.example/sub"
            val p0 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#V0", 0)
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { _ ->
                SubscriptionManager.upsertUrlSubscription(
                    LibraryState(emptyList(), emptyList(), null),
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
                    listOf(p0),
                ).first
            }

            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val task = async {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 100L)),
                            listOf(makeProfile("vless://44444444-4444-4444-4444-444444444444@198.51.100.4:443?security=tls#StaleSameTick", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                )
            }

            fetchStarted.await()
            // Более новое обновление в том же такте часов (lastUpdatedMs = 100L -> монотонно станет 101L)
            store.editLibrary(dir, nb) { state ->
                SubscriptionManager.upsertUrlSubscription(
                    state,
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
                    listOf(makeProfile("vless://55555555-5555-5555-5555-555555555555@198.51.100.5:443?security=tls#WinnerSameTick", 0)),
                ).first
            }
            allowReturn.complete(Unit)

            val res = task.await()
            assertEquals(0, res.updatedSubs)
            assertEquals(1, res.staleSubs)
            assertEquals("WinnerSameTick", store.readLibrary(dir, nb).second.single().name)
        }

        // 3. Восстановление копии с тем же ID/URL/lastUpdatedMs -> адаптивное поколение выросло, поздний batch отклонён.
        withTempStore { dir, nb, store ->
            val url = "https://batch-restore.example/sub"
            val p0 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#BeforeRestore", 0)
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { _ ->
                SubscriptionManager.upsertUrlSubscription(
                    LibraryState(emptyList(), emptyList(), null),
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
                    listOf(p0),
                ).first
            }

            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val task = async {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://66666666-6666-6666-6666-666666666666@198.51.100.6:443?security=tls#LateBeforeRestore", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                )
            }

            fetchStarted.await()
            // Восстановление копии с тем же URL и lastUpdatedMs = 100L (editLibrary с replacementSettings увеличит adaptiveResetGeneration)
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { _ ->
                SubscriptionManager.upsertUrlSubscription(
                    LibraryState(emptyList(), emptyList(), null),
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
                    listOf(makeProfile("vless://77777777-7777-7777-7777-777777777777@198.51.100.7:443?security=tls#RestoredNode", 0)),
                ).first
            }
            allowReturn.complete(Unit)

            val res = task.await()
            assertTrue(res.abortedByReset)
            assertEquals(0, res.updatedSubs)
            assertEquals("RestoredNode", store.readLibrary(dir, nb).second.single().name)
        }

        // 4. Новый URL при одновременном создании: первый создаёт, второй не перезаписывает; переименование не мешает законному обновлению.
        withTempStore { dir, nb, store ->
            val url = "https://batch-new.example/sub"
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { it }

            val fetchStarted = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val secondTask = async {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        fetchStarted.complete(Unit)
                        allowReturn.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 200L)),
                            listOf(makeProfile("vless://88888888-8888-8888-8888-888888888888@198.51.100.8:443?security=tls#SecondCreator", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                )
            }

            fetchStarted.await()
            val firstRes = SubscriptionBatchImporter.run(
                rawInput = url,
                readSettings = { store.readLibrary(dir, nb).third },
                readSubscriptions = { store.readLibrary(dir, nb).first },
                fetchUrl = { u ->
                    FetchedSubscriptionProfiles(
                        FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 150L)),
                        listOf(makeProfile("vless://99999999-9999-9999-9999-999999999999@198.51.100.9:443?security=tls#FirstCreator", 0)),
                        SubscriptionFetcher.DEFAULT_USER_AGENT,
                    )
                },
                editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
            )
            assertEquals(1, firstRes.addedSubs)
            allowReturn.complete(Unit)

            val secondRes = secondTask.await()
            assertEquals(0, secondRes.addedSubs)
            assertEquals(0, secondRes.updatedSubs)
            assertEquals(1, secondRes.staleSubs)
            assertEquals("FirstCreator", store.readLibrary(dir, nb).second.single().name)

            // Переименование группы во время следующего обновления не отменяет обновление и сохраняет customName
            val subId = store.readLibrary(dir, nb).first.single().id
            val f2Started = CompletableDeferred<Unit>()
            val f2Release = CompletableDeferred<Unit>()
            val refreshTask = async {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        f2Started.complete(Unit)
                        f2Release.await()
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "ProviderTitle", lastUpdatedMs = 300L)),
                            listOf(makeProfile("vless://aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa@198.51.100.10:443?security=tls#RefreshedNode", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform -> store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit, transform = transform) },
                )
            }
            f2Started.await()
            store.editLibrary(dir, nb) { SubscriptionManager.renameSubscription(it, subId, "UserRenamedSub") }
            f2Release.complete(Unit)

            val refreshRes = refreshTask.await()
            assertEquals(1, refreshRes.updatedSubs)
            val (subsAfter, profilesAfter, _) = store.readLibrary(dir, nb)
            assertEquals("UserRenamedSub", subsAfter.single().name)
            assertEquals("RefreshedNode", profilesAfter.single().name)
        }

        // 5. Отмена перед замком editLibrary -> CancellationException и 0 записей на диск.
        withTempStore { dir, nb, store ->
            val url = "https://batch-cancel-lock.example/sub"
            store.editLibrary(dir, nb, replacementSettings = AppSettings(autoUpdateEnabled = false)) { it }
            val enteredLock = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val writes = AtomicInteger(0)

            val task = async {
                SubscriptionBatchImporter.run(
                    rawInput = url,
                    readSettings = { store.readLibrary(dir, nb).third },
                    readSubscriptions = { store.readLibrary(dir, nb).first },
                    fetchUrl = { u ->
                        FetchedSubscriptionProfiles(
                            FetchedSubscription("", SubscriptionInfo(url = u, title = "Sub", lastUpdatedMs = 100L)),
                            listOf(makeProfile("vless://bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb@198.51.100.11:443?security=tls#CancelledBeforeWrite", 0)),
                            SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { canCommit, transform ->
                        enteredLock.complete(Unit)
                        releaseLock.await()
                        store.editLibrary(dir, nb, canCommitBeforeMarker = canCommit) { current ->
                            val next = transform(current)
                            if (next !== current) writes.incrementAndGet()
                            next
                        }
                    },
                )
            }

            enteredLock.await()
            task.cancel()
            releaseLock.complete(Unit)
            val err = runCatching { task.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got: $err", err is CancellationException)
            assertEquals(0, writes.get())
            assertTrue(store.readLibrary(dir, nb).first.isEmpty())
            assertTrue(store.readLibrary(dir, nb).second.isEmpty())
        }
    }
}
