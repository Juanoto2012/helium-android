package com.example.adblock

import android.net.Uri
import java.util.Locale

/**
 * Protects the local network from "Outsider Intrusion onto LAN" (port scanning / local fingerprinting)
 * by blocking subresource/navigation requests from public origins toward private/local hosts or IPv4/IPv6 ranges.
 */
object LanGuard {

    fun isOutsiderLanIntrusion(pageOriginUrl: String?, targetUrl: String): Boolean {
        val targetHost = extractHost(targetUrl) ?: return false
        if (!isPrivateOrLocalHost(targetHost)) return false

        // If user navigated directly from empty/newtab/internal page or already on a local origin, allow it.
        if (pageOriginUrl.isNullOrBlank() ||
            pageOriginUrl.startsWith("about:") ||
            pageOriginUrl.startsWith("helium:") ||
            pageOriginUrl.startsWith("file:")
        ) {
            return false
        }

        val originHost = extractHost(pageOriginUrl) ?: return false
        // Public origin attempting to reach a private/local host => BLOCK!
        return !isPrivateOrLocalHost(originHost)
    }

    fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.ROOT)
            .removePrefix("[")
            .removeSuffix("]")
        if (host.isEmpty()) return false

        if (host == "localhost" ||
            host == "localhost.localdomain" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host == "0.0.0.0" ||
            host == "::" ||
            host == "::1" ||
            host == "0:0:0:0:0:0:0:1"
        ) {
            return true
        }

        // IPv6 ULA (fc00::/7) and Link-Local (fe80::/10) and IPv4-mapped IPv6 (::ffff:127.0.0.1 etc.)
        if (host.contains(':')) {
            if (host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")) {
                return true
            }
            if (host.startsWith("::ffff:")) {
                val mappedV4 = host.removePrefix("::ffff:")
                return isPrivateIpv4(mappedV4)
            }
            return false
        }

        return isPrivateIpv4(host)
    }

    fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val a = octets[0]
        val b = octets[1]

        return when {
            a == 0 -> true                                   // 0.0.0.0/8
            a == 10 -> true                                  // 10.0.0.0/8
            a == 100 && b in 64..127 -> true                 // 100.64.0.0/10 (CGNAT)
            a == 127 -> true                                 // 127.0.0.0/8 loopback
            a == 169 && b == 254 -> true                     // 169.254.0.0/16 link-local
            a == 172 && b in 16..31 -> true                  // 172.16.0.0/12
            a == 192 && b == 168 -> true                     // 192.168.0.0/16
            a == 192 && b == 0 && octets[2] == 0 -> true     // 192.0.0.0/24
            else -> false
        }
    }

    fun extractHost(url: String): String? {
        return try {
            Uri.parse(url).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        }
    }
}
