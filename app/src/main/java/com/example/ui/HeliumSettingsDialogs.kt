package com.example.ui

import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.HeliumApplication
import com.example.R
import com.example.adblock.FilterListCatalog
import com.example.databinding.DialogListPanelBinding
import com.example.databinding.DialogSettingsBinding
import com.example.services.SearchEngine
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Date

object HeliumSettingsDialogs {

    fun showDeleteBrowsingDataDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onDataDeleted: () -> Unit
    ) {
        val labels = arrayOf(
            "Cache & Web Storage (localStorage/IndexedDB)",
            "Cookies & Site Data",
            "Browsing History"
        )
        val checked = booleanArrayOf(true, true, true)

        MaterialAlertDialogBuilder(activity)
            .setTitle("Delete browsing data")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Delete Now") { _, _ ->
                if (checked[0]) {
                    app.tabManager.activeWebView?.clearCache(true)
                    WebStorage.getInstance().deleteAllData()
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        @Suppress("DEPRECATION")
                        WebViewDatabase.getInstance(activity).clearFormData()
                    }
                }
                if (checked[1]) {
                    com.example.data.SiteDataManager.clearAllCookiesAsync(activity) {
                        activity.runOnUiThread {
                            onDataDeleted()
                        }
                    }
                }
                if (checked[2]) {
                    app.tabManager.activeWebView?.clearHistory()
                    app.database.clearHistory()
                    app.faviconStore.clearAll()
                }
                if (!checked[1]) {
                    onDataDeleted()
                }
                Toast.makeText(activity, "Browsing data cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSettingsDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onUiSettingsChanged: (needsRecreate: Boolean) -> Unit
    ) {
        val binding = DialogSettingsBinding.inflate(LayoutInflater.from(activity))

        binding.tvCurrentSearchEngine.text = app.services.defaultSearchEngine.displayName
        binding.switchSettingsStripParams.isChecked = app.services.stripTrackingEnabled
        binding.switchSettingsBangs.isChecked = app.services.bangsEnabled

        binding.switchSettingsGlobalBlock.isChecked = app.blockEngine.globalEnabled
        binding.switchSettingsLanBlock.isChecked = app.blockEngine.lanProtectionEnabled
        binding.switchSettingsCosmetic.isChecked = app.blockEngine.cosmeticFilteringEnabled
        binding.tvSettingsListsStatus.text = "Loaded: ${app.blockEngine.getRuleCountSummary()}"

        binding.switchSettingsJavaScript.isChecked = app.prefs.javascriptEnabled

        binding.rowDefaultSearch.setOnClickListener {
            val engines = SearchEngine.entries
            val names = engines.map { it.displayName }.toTypedArray()
            val currentIdx = engines.indexOf(app.services.defaultSearchEngine).coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity)
                .setTitle("Default Search Engine")
                .setSingleChoiceItems(names, currentIdx) { dlg, which ->
                    app.services.defaultSearchEngine = engines[which]
                    binding.tvCurrentSearchEngine.text = engines[which].displayName
                    onUiSettingsChanged(false)
                    dlg.dismiss()
                }
                .show()
        }

        binding.switchSettingsStripParams.setOnCheckedChangeListener { _, isChecked ->
            app.services.stripTrackingEnabled = isChecked
        }
        binding.switchSettingsBangs.setOnCheckedChangeListener { _, isChecked ->
            app.services.bangsEnabled = isChecked
        }
        binding.btnManageBangs.setOnClickListener {
            showBangsManagerDialog(activity, app)
        }

        binding.switchSettingsGlobalBlock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.globalEnabled = isChecked
            onUiSettingsChanged(false)
        }
        binding.switchSettingsLanBlock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.lanProtectionEnabled = isChecked
        }
        binding.switchSettingsCosmetic.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.cosmeticFilteringEnabled = isChecked
        }

        binding.btnConfigureFilterLists.setOnClickListener {
            showFilterListsDialog(activity, app) {
                binding.tvSettingsListsStatus.text = "Loaded: ${app.blockEngine.getRuleCountSummary()}"
                onUiSettingsChanged(false)
            }
        }

        binding.btnUpdateListsNow.setOnClickListener {
            binding.btnUpdateListsNow.isEnabled = false
            binding.tvSettingsListsStatus.text = "Updating filter lists…"
            activity.lifecycleScope.launch {
                val res = app.blockEngine.updateEnabledLists { name, idx, total ->
                    binding.tvSettingsListsStatus.text = "Downloading ($idx/$total): $name"
                }
                binding.btnUpdateListsNow.isEnabled = true
                binding.tvSettingsListsStatus.text =
                    "Updated ${res.succeeded} OK, ${res.failed} failed • ${app.blockEngine.getRuleCountSummary()}"
                onUiSettingsChanged(false)
            }
        }

        binding.switchSettingsJavaScript.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.javascriptEnabled = isChecked
            app.tabManager.activeWebView?.settings?.javaScriptEnabled = isChecked
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Done", null)
            .create()

        binding.btnRerunWizard.setOnClickListener {
            dialog.dismiss()
            activity.startActivity(Intent(activity, SetupWizardActivity::class.java))
        }
        dialog.show()
    }

    fun showFilterListsDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        onUpdated: () -> Unit = {}
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "Adblock Filter Lists"
        binding.btnPanelAction.visibility = View.VISIBLE
        binding.btnPanelAction.text = "Update All"

        fun buildRows(): List<PanelRowItem> = FilterListCatalog.ALL_SOURCES.map { src ->
            val count = app.blockEngine.getListRuleCount(src.id)
            val updated = app.blockEngine.getListLastUpdated(src.id)
            val statusText = if (updated > 0) {
                val date = DateFormat.format("MMM dd HH:mm", Date(updated))
                "$count rules • Updated $date"
            } else {
                src.description
            }
            PanelRowItem(
                id = src.id,
                title = "${src.name} (${src.category})",
                subtitle = statusText,
                hasSwitch = true,
                isChecked = app.blockEngine.isListEnabled(src.id)
            )
        }

        val adapter = HeliumPanelAdapter(
            items = buildRows().toMutableList(),
            onClick = {},
            onToggle = { row, checked ->
                app.blockEngine.setListEnabled(row.id, checked)
            }
        )
        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton("Apply") { _, _ ->
                activity.lifecycleScope.launch {
                    app.blockEngine.reloadAllRules()
                    onUpdated()
                }
            }
            .create()

        binding.btnPanelAction.setOnClickListener {
            binding.btnPanelAction.isEnabled = false
            binding.btnPanelAction.text = "Updating…"
            activity.lifecycleScope.launch {
                val res = app.blockEngine.updateEnabledLists { name, idx, total ->
                    binding.tvPanelTitle.text = "Updating $idx/$total: $name"
                }
                binding.tvPanelTitle.text = "Adblock Filter Lists"
                binding.btnPanelAction.isEnabled = true
                binding.btnPanelAction.text = "Update All"
                adapter.replaceItems(buildRows())
                Toast.makeText(
                    activity,
                    "Updated ${res.succeeded} lists (${res.totalRulesLoaded} rules)",
                    Toast.LENGTH_SHORT
                ).show()
                onUpdated()
            }
        }
        dialog.show()
    }

    fun showBangsManagerDialog(
        activity: AppCompatActivity,
        app: HeliumApplication
    ) {
        val binding = DialogListPanelBinding.inflate(LayoutInflater.from(activity))
        binding.tvPanelTitle.text = "Local !Bangs"
        binding.btnPanelAction.visibility = View.VISIBLE
        binding.btnPanelAction.text = "+ Add !Bang"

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
                val existing = app.services.getAllBangs().firstOrNull { it.trigger == row.id }
                if (existing != null) {
                    showEditBangDialog(activity, app, existing.trigger, existing.name, existing.templateUrl) {
                        adapter.replaceItems(loadRows())
                    }
                }
            },
            onSecondaryClick = { row ->
                app.services.deleteBang(row.id)
                adapter.removeById(row.id)
            }
        )
        binding.rvPanelList.layoutManager = LinearLayoutManager(activity)
        binding.rvPanelList.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setNeutralButton("Reset Defaults") { _, _ ->
                app.services.resetBangsToDefaults()
                adapter.replaceItems(loadRows())
            }
            .setPositiveButton("Close", null)
            .create()

        binding.btnPanelAction.setOnClickListener {
            showEditBangDialog(activity, app, "", "", "https://") {
                adapter.replaceItems(loadRows())
            }
        }
        dialog.show()
    }

    private fun showEditBangDialog(
        activity: AppCompatActivity,
        app: HeliumApplication,
        initialTrigger: String,
        initialName: String,
        initialTemplate: String,
        onSaved: () -> Unit
    ) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val textPrimary = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOnSurface,
            activity.getColor(R.color.helium_text_primary)
        )
        val textSecondary = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            activity.getColor(R.color.helium_text_secondary)
        )
        val etTrigger = EditText(activity).apply {
            hint = "Trigger (e.g. !g, !yt, !dev)"
            setText(initialTrigger)
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
        }
        val etName = EditText(activity).apply {
            hint = "Name (e.g. Google)"
            setText(initialName)
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
        }
        val etUrl = EditText(activity).apply {
            hint = "Search URL (use {q} or query appended at end)"
            setText(initialTemplate)
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
        }
        container.addView(etTrigger)
        container.addView(etName)
        container.addView(etUrl)

        MaterialAlertDialogBuilder(activity)
            .setTitle(if (initialTrigger.isBlank()) "Add Custom !Bang" else "Edit $initialTrigger")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                app.services.upsertBang(
                    etTrigger.text.toString(),
                    etName.text.toString(),
                    etUrl.text.toString()
                )
                onSaved()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
