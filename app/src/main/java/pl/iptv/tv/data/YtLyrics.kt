package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tekst piosenki w widoku muzycznym STube. Źródła (kaskada, krótki limit czasu na zapytanie, wszystko w tle): otwarta baza
 * LRCLIB (dokładne dopasowanie, wyszukiwanie dla tytułu oczyszczonego, bez dopisków o remiksie i zapytanie ogólne), potem
 * zapasowe źródło zwykłego tekstu ([fallbackBase]). Wysyłany jest wyłącznie tytuł, wykonawca i czas utworu. Wyniki: pamięć
 * ([CACHE_MAX] utworów) i Room (tabela lyrics_cache; brak tekstu pamiętany [MISSING_TTL_MS]). Wyłączane: [Prefs.ytLyrics].
 */
object YtLyrics {
    var apiBase = "https://lrclib.net/api"
    const val CACHE_MAX = 30

    /** Wiersz tekstu z czasem (ms) rozpoczęcia – karaoke. */
    data class Line(val ms: Long, val text: String)

    /** Tekst: zwykły ([plain]) i – gdy baza ma znaczniki czasu – wiersze zsynchronizowane z utworem ([synced]). */
    class Result(val plain: String, val synced: List<Line>, val duration: Double = 0.0) {
        val isSynced get() = synced.size >= 2
    }

    private val cache = object : LinkedHashMap<String, Result>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Result>) = size > CACHE_MAX * 2
    }

    /** Czas, po którym ponawiane jest zapytanie o utwór bez tekstu. */
    const val MISSING_TTL_MS = 20 * 60_000L
    const val FOUND_TTL_MS = 90L * 24 * 3600_000L
    const val CALL_TIMEOUT_S = 12L

    /** (7.16) Błąd sieci / serwera w bieżącym wyszukiwaniu – brak wyniku wtedy nie jest zapamiętywany (znana piosenka nie „znika” na czas awarii). */
    private val netError = ThreadLocal<Boolean>()

    private fun delays(): Map<String, Long> = Prefs.ytLyricDelays.split(',').mapNotNull { e -> e.split('=').takeIf { it.size == 2 }?.let { it[0] to (it[1].toLongOrNull() ?: return@mapNotNull null) } }.toMap()

    /** Ręczne przesunięcie synchronizacji tekstu dla filmu (ms; dodatnie – tekst opóźniony). */
    fun delayFor(videoId: String?): Long = videoId?.let { delays()[it] } ?: 0L

    /**
     * (Po 7.45) Zmiana tekstu lub synchronizacji widoczna dla innych ekranów (Android Auto): licznik rośnie przy zapisie
     * przesunięcia, wyborze / zapomnieniu tekstu i przy pokazaniu tekstu w odtwarzaczu telefonu ([shown]).
     */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)
    @Volatile var shownId: String? = null; private set
    @Volatile var shownResult: Result? = null; private set

    /** Tekst, który odtwarzacz telefonu pokazuje dla filmu [videoId] – auto używa dokładnie tej samej wersji. */
    fun shown(videoId: String?, r: Result?) {
        videoId ?: return
        if (shownId == videoId && shownResult === r) return
        shownId = videoId; shownResult = r; changes.value++
    }

    /** Tekst pokazany na telefonie dla [videoId] (null – telefon nic nie pokazał). */
    fun shownFor(videoId: String?): Result? = if (videoId != null && shownId == videoId) shownResult else null

    fun saveDelay(videoId: String?, ms: Long) {
        videoId ?: return
        changes.value++
        val m = LinkedHashMap(delays()); m.remove(videoId)
        if (ms != 0L) m[videoId] = ms
        while (m.size > 200) m.remove(m.keys.first())
        Prefs.ytLyricDelays = m.entries.joinToString(",") { "${it.key}=${it.value}" }
    }
    /** Zapasowe źródło zwykłego tekstu (bez znaczników czasu); pusty – wyłączone (testy). */
    var fallbackBase = "https://api.lyrics.ovh/v1"

    /** Tytuł bez dopisków typu „(Official Video)”, „[Lyrics]”, „(Live)”, „ft. …”, „- Topic”, „| kanał” i nadmiarowej interpunkcji. */
    fun cleanTitle(raw: String): String = raw
        .replace(Regex("(?i)[\\(\\[][^\\)\\]]*(official|video|audio|lyrics?|teledysk|clip|hd|4k|remaster|visuali[sz]er|mv|live|na żywo|explicit)[^\\)\\]]*[\\)\\]]"), " ")
        .replace(Regex("(?i)\\b(ft|feat)\\.?\\s.*$"), " ")
        .replace(Regex("(?i)\\b(official\\s+(music\\s+)?(video|audio|lyric\\s+video|visuali[sz]er)|lyric\\s+video|lyrics?\\s+video|oficjalny\\s+teledysk|teledysk\\s+oficjalny|official)\\b"), " ")
        .replace(Regex("^\\s*\\d{1,2}[.)]\\s+"), "")
        .replace(Regex("\\s*[|｜].*$"), " ")
        .replace(Regex("[\"“”„*#~_]+"), " ")
        .replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—', '.', ',')

    /** Tytuł bez dopisków o remiksach / wersjach specjalnych („(Radio Edit)”, „- Remastered 2011”) – zapytanie zapasowe. */
    fun baseTitle(t: String): String = t
        .replace(Regex("(?i)[\\(\\[][^\\)\\]]*(remix|mix|edit|version|wersja|acoustic|akustycz|cover|radio|extended|remaster|deluxe|session)[^\\)\\]]*[\\)\\]]"), " ")
        .replace(Regex("(?i)\\s[-–—]\\s.*(remix|mix|edit|version|wersja|acoustic|remaster|live|radio|extended).*$"), " ")
        .replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—')

    /** Wykonawca i tytuł z nazwy kanału i tytułu filmu („Artysta – Utwór” w tytule ma pierwszeństwo przed nazwą kanału). */
    fun artistAndTrack(title: String, channel: String): Pair<String, String> {
        val c = channel.trim().removeSuffix("- Topic").removeSuffix("VEVO").trim()
        val parts = title.split(Regex("\\s[-–—]\\s"), limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) return cleanTitle(parts[0]) to cleanTitle(parts[1])
        // „Artysta „Utwór” (Official Video)” – tytuł w cudzysłowie
        Regex("^(.+?)\\s*[\"„“](.+?)[\"”“]").find(title)?.let { m ->
            val a = cleanTitle(m.groupValues[1]); val t = cleanTitle(m.groupValues[2])
            if (a.isNotBlank() && t.isNotBlank()) return a to t
        }
        return c to cleanTitle(title)
    }

    /** Brak tekstu w pamięci procesu: znacznik czasu – po [MISSING_TTL_MS] zapytanie ponawiane (dawniej brak zostawał do końca pracy aplikacji). */
    private val missingAt = HashMap<String, Long>()
    /** Jedno wyszukiwanie naraz na utwór (widok muzyczny, panel pionowy i wygaszacz pytają równocześnie). */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    /** Ponowienie po błędzie sieci / przekroczeniu czasu (LRCLIB bywa chwilowo wolny) – po [RETRY_DELAY_MS]. */
    const val RETRY_DELAY_MS = 1_200L

    /** Testy: pamięć procesu od zera (wyniki i braki z innych klas testów). */
    fun resetForTest() { synchronized(cache) { cache.clear(); missingAt.clear() }; locks.clear() }

    private fun idKey(videoId: String?) = videoId?.takeIf { it.isNotBlank() }?.let { "id:$it" }

    /**
     * Tekst albo null. Pamięć → Room (znaleziony – [FOUND_TTL_MS], brak – [MISSING_TTL_MS]) → źródła. Wywołanie w tle (Dispatchers.IO).
     * (7.35) [videoId] – drugi, stały klucz: tekst raz znaleziony dla filmu wraca zawsze, także gdy tytuł / nazwa kanału przyszły
     * w innej postaci (kolejka, propozycje, wznowienie – dawniej inny klucz „wykonawca|tytuł” i ten sam utwór „bez tekstu”).
     */
    suspend fun find(title: String, channel: String, durationSec: Long = 0, videoId: String? = null): Result? {
        if (!Prefs.ytLyrics) return null
        val (artist, track) = artistAndTrack(title, channel)
        val idk = idKey(videoId)
        if (track.isBlank() && idk == null) return null
        val key = "$artist|$track".lowercase()
        fun cached(): Pair<Boolean, Result?> = synchronized(cache) {
            val now = System.currentTimeMillis()
            for (k in listOfNotNull(idk, key)) cache[k]?.let { return true to it }
            // brak pamiętany tylko przez MISSING_TTL_MS (dla filmu – pod jego kluczem)
            val miss = missingAt[idk ?: key]
            if (miss != null && now - miss < MISSING_TTL_MS) true to null else false to null
        }
        cached().let { (hit, r) -> if (hit) return r }
        val lock = locks.getOrPut(idk ?: key) { kotlinx.coroutines.sync.Mutex() }
        lock.lock()
        try {
            cached().let { (hit, r) -> if (hit) return r }
            var transient = false
            val text = withContext(Dispatchers.IO) {
                val dao = runCatching { StubeHistory.db()?.lyrics() }.getOrNull()
                val now = System.currentTimeMillis()
                val saved = listOfNotNull(idk, key).mapNotNull { k -> runCatching { dao?.get(k) }.getOrNull() }
                saved.firstOrNull { !it.missing }?.let { e -> fromEntry(e)?.let { r ->
                    // uzupełnienie drugiego klucza (starsze zapisy tylko pod „wykonawca|tytuł”)
                    if (idk != null && saved.none { it.key == idk && !it.missing }) runCatching { dao?.put(e.copy(key = idk, savedAt = now)) }
                    return@withContext r } }
                if (saved.any { it.key == (idk ?: key) && it.missing && now - it.savedAt < MISSING_TTL_MS }) return@withContext null
                if (track.isBlank()) { transient = true; return@withContext null }      // tytuł jeszcze nieznany – bez zapamiętywania braku
                var net: Result? = null
                for (attempt in 0..1) {
                    netError.set(false)
                    net = runCatching { fetch(artist, track, durationSec, channel, cleanTitle(title)) }.getOrNull()
                    if (net != null || netError.get() != true) break
                    if (attempt == 0) Thread.sleep(RETRY_DELAY_MS)
                }
                if (net == null && netError.get() == true) { transient = true; return@withContext null }   // awaria sieci – bez zapamiętywania braku
                runCatching {
                    for (k in listOfNotNull(key, idk))
                        dao?.put(LyricsCacheEntry(k, net?.plain.orEmpty(), net?.synced?.joinToString("\n") { stamp(it) }.orEmpty(), net == null, now))
                    dao?.prune(now - FOUND_TTL_MS)
                }
                net
            }
            if (!transient) synchronized(cache) {
                for (k in listOfNotNull(idk, key)) {
                    if (text != null) { cache[k] = text; missingAt.remove(k) } else missingAt[k] = System.currentTimeMillis()
                }
                if (missingAt.size > 200) missingAt.clear()
            }
            return text
        } finally { lock.unlock(); if (locks.size > 64) locks.clear() }
    }

    // ---------------- (Po 7.43) inne wersje tekstu ----------------

    /** Propozycja tekstu do ręcznego wyboru („Wczytaj inny tekst”): źródło, opis utworu i sam tekst. */
    class Candidate(val source: String, val title: String, val artist: String, val result: Result) {
        val key get() = source + "|" + result.plain.take(160).hashCode() + "|" + result.synced.size
    }
    const val MAX_CANDIDATES = 24

    /** KuGou (publiczna wyszukiwarka tekstów bez klucza): teksty z znacznikami czasu. Wyłączone razem z [fallbackBase]. */
    var kugouBase = "https://lyrics.kugou.com"
    private fun kugou(artist: String, track: String, durationSec: Long, limit: Int): List<Candidate> = runCatching {
        if (kugouBase.isBlank() || track.isBlank()) return emptyList()
        val s = "$kugouBase/search".toHttpUrl().newBuilder().addQueryParameter("ver", "1").addQueryParameter("man", "yes").addQueryParameter("client", "pc")
            .addQueryParameter("keyword", "$artist $track".trim()).addQueryParameter("duration", (durationSec * 1000).toString()).addQueryParameter("hash", "").build()
        val arr = JSONObject(neteaseGet(s) ?: return emptyList()).optJSONArray("candidates") ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until arr.length()) {
            if (out.size >= limit) break
            val o = arr.optJSONObject(i) ?: continue
            // automatyczny wybór (limit 1): tytuł musi pasować do szukanego – wyszukiwarka zwraca też luźne trafienia
            val song = o.optString("song"); val singer = o.optString("singer")
            if (limit == 1 && !(song.lowercase().contains(track.lowercase().take(14)) || track.lowercase().contains(song.lowercase().take(14)))) continue
            val d = "$kugouBase/download".toHttpUrl().newBuilder().addQueryParameter("ver", "1").addQueryParameter("client", "pc").addQueryParameter("id", o.optString("id"))
                .addQueryParameter("accesskey", o.optString("accesskey")).addQueryParameter("fmt", "lrc").addQueryParameter("charset", "utf8").build()
            val b64 = JSONObject(neteaseGet(d) ?: continue).optString("content")
            val lrc = runCatching { String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() ?: continue
            val lines = parseSynced(lrc).filter { it.text.isNotBlank() && !CREDIT.containsMatchIn(it.text) }
            if (lines.size >= 4) out += Candidate("KuGou", song, singer, Result(lines.joinToString("\n") { it.text }, lines, o.optLong("duration") / 1000.0))
        }
        out
    }.getOrDefault(emptyList())

    /** Wiersze z opisem autorów w tekstach z baz („Lyrics by：…”, „作词 : …”). */
    private val CREDIT = Regex("^(\\S{1,6}\\s?[:：]|(Lyrics|Composed|Written|Produced|Arranged)\\s+by\\s*[:：])", RegexOption.IGNORE_CASE)

    /** Tekstowo.pl – zwykły tekst (głównie polskie utwory); adres strony piosenki z wykonawcy i tytułu. Pusty [tekstowoBase] – wyłączone. */
    var tekstowoBase = "https://www.tekstowo.pl"
    fun slug(s: String): String = java.text.Normalizer.normalize(s.lowercase().replace('ł', 'l'), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), "_").trim('_')
    private fun tekstowo(pairs: List<Pair<String, String>>): Result? {
        if (tekstowoBase.isBlank() || fallbackBase.isBlank()) return null
        for ((a, t) in pairs.take(2)) for (tt in listOf(t, baseTitle(t)).distinct()) {
            val sa = slug(a); val st = slug(tt)
            if (sa.isBlank() || st.isBlank()) continue
            val html = runCatching { neteaseGet("$tekstowoBase/piosenka,$sa,$st.html".toHttpUrl()) }.getOrNull() ?: continue
            val body = Regex("class=\"inner-text\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1) ?: continue
            val plain = body.replace(Regex("<br\\s*/?>"), "\n").replace(Regex("<[^>]+>"), "").replace("&quot;", "\"").replace("&amp;", "&").replace("&#039;", "'")
                .lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n").trim()
            if (plain.length > 40) return Result(plain, emptyList())
        }
        return null
    }

    /**
     * Wszystkie znalezione wersje tekstu utworu (LRCLIB – każda wersja z wyszukiwania, NetEase, KuGou, Tekstowo, lyrics.ovh) –
     * bez powtórzeń, zsynchronizowane pierwsze, potem najbliższe długością filmu. Blokujące zapytania w tle (Dispatchers.IO).
     */
    suspend fun candidates(title: String, channel: String, durationSec: Long = 0): List<Candidate> = withContext(Dispatchers.IO) {
        val (artist, track) = artistAndTrack(title, channel)
        if (track.isBlank()) return@withContext emptyList()
        val pairs = candidatePairs(artist, track, channel)
        val out = ArrayList<Candidate>()
        fun lrclib(u: okhttp3.HttpUrl) {
            val arr = runCatching { get(u)?.let { JSONArray(it) } }.getOrNull() ?: return
            for (i in 0 until arr.length()) { val o = arr.optJSONObject(i) ?: continue
                runCatching { parse(o) }.getOrNull()?.let { out += Candidate("LRCLIB", o.optString("trackName"), o.optString("artistName"), it) } }
        }
        for ((a, t) in pairs.take(2)) for (tt in listOf(t, baseTitle(t)).filter { it.isNotBlank() }.distinct())
            lrclib("$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("track_name", tt).apply { if (a.isNotBlank()) addQueryParameter("artist_name", a) }.build())
        lrclib("$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", "$artist $track".trim()).build())
        lrclib("$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", baseTitle(track)).build())
        if (fallbackBase.isNotBlank()) {
            runCatching { netease(artist, track)?.let { out += Candidate("NetEase", track, artist, it) } }
            out += kugou(artist, track, durationSec, 6)
            runCatching { tekstowo(pairs)?.let { out += Candidate("Tekstowo", track, artist, it) } }
            runCatching { plainFallback(pairs)?.let { out += Candidate("lyrics.ovh", track, artist, it) } }
        }
        out.distinctBy { it.result.plain.filter { c -> c.isLetterOrDigit() }.take(220).lowercase() + "|" + it.result.isSynced + "|" + it.result.duration.toInt() }
            .sortedWith(compareBy({ !it.result.isSynced }, { if (durationSec > 0 && it.result.duration > 0) Math.abs(it.result.duration - durationSec) else 9999.0 }))
            .take(MAX_CANDIDATES)
    }

    /** Ręcznie wybrany tekst: zapamiętany dla filmu (pamięć + Room – ten sam klucz co [find], więc wraca przy każdym odtworzeniu). */
    suspend fun choose(title: String, channel: String, videoId: String?, r: Result) {
        val (artist, track) = artistAndTrack(title, channel)
        val keys = listOfNotNull(idKey(videoId), "$artist|$track".lowercase().takeIf { track.isNotBlank() })
        synchronized(cache) { for (k in keys) { cache[k] = r; missingAt.remove(k) } }
        shown(videoId, r)
        withContext(Dispatchers.IO) { runCatching {
            val dao = StubeHistory.db()?.lyrics(); val now = System.currentTimeMillis()
            for (k in keys) dao?.put(LyricsCacheEntry(k, r.plain, r.synced.joinToString("\n") { stamp(it) }, false, now))
        } }
    }

    /** Zapomina tekst filmu (wybrany ręcznie albo znaleziony) – następne [find] szuka od nowa. */
    suspend fun forget(title: String, channel: String, videoId: String?) {
        val (artist, track) = artistAndTrack(title, channel)
        val keys = listOfNotNull(idKey(videoId), "$artist|$track".lowercase())
        synchronized(cache) { for (k in keys) { cache.remove(k); missingAt.remove(k) } }
        if (videoId != null && shownId == videoId) { shownResult = null; changes.value++ }
        withContext(Dispatchers.IO) { runCatching { val dao = StubeHistory.db()?.lyrics(); val now = System.currentTimeMillis()
            for (k in keys) dao?.put(LyricsCacheEntry(k, "", "", true, now - MISSING_TTL_MS - 1)) } }
    }

    private fun stamp(l: Line)
 = "[%d:%02d.%02d]%s".format(l.ms / 60000, (l.ms % 60000) / 1000, (l.ms % 1000) / 10, l.text)

    private fun fromEntry(e: LyricsCacheEntry): Result? {
        if (e.plain.isBlank() && e.synced.isBlank()) return null
        val synced = parseSynced(e.synced)
        return Result(e.plain.ifBlank { synced.joinToString("\n") { it.text } }, synced)
    }

    private val fast by lazy { Repository.http.newBuilder().callTimeout(CALL_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS).build() }

    private fun get(url: okhttp3.HttpUrl): String? = try {
        fast.newCall(Request.Builder().url(url).header("User-Agent", "D-iptv-Player").build()).execute().use { r ->
            if (!r.isSuccessful) { if (r.code != 404) netError.set(true); null } else r.body?.string()
        }
    } catch (e: Exception) { netError.set(true); null }

    /** Kaskada: LRCLIB dokładne → wyszukiwanie (tytuł oczyszczony, potem bez dopisków o remiksie) → zapytanie ogólne → zwykły tekst z zapasowego źródła. */
    private fun fetch(artist: String, track: String, durationSec: Long, channel: String = "", fullTitle: String = ""): Result? {
        val pairs = candidatePairs(artist, track, channel)
        var best: Result? = null
        for ((i, p) in pairs.withIndex()) {
            val r = if (i == 0) fetchLrclib(p.first, p.second, durationSec) else searchOnly(p.first, p.second, durationSec)
            if (r?.isSynced == true) return r
            if (best == null) best = r
        }
        // (7.16) wyszukiwanie ogólne po całym tytule filmu i po „wykonawca tytuł” – gdy nazwa kanału / format tytułu nie pasują do bazy
        for (s in listOf(fullTitle, "$artist $track", baseTitle(fullTitle)).map { it.trim() }.filter { it.length > 2 }.distinct().take(2)) {
            val u = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", s).build()
            val r = pick(searchList(u), durationSec)
            if (r?.isSynced == true) return r
            if (best == null) best = r
        }
        if (fallbackBase.isNotBlank()) {
            // dodatkowe źródła z tekstem zsynchronizowanym (gdy LRCLIB ma najwyżej zwykły tekst albo nic)
            for (p in pairs.take(2)) netease(p.first, p.second)?.let { return it }
            for (p in pairs.take(2)) kugou(p.first, p.second, durationSec, 1).firstOrNull()?.result?.let { return it }
        }
        if (best != null) return best
        return tekstowo(pairs) ?: plainFallback(pairs)
    }

    /**
     * Warianty wykonawca / tytuł do wyszukania (maks. 4): z tytułu filmu, odwrócone („Tytuł – Wykonawca”), z nazwy kanału,
     * pierwszy z kilku wykonawców („A & B”, „A, B”, „A x B”).
     */
    fun candidatePairs(artist: String, track: String, channel: String = ""): List<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        out += artist to track
        val first = artist.split(Regex("(?i)\\s(&|x|i|and|feat\\.?|ft\\.?)\\s|,\\s*")).firstOrNull()?.trim().orEmpty()
        if (first.isNotBlank() && first != artist) out += first to track
        val ch = channel.trim().removeSuffix("- Topic").removeSuffix("VEVO").removeSuffix("Official").trim()
        if (ch.isNotBlank() && !ch.equals(artist, true) && ch.length < 40) out += ch to track
        if (artist.isNotBlank() && track.isNotBlank()) out += track to artist
        return out.take(4).toList()
    }

    private fun searchOnly(artist: String, track: String, durationSec: Long = 0): Result? {
        val u = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("track_name", track)
            .apply { if (artist.isNotBlank()) addQueryParameter("artist_name", artist) }.build()
        return pick(searchList(u), durationSec)
    }

    /** Z wyników: zsynchronizowany o czasie najbliższym długości filmu (±10 s), inaczej pierwszy zsynchronizowany, inaczej pierwszy. */
    private fun pick(found: List<Result>, durationSec: Long): Result? {
        val synced = found.filter { it.isSynced }
        if (synced.isEmpty()) return found.firstOrNull()
        if (durationSec > 0) synced.filter { it.duration > 0 }.minByOrNull { Math.abs(it.duration - durationSec) }
            ?.takeIf { Math.abs(it.duration - durationSec) <= 10 }?.let { return it }
        return synced.first()
    }

    /** NetEase Music (nieoficjalne API bez klucza): wyszukanie utworu i tekst z znacznikami czasu. Wyłączone razem z [fallbackBase]. */
    var neteaseBase = "https://music.163.com"
    private fun netease(artist: String, track: String): Result? = runCatching {
        if (neteaseBase.isBlank()) return null
        val q = "$artist $track".trim()
        val s = "$neteaseBase/api/search/get/web".toHttpUrl().newBuilder().addQueryParameter("s", q).addQueryParameter("type", "1")
            .addQueryParameter("offset", "0").addQueryParameter("limit", "6").build()
        val songs = JSONObject(neteaseGet(s) ?: return null).optJSONObject("result")?.optJSONArray("songs") ?: return null
        val want = track.lowercase()
        var id = 0L
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            val n = o.optString("name").lowercase()
            val artists = o.optJSONArray("artists")?.let { a -> (0 until a.length()).joinToString(" ") { a.optJSONObject(it)?.optString("name").orEmpty() } }.orEmpty().lowercase()
            if ((n.contains(want) || want.contains(n)) && (artist.isBlank() || artists.contains(artist.lowercase().take(12)) || artist.lowercase().contains(artists.take(12)))) { id = o.optLong("id"); break }
        }
        if (id == 0L) return null
        val l = "$neteaseBase/api/song/lyric".toHttpUrl().newBuilder().addQueryParameter("id", id.toString()).addQueryParameter("lv", "1").build()
        val lrc = JSONObject(neteaseGet(l) ?: return null).optJSONObject("lrc")?.optString("lyric").orEmpty()
        val lines = parseSynced(lrc).filter { it.text.isNotBlank() && !Regex("^\\S{1,6}\\s?[:：]").containsMatchIn(it.text) }   // bez wierszy „作词 : …”
        if (lines.size < 4) null else Result(lines.joinToString("\n") { it.text }, lines)
    }.getOrNull()

    private fun neteaseGet(url: okhttp3.HttpUrl): String? = runCatching {
        fast.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").header("Referer", "https://music.163.com/").build()).execute()
            .use { r -> if (!r.isSuccessful) null else r.body?.string() }
    }.getOrNull()

    /** Zwykły tekst: lyrics.ovh dla każdego wariantu, a potem jego wyszukiwarka (poprawna pisownia wykonawcy / tytułu). */
    private fun plainFallback(pairs: List<Pair<String, String>>): Result? {
        if (fallbackBase.isBlank()) return null
        fun direct(a: String, t: String): Result? {
            if (a.isBlank() || t.isBlank()) return null
            val url = runCatching { "$fallbackBase/".toHttpUrl().newBuilder().addPathSegment(a).addPathSegment(t).build() }.getOrNull() ?: return null
            val plain = get(url)?.let { runCatching { JSONObject(it).optString("lyrics").trim() }.getOrDefault("") }.orEmpty()
            return if (plain.length > 20) Result(plain, emptyList()) else null
        }
        for ((a, t) in pairs.take(3)) for (tt in listOf(t, baseTitle(t)).distinct()) direct(a, tt)?.let { return it }
        val (a0, t0) = pairs.firstOrNull() ?: return null
        val sug = runCatching { "${fallbackBase.removeSuffix("/v1").removeSuffix("/")}/suggest/".toHttpUrl().newBuilder().addPathSegment("$a0 $t0".trim()).build() }.getOrNull() ?: return null
        val arr = get(sug)?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: return null
        for (i in 0 until minOf(arr.length(), 3)) {
            val o = arr.optJSONObject(i) ?: continue
            direct(o.optJSONObject("artist")?.optString("name").orEmpty(), o.optString("title"))?.let { return it }
        }
        return null
    }

    private fun fetchLrclib(artist: String, track: String, durationSec: Long): Result? {
        val titles = listOf(track, baseTitle(track)).filter { it.isNotBlank() }.distinct()
        var best: Result? = null
        for (t in titles) {
            val exact = "$apiBase/get".toHttpUrl().newBuilder().addQueryParameter("artist_name", artist).addQueryParameter("track_name", t)
                .apply { if (durationSec > 0) addQueryParameter("duration", durationSec.toString()) }.build()
            var first = get(exact)?.let { runCatching { parse(JSONObject(it)) }.getOrNull() }
            if (first == null && durationSec > 0) {   // wersja teledyskowa bywa dłuższa od albumowej – dokładne dopasowanie bez czasu
                val noDur = "$apiBase/get".toHttpUrl().newBuilder().addQueryParameter("artist_name", artist).addQueryParameter("track_name", t).build()
                first = get(noDur)?.let { runCatching { parse(JSONObject(it)) }.getOrNull() }
            }
            if (first?.isSynced == true) return first
            if (best == null) best = first
            val search = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("track_name", t)
                .apply { if (artist.isNotBlank()) addQueryParameter("artist_name", artist) }.build()
            val found = pick(searchList(search), durationSec)
            if (found?.isSynced == true) return found
            if (best == null) best = found
        }
        if (best == null) {   // zapytanie ogólne „wykonawca tytuł” (np. odwrócona kolejność w tytule)
            val q = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", "$artist ${titles.last()}".trim()).build()
            val found = pick(searchList(q), durationSec)
            if (found?.isSynced == true) return found
            best = found
        }
        return best
    }

    private fun searchList(url: okhttp3.HttpUrl): List<Result> {
        val arr = runCatching { get(url)?.let { JSONArray(it) } }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { runCatching { parse(it) }.getOrNull() } }
    }

    /** Tekst z odpowiedzi (zwykły + zsynchronizowany); utwór instrumentalny albo brak tekstu – null. */
    fun parse(o: JSONObject): Result? {
        if (o.optBoolean("instrumental")) return null
        val synced = parseSynced(o.optString("syncedLyrics"))
        var plain = o.optString("plainLyrics").trim()
        if (plain.isEmpty() && synced.isNotEmpty()) plain = synced.joinToString("\n") { it.text }
        if (plain.isEmpty()) return null
        return Result(plain, synced, o.optDouble("duration", 0.0))
    }

    /** Wiersze LRC: „[mm:ss.xx] tekst” (także kilka znaczników na wiersz), posortowane po czasie. */
    fun parseSynced(lrc: String): List<Line> {
        val tag = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)]""")
        val out = ArrayList<Line>()
        for (raw in lrc.lines()) {
            val stamps = tag.findAll(raw).toList()
            if (stamps.isEmpty()) continue
            val text = raw.substring(stamps.last().range.last + 1).trim()
            for (s in stamps) {
                val sec = s.groupValues[2].replace(':', '.').toDoubleOrNull() ?: continue
                out += Line((s.groupValues[1].toLong() * 60_000 + sec * 1000).toLong(), text)
            }
        }
        return out.sortedBy { it.ms }
    }
}
