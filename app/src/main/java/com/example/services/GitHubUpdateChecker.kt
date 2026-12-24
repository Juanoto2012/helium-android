package com.example.services

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class GitHubReleaseInfo(
    val currentVersion: String,
    val latestTag: String,
    val latestVersion: String,
    val isUpdateAvailable: Boolean,
    val releaseName: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?
)

object GitHubUpdateChecker {
    const val GITHUB_PROFILE_URL = "https://github.com/Juanoto2012"
    const val REPO_URL = "https://github.com/Juanoto2012/helium-android"
    const val RELEASES_PAGE_URL = "https://github.com/Juanoto2012/helium-android/releases"
    private const val LATEST_API_URL = "https://api.github.com/repos/Juanoto2012/helium-android/releases/latest"

    suspend fun checkLatestRelease(
        currentVersion: String = BuildConfig.VERSION_NAME
    ): Result<GitHubReleaseInfo> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_API_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Helium-Android/$currentVersion")
            }
            val code = conn.responseCode
            if (code == 404) {
                return@withContext Result.failure(
                    IllegalStateException("No published releases found yet at Juanoto2012/helium-android")
                )
            }
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("GitHub API returned HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val cleanLatest = normalizeVersion(tag)
            val name = json.optString("name", tag).ifBlank { tag }
            val notes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", RELEASES_PAGE_URL).ifBlank { RELEASES_PAGE_URL }

            var apkUrl: String? = null
            var fallbackApkUrl: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val assetName = a.optString("name", "")
                    val downloadUrl = a.optString("browser_download_url", "").takeIf {
                        it.startsWith("https://", ignoreCase = true)
                    } ?: continue
                    if (assetName.endsWith(".apk", ignoreCase = true)) {
                        if (fallbackApkUrl == null) fallbackApkUrl = downloadUrl
                        val lower = assetName.lowercase()
                        if (lower.contains("universal") || lower.contains("arm64") || !lower.contains("x86")) {
                            apkUrl = downloadUrl
                            break
                        }
                    }
                }
            }
            if (apkUrl == null) apkUrl = fallbackApkUrl

            Result.success(
                GitHubReleaseInfo(
                    currentVersion = currentVersion,
                    latestTag = tag.ifBlank { cleanLatest },
                    latestVersion = cleanLatest,
                    isUpdateAvailable = isNewerVersion(cleanLatest, currentVersion),
                    releaseName = name,
                    notes = notes,
                    htmlUrl = htmlUrl,
                    apkDownloadUrl = apkUrl
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    internal fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').ifBlank { "0.0.0" }
    }

    internal fun isNewerVersion(candidate: String, current: String): Boolean {
        val a = normalizeVersion(candidate).split('.').map { it.toIntOrNull() ?: 0 }
        val b = normalizeVersion(current).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }
}
