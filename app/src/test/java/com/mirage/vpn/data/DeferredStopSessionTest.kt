package com.mirage.vpn.data

import com.mirage.vpn.ui.LibraryEdits
import com.mirage.vpn.vpn.ServiceCommandAdmission
import com.mirage.vpn.vpn.StopSessionResult
import com.mirage.vpn.vpn.TunnelCommands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DeferredStopSessionTest {
    @Test
    fun missingSnapshotCannotAcknowledgeDeferredStop() = runBlocking {
        val missing = folder.root.resolve("absent.json")
        assertEquals(VpnStatusSnapshot(), NullSpaceStorage.readVpnStateFile(missing))
        val handled = DeleteSessionStopPolicy.execute(
            targetSession = VpnSession("A", 51, 7L, 1L),
            readActiveSessionStrict = {
                runCatching { NullSpaceStorage.readVpnStateFile(missing, strict = true).activeSession() }
            },
            readProfilesStrict = { Result.success(emptyList()) },
            sendStopWithAck = { error("Cannot dispatch without session evidence") },
        )
        assertFalse(handled)
    }

    @get:Rule
    val folder = TemporaryFolder()

    private fun testProfile(id: String): VpnProfile = VpnProfile(
        id = id,
        name = "Server $id",
        protocol = ProfileProtocol.VLESS,
        address = "edge.example.net",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@edge.example.net:443#$id",
        configJson = """{"outbounds":[{"protocol":"vless","tag":"proxy"}]}""",
        subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
        dedupKey = "dedup_$id",
    )

    private fun writeSnapshot(file: File, snapshot: VpnStatusSnapshot) {
        file.writeText(LibraryJsonCodec.serializeVpnState(snapshot).toString(), Charsets.UTF_8)
    }

    @Test
    fun a08_strictReadRejectsCorruptedAndMalformedActiveSnapshots() {
        val dir = folder.newFolder("a08_strict_read")
        val snapFile = File(dir, "vpn_state.json")

        val corruptedPayloads = listOf(
            "",
            "{corrupted",
            """{"state":"UNKNOWN_STATE"}""",
            """{"state":"RUNNING"}""",
            """{"state":"RUNNING","profileId":"prof_a","servicePid":"bad","operationId":10,"commandId":20}""",
            """{"state":"RUNNING","profileId":"prof_a","servicePid":0,"operationId":10,"commandId":20}""",
            """{"state":"RUNNING","profileId":"prof_a","servicePid":100,"operationId":0,"commandId":20}""",
            """{"state":"STARTING","profileId":123,"servicePid":100,"operationId":10,"commandId":20}""",
        )

        for (payload in corruptedPayloads) {
            snapFile.writeText(payload, Charsets.UTF_8)
            try {
                NullSpaceStorage.readVpnStateFile(snapFile, strict = true)
                fail("Expected strict read failure for payload: $payload")
            } catch (_: Exception) {
                // Expected.
            }
        }

        // Valid active snapshot parses cleanly in strict mode.
        val valid = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "prof_a",
            servicePid = 100,
            operationId = 10L,
            commandId = 20L,
        )
        writeSnapshot(snapFile, valid)
        assertEquals(
            VpnSession("prof_a", 100, 10L, 20L),
            NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession(),
        )

        // Valid STOPPED snapshot parses cleanly in strict mode with null activeSession.
        writeSnapshot(snapFile, VpnStatusSnapshot(state = VpnConnectionState.STOPPED))
        assertEquals(null, NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession())
    }

    @Test
    fun a08_acceptance_corruptedSnapshotThenLostAckThenSidChangeBeforeRetry() = runBlocking {
        val filesDir = folder.newFolder("a08_files")
        val noBackupDir = folder.newFolder("a08_nobackup")
        val snapFile = File(noBackupDir, "vpn_state.json")
        val profileA = testProfile("prof_a")
        val profileB = testProfile("prof_b")
        val sessionA = VpnSession(profileId = profileA.id, servicePid = 100, operationId = 10L, commandId = 20L)
        val sessionB = VpnSession(profileId = profileB.id, servicePid = 100, operationId = 11L, commandId = 21L)

        val store = LibraryFileStore()
        store.editLibrary(filesDir, noBackupDir) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profileA, profileB), profileA.id)
        }
        // Remove initial LIBRARY_UPDATED effect so only DELETE_SESSION_STOP remains.
        LibraryEffectsReconciler(store = store, filesDir = filesDir, noBackupDir = noBackupDir).reconcile()

        // Delete active profile A while sessionA is active -> records pending stopSession = sessionA.
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            SubscriptionManager.deleteProfile(current, profileA.id)
        }
        assertEquals(1, store.readPendingEffects(filesDir, noBackupDir).size)

        // 1. Corrupt snapshot -> error must NOT clear the pending stop effect, STOP must NOT be sent.
        snapFile.writeText("{corrupted-snapshot", Charsets.UTF_8)
        val stopCalls = mutableListOf<VpnSession>()
        val report1 = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { target ->
                DeleteSessionStopPolicy.execute(
                    targetSession = target,
                    readActiveSessionStrict = { runCatching { NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession() } },
                    readProfilesStrict = { runCatching { LibraryFileStore().readProfilesUnlocked(filesDir, strict = true) } },
                    sendStopWithAck = {
                        stopCalls += it
                        StopSessionAck.ACCEPTED
                    },
                )
            },
        ).reconcile()
        assertTrue(report1.notifyFailed)
        assertEquals(1, report1.remainingEffects)
        assertTrue("STOP must not be sent on corrupted snapshot", stopCalls.isEmpty())
        assertEquals(sessionA, store.readPendingEffects(filesDir, noBackupDir).single().stopSession)

        // 2. Restore snapshot with sessionA, but lose ACK -> pending stop effect must remain.
        writeSnapshot(
            snapFile,
            VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = sessionA.profileId,
                servicePid = sessionA.servicePid,
                operationId = sessionA.operationId,
                commandId = sessionA.commandId,
            ),
        )
        val report2 = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { target ->
                DeleteSessionStopPolicy.execute(
                    targetSession = target,
                    readActiveSessionStrict = { runCatching { NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession() } },
                    readProfilesStrict = { runCatching { LibraryFileStore().readProfilesUnlocked(filesDir, strict = true) } },
                    sendStopWithAck = {
                        stopCalls += it
                        StopSessionAck.NO_ACK
                    },
                )
            },
        ).reconcile()
        assertTrue(report2.notifyFailed)
        assertEquals(1, report2.remainingEffects)
        assertEquals(listOf(sessionA), stopCalls)
        assertEquals(sessionA, store.readPendingEffects(filesDir, noBackupDir).single().stopSession)

        // 3. Change sid (sessionA -> sessionB) before retry -> new session is NOT stopped, effect is cleared.
        writeSnapshot(
            snapFile,
            VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = sessionB.profileId,
                servicePid = sessionB.servicePid,
                operationId = sessionB.operationId,
                commandId = sessionB.commandId,
            ),
        )
        val report3 = LibraryEffectsReconciler(
            store = LibraryFileStore(),
            filesDir = filesDir,
            noBackupDir = noBackupDir,
            handleDeleteStop = { target ->
                DeleteSessionStopPolicy.execute(
                    targetSession = target,
                    readActiveSessionStrict = { runCatching { NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession() } },
                    readProfilesStrict = { runCatching { LibraryFileStore().readProfilesUnlocked(filesDir, strict = true) } },
                    sendStopWithAck = {
                        stopCalls += it
                        StopSessionAck.ACCEPTED
                    },
                )
            },
        ).reconcile()
        assertTrue(report3.allSucceeded)
        assertEquals(0, report3.remainingEffects)
        // Still only the single earlier attempt for sessionA; sessionB was never stopped.
        assertEquals(listOf(sessionA), stopCalls)
        assertTrue(store.readPendingEffects(filesDir, noBackupDir).isEmpty())
    }

    @Test
    fun a08_staleSnapshotRaceWithChangedServiceSidDoesNotStopNewSessionAndClearsEffect() = runBlocking {
        val filesDir = folder.newFolder("a08_race_files")
        val noBackupDir = folder.newFolder("a08_race_nobackup")
        val snapFile = File(noBackupDir, "vpn_state.json")
        val profileA = testProfile("prof_a")
        val profileB = testProfile("prof_b")
        val pid = 777
        val sessionA = VpnSession(profileId = profileA.id, servicePid = pid, operationId = 1L, commandId = 100L)

        val store = LibraryFileStore()
        store.editLibrary(filesDir, noBackupDir) {
            LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profileA, profileB), profileA.id)
        }
        LibraryEffectsReconciler(store = store, filesDir = filesDir, noBackupDir = noBackupDir).reconcile()
        store.editLibrary(filesDir, noBackupDir, pendingStopSession = sessionA) { current ->
            SubscriptionManager.deleteProfile(current, profileA.id)
        }

        // Snapshot on disk is still stale (sessionA), while CoreVpnService already switched to sessionB (opId=2).
        writeSnapshot(
            snapFile,
            VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = sessionA.profileId,
                servicePid = sessionA.servicePid,
                operationId = sessionA.operationId,
                commandId = sessionA.commandId,
            ),
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val commands = TunnelCommands(scope)
            var liveSnapshot = VpnStatusSnapshot(
                state = VpnConnectionState.RUNNING,
                profileId = profileB.id,
                servicePid = pid,
                operationId = 2L,
                commandId = 200L,
            )
            var stopCount = 0
            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Unconfined,
                myPid = { pid },
                currentSnapshot = { liveSnapshot },
                hasActiveTunnel = { true },
                readLatestCommand = { Result.success(VpnCommandRecord(isStop = false, id = 200L)) },
                verifyTarget = { _, _ -> error("unused") },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { _ -> true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { _, _ -> },
                onStopAccepted = { _ -> },
                runStop = { _, _, _ -> stopCount++ },
            )

            val report = LibraryEffectsReconciler(
                store = LibraryFileStore(),
                filesDir = filesDir,
                noBackupDir = noBackupDir,
                handleDeleteStop = { target ->
                    DeleteSessionStopPolicy.execute(
                        targetSession = target,
                        readActiveSessionStrict = { runCatching { NullSpaceStorage.readVpnStateFile(snapFile, strict = true).activeSession() } },
                        readProfilesStrict = { runCatching { LibraryFileStore().readProfilesUnlocked(filesDir, strict = true) } },
                        sendStopWithAck = { session ->
                            val serviceResult = admission.onStopSession(
                                profileId = session.profileId,
                                servicePid = session.servicePid,
                                operationId = session.operationId,
                                commandId = session.commandId,
                            )
                            VpnIpc.decodeStopSessionAck(VpnIpc.encodeStopSessionAck(serviceResult))
                        },
                    )
                },
            ).reconcile()

            assertTrue(report.allSucceeded)
            assertEquals(0, report.remainingEffects)
            assertEquals("New session B must never be stopped", 0, stopCount)
            assertTrue(store.readPendingEffects(filesDir, noBackupDir).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun a08_serviceOnStopSessionReturnsRetryOnDiskReadErrorAndPendingStartAndAcceptedOnExactMatch() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val commands = TunnelCommands(scope)
            val pid = 4242
            var activeOp = 0L
            commands.submit(commandId = 100L) { opId -> activeOp = opId }
            assertEquals(1L, activeOp)

            var diskCommandResult: Result<VpnCommandRecord?> = Result.failure(IOException("vpn.command unreadable"))
            var stopCalls = 0
            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Unconfined,
                myPid = { pid },
                currentSnapshot = {
                    VpnStatusSnapshot(
                        state = VpnConnectionState.RUNNING,
                        profileId = "prof_a",
                        servicePid = pid,
                        operationId = activeOp,
                        commandId = 100L,
                    )
                },
                hasActiveTunnel = { true },
                readLatestCommand = { diskCommandResult },
                verifyTarget = { _, _ -> error("unused") },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { _ -> true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { _, _ -> },
                onStopAccepted = { _ -> },
                runStop = { _, _, _ -> stopCalls++ },
            )

            // 1. Disk read failure -> RETRY_READ_ERROR -> NO_ACK.
            val readErr = admission.onStopSession("prof_a", pid, activeOp, 100L)
            assertEquals(StopSessionResult.RETRY_READ_ERROR, readErr)
            assertEquals(StopSessionAck.NO_ACK, VpnIpc.decodeStopSessionAck(VpnIpc.encodeStopSessionAck(readErr)))
            assertEquals(0, stopCalls)

            // 2. Newer START on disk -> DEFERRED_PENDING_START -> NO_ACK.
            diskCommandResult = Result.success(VpnCommandRecord(isStop = false, id = 101L))
            val deferred = admission.onStopSession("prof_a", pid, activeOp, 100L)
            assertEquals(StopSessionResult.DEFERRED_PENDING_START, deferred)
            assertEquals(StopSessionAck.NO_ACK, VpnIpc.decodeStopSessionAck(VpnIpc.encodeStopSessionAck(deferred)))
            assertEquals(0, stopCalls)

            // 3. No receiver / NONE code -> NO_ACK.
            assertEquals(StopSessionAck.NO_ACK, VpnIpc.decodeStopSessionAck(VpnIpc.STOP_SESSION_ACK_NONE))

            // 4. Exact match with current commandId -> ACCEPTED -> stops exact session.
            diskCommandResult = Result.success(VpnCommandRecord(isStop = false, id = 100L))
            val accepted = admission.onStopSession("prof_a", pid, activeOp, 100L)
            assertEquals(StopSessionResult.ACCEPTED, accepted)
            assertEquals(StopSessionAck.ACCEPTED, VpnIpc.decodeStopSessionAck(VpnIpc.encodeStopSessionAck(accepted)))
            assertEquals(1, stopCalls)

            // 5. Safe repeat after STOP already advanced generation -> SESSION_MISMATCH, no second stop.
            val repeat = admission.onStopSession("prof_a", pid, activeOp, 100L)
            assertEquals(StopSessionResult.SESSION_MISMATCH, repeat)
            assertEquals(StopSessionAck.SESSION_MISMATCH, VpnIpc.decodeStopSessionAck(VpnIpc.encodeStopSessionAck(repeat)))
            assertEquals(1, stopCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun a08_libraryEditsDeleteKeepsStopSessionPendingWhenAckIsLost() = runBlocking {
        val profileA = testProfile("prof_a")
        val profileB = testProfile("prof_b")
        val sessionA = VpnSession(profileA.id, servicePid = 10, operationId = 20L, commandId = 30L)
        var state = LibraryState(listOf(SubscriptionGroup.manualGroup()), listOf(profileA, profileB), profileA.id)
        val recordedClearFlags = mutableListOf<Boolean>()

        val edits = LibraryEdits(
            write = { error("unused") },
            activeSession = { sessionA },
            stopSession = { error("unused") },
            onFailure = { fail("Unexpected failure: $it") },
            writeForDelete = { _, transform ->
                val before = state
                val after = transform(before)
                state = after
                LibraryEdit(before, after, operationId = "op-del-1")
            },
            stopSessionWithAck = { StopSessionAck.NO_ACK },
            onDeleteEffectResult = { _, clearStopSession ->
                recordedClearFlags += clearStopSession
            },
        )

        edits.delete({ SubscriptionManager.deleteProfile(it, profileA.id) }) {}
        assertEquals(listOf(false), recordedClearFlags)
    }
}
