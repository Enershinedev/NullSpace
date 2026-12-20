package com.mirage.vpn.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoamingReloadPolicyTest {

    @Test
    fun stallSuspected_detectsTunOrUidUnidirectionalTraffic() {
        assertTrue(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 5_000L,
                tunRxDelta = 0L,
                uidTxDelta = 0L,
                uidRxDelta = 0L,
            ),
        )
        assertTrue(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 0L,
                tunRxDelta = 128L,
                uidTxDelta = 9_000L,
                uidRxDelta = 0L,
            ),
        )
        assertFalse(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 12_000L,
                tunRxDelta = 256L,
                uidTxDelta = 12_000L,
                uidRxDelta = 256L,
            ),
        )
        assertFalse(
            CoreVpnService.isStallSuspected(
                tunTxDelta = 4_096L,
                tunRxDelta = 0L,
                uidTxDelta = 8_192L,
                uidRxDelta = 0L,
            ),
        )
    }
}
