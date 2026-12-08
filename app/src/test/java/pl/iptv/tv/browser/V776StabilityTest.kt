package pl.iptv.tv.browser

import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttRuntime
import pl.iptv.tv.ottbridge.core.OttSession
import pl.iptv.tv.ottbridge.core.OttSessionVault
import pl.iptv.tv.ottbridge.login.OttWebLoginScreen
import pl.iptv.tv.ottbridge.providers.BaseWebLoginProvider
import pl.iptv.tv.remote.RemoteServer
import java.util.concurrent.TimeUnit

/**
 * (po 7.46) Pobieranie listy OTT bez niekończącego się czekania, wersja komputerowa portali, okna zgód,
 * odporność WebView na awarię renderera, wskazówka dla emulatora w trybie NAT.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V776StabilityTest {
    private val server = MockWebServer()

    @Before fun setUp() {
        Prefs.init(RuntimeEnvironment.getApplication())
        OttSessionVault.resetForTest(); OttSessionVault.forceFallbackForTest = true
        OttRuntime.init(RuntimeEnvironment.getApplication())
        server.start()
    }
    @After fun tearDown() {
        BaseWebLoginProvider.CALL_S = 25L; BaseWebLoginProvider.READ_S = 15L
        runCatching { server.shutdown() }
        OttRuntime.resetForTest(); OttSessionVault.resetForTest()
    }

    private class P : BaseWebLoginProvider() {
        override val providerId = "t776"; override val displayName = "Test"; override val brandColorHex = "#123456"
        override val logoAssetOrUrl = ""; override val loginUrl = "https://example.com/login"
    }

    private fun session(path: String) = runBlocking {
        OttSessionVault.get(RuntimeEnvironment.getApplication()).save(OttSession("t776", accessToken = "Bearer x",
            channelListEndpoint = server.url(path).toString()))
    }

    @Test fun neverEndingChannelListEndpointFailsWithinLimit() = runBlocking {
        BaseWebLoginProvider.CALL_S = 2L; BaseWebLoginProvider.READ_S = 1L
        // strumień, który się nie kończy (bajt co 300 ms – limit odczytu sam by go nie przerwał)
        server.enqueue(MockResponse().setBody("[" + "x".repeat(400)).throttleBody(1, 300, TimeUnit.MILLISECONDS))
        session("/list")
        val t0 = System.currentTimeMillis()
        val e = runCatching { P().fetchChannelList() }.exceptionOrNull()
        val took = System.currentTimeMillis() - t0
        assertTrue("wyjątek: $e", e is OttException)
        assertTrue("trwało $took ms", took < 8_000)
    }

    @Test fun eventStreamIsRejectedAndNormalListStillParses() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: x\n\n"))
        session("/sse")
        val e = runCatching { P().fetchChannelList() }.exceptionOrNull()
        assertTrue(e is OttException && (e as OttException).needsLogin)

        server.enqueue(MockResponse().setBody("""{"channels":[{"id":"1","name":"TVP 1"},{"id":"2","name":"Polsat"}]}"""))
        session("/ok")
        val list: List<OttChannel> = P().fetchChannelList()
        assertEquals(listOf("TVP 1", "Polsat"), list.map { it.name })
    }

    @Test fun appStoreRedirectsAreBlockedOnLoginPages() {
        listOf("market://details?id=x", "intent://x#Intent;end", "https://play.google.com/store/apps/details?id=pl.x",
            "https://apps.apple.com/pl/app/x", "https://polsatboxgo.app.link/abc").forEach { assertTrue(it, OttWebLoginScreen.isAppRedirect(it)) }
        listOf("https://polsatboxgo.pl/logowanie", "https://www.canalplus.com/pl/").forEach { assertFalse(it, OttWebLoginScreen.isAppRedirect(it)) }
    }

    @Test fun desktopScriptsAndConsentBlockerToggle() {
        assertTrue(BrowserUa.DESKTOP_JS.contains("Win32") && BrowserUa.DESKTOP_JS.contains("mobile:false"))
        assertTrue(BrowserUa.string(RuntimeEnvironment.getApplication(), BrowserUa.DESKTOP).contains("Windows NT"))
        ConsentBlocker.enabled = true
        assertTrue(ConsentBlocker.script().contains("onetrust") && ConsentBlocker.script().contains("odrzu"))
        ConsentBlocker.enabled = false
        assertEquals("", ConsentBlocker.script())
        ConsentBlocker.enabled = true
    }

    @Test fun rendererCrashDisposesWebViewWithoutClosingApp() {
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val box = FrameLayout(a); a.setContentView(box)
        val w = WebView(a); box.addView(w)
        var called = false
        val c = object : SafeWebViewClient() { override fun onRendererGone(view: WebView, crashed: Boolean) { called = true } }
        val before = WebSafety.gone
        val detail = object : android.webkit.RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = 0
        }
        assertTrue("musi zwrócić true – inaczej system zamyka aplikację", c.onRenderProcessGone(w, detail))
        assertTrue(called); assertEquals(before + 1, WebSafety.gone)
        assertNull(w.parent)
    }

    @Test fun wikipediaRemovedFromDefaultsAndSavedDial() {
        assertFalse(BrowserStore.DEFAULT.any { it.url.contains("wikipedia") })
        assertTrue(BrowserStore.DEFAULT.any { it.url.contains("meteo.pl") })
        val saved = listOf(DialSite("https://www.google.com", "Google"), DialSite("https://pl.wikipedia.org", "Wikipedia"))
        Prefs.browserDial = BrowserStore.encode(saved); Prefs.browserDialVer = 0
        val f = BrowserStore::class.java.getDeclaredField("loaded"); f.isAccessible = true; f.setBoolean(BrowserStore, false)
        assertEquals(listOf("Google"), BrowserStore.dial.value.map { it.title })
        assertEquals(BrowserStore.DIAL_VERSION, Prefs.browserDialVer)
        assertTrue("skrypt zgód czeka na dokument i nie klika pytań", ConsentBlocker.JS.contains("DOMContentLoaded") && ConsentBlocker.JS.contains("indexOf('?')"))
    }

    @Test fun natAddressesAndHint() {
        assertTrue(RemoteServer.isNatAddress("10.0.2.15")); assertTrue(RemoteServer.isNatAddress("172.17.100.15"))
        assertFalse(RemoteServer.isNatAddress("192.168.1.20"))
        assertFalse("Robolectric to nie emulator", RemoteServer.isEmulator())
        assertNull(RemoteServer.natHint())
        assertTrue(RemoteServer.NAT_HINT.contains("Mostek sieciowy"))
    }
}
