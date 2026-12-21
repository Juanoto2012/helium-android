package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import java.util.Locale

enum class SitePermissionType(val id: String, val label: String) {
    CAMERA("camera", "Camera"),
    MICROPHONE("microphone", "Microphone"),
    LOCATION("location", "Location"),
    NOTIFICATIONS("notifications", "Notifications"),
    PROTECTED_MEDIA("protected_media", "Protected media (DRM)");

    companion object {
        fun fromId(id: String): SitePermissionType? = entries.firstOrNull { it.id == id }
    }
}

enum class PermissionDecision(val id: String, val label: String) {
    ASK("ask", "Ask"),
    ALLOW("allow", "Allow"),
    DENY("deny", "Block");

    companion object {
        fun fromId(id: String?): PermissionDecision = entries.firstOrNull { it.id == id } ?: ASK
    }
}

data class SitePermissionRecord(
    val origin: String,
    val type: SitePermissionType,
    val decision: PermissionDecision
)

class SitePermissionManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("helium_site_permissions", Context.MODE_PRIVATE)

    fun normalizeOrigin(urlOrOrigin: String?): String {
        if (urlOrOrigin.isNullOrBlank()) return ""
        return runCatching {
            val u = Uri.parse(urlOrOrigin)
            val host = u.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            if (!host.isNullOrBlank()) host else urlOrOrigin.lowercase(Locale.ROOT)
        }.getOrElse { urlOrOrigin.lowercase(Locale.ROOT) }
    }

    fun getDecision(origin: String, type: SitePermissionType): PermissionDecision {
        val norm = normalizeOrigin(origin)
        if (norm.isEmpty()) return PermissionDecision.ASK
        val raw = prefs.getString("$norm|${type.id}", null)
        return PermissionDecision.fromId(raw)
    }

    fun setDecision(origin: String, type: SitePermissionType, decision: PermissionDecision) {
        val norm = normalizeOrigin(origin)
        if (norm.isEmpty()) return
        val editor = prefs.edit()
        val key = "$norm|${type.id}"
        if (decision == PermissionDecision.ASK) {
            editor.remove(key)
        } else {
            editor.putString(key, decision.id)
        }
        editor.apply()
    }

    fun getAllRecords(): List<SitePermissionRecord> {
        val list = mutableListOf<SitePermissionRecord>()
        for ((key, value) in prefs.all) {
            val parts = key.split('|')
            if (parts.size != 2) continue
            val type = SitePermissionType.fromId(parts[1]) ?: continue
            val decision = PermissionDecision.fromId(value as? String)
            if (decision != PermissionDecision.ASK) {
                list.add(SitePermissionRecord(parts[0], type, decision))
            }
        }
        return list.sortedWith(compareBy({ it.origin }, { it.type.label }))
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }
}
