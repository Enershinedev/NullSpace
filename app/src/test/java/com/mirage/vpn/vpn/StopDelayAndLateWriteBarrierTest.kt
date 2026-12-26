package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.LibraryFileStore
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.RealLibraryFileOps
import com.mirage.vpn.data.SubscriptionBatchImporter
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.BatchImportParser
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.SubscriptionFetcher
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class StopDelayAndLateWriteBarrierTest {
    @Test
    fun stopDoesNotWaitForFinalAutomaticRouteRead() {
        val gate = VpnCommandGate { 100L }
        val stamp = gate.captureStartStamp()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        var afterRead = false
        try {
            val start = executor.submit<VpnStartDispatchResult> {
                gate.dispatchStart(
                    stamp = stamp,
                    canCommit = {
                        if (afterRead) {
                            reading.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        true
                    },
                    readCommand = { afterRead = true; null },
                    writeCommand = { error("Superseded START wrote a command") },
                    deleteCommand = {},
                    sendStart = { error("Superseded START dispatched") },
                )
            }
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            val stop = executor.submit<Long> { gate.registerStopInMemory() }
            assertTrue(stop.get(1, TimeUnit.SECONDS) > 0)
            release.countDown()
            assertEquals(VpnStartDispatchResult.Superseded, start.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }


    @Test
    fun importBatchDoesNotBlockMainThreadWhenLibraryFileLockHeld() = runBlocking {
        val filesDir = Files.createTempDirectory("b01-lib-files").toFile()
        val nbDir = Files.createTempDirectory("b01-lib-nb").toFile()
        val store = LibraryFileStore(RealLibraryFileOps)
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "b01-ui-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val uiScope = CoroutineScope(SupervisorJob() + mainDispatcher)

        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val lockHolder = Thread({
            store.withFileLock(filesDir, nbDir, "library") {
                lockAcquired.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }, "b01-lock-holder").apply { start() }

        try {
            assertTrue(lockAcquired.await(3, TimeUnit.SECONDS))

            val readSettingsThread = AtomicReference<String>()
            val readSubsThread = AtomicReference<String>()
            val importStartedOnMain = CountDownLatch(1)
            val uiStopAccepted = CountDownLatch(1)

            val importJob = uiScope.launch {
                importStartedOnMain.countDown()
                SubscriptionBatchImporter.run(
                    rawInput = "https://example.test/sub",
                    parseInput = { input ->
                        withContext(Dispatchers.IO) { BatchImportParser.parse(input) }
                    },
                    readSettings = {
                        readSettingsThread.set(Thread.currentThread().name)
                        store.withFileLock(filesDir, nbDir, "settings") { AppSettings() }
                    },
                    readSubscriptions = {
                        readSubsThread.set(Thread.currentThread().name)
                        store.withFileLock(filesDir, nbDir, "subscriptions") { emptyList<SubscriptionGroup>() }
                    },
                    fetchUrl = {
                        FetchedSubscriptionProfiles(
                            fetched = FetchedSubscription("", SubscriptionInfo(url = it)),
                            profiles = emptyList(),
                            usedUserAgent = SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { _, _ -> },
                )
            }

            assertTrue(importStartedOnMain.await(2, TimeUnit.SECONDS))
            Thread.sleep(150L)

            uiScope.launch { uiStopAccepted.countDown() }
            val acceptedWhileLocked = uiStopAccepted.await(500L, TimeUnit.MILLISECONDS)

            releaseLock.countDown()
            importJob.join()

            assertTrue(
                "UI main thread must accept STOP before library file lock is released (readSettings ran on ${readSettingsThread.get()})",
                acceptedWhileLocked,
            )
            assertFalse("readSettings must not run on main thread", readSettingsThread.get() == "b01-ui-main")
            assertFalse("readSubscriptions must not run on main thread", readSubsThread.get() == "b01-ui-main")
        } finally {
            releaseLock.countDown()
            lockHolder.join(2_000L)
            uiScope.cancel()
            mainDispatcher.close()
            filesDir.deleteRecursively()
            nbDir.deleteRecursively()
        }
    }

    @Test
    fun stopAcceptedWhileDispatchStartBlockedOnCommandLockAndBinder_andOrderPreserved() {
        val clock = AtomicLong(1_000L)
        val gate = VpnCommandGate { clock.addAndGet(10L) }
        val commandFile = AtomicReference<String?>(null)

        // Scenario A: dispatchStart blocked waiting for command file lock -> STOP accepted immediately,
        // and once file lock is released, START sees superseded stamp and never writes or sends.
        val storageLockEntered = CountDownLatch(1)
        val releaseStorageLock = CountDownLatch(1)
        val sendStartCallsA = AtomicInteger(0)
        val stampA = gate.captureStartStamp()
        val resultA = AtomicReference<VpnStartDispatchResult?>()

        val startThreadA = Thread({
            resultA.set(
                gate.dispatchStart(
                    stamp = stampA,
                    canCommit = { gate.isStampCurrentInMemory(stampA) },
                    readCommand = { commandFile.get() },
                    writeCommand = { commandFile.set(it) },
                    deleteCommand = { commandFile.set(null) },
                    withStorageLock = { block ->
                        storageLockEntered.countDown()
                        releaseStorageLock.await(5, TimeUnit.SECONDS)
                        block()
                    },
                    sendStart = { sendStartCallsA.incrementAndGet() },
                ),
            )
        }, "b01-start-lock").apply { start() }

        try {
            assertTrue(storageLockEntered.await(3, TimeUnit.SECONDS))

            val stopAcceptedA = CountDownLatch(1)
            val stopIdA = AtomicLong(0L)
            val stopThreadA = Thread({
                stopIdA.set(gate.registerStopInMemory())
                stopAcceptedA.countDown()
            }, "b01-ui-stop-a").apply { start() }

            assertTrue(
                "UI STOP must be accepted while dispatchStart waits for command file lock",
                stopAcceptedA.await(500L, TimeUnit.MILLISECONDS),
            )
            stopThreadA.join(2_000L)
            releaseStorageLock.countDown()
            startThreadA.join(2_000L)

            assertEquals(VpnStartDispatchResult.Superseded, resultA.get())
            assertEquals(0, sendStartCallsA.get())
            assertEquals(null, commandFile.get())
            assertEquals(
                VpnCommandGate.StopPersistOutcome.WRITTEN,
                gate.persistStopIfLatest(
                    id = stopIdA.get(),
                    readCommand = { commandFile.get() },
                    writeCommand = { commandFile.set(it) },
                ),
            )
            assertEquals("stop:${stopIdA.get()}", commandFile.get())
        } finally {
            releaseStorageLock.countDown()
            startThreadA.join(2_000L)
        }

        // Scenario B: dispatchStart already wrote start:<id> and is blocked inside Binder sendStart.
        // UI STOP must succeed immediately, persist stop:<newer> to vpn.command, AND if sendStart fails,
        // conditional rollback must NOT overwrite stop:<newer>.
        val binderEntered = CountDownLatch(1)
        val releaseBinder = CountDownLatch(1)
        val stampB = gate.captureStartStamp()
        val resultB = AtomicReference<VpnStartDispatchResult?>()

        val startThreadB = Thread({
            resultB.set(
                gate.dispatchStart(
                    stamp = stampB,
                    canCommit = { gate.isStampCurrentInMemory(stampB) },
                    readCommand = { commandFile.get() },
                    writeCommand = { commandFile.set(it) },
                    deleteCommand = { commandFile.set(null) },
                    sendStart = {
                        binderEntered.countDown()
                        releaseBinder.await(5, TimeUnit.SECONDS)
                        throw IllegalStateException("Binder failure after STOP")
                    },
                ),
            )
        }, "b01-start-binder").apply { start() }

        try {
            assertTrue(binderEntered.await(3, TimeUnit.SECONDS))

            val stopAcceptedB = CountDownLatch(1)
            val stopIdB = AtomicLong(0L)
            val stopPersistedB = AtomicReference<VpnCommandGate.StopPersistOutcome?>()
            val stopThreadB = Thread({
                val id = gate.registerStopInMemory()
                stopIdB.set(id)
                stopAcceptedB.countDown()
                stopPersistedB.set(
                    gate.persistStopIfLatest(
                        id = id,
                        readCommand = { commandFile.get() },
                        writeCommand = { commandFile.set(it) },
                    ),
                )
            }, "b01-ui-stop-b").apply { start() }

            assertTrue(
                "UI STOP must be accepted while dispatchStart is blocked in Binder",
                stopAcceptedB.await(500L, TimeUnit.MILLISECONDS),
            )
            stopThreadB.join(2_000L)
            assertEquals(VpnCommandGate.StopPersistOutcome.WRITTEN, stopPersistedB.get())
            assertEquals("stop:${stopIdB.get()}", commandFile.get())

            // Release failing Binder call: rollback must NOT clobber stop:<stopIdB>.
            releaseBinder.countDown()
            startThreadB.join(2_000L)
            assertTrue(resultB.get() is VpnStartDispatchResult.Failed)
            assertEquals(
                "Failed START rollback must not overwrite newer STOP",
                "stop:${stopIdB.get()}",
                commandFile.get(),
            )
        } finally {
            releaseBinder.countDown()
            startThreadB.join(2_000L)
        }
    }

    @Test
    fun stopOrderPreservedAcrossQueuedStopsAndSubsequentStart() {
        val clock = AtomicLong(5_000L)
        val gate = VpnCommandGate { clock.addAndGet(10L) }
        val commandFile = AtomicReference<String?>(null)
        val enqueueOrder = CopyOnWriteArrayList<Long>()

        val id1 = gate.registerStopInMemory { enqueueOrder.add(it) }
        val id2 = gate.registerStopInMemory { enqueueOrder.add(it) }
        assertTrue(id2 > id1)
        assertEquals(listOf(id1, id2), enqueueOrder)

        // Newer STOP written first; older STOP must not overwrite newer STOP.
        assertEquals(
            VpnCommandGate.StopPersistOutcome.WRITTEN,
            gate.persistStopIfLatest(id2, { commandFile.get() }, { commandFile.set(it) }),
        )
        assertEquals(
            VpnCommandGate.StopPersistOutcome.SUPERSEDED,
            gate.persistStopIfLatest(id1, { commandFile.get() }, { commandFile.set(it) }),
        )
        assertEquals("stop:$id2", commandFile.get())

        // Subsequent explicit START after STOP(id2) wins and older STOP(id2) cannot overwrite it.
        val stampAfterStop = gate.captureStartStamp()
        val dispatched = gate.dispatchStart(
            stamp = stampAfterStop,
            readCommand = { commandFile.get() },
            writeCommand = { commandFile.set(it) },
            deleteCommand = { commandFile.set(null) },
            sendStart = {},
        )
        assertTrue(dispatched is VpnStartDispatchResult.Dispatched)
        val startId = (dispatched as VpnStartDispatchResult.Dispatched).commandId
        assertEquals("start:$startId", commandFile.get())
        assertEquals(
            VpnCommandGate.StopPersistOutcome.SUPERSEDED,
            gate.persistStopIfLatest(id2, { commandFile.get() }, { commandFile.set(it) }),
        )
        assertEquals("start:$startId", commandFile.get())
    }

    @Test
    fun recreatedServiceSnapshotNotOverwrittenByLateDiskWriteAndOldQueuesShutdown() {
        val filesDir = Files.createTempDirectory("b01-state-files").toFile()
        val nbDir = Files.createTempDirectory("b01-state-nb").toFile()
        val store = LibraryFileStore(RealLibraryFileOps)
        val stateFile = File(filesDir, "vpn_state.json")
        val gate = VpnStateWriteGate()

        val lockHeld = CountDownLatch(1)
        val releaseStateLock = CountDownLatch(1)
        val lockHolder = Thread({
            store.withFileLock(filesDir, nbDir, "vpn_state") {
                lockHeld.countDown()
                releaseStateLock.await(5, TimeUnit.SECONDS)
            }
        }, "b01-vpn-state-lock").apply { start() }

        val broadcasts = CopyOnWriteArrayList<Pair<Long, VpnStatusSnapshot>>()
        val svc1DiskWaiting = CountDownLatch(1)
        val svc2DiskWritten = CountDownLatch(1)
        val svc1NotifyFinished = CountDownLatch(1)
        val svc2NotifyFinished = CountDownLatch(1)

        val saveToDisk: (VpnStatusSnapshot, () -> Boolean) -> Boolean = { snap, canWrite ->
            store.withFileLock(filesDir, nbDir, "vpn_state") {
                if (!canWrite()) return@withFileLock false
                val tmp = File(filesDir, "vpn_state.json.tmp")
                tmp.writeText(LibraryJsonCodec.serializeVpnState(snap).toString(), Charsets.UTF_8)
                Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                true
            }
        }

        val svc1DiskExec = Executors.newSingleThreadExecutor { Thread(it, "b01-svc1-disk") }
        val svc1NotifyExec = Executors.newSingleThreadExecutor { Thread(it, "b01-svc1-notify") }
        val svc2DiskExec = Executors.newSingleThreadExecutor { Thread(it, "b01-svc2-disk") }
        val svc2NotifyExec = Executors.newSingleThreadExecutor { Thread(it, "b01-svc2-notify") }

        val binderHeld = CountDownLatch(1)
        val releaseBinder = CountDownLatch(1)

        val publisher1 = VpnStatePublisher(
            gate = gate,
            notifyStateChanged = { snap ->
                broadcasts.add(1L to snap)
                svc1NotifyFinished.countDown()
            },
            saveState = { snap, canWrite ->
                svc1DiskWaiting.countDown()
                saveToDisk(snap, canWrite)
            },
            readAlwaysOnLockdown = {
                binderHeld.countDown()
                releaseBinder.await(5, TimeUnit.SECONDS)
                false to false
            },
            diskExecutor = svc1DiskExec,
            notifyExecutor = svc1NotifyExec,
        )

        try {
            assertTrue(lockHeld.await(3, TimeUnit.SECONDS))

            // Service #1 publishes RUNNING, then onDestroy publishes STOPPED and shuts down its queues
            // while both .vpn_state.lock and Binder are held.
            val s1Running = publisher1.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "old", socksPort = 10808, operationId = 5),
                commandId = 10L, servicePid = 42, nowMs = 10_000L, previousUpdatedAtMs = 0L,
            )
            publisher1.enqueue(s1Running)
            assertTrue(svc1DiskWaiting.await(3, TimeUnit.SECONDS))
            assertTrue(binderHeld.await(3, TimeUnit.SECONDS))

            val s1Stopped = publisher1.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = 5),
                commandId = 11L, servicePid = 42, nowMs = 10_000L, previousUpdatedAtMs = s1Running.updatedAtMs,
            )
            publisher1.enqueue(s1Stopped)
            publisher1.shutdown()
            assertTrue("Old publisher queues must be shut down on onDestroy", publisher1.isShutdown())

            // Recreate Service #2 BEFORE Service #1's disk write or Binder call completes!
            val publisher2 = VpnStatePublisher(
                gate = gate,
                notifyStateChanged = { snap ->
                    broadcasts.add(2L to snap)
                    svc2NotifyFinished.countDown()
                },
                saveState = { snap, canWrite ->
                    val written = saveToDisk(snap, canWrite)
                    if (written) svc2DiskWritten.countDown()
                    written
                },
                diskExecutor = svc2DiskExec,
                notifyExecutor = svc2NotifyExec,
            )
            val s2Running = publisher2.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "new-profile", socksPort = 10809, operationId = 1),
                commandId = 12L, servicePid = 42, nowMs = 10_000L, previousUpdatedAtMs = 0L,
            )
            assertTrue(
                "Recreated service updatedAtMs must strictly advance past destroyed service",
                s2Running.updatedAtMs > s1Stopped.updatedAtMs,
            )
            publisher2.enqueue(s2Running)

            // Release both .vpn_state.lock and Binder.
            releaseStateLock.countDown()
            releaseBinder.countDown()

            assertTrue(svc2DiskWritten.await(3, TimeUnit.SECONDS))
            assertTrue(svc2NotifyFinished.await(3, TimeUnit.SECONDS))
            // Wait for destroyed service #1 executors to fully terminate (draining any late tasks).
            assertTrue("Service #1 disk executor must terminate cleanly", svc1DiskExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue("Service #1 notify executor must terminate cleanly", svc1NotifyExec.awaitTermination(3, TimeUnit.SECONDS))
            publisher2.shutdown()
            assertTrue(svc2DiskExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(svc2NotifyExec.awaitTermination(3, TimeUnit.SECONDS))

            // Verify disk snapshot is NOT clobbered by Service #1's late STOPPED write.
            val persisted = LibraryJsonCodec.parseVpnState(JSONObject(stateFile.readText(Charsets.UTF_8)))
            assertEquals(VpnConnectionState.RUNNING, persisted.state)
            assertEquals("new-profile", persisted.profileId)
            assertEquals(10809, persisted.socksPort)
            assertEquals(1L, persisted.operationId)

            // Verify Service #1's stale broadcast was dropped after recreation.
            assertTrue(
                "Stale broadcasts from destroyed Service #1 must be dropped, got: $broadcasts",
                broadcasts.none { it.first == 1L },
            )
            assertEquals(listOf(2L to s2Running), broadcasts.toList())
        } finally {
            releaseStateLock.countDown()
            releaseBinder.countDown()
            lockHolder.join(2_000L)
            svc1DiskExec.shutdownNow()
            svc1NotifyExec.shutdownNow()
            svc2DiskExec.shutdownNow()
            svc2NotifyExec.shutdownNow()
            filesDir.deleteRecursively()
            nbDir.deleteRecursively()
        }
    }

    @Test
    fun monitorRoundApplyWithBlockedBinderDoesNotBlockStopAndDropsStaleAlerts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commands = TunnelCommands(scope)
        val networkLock = Any()
        var now = 20_000L
        val recovery = RecoveryCoordinator { now }
        recovery.update(PhysicalLink("net1", "WIFI", validated = true, signature = "sig1"))
        now += recovery.delayMs()
        val ticket = recovery.take()
        val monitor = ConnectionMonitor()
        val outage = Outage()
        val budget = RecoveryBudget(now = { now })
        val adaptiveSession = AdaptiveSession()
        val settings = AppSettings(monitorEnabled = true, notifyLoss = true, notifyRecovery = true)

        // Hold Binder inside both NotificationManager and Broadcast delivery.
        val alertBinderEntered = CountDownLatch(1)
        val releaseAlertBinder = CountDownLatch(1)
        val broadcastBinderEntered = CountDownLatch(1)
        val releaseBroadcastBinder = CountDownLatch(1)

        val postedAlerts = CopyOnWriteArrayList<ConnectionHealth>()
        val clearCalls = AtomicInteger(0)
        val postedBroadcasts = CopyOnWriteArrayList<VpnStatusSnapshot>()

        val alertExec = Executors.newSingleThreadExecutor { Thread(it, "b01-alerts") }
        val alertQueue = ConnectionAlertQueue(
            createChannelAction = {},
            clearAction = { clearCalls.incrementAndGet() },
            canNotifyAction = {
                alertBinderEntered.countDown()
                releaseAlertBinder.await(5, TimeUnit.SECONDS)
                true
            },
            notifyAction = { health, _, _, isStillCurrent ->
                if (!isStillCurrent()) {
                    false
                } else {
                    postedAlerts.add(health)
                    true
                }
            },
            executor = alertExec,
        )

        val stateGate = VpnStateWriteGate()
        val diskExec = Executors.newSingleThreadExecutor { Thread(it, "b01-mon-disk") }
        val notifyExec = Executors.newSingleThreadExecutor { Thread(it, "b01-mon-notify") }
        val statePublisher = VpnStatePublisher(
            gate = stateGate,
            notifyStateChanged = { snap ->
                broadcastBinderEntered.countDown()
                releaseBroadcastBinder.await(5, TimeUnit.SECONDS)
                postedBroadcasts.add(snap)
            },
            saveState = { _, canWrite -> canWrite() },
            diskExecutor = diskExec,
            notifyExecutor = notifyExec,
        )

        try {
            val opIdDeferred = CompletableDeferred<Long>()
            val opHold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                opIdDeferred.complete(id)
                opHold.await()
            })
            val opId = opIdDeferred.await()

            var currentSnapshot = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = "p1",
                socksPort = 10808,
                health = ConnectionHealth.HEALTHY,
                operationId = opId,
                servicePid = 77,
                updatedAtMs = 1_000L,
            )
            var activeSessionId: String? = "sid-1"

            fun publishState(next: VpnStatusSnapshot) {
                val normalized = statePublisher.normalizeForMemory(next, 1L, 77, 2_000L, currentSnapshot.updatedAtMs)
                currentSnapshot = normalized
                statePublisher.enqueue(normalized)
            }

            // First failure arms the confirmation window; second consecutive failure confirms PATH_UNAVAILABLE
            // under networkLock + commands.commit -> triggers publishState + alertQueue.show.
            assertEquals(
                ConnectionHealth.CHECKING,
                monitor.sample(ticket.revision, recovery.revision, validated = true, verdict = ProbeVerdict.TRANSPORT),
            )
            val roundContext = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(recovery),
                bridgeGeneration = 1L,
                sessionEpoch = adaptiveSession.sessionEpoch,
                ownerEpoch = adaptiveSession.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = null,
                adaptiveActive = false,
            )

            val applyDone = CountDownLatch(1)
            val applyThread = Thread({
                synchronized(networkLock) {
                    MonitorRoundAdmission.applyLocked(
                        context = roundContext,
                        recovery = recovery,
                        currentBridgeGeneration = 1L,
                        currentLinkEpoch = 1L,
                        adaptiveSession = adaptiveSession,
                        monitor = monitor,
                        outage = outage,
                        budget = budget,
                        commands = commands,
                        verdict = ProbeVerdict.TRANSPORT,
                        revision = ticket.revision,
                        regular = true,
                        initialAutoFailoverEnabled = false,
                        initialSelectedProfileId = "p1",
                        profileId = "p1",
                        startedAsAdaptive = false,
                        stall = false,
                        attempted = false,
                        isRunning = { currentSnapshot.state == VpnConnectionState.RUNNING },
                        currentHealth = { currentSnapshot.health },
                        onConfirmLoss = { health ->
                            val changed = outage.confirm(health)
                            val confirmed = outage.failure ?: return@applyLocked
                            if (currentSnapshot.health != confirmed) {
                                publishState(currentSnapshot.copy(health = confirmed))
                            }
                            if (changed) {
                                val sid = activeSessionId
                                alertQueue.show(confirmed, sid, settings) {
                                    commands.isCurrent(opId) && activeSessionId == sid
                                }
                            }
                        },
                        onPublishHealth = { h -> publishState(currentSnapshot.copy(health = h)) },
                    )
                }
                applyDone.countDown()
            }, "b01-monitor").apply { start() }

            // applyLocked must return immediately even though Binder is held!
            assertTrue("applyLocked must not hold networkLock/commands across Binder", applyDone.await(500L, TimeUnit.MILLISECONDS))
            applyThread.join(2_000L)

            // Confirm both Binder barriers are actually engaged in background queues.
            assertTrue(alertBinderEntered.await(3, TimeUnit.SECONDS))
            assertTrue(broadcastBinderEntered.await(3, TimeUnit.SECONDS))

            // While Binder is STILL held, STOP arrives and must acquire commands.submit immediately!
            val stopAccepted = CountDownLatch(1)
            val stopPublished = CountDownLatch(1)
            val stopSubmit = commands.submit(isStop = true, onAccepted = {
                activeSessionId = null
                alertQueue.clear()
                stopAccepted.countDown()
            }) { stopOpId ->
                commands.commit(stopOpId) {
                    publishState(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = stopOpId))
                    stopPublished.countDown()
                }
            }
            assertTrue("STOP must be submitted immediately while Binder is held", stopSubmit)
            assertTrue(stopAccepted.await(500L, TimeUnit.MILLISECONDS))
            assertTrue(stopPublished.await(3, TimeUnit.SECONDS))

            // Now release Binder barriers and close alertQueue.
            releaseAlertBinder.countDown()
            releaseBroadcastBinder.countDown()
            alertQueue.close()
            statePublisher.shutdown()

            assertTrue(alertExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(diskExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(notifyExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(alertQueue.isShutdown())

            // Stale LOCAL_ERROR alert queued before STOP must be DROPPED!
            assertEquals(
                "Stale alert from superseded session must be dropped after Binder unblocks",
                emptyList<ConnectionHealth>(),
                postedAlerts.toList(),
            )
            assertTrue("clear() must have been executed", clearCalls.get() >= 1)
            assertEquals(VpnConnectionState.STOPPED, postedBroadcasts.last().state)
        } finally {
            releaseAlertBinder.countDown()
            releaseBroadcastBinder.countDown()
            alertExec.shutdownNow()
            diskExec.shutdownNow()
            notifyExec.shutdownNow()
            commands.close()
            scope.cancel()
        }
    }

    @Test
    fun fullAcceptance_holdBothFileLocksAndBinder_recreateServiceBeforeWriteCompletes() = runBlocking {
        val filesDir = Files.createTempDirectory("b01-acc-files").toFile()
        val nbDir = Files.createTempDirectory("b01-acc-nb").toFile()
        val store = LibraryFileStore(RealLibraryFileOps)
        val stateFile = File(filesDir, "vpn_state.json")
        val commandFile = File(nbDir, "vpn.command")
        val commandLockFile = File(nbDir, "vpn.command.lock")

        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-ui-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val uiScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val stopDispatchExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-stop-dispatch") }

        val libLockAcquired = CountDownLatch(1)
        val stateLockAcquired = CountDownLatch(1)
        val cmdLockAcquired = CountDownLatch(1)
        val releaseAllLocks = CountDownLatch(1)
        val releaseBinder = CountDownLatch(1)

        // Hold BOTH LibraryFileStore file locks (.library.lock and .vpn_state.lock) + vpn.command.lock.
        val libHolder = Thread({
            store.withFileLock(filesDir, nbDir, "library") {
                libLockAcquired.countDown()
                releaseAllLocks.await(5, TimeUnit.SECONDS)
            }
        }, "b01-acc-lib-lock").apply { start() }

        val stateHolder = Thread({
            store.withFileLock(filesDir, nbDir, "vpn_state") {
                stateLockAcquired.countDown()
                releaseAllLocks.await(5, TimeUnit.SECONDS)
            }
        }, "b01-acc-state-lock").apply { start() }

        val cmdInProcessLock = java.util.concurrent.locks.ReentrantLock()
        val withCmdFileLock: (() -> Unit) -> Unit = { block ->
            cmdInProcessLock.lock()
            try {
                commandLockFile.parentFile?.mkdirs()
                RandomAccessFile(commandLockFile, "rw").use { raf ->
                    raf.channel.lock().use { block() }
                }
            } finally {
                cmdInProcessLock.unlock()
            }
        }
        val cmdLockHolder = Thread({
            withCmdFileLock {
                cmdLockAcquired.countDown()
                releaseAllLocks.await(5, TimeUnit.SECONDS)
            }
        }, "b01-acc-cmd-lock").apply { start() }

        val svc1DiskExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-svc1-disk") }
        val svc1NotifyExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-svc1-notify") }
        val svc1AlertExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-svc1-alerts") }
        val svc2DiskExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-svc2-disk") }
        val svc2NotifyExec = Executors.newSingleThreadExecutor { Thread(it, "b01-acc-svc2-notify") }

        try {
            assertTrue(libLockAcquired.await(3, TimeUnit.SECONDS))
            assertTrue(stateLockAcquired.await(3, TimeUnit.SECONDS))
            assertTrue(cmdLockAcquired.await(3, TimeUnit.SECONDS))

            val clock = AtomicLong(10_000L)
            val commandGate = VpnCommandGate { clock.addAndGet(10L) }
            val stateGate = VpnStateWriteGate()
            val postedAlerts = CopyOnWriteArrayList<String>()
            val postedBroadcasts = CopyOnWriteArrayList<Pair<Long, VpnStatusSnapshot>>()
            val stopDispatchedViaBinder = CountDownLatch(1)

            // 1. Start importBatch on UI main thread while .library.lock is held.
            val importJob = uiScope.launch {
                SubscriptionBatchImporter.run(
                    rawInput = "https://acc.example.test/sub",
                    parseInput = { input -> withContext(Dispatchers.IO) { BatchImportParser.parse(input) } },
                    readSettings = { store.withFileLock(filesDir, nbDir, "settings") { AppSettings() } },
                    readSubscriptions = { store.withFileLock(filesDir, nbDir, "subscriptions") { emptyList() } },
                    fetchUrl = {
                        FetchedSubscriptionProfiles(
                            fetched = FetchedSubscription("", SubscriptionInfo(url = it)),
                            profiles = emptyList(),
                            usedUserAgent = SubscriptionFetcher.DEFAULT_USER_AGENT,
                        )
                    },
                    editLibrary = { _, _ -> },
                )
            }

            // 2. Service #1 queues a state write + alert while .vpn_state.lock and Binder are held.
            val saveStateToDisk: (VpnStatusSnapshot, () -> Boolean) -> Boolean = { snap, canWrite ->
                store.withFileLock(filesDir, nbDir, "vpn_state") {
                    if (!canWrite()) return@withFileLock false
                    val tmp = File(filesDir, "vpn_state.json.tmp")
                    tmp.writeText(LibraryJsonCodec.serializeVpnState(snap).toString(), Charsets.UTF_8)
                    Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    true
                }
            }
            val svc1AlertInBinder = CountDownLatch(1)
            val svc1ClearAfterRecreation = AtomicInteger(0)
            val svc1Pub = VpnStatePublisher(
                gate = stateGate,
                notifyStateChanged = { snap ->
                    releaseBinder.await(5, TimeUnit.SECONDS)
                    postedBroadcasts.add(1L to snap)
                },
                saveState = saveStateToDisk,
                readAlwaysOnLockdown = {
                    releaseBinder.await(5, TimeUnit.SECONDS)
                    false to false
                },
                diskExecutor = svc1DiskExec,
                notifyExecutor = svc1NotifyExec,
            )
            val svc1Alerts = ConnectionAlertQueue(
                createChannelAction = {},
                clearAction = {
                    if (!stateGate.isServiceCurrent(svc1Pub.serviceGeneration)) {
                        svc1ClearAfterRecreation.incrementAndGet()
                    }
                },
                canNotifyAction = {
                    svc1AlertInBinder.countDown()
                    releaseBinder.await(5, TimeUnit.SECONDS)
                    true
                },
                notifyAction = { health, _, _, isStillCurrent ->
                    if (!isStillCurrent()) false else {
                        postedAlerts.add("svc1:${health.name}")
                        true
                    }
                },
                isServiceCurrent = { stateGate.isServiceCurrent(svc1Pub.serviceGeneration) },
                executor = svc1AlertExec,
            )

            val settings = AppSettings(monitorEnabled = true, notifyLoss = true, notifyRecovery = true)
            svc1Alerts.show(ConnectionHealth.PATH_UNAVAILABLE, "sid-old", settings)
            assertTrue(svc1AlertInBinder.await(3, TimeUnit.SECONDS))

            val s1Old = svc1Pub.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "old", socksPort = 10808, operationId = 3),
                commandId = 1L, servicePid = 99, nowMs = 50_000L, previousUpdatedAtMs = 0L,
            )
            svc1Pub.enqueue(s1Old)

            // 3. UI receives STOP on ui-main while ALL locks (.library.lock, .vpn_state.lock, vpn.command.lock) and Binder are STILL held!
            Thread.sleep(100L)
            val uiStopAccepted = CountDownLatch(1)
            val stopIdRef = AtomicLong(0L)
            uiScope.launch {
                val id = commandGate.registerStopInMemory { stopId ->
                    stopDispatchExec.execute {
                        commandGate.persistStopIfLatest(
                            id = stopId,
                            readCommand = { commandFile.takeIf { it.exists() }?.readText() },
                            writeCommand = { cmd ->
                                val tmp = File(nbDir, "vpn.command.tmp")
                                tmp.writeText(cmd)
                                Files.move(tmp.toPath(), commandFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                            },
                            withStorageLock = withCmdFileLock,
                        )
                        releaseBinder.await(5, TimeUnit.SECONDS)
                        stopDispatchedViaBinder.countDown()
                    }
                }
                stopIdRef.set(id)
                uiStopAccepted.countDown()
            }
            assertTrue(
                "UI must accept STOP BEFORE any file lock or Binder barrier is released",
                uiStopAccepted.await(500L, TimeUnit.MILLISECONDS),
            )

            // 4. Destroy Service #1 (queues final STOPPED + closes alerts + shuts down publisher)
            //    and recreate Service #2 BEFORE Service #1's disk write completes!
            svc1Alerts.close()
            val s1DestroyedStopped = svc1Pub.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.STOPPED, operationId = 3),
                commandId = stopIdRef.get(), servicePid = 99, nowMs = 50_000L, previousUpdatedAtMs = s1Old.updatedAtMs,
            )
            svc1Pub.enqueue(s1DestroyedStopped)
            svc1Pub.shutdown()

            val svc2Written = CountDownLatch(1)
            val svc2Notified = CountDownLatch(1)
            val svc2Pub = VpnStatePublisher(
                gate = stateGate,
                notifyStateChanged = { snap ->
                    postedBroadcasts.add(2L to snap)
                    svc2Notified.countDown()
                },
                saveState = { snap, canWrite ->
                    val ok = saveStateToDisk(snap, canWrite)
                    if (ok) svc2Written.countDown()
                    ok
                },
                diskExecutor = svc2DiskExec,
                notifyExecutor = svc2NotifyExec,
            )
            val s2Fresh = svc2Pub.normalizeForMemory(
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "recreated-profile", socksPort = 10999, operationId = 1),
                commandId = stopIdRef.get() + 1L, servicePid = 99, nowMs = 50_000L, previousUpdatedAtMs = 0L,
            )
            svc2Pub.enqueue(s2Fresh)

            // 5. Release ALL locks and Binder barriers.
            releaseAllLocks.countDown()
            releaseBinder.countDown()

            assertTrue(stopDispatchedViaBinder.await(3, TimeUnit.SECONDS))
            assertTrue(svc2Written.await(3, TimeUnit.SECONDS))
            assertTrue(svc2Notified.await(3, TimeUnit.SECONDS))
            importJob.join()
            assertTrue(svc1DiskExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(svc1NotifyExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(svc1AlertExec.awaitTermination(3, TimeUnit.SECONDS))
            svc2Pub.shutdown()
            assertTrue(svc2DiskExec.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(svc2NotifyExec.awaitTermination(3, TimeUnit.SECONDS))

            // 6. Verify all acceptance criteria:
            // (a) STOP persisted in order
            assertEquals("stop:${stopIdRef.get()}", commandFile.readText())
            // (b) New snapshot on disk NOT overwritten by Service #1's late STOPPED write
            val finalDisk = LibraryJsonCodec.parseVpnState(JSONObject(stateFile.readText(Charsets.UTF_8)))
            assertEquals(VpnConnectionState.RUNNING, finalDisk.state)
            assertEquals("recreated-profile", finalDisk.profileId)
            assertEquals(10999, finalDisk.socksPort)
            // (c) Stale notifications (both alert and Service #1 broadcasts) dropped,
            //     and destroyed Service #1's late close() never clears recreated Service #2's notification ID.
            assertEquals(emptyList<String>(), postedAlerts.toList())
            assertEquals(0, svc1ClearAfterRecreation.get())
            assertTrue(postedBroadcasts.none { it.first == 1L })
            assertEquals(listOf(2L to s2Fresh), postedBroadcasts.toList())
        } finally {
            releaseAllLocks.countDown()
            releaseBinder.countDown()
            libHolder.join(2_000L)
            stateHolder.join(2_000L)
            cmdLockHolder.join(2_000L)
            uiScope.cancel()
            mainDispatcher.close()
            stopDispatchExec.shutdownNow()
            svc1DiskExec.shutdownNow()
            svc1NotifyExec.shutdownNow()
            svc1AlertExec.shutdownNow()
            svc2DiskExec.shutdownNow()
            svc2NotifyExec.shutdownNow()
            filesDir.deleteRecursively()
            nbDir.deleteRecursively()
        }
    }
}
