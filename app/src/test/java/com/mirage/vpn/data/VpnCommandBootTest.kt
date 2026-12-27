package com.mirage.vpn.data

import org.junit.Assert.*
import org.junit.Test

class VpnCommandBootTest {
    @Test fun rebootOrdersStopAndStartAboveOldIdsButHonorsConcurrentStop() {
        var now = 100_000_000_000L
        var disk: String? = null
        fun stop(gate: VpnCommandGate, boot: Int) =
            gate.recordStop({ disk = it }, { assertEquals(it, VpnIpc.stopId(disk)) }, { disk }, boot)
        val first = stop(VpnCommandGate { now }, 7)
        now = 1_000_000L
        val gate = VpnCommandGate { ++now }
        val second = stop(gate, 8)
        assertTrue(second > first)
        fun start(stamp: VpnStartStamp) = gate.dispatchStart(
            stamp = stamp, readCommand = { disk }, writeCommand = { disk = it },
            deleteCommand = { disk = null }, sendStart = { assertEquals(it, VpnIpc.startId(disk)) }, bootCount = 8,
        )
        val dispatched = start(gate.captureStartStamp()) as VpnStartDispatchResult.Dispatched
        assertTrue(dispatched.commandId > second)
        val pending = gate.captureStartStamp()
        val third = stop(VpnCommandGate { ++now }, 8)
        assertTrue(third > dispatched.commandId)
        assertEquals(VpnStartDispatchResult.Superseded, start(pending))
        assertEquals(third, VpnIpc.stopId(disk))
        assertTrue(start(gate.captureStartStamp()) is VpnStartDispatchResult.Dispatched)
    }

    @Test fun onlyDeadStoppedOrMissingSessionCanExpireAnUnacknowledgedStart() {
        val start = checkNotNull(VpnIpc.parseCommandRecord("start:900000000000:4:100"))
        val stopped = VpnStatusSnapshot()
        val late = 30_000_000_100L
        assertTrue(start.pendingForSubscription(null, null, 4, late - 1))
        assertFalse(start.pendingForSubscription(null, null, 4, late))
        assertFalse(start.pendingForSubscription(stopped, null, 5, 101L))
        assertTrue(start.pendingForSubscription(stopped, 44, 4, late))
        assertTrue(start.pendingForSubscription(stopped.copy(trafficHeld = true), null, 4, late))
        assertTrue(start.pendingForSubscription(stopped.copy(state = VpnConnectionState.STARTING), null, 4, late))
    }
}
