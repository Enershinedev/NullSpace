package com.mirage.vpn.adaptive

import com.mirage.vpn.data.SocksCredentials
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Local loopback TLS stand with a transparent TCP inspector proxy for androidTest (E1/E2/E3/E4/E4b).
 * Uses a synthetic self-signed EC P-256 certificate for `stand.example` (SAN=DNS:stand.example).
 */
internal class LocalTlsStand(
    bindAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
) : Closeable {

    data class CapturedConnection(
        val tlsHandshakeSucceeded: Boolean,
        val tlsProtocol: String?,
        val cipherSuite: String?,
        val applicationProtocol: String?,
        val tlsRecordCount: Int,
        val tcpReadCount: Int,
        val clientHelloRecordLengths: List<Int>,
        val clientHelloPayload: ByteArray,
        val clientSentPostHandshakeBytes: Boolean,
    )

    private val executor = Executors.newCachedThreadPool()
    private val sslServerSocket: SSLServerSocket
    private val inspectorServerSocket: ServerSocket
    @Volatile
    private var running = true

    val host: String = bindAddress.hostAddress ?: "127.0.0.1"
    val port: Int
    val certPinSha256: String
    val captures = CopyOnWriteArrayList<CapturedConnection>()

    init {
        val ksBytes = Base64.getDecoder().decode(SYNTHETIC_STAND_P12_B64)
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(ByteArrayInputStream(ksBytes), SYNTHETIC_STAND_PASS)
        val cert = ks.getCertificate("stand")
        certPinSha256 = MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, SYNTHETIC_STAND_PASS)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, null)

        sslServerSocket = (sslContext.serverSocketFactory.createServerSocket(0, 64, bindAddress) as SSLServerSocket).apply {
            soTimeout = 0
        }
        inspectorServerSocket = ServerSocket(0, 64, bindAddress)
        port = inspectorServerSocket.localPort

        executor.execute(::acceptLoop)
    }

    private fun acceptLoop() {
        while (running) {
            val client = try {
                inspectorServerSocket.accept()
            } catch (_: Exception) {
                break
            }
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        val tlsDone = CountDownLatch(1)
        var tlsOk = false
        var tlsProtocol: String? = null
        var cipherSuite: String? = null
        var appProto: String? = null
        var postHandshakeData = false

        var tcpReadCount = 0
        val recordLengths = mutableListOf<Int>()
        val clientHelloStream = ByteArrayOutputStream()
        val rawBuffer = ByteArrayOutputStream()
        var clientHelloExpectedLen: Int? = null
        var clientHelloComplete = false
        var parsedOffset = 0

        var backendLink: Socket? = null
        var tlsPeer: SSLSocket? = null
        try {
            client.soTimeout = 4000
            val backendReady = CountDownLatch(1)
            executor.execute {
                try {
                    val accepted = sslServerSocket.accept() as SSLSocket
                    tlsPeer = accepted
                    accepted.soTimeout = 3000
                    backendReady.countDown()
                    accepted.startHandshake()
                    tlsOk = true
                    tlsProtocol = accepted.session.protocol
                    cipherSuite = accepted.session.cipherSuite
                    appProto = runCatching { accepted.applicationProtocol }.getOrNull()
                    // Read at least 1 byte of post-handshake VLESS/Trojan payload to prove client accepted cert.
                    val b = runCatching { accepted.inputStream.read() }.getOrDefault(-1)
                    postHandshakeData = b >= 0
                } catch (_: Exception) {
                    // Handshake rejected or aborted.
                } finally {
                    backendReady.countDown()
                    tlsDone.countDown()
                    runCatching { tlsPeer?.close() }
                }
            }

            backendLink = Socket().apply {
                connect(InetSocketAddress(sslServerSocket.inetAddress, sslServerSocket.localPort), 2000)
                soTimeout = 3000
            }
            runCatching { backendReady.await(2, TimeUnit.SECONDS) }

            val backIn = backendLink.inputStream
            val backOut = backendLink.outputStream
            val clientIn = client.inputStream
            val clientOut = client.outputStream

            val serverToClient = executor.submit {
                pump(backIn, clientOut)
            }

            val buf = ByteArray(16384)
            while (true) {
                val n = try {
                    clientIn.read(buf)
                } catch (_: Exception) {
                    -1
                }
                if (n <= 0) break
                if (!clientHelloComplete) {
                    tcpReadCount++
                    rawBuffer.write(buf, 0, n)
                    val all = rawBuffer.toByteArray()
                    while (parsedOffset + 5 <= all.size && !clientHelloComplete) {
                        val contentType = all[parsedOffset].toInt() and 0xFF
                        val recLen = ((all[parsedOffset + 3].toInt() and 0xFF) shl 8) or
                            (all[parsedOffset + 4].toInt() and 0xFF)
                        if (parsedOffset + 5 + recLen > all.size) break
                        if (contentType == 0x16) {
                            recordLengths.add(recLen)
                            clientHelloStream.write(all, parsedOffset + 5, recLen)
                            val payload = clientHelloStream.toByteArray()
                            if (clientHelloExpectedLen == null && payload.size >= 4 && (payload[0].toInt() and 0xFF) == 0x01) {
                                val hsLen = ((payload[1].toInt() and 0xFF) shl 16) or
                                    ((payload[2].toInt() and 0xFF) shl 8) or
                                    (payload[3].toInt() and 0xFF)
                                clientHelloExpectedLen = 4 + hsLen
                            }
                            val expected = clientHelloExpectedLen
                            if (expected != null && payload.size >= expected) {
                                clientHelloComplete = true
                            }
                        } else {
                            clientHelloComplete = true
                        }
                        parsedOffset += 5 + recLen
                    }
                }
                try {
                    backOut.write(buf, 0, n)
                    backOut.flush()
                } catch (_: Exception) {
                    break
                }
            }
            runCatching { backendLink.shutdownOutput() }
            runCatching { serverToClient.get(2, TimeUnit.SECONDS) }
            runCatching { tlsDone.await(2, TimeUnit.SECONDS) }
        } catch (_: Throwable) {
            // Shutdown or peer abort.
        } finally {
            runCatching { client.close() }
            runCatching { backendLink?.close() }
            runCatching { tlsPeer?.close() }
        }

        captures.add(
            CapturedConnection(
                tlsHandshakeSucceeded = tlsOk,
                tlsProtocol = tlsProtocol,
                cipherSuite = cipherSuite,
                applicationProtocol = appProto,
                tlsRecordCount = recordLengths.size,
                tcpReadCount = tcpReadCount,
                clientHelloRecordLengths = recordLengths.toList(),
                clientHelloPayload = clientHelloStream.toByteArray(),
                clientSentPostHandshakeBytes = postHandshakeData,
            ),
        )
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // Peer closed.
        }
    }

    override fun close() {
        running = false
        runCatching { inspectorServerSocket.close() }
        runCatching { sslServerSocket.close() }
        executor.shutdownNow()
    }

    companion object {
        const val STAND_SNI = "stand.example"
        private val SYNTHETIC_STAND_PASS = "testpass".toCharArray()

        // Synthetic self-signed EC P-256 test certificate for loopback `stand.example` only.
        private const val SYNTHETIC_STAND_P12_B64 =
            "MIIEDgIBAzCCA7gGCSqGSIb3DQEHAaCCA6kEggOlMIIDoTCCASgGCSqGSIb3DQEHAaCCARkEggEVMIIBETCCAQ0GCyqGSIb3DQEMCgECoIG9MIG6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBQCUjEy9lJExyCKyX8ssTgY+vI2ywICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEB3FjfFpyXr5/egojiwBDpAEUAQ7aj3FamQQHty6Gx/8ClkWXeM6DCRhc7aqeOXmw63KPnDR58owgoFGO9x4QUyfi0xSfq3ygwyhcfJeV6k82+VPbDmrp8B/fBkgjF21AsMUMT4wGQYJKoZIhvcNAQkUMQweCgBzAHQAYQBuAGQwIQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5Nzk1NjQwNzEyNDCCAnEGCSqGSIb3DQEHBqCCAmIwggJeAgEAMIICVwYJKoZIhvcNAQcBMGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBR3oxQNgKCz4B0gMf3n6eE+dqPRpAICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEMKzLfUH5CpwOD0nv4Ks+cOAggHgIzquguI2ez/baoFErdAA2iJrURRYo9IjQw9HAUYw1rDRMRDmNZruECoKM+nZC25w1/G/inC/JAV/iQj5M+Ec2Glui2Ju7QcvLhEi1y92SFawyGZvlbhB0fnCZuJpilhJMtjHX2FZKEEMh3voSLbhbWtM5mKpClirrM4IwGFQT9VCgVQB+Z6lcitI3ajuAk0q5TaGYfSnL8qMq25qLMJGDZlmCaCs8C6nA41wwxS3obpaLXSLQkRWJn5uONQL0y+gqZGPvF660OIHyosKhZ56THs47M0g3/jJdOz2s/y83VUd7guJMqSEzC0o9Ox2JkXtZUVp+4+eTr8vFJGCgpkA8vIKQSuFK5mKTzRPiKUxz0DolF+LKndpzU5QpMuJ+ZH4X8bNbgQaIVUsWjH2gOJbc1ArHUetpn6IOvOwXsiScs12b/NtNB6q9VHCB7+6nBJjj4Kc7v/YFDz5R8ugx/piD7iAMRdSWjH8suq2cBZj0XSUhosnT3P+ms+3jtknQ+cTXKYHyrQdV0b2pIsjs5fkmOAB2t+YeWJSxaiWyjcisC8K/pAXrpSCk7i2K2UsuK/bp9kVYIHnANbB5cbwkhSpcBoB/sGVi5Xanm6iXo1cZPCc/PHVOF3bYAjjknTTXBbJME0wMTANBglghkgBZQMEAgEFAAQgU6vLvyF72G/+bamJ9GAm6/aisPAmuKROqoIYvHoB7osEFPkcDoHbouqbtQoK6qaN1UiDSBLfAgInEA=="

        /**
         * Opens a SOCKS5 TCP CONNECT request through the local Xray instance to trigger an outbound TLS dial.
         */
        fun triggerSocksConnect(auth: SocksCredentials, destHost: String = "198.51.100.1", destPort: Int = 443) {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", auth.port), 2000)
                sock.soTimeout = 2500
                val out = sock.getOutputStream()
                val input = sock.getInputStream()

                // Greeting: SOCKS5, 1 method (username/password 0x02)
                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                val greetResp = ByteArray(2)
                readFully(input, greetResp)
                if (greetResp[0] != 0x05.toByte() || greetResp[1] != 0x02.toByte()) return

                // Auth subnegotiation
                val userBytes = auth.username.toByteArray(StandardCharsets.UTF_8)
                val passBytes = auth.password.toByteArray(StandardCharsets.UTF_8)
                val authReq = ByteArray(3 + userBytes.size + passBytes.size)
                authReq[0] = 0x01
                authReq[1] = userBytes.size.toByte()
                System.arraycopy(userBytes, 0, authReq, 2, userBytes.size)
                authReq[2 + userBytes.size] = passBytes.size.toByte()
                System.arraycopy(passBytes, 0, authReq, 3 + userBytes.size, passBytes.size)
                out.write(authReq)
                out.flush()
                val authResp = ByteArray(2)
                readFully(input, authResp)
                if (authResp[1] != 0x00.toByte()) return

                // CONNECT request (domain name)
                val hostBytes = destHost.toByteArray(StandardCharsets.UTF_8)
                val req = ByteArray(7 + hostBytes.size)
                req[0] = 0x05
                req[1] = 0x01 // CONNECT
                req[2] = 0x00
                req[3] = 0x03 // DOMAINNAME
                req[4] = hostBytes.size.toByte()
                System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
                req[5 + hostBytes.size] = ((destPort shr 8) and 0xFF).toByte()
                req[6 + hostBytes.size] = (destPort and 0xFF).toByte()
                out.write(req)
                out.flush()

                // Read SOCKS reply header (at least 10 bytes for IPv4 bind) and write 1 byte so Xray dials outbound immediately.
                val repHead = ByteArray(4)
                readFully(input, repHead)
                val tailLen = when (repHead[3].toInt() and 0xFF) {
                    0x01 -> 6
                    0x04 -> 18
                    0x03 -> (input.read().coerceAtLeast(0)) + 2
                    else -> 0
                }
                if (tailLen > 0) {
                    readFully(input, ByteArray(tailLen))
                }
                if (repHead[1] == 0x00.toByte()) {
                    runCatching {
                        out.write("GET / HTTP/1.1\r\nHost: $destHost\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                        input.read()
                    }
                }
            }
        }

        private fun readFully(input: InputStream, dest: ByteArray) {
            var offset = 0
            while (offset < dest.size) {
                val n = input.read(dest, offset, dest.size - offset)
                if (n < 0) break
                offset += n
            }
        }
    }
}
