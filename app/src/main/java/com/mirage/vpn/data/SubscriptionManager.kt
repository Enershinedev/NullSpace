package com.mirage.vpn.data

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingFailure
import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.resolvedOutcomeKind
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.ProfileConfigValidator
import com.mirage.vpn.parser.ShareLinkParsers

data class LibraryState(
    val subscriptions: List<SubscriptionGroup>,
    val profiles: List<VpnProfile>,
    val selectedProfileId: String?,
)

internal data class LibraryEdit(
    val before: LibraryState,
    val after: LibraryState,
    val committedSettings: AppSettings? = null,
    val operationId: String? = null,
    val historyCleared: Boolean = true,
) {
    val changed: Boolean get() = before != after
}

object SubscriptionManager {

    fun refreshExisting(
        state: LibraryState,
        original: SubscriptionGroup,
        fetched: FetchedSubscription,
        profiles: List<VpnProfile>,
        expectedResetGeneration: Long? = null,
        currentResetGeneration: Long? = null,
    ): LibraryState? {
        if (expectedResetGeneration != null && currentResetGeneration != null &&
            expectedResetGeneration != currentResetGeneration
        ) return null
        val existing = state.subscriptions.firstOrNull { it.id == original.id } ?: return null
        if (existing.isManual || existing.url != original.url || existing.lastUpdatedMs != original.lastUpdatedMs ||
            SubscriptionGroup.normalizeUrl(fetched.info.url) != SubscriptionGroup.normalizeUrl(existing.url)
        ) return null
        // Upsert validates every profile. An invalid batch returns the original state without an update.
        val (updated, replaced) = upsertUrlSubscription(state, fetched, profiles)
        return updated.takeIf { replaced }
    }

    fun upsertUrlSubscription(
        state: LibraryState,
        fetched: FetchedSubscription,
        parsedRawProfiles: List<VpnProfile>,
    ): Pair<LibraryState, Boolean> {
        if (parsedRawProfiles.isEmpty() || parsedRawProfiles.any { !ProfileConfigValidator.isUsable(it) }) {
            return state to false
        }
        val normalizedUrl = SubscriptionGroup.normalizeUrl(fetched.info.url)
        val existing = state.subscriptions.firstOrNull {
            !it.isManual && SubscriptionGroup.normalizeUrl(it.url) == normalizedUrl
        }
        val subId = existing?.id ?: SubscriptionGroup.idForUrl(normalizedUrl)

        val previousOfSub = state.profiles.filter { it.subscriptionId == subId }
        val prevById = previousOfSub.associateBy { it.id }
        val prevByDedup by lazy(LazyThreadSafetyMode.NONE) { previousOfSub.groupBy { it.dedupKey } }
        val prevByEndpoint by lazy(LazyThreadSafetyMode.NONE) { previousOfSub.groupBy { endpointKey(it) } }
        val newByEndpointCount by lazy(LazyThreadSafetyMode.NONE) { parsedRawProfiles.groupingBy { endpointKey(it) }.eachCount() }
        val matchedPrevIds = HashSet<String>(previousOfSub.size * 2)

        val counts = HashMap<String, Int>()
        val scopedProfiles = parsedRawProfiles.mapIndexed { idx, raw ->
            val key = raw.dedupKey.ifBlank {
                ShareLinkParsers.canonicalDedupKey(raw.rawUri, raw.configJson)
            }
            val occ = counts.getOrDefault(key, 0)
            counts[key] = occ + 1
            val newId = ShareLinkParsers.scopedProfileId(subId, key, occ)
            val directPrev = prevById[newId] ?: prevByDedup[key]?.getOrNull(occ)
            val prev = directPrev ?: run {
                // Unique (protocol, address, port) fallback preserves user favorites/customName
                // when a provider rotates credentials on the same server (SEC-06).
                val ep = endpointKey(raw)
                val prevCandidates = prevByEndpoint[ep]
                if (prevCandidates != null && prevCandidates.size == 1 && newByEndpointCount[ep] == 1) {
                    prevCandidates[0].takeIf { it.id !in matchedPrevIds }
                } else {
                    null
                }
            }
            if (prev != null) matchedPrevIds.add(prev.id)
            val previousPing = prev?.takeIf(raw::hasSameConnectionConfig)
            val keepCustomName = prev != null && prev.customName && prev.name.isNotBlank()
            raw.copy(
                id = newId,
                name = if (keepCustomName) prev.name else raw.name,
                customName = keepCustomName,
                subscriptionId = subId,
                originalOrder = idx,
                dedupKey = key,
                isFavorite = prev?.isFavorite ?: false,
                latencyMs = previousPing?.latencyMs,
                pingStatus = previousPing?.pingStatus ?: PingStatus.UNTESTED,
                lastPingError = previousPing?.lastPingError,
                pingMeasurement = previousPing?.pingMeasurement,
            )
        }

        val resolvedName = when {
            existing != null && existing.customName -> existing.name
            fetched.info.title.isNotBlank() -> fetched.info.title
            existing != null && existing.name.isNotBlank() -> existing.name
            else -> SubscriptionGroup.deriveNameFromUrl(normalizedUrl)
        }

        val effectiveLastUpdatedMs = if (existing != null && fetched.info.lastUpdatedMs <= existing.lastUpdatedMs) {
            existing.lastUpdatedMs + 1L
        } else {
            fetched.info.lastUpdatedMs
        }

        val updatedGroup = SubscriptionGroup(
            id = subId,
            name = resolvedName,
            url = normalizedUrl,
            isManual = false,
            provider = fetched.info.provider,
            uploadBytes = fetched.info.uploadBytes,
            downloadBytes = fetched.info.downloadBytes,
            totalBytes = fetched.info.totalBytes,
            expireEpochSec = fetched.info.expireEpochSec,
            updateIntervalHours = fetched.info.updateIntervalHours,
            lastUpdatedMs = effectiveLastUpdatedMs,
            isCollapsed = existing?.isCollapsed ?: false,
            isFavorite = existing?.isFavorite ?: false,
            sortMode = existing?.sortMode ?: ServerSortMode.DEFAULT,
            customName = existing?.customName ?: false,
        )

        val updatedSubs = if (existing != null) {
            state.subscriptions.map { if (it.id == subId) updatedGroup else it }
        } else {
            state.subscriptions + updatedGroup
        }

        val untouchedProfiles = state.profiles.filterNot { it.subscriptionId == subId }
        val updatedProfiles = untouchedProfiles + scopedProfiles

        val nextSelected = resolveSelectedProfileId(
            previousSelectedId = state.selectedProfileId,
            previousSubProfiles = previousOfSub,
            newSubProfiles = scopedProfiles,
            allProfiles = updatedProfiles,
        )

        return LibraryState(updatedSubs, updatedProfiles, nextSelected) to (existing != null)
    }

    fun addManualKeys(
        state: LibraryState,
        incomingProfiles: List<VpnProfile>,
    ): Triple<LibraryState, Int, Int> {
        if (incomingProfiles.isEmpty()) return Triple(state, 0, 0)

        val existingManual = state.profiles.filter { it.subscriptionId == SubscriptionGroup.MANUAL_GROUP_ID }
        val seenKeys = existingManual.mapTo(HashSet()) {
            it.dedupKey.ifBlank { ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson) }
        }

        var nextOrder = (existingManual.maxOfOrNull { it.originalOrder } ?: -1) + 1
        val toAppend = ArrayList<VpnProfile>()
        var skipped = 0

        for (raw in incomingProfiles) {
            if (!ProfileConfigValidator.isUsable(raw)) continue
            val key = raw.dedupKey.ifBlank {
                ShareLinkParsers.canonicalDedupKey(raw.rawUri, raw.configJson)
            }
            if (!seenKeys.add(key)) {
                skipped++
                continue
            }
            toAppend.add(
                raw.copy(
                    id = ShareLinkParsers.scopedProfileId(SubscriptionGroup.MANUAL_GROUP_ID, key, 0),
                    subscriptionId = SubscriptionGroup.MANUAL_GROUP_ID,
                    originalOrder = nextOrder++,
                    dedupKey = key,
                ),
            )
        }

        if (toAppend.isEmpty()) {
            return Triple(state, 0, skipped)
        }

        val hasManualGroup = state.subscriptions.any { it.id == SubscriptionGroup.MANUAL_GROUP_ID }
        val updatedSubs = if (hasManualGroup) {
            state.subscriptions
        } else {
            state.subscriptions + SubscriptionGroup.manualGroup()
        }

        val updatedProfiles = state.profiles + toAppend
        val nextSelected = state.selectedProfileId?.takeIf { id -> updatedProfiles.any { it.id == id } }
            ?: toAppend.first().id

        return Triple(LibraryState(updatedSubs, updatedProfiles, nextSelected), toAppend.size, skipped)
    }

    fun renameSubscription(state: LibraryState, subscriptionId: String, newName: String): LibraryState {
        val clean = newName.trim()
        if (clean.isEmpty()) return state
        return state.copy(
            subscriptions = state.subscriptions.map { g ->
                if (g.id == subscriptionId) g.copy(name = clean, customName = true) else g
            },
        )
    }

    fun renameProfile(state: LibraryState, profileId: String, newName: String): LibraryState {
        val clean = newName.trim()
        if (clean.isEmpty()) return state
        return state.copy(
            profiles = state.profiles.map { p ->
                if (p.id == profileId) p.copy(name = clean, customName = true) else p
            },
        )
    }

    fun deleteSubscription(state: LibraryState, subscriptionId: String): LibraryState {
        val remainingSubs = state.subscriptions.filterNot { it.id == subscriptionId }
        val remainingProfiles = state.profiles.filterNot { it.subscriptionId == subscriptionId }
        if (remainingSubs == state.subscriptions && remainingProfiles == state.profiles) return state
        val nextSelected = state.selectedProfileId?.takeIf { id -> remainingProfiles.any { it.id == id } }
            ?: remainingProfiles.firstOrNull()?.id
        return LibraryState(remainingSubs, remainingProfiles, nextSelected)
    }

    fun deleteProfile(state: LibraryState, profileId: String): LibraryState {
        val target = state.profiles.firstOrNull { it.id == profileId } ?: return state
        val remainingProfiles = state.profiles.filterNot { it.id == profileId }
        val remainingSubs = if (target.subscriptionId == SubscriptionGroup.MANUAL_GROUP_ID &&
            remainingProfiles.none { it.subscriptionId == SubscriptionGroup.MANUAL_GROUP_ID }
        ) {
            state.subscriptions.filterNot { it.id == SubscriptionGroup.MANUAL_GROUP_ID }
        } else {
            state.subscriptions
        }
        val nextSelected = state.selectedProfileId?.takeIf { id -> remainingProfiles.any { it.id == id } }
            ?: remainingProfiles.firstOrNull()?.id
        return LibraryState(remainingSubs, remainingProfiles, nextSelected)
    }

    fun toggleSubscriptionCollapsed(state: LibraryState, subscriptionId: String): LibraryState =
        state.copy(
            subscriptions = state.subscriptions.map { g ->
                if (g.id == subscriptionId) g.copy(isCollapsed = !g.isCollapsed) else g
            },
        )

    fun toggleSubscriptionFavorite(state: LibraryState, subscriptionId: String): LibraryState =
        state.copy(
            subscriptions = state.subscriptions.map { g ->
                if (g.id == subscriptionId) g.copy(isFavorite = !g.isFavorite) else g
            },
        )

    fun toggleProfileFavorite(state: LibraryState, profileId: String): LibraryState =
        state.copy(
            profiles = state.profiles.map { p ->
                if (p.id == profileId) p.copy(isFavorite = !p.isFavorite) else p
            },
        )

    fun setSubscriptionSortMode(state: LibraryState, subscriptionId: String, mode: ServerSortMode): LibraryState =
        state.copy(
            subscriptions = state.subscriptions.map { g ->
                if (g.id == subscriptionId) g.copy(sortMode = mode) else g
            },
        )

    fun applyPingResults(
        state: LibraryState,
        results: Map<String, PingProbeResult>,
        testedProfiles: Map<String, VpnProfile>,
        expectedHy2ViaXray: Boolean? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): LibraryState {
        if (results.isEmpty()) return state
        return state.copy(
            profiles = state.profiles.map { p ->
                val res = results[p.id] ?: return@map p
                val tested = testedProfiles[p.id] ?: return@map p
                if (tested.id != p.id || !p.hasSameConnectionConfig(tested)) return@map p
                when (res.resolvedOutcomeKind()) {
                    PingOutcomeKind.ROUTE_CHANGED, PingOutcomeKind.NO_INTERNET, PingOutcomeKind.CANCELLED -> return@map p
                    else -> Unit
                }
                if (res.delayMs != null && res.delayMs < 0L) return@map p
                val measurement = res.measurement
                if (measurement != null && measurement.measuredAtMs !in 1..nowMs) return@map p
                if (p.protocol == ProfileProtocol.HYSTERIA2 &&
                    expectedHy2ViaXray != null &&
                    measurement != null &&
                    measurement.hy2ViaXray != expectedHy2ViaXray
                ) {
                    return@map p
                }
                val previousTime = p.pingMeasurement?.measuredAtMs?.takeIf { it in 1..nowMs }
                val resultTime = measurement?.measuredAtMs
                if (previousTime != null && (resultTime == null || resultTime <= previousTime)) return@map p
                if (res.delayMs != null) {
                    p.copy(
                        latencyMs = res.delayMs,
                        pingStatus = PingStatus.REACHABLE,
                        lastPingError = null,
                        pingMeasurement = measurement,
                    )
                } else {
                    p.copy(
                        latencyMs = null,
                        pingStatus = when (res.failure) {
                            PingFailure.CONFIG_ERROR -> PingStatus.CONFIG_ERROR
                            PingFailure.INCONCLUSIVE -> PingStatus.INCONCLUSIVE
                        },
                        lastPingError = res.error ?: "Доступ не подтверждён",
                        pingMeasurement = measurement,
                    )
                }
            },
        )
    }

    fun orderedSubscriptions(subscriptions: List<SubscriptionGroup>): List<SubscriptionGroup> =
        subscriptions.filter { it.isFavorite } + subscriptions.filterNot { it.isFavorite }

    private fun endpointKey(profile: VpnProfile): Triple<ProfileProtocol, String, Int> =
        Triple(profile.protocol, profile.address.trim().removeSuffix(".").lowercase(), profile.port)

    private fun resolveSelectedProfileId(
        previousSelectedId: String?,
        previousSubProfiles: List<VpnProfile>,
        newSubProfiles: List<VpnProfile>,
        allProfiles: List<VpnProfile>,
    ): String? {
        if (previousSelectedId != null && allProfiles.any { it.id == previousSelectedId }) {
            return previousSelectedId
        }
        val prevSelected = previousSubProfiles.firstOrNull { it.id == previousSelectedId }
        if (prevSelected != null) {
            val matched = newSubProfiles.firstOrNull { it.dedupKey == prevSelected.dedupKey }
            if (matched != null) return matched.id
            val ep = endpointKey(prevSelected)
            if (previousSubProfiles.count { endpointKey(it) == ep } == 1) {
                val epMatches = newSubProfiles.filter { endpointKey(it) == ep }
                if (epMatches.size == 1) return epMatches[0].id
            }
            return newSubProfiles.firstOrNull()?.id ?: allProfiles.firstOrNull()?.id
        }
        return allProfiles.firstOrNull()?.id
    }
}
