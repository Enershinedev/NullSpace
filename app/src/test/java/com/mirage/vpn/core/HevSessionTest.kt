package com.mirage.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HevSessionTest {
    @get:Rule val folder = TemporaryFolder()

    private class Bridge : TunnelBridge {
        var running = false
        var confirmStop = true
        var exitOnStart = false
        override fun start(configPath: String, tunFd: Int): Boolean {
            assertEquals(19, tunFd)
            assertEquals("session-yaml", File(configPath).readText())
            running = !exitOnStart
            return true
        }
        override fun stop(): Boolean {
            if (confirmStop) running = false
            return confirmStop
        }
        override fun isRunning() = running
    }

    @Test
    fun reloadRestoresEvictedYamlAndPreservesFd() = runBlocking {
        val file = folder.newFile()
        val bridge = Bridge()
        val session = HevSession(file, "session-yaml", bridge)
        session.prepare()
        session.start(19)
        session.stop()
        assertTrue(file.delete())
        session.prepare()
        session.start(19)
        assertTrue(bridge.running)
        session.stop()
        session.deleteConfig()
        assertFalse(file.exists())
    }

    @Test
    fun failedStopPreventsReuseUntilConfirmed() = runBlocking {
        val bridge = Bridge()
        val session = HevSession(folder.newFile(), "session-yaml", bridge)
        session.prepare()
        session.start(19)
        bridge.confirmStop = false
        assertThrows(IllegalStateException::class.java) { session.stop() }
        assertTrue(runCatching { session.start(19) }.isFailure)
        bridge.confirmStop = true
        session.stop()
        assertFalse(bridge.running)
    }

    @Test
    fun workerExitStillRequiresConfirmedStopBeforeReuse() = runBlocking {
        val bridge = Bridge()
        val file = folder.newFile()
        val session = HevSession(file, "session-yaml", bridge)
        session.prepare()
        session.start(19)
        bridge.running = false
        assertTrue(runCatching { session.prepare() }.isFailure)
        bridge.confirmStop = false
        assertTrue(runCatching { session.stop() }.isFailure)
        assertTrue(runCatching { session.prepare() }.isFailure)
        bridge.confirmStop = true
        session.stop()
        session.prepare()
        session.start(19)
        assertTrue(bridge.running)
        session.stop()
        session.deleteConfig()
        assertFalse(file.exists())
    }

    @Test
    fun invalidFdAndEarlyThreadExitFailStartup() = runBlocking {
        val bridge = Bridge().apply { exitOnStart = true }
        val session = HevSession(folder.newFile(), "session-yaml", bridge)
        session.prepare()
        assertTrue(runCatching { session.start(-1) }.isFailure)
        assertTrue(runCatching { session.start(19) }.isFailure)
        session.stop()
    }
}
