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
        StartLayout.CHANNELS, StartLayout.NOW, StartLayout.TV_PRIME -> PlayerIcon.TVSET; StartLayout.GUIDE, StartLayout.CALENDAR -> PlayerIcon.CHAPTERS
        StartLayout.TV_MOVIES -> PlayerIcon.CINEMA; StartLayout.RECORDINGS -> PlayerIcon.VIDEO
        StartLayout.SPORT, StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT, StartLayout.SC_RESULTS, StartLayout.SC_ROUND, StartLayout.SC_TEAM -> PlayerIcon.SPORT
        StartLayout.SC_TABLE -> PlayerIcon.TRENDING
        StartLayout.TOP10 -> PlayerIcon.TRENDING; StartLayout.STUBE -> PlayerIcon.VIDEO; StartLayout.ST_CONTINUE -> PlayerIcon.PLAY
        StartLayout.ST_LIBRARY -> PlayerIcon.BOOKMARK_ADDED; StartLayout.CINEMA -> PlayerIcon.CINEMA; StartLayout.MACROS -> PlayerIcon.AUTOPLAY
        StartLayout.MIX -> PlayerIcon.TUNE
        StartLayout.SEARCH_STUBE, StartLayout.SEARCH_STREMIO -> PlayerIcon.SEARCH
        else -> PlayerIcon.PLUS
    }

    private fun sourceNote(s: Section) = when (s.type) {
        StartLayout.TOP10 -> "Platforma i rodzaj rankingu"
        StartLayout.STUBE -> "Zakładka STube"
        StartLayout.MACROS -> "Akcje i kanały sekcji"
        StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT -> "Automatycznie, ulubione, grupa albo wybrane kanały"
        StartLayout.SC_RESULTS -> "Obserwowane, wybrana liga albo drużyna"
        StartLayout.SC_TABLE, StartLayout.SC_ROUND -> "Liga"
        StartLayout.SC_TEAM -> "Liga i drużyna"
        StartLayout.CALENDAR -> "Widok: trzy dni, tydzień, dwa lub cztery tygodnie, miesiąc, lista"
        StartLayout.TV_PRIME, StartLayout.TV_MOVIES -> "Automatycznie, ulubione, grupa albo wybrane kanały"
        else -> "Ulubione, ostatnie, grupa albo wybrane kanały"
    }

    /** „+ Dodaj sekcję”: rodzaje możliwe do dodania; sekcje ze źródłem – najpierw jego wybór. */
    fun add(a: ModernHomeActivity, onAdded: (Section) -> Unit = {}) {
        val kinds = StartLayout.KINDS.filter { StartLayout.canAdd(it.type) }
        if (kinds.isEmpty()) { X25Actions.toast(a, "Na pulpicie są już wszystkie sekcje"); return }
        fun done(k: StartLayout.Kind, arg: String, title: String = k.presetTitle) {
            StartLayout.add(k.type, arg, k.preset, title)?.let { s ->
                k.style?.let { st -> StartLayout.setStyle(s.id) { st } }
                changed(a, s.id); onAdded(s)
                // własna grupa aplikacji: od razu wybór aplikacji (pusta grupa pokazuje tylko kafelek „Dodaj aplikację”)
                if (k.type == StartLayout.APP_GROUP) a.startScreen.pickGroupApps(s)
                if (k.type == StartLayout.MIX) mixAdd(a, s.id)
            }
        }
        fun pick(k: StartLayout.Kind) {
            when {
                k.type == StartLayout.APP_GROUP -> Dialogs.input(a, GROUP_NAME, "", hint = "Np. Gry, Streaming, Narzędzia") { name -> done(k, "", name) }
                k.type == StartLayout.MIX -> Dialogs.input(a, MIX_NAME, "", hint = StartLayout.MIX_TITLE) { name -> done(k, "", name.ifBlank { StartLayout.MIX_TITLE }) }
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
        if (s.type == StartLayout.MACROS) { macroPick(a, s.id) { changed(a, s.id); onDone() }; return }
        pickSource(a, s.type, s.arg) { arg -> StartLayout.setArg(s.id, arg); changed(a, s.id); onDone() }
    }

    const val MACRO_ACTIONS = "Akcje D-iptv Player"; const val MACRO_CHANNELS = "Kanały uruchamiane jednym kliknięciem"
    /** Ostatnie okno wyboru elementów „Szybkich akcji” (testy). */
    @Volatile var lastMacroPick: List<CardSheet.Action> = emptyList(); private set

    /**
     * „Szybkie akcje”: wybór elementów sekcji – akcje (zaznaczanie z listy [StartLayout.MACRO_ITEMS]) i kanały. Dotychczasowa
     * kolejność zostaje, nowe elementy trafiają na koniec; sekcja musi mieć co najmniej jeden element.
     */
    fun macroPick(a: ModernHomeActivity, id: String, onDone: () -> Unit = {}) {
        fun cur() = StartLayout.section(id)?.let { StartLayout.macroItems(it) }.orEmpty()
        fun put(l: List<String>) { if (l.isEmpty()) X25Actions.toast(a, "Sekcja musi mieć co najmniej jeden element") else { StartLayout.setItems(id, l); onDone() } }
        val acts = listOf(
            CardSheet.Action(MACRO_ACTIONS, PlayerIcon.AUTOPLAY, StartLayout.MACRO_ITEMS.joinToString(", ") { it.second }, "acts") {
                val before = cur(); val all = StartLayout.MACRO_ITEMS.map { StartLayout.MACRO_ACT + it.first }
                Dialogs.multi(a, MACRO_ACTIONS, StartLayout.MACRO_ITEMS.map { it.second }, BooleanArray(all.size) { all[it] in before }) { checked ->
                    val on = all.filterIndexed { i, _ -> checked[i] }
                    put(before.filter { !it.startsWith(StartLayout.MACRO_ACT) || it in on } + on.filter { it !in before })
                }
            },
            CardSheet.Action(MACRO_CHANNELS, PlayerIcon.TVSET, "Wskaż konkretne stacje", "channels") {
                val before = cur(); val had = before.filter { it.startsWith(StartLayout.MACRO_CH) }.map { it.removePrefix(StartLayout.MACRO_CH) }
                pickChannels(a, had) { keys -> val on = keys.map { StartLayout.MACRO_CH + it }
                    put(before.filter { !it.startsWith(StartLayout.MACRO_CH) || it in on } + on.filter { it !in before }) }
            })
        lastMacroPick = acts
        CardSheet.actions(a, "Szybkie akcje – elementy", acts)
    }

    /** (Po 7.43) Wybór źródła nowej / zmienianej zakładki sekcji [s] – te same źródła co „Konfiguruj źródło”. */
    fun pickTab(a: ModernHomeActivity, s: Section, onPick: (String) -> Unit) = pickSource(a, s.type, "", onPick)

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
            StartLayout.TV_PRIME, StartLayout.TV_MOVIES -> CardSheet.actions(a, "Kanały sekcji", listOf(
                CardSheet.Action(SRC_AUTO, description = if (type == StartLayout.TV_PRIME) "Ulubione, a bez nich pierwsze kanały listy" else "Ulubione i kolejne kanały listy") { onPick("") },
                CardSheet.Action(SRC_FAV, description = "Tylko kanały oznaczone ★") { onPick(StartLayout.SRC_FAV) },
                CardSheet.Action(SRC_GROUP, description = "Np. Filmy, Ogólne, Polsat, Canal+") { pickGroup(a) { g -> onPick(g) } },
                CardSheet.Action(SRC_PICK, description = "Wskaż konkretne stacje") { pickChannels(a, StartLayout.keysOf(current)) { onPick(StartLayout.keysArg(it)) } },
            ))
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
    const val MIX_ADD = "Dodaj kafelek"; const val MIX_NAME = "Nazwa sekcji mieszanej"
    const val MIX_STUBE_HINT = "Inne playlisty i kanały: długie OK na kafelku w STube → „Dodaj do Start”"

    /** (7.42) „Dodaj kafelek” sekcji mieszanej [id]: kategoria → wybór pozycji (zaznaczone = na pulpicie; kolejność dotychczasowych zostaje). */
    fun mixAdd(a: ModernHomeActivity, id: String) {
        fun cur() = StartLayout.section(id)?.items ?: emptyList()
        // [all] – wszystkie pozycje okna, [on] – zaznaczone; elementy spoza okna bez zmian
        fun put(all: List<String>, on: List<String>) {
            val before = cur()
            StartLayout.setItems(id, (before.filter { it !in all || it in on } + on.filter { it !in before }).take(StartLayout.MIX_MAX)); changed(a, id)
        }
        CardSheet.actions(a, MIX_ADD, listOf(
            CardSheet.Action("Aplikacje", PlayerIcon.GRID, "Aplikacje zainstalowane na urządzeniu", "mix:apps") {
                val apps = a.startScreen.appsNow
                if (apps.isEmpty()) X25Actions.toast(a, "Brak aplikacji do dodania") else {
                    val all = apps.map { StartLayout.MIX_APP + it.id }; val before = cur()
                    Dialogs.multi(a, "Aplikacje", apps.map { it.label }, BooleanArray(all.size) { all[it] in before }) { c -> put(all, all.filterIndexed { i, _ -> c[i] }) }
                }
            },
            CardSheet.Action("Kanały TV", PlayerIcon.TVSET, "Kanały z listy – włączane jednym kliknięciem", "mix:tv") {
                pickChannels(a, cur().filter { it.startsWith(StartLayout.MIX_CH) }.map { it.drop(2) }) { keys ->
                    val before = cur(); val on = keys.map { StartLayout.MIX_CH + it }
                    StartLayout.setItems(id, (before.filter { !it.startsWith(StartLayout.MIX_CH) || it in on } + on.filter { it !in before }).take(StartLayout.MIX_MAX)); changed(a, id)
                }
            },
            CardSheet.Action("Skróty systemu i ustawień", PlayerIcon.SETTINGS, "Sieć, Bluetooth, pamięć, RAM, pogoda, karty Ustawień D-iptv Player", "mix:sys") {
                val items = StartLayout.sysItems(); val all = items.map { StartLayout.MIX_SYS + it.first }; val before = cur()
                Dialogs.multi(a, "Skróty systemu i ustawień", items.map { it.second }, BooleanArray(all.size) { all[it] in before }) { c -> put(all, all.filterIndexed { i, _ -> c[i] }) }
            },
            CardSheet.Action("Playlisty i kanały STube", PlayerIcon.VIDEO, MIX_STUBE_HINT, "mix:yt") {
                val before = cur()
                // zapisane linki („Moje linki”), lista „Do obejrzenia później” oraz kafelki STube już dodane do tej sekcji
                val known = (pl.iptv.tv.data.StubeLinks.all().map { StartLayout.ytItem(STubeScreen.PL_LINK + it.id, it.title, it.thumb) } +
                    StartLayout.ytItem(STubeScreen.PL_LATER, "Do obejrzenia później")).filter { k -> before.none { StartLayout.ytOf(it)?.id == StartLayout.ytOf(k)?.id } }
                val all = before.filter { it.startsWith(StartLayout.MIX_YT) } + known
                Dialogs.multi(a, "Playlisty i kanały STube", all.map { StartLayout.ytOf(it)?.title ?: it }, BooleanArray(all.size) { all[it] in before }) { c -> put(all, all.filterIndexed { i, _ -> c[i] }) }
                X25Actions.toast(a, MIX_STUBE_HINT)
            }), subtitle = StartLayout.section(id)?.let { StartContent.titleOf(it) }.orEmpty())
    }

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
