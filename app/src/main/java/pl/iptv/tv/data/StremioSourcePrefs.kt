package pl.iptv.tv.data

import org.json.JSONObject

/**
 * (7.18) Ulubione wtyczki źródeł Stremio: wtyczka dostaje punkt, gdy z jej źródła obejrzysz co najmniej [WATCHED_FRACTION]
 * (10 %) filmu lub odcinka – samo uruchomienie źródła nie liczy się (źródło mogło nie działać). W liście źródeł danej
 * rozdzielczości wtyczki z największą liczbą punktów są na górze ([order]); dalej jak dotąd (polska wersja, kolejność wtyczki).
 */
object StremioAddonScores {
    const val WATCHED_FRACTION = 0.10

    private fun load(): MutableMap<String, Int> = runCatching {
        val o = JSONObject(Prefs.stremioAddonScores.ifBlank { "{}" })
        o.keys().asSequence().associateWith { o.optInt(it) }.toMutableMap()
    }.getOrDefault(mutableMapOf())

    /** Klucz wtyczki: adres bez zapytania i końcowego „/manifest.json” (zmiana konfiguracji wtyczki nie zeruje punktów). */
    fun key(addonUrl: String) = addonUrl.substringBefore('?').removeSuffix("/manifest.json").trimEnd('/').lowercase()

    fun score(addonUrl: String): Int = load()[key(addonUrl)] ?: 0

    fun credit(addonUrl: String) {
        if (addonUrl.isBlank()) return
        val m = load(); val k = key(addonUrl)
        m[k] = (m[k] ?: 0) + 1
        Prefs.stremioAddonScores = JSONObject(m as Map<*, *>).toString()
    }

    /** Czy pozycja [posMs] z [durMs] to już „oglądanie” (≥ 10 %). */
    fun watched(posMs: Long, durMs: Long) = durMs > 0 && posMs >= durMs * WATCHED_FRACTION

    /**
     * Domyślna kolejność wtyczek w źródłach (nazwy z manifestu; wyłączone wtyczki po prostu nie występują). Wtyczki spoza listy –
     * na końcu, w kolejności, w jakiej podały źródła.
     */
    val DEFAULT_ORDER = listOf(
        "AIOStreams | ElfHosted", "Torrentio PM", "Torrentio RD", "Torrentio Lite", "Torrentio",
        "MediaFusion | ElfHosted RD", "Comet | ElfHosted | RD", "Orion", "Cinemeta", "MediaFusion | ElfHosted",
    )
    private fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()
    private val defaultIndex: Map<String, Int> by lazy { DEFAULT_ORDER.withIndex().associate { (i, n) -> norm(n) to i } }
    fun defaultRank(addonName: String): Int = defaultIndex[norm(addonName)] ?: DEFAULT_ORDER.size

    /**
     * Źródła jednej rozdzielczości: najpierw polska wersja (dubbing / lektor, potem napisy – [StremioStreams.polishRank]),
     * w jej obrębie wtyczki, z których naprawdę oglądasz (więcej punktów wyżej), dalej domyślna kolejność wtyczek ([DEFAULT_ORDER]).
     */
    fun order(l: List<StremioStream>): List<StremioStream> {
        val m = load()
        // (7.34) ręczna kolejność wtyczek (Menedżer Wtyczek) przed punktami; bez niej – jak dotąd
        // (7.34) w każdej rozdzielczości najpierw źródła gotowe w chmurze debrid – także z dalszej wtyczki nad niepobranym z pierwszej
        return l.sortedWith(compareBy<StremioStream> { !it.isDebridCached() }
            .thenBy { StremioStreams.polishRank(it) }
            .thenBy { AddonSearchRules.ruleFor(it.addonUrl).priorityIndex }
            .thenByDescending { m[key(it.addonUrl)] ?: 0 }
            .thenBy { defaultRank(it.addonName) })
    }
}

/**
 * (7.18) Źródła „do pobrania” w debrid (np. Torrentio z RealDebrid dla nieskeszowanego torrenta): adres rozwiązania przekierowuje
 * na film-planszę „pobieranie” zamiast na plik. Serwis debrid udostępnia plik dopiero po pobraniu CAŁOŚCI – nie da się zacząć
 * od części – więc odtwarzacz sprawdza adres co [POLL_MS] i sam startuje, gdy plik jest gotowy.
 */
object DebridResolve {
    enum class State { READY, DOWNLOADING, FAILED }
    const val POLL_MS = 20_000L
    /** (7.34) Szybkie sprawdzanie na początku: co [FAST_POLL_MS] przez [FAST_WINDOW_MS], potem co [POLL_MS] (bez zalewania serwisu). */
    const val FAST_POLL_MS = 2_000L
    const val FAST_WINDOW_MS = 3 * 60_000L
    /** Plansza „pobieranie” to krótki film (kilka MB) – tak mały plik pod adresem rozwiązywania nie jest właściwym źródłem. */
    const val PLACEHOLDER_MAX_BYTES = 8L * 1024 * 1024
    fun pollMs(waitedMs: Long) = if (waitedMs < FAST_WINDOW_MS) FAST_POLL_MS else POLL_MS
    const val MAX_WAIT_MS = 90 * 60_000L

    /** Adresy rozwiązywane przez wtyczkę (przekierowanie do debrid) – tylko je warto sprawdzać przed startem. */
    private val RESOLVE = Regex("""/(resolve|playback|realdebrid|alldebrid|premiumize|debridlink|torbox)/""", RegexOption.IGNORE_CASE)
    private val DOWNLOADING = Regex("""download(ing)?[_-]?(v\d)?\.mp4|/videos/downloading""", RegexOption.IGNORE_CASE)
    private val FAILED = Regex("""failed[_-][a-z_]*(v\d)?\.mp4|/videos/failed""", RegexOption.IGNORE_CASE)

    fun needsCheck(url: String) = RESOLVE.containsMatchIn(url)

    /** Stan po przekierowaniach ([finalUrl] – adres, na który ostatecznie prowadzi źródło). */
    fun classify(finalUrl: String, totalBytes: Long = -1): State = when {
        FAILED.containsMatchIn(finalUrl) -> State.FAILED            // najpierw błąd („failed_download…” zawiera też „download”)
        DOWNLOADING.containsMatchIn(finalUrl) -> State.DOWNLOADING
        totalBytes in 1..PLACEHOLDER_MAX_BYTES -> State.DOWNLOADING // (7.34) plansza stanu pod innym adresem niż znane wzorce
        else -> State.READY
    }

    /** Rozmiar całości z „Content-Range: bytes 0-0/N” (−1 – nieznany). */
    fun totalBytes(contentRange: String?): Long = contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull() ?: -1

    /** Sprawdzenie adresu (1 bajt, przekierowania): błąd sieci – READY (odtwarzacz sam zgłosi problem). */
    fun check(url: String, headers: Map<String, String> = emptyMap()): State = runCatching {
        val rb = okhttp3.Request.Builder().url(url).header("Range", "bytes=0-0")
        headers.forEach { (k, v) -> rb.header(k, v) }
        Repository.http.newCall(rb.build()).execute().use { r -> classify(r.request.url.toString(), totalBytes(r.header("Content-Range"))) }
    }.getOrDefault(State.READY)
}

/**
 * (7.34) Reguły wyszukiwania źródeł jednej wtyczki (Stremio → Wtyczki → OK na wtyczce):
 * [enabled] – udział w wyszukiwaniu źródeł (katalogi / napisy wtyczki działają dalej), [priorityIndex] – miejsce wtyczki w każdej
 * rozdzielczości (mniejsze wyżej; [AddonSearchRules.NO_PRIORITY] – kolejność automatyczna: najczęściej oglądane, potem domyślna),
 * [allowedResolutions] – dozwolone grupy z [AddonSearchRules.RESOLUTIONS], [maxResultsPerResolution] – najwięcej źródeł tej
 * wtyczki w jednej rozdzielczości (0 – bez limitu).
 */
data class AddonSearchRule(
    val enabled: Boolean = true,
    val priorityIndex: Int = AddonSearchRules.NO_PRIORITY,
    val allowedResolutions: Set<String> = AddonSearchRules.RESOLUTIONS.toSet(),
    val maxResultsPerResolution: Int = StremioStreams.PER_ADDON,
)

/** (7.34) Trwałe reguły wtyczek ([Prefs.stremioAddonRules], JSON) wystawione jako [rules]; każda zmiana od razu w [rules] i [version]. */
object AddonSearchRules {
    const val NO_PRIORITY = Int.MAX_VALUE
    const val SD = "SD"
    /** Grupy rozdzielczości w regułach (1440p liczone do 1080p; 480p, nieokreślona i CAM – „SD / Inne”). */
    val RESOLUTIONS = listOf("4K", "1080p", "720p", SD)
    val LIMITS = listOf(1, 2, 3, 5, 10, 0)
    private val DEFAULT = AddonSearchRule()

    private val state = kotlinx.coroutines.flow.MutableStateFlow<Map<String, AddonSearchRule>>(emptyMap())
    @Volatile private var loaded = false
    /** Rośnie przy każdej zmianie – otwarty ekran źródeł porównuje i wczytuje listę od nowa (bez starych wyników). */
    @Volatile var version = 0; private set

    val rules: kotlinx.coroutines.flow.StateFlow<Map<String, AddonSearchRule>> get() { ensure(); return state }

    fun label(res: String) = if (res == SD) "SD / Inne" else res
    fun limitLabel(n: Int) = if (n <= 0) "Bez limitu" else n.toString()
    fun bucket(quality: String) = when (quality) { "4K" -> "4K"; "1440p", "1080p" -> "1080p"; "720p" -> "720p"; else -> SD }

    private fun ensure() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            state.value = runCatching {
                val o = JSONObject(Prefs.stremioAddonRules.ifBlank { "{}" })
                o.keys().asSequence().associateWith { k ->
                    val r = o.getJSONObject(k)
                    val res = r.optJSONArray("res")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it in RESOLUTIONS }.toSet() } ?: RESOLUTIONS.toSet()
                    AddonSearchRule(r.optBoolean("on", true), r.optInt("prio", NO_PRIORITY), res, r.optInt("max", StremioStreams.PER_ADDON).coerceAtLeast(0))
                }
            }.getOrDefault(emptyMap())
            loaded = true
        }
    }

    private fun commit(m: Map<String, AddonSearchRule>) {
        state.value = m; version++
        runCatching {
            val o = JSONObject()
            m.forEach { (k, r) -> if (r != DEFAULT) o.put(k, JSONObject().put("on", r.enabled).put("prio", r.priorityIndex)
                .put("res", org.json.JSONArray(r.allowedResolutions.toList())).put("max", r.maxResultsPerResolution)) }
            Prefs.stremioAddonRules = o.toString()
        }
    }

    fun ruleFor(addonUrl: String): AddonSearchRule { ensure(); return state.value[StremioAddonScores.key(addonUrl)] ?: DEFAULT }

    fun update(addonUrl: String, change: (AddonSearchRule) -> AddonSearchRule) {
        ensure()
        val k = StremioAddonScores.key(addonUrl)
        commit(state.value + (k to change(state.value[k] ?: DEFAULT)))
    }

    /** Ręczna kolejność: wtyczki w podanej kolejności dostają [AddonSearchRule.priorityIndex] 0, 1, 2… */
    fun setOrder(addonUrls: List<String>) {
        ensure()
        val m = state.value.toMutableMap()
        addonUrls.forEachIndexed { i, u -> val k = StremioAddonScores.key(u); m[k] = (m[k] ?: DEFAULT).copy(priorityIndex = i) }
        commit(m)
    }

    /** Powrót do kolejności automatycznej (najczęściej oglądane wtyczki wyżej). */
    fun resetOrder() { ensure(); commit(state.value.mapValues { it.value.copy(priorityIndex = NO_PRIORITY) }) }

    val customOrder: Boolean get() { ensure(); return state.value.values.any { it.priorityIndex != NO_PRIORITY } }

    /** Wtyczki w kolejności reguł (bez ręcznej kolejności – jak podano). */
    fun <T> sorted(items: List<T>, url: (T) -> String): List<T> = items.sortedBy { ruleFor(url(it)).priorityIndex }

    /** Wtyczki biorące udział w wyszukiwaniu źródeł. */
    fun searchable(addons: List<StremioAddon>): List<StremioAddon> = addons.filter { ruleFor(it.transportUrl).enabled }

    /** Źródła jednej wtyczki po regułach: tylko dozwolone rozdzielczości, najwyżej limit z każdej (polska wersja pierwsza). */
    fun apply(addonUrl: String, streams: List<StremioStream>): List<StremioStream> {
        val r = ruleFor(addonUrl)
        if (!r.enabled) return emptyList()
        val ok = if (r.allowedResolutions.size >= RESOLUTIONS.size) streams else streams.filter { bucket(it.quality) in r.allowedResolutions }
        return StremioStreams.limit(ok, if (r.maxResultsPerResolution <= 0) Int.MAX_VALUE else r.maxResultsPerResolution)
    }

    fun resetForTest() { loaded = true; state.value = emptyMap(); version++ }
}
