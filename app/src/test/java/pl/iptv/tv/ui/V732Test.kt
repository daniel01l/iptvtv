package pl.iptv.tv.ui

import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import pl.iptv.tv.R
import pl.iptv.tv.data.ChannelEngineOverrides
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.Scores
import java.io.File
import java.time.Duration

/**
 * (7.32) Powiadomienie o golu (zawsze, z obramowaniem-odliczaniem), przesunięcie dźwięku „dla tego kanału / dla wszystkich
 * kanałów”, przebudowa ogromnej listy poza głównym wątkiem (catch-up w kreatorze), odstęp odświeżania wyników.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V732Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Playback.stop()
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.startAction = 0; Prefs.playlistsJson = "[]"; Prefs.mainPreview = false
        Prefs.groupOrder = emptyList(); Prefs.groupHidden = emptyList(); Prefs.keyMapJson = ""; Prefs.orientation = 0
        Prefs.scoreHideResults = false; Prefs.scoresEnabled = true; Prefs.scoreGoalAlerts = true; Prefs.scoreRefresh = 60
        Prefs.catchupDefaultType = ""; Prefs.catchupForce = false
        Prefs.audioDelayMs = 0; Prefs.channelEngineOverrides = ""; ChannelEngineOverrides.resetForTest()
        Ui.applyPreset("modern"); Ui.changed()
        val f = File(ctx.filesDir, "v732.m3u").apply { writeText((1..8).joinToString("", "#EXTM3U\n") { "#EXTINF:-1 tvg-id=\"c$it\" group-title=\"G${it % 2}\",K$it\nhttp://v732/$it\n" }) }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(f.absolutePath) }
        Scores.clearGoalsForTest(); Scores.setLastForTest(emptyList(), 0)
    }

    @After fun tearDown() {
        Prefs.catchupDefaultType = ""; Prefs.audioDelayMs = 0; Prefs.channelEngineOverrides = ""; ChannelEngineOverrides.resetForTest()
        Scores.clearGoalsForTest(); Scores.setLastForTest(emptyList(), 0)
    }

    private fun match(hs: Int?, aws: Int?, state: Scores.State = Scores.State.LIVE, id: String = "m1", start: Long = System.currentTimeMillis()) =
        Scores.Match(id, "eng.1", "Premier League", "Leeds", "Spurs", "1", "2", hs, aws, state, "45'", start)

    private fun player() = Robolectric.buildActivity(PlayerActivity::class.java, Intent(ctx, PlayerActivity::class.java)
        .putExtra(PlayerActivity.EXTRA_CHANNEL, Repository.channels[0].key).putExtra(PlayerActivity.EXTRA_GROUP, Repository.ALL))

    @Test fun goalBorderLoadsUntilTheNotificationDisappears() {
        val c = player().setup(); idle(600)
        val a = c.get()
        val show = PlayerActivity::class.java.getDeclaredMethod("showGoals", List::class.java).apply { isAccessible = true }
        show.invoke(a, listOf(match(1, 0))); idle(400)
        val box = a.findViewById<View>(R.id.goalBox)
        assertEquals(View.VISIBLE, box.visibility)
        // obramowanie jest warstwą tła i ładuje się z zegara: po połowie czasu – około połowy
        val layers = box.background as android.graphics.drawable.LayerDrawable
        assertTrue(layers.getDrawable(layers.numberOfLayers - 1) is CountdownBorder)
        assertTrue("start ${a.goalProgress}", a.goalProgress < 0.2f)
        idle(PlayerActivity.GOAL_MS / 2)
        assertTrue("połowa ${a.goalProgress}", a.goalProgress in 0.4f..0.7f)
        idle(PlayerActivity.GOAL_MS / 2 + 400)
        assertEquals(View.GONE, box.visibility)
        c.pause().stop().destroy()
    }

    @Test fun goalInterruptedByLeavingScreenDoesNotBlockNextGoals() {
        val c = player().setup(); idle(600)
        val a = c.get()
        val show = PlayerActivity::class.java.getDeclaredMethod("showGoals", List::class.java).apply { isAccessible = true }
        val box = a.findViewById<View>(R.id.goalBox)
        val t = a.findViewById<TextView>(R.id.goalToast)
        show.invoke(a, listOf(match(1, 0, id = "a"))); idle(400)
        assertEquals(View.VISIBLE, box.visibility)
        // wyjście z ekranu w trakcie powiadomienia (dawniej: zawieszony widok i żadnych następnych goli)
        c.pause().stop(); idle(200)
        assertEquals(View.GONE, box.visibility)
        c.start().resume(); idle(8000)
        show.invoke(a, listOf(match(2, 0, id = "a"))); idle(400)
        assertEquals(View.VISIBLE, box.visibility)
        assertTrue(t.text.toString(), t.text.contains("2:0"))
        assertEquals(2, a.goalsShown)
        // widok „widoczny” bez działającego chowania (przerwana animacja) – po czasie nie blokuje kolejnego gola
        idle(400)
        val h = PlayerActivity::class.java.superclass!!.declaredFields.firstOrNull { it.name == "handler" }
            ?: PlayerActivity::class.java.declaredFields.first { it.name == "handler" }
        h.isAccessible = true
        (h.get(a) as android.os.Handler).removeCallbacksAndMessages(null)
        idle(PlayerActivity.GOAL_MS + PlayerActivity.GOAL_STUCK_MS + 500)
        assertEquals(View.VISIBLE, box.visibility)                        // nikt go nie schował…
        show.invoke(a, listOf(match(3, 0, id = "a"))); idle(400)          // …a następny gol i tak się pokazuje
        assertTrue(t.text.toString(), t.text.contains("3:0"))
        assertEquals(3, a.goalsShown)
        c.pause().stop().destroy()
    }

    @Test fun scoresRefreshIntervalFollowsFreshMatchState() {
        val c = player().setup(); idle(600)
        val a = c.get()
        val d = PlayerActivity::class.java.getDeclaredMethod("scoresDelayMs", Long::class.javaPrimitiveType).apply { isAccessible = true }
        val now = System.currentTimeMillis()
        Scores.setLastForTest(emptyList())
        assertEquals(600_000L, d.invoke(a, now))
        Scores.setLastForTest(listOf(match(0, 0)))                         // mecz trwa – co „scoreRefresh” sekund
        assertEquals(60_000L, d.invoke(a, now))
        Scores.setLastForTest(listOf(match(null, null, Scores.State.PRE, start = now + 5 * 60_000)))
        assertEquals(60_000L, d.invoke(a, now))
        Scores.setLastForTest(listOf(match(null, null, Scores.State.PRE, start = now + 3 * 3_600_000)))
        assertEquals(600_000L, d.invoke(a, now))
        c.pause().stop().destroy()
    }

    @Test fun disallowedGoalScoredAgainIsAnnouncedAgain() {
        val q = Scores::class.java.getDeclaredMethod("queueGoals", List::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val forget = Scores::class.java.getDeclaredMethod("forgetRevoked", List::class.java, List::class.java).apply { isAccessible = true }
        val now = System.currentTimeMillis()
        q.invoke(Scores, listOf(match(1, 0)), now)
        assertEquals(1, Scores.takeGoals().size)
        // VAR: 1:0 → 0:0, potem znowu 1:0
        forget.invoke(Scores, listOf(match(1, 0)), listOf(match(0, 0)))
        q.invoke(Scores, Scores.goalMatches(listOf(match(0, 0)), listOf(match(1, 0))), now)
        assertEquals(1, Scores.takeGoals().size)
        // ten sam stan zgłoszony drugi raz – bez powtórki
        q.invoke(Scores, listOf(match(1, 0)), now)
        assertTrue(Scores.takeGoals().isEmpty())
    }

    @Test fun audioDelayForAllChannelsReplacesPerChannelValues() {
        val a = Repository.channels[0]; val b = Repository.channels[1]
        ChannelEngineOverrides.setDelay(a, 300); ChannelEngineOverrides.setDelay(b, -200)
        assertEquals(300, ChannelEngineOverrides.savedDelay(a)); assertEquals(-200, ChannelEngineOverrides.savedDelay(b))
        assertEquals(0, ChannelEngineOverrides.savedDelay(Repository.channels[2]))
        ChannelEngineOverrides.setDelayForAll(100)
        assertEquals(100, Prefs.audioDelayMs)
        Repository.channels.forEach { assertEquals(it.name, 100, ChannelEngineOverrides.savedDelay(it)) }
        // osobny zapis kanału po „wszystkich” znowu ma pierwszeństwo
        ChannelEngineOverrides.setDelay(a, 0)
        assertEquals(0, ChannelEngineOverrides.savedDelay(a)); assertEquals(100, ChannelEngineOverrides.savedDelay(b))
    }

    @Test fun audioDelayWindowHasApplyForChannelAndForAllButtons() {
        val c = player().setup(); idle(600)
        val a = c.get()
        PlayerActivity::class.java.getDeclaredMethod("audioDelayMenu").apply { isAccessible = true }.invoke(a); idle(400)
        val d = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("Zastosuj dla tego kanału", d.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        assertEquals("Zastosuj dla wszystkich kanałów", d.getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
        val values = ChannelEngineDialog.delaySteps(0)
        d.listView.performItemClick(null, values.indexOf(200), 0L); idle(200)
        assertEquals(200, pl.iptv.tv.data.AudioDelay.liveMs)              // podgląd od razu
        d.getButton(DialogInterface.BUTTON_NEUTRAL).performClick(); idle(300)
        assertFalse(d.isShowing)
        assertEquals(200, Prefs.audioDelayMs)
        assertEquals(200, ChannelEngineOverrides.savedDelay(Repository.channels[3]))
        // „dla tego kanału” – tylko bieżący kanał
        PlayerActivity::class.java.getDeclaredMethod("audioDelayMenu").apply { isAccessible = true }.invoke(a); idle(400)
        val d2 = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        d2.listView.performItemClick(null, ChannelEngineDialog.delaySteps(200).indexOf(-300), 0L); idle(200)
        d2.getButton(DialogInterface.BUTTON_POSITIVE).performClick(); idle(300)
        assertEquals(-300, ChannelEngineOverrides.savedDelay(Repository.channels[0]))
        assertEquals(200, ChannelEngineOverrides.savedDelay(Repository.channels[3]))
        assertEquals(200, Prefs.audioDelayMs)
        c.pause().stop().destroy()
    }

    @Test fun hugeListIsRebuiltOffTheMainThread() {
        val n = Repository.ASYNC_REBUILD_MIN + 500
        val f = File(ctx.filesDir, "v732big.m3u").apply {
            bufferedWriter().use { w -> w.write("#EXTM3U\n"); for (i in 1..n) w.write("#EXTINF:-1 tvg-id=\"b$i\" group-title=\"G${i % 40}\",Kanał $i\nhttp://v732/live/$i.ts\n") }
        }
        runBlocking { Repository.loadPlaylist(f.absolutePath) }
        assertEquals(n, Repository.allChannels.size)
        assertEquals(0, Repository.allChannels.count { it.hasCatchup })
        // wybór typu catch-up (kreator / Ustawienia): wywołanie z głównego wątku wraca od razu, przebudowa w tle
        Prefs.catchupDefaultType = "shift"
        val v = Repository.version
        assertSame(Looper.getMainLooper(), Looper.myLooper())
        Repository.reapply()
        val until = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < until && (Repository.version == v || Repository.allChannels.count { it.hasCatchup } != n)) Thread.sleep(50)
        assertEquals(n, Repository.allChannels.count { it.hasCatchup })
        // wersja czekająca na wynik (kreator – linia stanu)
        Prefs.catchupDefaultType = ""
        runBlocking { Repository.reapplyAsync() }
        assertEquals(0, Repository.allChannels.count { it.hasCatchup })
    }

    // ---------------- VOD: wyszukiwarka z filtrami, źródła „Lista”, napisy dla Cast ----------------

    private fun vodList(): pl.iptv.tv.data.VodCatalog {
        fun ch(name: String, group: String, url: String) = pl.iptv.tv.data.Channel(key = url, name = name, url = url, group = group, tvgType = if ("/series/" in url) "series" else "movie")
        return pl.iptv.tv.data.M3uVod.build(listOf(
            ch("Avatar: Ogień i popiół (2025) Lektor PL", "VOD | Akcja", "http://v/movie/1.mkv"),
            ch("Avatar: Fire and Ash (2025)", "VOD | Akcja", "http://v/movie/2.mkv"),
            ch("Sonic 2 (2022) Napisy PL", "VOD | Familijny", "http://v/movie/3.mkv"),
            ch("Stary film (1999)", "VOD | Dramat", "http://v/movie/4.mkv"),
            ch("Ród smoka S01E02 PL", "Seriale | Fantasy", "http://v/series/5.mkv"),
            ch("Ród smoka S01E03 PL", "Seriale | Fantasy", "http://v/series/6.mkv")))
    }

    @Test fun vodSearchWorksWithFiltersOnlyAndWithPhrase() {
        val all = VodSearch.entries(vodList())
        assertEquals(5, all.size)                                           // 4 filmy + 1 serial
        // same filtry, bez frazy: gatunek + rok
        val q = VodSearch.Query(genre = "Akcja", year = "2025")
        assertEquals(2, VodSearch.filter(all, q).size)
        assertEquals(listOf("Avatar: Ogień i popiół"), VodSearch.filter(all, q.copy(polishAudio = true)).map { it.title })
        assertEquals(listOf("Sonic 2"), VodSearch.filter(all, VodSearch.Query(polishSubs = true)).map { it.title })
        assertEquals(1, VodSearch.filter(all, VodSearch.Query(type = VodSearch.TYPE_SERIES)).size)
        assertEquals(listOf("Stary film"), VodSearch.filter(all, VodSearch.Query(text = "stary")).map { it.title })
        assertTrue(VodSearch.filter(all, VodSearch.Query(text = "avatar", year = "1999")).isEmpty())
        assertEquals(listOf("2025", "2022", "1999"), VodSearch.years(all, VodSearch.TYPE_MOVIES))
        assertEquals(pl.iptv.tv.data.M3uVod.ALL, VodSearch.genres(all, VodSearch.TYPE_ALL).first())
        assertTrue("Fantasy" in VodSearch.genres(all, VodSearch.TYPE_SERIES)); assertFalse("Fantasy" in VodSearch.genres(all, VodSearch.TYPE_MOVIES))
        assertTrue(VodSearch.Query().empty); assertFalse(q.empty)
    }

    @Test fun stremioTitleFoundInPlaylistPolishVersionFirst() {
        val cat = vodList()
        val M = pl.iptv.tv.data.M3uVod
        // film: nazwa polska (przetłumaczona) i oryginalna – obie pozycje listy, polska pierwsza
        val movie = M.listSources(cat, listOf("Avatar: Ogień i popiół", "Avatar: Fire and Ash"), "2025", polishName = "Avatar: Ogień i popiół")
        assertEquals(listOf("http://v/movie/1.mkv", "http://v/movie/2.mkv"), movie.map { it.url })
        assertTrue(movie[0].name, movie[0].name.startsWith(M.LIST_GROUP))
        // inny rok – to nie ten film
        assertTrue(M.listSources(cat, listOf("Stary film"), "2020").isEmpty())
        assertEquals(1, M.listSources(cat, listOf("Stary film"), "1999").size)
        // serial: właściwy odcinek
        assertEquals(listOf("http://v/series/6.mkv"), M.listSources(cat, listOf("Ród smoka"), season = 1, episode = 3, series = true).map { it.url })
        assertTrue(M.listSources(cat, listOf("Ród smoka"), season = 2, episode = 1, series = true).isEmpty())
        assertTrue(M.listSources(cat, listOf("Nie ma takiego"), "2025").isEmpty())
        // grupa „Lista” – ostatnia w źródłach
        assertEquals("avatarogienipopiol", M.matchKey("Avatar: Ogień i popiół (2025) 1080p"))
    }

    @Test fun externalSubtitlesAreConvertedForTheReceiver() {
        val lines = pl.iptv.tv.data.StremioSubs.parse("1\n00:00:01,500 --> 00:00:03,000\nCześć\n\n2\n01:02:03,004 --> 01:02:05,000\nDrugi wiersz\n")
        val vtt = CastProxy.toVtt(lines)
        assertTrue(vtt, vtt.startsWith("WEBVTT\n\n00:00:01.500 --> 00:00:03.000\nCześć\n\n"))
        assertTrue(vtt, "01:02:03.004 --> 01:02:05.000\nDrugi wiersz" in vtt)
        val srt = CastProxy.toSrt(lines)
        assertTrue(srt, srt.startsWith("1\n00:00:01,500 --> 00:00:03,000\nCześć\n\n2\n"))
        // DLNA: napisy w metadanych materiału
        val m = CastHub.Media("http://x/f.mkv", "Film")
        assertFalse("CaptionInfoEx" in DlnaBackend.didl(m, m.url, "video/x-matroska"))
        val d = DlnaBackend.didl(m, m.url, "video/x-matroska", "http://10.0.0.2:1/t/t1.srt")
        assertTrue(d, "text/srt" in d && "CaptionInfoEx" in d && "t1.srt" in d)
    }

    @Test fun castRemoteStaysAboveBottomBarAndHasEqualButtons() {
        val c = player().setup(); idle(600)
        val a = c.get()
        val content = a.findViewById<android.widget.FrameLayout>(android.R.id.content)
        // bez dolnej belki – stały odstęp od dołu
        val base = CastRemotePanel.bottomOffset(content)
        assertEquals(Ui.dp(CastRemotePanel.GAP_DP) + Ui.dp(14), base)
        // przyciski: ikona / podpis w kapsule o stałej wysokości
        val b = CastRemotePanel.Btn(a, CardSheet.palette()).apply { icon(PlayerIcon.PAUSE) }
        assertEquals(PlayerIcon.PAUSE, b.kind); assertEquals(Ui.dp(CastRemotePanel.BUTTON_H_DP), b.minimumHeight)
        b.text("123"); assertNull(b.kind); assertEquals("123", b.caption.toString())
        // Live TV: numer kanału z pilota
        val list = Repository.channels
        assertTrue(a.castLocal.hasNumbers)
        assertTrue(a.castLocal.number(list[4].number)); idle(1200)
        assertFalse(a.castLocal.number(9999))
        c.pause().stop().destroy()
    }

    // ---------------- (7.33) osobna lista VOD, wszystkie listy, kolejność rzędów ----------------

    @Test fun vodFromAnotherListAndSearchAcrossAllLists() {
        pl.iptv.tv.data.VodLibrary.resetForTest(); Prefs.vodPlaylist = ""
        // aktywna lista: kanały + jeden film
        val a = File(ctx.filesDir, "v733a.m3u").apply { writeText("#EXTM3U\n#EXTINF:-1 group-title=\"TV\",Kanał A\nhttp://v733/a.ts\n#EXTINF:-1 tvg-type=\"movie\" group-title=\"VOD | Akcja\",Film A (2020)\nhttp://v733/movie/a.mkv\n") }
        runBlocking { Repository.loadPlaylist(a.absolutePath) }
        // druga dodana lista (nieaktywna) – jej kopia na urządzeniu
        val other = pl.iptv.tv.data.Playlists.add("Druga", "http://v733/other.m3u", "", 0L)
        File(ctx.filesDir, "playlist_${other.id}.m3u").writeText("#EXTM3U\n#EXTINF:-1 tvg-type=\"movie\" group-title=\"VOD | Dramat\",Film B (2021)\nhttp://v733/movie/b.mkv\n#EXTINF:-1 group-title=\"TV\",Kanał B\nhttp://v733/b.ts\n")
        assertTrue(Repository.hasListCache(other.id))
        runBlocking {
            val V = pl.iptv.tv.data.VodLibrary
            assertEquals(listOf("Film A"), V.current().movies.map { it.title })
            // wyszukiwarki: wszystkie listy
            assertEquals(setOf("Film A", "Film B"), V.allLists().movies.map { it.title }.toSet())
            val b = V.allLists().movies.first { it.title == "Film B" }
            assertNotNull(V.catalogWith(b.id).movie(b.id))                  // pozycja z innej listy da się otworzyć
            // VOD z listy „Druga”, Live TV dalej z aktywnej
            Prefs.vodPlaylist = other.id; V.refresh()
            assertEquals(other.id, V.separateList())
            assertEquals(listOf("Film B"), V.current().movies.map { it.title })
            assertTrue(Repository.channels.any { it.name == "Kanał A" }); assertFalse(Repository.channels.any { it.name == "Kanał B" })
            Prefs.vodPlaylist = ""; V.refresh()
            assertEquals(listOf("Film A"), V.current().movies.map { it.title })
        }
        pl.iptv.tv.data.Playlists.remove(other.id); Prefs.playlistsJson = "[]"
    }
}
