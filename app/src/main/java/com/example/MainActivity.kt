package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.webkit.JavascriptInterface
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.os.Message
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.adblock.LanGuard
import com.example.data.PermissionDecision
import com.example.data.SitePermissionType
import com.example.databinding.ActivityMainBinding
import com.example.databinding.DialogHeliumMenuBinding
import com.example.notifications.HeliumMediaSessionManager
import com.example.notifications.HeliumNotificationHelper
import com.example.notifications.MediaControlCommand
import com.example.notifications.MediaPlaybackInfo
import com.example.services.HeliumServices
import com.example.services.NavigationTarget
import com.example.services.SearchSuggestionClient
import com.example.services.WebPolyfills
import com.example.tabs.BrowserTab
import com.example.ui.HeliumPageActivity
import com.example.ui.HeliumPanels
import com.example.ui.HeliumSettingsDialogs
import com.example.ui.OmniboxSuggestion
import com.example.ui.SearchSuggestionAdapter
import com.example.ui.SetupWizardActivity
import com.example.ui.SuggestionType
import com.example.userscripts.UserscriptManager
import com.example.widget.HeliumSearchWidgetProvider
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: HeliumApplication

    private val loadingTabIds = mutableSetOf<String>()
    private val errorTabMessages = mutableMapOf<String, String>()
    private val tabYoutubeScriptEnabled = mutableMapOf<String, Boolean>()
    private var defaultMobileUserAgent: String = ""
    private var lastThemeModeId: String = ""
    private var lastDynamicColorsEnabled: Boolean = true
    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private val youtubeScriptHandlers = mutableMapOf<String, ScriptHandler>()
    private val polyfillScriptHandlers = mutableMapOf<String, ScriptHandler>()
    private val privacyScriptHandlers = mutableMapOf<String, ScriptHandler>()
    private val tabPrivacySignature = mutableMapOf<String, String>()
    private val incognitoTabSeeds = mutableMapOf<String, Int>()

    private var isMediaPlaying = false
    private var mediaPlayingTabId: String? = null
    private var lastMediaTitle = ""
    private var lastMediaArtist = ""
    private var lastTabCountShown = 0
    private var isToolbarElevated = false
    private var toolbarSwipeStartX = 0f
    private var toolbarSwipeTriggered = false
    private lateinit var mediaSessionManager: HeliumMediaSessionManager

    private lateinit var suggestionsAdapter: SearchSuggestionAdapter
    private var suggestionJob: Job? = null
    private var suppressSuggestionWatcher = false
    private var isEditingCurrentUrl = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private val runtimePermissionQueue = ArrayDeque<Pair<List<String>, (Boolean) -> Unit>>()
    private var activeRuntimePermissionRequest: Pair<List<String>, (Boolean) -> Unit>? = null
    private var askedNotificationPermissionOnce = false
    private var lastSslToastMs = 0L

    private fun isAlive(): Boolean = !isFinishing && !isDestroyed

    private fun themeColor(attr: Int, fallbackRes: Int): Int {
        return MaterialColors.getColor(this, attr, getColor(fallbackRes))
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val current = activeRuntimePermissionRequest
        activeRuntimePermissionRequest = null
        val requested = current?.first.orEmpty()
        val granted = requested.isNotEmpty() && requested.all { perm ->
            results[perm] == true ||
                ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
        val permanentlyDenied = !granted && requested.any { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(perm)
        }
        current?.second?.invoke(granted)
        if (permanentlyDenied && requested.any { it != Manifest.permission.POST_NOTIFICATIONS }) {
            showOpenAppSettingsDialog(requested)
        }
        processNextRuntimePermission()
    }

    private val isPageLoading: Boolean
        get() = app.tabManager.activeTabId?.let { loadingTabIds.contains(it) } == true

    private val pageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val openUrl = result.data?.getStringExtra(HeliumPageActivity.EXTRA_OPEN_URL)
            if (!openUrl.isNullOrBlank()) {
                navigateCurrentTab(openUrl)
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileUploadCallback
        fileUploadCallback = null
        if (callback != null) {
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback.onReceiveValue(uris)
        }
    }

    private val voiceSearchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val query = matches?.firstOrNull()?.trim()
            if (!query.isNullOrBlank()) {
                submitOmnibox(query)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app = application as HeliumApplication
        lastThemeModeId = app.prefs.themeMode.id
        lastDynamicColorsEnabled = app.prefs.dynamicColorsEnabled
        super.onCreate(savedInstanceState)

        // Show Setup Wizard on first launch (skip when opened directly by link or search widget)
        val isWidgetLaunch = isWidgetIntent(intent)
        if (!app.prefs.setupCompleted && intent?.action != Intent.ACTION_VIEW && !isWidgetLaunch) {
            startActivity(Intent(this, SetupWizardActivity::class.java))
            finish()
            return
        }

        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.omniboxPanelOverlay) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupOmnibox()
        setupTopBarActions()
        setupHomePage()
        setupFindInPage()
        setupBackNavigation()
        setupMediaSession()

        val incomingUrl = extractIncomingUrl(intent)
        if (app.tabManager.getTabCount() == 0) {
            val initialUrl = incomingUrl ?: HeliumServices.HELIUM_NEWTAB_URL
            val startIncognito = intent?.action == HeliumSearchWidgetProvider.ACTION_WIDGET_INCOGNITO
            app.tabManager.createTab(
                url = initialUrl,
                isIncognito = startIncognito,
                defaultZoom = app.prefs.zoomPercent
            )
        } else if (incomingUrl != null) {
            openNewTab(url = incomingUrl, isIncognito = false)
        }

        activateCurrentTab(initialLoad = true)
        if (isWidgetLaunch) {
            handleWidgetIntent(intent)
        }
    }

    private fun setupMediaSession() {
        mediaSessionManager = HeliumMediaSessionManager(this) { command ->
            runOnUiThread {
                val targetTabId = mediaPlayingTabId ?: app.tabManager.activeTabId
                val wv = targetTabId?.let { app.tabManager.getWebView(it) } ?: app.tabManager.activeWebView
                when (command) {
                    MediaControlCommand.Play -> {
                        wv?.evaluateJavascript("window.__heliumMediaPlay && window.__heliumMediaPlay();", null)
                    }
                    MediaControlCommand.Pause -> {
                        wv?.evaluateJavascript("window.__heliumMediaPause && window.__heliumMediaPause();", null)
                    }
                    MediaControlCommand.Toggle -> {
                        wv?.evaluateJavascript("window.__heliumMediaToggle && window.__heliumMediaToggle();", null)
                    }
                    MediaControlCommand.Next -> {
                        wv?.evaluateJavascript("window.__heliumMediaNext && window.__heliumMediaNext();", null)
                    }
                    MediaControlCommand.Previous -> {
                        wv?.evaluateJavascript("window.__heliumMediaPrev && window.__heliumMediaPrev();", null)
                    }
                    is MediaControlCommand.SeekTo -> {
                        wv?.evaluateJavascript(
                            "window.__heliumMediaSeekTo && window.__heliumMediaSeekTo(${command.positionMs});",
                            null
                        )
                    }
                    MediaControlCommand.Stop -> {
                        wv?.evaluateJavascript("window.__heliumMediaStop && window.__heliumMediaStop();", null)
                        isMediaPlaying = false
                        mediaPlayingTabId = null
                        mediaSessionManager.clear()
                    }
                }
            }
        }
        HeliumNotificationHelper.mediaActionListener = { action ->
            runOnUiThread {
                if (::mediaSessionManager.isInitialized) {
                    mediaSessionManager.handleAction(action)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isWidgetIntent(intent)) {
            handleWidgetIntent(intent)
            return
        }
        val url = extractIncomingUrl(intent) ?: return
        openNewTab(url = url, isIncognito = false)
    }

    private fun isWidgetIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == HeliumSearchWidgetProvider.ACTION_WIDGET_SEARCH ||
            action == HeliumSearchWidgetProvider.ACTION_WIDGET_VOICE_SEARCH ||
            action == HeliumSearchWidgetProvider.ACTION_WIDGET_INCOGNITO
    }

    private fun handleWidgetIntent(intent: Intent) {
        when (intent.action) {
            HeliumSearchWidgetProvider.ACTION_WIDGET_SEARCH -> {
                openOrReuseHomeTab(isIncognito = false)
                focusOmniboxForSearch()
            }
            HeliumSearchWidgetProvider.ACTION_WIDGET_INCOGNITO -> {
                openOrReuseHomeTab(isIncognito = true)
                focusOmniboxForSearch()
            }
            HeliumSearchWidgetProvider.ACTION_WIDGET_VOICE_SEARCH -> {
                openOrReuseHomeTab(isIncognito = false)
                launchVoiceSearch()
            }
        }
    }

    private fun openOrReuseHomeTab(isIncognito: Boolean) {
        val current = app.tabManager.getActiveTab()
        if (current != null && current.isHomePage && current.isIncognito == isIncognito) {
            activateCurrentTab(initialLoad = false)
        } else {
            openNewTab(HeliumServices.HELIUM_NEWTAB_URL, isIncognito = isIncognito)
        }
    }

    private fun focusOmniboxForSearch() {
        openOmniboxPanel(initialText = "", editingCurrentUrl = false)
    }

    private fun launchVoiceSearch() {
        val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_search_prompt))
        }
        runCatching {
            voiceSearchLauncher.launch(voiceIntent)
        }.onFailure {
            Toast.makeText(this, getString(R.string.voice_search_unavailable), Toast.LENGTH_SHORT).show()
            focusOmniboxForSearch()
        }
    }

    private fun extractIncomingUrl(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_VIEW) {
            return intent.dataString?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }
        return null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOmnibox() {
        suggestionsAdapter = SearchSuggestionAdapter(
            onSelect = { item ->
                when (item.type) {
                    SuggestionType.BANG -> {
                        suppressSuggestionWatcher = true
                        binding.etOmniboxInput.setText(item.value)
                        binding.etOmniboxInput.setSelection(item.value.length)
                        suppressSuggestionWatcher = false
                        binding.etOmniboxInput.requestFocus()
                        updateOmniboxPanelIcons(item.value)
                        app.tabManager.getActiveTab()?.let { updateOmniboxOverlay(it, item.value) }
                    }
                    else -> submitOmnibox(item.value)
                }
            },
            onFill = { item ->
                suppressSuggestionWatcher = true
                binding.etOmniboxInput.setText(item.value)
                binding.etOmniboxInput.setSelection(item.value.length)
                suppressSuggestionWatcher = false
                binding.etOmniboxInput.requestFocus()
                updateOmniboxPanelIcons(item.value)
                app.tabManager.getActiveTab()?.let { updateOmniboxOverlay(it, item.value.trim()) }
            }
        )
        binding.rvSuggestions.layoutManager = LinearLayoutManager(this)
        binding.rvSuggestions.itemAnimator = null
        binding.rvSuggestions.adapter = suggestionsAdapter

        // Unfocused omnibox pill: tap to open Chrome-style full-screen panel, swipe horizontally to switch tabs
        val swipeThresholdPx = 56f * resources.displayMetrics.density
        val pillTouchListener = View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    toolbarSwipeStartX = event.rawX
                    toolbarSwipeTriggered = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (app.tabManager.getTabCount() > 1) {
                        val dx = event.rawX - toolbarSwipeStartX
                        if (!toolbarSwipeTriggered && kotlin.math.abs(dx) > swipeThresholdPx) {
                            toolbarSwipeTriggered = true
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            switchAdjacentTab(step = if (dx < 0) 1 else -1)
                            return@OnTouchListener true
                        }
                    }
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val consumed = toolbarSwipeTriggered
                    toolbarSwipeTriggered = false
                    consumed
                }
                else -> false
            }
        }
        binding.omniboxContainer.setOnTouchListener(pillTouchListener)
        binding.omniboxContainer.setOnClickListener {
            openOmniboxPanel(initialText = "", editingCurrentUrl = false)
        }
        binding.tvOmniboxDisplay.setOnTouchListener(pillTouchListener)
        binding.tvOmniboxDisplay.setOnClickListener {
            openOmniboxPanel(initialText = "", editingCurrentUrl = false)
        }

        // Fullscreen Chrome Mobile Omnibox Panel controls
        binding.btnOmniboxBack.setOnClickListener {
            closeOmniboxPanel()
        }

        binding.btnOmniboxPanelVoice.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            closeOmniboxPanel()
            launchVoiceSearch()
        }

        binding.btnOmniboxPanelClear.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            isEditingCurrentUrl = true
            binding.etOmniboxInput.setText("")
            binding.etOmniboxInput.requestFocus()
            showKeyboard(binding.etOmniboxInput)
            updateOmniboxPanelIcons("")
            app.tabManager.getActiveTab()?.let { tab -> updateOmniboxOverlay(tab, "") }
        }

        binding.btnCurrentPageCopy.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            copyToClipboard(tab.url, getString(R.string.url_copied))
            closeOmniboxPanel()
        }

        binding.btnCurrentPageShare.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            closeOmniboxPanel()
            shareText(tab.url, tab.title.ifBlank { "Share link" })
        }

        binding.btnCurrentPageEdit.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            isEditingCurrentUrl = true
            binding.omniboxCurrentPageHeader.visibility = View.GONE
            binding.omniboxSuggestionsDivider.visibility = View.GONE
            suppressSuggestionWatcher = true
            binding.etOmniboxInput.setText(tab.url)
            binding.etOmniboxInput.setSelection(tab.url.length)
            suppressSuggestionWatcher = false
            updateOmniboxPanelIcons(tab.url)
            binding.etOmniboxInput.requestFocus()
            showKeyboard(binding.etOmniboxInput)
            updateOmniboxOverlay(tab, tab.url)
        }

        binding.btnErrorRetry.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            errorTabMessages.remove(tab.id)
            binding.webErrorState.visibility = View.GONE
            val wv = app.tabManager.getWebView(tab.id)
            if (wv != null) {
                wv.reload()
            } else {
                activateCurrentTab(initialLoad = true)
            }
        }

        binding.etOmniboxInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressSuggestionWatcher || binding.omniboxPanelOverlay.visibility != View.VISIBLE) return
                val tab = app.tabManager.getActiveTab() ?: return
                val raw = s?.toString().orEmpty()
                updateOmniboxPanelIcons(raw)
                updateOmniboxOverlay(tab, raw.trim())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.etOmniboxInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                submitOmnibox(binding.etOmniboxInput.text.toString())
                true
            } else {
                false
            }
        }
    }

    private fun updateOmniboxPanelIcons(text: String) {
        val hasText = text.isNotEmpty()
        binding.btnOmniboxPanelClear.visibility = if (hasText) View.VISIBLE else View.GONE
        binding.btnOmniboxPanelVoice.visibility = if (hasText) View.GONE else View.VISIBLE
    }

    private fun isOmniboxOpen(): Boolean {
        return ::binding.isInitialized && binding.omniboxPanelOverlay.visibility == View.VISIBLE
    }

    private fun openOmniboxPanel(initialText: String = "", editingCurrentUrl: Boolean = false) {
        val tab = app.tabManager.getActiveTab() ?: return
        isEditingCurrentUrl = editingCurrentUrl
        val panel = binding.omniboxPanelOverlay
        val dp10 = 10f * resources.displayMetrics.density

        suppressSuggestionWatcher = true
        binding.etOmniboxInput.setText(initialText)
        binding.etOmniboxInput.setSelection(initialText.length)
        suppressSuggestionWatcher = false
        updateOmniboxPanelIcons(initialText)
        updateOmniboxOverlay(tab, initialText.trim())

        if (panel.visibility != View.VISIBLE) {
            panel.alpha = 0f
            panel.translationY = dp10
            panel.visibility = View.VISIBLE
        }
        panel.animate().cancel()
        panel.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        binding.etOmniboxInput.post {
            binding.etOmniboxInput.requestFocus()
            showKeyboard(binding.etOmniboxInput)
        }
    }

    private fun closeOmniboxPanel() {
        suggestionJob?.cancel()
        isEditingCurrentUrl = false
        val panel = binding.omniboxPanelOverlay
        binding.etOmniboxInput.clearFocus()
        hideKeyboard(binding.etOmniboxInput)
        if (panel.visibility != View.VISIBLE) return
        val dp8 = 8f * resources.displayMetrics.density
        panel.animate().cancel()
        panel.animate()
            .alpha(0f)
            .translationY(dp8)
            .setDuration(130L)
            .withEndAction {
                panel.visibility = View.GONE
                panel.alpha = 1f
                panel.translationY = 0f
                suggestionsAdapter.submitSuggestions(emptyList(), "")
                binding.omniboxCurrentPageHeader.visibility = View.GONE
                binding.omniboxSuggestionsDivider.visibility = View.GONE
            }
            .start()
    }

    private fun switchAdjacentTab(step: Int) {
        val tabs = app.tabManager.getTabs()
        if (tabs.size <= 1) return
        val currentIdx = tabs.indexOfFirst { it.id == app.tabManager.activeTabId }.coerceAtLeast(0)
        val nextIdx = (currentIdx + step + tabs.size) % tabs.size
        val nextTab = tabs[nextIdx]
        captureActiveTabThumbnail()
        app.tabManager.switchToTab(nextTab.id)
        activateCurrentTab(initialLoad = false)
        val slideOffset = (28f * resources.displayMetrics.density) * if (step > 0) 1f else -1f
        val targetView = if (nextTab.isHomePage) binding.newTabHomeInclude.newTabHomeRoot else binding.webViewSlot
        targetView.translationX = slideOffset
        targetView.alpha = 0.72f
        targetView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(190L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun updateOmniboxOverlay(tab: BrowserTab, query: String) {
        suggestionJob?.cancel()
        val showCurrentPageHeader = !tab.isHomePage && query.isEmpty() && !isEditingCurrentUrl
        if (showCurrentPageHeader) {
            binding.tvCurrentPageTitle.text = tab.title.ifBlank { app.services.formatCleanDomain(tab.url) }
            binding.tvCurrentPageUrl.text = tab.url
            if (tab.favicon != null) {
                binding.ivCurrentPageIcon.setImageBitmap(tab.favicon)
                binding.ivCurrentPageIcon.clearColorFilter()
            } else {
                binding.ivCurrentPageIcon.setImageResource(R.drawable.ic_globe)
                binding.ivCurrentPageIcon.setColorFilter(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))
            }
            binding.omniboxCurrentPageHeader.visibility = View.VISIBLE
            val recentItems = if (!tab.isIncognito) {
                app.database.getTopVisitedSites(5).map { entry ->
                    OmniboxSuggestion(
                        title = entry.title.ifBlank { app.services.formatCleanDomain(entry.url) },
                        value = entry.url,
                        subtitle = app.services.formatCleanDomain(entry.url),
                        type = SuggestionType.HISTORY
                    )
                }
            } else {
                emptyList()
            }
            binding.omniboxSuggestionsDivider.visibility = if (recentItems.isNotEmpty()) View.VISIBLE else View.GONE
            suggestionsAdapter.submitSuggestions(recentItems, "")
            binding.rvSuggestions.visibility = if (recentItems.isNotEmpty()) View.VISIBLE else View.GONE
            return
        }

        binding.omniboxCurrentPageHeader.visibility = View.GONE
        binding.omniboxSuggestionsDivider.visibility = View.GONE

        if (query.isEmpty()) {
            val starterItems = if (!tab.isIncognito) {
                app.database.getTopVisitedSites(6).map { entry ->
                    OmniboxSuggestion(
                        title = entry.title.ifBlank { app.services.formatCleanDomain(entry.url) },
                        value = entry.url,
                        subtitle = app.services.formatCleanDomain(entry.url),
                        type = SuggestionType.HISTORY
                    )
                }
            } else {
                emptyList()
            }
            suggestionsAdapter.submitSuggestions(starterItems, "")
            binding.rvSuggestions.visibility = if (starterItems.isNotEmpty()) View.VISIBLE else View.GONE
            return
        }

        val isBangQuery = query.startsWith("!")
        val localItems = buildLocalSuggestions(query)
        suggestionsAdapter.submitSuggestions(localItems, query)
        binding.rvSuggestions.visibility = if (localItems.isNotEmpty()) View.VISIBLE else View.GONE

        val isFullScheme = query.startsWith("http://", ignoreCase = true) ||
            query.startsWith("https://", ignoreCase = true) ||
            query.startsWith("helium://", ignoreCase = true)
        if (isFullScheme || isBangQuery) {
            return
        }

        suggestionJob = lifecycleScope.launch {
            delay(120L)
            val remote = SearchSuggestionClient.fetchSuggestions(query)
            if (!isOmniboxOpen() || binding.etOmniboxInput.text.toString().trim() != query) {
                return@launch
            }
            val merged = mutableListOf<OmniboxSuggestion>()
            merged.addAll(localItems)
            val seen = localItems.map { it.value.lowercase() }.toMutableSet()
            for (term in remote) {
                val key = term.lowercase()
                if (seen.add(key)) {
                    merged.add(OmniboxSuggestion(title = term, value = term, type = SuggestionType.QUERY))
                }
                if (merged.size >= 10) break
            }
            suggestionsAdapter.submitSuggestions(merged, query)
            binding.rvSuggestions.visibility = if (merged.isNotEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun buildLocalSuggestions(query: String): List<OmniboxSuggestion> {
        val result = mutableListOf<OmniboxSuggestion>()
        val seenUrls = mutableSetOf<String>()
        val trimmed = query.trim()
        val lower = trimmed.lowercase()

        // 1. Direct URL match
        val looksLikeUrl = !trimmed.contains(' ') && (
            lower.startsWith("http://") ||
                lower.startsWith("https://") ||
                lower.startsWith("localhost") ||
                (trimmed.contains('.') && !trimmed.startsWith('.') && !trimmed.endsWith('.'))
            )
        if (looksLikeUrl) {
            val urlValue = if (lower.startsWith("http://") || lower.startsWith("https://")) trimmed else "https://$trimmed"
            seenUrls.add(urlValue.lowercase())
            result.add(
                OmniboxSuggestion(
                    title = trimmed,
                    value = urlValue,
                    subtitle = "Go to site",
                    type = SuggestionType.URL
                )
            )
        } else if (!trimmed.startsWith("!")) {
            // Instant top search row for non-URL queries
            seenUrls.add(lower)
            result.add(
                OmniboxSuggestion(
                    title = getString(R.string.omnibox_search_prefix, trimmed),
                    value = trimmed,
                    type = SuggestionType.QUERY
                )
            )
        }

        // 2. Local !Bang matches
        if (app.services.bangsEnabled && trimmed.startsWith("!")) {
            val bangMatches = app.services.getAllBangs()
                .filter { it.trigger.startsWith(lower) || it.name.lowercase().contains(lower.removePrefix("!")) }
                .take(4)
            for (bang in bangMatches) {
                result.add(
                    OmniboxSuggestion(
                        title = "${bang.trigger} — ${bang.name}",
                        value = "${bang.trigger} ",
                        subtitle = "Search with ${bang.name}",
                        type = SuggestionType.BANG
                    )
                )
            }
        }

        // 3. Bookmarks
        val bookmarks = app.database.searchBookmarks(trimmed, 2)
        for (bm in bookmarks) {
            if (seenUrls.add(bm.url.lowercase())) {
                result.add(
                    OmniboxSuggestion(
                        title = bm.title.ifBlank { app.services.formatCleanDomain(bm.url) },
                        value = bm.url,
                        subtitle = app.services.formatCleanDomain(bm.url),
                        type = SuggestionType.BOOKMARK
                    )
                )
            }
        }

        // 4. History
        val history = app.database.searchHistory(trimmed, 3)
        for (entry in history) {
            if (seenUrls.add(entry.url.lowercase())) {
                result.add(
                    OmniboxSuggestion(
                        title = entry.title.ifBlank { app.services.formatCleanDomain(entry.url) },
                        value = entry.url,
                        subtitle = app.services.formatCleanDomain(entry.url),
                        type = SuggestionType.HISTORY
                    )
                )
            }
        }

        return result.take(6)
    }

    private fun setupTopBarActions() {
        binding.btnSecurity.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            HeliumPanels.showSecurityInfoDialog(this, app, tab) {
                openSettings()
            }
        }

        binding.btnHeliumBlock.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            HeliumPanels.showHeliumBlockPopover(
                activity = this,
                app = app,
                tab = tab,
                onToggleSite = {
                    updateBlockBadge(tab)
                    app.tabManager.activeWebView?.let { wv ->
                        syncYoutubeDocumentStartScript(tab.id, wv)
                        syncPrivacyDocumentStartScript(tab, wv)
                        if (!tab.isHomePage) wv.reload()
                    }
                },
                onRotateFingerprint = {
                    val newSeed = app.fingerprintShield.rotateSeed()
                    incognitoTabSeeds.clear()
                    if (tab.isIncognito) incognitoTabSeeds[tab.id] = newSeed
                    for ((t, wv) in app.tabManager.getAllWebViews()) {
                        syncPrivacyDocumentStartScript(t, wv)
                    }
                    app.tabManager.activeWebView?.let { wv ->
                        if (!tab.isHomePage) wv.reload()
                    }
                },
                onOpenFilterLists = {
                    openPage(HeliumPageActivity.PAGE_FILTER_LISTS)
                }
            )
        }

        binding.btnTabSwitcher.setOnClickListener {
            openTabSwitcher()
        }

        binding.btnMenu.setOnClickListener {
            showHeliumMenu()
        }
    }

    private fun hideSuggestions() {
        suggestionJob?.cancel()
        if (::binding.isInitialized) {
            binding.omniboxCurrentPageHeader.visibility = View.GONE
            binding.omniboxSuggestionsDivider.visibility = View.GONE
            binding.rvSuggestions.visibility = View.GONE
        }
        if (::suggestionsAdapter.isInitialized) {
            suggestionsAdapter.submitSuggestions(emptyList(), "")
        }
    }

    private fun setupHomePage() {
        val home = binding.newTabHomeInclude
        home.ntpSearchPill.setOnClickListener { focusOmniboxForSearch() }
        home.btnNtpVoiceSearch.setOnClickListener { launchVoiceSearch() }
        refreshHomeView()
    }

    private fun refreshHomeView() {
        val home = binding.newTabHomeInclude
        val isIncognito = app.tabManager.getActiveTab()?.isIncognito == true

        if (isIncognito) {
            home.newTabHomeRoot.setBackgroundColor(Color.parseColor("#1B1E26"))
            home.ivHomeLogo.setImageResource(R.drawable.ic_incognito)
            home.ivHomeLogo.setColorFilter(Color.parseColor("#C6CBD6"))
            home.tvHomeTitle.text = "You've gone Incognito"
            home.tvHomeTitle.setTextColor(Color.parseColor("#E3E3E3"))
            home.tvHomeSubtitle.text = "Pages you view won't appear in your history or leave cookies after closing."
            home.tvHomeSubtitle.setTextColor(Color.parseColor("#A5ABB8"))
            home.ntpSearchPill.setCardBackgroundColor(Color.parseColor("#282B36"))
            home.ntpSearchPill.strokeColor = Color.parseColor("#3E4452")
            home.ivNtpSearchIcon.setColorFilter(Color.parseColor("#A5ABB8"))
            home.tvNtpSearchHint.setTextColor(Color.parseColor("#A5ABB8"))
            home.btnNtpVoiceSearch.setColorFilter(Color.parseColor("#A5ABB8"))
            home.homeShortcutsGrid.removeAllViews()
            home.homeShortcutsGrid.visibility = View.GONE
            return
        }

        home.newTabHomeRoot.setBackgroundColor(themeColor(com.google.android.material.R.attr.colorSurfaceContainerLowest, R.color.helium_bg))
        home.ivHomeLogo.setImageResource(R.drawable.helium_logo)
        home.ivHomeLogo.clearColorFilter()
        home.tvHomeTitle.text = "Helium"
        home.tvHomeTitle.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary))
        home.tvHomeSubtitle.text = "Private • Fast • Ad-free"
        home.tvHomeSubtitle.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))
        home.ntpSearchPill.setCardBackgroundColor(themeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh, R.color.helium_omnibox_bg))
        home.ntpSearchPill.strokeColor = themeColor(com.google.android.material.R.attr.colorOutlineVariant, R.color.helium_border_subtle)
        home.ivNtpSearchIcon.setColorFilter(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))
        home.tvNtpSearchHint.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))
        home.btnNtpVoiceSearch.setColorFilter(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary))

        // Minimal NTP: ONLY sites actually visited by the user, with their real saved favicons
        val visited = app.database.getTopVisitedSites(8)
        home.homeShortcutsGrid.removeAllViews()
        if (visited.isEmpty()) {
            home.homeShortcutsGrid.visibility = View.GONE
            return
        }

        home.homeShortcutsGrid.visibility = View.VISIBLE
        val dp4 = (4 * resources.displayMetrics.density).toInt()
        val dp6 = (6 * resources.displayMetrics.density).toInt()
        val dp8 = (8 * resources.displayMetrics.density).toInt()
        val dp28 = (28 * resources.displayMetrics.density).toInt()
        val dp48 = (48 * resources.displayMetrics.density).toInt()

        for (entry in visited) {
            val cleanDomain = app.services.formatCleanDomain(entry.url)
            val displayLabel = entry.title
                .takeIf { it.isNotBlank() && !it.startsWith("http") }
                ?: cleanDomain.substringBefore('.')

            val tileBg = TypedValue().apply {
                theme.resolveAttribute(android.R.attr.selectableItemBackground, this, true)
            }
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp4, dp8, dp4, dp8)
                minimumHeight = dp48
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                }
                setBackgroundResource(tileBg.resourceId)
                setOnClickListener { navigateCurrentTab(entry.url) }
                setOnLongClickListener {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(displayLabel)
                        .setMessage("Remove shortcut for $cleanDomain?")
                        .setPositiveButton("Remove") { _, _ ->
                            app.database.deleteHistoryItem(entry.id)
                            app.faviconStore.deleteFavicon(entry.url)
                            refreshHomeView()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            }

            val circleContainer = FrameLayout(this).apply {
                setBackgroundResource(R.drawable.bg_shortcut_circle)
                layoutParams = LinearLayout.LayoutParams(dp48, dp48)
            }

            val realFavicon = app.faviconStore.loadFavicon(entry.url)
            if (realFavicon != null) {
                val iconView = ImageView(this).apply {
                    setImageBitmap(realFavicon)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setOval(0, 0, view.width, view.height)
                        }
                    }
                    clipToOutline = true
                    layoutParams = FrameLayout.LayoutParams(dp28, dp28, Gravity.CENTER)
                }
                circleContainer.addView(iconView)
            } else {
                val initial = cleanDomain.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                val letterView = TextView(this).apply {
                    text = initial
                    setTextColor(themeColor(com.google.android.material.R.attr.colorPrimary, R.color.helium_blue_light))
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                circleContainer.addView(letterView)
            }

            val label = TextView(this).apply {
                text = displayLabel
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary))
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp6 }
            }

            tile.addView(circleContainer)
            tile.addView(label)
            home.homeShortcutsGrid.addView(tile)
        }
    }

    private fun setupFindInPage() {
        binding.etFindQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                val wv = app.tabManager.activeWebView ?: return
                if (q.isEmpty()) {
                    wv.clearMatches()
                    binding.tvFindCount.text = "0/0"
                } else {
                    wv.findAllAsync(q)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.btnFindNext.setOnClickListener { app.tabManager.activeWebView?.findNext(true) }
        binding.btnFindPrev.setOnClickListener { app.tabManager.activeWebView?.findNext(false) }
        binding.btnFindClose.setOnClickListener {
            binding.findInPageBar.animate()
                .alpha(0f)
                .setDuration(130L)
                .withEndAction {
                    binding.findInPageBar.visibility = View.GONE
                    binding.findInPageBar.alpha = 1f
                }
                .start()
            binding.etFindQuery.setText("")
            app.tabManager.activeWebView?.clearMatches()
            hideKeyboard(binding.etFindQuery)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customFullscreenView != null) {
                    exitFullscreenVideo()
                    return
                }
                if (binding.findInPageBar.visibility == View.VISIBLE) {
                    binding.btnFindClose.performClick()
                    return
                }
                if (isOmniboxOpen()) {
                    closeOmniboxPanel()
                    return
                }
                val tab = app.tabManager.getActiveTab()
                val wv = app.tabManager.activeWebView
                if (tab != null && !tab.isHomePage && wv != null && wv.canGoBack()) {
                    wv.goBack()
                    return
                }
                if (tab != null && !tab.isHomePage) {
                    returnTabToHomePage(tab)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun returnTabToHomePage(tab: BrowserTab) {
        clearTabScriptsAndMedia(tab.id)
        loadingTabIds.remove(tab.id)
        errorTabMessages.remove(tab.id)
        app.tabManager.discardWebView(tab.id) { wv -> binding.webViewSlot.removeView(wv) }
        tab.isHomePage = true
        tab.url = HeliumServices.HELIUM_NEWTAB_URL
        tab.title = if (tab.isIncognito) "Incognito Tab" else "New Tab"
        tab.thumbnail = null
        tab.favicon = null
        tab.resetBlocked()
        activateCurrentTab(initialLoad = false)
    }

    private fun clearTabScriptsAndMedia(tabId: String) {
        removeYoutubeScriptHandler(tabId)
        tabYoutubeScriptEnabled.remove(tabId)
        polyfillScriptHandlers.remove(tabId)?.let { handler ->
            runCatching { handler.remove() }
        }
        privacyScriptHandlers.remove(tabId)?.let { handler ->
            runCatching { handler.remove() }
        }
        tabPrivacySignature.remove(tabId)
        incognitoTabSeeds.remove(tabId)
        if (mediaPlayingTabId == tabId) {
            isMediaPlaying = false
            mediaPlayingTabId = null
            if (::mediaSessionManager.isInitialized) {
                mediaSessionManager.clear()
            } else {
                HeliumNotificationHelper.cancelMediaNotification(this)
            }
        }
    }

    private fun submitOmnibox(rawInput: String) {
        closeOmniboxPanel()
        when (val target = app.services.resolveInput(rawInput)) {
            is NavigationTarget.NewTabHome -> {
                val tab = app.tabManager.getActiveTab() ?: return
                returnTabToHomePage(tab)
            }
            is NavigationTarget.WebUrl -> {
                if (target.appliedBang != null) {
                    Toast.makeText(this, "${target.appliedBang.trigger} → ${target.appliedBang.name}", Toast.LENGTH_SHORT).show()
                }
                navigateCurrentTab(target.url)
            }
        }
    }

    private fun navigateCurrentTab(rawUrl: String) {
        val cleanUrl = if (isAuthFlowUrl(rawUrl)) rawUrl else app.services.stripTrackingParams(rawUrl)
        val tab = app.tabManager.getActiveTab() ?: return
        errorTabMessages.remove(tab.id)
        tab.isHomePage = false
        tab.url = cleanUrl
        tab.resetBlocked()
        showWebViewForTab(tab, restoreIfAvailable = false)
        app.tabManager.activeWebView?.loadUrl(cleanUrl)
        syncToolbarWithTab(tab)
    }

    private fun openNewTab(url: String, isIncognito: Boolean, groupName: String = if (isIncognito) "Incognito" else "Main") {
        captureActiveTabThumbnail()
        app.tabManager.createTab(
            url = url,
            isIncognito = isIncognito,
            groupName = groupName,
            defaultZoom = app.prefs.zoomPercent
        )
        activateCurrentTab(initialLoad = true)
    }

    private fun activateCurrentTab(initialLoad: Boolean) {
        val tab = app.tabManager.getActiveTab() ?: return
        hideInactiveWebViews(tab.id)
        if (tab.isHomePage) {
            binding.webViewSlot.visibility = View.GONE
            binding.webErrorState.visibility = View.GONE
            binding.newTabHomeInclude.newTabHomeRoot.visibility = View.VISIBLE
            binding.pageProgressBar.visibility = View.GONE
            refreshHomeView()
        } else {
            showWebViewForTab(tab, restoreIfAvailable = initialLoad)
            val errMsg = errorTabMessages[tab.id]
            if (errMsg != null) {
                binding.tvErrorMessage.text = errMsg
                binding.webErrorState.visibility = View.VISIBLE
            } else {
                binding.webErrorState.visibility = View.GONE
            }
            binding.pageProgressBar.visibility = if (loadingTabIds.contains(tab.id)) View.VISIBLE else View.GONE
        }
        syncToolbarWithTab(tab)
    }

    private fun hideInactiveWebViews(activeId: String) {
        for ((t, wv) in app.tabManager.getAllWebViews()) {
            wv.visibility = if (t.id == activeId) View.VISIBLE else View.GONE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWebViewForTab(tab: BrowserTab, restoreIfAvailable: Boolean) {
        binding.newTabHomeInclude.newTabHomeRoot.visibility = View.GONE
        binding.webViewSlot.visibility = View.VISIBLE
        hideInactiveWebViews(tab.id)

        val existing = app.tabManager.getWebView(tab.id)
        if (existing != null) {
            if (existing.parent == null) {
                binding.webViewSlot.addView(
                    existing,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            existing.visibility = View.VISIBLE
            existing.bringToFront()
            applyWebSettings(existing, tab)
            if (restoreIfAvailable && !tab.isHomePage && existing.url.isNullOrEmpty()) {
                existing.loadUrl(tab.url)
            }
            return
        }

        val webView = createConfiguredWebView(tab)
        app.tabManager.attachWebView(tab.id, webView)
        binding.webViewSlot.addView(
            webView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        webView.visibility = View.VISIBLE
        webView.bringToFront()
        if (restoreIfAvailable && !tab.isHomePage) {
            webView.loadUrl(tab.url)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(tab: BrowserTab): WebView {
        val webView = WebView(this)
        if (defaultMobileUserAgent.isEmpty()) {
            // Strip "; wv" token so Google OAuth / SSO providers don't block sign-in with 403 disallowed_useragent
            defaultMobileUserAgent = webView.settings.userAgentString.replace(Regex(";\\s*wv"), "")
        }
        webView.isLongClickable = true
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.overScrollMode = View.OVER_SCROLL_ALWAYS
        webView.isVerticalScrollBarEnabled = true
        webView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (app.tabManager.activeTabId == tab.id) {
                updateToolbarElevationForScroll(scrollY)
            }
        }
        applyWebSettings(webView, tab)
        attachPolyfillBridges(webView, tab)
        syncYoutubeDocumentStartScript(tab.id, webView)
        syncPolyfillDocumentStartScript(tab.id, webView)
        syncPrivacyDocumentStartScript(tab, webView)

        webView.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            val current = if (numberOfMatches == 0) 0 else activeMatchOrdinal + 1
            binding.tvFindCount.text = "$current/$numberOfMatches"
        }

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (UserscriptManager.isUserscriptUrl(url)) {
                promptInstallUserscript(url)
            } else {
                enqueueSystemDownload(url, userAgent, contentDisposition, mimetype)
            }
        })

        webView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                lastTouchX = event.x
                lastTouchY = event.y
            }
            false
        }

        // Only intercept long-press for actual images/links; let WebView handle text selection, copy & paste natively
        webView.setOnLongClickListener { v ->
            val targetWebView = v as? WebView ?: return@setOnLongClickListener false
            val hit = targetWebView.hitTestResult
            when (hit.type) {
                WebView.HitTestResult.IMAGE_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    inspectElementAndShowContextMenu(targetWebView, lastTouchX, lastTouchY)
                    true
                }
                else -> false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (app.tabManager.activeTabId != tab.id) return
                val bar = binding.pageProgressBar
                if (newProgress in 1..99) {
                    bar.animate().cancel()
                    bar.alpha = 1f
                    bar.visibility = View.VISIBLE
                    bar.setProgressCompat(newProgress, true)
                } else if (bar.visibility == View.VISIBLE) {
                    bar.setProgressCompat(100, true)
                    bar.animate()
                        .alpha(0f)
                        .setStartDelay(100L)
                        .setDuration(220L)
                        .withEndAction {
                            bar.visibility = View.GONE
                            bar.alpha = 1f
                        }
                        .start()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank() && !tab.isHomePage) {
                    tab.title = title
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null && !tab.isHomePage) {
                    tab.favicon = icon
                    if (!tab.isIncognito) {
                        val targetUrl = view?.url ?: tab.url
                        lifecycleScope.launch(Dispatchers.IO) {
                            app.faviconStore.saveFavicon(targetUrl, icon)
                        }
                    }
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customFullscreenView = view
                customViewCallback = callback
                binding.rootContainer.visibility = View.GONE
                binding.fullscreenContainer.visibility = View.VISIBLE
                binding.fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }

            override fun onHideCustomView() {
                exitFullscreenVideo()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                if (!isAlive()) return false
                captureActiveTabThumbnail()
                val popupTab = app.tabManager.createTab(
                    url = "about:blank",
                    isIncognito = tab.isIncognito,
                    groupName = tab.groupName,
                    defaultZoom = app.prefs.zoomPercent,
                    parentTabId = tab.id,
                    isPopup = true
                )
                val popupWebView = createConfiguredWebView(popupTab)
                app.tabManager.attachWebView(popupTab.id, popupWebView)
                binding.webViewSlot.addView(
                    popupWebView,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                activateCurrentTab(initialLoad = false)
                transport.webView = popupWebView
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                val target = window ?: return
                runOnUiThread {
                    val closingTab = app.tabManager.findTabByWebView(target) ?: return@runOnUiThread
                    clearTabScriptsAndMedia(closingTab.id)
                    loadingTabIds.remove(closingTab.id)
                    errorTabMessages.remove(closingTab.id)
                    app.tabManager.closeTab(
                        tabId = closingTab.id,
                        detachFromParent = { wv -> binding.webViewSlot.removeView(wv) },
                        defaultZoom = app.prefs.zoomPercent
                    )
                    activateCurrentTab(initialLoad = false)
                }
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (!isAlive()) {
                    result?.cancel()
                    return true
                }
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(app.services.formatCleanDomain(url).ifBlank { "Page message" })
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (!isAlive()) {
                    result?.cancel()
                    return true
                }
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(app.services.formatCleanDomain(url).ifBlank { "Confirm" })
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (!isAlive()) {
                    result?.cancel()
                    return true
                }
                val container = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    val p = (20 * resources.displayMetrics.density).toInt()
                    setPadding(p, p / 2, p, 0)
                }
                val input = EditText(this@MainActivity).apply {
                    setText(defaultValue ?: "")
                    setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary))
                }
                container.addView(input)
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(app.services.formatCleanDomain(url).ifBlank { "Prompt" })
                    .setMessage(message ?: "")
                    .setView(container)
                    .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    if (!isAlive()) {
                        request.deny()
                    } else {
                        handleSitePermissionRequest(request)
                    }
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (origin.isNullOrBlank() || callback == null) {
                    callback?.invoke(origin, false, false)
                    return
                }
                runOnUiThread {
                    if (!isAlive()) {
                        callback.invoke(origin, false, false)
                    } else {
                        handleGeolocationRequest(origin, callback)
                    }
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return null
                val pageUrl = tab.url
                val referer = request.requestHeaders?.get("Referer")
                    ?: request.requestHeaders?.get("referer")
                val decision = app.blockEngine.shouldBlock(
                    requestUrl = reqUrl,
                    pageUrl = pageUrl,
                    isMainFrame = request.isForMainFrame,
                    refererUrl = referer
                )
                if (decision.blocked) {
                    tab.recordBlocked("[${decision.reason}] ${decision.matchedRule}")
                    runOnUiThread {
                        if (app.tabManager.activeTabId == tab.id) {
                            updateBlockBadge(tab)
                        }
                    }
                    return app.blockEngine.emptyBlockedResponse(reqUrl, pageUrl)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (request.isForMainFrame && UserscriptManager.isUserscriptUrl(url)) {
                        promptInstallUserscript(url)
                        return true
                    }
                    if (request.isForMainFrame && !request.isRedirect && !isAuthFlowUrl(url)) {
                        val stripped = app.services.stripTrackingParams(url)
                        if (stripped != url) {
                            view?.loadUrl(stripped)
                            return true
                        }
                    }
                    return false
                }
                if (url.startsWith("about:", ignoreCase = true) ||
                    url.startsWith("blob:", ignoreCase = true) ||
                    url.startsWith("data:", ignoreCase = true)
                ) {
                    return false
                }
                if (url.startsWith("intent://", ignoreCase = true)) {
                    runCatching {
                        val parsed = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                        val fallback = parsed.getStringExtra("browser_fallback_url")
                        if (parsed.resolveActivity(packageManager) != null) {
                            startActivity(parsed)
                        } else if (!fallback.isNullOrBlank()) {
                            view?.loadUrl(fallback)
                        }
                    }
                    return true
                }
                // External app scheme (mailto:, tel:, etc.)
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true) return
                val code = error?.errorCode ?: return
                if (code == WebViewClient.ERROR_UNSUPPORTED_SCHEME || code == WebViewClient.ERROR_UNKNOWN) return
                val host = app.services.formatCleanDomain(request.url?.toString()).ifBlank { "this site" }
                val desc = error.description?.toString()?.takeIf { it.isNotBlank() } ?: "Connection error"
                val message = "$host • $desc"
                errorTabMessages[tab.id] = message
                runOnUiThread {
                    if (isAlive() && app.tabManager.activeTabId == tab.id && !tab.isHomePage) {
                        binding.tvErrorMessage.text = message
                        binding.webErrorState.visibility = View.VISIBLE
                    }
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Always cancel invalid TLS handshakes (strict security, never proceed)
                handler?.cancel()
                val errorUrl = error?.url?.trim().orEmpty()
                val pageUrl = view?.url?.trim().orEmpty().ifBlank { tab.url }
                val errorHost = LanGuard.extractHost(errorUrl)?.removePrefix("www.")
                val pageHost = LanGuard.extractHost(pageUrl)?.removePrefix("www.")
                val isMainFrameSslError = !errorHost.isNullOrBlank() &&
                    (errorUrl == pageUrl || errorHost == pageHost)
                if (!isMainFrameSslError) return

                val reason = when (error?.primaryError) {
                    SslError.SSL_IDMISMATCH -> "Certificate host mismatch"
                    SslError.SSL_UNTRUSTED -> "Untrusted certificate authority"
                    SslError.SSL_EXPIRED -> "Certificate expired"
                    SslError.SSL_NOTYETVALID -> "Certificate not yet valid"
                    SslError.SSL_DATE_INVALID -> "Certificate date invalid"
                    else -> "Invalid SSL certificate"
                }
                val displayHost = app.services.formatCleanDomain(errorUrl).ifBlank { errorHost }
                val message = "$displayHost • $reason"
                errorTabMessages[tab.id] = message
                val now = System.currentTimeMillis()
                val shouldToast = now - lastSslToastMs > 5000L
                if (shouldToast) lastSslToastMs = now
                runOnUiThread {
                    if (isAlive() && app.tabManager.activeTabId == tab.id && !tab.isHomePage) {
                        binding.tvErrorMessage.text = message
                        binding.webErrorState.visibility = View.VISIBLE
                        if (shouldToast) {
                            Toast.makeText(
                                this@MainActivity,
                                "Blocked insecure SSL connection",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    clearTabScriptsAndMedia(tab.id)
                    loadingTabIds.remove(tab.id)
                    errorTabMessages.remove(tab.id)
                    app.tabManager.discardWebView(tab.id) { wv -> binding.webViewSlot.removeView(wv) }
                    if (app.tabManager.activeTabId == tab.id) {
                        Toast.makeText(
                            this@MainActivity,
                            "Page renderer restarted after memory pressure",
                            Toast.LENGTH_SHORT
                        ).show()
                        activateCurrentTab(initialLoad = true)
                    }
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                errorTabMessages.remove(tab.id)
                if (!url.isNullOrBlank() && !tab.isHomePage) {
                    tab.url = url
                    tab.resetBlocked()
                }
                loadingTabIds.add(tab.id)
                if (app.tabManager.activeTabId == tab.id) {
                    binding.webErrorState.visibility = View.GONE
                    binding.pageProgressBar.animate().cancel()
                    binding.pageProgressBar.alpha = 1f
                    binding.pageProgressBar.visibility = View.VISIBLE
                    binding.pageProgressBar.setProgressCompat(8, false)
                    syncToolbarWithTab(tab)
                }
                injectPagePrivacyScripts(view, url)
                injectUserscripts(view, url, documentStart = true)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank() && !tab.isHomePage) {
                    tab.url = url
                    injectPagePrivacyScripts(view, url)
                    if (app.tabManager.activeTabId == tab.id) {
                        syncToolbarWithTab(tab)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loadingTabIds.remove(tab.id)
                if (!url.isNullOrBlank() && !tab.isHomePage) {
                    tab.url = url
                    tab.title = view?.title?.takeIf { it.isNotBlank() } ?: tab.title
                    if (!tab.isIncognito) {
                        app.database.addHistory(tab.title, url)
                    }
                    injectPagePrivacyScripts(view, url)
                    injectUserscripts(view, url, documentStart = false)
                }
                if (app.tabManager.activeTabId == tab.id) {
                    if (!errorTabMessages.containsKey(tab.id)) {
                        binding.webErrorState.visibility = View.GONE
                    }
                    syncToolbarWithTab(tab)
                }
            }
        }

        return webView
    }

    private fun injectPagePrivacyScripts(view: WebView?, url: String?) {
        if (view == null || url.isNullOrBlank()) return
        val host = LanGuard.extractHost(url)
        val hasDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (!hasDocStart) {
            val tab = app.tabManager.findTabByWebView(view)
            if (app.prefs.fingerprintProtectionEnabled && (host == null || !app.blockEngine.isSiteDisabled(host))) {
                val seed = tab?.takeIf { it.isIncognito }?.let { t ->
                    incognitoTabSeeds.getOrPut(t.id) {
                        kotlin.math.abs(java.util.UUID.randomUUID().hashCode()).coerceAtLeast(1)
                    }
                }
                view.evaluateJavascript(
                    app.fingerprintShield.buildScript(
                        seedOverride = seed,
                        isDesktopMode = tab?.isDesktopMode == true,
                        disabledHosts = app.blockEngine.getDisabledSitesSnapshot(),
                        bypassHosts = app.blockEngine.getEssentialAuthHosts()
                    ),
                    null
                )
            }
            if (app.blockEngine.globalEnabled && (host == null || !app.blockEngine.isSiteDisabled(host))) {
                view.evaluateJavascript(app.blockEngine.buildAdTrackerStubScript(), null)
            }
        }
        view.evaluateJavascript(WebPolyfills.NOTIFICATION_POLYFILL_SCRIPT, null)
        view.evaluateJavascript(WebPolyfills.MEDIA_TRACKER_SCRIPT, null)
        app.blockEngine.buildCosmeticCssScript(host)?.let { cssJs ->
            view.evaluateJavascript(cssJs, null)
        }
        app.blockEngine.buildYoutubeAdblockScript(host)?.let { ytJs ->
            view.evaluateJavascript(ytJs, null)
        }
    }

    private fun attachPolyfillBridges(webView: WebView, tab: BrowserTab) {
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun getPermission(rawOrigin: String?): String {
                if (!app.prefs.siteNotificationsEnabled) return "denied"
                val origin = sanitizeHttpOrigin(rawOrigin) ?: return "default"
                return when (app.sitePermissions.getDecision(origin, SitePermissionType.NOTIFICATIONS)) {
                    PermissionDecision.ALLOW -> "granted"
                    PermissionDecision.DENY -> "denied"
                    PermissionDecision.ASK -> "default"
                }
            }

            @JavascriptInterface
            fun requestPermission(rawOrigin: String?, rawReqId: String?) {
                val reqId = rawReqId?.filter { it.isDigit() }?.take(12).orEmpty()
                if (reqId.isEmpty()) return
                runOnUiThread {
                    val resolve = { state: String ->
                        webView.evaluateJavascript(
                            "window.__heliumResolveNotifyPerm && window.__heliumResolveNotifyPerm('$reqId','$state');",
                            null
                        )
                    }
                    if (!app.prefs.siteNotificationsEnabled) {
                        resolve("denied")
                        return@runOnUiThread
                    }
                    val origin = sanitizeHttpOrigin(rawOrigin)
                    if (origin == null) {
                        resolve("denied")
                        return@runOnUiThread
                    }
                    val host = app.services.formatCleanDomain(origin).ifBlank { origin }
                    when (app.sitePermissions.getDecision(origin, SitePermissionType.NOTIFICATIONS)) {
                        PermissionDecision.ALLOW -> {
                            ensureNotificationPermission { granted ->
                                resolve(if (granted) "granted" else "denied")
                            }
                        }
                        PermissionDecision.DENY -> resolve("denied")
                        PermissionDecision.ASK -> {
                            if (!isAlive()) {
                                resolve("default")
                                return@runOnUiThread
                            }
                            MaterialAlertDialogBuilder(this@MainActivity)
                                .setTitle("$host wants to send notifications")
                                .setMessage("Allow notifications from $host?")
                                .setPositiveButton("Allow") { _, _ ->
                                    app.sitePermissions.setDecision(
                                        origin,
                                        SitePermissionType.NOTIFICATIONS,
                                        PermissionDecision.ALLOW
                                    )
                                    ensureNotificationPermission { granted ->
                                        resolve(if (granted) "granted" else "denied")
                                    }
                                }
                                .setNegativeButton("Block") { _, _ ->
                                    app.sitePermissions.setDecision(
                                        origin,
                                        SitePermissionType.NOTIFICATIONS,
                                        PermissionDecision.DENY
                                    )
                                    resolve("denied")
                                }
                                .setOnCancelListener { resolve("default") }
                                .show()
                        }
                    }
                }
            }

            @JavascriptInterface
            fun showNotification(rawOrigin: String?, title: String?, body: String?, targetUrl: String?) {
                if (!app.prefs.siteNotificationsEnabled) return
                val origin = sanitizeHttpOrigin(rawOrigin) ?: return
                if (app.sitePermissions.getDecision(origin, SitePermissionType.NOTIFICATIONS) != PermissionDecision.ALLOW) {
                    return
                }
                val safeUrl = targetUrl?.takeIf {
                    it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
                } ?: origin
                val host = app.services.formatCleanDomain(origin).ifBlank { origin }
                runOnUiThread {
                    HeliumNotificationHelper.showSiteNotification(
                        context = this@MainActivity,
                        originHost = host,
                        title = title?.take(120).orEmpty(),
                        body = body?.take(500).orEmpty(),
                        targetUrl = safeUrl
                    )
                }
            }
        }, WebPolyfills.NOTIFICATION_JS_INTERFACE)

        webView.addJavascriptInterface(object {
            private fun dispatchMediaUpdate(
                title: String?,
                artist: String?,
                album: String?,
                artworkCandidates: List<String>,
                playing: Boolean,
                durationMs: Long,
                positionMs: Long,
                playbackRate: Float
            ) {
                runOnUiThread {
                    val safeTitle = title?.take(140)?.trim().orEmpty()
                    val safeArtist = artist?.take(120)?.trim().orEmpty()
                    val safeAlbum = album?.take(120)?.trim().orEmpty()
                    if (playing) {
                        isMediaPlaying = true
                        mediaPlayingTabId = tab.id
                        lastMediaTitle = safeTitle.ifBlank { tab.title }
                        lastMediaArtist = safeArtist.ifBlank { app.services.formatCleanDomain(tab.url) }
                        if (::mediaSessionManager.isInitialized) {
                            mediaSessionManager.update(
                                MediaPlaybackInfo(
                                    title = lastMediaTitle,
                                    artist = lastMediaArtist,
                                    album = safeAlbum.ifBlank { app.services.formatCleanDomain(tab.url) },
                                    artworkCandidates = artworkCandidates,
                                    pageUrl = tab.url,
                                    isPlaying = true,
                                    durationMs = durationMs,
                                    positionMs = positionMs,
                                    playbackRate = playbackRate,
                                    fallbackFavicon = tab.favicon
                                )
                            )
                        }
                    } else if (mediaPlayingTabId == tab.id) {
                        isMediaPlaying = false
                        val shownTitle = safeTitle.ifBlank { lastMediaTitle.ifBlank { tab.title } }
                        val shownArtist = safeArtist.ifBlank { lastMediaArtist }
                        if (::mediaSessionManager.isInitialized) {
                            mediaSessionManager.update(
                                MediaPlaybackInfo(
                                    title = shownTitle,
                                    artist = shownArtist,
                                    album = safeAlbum.ifBlank { app.services.formatCleanDomain(tab.url) },
                                    artworkCandidates = artworkCandidates,
                                    pageUrl = tab.url,
                                    isPlaying = false,
                                    durationMs = durationMs,
                                    positionMs = positionMs,
                                    playbackRate = playbackRate,
                                    fallbackFavicon = tab.favicon
                                )
                            )
                        }
                    }
                }
            }

            @JavascriptInterface
            fun onMediaMetadataJson(
                title: String?,
                artist: String?,
                album: String?,
                artworkUrlsJson: String?,
                playing: Boolean,
                durationMs: Long,
                positionMs: Long,
                playbackRate: Float
            ) {
                val list = runCatching {
                    val arr = org.json.JSONArray(artworkUrlsJson ?: "[]")
                    buildList {
                        for (i in 0 until arr.length()) {
                            val u = arr.optString(i)?.trim().orEmpty()
                            if (u.isNotEmpty()) add(u)
                        }
                    }
                }.getOrDefault(emptyList())
                dispatchMediaUpdate(title, artist, album, list, playing, durationMs, positionMs, playbackRate)
            }

            @JavascriptInterface
            fun onMediaMetadataChanged(
                title: String?,
                artist: String?,
                album: String?,
                artworkUrl: String?,
                playing: Boolean,
                durationMs: Long,
                positionMs: Long,
                playbackRate: Float
            ) {
                val list = if (artworkUrl.isNullOrBlank()) emptyList() else listOf(artworkUrl)
                dispatchMediaUpdate(title, artist, album, list, playing, durationMs, positionMs, playbackRate)
            }

            @JavascriptInterface
            fun onMediaStateChanged(title: String?, artist: String?, playing: Boolean) {
                dispatchMediaUpdate(title, artist, "", emptyList(), playing, -1L, 0L, 1f)
            }
        }, WebPolyfills.MEDIA_JS_INTERFACE)

        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun shouldBlockUrl(rawUrl: String?, rawPageUrl: String?): Boolean {
                val url = rawUrl?.trim() ?: return false
                if (url.length > 2048) return false
                if (!url.startsWith("http://", ignoreCase = true) &&
                    !url.startsWith("https://", ignoreCase = true)
                ) {
                    return false
                }
                val pageUrl = rawPageUrl?.take(2048)?.takeIf { it.isNotBlank() } ?: tab.url
                val decision = app.blockEngine.shouldBlock(
                    requestUrl = url,
                    pageUrl = pageUrl,
                    isMainFrame = false,
                    refererUrl = pageUrl
                )
                if (decision.blocked) {
                    tab.recordBlocked("[${decision.reason}] ${decision.matchedRule}")
                    runOnUiThread {
                        if (app.tabManager.activeTabId == tab.id) {
                            updateBlockBadge(tab)
                        }
                    }
                }
                return decision.blocked
            }
        }, com.example.adblock.HeliumBlockEngine.BLOCK_JS_INTERFACE)
    }

    private fun sanitizeHttpOrigin(rawOrigin: String?): String? {
        if (rawOrigin.isNullOrBlank()) return null
        return runCatching {
            val uri = Uri.parse(rawOrigin.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.lowercase() ?: return null
            if (host.isEmpty()) return null
            "$scheme://$host" + if (uri.port != -1) ":${uri.port}" else ""
        }.getOrNull()
    }

    private fun syncPolyfillDocumentStartScript(tabId: String, webView: WebView) {
        polyfillScriptHandlers.remove(tabId)?.let { runCatching { it.remove() } }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val combined = WebPolyfills.NOTIFICATION_POLYFILL_SCRIPT + "\n;\n" + WebPolyfills.MEDIA_TRACKER_SCRIPT
        runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, combined, setOf("*"))
        }.getOrNull()?.let { handler ->
            polyfillScriptHandlers[tabId] = handler
        }
    }

    private fun syncPrivacyDocumentStartScript(tab: BrowserTab, webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val fpEnabled = app.prefs.fingerprintProtectionEnabled
        val blockEnabled = app.blockEngine.globalEnabled
        val disabledHosts = app.blockEngine.getDisabledSitesSnapshot()
        val seed = if (tab.isIncognito) {
            incognitoTabSeeds.getOrPut(tab.id) {
                kotlin.math.abs(java.util.UUID.randomUUID().hashCode()).coerceAtLeast(1)
            }
        } else {
            app.fingerprintShield.sessionSeed
        }
        val sig = "$fpEnabled|$blockEnabled|$seed|${tab.isDesktopMode}|${disabledHosts.sorted().joinToString(",")}"
        if (tabPrivacySignature[tab.id] == sig) return

        privacyScriptHandlers.remove(tab.id)?.let { runCatching { it.remove() } }
        tabPrivacySignature[tab.id] = sig

        val scripts = ArrayList<String>(2)
        if (fpEnabled) {
            scripts.add(
                app.fingerprintShield.buildScript(
                    seedOverride = seed,
                    isDesktopMode = tab.isDesktopMode,
                    disabledHosts = disabledHosts,
                    bypassHosts = app.blockEngine.getEssentialAuthHosts()
                )
            )
        }
        if (blockEnabled) {
            scripts.add(app.blockEngine.buildAdTrackerStubScript(disabledHosts))
        }
        if (scripts.isEmpty()) return
        val combined = scripts.joinToString("\n;\n")
        runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, combined, setOf("*"))
        }.getOrNull()?.let { handler ->
            privacyScriptHandlers[tab.id] = handler
        }
    }

    private fun injectUserscripts(view: WebView?, url: String?, documentStart: Boolean) {
        if (view == null || url.isNullOrBlank()) return
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return
        val scripts = app.database.getMatchingEnabledUserscripts(url, documentStart = documentStart)
        for (script in scripts) {
            val wrapped = UserscriptManager.wrapWithGmShim(
                scriptId = script.id,
                scriptName = script.name,
                scriptVersion = script.version,
                code = script.code
            )
            view.evaluateJavascript(wrapped, null)
        }
    }

    private fun promptInstallUserscript(url: String) {
        val domain = app.services.formatCleanDomain(url).ifBlank { url }
        MaterialAlertDialogBuilder(this)
            .setTitle("Install Userscript?")
            .setMessage("Download and install Greasemonkey / GreasyFork script from $domain?\n\nOnly install scripts from sources you trust.")
            .setPositiveButton("Install") { _, _ ->
                lifecycleScope.launch {
                    Toast.makeText(this@MainActivity, "Downloading userscript…", Toast.LENGTH_SHORT).show()
                    val result = UserscriptManager.downloadUserscript(url)
                    result.onSuccess { parsed ->
                        app.database.addUserscript(
                            name = parsed.name,
                            matchPattern = parsed.matchPatterns.joinToString("\n"),
                            code = parsed.code,
                            version = parsed.version,
                            description = parsed.description,
                            runAt = parsed.runAt,
                            sourceUrl = parsed.sourceUrl
                        )
                        Toast.makeText(
                            this@MainActivity,
                            "Installed '${parsed.name}' v${parsed.version}",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this@MainActivity,
                            "Failed to install script: ${err.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun removeYoutubeScriptHandler(tabId: String) {
        youtubeScriptHandlers.remove(tabId)?.let { handler ->
            runCatching { handler.remove() }
        }
    }

    private fun syncYoutubeDocumentStartScript(tabId: String, webView: WebView) {
        val shouldEnable = app.blockEngine.globalEnabled && !app.blockEngine.isSiteDisabled("youtube.com")
        if (tabYoutubeScriptEnabled[tabId] == shouldEnable) return
        removeYoutubeScriptHandler(tabId)
        tabYoutubeScriptEnabled[tabId] = shouldEnable
        if (!shouldEnable) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val script = app.blockEngine.buildYoutubeAdblockScript(null) ?: return
        runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, script, YOUTUBE_ORIGIN_RULES)
        }.getOrNull()?.let { handler ->
            youtubeScriptHandlers[tabId] = handler
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun applyWebSettings(webView: WebView, tab: BrowserTab) {
        val desiredJs = app.prefs.javascriptEnabled
        val desiredDb = !tab.isIncognito
        val desiredUa = if (tab.isDesktopMode) DESKTOP_USER_AGENT else defaultMobileUserAgent
        webView.settings.apply {
            if (javaScriptEnabled != desiredJs) javaScriptEnabled = desiredJs
            if (!domStorageEnabled) domStorageEnabled = true
            if (databaseEnabled != desiredDb) databaseEnabled = desiredDb
            setGeolocationEnabled(true)
            if (mediaPlaybackRequiresUserGesture) mediaPlaybackRequiresUserGesture = false
            if (allowFileAccess) allowFileAccess = false
            if (allowFileAccessFromFileURLs) allowFileAccessFromFileURLs = false
            if (allowUniversalAccessFromFileURLs) allowUniversalAccessFromFileURLs = false
            if (!builtInZoomControls) builtInZoomControls = true
            if (displayZoomControls) displayZoomControls = false
            if (textZoom != tab.zoomPercent) textZoom = tab.zoomPercent
            if (!useWideViewPort) useWideViewPort = true
            if (!loadWithOverviewMode) loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            if (!javaScriptCanOpenWindowsAutomatically) javaScriptCanOpenWindowsAutomatically = true
            if (mixedContentMode != WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE) {
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            if (userAgentString != desiredUa) userAgentString = desiredUa
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            runCatching { WebSettingsCompat.setSafeBrowsingEnabled(webView.settings, true) }
        }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
        }
        // Never force algorithmic dark mode on websites — preserve original site CSS and colors
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, false)
        }
    }

    private fun isAuthFlowUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/oauth") ||
            lower.contains("/authorize") ||
            lower.contains("/auth/") ||
            lower.contains("/login") ||
            lower.contains("/signin") ||
            lower.contains("/sign-in") ||
            lower.contains("/sso") ||
            lower.contains("/callback") ||
            lower.contains("accounts.google.") ||
            lower.contains("login.microsoftonline.") ||
            lower.contains("login.live.") ||
            lower.contains("appleid.apple.com") ||
            lower.contains("auth0.com") ||
            lower.contains("clerk.accounts.") ||
            lower.contains("challenges.cloudflare.com") ||
            lower.contains("recaptcha")
    }

    private fun enqueueSystemDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?,
        suggestedFileName: String? = null,
        autoInstallIfApk: Boolean = false
    ) {
        val supported = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("data:", ignoreCase = true)
        if (!supported) {
            Toast.makeText(this, "Unsupported download URL", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !HeliumNotificationHelper.hasNotificationPermission(this) &&
            !askedNotificationPermissionOnce
        ) {
            askedNotificationPermissionOnce = true
            ensureRuntimePermissions(listOf(Manifest.permission.POST_NOTIFICATIONS)) {}
        }
        runCatching {
            val fileName = suggestedFileName?.takeIf { it.isNotBlank() }
                ?: if (url.startsWith("data:", ignoreCase = true)) {
                    "helium_media"
                } else {
                    URLUtil.guessFileName(url, contentDisposition, mimeType)
                }
            app.downloadManager.enqueue(
                url = url,
                userAgent = userAgent.ifBlank { defaultMobileUserAgent },
                contentDisposition = contentDisposition,
                mimeType = mimeType,
                suggestedFileName = suggestedFileName,
                autoInstallIfApk = autoInstallIfApk
            )
            Toast.makeText(
                this,
                if (autoInstallIfApk) "Downloading update… installer will open automatically"
                else "Downloading $fileName to ${app.prefs.downloadFolderLabel}",
                Toast.LENGTH_SHORT
            ).show()
        }.onFailure {
            Toast.makeText(this, "Download failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateToolbarElevationForScroll(scrollY: Int) {
        val shouldElevate = scrollY > 8
        if (shouldElevate == isToolbarElevated) return
        isToolbarElevated = shouldElevate
        val targetElev = (if (shouldElevate) 4f else 1f) * resources.displayMetrics.density
        binding.topToolbar.elevation = targetElev
        binding.topToolbarDivider.animate()
            .alpha(if (shouldElevate) 0.95f else 0.45f)
            .setDuration(150L)
            .start()
    }

    private fun animateTabCountChange(newCount: Int) {
        binding.tvTabCount.text = newCount.toString()
        if (lastTabCountShown != 0 && lastTabCountShown != newCount) {
            binding.tvTabCount.animate().cancel()
            binding.tvTabCount.scaleX = 0.78f
            binding.tvTabCount.scaleY = 0.78f
            binding.tvTabCount.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200L)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.8f))
                .start()
        }
        lastTabCountShown = newCount
    }

    private fun syncToolbarWithTab(tab: BrowserTab) {
        animateTabCountChange(app.tabManager.getTabCount())
        binding.incognitoStrip.visibility = if (tab.isIncognito) View.VISIBLE else View.GONE
        val currentScrollY = if (tab.isHomePage) 0 else (app.tabManager.activeWebView?.scrollY ?: 0)
        updateToolbarElevationForScroll(currentScrollY)

        binding.omniboxContainer.setBackgroundResource(
            if (tab.isIncognito) R.drawable.bg_omnibox_incognito else R.drawable.bg_omnibox_pill
        )
        val displayColor = when {
            tab.isIncognito && tab.isHomePage -> Color.parseColor("#9E9E9E")
            tab.isIncognito -> Color.parseColor("#E3E3E3")
            tab.isHomePage -> themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary)
            else -> themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary)
        }
        binding.tvOmniboxDisplay.setTextColor(displayColor)

        val isHttps = tab.url.startsWith("https://", ignoreCase = true)
        when {
            tab.isHomePage -> {
                binding.btnSecurity.setImageResource(R.drawable.ic_search)
                binding.btnSecurity.setColorFilter(
                    if (tab.isIncognito) Color.parseColor("#9E9E9E") else themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, R.color.helium_text_secondary)
                )
            }
            isHttps -> {
                binding.btnSecurity.setImageResource(R.drawable.ic_lock)
                binding.btnSecurity.setColorFilter(
                    if (tab.isIncognito) Color.parseColor("#E3E3E3") else themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary)
                )
            }
            else -> {
                binding.btnSecurity.setImageResource(R.drawable.ic_info)
                binding.btnSecurity.setColorFilter(themeColor(androidx.appcompat.R.attr.colorError, R.color.helium_http_warn))
            }
        }

        renderOmniboxUnfocused(tab)
        updateBlockBadge(tab)
    }

    private fun renderOmniboxUnfocused(tab: BrowserTab) {
        if (tab.isHomePage) {
            binding.tvOmniboxDisplay.text = getString(R.string.ntp_search_hint)
        } else {
            binding.tvOmniboxDisplay.text = app.services.formatCleanDomain(tab.url)
        }
    }

    private fun toggleCurrentBookmark() {
        val tab = app.tabManager.getActiveTab() ?: return
        if (tab.isHomePage) {
            Toast.makeText(this, "Open a webpage to bookmark it", Toast.LENGTH_SHORT).show()
            return
        }
        val added = app.database.toggleBookmark(tab.title, tab.url)
        Toast.makeText(
            this,
            if (added) "Bookmarked" else "Removed from bookmarks",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun reloadOrStopCurrentTab() {
        val tab = app.tabManager.getActiveTab() ?: return
        if (tab.isHomePage) {
            refreshHomeView()
            return
        }
        val wv = app.tabManager.activeWebView ?: return
        if (isPageLoading) {
            wv.stopLoading()
        } else {
            wv.reload()
        }
    }

    private fun updateBlockBadge(tab: BrowserTab) {
        val host = LanGuard.extractHost(tab.url)
        val shieldActive = app.blockEngine.globalEnabled && (host == null || !app.blockEngine.isSiteDisabled(host))
        binding.ivShieldIcon.clearColorFilter()
        binding.ivShieldIcon.alpha = if (shieldActive) 1f else 0.42f
    }

    private fun captureActiveTabThumbnail() {
        val tab = app.tabManager.getActiveTab() ?: return
        val wv = app.tabManager.activeWebView ?: return
        if (tab.isHomePage || wv.width <= 0 || wv.height <= 0) return
        runCatching {
            val targetW = 240
            val scale = targetW.toFloat() / wv.width.toFloat()
            val targetH = (wv.height * scale).toInt().coerceIn(160, 340)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            wv.draw(canvas)
            tab.thumbnail = bmp
        }
    }

    private fun inspectElementAndShowContextMenu(webView: WebView, touchX: Float, touchY: Float) {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val cssX = touchX / density
        val cssY = touchY / density
        val js = """
            (function() {
              try {
                var el = document.elementFromPoint($cssX, $cssY);
                if (!el) return JSON.stringify({kind:'none'});
                var linkEl = el.closest ? el.closest('a[href]') : null;
                var href = linkEl ? (linkEl.href || '') : '';
                var video = el.closest ? el.closest('video') : null;
                if (video) {
                  var vSrc = video.currentSrc || video.src || '';
                  if (!vSrc) {
                    var vs = video.querySelector('source[src]');
                    if (vs) vSrc = vs.src || '';
                  }
                  return JSON.stringify({kind:'video', src:vSrc || video.poster || '', href:href, title:video.title || ''});
                }
                var audio = el.closest ? el.closest('audio') : null;
                if (audio) {
                  var aSrc = audio.currentSrc || audio.src || '';
                  if (!aSrc) {
                    var as = audio.querySelector('source[src]');
                    if (as) aSrc = as.src || '';
                  }
                  return JSON.stringify({kind:'audio', src:aSrc, href:href, title:audio.title || ''});
                }
                var img = el.tagName === 'IMG' ? el : (el.closest ? el.closest('img') : null);
                if (img) {
                  var iSrc = img.currentSrc || img.src || '';
                  return JSON.stringify({kind:'image', src:iSrc, href:href, title:img.alt || ''});
                }
                if (href) {
                  return JSON.stringify({kind:'link', src:'', href:href, title:(linkEl.innerText || '').trim().slice(0,80)});
                }
                return JSON.stringify({kind:'none'});
              } catch(e) {
                return JSON.stringify({kind:'none'});
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { rawResult ->
            runOnUiThread {
                if (!isAlive()) return@runOnUiThread
                val parsed = runCatching {
                    val unquoted = if (!rawResult.isNullOrBlank() && rawResult != "null") {
                        org.json.JSONTokener(rawResult).nextValue()?.toString()
                    } else {
                        null
                    }
                    if (unquoted.isNullOrBlank()) null else JSONObject(unquoted)
                }.getOrNull()

                var kind = parsed?.optString("kind").orEmpty()
                var src = parsed?.optString("src").orEmpty()
                var href = parsed?.optString("href").orEmpty()
                val title = parsed?.optString("title").orEmpty()

                // Fallback to HitTestResult when JS cannot inspect (e.g., cross-origin frame or image)
                if (kind.isBlank() || kind == "none") {
                    val hit = webView.hitTestResult
                    val extra = hit.extra.orEmpty()
                    when (hit.type) {
                        WebView.HitTestResult.IMAGE_TYPE -> {
                            kind = "image"; src = extra
                        }
                        WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                            kind = "image"; src = extra
                        }
                        WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                            kind = "link"; href = extra
                        }
                    }
                }

                when (kind) {
                    "image" -> if (src.isNotBlank()) showMediaContextDialog("Image", src, href, title, "image/*")
                    "video" -> if (src.isNotBlank()) showMediaContextDialog("Video", src, href, title, "video/*")
                    "audio" -> if (src.isNotBlank()) showMediaContextDialog("Audio", src, href, title, "audio/*")
                    "link" -> if (href.startsWith("http://") || href.startsWith("https://")) showLinkContextDialog(href)
                }
            }
        }
    }

    private fun showMediaContextDialog(
        kindLabel: String,
        mediaUrl: String,
        linkUrl: String,
        title: String,
        fallbackMime: String
    ) {
        val header = title.takeIf { it.isNotBlank() }
            ?: app.services.formatCleanDomain(mediaUrl).ifBlank { kindLabel }
        val isHttp = mediaUrl.startsWith("http://", ignoreCase = true) ||
            mediaUrl.startsWith("https://", ignoreCase = true)
        val isDownloadable = isHttp || mediaUrl.startsWith("data:", ignoreCase = true)

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (isHttp) {
            actions.add("Open ${kindLabel.lowercase()} in new tab" to { openNewTab(mediaUrl, isIncognito = false) })
            if (kindLabel == "Image") {
                actions.add("Open image in Incognito tab" to { openNewTab(mediaUrl, isIncognito = true) })
            }
        }
        if (isDownloadable) {
            actions.add("Download ${kindLabel.lowercase()}" to {
                enqueueSystemDownload(mediaUrl, defaultMobileUserAgent, null, fallbackMime)
            })
        }
        actions.add("Copy ${kindLabel.lowercase()} address" to {
            copyToClipboard(mediaUrl, "$kindLabel address copied")
        })
        if (isHttp) {
            actions.add("Share ${kindLabel.lowercase()}" to {
                shareText(mediaUrl, "Share ${kindLabel.lowercase()}")
            })
        }
        if (linkUrl.startsWith("http://", ignoreCase = true) || linkUrl.startsWith("https://", ignoreCase = true)) {
            actions.add("Open link in new tab" to { openNewTab(linkUrl, isIncognito = false) })
            actions.add("Copy link address" to { copyToClipboard(linkUrl, "Link copied") })
        }

        val labels = actions.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("$kindLabel • $header")
            .setItems(labels) { _, which -> actions[which].second.invoke() }
            .show()
    }

    private fun showLinkContextDialog(url: String) {
        val domain = app.services.formatCleanDomain(url).ifBlank { url }
        val options = arrayOf(
            "Open in new tab",
            "Open in Incognito tab",
            "Download link",
            "Copy link address",
            "Share link"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(domain)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openNewTab(url, isIncognito = false)
                    1 -> openNewTab(url, isIncognito = true)
                    2 -> {
                        if (UserscriptManager.isUserscriptUrl(url)) {
                            promptInstallUserscript(url)
                        } else {
                            enqueueSystemDownload(url, defaultMobileUserAgent, null, null)
                        }
                    }
                    3 -> copyToClipboard(url, "Link copied")
                    4 -> shareText(url, "Share link")
                }
            }
            .show()
    }

    private fun copyToClipboard(text: String, toastMessage: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("URL", text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun shareText(text: String, chooserTitle: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(shareIntent, chooserTitle))
    }

    private fun handleSitePermissionRequest(request: PermissionRequest) {
        val origin = request.origin?.toString().orEmpty()
        val host = app.services.formatCleanDomain(origin).ifBlank { origin }
        val requestedResources = request.resources ?: emptyArray()
        val resourceToType = mutableListOf<Pair<String, SitePermissionType>>()

        for (res in requestedResources) {
            when (res) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    resourceToType.add(res to SitePermissionType.CAMERA)
                }
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                    resourceToType.add(res to SitePermissionType.MICROPHONE)
                }
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> {
                    resourceToType.add(res to SitePermissionType.PROTECTED_MEDIA)
                }
            }
        }
        if (resourceToType.isEmpty()) {
            request.deny()
            return
        }

        val mappedTypes = resourceToType.map { it.second }.distinct()
        val androidPerms = mutableListOf<String>()
        if (mappedTypes.contains(SitePermissionType.CAMERA)) androidPerms.add(Manifest.permission.CAMERA)
        if (mappedTypes.contains(SitePermissionType.MICROPHONE)) androidPerms.add(Manifest.permission.RECORD_AUDIO)

        val grantApprovedResources: () -> Unit = {
            val allowedResources = resourceToType.filter { (_, type) ->
                when (type) {
                    SitePermissionType.CAMERA ->
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    SitePermissionType.MICROPHONE ->
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    else -> true
                }
            }.map { it.first }.toTypedArray()

            if (allowedResources.isNotEmpty()) {
                request.grant(allowedResources)
            } else {
                request.deny()
            }
        }

        val decisions = mappedTypes.map { app.sitePermissions.getDecision(origin, it) }
        if (decisions.all { it == PermissionDecision.ALLOW }) {
            ensureRuntimePermissions(androidPerms) { _ -> grantApprovedResources() }
            return
        }
        if (decisions.any { it == PermissionDecision.DENY }) {
            request.deny()
            return
        }

        val permNames = mappedTypes.joinToString(", ") { it.label }
        MaterialAlertDialogBuilder(this)
            .setTitle("$host wants to use")
            .setMessage(permNames)
            .setPositiveButton("Allow") { _, _ ->
                mappedTypes.forEach { app.sitePermissions.setDecision(origin, it, PermissionDecision.ALLOW) }
                ensureRuntimePermissions(androidPerms) { _ -> grantApprovedResources() }
            }
            .setNegativeButton("Block") { _, _ ->
                mappedTypes.forEach { app.sitePermissions.setDecision(origin, it, PermissionDecision.DENY) }
                request.deny()
            }
            .setOnCancelListener { request.deny() }
            .show()
    }

    private fun handleGeolocationRequest(origin: String, callback: GeolocationPermissions.Callback) {
        val host = app.services.formatCleanDomain(origin).ifBlank { origin }
        val decision = app.sitePermissions.getDecision(origin, SitePermissionType.LOCATION)
        val locationPerms = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

        when (decision) {
            PermissionDecision.ALLOW -> {
                ensureLocationPermissions(locationPerms) { granted ->
                    callback.invoke(origin, granted, true)
                }
            }
            PermissionDecision.DENY -> callback.invoke(origin, false, false)
            PermissionDecision.ASK -> {
                MaterialAlertDialogBuilder(this)
                    .setTitle("$host wants your location")
                    .setMessage("Allow this site to access your device location?")
                    .setPositiveButton("Allow") { _, _ ->
                        app.sitePermissions.setDecision(origin, SitePermissionType.LOCATION, PermissionDecision.ALLOW)
                        ensureLocationPermissions(locationPerms) { granted ->
                            callback.invoke(origin, granted, true)
                        }
                    }
                    .setNegativeButton("Block") { _, _ ->
                        app.sitePermissions.setDecision(origin, SitePermissionType.LOCATION, PermissionDecision.DENY)
                        callback.invoke(origin, false, false)
                    }
                    .setOnCancelListener { callback.invoke(origin, false, false) }
                    .show()
            }
        }
    }

    private fun ensureLocationPermissions(locationPerms: List<String>, onResult: (Boolean) -> Unit) {
        val hasAny = locationPerms.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (hasAny) {
            onResult(true)
            return
        }
        ensureRuntimePermissions(locationPerms) {
            val grantedAny = locationPerms.any {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
            onResult(grantedAny)
        }
    }

    private fun ensureNotificationPermission(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onResult(HeliumNotificationHelper.hasNotificationPermission(this))
            return
        }
        ensureRuntimePermissions(listOf(Manifest.permission.POST_NOTIFICATIONS), onResult)
    }

    private fun ensureRuntimePermissions(permissions: List<String>, onResult: (Boolean) -> Unit) {
        val missing = permissions.distinct().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            onResult(true)
            return
        }
        runtimePermissionQueue.addLast(missing to onResult)
        processNextRuntimePermission()
    }

    private fun processNextRuntimePermission() {
        if (activeRuntimePermissionRequest != null) return
        val next = runtimePermissionQueue.removeFirstOrNull() ?: return
        activeRuntimePermissionRequest = next
        runtimePermissionLauncher.launch(next.first.toTypedArray())
    }

    private fun showOpenAppSettingsDialog(permissions: List<String>) {
        val labels = permissions.mapNotNull {
            when (it) {
                Manifest.permission.CAMERA -> "Camera"
                Manifest.permission.RECORD_AUDIO -> "Microphone"
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION -> "Location"
                else -> null
            }
        }.distinct().joinToString(", ")
        if (labels.isEmpty() || !isAlive()) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Permission disabled in Android")
            .setMessage("To let websites use $labels, enable it in Helium's Android app settings.")
            .setPositiveButton("App Settings") { _, _ ->
                runCatching {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(intent)
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun exitFullscreenVideo() {
        val view = customFullscreenView ?: return
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.visibility = View.GONE
        binding.rootContainer.visibility = View.VISIBLE
        customFullscreenView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private fun openTabSwitcher() {
        captureActiveTabThumbnail()
        HeliumPanels.showTabGroupsDialog(
            activity = this,
            app = app,
            onSelectTab = { tabId ->
                app.tabManager.switchToTab(tabId)
                activateCurrentTab(initialLoad = false)
            },
            onCloseTab = { tabId ->
                clearTabScriptsAndMedia(tabId)
                loadingTabIds.remove(tabId)
                errorTabMessages.remove(tabId)
                app.tabManager.closeTab(
                    tabId = tabId,
                    detachFromParent = { wv -> binding.webViewSlot.removeView(wv) },
                    defaultZoom = app.prefs.zoomPercent
                )
                activateCurrentTab(initialLoad = false)
            },
            onNewTab = { incognito, group ->
                openNewTab(HeliumServices.HELIUM_NEWTAB_URL, incognito, group)
            }
        )
    }

    private fun showHeliumMenu() {
        val tab = app.tabManager.getActiveTab() ?: return
        val wv = app.tabManager.activeWebView
        val menuBinding = DialogHeliumMenuBinding.inflate(layoutInflater)
        val dialog = Dialog(this)
        dialog.setContentView(menuBinding.root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val lp = attributes
            lp.gravity = Gravity.TOP or Gravity.END
            val dp = resources.displayMetrics.density
            lp.x = (10 * dp).toInt()
            lp.y = (58 * dp).toInt()
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            attributes = lp
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.28f)
        }

        // Top quick action row
        menuBinding.menuQuickForward.isEnabled = !tab.isHomePage && (wv?.canGoForward() == true)
        menuBinding.menuQuickForward.alpha = if (menuBinding.menuQuickForward.isEnabled) 1f else 0.4f
        menuBinding.menuQuickForward.setOnClickListener {
            dialog.dismiss()
            wv?.goForward()
        }

        val isBookmarked = !tab.isHomePage && app.database.isBookmarked(tab.url)
        menuBinding.menuQuickBookmark.setImageResource(
            if (isBookmarked) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )
        menuBinding.menuQuickBookmark.setColorFilter(
            if (isBookmarked) themeColor(com.google.android.material.R.attr.colorPrimary, R.color.helium_blue_light)
            else themeColor(com.google.android.material.R.attr.colorOnSurface, R.color.helium_text_primary)
        )
        menuBinding.menuQuickBookmark.alpha = if (tab.isHomePage) 0.45f else 1f
        menuBinding.menuQuickBookmark.setOnClickListener {
            dialog.dismiss()
            toggleCurrentBookmark()
        }
        menuBinding.menuQuickDownload.alpha = if (tab.isHomePage) 0.45f else 1f
        menuBinding.menuQuickDownload.setOnClickListener {
            dialog.dismiss()
            if (tab.isHomePage) {
                Toast.makeText(this, "Open a webpage to download", Toast.LENGTH_SHORT).show()
            } else {
                enqueueSystemDownload(tab.url, defaultMobileUserAgent, null, "text/html")
            }
        }
        menuBinding.menuQuickInfo.setOnClickListener {
            dialog.dismiss()
            HeliumPanels.showSecurityInfoDialog(this, app, tab) { openSettings() }
        }
        menuBinding.menuQuickReload.setImageResource(
            if (isPageLoading) R.drawable.ic_close else R.drawable.ic_refresh
        )
        menuBinding.menuQuickReload.setOnClickListener {
            dialog.dismiss()
            reloadOrStopCurrentTab()
        }

        // Main menu items
        menuBinding.menuNewTab.setOnClickListener {
            dialog.dismiss()
            openNewTab(HeliumServices.HELIUM_NEWTAB_URL, isIncognito = false)
        }
        menuBinding.menuNewIncognitoTab.setOnClickListener {
            dialog.dismiss()
            openNewTab(HeliumServices.HELIUM_NEWTAB_URL, isIncognito = true)
        }
        menuBinding.menuHistory.setOnClickListener {
            dialog.dismiss()
            openPage(HeliumPageActivity.PAGE_HISTORY)
        }
        menuBinding.menuDownloads.setOnClickListener {
            dialog.dismiss()
            openPage(HeliumPageActivity.PAGE_DOWNLOADS)
        }
        menuBinding.menuBookmarks.setOnClickListener {
            dialog.dismiss()
            openPage(HeliumPageActivity.PAGE_BOOKMARKS)
        }
        menuBinding.menuTabGroups.setOnClickListener {
            dialog.dismiss()
            openTabSwitcher()
        }
        menuBinding.menuUserscripts.setOnClickListener {
            dialog.dismiss()
            openPage(HeliumPageActivity.PAGE_USERSCRIPTS)
        }
        menuBinding.menuSiteCookies.setOnClickListener {
            dialog.dismiss()
            openPage(HeliumPageActivity.PAGE_SITE_COOKIES)
        }
        menuBinding.tvMenuAboutVersion.text = "v${BuildConfig.VERSION_NAME}"
        menuBinding.menuDeleteData.setOnClickListener {
            dialog.dismiss()
            HeliumSettingsDialogs.showDeleteBrowsingDataDialog(this, app) {
                refreshHomeView()
            }
        }

        // Zoom controls
        menuBinding.tvMenuZoomPercent.text = "${tab.zoomPercent}%"
        menuBinding.menuZoomOut.setOnClickListener {
            tab.zoomPercent = (tab.zoomPercent - 10).coerceAtLeast(50)
            app.prefs.zoomPercent = tab.zoomPercent
            wv?.settings?.textZoom = tab.zoomPercent
            menuBinding.tvMenuZoomPercent.text = "${tab.zoomPercent}%"
        }
        menuBinding.menuZoomIn.setOnClickListener {
            tab.zoomPercent = (tab.zoomPercent + 10).coerceAtMost(200)
            app.prefs.zoomPercent = tab.zoomPercent
            wv?.settings?.textZoom = tab.zoomPercent
            menuBinding.tvMenuZoomPercent.text = "${tab.zoomPercent}%"
        }

        // Desktop site toggle
        menuBinding.switchDesktopSite.isChecked = tab.isDesktopMode
        menuBinding.switchDesktopSite.setOnCheckedChangeListener { _, checked ->
            tab.isDesktopMode = checked
            if (wv != null && !tab.isHomePage) {
                applyWebSettings(wv, tab)
                syncPrivacyDocumentStartScript(tab, wv)
                wv.reload()
            }
            dialog.dismiss()
        }
        menuBinding.menuDesktopSiteRow.setOnClickListener {
            menuBinding.switchDesktopSite.toggle()
        }

        menuBinding.menuFindInPage.setOnClickListener {
            dialog.dismiss()
            if (tab.isHomePage) {
                Toast.makeText(this, "Open a webpage to search text", Toast.LENGTH_SHORT).show()
            } else {
                binding.findInPageBar.alpha = 0f
                binding.findInPageBar.visibility = View.VISIBLE
                binding.findInPageBar.animate().alpha(1f).setDuration(160L).start()
                binding.etFindQuery.requestFocus()
                showKeyboard(binding.etFindQuery)
            }
        }

        menuBinding.menuShare.setOnClickListener {
            dialog.dismiss()
            val shareUrl = if (tab.isHomePage) "https://helium.computer" else tab.url
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, tab.title)
                putExtra(Intent.EXTRA_TEXT, shareUrl)
            }
            startActivity(Intent.createChooser(shareIntent, "Share via"))
        }

        menuBinding.menuPrint.setOnClickListener {
            dialog.dismiss()
            if (tab.isHomePage || wv == null) {
                Toast.makeText(this, "Open a webpage to print or save as PDF", Toast.LENGTH_SHORT).show()
            } else {
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                val jobName = "Helium - ${tab.title}"
                val adapter = wv.createPrintDocumentAdapter(jobName)
                pm.print(jobName, adapter, PrintAttributes.Builder().build())
            }
        }

        menuBinding.menuSettings.setOnClickListener {
            dialog.dismiss()
            openSettings()
        }

        menuBinding.menuAbout.setOnClickListener {
            dialog.dismiss()
            HeliumPanels.showAboutDialog(
                activity = this,
                app = app,
                onOpenUrl = { url -> navigateCurrentTab(url) },
                onDownloadApk = { apkUrl ->
                    enqueueSystemDownload(
                        url = apkUrl,
                        userAgent = defaultMobileUserAgent,
                        contentDisposition = null,
                        mimeType = com.example.downloads.HeliumDownloadManager.APK_MIME_TYPE,
                        suggestedFileName = "helium-update.apk",
                        autoInstallIfApk = true
                    )
                }
            )
        }

        menuBinding.root.alpha = 0f
        menuBinding.root.scaleX = 0.94f
        menuBinding.root.scaleY = 0.94f
        menuBinding.root.pivotX = menuBinding.root.width.toFloat()
        menuBinding.root.pivotY = 0f
        dialog.setOnShowListener {
            menuBinding.root.post {
                menuBinding.root.pivotX = menuBinding.root.width.toFloat()
                menuBinding.root.pivotY = 0f
                menuBinding.root.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(170L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .start()
            }
        }
        dialog.show()
    }

    private fun openSettings() {
        openPage(HeliumPageActivity.PAGE_SETTINGS)
    }

    private fun openPage(pageType: String) {
        val intent = Intent(this, HeliumPageActivity::class.java)
            .putExtra(HeliumPageActivity.EXTRA_PAGE_TYPE, pageType)
        pageLauncher.launch(intent)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.helium_enter, R.anim.helium_exit)
        }
    }

    override fun onResume() {
        super.onResume()
        if (lastThemeModeId != app.prefs.themeMode.id || lastDynamicColorsEnabled != app.prefs.dynamicColorsEnabled) {
            recreate()
            return
        }
        for ((t, wv) in app.tabManager.getAllWebViews()) {
            applyWebSettings(wv, t)
            syncYoutubeDocumentStartScript(t.id, wv)
            syncPrivacyDocumentStartScript(t, wv)
        }
        app.tabManager.activeWebView?.let { wv ->
            wv.onResume()
            wv.resumeTimers()
        }
        app.tabManager.getActiveTab()?.let { tab ->
            syncToolbarWithTab(tab)
            if (tab.isHomePage) refreshHomeView()
        }
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard(view: View) {
        val token = view.windowToken ?: return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(token, 0)
    }

    override fun onPause() {
        if (customFullscreenView == null && !isMediaPlaying) {
            runCatching { app.tabManager.activeWebView?.onPause() }
        }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { CookieManager.getInstance().flush() }
        }
        app.blockEngine.persistStats()
        super.onPause()
    }

    override fun onDestroy() {
        HeliumNotificationHelper.mediaActionListener = null
        if (customFullscreenView != null) {
            exitFullscreenVideo()
        }
        if (::mediaSessionManager.isInitialized) {
            mediaSessionManager.release()
        } else {
            HeliumNotificationHelper.cancelMediaNotification(this)
        }
        isMediaPlaying = false
        mediaPlayingTabId = null
        youtubeScriptHandlers.values.forEach { handler ->
            runCatching { handler.remove() }
        }
        youtubeScriptHandlers.clear()
        tabYoutubeScriptEnabled.clear()
        polyfillScriptHandlers.values.forEach { handler ->
            runCatching { handler.remove() }
        }
        polyfillScriptHandlers.clear()
        privacyScriptHandlers.values.forEach { handler ->
            runCatching { handler.remove() }
        }
        privacyScriptHandlers.clear()
        tabPrivacySignature.clear()
        incognitoTabSeeds.clear()
        loadingTabIds.clear()
        errorTabMessages.clear()
        if (::binding.isInitialized) {
            app.tabManager.destroyAllWebViews { wv ->
                binding.webViewSlot.removeView(wv)
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val YOUTUBE_ORIGIN_RULES = setOf(
            "https://*.youtube.com",
            "https://youtube.com",
            "https://*.youtube-nocookie.com",
            "https://youtu.be",
            "https://*.youtu.be"
        )
    }
}
