package pl.iptv.tv.remote

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.data.Channel
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartActions
import pl.iptv.tv.data.StartLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * (Po 7.45) Zdalne sterowanie z D-iptv Admin („Moje urządzenia”): ustawienia z katalogu ([SETTINGS]), pulpit Start
 * (sekcje – dodawanie, kolejność, widoczność, nazwa, wygląd, źródło; kopia całego pulpitu), lista kanałów z wyszukiwaniem,
 * włączenie kanału Live TV z diagnostyką ([RemoteDiag]) i zatrzymanie.
 *
 * Polecenia przychodzą przez przekaźnik ([RemoteRelay]) z PIN-em urządzenia, odpowiedź („result” z tym samym `rid`) wraca do
 * skrzynki administratora. Katalog ustawień jest po stronie urządzenia – nowe ustawienia nie wymagają nowej wersji Admina.
 * Zmiany wymagające interfejsu (motyw, język, pulpit) wykonywane są na wątku głównym ([onMain]).
 */
object RemoteControl {
    /** Wersja protokołu (w raporcie stanu – `rc`). */
    const val VERSION = 1
    const val CHANNELS_MAX = 200

    // ---------------- katalog ustawień ----------------

    const val K_BOOL = "b"; const val K_CHOICE = "c"; const val K_TEXT = "t"

    class Spec(val key: String, val group: String, val title: String, val kind: String, val labels: List<String> = emptyList(),
               val note: String = "", val get: () -> Any, val set: (Any) -> Unit)

    private fun bool(key: String, group: String, title: String, note: String = "", get: () -> Boolean, set: (Boolean) -> Unit) =
        Spec(key, group, title, K_BOOL, note = note, get = get, set = { v -> set(v as Boolean) })

    /** Wybór z listy: przechowywana wartość [values] pod indeksem etykiety. */
    private fun <T> choice(key: String, group: String, title: String, labels: List<String>, values: List<T>, note: String = "",
                           get: () -> T, set: (T) -> Unit) =
        Spec(key, group, title, K_CHOICE, labels, note, get = { values.indexOf(get()) }, set = { v -> values.getOrNull(v as Int)?.let(set) })

    private fun indexed(key: String, group: String, title: String, labels: List<String>, note: String = "", get: () -> Int, set: (Int) -> Unit) =
        choice(key, group, title, labels, labels.indices.toList(), note, get, set)

    const val G_START = "Start i działanie"; const val G_LOOK = "Wygląd"; const val G_PLAY = "Odtwarzanie Live TV"
    const val G_EPG = "Program TV"; const val G_MEDIA = "STube i Stremio"; const val G_SYSTEM = "System"

    val SETTINGS: List<Spec> by lazy { listOf(
        indexed("start_action", G_START, "Po włączeniu aplikacji", StartActions.LABELS, get = { Prefs.startAction }, set = { Prefs.startAction = it }),
        bool("boot_start", G_START, "Uruchamiaj po włączeniu urządzenia", get = { Prefs.bootStart }, set = { Prefs.bootStart = it }),
        bool("modern_home", G_START, "Pulpit (ekran główny) przy starcie", get = { Prefs.modernHome }, set = { Prefs.modernHome = it }),
        bool("home_again", G_START, pl.iptv.tv.ui.HomeAgain.TITLE, get = { Prefs.homeAgainStart }, set = { Prefs.homeAgainStart = it }),
        bool("update_auto", G_START, "Automatyczne sprawdzanie aktualizacji", get = { Prefs.updateAuto }, set = { Prefs.updateAuto = it }),
        choice("theme", G_LOOK, "Motyw", listOf("Nowoczesny", pl.iptv.tv.ui.ModernV2.NAME), listOf(pl.iptv.tv.ui.ModernTheme.ID, pl.iptv.tv.ui.ModernV2.ID),
            get = { Prefs.theme }, set = { id -> onMain { pl.iptv.tv.ui.Ui.applyPreset(id); pl.iptv.tv.ui.Ui.changed() } }),
        choice("language", G_LOOK, "Język", listOf("Polski", "English"), listOf("pl", "en"),
            get = { Prefs.language }, set = { l -> onMain { pl.iptv.tv.ui.I18n.setLanguage(app(), l) } }),
        indexed("ui_perf", G_LOOK, pl.iptv.tv.ui.DevicePerformanceProfile.TITLE, pl.iptv.tv.ui.DevicePerformanceProfile.MODE_LABELS,
            get = { Prefs.uiPerfMode.coerceIn(0, 2) }, set = { v -> if (v != Prefs.uiPerfMode) { Prefs.uiPerfMode = v; onMain { pl.iptv.tv.ui.Ui.languageChanged() } } }),
        bool("show_numbers", G_LOOK, "Numery kanałów", get = { Prefs.showNumbers }, set = { Prefs.showNumbers = it }),
        bool("mv2_anim", G_LOOK, "Animacje przejść (Nowoczesny v2)", get = { Prefs.mv2Animations }, set = { Prefs.mv2Animations = it }),
        indexed("player_kind", G_PLAY, "Odtwarzacz Live TV", pl.iptv.tv.ui.PlayerKind.GLOBAL_LABELS,
            get = { Prefs.playerKind }, set = { Prefs.playerKind = it; runCatching { pl.iptv.tv.ui.ExternalPlayerLauncher.forget() } }),
        indexed("engine", G_PLAY, "Silnik Media3", pl.iptv.tv.ui.Playback.ENGINES, get = { Prefs.playerEngine },
            set = { pl.iptv.tv.ui.EngineConfigRepository.setEngine(it) }),
        bool("hw_accel", G_PLAY, "Akceleracja sprzętowa", get = { Prefs.hwAccel }, set = { pl.iptv.tv.ui.EngineConfigRepository.setHwAccel(it) }),
        choice("buf_min", G_PLAY, "Bufor – minimum", pl.iptv.tv.ui.EngineProfiles.BUFFER_VALUES.map { if (it == 0) "Automatyczny" else "$it s" },
            pl.iptv.tv.ui.EngineProfiles.BUFFER_VALUES, get = { Prefs.bufMinS }, set = { pl.iptv.tv.ui.EngineConfigRepository.setBufMin(it) }),
        choice("zap_ms", G_PLAY, "Opóźnienie przełączania kanałów (seria)", ZAP_VALUES.map { "$it ms" }, ZAP_VALUES,
            get = { Prefs.zapDelayMs }, set = { Prefs.zapDelayMs = it }),
        choice("max_video_res", G_PLAY, "Maksymalna rozdzielczość obrazu", pl.iptv.tv.ui.VideoResolutionLimit.values().map { it.label },
            pl.iptv.tv.ui.VideoResolutionLimit.values().indices.toList(), get = { Prefs.maxVideoRes },
            set = { pl.iptv.tv.ui.EngineConfigRepository.setMaxVideoResolution(pl.iptv.tv.ui.VideoResolutionLimit.values()[it]) }),
        bool("afr", G_PLAY, "Dopasowanie odświeżania ekranu (AFR)", get = { Prefs.autoFrameRate }, set = { pl.iptv.tv.ui.EngineConfigRepository.setAutoFrameRate(it) }),
        bool("drop_watchdog", G_PLAY, "Automatyczna korekta przy zacinaniu obrazu", get = { Prefs.dropWatchdog }, set = { Prefs.dropWatchdog = it }),
        bool("loudness", G_PLAY, "Wyrównanie głośności", get = { Prefs.loudnessLeveling }, set = { pl.iptv.tv.ui.EngineConfigRepository.setLoudness(it) }),
        choice("audio_delay", G_PLAY, "Przesunięcie dźwięku (wszystkie kanały)", DELAY_VALUES.map { if (it > 0) "+$it ms" else "$it ms" }, DELAY_VALUES,
            get = { Prefs.audioDelayMs }, set = { v -> runCatching { pl.iptv.tv.data.ChannelEngineOverrides.setDelayForAll(v) }.onFailure { Prefs.audioDelayMs = v } }),
        bool("low_perf", G_PLAY, "Tryb słabszych urządzeń", get = { Prefs.lowPerf }, set = { Prefs.lowPerf = it }),
        bool("pip_auto", G_PLAY, "Obraz w obrazie przy wyjściu", get = { Prefs.pipAuto }, set = { Prefs.pipAuto = it }),
        bool("cast_button", G_PLAY, "Przycisk przesyłania (Cast)", get = { Prefs.castButton }, set = { Prefs.castButton = it }),
        Spec("epg", G_EPG, "Adres programu TV (EPG)", K_TEXT, get = { Prefs.epgUrl }, set = { v ->
            val u = (v as String).trim()
            if (u != Prefs.epgUrl) { Prefs.epgUrl = u; runCatching { pl.iptv.tv.data.Playlists.captureActive() }; if (u.isNotBlank()) Repository.loadEpgInBackground() }
        }),
        choice("epg_days", G_EPG, "Odświeżanie programu TV", EPG_DAYS.map { "co $it dni" }, EPG_DAYS, get = { Prefs.epgRefreshDays }, set = { Prefs.epgRefreshDays = it }),
        bool("yt_autoplay", G_MEDIA, "STube – autoodtwarzanie", get = { Prefs.ytAutoplay }, set = { Prefs.ytAutoplay = it }),
        bool("yt_music_view", G_MEDIA, "STube – tryb muzyczny", get = { Prefs.ytMusicView }, set = { Prefs.ytMusicView = it }),
        bool("yt_lyrics", G_MEDIA, "STube – teksty piosenek", get = { Prefs.ytLyrics }, set = { Prefs.ytLyrics = it }),
        bool("stube_history", G_MEDIA, "STube – historia", get = { Prefs.stubeHistory }, set = { Prefs.stubeHistory = it }),
        indexed("stremio_player", G_MEDIA, "Stremio – odtwarzacz", pl.iptv.tv.ui.StremioSettingsUi.ENGINE_LABELS,
            get = { Prefs.stremioPlayerKind }, set = { Prefs.stremioPlayerKind = it }),
        bool("stremio_sub_tr", G_MEDIA, "Stremio – tłumaczenie napisów EN → PL", get = { Prefs.stremioSubTranslate }, set = { Prefs.stremioSubTranslate = it }),
        bool("remote_on", G_SYSTEM, "Odbiór list ze strony urządzenia (Wi-Fi)", get = { Prefs.remoteOn }, set = { Prefs.remoteOn = it }),
        Spec("weather_city", G_SYSTEM, "Miejscowość (pogoda)", K_TEXT, get = { Prefs.weatherCity }, set = { Prefs.weatherCity = (it as String).trim() }),
    ) }
    val ZAP_VALUES = listOf(0, 150, 200, 250, 350, 450, 600)
    val DELAY_VALUES = (-1000..1000 step 100).toList()
    val EPG_DAYS = listOf(1, 2, 3, 5, 7)

    fun settingsJson(): JSONArray = JSONArray().apply {
        SETTINGS.forEach { s ->
            val v = runCatching { s.get() }.getOrNull() ?: return@forEach
            put(JSONObject().put("k", s.key).put("g", s.group).put("t", s.title).put("kind", s.kind).put("v", v)
                .apply { if (s.labels.isNotEmpty()) put("o", JSONArray(s.labels)); if (s.note.isNotBlank()) put("n", s.note) })
        }
    }

    /** Zmiana ustawień: tylko klucze z katalogu, wartości sprawdzane (typ, zakres). Zwraca liczbę zmienionych i błędy. */
    fun applySettings(values: JSONObject): Pair<Int, List<String>> {
        var n = 0; val errors = ArrayList<String>()
        for (k in values.keys()) {
            val s = SETTINGS.firstOrNull { it.key == k } ?: run { errors += "$k: nieznane ustawienie"; null } ?: continue
            val raw = values.get(k)
            val v: Any? = when (s.kind) {
                K_BOOL -> raw as? Boolean ?: raw.toString().toBooleanStrictOrNull()
                K_CHOICE -> (raw as? Number)?.toInt() ?: raw.toString().toIntOrNull()
                else -> raw.toString().take(2000)
            }
            if (v == null || (s.kind == K_CHOICE && (v as Int) !in s.labels.indices)) { errors += "${s.title}: nieprawidłowa wartość"; continue }
            runCatching { s.set(v) }.onSuccess { n++ }.onFailure { errors += "${s.title}: ${it.message}" }
        }
        return n to errors
    }

    // ---------------- pulpit Start ----------------

    fun startJson(): JSONObject {
        val L = StartLayout
        val secs = JSONArray()
        L.sections().forEach { s ->
            val st = s.style
            secs.put(JSONObject().put("id", s.id).put("type", s.type).put("label", L.kind(s.type)?.label ?: s.type).put("title", s.title)
                .put("hidden", s.hidden).put("arg", s.arg).put("src", sourceLabel(s.type, s.arg)).put("hasSrc", s.type in L.CONFIGURABLE && s.type != L.MACROS)
                .put("style", JSONObject().put("scale", st.scale).put("ratio", st.ratio).put("layout", st.layout).put("cover", st.cover)
                    .put("shape", st.shape).put("head", st.head).put("max", st.max).put("labels", st.labels)))
        }
        val kinds = JSONArray()
        L.KINDS.forEach { k ->
            kinds.put(JSONObject().put("key", k.key).put("type", k.type).put("label", k.label).put("note", k.note).put("cat", k.cat)
                .put("can", L.canAdd(k.type)).put("src", k.type in L.SOURCE_REQUIRED || k.type in setOf(L.SPORT_LIVE, L.SPORT_NEXT, L.TV_PRIME, L.TV_MOVIES, L.SC_RESULTS, L.CALENDAR)))
        }
        val tabs = JSONArray(); val hidden = L.navHidden()
        L.navOrder().forEach { t -> tabs.put(JSONObject().put("id", t).put("label", L.TAB_LABELS[t] ?: t).put("hidden", t in hidden)) }
        return JSONObject().put("sections", secs).put("kinds", kinds).put("tabs", tabs).put("max", L.MAX)
            .put("cats", JSONArray(L.CATEGORY_LABELS))
            .put("opts", JSONObject().put("scale", labelsIn(L.SCALE_LABELS, L.SCALE_ORDER)).put("ratio", JSONArray(L.RATIO_LABELS))
                .put("layout", JSONArray(L.LAYOUT_LABELS + "Karuzela (tylko Wszystkie aplikacje)")).put("cover", JSONArray(L.COVER_LABELS))
                .put("shape", JSONArray(L.SHAPE_LABELS)).put("head", JSONArray(L.HEAD_LABELS)).put("max", JSONArray(L.LIMITS.map { if (it == 0) "Bez limitu" else "$it" })))
    }

    /** Rozmiary w kolejności wyświetlania: [[indeks, etykieta], …]. */
    private fun labelsIn(labels: List<String>, order: List<Int>) = JSONArray().apply { order.forEach { i -> put(JSONArray().put(i).put(labels[i])) } }

    /** Źródła możliwe dla rodzaju sekcji (zdalnie – bez wyszukiwania drużyn): [(arg, etykieta)]. */
    fun sources(type: String): List<Pair<String, String>> {
        val L = StartLayout
        val groups = runCatching { Repository.groups() }.getOrDefault(emptyList()).filter { it != Repository.ALL }.take(60).map { it to "Grupa: $it" }
        val leagues = runCatching { pl.iptv.tv.data.Scores.available().filter { pl.iptv.tv.data.ScoreData.supports(it) } }.getOrDefault(emptyList())
        return when (type) {
            L.TOP10 -> pl.iptv.tv.data.StremioTop10.PLATFORMS.flatMap { p -> listOf("${p.key}/movie" to "${p.name} – filmy", "${p.key}/series" to "${p.name} – seriale") }
            L.STUBE -> L.YT_SOURCES
            L.CALENDAR -> pl.iptv.tv.data.StartCalendar.VIEWS
            L.TV_PRIME, L.TV_MOVIES, L.SPORT_LIVE, L.SPORT_NEXT -> listOf("" to "Automatycznie", L.SRC_FAV to "Ulubione kanały") + groups
            L.SC_RESULTS -> listOf("" to "Obserwowane ligi i drużyny") + leagues.map { (L.SC_LEAGUE + it.id) to it.name }
            L.SC_TABLE, L.SC_ROUND -> leagues.map { it.id to it.name }
            L.SC_TEAM, L.MACROS -> emptyList()
            else -> listOf(L.SRC_FAV to "Ulubione kanały", L.SRC_RECENT to "Ostatnio oglądane") + groups
        }
    }

    fun sourceLabel(type: String, arg: String): String {
        if (arg.startsWith(StartLayout.SRC_KEYS)) return "Wybrane kanały (${StartLayout.keysOf(arg).size})"
        return sources(type).firstOrNull { it.first == arg }?.second ?: arg.ifBlank { if (type in StartLayout.SOURCE_REQUIRED) "" else "Automatycznie" }
    }

    /** Operacja na pulpicie Start (wątek główny – ekran pulpitu przebudowuje się od razu). Zwraca opis albo rzuca błąd. */
    fun startOp(j: JSONObject): String = onMainResult {
        val L = StartLayout
        val id = j.optString("id")
        fun sec() = L.section(id) ?: throw IllegalArgumentException("Brak sekcji na pulpicie")
        when (j.optString("op")) {
            "add" -> {
                val k = L.KINDS.firstOrNull { it.key == j.optString("kind") } ?: throw IllegalArgumentException("Nieznany rodzaj sekcji")
                if (!L.canAdd(k.type)) throw IllegalStateException("Tej sekcji nie można dodać (już jest albo pulpit ma ${L.MAX} sekcji)")
                val title = j.optString("title").ifBlank { k.presetTitle.ifBlank { if (k.type == L.MIX) L.MIX_TITLE else "" } }
                val s = L.add(k.type, j.optString("arg"), k.preset, title) ?: throw IllegalStateException("Nie dodano sekcji")
                "Dodano: ${k.label}" + (if (s.id != s.type) " (${s.id})" else "")
            }
            "remove" -> { val s = sec(); L.remove(s.id); "Usunięto: ${L.kind(s.type)?.label ?: s.type}" }
            "move" -> { sec(); if (L.move(id, j.optInt("d"))) "Przesunięto" else "Bez zmiany" }
            "hide" -> { sec(); L.setHidden(id, j.optBoolean("v")); if (j.optBoolean("v")) "Ukryto" else "Pokazano" }
            "title" -> { sec(); L.setTitle(id, j.optString("v")); "Zmieniono nazwę" }
            "arg" -> { val s = sec(); L.setArg(id, j.optString("v")); "Źródło: ${sourceLabel(s.type, j.optString("v"))}" }
            "style" -> {
                sec(); val f = j.optString("f"); val v = j.optInt("v")
                L.setStyle(id) { st -> when (f) {
                    "scale" -> st.copy(scale = v.coerceIn(0, L.SCALES.size - 1)); "ratio" -> st.copy(ratio = v.coerceIn(0, L.RATIO_LABELS.size - 1))
                    "layout" -> st.copy(layout = v.coerceIn(0, 2)); "cover" -> st.copy(cover = v.coerceIn(0, L.COVER_LABELS.size - 1))
                    "shape" -> st.copy(shape = v.coerceIn(0, L.SHAPE_LABELS.size - 1)); "head" -> st.copy(head = v.coerceIn(0, L.HEAD_LABELS.size - 1))
                    "max" -> st.copy(max = L.LIMITS.getOrElse(v) { 0 }); "labels" -> st.copy(labels = j.optBoolean("b", true))
                    else -> throw IllegalArgumentException("Nieznana cecha wyglądu")
                } }
                "Zmieniono wygląd"
            }
            "tab_move" -> { if (L.moveTab(id, j.optInt("d"))) "Przesunięto zakładkę" else "Bez zmiany" }
            "tab_hide" -> { L.setTabHidden(id, j.optBoolean("v")); "Zakładka ${if (j.optBoolean("v")) "ukryta" else "widoczna"}" }
            "reset" -> { L.resetAll(); "Przywrócono domyślny pulpit" }
            "import" -> { if (L.importJson(j.optString("v"))) "Wczytano pulpit" else throw IllegalArgumentException("Nieprawidłowa kopia pulpitu") }
            else -> throw IllegalArgumentException("Nieznana operacja")
        }
    }

    // ---------------- kanały ----------------

    fun channelJson(c: Channel): JSONObject = JSONObject().put("k", c.key).put("n", c.name).put("g", c.group).put("nr", c.number)
        .apply { Repository.current(c)?.let { put("now", it.title) } }

    /** Kanały: fraza (nazwa, numer, grupa) albo – bez frazy – ostatnio oglądane i ulubione. */
    fun channels(q: String, limit: Int = CHANNELS_MAX): JSONObject {
        val t = q.trim()
        val list: List<Channel> = if (t.isEmpty()) (Repository.recent(12) + Repository.favorites()).distinctBy { it.key }.take(limit)
        else {
            val n = t.toIntOrNull()
            val all = Repository.channels
            (all.filter { n != null && it.number == n } + all.filter { it.name.contains(t, true) } + all.filter { it.group.contains(t, true) })
                .distinctBy { it.key }.take(limit)
        }
        return JSONObject().put("q", t).put("total", Repository.channels.size).put("list", JSONArray().apply { list.forEach { put(channelJson(it)) } })
            .put("last", Prefs.lastChannel)
    }

    /** Stan: co jest na ekranie i co gra. */
    fun statusJson(c: Context): JSONObject {
        val top = pl.iptv.tv.IptvApp.topActivity
        val ch = Repository.byKey(pl.iptv.tv.ui.Playback.channelKey ?: "") ?: Repository.byKey(Prefs.lastChannel)
        return JSONObject().put("screen", top?.javaClass?.simpleName ?: "w tle").put("playing", pl.iptv.tv.ui.Playback.isPlayingNow)
            .put("channel", ch?.name ?: "").put("key", ch?.key ?: "").put("canShow", RemoteDiag.canShow(c))
            .put("epg", Repository.allChannels.count { it.epgKey != null }).put("channels", Repository.channels.size)
    }

    /** Włącza kanał na ekranie odtwarzacza; (otwarto, opis). */
    fun play(c: Context, ch: Channel): Pair<Boolean, String> {
        if (!RemoteDiag.canShow(c)) return false to "Android blokuje otwieranie odtwarzacza z tła: aplikacja nie jest na ekranie i nie ma zgody " +
            "„Wyświetlanie nad innymi aplikacjami” (włącz ją albo tryb launchera)"
        Prefs.lastChannel = ch.key
        LiveProbe.reset()
        val ok = onMainResult {
            val from = pl.iptv.tv.IptvApp.topActivity
            val i = Intent(from ?: c, pl.iptv.tv.ui.PlayerActivity::class.java).putExtra(pl.iptv.tv.ui.PlayerActivity.EXTRA_CHANNEL, ch.key)
                .putExtra(pl.iptv.tv.ui.PlayerActivity.EXTRA_GROUP, Repository.ALL)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or (if (from == null) Intent.FLAG_ACTIVITY_NEW_TASK else 0))
            runCatching { (launcher ?: { ctx, intent -> ctx.startActivity(intent) })(from ?: c, i) }.isSuccess
        }
        return ok to if (ok) "Włączono: ${ch.number}. ${ch.name}" else "Nie udało się otworzyć odtwarzacza"
    }

    /** Zatrzymanie odtwarzania Live TV (ekran odtwarzacza zamknięty). */
    fun stop(): String = onMainResult {
        (pl.iptv.tv.IptvApp.topActivity as? pl.iptv.tv.ui.PlayerActivity)?.finish()
        runCatching { pl.iptv.tv.ui.Playback.stop() }
        "Zatrzymano odtwarzanie"
    }

    // ---------------- wykonanie polecenia ----------------

    /** Wynik polecenia: (ok, opis, dane). */
    class CmdResult(val ok: Boolean, val msg: String, val data: Any? = null)

    fun execute(c: Context, j: JSONObject): CmdResult = runCatching {
        when (j.optString("cmd")) {
            "rc_settings" -> CmdResult(true, "Ustawienia", settingsJson())
            "rc_set" -> {
                val (n, err) = applySettings(j.optJSONObject("values") ?: JSONObject())
                CmdResult(err.isEmpty(), if (err.isEmpty()) "Zmieniono ustawienia: $n" else err.joinToString("; "), settingsJson())
            }
            "rc_start" -> CmdResult(true, "Pulpit Start", startJson().put("export", StartLayout.exportJson()))
            "rc_start_op" -> { val m = startOp(j); CmdResult(true, m, startJson()) }
            "rc_sources" -> CmdResult(true, "Źródła", JSONArray().apply { sources(j.optString("type")).forEach { (a, l) -> put(JSONArray().put(a).put(l)) } })
            "rc_channels" -> CmdResult(true, "Kanały", channels(j.optString("q")))
            "rc_status" -> CmdResult(true, "Stan", statusJson(c))
            "rc_stop" -> CmdResult(true, stop(), statusJson(c))
            "rc_play", "rc_diag" -> {
                val ch = Repository.byKey(j.optString("key")) ?: Repository.channels.firstOrNull { it.number == j.optInt("nr", -1) }
                    ?: return CmdResult(false, "Nie ma takiego kanału na liście urządzenia")
                val start = j.optString("cmd") == "rc_play"
                val (opened, note) = if (start) play(c, ch) else false to ""
                val rep = diag(c, ch, start, opened, note)
                CmdResult(true, if (start) note else "Diagnostyka: ${ch.name}", rep)
            }
            else -> CmdResult(false, "Nieznane polecenie – zaktualizuj D-iptv Player")
        }
    }.getOrElse { CmdResult(false, it.message ?: it.javaClass.simpleName) }

    /** Testy: podmiana diagnostyki i otwierania ekranu. */
    var diag: (Context, Channel, Boolean, Boolean, String) -> JSONObject = { c, ch, s, o, n -> RemoteDiag.run(c, ch, s, o, n) }
    var launcher: ((Context, Intent) -> Unit)? = null

    // ---------------- wątek główny ----------------

    private fun app(): Context = RemoteServer.appContext

    private val main = Handler(Looper.getMainLooper())

    /** Wykonanie na wątku głównym (z oczekiwaniem do [timeoutS] s); z wątku głównego – od razu. */
    fun <T> onMainResult(timeoutS: Long = 10, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var r: Result<T>? = null; val l = CountDownLatch(1)
        main.post { r = runCatching(block); l.countDown() }
        if (!l.await(timeoutS, TimeUnit.SECONDS)) throw IllegalStateException("Urządzenie nie odpowiada (wątek interfejsu zajęty)")
        return r!!.getOrThrow()
    }

    private fun onMain(block: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block) }
}
