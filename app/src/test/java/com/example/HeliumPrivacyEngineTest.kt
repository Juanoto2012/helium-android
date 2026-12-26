package com.example

import com.example.adblock.FilterListCatalog
import com.example.adblock.GlobUrlRule
import com.example.adblock.HeliumBlockEngine
import com.example.privacy.FingerprintShield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HeliumPrivacyEngineTest {

    @Test
    fun fingerprintShield_rotatesSeedAndBuildsValidScript() {
        val shield = FingerprintShield()
        val firstSeed = shield.sessionSeed
        assertTrue(firstSeed > 0)

        val secondSeed = shield.rotateSeed()
        assertTrue(secondSeed > 0)
        assertNotEquals(firstSeed, secondSeed)

        val mobileScript = shield.buildScript(
            seedOverride = secondSeed,
            isDesktopMode = false,
            disabledHosts = setOf("example.com"),
            bypassHosts = setOf("accounts.google.com")
        )
        assertTrue(mobileScript.contains("Linux armv8l"))
        assertTrue(mobileScript.contains("globalPrivacyControl"))
        assertTrue(mobileScript.contains("doNotTrack"))
        assertTrue(mobileScript.contains("HTMLCanvasElement.prototype.toDataURL"))
        assertTrue(mobileScript.contains("37446"))
        assertTrue(mobileScript.contains("AudioBuffer.prototype.getChannelData"))
        assertTrue(mobileScript.contains("copyFromChannel"))
        assertTrue(mobileScript.contains("OffscreenCanvas"))
        assertTrue(mobileScript.contains("getClientRects"))
        assertTrue(mobileScript.contains("getHighEntropyValues"))
        assertTrue(mobileScript.contains("performance.now"))
        assertTrue(mobileScript.contains("stripPrivateSdp"))
        assertTrue(mobileScript.contains("RTCPeerConnection"))
        assertTrue(mobileScript.contains("isYouTubeHost"))
        assertTrue(mobileScript.contains("'example.com'"))
        assertTrue(mobileScript.contains("'accounts.google.com'"))

        val desktopScript = shield.buildScript(isDesktopMode = true)
        assertTrue(desktopScript.contains("Linux x86_64"))
    }

    @Test
    fun blockEngine_blocksImmediatelyOnInitAndProtectsYoutube() {
        val context = RuntimeEnvironment.getApplication()
        // Baseline must already be loaded in init{} with zero cold-start unprotected window
        val engine = HeliumBlockEngine(context)

        // Major ads, trackers, telemetry, miners must be blocked immediately offline
        assertTrue(engine.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "https://news.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://static.hotjar.com/c/hotjar-123.js", "https://shop.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://www.clarity.ms/tag/abc", "https://blog.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://coinhive.com/lib/coinhive.min.js", "https://stream.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://analytics.tiktok.com/i18n/pixel/events.js", "https://store.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://browser.sentry-cdn.com/7.0.0/bundle.min.js", "https://app.example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://pixel.facebook.com/tr?id=123", "https://example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://analytics.google.com/g/collect?v=2", "https://example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://telemetry.microsoft.com/v1/track", "https://example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://minexmr.com/mine.js", "https://example.org/", false).blocked)
        assertTrue(engine.shouldBlock("https://smetrics.adobe.com/b/ss/test", "https://example.org/", false).blocked)

        // Referer fallback when pageUrl is still helium://newtab
        assertTrue(
            engine.shouldBlock(
                requestUrl = "https://doubleclick.net/pixel.gif",
                pageUrl = "helium://newtab",
                isMainFrame = false,
                refererUrl = "https://news.example.org/article"
            ).blocked
        )

        // Essential OAuth / CAPTCHA domains must NEVER be blocked
        assertFalse(engine.shouldBlock("https://accounts.google.com/o/oauth2/v2/auth", "https://example.org/", false).blocked)
        assertFalse(engine.shouldBlock("https://challenges.cloudflare.com/turnstile/v0/api.js", "https://example.org/", false).blocked)

        // YouTube streams, thumbnails, avatars, and player APIs must NEVER be blocked
        assertFalse(engine.shouldBlock("https://rr1---sn-abcd.googlevideo.com/videoplayback?expire=123", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertFalse(engine.shouldBlock("https://i.ytimg.com/vi/abc/hqdefault.jpg", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertFalse(engine.shouldBlock("https://yt3.ggpht.com/avatar.jpg", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertFalse(engine.shouldBlock("https://m.youtube.com/youtubei/v1/log_event", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertFalse(engine.shouldBlock("https://m.youtube.com/api/stats/playback", "https://m.youtube.com/watch?v=abc", false).blocked)

        // Explicit YouTube ad endpoints ARE blocked and get clean 200 empty stubs
        assertTrue(engine.shouldBlock("https://m.youtube.com/api/stats/ads?adformat=1", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertTrue(engine.shouldBlock("https://m.youtube.com/youtubei/v1/player/ad_break", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertTrue(engine.shouldBlock("https://m.youtube.com/api/stats/qoe?adcontext=123", "https://m.youtube.com/watch?v=abc", false).blocked)
        assertFalse(engine.shouldBlock("https://m.youtube.com/api/stats/qoe?cpn=abc", "https://m.youtube.com/watch?v=abc", false).blocked)
        val ytResp = engine.emptyBlockedResponse("https://m.youtube.com/youtubei/v1/player/ad_break", "https://m.youtube.com/watch?v=abc")
        assertEquals(200, ytResp.statusCode)
        assertEquals("nosniff", ytResp.responseHeaders["X-Content-Type-Options"])

        // YouTube adblock script covers mobile/Shorts/nested payloads and never fast-forwards via playbackRate
        val ytScript = engine.buildYoutubeAdblockScript("m.youtube.com")!!
        assertTrue(ytScript.contains("singleColumnBrowseResultsRenderer"))
        assertTrue(ytScript.contains("looksLikeAdPayload"))
        assertTrue(ytScript.contains("Response.prototype.text"))
        assertTrue(ytScript.contains("responseType === 'json'"))
        assertTrue(ytScript.contains("pruneYtPlayerConfig"))
        assertTrue(ytScript.contains("ytm-ad-slot-renderer"))
        assertFalse(ytScript.contains("playbackRate"))

        // Generic EasyList cosmetic CSS must skip YouTube
        assertNull(engine.buildCosmeticCssScript("m.youtube.com"))
        assertTrue(engine.buildCosmeticCssScript("news.example.org") != null)

        // Non-YouTube blocked responses return 403 + nosniff
        val resp = engine.emptyBlockedResponse("https://doubleclick.net/ad.js", "https://superadblocktest.com/")
        assertEquals(403, resp.statusCode)
        assertEquals("1", resp.responseHeaders["X-Helium-Blocked"])
        assertEquals("nosniff", resp.responseHeaders["X-Content-Type-Options"])

        // Surrogate stub script includes real fetch/XHR/sendBeacon cancellation
        val stub = engine.buildAdTrackerStubScript()
        assertTrue(stub.contains(HeliumBlockEngine.BLOCK_JS_INTERFACE))
        assertTrue(stub.contains("Failed to fetch"))
        assertTrue(stub.contains("XMLHttpRequest"))
        assertTrue(stub.contains("sendBeacon"))
        assertTrue(stub.contains("youtube.com"))

        // Rule parser handles $third-party and wildcards
        val d = HashSet<String>()
        val d3 = HashSet<String>()
        val e = HashSet<String>()
        val e3 = HashSet<String>()
        val s = HashSet<String>()
        val s3 = HashSet<String>()
        val g = ArrayList<GlobUrlRule>()
        val c = HashSet<String>()
        assertTrue(engine.parseUblockLine("||tracker.example.net^\$third-party", d, d3, e, e3, s, s3, g, c))
        assertTrue(d3.contains("tracker.example.net"))
        assertTrue(engine.parseUblockLine("/ads/*/banner.js", d, d3, e, e3, s, s3, g, c))
        assertTrue(g.isNotEmpty())
        assertTrue(engine.getTotalActiveRulesCount() > 500)
    }

    @Test
    fun filterListCatalog_containsUniqueHttpsSources() {
        val ids = FilterListCatalog.ALL_SOURCES.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(FilterListCatalog.ALL_SOURCES.all { it.url.startsWith("https://") })
        assertTrue(ids.contains("easylist"))
        assertTrue(ids.contains("easyprivacy"))
        assertTrue(ids.contains("peter_lowe"))
        assertTrue(ids.contains("adguard_base"))
        assertTrue(ids.contains("adguard_mobile"))
        assertTrue(ids.contains("adguard_tracking"))
        assertTrue(ids.contains("oisd_small"))
        assertTrue(ids.contains("hagezi_normal"))
        assertTrue(ids.contains("nocoin"))
        assertTrue(FilterListCatalog.ALL_SOURCES.first { it.id == "adguard_base" }.defaultEnabled)
        assertTrue(FilterListCatalog.ALL_SOURCES.first { it.id == "adguard_mobile" }.defaultEnabled)
        assertTrue(FilterListCatalog.ALL_SOURCES.first { it.id == "oisd_small" }.defaultEnabled)
    }
}
