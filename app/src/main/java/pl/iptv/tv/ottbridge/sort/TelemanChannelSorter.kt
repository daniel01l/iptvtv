package pl.iptv.tv.ottbridge.sort

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.ottbridge.core.OttChannel
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Kolejność kanałów jak na teleman.pl/program-tv (domyślny widok stacji).
 *
 * Stacje z listy Teleman – dokładnie w jej kolejności. Pozostałe (3 stopnie):
 *  a) ciągłość serii numerowanych – „CANAL+ Extra 4” tuż po „CANAL+ Extra 3” (albo po najbliższym niższym numerze tej serii
 *     już obecnym na liście; seria bez członka z Teleman – jako blok, rosnąco po numerze);
 *  b) rodzina / marka (CANAL+, Polsat, TVN, Discovery…) – na koniec bloku tej rodziny (najpierw po ostatnim członku rodziny
 *     tej samej tematyki);
 *  c) tematyka (sport, film, dzieci, info, muzyka, dokument) – bloki za stacjami Teleman, reszta alfabetycznie na końcu.
 *
 * Lista kanoniczna zaszyta w [EMBEDDED] (stan 8.12.2026); [syncInBackground] pobiera aktualną (limit [SYNC_TIMEOUT_MS],
 * Dispatchers.IO) do pamięci `filesDir/ott_teleman.json` – najwyżej raz na [SYNC_EVERY_MS]. Sortowanie nie czeka na sieć.
 */
object TelemanChannelSorter {
    const val SOURCE_URL = "https://www.teleman.pl/program-tv?hour=1"
    const val SYNC_TIMEOUT_MS = 5_000L
    const val SYNC_EVERY_MS = 24 * 3600_000L
    const val CACHE_FILE = "ott_teleman.json"
    /** Mniej nazw na stronie = zmieniony układ strony – zostaje dotychczasowa lista. */
    const val MIN_SYNC_NAMES = 10
    /** Numer serii tylko do tej wartości (TVN 24, Polsat 2 – „24” to część nazwy, nie numer serii). */
    const val MAX_SERIES_NUMBER = 19
    private const val TAG = "TelemanSorter"

    /** Kolejność stacji z teleman.pl/program-tv?hour=1 (widok domyślny: popularne, ogólnotematyczne, filmowe, sportowe). */
    val EMBEDDED = listOf(
        "TVP 1", "TVP 2", "Polsat", "TVN", "TV Puls", "TV Puls 2", "Tele 5", "TV 4", "TV 6", "TVN 7", "TVP Kultura", "TVP Polonia",
        "WP", "ale kino+", "AXN", "CANAL+ 1", "CANAL+ 360", "CANAL+ Film", "CANAL+ Premium", "CANAL+ Seriale", "Film Cafe",
        "FILMBOX+ One", "HBO", "HBO 2", "HBO 3", "Kino Polska", "Polsat Film", "Stopklatka", "Viasat Epic Drama", "Warner TV",
        "CANAL+ Sport", "CANAL+ Sport 5", "Eurosport 1", "Eurosport 2", "Polsat Sport 1", "Polsat Sport 2", "Polsat Sport 3", "TVP Sport",
    )

    /** Inne nazwy tej samej stacji (znormalizowane) → nazwa z listy kanonicznej (znormalizowana). */
    private val ALIASES = mapOf(
        "eurosport" to "eurosport 1", "polsat sport" to "polsat sport 1", "tvp" to "tvp 1", "tvn siedem" to "tvn 7",
        "canalplus" to "canalplus premium", "puls" to "tv puls", "puls 2" to "tv puls 2", "ale kino" to "ale kinoplus",
        "alekino" to "ale kinoplus", "filmbox one" to "filmboxplus one", "epic drama" to "viasat epic drama",
        "warner" to "warner tv", "tvp kultura 1" to "tvp kultura", "wp tv" to "wp", "tv4" to "tv 4", "tv6" to "tv 6",
    )

    /** Kolejność bloków tematycznych za stacjami Teleman. */
    val THEMES = listOf("sport", "film", "dzieci", "info", "muzyka", "dokument")
    /** Słowa kluczowe tematów (znormalizowane tokeny albo początki tokenów); sprawdzane w kolejności [THEME_PRIORITY]. */
    private val THEME_WORDS = mapOf(
        "dzieci" to listOf("kids", "junior", "cartoon", "cartoonito", "nick", "nickelodeon", "nicktoons", "disney", "baby", "minimini",
            "teletoon", "dzieci", "jimjam", "duck", "boomerang", "polsat jimjam", "kidsco", "bajki", "smyk"),
        "sport" to listOf("sport", "sports", "eleven", "eurosport", "extreme", "fight", "golf", "tennis", "nba", "nfl", "motor",
            "arena", "football", "fightbox", "premier", "fc"),
        "info" to listOf("info", "news", "24", "biznes", "cnn", "euronews", "wiadomosci", "republika", "wpolsce", "tvn24", "bloomberg",
            "aljazeera", "dw", "bis"),
        "muzyka" to listOf("music", "muzyka", "mtv", "vh1", "eska", "polo", "4fun", "disco", "mezzo", "hiphop", "club", "rock", "vox",
            "power", "kino polska muzyka", "stars", "hits", "dance", "trace"),
        "dokument" to listOf("discovery", "national", "natgeo", "geographic", "history", "historia", "planete", "animal", "doku",
            "dokument", "earth", "travel", "nature", "explore", "science", "investigation", "crime", "id", "docubox", "focus", "fokus"),
        "film" to listOf("film", "filmy", "kino", "movie", "movies", "cinema", "cinemax", "hbo", "filmbox", "stopklatka", "drama",
            "seriale", "serial", "amc", "axn", "warner", "fox", "comedy", "romance", "action", "ale"),
    )
    private val THEME_PRIORITY = listOf("dzieci", "sport", "info", "dokument", "muzyka", "film")

    /** Marki (znormalizowane, bez spacji) – najdłuższy pasujący początek nazwy; inaczej pierwszy token, o ile nie ogólny. */
    private val BRANDS = listOf(
        "canalplus", "polsat", "superpolsat", "tvn", "tvp", "tvpuls", "puls", "tele5", "tv4", "tv6", "discovery", "eurosport",
        "eleven", "hbo", "cinemax", "axn", "filmboxplus", "filmbox", "natgeo", "nationalgeographic", "bbc", "viasat", "comedycentral",
        "mtv", "nickelodeon", "nick", "disney", "cartoon", "alekino", "stopklatka", "kinopolska", "epicdrama", "history", "fox",
        "amc", "warner", "cbs", "polo", "eska", "4fun", "republika", "wpolsce", "fokus", "nowatv", "ttv", "metro", "zoom",
        "planeteplus", "animalplanet", "travel", "food", "hgtv", "tlc", "investigation", "minimini", "teletoon", "duck",
    )
    private val GENERIC_FIRST = setOf("tv", "the", "kanal", "channel", "telewizja", "polska", "pl", "film", "sport")
    private val QUALITY = setOf("hd", "fhd", "uhd", "sd", "hevc", "h265", "raw", "backup", "lq", "hq")

    @Volatile private var cached: List<String>? = null
    @Volatile private var lastSyncAt = 0L
    /** Testy: liczba udanych synchronizacji. */
    @Volatile var syncs = 0; private set
    /** Testy / podmiana adresu strony. */
    @Volatile var sourceUrl = SOURCE_URL
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS).readTimeout(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    }

    // ---------------------------------------------------------------- lista kanoniczna

    /** Aktualna lista kanoniczna (pamięć z synchronizacji albo zaszyta). Bez sieci i bez dysku po pierwszym odczycie. */
    fun canonical(c: Context? = null): List<String> {
        cached?.let { return it }
        val fromDisk = c?.let { readCache(it) }
        return (fromDisk ?: EMBEDDED).also { if (fromDisk != null) cached = it }
    }

    private fun readCache(c: Context): List<String>? = runCatching {
        val o = JSONObject(File(c.filesDir, CACHE_FILE).readText())
        lastSyncAt = o.optLong("at")
        val a = o.getJSONArray("names")
        List(a.length()) { a.getString(it) }.takeIf { it.size >= MIN_SYNC_NAMES }
    }.getOrNull()

    /**
     * Pobiera aktualną kolejność z teleman.pl (Dispatchers.IO, łącznie najwyżej [SYNC_TIMEOUT_MS]); błąd / limit czasu –
     * zostaje poprzednia lista. true – lista zmieniona.
     */
    suspend fun syncInBackground(c: Context, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        if (cached == null) cached = readCache(app)
        if (!force && System.currentTimeMillis() - lastSyncAt < SYNC_EVERY_MS) return@withContext false
        val names = withTimeoutOrNull(SYNC_TIMEOUT_MS) {
            runCatching {
                http.newCall(Request.Builder().url(sourceUrl).header("User-Agent", "Mozilla/5.0 (Linux; Android 12) D-iptv")
                    .header("Accept-Language", "pl-PL,pl;q=0.9").build()).execute().use { r ->
                    if (!r.isSuccessful) null else parsePage(r.body?.string().orEmpty())
                }
            }.onFailure { Log.w(TAG, "Teleman niedostępny: ${it.message}") }.getOrNull()
        }
        lastSyncAt = System.currentTimeMillis()
        if (names == null || names.size < MIN_SYNC_NAMES) return@withContext false
        val changed = names != canonical()
        cached = names; syncs++
        runCatching {
            val f = File(app.filesDir, CACHE_FILE); val tmp = File(app.filesDir, "$CACHE_FILE.tmp")
            tmp.writeText(JSONObject().put("at", lastSyncAt).put("names", JSONArray(names)).toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
        changed
    }

    /** Nazwy stacji ze strony programu (kolejność wierszy siatki, bez powtórzeń). */
    fun parsePage(html: String): List<String> {
        val out = LinkedHashSet<String>()
        Regex("""<div class="name">([^<]{1,80})</div>""").findAll(html).forEach { m ->
            val n = android.text.Html.fromHtml(m.groupValues[1], android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
            if (n.isNotEmpty()) out += n
        }
        return out.toList()
    }

    fun resetForTest() { cached = null; lastSyncAt = 0L; syncs = 0; sourceUrl = SOURCE_URL }

    // ---------------------------------------------------------------- normalizacja

    /** Tokeny nazwy: małe litery bez polskich znaków, „+” → „plus”, cyfry oddzielone od liter, bez oznaczeń jakości. */
    fun tokens(name: String): List<String> {
        var s = java.text.Normalizer.normalize(name.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .replace("ł", "l").replace("+", "plus ")
        s = s.replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        s = s.replace(Regex("(?<=[a-z])(?=\\d)|(?<=\\d)(?=[a-z])"), " ")
        val t = s.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toMutableList()
        // „4 k” po rozdzieleniu – z powrotem „4k”
        var i = 0
        while (i < t.size - 1) { if (t[i].all(Char::isDigit) && t[i + 1] == "k") { t[i] = t[i] + "k"; t.removeAt(i + 1) } else i++ }
        t.removeAll { it in QUALITY }
        while (t.size > 1 && (t.last() == "pl" || t.last() == "polska" && t.size > 2 && t[t.size - 2] != "kino")) t.removeAt(t.size - 1)
        // „plus” doklejony do marki: canal plus → canalplus, filmbox plus → filmboxplus, ale kino plus → ale kinoplus
        val j = ArrayList<String>(t.size)
        t.forEach { if (it == "plus" && j.isNotEmpty() && !j.last().all(Char::isDigit)) j[j.size - 1] = j.last() + "plus" else j += it }
        return j
    }

    /** Klucz porównania nazw (tokeny ze spacją) z uwzględnieniem aliasów. */
    fun key(name: String): String { val k = tokens(name).joinToString(" "); return ALIASES[k] ?: ALIASES[k.replace(" ", "")] ?: k }

    /** Seria: (rdzeń, numer) – „CANAL+ Extra 4” → („canalplus extra”, 4); bez numeru – (cała nazwa, 0). */
    fun series(name: String): Pair<String, Int> {
        val t = key(name).split(' ')
        val n = t.lastOrNull()?.toIntOrNull()
        return if (t.size > 1 && n != null && n in 1..MAX_SERIES_NUMBER) t.dropLast(1).joinToString(" ") to n else t.joinToString(" ") to 0
    }

    fun family(name: String): String {
        val k = key(name); val flat = k.replace(" ", "")
        BRANDS.filter { flat.startsWith(it) }.maxByOrNull { it.length }?.let { return if (it == "puls") "tvpuls" else it }
        val first = k.substringBefore(' ')
        return if (first.isEmpty() || first in GENERIC_FIRST || first.all(Char::isDigit)) "" else first
    }

    /** Temat z [THEMES] albo null. */
    fun theme(name: String): String? {
        val k = key(name); val toks = k.split(' '); val flat = k.replace(" ", "")
        for (th in THEME_PRIORITY) {
            val words = THEME_WORDS[th] ?: continue
            if (words.any { w -> if (w.contains(' ')) k.contains(w) else toks.any { t -> t == w || (w.length >= 4 && t.startsWith(w)) } || (w.length >= 5 && flat.contains(w)) }) return th
        }
        return null
    }

    // ---------------------------------------------------------------- sortowanie

    private data class SortKey(val tier: Int, val anchor: Int, val sub: Int, val group: String, val num: Int, val name: String)

    private val CMP = compareBy<SortKey>({ it.tier }, { it.anchor }, { it.sub }, { it.group }, { it.num }, { it.name })

    /** Sortuje nazwy według Teleman.pl i reguł a–c; [canonical] – lista kanoniczna (domyślnie aktualna). */
    fun <T> sortBy(items: List<T>, canonical: List<String> = canonical(), nameOf: (T) -> String): List<T> {
        if (items.size < 2) return items
        val canonIndex = HashMap<String, Int>()
        canonical.forEachIndexed { i, n -> canonIndex.putIfAbsent(key(n), i) }

        class Info(val item: T, val name: String) {
            val k = key(name); val ser = series(name); val fam = family(name); val th = theme(name)
            val tel: Int? = canonIndex[k]
        }
        val infos = items.map { Info(it, nameOf(it)) }
        val telemanByStem = infos.filter { it.tel != null }.groupBy { it.ser.first }
        val telemanByFamily = infos.filter { it.tel != null && it.fam.isNotEmpty() }.groupBy { it.fam }
        val stemSizes = infos.groupingBy { it.ser.first }.eachCount()

        fun keyOf(x: Info): SortKey {
            val nm = x.k
            x.tel?.let { return SortKey(0, it, 0, "", 0, nm) }
            val (stem, num) = x.ser
            // a) seria z członkiem z Teleman – za najbliższym niższym numerem (albo przed najmniejszym wyższym)
            telemanByStem[stem]?.let { members ->
                val lower = members.filter { it.ser.second < num }.maxByOrNull { it.ser.second }
                if (lower != null) return SortKey(0, lower.tel!!, 1, "", num, nm)
                val higher = members.minByOrNull { it.ser.second }!!
                return SortKey(0, higher.tel!!, -1, "", num, nm)
            }
            // b) rodzina z członkiem z Teleman – koniec bloku rodziny (ten sam temat – za ostatnim członkiem tego tematu)
            if (x.fam.isNotEmpty()) telemanByFamily[x.fam]?.let { members ->
                val sameTheme = if (x.th != null) members.filter { it.th == x.th } else emptyList()
                val anchor = (sameTheme.ifEmpty { members }).maxOf { it.tel!! }
                return SortKey(0, anchor, 2, if ((stemSizes[stem] ?: 0) > 1) stem else nm, num, nm)
            }
            // c) tematyka – bloki za stacjami Teleman (rodzina i seria razem), reszta alfabetycznie
            val group = (x.fam.ifEmpty { stem }) + "\u0000" + stem
            x.th?.let { return SortKey(1, THEMES.indexOf(it), 0, group, num, nm) }
            return SortKey(2, 0, 0, if ((stemSizes[stem] ?: 0) > 1) stem else nm, num, nm)
        }
        return infos.map { it to keyOf(it) }.sortedWith { a, b -> CMP.compare(a.second, b.second) }.map { it.first.item }
    }

    fun sort(channels: List<OttChannel>, canonical: List<String> = canonical()): List<OttChannel> = sortBy(channels, canonical) { it.name }
}
