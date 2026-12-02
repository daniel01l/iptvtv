package pl.iptv.tv.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (7.39) Tłumaczenie napisów Stremio EN → PL: pozycja „tłumaczenie AI” tylko bez polskich napisów, czasy wierszy bez zmian,
 * partie, podział partii przy innej liczbie wierszy w odpowiedzi, pamięć podręczna na dysku, błąd usługi.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V739SubTranslateTest {
    private lateinit var server: MockWebServer
    private var fail = false
    private var merge = false
    private val T = SubTranslate
    private val oldBase = SubTranslate.base

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                if (fail) return MockResponse().setResponseCode(429)
                val q = r.requestUrl!!.queryParameter("q").orEmpty()
                val lines = q.split('\n')
                // „tłumaczenie”: PL: + tekst; [merge] – usługa skleja dwa pierwsze wiersze partii w jeden (inna liczba wierszy)
                val out = if (merge && lines.size > 1) listOf("PL:" + lines[0] + " " + lines[1]) + lines.drop(2).map { "PL:$it" } else lines.map { "PL:$it" }
                val parts = JSONArray(); out.forEachIndexed { i, l -> parts.put(JSONArray().put(l + if (i < out.size - 1) "\n" else "").put("x")) }
                return MockResponse().setBody(JSONArray().put(parts).put(JSONObjectNull).put("en").toString())
            }
        }
        server.start()
        T.base = server.url("/translate").toString(); T.dir = java.io.File(System.getProperty("java.io.tmpdir"), "subtr-test-" + System.nanoTime()); T.resetForTest()
        Prefs.stremioSubTranslate = true
    }
    private val JSONObjectNull = org.json.JSONObject.NULL

    @After fun tearDown() { server.shutdown(); T.base = oldBase; T.dir?.deleteRecursively(); T.dir = null; Prefs.stremioSubTranslate = true }

    private fun sub(id: String, lang: String, addon: String = "OpenSubtitles") = StremioSubtitle(id, "https://subs.example/$id.srt", lang, addon)
    private fun line(i: Int, text: String) = StremioSubs.Line(i * 1000L, i * 1000L + 900, text)

    /** (7.40) Propozycja tłumaczenia stoi bezpośrednio pod angielskimi napisami – także gdy są polskie; razem najwyżej 3. */
    @Test fun translationOfferedUnderEnglishSubtitles() {
        val en = listOf(sub("e1", "eng"), sub("e2", "English"), sub("d1", "ger"))
        val ranked = StremioSubSearch.rank(en)
        assertEquals(listOf("eng", T.LANG, "English", T.LANG, "ger"), ranked.map { it.lang })
        assertTrue(T.isTranslated(ranked[1])); assertEquals("https://subs.example/e1.srt", T.sourceUrl(ranked[1]))
        assertEquals("https://subs.example/e2.srt", T.sourceUrl(ranked[3]))
        assertEquals(T.LABEL, StremioSubs.langName(ranked[1].lang))
        // ponowne ułożenie nie dubluje pozycji
        assertEquals(5, StremioSubSearch.rank(ranked).size)
        // są polskie napisy – polskie pierwsze, tłumaczenie nadal pod angielskimi
        assertEquals(listOf("pol", "eng", T.LANG, "English", T.LANG, "ger"), StremioSubSearch.rank(en + sub("p1", "pol")).map { it.lang })
        // najwyżej 3 propozycje; napisy wbudowane w plik (reserved) mają pierwszeństwo i zmniejszają pulę
        val many = (1..5).map { sub("m$it", "eng") }
        assertEquals(T.MAX_OFFERS, StremioSubSearch.rank(many).count { T.isTranslated(it) })
        assertEquals(listOf("eng", T.LANG, "eng", "eng"), StremioSubSearch.rank(many.take(3), reserved = 2).map { it.lang })
        assertTrue(StremioSubSearch.rank(many, reserved = 3).none { T.isTranslated(it) })
        // wyłączone w Ustawieniach – bez propozycji
        Prefs.stremioSubTranslate = false
        assertTrue(StremioSubSearch.rank(en).none { T.isTranslated(it) })
        // automat nie bierze tłumaczenia za polskie ani angielskie napisy
        assertFalse(pl.iptv.tv.ui.StremioDecoders.isPolishSubtitle(T.LANG)); assertFalse(pl.iptv.tv.ui.StremioDecoders.isEnglishSubtitle(T.LANG))
    }

    @Test fun linesTranslatedInBatchesKeepTimesAndAreCachedOnDisk() = runBlocking {
        val lines = (0 until 120).map { line(it, if (it == 3) "<i>Hello   there</i>\nfriend" else "Line number $it of the film") }
        val out = T.translate(lines, "k1")
        assertEquals(lines.size, out.size)
        assertEquals(lines.map { it.startMs to it.endMs }, out.map { it.startMs to it.endMs })
        assertEquals("PL:Hello there friend", out[3].text); assertEquals("PL:Line number 7 of the film", out[7].text)
        val first = T.requests
        assertTrue("partie zamiast zapytania na wiersz: $first", first in 2..8)
        // drugi raz – z pliku, bez sieci
        assertEquals(out, T.translate(lines, "k1")); assertEquals(first, T.requests)
        // pomocnicze: partie nie dzielą wierszy, długi wiersz łamany przy spacji
        val b = T.batches(listOf("a".repeat(700), "b".repeat(700), "c"), 1200)
        assertEquals(listOf(0..0, 1..2), b)
        val w = T.wrap("To jest bardzo długi wiersz napisów, który nie mieści się w jednej linii")
        assertEquals(2, w.split('\n').size); assertEquals("krótki", T.wrap("krótki"))
    }

    @Test fun mergedAnswerIsSplitAndServiceFailureIsReported() = runBlocking {
        merge = true
        val lines = (0 until 6).map { line(it, "Sentence $it") }
        val out = T.translate(lines, "k2")
        // usługa skleiła wiersze – partia dzielona aż do zgodnej liczby; każdy wiersz ma własne tłumaczenie
        assertEquals((0 until 6).map { "PL:Sentence $it" }, out.map { it.text })
        merge = false; fail = true
        val e = runCatching { T.translate((0 until 4).map { line(it, "Other $it") }, "k3") }.exceptionOrNull()
        assertTrue(e is StremioException)
    }
}
