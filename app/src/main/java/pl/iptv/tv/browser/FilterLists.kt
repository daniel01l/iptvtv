package pl.iptv.tv.browser

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import okhttp3.Request
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * (po 7.46) Listy filtrów reklam w formacie Adblock Plus / uBlock: [SOURCES] (EasyList + EasyList Polish), pobierane do
 * `filesDir/adfilters/` i odświeżane co [UPDATE_EVERY_MS] w tle. Z każdej listy brane są tylko reguły tanie w sprawdzaniu:
 *  - sieć: `||domena^` (z opcjami bez `domain=`) → [hosts]; wyjątki `@@||domena^` → [allow],
 *  - wyskakujące okna: `||domena^$popup` → [popupHosts] (reklama po kliknięciu „Play” w nowym oknie),
 *  - ukrywanie elementów: `##selektor` (ogólne) i `domena##selektor` (dla strony); wyjątki `domena#@#selektor`.
 * Reguły ścieżek (`/ads/banner.`), skrypty (`##+js`), selektory rozszerzone (`:has-text`, `:-abp-…`) – pomijane.
 *
 * Ogólne selektory zaczynające się klasą / identyfikatorem są w indeksie [byToken]: strona (skrypt [JS]) przesyła klasy i
 * identyfikatory swoich elementów i dostaje tylko pasujące reguły – zamiast wstrzykiwać kilkanaście tysięcy selektorów do
 * każdej ramki (płynność na słabych boksach). Pozostałe ogólne (głównie `a[href*=…]`) – najwyżej [MAX_BASE].
 */
object FilterLists {
    private const val TAG = "FilterLists"
    data class Source(val id: String, val name: String, val url: String)
    val SOURCES = listOf(
        Source("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt"),
        Source("easylistpl", "EasyList Polish", "https://easylist-downloads.adblockplus.org/easylistpolish.txt"),
    )
    const val UPDATE_EVERY_MS = 4L * 24 * 3600 * 1000
    const val MAX_BASE = 1500
    /** Selektorów na jedną regułę CSS – nieobsługiwany selektor unieważnia tylko swoją grupę. */
    const val GROUP = 20
    const val BRIDGE = "DiptvAd"

    @Volatile private var data = Compiled()
    @Volatile var loaded = false; private set
    @Volatile var updating = false; private set
    @Volatile var lastError = ""

    class Compiled(
        val hosts: Set<String> = emptySet(),
        val allow: Set<String> = emptySet(),
        val popupHosts: Set<String> = emptySet(),
        val byToken: Map<String, List<String>> = emptyMap(),
        val base: List<String> = emptyList(),
        val byDomain: Map<String, List<String>> = emptyMap(),
        val exceptions: Map<String, Set<String>> = emptyMap(),
        val rules: Int = 0,
    )

    val enabled get() = Prefs.browserFilters
    val ruleCount get() = data.rules
    val networkCount get() = data.hosts.size
    val cosmeticCount get() = data.byToken.values.sumOf { it.size } + data.base.size + data.byDomain.values.sumOf { it.size }

    private fun dir(c: Context) = File(c.filesDir, "adfilters").apply { mkdirs() }
    private fun file(c: Context, s: Source) = File(dir(c), s.id + ".txt")

    /** Data ostatniego pobrania (0 – brak list). */
    fun updatedAt(c: Context): Long = SOURCES.maxOfOrNull { file(c, it).lastModified() } ?: 0L

    /** Wczytanie zapisanych list (wątek tła) i – gdy stare albo brak – pobranie nowych. */
    fun ensure(c: Context) {
        val app = c.applicationContext
        if (!enabled) return
        if (!loaded) load(app)
        val age = System.currentTimeMillis() - updatedAt(app)
        if ((age > UPDATE_EVERY_MS || data.rules == 0) && !updating && !isRobolectric()) update(app)
    }

    @Synchronized fun load(c: Context) {
        val texts = SOURCES.mapNotNull { s -> file(c, s).takeIf { it.isFile && it.length() > 0 }?.let { f -> runCatching { f.readText() }.getOrNull() } }
        data = compile(texts.asSequence().flatMap { it.lineSequence() })
        loaded = true
        Log.i(TAG, "reguły: ${data.rules} (sieć ${data.hosts.size}, okna ${data.popupHosts.size}, ukrywanie $cosmeticCount)")
    }

    /** Pobranie list (każda osobno; nieudana zostaje w starej wersji) i ponowne wczytanie. Wątek tła. */
    fun update(c: Context): Boolean {
        if (updating) return false
        updating = true
        var ok = 0
        try {
            val http = Repository.http.newBuilder().callTimeout(60, TimeUnit.SECONDS).build()
            for (s in SOURCES) runCatching {
                http.newCall(Request.Builder().url(s.url).header("User-Agent", "D-iptv-Player").build()).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    val tmp = File(dir(c), s.id + ".part")
                    r.body!!.byteStream().use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } }
                    if (tmp.length() < 1000) { tmp.delete(); error("pusta lista") }
                    val dst = file(c, s); dst.delete(); tmp.renameTo(dst); ok++
                }
            }.onFailure { lastError = "${s.name}: ${it.message}"; Log.w(TAG, "pobieranie ${s.name}", it) }
            if (ok > 0) load(c)
        } finally { updating = false }
        return ok > 0
    }

    private fun isRobolectric() = android.os.Build.FINGERPRINT == "robolectric"

    // ------------------------------------------------------------------ kompilacja

    private val HOST_RULE = Regex("^\\|\\|([a-z0-9.-]+)\\^?(\\$.*)?$")
    private val TOKEN = Regex("^([#.][A-Za-z0-9_-]+)")
    private val UNSUPPORTED = listOf(":-abp-", ":has-text", ":xpath", ":upward", ":remove", ":style(", ":matches-", ":min-text-length", ":watch-attr", ":others(")

    fun compile(lines: Sequence<String>): Compiled {
        val hosts = HashSet<String>(32_768); val allow = HashSet<String>(1024); val popup = HashSet<String>(1024)
        val byToken = HashMap<String, MutableList<String>>(16_384); val base = ArrayList<String>(MAX_BASE)
        val byDomain = HashMap<String, MutableList<String>>(4096); val exc = HashMap<String, MutableSet<String>>()
        var rules = 0
        for (raw in lines) {
            val l = raw.trim()
            if (l.isEmpty() || l[0] == '!' || l[0] == '[') continue
            val cos = l.indexOf('#')
            if (cos >= 0 && (l.startsWith("##", cos) || l.startsWith("#@#", cos))) {
                val excRule = l.startsWith("#@#", cos)
                val sel = l.substring(cos + if (excRule) 3 else 2).trim()
                if (sel.isEmpty() || sel.startsWith("+js") || UNSUPPORTED.any { sel.contains(it) }) continue
                val doms = l.substring(0, cos).split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                if (excRule) { doms.filter { !it.startsWith("~") }.forEach { exc.getOrPut(it) { HashSet() } += sel }; rules++; continue }
                if (doms.isEmpty()) {
                    val tok = TOKEN.find(sel)?.groupValues?.get(1)
                    if (tok != null) byToken.getOrPut(tok) { ArrayList(2) } += sel else if (base.size < MAX_BASE) base += sel
                    rules++
                } else if (doms.none { it.startsWith("~") }) {
                    doms.forEach { byDomain.getOrPut(it.removePrefix("www.")) { ArrayList(4) } += sel }; rules++
                }
                continue
            }
            val exception = l.startsWith("@@")
            val m = HOST_RULE.find(l.removePrefix("@@").lowercase()) ?: continue
            val host = m.groupValues[1].trimEnd('.'); val opts = m.groupValues[2].removePrefix("$")
            if (!host.contains('.') || opts.contains("domain=") || opts.contains("~third-party")) continue
            val list = opts.split(',').filter { it.isNotEmpty() }
            when {
                exception -> if (list.none { it == "elemhide" || it == "generichide" }) allow += host
                list.contains("popup") -> { popup += host; if (list.any { it != "popup" && it != "third-party" && it != "3p" }) hosts += host }
                list.any { it == "document" || it.startsWith("redirect") || it.startsWith("csp") || it.startsWith("removeparam") } -> continue
                else -> hosts += host
            }
            rules++
        }
        return Compiled(hosts, allow, popup, byToken, base, byDomain, exc, rules)
    }

    fun compileForTest(text: String) { data = compile(text.lineSequence()); loaded = true }

    // ------------------------------------------------------------------ zapytania

    private fun matches(set: Set<String>, host: String?): Boolean {
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        if (set.isEmpty()) return false
        while (true) {
            if (h in set) return true
            val i = h.indexOf('.'); if (i < 0 || h.indexOf('.', i + 1) < 0) return false
            h = h.substring(i + 1)
        }
    }

    /** Host reklamy wg list (z wyjątkami `@@`); null – listy nie mówią nic. */
    fun blocks(host: String?): Boolean? {
        if (!enabled) return null
        val d = data
        if (matches(d.allow, host)) return false
        return if (matches(d.hosts, host)) true else null
    }

    fun isAllowed(host: String?) = enabled && matches(data.allow, host)
    fun isPopupAd(host: String?): Boolean = enabled && (matches(data.popupHosts, host) || matches(data.hosts, host))

    /** Reguły ukrywania dla strony [host]: wstępne (dla domeny + ogólne bez indeksu). */
    fun baseCss(host: String): String {
        if (!enabled) return ""
        val d = data; val h = host.lowercase().removePrefix("www.")
        val sels = ArrayList<String>(); val ex = exceptionsFor(d, h)
        domainChain(h).forEach { dom -> d.byDomain[dom]?.let { sels += it } }
        sels += d.base
        return css(sels.filter { it !in ex })
    }

    /** Reguły dla klas / identyfikatorów strony (lista „.a,#b,…” – tylko nowe od ostatniego zapytania). */
    fun tokenCss(host: String, tokens: String): String {
        if (!enabled || tokens.isEmpty()) return ""
        val d = data; val ex = exceptionsFor(d, host.lowercase().removePrefix("www."))
        val sels = ArrayList<String>()
        tokens.split(',').forEach { t -> d.byToken[t]?.let { list -> list.forEach { if (it !in ex) sels += it } } }
        return css(sels)
    }

    private fun exceptionsFor(d: Compiled, h: String): Set<String> {
        if (d.exceptions.isEmpty()) return emptySet()
        val out = HashSet<String>(); domainChain(h).forEach { d.exceptions[it]?.let { s -> out += s } }; return out
    }

    private fun domainChain(h: String): List<String> {
        val out = ArrayList<String>(); var x = h
        while (x.contains('.')) { out += x; x = x.substringAfter('.') }
        return out
    }

    private fun css(sels: List<String>): String {
        if (sels.isEmpty()) return ""
        val sb = StringBuilder(sels.size * 32)
        sels.chunked(GROUP).forEach { g -> sb.append(g.joinToString(",")).append("{display:none!important}\n") }
        return sb.toString()
    }

    /** Most dla skryptu strony ([JS]) – tylko odczyt reguł CSS. */
    class Bridge {
        @JavascriptInterface fun base(host: String?): String = runCatching { baseCss(host.orEmpty()) }.getOrDefault("")
        @JavascriptInterface fun tokens(host: String?, list: String?): String = runCatching { tokenCss(host.orEmpty(), list.orEmpty()) }.getOrDefault("")
    }

    /**
     * Skrypt strony (start dokumentu, każda ramka): styl z regułami dla domeny, potem klasy / identyfikatory elementów –
     * na starcie i z nowych węzłów (najwyżej co 500 ms) – i tylko ich reguły z indeksu.
     */
    val JS: String = "(function(){try{if(window.__dad||typeof $BRIDGE==='undefined')return;window.__dad=1;var B=$BRIDGE,H=location.hostname,seen={},st=null;" +
        "function add(c){if(!c)return;if(!st){st=document.createElement('style');(document.head||document.documentElement).appendChild(st)}st.appendChild(document.createTextNode(c))}" +
        "function scan(nodes){var t=[];for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!e||e.nodeType!==1)continue;var all=[e];" +
        "if(e.querySelectorAll){var q=e.querySelectorAll('[id],[class]');for(var k=0;k<q.length&&k<4000;k++)all.push(q[k])}" +
        "for(var j=0;j<all.length;j++){var x=all[j];if(x.id){var a='#'+x.id;if(!seen[a]){seen[a]=1;t.push(a)}}" +
        "var cl=x.classList;if(cl)for(var m=0;m<cl.length;m++){var b='.'+cl[m];if(!seen[b]){seen[b]=1;t.push(b)}}}}" +
        "if(t.length)add(B.tokens(H,t.join(',')))}" +
        "var go=function(){try{add(B.base(H));scan([document.documentElement]);var pend=[],q=0;" +
        "new MutationObserver(function(r){for(var i=0;i<r.length;i++){var n=r[i].addedNodes;for(var j=0;j<n.length;j++)pend.push(n[j])}" +
        "if(q)return;q=setTimeout(function(){q=0;var p=pend;pend=[];scan(p)},500)}).observe(document.documentElement,{childList:true,subtree:true})}catch(e){}};" +
        "if(document.documentElement&&(document.head||document.body))go();else document.addEventListener('DOMContentLoaded',go)}catch(e){}})()"
}
