package pl.iptv.tv.ui

import android.os.Looper
import android.view.View
import android.widget.TextView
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
import pl.iptv.tv.remote.RemoteServer
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration

/**
 * (7.40) Strona urządzenia (`http://IP:port`): serwer startuje także przy zajętym porcie (kolejny port trafia do adresów),
 * sprawdza się od środka, szybko odrzuca próbę HTTPS, bez zgody nie przyjmuje list; okna pokazują brak zgody z odnośnikiem
 * prosto do przełącznika w Ustawieniach.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V740RemoteTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() { Prefs.init(ctx); RemoteServer.stop(); Prefs.remoteOn = false; Prefs.remotePin = "1234" }
    @After fun tearDown() { RemoteServer.stop(); RemoteServer.playlistWindowOpen = false; Prefs.remoteOn = false }

    private fun get(path: String): String = Socket("127.0.0.1", RemoteServer.port).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().apply { write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()); flush() }
        s.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    @Test fun serverAnswersAndReportsItsRealPort() {
        assertTrue(RemoteServer.start(ctx)); assertTrue(RemoteServer.running)
        assertEquals("", RemoteServer.lastError)
        assertTrue(RemoteServer.selfCheck())
        val page = get("/")
        assertTrue(page.startsWith("HTTP/1.1 200")); assertTrue("Wyślij listę" in page)
        // bez zgody strona mówi o tym wprost
        assertTrue(RemoteServer.NO_CONSENT in page)
        Prefs.remoteOn = true
        assertFalse(RemoteServer.NO_CONSENT in get("/"))
        // ponowny start działającego serwera – bez zmian
        val port = RemoteServer.port
        assertTrue(RemoteServer.start(ctx)); assertEquals(port, RemoteServer.port)
        RemoteServer.stop(); assertFalse(RemoteServer.running); assertFalse(RemoteServer.selfCheck())
    }

    @Test fun busyPortFallsBackToTheNextOne() {
        val blocker = runCatching { ServerSocket(RemoteServer.PORT) }.getOrNull()
        try {
            assertTrue(RemoteServer.start(ctx))
            if (blocker != null) assertEquals(RemoteServer.PORT + 1, RemoteServer.port)
            assertTrue(RemoteServer.selfCheck())
            // adres strony podaje faktyczny port
            RemoteServer.pageUrl("/x")?.let { assertTrue(it, it.endsWith(":${RemoteServer.port}/x")) }
        } finally { runCatching { blocker?.close() } }
    }

    @Test fun httpsAttemptIsDroppedAtOnce() {
        assertTrue(RemoteServer.start(ctx))
        val t0 = System.currentTimeMillis()
        Socket("127.0.0.1", RemoteServer.port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().apply { write(byteArrayOf(0x16, 0x03, 0x01, 0x02, 0x00)); flush() }     // początek TLS ClientHello
            runCatching { s.getInputStream().readBytes() }
        }
        assertTrue("zamknięcie bez czekania na limit nagłówków", System.currentTimeMillis() - t0 < RemoteServer.HEADER_TIMEOUT_MS / 2)
        assertTrue(get("/api/info").startsWith("HTTP/1.1 200"))       // serwer działa dalej
    }

    @Test fun listsNeedConsentPlaylistLinkOnlyWhileWindowIsOpen() {
        RemoteServer.init(ctx)
        val m3u = "#EXTM3U\n#EXTINF:-1,Kanał\nhttp://x/1.ts\n".toByteArray()
        assertEquals(false to "Błędny kod PIN", RemoteServer.receiveFromPage("0000", "L", "", m3u, "", "", false))
        assertEquals(false to RemoteServer.NO_CONSENT, RemoteServer.receiveFromPage("1234", "L", "", m3u, "", "", false))
        assertEquals(false to RemoteServer.NO_CONSENT, RemoteServer.receiveFromPage("1234", "", "https://www.youtube.com/playlist?list=PLabcdefghij", ByteArray(0), "", "", false))
        // okno „Dodaj playlistę” otwarte: link do playlisty przechodzi, lista M3U nadal nie
        RemoteServer.playlistWindowOpen = true
        assertTrue(RemoteServer.receiveFromPage("1234", "", "https://www.youtube.com/playlist?list=PLabcdefghij", ByteArray(0), "", "", false).first); idle()
        assertEquals(false to RemoteServer.NO_CONSENT, RemoteServer.receiveFromPage("1234", "L", "", m3u, "", "", false))
    }

    private fun texts(v: View, out: MutableList<TextView> = mutableListOf()): List<TextView> {
        if (v is TextView) out += v
        if (v is android.view.ViewGroup) (0 until v.childCount).forEach { texts(v.getChildAt(it), out) }
        return out
    }

    @Test fun consentNoteLinksStraightToTheSetting() {
        val a = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        // zgoda włączona – nic do pokazania
        Prefs.remoteOn = true; assertNull(RemoteAccessUi.consentNote(a))
        Prefs.remoteOn = false
        var closed = 0
        val note = RemoteAccessUi.consentNote(a) { closed++ }!!
        val all = texts(note)
        assertTrue(all.any { RemoteAccessUi.NO_CONSENT in it.text })
        val link = all.first { it.tag == RemoteAccessUi.TAG_LINK }
        assertTrue(link.isFocusable && link.isClickable)
        link.performClick()
        assertEquals(1, closed)
        val started = shadowOf(a).nextStartedActivity
        assertEquals(SettingsActivity::class.java.name, started.component!!.className)
        assertTrue(started.getBooleanExtra(SettingsActivity.EXTRA_OPEN_RECEIVE, false))
        // Ustawienia otwarte z odnośnika: karta „Listy”, sekcja odbioru rozwinięta, przełącznik zgody na ekranie
        Prefs.permissionsAsked = true; Prefs.setupDone = true
        val s = Robolectric.buildActivity(SettingsActivity::class.java, SettingsActivity.receiveIntent(ctx)).setup().get(); idle()
        val row = texts(s.window.decorView).firstOrNull { it.text.toString() == SettingsActivity.RECEIVE_TOGGLE }
        assertNotNull("przełącznik zgody widoczny", row); assertTrue(row!!.isShown)
        assertTrue(("0|" + SettingsActivity.RECEIVE_HEADER) in Prefs.settingsOpen)
    }

    @Test fun statusTextNamesTheReason() {
        assertTrue(RemoteServer.start(ctx))
        val ok = RemoteAccessUi.statusText(true)
        assertTrue(ok, ok.startsWith(RemoteAccessUi.PAGE_OK) || ok == RemoteAccessUi.NO_NETWORK)
        assertTrue(RemoteAccessUi.statusText(false).startsWith(RemoteAccessUi.PAGE_DOWN))
    }
}
