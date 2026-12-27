package com.mirage.vpn.vpn

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.VpnCommandRecord
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnStartDispatchResult
import com.mirage.vpn.data.VpnStartStamp
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.ui.AppliedTunnelSections
import com.mirage.vpn.ui.ReconnectSections
import com.mirage.vpn.ui.VpnStartCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TunHandoverProtectionTest {

    private val ownUid = 10246
    private val uids = mapOf(
        "com.mirage.vpn" to ownUid,
        "com.app.a" to 10424,
        "com.app.b" to 10427,
        "com.app.c" to 10430,
    )

    private fun resolve(settings: AppSettings): TunPolicy =
        TunPolicy.resolve(settings, ownUid) { uids[it] }

    private class CountingFd(val name: String) : Closeable {
        val closeCount = AtomicInteger(0)
        @Volatile var valid = true
        override fun close() {
            valid = false
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun replacementKindClassifiesNoneLinkPropertiesAndAppRules() {
        val off = resolve(AppSettings(splitTunnelEnabled = false))
        val emptyExclude = resolve(AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE))
        val excludeB = resolve(
            AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = setOf("com.app.b")),
        )
        val includeA = resolve(
            AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("com.app.a")),
        )
        val ipv6On = resolve(AppSettings(splitTunnelEnabled = false, ipv6Enabled = true))
        val dnsChanged = resolve(AppSettings(splitTunnelEnabled = false, dnsServer = "8.8.8.8"))
        val lanOff = resolve(AppSettings(splitTunnelEnabled = false, bypassLan = false))
        val mtuChanged = resolve(AppSettings(splitTunnelEnabled = false, mtu = 1400))

        assertEquals(TunReplacementKind.NONE, off.replacementKindTo(emptyExclude))
        assertEquals(TunReplacementKind.LINK_PROPERTIES, off.replacementKindTo(ipv6On))
        assertEquals(TunReplacementKind.LINK_PROPERTIES, off.replacementKindTo(dnsChanged))
        assertEquals(TunReplacementKind.LINK_PROPERTIES, off.replacementKindTo(lanOff))
        assertEquals(TunReplacementKind.LINK_PROPERTIES, off.replacementKindTo(mtuChanged))
        assertEquals(TunReplacementKind.APP_RULES, off.replacementKindTo(excludeB))
        assertEquals(TunReplacementKind.APP_RULES, excludeB.replacementKindTo(includeA))
        assertEquals(TunReplacementKind.APP_RULES, includeA.replacementKindTo(excludeB))
        assertEquals(TunReplacementKind.APP_RULES, excludeB.replacementKindTo(off))
        // Combined network + app change still classifies as APP_RULES.
        assertEquals(
            TunReplacementKind.APP_RULES,
            excludeB.replacementKindTo(includeA.copy(ipv6 = true, mtu = 1400)),
        )
    }

    @Test
    fun alignNetworkSettingsMatchesLiveTunWhilePreservingCoreAndMonitorFlags() {
        val liveTun = resolve(
            AppSettings(
                mtu = 1240,
                ipv6Enabled = false,
                bypassLan = true,
                dnsServer = "1.1.1.1, 8.8.8.8",
            ),
        )
        val pendingSettings = AppSettings(
            mtu = 1500,
            ipv6Enabled = true,
            bypassLan = false,
            dnsServer = "9.9.9.9",
            hy2ViaXray = false,
            autoFailoverEnabled = true,
            monitorEnabled = false,
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf("com.app.a"),
        )
        val aligned = liveTun.alignNetworkSettings(pendingSettings)
        assertEquals(1240, aligned.mtu)
        assertFalse(aligned.ipv6Enabled)
        assertTrue(aligned.bypassLan)
        assertEquals("1.1.1.1, 8.8.8.8, 1.0.0.1, 8.8.4.4", aligned.dnsServer)
        assertFalse(aligned.hy2ViaXray)
        assertTrue(aligned.autoFailoverEnabled)
        assertFalse(aligned.monitorEnabled)
    }

    @Test
    fun tunOwnerPinnedAcquireNeverReplacesValidTunOnPendingPolicyChanges() {
        val owner = TunOwner<CountingFd>()
        val excludeB = resolve(
            AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = setOf("com.app.b")),
        )
        val includeA = resolve(
            AppSettings(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("com.app.a")),
        )
        val ipv6On = excludeB.copy(ipv6 = true)

        var establishCalls = 0
        val initial = owner.acquire(excludeB, { it.valid }, hy2ViaXray = true) {
            establishCalls++
            CountingFd("tun0")
        }
        owner.markConnected(initial, hy2ViaXray = true, connectedProfileDigest = "prof-1")
        assertEquals(1, establishCalls)
        assertEquals(excludeB, owner.activePolicyIfValid { it.valid })

        // Pinned reconnect (server switch / failover / recovery) with changed split-tunnel or IPv6 MUST NOT call establish.
        val reused1 = owner.acquire(
            request = includeA,
            valid = { it.valid },
            hy2ViaXray = false,
            allowReplacement = false,
            establish = { error("Pinned mode must never establish a new TUN while current TUN is valid") },
        )
        assertSame(initial, reused1)
        assertEquals(0, initial.closeCount.get())
        assertEquals(excludeB, owner.activePolicy)
        // Digest reflects live TUN policy + updated hy2ViaXray, so pending INCLUDE A still triggers reconnect banner.
        assertEquals(excludeB.appliedTunnelConfigDigest(hy2ViaXray = false), owner.configDigest)

        val reused2 = owner.acquire(
            request = ipv6On,
            valid = { it.valid },
            hy2ViaXray = true,
            allowReplacement = false,
            establish = { error("Pinned mode must never establish a new TUN on IPv6 drift") },
        )
        assertSame(initial, reused2)
        assertEquals(0, initial.closeCount.get())

        // When explicit replacement IS requested, failed establish leaves old fd untouched and never retires it.
        var retiredCalls = 0
        assertThrows(IllegalStateException::class.java) {
            owner.acquire(
                request = includeA,
                valid = { it.valid },
                hy2ViaXray = true,
                allowReplacement = true,
                retireOld = { _, _, _ -> retiredCalls++ },
                establish = { error("establish failed") },
            )
        }
        assertEquals(0, retiredCalls)
        assertEquals(0, initial.closeCount.get())
        assertSame(initial, owner.current)
        assertEquals(excludeB, owner.activePolicy)

        // When explicit replacement succeeds, retireOld receives old, new, and exact TunReplacementKind.
        var capturedKind: TunReplacementKind? = null
        val replaced = owner.acquire(
            request = includeA,
            valid = { it.valid },
            hy2ViaXray = true,
            allowReplacement = true,
            retireOld = { oldFd, _, kind ->
                capturedKind = kind
                oldFd.close()
            },
            establish = {
                establishCalls++
                CountingFd("tun1")
            },
        )
        assertEquals(2, establishCalls)
        assertEquals(TunReplacementKind.APP_RULES, capturedKind)
        assertEquals(1, initial.closeCount.get())
        assertSame(replaced, owner.current)
        assertEquals(includeA, owner.activePolicy)

        // If current fd becomes invalid, even allowReplacement=false must establish a fresh TUN rather than failing silently.
        replaced.valid = false
        assertNull(owner.activePolicyIfValid { it.valid })
        val recovered = owner.acquire(
            request = excludeB,
            valid = { it.valid },
            allowReplacement = false,
            establish = {
                establishCalls++
                CountingFd("tun2")
            },
        )
        assertEquals(3, establishCalls)
        assertEquals(1, replaced.closeCount.get())
        assertSame(recovered, owner.current)

        owner.close()
        assertEquals(1, recovered.closeCount.get())
        assertNull(owner.current)
        assertNull(owner.activePolicy)
    }

    @Test
    fun retirementCoordinatorClosesOnHandoverEventFallbackAndStopWithoutLeaks() {
        val scheduledTasks = mutableListOf<Pair<Runnable, AtomicBoolean>>()
        val observedCallbacks = mutableMapOf<String, Pair<() -> Unit, AtomicBoolean>>()

        val coordinator = TunRetirementCoordinator<CountingFd>(
            fallbackTimeoutMs = 1_500L,
            scheduleFallback = { _, task ->
                val cancelled = AtomicBoolean(false)
                scheduledTasks += task to cancelled
                val cancel: () -> Unit = { cancelled.set(true) }
                cancel
            },
            registerHandoverObserver = { expectedIface, onObserved ->
                val unregistered = AtomicBoolean(false)
                observedCallbacks[expectedIface] = onObserved to unregistered
                val unregister: () -> Unit = { unregistered.set(true) }
                unregister
            },
        )

        // 1. Handover event closes old fd immediately and cancels timer & callback.
        val fd0 = CountingFd("tun0")
        coordinator.retire(fd0, newInterfaceName = "tun1", kind = TunReplacementKind.LINK_PROPERTIES)
        assertTrue(coordinator.hasPending)
        assertEquals(0, fd0.closeCount.get())

        // Unrelated interface does not close fd0.
        coordinator.onVpnInterfaceObserved("tun0")
        assertEquals(0, fd0.closeCount.get())

        // Expected interface closes fd0 exactly once and unregisters.
        observedCallbacks.getValue("tun1").first.invoke()
        assertFalse(coordinator.hasPending)
        assertEquals(1, fd0.closeCount.get())
        assertTrue(scheduledTasks.last().second.get())
        assertTrue(observedCallbacks.getValue("tun1").second.get())

        // Late fallback firing after handover does not double-close.
        scheduledTasks.last().first.run()
        assertEquals(1, fd0.closeCount.get())

        // 2. Fallback timer closes old fd if OS callback never arrives.
        val fd1 = CountingFd("tun1")
        coordinator.retire(fd1, newInterfaceName = "tun0", kind = TunReplacementKind.APP_RULES)
        assertTrue(coordinator.hasPending)
        scheduledTasks.last().first.run()
        assertFalse(coordinator.hasPending)
        assertEquals(1, fd1.closeCount.get())
        assertTrue(observedCallbacks.getValue("tun0").second.get())

        // 3. Rapid second replacement immediately evicts and closes previous pending fd.
        val fd2 = CountingFd("tun0")
        val fd3 = CountingFd("tun1")
        coordinator.retire(fd2, newInterfaceName = "tun1", kind = TunReplacementKind.LINK_PROPERTIES)
        coordinator.retire(fd3, newInterfaceName = "tun0", kind = TunReplacementKind.LINK_PROPERTIES)
        assertEquals(1, fd2.closeCount.get())
        assertEquals(0, fd3.closeCount.get())

        // 4. STOP / onRevoke / onDestroy calls closeAllNow() -> immediate close, zero delay.
        coordinator.closeAllNow()
        assertFalse(coordinator.hasPending)
        assertEquals(1, fd3.closeCount.get())
        assertTrue(scheduledTasks.last().second.get())
        assertTrue(observedCallbacks.getValue("tun0").second.get())

        // 5. Missing interface name defers close via fallback timer to prevent ENODEV races,
        // then closes cleanly once fallback fires. TunReplacementKind.NONE still closes immediately.
        val fd4 = CountingFd("tun0")
        coordinator.retire(fd4, newInterfaceName = null, kind = TunReplacementKind.LINK_PROPERTIES)
        assertTrue(coordinator.hasPending)
        assertEquals(0, fd4.closeCount.get())
        scheduledTasks.last().first.run()
        assertFalse(coordinator.hasPending)
        assertEquals(1, fd4.closeCount.get())

        val fd5 = CountingFd("tun-none")
        coordinator.retire(fd5, newInterfaceName = null, kind = TunReplacementKind.NONE)
        assertFalse(coordinator.hasPending)
        assertEquals(1, fd5.closeCount.get())
    }

    @Test
    fun retirementCoordinatorConcurrentStressClosesEveryDescriptorExactlyOnce() {
        val timerExec = Executors.newScheduledThreadPool(2)
        val workerExec = Executors.newFixedThreadPool(4)
        val errors = CopyOnWriteArrayList<Throwable>()
        val created = CopyOnWriteArrayList<CountingFd>()
        try {
            val coordinator = TunRetirementCoordinator<CountingFd>(
                fallbackTimeoutMs = 5L,
                scheduleFallback = { delayMs, task ->
                    val future = timerExec.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                    val cancel: () -> Unit = { future.cancel(false) }
                    cancel
                },
                registerHandoverObserver = { expectedIface, onObserved ->
                    val future = timerExec.schedule(
                        { if (expectedIface.isNotEmpty()) onObserved() },
                        2L,
                        TimeUnit.MILLISECONDS,
                    )
                    val unregister: () -> Unit = { future.cancel(false) }
                    unregister
                },
            )

            val total = 120
            val startGate = CountDownLatch(1)
            val doneGate = CountDownLatch(total)
            for (i in 0 until total) {
                workerExec.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        val fd = CountingFd("tun${i % 2}")
                        created += fd
                        val nextIface = "tun${(i + 1) % 2}"
                        coordinator.retire(fd, nextIface, if (i % 2 == 0) TunReplacementKind.APP_RULES else TunReplacementKind.LINK_PROPERTIES)
                        if (i % 5 == 0) coordinator.onVpnInterfaceObserved(nextIface)
                        if (i % 11 == 0) coordinator.closeAllNow()
                    } catch (t: Throwable) {
                        errors += t
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue("Stress test timed out", doneGate.await(15, TimeUnit.SECONDS))
            coordinator.closeAllNow()

            assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
            assertFalse(coordinator.hasPending)
            assertEquals(total, created.size)
            for (fd in created) {
                assertEquals("Descriptor ${fd.name} must be closed exactly once", 1, fd.closeCount.get())
            }
        } finally {
            workerExec.shutdownNow()
            timerExec.shutdownNow()
        }
    }

    @Test
    fun appliedTunnelSectionsDistinguishesSeamlessHy2FromLinkAndAppTunReplacements() {
        val tracker = AppliedTunnelSections()
        val baseSettings = AppSettings(
            mtu = 1240,
            ipv6Enabled = false,
            bypassLan = true,
            dnsServer = "1.1.1.1, 8.8.8.8",
            hy2ViaXray = true,
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.app.b"),
        )
        val basePolicy = resolve(baseSettings)
        val running = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            socksPort = 10808,
            appliedConfigDigest = basePolicy.appliedTunnelConfigDigest(hy2ViaXray = true),
        )
        tracker.observe(running, basePolicy, hy2ViaXray = true)

        // Core-only toggle (hy2ViaXray): network section changed, but TUN is reused (NONE).
        assertEquals(
            ReconnectSections(network = true, apps = false),
            tracker.changed(running, TunPolicyResolution.Resolved(basePolicy), hy2ViaXray = false),
        )
        assertEquals(
            TunReplacementKind.NONE,
            tracker.tunReplacementKind(running, TunPolicyResolution.Resolved(basePolicy)),
        )

        // IPv6 toggle: LINK_PROPERTIES replacement.
        val ipv6Policy = resolve(baseSettings.copy(ipv6Enabled = true))
        assertEquals(
            ReconnectSections(network = true, apps = false),
            tracker.changed(running, TunPolicyResolution.Resolved(ipv6Policy), hy2ViaXray = true),
        )
        assertEquals(
            TunReplacementKind.LINK_PROPERTIES,
            tracker.tunReplacementKind(running, TunPolicyResolution.Resolved(ipv6Policy)),
        )

        // Split-tunnel mode switch: APP_RULES replacement.
        val includePolicy = resolve(
            baseSettings.copy(splitTunnelMode = SplitTunnelMode.INCLUDE, allowedApps = setOf("com.app.a")),
        )
        assertEquals(
            ReconnectSections(network = false, apps = true),
            tracker.changed(running, TunPolicyResolution.Resolved(includePolicy), hy2ViaXray = true),
        )
        assertEquals(
            TunReplacementKind.APP_RULES,
            tracker.tunReplacementKind(running, TunPolicyResolution.Resolved(includePolicy)),
        )
    }

    @Test
    fun serviceCommandAdmissionPropagatesAllowTunReplacementAndPreservesStopPriority() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val commands = TunnelCommands(scope)
            val profile = VpnProfile(
                id = "p1",
                name = "Node 1",
                protocol = ProfileProtocol.VLESS,
                address = "203.0.113.10",
                port = 443,
                rawUri = "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443#N1",
                configJson = """{"outbounds":[{"tag":"proxy","protocol":"vless"}]}""",
            )
            val basePolicy = resolve(AppSettings())
            val capturedFlags = CopyOnWriteArrayList<Boolean>()
            val firstStarted = CompletableDeferred<Unit>()
            val stopRan = CompletableDeferred<String>()
            val verifyGate = CompletableDeferred<Unit>()
            var latestDiskCmd: VpnCommandRecord? = VpnCommandRecord(isStop = false, id = 10L)

            val admission = ServiceCommandAdmission(
                commands = commands,
                ioDispatcher = Dispatchers.Default,
                myPid = { 100 },
                currentSnapshot = { VpnStatusSnapshot(state = VpnConnectionState.RUNNING, servicePid = 100) },
                hasActiveTunnel = { true },
                readLatestCommand = { Result.success(latestDiskCmd) },
                verifyTarget = { _, _ -> error("verifyTargetWithOptions should be called") },
                verifyTargetWithOptions = { _, _, _, allowReplacement ->
                    if (allowReplacement) {
                        verifyGate.await()
                    }
                    ServiceStartVerificationOutcome.Valid(
                        VerifiedStartTarget(profile, AppSettings(), basePolicy),
                    )
                },
                promoteToForeground = {},
                stopForegroundRemove = {},
                stopSelfResult = { true },
                publishIdleError = { _, _ -> },
                onStartAccepted = { _, _ -> },
                runStart = { _, request ->
                    capturedFlags += request.allowTunReplacement
                    firstStarted.complete(Unit)
                },
                onStopAccepted = {},
                runStop = { _, initiator, _ ->
                    stopRan.complete(initiator)
                },
            )

            // 1. Profile switch passes allowTunReplacement = false through admission into runStart.
            admission.onStartIntent(
                profileId = "p1",
                expectedConfigDigest = null,
                startId = 1,
                commandId = 10L,
                receivedNs = 1L,
                allowTunReplacement = false,
            )
            withTimeout(5_000) { firstStarted.await() }
            assertEquals(listOf(false), capturedFlags)

            // 2. STOP supersedes pending START even while START is awaiting verification.
            latestDiskCmd = VpnCommandRecord(isStop = false, id = 20L)
            admission.onStartIntent(
                profileId = "p1",
                expectedConfigDigest = null,
                startId = 2,
                commandId = 20L,
                receivedNs = 2L,
                allowTunReplacement = true,
            )
            latestDiskCmd = VpnCommandRecord(isStop = true, id = 30L)
            admission.onStopIntent(startId = 3, commandId = 30L)
            verifyGate.complete(Unit)
            assertEquals("ACTION_STOP", withTimeout(5_000) { stopRan.await() })
            assertEquals("Superseded START must not execute after STOP", listOf(false), capturedFlags)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun vpnStartCoordinatorPassesAllowTunReplacementToValidationAndDispatch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val validationFlags = CopyOnWriteArrayList<Boolean>()
            val dispatchFlags = CopyOnWriteArrayList<Boolean>()
            val done = CompletableDeferred<Unit>()
            val coordinator = VpnStartCoordinator(
                scope = scope,
                ioDispatcher = Dispatchers.Default,
                captureStopStamp = { VpnStartStamp(0L, 0L, 1L) },
                isStopStampCurrent = { true },
                subscribeStop = { { } },
                currentVpnState = { VpnConnectionState.RUNNING },
                cancelAutoSelection = {},
                currentAutomaticStart = { null },
                finishAutomaticStart = { true },
                awaitSaved = { true },
                validateTunPolicy = { error("validateTunPolicyWithOptions must be used") },
                validateTunPolicyWithOptions = { allow ->
                    validationFlags += allow
                    Result.success(Unit)
                },
                hasNotificationPermission = { true },
                needsVpnPrepare = { false },
                launchNotificationPermission = {},
                launchVpnPermission = {},
                dispatchStart = { _, _, _, _ -> error("dispatchStartWithOptions must be used") },
                dispatchStartWithOptions = { _, _, _, allow, _ ->
                    dispatchFlags += allow
                    done.complete(Unit)
                    VpnStartDispatchResult.Dispatched(42L)
                },
            )
            coordinator.start(profileId = "p2", allowTunReplacement = false)
            withTimeout(5_000) { done.await() }
            assertEquals(listOf(false), validationFlags)
            assertEquals(listOf(false), dispatchFlags)
            coordinator.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retirementDefersCloseViaFallbackWhenNewInterfaceNameIsUnknown() {
        var scheduledTask: Runnable? = null
        var scheduledDelayMs = -1L
        var observerRegistered = false
        val coordinator = TunRetirementCoordinator<CountingFd>(
            fallbackTimeoutMs = 1_500L,
            scheduleFallback = { delayMs, task ->
                scheduledDelayMs = delayMs
                scheduledTask = task
                val cancel: () -> Unit = { scheduledTask = null }
                cancel
            },
            registerHandoverObserver = { _, _ ->
                observerRegistered = true
                val unregister: () -> Unit = {}
                unregister
            },
        )
        val oldFd = CountingFd("old-tun")
        coordinator.retire(oldFd, newInterfaceName = null, kind = TunReplacementKind.APP_RULES)
        assertEquals(0, oldFd.closeCount.get())
        assertTrue(coordinator.hasPending)
        assertFalse(observerRegistered)
        assertEquals(1_500L, scheduledDelayMs)

        scheduledTask?.run()
        assertEquals(1, oldFd.closeCount.get())
        assertFalse(coordinator.hasPending)
    }

    @Test
    fun retirementWithNullInterfaceStillClosesImmediatelyOnCloseAllNow() {
        var cancelled = false
        val coordinator = TunRetirementCoordinator<CountingFd>(
            fallbackTimeoutMs = 1_500L,
            scheduleFallback = { _, _ -> { cancelled = true } },
        )
        val oldFd = CountingFd("old-tun-stop")
        coordinator.retire(oldFd, newInterfaceName = "   ", kind = TunReplacementKind.LINK_PROPERTIES)
        assertEquals(0, oldFd.closeCount.get())
        coordinator.closeAllNow()
        assertTrue(cancelled)
        assertEquals(1, oldFd.closeCount.get())
        assertFalse(coordinator.hasPending)
    }
}
