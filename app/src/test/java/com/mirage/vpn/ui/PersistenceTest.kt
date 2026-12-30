package com.mirage.vpn.ui

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryCommitPendingException
import com.mirage.vpn.data.LibraryEdit
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.data.VpnSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PersistenceTest {
    @Test fun motionPreferenceSurvivesConcurrentSettingsAndReopen() {
        val base = AppSettings()
        val latest = base.copy(amoled = true)
        val merged = SettingsMergePolicy.applyIntent(base, base.copy(reduceMotion = true), latest)
        assertEquals(latest.copy(reduceMotion = true), merged)
        assertEquals(merged, SettingsMergePolicy.applyIntent(base, latest, merged))
        val encoded = com.mirage.vpn.data.LibraryJsonCodec.serializeSettings(merged, true)
        val opened = com.mirage.vpn.data.LibraryJsonCodec.parseSettings(encoded, false, true).first
        assertTrue(opened.reduceMotion)
        assertFalse(SettingsMergePolicy.applyIntent(opened, opened.copy(reduceMotion = false), opened).reduceMotion)
    }

    private val group = SubscriptionGroup(id = "subscription", name = "Subscription")
    private val active = profile("active", group.id)
    private val fallback = profile("fallback")
    private val next = profile("next")
    private val initial = LibraryState(
        listOf(group, SubscriptionGroup.manualGroup()), listOf(active, fallback, next), active.id,
    )
    private val session = VpnSession(active.id, servicePid = 1, operationId = 2L, commandId = 3L)

    @Test fun activeProfileIsStoppedOnlyAfterSuccessfulWrite() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val store = FakeLibrary { gate.await() }
        val deletion = launch(start = CoroutineStart.UNDISPATCHED) { store.deleteProfile(active) }

        assertEquals(initial, store.saved)
        assertTrue(store.events.isEmpty())
        gate.complete(Unit)
        deletion.join()

        assertEquals(listOf(fallback, next), store.saved.profiles)
        assertEquals(listOf("saved", "stop", "deleted"), store.events)
        assertEquals(listOf(session), store.stopRequests)
    }

    @Test fun failedActiveProfileDeletionLeavesVpnAndLibraryAlone() = runBlocking {
        val store = FakeLibrary { throw IOException("disk full") }
        store.deleteProfile(active)

        assertEquals(initial, store.saved)
        assertEquals(listOf("error"), store.events)
        assertTrue(store.stopRequests.isEmpty())
    }

    @Test fun failedSubscriptionDeletionLeavesVpnAndLibraryAlone() = runBlocking {
        val store = FakeLibrary { throw IOException("disk full") }
        store.edits.delete({ SubscriptionManager.deleteSubscription(it, group.id) }) {
            store.events += "deleted"
        }

        assertEquals(initial, store.saved)
        assertEquals(listOf("error"), store.events)
        assertTrue(store.stopRequests.isEmpty())
    }

    @Test fun subscriptionDeletionCanBeRetriedAfterWriteFailure() = runBlocking {
        var fail = true
        val store = FakeLibrary { if (fail) throw IOException("disk full") }
        val deleteGroup: (LibraryState) -> LibraryState = { SubscriptionManager.deleteSubscription(it, group.id) }

        store.edits.delete(deleteGroup) { store.events += "deleted" }
        fail = false
        store.edits.delete(deleteGroup) { store.events += "deleted" }

        assertEquals(listOf(SubscriptionGroup.manualGroup()), store.saved.subscriptions)
        assertEquals(listOf(fallback, next), store.saved.profiles)
        assertEquals(listOf("error", "saved", "stop", "deleted"), store.events)
        assertEquals(listOf(session), store.stopRequests)
    }

    @Test fun sessionThatChangesDuringWriteIsNeverStopped() = runBlocking {
        for (replacement in listOf(
            session.copy(profileId = next.id, operationId = 4L, commandId = 5L),
            session.copy(operationId = 4L, commandId = 5L),
        )) {
            val gate = CompletableDeferred<Unit>()
            val store = FakeLibrary { gate.await() }
            val deletion = launch(start = CoroutineStart.UNDISPATCHED) { store.deleteProfile(active) }
            store.activeSession = replacement
            gate.complete(Unit)
            deletion.join()

            assertEquals(listOf("saved", "deleted"), store.events)
            assertTrue(store.stopRequests.isEmpty())
        }
    }

    @Test fun inactiveProfileDeletionKeepsVpnRunning() = runBlocking {
        val store = FakeLibrary()
        store.deleteProfile(next)

        assertEquals(active.id, store.saved.selectedProfileId)
        assertEquals(listOf(active, fallback), store.saved.profiles)
        assertEquals(listOf("saved", "deleted"), store.events)
        assertTrue(store.stopRequests.isEmpty())
    }

    @Test fun cancelledDeletionHasNoSuccessOrErrorEffects() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val store = FakeLibrary { gate.await() }
        val deletion = launch(start = CoroutineStart.UNDISPATCHED) { store.deleteProfile(active) }
        deletion.cancelAndJoin()

        assertEquals(initial, store.saved)
        assertTrue(store.events.isEmpty())
        assertTrue(store.stopRequests.isEmpty())
    }

    @Test(expected = CancellationException::class)
    fun cancellationFromWriterIsPropagated() = runBlocking {
        FakeLibrary { throw CancellationException() }.deleteProfile(active)
    }

    @Test fun commitPendingAfterMarkerIsReportedSeparatelyFromPreMarkerFailure() = runBlocking {
        val events = mutableListOf<String>()
        val stopRequests = mutableListOf<VpnSession>()
        val edits = LibraryEdits(
            write = { throw LibraryCommitPendingException("pending", operationId = "op-1") },
            activeSession = { session },
            stopSession = { stopRequests += it },
            onFailure = { events += "pre-marker-error" },
            onCommitPending = { events += "commit-pending:${it.operationId}" },
        )

        edits.delete({ SubscriptionManager.deleteProfile(it, active.id) }) {
            events += "deleted"
        }

        assertEquals(listOf("commit-pending:op-1"), events)
        assertTrue(stopRequests.isEmpty())
    }

    @Test fun failedSettingsSaveRestoresConfirmedValuesAndCanBeRetried() = runBlocking {
        val settings = SettingsEdits()
        val original = AppSettings(mtu = 1300)
        settings.confirm(original)
        val draft = original.copy(mtu = 1400)

        assertTrue(settings.save(settings.stage(draft)) { throw IOException("disk full") }.isFailure)
        assertTrue(settings.saveFailed)
        assertEquals(original, settings.value)

        settings.acknowledgeFailure()
        assertFalse(settings.saveFailed)
        assertTrue(settings.save(settings.stage(draft)) { draft }.isSuccess)
        assertEquals(draft, settings.confirmed)
        assertEquals(draft, settings.value)
    }

    @Test fun failedAdaptiveFlagSaveRevertsToPreviousValue() = runBlocking {
        val settings = SettingsEdits()
        val initial = AppSettings(adaptiveRecovery = false, adaptiveRemember = true)
        settings.confirm(initial)

        val toggled = initial.copy(adaptiveRecovery = true)
        assertTrue(settings.save(settings.stage(toggled)) { throw IOException("storage error") }.isFailure)
        assertTrue(settings.saveFailed)
        assertFalse(settings.value.adaptiveRecovery)
        assertEquals(initial, settings.confirmed)
    }

    @Test fun deletionDoesNotOverrideNewSelectionWaitingForItsWrite() = runBlocking {
        val settings = SettingsEdits()
        settings.confirm(AppSettings(selectedProfileId = active.id))
        val gate = CompletableDeferred<Unit>()
        val store = FakeLibrary { gate.await() }
        val deletion = launch(start = CoroutineStart.UNDISPATCHED) {
            store.edits.delete({ SubscriptionManager.deleteProfile(it, active.id) }) {
                settings.confirm(settings.confirmed.copy(selectedProfileId = store.saved.selectedProfileId))
            }
        }

        val draft = settings.value.copy(selectedProfileId = next.id)
        val revision = settings.stage(draft)
        gate.complete(Unit)
        deletion.join()

        org.junit.Assert.assertNull(settings.confirmed.selectedProfileId)
        assertEquals(next.id, settings.value.selectedProfileId)
        settings.save(revision) {
            store.saved = store.saved.copy(selectedProfileId = next.id)
            draft
        }
        assertEquals(next.id, settings.confirmed.selectedProfileId)
        assertEquals(next.id, store.saved.selectedProfileId)
    }

    private inner class FakeLibrary(private val beforeWrite: suspend () -> Unit = {}) {
        var saved = initial
        var activeSession = session
        val events = mutableListOf<String>()
        val stopRequests = mutableListOf<VpnSession>()
        val edits = LibraryEdits(
            write = { transform ->
                val edit = LibraryEdit(saved, transform(saved))
                beforeWrite()
                saved = edit.after
                events += "saved"
                edit
            },
            activeSession = { activeSession },
            stopSession = {
                stopRequests += it
                events += "stop"
            },
            onFailure = { events += "error" },
        )

        suspend fun deleteProfile(profile: VpnProfile) {
            edits.delete({ SubscriptionManager.deleteProfile(it, profile.id) }) { events += "deleted" }
        }
    }

    private fun profile(id: String, groupId: String = SubscriptionGroup.MANUAL_GROUP_ID) = VpnProfile(
        id, id, ProfileProtocol.VLESS, "example.org", 443, "", "{}", subscriptionId = groupId,
    )

    @Test fun k02_delayedSingleFieldEditDoesNotResurrectStaleAdaptiveOrScheduleOverRestore() {
        val staleScreenBase = AppSettings(
            selectedProfileId = "old_prof",
            dnsServer = "1.1.1.1",
            accent = 0,
            adaptiveRecovery = true,
            adaptiveOtherGroups = true,
            adaptiveCarrierHint = true,
            adaptiveExperiments = true,
            autoUpdateEnabled = true,
            autoUpdateIntervalMinutes = 120,
            adaptiveResetGeneration = 1L,
        )
        // Пользователь поменял только тему на старом экране
        val delayedIntent = staleScreenBase.copy(accent = 3)

        // За время задержки произошёл restore с новым поколением и выключенными адаптивными флагами
        val restoredLatest = AppSettings(
            selectedProfileId = "restored_prof",
            dnsServer = "9.9.9.9",
            accent = 1,
            adaptiveRecovery = false,
            adaptiveOtherGroups = false,
            adaptiveCarrierHint = false,
            adaptiveExperiments = false,
            autoUpdateEnabled = false,
            autoUpdateIntervalMinutes = 360,
            adaptiveResetGeneration = 2L,
        )

        val mergedAfterRestore = SettingsMergePolicy.applyIntent(
            base = staleScreenBase,
            updated = delayedIntent,
            latest = restoredLatest,
        )
        // При смене поколения устаревшее намерение отбрасывается целиком
        assertEquals(restoredLatest, mergedAfterRestore)

        // На том же поколении (фоновое изменение других полей без restore) применяется ТОЛЬКО изменённое поле accent
        val concurrentLatestSameGen = staleScreenBase.copy(
            selectedProfileId = "concurrent_prof",
            dnsServer = "8.8.8.8",
            adaptiveRecovery = false,
            adaptiveOtherGroups = false,
            adaptiveCarrierHint = false,
            adaptiveExperiments = false,
            autoUpdateEnabled = false,
            nextAutoUpdateMs = 55_000L,
        )
        val mergedSameGen = SettingsMergePolicy.applyIntent(
            base = staleScreenBase,
            updated = delayedIntent,
            latest = concurrentLatestSameGen,
        )
        assertEquals(3, mergedSameGen.accent)
        assertEquals("8.8.8.8", mergedSameGen.dnsServer)
        assertEquals("concurrent_prof", mergedSameGen.selectedProfileId)
        assertFalse(mergedSameGen.adaptiveRecovery)
        assertFalse(mergedSameGen.adaptiveOtherGroups)
        assertFalse(mergedSameGen.adaptiveCarrierHint)
        assertFalse(mergedSameGen.adaptiveExperiments)
        assertFalse(mergedSameGen.autoUpdateEnabled)
        assertEquals(55_000L, mergedSameGen.nextAutoUpdateMs)
    }

    @Test fun s2_splitTunnelFlagModeAndListMergeAtomicallyRespectRestoreGenerationAndRollbackOnError() = runBlocking {
        val base = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = com.mirage.vpn.data.SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.bank.app"),
            allowedApps = emptySet(),
            accent = 0,
            adaptiveResetGeneration = 1L,
        )
        // One user choice updates enabled + mode + allowedApps in a single intent.
        val userIntent = base.copy(
            splitTunnelEnabled = true,
            splitTunnelMode = com.mirage.vpn.data.SplitTunnelMode.INCLUDE,
            allowedApps = setOf("org.mozilla.firefox"),
        )
        val concurrentSameGen = base.copy(accent = 2, nextAutoUpdateMs = 42_000L)
        val merged = SettingsMergePolicy.applyIntent(base = base, updated = userIntent, latest = concurrentSameGen)
        assertTrue(merged.splitTunnelEnabled)
        assertEquals(com.mirage.vpn.data.SplitTunnelMode.INCLUDE, merged.splitTunnelMode)
        assertEquals(setOf("org.mozilla.firefox"), merged.allowedApps)
        assertEquals(setOf("com.bank.app"), merged.excludedApps)
        assertEquals(2, merged.accent)
        assertEquals(42_000L, merged.nextAutoUpdateMs)

        // Disabling split tunnel keeps both app lists intact.
        val pausedIntent = merged.copy(splitTunnelEnabled = false)
        val mergedPaused = SettingsMergePolicy.applyIntent(base = merged, updated = pausedIntent, latest = merged)
        assertFalse(mergedPaused.splitTunnelEnabled)
        assertEquals(com.mirage.vpn.data.SplitTunnelMode.INCLUDE, mergedPaused.splitTunnelMode)
        assertEquals(setOf("org.mozilla.firefox"), mergedPaused.allowedApps)
        assertEquals(setOf("com.bank.app"), mergedPaused.excludedApps)

        // After backup restore (new adaptiveResetGeneration), stale split-tunnel intent is discarded.
        val restored = AppSettings(
            splitTunnelEnabled = false,
            splitTunnelMode = com.mirage.vpn.data.SplitTunnelMode.EXCLUDE,
            excludedApps = setOf("com.restored.app"),
            allowedApps = emptySet(),
            adaptiveResetGeneration = 2L,
        )
        assertEquals(restored, SettingsMergePolicy.applyIntent(base = base, updated = userIntent, latest = restored))

        // Failed persistence rolls back UI state to confirmed settings.
        val edits = SettingsEdits()
        edits.confirm(base)
        val rev = edits.stage(userIntent)
        assertEquals(userIntent, edits.value)
        val res = edits.save(rev) { throw IllegalArgumentException("corrupt settings.json") }
        assertTrue(res.isFailure)
        assertTrue(edits.saveFailed)
        assertEquals(base, edits.value)
        assertEquals(base, edits.confirmed)
    }
}
