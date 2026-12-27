package com.mirage.vpn.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

class AppIconLoaderTest {

    private data class FakeIcon(
        val id: String,
        val bytes: Int,
    )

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
    }

    private fun keyFor(
        pkg: String,
        userId: Int = 0,
        versionCode: Long = 1L,
        lastUpdateTime: Long = 1000L,
        sizePx: Int = 108,
        densityDpi: Int = 480,
    ): AppIconKey = AppIconKey(
        packageName = pkg,
        userId = userId,
        versionCode = versionCode,
        lastUpdateTime = lastUpdateTime,
        sizePx = sizePx,
        densityDpi = densityDpi,
    )

    @Test(timeout = 5_000L)
    fun cacheHitReturnsWithoutCallingSourceAndReopenReusesCache() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val calls = AtomicInteger(0)
        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                calls.incrementAndGet()
                FakeIcon(key.packageName, bytes = 1024)
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val key = keyFor("com.example.alpha")
            val firstDeferred = async(start = CoroutineStart.UNDISPATCHED) { loader.load(key) }
            dispatcher.runAll()
            val first = firstDeferred.await()
            assertEquals("com.example.alpha", first?.id)
            assertEquals(1, calls.get())

            // Reopen / repeat request hits cache immediately without touching source.
            assertSame(first, loader.getCached(key))
            val second = loader.load(key)
            assertSame(first, second)
            assertEquals(1, calls.get())
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun coalescesConcurrentIdenticalRequestsAndCancelsOnlyWhenAllWaitersCancel() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val sourceCancelled = AtomicInteger(0)

        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                calls.incrementAndGet()
                try {
                    gate.await()
                    FakeIcon(key.packageName, bytes = 512)
                } catch (e: CancellationException) {
                    sourceCancelled.incrementAndGet()
                    throw e
                }
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val key = keyFor("com.example.shared")
            val req1 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(key) }
            val req2 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(key) }
            val req3 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(key) }
            dispatcher.runAll()

            // Only one underlying fetch started for 3 identical requests.
            assertEquals(1, calls.get())

            // Cancelling one waiter keeps the fetch alive for the remaining waiters.
            req1.cancel()
            dispatcher.runAll()
            assertEquals(0, sourceCancelled.get())

            gate.complete(Unit)
            dispatcher.runAll()
            val res2 = req2.await()
            val res3 = req3.await()
            assertSame(res2, res3)
            assertEquals("com.example.shared", res2?.id)

            // Full cancellation of a new request cancels the underlying fetch and propagates CancellationException.
            val gate2 = CompletableDeferred<Unit>()
            val caught = AtomicReference<Throwable?>(null)
            val loader2 = AppIconLoader<FakeIcon>(
                source = {
                    try {
                        gate2.await()
                        FakeIcon("never", 100)
                    } catch (e: CancellationException) {
                        sourceCancelled.incrementAndGet()
                        throw e
                    }
                },
                sizeOf = { it.bytes },
                dispatcher = dispatcher,
            )
            try {
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        loader2.load(keyFor("com.example.cancelme"))
                    } catch (t: Throwable) {
                        caught.set(t)
                        throw t
                    }
                }
                dispatcher.runAll()
                job.cancel()
                job.join()
                dispatcher.runAll()
                assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)
                assertEquals(1, sourceCancelled.get())
            } finally {
                loader2.close()
            }
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun enforcesConcurrencyLimitOfThree() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                val now = active.incrementAndGet()
                peak.accumulateAndGet(now, ::maxOf)
                try {
                    gates.computeIfAbsent(key.packageName) { CompletableDeferred() }.await()
                    FakeIcon(key.packageName, bytes = 256)
                } finally {
                    active.decrementAndGet()
                }
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
            maxConcurrency = 3,
        )
        try {
            val jobs = (0 until 10).map { i ->
                val key = keyFor("com.example.p$i")
                async(start = CoroutineStart.UNDISPATCHED) { loader.load(key) }
            }
            dispatcher.runAll()

            // At most 3 loads run concurrently.
            assertEquals(3, active.get())
            assertEquals(3, peak.get())

            // Release all gates incrementally and ensure peak never exceeds 3.
            for (i in 0 until 10) {
                gates.computeIfAbsent("com.example.p$i") { CompletableDeferred() }.complete(Unit)
                dispatcher.runAll()
            }
            val results = jobs.map { it.await() }
            assertEquals(10, results.count { it != null })
            assertEquals(3, peak.get())
            assertEquals(0, active.get())
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun byteLruEvictsLeastRecentlyUsedAndRespectsSixMiBDefault() = runBlocking {
        assertEquals(6 * 1024 * 1024, AppIconLoader.DEFAULT_MAX_CACHE_BYTES)

        val dispatcher = ControlledDispatcher()
        val calls = AtomicInteger(0)
        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                calls.incrementAndGet()
                FakeIcon(key.packageName, bytes = 1000)
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
            maxBytes = 2500, // fits at most 2 icons of 1000 bytes
        )
        try {
            val kA = keyFor("com.lru.a")
            val kB = keyFor("com.lru.b")
            val kC = keyFor("com.lru.c")

            val dA = async(start = CoroutineStart.UNDISPATCHED) { loader.load(kA) }
            val dB = async(start = CoroutineStart.UNDISPATCHED) { loader.load(kB) }
            dispatcher.runAll()
            dA.await()
            dB.await()
            assertEquals(2000, loader.cacheBytes())

            // Touch A so B becomes least recently used.
            assertEquals("com.lru.a", loader.getCached(kA)?.id)

            // Load C -> B must be evicted, A and C remain.
            val dC = async(start = CoroutineStart.UNDISPATCHED) { loader.load(kC) }
            dispatcher.runAll()
            dC.await()

            assertEquals(2000, loader.cacheBytes())
            assertEquals(1, loader.evictionCount())
            assertEquals("com.lru.a", loader.getCached(kA)?.id)
            assertNull(loader.getCached(kB))
            assertEquals("com.lru.c", loader.getCached(kC)?.id)
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun packageUpdateEvictsStaleEntryAndLoadsNewVersion() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val loader = AppIconLoader<FakeIcon>(
            source = { key -> FakeIcon("${key.packageName}@${key.versionCode}:${key.lastUpdateTime}", bytes = 500) },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val v1 = keyFor("com.upd.app", versionCode = 1L, lastUpdateTime = 100L)
            val d1 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(v1) }
            dispatcher.runAll()
            assertEquals("com.upd.app@1:100", d1.await()?.id)
            assertEquals(1, loader.cacheSize())

            // Package updated (versionCode changed) -> stale v1 entry is evicted on v2 load.
            val v2 = keyFor("com.upd.app", versionCode = 2L, lastUpdateTime = 200L)
            val d2 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(v2) }
            dispatcher.runAll()
            assertEquals("com.upd.app@2:200", d2.await()?.id)
            assertEquals(1, loader.cacheSize())
            assertNull(loader.getCached(v1))
            assertEquals("com.upd.app@2:200", loader.getCached(v2)?.id)

            // pruneForCatalog removes disappeared or updated packages from cache.
            val catalogWithoutApp = SplitAppCatalog(
                ownUid = 10000,
                selfPackage = "com.mirage.vpn",
                availableApps = emptyList(),
                unavailablePackages = emptyList(),
            )
            assertEquals(1, loader.pruneForCatalog(catalogWithoutApp))
            assertEquals(0, loader.cacheSize())
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun missingPackageOrErrorReturnsNullAndClearsStaleEntry() = runBlocking {
        val dispatcher = ControlledDispatcher()
        var mode = "ok"
        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                when (mode) {
                    "ok" -> FakeIcon(key.packageName, bytes = 400)
                    "missing" -> null
                    else -> throw IllegalStateException("corrupt drawable")
                }
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val k1 = keyFor("com.vanish.app", versionCode = 1L)
            val d1 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(k1) }
            dispatcher.runAll()
            assertEquals("com.vanish.app", d1.await()?.id)

            // Package disappears on v2 -> returns null (placeholder) and clears old entry.
            mode = "missing"
            val k2 = keyFor("com.vanish.app", versionCode = 2L)
            val d2 = async(start = CoroutineStart.UNDISPATCHED) { loader.load(k2) }
            dispatcher.runAll()
            assertNull(d2.await())
            assertEquals(0, loader.cacheSize())

            // Single icon error leaves placeholder and does not break other icons.
            mode = "error"
            val dErr = async(start = CoroutineStart.UNDISPATCHED) { loader.load(keyFor("com.broken.app")) }
            dispatcher.runAll()
            assertNull(dErr.await())

            mode = "ok"
            val dGood = async(start = CoroutineStart.UNDISPATCHED) { loader.load(keyFor("com.healthy.app")) }
            dispatcher.runAll()
            assertEquals("com.healthy.app", dGood.await()?.id)
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun lateResponseAAfterBIsRejectedByIconSlot() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                if (key.packageName == "com.slot.a") gateA.await() else gateB.await()
                FakeIcon(key.packageName, bytes = 256)
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val keyA = keyFor("com.slot.a")
            val keyB = keyFor("com.slot.b")
            val slot = AppIconSlot<FakeIcon>()

            // Row bound to A; fetch A starts.
            slot.bind(keyA, loader.getCached(keyA))
            val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
                val iconA = loader.load(keyA)
                slot.applyResult(keyA, iconA)
            }

            // Row recycled/rebound to B before A finishes.
            slot.bind(keyB, loader.getCached(keyB))
            val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
                val iconB = loader.load(keyB)
                slot.applyResult(keyB, iconB)
            }
            dispatcher.runAll()

            // B completes first -> slot shows B.
            gateB.complete(Unit)
            dispatcher.runAll()
            jobB.join()
            assertEquals(keyB, slot.displayedKey)
            assertEquals("com.slot.b", slot.displayedIcon?.id)

            // Late response A arrives after B -> rejected, slot still shows B.
            gateA.complete(Unit)
            dispatcher.runAll()
            jobA.join()
            assertEquals(keyB, slot.displayedKey)
            assertEquals("com.slot.b", slot.displayedIcon?.id)
            assertFalse(slot.applyResult(keyA, FakeIcon("com.slot.a", 256)))
        } finally {
            loader.close()
        }
    }

    @Test(timeout = 5_000L)
    fun opening1000RowCatalogLoadsIconsOnlyForVisibleRows() = runBlocking {
        val dispatcher = ControlledDispatcher()
        val requestedPackages = ConcurrentHashMap.newKeySet<String>()
        val loader = AppIconLoader<FakeIcon>(
            source = { key ->
                requestedPackages.add(key.packageName)
                FakeIcon(key.packageName, bytes = 512)
            },
            sizeOf = { it.bytes },
            dispatcher = dispatcher,
        )
        try {
            val entries = (0 until 1000).map { i ->
                SplitAppEntry("com.catalog.app%04d".format(i), "App %04d".format(i), uid = 20000 + i)
            }
            val catalog = SplitSelection.buildCatalog(
                selfPackage = "com.mirage.vpn",
                ownUid = 10000,
                launcherApps = entries,
                initialSelected = emptySet(),
                resolvePackage = { null },
            )

            // Simulate LazyColumn viewport rendering only the first 12 visible rows out of 1000.
            val visibleWindow = catalog.availableApps.take(12)
            val jobs = visibleWindow.map { app ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    loader.load(app.iconKey(sizePx = 108, densityDpi = 480))
                }
            }
            dispatcher.runAll()
            jobs.forEach { it.await() }

            assertEquals(12, requestedPackages.size)
            assertEquals(visibleWindow.map { it.packageName }.toSet(), requestedPackages)
        } finally {
            loader.close()
        }
    }
}
