package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import pl.iptv.tv.ui.StartContent
import pl.iptv.tv.ui.StremioSourceSwitch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * (Po 7.43) Zakładki sekcji Startu, filmy „dla wspierających”, inne wersje tekstu piosenki (kandydaci, wybór), telefon jako pilot
 * telewizora (kod z telewizora), etykiety okna „Inne źródła” Stremio.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V749Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var server: MockWebServer
    private val sent = CopyOnWriteArrayList<String>()

    @Before fun setup() {
        Prefs.init(ctx); Prefs.startLayout = ""; Prefs.ytRemoteTv = ""; Prefs.ytMembersVideos = false; Prefs.ytLyrics = true
        StartLayout.resetForTest(); YtLoungeRemote.resetForTest(); YtLyrics.resetForTest(); StremioSourceSwitch.resetForTest()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val p = r.path.orEmpty(); val body = r.body.readUtf8()
                return when {
                    p.contains("get_screen") -> if (body.contains("123456789012")) MockResponse().setBody("""{"screen":{"screenId":"tv1","loungeToken":"tok","name":"Salon"}}""") else MockResponse().setResponseCode(404)
                    p.contains("get_lounge_token_batch") -> MockResponse().setBody("""{"screens":[{"screenId":"tv1","loungeToken":"tok2"}]}""")
                    p.contains("/bc/bind") && body.startsWith("count=0") -> { sent += "bind:$p"; val j = """[[0,["c","SID9","",8]],[1,["S","GS9"]]]"""; MockResponse().setBody("${j.length}\n$j") }
                    p.contains("/bc/bind") -> { sent += body; MockResponse().setBody("") }
                    p.contains("/lyrics/search") -> MockResponse().setBody("""[
                        {"trackName":"Song","artistName":"Artist","duration":200,"plainLyrics":"a\nb","syncedLyrics":"[00:01.00]a\n[00:05.00]b"},
                        {"trackName":"Song (Live)","artistName":"Artist","duration":260,"plainLyrics":"x\ny\nz","syncedLyrics":"[00:02.00]x\n[00:06.00]y\n[00:09.00]z"},
                        {"trackName":"Song","artistName":"Other","duration":198,"plainLyrics":"tylko zwykły tekst piosenki","syncedLyrics":""}]""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        YtLounge.base = server.url("/api/lounge").toString().trimEnd('/')
        YtLyrics.apiBase = server.url("/lyrics").toString().trimEnd('/'); YtLyrics.fallbackBase = ""
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
        YtLounge.resetForTest(); YtLoungeRemote.resetForTest(); YtLyrics.resetForTest()
        YtLyrics.apiBase = "https://lrclib.net/api"; YtLyrics.fallbackBase = "https://api.lyrics.ovh/v1"
        Prefs.startLayout = ""; Prefs.ytRemoteTv = ""; StartLayout.resetForTest()
    }

    @Test fun sectionTabsAddMoveSelectRemoveAndSurviveSave() {
        val s = StartLayout.add(StartLayout.STUBE, StartLayout.YT_FOR_YOU)!!
        assertTrue(StartLayout.tabsOf(s).isEmpty())
        assertTrue(StartLayout.addSectionTab(s.id, StartLayout.YT_SUBS))
        assertTrue(StartLayout.addSectionTab(s.id, StartLayout.YT_TRENDING))
        assertFalse("ta sama zakładka drugi raz", StartLayout.addSectionTab(s.id, StartLayout.YT_SUBS))
        fun now() = StartLayout.section(s.id)!!
        assertEquals(listOf(StartLayout.YT_FOR_YOU, StartLayout.YT_SUBS, StartLayout.YT_TRENDING), StartLayout.tabsOf(now()))
        assertEquals(StartLayout.YT_FOR_YOU, now().arg)
        StartLayout.selectSectionTab(s.id, StartLayout.YT_SUBS); assertEquals(StartLayout.YT_SUBS, now().arg)
        StartLayout.moveSectionTab(s.id, StartLayout.YT_TRENDING, -1000)
        assertEquals(StartLayout.YT_TRENDING, StartLayout.tabsOf(now()).first())
        // zapis i odczyt
        StartLayout.resetForTest()
        assertEquals(listOf(StartLayout.YT_TRENDING, StartLayout.YT_FOR_YOU, StartLayout.YT_SUBS), StartLayout.tabsOf(now())); assertEquals(StartLayout.YT_SUBS, now().arg)
        assertEquals("Subskrypcje", StartContent.tabLabel(now(), StartLayout.YT_SUBS))
        // usunięcie aktywnej → pierwsza z pozostałych; ostatnia zostaje zwykłym źródłem
        StartLayout.removeSectionTab(s.id, StartLayout.YT_SUBS); assertEquals(StartLayout.YT_TRENDING, now().arg)
        StartLayout.removeSectionTab(s.id, StartLayout.YT_TRENDING)
        assertTrue(StartLayout.tabsOf(now()).isEmpty()); assertEquals(StartLayout.YT_FOR_YOU, now().arg)
        // rodzaj bez zakładek
        val fav = StartLayout.sections().first { it.type == StartLayout.FAV }
        assertFalse(StartLayout.addSectionTab(fav.id, "x"))
    }

    @Test fun membersOnlyVideosAreHiddenUnlessEnabled() {
        fun item(id: String, badge: String) = """{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"$id","title":{"simpleText":"Film $id"},
            "ownerText":{"runs":[{"text":"Kanał"}]},"lengthText":{"simpleText":"3:10"}$badge}}}}"""
        val json = JSONObject("""{"contents":[${item("aaaaaaaaaaa", "")},${item("bbbbbbbbbbb", ""","badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_MEMBERS_ONLY","label":"Tylko dla wspierających"}}]""")}]}""")
        assertEquals(listOf("aaaaaaaaaaa"), YtSession.parse(json).videos.map { it.id })
        Prefs.ytMembersVideos = true
        assertEquals(2, YtSession.parse(json).videos.size)
        Prefs.ytMembersVideos = false
    }

    @Test fun otherLyricsCandidatesAndManualChoiceIsRemembered() = runBlocking {
        assertEquals("dawid_podsiadlo", YtLyrics.slug("Dawid Podsiadło")); assertEquals("malomiasteczkowy", YtLyrics.slug("Małomiasteczkowy"))
        val list = YtLyrics.candidates("Artist - Song", "Artist", 201)
        assertEquals("wersje bez powtórzeń", 3, list.size)
        assertTrue("z czasem pierwsze, najbliższa długością na początku", list[0].result.isSynced && list[0].result.duration == 200.0)
        assertFalse(list.last().result.isSynced)
        val live = list.first { it.title.contains("Live") }
        YtLyrics.choose("Artist - Song", "Artist", "vid00000001", live.result)
        val found = YtLyrics.find("Artist - Song", "Artist", 201, "vid00000001")
        assertEquals("wybrany tekst wraca dla filmu", 3, found!!.synced.size)
    }

    @Test fun phonePairsWithTvCodeAndSendsVideo() {
        val wrong = runCatching { YtLoungeRemote.pair("111 222 333 444") }.exceptionOrNull()
        assertTrue(wrong is YtLoungeRemote.Error); assertNull(YtLoungeRemote.tv())
        val tv = YtLoungeRemote.pair("123 456 789 012")
        assertEquals("Salon", tv.name); assertEquals("tv1", YtLoungeRemote.tv()!!.screenId)
        YtLoungeRemote.resetForTest(); assertEquals("zapisany", "Salon", YtLoungeRemote.tv()!!.name)
        YtLoungeRemote.play("vvvvvvvvvvv", 65_000, listOf("qqqqqqqqqqq"))
        YtLoungeRemote.pause()
        assertTrue(sent[0].startsWith("bind:") && sent[0].contains("REMOTE_CONTROL"))
        assertTrue(sent[1].contains("req0__sc=setPlaylist") && sent[1].contains("req0_videoId=vvvvvvvvvvv") && sent[1].contains("req0_currentTime=65") && sent[1].contains("qqqqqqqqqqq"))
        assertTrue(sent[2].contains("req0__sc=pause") && sent[2].contains("ofs=1"))
        assertEquals("jedno połączenie na oba polecenia", 1, sent.count { it.startsWith("bind:") })
        YtLoungeRemote.forget(); assertNull(YtLoungeRemote.tv())
    }

    @Test fun sourceSwitchLabelsMarkCurrentSource() {
        assertEquals("1,5 GB", StremioSourceSwitch.size(1610612736L)); assertEquals("", StremioSourceSwitch.size(0))
        val s = StremioStream(addonName = "Wtyczka", addonUrl = "https://a/manifest.json", name = "1080p", title = "Film.2020.1080p.WEB\ndrugi wiersz", url = "https://x/y.mkv")
        val l = StremioSourceSwitch.label(s, true)
        assertTrue(l.startsWith("✔ ")); assertTrue(l.contains("1080p")); assertTrue(l.contains("Wtyczka")); assertTrue(l.contains("Film.2020")); assertFalse(l.contains("drugi"))
        assertFalse(StremioSourceSwitch.label(s, false).startsWith("✔"))
    }
}
