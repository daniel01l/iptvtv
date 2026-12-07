package pl.iptv.tv.remote

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.data.Channel
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * (Po 7.45) Wynik startu kanału Live TV niezależny od silnika: zdarzenia Media3 ([pl.iptv.tv.ui.Playback]) i LibVLC
 * ([pl.iptv.tv.ui.LibVlcEngine]). Czytane przez diagnostykę zdalnego włączenia kanału ([RemoteDiag]).
 */
object LiveProbe {
    @Volatile var engine = ""; private set
    @Volatile var since = 0L; private set
    @Volatile var playingAt = 0L; private set
    @Volatile var frameAt = 0L; private set
    @Volatile var errorAt = 0L; private set
    @Volatile var error = ""; private set
    @Volatile var errorCode = 0; private set
    @Volatile var rebuffers = 0; private set

    private fun now() = android.os.SystemClock.uptimeMillis()

    /** Początek obserwacji (przed zdalnym włączeniem kanału). */
    fun reset() { engine = ""; since = now(); playingAt = 0; frameAt = 0; errorAt = 0; error = ""; errorCode = 0; rebuffers = 0 }
    fun playing(e: String) { engine = e; if (playingAt == 0L) playingAt = now() }
    fun frame(e: String) { engine = e; if (frameAt == 0L) frameAt = now() }
    fun error(e: String, text: String, code: Int = 0) { engine = e; errorAt = now(); error = text.take(160); errorCode = code }
    fun rebuffer(e: String) { engine = e; rebuffers++ }
}

/**
 * (Po 7.45) Diagnostyka kanału Live TV na zdalne żądanie z D-iptv Admin: sieć urządzenia, Internet, DNS i link kanału
 * (kod HTTP, czas pierwszego bajtu, przepustowość, lista HLS i pierwszy segment), dostawca (konto Xtream: stan, ważność,
 * limit połączeń; inny kanał z tego samego serwera), aplikacja i jej ustawienia, urządzenie i przebieg odtwarzania.
 * Każdy krok ma obszar ([AREAS]) – werdykt ([verdict]) wskazuje najbardziej prawdopodobną przyczynę.
 */
object RemoteDiag {
    const val OK = 0; const val WARN = 1; const val FAIL = 2; const val INFO = 3
    const val A_NET = "net"; const val A_INTERNET = "internet"; const val A_LINK = "link"; const val A_PROVIDER = "provider"
    const val A_APP = "app"; const val A_DEVICE = "device"
    /** Obszary w kolejności sprawdzania – pierwszy z błędem jest przyczyną (dalsze zwykle są jego skutkiem). */
    val AREAS = listOf(A_NET, A_INTERNET, A_PROVIDER, A_LINK, A_APP, A_DEVICE)
    val AREA_LABELS = mapOf(A_NET to "Sieć urządzenia", A_INTERNET to "Internet", A_LINK to "Link kanału", A_PROVIDER to "Dostawca",
        A_APP to "Aplikacja i ustawienia", A_DEVICE to "Urządzenie i odtwarzanie")
    /** Czas pobierania próbki strumienia i limity. */
    const val SAMPLE_MS = 3_000L
    const val SAMPLE_MAX_BYTES = 2_000_000
    const val PLAY_WAIT_MS = 15_000L
    const val PLAY_WATCH_MS = 4_000L
    const val SLOW_TTFB_MS = 2_500L
    const val SLOW_INTERNET_MS = 1_500L
    const val WEAK_RSSI = -75

    data class Check(val id: String, val area: String, val title: String, val status: Int, val detail: String) {
        fun json(): JSONObject = JSONObject().put("id", id).put("area", area).put("title", title).put("st", status).put("d", detail)
    }

    /** Klient z krótkimi limitami (diagnostyka nie może czekać minut na martwy serwer). */
    var http: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS).followRedirects(true).followSslRedirects(true).build()
    /** Adres sprawdzenia Internetu (testy podmieniają). */
    var internetUrl = "http://connectivitycheck.gstatic.com/generate_204"
    /** Testy: rozwiązywanie nazw. */
    var resolver: (String) -> List<String> = { h -> InetAddress.getAllByName(h).map { it.hostAddress.orEmpty() } }

    // ---------------- reguły (czyste) ----------------

    /** Opis kodu HTTP serwera kanału: (stan, obszar, opis). */
    fun classifyHttp(code: Int): Triple<Int, String, String> = when (code) {
        in 200..299, 206 -> Triple(OK, A_LINK, "Serwer odpowiada (HTTP $code)")
        401 -> Triple(FAIL, A_PROVIDER, "HTTP 401 – dostawca odrzuca logowanie (konto, hasło lub token w linku)")
        403 -> Triple(FAIL, A_PROVIDER, "HTTP 403 – dostawca blokuje dostęp (konto wygasło, limit połączeń, blokada IP lub kraju)")
        404, 410 -> Triple(FAIL, A_LINK, "HTTP $code – kanału nie ma pod tym adresem (link nieaktualny – odśwież listę)")
        429 -> Triple(FAIL, A_PROVIDER, "HTTP 429 – dostawca ogranicza liczbę połączeń (za dużo prób / urządzeń)")
        458, 509 -> Triple(FAIL, A_PROVIDER, "HTTP $code – przekroczony limit połączeń konta")
        in 500..599 -> Triple(FAIL, A_PROVIDER, "HTTP $code – awaria serwera dostawcy")
        in 300..399 -> Triple(WARN, A_LINK, "HTTP $code – przekierowanie bez celu")
        else -> Triple(FAIL, A_LINK, "HTTP $code – nieoczekiwana odpowiedź serwera")
    }

    /** Lista HLS: (warianty – adres i przepływność, segmenty). Adresy względne rozwiązywane względem [base]. */
    fun parseHls(text: String, base: String): Pair<List<Pair<String, Long>>, List<String>> {
        val variants = ArrayList<Pair<String, Long>>(); val segments = ArrayList<String>()
        var bw = -1L
        for (raw in text.lineSequence()) {
            val l = raw.trim(); if (l.isEmpty()) continue
            if (l.startsWith("#EXT-X-STREAM-INF", true)) {
                bw = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L; continue
            }
            if (l.startsWith("#")) continue
            val u = runCatching { URI(base).resolve(l).toString() }.getOrDefault(l)
            if (bw >= 0) { variants += u to bw; bw = -1 } else segments += u
        }
        return variants to segments
    }

    /** Werdykt: pierwszy obszar z błędem (potem z ostrzeżeniem) w kolejności [AREAS]; null – wszystko w porządku. */
    fun verdict(checks: List<Check>): Pair<String, String>? {
        for (level in listOf(FAIL, WARN)) for (a in AREAS) {
            val c = checks.firstOrNull { it.area == a && it.status == level } ?: continue
            return a to "${AREA_LABELS[a]}: ${c.detail}"
        }
        return null
    }

    /** Kbit/s z bajtów i czasu. */
    fun kbps(bytes: Long, ms: Long): Long = if (bytes <= 0) 0 else bytes * 8 / maxOf(ms, 1)

    // ---------------- sprawdzenia ----------------

    private fun headers(r: Request.Builder, ch: Channel): Request.Builder {
        if (ch.userAgent.isNotBlank()) r.header("User-Agent", ch.userAgent)
        else r.header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
        if (ch.referrer.isNotBlank()) r.header("Referer", ch.referrer)
        return r
    }

    class Sample(val code: Int, val type: String, val ttfbMs: Long, val bytes: Long, val ms: Long, val head: String, val finalUrl: String)

    /** Pobiera początek adresu: kod, typ, czas pierwszego bajtu, bajty w [SAMPLE_MS]. */
    fun sample(url: String, ch: Channel, limitMs: Long = SAMPLE_MS): Sample {
        val t0 = System.nanoTime()
        http.newCall(headers(Request.Builder().url(url), ch).build()).execute().use { r ->
            val ttfb = (System.nanoTime() - t0) / 1_000_000
            val body = r.body ?: return Sample(r.code, "", ttfb, 0, 0, "", r.request.url.toString())
            val type = r.header("Content-Type").orEmpty()
            val s = body.byteStream(); val buf = ByteArray(16 * 1024); var n = 0L; val start = System.nanoTime()
            val head = java.io.ByteArrayOutputStream()
            while (true) {
                val k = runCatching { s.read(buf) }.getOrDefault(-1); if (k <= 0) break
                if (head.size() < 64 * 1024) head.write(buf, 0, minOf(k, 64 * 1024 - head.size()))
                n += k
                if (n >= SAMPLE_MAX_BYTES || (System.nanoTime() - start) / 1_000_000 >= limitMs) break
            }
            return Sample(r.code, type, ttfb, n, (System.nanoTime() - start) / 1_000_000, String(head.toByteArray()), r.request.url.toString())
        }
    }

    private fun network(c: Context, out: MutableList<Check>) {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val n = runCatching { cm?.activeNetwork }.getOrNull()
        val caps = runCatching { cm?.getNetworkCapabilities(n) }.getOrNull()
        if (n == null || caps == null) { out += Check("network", A_NET, "Połączenie sieciowe", FAIL, "Urządzenie nie ma połączenia z siecią (Wi-Fi / Ethernet)"); return }
        val kind = when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "sieć komórkowa"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "inne"
        }
        val down = caps.linkDownstreamBandwidthKbps
        val validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        var detail = "$kind" + (if (down > 0) ", deklarowana prędkość ${down / 1000} Mb/s" else "")
        var st = if (validated) OK else WARN
        if (kind == "Wi-Fi") runCatching {
            @Suppress("DEPRECATION")
            val rssi = (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo.rssi
            if (rssi in -126..-1) { detail += ", sygnał $rssi dBm"; if (rssi < WEAK_RSSI) { st = maxOf(st, WARN); detail += " (słaby – przerwy w obrazie)" } }
        }
        if (!validated) detail += " – system nie potwierdził dostępu do Internetu"
        out += Check("network", A_NET, "Połączenie sieciowe", st, detail)
    }

    private fun internet(out: MutableList<Check>) {
        val t0 = System.nanoTime()
        val r = runCatching { http.newCall(Request.Builder().url(internetUrl).build()).execute().use { it.code } }
        val ms = (System.nanoTime() - t0) / 1_000_000
        out += r.fold({ code ->
            if (code in 200..299) Check("internet", A_INTERNET, "Dostęp do Internetu", if (ms > SLOW_INTERNET_MS) WARN else OK,
                "Odpowiedź po $ms ms" + if (ms > SLOW_INTERNET_MS) " (wolno – przeciążone łącze lub router)" else "")
            else Check("internet", A_INTERNET, "Dostęp do Internetu", WARN, "Nietypowa odpowiedź (HTTP $code) – sieć z logowaniem lub filtrowaniem")
        }, { Check("internet", A_INTERNET, "Dostęp do Internetu", FAIL, "Brak odpowiedzi z Internetu (${it.javaClass.simpleName}) – router, dostawca Internetu lub DNS") })
    }

    private fun link(ch: Channel, out: MutableList<Check>) {
        val url = ch.url
        val host = runCatching { URI(url).host }.getOrNull()
        if (host.isNullOrBlank()) { out += Check("link", A_LINK, "Link kanału", FAIL, "Nieprawidłowy adres kanału: ${url.take(80)}"); return }
        val ips = runCatching { resolver(host) }
        if (ips.isFailure || ips.getOrNull().isNullOrEmpty()) {
            out += Check("dns", A_PROVIDER, "Serwer dostawcy (DNS)", FAIL, "Nazwa $host nie istnieje lub DNS nie odpowiada – domena dostawcy wyłączona albo zablokowana przez operatora"); return
        }
        out += Check("dns", A_PROVIDER, "Serwer dostawcy (DNS)", OK, "$host → ${ips.getOrNull()!!.take(2).joinToString(", ")}")
        val s = runCatching { sample(url, ch) }
        val sm = s.getOrElse {
            val msg = when (it) {
                is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> "serwer $host nie odpowiada w czasie (przeciążony lub blokuje połączenia)"
                is java.net.ConnectException -> "serwer $host odrzuca połączenie (wyłączony lub zła usługa)"
                is javax.net.ssl.SSLException -> "błąd szyfrowania połączenia z $host (certyfikat / zegar urządzenia)"
                else -> "${it.javaClass.simpleName}: ${it.message}"
            }
            out += Check("link", A_PROVIDER, "Odpowiedź serwera kanału", FAIL, msg.replaceFirstChar { c -> c.uppercase() }); return
        }
        val (st, area, d) = classifyHttp(sm.code)
        val slow = sm.ttfbMs > SLOW_TTFB_MS
        out += Check("link", area, "Odpowiedź serwera kanału", if (st == OK && slow) WARN else st,
            d + ", pierwszy bajt po ${sm.ttfbMs} ms" + (if (slow) " (wolny serwer – długi start kanału)" else ""))
        if (st != OK) return
        val isHls = sm.head.trimStart().startsWith("#EXTM3U") || sm.type.contains("mpegurl", true)
        if (sm.type.contains("text/html", true) && !isHls) {
            out += Check("content", A_PROVIDER, "Zawartość strumienia", FAIL, "Serwer zwraca stronę WWW zamiast obrazu – zwykle komunikat o wygaśnięciu konta lub blokadzie"); return
        }
        if (!isHls) {
            val k = kbps(sm.bytes, sm.ms)
            out += if (sm.bytes == 0L) Check("content", A_LINK, "Dane strumienia", FAIL, "Serwer nie wysyła danych (pusty strumień – kanał nie nadaje)")
            else Check("content", A_LINK, "Dane strumienia", if (k < 1_500) WARN else OK, "Przepływ ok. ${k} kb/s" + if (k < 1_500) " – za mało dla obrazu HD (wolne łącze lub serwer)" else "")
            return
        }
        // HLS: wariant → lista segmentów → pierwszy segment
        var (variants, segments) = parseHls(sm.head, sm.finalUrl)
        var need = 0L
        if (variants.isNotEmpty()) {
            val v = variants.maxBy { it.second }; need = v.second
            val sub = runCatching { sample(v.first, ch, 2_000) }.getOrNull()
            if (sub == null || sub.code !in 200..299) { out += Check("hls", A_PROVIDER, "Lista HLS", FAIL, "Wariant obrazu niedostępny (HTTP ${sub?.code ?: "brak odpowiedzi"})"); return }
            segments = parseHls(sub.head, sub.finalUrl).second
        }
        val seg = segments.lastOrNull()
        if (seg == null) { out += Check("hls", A_LINK, "Lista HLS", FAIL, "Lista HLS bez segmentów – kanał nie nadaje"); return }
        val ss = runCatching { sample(seg, ch, 2_500) }.getOrNull()
        if (ss == null || ss.code !in 200..299 || ss.bytes == 0L) {
            out += Check("hls", A_PROVIDER, "Segment obrazu", FAIL, "Segment niedostępny (HTTP ${ss?.code ?: "brak odpowiedzi"}) – serwer dostawcy"); return
        }
        val k = kbps(ss.bytes, ss.ms)
        val slow2 = need > 0 && k * 1000 < need * 12 / 10
        out += Check("hls", A_LINK, "Segment obrazu (HLS)", if (slow2) WARN else OK,
            "Pobieranie ok. $k kb/s" + (if (need > 0) ", kanał potrzebuje ok. ${need / 1000} kb/s" else "") +
                if (slow2) " – łącze lub serwer za wolne (przycięcia)" else "")
    }

    /** Konto Xtream (gdy lista z Xtream): stan, ważność, limit połączeń; [other] – inny kanał z tego samego serwera. */
    private fun provider(ch: Channel, out: MutableList<Check>, other: Boolean = true) {
        val src = runCatching { Prefs.playlistSource }.getOrDefault("")
        val cr = runCatching { pl.iptv.tv.data.Xtream.detect(src) }.getOrNull()
        if (cr != null) runCatching {
            val u = "${cr.base}/player_api.php?username=${java.net.URLEncoder.encode(cr.user, "UTF-8")}&password=${java.net.URLEncoder.encode(cr.pass, "UTF-8")}"
            val j = http.newCall(Request.Builder().url(u).header("User-Agent", "VLC/3.0.20").build()).execute().use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}"); JSONObject(it.body!!.string()) }
            val ui = j.optJSONObject("user_info") ?: throw IOException("brak danych konta")
            val status = ui.optString("status"); val exp = ui.optString("exp_date").toLongOrNull()
            val act = ui.optString("active_cons").toIntOrNull() ?: 0; val max = ui.optString("max_connections").toIntOrNull() ?: 0
            val expTxt = exp?.let { " • ważne do " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.US).format(java.util.Date(it * 1000)) }.orEmpty()
            val (st, d) = when {
                !status.equals("Active", true) -> FAIL to "Konto: $status$expTxt – dostawca wyłączył dostęp"
                exp != null && exp * 1000 < System.currentTimeMillis() -> FAIL to "Konto wygasło$expTxt"
                max > 0 && act >= max -> WARN to "Wykorzystane połączenia $act z $max – inne urządzenie ogląda; kanał może nie ruszyć$expTxt"
                else -> OK to "Konto aktywne, połączenia $act z ${if (max > 0) max else "?"}$expTxt"
            }
            out += Check("account", A_PROVIDER, "Konto u dostawcy (Xtream)", st, d)
        }.onFailure { out += Check("account", A_PROVIDER, "Konto u dostawcy (Xtream)", WARN, "Nie udało się sprawdzić konta: ${it.message}") }
        // inny kanał z tego samego serwera: odróżnia awarię jednego kanału od awarii dostawcy
        if (!other) return
        val host = runCatching { URI(ch.url).host }.getOrNull() ?: return
        val other = Repository.channels.asSequence().filter { it.key != ch.key && runCatching { URI(it.url).host }.getOrNull() == host }.firstOrNull() ?: return
        val r = runCatching { http.newCall(headers(Request.Builder().url(other.url), other).build()).execute().use { it.code } }
        out += r.fold({ code -> if (code in 200..299) Check("other", A_PROVIDER, "Inny kanał tego dostawcy", INFO, "„${other.name}” odpowiada (HTTP $code) – serwer działa")
            else Check("other", A_PROVIDER, "Inny kanał tego dostawcy", WARN, "„${other.name}”: HTTP $code – problem całego dostawcy") },
            { Check("other", A_PROVIDER, "Inny kanał tego dostawcy", WARN, "„${other.name}” też nie odpowiada – problem całego dostawcy") })
    }

    private fun app(c: Context, ch: Channel, out: MutableList<Check>) {
        val ver = runCatching { pl.iptv.tv.update.Updater.currentName(c) }.getOrDefault("?")
        val kind = runCatching { pl.iptv.tv.ui.PlayerKind.GLOBAL_LABELS.getOrNull(Prefs.playerKind) }.getOrNull() ?: "?"
        val override = runCatching { pl.iptv.tv.data.ChannelEngineOverrides.has(ch) }.getOrDefault(false)
        out += Check("version", A_APP, "Wersja i odtwarzacz", INFO, "D-iptv Player $ver • odtwarzacz: $kind" + (if (override) " • kanał ma własny silnik („Silnik kanału”)" else "") +
            (if (Prefs.lowPerf) " • tryb słabszych urządzeń" else "") + (if (!Prefs.hwAccel) " • akceleracja sprzętowa wyłączona" else ""))
        val days = runCatching { pl.iptv.tv.data.Playlists.daysLeft() }.getOrNull()
        if (days != null && days < 0) out += Check("expiry", A_APP, "Ważność listy", FAIL, "Lista wygasła ${-days} dni temu (data w aplikacji)")
        if (runCatching { pl.iptv.tv.data.Parental.isLocked(ch) }.getOrDefault(false)) out += Check("parental", A_APP, "Kontrola rodzicielska", WARN, "Kanał jest zablokowany – start wymaga PIN-u na urządzeniu")
        if (ch.hidden) out += Check("hidden", A_APP, "Kanał ukryty", WARN, "Kanał jest ukryty w Edytorze listy")
        if (Repository.current(ch) == null) out += Check("epg", A_APP, "Program TV", INFO, "Brak bieżącej audycji w programie TV dla tego kanału")
    }

    private fun device(c: Context, out: MutableList<Check>) {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo(); runCatching { am?.getMemoryInfo(mi) }
        val free = mi.availMem / 1_048_576; val total = mi.totalMem / 1_048_576
        out += Check("device", A_DEVICE, "Urządzenie", if (mi.lowMemory) WARN else INFO,
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, RAM wolne $free z $total MB" +
                if (mi.lowMemory) " – mało pamięci (system zamyka aplikacje, dekoder może nie ruszyć)" else "")
    }

    /** Czy aplikacja może otworzyć odtwarzacz (na ekranie, zgoda na okna nad innymi albo Android < 10). */
    fun canShow(c: Context): Boolean = pl.iptv.tv.IptvApp.topActivity != null || android.os.Build.VERSION.SDK_INT < 29 ||
        runCatching { android.provider.Settings.canDrawOverlays(c) }.getOrDefault(false)

    /** Obserwacja startu po włączeniu kanału: pierwsza klatka / błąd / przycięcia. */
    fun watchPlayback(out: MutableList<Check>, sleep: (Long) -> Unit = { Thread.sleep(it) }, waitMs: Long = PLAY_WAIT_MS) {
        val P = LiveProbe
        var waited = 0L
        while (waited < waitMs && P.frameAt == 0L && P.errorAt == 0L) { sleep(250); waited += 250 }
        val m3 = pl.iptv.tv.ui.Playback.stats
        if (P.errorAt != 0L && P.frameAt == 0L) {
            out += Check("play", A_DEVICE, "Odtwarzanie (${P.engine.ifBlank { "?" }})", FAIL, "Błąd odtwarzacza: ${P.error}" + hint(P.error))
            return
        }
        if (P.frameAt == 0L) {
            val noData = m3 == null || m3.dataMs < 0
            out += Check("play", if (noData) A_LINK else A_DEVICE, "Odtwarzanie", FAIL,
                if (noData) "Po ${waitMs / 1000} s brak danych ze strumienia – kanał nie nadaje lub serwer nie wysyła obrazu"
                else "Dane płyną, ale obraz nie pojawił się w ${waitMs / 1000} s – dekoder urządzenia (spróbuj silnika LibVLC lub dekodera programowego)")
            return
        }
        val start = P.frameAt - P.since
        val reb0 = P.rebuffers
        sleep(PLAY_WATCH_MS)
        val reb = P.rebuffers - reb0 + (m3?.rebuffers ?: 0)
        val dropped = m3?.dropped ?: 0
        val dec = runCatching { pl.iptv.tv.ui.Playback.videoDecoder }.getOrNull()
        val fmt = runCatching { pl.iptv.tv.ui.Playback.player?.videoFormat?.let { "${it.width}×${it.height}" } }.getOrNull()
        val st = if (reb > 0 || dropped > 40) WARN else OK
        out += Check("play", A_DEVICE, "Odtwarzanie (${P.engine.ifBlank { "Media3" }})", st,
            "Obraz po $start ms" + (fmt?.let { ", $it" } ?: "") + (dec?.let { ", dekoder $it" } ?: "") +
                (if (reb > 0) ", przycięcia: $reb (łącze / bufor)" else "") + (if (dropped > 40) ", zgubione klatki: $dropped (dekoder nie nadąża)" else ""))
    }

    private fun hint(e: String): String = when {
        e.contains("DECOD", true) || e.contains("decoder", true) -> " – dekoder urządzenia nie obsługuje tego obrazu (LibVLC / dekoder programowy)"
        e.contains("HTTP", true) || e.contains("IO_", true) || e.contains("NETWORK", true) -> " – problem z pobieraniem strumienia (dostawca / łącze)"
        e.contains("PARSING", true) || e.contains("CONTAINER", true) -> " – nieobsługiwany format strumienia (spróbuj LibVLC)"
        else -> ""
    }

    /**
     * Pełna diagnostyka kanału. [start] – kanał został właśnie włączony (obserwacja odtwarzania). Wynik: sprawdzenia, werdykt.
     * Wywoływać poza wątkiem głównym.
     */
    fun run(c: Context, ch: Channel, start: Boolean, started: Boolean, startNote: String = ""): JSONObject {
        val out = java.util.Collections.synchronizedList(ArrayList<Check>())
        // włączony kanał: najpierw przebieg odtwarzania – gdy obraz płynie, bez drugiego połączenia ze strumieniem (konta z limitem
        // 1 połączenia rozłączyłyby właśnie oglądany kanał); próbka strumienia tylko, gdy odtwarzanie nie ruszyło
        var playing = false
        if (start) {
            if (!started) out += Check("screen", A_APP, "Otwarcie odtwarzacza", FAIL, startNote.ifBlank { "Nie udało się otworzyć odtwarzacza" })
            else { val pl = ArrayList<Check>(); watchPlayback(pl); out += pl; playing = pl.any { it.id == "play" && it.status != FAIL } }
        }
        // sprawdzenia sieciowe równolegle (każde z własnym limitem czasu) – cała diagnostyka mieści się w czasie oczekiwania Admina
        val jobs = listOf(
            Thread { network(c, out); internet(out) },
            Thread { provider(ch, out, other = !playing) },
            Thread { if (playing) out += Check("link", A_LINK, "Link kanału", OK, "Dane płyną – kanał odtwarza się (bez dodatkowego połączenia)") else link(ch, out) },
        )
        jobs.forEach { it.isDaemon = true; it.start() }
        jobs.forEach { runCatching { it.join(LINK_BUDGET_MS) } }
        app(c, ch, out); device(c, out)
        val order = listOf("screen", "network", "internet", "account", "dns", "other", "link", "content", "hls", "version", "expiry", "parental", "hidden", "epg", "device", "play")
        return report(ch, synchronized(out) { out.sortedBy { order.indexOf(it.id).let { i -> if (i < 0) order.size else i } } })
    }
    /** Najdłuższe oczekiwanie na sprawdzenia sieciowe (DNS + odpowiedź + lista HLS + segment). */
    const val LINK_BUDGET_MS = 40_000L

    fun report(ch: Channel, out: List<Check>): JSONObject {
        val v = verdict(out)
        return JSONObject().put("key", ch.key).put("name", ch.name).put("number", ch.number)
            .put("checks", JSONArray().apply { out.forEach { put(it.json()) } })
            .put("area", v?.first ?: "").put("verdict", v?.second ?: "Nie znaleziono problemów – kanał powinien działać")
    }
}
