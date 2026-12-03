package pl.iptv.tv.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.Reader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * (Po 7.42) STube jako ekran dla aplikacji YouTube na telefonie – „Połącz za pomocą kodu z telewizora”.
 *
 * Urządzenie rejestruje ekran ([ensureScreen]: identyfikator + żeton), utrzymuje kanał poleceń ([run]: `bind` + długie
 * odpytywanie) i na żądanie podaje 12-cyfrowy kod ([pairingCode]). Po wpisaniu kodu w telefonie polecenia (`setPlaylist`,
 * `play`, `pause`, `seekTo`, `setVolume`, `next`, `previous`, `updatePlaylist`, `stopVideo`) trafiają do [host], a stan
 * odtwarzania wraca do telefonu ([report]). Parowanie jest trwałe (`access_type=permanent`) – telefon pamięta ekran, dopóki
 * łączenie jest włączone ([Prefs.ytLoungeOn]).
 */
object YtLounge {
    const val TAG = "YtLounge"
    const val APP = "diptv-stube"
    const val TITLE = "Połącz z aplikacją YouTube (kod z telewizora)"
    const val CODE_TTL_MS = 4 * 60_000L
    const val POLL_READ_S = 150L
    const val BACKOFF_MIN_MS = 1_500L
    const val BACKOFF_MAX_MS = 30_000L
    const val TOKEN_MARGIN_MS = 24 * 3600_000L

    const val ST_IDLE = -1; const val ST_PLAYING = 1; const val ST_PAUSED = 2; const val ST_LOADING = 3; const val ST_STOPPED = 4

    /** Adres usługi (testy podmieniają). */
    @Volatile var base = "https://www.youtube.com/api/lounge"

    enum class Phase { OFF, CONNECTING, READY, LINKED, ERROR }
    data class Status(val phase: Phase = Phase.OFF, val remotes: List<String> = emptyList(), val error: String = "")
    data class Snapshot(val videoId: String, val posSec: Double, val durSec: Double, val state: Int, val hasNext: Boolean = false, val hasPrevious: Boolean = false)

    /** Odtwarzacz po stronie urządzenia (wywołania na dowolnym wątku – implementacja sama przechodzi na główny). */
    interface Host {
        fun play(ids: List<String>, index: Int, startSec: Double)
        fun updateQueue(ids: List<String>)
        fun enqueue(id: String, next: Boolean) {}
        fun resume(); fun pause(); fun stop()
        fun seek(sec: Double)
        fun next(); fun previous()
        fun setVolume(percent: Int)
        fun volume(): Int
        fun snapshot(): Snapshot?
        fun remoteConnected(name: String) {}
    }

    @Volatile var host: Host? = null
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> get() = _status

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(POLL_READ_S, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS).build()
    }
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "YtLoungeSend").apply { isDaemon = true } }

    // ---------------- zapisany ekran ----------------

    class Screen(val id: String, val token: String, val expires: Long, val device: String)

    @Volatile private var screen: Screen? = null

    private fun loadScreen(): Screen? = screen ?: runCatching {
        val o = JSONObject(Prefs.ytLoungeState)
        Screen(o.getString("s"), o.getString("t"), o.optLong("e"), o.getString("d")).takeIf { it.id.isNotBlank() && it.token.isNotBlank() }
    }.getOrNull().also { screen = it }

    private fun saveScreen(s: Screen) {
        screen = s
        Prefs.ytLoungeState = JSONObject().put("s", s.id).put("t", s.token).put("e", s.expires).put("d", s.device).toString()
    }

    fun screenName(): String = "STube – " + (android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV")

    private fun text(req: Request): String = http.newCall(req).execute().use { r ->
        val b = r.body?.string().orEmpty()
        if (!r.isSuccessful) throw HttpError(r.code, b.take(200))
        b
    }

    class HttpError(val code: Int, detail: String) : Exception("HTTP $code $detail")

    private fun fetchToken(id: String): Pair<String, Long> {
        val body = text(Request.Builder().url("$base/pairing/get_lounge_token_batch").post(FormBody.Builder().add("screen_ids", id).build()).build())
        val s = JSONObject(body).getJSONArray("screens").getJSONObject(0)
        return s.getString("loungeToken") to s.optLong("expiration", System.currentTimeMillis() + 7 * 24 * 3600_000L)
    }

    /** Ekran z ważnym żetonem; [fresh] – żeton zawsze pobierany od nowa (odpowiedź 401 / „Expired”). */
    @Synchronized fun ensureScreen(fresh: Boolean = false, now: Long = System.currentTimeMillis()): Screen {
        val old = loadScreen()
        if (old != null && !fresh && old.expires - now > TOKEN_MARGIN_MS) return old
        val id = old?.id ?: text(Request.Builder().url("$base/pairing/generate_screen_id").build()).trim().also { if (it.isBlank() || it.length > 64) throw IllegalStateException("screen id") }
        val (token, exp) = fetchToken(id)
        return Screen(id, token, exp, old?.device ?: java.util.UUID.randomUUID().toString()).also { saveScreen(it) }
    }

    // ---------------- kod parowania ----------------

    @Volatile private var code: String = ""
    @Volatile private var codeAt = 0L

    /** 12-cyfrowy kod do wpisania w aplikacji YouTube (blokujące – poza głównym wątkiem); ważny kilka minut, potem nowy. */
    fun pairingCode(force: Boolean = false, now: Long = android.os.SystemClock.elapsedRealtime()): String {
        if (!force && code.isNotBlank() && now - codeAt < CODE_TTL_MS) return code
        fun ask(s: Screen) = text(Request.Builder().url("$base/pairing/get_pairing_code?ctx=pair").post(FormBody.Builder()
            .add("access_type", "permanent").add("app", APP).add("lounge_token", s.token).add("screen_id", s.id)
            .add("screen_name", screenName()).add("device_id", s.device).build()).build()).trim()
        val raw = try { ask(ensureScreen()) } catch (e: HttpError) { if (e.code == 401 || e.code == 403 || e.code == 400) ask(ensureScreen(fresh = true)) else throw e }
        val digits = raw.filter { it.isDigit() }
        if (digits.length < 8) throw IllegalStateException("kod")
        code = digits; codeAt = now
        return digits
    }

    /** Kod w grupach po 3 cyfry – tak pokazuje go pole w aplikacji YouTube. */
    fun formatCode(c: String): String = c.chunked(3).joinToString(" ")

    // ---------------- kanał poleceń ----------------

    private class Session(val sid: String, val gsession: String) { var aid = 0; var rid = 1000 + (Math.random() * 80_000).toInt(); var ofs = 0 }

    @Volatile private var session: Session? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var pollCall: okhttp3.Call? = null
    private val remotes = LinkedHashMap<String, String>()

    val enabled: Boolean get() = running

    /** Włącza kanał (jeden wątek na proces); bez efektu, gdy już działa. */
    @Synchronized fun start() {
        if (running) return
        running = true
        _status.value = Status(Phase.CONNECTING)
        thread = Thread({ run() }, "YtLounge").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() {
        running = false
        runCatching { pollCall?.cancel() }
        thread?.interrupt(); thread = null; session = null
        synchronized(remotes) { remotes.clear() }
        _status.value = Status(Phase.OFF)
    }

    /** Włączenie / wyłączenie z zapisem ([Prefs.ytLoungeOn]). Wyłączenie zapomina ekran – sparowane telefony tracą dostęp. */
    fun setEnabled(on: Boolean) {
        Prefs.ytLoungeOn = on
        if (on) start() else { stop(); screen = null; Prefs.ytLoungeState = ""; code = "" }
    }

    private fun query(s: Screen, ses: Session?): String {
        fun e(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val b = StringBuilder("device=LOUNGE_SCREEN&id=").append(e(s.device)).append("&name=").append(e(screenName())).append("&app=").append(APP)
            .append("&theme=cl&capabilities=que%2Cmus&mdxVersion=2&loungeIdToken=").append(e(s.token)).append("&VER=8&v=2&t=1&zx=").append(zx())
        if (ses != null) b.append("&SID=").append(e(ses.sid)).append("&gsessionid=").append(e(ses.gsession))
        return b.toString()
    }

    private fun zx(): String { val a = "abcdefghijklmnopqrstuvwxyz0123456789"; return String(CharArray(12) { a[(Math.random() * a.length).toInt()] }) }

    private fun run() {
        var backoff = BACKOFF_MIN_MS
        var freshToken = false
        while (running) {
            try {
                val s = ensureScreen(fresh = freshToken); freshToken = false
                val ses = bind(s)
                session = ses
                _status.value = statusNow()
                backoff = BACKOFF_MIN_MS
                while (running && session === ses) poll(s, ses)
            } catch (e: InterruptedException) { break }
            catch (e: Exception) {
                if (!running) break
                session = null
                if (e is HttpError && (e.code == 401 || e.code == 403)) freshToken = true
                android.util.Log.w(TAG, "kanał przerwany: ${e.javaClass.simpleName}: ${e.message}")
                _status.value = Status(Phase.CONNECTING, error = e.message.orEmpty())
                try { Thread.sleep(backoff) } catch (_: InterruptedException) { break }
                backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MS)
            }
        }
    }

    private fun bind(s: Screen): Session {
        val rid = 1000 + (Math.random() * 80_000).toInt()
        val body = text(Request.Builder().url("$base/bc/bind?" + query(s, null) + "&RID=$rid&CVER=1")
            .post(FormBody.Builder().add("count", "0").build()).build())
        var sid = ""; var gs = ""; val later = ArrayList<Pair<Int, JSONArray>>()
        for ((idx, m) in parseChunks(java.io.StringReader(body))) when (m.optString(0)) {
            "c" -> sid = m.optString(1)
            "S" -> gs = m.optString(1)
            else -> later += idx to m
        }
        if (sid.isBlank()) throw IllegalStateException("bind bez SID")
        val ses = Session(sid, gs).apply { this.rid = rid + 1 }
        session = ses
        for ((idx, m) in later) { ses.aid = idx; dispatch(m) }
        return ses
    }

    private fun poll(s: Screen, ses: Session) {
        val call = http.newCall(Request.Builder().url("$base/bc/bind?" + query(s, ses) + "&RID=rpc&AID=${ses.aid}&CI=0&TYPE=xmlhttp").build())
        pollCall = call
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw HttpError(r.code, r.body?.string().orEmpty().take(120))
                val reader = r.body!!.charStream()
                readChunks(reader) { idx, m -> ses.aid = idx; dispatch(m) }
            }
        } catch (e: java.net.SocketTimeoutException) { /* cisza dłuższa niż limit odczytu – to samo SID, kolejne odpytanie */ }
    }

    /** Odpowiedź kanału: powtarzane „<długość>\n<tablica JSON>”; elementy tablicy = [numer, [polecenie, argumenty…]]. */
    fun readChunks(r: Reader, on: (Int, JSONArray) -> Unit) {
        while (true) {
            val len = StringBuilder()
            while (true) {
                val c = r.read()
                if (c < 0) return
                if (c == '\n'.code) break
                if (c.toChar().isDigit()) len.append(c.toChar()) else if (len.isNotEmpty() || !c.toChar().isWhitespace()) return
            }
            val n = len.toString().toIntOrNull() ?: return
            if (n <= 0 || n > 4_000_000) return
            val buf = CharArray(n); var got = 0
            while (got < n) { val k = r.read(buf, got, n - got); if (k < 0) return; got += k }
            val arr = runCatching { JSONArray(String(buf)) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                val m = item.optJSONArray(1) ?: continue
                on(item.optInt(0), m)
            }
        }
    }

    fun parseChunks(r: Reader): List<Pair<Int, JSONArray>> = ArrayList<Pair<Int, JSONArray>>().also { l -> readChunks(r) { i, m -> l += i to m } }

    private fun statusNow(): Status {
        val names = synchronized(remotes) { remotes.values.toList() }
        return Status(if (names.isEmpty()) Phase.READY else Phase.LINKED, names)
    }

    /** Lista urządzeń z `loungeStatus` – nazwy podłączonych telefonów (REMOTE_CONTROL). */
    fun remotesOf(devicesJson: String): Map<String, String> = LinkedHashMap<String, String>().also { out ->
        runCatching {
            val a = JSONArray(devicesJson)
            for (i in 0 until a.length()) {
                val d = a.optJSONObject(i) ?: continue
                if (d.optString("type") == "REMOTE_CONTROL") out[d.optString("id")] = d.optString("name").ifBlank { d.optString("clientName").ifBlank { "telefon" } }
            }
        }
    }

    private fun dispatch(m: JSONArray) {
        val cmd = m.optString(0)
        val a = m.optJSONObject(1) ?: JSONObject()
        val h = host
        fun num(k: String) = a.optString(k).toDoubleOrNull() ?: 0.0
        when (cmd) {
            "noop", "" -> {}
            "loungeStatus" -> {
                val now = remotesOf(a.optString("devices"))
                synchronized(remotes) { remotes.clear(); remotes.putAll(now) }
                _status.value = statusNow()
            }
            "remoteConnected" -> {
                val name = a.optString("name").ifBlank { "telefon" }
                val fresh = synchronized(remotes) { remotes.put(a.optString("id"), name) == null }
                _status.value = statusNow()
                if (fresh) h?.remoteConnected(name)
                report(full = true)
            }
            "remoteDisconnected" -> { synchronized(remotes) { remotes.remove(a.optString("id")) }; _status.value = statusNow() }
            "getNowPlaying" -> report(full = true)
            "setPlaylist", "setVideo" -> {
                val ids = a.optString("videoIds").split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOfNotNull(a.optString("videoId").takeIf { it.isNotBlank() }) }
                if (ids.isNotEmpty()) {
                    val want = a.optString("videoId")
                    val index = (a.optString("currentIndex").toIntOrNull() ?: ids.indexOf(want)).coerceIn(0, ids.size - 1).let { i -> if (want.isNotBlank() && ids.getOrNull(i) != want && want in ids) ids.indexOf(want) else i }
                    listId = a.optString("listId")
                    pendingId = ids[index]
                    h?.play(ids, index, num("currentTime"))
                    send("nowPlaying", mapOf("videoId" to ids[index], "currentTime" to num("currentTime").toString(), "state" to ST_LOADING.toString(), "listId" to listId, "currentIndex" to index.toString()))
                    send("onStateChange", mapOf("currentTime" to num("currentTime").toString(), "state" to ST_LOADING.toString(), "duration" to "0"))
                }
            }
            "addVideo", "insertVideo" -> {     // starsze / nieoficjalne aplikacje: pojedynczy film do kolejki
                val id = a.optString("videoId"); if (id.isNotBlank()) h?.enqueue(id, cmd == "insertVideo"); report(full = true)
            }
            "updatePlaylist" -> {
                val ids = a.optString("videoIds").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (a.has("listId")) listId = a.optString("listId")
                h?.updateQueue(ids)
                report(full = true)
            }
            "play" -> { h?.resume(); reportSoon() }
            "pause" -> { h?.pause(); reportSoon() }
            "stopVideo" -> { h?.stop(); pendingId = ""; reportSoon() }
            "seekTo" -> { h?.seek(num("newTime")); reportSoon() }
            "next" -> { h?.next(); reportSoon() }
            "previous" -> { h?.previous(); reportSoon() }
            "setVolume" -> { h?.setVolume(num("volume").toInt().coerceIn(0, 100)); send("onVolumeChanged", mapOf("volume" to (h?.volume() ?: 0).toString(), "muted" to "false")) }
            "getVolume" -> send("onVolumeChanged", mapOf("volume" to (h?.volume() ?: 100).toString(), "muted" to "false"))
            "setAutoplayMode", "getSubtitlesTrack", "onUserActivity", "dpadCommand", "sendDebugCommand", "getDiscoveryDeviceId", "getPartyGamesMode" -> {}
            else -> android.util.Log.d(TAG, "pominięte polecenie: $cmd")
        }
    }

    const val HEARTBEAT_MS = 5_000L
    @Volatile private var lastBeat = 0L
    @Volatile var heartbeats = 0; private set
    @Volatile private var listId = ""
    /** Film zlecony z telefonu, zanim odtwarzacz go wczytał (stan „wczytywanie” zamiast „nic nie gra”). */
    @Volatile private var pendingId = ""
    @Volatile private var lastSent: Snapshot? = null

    private fun reportSoon() { sender.execute { runCatching { Thread.sleep(350) }; report(full = false) } }

    /**
     * Stan odtwarzania do telefonu. [full] – także `nowPlaying` (film, pozycja, kolejka); inaczej samo `onStateChange`.
     * Wołane też z zegara urządzenia ([tick]) – wysyła tylko zmiany.
     */
    fun report(full: Boolean) {
        if (session == null) return
        val s = host?.snapshot()
        if (s == null || s.videoId.isBlank()) {
            if (pendingId.isNotBlank()) return
            if (full || lastSent != null) send("nowPlaying", emptyMap())
            lastSent = null; return
        }
        if (s.videoId == pendingId && s.state != ST_LOADING) pendingId = ""
        val common = mapOf("currentTime" to fmt(s.posSec), "duration" to fmt(s.durSec), "state" to s.state.toString(),
            "loadedTime" to fmt(s.posSec), "seekableStartTime" to "0", "seekableEndTime" to fmt(s.durSec))
        val prev = lastSent
        if (full || prev == null || prev.videoId != s.videoId) {
            send("nowPlaying", common + mapOf("videoId" to s.videoId, "listId" to listId, "currentIndex" to "0"))
            send("onHasPreviousNextChanged", mapOf("hasPrevious" to s.hasPrevious.toString(), "hasNext" to s.hasNext.toString()))
        }
        send("onStateChange", common)
        lastSent = s
    }

    /** Zegar urządzenia (co ~1 s przy podłączonym telefonie): zmiana filmu, stanu albo skok pozycji → raport. */
    fun tick() {
        if (session == null || _status.value.phase != Phase.LINKED) return
        val s = host?.snapshot(); val p = lastSent
        val changed = when {
            s == null || s.videoId.isBlank() -> p != null
            p == null -> true
            else -> p.videoId != s.videoId || p.state != s.state || Math.abs(s.durSec - p.durSec) > 1.0 ||
                Math.abs((s.posSec - p.posSec) - (if (s.state == ST_PLAYING) 1.0 else 0.0)) > 2.5
        }
        // (Po 7.43) pozycja co [HEARTBEAT_MS] także bez zmian: telefon liczy czas własnym zegarem i potrafi go wstrzymać
        // (np. na czas reklamy, którą pokazuje tylko u siebie) – bez okresowego raportu jego pasek / tekst rozjeżdżał się z ekranem
        val now = android.os.SystemClock.elapsedRealtime()
        val beat = !changed && s != null && s.state == ST_PLAYING && now - lastBeat >= HEARTBEAT_MS
        if (changed || beat) { lastBeat = now; if (beat) heartbeats++; sender.execute { report(full = false) } } else if (s != null) lastSent = s
    }

    private fun fmt(v: Double) = String.format(java.util.Locale.US, "%.3f", v.coerceAtLeast(0.0))

    /** Wiadomość do telefonu (kolejka jednego wątku – kolejność i numeracja `ofs` / `RID` zachowane). */
    fun send(cmd: String, args: Map<String, String>) {
        sender.execute {
            val ses = session ?: return@execute
            val s = screen ?: return@execute
            runCatching {
                val f = FormBody.Builder().add("count", "1").add("ofs", (ses.ofs++).toString()).add("req0__sc", cmd)
                for ((k, v) in args) f.add("req0_$k", v)
                text(Request.Builder().url("$base/bc/bind?" + query(s, ses) + "&RID=${ses.rid++}&AID=${ses.aid}").post(f.build()).build())
            }.onFailure { android.util.Log.w(TAG, "wysyłka $cmd: ${it.message}") }
        }
    }

    fun resetForTest() { stop(); screen = null; code = ""; codeAt = 0; lastSent = null; pendingId = ""; listId = ""; host = null; base = "https://www.youtube.com/api/lounge" }
}
