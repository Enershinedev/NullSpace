package com.mirage.vpn.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

data class AppIconKey(
    val packageName: String,
    val userId: Int,
    val versionCode: Long,
    val lastUpdateTime: Long,
    val sizePx: Int,
    val densityDpi: Int,
)

internal fun SplitAppEntry.iconKey(sizePx: Int, densityDpi: Int): AppIconKey = AppIconKey(
    packageName = packageName,
    userId = userId,
    versionCode = versionCode,
    lastUpdateTime = lastUpdateTime,
    sizePx = sizePx,
    densityDpi = densityDpi,
)

class LoadedAppIcon(
    val key: AppIconKey,
    val imageBitmap: ImageBitmap,
    val byteCount: Int,
)

internal class ByteLruCache<K : Any, V : Any>(
    val maxBytes: Int,
    private val sizeOf: (V) -> Int,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be positive, got $maxBytes" }
    }

    private data class Entry<V>(val value: V, val bytes: Int)

    private val lock = Any()
    private val map = LinkedHashMap<K, Entry<V>>(32, 0.75f, true)
    private var totalBytes = 0
    private var evictions = 0

    fun get(key: K): V? = synchronized(lock) {
        map[key]?.value
    }

    fun put(key: K, value: V): Boolean {
        val bytes = max(1, sizeOf(value))
        synchronized(lock) {
            val previous = map.remove(key)
            if (previous != null) {
                totalBytes -= previous.bytes
            }
            if (bytes > maxBytes) {
                return false
            }
            map[key] = Entry(value, bytes)
            totalBytes += bytes
            trimToSizeLocked(maxBytes)
            return true
        }
    }

    fun remove(key: K): V? = synchronized(lock) {
        val removed = map.remove(key) ?: return null
        totalBytes -= removed.bytes
        removed.value
    }

    fun removeIf(predicate: (K) -> Boolean): Int = synchronized(lock) {
        var removedCount = 0
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry.key)) {
                totalBytes -= entry.value.bytes
                iterator.remove()
                removedCount++
            }
        }
        removedCount
    }

    fun clear() = synchronized(lock) {
        map.clear()
        totalBytes = 0
    }

    fun currentBytes(): Int = synchronized(lock) { totalBytes }

    fun size(): Int = synchronized(lock) { map.size }

    fun evictionCount(): Int = synchronized(lock) { evictions }

    private fun trimToSizeLocked(limit: Int) {
        val iterator = map.entries.iterator()
        while (totalBytes > limit && iterator.hasNext()) {
            val eldest = iterator.next()
            totalBytes -= eldest.value.bytes
            iterator.remove()
            evictions++
        }
    }
}

class AppIconLoader<T : Any>(
    private val source: suspend (AppIconKey) -> T?,
    sizeOf: (T) -> Int,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    val maxBytes: Int = DEFAULT_MAX_CACHE_BYTES,
    val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
) {
    init {
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
    }

    private class InFlight<T>(
        val deferred: Deferred<T?>,
        var waiters: Int = 0,
    )

    private val cache = ByteLruCache<AppIconKey, T>(maxBytes = maxBytes, sizeOf = sizeOf)
    private val semaphore = Semaphore(maxConcurrency)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val flightLock = Any()
    private val inFlight = HashMap<AppIconKey, InFlight<T>>()

    fun getCached(key: AppIconKey): T? = cache.get(key)

    suspend fun load(key: AppIconKey): T? {
        currentCoroutineContext().ensureActive()
        evictStaleVersions(key)
        cache.get(key)?.let { return it }

        val entry = synchronized(flightLock) {
            cache.get(key)?.let { cached ->
                return cached
            }
            val existing = inFlight[key]
            if (existing != null && !existing.deferred.isCancelled) {
                existing.waiters++
                existing
            } else {
                val created = InFlight<T>(
                    deferred = startFetchAsync(key),
                    waiters = 1,
                )
                inFlight[key] = created
                created
            }
        }

        return try {
            entry.deferred.await()
        } catch (e: CancellationException) {
            throw e
        } finally {
            releaseWaiter(key, entry)
        }
    }

    private fun startFetchAsync(key: AppIconKey): Deferred<T?> = scope.async(dispatcher) {
        try {
            semaphore.withPermit {
                currentCoroutineContext().ensureActive()
                val loaded = withContext(dispatcher) {
                    currentCoroutineContext().ensureActive()
                    source(key)
                }
                currentCoroutineContext().ensureActive()
                if (loaded != null) {
                    evictStaleVersions(key)
                    cache.put(key, loaded)
                } else {
                    invalidatePackage(key.packageName, key.userId)
                }
                loaded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            evictStaleVersions(key)
            null
        } finally {
            synchronized(flightLock) {
                val current = inFlight[key]
                if (current != null && current.deferred === coroutineContext[kotlinx.coroutines.Job]) {
                    inFlight.remove(key)
                }
            }
        }
    }

    private fun releaseWaiter(key: AppIconKey, entry: InFlight<T>) {
        var shouldCancel = false
        synchronized(flightLock) {
            entry.waiters = max(0, entry.waiters - 1)
            if (entry.waiters == 0) {
                if (inFlight[key] === entry) {
                    inFlight.remove(key)
                }
                if (entry.deferred.isActive) {
                    shouldCancel = true
                }
            }
        }
        if (shouldCancel) {
            entry.deferred.cancel()
        }
    }

    private fun evictStaleVersions(key: AppIconKey) {
        cache.removeIf { existing ->
            existing.packageName == key.packageName &&
                existing.userId == key.userId &&
                (existing.versionCode != key.versionCode || existing.lastUpdateTime != key.lastUpdateTime)
        }
    }

    fun invalidatePackage(packageName: String, userId: Int? = null): Int = cache.removeIf { existing ->
        existing.packageName == packageName && (userId == null || existing.userId == userId)
    }

    fun pruneForCatalog(catalog: SplitAppCatalog): Int {
        val currentByPkgUser = HashMap<Pair<String, Int>, Pair<Long, Long>>(catalog.availableApps.size)
        for (app in catalog.availableApps) {
            currentByPkgUser[app.packageName to app.userId] = app.versionCode to app.lastUpdateTime
        }
        return cache.removeIf { existing ->
            val current = currentByPkgUser[existing.packageName to existing.userId]
            current == null || current.first != existing.versionCode || current.second != existing.lastUpdateTime
        }
    }

    fun clear() {
        cache.clear()
    }

    fun close() {
        synchronized(flightLock) {
            inFlight.clear()
        }
        scope.cancel()
    }

    fun cacheBytes(): Int = cache.currentBytes()

    fun cacheSize(): Int = cache.size()

    fun evictionCount(): Int = cache.evictionCount()

    companion object {
        const val DEFAULT_MAX_CACHE_BYTES: Int = 6 * 1024 * 1024
        const val DEFAULT_MAX_CONCURRENCY: Int = 3
    }
}

internal class AppIconSlot<T : Any> {
    private var activeKey: AppIconKey? = null
    var displayedKey: AppIconKey? = null
        private set
    var displayedIcon: T? = null
        private set

    fun bind(key: AppIconKey, cached: T? = null) {
        activeKey = key
        if (cached != null) {
            displayedKey = key
            displayedIcon = cached
        } else if (displayedKey != key) {
            displayedKey = null
            displayedIcon = null
        }
    }

    fun applyResult(key: AppIconKey, icon: T?): Boolean {
        if (activeKey != key) return false
        if (icon != null) {
            displayedKey = key
            displayedIcon = icon
        } else {
            displayedKey = null
            displayedIcon = null
        }
        return true
    }
}

internal object AndroidAppIconRenderer {
    fun loadIcon(
        packageManager: PackageManager,
        key: AppIconKey,
    ): LoadedAppIcon? {
        if (key.sizePx <= 0) return null
        val drawable = try {
            packageManager.getApplicationIcon(key.packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        } catch (_: Throwable) {
            return null
        }
        val bitmap = renderDrawableToBitmap(drawable, key.sizePx) ?: return null
        return LoadedAppIcon(
            key = key,
            imageBitmap = bitmap.asImageBitmap(),
            byteCount = bitmap.allocationByteCount,
        )
    }

    fun renderDrawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap? {
        if (sizePx <= 0) return null
        val bitmap = createBitmap(sizePx, sizePx)
        val canvas = Canvas(bitmap)
        val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable.mutate()
        val intrinsicW = copy.intrinsicWidth
        val intrinsicH = copy.intrinsicHeight
        if (intrinsicW > 0 && intrinsicH > 0 && intrinsicW != intrinsicH) {
            val scale = sizePx.toFloat() / max(intrinsicW, intrinsicH).toFloat()
            val targetW = max(1, (intrinsicW * scale).roundToInt())
            val targetH = max(1, (intrinsicH * scale).roundToInt())
            val left = (sizePx - targetW) / 2
            val top = (sizePx - targetH) / 2
            copy.setBounds(left, top, left + targetW, top + targetH)
        } else {
            copy.setBounds(0, 0, sizePx, sizePx)
        }
        copy.draw(canvas)
        return bitmap
    }
}

internal object AppIconRegistry {
    private val lock = Any()
    @Volatile
    private var instance: AppIconLoader<LoadedAppIcon>? = null

    fun get(context: Context): AppIconLoader<LoadedAppIcon> {
        instance?.let { return it }
        return synchronized(lock) {
            instance?.let { return@synchronized it }
            val appContext = context.applicationContext
            val pm = appContext.packageManager
            AppIconLoader(
                source = { key -> AndroidAppIconRenderer.loadIcon(pm, key) },
                sizeOf = { it.byteCount },
                dispatcher = Dispatchers.IO,
                maxBytes = AppIconLoader.DEFAULT_MAX_CACHE_BYTES,
                maxConcurrency = AppIconLoader.DEFAULT_MAX_CONCURRENCY,
            ).also { instance = it }
        }
    }

    fun clearCache() {
        instance?.clear()
    }
}
