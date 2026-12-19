package com.example.services

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Patterns
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

data class BangRule(
    val trigger: String,
    val name: String,
    val templateUrl: String,
    val isBuiltIn: Boolean = false
)

enum class SearchEngine(val id: String, val displayName: String, val searchUrl: String) {
    DUCKDUCKGO("ddg", "DuckDuckGo", "https://duckduckgo.com/?q="),
    STARTPAGE("sp", "Startpage", "https://www.startpage.com/do/search?query="),
    BRAVE("brave", "Brave Search", "https://search.brave.com/search?q="),
    QWANT("qwant", "Qwant", "https://www.qwant.com/?q="),
    GOOGLE("google", "Google", "https://www.google.com/search?q=");

    companion object {
        fun fromId(id: String?): SearchEngine =
            entries.firstOrNull { it.id == id } ?: DUCKDUCKGO
    }
}

sealed class NavigationTarget {
    data object NewTabHome : NavigationTarget()
    data class WebUrl(val url: String, val appliedBang: BangRule? = null) : NavigationTarget()
}

class HeliumServices(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("helium_services_prefs", Context.MODE_PRIVATE)

    var defaultSearchEngine: SearchEngine
        get() = SearchEngine.fromId(prefs.getString(KEY_SEARCH_ENGINE, SearchEngine.DUCKDUCKGO.id))
        set(value) = prefs.edit().putString(KEY_SEARCH_ENGINE, value.id).apply()

    var stripTrackingEnabled: Boolean
        get() = prefs.getBoolean(KEY_STRIP_TRACKING, true)
        set(value) = prefs.edit().putBoolean(KEY_STRIP_TRACKING, value).apply()

    var bangsEnabled: Boolean
        get() = prefs.getBoolean(KEY_BANGS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_BANGS_ENABLED, value).apply()

    fun getAllBangs(): List<BangRule> {
        val rawJson = prefs.getString(KEY_BANGS_JSON, null)
        if (rawJson.isNullOrBlank()) {
            saveBangs(DEFAULT_BANGS)
            return DEFAULT_BANGS
        }
        return runCatching {
            val arr = JSONArray(rawJson)
            val list = mutableListOf<BangRule>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    BangRule(
                        trigger = obj.getString("trigger"),
                        name = obj.getString("name"),
                        templateUrl = obj.getString("templateUrl"),
                        isBuiltIn = obj.optBoolean("isBuiltIn", false)
                    )
                )
            }
            list
        }.getOrElse { DEFAULT_BANGS }
    }

    fun upsertBang(triggerRaw: String, name: String, templateUrl: String) {
        val cleanTrigger = normalizeTrigger(triggerRaw)
        if (cleanTrigger.length < 2 || templateUrl.isBlank()) return
        val current = getAllBangs().toMutableList()
        val idx = current.indexOfFirst { it.trigger.equals(cleanTrigger, ignoreCase = true) }
        val newRule = BangRule(
            trigger = cleanTrigger,
            name = name.ifBlank { cleanTrigger },
            templateUrl = templateUrl.trim(),
            isBuiltIn = false
        )
        if (idx >= 0) {
            current[idx] = newRule
        } else {
            current.add(0, newRule)
        }
        saveBangs(current)
    }

    fun deleteBang(trigger: String) {
        val updated = getAllBangs().filterNot { it.trigger.equals(trigger, ignoreCase = true) }
        saveBangs(updated)
    }

    fun resetBangsToDefaults() {
        saveBangs(DEFAULT_BANGS)
    }

    private fun saveBangs(bangs: List<BangRule>) {
        val arr = JSONArray()
        for (b in bangs) {
            arr.put(
                JSONObject().apply {
                    put("trigger", b.trigger)
                    put("name", b.name)
                    put("templateUrl", b.templateUrl)
                    put("isBuiltIn", b.isBuiltIn)
                }
            )
        }
        prefs.edit().putString(KEY_BANGS_JSON, arr.toString()).apply()
    }

    private fun normalizeTrigger(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        return if (trimmed.startsWith("!")) trimmed else "!$trimmed"
    }

    fun resolveInput(rawInput: String): NavigationTarget {
        val input = rawInput.trim()
        if (input.isEmpty() || input.equals(HELIUM_NEWTAB_URL, ignoreCase = true)) {
            return NavigationTarget.NewTabHome
        }

        // 1. Check !Bang prefix or suffix (e.g. "!g kotlin" or "kotlin !g")
        if (bangsEnabled && input.contains('!')) {
            val bangMatch = resolveBangQuery(input)
            if (bangMatch != null) {
                return NavigationTarget.WebUrl(bangMatch.first, bangMatch.second)
            }
        }

        // 2. Explicit URL scheme
        if (input.startsWith("http://", ignoreCase = true) ||
            input.startsWith("https://", ignoreCase = true)
        ) {
            return NavigationTarget.WebUrl(stripTrackingParams(input))
        }

        // 3. Localhost / IPv4 / domain without scheme
        val lower = input.lowercase(Locale.ROOT)
        if (!input.contains(' ')) {
            val isLocal = lower.startsWith("localhost") ||
                lower.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$"))
            if (isLocal) {
                return NavigationTarget.WebUrl("http://$input")
            }
            if (Patterns.WEB_URL.matcher(input).matches() || (input.contains('.') && !input.startsWith('.'))) {
                return NavigationTarget.WebUrl(stripTrackingParams("https://$input"))
            }
        }

        // 4. Default search engine (DuckDuckGo by default)
        val encoded = URLEncoder.encode(input, "UTF-8")
        return NavigationTarget.WebUrl(defaultSearchEngine.searchUrl + encoded)
    }

    private fun resolveBangQuery(input: String): Pair<String, BangRule>? {
        val tokens = input.split(Regex("\\s+"))
        if (tokens.isEmpty()) return null
        val bangs = getAllBangs()

        // Support bang as first token ("!g android") or last token ("android !g")
        val firstBang = bangs.firstOrNull { it.trigger.equals(tokens.first(), ignoreCase = true) }
        if (firstBang != null) {
            val query = tokens.drop(1).joinToString(" ").trim()
            return buildBangUrl(firstBang, query) to firstBang
        }

        if (tokens.size > 1) {
            val lastBang = bangs.firstOrNull { it.trigger.equals(tokens.last(), ignoreCase = true) }
            if (lastBang != null) {
                val query = tokens.dropLast(1).joinToString(" ").trim()
                return buildBangUrl(lastBang, query) to lastBang
            }
        }

        return null
    }

    private fun buildBangUrl(bang: BangRule, query: String): String {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return if (bang.templateUrl.contains("{q}")) {
            bang.templateUrl.replace("{q}", encoded)
        } else {
            bang.templateUrl + encoded
        }
    }

    fun stripTrackingParams(rawUrl: String): String {
        if (!stripTrackingEnabled) return rawUrl
        return try {
            val uri = Uri.parse(rawUrl)
            val queryNames = uri.queryParameterNames
            if (queryNames.isEmpty()) return rawUrl

            var changed = false
            val builder = uri.buildUpon().clearQuery()
            for (name in queryNames) {
                val lowerName = name.lowercase(Locale.ROOT)
                if (lowerName in TRACKING_PARAMS || lowerName.startsWith("utm_")) {
                    changed = true
                    continue
                }
                for (value in uri.getQueryParameters(name)) {
                    builder.appendQueryParameter(name, value)
                }
            }
            if (changed) builder.build().toString() else rawUrl
        } catch (_: Exception) {
            rawUrl
        }
    }

    fun formatCleanDomain(url: String?): String {
        if (url.isNullOrBlank() || url == HELIUM_NEWTAB_URL || url == "about:blank") {
            return ""
        }
        return try {
            val uri = Uri.parse(url)
            (uri.host ?: url).removePrefix("www.")
        } catch (_: Exception) {
            url
        }
    }

    companion object {
        const val HELIUM_NEWTAB_URL = "helium://newtab"

        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_STRIP_TRACKING = "strip_tracking"
        private const val KEY_BANGS_ENABLED = "bangs_enabled"
        private const val KEY_BANGS_JSON = "bangs_json"

        val TRACKING_PARAMS = setOf(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
            "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid", "yclid",
            "mc_cid", "mc_eid", "igshid", "si", "ref_src", "_hsenc", "_hsmi", "spm"
        )

        val DEFAULT_BANGS: List<BangRule> = listOf(
            BangRule("!g", "Google", "https://www.google.com/search?q=", isBuiltIn = true),
            BangRule("!ddg", "DuckDuckGo", "https://duckduckgo.com/?q=", isBuiltIn = true),
            BangRule("!yt", "YouTube", "https://m.youtube.com/results?search_query=", isBuiltIn = true),
            BangRule("!w", "Wikipedia (ES)", "https://es.wikipedia.org/w/index.php?search=", isBuiltIn = true),
            BangRule("!wen", "Wikipedia (EN)", "https://en.wikipedia.org/w/index.php?search=", isBuiltIn = true),
            BangRule("!gh", "GitHub", "https://github.com/search?q=", isBuiltIn = true),
            BangRule("!r", "Reddit", "https://www.reddit.com/search/?q=", isBuiltIn = true),
            BangRule("!arch", "ArchWiki", "https://wiki.archlinux.org/index.php?search=", isBuiltIn = true),
            BangRule("!pkg", "Alpine Packages", "https://pkgs.alpinelinux.org/packages?name=", isBuiltIn = true)
        )
    }
}
