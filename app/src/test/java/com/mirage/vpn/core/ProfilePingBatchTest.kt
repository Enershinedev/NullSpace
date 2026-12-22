package com.mirage.vpn.core

import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfilePingBatchTest {
    private fun profile(index: Int, native: Boolean = false) = VpnProfile(
        id = index.toString(), name = "Test $index",
        protocol = if (native) ProfileProtocol.HYSTERIA2 else ProfileProtocol.VLESS,
        address = "example.test", port = 443, rawUri = "", configJson = "{}",
    )

    @Test fun invalidConfigSkipsBothProbeLanes() = runBlocking {
        val input = profile(1)
        val result = runProfilePingBatch(
            listOf(input), 1, { false },
            prepare = { throw ProfileConfigException("Invalid fixture") },
            probeNative = { error("Unexpected native probe") },
            probeXray = { error("Unexpected Xray probe") },
            failure = { _, error -> profilePingFailure(error) },
            onProfileStarting = {}, onBatchResult = {},
        ).getValue(input.id)
        assertNull(result.delayMs)
        assertEquals(PingFailure.CONFIG_ERROR, result.failure)
    }

    @Test fun xrayBatchesContinueWhileNativeSlotsAreBusyAndResultsKeepTheirIds() = runBlocking {
        withTimeout(3_000) {
            val nativeRelease = CompletableDeferred<Unit>()
            val allNativeSlotsBusy = CompletableDeferred<Unit>()
            val firstXrayBatch = CompletableDeferred<Unit>()
            val inputs = (0 until 60).map { profile(it, native = it < 24) }
            val xraySizes = mutableListOf<Int>()
            val publications = mutableListOf<Map<String, PingProbeResult>>()
            var nativeActive = 0
            var peakNative = 0
            val batch = async {
                runProfilePingBatch(
                    profiles = inputs,
                    nativeWorkerCount = 3,
                    isDirectNative = { it.protocol == ProfileProtocol.HYSTERIA2 },
                    prepare = { EnginePlan(it.id, nativeHy2 = it.id == "24") },
                    probeNative = {
                        nativeActive++
                        peakNative = maxOf(peakNative, nativeActive)
                        if (nativeActive == 3) allNativeSlotsBusy.complete(Unit)
                        try {
                            nativeRelease.await()
                            PingProbeResult(it.id.toLong())
                        } finally {
                            nativeActive--
                        }
                    },
                    probeXray = { prepared ->
                        xraySizes.add(prepared.size)
                        firstXrayBatch.complete(Unit)
                        prepared.map { PingProbeResult(it.config.toLong()) }
                    },
                    failure = { _, error -> throw error },
                    onProfileStarting = {},
                    onBatchResult = { publications.add(it) },
                )
            }
            allNativeSlotsBusy.await()
            firstXrayBatch.await()
            assertEquals(3, nativeActive)
            nativeRelease.complete(Unit)
            val results = batch.await()
            assertEquals(List(7) { 5 }, xraySizes)
            assertEquals(3, peakNative)
            assertEquals(0, nativeActive)
            assertEquals(inputs.associate { it.id to PingProbeResult(it.id.toLong()) }, results)
            assertEquals(60, publications.sumOf { it.size })
            assertTrue(publications.size < inputs.size)
        }
    }

    @Test fun cancellationWaitsForWorkersAndPublishesNoLateResults() = runBlocking {
        withTimeout(3_000) {
            val nativeStarted = CompletableDeferred<Unit>()
            val xrayStarted = CompletableDeferred<Unit>()
            var cleanedUp = false
            val task = async {
                runProfilePingBatch(
                    profiles = listOf(profile(0, native = true), profile(1)),
                    nativeWorkerCount = 1,
                    isDirectNative = { it.protocol == ProfileProtocol.HYSTERIA2 },
                    prepare = { EnginePlan(it.configJson, nativeHy2 = false) },
                    probeNative = {
                        nativeStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cleanedUp = true
                        }
                    },
                    probeXray = {
                        xrayStarted.complete(Unit)
                        awaitCancellation()
                    },
                    failure = { _, error -> throw error },
                    onProfileStarting = {},
                    onBatchResult = { fail("Unexpected results after cancellation") },
                )
            }
            nativeStarted.await()
            xrayStarted.await()
            task.cancelAndJoin()
            assertTrue(cleanedUp)
        }
    }

    @Test fun xrayCodecPreservesBatchPositionsAndRejectsMismatchedCounts() {
        val targets = listOf(XrayPingTarget("first", "a"), XrayPingTarget("second", "b"))
        val payload = XrayInvokeCodec.buildPingPayload(targets, 4, "https://example.test")
        val configs = payload.getJSONArray("configs")
        assertEquals("first", configs.getJSONObject(0).getString("xrayJson"))
        assertEquals("b", configs.getJSONObject(1).getString("outboundTag"))
        val failed = JSONObject().put("success", false).put("error", "unreachable")
        val success = JSONObject().put("success", true).put("delay", 45)
        val data = JSONObject().put("results", JSONArray().put(failed).put(success))
        assertEquals(listOf(PingProbeResult(null, "unreachable"), PingProbeResult(45)), XrayInvokeCodec.parsePingResults(data, 2))
        assertThrows(IllegalArgumentException::class.java) { XrayInvokeCodec.parsePingResults(data, 3) }
        assertThrows(IllegalArgumentException::class.java) {
            XrayInvokeCodec.buildPingPayload(List(6) { targets.first() }, 4, "https://example.test")
        }
    }

    @Test fun largeListsUseOneXrayCallPerFiveProfiles() = runBlocking {
        for (size in listOf(50, 200, 500)) {
            var calls = 0
            val results = runProfilePingBatch(
                profiles = (0 until size).map { profile(it) },
                nativeWorkerCount = 3,
                isDirectNative = { false },
                prepare = { EnginePlan(it.id, nativeHy2 = false) },
                probeNative = { error("Unexpected native probe") },
                probeXray = { batch ->
                    calls++
                    batch.map { PingProbeResult(it.config.toLong()) }
                },
                failure = { _, error -> throw error },
                onProfileStarting = {},
                onBatchResult = {},
            )
            assertEquals(size / 5, calls)
            assertEquals(size, results.size)
            assertEquals((size - 1).toLong(), results[(size - 1).toString()]?.delayMs)
        }
    }

    @Test fun failedNativeBatchRetriesEachTargetOnceAndPreservesPositions() = runBlocking {
        val targets = listOf(XrayPingTarget("1", "proxy"), XrayPingTarget("2", "proxy"))
        val calls = mutableListOf<List<XrayPingTarget>>()
        var fallbackCount = 0
        val results = pingWithSingleFallback(targets, ping = { batch ->
            calls.add(batch)
            when {
                batch.size == 2 -> Result.failure(IllegalArgumentException("Invalid batch"))
                batch.single().config == "1" -> Result.success(listOf(PingProbeResult(12)))
                else -> Result.failure(IllegalStateException("unavailable"))
            }
        }, onBatchFailure = { fallbackCount++ })
        assertEquals(1, fallbackCount)
        assertEquals(listOf(targets, listOf(targets[0]), listOf(targets[1])), calls)
        assertEquals(listOf(PingProbeResult(12), PingProbeResult(null, "unavailable")), results)
    }

    @Test fun threeBatchesFirstFinishedSecondInFlightThirdNotStartedCancelIgnoresLateSecond() = runBlocking {
        withTimeout(3_000) {
            val inputs = (0 until 15).map { profile(it) }
            val batch1Published = CompletableDeferred<Unit>()
            val batch2Started = CompletableDeferred<Unit>()
            val allowLateBatch2Return = CompletableDeferred<Unit>()
            val published = mutableListOf<Map<String, PingProbeResult>>()
            var batch3Started = false

            val task = async {
                runProfilePingBatch(
                    profiles = inputs,
                    nativeWorkerCount = 1,
                    isDirectNative = { false },
                    prepare = { EnginePlan(it.id, nativeHy2 = false) },
                    probeNative = { error("Unexpected native probe") },
                    probeXray = { batch ->
                        val firstId = batch.first().profile.id.toInt()
                        when {
                            firstId == 0 -> batch.map { PingProbeResult(20L + it.profile.id.toLong()) }
                            firstId == 5 -> {
                                batch2Started.complete(Unit)
                                try {
                                    allowLateBatch2Return.await()
                                } finally {
                                    // late native return after cancel must not publish
                                }
                                batch.map { PingProbeResult(99L) }
                            }
                            else -> {
                                batch3Started = true
                                batch.map { PingProbeResult(150L) }
                            }
                        }
                    },
                    failure = { _, error -> throw error },
                    onProfileStarting = {},
                    onBatchResult = { results ->
                        published.add(results)
                        if (results.keys.containsAll((0 until 5).map { it.toString() })) {
                            batch1Published.complete(Unit)
                        }
                    },
                    coalesceWindowMs = 0L,
                )
            }

            batch1Published.await()
            batch2Started.await()
            task.cancel()
            allowLateBatch2Return.complete(Unit)
            task.join()

            assertFalse(batch3Started)
            val allPublishedIds = published.flatMap { it.keys }.toSet()
            assertEquals((0 until 5).map { it.toString() }.toSet(), allPublishedIds)
        }
    }
}
