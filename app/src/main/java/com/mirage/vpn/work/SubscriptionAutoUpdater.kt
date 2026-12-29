package com.mirage.vpn.work

import android.content.Context
import android.os.SystemClock
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.AutoUpdateMode
import com.mirage.vpn.data.AutoUpdateScheduleCalc
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.data.NullSpaceLogger
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnIpc
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.SubscriptionFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
        currentCoroutineContext().ensureActive()
        val appCtx = context.applicationContext
        if (!runMutex.tryLock()) {
            NullSpaceLogger.d(appCtx, TAG, "Автообновление уже выполняется, пропуск", mapOf("trigger" to trigger))
            return@withContext AutoUpdateRunResult(0, 0, 0, skipped = true, retry = allowRetry)
        }
        try {
            val committedOperationId = java.util.concurrent.atomic.AtomicReference<String?>(null)
            runAutoUpdateWithDependencies(
                trigger = trigger,
                allowRetry = allowRetry,
                readSettings = { NullSpaceStorage.readSettings(appCtx) },
                readSubscriptions = { NullSpaceStorage.readSubscriptions(appCtx) },
                fetchSubscription = { sub ->
                    SubscriptionFetcher.fetchAndParseCancellable(url = sub.url, context = appCtx)
                },
                editLibrary = { canCommitBeforeMarker, transform ->
                    val edit = NullSpaceStorage.editLibrary(
                        context = appCtx,
                        recordLibraryUpdatedEffect = true,
                        canCommitBeforeMarker = canCommitBeforeMarker,
                        transform = transform,
                    )
                    if (edit.changed) {
                        committedOperationId.set(edit.operationId)
                    }
                },
                updateSettings = { transform ->
                    NullSpaceStorage.updateSettings(appCtx, transform)
                },
                syncDailySchedule = { saved, appendDaily ->
                    SubscriptionAutoUpdateScheduler.syncScheduleAwaiting(
                        context = appCtx,
                        settings = saved,
                        forceReschedule = true,
                        appendDaily = appendDaily,
                    )
                },
                notifyLibraryUpdated = {
                    VpnIpc.notifyLibraryUpdated(appCtx)
                    val opId = committedOperationId.get()
                    if (opId != null) {
                        runCatching {
                            NullSpaceStorage.updatePendingEffects(appCtx) { list ->
                                list.map { effect ->
                                    if (effect.operationId == opId) {
                                        effect.copy(notifyLibraryUpdated = false)
                                    } else {
                                        effect
                                    }
                                }
                            }
                        }
                    }
                },
                nowMs = { System.currentTimeMillis() },
                elapsedMs = { SystemClock.elapsedRealtime() },
                logInfo = { msg, params -> NullSpaceLogger.i(appCtx, TAG, msg, params) },
                logWarn = { msg, params -> NullSpaceLogger.w(appCtx, TAG, msg, params) },
            )
        } finally {
            runMutex.unlock()
        }
    }

    internal suspend fun runAutoUpdateWithDependencies(
        trigger: String,
        allowRetry: Boolean,
        readSettings: () -> AppSettings,
        readSubscriptions: () -> List<SubscriptionGroup>,
        fetchSubscription: suspend (SubscriptionGroup) -> FetchedSubscriptionProfiles,
        editLibrary: (
            canCommitBeforeMarker: () -> Boolean,
            transform: (LibraryState) -> LibraryState,
        ) -> Unit,
        updateSettings: (transform: (AppSettings) -> AppSettings) -> Unit,
        syncDailySchedule: suspend (AppSettings, Boolean) -> AppSettings,
        notifyLibraryUpdated: () -> Unit,
        nowMs: () -> Long = { System.currentTimeMillis() },
        elapsedMs: () -> Long = { 0L },
        logInfo: (String, Map<String, Any?>) -> Unit = { _, _ -> },
        logWarn: (String, Map<String, Any?>) -> Unit = { _, _ -> },
    ): AutoUpdateRunResult {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()

        val initialSettings = readSettings()
        if (!initialSettings.autoUpdateEnabled) return AutoUpdateRunResult(0, 0, 0, skipped = true)
        val expectedResetGeneration = initialSettings.adaptiveResetGeneration
        val startMs = elapsedMs()
        val urlSubs = readSubscriptions().filter { !it.isManual && it.url.isNotBlank() }

        logInfo("Старт автообновления подписок", mapOf("trigger" to trigger, "count" to urlSubs.size))

        val fetchedResults = ArrayList<Triple<SubscriptionGroup, FetchedSubscription, List<VpnProfile>>>(urlSubs.size)
        var failedCount = 0

        for ((index, sub) in urlSubs.withIndex()) {
            ctx.ensureActive()
            // The previous request may have taken long enough for the user to
            // revoke consent, restore the library or replace a queued URL.
            if (index > 0) {
                val latest = readSettings()
                if (!latest.autoUpdateEnabled || latest.adaptiveResetGeneration != expectedResetGeneration) {
                    return AutoUpdateRunResult(urlSubs.size, 0, failedCount, skipped = true)
                }
                val current = readSubscriptions().singleOrNull { it.id == sub.id } ?: continue
                if (current.isManual || current.url != sub.url || current.lastUpdatedMs != sub.lastUpdatedMs) continue
                ctx.ensureActive()
            }
            try {
                val res = fetchSubscription(sub)
                ctx.ensureActive()
                if (res.profiles.isNotEmpty()) {
                    fetchedResults.add(Triple(sub, res.fetched.copy(body = ""), res.profiles))
                } else {
                    failedCount++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                ctx.ensureActive()
                failedCount++
                logWarn(
                    "Ошибка автообновления подписки",
                    mapOf("subId" to sub.id, "trigger" to trigger, "code" to LogSanitizer.classifyFailureCode(err)),
                )
            }
        }

        ctx.ensureActive()

        var updatedCount = 0
        var libraryCommitted = false
        var abortedByStateChange = false
        if (fetchedResults.isNotEmpty()) {
            editLibrary({ ctx.isActive }) { current ->
                if (!ctx.isActive) {
                    throw CancellationException("Автообновление отменено до записи")
                }
                val latestSettings = readSettings()
                if (!latestSettings.autoUpdateEnabled ||
                    latestSettings.adaptiveResetGeneration != expectedResetGeneration
                ) {
                    abortedByStateChange = true
                    return@editLibrary current
                }
                updatedCount = 0
                fetchedResults.fold(current) { state, (original, fetched, profiles) ->
                    val next = SubscriptionManager.refreshExisting(
                        state = state,
                        original = original,
                        fetched = fetched,
                        profiles = profiles,
                        expectedResetGeneration = expectedResetGeneration,
                        currentResetGeneration = latestSettings.adaptiveResetGeneration,
                    )
                    if (next != null) updatedCount++
                    next ?: state
                }
            }
            libraryCommitted = updatedCount > 0
        } else {
            val latestSettings = readSettings()
            if (!latestSettings.autoUpdateEnabled ||
                latestSettings.adaptiveResetGeneration != expectedResetGeneration
            ) {
                abortedByStateChange = true
            }
        }

        var libraryUpdateNotified = false
        fun finishLibraryNotificationOnce() {
            if (libraryCommitted && !libraryUpdateNotified) {
                libraryUpdateNotified = true
                notifyLibraryUpdated()
            }
        }

        if (!ctx.isActive) {
            finishLibraryNotificationOnce()
            ctx.ensureActive()
        }
        if (abortedByStateChange) {
            return AutoUpdateRunResult(urlSubs.size, 0, failedCount, skipped = true)
        }

        val retry = allowRetry && failedCount > 0 && fetchedResults.isEmpty()
        if (retry) return AutoUpdateRunResult(urlSubs.size, updatedCount, failedCount, retry = true)

        val currentNowMs = nowMs()
        var settingsUpdated = false
        var dailyScheduleSnapshot: AppSettings? = null
        try {
            updateSettings { latest ->
                if (!ctx.isActive) {
                    throw CancellationException("Автообновление отменено до обновления настроек")
                }
                if (!latest.autoUpdateEnabled || latest.adaptiveResetGeneration != expectedResetGeneration) {
                    return@updateSettings latest
                }
                settingsUpdated = true
                val saved = if (updatedCount > 0) latest.copy(lastAutoUpdateMs = currentNowMs) else latest
                if (saved.autoUpdateMode == AutoUpdateMode.DAILY_TIME) {
                    dailyScheduleSnapshot = saved
                    saved
                } else {
                    saved.copy(nextAutoUpdateMs = AutoUpdateScheduleCalc.computeNextRunMs(saved, currentNowMs))
                }
            }

            val dailySnapshot = dailyScheduleSnapshot
            if (settingsUpdated && dailySnapshot != null) {
                ctx.ensureActive()
                val expectedScheduleFp = com.mirage.vpn.data.LibraryFileStore.scheduleFingerprint(dailySnapshot)
                val scheduled = syncDailySchedule(dailySnapshot, trigger == "workmanager")
                ctx.ensureActive()
                var resyncTarget: AppSettings? = null
                updateSettings { latest ->
                    if (!ctx.isActive) {
                        throw CancellationException("Автообновление отменено до записи времени следующего запуска")
                    }
                    val stillCurrent = latest.autoUpdateEnabled &&
                        latest.adaptiveResetGeneration == expectedResetGeneration &&
                        com.mirage.vpn.data.LibraryFileStore.scheduleFingerprint(latest) == expectedScheduleFp
                    if (stillCurrent) {
                        latest.copy(nextAutoUpdateMs = scheduled.nextAutoUpdateMs)
                    } else {
                        resyncTarget = latest
                        latest
                    }
                }
                val compensate = resyncTarget
                if (compensate != null) {
                    try {
                        syncDailySchedule(compensate, false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        // Ошибку компенсационного снятия подхватит следующий reconcile / onResumeSync.
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (!ctx.isActive) {
                finishLibraryNotificationOnce()
            }
            throw cancelled
        }

        if (libraryCommitted) {
            finishLibraryNotificationOnce()
        }

        val durationMs = elapsedMs() - startMs
        logInfo(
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
