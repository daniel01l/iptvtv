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
    fun rank(list: List<StremioSubtitle>, preferred: String = ""): List<StremioSubtitle> =
        withTranslation(list).sortedWith(compareBy({ !isPolish(it.lang) }, { it.lang != SubTranslate.LANG }, { preferred.isBlank() || !it.lang.equals(preferred, true) }, { !isEnglish(it.lang) }, { it.lang.lowercase() }))

    /**
     * (7.39) Bez polskich napisów: do [SubTranslate.MAX_OFFERS] pozycji „Polski – tłumaczenie AI” utworzonych z angielskich
     * napisów (zaraz za polskimi, przed angielskimi). Z polskimi napisami albo przy wyłączonym tłumaczeniu – lista bez zmian.
     */
    fun withTranslation(list: List<StremioSubtitle>, enabled: Boolean = runCatching { Prefs.stremioSubTranslate }.getOrDefault(true)): List<StremioSubtitle> {
        val base = list.filterNot { SubTranslate.isTranslated(it) }
        if (!enabled || base.any { isPolish(it.lang) }) return base
        return base + base.filter { isEnglish(it.lang) && it.url.startsWith("http") }.take(SubTranslate.MAX_OFFERS).map(SubTranslate::offer)
    }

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
