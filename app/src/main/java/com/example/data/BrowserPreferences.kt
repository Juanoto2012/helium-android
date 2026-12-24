package com.example.data

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate

enum class AppThemeMode(val id: String, val label: String, val nightMode: Int) {
    DARK("dark", "Dark (Helium Default)", AppCompatDelegate.MODE_NIGHT_YES),
    LIGHT("light", "Light", AppCompatDelegate.MODE_NIGHT_NO),
    SYSTEM("system", "Follow System", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);

    companion object {
        fun fromId(id: String?): AppThemeMode =
            entries.firstOrNull { it.id == id } ?: DARK
    }
}

class BrowserPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("helium_browser_prefs", Context.MODE_PRIVATE)

    var setupCompleted: Boolean
        get() = prefs.getBoolean(KEY_SETUP_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP_COMPLETED, value).apply()

    var themeMode: AppThemeMode
        get() = AppThemeMode.fromId(prefs.getString(KEY_THEME_MODE, AppThemeMode.DARK.id))
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.id).apply()

    var zoomPercent: Int
        get() = prefs.getInt(KEY_ZOOM_PERCENT, 100)
        set(value) = prefs.edit().putInt(KEY_ZOOM_PERCENT, value.coerceIn(50, 200)).apply()

    var javascriptEnabled: Boolean
        get() = prefs.getBoolean(KEY_JS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_JS_ENABLED, value).apply()

    var httpsUpgradeEnabled: Boolean
        get() = prefs.getBoolean(KEY_HTTPS_UPGRADE, false)
        set(value) = prefs.edit().putBoolean(KEY_HTTPS_UPGRADE, value).apply()

    var downloadTreeUri: String?
        get() = prefs.getString(KEY_DOWNLOAD_TREE_URI, null)
        set(value) = prefs.edit().putString(KEY_DOWNLOAD_TREE_URI, value).apply()

    var downloadFolderLabel: String
        get() = prefs.getString(KEY_DOWNLOAD_FOLDER_LABEL, "Downloads (Default)") ?: "Downloads (Default)"
        set(value) = prefs.edit().putString(KEY_DOWNLOAD_FOLDER_LABEL, value).apply()

    var dailyUpdateChecksEnabled: Boolean
        get() = prefs.getBoolean(KEY_DAILY_UPDATES, true)
        set(value) = prefs.edit().putBoolean(KEY_DAILY_UPDATES, value).apply()

    var lastNotifiedUpdateTag: String?
        get() = prefs.getString(KEY_LAST_NOTIFIED_UPDATE_TAG, null)
        set(value) = prefs.edit().putString(KEY_LAST_NOTIFIED_UPDATE_TAG, value).apply()

    var dynamicColorsEnabled: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_COLORS, true)
        set(value) = prefs.edit().putBoolean(KEY_DYNAMIC_COLORS, value).apply()

    var siteNotificationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_SITE_NOTIFICATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_SITE_NOTIFICATIONS, value).apply()

    var fingerprintProtectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_FINGERPRINT_PROTECTION, true)
        set(value) = prefs.edit().putBoolean(KEY_FINGERPRINT_PROTECTION, value).apply()

    var autoUpdateFiltersEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE_FILTERS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_UPDATE_FILTERS, value).apply()

    var lastFilterAutoUpdateMs: Long
        get() = prefs.getLong(KEY_LAST_FILTER_AUTO_UPDATE, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_FILTER_AUTO_UPDATE, value).apply()

    fun applyThemeMode() {
        AppCompatDelegate.setDefaultNightMode(themeMode.nightMode)
    }

    companion object {
        private const val KEY_SETUP_COMPLETED = "setup_completed"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_DYNAMIC_COLORS = "dynamic_colors_enabled"
        private const val KEY_ZOOM_PERCENT = "zoom_percent"
        private const val KEY_JS_ENABLED = "javascript_enabled"
        private const val KEY_HTTPS_UPGRADE = "https_upgrade"
        private const val KEY_DOWNLOAD_TREE_URI = "download_tree_uri"
        private const val KEY_DOWNLOAD_FOLDER_LABEL = "download_folder_label"
        private const val KEY_DAILY_UPDATES = "daily_updates_enabled"
        private const val KEY_LAST_NOTIFIED_UPDATE_TAG = "last_notified_update_tag"
        private const val KEY_SITE_NOTIFICATIONS = "site_notifications_enabled"
        private const val KEY_FINGERPRINT_PROTECTION = "fingerprint_protection_enabled"
        private const val KEY_AUTO_UPDATE_FILTERS = "auto_update_filters_enabled"
        private const val KEY_LAST_FILTER_AUTO_UPDATE = "last_filter_auto_update_ms"
    }
}
