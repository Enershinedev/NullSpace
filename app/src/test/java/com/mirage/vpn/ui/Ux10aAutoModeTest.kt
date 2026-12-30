package com.mirage.vpn.ui

import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnStatusSnapshot
import com.mirage.vpn.vpn.SelectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Ux10aAutoModeTest {

    @Test
    fun shortTitleRu_coversAllSelectionReasons() {
        assertEquals(
            "Самый быстрый по свежей проверке",
            SelectionReason.LOWEST_PING_NO_HISTORY.shortTitleRu(),
        )
        assertEquals(
            "Выбран за стабильность по истории",
            SelectionReason.STABILITY_OVER_PING.shortTitleRu(),
        )
        assertEquals(
            "Быстрый и стабильный по истории",
            SelectionReason.FASTEST_STABLE.shortTitleRu(),
        )
        assertEquals(
            "Единственный доступный сервер",
            SelectionReason.ONLY_ELIGIBLE.shortTitleRu(),
        )
        assertEquals(
            "Избранный среди равных",
            SelectionReason.FAVORITE_TIEBREAK.shortTitleRu(),
        )
    }

    @Test
    fun visibleReason_respectsHistoryEnabledFlag() {
        SelectionReason.entries.forEach { reason ->
            val details = AutoSelectionDetails(
                profileId = "p1",
                reason = reason,
                hasSufficientHistory = true,
                checkedCount = 3,
                totalCount = 5,
                partialSearch = true,
            )
            assertEquals(reason, details.visibleReason(historyEnabled = true))
            val expectedWithoutHistory = when (reason) {
                SelectionReason.STABILITY_OVER_PING,
                SelectionReason.FASTEST_STABLE,
                -> null
                else -> reason
            }
            assertEquals(expectedWithoutHistory, details.visibleReason(historyEnabled = false))
        }
    }

    @Test
    fun updateAutoSelectionDetails_bindsOperationIdOnMatchingRunning() {
        val pending = AutoSelectionDetails(
            profileId = "p1",
            reason = SelectionReason.LOWEST_PING_NO_HISTORY,
            hasSufficientHistory = false,
            checkedCount = 2,
            totalCount = 4,
            partialSearch = false,
            operationId = null,
        )
        val running = VpnStatusSnapshot(
            state = VpnConnectionState.RUNNING,
            profileId = "p1",
            operationId = 42L,
        )
        val bound = updateAutoSelectionDetailsForSnapshot(pending, running)
        assertEquals(pending.copy(operationId = 42L), bound)
    }

    @Test
    fun updateAutoSelectionDetails_clearsOnOperationChangeOrDifferentProfileOrStopAfterSession() {
        val bound = AutoSelectionDetails(
            profileId = "p1",
            reason = SelectionReason.FASTEST_STABLE,
            hasSufficientHistory = true,
            checkedCount = 3,
            totalCount = 3,
            partialSearch = false,
            operationId = 10L,
        )

        // Different operationId in RUNNING clears details.
        assertNull(
            updateAutoSelectionDetailsForSnapshot(
                bound,
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "p1", operationId = 11L),
            ),
        )

        // Different profileId in RUNNING clears details (both bound and unbound).
        assertNull(
            updateAutoSelectionDetailsForSnapshot(
                bound,
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "p2", operationId = 10L),
            ),
        )
        assertNull(
            updateAutoSelectionDetailsForSnapshot(
                bound.copy(operationId = null),
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "p2", operationId = 10L),
            ),
        )

        // STOPPED after active session clears details.
        assertNull(
            updateAutoSelectionDetailsForSnapshot(
                bound,
                VpnStatusSnapshot(state = VpnConnectionState.STOPPED, profileId = "p1", operationId = 10L),
            ),
        )

        // STOPPED before session started preserves pending details.
        val pending = bound.copy(operationId = null)
        assertEquals(
            pending,
            updateAutoSelectionDetailsForSnapshot(
                pending,
                VpnStatusSnapshot(state = VpnConnectionState.STOPPED, profileId = null, operationId = 0L),
            ),
        )

        // Null remains null.
        assertNull(
            updateAutoSelectionDetailsForSnapshot(
                null,
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "p1", operationId = 10L),
            ),
        )
    }

    @Test
    fun updateAutoSelectionDetails_doesNotBindWhenOperationZeroOrProfileBlank() {
        val pending = AutoSelectionDetails(
            profileId = "p1",
            reason = SelectionReason.ONLY_ELIGIBLE,
            hasSufficientHistory = false,
            checkedCount = 1,
            totalCount = 1,
            partialSearch = false,
            operationId = null,
        )
        assertEquals(
            pending,
            updateAutoSelectionDetailsForSnapshot(
                pending,
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "p1", operationId = 0L),
            ),
        )
        assertEquals(
            pending,
            updateAutoSelectionDetailsForSnapshot(
                pending,
                VpnStatusSnapshot(state = VpnConnectionState.RUNNING, profileId = "", operationId = 5L),
            ),
        )
    }
}
