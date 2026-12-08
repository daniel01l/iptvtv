package pl.iptv.tv.browser

import android.net.Uri
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StremioStream
import pl.iptv.tv.remote.RemoteServer
import pl.iptv.tv.ui.StremioPlayerActivity
import java.net.Socket
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** (po 7.46) Przeglądarka – etap 3: wykrywanie strumieni, odtwarzacz TV, klawisze wideo, przypinanie do Start, telefon jako klawiatura, cykl D-pad. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V766BrowserMediaTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        listOf("browser_dial", "browser_ua", "browser_cursor", "start_layout").forEach { Prefs.remove(it) }
        BrowserStore.resetForTest(); StartLayout.resetForTest()
    }
    @After fun tearDown() { RemoteServer.stop() }

    @Test fun streamDetectorRecognisesManifestsAndKeepsHeaders() {
        fun k(u: String, accept: String? = null) = StreamDetector.kindOf(Uri.parse(u), accept)
        assertEquals(DetectedStream.MIME_HLS, k("https://cdn.x.pl/live/master.m3u8?token=1"))
        assertEquals(DetectedStream.MIME_DASH, k("https://cdn.x.pl/v/manifest.mpd"))
        assertEquals(DetectedStream.MIME_MP4, k("https://cdn.x.pl/film.mp4"))
        assertEquals(DetectedStream.MIME_HLS, k("https://api.x.pl/play?id=5&format=m3u8"))
        assertEquals(DetectedStream.MIME_HLS, k("https://api.x.pl/stream/5", "application/vnd.apple.mpegurl,*/*"))
        assertEquals(DetectedStream.MIME_DASH, k("https://api.x.pl/stream/5", "application/dash+xml"))
        assertNull(k("https://cdn.x.pl/seg_001.ts")); assertNull(k("https://cdn.x.pl/a.m4s")); assertNull(k("https://x.pl/app.js"))
        assertNull(k("https://x.pl/page?type=article"))
        val d = StreamDetector()
        AdBlocker.setForTest(listOf("ads.example"))
        assertFalse(d.inspect(Uri.parse("https://v.ads.example/ad.mp4"), null, "UA", null, "https://x.pl/p", "P"))
        assertTrue(d.inspect(Uri.parse("https://cdn.x.pl/intro.mp4"), null, "UA/1", null, "https://x.pl/p", "Film"))
        assertTrue("manifest zastępuje mp4", d.inspect(Uri.parse("https://cdn.x.pl/master.m3u8"), null, "UA/1", "https://x.pl/p", "https://x.pl/p", "Film"))
        assertFalse("warianty nie zastępują listy głównej", d.inspect(Uri.parse("https://cdn.x.pl/720p.m3u8"), null, "UA/1", null, "https://x.pl/p", "Film"))
        val s = d.last!!
        assertEquals("https://cdn.x.pl/master.m3u8", s.url)
        val h = s.headers()
        assertEquals("UA/1", h["User-Agent"]); assertEquals("https://x.pl/p", h["Referer"]); assertEquals("https://x.pl", h["Origin"])
        val st: StremioStream = s.toStremio()
        assertEquals(s.url, st.url); assertEquals("UA/1", st.headers["User-Agent"])
        d.reset(); assertNull(d.last)
    }

    @Test fun playInTvOpensBuiltInPlayerWithHeadersAndMime() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup(); idle(200)
        val a = c.get()
        assertFalse("bez wykrytego wideo – nic", a.playInTv())
        a.go("example.com"); idle()
        val tab = a.tabs.active!!
        tab.ua = "TestUA"
        tab.streams.inspect(Uri.parse("https://cdn.example.com/hls/stream"), "application/x-mpegURL", tab.ua, null, "https://example.com/watch", "Mecz")
        assertTrue(a.playInTv())
        val i = shadowOf(a).nextStartedActivity
        assertEquals(StremioPlayerActivity::class.java.name, i.component?.className)
        assertEquals(DetectedStream.MIME_HLS, i.getStringExtra(StremioPlayerActivity.EXTRA_MIME))
        assertTrue(i.getStringExtra(StremioPlayerActivity.EXTRA_META)!!.startsWith(StremioPlayerActivity.WEB_PREFIX))
        val json = i.getStringExtra(StremioPlayerActivity.EXTRA_STREAM)!!
        val j = json.replace("\\/", "/"); assertTrue(j.contains("TestUA")); assertTrue(j.contains("https://example.com/watch"))
        c.pause().stop().destroy()
    }

    @Test fun fullscreenVideoKeepsScreenOnAndRemoteKeysDriveVideoElement() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup(); idle(200)
        val a = c.get()
        a.go("example.com"); idle()
        val video = View(a)
        a.showCustom(video, object : WebChromeClient.CustomViewCallback { override fun onCustomViewHidden() {} })
        assertTrue(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        assertSame(video, a.target())
        fun key(code: Int) { a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)) }
        key(KeyEvent.KEYCODE_DPAD_RIGHT); assertTrue(a.lastVideoJs.contains("ap(v,'fwd')"))
        key(KeyEvent.KEYCODE_DPAD_LEFT); assertTrue(a.lastVideoJs.contains("ap(v,'back')"))
        key(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD); assertTrue(a.lastVideoJs.contains("ap(v,'fwd30')"))
        key(KeyEvent.KEYCODE_MEDIA_REWIND); assertTrue(a.lastVideoJs.contains("ap(v,'back30')"))
        key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); assertTrue(a.lastVideoJs.contains("ap(v,'toggle')"))
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertNull("WSTECZ zamyka pełny ekran", a.target()?.takeIf { it === video })
        assertTrue(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON == 0)
        c.pause().stop().destroy()
    }

    @Test fun pinnedPageIsStartTileAndOpensFullscreenWithItsUserAgent() {
        val item = StartLayout.webItem("https://m.example.org/tv", "Moja strona", BrowserUa.MOBILE)
        val r = StartLayout.webOf(item)!!
        assertEquals("https://m.example.org/tv", r.url); assertEquals("Moja strona", r.title); assertEquals(BrowserUa.MOBILE, r.ua)
        val s = StartLayout.addToMix(item)!!
        StartLayout.addToMix(StartLayout.webItem("https://m.example.org/tv", "Nowa nazwa", BrowserUa.DESKTOP), s.id)
        assertEquals("ta sama strona tylko raz", 1, StartLayout.section(s.id)!!.items.count { StartLayout.webOf(it)?.url == r.url })
        assertTrue(StartLayout.mixLabel(item).startsWith("Strona: "))
        val c = Robolectric.buildActivity(BrowserActivity::class.java, BrowserActivity.kioskIntent(ctx, r.url, r.ua)).setup(); idle(200)
        val a = c.get()
        assertTrue(a.kiosk); assertTrue(a.webMode)
        assertEquals(BrowserUa.MOBILE, BrowserUa.modeFor(r.url))
        a.activateBar(); assertFalse("pasek adresu nie pojawia się w trybie pełnoekranowym", a.barActive)
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue("WSTECZ bez historii zamyka stronę przypiętą", a.isFinishing)
        c.pause().stop().destroy()
    }

    @Test fun phoneSendsUrlAndTextThroughLocalServerWithPin() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup(); idle(200)
        val a = c.get()
        assertTrue(RemoteServer.start(ctx))
        val pin = RemoteServer.ensurePin()
        val pool = Executors.newSingleThreadExecutor()
        fun post(mode: String, body: String, p: String): String {
            val f = pool.submit<String> {
                Socket("127.0.0.1", RemoteServer.port).use { s ->
                    s.soTimeout = 8000
                    val b = body.toByteArray()
                    s.getOutputStream().apply {
                        write("POST /api/browser HTTP/1.1\r\nHost: x\r\nx-pin: $p\r\nx-mode: $mode\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray()); write(b); flush()
                    }
                    s.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }
            while (!f.isDone) idle(20)
            return f.get(1, TimeUnit.SECONDS)
        }
        assertTrue(post("url", "example.com", "0000x").contains("PIN"))
        assertTrue(post("text", "ala ma kota", pin).contains("\"ok\":true"))
        assertEquals("tekst na ekranie ulubionych – w pasku adresu", "ala ma kota", a.addressText)
        assertTrue(post("url", "example.com", pin).contains("\"ok\":true"))
        assertTrue(a.webMode)
        val page = Socket("127.0.0.1", RemoteServer.port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().apply { write("GET /browser HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); flush() }
            s.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
        assertTrue(page.contains("/api/browser"))
        pool.shutdown()
        c.pause().stop().destroy()
        assertNull("ekran nie jest przetrzymywany po zamknięciu", BrowserRemote.current())
    }
}
