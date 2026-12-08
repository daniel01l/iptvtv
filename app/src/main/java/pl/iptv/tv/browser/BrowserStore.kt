package pl.iptv.tv.browser

import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.data.Prefs
import java.util.Locale

/** Kafelek ulubionej strony („Speed Dial”). */
@Immutable
data class DialSite(val url: String, val title: String)

/**
 * (po 7.46, przeglądarka – etap 1) Ulubione strony i ostatnie adresy przeglądarki ([Prefs.browserDial] / [Prefs.browserHistory]),
 * normalizacja wpisu z paska adresu: adres → https://…, inaczej wyszukiwanie ([SEARCH_URL]).
 */
object BrowserStore {
    const val MAX_DIAL = 48
    const val MAX_HISTORY = 40
    const val SEARCH_URL = "https://www.google.com/search?q="

    val DEFAULT = listOf(
        DialSite("https://www.google.com", "Google"),
        DialSite("https://www.youtube.com", "YouTube"),
        DialSite("https://www.onet.pl", "Onet"),
        DialSite("https://www.wp.pl", "WP"),
        DialSite("https://www.interia.pl", "Interia"),
        DialSite("https://www.filmweb.pl", "Filmweb"),
        DialSite("https://www.meteo.pl", "Pogoda"),
    )

    private val _dial = MutableStateFlow<List<DialSite>>(emptyList())
    val dial: StateFlow<List<DialSite>> get() { ensure(); return _dial }
    private var loaded = false

    private fun ensure() {
        if (loaded) return
        loaded = true
        val saved = parse(Prefs.browserDial)
        // (po 7.46) jednorazowo: domyślna zakładka Wikipedii usunięta także z zapisanych ulubionych
        if (saved != null && Prefs.browserDialVer < DIAL_VERSION) {
            val cleaned = saved.filterNot { hostOf(it.url) in REMOVED_DEFAULTS }
            Prefs.browserDialVer = DIAL_VERSION
            if (cleaned.size != saved.size) { Prefs.browserDial = encode(cleaned); _dial.value = cleaned; return }
        }
        _dial.value = saved ?: DEFAULT
    }

    const val DIAL_VERSION = 2
    private val REMOVED_DEFAULTS = setOf("pl.wikipedia.org")

    fun parse(json: String): List<DialSite>? = if (json.isBlank()) null else runCatching {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o -> o.optString("u").takeIf { it.isNotBlank() }?.let { DialSite(it, o.optString("t")) } } }
    }.getOrNull()

    fun encode(list: List<DialSite>): String = JSONArray().apply { list.forEach { put(JSONObject().put("u", it.url).put("t", it.title)) } }.toString()

    private fun save(list: List<DialSite>) { _dial.value = list; Prefs.browserDial = encode(list) }

    fun add(url: String, title: String = ""): Boolean {
        ensure()
        val u = normalize(url) ?: return false
        if (_dial.value.any { sameSite(it.url, u) }) return false
        save((_dial.value + DialSite(u, title.ifBlank { titleOf(u) })).take(MAX_DIAL)); return true
    }
    fun remove(url: String) { ensure(); save(_dial.value.filterNot { it.url == url }) }
    fun rename(url: String, title: String) { ensure(); save(_dial.value.map { if (it.url == url) it.copy(title = title.trim().ifBlank { titleOf(url) }) else it }) }
    fun move(url: String, delta: Int) {
        ensure()
        val l = _dial.value.toMutableList(); val i = l.indexOfFirst { it.url == url }; if (i < 0) return
        val j = (i + delta).coerceIn(0, l.lastIndex); if (i == j) return
        l.add(j, l.removeAt(i)); save(l)
    }
    fun contains(url: String) = dial.value.any { sameSite(it.url, url) }

    // ---- ostatnie adresy ----
    fun history(): List<String> = runCatching { JSONArray(Prefs.browserHistory).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList())
    fun remember(url: String) {
        if (!url.startsWith("http")) return
        Prefs.browserHistory = JSONArray((listOf(url) + history().filterNot { it == url }).take(MAX_HISTORY)).toString()
    }

    /** Wpis z paska adresu → adres strony; tekst bez kropki / ze spacją → wyszukiwanie. Null – pusty wpis. */
    fun resolve(input: String): String? {
        val t = input.trim(); if (t.isEmpty()) return null
        return normalize(t) ?: (SEARCH_URL + Uri.encode(t))
    }

    /** Adres strony (bez wyszukiwania) albo null, gdy wpis nie wygląda na adres. */
    fun normalize(input: String): String? {
        val t = input.trim(); if (t.isEmpty() || t.contains(' ')) return null
        if (Regex("^(https?|file|about|data):", RegexOption.IGNORE_CASE).containsMatchIn(t)) return t
        val host = t.substringBefore('/').substringBefore(':')
        val looksHost = host.contains('.') && host.substringAfterLast('.').length >= 2 || host == "localhost" ||
            Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)
        return if (looksHost) "https://$t" else null
    }

    fun hostOf(url: String): String = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("").removePrefix("www.")

    fun titleOf(url: String): String = hostOf(url).substringBefore('.').replaceFirstChar { it.titlecase(Locale.ROOT) }.ifBlank { url }

    /** Ta sama witryna z subdomenami (player.example.com ~ example.com; z domenami typu com.pl / co.uk). */
    fun sameRoot(a: String, b: String): Boolean {
        fun root(u: String): String { val p = hostOf(u).lowercase().split('.').filter { it.isNotEmpty() }
            if (p.size < 2) return p.joinToString(".")
            val n = if (p.size >= 3 && p[p.size - 2] in SECOND_LEVEL) 3 else 2
            return p.takeLast(n).joinToString(".") }
        val ra = root(a); return ra.isNotEmpty() && ra == root(b)
    }
    private val SECOND_LEVEL = setOf("com", "co", "org", "net", "gov", "edu", "ac", "waw", "krakow", "info", "biz")

    fun sameSite(a: String, b: String) = hostOf(a).equals(hostOf(b), true) &&
        Uri.parse(a).path.orEmpty().trimEnd('/') == Uri.parse(b).path.orEmpty().trimEnd('/')

    fun resetForTest() { loaded = false; _dial.value = emptyList() }
}
