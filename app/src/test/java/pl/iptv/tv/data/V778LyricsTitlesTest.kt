package pl.iptv.tv.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * (Po 7.46) Teksty STube: tytuły filmów z dopiskami „tekst / lyrics / radio edit…” w każdym wariancie, inny zapis nazw
 * wykonawców (CUZCO$, SHDØW, SVM!R, Wham!, Hubert.) i wybór wersji tekstu o długości zgodnej z filmem.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V778LyricsTitlesTest {
    private val y = YtLyrics

    @Test fun lyricAndEditSuffixesInEveryVariant() {
        val cases = mapOf(
            "Mata - Patointeligencja (TEKST)" to ("Mata" to "Patointeligencja"),
            "Mata - Patointeligencja - tekst" to ("Mata" to "Patointeligencja"),
            "Mata - Patointeligencja | Tekst piosenki" to ("Mata" to "Patointeligencja"),
            "Mata - Patointeligencja [z tekstem]" to ("Mata" to "Patointeligencja"),
            "Mata - Patointeligencja + tekst" to ("Mata" to "Patointeligencja"),
            "sanah - Szampan (Lyrics / Tekst)" to ("sanah" to "Szampan"),
            "Taco Hemingway - Polskie Tango (prod. Rumak)" to ("Taco Hemingway" to "Polskie Tango"),
            "The Weeknd - Blinding Lights (Official Lyric Video)" to ("The Weeknd" to "Blinding Lights"),
            "The Weeknd - Blinding Lights Lyrics" to ("The Weeknd" to "Blinding Lights"),
            "Dua Lipa - Levitating (Lyrics) ft. DaBaby" to ("Dua Lipa" to "Levitating"),
            "Bad Bunny - Tití Me Preguntó (Letra/Lyrics)" to ("Bad Bunny" to "Tití Me Preguntó"),
            "Wham! - Last Christmas [Lyrics + Tłumaczenie PL]" to ("Wham!" to "Last Christmas"),
            "Sia - Snowman - Radio Edit" to ("Sia" to "Snowman"),
            "Mariah Carey - All I Want for Christmas Is You 【Lyrics】 🎄" to ("Mariah Carey" to "All I Want for Christmas Is You"),
            "Billie Eilish - BIRDS OF A FEATHER (Sped Up)" to ("Billie Eilish" to "BIRDS OF A FEATHER"),
            "Tekst: Dawid Podsiadło - Małomiasteczkowy" to ("Dawid Podsiadło" to "Małomiasteczkowy"),
            "Kizo - Rolex (Official Video) #shorts" to ("Kizo" to "Rolex"),
        )
        for ((title, want) in cases) assertEquals(title, want, y.artistAndTrack(title, "Kanał"))
        // sama wersja: radio edit / extended zostaje w tytule dokładnym, znika w zapasowym
        assertEquals("Snowman", y.baseTitle("Snowman (Radio Edit)"))
        assertEquals("Snowman", y.baseTitle("Snowman Radio Edit"))
        assertEquals("Snowman", y.baseTitle("Snowman - Extended Mix"))
        assertEquals("Snowman (Radio Edit)", y.cleanTitle("Snowman (Radio Edit) [Lyrics]"))
    }

    @Test fun realTitlesAreNotDamaged() {
        // utwory, których nazwa składa się z dopisków albo je zawiera – bez zmian
        assertEquals("Clean", y.cleanTitle("Clean"))
        assertEquals("Lyrics", y.cleanTitle("Lyrics"))
        assertEquals("Production", y.cleanTitle("Production"))
        assertEquals("Video Games", y.cleanTitle("Video Games"))
        assertEquals("Submarine", y.cleanTitle("Yellow Submarine").removePrefix("Yellow "))
        assertEquals("Shadow (Remix)", y.cleanTitle("Shadow (Remix)"))
        assertEquals("Lana Del Rey" to "Video Games", y.artistAndTrack("Lana Del Rey - Video Games", "LanaDelRey"))
        // wykonawca z kanału, gdy tytuł nie ma „Wykonawca – Utwór”
        assertEquals("Kaz Bałagane" to "Tytuł", y.artistAndTrack("Tytuł (tekst)", "Kaz Bałagane - Topic"))
    }

    @Test fun artistSpellingVariants() {
        assertTrue(y.artistVariants("CUZCO$").contains("CUZCOs"))
        assertTrue(y.artistVariants("SHDØW").contains("SHDOW"))
        assertTrue(y.artistVariants("SVM!R").contains("SVMIR"))
        assertEquals("Wham", y.artistVariants("Wham!").first())
        assertEquals("Hubert", y.artistVariants("Hubert.").first())
        assertTrue(y.artistVariants("José Feliciano").contains("Jose Feliciano"))
        assertTrue(y.artistVariants("Kaz Bałagane").contains("Kaz Balagane"))
        assertTrue(y.artistVariants("Bedoes 2115").contains("Bedoes"))
        assertTrue(y.artistVariants("Jan-rapowanie").contains("Jan rapowanie"))
        assertEquals("Kendrick Lamar", y.artistVariants("Kendrik Lamar").first())
        assertTrue(y.artistVariants("Drake").isEmpty())
        // wariant trafia do zapytań (pierwszy wykonawca z kilku)
        val p = y.candidatePairs("SVM!R & Kizo", "Utwór", "")
        assertTrue(p.toString(), p.contains("SVMIR" to "Utwór"))
        assertTrue(p.size <= YtLyrics.MAX_PAIRS)
    }

    @Test fun lyricsShiftedToVideoCaptions() {
        val words = listOf("alfa beta gamma", "delta epsilon zeta", "eta theta iota", "kappa lambda mi", "ni ksi omikron", "pi rho sigma")
        val r = YtLyrics.Result(words.joinToString("\n"), words.mapIndexed { i, w -> YtLyrics.Line(i * 4000L, w) }, 180.0)
        // teledysk z 12-sekundowym wstępem: napisy autora te same wiersze, później
        val cues = words.mapIndexed { i, w -> YtLyrics.Line(12_000L + i * 4000L + 100, w) }
        val a = YtLyrics.align(r, cues, 200)!!
        assertEquals(12_100L, a.synced.first().ms)
        assertEquals(12_100L + 5 * 4000L, a.synced.last().ms)
        // napisy niepasujące – bez zmian (null)
        assertNull(YtLyrics.align(r, words.mapIndexed { i, _ -> YtLyrics.Line(i * 1000L, "zupełnie inne słowa $i") }, 200))
        // brak tekstu z bazy: napisy autora (lyric video) jako tekst zsynchronizowany
        val many = (0 until 10).map { YtLyrics.Line(it * 3000L, "wiersz numer $it tutaj") }
        val c = YtLyrics.align(null, many, 60)!!
        assertTrue(c.isSynced); assertEquals(10, c.synced.size)
        // napisy automatyczne: opisy dźwięków i powtórzenia przewijanych wierszy znikają
        val raw = listOf(StremioSubs.Line(0, 2000, "[Muzyka]"), StremioSubs.Line(2000, 4000, "raz dwa trzy"),
            StremioSubs.Line(4000, 4010, "raz dwa trzy"), StremioSubs.Line(4010, 6000, "raz dwa trzy\ncztery pięć sześć"))
        assertEquals(listOf("raz dwa trzy", "cztery pięć sześć"), YtLyrics.captionLines(raw, auto = true).map { it.text })
    }

    private lateinit var server: MockWebServer
    private lateinit var db: StubeDatabase
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() {
        Prefs.init(ctx)
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build()
        StubeHistory.useDatabase(db)
        YtLyrics.resetForTest()
        server = MockWebServer()
    }

    @After fun tearDown() {
        YtLyrics.apiBase = "https://lrclib.net/api"; YtLyrics.fallbackBase = "https://api.lyrics.ovh/v1"
        runCatching { server.shutdown() }; StubeHistory.useDatabase(null); db.close(); YtLyrics.resetForTest()
    }

    private fun lyric(dur: Double, first: String) = JSONObject().put("trackName", "Snowman").put("artistName", "Sia").put("duration", dur)
        .put("plainLyrics", "$first\nb").put("syncedLyrics", "[00:01.00] $first\n[00:05.00] b\n[00:09.00] c")

    @Test fun syncedVersionMatchingVideoLengthWins() {
        // dokładne dopasowanie zwraca wersję albumową (3:50), wyszukiwanie ma radio edit zgodny z filmem (2:45)
        val queries = ArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!; synchronized(queries) { queries += path }
                return when {
                    path.startsWith("/l/get") -> MockResponse().setBody(lyric(230.0, "album").toString())
                    path.startsWith("/l/search") && path.contains("track_name=Snowman") ->
                        MockResponse().setBody(JSONArray().put(lyric(230.0, "album")).put(lyric(166.0, "radio")).toString())
                    path.startsWith("/l/search") -> MockResponse().setBody("[]")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        YtLyrics.apiBase = server.url("/l").toString().trimEnd('/'); YtLyrics.fallbackBase = ""
        Prefs.ytLyrics = true
        val r = runBlocking { YtLyrics.find("Sia - Snowman (Radio Edit) [Lyrics]", "SiaVEVO", 165, "vid1") }
        assertNotNull(r); assertTrue(r!!.isSynced)
        assertEquals("radio", r.synced.first().text)
        // tytuł w zapytaniach już bez dopisku „[Lyrics]”
        assertFalse(queries.toString(), queries.any { it.contains("Lyrics", true) && it.contains("track_name") })
    }
}
