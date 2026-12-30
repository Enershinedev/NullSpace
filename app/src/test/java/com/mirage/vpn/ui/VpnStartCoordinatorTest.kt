package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.parser.SubscriptionRoute
import com.mirage.vpn.vpn.BootCompletedReceiver
import com.mirage.vpn.vpn.NullSpaceTileController
import com.mirage.vpn.vpn.ServiceCommandAdmission
import com.mirage.vpn.vpn.ServiceStartTargetCheck
import com.mirage.vpn.vpn.TunOwner
import com.mirage.vpn.vpn.TunPolicy
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
        var currentResetGeneration: Long? = null
        var beforeDispatchHook: (() -> Unit)? = null
        var sendStartHook: ((String, Long) -> Unit)? = null

        val startedProfiles = mutableListOf<String>()
        val startedCommandIds = mutableListOf<Long>()
        val stoppedCommandIds = mutableListOf<Long>()
        val messages = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, Throwable>>()
        var failPrompt = false
        var failPrepare = false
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
            needsVpnPrepare = { if (failPrepare) throw SecurityException("private") else needsVpnPrepare },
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
            currentResetGeneration = { currentResetGeneration },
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

    @Test fun bootCannotDispatchWhenSystemPermissionQueryFails() {
        val stages = mutableListOf<String>()
        val p = VpnProfile("A", "A", ProfileProtocol.VLESS, "a.example.org", 443, "", "{}")
        BootCompletedReceiver.handleBoot(
            readLibrary = { Triple(emptyList(), listOf(p), AppSettings(autoConnectOnBoot = true, selectedProfileId = p.id)) },
            hasVpnPermission = { throw SecurityException("private") },
            dispatchStart = { error("must not dispatch without confirmed permission") },
            logInfo = { _, _ -> },
            logWarn = { _, _ -> },
            logError = { _, params -> stages += params["stage"].toString() },
        )
        assertEquals(listOf("BOOT_PERMISSION"), stages)
    }

    @Test fun permissionQueryFailureReleasesStartAndAllowsRetry() {
        val h = Harness(initialState = VpnConnectionState.STOPPED)
        try {
            h.failPrepare = true
            h.coordinator.start("A")
            h.drainAll()
            assertTrue(h.startedProfiles.isEmpty())
            assertTrue(h.messages.single().contains("разрешение VPN"))
            h.failPrepare = false
            h.coordinator.start("B")
            h.drainAll()
            assertEquals(listOf("B"), h.startedProfiles)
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

    @Test
    fun manualSwitchBlockedInTunPolicyExcludeNotificationAndMissingLastUidVariants() {
        // 1. EXCLUDE UID check blocked on barrier -> external STOP keeps priority, no late start.
        run {
            val h = Harness(initialState = VpnConnectionState.RUNNING)
            try {
                val excludeUidGate = CompletableDeferred<Result<Unit>>()
                h.tunPolicyGate = excludeUidGate

                h.coordinator.start("profile-B")
                h.drainAll()

                val stopId = h.externalStop()
                h.drainAll()

                val excludeSettings = AppSettings(
                    splitTunnelEnabled = true,
                    splitTunnelMode = SplitTunnelMode.EXCLUDE,
                    excludedApps = setOf("com.bank.app"),
                )
                excludeUidGate.complete(runCatching {
                    TunPolicy.resolve(excludeSettings, ownUid = 42) { pkg -> if (pkg == "com.bank.app") 501 else null }
                    Unit
                })
                h.drainAll()

                assertEquals(emptyList<String>(), h.startedProfiles)
                assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
            } finally {
                h.close()
            }
        }

        // 2. Notification permission pending after EXCLUDE TunPolicy -> STOP cancels late grant;
        //    missing last allowed UID in INCLUDE fails before requesting notification permission.
        run {
            val h = Harness(initialState = VpnConnectionState.RUNNING, hasNotificationPermission = false)
            try {
                val missingUidGate = CompletableDeferred<Result<Unit>>()
                h.tunPolicyGate = missingUidGate
                h.coordinator.start("profile-B")
                h.drainAll()

                val includeEmpty = AppSettings(
                    splitTunnelEnabled = true,
                    splitTunnelMode = SplitTunnelMode.INCLUDE,
                    allowedApps = setOf("com.removed.app"),
                )
                missingUidGate.complete(runCatching {
                    TunPolicy.resolve(includeEmpty, ownUid = 42) { null }
                    Unit
                })
                h.drainAll()

                assertEquals(0, h.notificationPromptCount)
                assertEquals(emptyList<String>(), h.startedProfiles)
                assertEquals(listOf(TunPolicy.EMPTY_INCLUDE_ERROR), h.messages)

                // Now EXCLUDE passes TunPolicy and reaches notification dialog; STOP arrives before answer.
                h.tunPolicyGate = null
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

        // 3. Last allowed UID disappears during blocked TunPolicy check AND STOP arrives ->
        //    STOP priority wins without surfacing stale error or lifting trafficHeld direct-refresh block.
        run {
            val h = Harness(initialState = VpnConnectionState.RUNNING)
            try {
                val heldSnapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = "profile-A",
                    servicePid = 77,
                    operationId = 3L,
                    socksPort = 0,
                    trafficHeld = true,
                )
                assertTrue(
                    runCatching {
                        SubscriptionRoute().fetch(heldSnapshot, 77, null, false, { error("direct") }, { error("tunnel") })
                    }.exceptionOrNull() is IllegalStateException,
                )

                val includeGate = CompletableDeferred<Result<Unit>>()
                h.tunPolicyGate = includeGate
                h.coordinator.start("profile-B")
                h.drainAll()

                val stopId = h.externalStop()
                h.drainAll()

                includeGate.complete(Result.failure(IllegalArgumentException(TunPolicy.EMPTY_INCLUDE_ERROR)))
                h.drainAll()

                assertEquals(emptyList<String>(), h.startedProfiles)
                assertTrue("Superseded INCLUDE failure must not emit stale message after STOP", h.messages.isEmpty())
                assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun delayedOffToOnSaveReconnectAndUidCheckRacesWithStopWriteErrorRestoreGenerationAndNewStart() {
        fun sampleProfile(id: String): VpnProfile = VpnProfile(
            id = id,
            name = "Server $id",
            protocol = ProfileProtocol.VLESS,
            address = "$id.example.net",
            port = 443,
            rawUri = "vless://11111111-1111-1111-1111-111111111111@$id.example.net:443#$id",
            configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"$id.example.net","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}""",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
            dedupKey = id,
        )

        class EndToEndHarness(initialSettings: AppSettings) {
            val tempDir: File = Files.createTempDirectory("vpn-e2e-races").toFile()
            val commandFile = File(tempDir, "vpn.command")
            val mainDispatcher = ManualDispatcher()
            val ioDispatcher = ManualDispatcher()
            val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val writes = Mutex()
            val settingsEdits = SettingsEdits().apply { confirm(initialSettings) }
            var diskSettings: AppSettings = initialSettings
            var diskStamp: String = "stamp-0"
            var stampSeq = 0
            var clockNs = 10_000L
            val gate = VpnCommandGate { clockNs.also { clockNs += 10L } }
            val commands = TunnelCommands(scope)
            val stateMutex = Mutex()
            val tunOwner = TunOwner<java.io.Closeable>()
            var establishCount = 0
            val publishedDigests = mutableListOf<String?>()
            var snapshot = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = "A",
                servicePid = 99,
                operationId = 1L,
                commandId = 1L,
                socksPort = 10808,
                appliedConfigDigest = initialSettings.appliedTunnelConfigDigest(emptyMap()),
            )
            var activeTunnel = true
            val profiles = listOf(sampleProfile("A"), sampleProfile("B"), sampleProfile("C"))
            var uids: Map<String, Int> = mapOf("com.bank.app" to 5001, "com.restored.app" to 5002)
            var uidCheckHook: (suspend (AppSettings) -> Result<Unit>)? = null
            val startedInService = mutableListOf<String>()
            var stopRuns = 0

            val manualPersister = ManualSelectionPersister(
                writes = writes,
                settingsEdits = settingsEdits,
                ioDispatcher = ioDispatcher,
                persistOnIo = { profileId, canCommit, onCommitted ->
                    if (!canCommit()) return@ManualSelectionPersister ManualSelectOutcome.Cancelled
                    val updated = diskSettings.copy(selectedProfileId = profileId)
                    diskSettings = updated
                    diskStamp = "stamp-${++stampSeq}"
                    onCommitted(updated)
                    ManualSelectOutcome.Committed(updated)
                },
            )

            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = ioDispatcher,
                myPid = { 99 },
                currentSnapshot = { snapshot },
                hasActiveTunnel = { activeTunnel },
                readLatestCommand = {
                    Result.success(VpnIpc.parseCommandRecord(commandFile.takeIf { it.exists() }?.readText()))
                },
                verifyTarget = { reqId, reqDigest ->
                    ServiceStartTargetCheck.verifyForAdmission(
                        profiles = profiles,
                        settings = diskSettings,
                        requestedProfileId = reqId,
                        expectedConfigDigest = reqDigest,
                        libraryStamp = diskStamp,
                        resolveTunPolicy = { s -> TunPolicy.resolve(s, ownUid = 42) { uids[it] } },
                    )
                },
                reverifyBeforePromote = { _, _, initial ->
                    ServiceStartTargetCheck.reverifyTunPolicy(checkNotNull(initial)) { s ->
                        TunPolicy.resolve(s, ownUid = 42) { uids[it] }
                    }
                },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { opId, req ->
                    val target = checkNotNull(req.verifiedTarget)
                    tunOwner.acquire(target.tunPolicy, { true }) {
                        establishCount++
                        java.io.Closeable { }
                    }
                    startedInService += target.profile.id
                    activeTunnel = true
                    val digest = target.tunPolicy.appliedTunnelConfigDigest(target.settings.hy2ViaXray)
                    snapshot = VpnStatusSnapshot(
                        state = VpnConnectionState.RUNNING,
                        profileId = target.profile.id,
                        servicePid = 99,
                        operationId = opId,
                        commandId = req.acceptedCommandId ?: 0L,
                        socksPort = 10808,
                        appliedConfigDigest = digest,
                    )
                    publishedDigests += digest
                },
                onStopAccepted = {},
                runStop = { opId, _, _ ->
                    stateMutex.withLock {
                        if (!commands.isCurrent(opId)) return@withLock
                        stopRuns++
                        activeTunnel = false
                        tunOwner.close()
                        snapshot = VpnStatusSnapshot(state = VpnConnectionState.STOPPED, servicePid = 99, operationId = opId)
                    }
                },
                withTunnelLock = { block -> stateMutex.withLock { block() } },
            )

            var startIdSeq = 1
            val coordinator = VpnStartCoordinator(
                scope = scope,
                ioDispatcher = ioDispatcher,
                captureStopStamp = gate::captureStartStamp,
                isStopStampCurrent = gate::isStampCurrentInMemory,
                subscribeStop = gate::addStopListener,
                currentVpnState = { snapshot.state },
                cancelAutoSelection = {},
                currentAutomaticStart = { null },
                finishAutomaticStart = { false },
                awaitSaved = { writes.withLock { !settingsEdits.saveFailed } },
                validateTunPolicy = {
                    val s = settingsEdits.value
                    uidCheckHook?.invoke(s) ?: withContext(ioDispatcher) {
                        runCatching { TunPolicy.resolve(s, ownUid = 42) { uids[it] }; Unit }
                    }
                },
                hasNotificationPermission = { true },
                needsVpnPrepare = { false },
                launchNotificationPermission = {},
                launchVpnPermission = {},
                dispatchStart = { profileId, stamp, expectedDigest, canCommit ->
                    gate.dispatchStart(
                        stamp = stamp,
                        canCommit = canCommit,
                        readCommand = { commandFile.takeIf { it.exists() }?.readText() },
                        writeCommand = { commandFile.writeText(it) },
                        deleteCommand = { commandFile.delete() },
                        sendStart = { cmdId ->
                            admission.onStartIntent(profileId, expectedDigest, ++startIdSeq, cmdId, cmdId)
                        },
                    )
                },
                persistSelectionBeforeStart = { profileId, canCommit ->
                    manualPersister.commitForStart(profileId, canCommit) is ManualSelectOutcome.Committed
                },
                resolveProfileConfigDigest = { id ->
                    profiles.firstOrNull { it.id == id }?.connectionConfigDigest(settingsEdits.value.hy2ViaXray)
                },
                currentResetGeneration = { settingsEdits.confirmedResetGeneration },
            )

            fun saveOffToOnWithBarrier(
                saveEntered: CompletableDeferred<Unit>,
                releaseSave: CompletableDeferred<Result<Unit>>,
            ) {
                val base = settingsEdits.value
                val updated = base.copy(splitTunnelEnabled = true)
                val rev = settingsEdits.stage(updated)
                scope.launch {
                    writes.withLock {
                        settingsEdits.save(rev) {
                            withContext(ioDispatcher) {
                                saveEntered.complete(Unit)
                                releaseSave.await().getOrThrow()
                                val merged = SettingsMergePolicy.applyIntent(base, updated, diskSettings)
                                diskSettings = merged
                                diskStamp = "stamp-${++stampSeq}"
                                merged
                            }
                        }
                    }
                }
            }

            fun triggerStop(): Long = gate.recordStop(
                writeCommand = { commandFile.writeText(it) },
                dispatch = { stopId -> admission.onStopIntent(++startIdSeq, stopId) },
            )

            fun drainAll() {
                var guard = 0
                while (guard++ < 64) {
                    mainDispatcher.drain()
                    ioDispatcher.drain()
                }
            }

            fun close() {
                coordinator.close()
                commands.close()
                scope.cancel()
                tempDir.deleteRecursively()
            }
        }

        val initialOff = AppSettings(
            selectedProfileId = "A",
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.bank.app"),
            adaptiveResetGeneration = 1L,
        )

        // Scenario 1: Delay OFF -> ON save, request reconnect, then STOP during UID check.
        run {
            val h = EndToEndHarness(initialOff)
            try {
                val saveEntered = CompletableDeferred<Unit>()
                val releaseSave = CompletableDeferred<Result<Unit>>()
                val uidEntered = CompletableDeferred<Unit>()
                val releaseUid = CompletableDeferred<Unit>()
                h.uidCheckHook = { s ->
                    uidEntered.complete(Unit)
                    releaseUid.await()
                    runCatching { TunPolicy.resolve(s, ownUid = 42) { h.uids[it] } }.map { }
                }

                h.saveOffToOnWithBarrier(saveEntered, releaseSave)
                h.drainAll()
                assertTrue(saveEntered.isCompleted)

                h.coordinator.start("A")
                h.drainAll()
                assertFalse("UID check must wait for saveChange/awaitSaved", uidEntered.isCompleted)

                releaseSave.complete(Result.success(Unit))
                h.drainAll()
                assertTrue(uidEntered.isCompleted)
                assertTrue(h.settingsEdits.confirmed.splitTunnelEnabled)
                assertEquals(setOf("com.bank.app"), h.settingsEdits.confirmed.excludedApps)

                val stopId = h.triggerStop()
                h.drainAll()
                releaseUid.complete(Unit)
                h.drainAll()

                assertEquals(emptyList<String>(), h.startedInService)
                assertEquals(0, h.establishCount)
                assertTrue(h.publishedDigests.isEmpty())
                assertEquals(1, h.stopRuns)
                assertEquals(stopId, VpnIpc.stopId(h.commandFile.readText()))
                assertEquals(setOf("com.bank.app"), h.diskSettings.excludedApps)
            } finally {
                h.close()
            }
        }

        // Scenario 2: Write failure on OFF -> ON rolls back UI, preserves selection, blocks both normal & selectBeforeStart reconnect.
        run {
            val h = EndToEndHarness(initialOff)
            try {
                val saveEntered = CompletableDeferred<Unit>()
                val releaseSave = CompletableDeferred<Result<Unit>>()
                var uidChecks = 0
                h.uidCheckHook = { uidChecks++; Result.success(Unit) }

                h.saveOffToOnWithBarrier(saveEntered, releaseSave)
                h.drainAll()
                assertTrue(saveEntered.isCompleted)

                h.coordinator.start("B", selectBeforeStart = true)
                h.drainAll()

                releaseSave.complete(Result.failure(IOException("disk full")))
                h.drainAll()

                assertTrue(h.settingsEdits.saveFailed)
                assertFalse(h.settingsEdits.value.splitTunnelEnabled)
                assertEquals(setOf("com.bank.app"), h.settingsEdits.confirmed.excludedApps)
                assertEquals("A", h.diskSettings.selectedProfileId)
                assertEquals(0, uidChecks)
                assertEquals(emptyList<String>(), h.startedInService)
                assertEquals(0, h.establishCount)
                assertTrue(h.publishedDigests.isEmpty())
            } finally {
                h.close()
            }
        }

        // Scenario 3: Restore generation change during delayed OFF -> ON save AND during UID check.
        run {
            val h = EndToEndHarness(initialOff)
            try {
                // 3a: Restore advances generation 1 -> 2 while OFF -> ON save is in flight.
                val saveEntered = CompletableDeferred<Unit>()
                val releaseSave = CompletableDeferred<Result<Unit>>()
                var uidChecks = 0
                h.uidCheckHook = { uidChecks++; Result.success(Unit) }

                h.saveOffToOnWithBarrier(saveEntered, releaseSave)
                h.drainAll()
                h.coordinator.start("A")
                h.drainAll()

                val restored = AppSettings(
                    selectedProfileId = "C",
                    splitTunnelEnabled = false,
                    splitTunnelMode = SplitTunnelMode.EXCLUDE,
                    excludedApps = setOf("com.restored.app"),
                    adaptiveResetGeneration = 2L,
                )
                h.diskSettings = restored
                h.diskStamp = "stamp-restore"
                releaseSave.complete(Result.success(Unit))
                h.drainAll()

                assertEquals(restored, h.settingsEdits.confirmed)
                assertEquals(0, uidChecks)
                assertEquals(emptyList<String>(), h.startedInService)
                assertEquals(0, h.establishCount)
                assertTrue(h.publishedDigests.isEmpty())

                // 3b: Restore advances generation 2 -> 3 while UID check is blocked.
                val uidEntered = CompletableDeferred<Unit>()
                val releaseUid = CompletableDeferred<Unit>()
                h.uidCheckHook = {
                    uidEntered.complete(Unit)
                    releaseUid.await()
                    Result.success(Unit)
                }
                h.coordinator.start("C")
                h.drainAll()
                assertTrue(uidEntered.isCompleted)

                val restoredV3 = restored.copy(selectedProfileId = "B", adaptiveResetGeneration = 3L)
                h.diskSettings = restoredV3
                h.settingsEdits.confirm(restoredV3)
                h.coordinator.onLibraryUpdated()
                releaseUid.complete(Unit)
                h.drainAll()

                assertEquals(emptyList<String>(), h.startedInService)
                assertEquals(0, h.establishCount)
                assertEquals("B", h.settingsEdits.confirmed.selectedProfileId)
            } finally {
                h.close()
            }
        }

        // Scenario 4: New START(C) supersedes reconnect(B) during UID check -> single establish, fresh digest, selection C preserved.
        run {
            val h = EndToEndHarness(initialOff)
            try {
                val saveEntered = CompletableDeferred<Unit>()
                val releaseSave = CompletableDeferred<Result<Unit>>()
                val uidEnteredB = CompletableDeferred<Unit>()
                val releaseUidB = CompletableDeferred<Unit>()
                var uidCall = 0
                h.uidCheckHook = { s ->
                    uidCall++
                    if (uidCall == 1) {
                        uidEnteredB.complete(Unit)
                        releaseUidB.await()
                    }
                    runCatching { TunPolicy.resolve(s, ownUid = 42) { h.uids[it] } }.map { }
                }

                h.saveOffToOnWithBarrier(saveEntered, releaseSave)
                h.drainAll()
                h.coordinator.start("B")
                h.drainAll()

                releaseSave.complete(Result.success(Unit))
                h.drainAll()
                assertTrue(uidEnteredB.isCompleted)

                // New explicit START(C) with selectBeforeStart = true arrives while B is in UID check.
                h.coordinator.start("C", selectBeforeStart = true)
                h.drainAll()
                releaseUidB.complete(Unit)
                h.drainAll()

                val expectedFreshDigest = TunPolicy.resolve(
                    initialOff.copy(selectedProfileId = "C", splitTunnelEnabled = true),
                    ownUid = 42,
                ) { h.uids[it] }.appliedTunnelConfigDigest(hy2ViaXray = initialOff.hy2ViaXray)
                val staleOffDigest = initialOff.appliedTunnelConfigDigest(emptyMap())

                assertEquals(listOf("C"), h.startedInService)
                assertEquals("Only one establish for C, zero for superseded B", 1, h.establishCount)
                assertEquals("C", h.diskSettings.selectedProfileId)
                assertEquals("C", h.settingsEdits.confirmed.selectedProfileId)
                assertEquals(setOf("com.bank.app"), h.diskSettings.excludedApps)
                assertEquals(listOf(expectedFreshDigest), h.publishedDigests)
                assertNotEquals(staleOffDigest, h.publishedDigests.single())
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun bootCompletedAndTileOnClickBarriersPreventLateStartDoubleEstablishAndPreserveStopPriority() {
        val sampleA = VpnProfile(
            id = "A",
            name = "A",
            protocol = ProfileProtocol.VLESS,
            address = "a.example.net",
            port = 443,
            rawUri = "vless://11111111-1111-1111-1111-111111111111@a.example.net:443#A",
            configJson = "{}",
            subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
            dedupKey = "A",
        )

        // 1. BootCompletedReceiver.handleBoot: barrier in readLibrary -> STOP and newer START both supersede boot.
        run {
            var clock = 1_000L
            val gate = VpnCommandGate { clock.also { clock += 10L } }
            val cmdFile = AtomicReference<String?>(null)
            val sent = mutableListOf<Pair<String, Long>>()
            val pool = Executors.newSingleThreadExecutor { Thread(it, "boot-barrier") }
            try {
                // 1a. Newer START(B) committed while BootCompletedReceiver is blocked reading library.
                val bootStamp = gate.captureStartStamp()
                val readEntered = CountDownLatch(1)
                val releaseRead = CountDownLatch(1)
                val bootFuture = pool.submit {
                    BootCompletedReceiver.handleBoot(
                        readLibrary = {
                            readEntered.countDown()
                            check(releaseRead.await(5, TimeUnit.SECONDS))
                            Triple(emptyList(), listOf(sampleA), AppSettings(autoConnectOnBoot = true, selectedProfileId = "A"))
                        },
                        hasVpnPermission = { true },
                        dispatchStart = { profileId ->
                            gate.dispatchStart(
                                stamp = bootStamp,
                                readCommand = { cmdFile.get() },
                                writeCommand = { cmdFile.set(it) },
                                deleteCommand = { cmdFile.set(null) },
                                sendStart = { id -> sent += profileId to id },
                            )
                        },
                        logInfo = { _, _ -> },
                        logWarn = { _, _ -> },
                        logError = { _, _ -> },
                    )
                }
                assertTrue(readEntered.await(5, TimeUnit.SECONDS))

                val userStamp = gate.captureStartStamp()
                val userDispatch = gate.dispatchStart(
                    stamp = userStamp,
                    readCommand = { cmdFile.get() },
                    writeCommand = { cmdFile.set(it) },
                    deleteCommand = { cmdFile.set(null) },
                    sendStart = { id -> sent += "B" to id },
                )
                assertTrue(userDispatch is VpnStartDispatchResult.Dispatched)
                releaseRead.countDown()
                bootFuture.get(5, TimeUnit.SECONDS)

                assertEquals("Boot auto-start must not launch A over newer user START(B)", listOf("B"), sent.map { it.first })

                // 1b. Read failure in handleBoot logs BOOT_READ and never dispatches.
                val errorStages = mutableListOf<String>()
                BootCompletedReceiver.handleBoot(
                    readLibrary = { throw IOException("corrupt") },
                    hasVpnPermission = { true },
                    dispatchStart = { error("must not dispatch on read error") },
                    logInfo = { _, _ -> },
                    logWarn = { _, _ -> },
                    logError = { _, params -> errorStages += params["stage"].toString() },
                )
                assertEquals(listOf("BOOT_READ"), errorStages)
            } finally {
                pool.shutdownNow()
            }
        }

        // 2. NullSpaceTileController.onClick: barriers in readStartProfileId (newer START / STOP) and reconcile (trafficHeld -> STOP).
        run {
            val main = ManualDispatcher()
            val io = ManualDispatcher()
            val scope = CoroutineScope(SupervisorJob() + main)
            var clock = 2_000L
            val gate = VpnCommandGate { clock.also { clock += 10L } }
            val cmdFile = AtomicReference<String?>(null)
            val sentStarts = mutableListOf<String>()
            val stopCount = AtomicInteger(0)

            fun drain() {
                var guard = 0
                while (guard++ < 32) {
                    main.drain()
                    io.drain()
                }
            }

            try {
                // 2a. Tile click starts from STOPPED, pauses before IO runs readStartProfileId,
                //     meanwhile UI commits newer START("B") -> tile's stale start is superseded.
                val readStarted = AtomicInteger(0)
                val controller = NullSpaceTileController(
                    scope = scope,
                    ioDispatcher = io,
                    reconcile = { VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 100L) },
                    readStartProfileId = {
                        readStarted.incrementAndGet()
                        Result.success("A")
                    },
                    needsVpnPrepare = { false },
                    captureStartStamp = gate::captureStartStamp,
                    isStartStampCurrent = gate::isStampCurrentInMemory,
                    startVpnIfCurrent = { profileId, stamp, canCommit ->
                        gate.dispatchStart(
                            stamp = stamp,
                            canCommit = canCommit,
                            readCommand = { cmdFile.get() },
                            writeCommand = { cmdFile.set(it) },
                            deleteCommand = { cmdFile.set(null) },
                            sendStart = { sentStarts += profileId },
                        )
                    },
                    stopVpn = { stopCount.incrementAndGet() },
                    dispatchStopDetached = { stopCount.incrementAndGet() },
                    requestStateSync = {},
                    openMainActivity = {},
                    renderTile = {},
                )

                controller.onStartListening()
                controller.onStateChangedBroadcast(
                    VpnIpc.ParsedVpnSnapshot(VpnStatusSnapshot(state = VpnConnectionState.STOPPED, updatedAtMs = 150L), false),
                )
                controller.onClick()
                // Run main dispatch only; hold IO barrier before readStartProfileId runs.
                main.drain()
                assertEquals(0, readStarted.get())

                // Newer user START("B") commits via shared VpnCommandGate before tile IO executes.
                val newerStamp = gate.captureStartStamp()
                val newer = gate.dispatchStart(
                    stamp = newerStamp,
                    readCommand = { cmdFile.get() },
                    writeCommand = { cmdFile.set(it) },
                    deleteCommand = { cmdFile.set(null) },
                    sendStart = { sentStarts += "B" },
                )
                assertTrue(newer is VpnStartDispatchResult.Dispatched)

                // Release IO barrier -> tile's stale click must NOT send A.
                drain()
                assertEquals(listOf("B"), sentStarts)

                // 2b. Fresh click before reconcile finishes when disk state is RUNNING + trafficHeld ->
                //     tile dispatches STOP (never START) and SubscriptionRoute still blocks direct refresh.
                val heldSnapshot = VpnStatusSnapshot(
                    state = VpnConnectionState.RUNNING,
                    profileId = "B",
                    servicePid = 55,
                    operationId = 2L,
                    socksPort = 0,
                    trafficHeld = true,
                    updatedAtMs = 500L,
                )
                val controllerHeld = NullSpaceTileController(
                    scope = scope,
                    ioDispatcher = io,
                    reconcile = { heldSnapshot },
                    readStartProfileId = { Result.success("A") },
                    needsVpnPrepare = { false },
                    captureStartStamp = gate::captureStartStamp,
                    isStartStampCurrent = gate::isStampCurrentInMemory,
                    startVpnIfCurrent = { _, _, _ -> error("must not start from held RUNNING") },
                    stopVpn = { stopCount.incrementAndGet() },
                    dispatchStopDetached = { stopCount.incrementAndGet() },
                    requestStateSync = {},
                    openMainActivity = {},
                    renderTile = {},
                )
                controllerHeld.onStartListening()
                controllerHeld.onClick()
                drain()

                assertEquals(1, stopCount.get())
                assertTrue(
                    runCatching {
                        SubscriptionRoute().fetch(heldSnapshot, 55, null, false, { error("direct") }, { error("tunnel") })
                    }.exceptionOrNull() is IllegalStateException,
                )
                controller.onDestroy()
                controllerHeld.onDestroy()
            } finally {
                scope.cancel()
            }
        }
    }
}
