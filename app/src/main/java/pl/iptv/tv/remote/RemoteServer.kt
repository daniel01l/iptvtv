package pl.iptv.tv.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import pl.iptv.tv.data.M3uParser
import pl.iptv.tv.data.Playlists
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StubeImport
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Mały serwer HTTP w sieci lokalnej: przyjmuje listę z przeglądarki (formularz) lub z aplikacji na telefonie.
 * Wymaga kodu PIN wyświetlanego na tym urządzeniu.
 */
object RemoteServer {
    const val PORT = 8765
    const val SERVICE_TYPE = "_iptvtv._tcp."
    private const val MAX_BODY = 60 * 1024 * 1024
    /** (po 7.46) Ścieżka wysyłania plików do eksploratora (treść strumieniem). */
    const val FILES_UPLOAD = "/api/files/upload"

    private var server: ServerSocket? = null
    /**
     * (7.27) Wątki obsługi żądań: dawniej stała pula 3 wątków – przeglądarka (zwłaszcza po zeskanowaniu kodu QR) otwiera kilka połączeń
     * „na zapas” bez żądania, każde trzymało wątek do 30 s i strona nie ładowała się nawet po ręcznym wpisaniu adresu.
     * Teraz pula rosnąca do [MAX_THREADS], bez kolejki; nadmiar połączeń jest od razu zamykany.
     */
    private val pool = java.util.concurrent.ThreadPoolExecutor(0, MAX_THREADS, 30L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue())
    const val MAX_THREADS = 24
    /** (7.27) Najdłuższe oczekiwanie na nagłówki żądania (puste połączenie przeglądarki zwalnia wątek po tym czasie). */
    const val HEADER_TIMEOUT_MS = 8_000
    private var nsd: NsdManager.RegistrationListener? = null
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    /** Wywoływane na wątku głównym po odebraniu listy. */
    var listener: (() -> Unit)? = null
    /** Odświeżenie ekranu po zmianach z zewnątrz (polecenia administratora). */
    fun notifyChanged() { main.post { listener?.invoke() } }

    val running get() = server?.isClosed == false
    val deviceName: String get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    fun ensurePin(): String {
        if (Prefs.remotePin.length != 4) Prefs.remotePin = (1000..9999).random().toString()
        return Prefs.remotePin
    }

    /**
     * Adresy IPv4 urządzenia, najpierw ten w sieci lokalnej (Wi-Fi / Ethernet) – pierwszy trafia do kodów QR.
     * (7.25) Dawniej kolejność z systemu: pierwszy bywał adresem sieci komórkowej, VPN albo hotspotu – telefon po zeskanowaniu
     * kodu nie mógł otworzyć strony, a ręcznie wpisany adres Wi-Fi działał.
     */
    fun localIps(): List<String> = runCatching {
        val ranked = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<Inet4Address>().map { n.name.orEmpty() to it.hostAddress!! } }
            .let { rankIps(it) }
        // (7.40) adres sieci, przez którą urządzenie faktycznie jest teraz połączone (Wi-Fi / Ethernet), zawsze pierwszy – przy kilku
        // interfejsach (Ethernet + Wi-Fi, hotspot, Wi-Fi Direct) sama nazwa interfejsu nie mówi, który adres widzi telefon
        val active = activeIps().filter { it in ranked }
        (active + ranked).distinct()
    }.getOrDefault(emptyList())

    /** Adresy IPv4 aktywnej sieci lokalnej (Wi-Fi / Ethernet) z systemu; pusto – brak albo sieć komórkowa / VPN. */
    private fun activeIps(): List<String> = runCatching {
        if (!::app.isInitialized) return emptyList()
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.activeNetwork ?: return emptyList()
        val caps = cm.getNetworkCapabilities(net) ?: return emptyList()
        if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return emptyList()
        cm.getLinkProperties(net)?.linkAddresses.orEmpty().mapNotNull { (it.address as? Inet4Address)?.hostAddress }
    }.getOrDefault(emptyList())

    /**
     * (po 7.46) Emulator Androida na komputerze (LDPlayer, BlueStacks, MuMu, Nox, emulator Android Studio) w domyślnym trybie NAT:
     * adres urządzenia (10.0.2.x, 172.16–31.x) istnieje tylko wewnątrz emulatora – telefon ani przeglądarka komputera go nie
     * otworzą, więc kody QR i wpisany adres „nie działają”. Aplikacja nie może tego obejść; [natHint] mówi, co zrobić.
     */
    fun isEmulator(): Boolean = runCatching {
        val b = (android.os.Build.FINGERPRINT + " " + android.os.Build.HARDWARE + " " + android.os.Build.PRODUCT + " " +
            android.os.Build.MODEL + " " + android.os.Build.MANUFACTURER + " " + android.os.Build.BOARD).lowercase()
        if (b.contains("robolectric")) return false
        EMU_MARKS.any { b.contains(it) } || EMU_FILES.any { java.io.File(it).exists() }
    }.getOrDefault(false)

    private val EMU_MARKS = listOf("ranchu", "goldfish", "vbox86", "vbox", "ttvm", "nox", "ldplayer", "bluestacks", "mumu", "genymotion", "sdk_gphone", "emulator")
    private val EMU_FILES = listOf("/system/bin/ldinit", "/system/bin/ldmountsf", "/system/lib/libldutils.so", "/system/bin/nox-prop",
        "/system/bin/bstk", "/data/.bluestacks.prop", "/system/bin/microvirtd")

    /** Adres w typowej sieci NAT emulatora (nie 192.168.x – po włączeniu mostka emulator dostaje adres z sieci domowej). */
    fun isNatAddress(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31)
    }

    /** Wskazówka dla emulatora w trybie NAT; null – zwykłe urządzenie albo emulator z mostkiem sieciowym. */
    fun natHint(): String? {
        val ip = localIps().firstOrNull() ?: return null
        if (!isEmulator() || !isNatAddress(ip)) return null
        return NAT_HINT.replace("{}", ip)
    }

    const val NAT_HINT = "To emulator na komputerze w trybie NAT – adres {} jest widoczny tylko wewnątrz emulatora, więc telefon ani " +
        "przeglądarka komputera go nie otworzą (kod QR też). W LDPlayer: Ustawienia → Sieć → włącz „Mostek sieciowy” (bridge, " +
        "instaluje sterownik) i uruchom emulator ponownie – dostanie adres z Twojej sieci (192.168…). Na samym komputerze: " +
        "adb forward tcp:8765 tcp:8765 i adres http://localhost:8765."

    @Volatile private var natWarned = false
    private fun warnNatOnce() {
        if (natWarned) return
        natWarned = true
        val hint = runCatching { natHint() }.getOrNull() ?: return
        android.util.Log.w("RemoteServer", hint)
        val a = app
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { pl.iptv.tv.ui.I18n.makeToast(a, hint, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    /** (7.25) Kolejność adresów: (nazwa interfejsu, IPv4) → najpierw Wi-Fi / Ethernet z adresem prywatnym, na końcu komórkowe / VPN / link-local. */
    fun rankIps(list: List<Pair<String, String>>): List<String> = list.sortedBy { (name, ip) -> ipRank(name, ip) }.map { it.second }.distinct()

    private fun ipRank(name: String, ip: String): Int {
        val n = name.lowercase()
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        val private = p.size == 4 && (p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31))
        val linkLocal = p.size == 4 && p[0] == 169 && p[1] == 254
        val cgnat = p.size == 4 && p[0] == 100 && p[1] in 64..127
        val mobile = listOf("rmnet", "ccmni", "pdp", "radio", "wwan", "clat", "v4-", "seth", "usb", "rndis").any { n.startsWith(it) }
        val tunnel = listOf("tun", "ppp", "ipsec", "wg", "tap", "dummy", "docker", "veth", "br-", "virbr", "p2p", "ap", "swlan").any { n.startsWith(it) }
        val lan = listOf("wlan", "eth", "en", "wl", "mlan", "ra").any { n.startsWith(it) } && !tunnel
        return when {
            linkLocal -> 9
            lan && private -> 0
            lan -> 1
            private && !mobile && !tunnel -> 2
            mobile || cgnat -> 7
            tunnel -> 6
            else -> 4
        }
    }

    val appContext: Context get() = app

    /** Kontekst bez uruchamiania serwera (dla przekaźnika internetowego). */
    fun init(c: Context) { app = c.applicationContext }

    /** (7.40) Port, na którym serwer faktycznie słucha ([PORT], a gdy zajęty – jeden z [PORT_TRIES] kolejnych); adresy i kody QR biorą go stąd. */
    @Volatile var port = PORT; private set
    const val PORT_TRIES = 5
    const val NO_CONSENT = "Odbieranie list i playlist jest wyłączone na tym urządzeniu – włącz: Ustawienia → Listy → „Odbieraj listy z innych urządzeń”"
    /** Przyczyna nieudanego startu (okna z adresem strony pokazują ją zamiast niedziałającego kodu QR); pusty – serwer działa. */
    @Volatile var lastError = ""; private set
    /** Okno „Dodaj playlistę” otwarte – link do playlisty z telefonu przyjmowany także bez stałej zgody na odbiór list. */
    @Volatile var playlistWindowOpen = false

    /**
     * Start serwera strony (bez zmian, gdy już działa); true – słucha.
     * (7.40) Strona bywała nieosiągalna, choć ekran pokazywał adres i kod QR:
     *  - port zajęty (np. druga wersja aplikacji na tym samym urządzeniu) – start kończył się po cichu; teraz kolejne porty
     *    ([PORT_TRIES]) i jawny [lastError];
     *  - błąd `accept()` kończył wątek nasłuchu, a gniazdo zostawało otwarte ([running] = true, nikt nie odbierał połączeń) – teraz
     *    chwilowy błąd nie przerywa pętli, a koniec wątku zawsze zamyka gniazdo (następny [start] uruchamia serwer od nowa).
     */
    @Synchronized fun start(c: Context): Boolean {
        app = c.applicationContext
        warnNatOnce()
        if (running) return true
        ensurePin()
        var s: ServerSocket? = null; var err = ""
        for (p in PORT until PORT + PORT_TRIES) {
            try {
                val x = ServerSocket(); x.reuseAddress = true
                x.bind(java.net.InetSocketAddress(p), 50)
                s = x; port = p; break
            } catch (e: Exception) { err = e.message ?: e.javaClass.simpleName }
        }
        if (s == null) { lastError = "port $PORT zajęty albo sieć niedostępna ($err)"; return false }
        lastError = ""
        server = s
        val sock0 = s
        Thread({
            var errors = 0
            while (!sock0.isClosed) {
                val sock = try { sock0.accept() } catch (e: Exception) {
                    if (sock0.isClosed || ++errors > 20) break
                    runCatching { Thread.sleep(200) }; continue
                }
                errors = 0
                if (runCatching { pool.execute { runCatching { handle(sock) }; runCatching { sock.close() } } }.isFailure) runCatching { sock.close() }
            }
            runCatching { sock0.close() }
            synchronized(this@RemoteServer) { if (server === sock0) server = null }
        }, "RemoteServer").start()
        register()
        return true
    }

    /** Adres strony na telefon: `http://IP:port` + [path]; null – brak adresu w sieci lokalnej. */
    fun pageUrl(path: String = ""): String? = localIps().firstOrNull()?.let { "http://$it:$port$path" }

    /**
     * Sprawdzenie od środka, czy serwer odpowiada (połączenie z własnym portem, `/api/info`) – w tle; false: serwer nie działa
     * (okno pokazuje wtedy przyczynę zamiast adresu). Nie wykrywa blokady po stronie sieci (izolacja urządzeń w routerze, sieć gościnna).
     */
    fun selfCheck(): Boolean = runCatching {
        Socket().use { sk ->
            sk.connect(java.net.InetSocketAddress("127.0.0.1", port), 1500); sk.soTimeout = 2500
            sk.getOutputStream().apply { write("GET /api/info HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray()); flush() }
            val head = ByteArray(12); var n = 0
            while (n < head.size) { val r = sk.getInputStream().read(head, n, head.size - n); if (r < 0) break; n += r }
            String(head, 0, n, Charsets.ISO_8859_1).startsWith("HTTP/1.1 200")
        }
    }.getOrDefault(false)

    @Synchronized fun stop() {
        runCatching { server?.close() }; server = null
        nsd?.let { l -> runCatching { (app.getSystemService(Context.NSD_SERVICE) as NsdManager).unregisterService(l) } }; nsd = null
    }

    /** Ponowna rejestracja usługi NSD (zmiana atrybutów, np. włączenie odbioru linków). */
    @Synchronized fun refreshService() {
        if (!running) return
        nsd?.let { l -> runCatching { (app.getSystemService(Context.NSD_SERVICE) as NsdManager).unregisterService(l) } }; nsd = null
        register()
    }

    private fun register() {
        // atrybuty TXT: telefon widzi z listy usług nazwę, wersję protokołu i to, że odbiór linków jest włączony (PIN nie jest publikowany)
        val info = NsdServiceInfo().apply {
            serviceName = "IptvTv-$deviceName"; serviceType = SERVICE_TYPE; port = PORT
            runCatching {
                setAttribute("v", "2"); setAttribute("name", deviceName.take(60))
                setAttribute("cast", if (Prefs.castReceiver) "1" else "0"); setAttribute("api", "/api/cast"); setAttribute("pin", "1")
            }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        runCatching { (app.getSystemService(Context.NSD_SERVICE) as NsdManager).registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsd = l }
    }

    // ---------------- HTTP ----------------

    private class Req(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray,
                      /** (po 7.46) Wysyłanie plików do eksploratora: treść czytana strumieniem (bez limitu [MAX_BODY]). */
                      val stream: java.io.InputStream? = null, val length: Long = 0)

    private fun read(sock: Socket): Req? {
        sock.soTimeout = HEADER_TIMEOUT_MS      // (7.27) puste połączenie „na zapas” nie trzyma wątku długo
        val inp = BufferedInputStream(sock.getInputStream())
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read(); if (b < 0) return null
            // (7.40) przeglądarka próbuje najpierw HTTPS (adres wpisany bez „http://”): początek uzgadniania TLS – zamknięcie od razu,
            // żeby przeszła na zwykłe HTTP bez czekania na limit nagłówków
            if (head.size() == 0 && b == 0x16) return null
            head.write(b); last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 16_384) return null
        }
        val lines = head.toString("ISO-8859-1").split("\r\n")
        val (method, path) = lines[0].split(" ").let { it[0] to it.getOrElse(1) { "/" } }
        val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        // (po 7.46) galeria z telefonu: plik multipart czytany strumieniem, WebSocket – połączenie przekazane dalej
        if ((method == "POST" && path.startsWith(pl.iptv.tv.gallerycast.GalleryCastServer.UPLOAD)) ||
            (method == "GET" && path.startsWith(pl.iptv.tv.gallerycast.GalleryCastServer.WS))) {
            sock.soTimeout = 60_000
            return Req(method, path, headers, ByteArray(0), inp, headers["content-length"]?.toLongOrNull() ?: -1L)
        }
        if (method == "POST" && (path.startsWith(FILES_UPLOAD) || path.startsWith(pl.iptv.tv.appinstaller.AppsRemote.UPLOAD))) {
            sock.soTimeout = 60_000
            return Req(method, path, headers, ByteArray(0), inp, headers["content-length"]?.toLongOrNull() ?: -1L)
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > MAX_BODY) return null
        sock.soTimeout = 30_000                 // treść (plik listy, APK) – dłuższy limit
        val body = ByteArray(len); var off = 0
        while (off < len) { val r = inp.read(body, off, len - off); if (r < 0) break; off += r }
        return Req(method, path, headers, body)
    }

    private fun respond(sock: Socket, code: Int, type: String, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        val status = when (code) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Bad Request" }
        sock.getOutputStream().apply {
            write("HTTP/1.1 $code $status\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(b); flush()
        }
    }

    private fun handle(sock: Socket) {
        val r = read(sock) ?: return respond(sock, 400, "text/plain", "Błędne żądanie")
        // (po 7.46) galeria z telefonu (strona /cast, WebSocket /ws/cast, /api/gallery/…)
        if (pl.iptv.tv.gallerycast.GalleryCastServer.handle(sock, r.method, r.path, r.headers, r.stream, r.length)) return
        // sterowanie STube z telefonu (strona /stube, API /api/stube/… z kodem parowania)
        StubeRemote.handle(r.method, r.path, r.headers, r.body)?.let { (code, type, body) -> return respond(sock, code, type, body) }
        when {
            r.method == "GET" && r.path.startsWith("/api/info") ->
                respond(sock, 200, "application/json", JSONObject().put("name", deviceName).put("app", "IptvTv").put("cast", Prefs.castReceiver).toString())
            // (7.15) „wyślij na telewizor”: link (playlista YouTube / Spotify, film YouTube) → kolejka i odtwarzanie ([CastReceiver])
            r.method == "POST" && r.path.startsWith("/api/cast") -> {
                val res = receiveCast(r.headers["x-pin"].orEmpty(), dec(r.headers["x-url"]).ifBlank { String(r.body, Charsets.UTF_8) })
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            // (7.21) klucz TMDB z telefonu (kod QR w Stremio → „Klucz TMDB”): strona /tmdb i zapis /api/tmdb z kodem PIN
            r.method == "GET" && r.path.startsWith("/tmdb") -> respond(sock, 200, "text/html", tmdbPage())
            r.method == "POST" && r.path.startsWith("/api/tmdb") -> {
                val ok = r.headers["x-pin"].orEmpty() == Prefs.remotePin
                val key = String(r.body, Charsets.UTF_8).trim()
                if (ok && key.length in 16..64) { Prefs.tmdbApiKey = key; pl.iptv.tv.data.StremioTmdb.clearCache(); pl.iptv.tv.ui.TmdbKeyUi.onRemoteKey?.invoke() }
                respond(sock, if (ok) 200 else 403, "application/json", JSONObject().put("ok", ok && key.length in 16..64).put("message", if (!ok) "Błędny kod PIN" else if (key.length !in 16..64) "Nieprawidłowy klucz" else "Zapisano – wróć do telewizora").toString())
            }
            // (po 7.46) przeglądarka: telefon jako klawiatura (kod QR obok paska adresu) – strona /browser i /api/browser z kodem PIN
            r.method == "GET" && r.path.startsWith("/browser") -> respond(sock, 200, "text/html", pl.iptv.tv.browser.BrowserRemote.page(deviceName))
            r.method == "POST" && r.path.startsWith("/api/browser") -> {
                val ok = r.headers["x-pin"].orEmpty() == Prefs.remotePin && Prefs.remotePin.isNotEmpty()
                val res = if (!ok) false to "Błędny kod PIN" else pl.iptv.tv.browser.BrowserRemote.receive(appContext, r.headers["x-mode"].orEmpty(), String(r.body, Charsets.UTF_8))
                respond(sock, if (ok) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            // (po 7.46) eksplorator plików: pliki z telefonu do otwartego folderu (strona /files, strumieniowo /api/files/upload)
            // (po 7.46) szybki instalator: link / plik APK z telefonu (strona /apps, /api/apps/url, strumieniowo /api/apps/upload)
            r.method == "GET" && r.path.startsWith("/apps") -> respond(sock, 200, "text/html", pl.iptv.tv.appinstaller.AppsRemote.page(deviceName))
            r.method == "POST" && r.path.startsWith(pl.iptv.tv.appinstaller.AppsRemote.URL_PATH) -> {
                val ok = r.headers["x-pin"].orEmpty() == Prefs.remotePin && Prefs.remotePin.isNotEmpty()
                val res = pl.iptv.tv.appinstaller.AppsRemote.receiveUrl(ok, String(r.body, Charsets.UTF_8))
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            r.method == "POST" && r.path.startsWith(pl.iptv.tv.appinstaller.AppsRemote.UPLOAD) -> {
                val ok = r.headers["x-pin"].orEmpty() == Prefs.remotePin && Prefs.remotePin.isNotEmpty()
                val res = pl.iptv.tv.appinstaller.AppsRemote.receiveFile(ok, dec(r.headers["x-name"]), r.stream ?: java.io.ByteArrayInputStream(r.body), r.length)
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            r.method == "GET" && r.path.startsWith("/files") -> respond(sock, 200, "text/html", pl.iptv.tv.filemanager.FilesRemote.page(deviceName))
            r.method == "POST" && r.path.startsWith(FILES_UPLOAD) -> {
                val ok = r.headers["x-pin"].orEmpty() == Prefs.remotePin && Prefs.remotePin.isNotEmpty()
                val res = pl.iptv.tv.filemanager.FilesRemote.receive(ok, dec(r.headers["x-name"]), r.stream ?: java.io.ByteArrayInputStream(r.body), r.length)
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            r.method == "GET" -> respond(sock, 200, "text/html", page())
            r.method == "POST" && r.path.startsWith("/api/playlist") -> {
                val h = r.headers
                val res = receiveFromPage(h["x-pin"].orEmpty(), dec(h["x-name"]), dec(h["x-url"]), r.body, dec(h["x-epg"]), dec(h["x-expiry"]), h["x-activate"] == "1")
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            r.method == "POST" && r.path.startsWith("/api/apk") -> {
                val res = receiveApk(r.headers["x-pin"].orEmpty(), r.body)
                respond(sock, if (res.first) 200 else 403, "application/json", JSONObject().put("ok", res.first).put("message", res.second).toString())
            }
            r.method == "POST" && r.path.startsWith("/upload-apk") -> {
                val f = multipart(r)
                val res = receiveApk(f["pin"]?.text.orEmpty(), f["apk"]?.bytes ?: ByteArray(0))
                respond(sock, 200, "text/html", page(if (res.first) "✔ ${res.second}" else "✖ ${res.second}"))
            }
            r.method == "POST" && r.path.startsWith("/upload") -> {
                val f = multipart(r)
                val res = receiveFromPage(f["pin"]?.text.orEmpty(), f["name"]?.text.orEmpty(), f["url"]?.text.orEmpty(), f["file"]?.bytes ?: ByteArray(0),
                    f["epg"]?.text.orEmpty(), f["expiry"]?.text.orEmpty(), f["activate"] != null)
                respond(sock, 200, "text/html", page(if (res.first) "✔ ${res.second}" else "✖ ${res.second}"))
            }
            else -> respond(sock, 404, "text/plain", "Nie znaleziono")
        }
    }

    private fun dec(s: String?) = s?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()

    private class Part(val bytes: ByteArray) { val text get() = String(bytes, Charsets.UTF_8).trim() }

    private fun multipart(r: Req): Map<String, Part> {
        val ct = r.headers["content-type"].orEmpty()
        val boundary = ct.substringAfter("boundary=", "").trim('"')
        if (boundary.isEmpty()) return emptyMap()
        val s = String(r.body, Charsets.ISO_8859_1)
        val out = HashMap<String, Part>()
        for (chunk in s.split("--$boundary")) {
            val sep = chunk.indexOf("\r\n\r\n"); if (sep < 0) continue
            val hdr = chunk.substring(0, sep)
            val name = Regex("name=\"([^\"]*)\"").find(hdr)?.groupValues?.get(1) ?: continue
            val data = chunk.substring(sep + 4).removeSuffix("\r\n")
            out[name] = Part(data.toByteArray(Charsets.ISO_8859_1))
        }
        return out
    }

    /** Odebrany plik aktualizacji: zapis + weryfikacja + instalacja. */
    fun receiveApk(pin: String, bytes: ByteArray): Pair<Boolean, String> {
        if (pl.iptv.tv.BuildConfig.SECURE) return false to "Ta wersja instaluje aktualizacje tylko z oficjalnych wydań"
        if (pin != Prefs.remotePin) return false to "Błędny kod PIN"
        if (bytes.size < 1000) return false to "Brak pliku aktualizacji"
        val f = File(app.cacheDir, "update.apk"); f.writeBytes(bytes)
        return pl.iptv.tv.update.Updater.handleIncoming(app, f)
    }

    /**
     * (7.14) Odebrany tekst / plik, który nie jest listą kanałów M3U, ale linkiem do playlisty muzycznej (YouTube, Spotify) albo listą
     * tytułów: przekazany do STube ([StubeImport.offer]) – okno „＋” pokazuje podgląd. Null – to zwykła lista M3U (obsługa bez zmian).
     */
    private fun musicPlaylistOffer(url: String, bytes: ByteArray): Pair<Boolean, String>? {
        // (7.39) adres kanału YouTube (nie jest playlistą muzyczną ani listą M3U) → STube proponuje zapis w „Dla Ciebie” → „Moje linki”;
        // playlista / składanka trafia jak dotąd do okna „＋” (podgląd, kolejka), a dodatkowo można ją tam zapisać w „Moje linki”
        if (bytes.isEmpty()) pl.iptv.tv.data.StubeLinks.classify(url)?.takeIf { it.kind == pl.iptv.tv.data.StubeLinks.KIND_CHANNEL }?.let {
            pl.iptv.tv.data.StubeLinks.offer(url)
            main.post { pl.iptv.tv.ui.I18n.makeToast(app, "🔗 Otrzymano link kanału YouTube – otwórz STube, aby zapisać go w „Moje linki”", Toast.LENGTH_LONG).show() }
            return true to "Link kanału przekazany do STube na urządzeniu $deviceName"
        }
        val text = if (bytes.isNotEmpty()) String(bytes, Charsets.UTF_8).takeIf { !it.trimStart().startsWith("#EXTM3U") && M3uParser.parse(it).channels.isEmpty() } ?: return null else url.trim()
        if (StubeImport.classify(text) == null && !(bytes.isNotEmpty() && StubeImport.looksLikeTrackList(text))) return null
        StubeImport.offer(text)
        main.post { pl.iptv.tv.ui.I18n.makeToast(app, "🎵 Otrzymano playlistę dla STube – otwórz STube i wybierz ＋", Toast.LENGTH_LONG).show() }
        return true to "Playlista przekazana do STube na urządzeniu $deviceName"
    }

    /** (7.15) Link z telefonu do odtworzenia (PIN jak przy listach); (przyjęto, komunikat). */
    fun receiveCast(pin: String, text: String): Pair<Boolean, String> {
        if (!Prefs.castReceiver) return false to "Odbiór linków do odtwarzania jest wyłączony na tym urządzeniu"
        if (pin != Prefs.remotePin) return false to "Błędny kod PIN"
        return CastReceiver.handle(app, text)
    }

    /** Serwer ma działać: odbiór list, sterowanie STube albo odbiór linków do odtwarzania. */
    val wanted: Boolean get() = Prefs.remoteOn || Prefs.stubeRemote || Prefs.castReceiver

    /** Zapisuje odebraną listę; zwraca (sukces, komunikat). */
    /**
     * (7.40) Lista / playlista wysłana ze strony urządzenia w sieci lokalnej: bez zgody (Ustawienia → Listy → „Odbieraj listy z innych
     * urządzeń”) strona nic nie przyjmuje – wyjątek: link do playlisty przy otwartym oknie „Dodaj playlistę” w STube (użytkownik sam
     * o niego poprosił). Przekaźnik internetowy (aplikacja Admin) ma własną zgodę i woła [receive] wprost.
     */
    fun receiveFromPage(pin: String, name: String, url: String, bytes: ByteArray, epg: String, expiry: String, activate: Boolean): Pair<Boolean, String> {
        if (pin != Prefs.remotePin) return false to "Błędny kod PIN"
        if (Prefs.remoteOn) return receive(pin, name, url, bytes, epg, expiry, activate)
        if (playlistWindowOpen) musicPlaylistOffer(url, bytes)?.let { return it }
        return false to NO_CONSENT
    }

    fun receive(pin: String, name: String, url: String, bytes: ByteArray, epg: String, expiry: String, activate: Boolean): Pair<Boolean, String> {
        if (pin != Prefs.remotePin) return false to "Błędny kod PIN"
        // (7.14) link do playlisty muzycznej (YouTube / Spotify) albo lista „Wykonawca – Tytuł” → STube (ten sam kanał i PIN co lista M3U)
        musicPlaylistOffer(url, bytes)?.let { return it }
        val exp = Playlists.parseDate(expiry.replace('-', '.').let { e ->
            // pole <input type=date> wysyła RRRR-MM-DD
            if (Regex("\\d{4}\\.\\d{2}\\.\\d{2}").matches(e)) e.split('.').reversed().joinToString(".") else e
        }) ?: return false to "Błędna data ważności (DD.MM.RRRR)"
        val source: String
        val count: Int
        if (bytes.isNotEmpty()) {
            count = M3uParser.parse(String(bytes, Charsets.UTF_8)).channels.size
            if (count == 0) return false to "Plik nie zawiera kanałów M3U"
            val dir = File(app.filesDir, "received").apply { mkdirs() }
            val f = File(dir, "lista_${System.currentTimeMillis()}.m3u"); f.writeBytes(bytes)
            source = f.path
        } else if (url.startsWith("http")) { source = url.trim(); count = -1 }
        else return false to "Podaj plik lub link do listy"
        // bez podanego EPG lista dostaje dotychczasowy adres programu TV (nie trzeba go wpisywać ponownie)
        val p = Playlists.add(name.ifBlank { "Lista z telefonu" }, source, epg.trim().ifBlank { Prefs.effectiveEpgUrl }, exp)
        main.post {
            pl.iptv.tv.ui.I18n.makeToast(app, "📥 Otrzymano listę: ${p.name}" + (if (count > 0) " ($count kanałów)" else ""), Toast.LENGTH_LONG).show()
            if (activate || Prefs.remoteAutoActivate) CoroutineScope(Dispatchers.Main).launch {
                runCatching { Repository.switchPlaylist(p.id) }; listener?.invoke()
            } else listener?.invoke()
        }
        return true to "Lista „${p.name}” zapisana na urządzeniu $deviceName" + (if (count > 0) " ($count kanałów)" else "")
    }

    private fun page(msg: String = "") = """<!doctype html><html lang="pl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>IptvTv – wyślij listę</title>
<style>body{font-family:sans-serif;background:#0f1218;color:#eee;max-width:560px;margin:auto;padding:16px}
input,button{width:100%;padding:12px;margin:6px 0 14px;border-radius:8px;border:1px solid #445;background:#171c25;color:#eee;font-size:16px;box-sizing:border-box}
button{background:#2f80ed;border:0;font-weight:bold}.m{padding:12px;border-radius:8px;background:#26324a}label{font-size:14px;color:#9aa3b2}</style></head>
<body><h2>📥 Wyślij listę na: ${deviceName.replace("<", "")}</h2>${if (!Prefs.remoteOn) "<p class=m>⚠ $NO_CONSENT</p>" else ""}${if (msg.isNotEmpty()) "<p class=m>$msg</p>" else ""}
<form method="post" action="/upload" enctype="multipart/form-data">
<label>Kod PIN (widoczny na telewizorze)</label><input name="pin" inputmode="numeric" maxlength="4" required>
<label>Nazwa listy</label><input name="name" placeholder="np. Moja lista">
<label>Plik .m3u</label><input type="file" name="file" accept=".m3u,.m3u8,audio/x-mpegurl,text/plain">
<label>…albo link do listy (M3U) – lub do playlisty YouTube / Spotify (trafi do STube)</label><input name="url" placeholder="http://…/lista.m3u  lub  https://open.spotify.com/playlist/…">
<label>Link do EPG (opcjonalnie)</label><input name="epg" placeholder="http://…/epg.xml.gz">
<label>Data ważności (opcjonalnie)</label><input type="date" name="expiry">
<label><input type="checkbox" name="activate" style="width:auto"> Od razu ustaw jako aktywną</label>
<button type="submit">Wyślij</button></form>
<h3>⬆ Aktualizacja aplikacji</h3><form method="post" action="/upload-apk" enctype="multipart/form-data">
<label>Kod PIN</label><input name="pin" inputmode="numeric" maxlength="4" required>
<label>Plik IptvTv.apk</label><input type="file" name="apk" accept=".apk" required>
<button type="submit">Zaktualizuj</button></form>
<h3 id="tmdb">🎬 Klucz TMDB (Stremio – Top 10, polskie opisy, wyszukiwanie po polsku)</h3>
<label>Kod PIN</label><input id="tp" inputmode="numeric" maxlength="4">
<label>Klucz API (v3) z themoviedb.org → Ustawienia → API${if (Prefs.tmdbApiKey.isNotBlank()) " – klucz jest już zapisany (wpisanie nowego go zastąpi)" else ""}</label><input id="tk" placeholder="Klucz API (32 znaki)" autocomplete="off">
<button type="button" onclick="fetch('/api/tmdb',{method:'POST',headers:{'x-pin':document.getElementById('tp').value},body:document.getElementById('tk').value}).then(r=>r.json()).then(j=>document.getElementById('tm').textContent=j.message).catch(()=>document.getElementById('tm').textContent='Brak połączenia')">Zapisz klucz TMDB</button>
<p id="tm" class="m" style="background:none"></p><p><small style="color:#9aa3b2">This product uses the TMDB API but is not endorsed or certified by TMDB.</small></p></body></html>"""
}

/** (7.21) Prosta strona do wpisania klucza TMDB z telefonu (kod QR na telewizorze). */
private fun tmdbPage(): String = """<!doctype html><html lang="pl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Klucz TMDB</title><style>body{font-family:sans-serif;background:#0F141F;color:#F8FAFC;margin:0;padding:24px}input,button{width:100%;box-sizing:border-box;font-size:18px;padding:12px;margin:8px 0;border-radius:12px;border:1px solid #334155;background:#121722;color:#F8FAFC}button{background:#3B82F6;border:0;font-weight:bold}small{color:#94A3B8}</style></head>
<body><h2>Klucz TMDB</h2><p><small>Klucz API (v3) z themoviedb.org → Ustawienia → API. Włącza Top 10, polskie opisy i części filmów.</small></p>
<input id="k" placeholder="Klucz API (32 znaki)" autocomplete="off"><input id="p" placeholder="PIN z telewizora" inputmode="numeric">
<button onclick="fetch('/api/tmdb',{method:'POST',headers:{'x-pin':document.getElementById('p').value},body:document.getElementById('k').value}).then(r=>r.json()).then(j=>document.getElementById('m').textContent=j.message)">Zapisz</button>
<p id="m"></p><p><small>This product uses the TMDB API but is not endorsed or certified by TMDB.</small></p></body></html>"""
