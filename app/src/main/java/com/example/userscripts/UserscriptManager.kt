package com.example.userscripts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.regex.Pattern

data class ParsedUserscript(
    val name: String,
    val matchPatterns: List<String>,
    val version: String,
    val description: String,
    val runAt: String,
    val sourceUrl: String,
    val code: String
)

object UserscriptManager {

    private val META_BLOCK_REGEX = Regex(
        """//\s*==UserScript==([\s\S]*?)//\s*==/UserScript==""",
        RegexOption.IGNORE_CASE
    )
    private val META_LINE_REGEX = Regex("""^\s*//\s*@([\w-]+)\s+(.*)$""")

    fun isUserscriptUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".user.js")
    }

    fun parseMetadata(rawCode: String, fallbackUrl: String = ""): ParsedUserscript {
        var name = ""
        var version = "1.0"
        var description = ""
        var runAt = "document-end"
        val matches = mutableListOf<String>()

        val block = META_BLOCK_REGEX.find(rawCode)?.groupValues?.getOrNull(1)
        if (block != null) {
            for (line in block.lines()) {
                val m = META_LINE_REGEX.find(line) ?: continue
                val key = m.groupValues[1].lowercase(Locale.ROOT)
                val value = m.groupValues[2].trim()
                if (value.isEmpty()) continue
                when (key) {
                    "name" -> if (name.isEmpty()) name = value
                    "version" -> version = value
                    "description" -> if (description.isEmpty()) description = value
                    "run-at" -> runAt = value.lowercase(Locale.ROOT)
                    "match", "include" -> matches.add(value)
                }
            }
        }

        if (name.isBlank()) {
            val fromUrl = fallbackUrl.substringBefore('?').substringAfterLast('/')
                .removeSuffix(".user.js").removeSuffix(".js")
            name = fromUrl.takeIf { it.isNotBlank() } ?: "Custom Userscript"
        }
        if (matches.isEmpty()) matches.add("*")

        return ParsedUserscript(
            name = name,
            matchPatterns = matches.distinct(),
            version = version,
            description = description,
            runAt = runAt,
            sourceUrl = fallbackUrl,
            code = rawCode
        )
    }

    fun matchesAnyPattern(url: String, patternsCsv: String): Boolean {
        val patterns = patternsCsv.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
        if (patterns.isEmpty()) return true
        return patterns.any { matchesSinglePattern(url, it) }
    }

    private fun matchesSinglePattern(url: String, rawPattern: String): Boolean {
        val p = rawPattern.trim()
        if (p == "*" || p == "<all_urls>" || p == "*://*/*" || p == "*://*/*") return true
        // Regex include: /pattern/
        if (p.length >= 2 && p.startsWith("/") && p.endsWith("/")) {
            return runCatching {
                Regex(p.substring(1, p.length - 1), RegexOption.IGNORE_CASE).containsMatchIn(url)
            }.getOrDefault(false)
        }
        // Standard Greasemonkey / Chrome @match glob
        val hasScheme = p.contains("://")
        val regexStr = buildString {
            append('^')
            if (!hasScheme && !p.startsWith("*")) {
                append("https?://([^/]*\\.)?")
            }
            for (ch in p) {
                when (ch) {
                    '*' -> append(".*")
                    '.', '?', '+', '^', '$', '(', ')', '[', ']', '{', '}', '|', '\\' -> {
                        append('\\')
                        append(ch)
                    }
                    else -> append(ch)
                }
            }
            if (!p.endsWith("*")) {
                append(".*")
            }
            append('$')
        }
        return runCatching {
            Pattern.compile(regexStr, Pattern.CASE_INSENSITIVE).matcher(url).matches()
        }.getOrElse {
            url.contains(p.replace("*", ""), ignoreCase = true)
        }
    }

    suspend fun downloadUserscript(url: String): Result<ParsedUserscript> = withContext(Dispatchers.IO) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return@withContext Result.failure(IllegalArgumentException("Only HTTP/HTTPS script URLs are supported"))
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Helium-Android/1.0.0 Greasemonkey")
                setRequestProperty("Accept", "text/javascript, application/javascript, text/plain, */*")
            }
            if (conn.responseCode !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP ${conn.responseCode}"))
            }
            val code = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (code.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Empty script file"))
            }
            Result.success(parseMetadata(code, url))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Wraps a GreasyFork/Greasemonkey script with lightweight GM_* compatibility shims
     * backed by per-script localStorage keys.
     */
    fun wrapWithGmShim(scriptId: Long, scriptName: String, scriptVersion: String, code: String): String {
        val safeName = JSONObject.quote(scriptName)
        val safeVersion = JSONObject.quote(scriptVersion)
        val keyPrefix = "helium_gm_${scriptId}_"
        return """
            (function(){
              try {
                if (window.__heliumGmDone_$scriptId) return;
                window.__heliumGmDone_$scriptId = true;
                var __pfx = '$keyPrefix';
                var unsafeWindow = window;
                var GM_info = {
                  script: { name: $safeName, version: $safeVersion },
                  scriptHandler: 'Helium Greasemonkey',
                  version: '1.0.0'
                };
                function GM_addStyle(css) {
                  var s = document.createElement('style');
                  s.textContent = css || '';
                  (document.head || document.documentElement).appendChild(s);
                  return s;
                }
                function GM_getValue(k, defVal) {
                  try {
                    var v = localStorage.getItem(__pfx + k);
                    return v === null ? defVal : JSON.parse(v);
                  } catch(e) { return defVal; }
                }
                function GM_setValue(k, val) {
                  try { localStorage.setItem(__pfx + k, JSON.stringify(val)); } catch(e) {}
                }
                function GM_deleteValue(k) {
                  try { localStorage.removeItem(__pfx + k); } catch(e) {}
                }
                function GM_listValues() {
                  var out = [];
                  try {
                    for (var i = 0; i < localStorage.length; i++) {
                      var key = localStorage.key(i);
                      if (key && key.indexOf(__pfx) === 0) out.push(key.slice(__pfx.length));
                    }
                  } catch(e) {}
                  return out;
                }
                function GM_setClipboard(text) {
                  try { if (navigator.clipboard) navigator.clipboard.writeText(String(text)); } catch(e) {}
                }
                function GM_openInTab(u) {
                  try { window.open(u, '_blank'); } catch(e) {}
                }
                function GM_xmlhttpRequest(details) {
                  if (!details || !details.url) return;
                  fetch(details.url, {
                    method: details.method || 'GET',
                    headers: details.headers || undefined,
                    body: details.data || undefined
                  }).then(function(r) {
                    return r.text().then(function(t) {
                      if (typeof details.onload === 'function') {
                        details.onload({ status: r.status, statusText: r.statusText, responseText: t, response: t, finalUrl: r.url });
                      }
                    });
                  }).catch(function(err) {
                    if (typeof details.onerror === 'function') details.onerror(err);
                  });
                }
                var GM = {
                  info: GM_info,
                  addStyle: GM_addStyle,
                  getValue: function(k, d) { return Promise.resolve(GM_getValue(k, d)); },
                  setValue: function(k, v) { GM_setValue(k, v); return Promise.resolve(); },
                  deleteValue: function(k) { GM_deleteValue(k); return Promise.resolve(); },
                  listValues: function() { return Promise.resolve(GM_listValues()); },
                  setClipboard: GM_setClipboard,
                  openInTab: GM_openInTab,
                  xmlHttpRequest: GM_xmlhttpRequest
                };
                $code
              } catch(e) {
                console.warn('Helium userscript error (' + $safeName + '):', e);
              }
            })();
        """.trimIndent()
    }
}
