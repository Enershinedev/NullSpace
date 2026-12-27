package com.mirage.vpn.vpn.adaptive

import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.CandidateKey
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.SplitTunnelMode
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.vpn.PhysicalLink
import com.mirage.vpn.vpn.RecoveryCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptTokenTest {

    @Test
    fun distinctCoordinatorsWithSameRevisionDoNotMatch() {
        var time = 0L
        val first = RecoveryCoordinator { time }
        val second = RecoveryCoordinator { time }
        val link = PhysicalLink("1", "WIFI", validated = true, signature = "wlan0")
        first.update(link)
        second.update(link)
        assertEquals(first.revision, second.revision)

        val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
        val digest = AttemptToken.settingsDigest(settings)
        val key = CandidateKey("abcdef1234567890", StrategyId.BASE, EngineKind.XRAY)
        val token = AttemptToken(
            sessionEpoch = 1L,
            ownerEpoch = 2L,
            opId = 3L,
            registrationEpoch = 4L,
            linkEpoch = 5L,
            coordinatorIdentity = CoordinatorIdentity(first),
            ticketRevision = first.revision,
            bridgeGeneration = 6L,
            settingsDigest = digest,
            sourceFingerprint = "fp_src",
            selectedAtPlan = "p1",
            candidateKey = key,
            requestId = 10L,
        )

        assertTrue(
            token.isCurrent(
                sessionEpoch = 1L,
                ownerEpoch = 2L,
                opId = 3L,
                registrationEpoch = 4L,
                linkEpoch = 5L,
                coordinator = first,
                ticketRevision = first.revision,
                bridgeGeneration = 6L,
                settingsDigest = digest,
                sourceFingerprint = "fp_src",
                selectedAtPlan = "p1",
            ),
        )
        assertFalse(
            token.isCurrent(
                sessionEpoch = 1L,
                ownerEpoch = 2L,
                opId = 3L,
                registrationEpoch = 4L,
                linkEpoch = 5L,
                coordinator = second,
                ticketRevision = second.revision,
                bridgeGeneration = 6L,
                settingsDigest = digest,
                sourceFingerprint = "fp_src",
                selectedAtPlan = "p1",
            ),
        )
        assertNotEquals(CoordinatorIdentity(first), CoordinatorIdentity(second))
        assertEquals(CoordinatorIdentity(first), CoordinatorIdentity(first))
    }

    @Test
    fun anyEpochOrFieldChangeInvalidatesTokenAndToStringOmitsSecrets() {
        val coord = RecoveryCoordinator { 0L }
        val digest = AttemptToken.settingsDigest(AppSettings(dnsServer = "9.9.9.9"))
        val token = AttemptToken(
            sessionEpoch = 1L,
            ownerEpoch = 2L,
            opId = 3L,
            registrationEpoch = 4L,
            linkEpoch = 5L,
            coordinatorIdentity = CoordinatorIdentity(coord),
            ticketRevision = 1L,
            bridgeGeneration = 7L,
            settingsDigest = digest,
            sourceFingerprint = "secret_fp_value_0123456789",
            selectedAtPlan = "p1",
            candidateKey = CandidateKey("cand_fp_0123456789abcdef", StrategyId.BASE, EngineKind.XRAY),
            requestId = 99L,
        )

        fun check(
            session: Long = 1L,
            owner: Long = 2L,
            op: Long = 3L,
            reg: Long = 4L,
            link: Long = 5L,
            rev: Long = 1L,
            bridge: Long = 7L,
            dig: String = digest,
            srcFp: String = "secret_fp_value_0123456789",
            selected: String? = "p1",
        ) = token.isCurrent(session, owner, op, reg, link, coord, rev, bridge, dig, srcFp, selected)

        assertTrue(check())
        assertFalse(check(session = 2L))
        assertFalse(check(owner = 3L))
        assertFalse(check(op = 4L))
        assertFalse(check(reg = 5L))
        assertFalse(check(link = 6L))
        assertFalse(check(rev = 2L))
        assertFalse(check(bridge = 8L))
        assertFalse(check(dig = "other"))
        assertFalse(check(srcFp = "other"))
        assertFalse(check(selected = "p2"))

        val printed = token.toString()
        assertFalse(printed.contains("secret_fp_value"))
        assertFalse(printed.contains("9.9.9.9"))
    }

    @Test
    fun settingsDigestReflectsPolicyChangesAndIsOrderIndependentForAppSets() {
        val base = AppSettings(
            splitTunnelEnabled = false,
            excludedApps = linkedSetOf("com.a", "com.b"),
            allowedApps = linkedSetOf("com.x", "com.y"),
        )
        val reordered = base.copy(
            excludedApps = linkedSetOf("com.b", "com.a"),
            allowedApps = linkedSetOf("com.y", "com.x"),
        )
        assertEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(reordered))
        // While OFF, changing dormant mode/lists or toggling to empty EXCLUDE does not change digest.
        assertEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(splitTunnelMode = SplitTunnelMode.INCLUDE)))
        assertEquals(
            AttemptToken.settingsDigest(base),
            AttemptToken.settingsDigest(base.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE, excludedApps = emptySet())),
        )
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(adaptiveRecovery = true)))
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(adaptiveResetGeneration = 1L)))
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(hy2ViaXray = false)))
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(mtu = 1400)))
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(ipv6Enabled = true)))
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(base.copy(bypassLan = false)))
        val enabledExclude = base.copy(splitTunnelEnabled = true, splitTunnelMode = SplitTunnelMode.EXCLUDE)
        assertNotEquals(AttemptToken.settingsDigest(base), AttemptToken.settingsDigest(enabledExclude))
        assertEquals(
            AttemptToken.settingsDigest(enabledExclude),
            AttemptToken.settingsDigest(enabledExclude.copy(excludedApps = linkedSetOf("com.b", "com.a"), allowedApps = setOf("com.other"))),
        )
        assertNotEquals(AttemptToken.settingsDigest(enabledExclude), AttemptToken.settingsDigest(enabledExclude.copy(splitTunnelMode = SplitTunnelMode.INCLUDE)))
        assertNotEquals(AttemptToken.settingsDigest(base, 1), AttemptToken.settingsDigest(base, 2))
    }
}
