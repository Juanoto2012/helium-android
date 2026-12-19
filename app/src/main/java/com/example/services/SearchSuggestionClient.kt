package com.example.services

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object SearchSuggestionClient {

    suspend fun fetchSuggestions(query: String, limit: Int = 7): List<String> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > 160) return@withContext emptyList()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("helium://")) {
            return@withContext emptyList()
        }

        val language = Locale.getDefault().language.ifBlank { "en" }
        val encodedQuery = Uri.encode(trimmed)
        val encodedLang = Uri.encode(language)
        val endpoint =
            "https://www.google.com/complete/search?client=android&oe=utf8&ie=utf8&cp=4&xssi=t&gs_pcrt=undefined&hl=$encodedLang&q=$encodedQuery"

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Helium")
            }
            if (conn.responseCode !in 200..299) return@withContext emptyList()
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseXssiSuggestions(raw, limit)
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseXssiSuggestions(raw: String, limit: Int = 7): List<String> {
        // Google's xssi=t response starts with )]}'\n
        val cleaned = raw.trimStart().let { text ->
            if (text.startsWith(")]}'")) text.substringAfter('\n', text.removePrefix(")]}'")) else text
        }.trim()
        if (!cleaned.startsWith("[")) return emptyList()

        return try {
            val root = JSONArray(cleaned)
            if (root.length() < 2) return emptyList()
            val suggestionsArray = root.optJSONArray(1) ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until suggestionsArray.length()) {
                val item = suggestionsArray.optString(i)?.trim().orEmpty()
                if (item.isNotEmpty() && !out.contains(item)) {
                    out.add(item)
                }
                if (out.size >= limit) break
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
