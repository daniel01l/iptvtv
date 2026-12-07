package pl.iptv.tv.ui

import android.os.Looper
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Programme
import pl.iptv.tv.data.StartCalendar
import pl.iptv.tv.data.StartLayout
import java.time.Duration
import java.time.LocalDate

/**
 * 7.46 – przesyłanie nie kończy się samo (zerwanie / błąd / koniec strumienia na żywo = wznowienie tej samej sesji, koniec tylko
 * ręczny, świadomy na odbiorniku albo po zakończeniu filmu); kalendarz Startu: nowe widoki, wygląd dni, szczegóły wydarzeń,
 * filtr rodzajów; nowe sekcje „Dziś wieczorem w TV” i „Filmy w TV” (reguły wyboru audycji).
 */
@RunWith(AndroidJUnit4::class)
@LooperMode(LooperMode.Mode.PAUSED)
class V746Test {
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private val tv = CastHub.Device("tv1", "Salon TV", "Chromecast")
    private lateinit var fake: V725CastTest.FakeBackend
    private val defaultFactory = CastHub.backendFactory

    @Before fun setup() {
        Prefs.castButton = true
        CastHub.resetForTest(); fake = V725CastTest.FakeBackend(); CastHub.backendFactory = { fake }
        StartLayout.resetForTest(); StartCalendar.resetForTest()
    }

    @After fun tearDown() { CastHub.resetForTest(); CastHub.backendFactory = defaultFactory; Prefs.startLayout = ""; StartLayout.resetForTest() }

    private fun session(kind: CastHub.Kind, media: CastHub.Media): Pair<android.app.Activity, V725CastTest.FakeLocal> {
        val act = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val local = V725CastTest.FakeLocal()
        CastHub.attach(act, kind, local)
        fake.publish(listOf(tv)); idle()
        CastHub.start(act, kind, tv, media, local)
        fake.cb!!(CastHub.Result.Playing(tv)); idle()
        assertTrue(CastHub.casting); assertEquals(1, local.paused)
        return act to local
    }

    @Test fun droppedConnectionResumesSameSessionFromLastPosition() {
        val (act, local) = session(CastHub.Kind.STREMIO, CastHub.Media("http://a/film.mp4", "Film", positionMs = 10_000))
        fake.pos = 300_000
        // zerwana sesja (sieć) – bez powrotu do odtwarzania lokalnego; ponowne wczytanie dopiero po opóźnieniu
        fake.cb!!(CastHub.Result.Ended(300_000, finished = false)); idle(200)
        assertTrue(CastHub.casting); assertEquals(-1L, local.resumedAt); assertEquals(1, fake.casts.size)
        assertEquals(CastHub.RECONNECTING, CastHub.lastMessage)
        idle(CastHub.RECOVER_DELAYS[0] + 100)
        assertEquals(2, fake.casts.size); assertEquals(300_000, fake.casts[1].second.positionMs); assertEquals(tv, fake.casts[1].first)
        // urządzenie chwilowo niedostępne – kolejne próby, sesja trwa
        fake.cb!!(CastHub.Result.Failed("Urządzenie jest już niedostępne")); idle(CastHub.RECOVER_DELAYS[1] + 100)
        assertEquals(3, fake.casts.size); assertTrue(CastHub.casting); assertEquals(-1L, local.resumedAt)
        // brak odpowiedzi – następna próba po limicie połączenia
        idle(CastHub.CONNECT_TIMEOUT_MS + CastHub.RECOVER_DELAYS[2] + 200)
        assertEquals(4, fake.casts.size)
        fake.cb!!(CastHub.Result.Playing(tv)); idle()
        assertEquals(CastHub.RECONNECTED, CastHub.lastMessage); assertEquals(1, local.paused)
        // dopiero ręczne zakończenie oddaje odtwarzanie
        fake.pos = 420_000
        CastHub.stopCasting(); idle()
        assertFalse(CastHub.casting); assertEquals(420_000, local.resumedAt)
        assertFalse("wyszukiwanie kończy się z sesją dopiero bez ekranu odtwarzacza", !fake.discovering)
        CastHub.detach(act); assertFalse(fake.discovering)
    }

    @Test fun liveStreamEndIsReloadedAndOnlyDeliberateEndsFinish() {
        CastHub.recoverInstant = true
        val (act, local) = session(CastHub.Kind.LIVE, CastHub.Media("http://a/live/1.ts", "Kanał", live = true))
        // „koniec materiału” strumienia na żywo (urwane źródło) – ten sam kanał od nowa
        fake.cb!!(CastHub.Result.Ended(0, finished = true)); idle()
        assertTrue(CastHub.casting); assertEquals(2, fake.casts.size); assertEquals(-1L, local.resumedAt)
        fake.cb!!(CastHub.Result.Playing(tv)); idle()
        // błąd odtwarzania w trakcie – też wznowienie
        fake.cb!!(CastHub.Result.Failed("nie może odtworzyć")); idle()
        assertTrue(CastHub.casting); assertEquals(3, fake.casts.size)
        fake.cb!!(CastHub.Result.Playing(tv)); idle()
        // zamknięcie na odbiorniku – koniec, odtwarzanie wraca
        fake.cb!!(CastHub.Result.Ended(0, finished = false, byReceiver = true)); idle()
        assertFalse(CastHub.casting); assertEquals(0L, local.resumedAt)
        CastHub.detach(act)
        // film: naturalny koniec kończy przesyłanie
        val (act2, l2) = session(CastHub.Kind.STREMIO, CastHub.Media("http://a/film.mp4", "Film"))
        fake.cb!!(CastHub.Result.Ended(5_400_000, finished = true)); idle()
        assertFalse(CastHub.casting); assertEquals(5_400_000, l2.resumedAt)
        CastHub.detach(act2)
    }

    @Test fun proxyRangeAndCalendarViews() {
        assertEquals(1000L, CastProxy.rangeStart("bytes 1000-1999/5000", null))
        assertEquals(250L, CastProxy.rangeStart(null, "bytes=250-"))
        assertEquals(0L, CastProxy.rangeStart(null, null))
        val wed = LocalDate.of(2026, 12, 9)
        val three = StartCalendar.days(StartCalendar.VIEW_3DAYS, wed)
        assertEquals(listOf(wed, wed.plusDays(1), wed.plusDays(2)), three); assertEquals(3, StartCalendar.columns(StartCalendar.VIEW_3DAYS))
        val four = StartCalendar.days(StartCalendar.VIEW_4WEEKS, wed)
        assertEquals(28, four.size); assertEquals(LocalDate.of(2026, 12, 7), four.first()); assertTrue(wed in four)
        assertTrue(StartCalendar.isGrid(StartCalendar.VIEW_4WEEKS)); assertTrue(StartCalendar.isGrid(StartCalendar.VIEW_MONTH)); assertFalse(StartCalendar.isGrid(StartCalendar.VIEW_WEEK))
        assertEquals(7, StartCalendar.columns(StartCalendar.VIEW_WEEK))
        assertEquals("TVP Sport · Ekstraklasa", StartCalendar.Event("m:1", 1, 2, "A – B", "Ekstraklasa", StartCalendar.MATCH, tv = "TVP Sport").place)
        assertEquals("Polsat", StartCalendar.Event("tv:1", 1, 2, "Film", "Polsat", StartCalendar.TV).place)
    }

    @Test fun calendarLookInfoAndKindFilterAreSavedPerSection() {
        val s = StartLayout.add(StartLayout.CALENDAR, StartCalendar.VIEW_3DAYS)!!
        assertEquals(StartLayout.CAL_TILES, s.style.cal); assertTrue(StartLayout.calShows(s.style, StartCalendar.MATCH))
        StartLayout.setStyle(s.id) { it.copy(cal = StartLayout.CAL_CIRCLES, calInfo = StartLayout.CAL_INFO_FULL, calHide = 1 shl 1) }
        StartLayout.resetForTest()       // odczyt z zapisu
        val st = StartLayout.section(s.id)!!.style
        assertEquals(StartLayout.CAL_CIRCLES, st.cal); assertEquals(StartLayout.CAL_INFO_FULL, st.calInfo)
        assertFalse(StartLayout.calShows(st, StartCalendar.MATCH)); assertTrue(StartLayout.calShows(st, StartCalendar.TV)); assertTrue(StartLayout.calShows(st, "inne"))
        // stary zapis bez nowych pól – wartości domyślne
        assertEquals(StartLayout.DEFAULT_STYLE, StartLayout.decode("[{\"id\":\"calendar\",\"t\":\"calendar\",\"a\":\"week\"}]").single().style)
        // szczegóły automatyczne: wąska komórka – znaczniki, zwykła – tytuły, duży rozmiar / trzy dni – pełne z kanałem
        assertEquals(StartLayout.CAL_INFO_DOTS, StartScreen.calInfo(StartLayout.CAL_INFO_AUTO, narrow = true, threeDays = false, scale = 2f))
        assertEquals(StartLayout.CAL_INFO_TITLES, StartScreen.calInfo(StartLayout.CAL_INFO_AUTO, narrow = false, threeDays = false, scale = 1f))
        assertEquals(StartLayout.CAL_INFO_FULL, StartScreen.calInfo(StartLayout.CAL_INFO_AUTO, narrow = false, threeDays = false, scale = 1.25f))
        assertEquals(StartLayout.CAL_INFO_FULL, StartScreen.calInfo(StartLayout.CAL_INFO_AUTO, narrow = false, threeDays = true, scale = 0.8f))
        assertEquals(StartLayout.CAL_INFO_TITLES, StartScreen.calInfo(StartLayout.CAL_INFO_TITLES, narrow = true, threeDays = true, scale = 2f))
        assertEquals(3, StartScreen.calLines(90.dp, 30.dp)); assertEquals(0, StartScreen.calLines((-4).dp, 30.dp))
        // nowe rodzaje sekcji i źródła STube
        listOf(StartLayout.TV_PRIME, StartLayout.TV_MOVIES, StartLayout.RECORDINGS).forEach { assertNotNull(it, StartLayout.kind(it)) }
        assertTrue(StartLayout.YT_SOURCES.any { it.first == StartLayout.YT_CONTINUE } && StartLayout.YT_SOURCES.any { it.first == StartLayout.YT_LATER })
        assertEquals("Filmy w TV – Ulubione", StartContent.titleOf(StartLayout.Section("x", StartLayout.TV_MOVIES, StartLayout.SRC_FAV)))
    }

    @Test fun primeTimeAndMovieRules() {
        val z = java.time.ZoneId.systemDefault()
        fun at(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(z).toInstant().toEpochMilli()
        val day = LocalDate.of(2026, 12, 9)
        val (from, to) = StartContent.primeWindow(at(day, 15))
        assertEquals(at(day, 19, 30), from); assertEquals(at(day, 22, 30), to)
        assertEquals(at(day.plusDays(1), 19, 30), StartContent.primeWindow(at(day, 23, 10)).first)
        val news = Programme(at(day, 19, 30), at(day, 20, 0), "Wiadomości")
        val film = Programme(at(day, 20, 5), at(day, 22, 10), "Wielki film", category = "Film / Thriller")
        val late = Programme(at(day, 22, 40), at(day, 23, 59), "Późny film", category = "Film")
        assertEquals(film, StartContent.primePick(listOf(news, film, late), from, to, at(day, 15)))
        assertNull("zakończona audycja nie jest pokazywana", StartContent.primePick(listOf(news, film), from, to, at(day, 22, 20)))
        assertTrue(StartContent.isMovie(film))
        assertFalse(StartContent.isMovie(news))
        assertFalse(StartContent.isMovie(Programme(at(day, 20), at(day, 21, 30), "Serial", category = "Serial kryminalny")))
        assertFalse(StartContent.isMovie(Programme(at(day, 20), at(day, 20, 40), "Krótki", category = "Film")))
        assertFalse(StartContent.isMovie(film.copy(episode = "S1E2")))
    }
}
