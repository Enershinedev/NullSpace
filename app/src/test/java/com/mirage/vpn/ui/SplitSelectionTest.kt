package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SplitTunnelMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SplitSelectionTest {

    private val selfPkg = "com.mirage.vpn"
    private val ownUid = 10000

    private val appA = SplitAppEntry("com.example.alpha", "Alpha", uid = 10001, hasLauncher = true)
    private val appB = SplitAppEntry("com.example.beta", "Beta", uid = 10002, hasLauncher = true)
    private val shared1 = SplitAppEntry("com.shared.one", "Shared One", uid = 10050, hasLauncher = true)
    private val shared2 = SplitAppEntry("com.shared.two", "Shared Two", uid = 10050, hasLauncher = true)
    private val noLauncher = SplitAppEntry("com.bg.daemon", "Bg Daemon", uid = 10060, hasLauncher = false)
    private val selfEntry = SplitAppEntry(selfPkg, "NullSpace", uid = ownUid, hasLauncher = true)
    private val selfAlias = SplitAppEntry("com.mirage.vpn.helper", "Helper", uid = ownUid, hasLauncher = true)

    private fun catalog(
        launcher: List<SplitAppEntry> = listOf(appA, appB, shared1, shared2, selfEntry, selfAlias),
        initialSelected: Set<String> = emptySet(),
        nonLauncherResolver: Map<String, SplitAppEntry> = mapOf(noLauncher.packageName to noLauncher),
    ): SplitAppCatalog = SplitSelection.buildCatalog(
        selfPackage = selfPkg,
        ownUid = ownUid,
        launcherApps = launcher,
        initialSelected = initialSelected,
        resolvePackage = { nonLauncherResolver[it] },
    )

    @Test
    fun emptyOnlySelfAndRemovedIncludeCannotBeSavedOrActivatedDirectly() = runBlocking {
        val catEmpty = catalog(initialSelected = emptySet())
        assertTrue(catEmpty.availableApps.none { it.packageName == selfPkg || it.uid == ownUid })

        // Empty INCLUDE: switching from active EXCLUDE opens draft without mutating settings.
        val activeExclude = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf(appA.packageName),
            allowedApps = emptySet(),
        )
        val switchEmpty = SplitSelection.evaluateSelectMode(
            currentSettings = activeExclude,
            mode = SplitTunnelMode.INCLUDE,
            checkAvailable = { error("Should not query PM for empty list") },
        )
        assertTrue(switchEmpty is SplitActionOutcome.OpenDraft)
        val emptyDraft = (switchEmpty as SplitActionOutcome.OpenDraft).draft
        assertTrue(emptyDraft.targetEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, emptyDraft.targetMode)
        assertFalse(SplitSelection.canSave(emptyDraft, catEmpty))
        assertEquals(SplitSaveOutcome.InvalidInclude, SplitSelection.commitDraft(activeExclude, emptyDraft, catEmpty))

        // Enabling previously empty INCLUDE from pause opens draft instead of saving broken active INCLUDE.
        val pausedEmptyInclude = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            excludedApps = setOf(appA.packageName),
            allowedApps = emptySet(),
        )
        val enableEmpty = SplitSelection.evaluateToggleEnabled(
            currentSettings = pausedEmptyInclude,
            enabled = true,
            checkAvailable = { error("Should not query PM for empty list") },
        )
        assertTrue(enableEmpty is SplitActionOutcome.OpenDraft)

        // Only self / ownUid alias: unavailable for INCLUDE.
        val onlySelfSettings = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf(selfPkg, selfAlias.packageName),
        )
        val catSelf = catalog(
            initialSelected = onlySelfSettings.allowedApps,
            nonLauncherResolver = mapOf(selfAlias.packageName to selfAlias),
        )
        val enableOnlySelf = SplitSelection.evaluateToggleEnabled(
            currentSettings = onlySelfSettings,
            enabled = true,
            checkAvailable = { false },
        )
        assertTrue(enableOnlySelf is SplitActionOutcome.OpenDraft)
        val selfDraft = (enableOnlySelf as SplitActionOutcome.OpenDraft).draft
        assertFalse(SplitSelection.canSave(selfDraft, catSelf))
        assertEquals(SplitSaveOutcome.InvalidInclude, SplitSelection.commitDraft(onlySelfSettings, selfDraft, catSelf))

        // Only removed package: listed in unavailable, cannot save active INCLUDE.
        val removedPkg = "com.deleted.app"
        val onlyRemovedSettings = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            allowedApps = setOf(removedPkg),
        )
        val catRemoved = catalog(initialSelected = setOf(removedPkg))
        assertEquals(listOf(removedPkg), catRemoved.unavailablePackages)
        val switchRemoved = SplitSelection.evaluateSelectMode(
            currentSettings = onlyRemovedSettings,
            mode = SplitTunnelMode.INCLUDE,
            checkAvailable = { false },
        )
        assertTrue(switchRemoved is SplitActionOutcome.OpenDraft)
        val removedDraft = (switchRemoved as SplitActionOutcome.OpenDraft).draft
        assertFalse(SplitSelection.canSave(removedDraft, catRemoved))
        assertEquals(
            SplitSaveOutcome.InvalidInclude,
            SplitSelection.commitDraft(onlyRemovedSettings, removedDraft, catRemoved),
        )
    }

    @Test
    fun mixedSelectionKeepsNoLauncherAndUnavailableWithoutAutoClearing() {
        val removed1 = "com.removed.one"
        val removed2 = "com.removed.two"
        val initial = setOf(appA.packageName, noLauncher.packageName, removed1, removed2, selfPkg)
        val cat = catalog(initialSelected = initial)

        assertTrue(cat.availableApps.any { it.packageName == noLauncher.packageName && !it.hasLauncher })
        assertEquals(listOf(removed1, removed2), cat.unavailablePackages)
        assertTrue(SplitSelection.hasAvailableExternalUid(initial, cat))
        // Count available apps separately from the two unavailable packages.
        assertEquals(2, SplitSelection.selectedUnavailablePackages(initial, cat).size)
        assertEquals(2, SplitSelection.selectedAppCount(initial, cat))

        // Search filter does not change selectedAppCount.
        val filtered = SplitSelection.filteredAvailableApps(cat, query = "Alpha", selected = initial)
        assertEquals(listOf(appA), filtered)
        assertEquals(2, SplitSelection.selectedAppCount(initial, cat))

        // Can uncheck non-launcher package and remove unavailable packages one by one.
        val afterUncheckNoLauncher = SplitSelection.toggleApp(initial, noLauncher, cat)
        assertFalse(SplitSelection.isAppChecked(noLauncher, afterUncheckNoLauncher, cat))
        assertEquals(1, SplitSelection.selectedAppCount(afterUncheckNoLauncher, cat))

        val afterRemoveOne = SplitSelection.removeUnavailable(afterUncheckNoLauncher, removed1)
        assertEquals(listOf(removed2), SplitSelection.selectedUnavailablePackages(afterRemoveOne, cat))

        // Saving keeps remaining unavailable package (no auto-clear) and drops selfPkg.
        val base = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf(appB.packageName),
            allowedApps = initial,
        )
        val draft = SplitPickerDraft(
            targetEnabled = true,
            targetMode = SplitTunnelMode.INCLUDE,
            selectedPackages = afterRemoveOne,
            baseResetGeneration = base.adaptiveResetGeneration,
            initialSelected = initial,
        )
        val outcome = SplitSelection.commitDraft(base, draft, cat)
        assertTrue(outcome is SplitSaveOutcome.Save)
        val saved = (outcome as SplitSaveOutcome.Save).updatedSettings
        assertTrue(saved.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, saved.splitTunnelMode)
        assertEquals(setOf(appA.packageName, removed2), saved.allowedApps)
        // Second list untouched.
        assertEquals(setOf(appB.packageName), saved.excludedApps)
    }

    @Test
    fun sharedUidSelectionIsConsistentWithoutSilentlyAddingHiddenPeerNames() {
        val cat = catalog()
        // Filter hides shared2 while user taps shared1.
        val filtered = SplitSelection.filteredAvailableApps(cat, query = "Shared One", selected = emptySet())
        assertEquals(listOf(shared1), filtered)

        val selected = SplitSelection.toggleApp(emptySet(), shared1, cat)
        // Only shared1 was explicitly added to persisted set; shared2 was NOT silently inserted.
        assertEquals(setOf(shared1.packageName), selected)
        // Both peers appear checked consistently in UI.
        assertTrue(SplitSelection.isAppChecked(shared1, selected, cat))
        assertTrue(SplitSelection.isAppChecked(shared2, selected, cat))
        // Warning surfaces affected peer.
        assertEquals(listOf(shared2), SplitSelection.affectedSharedUidPeers(selected, cat))
        // App counter reflects both checked apps, independent of search filter.
        assertEquals(2, SplitSelection.selectedAppCount(selected, cat))

        // Unchecking shared2 clears the entire shared-UID group (including shared1).
        val unchecked = SplitSelection.toggleApp(selected, shared2, cat)
        assertTrue(unchecked.isEmpty())
        assertFalse(SplitSelection.isAppChecked(shared1, unchecked, cat))
        assertFalse(SplitSelection.isAppChecked(shared2, unchecked, cat))
    }

    @Test
    fun pauseAndReturnPreservesBothListsAndAllowsEditingWithoutEnabling() = runBlocking {
        val cat = catalog()
        val initial = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf(appA.packageName),
            excludedApps = setOf(appB.packageName),
        )

        // Pause (OFF).
        val offOutcome = SplitSelection.evaluateToggleEnabled(initial, enabled = false, checkAvailable = { true })
        assertTrue(offOutcome is SplitActionOutcome.Save)
        val paused = (offOutcome as SplitActionOutcome.Save).updatedSettings
        assertFalse(paused.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, paused.splitTunnelMode)
        assertEquals(setOf(appA.packageName), paused.allowedApps)
        assertEquals(setOf(appB.packageName), paused.excludedApps)
        assertEquals("Все приложения, кроме NullSpace", SplitSelection.sectionSummary(paused))

        // Edit saved list while paused, even clearing it to empty (allowed while OFF).
        val pausedDraft = SplitSelection.openCurrentListDraft(paused).copy(selectedPackages = emptySet())
        assertTrue(SplitSelection.canSave(pausedDraft, cat))
        val savedPausedEmpty = (SplitSelection.commitDraft(paused, pausedDraft, cat) as SplitSaveOutcome.Save).updatedSettings
        assertFalse(savedPausedEmpty.splitTunnelEnabled)
        assertTrue(savedPausedEmpty.allowedApps.isEmpty())
        assertEquals(setOf(appB.packageName), savedPausedEmpty.excludedApps)

        // Turning ON from paused empty INCLUDE opens draft instead of saving broken active INCLUDE.
        val resumeEmpty = SplitSelection.evaluateToggleEnabled(savedPausedEmpty, enabled = true, checkAvailable = { false })
        assertTrue(resumeEmpty is SplitActionOutcome.OpenDraft)

        // Turning ON when INCLUDE has available UID saves directly and preserves both lists.
        val resumeValid = SplitSelection.evaluateToggleEnabled(paused, enabled = true, checkAvailable = { true })
        assertTrue(resumeValid is SplitActionOutcome.Save)
        val resumed = (resumeValid as SplitActionOutcome.Save).updatedSettings
        assertTrue(resumed.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.INCLUDE, resumed.splitTunnelMode)
        assertEquals(setOf(appA.packageName), resumed.allowedApps)
        assertEquals(setOf(appB.packageName), resumed.excludedApps)
    }

    @Test
    fun resetAndEmptyExcludeAreAllowedAndSecondListIsPreserved() {
        val cat = catalog()
        val excludeSettings = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf(appA.packageName),
            allowedApps = setOf(appB.packageName),
        )
        val resetDraft = SplitSelection.openCurrentListDraft(excludeSettings).copy(selectedPackages = emptySet())
        assertTrue(SplitSelection.canSave(resetDraft, cat))
        val saved = (SplitSelection.commitDraft(excludeSettings, resetDraft, cat) as SplitSaveOutcome.Save).updatedSettings
        assertTrue(saved.splitTunnelEnabled)
        assertEquals(SplitTunnelMode.EXCLUDE, saved.splitTunnelMode)
        assertTrue(saved.excludedApps.isEmpty())
        assertEquals(setOf(appB.packageName), saved.allowedApps)

        // Saving unchanged draft reports NoChange (0 writes).
        val noChangeDraft = SplitSelection.openCurrentListDraft(excludeSettings)
        assertEquals(SplitSaveOutcome.NoChange, SplitSelection.commitDraft(excludeSettings, noChangeDraft, cat))
    }

    @Test
    fun draftSaverRoundTripsAcrossRotationAndRejectsStaleRestore() {
        val cat = catalog()
        val base = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = emptySet(),
            excludedApps = setOf(appB.packageName),
            adaptiveResetGeneration = 3L,
        )
        val draft = SplitPickerDraft(
            targetEnabled = true,
            targetMode = SplitTunnelMode.INCLUDE,
            selectedPackages = setOf(appA.packageName),
            query = "Alp",
            baseResetGeneration = base.adaptiveResetGeneration,
            initialSelected = emptySet(),
        )

        // Round-trip through Saver (simulating configuration change / rotation).
        val savedBundleValue = with(SplitPickerDraftSaver) {
            androidx.compose.runtime.saveable.SaverScope { true }.save(draft)
        }
        val restored = SplitPickerDraftSaver.restore(savedBundleValue!!)
        assertEquals(draft, restored)

        // Library restore bumps adaptiveResetGeneration -> stale draft save is rejected.
        val restoredLibrarySettings = base.copy(
            adaptiveResetGeneration = 4L,
            allowedApps = setOf(appB.packageName),
            excludedApps = emptySet(),
        )
        assertEquals(
            SplitSaveOutcome.StaleLibrary,
            SplitSelection.commitDraft(restoredLibrarySettings, restored!!, cat),
        )
    }

    @Test
    fun writeFailureRollsBackStagedSplitSettingsWithoutIntermediateMode() = runBlocking {
        val edits = SettingsEdits()
        val confirmed = AppSettings(
            splitTunnelEnabled = true,
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            excludedApps = setOf(appA.packageName),
            allowedApps = setOf(appB.packageName),
        )
        edits.confirm(confirmed)

        val updated = confirmed.copy(
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            allowedApps = setOf(appB.packageName),
        )
        val rev = edits.stage(updated)
        val result = edits.save(rev) { throw IOException("disk full") }
        assertTrue(result.isFailure)
        assertTrue(edits.saveFailed)
        // Rolled back to confirmed EXCLUDE with both lists intact.
        assertEquals(confirmed, edits.value)
        assertEquals(confirmed, edits.confirmed)
    }

    @Test fun visibleNetworkServicesAreSelectableWithoutImportOrLauncher() {
        val catalog = SplitSelection.buildCatalogFromCandidates(
            selfPackage = selfPkg, ownUid = ownUid,
            launcherCandidates = listOf(RawLauncherCandidate(appA.packageName, appA.uid) { appA }),
            initialSelected = emptySet(),
            backgroundPackages = listOf(appA.packageName, noLauncher.packageName, selfAlias.packageName, "offline", "gone"),
            hasInternet = { it != "offline" },
            resolvePackage = {
                when (it) {
                    noLauncher.packageName -> noLauncher
                    selfAlias.packageName -> selfAlias
                    "gone" -> null
                    else -> error("Unnecessary lookup")
                }
            },
        )
        assertEquals(setOf(appA, noLauncher), catalog.availableApps.toSet())
        assertTrue(catalog.unavailablePackages.isEmpty())
        assertEquals(setOf(noLauncher.packageName), SplitSelection.toggleApp(emptySet(), noLauncher, catalog))
    }

    @Test fun previewMatchesBuilderForIndependentAndSharedUids() {
        val apps = listOf(appA, appB, shared1, shared2)
        val catalog = SplitSelection.buildCatalog(selfPkg, ownUid, apps, emptySet()) { null }
        val selected = setOf(appA.packageName, shared1.packageName)
        for (enabled in listOf(false, true)) for (mode in SplitTunnelMode.entries) {
            val settings = AppSettings(splitTunnelEnabled = enabled, splitTunnelMode = mode,
                allowedApps = selected, excludedApps = selected)
            val draft = SplitSelection.openCurrentListDraft(settings)
            val policy = com.mirage.vpn.vpn.TunPolicy.resolve(settings, ownUid) { catalog.byPackage[it]?.uid }
            val builder = com.mirage.vpn.vpn.RecordingTunBuilder()
            policy.applyTo(builder, selfPkg, ownUid) { catalog.byPackage.getValue(it).uid }
            for (app in apps) {
                val expected = if (builder.allowedApps.isNotEmpty()) {
                    builder.allowedApps.any { catalog.byPackage[it]?.uid == app.uid }
                } else {
                    builder.disallowedApps.none { catalog.byPackage[it]?.uid == app.uid }
                }
                val checked = SplitSelection.isAppChecked(app, selected, catalog)
                assertEquals(expected, SplitSelection.draftRoutesThroughVpn(draft, checked))
            }
            assertFalse(appB.packageName in policy.apps)
            assertFalse(shared2.packageName in policy.apps)
        }
    }
}
