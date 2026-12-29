package com.mirage.vpn.core

import java.net.HttpURLConnection

/** Validate all framing fields before reducing response headers to a single value per name. */
internal class HttpBodyFraming {
    var length: Long? = null
        private set
    private var chunked = false

    fun add(name: String, value: String) {
        when (name.lowercase()) {
            "content-length" -> {
                check(!chunked) { "Неоднозначная длина HTTP-ответа" }
                for (field in value.split(',')) {
                    val raw = field.trim()
                    val bytes = raw.toLongOrNull()
                    check(bytes != null && raw.all { it in '0'..'9' } && (length == null || length == bytes)) {
                        "Некорректный Content-Length"
                    }
                    length = bytes
                }
            }
            "transfer-encoding" -> {
                check(length == null && !chunked && value.trim().equals("chunked", ignoreCase = true)) {
                    "Некорректный Transfer-Encoding"
                }
                chunked = true
            }
        }
    }

    companion object {
        fun expectedBytes(connection: HttpURLConnection): Long {
            val framing = HttpBodyFraming()
            connection.headerFields.forEach { (name, values) ->
                if (name != null) values?.forEach { framing.add(name, it) }
            }
            return framing.length ?: -1L
        }
    }
}
