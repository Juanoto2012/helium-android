package com.example.data

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.util.Locale

data class CookieItem(
    val name: String,
    val value: String
)

data class SiteCookieInfo(
    val host: String,
    val cookies: List<CookieItem>
) {
    val cookieNames: List<String>
        get() = cookies.map { it.name }
}

object SiteDataManager {

    fun getCookiesForHost(rawHost: String): List<CookieItem> {
        val host = normalizeHost(rawHost) ?: return emptyList()
        val cm = CookieManager.getInstance()
        val map = LinkedHashMap<String, String>()
        val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        for (origin in origins) {
            val raw = cm.getCookie(origin) ?: continue
            raw.split(';').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val name = pair.substring(0, eq).trim()
                    val value = pair.substring(eq + 1).trim()
                    if (name.isNotEmpty() && !map.containsKey(name)) {
                        map[name] = value
                    }
                }
            }
        }
        return map.entries.map { CookieItem(it.key, it.value) }
    }

    fun getCookieNamesForHost(rawHost: String): List<String> {
        return getCookiesForHost(rawHost).map { it.name }
    }

    fun deleteSingleCookie(rawHost: String, cookieName: String): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        val name = cookieName.trim()
        if (name.isEmpty()) return false
        val cm = CookieManager.getInstance()
        val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        val rootDomain = extractRegistrableDomain(host)
        val domains = linkedSetOf(host, ".$host", "www.$host")
        if (rootDomain != null) {
            domains.add(rootDomain)
            domains.add(".$rootDomain")
        }
        for (origin in origins) {
            cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/")
            cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Secure")
            for (dom in domains) {
                cm.setCookie(
                    origin,
                    "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$dom"
                )
                cm.setCookie(
                    origin,
                    "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$dom; Secure"
                )
            }
        }
        cm.flush()
        return true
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
                cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Secure")
                for (dom in domains) {
                    cm.setCookie(
                        origin,
                        "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$dom"
                    )
                    cm.setCookie(
                        origin,
                        "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$dom; Secure"
                    )
                }
            }
            runCatching { WebStorage.getInstance().deleteOrigin(origin) }
        }
        cm.flush()
        return cookieNames.size
    }

    fun clearAllCookies(): Int {
        val cm = CookieManager.getInstance()
        val hadCookies = cm.hasCookies()
        cm.removeAllCookies(null)
        cm.flush()
        runCatching { WebStorage.getInstance().deleteAllData() }
        return if (hadCookies) 1 else 0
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
            SiteCookieInfo(host = host, cookies = getCookiesForHost(host))
        }.sortedWith(compareByDescending<SiteCookieInfo> { it.cookies.size }.thenBy { it.host })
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
