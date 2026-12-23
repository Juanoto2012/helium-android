package com.example.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import com.example.notifications.HeliumNotificationHelper
import com.example.services.HeliumUpdateJobService
import com.example.services.SearchEngine
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

class SetupWizardActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySetupWizardBinding
    private lateinit var app: HeliumApplication
    private var currentStep = 0

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* non-blocking: user can proceed regardless */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as HeliumApplication
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        currentStep = savedInstanceState?.getInt(KEY_STEP, 0)?.coerceIn(0, TOTAL_STEPS - 1) ?: 0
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
            val padH = dp(20)
            val padTop = dp(12)
            val padBottom = dp(16)
            view.setPadding(padH + bars.left, padTop + bars.top, padH + bars.right, padBottom + bars.bottom)
            insets
        }

        setupAppearanceStep()
        setupPrivacyStep()
        setupSearchStep()
        setupNavigation()
        setupBackNavigation()

        binding.wizardFlipper.displayedChild = currentStep
        updateStepUi(animate = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, currentStep)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun themeColor(attr: Int, fallbackRes: Int): Int {
        return MaterialColors.getColor(this, attr, getColor(fallbackRes))
    }

    private fun setupAppearanceStep() {
        binding.switchWizardDynamicColors.isChecked = app.prefs.dynamicColorsEnabled
        binding.switchWizardDynamicColors.setOnCheckedChangeListener { _, isChecked ->
            if (app.prefs.dynamicColorsEnabled != isChecked) {
                app.prefs.dynamicColorsEnabled = isChecked
                recreate()
            }
        }

        renderThemeCards()
    }

    private fun renderThemeCards() {
        val container = binding.wizardThemeCardsContainer
        container.removeAllViews()
        val selectedMode = app.prefs.themeMode

        val descriptions = mapOf(
            AppThemeMode.DARK to "Easy on the eyes in low light",
            AppThemeMode.LIGHT to "Clean, bright daytime palette",
            AppThemeMode.SYSTEM to "Switch automatically with Android"
        )

        for (mode in AppThemeMode.entries) {
            val isSelected = mode == selectedMode
            val card = buildSelectableCard(
                title = mode.label,
                subtitle = descriptions[mode].orEmpty(),
                selected = isSelected,
                onClick = {
                    if (app.prefs.themeMode != mode) {
                        app.prefs.themeMode = mode
                        app.prefs.applyThemeMode()
                    } else {
                        renderThemeCards()
                    }
                }
            )
            container.addView(card)
        }
    }

    private fun setupPrivacyStep() {
        binding.switchWizardAdblock.isChecked = app.blockEngine.globalEnabled
        binding.switchWizardAdblock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.globalEnabled = isChecked
        }

        binding.switchWizardLanBlock.isChecked = app.blockEngine.lanProtectionEnabled
        binding.switchWizardLanBlock.setOnCheckedChangeListener { _, isChecked ->
            app.blockEngine.lanProtectionEnabled = isChecked
        }

        binding.switchWizardStripParams.isChecked = app.services.stripTrackingEnabled
        binding.switchWizardStripParams.setOnCheckedChangeListener { _, isChecked ->
            app.services.stripTrackingEnabled = isChecked
        }

        binding.switchWizardDailyUpdates.isChecked = app.prefs.dailyUpdateChecksEnabled
        binding.switchWizardDailyUpdates.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.dailyUpdateChecksEnabled = isChecked
            HeliumUpdateJobService.scheduleDailyCheck(this, isChecked)
            if (isChecked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !HeliumNotificationHelper.hasNotificationPermission(this)
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val container = binding.wizardFilterListsContainer
        container.removeAllViews()

        for (source in FilterListCatalog.ALL_SOURCES) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_m3_group_card)
                setPadding(dp(16), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                text = source.name
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val desc = TextView(this).apply {
                text = "${source.category} • ${source.description}"
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))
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
                if (isFinishing || isDestroyed) return@launch
                binding.btnWizardDownloadLists.isEnabled = true
                binding.tvWizardDownloadStatus.text =
                    "Updated ${summary.succeeded} lists (${summary.totalRulesLoaded} active rules)."
            }
        }
    }

    private fun setupSearchStep() {
        renderSearchEngineCards()

        binding.switchWizardBangs.isChecked = app.services.bangsEnabled
        binding.switchWizardBangs.setOnCheckedChangeListener { _, isChecked ->
            app.services.bangsEnabled = isChecked
        }
    }

    private fun renderSearchEngineCards() {
        val container = binding.wizardSearchCardsContainer
        container.removeAllViews()
        val current = app.services.defaultSearchEngine

        for (engine in SearchEngine.entries) {
            val isSelected = engine == current
            val subtitle = when (engine) {
                SearchEngine.DUCKDUCKGO -> "Recommended • Privacy-focused default"
                SearchEngine.STARTPAGE -> "Private Google results"
                SearchEngine.BRAVE -> "Independent search index"
                SearchEngine.QWANT -> "European privacy search"
                SearchEngine.GOOGLE -> "Google Web Search"
            }
            val card = buildSelectableCard(
                title = engine.displayName,
                subtitle = subtitle,
                selected = isSelected,
                onClick = {
                    app.services.defaultSearchEngine = engine
                    renderSearchEngineCards()
                }
            )
            container.addView(card)
        }
    }

    private fun buildSelectableCard(
        title: String,
        subtitle: String,
        selected: Boolean,
        onClick: () -> Unit
    ): MaterialCardView {
        val bgColor = if (selected) {
            themeColor(com.google.android.material.R.attr.colorSecondaryContainer, R.color.helium_omnibox_bg)
        } else {
            themeColor(com.google.android.material.R.attr.colorSurfaceContainer, R.color.helium_menu_surface)
        }
        val strokeCol = if (selected) {
            themeColor(com.google.android.material.R.attr.colorPrimary, R.color.helium_blue_light)
        } else {
            themeColor(com.google.android.material.R.attr.colorOutlineVariant, R.color.helium_divider)
        }
        val titleCol = if (selected) {
            themeColor(com.google.android.material.R.attr.colorOnSecondaryContainer, R.color.helium_text_primary)
        } else {
            themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary)
        }
        val subCol = if (selected) {
            themeColor(com.google.android.material.R.attr.colorOnSecondaryContainer, R.color.helium_text_secondary)
        } else {
            themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary)
        }

        return MaterialCardView(this).apply {
            radius = dp(18).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(bgColor)
            strokeColor = strokeCol
            strokeWidth = if (selected) dp(2) else dp(1)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { onClick() }

            val row = LinearLayout(this@SetupWizardActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(16), dp(12), dp(16), dp(12))
            }

            val textCol = LinearLayout(this@SetupWizardActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this@SetupWizardActivity).apply {
                text = title
                setTextColor(titleCol)
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val tvSub = TextView(this@SetupWizardActivity).apply {
                text = subtitle
                setTextColor(subCol)
                textSize = 12f
                alpha = if (selected) 0.85f else 1f
            }
            textCol.addView(tvTitle)
            textCol.addView(tvSub)
            row.addView(textCol)

            if (selected) {
                val badge = ImageView(this@SetupWizardActivity).apply {
                    setImageResource(R.drawable.ic_shield)
                    setColorFilter(themeColor(com.google.android.material.R.attr.colorPrimary, R.color.helium_blue_light))
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                        marginStart = dp(12)
                    }
                    contentDescription = "Selected"
                }
                row.addView(badge)
            }

            addView(row)
        }
    }

    private fun setupNavigation() {
        binding.btnWizardSkip.setOnClickListener { finishWizard() }
        binding.btnWizardBack.setOnClickListener { goToPreviousStep() }
        binding.btnWizardNext.setOnClickListener {
            if (currentStep < TOTAL_STEPS - 1) {
                goToStep(currentStep + 1, forward = true)
            } else {
                finishWizard()
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentStep > 0) {
                    goToPreviousStep()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun goToPreviousStep() {
        if (currentStep > 0) {
            goToStep(currentStep - 1, forward = false)
        }
    }

    private fun goToStep(target: Int, forward: Boolean) {
        currentStep = target.coerceIn(0, TOTAL_STEPS - 1)
        binding.wizardFlipper.setInAnimation(
            this,
            if (forward) android.R.anim.slide_in_left else android.R.anim.fade_in
        )
        binding.wizardFlipper.setOutAnimation(
            this,
            if (forward) android.R.anim.fade_out else android.R.anim.slide_out_right
        )
        binding.wizardFlipper.displayedChild = currentStep
        updateStepUi(animate = true)
    }

    private fun updateStepUi(animate: Boolean) {
        binding.tvWizardStepLabel.text = "Step ${currentStep + 1} of $TOTAL_STEPS"
        binding.btnWizardBack.visibility = if (currentStep == 0) View.INVISIBLE else View.VISIBLE
        binding.btnWizardNext.text =
            if (currentStep == TOTAL_STEPS - 1) getString(R.string.setup_finish) else getString(R.string.setup_next)

        val targetProgress = ((currentStep + 1) * 100)
        if (animate) {
            ObjectAnimator.ofInt(binding.wizardProgress, "progress", binding.wizardProgress.progress, targetProgress).apply {
                duration = 280L
                interpolator = DecelerateInterpolator()
                start()
            }
        } else {
            binding.wizardProgress.progress = targetProgress
        }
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
        private const val TOTAL_STEPS = 4
    }
}
