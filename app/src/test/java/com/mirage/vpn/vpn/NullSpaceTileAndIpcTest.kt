package com.mirage.vpn.vpn

import android.service.quicksettings.Tile
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.isTrafficBlocked
import com.mirage.vpn.data.labelAt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher

class NullSpaceTileAndIpcTest {

    @Test
    fun sharedBlockingRuleAndTilePresentationCoverBothHeldModesAndLiveBridge() {
        val base = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            updatedAtMs = 1_000L,
            servicePid = 42,
            operationId = 5L,
        )

        // Positive port + healthy -> active tile, not blocked.
        assertFalse(base.isTrafficBlocked())
        val healthyTile = base.quickSettingsAt(1_001L)
        assertEquals(Tile.STATE_ACTIVE, healthyTile.state)
        assertEquals(ConnectionPresentation.CONNECTED.title, healthyTile.subtitle)

        // Positive port + single failed 204 (PROBE_ERROR) -> NOT blocked, stays active.
        val probeError = base.copy(health = ConnectionHealth.PROBE_ERROR, trafficHeld = false)
        assertFalse(probeError.isTrafficBlocked())
        assertEquals(ConnectionPresentation.PROBE_ERROR, probeError.labelAt(1_001L))
        val probeTile = probeError.quickSettingsAt(1_001L)
        assertEquals(Tile.STATE_ACTIVE, probeTile.state)
        assertEquals(ConnectionPresentation.PROBE_ERROR.title, probeTile.subtitle)
        assertTrue(probeError.state.canStopFromTile())

        // Legacy held TUN (socksPort = 0, trafficHeld = false) -> blocked, INACTIVE tile, STOP allowed.
        val legacyHeld = base.copy(socksPort = 0, trafficHeld = false, health = ConnectionHealth.LOCAL_ERROR)
        assertTrue(legacyHeld.isTrafficBlocked())
        assertEquals(ConnectionPresentation.BLOCKED, legacyHeld.labelAt(1_001L))
        val legacyTile = legacyHeld.quickSettingsAt(1_001L)
        assertEquals(Tile.STATE_INACTIVE, legacyTile.state)
        assertEquals(ConnectionPresentation.BLOCKED.title, legacyTile.subtitle)
        assertTrue(legacyHeld.state.canStopFromTile())

        // Adaptive held TUN (socksPort = 0, trafficHeld = true, adaptivePhase = HELD) -> blocked, INACTIVE tile, STOP allowed.
        val adaptiveHeld = base.copy(
            socksPort = 0,
            trafficHeld = true,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.HELD,
            health = ConnectionHealth.HEALTHY,
        )
        assertTrue(adaptiveHeld.isTrafficBlocked())
        assertEquals(ConnectionPresentation.ADAPTIVE_HELD, adaptiveHeld.labelAt(1_001L))
        val adaptiveTile = adaptiveHeld.quickSettingsAt(1_001L)
        assertEquals(Tile.STATE_INACTIVE, adaptiveTile.state)
        assertEquals(ConnectionPresentation.ADAPTIVE_HELD.title, adaptiveTile.subtitle)
        assertTrue(adaptiveHeld.state.canStopFromTile())

        // STARTING and STOPPING lifecycle.
        val starting = base.copy(state = VpnConnectionState.STARTING, socksPort = 0)
        assertFalse(starting.isTrafficBlocked())
        assertEquals(QuickSettingsPresentation(Tile.STATE_ACTIVE, ConnectionPresentation.STARTING.title), starting.quickSettingsAt(1_001L))
        assertTrue(starting.state.canStopFromTile())

        val stopping = base.copy(state = VpnConnectionState.STOPPING, socksPort = 0)
        assertFalse(stopping.isTrafficBlocked())
        assertEquals(QuickSettingsPresentation(Tile.STATE_INACTIVE, ConnectionPresentation.STOPPING.title), stopping.quickSettingsAt(1_001L))
        assertFalse(stopping.state.canStopFromTile())
    }

    @Test
    fun unknownEnumSetsRequiresRefreshWithoutDeclaringSuccessOrInfiniteLoop() {
        val parsed = VpnIpc.parseSnapshotFields(
            VpnIpc.RawVpnSnapshotFields(
                stateName = VpnConnectionState.RUNNING.name,
                socksPort = 10808,
                healthName = ConnectionHealth.HEALTHY.name,
                servicePid = 100,
                operationId = 7L,
                updatedAtMs = 5_000L,
                adaptiveActive = true,
                adaptivePhaseName = "FUTURE_PHASE_V9",
                adaptiveStrategyName = StrategyId.BASE.name,
                adaptiveReasonName = AdaptiveReason.NONE.name,
                trafficHeld = true,
            ),
        )
        assertNotNull(parsed)
        parsed!!
        assertTrue(parsed.requiresRefresh)
        assertEquals(AdaptivePhase.OFF, parsed.snapshot.adaptivePhase)
        assertEquals(StrategyId.BASE, parsed.snapshot.strategy)
        assertFalse(parsed.snapshot.adaptiveActive)
        assertFalse(parsed.snapshot.trafficHeld)
        // Must NOT declare healthy success on unknown critical enum (spec 9.2).
        assertEquals(ConnectionHealth.CHECKING, parsed.snapshot.health)
        assertEquals(ConnectionPresentation.CHECKING, parsed.snapshot.labelAt(5_001L))

        val consumer = VpnStateConsumer()
        val first = consumer.onBroadcast(parsed)
        assertTrue(first.changed)
        assertTrue(first.shouldRequestSync)

        // Repeated reply with the same unknown enum for same (pid, op) must NOT trigger another sync.
        val second = consumer.onBroadcast(parsed.copy(snapshot = parsed.snapshot.copy(updatedAtMs = 5_050L)))
        assertTrue(second.changed)
        assertFalse(second.shouldRequestSync)

        // New PID resets the unknown-enum refresh guard.
        val newPid = parsed.copy(snapshot = parsed.snapshot.copy(servicePid = 200, operationId = 1L, updatedAtMs = 5_100L))
        val third = consumer.onBroadcast(newPid)
        assertTrue(third.changed)
        assertTrue(third.shouldRequestSync)

        // Valid snapshot clears the guard.
        val valid = VpnIpc.ParsedVpnSnapshot(
            snapshot = newPid.snapshot.copy(health = ConnectionHealth.HEALTHY, updatedAtMs = 5_200L),
            requiresRefresh = false,
        )
        val fourth = consumer.onBroadcast(valid)
        assertTrue(fourth.changed)
        assertFalse(fourth.shouldRequestSync)
    }

    @Test
    fun staleBroadcastAndLateDiskReconcileNeverRestoreGreenTile() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val reconcileEntered = CountDownLatch(1)
            val releaseReconcile = CountDownLatch(1)
            val reconcileThread = AtomicReference<String>()
            val rendered = mutableListOf<QuickSettingsPresentation>()
            val syncRequests = AtomicInteger(0)
            val gate = VpnCommandGate { 100L }

            val staleGreen = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 10808,
                health = ConnectionHealth.HEALTHY,
                servicePid = 10,
                operationId = 3L,
                updatedAtMs = 1_000L,
            )
            val freshBlocked = staleGreen.copy(
                socksPort = 0,
                health = ConnectionHealth.LOCAL_ERROR,
                operationId = 4L,
                updatedAtMs = 2_000L,
            )

            val controller = NullSpaceTileController(
                scope = scope,
                ioDispatcher = ioDispatcher,
                reconcile = {
                    reconcileThread.set(Thread.currentThread().name)
                    reconcileEntered.countDown()
                    releaseReconcile.await(5, TimeUnit.SECONDS)
                    staleGreen
                },
                readStartProfileId = { Result.success("p1") },
                needsVpnPrepare = { false },
                captureStartStamp = { gate.captureStartStamp() },
                isStartStampCurrent = { gate.isStampCurrentInMemory(it) },
                startVpnIfCurrent = { _, _, _ -> VpnStartDispatchResult.Dispatched(1L) },
                stopVpn = {},
                requestStateSync = { syncRequests.incrementAndGet() },
                openMainActivity = {},
                renderTile = { synchronized(rendered) { rendered.add(it) } },
                nowMs = { 2_010L },
            )

            runOn(mainDispatcher) { controller.onStartListening() }
            assertTrue("reconcile must run on IO thread", reconcileEntered.await(5, TimeUnit.SECONDS))
            assertTrue(reconcileThread.get().startsWith("tile-io"))
            assertEquals(1, syncRequests.get())

            // While reconcile is still reading stale green from disk, a fresh BLOCKED broadcast arrives.
            runOn(mainDispatcher) {
                controller.onStateChangedBroadcast(VpnIpc.ParsedVpnSnapshot(freshBlocked, requiresRefresh = false))
            }
            // Now let stale disk reconcile finish.
            releaseReconcile.countDown()
            delay(100L)

            // Also deliver a late stale broadcast with older updatedAtMs.
            runOn(mainDispatcher) {
                controller.onStateChangedBroadcast(VpnIpc.ParsedVpnSnapshot(staleGreen, requiresRefresh = false))
            }
            delay(50L)

            synchronized(rendered) {
                assertEquals(1, rendered.size)
                assertEquals(Tile.STATE_INACTIVE, rendered.last().state)
                assertEquals(ConnectionPresentation.BLOCKED.title, rendered.last().subtitle)
            }
        } finally {
            scope.cancel()
            mainDispatcher.close()
            ioDispatcher.close()
        }
    }

    @Test
    fun manualStopWorksFromBothHeldModesAndBlocksLateRunningBroadcast() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val stopCalls = AtomicInteger(0)
            val stopThread = AtomicReference<String>()
            val stopDone = CountDownLatch(2)
            val rendered = mutableListOf<QuickSettingsPresentation>()
            val gate = VpnCommandGate { 100L }

            val controller = NullSpaceTileController(
                scope = scope,
                ioDispatcher = ioDispatcher,
                reconcile = { VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 500L) },
                readStartProfileId = { Result.success("p1") },
                needsVpnPrepare = { false },
                captureStartStamp = { gate.captureStartStamp() },
                isStartStampCurrent = { gate.isStampCurrentInMemory(it) },
                startVpnIfCurrent = { _, _, _ -> VpnStartDispatchResult.Dispatched(1L) },
                stopVpn = {
                    stopThread.set(Thread.currentThread().name)
                    stopCalls.incrementAndGet()
                    stopDone.countDown()
                },
                requestStateSync = {},
                openMainActivity = {},
                renderTile = { synchronized(rendered) { rendered.add(it) } },
                nowMs = { 5_010L },
            )

            val legacyHeld = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 0,
                trafficHeld = false,
                servicePid = 11,
                operationId = 5L,
                updatedAtMs = 5_000L,
            )
            runOn(mainDispatcher) {
                controller.onStartListening()
                controller.onStateChangedBroadcast(VpnIpc.ParsedVpnSnapshot(legacyHeld, requiresRefresh = false))
                controller.onClick()
            }
            // Late broadcast from same (pid=11, op=5) with healthy port must NOT restore green tile after manual STOP.
            runOn(mainDispatcher) {
                controller.onStateChangedBroadcast(
                    VpnIpc.ParsedVpnSnapshot(
                        legacyHeld.copy(socksPort = 10808, health = ConnectionHealth.HEALTHY, updatedAtMs = 5_005L),
                        requiresRefresh = false,
                    ),
                )
            }
            synchronized(rendered) {
                assertEquals(Tile.STATE_INACTIVE, rendered.last().state)
                assertEquals(ConnectionPresentation.STOPPING.title, rendered.last().subtitle)
            }

            // New PID with adaptive held mode arrives and can also be stopped.
            val adaptiveHeld = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                socksPort = 0,
                trafficHeld = true,
                adaptiveActive = true,
                adaptivePhase = AdaptivePhase.HELD,
                servicePid = 22,
                operationId = 1L,
                updatedAtMs = 5_020L,
            )
            runOn(mainDispatcher) {
                controller.onStateChangedBroadcast(VpnIpc.ParsedVpnSnapshot(adaptiveHeld, requiresRefresh = false))
                controller.onClick()
            }
            assertTrue(stopDone.await(5, TimeUnit.SECONDS))
            assertEquals(2, stopCalls.get())
            assertTrue(stopThread.get().startsWith("tile-io"))
            synchronized(rendered) {
                assertEquals(Tile.STATE_INACTIVE, rendered.last().state)
                assertEquals(ConnectionPresentation.STOPPING.title, rendered.last().subtitle)
            }
        } finally {
            scope.cancel()
            mainDispatcher.close()
            ioDispatcher.close()
        }
    }

    @Test
    fun slowLibrarySurvivesStopListeningAndExternalStopCancelsLateStart() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "tile-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            // Scenario 1: Accepted click survives onStopListening while library read is slow, and does not touch UI after stopListening.
            val readEntered = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val dispatched = CountDownLatch(1)
            val readThread = AtomicReference<String>()
            val renderedAfterStopListening = AtomicInteger(0)
            var isListening = true
            var clock = 100L
            val gate1 = VpnCommandGate { ++clock }

            val controller1 = NullSpaceTileController(
                scope = scope,
                ioDispatcher = ioDispatcher,
                reconcile = { VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 100L) },
                readStartProfileId = {
                    readThread.set(Thread.currentThread().name)
                    readEntered.countDown()
                    releaseRead.await(5, TimeUnit.SECONDS)
                    Result.success("p1")
                },
                needsVpnPrepare = { false },
                captureStartStamp = { gate1.captureStartStamp() },
                isStartStampCurrent = { gate1.isStampCurrentInMemory(it) },
                startVpnIfCurrent = { profileId, stamp, canCommit ->
                    gate1.dispatchStart(
                        stamp = stamp,
                        canCommit = canCommit,
                        readCommand = { null },
                        writeCommand = {},
                        deleteCommand = {},
                        sendStart = { dispatched.countDown() },
                    )
                },
                stopVpn = {},
                requestStateSync = {},
                openMainActivity = {},
                renderTile = { if (!isListening) renderedAfterStopListening.incrementAndGet() },
                nowMs = { 200L },
            )

            runOn(mainDispatcher) {
                controller1.onStartListening()
                controller1.onStateChangedBroadcast(
                    VpnIpc.ParsedVpnSnapshot(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 150L), false),
                )
                controller1.onClick()
            }
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))
            assertTrue(readThread.get().startsWith("tile-io"))
            runOn(mainDispatcher) {
                isListening = false
                controller1.onStopListening()
            }
            releaseRead.countDown()
            assertTrue("Accepted click must complete after onStopListening", dispatched.await(5, TimeUnit.SECONDS))
            delay(50L)
            assertEquals("Tile must not render after onStopListening", 0, renderedAfterStopListening.get())

            // Scenario 2: External STOP during slow library read prevents late START.
            val readEntered2 = CountDownLatch(1)
            val releaseRead2 = CountDownLatch(1)
            val startSent2 = AtomicInteger(0)
            var clock2 = 100L
            val gate2 = VpnCommandGate { ++clock2 }

            val controller2 = NullSpaceTileController(
                scope = scope,
                ioDispatcher = ioDispatcher,
                reconcile = { VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 100L) },
                readStartProfileId = {
                    readEntered2.countDown()
                    releaseRead2.await(5, TimeUnit.SECONDS)
                    Result.success("p1")
                },
                needsVpnPrepare = { false },
                captureStartStamp = { gate2.captureStartStamp() },
                isStartStampCurrent = { gate2.isStampCurrentInMemory(it) },
                startVpnIfCurrent = { _, stamp, canCommit ->
                    gate2.dispatchStart(
                        stamp = stamp,
                        canCommit = canCommit,
                        readCommand = { null },
                        writeCommand = {},
                        deleteCommand = {},
                        sendStart = { startSent2.incrementAndGet() },
                    )
                },
                stopVpn = {},
                requestStateSync = {},
                openMainActivity = {},
                renderTile = {},
                nowMs = { 200L },
            )

            runOn(mainDispatcher) {
                controller2.onStartListening()
                controller2.onStateChangedBroadcast(
                    VpnIpc.ParsedVpnSnapshot(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 150L), false),
                )
                controller2.onClick()
            }
            assertTrue(readEntered2.await(5, TimeUnit.SECONDS))
            gate2.recordStop(writeCommand = {}, dispatch = {})
            runOn(mainDispatcher) { controller2.onExternalStop() }
            releaseRead2.countDown()
            delay(100L)
            assertEquals("Late START must not be sent after newer STOP", 0, startSent2.get())
        } finally {
            scope.cancel()
            mainDispatcher.close()
            ioDispatcher.close()
        }
    }

    @Test
    fun manifestDeclaresSingleQuickSettingsTileComponent() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        val xml = manifestFile.readText()
        val qsActionCount = Regex("""android\.service\.quicksettings\.action\.QS_TILE""").findAll(xml).count()
        assertEquals("Manifest must expose exactly one visible QS tile", 1, qsActionCount)
        assertTrue(xml.contains("""android:name=".vpn.NullSpaceTileService""""))
        assertTrue(xml.contains("""android:permission="android.permission.BIND_QUICK_SETTINGS_TILE""""))
        assertFalse(xml.contains("""android:name=".vpn.MirageTileService""""))
    }

    private suspend fun runOn(dispatcher: CoroutineDispatcher, block: () -> Unit) {
        val done = CompletableDeferred<Unit>()
        kotlinx.coroutines.withContext(dispatcher) {
            block()
            done.complete(Unit)
        }
        withTimeout(5_000L) { done.await() }
    }
}
