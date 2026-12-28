package com.mirage.vpn.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.compose.runtime.saveable.Saver
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.TunnelConfigDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class SplitAppEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val hasLauncher: Boolean = true,
    val isSystem: Boolean = false,
    val versionCode: Long = 0L,
    val lastUpdateTime: Long = 0L,
) {
    val userId: Int get() = if (uid >= 0) uid / PER_USER_RANGE else 0

    companion object {
        const val PER_USER_RANGE: Int = 100_000
    }
}

internal fun isSystemApplicationFlags(flags: Int): Boolean =
    (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

internal data class RawLauncherCandidate(
    val packageName: String,
    val uid: Int?,
    val loadEntry: () -> SplitAppEntry?,
)

data class SplitAppCatalog(
    val ownUid: Int,
    val selfPackage: String,
    val availableApps: List<SplitAppEntry>,
    val unavailablePackages: List<String>,
) {
    internal val byPackage = availableApps.associateBy { it.packageName }
    internal val byUid = availableApps.groupBy { it.uid }
}

internal data class SplitPickerDraft(
    val targetEnabled: Boolean,
    val targetMode: SplitTunnelMode,
    val selectedPackages: Set<String>,
    val query: String = "",
    val baseResetGeneration: Long = 0L,
    val initialSelected: Set<String> = selectedPackages,
    val showSystemApps: Boolean = true,
)

internal sealed interface SplitActionOutcome {
    data class Save(val updatedSettings: AppSettings) : SplitActionOutcome
    data class OpenDraft(val draft: SplitPickerDraft) : SplitActionOutcome
    data object NoChange : SplitActionOutcome
    data object StaleLibrary : SplitActionOutcome
}

internal sealed interface SplitSaveOutcome {
    data class Save(val updatedSettings: AppSettings) : SplitSaveOutcome
    data object NoChange : SplitSaveOutcome
    data object InvalidInclude : SplitSaveOutcome
    data object StaleLibrary : SplitSaveOutcome
}

interface SplitAppCatalogLoader {
    suspend fun hasAvailableExternalUid(packages: Set<String>): Boolean
    suspend fun loadCatalog(initialSelected: Set<String>): SplitAppCatalog
}

// Cache only strings for the lifetime of the settings screen. Always resolve live UIDs,
// permissions and package versions. Holding ResolveInfo/Resources here would pin APK mappings.
internal class SplitLabelCache {
    private data class Key(
        val packageName: String,
        val uid: Int,
        val activity: String?,
        val version: Long,
        val updated: Long,
        val locales: String,
    )

    private val cache = LinkedHashMap<Key, String>(64, 0.75f, true)

    fun label(
        packageName: String, uid: Int, activity: String?, version: Long, updated: Long, locales: String,
        load: () -> String,
    ): String {
        val key = Key(packageName, uid, activity, version, updated, locales)
        if (updated > 0) synchronized(cache) { cache[key]?.let { return it } }
        val value = runCatching(load).getOrNull()?.takeIf { it.isNotBlank() } ?: return packageName
        if (updated > 0 && value.length <= 512) synchronized(cache) {
            cache[key] = value
            if (cache.size > 1024) cache.remove(cache.keys.first())
        }
        return value
    }
}

internal class PackageManagerSplitAppCatalogLoader(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val ownUidProvider: () -> Int = { Process.myUid() },
) : SplitAppCatalogLoader {

    private val labels = SplitLabelCache()

    override suspend fun hasAvailableExternalUid(packages: Set<String>): Boolean = withContext(ioDispatcher) {
        val pm = context.packageManager
        val ownUid = ownUidProvider()
        val selfPackage = context.packageName
        packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != selfPackage }
            .distinct()
            .any { pkg ->
                val uid = getPackageUidOrNull(pm, pkg)
                uid != null && uid != ownUid
            }
    }

    override suspend fun loadCatalog(initialSelected: Set<String>): SplitAppCatalog = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val pm = context.packageManager
        val ownUid = ownUidProvider()
        val selfPackage = context.packageName
        val locales = context.resources.configuration.locales.toLanguageTags()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val candidates = resolved.mapNotNull { info ->
            val activityInfo = info.activityInfo ?: return@mapNotNull null
            val pkg = activityInfo.packageName?.trim().orEmpty()
            if (pkg.isEmpty()) return@mapNotNull null
            val appInfo = activityInfo.applicationInfo
            RawLauncherCandidate(
                packageName = pkg,
                uid = appInfo?.uid,
                loadEntry = {
                    val uid = appInfo?.uid ?: getPackageUidOrNull(pm, pkg) ?: return@RawLauncherCandidate null
                    val pkgInfo = getPackageInfoOrNull(pm, pkg)
                    val label = labels.label(pkg, uid, activityInfo.name, pkgInfo?.longVersionCode ?: 0L,
                        pkgInfo?.lastUpdateTime ?: 0L, locales) { info.loadLabel(pm).toString() }
                    val resolvedAppInfo = appInfo ?: pkgInfo?.applicationInfo
                    val isSystem = resolvedAppInfo != null && isSystemApplicationFlags(resolvedAppInfo.flags)
                    SplitAppEntry(
                        packageName = pkg,
                        label = label,
                        uid = uid,
                        hasLauncher = true,
                        isSystem = isSystem,
                        versionCode = pkgInfo?.longVersionCode ?: 0L,
                        lastUpdateTime = pkgInfo?.lastUpdateTime ?: 0L,
                    )
                },
            )
        }
        // Android filters this list by package visibility. Do not request broad visibility
        // or infer that two packages share a route just because one launches the other.
        val visible = visibleApplications(pm)
        val ctx = currentCoroutineContext()
        SplitSelection.buildCatalogFromCandidates(
            selfPackage = selfPackage,
            ownUid = ownUid,
            launcherCandidates = candidates,
            backgroundPackages = visible.asSequence()
                .filter { it.uid % SplitAppEntry.PER_USER_RANGE >= Process.FIRST_APPLICATION_UID }
                .map { it.packageName }
                .asIterable(),
            hasInternet = { pkg ->
                pm.checkPermission(android.Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED
            },
            initialSelected = initialSelected,
            resolvePackage = { pkg ->
                ctx.ensureActive()
                val uid = getPackageUidOrNull(pm, pkg) ?: return@buildCatalogFromCandidates null
                val pkgInfo = getPackageInfoOrNull(pm, pkg)
                val appInfo = pkgInfo?.applicationInfo ?: getApplicationInfoOrNull(pm, pkg)
                val label = if (appInfo == null) pkg else labels.label(
                    pkg, uid, null, pkgInfo?.longVersionCode ?: 0L, pkgInfo?.lastUpdateTime ?: 0L, locales,
                ) { pm.getApplicationLabel(appInfo).toString() }
                val isSystem = appInfo != null && isSystemApplicationFlags(appInfo.flags)
                SplitAppEntry(
                    packageName = pkg,
                    label = label,
                    uid = uid,
                    hasLauncher = false,
                    isSystem = isSystem,
                    versionCode = pkgInfo?.longVersionCode ?: 0L,
                    lastUpdateTime = pkgInfo?.lastUpdateTime ?: 0L,
                )
            },
            onCheckActive = { ctx.ensureActive() },
        )
    }

    // Only the visible subset is wanted. A restricted device can still use the launcher list.
    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    private fun visibleApplications(pm: PackageManager): List<ApplicationInfo> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun getPackageUidOrNull(pm: PackageManager, packageName: String): Int? = try {
        pm.getPackageUid(packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun getApplicationInfoOrNull(pm: PackageManager, packageName: String): ApplicationInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun getPackageInfoOrNull(pm: PackageManager, packageName: String): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

internal class AppListFilterController(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val latestSeq = AtomicLong(0L)
    private val _items = MutableStateFlow<List<SplitAppEntry>>(emptyList())
    val items: StateFlow<List<SplitAppEntry>> = _items.asStateFlow()

    suspend fun submit(
        catalog: SplitAppCatalog,
        query: String,
        selected: Set<String>,
        showSystemApps: Boolean,
    ): List<SplitAppEntry> {
        val seq = latestSeq.incrementAndGet()
        val result = withContext(dispatcher) {
            currentCoroutineContext().ensureActive()
            SplitSelection.filteredAvailableApps(
                catalog = catalog,
                query = query,
                selected = selected,
                showSystemApps = showSystemApps,
            )
        }
        currentCoroutineContext().ensureActive()
        if (latestSeq.get() == seq) {
            _items.value = result
        }
        return result
    }

    fun reset(items: List<SplitAppEntry> = emptyList()) {
        latestSeq.incrementAndGet()
        _items.value = items
    }
}

internal object SplitSelection {

    fun isOwnPackage(packageName: String, uid: Int?, selfPackage: String, ownUid: Int): Boolean {
        val trimmed = packageName.trim()
        return trimmed == selfPackage || (uid != null && uid == ownUid)
    }

    fun activeList(settings: AppSettings): Set<String> = when (settings.splitTunnelMode) {
        SplitTunnelMode.INCLUDE -> settings.allowedApps
        SplitTunnelMode.EXCLUDE -> settings.excludedApps
    }

    fun activeListCount(settings: AppSettings): Int =
        TunnelConfigDigest.canonicalApps(activeList(settings)).size

    fun sectionSummary(settings: AppSettings): String {
        if (!settings.splitTunnelEnabled) return "Все приложения, кроме NullSpace"
        val mode = if (settings.splitTunnelMode == SplitTunnelMode.INCLUDE) "Только выбранные через VPN" else "Выбранные напрямую"
        return "$mode · отметок — ${activeListCount(settings)}"
    }

    fun openCurrentListDraft(settings: AppSettings): SplitPickerDraft {
        val list = activeList(settings)
        return SplitPickerDraft(
            targetEnabled = settings.splitTunnelEnabled,
            targetMode = settings.splitTunnelMode,
            selectedPackages = list,
            baseResetGeneration = settings.adaptiveResetGeneration,
            initialSelected = list,
        )
    }

    fun openFixIncludeDraft(settings: AppSettings): SplitPickerDraft = SplitPickerDraft(
        targetEnabled = settings.splitTunnelEnabled,
        targetMode = SplitTunnelMode.INCLUDE,
        selectedPackages = settings.allowedApps,
        baseResetGeneration = settings.adaptiveResetGeneration,
        initialSelected = settings.allowedApps,
    )

    fun buildCatalog(
        selfPackage: String,
        ownUid: Int,
        launcherApps: List<SplitAppEntry>,
        initialSelected: Set<String>,
        resolvePackage: (String) -> SplitAppEntry?,
    ): SplitAppCatalog = buildCatalogFromCandidates(
        selfPackage = selfPackage,
        ownUid = ownUid,
        launcherCandidates = launcherApps.map { entry ->
            RawLauncherCandidate(
                packageName = entry.packageName,
                uid = entry.uid,
                loadEntry = { entry },
            )
        },
        initialSelected = initialSelected,
        resolvePackage = resolvePackage,
    )

    fun buildCatalogFromCandidates(
        selfPackage: String,
        ownUid: Int,
        launcherCandidates: List<RawLauncherCandidate>,
        initialSelected: Set<String>,
        resolvePackage: (String) -> SplitAppEntry?,
        onCheckActive: () -> Unit = {},
        backgroundPackages: Iterable<String> = emptyList(),
        hasInternet: (String) -> Boolean = { false },
    ): SplitAppCatalog {
        val seenPackages = HashSet<String>(launcherCandidates.size)
        val byPackage = LinkedHashMap<String, SplitAppEntry>()
        for (candidate in launcherCandidates) {
            onCheckActive()
            val pkg = candidate.packageName.trim()
            if (pkg.isEmpty() || !seenPackages.add(pkg)) continue
            if (isOwnPackage(pkg, candidate.uid, selfPackage, ownUid)) continue
            val entry = candidate.loadEntry() ?: continue
            if (isOwnPackage(pkg, entry.uid, selfPackage, ownUid)) continue
            byPackage[pkg] = entry.copy(packageName = pkg, hasLauncher = true)
        }

        for (pkg in backgroundPackages) {
            onCheckActive()
            if (pkg == selfPackage || !seenPackages.add(pkg) || !hasInternet(pkg)) continue
            val entry = resolvePackage(pkg) ?: continue
            if (entry.uid != ownUid) byPackage[pkg] = entry.copy(hasLauncher = false)
        }

        val unavailable = LinkedHashSet<String>()
        val trimmedInitial = LinkedHashSet<String>()
        for (raw in initialSelected) {
            onCheckActive()
            val pkg = raw.trim()
            if (pkg.isEmpty() || pkg == selfPackage) continue
            trimmedInitial += pkg
            if (byPackage.containsKey(pkg)) continue
            val resolved = resolvePackage(pkg)
            if (resolved == null) {
                unavailable += pkg
            } else if (!isOwnPackage(pkg, resolved.uid, selfPackage, ownUid)) {
                byPackage[pkg] = resolved.copy(packageName = pkg, hasLauncher = false)
            }
        }

        val initialSelectedUids = HashSet<Int>()
        for (app in byPackage.values) {
            if (app.packageName in trimmedInitial && app.uid != ownUid) {
                initialSelectedUids += app.uid
            }
        }

        val sortedAvailable = byPackage.values.sortedWith(
            compareByDescending<SplitAppEntry> {
                it.packageName in trimmedInitial || it.uid in initialSelectedUids
            }
                .thenBy { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.packageName },
        )
        return SplitAppCatalog(
            ownUid = ownUid,
            selfPackage = selfPackage,
            availableApps = sortedAvailable,
            unavailablePackages = unavailable.sorted(),
        )
    }

    fun selectedAvailableUids(selected: Set<String>, catalog: SplitAppCatalog): Set<Int> {
        if (selected.isEmpty()) return emptySet()
        return selected.mapNotNullTo(HashSet()) { pkg ->
            catalog.byPackage[pkg.trim()]?.uid?.takeIf { it != catalog.ownUid }
        }
    }

    // Preview the draft, never claim that a pending change is already installed in Android.
    fun draftRoutesThroughVpn(draft: SplitPickerDraft, checked: Boolean): Boolean =
        !draft.targetEnabled || checked == (draft.targetMode == SplitTunnelMode.INCLUDE)

    fun isAppChecked(app: SplitAppEntry, selected: Set<String>, catalog: SplitAppCatalog): Boolean {
        if (isOwnPackage(app.packageName, app.uid, catalog.selfPackage, catalog.ownUid)) return false
        val trimmed = selected.asSequence().map { it.trim() }.toHashSet()
        if (app.packageName in trimmed) return true
        return app.uid in selectedAvailableUids(trimmed, catalog)
    }

    fun toggleApp(selected: Set<String>, app: SplitAppEntry, catalog: SplitAppCatalog): Set<String> {
        if (isOwnPackage(app.packageName, app.uid, catalog.selfPackage, catalog.ownUid)) return selected
        val normalized = selected.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
        return if (isAppChecked(app, normalized, catalog)) {
            val groupPackages = catalog.byUid[app.uid].orEmpty().mapTo(HashSet()) { it.packageName }
            groupPackages += app.packageName
            normalized.filterNotTo(LinkedHashSet()) { it in groupPackages }
        } else {
            // Do not silently add hidden peer package names into selected;
            // peers with the same UID are shown checked consistently via selectedAvailableUids.
            normalized + app.packageName
        }
    }

    fun removeUnavailable(selected: Set<String>, packageName: String): Set<String> {
        val target = packageName.trim()
        return selected.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != target }
            .toCollection(LinkedHashSet())
    }

    fun selectedUnavailablePackages(selected: Set<String>, catalog: SplitAppCatalog): List<String> {
        if (selected.isEmpty() || catalog.unavailablePackages.isEmpty()) return emptyList()
        val trimmed = selected.asSequence().map { it.trim() }.toHashSet()
        return catalog.unavailablePackages.filter { it in trimmed }
    }

    fun sharedUidPeers(app: SplitAppEntry, catalog: SplitAppCatalog): List<SplitAppEntry> =
        catalog.byUid[app.uid].orEmpty().filter { it.packageName != app.packageName }

    fun affectedSharedUidPeers(selected: Set<String>, catalog: SplitAppCatalog): List<SplitAppEntry> {
        val selectedUids = selectedAvailableUids(selected, catalog)
        if (selectedUids.isEmpty()) return emptyList()
        val trimmed = selected.asSequence().map { it.trim() }.toHashSet()
        val peersByUid = catalog.byUid
        val result = ArrayList<SplitAppEntry>()
        for (uid in selectedUids) {
            val members = peersByUid[uid].orEmpty()
            if (members.size <= 1) continue
            val implicitPeers = members.filter { it.packageName !in trimmed }
            if (implicitPeers.isNotEmpty()) {
                result += implicitPeers
            } else {
                result += members
            }
        }
        return result.distinctBy { it.packageName }
            .sortedWith(compareBy<SplitAppEntry> { it.label.lowercase(Locale.ROOT) }.thenBy { it.packageName })
    }

    fun hasAvailableExternalUid(selected: Set<String>, catalog: SplitAppCatalog): Boolean =
        selectedAvailableUids(selected, catalog).isNotEmpty()

    fun selectedAppCount(selected: Set<String>, catalog: SplitAppCatalog): Int =
        selectedAvailableUids(selected, catalog).sumOf { catalog.byUid[it].orEmpty().size }

    fun filteredAvailableApps(
        catalog: SplitAppCatalog,
        query: String,
        selected: Set<String>,
        showSystemApps: Boolean = true,
    ): List<SplitAppEntry> {
        val trimmedQuery = query.trim()
        val hasQuery = trimmedQuery.isNotEmpty()
        val selectedUids = if (showSystemApps) emptySet() else selectedAvailableUids(selected, catalog)
        val trimmedSelected = if (showSystemApps) {
            emptySet()
        } else {
            selected.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        }
        return catalog.availableApps.filter { app ->
            val passesSystemFilter = showSystemApps ||
                !app.isSystem ||
                app.packageName in trimmedSelected ||
                app.uid in selectedUids
            if (!passesSystemFilter) return@filter false
            if (!hasQuery) return@filter true
            app.label.contains(trimmedQuery, ignoreCase = true) ||
                app.packageName.contains(trimmedQuery, ignoreCase = true)
        }
    }

    fun canSave(draft: SplitPickerDraft, catalog: SplitAppCatalog?): Boolean {
        if (catalog == null) return false
        if (draft.targetEnabled && draft.targetMode == SplitTunnelMode.INCLUDE) {
            return hasAvailableExternalUid(draft.selectedPackages, catalog)
        }
        return true
    }

    fun sanitizeForSave(selected: Set<String>, catalog: SplitAppCatalog): Set<String> {
        val ownPackages = buildSet {
            add(catalog.selfPackage)
        }
        val availableByPkg = catalog.byPackage
        return selected.asSequence()
            .map { it.trim() }
            .filter { pkg ->
                if (pkg.isEmpty() || pkg in ownPackages) return@filter false
                val available = availableByPkg[pkg]
                if (available != null) {
                    available.uid != catalog.ownUid
                } else {
                    // Keep unavailable packages without auto-clearing; own-UID aliases were dropped in catalog.
                    pkg in catalog.unavailablePackages
                }
            }
            .toCollection(LinkedHashSet())
    }

    fun commitDraft(
        currentSettings: AppSettings,
        draft: SplitPickerDraft,
        catalog: SplitAppCatalog?,
    ): SplitSaveOutcome {
        if (currentSettings.adaptiveResetGeneration != draft.baseResetGeneration) {
            return SplitSaveOutcome.StaleLibrary
        }
        if (!canSave(draft, catalog)) {
            return SplitSaveOutcome.InvalidInclude
        }
        val clean = sanitizeForSave(draft.selectedPackages, catalog!!)
        val updated = when (draft.targetMode) {
            SplitTunnelMode.INCLUDE -> currentSettings.copy(
                splitTunnelEnabled = draft.targetEnabled,
                splitTunnelMode = SplitTunnelMode.INCLUDE,
                allowedApps = clean,
            )
            SplitTunnelMode.EXCLUDE -> currentSettings.copy(
                splitTunnelEnabled = draft.targetEnabled,
                splitTunnelMode = SplitTunnelMode.EXCLUDE,
                excludedApps = clean,
            )
        }
        return if (updated == currentSettings) {
            SplitSaveOutcome.NoChange
        } else {
            SplitSaveOutcome.Save(updated)
        }
    }

    suspend fun evaluateToggleEnabled(
        currentSettings: AppSettings,
        enabled: Boolean,
        checkAvailable: suspend (Set<String>) -> Boolean,
        readLatestSettings: () -> AppSettings = { currentSettings },
    ): SplitActionOutcome {
        if (enabled == currentSettings.splitTunnelEnabled) return SplitActionOutcome.NoChange
        if (!enabled) {
            return SplitActionOutcome.Save(currentSettings.copy(splitTunnelEnabled = false))
        }
        if (currentSettings.splitTunnelMode == SplitTunnelMode.EXCLUDE) {
            return SplitActionOutcome.Save(currentSettings.copy(splitTunnelEnabled = true))
        }
        val baseGen = currentSettings.adaptiveResetGeneration
        if (currentSettings.allowedApps.isEmpty()) {
            return SplitActionOutcome.OpenDraft(
                SplitPickerDraft(
                    targetEnabled = true,
                    targetMode = SplitTunnelMode.INCLUDE,
                    selectedPackages = emptySet(),
                    baseResetGeneration = baseGen,
                    initialSelected = emptySet(),
                ),
            )
        }
        val hasAvailable = checkAvailable(currentSettings.allowedApps)
        val latest = readLatestSettings()
        if (latest.adaptiveResetGeneration != baseGen ||
            latest.allowedApps != currentSettings.allowedApps ||
            latest.splitTunnelEnabled != currentSettings.splitTunnelEnabled ||
            latest.splitTunnelMode != currentSettings.splitTunnelMode
        ) return SplitActionOutcome.StaleLibrary
        return if (hasAvailable) {
            SplitActionOutcome.Save(latest.copy(splitTunnelEnabled = true))
        } else {
            SplitActionOutcome.OpenDraft(
                SplitPickerDraft(
                    targetEnabled = true,
                    targetMode = SplitTunnelMode.INCLUDE,
                    selectedPackages = latest.allowedApps,
                    baseResetGeneration = baseGen,
                    initialSelected = latest.allowedApps,
                ),
            )
        }
    }

    suspend fun evaluateSelectMode(
        currentSettings: AppSettings,
        mode: SplitTunnelMode,
        checkAvailable: suspend (Set<String>) -> Boolean,
        readLatestSettings: () -> AppSettings = { currentSettings },
    ): SplitActionOutcome {
        if (mode == currentSettings.splitTunnelMode) return SplitActionOutcome.NoChange
        if (mode == SplitTunnelMode.EXCLUDE || !currentSettings.splitTunnelEnabled) {
            return SplitActionOutcome.Save(currentSettings.copy(splitTunnelMode = mode))
        }
        val baseGen = currentSettings.adaptiveResetGeneration
        if (currentSettings.allowedApps.isEmpty()) {
            return SplitActionOutcome.OpenDraft(
                SplitPickerDraft(
                    targetEnabled = true,
                    targetMode = SplitTunnelMode.INCLUDE,
                    selectedPackages = emptySet(),
                    baseResetGeneration = baseGen,
                    initialSelected = emptySet(),
                ),
            )
        }
        val hasAvailable = checkAvailable(currentSettings.allowedApps)
        val latest = readLatestSettings()
        if (latest.adaptiveResetGeneration != baseGen ||
            latest.allowedApps != currentSettings.allowedApps ||
            latest.splitTunnelEnabled != currentSettings.splitTunnelEnabled ||
            latest.splitTunnelMode != currentSettings.splitTunnelMode
        ) return SplitActionOutcome.StaleLibrary
        return if (hasAvailable) {
            SplitActionOutcome.Save(latest.copy(splitTunnelMode = SplitTunnelMode.INCLUDE))
        } else {
            SplitActionOutcome.OpenDraft(
                SplitPickerDraft(
                    targetEnabled = true,
                    targetMode = SplitTunnelMode.INCLUDE,
                    selectedPackages = latest.allowedApps,
                    baseResetGeneration = baseGen,
                    initialSelected = latest.allowedApps,
                ),
            )
        }
    }
}

internal val SplitPickerDraftSaver: Saver<SplitPickerDraft?, Any> = Saver(
    save = { draft ->
        if (draft == null) {
            false
        } else {
            arrayListOf<Any>(
                draft.targetEnabled,
                draft.targetMode.name,
                ArrayList(draft.selectedPackages),
                draft.query,
                draft.baseResetGeneration,
                ArrayList(draft.initialSelected),
                draft.showSystemApps,
            )
        }
    },
    restore = { raw ->
        val list = raw as? List<*> ?: return@Saver null
        if (list.size < 6) return@Saver null
        val targetEnabled = list[0] as? Boolean ?: return@Saver null
        val modeName = list[1] as? String ?: return@Saver null
        val targetMode = SplitTunnelMode.entries.firstOrNull { it.name == modeName } ?: return@Saver null
        val selected = (list[2] as? List<*>)?.filterIsInstance<String>()?.toCollection(LinkedHashSet()) ?: LinkedHashSet()
        val query = list[3] as? String ?: ""
        val baseResetGeneration = (list[4] as? Number)?.toLong() ?: 0L
        val initialSelected = (list[5] as? List<*>)?.filterIsInstance<String>()?.toCollection(LinkedHashSet()) ?: selected
        val showSystemApps = (list.getOrNull(6) as? Boolean) ?: true
        SplitPickerDraft(
            targetEnabled = targetEnabled,
            targetMode = targetMode,
            selectedPackages = selected,
            query = query,
            baseResetGeneration = baseResetGeneration,
            initialSelected = initialSelected,
            showSystemApps = showSystemApps,
        )
    },
)
