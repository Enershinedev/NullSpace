package com.mirage.vpn.adaptive

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AdaptivePhase
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StandCheckContract
import com.mirage.vpn.data.TestIsolationGuard
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.vpn.VpnStateSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracked isolated instrumentation scenario for real-TUN stand verification.
 *
 * Preconditions (checked explicitly; never silently passes when stand is absent):
 * 1. Target package MUST be `com.mirage.vpn.isolated` (enforced by [IsolatedTestRunner] and [IsolatedStorageFixture]).
 * 2. Stand must be explicitly opted in with `-e standEnabled true -e standMode <mode>`.
 *    Without `standEnabled=true`, the stand scenario is marked SKIPPED via [Assume.assumeTrue] with an explicit reason.
 *    With `standEnabled=true` and missing/invalid `standMode`, the test FAILS.
 * 3. VPN consent must already be granted on the isolated test device (`VpnService.prepare(context) == null`).
 * 4. Protected-UID traffic proof comes from [ProtectedUidProbeService] running in `com.mirage.vpn.isolated.test`
 *    under a separate non-shell UID (`uid != targetUid && uid != 2000 && uid >= 10000`), never from shell or CLI constants.
 * 5. Real OS TUN fd and HEV bridge state come from live `:vpn` procfs/fstat/JNI observation
 *    ([VpnIpc.observeIsolatedTun] cross-checked with `/proc/<servicePid>/fd/<fd>`), never from CLI constants.
 * 6. Every required wait uses [StandCheckContract.awaitRequired] and FAILS on timeout (never logs `-1` as PASS).
 */
class RealTunStandTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    private data class ProbeReply(
        val clientUid: Int,
        val authorized: Boolean,
        val networkFound: Boolean,
        val viaVpn: Boolean,
        val succeeded: Boolean,
        val statusCode: Int,
        val elapsedMs: Long,
        val errorCode: String,
    )

    private class ProtectedUidClient(
        private val appContext: Context,
        private val testPackageName: String,
    ) : Closeable {
        private val replyThread = HandlerThread("real-tun-stand-reply").apply { start() }
        private val connectedLatch = CountDownLatch(1)
        private val remoteRef = AtomicReference<Messenger?>(null)
        @Volatile private var bound = false

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                remoteRef.set(service?.let(::Messenger))
                connectedLatch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remoteRef.set(null)
            }
        }

        fun connect(timeoutMs: Long = 5_000L) {
            val intent = Intent().setComponent(
                ComponentName(testPackageName, ProtectedUidProbeService::class.java.name),
            )
            bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            assertTrue("Failed to bind independent ProtectedUidProbeService in $testPackageName", bound)
            assertTrue(
                "Timed out binding independent ProtectedUidProbeService in $testPackageName",
                connectedLatch.await(timeoutMs, TimeUnit.MILLISECONDS),
            )
            assertNotNull("ProtectedUidProbeService Messenger is null", remoteRef.get())
        }

        fun whoAmI(timeoutMs: Long = 3_000L): ProbeReply =
            send(ProtectedUidProbeService.MSG_WHOAMI, Bundle(), timeoutMs)

        fun probeDirect(
            url: String,
            expectedStatus: Int = 204,
            expectedToken: String = "",
            timeoutMs: Long = 5_000L,
        ): ProbeReply = send(
            ProtectedUidProbeService.MSG_PROBE_DIRECT,
            Bundle().apply {
                putString(ProtectedUidProbeService.EXTRA_URL, url)
                putInt(ProtectedUidProbeService.EXTRA_EXPECTED_STATUS, expectedStatus)
                putString(ProtectedUidProbeService.EXTRA_EXPECTED_TOKEN, expectedToken)
                putInt(ProtectedUidProbeService.EXTRA_TIMEOUT_MS, 2_500)
            },
            timeoutMs,
        )

        fun probeViaVpn(
            url: String,
            expectedStatus: Int = 204,
            expectedToken: String = "",
            timeoutMs: Long = 6_000L,
        ): ProbeReply = send(
            ProtectedUidProbeService.MSG_PROBE_VPN,
            Bundle().apply {
                putString(ProtectedUidProbeService.EXTRA_URL, url)
                putInt(ProtectedUidProbeService.EXTRA_EXPECTED_STATUS, expectedStatus)
                putString(ProtectedUidProbeService.EXTRA_EXPECTED_TOKEN, expectedToken)
                putInt(ProtectedUidProbeService.EXTRA_TIMEOUT_MS, 3_500)
            },
            timeoutMs,
        )

        private fun send(what: Int, payload: Bundle, timeoutMs: Long): ProbeReply {
            val remote = requireNotNull(remoteRef.get()) { "ProtectedUidProbeService is not connected" }
            val latch = CountDownLatch(1)
            val replyRef = AtomicReference<Bundle?>(null)
            val replyMessenger = Messenger(
                object : Handler(replyThread.looper) {
                    override fun handleMessage(msg: Message) {
                        if (msg.what == what) {
                            replyRef.set(Bundle(msg.data))
                            latch.countDown()
                        }
                    }
                },
            )
            val msg = Message.obtain(null, what).apply {
                data = payload
                replyTo = replyMessenger
            }
            remote.send(msg)
            assertTrue(
                "Timed out waiting for independent client reply (what=$what, limit=${timeoutMs}ms)",
                latch.await(timeoutMs, TimeUnit.MILLISECONDS),
            )
            val data = requireNotNull(replyRef.get())
            return ProbeReply(
                clientUid = data.getInt(ProtectedUidProbeService.EXTRA_CLIENT_UID, -1),
                authorized = data.getBoolean(ProtectedUidProbeService.EXTRA_AUTHORIZED, false),
                networkFound = data.getBoolean(ProtectedUidProbeService.EXTRA_NETWORK_FOUND, false),
                viaVpn = data.getBoolean(ProtectedUidProbeService.EXTRA_VIA_VPN, false),
                succeeded = data.getBoolean(ProtectedUidProbeService.EXTRA_SUCCEEDED, false),
                statusCode = data.getInt(ProtectedUidProbeService.EXTRA_STATUS_CODE, -1),
                elapsedMs = data.getLong(ProtectedUidProbeService.EXTRA_ELAPSED_MS, 0L),
                errorCode = data.getString(ProtectedUidProbeService.EXTRA_ERROR_CODE).orEmpty(),
            )
        }

        override fun close() {
            if (bound) {
                runCatching { appContext.unbindService(connection) }
                bound = false
            }
            remoteRef.set(null)
            replyThread.quitSafely()
        }
    }

    private fun observeTunEvidence(obs: VpnIpc.IsolatedTunObservation?): StandCheckContract.TunFdEvidence {
        if (obs == null || obs.tunFd < 0 || obs.servicePid <= 0) {
            return StandCheckContract.TunFdEvidence(isRealOsDescriptor = false, fdNumber = -1)
        }
        val liveVpnPid = VpnStateSync.findVpnProcessPid(context)
        if (liveVpnPid != null && liveVpnPid != obs.servicePid) {
            return StandCheckContract.TunFdEvidence(
                isRealOsDescriptor = false,
                fdNumber = obs.tunFd,
                targetPath = obs.tunTargetPath,
                ownerPid = obs.servicePid,
                interfaceName = obs.tunInterfaceName,
                isCharDevice = obs.tunIsCharDevice,
                tunEstablishGeneration = obs.tunEstablishGeneration,
            )
        }
        // Cross-check /proc/<servicePid>/fd/<fd> from the test runner process when procfs is readable.
        val procLink = runCatching { Os.readlink("/proc/${obs.servicePid}/fd/${obs.tunFd}") }.getOrNull()
        val effectiveTarget = procLink ?: obs.tunTargetPath
        val procAgrees = procLink == null || obs.tunTargetPath.isEmpty() || procLink == obs.tunTargetPath
        val isRealOsTun = procAgrees &&
            obs.tunIsCharDevice &&
            StandCheckContract.isRealTunTargetPath(effectiveTarget)
        return StandCheckContract.TunFdEvidence(
            isRealOsDescriptor = isRealOsTun,
            fdNumber = obs.tunFd,
            targetPath = effectiveTarget,
            ownerPid = obs.servicePid,
            interfaceName = obs.tunInterfaceName,
            isCharDevice = obs.tunIsCharDevice,
            tunEstablishGeneration = obs.tunEstablishGeneration,
        )
    }

    private fun hasRunningAdaptiveProcesses(): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        val procs = am.runningAppProcesses?.map { it.processName }.orEmpty()
        return procs.any {
            it == "${context.packageName}:adaptive0" || it == "${context.packageName}:adaptive1"
        }
    }

    private fun hasAdaptiveHistoryFile(): Boolean =
        File(context.noBackupFilesDir, "adaptive-history-v1.json").exists()

    private fun buildSessionSnapshot(
        obs: VpnIpc.IsolatedTunObservation?,
        fallback: com.mirage.vpn.data.VpnStatusSnapshot,
    ): StandCheckContract.StandSessionSnapshot = if (obs != null) {
        StandCheckContract.StandSessionSnapshot(
            state = obs.state,
            engineName = obs.engineName,
            operationId = obs.operationId,
            sessionId = "${obs.servicePid}:${obs.operationId}",
            socksPort = obs.socksPort,
            trafficHeld = obs.trafficHeld,
            health = obs.health,
            servicePid = obs.servicePid,
            adaptiveActive = obs.adaptiveActive,
            adaptivePhase = obs.adaptivePhase,
            adaptiveTrialStarts = obs.adaptiveTrialStarts,
        )
    } else {
        StandCheckContract.StandSessionSnapshot(
            state = fallback.state,
            engineName = fallback.engineName,
            operationId = fallback.operationId,
            sessionId = "${fallback.servicePid}:${fallback.operationId}",
            socksPort = fallback.socksPort,
            trafficHeld = fallback.trafficHeld,
            health = fallback.health,
            servicePid = fallback.servicePid,
            adaptiveActive = fallback.adaptiveActive,
            adaptivePhase = fallback.adaptivePhase,
            adaptiveTrialStarts = 0L,
        )
    }

    /**
     * Always-executed isolated device check (no external stand gateway required):
     * - Verifies real IPC to independent [ProtectedUidProbeService] under test APK UID.
     * - Verifies Quick Settings tile components (`NullSpaceTileService` present, legacy `MirageTileService` absent).
     * - Proves wrong UID, non-excluded direct route, stopped bridge / no active TUN, and OFF probe violations
     *   are all rejected by [StandCheckContract.verifyModeOutcome].
     */
    @Test
    fun independentClientAndTunObservationRejectInvalidUidDirectRouteAndStoppedBridge() {
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(TestIsolationGuard.ISOLATED_TEST_PACKAGE, context.packageName)

        val targetUid = context.applicationInfo.uid
        val testUid = inst.context.applicationInfo.uid
        assertNotEquals(targetUid, testUid)
        assertNotEquals(Process.SHELL_UID, testUid)
        assertTrue("Expected app UID >= 10000, got $testUid", testUid >= StandCheckContract.FIRST_APPLICATION_UID)

        // Verify both Quick Settings tile component names on the installed package:
        // NullSpaceTileService exists with BIND_QUICK_SETTINGS_TILE, legacy MirageTileService does not.
        val pm = context.packageManager
        val newTileComp = ComponentName(context.packageName, "com.mirage.vpn.vpn.NullSpaceTileService")
        val legacyTileComp = ComponentName(context.packageName, "com.mirage.vpn.vpn.MirageTileService")
        val newTileInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(newTileComp, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getServiceInfo(newTileComp, 0)
        }
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", newTileInfo.permission)
        assertTrue(newTileInfo.exported)
        val legacyTileInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getServiceInfo(legacyTileComp, PackageManager.ComponentInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getServiceInfo(legacyTileComp, 0)
            }
        }.getOrNull()
        assertNull("Legacy MirageTileService must not be exposed alongside NullSpaceTileService", legacyTileInfo)

        ProtectedUidClient(context, inst.context.packageName).use { client ->
            client.connect()
            val whoami = client.whoAmI()
            assertTrue("Independent client must authorize isolated target UID", whoami.authorized)
            assertTrue(whoami.succeeded)
            assertEquals("Independent client must execute under test APK UID", testUid, whoami.clientUid)
            assertNotEquals(targetUid, whoami.clientUid)
            assertNotEquals(Process.SHELL_UID, whoami.clientUid)

            // With isolated VPN stopped (bridge OFF), isolated observation MUST report no real TUN/bridge
            // and verifyModeOutcome MUST reject it even if another VPN on the device answers probeViaVpn.
            VpnIpc.stopVpn(context)
            StandCheckContract.awaitRequired(
                stepName = "stop_before_negative_check",
                timeoutMs = 5_000L,
                clockMs = SystemClock::elapsedRealtime,
                sleepStep = Thread::sleep,
            ) {
                NullSpaceStorage.readVpnState(context).state == VpnConnectionState.STOPPED
            }
            val vpnProbeStopped = client.probeViaVpn("https://connectivitycheck.gstatic.com/generate_204")
            if (!VpnStateSync.isSystemVpnActive(context)) {
                assertFalse("VPN probe must fail when no system VPN is active", vpnProbeStopped.succeeded)
                assertFalse("VPN probe must report viaVpn=false without active TUN", vpnProbeStopped.viaVpn)
            }

            val stoppedObs = VpnIpc.observeIsolatedTun(context, timeoutMs = 800L)
            val stoppedTun = observeTunEvidence(stoppedObs)
            assertFalse("Stopped isolated VPN must not report running bridge", stoppedObs?.bridgeRunning == true)
            assertFalse("Stopped isolated VPN must not report real OS TUN fd", stoppedTun.isRealOsDescriptor)
            assertTrue(
                "Stopped isolated VPN must be rejected even if another system VPN answered probeViaVpn",
                runCatching {
                    StandCheckContract.verifyModeOutcome(
                        mode = StandCheckContract.StandMode.XRAY_VLESS,
                        baselineOperationId = 0L,
                        baselineSessionId = "0:0",
                        observation = StandCheckContract.StandIndependentObservation(
                            hasIndependentSource = true,
                            session = buildSessionSnapshot(stoppedObs, NullSpaceStorage.readVpnState(context)),
                            tunFdEvidence = stoppedTun,
                            protectedUidEvidence = StandCheckContract.ProtectedUidRouteEvidence(
                                targetAppUid = targetUid,
                                observedClientUid = whoami.clientUid,
                                directPathExcluded = true,
                            ),
                            protectedUidResponseConfirmed = vpnProbeStopped.succeeded,
                            bridgeRunning = stoppedObs?.bridgeRunning == true,
                        ),
                    )
                }.exceptionOrNull() is AssertionError,
            )

            val fakeValidSession = StandCheckContract.StandSessionSnapshot(
                state = VpnConnectionState.RUNNING,
                engineName = "Xray",
                operationId = 2L,
                sessionId = "100:2",
                socksPort = 10808,
                trafficHeld = false,
                health = ConnectionHealth.HEALTHY,
                servicePid = 100,
            )
            val validTunFd = StandCheckContract.TunFdEvidence(
                isRealOsDescriptor = true,
                fdNumber = 55,
                targetPath = "/dev/tun",
                ownerPid = 100,
                interfaceName = "tun0",
                isCharDevice = true,
                tunEstablishGeneration = 1L,
            )
            val validUidEvidence = StandCheckContract.ProtectedUidRouteEvidence(
                targetAppUid = targetUid,
                observedClientUid = whoami.clientUid,
                directPathExcluded = true,
            )

            // 1) Direct route NOT excluded -> MUST fail.
            assertTrue(
                runCatching {
                    StandCheckContract.verifyModeOutcome(
                        mode = StandCheckContract.StandMode.XRAY_VLESS,
                        baselineOperationId = 1L,
                        baselineSessionId = "100:1",
                        observation = StandCheckContract.StandIndependentObservation(
                            hasIndependentSource = true,
                            session = fakeValidSession,
                            tunFdEvidence = validTunFd,
                            protectedUidEvidence = validUidEvidence.copy(directPathExcluded = false),
                            protectedUidResponseConfirmed = true,
                            bridgeRunning = true,
                        ),
                    )
                }.exceptionOrNull() is AssertionError,
            )

            // 2) Bridge OFF -> MUST fail even if session looks RUNNING + HEALTHY + real TUN fd.
            assertTrue(
                runCatching {
                    StandCheckContract.verifyModeOutcome(
                        mode = StandCheckContract.StandMode.XRAY_VLESS,
                        baselineOperationId = 1L,
                        baselineSessionId = "100:1",
                        observation = StandCheckContract.StandIndependentObservation(
                            hasIndependentSource = true,
                            session = fakeValidSession,
                            tunFdEvidence = validTunFd,
                            protectedUidEvidence = validUidEvidence,
                            protectedUidResponseConfirmed = true,
                            bridgeRunning = false,
                        ),
                    )
                }.exceptionOrNull() is AssertionError,
            )

            // 3) Wrong UIDs (own targetAppUid and SHELL_UID 2000) -> MUST fail.
            for (badUid in listOf(targetUid, Process.SHELL_UID, 0)) {
                assertTrue(
                    "Bad UID $badUid must be rejected",
                    runCatching {
                        StandCheckContract.verifyModeOutcome(
                            mode = StandCheckContract.StandMode.XRAY_VLESS,
                            baselineOperationId = 1L,
                            baselineSessionId = "100:1",
                            observation = StandCheckContract.StandIndependentObservation(
                                hasIndependentSource = true,
                                session = fakeValidSession,
                                tunFdEvidence = validTunFd,
                                protectedUidEvidence = validUidEvidence.copy(observedClientUid = badUid),
                                protectedUidResponseConfirmed = true,
                                bridgeRunning = true,
                            ),
                        )
                    }.exceptionOrNull() is AssertionError,
                )
            }
        }
    }

    @Test
    fun realTunStandScenarioRequiresExplicitModePreconditionsAndTimeouts() {
        IsolatedStorageFixture.requireIsolated(context)
        assertEquals(TestIsolationGuard.ISOLATED_TEST_PACKAGE, context.packageName)
        assertNotEquals(context.applicationInfo.uid, inst.context.applicationInfo.uid)

        val args = InstrumentationRegistry.getArguments()
        val activation = StandCheckContract.evaluateActivation(
            standEnabledArg = args.getString("standEnabled"),
            modeArg = args.getString("standMode"),
        )
        if (activation is StandCheckContract.StandActivation.Skipped) {
            Assume.assumeTrue(activation.reason, false)
            return
        }

        val mode = (activation as StandCheckContract.StandActivation.Active).mode
        val baseline = NullSpaceStorage.readVpnState(context)
        val offModeExpected = !args.getString("standAdaptiveBase").equals("true", ignoreCase = true)

        if (mode == StandCheckContract.StandMode.RESTORE) {
            VpnIpc.stopVpn(context)
            StandCheckContract.awaitRequired(
                stepName = "stopVpn_restore",
                timeoutMs = 8_000L,
                clockMs = SystemClock::elapsedRealtime,
                sleepStep = Thread::sleep,
            ) {
                val s = NullSpaceStorage.readVpnState(context)
                val obs = VpnIpc.observeIsolatedTun(context, timeoutMs = 500L)
                s.state == VpnConnectionState.STOPPED &&
                    s.socksPort == 0 &&
                    !s.trafficHeld &&
                    obs?.bridgeRunning != true
            }
            val afterRestore = NullSpaceStorage.readVpnState(context)
            val obs = VpnIpc.observeIsolatedTun(context, timeoutMs = 1_000L)
            StandCheckContract.verifyModeOutcome(
                mode = mode,
                baselineOperationId = baseline.operationId,
                baselineSessionId = "${baseline.servicePid}:${baseline.operationId}",
                observation = StandCheckContract.StandIndependentObservation(
                    hasIndependentSource = true,
                    session = buildSessionSnapshot(obs, afterRestore),
                    tunFdEvidence = observeTunEvidence(obs),
                    protectedUidEvidence = StandCheckContract.ProtectedUidRouteEvidence(
                        targetAppUid = context.applicationInfo.uid,
                        observedClientUid = inst.context.applicationInfo.uid,
                        directPathExcluded = false,
                    ),
                    protectedUidResponseConfirmed = false,
                    bridgeRunning = obs?.bridgeRunning == true,
                    offModeExpected = offModeExpected,
                    adaptiveProcessesRunning = hasRunningAdaptiveProcesses(),
                    adaptiveHistoryFileExists = hasAdaptiveHistoryFile(),
                ),
            )
            return
        }

        // Precondition: VPN permission granted on the dedicated isolated test device.
        val prepareIntent = VpnService.prepare(context)
        assertTrue(
            "Precondition failed: VPN permission is not granted for ${context.packageName} on stand device.",
            prepareIntent == null,
        )

        val probeUrl = args.getString("standProbeUrl")?.trim().orEmpty()
        assertTrue(
            "Mandatory stand argument 'standProbeUrl' (https://...) is required for independent client verification.",
            probeUrl.startsWith("https://"),
        )
        val expectedStatus = args.getString("standExpectedStatus")?.trim()?.toIntOrNull() ?: 204
        val expectedToken = args.getString("standExpectedToken")?.trim().orEmpty()
        val startProfileId = args.getString("standProfileId")?.trim().orEmpty()
        val switchProfileId = args.getString("standSwitchProfileId")?.trim().orEmpty()
        val timeoutMs = (args.getString("standTimeoutMs")?.trim()?.toLongOrNull() ?: 25_000L).coerceIn(5_000L, 90_000L)

        ProtectedUidClient(context, inst.context.packageName).use { client ->
            client.connect()
            val whoami = client.whoAmI()
            assertTrue("Independent client rejected isolated caller", whoami.authorized && whoami.succeeded)

            // Step 1: Independently verify direct route is excluded on the stand gateway
            // via the separate non-shell UID before trusting any VPN response.
            val directProbe = client.probeDirect(
                url = probeUrl,
                expectedStatus = expectedStatus,
                expectedToken = expectedToken,
            )
            val directPathExcluded = directProbe.networkFound && !directProbe.succeeded
            val protectedUidEvidence = StandCheckContract.ProtectedUidRouteEvidence(
                targetAppUid = context.applicationInfo.uid,
                observedClientUid = directProbe.clientUid,
                directPathExcluded = directPathExcluded,
            )
            protectedUidEvidence.requireProtectedUidProof()

            // Step 2: Start requested profile (if specified) and await live TUN + HEV bridge + HEALTHY.
            if (startProfileId.isNotEmpty()) {
                VpnIpc.startVpn(context, startProfileId).getOrThrow()
            }

            var liveObs: VpnIpc.IsolatedTunObservation? = null
            var liveTunFd = StandCheckContract.TunFdEvidence(isRealOsDescriptor = false, fdNumber = -1)
            StandCheckContract.awaitRequired(
                stepName = "await_real_tun_and_bridge_${mode.argValue}",
                timeoutMs = timeoutMs,
                clockMs = SystemClock::elapsedRealtime,
                sleepStep = Thread::sleep,
                pollIntervalMs = 250L,
            ) {
                val obs = VpnIpc.observeIsolatedTun(context, timeoutMs = 1_500L) ?: return@awaitRequired false
                val tun = observeTunEvidence(obs)
                val isNew = obs.operationId > baseline.operationId ||
                    "${obs.servicePid}:${obs.operationId}" != "${baseline.servicePid}:${baseline.operationId}"
                val ready = isNew &&
                    obs.state == VpnConnectionState.RUNNING &&
                    obs.socksPort > 0 &&
                    !obs.trafficHeld &&
                    obs.bridgeRunning &&
                    obs.health in setOf(ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED) &&
                    tun.isRealOsDescriptor
                if (ready) {
                    liveObs = obs
                    liveTunFd = tun
                }
                ready
            }

            val initialObs = requireNotNull(liveObs)
            val initialTunFd = liveTunFd

            // Step 3: Verify independent protected-UID traffic passes through the live TUN.
            var vpnReply: ProbeReply? = null
            StandCheckContract.awaitRequired(
                stepName = "independent_client_vpn_probe_${mode.argValue}",
                timeoutMs = 10_000L,
                clockMs = SystemClock::elapsedRealtime,
                sleepStep = Thread::sleep,
                pollIntervalMs = 300L,
            ) {
                val reply = client.probeViaVpn(
                    url = probeUrl,
                    expectedStatus = expectedStatus,
                    expectedToken = expectedToken,
                )
                vpnReply = reply
                reply.authorized && reply.viaVpn && reply.succeeded
            }

            var finalObs = initialObs
            var finalTunFd = initialTunFd
            var tunPreserved = false
            var finalVpnConfirmed = vpnReply?.let { it.authorized && it.viaVpn && it.succeeded } == true

            // Step 4: For REAL_TUN_SWITCH, perform/await switch and prove the exact same OS TUN fd is preserved.
            if (mode == StandCheckContract.StandMode.REAL_TUN_SWITCH) {
                if (switchProfileId.isNotEmpty()) {
                    VpnIpc.startVpn(context, switchProfileId).getOrThrow()
                }
                var switchedObs: VpnIpc.IsolatedTunObservation? = null
                var switchedTunFd = StandCheckContract.TunFdEvidence(isRealOsDescriptor = false, fdNumber = -1)
                StandCheckContract.awaitRequired(
                    stepName = "await_real_tun_switch",
                    timeoutMs = timeoutMs,
                    clockMs = SystemClock::elapsedRealtime,
                    sleepStep = Thread::sleep,
                    pollIntervalMs = 250L,
                ) {
                    val obs = VpnIpc.observeIsolatedTun(context, timeoutMs = 1_500L) ?: return@awaitRequired false
                    val tun = observeTunEvidence(obs)
                    val switched = obs.operationId > initialObs.operationId &&
                        obs.state == VpnConnectionState.RUNNING &&
                        obs.socksPort > 0 &&
                        !obs.trafficHeld &&
                        obs.bridgeRunning &&
                        obs.health in setOf(ConnectionHealth.HEALTHY, ConnectionHealth.RESTORED) &&
                        tun.isRealOsDescriptor
                    if (switched) {
                        switchedObs = obs
                        switchedTunFd = tun
                    }
                    switched
                }
                finalObs = requireNotNull(switchedObs)
                finalTunFd = switchedTunFd
                tunPreserved = StandCheckContract.isSameUnderlyingTun(initialTunFd, finalTunFd)

                // Independent client must ALSO succeed after the switch.
                finalVpnConfirmed = false
                StandCheckContract.awaitRequired(
                    stepName = "independent_client_vpn_probe_after_switch",
                    timeoutMs = 10_000L,
                    clockMs = SystemClock::elapsedRealtime,
                    sleepStep = Thread::sleep,
                    pollIntervalMs = 300L,
                ) {
                    val reply = client.probeViaVpn(
                        url = probeUrl,
                        expectedStatus = expectedStatus,
                        expectedToken = expectedToken,
                    )
                    finalVpnConfirmed = reply.authorized && reply.viaVpn && reply.succeeded
                    finalVpnConfirmed
                }
            }

            val finalState = NullSpaceStorage.readVpnState(context)
            StandCheckContract.verifyModeOutcome(
                mode = mode,
                baselineOperationId = baseline.operationId,
                baselineSessionId = "${baseline.servicePid}:${baseline.operationId}",
                observation = StandCheckContract.StandIndependentObservation(
                    hasIndependentSource = true,
                    session = buildSessionSnapshot(finalObs, finalState),
                    tunFdEvidence = finalTunFd,
                    protectedUidEvidence = protectedUidEvidence,
                    protectedUidResponseConfirmed = finalVpnConfirmed,
                    tunFdPreservedAfterSwitch = tunPreserved,
                    bridgeRunning = finalObs.bridgeRunning,
                    offModeExpected = offModeExpected,
                    adaptiveProcessesRunning = hasRunningAdaptiveProcesses(),
                    adaptiveHistoryFileExists = hasAdaptiveHistoryFile(),
                ),
            )
        }
    }
}
