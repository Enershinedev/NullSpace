package com.mirage.vpn.ui

import android.content.pm.ApplicationInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

class AppListTest {

    private class ControlledDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(queue) {
                queue.addLast(block)
            }
        }

        fun runNext(): Boolean {
            val task = synchronized(queue) {
                if (queue.isEmpty()) null else queue.removeFirst()
            } ?: return false
            task.run()
            return true
        }

        fun runAll(): Int {
            var count = 0
            while (runNext()) {
                count++
            }
            return count
        }

        fun pendingCount(): Int = synchronized(queue) { queue.size }
    }

    private val selfPkg = "com.mirage.vpn"
    private val ownUid = 10000

    @Test
    fun largeList1000AppsSortsSelectedFirstAndPreservesStableOrderUntilReopen() {
        val entries = (0 until 1000).map { i ->
            SplitAppEntry(
                packageName = "com.example.app%04d".format(i),
                label = "App %04d".format(999 - i),
                uid = 20000 + i,
                hasLauncher = true,
                isSystem = false,
            )
        }
        val initialSelected = setOf("com.example.app0010", "com.example.app0500", "com.example.app0005")
        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = entries,
            initialSelected = initialSelected,
            resolvePackage = { null },
        )

        assertEquals(1000, catalog.availableApps.size)
        // Selected at open are at the top, sorted by label then packageName:
        // app0500 ("App 0499"), app0010 ("App 0989"), app0005 ("App 0994").
        assertEquals(
            listOf("com.example.app0500", "com.example.app0010", "com.example.app0005"),
            catalog.availableApps.take(3).map { it.packageName },
        )
        // Remaining items are sorted by label ascending: app0999 ("App 0000"), app0998 ("App 0001"), ...
        assertEquals("com.example.app0999", catalog.availableApps[3].packageName)
        assertEquals("com.example.app0998", catalog.availableApps[4].packageName)

        // Toggling another app does NOT reorder the list while the dialog stays open.
        val toggled = SplitSelection.toggleApp(initialSelected, catalog.availableApps[3], catalog)
        val afterToggle = SplitSelection.filteredAvailableApps(
            catalog = catalog,
            query = "",
            selected = toggled,
            showSystemApps = false,
        )
        assertEquals(catalog.availableApps.map { it.packageName }, afterToggle.map { it.packageName })

        // Reopening with updated selection moves the newly selected app into the top group.
        val reopened = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = entries,
            initialSelected = toggled,
            resolvePackage = { null },
        )
        assertEquals(
            listOf("com.example.app0999", "com.example.app0500", "com.example.app0010", "com.example.app0005"),
            reopened.availableApps.take(4).map { it.packageName },
        )
    }

    @Test
    fun identicalLabelsAreOrderedByPackageName() {
        val entries = listOf(
            SplitAppEntry("com.vendor.z", "Camera", uid = 10101),
            SplitAppEntry("com.vendor.a", "camera", uid = 10102),
            SplitAppEntry("com.vendor.m", "Camera", uid = 10103),
            SplitAppEntry("com.sel.b", "Browser", uid = 10104),
            SplitAppEntry("com.sel.a", "browser", uid = 10105),
        )
        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = entries,
            initialSelected = setOf("com.sel.b", "com.sel.a"),
            resolvePackage = { null },
        )
        assertEquals(
            listOf("com.sel.a", "com.sel.b", "com.vendor.a", "com.vendor.m", "com.vendor.z"),
            catalog.availableApps.map { it.packageName },
        )
    }

    @Test
    fun twoLauncherActivitiesDeduplicateBeforeExpensiveLoad() {
        val expensiveLoads = HashMap<String, AtomicInteger>()
        fun candidate(pkg: String, label: String, uid: Int): RawLauncherCandidate =
            RawLauncherCandidate(
                packageName = pkg,
                uid = uid,
                loadEntry = {
                    expensiveLoads.computeIfAbsent(pkg) { AtomicInteger(0) }.incrementAndGet()
                    SplitAppEntry(pkg, label, uid = uid, hasLauncher = true)
                },
            )

        val candidates = listOf(
            candidate("com.dual.app", "Dual First", uid = 10200),
            candidate("com.dual.app", "Dual Second", uid = 10200),
            candidate(selfPkg, "NullSpace", uid = ownUid),
            candidate("com.single.app", "Single", uid = 10201),
        )

        val catalog = SplitSelection.buildCatalogFromCandidates(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherCandidates = candidates,
            initialSelected = emptySet(),
            resolvePackage = { null },
        )

        assertEquals(listOf("com.dual.app", "com.single.app"), catalog.availableApps.map { it.packageName })
        assertEquals(1, expensiveLoads["com.dual.app"]?.get() ?: 0)
        assertEquals(0, expensiveLoads[selfPkg]?.get() ?: 0)
        assertEquals(1, expensiveLoads["com.single.app"]?.get() ?: 0)
    }

    @Test
    fun caseInsensitiveSearchMatchesLabelAndPackageName() {
        val entries = listOf(
            SplitAppEntry("org.telegram.messenger", "Telegram", uid = 10301),
            SplitAppEntry("com.whatsapp", "WhatsApp", uid = 10302),
            SplitAppEntry("com.android.chrome", "Chrome", uid = 10303),
        )
        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = entries,
            initialSelected = emptySet(),
            resolvePackage = { null },
        )

        // Search by package name (mixed case)
        val byPkg = SplitSelection.filteredAvailableApps(catalog, query = "MESSENGER", selected = emptySet())
        assertEquals(listOf("org.telegram.messenger"), byPkg.map { it.packageName })

        // Search by label (mixed case)
        val byLabel = SplitSelection.filteredAvailableApps(catalog, query = "wHaTs", selected = emptySet())
        assertEquals(listOf("com.whatsapp"), byLabel.map { it.packageName })
    }

    @Test
    fun systemFilterChecksBothFlagsAndKeepsSelectedSystemApps() {
        assertFalse(isSystemApplicationFlags(0))
        assertTrue(isSystemApplicationFlags(ApplicationInfo.FLAG_SYSTEM))
        assertTrue(isSystemApplicationFlags(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
        assertTrue(isSystemApplicationFlags(ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))

        val userApp = SplitAppEntry("com.user.app", "User App", uid = 10401, isSystem = false)
        val sysSelected = SplitAppEntry("com.sys.selected", "Sys Selected", uid = 10402, isSystem = true)
        val sysUpdated = SplitAppEntry("com.sys.updated", "Sys Updated", uid = 10403, isSystem = true)
        val sysSharedPeer = SplitAppEntry("com.sys.sharedpeer", "Sys Peer", uid = 10402, isSystem = true)

        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = listOf(userApp, sysSelected, sysUpdated, sysSharedPeer),
            initialSelected = setOf(sysSelected.packageName),
            resolvePackage = { null },
        )

        val hiddenSystem = SplitSelection.filteredAvailableApps(
            catalog = catalog,
            query = "",
            selected = setOf(sysSelected.packageName),
            showSystemApps = false,
        )
        // Selected system app (and its shared-UID peer, which is checked) remain visible; unselected system app is hidden.
        assertEquals(
            listOf(sysSharedPeer.packageName, sysSelected.packageName, userApp.packageName),
            hiddenSystem.map { it.packageName },
        )

        // With showSystemApps = true, all system apps are visible.
        val allVisible = SplitSelection.filteredAvailableApps(
            catalog = catalog,
            query = "",
            selected = setOf(sysSelected.packageName),
            showSystemApps = true,
        )
        assertEquals(4, allVisible.size)
        assertTrue(allVisible.any { it.packageName == sysUpdated.packageName })
    }

    @Test(timeout = 5_000L)
    fun catalogLoadErrorSupportsRetryWithControlledDispatcher() = runBlocking {
        val dispatcher = ControlledDispatcher()
        var failNext = true
        val attempts = AtomicInteger(0)
        val loader = object : SplitAppCatalogLoader {
            override suspend fun hasAvailableExternalUid(packages: Set<String>): Boolean = true
            override suspend fun loadCatalog(initialSelected: Set<String>): SplitAppCatalog = withContext(dispatcher) {
                attempts.incrementAndGet()
                if (failNext) {
                    throw IOException("PackageManager IPC failed")
                }
                SplitSelection.buildCatalog(
                    selfPackage = selfPkg,
                    ownUid = ownUid,
                    launcherApps = listOf(SplitAppEntry("com.ok.app", "Ok App", uid = 10501)),
                    initialSelected = initialSelected,
                    resolvePackage = { null },
                )
            }
        }

        val firstDeferred = async(start = CoroutineStart.UNDISPATCHED) { runCatching { loader.loadCatalog(emptySet()) } }
        dispatcher.runAll()
        val firstResult = firstDeferred.await()
        assertTrue(firstResult.isFailure)
        assertEquals(1, attempts.get())

        failNext = false
        val retryDeferred = async(start = CoroutineStart.UNDISPATCHED) { runCatching { loader.loadCatalog(emptySet()) } }
        dispatcher.runAll()
        val retryResult = retryDeferred.await()
        assertTrue(retryResult.isSuccess)
        assertEquals(2, attempts.get())
        assertEquals(listOf("com.ok.app"), retryResult.getOrThrow().availableApps.map { it.packageName })
    }

    @Test(timeout = 5_000L)
    fun asyncFilteringAppliesOnlyLatestQueryWhenLateResponseAArrivesAfterB() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val controller = AppListFilterController(dispatcher)
        val entries = (0 until 1000).map { i ->
            SplitAppEntry("com.pkg.item$i", "Item $i", uid = 20000 + i)
        }
        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = entries,
            initialSelected = emptySet(),
            resolvePackage = { null },
        )

        // Dispatch query A ("item1"), then query B ("item999") before A runs.
        val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
            controller.submit(catalog, query = "item1", selected = emptySet(), showSystemApps = true)
        }
        val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
            controller.submit(catalog, query = "item999", selected = emptySet(), showSystemApps = true)
        }

        // Run A first on worker dispatcher, then B, so A finishes with stale seq (1 != 2) and must not overwrite B.
        assertEquals(2, dispatcher.pendingCount())
        dispatcher.runAll()
        jobA.join()
        jobB.join()

        assertEquals(listOf("com.pkg.item999"), controller.items.value.map { it.packageName })
    }

    @Test(timeout = 5_000L)
    fun cancellationDuringFilterOrBuildPropagatesCancellationException() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val controller = AppListFilterController(dispatcher)
        val catalog = SplitSelection.buildCatalog(
            selfPackage = selfPkg,
            ownUid = ownUid,
            launcherApps = listOf(SplitAppEntry("com.pkg.a", "A", uid = 10601)),
            initialSelected = emptySet(),
            resolvePackage = { null },
        )

        val caught = AtomicReference<Throwable?>(null)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                controller.submit(catalog, query = "a", selected = emptySet(), showSystemApps = true)
            } catch (t: Throwable) {
                caught.set(t)
                throw t
            }
        }
        job.cancel()
        dispatcher.runAll()
        job.join()
        assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)

        // Also verify buildCatalogFromCandidates checks active state and propagates CancellationException.
        val started = CompletableDeferred<Unit>()
        val buildCaught = AtomicReference<Throwable?>(null)
        val buildJob = launch(start = CoroutineStart.UNDISPATCHED) {
            val ctx = currentCoroutineContext()
            try {
                withContext(dispatcher) {
                    started.complete(Unit)
                    SplitSelection.buildCatalogFromCandidates(
                        selfPackage = selfPkg,
                        ownUid = ownUid,
                        launcherCandidates = listOf(
                            RawLauncherCandidate("com.a", 10701) { SplitAppEntry("com.a", "A", 10701) },
                        ),
                        initialSelected = emptySet(),
                        resolvePackage = { null },
                        onCheckActive = { ctx.ensureActive() },
                    )
                }
            } catch (t: Throwable) {
                buildCaught.set(t)
                throw t
            }
        }
        buildJob.cancel()
        dispatcher.runAll()
        buildJob.join()
        assertTrue("Expected CancellationException, got ${buildCaught.get()}", buildCaught.get() is CancellationException)
    }
}
