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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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
}
