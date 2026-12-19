package com.example.ui

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.HeliumApplication
import com.example.MainActivity
import com.example.R
import com.example.adblock.FilterListCatalog
import com.example.data.AppThemeMode
import com.example.databinding.ActivitySetupWizardBinding
import com.example.services.SearchEngine
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

class SetupWizardActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupWizardBinding
    private lateinit var app: HeliumApplication
    private var currentStep = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as HeliumApplication
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        currentStep = savedInstanceState?.getInt(KEY_STEP, 0) ?: 0
        binding = ActivitySetupWizardBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.wizardRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val pad = (20 * resources.displayMetrics.density).toInt()
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }

        setupStep1()
        setupStep2()
        setupStep3()
        setupNavigation()
        binding.wizardFlipper.displayedChild = currentStep
        updateStepUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, currentStep)
    }

    private fun setupStep1() {
        val rgTheme = binding.rgWizardTheme
        rgTheme.removeAllViews()
        val currentMode = app.prefs.themeMode
        for (mode in AppThemeMode.entries) {
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = mode.label
                setTextColor(getColor(R.color.helium_text_primary))
                textSize = 14f
                isChecked = mode == currentMode
                tag = mode.id
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
            }
            rgTheme.addView(rb)
        }
        rgTheme.setOnCheckedChangeListener { group, checkedId ->
            val selected = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
            val newMode = AppThemeMode.fromId(selected)
            if (app.prefs.themeMode != newMode) {
                app.prefs.themeMode = newMode
                app.prefs.applyThemeMode()
            }
        }
    }

    private fun setupStep2() {
        binding.switchWizardAdblock.isChecked = app.blockEngine.globalEnabled
        binding.switchWizardAdblock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.globalEnabled = isChecked
        }

        binding.switchWizardLanBlock.isChecked = app.blockEngine.lanProtectionEnabled
        binding.switchWizardLanBlock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.lanProtectionEnabled = isChecked
        }

        val container = binding.wizardFilterListsContainer
        container.removeAllViews()
        val dp8 = (8 * resources.displayMetrics.density).toInt()
        val dp12 = (12 * resources.displayMetrics.density).toInt()

        for (source in FilterListCatalog.ALL_SOURCES) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundResource(R.drawable.bg_chip_surface)
                setPadding(dp12, dp8, dp12, dp8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp8 }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                text = source.name
                setTextColor(getColor(R.color.helium_text_primary))
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val desc = TextView(this).apply {
                text = "${source.category} • ${source.description}"
                setTextColor(getColor(R.color.helium_text_secondary))
                textSize = 11f
            }
            textCol.addView(title)
            textCol.addView(desc)

            val toggle = MaterialSwitch(this).apply {
                isChecked = app.blockEngine.isListEnabled(source.id)
                setOnCheckedChangeListener { _, checked ->
                    app.blockEngine.setListEnabled(source.id, checked)
                }
            }

            row.addView(textCol)
            row.addView(toggle)
            container.addView(row)
        }

        binding.btnWizardDownloadLists.setOnClickListener {
            binding.btnWizardDownloadLists.isEnabled = false
            binding.tvWizardDownloadStatus.text = "Downloading enabled filter lists…"
            lifecycleScope.launch {
                val summary = app.blockEngine.updateEnabledLists { name, index, total ->
                    binding.tvWizardDownloadStatus.text = "Updating ($index/$total): $name"
                }
                binding.btnWizardDownloadLists.isEnabled = true
                binding.tvWizardDownloadStatus.text =
                    "Updated ${summary.succeeded} lists (${summary.totalRulesLoaded} active rules)."
            }
        }
    }

    private fun setupStep3() {
        val rg = binding.rgWizardSearchEngine
        rg.removeAllViews()
        val current = app.services.defaultSearchEngine
        for (engine in SearchEngine.entries) {
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = if (engine == SearchEngine.DUCKDUCKGO) "${engine.displayName} (Default)" else engine.displayName
                setTextColor(getColor(R.color.helium_text_primary))
                textSize = 14f
                isChecked = engine == current
                tag = engine.id
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
            }
            rg.addView(rb)
        }
        rg.setOnCheckedChangeListener { group, checkedId ->
            val selected = group.findViewById<RadioButton>(checkedId)
            val id = selected?.tag as? String
            app.services.defaultSearchEngine = SearchEngine.fromId(id)
        }

        binding.switchWizardStripParams.isChecked = app.services.stripTrackingEnabled
        binding.switchWizardStripParams.setOnCheckedChangeListener { _, isChecked ->
            app.services.stripTrackingEnabled = isChecked
        }

        binding.switchWizardBangs.isChecked = app.services.bangsEnabled
        binding.switchWizardBangs.setOnCheckedChangeListener { _, isChecked ->
            app.services.bangsEnabled = isChecked
        }
    }

    private fun setupNavigation() {
        binding.btnWizardSkip.setOnClickListener { finishWizard() }
        binding.btnWizardBack.setOnClickListener {
            if (currentStep > 0) {
                currentStep--
                binding.wizardFlipper.displayedChild = currentStep
                updateStepUi()
            }
        }
        binding.btnWizardNext.setOnClickListener {
            if (currentStep < 2) {
                currentStep++
                binding.wizardFlipper.displayedChild = currentStep
                updateStepUi()
            } else {
                finishWizard()
            }
        }
    }

    private fun updateStepUi() {
        binding.tvWizardStepLabel.text = "Step ${currentStep + 1} of 3"
        binding.btnWizardBack.visibility = if (currentStep == 0) View.INVISIBLE else View.VISIBLE
        binding.btnWizardNext.text =
            if (currentStep == 2) getString(R.string.setup_finish) else getString(R.string.setup_next)
    }

    private fun finishWizard() {
        app.prefs.setupCompleted = true
        lifecycleScope.launch {
            app.blockEngine.reloadAllRules()
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
        finish()
    }

    companion object {
        private const val KEY_STEP = "wizard_step"
    }
}
