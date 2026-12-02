package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (7.40) Napisy Stremio: przesunięcie zapamiętane dla filmu / odcinka (wartość domyślna osobno), dopasowanie do dialogu
 * jednym naciśnięciem oraz tłumaczenie pojedynczej kwestii napisów wbudowanych (z pamięcią powtórzeń).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V740SubsTest {
    private lateinit var server: MockWebServer
    private val oldBase = SubTranslate.base
    private var fail = false

    @Before fun setUp() {
        Prefs.init(ApplicationProvider.getApplicationContext())
        Prefs.stremioSubDelay = 0; Prefs.stremioSubDelays = ""
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (fail) return MockResponse().setResponseCode(500)
                val q = request.requestUrl!!.queryParameter("q").orEmpty()
                val arr = org.json.JSONArray().put(org.json.JSONArray().put(org.json.JSONArray().put("PL:$q").put(q)))
                return MockResponse().setBody(arr.toString())
            }
        }
        server.start()
        SubTranslate.base = server.url("/t").toString()
        SubTranslate.resetForTest()
    }

    @After fun tearDown() { server.shutdown(); SubTranslate.base = oldBase; Prefs.stremioSubDelay = 0; Prefs.stremioSubDelays = "" }

    @Test fun delayIsRememberedPerVideoWithSeparateDefault() {
        val D = StremioSubDelay
        assertEquals(0, D.load("tt1:1:1"))
        D.save("tt1:1:1", 750)
        assertEquals(750, D.load("tt1:1:1")); assertEquals(0, D.load("tt1:1:2")); assertEquals(0, Prefs.stremioSubDelay)
        // wartość domyślna: nowe filmy startują od niej, film z własnym zapisem zostaje przy swoim
        D.setDefault("tt2", 300)
        assertEquals(300, Prefs.stremioSubDelay); assertEquals(300, D.load("tt2")); assertEquals(300, D.load("nowy")); assertEquals(750, D.load("tt1:1:1"))
        // powrót filmu do wartości domyślnej usuwa jego wpis
        D.save("tt1:1:1", 300); assertFalse(Prefs.stremioSubDelays.contains("tt1:1:1")); assertEquals(300, D.load("tt1:1:1"))
        // zakres i limit liczby zapisów
        assertEquals(D.RANGE_MS, D.clamp(99_000)); assertEquals(-D.RANGE_MS, D.clamp(-99_000))
        repeat(D.MAX_SAVED + 20) { D.save("v$it", 100 + it) }
        assertTrue(org.json.JSONObject(Prefs.stremioSubDelays).length() <= D.MAX_SAVED)
        assertEquals(100 + D.MAX_SAVED + 19, D.load("v${D.MAX_SAVED + 19}"))
        assertEquals("+0.75 s", D.label(750)); assertEquals("-0.05 s", D.label(-50))
        assertEquals(listOf(50, 250, 1000), D.STEPS)
    }

    @Test fun snapAlignsACueToTheCurrentMoment() {
        val D = StremioSubDelay
        val lines = listOf(StremioSubs.Line(10_000, 12_000, "A"), StremioSubs.Line(15_000, 17_000, "B"), StremioSubs.Line(20_000, 22_000, "C"))
        // dialog „B” słychać w 16,2 s, napis jeszcze się nie pojawił (napisy spóźnione o 1,2 s) → następna kwestia zaczyna się teraz
        assertEquals(1200, D.snap(lines, 16_200, 2_000, next = true))        // przy opóźnieniu 2 s: t = 14,2 s → następna to B
        // napis „B” pojawił się w 15,0 s, a dialog słychać dopiero w 15,8 s → bieżąca kwestia zaczyna się teraz
        assertEquals(800, D.snap(lines, 15_800, 0, next = false))
        // po dopasowaniu kwestia jest na ekranie dokładnie w tej chwili
        assertEquals("B", StremioSubs.at(lines, 15_800, 800))
        // przed pierwszą kwestią „bieżąca” = pierwsza; po ostatniej nie ma następnej
        assertEquals(-5_000, D.snap(lines, 5_000, 0, next = false))
        assertNull(D.snap(lines, 30_000, 0, next = true)); assertNull(D.snap(emptyList(), 1_000, 0, next = true))
    }

    @Test fun embeddedCueIsTranslatedOnceAndCached() = runBlocking {
        val first = SubTranslate.translateLine("<i>Where are you</i>\ngoing?")
        assertEquals("PL:Where are you going?", first)
        val n = SubTranslate.requests
        assertEquals(first, SubTranslate.translateLine("Where are you going?"))      // ta sama kwestia – z pamięci
        assertEquals(n, SubTranslate.requests)
        assertNull(SubTranslate.translateLine("♪ ♪"))                              // nic do tłumaczenia
        fail = true
        assertNull(SubTranslate.translateLine("Something new"))                      // błąd usługi – zostaje oryginał
    }
}
