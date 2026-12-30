package com.mirage.vpn.vpn

import com.mirage.vpn.core.PingOutcomeKind
import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.core.PingRouteSnapshot
import com.mirage.vpn.core.PingRouteStability
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.LibraryJsonCodec
import com.mirage.vpn.data.LibraryState
import com.mirage.vpn.data.PingEngine
import com.mirage.vpn.data.PingMeasurement
import com.mirage.vpn.data.PingMethod
import com.mirage.vpn.data.PingNetworkType
import com.mirage.vpn.data.PingStatus
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.ServerSelectionMode
import com.mirage.vpn.data.SubscriptionGroup
import com.mirage.vpn.data.SubscriptionInfo
import com.mirage.vpn.data.SubscriptionManager
import com.mirage.vpn.data.VpnConnectionState
import com.mirage.vpn.data.VpnProfile
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.ui.AutoSelectionDetails
import com.mirage.vpn.ui.AutomaticConnection
import com.mirage.vpn.ui.AutomaticFindResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Тесты этапа 07 · SELECT-LIVE и контракта запоминаемого режима «Авто».
 */
class SelectLiveAndAutoModeTest {

    private val nowMs = 1_750_000_000_000L

    private fun makeProfile(
        id: String,
        host: String,
        port: Int = 443,
        subId: String = "sub_a",
        latencyMs: Long? = 40L,
        status: PingStatus = PingStatus.REACHABLE,
        network: PingNetworkType = PingNetworkType.WIFI,
        measuredAtMs: Long = nowMs - 60_000L,
        uuidSeed: String = id,
    ): VpnProfile {
        val uuid = UUID.nameUUIDFromBytes(uuidSeed.toByteArray()).toString()
        val uri = "vless://$uuid@$host:$port?security=tls&type=tcp#$id"
        val parsed = SubscriptionParser.parse(uri).single()
        return parsed.copy(
            id = id,
            name = id,
            subscriptionId = subId,
            latencyMs = latencyMs,
            pingStatus = status,
            pingMeasurement = if (status == PingStatus.UNTESTED) null else PingMeasurement(
                measuredAtMs = measuredAtMs,
                networkType = network,
                engine = PingEngine.XRAY,
                hy2ViaXray = true,
                method = PingMethod.URL_TEST,
            ),
        )
    }

    private fun sub(id: String, name: String = id) = SubscriptionGroup(
        id = id,
        name = name,
        url = "https://$id.example.test/sub",
    )

    private fun wifiBoundary(revision: Long = 1L, handle: Long = 100L) = NetworkMeasurementBoundary(
        pingContext = FailoverPingContext(
            networkType = PingNetworkType.WIFI,
            hy2ViaXray = true,
            nowMs = nowMs,
            routeStability = PingRouteStability.STABLE_KNOWN,
        ),
        routeSnapshot = PingRouteSnapshot(
            networkKey = "net-$handle",
            type = PingNetworkType.WIFI,
            validated = true,
            revision = revision,
            tracked = true,
            networkHandle = handle,
        ),
    )

    @Test
    fun candidateMutationBetweenMeasureAndStartIsRejected() {
        val p1 = makeProfile("p1", "a.example.test", subId = "g1", latencyMs = 30L)
        val p2 = makeProfile("p2", "b.example.test", subId = "g1", latencyMs = 50L)
        val boundary = wifiBoundary()
        val candidate = AutomaticCandidate(
            profile = p1,
            fromCurrentRun = true,
            boundary = boundary,
            decisionReason = SelectionReason.LOWEST_PING_NO_HISTORY,
        )
        val manualSettings = AppSettings(selectedProfileId = p2.id, selectionMode = ServerSelectionMode.MANUAL)

        // 1. Удаление кандидата
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.PROFILE_MISSING),
            AutomaticStartVerification.verifyForSelection(listOf(p2), manualSettings, candidate, boundary),
        )

        // 2. Перемещение в другую группу
        val moved = p1.copy(subscriptionId = "g2")
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForSelection(listOf(moved, p2), manualSettings, candidate, boundary),
        )

        // 3. Изменение конфига (порт)
        val changedConfig = p1.copy(port = 8443)
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForSelection(listOf(changedConfig, p2), manualSettings, candidate, boundary),
        )

        // 4. Переключение hy2ViaXray
        val hy2Changed = manualSettings.copy(hy2ViaXray = false)
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.HY2_MODE_CHANGED),
            AutomaticStartVerification.verifyForSelection(listOf(p1, p2), hy2Changed, candidate, boundary),
        )

        // 5. Смена сети
        val otherBoundary = wifiBoundary(revision = 2L, handle = 200L)
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.NETWORK_CHANGED),
            AutomaticStartVerification.verifyForSelection(listOf(p1, p2), manualSettings, candidate, otherBoundary),
        )

        // 6. STOP отменяет незавершённый автопоиск
        val ac = AutomaticConnection()
        val gen = ac.begin(VpnConnectionState.STOPPED, stopId = 1L)
        assertTrue(ac.isCurrent(gen))
        assertTrue(ac.cancelIfStopped(VpnConnectionState.STOPPED, stopId = 2L))
        assertFalse(ac.isCurrent(gen))
    }

    @Test
    fun sessionReserveDeduplicatesSameEndpointAcrossIdsAndRespectsGroupAndLimit() {
        val active = makeProfile("root", "ep0.example.test", subId = "g1", latencyMs = 20L)
        val dupRoot = makeProfile("dup-root", "ep0.example.test", subId = "g1", latencyMs = 21L, uuidSeed = "u2")
        val b1 = makeProfile("b1", "ep1.example.test", subId = "g1", latencyMs = 30L)
        val b1Dup = makeProfile("b1-dup", "ep1.example.test", subId = "g1", latencyMs = 31L, uuidSeed = "u3")
        val b2 = makeProfile("b2", "ep2.example.test", subId = "g1", latencyMs = 40L)
        val b3 = makeProfile("b3", "ep3.example.test", subId = "g1", latencyMs = 50L)
        val b4 = makeProfile("b4", "ep4.example.test", subId = "g1", latencyMs = 60L)
        val otherGroup = makeProfile("other", "other.example.test", subId = "g2", latencyMs = 5L)

        val profiles = listOf(active, dupRoot, b1, b1Dup, b2, b3, b4, otherGroup)
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = nowMs)
        val reserve = SessionReserve.plan(profiles, active, ctx, quality = null)

        val first = reserve.next(profiles, active.id, emptySet(), ctx)
        assertEquals("b1", first?.id)
        val second = reserve.next(profiles, first!!.id, setOf(active.id), ctx)
        assertEquals("b2", second?.id)
        val third = reserve.next(profiles, second!!.id, setOf(active.id, first.id), ctx)
        assertEquals("b3", third?.id)
        // Лимит 3 резерва: 4-й не выдаётся, и соседняя группа g2 запрещена.
        val fourth = reserve.next(profiles, third!!.id, setOf(active.id, first.id, second.id), ctx)
        assertNull(fourth)
    }

    @Test
    fun fastestAndReserveRespectTheOriginalAutoGroupEvenWithAStaleManualId() {
        val a = makeProfile("A", "a.example.test", subId = "g1")
        val b = makeProfile("B", "b.example.test", subId = "g2")
        val all = listOf(a, b)
        val groups = listOf(sub("g1"), sub("g2"))
        val manual = AppSettings(selectedProfileId = a.id)
        val auto = manual.copy(selectionMode = ServerSelectionMode.AUTO, autoSelectGroupId = "g2")
        fun fastest(settings: AppSettings) = ServerSelectionPolicy.fastestCandidates(all, groups, settings)
        assertEquals(listOf(a), fastest(manual))
        assertEquals(listOf(b), fastest(auto))
        assertEquals(all, fastest(auto.copy(autoSelectGroupId = null)))
        assertTrue(fastest(auto.copy(autoSelectGroupId = "deleted")).isEmpty())
        val reserve = SessionReserve.plan(all, b, wifiBoundary().pingContext, null, SelectionScope(auto))
        assertTrue(reserve.selectionScope.allowsPromotion(auto, "g2"))
        assertFalse(reserve.selectionScope.allowsPromotion(auto, "g1"))
        assertFalse(reserve.selectionScope.allowsPromotion(manual, "g2"))
        assertFalse(reserve.selectionScope.allowsPromotion(auto.copy(autoSelectGroupId = null), "g2"))
    }

    @Test
    fun bootUsesFreshScopedMeasurementsAndNeverSubstitutesFirstOrLastProfile() {
        val fresh = System.currentTimeMillis() - 10_000
        val a = makeProfile("A", "a.example.test", subId = "g1", latencyMs = 5, measuredAtMs = fresh)
        val b = makeProfile("B", "b.example.test", subId = "g2", measuredAtMs = fresh)
        val profiles = listOf(a, b)
        val manual = AppSettings(autoConnectOnBoot = true, selectedProfileId = a.id, hy2ViaXray = true)
        val auto = manual.copy(selectionMode = ServerSelectionMode.AUTO, autoSelectGroupId = "g2")
        fun dispatched(settings: AppSettings, network: PingNetworkType? = PingNetworkType.WIFI): List<String> {
            val sent = mutableListOf<String>()
            BootCompletedReceiver.handleBoot(
                readLibrary = { Triple(listOf(sub("g1"), sub("g2")), profiles, settings) },
                hasVpnPermission = { true },
                dispatchStart = { sent.add(it); com.mirage.vpn.data.VpnStartDispatchResult.Dispatched(1L) },
                logInfo = { _, _ -> }, logWarn = { _, _ -> }, logError = { _, _ -> error("boot failed") },
                networkType = { network },
            )
            return sent
        }
        assertEquals(listOf("A"), dispatched(manual))
        assertEquals(listOf("B"), dispatched(auto))
        assertTrue(dispatched(auto, null).isEmpty())
        assertTrue(dispatched(auto.copy(autoSelectGroupId = "missing")).isEmpty())
        val missing = manual.copy(selectedProfileId = null)
        assertTrue(dispatched(missing).isEmpty())
        assertTrue(ServiceStartTargetCheck.verifyTarget(profiles, missing, null) is StartTargetCheckResult.MissingTarget)
        assertTrue(ServiceStartTargetCheck.verifyTarget(profiles, auto, null) is StartTargetCheckResult.MissingTarget)
    }

    @Test
    fun autoModePersistenceBackupMigrationAndTilePolicyMatchContract() {
        val g1 = sub("g1")
        val g2 = sub("g2")
        val p1 = makeProfile("p1", "a.example.test", subId = "g1", latencyMs = 45L)
        val p2 = makeProfile("p2", "b.example.test", subId = "g2", latencyMs = 20L)
        val profiles = listOf(p1, p2)
        val subs = listOf(g1, g2)
        val ctx = FailoverPingContext(PingNetworkType.WIFI, hy2ViaXray = true, nowMs = nowMs)

        // 1. Пустая библиотека
        assertEquals(
            ConnectIntent.EmptyLibrary,
            ServerSelectionPolicy.resolveConnectIntent(emptyList(), emptyList(), AppSettings()),
        )

        // 2. Новая библиотека без ручного выбора — не подменяем первым элементом!
        val newLibSettings = AppSettings(selectedProfileId = null, selectionMode = ServerSelectionMode.MANUAL)
        assertEquals(
            ConnectIntent.NeedsSelectionOrAuto,
            ServerSelectionPolicy.resolveConnectIntent(profiles, subs, newLibSettings),
        )
        assertNull(ServerSelectionPolicy.resolveTileStartProfileId(profiles, subs, newLibSettings, ctx))

        // 3. Удалённый ручной сервер — SelectionUnavailable без скрытой смены группы
        val deletedSelected = AppSettings(selectedProfileId = "gone", selectionMode = ServerSelectionMode.MANUAL)
        assertEquals(
            ConnectIntent.SelectionUnavailable(groupMissing = false),
            ServerSelectionPolicy.resolveConnectIntent(profiles, subs, deletedSelected),
        )
        assertNull(ServerSelectionPolicy.resolveTileStartProfileId(profiles, subs, deletedSelected, ctx))

        // 4. Постоянный режим «Авто» (вся библиотека vs конкретная группа)
        val autoAll = AppSettings(selectedProfileId = null, selectionMode = ServerSelectionMode.AUTO, autoSelectGroupId = null)
        assertEquals("p2", ServerSelectionPolicy.resolveTileStartProfileId(profiles, subs, autoAll, ctx))
        val autoG1 = autoAll.copy(autoSelectGroupId = "g1")
        assertEquals("p1", ServerSelectionPolicy.resolveTileStartProfileId(profiles, subs, autoG1, ctx))
        val autoMissingGroup = autoAll.copy(autoSelectGroupId = "missing")
        assertEquals(
            ConnectIntent.SelectionUnavailable(groupMissing = true),
            ServerSelectionPolicy.resolveConnectIntent(profiles, subs, autoMissingGroup),
        )

        // 5. Round-trip сериализации settings.json и миграция 1.1.0 / бэкапа
        val encoded = LibraryJsonCodec.serializeSettings(autoG1, includeRuntimeTimestamps = true)
        val parsed = LibraryJsonCodec.parseSettings(encoded, migrateLegacyDefaultDns = false, includeRuntimeTimestamps = true).first
        assertEquals(ServerSelectionMode.AUTO, parsed.selectionMode)
        assertEquals("g1", parsed.autoSelectGroupId)

        // 1.1.0 без полей selectionMode/autoSelectGroupId сохраняет MANUAL и selectedProfileId
        val legacy110 = JSONObject().put("selectedProfileId", "p1").put("mtu", 1240)
        val migrated = LibraryJsonCodec.parseSettings(legacy110, migrateLegacyDefaultDns = false, includeRuntimeTimestamps = true).first
        assertEquals(ServerSelectionMode.MANUAL, migrated.selectionMode)
        assertEquals("p1", migrated.selectedProfileId)
        assertNull(migrated.autoSelectGroupId)
        val migratedBackup = LibraryJsonCodec.parseSettings(
            legacy110,
            migrateLegacyDefaultDns = false,
            includeRuntimeTimestamps = false,
            fromBackup = true,
        ).first
        assertEquals(ServerSelectionMode.MANUAL, migratedBackup.selectionMode)
        assertEquals("p1", migratedBackup.selectedProfileId)

        // 6. Повреждённое необязательное поле selectionMode не сбрасывает настройки
        val corrupt = JSONObject().put("selectedProfileId", "p1").put("selectionMode", "BOGUS").put("autoSelectGroupId", 12345)
        val safe = LibraryJsonCodec.parseSettings(corrupt, migrateLegacyDefaultDns = false, includeRuntimeTimestamps = true).first
        assertEquals(ServerSelectionMode.MANUAL, safe.selectionMode)
        assertEquals("p1", safe.selectedProfileId)
        assertNull(safe.autoSelectGroupId)

        // 7. AUTO без ограничения группы разрешает verifyForSelection в другой группе
        val candG2 = AutomaticCandidate(p2, fromCurrentRun = true, boundary = wifiBoundary())
        val autoAllWithOldSelected = autoAll.copy(selectedProfileId = "p1")
        assertTrue(
            AutomaticStartVerification.verifyForSelection(profiles, autoAllWithOldSelected, candG2, wifiBoundary())
                is CandidateVerificationResult.Valid,
        )
        // AUTO с ограничением g1 запрещает g2
        assertEquals(
            CandidateVerificationResult.Rejected(CandidateRejectionReason.CONFIG_CHANGED),
            AutomaticStartVerification.verifyForSelection(profiles, autoG1, candG2, wifiBoundary()),
        )
    }

    @Test
    fun subscriptionManagerDoesNotSilentlySelectFirstOrSwitchGroup() {
        val k1 = makeProfile("k1", "k1.example.test", subId = SubscriptionGroup.MANUAL_GROUP_ID, status = PingStatus.UNTESTED)
        val k2 = makeProfile("k2", "k2.example.test", subId = SubscriptionGroup.MANUAL_GROUP_ID, status = PingStatus.UNTESTED)
        val added = SubscriptionManager.addManualKeys(LibraryState(emptyList(), emptyList(), null), listOf(k1, k2)).first
        assertNull("Импорт в пустую библиотеку не должен подставлять первый элемент", added.selectedProfileId)

        val g1Selected = added.copy(selectedProfileId = added.profiles.first().id)
        val afterDelete = SubscriptionManager.deleteProfile(g1Selected, added.profiles.first().id)
        assertNull("Удаление выбранного профиля не должно молча выбирать другой", afterDelete.selectedProfileId)

        // Обновление подписки с полной заменой ключей не переносит выбор на первый чужой элемент.
        val subUrl = "https://sub1.example.test/list"
        val sub1 = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("raw", SubscriptionInfo(url = subUrl, title = "S1", lastUpdatedMs = 1L)),
            listOf(makeProfile("old1", "old1.example.test", status = PingStatus.UNTESTED)),
        ).first
        assertNull(sub1.selectedProfileId)
        val withSelection = sub1.copy(selectedProfileId = sub1.profiles.single().id)
        val replaced = SubscriptionManager.upsertUrlSubscription(
            withSelection,
            FetchedSubscription("raw", SubscriptionInfo(url = subUrl, title = "S1", lastUpdatedMs = 2L)),
            listOf(makeProfile("new1", "new1.example.test", status = PingStatus.UNTESTED)),
        ).first
        assertNull(replaced.selectedProfileId)
    }

    @Test
    fun historyReasonIsHiddenWhenHistoryDisabled() {
        val stability = AutoSelectionDetails("p1", SelectionReason.STABILITY_OVER_PING, true, 10, 200, true)
        assertNull(stability.visibleReason(historyEnabled = false))
        assertEquals(SelectionReason.STABILITY_OVER_PING, stability.visibleReason(historyEnabled = true))

        val lowest = AutoSelectionDetails("p1", SelectionReason.LOWEST_PING_NO_HISTORY, false, 10, 200, true)
        assertEquals(SelectionReason.LOWEST_PING_NO_HISTORY, lowest.visibleReason(historyEnabled = false))
    }

    @Test
    fun tieredWaveSearchChecksOnlyFirstWaveOf200ProfilesAndReportsReason() = runBlocking {
        val profiles = (0 until 200).map { idx ->
            makeProfile(
                id = "n$idx",
                host = "n$idx.example.test",
                subId = "g1",
                latencyMs = null,
                status = PingStatus.UNTESTED,
                uuidSeed = "wave-$idx",
            )
        }
        val boundary = wifiBoundary()
        val ac = AutomaticConnection()
        val gen = ac.begin(VpnConnectionState.STOPPED, stopId = 1L)
        val t0 = System.nanoTime()
        var testedProfiles = 0
        val result = ac.findFastestTieredResult(
            id = gen,
            profiles = profiles,
            boundary = { boundary },
            test = { wave ->
                testedProfiles += wave.size
                wave.mapIndexed { i, p ->
                    val reachable = i == 3
                    p.id to if (reachable) {
                        PingProbeResult(
                            delayMs = 42L,
                            outcomeKind = PingOutcomeKind.REACHABLE,
                            measurement = PingMeasurement(nowMs, PingNetworkType.WIFI, PingEngine.XRAY, true, PingMethod.URL_TEST),
                            routeStability = PingRouteStability.STABLE_KNOWN,
                            routeSnapshot = boundary.routeSnapshot,
                        )
                    } else {
                        PingProbeResult(
                            delayMs = null,
                            outcomeKind = PingOutcomeKind.TIMEOUT,
                            error = "timeout",
                            measurement = PingMeasurement(nowMs, PingNetworkType.WIFI, PingEngine.XRAY, true, PingMethod.URL_TEST),
                            routeStability = PingRouteStability.STABLE_KNOWN,
                            routeSnapshot = boundary.routeSnapshot,
                        )
                    }
                }.toMap()
            },
            apply = { results, tested ->
                SubscriptionManager.applyPingResults(
                    state = LibraryState(listOf(sub("g1")), profiles, null),
                    results = results,
                    testedProfiles = tested,
                    expectedHy2ViaXray = true,
                    nowMs = nowMs,
                ).profiles.filter { it.id in results.keys }
            },
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue(result is AutomaticFindResult.Selected)
        val selected = result as AutomaticFindResult.Selected
        assertEquals(10, testedProfiles)
        assertEquals(10, selected.checkedCount)
        assertEquals(200, selected.totalCount)
        assertTrue(selected.partialSearch)
        assertEquals(SelectionReason.ONLY_ELIGIBLE, selected.decisionReason)
        assertNotNull(selected.candidate.decisionReason)
        println(
            "[SELECT_LIVE] profiles=200 checked=${selected.checkedCount} " +
                "ratio=${"%.1f".format(selected.checkedCount * 100.0 / selected.totalCount)}% " +
                "firstHitMs=${"%.2f".format(elapsedMs)} reason=${selected.decisionReason}",
        )
    }
}
