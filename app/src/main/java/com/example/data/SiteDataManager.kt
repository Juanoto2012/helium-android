package com.example.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
import java.io.File
import java.util.Locale

data class CookieItem(
    val name: String,
    val value: String,
    val hostKey: String = "",
    val path: String = "/",
    val isSecure: Boolean = false,
    val isHttpOnly: Boolean = false
)

data class SiteCookieInfo(
    val host: String,
    val cookies: List<CookieItem>
) {
    val cookieNames: List<String>
        get() = cookies.map { it.name }
}

object SiteDataManager {

    private data class RawDbCookie(
        val hostKey: String,
        val normalizedHost: String,
        val name: String,
        val value: String,
        val path: String,
        val isSecure: Boolean = false,
        val isHttpOnly: Boolean = false
    )

    fun getCookiesForHost(rawHost: String, context: Context? = null): List<CookieItem> {
        val host = normalizeHost(rawHost) ?: return emptyList()
        val cm = CookieManager.getInstance()
        val map = LinkedHashMap<String, CookieItem>()

        // 1. Live CookieManager cookies (decrypted values)
        val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        for (origin in origins) {
            parseCookieHeader(cm.getCookie(origin), host, "/") { item ->
                val key = "${item.name}\u0000${item.path}"
                if (!map.containsKey(key)) map[key] = item
            }
        }

        // 2. Supplement with WebView SQLite store (catches HttpOnly/path-scoped/subdomain cookies)
        if (context != null) {
            val rawDb = readAllDbCookies(context)
            val matching = rawDb.filter { c ->
                c.normalizedHost == host || c.normalizedHost.endsWith(".$host")
            }
            for (c in matching) {
                val safePath = c.path.ifBlank { "/" }
                val key = "${c.name}\u0000$safePath\u0000${c.hostKey.ifBlank { c.normalizedHost }}"
                val plainKey = "${c.name}\u0000$safePath"
                val existing = map[key] ?: map[plainKey]
                // Try fetching live value at the cookie's exact host+path if DB value is empty (encrypted)
                var value = existing?.value?.takeIf { it.isNotEmpty() } ?: c.value
                if (value.isEmpty()) {
                    val probeUrls = if (c.isSecure) {
                        listOf("https://${c.normalizedHost}$safePath")
                    } else {
                        listOf("https://${c.normalizedHost}$safePath", "http://${c.normalizedHost}$safePath")
                    }
                    for (probeUrl in probeUrls) {
                        parseCookieHeader(cm.getCookie(probeUrl), c.hostKey, safePath) { live ->
                            if (live.name == c.name && live.value.isNotEmpty()) {
                                value = live.value
                            }
                        }
                        if (value.isNotEmpty()) break
                    }
                }
                if (existing == null) {
                    map[key] = CookieItem(
                        name = c.name,
                        value = value,
                        hostKey = c.hostKey,
                        path = safePath,
                        isSecure = c.isSecure,
                        isHttpOnly = c.isHttpOnly
                    )
                } else {
                    map.remove(plainKey)
                    map[key] = existing.copy(
                        value = existing.value.ifEmpty { value },
                        hostKey = c.hostKey.ifBlank { existing.hostKey },
                        isSecure = existing.isSecure || c.isSecure,
                        isHttpOnly = existing.isHttpOnly || c.isHttpOnly
                    )
                }
            }
        }

        return map.values.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    fun getCookieNamesForHost(rawHost: String, context: Context? = null): List<String> {
        return getCookiesForHost(rawHost, context).map { it.name }.distinct()
    }

    fun getAllSitesWithCookies(context: Context, database: BrowserDatabase): List<SiteCookieInfo> {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }

        val hostBuckets = LinkedHashMap<String, MutableMap<String, CookieItem>>()

        fun putCookie(host: String, item: CookieItem) {
            val bucket = hostBuckets.getOrPut(host) { LinkedHashMap() }
            val key = "${item.name}\u0000${item.path}\u0000${item.hostKey.ifBlank { host }}"
            val existing = bucket[key]
            if (existing == null) {
                bucket[key] = item
            } else if (existing.value.isEmpty() && item.value.isNotEmpty()) {
                bucket[key] = existing.copy(value = item.value)
            }
        }

        // 1. Scan WebView's actual SQLite Cookies database(s) for ALL stored cookies (1st & 3rd party, subdomains, popups)
        val dbCookies = readAllDbCookies(context)
        val seenHosts = LinkedHashSet<String>()
        for (raw in dbCookies) {
            val host = raw.normalizedHost
            seenHosts.add(host)
            putCookie(
                host,
                CookieItem(
                    name = raw.name,
                    value = raw.value,
                    hostKey = raw.hostKey,
                    path = raw.path.ifBlank { "/" },
                    isSecure = raw.isSecure,
                    isHttpOnly = raw.isHttpOnly
                )
            )
        }

        // 2. Also include hosts from history and bookmarks (so active sessions / localStorage sites are included)
        database.getHistory(500).forEach { entry ->
            normalizeHostFromUrl(entry.url)?.let { seenHosts.add(it) }
        }
        database.getBookmarks().forEach { bm ->
            normalizeHostFromUrl(bm.url)?.let { seenHosts.add(it) }
        }

        // 3. Query live CookieManager for every discovered host to capture session/encrypted cookie values
        for (host in seenHosts) {
            val origins = listOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
            for (origin in origins) {
                parseCookieHeader(cm.getCookie(origin), host, "/") { live ->
                    val bucket = hostBuckets.getOrPut(host) { LinkedHashMap() }
                    val exactMatchKey = bucket.keys.firstOrNull { it.startsWith("${live.name}\u0000") }
                    if (exactMatchKey != null) {
                        val existing = bucket[exactMatchKey]
                        if (existing != null && existing.value.isEmpty() && live.value.isNotEmpty()) {
                            bucket[exactMatchKey] = existing.copy(value = live.value)
                        }
                    } else {
                        putCookie(host, live)
                    }
                }
            }
            // Ensure path-scoped cookies with empty encrypted value also try live lookup
            val bucket = hostBuckets[host]
            if (bucket != null) {
                val keys = bucket.keys.toList()
                for (k in keys) {
                    val item = bucket[k] ?: continue
                    if (item.value.isEmpty() && item.path != "/") {
                        val probe = "https://$host${if (item.path.startsWith('/')) item.path else "/${item.path}"}"
                        parseCookieHeader(cm.getCookie(probe), item.hostKey, item.path) { live ->
                            if (live.name == item.name && live.value.isNotEmpty()) {
                                bucket[k] = item.copy(value = live.value)
                            }
                        }
                    }
                }
            }
        }

        return seenHosts.map { host ->
            val cookies = hostBuckets[host]?.values
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?: emptyList()
            SiteCookieInfo(host = host, cookies = cookies)
        }.sortedWith(
            compareByDescending<SiteCookieInfo> { it.cookies.size }
                .thenBy { it.host }
        )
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

    fun deleteSingleCookie(
        rawHost: String,
        cookieName: String,
        rawHostKey: String = "",
        path: String = "/"
    ): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        val name = cookieName.trim()
        if (name.isEmpty()) return false
        val cm = CookieManager.getInstance()
        val origins = linkedSetOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        val cleanHostKey = rawHostKey.trim().lowercase(Locale.ROOT).trimStart('.')
        if (cleanHostKey.isNotEmpty()) {
            origins.add("https://$cleanHostKey")
            origins.add("http://$cleanHostKey")
        }

        val domains = linkedSetOf(host, ".$host", "www.$host")
        if (rawHostKey.isNotBlank()) {
            domains.add(rawHostKey.trim())
            domains.add(".$cleanHostKey")
            domains.add(cleanHostKey)
        }
        extractRegistrableDomain(host)?.let { root ->
            domains.add(root)
            domains.add(".$root")
        }

        val paths = linkedSetOf("/")
        if (path.isNotBlank()) {
            val normalizedPath = if (path.startsWith('/')) path else "/$path"
            paths.add(normalizedPath)
            var current = normalizedPath
            while (current.length > 1) {
                val slash = current.lastIndexOf('/')
                if (slash <= 0) break
                current = current.substring(0, slash)
                if (current.isNotEmpty()) paths.add(current)
            }
        }

        for (origin in origins) {
            val isHttps = origin.startsWith("https://", ignoreCase = true)
            for (p in paths) {
                cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=$p")
                if (isHttps) {
                    cm.setCookie(origin, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=$p; Secure")
                }
                for (dom in domains) {
                    cm.setCookie(
                        origin,
                        "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=$p; Domain=$dom"
                    )
                    if (isHttps) {
                        cm.setCookie(
                            origin,
                            "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=$p; Domain=$dom; Secure"
                        )
                    }
                }
            }
        }
        cm.flush()
        return true
    }

    fun clearSiteCookiesAndStorage(rawHost: String, context: Context? = null): Int {
        val host = normalizeHost(rawHost) ?: return 0
        val cm = CookieManager.getInstance()
        val cookies = getCookiesForHost(host, context)

        for (cookie in cookies) {
            deleteSingleCookie(
                rawHost = host,
                cookieName = cookie.name,
                rawHostKey = cookie.hostKey,
                path = cookie.path
            )
        }

        val origins = linkedSetOf("https://$host", "http://$host", "https://www.$host", "http://www.$host")
        cookies.mapNotNull { it.hostKey.trim().trimStart('.').takeIf { h -> h.isNotEmpty() } }.forEach { sub ->
            origins.add("https://$sub")
            origins.add("http://$sub")
        }
        for (origin in origins) {
            runCatching { WebStorage.getInstance().deleteOrigin(origin) }
        }
        cm.flush()
        return cookies.size
    }

    fun clearAllCookies(): Int {
        val cm = CookieManager.getInstance()
        val hadCookies = cm.hasCookies()
        cm.removeAllCookies(null)
        cm.flush()
        runCatching { WebStorage.getInstance().deleteAllData() }
        return if (hadCookies) 1 else 0
    }

    fun clearAllCookiesAsync(context: Context, onComplete: () -> Unit) {
        val cm = CookieManager.getInstance()
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching { WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword() }
        cm.removeAllCookies {
            runCatching { cm.flush() }
            onComplete()
        }
    }

    private fun parseCookieHeader(
        rawHeader: String?,
        hostKey: String,
        path: String,
        onItem: (CookieItem) -> Unit
    ) {
        if (rawHeader.isNullOrBlank()) return
        rawHeader.split(';').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.isNotEmpty()) {
                    onItem(CookieItem(name = name, value = value, hostKey = hostKey, path = path))
                }
            }
        }
    }

    private fun readAllDbCookies(context: Context): List<RawDbCookie> {
        val dbFiles = findWebViewCookieDatabases(context)
        if (dbFiles.isEmpty()) return emptyList()
        val results = mutableListOf<RawDbCookie>()
        val tempRoot = File(context.cacheDir, "helium_cookie_scan")

        val chromeNowMicros = (System.currentTimeMillis() + CHROME_EPOCH_OFFSET_MS) * 1000L

        for ((index, dbFile) in dbFiles.withIndex()) {
            val scanDir = File(tempRoot, "db_$index")
            try {
                if (scanDir.exists()) scanDir.deleteRecursively()
                scanDir.mkdirs()
                val copyDb = File(scanDir, "Cookies")
                dbFile.copyTo(copyDb, overwrite = true)
                val walFile = File(dbFile.parentFile, "${dbFile.name}-wal")
                if (walFile.exists()) walFile.copyTo(File(scanDir, "Cookies-wal"), overwrite = true)
                val shmFile = File(dbFile.parentFile, "${dbFile.name}-shm")
                if (shmFile.exists()) shmFile.copyTo(File(scanDir, "Cookies-shm"), overwrite = true)

                val db = SQLiteDatabase.openDatabase(
                    copyDb.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                db.use { sqlite ->
                    val columns = LinkedHashSet<String>()
                    runCatching {
                        sqlite.rawQuery("PRAGMA table_info(cookies)", null).use { info ->
                            val nameIdx = info.getColumnIndex("name")
                            while (info.moveToNext() && nameIdx >= 0) {
                                columns.add(info.getString(nameIdx).lowercase(Locale.ROOT))
                            }
                        }
                    }
                    val hasExtended = columns.contains("is_secure") &&
                        columns.contains("is_httponly") &&
                        columns.contains("expires_utc")

                    val query = if (hasExtended) {
                        "SELECT host_key, name, value, path, is_secure, is_httponly, expires_utc FROM cookies"
                    } else {
                        "SELECT host_key, name, value, path FROM cookies"
                    }

                    sqlite.rawQuery(query, null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val hostKey = cursor.getString(0)?.trim().orEmpty()
                            val name = cursor.getString(1)?.trim().orEmpty()
                            val value = cursor.getString(2)?.trim().orEmpty()
                            val path = cursor.getString(3)?.trim().orEmpty().ifBlank { "/" }
                            val isSecure = hasExtended && cursor.getInt(4) == 1
                            val isHttpOnly = hasExtended && cursor.getInt(5) == 1
                            val expiresUtc = if (hasExtended) cursor.getLong(6) else 0L

                            // Skip already-expired persistent cookies awaiting Chromium GC
                            if (expiresUtc > 0L && expiresUtc < chromeNowMicros) continue

                            val norm = normalizeHost(hostKey.trimStart('.')) ?: continue
                            if (name.isEmpty()) continue
                            results.add(
                                RawDbCookie(
                                    hostKey = hostKey,
                                    normalizedHost = norm,
                                    name = name,
                                    value = value,
                                    path = path,
                                    isSecure = isSecure,
                                    isHttpOnly = isHttpOnly
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                // Skip unreadable/locked DB snapshots gracefully
            } finally {
                runCatching { scanDir.deleteRecursively() }
            }
        }
        runCatching { tempRoot.deleteRecursively() }
        return results
    }

    private fun findWebViewCookieDatabases(context: Context): List<File> {
        val dataDir = File(context.applicationInfo.dataDir)
        val candidates = LinkedHashSet<File>()

        fun scanDir(dir: File, depth: Int) {
            if (!dir.exists() || !dir.isDirectory || depth > 4) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.isFile && child.name == "Cookies" && child.length() > 0L) {
                    candidates.add(child)
                } else if (child.isDirectory) {
                    scanDir(child, depth + 1)
                }
            }
        }

        val rootEntries = dataDir.listFiles().orEmpty()
        for (entry in rootEntries) {
            if (entry.isDirectory && entry.name.contains("webview", ignoreCase = true)) {
                scanDir(entry, 0)
            }
        }
        return candidates.toList()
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
        val clean = rawHost.trim().lowercase(Locale.ROOT).trimStart('.').removePrefix("www.")
        if (clean.isEmpty() || clean.startsWith("helium")) return null
        return clean
    }

    private fun extractRegistrableDomain(host: String): String? {
        val parts = host.split('.')
        if (parts.size < 2) return null
        val tail2 = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        if (parts.size >= 3 && tail2 in COMMON_SECOND_LEVEL_TLDS) {
            return "${parts[parts.size - 3]}.$tail2"
        }
        return tail2
    }

    private const val CHROME_EPOCH_OFFSET_MS = 11_644_473_600_000L

    private val COMMON_SECOND_LEVEL_TLDS = setOf(
        "co.uk", "org.uk", "gov.uk", "ac.uk",
        "com.au", "net.au", "org.au",
        "com.br", "com.mx", "com.ar", "com.co", "com.es", "com.pe", "com.tr",
        "co.jp", "co.kr", "co.in", "co.nz", "co.za"
    )
}
