package com.mirage.vpn.adaptive

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.Hysteria2ConfigHelper
import com.mirage.vpn.core.NativeCandidateProbe
import com.mirage.vpn.core.NativeProbePhase
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.closeProcessStreams
import com.mirage.vpn.core.createHy2ProbeConfigFile
import com.mirage.vpn.core.hy2Directory
import com.mirage.vpn.core.hy2GuardFile
import com.mirage.vpn.core.sweepStaleHy2ProbeFiles
import com.mirage.vpn.core.terminateProcess
import com.mirage.vpn.data.AdaptiveFeatures
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Instrumented ARM64 checks for `NativeCandidateProbe` and `libhy2guard.so` (D7 SIGKILL acceptance).
 *
 * All checks run strictly on `com.mirage.vpn.isolated` with `AdaptiveFeatures.automaticNativeHy2Enabled == false`.
 */
class AdaptiveNativeProbeInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun testHy2RawConfig(): String =
        """{"server":"127.0.0.1:1","auth":"test-auth","tls":{"sni":"entry.example"},"obfs":{"type":"gecko","gecko":{"password":"long-gecko-password"}}}"""

    private fun allocateFreePort(): Int {
        val local = InetAddress.getByName("127.0.0.1")
        repeat(10) {
            ServerSocket(0, 1, local).use { tcp ->
                try {
                    DatagramSocket(tcp.localPort, local).use { return tcp.localPort }
                } catch (_: Exception) {
                    // Retry if UDP port is busy
                }
            }
        }
        error("No free TCP/UDP port on 127.0.0.1")
    }

    private fun canBindTcpAndUdp(port: Int): Boolean {
        val local = InetAddress.getByName("127.0.0.1")
        return runCatching {
            ServerSocket().use { tcp ->
                tcp.reuseAddress = true
                tcp.bind(java.net.InetSocketAddress(local, port), 1)
                DatagramSocket(port, local).use { true }
            }
        }.getOrDefault(false)
    }

    private fun listOwnHy2AndGuardPids(): Map<Int, String> {
        val result = linkedMapOf<Int, String>()
        val procDirs = File("/proc").listFiles() ?: return result
        for (entry in procDirs) {
            val pid = entry.name.toIntOrNull() ?: continue
            val stat = runCatching { File(entry, "stat").readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val rparen = stat.lastIndexOf(')')
            if (rparen >= 0 && rparen + 2 < stat.length) {
                val state = stat[rparen + 2]
                if (state == 'Z' || state == 'X') continue
            }
            val rawCmdline = runCatching { File(entry, "cmdline").readBytes() }.getOrNull() ?: continue
            val nulIdx = rawCmdline.indexOf(0.toByte())
            val argv0 = if (nulIdx >= 0) {
                String(rawCmdline, 0, nulIdx, Charsets.UTF_8)
            } else {
                String(rawCmdline, Charsets.UTF_8)
            }
            val exeTarget = runCatching { Os.readlink(File(entry, "exe").absolutePath) }.getOrDefault("")
            if (argv0.endsWith("/libhysteria2.so") ||
                argv0 == "libhysteria2.so" ||
                argv0.endsWith("/libhy2guard.so") ||
                argv0 == "libhy2guard.so" ||
                exeTarget.endsWith("/libhysteria2.so") ||
                exeTarget.endsWith("/libhy2guard.so")
            ) {
                val cmdline = String(rawCmdline, Charsets.UTF_8).replace('\u0000', ' ').trim()
                result[pid] = cmdline
            }
        }
        return result
    }

    private fun countOpenPipeFds(): Int {
        val fdDir = File("/proc/self/fd")
        val entries = fdDir.listFiles() ?: return 0
        var count = 0
        for (entry in entries) {
            val target = runCatching { Os.readlink(entry.absolutePath) }.getOrDefault("")
            if (target.startsWith("pipe:[")) count++
        }
        return count
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            Thread.sleep(25L)
        }
        return condition()
    }

    private fun createFifo(path: File) {
        if (path.exists()) path.delete()
        val proc = ProcessBuilder("/system/bin/mkfifo", path.absolutePath)
            .redirectErrorStream(true)
            .start()
        try {
            assertTrue("mkfifo timed out", proc.waitFor(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertEquals("mkfifo failed for ${path.absolutePath}", 0, proc.exitValue())
        } finally {
            closeProcessStreams(proc)
        }
    }

    private data class SpawnedGuardedParent(
        val parentProcess: Process,
        val parentPid: Int,
        val guardPid: Int,
        val configFile: File,
        val fifoFile: File,
        val creds: SocksCredentials,
    )

    private fun spawnGuardedParent(
        hy2Bin: File,
        guardBin: File,
        prefix: String,
    ): SpawnedGuardedParent {
        val port = allocateFreePort()
        val creds = SocksCredentials.generate(port)
        val cfg = createHy2ProbeConfigFile(context.cacheDir, prefix)
        cfg.writeText(Hysteria2ConfigHelper.prepareConfig(testHy2RawConfig(), port, creds), Charsets.UTF_8)
        val fifo = File(context.cacheDir, "hy2-probes/${prefix}_${java.util.UUID.randomUUID()}.fifo")
        createFifo(fifo)

        val script = """
            fifo="${'$'}1"
            guard="${'$'}2"
            cfg="${'$'}3"
            hy2="${'$'}4"
            "${'$'}guard" --config "${'$'}cfg" --grace-ms 150 -- "${'$'}hy2" -c "${'$'}cfg" --disable-update-check client < "${'$'}fifo" >/dev/null 2>&1 &
            gpid=${'$'}!
            exec 3>"${'$'}fifo"
            echo "READY ${'$'}${'$'} ${'$'}gpid"
            read -r _unused
        """.trimIndent()

        val parentProc = ProcessBuilder(
            "/system/bin/sh",
            "-c",
            script,
            "d7-hy2-parent",
            fifo.absolutePath,
            guardBin.absolutePath,
            cfg.absolutePath,
            hy2Bin.absolutePath,
        ).redirectErrorStream(true).start()

        val readyLine = parentProc.inputStream.bufferedReader().readLine()
        assertNotNull("Disposable parent failed to report READY", readyLine)
        val parts = readyLine!!.trim().split(Regex("\\s+"))
        assertTrue("Unexpected READY line: '$readyLine'", parts.size == 3 && parts[0] == "READY")
        val parentPid = parts[1].toInt()
        val guardPid = parts[2].toInt()
        return SpawnedGuardedParent(
            parentProcess = parentProc,
            parentPid = parentPid,
            guardPid = guardPid,
            configFile = cfg,
            fifoFile = fifo,
            creds = creds,
        )
    }

    @Test
    fun nativeHy2ProbeCleansConfigFilesAndPreservesActiveVpnFile() = runBlocking {
        IsolatedStorageFixture.requireIsolated(context)
        assertFalse("Automatic native Hy2 must stay disabled", AdaptiveFeatures.automaticNativeHy2Enabled)

        val bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        assertTrue("libhysteria2.so must be packaged in nativeLibraryDir", bin.exists())
        val guard = hy2GuardFile(bin)
        assertNotNull("libhy2guard.so must be packaged next to libhysteria2.so", guard)

        val versionProc = ProcessBuilder(guard!!.absolutePath, "--version").redirectErrorStream(true).start()
        val guardVersion = try {
            val out = versionProc.inputStream.bufferedReader().readText().trim()
            assertTrue("libhy2guard.so --version timed out", versionProc.waitFor(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertEquals(0, versionProc.exitValue())
            out
        } finally {
            closeProcessStreams(versionProc)
        }
        assertEquals("hy2-guard/1", guardVersion)

        val activeDir = hy2Directory(context.cacheDir, probe = false)
        val activeSentinel = File(activeDir, "active.json")
        val sentinelContent = """{"sentinel":true,"synthetic":true}"""
        activeSentinel.writeText(sentinelContent)

        val probeDir = hy2Directory(context.cacheDir, probe = true)
        val probe = NativeCandidateProbe(ownerPrefix = "adaptive_test")
        try {
            // Invalid config -> REJECTED without spawning
            val invalid = probe.runTyped(
                binaryFile = bin,
                cacheDir = context.cacheDir,
                rawConfigJson = """{"server":"127.0.0.1:99999","auth":"secret"}""",
                totalTimeoutMs = 2_000L,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
            assertEquals(AdaptiveOutcome.REJECTED, invalid.outcome)

            // Valid Gecko syntax against unreachable localhost port -> must stop cleanly & delete temp file
            val gecko = probe.runTyped(
                binaryFile = bin,
                cacheDir = context.cacheDir,
                rawConfigJson = testHy2RawConfig(),
                totalTimeoutMs = 2_500L,
                socksTimeoutMs = 1_500L,
                httpTimeoutMs = 1_000L,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
            assertTrue(
                "Expected clean non-VERIFIED outcome, got ${gecko.outcome}",
                gecko.outcome != AdaptiveOutcome.VERIFIED && gecko.outcome != AdaptiveOutcome.CLEANUP_FAILED,
            )
            assertFalse(probe.hasPendingStops())
            val leftover = probeDir.listFiles()?.filter { it.name.startsWith("adaptive_test_") }.orEmpty()
            assertTrue("Expected no leftover probe config files, found $leftover", leftover.isEmpty())
            assertTrue(
                "Expected zero surviving Hy2/guard processes, found ${listOwnHy2AndGuardPids()}",
                waitUntil(1_000L) { listOwnHy2AndGuardPids().isEmpty() },
            )
            assertEquals(sentinelContent, activeSentinel.readText())
        } finally {
            activeSentinel.delete()
        }
    }

    @Test
    fun d7ManualEngineParentSigkillRemovesGuardClientConfigAndListener() {
        IsolatedStorageFixture.requireIsolated(context)
        assertTrue(listOwnHy2AndGuardPids().isEmpty())
        val dir = hy2Directory(context.cacheDir, probe = false)
        val before = dir.listFiles().orEmpty().toSet()
        val creds = SocksCredentials.generate(allocateFreePort())
        val connected = java.util.concurrent.CompletableFuture<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                connected.complete(service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(context, ManualHy2TestService::class.java)
            .putExtra("port", creds.port)
            .putExtra("user", creds.username)
            .putExtra("password", creds.password)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            val parent = connected.get(5, java.util.concurrent.TimeUnit.SECONDS)
            val ready = java.util.concurrent.CompletableFuture<Boolean>()
            val callback = Messenger(android.os.Handler(android.os.Looper.getMainLooper()) {
                ready.complete(it.what == 1)
                true
            })
            Messenger(parent).send(Message.obtain(null, 2).apply { replyTo = callback })
            assertTrue("Manual Hy2 startup failed", ready.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(waitUntil(5_000L) { runCatching { Socks5Client.checkReady(creds) }.isSuccess })
            val processes = listOwnHy2AndGuardPids().values
            val guard = processes.single { it.substringBefore(' ').endsWith("libhy2guard.so") }
            val config = File(guard.substringAfter(" --config ").substringBefore(' '))
            assertEquals(dir, config.parentFile)
            assertTrue(config.name.startsWith("active-") && config.extension == "json" && config !in before)
            assertTrue(processes.any { it.substringBefore(' ').endsWith("libhysteria2.so") && config.path in it })
            assertFalse("Config still present after authenticated startup", config.exists())
            Messenger(parent).send(Message.obtain(null, 1))
            assertTrue("Parent did not die", waitUntil(2_000L) { !parent.isBinderAlive })
            assertTrue("Guard or Hy2 survived", waitUntil(2_000L) { listOwnHy2AndGuardPids().isEmpty() })
            assertFalse("Config survived", config.exists())
            assertTrue("SOCKS port survived", waitUntil(2_000L) { canBindTcpAndUdp(creds.port) })
        } finally {
            context.unbindService(connection)
        }
    }

    @Test
    fun d7RawProcessBuilderReproducesOrphanedHy2OnParentSigkill() {
        IsolatedStorageFixture.requireIsolated(context)
        assertFalse("Automatic native Hy2 must stay disabled during reproduction", AdaptiveFeatures.automaticNativeHy2Enabled)

        val hy2Bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        assertTrue(hy2Bin.exists())

        val port = allocateFreePort()
        val creds = SocksCredentials.generate(port)
        val cfg = createHy2ProbeConfigFile(context.cacheDir, "d7_raw_repro")
        cfg.writeText(Hysteria2ConfigHelper.prepareConfig(testHy2RawConfig(), port, creds), Charsets.UTF_8)

        val script = """
            hy2="${'$'}1"
            cfg="${'$'}2"
            "${'$'}hy2" -c "${'$'}cfg" --disable-update-check client </dev/null >/dev/null 2>&1 &
            cpid=${'$'}!
            echo "READY ${'$'}${'$'} ${'$'}cpid"
            read -r _unused
        """.trimIndent()

        val parentProc = ProcessBuilder("/system/bin/sh", "-c", script, "d7-raw-parent", hy2Bin.absolutePath, cfg.absolutePath)
            .redirectErrorStream(true)
            .start()
        var childPid = -1
        try {
            val line = parentProc.inputStream.bufferedReader().readLine()
            assertNotNull(line)
            val parts = line!!.trim().split(Regex("\\s+"))
            assertTrue("Unexpected READY line: '$line'", parts.size == 3 && parts[0] == "READY")
            val parentPid = parts[1].toInt()
            childPid = parts[2].toInt()

            assertTrue(
                "Raw libhysteria2.so SOCKS5 listener did not become ready",
                waitUntil(2_500L) { runCatching { Socks5Client.checkReady(creds) }.isSuccess },
            )

            // Kill parent via SIGKILL (no finally runs).
            Os.kill(parentPid, OsConstants.SIGKILL)
            assertTrue("Parent did not exit after SIGKILL", parentProc.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS))

            // Give the kernel a short window to verify the unguarded child stays alive as an orphan.
            Thread.sleep(250L)
            assertTrue("Expected unguarded libhysteria2.so PID $childPid to survive parent SIGKILL", File("/proc/$childPid").exists())
            assertTrue(
                "Expected orphaned libhysteria2.so to still hold SOCKS5 listener on port $port",
                runCatching { Socks5Client.checkReady(creds) }.isSuccess,
            )
            assertTrue("Expected temp config file to remain on disk after parent SIGKILL", cfg.exists())
        } finally {
            if (childPid > 0) {
                runCatching { Os.kill(childPid, OsConstants.SIGKILL) }
                waitUntil(1_500L) { !File("/proc/$childPid").exists() }
            }
            runCatching { terminateProcess(parentProc, 0L) }
            runCatching { cfg.delete() }
            assertTrue("Cleanup after reproduction failed", waitUntil(1_500L) { listOwnHy2AndGuardPids().isEmpty() })
        }
    }

    @Test
    fun d7GuardedHy2ZeroOrphansFilesAndSocketsOnParentSigkillAcrossAllPhases() {
        IsolatedStorageFixture.requireIsolated(context)
        assertFalse("Automatic native Hy2 must stay disabled", AdaptiveFeatures.automaticNativeHy2Enabled)

        val hy2Bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        val guardBin = hy2GuardFile(hy2Bin)
        assertTrue(hy2Bin.exists())
        assertNotNull("libhy2guard.so must be packaged", guardBin)

        // Phase 1 & Phase 2: SIGKILL immediately and at multiple offsets inside listener creation window.
        val listenerWindowDelaysMs = listOf(0L, 10L, 30L, 60L)
        for ((idx, delayMs) in listenerWindowDelaysMs.withIndex()) {
            val spawned = spawnGuardedParent(hy2Bin, guardBin!!, "d7_win_$idx")
            try {
                if (delayMs > 0L) Thread.sleep(delayMs)
                Os.kill(spawned.parentPid, OsConstants.SIGKILL)
                assertTrue(
                    "Parent did not die after SIGKILL (delay=${delayMs}ms)",
                    spawned.parentProcess.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS),
                )
                assertTrue(
                    "Orphaned Hy2/guard survived parent SIGKILL at window delay=${delayMs}ms: ${listOwnHy2AndGuardPids()}",
                    waitUntil(2_000L) { listOwnHy2AndGuardPids().isEmpty() },
                )
                assertTrue(
                    "Temp config file survived parent SIGKILL at window delay=${delayMs}ms: ${spawned.configFile}",
                    waitUntil(1_000L) { !spawned.configFile.exists() },
                )
                assertTrue(
                    "SOCKS5 port ${spawned.creds.port} still occupied after parent SIGKILL at window delay=${delayMs}ms",
                    waitUntil(1_000L) { canBindTcpAndUdp(spawned.creds.port) },
                )
            } finally {
                runCatching { terminateProcess(spawned.parentProcess, 0L) }
                runCatching { spawned.fifoFile.delete() }
                runCatching { spawned.configFile.delete() }
            }
        }

        // Phase 3: SIGKILL after listener is confirmed ready (while SOCKS5 is actively serving).
        run {
            val spawned = spawnGuardedParent(hy2Bin, guardBin!!, "d7_ready")
            try {
                assertTrue(
                    "Guarded libhysteria2.so SOCKS5 listener did not become ready",
                    waitUntil(3_000L) { runCatching { Socks5Client.checkReady(spawned.creds) }.isSuccess },
                )
                Os.kill(spawned.parentPid, OsConstants.SIGKILL)
                assertTrue(spawned.parentProcess.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS))
                assertTrue(
                    "Orphaned Hy2/guard survived parent SIGKILL after listener ready: ${listOwnHy2AndGuardPids()}",
                    waitUntil(2_000L) { listOwnHy2AndGuardPids().isEmpty() },
                )
                assertTrue(
                    "Temp config file survived parent SIGKILL after listener ready",
                    waitUntil(1_000L) { !spawned.configFile.exists() },
                )
                assertTrue(
                    "SOCKS5 port ${spawned.creds.port} still occupied after parent SIGKILL at LISTENER_READY",
                    waitUntil(1_000L) { canBindTcpAndUdp(spawned.creds.port) },
                )
            } finally {
                runCatching { terminateProcess(spawned.parentProcess, 0L) }
                runCatching { spawned.fifoFile.delete() }
                runCatching { spawned.configFile.delete() }
            }
        }

        // Phase 4: SIGKILL parent mid-graceful shutdown (after SIGTERM sent to guard).
        run {
            val spawned = spawnGuardedParent(hy2Bin, guardBin!!, "d7_stop")
            try {
                assertTrue(
                    "Guarded libhysteria2.so SOCKS5 listener did not become ready",
                    waitUntil(3_000L) { runCatching { Socks5Client.checkReady(spawned.creds) }.isSuccess },
                )
                runCatching { Os.kill(spawned.guardPid, OsConstants.SIGTERM) }
                Os.kill(spawned.parentPid, OsConstants.SIGKILL)
                assertTrue(spawned.parentProcess.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS))
                assertTrue(
                    "Orphaned Hy2/guard survived parent SIGKILL during shutdown: ${listOwnHy2AndGuardPids()}",
                    waitUntil(2_000L) { listOwnHy2AndGuardPids().isEmpty() },
                )
                assertTrue(
                    "Temp config file survived parent SIGKILL during shutdown",
                    waitUntil(1_000L) { !spawned.configFile.exists() },
                )
                assertTrue(
                    "SOCKS5 port ${spawned.creds.port} still occupied after parent SIGKILL during shutdown",
                    waitUntil(1_000L) { canBindTcpAndUdp(spawned.creds.port) },
                )
            } finally {
                runCatching { terminateProcess(spawned.parentProcess, 0L) }
                runCatching { spawned.fifoFile.delete() }
                runCatching { spawned.configFile.delete() }
            }
        }

        // Phase 5: Direct SIGKILL on libhy2guard.so itself -> kernel PR_SET_PDEATHSIG(SIGKILL) kills libhysteria2.so,
        // and pre-retry stale-file sweep removes any unlinked-missed config file before next launch.
        run {
            val spawned = spawnGuardedParent(hy2Bin, guardBin!!, "d7_guard_kill")
            try {
                assertTrue(
                    "Guarded libhysteria2.so SOCKS5 listener did not become ready",
                    waitUntil(3_000L) { runCatching { Socks5Client.checkReady(spawned.creds) }.isSuccess },
                )
                Os.kill(spawned.guardPid, OsConstants.SIGKILL)
                assertTrue(
                    "libhysteria2.so survived direct SIGKILL of libhy2guard.so (PR_SET_PDEATHSIG failed): ${listOwnHy2AndGuardPids()}",
                    waitUntil(2_000L) { listOwnHy2AndGuardPids().isEmpty() },
                )
                assertTrue(
                    "SOCKS5 port ${spawned.creds.port} still occupied after direct SIGKILL of guard",
                    waitUntil(1_000L) { canBindTcpAndUdp(spawned.creds.port) },
                )
                Os.kill(spawned.parentPid, OsConstants.SIGKILL)
                assertTrue(spawned.parentProcess.waitFor(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS))
                // Pre-retry sweep must clean up any file left when guard itself was SIGKILLed.
                sweepStaleHy2ProbeFiles(context.cacheDir, ownerPrefix = "d7_guard_kill")
                assertFalse("Pre-retry sweep must delete stale file after guard SIGKILL", spawned.configFile.exists())
            } finally {
                runCatching { terminateProcess(spawned.parentProcess, 0L) }
                runCatching { spawned.fifoFile.delete() }
                runCatching { spawned.configFile.delete() }
            }
        }
    }

    @Test
    fun d7RepeatedNativeProbesAndListenerWindowCancellationsLeakZeroFdsFilesAndProcesses() = runBlocking {
        IsolatedStorageFixture.requireIsolated(context)
        assertFalse("Automatic native Hy2 must stay disabled", AdaptiveFeatures.automaticNativeHy2Enabled)

        val bin = File(context.applicationInfo.nativeLibraryDir, "libhysteria2.so")
        assertTrue(bin.exists())
        assertNotNull(hy2GuardFile(bin))

        val probeDir = hy2Directory(context.cacheDir, probe = true)
        val probe = NativeCandidateProbe(ownerPrefix = "d7_fd_check")

        // Warm up once so any one-time JVM/ART pipes are already accounted for.
        probe.runTyped(
            binaryFile = bin,
            cacheDir = context.cacheDir,
            rawConfigJson = testHy2RawConfig(),
            totalTimeoutMs = 2_000L,
            socksTimeoutMs = 1_500L,
            httpTimeoutMs = 500L,
            nowElapsedMs = SystemClock::elapsedRealtime,
        )
        assertTrue(waitUntil(1_500L) { listOwnHy2AndGuardPids().isEmpty() })
        val baselinePipeFds = countOpenPipeFds()

        // 3 normal runs + 3 cancellations right inside the PROCESS_STARTED (listener creation) window.
        repeat(3) {
            val res = probe.runTyped(
                binaryFile = bin,
                cacheDir = context.cacheDir,
                rawConfigJson = testHy2RawConfig(),
                totalTimeoutMs = 2_000L,
                socksTimeoutMs = 1_500L,
                httpTimeoutMs = 500L,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
            assertTrue("Unexpected cleanup failure: ${res.outcome}", res.outcome != AdaptiveOutcome.CLEANUP_FAILED)
        }

        repeat(3) {
            val started = CompletableDeferred<Unit>()
            val job = async {
                probe.runTyped(
                    binaryFile = bin,
                    cacheDir = context.cacheDir,
                    rawConfigJson = testHy2RawConfig(),
                    totalTimeoutMs = 4_000L,
                    socksTimeoutMs = 1_500L,
                    httpTimeoutMs = 1_000L,
                    nowElapsedMs = SystemClock::elapsedRealtime,
                    onPhase = { phase, _, _ ->
                        if (phase == NativeProbePhase.PROCESS_STARTED) {
                            started.complete(Unit)
                        }
                    },
                )
            }
            started.await()
            Thread.sleep(20L)
            job.cancelAndJoin()
        }

        assertFalse(probe.hasPendingStops())
        assertTrue(
            "Expected zero surviving Hy2/guard processes after repeated cycles: ${listOwnHy2AndGuardPids()}",
            waitUntil(1_500L) { listOwnHy2AndGuardPids().isEmpty() },
        )
        val leftover = probeDir.listFiles()?.filter { it.name.startsWith("d7_fd_check_") }.orEmpty()
        assertTrue("Expected zero leftover probe files, found $leftover", leftover.isEmpty())
        val afterPipeFds = countOpenPipeFds()
        assertEquals(
            "Pipe FD leak detected across repeated NativeCandidateProbe runs (before=$baselinePipeFds, after=$afterPipeFds)",
            baselinePipeFds,
            afterPipeFds,
        )
    }
}
