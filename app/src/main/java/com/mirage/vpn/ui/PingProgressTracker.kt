package com.mirage.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mirage.vpn.core.PingBatchPhase
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.core.PingScope
import com.mirage.vpn.core.displayLabel
import com.mirage.vpn.core.resolvedOutcomeKind
import kotlin.math.ceil

enum class PingUiPhase(val title: String, val active: Boolean) {
    IDLE("", false),
    PREPARING("Подготовка проверки…", true),
    RUNNING("Проверка серверов", true),
    RETRYING("Повторная проверка…", true),
    WAITING_NETWORK("Ожидание сети…", true),
    COMPLETED("Проверка завершена", false),
    CANCELLED("Проверка остановлена", false),
    ERROR("Ошибка проверки", false),
}

data class PingProgressSnapshot(
    val runId: Long = 0L,
    val phase: PingUiPhase = PingUiPhase.IDLE,
    val mode: PingScanMode = PingScanMode.FAST,
    val scopeLabel: String = "",
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val reachableCount: Int = 0,
    val unreachableCount: Int = 0,
    val inconclusiveCount: Int = 0,
    val offlineCount: Int = 0,
    val bestLatencyMs: Long? = null,
    val progressFraction: Float = 0f,
    val percent: Int = 0,
    val etaSeconds: Int? = null,
    val elapsedSeconds: Int = 0,
    val errorMessage: String? = null,
) {
    val isVisible: Boolean get() = phase != PingUiPhase.IDLE
    val isActive: Boolean get() = phase.active
    val remainingCount: Int get() = (totalCount - completedCount).coerceAtLeast(0)

    fun etaLabel(): String? = when {
        phase == PingUiPhase.WAITING_NETWORK -> "Ожидание подключения…"
        phase == PingUiPhase.RETRYING -> "Проверка по второй цели"
        !isActive -> null
        etaSeconds == null -> "Расчёт времени…"
        etaSeconds <= 1 -> "Осталось менее 2 сек"
        etaSeconds < 60 -> "Осталось примерно $etaSeconds сек"
        else -> {
            val min = etaSeconds / 60
            val sec = etaSeconds % 60
            if (sec == 0) "Осталось примерно $min мин" else "Осталось примерно $min мин $sec сек"
        }
    }

    fun summaryText(): String = when (phase) {
        PingUiPhase.COMPLETED -> buildString {
            append("Проверка завершена за ${elapsedSeconds.coerceAtLeast(1)} сек. ")
            append("Доступно $reachableCount из $totalCount серверов.")
            if (offlineCount > 0) append(" Пропущено без сети — $offlineCount.")
            bestLatencyMs?.let { append(" Лучший результат — $it мс.") }
        }
        PingUiPhase.CANCELLED -> buildString {
            append("Остановлено. Проверено $completedCount из $totalCount. ")
            append("Доступно $reachableCount")
            if (inconclusiveCount > 0) append(", неопределённо $inconclusiveCount")
            append(".")
        }
        PingUiPhase.ERROR -> errorMessage?.takeIf { it.isNotBlank() } ?: "Не удалось выполнить проверку"
        else -> ""
    }
}

/**
 * Потокобезопасный трекер прогресса URL-теста с защитой от:
 *  - устаревших событий другого runId;
 *  - двойного учёта одного сервера при повторах в фазе RETRYING;
 *  - уменьшения процента внутри одной операции;
 *  - показа 100% до фактического завершения;
 *  - скачков ETA (EMA-сглаживание с минимальным интервалом пересчёта 1 с).
 */
internal class PingProgressTracker(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private var currentRunId = 0L
    private var startedAtMs = 0L
    private var lastEtaUpdateAtMs = 0L
    private var smoothedRatePerMs: Double? = null
    private var lastSnapshot = PingProgressSnapshot()
    private val outcomes = LinkedHashMap<String, PingOutcomeKind>()
    private val latencies = HashMap<String, Long>()
    private var maxCompleted = 0

    var snapshot by mutableStateOf(PingProgressSnapshot())
        private set

    fun begin(
        runId: Long,
        totalCount: Int,
        mode: PingScanMode = PingScanMode.FAST,
        scope: PingScope = PingScope.All,
    ) {
        val next = synchronized(lock) {
            currentRunId = runId
            startedAtMs = nowMs()
            lastEtaUpdateAtMs = 0L
            smoothedRatePerMs = null
            outcomes.clear()
            latencies.clear()
            maxCompleted = 0
            PingProgressSnapshot(
                runId = runId,
                phase = PingUiPhase.PREPARING,
                mode = mode,
                scopeLabel = scope.displayLabel(),
                totalCount = totalCount.coerceAtLeast(0),
            ).also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun onPhaseChange(runId: Long, phase: PingBatchPhase) {
        val uiPhase = when (phase) {
            PingBatchPhase.PREPARING -> PingUiPhase.PREPARING
            PingBatchPhase.RUNNING -> PingUiPhase.RUNNING
            PingBatchPhase.RETRYING -> PingUiPhase.RETRYING
            PingBatchPhase.WAITING_NETWORK -> PingUiPhase.WAITING_NETWORK
            PingBatchPhase.COMPLETED -> PingUiPhase.COMPLETED
            PingBatchPhase.CANCELLED -> PingUiPhase.CANCELLED
        }
        val next = synchronized(lock) {
            if (runId != currentRunId || !lastSnapshot.isActive) return
            if (uiPhase == PingUiPhase.COMPLETED) {
                buildCompletedLocked()
            } else if (uiPhase == PingUiPhase.CANCELLED) {
                buildTerminalLocked(PingUiPhase.CANCELLED, errorMessage = null)
            } else {
                buildActiveLocked(uiPhase)
            }.also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun onBatchResult(runId: Long, batch: Map<String, PingProbeResult>) {
        if (batch.isEmpty()) return
        val next = synchronized(lock) {
            if (runId != currentRunId || !lastSnapshot.isActive) return
            batch.forEach { (id, result) ->
                val kind = result.resolvedOutcomeKind()
                val previousKind = outcomes[id]
                // При повторной попытке никогда не ухудшаем уже подтверждённый REACHABLE результат.
                if (previousKind == PingOutcomeKind.REACHABLE && kind != PingOutcomeKind.REACHABLE) {
                    return@forEach
                }
                outcomes[id] = kind
                val delay = result.delayMs
                if (kind == PingOutcomeKind.REACHABLE && delay != null && delay >= 0L) {
                    latencies[id] = delay
                } else if (kind != PingOutcomeKind.REACHABLE) {
                    latencies.remove(id)
                }
            }
            val nextPhase = if (lastSnapshot.phase == PingUiPhase.PREPARING) {
                PingUiPhase.RUNNING
            } else {
                lastSnapshot.phase
            }
            buildActiveLocked(nextPhase).also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun complete(runId: Long, finalResults: Map<String, PingProbeResult> = emptyMap()) {
        val next = synchronized(lock) {
            if (runId != currentRunId) return
            if (!lastSnapshot.isActive) return
            if (finalResults.isNotEmpty() && lastSnapshot.isActive) {
                finalResults.forEach { (id, result) ->
                    val kind = result.resolvedOutcomeKind()
                    val previousKind = outcomes[id]
                    if (previousKind == PingOutcomeKind.REACHABLE && kind != PingOutcomeKind.REACHABLE) return@forEach
                    outcomes[id] = kind
                    val delay = result.delayMs
                    if (kind == PingOutcomeKind.REACHABLE && delay != null && delay >= 0L) {
                        latencies[id] = delay
                    } else if (kind != PingOutcomeKind.REACHABLE) {
                        latencies.remove(id)
                    }
                }
            }
            buildCompletedLocked().also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun cancel(runId: Long? = null) {
        val next = synchronized(lock) {
            if (runId != null && runId != currentRunId) return
            if (!lastSnapshot.isActive) return
            buildTerminalLocked(PingUiPhase.CANCELLED, errorMessage = null).also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun fail(runId: Long, message: String) {
        val next = synchronized(lock) {
            if (runId != currentRunId || !lastSnapshot.isActive) return
            buildTerminalLocked(PingUiPhase.ERROR, errorMessage = message).also { lastSnapshot = it }
        }
        snapshot = next
    }

    fun retryIds(): Set<String> = synchronized(lock) {
        outcomes.filterValues { kind ->
            kind != PingOutcomeKind.REACHABLE && kind != PingOutcomeKind.UNREACHABLE &&
                kind != PingOutcomeKind.CONFIG_ERROR
        }.keys
    }

    fun dismiss() {
        val next = synchronized(lock) {
            if (lastSnapshot.isActive) return
            PingProgressSnapshot().also { lastSnapshot = it }
        }
        snapshot = next
    }

    private fun countBreakdownLocked(): Triple<Int, Int, Int> {
        var reachable = 0
        var unreachable = 0
        var inconclusive = 0
        outcomes.values.forEach { kind ->
            when (kind) {
                PingOutcomeKind.REACHABLE -> reachable++
                PingOutcomeKind.UNREACHABLE, PingOutcomeKind.CONFIG_ERROR -> unreachable++
                PingOutcomeKind.TIMEOUT,
                PingOutcomeKind.INCONCLUSIVE,
                PingOutcomeKind.ROUTE_CHANGED,
                PingOutcomeKind.NO_INTERNET,
                PingOutcomeKind.CANCELLED,
                -> inconclusive++
            }
        }
        return Triple(reachable, unreachable, inconclusive)
    }

    private fun buildActiveLocked(phase: PingUiPhase): PingProgressSnapshot {
        val total = lastSnapshot.totalCount
        val rawCompleted = outcomes.size.coerceAtMost(total)
        maxCompleted = maxOf(maxCompleted, rawCompleted)
        val completed = maxCompleted
        val (reachable, unreachable, inconclusive) = countBreakdownLocked()
        val best = latencies.values.minOrNull()
        val now = nowMs()
        val elapsedMs = (now - startedAtMs).coerceAtLeast(0L)
        val rawFraction = if (total > 0) completed.toFloat() / total.toFloat() else 0f
        // До фактического завершения никогда не показываем 100%.
        val cappedFraction = rawFraction.coerceIn(0f, 0.99f)
        val cappedPercent = (cappedFraction * 100f).toInt().coerceIn(0, 99)
        val eta = computeSmoothedEtaLocked(completed, total, elapsedMs, now, phase)
        return lastSnapshot.copy(
            phase = phase,
            completedCount = completed,
            reachableCount = reachable,
            unreachableCount = unreachable,
            inconclusiveCount = inconclusive,
            bestLatencyMs = best,
            progressFraction = maxOf(lastSnapshot.progressFraction, cappedFraction),
            percent = maxOf(lastSnapshot.percent, cappedPercent),
            etaSeconds = eta,
            elapsedSeconds = (elapsedMs / 1_000L).toInt(),
        )
    }

    private fun buildCompletedLocked(): PingProgressSnapshot {
        val total = lastSnapshot.totalCount
        val completed = maxOf(maxCompleted, outcomes.size).coerceAtMost(total)
        val (reachable, unreachable, inconclusive) = countBreakdownLocked()
        val best = latencies.values.minOrNull()
        val elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L)
        return lastSnapshot.copy(
            phase = PingUiPhase.COMPLETED,
            offlineCount = outcomes.values.count { it == PingOutcomeKind.NO_INTERNET },
            completedCount = completed,
            reachableCount = reachable,
            unreachableCount = unreachable,
            inconclusiveCount = inconclusive,
            bestLatencyMs = best,
            progressFraction = 1f,
            percent = 100,
            etaSeconds = null,
            elapsedSeconds = (elapsedMs / 1_000L).toInt().coerceAtLeast(1),
        )
    }

    private fun buildTerminalLocked(phase: PingUiPhase, errorMessage: String?): PingProgressSnapshot {
        val total = lastSnapshot.totalCount
        val completed = maxOf(maxCompleted, outcomes.size).coerceAtMost(total)
        val (reachable, unreachable, inconclusive) = countBreakdownLocked()
        val best = latencies.values.minOrNull()
        val elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L)
        val fraction = if (total > 0) (completed.toFloat() / total.toFloat()).coerceIn(0f, 0.99f) else 0f
        return lastSnapshot.copy(
            phase = phase,
            completedCount = completed,
            reachableCount = reachable,
            unreachableCount = unreachable,
            inconclusiveCount = inconclusive,
            bestLatencyMs = best,
            progressFraction = maxOf(lastSnapshot.progressFraction, fraction),
            percent = maxOf(lastSnapshot.percent, (fraction * 100f).toInt().coerceIn(0, 99)),
            etaSeconds = null,
            elapsedSeconds = (elapsedMs / 1_000L).toInt(),
            errorMessage = errorMessage,
        )
    }

    private fun computeSmoothedEtaLocked(
        completed: Int,
        total: Int,
        elapsedMs: Long,
        now: Long,
        phase: PingUiPhase,
    ): Int? {
        if (phase != PingUiPhase.RUNNING) return null
        val remaining = (total - completed).coerceAtLeast(0)
        if (remaining == 0) return null
        val enoughSamples = completed >= 3 || (total > 0 && completed * 10 >= total)
        if (!enoughSamples || elapsedMs < 1_500L) return null
        val previousEta = lastSnapshot.etaSeconds
        if (lastEtaUpdateAtMs > 0L && now - lastEtaUpdateAtMs < 1_000L && previousEta != null) {
            return previousEta
        }
        val instantRate = completed.toDouble() / elapsedMs.toDouble()
        val alpha = 0.25
        val smoothed = smoothedRatePerMs?.let { prev -> prev * (1.0 - alpha) + instantRate * alpha } ?: instantRate
        smoothedRatePerMs = smoothed
        lastEtaUpdateAtMs = now
        if (smoothed <= 0.0) return previousEta
        val rawEtaSec = ceil((remaining.toDouble() / smoothed) / 1_000.0).toInt().coerceIn(1, 3_600)
        return rawEtaSec
    }
}
