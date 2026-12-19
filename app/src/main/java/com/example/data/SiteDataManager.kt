package com.example.data

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.util.Locale

data class SiteCookieInfo(
    val host: String,
    val cookieNames: List<String>
)

object SiteDataManager {

    fun getCookieNamesForHost(rawHost: String): List<String> {
        val host = normalizeHost(rawHost) ?: return emptyList()
        val cm = CookieManager.getInstance()
        val names = LinkedHashSet<String>()
        val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        for (origin in origins) {
            val raw = cm.getCookie(origin) ?: continue
            raw.split(';').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val name = pair.substring(0, eq).trim()
                    if (name.isNotEmpty()) names.add(name)
                }
            }
        }
        return names.toList()
    }

    fun clearSiteCookiesAndStorage(rawHost: String): Int {
        val host = normalizeHost(rawHost) ?: return 0
        val cm = CookieManager.getInstance()
        val cookieNames = getCookieNamesForHost(host)

        val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        val rootDomain = extractRegistrableDomain(host)
        val domains = linkedSetOf(host, ".$host", "www.$host")
        if (rootDomain != null) {
            domains.add(rootDomain)
            domains.add(".$rootDomain")
        }

        for (origin in origins) {
            for (name in cookieNames) {
                cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/")
                for (dom in domains) {
                    cm.setCookie(
                        origin,
                        "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$dom"
                    )
                }
            }
            runCatching { WebStorage.getInstance().deleteOrigin(origin) }
        }
        cm.flush()
        return cookieNames.size
    }

    fun getKnownSitesWithCookies(database: BrowserDatabase): List<SiteCookieInfo> {
        val hosts = LinkedHashSet<String>()
        database.getHistory(300).forEach { entry ->
            normalizeHostFromUrl(entry.url)?.let { hosts.add(it) }
        }
        database.getBookmarks().forEach { bm ->
            normalizeHostFromUrl(bm.url)?.let { hosts.add(it) }
        }
        return hosts.map { host ->
            SiteCookieInfo(host = host, cookieNames = getCookieNamesForHost(host))
        }.sortedByDescending { it.cookieNames.size }
    }

    fun normalizeHostFromUrl(url: String): String? {
        return try {
            val h = Uri.parse(url).host ?: return null
            normalizeHost(h)
        } catch (_: Exception) {
            null
        }
    }

    fun normalizeHost(rawHost: String): String? {
        val clean = rawHost.trim().lowercase(Locale.ROOT).removePrefix("www.")
        if (clean.isEmpty() || clean.startsWith("helium")) return null
        return clean
    }

    private fun extractRegistrableDomain(host: String): String? {
        val parts = host.split('.')
        if (parts.size < 2) return null
        return "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
    }
}
