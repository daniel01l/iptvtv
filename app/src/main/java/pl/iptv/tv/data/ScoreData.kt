package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * (Po 7.40) Dane sportowe dla sekcji pulpitu Start i kalendarza: tabela ligi, nadchodząca kolejka, ostatnie wyniki ligi,
 * terminarz drużyny. To samo źródło co [Scores] (ESPN bez klucza; z kluczem użytkownika – API-Football, jedyne źródło polskich
 * lig). Wyniki trzymane w pamięci [TTL_MS] – powrót na pulpit i kilka sekcji tej samej ligi nie pobierają danych ponownie;
 * przy błędzie sieci zwracana jest ostatnia udana odpowiedź.
 */
object ScoreData {
    data class StandRow(val rank: Int, val teamId: String, val team: String, val logo: String, val played: Int, val wins: Int, val draws: Int,
                        val losses: Int, val goalsFor: Int, val goalsAgainst: Int, val points: Int) {
        val diff get() = goalsFor - goalsAgainst
        val diffLabel get() = if (diff > 0) "+$diff" else diff.toString()
    }

    const val TTL_MS = 30 * 60_000L
    /** Mecze na żywo zmieniają się szybciej – krótka pamięć dnia bieżącego. */
    const val TTL_TODAY_MS = 60_000L
    const val DAYS_AHEAD = 7; const val DAYS_BACK = 4; const val PARALLEL = 3
    const val TEAM_PAST = 5; const val TEAM_NEXT = 10

    private class Cached(val at: Long, val value: Any)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val gate = Semaphore(PARALLEL)
    /** Liczba zapytań sieciowych (testy). */
    @Volatile var requests = 0; private set
    @Volatile var nowForTest: Long? = null
    private fun now() = nowForTest ?: System.currentTimeMillis()

    fun clear() { cache.clear(); requests = 0 }

    /** Liga ma w bieżącym źródle tabelę i terminarz (dart – nie). */
    fun supports(l: Scores.League) = l.tsdb == 0 && (l.espn != null || (Scores.useAf && l.af > 0))
    private fun af(l: Scores.League) = Scores.useAf && l.af > 0

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any> cached(key: String, ttl: Long, force: Boolean, load: () -> T): T {
        val hit = cache[key]
        if (!force && hit != null && now() - hit.at < ttl) return hit.value as T
        return try {
            val v = gate.withPermit { withContext(Dispatchers.IO) { requests++; load() } }
            cache[key] = Cached(now(), v); v
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Throwable) { (hit?.value as? T) ?: throw e }
    }

    private fun getJson(url: String) = JSONObject(Scores.get(url))
    private fun afJson(path: String) = JSONObject(Scores.get(Scores.afBase + path, Scores.afHeaders())).also { Scores.afError(it) }

    // ---------------- tabela ----------------

    suspend fun standings(l: Scores.League, force: Boolean = false): List<StandRow> = cached("st:" + l.id + af(l), TTL_MS, force) {
        if (af(l)) afStandings(afJson("/standings?league=${l.af}&season=${Scores.currentSeason()}"))
        else if (l.espn != null) espnStandings(getJson(Scores.espnBase.replace("/apis/site/v2/", "/apis/v2/") + "/${l.espn}/standings"))
        else emptyList()
    }

    fun espnStandings(o: JSONObject): List<StandRow> {
        val out = ArrayList<StandRow>()
        fun entries(node: JSONObject) {
            node.optJSONObject("standings")?.optJSONArray("entries")?.let { a ->
                for (i in 0 until a.length()) runCatching {
                    val e = a.getJSONObject(i); val t = e.getJSONObject("team")
                    val stats = HashMap<String, Int>()
                    e.optJSONArray("stats")?.let { s -> for (k in 0 until s.length()) s.getJSONObject(k).let { x -> x.optDouble("value").takeIf { !it.isNaN() }?.let { stats[x.optString("name")] = it.toInt() } } }
                    out += StandRow(stats["rank"] ?: (out.size + 1), t.getString("id"), t.optString("shortDisplayName").ifBlank { t.optString("displayName") },
                        t.optJSONArray("logos")?.optJSONObject(0)?.optString("href").orEmpty(), stats["gamesPlayed"] ?: 0, stats["wins"] ?: 0, stats["ties"] ?: 0,
                        stats["losses"] ?: 0, stats["pointsFor"] ?: 0, stats["pointsAgainst"] ?: 0, stats["points"] ?: 0)
                }
            }
            node.optJSONArray("children")?.let { c -> for (i in 0 until c.length()) c.optJSONObject(i)?.let { entries(it) } }
        }
        entries(o)
        // rozgrywki z grupami: kolejność grup zostaje, w grupie wg miejsca
        return if (out.map { it.rank }.distinct().size == out.size) out.sortedBy { it.rank } else out
    }

    fun afStandings(o: JSONObject): List<StandRow> {
        val groups = o.optJSONArray("response")?.optJSONObject(0)?.optJSONObject("league")?.optJSONArray("standings") ?: return emptyList()
        val out = ArrayList<StandRow>()
        for (g in 0 until groups.length()) groups.optJSONArray(g)?.let { a ->
            for (i in 0 until a.length()) runCatching {
                val r = a.getJSONObject(i); val t = r.getJSONObject("team"); val all = r.getJSONObject("all"); val goals = all.getJSONObject("goals")
                out += StandRow(r.optInt("rank", out.size + 1), t.getInt("id").toString(), t.getString("name"), t.optString("logo"), all.optInt("played"),
                    all.optInt("win"), all.optInt("draw"), all.optInt("lose"), goals.optInt("for"), goals.optInt("against"), r.optInt("points"))
            }
        }
        return out
    }

    // ---------------- mecze ligi ----------------

    private suspend fun espnDay(l: Scores.League, offset: Int, force: Boolean): List<Scores.Match> =
        cached("day:${l.id}:${Scores.day(offset)}", if (offset == 0) TTL_TODAY_MS else TTL_MS, force) { Scores.fetchEspn(l, Scores.day(offset)) }

    private suspend fun espnDays(l: Scores.League, range: IntRange, force: Boolean): List<Scores.Match> = coroutineScope {
        range.map { d -> async { runCatching { espnDay(l, d, force) }.getOrDefault(emptyList()) } }.awaitAll().flatten().distinctBy { it.id }
    }

    private fun afList(l: Scores.League, query: String) =
        Scores.afFixtures(afJson("/fixtures?league=${l.af}&season=${Scores.currentSeason()}&$query&timezone=${TimeZone.getDefault().id}"), mapOf(l.af to l))

    /** Dzisiejsze mecze ligi (na żywo, przed, po). */
    suspend fun today(l: Scores.League, force: Boolean = false): List<Scores.Match> =
        if (af(l)) cached("aft:" + l.id, TTL_TODAY_MS, force) { afList(l, "date=" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now()))) }
        else if (l.espn != null) espnDay(l, 0, force) else emptyList()

    /** Nadchodzące mecze ligi (najbliższa kolejka i dalsze, do [DAYS_AHEAD] dni; API-Football – 20 najbliższych), wg godziny. */
    suspend fun upcoming(l: Scores.League, force: Boolean = false): List<Scores.Match> = (
        if (af(l)) cached("afn:" + l.id, TTL_MS, force) { afList(l, "next=20") }
        else if (l.espn != null) espnDays(l, 0..DAYS_AHEAD, force) else emptyList()
        ).filter { it.state != Scores.State.POST }.sortedBy { it.start }

    /** Ostatnie zakończone mecze ligi (najnowsze pierwsze). */
    suspend fun recent(l: Scores.League, force: Boolean = false): List<Scores.Match> = (
        if (af(l)) cached("afl:" + l.id, TTL_MS, force) { afList(l, "last=20") }
        else if (l.espn != null) espnDays(l, -DAYS_BACK..0, force) else emptyList()
        ).filter { it.state == Scores.State.POST }.sortedByDescending { it.start }

    // ---------------- terminarz drużyny ----------------

    /** Ostatnie [TEAM_PAST] wyników i [TEAM_NEXT] najbliższych meczów drużyny w lidze (rosnąco wg daty). */
    suspend fun team(l: Scores.League, teamId: String, force: Boolean = false): List<Scores.Match> = cached("team:${l.id}:$teamId" + af(l), TTL_MS, force) {
        val all = if (af(l)) {
            fun list(q: String) = Scores.afFixtures(afJson("/fixtures?team=$teamId&league=${l.af}&season=${Scores.currentSeason()}&$q&timezone=${TimeZone.getDefault().id}"), mapOf(l.af to l))
            list("last=$TEAM_PAST") + list("next=$TEAM_NEXT")
        } else if (l.espn != null) {
            val base = "${Scores.espnBase}/${l.espn}/teams/$teamId/schedule"
            runCatching { Scores.espnEvents(getJson(base), l) }.getOrDefault(emptyList()) + Scores.espnEvents(getJson("$base?fixture=true"), l)
        } else emptyList()
        val sorted = all.distinctBy { it.id }.sortedBy { it.start }
        sorted.filter { it.state == Scores.State.POST }.takeLast(TEAM_PAST) + sorted.filter { it.state != Scores.State.POST }.take(TEAM_NEXT)
    }

    // ---------------- źródła sekcji ----------------

    /** Parametr sekcji drużyny: `liga|idDrużyny|nazwa`. */
    class TeamRef(val league: Scores.League, val teamId: String, val name: String)
    fun teamArg(l: Scores.League, teamId: String, name: String) = l.id + "|" + teamId + "|" + name
    fun teamOf(arg: String): TeamRef? {
        val p = arg.split('|', limit = 3)
        val l = Scores.league(p.getOrNull(0).orEmpty()) ?: return null
        val id = p.getOrNull(1).orEmpty(); if (id.isBlank()) return null
        return TeamRef(l, id, p.getOrNull(2).orEmpty())
    }
}
