package com.mirage.vpn.core

import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicBoolean

internal const val XRAY_PING_BATCH_SIZE = 5

internal data class PreparedXrayPing(val profile: VpnProfile, val config: String)

private sealed interface PingProgress {
    data class Started(val ids: Set<String>) : PingProgress
    data class Finished(val results: Map<String, PingProbeResult>, val isRetry: Boolean = false) : PingProgress
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun runProfilePingBatch(
    profiles: List<VpnProfile>,
    nativeWorkerCount: Int,
    isDirectNative: (VpnProfile) -> Boolean,
    prepare: suspend (VpnProfile) -> EnginePlan,
    probeNative: suspend (VpnProfile) -> PingProbeResult,
    probeXray: suspend (List<PreparedXrayPing>) -> List<PingProbeResult>,
    failure: (VpnProfile, Exception) -> PingProbeResult,
    onProfileStarting: (Set<String>) -> Unit,
    onBatchResult: (Map<String, PingProbeResult>) -> Unit,
    coalesceWindowMs: Long = 120L,
): Map<String, PingProbeResult> = runProfilePingBatchV2(
    profiles = profiles,
    scanConfig = PingScanConfig(
        mode = PingScanMode.DEEP,
        xrayBatchSize = XRAY_PING_BATCH_SIZE,
        minXrayBatchSize = XRAY_PING_BATCH_SIZE,
        nativeWorkerCount = nativeWorkerCount.coerceIn(1, 3),
        coalesceWindowMs = coalesceWindowMs,
        retryOnAlternate = false,
    ),
    isDirectNative = isDirectNative,
    prepare = prepare,
    probeNative = probeNative,
    probeXrayPrimary = probeXray,
    probeXrayRetry = null,
    failure = failure,
    onProfileStarting = onProfileStarting,
    onBatchResult = onBatchResult,
)

/**
 * Ускоренный планировщик пакетного URL-тестирования:
 *  - разделяет размер Xray-пакета (1..5, адаптивно при таймаутах) и число параллельных вызовов ядра (строго 1);
 *  - публикует первичные результаты сразу после завершения батча;
 *  - переносит повторную проверку по альтернативному URL в отдельную фазу [PingBatchPhase.RETRYING],
 *    чтобы проблемные серверы не тормозили основную очередь;
 *  - отслеживает доступность сети и при длительной потере корректно завершает проверку с сохранением уже полученных результатов.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun runProfilePingBatchV2(
    profiles: List<VpnProfile>,
    scanConfig: PingScanConfig,
    isDirectNative: (VpnProfile) -> Boolean,
    prepare: suspend (VpnProfile) -> EnginePlan,
    probeNative: suspend (VpnProfile) -> PingProbeResult,
    probeXrayPrimary: suspend (List<PreparedXrayPing>) -> List<PingProbeResult>,
    probeXrayRetry: (suspend (List<PreparedXrayPing>) -> List<PingProbeResult>)? = null,
    failure: (VpnProfile, Exception) -> PingProbeResult,
    onProfileStarting: (Set<String>) -> Unit,
    onBatchResult: (Map<String, PingProbeResult>) -> Unit,
    onRetryBatchResult: (Map<String, PingProbeResult>) -> Unit = onBatchResult,
    onPhaseChange: (PingBatchPhase) -> Unit = {},
    routeObserver: PingRouteObserver? = null,
    networkWaitStepMs: Long = 500L,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    maxConcurrentXrayBatches: Int = 1,
): Map<String, PingProbeResult> = coroutineScope {
    if (profiles.isEmpty()) {
        onPhaseChange(PingBatchPhase.COMPLETED)
        return@coroutineScope emptyMap()
    }
    require(maxConcurrentXrayBatches == 1) {
        "Параллельные вызовы libXray pingBatch не поддерживаются без подтверждённой потокобезопасности"
    }
    val coalesceWindowMs = scanConfig.coalesceWindowMs
    val maxBatchSize = scanConfig.safeXrayBatchSize
    val minBatchSize = scanConfig.safeMinXrayBatchSize
    val nativeWorkerCount = scanConfig.safeNativeWorkerCount

    onPhaseChange(PingBatchPhase.PREPARING)
    val xrayQueue = Channel<PreparedXrayPing>(maxBatchSize)
    val nativeQueue = Channel<VpnProfile>(Channel.UNLIMITED)
    val progress = Channel<PingProgress>(Channel.BUFFERED)
    val retryCandidates = ArrayList<PreparedXrayPing>()
    var retrying = false
    val networkLostAborted = AtomicBoolean(false)
    val routeChangedDuringRun = AtomicBoolean(false)
    val initialRoute = routeObserver?.observe()

    val publisher = async {
        val all = LinkedHashMap<String, PingProbeResult>(profiles.size)
        val started = mutableSetOf<String>()
        val finishedPrimary = linkedMapOf<String, PingProbeResult>()
        val finishedRetry = linkedMapOf<String, PingProbeResult>()
        fun collect(event: PingProgress) {
            when (event) {
                is PingProgress.Started -> started.addAll(event.ids)
                is PingProgress.Finished -> {
                    if (event.isRetry) finishedRetry.putAll(event.results)
                    else finishedPrimary.putAll(event.results)
                }
            }
        }
        while (true) {
            collect(progress.receiveCatching().getOrNull() ?: break)
            if (coalesceWindowMs <= 0L) {
                for (i in 1 until 64) {
                    val event = progress.tryReceive().getOrNull() ?: break
                    collect(event)
                }
            } else {
                val deadlineNs = System.nanoTime() + coalesceWindowMs * 1_000_000L
                for (i in 1 until 64) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val event = select<PingProgress?> {
                        progress.onReceiveCatching { it.getOrNull() }
                        onTimeout((remainingNs + 999_999L) / 1_000_000L) { null }
                    } ?: break
                    collect(event)
                }
            }
            ensureActive()
            started.removeAll(finishedPrimary.keys)
            started.removeAll(finishedRetry.keys)
            if (started.isNotEmpty()) onProfileStarting(started.toSet())
            if (finishedPrimary.isNotEmpty()) {
                all.putAll(finishedPrimary)
                onBatchResult(finishedPrimary.toMap())
            }
            if (finishedRetry.isNotEmpty()) {
                all.putAll(finishedRetry)
                onRetryBatchResult(finishedRetry.toMap())
            }
            started.clear()
            finishedPrimary.clear()
            finishedRetry.clear()
        }
        all
    }

    suspend fun awaitNetworkIfLost(): Boolean {
        val observer = routeObserver ?: return true
        val initial = initialRoute ?: return true
        if (!initial.tracked) return true
        val firstCheck = observer.observe()
        if (firstCheck.networkKey != null && firstCheck.validated) {
            if (firstCheck.compareWith(initial) == PingRouteStability.ROUTE_CHANGED) {
                routeChangedDuringRun.set(true)
            }
            return true
        }
        if (firstCheck.networkKey != null && !initial.validated) {
            // Если исходная сеть изначально не имела VALIDATED, не блокируем проверку.
            return true
        }
        onPhaseChange(PingBatchPhase.WAITING_NETWORK)
        val deadline = nowMs() + scanConfig.maxWaitForNetworkMs
        while (nowMs() < deadline) {
            ensureActive()
            delay(networkWaitStepMs)
            val snap = observer.observe()
            if (snap.networkKey != null && snap.validated) {
                if (snap.compareWith(initial) == PingRouteStability.ROUTE_CHANGED) {
                    routeChangedDuringRun.set(true)
                }
                onPhaseChange(if (retrying) PingBatchPhase.RETRYING else PingBatchPhase.RUNNING)
                return true
            }
        }
        networkLostAborted.set(true)
        return false
    }

    fun noInternetResult(): PingProbeResult = PingProbeResult(
        delayMs = null,
        error = "Нет доступа к интернету",
        failure = PingFailure.INCONCLUSIVE,
        outcomeKind = PingOutcomeKind.NO_INTERNET,
    )

    onPhaseChange(PingBatchPhase.RUNNING)
    val producer = async {
        try {
            val (directNative, toPrepare) = profiles.partition(isDirectNative)
            directNative.forEach {
                ensureActive()
                nativeQueue.send(it)
            }
            for (profile in toPrepare) {
                ensureActive()
                try {
                    val plan = prepare(profile)
                    if (plan.nativeHy2) nativeQueue.send(profile)
                    else xrayQueue.send(PreparedXrayPing(profile, plan.config))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    progress.send(PingProgress.Finished(mapOf(profile.id to failure(profile, e))))
                }
            }
        } finally {
            xrayQueue.close()
            nativeQueue.close()
        }
    }

    val nativeWorkers = List(nativeWorkerCount) {
        async {
            for (profile in nativeQueue) {
                ensureActive()
                if (networkLostAborted.get() || !awaitNetworkIfLost()) {
                    progress.send(PingProgress.Finished(mapOf(profile.id to noInternetResult())))
                    continue
                }
                progress.send(PingProgress.Started(setOf(profile.id)))
                val result = try {
                    probeNative(profile)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failure(profile, e)
                }
                ensureActive()
                progress.send(PingProgress.Finished(mapOf(profile.id to result)))
            }
        }
    }

    val xrayWorker = async {
        var currentBatchSize = maxBatchSize
        while (true) {
            val first = xrayQueue.receiveCatching().getOrNull() ?: break
            val batch = mutableListOf(first)
            val deadline = System.nanoTime() + 80_000_000L
            while (batch.size < currentBatchSize) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val next = select<PreparedXrayPing?> {
                    xrayQueue.onReceiveCatching { it.getOrNull() }
                    onTimeout((remaining + 999_999L) / 1_000_000L) { null }
                } ?: break
                batch.add(next)
            }
            ensureActive()
            if (networkLostAborted.get() || !awaitNetworkIfLost()) {
                val aborted = batch.associate { it.profile.id to noInternetResult() }
                progress.send(PingProgress.Finished(aborted))
                continue
            }
            progress.send(PingProgress.Started(batch.mapTo(linkedSetOf()) { it.profile.id }))
            val results = try {
                probeXrayPrimary(batch)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                batch.map { failure(it.profile, e) }
            }
            check(results.size == batch.size) { "Unexpected Xray ping result count" }
            ensureActive()

            var timeoutCount = 0
            val finishedMap = LinkedHashMap<String, PingProbeResult>(batch.size)
            for (i in batch.indices) {
                val item = batch[i]
                val res = results[i]
                val kind = res.resolvedOutcomeKind()
                if (kind == PingOutcomeKind.TIMEOUT) timeoutCount++
                if (kind == PingOutcomeKind.ROUTE_CHANGED) routeChangedDuringRun.set(true)
                finishedMap[item.profile.id] = res
                if (probeXrayRetry != null && scanConfig.retryOnAlternate &&
                    !networkLostAborted.get() &&
                    kind != PingOutcomeKind.REACHABLE &&
                    kind != PingOutcomeKind.CONFIG_ERROR &&
                    kind != PingOutcomeKind.ROUTE_CHANGED &&
                    kind != PingOutcomeKind.NO_INTERNET &&
                    kind != PingOutcomeKind.CANCELLED
                ) {
                    retryCandidates.add(item)
                }
            }
            progress.send(PingProgress.Finished(finishedMap, isRetry = false))

            // Адаптивный размер пакета при высокой доле таймаутов: снижает хвост ожидания.
            currentBatchSize = when {
                batch.size >= 2 && timeoutCount * 2 >= batch.size -> minBatchSize
                timeoutCount == 0 && currentBatchSize < maxBatchSize -> (currentBatchSize + 1).coerceAtMost(maxBatchSize)
                else -> currentBatchSize
            }
        }

        // Отдельная фаза повторных попыток по альтернативной цели (не тормозит основной проход).
        val maxRetries = (profiles.size * scanConfig.maxRetryRatio).toInt().coerceAtLeast(1)
        val toRetry = if (scanConfig.mode == PingScanMode.DEEP) {
            retryCandidates
        } else {
            retryCandidates.take(maxRetries)
        }
        if (probeXrayRetry != null && toRetry.isNotEmpty() && !networkLostAborted.get() && !routeChangedDuringRun.get()) {
            retrying = true
            onPhaseChange(PingBatchPhase.RETRYING)
            var idx = 0
            while (idx < toRetry.size) {
                ensureActive()
                if (networkLostAborted.get() || !awaitNetworkIfLost() || routeChangedDuringRun.get()) break
                val end = (idx + maxBatchSize).coerceAtMost(toRetry.size)
                val retryBatch = toRetry.subList(idx, end)
                idx = end
                // Failed FAST retries leave the primary result intact.
                val retried = try {
                    probeXrayRetry(retryBatch)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    continue
                }
                if (retried.size != retryBatch.size) continue
                ensureActive()
                if (retried.any { it.resolvedOutcomeKind() == PingOutcomeKind.ROUTE_CHANGED }) break
                val upgrades = LinkedHashMap<String, PingProbeResult>()
                for (i in retryBatch.indices) {
                    val res = retried[i]
                    if (res.delayMs != null || scanConfig.mode == PingScanMode.DEEP) {
                        upgrades[retryBatch[i].profile.id] = res.copy(isRetry = true)
                    }
                }
                if (upgrades.isNotEmpty()) {
                    progress.send(PingProgress.Finished(upgrades, isRetry = true))
                }
            }
        }
    }

    try {
        (nativeWorkers + producer + xrayWorker).awaitAll()
        progress.close()
        val finalResults = publisher.await()
        onPhaseChange(PingBatchPhase.COMPLETED)
        finalResults
    } catch (e: CancellationException) {
        onPhaseChange(PingBatchPhase.CANCELLED)
        throw e
    }
}
