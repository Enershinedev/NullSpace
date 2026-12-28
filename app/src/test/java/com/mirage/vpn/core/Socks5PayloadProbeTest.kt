package com.mirage.vpn.core

import com.mirage.vpn.BuildConfig
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.vpn.adaptive.AdaptiveRuntimeFeatures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * E6 unit verification for `Socks5Client.httpGet(..., followRedirects = false)` and 64 KiB payload probe:
 * - Full 64 KiB uncompressed body with SHA-256 verification (30/30 healthy, 0 false positives).
 * - Truncation / cutoff after 16 KiB (30/30 detections).
 * - 302 redirect rejected when `followRedirects = false` with 0 requests to `Location`, while
 *   default `followRedirects = true` remains preserved for existing callers.
 * - Slow transfer timeout, missing Content-Length (both full and truncated), and wrong body SHA-256.
 */
class Socks5PayloadProbeTest {

    private enum class PayloadOutcome {
        FULL_OK,
        REDIRECT_REJECTED,
        TRUNCATED_OR_EOF,
        TIMEOUT,
        WRONG_BODY,
        HTTP_ERROR,
    }

    private companion object {
        const val PAYLOAD_SIZE = 65_536
        const val CUTOFF_SIZE = 16_384
        val EXPECTED_BODY = ByteArray(PAYLOAD_SIZE) { i -> ((i * 31 + 17) and 0xFF).toByte() }
        val EXPECTED_SHA256 = sha256Hex(EXPECTED_BODY)
        val WRONG_BODY = ByteArray(PAYLOAD_SIZE) { i -> ((i * 31 + 18) and 0xFF).toByte() }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setPayloadProbeLabForTest(false)
    }

    private fun classifyProbe(
        url: String,
        creds: SocksCredentials,
        timeoutMs: Int = 8_000,
    ): PayloadOutcome {
        val resp = try {
            Socks5Client.httpGet(
                rawUrl = url,
                creds = creds,
                timeoutMs = timeoutMs,
                maxBodyBytes = PAYLOAD_SIZE,
                statusOnly = false,
                followRedirects = false,
            )
        } catch (_: SocketTimeoutException) {
            return PayloadOutcome.TIMEOUT
        } catch (_: EOFException) {
            return PayloadOutcome.TRUNCATED_OR_EOF
        }
        return when {
            resp.statusCode in listOf(301, 302, 303, 307, 308) -> PayloadOutcome.REDIRECT_REJECTED
            resp.statusCode != 200 -> PayloadOutcome.HTTP_ERROR
            resp.body.size != PAYLOAD_SIZE -> PayloadOutcome.TRUNCATED_OR_EOF
            sha256Hex(resp.body) != EXPECTED_SHA256 -> PayloadOutcome.WRONG_BODY
            else -> PayloadOutcome.FULL_OK
        }
    }

    @Test
    fun payloadProbeFlagIsOffByDefaultAndCoversAllSixE6Scenarios() {
        assertFalse(AdaptiveRuntimeFeatures.isPayloadProbeLabEnabled)
        AdaptiveRuntimeFeatures.setPayloadProbeLabForTest(true)
        assertEquals(BuildConfig.DEBUG, AdaptiveRuntimeFeatures.isPayloadProbeLabEnabled)

        val redirectTargetHits = AtomicInteger(0)
        val socksAuthHits = AtomicInteger(0)

        LocalPayloadStand(
            redirectTargetHits = redirectTargetHits,
            socksAuthHits = socksAuthHits,
        ).use { stand ->
            val creds = stand.creds
            val base = "http://127.0.0.1:${stand.httpPort}"

            // 1. Healthy 64 KiB body: 30/30 FULL_OK, 0 false positives.
            var healthyOk = 0
            repeat(30) {
                if (classifyProbe("$base/body-65536", creds) == PayloadOutcome.FULL_OK) {
                    healthyOk++
                }
            }
            assertEquals(30, healthyOk)

            // 2. Cutoff after 16 KiB: 30/30 TRUNCATED_OR_EOF detections.
            var cutoffDetected = 0
            repeat(30) {
                if (classifyProbe("$base/cutoff-16k", creds) == PayloadOutcome.TRUNCATED_OR_EOF) {
                    cutoffDetected++
                }
            }
            assertEquals(30, cutoffDetected)

            // 3. 302 redirect: rejected when followRedirects=false, 0 hits on redirect target.
            assertEquals(PayloadOutcome.REDIRECT_REJECTED, classifyProbe("$base/redirect-302", creds))
            assertEquals(0, redirectTargetHits.get())

            // Existing default followRedirects=true still follows redirects.
            val followed = Socks5Client.httpGet(
                rawUrl = "$base/redirect-302",
                creds = creds,
                timeoutMs = 4_000,
                maxBodyBytes = PAYLOAD_SIZE,
                statusOnly = false,
            )
            assertEquals(200, followed.statusCode)
            assertEquals(1, redirectTargetHits.get())
            assertEquals(EXPECTED_SHA256, sha256Hex(followed.body))

            // 4. Slow transfer exceeding timeout.
            assertEquals(PayloadOutcome.TIMEOUT, classifyProbe("$base/slow-stall", creds, timeoutMs = 400))

            // 5. Missing Content-Length: full 64 KiB passes, truncated 16 KiB fails.
            assertEquals(PayloadOutcome.FULL_OK, classifyProbe("$base/no-cl-full", creds))
            assertEquals(PayloadOutcome.TRUNCATED_OR_EOF, classifyProbe("$base/no-cl-16k", creds))

            // 6. Wrong body with same 64 KiB length fails SHA-256 check.
            assertEquals(PayloadOutcome.WRONG_BODY, classifyProbe("$base/wrong-body", creds))

            // Every request went through authenticated SOCKS5 (zero direct requests).
            assertTrue("Expected all requests via authenticated SOCKS5", socksAuthHits.get() >= 65)
        }
    }

    private class LocalPayloadStand(
        private val redirectTargetHits: AtomicInteger,
        private val socksAuthHits: AtomicInteger,
    ) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val httpServer = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val socksServer = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val httpPort: Int = httpServer.localPort
        val creds: SocksCredentials = SocksCredentials.generate(socksServer.localPort)

        @Volatile
        private var closed = false

        init {
            executor.execute { acceptLoop(httpServer, ::handleHttp) }
            executor.execute { acceptLoop(socksServer, ::handleSocks) }
        }

        private fun acceptLoop(server: ServerSocket, handler: (Socket) -> Unit) {
            while (!closed) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                executor.execute { handler(client) }
            }
        }

        private fun handleHttp(sock: Socket) {
            try {
                sock.use { s ->
                    s.soTimeout = 3_000
                    val inp = s.getInputStream()
                    val reqBuf = StringBuilder()
                    while (!reqBuf.endsWith("\r\n\r\n")) {
                        val b = inp.read()
                        if (b == -1) return
                        reqBuf.append(b.toChar())
                    }
                    val path = reqBuf.toString().lineSequence().firstOrNull()
                        ?.split(" ")?.getOrNull(1).orEmpty()
                    val out = s.getOutputStream()
                    when (path) {
                        "/body-65536" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY)
                            out.flush()
                        }
                        "/cutoff-16k" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY, 0, CUTOFF_SIZE)
                            out.flush()
                        }
                        "/redirect-302" -> {
                            out.write(
                                ("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$httpPort/redirect-target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.flush()
                        }
                        "/redirect-target" -> {
                            redirectTargetHits.incrementAndGet()
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY)
                            out.flush()
                        }
                        "/slow-stall" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY, 0, 1024)
                            out.flush()
                            try {
                                Thread.sleep(1_200)
                            } catch (_: InterruptedException) {
                                // Closing stand.
                            }
                        }
                        "/no-cl-full" -> {
                            out.write(
                                "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n"
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY)
                            out.flush()
                        }
                        "/no-cl-16k" -> {
                            out.write(
                                "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n"
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(EXPECTED_BODY, 0, CUTOFF_SIZE)
                            out.flush()
                        }
                        "/wrong-body" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.write(WRONG_BODY)
                            out.flush()
                        }
                        else -> {
                            out.write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(StandardCharsets.ISO_8859_1),
                            )
                            out.flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // Expected on client timeout / abrupt close.
            }
        }

        private fun handleSocks(client: Socket) {
            try {
                client.use { c ->
                    c.soTimeout = 5_000
                    val inp = DataInputStream(c.getInputStream())
                    val out = c.getOutputStream()

                    val ver = inp.readUnsignedByte()
                    val nMethods = inp.readUnsignedByte()
                    val methods = ByteArray(nMethods)
                    inp.readFully(methods)
                    if (ver != 0x05 || 0x02.toByte() !in methods) return
                    out.write(byteArrayOf(0x05, 0x02))
                    out.flush()

                    val authVer = inp.readUnsignedByte()
                    val uLen = inp.readUnsignedByte()
                    val uBytes = ByteArray(uLen).also { inp.readFully(it) }
                    val pLen = inp.readUnsignedByte()
                    val pBytes = ByteArray(pLen).also { inp.readFully(it) }
                    val user = String(uBytes, StandardCharsets.UTF_8)
                    val pass = String(pBytes, StandardCharsets.UTF_8)
                    if (authVer != 0x01 || user != creds.username || pass != creds.password) {
                        out.write(byteArrayOf(0x01, 0x01))
                        out.flush()
                        return
                    }
                    socksAuthHits.incrementAndGet()
                    out.write(byteArrayOf(0x01, 0x00))
                    out.flush()

                    val rVer = inp.readUnsignedByte()
                    val cmd = inp.readUnsignedByte()
                    inp.readUnsignedByte() // rsv
                    val atyp = inp.readUnsignedByte()
                    if (rVer != 0x05 || cmd != 0x01) return
                    val targetHost = when (atyp) {
                        0x01 -> {
                            val b = ByteArray(4).also { inp.readFully(it) }
                            InetAddress.getByAddress(b).hostAddress!!
                        }
                        0x03 -> {
                            val len = inp.readUnsignedByte()
                            val b = ByteArray(len).also { inp.readFully(it) }
                            String(b, StandardCharsets.UTF_8)
                        }
                        0x04 -> {
                            val b = ByteArray(16).also { inp.readFully(it) }
                            InetAddress.getByAddress(b).hostAddress!!
                        }
                        else -> return
                    }
                    val targetPort = inp.readUnsignedShort()
                    Socket(targetHost, targetPort).use { upstream ->
                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                        out.flush()

                        val upToClient = executor.submit {
                            runCatching {
                                upstream.getInputStream().copyTo(out)
                                out.flush()
                                c.shutdownOutput()
                            }
                        }
                        runCatching {
                            inp.copyTo(upstream.getOutputStream())
                            upstream.getOutputStream().flush()
                            upstream.shutdownOutput()
                        }
                        runCatching { upToClient.get() }
                    }
                }
            } catch (_: Exception) {
                // Expected on client timeout / abrupt close.
            }
        }

        override fun close() {
            closed = true
            runCatching { socksServer.close() }
            runCatching { httpServer.close() }
            executor.shutdownNow()
        }
    }
}
