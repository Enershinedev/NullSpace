package com.mirage.vpn.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreContractTest {

    @Test
    fun buildRequest_containsApiVersionMethodAndPayload() {
        val payload = XrayInvokeCodec.buildXrayJsonPayload("{}")
        val raw = XrayInvokeCodec.buildRequest(method = "testXray", payload = payload, apiVersion = 3L)
        val parsed = JSONObject(raw)

        assertEquals(3L, parsed.getLong("apiVersion"))
        assertEquals("testXray", parsed.getString("method"))
        assertEquals("{}", parsed.getJSONObject("payload").getString("xrayJson"))
    }

    @Test
    fun parseResponse_extractsVersionOnSuccess() {
        val raw = """{"success":true,"data":{"version":"26.11.9"},"error":""}"""
        val result = XrayInvokeCodec.parseResponse(raw)

        assertTrue(result.isSuccess)
        assertEquals("26.11.9", result.getOrThrow().getString("version"))
    }

    @Test
    fun parseResponse_returnsFailureOnError() {
        val raw = """{"success":false,"data":null,"error":"bad json"}"""
        val result = XrayInvokeCodec.parseResponse(raw)

        assertTrue(result.isFailure)
        assertEquals("bad json", result.exceptionOrNull()?.message)
    }

    @Test
    fun buildMinimalSmokeConfig_hasSocksUdpTrueAndDirectOutbound() {
        val cfg = JSONObject(XrayInvokeCodec.buildMinimalSmokeConfig(10808))
        val inbound = cfg.getJSONArray("inbounds").getJSONObject(0)
        val settings = inbound.getJSONObject("settings")
        val outbound = cfg.getJSONArray("outbounds").getJSONObject(0)

        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(10808, inbound.getInt("port"))
        assertEquals("socks", inbound.getString("protocol"))
        assertTrue(settings.getBoolean("udp"))
        assertEquals("freedom", outbound.getString("protocol"))
        assertFalse(cfg.has("routing"))
    }

    @Test
    fun buildRequest_omitsPayloadWhenNullAndSupportsCoreLifecycleMethods() {
        for (method in listOf("xrayVersion", "stopXray", "getXrayState")) {
            val parsed = JSONObject(XrayInvokeCodec.buildRequest(method = method, payload = null, apiVersion = 3L))
            assertEquals(3L, parsed.getLong("apiVersion"))
            assertEquals(method, parsed.getString("method"))
            assertFalse(parsed.has("payload"))
        }
    }

    @Test
    fun parseResponse_handlesBlankErrorAndMissingData() {
        val blankError = XrayInvokeCodec.parseResponse("""{"success":false,"error":""}""")
        assertTrue(blankError.isFailure)
        assertEquals("Unknown libXray error", blankError.exceptionOrNull()?.message)

        val missingData = XrayInvokeCodec.parseResponse("""{"success":true}""")
        assertTrue(missingData.isSuccess)
        assertEquals(0, missingData.getOrThrow().length())
    }
}
