package com.example

import android.app.Application
import com.example.adblock.HeliumBlockEngine
import com.example.data.BrowserDatabase
import com.example.data.BrowserPreferences
import com.example.data.FaviconStore
import com.example.data.SitePermissionManager
import com.example.downloads.HeliumDownloadManager
import com.example.notifications.HeliumNotificationHelper
import com.example.privacy.FingerprintShield
import com.example.services.HeliumServices
import com.example.services.HeliumUpdateJobService
import com.example.tabs.TabManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class HeliumApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var prefs: BrowserPreferences
        private set
    lateinit var database: BrowserDatabase
        private set
    lateinit var faviconStore: FaviconStore
        private set
    lateinit var blockEngine: HeliumBlockEngine
        private set
    lateinit var fingerprintShield: FingerprintShield
        private set
    lateinit var services: HeliumServices
        private set
    lateinit var downloadManager: HeliumDownloadManager
        private set
    lateinit var sitePermissions: SitePermissionManager
        private set
    val tabManager = TabManager()

    override fun onCreate() {
        super.onCreate()
        prefs = BrowserPreferences(this)
        prefs.applyThemeMode()
        runCatching {
            val options = com.google.android.material.color.DynamicColorsOptions.Builder()
                .setPrecondition { _, _ -> prefs.dynamicColorsEnabled }
                .build()
            com.google.android.material.color.DynamicColors.applyToActivitiesIfAvailable(this, options)
        }
        HeliumNotificationHelper.createChannels(this)
        database = BrowserDatabase(this)
        faviconStore = FaviconStore(this)
        blockEngine = HeliumBlockEngine(this)
        fingerprintShield = FingerprintShield()
        services = HeliumServices(this)
        downloadManager = HeliumDownloadManager(this, database, prefs)
        sitePermissions = SitePermissionManager(this)

        HeliumUpdateJobService.scheduleDailyCheck(this, prefs.dailyUpdateChecksEnabled)

        appScope.launch {
            blockEngine.ensureInitialized()
            if (prefs.autoUpdateFiltersEnabled &&
                blockEngine.shouldAutoUpdateLists(prefs.lastFilterAutoUpdateMs)
            ) {
                val result = blockEngine.updateEnabledLists()
                if (result.succeeded > 0) {
                    prefs.lastFilterAutoUpdateMs = System.currentTimeMillis()
                }
            }
        }
    }
}
