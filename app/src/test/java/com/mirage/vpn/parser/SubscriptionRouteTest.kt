package com.mirage.vpn.parser

import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.data.VpnConnectionState.*
import com.mirage.vpn.data.VpnStatusSnapshot
import org.junit.Assert.*
import org.junit.Test

class SubscriptionRouteTest {
    private val auth = SocksCredentials(12345, "user", "test")
    private val active = VpnStatusSnapshot(state = RUNNING, servicePid = 7, socksPort = auth.port)

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    @Test fun firstImportWithoutSnapshotCanFetchButInvalidStateStillFails() {
        val file = java.io.File(temp.root, "vpn_state.json")
        fun load() = com.mirage.vpn.data.NullSpaceStorage.readSubscriptionVpnStateFile(file)
        assertEquals("direct", SubscriptionRoute().fetch(load(), null, null, false, { "direct" }, { "proxy" }))
        assertFalse(file.exists())
        file.writeText("{}")
        assertThrows(Exception::class.java) { load() }
        file.delete()
        assertTrue(file.mkdir())
        assertThrows(java.io.IOException::class.java) { load() }
    }

    @Test fun absentSnapshotCannotBypassVpnOrDowngradeOnRetry() {
        for ((pid, creds, pending) in listOf(
            Triple(7, null, false), Triple(null, auth, false), Triple(null, null, true),
        )) {
            val route = SubscriptionRoute()
            assertThrows(IllegalStateException::class.java) {
                route.fetch(null, pid, creds, pending, { fail("direct") }, { fail("proxy") })
            }
            assertThrows(IllegalStateException::class.java) {
                route.fetch(null, null, null, false, { fail("direct retry") }, { fail("proxy") })
            }
        }
    }

    @Test fun directOnlyWhenStoppedAndNoStartPending() {
        val route = SubscriptionRoute()
        assertEquals("direct", route.fetch(VpnStatusSnapshot(), null, null, false, { "direct" }, { "proxy" }))
        for (state in listOf(STARTING, STOPPING, STOPPED)) {
            assertThrows(IllegalStateException::class.java) {
                route.fetch(VpnStatusSnapshot(state = state), null, null, state == STOPPED,
                    { fail("unexpected direct request") }, { fail("stale proxy") })
            }
        }
    }

    @Test fun blockedDeadOrMismatchedSessionDefersWithoutNetwork() {
        for ((snapshot, pid, creds) in listOf(
            Triple(active.copy(socksPort = 0), 7, auth),
            Triple(active.copy(socksPort = 0, trafficHeld = true), 7, null),
            Triple(VpnStatusSnapshot(state = STOPPED, trafficHeld = true), null, null),
            Triple(active, null, auth), Triple(active, 8, auth),
            Triple(active, 7, null), Triple(active, 7, auth.copy(port = 9876)),
            Triple(active, 7, auth.copy(password = "")),
        )) {
            assertThrows(IllegalStateException::class.java) {
                SubscriptionRoute().fetch(snapshot, pid, creds, false,
                    { fail("unexpected direct request") }, { fail("stale proxy") })
            }
        }
    }

    @Test fun socksFailureAndUserAgentRetryCannotFallBackToDirect() {
        val route = SubscriptionRoute()
        var attempts = 0
        assertThrows(java.io.IOException::class.java) {
            route.fetch(active, 7, auth, false, { fail("direct") }) {
                assertSame(auth, it)
                attempts++
                throw java.io.IOException()
            }
        }
        assertEquals(1, attempts)
        assertThrows(IllegalStateException::class.java) {
            route.fetch(VpnStatusSnapshot(), null, null, false, { fail("direct retry") }, { fail("proxy") })
        }
    }

    @Test fun previousProcessesStoppedSnapshotCannotAuthorizeDirectFetchOrRetry() {
        val stopped = VpnStatusSnapshot(state = STOPPED, servicePid = 7)
        val route = SubscriptionRoute()
        for (pid in listOf(8, null)) {
            assertThrows(IllegalStateException::class.java) {
                route.fetch(stopped, pid, null, false, { fail("direct") }, { fail("proxy") })
            }
        }
        assertEquals("proxy", route.fetch(active.copy(servicePid = 8), 8, auth, false, { "direct" }, { "proxy" }))
        assertEquals("direct", SubscriptionRoute().fetch(stopped, 7, null, false, { "direct" }, { "proxy" }))
    }
}
