package com.mirage.vpn.core

object HevConfigGenerator {

    fun buildYaml(
        mtu: Int,
        socksPort: Int,
        ipv6Enabled: Boolean,
        socksUser: String? = null,
        socksPassword: String? = null,
    ): String = buildString {
        appendLine("tunnel:")
        appendLine("  name: tun0")
        appendLine("  mtu: $mtu")
        appendLine("  multi-queue: false")
        appendLine("  ipv4: 198.18.0.1")
        if (ipv6Enabled) {
            appendLine("  ipv6: 'fc00::1'")
        }
        appendLine()
        appendLine("socks5:")
        appendLine("  port: $socksPort")
        appendLine("  address: 127.0.0.1")
        appendLine("  udp: 'udp'")
        if (!socksUser.isNullOrBlank() && !socksPassword.isNullOrBlank()) {
            appendLine("  username: '$socksUser'")
            appendLine("  password: '$socksPassword'")
        }
        appendLine()
        appendLine("misc:")
        appendLine("  task-stack-size: 81920")
        appendLine("  tcp-buffer-size: 131072")
        appendLine("  connect-timeout: 5000")
        appendLine("  tcp-read-write-timeout: 300000")
        appendLine("  udp-read-write-timeout: 60000")
        appendLine("  udp-new-timeout: 10000")
        appendLine("  limit-nofile: 65535")
        appendLine("  log-level: warn")
    }
}
