package com.mirage.vpn.work

import android.content.Context
import android.os.SystemClock
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.GeoAssetsManager
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.MirageLogger
import com.mirage.vpn.data.MirageStorage
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.SubscriptionFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

data class AutoUpdateRunResult(
    val totalUrlSubs: Int,
    val updatedCount: Int,
    val failedCount: Int,
    val skipped: Boolean = false,
    val retry: Boolean = false,
)

object SubscriptionAutoUpdater {

    private const val TAG = "AutoUpdate"
    private val runMutex = Mutex()

    suspend fun runAutoUpdate(
        context: Context,
        trigger: String,
        allowRetry: Boolean = false,
    ): AutoUpdateRunResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        if (!runMutex.tryLock()) {
            MirageLogger.d(appCtx, TAG, "Автообновление уже выполняется, пропуск", mapOf("trigger" to trigger))
            return@withContext AutoUpdateRunResult(0, 0, 0, skipped = true, retry = true)
        }
        try {
            val result = runMutexLocked(appCtx, trigger, allowRetry)
            val latestSettings = MirageStorage.readSettings(appCtx)
            if (GeoAssetsManager.shouldAutoUpdate(latestSettings, GeoAssetsManager.hasValidGeoFiles(appCtx))) {
                runCatching { GeoAssetsManager.downloadAll(appCtx) }
            }
            result
        } finally {
            runMutex.unlock()
        }
    }

    private fun runMutexLocked(appCtx: Context, trigger: String, allowRetry: Boolean): AutoUpdateRunResult {
        if (!MirageStorage.readSettings(appCtx).autoUpdateEnabled) return AutoUpdateRunResult(0, 0, 0, skipped = true)
        val startMs = SystemClock.elapsedRealtime()
        val urlSubs = MirageStorage.readSubscriptions(appCtx).filter { !it.isManual && it.url.isNotBlank() }

        MirageLogger.i(
            appCtx,
            TAG,
            "Старт автообновления подписок",
            mapOf("trigger" to trigger, "count" to urlSubs.size),
        )

        val fetchedResults = ArrayList<Triple<SubscriptionGroup, FetchedSubscription, List<VpnProfile>>>(urlSubs.size)
        var failedCount = 0

        for (sub in urlSubs) {
            runCatching {
                SubscriptionFetcher.fetchAndParse(url = sub.url, context = appCtx)
            }.onSuccess { res ->
                fetchedResults.add(Triple(sub, res.fetched.copy(body = ""), res.profiles))
            }.onFailure { err ->
                failedCount++
                MirageLogger.w(
                    appCtx,
                    TAG,
                    "Ошибка автообновления подписки",
                    mapOf("subId" to sub.id, "name" to sub.name, "url" to sub.url, "trigger" to trigger),
                    err,
                )
            }
        }

        var updatedCount = 0
        if (fetchedResults.isNotEmpty()) {
            MirageStorage.editLibrary(appCtx) { current ->
                if (!MirageStorage.readSettings(appCtx).autoUpdateEnabled) return@editLibrary current
                fetchedResults.fold(current) { state, (original, fetched, profiles) ->
                    val next = SubscriptionManager.refreshExisting(state, original, fetched, profiles)
                    if (next != null) updatedCount++
                    next ?: state
                }
            }
        }
        val retry = allowRetry && failedCount > 0 && failedCount == urlSubs.size
        if (retry) return AutoUpdateRunResult(urlSubs.size, updatedCount, failedCount, retry = true)
        val nowMs = System.currentTimeMillis()
        MirageStorage.updateSettings(appCtx) { latest ->
            val saved = if (updatedCount > 0) latest.copy(lastAutoUpdateMs = nowMs) else latest
            if (saved.autoUpdateEnabled && saved.autoUpdateMode == AutoUpdateMode.DAILY_TIME) {
                SubscriptionAutoUpdateScheduler.syncSchedule(appCtx, saved, appendDaily = trigger == "workmanager")
            } else {
                saved.copy(nextAutoUpdateMs = AutoUpdateScheduleCalc.computeNextRunMs(saved, nowMs))
            }
        }

        VpnIpc.notifyLibraryUpdated(appCtx)

        val durationMs = SystemClock.elapsedRealtime() - startMs
        MirageLogger.i(
            appCtx,
            TAG,
            "Автообновление подписок завершено",
            mapOf(
                "trigger" to trigger,
                "total" to urlSubs.size,
                "updated" to updatedCount,
                "failed" to failedCount,
                "durationMs" to durationMs,
            ),
        )
        return AutoUpdateRunResult(urlSubs.size, updatedCount, failedCount)
    }
}
