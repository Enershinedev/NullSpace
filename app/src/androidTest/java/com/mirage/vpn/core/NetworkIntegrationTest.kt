package com.mirage.vpn.core

import androidx.test.platform.app.InstrumentationRegistry
import com.mirage.vpn.data.AppSettings
import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.parser.SubscriptionParser
import com.mirage.vpn.parser.XrayConfigSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/** Runs against the packaged arm64 AAR. No VPN consent or remote server needed. */
class NetworkIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun config(endpoint: String, auth: SocksCredentials): String {
        val profile = SubscriptionParser.parse("hy2://test@$endpoint").single()
        return XrayConfigSanitizer.sanitize(profile.configJson, auth.port, AppSettings(), auth)
    }

    @Test fun testXrayAcceptsHopping() = runBlocking {
        val engine = XrayCoreEngine(context)
        for (endpoint in listOf("example.org", "example.org:443,8443", "[2001:db8::1]:20000-20100",
            "example.org:443?mport=9000-9010&up=50&down=100&obfs=salamander&obfs-password=testpass")) {
            val result = engine.validateConfig(config(endpoint, SocksCredentials.generate(20001)))
            assertTrue(result.message, result.ok)
        }
    }

    @Test fun xrayPingBatchKeepsSuccessfulAndFailedResultsInInputOrder() = runBlocking {
        ServerSocket(0, 5, loopback).use { server ->
            val responder = launch(Dispatchers.IO) {
                try {
                    while (!server.isClosed) {
                        server.accept().use { socket ->
                            socket.soTimeout = 2_000
                            val input = socket.getInputStream().bufferedReader()
                            while (!input.readLine().isNullOrEmpty()) {
                                // Read the request up to the end of the headers.
                            }
                            socket.getOutputStream().write(
                                "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray(),
                            )
                        }
                    }
                } catch (e: SocketException) {
                    if (!server.isClosed) throw e
                }
            }
            try {
                val config = """{"outbounds":[{"protocol":"freedom","tag":"direct"}]}"""
                val valid = XrayPingTarget(config, "direct")
                val invalid = XrayPingTarget(config, "missing")
                val results = XrayCoreEngine(context).pingBatch(
                    listOf(valid, invalid, valid, invalid, valid),
                    timeoutSec = 2,
                    url = "http://127.0.0.1:${server.localPort}/generate_204",
                )
                assertEquals(listOf(true, false, true, false, true), results.map { it.delayMs != null })
            } finally {
                server.close()
                responder.join()
            }
        }
    }

    @Test fun xraySocksUdpAssociateRoundTrip() = runBlocking {
        val engine = XrayCoreEngine(context)
        withSocksPort(rollback = { engine.stopChecked() }) { auth ->
            try {
                // The LAN rule sends the test datagram to the local echo socket.
                engine.start(config("127.0.0.1:443", auth), auth.port).getOrThrow()
                Socket(loopback, auth.port).use { control ->
                    control.soTimeout = 3000
                    val input = DataInputStream(control.getInputStream())
                    val output = control.getOutputStream()
                    output.write(byteArrayOf(5, 1, 2))
                    assertEquals(0x0502, input.readUnsignedShort())
                    output.write(byteArrayOf(1, auth.username.length.toByte()) + auth.username.toByteArray() +
                        byteArrayOf(auth.password.length.toByte()) + auth.password.toByteArray())
                    assertEquals(0x0100, input.readUnsignedShort())
                    output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                    assertEquals(0x05000001, input.readInt())
                    input.readInt()
                    val relayPort = input.readUnsignedShort()
                    DatagramSocket(0, loopback).use { echo ->
                        DatagramSocket(0, loopback).use { client ->
                            echo.soTimeout = 3000
                            client.soTimeout = 3000
                            val payload = "nullspace-udp".toByteArray()
                            val packet = byteArrayOf(0, 0, 0, 1, 127, 0, 0, 1,
                                (echo.localPort ushr 8).toByte(), echo.localPort.toByte()) + payload
                            client.send(DatagramPacket(packet, packet.size, loopback, relayPort))
                            val received = DatagramPacket(ByteArray(128), 128)
                            echo.receive(received)
                            assertArrayEquals(payload, received.data.copyOf(received.length))
                            echo.send(received)
                            val reply = DatagramPacket(ByteArray(128), 128)
                            client.receive(reply)
                            assertArrayEquals(packet, reply.data.copyOf(reply.length))
                        }
                    }
                }
            } finally {
                engine.stopChecked()
            }
        }
    }
}
