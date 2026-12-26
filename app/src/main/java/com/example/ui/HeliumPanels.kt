package com.example.ui

import android.app.DownloadManager
import android.content.Intent
import android.content.res.Configuration
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.BuildConfig
import com.example.HeliumApplication
import com.example.R
import com.example.adblock.LanGuard
import com.example.data.SiteDataManager
import com.example.databinding.DialogAboutBinding
import com.example.databinding.DialogHeliumBlockBinding
import com.example.databinding.DialogListPanelBinding
import com.example.services.GitHubUpdateChecker
import com.example.tabs.BrowserTab
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Date

object HeliumPanels {

    fun showHeliumBlockPopover(
        activity: AppCompatActivity,
        app: HeliumApplication,
        tab: BrowserTab,
        onToggleSite: (Boolean) -> Unit,
        onRotateFingerprint: () -> Unit = {},
        onOpenFilterLists: () -> Unit
    ) {
        val binding = DialogHeliumBlockBinding.inflate(LayoutInflater.from(activity))
        val host = LanGuard.extractHost(tab.url) ?: "helium://newtab"
        val isWebSite = tab.url.startsWith("http://") || tab.url.startsWith("https://")
        val siteEnabled = !isWebSite || !app.blockEngine.isSiteDisabled(host)

        binding.tvBlockDomain.text = if (isWebSite) host else "Helium Start Page"
        binding.switchSiteShield.isEnabled = isWebSite
        binding.switchSiteShield.isChecked = app.blockEngine.globalEnabled && siteEnabled

        binding.tvPageBlockedCount.text = tab.blockedCount.toString()
        binding.tvLifetimeBlockedCount.text = app.blockEngine.totalBlockedLifetime.get().toString()
        binding.tvBlockEngineStats.text =
            "Active rules: ${app.blockEngine.getRuleCountSummary()} • LAN Guard: ${if (app.blockEngine.lanProtectionEnabled) "ON" else "OFF"}"

        fun refreshFpStatus() {
            val active = app.prefs.fingerprintProtectionEnabled && siteEnabled
            val seedTag = Integer.toHexString(app.fingerprintShield.sessionSeed).take(6).uppercase()
            binding.tvFingerprintStatus.text = when {
                !app.prefs.fingerprintProtectionEnabled -> "Disabled in Settings"
                !siteEnabled -> "Paused on this site"
                tab.isIncognito -> "Randomized (ephemeral incognito seed)"
                else -> "Randomized per site • Seed #$seedTag"
            }
            binding.btnRotateFingerprint.isEnabled = app.prefs.fingerprintProtectionEnabled
            binding.tvFingerprintStatus.alpha = if (active) 1f else 0.65f
        }
        refreshFpStatus()

        binding.tvBlockedLog.text = if (tab.blockedDetails.isEmpty()) {
            "No trackers or LAN intrusion attempts blocked on this page."
        } else {
            tab.blockedDetails.takeLast(25).reversed().joinToString("\n")
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .create()

        binding.switchSiteShield.setOnCheckedChangeListener { _, checked ->
            if (isWebSite) {
                app.blockEngine.setSiteShieldEnabled(host, checked)
                onToggleSite(checked)
                refreshFpStatus()
            }
        }
        binding.btnRotateFingerprint.setOnClickListener {
            onRotateFingerprint()
            refreshFpStatus()
            Toast.makeText(activity, "Fingerprint seed rotated", Toast.LENGTH_SHORT).show()
        }
        binding.btnBlockManageLists.setOnClickListener {
            dialog.dismiss()
            onOpenFilterLists()
        }
        binding.btnBlockClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    fun showSecurityInfoDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        tab: BrowserTab,
        onOpenSettings: () -> Unit
    ) {
        val isHttps = tab.url.startsWith("https://", ignoreCase = true)
        val isInternal = tab.isHomePage || tab.url.startsWith("helium:")
        val host = if (isInternal) null else SiteDataManager.normalizeHostFromUrl(tab.url)
        val cookies = if (host != null) SiteDataManager.getCookieNamesForHost(host, activity) else emptyList()

        val status = when {
            isInternal -> "Local Internal Page (No network)"
            isHttps -> "Connection is encrypted (HTTPS)"
            else -> "Connection is NOT encrypted (HTTP)"
        }
        val msg = buildString {
            appendLine(status)
            appendLine()
            appendLine("URL: ${tab.url}")
            appendLine("Blocked on page: ${tab.blockedCount}")
            appendLine("LAN Intrusion Guard: ${if (app.blockEngine.lanProtectionEnabled) "Active" else "Off"}")
            if (host != null) {
                appendLine("Cookies for $host: ${cookies.size}")
            }
            append("Mode: ${if (tab.isIncognito) "Incognito (Ephemeral)" else "Standard"}")
        }
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Page Security & Privacy")
            .setMessage(msg)
            .setPositiveButton("OK", null)

        if (host != null) {
            builder.setNegativeButton("Delete Cookies ($host)") { _, _ ->
                Thread {
                    val (cleared, remaining) = SiteDataManager.clearSiteCookiesAndStorageVerified(host, activity)
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        app.tabManager.activeWebView?.reload()
                        val msg = if (remaining == 0) {
                            "Deleted all $cleared cookies and site storage for $host"
                        } else {
                            "Cleared $cleared cookies for $host ($remaining active/protected)"
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }
            builder.setNeutralButton("Manage Cookies") { _, _ ->
                activity.startActivity(
                    Intent(activity, HeliumPageActivity::class.java)
                        .putExtra(HeliumPageActivity.EXTRA_PAGE_TYPE, HeliumPageActivity.PAGE_SITE_COOKIES)
                )
            }
        } else {
            builder.setNeutralButton("Settings") { _, _ -> onOpenSettings() }
        }
        builder.show()
    }

    fun showTabGroupsDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onSelectTab: (String) -> Unit,
        onCloseTab: (String) -> Unit,
        onNewTab: (Boolean, String) -> Unit
    ) {
        val binding = com.example.databinding.DialogTabSwitcherBinding.inflate(LayoutInflater.from(activity))
        val dialog = android.app.Dialog(activity, R.style.Theme_Helium)
        dialog.setContentView(binding.root)
        val isNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        dialog.window?.apply {
            setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            androidx.core.view.WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !isNight
                isAppearanceLightNavigationBars = !isNight
            }
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.tabSwitcherRoot) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        lateinit var adapter: TabSwitcherAdapter

        fun updateCount() {
            binding.tvSwitcherTabCount.text = app.tabManager.getTabCount().toString()
        }

        adapter = TabSwitcherAdapter(
            app = app,
            tabs = app.tabManager.getTabs().toMutableList(),
            onTabClick = { tab ->
                dialog.dismiss()
                onSelectTab(tab.id)
            },
            onTabClose = { tab ->
                onCloseTab(tab.id)
                adapter.refresh(app.tabManager.getTabs())
                updateCount()
            },
            onTabLongClick = { tab ->
                promptGroupAssignment(activity, app, tab)
                adapter.refresh(app.tabManager.getTabs())
            }
        )

        binding.rvTabGrid.layoutManager = androidx.recyclerview.widget.GridLayoutManager(activity, 2)
        (binding.rvTabGrid.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvTabGrid.adapter = adapter
        updateCount()

        binding.btnSwitcherNewTab.setOnClickListener {
            dialog.dismiss()
            onNewTab(false, "Main")
        }
        binding.btnSwitcherNewIncognito.setOnClickListener {
            dialog.dismiss()
            onNewTab(true, "Incognito")
        }
        binding.btnSwitcherCountDone.setOnClickListener {
            dialog.dismiss()
        }
        binding.btnSwitcherMore.setOnClickListener {
            val options = arrayOf("New tab", "New Incognito tab", "Assign group to active tab", "Close all tabs")
            MaterialAlertDialogBuilder(activity)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            dialog.dismiss()
                            onNewTab(false, "Main")
                        }
                        1 -> {
                            dialog.dismiss()
                            onNewTab(true, "Incognito")
                        }
                        2 -> {
                            app.tabManager.getActiveTab()?.let { active ->
                                promptGroupAssignment(activity, app, active)
                            }
                        }
                        3 -> {
                            val allIds = app.tabManager.getTabs().map { it.id }
                            allIds.forEach { onCloseTab(it) }
                            adapter.refresh(app.tabManager.getTabs())
                            updateCount()
                        }
                    }
                }
                .show()
        }

        dialog.setOnShowListener {
            binding.tabSwitcherRoot.alpha = 0f
            binding.tabSwitcherRoot.scaleX = 0.95f
            binding.tabSwitcherRoot.scaleY = 0.95f
            binding.tabSwitcherRoot.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(190L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
        dialog.show()
    }

    private fun promptGroupAssignment(
        activity: AppCompatActivity,
        app: HeliumApplication,
        tab: BrowserTab
    ) {
        val input = EditText(activity).apply {
            setText(tab.groupName)
            hint = "Group name (e.g. Main, Work, Research)"
            setTextColor(activity.getColor(R.color.helium_text_primary))
            setHintTextColor(activity.getColor(R.color.helium_text_secondary))
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Assign Tab Group")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                app.tabManager.assignGroup(tab.id, input.text.toString().trim())
                Toast.makeText(activity, "Tab moved to group '${tab.groupName}'", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showHistoryDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onOpenUrl: (String) -> Unit
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "History"
        binding.btnPanelAction.visibility = View.VISIBLE
        binding.btnPanelAction.text = "Clear"

        val entries = app.database.getHistory()
        val rows = entries.map {
            val time = DateFormat.format("MMM dd, HH:mm", Date(it.visitedAt))
            PanelRowItem(
                id = it.id.toString(),
                title = it.title,
                subtitle = "$time • ${it.url}",
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Delete history entry"
            )
        }.toMutableList()

        binding.tvPanelEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.tvPanelEmpty.text = "No browsing history recorded yet."

        lateinit var dialog: androidx.appcompat.app.AlertDialog
        lateinit var adapter: HeliumPanelAdapter
        adapter = HeliumPanelAdapter(
            items = rows,
            onClick = { row ->
                val url = entries.firstOrNull { it.id.toString() == row.id }?.url ?: return@HeliumPanelAdapter
                dialog.dismiss()
                onOpenUrl(url)
            },
            onSecondaryClick = { row ->
                app.database.deleteHistoryItem(row.id.toLong())
                adapter.removeById(row.id)
                binding.tvPanelEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )

        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Close", null)
            .create()

        binding.btnPanelAction.setOnClickListener {
            app.database.clearHistory()
            adapter.replaceItems(emptyList())
            binding.tvPanelEmpty.visibility = View.VISIBLE
        }
        dialog.show()
    }

    fun showBookmarksDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "Bookmarks"

        val entries = app.database.getBookmarks()
        val rows = entries.map {
            PanelRowItem(
                id = it.id.toString(),
                title = it.title,
                subtitle = it.url,
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Delete bookmark"
            )
        }.toMutableList()

        binding.tvPanelEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.tvPanelEmpty.text = "No bookmarks saved yet. Tap the ★ icon to bookmark a page."

        lateinit var dialog: androidx.appcompat.app.AlertDialog
        lateinit var adapter: HeliumPanelAdapter
        adapter = HeliumPanelAdapter(
            items = rows,
            onClick = { row ->
                val url = entries.firstOrNull { it.id.toString() == row.id }?.url ?: return@HeliumPanelAdapter
                dialog.dismiss()
                onOpenUrl(url)
            },
            onSecondaryClick = { row ->
                app.database.deleteBookmark(row.id.toLong())
                adapter.removeById(row.id)
                onBookmarksChanged()
                binding.tvPanelEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )

        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Close", null)
            .create()
        dialog.show()
    }

    fun showDownloadsDialog(
        activity: AppCompatActivity,
        app: HeliumApplication
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "Downloads"
        binding.btnPanelAction.visibility = View.VISIBLE
        binding.btnPanelAction.text = "Clear Log"

        val entries = app.database.getDownloads()
        val rows = entries.map {
            val time = DateFormat.format("MMM dd, HH:mm", Date(it.createdAt))
            PanelRowItem(
                id = it.id.toString(),
                title = it.fileName,
                subtitle = "$time • ${it.mimeType} • ${it.url}"
            )
        }.toMutableList()

        binding.tvPanelEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.tvPanelEmpty.text = "No downloads yet."

        val adapter = HeliumPanelAdapter(
            items = rows,
            onClick = {
                runCatching {
                    activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                }
            }
        )
        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setNeutralButton("Open System Downloads") { _, _ ->
                runCatching {
                    activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                }.onFailure {
                    Toast.makeText(activity, "Downloads manager unavailable", Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton("Close", null)
            .create()

        binding.btnPanelAction.setOnClickListener {
            app.database.clearDownloads()
            adapter.replaceItems(emptyList())
            binding.tvPanelEmpty.visibility = View.VISIBLE
        }
        dialog.show()
    }

    fun showUserscriptsDialog(
        activity: AppCompatActivity,
        app: HeliumApplication
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "Userscripts (.js)"
        binding.btnPanelAction.visibility = View.VISIBLE
        binding.btnPanelAction.text = "+ Add"

        lateinit var adapter: HeliumPanelAdapter
        fun loadRows(): List<PanelRowItem> = app.database.getUserscripts().map {
            PanelRowItem(
                id = it.id.toString(),
                title = it.name,
                subtitle = "Match: ${it.matchPattern} • ${it.code.take(48)}",
                hasSwitch = true,
                isChecked = it.enabled,
                secondaryIconRes = R.drawable.ic_delete,
                secondaryContentDesc = "Delete userscript"
            )
        }

        adapter = HeliumPanelAdapter(
            items = loadRows().toMutableList(),
            onClick = {},
            onToggle = { row, checked ->
                app.database.setUserscriptEnabled(row.id.toLong(), checked)
            },
            onSecondaryClick = { row ->
                app.database.deleteUserscript(row.id.toLong())
                adapter.removeById(row.id)
                binding.tvPanelEmpty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
            }
        )

        val rows = loadRows()
        binding.tvPanelEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.tvPanelEmpty.text = "No userscripts added."
        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Close", null)
            .create()

        binding.btnPanelAction.setOnClickListener {
            showAddUserscriptDialog(activity, app) {
                adapter.replaceItems(loadRows())
                binding.tvPanelEmpty.visibility = View.GONE
            }
        }
        dialog.show()
    }

    private fun showAddUserscriptDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onAdded: () -> Unit
    ) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val etName = EditText(activity).apply {
            hint = "Script name"
            setTextColor(activity.getColor(R.color.helium_text_primary))
            setHintTextColor(activity.getColor(R.color.helium_text_secondary))
        }
        val etPattern = EditText(activity).apply {
            hint = "Match pattern (e.g. * or wikipedia.org)"
            setText("*")
            setTextColor(activity.getColor(R.color.helium_text_primary))
            setHintTextColor(activity.getColor(R.color.helium_text_secondary))
        }
        val etCode = EditText(activity).apply {
            hint = "JavaScript code"
            minLines = 3
            setTextColor(activity.getColor(R.color.helium_text_primary))
            setHintTextColor(activity.getColor(R.color.helium_text_secondary))
        }
        container.addView(etName)
        container.addView(etPattern)
        container.addView(etCode)

        MaterialAlertDialogBuilder(activity)
            .setTitle("New Local Userscript (.js)")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val code = etCode.text.toString().trim()
                if (code.isNotEmpty()) {
                    app.database.addUserscript(
                        etName.text.toString().trim(),
                        etPattern.text.toString().trim(),
                        code
                    )
                    onAdded()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAboutDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onOpenUrl: (String) -> Unit = {},
        onDownloadApk: (String) -> Unit = {}
    ) {
        val binding = DialogAboutBinding.inflate(LayoutInflater.from(activity))
        binding.tvAboutVersion.text =
            "v${BuildConfig.VERSION_NAME} • ${app.blockEngine.getTotalActiveRulesCount()} privacy rules active"
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Close", null)
            .create()

        binding.btnAboutGitHub.setOnClickListener {
            dialog.dismiss()
            onOpenUrl(GitHubUpdateChecker.GITHUB_PROFILE_URL)
        }
        binding.btnAboutUpdates.setOnClickListener {
            dialog.dismiss()
            showUpdateCheckDialog(
                activity = activity,
                onOpenUrl = onOpenUrl,
                onDownloadApk = onDownloadApk
            )
        }
        dialog.show()
    }

    fun showUpdateCheckDialog(
        activity: AppCompatActivity,
        onOpenUrl: (String) -> Unit = {},
        onDownloadApk: (String) -> Unit = {},
        onStatusChanged: ((String) -> Unit)? = null
    ) {
        val progressDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Checking for updates…")
            .setMessage("Contacting GitHub Releases for Juanoto2012/helium-android (current v${BuildConfig.VERSION_NAME}).")
            .setCancelable(true)
            .create()
        progressDialog.show()

        activity.lifecycleScope.launch {
            val result = GitHubUpdateChecker.checkLatestRelease(BuildConfig.VERSION_NAME)
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (progressDialog.isShowing) progressDialog.dismiss()

            result.onSuccess { info ->
                if (info.isUpdateAvailable) {
                    onStatusChanged?.invoke("Update available: ${info.latestTag} (Current v${info.currentVersion})")
                    val notesPreview = info.notes.take(600).ifBlank { "A newer release is available on GitHub." }
                    val builder = MaterialAlertDialogBuilder(activity)
                        .setTitle("Update available: ${info.latestTag}")
                        .setMessage("Current: v${info.currentVersion}\nLatest: ${info.latestTag} (${info.releaseName})\n\n$notesPreview")
                        .setPositiveButton("View Release") { _, _ -> onOpenUrl(info.htmlUrl) }
                        .setNegativeButton("Later", null)
                    if (!info.apkDownloadUrl.isNullOrBlank()) {
                        builder.setPositiveButton("Download & Install") { _, _ ->
                            onDownloadApk(info.apkDownloadUrl)
                        }
                        builder.setNeutralButton("View Release") { _, _ ->
                            onOpenUrl(info.htmlUrl)
                        }
                    }
                    builder.show()
                } else {
                    onStatusChanged?.invoke("Up to date (Latest ${info.latestTag} • Current v${info.currentVersion})")
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Helium is up to date")
                        .setMessage("You are running v${info.currentVersion}.\nLatest release on GitHub: ${info.latestTag}.")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Open Releases") { _, _ ->
                            onOpenUrl(GitHubUpdateChecker.RELEASES_PAGE_URL)
                        }
                        .show()
                }
            }.onFailure { err ->
                val msg = err.message ?: "Unable to reach GitHub"
                onStatusChanged?.invoke("v${BuildConfig.VERSION_NAME} • $msg")
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Update check")
                    .setMessage("Current version: v${BuildConfig.VERSION_NAME}\n\n$msg")
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Open GitHub") { _, _ ->
                        onOpenUrl(GitHubUpdateChecker.RELEASES_PAGE_URL)
                    }
                    .show()
            }
        }
    }
}
