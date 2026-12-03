package pl.iptv.tv.ui

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.Channel
import pl.iptv.tv.data.Programme
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.ScoreData
import pl.iptv.tv.data.Scores
import pl.iptv.tv.data.StartCalendar
import pl.iptv.tv.data.StartLayout
import java.time.LocalDate

/**
 * (Po 7.40) Okna kalendarza i wyników pulpitu Start: dzień kalendarza (lista wydarzeń, dodawanie transmisji z programu TV,
 * meczu z wyników albo notatki), wydarzenie (kanał, program, przypomnienie, usunięcie / ukrycie), mecz (gdzie oglądać,
 * kalendarz), tabela ligi (wiersz drużyny – obserwowanie, terminarz na pulpit). Same listy [CardSheet] – w pełni pilotem.
 */
internal object StartCalendarUi {
    const val ADD = "Dodaj do kalendarza"; const val REMOVE = "Usuń z kalendarza"; const val ADDED = "Dodano do kalendarza"
    const val ADD_TV = "Dodaj transmisję z programu TV"; const val ADD_MATCH = "Dodaj mecz z wyników"; const val ADD_NOTE = "Dodaj notatkę"
    const val HIDE = "Ukryj w kalendarzu"; const val EMPTY_DAY = "Brak wydarzeń tego dnia"
    const val PROGRAMMES_MAX = 60; const val CHANNELS_MAX = 200
    val MONTHS = listOf("stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca", "lipca", "sierpnia", "września", "października", "listopada", "grudnia")
    val MONTH_NAMES = listOf("Styczeń", "Luty", "Marzec", "Kwiecień", "Maj", "Czerwiec", "Lipiec", "Sierpień", "Wrzesień", "Październik", "Listopad", "Grudzień")
    val DAY_NAMES = listOf("Poniedziałek", "Wtorek", "Środa", "Czwartek", "Piątek", "Sobota", "Niedziela")

    private fun toast(a: android.app.Activity, t: String) = X25Actions.toast(a, t)
    fun dateTitle(d: LocalDate) = "${I18n.ts(DAY_NAMES[d.dayOfWeek.value - 1])}, ${d.dayOfMonth} ${I18n.ts(MONTHS[d.monthValue - 1])}"

    fun kindIcon(kind: String) = when (kind) {
        StartCalendar.MATCH -> PlayerIcon.SPORT; StartCalendar.TV -> PlayerIcon.TVSET; StartCalendar.REMINDER -> PlayerIcon.CHECK; else -> PlayerIcon.EDIT
    }
    fun kindLabel(e: StartCalendar.Event) = when (e.kind) {
        StartCalendar.MATCH -> if (e.auto) "Mecz obserwowanych" else "Mecz"; StartCalendar.TV -> "Transmisja"; StartCalendar.REMINDER -> "Przypomnienie"; else -> "Notatka"
    }

    fun remind(a: android.app.Activity, ch: Channel, p: Programme) = ProgrammeActions.remind(a, ch, p)

    /** Okno dnia: wydarzenia (OK – akcje wydarzenia) i dodawanie. */
    fun day(a: ModernHomeActivity, d: LocalDate) {
        a.lifecycleScope.launch {
            val from = StartCalendar.startOf(d); val to = StartCalendar.startOf(d.plusDays(1))
            val events = runCatching { StartCalendar.events(from, to) }.getOrDefault(emptyList()).filter { it.start in from until to }
            val items = ArrayList<CardSheet.Action>()
            events.forEach { e ->
                items += CardSheet.Action(Fmt.time(e.start) + "  " + e.title, kindIcon(e.kind), listOf(kindLabel(e), e.sub).filter { it.isNotBlank() }.joinToString(" · "), "e:" + e.id) { event(a, e) }
            }
            items += CardSheet.Action(ADD_TV, PlayerIcon.TVSET, "Audycja wybranego kanału tego dnia", "add:tv") { pickBroadcast(a, d) }
            items += CardSheet.Action(ADD_MATCH, PlayerIcon.SPORT, "Mecze obserwowanych lig i drużyn", "add:match") { pickMatch(a, d) }
            items += CardSheet.Action(ADD_NOTE, PlayerIcon.EDIT, "Własny wpis z godziną", "add:note") { addNote(a, d) }
            CardSheet.actions(a, dateTitle(d), items, subtitle = if (events.isEmpty()) EMPTY_DAY else "Wydarzenia: ${events.size}")
        }
    }

    /** Akcje wydarzenia: kanał / program (transmisja), „gdzie oglądać” (mecz), przypomnienie, usunięcie albo ukrycie. */
    fun event(a: ModernHomeActivity, e: StartCalendar.Event) {
        val items = ArrayList<CardSheet.Action>()
        val ch = Repository.byKey(e.channel)
        val now = System.currentTimeMillis()
        if (ch != null) {
            items += CardSheet.Action(if (e.start <= now && e.end > now) "Oglądaj teraz" else "Włącz kanał", PlayerIcon.PLAY, ch.name) { X25Actions.playChannel(a, ch) }
            items += CardSheet.Action("Program TV", PlayerIcon.CHAPTERS) { a.startActivity(Intent(a, GuideActivity::class.java).putExtra(GuideActivity.EXTRA_CHANNEL, ch.key)) }
            if (e.kind == StartCalendar.TV && e.start > now) runCatching { Repository.programmesIn(ch, e.start, e.start + 1).firstOrNull { it.start == e.start } }.getOrNull()?.let { p ->
                items += CardSheet.Action("Ustaw przypomnienie", PlayerIcon.CHECK) { remind(a, ch, p) }
            }
        }
        if (e.kind == StartCalendar.MATCH) items += CardSheet.Action("Szukaj transmisji w programie TV", PlayerIcon.SEARCH, "Wyszukiwarka programów") {
            a.startActivity(Intent(a, EpgSearchActivity::class.java).putExtra(EpgSearchActivity.EXTRA_QUERY, e.title.substringBefore(" – ")))
        }
        when {
            StartCalendar.has(e.id) -> items += CardSheet.Action(REMOVE, PlayerIcon.TRASH) { StartCalendar.remove(e.id) }
            e.kind == StartCalendar.REMINDER -> items += CardSheet.Action("Usuń przypomnienie", PlayerIcon.TRASH) {
                runCatching { pl.iptv.tv.data.Reminders.remove(e.channel, e.start); pl.iptv.tv.reminders.ReminderScheduler.schedule(a) }; StartCalendar.hide(e.id) }
            else -> items += CardSheet.Action(HIDE, PlayerIcon.EYE, "Wydarzenie dodane automatycznie") { StartCalendar.hide(e.id) }
        }
        CardSheet.actions(a, e.title, items, subtitle = listOf(StartContent.dayLabel(e.start, now) + " – " + Fmt.time(e.end), kindLabel(e), e.sub).filter { it.isNotBlank() }.joinToString("  ·  "))
    }

    private fun addNote(a: ModernHomeActivity, d: LocalDate) {
        Dialogs.input(a, ADD_NOTE, "", hint = "Np. Finał o 20:45 u znajomych") { text ->
            if (text.isBlank()) return@input
            Dialogs.input(a, "Godzina (GG:MM)", "20:00", hint = "20:00") { t ->
                val p = t.trim().split(':', '.', ' ')
                val h = p.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 12; val m = p.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                StartCalendar.add(StartCalendar.noteEvent(text, StartCalendar.startOf(d) + (h * 60 + m) * 60_000L))
                toast(a, ADDED)
            }
        }
    }

    /** Transmisja z programu TV: grupa → kanał → audycja dnia [d]. */
    private fun pickBroadcast(a: ModernHomeActivity, d: LocalDate) {
        if (Repository.channels.isEmpty()) { toast(a, "Najpierw dodaj listę kanałów"); return }
        val groups = listOf(Repository.FAV) + Repository.groups().filter { it != Repository.ALL && it != Repository.FAV && it != Repository.RECENT && it != Repository.SEARCH }
        Dialogs.menu(a, "Kanał – grupa", groups.map { g ->
            Ui.stripIcon(g) to {
                val list = Repository.channelsFor(g).asSequence().filter { !it.hidden }.take(CHANNELS_MAX).toList()
                if (list.isEmpty()) toast(a, "Ta grupa nie ma kanałów") else Dialogs.menu(a, Ui.stripIcon(g), list.map { ch -> ch.name to { pickProgramme(a, ch, d) } })
            }
        })
    }

    private fun pickProgramme(a: ModernHomeActivity, ch: Channel, d: LocalDate) {
        val from = maxOf(StartCalendar.startOf(d), System.currentTimeMillis() - 3_600_000L); val to = StartCalendar.startOf(d.plusDays(1))
        val list = runCatching { Repository.programmesIn(ch, from, to) }.getOrDefault(emptyList()).take(PROGRAMMES_MAX)
        if (list.isEmpty()) { toast(a, "Brak programu TV tego kanału na ten dzień"); return }
        Dialogs.menu(a, ch.name + " – " + dateTitle(d), list.map { p ->
            (Fmt.time(p.start) + "  " + p.fullTitle) to {
                toast(a, if (StartCalendar.add(StartCalendar.tvEvent(ch, p))) ADDED else "To wydarzenie już jest w kalendarzu")
            }
        })
    }

    /** Mecz z wyników: mecze dnia [d] z obserwowanych lig i drużyn (terminarz z pamięci [ScoreData]). */
    private fun pickMatch(a: ModernHomeActivity, d: LocalDate) {
        val follows = Scores.follows
        if (follows.isEmpty()) { toast(a, "Dodaj obserwowane ligi lub drużyny w Ustawienia → Wyniki i pogoda"); return }
        toast(a, "Wczytywanie terminarza…")
        a.lifecycleScope.launch {
            val all = ArrayList<Scores.Match>()
            val leagues = follows.mapNotNull { Scores.league(it.league) }.distinct().filter { ScoreData.supports(it) }.take(StartCalendar.AUTO_SOURCES)
            for (l in leagues) {
                val teams = follows.filter { it.league == l.id }.mapNotNull { it.team }
                val wholeLeague = follows.any { it.league == l.id && it.team == null }
                if (wholeLeague) all += runCatching { ScoreData.upcoming(l) }.getOrDefault(emptyList())
                else teams.forEach { t -> all += runCatching { ScoreData.team(l, t) }.getOrDefault(emptyList()) }
            }
            val list = all.distinctBy { it.id }.filter { it.start > 0 && StartCalendar.dateOf(it.start) == d }.sortedBy { it.start }
            if (list.isEmpty()) { toast(a, "Obserwowane ligi i drużyny nie mają meczów tego dnia"); return@launch }
            Dialogs.menu(a, ADD_MATCH + " – " + dateTitle(d), list.map { m ->
                (Fmt.time(m.start) + "  ${m.home} – ${m.away}") to { toast(a, if (StartCalendar.add(StartCalendar.matchEvent(m))) ADDED else "To wydarzenie już jest w kalendarzu") }
            })
        }
    }

    /** Okno meczu: gdzie oglądać (program TV + kanały przypisane), kalendarz, zdarzenia meczu. */
    fun match(a: ModernHomeActivity, m: Scores.Match) {
        a.lifecycleScope.launch {
            val found = withContext(Dispatchers.Default) { runCatching { Scores.broadcasts(m) }.getOrDefault(emptyList()) }
            val assigned = runCatching { Scores.assignedFor(m) }.getOrDefault(emptyList()).filter { c -> found.none { it.channel.key == c.key } }
            val now = System.currentTimeMillis()
            val items = ArrayList<CardSheet.Action>()
            found.forEach { b ->
                items += CardSheet.Action((if (m.state == Scores.State.PRE) "Transmisja: " else "Oglądaj: ") + b.channel.name, PlayerIcon.PLAY,
                    Fmt.time(b.programme.start) + " " + b.programme.title + (if (b.sure) "" else "  (?)"), "b:" + b.channel.key) { X25Actions.playChannel(a, b.channel) }
            }
            assigned.forEach { c -> items += CardSheet.Action("Oglądaj: " + c.name, PlayerIcon.PLAY, "Kanał przypisany do drużyny / ligi", "c:" + c.key) { X25Actions.playChannel(a, c) } }
            if (found.isEmpty() && assigned.isEmpty()) items += CardSheet.Action("Szukaj w programie TV", PlayerIcon.SEARCH, "Nie znaleziono transmisji automatycznie") {
                a.startActivity(Intent(a, EpgSearchActivity::class.java).putExtra(EpgSearchActivity.EXTRA_QUERY, m.homeFull.ifBlank { m.home }))
            }
            if (m.state != Scores.State.POST && m.start > 0) {
                val ev = StartCalendar.matchEvent(m)
                // transmisja znaleziona w programie – do kalendarza trafia z kanałem (OK w kalendarzu włącza kanał)
                val full = found.firstOrNull { it.sure }?.let { ev.copy(channel = it.channel.key, sub = it.channel.name + " · " + ev.sub) } ?: ev
                items += if (StartCalendar.has(ev.id)) CardSheet.Action(REMOVE, PlayerIcon.TRASH) { StartCalendar.remove(ev.id) }
                    else CardSheet.Action(ADD, PlayerIcon.PLUS, StartContent.dayLabel(m.start, now)) { StartCalendar.add(full); toast(a, ADDED) }
            }
            if (m.events.isNotEmpty() && !(pl.iptv.tv.data.Prefs.scoreHideResults && m.state != Scores.State.PRE))
                items += CardSheet.Action("Przebieg meczu", PlayerIcon.INFO, m.events.takeLast(3).joinToString("  ")) {
                    Ui.dialog(a).setTitle("${m.home} ${m.score} ${m.away}").setMessage(m.events.joinToString("\n")).setPositiveButton("Zamknij", null).show() }
            teamActions(a, m).forEach { items += it }
            val title = if (m.away.isBlank()) m.home else "${m.home}  ${m.shownScore}  ${m.away}"
            CardSheet.actions(a, title, items, subtitle = StartCalendar.leagueLabel(m.leagueName) + "  ·  " + StartContent.matchLabel(m, now))
        }
    }

    /** Obserwowanie drużyn meczu (obserwowane trafiają same do kalendarza i do sekcji „Wyniki – obserwowane”). */
    private fun teamActions(a: ModernHomeActivity, m: Scores.Match): List<CardSheet.Action> {
        if (m.league.startsWith("tsdb:")) return emptyList()
        return listOf(m.homeId to m.home, m.awayId to m.away).filter { it.first.isNotBlank() && !Scores.isFollowed(m.league, it.first) && !Scores.isFollowed(m.league) }.map { (id, name) ->
            CardSheet.Action("Obserwuj: $name", PlayerIcon.STAR, "Mecze trafią do kalendarza i wyników", "f:$id") { follow(a, m.league, id, name) }
        }
    }

    private fun follow(a: ModernHomeActivity, league: String, teamId: String, name: String) {
        Scores.follow(Scores.Follow(league, teamId, name))
        toast(a, "Obserwujesz: $name")
        a.startScreen.reloadScores()
    }

    /** Pełna tabela ligi: OK na drużynie – obserwowanie i terminarz drużyny jako sekcja pulpitu. */
    fun table(a: ModernHomeActivity, x: StartContent.TableItem) {
        val items = x.rows.map { r ->
            CardSheet.Action("${r.rank}.  ${r.team}", null, "M ${r.played}  ·  Z ${r.wins}  R ${r.draws}  P ${r.losses}  ·  bramki ${r.goalsFor}:${r.goalsAgainst} (${r.diffLabel})  ·  ${r.points} pkt", "t:" + r.teamId) {
                team(a, x.league, r)
            }
        }
        CardSheet.actions(a, "Tabela – " + StartCalendar.leagueLabel(x.league.name), items, subtitle = "OK na drużynie – obserwowanie i terminarz")
    }

    fun team(a: ModernHomeActivity, l: Scores.League, r: ScoreData.StandRow) {
        val items = ArrayList<CardSheet.Action>()
        val f = Scores.Follow(l.id, r.teamId, r.team)
        items += if (Scores.isFollowed(l.id, r.teamId)) CardSheet.Action("Przestań obserwować", PlayerIcon.TRASH) { Scores.unfollow(f); a.startScreen.reloadScores() }
            else CardSheet.Action("Obserwuj drużynę", PlayerIcon.STAR, "Wyniki, gole i mecze w kalendarzu") { follow(a, l.id, r.teamId, r.team) }
        items += CardSheet.Action("Dodaj terminarz drużyny na pulpit", PlayerIcon.PLUS, "Nowa sekcja: ostatnie wyniki i najbliższe mecze") {
            if (StartLayout.add(StartLayout.SC_TEAM, ScoreData.teamArg(l, r.teamId, r.team)) != null) toast(a, "Dodano sekcję: Terminarz – ${r.team}") else toast(a, "Nie można dodać kolejnej sekcji")
        }
        CardSheet.actions(a, r.team, items, subtitle = "${r.rank}. miejsce  ·  ${r.points} pkt")
    }
}
