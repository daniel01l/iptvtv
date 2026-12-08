package pl.iptv.tv.gallerycast

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.remote.RemoteServer
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/** Stan sesji galerii – wspólny dla telewizora i telefonów (WebSocket). [rotations] – ręczny obrót zdjęć (stopnie, poza EXIF). */
data class CastState(
    val active: Boolean = false,
    val items: List<CastItem> = emptyList(),
    val index: Int = 0,
    val slideshow: Boolean = false,
    val interval: Int = 5,
    val transition: Int = 0,
    val rotations: Map<String, Int> = emptyMap(),
) {
    val current: CastItem? get() = items.getOrNull(index)
    fun rotationOf(id: String) = rotations[id] ?: 0
}

/** Stan odtwarzania filmu na telewizorze (raport co sekundę). */
data class CastVideo(val id: String = "", val playing: Boolean = false, val pos: Long = 0, val dur: Long = 0)

/** Plik w drodze z telefonu ([total] – rozmiar żądania, −1 nieznany). */
data class CastIncoming(val key: Long, val name: String, val done: Long, val total: Long)

/** (etap 3) Liczniki sesji dla ekranu telewizora: połączone telefony, odebrane pliki, pliki w drodze. */
data class CastStats(val phones: Int = 0, val received: Int = 0, val incoming: List<CastIncoming> = emptyList()) {
    val receiving: Boolean get() = incoming.isNotEmpty()
}

/** Polecenia dla odtwarzacza filmu na telewizorze (z telefonu). */
sealed class VideoCmd {
    object Play : VideoCmd(); object Pause : VideoCmd(); object Toggle : VideoCmd()
    class Seek(val pos: Long) : VideoCmd(); class SeekBy(val delta: Long) : VideoCmd()
}

/**
 * (po 7.46) Galeria z telefonu – etap 1: sesja i serwer.
 * - Korzysta z istniejącego serwera stron ([RemoteServer], port 8765) – osobny serwer nie jest uruchamiany; trasy galerii:
 *   `GET /cast` (strona telefonu), `POST /api/gallery/upload` (multipart, strumieniowo), `GET /api/gallery/thumb?id=&p=`
 *   (miniatura), `GET /ws/cast` (WebSocket). Wszystko wymaga kodu PIN ([Prefs.remotePin]); odbiór tylko podczas sesji ([active] –
 *   ekran galerii otwarty na telewizorze).
 * - WebSocket bez bibliotek (RFC 6455 – ramki tekstowe, ping / pong, zamknięcie), wątek z puli serwera na połączenie, najwyżej
 *   [MAX_CLIENTS]; bez połączeń nic nie działa w tle (zero obciążenia).
 * - Protokół (JSON): klient → `auth{pin}`, `go{index}`, `next`, `prev`, `slideshow{on, interval}`, `transition{value}`, `rotate{id?}`,
 *   `play`, `pause`, `toggle`, `seek{pos}`, `seekBy{d}`; serwer → `state` (lista, indeks, pokaz, obroty), `video` (stan filmu), `ended`.
 */
object GalleryCastServer {
    private const val TAG = "GalleryCast"
    const val PAGE = "/cast"
    const val UPLOAD = "/api/gallery/upload"
    const val THUMB = "/api/gallery/thumb"
    const val WS = "/ws/cast"
    const val MAX_CLIENTS = 6
    const val PING_MS = 25_000
    const val PROGRESS_MS = 250L
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    val INTERVALS = listOf(3, 5, 10)
    val TRANSITIONS = listOf("Przenikanie", "Ken Burns", "Przesunięcie")
    const val NOT_ACTIVE = "Otwórz „Galeria z telefonu” na telewizorze"

    private lateinit var app: Context
    private val _state = MutableStateFlow(CastState())
    val state: StateFlow<CastState> get() = _state
    private val _video = MutableStateFlow(CastVideo())
    val video: StateFlow<CastVideo> get() = _video
    private val _commands = MutableSharedFlow<VideoCmd>(extraBufferCapacity = 16)
    val commands: SharedFlow<VideoCmd> get() = _commands
    private val clients = CopyOnWriteArrayList<Client>()
    private val _stats = MutableStateFlow(CastStats())
    /** (etap 3) Liczniki na ekran telewizora (telefony, odebrane, w drodze). */
    val stats: StateFlow<CastStats> get() = _stats
    private val uploadKeys = java.util.concurrent.atomic.AtomicLong()
    private fun phonesChanged() { _stats.update { it.copy(phones = clients.count { c -> c.authed && !c.closed }) } }
    val clientCount: Int get() = clients.count { it.authed }
    /** Przyjęte pliki (testy). */
    @Volatile var uploads = 0; private set

    val active: Boolean get() = _state.value.active

    private fun prefs(c: Context) = c.getSharedPreferences("gallery_cast", Context.MODE_PRIVATE)

    /** Początek sesji (ekran galerii na telewizorze): serwer stron uruchomiony, pliki poprzednich sesji usunięte. */
    @Synchronized fun begin(c: Context): Boolean {
        app = c.applicationContext
        CastMediaStore.cleanStale(app)
        if (!_state.value.active) {
            val p = prefs(app)
            _state.value = CastState(active = true, interval = p.getInt("interval", 5).takeIf { it in INTERVALS } ?: 5,
                transition = p.getInt("transition", 0).coerceIn(0, TRANSITIONS.size - 1))
            _video.value = CastVideo()
            _stats.value = CastStats()
        }
        return RemoteServer.start(app)
    }

    /** Koniec sesji: telefony dostają `ended`, pliki sesji usunięte. */
    @Synchronized fun end() {
        if (!::app.isInitialized) return
        val wasActive = _state.value.active
        _state.value = CastState()
        _video.value = CastVideo()
        for (cl in clients) { runCatching { cl.send(JSONObject().put("t", "ended").toString()) }; cl.close() }
        clients.clear()
        _stats.value = CastStats()
        if (wasActive) CastMediaStore.clear(app)
    }

    fun pinOk(pin: String?) = Prefs.remotePin.isNotEmpty() && pin == Prefs.remotePin

    // ---------------- zmiany stanu (telewizor i telefon) ----------------

    private fun change(f: (CastState) -> CastState) {
        val before = _state.value
        _state.update { if (it.active) f(it) else it }
        if (_state.value != before) broadcastState()
    }

    /** Nowy element: wstawiany wg daty wykonania (kolejność z wyjazdu); bieżący element zostaje bieżącym. */
    fun add(item: CastItem) = change { s ->
        var pos = s.items.indexOfFirst { it.taken > item.taken }
        if (pos < 0) pos = s.items.size
        val list = s.items.toMutableList().apply { add(pos, item) }
        s.copy(items = list, index = if (s.items.isNotEmpty() && pos <= s.index) s.index + 1 else s.index)
    }

    fun go(i: Int) = change { s -> if (s.items.isEmpty()) s else s.copy(index = i.coerceIn(0, s.items.size - 1)) }
    fun step(d: Int) = change { s -> if (s.items.isEmpty()) s else s.copy(index = Math.floorMod(s.index + d, s.items.size)) }
    fun setSlideshow(on: Boolean, interval: Int? = null) = change { s ->
        val iv = interval?.takeIf { it in INTERVALS } ?: s.interval
        if (::app.isInitialized) prefs(app).edit().putInt("interval", iv).apply()
        s.copy(slideshow = on && s.items.isNotEmpty(), interval = iv)
    }
    fun setTransition(t: Int) = change { s ->
        val v = t.coerceIn(0, TRANSITIONS.size - 1)
        if (::app.isInitialized) prefs(app).edit().putInt("transition", v).apply()
        s.copy(transition = v)
    }
    /** Obrót zdjęcia o 90° w prawo (filmy obraca sam odtwarzacz wg metadanych). */
    fun rotate(id: String? = null) = change { s ->
        val it = (id?.let { k -> s.items.firstOrNull { it.id == k } } ?: s.current)?.takeIf { !it.video } ?: return@change s
        s.copy(rotations = s.rotations + (it.id to (s.rotationOf(it.id) + 90) % 360))
    }

    fun command(c: VideoCmd) { _commands.tryEmit(c) }

    /** Raport odtwarzacza filmu (telewizor) – do telefonów wysyłany tylko przy zmianie. */
    fun reportVideo(v: CastVideo) {
        if (_video.value == v) return
        _video.value = v
        synchronized(sendLock) { broadcast(videoJson(_video.value).toString()) }
    }

    // ---------------- JSON ----------------

    fun stateJson(s: CastState = _state.value): JSONObject = JSONObject().put("t", "state").put("active", s.active).put("index", s.index)
        .put("slideshow", s.slideshow).put("interval", s.interval).put("transition", s.transition)
        .put("intervals", JSONArray(INTERVALS)).put("transitions", JSONArray(TRANSITIONS))
        .put("items", JSONArray().apply { s.items.forEach { put(JSONObject().put("id", it.id).put("name", it.name)
            .put("video", it.video).put("size", it.size).put("rot", s.rotationOf(it.id)).put("thumb", it.thumb != null)) } })

    fun videoJson(v: CastVideo): JSONObject = JSONObject().put("t", "video").put("id", v.id).put("playing", v.playing).put("pos", v.pos).put("dur", v.dur)

    /** Polecenie z telefonu (JSON). Zwraca false – nieznane. */
    fun handleMessage(j: JSONObject): Boolean {
        when (j.optString("t")) {
            "go" -> go(j.optInt("index"))
            "next" -> step(1)
            "prev" -> step(-1)
            "slideshow" -> setSlideshow(j.optBoolean("on"), if (j.has("interval")) j.optInt("interval") else null)
            "transition" -> setTransition(j.optInt("value"))
            "rotate" -> rotate(j.optString("id").ifBlank { null })
            "play" -> command(VideoCmd.Play)
            "pause" -> command(VideoCmd.Pause)
            "toggle" -> command(VideoCmd.Toggle)
            "seek" -> command(VideoCmd.Seek(j.optLong("pos")))
            "seekBy" -> command(VideoCmd.SeekBy(j.optLong("d")))
            else -> return false
        }
        return true
    }

    private val sendLock = Any()
    /**
     * Stan liczony i wysyłany pod jednym zamkiem: przy równoczesnych zmianach (kilka telefonów wysyła naraz) ostatnia wysłana
     * wiadomość zawsze niesie bieżący stan (wcześniej starszy stan mógł dojść po nowszym).
     */
    private fun broadcastState() { synchronized(sendLock) { broadcast(stateJson().toString()) } }
    private fun broadcast(text: String) {
        var lost = false
        for (c in clients) if (c.authed && !c.send(text)) { c.close(); clients.remove(c); lost = true }
        if (lost) phonesChanged()
    }

    /** (etap 3) Pliki sesji (oryginalne nazwy) – zapis całej sesji na USB / w pamięci. */
    fun sessionFiles(): List<java.io.File> = _state.value.items.map { it.file }.filter { it.exists() }

    // ---------------- HTTP ----------------

    fun isGalleryPath(path: String) = path == PAGE || path.startsWith("$PAGE?") || path.startsWith("$PAGE/") || path.startsWith(WS) || path.startsWith("/api/gallery/")

    /**
     * Obsługa żądania z [RemoteServer] (wątek puli). true – obsłużone (odpowiedź wysłana, gniazdo do zamknięcia przez serwer).
     * [stream] – treść nieprzeczytana (wysyłanie pliku, WebSocket).
     */
    fun handle(sock: Socket, method: String, path: String, headers: Map<String, String>, stream: InputStream?, length: Long): Boolean {
        if (!isGalleryPath(path)) return false
        if (!::app.isInitialized) app = RemoteServer.appContext
        val out = sock.getOutputStream()
        when {
            method == "GET" && path.startsWith(WS) -> webSocket(sock, headers, stream ?: sock.getInputStream())
            method == "GET" && (path == PAGE || path.startsWith("$PAGE?") || path.startsWith("$PAGE/")) -> respond(out, 200, "text/html", GalleryCastPage.html(RemoteServer.deviceName))
            method == "GET" && path.startsWith(THUMB) -> thumb(out, path)
            method == "POST" && path.startsWith(UPLOAD) -> upload(out, headers, stream, length)
            else -> respond(out, 404, "application/json", err("Nie znaleziono"))
        }
        return true
    }

    private fun err(m: String) = JSONObject().put("ok", false).put("message", m).toString()

    private fun query(path: String): Map<String, String> = path.substringAfter('?', "").split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to runCatching { java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("") }

    private fun upload(out: OutputStream, h: Map<String, String>, stream: InputStream?, length: Long) {
        if (!pinOk(h["x-pin"])) return respond(out, 403, "application/json", err("Błędny kod PIN"))
        if (!active) return respond(out, 409, "application/json", err(NOT_ACTIVE))
        val type = h["content-type"].orEmpty()
        if (!type.startsWith("multipart/form-data") || stream == null) return respond(out, 400, "application/json", err("Oczekiwano multipart/form-data"))
        val key = uploadKeys.incrementAndGet()
        var lastAt = 0L
        try {
            // (etap 3) postęp na telewizor: pierwszy plik w drodze przełącza ekran oczekiwania w tryb galerii
            val item = CastMediaStore.receive(app, type, stream, length) { name, done ->
                val now = android.os.SystemClock.uptimeMillis()
                if (done == 0L || now - lastAt >= PROGRESS_MS) { lastAt = now
                    _stats.update { s -> s.copy(incoming = s.incoming.filter { it.key != key } + CastIncoming(key, name, done, length)) } }
            }
            if (!active) { item.file.parentFile?.deleteRecursively(); item.thumb?.delete(); return respond(out, 409, "application/json", err(NOT_ACTIVE)) }
            uploads++
            _stats.update { s -> s.copy(received = s.received + 1, incoming = s.incoming.filter { it.key != key }) }
            add(item)
            respond(out, 200, "application/json", JSONObject().put("ok", true).put("id", item.id).put("message", "Wysłano: ${item.name}").toString())
        } catch (e: Throwable) {
            _stats.update { s -> s.copy(incoming = s.incoming.filter { it.key != key }) }
            Log.w(TAG, "odbiór: $e")
            respond(out, 400, "application/json", err(e.message ?: "Błąd zapisu"))
        }
    }

    private fun thumb(out: OutputStream, path: String) {
        val q = query(path)
        if (!pinOk(q["p"])) return respond(out, 403, "text/plain", "PIN")
        val f = _state.value.items.firstOrNull { it.id == q["id"] }?.thumb?.takeIf { it.exists() } ?: return respond(out, 404, "text/plain", "Brak")
        out.write("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.length()}\r\nCache-Control: private, max-age=3600\r\nConnection: close\r\n\r\n".toByteArray())
        f.inputStream().use { it.copyTo(out, CastMediaStore.BUFFER) }
        out.flush()
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        val status = when (code) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "Bad Request" }
        out.write("HTTP/1.1 $code $status\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    // ---------------- WebSocket ----------------

    fun acceptKey(key: String): String =
        Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + WS_GUID).toByteArray(Charsets.ISO_8859_1)), Base64.NO_WRAP)

    private class Client(val sock: Socket) {
        private val out = sock.getOutputStream()
        @Volatile var authed = false
        @Volatile var closed = false
        fun send(text: String): Boolean = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        @Synchronized fun sendFrame(op: Int, p: ByteArray): Boolean {
            if (closed) return false
            return runCatching {
                val h = java.io.ByteArrayOutputStream()
                h.write(0x80 or op)
                when {
                    p.size < 126 -> h.write(p.size)
                    p.size < 65536 -> { h.write(126); h.write(p.size shr 8); h.write(p.size and 0xFF) }
                    else -> { h.write(127); for (i in 7 downTo 0) h.write(((p.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
                }
                out.write(h.toByteArray()); out.write(p); out.flush()
            }.isSuccess
        }
        fun close() { if (closed) return; runCatching { sendFrame(0x8, ByteArray(0)) }; closed = true; runCatching { sock.close() } }
    }

    private fun webSocket(sock: Socket, h: Map<String, String>, input: InputStream) {
        val key = h["sec-websocket-key"]
        val out = sock.getOutputStream()
        if (key == null || h["upgrade"]?.lowercase() != "websocket") return respond(out, 400, "text/plain", "Oczekiwano WebSocket")
        if (clients.size >= MAX_CLIENTS) return respond(out, 409, "text/plain", "Za dużo połączeń")
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n").toByteArray())
        out.flush()
        val c = Client(sock)
        clients += c
        sock.soTimeout = PING_MS
        var idle = 0
        val msg = java.io.ByteArrayOutputStream()
        try {
            while (!c.closed) {
                val b0 = try { input.read() } catch (e: SocketTimeoutException) {
                    if (++idle > 2) break
                    c.sendFrame(0x9, ByteArray(0)); continue
                }
                if (b0 < 0) break
                idle = 0
                val op = b0 and 0x0F; val fin = b0 and 0x80 != 0
                val b1 = readN(input, 1)[0].toInt() and 0xFF
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = readN(input, 2).fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xFF) }
                else if (len == 127L) len = readN(input, 8).fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xFF) }
                if (len > 65536) break
                val mask = if (b1 and 0x80 != 0) readN(input, 4) else null
                val p = readN(input, len.toInt())
                if (mask != null) for (i in p.indices) p[i] = (p[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (op) {
                    0x8 -> break
                    0x9 -> c.sendFrame(0xA, p)
                    0xA -> {}
                    0x0, 0x1 -> {
                        msg.write(p)
                        if (msg.size() > 65536) break
                        if (fin) { onText(c, msg.toString("UTF-8")); msg.reset() }
                    }
                }
            }
        } catch (e: Throwable) { Log.d(TAG, "WebSocket: $e") }
        finally { clients.remove(c); c.close(); phonesChanged() }
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) throw java.io.EOFException(); off += r }
        return b
    }

    private fun onText(c: Client, text: String) {
        val j = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (j.optString("t") == "auth") {
            if (!pinOk(j.optString("pin"))) { c.send(JSONObject().put("t", "error").put("message", "Błędny kod PIN").toString()); c.close(); return }
            c.authed = true
            phonesChanged()
            c.send(stateJson().toString()); c.send(videoJson(_video.value).toString())
            if (!active) c.send(JSONObject().put("t", "ended").put("message", NOT_ACTIVE).toString())
            return
        }
        if (!c.authed) return
        handleMessage(j)
    }

    /** Testy. */
    internal fun resetForTest() { end(); clients.clear(); uploads = 0; _state.value = CastState(); _stats.value = CastStats() }
}
