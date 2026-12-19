package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class FaviconStore(context: Context) {

    private val dir = File(context.filesDir, "favicons").apply {
        if (!exists()) mkdirs()
    }

    private val memoryCache = object : LruCache<String, Bitmap>(48) {}

    fun saveFavicon(url: String, rawBitmap: Bitmap) {
        val host = extractHost(url) ?: return
        runCatching {
            val scaled = if (rawBitmap.width > 96 || rawBitmap.height > 96) {
                Bitmap.createScaledBitmap(rawBitmap, 64, 64, true)
            } else {
                rawBitmap
            }
            memoryCache.put(host, scaled)
            val outFile = fileForHost(host)
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.PNG, 90, fos)
            }
        }
    }

    fun loadFavicon(url: String): Bitmap? {
        val host = extractHost(url) ?: return null
        memoryCache.get(host)?.let { return it }
        val file = fileForHost(host)
        if (!file.exists()) return null
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath)?.also { bmp ->
                memoryCache.put(host, bmp)
            }
        }.getOrNull()
    }

    fun deleteFavicon(url: String) {
        val host = extractHost(url) ?: return
        memoryCache.remove(host)
        fileForHost(host).delete()
    }

    fun clearAll() {
        memoryCache.evictAll()
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun fileForHost(host: String): File {
        val safeName = host.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "$safeName.png")
    }

    private fun extractHost(url: String): String? {
        return try {
            Uri.parse(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.")
        } catch (_: Exception) {
            null
        }
    }
}
