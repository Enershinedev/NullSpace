package com.mirage.vpn.core

import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.ProbeDoneResponse
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import com.mirage.vpn.vpn.adaptive.ProbeSlotBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AdaptiveNativeProbeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeChildProcess(
        stdoutText: String = "",
        private val exitsImmediately: Boolean = false,
        private val exitsOnTerminate: Boolean = true,
    ) : Process() {
        private val input = ByteArrayInputStream(stdoutText.toByteArray(Charsets.UTF_8))
        private val alive = AtomicBoolean(!exitsImmediately)
        var lastGraceMs: Long = -1L

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            lastGraceMs = unit.toMillis(timeout)
            return !alive.get()
        }
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 1
        override fun destroy() {
            if (exitsOnTerminate) alive.set(false)
        }
        override fun destroyForcibly(): Process {
            if (exitsOnTerminate) alive.set(false)
            return this
        }
        override fun isAlive(): Boolean = alive.get()
        fun forceExit() {
            alive.set(false)
        }
    }

    private fun fakeBinary(): File = File(tempFolder.root, "libhysteria2.so").apply { writeText("stub") }

    private fun validHy2Config(obfs: String? = null): String = when (obfs) {
        "gecko" -> """{"server":"entry.example:443","auth":"secret-auth","tls":{"sni":"entry.example"},"obfs":{"type":"gecko","gecko":{"password":"long-gecko-password"}}}"""
        "salamander" -> """{"server":"entry.example:443","auth":"secret-auth","tls":{"sni":"entry.example"},"obfs":{"type":"salamander","salamander":{"password":"long-salamander-pw"}}}"""
        else -> """{"server":"entry.example:443","auth":"secret-auth","tls":{"sni":"entry.example"}}"""
    }

    @Test
    fun probeUsesSeparateDirectoryAndCredentialsAndDeletesFileImmediatelyAfterReady() = runBlocking {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val activeDir = hy2Directory(cacheDir, probe = false)
        val activeFile = File(activeDir, "active.json").apply { writeText("""{"active":true}""") }

        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        var createdConfigFile: File? = null
        var configExistedDuringHttpProbe = true
        var parsedUser = ""
        var parsedPass = ""

        val result = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config("gecko"),
            startProcess = { _, cfgFile ->
                createdConfigFile = cfgFile
                assertEquals("hy2-probes", cfgFile.parentFile?.name)
                assertTrue(cfgFile.name.startsWith("adaptive_"))
                val json = JSONObject(cfgFile.readText())
                val socks = json.getJSONObject("socks5")
                parsedUser = socks.getString("username")
                parsedPass = socks.getString("password")
                FakeChildProcess()
            },
            checkSocksReady = { auth ->
                assertEquals(auth.username, parsedUser)
                assertEquals(auth.password, parsedPass)
            },
            probeRound = { _, _ ->
                configExistedDuringHttpProbe = createdConfigFile?.exists() == true
                ProbeRoundResult(ActiveProbe.success(88L), null, null, 100L, 188L)
            },
        )

        assertEquals(AdaptiveOutcome.VERIFIED, result.outcome)
        assertFalse("Temp config must be deleted as soon as SOCKS listener is ready", configExistedDuringHttpProbe)
        assertFalse(createdConfigFile!!.exists())
        assertEquals("""{"active":true}""", activeFile.readText())
        assertFalse(probe.hasPendingStops())
    }

    @Test
    fun bindConflictRetriesWithDifferentPortAndCredentials() = runBlocking {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        val seenPorts = mutableListOf<Int>()
        val seenPasswords = mutableListOf<String>()
        val attempt = AtomicInteger(0)

        val result = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config("salamander"),
            startProcess = { _, cfgFile ->
                val socks = JSONObject(cfgFile.readText()).getJSONObject("socks5")
                seenPorts.add(socks.getString("listen").substringAfterLast(':').toInt())
                seenPasswords.add(socks.getString("password"))
                if (attempt.incrementAndGet() == 1) {
                    FakeChildProcess(stdoutText = "listen tcp 127.0.0.1:12345: bind: address already in use\n", exitsImmediately = true)
                } else {
                    FakeChildProcess()
                }
            },
            checkSocksReady = {},
            probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(55L), null, null, 10L, 65L) },
        )

        assertEquals(AdaptiveOutcome.VERIFIED, result.outcome)
        assertEquals(2, seenPorts.size)
        assertNotEquals(seenPorts[0], seenPorts[1])
        assertNotEquals(seenPasswords[0], seenPasswords[1])
        assertTrue(File(cacheDir, "hy2-probes").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun invalidConfigRejectedWithoutSpawningProcess() = runBlocking {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        var spawned = false

        val result = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = """{"server":"entry.example:99999","auth":"secret"}""",
            startProcess = { _, _ -> spawned = true; FakeChildProcess() },
        )

        assertEquals(AdaptiveOutcome.REJECTED, result.outcome)
        assertTrue(result.isConfigError)
        assertFalse(spawned)
    }

    @Test
    fun cancellationTerminatesChildWithGrace300AndDeletesConfigFile() = runBlocking {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        val started = CompletableDeferred<Unit>()
        var childRef: FakeChildProcess? = null
        var configFileRef: File? = null
        var terminateGraceMs = -1L

        val job = async {
            probe.runTyped(
                binaryFile = fakeBinary(),
                cacheDir = cacheDir,
                rawConfigJson = validHy2Config(),
                startProcess = { _, cfg ->
                    configFileRef = cfg
                    FakeChildProcess().also { childRef = it }
                },
                checkSocksReady = {},
                probeRound = { _, _ ->
                    started.complete(Unit)
                    awaitCancellation()
                },
                terminate = { proc, grace ->
                    terminateGraceMs = grace
                    terminateProcess(proc, grace)
                },
            )
        }

        started.await()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals(300L, terminateGraceMs)
        assertFalse(childRef!!.isAlive)
        assertFalse(configFileRef!!.exists())
        assertFalse(probe.hasPendingStops())
    }

    @Test
    fun unconfirmedChildStopBlocksSubsequentLaunchesUntilResolved() = runBlocking {
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        val stuckChild = FakeChildProcess(exitsOnTerminate = false)
        var spawns = 0

        val first = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
            startProcess = { _, _ -> spawns++; stuckChild },
            checkSocksReady = {},
            probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(40L), null, null, 10L, 50L) },
            terminate = { proc, grace -> terminateProcess(proc, grace) },
        )

        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, first.outcome)
        assertTrue(probe.hasPendingStops())
        assertEquals(1, spawns)

        // Second launch must be refused while child is still alive
        val second = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
            startProcess = { _, _ -> spawns++; FakeChildProcess() },
            terminate = { proc, grace -> terminateProcess(proc, grace) },
        )
        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, second.outcome)
        assertEquals(1, spawns)

        // Once the stuck process actually exits, retryPendingStops clears it
        stuckChild.forceExit()
        assertTrue(probe.retryPendingStops())
        assertFalse(probe.hasPendingStops())
    }

    @Test
    fun geckoAndEchRouteDirectlyToNativeAndAutomaticGateIsClosedByDefault() = runBlocking {
        assertFalse(
            "Automatic native Hy2 gate must stay closed until orphan-child cleanup is verified",
            AdaptiveFeatures.automaticNativeHy2Enabled,
        )

        val geckoProfile = VpnProfile(
            id = "hy-gecko",
            name = "Gecko",
            protocol = ProfileProtocol.HYSTERIA2,
            address = "entry.example",
            port = 443,
            rawUri = "hysteria2://secret-auth@entry.example:443?sni=entry.example&obfs=gecko&obfs-password=long-gecko-password",
            configJson = validHy2Config("gecko"),
        )
        val echProfile = VpnProfile(
            id = "hy-ech",
            name = "ECH",
            protocol = ProfileProtocol.HYSTERIA2,
            address = "entry.example",
            port = 443,
            rawUri = "hysteria2://secret-auth@entry.example:443?sni=entry.example&ech=AAAA",
            configJson = """{"server":"entry.example:443","auth":"secret-auth","tls":{"sni":"entry.example","ech":"AAAA"}}""",
        )
        val salamanderProfile = VpnProfile(
            id = "hy-sal",
            name = "Sal",
            protocol = ProfileProtocol.HYSTERIA2,
            address = "entry.example",
            port = 443,
            rawUri = "hysteria2://secret-auth@entry.example:443?sni=entry.example&obfs=salamander&obfs-password=long-salamander-pw",
            configJson = validHy2Config("salamander"),
        )

        val settings = AppSettings(hy2ViaXray = true)
        assertTrue(CandidateProbePool.shouldRouteDirectlyToNativeHy2(geckoProfile, settings))
        assertTrue(CandidateProbePool.shouldRouteDirectlyToNativeHy2(echProfile, settings))
        assertFalse(CandidateProbePool.shouldRouteDirectlyToNativeHy2(salamanderProfile, settings))

        // Pool rejects automatic native Hy2 by default without touching Xray backend
        val lockFile = File(tempFolder.root, ProbeAdmission.LOCK_FILE_NAME)
        var xrayCalls = 0
        val dummyBackend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse {
                xrayCalls++
                error("Xray backend must not be called for direct native Hy2")
            }
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val pool = CandidateProbePool(
            admission = ProbeAdmission(lockFile, Mutex()),
            xrayBackend = dummyBackend,
            nativeProbe = NativeCandidateProbe("adaptive"),
            nowElapsedMs = { 100L },
        )
        val res = pool.runSingleNativeHy2Probe(
            requestId = 1L,
            binaryFile = fakeBinary(),
            cacheDir = tempFolder.root,
            rawConfigJson = geckoProfile.configJson,
            expiresElapsedMs = 5_000L,
        )
        assertEquals(AdaptiveOutcome.REJECTED, res.outcome)
        assertEquals(EngineKind.NATIVE_HY2, res.actualEngine)
        assertEquals(0, xrayCalls)
    }

    @Test
    fun poolIsAllSlotsCleanReflectsActiveNativeProbeAndPendingStops() = runBlocking {
        assertFalse("Automatic native Hy2 must remain disabled", AdaptiveFeatures.automaticNativeHy2Enabled)
        val dir = tempFolder.newFolder("native-clean-check")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val nativeProbe = NativeCandidateProbe(ownerPrefix = "adaptive-test")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dummyBackend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = error("unused")
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackend = dummyBackend,
            nativeProbe = nativeProbe,
            nativeHy2Allowed = { true },
            nowElapsedMs = { 1_000L },
        )
        assertTrue(pool.isAllSlotsClean())
        val job = async {
            pool.runSingleNativeHy2Probe(
                requestId = 1L,
                binaryFile = fakeBinary(),
                cacheDir = dir,
                rawConfigJson = validHy2Config(),
                expiresElapsedMs = 60_000L,
                runner = { _, _ ->
                    entered.complete(Unit)
                    release.await()
                    NativeProbeTypedResult(AdaptiveOutcome.VERIFIED, elapsedMs = 50L, finishedElapsedMs = 1_050L)
                },
            )
        }
        entered.await()
        assertFalse("Active native slot must make isAllSlotsClean() false", pool.isAllSlotsClean())
        release.complete(Unit)
        assertEquals(AdaptiveOutcome.VERIFIED, job.await().outcome)
        assertTrue(pool.isAllSlotsClean())
        pool.close()
    }
}
