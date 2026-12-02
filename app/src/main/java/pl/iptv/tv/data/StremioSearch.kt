package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject

/**
 * (7.39) Wyszukiwanie Stremio na żywo – po polsku i po angielsku:
 *  1. katalogi wyszukiwania włączonych wtyczek (Cinemeta pierwsza) – od razu, każda wtyczka niezależnie ([WAVE_MS] na resztę);
 *  2. tłumaczenie frazy w locie ([translate]): z kluczem TMDB – `/search/multi` (`pl-PL`: polski tytuł ↔ oryginalny), bez klucza –
 *     polska Wikipedia (`prefixsearch` + `langlinks`: polski tytuł → angielski); przetłumaczone tytuły idą ponownie do Cinemety,
 *     więc „Szybcy i wściekli” znajduje „The Fast and the Furious”, a wynik dostaje polską nazwę;
 *  3. układ ([arrange]): najtrafniejsze pierwsze, części jednej serii filmów obok siebie (najnowsza z lewej), seriale bez
 *     powtórzeń (jeden kafelek na serial – nie każdy sezon osobno); liczba sezonów dociągana w tle ([seasons]).
 * Wyniki fraz w pamięci ([CACHE_TTL_MS]) – powrót do frazy i cofnięta litera pokazują się natychmiast. Sieć na Dispatchers.IO.
 */
object StremioSearch {
    const val MIN_CHARS = 2
    const val DEBOUNCE_MS = 220L
    /** Limit jednej wtyczki / tłumaczenia; po tym czasie wyniki są pokazywane bez spóźnialskich. */
    const val ADDON_TIMEOUT_MS = 6_000L
    const val TRANSLATE_TIMEOUT_MS = 3_500L
    const val CACHE_TTL_MS = 10 * 60_000L
    const val CACHE_MAX = 40
    const val MAX_PER_TYPE = 60
    const val SUGGEST_MAX = 8
    /** Ile seriali dostaje liczbę sezonów (pierwsze wiersze siatki) i ile zapytań naraz. */
    const val SEASONS_FOR = 14
    const val SEASONS_PARALLEL = 4

    /** Adres polskiej Wikipedii (testy podmieniają); pusty – tłumaczenie bez klucza TMDB wyłączone. */
    @Volatile var wikiBase = if (android.os.Build.FINGERPRINT == "robolectric") "" else "https://pl.wikipedia.org/w/api.php"

    /** Wyniki frazy: [movies] i [series] już ułożone; [names] – polskie / alternatywne tytuły (id → nazwa); [loading] – jeszcze dochodzą. */
    data class Results(val query: String = "", val movies: List<StremioMetaPreview> = emptyList(), val series: List<StremioMetaPreview> = emptyList(),
                       val suggestions: List<String> = emptyList(), val loading: Boolean = false) {
        val empty get() = movies.isEmpty() && series.isEmpty()
        /** Zakładka na górze: rodzaj z trafniejszym pierwszym wynikiem (remis / brak – filmy). */
        fun firstType(): String {
            val m = movies.firstOrNull()?.let { score(query, it.name) } ?: -1
            val s = series.firstOrNull()?.let { score(query, it.name) } ?: -1
            return if (s > m) "series" else "movie"
        }
    }

    /** Tytuł w dwóch językach z TMDB / Wikipedii: [local] – po polsku, [original] – oryginalny (zwykle angielski). */
    data class Translation(val local: String, val original: String, val type: String = "", val year: String = "")

    // ---------------- tekst ----------------

    private val MARKS = Regex("\\p{M}+")
    private val NON_WORD = Regex("[^a-z0-9]+")

    /** Małe litery, bez polskich znaków i akcentów, same litery / cyfry rozdzielone spacją. */
    fun norm(s: String): String = NON_WORD.replace(MARKS.replace(java.text.Normalizer.normalize(s.lowercase().replace('ł', 'l'), java.text.Normalizer.Form.NFD), ""), " ").trim()

    /** Trafność tytułu [name] dla frazy [q] (0–100): cały tytuł, początek tytułu, wszystkie słowa (początki), fragment, inne. */
    fun score(q: String, name: String): Int {
        val a = norm(q); val b = norm(name)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        if (b.startsWith("$a ")) return 85
        if (b.startsWith(a)) return 78
        val words = b.split(' ')
        val qw = a.split(' ')
        if (qw.all { w -> words.any { it.startsWith(w) } }) return if (words.firstOrNull()?.startsWith(qw.first()) == true) 68 else 60
        if (b.contains(a)) return 45
        val hit = qw.count { w -> words.any { it.startsWith(w) } }
        return if (hit > 0) 20 + 10 * hit / qw.size else 5
    }

    private val TAIL = Regex("""\s+(?:(?:part|czesc|chapter|rozdzial|vol|volume|episode|epizod)\s+)?(?:\d{1,2}|[ivx]{1,4})$""")
    private val SEASON = Regex("""\s+(?:season|sezon|series|seria|s)\s*\d{1,2}.*$|\s+\d{1,2}\s*(?:season|sezon)$""")
    private val ARTICLE = Regex("""^(?:the|a|an)\s+""")

    /**
     * Klucz serii filmów: tytuł bez podtytułu (po „:” / „ – ”), numeru części („2”, „II”, „Part 3”, „Część 2”) i przedimka.
     * „Shrek 2”, „Shrek: Forever After” i „Shrek” → „shrek”. Pusty wynik – cały tytuł.
     */
    fun franchiseKey(name: String): String {
        val cut = name.substringBefore(":").let { h -> listOf(" - ", " – ", " — ").fold(h) { acc, sep -> acc.substringBefore(sep) } }
        var k = norm(cut)
        repeat(2) { k = TAIL.replace(k, "") }
        k = ARTICLE.replace(k, "").trim()
        return k.ifEmpty { norm(name) }
    }

    /** Klucz serialu: tytuł bez „Sezon 2” / „Season 3” / „S02” – wszystkie sezony tego samego serialu to jeden kafelek. */
    fun seriesKey(name: String): String = ARTICLE.replace(SEASON.replace(norm(name), ""), "").trim().ifEmpty { norm(name) }

    fun yearOf(m: StremioMetaPreview): Int = (m.released.take(4).toIntOrNull() ?: m.releaseInfo.take(4).toIntOrNull()) ?: 0

    // ---------------- układ wyników (czyste – testy) ----------------

    /**
     * Filmy: najtrafniejsze pierwsze ([score], przy remisie kolejność źródła – popularność); części jednej serii ([franchiseKey];
     * także tytuł zaczynający się od nazwy serii, gdy sama seria jest w wynikach albo jest szukaną frazą) stoją obok siebie w
     * miejscu najtrafniejszej z nich, od najnowszej (z lewej) do najstarszej. [alt] – dodatkowe nazwy pozycji (id → polski /
     * oryginalny tytuł) liczone do trafności. Bez powtórzeń (id).
     */
    fun arrange(q: String, items: List<StremioMetaPreview>, alt: Map<String, String> = emptyMap()): List<StremioMetaPreview> {
        val list = items.distinctBy { it.id }
        if (list.isEmpty()) return list
        val nq = norm(q)
        fun best(m: StremioMetaPreview) = maxOf(score(q, m.name), alt[m.id]?.let { score(q, it) } ?: 0)
        // klucz serii z nazwy oryginalnej, gdy jest znana (polskie i angielskie tytuły części tej samej serii trafiają razem)
        val keys = list.associate { it.id to franchiseKey(alt[it.id] ?: it.name) }
        val roots = keys.values.toSet()
        val topKey = list.maxByOrNull(::best)?.let { keys.getValue(it.id) }.orEmpty()
        // seria „korzeń”: krótszy klucz, od którego zaczyna się dłuższy („alien” ← „alien resurrection”) – tylko dla serii związanej z frazą
        fun rootOf(k: String): String {
            val r = roots.filter { it.length >= 4 && it != k && k.startsWith("$it ") && (nq.startsWith(it) || it.startsWith(nq) || it == topKey) }.minByOrNull { it.length }
            return r ?: k
        }
        val groups = LinkedHashMap<String, MutableList<StremioMetaPreview>>()
        list.forEach { groups.getOrPut(rootOf(keys.getValue(it.id))) { mutableListOf() }.add(it) }
        val order = list.withIndex().associate { it.value.id to it.index }
        return groups.values
            .sortedWith(compareByDescending<MutableList<StremioMetaPreview>> { g -> g.maxOf(::best) }.thenBy { g -> g.minOf { order.getValue(it.id) } })
            .flatMap { g -> if (g.size == 1) g else g.sortedWith(compareByDescending<StremioMetaPreview> { yearOf(it).let { y -> if (y == 0) -1 else y } }.thenBy { order.getValue(it.id) }) }
    }

    /**
     * Seriale: jeden kafelek na serial ([seriesKey] + pierwszy rok) – z powtórzeń zostaje pozycja z identyfikatorem IMDb (tt…),
     * potem z plakatem, potem najstarsza (pierwszy sezon); kolejność – trafność jak w [arrange] (bez łączenia w serie).
     */
    fun arrangeSeries(q: String, items: List<StremioMetaPreview>, alt: Map<String, String> = emptyMap()): List<StremioMetaPreview> {
        val order = items.withIndex().associate { it.value.id to it.index }
        fun best(m: StremioMetaPreview) = maxOf(score(q, m.name), alt[m.id]?.let { score(q, it) } ?: 0)
        val picked = items.distinctBy { it.id }.groupBy { seriesKey(it.name) }.values.map { g ->
            g.sortedWith(compareBy<StremioMetaPreview>({ if (it.id.startsWith("tt")) 0 else 1 }, { if (it.poster.isBlank()) 1 else 0 }, { yearOf(it).let { y -> if (y == 0) 9999 else y } })).first()
        }
        return picked.sortedWith(compareByDescending<StremioMetaPreview> { best(it) }.thenBy { order.getValue(it.id) })
    }

    /** „1 sezon”, „3 sezony”, „5 sezonów”. */
    fun seasonsLabel(n: Int): String = "$n " + when {
        n == 1 -> "sezon"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "sezony"
        else -> "sezonów"
    }

    /** Podpis kafelka serialu: rok pierwszego sezonu i liczba sezonów („2008 • 5 sezonów”); bez liczby – sam rok. */
    fun seriesNote(m: StremioMetaPreview, seasons: Int?): String =
        listOfNotNull(m.releaseInfo.take(4).ifBlank { null }, seasons?.takeIf { it > 0 }?.let(::seasonsLabel)).joinToString(" • ")

    // ---------------- tłumaczenie frazy ----------------

    private val client get() = StremioApi.client()

    /** Tytuły pasujące do frazy [q] w obu językach (do [limit]): TMDB z kluczem, inaczej polska Wikipedia. Błąd / brak – pusto. */
    suspend fun translate(q: String, limit: Int = 6): List<Translation> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(TRANSLATE_TIMEOUT_MS) {
            runCatching { if (StremioTmdb.available) StremioTmdb.searchTitles(q, limit) else wiki(q, limit) }.getOrDefault(emptyList())
        } ?: emptyList()
    }

    private val PAREN = Regex("""\s*\([^)]*\)\s*$""")

    /** Polska Wikipedia: hasła zaczynające się od frazy + ich angielskie odpowiedniki (`langlinks`); bez nawiasu ujednoznaczniającego. */
    private fun wiki(q: String, limit: Int): List<Translation> {
        val base = wikiBase.ifBlank { return emptyList() }
        val url = base.toHttpUrl().newBuilder().addQueryParameter("action", "query").addQueryParameter("format", "json")
            .addQueryParameter("generator", "prefixsearch").addQueryParameter("gpssearch", q).addQueryParameter("gpslimit", "8")
            .addQueryParameter("prop", "langlinks").addQueryParameter("lllang", "en").addQueryParameter("lllimit", "max").addQueryParameter("redirects", "1").build()
        return client.newCall(Request.Builder().url(url).header("User-Agent", "D-iptv-Player/7 (search)").build()).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            parseWiki(r.body?.string().orEmpty(), limit)
        }
    }

    /** Odpowiedź Wikipedii → pary (polski tytuł, angielski tytuł) w kolejności trafności (`index`). */
    fun parseWiki(body: String, limit: Int = 6): List<Translation> = runCatching {
        val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        pages.keys().asSequence().mapNotNull { pages.optJSONObject(it) }.sortedBy { it.optInt("index", 99) }.mapNotNull { p ->
            val en = p.optJSONArray("langlinks")?.optJSONObject(0)?.optString("*").orEmpty()
            val pl = PAREN.replace(p.optString("title"), "")
            if (en.isBlank() || pl.isBlank()) null else {
                val type = when { Regex("""\((?:[^)]*\s)?(?:TV series|miniseries|serial)[^)]*\)""", RegexOption.IGNORE_CASE).containsMatchIn(en) -> "series"
                    Regex("""\((?:[^)]*\s)?film[^)]*\)""", RegexOption.IGNORE_CASE).containsMatchIn(en) -> "movie"; else -> "" }
                Translation(pl, PAREN.replace(en, ""), type, Regex("""\((\d{4})""").find(en)?.groupValues?.get(1).orEmpty())
            }
        }.distinctBy { norm(it.original) }.take(limit).toList()
    }.getOrDefault(emptyList())

    // ---------------- wyszukiwanie ----------------

    private val cache = object : LinkedHashMap<String, Pair<Long, Results>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, Results>>) = size > CACHE_MAX
    }
    private fun key(q: String) = StremioTmdb.language() + "|" + StremioTmdb.available + "|" + norm(q)
    fun cached(q: String): Results? = synchronized(cache) { cache[key(q)] }?.takeIf { System.currentTimeMillis() - it.first < CACHE_TTL_MS }?.second
    fun clearCache() { synchronized(cache) { cache.clear() }; synchronized(seasonCache) { seasonCache.clear() } }

    /** Źródło katalogów (testy podmieniają): wtyczka + katalog + fraza → pozycje. */
    @Volatile var catalog: suspend (StremioAddon, StremioAddon.Catalog, String) -> List<StremioMetaPreview> = { a, c, q -> StremioApi.catalog(a, c, q) }
    /** Katalogi ukryte w wynikach (wtyczki usługowe – debrid, torrenty); ustawiane przez ekran Stremio. */
    @Volatile var hidden: (StremioAddon, StremioAddon.Catalog) -> Boolean = { _, _ -> false }

    /**
     * Wyniki frazy [q] przyrostowo (każda wtyczka i tłumaczenie dopisują się, gdy przyjdą; nowa fraza anuluje zbieranie):
     * najpierw pamięć, potem sieć. Ostatnia emisja ma `loading = false`.
     */
    fun search(q: String): Flow<Results> = channelFlow {
        val query = q.trim()
        if (query.length < MIN_CHARS) { send(Results(query)); return@channelFlow }
        cached(query)?.let { send(it); return@channelFlow }
        val movies = ArrayList<StremioMetaPreview>(); val series = ArrayList<StremioMetaPreview>()
        val alt = HashMap<String, String>()                 // id → druga nazwa (polska / oryginalna)
        val local = HashMap<String, String>()               // norm(oryginalny tytuł) → polski tytuł
        var trans: List<Translation> = emptyList()
        val lock = Any()
        fun snapshot(loading: Boolean): Results = synchronized(lock) {
            fun named(l: List<StremioMetaPreview>) = l.map { m -> local[norm(m.name)]?.takeIf { it.isNotBlank() && norm(it) != norm(m.name) }?.let { pl -> alt[m.id] = m.name; m.copy(name = pl) } ?: m }
            val mv = arrange(query, named(movies), alt).take(MAX_PER_TYPE)
            val sr = arrangeSeries(query, named(series), alt).take(MAX_PER_TYPE)
            val sug = (trans.flatMap { listOf(it.local, it.original) } + (mv.take(4) + sr.take(4)).sortedByDescending { score(query, it.name) }.map { it.name })
                .filter { it.isNotBlank() && norm(it) != norm(query) }.distinctBy { norm(it) }.take(SUGGEST_MAX)
            Results(query, mv, sr, sug, loading)
        }
        fun add(type: String, list: List<StremioMetaPreview>) = synchronized(lock) {
            list.forEach { m -> if (m.id.isBlank() || m.name.isBlank()) return@forEach
                val into = if ((m.type.ifBlank { type }) == "series") series else if (m.type.ifBlank { type } == "movie") movies else return@forEach
                if (into.none { it.id == m.id }) into += m }
        }
        val addons = runCatching { StremioStore.enabledAddons() }.getOrDefault(emptyList())
        val cats = addons.flatMap { a -> a.searchCatalogs.filter { (it.type == "movie" || it.type == "series") && !hidden(a, it) }.map { a to it } }
            .sortedBy { (a, _) -> if (a.transportUrl == StremioApi.CINEMETA) 0 else 1 }.take(8)
        val cinemeta = cats.filter { it.first.transportUrl == StremioApi.CINEMETA }
        suspend fun ask(a: StremioAddon, c: StremioAddon.Catalog, text: String) =
            runCatching { withTimeoutOrNull(ADDON_TIMEOUT_MS) { catalog(a, c, text) } }.getOrNull().orEmpty()
        coroutineScope {
            // 1. wtyczki – każda osobno, wynik od razu na ekran
            cats.forEach { (a, c) -> launch(Dispatchers.IO) { val l = ask(a, c, query); if (l.isNotEmpty()) { add(c.type, l); send(snapshot(true)) } } }
            // 2. tłumaczenie frazy → te same katalogi Cinemety z tytułem w drugim języku (polski ↔ oryginalny)
            launch(Dispatchers.IO) {
                val t = translate(query)
                if (t.isEmpty()) return@launch
                synchronized(lock) { trans = t; if (StremioTmdb.polishWanted) t.forEach { if (it.local.isNotBlank()) local[norm(it.original)] = it.local } }
                send(snapshot(true))
                val extra = t.filter { score(query, it.local) >= 45 || score(query, it.original) >= 45 }.map { it.original }
                    .filter { norm(it) != norm(query) && it.isNotBlank() }.distinctBy { norm(it) }.take(3)
                extra.forEach { title -> (if (cinemeta.isNotEmpty()) cinemeta else cats.take(2)).forEach { (a, c) ->
                    launch { val l = ask(a, c, title).filter { score(title, it.name) >= 60 }; if (l.isNotEmpty()) { add(c.type, l); send(snapshot(true)) } } } }
            }
        }
        val done = snapshot(false)
        if (!done.empty) synchronized(cache) { cache[key(query)] = System.currentTimeMillis() to done }
        send(done)
    }

    // ---------------- liczba sezonów ----------------

    private val seasonCache = HashMap<String, Int>()
    fun seasonsCached(id: String): Int? = synchronized(seasonCache) { seasonCache[id] }
    /** Źródło metadanych serialu (testy podmieniają): id → liczba sezonów albo null. */
    @Volatile var seasonSource: suspend (StremioMetaPreview) -> Int? = { m -> fetchSeasons(m) }

    private suspend fun fetchSeasons(m: StremioMetaPreview): Int? {
        StremioTmdb.parseTmdbId(m.id)?.let { (kind, id) -> if (kind == "tv") return StremioTmdb.seasonCount(id) }
        val a = StremioStore.enabledAddons().firstOrNull { it.transportUrl == StremioApi.CINEMETA } ?: return null
        val meta = withTimeoutOrNull(ADDON_TIMEOUT_MS) { StremioApi.meta(a, "series", m.id) } ?: return null
        return meta.videos.filter { it.season > 0 }.maxOfOrNull { it.season }
    }

    /**
     * Liczba sezonów pierwszych [SEASONS_FOR] seriali z [list] (z pamięci od razu, reszta w tle – najwyżej [SEASONS_PARALLEL]
     * zapytań naraz); [onEach] – po każdym poznanym serialu (id, liczba). Błędy pomijane po cichu.
     */
    suspend fun seasons(list: List<StremioMetaPreview>, onEach: suspend (String, Int) -> Unit) = coroutineScope {
        val gate = Semaphore(SEASONS_PARALLEL)
        list.take(SEASONS_FOR).filter { seasonsCached(it.id) == null && !M3uVod.isM3uId(it.id) }.map { m ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val n = runCatching { seasonSource(m) }.getOrNull()?.takeIf { it > 0 } ?: return@withPermit
                    synchronized(seasonCache) { if (seasonCache.size > 400) seasonCache.clear(); seasonCache[m.id] = n }
                    onEach(m.id, n)
                }
            }
        }.forEach { it.await() }
    }
}
