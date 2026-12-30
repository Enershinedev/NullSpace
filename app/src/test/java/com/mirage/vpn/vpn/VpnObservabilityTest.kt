package com.mirage.vpn.vpn

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.core.ProbeVerdict
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.ConnectionHealth
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntime
import com.mirage.vpn.vpn.adaptive.AdaptiveSession
import com.mirage.vpn.vpn.adaptive.CoordinatorIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnObservabilityTest {
    private fun vlessProfile(id: String, host: String) = SubscriptionParser.parse(
        "vless://11111111-1111-1111-1111-111111111111@$host:443" +
            "?encryption=none&security=tls&type=tcp&sni=$host#$id",
    ).single().copy(id = id, subscriptionId = "g1")

    @Test
    fun collectorTracksAllEventKindsCountersSnapshotAndClear() {
        val collector = VpnObservabilityCollector()
        val kinds = VpnEventKind.entries
        assertEquals(6, kinds.size)
        kinds.forEachIndexed { index, kind ->
            assertTrue(
                collector.recordEvent(
                    VpnObservabilityEvent(
                        kind = kind,
                        reason = "EVENT_${kind.name}",
                        operationId = 10L,
                        revision = index.toLong(),
                        roundId = index.toLong() + 1L,
                        durationMs = 25L,
                        dedupKey = "kind:${kind.name}:$index",
                        atElapsedMs = 100L + index,
                    ),
                ),
            )
            assertEquals(1L, collector.count(kind))
        }

        val metrics = VpnMetricCounter.entries
        assertEquals(
            setOf(
                VpnMetricCounter.HTTPS_PROBES,
                VpnMetricCounter.HEV_POLLS,
                VpnMetricCounter.IPC_DISPATCHES,
                VpnMetricCounter.NOTIFICATION_PUBLISHES,
                VpnMetricCounter.DISK_WRITES,
                VpnMetricCounter.RESERVE_PROBES,
            ),
            metrics.toSet(),
        )
        metrics.forEachIndexed { index, metric ->
            assertTrue(collector.recordCounter(metric, delta = index.toLong() + 1L, dedupKey = "ctr:${metric.name}"))
            assertEquals(index.toLong() + 1L, collector.counter(metric))
        }

        val snapshot = collector.snapshot()
        assertEquals(6, snapshot.events.size)
        assertEquals(6, snapshot.eventsByKind.size)
        assertEquals(6, snapshot.counters.size)
        assertEquals(6L, snapshot.counters[VpnMetricCounter.RESERVE_PROBES])

        // Mutating collector after snapshot must not affect captured snapshot.
        collector.clear()
        assertEquals(0, collector.events().size)
        kinds.forEach { assertEquals(0L, collector.count(it)) }
        metrics.forEach { assertEquals(0L, collector.counter(it)) }
        assertEquals(6, snapshot.events.size)
        assertEquals(1L, snapshot.eventsByKind[VpnEventKind.MAIN_PATH_VERIFIED])
        assertEquals(1L, snapshot.counters[VpnMetricCounter.HTTPS_PROBES])
    }

    @Test
    fun dedupPreventsDoublingRejectsNonPositiveDeltaAndEvictsFifo() {
        val collector = VpnObservabilityCollector(maxDedupEntries = 2)

        val e1 = VpnObservabilityEvent(VpnEventKind.OBSERVATION, "HEALTHY", 1L, 1L, 1L, dedupKey = "ev:1")
        val e2 = VpnObservabilityEvent(VpnEventKind.OBSERVATION, "HEALTHY", 1L, 1L, 2L, dedupKey = "ev:2")
        val e3 = VpnObservabilityEvent(VpnEventKind.OBSERVATION, "HEALTHY", 1L, 1L, 3L, dedupKey = "ev:3")

        assertTrue(collector.recordEvent(e1))
        assertFalse(collector.recordEvent(e1))
        assertEquals(1, collector.events().size)
        assertEquals(1L, collector.count(VpnEventKind.OBSERVATION))

        assertTrue(collector.recordEvent(e2))
        assertTrue(collector.recordEvent(e3)) // evicts ev:1
        assertFalse(collector.recordEvent(e2))
        assertFalse(collector.recordEvent(e3))
        assertTrue(collector.recordEvent(e1)) // ev:1 was evicted
        assertEquals(4, collector.events().size)
        assertEquals(4L, collector.count(VpnEventKind.OBSERVATION))

        assertFalse(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 0L, dedupKey = "c:0"))
        assertFalse(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = -3L, dedupKey = "c:neg"))
        assertEquals(0L, collector.counter(VpnMetricCounter.HTTPS_PROBES))

        assertTrue(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 2L, dedupKey = "c:1"))
        assertFalse(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 5L, dedupKey = "c:1"))
        assertEquals(2L, collector.counter(VpnMetricCounter.HTTPS_PROBES))

        assertTrue(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 1L, dedupKey = "c:2"))
        assertTrue(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 1L, dedupKey = "c:3")) // evicts c:1
        assertFalse(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 1L, dedupKey = "c:2"))
        assertTrue(collector.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 1L, dedupKey = "c:1"))
        assertEquals(5L, collector.counter(VpnMetricCounter.HTTPS_PROBES))
    }

    @Test
    fun monitorRoundAdmissionRecordsValidAndDeduplicatesWithoutEmittingOnRejectedStaleOrCancelled() = runBlocking {
        // 1. Healthy valid round -> OBSERVATION + MAIN_PATH_VERIFIED
        run {
            var now = 1_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(PhysicalLink("wifi", "WIFI", validated = true, signature = "s1"))
            val commands = TunnelCommands(this)
            val ready = CompletableDeferred<Long>()
            val hold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                ready.complete(id)
                hold.await()
            })
            val opId = ready.await()
            val collector = VpnObservabilityCollector()
            val context = MonitorRoundContext(
                opId = opId,
                ticket = coordinator.take(),
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 1L,
                sessionEpoch = 0L,
                ownerEpoch = 0L,
                linkEpoch = 0L,
                policyDigest = null,
                adaptiveActive = false,
                roundId = 10L,
            )
            val monitor = ConnectionMonitor()
            val session = AdaptiveSession()
            val outage = Outage()
            val budget = RecoveryBudget({ now })
            val result = MonitorRoundAdmission.applyLocked(
                context = context,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = false,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.UNVERIFIED },
                roundFinishedMs = 1_250L,
                observability = collector,
            )
            assertTrue(result is MonitorRoundApplyResult.Applied)
            assertEquals(1L, collector.count(VpnEventKind.OBSERVATION))
            assertEquals(1L, collector.count(VpnEventKind.MAIN_PATH_VERIFIED))
            assertEquals(0L, collector.count(VpnEventKind.FAILURE_CONFIRMED))
            assertEquals(0L, collector.count(VpnEventKind.PROFILE_SWITCH))
            assertEquals(1_250L, collector.events().first().atElapsedMs)

            // Re-applying identical roundId/revision/opId does not duplicate events.
            val dup = MonitorRoundAdmission.applyLocked(
                context = context,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = false,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.HEALTHY },
                roundFinishedMs = 1_250L,
                observability = collector,
            )
            assertEquals(MonitorRoundApplyResult.Skipped, dup)
            assertEquals(2, collector.events().size)

            // Even with roundId = null, duplicate applyLocked with same opId/revision/verdict does not double.
            val noRoundCtx = context.copy(roundId = null)
            val firstNoRound = MonitorRoundAdmission.applyLocked(
                context = noRoundCtx,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = false,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.HEALTHY },
                observability = collector,
            )
            assertTrue(firstNoRound is MonitorRoundApplyResult.Applied)
            val countAfterFirst = collector.events().size
            val secondNoRound = MonitorRoundAdmission.applyLocked(
                context = noRoundCtx,
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = false,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.HEALTHY },
                observability = collector,
            )
            assertTrue(secondNoRound is MonitorRoundApplyResult.Applied)
            assertEquals(countAfterFirst, collector.events().size)

            hold.complete(Unit)
            commands.close()
        }

        // 2. PATH_UNAVAILABLE with autoFailoverEnabled=true -> OBSERVATION + FAILURE_CONFIRMED + PROFILE_SWITCH
        run {
            var now = 2_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(PhysicalLink("wifi", "WIFI", validated = true, signature = "s1"))
            val commands = TunnelCommands(this)
            val ready = CompletableDeferred<Long>()
            val hold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                ready.complete(id)
                hold.await()
            })
            val opId = ready.await()
            val collector = VpnObservabilityCollector()
            val baseCtx = MonitorRoundContext(
                opId = opId,
                ticket = coordinator.take(),
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 1L,
                sessionEpoch = 0L,
                ownerEpoch = 0L,
                linkEpoch = 0L,
                policyDigest = null,
                adaptiveActive = false,
            )
            val monitor = ConnectionMonitor()
            val session = AdaptiveSession()
            val outage = Outage()
            val budget = RecoveryBudget({ now })

            val first = MonitorRoundAdmission.applyLocked(
                context = baseCtx.copy(roundId = 1L),
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.TRANSPORT,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.HEALTHY },
                roundFinishedMs = 2_100L,
                observability = collector,
            ) as MonitorRoundApplyResult.Applied
            assertEquals(ConnectionHealth.CHECKING, first.sample)
            assertEquals(1L, collector.count(VpnEventKind.OBSERVATION))
            assertEquals(0L, collector.count(VpnEventKind.FAILURE_CONFIRMED))
            assertEquals(0L, collector.count(VpnEventKind.PROFILE_SWITCH))

            now += 3_000L
            val second = MonitorRoundAdmission.applyLocked(
                context = baseCtx.copy(roundId = 2L),
                recovery = coordinator,
                currentBridgeGeneration = 1L,
                currentLinkEpoch = 0L,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.TRANSPORT,
                revision = coordinator.revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = false,
                stall = false,
                attempted = false,
                isRunning = { true },
                currentHealth = { ConnectionHealth.CHECKING },
                roundFinishedMs = 5_100L,
                observability = collector,
            ) as MonitorRoundApplyResult.Applied
            assertEquals(ConnectionHealth.PATH_UNAVAILABLE, second.sample)
            assertNotNull(second.failover)
            assertEquals(2L, collector.count(VpnEventKind.OBSERVATION))
            assertEquals(1L, collector.count(VpnEventKind.FAILURE_CONFIRMED))
            assertEquals(1L, collector.count(VpnEventKind.PROFILE_SWITCH))
            assertEquals("LEGACY_FAILOVER", collector.events().last { it.kind == VpnEventKind.PROFILE_SWITCH }.reason)

            hold.complete(Unit)
            commands.close()
        }

        // 3. Rejected, cancelled and stale revision rounds emit 0 events
        run {
            var now = 10_000L
            val coordinator = RecoveryCoordinator { now }
            coordinator.update(PhysicalLink("wifi", "WIFI", validated = true, signature = "s1"))
            now += coordinator.delayMs()
            val commands = TunnelCommands(this)
            val ready = CompletableDeferred<Long>()
            val hold = CompletableDeferred<Unit>()
            assertTrue(commands.submit { id ->
                ready.complete(id)
                hold.await()
            })
            val opId = ready.await()
            val profile = vlessProfile("A", "node.example.org")
            val settings = AppSettings(adaptiveRecovery = true, autoFailoverEnabled = true)
            val session = AdaptiveSession()
            session.startManualSession(
                rootProfileId = profile.id,
                rootGroupId = "g1",
                activeProfileId = profile.id,
                activeKey = AdaptiveRuntime.buildActiveCandidateKey(profile, settings),
                settings = settings,
                linkUsable = true,
                linkValidated = true,
                linkEpoch = 1L,
                linkStableAtElapsedMs = 0L,
                nowElapsedMs = now,
            )
            val ticket = coordinator.take()
            val ctx = MonitorRoundContext(
                opId = opId,
                ticket = ticket,
                coordinatorIdentity = CoordinatorIdentity(coordinator),
                bridgeGeneration = 5L,
                sessionEpoch = session.sessionEpoch,
                ownerEpoch = session.ownerEpoch,
                linkEpoch = 1L,
                policyDigest = session.policy?.effectiveSettingsDigest,
                adaptiveActive = true,
                roundId = 100L,
            )
            val collector = VpnObservabilityCollector()
            val monitor = ConnectionMonitor()
            val outage = Outage()
            val budget = RecoveryBudget({ now })

            fun invoke(
                linkEpoch: Long = 1L,
                bridgeAlive: Boolean = true,
                revision: Long = coordinator.revision,
                isRunning: Boolean = true,
            ) = MonitorRoundAdmission.applyLocked(
                context = ctx,
                recovery = coordinator,
                currentBridgeGeneration = 5L,
                currentLinkEpoch = linkEpoch,
                adaptiveSession = session,
                monitor = monitor,
                outage = outage,
                budget = budget,
                commands = commands,
                verdict = ProbeVerdict.SUCCESS,
                revision = revision,
                regular = true,
                initialAutoFailoverEnabled = true,
                initialSelectedProfileId = "A",
                profileId = "A",
                startedAsAdaptive = true,
                stall = false,
                attempted = false,
                isRunning = { isRunning },
                currentHealth = { ConnectionHealth.HEALTHY },
                bridgeAlive = bridgeAlive,
                observability = collector,
            )

            // LINK_EPOCH_CHANGED
            assertEquals(
                MonitorRoundRejection.LINK_EPOCH_CHANGED,
                (invoke(linkEpoch = 2L) as MonitorRoundApplyResult.Rejected).reason,
            )
            // BRIDGE_LOST
            assertEquals(
                MonitorRoundRejection.BRIDGE_LOST,
                (invoke(bridgeAlive = false) as MonitorRoundApplyResult.Rejected).reason,
            )
            // Cancelled (not running)
            assertEquals(MonitorRoundApplyResult.Skipped, invoke(isRunning = false))
            // Stale revision (monitor.sample returns null)
            assertEquals(MonitorRoundApplyResult.Skipped, invoke(revision = coordinator.revision - 1L))
            // TICKET_INVALID
            coordinator.localSignal()
            assertEquals(
                MonitorRoundRejection.TICKET_INVALID,
                (invoke() as MonitorRoundApplyResult.Rejected).reason,
            )
            coordinator.take()
            // Superseded command
            commands.submit(isStop = true) {}
            assertEquals(MonitorRoundApplyResult.Skipped, invoke())
            assertEquals(0, collector.events().size)

            hold.complete(Unit)
            commands.close()
        }
    }

    private fun markIgnoringUnmockedLog(
        operationId: Long,
        stage: TimingStage,
        revision: Long,
        atNs: Long,
        roundId: Long? = null,
    ) {
        if (!BuildConfig.DEBUG) {
            VpnTiming.mark(operationId, stage, revision = revision, atNs = atNs, roundId = roundId)
            return
        }
        try {
            VpnTiming.mark(operationId, stage, revision = revision, atNs = atNs, roundId = roundId)
        } catch (e: RuntimeException) {
            if (e.message?.contains("not mocked") != true) throw e
        }
    }

    @Test
    fun vpnTimingForwardsMappedStagesAndResetsCleanly() {
        val collector = VpnObservabilityCollector()
        try {
            VpnObservability.installForTest(collector)
            assertSame(collector, VpnObservability.activeOrNull())

            markIgnoringUnmockedLog(11L, TimingStage.BRIDGE_REPAIR, revision = 2L, atNs = 5_000_000L, roundId = 7L)
            markIgnoringUnmockedLog(11L, TimingStage.REPAIR_LOCAL_READY, revision = 2L, atNs = 6_000_000L, roundId = 7L)
            markIgnoringUnmockedLog(11L, TimingStage.ADAPTIVE_ADOPT, revision = 3L, atNs = 7_000_000L, roundId = 8L)
            markIgnoringUnmockedLog(11L, TimingStage.ADAPTIVE_ACTIVE_VERIFIED, revision = 3L, atNs = 8_000_000L, roundId = 9L)
            markIgnoringUnmockedLog(11L, TimingStage.PATH_FAILURE_CONFIRMED, revision = 3L, atNs = 9_000_000L, roundId = 10L)
            markIgnoringUnmockedLog(11L, TimingStage.PROBE_STARTED, revision = 3L, atNs = 10_000_000L, roundId = 11L)

            assertEquals(5, collector.events().size)
            assertEquals(1L, collector.count(VpnEventKind.REPAIR_STARTED))
            assertEquals(1L, collector.count(VpnEventKind.REPAIR_RESULT))
            assertEquals(1L, collector.count(VpnEventKind.PROFILE_SWITCH))
            assertEquals(1L, collector.count(VpnEventKind.MAIN_PATH_VERIFIED))
            assertEquals(1L, collector.count(VpnEventKind.FAILURE_CONFIRMED))
            assertEquals(5L, collector.events()[0].atElapsedMs)
            assertEquals("BRIDGE_REPAIR", collector.events()[0].reason)
            assertEquals("timing:BRIDGE_REPAIR:11:2:7", collector.events()[0].dedupKey)
        } finally {
            VpnObservability.reset()
        }
        assertNull(VpnObservability.activeOrNull())
        assertSame(NoOpVpnObservabilitySink, VpnObservability.active())
    }

    @Test
    fun disabledDiagnosticsAndNoOpSinkHaveZeroSideEffects() = runBlocking {
        VpnObservability.reset()
        val settings = AppSettings(qualityDiagnosticsEnabled = false)
        assertFalse(settings.qualityDiagnosticsEnabled)
        assertNull(VpnObservability.activeOrNull())
        assertSame(NoOpVpnObservabilitySink, VpnObservability.active())

        val event = VpnObservabilityEvent(VpnEventKind.OBSERVATION, "HEALTHY", 1L, 1L, dedupKey = "noop:1")
        assertFalse(NoOpVpnObservabilitySink.recordEvent(event))
        assertFalse(NoOpVpnObservabilitySink.recordCounter(VpnMetricCounter.HTTPS_PROBES, delta = 1L, dedupKey = "noop:c"))

        // Calling VpnTiming.mark with default NoOp sink keeps activeOrNull() null.
        markIgnoringUnmockedLog(1L, TimingStage.BRIDGE_REPAIR, revision = 1L, atNs = 1_000_000L)
        assertNull(VpnObservability.activeOrNull())
    }

    @Test
    fun sanitizesRawUrlsIpsSpacesAndLongTokensInReasonAndDedupKey() {
        val collector = VpnObservabilityCollector()
        val unsafeInputs = listOf(
            "https://sub.example.com/api/v1?token=secret123",
            "192.168.10.42",
            "2001:db8::1",
            "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "my home profile name",
            "dGhpc0lzQVRlc3RCYXNlNjRTdHJpbmdXaXRoU2VjcmV0PQ==",
            "0123456789abcdef0123456789abcdef",
        )
        unsafeInputs.forEachIndexed { index, raw ->
            assertTrue(
                collector.recordEvent(
                    VpnObservabilityEvent(
                        kind = VpnEventKind.OBSERVATION,
                        reason = raw,
                        operationId = index.toLong(),
                        revision = 1L,
                        dedupKey = raw,
                    ),
                ),
            )
        }
        val recorded = collector.events()
        assertEquals(unsafeInputs.size, recorded.size)
        recorded.forEachIndexed { index, ev ->
            val raw = unsafeInputs[index]
            assertEquals("REDACTED", ev.reason)
            assertFalse("raw value leaked into reason: ${ev.reason}", ev.reason.contains(raw))
            assertFalse("raw value leaked into dedupKey: ${ev.dedupKey}", ev.dedupKey.contains(raw))
            assertTrue("unexpected dedupKey format: ${ev.dedupKey}", ev.dedupKey.startsWith("redacted:"))
            assertFalse(ev.dedupKey.contains("://"))
            assertFalse(ev.dedupKey.any { it.isWhitespace() })
        }

        // Valid synthetic codes stay intact.
        assertEquals("REGULAR:SUCCESS:HEALTHY", VpnObservability.sanitizeReason("REGULAR:SUCCESS:HEALTHY"))
        assertEquals("ADAPTIVE_ACTIVE_VERIFIED", VpnObservability.sanitizeReason("ADAPTIVE_ACTIVE_VERIFIED"))
        assertEquals(
            "timing:ADAPTIVE_ACTIVE_VERIFIED:11:-1:na",
            VpnObservability.sanitizeDedupKey("timing:ADAPTIVE_ACTIVE_VERIFIED:11:-1:na"),
        )
        assertEquals("UNKNOWN", VpnObservability.sanitizeReason("   "))
    }
}
