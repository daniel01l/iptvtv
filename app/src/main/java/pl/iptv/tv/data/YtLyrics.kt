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

    /**
     * (Po 7.46) Dopiski filmów z tekstem, tłumaczeniem i wersji specjalnych – w każdym wariancie zapisu („tekst”, „TEKST”,
     * „z tekstem”, „tekst piosenki”, „Lyrics”, „Lyric Video”, „letra”, „karaoke”, „tłumaczenie”, „radio edit”…). Wspólny
     * zestaw dla nawiasów i dla końcowych członów po „ - ”, „ | ”, „ / ”, „ + ”.
     */
    private const val LYRIC_TAGS = "z\\s+tekstem|z\\s+napisami|tekst(?:em|u|y)?(?:\\s+piosenki)?|lyrics?(?:\\s*(?:video|wideo|vid))?|lyric|" +
        "letra(?:s)?|paroles|songtext|testo|napisy(?:\\s+pl)?|karaoke|t[łl]umaczenie(?:\\s+pl)?|po\\s+polsku|tradu[cç][aãi]o|traducci[oó]n|" +
        "traduzione|translation|translated|sub(?:s|titles|titulado)?(?:\\s*(?:pl|eng?|español|espanol))?|pl\\s*sub|eng?\\s*sub|español|espanol|" +
        "official(?:\\s+(?:music|lyric|lyrics|audio|hd|4k))*(?:\\s+(?:video|audio|visuali[sz]er|clip|mv))?|oficjalny(?:\\s+teledysk)?|teledysk(?:\\s+oficjalny)?|" +
        "music\\s+video|video\\s+clip|videoclip|video|wideo|audio|clip|klip|visuali[sz]er|m/?v|hd|hq|4k|1080p|720p|explicit|clean(?:\\s+version)?|" +
        "dirty|uncensored|sped\\s*up|slowed(?:\\s*(?:\\+|and|&)?\\s*reverb)?|reverb|nightcore|8d(?:\\s*audio)?|bass\\s*boosted|nowo[sś][cć]|" +
        "premiera|premiere|full\\s+song|full\\s+version|cała\\s+piosenka|w\\s+całości"

    /** Dopiski wersji (radio edit, extended…) – osobno, bo [baseTitle] ich używa jako zapasu, a czas trwania odróżnia wersje. */
    private const val EDIT_TAGS = "radio\\s*(?:edit|version|mix|cut)|single\\s*(?:edit|version)|album\\s*version|extended(?:\\s*(?:mix|version|edit))?|" +
        "original\\s*mix|club\\s*mix|video\\s*(?:edit|version)|short\\s*version|edit|remaster(?:ed)?(?:\\s*\\d{4})?|\\d{4}\\s*remaster(?:ed)?"

    private val BRACKETS = Regex("[【「『〔［（]") to Regex("[】」』〕］）]")
    private val TAG_BRACKET = Regex("(?i)[\\(\\[][^\\)\\]]*\\b(?:official|video|audio|lyrics?|lyric|tekst\\w*|napisy|karaoke|letra|paroles|songtext|t[łl]umaczenie|tradu\\w*|translation|" +
        "teledysk|clip|klip|hd|4k|1080p?|hq|remaster\\w*|visuali[sz]er|mv|m/v|live|na żywo|explicit|clean|prod|sped|slowed|reverb|nightcore|8d|premiera|premiere|sub\\w*)\\b[^\\)\\]]*[\\)\\]]")
    private val TAG_TAIL = Regex("(?i)\\s*(?:[-–—|/+:•~]+\\s*)?(?:\\b(?:$LYRIC_TAGS)\\b[\\s+&/,.:!-]*)+$")
    private val EDIT_TAIL = Regex("(?i)\\s*(?:[-–—|/+:•~]+\\s*)?(?:\\b(?:$EDIT_TAGS)\\b[\\s+&/,.:-]*)+$")
    private val TAG_HEAD = Regex("(?i)^\\s*(?:\\b(?:tekst(?:\\s+piosenki)?|lyrics?|karaoke|letra|nowo[sś][cć]|premiera)\\b\\s*[:\\-–—|]\\s*)+")
    private val PROD = Regex("(?i)\\s*[\\(\\[]?\\s*\\b(?:prod\\.|prod\\s|produced\\s)\\s*(?:by\\s+)?[^\\)\\]\\-–—|]*[\\)\\]]?\\s*$")

    /** Dopiski usuwane z tytułu do skutku (kilka po kolei: „Utwór - Radio Edit | Lyrics”). */
    fun stripTags(raw: String, edits: Boolean = false): String {
        var t = raw.replace(BRACKETS.first, "(").replace(BRACKETS.second, ")")
            .replace(Regex("[\\p{So}\\p{Cs}\\p{Sk}&&[^\\^`´]]"), " ").replace(Regex("#\\S+"), " ")
            .replace(TAG_HEAD, "")
        for (i in 0 until 6) {
            val before = t
            t = t.replace(TAG_BRACKET, " ").replace(Regex("\\(\\s*\\)|\\[\\s*]"), " ").replace(Regex("\\s+"), " ").trim()
            val cut = t.replace(TAG_TAIL, "").let { if (edits) it.replace(EDIT_TAIL, "") else it }.replace(PROD, "").trim(' ', '-', '–', '—', '|', '/', '+', ':', ',', '.')
            if (cut.isNotBlank()) t = cut   // tytuł złożony z samych dopisków (np. utwór „Lyrics”) – bez zmian
            if (t == before) break
        }
        return t
    }

    /** Tytuł bez dopisków typu „(Official Video)”, „[Lyrics]”, „- tekst”, „(Live)”, „ft. …”, „- Topic”, „| kanał” i nadmiarowej interpunkcji. */
    fun cleanTitle(raw: String): String = stripTags(raw)
        .replace(Regex("(?i)\\b(ft|feat|featuring)\\.?\\s.*$"), " ")
        .replace(Regex("(?i)\\(\\s*(?:with|w/)\\s[^)]*\\)"), " ")
        .replace(Regex("^\\s*\\d{1,2}[.)]\\s+"), "")
        .replace(Regex("\\s*[|｜].*$"), " ")
        .replace(Regex("[\"“”„*#~_]+"), " ")
        .let { stripTags(it) }
        .replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—', '.', ',')

    /** Tytuł bez dopisków o remiksach / wersjach specjalnych („(Radio Edit)”, „- Remastered 2011”, „Radio Edit”) – zapytanie zapasowe. */
    fun baseTitle(t: String): String = t
        .replace(Regex("(?i)[\\(\\[][^\\)\\]]*(remix|mix|edit|version|wersja|acoustic|akustycz|cover|radio|extended|remaster|deluxe|session|mono|stereo|cut)[^\\)\\]]*[\\)\\]]"), " ")
        .replace(Regex("(?i)\\s[-–—]\\s.*(remix|mix|edit|version|wersja|acoustic|remaster|live|radio|extended).*$"), " ")
        .let { stripTags(it, edits = true) }
        .replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—')

    /** Wykonawca i tytuł z nazwy kanału i tytułu filmu („Artysta – Utwór” w tytule ma pierwszeństwo przed nazwą kanału). */
    fun artistAndTrack(title: String, channel: String): Pair<String, String> {
        val c = channel.trim().removeSuffix("- Topic").removeSuffix("VEVO").trim()
        // (Po 7.46) najpierw dopiski na końcu („Utwór - Radio Edit”, „Wykonawca - Utwór - tekst”) – inaczej „Radio Edit” brane za tytuł
        val t0 = stripTags(title, edits = true).ifBlank { title }
        val parts = t0.split(Regex("\\s[-–—]+\\s|\\s+[-–—]{2,}\\s+|\\s~\\s"), limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            val a = cleanTitle(parts[0]); val t = cleanTitle(parts[1])
            if (a.isNotBlank() && t.isNotBlank()) return a to t
        }
        // „Artysta „Utwór” (Official Video)” – tytuł w cudzysłowie
        Regex("^(.+?)\\s*[\"„“](.+?)[\"”“]").find(t0)?.let { m ->
            val a = cleanTitle(m.groupValues[1]); val t = cleanTitle(m.groupValues[2])
            if (a.isNotBlank() && t.isNotBlank()) return a to t
        }
        return c to cleanTitle(t0)
    }

    /**
     * (Po 7.46) Zapis wykonawcy w bazach tekstów bywa inny niż na YouTube: „CUZCO$” → „CUZCOS”, „SHDØW” → „SHDOW”,
     * „SVM!R” → „SVMIR”, „Wham!” → „Wham”, „Hubert.” → „Hubert”, „José” → „Jose”, „Jan-rapowanie” → „Jan rapowanie”,
     * „Bedoes 2115” → „Bedoes”, literówki i pełne nazwiska ([ARTIST_ALIASES]). Pierwszy wariant różny od oryginału.
     */
    fun artistVariants(artist: String): List<String> {
        val a = artist.trim()
        if (a.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        ARTIST_ALIASES[a.lowercase()]?.let { out += it }
        val sym = a.replace('$', 's').replace('Ø', 'O').replace('ø', 'o').replace(Regex("(?<=\\p{L})!(?=\\p{L})"), "I")
            .replace(Regex("[!.]+$"), "").replace(Regex("\\s+"), " ").trim()
        out += sym
        val plain = java.text.Normalizer.normalize(sym.replace('ł', 'l').replace('Ł', 'L'), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        out += plain
        out += sym.replace(Regex("(?<=\\p{L})-(?=\\p{L})"), " ")
        out += sym.replace(Regex("\\s+(2115|feat\\..*|ft\\..*)$", RegexOption.IGNORE_CASE), "").trim()
        out += a.replace(Regex("^the\\s+", RegexOption.IGNORE_CASE), "")
        return out.filter { it.isNotBlank() && !it.equals(a, true) }
    }

    /** Znane rozbieżności nazw (klucz – małe litery) – literówki i nazwy skracane w bazach. */
    val ARTIST_ALIASES = mapOf(
        "kendrik lamar" to "Kendrick Lamar", "mykola dmytrovych leontovych" to "Mykola Leontovych", "cuzco$" to "Cuzco",
        "the voice of poland 2015 finalists" to "The Voice of Poland", "męskie granie orkiestra" to "Męskie Granie Orkiestra 2023",
        "b. swanson quartet" to "B Swanson Quartet", "kaz bałagane" to "Kaz Balagane", "jan-rapowanie" to "Jan-Rapowanie",
        "king gizzard & the lizard wizard" to "King Gizzard and the Lizard Wizard", "the ronettes" to "Ronettes",
        "svm!r" to "SVMIR", "shdøw" to "SHDOW", "miü" to "MIU", "rosalía" to "Rosalia", "josé feliciano" to "Jose Feliciano",
        "michael bublé" to "Michael Buble", "beyoncé" to "Beyonce", "dawid podsiadło" to "Dawid Podsiadlo", "kaśka sochacka" to "Kaska Sochacka",
        "daria zawiałow" to "Daria Zawialow", "żabson" to "Zabson", "katseye" to "KATSEYE", "jennie" to "JENNIE",
    )

    // ---------------- (Po 7.46) dopasowanie do napisów filmu ----------------

    /** Najmniej wierszy tekstu zgodnych z napisami filmu, by przesunąć synchronizację. */
    const val ALIGN_MIN_MATCHES = 3
    /** Okno zgodności przesunięć (ms) – pary wiersz ↔ napis w tym oknie świadczą o jednym, stałym przesunięciu. */
    const val ALIGN_WINDOW_MS = 1_200L
    /** Mniejsze przesunięcie – tekst bez zmian; większe niż [ALIGN_MAX_SHIFT_MS] – to nie ten sam utwór / wersja. */
    const val ALIGN_MIN_SHIFT_MS = 250L
    const val ALIGN_MAX_SHIFT_MS = 90_000L
    /** Najmniej wierszy napisów, by z samych napisów filmu zrobić tekst zsynchronizowany (lyric video). */
    const val CAPTION_MIN_CUES = 8

    /** Pobieranie napisów (podmieniane w testach). */
    @Volatile var subtitleLoader: suspend (String) -> String = { StremioApi.subtitleText(it) }
    private val aligned = LinkedHashMap<String, Result?>()
    @Volatile var alignShiftMs = 0L; private set   // testy: ostatnie przesunięcie

    /**
     * Tekst dopasowany do napisów tego filmu (wideo z tekstem, „lyric video”, teledysk z napisami autora; [Prefs.ytLyricsAlign]):
     * tekst zsynchronizowany z bazy – przesunięty o stałą różnicę, gdy co najmniej [ALIGN_MIN_MATCHES] wierszy zgadza się z
     * napisami w jednym oknie czasu (wstęp teledysku, inna wersja początku); brak tekstu / zwykły tekst – tekst z napisów autora
     * filmu (i automatycznych, gdy nic innego nie ma). Nie udało się – [r] bez zmian. Wynik pamiętany na film.
     */
    suspend fun enhance(videoId: String?, r: Result?, subs: List<YtSubtitle>, durationSec: Long): Result? {
        if (videoId.isNullOrBlank() || subs.isEmpty() || !runCatching { Prefs.ytLyricsAlign }.getOrDefault(true)) return r
        val key = videoId + "|" + (r?.synced?.size ?: -1) + "|" + (r?.plain?.hashCode() ?: 0) + "|" + subs.size
        synchronized(aligned) { if (aligned.containsKey(key)) return aligned[key] ?: r }
        val out = runCatching { alignWith(r, subs, durationSec) }.getOrNull()
        synchronized(aligned) { aligned[key] = out; while (aligned.size > 40) aligned.remove(aligned.keys.first()) }
        return out ?: r
    }

    private suspend fun alignWith(r: Result?, subs: List<YtSubtitle>, durationSec: Long): Result? {
        val lang = if (r != null && Regex("[ąćęłńóśźżĄĆĘŁŃÓŚŹŻ]").containsMatchIn(r.plain)) "pl" else null
        val order = subs.sortedWith(compareBy({ it.auto }, { if (lang != null && it.lang.startsWith(lang, true)) 0 else 1 })).take(3)
        for (s in order) {
            if (s.auto && r?.isSynced != true && order.any { !it.auto }) continue
            val text = runCatching { subtitleLoader(s.url) }.getOrNull() ?: continue
            val cues = withContext(Dispatchers.Default) { captionLines(StremioSubs.parse(text), s.auto) }
            if (cues.size < ALIGN_MIN_MATCHES) continue
            val done = withContext(Dispatchers.Default) { align(r, cues, durationSec, s.auto) }
            if (done != null) return done
        }
        return null
    }

    /** Napisy → wiersze bez opisów dźwięków („[Muzyka]”, „♪”) i – w napisach automatycznych – bez powtórzeń przewijanych wierszy. */
    fun captionLines(lines: List<StremioSubs.Line>, auto: Boolean): List<Line> {
        val out = ArrayList<Line>()
        var prev: List<String> = emptyList()
        for (l in lines) {
            val rows = l.text.lines().map { it.replace(Regex("<[^>]+>|\\[[^\\]]*]|\\([^)]*\\)|[♪♫♬]"), " ").replace(Regex("\\s+"), " ").trim() }.filter { it.any(Char::isLetter) }
            val fresh = if (auto) rows.filter { it !in prev } else rows
            prev = rows
            if (fresh.isEmpty() || (auto && l.endMs - l.startMs < 60)) continue
            out += Line(l.startMs, fresh.joinToString(" "))
        }
        return out
    }

    private fun words(s: String): Set<String> = java.text.Normalizer.normalize(s.lowercase().replace('ł', 'l'), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()

    private fun similar(a: Set<String>, b: Set<String>): Boolean {
        if (a.size < 2 || b.size < 2) return false
        val common = a.count { it in b }
        return common * 2 >= minOf(a.size, b.size) + 1 && common.toDouble() / maxOf(a.size, b.size) >= 0.4
    }

    /** Czyste dopasowanie (testy): tekst [r] do wierszy napisów [cues]. null – nie da się. */
    fun align(r: Result?, cues: List<Line>, durationSec: Long, auto: Boolean = false): Result? {
        if (r != null && r.isSynced) {
            val cw = cues.map { words(it.text) }
            val diffs = ArrayList<Long>()
            for (l in r.synced) {
                val lw = words(l.text)
                for ((i, c) in cues.withIndex()) if (similar(lw, cw[i])) {
                    val d = c.ms - l.ms
                    if (Math.abs(d) <= ALIGN_MAX_SHIFT_MS) diffs += d
                }
            }
            if (diffs.size < ALIGN_MIN_MATCHES) return null
            diffs.sort()
            var bestFrom = 0; var bestN = 0; var j = 0
            for (i in diffs.indices) { while (diffs[i] - diffs[j] > ALIGN_WINDOW_MS) j++; if (i - j + 1 > bestN) { bestN = i - j + 1; bestFrom = j } }
            if (bestN < ALIGN_MIN_MATCHES || bestN * 3 < diffs.size) return null      // przesunięcia rozrzucone – to nie ta wersja
            val shift = diffs[bestFrom + bestN / 2]
            alignShiftMs = shift
            if (Math.abs(shift) < ALIGN_MIN_SHIFT_MS) return r
            return Result(r.plain, r.synced.map { it.copy(ms = maxOf(0L, it.ms + shift)) }, r.duration)
        }
        // brak tekstu zsynchronizowanego: napisy filmu (lyric video) jako tekst
        val useful = cues.filter { words(it.text).size >= 2 }
        if (useful.size < CAPTION_MIN_CUES) return null
        if (r != null) {   // zwykły tekst z bazy – napisy muszą go przypominać (napisy automatyczne bywają nietrafione)
            val pw = r.plain.lines().map { words(it) }.filter { it.size >= 2 }
            val hit = useful.count { c -> val w = words(c.text); pw.any { similar(it, w) } }
            if (hit * 2 < useful.size) return null
        } else if (auto && useful.size < CAPTION_MIN_CUES * 2) return null
        alignShiftMs = 0
        return Result(useful.joinToString("\n") { it.text }, useful, durationSec.toDouble())
    }

    /** Brak tekstu w pamięci procesu: znacznik czasu – po [MISSING_TTL_MS] zapytanie ponawiane (dawniej brak zostawał do końca pracy aplikacji). */
    private val missingAt = HashMap<String, Long>()
    /** Jedno wyszukiwanie naraz na utwór (widok muzyczny, panel pionowy i wygaszacz pytają równocześnie). */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    /** Ponowienie po błędzie sieci / przekroczeniu czasu (LRCLIB bywa chwilowo wolny) – po [RETRY_DELAY_MS]. */
    const val RETRY_DELAY_MS = 1_200L

    /** Testy: pamięć procesu od zera (wyniki i braki z innych klas testów). */
    fun resetForTest() { synchronized(cache) { cache.clear(); missingAt.clear() }; locks.clear(); synchronized(aligned) { aligned.clear() } }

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
            if (limit <= 2 && !(song.lowercase().contains(track.lowercase().take(14)) || track.lowercase().contains(song.lowercase().take(14)))) continue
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

    /**
     * Kaskada: LRCLIB dokładne → wyszukiwanie (tytuł oczyszczony, potem bez dopisków o remiksie) → zapytanie ogólne → NetEase /
     * KuGou → zwykły tekst. (Po 7.46) Tekst zsynchronizowany innej wersji utworu (czas różny od filmu o więcej niż [SYNC_TOLERANCE_S]
     * – np. wersja albumowa zamiast radio edit / extended) nie kończy szukania: dalsze źródła mogą mieć wersję o zgodnej długości;
     * dopiero gdy żadne jej nie ma, wraca najbliższa długością.
     */
    private fun fetch(artist: String, track: String, durationSec: Long, channel: String = "", fullTitle: String = ""): Result? {
        val pairs = candidatePairs(artist, track, channel)
        var best: Result? = null
        var far: Result? = null
        fun offer(r: Result?): Result? {
            r ?: return null
            if (r.isSynced && fits(r, durationSec)) return r
            if (r.isSynced) { if (far == null || gap(r, durationSec) < gap(far!!, durationSec)) far = r }
            else if (best == null) best = r
            return null
        }
        for ((i, p) in pairs.withIndex()) {
            offer(if (i == 0) fetchLrclib(p.first, p.second, durationSec) else searchOnly(p.first, p.second, durationSec))?.let { return it }
        }
        // (7.16) wyszukiwanie ogólne po całym tytule filmu i po „wykonawca tytuł” – gdy nazwa kanału / format tytułu nie pasują do bazy
        for (q in listOf(fullTitle, "$artist $track", baseTitle(fullTitle), "$artist ${baseTitle(track)}").map { it.trim() }.filter { it.length > 2 }.distinct().take(3)) {
            val u = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", q).build()
            offer(pick(searchList(u), durationSec))?.let { return it }
        }
        if (fallbackBase.isNotBlank()) {
            // dodatkowe źródła z tekstem zsynchronizowanym (gdy LRCLIB ma najwyżej zwykły tekst, inną wersję albo nic)
            for (p in pairs.take(3)) offer(netease(p.first, p.second))?.let { return it }
            for (p in pairs.take(3)) for (c in kugou(p.first, p.second, durationSec, 2)) offer(c.result)?.let { return it }
        }
        far?.let { return it }
        if (best != null) return best
        return tekstowo(pairs) ?: plainFallback(pairs)
    }

    /** Dopuszczalna różnica długości tekstu zsynchronizowanego i filmu (s) – większa oznacza zwykle inną wersję utworu. */
    const val SYNC_TOLERANCE_S = 8.0
    private fun gap(r: Result, durationSec: Long) = if (durationSec > 0 && r.duration > 0) Math.abs(r.duration - durationSec) else 0.0
    private fun fits(r: Result, durationSec: Long) = gap(r, durationSec) <= SYNC_TOLERANCE_S

    /**
     * Warianty wykonawca / tytuł do wyszukania (maks. [MAX_PAIRS]): z tytułu filmu, pierwszy z kilku wykonawców („A & B”,
     * „A, B”, „A x B”), (po 7.46) inny zapis wykonawcy ([artistVariants]), z nazwy kanału, odwrócone („Tytuł – Wykonawca”).
     */
    const val MAX_PAIRS = 5
    fun candidatePairs(artist: String, track: String, channel: String = ""): List<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        out += artist to track
        val first = artist.split(Regex("(?i)\\s(&|x|i|and|feat\\.?|ft\\.?|vs\\.?|with)\\s|,\\s*|\\s+/\\s+")).firstOrNull()?.trim().orEmpty()
        if (first.isNotBlank() && first != artist) out += first to track
        artistVariants(first.ifBlank { artist }).firstOrNull()?.let { out += it to track }
        val ch = channel.trim().removeSuffix("- Topic").removeSuffix("VEVO").removeSuffix("Official").trim()
        if (ch.isNotBlank() && !ch.equals(artist, true) && ch.length < 40) out += ch to track
        if (artist.isNotBlank() && track.isNotBlank()) out += track to artist
        return out.filter { it.second.isNotBlank() }.take(MAX_PAIRS)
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
        // (Po 7.46) najbliższy długością filmu (dawniej przy różnicy > 10 s – pierwszy z listy, często inna wersja)
        if (durationSec > 0) synced.filter { it.duration > 0 }.minByOrNull { Math.abs(it.duration - durationSec) }?.let { return it }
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
        var far: Result? = null
        // (Po 7.46) zsynchronizowany o długości zgodnej z filmem – od razu; inna wersja utworu – zapamiętana, szukanie trwa dalej
        fun offer(r: Result?): Boolean {
            r ?: return false
            if (r.isSynced && fits(r, durationSec)) return true
            if (r.isSynced) { if (far == null || gap(r, durationSec) < gap(far!!, durationSec)) far = r } else if (best == null) best = r
            return false
        }
        for (t in titles) {
            val exact = "$apiBase/get".toHttpUrl().newBuilder().addQueryParameter("artist_name", artist).addQueryParameter("track_name", t)
                .apply { if (durationSec > 0) addQueryParameter("duration", durationSec.toString()) }.build()
            var first = get(exact)?.let { runCatching { parse(JSONObject(it)) }.getOrNull() }
            if (first == null && durationSec > 0) {   // wersja teledyskowa bywa dłuższa od albumowej – dokładne dopasowanie bez czasu
                val noDur = "$apiBase/get".toHttpUrl().newBuilder().addQueryParameter("artist_name", artist).addQueryParameter("track_name", t).build()
                first = get(noDur)?.let { runCatching { parse(JSONObject(it)) }.getOrNull() }
            }
            if (offer(first)) return first
            val search = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("track_name", t)
                .apply { if (artist.isNotBlank()) addQueryParameter("artist_name", artist) }.build()
            val found = pick(searchList(search), durationSec)
            if (offer(found)) return found
        }
        if (best == null && far == null) {   // zapytanie ogólne „wykonawca tytuł” (np. odwrócona kolejność w tytule)
            val q = "$apiBase/search".toHttpUrl().newBuilder().addQueryParameter("q", "$artist ${titles.last()}".trim()).build()
            val found = pick(searchList(q), durationSec)
            if (offer(found)) return found
        }
        return far ?: best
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
