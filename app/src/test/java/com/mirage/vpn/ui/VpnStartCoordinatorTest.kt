package com.mirage.vpn.ui

import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnStartDispatchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

class VpnStartCoordinatorTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class Harness(
        initialState: VpnConnectionState = VpnConnectionState.RUNNING,
        var hasNotificationPermission: Boolean = true,
        var needsVpnPrepare: Boolean = false,
        var canShowPermissionPrompt: Boolean = true,
    ) {
        val tempDir: File = Files.createTempDirectory("vpn-start-coord").toFile()
        val commandFile = File(tempDir, "vpn.command")
        var clockNs: Long = 1_000L
        val gate = VpnCommandGate { clockNs.also { clockNs += 10L } }
        val mainDispatcher = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val automatic = AutomaticConnection()

        var vpnState: VpnConnectionState = initialState
        var awaitSavedGate: CompletableDeferred<Boolean>? = null
        var persistSelectionGate: CompletableDeferred<Boolean>? = null
        var persistedSelectionIds = mutableListOf<String>()
        var profileDigests = mutableMapOf<String, String>()
        var tunPolicyGate: CompletableDeferred<Result<Unit>>? = null
        var beforeDispatchHook: (() -> Unit)? = null
        var sendStartHook: ((String, Long) -> Unit)? = null

        val startedProfiles = mutableListOf<String>()
        val startedCommandIds = mutableListOf<Long>()
        val stoppedCommandIds = mutableListOf<Long>()
        val messages = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, Throwable>>()
        var failPrompt = false
        var notificationPromptCount = 0
        var vpnPromptCount = 0

        val coordinator = createCoordinator()

        fun createCoordinator(): VpnStartCoordinator = VpnStartCoordinator(
            scope = scope,
            ioDispatcher = ioDispatcher,
            captureStopStamp = gate::captureStartStamp,
            isStopStampCurrent = gate::isStampCurrentInMemory,
            subscribeStop = gate::addStopListener,
            currentVpnState = { vpnState },
            cancelAutoSelection = { automatic.cancel() },
            currentAutomaticStart = { automatic.claimed },
            finishAutomaticStart = { automatic.finishStart(it) },
            awaitSaved = { awaitSavedGate?.await() ?: true },
            validateTunPolicy = { tunPolicyGate?.await() ?: Result.success(Unit) },
            hasNotificationPermission = { hasNotificationPermission },
            needsVpnPrepare = { needsVpnPrepare },
            launchNotificationPermission = { notificationPromptCount++; check(!failPrompt) },
            launchVpnPermission = { vpnPromptCount++; check(!failPrompt) },
            canShowPermissionPrompt = { canShowPermissionPrompt },
            dispatchStart = { profileId, stamp, _, canCommit ->
                beforeDispatchHook?.invoke()
                gate.dispatchStart(
                    stamp = stamp,
                    canCommit = canCommit,
                    readCommand = { commandFile.takeIf { it.exists() }?.readText() },
                    writeCommand = { commandFile.writeText(it) },
                    deleteCommand = { commandFile.delete() },
                    sendStart = { cmdId ->
                        sendStartHook?.invoke(profileId, cmdId)
                        startedProfiles += profileId
                        startedCommandIds += cmdId
                    },
                )
            },
            onMessage = { messages += it },
            onDispatchFailure = { id, err -> failures += id to err },
            persistSelectionBeforeStart = { profileId, canCommit ->
                val ok = persistSelectionGate?.await() ?: true
                if (ok && canCommit()) {
                    persistedSelectionIds += profileId
                    true
                } else {
                    false
                }
            },
            resolveProfileConfigDigest = { profileId -> profileDigests[profileId] },
        )

        fun externalStop(): Long = gate.recordStop(
            writeCommand = { commandFile.writeText(it) },
            dispatch = { stoppedCommandIds += it },
        )

        fun drainAll() {
            var guard = 0
            while (guard++ < 32) {
                mainDispatcher.drain()
                ioDispatcher.drain()
            }
        }

        fun close() {
            coordinator.close()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun manualSwitchBlockedInAwaitSavedDoesNotStartAfterExternalStop() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-B")
            h.drainAll()
            assertTrue(h.startedProfiles.isEmpty())

            val stopId = h.externalStop()
            h.drainAll()

            saveGate.complete(true)
            h.drainAll()

            assertEquals("Старый START не должен отправляться после STOP", emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun manualSwitchBlockedInTunPolicyDoesNotStartAfterExternalStop() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val policyGate = CompletableDeferred<Result<Unit>>()
            h.tunPolicyGate = policyGate

            h.coordinator.start("profile-B")
            h.drainAll()

            val stopId = h.externalStop()
            h.drainAll()

            policyGate.complete(Result.success(Unit))
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun manualSwitchWaitingNotificationPermissionDoesNotStartAfterExternalStop() {
        val h = Harness(initialState = VpnConnectionState.RUNNING, hasNotificationPermission = false)
        try {
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.notificationPromptCount)

            val stopId = h.externalStop()
            h.drainAll()

            h.coordinator.onNotificationPermissionResult(granted = true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun manualSwitchWaitingVpnPermissionDoesNotStartAfterExternalStop() {
        val h = Harness(initialState = VpnConnectionState.RUNNING, needsVpnPrepare = true)
        try {
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            val stopId = h.externalStop()
            h.drainAll()

            h.coordinator.onVpnPermissionResult(granted = true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun latePermissionFromBDoesNotApproveOrClearCAndCStartsOnceAfterOwnPermission() {
        val h = Harness(initialState = VpnConnectionState.RUNNING, needsVpnPrepare = true)
        try {
            // A -> B (opens VPN permission dialog for B)
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            // STOP while B's permission dialog is open
            h.externalStop()
            h.vpnState = VpnConnectionState.STOPPED
            h.coordinator.onVpnStateChanged(VpnConnectionState.STOPPED)
            h.drainAll()

            // Conscious new start for C while B's dialog result has not returned yet
            h.coordinator.start("profile-C")
            h.drainAll()
            // Serialized: B's system dialog is still in flight, so C waits for its slot
            assertEquals(1, h.vpnPromptCount)

            // Late result for B arrives: must NOT start C and must NOT clear C; instead opens C's own dialog
            h.coordinator.onVpnPermissionResult(granted = true)
            h.drainAll()
            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(2, h.vpnPromptCount)

            // C's own permission arrives: C starts exactly once
            h.coordinator.onVpnPermissionResult(granted = true)
            h.drainAll()
            assertEquals(listOf("profile-C"), h.startedProfiles)
            assertTrue(VpnIpc.startId(h.commandFile.readText()) != null)
        } finally {
            h.close()
        }
    }

    @Test
    fun stopRightBeforeDispatchNeverOverwritesStopCommand() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            var stopId = 0L
            h.beforeDispatchHook = {
                stopId = h.externalStop()
            }
            h.coordinator.start("profile-B")
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun permissionLaunchFailureReleasesSlotForNextClick() {
        for (vpn in listOf(true, false)) {
            val h = Harness(hasNotificationPermission = vpn, needsVpnPrepare = vpn)
            try {
                h.failPrompt = true
                h.coordinator.start("A")
                h.drainAll()
                assertTrue(h.messages.single().contains("разрешения"))
                h.failPrompt = false
                h.coordinator.start("B")
                h.drainAll()
                assertEquals(2, h.notificationPromptCount + h.vpnPromptCount)
                if (vpn) h.coordinator.onVpnPermissionResult(true)
                else h.coordinator.onNotificationPermissionResult(true)
                h.drainAll()
                assertEquals(listOf("B"), h.startedProfiles)
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun crossProcessStopInCommandFileRejectsStaleStart() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-B")
            h.drainAll()

            // Simulate another process writing a newer STOP into vpn.command
            val remoteStopId = h.clockNs + 5_000L
            h.commandFile.writeText("stop:$remoteStopId")

            saveGate.complete(true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(remoteStopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun consciousStartAfterPreviousStopSucceeds() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            h.externalStop()
            h.vpnState = VpnConnectionState.STOPPED
            h.coordinator.onVpnStateChanged(VpnConnectionState.STOPPED)
            h.drainAll()

            h.coordinator.start("profile-C")
            h.drainAll()

            assertEquals(listOf("profile-C"), h.startedProfiles)
            assertEquals(h.startedCommandIds.single(), VpnIpc.startId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun twoRapidSelectionsOnlyDispatchLatest() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-B")
            h.drainAll()
            h.coordinator.start("profile-C")
            h.drainAll()

            saveGate.complete(true)
            h.drainAll()

            assertEquals(listOf("profile-C"), h.startedProfiles)
        } finally {
            h.close()
        }
    }

    @Test
    fun permissionDeniedNotifiesAndFinishesAutomaticStart() {
        val h = Harness(initialState = VpnConnectionState.STOPPED, needsVpnPrepare = true)
        try {
            val gen = h.automatic.begin(VpnConnectionState.STOPPED, stopId = 0L)
            assertTrue(h.automatic.publish(gen, "profile-A") {})
            val req = checkNotNull(h.automatic.pending)
            assertTrue(h.automatic.claim(req))

            h.coordinator.start("profile-A", req)
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            h.coordinator.onVpnPermissionResult(granted = false)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(listOf("Разрешение VPN не предоставлено"), h.messages)
            assertNull(h.automatic.claimed)
        } finally {
            h.close()
        }
    }

    @Test
    fun stoppedVpnAtStartDoesNotBlockVoluntaryAutoSelection() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            val gen = h.automatic.begin(VpnConnectionState.STOPPED, stopId = h.gate.latestStopRequest.value)
            assertTrue(h.automatic.publish(gen, "profile-fast") {})
            val req = checkNotNull(h.automatic.pending)
            assertTrue(h.automatic.claim(req))

            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-fast", req)
            h.drainAll()

            // Stale/repeated STOPPED snapshot while VPN was already off must not cancel voluntary start
            h.coordinator.onVpnStateChanged(VpnConnectionState.STOPPED)
            saveGate.complete(true)
            h.drainAll()

            assertEquals(listOf("profile-fast"), h.startedProfiles)
            assertNull(h.automatic.claimed)
        } finally {
            h.close()
        }
    }

    @Test
    fun activityRecreationIgnoresOldPermissionResult() {
        val h = Harness(initialState = VpnConnectionState.STOPPED, needsVpnPrepare = true)
        try {
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            // Recreated Activity gets a fresh coordinator with no in-flight intent
            h.coordinator.close()
            val recreated = h.createCoordinator()
            recreated.onVpnPermissionResult(granted = true)
            recreated.onNotificationPermissionResult(granted = true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            recreated.close()
        } finally {
            h.close()
        }
    }

    @Test
    fun lateDenialFromBDoesNotNotifyOrCancelC() {
        val h = Harness(initialState = VpnConnectionState.RUNNING, needsVpnPrepare = true)
        try {
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            h.externalStop()
            h.vpnState = VpnConnectionState.STOPPED
            h.coordinator.onVpnStateChanged(VpnConnectionState.STOPPED)
            h.drainAll()

            h.coordinator.start("profile-C")
            h.drainAll()
            assertEquals(1, h.vpnPromptCount)

            // Late denial for B must not show error or cancel C, and must launch C's own dialog
            h.coordinator.onVpnPermissionResult(granted = false)
            h.drainAll()
            assertEquals(emptyList<String>(), h.messages)
            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(2, h.vpnPromptCount)

            h.coordinator.onVpnPermissionResult(granted = true)
            h.drainAll()
            assertEquals(listOf("profile-C"), h.startedProfiles)
        } finally {
            h.close()
        }
    }

    @Test
    fun notificationDenialStillProceedsToVpnStart() {
        val h = Harness(
            initialState = VpnConnectionState.STOPPED,
            hasNotificationPermission = false,
            needsVpnPrepare = false,
        )
        try {
            h.coordinator.start("profile-A")
            h.drainAll()
            assertEquals(1, h.notificationPromptCount)
            assertEquals(emptyList<String>(), h.startedProfiles)

            h.coordinator.onNotificationPermissionResult(granted = false)
            h.drainAll()
            assertEquals(listOf("profile-A"), h.startedProfiles)
        } finally {
            h.close()
        }
    }

    @Test
    fun uiStopCancelsPendingStartAndBlocksDispatch() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-B")
            h.drainAll()

            // UI Stop path: clear + stopVpn
            h.coordinator.clear()
            val stopId = h.externalStop()
            h.drainAll()

            saveGate.complete(true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun tileAsyncStartSupersededByExternalStop() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            // Simulate tile capturing stamp before reading library asynchronously
            val tileStamp = h.gate.captureStartStamp()
            val stopId = h.externalStop()

            val result = h.gate.dispatchStart(
                stamp = tileStamp,
                canCommit = { h.gate.isStampCurrentInMemory(tileStamp) },
                readCommand = { h.commandFile.takeIf { it.exists() }?.readText() },
                writeCommand = { h.commandFile.writeText(it) },
                deleteCommand = { h.commandFile.delete() },
                sendStart = { h.startedProfiles += "tile-profile" },
            )

            assertEquals(VpnStartDispatchResult.Superseded, result)
            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun staleRunningStateDoesNotCancelNewConsciousStart() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate

            h.coordinator.start("profile-C")
            h.drainAll()

            // Stale RUNNING followed by STOPPED when intent started from STOPPED must not cancel C
            h.coordinator.onVpnStateChanged(VpnConnectionState.RUNNING)
            h.coordinator.onVpnStateChanged(VpnConnectionState.STOPPED)
            saveGate.complete(true)
            h.drainAll()

            assertEquals(listOf("profile-C"), h.startedProfiles)
        } finally {
            h.close()
        }
    }

    @Test
    fun lateDispatchFailureOfSupersededBDoesNotPublishOverStopOrC() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            h.sendStartHook = { profileId, _ ->
                if (profileId == "profile-B") {
                    h.externalStop()
                    throw IllegalStateException("background start blocked")
                }
            }

            h.coordinator.start("profile-B")
            h.drainAll()

            assertEquals(emptyList<String>(), h.startedProfiles)
            assertTrue("Late failure after STOP must not be published", h.failures.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun activityRotationClosesOldCoordinatorAndIgnoresStalePermissionCallbacks() {
        val h = Harness(
            initialState = VpnConnectionState.STOPPED,
            hasNotificationPermission = false,
            needsVpnPrepare = true,
        )
        try {
            h.coordinator.start("profile-B")
            h.drainAll()
            assertEquals(1, h.notificationPromptCount)

            // Simulate Activity recreation (rotation): old coordinator closes, new coordinator is created
            h.coordinator.close()
            val recreated = h.createCoordinator()
            try {
                // Late permission callbacks delivered to recreated Activity must not trigger old start
                recreated.onNotificationPermissionResult(granted = true)
                recreated.onVpnPermissionResult(granted = true)
                h.drainAll()

                assertEquals(emptyList<String>(), h.startedProfiles)
            } finally {
                recreated.close()
            }
        } finally {
            h.close()
        }
    }

    @Test
    fun bootAutoStartSupersededWhenStopArrivesDuringLibraryRead() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            // BootCompletedReceiver captures stamp before reading library
            val bootStamp = h.gate.captureStartStamp()
            val stopId = h.externalStop()

            val result = h.gate.dispatchStart(
                stamp = bootStamp,
                canCommit = { h.gate.isStampCurrentInMemory(bootStamp) },
                readCommand = { h.commandFile.takeIf { it.exists() }?.readText() },
                writeCommand = { h.commandFile.writeText(it) },
                deleteCommand = { h.commandFile.delete() },
                sendStart = { h.startedProfiles += "boot-profile" },
            )

            assertEquals(VpnStartDispatchResult.Superseded, result)
            assertEquals(emptyList<String>(), h.startedProfiles)
            assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
        } finally {
            h.close()
        }
    }

    @Test
    fun libraryUpdateWithUnchangedDigestPreservesPendingCButConfigOrHy2ChangeRevokesIt() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            val saveGate = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate
            h.profileDigests["C"] = "digest-v1"

            h.coordinator.start("C")
            h.drainAll()

            // Favorite toggle / rename / stale ACTION_LIBRARY_UPDATED keeps the same config digest -> C stays valid
            h.coordinator.onLibraryUpdated()
            saveGate.complete(true)
            h.drainAll()
            assertEquals(listOf("C"), h.startedProfiles)

            // Now real config or hy2ViaXray change changes digest -> pending B is revoked
            val saveGate2 = CompletableDeferred<Boolean>()
            h.awaitSavedGate = saveGate2
            h.profileDigests["B"] = "digest-b-v1"
            h.coordinator.start("B")
            h.drainAll()

            h.profileDigests["B"] = "digest-b-v2"
            h.coordinator.onLibraryUpdated()
            saveGate2.complete(true)
            h.drainAll()
            assertEquals(listOf("C"), h.startedProfiles)
        } finally {
            h.close()
        }
    }

    @Test
    fun manualSwitchSelectBeforeStartCancelledByStopNeverPersistsOrStartsB() {
        val h = Harness(initialState = VpnConnectionState.RUNNING)
        try {
            val persistGate = CompletableDeferred<Boolean>()
            h.persistSelectionGate = persistGate

            h.coordinator.start("B", selectBeforeStart = true)
            h.drainAll()

            h.externalStop()
            h.drainAll()

            persistGate.complete(true)
            h.drainAll()

            assertEquals(emptyList<String>(), h.persistedSelectionIds)
            assertEquals(emptyList<String>(), h.startedProfiles)
        } finally {
            h.close()
        }
    }
}
