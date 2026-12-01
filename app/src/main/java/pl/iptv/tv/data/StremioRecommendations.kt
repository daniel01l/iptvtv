package pl.iptv.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * (7.34) Tytuł bazowy gustu użytkownika („Dopasowane dla Ciebie”). Pola opisowe ([genres], [cast], [director], [year],
 * [rating], [description]) uzupełnia silnik z metadanych Cinemety (angielskie nazwy gatunków – wspólny słownik z katalogami);
 * [auto] – tytuł wykryty z historii obejrzanych (nie jest zapisywany).
 */
data class TasteSeed(
    val imdbId: String, val title: String, val type: String, val posterUrl: String = "",
    val genres: List<String> = emptyList(), val cast: List<String> = emptyList(), val director: List<String> = emptyList(),
    val year: Int = 0, val rating: Double = 0.0, val description: String = "", val auto: Boolean = false,
) {
    val enriched: Boolean get() = genres.isNotEmpty()

    fun toJson(): JSONObject = JSONObject().put("id", imdbId).put("title", title).put("type", type).put("poster", posterUrl)
        .put("genres", JSONArray(genres)).put("cast", JSONArray(cast)).put("director", JSONArray(director))
        .put("year", year).put("rating", rating).put("desc", description)

    companion object {
        private fun strs(a: JSONArray?) = a?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
        fun fromJson(o: JSONObject) = TasteSeed(o.optString("id"), o.optString("title"), o.optString("type", "movie"), o.optString("poster"),
            strs(o.optJSONArray("genres")), strs(o.optJSONArray("cast")), strs(o.optJSONArray("director")),
            o.optInt("year"), o.optDouble("rating", 0.0), o.optString("desc"))

        fun of(m: StremioMetaPreview) = TasteSeed(m.id.substringBefore(':'), m.name, if (m.type == "series") "series" else "movie", m.poster,
            year = m.releaseInfo.take(4).toIntOrNull() ?: 0, rating = m.imdbRating.toDoubleOrNull() ?: 0.0)
    }
}

/** (7.34) Preferencje rekomendacji: tytuły bazowe, auto-uczenie z obejrzanych, odrzucone („Nie interesuje mnie / Już widziałem”). */
data class TastePrefs(
    val seedItems: List<TasteSeed> = emptyList(),
    val autoIncludeWatched: Boolean = true,
    val dismissedIds: Set<String> = emptySet(),
)

/**
 * (7.34) Trwały magazyn preferencji rekomendacji ([Prefs.stremioTaste] – JSON, jak pozostałe preferencje Stremio) eksponowany
 * przez [state] (StateFlow): ekran Stremio i konfigurator odświeżają się po każdej zmianie. Zapis przy każdej zmianie.
 */
object StremioTaste {
    /** Minimum tytułów bazowych, od którego liczone są rekomendacje. */
    const val MIN_SEEDS = 3
    const val MAX_SEEDS = 30
    const val MAX_DISMISSED = 1000

    private val flow = MutableStateFlow(TastePrefs())
    @Volatile private var loaded = false

    val state: StateFlow<TastePrefs> get() { ensure(); return flow }
    val prefs: TastePrefs get() = state.value

    private fun ensure() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            flow.value = runCatching { parse(Prefs.stremioTaste) }.getOrDefault(TastePrefs())
            loaded = true
        }
    }

    fun parse(json: String): TastePrefs {
        if (json.isBlank()) return TastePrefs()
        val o = JSONObject(json)
        val seeds = o.optJSONArray("seeds")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { TasteSeed.fromJson(it) } }.orEmpty().filter { it.imdbId.isNotBlank() }
        val dis = o.optJSONArray("dismissed")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
        return TastePrefs(seeds, o.optBoolean("auto", true), LinkedHashSet(dis))
    }

    fun encode(p: TastePrefs): String = JSONObject().put("seeds", JSONArray().apply { p.seedItems.forEach { put(it.toJson()) } })
        .put("auto", p.autoIncludeWatched).put("dismissed", JSONArray(p.dismissedIds.toList())).toString()

    private fun update(change: (TastePrefs) -> TastePrefs) {
        ensure()
        synchronized(this) {
            val next = change(flow.value)
            if (next == flow.value) return
            runCatching { Prefs.stremioTaste = encode(next) }
            flow.value = next
        }
    }

    /** Identyfikator tytułu bez części odcinka („tt0903747:1:2” → „tt0903747”). */
    fun baseId(id: String) = id.substringBefore(':')

    /** Tytuł nadaje się na wzorzec gustu: pozycja katalogów Stremio (nie z listy M3U, nie zastępcze id TMDB). */
    fun canSeed(id: String) = id.isNotBlank() && !M3uVod.isM3uId(id) && !StremioTmdb.isTmdbId(id)

    fun isSeed(id: String) = prefs.seedItems.any { it.imdbId == baseId(id) }

    /** Dodaje tytuł bazowy (najnowszy na początku; ten sam tytuł – bez duplikatu). Zwraca false, gdy lista jest pełna. */
    fun addSeed(s: TasteSeed): Boolean {
        if (isSeed(s.imdbId)) return true
        if (prefs.seedItems.size >= MAX_SEEDS) return false
        update { it.copy(seedItems = listOf(s.copy(auto = false)) + it.seedItems, dismissedIds = it.dismissedIds - s.imdbId) }
        return true
    }

    fun removeSeed(id: String) = update { p -> p.copy(seedItems = p.seedItems.filter { it.imdbId != baseId(id) }) }

    /** Przełącza obecność tytułu we wzorcu; zwraca true, gdy jest teraz tytułem bazowym. */
    fun toggleSeed(m: StremioMetaPreview): Boolean = if (isSeed(m.id)) { removeSeed(m.id); false } else addSeed(TasteSeed.of(m))

    /** Uzupełnione metadane tytułów bazowych (gatunki, obsada…) – zapis bez zmiany kolejności. */
    fun replaceSeeds(enriched: List<TasteSeed>) {
        val by = enriched.filter { !it.auto }.associateBy { it.imdbId }
        if (by.isEmpty()) return
        update { p -> p.copy(seedItems = p.seedItems.map { by[it.imdbId] ?: it }) }
    }

    fun setAutoIncludeWatched(on: Boolean) = update { it.copy(autoIncludeWatched = on) }

    /** „Odrzuć (nie pokazuj)” – tytuł znika z rekomendacji do czasu [resetDismissed]. */
    fun dismiss(id: String) = update { p -> p.copy(dismissedIds = LinkedHashSet((p.dismissedIds + baseId(id)).toList().takeLast(MAX_DISMISSED))) }

    fun resetDismissed() = update { it.copy(dismissedIds = emptySet()) }

    fun resetForTest() { synchronized(this) { flow.value = TastePrefs(); loaded = false } }
}

/**
 * (7.34) Lokalny silnik rekomendacji „Dopasowane dla Ciebie”: wielokryterialne podobieństwo kandydatów z katalogów Cinemety
 * do tytułów bazowych ([StremioTaste]; przy mniej niż [StremioTaste.MIN_SEEDS] ręcznych – uzupełnianych z historii obejrzanych,
 * gdy włączone auto-uczenie).
 *
 * Wagi: gatunki i słowa kluczowe fabuły [W_GENRE] 45 %, wspólny reżyser / twórca / obsada [W_PEOPLE] 25 %, dekada i ocena IMDb
 * [W_ERA] 15 %, format (film / serial) i tematyka opisu [W_FORMAT] 15 %. Wynik kandydata = 70 % najlepszego dopasowania do
 * jednego tytułu bazowego + 30 % średniej po wszystkich (tytuł pasujący do całego gustu wygrywa z pasującym do jednego).
 *
 * Praca na [Dispatchers.IO], sieć najwyżej [PARALLEL] zapytań naraz ([Semaphore]), wynik w pamięci i w pliku
 * `stremio_reco.json` (cacheDir) na [CACHE_TTL_MS] 24 h – klucz: zestaw tytułów bazowych. Odrzucone tytuły są filtrowane przy
 * odczycie (odrzucenie nie wymaga ponownego liczenia).
 */
object StremioRecommendationEngine {
    const val W_GENRE = 0.45; const val W_PEOPLE = 0.25; const val W_ERA = 0.15; const val W_FORMAT = 0.15
    const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
    const val PARALLEL = 3
    const val MAX_RESULTS = 60
    /** Ile gatunków profilu zasila kandydatów i ilu najlepszych kandydatów dostaje pełne metadane (obsada, reżyser). */
    const val PROFILE_GENRES = 4; const val REFINE = 36
    /** Tytuły z historii dobierane automatycznie – łącznie z ręcznymi najwyżej tyle. */
    const val AUTO_TOTAL = 6
    /** „Ukryte perełki”: ocena co najmniej [GEM_RATING] i poza czołówką popularności ([POPULAR_TOP] pierwszych pozycji katalogu „top”). */
    const val GEM_RATING = 7.2; const val POPULAR_TOP = 40
    const val MIN_PERCENT = 35; const val MAX_PERCENT = 99
    private const val NET_TIMEOUT_MS = 12_000L

    const val FILTER_ALL = 0; const val FILTER_MOVIES = 1; const val FILTER_SERIES = 2; const val FILTER_GEMS = 3
    val FILTER_NAMES = listOf("Wszystkie", "Filmy", "Seriale", "Ukryte perełki")

    /** Rekomendacja: tytuł, procent dopasowania, tytuł bazowy, do którego jest najbardziej podobna, i wspólny gatunek. */
    data class Recommendation(val meta: StremioMetaPreview, val percent: Int, val seedId: String, val seedTitle: String,
                              val genre: String, val gem: Boolean) {
        /** Krótkie uzasadnienie, np. „Podobne do: Incepcja • Sci-Fi”. */
        val reason: String get() = "Podobne do: $seedTitle" + (genrePl(genre).ifBlank { null }?.let { " • $it" } ?: "")
    }

    /** Wynik: [ready] – jest co najmniej [StremioTaste.MIN_SEEDS] tytułów bazowych (ręcznych + z historii). */
    data class Result(val ready: Boolean, val seeds: List<TasteSeed>, val items: List<Recommendation>)

    /** Podgląd gustu w konfiguratorze: dominujące gatunki (z udziałem %), klimat i dominująca dekada. */
    data class Profile(val genres: List<Pair<String, Int>>, val mood: String, val decade: Int)

    private class Cache(val sig: String, val ts: Long, val items: List<Recommendation>)
    @Volatile private var cache: Cache? = null
    private var dir: File? = null
    private val lock = Mutex()
    private val net = Semaphore(PARALLEL)
    private val metaCache = HashMap<String, StremioMeta?>()
    @Volatile private var cinemeta: StremioAddon? = null

    /** Do testów: zegar, licznik przeliczeń. */
    var now: () -> Long = { System.currentTimeMillis() }
    @Volatile var computes = 0; private set

    fun init(c: Context) { if (dir == null) dir = c.applicationContext.cacheDir }

    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** Przeliczenie w tle po zmianie wzorca (np. z ekranu szczegółów) – tablica po powrocie ma wynik w pamięci. Robolectric – pomijane. */
    fun refreshInBackground() {
        if (android.os.Build.FINGERPRINT == "robolectric") return
        background.launch { runCatching { recommend() } }
    }

    fun invalidate() { cache = null; runCatching { file()?.delete() } }

    fun resetForTest() { cache = null; computes = 0; synchronized(metaCache) { metaCache.clear() }; cinemeta = null; now = { System.currentTimeMillis() } }

    // ---------------- słowniki ----------------

    /** Gatunki katalogów Cinemety (parametr `genre`). */
    val CATALOG_GENRES = setOf("Action", "Adventure", "Animation", "Biography", "Comedy", "Crime", "Documentary", "Drama", "Family",
        "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Sport", "Thriller", "War", "Western")

    private val GENRE_PL = mapOf("Action" to "Akcja", "Adventure" to "Przygodowy", "Animation" to "Animacja", "Biography" to "Biograficzny",
        "Comedy" to "Komedia", "Crime" to "Kryminał", "Documentary" to "Dokumentalny", "Drama" to "Dramat", "Family" to "Familijny",
        "Fantasy" to "Fantasy", "History" to "Historyczny", "Horror" to "Horror", "Mystery" to "Tajemnica", "Romance" to "Romans",
        "Sci-Fi" to "Sci-Fi", "Sport" to "Sportowy", "Thriller" to "Thriller", "War" to "Wojenny", "Western" to "Western",
        "Music" to "Muzyczny", "Musical" to "Musical")

    private val GENRE_ALIASES = mapOf("science fiction" to "Sci-Fi", "sci-fi & fantasy" to "Sci-Fi", "action & adventure" to "Action",
        "war & politics" to "War", "kids" to "Family", "tv movie" to "Drama", "suspense" to "Thriller", "film-noir" to "Crime",
        "akcja" to "Action", "przygodowy" to "Adventure", "animacja" to "Animation", "biograficzny" to "Biography", "komedia" to "Comedy",
        "kryminał" to "Crime", "dokumentalny" to "Documentary", "dramat" to "Drama", "familijny" to "Family", "historyczny" to "History",
        "tajemnica" to "Mystery", "romans" to "Romance", "sportowy" to "Sport", "wojenny" to "War", "muzyczny" to "Music")

    /** Nazwa gatunku w słowniku Cinemety (angielska); nieznana – bez zmian. */
    fun normGenre(g: String): String {
        val t = g.trim()
        GENRE_ALIASES[t.lowercase()]?.let { return it }
        return CATALOG_GENRES.firstOrNull { it.equals(t, true) } ?: t
    }

    /** Polska nazwa gatunku (interfejs jest po polsku – tłumaczy go warstwa I18n); nieznany – bez zmian. */
    fun genrePl(g: String): String = GENRE_PL[g] ?: g

    private val MOODS = listOf(
        setOf("Horror", "Thriller") to "mroczny, trzymający w napięciu",
        setOf("Crime", "Mystery") to "kryminalny, pełen zagadek",
        setOf("Sci-Fi", "Fantasy") to "widowiskowy, fantastyczny",
        setOf("Action", "Adventure") to "dynamiczny, przygodowy",
        setOf("Comedy") to "lekki, zabawny",
        setOf("Romance") to "romantyczny",
        setOf("Drama") to "emocjonalny, poważny",
        setOf("Animation", "Family") to "rodzinny",
        setOf("Documentary", "History", "Biography") to "oparty na faktach",
        setOf("War", "Western") to "surowy, epicki",
    )

    private val STOP = setOf("that", "this", "with", "from", "their", "they", "them", "when", "after", "into", "about", "which", "while", "where",
        "have", "will", "must", "been", "what", "than", "whose", "his", "her", "who", "the", "and", "for", "are", "but", "not", "one", "two",
        "young", "life", "lives", "find", "finds", "must", "soon", "become", "becomes", "world", "story", "series", "film", "movie", "year", "years",
        "new", "man", "woman", "himself", "herself", "against", "between", "through", "before", "over", "only", "also", "being", "more", "most",
        "który", "która", "które", "przez", "kiedy", "gdzie", "jest", "oraz", "jego", "jej", "się", "aby", "nich", "tego", "także", "wraz")

    /** Słowa kluczowe opisu / tytułu: wyrazy od 4 liter bez słów pustych (ang. / pol.), najwyżej 60. */
    private val WORD_SPLIT = Regex("[^\\p{L}]+")
    fun keywords(text: String): Set<String> = text.lowercase().split(WORD_SPLIT).asSequence()
        .filter { it.length >= 4 && it !in STOP }.take(60).toHashSet()

    // ---------------- tytuły bazowe ----------------

    /**
     * Tytuły bazowe do liczenia: ręczne z [p], a gdy jest ich mniej niż [StremioTaste.MIN_SEEDS] i włączone auto-uczenie –
     * także ukończone filmy i oglądane seriale z historii Stremio (najnowsze pierwsze, bez odrzuconych, łącznie do [AUTO_TOTAL]).
     */
    suspend fun effectiveSeeds(p: TastePrefs = StremioTaste.prefs): List<TasteSeed> {
        val manual = p.seedItems
        if (manual.size >= StremioTaste.MIN_SEEDS || !p.autoIncludeWatched) return manual
        val have = manual.mapTo(HashSet()) { it.imdbId }
        val movies = StremioStore.progress(200).filter { it.finished && it.type == "movie" }
            .map { it.updatedAt to TasteSeed(StremioTaste.baseId(it.metaId), it.name, "movie", it.poster, auto = true) }
        val series = StremioStore.allWatched().groupBy { it.metaId }.map { (id, l) ->
            val last = l.maxByOrNull { it.watchedAt }!!
            last.watchedAt to TasteSeed(StremioTaste.baseId(id), last.name, "series", last.poster, auto = true)
        }
        val auto = (movies + series).sortedByDescending { it.first }.map { it.second }
            .filter { StremioTaste.canSeed(it.imdbId) && it.imdbId !in have && it.imdbId !in p.dismissedIds && it.title.isNotBlank() }
            .distinctBy { it.imdbId }.take((AUTO_TOTAL - manual.size).coerceAtLeast(0))
        return manual + auto
    }

    private suspend fun cinemetaAddon(): StremioAddon? {
        cinemeta?.let { return it }
        val a = runCatching { StremioStore.addons().map { it.first }.firstOrNull { it.transportUrl == StremioApi.CINEMETA } }.getOrNull()
            ?: runCatching { withTimeoutOrNull(NET_TIMEOUT_MS) { StremioApi.manifest(StremioApi.CINEMETA) } }.getOrNull()
        cinemeta = a
        return a
    }

    /** Surowe (nietłumaczone) metadane z Cinemety, a dla identyfikatorów spoza IMDb – z pierwszej wtyczki, która je obsługuje. */
    private suspend fun rawMeta(type: String, id: String): StremioMeta? {
        val key = "$type/$id"
        synchronized(metaCache) { if (metaCache.containsKey(key)) return metaCache[key] }
        val addons = buildList {
            if (id.startsWith("tt")) cinemetaAddon()?.let { add(it) }
            else addAll(runCatching { StremioStore.addons().map { it.first }.filter { it.supports("meta", type, id) } }.getOrDefault(emptyList()).take(2))
        }
        var m: StremioMeta? = null
        for (a in addons) {
            m = net.withPermit { runCatching { withTimeoutOrNull(NET_TIMEOUT_MS) { StremioApi.meta(a, type, id) } }.getOrNull() }
            if (m != null) break
        }
        synchronized(metaCache) { metaCache[key] = m }
        return m
    }

    /** Uzupełnia tytuły bazowe bez gatunków metadanymi (równolegle, limit [PARALLEL]); ręczne zapisuje z powrotem w [StremioTaste]. */
    suspend fun enrich(seeds: List<TasteSeed>): List<TasteSeed> = withContext(Dispatchers.IO) {
        if (seeds.all { it.enriched }) return@withContext seeds
        val out = coroutineScope {
            seeds.map { s -> async {
                if (s.enriched) s else rawMeta(s.type, s.imdbId)?.let { m ->
                    s.copy(title = s.title.ifBlank { m.name }, posterUrl = s.posterUrl.ifBlank { m.poster }, genres = m.genres.map(::normGenre).distinct(),
                        cast = m.cast.take(8), director = m.director.take(4), year = m.releaseInfo.take(4).toIntOrNull() ?: s.year,
                        rating = m.imdbRating.toDoubleOrNull() ?: s.rating, description = m.description.take(600))
                } ?: s
            } }.awaitAll()
        }
        StremioTaste.replaceSeeds(out.filter { it.enriched })
        out
    }

    /** Wagi gatunków gustu (udział gatunku wśród tytułów bazowych, malejąco). */
    fun genreWeights(seeds: List<TasteSeed>): List<Pair<String, Double>> {
        val n = seeds.count { it.genres.isNotEmpty() }.coerceAtLeast(1)
        return seeds.flatMap { it.genres.map(::normGenre).distinct() }.groupingBy { it }.eachCount()
            .map { it.key to it.value.toDouble() / n }.sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
    }

    /** Podgląd gustu: do 4 gatunków z udziałem, klimat wg dominujących gatunków, najczęstsza dekada (0 – nieznana). */
    fun profile(seeds: List<TasteSeed>): Profile {
        val w = genreWeights(seeds)
        val top = w.take(4)
        val topSet = w.take(3).mapTo(HashSet()) { it.first }
        val mood = MOODS.filter { (g, _) -> g.any { it in topSet } }.take(2).joinToString(" · ") { it.second }
        val decade = seeds.filter { it.year > 0 }.groupingBy { it.year / 10 * 10 }.eachCount().maxByOrNull { it.value }?.key ?: 0
        return Profile(top.map { it.first to (it.second * 100).roundToInt().coerceAtMost(100) }, mood, decade)
    }

    // ---------------- punktacja ----------------

    private fun names(l: List<String>) = l.mapTo(HashSet()) { it.trim().lowercase() }.apply { remove("") }

    /** Podobieństwo zbiorów słów kluczowych (współczynnik pokrycia, skalowany – opisy dzielą zwykle kilka procent słów). */
    private fun overlap(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val small = if (a.size <= b.size) a else b; val big = if (small === a) b else a
        return (small.count { it in big }.toDouble() / small.size.coerceAtLeast(8) * 4).coerceAtMost(1.0)
    }

    /** Składowe dopasowania kandydata do jednego tytułu bazowego (każda 0–1) – do testów i uzasadnień. */
    data class Parts(val genre: Double, val people: Double, val era: Double, val format: Double) {
        val total: Double get() = W_GENRE * genre + W_PEOPLE * people + W_ERA * era + W_FORMAT * format
    }

    /**
     * Dopasowanie kandydata [c] do tytułu bazowego [s]; [theme] – słowa kluczowe wszystkich tytułów bazowych (tematyka gustu).
     * Gatunki: indeks Jaccarda (70 %) + wspólne słowa kluczowe fabuły (30 %). Twórcy: wspólny reżyser / twórca 0,7, wspólna
     * obsada 0,45 (1 osoba) / 0,7 (2+), razem do 1. Epoka: odległość lat (0 przy ≥ 30) i ocena IMDb (5,5 → 0, 8,5 → 1).
     * Format: ten sam typ 0,5 + zgodność opisu z tematyką gustu 0,5.
     */
    fun score(s: TasteSeed, c: StremioMetaPreview, theme: Set<String> = emptySet(),
              seedWords: Set<String>? = null, candidateWords: Set<String>? = null): Parts {
        val sg = s.genres.mapTo(HashSet()) { normGenre(it) }; val cg = c.genres.mapTo(HashSet()) { normGenre(it) }
        val union = (sg + cg).size
        val jaccard = if (union == 0) 0.0 else sg.count { it in cg }.toDouble() / union
        // (7.34) słowa kluczowe liczone raz na tytuł (rank) – dawniej wyrażenie regularne dla każdej pary tytuł bazowy × kandydat
        val ck = candidateWords ?: keywords(c.name + " " + c.description)
        val genre = 0.7 * jaccard + 0.3 * overlap(seedWords ?: keywords(s.title + " " + s.description), ck)

        val dir = names(s.director).let { d -> names(c.director).any { it in d } }
        val castShared = names(s.cast.take(8)).let { a -> names(c.cast.take(8)).count { it in a } }
        val people = ((if (dir) 0.7 else 0.0) + when (castShared) { 0 -> 0.0; 1 -> 0.45; else -> 0.7 }).coerceAtMost(1.0)

        val cy = c.releaseInfo.take(4).toIntOrNull() ?: 0
        val decade = if (s.year > 0 && cy > 0) 1.0 - abs(s.year - cy).coerceAtMost(30) / 30.0 else 0.5
        val rating = c.imdbRating.toDoubleOrNull()?.takeIf { it > 0 }?.let { ((it - 5.5) / 3.0).coerceIn(0.0, 1.0) } ?: 0.3
        val era = 0.5 * decade + 0.5 * rating

        val sameType = (c.type == "series") == (s.type == "series")
        val format = (if (sameType) 0.5 else 0.0) + 0.5 * overlap(theme, ck)
        return Parts(genre, people, era, format)
    }

    /** Procent dopasowania z wyniku 0–1 (krzywa pierwiastkowa: pełna zgodność wszystkich kryteriów zdarza się rzadko). */
    fun percentOf(score: Double): Int = (sqrt(score.coerceIn(0.0, 1.0)) * 100).roundToInt().coerceIn(MIN_PERCENT, MAX_PERCENT)

    private class Scored(val meta: StremioMetaPreview, val score: Double, val seed: TasteSeed, val genre: String)

    private fun rank(seeds: List<TasteSeed>, theme: Set<String>, c: StremioMetaPreview, words: Map<String, Set<String>> = emptyMap()): Scored {
        var best = seeds[0]; var bestScore = -1.0; var sum = 0.0
        val ck = keywords(c.name + " " + c.description)
        for (s in seeds) { val t = score(s, c, theme, words[s.imdbId], ck).total; sum += t; if (t > bestScore) { bestScore = t; best = s } }
        val cg = c.genres.map(::normGenre)
        val bg = best.genres.mapTo(HashSet()) { normGenre(it) }
        return Scored(c, 0.7 * bestScore + 0.3 * sum / seeds.size, best, cg.firstOrNull { it in bg } ?: cg.firstOrNull().orEmpty())
    }

    // ---------------- wynik ----------------

    private fun signature(seeds: List<TasteSeed>) = seeds.map { it.imdbId }.sorted().joinToString(",")

    /** Filtr szybkich pigułek nad rzędem. */
    fun filter(items: List<Recommendation>, f: Int): List<Recommendation> = when (f) {
        FILTER_MOVIES -> items.filter { it.meta.type != "series" }
        FILTER_SERIES -> items.filter { it.meta.type == "series" }
        FILTER_GEMS -> items.filter { it.gem }
        else -> items
    }

    /**
     * Rekomendacje dla bieżących preferencji. Z pamięci (≤ 24 h, ten sam zestaw tytułów bazowych) – bez sieci; inaczej liczone
     * od nowa ([force] – zawsze). Jedno przeliczenie naraz; błąd sieci – pusta lista albo poprzedni zapis.
     */
    suspend fun recommend(force: Boolean = false): Result = withContext(Dispatchers.IO) {
        val prefs = StremioTaste.prefs
        val seeds = effectiveSeeds(prefs)
        if (seeds.size < StremioTaste.MIN_SEEDS) return@withContext Result(false, seeds, emptyList())
        val sig = signature(seeds)
        fun visible(l: List<Recommendation>): List<Recommendation> { val d = StremioTaste.prefs.dismissedIds; return l.filter { StremioTaste.baseId(it.meta.id) !in d } }
        lock.withLock {
            if (!force) (cache ?: readDisk())?.takeIf { it.sig == sig && now() - it.ts < CACHE_TTL_MS }?.let { cache = it; return@withContext Result(true, seeds, visible(it.items)) }
            val items = runCatching { compute(enrich(seeds)) }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; emptyList() }
            if (items.isNotEmpty()) { Cache(sig, now(), items).also { cache = it; writeDisk(it) } }
            else cache?.takeIf { it.sig == sig }?.let { return@withContext Result(true, seeds, visible(it.items)) }
            Result(true, seeds, visible(items))
        }
    }

    private suspend fun compute(seeds: List<TasteSeed>): List<Recommendation> = coroutineScope {
        computes++
        val usable = seeds.filter { it.enriched }
        if (usable.isEmpty()) return@coroutineScope emptyList()
        val addon = cinemetaAddon() ?: return@coroutineScope emptyList()
        val genres = genreWeights(usable).map { it.first }.filter { it in CATALOG_GENRES }.take(PROFILE_GENRES)
        if (genres.isEmpty()) return@coroutineScope emptyList()
        // kandydaci: popularne i najwyżej oceniane filmy / seriale z dominujących gatunków gustu (≤ 16 zapytań, 3 naraz)
        val popular: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())
        val lists = genres.flatMap { g -> listOf("movie", "series").flatMap { t -> listOf("top", "imdbRating").map { cat -> async {
            net.withPermit { runCatching { withTimeoutOrNull(NET_TIMEOUT_MS) { StremioApi.catalogGenre(addon, t, cat, g) } }.getOrNull().orEmpty() }
                .also { l -> if (cat == "top") l.take(POPULAR_TOP).forEach { popular += it.id } }
        } } } }.awaitAll()
        val seedIds = seeds.mapTo(HashSet()) { it.imdbId }
        val dismissed = StremioTaste.prefs.dismissedIds
        val finishedMovies = StremioStore.progress(500).filter { it.finished && it.type == "movie" }.mapTo(HashSet()) { StremioTaste.baseId(it.metaId) }
        val candidates = lists.flatten().distinctBy { it.id }
            .filter { it.id !in seedIds && it.id !in dismissed && it.id !in finishedMovies && (it.type == "movie" || it.type == "series") }
        if (candidates.isEmpty()) return@coroutineScope emptyList()
        val words = usable.associate { it.imdbId to keywords(it.title + " " + it.description) }
        val theme = words.values.flatMapTo(HashSet()) { it }
        // etap 1: punktacja z danych katalogu; etap 2: czołówka bez obsady / reżysera dostaje pełne metadane i jest liczona ponownie
        val first = candidates.map { rank(usable, theme, it, words) }.sortedByDescending { it.score }
        val refined = first.take(REFINE).map { sc -> async {
            val c = sc.meta
            if (c.cast.isNotEmpty() || c.director.isNotEmpty()) sc
            else rawMeta(c.type, c.id)?.let { m ->
                rank(usable, theme, c.copy(description = c.description.ifBlank { m.description }, genres = c.genres.ifEmpty { m.genres },
                    imdbRating = c.imdbRating.ifBlank { m.imdbRating }, releaseInfo = c.releaseInfo.ifBlank { m.releaseInfo }, cast = m.cast, director = m.director), words)
            } ?: sc
        } }.awaitAll()
        val all = (refined + first.drop(REFINE)).sortedByDescending { it.score }.take(MAX_RESULTS + 20)
        // seriale obejrzane w całości (wszystkie odcinki sezonów zaliczone) – poza rekomendacjami
        val watched = StremioStore.allWatched().groupBy { StremioTaste.baseId(it.metaId) }.mapValues { e -> e.value.mapTo(HashSet()) { it.videoId } }
        val done = all.filter { it.meta.type == "series" && it.meta.id in watched }.map { sc -> async {
            val eps = rawMeta("series", sc.meta.id)?.videos?.filter { it.season > 0 }.orEmpty()
            sc.meta.id.takeIf { eps.isNotEmpty() && eps.all { e -> e.id in watched[sc.meta.id].orEmpty() } }
        } }.awaitAll().filterNotNullTo(HashSet())
        all.filter { it.meta.id !in done }.take(MAX_RESULTS).map { sc ->
            val m = sc.meta
            // do pamięci trafia tylko to, co potrzebne plakatowi i opisowi (bez obsady)
            Recommendation(StremioMetaPreview(m.id, m.type, m.name, m.poster, m.description, m.releaseInfo, m.imdbRating, m.genres),
                percentOf(sc.score), sc.seed.imdbId, sc.seed.title, sc.genre,
                gem = (m.imdbRating.toDoubleOrNull() ?: 0.0) >= GEM_RATING && m.id !in popular)
        }
    }

    // ---------------- plik pamięci podręcznej ----------------

    private fun file(): File? = dir?.let { File(it, "stremio_reco.json") }

    private fun readDisk(): Cache? = runCatching {
        val f = file()?.takeIf { it.exists() } ?: return null
        val o = JSONObject(f.readText())
        val a = o.optJSONArray("items") ?: return null
        Cache(o.optString("sig"), o.optLong("ts"), (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { j ->
            Recommendation(StremioMetaPreview(j.optString("id"), j.optString("type"), j.optString("name"), j.optString("poster"), j.optString("desc"),
                j.optString("year"), j.optString("rating"), j.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.optString(it) } }.orEmpty()),
                j.optInt("pct"), j.optString("seedId"), j.optString("seed"), j.optString("genre"), j.optBoolean("gem"))
        }.filter { it.meta.id.isNotBlank() })
    }.getOrNull()

    private fun writeDisk(c: Cache) {
        runCatching {
            val f = file() ?: return
            val o = JSONObject().put("sig", c.sig).put("ts", c.ts).put("items", JSONArray().apply { c.items.forEach { r ->
                put(JSONObject().put("id", r.meta.id).put("type", r.meta.type).put("name", r.meta.name).put("poster", r.meta.poster)
                    .put("desc", r.meta.description).put("year", r.meta.releaseInfo).put("rating", r.meta.imdbRating).put("genres", JSONArray(r.meta.genres))
                    .put("pct", r.percent).put("seedId", r.seedId).put("seed", r.seedTitle).put("genre", r.genre).put("gem", r.gem))
            } })
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(o.toString()); if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }
}
