package pl.iptv.tv.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import pl.iptv.tv.BuildConfig
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.ScoreData
import pl.iptv.tv.data.Scores
import pl.iptv.tv.data.StartCalendar
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StartLayout.Section
import pl.iptv.tv.data.X25Action
import pl.iptv.tv.ui.theme.LocalObsidianGlass
import pl.iptv.tv.ui.theme.ObsidianGlass
import pl.iptv.tv.ui.theme.glassSurface
import pl.iptv.tv.ui.theme.v2PillTab

/**
 * (Po 7.40) Pulpit Start – ekran launchera w obu motywach (Nowoczesny: boczny pasek ikon, Nowoczesny v2: górny pasek zakładek).
 * Ta sama treść i te same komponenty w obu motywach; różni je tylko faktura kart i fokus, brane z motywu
 * ([ModernHomeActivity.item]: v1 – jasna ramka [modernFrame], v2 – szkło z błękitną ramką i poświatą).
 *
 * U góry przypięty pasek stanu ([StatusBar]): sieć, Bluetooth, pamięć RAM (zwalnianie jednym kliknięciem), zasilanie,
 * „Dostosuj ekran Start”, data i zegar. Niżej przewijana lista sekcji ([Sections]) w kolejności z [StartLayout]:
 * ulubione aplikacje (banery 16:9), wszystkie aplikacje (siatka z filtrami), pamięć i ustawienia systemu oraz sekcje treści
 * dodane przez użytkownika ([StartContent]). Baner hero, Top 10, kina i „Kontynuuj oglądanie” nie są już stałą częścią Startu –
 * zostają w swoich zakładkach, a tutaj pojawiają się tylko, gdy użytkownik doda je jako sekcję.
 *
 * Wydajność: lista i rzędy leniwe ze stałymi kluczami i typami treści, obrazy aplikacji rysowane w tle w rozmiarze kafelka
 * ([StartApps]), powiększenie fokusu wyłącznie w warstwie GPU, zapas miejsca wokół kafelków (ramka i poświata nie są
 * przycinane), zaznaczony kafelek rysowany nad sąsiadami. Układ liczony z szerokości ekranu ([ModernHomeActivity.Dims]) –
 * TV, tablet (poziomo i pionowo), telefon w poziomie i w pionie.
 */
internal class StartScreen(private val a: ModernHomeActivity) {
    val content = StartContent(a)

    private var apps by mutableStateOf<List<StartApps.App>>(emptyList())
    private var appsLoaded by mutableStateOf(false)
    private var status by mutableStateOf(StartSystem.Status())
    private var date by mutableStateOf("")
    private var layoutTick by mutableIntStateOf(0)
    private var dataTick by mutableIntStateOf(0)
    private var filter by mutableIntStateOf(runCatching { Prefs.startAppFilter }.getOrDefault(0).coerceIn(0, StartApps.FILTERS.size - 1))
    private var boosting by mutableStateOf(false)
    private var statusJob: Job? = null
    private var receiver: BroadcastReceiver? = null
    private var autoFocused = false
    private var weather by mutableStateOf(runCatching { Prefs.weatherText }.getOrDefault(""))
    private var calJob: Job? = null
    private var lastScoreLoad = 0L

    /** (Tryb Edycji Pulpitu) Panel edycji otwarty; [editing] – sekcja wybrana w panelu (podświetlona, przewijana w pole widzenia). */
    var editMode by mutableStateOf(false); private set
    var editing by mutableStateOf<String?>(null); private set
    fun beginEdit(sectionId: String? = null) { editMode = true; editing = sectionId }
    fun editTarget(sectionId: String?) { if (editing != sectionId) editing = sectionId }
    /** Koniec edycji: kursor na pierwszy kafelek ostatnio edytowanej sekcji (gdy jest na pulpicie), inaczej na ikonę „Edytuj pulpit”. */
    fun endEdit() {
        val id = editing
        editMode = false; editing = null
        val key = id?.let { StartLayout.section(it) }?.takeIf { !it.hidden }?.let { firstKey(it) }
        a.requestFocusKey(key ?: barKey(StartLayout.BAR_EDIT))
    }
    /** Aplikacje urządzenia (panel edycji: nazwy i wybór aplikacji grupy). */
    val appsNow: List<StartApps.App> get() = apps

    // ---- testy ----
    val appLabels get() = apps.map { it.label }
    val pinnedLabels get() = StartLayout.pinned().mapNotNull { id -> apps.firstOrNull { it.id == id }?.label }
    val statusNow get() = status
    val filterNow get() = filter
    val sectionIds get() = StartLayout.sections().map { it.id }

    private val isV2 get() = ModernV2.active
    private val d get() = a.dimsNow
    private val touch by lazy { !TvResolution.isTv(a) }

    // ---------------- cykl życia ----------------

    fun onStart() {
        statusJob?.cancel()
        statusJob = a.lifecycleScope.launch {
            while (isActive) { refreshStatus(); tickScores(); refreshWeather(); delay(StartSystem.REFRESH_MS) }
        }
        lastScoreLoad = android.os.SystemClock.elapsedRealtime()
        // kalendarz: dodane / usunięte / ukryte wydarzenie – tylko sekcje kalendarza od nowa
        calJob?.cancel()
        calJob = a.lifecycleScope.launch {
            var first = true
            StartCalendar.changes.collect { if (first) first = false else content.reloadTypes(setOf(StartLayout.CALENDAR)) }
        }
        if (receiver == null) runCatching {
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { a.lifecycleScope.launch { delay(600); refreshStatus() } } }
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_UNMOUNTED); addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_EJECT); addAction(Intent.ACTION_MEDIA_BAD_REMOVAL); addDataScheme("file")
            }
            ContextCompat.registerReceiver(a, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
    }

    fun onStop() {
        statusJob?.cancel(); statusJob = null
        calJob?.cancel(); calJob = null
        receiver?.let { r -> runCatching { a.unregisterReceiver(r) } }; receiver = null
        content.cancel()
    }

    /** Powrót na pulpit: lista aplikacji (zainstalowane / usunięte), stan urządzenia, treść sekcji. */
    fun onResume() { reloadApps(); content.reloadTypes(StartLayout.SEARCH_TYPES) }      // (Po 7.42) ostatnio szukane po powrocie z wyników

    /** Zmiana danych aplikacji (lista kanałów, EPG, historia) albo klucza / konta – sekcje treści od nowa. */
    fun reload() { dataTick++ }

    /** Zmiana układu ([StartLayout]): lista przebudowana; kursor ze zniknionej sekcji wraca na pasek stanu. */
    fun layoutChanged(focusSection: String? = null) {
        layoutTick++
        val cur = a.focusNow ?: a.focusedKey
        val sec = cur?.takeIf { it.startsWith("r:") }?.removePrefix("r:")?.substringBefore('|')
        if (sec != null && StartLayout.visible().none { it.id == sec }) a.requestFocusKey(ModernHomeActivity.HERO_PLAY)
    }

    /** Zmiana obserwowanych lig / drużyn: sekcje wyników i kalendarz od nowa. */
    fun reloadScores() { lastScoreLoad = android.os.SystemClock.elapsedRealtime(); content.reloadTypes(StartLayout.SCORE_TYPES + StartLayout.CALENDAR) }

    /** Wyniki odświeżane tylko, gdy Start jest na ekranie: mecz na żywo – co [StartContent.SCORE_LIVE_MS], inaczej co [StartContent.SCORE_IDLE_MS]. */
    private fun tickScores() {
        if (a.sectionNow != 0 || !content.hasTypes(StartLayout.SCORE_TYPES)) return
        val now = android.os.SystemClock.elapsedRealtime()
        val live = content.rows.values.any { r -> r.items.any { (it as? StartContent.MatchItem)?.match?.state == Scores.State.LIVE } }
        if (now - lastScoreLoad < (if (live) StartContent.SCORE_LIVE_MS else StartContent.SCORE_IDLE_MS)) return
        lastScoreLoad = now
        content.reloadTypes(if (live) StartContent.LIVE_SCORE_TYPES else StartLayout.SCORE_TYPES)
    }

    /** Pogoda (pigułka paska / kafelek): z pamięci [pl.iptv.tv.data.Weather] (pobieranie najwyżej co 30 min), tylko gdy jest pokazywana. */
    private suspend fun refreshWeather() {
        val shown = StartLayout.BAR_WEATHER in StartLayout.bar() || StartLayout.visible().any { StartLayout.SYS_WEATHER in it.items || (it.type == StartLayout.WIDGETS && StartLayout.W_WEATHER in StartLayout.itemsOf(it)) }
        if (!shown) return
        val w = runCatching { pl.iptv.tv.data.Weather.refresh() }.getOrNull()?.takeIf { it.isNotBlank() } ?: runCatching { Prefs.weatherText }.getOrDefault("")
        if (w != weather) weather = w
    }

    private fun openSettingsTab(n: Int) = a.startActivity(SettingsActivity.intentFrom(a).putExtra("tab", n))

    /** „Sprawdź aktualizacje”: ekran postępu aktualizacji (sprawdzenie, pobranie, instalacja). */
    internal fun checkUpdate() {
        if (!runCatching { pl.iptv.tv.update.Updater.begin(a, pl.iptv.tv.update.Updater.Source.Url) }.getOrDefault(false)) toast("Nie można teraz sprawdzić aktualizacji")
    }

    /** Dzisiejsze mecze obserwowanych (pigułka „Wyniki”). */
    private fun scoresSheet() {
        val list = Scores.last
        if (list.isEmpty()) { openSettingsTab(StartContent.SCORES_TAB); return }
        val now = System.currentTimeMillis()
        CardSheet.actions(a, "Wyniki", list.take(StartContent.MATCH_MAX).map { m ->
            CardSheet.Action(if (m.away.isBlank()) m.home else "${m.home}  ${m.shownScore}  ${m.away}", PlayerIcon.SPORT,
                StartContent.matchLabel(m, now) + "  ·  " + StartCalendar.leagueLabel(m.leagueName), "m:" + m.id) { StartCalendarUi.match(a, m) }
        })
    }

    private suspend fun refreshStatus() {
        val s = runCatching { StartSystem.read(a.applicationContext) }.getOrNull() ?: return
        if (s != status) status = s
        val dt = runCatching { java.text.SimpleDateFormat("EEE, d MMM", java.util.Locale.getDefault()).format(java.util.Date()) }.getOrDefault("")
        if (dt != date) date = dt
    }

    private fun reloadApps() {
        a.lifecycleScope.launch {
            val l = runCatching { StartApps.load(a.applicationContext) }.getOrNull() ?: return@launch
            // pierwsze uruchomienie pulpitu: kilka aplikacji wideo przypiętych z góry (rząd nie zaczyna od pustego)
            if (!Prefs.has("start_pinned")) StartLayout.setPinned(l.filter { it.category == StartApps.CAT_VIDEO && !it.system && !StartApps.isModule(it) }.take(SEED_PINNED).map { it.id })
            if (l.size != apps.size || l.indices.any { l[it] !== apps[it] }) apps = l
            appsLoaded = true
            // start pulpitu: kursor na pierwszej ulubionej aplikacji (gdy użytkownik jeszcze nic nie zaznaczył)
            if (!autoFocused) {
                autoFocused = true
                val cur = a.focusNow ?: a.focusedKey
                if (a.sectionNow == 0 && !a.optionsOpen && (cur == null || cur == ModernHomeActivity.HERO_PLAY)) entryKey()?.let { a.requestFocusKey(it) }
            }
        }
    }

    /** Pierwszy kafelek sekcji [s] (klucz fokusu); null – sekcja jeszcze bez treści. */
    fun firstKey(s: Section): String? {
        val item = when (s.type) {
            StartLayout.FAV -> StartLayout.pinned().firstOrNull { p -> apps.any { it.id == p } } ?: ADD_KEY
            StartLayout.APP_GROUP -> s.items.firstOrNull { p -> apps.any { it.id == p } } ?: ADD_KEY
            StartLayout.APPS -> "f:$filter"
            StartLayout.SYSTEM, StartLayout.SHORTCUTS -> systemItems(status, s).firstOrNull()?.key ?: return null
            else -> when (val x = content.rows[s.id]?.items?.firstOrNull() ?: return null) {
                is StartContent.TableItem -> "t:" + (x.rows.firstOrNull()?.teamId ?: return null)
                is StartContent.CalItem -> "d:" + StartCalendar.dayKey(StartCalendar.dateOf(System.currentTimeMillis()))
                else -> x.key
            }
        }
        return "r:${s.id}|$item"
    }

    /** Pierwszy kafelek pierwszej widocznej sekcji (wejście z paska nawigacji / start); null – pasek stanu. */
    fun entryKey(): String? = StartLayout.visible().firstOrNull()?.let { firstKey(it) }

    // ---------------- akcje ----------------

    private fun toast(t: String) = X25Actions.toast(a, t)

    internal fun boost() {
        if (boosting) return
        boosting = true
        a.lifecycleScope.launch {
            val freed = runCatching { StartSystem.boost(a.applicationContext) }.getOrDefault(0L)
            refreshStatus()
            boosting = false
            toast(if (freed >= BOOST_MIN_BYTES) "Zwolniono ${StartSystem.gb(freed)} pamięci RAM" else "Pamięć RAM jest już zoptymalizowana")
        }
    }

    fun menu(s: Section) = StartCustomizeUi.sectionMenu(a, s)
    private fun sectionAction(s: Section) = CardSheet.Action(SECTION_OPTIONS, PlayerIcon.TUNE, description = StartContent.titleOf(s)) { menu(s) }

    /** Menu ulubionej aplikacji: otwórz, przesuń w lewo / prawo, odepnij, informacje, odinstaluj. */
    fun favMenu(s: Section, app: StartApps.App) {
        val list = StartLayout.pinned().filter { p -> apps.any { it.id == p } }
        val i = list.indexOf(app.id)
        val key = "r:${s.id}|${app.id}"
        val items = ArrayList<CardSheet.Action>()
        items += CardSheet.Action(OPEN, PlayerIcon.PLAY) { StartApps.launch(a, app) }
        if (i > 0) items += CardSheet.Action(MOVE_LEFT, PlayerIcon.LEFT) { StartLayout.movePinned(app.id, -1); layoutTick++; a.requestFocusKey(key) }
        if (i in 0 until list.size - 1) items += CardSheet.Action(MOVE_RIGHT, PlayerIcon.RIGHT) { StartLayout.movePinned(app.id, 1); layoutTick++; a.requestFocusKey(key) }
        items += CardSheet.Action(UNPIN, PlayerIcon.UNPIN) { StartLayout.unpin(app.id); layoutTick++; a.requestFocusKey(list.getOrNull(i + 1)?.let { "r:${s.id}|$it" } ?: list.getOrNull(i - 1)?.let { "r:${s.id}|$it" } ?: "r:${s.id}|$ADD_KEY") }
        items += CardSheet.Action(APP_INFO, PlayerIcon.INFO) { StartApps.info(a, app) }
        items += CardSheet.Action(UNINSTALL, PlayerIcon.TRASH) { StartApps.uninstall(a, app) }
        items += sectionAction(s)
        CardSheet.actions(a, app.label, items)
    }

    /** Menu aplikacji własnej grupy ([StartLayout.APP_GROUP]): otwórz, przesuń, usuń z grupy, informacje. */
    fun groupMenu(s: Section, app: StartApps.App) {
        val list = s.items.filter { p -> apps.any { it.id == p } }
        val i = list.indexOf(app.id)
        val key = "r:${s.id}|${app.id}"
        val items = ArrayList<CardSheet.Action>()
        items += CardSheet.Action(OPEN, PlayerIcon.PLAY) { StartApps.launch(a, app) }
        if (i > 0) items += CardSheet.Action(MOVE_LEFT, PlayerIcon.LEFT) { StartLayout.moveItem(s.id, app.id, -1); a.requestFocusKey(key) }
        if (i in 0 until list.size - 1) items += CardSheet.Action(MOVE_RIGHT, PlayerIcon.RIGHT) { StartLayout.moveItem(s.id, app.id, 1); a.requestFocusKey(key) }
        items += CardSheet.Action(GROUP_REMOVE, PlayerIcon.UNPIN) {
            StartLayout.removeItem(s.id, app.id)
            a.requestFocusKey("r:${s.id}|" + (list.getOrNull(i + 1) ?: list.getOrNull(i - 1) ?: ADD_KEY))
        }
        items += CardSheet.Action(APP_INFO, PlayerIcon.INFO) { StartApps.info(a, app) }
        items += sectionAction(s)
        CardSheet.actions(a, app.label, items)
    }

    /** Wybór aplikacji własnej grupy (kolejność dotychczasowych zostaje, nowe na końcu). */
    fun pickGroupApps(s: Section) {
        if (apps.isEmpty()) { toast("Brak aplikacji do dodania"); return }
        val before = StartLayout.section(s.id)?.items ?: s.items
        Dialogs.multi(a, StartContent.titleOf(s), apps.map { it.label }, BooleanArray(apps.size) { apps[it].id in before }) { checked ->
            val on = apps.filterIndexed { i, _ -> checked[i] }.map { it.id }
            StartLayout.setItems(s.id, before.filter { it in on } + on.filter { it !in before })
        }
    }

    /** (7.42) Menu kafelka sekcji mieszanej: kolejność, własna nazwa, usunięcie, kolejny kafelek, opcje sekcji. */
    fun mixMenu(sec: Section, tileKey: String) {
        val s = StartLayout.section(sec.id) ?: return
        val item = content.mixItems[tileKey]?.takeIf { it in s.items } ?: run { menu(s); return }
        val label = s.names[item] ?: StartLayout.mixLabel(item) { id -> apps.firstOrNull { it.id == id }?.label }
        CardSheet.actions(a, label, listOf(
            CardSheet.Action(MOVE_LEFT, PlayerIcon.LEFT) { StartLayout.moveItem(s.id, item, -1) },
            CardSheet.Action(MOVE_RIGHT, PlayerIcon.RIGHT) { StartLayout.moveItem(s.id, item, 1) },
            CardSheet.Action(TILE_RENAME, PlayerIcon.EDIT) {
                Dialogs.input(a, TILE_RENAME, s.names[item].orEmpty(), hint = label, neutral = "Domyślna" to { StartLayout.setName(s.id, item, "") }) { StartLayout.setName(s.id, item, it) } },
            CardSheet.Action(TILE_REMOVE, PlayerIcon.TRASH) { StartLayout.removeItem(s.id, item) },
            CardSheet.Action(StartCustomizeUi.MIX_ADD, PlayerIcon.PLUS) { StartCustomizeUi.mixAdd(a, s.id) },
            sectionAction(s)), subtitle = StartContent.titleOf(s))
    }

    /** Menu aplikacji z siatki: otwórz, przypnij / odepnij, informacje, odinstaluj. */
    fun appMenu(s: Section, app: StartApps.App) {
        val pinned = StartLayout.isPinned(app.id)
        val items = ArrayList<CardSheet.Action>()
        items += CardSheet.Action(OPEN, PlayerIcon.PLAY) { StartApps.launch(a, app) }
        items += if (pinned) CardSheet.Action(UNPIN_FAV, PlayerIcon.UNPIN) { StartLayout.unpin(app.id); layoutTick++ }
            else CardSheet.Action(PIN, PlayerIcon.PIN) { StartLayout.pin(app.id); layoutTick++; toast("Przypięto: ${app.label}") }
        items += CardSheet.Action(APP_INFO, PlayerIcon.INFO) { StartApps.info(a, app) }
        items += CardSheet.Action(UNINSTALL, PlayerIcon.TRASH) { StartApps.uninstall(a, app) }
        items += sectionAction(s)
        CardSheet.actions(a, app.label, items)
    }

    /** „+ Dodaj aplikację”: zaznaczanie ulubionych na liście wszystkich aplikacji (kolejność dotychczasowych zostaje). */
    fun addApps() {
        if (apps.isEmpty()) { toast("Brak aplikacji do dodania"); return }
        val before = StartLayout.pinned()
        Dialogs.multi(a, ADD_APP, apps.map { it.label }, BooleanArray(apps.size) { apps[it].id in before }) { checked ->
            val on = apps.filterIndexed { i, _ -> checked[i] }.map { it.id }
            StartLayout.setPinned(before.filter { it in on || apps.none { x -> x.id == it } } + on.filter { it !in before })
            layoutTick++
        }
    }

    /** MENU na pilocie: menu aplikacji / sekcji pod kursorem; false – kursor poza sekcjami (panel „Profil i opcje”). */
    fun onMenuKey(): Boolean {
        val k = a.focusNow ?: return false
        if (!k.startsWith("r:")) return false
        val id = k.removePrefix("r:").substringBefore('|'); val item = k.substringAfter('|')
        val s = StartLayout.sections().firstOrNull { it.id == id } ?: return false
        if (item == ADD_KEY && s.type == StartLayout.APP_GROUP) { menu(s); return true }
        // „Dodaj aplikację” i filtry nie mają własnego menu – MENU otwiera tam panel „Profil i opcje”
        if (item == ADD_KEY || item.startsWith("f:")) return false
        if (s.type == StartLayout.MIX) { mixMenu(s, item); return true }
        val app = apps.firstOrNull { it.id == item }
        when {
            app != null && s.type == StartLayout.FAV -> favMenu(s, app)
            app != null && s.type == StartLayout.APP_GROUP -> groupMenu(s, app)
            app != null -> appMenu(s, app)
            else -> menu(s)
        }
        return true
    }

    // ================= UI =================

    /** Powierzchnia kafelka: v2 – szkło (fokus: tint), Nowoczesny – ciemny gradient w barwie akcentu z połyskiem. */
    @Composable
    private fun Modifier.tileSurface(r: Dp, focused: Boolean): Modifier {
        val c = LocalModern.current
        if (isV2) return this.glassSurface(r, opacity = LocalObsidianGlass.current.opacity)
            .then(if (focused) Modifier.background(ObsidianGlass.Tokens.FocusTint, RoundedCornerShape(r)) else Modifier)
        val brush = remember(c.panel, c.accent) { Brush.linearGradient(listOf(lerp(c.panel, c.accent, 0.3f), lerp(c.panel, Color.Black, 0.25f))) }
        return this.modernTileSheen(r).background(brush, RoundedCornerShape(r))
    }


    // ---------------- pasek stanu ----------------

    /** Klucz fokusu pigułki górnego paska: pierwsza ma [ModernHomeActivity.HERO_PLAY] (wejście na pasek z każdego miejsca pulpitu). */
    fun barKey(id: String): String = if (StartLayout.bar().firstOrNull() == id) ModernHomeActivity.HERO_PLAY else "h:st:$id"

    /** Zasięg ramki i poświaty fokusu poza kafelek (v2: ramka 2 dp + odstęp + trzy pierścienie poświaty). */
    private val halo: Dp get() = if (isV2) 14.dp else 6.dp

    private class BarChip(val icon: String, val text: String, val label: String, val active: Boolean = false, val run: () -> Unit)

    /** Treść pigułki [id] górnego paska; [wide] / [tight] – ile miejsca na podpis. */
    private fun barChip(id: String, st: StartSystem.Status, wide: Boolean, tight: Boolean): BarChip? = when (id) {
        StartLayout.BAR_NET -> {
            val (icon, text) = when (st.net) {
                StartSystem.NET_WIFI -> X25Icons.WIFI to if (tight) "Wi-Fi" else st.netName.ifBlank { "Wi-Fi" }
                StartSystem.NET_ETH -> X25Icons.ETHERNET to if (st.netName.isBlank() || !wide) "Ethernet" else "Ethernet · ${st.netName}"
                StartSystem.NET_MOBILE -> StartSystem.IC_MOBILE to if (tight) "LTE" else "Sieć komórkowa"
                else -> X25Icons.OFFLINE to "Brak sieci"
            }
            BarChip(icon, text, "Sieć: $text") { StartSystem.openSettings(a, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS) }
        }
        StartLayout.BAR_BT -> {
            val t = when { !st.btKnown -> "Bluetooth"; !st.btOn -> "Bluetooth wył."; st.btDevices > 0 -> "Bluetooth · ${st.btDevices}"; else -> "Bluetooth wł." }
            BarChip(SystemShortcuts.BLUETOOTH, if (tight) "" else if (wide) t else t.removePrefix("Bluetooth").trim(' ', '·').ifBlank { "BT" },
                if (st.btDevices > 0) "Bluetooth, połączone urządzenia: ${st.btDevices}" else t) {
                StartSystem.openSettings(a, Settings.ACTION_BLUETOOTH_SETTINGS, "com.google.android.intent.action.CONNECT_INPUT") }
        }
        StartLayout.BAR_RAM -> BarChip(StartSystem.IC_RAM, if (boosting) "Zwalnianie…" else if (st.ramTotal > 0) (if (tight) StartSystem.gb(st.ramFree) else "RAM ${StartSystem.gb(st.ramFree)}") else "RAM",
            "Wolna pamięć RAM: ${StartSystem.gb(st.ramFree)} z ${StartSystem.gb(st.ramTotal)}. OK – zwolnij pamięć") { boost() }
        StartLayout.BAR_POWER -> BarChip(X25Icons.POWER, if (wide) StartSystem.POWER_TITLE else "", StartSystem.POWER_TITLE) { StartSystem.powerMenu(a) }
        StartLayout.BAR_EDIT -> BarChip(StartSystem.IC_CUSTOMIZE, if (wide && !tight) StartEditMode.TITLE else "", StartEditMode.TITLE, active = editMode) { StartEditMode.open(a) }
        StartLayout.BAR_WEATHER -> BarChip(StartSystem.IC_WEATHER, weather.ifBlank { if (tight) "" else "Pogoda" }, "Pogoda: " + weather.ifBlank { "ustaw miejscowość" }) { openSettingsTab(StartContent.SCORES_TAB) }
        StartLayout.BAR_UPDATE -> BarChip(StartSystem.IC_UPDATE, if (tight) "" else "v" + BuildConfig.VERSION_NAME, "Wersja ${BuildConfig.VERSION_NAME}. OK – sprawdź aktualizacje") { checkUpdate() }
        StartLayout.BAR_SETTINGS -> BarChip(X25Action.SETTINGS, if (wide) "Ustawienia" else "", "Ustawienia") { X25Actions.run(a, X25Action(X25Action.SETTINGS)) }
        StartLayout.BAR_SEARCH -> BarChip(X25Icons.SEARCH, if (wide) "Szukaj" else "", "Szukaj") { a.search() }
        StartLayout.BAR_GUIDE -> BarChip(X25Action.GUIDE, if (wide) "Program TV" else "", "Program TV") { X25Actions.run(a, X25Action(X25Action.GUIDE)) }
        StartLayout.BAR_REMINDERS -> BarChip(ModernIcons.BELL, if (wide) "Przypomnienia" else "", "Przypomnienia") {
            a.startActivity(Intent(a, EpgSearchActivity::class.java).putExtra(EpgSearchActivity.EXTRA_TAB, EpgSearchActivity.TAB_REMINDERS)) }
        StartLayout.BAR_APPS -> BarChip(X25Action.APPS, if (wide) "Aplikacje" else "", "Wszystkie aplikacje") { X25Actions.run(a, X25Action(X25Action.APPS)) }
        StartLayout.BAR_DISK -> BarChip(SystemShortcuts.STORAGE, if (st.diskTotal > 0 && !tight) "Wolne ${StartSystem.gb(st.diskFree)}" else "",
            "Pamięć urządzenia: wolne ${StartSystem.gb(st.diskFree)} z ${StartSystem.gb(st.diskTotal)}") {
            StartSystem.openSettings(a, Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_MEMORY_CARD_SETTINGS) }
        StartLayout.BAR_FILES -> BarChip(X25Icons.FILES, if (wide) "Pliki" else "", "Pliki") { a.startActivity(pl.iptv.tv.filemanager.ui.FileManagerActivity.intent(a)) }
        StartLayout.BAR_GALLERY -> BarChip(X25Icons.GALLERY, if (wide) "Galeria" else "", "Galeria z telefonu") { a.startActivity(pl.iptv.tv.gallerycast.ui.GalleryCastActivity.intent(a)) }
        StartLayout.BAR_APPSTORE -> BarChip(X25Icons.APPSTORE, if (wide) "Pobierz aplikacje" else "", "Pobierz aplikacje") { openAppStore() }
        StartLayout.BAR_BROWSER -> BarChip(X25Icons.BROWSER, if (wide) "Przeglądarka" else "", "Przeglądarka") { a.startActivity(pl.iptv.tv.browser.BrowserActivity.intent(a)) }
        StartLayout.BAR_INPUTS -> BarChip(StartSystem.IC_INPUT, if (wide) "HDMI" else "", TvInputs.TITLE) { TvInputs.choose(a) }
        StartLayout.BAR_SCORES -> {
            val live = Scores.last.count { it.state == Scores.State.LIVE }
            BarChip(StartSystem.IC_BALL, if (live > 0) "Na żywo: $live" else if (wide) "Wyniki" else "", "Wyniki meczów", active = live > 0) { scoresSheet() }
        }
        else -> null
    }

    /**
     * Przypięty górny pasek pulpitu: pigułki stanu i skrótów w kolejności użytkownika ([StartLayout.bar] – edycja w Trybie Edycji:
     * kolejność, dodawanie, usuwanie, wygląd [StartLayout.barLook], zegar); [start] / [end] – marginesy treści motywu.
     * Pierwsza pigułka ma klucz [ModernHomeActivity.HERO_PLAY].
     */
    @Composable
    fun StatusBar(start: Dp, end: Dp) {
        val c = LocalModern.current
        val ver by StartLayout.changes.collectAsState()
        // (po 7.46) górny pasek ukryty w edycji pulpitu – sam niewielki odstęp nad sekcjami
        if (remember(ver) { StartLayout.barHidden }) { Spacer(Modifier.height(if (d.compact) 6.dp else 12.dp)); return }
        val ids = remember(ver) { StartLayout.bar() }
        val lookNow = remember(ver) { StartLayout.barLook }
        val clockOn = remember(ver) { StartLayout.barClock }
        val st = status
        val phone = d.portrait && d.narrow
        val big = lookNow == 2
        val wide = !d.narrow && lookNow != 1
        // telefon w pionie: same najkrótsze podpisy i bez kolumny zegara (jest w pasku systemu) – wszystkie pigułki mieszczą się bez przewijania
        val tight = (phone && !big) || lookNow == 1
        val hz = halo
        Row(Modifier.fillMaxWidth().padding(start = (start - hz).coerceAtLeast(0.dp), end = end, top = if (d.compact) 0.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            // zapas wokół pigułek wewnątrz przewijanego rzędu = zasięg ramki i poświaty fokusu (nic nie jest przycinane na krawędzi rzędu)
            // (po 7.46) pigułki, które się nie mieszczą – łagodnie wygaszone przy krawędzi (dawniej ucięte ostro pod zegarem)
            val sc = rememberScrollState()
            val fadeEnd = sc.canScrollForward; val fadeStart = sc.canScrollBackward
            Row(Modifier.weight(1f).edgeFade(fadeStart, fadeEnd)   // niski rząd – mała warstwa także na słabszych (tło pulpitu to gradient)
                .horizontalScroll(sc).padding(horizontal = hz, vertical = maxOf(hz, 10.dp)).focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(if (d.compact) 6.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                ids.forEachIndexed { i, id ->
                    val chip = barChip(id, st, wide, tight)
                    if (chip != null) key(id) {
                        Chip(if (i == 0) ModernHomeActivity.HERO_PLAY else "h:st:$id", chip.icon, if (lookNow == 1) "" else chip.text, chip.label,
                            first = i == 0, active = chip.active, big = big, onClick = chip.run)
                    }
                }
            }
            if (clockOn && !phone) Column(Modifier.padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                BasicText(a.clockNow, style = ModernType.section.copy(fontWeight = FontWeight.Medium, color = c.text.copy(alpha = 0.92f),
                    fontSize = if (d.compact) 15.sp else 19.sp, letterSpacing = 0.sp), maxLines = 1, softWrap = false)
                if (!d.compact && date.isNotEmpty()) BasicText(date, style = ModernType.small.copy(color = c.text2), maxLines = 1, softWrap = false)
            }
        }
    }

    @Composable
    private fun Chip(key: String, icon: String, text: String, label: String, first: Boolean = false, active: Boolean = false, big: Boolean = false, onClick: () -> Unit) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val h = if (big) (if (d.compact) 40.dp else 48.dp) else if (d.compact) 34.dp else 40.dp
        val ic = if (big) 22.dp else ICON
        val glass = isV2
        Row(with(a) {
            Modifier.height(h).zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = label }
                .item(key, h / 2, 1.03f, focused, frame = false, toRail = first, onClick = onClick)
        }
            .then(if (glass) Modifier.v2PillTab(focused.value, active, h / 2, c.lowPerf)
                else Modifier.clip(RoundedCornerShape(h / 2)).background(if (focused.value) c.accent else Color.White.copy(alpha = if (active) 0.2f else 0.07f)))
            .padding(horizontal = if (text.isEmpty()) (h - ic) / 2 else if (big) 18.dp else if (d.compact) 11.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
            val ink = if (focused.value) Color.White else c.text.copy(alpha = 0.9f)
            val iconInk = if (focused.value) Color.White else if (glass) ObsidianGlass.Tokens.FocusRing else c.text
            Canvas(Modifier.size(ic)) { StartSystem.draw(this, icon, iconInk) }
            if (text.isNotEmpty()) BasicText(text, Modifier.padding(start = 8.dp),
                style = ModernType.button.copy(color = ink, fontSize = if (big) 15.sp else if (d.compact) 12.sp else 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                maxLines = 1, softWrap = false)
        }
    }

    // ---------------- wygląd sekcji (Tryb Edycji Pulpitu) ----------------

    /**
     * Wygląd sekcji wyliczony z [StartLayout.Style] dla bieżącego ekranu: [scale] – mnożnik rozmiaru kart, [gap] – odstęp między
     * kafelkami, [alpha] – krycie w spoczynku, [zoom] – powiększenie fokusu, [frame] / [tint] – ramka albo podświetlenie
     * wypełnieniem, [grid] / [cols] – siatka wielorzędowa, [ratio] – proporcje ([StartLayout.RATIO_AUTO] – domyślne rodzaju).
     */
    private class Look(val plain: Boolean, val scale: Float, val gap: Dp, val alpha: Float, val labels: Boolean, val zoom: Float, val themed: Boolean,
                       val frame: Boolean, val tint: Boolean, val grid: Boolean, val cols: Int, val ratio: Int,
                       /** Logo na całym kafelku ([StartLayout.COVER_LABELS]), kształt ([StartLayout.SHAPE_LABELS]), zasięg ramki i poświaty fokusu. */
                       val cover: Int, val shape: Int, val halo: Dp,
                       /** Limit kafelków sekcji (0 – bez limitu). */
                       val max: Int = 0) {
        fun <T> cut(l: List<T>): List<T> = if (max > 0 && l.size > max) l.take(max) else l
        val pill get() = ratio == StartLayout.RATIO_PILL
        /** Zapas nad / pod kafelkiem o wysokości [h]: połowa przyrostu powiększenia + ramka i poświata – fokus nigdy nie jest przycinany. */
        fun pad(h: Dp): Dp = (h * ((zoom - 1f) / 2f) + halo).coerceAtLeast(halo + 4.dp)
        /** Zapas z boku rzędu dla kafelka o szerokości [w] (pierwszy kafelek karuzeli przy krawędzi listy). */
        fun side(w: Dp): Dp = maxOf(ROW_PAD, w * ((zoom - 1f) / 2f) + halo)
        /** Promień rogów z kształtu sekcji; [full] – kafelek może być kołem / kapsułą (karty z treścią – tylko mocniej zaokrąglone). */
        fun radius(base: Dp, full: Boolean = true): Dp = when (shape) {
            StartLayout.SHAPE_SQUARE -> 3.dp; StartLayout.SHAPE_SOFT -> base * 1.8f; StartLayout.SHAPE_CIRCLE -> if (full) 400.dp else base * 2f; else -> base
        }
    }

    private fun look(s: Section): Look {
        val st = s.style
        val zoom = when (st.focus) { StartLayout.FOCUS_FRAME -> 1f; StartLayout.FOCUS_ZOOM -> 1.1f; else -> if (isV2) 1.04f else 1.06f }
        // telefon w pionie: najwyżej 3 kolumny (kafelki muszą zostać czytelne i trafialne palcem)
        val phone = d.portrait && d.narrow
        val cols = st.columns.coerceIn(if (phone) 2 else StartLayout.COLUMNS_MIN, if (phone) 3 else StartLayout.COLUMNS_MAX)
        return Look(st.isDefault, st.scaleFactor, d.gap * st.gapFactor, st.alphaFactor, st.labels, zoom, st.focus == StartLayout.FOCUS_THEME,
            st.focus != StartLayout.FOCUS_FILL, st.focus == StartLayout.FOCUS_FILL, st.layout == StartLayout.LAYOUT_GRID && !StartLayout.layoutFixed(s.type), cols,
            if (st.ratio in StartLayout.ratiosFor(s.type)) st.ratio else StartLayout.RATIO_AUTO,
            if (StartLayout.coverFor(s.type)) st.cover else StartLayout.COVER_OFF, st.shape, if (isV2) 14.dp else 8.dp, st.max)
    }

    /** Krycie kafelka w spoczynku (pod kursorem zawsze pełne); ModulateAlpha – bez warstwy pośredniej, nic nie jest przycinane. */
    private fun Modifier.rest(lk: Look, focused: Boolean): Modifier = if (lk.alpha >= 1f) this
        else this.graphicsLayer { alpha = if (focused) 1f else lk.alpha; compositingStrategy = CompositingStrategy.ModulateAlpha }

    /** Styl fokusu „podświetlenie bez ramki”: wypełnienie akcentem zamiast obwódki. */
    @Composable
    private fun Modifier.focusFill(lk: Look, focused: Boolean, r: Dp): Modifier =
        if (lk.tint && focused) this.background(LocalModern.current.accent.copy(alpha = 0.34f), RoundedCornerShape(r)) else this

    private fun gridTop(lk: Look, under: Boolean): Dp = if (under) 8.dp else lk.gap.coerceAtLeast(10.dp)

    // ---------------- lista sekcji ----------------

    private fun columns(): Int {
        val min = if (d.portrait) 148f else if (d.compact) 132f else 148f
        return (((d.availW.value - 28f) + d.gap.value) / (min + d.gap.value)).toInt().coerceIn(2, 8)
    }

    private val favW: Dp get() = if (d.portrait) ((d.availW - d.gap) / 2).coerceIn(140.dp, 220.dp) else if (d.compact) 168.dp else 220.dp

    /** Jedna pozycja leniwej listy pulpitu: stały klucz i typ treści; [sec] – sekcja, do której należy (przewijanie do edytowanej). */
    private class Entry(val key: String, val type: String, val sec: String, val content: @Composable () -> Unit)

    /** Przewijana lista sekcji; [start] – lewy odstęp rzędów względem treści motywu (jak rzędy pozostałych zakładek). */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    fun Sections(start: Dp) {
        // synchronizacja na żywo: każda zmiana układu ([StartLayout.changes]) przebudowuje listę – także z otwartego panelu edycji
        val ver by StartLayout.changes.collectAsState()
        val lt = layoutTick + ver; val dt = dataTick; val epg = a.epgEpochNow
        val sections = remember(lt) { StartLayout.visible() }
        // treść sekcji wczytywana ponownie tylko, gdy zmieniło się źródło (zmiana wyglądu / kolejności nie pobiera danych od nowa)
        val sources = remember(lt) { sections.filter { it.type !in StartContent.LAUNCHER }.joinToString("\u0001") { it.id + "\u0002" + it.type + "\u0002" + it.arg + "\u0002" + it.items.joinToString("\u0003") + "\u0002" + it.names.hashCode() } }
        LaunchedEffect(sources, dt, epg) { content.refresh(sections) }
        val state = remember { dashColumnState() }
        val top = a.topTickNow
        LaunchedEffect(top) { if (top > 0) runCatching { state.animateScrollToItem(0) } }
        val list = apps
        val byId = remember(list) { list.associateBy { it.id } }
        val pinned = remember(lt, byId) { StartLayout.pinned().mapNotNull { byId[it] } }
        val f = filter
        val shown = remember(list, f) { if (f == StartApps.CAT_ALL) list else list.filter { it.category == f } }
        val autoCols = columns()
        // (7.42) stan systemu (RAM, dysk – odświeżany co 15 s) czytany tylko przez sekcje, które go pokazują: lista sekcji nie jest przebudowywana co odświeżenie
        val compact = d.compact

        val entries = ArrayList<Entry>()
        sections.forEach { s ->
            val lk = look(s)
            when (s.type) {
                StartLayout.FAV, StartLayout.APP_GROUP -> {
                    val own = lk.cut(if (s.type == StartLayout.FAV) pinned else s.items.mapNotNull { byId[it] })
                    if (!lk.grid) entries += Entry(s.id, "fav", s.id) { FavRow(s, own, start, lk) }
                    else {
                        entries += Entry(s.id, "head", s.id) { Header(s, start) }
                        // ostatnia komórka siatki – kafelek „Dodaj aplikację” (null)
                        (own + listOf<StartApps.App?>(null)).chunked(lk.cols).forEachIndexed { i, row ->
                            entries += Entry(s.id + "/g" + i, "appsRow", s.id) { AppsGridRow(s, row, lk.cols, start, lk) }
                        }
                    }
                }
                StartLayout.APPS -> {
                    // „Wszystkie aplikacje”: zawsze siatka; kolumny liczone z szerokości ekranu albo własne (układ „siatka” w Trybie Edycji)
                    val cols = if (s.style.layout == StartLayout.LAYOUT_GRID) lk.cols else autoCols
                    val shown = lk.cut(shown)
                    entries += Entry(s.id, "appsHead", s.id) { AppsHeader(s, start, shown.size) }
                    if (shown.isEmpty()) entries += Entry(s.id + "/empty", "note", s.id) {
                        BasicText(if (appsLoaded) "Brak aplikacji w tej kategorii" else "Wczytywanie aplikacji…",
                            Modifier.padding(start = start + ROW_PAD, top = 10.dp, bottom = 10.dp), style = ModernType.meta.copy(color = LocalModern.current.text2))
                    }
                    // (7.42) układ „pozioma karuzela”: jeden przewijany rząd zamiast siatki
                    if (s.style.layout == StartLayout.LAYOUT_CAROUSEL) { if (shown.isNotEmpty()) entries += Entry(s.id + "/car", "appsCar", s.id) { AppsCarousel(s, shown, start, lk) } }
                    else shown.chunked(cols).forEachIndexed { i, row -> entries += Entry(s.id + "/row" + i, "appsRow", s.id) { AppsGridRow(s, row, cols, start, lk) } }
                }
                StartLayout.WIDGETS -> {
                    // (Po 7.45) widżety: większe karty z treścią na żywo w stylu sekcji
                    if (!lk.grid) entries += Entry(s.id, "widgets", s.id) { WidgetsRow(s, start, lk) }
                    else {
                        entries += Entry(s.id, "head", s.id) { Header(s, start) }
                        lk.cut(StartLayout.itemsOf(s)).chunked(lk.cols).forEachIndexed { i, row -> entries += Entry(s.id + "/g" + i, "wRow", s.id) { WidgetsGridRow(s, row, lk, start) } }
                    }
                }
                StartLayout.SYSTEM, StartLayout.SHORTCUTS -> {
                    if (!lk.grid) entries += Entry(s.id, "system", s.id) { SystemRow(s, start, lk) }
                    else {
                        entries += Entry(s.id, "head", s.id) { Header(s, start) }
                        lk.cut(systemItems(status, s)).chunked(lk.cols).forEachIndexed { i, row -> entries += Entry(s.id + "/g" + i, "sysRow", s.id) { SysGridRow(s, row, lk, start) } }
                    }
                }
                else -> {
                    // sekcja treści ma miejsce od razu (szkielet do wczytania) – rząd doładowany wyżej nie przesuwa listy pod kursorem
                    val row = content.rows[s.id]
                    val block = row?.items?.singleOrNull()
                    // (Po 7.43) sekcja z zakładkami: nagłówek + pigułki źródeł jako osobna, stała pozycja listy (kursor zostaje przy zmianie treści)
                    if (StartLayout.tabsOf(s).isNotEmpty()) entries += Entry(s.id + "/tabs", "tabs", s.id) { TabsHead(s, start) }
                    if (row == null) entries += Entry(s.id, "skeleton", s.id) { Skeleton(s, start) }
                    else if (block is StartContent.TableItem) {
                        // tabela: nagłówek + wiersze jako osobne pozycje listy (jedna kolumna albo dwie na szerokim ekranie)
                        val two = !d.narrow && !d.portrait && block.rows.size > 10
                        entries += Entry(s.id, "tableHead", s.id) { TableHead(s, start, two) }
                        val half = (block.rows.size + 1) / 2
                        if (two) (0 until half).forEach { i ->
                            entries += Entry(s.id + "/t" + i, "tableRow", s.id) { TableLine(s, block, listOf(block.rows[i], block.rows.getOrNull(half + i)), start, i) }
                        } else block.rows.forEachIndexed { i, r -> entries += Entry(s.id + "/t" + i, "tableRow", s.id) { TableLine(s, block, listOf(r), start, i) } }
                    }
                    else if (block is StartContent.CalItem) {
                        val today = StartCalendar.dateOf(System.currentTimeMillis())
                        val days = StartCalendar.days(block.view, today)
                        val byDay = block.events.groupBy { StartCalendar.dayKey(StartCalendar.dateOf(it.start)) }
                        entries += Entry(s.id, "calHead", s.id) { CalHead(s, start, block, today) }
                        days.chunked(7).forEachIndexed { i, week ->
                            entries += Entry(s.id + "/c" + i, "calRow", s.id) { CalWeek(s, block, week, byDay, today, start, lk) }
                        }
                    }
                    else if (s.type == StartLayout.MACROS && s.style.btn != StartLayout.BTN_CARDS) {
                        // (Po 7.45) szybkie akcje jako przyciski (okrągłe, pigułki, kwadratowe, kolorowe, neonowe)
                        if (!lk.grid) entries += Entry(s.id, "buttons", s.id) { ButtonsRow(s, row, start, lk) }
                        else {
                            entries += Entry(s.id, "head", s.id) { Header(s, start) }
                            lk.cut(row.items.filterIsInstance<StartContent.TileItem>().map { it.tile }.distinctBy { it.key }).chunked(lk.cols).forEachIndexed { i, cells ->
                                entries += Entry(s.id + "/g" + i, "btnRow", s.id) { ButtonsGridRow(s, cells, i * lk.cols, lk, start) }
                            }
                        }
                    }
                    else if (!lk.grid) entries += Entry(s.id, "content", s.id) { ContentRow(s, row, start, lk) }
                    else {
                        entries += Entry(s.id, "head", s.id) { Header(s, start) }
                        lk.cut(row.items.distinctBy { it.key }).chunked(lk.cols).forEachIndexed { i, cells ->
                            entries += Entry(s.id + "/g" + i, "contentRow", s.id) { ContentGridRow(s, cells, lk, start) }
                        }
                    }
                }
            }
        }

        // (Tryb Edycji) sekcja wybrana w panelu – w pole widzenia (także po przesunięciu w górę / w dół)
        val target = editing
        LaunchedEffect(target, lt) {
            if (target != null) { val i = entries.indexOfFirst { it.sec == target }; if (i >= 0) runCatching { state.animateScrollToItem(i) } }
        }

        // nagłówek sekcji nad zaznaczonym rzędem w całości pod wygaszeniem górnej krawędzi (wartość nie większa niż miejsce nad pierwszym rzędem listy)
        val spec = remember(compact) { ShelfScroll(Ui.dp(if (compact) 34 else 44).toFloat(), Ui.dp(if (compact) 18 else 26).toFloat()) }
        CompositionLocalProvider(LocalBringIntoViewSpec provides spec) {
            // górna krawędź listy: treść wsuwa się pod pasek stanu łagodnie (wygaszenie 14 dp w warstwie; tryb szybki – zwykłe przycięcie)
            // (7.42) wygaszenie wymaga warstwy pośredniej na całą listę (dodatkowe przejście GPU co klatkę) – tylko ekrany dotykowe; TV / boksy: zwykłe przycięcie
            val lite = LocalModern.current.lowPerf || !touch
            val fade = remember(lite) {
                if (lite) Modifier else Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, endY = 14.dp.toPx()), size = androidx.compose.ui.geometry.Size(size.width, 14.dp.toPx()),
                            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                    }
            }
            LazyColumn(Modifier.fillMaxSize().then(fade), state = state, contentPadding = PaddingValues(top = 6.dp, bottom = 72.dp)) {
                items(entries.size, key = { entries[it].key }, contentType = { entries[it].type }) { entries[it].content() }
            }
        }
    }

    /**
     * Nagłówek sekcji (kropka + wersaliki jak w pozostałych zakładkach; własna nazwa z Trybu Edycji). Dotyk: „⋯” – menu sekcji,
     * przytrzymanie – Tryb Edycji na tej sekcji; sekcja edytowana w panelu ma plakietkę [EDIT_BADGE].
     */
    @Composable
    private fun Header(s: Section, start: Dp, extra: String = "", inTabs: Boolean = false) {
        val c = LocalModern.current
        // sekcja z zakładkami: nagłówek rysuje pozycja zakładek ([TabsHead]) – pozostałe miejsca go pomijają
        if (!inTabs && StartLayout.tabsOf(s).isNotEmpty()) { Spacer(Modifier.height(2.dp)); return }
        // (7.42) wygląd nagłówka z Trybu Edycji: rozmiar, kolor znacznika, ukrycie (edytowana sekcja zawsze pokazuje nagłówek)
        val hd = s.style.head; val dot = s.style.dot
        if (hd == StartLayout.HEAD_HIDDEN && editing != s.id && extra.isEmpty()) { Spacer(Modifier.height(if (d.compact) 4.dp else 8.dp)); return }
        val hs = (if (d.compact) 12f else 14f) * when (hd) { StartLayout.HEAD_BIG -> 1.4f; StartLayout.HEAD_SMALL -> 0.82f; else -> 1f }
        Row(Modifier.fillMaxWidth().padding(start = start + 2.dp, end = 20.dp, top = if (d.compact) 6.dp else 12.dp)
            .pointerInput(s.id) { detectTapGestures(onLongPress = { StartEditMode.open(a, s.id) }) }, verticalAlignment = Alignment.CenterVertically) {
            if (dot != StartLayout.DOT_NONE) Box(Modifier.size(if (hd == StartLayout.HEAD_BIG) 8.dp else 6.dp).clip(CircleShape).background(StartLayout.DOT_COLORS.getOrNull(dot)?.takeIf { it != 0L }?.let { Color(it) } ?: c.live))
            BasicText(I18n.ts(StartContent.titleOf(s)).uppercase(), Modifier.padding(start = if (dot != StartLayout.DOT_NONE) 8.dp else 0.dp),
                style = ModernType.row.copy(fontSize = hs.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (editing == s.id) BasicText(EDIT_BADGE, Modifier.padding(start = 10.dp).clip(RoundedCornerShape(4.dp))
                .background(if (isV2) ObsidianGlass.Tokens.Focus else c.accent).padding(horizontal = 6.dp, vertical = 2.dp),
                style = ModernType.small.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 0.4.sp, color = Color.White), maxLines = 1, softWrap = false)
            if (extra.isNotEmpty()) BasicText(extra, Modifier.padding(start = 10.dp), style = ModernType.small.copy(color = c.text2, fontSize = 12.sp), maxLines = 1)
            Spacer(Modifier.weight(1f))
            // pilot: menu sekcji przez MENU / przytrzymanie OK na kafelku – przycisk „⋯” tylko na ekranach dotykowych
            if (touch) Box(Modifier.size(28.dp).clip(CircleShape).semantics { contentDescription = SECTION_OPTIONS }
                .pointerInput(s.id) { detectTapGestures { menu(s) } }.padding(7.dp)) {
                Canvas(Modifier.fillMaxSize()) { X25Icons.draw(this, X25Icons.MORE, c.text2) }
            }
        }
    }

    // ---------------- aplikacje ----------------

    private fun appRatio(lk: Look): Float = when (lk.ratio) {
        StartLayout.RATIO_1_1 -> 1f; StartLayout.RATIO_2_3 -> 2f / 3f; StartLayout.RATIO_PILL -> PILL_RATIO; else -> 16f / 9f
    }

    /** Szerokość kafelka aplikacji w karuzeli: baner motywu × rozmiar; kwadrat i plakat – węższe (wysokość rzędu zbliżona do banera). */
    private fun appW(lk: Look): Dp {
        val w = favW * lk.scale
        return when (lk.ratio) { StartLayout.RATIO_1_1 -> w * 0.62f; StartLayout.RATIO_2_3 -> w * 0.5f; else -> w }
    }

    /** Karuzela aplikacji: „Ulubione aplikacje” ([list] = przypięte) albo własna grupa ([StartLayout.APP_GROUP]). */
    @Composable
    private fun FavRow(s: Section, list: List<StartApps.App>, start: Dp, lk: Look) {
        val w = appW(lk)
        val h = w / appRatio(lk)
        val under = lk.labels && !lk.pill
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start)
            SmoothScrolling {
                LazyRow(with(a) { Modifier.fillMaxWidth().rowEntry("r:${s.id}|") }.focusGroup(), state = rememberDashRowState(),
                    contentPadding = PaddingValues(start = start + lk.side(w), end = 48.dp, top = lk.pad(h), bottom = if (under) 4.dp else lk.pad(h) - 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                    itemsIndexed(list, key = { _, x -> x.id }, contentType = { _, _ -> "app" }) { i, app ->
                        AppTile(s, app, Modifier.width(w), first = i == 0, lk = lk)
                    }
                    item(key = ADD_KEY, contentType = "add") { AddTile(s, Modifier.width(w), first = list.isEmpty(), lk = lk) }
                    // (po 7.46) czysty boks: od razu widać, skąd doinstalować Netflixa, YouTube / SmartTube, Disney+…
                    if (s.type == StartLayout.FAV) item(key = STORE_KEY, contentType = "add") { AddTile(s, Modifier.width(w), first = false, lk = lk, store = true) }
                }
            }
        }
    }

    /** (7.42) „Wszystkie aplikacje” jako pozioma karuzela (nagłówek z filtrami osobno – [AppsHeader]). */
    @Composable
    private fun AppsCarousel(s: Section, list: List<StartApps.App>, start: Dp, lk: Look) {
        val w = appW(lk)
        val h = w / appRatio(lk)
        val under = lk.labels && !lk.pill
        SmoothScrolling {
            LazyRow(Modifier.fillMaxWidth().raiseOnFocus().focusGroup(), state = rememberDashRowState(),
                contentPadding = PaddingValues(start = start + lk.side(w), end = 48.dp, top = lk.pad(h), bottom = if (under) 4.dp else lk.pad(h) - 4.dp),
                horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                itemsIndexed(list, key = { _, x -> x.id }, contentType = { _, _ -> "app" }) { i, app -> AppTile(s, app, Modifier.width(w), first = i == 0, lk = lk) }
            }
        }
    }

    /**
     * Kafelek aplikacji: baner TV aplikacji albo – gdy go nie ma – kafelek motywu z ikoną i nazwą; proporcje z wyglądu sekcji
     * (16:9, kwadrat, plakat, pigułka). Pod kafelkiem nazwa widoczna przy fokusie (stała wysokość – bez przesuwania układu).
     */
    @Composable
    private fun AppTile(s: Section, app: StartApps.App, m: Modifier, first: Boolean, lk: Look) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(TILE_RADIUS)
        val ratio = appRatio(lk)
        val onLong: () -> Unit = {
            when (s.type) { StartLayout.FAV -> favMenu(s, app); StartLayout.APP_GROUP -> groupMenu(s, app); else -> appMenu(s, app) }
        }
        Column(m.zIndex(if (focused.value) 1f else 0f).rest(lk, focused.value)) {
            Box(with(a) {
                Modifier.fillMaxWidth().aspectRatio(ratio).semantics { contentDescription = app.label }
                    .item("r:${s.id}|${app.id}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { StartApps.launch(a, app) }, onLong = onLong)
            }.tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
                val banner = app.banner; val icon = app.icon
                val label = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 12.sp else 14.sp)
                when {
                    // „logo na całym kafelku”: ikona aplikacji (gdy jej nie ma – baner) dopasowana do krawędzi albo wypełniająca kafelek
                    // (także pigułka: samo logo na całej kapsule, bez podpisu – nazwę czyta czytnik ekranu)
                    lk.cover != StartLayout.COVER_OFF && (icon != null || banner != null) -> Image(bitmap = icon ?: banner!!, contentDescription = null,
                        modifier = Modifier.fillMaxSize().padding(if (lk.cover != StartLayout.COVER_FIT) 0.dp else if (lk.pill) 5.dp else 8.dp),
                        contentScale = if (lk.cover == StartLayout.COVER_CROP) ContentScale.Crop else ContentScale.Fit, filterQuality = FilterQuality.High)
                    lk.pill -> Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        if (banner != null) Image(bitmap = banner, contentDescription = null, modifier = Modifier.fillMaxHeight().aspectRatio(16f / 9f),
                            contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
                        else if (icon != null) Image(bitmap = icon, contentDescription = null, modifier = Modifier.padding(start = 10.dp).fillMaxHeight(0.62f).aspectRatio(1f),
                            contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium)
                        else Canvas(Modifier.padding(start = 10.dp).fillMaxHeight(0.5f).aspectRatio(1f)) { StartSystem.draw(this, StartSystem.IC_APP, Color.White) }
                        BasicText(app.label, Modifier.padding(horizontal = 10.dp), style = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    banner != null -> Image(bitmap = banner, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                        filterQuality = FilterQuality.Medium)
                    ratio < 1.2f -> Column(Modifier.fillMaxSize().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        if (icon != null) Image(bitmap = icon, contentDescription = null, modifier = Modifier.fillMaxWidth(0.5f).aspectRatio(1f),
                            contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium)
                        else Canvas(Modifier.fillMaxWidth(0.4f).aspectRatio(1f)) { StartSystem.draw(this, StartSystem.IC_APP, Color.White) }
                        BasicText(app.label, Modifier.padding(top = 8.dp), style = label.copy(textAlign = TextAlign.Center), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    else -> Row(Modifier.fillMaxSize().padding(horizontal = if (d.compact) 10.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (icon != null) Image(bitmap = icon, contentDescription = null, modifier = Modifier.fillMaxHeight(0.52f).aspectRatio(1f),
                            contentScale = ContentScale.Fit, filterQuality = FilterQuality.Medium)
                        else Canvas(Modifier.fillMaxHeight(0.4f).aspectRatio(1f)) { StartSystem.draw(this, StartSystem.IC_APP, Color.White) }
                        BasicText(app.label, Modifier.padding(start = 10.dp), style = label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (lk.labels && !lk.pill) BasicText(if ((app.banner != null && !StartApps.isModule(app)) || lk.cover != StartLayout.COVER_OFF) app.label else " ", Modifier.padding(top = 6.dp, start = 2.dp).graphicsLayer { alpha = if (focused.value) 1f else 0f },
                style = ModernType.small.copy(color = c.text, fontSize = if (d.compact) 10.sp else 12.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun AddTile(s: Section, m: Modifier, first: Boolean, lk: Look, store: Boolean = false) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(TILE_RADIUS)
        val ratio = appRatio(lk)
        val narrowTile = ratio < 1.2f
        Column(m.zIndex(if (focused.value) 1f else 0f)) {
            Row(with(a) {
                Modifier.fillMaxWidth().aspectRatio(ratio).semantics { contentDescription = if (store) STORE_LABEL else ADD_APP }
                    .item("r:${s.id}|" + (if (store) STORE_KEY else ADD_KEY), r, lk.zoom, focused, frame = lk.frame, toRail = first,
                        onClick = { if (store) openAppStore() else if (s.type == StartLayout.APP_GROUP) pickGroupApps(s) else addApps() })
            }.then(if (isV2) Modifier.glassSurface(r, opacity = LocalObsidianGlass.current.opacity) else Modifier.clip(RoundedCornerShape(r)).background(Color.White.copy(alpha = 0.06f)))
                .focusFill(lk, focused.value, r)
                .padding(horizontal = if (narrowTile) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Box(Modifier.size(if (d.compact || lk.pill) 26.dp else 32.dp).clip(CircleShape).background(c.accent).padding(8.dp)) {
                    Canvas(Modifier.fillMaxSize()) { if (store) X25Icons.draw(this, X25Icons.APPSTORE, Color.White) else StartSystem.draw(this, StartSystem.IC_PLUS, Color.White) }
                }
                // wąski kafelek (kwadrat / plakat): sam znak „+” – opis czyta czytnik ekranu
                if (!narrowTile) BasicText(if (store) STORE_LABEL else ADD_APP, Modifier.padding(start = 10.dp), style = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 12.sp else 14.sp),
                    maxLines = if (lk.pill) 1 else 2, overflow = TextOverflow.Ellipsis)
            }
            if (lk.labels && !lk.pill) BasicText(" ", Modifier.padding(top = 6.dp), style = ModernType.small.copy(fontSize = if (d.compact) 10.sp else 12.sp), maxLines = 1)
        }
    }

    /** (Po 7.43) Nagłówek sekcji z zakładkami: pigułki źródeł (kolejność z Trybu Edycji); OK / dotknięcie – treść sekcji z tej zakładki. */
    @Composable
    private fun TabsHead(s: Section, start: Dp) {
        val tabs = StartLayout.tabsOf(s)
        a.rememberRow("r:${s.id}|tb", "r:${s.id}|tb:${tabs.indexOf(s.arg).coerceAtLeast(0)}")
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start, inTabs = true)
            Row(Modifier.padding(start = (start + ROW_PAD - halo).coerceAtLeast(0.dp)).horizontalScroll(rememberScrollState()).padding(horizontal = halo, vertical = 8.dp)
                .then(with(a) { Modifier.rowEntry("r:${s.id}|tb") }).focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                tabs.forEachIndexed { i, arg -> key(arg) { TabPill(s, i, arg) } }
            }
        }
    }

    @Composable
    private fun TabPill(s: Section, index: Int, arg: String) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val active = s.arg == arg
        val h = if (d.compact) 30.dp else 34.dp
        Box(with(a) {
            Modifier.height(h).zIndex(if (focused.value) 1f else 0f)
                .item("r:${s.id}|tb:$index", h / 2, 1.03f, focused, frame = false, toRail = index == 0, onClick = { a.rememberRow("r:${s.id}|tb", "r:${s.id}|tb:$index"); StartLayout.selectSectionTab(s.id, arg) })
        }
            .then(if (isV2) Modifier.v2PillTab(focused.value, active, h / 2, c.lowPerf)
                else Modifier.clip(RoundedCornerShape(h / 2)).background(when { focused.value -> c.accent; active -> Color.White.copy(alpha = 0.2f); else -> Color.White.copy(alpha = 0.07f) }))
            .padding(horizontal = if (d.compact) 12.dp else 16.dp), contentAlignment = Alignment.Center) {
            BasicText(I18n.ts(StartContent.tabLabel(s, arg)), style = ModernType.button.copy(fontSize = if (d.compact) 12.sp else 13.sp, letterSpacing = 0.sp,
                color = if (focused.value || active) Color.White else c.text.copy(alpha = 0.82f)), maxLines = 1, softWrap = false)
        }
    }

    @Composable
    private fun AppsHeader(s: Section, start: Dp, count: Int) {
        a.rememberRow("r:${s.id}|f", "r:${s.id}|f:$filter")      // ▲ ▼ w rząd filtrów – zawsze aktywny filtr
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start, if (appsLoaded) count.toString() else "")
            Row(Modifier.padding(start = (start + ROW_PAD - halo).coerceAtLeast(0.dp)).horizontalScroll(rememberScrollState()).padding(horizontal = halo, vertical = 10.dp)
                .then(with(a) { Modifier.rowEntry("r:${s.id}|f") }).focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StartApps.FILTERS.forEachIndexed { i, label -> key(i) { FilterPill(s.id, i, label) } }
            }
        }
    }

    @Composable
    private fun FilterPill(sec: String, index: Int, label: String) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val active = filter == index
        val h = if (d.compact) 30.dp else 34.dp
        Box(with(a) {
            Modifier.height(h).zIndex(if (focused.value) 1f else 0f)
                .item("r:$sec|f:$index", h / 2, 1.03f, focused, frame = false, toRail = index == 0, onClick = { filter = index; Prefs.startAppFilter = index; a.rememberRow("r:$sec|f", "r:$sec|f:$index") })
        }
            .then(if (isV2) Modifier.v2PillTab(focused.value, active, h / 2, c.lowPerf)
                else Modifier.clip(RoundedCornerShape(h / 2)).background(when { focused.value -> c.accent; active -> Color.White.copy(alpha = 0.2f); else -> Color.White.copy(alpha = 0.07f) }))
            .padding(horizontal = if (d.compact) 12.dp else 16.dp), contentAlignment = Alignment.Center) {
            BasicText(label, style = ModernType.button.copy(fontSize = if (d.compact) 12.sp else 13.sp, letterSpacing = 0.sp,
                color = if (focused.value || active) Color.White else c.text.copy(alpha = 0.82f)), maxLines = 1, softWrap = false)
        }
    }

    /** Wiersz siatki aplikacji ([cols] równych komórek); null w [row] – kafelek „Dodaj aplikację” (siatka ulubionych / grupy). */
    @Composable
    private fun AppsGridRow(s: Section, row: List<StartApps.App?>, cols: Int, start: Dp, lk: Look) {
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = gridTop(lk, lk.labels && !lk.pill)),
            horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
            row.forEachIndexed { i, app ->
                if (app != null) key(app.id) { AppTile(s, app, Modifier.weight(1f), first = i == 0, lk = lk) }
                else key(ADD_KEY) { AddTile(s, Modifier.weight(1f), first = i == 0, lk = lk) }
            }
            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    // ---------------- pamięć, ustawienia i widżety systemu ----------------

    internal class SysItem(val key: String, val icon: String, val title: String, val sub: String, val fraction: Float = -1f, val run: () -> Unit)

    /** Skrót systemu [key] jako kafelek sekcji mieszanej (null – niedostępny, np. brak nośnika USB). */
    /** (po 7.46) Szybki instalator aplikacji. */
    fun openAppStore() = a.startActivity(pl.iptv.tv.appinstaller.ui.QuickAppStoreActivity.intent(a))

    internal fun sysShortcut(key: String): SysItem? = systemItems(status, Section("mix", StartLayout.SHORTCUTS, items = listOf(key))).firstOrNull()

    /** Kafelki sekcji systemowej [s] w kolejności użytkownika ([StartLayout.itemsOf]); „usb” rozwija się w podłączone nośniki. */
    private fun systemItems(st: StartSystem.Status, s: Section): List<SysItem> {
        fun used(free: Long, total: Long) = if (total > 0) (1f - free.toFloat() / total).coerceIn(0f, 1f) else -1f
        fun make(key: String): List<SysItem> = when (key) {
            StartLayout.SYS_DISK -> listOf(SysItem("disk", SystemShortcuts.STORAGE, "Pamięć urządzenia",
                if (st.diskTotal > 0) "Wolne ${StartSystem.gb(st.diskFree)} z ${StartSystem.gb(st.diskTotal)}" else "Pamięć wewnętrzna", used(st.diskFree, st.diskTotal)) {
                StartSystem.openSettings(a, Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_MEMORY_CARD_SETTINGS) })
            StartLayout.SYS_USB -> st.volumes.map { v ->
                SysItem("usb:" + v.id, StartSystem.IC_USB, v.label, if (v.totalBytes > 0) "Wolne ${StartSystem.gb(v.freeBytes)} z ${StartSystem.gb(v.totalBytes)}" else "Otwórz pliki",
                    used(v.freeBytes, v.totalBytes)) { StartSystem.openVolume(a, v) }
            }
            StartLayout.SYS_ANDROID -> listOf(SysItem("android", StartSystem.IC_ANDROID, "Ustawienia Androida", "Sieć, konta, system") { StartSystem.openSettings(a) })
            StartLayout.SYS_DISPLAY -> listOf(SysItem("display", SystemShortcuts.DISPLAY, "Obraz i rozdzielczość", "Ekran, HDR, tryb obrazu") {
                StartSystem.openSettings(a, Settings.ACTION_DISPLAY_SETTINGS) })
            StartLayout.SYS_SOUND -> listOf(SysItem("sound", SystemShortcuts.SOUND, "Dźwięk", "Głośność, wyjście audio") { StartSystem.openSettings(a, Settings.ACTION_SOUND_SETTINGS, SettingsLauncher.ACTION_VOLUME_PANEL) })
            StartLayout.SYS_APPS -> listOf(SysItem("apps", X25Action.APPS, "Aplikacje i uprawnienia", "Zarządzanie aplikacjami") {
                StartSystem.openSettings(a, Settings.ACTION_APPLICATION_SETTINGS, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS) })
            StartLayout.SYS_ACCESS -> listOf(SysItem("access", SystemShortcuts.ACCESS, "Ułatwienia dostępu", "Usługi i napisy systemu") {
                StartSystem.openSettings(a, Settings.ACTION_ACCESSIBILITY_SETTINGS) })
            StartLayout.SYS_DIPTV -> listOf(SysItem("diptv", X25Action.SETTINGS, "Ustawienia D-iptv Player", "Listy, wygląd, odtwarzanie") {
                X25Actions.run(a, X25Action(X25Action.SETTINGS)) })
            StartLayout.SYS_NET -> {
                val (icon, text) = when (st.net) {
                    StartSystem.NET_WIFI -> X25Icons.WIFI to st.netName.ifBlank { "Wi-Fi" }
                    StartSystem.NET_ETH -> X25Icons.ETHERNET to if (st.netName.isBlank()) "Ethernet" else "Ethernet · ${st.netName}"
                    StartSystem.NET_MOBILE -> StartSystem.IC_MOBILE to "Sieć komórkowa"
                    else -> X25Icons.OFFLINE to "Brak sieci"
                }
                listOf(SysItem("net", icon, "Sieć", text) { StartSystem.openSettings(a, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS) })
            }
            StartLayout.SYS_BT -> listOf(SysItem("bt", SystemShortcuts.BLUETOOTH, "Bluetooth", when {
                !st.btKnown -> "Urządzenia i parowanie"
                !st.btOn -> "Bluetooth wył."
                st.btDevices > 0 -> "Połączone urządzenia: ${st.btDevices}"
                else -> "Bluetooth wł."
            }) { StartSystem.openSettings(a, Settings.ACTION_BLUETOOTH_SETTINGS, "com.google.android.intent.action.CONNECT_INPUT") })
            StartLayout.SYS_RAM -> listOf(SysItem("ram", StartSystem.IC_RAM, "Pamięć RAM",
                if (boosting) "Zwalnianie…" else if (st.ramTotal > 0) "Wolne ${StartSystem.gb(st.ramFree)} z ${StartSystem.gb(st.ramTotal)} · OK – zwolnij" else "OK – zwolnij pamięć",
                used(st.ramFree, st.ramTotal)) { boost() })
            StartLayout.SYS_GALLERY -> listOf(SysItem("gallery", X25Icons.GALLERY, "Galeria z telefonu (Cast)", "Zdjęcia i filmy z telefonów – kod QR") {
                a.startActivity(pl.iptv.tv.gallerycast.ui.GalleryCastActivity.intent(a)) })
            StartLayout.SYS_APPSTORE -> listOf(SysItem("appstore", X25Icons.APPSTORE, "Pobierz aplikacje", "Netflix, YouTube, Disney+ i inne – jednym kliknięciem") { openAppStore() })
            StartLayout.SYS_UPDATE -> listOf(SysItem("update", StartSystem.IC_UPDATE, "D-iptv Player " + BuildConfig.VERSION_NAME, "OK – sprawdź aktualizacje") { checkUpdate() })
            StartLayout.SYS_WEATHER -> listOf(SysItem("weather", StartSystem.IC_WEATHER, weather.ifBlank { "Pogoda" },
                runCatching { Prefs.weatherCity }.getOrDefault("").ifBlank { "Ustaw miejscowość w Ustawieniach" }) { openSettingsTab(StartContent.SCORES_TAB) })
            StartLayout.SYS_CLOCK -> listOf(SysItem("clock", SystemShortcuts.DATE, a.clockNow.ifBlank { "Zegar" }, date.ifBlank { "Data i czas" }) {
                StartSystem.openSettings(a, Settings.ACTION_DATE_SETTINGS) })
            // dowolna karta Ustawień aplikacji jako kafelek
            else -> key.takeIf { it.startsWith(StartLayout.SYS_SET) }?.removePrefix(StartLayout.SYS_SET)?.toIntOrNull()?.takeIf { it in SettingsActivity.TAB_NAMES.indices }?.let { n ->
                listOf(SysItem(key, if (n == StartContent.SCORES_TAB) StartSystem.IC_BALL else X25Action.SETTINGS, SettingsActivity.TAB_NAMES[n], "Ustawienia D-iptv Player") { openSettingsTab(n) })
            } ?: emptyList()
        }
        return StartLayout.itemsOf(s).flatMap { make(it) }.distinctBy { it.key }
    }

    /** Rozmiar kafelka systemowego w karuzeli (szer., wys.): standardowa karta, kwadrat albo pigułka – skrót w jednym wierszu. */
    private fun sysSize(lk: Look): Pair<Dp, Dp> {
        val w = (if (d.portrait) ((d.availW - d.gap) / 2).coerceIn(140.dp, 190.dp) else if (d.compact) 156.dp else 190.dp) * lk.scale
        val h = (if (d.compact) 84.dp else 100.dp) * lk.scale.coerceAtLeast(1f)
        return when (lk.ratio) {
            StartLayout.RATIO_1_1 -> (h * 1.16f) to (h * 1.16f)
            StartLayout.RATIO_PILL -> w to (if (d.compact) 44.dp else 52.dp)
            else -> w to h
        }
    }

    @Composable
    private fun SystemRow(s: Section, start: Dp, lk: Look) {
        val items = lk.cut(systemItems(status, s))
        val (w, h) = sysSize(lk)
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start)
            SmoothScrolling {
                LazyRow(with(a) { Modifier.fillMaxWidth().rowEntry("r:${s.id}|") }.focusGroup(), state = rememberDashRowState(),
                    contentPadding = PaddingValues(start = start + lk.side(w), end = 48.dp, top = lk.pad(h), bottom = lk.pad(h) - 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                    itemsIndexed(items, key = { _, x -> x.key }, contentType = { _, _ -> "sys" }) { i, x -> SysTile(s, x, first = i == 0, lk = lk, m = Modifier.size(w, h)) }
                }
            }
        }
    }

    @Composable
    private fun SysGridRow(s: Section, row: List<SysItem>, lk: Look, start: Dp) {
        val (_, h) = sysSize(lk)
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = gridTop(lk, false)),
            horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
            row.forEachIndexed { i, x ->
                key(x.key) { SysTile(s, x, first = i == 0, lk = lk, m = if (lk.ratio == StartLayout.RATIO_1_1) Modifier.weight(1f).aspectRatio(1f) else Modifier.weight(1f).height(h)) }
            }
            repeat(lk.cols - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    @Composable
    private fun SysIcon(icon: String, size: Dp) {
        Box(Modifier.size(size).clip(RoundedCornerShape(8.dp)).background(LocalModern.current.accent).padding(size * 0.2f)) {
            Canvas(Modifier.fillMaxSize()) { StartSystem.draw(this, icon, Color.White) }
        }
    }

    @Composable
    private fun SysTile(s: Section, x: SysItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(TILE_RADIUS, full = lk.cover != StartLayout.COVER_OFF || lk.pill)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = x.title }
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = x.run, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            val title = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 12.sp else 13.sp)
            val subStyle = ModernType.small.copy(color = if (focused.value) Color.White.copy(alpha = 0.9f) else c.text2)
            val iconSize = if (d.compact) 26.dp else 30.dp
            when {
                // „logo na całym kafelku”: sama ikona skrótu na całej powierzchni (nazwę czyta czytnik ekranu)
                lk.cover != StartLayout.COVER_OFF -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxHeight(if (lk.cover == StartLayout.COVER_CROP) (if (lk.pill) 0.86f else 0.78f) else if (lk.pill) 0.66f else 0.56f).aspectRatio(1f)) { StartSystem.draw(this, x.icon, Color.White) }
                }
                lk.pill -> Row(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SysIcon(x.icon, iconSize - 2.dp)
                    BasicText(x.title, Modifier.padding(start = 9.dp).weight(1f), style = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                lk.ratio == StartLayout.RATIO_1_1 -> Column(Modifier.fillMaxSize().padding(10.dp)) {
                    SysIcon(x.icon, iconSize)
                    Spacer(Modifier.weight(1f))
                    BasicText(x.title, style = title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (lk.labels) BasicText(x.sub, style = subStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (x.fraction >= 0f) UsageBar(x.fraction)
                }
                else -> Column(Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = if (d.compact) 9.dp else 12.dp, bottom = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SysIcon(x.icon, iconSize)
                        BasicText(x.title, Modifier.padding(start = 9.dp), style = title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.weight(1f))
                    if (lk.labels) BasicText(x.sub, style = subStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (x.fraction >= 0f) UsageBar(x.fraction)
                }
            }
        }
    }

    /** Pasek zajętości (pamięć, nośnik, RAM); powyżej 90 % – kolor ostrzegawczy. */
    @Composable
    private fun UsageBar(fraction: Float) {
        val c = LocalModern.current
        Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(if (fraction > 0.9f) c.live else c.accent))
        }
    }

    // ---------------- (Po 7.45) widżety i przyciski szybkich akcji ----------------

    /** Zegar widżetów: sekunda (stan tylko w widżetach, które go czytają – reszta pulpitu nie jest przebudowywana). */
    @Composable
    private fun nowTicker(stepMs: Long = 1_000L): Long {
        // (Po 7.45) tylko gdy pulpit jest na ekranie (pod Live TV / odtwarzaczem zegar nie budzi wątku co sekundę)
        @Suppress("DEPRECATION") val life = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
        val t = androidx.compose.runtime.produceState(System.currentTimeMillis(), stepMs, life) {
            life.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (true) { value = System.currentTimeMillis(); delay(stepMs - System.currentTimeMillis() % stepMs + 5) }
            }
        }
        return t.value
    }

    /** Kolory treści widżetu w stylu [look] (jasna kartka – ciemny tekst). */
    private class WInk(val text: Color, val sub: Color, val accent: Color)

    @Composable
    private fun wInk(look: Int, focused: Boolean): WInk {
        val c = LocalModern.current
        return when (look) {
            StartLayout.WL_PAPER -> WInk(Color(0xFF0F172A), Color(0xFF475569), if (focused) Color(0xFF1D4ED8) else Color(0xFF2563EB))
            StartLayout.WL_ACCENT, StartLayout.WL_GRADIENT -> WInk(Color.White, Color.White.copy(alpha = 0.78f), Color.White)
            StartLayout.WL_NEON -> WInk(Color.White, c.text2, if (isV2) Color(0xFF38BDF8) else c.accent)
            else -> WInk(c.text, c.text2, if (isV2) Color(0xFF38BDF8) else c.accent)
        }
    }

    /** Tło widżetu w stylu [look]: szkło, sam tekst, neon (ramka z poświatą), gradient, kolor akcentu, obrys, jasna kartka. */
    @Composable
    private fun Modifier.widgetSurface(look: Int, r: Dp, focused: Boolean): Modifier {
        val c = LocalModern.current
        val accent = if (isV2) Color(0xFF38BDF8) else c.accent
        val shape = RoundedCornerShape(r)
        return when (look) {
            StartLayout.WL_MINIMAL -> if (focused) this.background(Color.White.copy(alpha = 0.08f), shape) else this
            // (Po 7.45) obiekty rysowania liczone raz na rozmiar (drawWithCache) – w klatce bez alokacji; tryb szybki – bez poświaty
            StartLayout.WL_NEON -> this.drawWithCache {
                val cr = androidx.compose.ui.geometry.CornerRadius(r.toPx())
                val glow = if (c.lowPerf) emptyList() else (3 downTo 1).map { i ->
                    val g = (i * 3).dp.toPx()
                    Triple(i, androidx.compose.ui.geometry.Offset(-g / 2, -g / 2), Triple(androidx.compose.ui.geometry.Size(size.width + g, size.height + g),
                        androidx.compose.ui.geometry.CornerRadius(r.toPx() + g / 2), androidx.compose.ui.graphics.drawscope.Stroke(g)))
                }
                val edge = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx())
                val fill = Color(0xF0070B14); val ring = accent.copy(alpha = if (focused) 1f else 0.75f)
                onDrawWithContent {
                    for ((i, o, rest) in glow) drawRoundRect(accent.copy(alpha = (if (focused) 0.16f else 0.09f) / i), topLeft = o, size = rest.first, cornerRadius = rest.second, style = rest.third)
                    drawRoundRect(fill, cornerRadius = cr)
                    drawContent()
                    drawRoundRect(ring, cornerRadius = cr, style = edge)
                }
            }
            StartLayout.WL_GRADIENT -> {
                val b = remember(accent) { Brush.linearGradient(listOf(accent, Color(0xFF6D28D9), Color(0xFFDB2777))) }
                this.background(b, shape)
            }
            StartLayout.WL_ACCENT -> this.background(if (focused) lerp(accent, Color.White, 0.12f) else accent, shape)
            StartLayout.WL_OUTLINE -> this.border(1.5.dp, Color.White.copy(alpha = if (focused) 0.7f else 0.3f), shape)
                .then(if (focused) Modifier.background(Color.White.copy(alpha = 0.06f), shape) else Modifier)
            StartLayout.WL_PAPER -> this.background(if (focused) Color.White else Color(0xFFF1F5F9), shape)
            else -> this.tileSurface(r, focused)
        }
    }

    /**
     * Wymiary widżetu [key] (szer., wys.) – zegar analogowy i kartka z datą domyślnie kwadratowe. (po 7.46) Własny rozmiar i proporcje
     * widżetu ([StartLayout.ItemLook]) – różne widżety w tej samej sekcji mogą mieć różną wielkość i kształt.
     */
    private fun widgetSize(s: Section, key: String, lk: Look): Pair<Dp, Dp> {
        val il = s.looks[key]
        val up = lk.scale.coerceAtLeast(0.7f) * (il?.size?.takeIf { it >= 0 }?.let { StartLayout.ITEM_SIZES[it].second } ?: 1f)
        val h = (if (d.compact) 148.dp else 172.dp) * up
        val maxW = if (d.portrait) d.availW - 40.dp else d.availW * 0.9f
        il?.ratio?.takeIf { it >= 0 }?.let { return (h * StartLayout.ITEM_RATIOS[it].second).coerceAtMost(maxW) to h }
        val w = (if (d.portrait) (d.availW - 40.dp).coerceAtMost(360.dp) else if (d.compact) 290.dp else 340.dp) * up
        return if (key == StartLayout.W_ACLOCK || key == StartLayout.W_DATE) h to h else w.coerceAtMost(maxW) to h
    }

    @Composable
    private fun WidgetsRow(s: Section, start: Dp, lk: Look) {
        val keys = lk.cut(StartLayout.itemsOf(s))
        val maxH = keys.maxOfOrNull { widgetSize(s, it, lk).second } ?: 0.dp
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start)
            SmoothScrolling {
                LazyRow(with(a) { Modifier.fillMaxWidth().rowEntry("r:${s.id}|") }.focusGroup(), state = rememberDashRowState(),
                    contentPadding = PaddingValues(start = start + lk.side(widgetSize(s, keys.firstOrNull() ?: "", lk).first), end = 48.dp, top = lk.pad(maxH), bottom = lk.pad(maxH) - 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                    itemsIndexed(keys, key = { _, k -> k }, contentType = { _, k -> "w:$k" }) { i, k ->
                        val (w, h) = widgetSize(s, k, lk)
                        Widget(s, k, first = i == 0, lk = lk, m = Modifier.size(w, h))
                    }
                }
            }
        }
    }

    @Composable
    private fun WidgetsGridRow(s: Section, row: List<String>, lk: Look, start: Dp) {
        val h = row.maxOf { widgetSize(s, it, lk).second }
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = gridTop(lk, false)),
            horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
            // (po 7.46) szerokość w wierszu siatki wg proporcji widżetu (szeroki zajmuje więcej, kwadratowy mniej)
            row.forEachIndexed { i, k -> key(k) { val (w, hh) = widgetSize(s, k, lk); Widget(s, k, first = i == 0, lk = lk, m = Modifier.weight((w / hh).coerceIn(0.5f, 4f)).height(hh)) } }
            repeat(lk.cols - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    /** Akcja widżetu (OK / dotknięcie). */
    private fun widgetRun(key: String): () -> Unit = when (key) {
        StartLayout.W_CLOCK, StartLayout.W_ACLOCK -> { { StartSystem.openSettings(a, Settings.ACTION_DATE_SETTINGS) } }
        StartLayout.W_DATE, StartLayout.W_NEXT -> { {
            val next = nextEvent()
            if (key == StartLayout.W_NEXT && next != null) StartCalendarUi.event(a, next) else StartCalendarUi.day(a, java.time.LocalDate.now())
        } }
        StartLayout.W_WEATHER -> { { openSettingsTab(StartContent.SCORES_TAB) } }
        StartLayout.W_MUSIC -> { {
            if (YtEngine.video != null) a.startActivity(Intent(a, YtPlayerActivity::class.java).putExtra(YtPlayerActivity.EXTRA_RESUME_CURRENT, true))
            else { Prefs.ytMusicView = true; X25Actions.run(a, X25Action(X25Action.STUBE_ROW, STubeScreen.ROW_MUSIC)) }
        } }
        StartLayout.W_TV -> { {
            pl.iptv.tv.data.Repository.byKey(Prefs.lastChannel)?.let { X25Actions.playChannel(a, it) } ?: X25Actions.run(a, X25Action(X25Action.LIVE))
        } }
        StartLayout.W_DEVICE -> { { boost() } }
        StartLayout.W_NET -> { { StartSystem.openSettings(a, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS) } }
        else -> { {} }
    }

    /** Najbliższe zapisane wydarzenie kalendarza (od teraz). */
    private fun nextEvent(): StartCalendar.Event? {
        val now = System.currentTimeMillis()
        return runCatching { StartCalendar.saved() }.getOrDefault(emptyList()).filter { it.end > now }.minByOrNull { it.start }
    }

    @Composable
    private fun Widget(s: Section, key: String, first: Boolean, lk: Look, m: Modifier) {
        val il = s.looks[key]
        val look = il?.look?.takeIf { it >= 0 } ?: s.style.widget
        val focused = remember { mutableStateOf(false) }
        val base = if (look == StartLayout.WL_MINIMAL) 10.dp else 18.dp
        val r = when (il?.shape?.takeIf { it >= 0 } ?: lk.shape) {
            StartLayout.SHAPE_SQUARE -> 3.dp; StartLayout.SHAPE_SOFT -> base * 1.8f
            StartLayout.SHAPE_CIRCLE -> 400.dp; else -> base
        }
        val ink = wInk(look, focused.value)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = StartLayout.widgetLabel(key) }
                .item("r:${s.id}|w:$key", r, lk.zoom, focused, frame = lk.frame && look != StartLayout.WL_NEON, toRail = first, onClick = widgetRun(key), onLong = { menu(s) })
        }.rest(lk, focused.value).widgetSurface(look, r, focused.value).clip(RoundedCornerShape(r)).padding(if (r >= 100.dp) (if (d.compact) 20.dp else 26.dp) else if (d.compact) 12.dp else 16.dp)) {
            when (key) {
                StartLayout.W_CLOCK -> WClock(ink, lk)
                StartLayout.W_ACLOCK -> WAnalog(ink)
                StartLayout.W_DATE -> WDate(ink, look)
                StartLayout.W_WEATHER -> WWeather(ink, lk)
                StartLayout.W_MUSIC -> WMusic(ink, lk)
                StartLayout.W_TV -> WTv(ink, lk)
                StartLayout.W_DEVICE -> WDevice(ink, lk)
                StartLayout.W_NET -> WNet(ink, lk)
                StartLayout.W_NEXT -> WNext(ink, lk)
            }
        }
    }

    private fun big(lk: Look, base: Int) = (base * lk.scale.coerceIn(0.7f, 1.6f)).sp

    @Composable
    private fun WClock(ink: WInk, lk: Look) {
        // tryb szybki: odświeżanie co minutę, bez sekund
        val lite = LocalModern.current.lowPerf
        val now = nowTicker(if (lite) 60_000L else 1_000L)
        val z = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.Bottom) {
                BasicText("%02d:%02d".format(z.hour, z.minute), style = ModernType.hero.copy(color = ink.text, fontSize = big(lk, 54), fontWeight = FontWeight.Bold, letterSpacing = 0.sp))
                if (!lite) BasicText(":%02d".format(z.second), Modifier.padding(start = 4.dp, bottom = 8.dp), style = ModernType.meta.copy(color = ink.accent, fontSize = big(lk, 18), fontWeight = FontWeight.SemiBold))
            }
            BasicText(StartCalendarUi.dateTitle(z.toLocalDate()), style = ModernType.meta.copy(color = ink.sub, fontSize = big(lk, 15)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (weather.isNotBlank()) BasicText(weather, Modifier.padding(top = 4.dp), style = ModernType.small.copy(color = ink.sub), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun WAnalog(ink: WInk) {
        val lite = LocalModern.current.lowPerf
        val now = nowTicker(if (lite) 60_000L else 1_000L)
        val z = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
        Canvas(Modifier.fillMaxSize()) {
            val rad = size.minDimension / 2f; val cx = size.width / 2f; val cy = size.height / 2f
            val o = androidx.compose.ui.geometry.Offset(cx, cy)
            drawCircle(ink.text.copy(alpha = 0.10f), rad, o)
            for (i in 0 until 60) {
                val a = Math.toRadians(i * 6.0); val major = i % 5 == 0
                val r1 = rad * (if (major) 0.80f else 0.88f); val r2 = rad * 0.94f
                drawLine(ink.text.copy(alpha = if (major) 0.9f else 0.35f), androidx.compose.ui.geometry.Offset(cx + (r1 * Math.sin(a)).toFloat(), cy - (r1 * Math.cos(a)).toFloat()),
                    androidx.compose.ui.geometry.Offset(cx + (r2 * Math.sin(a)).toFloat(), cy - (r2 * Math.cos(a)).toFloat()), if (major) rad * 0.035f else rad * 0.015f, androidx.compose.ui.graphics.StrokeCap.Round)
            }
            fun hand(deg: Double, len: Float, w: Float, col: Color) {
                val a = Math.toRadians(deg)
                drawLine(col, androidx.compose.ui.geometry.Offset(cx - (len * 0.15f * Math.sin(a)).toFloat(), cy + (len * 0.15f * Math.cos(a)).toFloat()),
                    androidx.compose.ui.geometry.Offset(cx + (len * Math.sin(a)).toFloat(), cy - (len * Math.cos(a)).toFloat()), w, androidx.compose.ui.graphics.StrokeCap.Round)
            }
            hand((z.hour % 12 + z.minute / 60.0) * 30.0, rad * 0.5f, rad * 0.07f, ink.text)
            hand((z.minute + z.second / 60.0) * 6.0, rad * 0.72f, rad * 0.045f, ink.text)
            if (!lite) hand(z.second * 6.0, rad * 0.8f, rad * 0.018f, ink.accent)
            drawCircle(ink.accent, rad * 0.05f, o)
        }
    }

    @Composable
    private fun WDate(ink: WInk, look: Int) {
        val now = nowTicker(60_000L)
        val day = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (look == StartLayout.WL_ACCENT || look == StartLayout.WL_GRADIENT) Color.White else ink.accent))
            Spacer(Modifier.weight(0.3f))
            BasicText(StartCalendarUi.DAY_NAMES[day.dayOfWeek.value - 1].let { pl.iptv.tv.ui.I18n.ts(it) }.uppercase(), style = ModernType.small.copy(color = ink.accent, fontWeight = FontWeight.Bold, letterSpacing = 1.sp))
            BasicText(day.dayOfMonth.toString(), style = ModernType.hero.copy(color = ink.text, fontSize = 50.sp, fontWeight = FontWeight.Bold))
            BasicText(pl.iptv.tv.ui.I18n.ts(StartCalendarUi.MONTHS[day.monthValue - 1]) + " " + day.year, style = ModernType.small.copy(color = ink.sub), maxLines = 1)
            Spacer(Modifier.weight(0.3f))
        }
    }

    @Composable
    private fun WIconTitle(icon: String, ink: WInk, title: String, sub: String, lk: Look, size: Dp = 40.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(size)) { StartSystem.draw(this, icon, ink.accent) }
            Column(Modifier.padding(start = 12.dp)) {
                BasicText(title, style = ModernType.card.copy(color = ink.text, fontSize = big(lk, 17), fontWeight = FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (sub.isNotBlank()) BasicText(sub, style = ModernType.small.copy(color = ink.sub), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    private fun WProgress(f: Float, ink: WInk) {
        Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(ink.text.copy(alpha = 0.18f))) {
            Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).fillMaxHeight().background(ink.accent))
        }
    }

    @Composable
    private fun WWeather(ink: WInk, lk: Look) {
        val city = runCatching { Prefs.weatherCity }.getOrDefault("")
        val (temp, rest) = weather.split(',', limit = 2).let { it[0].trim() to it.getOrNull(1)?.trim().orEmpty() }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(52.dp)) { StartSystem.draw(this, StartSystem.IC_WEATHER, ink.accent) }
                BasicText(temp.ifBlank { "Pogoda" }, Modifier.padding(start = 12.dp), style = ModernType.hero.copy(color = ink.text, fontSize = big(lk, if (temp.length <= 6) 40 else 22), fontWeight = FontWeight.Bold), maxLines = 1)
            }
            BasicText(listOf(rest, city.ifBlank { "Ustaw miejscowość w Ustawieniach" }).filter { it.isNotBlank() }.joinToString(" · "), Modifier.padding(top = 6.dp),
                style = ModernType.meta.copy(color = ink.sub), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun WMusic(ink: WInk, lk: Look) {
        val v = YtEngine.video
        // postęp tylko przy utworze (bez utworu – sprawdzenie co 5 s); tryb szybki – co 5 s
        val now = nowTicker(if (v == null || LocalModern.current.lowPerf) 5_000L else 1_000L)
        val p = YtEngine.player
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.fillMaxHeight().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(ink.text.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                if (v != null) TileImage(v.thumb.ifBlank { "https://i.ytimg.com/vi/${v.id}/hqdefault.jpg" }, "", Modifier.fillMaxSize(), ContentScale.Crop, ModernType.small, sizePx = 240)
                else Canvas(Modifier.fillMaxSize(0.5f)) { StartSystem.draw(this, ModernIcons.PLAYLIST, ink.accent) }
            }
            Column(Modifier.padding(start = 14.dp).weight(1f)) {
                BasicText(if (v == null) "STube" else if (p?.isPlaying == true) "TERAZ GRA" else "WSTRZYMANE", style = ModernType.small.copy(color = ink.accent, fontWeight = FontWeight.Bold, letterSpacing = 1.sp))
                BasicText(v?.title ?: "Nic nie gra – OK: muzyka", style = ModernType.card.copy(color = ink.text, fontSize = big(lk, 16), fontWeight = FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (v != null) BasicText(v.channel.removeSuffix(" - Topic"), style = ModernType.small.copy(color = ink.sub), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val dur = p?.duration?.takeIf { it > 0 && it != androidx.media3.common.C.TIME_UNSET } ?: 0L
                if (v != null && dur > 0) { now.hashCode(); WProgress(p!!.currentPosition.toFloat() / dur, ink) }
            }
        }
    }

    @Composable
    private fun WTv(ink: WInk, lk: Look) {
        val now = nowTicker(30_000L)
        val ch = pl.iptv.tv.data.Repository.byKey(Prefs.lastChannel)
        val prog = ch?.let { runCatching { pl.iptv.tv.data.Repository.current(it, now) }.getOrNull() }
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.fillMaxHeight(0.62f).aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(ink.text.copy(alpha = 0.1f)).padding(6.dp), contentAlignment = Alignment.Center) {
                if (ch != null && ch.logo.isNotBlank()) TileImage(ch.logo, ch.name.take(3), Modifier.fillMaxSize(), ContentScale.Fit, ModernType.small.copy(color = ink.text), sizePx = 160)
                else Canvas(Modifier.fillMaxSize(0.7f)) { StartSystem.draw(this, X25Action.LIVE, ink.accent) }
            }
            Column(Modifier.padding(start = 14.dp).weight(1f)) {
                BasicText(ch?.name ?: "Telewizja", style = ModernType.small.copy(color = ink.accent, fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicText(prog?.title ?: if (ch == null) "OK – lista kanałów" else "Brak informacji o programie", style = ModernType.card.copy(color = ink.text, fontSize = big(lk, 16), fontWeight = FontWeight.Bold),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (prog != null) {
                    BasicText(Fmt.time(prog.start) + " – " + Fmt.time(prog.end), style = ModernType.small.copy(color = ink.sub), maxLines = 1)
                    WProgress((now - prog.start).toFloat() / (prog.end - prog.start).coerceAtLeast(1), ink)
                }
            }
        }
    }

    @Composable
    private fun WRing(f: Float, label: String, sub: String, ink: WInk, m: Modifier) {
        Column(m, horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).aspectRatio(1f), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.minDimension * 0.11f
                    val st = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    val inset = w / 2
                    val sz = androidx.compose.ui.geometry.Size(size.minDimension - w, size.minDimension - w)
                    drawArc(ink.text.copy(alpha = 0.16f), 0f, 360f, false, androidx.compose.ui.geometry.Offset(inset, inset), sz, style = st)
                    if (f >= 0f) drawArc(if (f > 0.9f) Color(0xFFEF4444) else ink.accent, -90f, 360f * f, false, androidx.compose.ui.geometry.Offset(inset, inset), sz, style = st)
                }
                BasicText(if (f >= 0f) "${(f * 100).toInt()}%" else "–", style = ModernType.card.copy(color = ink.text, fontWeight = FontWeight.Bold))
            }
            BasicText(label, Modifier.padding(top = 4.dp), style = ModernType.small.copy(color = ink.text, fontWeight = FontWeight.SemiBold), maxLines = 1)
            BasicText(sub, style = ModernType.small.copy(color = ink.sub, fontSize = 10.sp), maxLines = 1)
        }
    }

    @Composable
    private fun WDevice(ink: WInk, lk: Look) {
        val st = status
        fun used(free: Long, total: Long) = if (total > 0) (1f - free.toFloat() / total).coerceIn(0f, 1f) else -1f
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            WRing(used(st.ramFree, st.ramTotal), if (boosting) "Zwalnianie…" else "RAM", if (st.ramTotal > 0) "wolne " + StartSystem.gb(st.ramFree) else "", ink, Modifier.weight(1f).fillMaxHeight())
            WRing(used(st.diskFree, st.diskTotal), "Pamięć", if (st.diskTotal > 0) "wolne " + StartSystem.gb(st.diskFree) else "", ink, Modifier.weight(1f).fillMaxHeight())
        }
    }

    @Composable
    private fun WNet(ink: WInk, lk: Look) {
        val st = status
        val (icon, title) = when (st.net) {
            StartSystem.NET_WIFI -> X25Icons.WIFI to "Wi-Fi"
            StartSystem.NET_ETH -> X25Icons.ETHERNET to "Ethernet"
            StartSystem.NET_MOBILE -> StartSystem.IC_MOBILE to "Sieć komórkowa"
            else -> X25Icons.OFFLINE to "Brak sieci"
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            WIconTitle(icon, ink, title, st.netName, lk, 46.dp)
            BasicText(if (st.btKnown) (if (st.btOn) "Bluetooth wł." + (if (st.btDevices > 0) " · urządzenia: ${st.btDevices}" else "") else "Bluetooth wył.") else "",
                Modifier.padding(top = 10.dp), style = ModernType.small.copy(color = ink.sub), maxLines = 1)
        }
    }

    @Composable
    private fun WNext(ink: WInk, lk: Look) {
        val now = nowTicker(60_000L)
        val e = remember(now, StartCalendar.changes.collectAsState().value) { nextEvent() }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            BasicText("NAJBLIŻSZE", style = ModernType.small.copy(color = ink.accent, fontWeight = FontWeight.Bold, letterSpacing = 1.sp))
            if (e == null) WIconTitle(StartSystem.IC_CALENDAR, ink, "Brak wydarzeń", "OK – kalendarz dnia", lk)
            else {
                val d0 = StartCalendar.dateOf(e.start)
                val day = if (d0 == java.time.LocalDate.now()) "Dziś" else StartCalendarUi.dateTitle(d0)
                WIconTitle(StartCalendarUi.kindIcon(e.kind), ink, e.title, day + ", " + Fmt.time(e.start) + (if (e.sub.isNotBlank()) " · " + e.sub else ""), lk)
            }
        }
    }

    /** Przyciski szybkich akcji w wybranym wyglądzie ([StartLayout.BUTTON_LOOKS]); wymiary (szer., wys.) jednego przycisku. */
    private fun buttonSize(lk: Look, btn: Int): Pair<Dp, Dp> {
        val up = lk.scale.coerceAtLeast(0.6f)
        return when (btn) {
            StartLayout.BTN_ROUND, StartLayout.BTN_NEON -> (if (d.compact) 84.dp else 96.dp) * up to ((if (d.compact) 84.dp else 96.dp) + (if (lk.labels) 34.dp else 0.dp)) * up
            StartLayout.BTN_PILL -> (if (d.compact) 190.dp else 220.dp) * up to (if (d.compact) 46.dp else 52.dp) * up.coerceAtMost(1.3f)
            else -> (if (d.compact) 112.dp else 128.dp) * up to (if (d.compact) 112.dp else 128.dp) * up
        }
    }

    /** Kolory „Kolorowych kafelków” (po kolei). */
    private val BUTTON_COLORS = listOf(0xFF2563EB, 0xFF7C3AED, 0xFFDB2777, 0xFFEA580C, 0xFF059669, 0xFF0891B2, 0xFFCA8A04, 0xFFDC2626).map { Color(it) }

    @Composable
    private fun ButtonsRow(s: Section, row: StartContent.Row, start: Dp, lk: Look) {
        val tiles = remember(row, lk.max) { lk.cut(row.items.filterIsInstance<StartContent.TileItem>().map { it.tile }.distinctBy { it.key }) }
        val (w, h) = buttonSize(lk, s.style.btn)
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start)
            SmoothScrolling {
                LazyRow(with(a) { Modifier.fillMaxWidth().rowEntry("r:${s.id}|") }.focusGroup(), state = rememberDashRowState(),
                    contentPadding = PaddingValues(start = start + lk.side(w), end = 48.dp, top = lk.pad(h), bottom = lk.pad(h) - 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                    itemsIndexed(tiles, key = { _, t -> t.key }, contentType = { _, _ -> "btn" }) { i, t -> ActionButton(s, t, i, first = i == 0, lk = lk, m = Modifier.size(w, h)) }
                }
            }
        }
    }

    @Composable
    private fun ButtonsGridRow(s: Section, row: List<ModernHomeActivity.Tile>, offset: Int, lk: Look, start: Dp) {
        val (_, h) = buttonSize(lk, s.style.btn)
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = gridTop(lk, false)),
            horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
            row.forEachIndexed { i, t -> key(t.key) { ActionButton(s, t, offset + i, first = i == 0, lk = lk, m = Modifier.weight(1f).height(h)) } }
            repeat(lk.cols - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    @Composable
    private fun ActionButton(s: Section, t: ModernHomeActivity.Tile, index: Int, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val btn = s.style.btn
        val focused = remember { mutableStateOf(false) }
        val accent = if (isV2) Color(0xFF38BDF8) else c.accent
        val round = btn == StartLayout.BTN_ROUND || btn == StartLayout.BTN_NEON
        val pill = btn == StartLayout.BTN_PILL
        val faceR = if (round) 400.dp else if (pill) 400.dp else lk.radius(18.dp, full = false)
        val label = ModernType.small.copy(color = if (focused.value && !round) Color.White else c.text, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = t.title }
                .item("r:${s.id}|${t.key}", if (round) 400.dp else faceR, lk.zoom, focused, frame = lk.frame && btn != StartLayout.BTN_NEON && !round,
                    toRail = first, onClick = t.run, onLong = { menu(s) })
        }.rest(lk, focused.value)) {
            when {
                round -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    val face = if (btn == StartLayout.BTN_NEON) Modifier.widgetSurface(StartLayout.WL_NEON, 400.dp, focused.value)
                        else Modifier.clip(CircleShape).background(if (focused.value) accent else Color.White.copy(alpha = 0.10f))
                            .then(if (focused.value) Modifier.border(2.dp, Color.White, CircleShape) else Modifier)
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).then(face), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize(0.42f)) { StartSystem.draw(this, t.icon, if (btn == StartLayout.BTN_NEON) accent else Color.White) }
                    }
                    if (lk.labels) BasicText(t.title, Modifier.padding(top = 6.dp), style = label.copy(color = c.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                pill -> Row(Modifier.fillMaxSize().clip(RoundedCornerShape(faceR)).background(if (focused.value) accent else Color.White.copy(alpha = 0.10f)).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(22.dp)) { StartSystem.draw(this, t.icon, if (focused.value) Color.White else accent) }
                    BasicText(t.title, Modifier.padding(start = 10.dp).weight(1f), style = label.copy(textAlign = TextAlign.Start), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                else -> {
                    val bg = when (btn) {
                        StartLayout.BTN_COLOR -> Modifier.background(BUTTON_COLORS[index % BUTTON_COLORS.size].let { if (focused.value) lerp(it, Color.White, 0.15f) else it }, RoundedCornerShape(faceR))
                        else -> Modifier.tileSurface(faceR, focused.value)
                    }
                    Column(Modifier.fillMaxSize().then(bg).clip(RoundedCornerShape(faceR)).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.weight(1f))
                        Canvas(Modifier.fillMaxWidth(0.4f).aspectRatio(1f)) { StartSystem.draw(this, t.icon, if (btn == StartLayout.BTN_COLOR) Color.White else accent) }
                        Spacer(Modifier.weight(0.5f))
                        if (lk.labels) BasicText(t.title, style = label.copy(color = if (btn == StartLayout.BTN_COLOR || focused.value) Color.White else c.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.weight(0.4f))
                    }
                }
            }
        }
    }

    // ---------------- sekcje treści ----------------

    /**
     * Wygląd karty treści ([ModernHomeActivity.Card]) z wyglądu sekcji; null – wygląd domyślny motywu (sekcja bez zmian).
     * [fill] – komórka siatki ([cellW] – szacowana szerokość komórki, do rozmiaru dekodowanego obrazu).
     */
    private fun cardLook(lk: Look, poster: Boolean, fill: Boolean, cellW: Dp = 0.dp): ModernHomeActivity.CardLook? {
        if (lk.plain && !fill) return null
        val ratio = when (lk.ratio) { StartLayout.RATIO_16_9 -> 16f / 9f; StartLayout.RATIO_1_1 -> 1f; StartLayout.RATIO_2_3 -> 2f / 3f; else -> if (poster) 2f / 3f else 16f / 9f }
        val base = when (lk.ratio) { StartLayout.RATIO_16_9 -> d.wideW; StartLayout.RATIO_1_1 -> d.wideH * 1.15f; StartLayout.RATIO_2_3 -> d.posterW; else -> if (poster) d.posterW else d.wideW }
        return ModernHomeActivity.CardLook(if (fill) cellW else base * lk.scale, ratio, fill, lk.labels, lk.alpha, if (lk.themed) 0f else lk.zoom, lk.frame, lk.tint,
            lk.cover, if (lk.shape == StartLayout.SHAPE_ROUND) null else lk.radius(16.dp, full = lk.cover != StartLayout.COVER_OFF))
    }

    /** Rozmiar karty informacyjnej (teraz w TV, program, sport): szerokość × rozmiar, wysokość nie mniejsza niż treść karty. */
    private fun infoSize(type: String, lk: Look): Pair<Dp, Dp> {
        val up = lk.scale.coerceAtLeast(1f)
        return when (type) {
            StartLayout.GUIDE -> wideCardW * lk.scale to (if (d.compact) 120.dp else 150.dp) * up
            StartLayout.SPORT, StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT, StartLayout.TV_PRIME, StartLayout.TV_MOVIES -> sportW * lk.scale to (if (d.compact) 104.dp else 122.dp) * up
            StartLayout.SC_RESULTS, StartLayout.SC_ROUND, StartLayout.SC_TEAM -> sportW * lk.scale to (if (d.compact) 100.dp else 116.dp) * up
            StartLayout.CALENDAR -> sportW * lk.scale to (if (d.compact) 96.dp else 112.dp) * up
            else -> wideCardW * lk.scale to (if (d.compact) 104.dp else 118.dp) * up
        }
    }

    /** Sekcje kart informacyjnych (treść wewnątrz karty, bez podpisów pod spodem). */
    private val SEARCH_H = 46.dp
    private fun infoSection(type: String) = type == StartLayout.NOW || type == StartLayout.GUIDE || type in StartLayout.SPORT_TYPES || type in StartLayout.TV_PICK_TYPES ||
        type == StartLayout.SC_RESULTS || type == StartLayout.SC_ROUND || type == StartLayout.SC_TEAM || type == StartLayout.CALENDAR

    private fun posterSection(type: String) = type == StartLayout.TOP10 || type == StartLayout.ST_CONTINUE || type == StartLayout.ST_LIBRARY || type == StartLayout.CINEMA

    @Composable
    private fun ContentRow(s: Section, row: StartContent.Row, start: Dp, lk: Look) {
        val items = remember(row, lk.max) { lk.cut(row.items.distinctBy { it.key }) }
        val wide = cardLook(lk, poster = false, fill = false); val poster = cardLook(lk, poster = true, fill = false)
        val (iw, ih) = infoSize(s.type, lk)
        // wysokość kafelka rzędu – do zapasu na powiększenie fokusu
        val tileH = when {
            s.type in StartLayout.SEARCH_TYPES -> SEARCH_H
            infoSection(s.type) -> ih
            posterSection(s.type) -> poster?.let { it.w / it.ratio } ?: d.posterH
            else -> wide?.let { it.w / it.ratio } ?: d.wideH
        }
        Column(Modifier.fillMaxWidth().raiseOnFocus()) {
            Header(s, start)
            SmoothScrolling {
                LazyRow(with(a) { Modifier.fillMaxWidth().rowEntry("r:${s.id}|") }.focusGroup(), state = rememberDashRowState(),
                    contentPadding = PaddingValues(start = start + lk.side(if (infoSection(s.type)) iw else wide?.w ?: d.wideW), end = 48.dp, top = lk.pad(tileH),
                        bottom = if (lk.labels && !infoSection(s.type)) 8.dp else lk.pad(tileH) - 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
                    itemsIndexed(items, key = { _, x -> x.key }, contentType = { _, x -> x.javaClass.simpleName + ((x as? StartContent.TileItem)?.tile?.kind?.name ?: "") }) { i, x ->
                        when (x) {
                            is StartContent.TileItem -> a.Card(s.id, x.tile, first = i == 0, rank = x.rank, badge = x.badge, onLong = { if (s.type == StartLayout.MIX) mixMenu(s, x.tile.key) else menu(s) },
                                look = if (x.tile.kind == ModernHomeActivity.Kind.POSTER) poster else wide)
                            is StartContent.NowItem -> NowCard(s, x, first = i == 0, lk = lk, m = Modifier.size(iw, ih))
                            is StartContent.GuideItem -> GuideCard(s, x, first = i == 0, lk = lk, m = Modifier.size(iw, ih))
                            is StartContent.SportItem -> SportCard(s, x, first = i == 0, lk = lk, m = Modifier.size(iw, ih))
                            is StartContent.MatchItem -> MatchCard(s, x, first = i == 0, lk = lk, m = Modifier.size(iw, ih))
                            is StartContent.EventItem -> EventCard(s, x, first = i == 0, lk = lk, m = Modifier.size(iw, ih))
                            is StartContent.SearchItem -> SearchPill(s, x, first = i == 0)
                            else -> {}
                        }
                    }
                }
            }
        }
    }

    /**
     * (Po 7.42) Pole wyszukiwania STube / Stremio na pulpicie (albo pigułka ostatnio szukanej frazy): OK / dotknięcie pola
     * otwiera edycję przypiętą do góry ekranu ([StartSearchUi.show]) – klawiatura niczego nie zasłania; pigułka od razu szuka.
     */
    @Composable
    private fun SearchPill(s: Section, x: StartContent.SearchItem, first: Boolean) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val field = x.query.isEmpty()
        val h = SEARCH_H
        val w = if (field) minOf(d.availW * 0.56f, 460.dp).coerceAtLeast(200.dp) else Dp.Unspecified
        Box(with(a) {
            (if (field) Modifier.size(w, h) else Modifier.height(h)).zIndex(if (focused.value) 1f else 0f)
                .item("r:${s.id}|${x.key}", h / 2, 1.02f, focused, frame = false, toRail = first, onLong = { menu(s) },
                    onClick = { if (field) StartSearchUi.show(a, x.kind) else StartSearchUi.open(a, x.kind, x.query) })
        }
            .then(if (isV2) Modifier.v2PillTab(focused.value, false, h / 2, c.lowPerf)
                else Modifier.clip(RoundedCornerShape(h / 2)).background(if (focused.value) c.accent else Color.White.copy(alpha = if (field) 0.12f else 0.07f)))
            .padding(horizontal = 18.dp), contentAlignment = if (field) Alignment.CenterStart else Alignment.Center) {
            val tint = if (focused.value) Color.White else c.text.copy(alpha = if (field) 0.7f else 0.85f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (field) {
                    androidx.compose.foundation.Canvas(Modifier.size(18.dp)) {
                        val r = size.minDimension * 0.34f; val st = androidx.compose.ui.graphics.drawscope.Stroke(size.minDimension * 0.11f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        drawCircle(tint, r, androidx.compose.ui.geometry.Offset(size.width * 0.42f, size.height * 0.42f), style = st)
                        drawLine(tint, androidx.compose.ui.geometry.Offset(size.width * 0.66f, size.height * 0.66f), androidx.compose.ui.geometry.Offset(size.width * 0.92f, size.height * 0.92f), st.width, androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                    Spacer(Modifier.width(10.dp))
                }
                BasicText(if (field) StartSearchUi.hint(x.kind) else x.query, style = ModernType.button.copy(fontSize = if (field) 15.sp else 13.sp, letterSpacing = 0.sp, color = tint),
                    maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }

    /** Wiersz siatki treści: [Look.cols] równych komórek; karty wypełniają komórkę (proporcje z wyglądu sekcji). */
    @Composable
    private fun ContentGridRow(s: Section, cells: List<StartContent.Item>, lk: Look, start: Dp) {
        val cellW = ((d.availW - 48.dp - lk.gap * (lk.cols - 1)) / lk.cols).coerceAtLeast(60.dp)
        val wide = cardLook(lk, poster = false, fill = true, cellW = cellW); val poster = cardLook(lk, poster = true, fill = true, cellW = cellW)
        val (_, ih) = infoSize(s.type, lk)
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = gridTop(lk, lk.labels)),
            horizontalArrangement = Arrangement.spacedBy(lk.gap)) {
            cells.forEachIndexed { i, x ->
                key(x.key) {
                    Box(Modifier.weight(1f)) {
                        when (x) {
                            is StartContent.TileItem -> a.Card(s.id, x.tile, first = i == 0, rank = x.rank, badge = x.badge, onLong = { if (s.type == StartLayout.MIX) mixMenu(s, x.tile.key) else menu(s) },
                                look = if (x.tile.kind == ModernHomeActivity.Kind.POSTER) poster else wide)
                            is StartContent.NowItem -> NowCard(s, x, first = i == 0, lk = lk, m = Modifier.fillMaxWidth().height(ih))
                            is StartContent.GuideItem -> GuideCard(s, x, first = i == 0, lk = lk, m = Modifier.fillMaxWidth().height(ih))
                            is StartContent.SportItem -> SportCard(s, x, first = i == 0, lk = lk, m = Modifier.fillMaxWidth().height(ih))
                            is StartContent.MatchItem -> MatchCard(s, x, first = i == 0, lk = lk, m = Modifier.fillMaxWidth().height(ih))
                            is StartContent.EventItem -> EventCard(s, x, first = i == 0, lk = lk, m = Modifier.fillMaxWidth().height(ih))
                            else -> {}
                        }
                    }
                }
            }
            repeat(lk.cols - cells.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    /** Rozmiar kafelka sekcji [type] (szkielet w czasie wczytywania ma wysokość gotowego rzędu). */
    private fun tileSize(type: String): Pair<Dp, Dp> = when (type) {
        StartLayout.NOW -> wideCardW to if (d.compact) 104.dp else 118.dp
        StartLayout.GUIDE -> wideCardW to if (d.compact) 120.dp else 150.dp
        StartLayout.SPORT, StartLayout.SPORT_LIVE, StartLayout.SPORT_NEXT -> sportW to if (d.compact) 104.dp else 122.dp
        StartLayout.SC_RESULTS, StartLayout.SC_ROUND, StartLayout.SC_TEAM, StartLayout.SC_TABLE -> sportW to if (d.compact) 100.dp else 116.dp
        StartLayout.CALENDAR -> sportW to if (d.compact) 96.dp else 112.dp
        StartLayout.TOP10, StartLayout.ST_CONTINUE, StartLayout.ST_LIBRARY, StartLayout.CINEMA -> d.posterW to d.posterH + LABELS
        else -> d.wideW to d.wideH + LABELS
    }

    /** Sekcja w trakcie wczytywania: nagłówek i przygaszone zarysy kafelków (bez fokusu, bez animacji). */
    @Composable
    private fun Skeleton(s: Section, start: Dp) {
        val (w, h) = tileSize(s.type)
        val labels = !infoSection(s.type) && !StartLayout.isBlock(s.type)
        Column(Modifier.fillMaxWidth()) {
            Header(s, start)
            Row(Modifier.padding(start = start + ROW_PAD, top = 12.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
                repeat(((d.availW.value / (w.value + d.gap.value)).toInt() + 1).coerceIn(2, 8)) {
                    Box(Modifier.size(w, if (labels) h - LABELS else h).clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = 0.045f)))
                }
            }
            if (labels) Spacer(Modifier.height(LABELS))
        }
    }

    @Composable
    private fun LiveBadge(text: String, live: Boolean) {
        val c = LocalModern.current
        BasicText(text, Modifier.clip(RoundedCornerShape(4.dp)).background(if (live) c.live else Color.Black.copy(alpha = 0.5f)).padding(horizontal = 6.dp, vertical = 2.dp),
            style = ModernType.small.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 0.4.sp), maxLines = 1, softWrap = false)
    }

    @Composable
    private fun Logo(url: String, name: String, size: Dp) {
        TileImage(url, initialsOf(name), Modifier.size(size).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.07f)).padding(4.dp),
            ContentScale.Fit, ModernType.card.copy(fontWeight = FontWeight.Bold), sizePx = Ui.dp(size.value.toInt()))
    }

    private val wideCardW: Dp get() = if (d.portrait) (d.availW * 0.8f).coerceIn(220.dp, 300.dp) else if (d.compact) 240.dp else 300.dp
    private val sportW: Dp get() = if (d.portrait) (d.availW * 0.7f).coerceIn(200.dp, 260.dp) else if (d.compact) 210.dp else 260.dp

    /** „Co teraz leci”: logo stacji, tytuł audycji, pasek postępu (z zegara EPG – bez przebudowy rzędu), następna pozycja. */
    @Composable
    private fun NowCard(s: Section, x: StartContent.NowItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(16.dp, full = false)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f)
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { content.play(x.channel) }, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Logo(x.logo, x.channel.name, if (d.compact) 40.dp else 46.dp)
                    Column(Modifier.padding(start = 10.dp).weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (x.live) { LiveBadge(StartContent.LIVE_LABEL, true); Spacer(Modifier.width(6.dp)) }
                            BasicText(x.channel.name, style = ModernType.small.copy(color = c.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        BasicText(x.title, style = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 13.sp else 14.sp),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))) {
                    EpgProgressFill(x.start, x.end, c.live, Modifier.fillMaxSize())
                }
                if (lk.labels) BasicText(x.next.ifEmpty { Fmt.time(x.start) + " – " + Fmt.time(x.end) }, Modifier.padding(top = 6.dp),
                    style = ModernType.small.copy(color = if (focused.value) Color.White.copy(alpha = 0.9f) else c.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    /** „Program TV”: kanał i najbliższe audycje z godzinami; OK – przewodnik na tym kanale. */
    @Composable
    private fun GuideCard(s: Section, x: StartContent.GuideItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(16.dp, full = false)
        val lines = if (d.compact) x.lines.take(3) else x.lines
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f)
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { content.guide(x.channel) }, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Logo(x.logo, x.channel.name, if (d.compact) 28.dp else 34.dp)
                    BasicText(x.channel.name, Modifier.padding(start = 9.dp), style = ModernType.card.copy(fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(if (d.compact) 5.dp else 8.dp))
                lines.forEachIndexed { i, (time, title) ->
                    val now = i == 0 && x.hasCurrent
                    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(time, Modifier.width(40.dp), style = ModernType.small.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            color = if (now) c.live else if (isV2) ObsidianGlass.Tokens.FocusRing else c.text.copy(alpha = 0.8f)), maxLines = 1, softWrap = false)
                        BasicText(title, style = ModernType.small.copy(fontSize = 12.sp, fontWeight = if (now) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (now || focused.value) Color.White else c.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    /** Transmisja sportowa: „NA ŻYWO” albo godzina startu, tytuł wydarzenia, kanał; trwająca – pasek postępu. */
    @Composable
    private fun SportCard(s: Section, x: StartContent.SportItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(16.dp, full = false)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f)
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { content.openSport(x) }, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LiveBadge(x.whenLabel, x.live)
                    Spacer(Modifier.weight(1f))
                    Logo(x.logo, x.channel.name, if (d.compact) 24.dp else 28.dp)
                }
                BasicText(x.title, Modifier.padding(top = 6.dp), style = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 13.sp else 14.sp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.weight(1f))
                if (lk.labels) BasicText(x.channel.name, style = ModernType.small.copy(color = if (focused.value) Color.White.copy(alpha = 0.9f) else c.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (x.live) Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))) {
                    EpgProgressFill(x.start, x.end, c.live, Modifier.fillMaxSize())
                }
            }
        }
    }

    /** Barwa rodzaju wydarzenia kalendarza (kropka w komórce dnia, ikona karty). */
    @Composable
    private fun kindColor(kind: String): Color {
        val c = LocalModern.current
        return when (kind) { StartCalendar.MATCH -> Color(0xFF34D399); StartCalendar.TV -> c.accent; StartCalendar.REMINDER -> Color(0xFFFBBF24); else -> c.text2 }
    }
    private fun kindIcon(kind: String) = when (kind) {
        StartCalendar.MATCH -> StartSystem.IC_BALL; StartCalendar.TV -> X25Action.LIVE; StartCalendar.REMINDER -> ModernIcons.BELL; else -> StartSystem.IC_CALENDAR
    }

    @Composable
    private fun TeamLine(name: String, logo: String, score: String, strong: Boolean, focused: Boolean) {
        val c = LocalModern.current
        Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            TileImage(logo, initialsOf(name), Modifier.size(if (d.compact) 18.dp else 20.dp), ContentScale.Fit, ModernType.small.copy(fontWeight = FontWeight.Bold, fontSize = 9.sp), sizePx = Ui.dp(20))
            BasicText(name, Modifier.padding(start = 8.dp).weight(1f), style = ModernType.card.copy(fontWeight = if (strong) FontWeight.Bold else FontWeight.Medium,
                fontSize = if (d.compact) 12.sp else 13.sp, color = if (strong || focused) Color.White else c.text.copy(alpha = 0.9f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (score.isNotEmpty()) BasicText(score, Modifier.padding(start = 6.dp), style = ModernType.card.copy(fontWeight = FontWeight.Bold, fontSize = if (d.compact) 13.sp else 15.sp),
                maxLines = 1, softWrap = false)
        }
    }

    /** Mecz z wyników: minuta / „KONIEC” / termin, rozgrywki, obie drużyny z herbami i wynikiem. OK – szczegóły (gdzie oglądać, kalendarz, obserwowanie). */
    @Composable
    private fun MatchCard(s: Section, x: StartContent.MatchItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(16.dp, full = false)
        val mt = x.match
        val live = mt.state == Scores.State.LIVE
        val sc = if (mt.state == Scores.State.PRE) listOf("", "") else mt.shownScore.split(':').let { p -> listOf(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }) }
        val open = mt.state == Scores.State.POST && !Prefs.scoreHideResults
        val homeWon = open && (mt.hs ?: 0) > (mt.aws ?: 0)
        val awayWon = open && (mt.aws ?: 0) > (mt.hs ?: 0)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = "${mt.home} ${mt.shownScore} ${mt.away}, ${x.label}" }
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { StartCalendarUi.match(a, mt) }, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LiveBadge(x.label, live)
                    if (lk.labels) BasicText(x.league, Modifier.padding(start = 8.dp).weight(1f), style = ModernType.small.copy(color = if (focused.value) Color.White.copy(alpha = 0.9f) else c.text2,
                        textAlign = TextAlign.End), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.weight(1f))
                TeamLine(mt.home, mt.homeLogo, sc[0], homeWon, focused.value)
                if (mt.away.isNotBlank()) TeamLine(mt.away, mt.awayLogo, sc[1], awayWon, focused.value)
            }
        }
    }

    /** Wydarzenie kalendarza na liście: termin, rodzaj, tytuł, kanał / rozgrywki. OK – akcje wydarzenia. */
    @Composable
    private fun EventCard(s: Section, x: StartContent.EventItem, first: Boolean, lk: Look, m: Modifier) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val r = lk.radius(16.dp, full = false)
        val e = x.event
        val now = System.currentTimeMillis()
        val ink = kindColor(e.kind)
        Box(with(a) {
            m.zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = "${x.whenLabel}, ${e.title}" }
                .item("r:${s.id}|${x.key}", r, lk.zoom, focused, frame = lk.frame, toRail = first, onClick = { StartCalendarUi.event(a, e) }, onLong = { menu(s) })
        }.rest(lk, focused.value).tileSurface(r, focused.value).focusFill(lk, focused.value, r).clip(RoundedCornerShape(r))) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LiveBadge(x.whenLabel, now in e.start until e.end)
                    Spacer(Modifier.weight(1f))
                    Canvas(Modifier.size(if (d.compact) 16.dp else 18.dp)) { StartSystem.draw(this, kindIcon(e.kind), if (focused.value) Color.White else ink) }
                }
                BasicText(e.title, Modifier.padding(top = 6.dp), style = ModernType.card.copy(fontWeight = FontWeight.SemiBold, fontSize = if (d.compact) 13.sp else 14.sp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.weight(1f))
                if (lk.labels) BasicText(listOf(Fmt.time(e.start), e.sub.ifBlank { StartCalendarUi.kindLabel(e) }).joinToString("  ·  "),
                    style = ModernType.small.copy(color = if (focused.value) Color.White.copy(alpha = 0.9f) else c.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    // ---------------- tabela ligi ----------------

    private val tableStats: Boolean get() = !(d.portrait && d.narrow)

    @Composable
    private fun TableLabels(m: Modifier) {
        val st = ModernType.small.copy(color = LocalModern.current.text2, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Row(m.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            BasicText("M", Modifier.width(TABLE_NUM), style = st, maxLines = 1)
            if (tableStats) {
                BasicText("Z", Modifier.width(TABLE_NUM), style = st, maxLines = 1); BasicText("R", Modifier.width(TABLE_NUM), style = st, maxLines = 1)
                BasicText("P", Modifier.width(TABLE_NUM), style = st, maxLines = 1); BasicText("+/−", Modifier.width(TABLE_DIFF), style = st, maxLines = 1)
            }
            BasicText("PKT", Modifier.width(TABLE_PTS), style = st, maxLines = 1)
        }
    }

    @Composable
    private fun TableHead(s: Section, start: Dp, two: Boolean) {
        Column(Modifier.fillMaxWidth()) {
            Header(s, start)
            Row(Modifier.fillMaxWidth().padding(start = start + ROW_PAD, end = 28.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TableLabels(Modifier.weight(1f)); if (two) TableLabels(Modifier.weight(1f))
            }
        }
    }

    /** Wiersz tabeli (jedna albo dwie drużyny obok siebie); OK – drużyna: obserwowanie, terminarz na pulpit. */
    @Composable
    private fun TableLine(s: Section, x: StartContent.TableItem, cells: List<ScoreData.StandRow?>, start: Dp, index: Int) {
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = 3.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            cells.forEachIndexed { i, r ->
                if (r == null) Spacer(Modifier.weight(1f)) else key(r.teamId) { TableCell(s, x, r, Modifier.weight(1f), first = i == 0, zebra = index % 2 == 0) }
            }
        }
    }

    @Composable
    private fun TableCell(s: Section, x: StartContent.TableItem, r: ScoreData.StandRow, m: Modifier, first: Boolean, zebra: Boolean) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val mine = r.teamId in x.followed
        val rr = 9.dp
        val h = if (d.compact) 30.dp else 34.dp
        val num = ModernType.small.copy(fontSize = if (d.compact) 11.sp else 12.sp, color = if (focused.value) Color.White else c.text.copy(alpha = 0.85f), textAlign = TextAlign.Center)
        Row(with(a) {
            m.height(h).zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = "${r.rank}. ${r.team}, ${r.points} punktów" }
                .item("r:${s.id}|t:${r.teamId}", rr, 1f, focused, frame = true, toRail = first, onClick = { StartCalendarUi.team(a, x.league, r) }, onLong = { menu(s) })
        }.clip(RoundedCornerShape(rr)).background(when {
            focused.value -> if (isV2) ObsidianGlass.Tokens.FocusTint else c.accent.copy(alpha = 0.45f)
            mine -> c.accent.copy(alpha = 0.2f)
            zebra -> Color.White.copy(alpha = 0.05f)
            else -> Color.Transparent
        }).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(r.rank.toString(), Modifier.width(22.dp), style = num.copy(fontWeight = FontWeight.Bold, textAlign = TextAlign.Start), maxLines = 1, softWrap = false)
            TileImage(r.logo, initialsOf(r.team), Modifier.size(if (d.compact) 18.dp else 20.dp), ContentScale.Fit, ModernType.small.copy(fontWeight = FontWeight.Bold, fontSize = 9.sp), sizePx = Ui.dp(20))
            BasicText(r.team, Modifier.padding(start = 8.dp).weight(1f), style = ModernType.card.copy(fontSize = if (d.compact) 12.sp else 13.sp,
                fontWeight = if (mine) FontWeight.Bold else FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(r.played.toString(), Modifier.width(TABLE_NUM), style = num, maxLines = 1, softWrap = false)
            if (tableStats) {
                BasicText(r.wins.toString(), Modifier.width(TABLE_NUM), style = num, maxLines = 1, softWrap = false)
                BasicText(r.draws.toString(), Modifier.width(TABLE_NUM), style = num, maxLines = 1, softWrap = false)
                BasicText(r.losses.toString(), Modifier.width(TABLE_NUM), style = num, maxLines = 1, softWrap = false)
                BasicText(r.diffLabel, Modifier.width(TABLE_DIFF), style = num, maxLines = 1, softWrap = false)
            }
            BasicText(r.points.toString(), Modifier.width(TABLE_PTS), style = num.copy(fontWeight = FontWeight.Bold, color = Color.White, fontSize = if (d.compact) 12.sp else 14.sp), maxLines = 1, softWrap = false)
        }
    }

    // ---------------- kalendarz ----------------

    /** Nagłówek kalendarza: dzisiejsza data z bieżącą godziną; w widokach siatki (miesiąc, cztery tygodnie) – nazwy dni tygodnia nad kolumnami. */
    @Composable
    private fun CalHead(s: Section, start: Dp, x: StartContent.CalItem, today: java.time.LocalDate) {
        val c = LocalModern.current
        Column(Modifier.fillMaxWidth()) {
            Header(s, start, StartCalendarUi.dateTitle(today) + "  ·  " + a.clockNow +
                if (x.view == StartCalendar.VIEW_MONTH) "  ·  " + I18n.ts(StartCalendarUi.MONTH_NAMES[today.monthValue - 1]) + " " + today.year else "")
            if (StartCalendar.isGrid(x.view)) Row(Modifier.fillMaxWidth().padding(start = start + ROW_PAD, end = 28.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(CAL_GAP)) {
                StartContent.WEEKDAYS.forEach { n ->
                    BasicText(n, Modifier.weight(1f), style = ModernType.small.copy(color = c.text2, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center), maxLines = 1)
                }
            }
        }
    }

    @Composable
    private fun CalWeek(s: Section, x: StartContent.CalItem, week: List<java.time.LocalDate>, byDay: Map<Int, List<StartCalendar.Event>>, today: java.time.LocalDate, start: Dp, lk: Look) {
        val cols = StartCalendar.columns(x.view)
        Row(Modifier.fillMaxWidth().raiseOnFocus().padding(start = start + ROW_PAD, end = 28.dp, top = if (StartCalendar.isGrid(x.view)) CAL_GAP else 10.dp),
            horizontalArrangement = Arrangement.spacedBy(CAL_GAP)) {
            week.forEachIndexed { i, day ->
                key(StartCalendar.dayKey(day)) { DayCell(s, x, day, byDay[StartCalendar.dayKey(day)].orEmpty(), today, Modifier.weight(1f), first = i == 0, lk = lk) }
            }
            repeat(cols - week.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    /** Znaczniki wydarzeń dnia (kropki w barwie rodzaju; [plain] – białe, na tle akcentu / fokusu). */
    @Composable
    private fun EventDots(events: List<StartCalendar.Event>, plain: Boolean) {
        val c = LocalModern.current
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            events.take(3).forEach { e -> Box(Modifier.size(5.dp).clip(CircleShape).background(if (plain) Color.White else kindColor(e.kind))) }
            if (events.size > 3) BasicText("+", style = ModernType.small.copy(fontSize = 9.sp, color = if (plain) Color.White else c.text2), maxLines = 1)
        }
    }

    /**
     * (7.46) Wiersze wydarzeń dnia – najwyżej [lines]. [full]: pasek w barwie rodzaju, „godzina tytuł” (tytuł z programu TV) i pod
     * spodem kanał / rozgrywki ([StartCalendar.Event.place] – dla meczu także stacja z transmisją); inaczej kropka i „godzina tytuł”.
     * Więcej wydarzeń niż miejsca – ostatni wiersz „+N więcej” (przy jednym wierszu – „+N” na jego końcu).
     */
    @Composable
    private fun EventLines(events: List<StartCalendar.Event>, lines: Int, full: Boolean, size: Int, focused: Boolean) {
        val c = LocalModern.current
        val over = events.size > lines
        val shown = events.take(if (over && lines > 1) lines - 1 else lines)
        val ink = if (focused) Color.White else c.text.copy(alpha = 0.88f)
        val soft = if (focused) Color.White.copy(alpha = 0.85f) else c.text2
        shown.forEach { e ->
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                if (full) {
                    Box(Modifier.width(3.dp).height((size * 2 + 3).dp).clip(RoundedCornerShape(2.dp)).background(kindColor(e.kind)))
                    Column(Modifier.padding(start = 5.dp).weight(1f)) {
                        BasicText(Fmt.time(e.start) + "  " + e.title, style = ModernType.small.copy(fontSize = size.sp, fontWeight = FontWeight.SemiBold, color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BasicText(e.place.ifBlank { I18n.ts(StartCalendarUi.kindLabel(e)) }, style = ModernType.small.copy(fontSize = (size - 1).sp, color = soft), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(kindColor(e.kind)))
                    BasicText(Fmt.time(e.start) + " " + e.title, Modifier.padding(start = 5.dp).weight(1f), style = ModernType.small.copy(fontSize = size.sp, color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (over && lines == 1) BasicText("+" + (events.size - 1), Modifier.padding(start = 4.dp), style = ModernType.small.copy(fontSize = (size - 1).sp, color = soft), maxLines = 1, softWrap = false)
            }
        }
        if (over && lines > 1) BasicText("+" + (events.size - shown.size) + " więcej", Modifier.padding(top = 3.dp),
            style = ModernType.small.copy(fontSize = size.sp, color = soft), maxLines = 1, softWrap = false)
    }

    /**
     * Komórka dnia. Wygląd z [StartLayout.Style.cal]: kafelek, koło z numerem dnia (wydarzenia pod kołem), sam obrys albo
     * „kartka z kalendarza” (pasek dnia u góry); rogi z kształtu sekcji. Szczegóły z [StartLayout.Style.calInfo]: automatycznie –
     * wąska komórka same znaczniki, zwykła „godzina tytuł”, a od rozmiaru „Duży” i w widoku trzech dni pełne wiersze (tytuł
     * z programu TV + kanał / rozgrywki); liczba wierszy wynika z wysokości komórki (rozmiar sekcji). OK – okno dnia.
     */
    @Composable
    private fun DayCell(s: Section, x: StartContent.CalItem, day: java.time.LocalDate, events: List<StartCalendar.Event>, today: java.time.LocalDate, m: Modifier, first: Boolean, lk: Look) {
        val c = LocalModern.current
        val focused = remember { mutableStateOf(false) }
        val st = s.style
        val grid = StartCalendar.isGrid(x.view)
        val three = x.view == StartCalendar.VIEW_3DAYS
        val isToday = day == today
        val dim = x.view == StartCalendar.VIEW_MONTH && day.month != today.month
        val past = day.isBefore(today)
        val cols = StartCalendar.columns(x.view)
        val cellW = (d.availW - 48.dp - CAL_GAP * (cols - 1)) / cols
        val narrowCell = cellW < 86.dp
        val up = lk.scale.coerceAtLeast(0.62f)
        val h = (when { grid -> if (d.compact) 50.dp else 66.dp; three -> if (d.compact) 104.dp else 132.dp; else -> if (d.compact) 72.dp else 96.dp }) * up
        val info = calInfo(st.calInfo, narrowCell, three, lk.scale)
        val full = info == StartLayout.CAL_INFO_FULL
        val big = lk.scale >= 1.5f
        val size = (if (d.compact) 9 else 10) + (if (big) 1 else 0)
        val lineH = ((if (full) size * 2 + 7 else size + 5) + 3).dp
        val key = "r:${s.id}|d:${StartCalendar.dayKey(day)}"
        val desc = StartCalendarUi.dateTitle(day) + ", wydarzenia: ${events.size}"
        val restAlpha = if (dim) 0.4f else if (past) 0.62f else 1f
        val focusBg = if (isV2) ObsidianGlass.Tokens.FocusTint else c.accent.copy(alpha = 0.5f)
        val numStyle = ModernType.card.copy(fontWeight = FontWeight.Bold, fontSize = if (d.compact) 12.sp else 14.sp)
        val weekday = StartContent.WEEKDAYS[day.dayOfWeek.value - 1]

        if (st.cal == StartLayout.CAL_CIRCLES) {
            val dia = minOf(cellW, h, (if (d.compact) 46.dp else 58.dp) * up.coerceAtLeast(1f)).coerceAtLeast(30.dp)
            val lines = if (info == StartLayout.CAL_INFO_DOTS) 0 else calLines(h - dia - 2.dp, lineH)
            Column(m.height(h).zIndex(if (focused.value) 1f else 0f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(with(a) {
                    Modifier.size(dia).semantics { contentDescription = desc }
                        .item(key, dia / 2, if (lk.zoom > 1f) 1.06f else 1f, focused, frame = lk.frame, toRail = first, onClick = { StartCalendarUi.day(a, day) }, onLong = { menu(s) })
                }.graphicsLayer { alpha = if (focused.value) 1f else restAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }
                    .clip(CircleShape).background(when { focused.value -> focusBg; isToday -> c.accent; else -> Color.White.copy(alpha = 0.07f) }), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (!grid && dia >= 44.dp) BasicText(weekday, style = ModernType.small.copy(fontSize = 9.sp, color = if (isToday || focused.value) Color.White else c.text2), maxLines = 1, softWrap = false)
                        BasicText(day.dayOfMonth.toString(), style = numStyle, maxLines = 1, softWrap = false)
                        if (events.isNotEmpty() && lines == 0) Box(Modifier.padding(top = 2.dp)) { EventDots(events, plain = isToday || focused.value) }
                    }
                }
                if (lines > 0) Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp).graphicsLayer { alpha = restAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }) {
                    EventLines(events, lines, full, size, focused = false)
                }
            }
            return
        }

        val sheet = st.cal == StartLayout.CAL_SHEET
        val outline = st.cal == StartLayout.CAL_OUTLINE
        val headH = if (sheet) (if (d.compact) 18.dp else 22.dp) else 20.dp
        val lines = if (info == StartLayout.CAL_INFO_DOTS) 0 else calLines(h - headH - (if (sheet) 8.dp else 12.dp), lineH)
        val r = lk.radius(12.dp, full = false)
        val shape = RoundedCornerShape(r)
        Box(with(a) {
            m.height(h).zIndex(if (focused.value) 1f else 0f).semantics { contentDescription = desc }
                .item(key, r, if (lk.zoom > 1f) 1.03f else 1f, focused, frame = lk.frame, toRail = first, onClick = { StartCalendarUi.day(a, day) }, onLong = { menu(s) })
        }.graphicsLayer { alpha = if (focused.value) 1f else restAlpha; compositingStrategy = CompositingStrategy.ModulateAlpha }
            .clip(shape).background(when {
                focused.value -> focusBg
                outline -> Color.Transparent
                isToday -> c.accent.copy(alpha = 0.2f)
                else -> Color.White.copy(alpha = 0.055f)
            }).then(if (outline && !focused.value) Modifier.border(if (isToday) 1.5.dp else 1.dp, if (isToday) c.accent else Color.White.copy(alpha = 0.2f), shape) else Modifier)) {
            Column(Modifier.fillMaxSize()) {
                if (sheet) Box(Modifier.fillMaxWidth().height(headH).background(if (isToday) c.accent else Color.White.copy(alpha = if (focused.value) 0.22f else 0.1f)), contentAlignment = Alignment.Center) {
                    BasicText(if (grid || narrowCell) day.dayOfMonth.toString() else weekday + " " + day.dayOfMonth, style = numStyle.copy(fontSize = if (d.compact) 11.sp else 12.sp), maxLines = 1, softWrap = false)
                }
                Column(Modifier.fillMaxSize().padding(horizontal = if (narrowCell) 4.dp else 8.dp, vertical = if (sheet) 4.dp else 6.dp),
                    horizontalAlignment = if (narrowCell) Alignment.CenterHorizontally else Alignment.Start) {
                    if (!sheet) Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isToday) BasicText(day.dayOfMonth.toString(), Modifier.clip(CircleShape).background(c.accent).padding(horizontal = 6.dp, vertical = 1.dp), style = numStyle, maxLines = 1, softWrap = false)
                        else BasicText(day.dayOfMonth.toString(), style = numStyle, maxLines = 1, softWrap = false)
                        if (!grid && !narrowCell) BasicText(weekday, Modifier.padding(start = 6.dp),
                            style = ModernType.small.copy(color = if (focused.value) Color.White else c.text2, fontSize = 11.sp), maxLines = 1, softWrap = false)
                    }
                    if (lines > 0) EventLines(events, lines, full, size, focused.value)
                    else if (events.isNotEmpty()) { Spacer(Modifier.weight(1f)); EventDots(events, plain = false) }
                }
            }
        }
    }

    companion object {
        val TABLE_NUM = 26.dp; val TABLE_DIFF = 34.dp; val TABLE_PTS = 36.dp; val CAL_GAP = 6.dp
        const val CAL_LINES = 3
        /** (7.46) Szczegóły wydarzeń komórki dnia: ustawienie sekcji albo automatycznie wg szerokości komórki, widoku i rozmiaru. */
        fun calInfo(setting: Int, narrow: Boolean, threeDays: Boolean, scale: Float): Int = when {
            setting != StartLayout.CAL_INFO_AUTO -> setting
            narrow -> StartLayout.CAL_INFO_DOTS
            threeDays || scale >= 1.25f -> StartLayout.CAL_INFO_FULL
            else -> StartLayout.CAL_INFO_TITLES
        }
        /** Liczba wierszy wydarzeń mieszczących się w [space]. */
        fun calLines(space: Dp, lineH: Dp): Int = if (space.value <= 0f || lineH.value <= 0f) 0 else (space.value / lineH.value).toInt().coerceIn(0, 12)
        const val KEY_BT = "h:st:bt"; const val KEY_RAM = "h:st:ram"; const val KEY_POWER = "h:st:power"; const val KEY_CUSTOMIZE = "h:st:edit"
        const val STORE_KEY = "store"
        const val STORE_LABEL = "Pobierz aplikacje"
        const val ADD_KEY = "add"
        const val SEED_PINNED = 6
        const val BOOST_MIN_BYTES = 8L * 1024 * 1024
        val LABELS = 38.dp; val ICON = 18.dp; val ROW_PAD = 20.dp; val TILE_RADIUS = 14.dp
        const val OPEN = "Otwórz"; const val MOVE_LEFT = "Przesuń w lewo"; const val MOVE_RIGHT = "Przesuń w prawo"
        const val TILE_RENAME = "Zmień nazwę kafelka"; const val TILE_REMOVE = "Usuń kafelek"
        const val UNPIN = "Odepnij z ekranu Start"; const val PIN = "Przypnij do ulubionych"; const val UNPIN_FAV = "Odepnij z ulubionych"
        const val APP_INFO = "Informacje o aplikacji"; const val UNINSTALL = "Odinstaluj"
        const val ADD_APP = "Dodaj aplikację"; const val SECTION_OPTIONS = "Opcje sekcji"
        const val GROUP_REMOVE = "Usuń z grupy"; const val EDIT_BADGE = "EDYCJA"
        /** Proporcje kafelka-pigułki aplikacji (szer. / wys.). */
        const val PILL_RATIO = 3.4f
    }
}
