package pl.iptv.tv.data

import android.view.KeyEvent
import org.json.JSONObject

/**
 * (po 7.46) Przypisania klawiszy pilota do akcji w CAŁEJ aplikacji (i opcjonalnie w całym systemie): pojedyncze kliknięcie,
 * podwójne kliknięcie i przytrzymanie. Uzupełnia [KeyMap] (układ przycisków podczas oglądania Live TV – tam ma pierwszeństwo).
 *
 * Zapis: `Prefs.globalKeysJson` = `{"s": {kod: akcja}, "d": {…}, "l": {…}}`. Klawisz bez żadnego przypisania działa jak dotąd,
 * bez opóźnienia. Klawisz z przypisanym podwójnym kliknięciem czeka [DOUBLE_MS] na drugie naciśnięcie (dopiero potem wykonuje
 * pojedyncze – przypisaną akcję albo zwykłe działanie klawisza).
 */
object GlobalKeys {
    const val DOUBLE_MS = 350L
    const val LONG_MS = 650L

    enum class Act(val id: String, val label: String) {
        DASHBOARD("dash", "Pulpit Start"),
        LAST_CHANNEL("last", "Ostatni kanał Live TV"),
        CHANNEL_LIST("list", "Lista kanałów Live TV"),
        GUIDE("guide", "Program TV (przewodnik)"),
        EPG_SEARCH("epgsearch", "Szukaj w programie TV"),
        STUBE("stube", "STube"),
        STREMIO("stremio", "Stremio"),
        VOD("vod", "VOD z list M3U"),
        SEARCH("search", "Wyszukiwarka"),
        SETTINGS("settings", "Ustawienia D-iptv Player"),
        APPS("apps", "Wszystkie aplikacje"),
        RECORDINGS("recordings", "Nagrania"),
        EDIT_START("editstart", "Edytuj pulpit"),
        BACK("back", "Wstecz"),
        MUTE("mute", "Wyciszenie dźwięku"),
        INPUTS("inputs", "Wejścia TV (HDMI) – lista"),
        HDMI_NEXT("hdmi_next", "Następne wejście HDMI"),
        SYS_HOME("sys_home", "System: ekran główny"),
        SYS_SETTINGS("sys_settings", "System: ustawienia Androida / TV"),
        POWER("power", "Menu zasilania"),
        SLEEP("sleep", "Uśpij urządzenie");

        companion object { fun of(id: String?): Act? = values().firstOrNull { it.id == id } }
    }

    enum class Press(val key: String, val label: String) { SINGLE("s", "Pojedyncze kliknięcie"), DOUBLE("d", "Podwójne kliknięcie"), LONG("l", "Przytrzymanie") }

    /** Klawisze nawigacji – w całym systemie (poza aplikacją) nie są przejmowane (inaczej inne aplikacje przestałyby działać). */
    val NAV_KEYS = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_ESCAPE)
    /** Klawisze, których aplikacja nigdy nie dostaje albo nie wolno ich przejmować (HOME – osobne opcje, zasilanie). */
    val NEVER = setOf(KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_UNKNOWN)

    var jsonForTest: String? = null
    private var cacheRaw: String? = null
    private var cache: Map<Press, Map<Int, Act>> = emptyMap()

    private fun raw(): String = jsonForTest ?: runCatching { Prefs.globalKeysJson }.getOrDefault("")

    fun all(): Map<Press, Map<Int, Act>> {
        val r = raw()
        if (r == cacheRaw) return cache
        val out = HashMap<Press, Map<Int, Act>>()
        runCatching {
            val o = JSONObject(r.ifBlank { "{}" })
            for (p in Press.values()) {
                val m = o.optJSONObject(p.key) ?: continue
                out[p] = m.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { c -> Act.of(m.optString(k))?.let { c to it } } }.toMap()
            }
        }
        cacheRaw = r; cache = out
        return out
    }

    fun get(p: Press, code: Int): Act? = all()[p]?.get(code)
    fun has(code: Int): Boolean = all().values.any { code in it }
    fun hasGesture(code: Int): Boolean = all()[Press.DOUBLE]?.containsKey(code) == true || all()[Press.LONG]?.containsKey(code) == true

    fun set(p: Press, code: Int, a: Act?) {
        if (code in NEVER) return
        val cur = all().mapValues { it.value.toMutableMap() }.toMutableMap()
        val m = cur.getOrPut(p) { HashMap() }
        if (a == null) m.remove(code) else m[code] = a
        val o = JSONObject()
        cur.forEach { (pp, mm) -> if (mm.isNotEmpty()) o.put(pp.key, JSONObject().apply { mm.forEach { (k, v) -> put(k.toString(), v.id) } }) }
        val s = if (o.length() == 0) "" else o.toString()
        if (jsonForTest != null) jsonForTest = s else Prefs.globalKeysJson = s
    }

    fun clear() { if (jsonForTest != null) jsonForTest = "" else Prefs.globalKeysJson = "" }

    /** Wszystkie przypisania jako lista (rodzaj, klawisz, akcja) – do Ustawień. */
    fun entries(): List<Triple<Press, Int, Act>> =
        Press.values().flatMap { p -> all()[p].orEmpty().toSortedMap().map { (k, a) -> Triple(p, k, a) } }

    /** Czy w całym systemie (poza aplikacją) ten klawisz może być przejęty. */
    fun systemAllowed(code: Int): Boolean = code !in NAV_KEYS && code !in NEVER

    // ---------------- wykrywanie pojedyncze / podwójne / przytrzymanie (bez Androida – testowalne) ----------------

    /**
     * Automat jednego klawisza. [schedule] – opóźnione wywołanie (w aplikacji Handler), zwraca funkcję anulującą.
     * [run] – wykonanie akcji; [single] – brak przypisania pojedynczego: zwykłe działanie klawisza (powtórzenie w aplikacji,
     * w systemie – nic).
     */
    class Detector(
        private val schedule: (Long, () -> Unit) -> (() -> Unit),
        private val run: (Act) -> Unit,
        private val single: (Int) -> Unit,
    ) {
        private var code = -1
        private var downAt = 0L
        private var longDone = false
        private var pendingTap = false
        private var cancelLong: (() -> Unit)? = null
        private var cancelTap: (() -> Unit)? = null

        /** true – zdarzenie obsłużone (pochłonięte). */
        fun onKey(c: Int, down: Boolean, repeat: Int, eventTime: Long): Boolean {
            if (!has(c)) return false
            if (c != code) { flush(); code = c }
            if (down) {
                if (repeat > 0) {
                    if (!longDone && get(Press.LONG, c) != null && eventTime - downAt >= LONG_MS) fireLong()
                    return true
                }
                downAt = eventTime; longDone = false
                cancelLong?.invoke(); cancelLong = null
                if (get(Press.LONG, c) != null) cancelLong = schedule(LONG_MS) { if (!longDone) fireLong() }
                return true
            }
            // puszczenie
            cancelLong?.invoke(); cancelLong = null
            if (longDone) { longDone = false; return true }
            val dbl = get(Press.DOUBLE, c)
            if (dbl != null) {
                if (pendingTap) { pendingTap = false; cancelTap?.invoke(); cancelTap = null; run(dbl); return true }
                pendingTap = true
                cancelTap = schedule(DOUBLE_MS) { pendingTap = false; cancelTap = null; tap(c) }
                return true
            }
            tap(c)
            return true
        }

        private fun fireLong() { longDone = true; cancelLong = null; get(Press.LONG, code)?.let(run) }
        private fun tap(c: Int) { val s = get(Press.SINGLE, c); if (s != null) run(s) else single(c) }

        /** Inny klawisz w trakcie oczekiwania na drugie kliknięcie – oczekujące pojedyncze wykonuje się od razu. */
        fun flush() {
            cancelLong?.invoke(); cancelLong = null
            if (pendingTap) { pendingTap = false; cancelTap?.invoke(); cancelTap = null; tap(code) }
            longDone = false
        }
    }
}
