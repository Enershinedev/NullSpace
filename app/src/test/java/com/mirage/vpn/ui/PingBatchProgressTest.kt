package com.mirage.vpn.ui

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class PingBatchProgressTest {

    private fun profile(id: String): VpnProfile = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = "example.test",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@example.test:443?security=tls#$id",
        configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless"}]}""",
    )

    private class DiskLibrary(initial: LibraryState) {
        val file: File = Files.createTempFile("nullspace-ping-batch-", ".json").toFile().apply { deleteOnExit() }
        val mutex = Mutex()
        var writeCount = 0
        var failNextWrite: Throwable? = null

        init {
            writeRaw(initial)
        }

        private fun writeRaw(state: LibraryState) {
            val root = org.json.JSONObject()
                .put("settings", LibraryJsonCodec.serializeSettings(AppSettings(selectedProfileId = state.selectedProfileId), false))
                .put("subscriptions", LibraryJsonCodec.serializeSubscriptions(state.subscriptions))
                .put("profiles", LibraryJsonCodec.serializeProfiles(state.profiles))
            file.writeText(root.toString())
        }

        fun readFromDisk(): LibraryState {
            val root = LibraryJsonCodec.readJsonObject(file.readText())
            val settings = LibraryJsonCodec.parseSettings(
                root.getJSONObject("settings"),
                migrateLegacyDefaultDns = false,
                includeRuntimeTimestamps = false,
            ).first
            val subs = LibraryJsonCodec.parseSubscriptions(root.getJSONArray("subscriptions"))
            val profs = LibraryJsonCodec.parseProfiles(root.getJSONArray("profiles"))
            return LibraryState(subs, profs, settings.selectedProfileId)
        }

        suspend fun edit(transform: (LibraryState) -> LibraryState): LibraryState = mutex.withLock {
            failNextWrite?.let {
                failNextWrite = null
                throw it
            }
            val current = readFromDisk()
            val updated = transform(current)
            writeRaw(updated)
            writeCount++
            updated
        }
    }

    @Test
    fun threeBatchesCancelStartNewAndLateSecondBatchPreservesFirstOnDiskAndProtectsNewRun() = runBlocking {
        val allProfiles = (1..15).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), allProfiles, "p1"))
        var uiProfiles = allProfiles
        var virtualNowMs = 100_000L
        val scheduledDelayGate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        try {
            val manualTracker = ManualPingTracker()
            val autoConnection = AutomaticConnection()
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 350L,
                cancelFlushTimeoutMs = 2_000L,
                nowMs = { virtualNowMs },
                delayFn = { scheduledDelayGate.await() },
                persistBatch = { batch, tested ->
                    runCatching {
                        val updated = disk.edit { state ->
                            SubscriptionManager.applyPingResults(
                                state = state,
                                results = batch,
                                testedProfiles = tested,
                                expectedHy2ViaXray = false,
                                nowMs = virtualNowMs,
                            )
                        }
                        uiProfiles = updated.profiles
                        updated.profiles
                    }
                },
            )

            // Запуск 1 (три пакета по 5 профилей: p1..p5, p6..p10, p11..p15)
            val run1 = manualTracker.begin()
            val autoGen1 = autoConnection.begin(VpnConnectionState.STOPPED, stopId = 0)
            autoConnection.startPing(autoGen1)
            val testedRun1 = allProfiles.associateBy { it.id }
            val session1 = writer.openSession(testedRun1)

            // Пакет 1 стартует и завершается
            val batch1Ids = (1..5).map { "p$it" }.toSet()
            manualTracker.updateTestingProfiles(run1, started = batch1Ids)
            autoConnection.updateTestingProfiles(autoGen1, started = batch1Ids)
            val batch1Results = batch1Ids.associateWith { id ->
                PingProbeResult(
                    delayMs = 40L,
                    measurement = PingMeasurement(virtualNowMs - 1_000L, PingNetworkType.WIFI, PingEngine.XRAY, null, PingMethod.URL_TEST),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                )
            }
            assertTrue(session1.accept(batch1Results))
            manualTracker.updateTestingProfiles(run1, finished = batch1Ids)
            autoConnection.updateTestingProfiles(autoGen1, finished = batch1Ids)
            assertTrue(manualTracker.testingProfileIds.isEmpty())
            assertTrue(autoConnection.testingProfileIds.isEmpty())

            // Пакет 2 в работе, пакет 3 не начат
            val batch2Ids = (6..10).map { "p$it" }.toSet()
            manualTracker.updateTestingProfiles(run1, started = batch2Ids)
            autoConnection.updateTestingProfiles(autoGen1, started = batch2Ids)
            assertEquals(batch2Ids, manualTracker.testingProfileIds)

            // Отменяем запуск 1 и немедленно запускаем новую проверку (run2)
            val flushJob = session1.stopAcceptingAndFlushAsync()
            manualTracker.cancel()
            autoConnection.cancel()

            val run2 = manualTracker.begin()
            manualTracker.updateTestingProfiles(run2, started = setOf("p11"))

            // Поздний второй пакет от отменённого запуска 1 и его finally
            val lateBatch2 = batch2Ids.associateWith {
                PingProbeResult(
                    delayMs = 10L,
                    measurement = PingMeasurement(virtualNowMs, PingNetworkType.WIFI, PingEngine.XRAY, null, PingMethod.URL_TEST),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                )
            }
            assertFalse(session1.accept(lateBatch2))
            manualTracker.updateTestingProfiles(run1, finished = batch2Ids)
            manualTracker.finish(run1)

            // Ждём завершения ограниченного flush уже принятого пакета 1
            flushJob?.join()

            // Проверяем повторное чтение с диска
            val reloaded = disk.readFromDisk().profiles.associateBy { it.id }
            for (id in batch1Ids) {
                val p = reloaded.getValue(id)
                assertEquals(PingStatus.REACHABLE, p.pingStatus)
                assertEquals(40L, p.latencyMs)
                assertEquals(PingNetworkType.WIFI, p.pingMeasurement?.networkType)
                assertEquals("Wi-Fi · менее минуты назад", p.pingMeasurement.details(virtualNowMs))
            }
            for (id in batch2Ids + (11..15).map { "p$it" }) {
                val p = reloaded.getValue(id)
                assertEquals(PingStatus.UNTESTED, p.pingStatus)
                assertNull(p.latencyMs)
            }

            // Индикаторы нового запуска не затронуты старым запуском
            assertTrue(manualTracker.isPinging)
            assertEquals(setOf("p11"), manualTracker.testingProfileIds)
            // Одна запись на весь принятый пакет (не 5 записей на профиль)
            assertEquals(1, disk.writeCount)
            // Сохранение прогресса не даёт права вызвать publish или START
            assertNull(autoConnection.pending)
            assertNull(autoConnection.claimed)
            assertEquals(reloaded["p1"]?.latencyMs, uiProfiles.first { it.id == "p1" }.latencyMs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun profileDeletionDuringBatchingDoesNotResurrectDeletedProfileAndKeepsSurvivors() = runBlocking {
        val initial = (1..5).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), initial, "p1"))
        val nowMs = 50_000L
        val delayGate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 350L,
                nowMs = { nowMs },
                delayFn = { delayGate.await() },
                persistBatch = { batch, tested ->
                    runCatching {
                        disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = nowMs)
                        }.profiles
                    }
                },
            )
            val session = writer.openSession(initial.associateBy { it.id })
            val batch1 = initial.associate { p ->
                p.id to PingProbeResult(
                    delayMs = 30L,
                    measurement = PingMeasurement(nowMs, PingNetworkType.CELLULAR),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                )
            }
            assertTrue(session.accept(batch1))

            // Пользователь удаляет p2 на диске до записи пакета
            disk.edit { state -> state.copy(profiles = state.profiles.filterNot { it.id == "p2" }) }
            val writesBeforeFlush = disk.writeCount

            val flushJob = session.stopAcceptingAndFlushAsync()
            flushJob?.join()

            val reloaded = disk.readFromDisk().profiles
            assertEquals(4, reloaded.size)
            assertTrue(reloaded.none { it.id == "p2" })
            assertTrue(reloaded.all { it.pingStatus == PingStatus.REACHABLE && it.latencyMs == 30L })
            assertEquals(writesBeforeFlush + 1, disk.writeCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun diskWriteFailureSyncsUiWithConfirmedDiskStateAndNeverTriggersStart() = runBlocking {
        val initial = listOf(profile("p1"), profile("p2"))
        val disk = DiskLibrary(LibraryState(emptyList(), initial, "p1"))
        var uiProfiles = initial
        var errorReported: Throwable? = null
        val autoConnection = AutomaticConnection()
        val nowMs = 60_000L
        val delayGate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 350L,
                nowMs = { nowMs },
                delayFn = { delayGate.await() },
                persistBatch = { batch, tested ->
                    runCatching {
                        val updated = disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = nowMs)
                        }
                        uiProfiles = updated.profiles
                        updated.profiles
                    }
                },
                onPersistError = { err ->
                    errorReported = err
                    uiProfiles = disk.readFromDisk().profiles
                },
            )
            val session = writer.openSession(initial.associateBy { it.id })
            disk.failNextWrite = IOException("Disk full")
            assertTrue(
                session.accept(
                    mapOf("p1" to PingProbeResult(25L, measurement = PingMeasurement(nowMs, PingNetworkType.WIFI))),
                ),
            )
            session.stopAcceptingAndFlushAsync()?.join()

            assertNotNull(errorReported)
            assertEquals(0, disk.writeCount)
            assertEquals(PingStatus.UNTESTED, uiProfiles.first { it.id == "p1" }.pingStatus)
            assertNull(autoConnection.pending)
            assertNull(autoConnection.claimed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun coalescingLimitsDiskWritesAcrossManyRapidBatches() = runBlocking {
        val profiles = (1..20).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), profiles, "p1"))
        var virtualNowMs = 10_000L
        val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 350L,
                nowMs = { virtualNowMs },
                delayFn = { ms ->
                    gate.await()
                    virtualNowMs += ms
                },
                persistBatch = { batch, tested ->
                    runCatching {
                        disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = virtualNowMs)
                        }.profiles
                    }
                },
            )
            val session = writer.openSession(profiles.associateBy { it.id })
            // 10 быстрых пакетов по 2 профиля внутри одного окна coalescing
            for (chunk in profiles.chunked(2)) {
                val batch = chunk.associate { p ->
                    p.id to PingProbeResult(
                        delayMs = 50L,
                        measurement = PingMeasurement(virtualNowMs, PingNetworkType.ETHERNET),
                    )
                }
                assertTrue(session.accept(batch))
            }
            gate.complete(Unit)
            val finalProfiles = session.finishAndFlush(emptyMap())
            assertNotNull(finalProfiles)
            assertEquals(1, disk.writeCount)
            assertTrue(disk.readFromDisk().profiles.all { it.pingStatus == PingStatus.REACHABLE })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun n06_cancelWhileBatchAlreadyDequeuedIntoPersistBatchBeforeWritesDoesNotLoseBatch() = runBlocking {
        val initial = (1..5).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), initial, "p1"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredPersist = CompletableDeferred<Unit>()
        val allowWrites = CompletableDeferred<Unit>()
        var persistCalls = 0
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 0L,
                cancelFlushTimeoutMs = 2_000L,
                nowMs = { 50_000L },
                delayFn = { },
                persistBatch = { batch, tested ->
                    persistCalls++
                    enteredPersist.complete(Unit)
                    // Барьер ДО получения writes: на этой стадии pending уже очищен, пакет в inFlight.
                    allowWrites.await()
                    runCatching {
                        disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = 50_000L)
                        }.profiles
                    }
                },
            )
            val session = writer.openSession(initial.associateBy { it.id })
            val batch = initial.associate { p ->
                p.id to PingProbeResult(
                    delayMs = 33L,
                    measurement = PingMeasurement(49_500L, PingNetworkType.WIFI),
                    routeStability = PingRouteStability.STABLE_KNOWN,
                )
            }
            assertTrue(session.accept(batch))
            // Ждём, пока flushOnce извлечёт пакет из pending и войдёт в persistBatch до writes
            enteredPersist.await()

            // Двойная отмена в этот момент должна сохранить уже извлечённый пакет и вернуть ту же задачу
            val cancelJob1 = session.stopAcceptingAndFlushAsync()
            val cancelJob2 = session.stopAcceptingAndFlushAsync()
            assertNotNull(cancelJob1)
            assertEquals(cancelJob1, cancelJob2)

            // Поздние результаты после отмены немедленно отбрасываются
            assertFalse(session.accept(mapOf("p1" to PingProbeResult(5L, measurement = PingMeasurement(50_000L, PingNetworkType.WIFI)))))

            // Освобождаем ожидание writes в пределах срока
            allowWrites.complete(Unit)
            cancelJob1?.join()

            assertEquals(PingBatchStatus.CONFIRMED, session.status)
            assertEquals(1, persistCalls)
            assertEquals(1, disk.writeCount)
            val reloaded = disk.readFromDisk().profiles.associateBy { it.id }
            for (p in initial) {
                assertEquals(PingStatus.REACHABLE, reloaded.getValue(p.id).pingStatus)
                assertEquals(33L, reloaded.getValue(p.id).latencyMs)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun finishWaitsForInFlightFailureNotification() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val notifying = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var notifications = 0
        try {
            val session = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 0L,
                persistBatch = { _, _ -> Result.failure(IOException("disk error")) },
                onPersistError = {
                    notifying.complete(Unit)
                    release.await()
                    notifications++
                },
            ).openSession(mapOf("p1" to profile("p1")))
            assertTrue(session.accept(mapOf("p1" to PingProbeResult(20L))))
            withTimeout(5_000) { notifying.await() }
            val finish = async(start = CoroutineStart.UNDISPATCHED) { session.finishAndFlush(emptyMap()) }
            assertFalse("The failure callback is part of the active flush", finish.isCompleted)
            release.complete(Unit)
            assertNull(withTimeout(5_000) { finish.await() })
            assertEquals(1, notifications)
            assertEquals(PingBatchStatus.FAILED, session.status)
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun cancelFlushTimeoutAndIoFailureProduceDistinctOutcomesWithoutUnconfirmedStart() = runBlocking {
        val initial = (1..3).map { profile("p$it") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()
        var timedOutFlag = false
        var afterCancelFlag = false
        try {
            val timeoutWriter = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 0L,
                cancelFlushTimeoutMs = 80L,
                nowMs = { 50_000L },
                delayFn = { },
                persistBatch = { _, _ ->
                    entered.complete(Unit)
                    neverComplete.await()
                    Result.success(initial)
                },
                onPersistFailureWithContext = { _, afterCancel, timedOut ->
                    afterCancelFlag = afterCancel
                    timedOutFlag = timedOut
                },
            )
            val sTimeout = timeoutWriter.openSession(initial.associateBy { it.id })
            assertTrue(sTimeout.accept(mapOf("p1" to PingProbeResult(20L, measurement = PingMeasurement(50_000L, PingNetworkType.WIFI)))))
            entered.await()
            val job = sTimeout.stopAcceptingAndFlushAsync()
            assertNotNull(job)
            job?.join()
            assertEquals(PingBatchStatus.TIMED_OUT, sTimeout.status)
            assertTrue(timedOutFlag)
            assertTrue(afterCancelFlag)

            // Отказ I/O: finishAndFlush обязан вернуть null (неподтверждённый результат не допускается к START)
            var ioErrorCalls = 0
            val failWriter = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 0L,
                nowMs = { 50_000L },
                delayFn = { },
                persistBatch = { _, _ -> Result.failure(java.io.IOException("disk error")) },
                onPersistFailureWithContext = { _, afterCancel, timedOut ->
                    if (!afterCancel && !timedOut) ioErrorCalls++
                },
            )
            val sFail = failWriter.openSession(initial.associateBy { it.id })
            assertTrue(sFail.accept(mapOf("p1" to PingProbeResult(20L, measurement = PingMeasurement(50_000L, PingNetworkType.WIFI)))))
            val confirmed = sFail.finishAndFlush(mapOf("p2" to PingProbeResult(25L, measurement = PingMeasurement(50_000L, PingNetworkType.WIFI))))
            assertNull(confirmed)
            assertEquals(PingBatchStatus.FAILED, sFail.status)
            assertEquals(1, ioErrorCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun finishAndFlushRacesWithActiveFlushAndPreservesTrailingShortBatchAndNewerConcurrentSession() = runBlocking {
        val initial = (1..7).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), initial, "p1"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val firstBatchInFlight = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var firstBlocked = false
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 0L,
                nowMs = { 60_000L },
                delayFn = { },
                persistBatch = { batch, tested ->
                    if (!firstBlocked) {
                        firstBlocked = true
                        firstBatchInFlight.complete(Unit)
                        releaseFirst.await()
                    }
                    runCatching {
                        disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = 60_000L)
                        }.profiles
                    }
                },
            )
            val sessionA = writer.openSession(initial.associateBy { it.id })
            val batch1 = (1..5).associate { i ->
                "p$i" to PingProbeResult(40L, measurement = PingMeasurement(59_000L, PingNetworkType.WIFI))
            }
            assertTrue(sessionA.accept(batch1))
            firstBatchInFlight.await()

            // Последний короткий пакет (p6, p7) передаётся через finishAndFlush во время активной записи batch1
            val finalAll = batch1 + mapOf(
                "p6" to PingProbeResult(55L, measurement = PingMeasurement(59_500L, PingNetworkType.WIFI)),
                "p7" to PingProbeResult(65L, measurement = PingMeasurement(59_500L, PingNetworkType.WIFI)),
            )
            val finishJob = scope.async { sessionA.finishAndFlush(finalAll) }
            releaseFirst.complete(Unit)
            val confirmed = finishJob.await()
            assertNotNull(confirmed)
            assertEquals(PingBatchStatus.CONFIRMED, sessionA.status)
            assertEquals(2, disk.writeCount)

            // Параллельная новая сессия с более свежим замером для p1 не затирается старым
            val sessionB = writer.openSession(initial.associateBy { it.id })
            val newer = mapOf("p1" to PingProbeResult(12L, measurement = PingMeasurement(60_000L, PingNetworkType.WIFI)))
            assertNotNull(sessionB.finishAndFlush(newer))
            val staleSession = writer.openSession(initial.associateBy { it.id })
            val older = mapOf("p1" to PingProbeResult(99L, measurement = PingMeasurement(58_000L, PingNetworkType.WIFI)))
            assertNotNull(staleSession.finishAndFlush(older))

            val reloaded = disk.readFromDisk().profiles.associateBy { it.id }
            assertEquals(12L, reloaded.getValue("p1").latencyMs)
            assertEquals(55L, reloaded.getValue("p6").latencyMs)
            assertEquals(65L, reloaded.getValue("p7").latencyMs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun largeSyntheticLibraryCoalescesWritesFarBelowPerProfileCount() = runBlocking {
        val totalProfiles = 200
        val profiles = (1..totalProfiles).map { profile("p$it") }
        val disk = DiskLibrary(LibraryState(emptyList(), profiles, "p1"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var virtualNowMs = 100_000L
        val timerGate = CompletableDeferred<Unit>()
        try {
            val writer = PingBatchWriter(
                scope = scope,
                minFlushIntervalMs = 350L,
                nowMs = { virtualNowMs },
                delayFn = { ms ->
                    timerGate.await()
                    virtualNowMs += ms
                },
                persistBatch = { batch, tested ->
                    runCatching {
                        disk.edit { state ->
                            SubscriptionManager.applyPingResults(state, batch, tested, nowMs = virtualNowMs)
                        }.profiles
                    }
                },
            )
            val session = writer.openSession(profiles.associateBy { it.id })
            // 40 пакетов по 5 профилей с шагом 100 мс (меньше окна 350 мс)
            val allResults = LinkedHashMap<String, PingProbeResult>(totalProfiles)
            for (chunk in profiles.chunked(5)) {
                virtualNowMs += 100L
                val batch = chunk.associate { p ->
                    p.id to PingProbeResult(
                        delayMs = 45L,
                        measurement = PingMeasurement(virtualNowMs, PingNetworkType.WIFI),
                    )
                }
                allResults.putAll(batch)
                assertTrue(session.accept(batch))
            }
            timerGate.complete(Unit)
            val confirmed = session.finishAndFlush(allResults)
            assertNotNull(confirmed)
            assertTrue("Expected coalesced full writes << 200, got ${disk.writeCount}", disk.writeCount <= 15)
            assertEquals(totalProfiles, disk.readFromDisk().profiles.count { it.pingStatus == PingStatus.REACHABLE })
        } finally {
            scope.cancel()
        }
    }
}
