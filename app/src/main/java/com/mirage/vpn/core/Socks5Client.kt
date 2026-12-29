package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import com.mirage.vpn.parser.NetworkValidators
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class SocksHttpResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

object Socks5Client {

    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_REDIRECTS = 5

    internal fun checkReady(creds: SocksCredentials, timeoutMs: Int = 200) {
        require(creds.username.isNotBlank() && creds.password.isNotBlank())
        require(timeoutMs > 0)
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        Socket().use { authenticate(it, "127.0.0.1", creds, timeoutMs, timeoutMs, deadlineNs) }
    }

    private fun authenticate(
        sock: Socket, proxyHost: String, creds: SocksCredentials, connectTimeoutMs: Int, readTimeoutMs: Int,
        deadlineNs: Long? = null,
    ) {
        sock.connect(InetSocketAddress(proxyHost, creds.port), connectTimeoutMs)
        sock.soTimeout = readTimeoutMs
        sock.tcpNoDelay = true

        val out = sock.getOutputStream()
        val input = DataInputStream(sock.getInputStream())

        // Readiness shares a single budget across connect, greeting and password exchange.
        fun readReply(bytes: ByteArray) {
            if (deadlineNs == null) return input.readFully(bytes)
            var offset = 0
            while (offset < bytes.size) {
                val remaining = deadlineNs - System.nanoTime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("SOCKS5 readiness timeout")
                sock.soTimeout = ((remaining + 999_999L) / 1_000_000L).toInt()
                val count = input.read(bytes, offset, bytes.size - offset)
                if (count < 0) throw EOFException("Неполный ответ SOCKS5")
                offset += count
            }
        }

        val usePassword = creds.username.isNotEmpty()
        if (usePassword) {
            out.write(byteArrayOf(0x05, 0x01, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()

        val greeting = ByteArray(2)
        readReply(greeting)
        check(greeting[0] == 0x05.toByte()) { "Неверная версия SOCKS: ${greeting[0].toInt() and 0xFF}" }
        val chosenMethod = greeting[1].toInt() and 0xFF
        when (chosenMethod) {
            0x00 -> check(!usePassword) { "SOCKS5 не подтвердил авторизацию" }
            0x02 -> {
                check(usePassword) { "SOCKS5 сервер требует авторизацию" }
                val uBytes = creds.username.toByteArray(StandardCharsets.UTF_8)
                val pBytes = creds.password.toByteArray(StandardCharsets.UTF_8)
                require(uBytes.size in 1..255 && pBytes.size <= 255) { "Недопустимая длина учётных данных SOCKS5" }
                val authPacket = ByteArray(3 + uBytes.size + pBytes.size)
                authPacket[0] = 0x01
                authPacket[1] = uBytes.size.toByte()
                System.arraycopy(uBytes, 0, authPacket, 2, uBytes.size)
                authPacket[2 + uBytes.size] = pBytes.size.toByte()
                System.arraycopy(pBytes, 0, authPacket, 3 + uBytes.size, pBytes.size)
                out.write(authPacket)
                out.flush()

                val authResp = ByteArray(2)
                readReply(authResp)
                check(authResp[0] == 0x01.toByte() && authResp[1] == 0x00.toByte()) {
                    "Ошибка авторизации SOCKS5 (код ${authResp[1].toInt() and 0xFF})"
                }
            }
            0xFF -> throw IllegalStateException("SOCKS5 сервер отклонил методы авторизации")
            else -> throw IllegalStateException("Неподдерживаемый метод SOCKS5: $chosenMethod")
        }
    }

    internal fun openTunnel(
        proxyHost: String = "127.0.0.1",
        creds: SocksCredentials,
        targetHost: String,
        targetPort: Int,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 15_000,
        onSocket: (Socket) -> Unit = {},
        onStage: (ProbeStage) -> Unit = {},
    ): Socket {
        require(targetPort in 1..65535) { "Некорректный порт назначения: $targetPort" }
        val sock = Socket()
        try {
            onStage(ProbeStage.LOCAL)
            onSocket(sock)
            authenticate(sock, proxyHost, creds, connectTimeoutMs, readTimeoutMs)
            onStage(ProbeStage.CONNECT)
            val out = sock.getOutputStream()
            val input = DataInputStream(sock.getInputStream())
            val cleanHost = targetHost.removePrefix("[").removeSuffix("]")
            val addrBytes: ByteArray
            val atyp: Byte
            if (NetworkValidators.isValidIpv4(cleanHost)) {
                atyp = 0x01
                addrBytes = InetAddress.getByName(cleanHost).address
            } else if (cleanHost.contains(':')) {
                atyp = 0x04
                addrBytes = InetAddress.getByName(cleanHost).address
            } else {
                val dom = cleanHost.toByteArray(StandardCharsets.UTF_8)
                require(dom.size in 1..255) { "Слишком длинное имя хоста: ${dom.size}" }
                atyp = 0x03
                addrBytes = ByteArray(1 + dom.size).apply {
                    this[0] = dom.size.toByte()
                    System.arraycopy(dom, 0, this, 1, dom.size)
                }
            }

            val connectReq = ByteArray(4 + addrBytes.size + 2)
            connectReq[0] = 0x05
            connectReq[1] = 0x01
            connectReq[2] = 0x00
            connectReq[3] = atyp
            System.arraycopy(addrBytes, 0, connectReq, 4, addrBytes.size)
            connectReq[4 + addrBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
            connectReq[5 + addrBytes.size] = (targetPort and 0xFF).toByte()
            out.write(connectReq)
            out.flush()

            val repHead = ByteArray(4)
            input.readFully(repHead)
            check(repHead[0] == 0x05.toByte()) { "Неверный ответ SOCKS5 CONNECT" }
            val rep = repHead[1].toInt() and 0xFF
            check(rep == 0x00) { "SOCKS5 CONNECT отклонён (rep=$rep)" }

            val skipBytes = when (repHead[3].toInt() and 0xFF) {
                0x01 -> 4
                0x03 -> input.readUnsignedByte()
                0x04 -> 16
                else -> throw IllegalStateException("Неизвестный ATYP в ответе SOCKS5: ${repHead[3].toInt() and 0xFF}")
            }
            val discard = ByteArray(skipBytes + 2)
            input.readFully(discard)
            return sock
        } catch (t: Throwable) {
            runCatching { sock.close() }
            throw t
        }
    }

    internal fun httpGet(
        rawUrl: String,
        creds: SocksCredentials,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
        maxBodyBytes: Int = 8 * 1024 * 1024,
        statusOnly: Boolean = false,
        followRedirects: Boolean = true,
        onSocket: (Socket) -> Unit = {},
        onStage: (ProbeStage) -> Unit = {},
    ): SocksHttpResponse {
        var currentUrl = rawUrl
        for (redirectIdx in 0..MAX_REDIRECTS) {
            val parsed = URL(currentUrl)
            val protocol = parsed.protocol.lowercase()
            require(protocol == "http" || protocol == "https") { "Неподдерживаемый протокол: $protocol" }

            val host = parsed.host
            require(host.isNotBlank()) { "Пустой хост в URL" }
            val port = if (parsed.port > 0) parsed.port else if (protocol == "https") 443 else 80
            val pathAndQuery = buildString {
                append(parsed.path.ifEmpty { "/" })
                if (!parsed.query.isNullOrEmpty()) {
                    append('?')
                    append(parsed.query)
                }
            }
            val hostHeader = if ((protocol == "https" && port == 443) || (protocol == "http" && port == 80)) {
                if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            } else {
                val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                "$h:$port"
            }

            val rawSock = openTunnel(
                creds = creds,
                targetHost = host,
                targetPort = port,
                connectTimeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs,
                onSocket = onSocket,
                onStage = onStage,
            )

            var activeSock: Socket = rawSock
            try {
                if (protocol == "https") {
                    onStage(ProbeStage.TLS)
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val sslSock = factory.createSocket(rawSock, host, port, true) as SSLSocket
                    activeSock = sslSock
                    onSocket(sslSock)
                    sslSock.soTimeout = timeoutMs
                    val cleanHost = host.removePrefix("[").removeSuffix("]")
                    if (!NetworkValidators.isValidIpv4(cleanHost) && !cleanHost.contains(':')) {
                        val sslParams = sslSock.sslParameters
                        sslParams.serverNames = listOf(SNIHostName(cleanHost))
                        sslSock.sslParameters = sslParams
                    }
                    sslSock.startHandshake()
                    val verified = HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(cleanHost, sslSock.session)
                    if (!verified) {
                        throw SSLPeerUnverifiedException("Hostname verification failed for $cleanHost")
                    }
                }

                onStage(ProbeStage.HTTP)
                val reqBuilder = StringBuilder()
                reqBuilder.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
                reqBuilder.append("Host: ").append(hostHeader).append("\r\n")
                reqBuilder.append("Connection: close\r\n")
                reqBuilder.append("Accept-Encoding: identity\r\n")
                for ((k, v) in headers) {
                    val lk = k.lowercase()
                    if (lk != "host" && lk != "connection" && lk != "accept-encoding") {
                        reqBuilder.append(k).append(": ").append(v).append("\r\n")
                    }
                }
                reqBuilder.append("\r\n")

                val out = activeSock.getOutputStream()
                out.write(reqBuilder.toString().toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()

                val inp = activeSock.getInputStream()
                // A monitor checks this exact destination. Never follow a redirect or
                // wait for the peer to close a bodyless 204 connection.
                val response = readStatusResponse(inp)
                if (statusOnly || response.statusCode == 204 || response.statusCode == 304) return response
                val (statusCode, respHeaders) = response
                if (followRedirects && statusCode in listOf(301, 302, 303, 307, 308)) {
                    val location = respHeaders["location"]
                    if (!location.isNullOrBlank() && redirectIdx < MAX_REDIRECTS) {
                        val nextUrl = URL(parsed, location)
                        val nextProto = nextUrl.protocol.lowercase()
                        if (protocol == "https" && nextProto == "http") {
                            throw IllegalStateException("Запрещён downgrade-редирект с HTTPS на HTTP")
                        }
                        currentUrl = nextUrl.toString()
                        continue
                    }
                }

                return response.copy(body = readHttpBody(inp, respHeaders, maxBodyBytes))
            } finally {
                runCatching { activeSock.close() }
                if (activeSock !== rawSock) {
                    runCatching { rawSock.close() }
                }
            }
        }
        throw IllegalStateException("Слишком много HTTP-редиректов")
    }

    internal fun readStatusResponse(inp: InputStream): SocksHttpResponse {
        val headerBuf = ByteArrayOutputStream(1024)
        var state = 0
        while (true) {
            val b = inp.read()
            if (b == -1) throw EOFException("Неожиданный EOF при чтении HTTP-заголовков")
            headerBuf.write(b)
            if (headerBuf.size() > MAX_HEADER_BYTES) {
                throw IllegalStateException("Слишком большие HTTP-заголовки")
            }
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else if (b == '\n'.code) 2 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else if (b == '\n'.code) 4 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }

        val rawHeaders = String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = rawHeaders.split("\r\n", "\n")
        val statusLine = lines.firstOrNull() ?: throw IllegalStateException("Пустой HTTP-ответ")
        val parts = statusLine.split(' ', limit = 3)
        check(parts[0] in listOf("HTTP/1.0", "HTTP/1.1") && parts.getOrNull(1)?.length == 3 &&
            parts[1].all { it in '0'..'9' } && parts[1].first() in '1'..'5') {
            "Некорректная строка статуса HTTP"
        }
        val code = parts[1].toInt()

        val framing = HttpBodyFraming()
        val headerMap = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                framing.add(key, value)
                headerMap[key] = if (key == "content-length") framing.length.toString() else value
            }
        }
        return SocksHttpResponse(code, headerMap, ByteArray(0))
    }

    private fun readHttpBody(
        inp: InputStream,
        headers: Map<String, String>,
        maxBodyBytes: Int,
    ): ByteArray {
        val transferEncoding = headers["transfer-encoding"].orEmpty().lowercase()
        if (transferEncoding == "chunked") {
            return readChunkedBody(inp, maxBodyBytes)
        }
        val contentLength = headers["content-length"]?.let { value ->
            value.toLongOrNull()?.takeIf { it >= 0 } ?: throw IllegalStateException("Некорректный Content-Length")
        }
        if (contentLength != null) {
            if (contentLength > maxBodyBytes) {
                throw IllegalStateException("Размер ответа превышает лимит (${maxBodyBytes / (1024 * 1024)} МБ)")
            }
            if (contentLength == 0L) return ByteArray(0)
            val expected = contentLength.toInt()
            val out = ByteArray(expected)
            var offset = 0
            while (offset < expected) {
                val read = inp.read(out, offset, expected - offset)
                if (read == -1) throw EOFException("Неполное HTTP-тело ($offset из $expected байт)")
                offset += read
            }
            return out
        }

        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = inp.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBodyBytes) {
                throw IllegalStateException("Размер ответа превышает лимит (${maxBodyBytes / (1024 * 1024)} МБ)")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    internal fun readChunkedBody(inp: InputStream, maxBodyBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val sizeLine = readAsciiLine(inp).substringBefore(';').trim()
            val chunkSize = sizeLine.toIntOrNull(16)
            check(chunkSize != null && sizeLine.first() !in "+-") { "Некорректный размер HTTP chunk" }
            if (chunkSize == 0) {
                var trailerBytes = 0
                while (true) {
                    val line = readAsciiLine(inp)
                    if (line.isEmpty()) break
                    trailerBytes += line.length + 2
                    check(trailerBytes <= MAX_HEADER_BYTES) { "Слишком большие завершающие HTTP-заголовки" }
                }
                return out.toByteArray()
            }
            if (chunkSize < 0 || chunkSize > maxBodyBytes - total) {
                throw IllegalStateException("Размер ответа превышает лимит (${maxBodyBytes / (1024 * 1024)} МБ)")
            }
            val buf = ByteArray(chunkSize)
            var offset = 0
            while (offset < chunkSize) {
                val read = inp.read(buf, offset, chunkSize - offset)
                if (read == -1) throw EOFException("Неожиданный EOF внутри HTTP chunk")
                offset += read
            }
            out.write(buf)
            total += chunkSize
            check(readAsciiLine(inp).isEmpty()) { "Некорректный разделитель HTTP chunk" }
        }
    }

    private fun readAsciiLine(inp: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) throw EOFException("Неожиданный EOF в HTTP chunked-потоке")
            check(b != '\n'.code) { "Ожидался CRLF в HTTP chunk" }
            if (b == '\r'.code) {
                check(inp.read() == '\n'.code) { "Некорректное окончание строки HTTP chunk" }
                break
            }
            sb.append(b.toChar())
            if (sb.length > 8192) throw IllegalStateException("Слишком длинная строка в HTTP chunked-потоке")
        }
        return sb.toString()
    }
}
