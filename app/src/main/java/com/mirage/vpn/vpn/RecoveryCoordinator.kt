package com.mirage.vpn.vpn

import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.PingNetworkType
import kotlinx.coroutines.CancellationException
import kotlin.random.Random

internal data class PhysicalLink(
    val id: String? = null,
    val transport: String = "NONE",
    val validated: Boolean = false,
    val signature: String? = null,
    val captivePortal: Boolean = false,
) {
    val ready get() = id != null && validated && !captivePortal
    val pingNetworkType get() = PingNetworkType.entries.firstOrNull { ready && it.name == transport }
}

internal data class PhysicalLinkCandidate(
    val id: String,
    val usable: Boolean,
    val validated: Boolean,
    val captivePortal: Boolean,
    val blocked: Boolean,
    val transport: String,
    val signature: String? = null,
)

internal object PhysicalLinkSelector {
    private fun transportRank(transport: String): Int = when (transport) {
        "ETHERNET" -> 4
        "WIFI" -> 3
        "CELLULAR" -> 2
        else -> 1
    }

    fun select(
        candidates: Collection<PhysicalLinkCandidate>,
        preferredActiveId: String? = null,
    ): Pair<PhysicalLinkCandidate?, PhysicalLink> {
        val picked = candidates.asSequence()
            .filter { !it.blocked }
            .maxWithOrNull(
                compareBy<PhysicalLinkCandidate>(
                    { it.usable && it.validated && !it.captivePortal },
                    { it.usable && !it.captivePortal },
                    { it.usable },
                    { preferredActiveId != null && it.id == preferredActiveId },
                    { transportRank(it.transport) },
                ),
            )
        if (picked == null) return null to PhysicalLink()
        val link = PhysicalLink(
            id = picked.id.takeIf { picked.usable },
            transport = if (picked.usable) picked.transport else "NONE",
            validated = picked.usable && picked.validated && !picked.captivePortal,
            signature = picked.signature,
            captivePortal = picked.captivePortal,
        )
        return picked to link
    }
}

internal enum class Fault { TUN, HEV, XRAY, HY2, SOCKS, ROAMING, STALL }
internal enum class Repair { KEEP, WAIT, BRIDGE, ENGINE, PROFILE, HOLD }

/** One observation stream per callback registration. Mutations are serialized by networkLock.
 * Command ownership and native resource ownership remain in TunnelCommands and stateMutex. */
internal class RecoveryCoordinator(private val now: () -> Long) {
    @Volatile var link = PhysicalLink()
        private set
    var revision = 0L
        private set
    private var attached = false
    private var firstChange: Long? = null
    private var due = 0L
    private var retryAt = 0L
    private var readySince = 0L
    private var merged = 0
    private var skipped = 0
    private var pendingLocal = false
    private var roaming = false

    fun update(next: PhysicalLink): Boolean {
        val old = link
        link = next
        // The first LinkProperties fills in a baseline after onAvailable.
        val changed = old.id != next.id || old.transport != next.transport ||
            old.validated != next.validated || old.captivePortal != next.captivePortal ||
            (!old.signature.isNullOrBlank() && !next.signature.isNullOrBlank() && old.signature != next.signature)
        if (!changed) {
            if (firstChange != null) merged++
            return false
        }
        revision++
        retryAt = 0L
        val time = now()
        if (firstChange == null) firstChange = time else merged++
        roaming = roaming || attached
        attached = attached || next.ready
        // A long outage must not consume the settle window for a newly available link.
        if (!next.ready) {
            if (old.ready || due == 0L) due = time + 1_000
        } else if (!roaming) {
            readySince = time
            due = time + 1_500
        } else {
            if (!old.ready || due == 0L) readySince = time
            due = minOf(time + 350, readySince + 1_000)
        }
        return true
    }

    fun localSignal(): Boolean {
        if (pendingLocal) {
            skipped++
            return false
        }
        pendingLocal = true
        return true
    }

    data class Ticket(val revision: Long, val ready: Boolean, val roaming: Boolean, val local: Boolean, val present: Boolean)

    fun delayMs(): Long = when {
        pendingLocal -> 0
        link.id == null && due == 0L -> Long.MAX_VALUE
        else -> (maxOf(due, retryAt) - now()).coerceAtLeast(0)
    }

    // A settings broadcast, Doze exit or passive stall can wake the consumer
    // during the first failed round. It is not a second observation in time.
    fun scheduleConfirmation(ticket: Ticket, roundFinishedMs: Long? = null): Long {
        if (!valid(ticket)) return 0L
        retryAt = (roundFinishedMs ?: now()) + 3_000L
        return delayMs()
    }

    /** Non-mutating snapshot for auxiliary probes; preserves pendingLocal, due, and retryAt. */
    fun peek(): Ticket = Ticket(revision, link.ready, roaming, pendingLocal, link.id != null)

    fun take(): Ticket {
        val ticket = Ticket(revision, link.ready, roaming, pendingLocal, link.id != null)
        if (link.ready && !roaming && !pendingLocal) {
            firstChange = null
            merged = 0
        }
        if (!pendingLocal) {
            due = 0
            retryAt = 0
        }
        pendingLocal = false
        return ticket
    }

    fun valid(ticket: Ticket) = ticket.revision == revision && !pendingLocal

    fun finish(ticket: Ticket, prevented: Boolean): Map<String, Any>? {
        if (ticket.revision != revision) return null
        if (prevented) skipped++
        val elapsed = firstChange?.let { now() - it }
        val stats = mapOf("merged" to merged, "prevented" to skipped, "elapsedMs" to (elapsed ?: 0))
        firstChange = null
        roaming = false
        merged = 0
        skipped = 0
        return stats
    }

    companion object {
        /** A failed getXrayState query says nothing about the TUN descriptor.
         * Check the authenticated listener independently before admitting a repair. */
        fun inspectLocal(
            tun: Boolean, nativeHy2: Boolean, hev: Boolean, checkSocks: Boolean,
            running: () -> Boolean, socksReady: (authenticate: Boolean) -> Boolean,
        ): Fault? {
            if (!tun) return Fault.TUN
            val engine = try {
                running()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val socks = engine != false && socksReady(checkSocks || engine == null)
            return diagnose(tun, engine != false, nativeHy2, hev, socks)
        }

        fun diagnose(tun: Boolean, engine: Boolean, nativeHy2: Boolean, hev: Boolean, socks: Boolean): Fault? =
            when {
                !tun -> Fault.TUN
                !engine -> if (nativeHy2) Fault.HY2 else Fault.XRAY
                !socks -> Fault.SOCKS
                !hev -> Fault.HEV
                else -> null
            }

        fun action(fault: Fault?, ready: Boolean, reusable: Boolean): Repair = when {
            !ready -> Repair.WAIT
            fault == null -> Repair.KEEP
            fault == Fault.TUN || !reusable -> Repair.PROFILE
            fault == Fault.HEV -> Repair.BRIDGE
            else -> Repair.ENGINE
        }

        fun transportFault(ticket: Ticket, verdict: ProbeVerdict, stall: Boolean, confirmed: Boolean): Fault? =
            when {
                !ticket.ready || verdict != ProbeVerdict.TRANSPORT || !confirmed -> null
                ticket.roaming -> Fault.ROAMING
                stall -> Fault.STALL
                else -> null
            }
    }
}

/** Captured after a confirmed path failure. Checked under networkLock at admission. */
internal class FailoverDecision(
    private val coordinator: RecoveryCoordinator,
    private val ticket: RecoveryCoordinator.Ticket,
    val profileId: String,
    val tried: Set<String>,
) {
    val networkType = coordinator.link.pingNetworkType

    fun commitIfCurrent(
        commands: TunnelCommands,
        expected: Long,
        recovery: RecoveryCoordinator,
        runningProfile: String?,
        outage: Outage,
        apply: () -> Unit,
    ): Boolean {
        if (coordinator !== recovery || !ticket.ready || !recovery.link.ready || !recovery.valid(ticket)) return false
        var applied = false
        commands.commit(expected) {
            if (commands.hasPendingStart()) return@commit
            if (runningProfile != profileId || outage.tried != tried || !outage.canTryAlternative()) return@commit
            apply()
            applied = true
        }
        return applied
    }
}

/** Serialized by TunnelCommands. Survives callback replacement, internal starts and network churn. */
internal class RecoveryBudget(
    private val now: () -> Long,
    private val jitter: () -> Long = { Random.nextLong(501) },
    private val maxHeldAttempts: Int = 1,
) {
    private var nextRepair = 0L
    private var nextFull = 0L
    private var nextStall = 0L
    private var attempts = 0
    private var fullAttempts = 0
    private var repairedRoaming = false
    private var heldAttempts = 0
    private var heldNetworkId: String? = null

    fun claimHeld(): Boolean {
        if (heldAttempts >= maxHeldAttempts) return false
        heldAttempts++
        return true
    }

    fun canClaimHeld(networkId: String?): Boolean {
        if (networkId != null && heldNetworkId != null && heldNetworkId != networkId) {
            return maxHeldAttempts > 0
        }
        return heldAttempts < maxHeldAttempts
    }

    fun claimHeld(networkId: String?): Boolean {
        if (networkId != null && heldNetworkId != null && heldNetworkId != networkId) {
            heldAttempts = 0
            heldNetworkId = networkId
        } else if (networkId != null && heldNetworkId == null) {
            heldNetworkId = networkId
        }
        if (heldAttempts >= maxHeldAttempts) return false
        heldAttempts++
        return true
    }

    fun claim(fault: Fault, repair: Repair, outage: Outage): Boolean {
        val time = now()
        if (attempts >= 2 || time < nextRepair) return false
        if (fault == Fault.ROAMING && repairedRoaming) return false
        // Check the full restart window before consuming a per-incident repair.
        if (repair == Repair.PROFILE && !canRestart(time)) return false
        if (fault == Fault.STALL && (time < nextStall || !outage.claimStallRepair())) return false
        if (fault != Fault.STALL && fault != Fault.ROAMING && !outage.claimLocalRepair()) return false
        if (repair == Repair.PROFILE) recordRestart(time)
        attempts++
        if (fault == Fault.ROAMING) repairedRoaming = true
        nextRepair = time + (5_000L shl (attempts - 1)) + jitter()
        if (fault == Fault.STALL) nextStall = time + 25_000
        return true
    }

    private fun canRestart(time: Long) = fullAttempts < 2 && time >= nextFull

    private fun recordRestart(time: Long) {
        fullAttempts++
        nextFull = time + 15_000
    }

    fun claimFull(): Boolean {
        val time = now()
        if (!canRestart(time)) return false
        recordRestart(time)
        return true
    }

    fun verified() {
        attempts = 0
        fullAttempts = 0
        repairedRoaming = false
        heldAttempts = 0
        heldNetworkId = null
    }
}
