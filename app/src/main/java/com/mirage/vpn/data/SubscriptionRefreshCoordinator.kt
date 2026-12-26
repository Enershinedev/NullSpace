package com.mirage.vpn.data

import com.mirage.vpn.parser.FetchedSubscriptionProfiles
import com.mirage.vpn.parser.SafeSubscriptionException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Координатор ручного обновления одной подписки.
 * Согласует отмену корутины с публикацией маркера коммита и завершением post-commit эффектов.
 */
internal object SubscriptionRefreshCoordinator {

    suspend fun run(
        group: SubscriptionGroup,
        expectedResetGeneration: Long,
        fetchSubscription: suspend (url: String) -> FetchedSubscriptionProfiles,
        readCurrentResetGeneration: () -> Long,
        editLibrary: suspend (
            canCommitBeforeMarker: () -> Boolean,
            transform: (LibraryState) -> LibraryState,
        ) -> LibraryEdit,
        onCommittedAfterEdit: suspend (LibraryEdit) -> Unit = {},
    ): Int {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val res = fetchSubscription(group.url)
        ctx.ensureActive()
        val saved = editLibrary({ ctx.isActive }) { current ->
            ctx.ensureActive()
            val currentResetGeneration = readCurrentResetGeneration()
            SubscriptionManager.refreshExisting(
                state = current,
                original = group,
                fetched = res.fetched,
                profiles = res.profiles,
                expectedResetGeneration = expectedResetGeneration,
                currentResetGeneration = currentResetGeneration,
            ) ?: throw SafeSubscriptionException("Подписка удалена или уже обновлена")
        }
        if (saved.changed) {
            withContext(NonCancellable) {
                onCommittedAfterEdit(saved)
            }
        }
        ctx.ensureActive()
        return res.profiles.size
    }
}
