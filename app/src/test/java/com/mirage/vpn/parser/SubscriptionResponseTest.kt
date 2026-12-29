package com.mirage.vpn.parser

import com.mirage.vpn.data.SocksCredentials
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class SubscriptionResponseTest {
    private val body = "hy2://demo@example.org:443"

    private fun response(headers: String, tunnel: Boolean, payload: String = body): FetchedSubscription =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = DataInputStream(socket.getInputStream())
                    val out = socket.getOutputStream()
                    if (tunnel) {
                        check(input.readUnsignedByte() == 5)
                        input.skipNBytes(input.readUnsignedByte().toLong())
                        out.write(byteArrayOf(5, 2))
                        check(input.readUnsignedByte() == 1)
                        repeat(2) { input.skipNBytes(input.readUnsignedByte().toLong()) }
                        out.write(byteArrayOf(1, 0))
                        input.skipNBytes(4)
                        input.skipNBytes(input.readUnsignedByte() + 2L)
                        out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    }
                    val reader = input.bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { /* drain request */ }
                    out.write("HTTP/1.1 $headers\r\nConnection: close\r\n\r\n$payload".toByteArray())
                }
            }
            try {
                if (tunnel) SubscriptionFetcher.fetchViaSocks(
                    "http://example.org/", SocksCredentials(server.localPort, "u", "p"),
                ) else SubscriptionFetcher.fetchDirect("http://127.0.0.1:" + server.localPort)
            } finally {
                worker.join(3000)
            }
        }

    @Test fun neverCommitPartialOrUnchangedResponsesEvenWithAValidFirstServer() {
        for (tunnel in listOf(false, true)) {
            assertEquals(body, response("200 OK", tunnel).body)
            for (status in listOf("206 Partial Content", "304 Not Modified", "404 Not Found",
                "503 Unavailable", "200 OK\r\nContent-Range: bytes 0-25/500", "200 OK\r\nContent-Length: 500")) {
                assertTrue(status, runCatching { response(status, tunnel) }.isFailure)
            }
        }
    }

    @Test fun directAndTunnelReadSameUtf8Headers() {
        for (tunnel in listOf(false, true)) {
            val result = response("200 OK\r\naNNoUnce: Привет 🔔\r\nSUPPORT-url: https://example.org/help", tunnel)
            assertEquals("Привет 🔔", result.info.provider.announcement)
            assertEquals("https://example.org/help", result.info.provider.supportUrl)
        }
    }

    @Test fun conflictingLengthsMustNotCommitTheFirstValidServer() {
        for (tunnel in listOf(false, true)) {
            val result = runCatching {
                response("200 OK\r\nContent-Length: 500\r\nContent-Length: " + body.length, tunnel)
            }
            assertTrue("tunnel=$tunnel", result.isFailure)
        }
    }

    @Test fun onlyCompleteChunkedBodiesAreAccepted() {
        val headers = "200 OK\r\nTransfer-Encoding: chunked"
        val payload = body.length.toString(16) + "\r\n" + body + "\r\n0\r\n"
        assertEquals(body, response(headers, true, payload + "Checksum: ok\r\n\r\n").body)
        for (bad in listOf(headers + "\r\nContent-Length: 500", headers.replace("chunked", "unchunked"))) {
            assertTrue(runCatching { response(bad, true, payload + "\r\n") }.isFailure)
        }
        val tooMany = ("X-Note: " + "x".repeat(4096) + "\r\n").repeat(17)
        assertTrue(runCatching { response(headers, true, payload + tooMany + "\r\n") }.isFailure)
    }

    @Test fun malformedSocksFramingIsRejected() {
        assertThrows(IllegalStateException::class.java) { response("200 OK\r\nContent-Length: -1", true) }
        for (tail in listOf("oops\r\n0\r\n\r\n", "\r\n7fffffff\r\n")) {
            assertThrows(IllegalStateException::class.java) {
                response("200 OK\r\nTransfer-Encoding: chunked", true, "1\r\nx$tail")
            }
        }
    }
}
