package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class Socks5ClientTest {

    @Test
    fun httpGet_withPasswordAuth_succeedsFor204AndEnforcesLimit() {
        ServerSocket(0).use { server ->
            val port = server.localPort
            val ready = CountDownLatch(1)
            val seenTarget = StringBuilder()

            val srvThread = thread(isDaemon = true) {
                ready.countDown()
                repeat(2) { idx ->
                    server.accept().use { client ->
                        val inp = DataInputStream(client.getInputStream())
                        val out = client.getOutputStream()

                        val ver = inp.readUnsignedByte()
                        val nMethods = inp.readUnsignedByte()
                        val methods = ByteArray(nMethods)
                        inp.readFully(methods)
                        assertEquals(5, ver)
                        assertTrue(methods.contains(0x02))
                        out.write(byteArrayOf(0x05, 0x02))
                        out.flush()

                        val authVer = inp.readUnsignedByte()
                        assertEquals(1, authVer)
                        val uLen = inp.readUnsignedByte()
                        val uBytes = ByteArray(uLen).also { inp.readFully(it) }
                        val pLen = inp.readUnsignedByte()
                        val pBytes = ByteArray(pLen).also { inp.readFully(it) }
                        val user = String(uBytes, StandardCharsets.UTF_8)
                        val pass = String(pBytes, StandardCharsets.UTF_8)

                        if (user != "ns_u" || pass != "ns_p") {
                            out.write(byteArrayOf(0x01, 0x01))
                            out.flush()
                            return@use
                        }
                        out.write(byteArrayOf(0x01, 0x00))
                        out.flush()

                        val reqHead = ByteArray(4).also { inp.readFully(it) }
                        assertEquals(0x05, reqHead[0].toInt() and 0xFF)
                        assertEquals(0x01, reqHead[1].toInt() and 0xFF)
                        assertEquals(0x03, reqHead[3].toInt() and 0xFF)
                        val domLen = inp.readUnsignedByte()
                        val domBytes = ByteArray(domLen).also { inp.readFully(it) }
                        val targetPort = inp.readUnsignedShort()
                        if (idx == 0) {
                            seenTarget.append(String(domBytes, StandardCharsets.UTF_8)).append(':').append(targetPort)
                        }

                        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                        out.flush()

                        // Drain HTTP GET request headers
                        val lineBuf = StringBuilder()
                        while (true) {
                            val b = inp.read()
                            if (b == -1) break
                            lineBuf.append(b.toChar())
                            if (lineBuf.endsWith("\r\n\r\n")) break
                        }

                        val resp = if (idx == 0) {
                            "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n"
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Length: 64\r\n\r\n" + "X".repeat(64)
                        }
                        out.write(resp.toByteArray(StandardCharsets.ISO_8859_1))
                        out.flush()
                    }
                }
            }

            assertTrue(ready.await(2, TimeUnit.SECONDS))
            val creds = SocksCredentials(port = port, username = "ns_u", password = "ns_p")
            val r1 = Socks5Client.httpGet("http://example.org/generate_204", creds, maxBodyBytes = 32)
            assertEquals(204, r1.statusCode)
            assertEquals("example.org:80", seenTarget.toString())

            val r2 = runCatching {
                Socks5Client.httpGet("http://example.org/big", creds, maxBodyBytes = 32)
            }
            assertTrue(r2.isFailure)
            srvThread.join(2000)
        }
    }

    @Test(expected = IllegalStateException::class)
    fun openTunnel_rejectsInvalidPassword() {
        ServerSocket(0).use { server ->
            val port = server.localPort
            thread(isDaemon = true) {
                server.accept().use { client ->
                    val inp = DataInputStream(client.getInputStream())
                    val out = client.getOutputStream()
                    inp.readUnsignedByte()
                    val n = inp.readUnsignedByte()
                    inp.readFully(ByteArray(n))
                    out.write(byteArrayOf(0x05, 0x02))
                    out.flush()
                    inp.readUnsignedByte()
                    inp.readFully(ByteArray(inp.readUnsignedByte()))
                    inp.readFully(ByteArray(inp.readUnsignedByte()))
                    out.write(byteArrayOf(0x01, 0x01))
                    out.flush()
                }
            }
            Socks5Client.openTunnel(
                creds = SocksCredentials(port = port, username = "bad", password = "bad"),
                targetHost = "example.org",
                targetPort = 80,
            )
        }
    }
}
