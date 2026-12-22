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
    private var generation = 0L
    private var active = false

    var isPinging by mutableStateOf(false)
        private set
    var testingProfileIds by mutableStateOf<Set<String>>(emptySet())
        private set

    fun begin(initialTestingIds: Set<String> = emptySet()): Long {
        generation++
        active = true
        isPinging = true
        testingProfileIds = initialTestingIds
        return generation
    }

    fun isCurrent(id: Long): Boolean = active && id == generation

    fun updateTestingProfiles(id: Long, started: Set<String> = emptySet(), finished: Set<String> = emptySet()) {
        if (!isCurrent(id)) return
        testingProfileIds = (testingProfileIds + started) - finished
    }

    fun cancel(): Boolean {
        val wasActive = active
        generation++
        active = false
        isPinging = false
        testingProfileIds = emptySet()
        return wasActive
    }

    fun finish(id: Long) {
        if (!isCurrent(id)) return
        active = false
        isPinging = false
        testingProfileIds = emptySet()
    }
}

/**
 * Объединяет принятые пакеты пинга и сериализованно сохраняет их с ограниченной частотой.
 * При отмене закрывает приём новых пакетов и выполняет ограниченный по времени flush
 * только уже принятых результатов без использования неограниченного NonCancellable.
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
) {
    private val flushMutex = Mutex()

    fun openSession(testedProfiles: Map<String, VpnProfile>): Session = Session(testedProfiles)

    inner class Session(
        private val testedProfiles: Map<String, VpnProfile>,
    ) {
        private val lock = Any()
        private var accepting = true
        private var failed = false
        private val pending = LinkedHashMap<String, PingProbeResult>()
        private val flushedKeys = HashSet<String>()
        private var lastConfirmedProfiles: List<VpnProfile>? = null
        private var lastWriteAtMs = Long.MIN_VALUE
        private var scheduledJob: Job? = null
        private var cancelFlushJob: Job? = null

        /** Принимает пакет результатов. Возвращает false, если сессия уже закрыта или пакет пуст. */
        fun accept(batch: Map<String, PingProbeResult>): Boolean {
            if (batch.isEmpty()) return false
            synchronized(lock) {
                if (!accepting || failed) return false
                pending.putAll(batch)
                if (scheduledJob?.isActive != true) {
                    scheduledJob = scope.launch { runScheduledFlush() }
                }
            }
            return true
        }

        /**
         * Закрывает приём новых пакетов (поздние ответы игнорируются) и запускает
         * ограниченный по времени flush только уже принятых результатов.
         */
        fun stopAcceptingAndFlushAsync(): Job? {
            val toCancel: Job?
            val shouldFlush: Boolean
            synchronized(lock) {
                accepting = false
                toCancel = scheduledJob
                scheduledJob = null
                shouldFlush = pending.isNotEmpty() && !failed
            }
            toCancel?.cancel()
            if (!shouldFlush) return null
            val job = scope.launch {
                withTimeoutOrNull(cancelFlushTimeoutMs) {
                    flushAllPending()
                }
            }
            synchronized(lock) { cancelFlushJob = job }
            return job
        }

        /**
         * Завершает сессию при нормальном окончании теста: дописывает незаписанные результаты
         * и возвращает подтверждённый список профилей (или null при ошибке записи).
         */
        suspend fun finishAndFlush(finalResults: Map<String, PingProbeResult>): List<VpnProfile>? {
            val toCancel: Job?
            synchronized(lock) {
                accepting = false
                for ((id, res) in finalResults) {
                    if (id !in flushedKeys && id !in pending) {
                        pending[id] = res
                    }
                }
                toCancel = scheduledJob
                scheduledJob = null
            }
            toCancel?.cancel()
            flushAllPending()
            return synchronized(lock) { lastConfirmedProfiles }
        }

        private suspend fun runScheduledFlush() {
            try {
                while (true) {
                    val waitMs = synchronized(lock) {
                        if (pending.isEmpty() || failed) return
                        if (lastWriteAtMs == Long.MIN_VALUE) {
                            minFlushIntervalMs
                        } else {
                            (minFlushIntervalMs - (nowMs() - lastWriteAtMs)).coerceAtLeast(0L)
                        }
                    }
                    if (waitMs > 0L) delayFn(waitMs)
                    if (!flushOnce()) return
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

        private suspend fun flushOnce(): Boolean = flushMutex.withLock {
            val snapshot = synchronized(lock) {
                if (pending.isEmpty() || failed) return@withLock false
                val copy = LinkedHashMap(pending)
                pending.clear()
                copy
            }
            val result = try {
                persistBatch(snapshot, testedProfiles)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            result.fold(
                onSuccess = { confirmedProfiles ->
                    synchronized(lock) {
                        flushedKeys.addAll(snapshot.keys)
                        lastConfirmedProfiles = confirmedProfiles
                        lastWriteAtMs = nowMs()
                    }
                    true
                },
                onFailure = { err ->
                    synchronized(lock) {
                        failed = true
                        pending.clear()
                    }
                    onPersistError(err)
                    false
                },
            )
        }
    }
}
