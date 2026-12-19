package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.adblock.FilterFormat
import com.example.adblock.HeliumBlockEngine
import com.example.adblock.LanGuard
import com.example.services.HeliumServices
import com.example.services.NavigationTarget
import com.example.tabs.TabManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HeliumCoreTest {

    @Test
    fun `lan guard blocks public origins accessing local network ranges`() {
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com/page", "http://127.0.0.1:8080/scan"))
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com", "http://localhost:3000/api"))
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com", "http://192.168.1.1/login"))
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com", "http://10.0.0.5/"))
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com", "http://172.16.4.2/"))
        assertTrue(LanGuard.isOutsiderLanIntrusion("https://evil.example.com", "http://[::1]:9000/"))
        assertFalse(LanGuard.isOutsiderLanIntrusion("http://192.168.1.1/", "http://192.168.1.1/style.css"))
        assertFalse(LanGuard.isOutsiderLanIntrusion("https://example.com", "https://cdn.example.com/app.js"))
    }

    @Test
    fun `helium block parses hosts ublock and blocks trackers`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = HeliumBlockEngine(context)
        engine.ensureInitialized()

        assertTrue(engine.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "https://news.ycombinator.com", false).blocked)
        assertTrue(engine.shouldBlock("https://www.google-analytics.com/analytics.js", "https://example.org", false).blocked)
        assertTrue(engine.shouldBlock("http://192.168.0.1/router", "https://tracker.example.com", false).blocked)
        assertFalse(engine.shouldBlock("https://en.wikipedia.org/wiki/Helium", "https://en.wikipedia.org", true).blocked)

        // Per-site disable works
        engine.setSiteShieldEnabled("example.org", false)
        assertFalse(engine.shouldBlock("https://www.google-analytics.com/analytics.js", "https://example.org", false).blocked)
        engine.setSiteShieldEnabled("example.org", true)
        assertTrue(engine.shouldBlock("https://www.google-analytics.com/analytics.js", "https://example.org", false).blocked)
    }

    @Test
    fun `helium services resolves bangs and strips tracking params`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val services = HeliumServices(context)

        val google = services.resolveInput("!g android webview") as NavigationTarget.WebUrl
        assertEquals("https://www.google.com/search?q=android+webview", google.url)

        val arch = services.resolveInput("!arch wayland") as NavigationTarget.WebUrl
        assertEquals("https://wiki.archlinux.org/index.php?search=wayland", arch.url)

        val ddg = services.resolveInput("privacy browser") as NavigationTarget.WebUrl
        assertEquals("https://duckduckgo.com/?q=privacy+browser", ddg.url)

        val cleaned = services.stripTrackingParams("https://example.com/post?id=42&utm_source=x&fbclid=123&gclid=abc")
        assertEquals("https://example.com/post?id=42", cleaned)
    }

    @Test
    fun `tab manager tracks groups and incognito tabs`() {
        val tm = TabManager()
        val normal = tm.createTab(url = "https://duckduckgo.com", isIncognito = false)
        val incog = tm.createTab(url = "https://example.com", isIncognito = true)
        assertEquals(2, tm.getTabCount())
        assertTrue(tm.hasAnyIncognitoTabs())
        assertEquals(incog.id, tm.activeTabId)
        assertEquals("Incognito", incog.groupName)
        assertEquals("Main", normal.groupName)
    }

    @Test
    fun `youtube adblock uses safe brave-style pruning without breaking video streams`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = HeliumBlockEngine(context)
        engine.ensureInitialized()

        assertTrue(engine.shouldBlock("https://www.youtube.com/api/stats/ads?v=123", "https://www.youtube.com/watch?v=123", false).blocked)
        assertTrue(engine.shouldBlock("https://www.youtube.com/youtubei/v1/player/ad_break", "https://m.youtube.com/watch?v=123", false).blocked)
        assertFalse(engine.shouldBlock("https://rr1---sn.googlevideo.com/videoplayback?source=youtube&oad=1", "https://m.youtube.com/watch?v=123", false).blocked)
        assertFalse(engine.shouldBlock("https://www.youtube.com/watch?v=123", "https://www.youtube.com", true).blocked)

        val script = engine.buildYoutubeAdblockScript("m.youtube.com")
        assertTrue(script != null)
        assertTrue(script!!.contains("adPlacements"))
        assertTrue(script.contains("ytInitialPlayerResponse"))
        assertTrue(script.contains("safeHeaders.delete('content-encoding')"))
        assertTrue(script.contains("playbackRate = 16"))
        assertFalse(script.contains("currentTime = v.duration"))
    }

    @Test
    fun `database tracks visit count for top visited sites and prefs store theme mode`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = com.example.data.BrowserDatabase(context)
        db.clearHistory()
        db.addHistory("Wikipedia", "https://en.wikipedia.org/wiki/Kotlin")
        db.addHistory("DuckDuckGo", "https://duckduckgo.com/")
        db.addHistory("DuckDuckGo", "https://duckduckgo.com/")

        val top = db.getTopVisitedSites(4)
        assertTrue(top.isNotEmpty())
        assertEquals("https://duckduckgo.com/", top.first().url)
        assertEquals(2, top.first().visitCount)

        val prefs = com.example.data.BrowserPreferences(context)
        prefs.themeMode = com.example.data.AppThemeMode.LIGHT
        assertEquals(com.example.data.AppThemeMode.LIGHT, prefs.themeMode)
        prefs.themeMode = com.example.data.AppThemeMode.DARK
        assertEquals(com.example.data.AppThemeMode.DARK, prefs.themeMode)
    }
}
