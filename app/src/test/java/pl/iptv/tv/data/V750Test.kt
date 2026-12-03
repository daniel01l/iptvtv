package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import pl.iptv.tv.ui.DashPrefetch
import pl.iptv.tv.ui.ModernV2
import pl.iptv.tv.ui.StubeSaver

/**
 * (7.45) Własny wygląd odtwarzaczy (tryb muzyczny, teledysk, Stremio), czas wygaszacza, Spotify w STube (playlisty, ostatnio
 * słuchane, wyszukiwanie, dopasowanie stronami), wyprzedzające przygotowanie rzędów pulpitu, kompilacja aplikacji.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V750Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() { Prefs.init(ctx); Prefs.theme = "modern"; ModernV2.forced = null; SpotifyStube.clear() }
    @After fun tearDown() { ModernV2.forced = null; SpotifyStube.searcher = { YtKeyless.search(it) } }

    @Test fun playerLookIsIndependentOfAppTheme() {
        assertFalse(ModernV2.active)
        assertFalse(ModernV2.lookOn(0)); assertTrue(ModernV2.lookOn(2))
        // v1 → v2 zapisuje 2, powrót na wygląd motywu zapisuje 0
        assertEquals(2, ModernV2.toggled(0)); assertEquals(0, ModernV2.toggled(2))
        ModernV2.forced = true
        assertTrue(ModernV2.active); assertFalse(ModernV2.themed)
        ModernV2.forced = null
        Prefs.theme = ModernV2.ID
        assertTrue(ModernV2.active)
        assertEquals(1, ModernV2.toggled(0)); assertEquals(0, ModernV2.toggled(1))
        assertEquals("Nowoczesny", ModernV2.lookName(1)); assertEquals(ModernV2.NAME, ModernV2.lookName(0))
        ModernV2.forced = false
        assertFalse(ModernV2.active)
    }

    @Test fun screensaverTimesNeverOneThreeFiveTenTwentyFive() {
        assertEquals(listOf(0, 1, 3, 5, 10, 25), StubeSaver.TIMES)
        assertEquals("Nigdy", StubeSaver.timeLabel(0)); assertEquals("3 min", StubeSaver.timeLabel(3))
        assertEquals(3, StubeSaver.timeIndex(5)); assertEquals(0, StubeSaver.timeIndex(0))
        // dawne wartości z Ustawień: 2 → 1 albo 3 min, 30 → 25 min
        assertEquals(5, StubeSaver.timeIndex(30)); assertTrue(StubeSaver.timeIndex(2) in 1..2)
    }

    @Test fun spotifyListsRecentAndSearchAreParsed() {
        val lists = SpotifyAccount.parseLists(JSONObject("""{"items":[null,{"id":"p1","name":"Moja","images":[{"url":"http://i/1"}],"tracks":{"total":12}},{"id":"","name":"x"}]}""").optJSONArray("items"), "playlist")
        assertEquals(listOf(SpotifyAccount.Item("playlist/p1", "Moja", "http://i/1", 12)), lists)
        val recent = SpotifyAccount.parseRecent(JSONObject("""{"items":[
            {"track":{"name":"a","album":{"name":"Album A","images":[{"url":"http://i/a"}]}},"context":{"uri":"spotify:album:al1"}},
            {"track":{"name":"b"},"context":{"uri":"spotify:playlist:p1"}},
            {"track":{"name":"c"},"context":{"uri":"spotify:playlist:p1"}},
            {"track":{"name":"d"},"context":null},
            {"track":{"name":"e"},"context":{"uri":"spotify:artist:ar"}}]}"""))
        assertEquals(listOf("album/al1", "playlist/p1"), recent.map { it.ref })
        assertEquals("Album A", recent[0].name); assertEquals("", recent[1].name)
        val (found, tracks) = SpotifyAccount.parseSearch(JSONObject("""{"tracks":{"items":[{"name":"Song","artists":[{"name":"Artist"}],"duration_ms":200000}]},
            "playlists":{"items":[{"id":"p9","name":"Hity"}]},"albums":{"items":[{"id":"a9","name":"Płyta","total_tracks":10}]}}"""))
        assertEquals(listOf("playlist/p9", "album/a9"), found.map { it.ref }); assertEquals(10, found[1].count)
        assertEquals(listOf(StubeImport.Track("Artist", "Song", 200)), tracks)
        assertTrue(SpotifyAccount.SCOPES.contains("user-read-recently-played"))
    }

    @Test fun spotifyTracksAreMatchedOncePerTrack() = runBlocking {
        SpotifyStube.searcher = { q -> listOf(YtVideo("id" + q.hashCode(), q, "Kanał")) }
        val tracks = (1..5).map { StubeImport.Track("Wykonawca$it", "Piosenka numer $it", 200) }
        val first = SpotifyStube.match(tracks)
        assertEquals(5, first.size); assertEquals(5, SpotifyStube.searches)
        assertEquals(first, SpotifyStube.match(tracks))
        assertEquals(5, SpotifyStube.searches)
        assertEquals("sp:", SpotifyStube.PREFIX)
    }

    @Test fun dashboardRowsArePreparedAheadAndAppCanBeCompiled() {
        assertEquals(setOf(5, 6, 1), DashPrefetch.wantedFor(first = 2, last = 4, total = 10, ahead = 2, behind = 1))
        assertEquals(emptySet<Int>(), DashPrefetch.wantedFor(0, 2, 3, 2, 1))
        assertEquals("cmd package compile -m speed -f pl.iptv.tv", DeviceTools.compile("pl.iptv.tv"))
    }
}
