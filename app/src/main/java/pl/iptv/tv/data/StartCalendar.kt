package pl.iptv.tv.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * (Po 7.40) Kalendarz pulpitu Start. Wydarzenia dodane przez użytkownika (transmisja z programu TV, mecz z wyników, własna
 * notatka) są zapisane w [Prefs.startCalendar]; automatyczne ([autoEvents]) powstają przy każdym odczycie z tego, co aplikacja
 * już wie: mecze obserwowanych lig i drużyn ([Scores.follows] → [ScoreData]) oraz przypomnienia programu TV ([Reminders]).
 * Automatyczne wydarzenie można ukryć ([hide]); zapisane – usunąć. Minione wydarzenia znikają same po [KEEP_PAST_MS].
 */
object StartCalendar {
    const val TV = "tv"; const val MATCH = "match"; const val NOTE = "note"; const val REMINDER = "rem"
    const val MATCH_MS = 115 * 60_000L; const val NOTE_MS = 60 * 60_000L
    const val KEEP_PAST_MS = 2 * 86_400_000L
    const val MAX = 300; const val AUTO_SOURCES = 8; const val HIDDEN_MAX = 200

    data class Event(val id: String, val start: Long, val end: Long, val title: String, val sub: String = "", val kind: String = NOTE,
                     val channel: String = "", val auto: Boolean = false)

    private val flow = MutableStateFlow(0)
    /** Rośnie przy każdej zmianie zapisanych / ukrytych wydarzeń – sekcje kalendarza na pulpicie odświeżają się same. */
    val changes: StateFlow<Int> get() = flow
    private var cache: List<Event>? = null
    @Volatile var nowForTest: Long? = null
    private fun now() = nowForTest ?: System.currentTimeMillis()

    private fun json(e: Event) = JSONObject().put("id", e.id).put("s", e.start).put("e", e.end).put("t", e.title).put("u", e.sub).put("k", e.kind).put("c", e.channel)

    @Synchronized fun saved(): List<Event> {
        cache?.let { return it }
        val limit = now() - KEEP_PAST_MS
        val l = runCatching {
            val a = JSONArray(Prefs.startCalendar)
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o ->
                Event(o.optString("id"), o.optLong("s"), o.optLong("e"), o.optString("t"), o.optString("u"), o.optString("k", NOTE), o.optString("c"))
            } }.filter { it.id.isNotBlank() && it.end >= limit }
        }.getOrDefault(emptyList()).sortedBy { it.start }
        cache = l
        return l
    }

    @Synchronized private fun store(l: List<Event>) {
        val list = l.distinctBy { it.id }.sortedBy { it.start }.takeLast(MAX)
        cache = list
        runCatching { Prefs.startCalendar = JSONArray().apply { list.forEach { put(json(it)) } }.toString() }
        flow.value = flow.value + 1
    }

    fun has(id: String) = saved().any { it.id == id }
    /** Dodanie wydarzenia; false – już jest w kalendarzu. Ukryte wcześniej wydarzenie o tym id wraca. */
    fun add(e: Event): Boolean {
        if (has(e.id)) return false
        if (e.id in hidden()) runCatching { Prefs.startCalendarHidden = hidden() - e.id }
        store(saved() + e.copy(auto = false)); return true
    }
    fun remove(id: String) { store(saved().filter { it.id != id }) }

    fun hidden(): List<String> = runCatching { Prefs.startCalendarHidden }.getOrDefault(emptyList())
    /** Ukrycie wydarzenia automatycznego (mecz obserwowanej drużyny, przypomnienie). */
    fun hide(id: String) { runCatching { Prefs.startCalendarHidden = (hidden() + id).distinct().takeLast(HIDDEN_MAX) }; flow.value = flow.value + 1 }

    fun tvEvent(ch: Channel, p: Programme) = Event("tv:${ch.key}|${p.start}", p.start, p.end, p.title.ifBlank { ch.name }, ch.name, TV, ch.key)
    fun matchEvent(m: Scores.Match, auto: Boolean = false) = Event("m:" + m.id, m.start, m.start + MATCH_MS,
        if (m.away.isBlank()) m.home else "${m.home} – ${m.away}", leagueLabel(m.leagueName), MATCH, auto = auto)
    fun noteEvent(title: String, start: Long) = Event("n:" + start + ":" + title.hashCode(), start, start + NOTE_MS, title.trim(), kind = NOTE)

    /** Nazwa ligi bez flagi / emoji na początku. */
    fun leagueLabel(name: String) = name.dropWhile { !it.isLetterOrDigit() }.ifBlank { name }

    /** Wydarzenia automatyczne: przypomnienia programu TV i (gdy włączone wyniki) mecze obserwowanych lig i drużyn. */
    suspend fun autoEvents(): List<Event> {
        val out = ArrayList<Event>()
        runCatching {
            Reminders.all().forEach { r ->
                out += Event("rem:" + r.id, r.start, r.end, r.title, Repository.byKey(r.channelKey)?.name.orEmpty(), REMINDER, r.channelKey, auto = true)
            }
        }
        if (runCatching { Prefs.startCalendarAuto }.getOrDefault(true)) {
            val follows = runCatching { Scores.follows }.getOrDefault(emptyList())
            val leagues = follows.filter { it.team == null }.mapNotNull { Scores.league(it.league) }.filter { ScoreData.supports(it) }.distinct()
            val teams = follows.filter { it.team != null && leagues.none { l -> l.id == it.league } }
            var n = 0
            for (l in leagues) { if (n++ >= AUTO_SOURCES) break; runCatching { ScoreData.upcoming(l) }.getOrDefault(emptyList()).forEach { if (it.start > 0) out += matchEvent(it, true) } }
            for (f in teams) {
                if (n++ >= AUTO_SOURCES) break
                val l = Scores.league(f.league)?.takeIf { ScoreData.supports(it) } ?: continue
                runCatching { ScoreData.team(l, f.team!!) }.getOrDefault(emptyList()).filter { it.state != Scores.State.POST && it.start > 0 }.forEach { out += matchEvent(it, true) }
            }
        }
        return out
    }

    /** Wszystkie wydarzenia kończące się po [from] i zaczynające przed [to]: zapisane mają pierwszeństwo przed automatycznymi o tym samym id. */
    suspend fun events(from: Long, to: Long): List<Event> = merge(saved(), autoEvents(), hidden(), from, to)

    fun merge(saved: List<Event>, auto: List<Event>, hidden: List<String>, from: Long, to: Long): List<Event> {
        val hide = hidden.toHashSet()
        return (saved + auto.filter { it.id !in hide }).distinctBy { it.id }.filter { it.end > from && it.start < to }.sortedBy { it.start }
    }

    // ---------------- dni ----------------

    private val zone get() = ZoneId.systemDefault()
    fun dateOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun startOf(d: LocalDate): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()
    /** Klucz dnia `yyyyMMdd`. */
    fun dayKey(d: LocalDate) = d.year * 10_000 + d.monthValue * 100 + d.dayOfMonth
    fun dayOf(key: Int): LocalDate = LocalDate.of(key / 10_000, key / 100 % 100, key % 100)
    /** Wydarzenia dnia [d] (zaczynające się tego dnia). */
    fun onDay(events: List<Event>, d: LocalDate): List<Event> { val a = startOf(d); val b = startOf(d.plusDays(1)); return events.filter { it.start in a until b } }

    /** Dni widoku: `week` – 7 dni od dziś, `2weeks` – 14, `month` – pełne tygodnie (pon.–niedz.) bieżącego miesiąca. */
    fun days(view: String, today: LocalDate): List<LocalDate> = when (view) {
        VIEW_2WEEKS -> (0 until 14).map { today.plusDays(it.toLong()) }
        VIEW_MONTH -> {
            val first = today.withDayOfMonth(1); val start = first.minusDays((first.dayOfWeek.value - 1).toLong())
            val last = today.withDayOfMonth(today.lengthOfMonth()); val end = last.plusDays((7 - last.dayOfWeek.value).toLong())
            generateSequence(start) { it.plusDays(1) }.takeWhile { !it.isAfter(end) }.toList()
        }
        else -> (0 until 7).map { today.plusDays(it.toLong()) }
    }

    const val VIEW_WEEK = "week"; const val VIEW_2WEEKS = "2weeks"; const val VIEW_MONTH = "month"; const val VIEW_AGENDA = "agenda"
    val VIEWS = listOf(VIEW_WEEK to "Tydzień (7 dni od dziś)", VIEW_2WEEKS to "Dwa tygodnie", VIEW_MONTH to "Miesiąc (siatka)", VIEW_AGENDA to "Lista najbliższych wydarzeń")

    fun resetForTest() { synchronized(this) { cache = null }; nowForTest = null; flow.value = flow.value + 1 }
}
