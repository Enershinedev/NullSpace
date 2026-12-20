package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.*
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LocalSocksTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun bindConflictRegeneratesPortAndCredentialsAfterCleanup() = runBlocking {
        var rollbacks = 0
        val tried = mutableListOf<SocksCredentials>()
        val auth = withSocksPort(rollback = { rollbacks++ }) {
            assertEquals(rollbacks, tried.size)
            tried.add(it)
            if (tried.size < 3) error("bind: address already in use")
            it
        }
        assertEquals(2, rollbacks)
        assertEquals(3, tried.map { it.port }.distinct().size)
        assertEquals(3, tried.map { it.password }.distinct().size)
        assertEquals(tried.last(), auth)
    }

    @Test fun retryIsBoundedAndNeverSwallowsStopFailureOrRemoteError() = runBlocking {
        var calls = 0
        runCatching { withSocksPort<Unit> { calls++; error("EADDRINUSE") } }
        assertEquals(3, calls)
        calls = 0
        val error = runCatching {
            withSocksPort<Unit>(rollback = { error("stop") }) { calls++; error("EADDRINUSE") }
        }
        assertEquals("stop", error.exceptionOrNull()?.message)
        assertEquals(1, calls)
        calls = 0
        runCatching { withSocksPort<Unit> { calls++; error("server unreachable") } }
        assertEquals(1, calls)
    }

    @Test fun readinessRequiresAuthenticatedSocksNotJustTcp() {
        ServerSocket(0).use { server ->
            val t = thread(isDaemon = true) {
                for (method in listOf(0, 2)) {
                    server.accept().use { socket ->
                        val input = DataInputStream(socket.getInputStream())
                        val out = socket.getOutputStream()
                        val greeting = ByteArray(3).also(input::readFully)
                        if (!greeting.contentEquals(byteArrayOf(5, 1, 2))) return@thread
                        out.write(byteArrayOf(5, method.toByte()))
                        if (method == 2) {
                            val auth = ByteArray(5).also(input::readFully)
                            if (auth.contentEquals(byteArrayOf(1, 1, 117, 1, 112))) out.write(byteArrayOf(1, 0))
                        }
                    }
                }
            }
            val auth = SocksCredentials(server.localPort, "u", "p")
            assertThrows(IllegalStateException::class.java) { Socks5Client.checkReady(auth, 2000) }
            Socks5Client.checkReady(auth, 2000)
            t.join(2000)
        }
    }

    @Test fun fastPrimaryFailureStartsIndependentEndpointAndFastSuccessSkipsIt() = runBlocking {
        val calls = mutableListOf<String>()
        val events = mutableListOf<Pair<ProbeDestination, ProbeAttemptEvent>>()
        val ms = withTimeout(2_000) {
            LatencyTester.probeEndpoints(secondaryDelayMs = 60_000, onAttempt = { target, event ->
                events.add(target to event)
            }) {
                calls.add(it)
                if (it == LatencyTester.TEST_URL) {
                    ActiveProbe.failure(ProbeStage.CONNECT, java.net.SocketTimeoutException())
                } else ActiveProbe.success(35L)
            }
        }
        assertEquals(35L, ms.result.getOrThrow())
        assertEquals(ProbeDestination.SECONDARY, ms.destination)
        assertEquals(2, calls.size)
        assertEquals(2, calls.map { java.net.URI(it).host }.distinct().size)
        assertEquals(listOf(
            ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.PRIMARY to ProbeAttemptEvent.TIMEOUT,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.SECONDARY to ProbeAttemptEvent.SUCCESS,
        ), events)
        calls.clear()
        events.clear()
        val primary = LatencyTester.probeEndpoints(onAttempt = { target, event ->
            events.add(target to event)
        }) {
            calls.add(it)
            ActiveProbe.success(20L)
        }
        assertEquals(20L, primary.result.getOrThrow())
        assertEquals(ProbeDestination.PRIMARY, primary.destination)
        assertEquals(listOf(LatencyTester.TEST_URL), calls)
        assertEquals(listOf(
            ProbeDestination.PRIMARY to ProbeAttemptEvent.STARTED,
            ProbeDestination.PRIMARY to ProbeAttemptEvent.SUCCESS,
        ), events)
    }

    @Test fun probeAndVpnCachesAreIsolatedAndRecentFilesRetained() {
        val legacy = File(folder.root, "hy2_probe_test.json").apply { writeText("{}") }
        val orphan = File(folder.root, "hysteria2_active.json").apply { writeText("{}"); setLastModified(1000L) }
        cleanupLegacyHy2Files(folder.root)
        assertTrue(legacy.exists())
        assertFalse(orphan.exists())
        val probes = hy2Directory(folder.root, true)
        val active = File(probes, "new.json").apply { writeText("{}") }
        val stale = File(probes, "old.json").apply { writeText("{}"); setLastModified(1000L) }
        assertNotEquals(probes, hy2Directory(folder.root, false))
        assertTrue(stale.exists())
        hy2Directory(folder.root, true)
        assertFalse(stale.exists())
        assertTrue(active.exists())
    }

    @Test(timeout = 3000) fun versionTimeoutDoesNotWaitForEof() {
        val pipe = PipedInputStream()
        val writer = PipedOutputStream(pipe)
        var killed = false
        val proc = object : Process() {
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = pipe
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = error("Unbounded wait")
            override fun waitFor(timeout: Long, unit: TimeUnit) = killed
            override fun exitValue() = 0
            override fun destroy() { killed = true }
            override fun isAlive() = !killed
        }
        writer.use {
            assertThrows(IllegalStateException::class.java) { readHy2Version(proc, 30) }
            assertTrue(killed)
        }
    }
}
