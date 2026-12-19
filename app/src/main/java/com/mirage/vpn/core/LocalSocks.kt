package com.mirage.vpn.core

import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CancellationException
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

internal fun isBindConflict(message: String): Boolean =
    message.contains("address already in use", true) || message.contains("EADDRINUSE", true)

private fun availablePort(excluded: Set<Int>): Int {
    val local = InetAddress.getByName("127.0.0.1")
    repeat(10) {
        ServerSocket(0, 1, local).use { tcp ->
            if (tcp.localPort !in excluded) {
                try {
                    DatagramSocket(tcp.localPort, local).use { return tcp.localPort }
                } catch (_: BindException) {
                    // Xray needs both protocols on the same port.
                }
            }
        }
    }
    error("Нет свободного порта TCP/UDP для SOCKS5")
}

// Neither engine accepts inherited sockets. A third party can still win the
// bind race, so regenerate all port-dependent state after confirmed cleanup.
internal suspend fun <T> withSocksPort(
    rollback: suspend () -> Unit = {},
    start: suspend (SocksCredentials) -> T,
): T {
    val used = mutableSetOf<Int>()
    while (true) {
        val port = availablePort(used)
        used.add(port)
        try {
            return start(SocksCredentials.generate(port))
        } catch (e: Exception) {
            if (e is CancellationException || used.size == 3 ||
                (e !is BindException && !isBindConflict(e.message.orEmpty()))) throw e
            rollback()
        }
    }
}
