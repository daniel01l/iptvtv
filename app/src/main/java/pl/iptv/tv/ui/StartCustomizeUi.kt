package pl.iptv.tv.ui

import android.widget.ArrayAdapter
import android.widget.ListView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.ScoreData
import pl.iptv.tv.data.Scores
import pl.iptv.tv.data.StartCalendar
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StartLayout.Section
import pl.iptv.tv.data.StremioTop10

/**
 * (Po 7.40) Okna zarządzania pulpitem Start: „Dostosuj ekran Start” (lista sekcji w kolejności pulpitu, „+ Dodaj sekcję”,
 * przywrócenie układu domyślnego), menu sekcji (góra / dół, źródło, usunięcie) – to samo z ikony na pasku stanu i z nagłówka
 * sekcji na pulpicie – oraz wybór źródła sekcji (kanały, platforma Top 10, zakładka STube). Każda zmiana zapisuje się od razu
 * ([StartLayout]) i przebudowuje pulpit pod oknem. Wszystkie okna są listami – w pełni obsługiwane pilotem.
 */
object StartCustomizeUi {
    const val TITLE = "Dostosuj ekran Start"
    const val ADD = "Dodaj sekcję"; const val RESET = "Przywróć domyślny układ"
    const val UP = "Przesuń w górę"; const val DOWN = "Przesuń w dół"; const val CONFIGURE = "Konfiguruj źródło"
    const val REMOVE = "Usuń z ekranu Start"; const val EDIT_SECTION = "Edytuj sekcję"; const val GROUP_NAME = "Nazwa grupy aplikacji"
    const val SRC_FAV = "Ulubione kanały"; const val SRC_RECENT = "Ostatnio oglądane"; const val SRC_GROUP = "Grupa kanałów…"; const val SRC_PICK = "Wybrane kanały…"; const val SRC_AUTO = "Automatycznie"
    const val PICK_MAX = 300

    /** Otwarte okno zarządzania (testy). */
    @Volatile var shown: android.app.Dialog? = null; private set

    private fun changed(a: ModernHomeActivity, focus: String? = null) = a.startScreen.layoutChanged(focus)

    /** Okno „Dostosuj ekran Start”: OK na sekcji – jej menu; pierwsza pozycja – dodawanie, ostatnia – układ domyślny. */
    fun show(a: ModernHomeActivity) {
        fun lines(): List<String> = listOf(ADD) + StartLayout.sections().map { StartContent.titleOf(it) } + RESET
        fun iconAt(pos: Int): String { val secs = StartLayout.sections(); return if (pos == 0) PlayerIcon.PLUS else secs.getOrNull(pos - 1)?.let { kindIcon(it.type) } ?: PlayerIcon.REFRESH }
        // wiersz: rysowana ikona rodzaju sekcji (w kolorach tekstu wiersza – także przy zaznaczeniu) + tytuł
        val adapter = object : ArrayAdapter<String>(a, android.R.layout.simple_list_item_1, lines().toMutableList()) {
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View =
                super.getView(position, convertView, parent).also { v ->
                    (v as? android.widget.TextView)?.let { tv ->
                        val ic = PlayerIcon(iconAt(position), tv.textColors).apply { setBounds(0, 0, Ui.dp(22), Ui.dp(22)) }
                        tv.setCompoundDrawablesRelative(ic, null, null, null); tv.compoundDrawablePadding = Ui.dp(14)
                    }
                }
        }
        val lv = ListView(a).apply { this.adapter = adapter; isFocusable = true }
        fun refresh(focusId: String?) {
            adapter.setNotifyOnChange(false); adapter.clear(); adapter.addAll(lines()); adapter.notifyDataSetChanged()
            val i = focusId?.let { id -> StartLayout.sections().indexOfFirst { it.id == id } } ?: -1
            lv.post { lv.requestFocus(); if (i >= 0) lv.setSelection(i + 1) }
        }
        val d = Ui.dialog(a).setTitle(TITLE).setView(lv).setPositiveButton("Gotowe", null).create()
        lv.setOnItemClickListener { _, _, pos, _ ->
            val secs = StartLayout.sections()
            when {
                pos == 0 -> add(a) { s -> refresh(s.id) }
                pos <= secs.size -> secs[pos - 1].let { s -> sectionMenu(a, s, fromWindow = true) { refresh(s.id) } }
                else -> Dialogs.confirm(a, RESET, "Przywrócić układ domyślny? Dodane sekcje znikną z pulpitu (przypięte aplikacje zostają).") {
                    StartLayout.reset(); changed(a); refresh(null)
                }
            }
        }
        // menu sekcji / „Dodaj sekcję” nad oknem: okno pod spodem znika na ten czas (dwa szklane panele nie prześwitują przez siebie)
        lv.viewTreeObserver.addOnWindowFocusChangeListener { has -> d.window?.decorView?.alpha = if (has) 1f else 0f }
        d.setOnDismissListener { if (shown === d) shown = null }
        shown = d
        d.show(); lv.requestFocus()
    }

    /** Menu sekcji [s] (nagłówek sekcji na pulpicie, przytrzymanie OK / MENU na jej kafelku, okno zarządzania). */
    fun sectionMenu(a: ModernHomeActivity, s: Section, fromWindow: Boolean = false, onChanged: (() -> Unit)? = null) {
        val list = StartLayout.sections()
        val i = list.indexOfFirst { it.id == s.id }
        if (i < 0) return
        val items = ArrayList<CardSheet.Action>()
        if (i > 0) items += CardSheet.Action(UP, PlayerIcon.UP) { StartLayout.move(s.id, -1); changed(a, s.id); onChanged?.invoke() }
        if (i < list.size - 1) items += CardSheet.Action(DOWN, PlayerIcon.DOWN) { StartLayout.move(s.id, 1); changed(a, s.id); onChanged?.invoke() }
        if (s.type in StartLayout.CONFIGURABLE) items += CardSheet.Action(CONFIGURE, PlayerIcon.EDIT, description = sourceNote(s)) { configure(a, s) { onChanged?.invoke() } }
        items += CardSheet.Action(REMOVE, PlayerIcon.TRASH) { StartLayout.remove(s.id); changed(a); onChanged?.invoke() }
        if (!fromWindow) {
            // (Tryb Edycji Pulpitu) wygląd kart, elementy i nazwa sekcji – w panelu edycji na żywo
            items.add(0, CardSheet.Action(EDIT_SECTION, PlayerIcon.EDIT, description = "Wygląd kart, elementy, nazwa, widoczność") { StartEditMode.open(a, s.id) })
            items += CardSheet.Action(StartEditMode.TITLE, PlayerIcon.TUNE, description = "Wszystkie sekcje, pasek nawigacji, kopia konfiguracji") { StartEditMode.open(a) }
        }
        CardSheet.actions(a, StartContent.titleOf(s), items, subtitle = "Sekcja ${i + 1} z ${list.size}")
    }

    /** Ikona rodzaju sekcji w oknie „Dodaj sekcję” i na liście zarządzania. */
    fun kindIcon(type: String) = when (type) {
        StartLayout.FAV -> PlayerIcon.STAR; StartLayout.APPS, StartLayout.APP_GROUP -> PlayerIcon.GRID; StartLayout.SYSTEM, StartLayout.SHORTCUTS -> PlayerIcon.SETTINGS
        StartLayout.CHANNELS, StartLayout.NOW -> PlayerIcon.TVSET; StartLayout.GUIDE, StartLayout.CALENDAR -> PlayerIcon.CHAPTERS
        StartLayout.SPORT, StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT, StartLayout.SC_RESULTS, StartLayout.SC_ROUND, StartLayout.SC_TEAM -> PlayerIcon.SPORT
        StartLayout.SC_TABLE -> PlayerIcon.TRENDING
        StartLayout.TOP10 -> PlayerIcon.TRENDING; StartLayout.STUBE -> PlayerIcon.VIDEO; StartLayout.ST_CONTINUE -> PlayerIcon.PLAY
        StartLayout.ST_LIBRARY -> PlayerIcon.BOOKMARK_ADDED; StartLayout.CINEMA -> PlayerIcon.CINEMA; StartLayout.MACROS -> PlayerIcon.AUTOPLAY
        else -> PlayerIcon.PLUS
    }

    private fun sourceNote(s: Section) = when (s.type) {
        StartLayout.TOP10 -> "Platforma i rodzaj rankingu"
        StartLayout.STUBE -> "Zakładka STube"
        StartLayout.MACROS -> "Kanały uruchamiane jednym kliknięciem"
        StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT -> "Automatycznie, ulubione, grupa albo wybrane kanały"
        StartLayout.SC_RESULTS -> "Obserwowane, wybrana liga albo drużyna"
        StartLayout.SC_TABLE, StartLayout.SC_ROUND -> "Liga"
        StartLayout.SC_TEAM -> "Liga i drużyna"
        StartLayout.CALENDAR -> "Widok: tydzień, dwa tygodnie, miesiąc, lista"
        else -> "Ulubione, ostatnie, grupa albo wybrane kanały"
    }

    /** „+ Dodaj sekcję”: rodzaje możliwe do dodania; sekcje ze źródłem – najpierw jego wybór. */
    fun add(a: ModernHomeActivity, onAdded: (Section) -> Unit = {}) {
        val kinds = StartLayout.KINDS.filter { StartLayout.canAdd(it.type) }
        if (kinds.isEmpty()) { X25Actions.toast(a, "Na pulpicie są już wszystkie sekcje"); return }
        fun done(k: StartLayout.Kind, arg: String, title: String = k.presetTitle) {
            StartLayout.add(k.type, arg, k.preset, title)?.let { s ->
                changed(a, s.id); onAdded(s)
                // własna grupa aplikacji: od razu wybór aplikacji (pusta grupa pokazuje tylko kafelek „Dodaj aplikację”)
                if (k.type == StartLayout.APP_GROUP) a.startScreen.pickGroupApps(s)
            }
        }
        fun pick(k: StartLayout.Kind) {
            when {
                k.type == StartLayout.APP_GROUP -> Dialogs.input(a, GROUP_NAME, "", hint = "Np. Gry, Streaming, Narzędzia") { name -> done(k, "", name) }
                k.type in StartLayout.SOURCE_REQUIRED -> pickSource(a, k.type, "") { arg -> done(k, arg) }
                else -> done(k, "")
            }
        }
        // trzy kategorie: funkcje D-iptv Player, aplikacje z systemu, funkcje systemowe boksa
        val cats = StartLayout.CATEGORY_LABELS.indices.filter { c -> kinds.any { it.cat == c } }
        val catIcons = listOf(PlayerIcon.TVSET, PlayerIcon.GRID, PlayerIcon.SETTINGS, PlayerIcon.SPORT)
        CardSheet.actions(a, ADD, cats.map { c ->
            CardSheet.Action(StartLayout.CATEGORY_LABELS[c], catIcons[c], StartLayout.CATEGORY_NOTES[c], "cat:$c") {
                CardSheet.actions(a, StartLayout.CATEGORY_LABELS[c], kinds.filter { it.cat == c }.map { k -> CardSheet.Action(k.label, kindIcon(k.type), k.note, k.key) { pick(k) } })
            }
        })
    }

    /** „Konfiguruj źródło” istniejącej sekcji. */
    fun configure(a: ModernHomeActivity, s: Section, onDone: () -> Unit = {}) {
        pickSource(a, s.type, s.arg) { arg -> StartLayout.setArg(s.id, arg); changed(a, s.id); onDone() }
    }

    private fun pickSource(a: ModernHomeActivity, type: String, current: String, onPick: (String) -> Unit) {
        when (type) {
            StartLayout.TOP10 -> CardSheet.actions(a, "Top 10 – platforma", StremioTop10.PLATFORMS.map { p ->
                CardSheet.Action(p.name, key = p.key) {
                    CardSheet.actions(a, "Top 10 – ${p.name}", listOf(
                        CardSheet.Action("Filmy") { onPick(p.key + "/movie") }, CardSheet.Action("Seriale") { onPick(p.key + "/series") }))
                }
            })
            StartLayout.STUBE -> CardSheet.actions(a, "STube – źródło sekcji", StartLayout.YT_SOURCES.map { (id, label) -> CardSheet.Action(label, key = id) { onPick(id) } })
            StartLayout.MACROS -> pickChannels(a, StartLayout.keysOf(current)) { onPick(StartLayout.keysArg(it)) }
            // sport z programu TV: kanały, z których sekcja bierze transmisje
            StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT -> CardSheet.actions(a, "Sport – kanały sekcji", listOf(
                CardSheet.Action(SRC_AUTO, description = "Kanały sportowe i ulubione z całej listy") { onPick("") },
                CardSheet.Action(SRC_FAV, description = "Tylko kanały oznaczone ★") { onPick(StartLayout.SRC_FAV) },
                CardSheet.Action(SRC_GROUP, description = "Np. Sport, Polsat, Canal+") { pickGroup(a) { g -> onPick(g) } },
                CardSheet.Action(SRC_PICK, description = "Wskaż konkretne stacje") { pickChannels(a, StartLayout.keysOf(current)) { onPick(StartLayout.keysArg(it)) } },
            ))
            StartLayout.SC_RESULTS -> CardSheet.actions(a, "Wyniki – źródło", listOf(
                CardSheet.Action("Obserwowane ligi i drużyny", PlayerIcon.STAR, "Jak pasek wyników w odtwarzaczu") { onPick("") },
                CardSheet.Action("Wybrana liga…", PlayerIcon.SPORT, "Dzisiejsze mecze i ostatnie wyniki") { pickLeague(a) { l -> onPick(StartLayout.SC_LEAGUE + l.id) } },
                CardSheet.Action("Wybrana drużyna…", PlayerIcon.USER, "Ostatnie wyniki i najbliższe mecze") {
                    pickLeague(a) { l -> pickTeam(a, l) { id, name -> onPick(StartLayout.SC_TEAM_PREFIX + ScoreData.teamArg(l, id, name)) } } },
            ))
            StartLayout.SC_TABLE, StartLayout.SC_ROUND -> pickLeague(a) { l -> onPick(l.id) }
            StartLayout.SC_TEAM -> pickLeague(a) { l -> pickTeam(a, l) { id, name -> onPick(ScoreData.teamArg(l, id, name)) } }
            StartLayout.CALENDAR -> CardSheet.actions(a, "Kalendarz – widok", StartCalendar.VIEWS.map { (id, label) -> CardSheet.Action(label, key = id) { onPick(id) } })
            else -> CardSheet.actions(a, "Źródło kanałów", listOf(
                CardSheet.Action(SRC_FAV, description = "Kanały oznaczone ★") { onPick(StartLayout.SRC_FAV) },
                CardSheet.Action(SRC_RECENT, description = "Historia oglądania telewizji") { onPick(StartLayout.SRC_RECENT) },
                CardSheet.Action(SRC_GROUP, description = "Np. Sport, Filmy, Informacje") { pickGroup(a) { g -> onPick(g) } },
                CardSheet.Action(SRC_PICK, description = "Wskaż konkretne stacje") { pickChannels(a, StartLayout.keysOf(current)) { onPick(StartLayout.keysArg(it)) } },
            ))
        }
    }

    /** Wybór ligi mającej tabelę i terminarz w bieżącym źródle wyników. */
    private fun pickLeague(a: ModernHomeActivity, onPick: (Scores.League) -> Unit) {
        val list = Scores.available().filter { ScoreData.supports(it) }
        if (list.isEmpty()) { X25Actions.toast(a, "Brak lig z tabelą i terminarzem"); return }
        Dialogs.menu(a, "Liga", list.map { l -> l.name to { onPick(l) } })
    }

    private fun pickTeam(a: ModernHomeActivity, l: Scores.League, onPick: (String, String) -> Unit) {
        a.lifecycleScope.launch {
            val teams = runCatching { Scores.teams(l) }.getOrElse { X25Actions.toast(a, "Nie udało się pobrać drużyn: " + (it.message ?: "błąd sieci")); return@launch }
            if (teams.isEmpty()) { X25Actions.toast(a, "Brak drużyn tej ligi"); return@launch }
            Dialogs.menu(a, "Drużyna – " + StartCalendar.leagueLabel(l.name), teams.sortedBy { it.second }.map { (id, name) -> name to { onPick(id, name) } })
        }
    }

    private fun realGroups() = Repository.groups().filter { it != Repository.ALL && it != Repository.FAV && it != Repository.RECENT && it != Repository.SEARCH }

    private fun pickGroup(a: ModernHomeActivity, onPick: (String) -> Unit) {
        val groups = realGroups()
        if (groups.isEmpty()) { X25Actions.toast(a, "Najpierw dodaj listę kanałów"); return }
        Dialogs.menu(a, "Grupa kanałów", groups.map { g -> Ui.stripIcon(g) to { onPick(g) } })
    }

    /** Wybór kanałów: najpierw grupa (lista bywa ogromna), potem zaznaczanie; kanały zaznaczone wcześniej w innych grupach zostają. */
    private fun pickChannels(a: ModernHomeActivity, selected: List<String>, onDone: (List<String>) -> Unit) {
        val groups = listOf(Repository.FAV) + realGroups()
        if (Repository.channels.isEmpty()) { X25Actions.toast(a, "Najpierw dodaj listę kanałów"); return }
        Dialogs.menu(a, "Wybierz kanały – grupa", groups.map { g ->
            Ui.stripIcon(g) to {
                val list = Repository.channelsFor(g).asSequence().filter { !it.hidden }.take(PICK_MAX).toList()
                if (list.isEmpty()) X25Actions.toast(a, "Ta grupa nie ma kanałów") else {
                    val keys = list.map { it.key }
                    Dialogs.multi(a, Ui.stripIcon(g), list.map { it.name }, BooleanArray(list.size) { keys[it] in selected }) { checked ->
                        val picked = keys.filterIndexed { i, _ -> checked[i] }
                        onDone((selected.filter { it !in keys } + picked).distinct())
                    }
                }
            }
        })
    }
}
