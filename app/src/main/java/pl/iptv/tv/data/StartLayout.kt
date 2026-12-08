package pl.iptv.tv.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * (Po 7.40) Układ pulpitu Start (motywy Nowoczesny i Nowoczesny v2): lista sekcji w kolejności od góry. Sekcje launchera
 * ([FAV], [APPS], [SYSTEM]) są w układzie domyślnym; pozostałe dodaje użytkownik w Trybie Edycji Pulpitu.
 * Sekcja ma rodzaj ([Section.type]) i parametr źródła ([Section.arg] – np. platforma Top 10, zakładka STube, grupa kanałów,
 * klucze kanałów), a od Trybu Edycji także: widoczność ([Section.hidden] – ukryta zachowuje konfigurację), własny nagłówek
 * ([Section.title]), własną listę elementów ([Section.items] – aplikacje grupy, skróty systemu) i wygląd kart ([Style]).
 * Zapis: [Prefs.startLayout] (JSON), przypięte aplikacje: [Prefs.startPinned], pasek nawigacji: [Prefs.startNavOrder] /
 * [Prefs.startNavHidden]. Każda zmiana podbija [changes] ([StateFlow]) – pulpit i pasek nawigacji przebudowują się od razu.
 * Sekcje treści nie mają własnych danych – czytają te same repozytoria co zakładki Telewizja / STube / Stremio.
 */
object StartLayout {
    /** Wygląd kart sekcji (indeksy list [SCALE_LABELS], [RATIO_LABELS], [LAYOUT_LABELS], [ALPHAS], [GAP_LABELS], [FOCUS_LABELS]). */
    data class Style(val scale: Int = SCALE_DEFAULT, val ratio: Int = RATIO_AUTO, val layout: Int = LAYOUT_ROW, val columns: Int = COLUMNS_DEFAULT,
                     val labels: Boolean = true, val alpha: Int = 0, val gap: Int = GAP_DEFAULT, val focus: Int = FOCUS_THEME,
                     /** Logo / ikona na całym kafelku ([COVER_LABELS]) i kształt rogów ([SHAPE_LABELS]). */
                     val cover: Int = COVER_OFF, val shape: Int = SHAPE_ROUND,
                     /** (7.42) Nagłówek sekcji ([HEAD_LABELS]), kolor znacznika ([DOT_LABELS]), limit kafelków ([LIMITS]; 0 – bez limitu). */
                     val head: Int = HEAD_NORMAL, val dot: Int = 0, val max: Int = 0,
                     /** (7.46) Kalendarz: wygląd dni ([CAL_LOOKS]), szczegóły wydarzeń ([CAL_INFO_LABELS]), ukryte rodzaje wydarzeń (maska bitów wg [CAL_KINDS]). */
                     val cal: Int = CAL_TILES, val calInfo: Int = CAL_INFO_AUTO, val calHide: Int = 0,
                     /** (Po 7.45) Widżety: styl karty ([WIDGET_LOOKS]); szybkie akcje: wygląd przycisków ([BUTTON_LOOKS]; 0 – karty z opisem). */
                     val widget: Int = WL_GLASS, val btn: Int = BTN_CARDS) {
        val isDefault get() = this == DEFAULT_STYLE
        val scaleFactor get() = SCALES.getOrElse(scale) { 1f }
        val alphaFactor get() = ALPHAS.getOrElse(alpha) { 100 } / 100f
        val gapFactor get() = GAPS.getOrElse(gap) { 1f }
    }

    data class Section(val id: String, val type: String, val arg: String = "", val hidden: Boolean = false, val title: String = "",
                       val items: List<String> = emptyList(), val style: Style = DEFAULT_STYLE,
                       /** (7.42) Własne nazwy kafelków sekcji mieszanej: element → nazwa. */
                       val names: Map<String, String> = emptyMap(),
                       /** (Po 7.43) Zakładki sekcji: kolejne źródła tego samego rodzaju (pigułki pod nagłówkiem); [arg] = aktywna. Pusta – sekcja bez zakładek. */
                       val tabs: List<String> = emptyList(),
                       /** (po 7.46) Wygląd pojedynczych widżetów sekcji: element → [ItemLook] (rozmiar, proporcje, kształt, styl). */
                       val looks: Map<String, ItemLook> = emptyMap())

    /**
     * (po 7.46) Wygląd jednego widżetu w sekcji – każde pole -1 = jak sekcja. [size] – [ITEM_SIZES], [ratio] – [ITEM_RATIOS],
     * [shape] – [SHAPE_LABELS], [look] – [WIDGET_LOOKS].
     */
    data class ItemLook(val size: Int = -1, val ratio: Int = -1, val shape: Int = -1, val look: Int = -1) {
        val isDefault get() = size < 0 && ratio < 0 && shape < 0 && look < 0
    }
    val ITEM_SIZES = listOf("Mały" to 0.75f, "Średni" to 1f, "Duży" to 1.3f, "Bardzo duży" to 1.65f)
    /** Proporcje szer. : wys. (0 – domyślne widżetu). */
    val ITEM_RATIOS = listOf("Kwadrat 1:1" to 1f, "4:3" to 4f / 3f, "Poziomy 16:9" to 16f / 9f, "Szeroki 2:1" to 2f, "Panorama 3:1" to 3f, "Pionowy 3:4" to 0.75f)
    const val INHERIT = "Jak w sekcji"

    fun setLook(id: String, item: String, f: (ItemLook) -> ItemLook) = update(id) {
        val n = f(it.looks[item] ?: ItemLook())
        it.copy(looks = if (n.isDefault) it.looks - item else it.looks + (item to n))
    }

    const val FAV = "fav"; const val APPS = "apps"; const val SYSTEM = "system"
    const val CHANNELS = "channels"; const val NOW = "now"; const val GUIDE = "guide"; const val SPORT = "sport"
    const val TOP10 = "top10"; const val STUBE = "stube"; const val ST_CONTINUE = "stcontinue"; const val ST_LIBRARY = "stlibrary"
    const val CINEMA = "cinema"; const val MACROS = "macros"
    /** (ottbridge etap 4) Kafelki platform telewizji internetowej (OTT) z logo i statusem sesji; klik – logowanie albo Live TV portalu. */
    const val OTT_PORTALS = "ottportals"
    /** Sport z programu TV osobno: trwające transmisje i nadchodzące (dawna wspólna sekcja [SPORT] jest zamieniana na te dwie przy odczycie). */
    const val SPORT_LIVE = "sportlive"; const val SPORT_NEXT = "sportnext"
    /** Wyniki ([Scores] / [ScoreData]): mecze obserwowanych / ligi / drużyny, tabela ligi, nadchodząca kolejka, terminarz drużyny. */
    const val SC_RESULTS = "scores"; const val SC_TABLE = "sctable"; const val SC_ROUND = "scround"; const val SC_TEAM = "scteam"
    const val CALENDAR = "calendar"
    /** (7.46) Program TV: „Dziś wieczorem” (główne pozycje wieczoru), „Filmy w TV” (filmy z programu na najbliższą dobę); nagrania. */
    const val TV_PRIME = "tvprime"; const val TV_MOVIES = "tvmovies"; const val RECORDINGS = "recordings"
    val TV_PICK_TYPES = setOf(TV_PRIME, TV_MOVIES)
    // ---- kalendarz: wygląd dni i szczegóły wydarzeń ----
    const val CAL_TILES = 0; const val CAL_CIRCLES = 1; const val CAL_OUTLINE = 2; const val CAL_SHEET = 3
    val CAL_LOOKS = listOf("Kafelki", "Kółka z numerem dnia", "Obrys (bez wypełnienia)", "Kartka z kalendarza (pasek dnia)")
    const val CAL_INFO_AUTO = 0; const val CAL_INFO_DOTS = 1; const val CAL_INFO_TITLES = 2; const val CAL_INFO_FULL = 3
    val CAL_INFO_LABELS = listOf("Automatycznie (wg rozmiaru)", "Same znaczniki", "Godzina i tytuł", "Pełne: godzina, tytuł z programu TV i kanał")
    /** Rodzaje wydarzeń kalendarza w kolejności bitów [Style.calHide]. */
    val CAL_KINDS = listOf(StartCalendar.TV to "Transmisje TV", StartCalendar.MATCH to "Mecze", StartCalendar.REMINDER to "Przypomnienia", StartCalendar.NOTE to "Notatki")
    fun calShows(st: Style, kind: String): Boolean { val i = CAL_KINDS.indexOfFirst { it.first == kind }; return i < 0 || st.calHide and (1 shl i) == 0 }
    /** Źródła [SC_RESULTS]: puste – obserwowane, `l:` + liga, `t:` + [ScoreData.teamArg]. */
    const val SC_LEAGUE = "l:"; const val SC_TEAM_PREFIX = "t:"
    val SPORT_TYPES = setOf(SPORT, SPORT_LIVE, SPORT_NEXT)
    val SCORE_TYPES = setOf(SC_RESULTS, SC_TABLE, SC_ROUND, SC_TEAM)
    /** Sekcje jednoblokowe (tabela, kalendarz): bez wyboru układu i proporcji. */
    fun isBlock(type: String) = type == SC_TABLE || type == CALENDAR
    /** (Tryb Edycji) Własna grupa aplikacji (np. „Gry”, „Streaming”) i własny rząd skrótów / widżetów systemu. */
    const val APP_GROUP = "appgroup"; const val SHORTCUTS = "shortcuts"
    /**
     * (Po 7.45) Widżety: większe karty z treścią na żywo (zegar cyfrowy i analogowy, kartka z datą, pogoda, teraz gra w STube,
     * teraz w TV, stan urządzenia, sieć, najbliższe wydarzenie) – elementy w [Section.items] ([WIDGET_ITEMS]), styl kart [Style.widget].
     */
    const val WIDGETS = "widgets"
    const val W_CLOCK = "clock"; const val W_ACLOCK = "aclock"; const val W_DATE = "date"; const val W_WEATHER = "weather"; const val W_MUSIC = "music"
    const val W_TV = "tv"; const val W_DEVICE = "device"; const val W_NET = "net"; const val W_NEXT = "next"
    val WIDGET_ITEMS = listOf(W_CLOCK to "Zegar cyfrowy", W_ACLOCK to "Zegar analogowy", W_DATE to "Kartka z datą", W_WEATHER to "Pogoda",
        W_MUSIC to "Teraz gra w STube", W_TV to "Teraz w TV (ostatni kanał)", W_DEVICE to "Stan urządzenia (RAM i pamięć)", W_NET to "Sieć i adres IP",
        W_NEXT to "Najbliższe wydarzenie z kalendarza")
    val WIDGET_DEFAULT = listOf(W_CLOCK, W_WEATHER, W_MUSIC, W_DEVICE)
    fun widgetLabel(key: String) = WIDGET_ITEMS.firstOrNull { it.first == key }?.second ?: key
    const val WL_GLASS = 0; const val WL_MINIMAL = 1; const val WL_NEON = 2; const val WL_GRADIENT = 3; const val WL_ACCENT = 4; const val WL_OUTLINE = 5; const val WL_PAPER = 6
    val WIDGET_LOOKS = listOf("Szklana karta", "Minimalistyczny (sam tekst)", "Neon (świecąca ramka)", "Gradient kolorowy", "Pełny kolor akcentu", "Obrys", "Jasna kartka")
    /** Wygląd przycisków „Szybkich akcji”. */
    const val BTN_CARDS = 0; const val BTN_ROUND = 1; const val BTN_PILL = 2; const val BTN_SQUARE = 3; const val BTN_COLOR = 4; const val BTN_NEON = 5
    val BUTTON_LOOKS = listOf("Karty z opisem", "Okrągłe ikony", "Pigułki z ikoną", "Duże kwadratowe przyciski", "Kolorowe kafelki", "Neonowe przyciski")
    /**
     * (7.42) Sekcja mieszana – kafelki z różnych kategorii układane ręcznie. Elementy w [Section.items] z przedrostkiem rodzaju:
     * [MIX_APP] + identyfikator aplikacji, [MIX_CH] + klucz kanału, [MIX_SYS] + klucz skrótu ([sysItems]), [MIX_YT] – playlista / kanał STube ([ytItem]).
     */
    const val MIX = "mix"
    /** (Po 7.42) Pole wyszukiwania STube / Stremio na pulpicie (po jednej sekcji każdego rodzaju). */
    const val SEARCH_STUBE = "search_stube"; const val SEARCH_STREMIO = "search_stremio"
    val SEARCH_TYPES = setOf(SEARCH_STUBE, SEARCH_STREMIO)
    const val MIX_APP = "a:"; const val MIX_CH = "c:"; const val MIX_SYS = "s:"; const val MIX_YT = "y:"
    /** (po 7.46) Strona internetowa przypięta z przeglądarki ([webItem]) – otwierana pełnoekranowo, bez paska adresu. */
    const val MIX_WEB = "w:"
    const val MIX_TITLE = "Moje kafelki"; const val MIX_MAX = 60

    class YtRef(val id: String, val title: String, val thumb: String)
    /** Kafelek playlisty / kanału STube: identyfikator listy (jak w STube – także `link:`, `channel:`, miks), tytuł i miniatura. */
    fun ytItem(id: String, title: String, thumb: String = ""): String = MIX_YT + listOf(id, title, thumb).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }
    fun ytOf(item: String): YtRef? = if (!item.startsWith(MIX_YT)) null else item.removePrefix(MIX_YT).split('\t').let { p ->
        if (p[0].isBlank()) null else YtRef(p[0], p.getOrElse(1) { "" }.ifBlank { "STube" }, p.getOrElse(2) { "" }) }

    class WebRef(val url: String, val title: String, val ua: Int)
    /** Kafelek strony: adres, tytuł i User-Agent wybrany przy przypinaniu ([pl.iptv.tv.browser.BrowserUa]). */
    fun webItem(url: String, title: String, ua: Int): String = MIX_WEB + listOf(url, title, ua.toString()).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }
    fun webOf(item: String): WebRef? = if (!item.startsWith(MIX_WEB)) null else item.removePrefix(MIX_WEB).split('\t').let { p ->
        if (p[0].isBlank()) null else WebRef(p[0], p.getOrElse(1) { "" }.ifBlank { p[0] }, p.getOrElse(2) { "0" }.toIntOrNull() ?: 0) }

    /** Opis elementu sekcji mieszanej na listach edycji; [app] – nazwa aplikacji po identyfikatorze. */
    fun mixLabel(item: String, app: (String) -> String? = { null }): String {
        val v = item.drop(2)
        return when {
            item.startsWith(MIX_APP) -> "Aplikacja: " + (app(v) ?: v.substringBefore('/'))
            item.startsWith(MIX_CH) -> "Kanał TV: " + (runCatching { Repository.byKey(v)?.name }.getOrNull() ?: v)
            item.startsWith(MIX_SYS) -> sysLabel(v)
            item.startsWith(MIX_YT) -> "STube: " + (ytOf(item)?.title ?: v)
            item.startsWith(MIX_WEB) -> "Strona: " + (webOf(item)?.title ?: v)
            else -> item
        }
    }

    fun mixSections(): List<Section> = sections().filter { it.type == MIX }

    /**
     * Dodaje kafelek do sekcji mieszanej: [sectionId] – wskazana; null – pierwsza istniejąca, a gdy żadnej nie ma – nowa ([MIX_TITLE]);
     * pusty – zawsze nowa. Ukryta sekcja jest pokazywana. null – nie można (limit sekcji / kafelków).
     */
    fun addToMix(item: String, sectionId: String? = null): Section? {
        val s = (if (sectionId == null) mixSections().firstOrNull() else if (sectionId.isEmpty()) null else section(sectionId)?.takeIf { it.type == MIX })
            ?: add(MIX, title = MIX_TITLE) ?: return null
        // ta sama playlista (identyfikator) nie trafia drugi raz – nowsza nazwa / miniatura zastępuje
        val same = ytOf(item)?.id; val sameWeb = webOf(item)?.url
        val rest = s.items.filter { it != item && (same == null || ytOf(it)?.id != same) && (sameWeb == null || webOf(it)?.url != sameWeb) }
        if (rest.size >= MIX_MAX) return null
        store(sections().map { if (it.id == s.id) it.copy(items = rest + item, hidden = false) else it })
        return section(s.id)
    }

    fun setName(id: String, item: String, name: String) = update(id) { val n = name.trim().take(TITLE_MAX); it.copy(names = if (n.isEmpty()) it.names - item else it.names + (item to n)) }

    /** Kopia sekcji (źródło, elementy, wygląd) tuż pod oryginałem; tylko rodzaje z [MULTI]. */
    fun duplicate(id: String): Section? {
        val s = section(id) ?: return null
        if (s.type !in MULTI || sections().size >= MAX) return null
        val cur = sections()
        var nid = s.type; var n = 2
        while (cur.any { it.id == nid }) nid = s.type + "_" + n++
        val copy = s.copy(id = nid)
        val i = cur.indexOfFirst { it.id == id }
        store(cur.take(i + 1) + copy + cur.drop(i + 1))
        return copy
    }

    /** Wygląd sekcji [id] skopiowany do wszystkich pozostałych (każda bierze z niego to, co jej rodzaj obsługuje). */
    fun styleToAll(id: String) { val st = section(id)?.style ?: return; store(sections().map { it.copy(style = st) }) }

    /** Źródła kanałów ([CHANNELS], [NOW], [GUIDE]): ulubione, ostatnio oglądane; inna wartość – nazwa grupy albo `k:` + klucze kanałów. */
    const val SRC_FAV = "fav"; const val SRC_RECENT = "recent"; const val SRC_KEYS = "k:"
    /** Zakładki STube ([STUBE]). */
    const val YT_FOR_YOU = "foryou"; const val YT_SUBS = "subs"; const val YT_MIXES = "mixes"; const val YT_TRENDING = "trending"; const val YT_LINKS = "links"
    /** (7.46) Z historii STube: rozpoczęte filmy, „Do obejrzenia później”, ostatnio oglądane. */
    const val YT_CONTINUE = "continue"; const val YT_LATER = "later"; const val YT_HISTORY = "history"
    val YT_SOURCES = listOf(YT_FOR_YOU to "Dla Ciebie", YT_SUBS to "Subskrypcje", YT_MIXES to "Składanki / Playlisty muzyczne",
        YT_TRENDING to "Na czasie", YT_LINKS to "Zapisane linki", YT_CONTINUE to "Kontynuuj oglądanie", YT_LATER to "Do obejrzenia później", YT_HISTORY to "Ostatnio oglądane")

    // ---- wygląd kart ----
    const val SCALE_DEFAULT = 1
    val SCALES = listOf(0.8f, 1f, 1.25f, 1.5f, 0.62f, 2f)
    val SCALE_LABELS = listOf("Mały (kompaktowy)", "Średni (standardowy)", "Duży (kinowy)", "Bardzo duży", "Bardzo mały", "Ogromny")
    /** Indeksy [SCALES] od najmniejszego (kolejność wyboru w panelu; zapis starszych układów bez zmian). */
    val SCALE_ORDER = listOf(4, 0, 1, 2, 3, 5)
    const val COVER_OFF = 0; const val COVER_FIT = 1; const val COVER_CROP = 2
    val COVER_LABELS = listOf("Standardowy (ikona i podpis)", "Logo na całym kafelku (dopasowane)", "Logo wypełnia kafelek (przycięte)")
    const val SHAPE_ROUND = 0; const val SHAPE_SQUARE = 1; const val SHAPE_SOFT = 2; const val SHAPE_CIRCLE = 3
    val SHAPE_LABELS = listOf("Zaokrąglony", "Prostokątny", "Mocno zaokrąglony", "Koło / kapsuła")
    /** Rodzaje, których kafelki mogą pokazywać samo logo / ikonę na całej powierzchni. */
    fun coverFor(type: String) = type in setOf(FAV, APP_GROUP, APPS, CHANNELS, SYSTEM, SHORTCUTS, MACROS, MIX)
    const val RATIO_AUTO = 0; const val RATIO_16_9 = 1; const val RATIO_1_1 = 2; const val RATIO_2_3 = 3; const val RATIO_PILL = 4
    val RATIO_LABELS = listOf("Domyślne sekcji", "Poziomy baner 16:9", "Kwadrat 1:1", "Pionowy plakat 2:3", "Pigułka (kompaktowy skrót)")
    const val LAYOUT_ROW = 0; const val LAYOUT_GRID = 1
    /** (7.42) „Wszystkie aplikacje” jako pozioma karuzela (dla tej sekcji [LAYOUT_ROW] = siatka z kolumnami z szerokości ekranu – zapis sprzed 7.42). */
    const val LAYOUT_CAROUSEL = 2
    const val HEAD_NORMAL = 0; const val HEAD_BIG = 1; const val HEAD_SMALL = 2; const val HEAD_HIDDEN = 3
    val HEAD_LABELS = listOf("Standardowy", "Duży", "Mały", "Ukryty")
    const val DOT_NONE = 7
    val DOT_LABELS = listOf("Jak w motywie", "Niebieski", "Zielony", "Pomarańczowy", "Fioletowy", "Różowy", "Biały", "Bez znacznika")
    /** Kolory znacznika nagłówka (ARGB) dla [DOT_LABELS] 1–6. */
    val DOT_COLORS = listOf(0L, 0xFF38BDF8, 0xFF34D399, 0xFFFB923C, 0xFFA78BFA, 0xFFF472B6, 0xFFFFFFFF)
    /** Limit kafelków sekcji (0 – bez limitu). */
    val LIMITS = listOf(0, 4, 6, 8, 10, 15, 20, 30)
    val LAYOUT_LABELS = listOf("Pozioma karuzela", "Siatka wielorzędowa")
    const val COLUMNS_MIN = 3; const val COLUMNS_MAX = 7; const val COLUMNS_DEFAULT = 5
    /** Krycie kart w spoczynku (%); karta pod kursorem zawsze w pełni widoczna. */
    val ALPHAS = listOf(100, 85, 70, 55, 40)
    const val GAP_DEFAULT = 1
    val GAPS = listOf(0.5f, 1f, 1.6f, 2.2f)
    val GAP_LABELS = listOf("Ciasne", "Standardowe", "Szerokie", "Bardzo szerokie")
    const val FOCUS_THEME = 0; const val FOCUS_FRAME = 1; const val FOCUS_ZOOM = 2; const val FOCUS_FILL = 3
    val FOCUS_LABELS = listOf("Jak w motywie", "Sama ramka (bez powiększenia)", "Mocne powiększenie", "Podświetlenie bez ramki")
    val DEFAULT_STYLE = Style()

    /** Proporcje dostępne dla rodzaju sekcji (karty informacyjne EPG / sportu mają stały układ treści – tylko rozmiar). */
    fun ratiosFor(type: String): List<Int> = when (type) {
        FAV, APP_GROUP, APPS -> listOf(RATIO_AUTO, RATIO_16_9, RATIO_1_1, RATIO_2_3, RATIO_PILL)
        SYSTEM, SHORTCUTS -> listOf(RATIO_AUTO, RATIO_1_1, RATIO_PILL)
        NOW, GUIDE, SPORT, SPORT_LIVE, SPORT_NEXT, SC_RESULTS, SC_ROUND, SC_TEAM, SC_TABLE, CALENDAR, TV_PRIME, TV_MOVIES -> listOf(RATIO_AUTO)
        else -> listOf(RATIO_AUTO, RATIO_16_9, RATIO_1_1, RATIO_2_3)
    }
    /** Sekcja „Wszystkie aplikacje” jest zawsze siatką – układu nie zmienia, tylko liczbę kolumn. */
    fun layoutFixed(type: String) = type == APPS

    // ---- skróty i widżety systemu ([SYSTEM], [SHORTCUTS]) ----
    const val SYS_NET = "net"; const val SYS_BT = "bt"; const val SYS_DISPLAY = "display"; const val SYS_SOUND = "sound"; const val SYS_APPS = "apps"
    const val SYS_ACCESS = "access"; const val SYS_ANDROID = "android"; const val SYS_DIPTV = "diptv"; const val SYS_RAM = "ram"; const val SYS_DISK = "disk"
    const val SYS_USB = "usb"; const val SYS_CLOCK = "clock"
    /** Wersja aplikacji z przyciskiem „Sprawdź aktualizacje”, pogoda, skrót do karty Ustawień aplikacji (`set:` + numer karty). */
    const val SYS_UPDATE = "update"; const val SYS_WEATHER = "weather"; const val SYS_SET = "set:"
    /** (po 7.46) Galeria z telefonu (Cast) – kafelek w sekcjach skrótów i mieszanych. */
    const val SYS_GALLERY = "gallery"
    /** (po 7.46) Szybki instalator aplikacji („Pobierz aplikacje”). */
    const val SYS_APPSTORE = "appstore"
    /** Wszystkie pozycje do wyboru w sekcjach skrótów: systemowe + karty Ustawień D-iptv Player. */
    fun sysItems(): List<Pair<String, String>> = SYS_ITEMS + pl.iptv.tv.ui.SettingsActivity.TAB_NAMES.mapIndexed { i, n -> (SYS_SET + i) to ("Ustawienia: " + n) }
    fun sysLabel(key: String) = sysItems().firstOrNull { it.first == key }?.second ?: key
    val SYS_ITEMS = listOf(SYS_NET to "Sieć", SYS_BT to "Bluetooth", SYS_DISPLAY to "Obraz i rozdzielczość", SYS_SOUND to "Dźwięk",
        SYS_APPS to "Aplikacje i uprawnienia", SYS_ACCESS to "Ułatwienia dostępu", SYS_ANDROID to "Ustawienia Androida",
        SYS_DIPTV to "Ustawienia D-iptv Player", SYS_RAM to "Monitor RAM (1-Click Boost)", SYS_DISK to "Pamięć urządzenia",
        SYS_USB to "Nośniki USB / SD", SYS_CLOCK to "Zegar i data", SYS_UPDATE to "Aktualizacja aplikacji", SYS_WEATHER to "Pogoda",
        SYS_GALLERY to "Galeria z telefonu (Cast)", SYS_APPSTORE to "Pobierz aplikacje")
    /** Zawartość sekcji „Pamięć i ustawienia systemowe”, gdy użytkownik nie wybrał własnej. */
    val SYS_DEFAULT = listOf(SYS_DISK, SYS_USB, SYS_ANDROID, SYS_DISPLAY, SYS_SOUND, SYS_APPS, SYS_ACCESS, SYS_DIPTV)

    /** Rodzaje, których może być kilka na pulpicie (różne źródła / zawartość). */
    val MULTI = setOf(MIX, WIDGETS, MACROS, CHANNELS, NOW, GUIDE, TOP10, STUBE, APP_GROUP, SHORTCUTS, SPORT_LIVE, SPORT_NEXT, SC_RESULTS, SC_TABLE, SC_ROUND, SC_TEAM, CALENDAR, TV_PRIME, TV_MOVIES)
    /** Rodzaje z parametrem źródła („Konfiguruj źródło”). */
    val CONFIGURABLE = setOf(CHANNELS, NOW, GUIDE, TOP10, STUBE, MACROS, SPORT_LIVE, SPORT_NEXT, SC_RESULTS, SC_TABLE, SC_ROUND, SC_TEAM, CALENDAR, TV_PRIME, TV_MOVIES)
    /** Rodzaje, których źródło trzeba wskazać już przy dodawaniu (liga / drużyna). */
    val SOURCE_REQUIRED = setOf(CHANNELS, NOW, GUIDE, TOP10, STUBE, SC_TABLE, SC_ROUND, SC_TEAM)
    /** Rodzaje z własną listą elementów w [Section.items]. */
    val WITH_ITEMS = setOf(APP_GROUP, SHORTCUTS, SYSTEM, MIX, WIDGETS)
    const val MAX = 24

    /** Kategorie okna „+ Dodaj sekcję”. */
    const val CAT_PLAYER = 0; const val CAT_APPS = 1; const val CAT_SYSTEM = 2; const val CAT_SPORT = 3
    val CATEGORY_LABELS = listOf("Funkcje D-iptv Player", "Aplikacje z systemu", "Funkcje systemowe boksa", "Sport i wyniki")
    val CATEGORY_NOTES = listOf("Kanały, program TV, kalendarz, Top 10, STube, Stremio, kina, szybkie akcje, ustawienia, aktualizacja",
        "Ulubione, wszystkie aplikacje albo własna grupa (np. Gry, Streaming, Narzędzia)",
        "Skróty ustawień, monitor RAM, pamięć i USB, zegar, pogoda",
        "Transmisje na żywo i nadchodzące, wyniki, tabele lig, kolejka, terminarz drużyny")

    /** [key] – pozycja okna dodawania (jeden rodzaj może mieć kilka gotowych wariantów: [preset] elementów i [presetTitle] nagłówka). */
    class Kind(val type: String, val label: String, val note: String, val cat: Int = CAT_PLAYER, val key: String = type,
               val preset: List<String> = emptyList(), val presetTitle: String = "",
               /** (Po 7.45) Wygląd nowej sekcji (np. przyciski okrągłe, widżety neonowe); null – domyślny. */
               val style: Style? = null)
    /** Rodzaje sekcji w oknie „+ Dodaj sekcję” (kolejność okna). */
    val KINDS = listOf(
        Kind(FAV, "Ulubione aplikacje", "Przypięte aplikacje jako banery 16:9", CAT_APPS),
        Kind(APPS, "Wszystkie aplikacje", "Siatka aplikacji urządzenia z filtrami", CAT_APPS),
        Kind(APP_GROUP, "Własna grupa aplikacji", "Wybrane aplikacje w osobnym rzędzie – np. Gry, Streaming, Narzędzia", CAT_APPS),
        Kind(SYSTEM, "Pamięć i ustawienia systemowe", "Pamięć, dysk USB, ustawienia Androida i aplikacji", CAT_SYSTEM),
        Kind(SHORTCUTS, "Skróty ustawień systemu", "Sieć, Bluetooth, Wyświetlacz, Dźwięk, Aplikacje, Ułatwienia dostępu", CAT_SYSTEM, "shortcuts:settings",
            listOf(SYS_NET, SYS_BT, SYS_DISPLAY, SYS_SOUND, SYS_APPS, SYS_ACCESS), "Skróty systemowe"),
        Kind(SHORTCUTS, "Monitor RAM (1-Click Boost)", "Wolna pamięć RAM i zwalnianie jednym kliknięciem", CAT_SYSTEM, "shortcuts:ram", listOf(SYS_RAM), "Pamięć RAM"),
        Kind(SHORTCUTS, "Pamięć wewnętrzna i USB", "Zajętość pamięci urządzenia i podłączonych nośników", CAT_SYSTEM, "shortcuts:disk", listOf(SYS_DISK, SYS_USB), "Pamięć i nośniki"),
        Kind(SHORTCUTS, "Widżet zegara", "Godzina i data na pulpicie", CAT_SYSTEM, "shortcuts:clock", listOf(SYS_CLOCK), "Zegar"),
        Kind(MIX, "Sekcja mieszana (własne kafelki)", "Kafelki z różnych kategorii układane ręcznie: aplikacje, kanały TV, skróty systemu i ustawień, playlisty i kanały STube"),
        Kind(SEARCH_STUBE, "Wyszukiwarka STube", "Pole wyszukiwania z podpowiedziami na żywo i ostatnio szukanymi frazami"),
        Kind(SEARCH_STREMIO, "Wyszukiwarka Stremio", "Pole wyszukiwania filmów i seriali z podpowiedziami na żywo"),
        Kind(CHANNELS, "Kanały TV", "Ulubione, ostatnio oglądane albo wybrana grupa"),
        Kind(NOW, "Co teraz leci w TV", "Bieżące audycje z postępem i następną pozycją"),
        Kind(GUIDE, "Program TV", "Nadchodzące audycje wybranych kanałów"),
        Kind(TV_PRIME, "Dziś wieczorem w TV", "Główne pozycje wieczoru (19:30–22:30) na wybranych kanałach – z przypomnieniem i kalendarzem"),
        Kind(TV_MOVIES, "Filmy w TV", "Filmy z programu TV na najbliższą dobę – trwające i nadchodzące"),
        Kind(RECORDINGS, "Nagrania", "Trwające, zaplanowane i gotowe nagrania – odtwarzanie jednym kliknięciem"),
        Kind(CALENDAR, "Kalendarz", "Trzy dni, tydzień, dwa lub cztery tygodnie, miesiąc albo lista – transmisje z kanałem, mecze obserwowanych, przypomnienia, notatki"),
        Kind(SHORTCUTS, "Aktualizacja aplikacji", "Bieżąca wersja i przycisk „Sprawdź aktualizacje”", CAT_PLAYER, "shortcuts:update", listOf(SYS_UPDATE), "Aktualizacja"),
        Kind(SHORTCUTS, "Skróty ustawień D-iptv Player", "Wybrane karty Ustawień jako kafelki (Listy, Wygląd, Odtwarzanie…)", CAT_PLAYER, "shortcuts:app",
            listOf(SYS_SET + 0, SYS_SET + 1, SYS_SET + 3, SYS_SET + 4, SYS_SET + 8), "Ustawienia aplikacji"),
        Kind(SHORTCUTS, "Galeria z telefonu (Cast)", "Zdjęcia i filmy z telefonów na telewizorze – kod QR, pokaz slajdów", CAT_PLAYER, "shortcuts:gallery",
            listOf(SYS_GALLERY), "Galeria z telefonu"),
        Kind(SHORTCUTS, "Pobierz aplikacje", "Netflix, YouTube / SmartTube, Disney+ i inne – instalacja jednym kliknięciem", CAT_APPS, "shortcuts:appstore",
            listOf(SYS_APPSTORE), "Pobierz aplikacje"),
        Kind(SHORTCUTS, "Pogoda", "Bieżąca pogoda dla miejscowości z Ustawień", CAT_SYSTEM, "shortcuts:weather", listOf(SYS_WEATHER, SYS_CLOCK), "Pogoda i zegar"),
        Kind(SPORT_LIVE, "Sport – transmisje na żywo", "Trwające wydarzenia sportowe z programu TV (kanały do wyboru)", CAT_SPORT),
        Kind(SPORT_NEXT, "Sport – nadchodzące transmisje", "Zaplanowane wydarzenia sportowe z programu TV (kanały do wyboru)", CAT_SPORT),
        Kind(SC_RESULTS, "Wyniki meczów", "Obserwowane ligi i drużyny, wybrana liga albo drużyna – na żywo i ostatnie", CAT_SPORT),
        Kind(SC_TABLE, "Tabela ligi", "Pełna tabela wybranej ligi", CAT_SPORT),
        Kind(SC_ROUND, "Nadchodząca kolejka", "Najbliższe mecze wybranej ligi", CAT_SPORT),
        Kind(SC_TEAM, "Terminarz drużyny", "Ostatnie wyniki i najbliższe mecze wybranej drużyny", CAT_SPORT),
        Kind(TOP10, "Top 10", "Ranking wybranej platformy (TMDB)"),
        Kind(STUBE, "STube", "Dla Ciebie, Subskrypcje, Składanki, Na czasie, Zapisane linki"),
        Kind(ST_CONTINUE, "Stremio – Kontynuuj oglądanie", "Rozpoczęte filmy i seriale z postępem"),
        Kind(ST_LIBRARY, "Stremio – Moja biblioteka / Nowe odcinki", "Tytuły „Do obejrzenia” z oznaczeniem nowych odcinków"),
        Kind(CINEMA, "Obecnie w kinach / Premiery", "Repertuar kin z TMDB"),
        Kind(OTT_PORTALS, "Telewizja internetowa (portale OTT)", "CANAL+ Online, Polsat Box Go, Player, operatorzy – logo i status sesji"),
        Kind(MACROS, "Szybkie akcje D-iptv Player", "Ostatni kanał, tryb muzyczny STube, ostatnie wideo, wybrane kanały"),
        Kind(WIDGETS, "Widżety", "Zegar, pogoda, teraz gra, stan urządzenia – większe karty z treścią na żywo w wybranym stylu", CAT_SYSTEM),
        Kind(WIDGETS, "Widżet: zegar analogowy i data", "Duży zegar ze wskazówkami i kartka z kalendarza", CAT_SYSTEM, "widgets:clock", listOf(W_ACLOCK, W_DATE, W_WEATHER), "Zegar i data", Style(widget = WL_NEON)),
        Kind(WIDGETS, "Widżet: teraz gra", "Bieżący utwór STube i audycja ostatniego kanału z postępem", CAT_PLAYER, "widgets:now", listOf(W_MUSIC, W_TV), "Teraz gra", Style(widget = WL_GRADIENT)),
        Kind(WIDGETS, "Widżet: stan urządzenia", "Pierścienie RAM i pamięci, sieć i adres IP", CAT_SYSTEM, "widgets:device", listOf(W_DEVICE, W_NET), "Urządzenie", Style(widget = WL_OUTLINE)),
        Kind(MACROS, "Przyciski szybkich akcji", "Szukaj, przypomnienia, nagrania, losowy kanał, zwolnij RAM, uśpij – okrągłe przyciski", CAT_PLAYER, "macros:buttons",
            listOf("search", "reminders", "random", "recordings", "boost", "sleep").map { "m:" + it }, "Przyciski", Style(btn = BTN_ROUND)),
    )
    fun kind(type: String) = KINDS.firstOrNull { it.type == type }

    val DEFAULT = listOf(Section(FAV, FAV), Section(APPS, APPS), Section(SYSTEM, SYSTEM))

    /** Rośnie przy każdej zmianie układu (ekran przebudowuje listę). */
    @Volatile var version = 0; private set
    private val flow = MutableStateFlow(0)
    /** Synchronizacja na żywo: numer zmiany układu / paska nawigacji – zbierany przez pulpit ([collectAsState]) i paski zakładek. */
    val changes: StateFlow<Int> get() = flow
    private fun bump() { version++; flow.value = version }

    private var cache: List<Section>? = null

    private fun styleJson(s: Style) = JSONObject().put("sc", s.scale).put("r", s.ratio).put("l", s.layout).put("c", s.columns)
        .put("lb", s.labels).put("al", s.alpha).put("g", s.gap).put("f", s.focus).put("cv", s.cover).put("sh", s.shape).put("hd", s.head).put("dt", s.dot).put("mx", s.max)
        .apply { if (s.cal != CAL_TILES) put("cl", s.cal); if (s.calInfo != CAL_INFO_AUTO) put("ci", s.calInfo); if (s.calHide != 0) put("ck", s.calHide); if (s.widget != WL_GLASS) put("wg", s.widget); if (s.btn != BTN_CARDS) put("bt", s.btn) }

    private fun styleOf(o: JSONObject?): Style = if (o == null) DEFAULT_STYLE else Style(
        o.optInt("sc", SCALE_DEFAULT).coerceIn(0, SCALES.size - 1), o.optInt("r", RATIO_AUTO).coerceIn(0, RATIO_LABELS.size - 1),
        o.optInt("l", LAYOUT_ROW).coerceIn(0, 2), o.optInt("c", COLUMNS_DEFAULT).coerceIn(COLUMNS_MIN, COLUMNS_MAX), o.optBoolean("lb", true),
        o.optInt("al", 0).coerceIn(0, ALPHAS.size - 1), o.optInt("g", GAP_DEFAULT).coerceIn(0, GAPS.size - 1), o.optInt("f", FOCUS_THEME).coerceIn(0, FOCUS_LABELS.size - 1),
        o.optInt("cv", COVER_OFF).coerceIn(0, COVER_LABELS.size - 1), o.optInt("sh", SHAPE_ROUND).coerceIn(0, SHAPE_LABELS.size - 1),
        o.optInt("hd", HEAD_NORMAL).coerceIn(0, HEAD_LABELS.size - 1), o.optInt("dt", 0).coerceIn(0, DOT_LABELS.size - 1), o.optInt("mx", 0).let { if (it in LIMITS) it else 0 },
        o.optInt("cl", CAL_TILES).coerceIn(0, CAL_LOOKS.size - 1), o.optInt("ci", CAL_INFO_AUTO).coerceIn(0, CAL_INFO_LABELS.size - 1), o.optInt("ck", 0).coerceIn(0, (1 shl CAL_KINDS.size) - 1),
        o.optInt("wg", WL_GLASS).coerceIn(0, WIDGET_LOOKS.size - 1), o.optInt("bt", BTN_CARDS).coerceIn(0, BUTTON_LOOKS.size - 1))

    private fun sectionJson(s: Section) = JSONObject().put("id", s.id).put("t", s.type).put("a", s.arg).apply {
        if (s.hidden) put("h", true)
        if (s.title.isNotBlank()) put("n", s.title)
        if (s.items.isNotEmpty()) put("i", JSONArray(s.items))
        if (!s.style.isDefault) put("s", styleJson(s.style))
        if (s.names.isNotEmpty()) put("nm", JSONObject().apply { s.names.forEach { (k, v) -> put(k, v) } })
        if (s.tabs.size >= 2) put("tb", JSONArray(s.tabs))
        if (s.looks.isNotEmpty()) put("il", JSONObject().apply { s.looks.forEach { (k, v) -> put(k, JSONArray(listOf(v.size, v.ratio, v.shape, v.look))) } })
    }

    private fun decodeArray(a: JSONArray): List<Section> = (0 until a.length()).flatMap { i ->
        val o = a.optJSONObject(i) ?: return@flatMap emptyList()
        val type = o.optString("t")
        val id = o.optString("id").ifBlank { type }
        val s = Section(id, type, o.optString("a"), o.optBoolean("h", false), o.optString("n"),
            o.optJSONArray("i")?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() } } ?: emptyList(), styleOf(o.optJSONObject("s")),
            o.optJSONObject("nm")?.let { n -> n.keys().asSequence().associateWith { n.optString(it) }.filterValues { it.isNotBlank() } } ?: emptyMap(),
            o.optJSONArray("tb")?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.distinct() }?.takeIf { it.size >= 2 && type in TABBED } ?: emptyList(),
            o.optJSONObject("il")?.let { il -> il.keys().asSequence().mapNotNull { k -> il.optJSONArray(k)?.let { v ->
                k to ItemLook(v.optInt(0, -1).coerceIn(-1, ITEM_SIZES.size - 1), v.optInt(1, -1).coerceIn(-1, ITEM_RATIOS.size - 1),
                    v.optInt(2, -1).coerceIn(-1, SHAPE_LABELS.size - 1), v.optInt(3, -1).coerceIn(-1, WIDGET_LOOKS.size - 1)) } }.filter { !it.second.isDefault }.toMap() } ?: emptyMap())
        when {
            // dawna wspólna sekcja sportu → dwie osobne (ten sam wygląd i widoczność; własny nagłówek zostaje przy „na żywo”)
            type == SPORT -> listOf(s.copy(type = SPORT_LIVE), s.copy(id = id + "_next", type = SPORT_NEXT, title = ""))
            kind(type) == null -> emptyList()
            else -> listOf(s)
        }
    }.distinctBy { it.id }

    fun decode(json: String): List<Section> = runCatching { decodeArray(JSONArray(json)) }.getOrDefault(emptyList())

    fun encode(l: List<Section>): String = JSONArray().apply { l.forEach { put(sectionJson(it)) } }.toString()

    @Synchronized fun sections(): List<Section> {
        cache?.let { return it }
        val saved = runCatching { Prefs.startLayout }.getOrDefault("")
        val l = if (saved.isBlank()) DEFAULT else decode(saved)
        cache = l
        return l
    }

    /** Sekcje pokazywane na pulpicie (bez ukrytych). */
    fun visible(): List<Section> = sections().filter { !it.hidden }
    fun section(id: String) = sections().firstOrNull { it.id == id }

    @Synchronized private fun store(l: List<Section>) {
        val list = l.take(MAX)
        cache = list
        runCatching { Prefs.startLayout = encode(list) }
        bump()
    }

    private fun update(id: String, f: (Section) -> Section) { store(sections().map { if (it.id == id) f(it) else it }) }

    fun has(type: String) = sections().any { it.type == type }
    /** Rodzaj można jeszcze dodać (pojedyncze – tylko gdy go nie ma; limit sekcji). */
    fun canAdd(type: String) = sections().size < MAX && (type in MULTI || !has(type))

    /** Nowa sekcja na końcu; null – nie można (już jest / limit). */
    fun add(type: String, arg: String = "", items: List<String> = emptyList(), title: String = ""): Section? {
        if (kind(type) == null || !canAdd(type)) return null
        val cur = sections()
        var id = type; var n = 2
        while (cur.any { it.id == id }) id = type + "_" + n++
        val s = Section(id, type, arg, items = items, title = title)
        store(cur + s)
        return s
    }

    fun remove(id: String) { store(sections().filter { it.id != id }) }

    /** Przesunięcie o [delta] pozycji (przycinane do krańców); false – bez zmiany. */
    fun move(id: String, delta: Int): Boolean {
        val l = sections().toMutableList()
        val i = l.indexOfFirst { it.id == id }
        if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1)
        if (j == i) return false
        l.add(j, l.removeAt(i))
        store(l)
        return true
    }

    /** Źródło sekcji; w sekcji z zakładkami zmienia źródło aktywnej zakładki. */
    fun setArg(id: String, arg: String) = update(id) { s ->
        if (s.tabs.isEmpty()) s.copy(arg = arg) else s.copy(arg = arg, tabs = s.tabs.map { if (it == s.arg) arg else it }.distinct().let { if (it.size >= 2) it else emptyList() })
    }

    // ---------------- zakładki sekcji (Po 7.43) ----------------

    /** Rodzaje sekcji, które mogą mieć kilka źródeł jako zakładki (pigułki pod nagłówkiem sekcji). */
    val TABBED get() = setOf(CHANNELS, NOW, GUIDE, TOP10, STUBE, SPORT_LIVE, SPORT_NEXT, SC_RESULTS, SC_TABLE, SC_ROUND, SC_TEAM, TV_PRIME, TV_MOVIES)
    const val TAB_MAX = 8
    /** Zakładki sekcji w kolejności; pusta lista – sekcja ma jedno źródło. */
    fun tabsOf(s: Section): List<String> = if (s.type in TABBED && s.tabs.size >= 2) s.tabs else emptyList()
    /** Nowa zakładka [arg] na końcu (dotychczasowe źródło zostaje pierwszą); false – już jest / limit / rodzaj bez zakładek. */
    fun addSectionTab(id: String, arg: String): Boolean {
        val s = section(id) ?: return false
        val cur = s.tabs.ifEmpty { listOf(s.arg) }
        if (s.type !in TABBED || arg in cur || cur.size >= TAB_MAX) return false
        update(id) { it.copy(tabs = cur + arg) }
        return true
    }
    /** Usuwa zakładkę; aktywna → pierwsza z pozostałych; ostatnia zostaje jako zwykłe źródło sekcji. */
    fun removeSectionTab(id: String, arg: String) = update(id) { s ->
        val left = s.tabs.filter { it != arg }
        if (left.size == s.tabs.size || left.isEmpty()) s
        else s.copy(arg = if (s.arg == arg) left.first() else s.arg, tabs = if (left.size >= 2) left else emptyList())
    }
    fun moveSectionTab(id: String, arg: String, delta: Int) = update(id) { s ->
        val i = s.tabs.indexOf(arg); val j = (i + delta).coerceIn(0, s.tabs.size - 1)
        if (i < 0 || i == j) s else s.copy(tabs = s.tabs.toMutableList().apply { add(j, removeAt(i)) })
    }
    /** Aktywna zakładka (zapamiętywana – sekcja po powrocie pokazuje ostatnio wybraną). */
    fun selectSectionTab(id: String, arg: String) = update(id) { s -> if (arg in s.tabs && s.arg != arg) s.copy(arg = arg) else s }
    /** Ukrycie sekcji bez utraty konfiguracji (źródło, elementy, wygląd zostają). */
    fun setHidden(id: String, hidden: Boolean) = update(id) { it.copy(hidden = hidden) }
    /** Własny nagłówek; pusty – nazwa domyślna rodzaju. */
    fun setTitle(id: String, title: String) = update(id) { it.copy(title = title.trim().take(TITLE_MAX)) }
    fun setItems(id: String, items: List<String>) = update(id) { s -> items.distinct().let { l -> s.copy(items = l, names = s.names.filterKeys { it in l }) } }
    fun setStyle(id: String, f: (Style) -> Style) = update(id) { it.copy(style = f(it.style)) }

    /** Tylko lista sekcji – układ domyślny (pasek nawigacji i przypięte aplikacje bez zmian). */
    fun reset() { store(DEFAULT) }
    /** „Przywróć układ domyślny”: sekcje i pasek nawigacji (przypięte aplikacje zostają). */
    fun resetAll() {
        runCatching { Prefs.startNavOrder = ""; Prefs.startNavHidden = ""; Prefs.startNavListsShown = false; Prefs.startBarHidden = false; Prefs.startBar = ""; Prefs.startBarLook = 0; Prefs.startBarClock = true }
        store(DEFAULT)
    }

    /** Klucze kanałów ze źródła `k:a,b,c`. */
    fun keysOf(arg: String): List<String> = if (!arg.startsWith(SRC_KEYS)) emptyList() else arg.removePrefix(SRC_KEYS).split('\n').filter { it.isNotBlank() }
    fun keysArg(keys: List<String>) = SRC_KEYS + keys.joinToString("\n")

    // ---- elementy wewnątrz sekcji (kolejność, usuwanie) ----

    /** Sekcja ma listę elementów, którą użytkownik układa sam (aplikacje, skróty, wybrane kanały). */
    fun hasOwnItems(s: Section) = s.type !in SCORE_TYPES && s.type != CALENDAR && s.type != TOP10 && s.type != STUBE && hasOwn(s)
    private fun hasOwn(s: Section) = s.type == FAV || s.type in WITH_ITEMS || s.arg.startsWith(SRC_KEYS) || s.type == MACROS

    // ---- „Szybkie akcje” ([MACROS]) – lista elementów jak w innych sekcjach ----
    const val MACRO_ACT = "m:"; const val MACRO_CH = "c:"
    /** Akcje do wyboru: identyfikator → nazwa. */
    val MACRO_ITEMS = listOf("last" to "Ostatni kanał", "fav" to "Ulubione kanały", "music" to "Tryb muzyczny STube", "video" to "Ostatnie wideo",
        "resume" to "Wznów film / serial", "guide" to "Program TV", "live" to "Telewizja na żywo", "stube" to "STube", "stremio" to "Stremio",
        "epgsearch" to "Szukaj w programie TV", "apps" to "Wszystkie aplikacje", "settings" to "Ustawienia D-iptv Player",
        "search" to "Szukaj wszędzie", "reminders" to "Przypomnienia", "recordings" to "Nagrania", "editor" to "Edytor listy kanałów", "vod" to "VOD z listy",
        "random" to "Losowy kanał", "boost" to "Zwolnij pamięć RAM", "sleep" to "Uśpij urządzenie", "wifi" to "Wi-Fi", "bt" to "Bluetooth",
        "update" to "Sprawdź aktualizacje", "editstart" to "Edytuj pulpit",
        "inputs" to "Wejście TV (HDMI)", "hdmi" to "Następne wejście HDMI", "browser" to "Przeglądarka", "files" to "Pliki (eksplorator)",
        "gallery" to "Galeria z telefonu (Cast)", "appstore" to "Pobierz aplikacje")
    /** Akcje sekcji bez własnego wyboru (jak przed wprowadzeniem listy). */
    val MACRO_DEFAULT = listOf("last", "fav", "music", "video", "resume", "guide")
    fun macroLabel(item: String, channel: (String) -> String? = { null }): String = when {
        item.startsWith(MACRO_ACT) -> MACRO_ITEMS.firstOrNull { it.first == item.removePrefix(MACRO_ACT) }?.second ?: item
        item.startsWith(MACRO_CH) -> channel(item.removePrefix(MACRO_CH)) ?: item.removePrefix(MACRO_CH)
        else -> item
    }
    /**
     * Elementy „Szybkich akcji”: własna lista ([Section.items]) albo – dopóki użytkownik jej nie zmienił – dawny stały zestaw
     * (ostatni kanał, kanały wskazane w źródle, pozostałe akcje domyślne).
     */
    fun macroItems(s: Section): List<String> = s.items.ifEmpty {
        listOf(MACRO_ACT + "last") + keysOf(s.arg).map { MACRO_CH + it } + MACRO_DEFAULT.drop(1).map { MACRO_ACT + it }
    }

    /** Elementy sekcji w kolejności wyświetlania (identyfikatory aplikacji / klucze skrótów / klucze kanałów). */
    fun itemsOf(s: Section): List<String> = when {
        s.type == MACROS -> macroItems(s)
        s.type == FAV -> pinned()
        s.type == SYSTEM -> s.items.ifEmpty { SYS_DEFAULT }
        s.type == WIDGETS -> s.items.ifEmpty { WIDGET_DEFAULT }
        s.type in WITH_ITEMS -> s.items
        else -> keysOf(s.arg)
    }

    private fun putItems(s: Section, l: List<String>) {
        when {
            s.type == FAV -> setPinned(l)
            s.type in WITH_ITEMS || s.type == MACROS -> setItems(s.id, l)
            else -> setArg(s.id, keysArg(l))
        }
    }

    /** Przesunięcie elementu [key] o [delta] (lewo / prawo w karuzeli, wcześniej / dalej w siatce); false – bez zmiany. */
    fun moveItem(id: String, key: String, delta: Int): Boolean {
        val s = section(id) ?: return false
        val l = itemsOf(s).toMutableList()
        val i = l.indexOf(key); if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1); if (j == i) return false
        l.add(j, l.removeAt(i))
        putItems(s, l)
        return true
    }

    fun removeItem(id: String, key: String) { val s = section(id) ?: return; putItems(s, itemsOf(s) - key) }

    // ---- przypięte aplikacje (rząd „Ulubione aplikacje”) ----

    fun pinned(): List<String> = runCatching { Prefs.startPinned }.getOrDefault(emptyList())
    fun isPinned(id: String) = id in pinned()
    fun pin(id: String) { if (!isPinned(id)) { Prefs.startPinned = pinned() + id; bump() } }
    fun unpin(id: String) { Prefs.startPinned = pinned() - id; bump() }
    /** Cała lista naraz (okno „Dodaj aplikację”, pierwsze uruchomienie pulpitu). */
    fun setPinned(ids: List<String>) { Prefs.startPinned = ids.distinct(); bump() }
    fun movePinned(id: String, delta: Int): Boolean {
        val l = pinned().toMutableList()
        val i = l.indexOf(id); if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1); if (j == i) return false
        l.add(j, l.removeAt(i)); Prefs.startPinned = l; bump()
        return true
    }

    // ---- pasek nawigacji (lewy pasek Nowoczesnego, górne zakładki Nowoczesnego v2) ----

    const val TAB_HOME = "home"; const val TAB_LIVE = "live"; const val TAB_STUBE = "stube"; const val TAB_STREMIO = "stremio"; const val TAB_VOD = "vod"
    /** (po 7.46) „Moje playlisty” – domyślnie ukryta (włączana w edycji pulpitu → Pasek nawigacji). */
    const val TAB_LISTS = "lists"
    val TABS = listOf(TAB_HOME, TAB_LIVE, TAB_STUBE, TAB_STREMIO, TAB_VOD, TAB_LISTS)
    val TAB_LABELS = mapOf(TAB_HOME to "Start", TAB_LIVE to "Telewizja", TAB_STUBE to "STube", TAB_STREMIO to "Stremio", TAB_VOD to "VOD", TAB_LISTS to "Moje playlisty")

    private fun csv(s: String) = s.split(',').map { it.trim() }.filter { it in TABS }.distinct()

    /** Wszystkie zakładki w kolejności użytkownika (nowe / brakujące na końcu). */
    fun navOrder(): List<String> { val saved = csv(runCatching { Prefs.startNavOrder }.getOrDefault("")); return saved + TABS.filter { it !in saved } }
    /** Ukryte zakładki; „Start” nie da się ukryć. */
    fun navHidden(): Set<String> {
        val h = csv(runCatching { Prefs.startNavHidden }.getOrDefault("")).filter { it != TAB_HOME }.toMutableSet()
        if (!runCatching { Prefs.startNavListsShown }.getOrDefault(false)) h += TAB_LISTS
        return h
    }
    /** Zakładki pokazywane na pasku, w kolejności. */
    fun navVisible(): List<String> { val h = navHidden(); return navOrder().filter { it !in h } }

    fun moveTab(id: String, delta: Int): Boolean {
        val l = navOrder().toMutableList()
        val i = l.indexOf(id); if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1); if (j == i) return false
        l.add(j, l.removeAt(i))
        Prefs.startNavOrder = l.joinToString(",")
        bump()
        return true
    }

    fun setTabHidden(id: String, hidden: Boolean) {
        if (id == TAB_HOME || id !in TABS) return
        val h = navHidden().toMutableSet()
        if (hidden) h += id else h -= id
        if (id == TAB_LISTS) Prefs.startNavListsShown = !hidden
        h -= TAB_LISTS
        Prefs.startNavHidden = h.joinToString(",")
        bump()
    }

    // ---- górny pasek pulpitu (pigułki stanu i skrótów) ----

    const val BAR_NET = "net"; const val BAR_BT = "bt"; const val BAR_RAM = "ram"; const val BAR_POWER = "power"; const val BAR_EDIT = "edit"
    const val BAR_WEATHER = "weather"; const val BAR_UPDATE = "update"; const val BAR_SETTINGS = "settings"; const val BAR_SEARCH = "search"
    const val BAR_GUIDE = "guide"; const val BAR_REMINDERS = "reminders"; const val BAR_APPS = "apps"; const val BAR_DISK = "disk"; const val BAR_SCORES = "scores"
    /** (po 7.46) Wejście telewizora (HDMI) – lista wejść / przełączenie. */
    const val BAR_INPUTS = "inputs"
    const val BAR_BROWSER = "browser"
    /** (po 7.46) Eksplorator plików. */
    const val BAR_FILES = "files"
    /** (po 7.46) Galeria z telefonu (zdjęcia i filmy na telewizor). */
    const val BAR_GALLERY = "gallery"
    const val BAR_APPSTORE = "appstore"
    val BAR_ITEMS = listOf(BAR_NET to "Sieć", BAR_BT to "Bluetooth", BAR_RAM to "Pamięć RAM (zwalnianie)", BAR_POWER to "Zasilanie", BAR_EDIT to "Edytuj pulpit",
        BAR_WEATHER to "Pogoda", BAR_UPDATE to "Aktualizacja aplikacji", BAR_SETTINGS to "Ustawienia", BAR_SEARCH to "Szukaj", BAR_GUIDE to "Program TV",
        BAR_REMINDERS to "Przypomnienia", BAR_APPS to "Wszystkie aplikacje", BAR_DISK to "Pamięć urządzenia", BAR_SCORES to "Wyniki na żywo", BAR_INPUTS to "Wejście TV (HDMI)", BAR_BROWSER to "Przeglądarka", BAR_FILES to "Pliki", BAR_GALLERY to "Galeria z telefonu (Cast)", BAR_APPSTORE to "Pobierz aplikacje")
    val BAR_DEFAULT = listOf(BAR_NET, BAR_BT, BAR_RAM, BAR_POWER, BAR_EDIT)
    const val BAR_MAX = 9
    val BAR_LOOKS = listOf("Ikona i podpis", "Same ikony", "Duże pigułki")
    fun barLabel(id: String) = BAR_ITEMS.firstOrNull { it.first == id }?.second ?: id

    /** Pigułki górnego paska w kolejności; „Edytuj pulpit” jest zawsze (inaczej nie dałoby się wrócić do edycji z pilota). */
    fun bar(): List<String> {
        val known = BAR_ITEMS.map { it.first }
        val saved = runCatching { Prefs.startBar }.getOrDefault("").split(',').map { it.trim() }.filter { it in known }.distinct()
        val l = if (saved.isEmpty()) BAR_DEFAULT else saved
        return (if (BAR_EDIT in l) l else l + BAR_EDIT).take(BAR_MAX)
    }
    fun setBar(l: List<String>) { Prefs.startBar = l.distinct().joinToString(","); bump() }
    fun moveBar(id: String, delta: Int): Boolean {
        val l = bar().toMutableList()
        val i = l.indexOf(id); if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1); if (j == i) return false
        l.add(j, l.removeAt(i)); setBar(l); return true
    }
    fun removeBar(id: String) { if (id != BAR_EDIT) setBar(bar() - id) }
    var barLook: Int get() = runCatching { Prefs.startBarLook }.getOrDefault(0).coerceIn(0, BAR_LOOKS.size - 1); set(v) { Prefs.startBarLook = v; bump() }
    var barClock: Boolean get() = runCatching { Prefs.startBarClock }.getOrDefault(true); set(v) { Prefs.startBarClock = v; bump() }
    /** (po 7.46) Górny pasek pulpitu ukryty (edycja pulpitu – MENU / przytrzymanie OK na kafelku → „Edytuj pulpit”). */
    var barHidden: Boolean get() = runCatching { Prefs.startBarHidden }.getOrDefault(false); set(v) { Prefs.startBarHidden = v; bump() }

    // ---- kopia konfiguracji (Backup JSON) ----

    const val EXPORT_FORMAT = "d-iptv-start"; const val EXPORT_VERSION = 1; const val EXPORT_FILE = "d-iptv-pulpit.json"
    const val TITLE_MAX = 40

    /** Cała konfiguracja pulpitu: sekcje (ze stylem, elementami, widocznością), przypięte aplikacje, pasek nawigacji. */
    fun exportJson(): String = JSONObject().put("format", EXPORT_FORMAT).put("v", EXPORT_VERSION)
        .put("sections", JSONArray().apply { sections().forEach { put(sectionJson(it)) } })
        .put("pinned", JSONArray(pinned())).put("nav", JSONArray(navOrder())).put("navHidden", JSONArray(navHidden().toList()))
        .put("bar", JSONArray(bar())).put("barLook", barLook).put("barClock", barClock).put("barHidden", barHidden).toString(2)

    /** Wczytanie kopii; false – tekst nie jest kopią pulpitu (nic nie zmienione). Nieznane rodzaje sekcji są pomijane. */
    fun importJson(text: String): Boolean {
        val o = runCatching { JSONObject(text.trim()) }.getOrNull() ?: return false
        if (o.optString("format") != EXPORT_FORMAT) return false
        val secs = o.optJSONArray("sections")?.let { runCatching { decodeArray(it) }.getOrNull() } ?: return false
        if (secs.isEmpty()) return false
        fun strings(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }
        runCatching {
            strings("pinned")?.let { Prefs.startPinned = it.distinct() }
            strings("nav")?.let { Prefs.startNavOrder = it.filter { t -> t in TABS }.joinToString(",") }
            strings("navHidden")?.let { Prefs.startNavHidden = it.filter { t -> t in TABS && t != TAB_HOME && t != TAB_LISTS }.joinToString(","); Prefs.startNavListsShown = TAB_LISTS !in it }
            strings("bar")?.let { Prefs.startBar = it.joinToString(",") }
            if (o.has("barLook")) Prefs.startBarLook = o.optInt("barLook"); if (o.has("barClock")) Prefs.startBarClock = o.optBoolean("barClock", true); if (o.has("barHidden")) Prefs.startBarHidden = o.optBoolean("barHidden", false)
        }
        store(secs)
        return true
    }

    fun resetForTest() { synchronized(this) { cache = null }; bump() }
}
