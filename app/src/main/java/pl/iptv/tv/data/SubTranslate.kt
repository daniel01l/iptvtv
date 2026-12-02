package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import java.io.File

/**
 * (7.39) Tłumaczenie napisów Stremio z angielskiego na polski (neuronowe tłumaczenie maszynowe, bez klucza i konfiguracji):
 * gdy tytuł nie ma polskich napisów, lista napisów dostaje pozycje „Polski – tłumaczenie AI (z angielskiego)”
 * ([StremioSubSearch.rank] – [LANG]); po wyborze wczytywane są angielskie napisy, a ich teksty tłumaczone partiami
 * ([BATCH_CHARS] znaków, najwyżej [PARALLEL] zapytań naraz) z zachowaniem czasów wierszy. Wysyłany jest wyłącznie tekst napisów.
 * Wynik w pamięci podręcznej na dysku ([CACHE_FILES] plików) – ponowne otwarcie filmu / odcinka bez sieci. Partia, której nie
 * udało się przetłumaczyć (sieć, limit usługi), zostaje po angielsku; gdy nie udała się żadna – błąd (odtwarzacz proponuje inne
 * napisy). Cała praca na Dispatchers.IO / Default – odtwarzanie nie czeka.
 */
object SubTranslate {
    /** Język pozycji „tłumaczenie AI” na liście napisów (nie jest rozpoznawany jako polski – automat sam jej nie wybiera). */
    const val LANG = "ai-pl"
    /** Przedrostek adresu napisów do przetłumaczenia (po nim adres angielskiego pliku). */
    const val PREFIX = "translate:"
    const val LABEL = "Polski – tłumaczenie AI (z angielskiego)"
    const val WORKING = "Tłumaczenie napisów na polski…"
    const val TOGGLE = "Tłumaczenie napisów AI (angielskie → polskie), gdy brak polskich"
    /** Ile angielskich wersji dostaje pozycję tłumaczenia. */
    const val MAX_OFFERS = 3
    const val BATCH_CHARS = 1200
    const val PARALLEL = 3
    const val RETRY_MS = 700L
    const val CACHE_FILES = 40
    /** Najdłuższy wiersz bez podziału na dwie linie. */
    const val WRAP_AT = 42

    /** Adres usługi (testy podmieniają). */
    @Volatile var base = "https://translate.googleapis.com/translate_a/single"
    /** Katalog pamięci podręcznej (null – bez zapisu, np. testy). */
    @Volatile var dir: File? = null
    /** Liczba zapytań do usługi (testy). */
    @Volatile var requests = 0; private set
    fun resetForTest() { requests = 0 }

    fun init(c: android.content.Context) { if (dir == null) dir = File(c.applicationContext.cacheDir, "subtr") }

    fun isTranslated(s: StremioSubtitle) = s.lang == LANG && s.url.startsWith(PREFIX)
    fun sourceUrl(s: StremioSubtitle) = s.url.removePrefix(PREFIX)
    fun offer(s: StremioSubtitle) = StremioSubtitle("ai:" + s.id, PREFIX + s.url, LANG, s.addon)

    private val TAGS = Regex("""<[^>]{1,24}>|\{\\[^}]{1,24}\}""")
    private val SPACES = Regex("""\s+""")

    /** Tekst wiersza do tłumaczenia: bez znaczników (`<i>`, `{\an8}`), w jednej linii. */
    fun clean(text: String): String = SPACES.replace(TAGS.replace(text, " "), " ").trim()

    /** Długi wiersz dzielony na dwie linie przy spacji najbliżej środka (krótki – bez zmian). */
    fun wrap(text: String): String {
        if (text.length <= WRAP_AT || '\n' in text) return text
        val mid = text.length / 2
        val cut = (0..mid).firstNotNullOfOrNull { d -> listOf(mid + d, mid - d).firstOrNull { it in 1 until text.length - 1 && text[it] == ' ' } } ?: return text
        return text.substring(0, cut) + "\n" + text.substring(cut + 1)
    }

    /** Partie indeksów wierszy – każda do [BATCH_CHARS] znaków (wiersze nie są dzielone między partie). */
    fun batches(texts: List<String>, limit: Int = BATCH_CHARS): List<IntRange> {
        val out = ArrayList<IntRange>(); var start = 0; var size = 0
        texts.forEachIndexed { i, t ->
            if (i > start && size + t.length + 1 > limit) { out += start until i; start = i; size = 0 }
            size += t.length + 1
        }
        if (start < texts.size) out += start until texts.size
        return out
    }

    /** Odpowiedź usługi (`[[["tłumaczenie","oryginał",…],…],…]`) → przetłumaczony tekst (fragmenty sklejone). */
    fun parse(body: String): String? = runCatching {
        val parts = JSONArray(body).optJSONArray(0) ?: return null
        buildString { for (i in 0 until parts.length()) parts.optJSONArray(i)?.optString(0)?.takeIf { it != "null" }?.let { append(it) } }
    }.getOrNull()

    private val client by lazy { Repository.http.newBuilder().callTimeout(12, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** Tłumaczenie tekstu (wiersze rozdzielone znakiem nowej linii); null – błąd sieci / usługi. */
    private fun call(text: String): String? = runCatching {
        requests++
        val url = base.toHttpUrl().newBuilder().addQueryParameter("client", "gtx").addQueryParameter("sl", "en").addQueryParameter("tl", "pl")
            .addQueryParameter("dt", "t").addQueryParameter("q", text).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()).execute().use { r ->
            if (!r.isSuccessful) null else parse(r.body?.string().orEmpty())
        }
    }.getOrNull()

    /**
     * Jedna partia: wiersze sklejone znakami nowej linii; gdy usługa zwróci inną liczbę wierszy (sklejone zdania) – partia
     * dzielona na pół, aż do pojedynczych wierszy. Null – partia nieprzetłumaczona (zostaje oryginał).
     */
    private suspend fun translateBatch(texts: List<String>): List<String>? {
        if (texts.all { it.isBlank() }) return texts
        var got = call(texts.joinToString("\n"))
        if (got == null) { delay(RETRY_MS); got = call(texts.joinToString("\n")) }
        got ?: return null
        val lines = got.split('\n').map { it.trim() }
        if (lines.size == texts.size) return lines
        if (texts.size == 1) return listOf(SPACES.replace(got, " ").trim())
        val half = texts.size / 2
        val a = translateBatch(texts.subList(0, half)) ?: return null
        val b = translateBatch(texts.subList(half, texts.size)) ?: return null
        return a + b
    }

    // ---------------- (7.40) propozycje w menu napisów i tłumaczenie kwestii na żywo (napisy wbudowane w plik) ----------------

    /** Pozycja menu napisów bezpośrednio pod angielskimi napisami (z wtyczki albo wbudowanymi w plik). */
    const val OFFER_LABEL = "   ↳ Przetłumacz na polski (AI)"
    /** LibVLC nie udostępnia tekstu napisów wbudowanych – tłumaczenie w odtwarzaczu Media3. */
    const val OFFER_IN_MEDIA3 = "   ↳ Przetłumacz na polski (AI) – w odtwarzaczu Media3"
    const val LIVE_NOTE = "Napisy wbudowane tłumaczone na bieżąco – pierwsze kwestie mogą pojawić się z opóźnieniem"
    /** Najdłużej tyle czeka kwestia napisów wbudowanych na tłumaczenie – potem pokazywany jest oryginał. */
    const val LIVE_TIMEOUT_MS = 1500L
    const val LIVE_CACHE = 800

    private val liveCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > LIVE_CACHE
    }

    /**
     * Jedna kwestia napisów wbudowanych w plik (odtwarzacz dostaje je dopiero w chwili wyświetlenia, więc nie da się przetłumaczyć
     * całej ścieżki z góry): tekst oczyszczony ([clean]) → polski, podzielony na dwie linie ([wrap]). Powtórzona kwestia
     * (przewinięcie, ponowne oglądanie w tej sesji) – z pamięci, bez sieci. Null – błąd usługi (zostaje oryginał).
     */
    suspend fun translateLine(text: String): String? {
        val src = clean(text)
        if (src.none { it.isLetter() }) return null
        synchronized(liveCache) { liveCache[src] }?.let { return it }
        val out = withContext(Dispatchers.IO) { translateBatch(listOf(src))?.firstOrNull()?.takeIf { it.isNotBlank() } } ?: return null
        val shown = wrap(out)
        synchronized(liveCache) { liveCache[src] = shown }
        return shown
    }

    private fun cacheFile(key: String): File? = dir?.let { d ->
        val h = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        File(d, "$h.json")
    }

    private fun readCache(key: String, count: Int): List<String>? = runCatching {
        val f = cacheFile(key)?.takeIf { it.exists() } ?: return null
        val a = JSONArray(f.readText())
        if (a.length() != count) return null
        f.setLastModified(System.currentTimeMillis())
        List(count) { a.optString(it) }
    }.getOrNull()

    private fun writeCache(key: String, texts: List<String>) {
        runCatching {
            val f = cacheFile(key) ?: return
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp"); tmp.writeText(JSONArray(texts).toString())
            if (!tmp.renameTo(f)) { tmp.copyTo(f, true); tmp.delete() }
            f.parentFile?.listFiles()?.sortedByDescending { it.lastModified() }?.drop(CACHE_FILES)?.forEach { it.delete() }
        }
    }

    /**
     * Wiersze [lines] (angielskie) z polskim tekstem – czasy bez zmian. [key] – klucz pamięci podręcznej (adres pliku napisów).
     * Błąd ([StremioException]), gdy nie udało się przetłumaczyć żadnej partii.
     */
    suspend fun translate(lines: List<StremioSubs.Line>, key: String): List<StremioSubs.Line> {
        if (lines.isEmpty()) return lines
        val cached = withContext(Dispatchers.IO) { readCache(key, lines.size) }
        val texts = cached ?: run {
            val src = withContext(Dispatchers.Default) { lines.map { clean(it.text) } }
            var failed = 0
            val parts = batches(src)
            val gate = Semaphore(PARALLEL)
            val done = coroutineScope {
                parts.map { r -> async(Dispatchers.IO) { gate.withPermit { translateBatch(src.subList(r.first, r.last + 1)) } } }.map { it.await() }
            }
            val out = ArrayList<String>(src.size)
            parts.forEachIndexed { i, r -> val t = done[i]; if (t == null) { failed++; out += src.subList(r.first, r.last + 1) } else out += t }
            if (failed == parts.size) throw StremioException("Tłumaczenie napisów nie powiodło się (brak połączenia z usługą tłumaczenia)")
            // zapis tylko pełnego tłumaczenia (częściowe – następnym razem ponowna próba brakujących partii)
            if (failed == 0) withContext(Dispatchers.IO) { writeCache(key, out) }
            out
        }
        return withContext(Dispatchers.Default) { lines.mapIndexed { i, l -> l.copy(text = wrap(texts[i].ifBlank { clean(l.text) })) } }
    }
}
