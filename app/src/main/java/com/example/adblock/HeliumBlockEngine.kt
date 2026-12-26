package com.example.adblock

import android.content.Context
import android.content.SharedPreferences
import android.webkit.WebResourceResponse
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

data class BlockDecision(
    val blocked: Boolean,
    val reason: String = "",
    val matchedRule: String = ""
)

data class ListUpdateResult(
    val succeeded: Int,
    val failed: Int,
    val totalRulesLoaded: Int,
    val details: List<String>
)

internal data class GlobUrlRule(
    val raw: String,
    val parts: List<String>,
    val anchor: String,
    val thirdPartyOnly: Boolean
)

class HeliumBlockEngine(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("helium_block_prefs", Context.MODE_PRIVATE)

    private val filtersDir: File = File(context.filesDir, "filters").apply {
        if (!exists()) mkdirs()
    }

    @Volatile private var blockedDomains: Set<String> = emptySet()
    @Volatile private var thirdPartyBlockedDomains: Set<String> = emptySet()
    @Volatile private var exceptionDomains: Set<String> = emptySet()
    @Volatile private var thirdPartyExceptionDomains: Set<String> = emptySet()
    @Volatile private var urlSubstrings: List<String> = emptyList()
    @Volatile private var thirdPartySubstrings: List<String> = emptyList()
    @Volatile private var urlGlobs: List<GlobUrlRule> = emptyList()
    @Volatile private var cosmeticSelectors: List<String> = emptyList()
    private val disabledSites: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val isLoaded = AtomicBoolean(false)
    val totalBlockedLifetime = AtomicInteger(prefs.getInt(KEY_LIFETIME_BLOCKED, 0))

    var globalEnabled: Boolean
        get() = prefs.getBoolean(KEY_GLOBAL_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GLOBAL_ENABLED, value).apply()

    var lanProtectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_LAN_BLOCK_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LAN_BLOCK_ENABLED, value).apply()

    var cosmeticFilteringEnabled: Boolean
        get() = prefs.getBoolean(KEY_COSMETIC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_COSMETIC_ENABLED, value).apply()

    init {
        val savedDisabled = prefs.getStringSet(KEY_DISABLED_SITES, emptySet()) ?: emptySet()
        savedDisabled.forEach { disabledSites.add(normalizeHost(it)) }
        // Load compact offline baseline immediately so cold-start page loads are never unprotected
        loadOfflineBaselineOnly()
    }

    private fun loadOfflineBaselineOnly() {
        val newBlocked = HashSet<String>(1024)
        val newThirdPartyBlocked = HashSet<String>(128)
        val newExceptions = HashSet<String>()
        val newThirdPartyExceptions = HashSet<String>()
        val newSubstrings = LinkedHashSet<String>(128)
        val newThirdPartySubstrings = LinkedHashSet<String>(32)
        val newGlobs = ArrayList<GlobUrlRule>(32)
        val newCosmetics = LinkedHashSet<String>()

        loadAssetSafely(
            "filters/dan_pollock.txt", FilterFormat.HOSTS,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )
        loadAssetSafely(
            "filters/ublock_core.txt", FilterFormat.UBLOCK,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )
        loadAssetSafely(
            "filters/lan_block.txt", FilterFormat.UBLOCK,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )
        newCosmetics.addAll(DEFAULT_COSMETIC_SELECTORS)

        blockedDomains = Collections.unmodifiableSet(newBlocked)
        thirdPartyBlockedDomains = Collections.unmodifiableSet(newThirdPartyBlocked)
        exceptionDomains = Collections.unmodifiableSet(newExceptions)
        thirdPartyExceptionDomains = Collections.unmodifiableSet(newThirdPartyExceptions)
        urlSubstrings = Collections.unmodifiableList(newSubstrings.toList())
        thirdPartySubstrings = Collections.unmodifiableList(newThirdPartySubstrings.toList())
        urlGlobs = Collections.unmodifiableList(newGlobs)
        cosmeticSelectors = Collections.unmodifiableList(newCosmetics.toList())
    }

    private fun normalizeHost(host: String): String =
        host.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.').removePrefix("www.")

    fun getDisabledSitesSnapshot(): Set<String> = disabledSites.toSet()

    fun getEssentialAuthHosts(): Set<String> = ESSENTIAL_AUTH_DOMAINS

    fun hasDownloadedLists(): Boolean {
        return FilterListCatalog.ALL_SOURCES.any { source ->
            isListEnabled(source.id) && File(filtersDir, source.fileName).let { it.exists() && it.length() > 0 }
        }
    }

    fun hasMissingEnabledLists(): Boolean {
        return FilterListCatalog.ALL_SOURCES.any { source ->
            isListEnabled(source.id) && !File(filtersDir, source.fileName).let { it.exists() && it.length() > 0 }
        }
    }

    fun shouldAutoUpdateLists(lastAutoUpdateMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!globalEnabled) return false
        if (!hasDownloadedLists() || hasMissingEnabledLists()) return true
        return (nowMs - lastAutoUpdateMs) >= AUTO_UPDATE_INTERVAL_MS
    }

    suspend fun ensureInitialized() = withContext(Dispatchers.IO) {
        if (isLoaded.compareAndSet(false, true)) {
            reloadAllRulesInternal()
        }
    }

    suspend fun reloadAllRules() = withContext(Dispatchers.IO) {
        reloadAllRulesInternal()
    }

    private fun reloadAllRulesInternal() {
        val newBlocked = HashSet<String>(8192)
        val newThirdPartyBlocked = HashSet<String>(2048)
        val newExceptions = HashSet<String>()
        val newThirdPartyExceptions = HashSet<String>()
        val newSubstrings = LinkedHashSet<String>(256)
        val newThirdPartySubstrings = LinkedHashSet<String>(128)
        val newGlobs = ArrayList<GlobUrlRule>(128)
        val newCosmetics = LinkedHashSet<String>()

        // Compact curated offline baselines always load first
        loadAssetSafely(
            "filters/dan_pollock.txt", FilterFormat.HOSTS,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )
        loadAssetSafely(
            "filters/ublock_core.txt", FilterFormat.UBLOCK,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )
        loadAssetSafely(
            "filters/lan_block.txt", FilterFormat.UBLOCK,
            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
        )

        // Overlay all enabled remote filter lists stored on disk
        for (source in FilterListCatalog.ALL_SOURCES) {
            if (!isListEnabled(source.id)) continue
            val localFile = File(filtersDir, source.fileName)
            if (localFile.exists() && localFile.length() > 0) {
                runCatching {
                    localFile.inputStream().use { stream ->
                        parseStream(
                            stream, source.format,
                            newBlocked, newThirdPartyBlocked, newExceptions, newThirdPartyExceptions,
                            newSubstrings, newThirdPartySubstrings, newGlobs, newCosmetics
                        )
                    }
                }
            }
        }

        // Keep essential cosmetic bait selectors
        newCosmetics.addAll(DEFAULT_COSMETIC_SELECTORS)

        // Atomic reference swaps for lock-free IO-thread interception
        blockedDomains = Collections.unmodifiableSet(newBlocked)
        thirdPartyBlockedDomains = Collections.unmodifiableSet(newThirdPartyBlocked)
        exceptionDomains = Collections.unmodifiableSet(newExceptions)
        thirdPartyExceptionDomains = Collections.unmodifiableSet(newThirdPartyExceptions)
        urlSubstrings = Collections.unmodifiableList(newSubstrings.toList())
        thirdPartySubstrings = Collections.unmodifiableList(newThirdPartySubstrings.toList())
        urlGlobs = Collections.unmodifiableList(newGlobs.distinctBy { it.raw + if (it.thirdPartyOnly) "#3p" else "" })
        cosmeticSelectors = Collections.unmodifiableList(newCosmetics.toList())
    }

    private fun loadAssetSafely(
        assetPath: String,
        format: FilterFormat,
        domains: MutableSet<String>,
        thirdPartyDomains: MutableSet<String>,
        exceptions: MutableSet<String>,
        thirdPartyExceptions: MutableSet<String>,
        substrings: MutableSet<String>,
        thirdPartySubstrings: MutableSet<String>,
        globs: MutableList<GlobUrlRule>,
        cosmetics: MutableSet<String>
    ) {
        runCatching {
            context.assets.open(assetPath).use { stream ->
                parseStream(
                    stream, format, domains, thirdPartyDomains, exceptions, thirdPartyExceptions,
                    substrings, thirdPartySubstrings, globs, cosmetics
                )
            }
        }
    }

    internal fun parseStream(
        inputStream: InputStream,
        format: FilterFormat,
        domains: MutableSet<String>,
        thirdPartyDomains: MutableSet<String> = HashSet(),
        exceptions: MutableSet<String>,
        thirdPartyExceptions: MutableSet<String> = HashSet(),
        substrings: MutableSet<String>,
        thirdPartySubstrings: MutableSet<String> = HashSet(),
        globs: MutableList<GlobUrlRule> = ArrayList(),
        cosmetics: MutableSet<String>
    ): Int {
        var parsedCount = 0
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 24 * 1024).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val raw = line!!.trim()
                if (raw.isEmpty() || raw.length > MAX_RULE_LINE_LENGTH ||
                    raw.startsWith("#") || raw.startsWith("!") || raw.startsWith("[")
                ) {
                    continue
                }

                when (format) {
                    FilterFormat.HOSTS -> {
                        val domain = parseHostsLine(raw)
                        if (domain != null) {
                            domains.add(domain)
                            parsedCount++
                        }
                    }
                    FilterFormat.DOMAINS -> {
                        val clean = raw.substringBefore('#').trim().lowercase(Locale.ROOT)
                            .removePrefix("*.")
                            .removePrefix(".")
                        if (isValidDomain(clean)) {
                            domains.add(clean)
                            parsedCount++
                        }
                    }
                    FilterFormat.UBLOCK -> {
                        if (parseUblockLine(
                                raw, domains, thirdPartyDomains, exceptions, thirdPartyExceptions,
                                substrings, thirdPartySubstrings, globs, cosmetics
                            )
                        ) {
                            parsedCount++
                        }
                    }
                }
            }
        }
        return parsedCount
    }

    internal fun parseHostsLine(raw: String): String? {
        val noComment = raw.substringBefore('#').trim()
        if (noComment.isEmpty()) return null
        val parts = noComment.split(WHITESPACE_REGEX)
        val candidate = when {
            parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1" || parts[0] == "::" || parts[0] == "::1") ->
                parts[1]
            parts.size == 1 -> parts[0]
            else -> return null
        }.lowercase(Locale.ROOT).removePrefix("*.")

        if (candidate in IGNORED_HOSTS || !isValidDomain(candidate)) return null
        return candidate
    }

    internal fun parseUblockLine(
        raw: String,
        domains: MutableSet<String>,
        thirdPartyDomains: MutableSet<String> = HashSet(),
        exceptions: MutableSet<String>,
        thirdPartyExceptions: MutableSet<String> = HashSet(),
        substrings: MutableSet<String>,
        thirdPartySubstrings: MutableSet<String> = HashSet(),
        globs: MutableList<GlobUrlRule> = ArrayList(),
        cosmetics: MutableSet<String>
    ): Boolean {
        // Skip scriptlets, extended CSS, or HTML filtering rules that WebView doesn't natively evaluate
        if (raw.contains("#@#") || raw.contains("##+js") || raw.contains("#?#") ||
            raw.contains("$$") || raw.contains("#\$#")
        ) {
            return false
        }

        // Pure generic cosmetic rule: ##.selector or ###id
        if (raw.startsWith("##")) {
            val selector = raw.substring(2).trim()
            if (selector.isNotEmpty() && selector.length <= 120 && !selector.contains(":has(")) {
                if (cosmetics.size < MAX_COSMETIC_SELECTORS) {
                    cosmetics.add(selector)
                }
                return true
            }
            return false
        }
        // Skip domain-scoped cosmetic rules in global stylesheet
        if (raw.contains("##")) return false

        // Parse filter options after '$'
        val isException = raw.startsWith("@@")
        val ruleNoPrefix = if (isException) raw.substring(2) else raw
        val dollarIdx = ruleNoPrefix.lastIndexOf('$')
        var pattern = if (dollarIdx != -1) ruleNoPrefix.substring(0, dollarIdx) else ruleNoPrefix
        val optionsRaw = if (dollarIdx != -1) ruleNoPrefix.substring(dollarIdx + 1).lowercase(Locale.ROOT) else ""

        var thirdPartyOnly = false
        if (optionsRaw.isNotEmpty()) {
            // Skip regex modifier or header/redirect/CSP/popup-only options that can't be applied safely globally
            val opts = optionsRaw.split(',')
            for (opt in opts) {
                val o = opt.trim()
                when {
                    o == "third-party" || o == "3p" -> thirdPartyOnly = true
                    o == "first-party" || o == "1p" || o == "~third-party" || o == "~3p" -> return false
                    o.startsWith("domain=") -> return false // domain-scoped rules shouldn't apply globally
                    o.startsWith("redirect=") || o.startsWith("redirect-rule=") -> return false
                    o.startsWith("removeparam=") || o.startsWith("csp=") -> return false
                    o == "badfilter" || o == "document" || o == "doc" || o == "popup" || o == "popunder" -> return false
                    o == "elemhide" || o == "generichide" || o == "specifichide" -> return false
                    o == "empty" || o == "mp4" || o == "important" || o == "match-case" ||
                        o == "script" || o == "js" || o == "image" || o == "img" ||
                        o == "xmlhttprequest" || o == "xhr" || o == "fetch" ||
                        o == "subdocument" || o == "frame" || o == "stylesheet" || o == "css" ||
                        o == "media" || o == "beacon" || o == "ping" || o == "other" ||
                        o == "font" || o == "websocket" || o == "object" || o == "object-subrequest" -> {
                        // Supported or safe resource-level filter
                    }
                    o.startsWith("~") -> {
                        // Negated type like ~image or ~script: allow parsing conservatively only for exceptions
                        if (!isException) return false
                    }
                    else -> {
                        // Unknown option — skip rather than risk false positives
                        return false
                    }
                }
            }
        }

        // Ignore regex rules /.../
        if (pattern.startsWith("/") && pattern.endsWith("/") && pattern.length > 2) return false

        // Exception rule: @@||example.com^
        if (isException) {
            if (pattern.startsWith("||")) {
                val domain = extractAdblockDomain(pattern.removePrefix("||"))
                if (domain != null) {
                    if (thirdPartyOnly) thirdPartyExceptions.add(domain) else exceptions.add(domain)
                    return true
                }
            }
            return false
        }

        // Network domain rule: ||example.com^ or ||example.com/path
        if (pattern.startsWith("||")) {
            val body = pattern.removePrefix("||")
            val caretIdx = body.indexOf('^')
            val slashIdx = body.indexOf('/')
            if (slashIdx == -1 || (caretIdx != -1 && caretIdx < slashIdx)) {
                val domain = extractAdblockDomain(body)
                if (domain != null) {
                    if (thirdPartyOnly) thirdPartyDomains.add(domain) else domains.add(domain)
                    return true
                }
                return false
            }
            val cleaned = body.trimEnd('^').lowercase(Locale.ROOT)
            return addUrlPattern(cleaned, thirdPartyOnly, substrings, thirdPartySubstrings, globs)
        }

        // Scheme-anchored rule: |https://example.com/...
        if (pattern.startsWith("|http://") || pattern.startsWith("|https://")) {
            val stripped = pattern.removePrefix("|").removePrefix("https://").removePrefix("http://")
                .trimEnd('^').lowercase(Locale.ROOT)
            return addUrlPattern(stripped, thirdPartyOnly, substrings, thirdPartySubstrings, globs)
        }

        // Generic path/substring or glob rules: only clean path rules or long specific dotted patterns
        pattern = pattern.trimEnd('^').lowercase(Locale.ROOT)
        val isSafePath = pattern.startsWith("/") && !pattern.startsWith("//") && pattern.length in 6..120
        val isSafeDotted = pattern.startsWith(".") && pattern.length in 8..100 &&
            !pattern.startsWith(".com/") && !pattern.startsWith(".net/") && !pattern.startsWith(".org/")
        if ((isSafePath || isSafeDotted) && !pattern.startsWith(" ")) {
            return addUrlPattern(pattern, thirdPartyOnly, substrings, thirdPartySubstrings, globs)
        }

        return false
    }

    private fun addUrlPattern(
        rawPattern: String,
        thirdPartyOnly: Boolean,
        substrings: MutableSet<String>,
        thirdPartySubstrings: MutableSet<String>,
        globs: MutableList<GlobUrlRule>
    ): Boolean {
        val cleaned = rawPattern.replace("^", "/")
        if (cleaned.length !in 5..110) return false
        if (!cleaned.contains('*')) {
            val target = if (thirdPartyOnly) thirdPartySubstrings else substrings
            if (target.size < MAX_SUBSTRINGS) {
                target.add(cleaned)
                return true
            }
            return false
        }
        if (globs.size >= MAX_GLOB_RULES) return false
        val parts = cleaned.split('*').filter { it.length >= 3 }
        if (parts.isEmpty()) return false
        val anchor = parts.maxByOrNull { it.length } ?: return false
        if (anchor.length < 4) return false
        globs.add(GlobUrlRule(cleaned, parts, anchor, thirdPartyOnly))
        return true
    }

    private fun extractAdblockDomain(input: String): String? {
        val beforeOptions = input.substringBefore('$')
        val candidate = beforeOptions.substringBefore('^').substringBefore('/').trim().lowercase(Locale.ROOT)
        if (candidate.contains('*') || !isValidDomain(candidate)) return null
        return candidate
    }

    private fun isValidDomain(domain: String): Boolean {
        if (domain.length < 4 || domain.length > 253) return false
        if (!domain.contains('.')) return false
        if (domain.startsWith('.') || domain.endsWith('.')) return false
        for (c in domain) {
            if (!(c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-' || c == '_')) {
                return false
            }
        }
        return true
    }

    fun shouldBlock(
        requestUrl: String,
        pageUrl: String?,
        isMainFrame: Boolean,
        refererUrl: String? = null
    ): BlockDecision {
        if (!globalEnabled) return BlockDecision(false)

        val lowerUrl = requestUrl.lowercase(Locale.ROOT)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) {
            return BlockDecision(false)
        }

        // Fall back to HTTP Referer if tab.url hasn't been updated on the UI thread yet
        val effectivePageUrl = when {
            !pageUrl.isNullOrBlank() &&
                !pageUrl.startsWith("helium:", ignoreCase = true) &&
                !pageUrl.startsWith("about:", ignoreCase = true) -> pageUrl
            !refererUrl.isNullOrBlank() -> refererUrl
            else -> pageUrl
        }

        val pageHost = effectivePageUrl?.let { LanGuard.extractHost(it)?.trimEnd('.') }
        val reqHost = LanGuard.extractHost(requestUrl)?.trimEnd('.') ?: return BlockDecision(false)

        val shieldCheckHost = if (isMainFrame) reqHost else (pageHost ?: reqHost)
        if (isSiteDisabled(shieldCheckHost)) {
            return BlockDecision(false)
        }

        // 1. Block Outsider Intrusion onto LAN
        if (lanProtectionEnabled && !(pageHost != null && isSiteDisabled(pageHost)) &&
            LanGuard.isOutsiderLanIntrusion(effectivePageUrl, requestUrl)
        ) {
            recordBlock()
            return BlockDecision(
                blocked = true,
                reason = "LAN Intrusion Blocked",
                matchedRule = "lan-block -> $reqHost"
            )
        }

        // Never block essential OAuth, identity, or CAPTCHA domains
        if (matchesDomainHierarchy(reqHost, ESSENTIAL_AUTH_DOMAINS)) {
            return BlockDecision(false)
        }

        // Protect YouTube video streams, thumbnails, avatars, and player APIs from false positives
        // in downloaded lists — ONLY block explicit verified YouTube ad endpoints.
        if (isYoutubeProtectedHost(reqHost)) {
            if (!isMainFrame && isYoutubeAdRequest(lowerUrl, reqHost)) {
                recordBlock()
                return BlockDecision(
                    blocked = true,
                    reason = "YouTube Ad",
                    matchedRule = reqHost
                )
            }
            return BlockDecision(false)
        }

        val isThirdParty = pageHost == null || registrableDomain(reqHost) != registrableDomain(pageHost)

        // Exception whitelists
        if (matchesDomainHierarchy(reqHost, exceptionDomains)) {
            return BlockDecision(false)
        }
        if (isThirdParty && matchesDomainHierarchy(reqHost, thirdPartyExceptionDomains)) {
            return BlockDecision(false)
        }

        if (!isMainFrame || pageHost == null || pageHost != reqHost) {
            // 2. O(labels) domain & parent-domain lookup (always-block)
            val matchedDomain = findMatchedDomain(reqHost, blockedDomains)
            if (matchedDomain != null) {
                recordBlock()
                return BlockDecision(
                    blocked = true,
                    reason = "Tracker / Ad Domain",
                    matchedRule = matchedDomain
                )
            }

            // 2b. Third-party-only domain lookup ($third-party / $3p)
            if (isThirdParty) {
                val matched3p = findMatchedDomain(reqHost, thirdPartyBlockedDomains)
                if (matched3p != null) {
                    recordBlock()
                    return BlockDecision(
                        blocked = true,
                        reason = "3rd-Party Tracker",
                        matchedRule = matched3p
                    )
                }
            }

            // 3. YouTube-specific ad & telemetry endpoints (e.g. doubleclick/googlesyndication)
            if (!isMainFrame && isYoutubeAdRequest(lowerUrl, reqHost)) {
                recordBlock()
                return BlockDecision(
                    blocked = true,
                    reason = "YouTube Ad",
                    matchedRule = reqHost
                )
            }

            // 4. URL path/substring & glob filters (subresources)
            if (!isMainFrame) {
                val urlNoQuery = lowerUrl.substringBefore('?')
                for (sub in urlSubstrings) {
                    val target = if (sub.contains('?')) lowerUrl else urlNoQuery
                    if (target.contains(sub)) {
                        recordBlock()
                        return BlockDecision(
                            blocked = true,
                            reason = "uBlock Filter",
                            matchedRule = sub
                        )
                    }
                }
                if (isThirdParty) {
                    for (sub in thirdPartySubstrings) {
                        val target = if (sub.contains('?')) lowerUrl else urlNoQuery
                        if (target.contains(sub)) {
                            recordBlock()
                            return BlockDecision(
                                blocked = true,
                                reason = "3rd-Party Filter",
                                matchedRule = sub
                            )
                        }
                    }
                }
                for (glob in urlGlobs) {
                    if (glob.thirdPartyOnly && !isThirdParty) continue
                    if (lowerUrl.contains(glob.anchor) && matchesGlobParts(lowerUrl, glob.parts)) {
                        recordBlock()
                        return BlockDecision(
                            blocked = true,
                            reason = "Pattern Filter",
                            matchedRule = glob.raw
                        )
                    }
                }
            }
        }

        return BlockDecision(false)
    }

    private fun matchesGlobParts(url: String, parts: List<String>): Boolean {
        var idx = 0
        for (part in parts) {
            val found = url.indexOf(part, idx)
            if (found == -1) return false
            idx = found + part.length
        }
        return true
    }

    internal fun registrableDomain(rawHost: String): String {
        val host = rawHost.lowercase(Locale.ROOT).trimEnd('.')
        val labels = host.split('.')
        if (labels.size <= 2) return host
        val lastTwo = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
        return if (lastTwo in MULTI_PART_TLDS && labels.size >= 3) {
            "${labels[labels.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun isYoutubeAdRequest(lowerUrl: String, reqHost: String): Boolean {
        if (reqHost == "ad.youtube.com" || reqHost == "ads.youtube.com" ||
            reqHost == "doubleclick.net" || reqHost.endsWith(".doubleclick.net") ||
            reqHost == "googlesyndication.com" || reqHost.endsWith(".googlesyndication.com") ||
            reqHost == "googleadservices.com" || reqHost.endsWith(".googleadservices.com") ||
            reqHost == "s0.2mdn.net" || reqHost == "adservice.google.com"
        ) {
            return true
        }
        if (reqHost.endsWith("youtube.com") || reqHost.endsWith("youtube-nocookie.com")) {
            return lowerUrl.contains("/api/stats/ads") ||
                lowerUrl.contains("/pagead/") ||
                lowerUrl.contains("/ptracking") ||
                lowerUrl.contains("/pcs/activeview") ||
                lowerUrl.contains("/get_midroll_") ||
                lowerUrl.contains("/youtubei/v1/player/ad_break") ||
                (lowerUrl.contains("/api/stats/qoe") && (lowerUrl.contains("adcontext=") || lowerUrl.contains("adformat="))) ||
                ((lowerUrl.contains("/error_204?") || lowerUrl.contains("/generate_204?")) && lowerUrl.contains("ad_"))
        }
        return false
    }

    fun isYoutubeHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase(Locale.ROOT).trimEnd('.')
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "youtu.be" || h.endsWith(".youtube-nocookie.com")
    }

    private fun isYoutubeProtectedHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).trimEnd('.')
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "youtu.be" || h.endsWith(".youtube-nocookie.com") ||
            h == "googlevideo.com" || h.endsWith(".googlevideo.com") ||
            h == "ytimg.com" || h.endsWith(".ytimg.com") ||
            h == "ggpht.com" || h.endsWith(".ggpht.com")
    }

    /**
     * Lightweight uBlock-style surrogate stubs for common ad/analytics globals plus
     * real network-error cancellation (like net::ERR_BLOCKED_BY_CLIENT) for fetch,
     * XMLHttpRequest, and sendBeacon backed by HeliumBlockBridge.
     *
     * Skips fetch/XHR interception on YouTube and OAuth/CAPTCHA origins for zero breakage.
     */
    fun buildAdTrackerStubScript(disabledHosts: Set<String> = getDisabledSitesSnapshot()): String {
        val disabledJson = disabledHosts.mapNotNull { raw ->
            val clean = raw.trim().lowercase(Locale.ROOT).removePrefix("www.")
            if (clean.isEmpty() || !clean.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) {
                null
            } else {
                "'$clean'"
            }
        }.joinToString(",")
        val authJson = ESSENTIAL_AUTH_DOMAINS.joinToString(",") { "'$it'" }
        return """
            (function(){
              'use strict';
              try {
                if (window.__heliumStubsInstalled) return;
                window.__heliumStubsInstalled = true;
                var h = (location.hostname || '').toLowerCase().replace(/^www\./, '');
                var d = [$disabledJson];
                for (var i = 0; i < d.length; i++) {
                  if (h === d[i] || h.endsWith('.' + d[i])) return;
                }
                var noop = function() {};
                if (typeof window.adsbygoogle === 'undefined') {
                  window.adsbygoogle = [];
                  window.adsbygoogle.push = function() { return 0; };
                  window.adsbygoogle.loaded = true;
                }
                if (typeof window.ga === 'undefined') {
                  var ga = function() { (ga.q = ga.q || []).push(arguments); };
                  ga.q = []; ga.l = Date.now();
                  ga.getAll = function() { return []; };
                  ga.getByName = function() { return { get: noop, set: noop, send: noop }; };
                  window.ga = ga;
                }
                if (typeof window.gtag === 'undefined') { window.gtag = noop; }
                if (typeof window.fbq === 'undefined') {
                  var fbq = function() {}; fbq.push = noop; fbq.loaded = true; fbq.queue = [];
                  window.fbq = fbq;
                  window._fbq = fbq;
                }
                if (typeof window.hj === 'undefined') { window.hj = noop; }
                if (typeof window.clarity === 'undefined') { window.clarity = noop; }
                if (typeof window.ttq === 'undefined') { window.ttq = { load: noop, page: noop, track: noop, identify: noop }; }
                if (typeof window.pintrk === 'undefined') { window.pintrk = noop; }
                if (typeof window.snaptr === 'undefined') { window.snaptr = noop; }
                if (typeof window.uetq === 'undefined') { window.uetq = []; window.uetq.push = noop; }

                // Skip JS fetch/XHR blocking on YouTube & OAuth/CAPTCHA origins (handled safely natively)
                var isProtectedSite = (
                  h === 'youtube.com' || h.endsWith('.youtube.com') ||
                  h === 'youtu.be' || h.endsWith('.youtube-nocookie.com')
                );
                if (!isProtectedSite) {
                  var authList = [$authJson];
                  for (var a = 0; a < authList.length; a++) {
                    if (h === authList[a] || h.endsWith('.' + authList[a])) {
                      isProtectedSite = true;
                      break;
                    }
                  }
                }

                var resolveReqUrl = function(raw) {
                  try {
                    if (!raw) return '';
                    if (typeof raw === 'string') return new URL(raw, location.href).href;
                    if (typeof URL !== 'undefined' && raw instanceof URL) return raw.href;
                    if (typeof raw === 'object' && raw.url) return new URL(String(raw.url), location.href).href;
                  } catch(e) {}
                  return '';
                };

                var isBlockedByHelium = function(rawUrl) {
                  try {
                    var bridge = window.$BLOCK_JS_INTERFACE;
                    if (!bridge || typeof bridge.shouldBlockUrl !== 'function') return false;
                    var resolved = resolveReqUrl(rawUrl);
                    if (!resolved) return false;
                    if (resolved.indexOf('http://') !== 0 && resolved.indexOf('https://') !== 0) return false;
                    return Boolean(bridge.shouldBlockUrl(resolved, location.href));
                  } catch(e) {
                    return false;
                  }
                };

                if (!isProtectedSite && typeof window.fetch === 'function') {
                  var origFetch = window.fetch;
                  window.fetch = function(input, init) {
                    if (isBlockedByHelium(input)) {
                      return Promise.reject(new TypeError('Failed to fetch'));
                    }
                    return origFetch.apply(this, arguments);
                  };
                }

                if (!isProtectedSite && typeof XMLHttpRequest !== 'undefined') {
                  var origOpen = XMLHttpRequest.prototype.open;
                  var origSend = XMLHttpRequest.prototype.send;
                  XMLHttpRequest.prototype.open = function(method, url) {
                    try { this.__heliumBlockedUrl = isBlockedByHelium(url); } catch(e) { this.__heliumBlockedUrl = false; }
                    return origOpen.apply(this, arguments);
                  };
                  XMLHttpRequest.prototype.send = function() {
                    if (this.__heliumBlockedUrl) {
                      var self = this;
                      setTimeout(function() {
                        try {
                          Object.defineProperty(self, 'readyState', { value: 4, configurable: true });
                          Object.defineProperty(self, 'status', { value: 0, configurable: true });
                          Object.defineProperty(self, 'responseText', { value: '', configurable: true });
                        } catch(e) {}
                        try {
                          if (typeof self.onreadystatechange === 'function') self.onreadystatechange();
                        } catch(e) {}
                        try {
                          self.dispatchEvent(new Event('error'));
                          self.dispatchEvent(new Event('loadend'));
                        } catch(e) {}
                      }, 0);
                      return;
                    }
                    return origSend.apply(this, arguments);
                  };
                }

                if (navigator && typeof navigator.sendBeacon === 'function') {
                  var origBeacon = navigator.sendBeacon.bind(navigator);
                  navigator.sendBeacon = function(url, data) {
                    if (isBlockedByHelium(url)) return false;
                    return origBeacon(url, data);
                  };
                }
              } catch(e) {}
            })();
        """.trimIndent()
    }

    fun buildYoutubeAdblockScript(pageHost: String?): String? {
        if (!globalEnabled) return null
        if (pageHost != null && (!isYoutubeHost(pageHost) || isSiteDisabled(pageHost))) return null
        return """
            (function(){
              'use strict';
              try {
                var AD_STYLE_ID = 'helium-yt-adblock-css';
                var injectCss = function() {
                  if (document.getElementById(AD_STYLE_ID)) return;
                  var root = document.head || document.documentElement;
                  if (!root) return;
                  var st = document.createElement('style');
                  st.id = AD_STYLE_ID;
                  st.textContent = [
                    'ytm-promoted-sparkles-web-renderer',
                    'ytm-promoted-sparkles-text-search-renderer',
                    'ytm-promoted-video-renderer',
                    'ytm-companion-slot-renderer',
                    'ytm-companion-ad-renderer',
                    'ytm-ad-slot-renderer',
                    'ytm-statement-banner-renderer',
                    'ytm-in-feed-ad-layout-renderer',
                    'ytm-reel-multi-format-link-renderer',
                    'ytm-reel-player-overlay-renderer .ad-badge',
                    'ytm-rich-item-renderer:has(ytm-ad-slot-renderer)',
                    'ytm-rich-item-renderer:has(ad-slot-renderer)',
                    'ytm-item-section-renderer:has(ytm-ad-slot-renderer)',
                    'ytd-ad-slot-renderer',
                    'ytd-promoted-video-renderer',
                    'ytd-display-ad-renderer',
                    'ytd-in-feed-ad-layout-renderer',
                    'ytd-banner-promo-renderer',
                    'ytd-statement-banner-renderer',
                    'ytd-promoted-sparkles-web-renderer',
                    'ytd-compact-promoted-video-renderer',
                    'ytd-companion-slot-renderer',
                    'ytd-merch-shelf-renderer',
                    'ytd-rich-item-renderer:has(ad-slot-renderer)',
                    'ytd-rich-item-renderer:has(ytd-ad-slot-renderer)',
                    'ytd-engagement-panel-section-list-renderer[target-id="engagement-panel-ads"]',
                    'ytd-enforcement-message-view-model',
                    'ad-slot-renderer',
                    '[is-ad]',
                    '#masthead-ad',
                    '#player-ads',
                    '.ytp-ad-module',
                    '.ytp-ad-overlay-container',
                    '.ytp-ad-player-overlay-layout',
                    '.ytp-ad-text-overlay',
                    '.ytp-ad-action-interstitial',
                    '.ytp-ad-image-overlay',
                    '.ytp-ad-persistent-progress-bar-container',
                    '.ytp-featured-product'
                  ].join(',') + '{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;pointer-events:none!important;}';
                  root.appendChild(st);
                };
                injectCss();
                if (!document.getElementById(AD_STYLE_ID)) {
                  document.addEventListener('DOMContentLoaded', injectCss, { once: true });
                }

                var AD_RENDERER_KEYS = [
                  'adSlotRenderer',
                  'adInfoRenderer',
                  'instreamAdPlayerOverlayRenderer',
                  'promotedSparklesWebRenderer',
                  'promotedSparklesTextSearchRenderer',
                  'promotedVideoRenderer',
                  'inFeedAdLayoutRenderer',
                  'displayAdRenderer',
                  'bannerPromoRenderer',
                  'statementBannerRenderer',
                  'compactPromotedItemRenderer',
                  'compactPromotedVideoRenderer',
                  'playerLegacyDesktopYpcOfferRenderer'
                ];

                var isAdItem = function(item) {
                  if (!item || typeof item !== 'object') return false;
                  for (var k = 0; k < AD_RENDERER_KEYS.length; k++) {
                    if (AD_RENDERER_KEYS[k] in item) return true;
                  }
                  if (item.richItemRenderer && item.richItemRenderer.content &&
                      (item.richItemRenderer.content.adSlotRenderer ||
                       item.richItemRenderer.content.inFeedAdLayoutRenderer)) {
                    return true;
                  }
                  return false;
                };

                var CHILD_KEYS = [
                  'playerResponse', 'raw_player_response', 'args', 'contents', 'content',
                  'tabs', 'tabRenderer',
                  'singleColumnBrowseResultsRenderer', 'twoColumnBrowseResultsRenderer',
                  'twoColumnWatchNextResults', 'singleColumnWatchNextResults',
                  'secondaryResults', 'watchNextSecondaryResultsRenderer',
                  'results', 'sectionListRenderer', 'itemSectionRenderer',
                  'richGridRenderer', 'gridRenderer', 'shelfRenderer', 'items',
                  'onResponseReceivedEndpoints', 'onResponseReceivedActions',
                  'onResponseReceivedCommands', 'appendContinuationItemsAction',
                  'engagementPanels', 'entries', 'overlay', 'playerOverlays',
                  'reelSequenceItemRenderer', 'reelPlayerOverlayRenderer',
                  'reelShelfRenderer', 'reelWatchEndpoint'
                ];

                var pruneAds = function(obj, depth, seen) {
                  if (!obj || typeof obj !== 'object') return false;
                  depth = depth || 0;
                  if (depth > 18) return false;
                  if (!seen) seen = (typeof WeakSet === 'function') ? new WeakSet() : null;
                  if (seen) {
                    if (seen.has(obj)) return false;
                    seen.add(obj);
                  }
                  var changed = false;

                  if (Array.isArray(obj)) {
                    for (var i = obj.length - 1; i >= 0; i--) {
                      var el = obj[i];
                      if (isAdItem(el)) {
                        obj.splice(i, 1);
                        changed = true;
                      } else if (el && typeof el === 'object') {
                        if (pruneAds(el, depth + 1, seen)) changed = true;
                      }
                    }
                    return changed;
                  }

                  if (Array.isArray(obj.adPlacements) && obj.adPlacements.length > 0) {
                    obj.adPlacements = [];
                    changed = true;
                  }
                  if (Array.isArray(obj.playerAds) && obj.playerAds.length > 0) {
                    obj.playerAds = [];
                    changed = true;
                  }
                  if (Array.isArray(obj.adSlots) && obj.adSlots.length > 0) {
                    obj.adSlots = [];
                    changed = true;
                  }
                  var dropKeys = [
                    'adBreakHeartbeatParams', 'adBreakParams', 'ssapConfig', 'daiConfig',
                    'adRequestId', 'adLoggingData', 'adInfoRenderer',
                    'instreamAdPlayerOverlayRenderer'
                  ];
                  for (var dk = 0; dk < dropKeys.length; dk++) {
                    if (dropKeys[dk] in obj) {
                      delete obj[dropKeys[dk]];
                      changed = true;
                    }
                  }
                  if (obj.auxiliaryUi && obj.auxiliaryUi.messageRenderers &&
                      obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel) {
                    delete obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel;
                    changed = true;
                  }
                  if (obj.playerConfig && obj.playerConfig.adConfig) {
                    delete obj.playerConfig.adConfig;
                    changed = true;
                  }

                  for (var c = 0; c < CHILD_KEYS.length; c++) {
                    var key = CHILD_KEYS[c];
                    var child = obj[key];
                    if (child && typeof child === 'object') {
                      if (pruneAds(child, depth + 1, seen)) changed = true;
                    }
                  }
                  return changed;
                };

                var looksLikeAdPayload = function(txt) {
                  return typeof txt === 'string' && txt.length > 40 && (
                    txt.indexOf('"adPlacements"') !== -1 ||
                    txt.indexOf('"playerAds"') !== -1 ||
                    txt.indexOf('"adSlots"') !== -1 ||
                    txt.indexOf('"adBreakHeartbeatParams"') !== -1 ||
                    txt.indexOf('"adBreakParams"') !== -1 ||
                    txt.indexOf('"adSlotRenderer"') !== -1 ||
                    txt.indexOf('"adInfoRenderer"') !== -1 ||
                    txt.indexOf('"instreamAdPlayerOverlayRenderer"') !== -1 ||
                    txt.indexOf('"inFeedAdLayoutRenderer"') !== -1 ||
                    txt.indexOf('"ssapConfig"') !== -1 ||
                    txt.indexOf('"daiConfig"') !== -1 ||
                    txt.indexOf('"bkaEnforcementMessageViewModel"') !== -1 ||
                    txt.indexOf('"promotedVideoRenderer"') !== -1 ||
                    txt.indexOf('"promotedSparklesWebRenderer"') !== -1
                  );
                };

                var isYtApiUrl = function(url) {
                  if (!url) return false;
                  return url.indexOf('/youtubei/v1/player') !== -1 ||
                    url.indexOf('/youtubei/v1/next') !== -1 ||
                    url.indexOf('/youtubei/v1/browse') !== -1 ||
                    url.indexOf('/youtubei/v1/search') !== -1 ||
                    url.indexOf('/youtubei/v1/reel/') !== -1 ||
                    url.indexOf('/get_midroll_info') !== -1;
                };

                var pruneYtPlayerConfig = function() {
                  try {
                    var yp = window.ytplayer;
                    if (!yp || typeof yp !== 'object') return;
                    if (yp.bootstrapPlayerResponse && typeof yp.bootstrapPlayerResponse === 'object') {
                      pruneAds(yp.bootstrapPlayerResponse, 0, null);
                    }
                    if (yp.config && yp.config.args) {
                      var args = yp.config.args;
                      if (args.raw_player_response && typeof args.raw_player_response === 'object') {
                        pruneAds(args.raw_player_response, 0, null);
                      }
                      if (typeof args.player_response === 'string' && looksLikeAdPayload(args.player_response)) {
                        var parsed = JSON.parse(args.player_response);
                        if (pruneAds(parsed, 0, null)) {
                          args.player_response = JSON.stringify(parsed);
                        }
                      }
                    }
                  } catch(e) {}
                };

                if (!window.__heliumYtJsonHooked) {
                  window.__heliumYtJsonHooked = true;
                  var origParse = JSON.parse;
                  JSON.parse = function() {
                    var result = origParse.apply(this, arguments);
                    try {
                      var src = arguments[0];
                      if (result && typeof result === 'object' && looksLikeAdPayload(src)) {
                        pruneAds(result, 0, null);
                      }
                    } catch(e) {}
                    return result;
                  };
                }

                if (!window.__heliumYtInitHooked) {
                  window.__heliumYtInitHooked = true;
                  var initialPr = window.ytInitialPlayerResponse;
                  if (initialPr && typeof initialPr === 'object') pruneAds(initialPr, 0, null);
                  try {
                    Object.defineProperty(window, 'ytInitialPlayerResponse', {
                      configurable: true,
                      enumerable: true,
                      get: function() { return initialPr; },
                      set: function(val) {
                        if (val && typeof val === 'object') pruneAds(val, 0, null);
                        initialPr = val;
                      }
                    });
                  } catch(e) {}

                  var initialData = window.ytInitialData;
                  if (initialData && typeof initialData === 'object') pruneAds(initialData, 0, null);
                  try {
                    Object.defineProperty(window, 'ytInitialData', {
                      configurable: true,
                      enumerable: true,
                      get: function() { return initialData; },
                      set: function(val) {
                        if (val && typeof val === 'object') pruneAds(val, 0, null);
                        initialData = val;
                      }
                    });
                  } catch(e) {}
                }
                pruneYtPlayerConfig();

                if (!window.__heliumYtRespJsonHooked && typeof Response !== 'undefined') {
                  window.__heliumYtRespJsonHooked = true;
                  if (Response.prototype.json) {
                    var origJson = Response.prototype.json;
                    Response.prototype.json = function() {
                      var respUrl = '';
                      try { respUrl = this.url || ''; } catch(e) {}
                      var p = origJson.apply(this, arguments);
                      if (!isYtApiUrl(respUrl)) return p;
                      return p.then(function(data) {
                        try {
                          if (data && typeof data === 'object') pruneAds(data, 0, null);
                        } catch(e) {}
                        return data;
                      });
                    };
                  }
                  if (Response.prototype.text) {
                    var origText = Response.prototype.text;
                    Response.prototype.text = function() {
                      var respUrl = '';
                      try { respUrl = this.url || ''; } catch(e) {}
                      var p = origText.apply(this, arguments);
                      if (!isYtApiUrl(respUrl)) return p;
                      return p.then(function(txt) {
                        try {
                          if (looksLikeAdPayload(txt)) {
                            var obj = JSON.parse(txt);
                            if (pruneAds(obj, 0, null)) return JSON.stringify(obj);
                          }
                        } catch(e) {}
                        return txt;
                      });
                    };
                  }
                }

                if (!window.__heliumYtFetchHooked && typeof window.fetch === 'function') {
                  window.__heliumYtFetchHooked = true;
                  var origFetch = window.fetch;
                  window.fetch = function() {
                    var args = arguments;
                    var reqUrl = '';
                    try {
                      reqUrl = (typeof args[0] === 'string') ? args[0] : (args[0] && args[0].url) || '';
                    } catch(e) {}
                    if (!isYtApiUrl(reqUrl)) {
                      return origFetch.apply(this, args);
                    }
                    return origFetch.apply(this, args).then(function(resp) {
                      if (!resp || !resp.ok) return resp;
                      var ctype = '';
                      try { ctype = (resp.headers.get('content-type') || '').toLowerCase(); } catch(e) {}
                      if (ctype && ctype.indexOf('json') === -1 && ctype.indexOf('text') === -1) return resp;
                      return resp.clone().text().then(function(txt) {
                        try {
                          if (!looksLikeAdPayload(txt)) return resp;
                          var data = JSON.parse(txt);
                          if (!pruneAds(data, 0, null)) return resp;
                          var safeHeaders = new Headers(resp.headers);
                          safeHeaders.delete('content-encoding');
                          safeHeaders.delete('content-length');
                          safeHeaders.set('content-type', 'application/json; charset=UTF-8');
                          return new Response(JSON.stringify(data), {
                            status: resp.status,
                            statusText: resp.statusText,
                            headers: safeHeaders
                          });
                        } catch(e) {
                          return resp;
                        }
                      }).catch(function() { return resp; });
                    });
                  };
                }

                if (!window.__heliumYtXhrHooked && typeof XMLHttpRequest !== 'undefined') {
                  window.__heliumYtXhrHooked = true;
                  var origOpen = XMLHttpRequest.prototype.open;
                  XMLHttpRequest.prototype.open = function(method, url) {
                    try { this.__heliumUrl = String(url || ''); } catch(e) {}
                    return origOpen.apply(this, arguments);
                  };
                  var textDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText');
                  if (textDesc && textDesc.get) {
                    Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
                      configurable: true,
                      get: function() {
                        if (this.responseType && this.responseType !== 'text') {
                          return textDesc.get.call(this);
                        }
                        var raw = textDesc.get.call(this);
                        try {
                          if (this.readyState === 4 && isYtApiUrl(this.__heliumUrl) && looksLikeAdPayload(raw)) {
                            var obj = JSON.parse(raw);
                            if (pruneAds(obj, 0, null)) return JSON.stringify(obj);
                          }
                        } catch(e) {}
                        return raw;
                      }
                    });
                  }
                  var respDesc = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'response');
                  if (respDesc && respDesc.get) {
                    Object.defineProperty(XMLHttpRequest.prototype, 'response', {
                      configurable: true,
                      get: function() {
                        var raw = respDesc.get.call(this);
                        try {
                          if (this.readyState === 4 && isYtApiUrl(this.__heliumUrl)) {
                            if (this.responseType === 'json' && raw && typeof raw === 'object') {
                              pruneAds(raw, 0, null);
                            } else if ((!this.responseType || this.responseType === 'text') && looksLikeAdPayload(raw)) {
                              var parsed = JSON.parse(raw);
                              if (pruneAds(parsed, 0, null)) return JSON.stringify(parsed);
                            }
                          }
                        } catch(e) {}
                        return raw;
                      }
                    });
                  }
                }

                if (!window.__heliumYtSkipTimer) {
                  window.__heliumYtSkipTimer = setInterval(function() {
                    try {
                      if (document.hidden) return;
                      if (!document.getElementById(AD_STYLE_ID)) injectCss();
                      pruneYtPlayerConfig();
                      var path = location.pathname || '';
                      if (path.indexOf('/watch') !== 0 && path.indexOf('/shorts') !== 0) return;

                      var skipBtns = document.querySelectorAll(
                        '.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern, ' +
                        '.ytp-ad-skip-button-slot button, .ytp-ad-skip-button-container button, ' +
                        '.ytp-ad-overlay-close-button, .ytm-ad-skip-button, ' +
                        'button[aria-label="Skip ad"], button[aria-label="Skip"], ' +
                        'button[aria-label*="Skip Ad" i], button[aria-label*="Omitir" i], button[aria-label*="Saltar" i]'
                      );
                      for (var i = 0; i < skipBtns.length; i++) {
                        try { skipBtns[i].click(); } catch(e) {}
                      }

                      var player = document.querySelector('#movie_player, .html5-video-player');
                      var video = player ? player.querySelector('video') : document.querySelector('video');
                      var adActive = Boolean(
                        player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'))
                      );
                      if (video) {
                        if (adActive) {
                          if (!window.__heliumAdMuted) {
                            window.__heliumPrevMuted = Boolean(video.muted);
                            window.__heliumAdMuted = true;
                            video.muted = true;
                          }
                          var dur = video.duration;
                          if (isFinite(dur) && dur > 0 && dur < 600 && video.currentTime < dur - 0.15) {
                            var skipKey = String(Math.round(dur * 10));
                            if (window.__heliumLastAdSkipKey !== skipKey) {
                              window.__heliumLastAdSkipKey = skipKey;
                              try { video.currentTime = dur; } catch(e) {}
                            }
                          }
                        } else {
                          window.__heliumLastAdSkipKey = '';
                          if (window.__heliumAdMuted) {
                            video.muted = Boolean(window.__heliumPrevMuted);
                            window.__heliumAdMuted = false;
                          }
                        }
                      }
                    } catch(e) {}
                  }, 300);
                }
              } catch(e) {}
            })();
        """.trimIndent()
    }

    private fun matchesDomainHierarchy(host: String, set: Set<String>): Boolean {
        return findMatchedDomain(host, set) != null
    }

    private fun findMatchedDomain(host: String, set: Set<String>): String? {
        if (set.isEmpty()) return null
        var current = host
        while (true) {
            if (set.contains(current)) return current
            val dot = current.indexOf('.')
            if (dot == -1 || dot == current.lastIndex) break
            current = current.substring(dot + 1)
        }
        return null
    }

    private fun recordBlock() {
        val updated = totalBlockedLifetime.incrementAndGet()
        if (updated % 10 == 0) {
            prefs.edit().putInt(KEY_LIFETIME_BLOCKED, updated).apply()
        }
    }

    fun persistStats() {
        prefs.edit().putInt(KEY_LIFETIME_BLOCKED, totalBlockedLifetime.get()).apply()
    }

    fun emptyBlockedResponse(requestUrl: String = "", pageUrl: String? = null): WebResourceResponse {
        val lowerUrl = requestUrl.lowercase(Locale.ROOT)
        val lowerPath = lowerUrl.substringBefore('?').substringBefore('#')
        val isYoutubeCtx = isYoutubeHost(pageUrl?.let { LanGuard.extractHost(it) }) ||
            lowerUrl.contains("youtube.com/") || lowerUrl.contains("youtube-nocookie.com/")
        val headers = mapOf(
            "X-Helium-Blocked" to "1",
            "X-Content-Type-Options" to "nosniff",
            "Cache-Control" to "no-store"
        )
        // Return clean 200 empty stubs for YouTube ad endpoints so playback never enters an error state
        if (isYoutubeCtx) {
            return when {
                lowerPath.endsWith(".json") || lowerUrl.contains("/youtubei/v1/player/ad_break") -> WebResourceResponse(
                    "application/json", "utf-8", 200, "OK", headers,
                    ByteArrayInputStream("{}".toByteArray(Charsets.UTF_8))
                )
                lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") -> WebResourceResponse(
                    "text/javascript", "utf-8", 200, "OK", headers,
                    ByteArrayInputStream(ByteArray(0))
                )
                else -> WebResourceResponse(
                    "text/plain", "utf-8", 200, "OK", headers,
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }
        return when {
            lowerPath.endsWith(".json") -> WebResourceResponse(
                "application/json", "utf-8", 403, "Blocked", headers,
                ByteArrayInputStream(ByteArray(0))
            )
            lowerPath.endsWith(".css") -> WebResourceResponse(
                "text/css", "utf-8", 403, "Blocked", headers,
                ByteArrayInputStream(ByteArray(0))
            )
            lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") -> WebResourceResponse(
                "text/javascript", "utf-8", 403, "Blocked", headers,
                ByteArrayInputStream(ByteArray(0))
            )
            else -> WebResourceResponse(
                "text/plain", "utf-8", 403, "Blocked", headers,
                ByteArrayInputStream(ByteArray(0))
            )
        }
    }

    fun buildCosmeticCssScript(pageHost: String?): String? {
        if (!globalEnabled || !cosmeticFilteringEnabled) return null
        if (pageHost != null) {
            val normHost = normalizeHost(pageHost)
            // YouTube uses its own precision-tuned ad CSS; skip generic EasyList selectors there
            if (isYoutubeHost(normHost) || isSiteDisabled(normHost) ||
                matchesDomainHierarchy(normHost, ESSENTIAL_AUTH_DOMAINS)
            ) {
                return null
            }
        }
        val selectors = cosmeticSelectors.take(MAX_INJECTED_COSMETICS)
        if (selectors.isEmpty()) return null
        val css = selectors.joinToString(",") + "{display:none!important;visibility:hidden!important;}"
        val escapedCss = css.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "")
        return """
            (function(){
              try {
                if (document.getElementById('helium-cosmetic')) return;
                var s = document.createElement('style');
                s.id = 'helium-cosmetic';
                s.textContent = '$escapedCss';
                (document.head || document.documentElement).appendChild(s);
              } catch(e) {}
            })();
        """.trimIndent()
    }

    fun isSiteDisabled(host: String): Boolean {
        val clean = normalizeHost(host)
        return disabledSites.contains(clean) || disabledSites.contains(host.lowercase(Locale.ROOT))
    }

    fun setSiteShieldEnabled(host: String, enabled: Boolean) {
        val clean = normalizeHost(host)
        if (enabled) {
            disabledSites.remove(clean)
            disabledSites.remove(host.lowercase(Locale.ROOT))
        } else {
            disabledSites.add(clean)
        }
        prefs.edit().putStringSet(KEY_DISABLED_SITES, disabledSites.toSet()).apply()
    }

    fun isListEnabled(id: String): Boolean {
        val default = FilterListCatalog.ALL_SOURCES.firstOrNull { it.id == id }?.defaultEnabled ?: false
        return prefs.getBoolean("list_enabled_$id", default)
    }

    fun setListEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("list_enabled_$id", enabled).apply()
    }

    fun getListRuleCount(id: String): Int = prefs.getInt("list_count_$id", 0)

    fun getListLastUpdated(id: String): Long = prefs.getLong("list_updated_$id", 0L)

    fun getTotalActiveRulesCount(): Int =
        blockedDomains.size + thirdPartyBlockedDomains.size + urlSubstrings.size +
            thirdPartySubstrings.size + urlGlobs.size + cosmeticSelectors.size

    fun getRuleCountSummary(): String {
        val domCount = blockedDomains.size + thirdPartyBlockedDomains.size
        val urlCount = urlSubstrings.size + thirdPartySubstrings.size + urlGlobs.size
        return "$domCount domains • $urlCount URL rules • ${cosmeticSelectors.size} CSS"
    }

    suspend fun updateEnabledLists(
        onProgress: (listName: String, index: Int, total: Int) -> Unit = { _, _, _ -> }
    ): ListUpdateResult = withContext(Dispatchers.IO) {
        val targets = FilterListCatalog.ALL_SOURCES.filter { isListEnabled(it.id) }
        val semaphore = Semaphore(4)
        val completed = AtomicInteger(0)
        val reloadLock = Any()

        val outcomes = coroutineScope {
            targets.map { source ->
                async {
                    semaphore.withPermit {
                        val result = downloadAndSaveList(source)
                        val done = completed.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            onProgress(source.name, done, targets.size)
                        }
                        if (result.isSuccess) {
                            // Make newly downloaded rules live immediately as fast lists complete
                            synchronized(reloadLock) { reloadAllRulesInternal() }
                            Triple(true, "✓ ${source.name}: ${result.getOrDefault(0)} rules", source.id)
                        } else {
                            Triple(false, "✗ ${source.name}: ${result.exceptionOrNull()?.message ?: "Error"}", source.id)
                        }
                    }
                }
            }.awaitAll()
        }

        val succeeded = outcomes.count { it.first }
        val failed = outcomes.count { !it.first }
        val details = outcomes.map { it.second }

        ListUpdateResult(
            succeeded = succeeded,
            failed = failed,
            totalRulesLoaded = getTotalActiveRulesCount(),
            details = details
        )
    }

    private fun downloadAndSaveList(source: FilterListSource): Result<Int> {
        return runCatching {
            var currentUrl = source.url
            var redirects = 0
            var conn: HttpURLConnection? = null
            try {
                while (true) {
                    val parsed = URL(currentUrl)
                    val protocol = parsed.protocol.lowercase(Locale.ROOT)
                    if (protocol != "https" && protocol != "http") {
                        throw IllegalArgumentException("Unsupported scheme: $protocol")
                    }
                    conn = (parsed.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15_000
                        readTimeout = 25_000
                        instanceFollowRedirects = false
                        setRequestProperty("Accept-Encoding", "gzip")
                        setRequestProperty("User-Agent", "Helium-Android/${BuildConfig.VERSION_NAME}")
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")
                        conn.disconnect()
                        conn = null
                        if (location.isNullOrBlank() || redirects >= 5) {
                            throw IllegalStateException("Too many redirects (HTTP $code)")
                        }
                        currentUrl = URL(parsed, location).toString()
                        redirects++
                        continue
                    }
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code")
                    }
                    break
                }

                val activeConn = conn
                val rawStream = if ("gzip".equals(activeConn.contentEncoding, ignoreCase = true)) {
                    GZIPInputStream(activeConn.inputStream)
                } else {
                    activeConn.inputStream
                }

                val targetFile = File(filtersDir, source.fileName)
                val tempFile = File(filtersDir, "${source.fileName}.tmp")
                var linesCount = 0
                rawStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                val d = HashSet<String>()
                val d3 = HashSet<String>()
                val e = HashSet<String>()
                val e3 = HashSet<String>()
                val s = HashSet<String>()
                val s3 = HashSet<String>()
                val g = ArrayList<GlobUrlRule>()
                val c = HashSet<String>()
                tempFile.inputStream().use { stream ->
                    linesCount = parseStream(stream, source.format, d, d3, e, e3, s, s3, g, c)
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }

                prefs.edit()
                    .putInt("list_count_${source.id}", linesCount)
                    .putLong("list_updated_${source.id}", System.currentTimeMillis())
                    .apply()
                linesCount
            } finally {
                conn?.disconnect()
            }
        }
    }

    companion object {
        const val BLOCK_JS_INTERFACE = "HeliumBlockBridge"
        private const val KEY_GLOBAL_ENABLED = "global_enabled"
        private const val KEY_LAN_BLOCK_ENABLED = "lan_block_enabled"
        private const val KEY_COSMETIC_ENABLED = "cosmetic_enabled"
        private const val KEY_DISABLED_SITES = "disabled_sites"
        private const val KEY_LIFETIME_BLOCKED = "lifetime_blocked"
        private const val MAX_COSMETIC_SELECTORS = 1400
        private const val MAX_INJECTED_COSMETICS = 500
        private const val MAX_SUBSTRINGS = 8000
        private const val MAX_GLOB_RULES = 1500
        private const val MAX_RULE_LINE_LENGTH = 512
        private const val AUTO_UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val IGNORED_HOSTS = setOf(
            "localhost", "localhost.localdomain", "local", "broadcasthost",
            "0.0.0.0", "127.0.0.1", "::1", "ip6-localhost", "ip6-loopback"
        )

        private val MULTI_PART_TLDS = setOf(
            "co.uk", "org.uk", "ac.uk", "gov.uk",
            "com.au", "net.au", "org.au",
            "com.br", "net.br", "org.br",
            "com.mx", "org.mx", "co.jp", "ne.jp", "or.jp",
            "co.in", "net.in", "org.in",
            "com.ar", "co.za", "co.nz", "co.kr", "com.cn", "com.tw", "com.tr"
        )

        private val ESSENTIAL_AUTH_DOMAINS = setOf(
            "accounts.google.com",
            "accounts.youtube.com",
            "oauth2.googleapis.com",
            "apis.google.com",
            "ssl.gstatic.com",
            "www.gstatic.com",
            "fonts.googleapis.com",
            "fonts.gstatic.com",
            "login.microsoftonline.com",
            "login.live.com",
            "appleid.apple.com",
            "auth0.com",
            "clerk.accounts.dev",
            "challenges.cloudflare.com",
            "hcaptcha.com",
            "recaptcha.net",
            "www.recaptcha.net"
        )

        private val DEFAULT_COSMETIC_SELECTORS = listOf(
            ".adsbygoogle",
            "ins.adsbygoogle",
            ".adsbox",
            ".ad-box",
            ".ad-banner",
            ".ad-container",
            ".ad-slot",
            ".advertisement",
            ".sponsored-content",
            ".pub_300x250",
            ".pub_728x90",
            "[id^=\"google_ads_\"]",
            "[id^=\"div-gpt-ad\"]"
        )
    }
}
