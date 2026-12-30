package com.mirage.vpn.data

import com.mirage.vpn.parser.BatchImportParser
import com.mirage.vpn.parser.BatchImportSummary
import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.ParsedBatchInput
import com.mirage.vpn.parser.SubscriptionFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal sealed interface ImportUrlIntent {
    val normalizedUrl: String

    data class CreateNew(override val normalizedUrl: String) : ImportUrlIntent
    data class RefreshExisting(val original: SubscriptionGroup) : ImportUrlIntent {
        override val normalizedUrl: String get() = SubscriptionGroup.normalizeUrl(original.url)
    }
}

internal data class BatchImportResult(
    val recognized: Boolean,
    val addedSubs: Int = 0,
    val updatedSubs: Int = 0,
    val staleSubs: Int = 0,
    val addedManual: Int = 0,
    val skippedManual: Int = 0,
    val unsupportedCount: Int = 0,
    val invalidCount: Int = 0,
    val failedUrls: Int = 0,
    val abortedByReset: Boolean = false,
    val summary: String,
    val failedLines: List<String> = emptyList(),
)

/**
 * Production batch import coordinator shared between [com.mirage.vpn.ui.MainViewModel.importBatch]
 * and JVM concurrency tests. Separates CreateNew vs RefreshExisting intents before network I/O,
 * re-validates state under the serialized library lock, and updates counters only after commit.
 */
internal object SubscriptionBatchImporter {

    suspend fun run(
        rawInput: String,
        parseInput: suspend (String) -> ParsedBatchInput = { BatchImportParser.parse(it) },
        readSettings: () -> AppSettings,
        readSubscriptions: () -> List<SubscriptionGroup>,
        fetchUrl: suspend (String) -> FetchedSubscriptionProfiles,
        editLibrary: suspend (
            canCommitBeforeMarker: () -> Boolean,
            transform: (LibraryState) -> LibraryState,
        ) -> Unit,
        onUnrecognized: (ParsedBatchInput) -> Unit = {},
        onUrlFetchFailed: (Throwable) -> Unit = {},
        onCommittedAfterEdit: suspend () -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): BatchImportResult {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()

        val parsedBatch = parseInput(rawInput)
        ctx.ensureActive()

        if (parsedBatch.subscriptionUrls.isEmpty() && parsedBatch.manualProfiles.isEmpty()) {
            onUnrecognized(parsedBatch)
            val msg = if (parsedBatch.unsupportedLines > 0 || parsedBatch.invalidLines > 0 || parsedBatch.firstError != null) {
                BatchImportSummary.format(
                    unsupportedCount = parsedBatch.unsupportedLines,
                    invalidCount = parsedBatch.invalidLines,
                    reason = parsedBatch.firstError
                        ?: "Проверьте ссылку или ключ и вставьте по одной записи на строку",
                )
            } else {
                "Импорт не удался. Проверьте ссылку или ключ и вставьте по одной записи на строку."
            }
            val fallbackFailedLines = rawInput.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            return BatchImportResult(
                recognized = false,
                unsupportedCount = parsedBatch.unsupportedLines,
                invalidCount = parsedBatch.invalidLines,
                summary = msg,
                failedLines = parsedBatch.failedLines.ifEmpty { fallbackFailedLines },
            )
        }

        // Capture generation and per-URL intent before network I/O without blocking caller/main thread.
        val (expectedResetGeneration, initialSubs) = withContext(ioDispatcher) {
            readSettings().adaptiveResetGeneration to readSubscriptions()
        }
        ctx.ensureActive()
        val intentsWithRaw = parsedBatch.subscriptionUrls.map { url ->
            val normalized = SubscriptionGroup.normalizeUrl(url)
            val existing = initialSubs.firstOrNull {
                !it.isManual && SubscriptionGroup.normalizeUrl(it.url) == normalized
            }
            val intent = if (existing != null) ImportUrlIntent.RefreshExisting(existing) else ImportUrlIntent.CreateNew(normalized)
            url to intent
        }

        val downloads = ArrayList<Pair<ImportUrlIntent, FetchedSubscriptionProfiles>>(intentsWithRaw.size)
        val failedUrlLines = ArrayList<String>()
        var failedUrls = 0
        var firstFailureReason: String? = parsedBatch.firstError

        for ((rawUrl, intent) in intentsWithRaw) {
            ctx.ensureActive()
            val result = try {
                Result.success(fetchUrl(intent.normalizedUrl))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                ctx.ensureActive()
                Result.failure(err)
            }
            result.onSuccess { fetched ->
                if (fetched.profiles.isNotEmpty()) {
                    downloads += intent to fetched.copy(fetched = fetched.fetched.copy(body = ""))
                } else {
                    failedUrls++
                    failedUrlLines += rawUrl
                    if (firstFailureReason == null) {
                        firstFailureReason = "В подписке не найдено поддерживаемых профилей"
                    }
                }
            }.onFailure { err ->
                failedUrls++
                failedUrlLines += rawUrl
                if (firstFailureReason == null) {
                    firstFailureReason = SubscriptionFetcher.safeUserMessage(err)
                }
                onUrlFetchFailed(err)
            }
        }

        ctx.ensureActive()

        var addedSubs = 0
        var updatedSubs = 0
        var staleSubs = 0
        var addedManual = 0
        var skippedManual = 0
        var abortedByReset = false

        if (downloads.isNotEmpty() || parsedBatch.manualProfiles.isNotEmpty()) {
            var pendingAddedSubs = 0
            var pendingUpdatedSubs = 0
            var pendingStaleSubs = 0
            var pendingAddedManual = 0
            var pendingSkippedManual = 0
            var pendingAbortedByReset = false

            editLibrary({ ctx.isActive }) { current ->
                if (!ctx.isActive) {
                    throw CancellationException("Импорт отменён до записи")
                }
                val latestResetGeneration = readSettings().adaptiveResetGeneration
                if (latestResetGeneration != expectedResetGeneration) {
                    pendingAddedSubs = 0
                    pendingUpdatedSubs = 0
                    pendingStaleSubs = downloads.size
                    pendingAddedManual = 0
                    pendingSkippedManual = 0
                    pendingAbortedByReset = true
                    return@editLibrary current
                }

                var state = current
                var localAddedSubs = 0
                var localUpdatedSubs = 0
                var localStaleSubs = 0

                for ((intent, downloaded) in downloads) {
                    when (intent) {
                        is ImportUrlIntent.RefreshExisting -> {
                            val next = SubscriptionManager.refreshExisting(
                                state = state,
                                original = intent.original,
                                fetched = downloaded.fetched,
                                profiles = downloaded.profiles,
                                expectedResetGeneration = expectedResetGeneration,
                                currentResetGeneration = latestResetGeneration,
                            )
                            if (next != null) {
                                state = next
                                localUpdatedSubs++
                            } else {
                                localStaleSubs++
                            }
                        }

                        is ImportUrlIntent.CreateNew -> {
                            val alreadyExists = state.subscriptions.any {
                                !it.isManual && SubscriptionGroup.normalizeUrl(it.url) == intent.normalizedUrl
                            }
                            if (alreadyExists) {
                                localStaleSubs++
                            } else {
                                val (next, updated) = SubscriptionManager.upsertUrlSubscription(
                                    state,
                                    downloaded.fetched,
                                    downloaded.profiles,
                                )
                                if (next !== state && !updated) {
                                    state = next
                                    localAddedSubs++
                                } else {
                                    localStaleSubs++
                                }
                            }
                        }
                    }
                }

                val (nextState, added, skipped) = SubscriptionManager.addManualKeys(state, parsedBatch.manualProfiles)
                pendingAddedSubs = localAddedSubs
                pendingUpdatedSubs = localUpdatedSubs
                pendingStaleSubs = localStaleSubs
                pendingAddedManual = added
                pendingSkippedManual = skipped
                pendingAbortedByReset = false
                nextState
            }

            // Counters reflect only the committed library write.
            addedSubs = pendingAddedSubs
            updatedSubs = pendingUpdatedSubs
            staleSubs = pendingStaleSubs
            addedManual = pendingAddedManual
            skippedManual = pendingSkippedManual
            abortedByReset = pendingAbortedByReset

            if (addedSubs > 0 || updatedSubs > 0 || addedManual > 0) {
                withContext(NonCancellable) {
                    onCommittedAfterEdit()
                }
            }
            ctx.ensureActive()
        }

        val summaryReason = firstFailureReason ?: when {
            abortedByReset -> "Библиотека была изменена во время загрузки"
            staleSubs > 0 && addedSubs == 0 && updatedSubs == 0 && addedManual == 0 ->
                "Подписка удалена или уже обновлена"
            else -> null
        }

        val summary = BatchImportSummary.format(
            addedSubs = addedSubs,
            updatedSubs = updatedSubs,
            addedManual = addedManual,
            skippedManual = skippedManual,
            unsupportedCount = parsedBatch.unsupportedLines,
            invalidCount = parsedBatch.invalidLines,
            failedUrls = failedUrls,
            reason = summaryReason,
        )

        val resultFailedLines = if (abortedByReset) {
            rawInput.lines().map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            parsedBatch.failedLines + failedUrlLines
        }

        return BatchImportResult(
            recognized = true,
            addedSubs = addedSubs,
            updatedSubs = updatedSubs,
            staleSubs = staleSubs,
            addedManual = addedManual,
            skippedManual = skippedManual,
            unsupportedCount = parsedBatch.unsupportedLines,
            invalidCount = parsedBatch.invalidLines,
            failedUrls = failedUrls,
            abortedByReset = abortedByReset,
            summary = summary,
            failedLines = resultFailedLines,
        )
    }
}
