package pl.iptv.tv.browser

import android.content.ComponentCallbacks2
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import java.time.Duration

/** (po 7.46) Przeglądarka – etap 2: limit 3 WebView, usypianie kart z miniaturą, onTrimMemory, bloker reklam, Anti-Popup, User-Agent per domena. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V765BrowserTabsTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        listOf("browser_dial", "browser_ua", "browser_adblock", "browser_ad_allow").forEach { Prefs.remove(it) }
        BrowserStore.resetForTest()
    }

    private fun host(): Pair<TvWebViewHost, FrameLayout> {
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val box = FrameLayout(a); a.setContentView(box)
        val loaded = ArrayList<String>()
        val h = TvWebViewHost(a, box, object : TvWebViewHost.Factory {
            override fun create(tab: TvWebViewHost.Tab) = WebView(a)
            override fun load(tab: TvWebViewHost.Tab, web: WebView, url: String) { tab.url = url; loaded += url }
        })
        return h to box
    }

    private fun layout(box: FrameLayout) {
        box.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1280, 720)
    }

    @Test fun atMostThreeWebViewsOldestTabSleepsWithThumbnailAndWakesUp() {
        val (h, box) = host()
        val destroyed0 = TvWebViewHost.destroyed
        val t1 = h.open("https://a.example")!!; idle()
        val t2 = h.open("https://b.example")!!; idle()
        val t3 = h.open("https://c.example")!!; idle()
        assertEquals(3, h.live().size)
        val t4 = h.open("https://d.example")!!; idle()
        assertEquals(TvWebViewHost.MAX_LIVE, h.live().size)
        assertTrue("najstarsza karta uśpiona", t1.sleeping)
        assertEquals(destroyed0 + 1, TvWebViewHost.destroyed)
        assertEquals("https://a.example", t1.url)
        // miniatura (WebView w Robolectric nie ma rozmiaru – rysowanie sprawdzane na zwykłym widoku)
        val v = View(box.context).apply { setBackgroundColor(android.graphics.Color.RED) }
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1920, 1080)
        val thumb = h.writeThumb(v, java.io.File(ctx.cacheDir, "thumb_test.jpg"))
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(thumb.path, o)
        assertEquals(TvWebViewHost.THUMB_W, o.outWidth); assertEquals(TvWebViewHost.THUMB_H, o.outHeight)
        assertEquals(3, box.childCount)
        // obudzenie uśpionej – usypia najdawniej używaną inną kartę (t2), aktywna t4 zostaje
        h.activate(t1)
        assertFalse(t1.sleeping); assertTrue(t2.sleeping); assertFalse(t3.sleeping); assertFalse(t4.sleeping)
        assertEquals(TvWebViewHost.MAX_LIVE, h.live().size)
        // mało pamięci – tylko aktywna
        h.trim()
        assertEquals(listOf(t1), h.live())
        h.close(t1)
        assertFalse(t1 in h.tabs); assertNotNull(h.active)
    }

    @Test fun adBlockerMatchesDomainsAndParentsInHashSet() {
        assertEquals(setOf("ads.example.com", "tracker.net"), AdBlocker.compile(sequenceOf("# komentarz", "0.0.0.0 ads.example.com", "||tracker.net^", "", "localhost")))
        AdBlocker.setForTest(listOf("doubleclick.net", "ads.example.com"))
        assertTrue(AdBlocker.isAd("doubleclick.net"))
        assertTrue(AdBlocker.isAd("stats.g.doubleclick.net"))
        assertTrue(AdBlocker.isAd("x.ads.example.com"))
        assertFalse(AdBlocker.isAd("example.com"))
        assertFalse(AdBlocker.isAd("notdoubleclick.net"))
        assertFalse(AdBlocker.isAd(null))
        // lista z aplikacji
        val loaded = AdBlocker.compile(ctx.assets.open(AdBlocker.ASSET).bufferedReader().lineSequence())
        assertTrue(loaded.size > 150); assertTrue("doubleclick.net" in loaded)
        // wyjątek dla strony
        AdBlocker.setAllowedSite("www.onet.pl", true); assertTrue(AdBlocker.isAllowedSite("onet.pl"))
        AdBlocker.setAllowedSite("onet.pl", false); assertFalse(AdBlocker.isAllowedSite("onet.pl"))
        assertEquals(0, AdBlocker.empty().data.available())
    }

    @Test fun userAgentPerDomainDesktopByDefault() {
        assertEquals(BrowserUa.DESKTOP, BrowserUa.modeFor("https://www.youtube.com/tv"))
        assertTrue(BrowserUa.forUrl(ctx, "https://x.pl").contains("Windows NT 10.0"))
        BrowserUa.setMode("https://m.example.org/a", BrowserUa.MOBILE)
        assertEquals(BrowserUa.MOBILE, BrowserUa.modeFor("https://m.example.org/b"))
        assertTrue(BrowserUa.forUrl(ctx, "https://m.example.org").contains("Mobile Safari"))
        assertEquals(BrowserUa.DESKTOP, BrowserUa.modeFor("https://other.org"))
        BrowserUa.setMode("https://m.example.org", BrowserUa.DESKTOP)
        assertEquals(BrowserUa.DESKTOP, BrowserUa.modeFor("https://m.example.org"))
        assertEquals("131", BrowserUa.chromeVersion("Mozilla/5.0 (Linux) Chrome/131.0.6778.39 Safari"))
    }

    @Test fun popupWithoutUserGestureIsBlockedWithNoticeAndGestureOpensTab() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup(); idle(200)
        val a = c.get()
        a.go("example.com"); idle(100)
        val tab = a.tabs.active!!
        val w = a.web!!
        val m1 = Message.obtain(Handler(Looper.getMainLooper())); m1.obj = w.WebViewTransport()
        assertTrue(a.createWindow(tab, false, m1))
        assertEquals(1, a.tabs.tabs.size)
        idle(BrowserActivity.POPUP_CAPTURE_MS + 100)
        assertEquals("", a.popupUrl)                     // komunikat pokazany (adresu pułapka nie poznała)
        idle(BrowserActivity.POPUP_SHOW_MS + 100)
        assertNull(a.popupUrl)
        // (po 7.46) okno po kliknięciu: najpierw adres – ta sama witryna → nowa karta
        val m2 = Message.obtain(Handler(Looper.getMainLooper())); m2.obj = w.WebViewTransport()
        assertTrue(a.createWindow(tab, true, m2))
        BrowserActivity.popupFinish!!("https://player.example.com/watch"); idle(100)
        assertEquals(2, a.tabs.tabs.size)
        assertTrue(a.webMode)
        // inna witryna (tryb ścisły) – zablokowane z komunikatem „Otwórz”
        val m3 = Message.obtain(Handler(Looper.getMainLooper())); m3.obj = a.web!!.WebViewTransport()
        assertTrue(a.createWindow(a.tabs.active!!, true, m3))
        BrowserActivity.popupFinish!!("https://casino-ads.example.net/x"); idle(100)
        assertEquals(2, a.tabs.tabs.size); assertEquals("https://casino-ads.example.net/x", a.popupUrl)
        // domena reklamowa – po cichu
        AdBlocker.setForTest(listOf("popads.net")); val before = BrowserActivity.popupAdsBlocked
        val m4 = Message.obtain(Handler(Looper.getMainLooper())); m4.obj = a.web!!.WebViewTransport()
        assertTrue(a.createWindow(a.tabs.active!!, true, m4))
        BrowserActivity.popupFinish!!("https://c.popads.net/pop"); idle(100)
        assertEquals(before + 1, BrowserActivity.popupAdsBlocked); assertEquals(2, a.tabs.tabs.size)
        c.pause().stop().destroy()
    }

    @Test fun trimMemoryKeepsOnlyActiveTab() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup(); idle(200)
        val a = c.get()
        a.go("a.example"); idle()
        a.newTab(); a.go("b.example"); idle()
        a.newTab(); a.go("c.example"); idle()
        a.newTab(); a.go("d.example"); idle()
        assertEquals(4, a.tabs.tabs.size)
        assertEquals(TvWebViewHost.MAX_LIVE, a.tabs.live().size)
        @Suppress("DEPRECATION") a.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(1, a.tabs.live().size)
        assertSame(a.tabs.active, a.tabs.live().first())
        assertEquals(1, a.trims)
        // przełącznik kart i powrót
        a.showTabs(); idle(); assertEquals(BrowserActivity.Scr.TABS, a.screen)
        a.switchTo(a.tabs.tabs.first()); idle()
        assertTrue(a.webMode); assertFalse(a.tabs.tabs.first().sleeping)
        c.pause().stop().destroy()
    }
}
