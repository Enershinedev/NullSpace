package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Управляет индикаторами ручного URL-теста/глубокой проверки по поколениям запуска.
 * Исключает очистку или изменение прогресса нового запуска из-за старого finally или поздних колбэков.
 */
internal class ManualPingTracker {
    private val lock = Any()
    private var generation = 0L
    private var active = false

    var isPinging by mutableStateOf(false)
        private set
    var testingProfileIds by mutableStateOf<Set<String>>(emptySet())
        private set

    fun begin(initialTestingIds: Set<String> = emptySet()): Long = synchronized(lock) {
        generation++
        active = true
        isPinging = true
        testingProfileIds = initialTestingIds
        generation
    }

    fun isCurrent(id: Long): Boolean = synchronized(lock) { active && id == generation }

    fun updateTestingProfiles(id: Long, started: Set<String> = emptySet(), finished: Set<String> = emptySet()) {
        synchronized(lock) {
            if (!active || id != generation) return
            testingProfileIds = (testingProfileIds + started) - finished
        }
    }

    fun cancel(): Boolean = synchronized(lock) {
        val wasActive = active
        generation++
        active = false
        isPinging = false
        testingProfileIds = emptySet()
        wasActive
    }

    fun finish(id: Long) {
        synchronized(lock) {
            if (!active || id != generation) return
            active = false
            isPinging = false
            testingProfileIds = emptySet()
        }
    }
}

internal enum class PingBatchStatus {
    ACTIVE,
    CONFIRMED,
    FAILED,
    TIMED_OUT,
}

/**
 * Объединяет принятые пакеты пинга и сериализованно сохраняет их с ограниченной частотой.
 * При отмене закрывает приём новых пакетов и выполняет ограниченный по времени flush
 * только уже принятых результатов без потери пакета, извлечённого из очереди,
 * и без использования неограниченного NonCancellable.
 */
internal class PingBatchWriter(
    private val scope: CoroutineScope,
    private val minFlushIntervalMs: Long = 350L,
    private val cancelFlushTimeoutMs: Long = 2_000L,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = ::delay,
    private val persistBatch: suspend (
        results: Map<String, PingProbeResult>,
        testedProfiles: Map<String, VpnProfile>,
    ) -> Result<List<VpnProfile>>,
    private val onPersistError: suspend (Throwable) -> Unit = {},
    private val onPersistFailureWithContext: (suspend (error: Throwable, afterCancel: Boolean, timedOut: Boolean) -> Unit)? = null,
) {
    private val flushMutex = Mutex()

    companion object {
        internal const val DEFAULT_FLUSH_INTERVAL_MS = 350L

        internal fun adaptiveFlushIntervalMs(profileCount: Int, configuredMs: Long): Long {
            if (configuredMs != DEFAULT_FLUSH_INTERVAL_MS) return configuredMs
            return when {
                profileCount > 500 -> 2_500L
                profileCount > 100 -> 1_000L
                else -> DEFAULT_FLUSH_INTERVAL_MS
            }
        }
    }

    fun openSession(testedProfiles: Map<String, VpnProfile>): Session = Session(testedProfiles)

    inner class Session(
        private val testedProfiles: Map<String, VpnProfile>,
    ) {
        private val effectiveFlushIntervalMs = adaptiveFlushIntervalMs(testedProfiles.size, minFlushIntervalMs)
        private val lock = Any()
        private var accepting = true
        private var cancelled = false
        private var failed = false
        private var timedOut = false
        private var inFlushOnce = false
        private val pending = LinkedHashMap<String, PingProbeResult>()
        private val inFlight = LinkedHashMap<String, PingProbeResult>()
        private val confirmedKeys = HashSet<String>()
        private var lastConfirmedProfiles: List<VpnProfile>? = null
        private var lastWriteAtMs = Long.MIN_VALUE
        private var scheduledJob: Job? = null
        private var cancelFlushJob: Job? = null

        val status: PingBatchStatus
            get() = synchronized(lock) {
                when {
                    failed -> PingBatchStatus.FAILED
                    timedOut -> PingBatchStatus.TIMED_OUT
                    !accepting && pending.isEmpty() && inFlight.isEmpty() -> PingBatchStatus.CONFIRMED
                    else -> PingBatchStatus.ACTIVE
                }
            }

        /** Принимает пакет результатов. Возвращает false, если сессия уже закрыта или пакет пуст. */
        fun accept(batch: Map<String, PingProbeResult>): Boolean {
            if (batch.isEmpty()) return false
            synchronized(lock) {
                if (!accepting || failed || timedOut) return false
                pending.putAll(batch)
                if (scheduledJob?.isActive != true) {
                    scheduledJob = scope.launch { runScheduledFlush() }
                }
            }
            return true
        }

        /**
         * Закрывает приём новых пакетов (поздние ответы игнорируются) и запускает
         * ограниченный по времени flush уже принятых результатов, включая пакет,
         * который уже извлечён из очереди и находится в процессе записи.
         * Повторный вызов идемпотентен и возвращает уже запущенную задачу завершения.
         */
        fun stopAcceptingAndFlushAsync(): Job? {
            val existingCancelJob: Job?
            val timerJobToCancel: Job?
            val activeScheduledJob: Job?
            val shouldFlush: Boolean
            synchronized(lock) {
                accepting = false
                cancelled = true
                existingCancelJob = cancelFlushJob
                if (existingCancelJob != null) {
                    return existingCancelJob
                }
                val currentScheduled = scheduledJob
                if (!inFlushOnce) {
                    timerJobToCancel = currentScheduled
                    scheduledJob = null
                    activeScheduledJob = null
                } else {
                    timerJobToCancel = null
                    activeScheduledJob = currentScheduled
                }
                shouldFlush = (pending.isNotEmpty() || inFlight.isNotEmpty() || activeScheduledJob?.isActive == true) &&
                    !failed && !timedOut
            }
            timerJobToCancel?.cancel()
            if (!shouldFlush) return null
            val job = scope.launch {
                val finishedInTime = withTimeoutOrNull(cancelFlushTimeoutMs) {
                    activeScheduledJob?.join()
                    flushAllPending()
                    true
                }
                if (finishedInTime == null) {
                    val strayJob = synchronized(lock) {
                        timedOut = true
                        pending.clear()
                        inFlight.clear()
                        val j = scheduledJob
                        scheduledJob = null
                        j
                    }
                    strayJob?.cancel()
                    notifyFailure(
                        error = java.util.concurrent.TimeoutException("Превышен срок сохранения результатов проверки"),
                        afterCancel = true,
                        isTimeout = true,
                    )
                }
            }
            synchronized(lock) { cancelFlushJob = job }
            return job
        }

        /**
         * Завершает сессию при нормальном окончании теста: дожидается текущего пакета,
         * дописывает незаписанные результаты и возвращает подтверждённый список профилей
         * (или null при ошибке/таймауте записи).
         */
        suspend fun finishAndFlush(finalResults: Map<String, PingProbeResult>): List<VpnProfile>? {
            val timerJobToCancel: Job?
            val activeScheduledJob: Job?
            val existingCancelJob: Job?
            synchronized(lock) {
                accepting = false
                existingCancelJob = cancelFlushJob
                if (!failed && !timedOut && existingCancelJob == null) {
                    for ((id, res) in finalResults) {
                        if (id !in confirmedKeys && id !in inFlight && id !in pending) {
                            pending[id] = res
                        }
                    }
                }
                val currentScheduled = scheduledJob
                if (!inFlushOnce) {
                    timerJobToCancel = currentScheduled
                    scheduledJob = null
                    activeScheduledJob = null
                } else {
                    timerJobToCancel = null
                    activeScheduledJob = currentScheduled
                }
            }
            timerJobToCancel?.cancel()
            existingCancelJob?.join()
            activeScheduledJob?.join()
            if (synchronized(lock) { !failed && !timedOut }) {
                flushAllPending()
            }
            return synchronized(lock) {
                if (failed || timedOut) null else lastConfirmedProfiles
            }
        }

        private suspend fun runScheduledFlush() {
            try {
                while (true) {
                    val waitMs = synchronized(lock) {
                        if (!accepting || pending.isEmpty() || failed || timedOut) return
                        if (lastWriteAtMs == Long.MIN_VALUE) {
                            effectiveFlushIntervalMs
                        } else {
                            (effectiveFlushIntervalMs - (nowMs() - lastWriteAtMs)).coerceAtLeast(0L)
                        }
                    }
                    if (waitMs > 0L) delayFn(waitMs)
                    if (!flushOnce(scheduled = true)) return
                }
            } catch (e: CancellationException) {
                throw e
            }
        }

        private suspend fun flushAllPending() {
            while (flushOnce()) {
                // continue until pending drained or failed
            }
        }

        private suspend fun flushOnce(scheduled: Boolean = false): Boolean = flushMutex.withLock {
            val snapshot = synchronized(lock) {
                // A timer which lost ownership to finish/cancel must not dequeue the final batch.
                if (scheduled && !accepting) return@withLock false
                if (pending.isEmpty() || failed || timedOut) return@withLock false
                inFlushOnce = true
                val copy = LinkedHashMap(pending)
                pending.clear()
                inFlight.putAll(copy)
                copy
            }
            val result = try {
                persistBatch(snapshot, testedProfiles)
            } catch (e: CancellationException) {
                synchronized(lock) {
                    inFlushOnce = false
                    // Вернуть неподтверждённый пакет обратно в pending, если сессия не упала и не истекла по таймауту.
                    for ((id, res) in snapshot) {
                        inFlight.remove(id)
                        if (!failed && !timedOut && id !in confirmedKeys && id !in pending) {
                            pending[id] = res
                        }
                    }
                }
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val outcome = result.fold(
                onSuccess = { confirmedProfiles ->
                    synchronized(lock) {
                        inFlushOnce = false
                        for (id in snapshot.keys) {
                            inFlight.remove(id)
                            confirmedKeys.add(id)
                        }
                        lastConfirmedProfiles = confirmedProfiles
                        lastWriteAtMs = nowMs()
                    }
                    true
                },
                onFailure = { err ->
                    val afterCancel = synchronized(lock) {
                        failed = true
                        pending.clear()
                        inFlight.clear()
                        cancelled
                    }
                    // finishAndFlush must join this job until the UI has been notified.
                    try {
                        notifyFailure(err, afterCancel = afterCancel, isTimeout = false)
                    } finally {
                        synchronized(lock) { inFlushOnce = false }
                    }
                    false
                },
            )
            outcome
        }

        private suspend fun notifyFailure(error: Throwable, afterCancel: Boolean, isTimeout: Boolean) {
            val withCtx = onPersistFailureWithContext
            if (withCtx != null) {
                withCtx(error, afterCancel, isTimeout)
            } else {
                onPersistError(error)
            }
        }
    }
}
