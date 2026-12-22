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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
}
