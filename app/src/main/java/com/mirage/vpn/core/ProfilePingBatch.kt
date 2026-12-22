package com.mirage.vpn.core

import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

internal const val XRAY_PING_BATCH_SIZE = 5

internal data class PreparedXrayPing(val profile: VpnProfile, val config: String)

private sealed interface PingProgress {
    data class Started(val ids: Set<String>) : PingProgress
    data class Finished(val results: Map<String, PingProbeResult>) : PingProgress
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
): Map<String, PingProbeResult> = coroutineScope {
    val xrayQueue = Channel<PreparedXrayPing>(XRAY_PING_BATCH_SIZE)
    // This lane only retains references to input profiles, so native probes cannot
    // block preparation of later Xray configs.
    val nativeQueue = Channel<VpnProfile>(Channel.UNLIMITED)
    val progress = Channel<PingProgress>(Channel.BUFFERED)
    val publisher = async {
        val all = LinkedHashMap<String, PingProbeResult>(profiles.size)
        val started = mutableSetOf<String>()
        val finished = linkedMapOf<String, PingProbeResult>()
        fun collect(event: PingProgress) {
            when (event) {
                is PingProgress.Started -> started.addAll(event.ids)
                is PingProgress.Finished -> finished.putAll(event.results)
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
            started.removeAll(finished.keys)
            if (started.isNotEmpty()) onProfileStarting(started.toSet())
            if (finished.isNotEmpty()) {
                all.putAll(finished)
                onBatchResult(finished.toMap())
            }
            started.clear()
            finished.clear()
        }
        all
    }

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
        while (true) {
            val first = xrayQueue.receiveCatching().getOrNull() ?: break
            val batch = mutableListOf(first)
            for (i in 1 until XRAY_PING_BATCH_SIZE) {
                batch.add(xrayQueue.receiveCatching().getOrNull() ?: break)
            }
            ensureActive()
            progress.send(PingProgress.Started(batch.mapTo(linkedSetOf()) { it.profile.id }))
            val results = try {
                probeXray(batch)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                batch.map { failure(it.profile, e) }
            }
            check(results.size == batch.size) { "Unexpected Xray ping result count" }
            ensureActive()
            progress.send(PingProgress.Finished(batch.mapIndexed { i, item -> item.profile.id to results[i] }.toMap()))
        }
    }
    (nativeWorkers + producer + xrayWorker).awaitAll()
    progress.close()
    publisher.await()
}
