package com.example.adblock

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.WebResourceResponse
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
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

class HeliumBlockEngine(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("helium_block_prefs", Context.MODE_PRIVATE)

    private val filtersDir: File = File(context.filesDir, "filters").apply {
        if (!exists()) mkdirs()
    }

    @Volatile private var blockedDomains: Set<String> = emptySet()
    @Volatile private var exceptionDomains: Set<String> = emptySet()
    @Volatile private var urlSubstrings: List<String> = emptyList()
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
    }

    private fun normalizeHost(host: String): String =
        host.trim().lowercase(Locale.ROOT).trimStart('.').removePrefix("www.")

    suspend fun ensureInitialized() = withContext(Dispatchers.IO) {
        if (isLoaded.compareAndSet(false, true)) {
            reloadAllRulesInternal()
        }
    }

    suspend fun reloadAllRules() = withContext(Dispatchers.IO) {
        reloadAllRulesInternal()
    }

    private fun reloadAllRulesInternal() {
        val newBlocked = HashSet<String>(4096)
        val newExceptions = HashSet<String>()
        val newSubstrings = ArrayList<String>(128)
        val newCosmetics = LinkedHashSet<String>()

        // Always load compact bundled offline baselines first
        loadAssetSafely("filters/dan_pollock.txt", FilterFormat.HOSTS, newBlocked, newExceptions, newSubstrings, newCosmetics)
        loadAssetSafely("filters/ublock_core.txt", FilterFormat.UBLOCK, newBlocked, newExceptions, newSubstrings, newCosmetics)
        loadAssetSafely("filters/lan_block.txt", FilterFormat.UBLOCK, newBlocked, newExceptions, newSubstrings, newCosmetics)

        // Overlay any downloaded lists that are enabled
        for (source in FilterListCatalog.ALL_SOURCES) {
            if (!isListEnabled(source.id)) continue
            val localFile = File(filtersDir, source.fileName)
            if (localFile.exists() && localFile.length() > 0) {
                runCatching {
                    localFile.inputStream().use { stream ->
                        parseStream(stream, source.format, newBlocked, newExceptions, newSubstrings, newCosmetics)
                    }
                }
            }
        }

        // Default essential cosmetic selectors
        newCosmetics.addAll(DEFAULT_COSMETIC_SELECTORS)

        // Atomic reference swaps so WebView's IO thread never reads a partially cleared collection
        blockedDomains = Collections.unmodifiableSet(newBlocked)
        exceptionDomains = Collections.unmodifiableSet(newExceptions)
        urlSubstrings = Collections.unmodifiableList(newSubstrings.distinct())
        cosmeticSelectors = Collections.unmodifiableList(newCosmetics.toList())
    }

    private fun loadAssetSafely(
        assetPath: String,
        format: FilterFormat,
        domains: MutableSet<String>,
        exceptions: MutableSet<String>,
        substrings: MutableList<String>,
        cosmetics: MutableSet<String>
    ) {
        runCatching {
            context.assets.open(assetPath).use { stream ->
                parseStream(stream, format, domains, exceptions, substrings, cosmetics)
            }
        }
    }

    internal fun parseStream(
        inputStream: InputStream,
        format: FilterFormat,
        domains: MutableSet<String>,
        exceptions: MutableSet<String>,
        substrings: MutableList<String>,
        cosmetics: MutableSet<String>
    ): Int {
        var parsedCount = 0
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 16 * 1024).use { reader ->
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
                        if (isValidDomain(clean)) {
                            domains.add(clean)
                            parsedCount++
                        }
                    }
                    FilterFormat.UBLOCK -> {
                        if (parseUblockLine(raw, domains, exceptions, substrings, cosmetics)) {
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
        }.lowercase(Locale.ROOT)

        if (candidate in IGNORED_HOSTS || !isValidDomain(candidate)) return null
        return candidate
    }

    internal fun parseUblockLine(
        raw: String,
        domains: MutableSet<String>,
        exceptions: MutableSet<String>,
        substrings: MutableList<String>,
        cosmetics: MutableSet<String>
    ): Boolean {
        // Skip scriptlets, extended CSS, or HTML filtering rules that WebView doesn't natively evaluate
        if (raw.contains("#@#") || raw.contains("##+js") || raw.contains("#?#") || raw.contains("$$")) {
            return false
        }

        // Pure cosmetic rule: ##.selector or ###id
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
        // Domain-specific cosmetic (skip for safety to avoid false positives, or ignore)
        if (raw.contains("##")) return false

        // Exception rule: @@||example.com^
        if (raw.startsWith("@@||")) {
            val domain = extractAdblockDomain(raw.removePrefix("@@||"))
            if (domain != null) {
                exceptions.add(domain)
                return true
            }
            return false
        }

        // Network domain rule: ||example.com^ or ||example.com^$third-party,script
        if (raw.startsWith("||")) {
            val body = raw.removePrefix("||")
            // Skip path-specific ||domain.com/path rules from domain-level block unless no path
            val cleanBeforeDollar = body.substringBefore('$')
            val caretIdx = cleanBeforeDollar.indexOf('^')
            val slashIdx = cleanBeforeDollar.indexOf('/')
            if (slashIdx == -1 || (caretIdx != -1 && caretIdx < slashIdx)) {
                val domain = extractAdblockDomain(body)
                if (domain != null) {
                    domains.add(domain)
                    return true
                }
            } else if (cleanBeforeDollar.length in 6..80 && !cleanBeforeDollar.contains('*')) {
                if (substrings.size < MAX_SUBSTRINGS) {
                    substrings.add(cleanBeforeDollar.lowercase(Locale.ROOT))
                }
                return true
            }
            return false
        }

        // Simple path substring rules like /pagead/ or /analytics.js
        if (raw.startsWith("/") && !raw.startsWith("//") && !raw.contains('$') && !raw.contains('*') && raw.length in 5..64) {
            if (substrings.size < MAX_SUBSTRINGS) {
                substrings.add(raw.lowercase(Locale.ROOT))
            }
            return true
        }

        return false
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

    fun shouldBlock(requestUrl: String, pageUrl: String?, isMainFrame: Boolean): BlockDecision {
        if (!globalEnabled) return BlockDecision(false)

        val lowerUrl = requestUrl.lowercase(Locale.ROOT)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) {
            return BlockDecision(false)
        }

        val pageHost = pageUrl?.let { LanGuard.extractHost(it) }
        val reqHost = LanGuard.extractHost(requestUrl) ?: return BlockDecision(false)

        // Check site allowlist against the target host on main-frame navigations, or current page host for subresources
        val shieldCheckHost = if (isMainFrame) reqHost else (pageHost ?: reqHost)
        if (isSiteDisabled(shieldCheckHost)) {
            return BlockDecision(false)
        }

        // 1. Block Outsider Intrusion onto LAN (always checks originating pageUrl)
        if (lanProtectionEnabled && !(pageHost != null && isSiteDisabled(pageHost)) &&
            LanGuard.isOutsiderLanIntrusion(pageUrl, requestUrl)
        ) {
            recordBlock()
            return BlockDecision(
                blocked = true,
                reason = "LAN Intrusion Blocked",
                matchedRule = "lan-block -> $reqHost"
            )
        }

        // Never block essential OAuth, identity, or CAPTCHA domains (prevents broken logins & Turnstile)
        if (matchesDomainHierarchy(reqHost, ESSENTIAL_AUTH_DOMAINS)) {
            return BlockDecision(false)
        }

        // Check exception whitelist
        if (matchesDomainHierarchy(reqHost, exceptionDomains)) {
            return BlockDecision(false)
        }

        // Allow first-party main frame unless it's explicitly badware? Still block known ad/tracker subresources
        // and block main-frame navigation only if domain is in blockedDomains? Wait: if user clicks a direct link
        // or loads subresources, blocking subresources + ad domains is standard; let's avoid blocking main frame
        // if pageHost == reqHost for normal browsing unless it's a subresource.
        if (!isMainFrame || pageHost == null || pageHost != reqHost) {
            // 2. Domain & parent-domain lookup in O(labels)
            val matchedDomain = findMatchedDomain(reqHost, blockedDomains)
            if (matchedDomain != null) {
                recordBlock()
                return BlockDecision(
                    blocked = true,
                    reason = "Tracker / Ad Domain",
                    matchedRule = matchedDomain
                )
            }

            // 3. YouTube-specific ad & telemetry endpoints
            if (!isMainFrame && isYoutubeAdRequest(lowerUrl, reqHost)) {
                recordBlock()
                return BlockDecision(
                    blocked = true,
                    reason = "YouTube Ad",
                    matchedRule = reqHost
                )
            }

            // 4. URL path/substring filters (uBlock core) — match path-only rules against URL before '?'
            // to prevent false positives on benign query parameters.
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
            }
        }

        return BlockDecision(false)
    }

    private fun isYoutubeAdRequest(lowerUrl: String, reqHost: String): Boolean {
        if (reqHost == "ad.youtube.com" || reqHost == "ads.youtube.com" ||
            reqHost == "static.doubleclick.net" || reqHost == "s0.2mdn.net" ||
            reqHost == "googleads.g.doubleclick.net" || reqHost == "pubads.g.doubleclick.net" ||
            reqHost == "ad.doubleclick.net" || reqHost == "adservice.google.com" ||
            reqHost == "tpc.googlesyndication.com" || reqHost == "pagead2.googlesyndication.com"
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
                (lowerUrl.contains("/error_204?") && lowerUrl.contains("ad_"))
        }
        // Do NOT block googlevideo.com/videoplayback URLs — parameters like &oad= or &ctier=l
        // can appear on real video streams and blocking them causes black screens.
        // Ads are prevented cleanly via Brave/uBlock-style JSON pruning before playback starts.
        return false
    }

    fun isYoutubeHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase(Locale.ROOT)
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "youtu.be" || h.endsWith(".youtube-nocookie.com")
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
                    'ytm-ad-slot-renderer',
                    'ytm-statement-banner-renderer',
                    'ytm-in-feed-ad-layout-renderer',
                    'ytm-reel-multi-format-link-renderer',
                    'ytd-ad-slot-renderer',
                    'ytd-promoted-video-renderer',
                    'ytd-display-ad-renderer',
                    'ytd-in-feed-ad-layout-renderer',
                    'ytd-banner-promo-renderer',
                    'ytd-statement-banner-renderer',
                    'ytd-promoted-sparkles-web-renderer',
                    'ytd-compact-promoted-video-renderer',
                    'ytd-engagement-panel-section-list-renderer[target-id="engagement-panel-ads"]',
                    'ytd-enforcement-message-view-model',
                    'ad-slot-renderer',
                    '#masthead-ad',
                    '#player-ads',
                    '.ytp-ad-overlay-container',
                    '.ytp-ad-action-interstitial',
                    '.ytp-ad-image-overlay',
                    '.ytp-featured-product'
                  ].join(',') + '{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;}';
                  root.appendChild(st);
                };
                injectCss();
                if (!document.getElementById(AD_STYLE_ID)) {
                  document.addEventListener('DOMContentLoaded', injectCss, { once: true });
                }

                // Ad renderer keys to strip from feed/list arrays
                var AD_RENDERER_KEYS = [
                  'adSlotRenderer',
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
                      item.richItemRenderer.content.adSlotRenderer) {
                    return true;
                  }
                  return false;
                };

                // Deep Brave/uBO-style JSON pruner (max depth 10, cycle-safe)
                var pruneAds = function(obj, depth, seen) {
                  if (!obj || typeof obj !== 'object') return false;
                  depth = depth || 0;
                  if (depth > 10) return false;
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
                  if ('adBreakHeartbeatParams' in obj) {
                    delete obj.adBreakHeartbeatParams;
                    changed = true;
                  }
                  if ('adBreakParams' in obj) {
                    delete obj.adBreakParams;
                    changed = true;
                  }
                  if ('ssapConfig' in obj) {
                    delete obj.ssapConfig;
                    changed = true;
                  }
                  if ('daiConfig' in obj) {
                    delete obj.daiConfig;
                    changed = true;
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

                  // Recurse only into known player/content containers for speed
                  var childKeys = [
                    'playerResponse',
                    'raw_player_response',
                    'args',
                    'contents',
                    'twoColumnWatchNextResults',
                    'singleColumnWatchNextResults',
                    'results',
                    'sectionListRenderer',
                    'itemSectionRenderer',
                    'richGridRenderer',
                    'onResponseReceivedEndpoints',
                    'onResponseReceivedActions',
                    'appendContinuationItemsAction',
                    'engagementPanels',
                    'entries',
                    'reelWatchEndpoint'
                  ];
                  for (var c = 0; c < childKeys.length; c++) {
                    var key = childKeys[c];
                    var child = obj[key];
                    if (child && typeof child === 'object') {
                      if (pruneAds(child, depth + 1, seen)) changed = true;
                    }
                  }
                  return changed;
                };

                var looksLikeAdPayload = function(txt) {
                  return txt && txt.length > 40 && (
                    txt.indexOf('"adPlacements"') !== -1 ||
                    txt.indexOf('"playerAds"') !== -1 ||
                    txt.indexOf('"adSlots"') !== -1 ||
                    txt.indexOf('"adBreakHeartbeatParams"') !== -1 ||
                    txt.indexOf('"adSlotRenderer"') !== -1 ||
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

                // 1. Hook JSON.parse so inline SSR & dynamic player configs are pruned immediately
                if (!window.__heliumYtJsonHooked) {
                  window.__heliumYtJsonHooked = true;
                  var origParse = JSON.parse;
                  JSON.parse = function() {
                    var result = origParse.apply(this, arguments);
                    try {
                      var src = arguments[0];
                      if (typeof src === 'string' && src.length > 80 &&
                          result && typeof result === 'object' &&
                          (Array.isArray(result.adPlacements) ||
                           Array.isArray(result.playerAds) ||
                           Array.isArray(result.adSlots) ||
                           'adBreakHeartbeatParams' in result)) {
                        pruneAds(result, 0, null);
                      }
                    } catch(e) {}
                    return result;
                  };
                }

                // 2. Trap window.ytInitialPlayerResponse & window.ytInitialData assignments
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

                // 3. Prune Response.prototype.json() safely only for YouTube API URLs
                if (!window.__heliumYtRespJsonHooked && typeof Response !== 'undefined' && Response.prototype.json) {
                  window.__heliumYtRespJsonHooked = true;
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

                // 4. Header-safe fetch pruner for SPA navigation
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
                      if (ctype.indexOf('json') === -1) return resp;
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

                // 5. XMLHttpRequest pruner for mobile YouTube XHR calls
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
                }

                // 6. Clean fallback: click skip/close buttons only — NEVER fast-forward (playbackRate=16)
                // and pause checks when tab is hidden or outside watch/shorts pages to save battery.
                if (!window.__heliumYtSkipTimer) {
                  window.__heliumYtSkipTimer = setInterval(function() {
                    try {
                      if (document.hidden) return;
                      var path = location.pathname || '';
                      if (path.indexOf('/watch') !== 0 && path.indexOf('/shorts') !== 0) return;
                      var skipBtns = document.querySelectorAll(
                        '.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern, ' +
                        '.ytp-ad-skip-button-slot button, .ytp-ad-overlay-close-button, ' +
                        'button[aria-label="Skip ad"], button[aria-label="Skip"]'
                      );
                      for (var i = 0; i < skipBtns.length; i++) {
                        try { skipBtns[i].click(); } catch(e) {}
                      }
                    } catch(e) {}
                  }, 500);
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

    fun emptyBlockedResponse(requestUrl: String = ""): WebResourceResponse {
        val lowerPath = requestUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") -> WebResourceResponse(
                "text/javascript",
                "utf-8",
                200,
                "OK",
                mapOf("X-Helium-Blocked" to "1"),
                ByteArrayInputStream(ByteArray(0))
            )
            lowerPath.endsWith(".css") -> WebResourceResponse(
                "text/css",
                "utf-8",
                200,
                "OK",
                mapOf("X-Helium-Blocked" to "1"),
                ByteArrayInputStream(ByteArray(0))
            )
            lowerPath.endsWith(".json") -> WebResourceResponse(
                "application/json",
                "utf-8",
                200,
                "OK",
                mapOf("X-Helium-Blocked" to "1"),
                ByteArrayInputStream("{}".toByteArray(Charsets.UTF_8))
            )
            else -> WebResourceResponse(
                "text/plain",
                "utf-8",
                204,
                "No Content",
                mapOf("X-Helium-Blocked" to "1"),
                ByteArrayInputStream(ByteArray(0))
            )
        }
    }

    fun buildCosmeticCssScript(pageHost: String?): String? {
        if (!globalEnabled || !cosmeticFilteringEnabled) return null
        if (pageHost != null) {
            val normHost = normalizeHost(pageHost)
            if (isSiteDisabled(normHost) || matchesDomainHierarchy(normHost, ESSENTIAL_AUTH_DOMAINS)) {
                return null
            }
        }
        val selectors = cosmeticSelectors.take(180)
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

    fun getTotalActiveRulesCount(): Int = blockedDomains.size + urlSubstrings.size + cosmeticSelectors.size

    fun getRuleCountSummary(): String {
        return "${blockedDomains.size} domains • ${urlSubstrings.size} URL rules • ${cosmeticSelectors.size} CSS"
    }

    suspend fun updateEnabledLists(
        onProgress: (listName: String, index: Int, total: Int) -> Unit = { _, _, _ -> }
    ): ListUpdateResult = withContext(Dispatchers.IO) {
        val targets = FilterListCatalog.ALL_SOURCES.filter { isListEnabled(it.id) }
        var succeeded = 0
        var failed = 0
        val details = mutableListOf<String>()

        targets.forEachIndexed { index, source ->
            withContext(Dispatchers.Main) {
                onProgress(source.name, index + 1, targets.size)
            }
            val result = downloadAndSaveList(source)
            if (result.isSuccess) {
                succeeded++
                val count = result.getOrDefault(0)
                details.add("✓ ${source.name}: $count rules")
            } else {
                failed++
                details.add("✗ ${source.name}: ${result.exceptionOrNull()?.message ?: "Error"}")
            }
        }

        reloadAllRulesInternal()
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
                        connectTimeout = 12_000
                        readTimeout = 20_000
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
                // Quick count pass
                val d = HashSet<String>()
                val e = HashSet<String>()
                val s = ArrayList<String>()
                val c = HashSet<String>()
                tempFile.inputStream().use { stream ->
                    linesCount = parseStream(stream, source.format, d, e, s, c)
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
        private const val KEY_GLOBAL_ENABLED = "global_enabled"
        private const val KEY_LAN_BLOCK_ENABLED = "lan_block_enabled"
        private const val KEY_COSMETIC_ENABLED = "cosmetic_enabled"
        private const val KEY_DISABLED_SITES = "disabled_sites"
        private const val KEY_LIFETIME_BLOCKED = "lifetime_blocked"
        private const val MAX_COSMETIC_SELECTORS = 300
        private const val MAX_SUBSTRINGS = 600
        private const val MAX_RULE_LINE_LENGTH = 512
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val IGNORED_HOSTS = setOf(
            "localhost", "localhost.localdomain", "local", "broadcasthost",
            "0.0.0.0", "127.0.0.1", "::1", "ip6-localhost", "ip6-loopback"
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
            "[id^=\"google_ads_\"]",
            "[id^=\"div-gpt-ad\"]",
            ".ad-banner",
            ".ad-container",
            ".advertisement",
            ".sponsored-content"
        )
    }
}
