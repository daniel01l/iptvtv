package pl.iptv.tv.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.AddonSearchRules
import pl.iptv.tv.data.StremioAddonScores
import pl.iptv.tv.data.StremioApi
import pl.iptv.tv.data.StremioStore
import pl.iptv.tv.data.StremioStream
import pl.iptv.tv.data.TorrentStreams

/**
 * (Po 7.43) „Inne źródła” w odtwarzaczach Stremio (Media3 i LibVLC): lista źródeł bieżącego filmu / odcinka w oknie odtwarzacza
 * (styl motywu – okna odtwarzacza dekoruje [StremioV2Hud]), wybór przełącza źródło od tego samego miejsca – bez wychodzenia
 * do ekranu szczegółów. Źródła z włączonych wtyczek wg reguł i kolejności z Ustawień Stremio; pamięć wyniku na czas seansu.
 */
object StremioSourceSwitch {
    const val TITLE = "Inne źródła"
    const val SEARCHING = "Szukanie źródeł…"
    const val NONE = "Nie znaleziono innych źródeł"
    const val TIMEOUT_MS = 20_000L
    const val MAX = 80
    const val CACHE_MS = 10 * 60_000L

    private var cacheKey = ""; private var cacheAt = 0L
    private var cache: List<StremioStream> = emptyList()
    /** Etykiety ostatnio pokazanej listy (testy). */
    var shown: List<String> = emptyList(); private set
    /** Testy: gotowa lista zamiast zapytań do wtyczek. */
    var sourceForTest: (suspend (String, String) -> List<StremioStream>)? = null

    fun size(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble()).replace('.', ',')
        else -> "${bytes / (1L shl 20)} MB"
    }

    /** Wiersz listy: jakość, HDR, wtyczka, rozmiar, pierwszy wiersz opisu; bieżące źródło z „✔”. */
    fun label(s: StremioStream, current: Boolean): String {
        val head = listOf(s.quality.ifBlank { "?" } + s.hdr.joinToString("") { " $it" }, s.addonName, size(s.sizeBytes)).filter { it.isNotBlank() }.joinToString(" · ")
        val line = (s.title.ifBlank { s.description }.ifBlank { s.name }).lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(70)
        return (if (current) "✔ " else "") + head + (if (line.isNotBlank()) "\n$line" else "")
    }

    /** (po 7.45) Wiersz okna w stylu motywu: nagłówek (jakość, HDR, wtyczka, rozmiar) i pierwszy wiersz opisu osobno. */
    fun head(s: StremioStream): String = listOf(s.quality.ifBlank { "?" } + s.hdr.joinToString("") { " $it" }, s.addonName, size(s.sizeBytes)).filter { it.isNotBlank() }.joinToString(" · ")
    fun line(s: StremioStream): String = (s.title.ifBlank { s.description }.ifBlank { s.name }).lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(90)
    /** Ostatnio otwarte okno (testy). */
    var sheet: PlayerSheet? = null; private set

    private fun same(a: StremioStream, b: StremioStream?) = b != null && (a.key == b.key || (a.url.isNotBlank() && a.url == b.url))

    suspend fun load(type: String, videoId: String): List<StremioStream> {
        val key = "$type|$videoId"; val now = android.os.SystemClock.elapsedRealtime()
        if (key == cacheKey && cache.isNotEmpty() && now - cacheAt < CACHE_MS) return cache
        sourceForTest?.let { return it(type, videoId) }
        val addons = AddonSearchRules.searchable(StremioStore.enabledAddons()).filter { it.supports("stream", type, videoId) }
        if (addons.isEmpty()) return emptyList()
        var all = AddonSearchRules.filter(kotlinx.coroutines.withTimeoutOrNull(TIMEOUT_MS) { StremioApi.collectStreams(addons, type, videoId) }.orEmpty())
        // P2P tylko z działającym serwerem torrent (jak przy następnym odcinku) – inaczej pomijane
        if (all.any { it.kind == StremioStream.Kind.TORRENT }) {
            val server = runCatching { TorrentStreams.find() }.getOrNull()
            all = if (server != null) all.map { if (it.kind == StremioStream.Kind.TORRENT) TorrentStreams.asHttp(it, server) else it } else all.filter { it.kind != StremioStream.Kind.TORRENT }
        }
        val list = StremioAddonScores.order(all.filter { it.url.isNotBlank() }).take(MAX)
        if (list.isNotEmpty()) { cacheKey = key; cache = list; cacheAt = now }
        return list
    }

    /** Okno listy źródeł; [onPick] – wybrane inne źródło (bieżące tylko zamyka okno). */
    fun show(a: AppCompatActivity, type: String, videoId: String, current: StremioStream?, onPick: (StremioStream) -> Unit) {
        val t = if (type == "series") "series" else type
        if (!("$t|$videoId" == cacheKey && cache.isNotEmpty())) I18n.makeToast(a, SEARCHING, android.widget.Toast.LENGTH_SHORT).show()
        a.lifecycleScope.launch {
            val list = runCatching { load(t, videoId) }.getOrDefault(emptyList())
            if (a.isFinishing || a.isDestroyed) return@launch
            if (list.isEmpty()) { shown = emptyList(); I18n.makeToast(a, NONE, android.widget.Toast.LENGTH_LONG).show(); return@launch }
            val items = list.map { s -> label(s, same(s, current)) to { if (!same(s, current)) onPick(s) } }
            shown = items.map { it.first }
            sheet = PlayerSheet(a, "$TITLE (${list.size})", PlayerIcon.PLUG) {
                list.forEachIndexed { i, s -> val cur = same(s, current)
                    row("s$i", head(s), PlayerIcon.PLUG, selected = cur, detail = line(s)) { if (!cur) onPick(s) } }
            }.show()
        }
    }

    fun resetForTest() { sheet = null; cacheKey = ""; cache = emptyList(); shown = emptyList(); sourceForTest = null }
}
