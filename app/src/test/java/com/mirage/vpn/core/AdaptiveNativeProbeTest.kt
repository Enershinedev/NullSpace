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
    fun concurrentWorkersKeepBothConfigsUntilLaunchAndCleanUp() = runBlocking {
        val probe = NativeCandidateProbe("ui")
        val binary = fakeBinary()
        val cache = tempFolder.newFolder()
        val ready = java.util.concurrent.CyclicBarrier(2)
        val workers = List(2) {
            async(kotlinx.coroutines.Dispatchers.IO) {
                probe.runTyped(
                    binary, cache, validHy2Config(),
                    startProcess = { _, file ->
                        ready.await(3, TimeUnit.SECONDS)
                        assertTrue(file.isFile)
                        FakeChildProcess()
                    },
                    checkSocksReady = {},
                    probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(88L), null, null, 100L, 188L) },
                )
            }
        }
        workers.forEach { assertEquals(AdaptiveOutcome.VERIFIED, it.await().outcome) }
        assertFalse(probe.hasPendingStops())
        assertTrue(cache.walk().none { it.isFile })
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
    fun revocationAfterConfigWritePreventsNativeLaunch() = runBlocking {
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        var stale = false
        var launches = 0
        var config: File? = null
        val result = probe.runTyped(
            binaryFile = fakeBinary(), cacheDir = tempFolder.root, rawConfigJson = validHy2Config(),
            onPhase = { phase, file, _ ->
                if (phase == NativeProbePhase.CONFIG_WRITTEN) {
                    config = file
                    stale = true
                }
            },
            requireDirectRoute = { if (stale) throw AdaptiveRouteStaleException() },
            startProcess = { _, _ -> launches++; FakeChildProcess() },
            checkSocksReady = {},
        )
        assertEquals(AdaptiveOutcome.STALE, result.outcome)
        assertEquals(0, launches)
        assertFalse(checkNotNull(config).exists())
        assertFalse(probe.hasPendingStops())
    }

    @Test
    fun deadlineAfterConfigWritePreventsNativeLaunch() = runBlocking {
        var now = 0L
        var launches = 0
        var config: File? = null
        val result = NativeCandidateProbe(ownerPrefix = "adaptive").runTyped(
            binaryFile = fakeBinary(), cacheDir = tempFolder.root, rawConfigJson = validHy2Config(),
            totalTimeoutMs = 8_000L, nowElapsedMs = { now },
            onPhase = { phase, file, _ ->
                if (phase == NativeProbePhase.CONFIG_WRITTEN) {
                    config = file
                    now = 8_000L
                }
            },
            startProcess = { _, _ -> launches++; FakeChildProcess() },
            checkSocksReady = {},
        )
        assertEquals(AdaptiveOutcome.TIMEOUT, result.outcome)
        assertEquals(0, launches)
        assertFalse(checkNotNull(config).exists())
    }

    @Test
    fun cancellationAfterConfigWritePreventsNativeLaunch() = runBlocking {
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        var launches = 0
        var config: File? = null
        val task = async {
            val job = checkNotNull(coroutineContext[kotlinx.coroutines.Job])
            probe.runTyped(
                binaryFile = fakeBinary(), cacheDir = tempFolder.root, rawConfigJson = validHy2Config(),
                onPhase = { phase, file, _ ->
                    if (phase == NativeProbePhase.CONFIG_WRITTEN) {
                        config = file
                        job.cancel()
                    }
                },
                startProcess = { _, _ -> launches++; FakeChildProcess() },
                checkSocksReady = {},
            )
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(0, launches)
        assertFalse(checkNotNull(config).exists())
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

    @Test
    fun buildHy2ProbeCommandUsesGuardWhenPresentAndFailsClosedWhenMissing() {
        val libDir = tempFolder.newFolder("native-libs")
        val bin = File(libDir, "libhysteria2.so").apply { writeText("hy2") }
        val cfg = File(tempFolder.root, "adaptive_p123_abc.json").apply { writeText("{}") }

        // Without libhy2guard.so, requireGuard=true must fail closed.
        assertFalse(isHy2GuardAvailable(bin))
        var threw = false
        try {
            buildHy2ProbeCommand(bin, cfg, requireGuard = true)
        } catch (_: Hy2GuardUnavailableException) {
            threw = true
        }
        assertTrue("Expected Hy2GuardUnavailableException when libhy2guard.so is missing", threw)

        // With libhy2guard.so present, command wraps libhysteria2.so with --config and --grace-ms.
        val guard = File(libDir, HY2_GUARD_LIB_NAME).apply { writeText("guard") }
        assertTrue(isHy2GuardAvailable(bin))
        val cmd = buildHy2ProbeCommand(bin, cfg, graceMs = 150L, requireGuard = true)
        assertEquals(
            listOf(
                guard.absolutePath,
                "--config",
                cfg.absolutePath,
                "--grace-ms",
                "150",
                "--",
                bin.absolutePath,
                "-c",
                cfg.absolutePath,
                "--disable-update-check",
                "client",
            ),
            cmd,
        )
    }

    @Test
    fun defaultStartProcessFailsClosedWithoutGuardAndLeavesNoConfigFile() = runBlocking {
        val libDir = tempFolder.newFolder("no-guard-libs")
        val bin = File(libDir, "libhysteria2.so").apply { writeText("hy2") }
        val cacheDir = tempFolder.newFolder("no-guard-cache")
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")

        val result = probe.runTyped(
            binaryFile = bin,
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
        )

        assertEquals(AdaptiveOutcome.LOCAL, result.outcome)
        assertFalse(probe.hasPendingStops())
        val leftover = File(cacheDir, "hy2-probes").listFiles().orEmpty()
        assertTrue("Expected zero leftover probe files on missing guard, found ${leftover.toList()}", leftover.isEmpty())
    }

    @Test
    fun poolRejectsAutomaticNativeHy2WhenGuardIsMissingEvenIfGateOverridden() = runBlocking {
        val libDir = tempFolder.newFolder("pool-no-guard")
        val bin = File(libDir, "libhysteria2.so").apply { writeText("hy2") }
        val dir = tempFolder.newFolder("pool-no-guard-cache")
        val admission = ProbeAdmission(File(dir, ProbeAdmission.LOCK_FILE_NAME), Mutex())
        val dummyBackend = object : ProbeSlotBackend {
            override suspend fun executeXray(request: ProbeRunRequest): ProbeDoneResponse = error("unused")
            override fun hasUnconfirmedCleanup(): Boolean = false
            override fun close() {}
        }
        val pool = CandidateProbePool(
            admission = admission,
            xrayBackend = dummyBackend,
            nativeProbe = NativeCandidateProbe("adaptive"),
            nativeHy2Allowed = { true },
            nowElapsedMs = { 100L },
        )

        val res = pool.runSingleNativeHy2Probe(
            requestId = 1L,
            binaryFile = bin,
            cacheDir = dir,
            rawConfigJson = validHy2Config("gecko"),
            expiresElapsedMs = 5_000L,
        )

        assertEquals(AdaptiveOutcome.REJECTED, res.outcome)
        assertEquals(EngineKind.NATIVE_HY2, res.actualEngine)
        assertFalse(res.slotAcquired)
        assertTrue(pool.isAllSlotsClean())
        pool.close()
    }

    @Test
    fun sweepsStaleDeadPidProbeFilesBeforeLaunchWhilePreservingActiveAndVpnFiles() = runBlocking {
        val cacheDir = tempFolder.newFolder("sweep-cache")
        val activeVpnFile = File(hy2Directory(cacheDir, probe = false), "active.json").apply {
            writeText("""{"vpn":true}""")
        }
        val probeDir = hy2Directory(cacheDir, probe = true)
        val deadOwnerFile = File(probeDir, "adaptive_p99991_dead.json").apply { writeText("{}") }
        val aliveForeignFile = File(probeDir, "adaptive_p77777_alive.json").apply { writeText("{}") }
        val otherOwnerFile = File(probeDir, "ui_p99992_other.json").apply { writeText("{}") }

        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        var deadExistedAtStart = true
        var aliveExistedAtStart = false
        var otherExistedAtStart = false

        val result = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
            startProcess = { _, _ ->
                deadExistedAtStart = deadOwnerFile.exists()
                aliveExistedAtStart = aliveForeignFile.exists()
                otherExistedAtStart = otherOwnerFile.exists()
                FakeChildProcess()
            },
            checkSocksReady = {},
            probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(20L), null, null, 10L, 30L) },
            isPidAlive = { pid -> pid == 77777L },
        )

        assertEquals(AdaptiveOutcome.VERIFIED, result.outcome)
        assertFalse("Dead-PID stale config for owner must be deleted before launch", deadExistedAtStart)
        assertTrue("Alive-PID config must not be deleted", aliveExistedAtStart)
        assertTrue("Different owner's file must not be touched by adaptive probe sweep", otherExistedAtStart)
        assertEquals("""{"vpn":true}""", activeVpnFile.readText())
    }

    @Test
    fun unconfirmedCleanupOnBindConflictBlocksRetryWithoutSpawningSecondChild() = runBlocking {
        val cacheDir = tempFolder.newFolder("bind-retry-cleanup")
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        val stuckChild = FakeChildProcess(exitsOnTerminate = false)
        var spawns = 0

        var openPortAttempts = 0
        val result = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
            startProcess = { _, _ ->
                spawns++
                stuckChild
            },
            checkSocksReady = {},
            probeRound = { _, _ ->
                throw java.net.BindException("SOCKS5: EADDRINUSE")
            },
            openPort = { start ->
                withSocksPort(start = { auth ->
                    openPortAttempts++
                    start(auth)
                })
            },
            terminate = { proc, grace -> terminateProcess(proc, grace) },
        )

        assertEquals(AdaptiveOutcome.CLEANUP_FAILED, result.outcome)
        assertEquals("withSocksPort must enter retry and abort before spawning a second child", 2, openPortAttempts)
        assertEquals("Must never spawn retry child while prior stop is unconfirmed", 1, spawns)
        assertTrue(probe.hasPendingStops())

        stuckChild.forceExit()
        assertTrue(probe.retryPendingStops())
        assertFalse(probe.hasPendingStops())
        assertTrue(File(cacheDir, "hy2-probes").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun runTypedClosesAllProcessStreamsEvenOnNormalCompletionAndError() = runBlocking {
        val cacheDir = tempFolder.newFolder("streams-close")
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive")
        val stdinClosed = AtomicBoolean(false)
        val stdoutClosed = AtomicBoolean(false)
        val stderrClosed = AtomicBoolean(false)

        val trackedProc = object : Process() {
            private val alive = AtomicBoolean(true)
            override fun getOutputStream() = object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() { stdinClosed.set(true) }
            }
            override fun getInputStream() = object : InputStream() {
                override fun read(): Int = -1
                override fun close() { stdoutClosed.set(true) }
            }
            override fun getErrorStream() = object : InputStream() {
                override fun read(): Int = -1
                override fun close() { stderrClosed.set(true) }
            }
            override fun waitFor(): Int = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive.get()
            override fun exitValue(): Int = 0
            override fun destroy() { alive.set(false) }
            override fun destroyForcibly(): Process { alive.set(false); return this }
            override fun isAlive(): Boolean = alive.get()
        }

        val res = probe.runTyped(
            binaryFile = fakeBinary(),
            cacheDir = cacheDir,
            rawConfigJson = validHy2Config(),
            startProcess = { _, _ -> trackedProc },
            checkSocksReady = {},
            probeRound = { _, _ -> ProbeRoundResult(ActiveProbe.success(15L), null, null, 1L, 16L) },
        )

        assertEquals(AdaptiveOutcome.VERIFIED, res.outcome)
        assertTrue("stdin must be closed", stdinClosed.get())
        assertTrue("stdout must be closed", stdoutClosed.get())
        assertTrue("stderr must be closed", stderrClosed.get())
    }
}
