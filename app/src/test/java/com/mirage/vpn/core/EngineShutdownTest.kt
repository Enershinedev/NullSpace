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

    @Test
    fun terminateProcessClosesAllStreamsAndSurvivesInterruptFlag() {
        val stdinClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val stdoutClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val stderrClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val forced = java.util.concurrent.atomic.AtomicBoolean(false)
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        val interruptOnFirstWait = java.util.concurrent.atomic.AtomicBoolean(true)

        val proc = object : Process() {
            override fun getOutputStream() = object : java.io.OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() { stdinClosed.set(true) }
            }
            override fun getInputStream() = object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun close() { stdoutClosed.set(true) }
            }
            override fun getErrorStream() = object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun close() { stderrClosed.set(true) }
            }
            override fun waitFor(): Int = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (interruptOnFirstWait.compareAndSet(true, false)) {
                    throw InterruptedException("simulated interrupt during graceful wait")
                }
                return !alive.get()
            }
            override fun exitValue(): Int = 0
            override fun destroy() = Unit
            override fun destroyForcibly(): Process {
                forced.set(true)
                alive.set(false)
                return this
            }
            override fun isAlive(): Boolean = alive.get()
        }

        // Pre-set interrupt flag and also throw InterruptedException during waitFor:
        // terminateProcess must still escalate to destroyForcibly, close all streams, and restore interrupt status.
        Thread.currentThread().interrupt()
        try {
            terminateProcess(proc, 10)
            assertTrue("Must escalate to destroyForcibly even when interrupted", forced.get())
            assertFalse(proc.isAlive)
            assertTrue("stdin must be closed", stdinClosed.get())
            assertTrue("stdout must be closed", stdoutClosed.get())
            assertTrue("stderr must be closed", stderrClosed.get())
            assertTrue("Interrupt flag must be restored after terminateProcess", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
