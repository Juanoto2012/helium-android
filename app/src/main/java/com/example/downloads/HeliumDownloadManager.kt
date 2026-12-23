package com.example.downloads

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import com.example.data.BrowserDatabase
import com.example.data.BrowserPreferences
import com.example.data.DownloadEntry
import com.example.notifications.HeliumNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Integrated in-app download manager supporting user-selected Storage Access Framework (SAF)
 * folders, MediaStore Downloads on Android 10+, live progress tracking, cancel/retry, and data: URLs.
 */
class HeliumDownloadManager(
    private val context: Context,
    private val database: BrowserDatabase,
    private val prefs: BrowserPreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<Long, Job>()

    private val _downloads = MutableStateFlow<List<DownloadEntry>>(emptyList())
    val downloads: StateFlow<List<DownloadEntry>> = _downloads.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        _downloads.value = database.getDownloads()
    }

    fun enqueue(
        url: String,
        userAgent: String = "",
        contentDisposition: String? = null,
        mimeType: String? = null,
        suggestedFileName: String? = null
    ): Long {
        val safeMime = resolveMimeType(url, mimeType)
        val fileName = sanitizeFileName(
            suggestedFileName?.takeIf { it.isNotBlank() }
                ?: if (url.startsWith("data:", ignoreCase = true)) {
                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(safeMime) ?: "bin"
                    "helium_image_${System.currentTimeMillis()}.$ext"
                } else {
                    URLUtil.guessFileName(url, contentDisposition, safeMime)
                }
        )

        val entryId = database.insertDownloadTask(
            fileName = fileName,
            url = url,
            mimeType = safeMime,
            status = DownloadEntry.STATUS_DOWNLOADING
        )
        refresh()
        HeliumNotificationHelper.showDownloadProgress(context, entryId, fileName, 0L, 0L)

        val job = scope.launch {
            if (url.startsWith("data:", ignoreCase = true)) {
                handleDataUrlDownload(entryId, url, fileName, safeMime)
            } else {
                handleHttpDownload(entryId, url, userAgent, fileName, safeMime)
            }
        }
        activeJobs[entryId] = job
        job.invokeOnCompletion { activeJobs.remove(entryId) }
        return entryId
    }

    fun cancel(entryId: Long) {
        activeJobs.remove(entryId)?.cancel()
        database.updateDownloadStatus(entryId, DownloadEntry.STATUS_CANCELLED, null)
        HeliumNotificationHelper.cancelDownloadNotification(context, entryId)
        refresh()
    }

    fun retry(entry: DownloadEntry, userAgent: String = "") {
        activeJobs.remove(entry.id)?.cancel()
        database.updateDownloadProgress(entry.id, 0L, 0L, DownloadEntry.STATUS_DOWNLOADING)
        refresh()
        HeliumNotificationHelper.showDownloadProgress(context, entry.id, entry.fileName, 0L, 0L)
        val job = scope.launch {
            if (entry.url.startsWith("data:", ignoreCase = true)) {
                handleDataUrlDownload(entry.id, entry.url, entry.fileName, entry.mimeType)
            } else {
                handleHttpDownload(entry.id, entry.url, userAgent, entry.fileName, entry.mimeType)
            }
        }
        activeJobs[entry.id] = job
        job.invokeOnCompletion { activeJobs.remove(entry.id) }
    }

    fun delete(entryId: Long) {
        activeJobs.remove(entryId)?.cancel()
        database.deleteDownload(entryId)
        HeliumNotificationHelper.cancelDownloadNotification(context, entryId)
        refresh()
    }

    fun clearAll() {
        val currentIds = database.getDownloads().map { it.id }
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        currentIds.forEach { HeliumNotificationHelper.cancelDownloadNotification(context, it) }
        database.clearDownloads()
        refresh()
    }

    fun buildOpenIntent(entry: DownloadEntry): Intent? {
        val rawUri = entry.localUri ?: return null
        val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, entry.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun handleDataUrlDownload(id: Long, dataUrl: String, fileName: String, mimeType: String) {
        var target: OutputTarget? = null
        try {
            val commaIdx = dataUrl.indexOf(',')
            if (commaIdx == -1) throw IllegalArgumentException("Invalid data URL")
            val header = dataUrl.substring(0, commaIdx)
            val payload = dataUrl.substring(commaIdx + 1)
            val bytes = if (header.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                Uri.decode(payload).toByteArray(Charsets.UTF_8)
            }
            target = openOutputTarget(fileName, mimeType)
            target.stream.use { it.write(bytes) }
            target.onComplete()
            database.updateDownloadProgress(id, bytes.size.toLong(), bytes.size.toLong(), DownloadEntry.STATUS_COMPLETED)
            database.updateDownloadStatus(id, DownloadEntry.STATUS_COMPLETED, target.uri.toString())
            val finished = database.getDownloads().firstOrNull { it.id == id }
            if (finished != null) {
                HeliumNotificationHelper.showDownloadFinished(context, finished, buildOpenIntent(finished))
            }
        } catch (_: Exception) {
            target?.onCancel()
            database.updateDownloadStatus(id, DownloadEntry.STATUS_FAILED, null)
            database.getDownloads().firstOrNull { it.id == id }?.let {
                HeliumNotificationHelper.showDownloadFinished(context, it, null)
            }
        } finally {
            refresh()
        }
    }

    private fun handleHttpDownload(
        id: Long,
        url: String,
        userAgent: String,
        fileName: String,
        mimeType: String
    ) {
        var conn: HttpURLConnection? = null
        var target: OutputTarget? = null
        try {
            var currentUrl = url
            var redirects = 0
            while (true) {
                val parsed = URL(currentUrl)
                val proto = parsed.protocol.lowercase()
                if (proto != "https" && proto != "http") {
                    throw IllegalArgumentException("Unsupported download scheme: $proto")
                }
                val c = (parsed.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 25_000
                    instanceFollowRedirects = false
                    if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                    runCatching { CookieManager.getInstance().getCookie(currentUrl) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { setRequestProperty("Cookie", it) }
                }
                conn = c
                val code = c.responseCode
                if (code in 300..399) {
                    val location = c.getHeaderField("Location")
                    c.disconnect()
                    conn = null
                    if (location.isNullOrBlank() || redirects >= 5) {
                        throw IllegalStateException("Too many redirects")
                    }
                    currentUrl = URL(parsed, location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    database.updateDownloadStatus(id, DownloadEntry.STATUS_FAILED, null)
                    database.getDownloads().firstOrNull { it.id == id }?.let {
                        HeliumNotificationHelper.showDownloadFinished(context, it, null)
                    }
                    refresh()
                    return
                }
                break
            }

            val activeConn = conn
            val total = activeConn.contentLengthLong.coerceAtLeast(0L)
            val finalMime = activeConn.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() } ?: mimeType
            target = openOutputTarget(fileName, finalMime)
            HeliumNotificationHelper.showDownloadProgress(context, id, fileName, 0L, total)

            var downloaded = 0L
            var lastEmit = 0L
            var lastNotif = 0L
            activeConn.inputStream.use { input ->
                target.stream.use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Download cancelled")
                        }
                        out.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 250L) {
                            lastEmit = now
                            database.updateDownloadProgress(id, downloaded, total, DownloadEntry.STATUS_DOWNLOADING)
                            refresh()
                        }
                        if (now - lastNotif > 550L) {
                            lastNotif = now
                            HeliumNotificationHelper.showDownloadProgress(context, id, fileName, downloaded, total)
                        }
                    }
                    out.flush()
                }
            }
            target.onComplete()
            database.updateDownloadProgress(id, downloaded, if (total > 0) total else downloaded, DownloadEntry.STATUS_COMPLETED)
            database.updateDownloadStatus(id, DownloadEntry.STATUS_COMPLETED, target.uri.toString())
            database.getDownloads().firstOrNull { it.id == id }?.let {
                HeliumNotificationHelper.showDownloadFinished(context, it, buildOpenIntent(it))
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            target?.onCancel()
            database.updateDownloadStatus(id, DownloadEntry.STATUS_CANCELLED, null)
            HeliumNotificationHelper.cancelDownloadNotification(context, id)
        } catch (_: InterruptedException) {
            target?.onCancel()
            database.updateDownloadStatus(id, DownloadEntry.STATUS_CANCELLED, null)
            HeliumNotificationHelper.cancelDownloadNotification(context, id)
        } catch (_: Exception) {
            target?.onCancel()
            database.updateDownloadStatus(id, DownloadEntry.STATUS_FAILED, null)
            database.getDownloads().firstOrNull { it.id == id }?.let {
                HeliumNotificationHelper.showDownloadFinished(context, it, null)
            }
        } finally {
            conn?.disconnect()
            refresh()
        }
    }

    private class OutputTarget(
        val uri: Uri,
        val stream: OutputStream,
        val onComplete: () -> Unit = {},
        val onCancel: () -> Unit = {}
    )

    private fun openOutputTarget(fileName: String, mimeType: String): OutputTarget {
        val resolver = context.contentResolver

        // 1. User-selected custom SAF folder (preferred when set)
        val treeUriStr = prefs.downloadTreeUri
        if (!treeUriStr.isNullOrBlank()) {
            val treeUri = Uri.parse(treeUriStr)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val created = runCatching {
                DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
            }.getOrNull()
            if (created != null) {
                val os = resolver.openOutputStream(created, "w")
                if (os != null) {
                    return OutputTarget(
                        uri = created,
                        stream = os,
                        onCancel = { runCatching { DocumentsContract.deleteDocument(resolver, created) } }
                    )
                }
            }
        }

        // 2. Android 10+ default public Downloads via MediaStore (zero broad storage permissions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (itemUri != null) {
                val os = runCatching { resolver.openOutputStream(itemUri, "w") }.getOrNull()
                if (os != null) {
                    return OutputTarget(
                        uri = itemUri,
                        stream = os,
                        onComplete = {
                            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                            runCatching { resolver.update(itemUri, done, null, null) }
                        },
                        onCancel = { runCatching { resolver.delete(itemUri, null, null) } }
                    )
                } else {
                    runCatching { resolver.delete(itemUri, null, null) }
                }
            }
        }

        // 3. Fallback: app-specific external Downloads directory (always writable, no permissions needed)
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        dir.mkdirs()
        val file = uniqueFile(dir, fileName)
        val fileUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse { Uri.fromFile(file) }
        return OutputTarget(
            uri = fileUri,
            stream = FileOutputStream(file),
            onCancel = { runCatching { file.delete() } }
        )
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($i)$ext")
            i++
        }
        return candidate
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "download_${System.currentTimeMillis()}" }
    }

    private fun resolveMimeType(url: String, hinted: String?): String {
        if (url.startsWith("data:", ignoreCase = true)) {
            return url.substringAfter("data:").substringBefore(';').substringBefore(',').ifBlank { "application/octet-stream" }
        }
        if (!hinted.isNullOrBlank() && hinted != "application/octet-stream") return hinted
        val cleanUrl = url.substringBefore('?').substringBefore('#')
        val ext = MimeTypeMap.getFileExtensionFromUrl(cleanUrl)
        if (!ext.isNullOrBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())?.let { return it }
        }
        return hinted?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format(java.util.Locale.US, "%.1f MB", mb)
            return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
