package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AdaptiveWorkerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleProfile(id: String = "P2") = VpnProfile(
        id = id,
        name = "Test",
        protocol = ProfileProtocol.VLESS,
        address = "entry.example",
        port = 443,
        rawUri = "vless://11111111-1111-1111-1111-111111111111@entry.example:443?encryption=none&security=tls&sni=entry.example&type=tcp#Test",
        configJson = """{"protocol":"vless"}""",
    )

    private fun validRequest(
        requestId: Long = 1L,
        strategyId: StrategyId = StrategyId.BASE,
        expiresElapsedMs: Long = 10_000L,
        addressBytes: ByteArray? = null,
    ): ProbeRunRequest {
        val nonce = ProbeDigest.generateNonce()
        val profile = sampleProfile()
        val settings = AppSettings()
        return ProbeRunRequest(
            protocolVersion = ProbeProtocol.VERSION,
            requestId = requestId,
            profileId = profile.id,
            strategyId = strategyId,
            expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, profile),
            settingsDigest = ProbeDigest.settingsDigest(nonce, settings),
            nonce = nonce,
            networkHandle = 42L,
            expiresElapsedMs = expiresElapsedMs,
            addressBytes = addressBytes,
        )
    }

    @Test
    fun sendingUidValidationRejectsForeignAndNegativeUids() {
        assertTrue(ProbeProtocol.isSendingUidAllowed(10234, 10234))
        assertFalse(ProbeProtocol.isSendingUidAllowed(10235, 10234))
        assertFalse(ProbeProtocol.isSendingUidAllowed(-1, 10234))
        assertFalse(ProbeProtocol.isSendingUidAllowed(0, 10234))
    }

    @Test
    fun runRequestValidationEnforcesVersionSizeAddressAndExpiry() {
        val base = validRequest(expiresElapsedMs = 5_000L)
        assertNull(ProbeProtocol.validateRunRequest(base, nowElapsedMs = 1_000L))
        assertEquals("expired", ProbeProtocol.validateRunRequest(base, nowElapsedMs = 5_000L))
        assertEquals("bad_version", ProbeProtocol.validateRunRequest(base.copy(protocolVersion = 2), 1_000L))
        assertEquals("bad_request_id", ProbeProtocol.validateRunRequest(base.copy(requestId = 0L), 1_000L))
        assertEquals("unexpected_address", ProbeProtocol.validateRunRequest(base.copy(addressBytes = ByteArray(4)), 1_000L))

        val dnsV4 = validRequest(strategyId = StrategyId.DNS_V4, addressBytes = byteArrayOf(1, 1, 1, 1))
        assertNull(ProbeProtocol.validateRunRequest(dnsV4, 1_000L))
        assertEquals("bad_address_v4", ProbeProtocol.validateRunRequest(dnsV4.copy(addressBytes = ByteArray(16)), 1_000L))

        val dnsV6 = validRequest(strategyId = StrategyId.DNS_V6, addressBytes = ByteArray(16))
        assertNull(ProbeProtocol.validateRunRequest(dnsV6, 1_000L))
        assertEquals("bad_address_v6", ProbeProtocol.validateRunRequest(dnsV6.copy(addressBytes = ByteArray(4)), 1_000L))

        // No secrets in toString()
        val str = base.toString()
        assertFalse(str.contains(base.expectedConfigDigest))
        assertFalse(str.contains(base.nonce))
    }

    @Test
    fun probeDigestIsDeterministicAcrossCallsAndSensitiveToChanges() {
        val nonce = ProbeDigest.generateNonce()
        val p1 = sampleProfile("P2")
        val p2 = p1.copy(port = 8443)
        val s1 = AppSettings()
        val s2 = s1.copy(dnsServer = "9.9.9.9")

        assertEquals(ProbeDigest.profileConfigDigest(nonce, p1), ProbeDigest.profileConfigDigest(nonce, p1))
        assertNotEquals(ProbeDigest.profileConfigDigest(nonce, p1), ProbeDigest.profileConfigDigest(nonce, p2))
        assertEquals(ProbeDigest.settingsDigest(nonce, s1), ProbeDigest.settingsDigest(nonce, s1))
        assertNotEquals(ProbeDigest.settingsDigest(nonce, s1), ProbeDigest.settingsDigest(nonce, s2))
    }

    @Test
    fun nativeWatchdogKillsOnlyExpectedWorkerProcessWhenStillArmed() {
        val killed = CountDownLatch(1)
        val watchdog = NativeWatchdog(
            expectedProcessSuffix = ":adaptive0",
            processNameProvider = { "com.mirage.vpn:adaptive0" },
            nowElapsedMs = { System.nanoTime() / 1_000_000L },
            onKillSelf = { killed.countDown() },
        )
        try {
            watchdog.arm(requestId = 7L, timeoutMs = 120L)
            assertTrue("Watchdog should fire for :adaptive0", killed.await(1_000L, TimeUnit.MILLISECONDS))
        } finally {
            watchdog.shutdown()
        }

        // Must NEVER kill main or :vpn process even if armed and expired
        val mainKilled = AtomicBoolean(false)
        val safeWatchdog = NativeWatchdog(
            expectedProcessSuffix = ":adaptive0",
            processNameProvider = { "com.mirage.vpn:vpn" },
            nowElapsedMs = { System.nanoTime() / 1_000_000L },
            onKillSelf = { mainKilled.set(true) },
        )
        try {
            safeWatchdog.arm(requestId = 8L, timeoutMs = 100L)
            Thread.sleep(250L)
            assertFalse("Watchdog must never kill :vpn", mainKilled.get())
        } finally {
            safeWatchdog.shutdown()
        }
    }

    @Test
    fun poolRespectsAdmissionBusySingleSlotCleanupFailureAnd100Repeats() = runBlocking {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val admission = ProbeAdmission(lockFile, Mutex())
        val dirty = AtomicBoolean(false)
        val runs = AtomicInteger(0)

        val backend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                runs.incrementAndGet()
                return ProbeDoneResponse(
                    requestId = request.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 50,
                    finishedElapsedMs = 200L,
                )
            }
            override fun hasUnconfirmedCleanup(): Boolean = dirty.get()
            override fun close() {}
        }

        val pool = CandidateProbePool(admission, backend, nowElapsedMs = { 100L })

        // Held admission -> BUSY
        val manualLease = admission.tryAcquire()
        assertNotNull(manualLease)
        assertNull(pool.openWave())
        val busyRes = pool.runSingleXrayProbe(validRequest(1L))
        assertEquals(AdaptiveOutcome.BUSY, busyRes.outcome)
        assertEquals(0, runs.get())
        manualLease!!.close()

        // 100 consecutive runs succeed cleanly
        repeat(100) { i ->
            val res = pool.runSingleXrayProbe(validRequest((i + 1).toLong()))
            assertEquals(AdaptiveOutcome.VERIFIED, res.outcome)
        }
        assertEquals(100, runs.get())

        // Unconfirmed cleanup blocks new launches
        dirty.set(true)
        assertFalse(pool.isAllSlotsClean())
        assertNull(pool.openWave())
        val blocked = pool.runSingleXrayProbe(validRequest(200L))
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, blocked.outcome)
        assertEquals(100, runs.get())
    }

    @Test
    fun poolPropagatesCancellationAndPreventsConcurrentSlot0Overlap() = runBlocking {
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        val admission = ProbeAdmission(lockFile, Mutex())
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)

        val backend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
            }
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }

        val pool = CandidateProbePool(admission, backend, nowElapsedMs = { 100L })
        val wave = pool.openWave()!!
        try {
            val first = async { wave.runXray(validRequest(1L)) }
            started.await()
            val second = wave.runXray(validRequest(2L))
            assertEquals(AdaptiveOutcome.BUSY, second.outcome)
            first.cancelAndJoin()
            assertTrue(cancelled.get())
        } finally {
            wave.close()
        }
    }

    @Test
    fun watchdogShutdownWaitsForActiveJobCompletionWithoutBlocking() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val shutdownCalled = AtomicBoolean(false)
        val activeJob = async { gate.await() }

        shutdownWatchdogAfterJob(activeJob) { shutdownCalled.set(true) }
        assertFalse("Watchdog must remain armed while active job is still running", shutdownCalled.get())

        gate.complete(Unit)
        activeJob.await()
        assertTrue("Watchdog must shut down once active job completes", shutdownCalled.get())

        val immediateShutdown = AtomicBoolean(false)
        shutdownWatchdogAfterJob(null) { immediateShutdown.set(true) }
        assertTrue(immediateShutdown.get())
    }

    @Test
    fun concurrentProbePoolHolderCreatesSingleSharedInstance() = runBlocking {
        val dir = tempFolder.newFolder("concurrent-pool-holder")
        val creations = AtomicInteger(0)
        val holder = ProbePoolHolder {
            creations.incrementAndGet()
            CandidateProbePool(
                admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex()),
                xrayBackend = object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = error("unused")
                    override fun hasUnconfirmedCleanup(): Boolean = false
                    override fun close() {}
                },
                nowElapsedMs = { 100L },
            )
        }
        val barrier = CompletableDeferred<Unit>()
        val jobs = (1..8).map {
            async(kotlinx.coroutines.Dispatchers.Default) {
                barrier.await()
                holder.getOrCreate()
            }
        }
        barrier.complete(Unit)
        val instances = jobs.map { it.await() }
        assertEquals(1, creations.get())
        val first = instances.first()
        assertTrue(instances.all { it === first })
        holder.closeAndClear()
        assertNull(holder.getOrNull())
    }

    @Test
    fun probePoolHolderPreservesUnconfirmedCleanupAcrossRecreate() = runBlocking {
        val dir = tempFolder.newFolder("pool-holder-sticky-cleanup")
        val dirty = AtomicBoolean(true)
        val holder = ProbePoolHolder {
            CandidateProbePool(
                admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex()),
                xrayBackend = object : ProbeSlotBackend {
                    override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse =
                        ProbeDoneResponse(
                            requestId = request.requestId,
                            outcome = AdaptiveOutcome.VERIFIED,
                            actualEngine = EngineKind.XRAY,
                            elapsedBucket = 1,
                            finishedElapsedMs = 100L,
                        )
                    override fun hasUnconfirmedCleanup(): Boolean = dirty.get()
                    override fun close() {}
                },
                nowElapsedMs = { 100L },
            )
        }
        val first = holder.getOrCreate()
        assertTrue(first.hasUnconfirmedCleanup())
        holder.closeAndClear()

        // Recreating the pool must not bypass previously observed unconfirmed cleanup.
        dirty.set(false)
        val recreated = holder.getOrCreate()
        assertTrue(
            "Recreated pool must inherit unconfirmed cleanup state",
            recreated.hasUnconfirmedCleanup(),
        )
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, recreated.runSingleXrayProbe(validRequest(1L)).outcome)
        holder.closeAndClear()
    }

    private class ManualQueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(queue) { queue.addLast(block) }
        }

        fun runAll() {
            while (true) {
                val next = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() } ?: break
                next.run()
            }
        }
    }

    private class RecordingReplyTarget(
        private val linkSucceeds: Boolean = true,
    ) : ProbeReplyTarget {
        val responses = CopyOnWriteArrayList<ProbeDoneResponse>()
        val unlinkCount = AtomicInteger(0)
        private val deathCallback = AtomicReference<(() -> Unit)?>(null)

        override fun sendDone(response: ProbeDoneResponse) {
            responses.add(response)
        }

        override fun linkToDeath(onDied: () -> Unit): AutoCloseable? {
            if (!linkSucceeds) return null
            deathCallback.set(onDied)
            return AutoCloseable { unlinkCount.incrementAndGet() }
        }

        fun triggerParentDeath() {
            deathCallback.get()?.invoke()
        }
    }

    @Test
    fun d19_earlyCancelUnbindDestroyAndParentDeathBeforeBodyStarts() {
        val manual = ManualQueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + manual)
        val bodyEntries = AtomicInteger(0)
        val disarmed = CopyOnWriteArrayList<Long>()
        val cleanupFailedFlag = AtomicBoolean(false)
        val worker = AdaptiveProbeWorker(
            scope = scope,
            dispatcher = manual,
            nowElapsedMs = { 1_000L },
            isCleanupFailed = { cleanupFailedFlag.get() },
            onDisarmWatchdog = { disarmed.add(it) },
            runProbe = { req, _ ->
                bodyEntries.incrementAndGet()
                ProbeDoneResponse(
                    requestId = req.requestId,
                    outcome = AdaptiveOutcome.VERIFIED,
                    actualEngine = EngineKind.XRAY,
                    elapsedBucket = 1,
                    finishedElapsedMs = 1_100L,
                )
            },
        )

        try {
            // 1. RUN(1) queued on paused dispatcher -> CANCEL(1) before body starts
            val reply1 = RecordingReplyTarget()
            worker.handleRun(validRequest(1L), reply1)
            assertEquals(1L, worker.activeRequestIdOrNull())
            worker.handleCancel(1L)
            worker.handleCancel(1L) // duplicate cancel is safe
            assertNull("activeRequestId must clear on early cancel before body starts", worker.activeRequestIdOrNull())
            assertEquals(1, reply1.responses.size)
            assertEquals(AdaptiveOutcome.CANCELLED, reply1.responses.single().outcome)
            assertEquals(1, reply1.unlinkCount.get())
            assertEquals(listOf(1L), disarmed)
            manual.runAll()
            assertEquals(0, bodyEntries.get())
            assertEquals("DONE must not duplicate after dispatcher drains", 1, reply1.responses.size)

            // 2. Subsequent normal RUN(2) succeeds after early cancel
            val reply2 = RecordingReplyTarget()
            worker.handleRun(validRequest(2L), reply2)
            assertEquals(2L, worker.activeRequestIdOrNull())
            manual.runAll()
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(1, bodyEntries.get())
            assertEquals(1, reply2.responses.size)
            assertEquals(AdaptiveOutcome.VERIFIED, reply2.responses.single().outcome)
            assertEquals(1, reply2.unlinkCount.get())

            // 3. Early cancel with cleanupFailed=true must NOT report false CANCELLED
            cleanupFailedFlag.set(true)
            val reply3 = RecordingReplyTarget()
            worker.handleRun(validRequest(3L), reply3)
            worker.handleCancel(3L)
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(1, reply3.responses.size)
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, reply3.responses.single().outcome)
            cleanupFailedFlag.set(false)

            // 4. Unbind (cancelActive) before body starts clears activeRequestId and notifies once
            val reply4 = RecordingReplyTarget()
            worker.handleRun(validRequest(4L), reply4)
            worker.cancelActive("Service unbound")
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(1, reply4.responses.size)
            assertEquals(AdaptiveOutcome.CANCELLED, reply4.responses.single().outcome)
            assertEquals(1, reply4.unlinkCount.get())

            // 5. Parent binder dies before body starts -> clears activeRequestId, sends 0 DONE, accepts next RUN
            val reply5 = RecordingReplyTarget()
            worker.handleRun(validRequest(5L), reply5)
            reply5.triggerParentDeath()
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(0, reply5.responses.size)
            assertEquals(1, reply5.unlinkCount.get())

            // 6. Parent binder already dead at linkToDeath -> clears activeRequestId, sends 0 DONE
            val reply6 = RecordingReplyTarget(linkSucceeds = false)
            worker.handleRun(validRequest(6L), reply6)
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(0, reply6.responses.size)

            // 7. Destroy before body starts clears activeRequestId and rejects subsequent RUN
            val reply7 = RecordingReplyTarget()
            worker.handleRun(validRequest(7L), reply7)
            worker.destroy()
            assertNull(worker.activeRequestIdOrNull())
            assertEquals(1, reply7.responses.size)
            val reply8 = RecordingReplyTarget()
            worker.handleRun(validRequest(8L), reply8)
            assertEquals(1, reply8.responses.size)
            assertEquals(AdaptiveOutcome.LOCAL, reply8.responses.single().outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun d19_inFlightCancelWaitsForDelayedFinallyAndEmitsSingleDone() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val releaseFinally = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val watchdogShutdown = AtomicBoolean(false)
        val worker = AdaptiveProbeWorker(
            scope = scope,
            dispatcher = Dispatchers.Default,
            nowElapsedMs = { 2_000L },
            isCleanupFailed = { false },
            onDisarmWatchdog = {},
            runProbe = { _, _ ->
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        releaseFinally.await()
                    }
                }
            },
        )
        try {
            val reply = RecordingReplyTarget()
            worker.handleRun(validRequest(10L), reply)
            entered.await()

            val jobToWatch = worker.destroy()
            shutdownWatchdogAfterJob(jobToWatch) { watchdogShutdown.set(true) }

            // While finally is still running, activeRequestId must remain held and watchdog must stay armed.
            assertEquals(10L, worker.activeRequestIdOrNull())
            assertFalse(watchdogShutdown.get())
            assertEquals(0, reply.responses.size)

            releaseFinally.complete(Unit)
            jobToWatch?.join()

            assertNull(worker.activeRequestIdOrNull())
            assertTrue(watchdogShutdown.get())
            assertEquals("Exactly one DONE must be emitted", 1, reply.responses.size)
            assertEquals(AdaptiveOutcome.CANCELLED, reply.responses.single().outcome)
            assertEquals(1, reply.unlinkCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun k05_boundBackendDistinguishesBeforeRunBinderDeathDisconnectAndTimeout() = runBlocking {
        // Case 1: onNullBinding / onBindingDied before RUN -> work never started -> clean LOCAL, single unbind
        run {
            val unbinds = AtomicInteger(0)
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onNullBinding()
                    return AutoCloseable { unbinds.incrementAndGet() }
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 150L)
            val res = backend.executeXray(validRequest(1L))
            assertEquals(AdaptiveOutcome.LOCAL, res.outcome)
            assertFalse(backend.hasUnconfirmedCleanup())
            assertEquals(1, unbinds.get())
        }

        // Case 2: onBindingDied before onConnected -> work never started -> clean LOCAL
        run {
            val unbinds = AtomicInteger(0)
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onBindingDied()
                    return AutoCloseable { unbinds.incrementAndGet() }
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 150L)
            val res = backend.executeXray(validRequest(2L))
            assertEquals(AdaptiveOutcome.LOCAL, res.outcome)
            assertFalse(backend.hasUnconfirmedCleanup())
            assertEquals(1, unbinds.get())
        }

        // Case 3: onServiceDisconnected AFTER RUN without DeathRecipient -> unknown state -> CLEANUP_FAILED
        run {
            val unbinds = AtomicInteger(0)
            val unlinks = AtomicInteger(0)
            val cancelSent = AtomicInteger(0)
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable =
                                AutoCloseable { unlinks.incrementAndGet() }

                            override fun sendRun(request: ProbeRunRequest) {
                                // Disconnect after RUN without firing DeathRecipient
                                callbacks.onServiceDisconnected()
                                callbacks.onServiceDisconnected() // duplicate disconnect
                            }

                            override fun sendCancel(requestId: Long) {
                                cancelSent.incrementAndGet()
                                throw RuntimeException("Channel broken")
                            }
                        },
                    )
                    return AutoCloseable { unbinds.incrementAndGet() }
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 80L)
            val res = backend.executeXray(validRequest(3L))
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res.outcome)
            assertTrue("Disconnect without DeathRecipient must mark unconfirmed cleanup", backend.hasUnconfirmedCleanup())
            assertEquals(1, cancelSent.get())
            assertEquals(1, unlinks.get())
            assertEquals(1, unbinds.get())
            // Next request is immediately blocked by unconfirmed cleanup
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, backend.executeXray(validRequest(4L)).outcome)
        }

        // Case 4: DeathRecipient on bound IBinder AFTER RUN -> confirmed worker death -> clean LOCAL
        run {
            val unbinds = AtomicInteger(0)
            val unlinks = AtomicInteger(0)
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    var onDiedCb: (() -> Unit)? = null
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable {
                                onDiedCb = onDied
                                return AutoCloseable { unlinks.incrementAndGet() }
                            }

                            override fun sendRun(request: ProbeRunRequest) {
                                onDiedCb?.invoke()
                            }

                            override fun sendCancel(requestId: Long) {}
                        },
                    )
                    return AutoCloseable { unbinds.incrementAndGet() }
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 150L)
            val res = backend.executeXray(validRequest(5L))
            assertEquals(AdaptiveOutcome.LOCAL, res.outcome)
            assertFalse("Confirmed DeathRecipient proves worker process died cleanly", backend.hasUnconfirmedCleanup())
            assertEquals(1, unlinks.get())
            assertEquals(1, unbinds.get())
        }

        // Case 5: sendRun throws WITHOUT DeathRecipient -> unknown state -> CLEANUP_FAILED
        run {
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                            override fun sendRun(request: ProbeRunRequest) {
                                throw RuntimeException("Transaction failed")
                            }
                            override fun sendCancel(requestId: Long) {}
                        },
                    )
                    return AutoCloseable {}
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 80L)
            val res = backend.executeXray(validRequest(6L))
            assertEquals(AdaptiveOutcome.CLEANUP_FAILED, res.outcome)
            assertTrue(backend.hasUnconfirmedCleanup())
        }

        // Case 6: onServiceDisconnected after RUN, wrong requestId DONE ignored, then matching DONE confirms cleanup
        run {
            val transport = object : ProbeBinderTransport {
                override fun bind(callbacks: ProbeBinderCallbacks): AutoCloseable {
                    callbacks.onConnected(
                        object : ProbeBoundEndpoint {
                            override fun linkToDeath(onDied: () -> Unit): AutoCloseable = AutoCloseable {}
                            override fun sendRun(request: ProbeRunRequest) {
                                callbacks.onServiceDisconnected()
                            }
                            override fun sendCancel(requestId: Long) {
                                // Foreign requestId must be ignored
                                callbacks.onDone(
                                    ProbeDoneResponse(
                                        requestId = requestId + 99L,
                                        outcome = AdaptiveOutcome.VERIFIED,
                                        actualEngine = EngineKind.XRAY,
                                        elapsedBucket = 1,
                                        finishedElapsedMs = 150L,
                                    ),
                                )
                                // Matching requestId confirms cleanup
                                callbacks.onDone(
                                    ProbeDoneResponse(
                                        requestId = requestId,
                                        outcome = AdaptiveOutcome.CANCELLED,
                                        actualEngine = null,
                                        elapsedBucket = 1,
                                        finishedElapsedMs = 160L,
                                    ),
                                )
                            }
                        },
                    )
                    return AutoCloseable {}
                }
            }
            val backend = BoundProbeSlotBackend(transport, nowElapsedMs = { 100L }, bindTimeoutMs = 500L, cleanupTimeoutMs = 150L)
            val res = backend.executeXray(validRequest(7L))
            assertEquals(AdaptiveOutcome.CANCELLED, res.outcome)
            assertFalse(backend.hasUnconfirmedCleanup())
        }
    }
}
