package com.mirage.vpn.data

import com.mirage.vpn.core.PingProbeResult
import com.mirage.vpn.parser.FetchedSubscription
import com.mirage.vpn.parser.ShareLinkParsers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionManagerTest {

    private fun makeProfile(rawUri: String, index: Int): VpnProfile =
        ShareLinkParsers.parseUri(rawUri, index)!!.let {
            it.copy(dedupKey = ShareLinkParsers.canonicalDedupKey(it.rawUri, it.configJson))
        }

    @Test
    fun delayedRefreshCannotRecreateDeletedGroupOrReplaceNewerVersion() {
        val empty = LibraryState(emptyList(), emptyList(), null)
        val fetched = FetchedSubscription("", SubscriptionInfo(url = "https://example.org/sub", lastUpdatedMs = 10))
        val profiles = listOf(makeProfile("hy2://pass@example.org:443", 0))
        val state = SubscriptionManager.upsertUrlSubscription(empty, fetched, profiles).first
        val group = state.subscriptions.single()
        assertNull(SubscriptionManager.refreshExisting(empty, group, fetched, profiles))
        val newer = state.copy(subscriptions = listOf(group.copy(lastUpdatedMs = 20)))
        assertNull(SubscriptionManager.refreshExisting(newer, group, fetched, profiles))
        val renamed = SubscriptionManager.renameSubscription(state, group.id, "Custom")
        val merged = SubscriptionManager.refreshExisting(renamed, group, fetched, profiles)
        assertEquals("Custom", merged?.subscriptions?.single()?.name)
    }

    @Test
    fun addingSecondSubscription_doesNotOverwriteFirst_andRefreshPreservesState() {
        val sub1Url = "https://one.example/sub"
        val sub2Url = "https://two.example/sub"

        val p1 = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#S1-A", 0)
        val p2 = makeProfile("vless://22222222-2222-2222-2222-222222222222@2.2.2.2:443?security=tls#S2-A", 0)

        var state = LibraryState(emptyList(), emptyList(), null)
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub1Url, title = "Sub One")),
            listOf(p1),
        ).first

        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub2Url, title = "Sub Two")),
            listOf(p2),
        ).first

        assertEquals(2, state.subscriptions.size)
        assertEquals(2, state.profiles.size)

        val sub1Id = state.subscriptions[0].id
        val sub1ProfileId = state.profiles.first { it.subscriptionId == sub1Id }.id

        state = SubscriptionManager.toggleProfileFavorite(state, sub1ProfileId)
        state = SubscriptionManager.toggleSubscriptionCollapsed(state, sub1Id)
        state = SubscriptionManager.setSubscriptionSortMode(state, sub1Id, ServerSortMode.PING_ASC)
        state = SubscriptionManager.renameSubscription(state, sub1Id, "My Custom Sub 1")

        // Refresh Sub One with new server + renamed S1-A (same URI without fragment -> same dedupKey)
        val p1Renamed = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#S1-A-New", 0)
        val p1Extra = makeProfile("vless://33333333-3333-3333-3333-333333333333@3.3.3.3:443?security=tls#S1-B", 1)

        val (refreshed, wasUpdated) = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("raw", SubscriptionInfo(url = sub1Url, title = "Server Title Ignored")),
            listOf(p1Renamed, p1Extra),
        )
        assertTrue(wasUpdated)
        assertEquals(2, refreshed.subscriptions.size)
        assertEquals(3, refreshed.profiles.size)

        val sub1After = refreshed.subscriptions.first { it.id == sub1Id }
        assertEquals("My Custom Sub 1", sub1After.name)
        assertTrue(sub1After.isCollapsed)
        assertEquals(ServerSortMode.PING_ASC, sub1After.sortMode)

        val sub1Profiles = refreshed.profiles.filter { it.subscriptionId == sub1Id }
        assertTrue(sub1Profiles.first { it.name == "S1-A-New" }.isFavorite)
        assertFalse(sub1Profiles.first { it.name == "S1-B" }.isFavorite)
    }

    @Test
    fun addManualKeys_deduplicatesAndDoesNotTouchSubscriptions() {
        val subUrl = "https://one.example/sub"
        val subProfile = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#SubNode", 0)
        var state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("raw", SubscriptionInfo(url = subUrl, title = "Sub")),
            listOf(subProfile),
        ).first

        val k1 = makeProfile("hy2://pass@9.9.9.9:443?sni=hy.test#Manual1", 0)
        val k1Dup = makeProfile("hy2://pass@9.9.9.9:443?sni=hy.test#Manual1Renamed", 1)
        val k2 = makeProfile("hy2://pass2@8.8.8.8:443?sni=hy2.test#Manual2", 2)

        val (afterAdd, added, skipped) = SubscriptionManager.addManualKeys(state, listOf(k1, k1Dup, k2))
        assertEquals(2, added)
        assertEquals(1, skipped)
        assertEquals(2, afterAdd.subscriptions.size)
        assertEquals(3, afterAdd.profiles.size)

        val (_, added2, skipped2) = SubscriptionManager.addManualKeys(afterAdd, listOf(k1))
        assertEquals(0, added2)
        assertEquals(1, skipped2)
    }

    @Test
    fun favoriteSubscriptionsPinnedOnTop_andPingResultsApplyCleanly() {
        val s1 = SubscriptionGroup(id = "s1", name = "First", isFavorite = false)
        val s2 = SubscriptionGroup(id = "s2", name = "Second", isFavorite = true)
        val s3 = SubscriptionGroup(id = "s3", name = "Third", isFavorite = false)
        val ordered = SubscriptionManager.orderedSubscriptions(listOf(s1, s2, s3))
        assertEquals(listOf("s2", "s1", "s3"), ordered.map { it.id })

        val p = makeProfile("vless://11111111-1111-1111-1111-111111111111@1.1.1.1:443?security=tls#N", 0)
        val state = LibraryState(listOf(s1), listOf(p), p.id)
        val tested = mapOf(p.id to p)
        val failed = SubscriptionManager.applyPingResults(state, mapOf(p.id to PingProbeResult(null, "timeout")), tested)
        assertEquals(PingStatus.INCONCLUSIVE, failed.profiles[0].pingStatus)
        assertNull(failed.profiles[0].latencyMs)
        assertEquals("timeout", failed.profiles[0].lastPingError)

        val ok = SubscriptionManager.applyPingResults(failed, mapOf(p.id to PingProbeResult(85L, null)), tested)
        assertEquals(PingStatus.REACHABLE, ok.profiles[0].pingStatus)
        assertEquals(85L, ok.profiles[0].latencyMs)
        assertNull(ok.profiles[0].lastPingError)
    }

    @Test fun delayedPingCannotReplaceNewerMeasurementsOrApplyToChangedProfile() {
        val p = makeProfile("hy2://pass@example.org:443", 0)
        val tested = mapOf(p.id to p)
        val measurement = PingMeasurement(1_000, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, false)
        val ping = mapOf(p.id to PingProbeResult(90, measurement = measurement))
        val state = LibraryState(emptyList(), listOf(p), p.id)
        val measured = SubscriptionManager.applyPingResults(state, ping, tested)
        assertEquals(measurement, measured.profiles.single().pingMeasurement)

        val deleted = LibraryState(emptyList(), emptyList(), null)
        assertEquals(deleted, SubscriptionManager.applyPingResults(deleted, ping, tested))
        val future = p.copy(pingMeasurement = measurement.copy(measuredAtMs = Long.MAX_VALUE))
        assertEquals(measured, SubscriptionManager.applyPingResults(state.copy(profiles = listOf(future)), ping, tested))

        val older = mapOf(p.id to PingProbeResult(5, measurement = measurement.copy(measuredAtMs = 900)))
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, older, tested))
        val changed = state.copy(profiles = listOf(p.copy(configJson = "{}")))
        assertEquals(changed, SubscriptionManager.applyPingResults(changed, ping, tested))
    }

    @Test fun applyPingResultsRejectsFutureTimestampAndEqualTimestampOverwrite() {
        val p = makeProfile("hy2://pass@example.org:443", 0)
        val tested = mapOf(p.id to p)
        val baseMeasurement = PingMeasurement(10_000L, PingNetworkType.WIFI, PingEngine.NATIVE_HY2, false)
        val state = LibraryState(emptyList(), listOf(p), p.id)
        val measured = SubscriptionManager.applyPingResults(
            state,
            mapOf(p.id to PingProbeResult(90L, measurement = baseMeasurement)),
            tested,
        )
        // Будущая метка времени не должна перезаписывать статус, задержку или ошибку.
        val futureIncoming = mapOf(
            p.id to PingProbeResult(
                delayMs = 5L,
                measurement = baseMeasurement.copy(measuredAtMs = System.currentTimeMillis() + 60_000L),
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, futureIncoming, tested))

        // При равном времени устаревшая операция не должна перетирать более новую.
        val sameTimeStale = mapOf(
            p.id to PingProbeResult(
                delayMs = null,
                error = "stale timeout",
                measurement = baseMeasurement,
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, sameTimeStale, tested))

        // Недостоверный результат со сменившегося маршрута отвергается.
        val routeChanged = mapOf(
            p.id to PingProbeResult(
                delayMs = 12L,
                measurement = baseMeasurement.copy(measuredAtMs = 20_000L, networkType = null),
                routeStability = com.mirage.vpn.core.PingRouteStability.ROUTE_CHANGED,
            ),
        )
        assertEquals(measured, SubscriptionManager.applyPingResults(measured, routeChanged, tested, nowMs = 30_000L))

        // Несовместимый режим Hy2 отвергается при проверке expectedHy2ViaXray.
        val wrongHy2Mode = mapOf(
            p.id to PingProbeResult(
                delayMs = 15L,
                measurement = baseMeasurement.copy(measuredAtMs = 25_000L, hy2ViaXray = true),
            ),
        )
        assertEquals(
            measured,
            SubscriptionManager.applyPingResults(measured, wrongHy2Mode, tested, expectedHy2ViaXray = false, nowMs = 30_000L),
        )

        // Старая ошибочная метка из будущего НЕ блокирует исправление корректным замером.
        val corruptedOld = state.copy(
            profiles = listOf(p.copy(pingMeasurement = baseMeasurement.copy(measuredAtMs = Long.MAX_VALUE))),
        )
        val validFix = mapOf(
            p.id to PingProbeResult(
                delayMs = 70L,
                measurement = baseMeasurement.copy(measuredAtMs = 28_000L, hy2ViaXray = false),
            ),
        )
        val fixed = SubscriptionManager.applyPingResults(corruptedOld, validFix, tested, expectedHy2ViaXray = false, nowMs = 30_000L)
        assertEquals(70L, fixed.profiles.single().latencyMs)
        assertEquals(28_000L, fixed.profiles.single().pingMeasurement?.measuredAtMs)
    }

    @Test fun subscriptionRefreshRetainsPingOnlyForUnchangedConfiguration() {
        val empty = LibraryState(emptyList(), emptyList(), null)
        val fetched = FetchedSubscription("", SubscriptionInfo(url = "https://example.org/sub"))
        val raw = makeProfile("hy2://pass@example.org:443", 0)
        val added = SubscriptionManager.upsertUrlSubscription(empty, fetched, listOf(raw)).first
        val p = added.profiles.single()
        val measurement = PingMeasurement(1_000, PingNetworkType.ETHERNET)
        val verified = p.copy(latencyMs = 50, pingStatus = PingStatus.REACHABLE, pingMeasurement = measurement, isFavorite = true)
        val state = added.copy(profiles = listOf(verified))
        val renamed = SubscriptionManager.upsertUrlSubscription(state, fetched, listOf(raw.copy(name = "Renamed"))).first
        assertEquals(measurement, renamed.profiles.single().pingMeasurement)
        val changedCfg = JSONObject(raw.configJson).put("auth", "other-pass").toString()
        val changed = SubscriptionManager.upsertUrlSubscription(state, fetched, listOf(raw.copy(configJson = changedCfg))).first
        assertEquals(p.id, changed.profiles.single().id)
        assertTrue(changed.profiles.single().isFavorite)
        assertNull(changed.profiles.single().pingMeasurement)
        assertNull(changed.profiles.single().latencyMs)
        assertEquals(PingStatus.UNTESTED, changed.profiles.single().pingStatus)

        // Непригодный конфиг не заменяет рабочую группу и не добавляется вручную.
        val untouched = SubscriptionManager.upsertUrlSubscription(state, fetched, listOf(raw.copy(configJson = "{}"))).first
        assertEquals(state, untouched)
        val (manualAfterBroken, manualAdded, _) = SubscriptionManager.addManualKeys(state, listOf(raw.copy(configJson = "{}")))
        assertEquals(state, manualAfterBroken)
        assertEquals(0, manualAdded)
    }

    @Test
    fun renamedProfileSurvivesManualAndBackgroundRefreshAndReload() {
        val url = "https://sub.example/list"
        val p1 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Provider-1", 0)
        val p2 = makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Provider-2", 1)

        var state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L)),
            listOf(p1, p2),
        ).first

        val p1Id = state.profiles.first { it.name == "Provider-1" }.id
        val p2Id = state.profiles.first { it.name == "Provider-2" }.id
        state = SubscriptionManager.renameProfile(state, p1Id, "My Custom Node")
        state = SubscriptionManager.toggleProfileFavorite(state, p1Id)
        val digestBefore = state.profiles.first { it.id == p1Id }.connectionConfigDigest(hy2ViaXray = true)

        // Повторное открытие через сериализацию
        val reloadedProfiles = LibraryJsonCodec.parseProfiles(LibraryJsonCodec.serializeProfiles(state.profiles))
        state = state.copy(profiles = reloadedProfiles)

        // Обновление поставщиком (ручное) с новыми названиями обоих профилей и перестановкой
        val p1FromProvider = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Provider-1-v2", 1)
        val p2FromProvider = makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Provider-2-v2", 0)
        val (afterManual, updated) = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 200L)),
            listOf(p2FromProvider, p1FromProvider),
        )
        assertTrue(updated)
        val p1AfterManual = afterManual.profiles.first { it.id == p1Id }
        val p2AfterManual = afterManual.profiles.first { it.id == p2Id }
        assertEquals("My Custom Node", p1AfterManual.name)
        assertEquals("Provider-2-v2", p2AfterManual.name)
        assertTrue(p1AfterManual.isFavorite)
        assertEquals(1, p1AfterManual.originalOrder)
        assertEquals(0, p2AfterManual.originalOrder)
        assertEquals(digestBefore, p1AfterManual.connectionConfigDigest(hy2ViaXray = true))

        // Фоновое обновление (refreshExisting) и повторное чтение
        val p1FromProvider3 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Provider-1-v3", 0)
        val p2FromProvider3 = makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#Provider-2-v3", 1)
        val afterBackground = SubscriptionManager.refreshExisting(
            afterManual,
            afterManual.subscriptions.single(),
            FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 300L)),
            listOf(p1FromProvider3, p2FromProvider3),
        )!!
        val persisted = LibraryJsonCodec.parseProfiles(LibraryJsonCodec.serializeProfiles(afterBackground.profiles))
        assertEquals("My Custom Node", persisted.first { it.id == p1Id }.name)
        assertTrue(persisted.first { it.id == p1Id }.customName)
        assertEquals("Provider-2-v3", persisted.first { it.id == p2Id }.name)
        assertFalse(persisted.first { it.id == p2Id }.customName)
    }

    @Test
    fun customProfileName_isScopedToGroupAndDuplicateOccurrence_andResetsPingOnConfigChange() {
        val urlA = "https://group-a.example/sub"
        val urlB = "https://group-b.example/sub"
        val uri1 = "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?security=tls#Node"
        val uri2 = "vless://22222222-2222-2222-2222-222222222222@198.51.100.20:443?security=tls#Other"

        var state = LibraryState(emptyList(), emptyList(), null)
        // Группа A содержит два дубля uri1 (occ=0 и occ=1) + uri2
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = urlA, title = "Group A", lastUpdatedMs = 10L)),
            listOf(makeProfile(uri1, 0), makeProfile(uri1, 1), makeProfile(uri2, 2)),
        ).first
        // Группа B содержит такой же uri1
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = urlB, title = "Group B", lastUpdatedMs = 10L)),
            listOf(makeProfile(uri1, 0)),
        ).first

        val subAId = state.subscriptions.first { it.url == urlA }.id
        val subBId = state.subscriptions.first { it.url == urlB }.id
        val subAProfiles = state.profiles.filter { it.subscriptionId == subAId }
        val subADup0 = subAProfiles[0]
        val subADup1 = subAProfiles[1]
        val subBNode = state.profiles.first { it.subscriptionId == subBId }

        // Переименовываем только второй дубль в группе A и выбираем его
        state = SubscriptionManager.renameProfile(state, subADup1.id, "Custom Dup #2")
        state = state.copy(selectedProfileId = subADup1.id)

        // Обновляем обе группы новыми именами от поставщика и перестановкой
        val uri1New = "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?security=tls#ProviderNew"
        val uri2New = "vless://22222222-2222-2222-2222-222222222222@198.51.100.20:443?security=tls#OtherNew"
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = urlA, title = "Group A v2", lastUpdatedMs = 20L)),
            listOf(makeProfile(uri2New, 0), makeProfile(uri1New, 1), makeProfile(uri1New, 2)),
        ).first
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = urlB, title = "Group B v2", lastUpdatedMs = 20L)),
            listOf(makeProfile(uri1New, 0)),
        ).first

        val afterA0 = state.profiles.first { it.id == subADup0.id }
        val afterA1 = state.profiles.first { it.id == subADup1.id }
        val afterB = state.profiles.first { it.id == subBNode.id }
        assertEquals("ProviderNew", afterA0.name)
        assertFalse(afterA0.customName)
        assertEquals("Custom Dup #2", afterA1.name)
        assertTrue(afterA1.customName)
        assertEquals("ProviderNew", afterB.name)
        assertFalse(afterB.customName)
        assertEquals(subADup1.id, state.selectedProfileId)
        assertEquals("Group A v2", state.subscriptions.first { it.id == subAId }.name)

        // Изменение конфигурации сбрасывает несовместимый пинг, но сохраняет пользовательское имя
        val measured = PingMeasurement(5_000L, PingNetworkType.WIFI)
        state = state.copy(
            profiles = state.profiles.map {
                if (it.id == subADup1.id) it.copy(latencyMs = 35L, pingStatus = PingStatus.REACHABLE, pingMeasurement = measured)
                else it
            },
        )
        val baseProfile = makeProfile(uri1New, 1)
        val changedConfig = makeProfile(uri1New.replace(":443", ":8443"), 1).copy(dedupKey = baseProfile.dedupKey)
        state = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = urlA, title = "Group A v3", lastUpdatedMs = 30L)),
            listOf(makeProfile(uri1New, 0), changedConfig),
        ).first
        val afterConfigChange = state.profiles.first { it.id == subADup1.id }
        assertEquals("Custom Dup #2", afterConfigChange.name)
        assertTrue(afterConfigChange.customName)
        assertNull(afterConfigChange.latencyMs)
        assertNull(afterConfigChange.pingMeasurement)
        assertEquals(PingStatus.UNTESTED, afterConfigChange.pingStatus)
    }

    @Test
    fun renameWriteFailureLeavesPersistedLibraryUnchanged() {
        val dir = java.nio.file.Files.createTempDirectory("ns-rename-fail").toFile()
        val noBackup = java.nio.file.Files.createTempDirectory("ns-rename-nb").toFile()
        try {
            val url = "https://write-fail.example/sub"
            val p = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.30:443?security=tls#Original", 0)
            var failWrites = false
            val ops = object : LibraryFileOps {
                override fun writeText(file: java.io.File, content: String) {
                    if (failWrites) throw java.io.IOException("disk full")
                    RealLibraryFileOps.writeText(file, content)
                }
                override fun moveAtomic(from: java.io.File, to: java.io.File) = RealLibraryFileOps.moveAtomic(from, to)
                override fun delete(file: java.io.File): Boolean = RealLibraryFileOps.delete(file)
            }
            val store = LibraryFileStore(ops)
            val initial = store.editLibrary(dir, noBackup) { state ->
                SubscriptionManager.upsertUrlSubscription(
                    state,
                    FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 10L)),
                    listOf(p),
                ).first
            }
            val targetId = initial.after.profiles.single().id

            failWrites = true
            var failed = false
            try {
                store.editLibrary(dir, noBackup) { state ->
                    SubscriptionManager.renameProfile(state, targetId, "Should Not Save")
                }
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue(failed)
            failWrites = false
            val (_, reloadedProfiles, _) = store.readLibrary(dir, noBackup)
            assertEquals("Original", reloadedProfiles.single().name)
            assertFalse(reloadedProfiles.single().customName)
        } finally {
            dir.deleteRecursively()
            noBackup.deleteRecursively()
        }
    }

    @Test
    fun refreshExisting_rejectsEmptyProfilesAndChangedResetGeneration() {
        val url = "https://example.test/sub"
        val fetched1 = FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 100L))
        val p1 = makeProfile("vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443?security=tls#Old", 0)
        val state = SubscriptionManager.upsertUrlSubscription(LibraryState(emptyList(), emptyList(), null), fetched1, listOf(p1)).first
        val group = state.subscriptions.single()

        val fetched2 = FetchedSubscription("", SubscriptionInfo(url = url, title = "Sub", lastUpdatedMs = 200L))
        val p2 = makeProfile("vless://22222222-2222-2222-2222-222222222222@198.51.100.2:443?security=tls#New", 0)

        // Пустой результат не заменяет рабочую группу
        assertNull(SubscriptionManager.refreshExisting(state, group, fetched2, emptyList()))

        // Новая библиотека с тем же ID/URL/lastUpdatedMs, но новым adaptiveResetGeneration
        assertNull(
            SubscriptionManager.refreshExisting(
                state = state,
                original = group,
                fetched = fetched2,
                profiles = listOf(p2),
                expectedResetGeneration = 1L,
                currentResetGeneration = 2L,
            ),
        )

        // При совпадении поколения обновление применяется
        val ok = SubscriptionManager.refreshExisting(
            state = state,
            original = group,
            fetched = fetched2,
            profiles = listOf(p2),
            expectedResetGeneration = 2L,
            currentResetGeneration = 2L,
        )
        assertEquals("New", ok?.profiles?.single()?.name)
    }

    @Test
    fun d16_remarksOnlyChangePreservesCompatiblePingAndDigestWhileRealConfigChangeInvalidatesIt() {
        val subUrl = "https://xray-json.example/sub"
        val jsonV1 = """{"remarks":"Provider-V1","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.50","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""
        val jsonV2RemarksOnly = """{"remarks":"Provider-V2-Renamed","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.50","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""
        val jsonV3RealChange = """{"remarks":"Provider-V2-Renamed","outbounds":[{"tag":"main","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.50","port":8443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}"""

        val p1 = com.mirage.vpn.parser.SubscriptionParser.parse(jsonV1).single()
        var state = SubscriptionManager.upsertUrlSubscription(
            LibraryState(emptyList(), emptyList(), null),
            FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Xray", lastUpdatedMs = 100L)),
            listOf(p1),
        ).first

        val orig = state.profiles.single()
        val measurement = PingMeasurement(10_000L, PingNetworkType.WIFI, PingEngine.XRAY, null, PingMethod.URL_TEST)
        state = state.copy(
            profiles = listOf(orig.copy(latencyMs = 42L, pingStatus = PingStatus.REACHABLE, pingMeasurement = measurement, isFavorite = true)),
        )
        state = SubscriptionManager.renameProfile(state, orig.id, "My Xray Custom")
        val digestBefore = state.profiles.single().connectionConfigDigest(hy2ViaXray = true)

        // 1. Изменение только декоративного поля remarks сохраняет ID, customName, favorite, пинг и digest.
        val p2 = com.mirage.vpn.parser.SubscriptionParser.parse(jsonV2RemarksOnly).single()
        val afterRemarks = SubscriptionManager.upsertUrlSubscription(
            state,
            FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Xray", lastUpdatedMs = 200L)),
            listOf(p2),
        ).first
        val pAfterRemarks = afterRemarks.profiles.single()
        assertEquals(orig.id, pAfterRemarks.id)
        assertEquals("My Xray Custom", pAfterRemarks.name)
        assertTrue(pAfterRemarks.customName)
        assertTrue(pAfterRemarks.isFavorite)
        assertEquals("D16: remarks-only change must preserve latencyMs", 42L, pAfterRemarks.latencyMs)
        assertEquals(PingStatus.REACHABLE, pAfterRemarks.pingStatus)
        assertEquals(measurement, pAfterRemarks.pingMeasurement)
        assertEquals(digestBefore, pAfterRemarks.connectionConfigDigest(hy2ViaXray = true))

        // 2. Существенное изменение конфигурации с тем же ID сбрасывает старый пинг и меняет digest.
        val p3SameDedup = com.mirage.vpn.parser.SubscriptionParser.parse(jsonV3RealChange).single().copy(dedupKey = orig.dedupKey)
        val afterRealChange = SubscriptionManager.upsertUrlSubscription(
            afterRemarks,
            FetchedSubscription("", SubscriptionInfo(url = subUrl, title = "Xray", lastUpdatedMs = 300L)),
            listOf(p3SameDedup),
        ).first
        val pAfterRealChange = afterRealChange.profiles.single()
        assertEquals(orig.id, pAfterRealChange.id)
        assertNull(pAfterRealChange.latencyMs)
        assertEquals(PingStatus.UNTESTED, pAfterRealChange.pingStatus)
        assertNull(pAfterRealChange.pingMeasurement)
        assertFalse(digestBefore == pAfterRealChange.connectionConfigDigest(hy2ViaXray = true))
    }
}
