package com.mirage.vpn.qa

import android.service.quicksettings.Tile
import com.mirage.vpn.core.ActiveProbe
import com.mirage.vpn.core.ProbeAttemptOutcome
import com.mirage.vpn.core.ProbeDestination
import com.mirage.vpn.core.ProbeStage
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.AdaptiveHmac
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.LIVE_STATE_FRESH_MS
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.VpnCommandGate
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.data.adaptiveStatusSubtitle
import com.mirage.vpn.data.labelAt
import com.mirage.vpn.vpn.ConnectionMonitor
import com.mirage.vpn.vpn.MonitorInitialDelayGate
import com.mirage.vpn.vpn.MonitorRoundAdmission
import com.mirage.vpn.vpn.MonitorRoundMode
import com.mirage.vpn.vpn.NullSpaceTileController
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.QuickSettingsPresentation
import com.mirage.vpn.vpn.RecoveryCoordinator
import com.mirage.vpn.vpn.VpnStatePersistence
import com.mirage.vpn.vpn.VpnStateSync
import com.mirage.vpn.vpn.adaptive.AdaptiveController
import com.mirage.vpn.vpn.adaptive.AdaptiveEvent
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.AdaptiveState
import com.mirage.vpn.vpn.adaptive.PlannedWave
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.RoundEvidence
import com.mirage.vpn.vpn.adaptive.WorkerRunAdmission
import com.mirage.vpn.vpn.adaptive.evaluateWorkerRunAdmission
import com.mirage.vpn.vpn.healthWithoutRegularProbes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Build 12 regressions. Exercise subscription routing and IPC at their current boundaries. */
class QaConfirmedDefectsReproTest {

    private fun transportFailureRound(roundId: Long, startedMs: Long, finishedMs: Long): RoundEvidence {
        val err = IOException("simulated transport failure")
        val p1 = ProbeAttemptOutcome(ProbeDestination.PRIMARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, timedOut = false, cancelled = false, latencyMs = 100L)
        val p2 = ProbeAttemptOutcome(ProbeDestination.SECONDARY, ProbeVerdict.TRANSPORT, ProbeStage.CONNECT, timedOut = false, cancelled = false, latencyMs = 100L)
        return RoundEvidence(
            roundId = roundId,
            operationId = 1L,
            revision = 1L,
            primary = p1,
            secondary = p2,
            startedElapsedMs = startedMs,
            finishedElapsedMs = finishedMs,
            probe = ActiveProbe.failure(ProbeStage.CONNECT, err),
            cancelled = false,
        )
    }

    private fun sampleProfile(id: String, groupId: String = "g1"): VpnProfile = VpnProfile(
        id = id,
        name = "Profile $id",
        protocol = ProfileProtocol.VLESS,
        address = "203.0.113.10",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?encryption=none&security=tls&sni=example.com&type=tcp#$id",
        configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"203.0.113.10","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]},"streamSettings":{"network":"tcp","security":"tls","tlsSettings":{"serverName":"example.com"}}}]}""",
        subscriptionId = groupId,
    )

    /**
     * QA-01 (P1): BASE (adaptiveRecovery=true) + monitorEnabled=false in WAIT_LINK / ROUTE_UNKNOWN.
     * CoreVpnService passes `adaptiveSearchAuthorized = (mode == MonitorRoundMode.ADAPTIVE)`, which is false
     * in WAIT_LINK -> `shouldRunRegularProbes` returns false -> `publishPausedProbeHealth(true)` overwrites
     * CHECKING with UNVERIFIED ("Доступ через VPN не подтверждён"), contradicting the active adaptive subtitle.
     */
    @Test
    fun qa01_baseWithMonitorOffInWaitLinkMustKeepCheckingInsteadOfUnverified() {
        val settings = AppSettings(
            monitorEnabled = false,
            autoFailoverEnabled = false,
            adaptiveRecovery = true,
        )
        val adaptiveState = AdaptiveState(
            phase = AdaptivePhase.WAIT_LINK,
            reason = AdaptiveReason.ROUTE_UNKNOWN,
            rootProfileId = "p1",
            rootGroupId = "g1",
            activeProfileId = "p1",
        )
        var clock = 1_000L
        val recovery = RecoveryCoordinator { clock }
        recovery.update(PhysicalLink("net-wifi", "WIFI", validated = true, signature = "wlan0|192.0.2.10"))
        val ticket = recovery.take()

        val mode = MonitorRoundAdmission.planRound(
            settings = settings,
            authorized = true,
            state = adaptiveState,
            ticket = ticket,
            socksPort = 10808,
        )
        assertEquals(MonitorRoundMode.WAIT, mode)

        // Exact expression used by CoreVpnService.kt:2526-2532.
        val regular = MonitorRoundAdmission.shouldRunRegularProbes(
            settings = settings,
            initialAutoFailoverEnabled = settings.autoFailoverEnabled,
            startedAsAdaptive = true,
            adaptiveSearchAuthorized = mode == MonitorRoundMode.ADAPTIVE,
        )
        val initialSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            health = ConnectionHealth.CHECKING,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WAIT_LINK,
            adaptiveReason = AdaptiveReason.ROUTE_UNKNOWN,
            updatedAtMs = 10_000L,
        )
        val effectiveHealth = if (!regular) {
            initialSnapshot.healthWithoutRegularProbes(physicalNetworkPresent = ticket.present, failure = null)
        } else {
            initialSnapshot.health
        }
        val rendered = initialSnapshot.copy(health = effectiveHealth)

        // Expected: active adaptive session waiting for route confirmation must stay CHECKING, never UNVERIFIED.
        assertNotEquals(
            "QA-01 REPRODUCED: BASE+monitorEnabled=false in WAIT_LINK demoted CHECKING to UNVERIFIED " +
                "(subtitle='${rendered.adaptiveStatusSubtitle(2_000L)}')",
            ConnectionPresentation.UNVERIFIED,
            rendered.labelAt(10_500L),
        )
    }

    /**
     * QA-02 (P1): Clock skew between RecoveryCoordinator.scheduleConfirmation (T1 inside applyLocked)
     * and AdaptiveController.handleMainRound (T2 > T1 inside applyAdaptiveFollowUp) causes the 2nd
     * confirming failure round to start at T1+3000 < T2+3000. ConnectionMonitor confirms PATH_UNAVAILABLE,
     * but AdaptiveController rejects the confirmation and stays stuck in CONFIRM instead of entering SEARCH.
     */
    @Test
    fun qa02_clockSkewBetweenRecoveryAndAdaptiveMustNotDropSecondFailureConfirmation() {
        var now = 10_000L
        val recovery = RecoveryCoordinator { now }
        val gate = MonitorInitialDelayGate(0L)
        val monitor = ConnectionMonitor()
        val key = CandidateKey("fp1", StrategyId.BASE, EngineKind.XRAY)
        val controller = AdaptiveController(
            planWave = { _, _ ->
                PlannedWave(
                    candidates = emptyList(),
                    nextGroupIndex = 0,
                    passExhausted = false,
                    earliestUnblockAtMs = null,
                    anyEligibleInScope = false,
                )
            },
        )

        recovery.update(PhysicalLink("net-wifi", "WIFI", validated = true, signature = "wlan0|192.0.2.10"))
        var state = AdaptiveState(
            phase = AdaptivePhase.WATCH,
            rootProfileId = "p1",
            rootGroupId = "g1",
            activeProfileId = "p1",
            activeKey = key,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
        )

        // Round 1 fails with BOTH_TRANSPORT at T1 = 10_000L.
        val ticket1 = recovery.take()
        val sample1 = monitor.sample(ticket1.revision, recovery.revision, ticket1.ready, ProbeVerdict.TRANSPORT, MonitorRoundMode.ADAPTIVE, 1L)
        assertEquals(ConnectionHealth.CHECKING, sample1)
        val waitMs = recovery.scheduleConfirmation(ticket1) // schedules retryAt = T1 + 3000 = 13_000L
        assertEquals(3_000L, waitMs)

        // Simulate realistic 5 ms elapsed between applyLocked (T1) and applyAdaptiveFollowUp (T2 = T1 + 5 ms)
        // due to qualityHistory.record(...) + NullSpaceLogger.d(...) in CoreVpnService.kt:2848-2855.
        now = 10_005L
        val round1Evidence = transportFailureRound(roundId = 1L, startedMs = 9_500L, finishedMs = 10_000L)
        val tr1 = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(round1Evidence, key), nowElapsedMs = now)
        state = tr1.state
        assertEquals(AdaptivePhase.CONFIRM, state.phase)

        // RecoveryCoordinator wakes at T1 + 3000 = 13_000L (retryAt expired -> delayMs() == 0).
        now = 13_000L
        val (ticket2, wakeDelay) = gate.resolveWakeLocked(recovery, now)
        assertEquals(0L, wakeDelay)
        assertTrue(ticket2 != null)

        // Round 2 starts at 13_000L and finishes with BOTH_TRANSPORT at 13_200L.
        val round2Start = now
        now = 13_200L
        val sample2 = monitor.sample(ticket2!!.revision, recovery.revision, ticket2.ready, ProbeVerdict.TRANSPORT, MonitorRoundMode.ADAPTIVE, 1L)
        assertEquals(ConnectionHealth.PATH_UNAVAILABLE, sample2)

        val round2Evidence = transportFailureRound(roundId = 2L, startedMs = round2Start, finishedMs = now)
        val tr2 = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(round2Evidence, key), nowElapsedMs = now)

        // Expected: confirmed 2nd failure exits CONFIRM (into SEARCH or BACKOFF).
        // Actual (QA-02): stays stuck in CONFIRM because 13_000 < 13_005 (first.confirmAtElapsedMs).
        assertNotEquals(
            "QA-02 REPRODUCED: 2nd confirmed failure was dropped by 5 ms clock skew and left controller in CONFIRM",
            AdaptivePhase.CONFIRM,
            tr2.state.phase,
        )
    }

    /**
     * QA-03 (P1): In BACKOFF (e.g. NO_CANDIDATES with 300 s timer), main-monitor rounds are still admitted.
     * When the next regular round fails with BOTH_TRANSPORT, handleMainRound overwrites BACKOFF with CONFIRM
     * (clobbering the 300 s timer and flashing UI), and 3 s later the 2nd failure bypasses the 300 s backoff
     * and invokes planWave again every ~18 s.
     */
    @Test
    fun qa03_backoffMainRoundTransportFailureMustPreserveBackoffTimerAndNotReplanEarly() {
        val key = CandidateKey("fp1", StrategyId.BASE, EngineKind.XRAY)
        val planCalls = AtomicInteger(0)
        val controller = AdaptiveController(
            planWave = { _, _ ->
                planCalls.incrementAndGet()
                PlannedWave(
                    candidates = emptyList(),
                    nextGroupIndex = 0,
                    passExhausted = false,
                    earliestUnblockAtMs = null,
                    anyEligibleInScope = false,
                )
            },
        )

        var state = AdaptiveState(
            phase = AdaptivePhase.WATCH,
            rootProfileId = "p1",
            rootGroupId = "g1",
            activeProfileId = "p1",
            activeKey = key,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
        )

        // Two transport failures enter BACKOFF(NO_CANDIDATES, nextRetryAt = 300_000 ms later).
        state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(transportFailureRound(1L, 9_500L, 10_000L), key), 10_000L).state
        state = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(transportFailureRound(2L, 13_000L, 13_200L), key), 13_200L).state
        assertEquals(AdaptivePhase.BACKOFF, state.phase)
        assertEquals(AdaptiveReason.NO_CANDIDATES, state.reason)
        assertEquals(1, planCalls.get())
        val originalRetryAt = state.nextRetryAtElapsedMs
        assertEquals(13_200L + 300_000L, originalRetryAt)

        // Regular monitor tick 15 s later (well before 300 s!) fails with BOTH_TRANSPORT.
        val afterTick1 = controller.reduce(state, AdaptiveEvent.MainRoundCompleted(transportFailureRound(3L, 28_000L, 28_200L), key), 28_200L).state
        val afterTick2 = controller.reduce(afterTick1, AdaptiveEvent.MainRoundCompleted(transportFailureRound(4L, 31_200L, 31_400L), key), 31_400L).state

        // Expected: BACKOFF phase and 300 s deadline are preserved; planWave is NOT re-invoked after 18 s.
        assertEquals(
            "QA-03 REPRODUCED: BACKOFF was clobbered into ${afterTick1.phase} on first transport round",
            AdaptivePhase.BACKOFF,
            afterTick1.phase,
        )
        assertEquals(
            "QA-03 REPRODUCED: 300 s NO_CANDIDATES backoff was bypassed and planWave re-ran after 18 s",
            1,
            planCalls.get(),
        )
        assertEquals(originalRetryAt, afterTick2.nextRetryAtElapsedMs)
    }

    /**
     * QA-04 (P1): Mid-session expansion of `adaptiveOtherGroups` (with `autoFailoverEnabled=true`)
     * keeps session effective policy narrowed (`otherGroups=false`), does NOT show a reconnect banner,
     * yet causes `:adaptive0` (`evaluateWorkerRunAdmission`) to reject EVERY probe with
     * `settings_digest_mismatch` because `:vpn` hashes narrowed settings while worker hashes raw disk settings.
     */
    @Test
    fun qa04_midSessionOtherGroupsExpansionMustNotBreakWorkerAdmissionWithoutReconnectNotice() {
        val group = SubscriptionGroup(id = "g1", name = "Main", url = "")
        val p1 = sampleProfile("p1", "g1")
        val p2 = sampleProfile("p2", "g1")
        val initialSettings = AppSettings(
            adaptiveRecovery = true,
            autoFailoverEnabled = true,
            adaptiveOtherGroups = false,
            selectedProfileId = p1.id,
        )
        val activeKey = CandidateKey(AdaptiveHmac.profileFingerprint(p1), StrategyId.BASE, EngineKind.XRAY)
        val session = AdaptiveSession()
        session.startManualSession(
            rootProfileId = p1.id,
            rootGroupId = group.id,
            activeProfileId = p1.id,
            activeKey = activeKey,
            settings = initialSettings,
            linkUsable = true,
            linkValidated = true,
            linkEpoch = 1L,
            linkStableAtElapsedMs = 0L,
            nowElapsedMs = 1_000L,
        )

        // User enables `adaptiveOtherGroups = true` mid-session (an expansion under spec 5.2).
        val expandedDiskSettings = initialSettings.copy(adaptiveOtherGroups = true)
        val liveSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = p1.id,
            socksPort = 10808,
            failoverActive = true,
            adaptiveActive = true,
            adaptivePhase = AdaptivePhase.WATCH,
            appliedConfigDigest = initialSettings.appliedTunnelConfigDigest(emptyMap()),
            appliedProfileDigest = p1.connectionConfigDigest(initialSettings.hy2ViaXray),
            updatedAtMs = 5_000L,
        )
        val reconnectShown = VpnStateSync.needsVpnReconnect(
            snapshot = liveSnapshot,
            confirmedSettings = expandedDiskSettings,
            featureEnabled = true,
            profiles = listOf(p1, p2),
        )

        // Exact digest computation from AdaptiveRuntime.kt:793-794 -> CoreVpnService.kt:3314.
        val narrowed = session.policy!!.narrowWith(expandedDiskSettings)
        val effectiveSettingsSentByVpn = narrowed.toEffectiveSettings(expandedDiskSettings)
        val nonce = ProbeDigest.generateNonce()
        val request = ProbeRunRequest(
            requestId = 1L,
            profileId = p2.id,
            strategyId = StrategyId.BASE,
            expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, p2),
            settingsDigest = ProbeDigest.settingsDigest(nonce, effectiveSettingsSentByVpn),
            nonce = nonce,
            networkHandle = 100L,
            expiresElapsedMs = 10_000L,
        )

        // Exact worker admission from AdaptiveProbeService.kt:700 using raw disk settings.
        val admission = evaluateWorkerRunAdmission(
            request = request,
            subscriptions = listOf(group),
            profiles = listOf(p1, p2),
            settings = expandedDiskSettings,
            isDebugBuild = true,
        )

        assertTrue(
            "QA-04 REPRODUCED: Mid-session expansion of adaptiveOtherGroups showed needsVpnReconnect=$reconnectShown " +
                "and broke worker admission with $admission",
            admission is WorkerRunAdmission.Admitted && !admission.effectiveSettings.adaptiveOtherGroups,
        )
    }

    /**
     * QA-05 (P1/P2): VpnStatePersistence does not rewrite vpn_state.json when only updatedAtMs advances.
     * After 15 s of steady RUNNING+HEALTHY, disk reconcile always returns an aged (>15 s) snapshot.
     * If ACTION_REQUEST_STATE is dropped (CoreVpnService.verifyLiveStateAndPublish uses tryLock() and silently
     * returns when stateMutex is contended by traffic stats or probe auth), QS tile gets stuck showing
     * "Проверка соединения" even though VPN is healthy.
     */
    @Test
    fun qa05_tileMustNotStickInCheckingWhenSteadyHealthyDiskSnapshotAgesPast15sAndSyncReplyIsDropped() = runBlocking {
        val persistence = VpnStatePersistence()
        val diskSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            socksPort = 10808,
            health = ConnectionHealth.HEALTHY,
            servicePid = 42,
            operationId = 1L,
            updatedAtMs = 1_000L,
        )
        assertTrue(persistence.saveIfChangedChecked(diskSnapshot) { true })
        // 20 s later, another healthy refresh with newer updatedAtMs is NOT persisted by VpnStatePersistence.
        val refreshed = diskSnapshot.copy(updatedAtMs = 21_000L)
        assertFalse(persistence.saveIfChangedChecked(refreshed) { true })

        val mainExec = Executors.newSingleThreadExecutor { Thread(it, "qa05-main") }
        val ioExec = Executors.newSingleThreadExecutor { Thread(it, "qa05-io") }
        val mainDisp = mainExec.asCoroutineDispatcher()
        val ioDisp = ioExec.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val rendered = mutableListOf<QuickSettingsPresentation>()
            val syncRequests = AtomicInteger(0)
            val gate = VpnCommandGate { 100L }
            val now = 21_500L // > 15_000 ms after diskSnapshot.updatedAtMs (1_000L)
            val stale = CompletableDeferred<Unit>()
            val live = CompletableDeferred<Unit>()
            lateinit var controller: NullSpaceTileController
            controller = NullSpaceTileController(
                scope = scope,
                ioDispatcher = ioDisp,
                reconcile = { diskSnapshot },
                readStartProfileId = { Result.success("p1") },
                needsVpnPrepare = { false },
                captureStartStamp = gate::captureStartStamp,
                isStartStampCurrent = gate::isStampCurrentInMemory,
                startVpnIfCurrent = { _, _, _ -> VpnStartDispatchResult.Dispatched(1L) },
                stopVpn = {},
                // Lose the first broadcast, then deliver the live service reply on retry.
                requestStateSync = {
                    if (syncRequests.incrementAndGet() == 2) {
                        controller.onStateChangedBroadcast(VpnIpc.ParsedVpnSnapshot(refreshed, false))
                    }
                },
                openMainActivity = {},
                renderTile = {
                    synchronized(rendered) { rendered.add(it) }
                    if (it.subtitle == ConnectionPresentation.CHECKING.title) stale.complete(Unit)
                    if (it.subtitle == ConnectionPresentation.CONNECTED.title) live.complete(Unit)
                },
                nowMs = { now },
            )

            withContext(mainDisp) { controller.onStartListening() }
            withTimeout(5_000L) { stale.await(); live.await() }
            withContext(mainDisp) { controller.onStopListening() }
            assertEquals(2, syncRequests.get())
            val last = synchronized(rendered) { rendered.lastOrNull() }
            assertEquals(Tile.STATE_ACTIVE, last?.state)
            assertEquals(
                "QA-05 REPRODUCED: Tile stuck on '${last?.subtitle}' because disk updatedAtMs aged > ${LIVE_STATE_FRESH_MS}ms " +
                    "and dropped ACTION_REQUEST_STATE has no retry or fallback",
                ConnectionPresentation.CONNECTED.title,
                last?.subtitle,
            )
        } finally {
            scope.cancel()
            mainDisp.close()
            ioDisp.close()
        }
    }

    /**
     * QA-06 (P1, D7): Production manual native Hysteria 2 (`Hysteria2Engine.kt`) spawns bare `libhysteria2.so`
     * without `libhy2guard.so`, leaving orphaned native child processes, open SOCKS5 listeners, and unlinked
     * credential config (`cache/hy2-vpn/active.json`) if `:vpn` dies via SIGKILL / LMK.
     */
    @Test
    fun qa06_manualHysteria2EngineMustUseHy2GuardForSigkillOrphanProtection() {
        val engineFile = listOf(
            File("src/main/java/com/mirage/vpn/core/Hysteria2Engine.kt"),
            File("app/src/main/java/com/mirage/vpn/core/Hysteria2Engine.kt"),
        ).first { it.isFile }
        val source = engineFile.readText(Charsets.UTF_8)
        assertTrue(
            "QA-06 REPRODUCED: Hysteria2Engine spawns raw libhysteria2.so without libhy2guard.so / buildHy2ProbeCommand",
            source.contains("hy2GuardFile") || source.contains("buildHy2ProbeCommand") || source.contains("HY2_GUARD_LIB_NAME"),
        )
    }

    /**
     * QA-07 (P0): VPN start button silently breaks permanently after a device reboot when previous uptime
     * was larger than current uptime. `VpnIpc.commandGate` persists `SystemClock.elapsedRealtimeNanos()`
     * into `noBackupFilesDir/vpn.command` (`stop:<oldUptimeNs>`). After reboot, `elapsedRealtimeNanos()`
     * resets near 0, so `fileStopId > stamp.createdAtCommandId` and `existingStop >= allocatedId` force
     * EVERY start click (UI button, QS tile, BootCompletedReceiver) to return `Superseded` silently until
     * uptime catches up to the pre-reboot value (hours/days). Even STOP cannot overwrite the stale file.
     */
    @Test
    fun qa07_vpnStartButtonMustWorkAfterRebootWhenElapsedRealtimeResetsBelowPersistedStopId() {
        // Pre-reboot: device ran for 48 hours and user stopped VPN -> vpn.command persists "stop:<48h_ns>".
        val preRebootUptimeNs = 48L * 3600L * 1_000_000_000L
        var persistedCommand: String? = "stop:$preRebootUptimeNs"

        // Post-reboot: device uptime is 60 seconds (< 48 hours).
        var postRebootClockNs = 60L * 1_000_000_000L
        val postRebootGate = VpnCommandGate { postRebootClockNs }

        val stamp = postRebootGate.captureStartStamp()
        val sentIds = mutableListOf<Long>()
        val result = postRebootGate.dispatchStart(
            stamp = stamp,
            readCommand = { persistedCommand },
            writeCommand = { persistedCommand = it },
            deleteCommand = { persistedCommand = null },
            sendStart = { sentIds += it },
        )

        assertTrue(
            "QA-07 REPRODUCED: After reboot (uptime=60s < pre-reboot stop=48h), VPN START returned $result " +
                "with 0 service launches and persistedCommand=$persistedCommand",
            result is VpnStartDispatchResult.Dispatched && sentIds.single() > preRebootUptimeNs,
        )
    }

    /**
     * QA-08 (P0): Clean install / cleared data cannot import ANY subscription URL and shows
     * "Сетевая ошибка при загрузке подписки". `SubscriptionFetcher.fetchSmart` calls
     * `NullSpaceStorage.readVpnState(context, strict = true)`, whose `readVpnStateFile(file, strict = true)`
     * skips `if (!strict && !file.exists()) return VpnStatusSnapshot()` and throws `FileNotFoundException`
     * (an `IOException`), which `SubscriptionFetcher.safeUserMessage` maps to "Сетевая ошибка при загрузке подписки"
     * before sending a single network packet.
     */
    @Test
    fun qa08_cleanInstallWithoutVpnStateFileMustNotFailSubscriptionImportWithNetworkError() {
        val tempDir = java.nio.file.Files.createTempDirectory("qa08-clean-install").toFile()
        try {
            val missingVpnState = File(tempDir, "vpn_state.json")
            assertFalse(missingVpnState.exists())

            val snapshot = com.mirage.vpn.data.NullSpaceStorage.readSubscriptionVpnStateFile(missingVpnState)
            val result = com.mirage.vpn.parser.SubscriptionRoute().fetch(
                snapshot, null, null, false, { "direct" }, { error("unexpected tunnel") },
            )
            assertEquals("direct", result)
            assertFalse(missingVpnState.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * QA-09 (P1): Stale `start:<id>` in `vpn.command` after a failed/crashed VPN start leaves
     * `startPending = true` while VPN is STOPPED (`snapshot.commandId != lastStartId`).
     * `SubscriptionRoute.fetch` then permanently blocks direct subscription imports/refreshes with
     * "Обновление подписки отложено до восстановления VPN" even though VPN is completely STOPPED
     * and the user cannot click STOP.
     */
    @Test
    fun qa09_stoppedVpnWithStaleStartCommandMustNotBlockDirectSubscriptionImportForever() {
        val route = com.mirage.vpn.parser.SubscriptionRoute()
        val stoppedSnapshot = VpnStatusSnapshot(
            state = VpnConnectionState.STOPPED,
            commandId = 10L,
            servicePid = 0,
            socksPort = 0,
            trafficHeld = false,
        )
        // Stale vpn.command still holds "start:20" after CoreVpnService crashed or failed before updating vpn_state.json.
        val command = checkNotNull(VpnIpc.parseCommandRecord("start:20"))
        assertTrue(command.pendingForSubscription(stoppedSnapshot, null, 1, 1_000L))
        val startPending = command.pendingForSubscription(stoppedSnapshot, null, 1, 60_000_000_000L)
        var directCalled = false
        val outcome = runCatching {
            route.fetch(
                snapshot = stoppedSnapshot,
                livePid = null, // :vpn process is NOT even running!
                auth = null,
                startPending = startPending,
                direct = {
                    directCalled = true
                    "ok"
                },
                viaTunnel = { "tunnel" },
            )
        }
        assertTrue(
            "QA-09 REPRODUCED: Stopped VPN with dead :vpn process (livePid=null) and stale start command " +
                "blocked direct subscription fetch with: ${outcome.exceptionOrNull()?.message}",
            outcome.isSuccess && directCalled,
        )
    }
}
