package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AdaptiveReason
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveLinkTrackerTest {
    private var now = 10_000L
    private val state = AdaptiveLinkState { now }

    private fun caps(
        transport: AdaptiveTransport = AdaptiveTransport.CELLULAR,
        validated: Boolean = false,
        portal: Boolean = false,
        vpn: Boolean = false,
        notVpn: Boolean = !vpn,
        internet: Boolean = true,
        notSuspended: Boolean = true,
    ) = AdaptiveCapabilitiesSnapshot(
        hasInternet = internet,
        notVpn = notVpn,
        notSuspended = notSuspended,
        hasVpnTransport = vpn,
        validated = validated,
        captivePortal = portal,
        notMetered = transport == AdaptiveTransport.WIFI,
        transport = transport,
    )

    private fun props(
        iface: String = "rmnet0",
        addresses: Set<String> = setOf("198.51.100.2"),
        dns: Set<String> = setOf("1.1.1.1", "8.8.8.8"),
        privateDns: Boolean = false,
        mtu: Int = 1500,
    ) = AdaptiveLinkPropertiesSnapshot(
        interfaceName = iface,
        addresses = addresses,
        dnsServers = dns,
        privateDnsActive = privateDns,
        privateDnsServerName = if (privateDns) "dns.example" else null,
        hasDefaultIpv4Route = true,
        hasDefaultIpv6Route = false,
        mtu = mtu,
    )

    private fun ticket(ready: Boolean = false, present: Boolean = true) =
        RecoveryCoordinator.Ticket(revision = 1L, ready = ready, roaming = false, local = false, present = present)

    @Test
    fun unvalidatedCellularAllowsProbeOnlyAfterLinkPropertiesWhilePhysicalLinkRemainsUnready() {
        val physical = PhysicalLink(id = "101", transport = "CELLULAR", validated = false, signature = "rmnet0|198.51.100.2")
        assertFalse(physical.ready)
        assertNull(physical.pingNetworkType)

        assertTrue(state.onAvailable(101L))
        assertTrue(state.onCapabilitiesChanged(101L, caps(AdaptiveTransport.CELLULAR, validated = false)))

        val missingLp = AdaptiveLinkState.evaluateEligibility(
            tracked = state.snapshot(),
            liveActiveHandle = 101L,
            liveCapabilities = caps(AdaptiveTransport.CELLULAR, validated = false),
            physicalNetworkHandle = 101L,
            physicalTicket = ticket(ready = false, present = true),
        )
        assertEquals(AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN), missingLp)

        assertTrue(state.onLinkPropertiesChanged(101L, props()))
        val snap = state.snapshot()
        assertEquals(PingNetworkType.CELLULAR, snap.actualPingNetworkType)
        assertTrue(snap.isWeakNetworkHint)
        assertEquals(now + AdaptiveLinkSnapshot.MIN_STABLE_MS, snap.stableAtElapsedMs)

        val eligible = AdaptiveLinkState.evaluateEligibility(
            tracked = snap,
            liveActiveHandle = 101L,
            liveCapabilities = caps(AdaptiveTransport.CELLULAR, validated = false),
            physicalNetworkHandle = 101L,
            physicalTicket = ticket(ready = false, present = true),
        )
        assertEquals(
            AdaptiveLinkEligibility.Eligible(
                validated = false,
                reason = AdaptiveReason.UNVALIDATED,
                networkHandle = 101L,
                pingNetworkType = PingNetworkType.CELLULAR,
                weakNetworkHint = true,
            ),
            eligible,
        )
    }

    @Test
    fun portalVpnDefaultAndUidBlockDenyEligibility() {
        state.onAvailable(200L)
        state.onLinkPropertiesChanged(200L, props(iface = "wlan0"))
        val portalCaps = caps(AdaptiveTransport.WIFI, validated = false, portal = true)
        state.onCapabilitiesChanged(200L, portalCaps)
        assertEquals(
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.PORTAL),
            AdaptiveLinkState.evaluateEligibility(state.snapshot(), 200L, portalCaps, 200L, ticket()),
        )

        val vpnCaps = caps(AdaptiveTransport.WIFI, validated = true, vpn = true)
        state.onCapabilitiesChanged(200L, vpnCaps)
        assertEquals(
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN),
            AdaptiveLinkState.evaluateEligibility(state.snapshot(), 200L, vpnCaps, 200L, ticket(ready = true)),
        )

        val normalCaps = caps(AdaptiveTransport.WIFI, validated = true)
        state.onCapabilitiesChanged(200L, normalCaps)
        assertTrue(state.onBlockedStatusChanged(200L, true))
        assertEquals(
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.NO_LINK),
            AdaptiveLinkState.evaluateEligibility(state.snapshot(), 200L, normalCaps, 200L, ticket(ready = true)),
        )
    }

    @Test
    fun dnsChangeIncrementsEpochWhileReorderedSetsAndDuplicatesDoNot() {
        state.onAvailable(300L)
        state.onLinkPropertiesChanged(300L, props(addresses = linkedSetOf("198.51.100.2", "198.51.100.3"), dns = linkedSetOf("1.1.1.1", "8.8.8.8")))
        state.onCapabilitiesChanged(300L, caps(AdaptiveTransport.WIFI, validated = true))
        val epochBefore = state.snapshot().linkEpoch

        // Reordered sets and identical capabilities must not bump linkEpoch.
        assertFalse(state.onLinkPropertiesChanged(300L, props(addresses = linkedSetOf("198.51.100.3", "198.51.100.2"), dns = linkedSetOf("8.8.8.8", "1.1.1.1"))))
        assertFalse(state.onCapabilitiesChanged(300L, caps(AdaptiveTransport.WIFI, validated = true)))
        assertEquals(epochBefore, state.snapshot().linkEpoch)

        // DNS change without address change MUST bump linkEpoch.
        now += 500L
        assertTrue(state.onLinkPropertiesChanged(300L, props(addresses = linkedSetOf("198.51.100.2", "198.51.100.3"), dns = linkedSetOf("9.9.9.9"))))
        assertEquals(epochBefore + 1, state.snapshot().linkEpoch)
        assertEquals(now + 1_000L, state.snapshot().stableAtElapsedMs)
    }

    @Test
    fun wifiToLteSwitchIgnoresStaleOnLostAndStaleCallbacksAndTracksValidationFlap() {
        val wifiHandle = 10L
        val lteHandle = 20L
        state.onAvailable(wifiHandle)
        state.onCapabilitiesChanged(wifiHandle, caps(AdaptiveTransport.WIFI, validated = true))
        state.onLinkPropertiesChanged(wifiHandle, props(iface = "wlan0"))
        val wifiEpoch = state.snapshot().linkEpoch

        now += 2_000L
        assertTrue(state.onAvailable(lteHandle))
        assertTrue(state.snapshot().linkEpoch > wifiEpoch)
        assertNull(state.snapshot().capabilities)
        assertNull(state.snapshot().linkProperties)

        // Stale callbacks for old Wi-Fi network must be ignored.
        val epochAfterLteAvailable = state.snapshot().linkEpoch
        assertFalse(state.onLost(wifiHandle))
        assertFalse(state.onCapabilitiesChanged(wifiHandle, caps(AdaptiveTransport.WIFI, validated = false)))
        assertFalse(state.onLinkPropertiesChanged(wifiHandle, props(iface = "wlan0")))
        assertEquals(epochAfterLteAvailable, state.snapshot().linkEpoch)
        assertEquals(lteHandle, state.snapshot().networkHandle)

        // LinkProperties before Capabilities (reverse order) works too.
        assertTrue(state.onLinkPropertiesChanged(lteHandle, props(iface = "rmnet0")))
        assertTrue(state.onCapabilitiesChanged(lteHandle, caps(AdaptiveTransport.CELLULAR, validated = false)))
        val unvalidatedEpoch = state.snapshot().linkEpoch

        // Validation flap increments linkEpoch each time.
        now += 1_500L
        assertTrue(state.onCapabilitiesChanged(lteHandle, caps(AdaptiveTransport.CELLULAR, validated = true)))
        assertEquals(unvalidatedEpoch + 1, state.snapshot().linkEpoch)
        now += 500L
        assertTrue(state.onCapabilitiesChanged(lteHandle, caps(AdaptiveTransport.CELLULAR, validated = false)))
        assertEquals(unvalidatedEpoch + 2, state.snapshot().linkEpoch)

        // Mismatch between physical network handle and UID network handle -> ROUTE_UNKNOWN.
        assertEquals(
            AdaptiveLinkEligibility.Ineligible(AdaptiveReason.ROUTE_UNKNOWN),
            AdaptiveLinkState.evaluateEligibility(
                tracked = state.snapshot(),
                liveActiveHandle = lteHandle,
                liveCapabilities = caps(AdaptiveTransport.CELLULAR, validated = false),
                physicalNetworkHandle = wifiHandle,
                physicalTicket = ticket(ready = false, present = true),
            ),
        )
    }

    @Test
    fun ownVpnDefaultRequiresCompleteUnblockedPhysicalObservationAndMatchingLiveUid() {
        val wifi = caps(AdaptiveTransport.WIFI, validated = true)
        val tun = caps(AdaptiveTransport.WIFI, validated = true, vpn = true)
        val physical = PhysicalRouteObservation(101, wifi, props("wlan0"), blocked = false)
        fun eligible(live: Long = 101, liveCaps: AdaptiveCapabilitiesSnapshot = wifi,
                     observed: Long = 101, present: Boolean = true) =
            AdaptiveLinkState.evaluateEligibility(state.snapshot(), live, liveCaps, observed, ticket(true, present))
        state.onPhysicalRoute(physical)
        state.onAvailable(202)
        state.onCapabilitiesChanged(202, tun)
        state.onLinkPropertiesChanged(202, props("tun0"))
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        state.onCapabilitiesChanged(202, tun.copy(ownVpn = true))
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        state.onBlockedStatusChanged(202, false)
        val epoch = state.snapshot().linkEpoch
        assertEquals(101L, (eligible() as AdaptiveLinkEligibility.Eligible).networkHandle)
        assertFalse(state.onPhysicalRoute(physical))
        assertTrue(eligible(live = 303) is AdaptiveLinkEligibility.Ineligible)
        assertTrue(eligible(observed = 303) is AdaptiveLinkEligibility.Ineligible)
        assertTrue(eligible(liveCaps = tun) is AdaptiveLinkEligibility.Ineligible)
        assertTrue(eligible(present = false) is AdaptiveLinkEligibility.Ineligible)
        assertTrue(state.onPhysicalRoute(physical.copy(blocked = true)))
        assertTrue(state.snapshot().linkEpoch > epoch)
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        state.onPhysicalRoute(physical.copy(capabilities = wifi.copy(captivePortal = true)))
        assertEquals(AdaptiveLinkEligibility.Ineligible(AdaptiveReason.PORTAL), eligible())
        state.onPhysicalRoute(physical)
        state.onBlockedStatusChanged(202, true)
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        state.onBlockedStatusChanged(202, false)
        state.onCapabilitiesChanged(202, tun)
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        state.onCapabilitiesChanged(202, tun.copy(ownVpn = true))
        state.onPhysicalRoute(null)
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        val mobile = caps(AdaptiveTransport.CELLULAR, true)
        state.onPhysicalRoute(PhysicalRouteObservation(303, mobile, props(), false))
        assertTrue(eligible() is AdaptiveLinkEligibility.Ineligible)
        assertTrue(eligible(303, mobile, 303) is AdaptiveLinkEligibility.Eligible)
        state.onLost(202)
        assertTrue(eligible(303, mobile, 303) is AdaptiveLinkEligibility.Ineligible)
    }

    @Test
    fun registrationReplacementIncrementsRegistrationEpochAndClearsState() {
        state.onAvailable(55L)
        state.onCapabilitiesChanged(55L, caps(AdaptiveTransport.WIFI, validated = true))
        state.onLinkPropertiesChanged(55L, props(iface = "wlan0"))
        val before = state.snapshot()

        val after = state.onRegistrationReplaced()
        assertEquals(before.registrationEpoch + 1, after.registrationEpoch)
        assertTrue(after.linkEpoch > before.linkEpoch)
        assertNull(after.networkHandle)
        assertNull(after.capabilities)
        assertNull(after.linkProperties)
    }
}
