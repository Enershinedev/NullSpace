package com.mirage.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class EngineShutdownTest {
    private class FakeEngine : ProxyCoreEngine {
        override val name = "fake"
        var stopResult = Result.success(Unit)
        var running = true
        override suspend fun version() = "1"
        override suspend fun validateConfig(config: String) = CoreValidationResult(true, "")
        override suspend fun start(config: String, socksPort: Int) = Result.success(Unit)
        override suspend fun stop() = stopResult
        override fun isRunning() = running
    }

    @Test
    fun requireSuccessfulStopAndConfirmedExit() = runBlocking {
        val engine = FakeEngine()
        assertTrue(runCatching { engine.stopChecked() }.isFailure)
        engine.running = false
        val error = IllegalStateException("stop")
        engine.stopResult = Result.failure(error)
        assertSame(error, runCatching { engine.stopChecked() }.exceptionOrNull())
        engine.stopResult = Result.success(Unit)
        engine.stopChecked()
    }

    private class Child(private val exits: Boolean) : Process() {
        var forced = false
        var waits = 0
        override fun getOutputStream() = error("unused")
        override fun getInputStream() = error("unused")
        override fun getErrorStream() = error("unused")
        override fun waitFor() = error("Unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waits++
            return forced && exits
        }
        override fun exitValue() = error("unused")
        override fun destroy() = Unit
        override fun destroyForcibly(): Process { forced = true; return this }
        override fun isAlive() = !forced || !exits
    }

    @Test
    fun forcedTerminationRequiresSecondWait() {
        val child = Child(true)
        terminateProcess(child, 300)
        assertTrue(child.forced)
        assertEquals(2, child.waits)
        assertFalse(child.isAlive)
        val stuck = Child(false)
        assertThrows(IllegalStateException::class.java) { terminateProcess(stuck, 300) }
        assertEquals(2, stuck.waits)
    }
}
