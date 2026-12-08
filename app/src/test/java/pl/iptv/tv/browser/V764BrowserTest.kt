package pl.iptv.tv.browser

import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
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

/** (po 7.46) Przeglądarka – etap 1: adresy, ikony stron, akceleracja kursora, prawdziwe dotknięcia, leniwy WebView. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V764BrowserTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("browser_dial"); Prefs.remove("browser_history"); Prefs.remove("browser_cursor")
        BrowserStore.resetForTest()
    }

    @Test fun addressBarResolvesUrlsAndSearches() {
        assertEquals("https://onet.pl", BrowserStore.resolve("onet.pl"))
        assertEquals("https://192.168.1.5:8080/x", BrowserStore.resolve("192.168.1.5:8080/x"))
        assertEquals("http://a.b/c", BrowserStore.resolve("http://a.b/c"))
        assertTrue(BrowserStore.resolve("pogoda kraków")!!.startsWith(BrowserStore.SEARCH_URL))
        assertTrue(BrowserStore.resolve("telewizor")!!.startsWith(BrowserStore.SEARCH_URL))
        assertNull(BrowserStore.resolve("   "))
        // ulubione: domyślne, dodanie bez powtórek, przesuwanie, usuwanie, zapis
        assertEquals(BrowserStore.DEFAULT, BrowserStore.dial.value)
        assertTrue(BrowserStore.add("example.com"))
        assertFalse(BrowserStore.add("https://example.com/"))
        BrowserStore.move("https://example.com", -100)
        assertEquals("https://example.com", BrowserStore.dial.value.first().url)
        BrowserStore.remove("https://example.com")
        assertFalse(BrowserStore.contains("https://example.com"))
        assertEquals(BrowserStore.dial.value, BrowserStore.parse(Prefs.browserDial))
    }

    @Test fun faviconLinksPreferLargestAppleTouchIcon() {
        val html = """<head><link rel="icon" href="/f16.png" sizes="16x16"><link rel='apple-touch-icon' href="/a.png">
            <link rel="shortcut icon" href="/favicon.ico"><link rel="icon" type="image/png" sizes="192x192" href="/i192.png?a=1&amp;b=2">
            <link rel="stylesheet" href="/s.css"></head>"""
        val links = FaviconLoader.links(html)
        assertEquals(4, links.size)
        assertTrue(links.none { it.href.endsWith(".css") })
        assertEquals("/i192.png?a=1&b=2", links.maxBy { it.size }.href)
        assertTrue(links.first { it.href == "/a.png" }.apple)
    }

    @Test fun cursorAcceleratesNonLinearlyFromPreciseStep() {
        assertEquals(VirtualCursorOverlay.MIN_STEP, VirtualCursorOverlay.stepAt(0), 0.01f)
        assertEquals(VirtualCursorOverlay.MAX_STEP, VirtualCursorOverlay.stepAt(VirtualCursorOverlay.ACCEL_FRAMES), 0.01f)
        assertEquals(VirtualCursorOverlay.MAX_STEP, VirtualCursorOverlay.stepAt(500), 0.01f)
        val half = VirtualCursorOverlay.stepAt(VirtualCursorOverlay.ACCEL_FRAMES / 2)
        assertTrue("połowa czasu < połowy prędkości (krzywa nieliniowa)", half < (VirtualCursorOverlay.MIN_STEP + VirtualCursorOverlay.MAX_STEP) / 2)
        var prev = 0f
        for (f in 0..VirtualCursorOverlay.ACCEL_FRAMES) { val s = VirtualCursorOverlay.stepAt(f); assertTrue(s >= prev); prev = s }
    }

    @Test fun okSendsRealTouchEventsAtCursorTip() {
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val got = ArrayList<Pair<Int, Pair<Float, Float>>>()
        val target = object : View(a) {
            override fun dispatchTouchEvent(e: MotionEvent): Boolean { got += e.actionMasked to (e.x to e.y); return true }
        }
        val root = FrameLayout(a)
        val ov = VirtualCursorOverlay(a, object : VirtualCursorOverlay.Host {
            override fun target() = target
            override fun web(): WebView? = null
        })
        root.addView(target, FrameLayout.LayoutParams(-1, -1)); root.addView(ov, FrameLayout.LayoutParams(-1, -1))
        a.setContentView(root)
        root.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1280, 720)
        ov.moveToForTest(300f, 200f)
        assertTrue(ov.onKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(ov.onKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), got.map { it.first })
        assertEquals(300f to 200f, got[0].second)
        // strzałka: pierwszy krok – precyzyjny
        ov.onKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)); ov.onKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(300f + VirtualCursorOverlay.MIN_STEP, ov.cursorX, 0.01f)
    }

    @Test fun speedDialDoesNotCreateWebViewUntilPageOpened() {
        val before = BrowserActivity.webCreated
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        idle(200)
        val a = c.get()
        assertNull(a.web); assertFalse(a.webMode)
        assertEquals(before, BrowserActivity.webCreated)
        a.go("example.com"); idle(100)
        assertTrue(a.webMode); assertNotNull(a.web)
        assertEquals(before + 1, BrowserActivity.webCreated)
        // przełącznik trybu Kursor / D-pad
        val mode = a.cursorMode; a.toggleMode(); assertEquals(!mode, a.cursorMode); assertEquals(!mode, Prefs.browserCursor)
        // WSTECZ bez historii – ulubione strony (WebView zostaje do ponownego użycia)
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertFalse(a.webMode); assertEquals(before + 1, BrowserActivity.webCreated)
        c.pause().stop().destroy()
    }
}
