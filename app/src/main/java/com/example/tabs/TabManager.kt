package com.example.tabs

import android.graphics.Bitmap
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import com.example.services.HeliumServices
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    @Volatile var title: String = "New Tab",
    @Volatile var url: String = HeliumServices.HELIUM_NEWTAB_URL,
    val isIncognito: Boolean = false,
    var groupName: String = if (isIncognito) "Incognito" else "Main",
    var isDesktopMode: Boolean = false,
    var zoomPercent: Int = 100,
    private val blockedCounter: AtomicInteger = AtomicInteger(0),
    val blockedDetails: MutableList<String> = CopyOnWriteArrayList(),
    @Volatile var isHomePage: Boolean = true,
    var parentTabId: String? = null,
    var isPopup: Boolean = false,
    var favicon: Bitmap? = null,
    var thumbnail: Bitmap? = null
) {
    var blockedCount: Int
        get() = blockedCounter.get()
        set(value) = blockedCounter.set(value)

    fun recordBlocked(entry: String) {
        blockedCounter.incrementAndGet()
        if (blockedDetails.size < 60) {
            blockedDetails.add(entry)
        }
    }

    fun resetBlocked() {
        blockedCounter.set(0)
        blockedDetails.clear()
    }
}

/**
 * Manages browser tabs while keeping open WebView instances alive in memory
 * for instant tab switching without unexpected reloads or lost page state.
 */
class TabManager {

    private val tabs = mutableListOf<BrowserTab>()
    private val webViews = mutableMapOf<String, WebView>()
    var activeTabId: String? = null
        private set

    val activeWebView: WebView?
        get() = activeTabId?.let { webViews[it] }

    fun getTabs(): List<BrowserTab> = tabs.toList()

    fun getTabCount(): Int = tabs.size

    fun getActiveTab(): BrowserTab? = tabs.firstOrNull { it.id == activeTabId }

    fun getTabById(id: String): BrowserTab? = tabs.firstOrNull { it.id == id }

    fun hasAnyIncognitoTabs(): Boolean = tabs.any { it.isIncognito }

    fun getWebView(tabId: String): WebView? = webViews[tabId]

    fun getAllWebViews(): List<Pair<BrowserTab, WebView>> =
        tabs.mapNotNull { tab -> webViews[tab.id]?.let { wv -> tab to wv } }

    fun findTabByWebView(webView: WebView): BrowserTab? {
        val id = webViews.entries.firstOrNull { it.value === webView }?.key ?: return null
        return getTabById(id)
    }

    fun attachWebView(tabId: String, webView: WebView) {
        webViews[tabId] = webView
    }

    fun createTab(
        url: String = HeliumServices.HELIUM_NEWTAB_URL,
        isIncognito: Boolean = false,
        groupName: String = if (isIncognito) "Incognito" else "Main",
        defaultZoom: Int = 100,
        parentTabId: String? = null,
        isPopup: Boolean = false
    ): BrowserTab {
        val isHome = !isPopup && (url == HeliumServices.HELIUM_NEWTAB_URL || url.isBlank())
        val tab = BrowserTab(
            title = if (isIncognito) "Incognito Tab" else if (isPopup) "Sign in" else "New Tab",
            url = if (isHome) HeliumServices.HELIUM_NEWTAB_URL else url,
            isIncognito = isIncognito,
            groupName = groupName,
            zoomPercent = defaultZoom,
            isHomePage = isHome,
            parentTabId = parentTabId,
            isPopup = isPopup
        )
        tabs.add(tab)
        activeTabId = tab.id
        return tab
    }

    fun discardWebView(tabId: String, detachFromParent: (WebView) -> Unit) {
        val webView = webViews.remove(tabId) ?: return
        runCatching { detachFromParent(webView) }
        runCatching { webView.stopLoading() }
        runCatching { webView.destroy() }
    }

    fun destroyAllWebViews(detachFromParent: (WebView) -> Unit) {
        val entries = webViews.values.toList()
        webViews.clear()
        for (wv in entries) {
            runCatching { detachFromParent(wv) }
            runCatching { wv.stopLoading() }
            runCatching { wv.destroy() }
        }
    }

    fun switchToTab(targetTabId: String): BrowserTab? {
        if (targetTabId == activeTabId) return getActiveTab()
        val target = getTabById(targetTabId) ?: return null
        activeTabId = target.id
        return target
    }

    fun closeTab(
        tabId: String,
        detachFromParent: (WebView) -> Unit,
        defaultZoom: Int = 100
    ): BrowserTab {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) {
            return getActiveTab() ?: createTab(defaultZoom = defaultZoom)
        }

        val closing = tabs[index]
        val wasActive = closing.id == activeTabId

        webViews.remove(closing.id)?.let { wv ->
            runCatching { detachFromParent(wv) }
            runCatching { wv.stopLoading() }
            if (closing.isIncognito) {
                runCatching { wv.clearCache(true) }
                runCatching { wv.clearHistory() }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    runCatching { wv.clearFormData() }
                }
            }
            runCatching { wv.destroy() }
        }

        closing.thumbnail = null
        closing.favicon = null
        tabs.removeAt(index)

        // Only wipe shared session cookies when closing the last incognito tab AND no normal tabs exist,
        // so normal tabs never get unexpectedly logged out.
        if (closing.isIncognito && !hasAnyIncognitoTabs() && tabs.none { !it.isIncognito }) {
            wipeIncognitoSessionStorage()
        }

        if (tabs.isEmpty()) {
            activeTabId = null
            return createTab(defaultZoom = defaultZoom)
        }

        if (wasActive) {
            val parent = closing.parentTabId?.let { pid -> tabs.firstOrNull { it.id == pid } }
            val nextTab = parent ?: tabs[(index - 1).coerceAtLeast(0)]
            activeTabId = nextTab.id
            return nextTab
        }

        return getActiveTab() ?: tabs.first().also { activeTabId = it.id }
    }

    fun wipeIncognitoSessionStorage() {
        runCatching {
            CookieManager.getInstance().removeSessionCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun assignGroup(tabId: String, groupName: String) {
        getTabById(tabId)?.groupName = groupName.ifBlank { "Main" }
    }

    fun getTabsByGroup(): Map<String, List<BrowserTab>> {
        return tabs.groupBy { it.groupName }
    }
}
