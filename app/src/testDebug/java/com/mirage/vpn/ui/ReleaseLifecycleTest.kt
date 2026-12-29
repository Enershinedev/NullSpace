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
}
