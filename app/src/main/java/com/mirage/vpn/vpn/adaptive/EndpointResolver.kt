package com.mirage.vpn.vpn.adaptive

import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import com.mirage.vpn.core.adaptive.EndpointProjection
import com.mirage.vpn.core.adaptive.GlobalAddressPolicy
import com.mirage.vpn.data.StrategyId
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume

internal enum class Nat64State {
    /** Dual-stack or verified non-synthesized IPv6. */
    NONE_OR_VERIFIED,
    /** IPv6-only with unknown or active DNS64/NAT64 synthesis; keep BASE. */
    UNKNOWN_OR_SYNTHESIZED,
}

internal data class EndpointDnsPolicy(
    val ipv6Enabled: Boolean,
    val hasExternalIpv6Route: Boolean,
    val isIpv6OnlyNetwork: Boolean = false,
    val nat64State: Nat64State = Nat64State.NONE_OR_VERIFIED,
)

internal data class ResolvedEndpointCandidate(
    val strategy: StrategyId,
    val address: String,
    val resolvedAtElapsedMs: Long,
    val linkEpoch: Long,
) {
    fun isValidAt(nowElapsedMs: Long, currentLinkEpoch: Long): Boolean {
        if (linkEpoch != currentLinkEpoch) return false
        val age = nowElapsedMs - resolvedAtElapsedMs
        return age in 0L..EndpointResolver.EPHEMERAL_TTL_MS
    }
}

internal interface EndpointDnsClient {
    suspend fun query(domain: String, timeoutMs: Long): List<InetAddress>?
}

internal class AndroidDnsResolverClient(
    private val network: Network,
    private val executor: Executor = defaultExecutor,
) : EndpointDnsClient {

    override suspend fun query(domain: String, timeoutMs: Long): List<InetAddress>? {
        val signal = CancellationSignal()
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<List<InetAddress>?> { cont ->
                    cont.invokeOnCancellation {
                        runCatching { signal.cancel() }
                    }
                    try {
                        DnsResolver.getInstance().query(
                            network,
                            domain,
                            DnsResolver.FLAG_EMPTY,
                            executor,
                            signal,
                            object : DnsResolver.Callback<List<InetAddress>> {
                                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                                    if (cont.isActive) {
                                        cont.resume(if (rcode == 0) answer else emptyList())
                                    }
                                }

                                override fun onError(error: DnsResolver.DnsException) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            },
                        )
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } ?: run {
                runCatching { signal.cancel() }
                null
            }
        } catch (_: Throwable) {
            runCatching { signal.cancel() }
            null
        }
    }

    companion object {
        private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "nullspace-ep-dns").apply { isDaemon = true }
        }
    }
}

/**
 * E4 explicit system DNS resolver for VPN entry hostnames only.
 * Never resolves control probe hostnames directly; enforces 1500ms timeout, IANA global-routable
 * filtering, IPv6/NAT64 guards, 30s in-memory TTL, linkEpoch invalidation, and pre-adopt re-check.
 */
internal class EndpointResolver(
    private val dnsClient: EndpointDnsClient,
    private val clockElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val allowEndpointDns: () -> Boolean = { AdaptiveRuntimeFeatures.allowEndpointDns },
) {
    private val cache = ConcurrentHashMap<String, List<ResolvedEndpointCandidate>>()

    @Volatile
    private var lastLinkEpoch: Long = -1L

    fun onNetworkChanged(newLinkEpoch: Long) {
        lastLinkEpoch = newLinkEpoch
        cache.clear()
    }

    fun clear() {
        cache.clear()
    }

    suspend fun resolveCandidates(
        domain: String,
        linkEpoch: Long,
        policy: EndpointDnsPolicy,
        excludedAddresses: Set<String> = emptySet(),
    ): List<ResolvedEndpointCandidate> {
        if (!allowEndpointDns()) return emptyList()
        val normalized = domain.trim().lowercase()
        if (!isAllowedDomainForDirectDns(normalized)) return emptyList()
        if (policy.isIpv6OnlyNetwork && policy.nat64State == Nat64State.UNKNOWN_OR_SYNTHESIZED) {
            // Spec E4: on IPv6-only with indeterminate NAT64, leave BASE.
            return emptyList()
        }

        if (lastLinkEpoch != linkEpoch) {
            onNetworkChanged(linkEpoch)
        }

        val rawAnswers = dnsClient.query(normalized, DNS_TIMEOUT_MS) ?: return emptyList()
        val now = clockElapsedMs()
        val picked = selectDistinctPerFamily(rawAnswers, policy, excludedAddresses, now, linkEpoch)
        cache[cacheKey(normalized, linkEpoch)] = picked
        return picked
    }

    /**
     * Spec E4: before adopting a candidate for primary start, re-resolve and verify that the
     * selected ephemeral address is still valid (<= 30s, same linkEpoch) and still present in
     * the fresh system DNS answer.
     */
    suspend fun verifyBeforeAdopt(
        domain: String,
        candidate: ResolvedEndpointCandidate,
        currentLinkEpoch: Long,
        policy: EndpointDnsPolicy,
    ): Boolean {
        if (!allowEndpointDns()) return false
        val normalized = domain.trim().lowercase()
        if (!isAllowedDomainForDirectDns(normalized)) return false
        val now = clockElapsedMs()
        if (!candidate.isValidAt(now, currentLinkEpoch)) return false
        if (policy.isIpv6OnlyNetwork && policy.nat64State == Nat64State.UNKNOWN_OR_SYNTHESIZED) {
            return false
        }

        val freshAnswers = dnsClient.query(normalized, DNS_TIMEOUT_MS) ?: return false
        val validFresh = filterGlobalAddresses(freshAnswers, policy)
        return validFresh.any { it.second == candidate.address && it.first == candidate.strategy }
    }

    fun getCachedValid(domain: String, currentLinkEpoch: Long): List<ResolvedEndpointCandidate> {
        if (lastLinkEpoch != currentLinkEpoch) {
            onNetworkChanged(currentLinkEpoch)
            return emptyList()
        }
        val now = clockElapsedMs()
        val entries = cache[cacheKey(domain.trim().lowercase(), currentLinkEpoch)].orEmpty()
        return entries.filter { it.isValidAt(now, currentLinkEpoch) }
    }

    private fun selectDistinctPerFamily(
        answers: List<InetAddress>,
        policy: EndpointDnsPolicy,
        excludedAddresses: Set<String>,
        nowElapsedMs: Long,
        linkEpoch: Long,
    ): List<ResolvedEndpointCandidate> {
        val filtered = filterGlobalAddresses(answers, policy)
            .filterNot { (_, ip) -> ip in excludedAddresses }

        val result = mutableListOf<ResolvedEndpointCandidate>()
        val seenFamilies = HashSet<StrategyId>()
        for ((strategy, ip) in filtered) {
            if (seenFamilies.add(strategy)) {
                result.add(
                    ResolvedEndpointCandidate(
                        strategy = strategy,
                        address = ip,
                        resolvedAtElapsedMs = nowElapsedMs,
                        linkEpoch = linkEpoch,
                    ),
                )
            }
            if (seenFamilies.size == 2) break
        }
        return result
    }

    private fun filterGlobalAddresses(
        answers: List<InetAddress>,
        policy: EndpointDnsPolicy,
    ): List<Pair<StrategyId, String>> {
        val allowV6 = policy.ipv6Enabled &&
            policy.hasExternalIpv6Route &&
            policy.nat64State == Nat64State.NONE_OR_VERIFIED
        val out = mutableListOf<Pair<StrategyId, String>>()
        val seen = HashSet<String>()
        for (addr in answers) {
            val host = addr.hostAddress?.trim() ?: continue
            if ('%' in host) continue
            if (addr is Inet6Address && addr.scopeId != 0) continue
            if (host.lowercase().startsWith("::ffff:")) continue
            if (!GlobalAddressPolicy.isGloballyRoutableIp(host)) continue

            val strategy = when (addr) {
                is Inet4Address -> StrategyId.DNS_V4
                is Inet6Address -> if (allowV6) StrategyId.DNS_V6 else continue
                else -> continue
            }
            if (seen.add(host)) {
                out.add(strategy to host)
            }
        }
        return out
    }

    private fun cacheKey(domain: String, linkEpoch: Long): String = "$linkEpoch|$domain"

    companion object {
        const val DNS_TIMEOUT_MS = 1_500L
        const val EPHEMERAL_TTL_MS = 30_000L

        private val forbiddenControlDomains = setOf(
            "www.gstatic.com",
            "cp.cloudflare.com",
        )

        fun isAllowedDomainForDirectDns(domain: String): Boolean {
            val lower = domain.trim().lowercase()
            if (lower in forbiddenControlDomains) return false
            return EndpointProjection.isDomainEntryHost(lower)
        }
    }
}
