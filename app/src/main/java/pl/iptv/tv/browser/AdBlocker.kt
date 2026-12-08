package pl.iptv.tv.browser

import android.content.Context
import android.webkit.WebResourceResponse
import org.json.JSONArray
import pl.iptv.tv.data.Prefs
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * (po 7.46, przeglądarka – etap 2) Lekki bloker reklam: zbiór domen [HashSet] wczytany raz z `assets/browser/adhosts.txt`
 * (jedna domena na wiersz, `#` – komentarz; format pliku hosts „0.0.0.0 domena” też działa). Sprawdzenie = host i każda
 * domena nadrzędna (`a.b.ads.example.com` → `b.ads.example.com` → … → `example.com`) – kilka odczytów z tablicy mieszającej,
 * bez wyrażeń regularnych. Pamięć: ~100 B na domenę – nawet 40 tys. domen to ~4 MB.
 * Strona główna (main frame) nigdy nie jest blokowana. Wyłączenie: globalnie ([Prefs.browserAdblock]) albo na domenę ([allowed]).
 */
object AdBlocker {
    const val ASSET = "browser/adhosts.txt"
    @Volatile private var set: Set<String> = emptySet()
    @Volatile var loaded = false; private set
    val blockedTotal = AtomicInteger()

    /** Pusta odpowiedź zamiast reklamy (CORS otwarty – skrypty strony nie dostają błędu sieci). */
    fun empty() = WebResourceResponse("text/plain", "utf-8", 200, "OK",
        mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=3600"), ByteArrayInputStream(ByteArray(0)))

    /** Wczytanie listy (wątek tła; wywołanie przy pierwszej karcie). */
    @Synchronized fun load(c: Context) {
        if (loaded) return
        set = runCatching { c.assets.open(ASSET).bufferedReader().useLines { compile(it) } }.getOrDefault(emptySet())
        loaded = true
    }

    fun compile(lines: Sequence<String>): Set<String> {
        val out = HashSet<String>(4096)
        for (raw in lines) {
            val l = raw.substringBefore('#').trim().lowercase(); if (l.isEmpty()) continue
            val d = l.split(' ', '\t').last().trim().trimEnd('.').removePrefix("*.").removePrefix("||").removeSuffix("^")
            if (d.contains('.') && d != "localhost" && !d.startsWith("0.0.0.0")) out += d
        }
        return out
    }

    fun setForTest(domains: Collection<String>) { set = HashSet(domains); loaded = true }
    val size get() = set.size

    /** Czy host (albo domena nadrzędna) jest na liście. */
    fun isAd(host: String?): Boolean {
        FilterLists.blocks(host)?.let { return it }      // listy EasyList (z wyjątkami @@) mają pierwszeństwo
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        val s = set; if (s.isEmpty()) return false
        while (true) {
            if (h in s) return true
            val i = h.indexOf('.'); if (i < 0 || h.indexOf('.', i + 1) < 0) return false   // nie sprawdzamy samej końcówki (com, pl)
            h = h.substring(i + 1)
        }
    }

    // ---- ustawienia ----
    val enabled get() = Prefs.browserAdblock
    fun allowed(): Set<String> = runCatching { JSONArray(Prefs.browserAdAllow).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    fun isAllowedSite(pageHost: String) = BrowserStore.hostOf("https://$pageHost").let { it.isNotEmpty() && it in allowed() }
    fun setAllowedSite(pageHost: String, allow: Boolean) {
        val h = BrowserStore.hostOf("https://$pageHost").ifEmpty { return }
        val cur = allowed().toMutableSet(); if (allow) cur += h else cur -= h
        Prefs.browserAdAllow = JSONArray(cur.toList()).toString()
    }
}
