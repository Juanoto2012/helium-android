package com.example.ui

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.BuildConfig
import com.example.HeliumApplication
import com.example.R
import com.example.adblock.FilterListCatalog
import com.example.data.AppThemeMode
import com.example.data.DownloadEntry
import com.example.data.PermissionDecision
import com.example.data.SiteDataManager
import com.example.databinding.ActivityHeliumPageBinding
import com.example.notifications.HeliumNotificationHelper
import com.example.services.GitHubUpdateChecker
import com.example.services.HeliumUpdateJobService
import com.example.services.SearchEngine
import com.example.userscripts.UserscriptManager
import com.example.widget.HeliumSearchWidgetProvider
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class HeliumPageActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHeliumPageBinding
    private lateinit var app: HeliumApplication
    private var pageType: String = PAGE_SETTINGS
    private var onDownloadFolderSelected: ((String) -> Unit)? = null
    private var onUserscriptImported: (() -> Unit)? = null

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Notification permission denied — enable it in Android settings to receive alerts",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(treeUri, flags) }
            val label = formatTreeUriLabel(treeUri)
            app.prefs.downloadTreeUri = treeUri.toString()
            app.prefs.downloadFolderLabel = label
            onDownloadFolderSelected?.invoke(label)
            Toast.makeText(this, "Download folder set to: $label", Toast.LENGTH_SHORT).show()
        }
    }

    private val scriptFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: ""
                if (raw.isBlank()) {
                    Toast.makeText(this, "Selected script file is empty", Toast.LENGTH_SHORT).show()
                    return@runCatching
                }
                val parsed = UserscriptManager.parseMetadata(raw, uri.lastPathSegment.orEmpty())
                app.database.addUserscript(
                    name = parsed.name,
                    matchPattern = parsed.matchPatterns.joinToString("\n"),
                    code = parsed.code,
                    version = parsed.version,
                    description = parsed.description,
                    runAt = parsed.runAt,
                    sourceUrl = parsed.sourceUrl
                )
                onUserscriptImported?.invoke()
                Toast.makeText(this, "Imported '${parsed.name}' v${parsed.version}", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(this, "Failed to read script: ${it.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as HeliumApplication
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.helium_enter, R.anim.helium_exit)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.helium_pop_enter, R.anim.helium_pop_exit)
        }
        enableEdgeToEdge()

        binding = ActivityHeliumPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        (binding.rvPageList.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.pageRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        pageType = intent.getStringExtra(EXTRA_PAGE_TYPE) ?: PAGE_SETTINGS
        binding.btnPageBack.setOnClickListener { finish() }

        when (pageType) {
            PAGE_SETTINGS -> renderSettingsPage()
            PAGE_HISTORY -> renderHistoryPage()
            PAGE_DOWNLOADS -> renderDownloadsPage()
            PAGE_BOOKMARKS -> renderBookmarksPage()
            PAGE_SITE_COOKIES -> renderSiteCookiesPage()
            PAGE_SITE_PERMISSIONS -> renderSitePermissionsPage()
            PAGE_USERSCRIPTS -> renderUserscriptsPage()
            PAGE_FILTER_LISTS -> renderFilterListsPage()
            PAGE_BANGS -> renderBangsPage()
            else -> renderSettingsPage()
        }
    }

    private fun formatTreeUriLabel(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return "Custom folder"
        val clean = docId.substringAfter(':', docId).trim('/')
        return clean.ifBlank { "Custom folder" }
    }

    private fun openPage(type: String) {
        startActivity(Intent(this, HeliumPageActivity::class.java).putExtra(EXTRA_PAGE_TYPE, type))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.helium_enter, R.anim.helium_exit)
        }
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.helium_pop_enter, R.anim.helium_pop_exit)
        }
    }

    private fun returnUrlAndClose(url: String) {
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_OPEN_URL, url))
        finish()
    }

    private fun renderSettingsPage() {
        binding.tvPageTitle.text = "Settings"
        binding.pageListContainer.visibility = View.GONE
        binding.pageSearchContainer.visibility = View.GONE
        binding.settingsContentInclude.root.visibility = View.VISIBLE

        val s = binding.settingsContentInclude
        s.tvSettingsSearchEngineValue.text = app.services.defaultSearchEngine.displayName
        s.tvSettingsThemeValue.text = app.prefs.themeMode.label
        s.tvPageFilterSummary.text = app.blockEngine.getRuleCountSummary()

        s.switchPageGlobalBlock.isChecked = app.blockEngine.globalEnabled
        s.switchPageLanBlock.isChecked = app.blockEngine.lanProtectionEnabled
        s.switchPageCosmetic.isChecked = app.blockEngine.cosmeticFilteringEnabled
        s.switchPageFingerprint.isChecked = app.prefs.fingerprintProtectionEnabled
        s.switchPageAutoUpdateFilters.isChecked = app.prefs.autoUpdateFiltersEnabled
        s.switchPageStripParams.isChecked = app.services.stripTrackingEnabled
        s.switchPageBangs.isChecked = app.services.bangsEnabled
        s.switchPageJavaScript.isChecked = app.prefs.javascriptEnabled

        fun refreshFpSeedLabel() {
            val tag = Integer.toHexString(app.fingerprintShield.sessionSeed).take(6).uppercase()
            s.tvPageFingerprintSeed.text = if (app.prefs.fingerprintProtectionEnabled) {
                "Active seed #$tag • Tap to generate a new identity"
            } else {
                "Fingerprint randomization is paused"
            }
        }
        refreshFpSeedLabel()

        s.rowSettingsSearchEngine.setOnClickListener {
            val engines = SearchEngine.entries
            val names = engines.map { it.displayName }.toTypedArray()
            val idx = engines.indexOf(app.services.defaultSearchEngine).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Search engine")
                .setSingleChoiceItems(names, idx) { dlg, which ->
                    app.services.defaultSearchEngine = engines[which]
                    s.tvSettingsSearchEngineValue.text = engines[which].displayName
                    dlg.dismiss()
                }
                .show()
        }

        s.rowSettingsSiteCookies.setOnClickListener { openPage(PAGE_SITE_COOKIES) }
        s.rowSettingsFilterLists.setOnClickListener { openPage(PAGE_FILTER_LISTS) }
        s.rowSettingsManageBangs.setOnClickListener { openPage(PAGE_BANGS) }

        s.rowSettingsDeleteData.setOnClickListener {
            HeliumSettingsDialogs.showDeleteBrowsingDataDialog(this, app) {}
        }

        s.switchPageGlobalBlock.setOnCheckedChangeListener { _, checked ->
            app.blockEngine.globalEnabled = checked
        }
        s.switchPageLanBlock.setOnCheckedChangeListener { _, checked ->
            app.blockEngine.lanProtectionEnabled = checked
        }
        s.switchPageCosmetic.setOnCheckedChangeListener { _, checked ->
            app.blockEngine.cosmeticFilteringEnabled = checked
        }
        s.switchPageFingerprint.setOnCheckedChangeListener { _, checked ->
            app.prefs.fingerprintProtectionEnabled = checked
            refreshFpSeedLabel()
        }
        s.rowSettingsRotateFingerprint.setOnClickListener {
            app.fingerprintShield.rotateSeed()
            refreshFpSeedLabel()
            Toast.makeText(this, "Fingerprint seed rotated", Toast.LENGTH_SHORT).show()
        }
        s.switchPageAutoUpdateFilters.setOnCheckedChangeListener { _, checked ->
            app.prefs.autoUpdateFiltersEnabled = checked
        }
        s.switchPageStripParams.setOnCheckedChangeListener { _, checked ->
            app.services.stripTrackingEnabled = checked
        }
        s.switchPageBangs.setOnCheckedChangeListener { _, checked ->
            app.services.bangsEnabled = checked
        }

        s.rowSettingsTheme.setOnClickListener {
            val modes = AppThemeMode.entries
            val labels = modes.map { it.label }.toTypedArray()
            val idx = modes.indexOf(app.prefs.themeMode).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Theme")
                .setSingleChoiceItems(labels, idx) { dlg, which ->
                    app.prefs.themeMode = modes[which]
                    s.tvSettingsThemeValue.text = modes[which].label
                    dlg.dismiss()
                    app.prefs.applyThemeMode()
                }
                .show()
        }

        s.switchPageDynamicColors.isChecked = app.prefs.dynamicColorsEnabled
        s.switchPageDynamicColors.setOnCheckedChangeListener { _, checked ->
            if (app.prefs.dynamicColorsEnabled != checked) {
                app.prefs.dynamicColorsEnabled = checked
                recreate()
            }
        }

        s.switchPageJavaScript.setOnCheckedChangeListener { _, checked ->
            app.prefs.javascriptEnabled = checked
        }
        s.rowSettingsSearchWidget.setOnClickListener {
            val pinned = HeliumSearchWidgetProvider.requestPinWidget(this)
            if (!pinned) {
                Toast.makeText(
                    this,
                    "Add \"Helium Search\" from your home screen widgets menu",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        s.tvSettingsDownloadLocation.text = app.prefs.downloadFolderLabel
        s.tvSettingsUpdateStatus.text = "Juanoto2012/helium-android • Current v${BuildConfig.VERSION_NAME}"
        onDownloadFolderSelected = { label ->
            s.tvSettingsDownloadLocation.text = label
        }

        s.rowSettingsDownloadLocation.setOnClickListener {
            val options = arrayOf("Choose custom folder", "Reset to Downloads (Default)")
            MaterialAlertDialogBuilder(this)
                .setTitle("Download location")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> folderPickerLauncher.launch(null)
                        1 -> {
                            app.prefs.downloadTreeUri = null
                            app.prefs.downloadFolderLabel = "Downloads (Default)"
                            s.tvSettingsDownloadLocation.text = app.prefs.downloadFolderLabel
                            Toast.makeText(this, "Reset to default Downloads folder", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
        }

        s.rowSettingsSitePermissions.setOnClickListener {
            openPage(PAGE_SITE_PERMISSIONS)
        }

        s.switchPageSiteNotifications.isChecked = app.prefs.siteNotificationsEnabled
        s.switchPageSiteNotifications.setOnCheckedChangeListener { _, checked ->
            app.prefs.siteNotificationsEnabled = checked
            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !HeliumNotificationHelper.hasNotificationPermission(this)
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        s.switchPageDailyUpdates.isChecked = app.prefs.dailyUpdateChecksEnabled
        s.switchPageDailyUpdates.setOnCheckedChangeListener { _, checked ->
            app.prefs.dailyUpdateChecksEnabled = checked
            HeliumUpdateJobService.scheduleDailyCheck(this, checked)
            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !HeliumNotificationHelper.hasNotificationPermission(this)
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            Toast.makeText(
                this,
                if (checked) "Daily update notifications enabled" else "Daily update checks paused",
                Toast.LENGTH_SHORT
            ).show()
        }

        s.rowSettingsGitHub.setOnClickListener {
            returnUrlAndClose(GitHubUpdateChecker.GITHUB_PROFILE_URL)
        }

        s.rowSettingsCheckUpdates.setOnClickListener {
            HeliumPanels.showUpdateCheckDialog(
                activity = this,
                onOpenUrl = { url -> returnUrlAndClose(url) },
                onDownloadApk = { apkUrl ->
                    app.downloadManager.enqueue(
                        url = apkUrl,
                        mimeType = com.example.downloads.HeliumDownloadManager.APK_MIME_TYPE,
                        suggestedFileName = "helium-update.apk",
                        autoInstallIfApk = true
                    )
                    Toast.makeText(this, "Downloading update… installer will open automatically", Toast.LENGTH_SHORT).show()
                    openPage(PAGE_DOWNLOADS)
                },
                onStatusChanged = { statusText ->
                    s.tvSettingsUpdateStatus.text = statusText
                }
            )
        }

        s.rowSettingsWizard.setOnClickListener {
            startActivity(Intent(this, SetupWizardActivity::class.java))
        }
    }

    private fun renderHistoryPage() {
        binding.tvPageTitle.text = "History"
        binding.pageSearchContainer.visibility = View.VISIBLE
        binding.etPageSearch.hint = "Search history"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "Clear data"

        var allEntries = app.database.getHistory()
        lateinit var adapter: HeliumPanelAdapter

        fun filterRows(query: String): List<PanelRowItem> {
            val q = query.trim().lowercase()
            return allEntries
                .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
                .map {
                    val time = DateFormat.format("MMM dd, HH:mm", Date(it.visitedAt))
                    PanelRowItem(
                        id = it.id.toString(),
                        title = it.title,
                        subtitle = "$time • ${it.url}",
                        secondaryIconRes = R.drawable.ic_close,
                        secondaryContentDesc = "Remove history item"
                    )
                }
        }

        adapter = HeliumPanelAdapter(
            items = filterRows("").toMutableList(),
            onClick = { row ->
                val url = allEntries.firstOrNull { it.id.toString() == row.id }?.url ?: return@HeliumPanelAdapter
                returnUrlAndClose(url)
            },
            onSecondaryClick = { row ->
                app.database.deleteHistoryItem(row.id.toLong())
                allEntries = app.database.getHistory()
                adapter.replaceItems(filterRows(binding.etPageSearch.text.toString()))
                binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )

        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "Your browsing history will appear here."
        binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE

        binding.btnPageSearchClear.setOnClickListener {
            binding.etPageSearch.setText("")
        }
        binding.etPageSearch.addTextChangedListener(simpleWatcher { q ->
            binding.btnPageSearchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            adapter.replaceItems(filterRows(q))
            binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        })

        binding.btnPageHeaderAction.setOnClickListener {
            HeliumSettingsDialogs.showDeleteBrowsingDataDialog(this, app) {
                allEntries = app.database.getHistory()
                adapter.replaceItems(filterRows(binding.etPageSearch.text.toString()))
                binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        }
    }

    private fun renderDownloadsPage() {
        binding.tvPageTitle.text = "Downloads"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "Options"

        val adapter = DownloadsAdapter(
            onItemClick = { entry ->
                when (entry.status) {
                    DownloadEntry.STATUS_COMPLETED -> {
                        app.downloadManager.openEntry(this, entry)
                    }
                    DownloadEntry.STATUS_DOWNLOADING -> {
                        Toast.makeText(this, "Download in progress…", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        app.downloadManager.retry(entry, autoInstallIfApk = entry.fileName.endsWith(".apk", ignoreCase = true))
                        Toast.makeText(this, "Retrying ${entry.fileName}…", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onActionClick = { entry ->
                when (entry.status) {
                    DownloadEntry.STATUS_DOWNLOADING -> {
                        app.downloadManager.cancel(entry.id)
                    }
                    DownloadEntry.STATUS_FAILED, DownloadEntry.STATUS_CANCELLED -> {
                        app.downloadManager.retry(entry, autoInstallIfApk = entry.fileName.endsWith(".apk", ignoreCase = true))
                    }
                    else -> {
                        app.downloadManager.openEntry(this, entry)
                    }
                }
            },
            onDeleteClick = { entry ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("Delete download?")
                    .setMessage("Remove '${entry.fileName}' from the list and delete the file from your folder?")
                    .setPositiveButton("Delete") { _, _ ->
                        app.downloadManager.delete(entry.id, deleteFile = true) { fileDeleted ->
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                val msg = if (fileDeleted) {
                                    "Deleted ${entry.fileName} from device"
                                } else {
                                    "Removed ${entry.fileName} from downloads"
                                }
                                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        )

        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "Files you download appear here.\nFolder: ${app.prefs.downloadFolderLabel}"

        app.downloadManager.refresh()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.downloadManager.downloads.collect { list ->
                    adapter.submitList(list)
                    binding.tvPageEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }

        binding.btnPageHeaderAction.setOnClickListener {
            val options = arrayOf(
                "Choose folder (${app.prefs.downloadFolderLabel})",
                "Reset folder to Downloads (Default)",
                "Open system Downloads",
                "Clear list & delete all files",
                "Clear download list only"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Downloads")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            onDownloadFolderSelected = { label ->
                                binding.tvPageEmpty.text = "Files you download appear here.\nFolder: $label"
                            }
                            folderPickerLauncher.launch(null)
                        }
                        1 -> {
                            app.prefs.downloadTreeUri = null
                            app.prefs.downloadFolderLabel = "Downloads (Default)"
                            binding.tvPageEmpty.text = "Files you download appear here.\nFolder: ${app.prefs.downloadFolderLabel}"
                            Toast.makeText(this, "Reset to default Downloads folder", Toast.LENGTH_SHORT).show()
                        }
                        2 -> {
                            runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                                .onFailure { Toast.makeText(this, "Downloads app unavailable", Toast.LENGTH_SHORT).show() }
                        }
                        3 -> {
                            MaterialAlertDialogBuilder(this)
                                .setTitle("Delete all downloads?")
                                .setMessage("This deletes all downloaded files from your folder and clears the list.")
                                .setPositiveButton("Delete all") { _, _ ->
                                    app.downloadManager.clearAll(deleteFiles = true) { count ->
                                        runOnUiThread {
                                            if (isFinishing || isDestroyed) return@runOnUiThread
                                            Toast.makeText(this, "Deleted $count files from device", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                        4 -> {
                            app.downloadManager.clearAll(deleteFiles = false)
                        }
                    }
                }
                .show()
        }
    }

    private fun renderBookmarksPage() {
        binding.tvPageTitle.text = "Bookmarks"
        binding.pageSearchContainer.visibility = View.VISIBLE
        binding.etPageSearch.hint = "Search bookmarks"

        var allEntries = app.database.getBookmarks()
        lateinit var adapter: HeliumPanelAdapter

        fun filterRows(query: String): List<PanelRowItem> {
            val q = query.trim().lowercase()
            return allEntries
                .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
                .map {
                    PanelRowItem(
                        id = it.id.toString(),
                        title = it.title,
                        subtitle = it.url,
                        secondaryIconRes = R.drawable.ic_delete,
                        secondaryContentDesc = "Delete bookmark"
                    )
                }
        }

        adapter = HeliumPanelAdapter(
            items = filterRows("").toMutableList(),
            onClick = { row ->
                val url = allEntries.firstOrNull { it.id.toString() == row.id }?.url ?: return@HeliumPanelAdapter
                returnUrlAndClose(url)
            },
            onSecondaryClick = { row ->
                app.database.deleteBookmark(row.id.toLong())
                allEntries = app.database.getBookmarks()
                adapter.replaceItems(filterRows(binding.etPageSearch.text.toString()))
                binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )
        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "No bookmarks saved yet."
        binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE

        binding.btnPageSearchClear.setOnClickListener {
            binding.etPageSearch.setText("")
        }
        binding.etPageSearch.addTextChangedListener(simpleWatcher { q ->
            binding.btnPageSearchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            adapter.replaceItems(filterRows(q))
            binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        })
    }

    private fun renderSiteCookiesPage() {
        binding.tvPageTitle.text = "Site cookies & storage"
        binding.pageSearchContainer.visibility = View.VISIBLE
        binding.etPageSearch.hint = "Search domain or cookie name"
        binding.tvPageSummary.visibility = View.VISIBLE
        binding.tvPageSummary.text = "Scanning all stored cookies…"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "Options"

        var allSites = emptyList<com.example.data.SiteCookieInfo>()
        lateinit var adapter: HeliumPanelAdapter

        fun updateSummary() {
            val totalCookies = allSites.sumOf { it.cookies.size }
            binding.tvPageSummary.text = if (allSites.isEmpty()) {
                "No active cookies stored"
            } else {
                val siteLabel = if (allSites.size == 1) "1 site" else "${allSites.size} sites"
                val cookieLabel = if (totalCookies == 1) "1 cookie" else "$totalCookies cookies"
                "$siteLabel • $cookieLabel active"
            }
        }

        fun filterRows(query: String): List<PanelRowItem> {
            val q = query.trim().lowercase()
            return allSites
                .filter { site ->
                    site.cookies.isNotEmpty() && (
                        q.isEmpty() ||
                            site.host.contains(q) ||
                            site.cookies.any { c ->
                                c.name.lowercase().contains(q) || c.hostKey.lowercase().contains(q)
                            }
                        )
                }
                .map { site ->
                    val count = site.cookies.size
                    val preview = when (count) {
                        1 -> "1 cookie • ${site.cookies.first().name}"
                        else -> "$count cookies • ${site.cookies.take(3).joinToString(", ") { it.name }}"
                    }
                    PanelRowItem(
                        id = site.host,
                        title = site.host,
                        subtitle = preview,
                        secondaryIconRes = R.drawable.ic_delete,
                        secondaryContentDesc = "Delete cookies for ${site.host}"
                    )
                }
        }

        fun refreshSiteList() {
            binding.tvPageSummary.text = "Scanning all stored cookies…"
            lifecycleScope.launch {
                val scanned = withContext(Dispatchers.IO) {
                    SiteDataManager.getAllSitesWithCookies(this@HeliumPageActivity, app.database)
                }
                if (isFinishing || isDestroyed) return@launch
                allSites = scanned
                updateSummary()
                adapter.replaceItems(filterRows(binding.etPageSearch.text.toString()))
                binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        }

        fun showSiteCookieInspector(host: String) {
            lifecycleScope.launch {
                val cookies = withContext(Dispatchers.IO) {
                    SiteDataManager.getCookiesForHost(host, this@HeliumPageActivity)
                }
                if (isFinishing || isDestroyed) return@launch
                if (cookies.isEmpty()) {
                    MaterialAlertDialogBuilder(this@HeliumPageActivity)
                        .setTitle(host)
                        .setMessage("No active cookies found for $host.\nYou can still clear local storage and cache data for this site.")
                        .setPositiveButton("Clear site storage") { _, _ ->
                            lifecycleScope.launch {
                                withContext(Dispatchers.IO) {
                                    SiteDataManager.clearSiteCookiesAndStorageVerified(host, this@HeliumPageActivity)
                                }
                                if (isFinishing || isDestroyed) return@launch
                                refreshSiteList()
                                Toast.makeText(this@HeliumPageActivity, "Cleared site storage for $host", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Close", null)
                        .show()
                    return@launch
                }

                val labels = cookies.map { c ->
                    val shortVal = when {
                        c.value.isBlank() -> "(protected / encrypted)"
                        c.value.length > 40 -> c.value.take(40) + "…"
                        else -> c.value
                    }
                    val flags = buildList {
                        if (c.isSecure) add("Secure")
                        if (c.isHttpOnly) add("HttpOnly")
                        if (c.path != "/") add(c.path)
                    }.joinToString(" • ")
                    val suffix = if (flags.isNotEmpty()) " [$flags]" else ""
                    "${c.name}$suffix\n= $shortVal"
                }.toTypedArray()

                MaterialAlertDialogBuilder(this@HeliumPageActivity)
                    .setTitle("$host (${cookies.size} cookies)")
                    .setItems(labels) { _, which ->
                        val picked = cookies[which]
                        val displayHost = picked.hostKey.ifBlank { host }
                        val flagSummary = buildList {
                            add(if (picked.isSecure) "Secure (HTTPS)" else "Standard")
                            if (picked.isHttpOnly) add("HttpOnly")
                        }.joinToString(" • ")
                        MaterialAlertDialogBuilder(this@HeliumPageActivity)
                            .setTitle(picked.name)
                            .setMessage(
                                "Domain: $displayHost\nPath: ${picked.path}\nFlags: $flagSummary\n\nValue:\n${
                                    picked.value.ifBlank { "(encrypted or HttpOnly cookie)" }
                                }"
                            )
                            .setPositiveButton("Delete cookie") { _, _ ->
                                lifecycleScope.launch {
                                    withContext(Dispatchers.IO) {
                                        SiteDataManager.deleteSingleCookie(
                                            rawHost = host,
                                            cookieName = picked.name,
                                            rawHostKey = picked.hostKey,
                                            path = picked.path,
                                            isSecure = picked.isSecure,
                                            isHttpOnly = picked.isHttpOnly
                                        )
                                        try { Thread.sleep(60L) } catch (_: InterruptedException) {}
                                    }
                                    if (isFinishing || isDestroyed) return@launch
                                    refreshSiteList()
                                    Toast.makeText(this@HeliumPageActivity, "Deleted '${picked.name}'", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("Back") { _, _ ->
                                showSiteCookieInspector(host)
                            }
                            .show()
                    }
                    .setPositiveButton("Delete all for site") { _, _ ->
                        lifecycleScope.launch {
                            binding.tvPageSummary.text = "Clearing cookies for $host…"
                            val (cleared, remaining) = withContext(Dispatchers.IO) {
                                SiteDataManager.clearSiteCookiesAndStorageVerified(host, this@HeliumPageActivity)
                            }
                            if (isFinishing || isDestroyed) return@launch
                            refreshSiteList()
                            val msg = if (remaining == 0) {
                                "Deleted all $cleared cookies for $host"
                            } else {
                                "Cleared $cleared cookies ($remaining protected/active)"
                            }
                            Toast.makeText(this@HeliumPageActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }

        adapter = HeliumPanelAdapter(
            items = mutableListOf(),
            onClick = { row -> showSiteCookieInspector(row.id) },
            onSecondaryClick = { row ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("Clear ${row.id}?")
                    .setMessage("Remove all cookies and site storage for ${row.id}?")
                    .setPositiveButton("Delete") { _, _ ->
                        lifecycleScope.launch {
                            binding.tvPageSummary.text = "Clearing cookies for ${row.id}…"
                            val (cleared, remaining) = withContext(Dispatchers.IO) {
                                SiteDataManager.clearSiteCookiesAndStorageVerified(row.id, this@HeliumPageActivity)
                            }
                            if (isFinishing || isDestroyed) return@launch
                            refreshSiteList()
                            val msg = if (remaining == 0) {
                                "Deleted all $cleared cookies for ${row.id}"
                            } else {
                                "Cleared $cleared cookies ($remaining protected/active)"
                            }
                            Toast.makeText(this@HeliumPageActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        )

        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "No cookies stored on this device."
        refreshSiteList()

        binding.btnPageSearchClear.setOnClickListener {
            binding.etPageSearch.setText("")
        }
        binding.etPageSearch.addTextChangedListener(simpleWatcher { q ->
            binding.btnPageSearchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            adapter.replaceItems(filterRows(q))
            binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        })

        binding.btnPageHeaderAction.setOnClickListener {
            val actions = arrayOf("Delete ALL cookies & site data", "Clear specific domain…", "Rescan stored cookies")
            MaterialAlertDialogBuilder(this)
                .setTitle("Cookies & site storage")
                .setItems(actions) { _, which ->
                    when (which) {
                        0 -> {
                            MaterialAlertDialogBuilder(this)
                                .setTitle("Delete all cookies?")
                                .setMessage("This completely removes every stored cookie, session, and site storage across all websites.")
                                .setPositiveButton("Delete all") { _, _ ->
                                    binding.tvPageSummary.text = "Deleting all cookies…"
                                    SiteDataManager.clearAllCookiesAsync(this) {
                                        runOnUiThread {
                                            if (isFinishing || isDestroyed) return@runOnUiThread
                                            refreshSiteList()
                                            Toast.makeText(
                                                this@HeliumPageActivity,
                                                "All cookies and site storage deleted",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                        1 -> {
                            val container = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                val p = (20 * resources.displayMetrics.density).toInt()
                                setPadding(p, p / 2, p, 0)
                            }
                            val input = EditText(this).apply {
                                hint = "e.g. youtube.com or google.com"
                                setTextColor(MaterialColors.getColor(this@HeliumPageActivity, com.google.android.material.R.attr.colorOnSurface, getColor(R.color.helium_text_primary)))
                                setHintTextColor(MaterialColors.getColor(this@HeliumPageActivity, com.google.android.material.R.attr.colorOnSurfaceVariant, getColor(R.color.helium_text_secondary)))
                            }
                            container.addView(input)
                            MaterialAlertDialogBuilder(this)
                                .setTitle("Clear cookies for domain")
                                .setView(container)
                                .setPositiveButton("Clear") { _, _ ->
                                    val host = input.text.toString().trim()
                                    if (host.isNotEmpty()) {
                                        lifecycleScope.launch {
                                            val (cleared, remaining) = withContext(Dispatchers.IO) {
                                                SiteDataManager.clearSiteCookiesAndStorageVerified(host, this@HeliumPageActivity)
                                            }
                                            if (isFinishing || isDestroyed) return@launch
                                            refreshSiteList()
                                            val msg = if (remaining == 0) {
                                                "Deleted all $cleared cookies for $host"
                                            } else {
                                                "Cleared $cleared cookies ($remaining protected/active)"
                                            }
                                            Toast.makeText(this@HeliumPageActivity, msg, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                        2 -> refreshSiteList()
                    }
                }
                .show()
        }
    }

    private fun renderSitePermissionsPage() {
        binding.tvPageTitle.text = "Site permissions"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "Reset all"

        lateinit var adapter: HeliumPanelAdapter
        fun loadRows(): List<PanelRowItem> = app.sitePermissions.getAllRecords().map { rec ->
            PanelRowItem(
                id = "${rec.origin}|${rec.type.id}",
                title = rec.origin,
                subtitle = "${rec.type.label} • ${rec.decision.label}",
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Reset ${rec.type.label} for ${rec.origin}"
            )
        }

        fun refreshList() {
            adapter.replaceItems(loadRows())
            binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        }

        adapter = HeliumPanelAdapter(
            items = loadRows().toMutableList(),
            onClick = { row ->
                val parts = row.id.split('|')
                if (parts.size != 2) return@HeliumPanelAdapter
                val origin = parts[0]
                val type = com.example.data.SitePermissionType.fromId(parts[1]) ?: return@HeliumPanelAdapter
                val decisions = arrayOf(PermissionDecision.ALLOW, PermissionDecision.DENY, PermissionDecision.ASK)
                val labels = arrayOf("Allow", "Block", "Ask (Reset)")
                val current = app.sitePermissions.getDecision(origin, type)
                val idx = decisions.indexOf(current).coerceAtLeast(0)
                MaterialAlertDialogBuilder(this)
                    .setTitle("$origin • ${type.label}")
                    .setSingleChoiceItems(labels, idx) { dlg, which ->
                        app.sitePermissions.setDecision(origin, type, decisions[which])
                        refreshList()
                        dlg.dismiss()
                    }
                    .show()
            },
            onSecondaryClick = { row ->
                val parts = row.id.split('|')
                if (parts.size == 2) {
                    val type = com.example.data.SitePermissionType.fromId(parts[1])
                    if (type != null) {
                        app.sitePermissions.setDecision(parts[0], type, PermissionDecision.ASK)
                    }
                }
                refreshList()
            }
        )

        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "No site permissions granted or blocked yet.\nPermissions appear here when websites request camera, mic, location, notifications, or DRM."
        binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE

        binding.btnPageHeaderAction.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset all site permissions?")
                .setMessage("Websites will ask again before accessing camera, microphone, location, notifications, or DRM.")
                .setPositiveButton("Reset") { _, _ ->
                    app.sitePermissions.clearAll()
                    refreshList()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun renderUserscriptsPage() {
        binding.tvPageTitle.text = "Userscripts"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "+ Add"

        lateinit var adapter: HeliumPanelAdapter
        fun loadRows(): List<PanelRowItem> = app.database.getUserscripts().map {
            val desc = it.description.takeIf { d -> d.isNotBlank() }?.let { d -> " • $d" }.orEmpty()
            PanelRowItem(
                id = it.id.toString(),
                title = "${it.name} (v${it.version})",
                subtitle = "Match: ${it.matchPattern.replace("\n", ", ")}$desc",
                hasSwitch = true,
                isChecked = it.enabled,
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Delete userscript"
            )
        }

        fun refreshScripts() {
            adapter.replaceItems(loadRows())
            binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        }

        onUserscriptImported = { refreshScripts() }

        adapter = HeliumPanelAdapter(
            items = loadRows().toMutableList(),
            onClick = { row ->
                val script = app.database.getUserscripts().firstOrNull { it.id.toString() == row.id }
                    ?: return@HeliumPanelAdapter
                val info = buildString {
                    appendLine("Version: ${script.version}")
                    appendLine("Run at: ${script.runAt}")
                    appendLine("Match: ${script.matchPattern.replace("\n", ", ")}")
                    if (script.sourceUrl.isNotBlank()) appendLine("Source: ${script.sourceUrl}")
                    if (script.description.isNotBlank()) {
                        appendLine()
                        append(script.description)
                    }
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle(script.name)
                    .setMessage(info)
                    .setPositiveButton("Close", null)
                    .show()
            },
            onToggle = { row, checked -> app.database.setUserscriptEnabled(row.id.toLong(), checked) },
            onSecondaryClick = { row ->
                app.database.deleteUserscript(row.id.toLong())
                adapter.removeById(row.id)
                binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )
        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter
        binding.tvPageEmpty.text = "No userscripts added.\nInstall Greasemonkey / GreasyFork .user.js scripts with + Add."
        binding.tvPageEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE

        binding.btnPageHeaderAction.setOnClickListener {
            val options = arrayOf(
                "Browse GreasyFork",
                "Install from URL (.user.js)",
                "Import local .js / .user.js file",
                "Write manual userscript"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Add Userscript")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> returnUrlAndClose("https://greasyfork.org")
                        1 -> showInstallScriptFromUrlDialog { refreshScripts() }
                        2 -> scriptFileLauncher.launch(arrayOf("text/javascript", "application/javascript", "text/plain", "*/*"))
                        3 -> showManualUserscriptDialog { refreshScripts() }
                    }
                }
                .show()
        }
    }

    private fun showInstallScriptFromUrlDialog(onInstalled: () -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val etUrl = EditText(this).apply {
            hint = "https://greasyfork.org/scripts/.../script.user.js"
            setTextColor(MaterialColors.getColor(this@HeliumPageActivity, com.google.android.material.R.attr.colorOnSurface, getColor(R.color.helium_text_primary)))
            setHintTextColor(MaterialColors.getColor(this@HeliumPageActivity, com.google.android.material.R.attr.colorOnSurfaceVariant, getColor(R.color.helium_text_secondary)))
        }
        container.addView(etUrl)
        MaterialAlertDialogBuilder(this)
            .setTitle("Install from URL")
            .setView(container)
            .setPositiveButton("Install") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotEmpty()) {
                    lifecycleScope.launch {
                        Toast.makeText(this@HeliumPageActivity, "Downloading userscript…", Toast.LENGTH_SHORT).show()
                        val res = UserscriptManager.downloadUserscript(url)
                        res.onSuccess { parsed ->
                            app.database.addUserscript(
                                name = parsed.name,
                                matchPattern = parsed.matchPatterns.joinToString("\n"),
                                code = parsed.code,
                                version = parsed.version,
                                description = parsed.description,
                                runAt = parsed.runAt,
                                sourceUrl = parsed.sourceUrl
                            )
                            onInstalled()
                            Toast.makeText(
                                this@HeliumPageActivity,
                                "Installed '${parsed.name}' v${parsed.version}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                this@HeliumPageActivity,
                                "Failed to install: ${err.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualUserscriptDialog(onSaved: () -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val tp = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, getColor(R.color.helium_text_primary))
        val ts = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, getColor(R.color.helium_text_secondary))
        val etName = EditText(this).apply {
            hint = "Script name (optional if ==UserScript== header present)"
            setTextColor(tp)
            setHintTextColor(ts)
        }
        val etPattern = EditText(this).apply {
            hint = "Match pattern (* or domain)"
            setText("*")
            setTextColor(tp)
            setHintTextColor(ts)
        }
        val etCode = EditText(this).apply {
            hint = "JavaScript code (supports // ==UserScript== & GM_*)"
            minLines = 4
            setTextColor(tp)
            setHintTextColor(ts)
        }
        container.addView(etName)
        container.addView(etPattern)
        container.addView(etCode)
        MaterialAlertDialogBuilder(this)
            .setTitle("New Userscript (.js)")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val code = etCode.text.toString().trim()
                if (code.isNotEmpty()) {
                    val parsed = UserscriptManager.parseMetadata(code)
                    val finalName = etName.text.toString().trim().ifBlank { parsed.name }
                    val userPattern = etPattern.text.toString().trim()
                    val finalPattern = if (code.contains("==UserScript==", ignoreCase = true) && userPattern == "*") {
                        parsed.matchPatterns.joinToString("\n")
                    } else {
                        userPattern.ifBlank { parsed.matchPatterns.joinToString("\n") }
                    }
                    app.database.addUserscript(
                        name = finalName,
                        matchPattern = finalPattern,
                        code = code,
                        version = parsed.version,
                        description = parsed.description,
                        runAt = parsed.runAt,
                        sourceUrl = ""
                    )
                    onSaved()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderFilterListsPage() {
        binding.tvPageTitle.text = "Filter Lists"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "Update all"

        fun buildRows(): List<PanelRowItem> = FilterListCatalog.ALL_SOURCES.map { src ->
            val count = app.blockEngine.getListRuleCount(src.id)
            val updated = app.blockEngine.getListLastUpdated(src.id)
            val sub = if (updated > 0) {
                val date = DateFormat.format("MMM dd HH:mm", Date(updated))
                "$count rules • Updated $date"
            } else {
                src.description
            }
            PanelRowItem(
                id = src.id,
                title = "${src.name} (${src.category})",
                subtitle = sub,
                hasSwitch = true,
                isChecked = app.blockEngine.isListEnabled(src.id)
            )
        }

        val adapter = HeliumPanelAdapter(
            items = buildRows().toMutableList(),
            onClick = {},
            onToggle = { row, checked ->
                app.blockEngine.setListEnabled(row.id, checked)
                lifecycleScope.launch { app.blockEngine.reloadAllRules() }
            }
        )
        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter

        binding.btnPageHeaderAction.setOnClickListener {
            binding.btnPageHeaderAction.isEnabled = false
            binding.btnPageHeaderAction.text = "Updating…"
            lifecycleScope.launch {
                val res = app.blockEngine.updateEnabledLists { name, idx, total ->
                    binding.tvPageTitle.text = "Updating $idx/$total: $name"
                }
                binding.tvPageTitle.text = "Filter Lists"
                binding.btnPageHeaderAction.isEnabled = true
                binding.btnPageHeaderAction.text = "Update all"
                adapter.replaceItems(buildRows())
                Toast.makeText(
                    this@HeliumPageActivity,
                    "Updated ${res.succeeded} lists (${res.totalRulesLoaded} rules)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun renderBangsPage() {
        binding.tvPageTitle.text = "Local !Bangs"
        binding.btnPageHeaderAction.visibility = View.VISIBLE
        binding.btnPageHeaderAction.text = "+ Add"

        lateinit var adapter: HeliumPanelAdapter
        fun loadRows(): List<PanelRowItem> = app.services.getAllBangs().map { b ->
            PanelRowItem(
                id = b.trigger,
                title = "${b.trigger}  →  ${b.name}",
                subtitle = b.templateUrl,
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Delete bang"
            )
        }

        adapter = HeliumPanelAdapter(
            items = loadRows().toMutableList(),
            onClick = { row ->
                val b = app.services.getAllBangs().firstOrNull { it.trigger == row.id } ?: return@HeliumPanelAdapter
                showBangEditor(b.trigger, b.name, b.templateUrl) { adapter.replaceItems(loadRows()) }
            },
            onSecondaryClick = { row ->
                app.services.deleteBang(row.id)
                adapter.removeById(row.id)
            }
        )
        binding.rvPageList.layoutManager = LinearLayoutManager(this)
        binding.rvPageList.adapter = adapter

        binding.btnPageHeaderAction.setOnClickListener {
            showBangEditor("", "", "https://") { adapter.replaceItems(loadRows()) }
        }
    }

    private fun showBangEditor(trigger: String, name: String, url: String, onSaved: () -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val tp = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, getColor(R.color.helium_text_primary))
        val ts = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, getColor(R.color.helium_text_secondary))
        val etT = EditText(this).apply {
            hint = "!g, !yt, !dev"
            setText(trigger)
            setTextColor(tp)
            setHintTextColor(ts)
        }
        val etN = EditText(this).apply {
            hint = "Name"
            setText(name)
            setTextColor(tp)
            setHintTextColor(ts)
        }
        val etU = EditText(this).apply {
            hint = "Template URL (e.g. https://site.com/?q=)"
            setText(url)
            setTextColor(tp)
            setHintTextColor(ts)
        }
        container.addView(etT); container.addView(etN); container.addView(etU)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (trigger.isBlank()) "Add !Bang" else "Edit $trigger")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                app.services.upsertBang(etT.text.toString(), etN.text.toString(), etU.text.toString())
                onSaved()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun simpleWatcher(onChanged: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            onChanged(s?.toString().orEmpty())
        }
        override fun afterTextChanged(s: Editable?) {}
    }

    companion object {
        const val EXTRA_PAGE_TYPE = "extra_page_type"
        const val EXTRA_OPEN_URL = "extra_open_url"

        const val PAGE_SETTINGS = "settings"
        const val PAGE_HISTORY = "history"
        const val PAGE_DOWNLOADS = "downloads"
        const val PAGE_BOOKMARKS = "bookmarks"
        const val PAGE_SITE_COOKIES = "site_cookies"
        const val PAGE_SITE_PERMISSIONS = "site_permissions"
        const val PAGE_USERSCRIPTS = "userscripts"
        const val PAGE_FILTER_LISTS = "filter_lists"
        const val PAGE_BANGS = "bangs"
    }
}
