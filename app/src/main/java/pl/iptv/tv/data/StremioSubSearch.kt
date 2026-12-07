package pl.iptv.tv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * (7.37) Wyszukiwanie i wczytywanie napisów Stremio – wspólne dla odtwarzacza Media3 i LibVLC.
 *
 * Szukanie ([search]): wszystkie włączone wtyczki napisów równolegle, każda pytana najpierw z nazwą pliku i rozmiarem źródła
 * (dopasowanie do wydania), a gdy nic nie zwróci albo zgłosi błąd – drugi raz bez tych danych (część wtyczek przy nieznanym
 * pliku odpowiada pustą listą albo błędem); jedno ponowienie po błędzie sieci. Wynik: napisy źródła + wtyczek, bez duplikatów
 * i bez komunikatów błędów udających język, ułożone [rank] (polskie → zapamiętany język → angielskie → reszta; w obrębie języka
 * kolejność wtyczki, czyli trafność). Pamięć wyników na [CACHE_MS] – ponowne otwarcie tego samego tytułu nie pyta wtyczek.
 *
 * Wczytanie ([load] / [loadFirstWorking]): tekst w UTF-8 / UTF-16 / Windows-1250, formaty SRT, WebVTT, ASS / SSA, MicroDVD,
 * MPL2 i TMPlayer ([StremioSubs.parse]); pusty albo uszkodzony plik to błąd – automat bierze wtedy następne napisy tego języka
 * (dawniej pierwsze nieudane kończyły szukanie i film zostawał bez napisów).
 */
object StremioSubSearch {
    const val CACHE_MS = 10 * 60_000L
    const val ADDON_TIMEOUT_MS = 12_000L
    const val RETRY_DELAY_MS = 600L
    const val LANG_MAX = 32
    /** Najwięcej kolejnych napisów jednego języka sprawdzanych przez automat. */
    const val MAX_TRIES = 4
    /** Najmniej wierszy, żeby plik uznać za napisy (pusty wynik parsowania = nie napisy). */
    const val MIN_LINES = 1

    private class Cached(val at: Long, val list: List<StremioSubtitle>)
    private val cache = object : LinkedHashMap<String, Cached>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Cached>) = size > 12
    }
    /** Liczba zapytań do wtyczek (testy). */
    @Volatile var requests = 0; private set
    fun resetForTest() { synchronized(cache) { cache.clear() }; requests = 0 }

    /** Napisy nadające się do wyboru – z adresem, bez komunikatów błędów wtyczek w polu języka („[❌] … Failed to …”). */
    fun usable(s: StremioSubtitle): Boolean {
        val l = s.lang.trim()
        return s.url.isNotBlank() && l.length <= LANG_MAX && "❌" !in l && !l.contains("fail", true) && !l.contains("error", true)
    }

    private fun isPolish(lang: String) = lang.trim().lowercase().let { it == "pol" || it == "pl" || it == "pl-pl" || it == "polish" || it == "polski" }
    private fun isEnglish(lang: String) = lang.trim().lowercase().let { it == "eng" || it == "en" || it == "en-us" || it == "en-gb" || it == "english" || it == "angielski" }

    /** Kolejność w menu i dla automatu: polskie, [preferred] (zapamiętany wybór), angielskie, reszta alfabetycznie; stabilnie. */
    /**
     * (7.40) [reserved] – ile propozycji tłumaczenia zajęły już napisy wbudowane w plik (mają pierwszeństwo; razem najwyżej
     * [SubTranslate.MAX_OFFERS]). Pozycja „tłumaczenie AI” stoi zawsze bezpośrednio pod swoimi angielskimi napisami.
     */
    fun rank(list: List<StremioSubtitle>, preferred: String = "", reserved: Int = 0): List<StremioSubtitle> = withTranslation(
        list.filterNot { SubTranslate.isTranslated(it) }
            .sortedWith(compareBy({ !isPolish(it.lang) }, { preferred.isBlank() || !it.lang.equals(preferred, true) }, { !isEnglish(it.lang) }, { it.lang.lowercase() })),
        reserved = reserved)

    /**
     * (7.39) Bez polskich napisów: do [SubTranslate.MAX_OFFERS] pozycji „Polski – tłumaczenie AI” utworzonych z angielskich
     * napisów (zaraz za polskimi, przed angielskimi). Z polskimi napisami albo przy wyłączonym tłumaczeniu – lista bez zmian.
     */
    fun withTranslation(list: List<StremioSubtitle>, enabled: Boolean = runCatching { Prefs.stremioSubTranslate }.getOrDefault(true), reserved: Int = 0): List<StremioSubtitle> {
        val base = list.filterNot { SubTranslate.isTranslated(it) }
        // (7.40) także gdy są polskie napisy (bywają źle dopasowane do wersji filmu): propozycja pod każdymi z pierwszych angielskich,
        // w kolejności listy; razem z wbudowanymi ([reserved]) najwyżej MAX_OFFERS
        var left = if (enabled) (SubTranslate.MAX_OFFERS - reserved).coerceAtLeast(0) else 0
        if (left == 0) return base
        val out = ArrayList<StremioSubtitle>(base.size + left)
        for (s in base) {
            out += s
            if (left > 0 && isEnglish(s.lang) && s.url.startsWith("http")) { out += SubTranslate.offer(s); left-- }
        }
        return out
    }

    /** Język napisów to angielski (kod wtyczki albo nazwa). */
    fun english(lang: String): Boolean = isEnglish(lang)

    private suspend fun ask(a: StremioAddon, type: String, id: String, filename: String, size: Long): List<StremioSubtitle>? {
        for (attempt in 0..1) {
            try {
                requests++
                return withTimeoutOrNull(ADDON_TIMEOUT_MS) { StremioApi.subtitles(a, type, id, filename, size) } ?: return null
            } catch (e: CancellationException) { throw e } catch (e: Exception) { if (attempt == 0) delay(RETRY_DELAY_MS) }
        }
        return null
    }

    /**
     * Napisy dla filmu / odcinka [videoId] (pusty – [metaId]) ze źródła [stream] i włączonych wtyczek napisów.
     * [fresh] – z pominięciem pamięci („Szukaj ponownie” w menu napisów).
     */
    suspend fun search(type: String, metaId: String, videoId: String, stream: StremioStream?, fresh: Boolean = false): List<StremioSubtitle> {
        val id = videoId.ifBlank { metaId }
        val own = stream?.subtitles.orEmpty()
        if (id.isBlank() || M3uVod.isM3uId(metaId)) return own.filter(::usable)
        val key = "$type|$id|${stream?.filename.orEmpty()}"
        if (!fresh) synchronized(cache) { cache[key]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS } }?.let { c -> return merge(own, c.list) }
        val addons = runCatching { StremioStore.enabledAddons() }.getOrDefault(emptyList()).filter { it.supports("subtitles", type, id) }
        val fn = stream?.filename.orEmpty(); val size = stream?.videoSize ?: 0L
        val got = coroutineScope {
            addons.map { a -> async(Dispatchers.Default) {
                val exact = if (fn.isNotBlank() || size > 0) ask(a, type, id, fn, size) else null
                // bez wyniku dla konkretnego pliku – zapytanie ogólne (sam identyfikator tytułu)
                if (exact.isNullOrEmpty()) ask(a, type, id, "", 0).orEmpty() else exact
            } }.map { it.await() }.flatten()
        }.filter(::usable).distinctBy { it.url }
        // pusty wynik nie jest zapamiętywany (chwilowa awaria wtyczki nie blokuje napisów na 10 minut)
        if (got.isNotEmpty()) synchronized(cache) { cache[key] = Cached(System.currentTimeMillis(), got) }
        return merge(own, got)
    }

    private fun merge(own: List<StremioSubtitle>, addon: List<StremioSubtitle>) = (own + addon).filter(::usable).distinctBy { it.url }

    /** Wiersze napisów [s]; [fps] – klatkaż filmu dla formatów liczonych w klatkach (MicroDVD). Błąd, gdy plik nie jest napisami. */
    suspend fun load(s: StremioSubtitle, fps: Float = 0f): List<StremioSubs.Line> {
        // (7.39) pozycja „tłumaczenie AI”: angielski plik → wiersze → polskie teksty (czasy bez zmian)
        if (SubTranslate.isTranslated(s)) return SubTranslate.translate(load(s.copy(url = SubTranslate.sourceUrl(s), lang = "eng"), fps), SubTranslate.sourceUrl(s))
        val text = StremioApi.subtitleText(s.url)
        val lines = withContext(Dispatchers.Default) { StremioSubs.parse(text, fps) }
        if (lines.size < MIN_LINES) throw StremioException("Plik napisów jest pusty albo w nieznanym formacie")
        return lines
    }

    /** Pierwsze działające napisy z [candidates] (najwyżej [MAX_TRIES]); null – żadne się nie wczytały. */
    suspend fun loadFirstWorking(candidates: List<StremioSubtitle>, fps: Float = 0f): Pair<StremioSubtitle, List<StremioSubs.Line>>? {
        for (s in candidates.take(MAX_TRIES)) {
            try { return s to load(s, fps) } catch (e: CancellationException) { throw e } catch (e: Exception) { /* następne */ }
        }
        return null
    }

    /** Napisy tego samego języka co [s] (od [s]), dalej już nie – kandydaci automatu / wyboru z menu po nieudanym wczytaniu. */
    fun sameLanguage(all: List<StremioSubtitle>, s: StremioSubtitle): List<StremioSubtitle> =
        listOf(s) + all.filter { it.url != s.url && it.lang.equals(s.lang, true) }

    private fun stamp(ms: Long) = String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    /** Wiersze jako plik SRT (UTF-8) – np. dla odtwarzacza, który sam czyta plik. */
    fun toSrt(lines: List<StremioSubs.Line>): String = buildString {
        lines.forEachIndexed { i, l -> append(i + 1).append('\n').append(stamp(l.startMs)).append(" --> ").append(stamp(l.endMs)).append('\n').append(l.text).append("\n\n") }
    }
}

/**
 * (7.40) Przesunięcie napisów w odtwarzaczach Stremio (Media3 i LibVLC – wspólne): zapamiętywane **dla filmu / odcinka**
 * ([save] – dawniej jedna wartość dla wszystkich filmów, więc korekta jednego filmu psuła następny); film bez własnej wartości
 * startuje od wartości domyślnej ([Prefs.stremioSubDelay] – np. stałe opóźnienie zestawu audio, ustawiane jawnie z menu).
 * [snap] – dopasowanie do dialogu jednym naciśnięciem: wskazana kwestia zaczyna się dokładnie w bieżącej chwili filmu.
 */
object StremioSubDelay {
    const val RANGE_MS = 30_000
    const val MAX_SAVED = 200
    /** Kroki ręcznej korekty (ms) – od dokładnego do zgrubnego. */
    val STEPS = listOf(50, 250, 1000)
    const val SNAP_NEXT = "Dopasuj: następna kwestia zaczyna się TERAZ"
    const val SNAP_CURRENT = "Dopasuj: bieżąca kwestia zaczyna się TERAZ"
    const val SET_DEFAULT = "Ustaw jako domyślne dla wszystkich filmów"
    const val EMBEDDED_NOTE = "Napisy wbudowane w plik można tylko opóźnić (wartość dodatnia)"

    private fun map(): org.json.JSONObject = runCatching { org.json.JSONObject(Prefs.stremioSubDelays.ifBlank { "{}" }) }.getOrDefault(org.json.JSONObject())

    /** Przesunięcie dla [videoKey] (film / odcinek); brak zapisu – wartość domyślna. */
    fun load(videoKey: String): Int = (if (videoKey.isBlank()) null else map().takeIf { it.has(videoKey) }?.optInt(videoKey))
        ?: runCatching { Prefs.stremioSubDelay }.getOrDefault(0)

    /** Zapis przesunięcia filmu (wartość równa domyślnej – wpis usuwany); najstarsze wpisy ponad [MAX_SAVED] wypadają. */
    fun save(videoKey: String, ms: Int) {
        if (videoKey.isBlank()) { Prefs.stremioSubDelay = ms; return }
        val m = map(); m.remove(videoKey)
        if (ms != Prefs.stremioSubDelay) m.put(videoKey, ms)
        while (m.length() > MAX_SAVED) m.remove(m.keys().next())
        Prefs.stremioSubDelays = m.toString()
    }

    /** Wartość domyślna dla wszystkich filmów bez własnego zapisu (bieżący film zostaje przy tej samej wartości). */
    fun setDefault(videoKey: String, ms: Int) { Prefs.stremioSubDelay = ms; save(videoKey, ms) }

    fun clamp(ms: Long): Int = ms.coerceIn(-RANGE_MS.toLong(), RANGE_MS.toLong()).toInt()

    /**
     * Nowe przesunięcie, przy którym kwestia zaczyna się w [posMs] filmu: [next] – pierwsza kwestia jeszcze niepokazana (dialog już
     * słychać, napisu nie ma – napisy się spóźniają), inaczej – kwestia właśnie pokazywana / ostatnio pokazana (napis wyprzedził
     * dialog). Null – brak takiej kwestii.
     */
    fun snap(lines: List<StremioSubs.Line>, posMs: Long, delayMs: Int, next: Boolean): Int? {
        if (lines.isEmpty()) return null
        val t = posMs - delayMs
        var lo = 0; var hi = lines.size - 1; var idx = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (lines[mid].startMs <= t) { idx = mid; lo = mid + 1 } else hi = mid - 1 }
        val line = lines.getOrNull(if (next) idx + 1 else maxOf(idx, 0)) ?: return null
        return clamp(posMs - line.startMs)
    }

    fun label(ms: Int): String = String.format(java.util.Locale.US, "%+.2f s", ms / 1000f)
}

/**
 * (Po 7.45) Układ listy napisów w odtwarzaczu Stremio: na górze polskie (najwyżej [MAX_POLISH]), potem angielskie wbudowane
 * w plik (najwyżej [MAX_EN_EMBEDDED]; pod każdymi – tłumaczenie AI, gdy jest), potem inne angielskie (najwyżej [MAX_EN_OTHER]);
 * wszystko pozostałe trafia do zwijanej grupy „Pozostałe napisy” w kolejności: polskie, angielskie, reszta.
 */
object StremioSubLayout {
    const val MAX_POLISH = 3
    const val MAX_EN_EMBEDDED = 3
    const val MAX_EN_OTHER = 2
    const val REST_TITLE = "Pozostałe napisy"

    /** Pozycja listy: [item] + opcjonalna pozycja tłumaczenia [offer] pokazywana tuż pod nią. */
    class Slot<T>(val item: T, val polish: Boolean, val english: Boolean, val embedded: Boolean, val offer: T? = null)
    class Result<T>(val top: List<T>, val rest: List<T>)

    fun <T> arrange(slots: List<Slot<T>>): Result<T> {
        val pl = slots.filter { it.polish }
        val enEmb = slots.filter { !it.polish && it.english && it.embedded }
        val enOther = slots.filter { !it.polish && it.english && !it.embedded }
        val other = slots.filter { !it.polish && !it.english }
        fun flat(l: List<Slot<T>>) = l.flatMap { listOfNotNull(it.item, it.offer) }
        return Result(flat(pl.take(MAX_POLISH) + enEmb.take(MAX_EN_EMBEDDED) + enOther.take(MAX_EN_OTHER)),
            flat(pl.drop(MAX_POLISH) + enEmb.drop(MAX_EN_EMBEDDED) + enOther.drop(MAX_EN_OTHER) + other))
    }

    /** Ile pierwszych pozycji dostaje propozycję tłumaczenia: wbudowane angielskie mają pierwszeństwo, razem najwyżej [budget]. */
    fun offers(embeddedEnglish: Int, otherEnglish: Int, budget: Int = SubTranslate.MAX_OFFERS): Pair<Int, Int> {
        val e = minOf(embeddedEnglish, MAX_EN_EMBEDDED, budget)
        return e to minOf(otherEnglish, MAX_EN_OTHER, budget - e).coerceAtLeast(0)
    }
}
