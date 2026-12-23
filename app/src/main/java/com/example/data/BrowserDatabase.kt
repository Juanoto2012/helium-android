package com.example.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.userscripts.UserscriptManager

data class HistoryEntry(
    val id: Long,
    val title: String,
    val url: String,
    val visitedAt: Long,
    val visitCount: Int = 1
)

data class BookmarkEntry(
    val id: Long,
    val title: String,
    val url: String,
    val createdAt: Long
)

data class DownloadEntry(
    val id: Long,
    val systemDownloadId: Long,
    val fileName: String,
    val url: String,
    val mimeType: String,
    val createdAt: Long,
    val localUri: String? = null,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val status: String = STATUS_COMPLETED
) {
    companion object {
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"
    }
}

data class UserscriptEntry(
    val id: Long,
    val name: String,
    val matchPattern: String,
    val code: String,
    val enabled: Boolean,
    val version: String = "1.0",
    val description: String = "",
    val runAt: String = "document-end",
    val sourceUrl: String = ""
)

class BrowserDatabase(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                visited_at INTEGER NOT NULL,
                visit_count INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE downloads (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                system_download_id INTEGER NOT NULL,
                file_name TEXT NOT NULL,
                url TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                local_uri TEXT,
                bytes_downloaded INTEGER NOT NULL DEFAULT 0,
                total_bytes INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'completed'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE userscripts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                match_pattern TEXT NOT NULL,
                code TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                version TEXT NOT NULL DEFAULT '1.0',
                description TEXT NOT NULL DEFAULT '',
                run_at TEXT NOT NULL DEFAULT 'document-end',
                source_url TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_url ON history(url)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_visited_at ON history(visited_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_created_at ON downloads(created_at DESC)")

        val sampleDark = ContentValues().apply {
            put("name", "Clean Link Referrer Stripper")
            put("match_pattern", "*")
            put(
                "code",
                "document.querySelectorAll('a[href]').forEach(function(a){a.rel='noopener noreferrer';});"
            )
            put("enabled", 1)
            put("version", "1.0")
            put("description", "Adds rel=noopener noreferrer to links")
            put("run_at", "document-end")
            put("source_url", "")
        }
        db.insert("userscripts", null, sampleDark)

        val sampleCopy = ContentValues().apply {
            put("name", "Enable Text Selection & Copy")
            put("match_pattern", "*")
            put(
                "code",
                "var s=document.createElement('style');s.textContent='*{user-select:text!important;-webkit-user-select:text!important;}';(document.head||document.documentElement).appendChild(s);"
            )
            put("enabled", 0)
            put("version", "1.0")
            put("description", "Forces selectable text on restrictive pages")
            put("run_at", "document-end")
            put("source_url", "")
        }
        db.insert("userscripts", null, sampleCopy)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE downloads ADD COLUMN local_uri TEXT") }
            runCatching { db.execSQL("ALTER TABLE downloads ADD COLUMN bytes_downloaded INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE downloads ADD COLUMN total_bytes INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE downloads ADD COLUMN status TEXT NOT NULL DEFAULT 'completed'") }

            runCatching { db.execSQL("ALTER TABLE userscripts ADD COLUMN version TEXT NOT NULL DEFAULT '1.0'") }
            runCatching { db.execSQL("ALTER TABLE userscripts ADD COLUMN description TEXT NOT NULL DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE userscripts ADD COLUMN run_at TEXT NOT NULL DEFAULT 'document-end'") }
            runCatching { db.execSQL("ALTER TABLE userscripts ADD COLUMN source_url TEXT NOT NULL DEFAULT ''") }
        }
        if (oldVersion < 4) {
            runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_url ON history(url)") }
            runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_visited_at ON history(visited_at DESC)") }
            runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_created_at ON downloads(created_at DESC)") }
        }
    }

    // --- History ---
    fun addHistory(title: String, url: String) {
        if (url.isBlank() || url.startsWith("helium:") || url.startsWith("about:")) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var previousCount = 0
            db.rawQuery("SELECT visit_count FROM history WHERE url = ? LIMIT 1", arrayOf(url)).use { c ->
                if (c.moveToFirst()) previousCount = c.getInt(0)
            }
            db.delete("history", "url = ?", arrayOf(url))
            val cv = ContentValues().apply {
                put("title", title.ifBlank { url })
                put("url", url)
                put("visited_at", System.currentTimeMillis())
                put("visit_count", previousCount + 1)
            }
            db.insert("history", null, cv)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getHistory(limit: Int = 200): List<HistoryEntry> {
        val list = mutableListOf<HistoryEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, url, visited_at, visit_count FROM history ORDER BY visited_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    HistoryEntry(
                        id = c.getLong(0),
                        title = c.getString(1),
                        url = c.getString(2),
                        visitedAt = c.getLong(3),
                        visitCount = c.getInt(4)
                    )
                )
            }
        }
        return list
    }

    fun getTopVisitedSites(limit: Int = 8): List<HistoryEntry> {
        val seenHosts = HashSet<String>()
        val result = mutableListOf<HistoryEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, url, visited_at, visit_count FROM history ORDER BY visit_count DESC, visited_at DESC LIMIT 60",
            null
        ).use { c ->
            while (c.moveToNext() && result.size < limit) {
                val url = c.getString(2)
                val host = try {
                    android.net.Uri.parse(url).host?.lowercase()?.removePrefix("www.") ?: url
                } catch (_: Exception) {
                    url
                }
                if (seenHosts.add(host)) {
                    result.add(
                        HistoryEntry(
                            id = c.getLong(0),
                            title = c.getString(1),
                            url = url,
                            visitedAt = c.getLong(3),
                            visitCount = c.getInt(4)
                        )
                    )
                }
            }
        }
        return result
    }

    fun deleteHistoryItem(id: Long) {
        writableDatabase.delete("history", "id = ?", arrayOf(id.toString()))
    }

    fun clearHistory() {
        writableDatabase.delete("history", null, null)
    }

    // --- Bookmarks ---
    fun isBookmarked(url: String): Boolean {
        if (url.isBlank()) return false
        readableDatabase.rawQuery(
            "SELECT 1 FROM bookmarks WHERE url = ? LIMIT 1",
            arrayOf(url)
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun toggleBookmark(title: String, url: String): Boolean {
        if (url.isBlank() || url.startsWith("helium:") || url.startsWith("about:")) return false
        return if (isBookmarked(url)) {
            writableDatabase.delete("bookmarks", "url = ?", arrayOf(url))
            false
        } else {
            val cv = ContentValues().apply {
                put("title", title.ifBlank { url })
                put("url", url)
                put("created_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            true
        }
    }

    fun getBookmarks(): List<BookmarkEntry> {
        val list = mutableListOf<BookmarkEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, url, created_at FROM bookmarks ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    BookmarkEntry(
                        id = c.getLong(0),
                        title = c.getString(1),
                        url = c.getString(2),
                        createdAt = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun deleteBookmark(id: Long) {
        writableDatabase.delete("bookmarks", "id = ?", arrayOf(id.toString()))
    }

    fun searchHistory(query: String, limit: Int = 3): List<HistoryEntry> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val like = "%$q%"
        val list = mutableListOf<HistoryEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, url, visited_at, visit_count FROM history " +
                "WHERE title LIKE ? OR url LIKE ? ORDER BY visit_count DESC, visited_at DESC LIMIT ?",
            arrayOf(like, like, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    HistoryEntry(
                        id = c.getLong(0),
                        title = c.getString(1),
                        url = c.getString(2),
                        visitedAt = c.getLong(3),
                        visitCount = c.getInt(4)
                    )
                )
            }
        }
        return list
    }

    fun searchBookmarks(query: String, limit: Int = 3): List<BookmarkEntry> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val like = "%$q%"
        val list = mutableListOf<BookmarkEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, url, created_at FROM bookmarks " +
                "WHERE title LIKE ? OR url LIKE ? ORDER BY created_at DESC LIMIT ?",
            arrayOf(like, like, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    BookmarkEntry(
                        id = c.getLong(0),
                        title = c.getString(1),
                        url = c.getString(2),
                        createdAt = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    // --- Downloads ---
    fun insertDownloadTask(
        fileName: String,
        url: String,
        mimeType: String,
        status: String = DownloadEntry.STATUS_DOWNLOADING
    ): Long {
        val cv = ContentValues().apply {
            put("system_download_id", -1L)
            put("file_name", fileName)
            put("url", url)
            put("mime_type", mimeType)
            put("created_at", System.currentTimeMillis())
            put("bytes_downloaded", 0L)
            put("total_bytes", 0L)
            put("status", status)
        }
        return writableDatabase.insert("downloads", null, cv)
    }

    fun updateDownloadProgress(id: Long, bytesDownloaded: Long, totalBytes: Long, status: String) {
        val cv = ContentValues().apply {
            put("bytes_downloaded", bytesDownloaded)
            put("total_bytes", totalBytes)
            put("status", status)
        }
        writableDatabase.update("downloads", cv, "id = ?", arrayOf(id.toString()))
    }

    fun updateDownloadStatus(id: Long, status: String, localUri: String?) {
        val cv = ContentValues().apply {
            put("status", status)
            if (localUri != null) put("local_uri", localUri)
        }
        writableDatabase.update("downloads", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteDownload(id: Long) {
        writableDatabase.delete("downloads", "id = ?", arrayOf(id.toString()))
    }

    fun recordDownload(systemDownloadId: Long, fileName: String, url: String, mimeType: String) {
        val cv = ContentValues().apply {
            put("system_download_id", systemDownloadId)
            put("file_name", fileName)
            put("url", url)
            put("mime_type", mimeType)
            put("created_at", System.currentTimeMillis())
            put("status", DownloadEntry.STATUS_COMPLETED)
        }
        writableDatabase.insert("downloads", null, cv)
    }

    fun getDownloads(): List<DownloadEntry> {
        val list = mutableListOf<DownloadEntry>()
        readableDatabase.rawQuery(
            "SELECT id, system_download_id, file_name, url, mime_type, created_at, local_uri, bytes_downloaded, total_bytes, status FROM downloads ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    DownloadEntry(
                        id = c.getLong(0),
                        systemDownloadId = c.getLong(1),
                        fileName = c.getString(2),
                        url = c.getString(3),
                        mimeType = c.getString(4),
                        createdAt = c.getLong(5),
                        localUri = c.getString(6),
                        bytesDownloaded = c.getLong(7),
                        totalBytes = c.getLong(8),
                        status = c.getString(9) ?: DownloadEntry.STATUS_COMPLETED
                    )
                )
            }
        }
        return list
    }

    fun clearDownloads() {
        writableDatabase.delete("downloads", null, null)
    }

    // --- Userscripts (GreasyFork / Greasemonkey compatible) ---
    fun getUserscripts(): List<UserscriptEntry> {
        val list = mutableListOf<UserscriptEntry>()
        readableDatabase.rawQuery(
            "SELECT id, name, match_pattern, code, enabled, version, description, run_at, source_url FROM userscripts ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    UserscriptEntry(
                        id = c.getLong(0),
                        name = c.getString(1),
                        matchPattern = c.getString(2),
                        code = c.getString(3),
                        enabled = c.getInt(4) == 1,
                        version = c.getString(5) ?: "1.0",
                        description = c.getString(6) ?: "",
                        runAt = c.getString(7) ?: "document-end",
                        sourceUrl = c.getString(8) ?: ""
                    )
                )
            }
        }
        return list
    }

    fun getMatchingEnabledUserscripts(url: String, documentStart: Boolean? = null): List<UserscriptEntry> {
        return getUserscripts().filter { script ->
            if (!script.enabled) return@filter false
            if (!UserscriptManager.matchesAnyPattern(url, script.matchPattern)) return@filter false
            when (documentStart) {
                true -> script.runAt.equals("document-start", ignoreCase = true)
                false -> !script.runAt.equals("document-start", ignoreCase = true)
                null -> true
            }
        }
    }

    fun addUserscript(
        name: String,
        matchPattern: String,
        code: String,
        version: String = "1.0",
        description: String = "",
        runAt: String = "document-end",
        sourceUrl: String = ""
    ) {
        val cv = ContentValues().apply {
            put("name", name.ifBlank { "Custom Script" })
            put("match_pattern", matchPattern.ifBlank { "*" })
            put("code", code)
            put("enabled", 1)
            put("version", version.ifBlank { "1.0" })
            put("description", description)
            put("run_at", runAt.ifBlank { "document-end" })
            put("source_url", sourceUrl)
        }
        writableDatabase.insert("userscripts", null, cv)
    }

    fun setUserscriptEnabled(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("userscripts", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteUserscript(id: Long) {
        writableDatabase.delete("userscripts", "id = ?", arrayOf(id.toString()))
    }

    companion object {
        private const val DB_NAME = "helium_browser.db"
        private const val DB_VERSION = 4
    }
}
