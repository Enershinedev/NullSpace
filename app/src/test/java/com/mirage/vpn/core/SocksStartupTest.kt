package com.mirage.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

class SocksStartupTest {
    @Test fun brieflyRetriesRefusedPortThenContinuesAtNormalCadence() = runBlocking {
        var now = 0L
        var engineChecks = 0
        val attempts = mutableListOf<Long>()
        awaitAuthenticatedSocks(
            timeoutMs = 1_000,
            nowMs = { now },
            checkEngine = { engineChecks++ },
            authenticate = {
                attempts.add(now)
                if (now < 170) throw ConnectException()
            },
            pause = { now += it },
        )
        assertEquals(listOf(0L, 20L, 40L, 60L, 80L, 100L, 200L), attempts)
        assertEquals(attempts.size, engineChecks)
    }

    @Test fun readyPortReturnsWithoutWaitingForAnotherPoll() = runBlocking {
        var authenticated = false
        awaitAuthenticatedSocks(4_000, { 0L }, checkEngine = {}, authenticate = {
            authenticated = true
        }, pause = { fail("Unexpected retry") })
        assertTrue(authenticated)
    }

    @Test fun authenticationFailureOrTimeoutUsesRegularRetryAndKeepsDeadline() = runBlocking {
        for (error in listOf(IllegalStateException("auth rejected"), SocketTimeoutException())) {
            var now = 0L
            val attempts = mutableListOf<Long>()
            val failure = runCatching {
                awaitAuthenticatedSocks(240, { now }, checkEngine = {}, authenticate = {
                    attempts.add(now)
                    throw error
                }, pause = { now += it })
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(listOf(0L, 100L, 200L), attempts)
            assertEquals(240L, now)
        }
    }

    @Test fun stoppedEngineAndCancellationDoNotContinueToAuthentication() = runBlocking {
        val stopped = IllegalStateException("engine stopped")
        val failure = runCatching {
            awaitAuthenticatedSocks(4_000, { 0L }, checkEngine = { throw stopped }, authenticate = {
                fail("Authentication after engine failure")
            })
        }.exceptionOrNull()
        assertSame(stopped, failure)
        val job = launch {
            val context = coroutineContext
            awaitAuthenticatedSocks(4_000, { 0L }, checkEngine = {}, authenticate = {
                context.cancel()
            }, pause = { fail("Retry after cancellation") })
            fail("Cancelled authentication marked ready")
        }
        job.join()
        assertTrue(job.isCancelled)

        val cancelled = runCatching {
            awaitAuthenticatedSocks(4_000, { 0L }, checkEngine = {}, authenticate = {
                throw CancellationException()
            }, pause = { fail("Cancelled authentication retried") })
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
    }

    @Test fun authenticationUsesOnlyBudgetLeftAfterEngineCheckAndRetry() = runBlocking {
        var now = 0L
        val budgets = mutableListOf<Int>()
        awaitAuthenticatedSocks(240, { now }, checkEngine = { now += 15 }, authenticate = { remaining ->
            budgets += remaining
            if (budgets.size == 1) throw SocketTimeoutException()
        }, pause = { now += it })
        assertEquals(listOf(200, 110), budgets)
    }
}
