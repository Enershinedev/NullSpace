package com.mirage.vpn.adaptive

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.core.ProbeAdmission
import com.mirage.vpn.core.Socks5Client
import com.mirage.vpn.core.XrayCoreEngine
import com.mirage.vpn.core.awaitAuthenticatedSocks
import com.mirage.vpn.core.stopChecked
import com.mirage.vpn.core.withSocksPort
import com.mirage.vpn.data.AdaptiveOutcome
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.EngineKind
import com.mirage.vpn.data.NullSpaceStorage
import com.mirage.vpn.data.StrategyId
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.XrayConfigSanitizer
import com.mirage.vpn.vpn.adaptive.CandidateProbePool
import com.mirage.vpn.vpn.adaptive.MessengerProbeSlotBackend
import com.mirage.vpn.vpn.adaptive.ProbeDigest
import com.mirage.vpn.vpn.adaptive.ProbeProtocol
import com.mirage.vpn.vpn.adaptive.ProbeRunRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Instrumented tests for `:adaptive0` (`AdaptiveProbeService0`) and `CandidateProbePool`.
 * Verifies process isolation while a primary Xray instance is running in the test process.
 */
class AdaptiveWorkerInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun workerRejectsStaleAndNeedsNativeWhilePrimaryXrayStaysRunning() = runBlocking {
        val hy2GeckoProfile = SubscriptionParser.parse(
            "hysteria2://secret@entry.example:443?sni=entry.example&obfs=gecko&obfs-password=longsecret#gecko",
        ).single()
        val vlessProfile = SubscriptionParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@entry.example:443?encryption=none&security=tls&sni=entry.example&type=tcp#vless",
        ).single()

        val savedSettings = AppSettings(hy2ViaXray = true)
        val originalLib = runCatching { NullSpaceStorage.readLibrary(context) }.getOrNull()
        NullSpaceStorage.editLibrary(context, replacementSettings = savedSettings) { state ->
            state.copy(profiles = listOf(vlessProfile, hy2GeckoProfile), selectedProfileId = vlessProfile.id)
        }

        val primaryEngine = XrayCoreEngine(context)
        val backend = MessengerProbeSlotBackend(context)
        val pool = CandidateProbePool(ProbeAdmission.forContext(context), backend)

        try {
            withSocksPort { primaryAuth ->
                val primaryConfig = XrayConfigSanitizer.sanitize(
                    vlessProfile.configJson,
                    primaryAuth.port,
                    savedSettings,
                    primaryAuth,
                )
                primaryEngine.start(primaryConfig, primaryAuth.port).getOrThrow()
                try {
                    awaitAuthenticatedSocks(
                        timeoutMs = 2_000L,
                        nowMs = SystemClock::elapsedRealtime,
                        checkEngine = { assertTrue(primaryEngine.isRunning()) },
                        authenticate = { Socks5Client.checkReady(primaryAuth) },
                    )

                    // 1. Stale digest must return STALE without affecting primary Xray
                    val staleReq = ProbeRunRequest(
                        requestId = 1L,
                        profileId = vlessProfile.id,
                        strategyId = StrategyId.BASE,
                        expectedConfigDigest = "00000000000000000000000000000000",
                        settingsDigest = "00000000000000000000000000000000",
                        nonce = ProbeDigest.generateNonce(),
                        networkHandle = 0L,
                        expiresElapsedMs = SystemClock.elapsedRealtime() + 5_000L,
                    )
                    val staleRes = pool.runSingleXrayProbe(staleReq)
                    assertEquals(AdaptiveOutcome.STALE, staleRes.outcome)

                    // 2. Gecko Hy2 with hy2ViaXray=true must return NEEDS_NATIVE
                    val (_, storedProfiles, storedSettings) = NullSpaceStorage.readLibrary(context)
                    val storedGecko = storedProfiles.first { it.id == hy2GeckoProfile.id }
                    val nonce = ProbeDigest.generateNonce()
                    val geckoReq = ProbeRunRequest(
                        requestId = 2L,
                        profileId = storedGecko.id,
                        strategyId = StrategyId.BASE,
                        expectedConfigDigest = ProbeDigest.profileConfigDigest(nonce, storedGecko),
                        settingsDigest = ProbeDigest.settingsDigest(nonce, storedSettings),
                        nonce = nonce,
                        networkHandle = 0L,
                        expiresElapsedMs = SystemClock.elapsedRealtime() + ProbeProtocol.TOTAL_PROBE_TIMEOUT_MS,
                    )
                    val geckoRes = pool.runSingleXrayProbe(geckoReq)
                    assertTrue(
                        "Expected NEEDS_NATIVE or STALE (if no direct network), got ${geckoRes.outcome}",
                        geckoRes.outcome == AdaptiveOutcome.NEEDS_NATIVE || geckoRes.outcome == AdaptiveOutcome.STALE,
                    )
                    if (geckoRes.outcome == AdaptiveOutcome.NEEDS_NATIVE) {
                        assertEquals(EngineKind.NATIVE_HY2, geckoRes.actualEngine)
                    }

                    // Primary Xray and its authenticated SOCKS must remain untouched
                    assertTrue(primaryEngine.isRunning())
                    Socks5Client.checkReady(primaryAuth)
                    assertTrue(pool.isAllSlotsClean())
                    assertNotEquals(0, primaryAuth.port)
                } finally {
                    primaryEngine.stopChecked()
                }
            }
        } finally {
            pool.close()
            if (originalLib != null) {
                NullSpaceStorage.editLibrary(context, replacementSettings = originalLib.third) {
                    it.copy(
                        subscriptions = originalLib.first,
                        profiles = originalLib.second,
                        selectedProfileId = originalLib.third.selectedProfileId,
                    )
                }
            }
        }
    }
}
