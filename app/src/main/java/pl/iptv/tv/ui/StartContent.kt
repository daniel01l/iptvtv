package pl.iptv.tv.ui

import androidx.compose.ui.graphics.asImageBitmap
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.Channel
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Programme
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.ScoreData
import pl.iptv.tv.data.Scores
import pl.iptv.tv.data.StartCalendar
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StartLayout.Section
import pl.iptv.tv.data.StremioLibrary
import pl.iptv.tv.data.StremioMetaPreview
import pl.iptv.tv.data.StremioStore
import pl.iptv.tv.data.StremioTmdb
import pl.iptv.tv.data.StremioTop10
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.StubeLinks
import pl.iptv.tv.data.StubeMixes
import pl.iptv.tv.data.X25Action
import pl.iptv.tv.data.YtKeyless
import pl.iptv.tv.data.YtSession
import pl.iptv.tv.data.YtVideo
import pl.iptv.tv.ui.ModernHomeActivity.Kind
import pl.iptv.tv.ui.ModernHomeActivity.Tile

/**
 * (Po 7.40) Treść sekcji pulpitu Start dodanych w „Dostosuj ekran Start”. Sekcje nie mają własnych danych: kanały, EPG,
 * historia i konta pochodzą z tych samych repozytoriów co zakładki Telewizja / STube / Stremio ([Repository],
 * [StubeHistory], [YtSession], [StremioStore], [StremioTop10], [StremioLibrary]) – ulubione, postęp oglądania i subskrypcje
 * są więc te same w całej aplikacji. Dane sieciowe korzystają z pamięci tych repozytoriów (powrót na pulpit nie pobiera
 * od nowa); poprzednia zawartość rzędu zostaje na ekranie do chwili wczytania nowej (bez migania i gubienia fokusu).
 */
internal class StartContent(private val a: ModernHomeActivity) {

    @Immutable sealed class Item { abstract val key: String }
    /** Zwykły kafelek pulpitu ([ModernHomeActivity.Card]); [rank] – numer Top 10, [badge] – odznaka na plakacie. */
    @Immutable class TileItem(val tile: Tile, val rank: Int = 0, val badge: String = "") : Item() { override val key get() = tile.key }
    /** „Co teraz leci”: bieżąca audycja z postępem i następną pozycją. */
    @Immutable class NowItem(override val key: String, val channel: Channel, val logo: String, val title: String, val start: Long, val end: Long,
                             val live: Boolean, val next: String) : Item()
    /** „Program TV”: kanał i najbliższe audycje ([lines]: godzina, tytuł; pierwsza – trwająca). */
    @Immutable class GuideItem(override val key: String, val channel: Channel, val logo: String, val lines: List<Pair<String, String>>, val hasCurrent: Boolean) : Item()
    /** Transmisja sportowa: trwająca ([live]) albo nadchodząca ([whenLabel]). */
    @Immutable class SportItem(override val key: String, val channel: Channel, val logo: String, val title: String, val desc: String,
                               val start: Long, val end: Long, val live: Boolean, val whenLabel: String, val programme: Programme) : Item()
    /** Mecz z wyników: [label] – minuta / „KONIEC” / termin, [league] – nazwa rozgrywek. */
    @Immutable class MatchItem(override val key: String, val match: Scores.Match, val label: String, val league: String) : Item()
    /** Tabela ligi (jeden blok na całą szerokość); [followed] – obserwowane drużyny (wyróżnione). */
    @Immutable class TableItem(override val key: String, val league: Scores.League, val rows: List<ScoreData.StandRow>, val followed: Set<String>) : Item()
    /** Wydarzenie kalendarza na liście („agenda”). */
    @Immutable class EventItem(override val key: String, val event: StartCalendar.Event, val whenLabel: String) : Item()
    /** Kalendarz w siatce: wydarzenia zakresu widoku [view] (dni liczy ekran). */
    @Immutable class CalItem(override val key: String, val view: String, val events: List<StartCalendar.Event>) : Item()

    /** [sig] – skrót treści: rząd o tej samej treści nie jest podmieniany (bez przerysowania i ponownego wczytywania obrazów). */
    /** (Po 7.42) Pole wyszukiwania ([query] puste) albo pigułka ostatnio szukanej frazy. */
    @Immutable class SearchItem(override val key: String, val kind: String, val query: String) : Item()
    @Immutable class Row(val items: List<Item>, val sig: String = "")

    private fun sigOf(items: List<Item>) = items.joinToString("\u0001") { x ->
        when (x) {
            is TileItem -> x.tile.let { t -> "${t.key}\u0002${t.title}\u0002${t.sub}\u0002${t.image}\u0002${t.progStart}\u0002${(t.fraction * 100).toInt()}\u0002${x.rank}\u0002${x.badge}" }
            is NowItem -> "${x.key}\u0002${x.title}\u0002${x.start}\u0002${x.next}"
            is GuideItem -> x.key + "\u0002" + x.lines.joinToString("\u0002") { it.first + it.second }
            is SportItem -> "${x.key}\u0002${x.title}\u0002${x.live}\u0002${x.whenLabel}"
            is MatchItem -> "${x.key}\u0002${x.match.shownScore}\u0002${x.label}\u0002${x.match.state}"
            is TableItem -> x.key + "\u0002" + x.rows.joinToString("\u0002") { "${it.teamId}:${it.rank}:${it.points}:${it.played}" } + x.followed.joinToString(",")
            is EventItem -> "${x.key}\u0002${x.event.title}\u0002${x.whenLabel}\u0002${x.event.tv}"
is SearchItem -> x.key + "\u0002" + x.query
                        is CalItem -> x.view + "\u0002" + x.events.joinToString("\u0002") { it.id + it.start + it.title + it.tv } + "\u0002" + StartCalendar.dayKey(StartCalendar.dateOf(System.currentTimeMillis()))
        }
    }

    /** Wczytane rzędy wg identyfikatora sekcji (stan Compose – zmiana przerysowuje tylko dany rząd). */
    val rows = mutableStateMapOf<String, Row>()
    private val jobs = HashMap<String, Job>()
    private var wanted: List<Section> = emptyList()
    /** Liczba przeładowań (testy). */
    var reloads = 0; private set

    private fun start(s: Section) {
        jobs.remove(s.id)?.cancel()
        jobs[s.id] = a.lifecycleScope.launch {
            val r = runCatching { load(s) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) android.util.Log.w("StartContent", "sekcja ${s.type}", it) }
                .getOrNull() ?: return@launch
            val sig = sigOf(r); if (rows[s.id]?.sig != sig) rows[s.id] = Row(r, sig)
        }
    }

    /** Przeładowanie sekcji treści [sections] (launcherowe pomijane); usunięte sekcje znikają ze stanu. */
    fun refresh(sections: List<Section>) {
        wanted = sections.filter { it.type !in LAUNCHER }
        rows.keys.toList().forEach { id -> if (wanted.none { it.id == id }) rows.remove(id) }
        jobs.keys.toList().forEach { id -> if (wanted.none { it.id == id }) jobs.remove(id)?.cancel() }
        if (wanted.isEmpty()) return
        reloads++
        wanted.forEach { start(it) }
    }

    /** Ponowne wczytanie tylko sekcji rodzajów [types] (wyniki na żywo, kalendarz po zmianie) – reszta pulpitu bez zmian. */
    fun reloadTypes(types: Set<String>) { wanted.filter { it.type in types }.forEach { start(it) } }
    fun hasTypes(types: Set<String>) = wanted.any { it.type in types }

    fun cancel() { jobs.values.forEach { it.cancel() }; jobs.clear() }

    // ---------------- wspólne ----------------

    private fun plain(key: String, title: String, sub: String, image: String, kind: Kind, fraction: Float = -1f, run: () -> Unit) =
        Tile(key, title, sub, image, kind, ModernHomeActivity.Feature(key, title, play = run, info = run), fraction, run = run)

    /** Pusty rząd: jeden kafelek z wyjaśnieniem i akcją (rząd nigdy nie jest pusty – nagłówek ma do czego należeć). */
    private fun hint(s: Section, icon: String, title: String, desc: String, run: () -> Unit): List<Item> =
        listOf(TileItem(a.actionTile("hint:" + s.id, icon, title, desc, run)))

    private fun logoOf(c: Channel) = c.logo.ifBlank { c.epgIcon ?: "" }
    private fun open(type: String, arg: String = "", label: String = ""): () -> Unit = { X25Actions.run(a, X25Action(type, arg, label)) }

    private fun channels(arg: String, limit: Int = CHANNEL_MAX): List<Channel> = when {
        arg == StartLayout.SRC_FAV || arg.isBlank() -> Repository.favorites()
        arg == StartLayout.SRC_RECENT -> Repository.recent(limit)
        arg.startsWith(StartLayout.SRC_KEYS) -> StartLayout.keysOf(arg).mapNotNull { Repository.byKey(it) }
        else -> Repository.channelsFor(arg)
    }.asSequence().filter { !it.hidden }.take(limit).toList()

    private fun noChannels(s: Section) = hint(s, X25Action.LIVE,
        if (s.arg == StartLayout.SRC_FAV || s.arg.isBlank()) "Brak ulubionych kanałów" else "Brak kanałów",
        if (Repository.channels.isEmpty()) "Dodaj listę kanałów w Ustawieniach." else "Dodaj kanały do ulubionych w menu kanału (★) albo zmień źródło sekcji.", open(X25Action.LIVE))

    private suspend fun load(s: Section): List<Item> = when (s.type) {
        StartLayout.CHANNELS -> channels(s.arg).map { TileItem(a.channelTile(s.id, it)) }.ifEmpty { noChannels(s) }
        StartLayout.NOW -> nowItems(s)
        StartLayout.GUIDE -> guideItems(s)
        StartLayout.SPORT -> sportItems(s, null)
        StartLayout.SPORT_LIVE -> sportItems(s, true)
        StartLayout.SPORT_NEXT -> sportItems(s, false)
        StartLayout.SC_RESULTS -> scoreItems(s)
        StartLayout.SC_ROUND -> roundItems(s)
        StartLayout.SC_TEAM -> teamItems(s, s.arg)
        StartLayout.SC_TABLE -> tableItems(s)
        StartLayout.CALENDAR -> calendarItems(s)
        StartLayout.TV_PRIME -> primeItems(s)
        StartLayout.TV_MOVIES -> movieItems(s)
        StartLayout.RECORDINGS -> recordings(s)
        StartLayout.TOP10 -> top10(s)
        StartLayout.STUBE -> stube(s)
        StartLayout.ST_CONTINUE -> StremioStore.progress(40).filter { !it.finished }.map { TileItem(a.titleTile(it)) }
            .ifEmpty { hint(s, X25Action.STREMIO, "Nic do kontynuowania", "Rozpoczęte filmy i seriale ze Stremio pojawią się tutaj.", open(X25Action.STREMIO)) }
        StartLayout.ST_LIBRARY -> library(s)
        StartLayout.CINEMA -> a.loadCinema().map { m -> TileItem(posterTile(s.id, m), badge = StremioUi.IN_CINEMAS_BADGE) }
            .ifEmpty { hint(s, X25Action.STREMIO, "Brak repertuaru", "Dodaj klucz TMDB albo włącz wtyczkę z katalogiem filmów.", open(X25Action.STREMIO)) }
        StartLayout.OTT_PORTALS -> ottPortals(s)
        StartLayout.MACROS -> macros(s)
        StartLayout.MIX -> mix(s)
        StartLayout.SEARCH_STUBE -> listOf<Item>(SearchItem("q", StartSearchUi.STUBE, "")) + runCatching { pl.iptv.tv.data.StubeHistory.suggestions("", 8) }.getOrDefault(emptyList()).mapIndexed { i, q -> SearchItem("h$i", StartSearchUi.STUBE, q) }
        StartLayout.SEARCH_STREMIO -> listOf(SearchItem("q", StartSearchUi.STREMIO, ""))
        else -> emptyList()
    }

    // ---------------- telewizja ----------------

    private fun nowItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val out = ArrayList<Item>()
        for (c in channels(s.arg, CHANNEL_MAX * 2)) {
            val p = runCatching { Repository.current(c, now) }.getOrNull() ?: continue
            val n = runCatching { Repository.next(c, now) }.getOrNull()
            a.noteEpgChange(p.end)
            out += NowItem("now:" + c.key, c, logoOf(c), p.fullTitle.ifBlank { c.name }, p.start, p.end, pl.iptv.tv.data.isActualLiveBroadcast(p),
                n?.let { NEXT_PREFIX + Fmt.time(it.start) + "  " + it.title }.orEmpty())
            if (out.size >= CHANNEL_MAX) break
        }
        return out.ifEmpty { if (channels(s.arg, 1).isEmpty()) noChannels(s) else
            hint(s, X25Action.GUIDE, "Brak programu TV", "Kanały tej sekcji nie mają programu – sprawdź adres EPG w Ustawieniach.", open(X25Action.GUIDE)) }
    }

    private fun guideItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val out = ArrayList<Item>()
        for (c in channels(s.arg, GUIDE_MAX * 2)) {
            val list = runCatching { Repository.programmesIn(c, now, now + GUIDE_WINDOW_MS) }.getOrDefault(emptyList()).take(GUIDE_LINES)
            if (list.isEmpty()) continue
            list.firstOrNull()?.let { a.noteEpgChange(it.end) }
            out += GuideItem("guide:" + c.key, c, logoOf(c), list.map { Fmt.time(it.start) to it.title }, list.first().start <= now)
            if (out.size >= GUIDE_MAX) break
        }
        return out.ifEmpty { if (channels(s.arg, 1).isEmpty()) noChannels(s) else
            hint(s, X25Action.GUIDE, "Brak programu TV", "Kanały tej sekcji nie mają programu – sprawdź adres EPG w Ustawieniach.", open(X25Action.GUIDE)) }
    }

    /**
     * Transmisje sportowe z EPG, okno [SPORT_WINDOW_MS]. [live]: true – tylko trwające, false – tylko nadchodzące, null – obie
     * grupy (dawna wspólna sekcja). Kanały: źródło sekcji ([Section.arg]) – puste = automatycznie (kanały sportowe i ulubione),
     * inaczej ulubione / grupa / wybrane kanały (wtedy każdy wskazany kanał jest traktowany jak sportowy).
     */
    private suspend fun sportItems(s: Section, live: Boolean?): List<Item> {
        val now = System.currentTimeMillis()
        val only = if (s.arg.isBlank()) null else channels(s.arg, SPORT_CHANNELS)
        val found = withContext(Dispatchers.Default) { sportScan(Repository.channels, Repository.favorites(), now, only) }
            .filter { (_, p) -> live == null || (p.start <= now) == live }
        // następna zmiana rzędu: koniec trwającej albo początek nadchodzącej transmisji
        found.minOfOrNull { (_, p) -> if (p.start > now) p.start else p.end }?.let { a.noteEpgChange(it) }
        return found.map { (c, p) ->
            val on = p.start <= now
            SportItem("sport:" + c.key + ":" + p.start, c, logoOf(c), p.fullTitle, p.desc, p.start, p.end, on, if (on) LIVE_LABEL else whenLabel(p.start, now), p)
        }.ifEmpty<List<Item>, List<Item>> {
            if (only != null && only.isEmpty()) noChannels(s)
            else hint(s, X25Action.EPG_SEARCH, when (live) { true -> "Brak transmisji na żywo"; false -> "Brak nadchodzących transmisji"; else -> "Brak transmisji sportowych" },
                if (only != null) "Wybrane kanały nie mają teraz wydarzeń sportowych w programie TV – zmień kanały sekcji." else "W programie TV najbliższych godzin nie ma wydarzeń sportowych.",
                open(X25Action.EPG_SEARCH))
        }
    }

    // ---------------- (7.46) program TV: wieczór, filmy; nagrania ----------------

    private fun tvCards(found: List<Pair<Channel, Programme>>, now: Long): List<Item> {
        // następna zmiana rzędu: koniec trwającej albo początek nadchodzącej audycji
        found.minOfOrNull { (_, p) -> if (p.start > now) p.start else p.end }?.let { a.noteEpgChange(it) }
        return found.map { (c, p) ->
            val on = p.start <= now
            SportItem("tv:" + c.key + ":" + p.start, c, logoOf(c), p.fullTitle.ifBlank { p.title }, p.desc, p.start, p.end, on, if (on) ON_LABEL else dayLabel(p.start, now), p)
        }
    }

    private fun noTv(s: Section, title: String, desc: String) = if (Repository.channels.isEmpty()) noChannels(s) else hint(s, X25Action.GUIDE, title, desc, open(X25Action.GUIDE))

    /** „Dziś wieczorem”: główna pozycja wieczoru każdego kanału sekcji (puste źródło – ulubione, a bez nich pierwsze kanały listy). */
    private suspend fun primeItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val pool = if (s.arg.isBlank()) Repository.favorites().filter { !it.hidden }.ifEmpty { Repository.channels.asSequence().filter { !it.hidden }.take(PRIME_AUTO).toList() }.take(PRIME_CHANNELS)
            else channels(s.arg, PRIME_CHANNELS)
        val (from, to) = primeWindow(now)
        val found = withContext(Dispatchers.Default) {
            pool.mapNotNull { c -> primePick(runCatching { Repository.programmesIn(c, from, to) }.getOrDefault(emptyList()), from, to, now)?.let { c to it } }
                .sortedBy { it.second.start }.take(TV_MAX)
        }
        return tvCards(found, now).ifEmpty { noTv(s, "Brak programu na wieczór", "Kanały tej sekcji nie mają programu TV na dzisiejszy wieczór – zmień kanały sekcji albo sprawdź adres EPG.") }
    }

    /** „Filmy w TV”: filmy z programu na najbliższą dobę (puste źródło – ulubione i dalej kanały listy, do [MOVIE_CHANNELS]). */
    private suspend fun movieItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val pool = if (s.arg.isBlank()) (Repository.favorites() + Repository.channels).asSequence().filter { !it.hidden }.distinctBy { it.key }.take(MOVIE_CHANNELS).toList()
            else channels(s.arg, MOVIE_CHANNELS)
        val found = withContext(Dispatchers.Default) {
            fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }.take(28)
            pool.flatMap { c -> runCatching { Repository.programmesIn(c, now, now + MOVIE_WINDOW_MS) }.getOrDefault(emptyList())
                    .filter { isMovie(it) && it.end > now + MOVIE_LEFT_MS }.map { c to it } }
                .sortedBy { it.second.start }.distinctBy { norm(it.second.title) + "/" + it.second.start / 600_000L }.take(TV_MAX)
        }
        return tvCards(found, now).ifEmpty { noTv(s, "Brak filmów w programie", "W programie TV najbliższej doby nie ma pozycji oznaczonych jako film – zmień kanały sekcji.") }
    }

    private fun recordings(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val openList: () -> Unit = { a.startActivity(SettingsActivity.intentFrom(a).putExtra("tab", ModernHomeActivity.REC_SETTINGS_TAB)) }
        val all = runCatching { pl.iptv.tv.data.Recordings.all() }.getOrDefault(emptyList()).take(REC_MAX)
        if (all.isEmpty()) return hint(s, ModernIcons.REC, "Brak nagrań", "Nagrywanie włączysz w programie TV albo w menu kanału – nagrania pojawią się tutaj.", openList)
        return all.map { j ->
            val R = pl.iptv.tv.data.RecJob.Companion
            val sub = when (j.state) {
                R.RECORDING -> "Nagrywanie trwa · " + j.channelName
                R.SCHEDULED -> "Zaplanowane · " + dayLabel(j.start, now)
                R.FAILED -> "Nieudane · " + j.channelName
                else -> j.channelName + " · " + shortDate(j.start) + " " + Fmt.time(j.start)
            }
            TileItem(a.actionTile("rec:" + j.id, ModernIcons.REC, j.title.ifBlank { j.channelName }, sub) {
                val f = java.io.File(j.file)
                if (j.state != R.SCHEDULED && j.file.isNotBlank() && f.exists() && f.length() > 0)
                    a.startActivity(Intent(a, RecordingPlayerActivity::class.java).putExtra(RecordingPlayerActivity.EXTRA_FILE, j.file))
                else openList()
            })
        }
    }

    // ---------------- wyniki ----------------

    private fun openScoreSettings(): () -> Unit = { a.startActivity(SettingsActivity.intentFrom(a).putExtra("tab", SCORES_TAB)) }
    private fun pickLeague(s: Section) = hint(s, PlayerIcon.SPORT, "Wybierz ligę", "Wskaż rozgrywki w „Konfiguruj źródło”.") { StartCustomizeUi.configure(a, s) }
    private fun noData(s: Section, l: Scores.League?) = hint(s, PlayerIcon.SPORT, "Brak danych", when {
        l != null && !ScoreData.supports(l) -> "Te rozgrywki wymagają klucza API-Football (Ustawienia → Wyniki i pogoda)."
        else -> "Nie udało się pobrać danych – spróbuj później."
    }, openScoreSettings())

    private fun matchItems(sectionId: String, list: List<Scores.Match>, now: Long): List<Item> =
        list.distinctBy { it.id }.take(MATCH_MAX).map { m -> MatchItem("m:$sectionId:${m.id}", m, matchLabel(m, now), StartCalendar.leagueLabel(m.leagueName)) }

    private fun order(l: List<Scores.Match>) = l.sortedWith(compareBy<Scores.Match>({ when (it.state) { Scores.State.LIVE -> 0; Scores.State.PRE -> 1; else -> 2 } },
        { if (it.state == Scores.State.POST) -it.start else it.start }))

    /** Wyniki: obserwowane (jak pasek wyników w odtwarzaczu), wybrana liga (dziś + ostatnie) albo drużyna. */
    private suspend fun scoreItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        if (s.arg.startsWith(StartLayout.SC_TEAM_PREFIX)) return teamItems(s, s.arg.removePrefix(StartLayout.SC_TEAM_PREFIX))
        if (s.arg.startsWith(StartLayout.SC_LEAGUE)) {
            val l = Scores.league(s.arg.removePrefix(StartLayout.SC_LEAGUE)) ?: return pickLeague(s)
            if (!ScoreData.supports(l)) return noData(s, l)
            val today = runCatching { ScoreData.today(l) }.getOrDefault(emptyList())
            val recent = runCatching { ScoreData.recent(l) }.getOrDefault(emptyList())
            val next = if (today.isEmpty()) runCatching { ScoreData.upcoming(l) }.getOrDefault(emptyList()).take(6) else emptyList()
            return matchItems(s.id, order(today) + next + recent.filter { r -> today.none { it.id == r.id } }, now).ifEmpty { noData(s, l) }
        }
        if (Scores.follows.isEmpty()) return hint(s, PlayerIcon.SPORT, "Brak obserwowanych", "Dodaj ligi lub drużyny w Ustawienia → Wyniki i pogoda albo wskaż ligę w źródle sekcji.", openScoreSettings())
        val list = if (Scores.last.isEmpty() || now - Scores.lastAt > SCORES_STALE_MS || Scores.due(now)) runCatching { Scores.fetch() }.getOrDefault(Scores.last) else Scores.last
        return matchItems(s.id, list, now).ifEmpty { hint(s, PlayerIcon.SPORT, "Dziś bez meczów", "Obserwowane ligi i drużyny nie grają dzisiaj – terminarz pokaże sekcja „Nadchodząca kolejka”.", openScoreSettings()) }
    }

    private suspend fun roundItems(s: Section): List<Item> {
        val l = Scores.league(s.arg) ?: return pickLeague(s)
        if (!ScoreData.supports(l)) return noData(s, l)
        val list = runCatching { ScoreData.upcoming(l) }.getOrNull() ?: return noData(s, l)
        return matchItems(s.id, list, System.currentTimeMillis()).ifEmpty { hint(s, PlayerIcon.SPORT, "Brak zaplanowanych meczów", "W najbliższych dniach ta liga nie gra.", openScoreSettings()) }
    }

    private suspend fun teamItems(s: Section, arg: String): List<Item> {
        val t = ScoreData.teamOf(arg) ?: return hint(s, PlayerIcon.SPORT, "Wybierz drużynę", "Wskaż drużynę w „Konfiguruj źródło”.") { StartCustomizeUi.configure(a, s) }
        if (!ScoreData.supports(t.league)) return noData(s, t.league)
        val list = runCatching { ScoreData.team(t.league, t.teamId) }.getOrNull() ?: return noData(s, t.league)
        return matchItems(s.id, list, System.currentTimeMillis()).ifEmpty { noData(s, t.league) }
    }

    private suspend fun tableItems(s: Section): List<Item> {
        val l = Scores.league(s.arg) ?: return pickLeague(s)
        if (!ScoreData.supports(l)) return noData(s, l)
        val rows = runCatching { ScoreData.standings(l) }.getOrNull().orEmpty()
        if (rows.isEmpty()) return noData(s, l)
        return listOf(TableItem("table:" + s.id, l, rows, Scores.follows.filter { it.league == l.id }.mapNotNull { it.team }.toSet()))
    }

    // ---------------- kalendarz ----------------

    private suspend fun calendarItems(s: Section): List<Item> {
        val now = System.currentTimeMillis()
        val view = s.arg.ifBlank { StartCalendar.VIEW_WEEK }
        val today = StartCalendar.dateOf(now)
        // bieżący wygląd sekcji (filtr rodzajów wydarzeń zmieniany w panelu edycji bez zmiany źródła)
        @Suppress("NAME_SHADOWING") val s = StartLayout.section(s.id) ?: s
        if (view == StartCalendar.VIEW_AGENDA) {
            val events = StartCalendar.events(now - 2 * 3_600_000L, now + AGENDA_DAYS * 86_400_000L).filter { StartLayout.calShows(s.style, it.kind) }.take(AGENDA_MAX)
            return listOf<Item>(TileItem(a.actionTile("cal:add:" + s.id, PlayerIcon.PLUS, "Dodaj do kalendarza", "Transmisja z programu TV, mecz albo własna notatka") {
                StartCalendarUi.day(a, today) })) + events.map { e -> EventItem("ev:" + s.id + ":" + e.id, e, dayLabel(e.start, now)) }
        }
        val days = StartCalendar.days(view, today)
        val events = StartCalendar.events(StartCalendar.startOf(days.first()), StartCalendar.startOf(days.last().plusDays(1))).filter { StartLayout.calShows(s.style, it.kind) }
        // rząd zmienia się o północy (nowy „dzisiejszy” dzień)
        a.noteEpgChange(StartCalendar.startOf(today.plusDays(1)))
        return listOf(CalItem("cal:" + s.id, view, events))
    }

    // ---------------- Stremio / TMDB ----------------

    private fun posterTile(sectionId: String, m: StremioMetaPreview, sub: String = ""): Tile =
        plain("$sectionId:${m.id}", m.name.ifBlank { "Stremio" }, sub.ifBlank { m.releaseInfo.ifBlank { if (m.type == "series") "Serial" else "Film" } }, m.poster, Kind.POSTER) { a.openMeta(m) }

    private fun specOf(arg: String): StremioTop10.RowSpec? {
        val key = arg.substringBefore('/'); val type = arg.substringAfter('/', "movie")
        val p = StremioTop10.PLATFORMS.firstOrNull { it.key == key } ?: return null
        return StremioTop10.RowSpec(p, if (type == "series") "series" else "movie")
    }

    private suspend fun top10(s: Section): List<Item> {
        val key = { TmdbKeyUi.show(a) { a.startScreen.reload() } }
        if (!StremioTmdb.available) return hint(s, ModernIcons.INFO, "Top 10 wymaga klucza TMDB", "Dodaj bezpłatny klucz TMDB – ranking platform pojawi się tutaj.", key)
        val spec = specOf(s.arg) ?: return hint(s, X25Icons.EDIT, "Wybierz platformę", "Wskaż platformę w „Konfiguruj źródło”.") { StartCustomizeUi.configure(a, s) }
        StremioTop10.init(a)
        fun items(l: List<StremioMetaPreview>) = l.take(StremioTop10.SIZE).mapIndexed { i, m -> TileItem(posterTile(s.id, m), rank = i + 1) }
        val cached = withContext(Dispatchers.IO) { StremioTop10.cached(spec)?.items.orEmpty() }
        // zapis od razu na ekran, nieaktualny odświeżany w tle
        if (cached.isNotEmpty()) rows[s.id] = Row(items(cached))
        val fresh = if (cached.isEmpty() || StremioTop10.isStale(spec)) runCatching { StremioTop10.refresh(spec) }.getOrNull().orEmpty() else cached
        return items(fresh.ifEmpty { cached }).ifEmpty { hint(s, X25Action.STREMIO, "Ranking chwilowo niedostępny", "Nie udało się pobrać listy – spróbuj później.", open(X25Action.STREMIO)) }
    }

    /** Biblioteka „Do obejrzenia”; seriale z odcinkiem wydanym w ostatnich [NEW_EPISODE_DAYS] dniach i nieobejrzanym – odznaka i pierwszeństwo. */
    private suspend fun library(s: Section): List<Item> {
        val all = withContext(Dispatchers.IO) { StremioLibrary.all() }.take(LIBRARY_MAX)
        if (all.isEmpty()) return hint(s, X25Action.STREMIO, "Biblioteka jest pusta", "Dodaj tytuły przyciskiem „Do obejrzenia” w szczegółach Stremio.", open(X25Action.STREMIO))
        if (rows[s.id] == null) rows[s.id] = Row(all.map { TileItem(posterTile(s.id, it)) })
        val gate = Semaphore(3)
        val fresh = HashMap<String, String>()
        kotlinx.coroutines.coroutineScope {
            all.filter { it.type == "series" && it.id.startsWith("tt") }.take(NEW_EPISODE_CHECKS).forEach { m ->
                launch { gate.withPermit { newEpisode(m)?.let { synchronized(fresh) { fresh[m.id] = it } } } }
            }
        }
        return all.sortedByDescending { it.id in fresh }.map { m ->
            val label = fresh[m.id]
            if (label != null) TileItem(posterTile(s.id, m, label), badge = NEW_EPISODE_BADGE) else TileItem(posterTile(s.id, m))
        }
    }

    private suspend fun newEpisode(m: StremioMetaPreview): String? {
        val meta = runCatching { StremioMetas.get("series", m.id) }.getOrNull() ?: return null
        val now = System.currentTimeMillis(); val from = now - NEW_EPISODE_DAYS * 86_400_000L
        val recent = meta.videos.filter { v -> releasedMs(v.released).let { it in from..now } }
        if (recent.isEmpty()) return null
        val watched = runCatching { StremioStore.watchedIds(m.id) }.getOrDefault(emptySet())
        val v = recent.filter { it.id !in watched }.maxByOrNull { releasedMs(it.released) } ?: return null
        return if (v.season > 0 || v.episode > 0) "S${v.season}E${v.episode}" else v.title
    }

    // ---------------- STube ----------------

    private fun videoTile(sectionId: String, v: YtVideo) = plain("$sectionId:${v.id}", v.title.ifBlank { "Film" }, v.channel, v.thumb, Kind.WIDE) { X25Actions.playVideo(a, v) }

    /** „Na czasie” – to samo źródło i pamięć co rząd STube: API z kluczem, inaczej lista bez klucza (YouTube nie ma już strony trendów). */
    private suspend fun trending(): List<YtVideo> {
        if (pl.iptv.tv.data.YouTubeRepository.publicAvailable) runCatching { pl.iptv.tv.data.YouTubeRepository.cachedTrending(null, null).videos }.getOrNull()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching { YtKeyless.kiosk(YtKeyless.PODCASTS) }.getOrDefault(emptyList()).ifEmpty { runCatching { YtKeyless.kiosk(YtKeyless.MUSIC) }.getOrDefault(emptyList()) }
    }

    private suspend fun stube(s: Section): List<Item> {
        val openStube = open(X25Action.STUBE)
        fun connect() = hint(s, X25Action.STUBE, "Połącz sesję YouTube", "Rekomendacje i subskrypcje pojawią się po połączeniu konta w STube.", openStube)
        return when (s.arg) {
            StartLayout.YT_SUBS -> if (!YtSession.connected) connect() else runCatching { YtSession.subscriptions().videos }.getOrDefault(emptyList())
                .take(VIDEO_MAX).map { TileItem(videoTile(s.id, it)) }.ifEmpty { connect() }
            StartLayout.YT_TRENDING -> trending().take(VIDEO_MAX).map { TileItem(videoTile(s.id, it)) }
                .ifEmpty { hint(s, X25Action.STUBE, "Na czasie – brak danych", "Nie udało się pobrać listy – otwórz STube.", openStube) }
            StartLayout.YT_MIXES -> {
                val hist = runCatching { StubeHistory.watched(100) }.getOrDefault(emptyList())
                withContext(Dispatchers.Default) { runCatching { StubeMixes.build(hist) }.getOrDefault(emptyList()) }.take(VIDEO_MAX).map { m ->
                    TileItem(plain("${s.id}:${m.id}", m.title, m.subtitle, m.thumb, Kind.WIDE, run = open(X25Action.MIX, m.id, m.title)))
                }.ifEmpty { hint(s, X25Action.MIX, "Brak składanek", "Miksy powstają z historii oglądania w STube.", openStube) }
            }
            // (7.46) z historii STube: rozpoczęte, „Do obejrzenia później”, ostatnio oglądane
            StartLayout.YT_CONTINUE -> runCatching { StubeHistory.unfinished(VIDEO_MAX) }.getOrDefault(emptyList()).map { p ->
                TileItem(plain("${s.id}:${p.videoId}", p.title.ifBlank { "Film" }, p.channel, p.thumb, Kind.WIDE, p.fraction) { X25Actions.playVideo(a, p.toVideo()) }) }
                .ifEmpty { hint(s, X25Action.STUBE, "Nic do kontynuowania", "Rozpoczęte filmy ze STube pojawią się tutaj.", openStube) }
            StartLayout.YT_LATER -> runCatching { StubeHistory.watchLater(VIDEO_MAX) }.getOrDefault(emptyList()).map { TileItem(videoTile(s.id, it.toVideo())) }
                .ifEmpty { hint(s, X25Action.STUBE, "Lista jest pusta", "Dodaj filmy do „Do obejrzenia później” w menu kafelka STube.", openStube) }
            StartLayout.YT_HISTORY -> runCatching { StubeHistory.watched(VIDEO_MAX) }.getOrDefault(emptyList()).map { TileItem(videoTile(s.id, it.toVideo())) }
                .ifEmpty { hint(s, X25Action.STUBE, "Brak historii", "Obejrzane filmy ze STube pojawią się tutaj.", openStube) }
            StartLayout.YT_LINKS -> StubeLinks.all().map { l ->
                TileItem(plain("${s.id}:${l.id}", l.title, if (l.kind == "channel") "Kanał" else "Playlista", l.thumb, Kind.WIDE,
                    run = open(X25Action.STUBE_PLAYLIST, STubeScreen.PL_LINK + l.id, l.title)))
            }.ifEmpty { hint(s, X25Action.PLAYLISTS, "Brak zapisanych linków", "Dodaj link kanału lub playlisty w STube → Dla Ciebie → Moje linki.", openStube) }
            else -> if (!YtSession.connected) connect() else runCatching { YtSession.home().videos }.getOrDefault(emptyList())
                .take(VIDEO_MAX).map { TileItem(videoTile(s.id, it)) }.ifEmpty { connect() }
        }
    }

    // ---------------- sekcja mieszana ----------------

    /** Klucz kafelka sekcji mieszanej → element sekcji ([StartLayout.Section.items]) – menu kafelka (przesuń, nazwa, usuń). */
    val mixItems = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun mixKey(s: Section, item: String) = "x" + Integer.toHexString((s.id + "\u0000" + item).hashCode())

    /** (7.42) Kafelki sekcji mieszanej w kolejności użytkownika + „Dodaj kafelek”; elementy, których już nie ma (aplikacja, kanał), są pomijane. */
    private suspend fun mix(s: Section): List<Item> {
        val apps = if (s.items.any { it.startsWith(StartLayout.MIX_APP) }) runCatching { StartApps.load(a.applicationContext) }.getOrDefault(emptyList()) else emptyList()
        val out = ArrayList<Item>()
        for (item in s.items) {
            val key = mixKey(s, item); val v = item.drop(2)
            val t: Tile = when {
                item.startsWith(StartLayout.MIX_APP) -> apps.firstOrNull { it.id == v }?.let { app ->
                    plain(key, app.label, "Aplikacja", "", Kind.WIDE) { StartApps.launch(a, app) }.copy(bitmap = app.banner ?: app.icon) }
                item.startsWith(StartLayout.MIX_CH) -> Repository.byKey(v)?.takeIf { !it.hidden }?.let { a.channelTile(s.id, it).copy(key = key) }
                item.startsWith(StartLayout.MIX_SYS) -> a.startScreen.sysShortcut(v)?.let { x -> a.actionTile(key, "sys|" + x.icon, x.title, x.sub, x.run).copy(key = key) }
                item.startsWith(StartLayout.MIX_YT) -> StartLayout.ytOf(item)?.let { y ->
                    val mixId = y.id.startsWith(STubeScreen.PL_MIX)
                    plain(key, y.title, when { mixId -> "Miks STube"; y.id.startsWith(STubeScreen.PL_CHANNEL) -> "Kanał STube"; else -> "Playlista STube" }, y.thumb, Kind.WIDE,
                        run = if (mixId) open(X25Action.MIX, y.id.removePrefix(STubeScreen.PL_MIX), y.title) else open(X25Action.STUBE_PLAYLIST, y.id, y.title)) }
                item.startsWith(StartLayout.MIX_WEB) -> StartLayout.webOf(item)?.let { w ->
                    val icon = runCatching { pl.iptv.tv.browser.FaviconLoader.load(a.applicationContext, w.url) }.getOrNull()
                    plain(key, w.title, "Strona internetowa", "", Kind.WIDE) { a.startActivity(pl.iptv.tv.browser.BrowserActivity.kioskIntent(a, w.url, w.ua)) }
                        .copy(bitmap = icon?.asImageBitmap()) }
                else -> null
            } ?: continue
            mixItems[key] = item
            out += TileItem(s.names[item]?.let { t.copy(title = it) } ?: t)
        }
        out += TileItem(a.actionTile("mixadd:" + s.id, X25Action.APPS, StartCustomizeUi.MIX_ADD, "Aplikacja, kanał TV, skrót systemu albo playlista STube") { StartCustomizeUi.mixAdd(a, s.id) })
        return out
    }

    // ---------------- telewizja internetowa (OTT) ----------------

    /** Kafelki portali OTT: ostre logo marki, status sesji w podpisie / plakietce; klik – [pl.iptv.tv.ottbridge.OttLauncher]. */
    private suspend fun ottPortals(s: Section): List<Item> {
        val plugins = pl.iptv.tv.ottbridge.core.OttPluginRegistry.available().mapNotNull { pl.iptv.tv.ottbridge.core.OttPluginRegistry.get(it.first) }
        if (plugins.isEmpty()) return hint(s, X25Action.LIVE, "Brak platform OTT", "Platformy telewizji internetowej pojawią się tutaj.", open(X25Action.SETTINGS))
        val wPx = Ui.dp(if (pl.iptv.tv.ui.DevicePerformanceProfile.lite) 160 else 260)   // zapas na powiększenie kafelka – bez rozciągania
        val hPx = (wPx * 9 / 16)
        // prawdziwe logo portali (Sklep Play, 512 px) – równolegle, z limitem; brak sieci / wpisu → logo słowne
        val real = withContext(Dispatchers.IO) {
            kotlinx.coroutines.withTimeoutOrNull(6_000) {
                kotlinx.coroutines.coroutineScope {
                    plugins.map { p -> async { p.providerId to runCatching { pl.iptv.tv.ottbridge.OttLogos.real(a.applicationContext, p, wPx, hPx) }.getOrNull() } }
                        .map { it.await() }.toMap()
                }
            } ?: emptyMap()
        }
        return withContext(Dispatchers.Default) {
            plugins.map { p ->
                val file = pl.iptv.tv.ottbridge.export.OttM3uExporter.file(a.applicationContext, p.providerId)
                val hasFile = file.exists()
                val on = pl.iptv.tv.ottbridge.export.OttM3uExporter.isEnabled(a.applicationContext, p.providerId)
                val count = if (hasFile) runCatching { pl.iptv.tv.ottbridge.export.OttM3uExporter.parse(p.providerId, file.readText()).size }.getOrDefault(0) else 0
                val badge = when { count > 0 && on -> "W LIVE TV"; hasFile -> "GOTOWE"; p.isLoggedIn() -> "ZALOGOWANO"; else -> "" }
                val sub = when { count > 0 -> "$count kanałów"; p.isLoggedIn() -> "Odśwież kanały"; else -> "Zaloguj się" }
                val bmp = (real[p.providerId] ?: runCatching { pl.iptv.tv.ottbridge.OttLogos.bitmap(p, wPx, hPx) }.getOrNull())?.asImageBitmap()
                val run = { pl.iptv.tv.ottbridge.OttLauncher.open(a, p.providerId) }
                val tile = plain("ott:" + p.providerId, p.displayName, sub, p.logoAssetOrUrl.takeIf { it.isNotBlank() && it.startsWith("http") } ?: "", Kind.WIDE, run = run)
                    .copy(bitmap = if (p.logoAssetOrUrl.isBlank()) bmp else null)
                TileItem(tile, badge = badge)
            }
        }
    }

    // ---------------- szybkie akcje ----------------

    private suspend fun macros(s: Section): List<Item> {
        val out = ArrayList<Tile>()
        for (item in StartLayout.macroItems(s)) {
            if (item.startsWith(StartLayout.MACRO_CH)) {
                Repository.byKey(item.removePrefix(StartLayout.MACRO_CH))?.takeIf { !it.hidden }?.let { c ->
                    out += a.actionTile("m:ch:" + c.key, X25Action.CHANNEL, c.name, "Włącz kanał") { X25Actions.playChannel(a, c) } }
                continue
            }
            when (item.removePrefix(StartLayout.MACRO_ACT)) {
                "last" -> Repository.byKey(Prefs.lastChannel)?.takeIf { !it.hidden }?.let { c ->
                    out += a.actionTile("m:last", X25Action.LIVE, "Ostatni kanał", c.name) { X25Actions.playChannel(a, c) } }
                "fav" -> out += a.actionTile("m:fav", X25Action.FAVORITES, "Ulubione kanały", "Odtwarzanie ulubionych po kolei", open(X25Action.FAVORITES))
                "music" -> out += a.actionTile("m:music", ModernIcons.PLAYLIST, "Tryb muzyczny STube", "Muzyka z widokiem okładki i tekstem") {
                    Prefs.ytMusicView = true; X25Actions.run(a, X25Action(X25Action.STUBE_ROW, STubeScreen.ROW_MUSIC)) }
                "video" -> runCatching { StubeHistory.watched(1) }.getOrDefault(emptyList()).firstOrNull()?.let { v ->
                    out += a.actionTile("m:video", X25Action.STUBE, "Ostatnie wideo", v.title.ifBlank { "STube" }) { X25Actions.playVideo(a, v.toVideo()) } }
                "resume" -> runCatching { StremioStore.progress(5) }.getOrDefault(emptyList()).firstOrNull { !it.finished }?.let { t ->
                    out += a.actionTile("m:resume", X25Action.STREMIO, "Wznów film / serial", listOf(t.name, t.videoLabel).filter { it.isNotBlank() }.joinToString(" · ")) {
                        a.startActivity(StremioPlayerActivity.resumeIntent(a, t)) } }
                "guide" -> out += a.actionTile("m:guide", X25Action.GUIDE, "Program TV", "Przewodnik po programie", open(X25Action.GUIDE))
                "live" -> out += a.actionTile("m:live", X25Action.LIVE, "Telewizja na żywo", "Lista kanałów", open(X25Action.LIVE))
                "stube" -> out += a.actionTile("m:stube", X25Action.STUBE, "STube", "Wideo i muzyka", open(X25Action.STUBE))
                "stremio" -> out += a.actionTile("m:stremio", X25Action.STREMIO, "Stremio", "Filmy i seriale", open(X25Action.STREMIO))
                "epgsearch" -> out += a.actionTile("m:epgsearch", X25Action.EPG_SEARCH, "Szukaj w programie TV", "Audycje i przypomnienia", open(X25Action.EPG_SEARCH))
                "apps" -> out += a.actionTile("m:apps", X25Action.APPS, "Wszystkie aplikacje", "Aplikacje z urządzenia", open(X25Action.APPS))
                "settings" -> out += a.actionTile("m:settings", X25Action.SETTINGS, "Ustawienia D-iptv Player", "Wszystkie ustawienia aplikacji", open(X25Action.SETTINGS))
                "search" -> out += a.actionTile("m:search", X25Icons.SEARCH, "Szukaj wszędzie", "Kanały, program TV, STube, Stremio, VOD") {
                    a.startActivity(Intent(a, SearchActivity::class.java)) }
                "reminders" -> out += a.actionTile("m:reminders", ModernIcons.BELL, "Przypomnienia", "Zaplanowane audycje i mecze") {
                    a.startActivity(Intent(a, EpgSearchActivity::class.java).putExtra(EpgSearchActivity.EXTRA_TAB, EpgSearchActivity.TAB_REMINDERS)) }
                "recordings" -> out += a.actionTile("m:recordings", ModernIcons.REC, "Nagrania", "Nagrania i ustawienia nagrywania") {
                    a.startActivity(SettingsActivity.intentFrom(a).putExtra("tab", ModernHomeActivity.REC_SETTINGS_TAB)) }
                "editor" -> out += a.actionTile("m:editor", X25Icons.EDIT, "Edytor listy kanałów", "Kolejność, nazwy, ukrywanie") { a.openEditor() }
                "vod" -> if (pl.iptv.tv.data.VodLibrary.hasContent) out += a.actionTile("m:vod", ModernIcons.VOD, "VOD z listy", "Filmy i seriale z listy M3U") {
                    a.startActivity(StremioActivity.vodIntent(a)) }
                "random" -> out += a.actionTile("m:random", X25Action.LIVE, "Losowy kanał", "Włącz przypadkowy kanał z listy") {
                    Repository.channels.filter { !it.hidden }.randomOrNull()?.let { X25Actions.playChannel(a, it) } ?: X25Actions.toast(a, "Najpierw dodaj listę kanałów") }
                "boost" -> out += a.actionTile("m:boost", StartSystem.IC_RAM, "Zwolnij pamięć RAM", "Zamknij procesy w tle") { a.startScreen.boost() }
                "sleep" -> out += a.actionTile("m:sleep", X25Icons.POWER, "Uśpij urządzenie", "Menu zasilania i uśpienie") { StartSystem.powerMenu(a) }
                "wifi" -> out += a.actionTile("m:wifi", X25Icons.WIFI, "Wi-Fi", "Ustawienia sieci") {
                    StartSystem.openSettings(a, android.provider.Settings.ACTION_WIFI_SETTINGS, android.provider.Settings.ACTION_WIRELESS_SETTINGS) }
                "bt" -> out += a.actionTile("m:bt", SystemShortcuts.BLUETOOTH, "Bluetooth", "Urządzenia i parowanie") {
                    StartSystem.openSettings(a, android.provider.Settings.ACTION_BLUETOOTH_SETTINGS) }
                "update" -> out += a.actionTile("m:update", StartSystem.IC_UPDATE, "Sprawdź aktualizacje", "D-iptv Player " + pl.iptv.tv.BuildConfig.VERSION_NAME) { a.startScreen.checkUpdate() }
                "editstart" -> out += a.actionTile("m:editstart", StartSystem.IC_CUSTOMIZE, "Edytuj pulpit", "Sekcje, wygląd, górny pasek") { StartEditMode.open(a) }
                "files" -> out += a.actionTile("m:files", X25Icons.FILES, "Pliki", "Pamięć, pendrive i dyski USB") {
                    a.startActivity(pl.iptv.tv.filemanager.ui.FileManagerActivity.intent(a)) }
                "gallery" -> out += a.actionTile("m:gallery", X25Icons.GALLERY, "Galeria z telefonu (Cast)", "Zdjęcia i filmy z telefonu na telewizorze") {
                    a.startActivity(pl.iptv.tv.gallerycast.ui.GalleryCastActivity.intent(a)) }
                "appstore" -> out += a.actionTile("m:appstore", X25Icons.APPSTORE, "Pobierz aplikacje", "Netflix, YouTube, Disney+ i inne jednym kliknięciem") {
                    a.startActivity(pl.iptv.tv.appinstaller.ui.QuickAppStoreActivity.intent(a)) }
                "browser" -> out += a.actionTile("m:browser", X25Icons.BROWSER, "Przeglądarka", "Strony internetowe z kursorem na pilota") {
                    a.startActivity(pl.iptv.tv.browser.BrowserActivity.intent(a)) }
                "inputs" -> out += a.actionTile("m:inputs", StartSystem.IC_INPUT, "Wejście TV (HDMI)", "Wybór wejścia telewizora") { TvInputs.choose(a) }
                "hdmi" -> out += a.actionTile("m:hdmi", StartSystem.IC_INPUT, "Następne HDMI", "Przełącza na kolejne wejście telewizora") { TvInputs.next(a) }
            }
        }
        return out.map { TileItem(it) }
    }

    // ---------------- akcje kafelków specjalnych ----------------

    fun play(c: Channel) = X25Actions.playChannel(a, c)
    fun guide(c: Channel) = a.startActivity(Intent(a, GuideActivity::class.java).putExtra(GuideActivity.EXTRA_CHANNEL, c.key))

    /** Transmisja: trwająca – od razu kanał; nadchodząca – okno z akcjami (kanał, program, kalendarz, przypomnienie). */
    fun openSport(i: SportItem) { if (i.live) play(i.channel) else sportMenu(i) }

    fun sportMenu(i: SportItem) {
        val ev = StartCalendar.tvEvent(i.channel, i.programme)
        val items = ArrayList<CardSheet.Action>()
        items += CardSheet.Action("Włącz kanał", PlayerIcon.PLAY, i.channel.name) { play(i.channel) }
        items += CardSheet.Action("Program TV", PlayerIcon.CHAPTERS) { guide(i.channel) }
        items += if (StartCalendar.has(ev.id)) CardSheet.Action(StartCalendarUi.REMOVE, PlayerIcon.TRASH) { StartCalendar.remove(ev.id) }
            else CardSheet.Action(StartCalendarUi.ADD, PlayerIcon.PLUS, i.whenLabel) { StartCalendar.add(ev); X25Actions.toast(a, StartCalendarUi.ADDED) }
        if (!i.live) items += CardSheet.Action("Ustaw przypomnienie", PlayerIcon.CHECK) { StartCalendarUi.remind(a, i.channel, i.programme) }
        CardSheet.actions(a, i.title, items, subtitle = listOf(i.whenLabel + " – " + Fmt.time(i.end), i.channel.name).joinToString("  ·  "))
    }

    companion object {
        /** Sekcje bez wczytywanej treści (aplikacje, skróty i widżety systemu) – rysuje je sam pulpit. */
        val LAUNCHER = setOf(StartLayout.FAV, StartLayout.APPS, StartLayout.SYSTEM, StartLayout.APP_GROUP, StartLayout.SHORTCUTS, StartLayout.WIDGETS)
        const val CHANNEL_MAX = 24; const val GUIDE_MAX = 12; const val GUIDE_LINES = 4; const val VIDEO_MAX = 24; const val LIBRARY_MAX = 40
        const val GUIDE_WINDOW_MS = 8 * 3_600_000L
        const val SPORT_WINDOW_MS = 12 * 3_600_000L; const val SPORT_MAX = 24; const val SPORT_CHANNELS = 250
        const val NEW_EPISODE_DAYS = 21; const val NEW_EPISODE_CHECKS = 12
        const val MATCH_MAX = 30; const val SCORES_STALE_MS = 60_000L; const val SCORES_TAB = 8; const val AGENDA_DAYS = 30L; const val AGENDA_MAX = 40
        /** Sekcje odświeżane same: wyniki (częściej przy meczach na żywo) i kalendarz. */
        val LIVE_SCORE_TYPES = setOf(StartLayout.SC_RESULTS)
        const val SCORE_LIVE_MS = 30_000L; const val SCORE_IDLE_MS = 5 * 60_000L
        const val NEXT_PREFIX = "Następnie "; const val LIVE_LABEL = "NA ŻYWO"; const val NEW_EPISODE_BADGE = "NOWY ODCINEK"
        /** (7.46) „Dziś wieczorem” / „Filmy w TV” / „Nagrania”. */
        const val ON_LABEL = "TRWA"; const val TV_MAX = 30; const val PRIME_CHANNELS = 80; const val PRIME_AUTO = 40; const val MOVIE_CHANNELS = 300; const val REC_MAX = 20
        const val PRIME_FROM_MIN = 19 * 60 + 30; const val PRIME_TO_MIN = 22 * 60 + 30; const val PRIME_NEXT_DAY_MIN = 23 * 60; const val PRIME_MIN_MS = 40 * 60_000L
        const val MOVIE_WINDOW_MS = 24 * 3_600_000L; const val MOVIE_MIN_MS = 60 * 60_000L; const val MOVIE_LEFT_MS = 15 * 60_000L
        private val MOVIE_CAT = Regex("film|movie|kino|cinema|thriller|komedi|dramat|horror|sensac|western|sci-fi|fantasy|krymina", RegexOption.IGNORE_CASE)
        private val MOVIE_SKIP = Regex("serial|series|telenowel|odcin|magazyn|dokument|reality|program |news|sport", RegexOption.IGNORE_CASE)

        /** Okno wieczoru: dziś 19:30–22:30, a po 23:00 – jutrzejsze. */
        fun primeWindow(now: Long): Pair<Long, Long> {
            val z = java.time.ZoneId.systemDefault()
            val t = java.time.Instant.ofEpochMilli(now).atZone(z)
            val day = if (t.hour * 60 + t.minute >= PRIME_NEXT_DAY_MIN) t.toLocalDate().plusDays(1) else t.toLocalDate()
            val base = day.atStartOfDay(z).toInstant().toEpochMilli()
            return base + PRIME_FROM_MIN * 60_000L to base + PRIME_TO_MIN * 60_000L
        }

        /** Główna pozycja wieczoru kanału: najdłuższa audycja zaczynająca się w oknie (co najmniej [PRIME_MIN_MS]), jeszcze niezakończona. */
        fun primePick(list: List<Programme>, from: Long, to: Long, now: Long): Programme? =
            list.filter { it.start in from until to && it.end > now && it.end - it.start >= PRIME_MIN_MS }.maxByOrNull { it.end - it.start }

        /** Film w programie TV: kategoria filmowa, co najmniej godzina, bez numeru odcinka. */
        fun isMovie(p: Programme): Boolean = p.end - p.start >= MOVIE_MIN_MS && p.episode.isBlank() &&
            MOVIE_CAT.containsMatchIn(p.category) && !MOVIE_SKIP.containsMatchIn(p.category)

        private val SPORT_CHANNEL = Regex("sport|eleven|eurosport|viaplay|dazn|golf|fight|extreme|motowizja|nba|nfl|laliga|tenis|tennis|\\bf1\\b", RegexOption.IGNORE_CASE)
        private val SPORT_WORD = Regex("mecz|liga |ligi |puchar|mistrzostw|grand prix|turniej|wyścig|skoki|siatk|koszyk|piłka|tenis|boks|gala |mma|ufc|ksw|żużel|formuł|" +
            "ekstraklas|bundeslig|premier league|serie a|laliga|nba|nhl|atp|wta|kolarstw|lekkoatlet|biathlon|hokej|rugby|golf|snooker|dart", RegexOption.IGNORE_CASE)
        private val SPORT_SKIP = Regex("magazyn|studio|powtórka|skrót|retransmisja|film|serial", RegexOption.IGNORE_CASE)

        /** (Po 7.43) Krótka nazwa zakładki sekcji dla źródła [arg] („Dla Ciebie”, „Ulubione”, „Netflix – Filmy”…). */
        fun tabLabel(s: Section, arg: String): String {
            if (s.type == StartLayout.TOP10) return arg.substringBefore('/').let { k -> StremioTop10.PLATFORMS.firstOrNull { it.key == k }?.name ?: k } + (if (arg.endsWith("/series")) " – Seriale" else " – Filmy")
            val t = titleOf(s.copy(arg = arg, title = "", tabs = emptyList()))
            return if (" – " in t) t.substringAfter(" – ") else if (s.type == StartLayout.SC_RESULTS) "Obserwowane" else "Automatycznie"
        }

        /** Tytuł sekcji na pulpicie i w panelu edycji: własny nagłówek z Trybu Edycji ([Section.title]) albo nazwa rodzaju ze źródłem. */
        fun titleOf(s: Section): String {
            if (s.title.isNotBlank()) return s.title
            fun src(arg: String) = when {
                arg == StartLayout.SRC_FAV || arg.isBlank() -> "Ulubione"
                arg == StartLayout.SRC_RECENT -> "Ostatnio oglądane"
                arg.startsWith(StartLayout.SRC_KEYS) -> "Wybrane kanały"
                else -> Ui.stripIcon(arg)
            }
            return when (s.type) {
                StartLayout.FAV -> "Ulubione aplikacje"
                StartLayout.APPS -> "Wszystkie aplikacje"
                StartLayout.SYSTEM -> "Pamięć i ustawienia systemowe"
                StartLayout.APP_GROUP -> "Grupa aplikacji"
                StartLayout.SHORTCUTS -> "Skróty systemowe"
                StartLayout.WIDGETS -> "Widżety"
                StartLayout.CHANNELS -> "Kanały TV – " + src(s.arg)
                StartLayout.NOW -> "Teraz w TV – " + src(s.arg)
                StartLayout.GUIDE -> "Program TV – " + src(s.arg)
                StartLayout.SPORT -> "Sport na żywo i nadchodzące"
                StartLayout.SPORT_LIVE -> "Sport na żywo" + sportSrc(s.arg)
                StartLayout.SPORT_NEXT -> "Sport – nadchodzące" + sportSrc(s.arg)
                StartLayout.SC_RESULTS -> when {
                    s.arg.startsWith(StartLayout.SC_LEAGUE) -> "Wyniki – " + leagueName(s.arg.removePrefix(StartLayout.SC_LEAGUE))
                    s.arg.startsWith(StartLayout.SC_TEAM_PREFIX) -> "Wyniki – " + (ScoreData.teamOf(s.arg.removePrefix(StartLayout.SC_TEAM_PREFIX))?.name ?: "drużyna")
                    else -> "Wyniki – obserwowane"
                }
                StartLayout.SC_TABLE -> "Tabela – " + leagueName(s.arg)
                StartLayout.SC_ROUND -> "Nadchodząca kolejka – " + leagueName(s.arg)
                StartLayout.SC_TEAM -> "Terminarz – " + (ScoreData.teamOf(s.arg)?.name ?: "drużyna")
                StartLayout.CALENDAR -> "Kalendarz"
                StartLayout.TV_PRIME -> "Dziś wieczorem w TV" + sportSrc(s.arg)
                StartLayout.TV_MOVIES -> "Filmy w TV" + sportSrc(s.arg)
                StartLayout.RECORDINGS -> "Nagrania"
                StartLayout.TOP10 -> s.arg.substringBefore('/').let { k -> StremioTop10.PLATFORMS.firstOrNull { it.key == k } }
                    ?.let { "Top 10 ${if (s.arg.endsWith("/series")) "Seriale" else "Filmy"} – ${it.name}" } ?: "Top 10"
                StartLayout.STUBE -> "STube – " + (StartLayout.YT_SOURCES.firstOrNull { it.first == s.arg }?.second ?: "Dla Ciebie")
                StartLayout.ST_CONTINUE -> "Stremio – Kontynuuj oglądanie"
                StartLayout.ST_LIBRARY -> "Stremio – Moja biblioteka"
                StartLayout.CINEMA -> "Obecnie w kinach"
                StartLayout.OTT_PORTALS -> "Telewizja internetowa"
                StartLayout.MACROS -> "Szybkie akcje"
                StartLayout.MIX -> StartLayout.MIX_TITLE
                StartLayout.SEARCH_STUBE -> "Szukaj w STube"
                StartLayout.SEARCH_STREMIO -> "Szukaj w Stremio"
                else -> s.type
            }
        }

        private fun leagueName(id: String) = Scores.league(id)?.let { StartCalendar.leagueLabel(it.name) } ?: "liga"
        private fun sportSrc(arg: String) = when {
            arg.isBlank() -> ""
            arg == StartLayout.SRC_FAV -> " – Ulubione"
            arg == StartLayout.SRC_RECENT -> " – Ostatnio oglądane"
            arg.startsWith(StartLayout.SRC_KEYS) -> " – Wybrane kanały"
            else -> " – " + Ui.stripIcon(arg)
        }

        /** Etykieta meczu: minuta (na żywo), „KONIEC” (z datą, gdy nie dziś) albo termin. */
        fun matchLabel(m: Scores.Match, now: Long): String = when (m.state) {
            Scores.State.LIVE -> m.clock.ifBlank { LIVE_LABEL }
            Scores.State.POST -> if (m.start > 0 && StartCalendar.dateOf(m.start) != StartCalendar.dateOf(now)) "KONIEC · " + shortDate(m.start) else "KONIEC"
            else -> if (m.start > 0) dayLabel(m.start, now) else "–"
        }

        fun shortDate(ms: Long): String = StartCalendar.dateOf(ms).let { "${it.dayOfMonth}.${it.monthValue.toString().padStart(2, '0')}" }
        val WEEKDAYS = listOf("pon.", "wt.", "śr.", "czw.", "pt.", "sob.", "niedz.")

        /** „20:45” (dziś), „jutro 18:00”, dalej „sob. 6.12 18:00”. */
        fun dayLabel(start: Long, now: Long): String {
            val d0 = StartCalendar.dateOf(now); val d1 = StartCalendar.dateOf(start)
            return when {
                d1 == d0 -> Fmt.time(start)
                d1 == d0.plusDays(1) -> "jutro " + Fmt.time(start)
                else -> WEEKDAYS[d1.dayOfWeek.value - 1] + " " + shortDate(start) + " " + Fmt.time(start)
            }
        }

        /** Wybór transmisji sportowych z programu TV (czysta funkcja – wątek tła). Pary (kanał, audycja), bez powtórzeń wydarzenia. */
        fun sportScan(channels: List<Channel>, favorites: List<Channel>, now: Long, only: List<Channel>? = null): List<Pair<Channel, Programme>> {
            val favKeys = favorites.mapTo(HashSet()) { it.key }
            // [only] – kanały wskazane przez użytkownika w źródle sekcji (każdy liczony jak sportowy)
            val pool = only ?: (favorites + channels.asSequence().filter { !it.hidden && SPORT_CHANNEL.containsMatchIn(it.name + " " + it.group) }.take(SPORT_CHANNELS))
                .distinctBy { it.key }
            val out = ArrayList<Pair<Channel, Programme>>()
            for (c in pool) {
                val sportChannel = only != null || SPORT_CHANNEL.containsMatchIn(c.name + " " + c.group)
                for (p in runCatching { Repository.programmesIn(c, now, now + SPORT_WINDOW_MS) }.getOrDefault(emptyList())) {
                    val text = p.title + " " + p.subTitle
                    val sportCat = p.category.contains("sport", ignoreCase = true)
                    val word = SPORT_WORD.containsMatchIn(text)
                    val ok = when {
                        p.live && (sportChannel || sportCat || word) -> true
                        SPORT_SKIP.containsMatchIn(text) -> false
                        sportChannel -> word || (sportCat && pl.iptv.tv.data.isActualLiveBroadcast(p))
                        else -> sportCat && word
                    }
                    if (ok) out += c to p
                }
            }
            fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }.take(28)
            return out.sortedWith(compareBy<Pair<Channel, Programme>>({ it.second.start > now }, { it.second.start }, { it.first.key !in favKeys }))
                .distinctBy { norm(it.second.title) + "/" + it.second.start / 600_000L }.take(SPORT_MAX)
        }

        /** „20:45” dla dzisiejszych, „jutro 18:00” dla jutrzejszych. */
        fun whenLabel(start: Long, now: Long): String {
            val z = java.time.ZoneId.systemDefault()
            val d0 = java.time.Instant.ofEpochMilli(now).atZone(z).toLocalDate(); val d1 = java.time.Instant.ofEpochMilli(start).atZone(z).toLocalDate()
            return (if (d1.isAfter(d0)) "jutro " else "") + Fmt.time(start)
        }

        fun releasedMs(s: String): Long = if (s.isBlank()) 0L else runCatching { java.time.Instant.parse(s).toEpochMilli() }.getOrElse {
            runCatching { java.time.LocalDate.parse(s.take(10)).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrDefault(0L)
        }
    }
}
