package com.mirage.vpn.ui

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ReleaseLifecycleTest {
    @Test fun onlyAutomaticRequestsAreStoppedOnPauseOrOptOut() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        for (manual in listOf(false, true)) for (pause in listOf(false, true)) {
            app.getSharedPreferences("release-check", Context.MODE_PRIVATE).edit().clear().apply()
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val checks = ReleaseChecks(app, this) { _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            checks.setForeground(true)
            withTimeout(5_000) { while (!checks.loaded) delay(5) }
            if (manual) checks.check(manual = true)
            checks.setDaily(true)
            withTimeout(5_000) { started.await() }
            if (pause) checks.setForeground(false) else checks.setDaily(false)
            if (manual) {
                assertTrue(checks.busy)
                assertFalse(cancelled.isCompleted)
                checks.cancel()
            }
            withTimeout(5_000) {
                cancelled.await()
                while (checks.busy) delay(5)
            }
            assertEquals(0L, checks.cache.checked)
        }
    }

    @Test fun optInCannotStartARequestBeforeResume() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("release-check", Context.MODE_PRIVATE).edit().clear().putBoolean("daily", true).apply()
        val requested = CompletableDeferred<Unit>()
        val checks = ReleaseChecks(app, this) { _, _ ->
            requested.complete(Unit)
            ReleaseReply(503)
        }
        withTimeout(5_000) { while (!checks.loaded || checks.busy) delay(5) }
        assertFalse(requested.isCompleted)
        assertEquals(0L, checks.cache.attempted)
    }

    @Test fun cancelledAutomaticCheckDoesNotBlockImmediateResumeOrManualCheck() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("release-check", Context.MODE_PRIVATE).edit().clear().apply()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val secondCalled = CompletableDeferred<Unit>()
        var calls = 0
        val checks = ReleaseChecks(app, this) { _, _ ->
            calls++
            if (calls == 1) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            secondCalled.complete(Unit)
            ReleaseReply(503)
        }
        checks.setForeground(true)
        withTimeout(5_000) { while (!checks.loaded) delay(5) }
        checks.setDaily(true)
        withTimeout(5_000) { started.await() }
        checks.setForeground(false)
        withTimeout(5_000) {
            cancelled.await()
            while (checks.busy) delay(5)
        }
        assertEquals(0L, checks.cache.attempted)
        checks.setForeground(true)
        withTimeout(5_000) { secondCalled.await() }
        withTimeout(5_000) { while (checks.busy) delay(5) }
        assertEquals(2, calls)
    }

    @Test fun idleCancelDoesNotOverwriteMessage() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("release-check", Context.MODE_PRIVATE).edit().clear().apply()
        val checks = ReleaseChecks(app, this) { _, _ -> ReleaseReply(503) }
        withTimeout(5_000) { while (!checks.loaded) delay(5) }
        assertNull(checks.message)
        checks.cancel()
        assertNull(checks.message)
    }

    @Test fun resumeBeforeCancelCompletes() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("release-check", Context.MODE_PRIVATE).edit().clear().apply()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val checks = ReleaseChecks(app, this) { _, _ ->
            if (++calls == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { finish.await() } }
            }
            ReleaseReply(503)
        }
        checks.setForeground(true)
        withTimeout(5_000) { while (!checks.loaded) delay(5) }
        checks.setDaily(true)
        withTimeout(5_000) { started.await() }
        checks.setForeground(false)
        checks.setForeground(true)
        finish.complete(Unit)
        withTimeout(5_000) { while (checks.busy) delay(5) }
        assertEquals(2, calls)
    }
}
