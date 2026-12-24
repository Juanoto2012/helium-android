package com.example.downloads

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.Toast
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Integrated in-app download manager supporting:
 * - User-selected Storage Access Framework (SAF) folders & MediaStore Downloads (Android 10+)
 * - Real file opening with accurate MIME resolution, FileProvider URIs, and ClipData read grants
 * - Physical file deletion from SAF, MediaStore, and app storage
 * - Automatic APK update download into cache/updates and system PackageInstaller launch
 */
class HeliumDownloadManager(
    private val context: Context,
    private val database: BrowserDatabase,
    private val prefs: BrowserPreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val autoInstallIds = ConcurrentHashMap.newKeySet<Long>()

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
        suggestedFileName: String? = null,
        autoInstallIfApk: Boolean = false
    ): Long {
        val prelimMime = resolveMimeType(url, mimeType, suggestedFileName)
        val fileName = sanitizeFileName(
            suggestedFileName?.takeIf { it.isNotBlank() }
                ?: if (url.startsWith("data:", ignoreCase = true)) {
                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(prelimMime) ?: "bin"
                    "helium_image_${System.currentTimeMillis()}.$ext"
                } else {
                    URLUtil.guessFileName(url, contentDisposition, prelimMime)
                }
        )
        val safeMime = resolveMimeType(url, mimeType, fileName)

        val entryId = database.insertDownloadTask(
            fileName = fileName,
            url = url,
            mimeType = safeMime,
            status = DownloadEntry.STATUS_DOWNLOADING
        )
        if (autoInstallIfApk && isApkFile(fileName, safeMime)) {
            autoInstallIds.add(entryId)
        }
        refresh()
        HeliumNotificationHelper.showDownloadProgress(context, entryId, fileName, 0L, 0L)

        val job = scope.launch {
            if (url.startsWith("data:", ignoreCase = true)) {
                handleDataUrlDownload(entryId, url, fileName, safeMime)
            } else {
                handleHttpDownload(
                    id = entryId,
                    url = url,
                    userAgent = userAgent,
                    fileName = fileName,
                    mimeType = safeMime,
                    isAppUpdate = autoInstallIfApk && isApkFile(fileName, safeMime)
                )
            }
        }
        activeJobs[entryId] = job
        job.invokeOnCompletion {
            activeJobs.remove(entryId)
            autoInstallIds.remove(entryId)
        }
        return entryId
    }

    fun cancel(entryId: Long) {
        activeJobs.remove(entryId)?.cancel()
        autoInstallIds.remove(entryId)
        database.updateDownloadStatus(entryId, DownloadEntry.STATUS_CANCELLED, null)
        HeliumNotificationHelper.cancelDownloadNotification(context, entryId)
        refresh()
    }

    fun retry(entry: DownloadEntry, userAgent: String = "", autoInstallIfApk: Boolean = false) {
        activeJobs.remove(entry.id)?.cancel()
        autoInstallIds.remove(entry.id)
        val isApk = isApkFile(entry.fileName, entry.mimeType)
        if (autoInstallIfApk && isApk) {
            autoInstallIds.add(entry.id)
        }
        database.updateDownloadProgress(entry.id, 0L, 0L, DownloadEntry.STATUS_DOWNLOADING)
        refresh()
        HeliumNotificationHelper.showDownloadProgress(context, entry.id, entry.fileName, 0L, 0L)
        val job = scope.launch {
            // Remove any leftover partial file before retrying
            deletePhysicalFile(entry.localUri, entry.fileName)
            if (entry.url.startsWith("data:", ignoreCase = true)) {
                handleDataUrlDownload(entry.id, entry.url, entry.fileName, entry.mimeType)
            } else {
                handleHttpDownload(
                    id = entry.id,
                    url = entry.url,
                    userAgent = userAgent,
                    fileName = entry.fileName,
                    mimeType = resolveMimeType(entry.url, entry.mimeType, entry.fileName),
                    isAppUpdate = autoInstallIfApk && isApk
                )
            }
        }
        activeJobs[entry.id] = job
        job.invokeOnCompletion {
            activeJobs.remove(entry.id)
            autoInstallIds.remove(entry.id)
        }
    }

    /**
     * Removes the download record AND deletes the actual file from the download folder
     * (SAF tree, MediaStore Downloads, app-specific Downloads, or cache/updates).
     */
    fun delete(entryId: Long, deleteFile: Boolean = true, onDone: ((Boolean) -> Unit)? = null) {
        val existing = database.getDownloads().firstOrNull { it.id == entryId }
        activeJobs.remove(entryId)?.cancel()
        autoInstallIds.remove(entryId)
        database.deleteDownload(entryId)
        HeliumNotificationHelper.cancelDownloadNotification(context, entryId)
        refresh()

        if (!deleteFile || existing == null) {
            onDone?.invoke(false)
            return
        }
        scope.launch {
            val fileDeleted = deletePhysicalFile(existing.localUri, existing.fileName)
            onDone?.invoke(fileDeleted)
        }
    }

    fun clearAll(deleteFiles: Boolean = true, onDone: ((Int) -> Unit)? = null) {
        val snapshot = database.getDownloads()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        autoInstallIds.clear()
        snapshot.forEach { HeliumNotificationHelper.cancelDownloadNotification(context, it.id) }
        database.clearDownloads()
        refresh()

        if (!deleteFiles || snapshot.isEmpty()) {
            onDone?.invoke(0)
            return
        }
        scope.launch {
            var deletedCount = 0
            for (entry in snapshot) {
                if (deletePhysicalFile(entry.localUri, entry.fileName)) {
                    deletedCount++
                }
            }
            onDone?.invoke(deletedCount)
        }
    }

    fun buildOpenIntent(entry: DownloadEntry): Intent? {
        val rawUri = entry.localUri ?: return null
        val parsedUri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return null
        val safeUri = ensureContentUri(parsedUri) ?: return null
        val mime = resolveMimeType(entry.url, entry.mimeType, entry.fileName)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(safeUri, mime)
            clipData = ClipData.newRawUri(entry.fileName, safeUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Opens a completed download safely, handling APK install permissions, accurate MIME types,
     * missing files, and chooser fallbacks.
     */
    fun openEntry(uiContext: Context, entry: DownloadEntry): Boolean {
        val rawUri = entry.localUri
        if (rawUri.isNullOrBlank()) {
            showToast(uiContext, "File path unavailable", Toast.LENGTH_SHORT)
            return false
        }
        val parsedUri = runCatching { Uri.parse(rawUri) }.getOrNull()
        if (parsedUri == null || !doesUriExist(parsedUri)) {
            showToast(uiContext, "File was moved or deleted", Toast.LENGTH_SHORT)
            return false
        }

        val mime = resolveMimeType(entry.url, entry.mimeType, entry.fileName)
        if (isApkFile(entry.fileName, mime)) {
            return launchApkInstaller(uiContext, entry, showPermissionPrompt = true)
        }

        val openIntent = buildOpenIntent(entry) ?: run {
            showToast(uiContext, "Unable to open ${entry.fileName}", Toast.LENGTH_SHORT)
            return false
        }
        return try {
            uiContext.startActivity(openIntent)
            true
        } catch (_: ActivityNotFoundException) {
            // Retry once with wildcard MIME via chooser so user can pick a compatible viewer
            val safeUri = openIntent.data ?: return false
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(safeUri, "*/*")
                clipData = ClipData.newRawUri(entry.fileName, safeUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(fallback, "Open ${entry.fileName}").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                uiContext.startActivity(chooser)
                true
            }.getOrElse {
                showToast(uiContext, "No app available to open ${entry.fileName}", Toast.LENGTH_SHORT)
                false
            }
        } catch (_: SecurityException) {
            showToast(uiContext, "Permission denied opening ${entry.fileName}", Toast.LENGTH_SHORT)
            false
        } catch (_: Exception) {
            showToast(uiContext, "Unable to open ${entry.fileName}", Toast.LENGTH_SHORT)
            false
        }
    }

    /**
     * Launches Android's system PackageInstaller for a downloaded APK update.
     * On Android 8+, opens the "Install unknown apps" settings screen if not yet granted.
     */
    fun launchApkInstaller(
        launchContext: Context,
        entry: DownloadEntry,
        showPermissionPrompt: Boolean
    ): Boolean {
        val rawUri = entry.localUri ?: return false
        val parsedUri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return false
        val safeUri = ensureContentUri(parsedUri) ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            if (showPermissionPrompt) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching {
                    launchContext.startActivity(permIntent)
                    showToast(
                        launchContext,
                        "Allow 'Install unknown apps' to install ${entry.fileName}",
                        Toast.LENGTH_LONG
                    )
                }.onFailure {
                    showToast(
                        launchContext,
                        "Enable 'Install unknown apps' in Settings to install APK",
                        Toast.LENGTH_LONG
                    )
                }
            }
            return false
        }

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(safeUri, APK_MIME_TYPE)
            clipData = ClipData.newRawUri(entry.fileName, safeUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            launchContext.startActivity(installIntent)
            true
        }.getOrElse {
            if (showPermissionPrompt) {
                showToast(launchContext, "Unable to start APK installer", Toast.LENGTH_SHORT)
            }
            false
        }
    }

    private fun showToast(toastContext: Context, message: String, duration: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { Toast.makeText(toastContext, message, duration).show() }
        } else {
            Handler(Looper.getMainLooper()).post {
                runCatching { Toast.makeText(toastContext.applicationContext, message, duration).show() }
            }
        }
    }

    private fun ensureContentUri(uri: Uri): Uri? {
        if (uri.scheme.equals("content", ignoreCase = true)) return uri
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val filePath = uri.path ?: return null
            val file = File(filePath)
            if (!file.exists()) return null
            return runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
        }
        return null
    }

    private fun doesUriExist(uri: Uri): Boolean {
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "file" -> uri.path?.let { File(it).exists() } ?: false
            "content" -> {
                resolveAppLocalFile(uri)?.let { return it.exists() }
                runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
                }.getOrDefault(false)
            }
            else -> false
        }
    }

    private fun deletePhysicalFile(localUriStr: String?, fileName: String): Boolean {
        val resolver = context.contentResolver
        var deleted = false

        if (!localUriStr.isNullOrBlank()) {
            val uri = runCatching { Uri.parse(localUriStr) }.getOrNull()
            if (uri != null) {
                when (uri.scheme?.lowercase(Locale.ROOT)) {
                    "file" -> {
                        val f = uri.path?.let { File(it) }
                        if (f != null && f.exists()) {
                            deleted = runCatching { f.delete() }.getOrDefault(false)
                        }
                    }
                    "content" -> {
                        // 1. If served by our FileProvider, delete the underlying File directly
                        val localFile = resolveAppLocalFile(uri)
                        if (localFile != null && localFile.exists()) {
                            deleted = runCatching { localFile.delete() }.getOrDefault(false)
                        }
                        // 2. SAF Document tree URI
                        if (!deleted && DocumentsContract.isDocumentUri(context, uri)) {
                            deleted = runCatching {
                                DocumentsContract.deleteDocument(resolver, uri)
                            }.getOrDefault(false)
                        }
                        // 3. MediaStore Downloads URI or generic ContentResolver delete
                        if (!deleted) {
                            deleted = runCatching {
                                resolver.delete(uri, null, null) > 0
                            }.getOrDefault(false)
                        }
                    }
                }
            }
        }

        // Fallback cleanup for matching MediaStore Downloads row only when no URI was recorded
        if (!deleted && localUriStr.isNullOrBlank() && fileName.isNotBlank() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        ) {
            runCatching {
                val rows = resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(fileName)
                )
                if (rows > 0) deleted = true
            }
        }

        // Fallback cleanup for app-specific download/update directories if still present
        if (!deleted && fileName.isNotBlank() && localUriStr.isNullOrBlank()) {
            val safeName = sanitizeFileName(fileName)
            listOfNotNull(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                File(context.cacheDir, "updates")
            ).forEach { dir ->
                val candidate = File(dir, safeName)
                if (candidate.exists() && isInsideDir(candidate, dir)) {
                    if (runCatching { candidate.delete() }.getOrDefault(false)) deleted = true
                }
            }
        }

        return deleted
    }

    /**
     * Resolves a FileProvider URI owned by this app back to its backing File strictly
     * within allowed app directories (prevents path traversal).
     */
    private fun resolveAppLocalFile(uri: Uri): File? {
        if (uri.authority != "${context.packageName}.fileprovider") return null
        val segments = uri.pathSegments ?: return null
        if (segments.size < 2) return null
        val rootName = segments[0]
        val relPath = segments.drop(1).joinToString("/")
        if (relPath.isBlank() || relPath.contains("..")) return null

        val baseDir = when (rootName) {
            "downloads" -> context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            "internal_downloads" -> context.filesDir
            "updates" -> File(context.cacheDir, "updates")
            else -> null
        } ?: return null

        val target = File(baseDir, relPath)
        return if (isInsideDir(target, baseDir)) target else null
    }

    private fun isInsideDir(file: File, dir: File): Boolean {
        return runCatching {
            val dirCanon = dir.canonicalPath + File.separator
            file.canonicalPath.startsWith(dirCanon)
        }.getOrDefault(false)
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
            target = openOutputTarget(fileName, mimeType, isAppUpdate = false)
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
        mimeType: String,
        isAppUpdate: Boolean
    ) {
        var conn: HttpURLConnection? = null
        var target: OutputTarget? = null
        try {
            var currentUrl = url
            var redirects = 0
            while (true) {
                val parsed = URL(currentUrl)
                val proto = parsed.protocol.lowercase(Locale.ROOT)
                if (proto != "https" && proto != "http") {
                    throw IllegalArgumentException("Unsupported download scheme: $proto")
                }
                val c = (parsed.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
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
                    if (location.isNullOrBlank() || redirects >= 8) {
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
            val headerMime = activeConn.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
            val finalMime = resolveMimeType(currentUrl, headerMime ?: mimeType, fileName)
            target = openOutputTarget(fileName, finalMime, isAppUpdate = isAppUpdate)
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
            val finished = database.getDownloads().firstOrNull { it.id == id }
            if (finished != null) {
                val shouldAutoInstall = autoInstallIds.remove(id) || isAppUpdate
                HeliumNotificationHelper.showDownloadFinished(context, finished, buildOpenIntent(finished))
                if (shouldAutoInstall && isApkFile(finished.fileName, finalMime)) {
                    // Launch system PackageInstaller immediately after update APK download completes
                    launchApkInstaller(context, finished, showPermissionPrompt = true)
                }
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

    private fun openOutputTarget(fileName: String, mimeType: String, isAppUpdate: Boolean): OutputTarget {
        // 0. App update APKs go to cache/updates served via FileProvider for reliable PackageInstaller launch
        if (isAppUpdate) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val file = File(dir, sanitizeFileName(fileName))
            if (file.exists()) runCatching { file.delete() }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            return OutputTarget(
                uri = uri,
                stream = FileOutputStream(file),
                onCancel = { runCatching { file.delete() } }
            )
        }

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
                val os = runCatching { resolver.openOutputStream(created, "w") }.getOrNull()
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

    internal fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim()
        return cleaned.ifBlank { "download_${System.currentTimeMillis()}" }
    }

    internal fun isApkFile(fileName: String, mimeType: String?): Boolean {
        return fileName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals(APK_MIME_TYPE, ignoreCase = true)
    }

    internal fun resolveMimeType(url: String, hinted: String?, fileName: String? = null): String {
        if (url.startsWith("data:", ignoreCase = true)) {
            return url.substringAfter("data:").substringBefore(';').substringBefore(',').ifBlank { "application/octet-stream" }
        }
        val nameExt = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        if (nameExt == "apk") return APK_MIME_TYPE
        if (!hinted.isNullOrBlank() && hinted != "application/octet-stream" && hinted != "*/*") {
            return hinted
        }
        if (nameExt.isNotBlank() && nameExt != fileName?.lowercase(Locale.ROOT)) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(nameExt)?.let { return it }
            EXTRA_MIME_MAP[nameExt]?.let { return it }
        }
        val cleanUrl = url.substringBefore('?').substringBefore('#')
        val urlExt = MimeTypeMap.getFileExtensionFromUrl(cleanUrl)?.lowercase(Locale.ROOT).orEmpty()
        if (urlExt == "apk") return APK_MIME_TYPE
        if (urlExt.isNotBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(urlExt)?.let { return it }
            EXTRA_MIME_MAP[urlExt]?.let { return it }
        }
        return hinted?.takeIf { it.isNotBlank() } ?: "*/*"
    }

    companion object {
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        private val EXTRA_MIME_MAP = mapOf(
            "pdf" to "application/pdf",
            "zip" to "application/zip",
            "rar" to "application/vnd.rar",
            "7z" to "application/x-7z-compressed",
            "tar" to "application/x-tar",
            "gz" to "application/gzip",
            "mp3" to "audio/mpeg",
            "m4a" to "audio/mp4",
            "flac" to "audio/flac",
            "ogg" to "audio/ogg",
            "wav" to "audio/wav",
            "mp4" to "video/mp4",
            "webm" to "video/webm",
            "mkv" to "video/x-matroska",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "txt" to "text/plain",
            "csv" to "text/csv",
            "json" to "application/json",
            "xml" to "application/xml",
            "html" to "text/html",
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        )

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
            return String.format(Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
