package com.mirage.vpn.ui

import com.mirage.vpn.core.PingBatchPhase
import com.mirage.vpn.core.PingFailure
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.core.PingScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class PingProgressTrackerTest {
    @Test fun retryIsLimitedToUncertainResultsFromThisRun() {
        val tracker = PingProgressTracker()
        tracker.begin(1, 1)
        tracker.onBatchResult(1, mapOf("old" to PingProbeResult(null)))
        tracker.begin(2, 3)
        tracker.onBatchResult(2, mapOf(
            "good" to PingProbeResult(12),
            "skip" to PingProbeResult(null, outcomeKind = PingOutcomeKind.NO_INTERNET),
            "bad" to PingProbeResult(null, failure = PingFailure.CONFIG_ERROR),
        ))
        tracker.complete(2)
        assertEquals(setOf("skip"), tracker.retryIds())
        assertEquals(1, tracker.snapshot.offlineCount)
        assertTrue(tracker.snapshot.summaryText().contains("без сети"))
    }

    @Test fun dismissReleasesRetryTargetsAndLateResultsDoNotReopenSummary() {
        val tracker = PingProgressTracker()
        tracker.begin(1, 1)
        tracker.complete(1, mapOf("old" to PingProbeResult(null, outcomeKind = PingOutcomeKind.TIMEOUT)))
        assertEquals(setOf("old"), tracker.retryIds())
        tracker.dismiss()
        tracker.onBatchResult(1, mapOf("old" to PingProbeResult(12)))
        assertTrue(tracker.retryIds().isEmpty())
        assertFalse(tracker.snapshot.isVisible)
    }

    @Test fun concurrentCancellationAndProgressAlwaysEndInTheSameState() {
        val tracker = PingProgressTracker()
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            for (id in 1L..100L) {
                val barrier = java.util.concurrent.CyclicBarrier(2)
                tracker.begin(id, 1)
                val result = workers.submit {
                    barrier.await()
                    tracker.onBatchResult(id, mapOf("one" to PingProbeResult(35)))
                }
                val cancel = workers.submit {
                    barrier.await()
                    tracker.cancel(id)
                }
                result.get()
                cancel.get()
                assertEquals(PingUiPhase.CANCELLED, tracker.snapshot.phase)
                tracker.dismiss()
                assertFalse(tracker.snapshot.isVisible)
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun lateCompletionCannotResurrectCancelledRun() {
        val tracker = PingProgressTracker()
        tracker.begin(1, 3)
        tracker.cancel()
        tracker.complete(1)
        assertEquals(PingUiPhase.CANCELLED, tracker.snapshot.phase)
    }


    @Test
    fun progressIsMonotonicNeverDuplicatesAndHits100OnlyOnComplete() {
        val now = AtomicLong(1_000L)
        val tracker = PingProgressTracker(nowMs = now::get)
        tracker.begin(runId = 1L, totalCount = 10, mode = PingScanMode.FAST, scope = PingScope.All)
        assertEquals(0, tracker.snapshot.percent)
        assertTrue(tracker.snapshot.isActive)

        now.set(2_000L)
        tracker.onBatchResult(
            1L,
            mapOf(
                "s1" to PingProbeResult(50L, outcomeKind = PingOutcomeKind.REACHABLE),
                "s2" to PingProbeResult(null, "timeout", outcomeKind = PingOutcomeKind.TIMEOUT, timedOut = true),
                "s3" to PingProbeResult(null, "connection refused", outcomeKind = PingOutcomeKind.UNREACHABLE),
            ),
        )
        assertEquals(3, tracker.snapshot.completedCount)
        assertEquals(1, tracker.snapshot.reachableCount)
        assertEquals(1, tracker.snapshot.unreachableCount)
        assertEquals(1, tracker.snapshot.inconclusiveCount)
        assertEquals(30, tracker.snapshot.percent)
        assertEquals(50L, tracker.snapshot.bestLatencyMs)

        // Повторная проверка обновляет s2 на REACHABLE без увеличения completedCount.
        tracker.onPhaseChange(1L, PingBatchPhase.RETRYING)
        tracker.onBatchResult(1L, mapOf("s2" to PingProbeResult(35L, outcomeKind = PingOutcomeKind.REACHABLE, isRetry = true)))
        assertEquals(3, tracker.snapshot.completedCount)
        assertEquals(2, tracker.snapshot.reachableCount)
        assertEquals(0, tracker.snapshot.inconclusiveCount)
        assertEquals(35L, tracker.snapshot.bestLatencyMs)

        // Даже если все 10 ответили до COMPLETED, процент строго <= 99.
        val rest = (4..10).associate { "s$it" to PingProbeResult(80L, outcomeKind = PingOutcomeKind.REACHABLE) }
        tracker.onBatchResult(1L, rest)
        assertEquals(10, tracker.snapshot.completedCount)
        assertEquals(99, tracker.snapshot.percent)

        // 100% только после complete().
        now.set(5_000L)
        tracker.complete(1L)
        assertEquals(100, tracker.snapshot.percent)
        assertEquals(1f, tracker.snapshot.progressFraction, 0.0001f)
        assertFalse(tracker.snapshot.isActive)
        assertTrue(tracker.snapshot.summaryText().contains("Доступно 9 из 10"))
        assertTrue(tracker.snapshot.summaryText().contains("Лучший результат — 35 мс."))
    }

    @Test
    fun ignoresStaleRunEventsAndNeverDowngradesReachableOnRetry() {
        val now = AtomicLong(1_000L)
        val tracker = PingProgressTracker(nowMs = now::get)
        tracker.begin(runId = 2L, totalCount = 5)
        tracker.onBatchResult(1L, mapOf("stale" to PingProbeResult(10L)))
        assertEquals(0, tracker.snapshot.completedCount)

        tracker.onBatchResult(2L, mapOf("a" to PingProbeResult(40L, outcomeKind = PingOutcomeKind.REACHABLE)))
        tracker.onBatchResult(2L, mapOf("a" to PingProbeResult(null, "timeout", outcomeKind = PingOutcomeKind.TIMEOUT, isRetry = true)))
        assertEquals(1, tracker.snapshot.reachableCount)
        assertEquals(40L, tracker.snapshot.bestLatencyMs)
    }

    @Test
    fun etaIsNeutralEarlyAndSmoothedAfterThreshold() {
        val now = AtomicLong(0L)
        val tracker = PingProgressTracker(nowMs = now::get)
        tracker.begin(runId = 1L, totalCount = 100)
        now.set(500L)
        tracker.onBatchResult(1L, mapOf("p1" to PingProbeResult(40L), "p2" to PingProbeResult(50L)))
        assertNull(tracker.snapshot.etaSeconds)
        assertEquals("Расчёт времени…", tracker.snapshot.etaLabel())

        now.set(2_000L)
        tracker.onBatchResult(1L, (3..10).associate { "p$it" to PingProbeResult(60L) })
        val firstEta = tracker.snapshot.etaSeconds
        assertNotNull(firstEta)
        // Внутри 1000мс ETA не скачет.
        now.set(2_400L)
        tracker.onBatchResult(1L, (11..15).associate { "p$it" to PingProbeResult(60L) })
        assertEquals(firstEta, tracker.snapshot.etaSeconds)
    }

    @Test
    fun cancellationPreservesCountersAndOmitsBestLatencyWhenZeroReachable() {
        val now = AtomicLong(1_000L)
        val tracker = PingProgressTracker(nowMs = now::get)
        tracker.begin(runId = 5L, totalCount = 4)
        now.set(3_000L)
        tracker.onBatchResult(
            5L,
            mapOf(
                "x1" to PingProbeResult(null, "timeout", outcomeKind = PingOutcomeKind.TIMEOUT, timedOut = true),
                "x2" to PingProbeResult(null, "bad", failure = PingFailure.CONFIG_ERROR),
            ),
        )
        tracker.cancel(5L)
        assertEquals(PingUiPhase.CANCELLED, tracker.snapshot.phase)
        assertEquals(2, tracker.snapshot.completedCount)
        assertEquals(0, tracker.snapshot.reachableCount)
        assertEquals(1, tracker.snapshot.inconclusiveCount)
        assertEquals(1, tracker.snapshot.unreachableCount)
        assertFalse(tracker.snapshot.summaryText().contains("Лучший результат"))
    }

    @Test
    fun completedWithZeroReachableDoesNotPrintBestLatency() {
        val now = AtomicLong(1_000L)
        val tracker = PingProgressTracker(nowMs = now::get)
        tracker.begin(runId = 7L, totalCount = 2)
        now.set(4_000L)
        tracker.onBatchResult(
            7L,
            mapOf(
                "a" to PingProbeResult(null, "connection refused"),
                "b" to PingProbeResult(null, "connection refused"),
            ),
        )
        tracker.complete(7L)
        assertTrue(tracker.snapshot.summaryText().contains("Доступно 0 из 2 серверов."))
        assertFalse(tracker.snapshot.summaryText().contains("Лучший результат"))
    }

    @Test fun excessIdsCannotInflateCountersOrChangeBestLatency() {
        val tracker = PingProgressTracker()
        tracker.begin(1, 2)
        tracker.onBatchResult(1, mapOf("a" to PingProbeResult(12), "b" to PingProbeResult(null),
            "extra" to PingProbeResult(1)))
        assertEquals(1, tracker.snapshot.reachableCount)
        tracker.complete(1, mapOf("b" to PingProbeResult(10), "extra2" to PingProbeResult(2)))
        assertEquals(2, tracker.snapshot.reachableCount)
        assertEquals(10L, tracker.snapshot.bestLatencyMs)
    }
}
