package com.mirage.vpn.data

import java.util.WeakHashMap

/**
 * Memoizes pure results for immutable profile JSON. Never retain the key in the value:
 * credentials must be collectible when the library releases the configuration.
 * Equal JSON can have different semantics for a typed profile and a raw Xray import.
 */
internal class ProfileConfigCache<T : Any> {
    private val byProtocol = ProfileProtocol.entries.associateWith { WeakHashMap<String, T>() }

    fun getOrCompute(protocol: ProfileProtocol, config: String, compute: () -> T): T {
        val cache = byProtocol.getValue(protocol)
        synchronized(cache) { cache[config]?.let { return it } }
        // Parsing may be expensive. Concurrent misses may duplicate work but never block readers.
        val result = compute()
        return synchronized(cache) { cache.getOrPut(config) { result } }
    }
}
