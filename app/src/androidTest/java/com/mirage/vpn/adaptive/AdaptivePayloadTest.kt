package com.mirage.vpn.adaptive

import com.mirage.vpn.core.Socks5Client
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
 * E6 instrumented test on arm64 for 64 KiB payload probe via authenticated SOCKS5:
 * - Substitutes `probe.example/body-65536` with a controlled local loopback stand.
 * - Uses `statusOnly = false, followRedirects = false, maxBodyBytes = 65536`, 8 s timeout,
 *   uncompressed fixed-size body with SHA-256 verification.
 * - Verifies >=29/30 detections on 16 KiB cutoff, <=1/30 false positives on healthy 64 KiB,
 *   0 redirects followed on 302, slow stall timeout, missing Content-Length, and wrong body.
 * - No public default target and no automatic switching.
 */
class AdaptivePayloadTest {

    private enum class PayloadResultClass {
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
        val EXPECTED_BODY = ByteArray(PAYLOAD_SIZE) { i -> ((i * 37 + 11) and 0xFF).toByte() }
        val EXPECTED_SHA256 = sha256Hex(EXPECTED_BODY)
        val WRONG_BODY = ByteArray(PAYLOAD_SIZE) { i -> ((i * 37 + 12) and 0xFF).toByte() }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @After
    fun tearDown() {
        AdaptiveRuntimeFeatures.setPayloadProbeLabForTest(false)
    }

    private fun runPayloadProbe(
        url: String,
        creds: SocksCredentials,
        timeoutMs: Int = 8_000,
    ): PayloadResultClass {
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
            return PayloadResultClass.TIMEOUT
        } catch (_: EOFException) {
            return PayloadResultClass.TRUNCATED_OR_EOF
        }
        return when {
            resp.statusCode in listOf(301, 302, 303, 307, 308) -> PayloadResultClass.REDIRECT_REJECTED
            resp.statusCode != 200 -> PayloadResultClass.HTTP_ERROR
            resp.body.size != PAYLOAD_SIZE -> PayloadResultClass.TRUNCATED_OR_EOF
            sha256Hex(resp.body) != EXPECTED_SHA256 -> PayloadResultClass.WRONG_BODY
            else -> PayloadResultClass.FULL_OK
        }
    }

    @Test
    fun payloadProbeDetects16kCutoffRejectsRedirectsAndVerifies64kSha256() {
        assertFalse(AdaptiveRuntimeFeatures.isPayloadProbeLabEnabled)
        AdaptiveRuntimeFeatures.setPayloadProbeLabForTest(true)

        val locationHits = AtomicInteger(0)
        val socksHits = AtomicInteger(0)

        LocalStand(locationHits, socksHits).use { stand ->
            val base = "http://127.0.0.1:${stand.httpPort}"
            val creds = stand.creds

            val healthyStats = mutableMapOf<PayloadResultClass, Int>()
            repeat(30) {
                val cls = runPayloadProbe("$base/body-65536", creds)
                healthyStats[cls] = (healthyStats[cls] ?: 0) + 1
            }
            val healthyOk = healthyStats[PayloadResultClass.FULL_OK] ?: 0
            assertTrue("Expected >=29/30 healthy FULL_OK, got $healthyStats", healthyOk >= 29)

            val cutoffStats = mutableMapOf<PayloadResultClass, Int>()
            repeat(30) {
                val cls = runPayloadProbe("$base/cutoff-16k", creds)
                cutoffStats[cls] = (cutoffStats[cls] ?: 0) + 1
            }
            val cutoffDetected = cutoffStats[PayloadResultClass.TRUNCATED_OR_EOF] ?: 0
            assertTrue("Expected >=29/30 cutoff detections, got $cutoffStats", cutoffDetected >= 29)

            assertEquals(PayloadResultClass.REDIRECT_REJECTED, runPayloadProbe("$base/redirect-302", creds))
            assertEquals("Zero requests must follow Location", 0, locationHits.get())
            assertEquals(PayloadResultClass.TIMEOUT, runPayloadProbe("$base/slow-stall", creds, timeoutMs = 400))
            assertEquals(PayloadResultClass.FULL_OK, runPayloadProbe("$base/no-cl-full", creds))
            assertEquals(PayloadResultClass.TRUNCATED_OR_EOF, runPayloadProbe("$base/no-cl-16k", creds))
            assertEquals(PayloadResultClass.WRONG_BODY, runPayloadProbe("$base/wrong-body", creds))
            assertTrue("All probes must use authenticated SOCKS5", socksHits.get() >= 65)
        }
    }

    private class LocalStand(
        private val locationHits: AtomicInteger,
        private val socksHits: AtomicInteger,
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
                    val req = StringBuilder()
                    while (!req.endsWith("\r\n\r\n")) {
                        val b = inp.read()
                        if (b == -1) return
                        req.append(b.toChar())
                    }
                    val path = req.toString().lineSequence().firstOrNull()?.split(" ")?.getOrNull(1).orEmpty()
                    val out = s.getOutputStream()
                    when (path) {
                        "/body-65536" -> {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(EXPECTED_BODY)
                            out.flush()
                        }
                        "/cutoff-16k" -> {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(EXPECTED_BODY, 0, CUTOFF_SIZE)
                            out.flush()
                        }
                        "/redirect-302" -> {
                            out.write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$httpPort/location-target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.flush()
                        }
                        "/location-target" -> {
                            locationHits.incrementAndGet()
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.flush()
                        }
                        "/slow-stall" -> {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(EXPECTED_BODY, 0, 1024)
                            out.flush()
                            try {
                                Thread.sleep(1_200)
                            } catch (_: InterruptedException) {
                                // Closing stand.
                            }
                        }
                        "/no-cl-full" -> {
                            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(EXPECTED_BODY)
                            out.flush()
                        }
                        "/no-cl-16k" -> {
                            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(EXPECTED_BODY, 0, CUTOFF_SIZE)
                            out.flush()
                        }
                        "/wrong-body" -> {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: $PAYLOAD_SIZE\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(WRONG_BODY)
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
                    val methods = ByteArray(nMethods).also { inp.readFully(it) }
                    if (ver != 0x05 || 0x02.toByte() !in methods) return
                    out.write(byteArrayOf(0x05, 0x02))
                    out.flush()

                    val authVer = inp.readUnsignedByte()
                    val u = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
                    val p = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
                    if (authVer != 0x01 || String(u, StandardCharsets.UTF_8) != creds.username || String(p, StandardCharsets.UTF_8) != creds.password) {
                        out.write(byteArrayOf(0x01, 0x01))
                        out.flush()
                        return
                    }
                    socksHits.incrementAndGet()
                    out.write(byteArrayOf(0x01, 0x00))
                    out.flush()

                    val rVer = inp.readUnsignedByte()
                    val cmd = inp.readUnsignedByte()
                    inp.readUnsignedByte()
                    val atyp = inp.readUnsignedByte()
                    if (rVer != 0x05 || cmd != 0x01) return
                    val targetHost = when (atyp) {
                        0x01 -> InetAddress.getByAddress(ByteArray(4).also { inp.readFully(it) }).hostAddress!!
                        0x03 -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }, StandardCharsets.UTF_8)
                        0x04 -> InetAddress.getByAddress(ByteArray(16).also { inp.readFully(it) }).hostAddress!!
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
