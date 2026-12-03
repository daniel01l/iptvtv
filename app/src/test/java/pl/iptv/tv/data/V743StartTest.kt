package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * (Po 7.40) Pulpit Start – model nowych sekcji: sport rozdzielony na „na żywo” / „nadchodzące” (migracja dawnej wspólnej
 * sekcji), edytowalny górny pasek, wygląd kafelka (logo na całym kafelku, kształt), skróty kart Ustawień, kalendarz
 * (scalanie wydarzeń, siatki dni) oraz parsery tabeli i terminarza.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V743StartTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() {
        Prefs.init(ctx)
        Prefs.startLayout = ""; Prefs.startBar = ""; Prefs.startBarLook = 0; Prefs.startBarClock = true
        Prefs.startCalendar = "[]"; Prefs.startCalendarHidden = emptyList()
        StartLayout.resetForTest(); StartCalendar.resetForTest()
    }
    @After fun tearDown() {
        Prefs.startLayout = ""; Prefs.startBar = ""; Prefs.startBarLook = 0; Prefs.startBarClock = true; Prefs.startCalendar = "[]"; Prefs.startCalendarHidden = emptyList()
        StartLayout.resetForTest(); StartCalendar.resetForTest()
    }

    @Test fun oldSportSectionBecomesLiveAndUpcomingKeepingLook() {
        Prefs.startLayout = """[{"id":"fav","t":"fav","a":""},{"id":"sport","t":"sport","a":"","n":"Mój sport","s":{"sc":2,"g":2}},{"id":"x","t":"nieznany"}]"""
        StartLayout.resetForTest()
        val l = StartLayout.sections()
        assertEquals(listOf(StartLayout.FAV, StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT), l.map { it.type })
        assertEquals(listOf("fav", "sport", "sport_next"), l.map { it.id })
        assertEquals("Mój sport", l[1].title); assertEquals("", l[2].title)
        assertEquals(2, l[1].style.scale); assertEquals(2, l[2].style.scale); assertEquals(2, l[2].style.gap)
        // zapis po zmianie już w nowych rodzajach; ponowny odczyt bez duplikatów
        StartLayout.setArg("sport_next", StartLayout.SRC_FAV)
        StartLayout.resetForTest()
        assertEquals(listOf("fav", "sport", "sport_next"), StartLayout.sections().map { it.id })
        assertEquals(StartLayout.SRC_FAV, StartLayout.section("sport_next")!!.arg)
        // obu rodzajów może być kilka (różne kanały), dawnego rodzaju nie da się już dodać
        assertTrue(StartLayout.canAdd(StartLayout.SPORT_LIVE)); assertNull(StartLayout.add(StartLayout.SPORT))
        assertTrue(StartLayout.SPORT_LIVE in StartLayout.CONFIGURABLE && StartLayout.SPORT_NEXT in StartLayout.CONFIGURABLE)
    }

    @Test fun topBarOrderVisibilityLookAndBackup() {
        assertEquals(StartLayout.BAR_DEFAULT, StartLayout.bar())
        val v0 = StartLayout.changes.value
        StartLayout.setBar(listOf(StartLayout.BAR_WEATHER, StartLayout.BAR_NET, "nieznana", StartLayout.BAR_UPDATE))
        assertTrue(StartLayout.changes.value > v0)
        // „Edytuj pulpit” zawsze na pasku
        assertEquals(listOf(StartLayout.BAR_WEATHER, StartLayout.BAR_NET, StartLayout.BAR_UPDATE, StartLayout.BAR_EDIT), StartLayout.bar())
        assertTrue(StartLayout.moveBar(StartLayout.BAR_UPDATE, -5))
        assertEquals(StartLayout.BAR_UPDATE, StartLayout.bar().first())
        assertFalse(StartLayout.moveBar(StartLayout.BAR_UPDATE, -1))
        StartLayout.removeBar(StartLayout.BAR_EDIT); assertTrue(StartLayout.BAR_EDIT in StartLayout.bar())
        StartLayout.removeBar(StartLayout.BAR_NET); assertFalse(StartLayout.BAR_NET in StartLayout.bar())
        StartLayout.setBar(StartLayout.BAR_ITEMS.map { it.first }); assertEquals(StartLayout.BAR_MAX, StartLayout.bar().size)
        StartLayout.barLook = 2; StartLayout.barClock = false
        StartLayout.setBar(listOf(StartLayout.BAR_SCORES, StartLayout.BAR_EDIT))
        val json = StartLayout.exportJson()
        StartLayout.resetAll()
        assertEquals(StartLayout.BAR_DEFAULT, StartLayout.bar()); assertEquals(0, StartLayout.barLook); assertTrue(StartLayout.barClock)
        assertTrue(StartLayout.importJson(json))
        assertEquals(listOf(StartLayout.BAR_SCORES, StartLayout.BAR_EDIT), StartLayout.bar()); assertEquals(2, StartLayout.barLook); assertFalse(StartLayout.barClock)
    }

    @Test fun tileLookCoverShapeSizesAndSettingsShortcuts() {
        val s = StartLayout.add(StartLayout.CHANNELS, StartLayout.SRC_FAV)!!
        StartLayout.setStyle(s.id) { it.copy(cover = StartLayout.COVER_CROP, shape = StartLayout.SHAPE_CIRCLE, scale = 5) }
        StartLayout.resetForTest()
        val st = StartLayout.section(s.id)!!.style
        assertEquals(StartLayout.COVER_CROP, st.cover); assertEquals(StartLayout.SHAPE_CIRCLE, st.shape); assertEquals(2f, st.scaleFactor, 0.001f)
        assertFalse(st.isDefault)
        // kolejność rozmiarów w panelu: rosnąco, wszystkie indeksy
        assertEquals(StartLayout.SCALES.indices.toList(), StartLayout.SCALE_ORDER.sorted())
        assertEquals(StartLayout.SCALE_ORDER.map { StartLayout.SCALES[it] }.sorted(), StartLayout.SCALE_ORDER.map { StartLayout.SCALES[it] })
        assertTrue(StartLayout.coverFor(StartLayout.FAV) && StartLayout.coverFor(StartLayout.CHANNELS) && StartLayout.coverFor(StartLayout.SHORTCUTS))
        assertFalse(StartLayout.coverFor(StartLayout.SC_TABLE))
        // każda karta Ustawień jako kafelek + aktualizacja aplikacji
        val keys = StartLayout.sysItems().map { it.first }
        assertTrue(StartLayout.SYS_UPDATE in keys && StartLayout.SYS_WEATHER in keys)
        pl.iptv.tv.ui.SettingsActivity.TAB_NAMES.indices.forEach { assertTrue(StartLayout.SYS_SET + it in keys) }
        assertEquals("Ustawienia: Wygląd", StartLayout.sysLabel(StartLayout.SYS_SET + 1))
        val upd = StartLayout.KINDS.first { it.key == "shortcuts:update" }
        assertEquals(listOf(StartLayout.SYS_UPDATE), upd.preset)
        // tabela i kalendarz – bloki bez wyboru układu; kilka sekcji wyników naraz
        assertTrue(StartLayout.isBlock(StartLayout.SC_TABLE) && StartLayout.isBlock(StartLayout.CALENDAR))
        assertNotNull(StartLayout.add(StartLayout.SC_TABLE, "eng.1")); assertNotNull(StartLayout.add(StartLayout.SC_TABLE, "esp.1"))
        assertNotNull(StartLayout.add(StartLayout.CALENDAR, StartCalendar.VIEW_MONTH))
    }

    @Test fun calendarEventsMergeDaysAndSaving() {
        val day = 86_400_000L
        val t0 = StartCalendar.startOf(LocalDate.of(2026, 12, 3))
        fun ev(id: String, start: Long, auto: Boolean = false) = StartCalendar.Event(id, start, start + 3_600_000L, id, kind = StartCalendar.MATCH, auto = auto)
        val saved = listOf(ev("m:1", t0 + 10 * 3_600_000L), ev("n:1", t0 + 3 * day))
        val auto = listOf(ev("m:1", t0 + 10 * 3_600_000L, true), ev("m:2", t0 + day, true), ev("m:3", t0 + 2 * day, true), ev("m:9", t0 + 40 * day, true))
        val merged = StartCalendar.merge(saved, auto, listOf("m:3"), t0, t0 + 7 * day)
        assertEquals(listOf("m:1", "m:2", "n:1"), merged.map { it.id })
        assertFalse("zapisane ma pierwszeństwo przed automatycznym", merged.first().auto)
        assertEquals(listOf("m:2"), StartCalendar.onDay(merged, LocalDate.of(2026, 12, 4)).map { it.id })

        val today = LocalDate.of(2026, 12, 3)
        assertEquals(7, StartCalendar.days(StartCalendar.VIEW_WEEK, today).size)
        assertEquals(today, StartCalendar.days(StartCalendar.VIEW_2WEEKS, today).first()); assertEquals(14, StartCalendar.days(StartCalendar.VIEW_2WEEKS, today).size)
        val month = StartCalendar.days(StartCalendar.VIEW_MONTH, today)
        assertEquals(0, month.size % 7); assertEquals(1, month.first().dayOfWeek.value); assertEquals(7, month.last().dayOfWeek.value)
        assertTrue(LocalDate.of(2026, 12, 1) in month && LocalDate.of(2026, 12, 31) in month && today in month)
        assertEquals(today, StartCalendar.dayOf(StartCalendar.dayKey(today))); assertEquals(20261203, StartCalendar.dayKey(today))

        // zapis: dodanie, brak duplikatu, usunięcie; ukryte automatyczne wraca po ręcznym dodaniu
        StartCalendar.nowForTest = t0
        val v0 = StartCalendar.changes.value
        val note = StartCalendar.noteEvent(" Urodziny ", t0 + 5 * 3_600_000L)
        assertTrue(StartCalendar.add(note)); assertFalse(StartCalendar.add(note)); assertTrue(StartCalendar.has(note.id))
        assertEquals("Urodziny", StartCalendar.saved().single().title)
        assertTrue(StartCalendar.changes.value > v0)
        StartCalendar.hide("m:7"); assertTrue("m:7" in StartCalendar.hidden())
        assertTrue(StartCalendar.add(ev("m:7", t0 + day, true))); assertFalse("m:7" in StartCalendar.hidden()); assertFalse(StartCalendar.saved().first { it.id == "m:7" }.auto)
        StartCalendar.remove(note.id); assertFalse(StartCalendar.has(note.id))
        // odczyt po restarcie; dawne wydarzenia znikają same
        StartCalendar.resetForTest(); StartCalendar.nowForTest = t0
        assertEquals(listOf("m:7"), StartCalendar.saved().map { it.id })
        StartCalendar.resetForTest(); StartCalendar.nowForTest = t0 + 10 * day
        assertTrue(StartCalendar.saved().isEmpty())
    }

    @Test fun standingsAndTeamScheduleParsers() {
        fun entry(id: String, name: String, rank: Int, p: Int, w: Int, d: Int, l: Int, gf: Int, ga: Int, pts: Int) =
            """{"team":{"id":"$id","displayName":"$name FC","shortDisplayName":"$name","logos":[{"href":"http://l/$id.png"}]},"stats":[{"name":"rank","value":$rank},
               {"name":"gamesPlayed","value":$p},{"name":"wins","value":$w},{"name":"ties","value":$d},{"name":"losses","value":$l},{"name":"pointsFor","value":$gf},
               {"name":"pointsAgainst","value":$ga},{"name":"points","value":$pts}]}"""
        val espn = JSONObject("""{"children":[{"standings":{"entries":[${entry("20", "Bravo", 2, 14, 8, 3, 3, 22, 15, 27)},${entry("10", "Alfa", 1, 14, 10, 3, 1, 30, 10, 33)}]}}]}""")
        val rows = ScoreData.espnStandings(espn)
        assertEquals(listOf("Alfa", "Bravo"), rows.map { it.team })
        assertEquals(33, rows[0].points); assertEquals("+20", rows[0].diffLabel); assertEquals("http://l/10.png", rows[0].logo); assertEquals(3, rows[1].losses)

        val af = JSONObject("""{"response":[{"league":{"standings":[[{"rank":1,"team":{"id":7,"name":"Lech","logo":"x"},"points":30,"all":{"played":15,"win":9,"draw":3,"lose":3,"goals":{"for":25,"against":14}}}]]}}]}""")
        ScoreData.afStandings(af).single().let { assertEquals("Lech", it.team); assertEquals("7", it.teamId); assertEquals(11, it.diff); assertEquals(15, it.played) }
        assertTrue(ScoreData.afStandings(JSONObject("{}")).isEmpty())

        // terminarz drużyny: stan w „competitions”, wynik jako obiekt, logo w tablicy
        val league = Scores.league("eng.1")!!
        val sched = JSONObject("""{"events":[
            {"id":"1","date":"2026-11-29T15:00Z","competitions":[{"status":{"type":{"state":"post"}},"competitors":[
                {"homeAway":"home","team":{"id":"10","displayName":"Alfa","logos":[{"href":"http://l/10.png"}]},"score":{"value":2.0,"displayValue":"2"}},
                {"homeAway":"away","team":{"id":"20","displayName":"Bravo"},"score":{"value":1.0,"displayValue":"1"}}]}]},
            {"id":"2","date":"2026-12-06T17:30Z","competitions":[{"status":{"type":{"state":"pre"}},"competitors":[
                {"homeAway":"home","team":{"id":"30","displayName":"Charlie"}},{"homeAway":"away","team":{"id":"10","displayName":"Alfa"}}]}]},
            {"id":"zepsuty"}]}""")
        val ms = Scores.espnEvents(sched, league)
        assertEquals(2, ms.size)
        assertEquals(Scores.State.POST, ms[0].state); assertEquals(2, ms[0].hs); assertEquals(1, ms[0].aws); assertEquals("http://l/10.png", ms[0].homeLogo)
        assertEquals(Scores.State.PRE, ms[1].state); assertNull(ms[1].hs); assertTrue(ms[1].start > ms[0].start)

        // parametr sekcji drużyny i wydarzenie kalendarza z meczu
        val arg = ScoreData.teamArg(league, "10", "Alfa")
        ScoreData.teamOf(arg)!!.let { assertEquals("eng.1", it.league.id); assertEquals("10", it.teamId); assertEquals("Alfa", it.name) }
        assertNull(ScoreData.teamOf("brak|1|x")); assertNull(ScoreData.teamOf("eng.1||x"))
        StartCalendar.matchEvent(ms[1], auto = true).let { e ->
            assertEquals("m:2", e.id); assertEquals("Charlie – Alfa", e.title); assertEquals("Premier League", e.sub); assertTrue(e.auto); assertEquals(StartCalendar.MATCH, e.kind)
        }
        assertTrue(ScoreData.supports(league)); assertFalse(ScoreData.supports(Scores.LEAGUES.first { it.tsdb > 0 }))
    }
}
