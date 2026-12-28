package com.mirage.vpn.ui

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.AutomaticCandidate
import com.mirage.vpn.vpn.AutomaticSelectOutcome
import com.mirage.vpn.vpn.AutomaticStartVerification
import com.mirage.vpn.vpn.CandidateRejectionReason
import com.mirage.vpn.vpn.CandidateVerificationResult
import com.mirage.vpn.vpn.FailoverPingContext
import com.mirage.vpn.vpn.NetworkMeasurementBoundary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

class AutomaticSelectionPersistenceTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }
        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private class ControlledStorage(
        initialProfiles: List<VpnProfile>,
        initialSettings: AppSettings,
    ) {
        var profiles: List<VpnProfile> = initialProfiles
        var settings: AppSettings = initialSettings
        var failNextWrite: Throwable? = null
        var beforeCommitHook: (() -> Unit)? = null
        var afterCommitHook: (() -> Unit)? = null
        var writeCount: Int = 0

        fun selectManual(profileId: String): AppSettings {
            failNextWrite?.let {
                failNextWrite = null
                throw it
            }
            check(profiles.any { it.id == profileId }) { "Сервер уже удалён" }
            writeCount++
            settings = settings.copy(selectedProfileId = profileId)
            return settings
        }

        fun selectAutomatic(
            candidate: AutomaticCandidate,
            currentBoundary: NetworkMeasurementBoundary,
            canCommit: () -> Boolean,
        ): AutomaticSelectOutcome {
            if (!canCommit()) return AutomaticSelectOutcome.Cancelled
            val verified = AutomaticStartVerification.verifyForSelection(
                profiles = profiles,
                settings = settings,
                candidate = candidate,
                currentBoundary = currentBoundary,
            )
            val valid = when (verified) {
                is CandidateVerificationResult.Valid -> verified
                is CandidateVerificationResult.Rejected -> return AutomaticSelectOutcome.Rejected(verified.reason)
            }
            beforeCommitHook?.invoke()
            if (!canCommit()) return AutomaticSelectOutcome.Cancelled
            failNextWrite?.let {
                failNextWrite = null
                throw it
            }
            writeCount++
            settings = settings.copy(selectedProfileId = valid.profile.id)
            afterCommitHook?.invoke()
            return AutomaticSelectOutcome.Committed(settings, valid.profile, valid.configDigest)
        }
    }

    private class Harness(
        initialVpnState: VpnConnectionState = VpnConnectionState.RUNNING,
        initialProfiles: List<VpnProfile>,
        initialSettings: AppSettings = AppSettings(selectedProfileId = "A", hy2ViaXray = false),
        var boundary: NetworkMeasurementBoundary = NetworkMeasurementBoundary(
            FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = false, nowMs = 1_000L),
            networkToken = "net-1",
        ),
    ) {
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val writes = Mutex()
        val settingsEdits = SettingsEdits().apply { confirm(initialSettings) }
        val automatic = AutomaticConnection()
        val storage = ControlledStorage(initialProfiles, initialSettings)
        var vpnState: VpnConnectionState = initialVpnState
        @Volatile
        var stopId: Long = 0L
        val messages = mutableListOf<String>()
        val failures = mutableListOf<Throwable>()

        val persister = AutomaticSelectionPersister(
            writes = writes,
            settingsEdits = settingsEdits,
            automaticConnection = automatic,
            ioDispatcher = io,
            isStillCurrentOnMain = { gen ->
                automatic.cancelIfStopped(vpnState, stopId)
                automatic.isCurrent(gen)
            },
            isStillCurrentOnIo = { gen ->
                automatic.isCurrentThreadSafe(gen, stopId)
            },
            readCurrentBoundaryOnMain = { boundary },
            persistOnIo = { candidate, currentBoundary, canCommit ->
                storage.selectAutomatic(candidate, currentBoundary, canCommit)
            },
            onMessage = { messages += it },
            onFailure = { failures += it },
        )

        fun triggerStop() {
            stopId++
            automatic.cancelIfStopped(vpnState, stopId)
        }

        fun selectManual(profileId: String) {
            automatic.cancel()
            val rev = settingsEdits.stage(settingsEdits.value.copy(selectedProfileId = profileId))
            scope.launch {
                writes.withLock {
                    settingsEdits.save(rev) { storage.selectManual(profileId) }
                }
            }
        }

        fun drainAll() {
            var guard = 0
            while (guard++ < 32) {
                main.drain()
                io.drain()
            }
        }

        fun close() {
            scope.cancel()
        }
    }

    private fun profile(
        id: String,
        name: String = "Server $id",
        configJson: String = """{"id":"$id"}""",
        latencyMs: Long? = 40L,
        network: PingNetworkType? = PingNetworkType.WIFI,
        status: PingStatus = PingStatus.REACHABLE,
    ) = VpnProfile(
        id = id,
        name = name,
        protocol = ProfileProtocol.VLESS,
        address = "$id.example",
        port = 443,
        rawUri = "",
        configJson = configJson,
        latencyMs = latencyMs,
        pingStatus = status,
        pingMeasurement = if (latencyMs != null) PingMeasurement(950L, network) else null,
    )

    @Test
    fun partialSearchPublishesOneMessageWithActualCoverage() {
        val chosen = profile("B", latencyMs = 20L)
        val h = Harness(initialProfiles = listOf(profile("A"), chosen))
        try {
            val gen = h.automatic.begin(h.vpnState, h.stopId)
            h.scope.launch {
                val candidate = AutomaticCandidate(chosen, fromCurrentRun = true, boundary = h.boundary)
                h.persister.commitAndPublish(gen, candidate, partialCoverage = 10 to 200)
            }
            h.drainAll()
            assertEquals("B", h.automatic.pending?.profileId)
            assertTrue(h.messages.single().contains("проверено 10 из 200"))
            assertFalse(h.messages.single().contains("быстрейший"))
        } finally {
            h.close()
        }
    }

    @Test
    fun stopWhileAutoSelectionWaitsForWritesLeavesDiskUiPendingAndMessagesUnchanged() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)
        val h = Harness(initialProfiles = listOf(profileA, profileB))
        try {
            val holdWrites = CompletableDeferred<Unit>()
            h.scope.launch { h.writes.withLock { holdWrites.await() } }
            h.drainAll()

            val gen = h.automatic.begin(h.vpnState, h.stopId)
            var outcome: AutomaticSelectOutcome? = null
            h.scope.launch {
                val candidate = checkNotNull(
                    h.automatic.findFastestCandidate(
                        id = gen,
                        profiles = h.storage.profiles,
                        boundary = { h.boundary },
                        test = { error("Cached hit should not probe") },
                        apply = { _, _ -> error("Cached hit should not apply") },
                    ),
                )
                outcome = h.persister.commitAndPublish(gen, candidate)
            }
            h.drainAll()

            // STOP arrives while B is waiting for writes
            h.triggerStop()
            holdWrites.complete(Unit)
            h.drainAll()

            assertEquals(AutomaticSelectOutcome.Cancelled, outcome)
            assertEquals("A", h.storage.settings.selectedProfileId)
            assertEquals("A", h.settingsEdits.confirmed.selectedProfileId)
            assertEquals("A", h.settingsEdits.value.selectedProfileId)
            assertEquals(0, h.storage.writeCount)
            assertNull(h.automatic.pending)
            assertTrue(h.messages.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun manualSelectionCWhileBWaitsForWritesPreservesCWithoutMutatingToB() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)
        val profileC = profile("C", latencyMs = 60L)
        val h = Harness(initialProfiles = listOf(profileA, profileB, profileC))
        try {
            val holdWrites = CompletableDeferred<Unit>()
            h.scope.launch { h.writes.withLock { holdWrites.await() } }
            h.drainAll()

            val gen = h.automatic.begin(h.vpnState, h.stopId)
            h.scope.launch {
                val candidate = checkNotNull(
                    h.automatic.findFastestCandidate(
                        id = gen,
                        profiles = h.storage.profiles,
                        boundary = { h.boundary },
                        test = { error("Cached hit") },
                        apply = { _, _ -> error("Cached hit") },
                    ),
                )
                h.persister.commitAndPublish(gen, candidate)
            }
            h.drainAll()

            h.selectManual("C")
            holdWrites.complete(Unit)
            h.drainAll()

            assertEquals("C", h.storage.settings.selectedProfileId)
            assertEquals("C", h.settingsEdits.confirmed.selectedProfileId)
            assertEquals("C", h.settingsEdits.value.selectedProfileId)
            assertEquals(1, h.storage.writeCount)
            assertNull(h.automatic.pending)
            assertTrue(h.messages.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun stopAfterCommitPointDoesNotPublishStartAndDoesNotOverwriteNewerManualSelection() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)
        val profileC = profile("C", latencyMs = 60L)
        val h = Harness(initialProfiles = listOf(profileA, profileB, profileC))
        try {
            val gen = h.automatic.begin(h.vpnState, h.stopId)
            // After B commits on disk, STOP + manual C arrive before Main resumes
            h.storage.afterCommitHook = {
                h.triggerStop()
                h.selectManual("C")
            }

            h.scope.launch {
                val candidate = checkNotNull(
                    h.automatic.findFastestCandidate(
                        id = gen,
                        profiles = h.storage.profiles,
                        boundary = { h.boundary },
                        test = { error("Cached hit") },
                        apply = { _, _ -> error("Cached hit") },
                    ),
                )
                h.persister.commitAndPublish(gen, candidate)
            }
            h.drainAll()

            assertNull("Старый START запрещён после STOP", h.automatic.pending)
            assertTrue(h.messages.isEmpty())
            assertEquals("C", h.storage.settings.selectedProfileId)
            assertEquals("C", h.settingsEdits.confirmed.selectedProfileId)
            assertEquals("C", h.settingsEdits.value.selectedProfileId)
        } finally {
            h.close()
        }
    }

    @Test
    fun deletedChangedHy2OrNetworkMismatchRejectsCandidateBeforeCommit() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)

        // 1. Deleted B
        run {
            val h = Harness(initialProfiles = listOf(profileA, profileB))
            try {
                val gen = h.automatic.begin(h.vpnState, h.stopId)
                var outcome: AutomaticSelectOutcome? = null
                h.scope.launch {
                    val candidate = checkNotNull(
                        h.automatic.findFastestCandidate(
                            gen, h.storage.profiles, { h.boundary },
                            test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                        ),
                    )
                    h.storage.profiles = listOf(profileA)
                    outcome = h.persister.commitAndPublish(gen, candidate)
                }
                h.drainAll()
                assertEquals(AutomaticSelectOutcome.Rejected(CandidateRejectionReason.PROFILE_MISSING), outcome)
                assertEquals("A", h.storage.settings.selectedProfileId)
                assertNull(h.automatic.pending)
            } finally {
                h.close()
            }
        }

        // 2. New configJson with same ID
        run {
            val h = Harness(initialProfiles = listOf(profileA, profileB))
            try {
                val gen = h.automatic.begin(h.vpnState, h.stopId)
                var outcome: AutomaticSelectOutcome? = null
                h.scope.launch {
                    val candidate = checkNotNull(
                        h.automatic.findFastestCandidate(
                            gen, h.storage.profiles, { h.boundary },
                            test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                        ),
                    )
                    h.storage.profiles = listOf(profileA, profileB.copy(configJson = """{"id":"B","mutated":true}"""))
                    outcome = h.persister.commitAndPublish(gen, candidate)
                }
                h.drainAll()
                assertEquals(AutomaticSelectOutcome.Rejected(CandidateRejectionReason.CONFIG_CHANGED), outcome)
                assertEquals("A", h.storage.settings.selectedProfileId)
                assertNull(h.automatic.pending)
            } finally {
                h.close()
            }
        }

        // 3. Hy2 mode changed
        run {
            val h = Harness(initialProfiles = listOf(profileA, profileB))
            try {
                val gen = h.automatic.begin(h.vpnState, h.stopId)
                var outcome: AutomaticSelectOutcome? = null
                h.scope.launch {
                    val candidate = checkNotNull(
                        h.automatic.findFastestCandidate(
                            gen, h.storage.profiles, { h.boundary },
                            test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                        ),
                    )
                    h.storage.settings = h.storage.settings.copy(hy2ViaXray = true)
                    outcome = h.persister.commitAndPublish(gen, candidate)
                }
                h.drainAll()
                assertEquals(AutomaticSelectOutcome.Rejected(CandidateRejectionReason.HY2_MODE_CHANGED), outcome)
                assertEquals("A", h.storage.settings.selectedProfileId)
                assertNull(h.automatic.pending)
            } finally {
                h.close()
            }
        }

        // 4. Network token changed (chat 05 boundary)
        run {
            val h = Harness(initialProfiles = listOf(profileA, profileB))
            try {
                val gen = h.automatic.begin(h.vpnState, h.stopId)
                var outcome: AutomaticSelectOutcome? = null
                h.scope.launch {
                    val candidate = checkNotNull(
                        h.automatic.findFastestCandidate(
                            gen, h.storage.profiles, { h.boundary },
                            test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                        ),
                    )
                    h.boundary = h.boundary.copy(networkToken = "net-2")
                    outcome = h.persister.commitAndPublish(gen, candidate)
                }
                h.drainAll()
                assertEquals(AutomaticSelectOutcome.Rejected(CandidateRejectionReason.NETWORK_CHANGED), outcome)
                assertEquals("A", h.storage.settings.selectedProfileId)
                assertNull(h.automatic.pending)
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun renameFavoriteOrOwnPingUpdateDoesNotRejectSameProfile() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)
        val h = Harness(initialProfiles = listOf(profileA, profileB))
        try {
            val gen = h.automatic.begin(VpnConnectionState.STOPPED, h.stopId)
            h.vpnState = VpnConnectionState.STOPPED
            h.scope.launch {
                val candidate = checkNotNull(
                    h.automatic.findFastestCandidate(
                        gen, h.storage.profiles, { h.boundary },
                        test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                    ),
                )
                // Irrelevant metadata changes: rename, favorite, updated own ping
                h.storage.profiles = listOf(
                    profileA,
                    profileB.copy(
                        name = "Renamed B",
                        isFavorite = true,
                        latencyMs = 25L,
                        pingMeasurement = PingMeasurement(990L, PingNetworkType.WIFI),
                    ),
                )
                h.persister.commitAndPublish(gen, candidate)
            }
            h.drainAll()

            assertEquals("B", h.storage.settings.selectedProfileId)
            val pending = checkNotNull(h.automatic.pending)
            assertEquals("B", pending.profileId)
            assertEquals(profileB.connectionConfigDigest(hy2ViaXray = false), pending.expectedConfigDigest)
            assertEquals(1, h.messages.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun serviceVerificationRejectsSubstitutedProfileAfterClaimAndAcceptsMetadataOnlyChange() {
        val profileB = profile("B", configJson = """{"v":1}""")
        val digest = profileB.connectionConfigDigest(hy2ViaXray = false)
        val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)

        // Same config + rename/favorite -> Valid
        val renamed = profileB.copy(name = "Other Name", isFavorite = true, latencyMs = 15L)
        assertTrue(
            AutomaticStartVerification.verifyForServiceStart(
                listOf(renamed), settings, "B", digest, nowMs = 1_000L,
            ) is CandidateVerificationResult.Valid,
        )

        // REACHABLE -> INCONCLUSIVE must be rejected
        val inconclusive = profileB.copy(pingStatus = PingStatus.INCONCLUSIVE, latencyMs = null)
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE),
            AutomaticStartVerification.verifyForServiceStart(
                listOf(inconclusive), settings, "B", digest, nowMs = 1_000L,
            ),
        )

        // Replaced by another manual selection -> Rejected
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForServiceStart(
                listOf(profileB), settings.copy(selectedProfileId = "A"), "B", digest, nowMs = 1_000L,
            ),
        )

        // Freshness boundary: 30m - 1ms valid, exactly 30m stale, future timestamp stale
        val freshBoundaryMs = 950L + 30L * 60L * 1000L
        assertTrue(
            AutomaticStartVerification.verifyForServiceStart(
                listOf(profileB), settings, "B", digest, nowMs = freshBoundaryMs - 1L,
            ) is CandidateVerificationResult.Valid,
        )
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE),
            AutomaticStartVerification.verifyForServiceStart(
                listOf(profileB), settings, "B", digest, nowMs = freshBoundaryMs,
            ),
        )
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.RESULT_STALE),
            AutomaticStartVerification.verifyForServiceStart(
                listOf(profileB), settings, "B", digest, nowMs = 949L,
            ),
        )

        // Network changed in :vpn process (WIFI -> CELLULAR) without comparing raw UI revisions
        val wifiExpectation = com.mirage.vpn.vpn.AutomaticStartExpectation(
            expectedConfigDigest = digest,
            expectedNetworkType = PingNetworkType.WIFI,
            fromCurrentRun = false,
            expectedMeasuredAtMs = 950L,
            hasNetworkExpectation = true,
        )
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED),
            AutomaticStartVerification.verifyForServiceStart(
                profiles = listOf(profileB),
                settings = settings,
                profileId = "B",
                expectedConfigDigest = digest,
                expectation = wifiExpectation,
                currentNetworkType = PingNetworkType.CELLULAR,
                checkCurrentNetwork = true,
                nowMs = 1_000L,
            ),
        )

        // Substituted configJson with same ID -> Rejected
        val substituted = profileB.copy(configJson = """{"v":2}""")
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForServiceStart(listOf(substituted), settings, "B", digest, nowMs = 1_000L),
        )

        // Hy2 mode flipped -> Rejected
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForServiceStart(
                listOf(profileB), settings.copy(hy2ViaXray = true), "B", digest, nowMs = 1_000L,
            ),
        )

        // Deleted profile -> Rejected
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING),
            AutomaticStartVerification.verifyForServiceStart(emptyList(), settings, "B", digest, nowMs = 1_000L),
        )
    }

    @Test
    fun routeChangeOrExpiryWhileWaitingForPermissionBlocksStartAndClosesTracker() {
        var nowMs = 1_000L
        var active = com.mirage.vpn.core.PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        val monitor = com.mirage.vpn.core.PingRouteMonitor(readActive = { active })
        var trackerClosed = 0
        val profileB = profile("B", latencyMs = 20L, network = PingNetworkType.WIFI)
        val digest = profileB.connectionConfigDigest(hy2ViaXray = false)
        val settings = AppSettings(selectedProfileId = "B", hy2ViaXray = false)

        val automatic = AutomaticConnection()
        val gen = automatic.begin(VpnConnectionState.RUNNING, stopId = 0L)
        assertTrue(automatic.attachRouteTracker(gen, monitor, AutoCloseable { trackerClosed++ }))
        val initialBoundary = NetworkMeasurementBoundary.fromSnapshot(monitor.observe(), hy2ViaXray = false, nowMs = nowMs)
        val candidate = AutomaticCandidate(profileB, fromCurrentRun = true, boundary = initialBoundary)
        val expectation = com.mirage.vpn.vpn.AutomaticStartExpectation.fromCandidate(candidate, digest)
        assertTrue(automatic.publish(gen, "B", digest, candidate, expectation))
        val request = checkNotNull(automatic.pending)
        assertTrue(automatic.claim(request))

        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        var dispatchedStarts = 0
        val messages = mutableListOf<String>()
        val coordinator = VpnStartCoordinator(
            scope = scope,
            ioDispatcher = io,
            captureStopStamp = { com.mirage.vpn.data.VpnStartStamp(0L, 0L, 1L) },
            isStopStampCurrent = { true },
            subscribeStop = { { } },
            currentVpnState = { VpnConnectionState.RUNNING },
            cancelAutoSelection = { automatic.cancel() },
            currentAutomaticStart = { automatic.claimed },
            finishAutomaticStart = { automatic.finishStart(it) },
            awaitSaved = { true },
            validateTunPolicy = { Result.success(Unit) },
            hasNotificationPermission = { true },
            needsVpnPrepare = { true },
            launchNotificationPermission = {},
            launchVpnPermission = {},
            dispatchStart = { _, _, _, _ ->
                dispatchedStarts++
                com.mirage.vpn.data.VpnStartDispatchResult.Dispatched(10L)
            },
            onMessage = { messages.add(it) },
            verifyAutomaticCandidate = { req ->
                val obs = automatic.currentRouteObserver(req.generation)
                    ?: return@VpnStartCoordinator CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED)
                val cur = NetworkMeasurementBoundary.fromSnapshot(obs.observe(), hy2ViaXray = false, nowMs = nowMs)
                AutomaticStartVerification.verifyForSelection(listOf(profileB), settings, req.candidate!!, cur)
            },
        )

        coordinator.start("B", automatic = request)
        main.drain()
        assertEquals(0, dispatchedStarts)
        assertEquals(0, trackerClosed)

        // Пока ждём разрешение VPN, происходит A -> B -> A
        monitor.onNetworkLost("wifi-a")
        active = com.mirage.vpn.core.PingRouteMonitor.RawRouteState("wifi-b", PingNetworkType.WIFI, validated = true)
        monitor.onNetworkAvailable("wifi-b")
        monitor.onNetworkLost("wifi-b")
        active = com.mirage.vpn.core.PingRouteMonitor.RawRouteState("wifi-a", PingNetworkType.WIFI, validated = true)
        monitor.onNetworkAvailable("wifi-a")
        monitor.onCapabilitiesChanged("wifi-a", PingNetworkType.WIFI, validated = true)

        coordinator.onVpnPermissionResult(granted = true)
        main.drain()
        io.drain()
        main.drain()

        assertEquals(0, dispatchedStarts)
        assertEquals(1, trackerClosed)
        assertTrue(messages.any { it.contains("Сеть изменилась") })
        coordinator.close()
        scope.cancel()
    }

    @Test
    fun writeFailureDoesNotPublishOrCorruptConfirmedAndAllowsSubsequentSelection() {
        val profileA = profile("A", latencyMs = 90L)
        val profileB = profile("B", latencyMs = 20L)
        val h = Harness(initialProfiles = listOf(profileA, profileB))
        try {
            h.storage.failNextWrite = IOException("Disk full")
            val gen = h.automatic.begin(VpnConnectionState.STOPPED, h.stopId)
            h.vpnState = VpnConnectionState.STOPPED
            h.scope.launch {
                val candidate = checkNotNull(
                    h.automatic.findFastestCandidate(
                        gen, h.storage.profiles, { h.boundary },
                        test = { error("Cached") }, apply = { _, _ -> error("Cached") },
                    ),
                )
                h.persister.commitAndPublish(gen, candidate)
            }
            h.drainAll()

            assertEquals("A", h.storage.settings.selectedProfileId)
            assertEquals("A", h.settingsEdits.confirmed.selectedProfileId)
            assertEquals("A", h.settingsEdits.value.selectedProfileId)
            assertNull(h.automatic.pending)
            assertEquals(1, h.failures.size)

            // Subsequent manual selection succeeds cleanly
            h.selectManual("B")
            h.drainAll()
            assertEquals("B", h.storage.settings.selectedProfileId)
            assertEquals("B", h.settingsEdits.confirmed.selectedProfileId)
            assertEquals("B", h.settingsEdits.value.selectedProfileId)
        } finally {
            h.close()
        }
    }

    @Test
    fun freshProbePathSucceedsWhenVpnOffAndIgnoresLateResultOfCancelledTest() {
        val untestedA = profile("A", latencyMs = null, network = null, status = PingStatus.UNTESTED)
        val untestedB = profile("B", latencyMs = null, network = null, status = PingStatus.UNTESTED)

        // 1. Fresh probe succeeds while VPN is STOPPED
        run {
            val h = Harness(
                initialVpnState = VpnConnectionState.STOPPED,
                initialProfiles = listOf(untestedA, untestedB),
            )
            try {
                val gen = h.automatic.begin(VpnConnectionState.STOPPED, h.stopId)
                h.scope.launch {
                    val candidate = checkNotNull(
                        h.automatic.findFastestCandidate(
                            id = gen,
                            profiles = h.storage.profiles,
                            boundary = { h.boundary },
                            test = {
                                mapOf(
                                    "A" to PingProbeResult(120L, measurement = PingMeasurement(1_000L, PingNetworkType.WIFI)),
                                    "B" to PingProbeResult(35L, measurement = PingMeasurement(1_000L, PingNetworkType.WIFI)),
                                )
                            },
                            apply = { results, tested ->
                                val next = SubscriptionManager.applyPingResults(
                                    LibraryState(emptyList(), h.storage.profiles, h.storage.settings.selectedProfileId),
                                    results,
                                    tested,
                                ).profiles
                                h.storage.profiles = next
                                next
                            },
                        ),
                    )
                    assertTrue(candidate.fromCurrentRun)
                    h.persister.commitAndPublish(gen, candidate)
                }
                h.drainAll()

                assertEquals("B", h.storage.settings.selectedProfileId)
                assertNotNull(h.automatic.pending)
                assertEquals("B", h.automatic.pending?.profileId)
                assertEquals(1, h.messages.size)
            } finally {
                h.close()
            }
        }

        // 2. Late result of cancelled probe never applies or writes
        run {
            val h = Harness(
                initialVpnState = VpnConnectionState.RUNNING,
                initialProfiles = listOf(untestedA, untestedB),
            )
            try {
                val testGate = CompletableDeferred<Map<String, PingProbeResult>>()
                var applyCalled = false
                val gen = h.automatic.begin(VpnConnectionState.RUNNING, h.stopId)
                h.scope.launch {
                    val candidate = h.automatic.findFastestCandidate(
                        id = gen,
                        profiles = h.storage.profiles,
                        boundary = { h.boundary },
                        test = { testGate.await() },
                        apply = { _, _ ->
                            applyCalled = true
                            h.storage.profiles
                        },
                    )
                    if (candidate != null) {
                        h.persister.commitAndPublish(gen, candidate)
                    }
                }
                h.drainAll()

                h.triggerStop()
                testGate.complete(
                    mapOf("B" to PingProbeResult(15L, measurement = PingMeasurement(1_000L, PingNetworkType.WIFI))),
                )
                h.drainAll()

                assertFalse(applyCalled)
                assertEquals(0, h.storage.writeCount)
                assertEquals("A", h.storage.settings.selectedProfileId)
                assertNull(h.automatic.pending)
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun k01_barrierBeforeFileReplaceAbortsWriteAndLeavesDiskUnchanged() {
        val dir = java.nio.file.Files.createTempDirectory("k01-before-replace").toFile()
        try {
            val store = com.mirage.vpn.data.LibraryFileStore()
            val initial = AppSettings(selectedProfileId = "A")
            assertTrue(store.saveSettingsUnlocked(dir, dir, initial))

            var allowCommit = true
            val committed = store.saveSettingsUnlocked(
                filesDir = dir,
                noBackupDir = dir,
                settings = AppSettings(selectedProfileId = "B"),
                canCommitBeforeReplace = {
                    // Barrier right before moveAtomic: STOP arrives here
                    allowCommit = false
                    allowCommit
                },
            )
            assertFalse("Write must be aborted before atomic file replace", committed)
            assertFalse("Temporary file must be cleaned up", java.io.File(dir, "settings.json.tmp").exists())
            val onDisk = store.readSettingsUnlocked(dir, dir, strict = true)
            assertEquals("A", onDisk.selectedProfileId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun k01_cancellationAfterDiskCommitSyncsConfirmedWithoutStartingBAndFreesWrites() {
        kotlinx.coroutines.runBlocking {
            val mainDispatcher = ManualDispatcher()
            val ioDispatcher = ManualDispatcher()
            val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val writes = Mutex()
            val settingsEdits = SettingsEdits().apply { confirm(AppSettings(selectedProfileId = "A")) }
            val automatic = AutomaticConnection()
            val messages = mutableListOf<String>()
            val failures = mutableListOf<Throwable>()
            val dir = java.nio.file.Files.createTempDirectory("k01-after-commit").toFile()
            try {
                val store = com.mirage.vpn.data.LibraryFileStore()
                store.saveSettingsUnlocked(dir, dir, AppSettings(selectedProfileId = "A"))
                val profileB = profile("B", latencyMs = 20L)
                val boundary = NetworkMeasurementBoundary(FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = false, nowMs = 1_500L))
                val candidate = AutomaticCandidate(profileB, fromCurrentRun = false, boundary = boundary)

                var stopCount = 0L
                val gen = automatic.begin(VpnConnectionState.RUNNING, stopCount)
                var commitJob: kotlinx.coroutines.Job? = null
                val persister = AutomaticSelectionPersister(
                    writes = writes,
                    settingsEdits = settingsEdits,
                    automaticConnection = automatic,
                    ioDispatcher = ioDispatcher,
                    isStillCurrentOnMain = { automatic.isCurrent(it) },
                    isStillCurrentOnIo = { automatic.isCurrentThreadSafe(it, stopCount) },
                    readCurrentBoundaryOnMain = { boundary },
                    persistOnIo = { _, _, _ -> AutomaticSelectOutcome.Cancelled },
                    persistOnIoWithCommitHook = { _, _, canCommit, onCommittedOnDisk ->
                        val updated = AppSettings(selectedProfileId = "B")
                        val ok = store.saveSettingsUnlocked(dir, dir, updated, canCommitBeforeReplace = canCommit)
                        if (!ok) {
                            AutomaticSelectOutcome.Cancelled
                        } else {
                            onCommittedOnDisk(updated)
                            // Barrier AFTER moveAtomic, BEFORE resuming on Main: STOP cancels coroutine!
                            stopCount++
                            automatic.cancel()
                            commitJob?.cancel()
                            AutomaticSelectOutcome.Committed(updated, profileB, profileB.connectionConfigDigest(false))
                        }
                    },
                    onMessage = { messages += it },
                    onFailure = { failures += it },
                )

                commitJob = scope.launch {
                    persister.commitAndPublish(gen, candidate)
                }
                var guard = 0
                while (guard++ < 32) {
                    mainDispatcher.drain()
                    ioDispatcher.drain()
                }

                // Disk and confirmed UI state converge to B (since moveAtomic completed before STOP)
                assertEquals("B", store.readSettingsUnlocked(dir, dir, strict = true).selectedProfileId)
                assertEquals("B", settingsEdits.confirmed.selectedProfileId)
                // B must NOT be published/started and no late error may be shown
                assertNull(automatic.pending)
                assertTrue(messages.isEmpty())
                assertTrue(failures.isEmpty())
                // Writes queue is released
                assertTrue(writes.tryLock())
                writes.unlock()
            } finally {
                scope.cancel()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun manualSwitchSelectionHeldByWritesIsCancelledByStopWithoutTouchingDisk() {
        kotlinx.coroutines.runBlocking {
            val mainDispatcher = ManualDispatcher()
            val ioDispatcher = ManualDispatcher()
            val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val writes = Mutex()
            val settingsEdits = SettingsEdits().apply { confirm(AppSettings(selectedProfileId = "A")) }
            val dir = java.nio.file.Files.createTempDirectory("d11-manual-switch").toFile()
            val messages = mutableListOf<String>()
            val failures = mutableListOf<Throwable>()
            try {
                val store = com.mirage.vpn.data.LibraryFileStore()
                store.saveSettingsUnlocked(dir, dir, AppSettings(selectedProfileId = "A"))
                var active = true
                val persister = ManualSelectionPersister(
                    writes = writes,
                    settingsEdits = settingsEdits,
                    ioDispatcher = ioDispatcher,
                    persistOnIo = { profileId, canCommit, onCommitted ->
                        if (!canCommit()) return@ManualSelectionPersister ManualSelectOutcome.Cancelled
                        val updated = AppSettings(selectedProfileId = profileId)
                        val ok = store.saveSettingsUnlocked(dir, dir, updated, canCommitBeforeReplace = canCommit)
                        if (!ok) ManualSelectOutcome.Cancelled else {
                            onCommitted(updated)
                            ManualSelectOutcome.Committed(updated)
                        }
                    },
                    onMessage = { messages += it },
                    onFailure = { failures += it },
                )

                // Hold writes with another save
                writes.lock()
                var outcome: ManualSelectOutcome? = null
                val job = scope.launch {
                    outcome = persister.commitForStart("B") { active }
                }
                mainDispatcher.drain()

                // STOP arrives before writes is released
                active = false
                job.cancel()
                writes.unlock()
                var guard = 0
                while (guard++ < 16) {
                    mainDispatcher.drain()
                    ioDispatcher.drain()
                }

                assertEquals("A", store.readSettingsUnlocked(dir, dir, strict = true).selectedProfileId)
                assertEquals("A", settingsEdits.confirmed.selectedProfileId)
                assertNull(outcome)
                assertTrue(messages.isEmpty())
                assertTrue(failures.isEmpty())
                assertTrue(writes.tryLock())
                writes.unlock()
            } finally {
                scope.cancel()
                dir.deleteRecursively()
            }
        }
    }
}
