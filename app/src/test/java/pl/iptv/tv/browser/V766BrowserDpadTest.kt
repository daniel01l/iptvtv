package pl.iptv.tv.browser

import android.os.Looper
import android.view.KeyEvent
import android.view.View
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

/**
 * (po 7.46) Przeglądarka – etap 3: pełny cykl pilota (ulubione → OK → strona → MENU / ▼ → karty → WSTECZ ×3) i zwolnienie każdego WebView.
 * Uwaga: Compose w Robolectric bywa martwy po innych klasach w tym samym procesie (znana zależność od kolejności) – osobno przechodzi.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V766BrowserDpadTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        listOf("browser_dial", "browser_ua", "browser_cursor").forEach { Prefs.remove(it) }
        BrowserStore.resetForTest()
    }

    @Test fun dpadCycleThroughDialPageBarTabsAndBackWithoutLeaks() {
        val created0 = TvWebViewHost.created; val destroyed0 = TvWebViewHost.destroyed
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup().visible()
        c.windowFocusChanged(true)
        val a = c.get()
        val canvas = android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888))
        fun frame(ms: Long = 150) = repeat(3) {         // Compose w Robolectric: fokus i kliknięcia działają po narysowaniu okna
            idle(ms / 3 + 1); val v = a.window.decorView
            v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, 1920, 1080); v.draw(canvas)
        }
        frame(600)
        val end = System.nanoTime() + 4_000_000_000L          // jak w ModernTest: fokus startowy po kilku klatkach (czas rzeczywisty)
        while (a.focusedSite == null && System.nanoTime() < end) { frame(100); Thread.sleep(5) }
        assertEquals("kursor startowy na pierwszym kafelku ulubionych", BrowserStore.DEFAULT.first().url, a.focusedSite)
        fun key(code: Int) {
            val t = android.os.SystemClock.uptimeMillis()
            a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0)); a.dispatchKeyEvent(KeyEvent(t, t + 50, KeyEvent.ACTION_UP, code, 0)); frame()
        }
        assertEquals(BrowserActivity.Scr.DIAL, a.screen)
        key(KeyEvent.KEYCODE_DPAD_CENTER)                        // OK na pierwszym kafelku ulubionych
        assertTrue("OK na kafelku otwiera stronę", a.webMode)
        assertEquals(BrowserStore.DEFAULT.first().url, a.tabs.active!!.url)
        key(KeyEvent.KEYCODE_MENU); assertTrue("MENU – pasek narzędzi", a.barActive)
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertFalse("▼ – z powrotem na stronę", a.barActive)
        key(KeyEvent.KEYCODE_DPAD_RIGHT)                         // kursor w trybie kursora – nie przenosi fokusu
        assertTrue(a.webMode)
        key(KeyEvent.KEYCODE_PROG_GREEN); assertEquals(BrowserActivity.Scr.TABS, a.screen)
        key(KeyEvent.KEYCODE_BACK); assertTrue("WSTECZ z kart – strona", a.webMode)
        key(KeyEvent.KEYCODE_BACK); assertEquals("WSTECZ bez historii – ulubione", BrowserActivity.Scr.DIAL, a.screen)
        key(KeyEvent.KEYCODE_BACK); assertTrue("WSTECZ z ulubionych – zamknięcie", a.isFinishing)
        c.pause().stop().destroy()
        assertEquals("każdy utworzony WebView zniszczony", TvWebViewHost.created - created0, TvWebViewHost.destroyed - destroyed0)
        assertTrue(a.tabs.tabs.isEmpty())
    }
}
