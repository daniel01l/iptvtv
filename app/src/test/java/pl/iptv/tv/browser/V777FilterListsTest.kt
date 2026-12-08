package pl.iptv.tv.browser

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.data.Prefs

/** (po 7.46) Listy filtrów EasyList, wideo w ramkach (pilot), ta sama witryna dla okien po kliknięciu. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V777FilterListsTest {
    @Before fun setUp() { Prefs.init(ApplicationProvider.getApplicationContext()); Prefs.browserFilters = true }
    @After fun tearDown() { FilterLists.compileForTest(""); AdBlocker.setForTest(emptyList()) }

    private val SAMPLE = """
        [Adblock Plus 2.0]
        ! komentarz
        ||ads.example.com^
        ||tracker.example.net^${'$'}third-party
        ||popunder.example.org^${'$'}popup
        ||cdn.site.pl^${'$'}script,domain=site.pl
        @@||good.ads.example.com^
        ||safe.example.com^${'$'}document
        ##.ad-banner
        ###sponsored-box
        ##a[href*="clickserve"]
        site.pl##.site-promo
        ~site.pl##.never
        site.pl#@#.ad-banner
        ##div:has-text(Reklama)
        example.org##+js(nowoif)
        /banners/*${'$'}image
    """.trimIndent()

    @Test fun networkPopupAndExceptionRules() {
        FilterLists.compileForTest(SAMPLE)
        assertEquals(true, FilterLists.blocks("ads.example.com"))
        assertEquals(true, FilterLists.blocks("x.ads.example.com"))
        assertEquals(false, FilterLists.blocks("good.ads.example.com"))       // wyjątek @@
        assertEquals(true, FilterLists.blocks("tracker.example.net"))
        assertNull("reguła z domain= pomijana", FilterLists.blocks("cdn.site.pl"))
        assertNull("\$document pomijane", FilterLists.blocks("safe.example.com"))
        assertNull("tylko okna – sieć bez blokady", FilterLists.blocks("popunder.example.org"))
        assertTrue(FilterLists.isPopupAd("popunder.example.org"))
        // AdBlocker korzysta z list (i z wyjątków)
        assertTrue(AdBlocker.isAd("ads.example.com")); assertFalse(AdBlocker.isAd("good.ads.example.com"))
        Prefs.browserFilters = false
        assertNull(FilterLists.blocks("ads.example.com"))
        Prefs.browserFilters = true
    }

    @Test fun cosmeticRulesIndexedByTokenWithDomainExceptions() {
        FilterLists.compileForTest(SAMPLE)
        val base = FilterLists.baseCss("www.site.pl")
        assertTrue(base.contains(".site-promo")); assertTrue(base.contains("a[href*=\"clickserve\"]"))
        assertFalse("selektor rozszerzony pominięty", base.contains("has-text"))
        assertFalse(FilterLists.baseCss("other.com").contains(".site-promo"))
        assertTrue(FilterLists.tokenCss("other.com", ".ad-banner,#sponsored-box,.x").let { it.contains(".ad-banner") && it.contains("#sponsored-box") })
        assertFalse("wyjątek #@# dla site.pl", FilterLists.tokenCss("site.pl", ".ad-banner").contains(".ad-banner"))
        assertEquals("", FilterLists.tokenCss("other.com", ".nic"))
        assertTrue(FilterLists.JS.contains(FilterLists.BRIDGE) && FilterLists.JS.contains("MutationObserver"))
    }

    @Test fun videoCommandsRelayToFramesWithFixedSet() {
        val js = PageMedia.command("fwd30")
        assertTrue(js.contains("ap(v,'fwd30')") && js.contains("postMessage"))
        assertTrue(runCatching { PageMedia.command("alert(1)") }.isFailure)
        Prefs.browserAutoFull = true; assertTrue(PageMedia.script().contains("requestFullscreen"))
        Prefs.browserAutoFull = false; assertFalse(PageMedia.script().contains("requestFullscreen"))
        Prefs.browserAutoFull = true
        assertTrue(PageMedia.script().contains("__diptv"))
    }

    @Test fun sameRootForPopups() {
        assertTrue(BrowserStore.sameRoot("https://example.com", "https://player.example.com/x"))
        assertTrue(BrowserStore.sameRoot("https://www.onet.pl", "https://vod.onet.pl"))
        assertTrue(BrowserStore.sameRoot("https://a.site.com.pl", "https://b.site.com.pl"))
        assertFalse(BrowserStore.sameRoot("https://a.site.com.pl", "https://other.com.pl"))
        assertFalse(BrowserStore.sameRoot("https://example.com", "https://ads.example.net"))
    }
}
