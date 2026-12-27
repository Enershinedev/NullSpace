package com.mirage.vpn.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.compose.runtime.saveable.Saver
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.TunnelConfigDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class SplitAppEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val hasLauncher: Boolean = true,
)

data class SplitAppCatalog(
    val ownUid: Int,
    val selfPackage: String,
    val availableApps: List<SplitAppEntry>,
    val unavailablePackages: List<String>,
)

internal data class SplitPickerDraft(
    val targetEnabled: Boolean,
    val targetMode: SplitTunnelMode,
    val selectedPackages: Set<String>,
    val query: String = "",
    val baseResetGeneration: Long = 0L,
    val initialSelected: Set<String> = selectedPackages,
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

internal class PackageManagerSplitAppCatalogLoader(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val ownUidProvider: () -> Int = { Process.myUid() },
) : SplitAppCatalogLoader {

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
        val pm = context.packageManager
        val ownUid = ownUidProvider()
        val selfPackage = context.packageName
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val launcherApps = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty()) return@mapNotNull null
            val uid = info.activityInfo.applicationInfo?.uid ?: getPackageUidOrNull(pm, pkg) ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrNull()?.ifBlank { pkg } ?: pkg
            SplitAppEntry(packageName = pkg, label = label, uid = uid, hasLauncher = true)
        }
        SplitSelection.buildCatalog(
            selfPackage = selfPackage,
            ownUid = ownUid,
            launcherApps = launcherApps,
            initialSelected = initialSelected,
            resolvePackage = { pkg ->
                val uid = getPackageUidOrNull(pm, pkg) ?: return@buildCatalog null
                val label = runCatching {
                    val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getApplicationInfo(pkg, 0)
                    }
                    pm.getApplicationLabel(appInfo).toString().ifBlank { pkg }
                }.getOrDefault(pkg)
                SplitAppEntry(packageName = pkg, label = label, uid = uid, hasLauncher = false)
            },
        )
    }

    private fun getPackageUidOrNull(pm: PackageManager, packageName: String): Int? = try {
        pm.getPackageUid(packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

internal object SplitSelection {

    fun isOwnPackage(packageName: String, uid: Int?, selfPackage: String, ownUid: Int): Boolean {
        val trimmed = packageName.trim()
        return trimmed == selfPackage || (uid != null && uid == ownUid)
    }

    fun modeLabel(mode: SplitTunnelMode): String = when (mode) {
        SplitTunnelMode.INCLUDE -> "Только выбранные"
        SplitTunnelMode.EXCLUDE -> "Исключить выбранные"
    }

    fun activeList(settings: AppSettings): Set<String> = when (settings.splitTunnelMode) {
        SplitTunnelMode.INCLUDE -> settings.allowedApps
        SplitTunnelMode.EXCLUDE -> settings.excludedApps
    }

    fun activeListCount(settings: AppSettings): Int =
        TunnelConfigDigest.canonicalApps(activeList(settings)).size

    fun sectionSummary(settings: AppSettings): String {
        val count = activeListCount(settings)
        return if (!settings.splitTunnelEnabled) {
            val modeText = if (settings.splitTunnelMode == SplitTunnelMode.INCLUDE) {
                "Только выбранные"
            } else {
                "Исключить"
            }
            "Выключено · $modeText ($count)"
        } else if (settings.splitTunnelMode == SplitTunnelMode.INCLUDE) {
            "Только выбранные · $count"
        } else {
            "Исключено приложений · $count"
        }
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
    ): SplitAppCatalog {
        val byPackage = LinkedHashMap<String, SplitAppEntry>()
        for (entry in launcherApps) {
            val pkg = entry.packageName.trim()
            if (pkg.isEmpty() || isOwnPackage(pkg, entry.uid, selfPackage, ownUid)) continue
            byPackage.putIfAbsent(pkg, entry.copy(packageName = pkg))
        }

        val unavailable = LinkedHashSet<String>()
        for (raw in initialSelected) {
            val pkg = raw.trim()
            if (pkg.isEmpty() || pkg == selfPackage) continue
            if (byPackage.containsKey(pkg)) continue
            val resolved = resolvePackage(pkg)
            if (resolved == null) {
                unavailable += pkg
            } else if (!isOwnPackage(pkg, resolved.uid, selfPackage, ownUid)) {
                byPackage[pkg] = resolved.copy(packageName = pkg, hasLauncher = false)
            }
        }

        val sortedAvailable = byPackage.values.sortedWith(
            compareBy<SplitAppEntry> { it.label.lowercase(Locale.ROOT) }.thenBy { it.packageName },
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
        val trimmedSelected = selected.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        val uids = HashSet<Int>()
        for (app in catalog.availableApps) {
            if (app.packageName in trimmedSelected && app.uid != catalog.ownUid) {
                uids += app.uid
            }
        }
        return uids
    }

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
            val groupPackages = catalog.availableApps
                .asSequence()
                .filter { it.uid == app.uid }
                .map { it.packageName }
                .toHashSet()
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
        catalog.availableApps.filter { it.uid == app.uid && it.packageName != app.packageName }

    fun affectedSharedUidPeers(selected: Set<String>, catalog: SplitAppCatalog): List<SplitAppEntry> {
        val selectedUids = selectedAvailableUids(selected, catalog)
        if (selectedUids.isEmpty()) return emptyList()
        val trimmed = selected.asSequence().map { it.trim() }.toHashSet()
        val peersByUid = catalog.availableApps.groupBy { it.uid }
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

    fun selectedAppCount(selected: Set<String>, catalog: SplitAppCatalog?): Int {
        if (catalog == null) {
            return selected.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().count()
        }
        val selectedUids = selectedAvailableUids(selected, catalog)
        val availableCount = catalog.availableApps.count { it.uid in selectedUids }
        val unavailableCount = selectedUnavailablePackages(selected, catalog).size
        return availableCount + unavailableCount
    }

    fun filteredAvailableApps(
        catalog: SplitAppCatalog,
        query: String,
        selected: Set<String>,
    ): List<SplitAppEntry> {
        val base = if (query.isBlank()) {
            catalog.availableApps
        } else {
            catalog.availableApps.filter {
                it.label.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
        }
        val selectedUids = selectedAvailableUids(selected, catalog)
        return base.sortedWith(
            compareByDescending<SplitAppEntry> { it.uid in selectedUids }
                .thenBy { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.packageName },
        )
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
        val availableByPkg = catalog.availableApps.associateBy { it.packageName }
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
        if (latest.adaptiveResetGeneration != baseGen) return SplitActionOutcome.StaleLibrary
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
        if (latest.adaptiveResetGeneration != baseGen) return SplitActionOutcome.StaleLibrary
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
        SplitPickerDraft(
            targetEnabled = targetEnabled,
            targetMode = targetMode,
            selectedPackages = selected,
            query = query,
            baseResetGeneration = baseResetGeneration,
            initialSelected = initialSelected,
        )
    },
)
