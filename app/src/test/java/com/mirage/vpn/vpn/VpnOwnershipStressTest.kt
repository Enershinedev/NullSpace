package com.mirage.vpn.vpn

import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Тесты и стресс-набор владения ресурсами VPN (Этап 03 · VPN-OWN).
 *
 * Таблица владельцев (CoreVpnService `:vpn`):
 * - Операции / команды (START, STOP, onRevoke, STOP_SESSION): [TunnelCommands] + [ServiceCommandAdmission]
 * - Таймеры и фоновые циклы: `monitorWake` / `monitorJob`, `heldSearchJob`, `heldRetryJob`, `deadlines` (`vpn-deadline`)
 * - Дескриптор TUN: [TunOwner] + [TunRetirementCoordinator] (эксклюзивно под `stateMutex`; `closeAllNow` при STOP/onRevoke/onDestroy)
 * - Мост HEV: `hevSession` (эксклюзивно под `stateMutex`, `bridgeGeneration` под `networkLock`)
 * - Ядро (Xray / Hysteria 2): `activeEngine` / `engineLaunch` (эксклюзивно под `stateMutex`)
 * - Временные пробы: `ProbePoolHolder` + `NativeCandidateProbe` (`probePoolLock`, переживает пересоздание службы)
 * - Каналы IPC / снимки: `VpnStatePublisher` + `VpnStateWriteGate` + `VpnIpc` + `VpnStateConsumer`
 *
 * Порядок замков: `networkLock -> TunnelCommands` (I/O и `stateMutex` никогда не захватываются внутри `networkLock`/`TunnelCommands`).
 */
class VpnOwnershipStressTest {

    private class CountingCloseable(val id: Int) : Closeable {
        val closeCount = AtomicInteger(0)
        val open: Boolean get() = closeCount.get() == 0
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun defect03_1_tunRetirementCoordinatorNeverDoubleClosesOnConcurrentCloseAllNow() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            // Детерминированно воспроизводим гонку: closeAllNow() срабатывает пока retire() находится
            // внутри scheduleFallback() вне lock, а оба колбэка возвращают null (или бросают исключение).
            val fd = CountingCloseable(1)
            val enteredSchedule = CountDownLatch(1)
            val closeDone = CountDownLatch(1)
            val coordinator = TunRetirementCoordinator<CountingCloseable>(
                fallbackTimeoutMs = 1_500L,
                scheduleFallback = { _, _ ->
                    enteredSchedule.countDown()
                    check(closeDone.await(5, TimeUnit.SECONDS)) { "closeAllNow did not finish" }
                    throw IllegalStateException("fallback scheduler unavailable")
                },
                registerHandoverObserver = { _, _ -> null },
            )

            val closer = pool.submit {
                check(enteredSchedule.await(5, TimeUnit.SECONDS)) { "retire did not enter scheduleFallback" }
                coordinator.closeAllNow()
                closeDone.countDown()
            }

            coordinator.retire(fd, "tun1", TunReplacementKind.LINK_PROPERTIES)
            closer.get(5, TimeUnit.SECONDS)
            coordinator.closeAllNow()

            assertEquals(
                "Заменённый FD должен быть закрыт ровно один раз даже при гонке retire() и closeAllNow()",
                1,
                fd.closeCount.get(),
            )
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun defect03_2_stopCompletionDoesNotStopSelfWhenNewStartIsPending(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val stopSelfCalls = mutableListOf<Int>()
        val foregroundRemoved = AtomicInteger(0)
        val stoppedPublished = AtomicInteger(0)
        try {
            val stopStarted = CompletableDeferred<Long>()
            val allowStopFinish = CompletableDeferred<Unit>()
            val stopFinished = CompletableDeferred<Unit>()

            assertTrue(
                commands.submit(startId = 1, commandId = 1L, isStop = true) { opId ->
                    stopStarted.complete(opId)
                    allowStopFinish.await()
                    commands.commitStop(
                        id = opId,
                        onStopped = { stoppedPublished.incrementAndGet() },
                        onIdleStopSelf = { latestStartId ->
                            stopSelfCalls.add(latestStartId)
                            foregroundRemoved.incrementAndGet()
                        },
                    )
                    stopFinished.complete(Unit)
                },
            )
            withTimeout(5_000L) { stopStarted.await() }

            // Во время executeStopOperation приходит новый явный ACTION_START(startId = 2).
            val pendingGate = CompletableDeferred<Unit>()
            val pending = commands.registerPendingStart(startId = 2, dispatchedCommandId = 2L) {
                pendingGate.await()
            }
            checkNotNull(pending)
            assertTrue(commands.hasPendingStart())

            // Завершаем STOP пока новый START ещё ожидает в registerPendingStart.
            allowStopFinish.complete(Unit)
            withTimeout(5_000L) { stopFinished.await() }

            assertEquals("Состояние STOPPED всё равно должно быть зафиксировано", 1, stoppedPublished.get())
            assertTrue(
                "Завершение STOP не должно вызывать stopSelfResult(2) при ожидающем ACTION_START, получено: $stopSelfCalls",
                stopSelfCalls.isEmpty(),
            )
            assertEquals(0, foregroundRemoved.get())
            pendingGate.complete(Unit)
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun defect03_2_stopCompletionStopsSelfNormallyWhenIdle(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val stopSelfCalls = mutableListOf<Int>()
        try {
            val done = CompletableDeferred<Unit>()
            assertTrue(
                commands.submit(startId = 7, commandId = 7L, isStop = true) { opId ->
                    commands.commitStop(
                        id = opId,
                        onStopped = {},
                        onIdleStopSelf = { latestStartId -> stopSelfCalls.add(latestStartId) },
                    )
                    done.complete(Unit)
                },
            )
            withTimeout(5_000L) { done.await() }
            assertEquals(listOf(7), stopSelfCalls)
        } finally {
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun stress12000OwnershipTransitionsAcrossThreeSeeds(): Unit = runBlocking {
        val seeds = longArrayOf(120301L, 120302L, 120303L)
        val stepsPerSeed = 4_000
        var totalTransitions = 0

        for (seed in seeds) {
            val rng = Random(seed)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val commands = TunnelCommands(scope)
            val gate = VpnStateWriteGate()
            var serviceGen = gate.acquireServiceGeneration()
            val consumer = VpnStateConsumer()
            val tun = TunOwner<CountingCloseable>()
            val allFds = mutableListOf<CountingCloseable>()
            val retired = TunRetirementCoordinator<CountingCloseable>(
                fallbackTimeoutMs = 5_000L,
                scheduleFallback = { _, _ -> { } },
                registerHandoverObserver = { _, _ -> null },
            )
            val nextFdId = AtomicInteger(0)
            val latestDiskCmd = java.util.concurrent.atomic.AtomicReference<VpnCommandRecord?>(null)
            val cmdSeq = AtomicLong(0L)
            val activeStartId = AtomicInteger(0)
            val runningCount = AtomicInteger(0)
            val staleRunningAfterStop = AtomicInteger(0)
            val staleSelectionWrites = AtomicInteger(0)
            val activeStopId = AtomicLong(0L)
            val stopSelfWhilePending = AtomicInteger(0)
            val foreground = AtomicBoolean(false)
            val latestSnapshot = java.util.concurrent.atomic.AtomicReference(
                VpnStatusSnapshot(state = VpnConnectionState.STOPPED, servicePid = 101),
            )
            val isStoppedByUserOp = AtomicLong(-1L)

            val policyA = TunPolicy(1400, ipv6 = false, bypassLan = false, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())
            val policyB = TunPolicy(1380, ipv6 = true, bypassLan = false, dns = listOf("1.1.1.1"), includeOnly = false, apps = emptyMap())

            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Default,
                myPid = { 101 },
                currentSnapshot = { latestSnapshot.get() },
                hasActiveTunnel = { tun.current != null },
                readLatestCommand = { Result.success(latestDiskCmd.get()) },
                verifyTarget = { _, _ ->
                    if (rng.nextInt(4) == 0) delay(0)
                    ServiceStartVerificationOutcome.Valid(null)
                },
                promoteToForeground = { foreground.set(true) },
                stopForegroundRemove = { foreground.set(false) },
                stopSelfResult = { sid ->
                    if (commands.hasPendingStart()) stopSelfWhilePending.incrementAndGet()
                    sid >= 0
                },
                publishIdleError = { opId, msg ->
                    latestSnapshot.set(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = opId, errorMessage = msg))
                },
                onStartAccepted = { _, _ -> },
                runStart = { opId, req ->
                    val genAtStart = serviceGen
                    val committed = commands.commit(opId) {
                        if (activeStopId.get() > req.dispatchedCommandId && req.dispatchedCommandId > 0L) {
                            staleRunningAfterStop.incrementAndGet()
                            return@commit
                        }
                        if (isStoppedByUserOp.get() == opId) {
                            staleRunningAfterStop.incrementAndGet()
                            return@commit
                        }
                        val policy = if (rng.nextBoolean()) policyA else policyB
                        tun.acquire(
                            request = policy,
                            valid = { it.open },
                            retireOld = { oldFd, _, kind -> retired.retire(oldFd, "tun${nextFdId.get()}", kind) },
                        ) {
                            CountingCloseable(nextFdId.incrementAndGet()).also { synchronized(allFds) { allFds.add(it) } }
                        }
                        val snap = VpnStatusSnapshot(
                            state = VpnConnectionState.RUNNING,
                            profileId = req.profileId,
                            servicePid = 101,
                            operationId = opId,
                            updatedAtMs = System.currentTimeMillis() + totalTransitions,
                        )
                        if (gate.isServiceCurrent(genAtStart)) {
                            latestSnapshot.set(snap)
                            consumer.onBroadcast(com.mirage.vpn.data.VpnIpc.ParsedVpnSnapshot(snap, false))
                            runningCount.incrementAndGet()
                        }
                    }
                    if (!committed) {
                        // После отмены/STOP запоздалая запись выбора запрещена.
                        val wroteSelection = commands.commit(opId) { staleSelectionWrites.incrementAndGet() }
                        assertFalse(wroteSelection)
                    }
                },
                onStopAccepted = { cmdId ->
                    if (cmdId != null && cmdId > activeStopId.get()) {
                        activeStopId.set(cmdId)
                    }
                    retired.closeAllNow()
                },
                runStop = { opId, _, _ ->
                    isStoppedByUserOp.set(opId)
                    commands.commitStop(
                        id = opId,
                        onStopped = {
                            retired.closeAllNow()
                            tun.close()
                            val snap = VpnStatusSnapshot(
                                state = VpnConnectionState.STOPPED,
                                servicePid = 101,
                                operationId = opId,
                                updatedAtMs = System.currentTimeMillis() + totalTransitions,
                            )
                            latestSnapshot.set(snap)
                        },
                        onIdleStopSelf = { latestStartId ->
                            if (commands.hasPendingStart()) stopSelfWhilePending.incrementAndGet()
                            assertTrue(latestStartId >= 0)
                        },
                    )
                },
            )

            try {
                for (step in 1..stepsPerSeed) {
                    totalTransitions++
                    val startId = activeStartId.incrementAndGet()
                    when (rng.nextInt(100)) {
                        in 0..39 -> {
                            val cid = cmdSeq.incrementAndGet()
                            latestDiskCmd.set(VpnCommandRecord(isStop = false, id = cid, elapsedNs = step.toLong()))
                            admission.onStartIntent(
                                profileId = "p${rng.nextInt(3)}",
                                expectedConfigDigest = null,
                                startId = startId,
                                commandId = cid,
                                receivedNs = step.toLong(),
                            )
                        }
                        in 40..64 -> {
                            val cid = cmdSeq.incrementAndGet()
                            latestDiskCmd.set(VpnCommandRecord(isStop = true, id = cid, elapsedNs = step.toLong()))
                            admission.onStopIntent(startId = startId, commandId = cid)
                        }
                        in 65..74 -> {
                            // Always-on START с commandId = 0L в гонке с STOP/START
                            admission.onStartIntent(
                                profileId = "p_always_on",
                                expectedConfigDigest = null,
                                startId = startId,
                                commandId = 0L,
                                receivedNs = step.toLong(),
                            )
                        }
                        in 75..84 -> {
                            // onRevoke
                            retired.closeAllNow()
                            admission.onRevoke()
                        }
                        in 85..92 -> {
                            // Повторный STOP с тем же или старым commandId
                            val oldCid = (cmdSeq.get() - rng.nextInt(3)).coerceAtLeast(1L)
                            admission.onStopIntent(startId = startId, commandId = oldCid)
                        }
                        else -> {
                            // Симуляция пересоздания службы: новая генерация VpnStateWriteGate
                            serviceGen = gate.acquireServiceGeneration()
                            assertFalse(gate.isServiceCurrent(serviceGen - 1))
                        }
                    }
                }

                // Финальный STOP и проверка победы STOP над любыми запоздалыми START.
                val finalStopCid = cmdSeq.incrementAndGet()
                latestDiskCmd.set(VpnCommandRecord(isStop = true, id = finalStopCid, elapsedNs = 99_999L))
                val finalStopDone = CompletableDeferred<Unit>()
                assertTrue(
                    commands.submit(startId = activeStartId.incrementAndGet(), commandId = finalStopCid, isStop = true) { opId ->
                        commands.commitStop(
                            id = opId,
                            onStopped = {
                                retired.closeAllNow()
                                tun.close()
                                latestSnapshot.set(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, servicePid = 101, operationId = opId))
                            },
                            onIdleStopSelf = { },
                        )
                        finalStopDone.complete(Unit)
                    },
                )
                withTimeout(10_000L) { finalStopDone.await() }

                assertEquals("STOP должен побеждать (seed=$seed)", VpnConnectionState.STOPPED, latestSnapshot.get().state)
                assertEquals("0 устаревших RUNNING после STOP (seed=$seed)", 0, staleRunningAfterStop.get())
                assertEquals("0 устаревших записей выбора (seed=$seed)", 0, staleSelectionWrites.get())
                assertEquals("0 stopSelf при ожидающем START (seed=$seed)", 0, stopSelfWhilePending.get())
                assertFalse("Нет отложенных FD в TunRetirementCoordinator (seed=$seed)", retired.hasPending)
                synchronized(allFds) {
                    val doubleClosed = allFds.count { it.closeCount.get() > 1 }
                    val leaked = allFds.count { it.closeCount.get() == 0 }
                    assertEquals("0 двойных close() FD (seed=$seed)", 0, doubleClosed)
                    assertEquals("0 незакрытых FD после STOP (seed=$seed)", 0, leaked)
                }

                // Новый явный START после финального STOP обязан сработать.
                val restartCid = cmdSeq.incrementAndGet()
                latestDiskCmd.set(VpnCommandRecord(isStop = false, id = restartCid, elapsedNs = 100_000L))
                val restarted = CompletableDeferred<Long>()
                assertTrue(
                    commands.submit(startId = activeStartId.incrementAndGet(), commandId = restartCid, isStop = false) { opId ->
                        commands.commit(opId) {
                            latestSnapshot.set(VpnStatusSnapshot(state = VpnConnectionState.RUNNING, servicePid = 101, operationId = opId))
                            restarted.complete(opId)
                        }
                    },
                )
                withTimeout(5_000L) { restarted.await() }
                assertEquals("Новый явный START после STOP обязан работать (seed=$seed)", VpnConnectionState.RUNNING, latestSnapshot.get().state)
            } finally {
                retired.closeAllNow()
                tun.close()
                commands.close()
                scope.cancel()
            }
        }
        assertEquals(12_000, totalTransitions)
    }
}
