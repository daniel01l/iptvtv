package pl.iptv.admin

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import pl.iptv.shared.RelayCrypto
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Urządzenie IptvTv widziane przez administratora (ostatni raport). */
data class Device(val j: JSONObject) {
    val id: String get() = j.optString("id")
    val name: String get() = j.optString("alias").ifBlank { j.optString("name") }
    val code: String get() = j.optString("code")
    val pin: String get() = j.optString("pin")
    val ts: Long get() = j.optLong("ts")
    val days: Int get() = j.optInt("days", -999)
    /** Token – tylko notatka administratora (nie jest wysyłany do urządzenia). */
    val token: String get() = j.optString("token")
    /** Kod aktywacji (XXXX-XXXX) – pusty w starszych wersjach aplikacji. */
    val act: String get() = j.optString("act")
    /** Dodane do „Moich urządzeń”, ale bez pierwszego raportu (urządzenie odbierze zmianę w ciągu kilku minut). */
    val pending: Boolean get() = j.optBoolean("pending")
    /** Kod pokazywany przy nazwie: kod aktywacji, a gdy go brak – kod przekaźnika. */
    val displayCode: String get() = act.ifBlank { code }
    /** Listy na urządzeniu (z ostatniego raportu). */
    /** (2.5) Wersja zdalnego sterowania urządzenia (0 – D-iptv Player starszy niż 7.46, tylko dotychczasowe polecenia). */
    val rc: Int get() = j.optInt("rc", 0)
    /** Dni do końca ważności listy (bez daty – na końcu przy sortowaniu). */
    val daysOrMax: Int get() = days.takeIf { it != -999 } ?: Int.MAX_VALUE
    val playlists: List<RemoteList> get() = j.optJSONArray("playlists")?.let { a ->
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { RemoteList(it.optString("id"), it.optString("name"), it.optBoolean("active"), it.optString("expiry")) }
    }.orEmpty()
}

/** Lista kanałów zapisana na urządzeniu. */
data class RemoteList(val id: String, val name: String, val active: Boolean, val expiry: String)

/** Lista zapisana w panelu administratora (do wysyłania na urządzenia). */
data class SavedList(val name: String, val url: String, val epg: String = "", val expiry: String = "")

/** Opis urządzenia w formacie „[Etykieta]: [Kod urządzenia]”. */
fun deviceLabel(label: String, code: String): String = "${label.trim().ifBlank { "Urządzenie" }}: ${code.ifBlank { "—" }}"

/** Skrzynka administratora i wysyłanie poleceń przez przekaźnik ntfy (szyfrowanie wspólne z IptvTv). */
object Admin {
    private lateinit var sp: SharedPreferences
    val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS).build()

    fun init(c: Context) { if (!::sp.isInitialized) sp = c.getSharedPreferences("admin", Context.MODE_PRIVATE) }

    var code: String
        get() = sp.getString("code", "").orEmpty().ifBlank { RelayCrypto.newCode().also { code = it } }
        set(v) { sp.edit().putString("code", v).putString("since", "").apply() }
    var server: String
        get() = sp.getString("server", "").orEmpty().trim().trimEnd('/').ifBlank { RelayCrypto.DEFAULT_SERVER }
        // (2.5) pozycja w skrzynce dotyczy jednego serwera – po zmianie odczyt od nowa
        set(v) { if (v.trim().trimEnd('/') != sp.getString("server", "").orEmpty().trim().trimEnd('/')) sp.edit().putString("server", v).putString("since", "").apply() }
    private var since: String
        get() = sp.getString("since", "").orEmpty()
        set(v) = sp.edit().putString("since", v).apply()

    fun devices(): List<Device> = runCatching {
        val o = JSONObject(sp.getString("devices", "{}")!!)
        sortDevices(o.keys().asSequence().map { Device(o.getJSONObject(it)) }.toList(), sortMode)
    }.getOrDefault(emptyList())

    fun device(id: String): Device? = devices().firstOrNull { it.id == id }

    // ---------------- (2.5) sortowanie „Moich urządzeń” ----------------
    const val SORT_NAME = 0; const val SORT_REPORT = 1; const val SORT_EXPIRY = 2; const val SORT_CODE = 3; const val SORT_VERSION = 4
    val SORT_LABELS = listOf("Nazwa (A–Z)", "Ostatni raport (najnowsze)", "Ważność listy (najkrótsza najpierw)", "Kod urządzenia", "Wersja aplikacji (najstarsze najpierw)")
    var sortMode: Int get() = sp.getInt("sort", SORT_NAME).coerceIn(0, SORT_LABELS.size - 1); set(v) = sp.edit().putInt("sort", v).apply()

    /** Oczekujące (bez pierwszego raportu) zawsze na końcu; remis – nazwa. */
    fun sortDevices(l: List<Device>, mode: Int): List<Device> {
        val byName = compareBy<Device> { it.name.lowercase() }
        val c: Comparator<Device> = when (mode) {
            SORT_REPORT -> compareByDescending<Device> { it.ts }.then(byName)
            SORT_EXPIRY -> compareBy<Device> { it.daysOrMax }.then(byName)
            SORT_CODE -> compareBy<Device> { it.displayCode }.then(byName)
            SORT_VERSION -> compareBy<Device, List<Int>>(VERSION_ORDER) { versionParts(it.j.optString("ver")) }.then(byName)
            else -> byName
        }
        return l.sortedWith(compareBy<Device> { it.pending }.then(c))
    }
    fun versionParts(v: String): List<Int> = v.split('.', ' ', '-').mapNotNull { it.toIntOrNull() }
    private val VERSION_ORDER = Comparator<List<Int>> { a, b ->
        for (i in 0 until maxOf(a.size, b.size)) { val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }; if (d != 0) return@Comparator d }; 0 }

    private fun saveDevice(j: JSONObject) {
        val o = JSONObject(sp.getString("devices", "{}")!!)
        // pierwszy raport urządzenia dodanego do „Moich urządzeń” zastępuje wpis oczekujący (nazwa z panelu zostaje)
        j.optString("act").takeIf { it.isNotBlank() && !j.optBoolean("pending") }?.let { act ->
            o.optJSONObject(pendingId(act))?.let { p ->
                if (j.optString("alias").isBlank()) p.optString("alias").takeIf { it.isNotBlank() }?.let { j.put("alias", it) }
                o.remove(pendingId(act))
            }
        }
        val old = o.optJSONObject(j.optString("id"))
        if (old != null && old.optLong("ts") > j.optLong("ts")) return
        old?.optString("alias")?.takeIf { it.isNotBlank() }?.let { j.put("alias", it) }
        old?.optString("token")?.takeIf { it.isNotBlank() && j.optString("token").isBlank() }?.let { j.put("token", it) }
        o.put(j.optString("id"), j); sp.edit().putString("devices", o.toString()).apply()
    }

    /** Testy: zapis raportu urządzenia bez przekaźnika. */
    internal fun saveDeviceForTest(j: JSONObject) = saveDevice(j)

    fun setAlias(d: Device, alias: String) { d.j.put("alias", alias); saveDevice(d.j) }
    fun setToken(d: Device, token: String) {
        val o = JSONObject(sp.getString("devices", "{}")!!)
        o.optJSONObject(d.id)?.let { it.put("token", token); sp.edit().putString("devices", o.toString()).apply() }
    }

    fun remove(d: Device) {
        val o = JSONObject(sp.getString("devices", "{}")!!); o.remove(d.id); sp.edit().putString("devices", o.toString()).apply()
    }

    // ---------------- „Moje urządzenia”: wpis od razu po dodaniu ----------------
    private fun pendingId(act: String) = "act:$act"

    /** Urządzenie dodane do „Moich urządzeń” pojawia się na liście od razu (do czasu pierwszego raportu – jako oczekujące). */
    fun addPending(act: String, label: String) {
        val o = JSONObject(sp.getString("devices", "{}")!!)
        if (o.keys().asSequence().any { o.optJSONObject(it)?.optString("act") == act && !o.optJSONObject(it)!!.optBoolean("pending") }) return
        o.put(pendingId(act), JSONObject().put("id", pendingId(act)).put("act", act).put("pending", true)
            .put("name", label.ifBlank { "Urządzenie" }).put("ts", System.currentTimeMillis()))
        sp.edit().putString("devices", o.toString()).apply()
    }

    /** Usunięcie z „Moich urządzeń” – znika też wpis oczekujący. */
    fun removePending(act: String) {
        val o = JSONObject(sp.getString("devices", "{}")!!); o.remove(pendingId(act)); sp.edit().putString("devices", o.toString()).apply()
    }

    // ---------------- zapisane listy (wybór przy wysyłaniu) ----------------
    fun savedLists(): List<SavedList> = runCatching {
        val a = org.json.JSONArray(sp.getString("lists", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> SavedList(o.optString("name"), o.optString("url"), o.optString("epg"), o.optString("expiry")) } }
    }.getOrDefault(emptyList())

    private fun saveLists(l: List<SavedList>) = sp.edit().putString("lists", org.json.JSONArray(l.map {
        JSONObject().put("name", it.name).put("url", it.url).put("epg", it.epg).put("expiry", it.expiry) }).toString()).apply()

    /** Dodaje lub zastępuje (ta sama nazwa) listę. */
    fun putList(l: SavedList) = saveLists(savedLists().filter { it.name != l.name } + l)
    fun removeList(name: String) = saveLists(savedLists().filter { it.name != name })

    /** Ustawia aktywną listę na urządzeniu (spośród list zapisanych na nim). */
    fun useList(d: Device, id: String) = command(d, "use_list", mapOf("id" to id))

    /** Pobiera nowe raporty urządzeń i odpowiedzi na polecenia; zwraca liczbę raportów. Poza wątkiem głównym. */
    fun poll(): Int {
        val url = "$server/${RelayCrypto.adminTopic(code)}/json?poll=1&since=${since.ifBlank { "all" }}"
        val body = http.newCall(Request.Builder().url(url).build()).execute().use {
            if (!it.isSuccessful) throw IOException("Przekaźnik: HTTP ${it.code}"); it.body!!.string()
        }
        var n = 0
        for (line in body.lines()) {
            val m = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (handle(m) == "status") n++
        }
        return n
    }

    // ---------------- (2.5) zdalne sterowanie: polecenie z identyfikatorem i odpowiedź ----------------

    /** Odpowiedź urządzenia na polecenie `rc_…` (albo raport stanu na dawne polecenie z tym samym `rid`). */
    class Reply(val ok: Boolean, val msg: String, val data: Any?, val ts: Long)
    private val replies = java.util.concurrent.ConcurrentHashMap<String, Reply>()
    private val handled = LinkedHashSet<String>()
    /** Zdarzenia dla otwartych ekranów (wątek dowolny): typ wiadomości i identyfikator urządzenia. */
    @Volatile var listener: ((type: String, deviceId: String) -> Unit)? = null

    fun reply(rid: String): Reply? = replies[rid]

    /** Wiadomość przekaźnika (odpytywanie albo strumień); zwraca typ treści albo null. */
    fun handle(m: JSONObject): String? {
        if (m.optString("event") != "message") return null
        val mid = m.optString("id")
        synchronized(handled) { if (mid.isNotBlank() && !handled.add("$server|$mid")) return null; while (handled.size > 500) handled.remove(handled.first()) }
        if (mid.isNotBlank()) since = mid
        val blob = runCatching {
            m.optJSONObject("attachment")?.optString("url")?.takeIf { it.isNotBlank() }
                ?.let { u -> http.newCall(Request.Builder().url(u).build()).execute().use { r -> r.body!!.bytes() } }
                ?: Base64.decode(m.optString("message"), Base64.DEFAULT)
        }.getOrNull() ?: return null
        val j = runCatching { JSONObject(RelayCrypto.unpack(code, blob)) }.getOrNull() ?: return null
        val type = j.optString("type"); val id = j.optString("id")
        when (type) {
            "status" -> {
                if (id.isBlank()) return null
                saveDevice(j)
                j.optString("rid").takeIf { it.isNotBlank() }?.let { replies[it] = Reply(true, j.optString("msg"), null, j.optLong("ts")) }
            }
            "result" -> {
                val rid = j.optString("rid"); if (rid.isBlank()) return null
                val data = j.opt("data")
                replies[rid] = Reply(j.optBoolean("ok"), j.optString("msg"), data, j.optLong("ts"))
                if (data != null && id.isNotBlank()) cacheFor(j.optString("cmd"))?.let { part -> putCache(id, part, data.toString()) }
                if (id.isNotBlank()) touch(id, j.optInt("rc"), j.optLong("ts"))
            }
            else -> return null
        }
        runCatching { listener?.invoke(type, id) }
        return type
    }

    /** Część stanu zapamiętywana z odpowiedzi (ekran zdalnego sterowania otwiera się od razu z ostatnim stanem). */
    fun cacheFor(cmd: String): String? = when (cmd) {
        "rc_settings", "rc_set" -> "settings"; "rc_start", "rc_start_op" -> "start"; "rc_status", "rc_stop" -> "status"
        "rc_channels" -> "channels"; "rc_play", "rc_diag" -> "diag"; else -> null
    }
    fun cache(id: String, part: String): String? = sp.getString("rc_${id}_$part", null)
    fun putCache(id: String, part: String, v: String) { sp.edit().putString("rc_${id}_$part", v).apply() }

    /** Odpowiedź na polecenie = urządzenie żyje: czas i wersja protokołu bez czekania na pełny raport. */
    private fun touch(id: String, rc: Int, ts: Long) {
        val o = JSONObject(sp.getString("devices", "{}")!!)
        val d = o.optJSONObject(id) ?: return
        if (rc > 0) d.put("rc", rc); if (ts > d.optLong("seen")) d.put("seen", ts)
        o.put(id, d); sp.edit().putString("devices", o.toString()).apply()
    }

    private val rnd = java.security.SecureRandom()
    fun newRid(): String = (1..10).map { "abcdefghijkmnpqrstuvwxyz23456789"[rnd.nextInt(32)] }.joinToString("")

    /** Wysyła polecenie z identyfikatorem odpowiedzi. Poza wątkiem głównym. */
    fun request(d: Device, cmd: String, extra: JSONObject = JSONObject()): String {
        val rid = newRid()
        send(d, extra.put("type", "cmd").put("cmd", cmd).put("rid", rid))
        return rid
    }

    const val CALL_TIMEOUT_MS = 45_000L
    /** Diagnostyka kanału trwa dłużej (sieć, dostawca, obserwacja odtwarzania). */
    const val DIAG_TIMEOUT_MS = 75_000L

    /**
     * Polecenie i czekanie na odpowiedź: przy działającym strumieniu ([streamAlive]) odpowiedź przychodzi sama, bez niego –
     * odpytywanie (co 1,5 s). null – brak odpowiedzi (urządzenie wyłączone, bez sieci albo stara wersja aplikacji).
     */
    suspend fun call(d: Device, cmd: String, extra: JSONObject = JSONObject(), timeoutMs: Long = CALL_TIMEOUT_MS): Reply? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val rid = request(d, cmd, extra)
            val end = System.currentTimeMillis() + timeoutMs
            var step = 700L
            while (System.currentTimeMillis() < end) {
                replies.remove(rid)?.let { return@withContext it }
                if (!streamAlive) runCatching { poll() }
                replies.remove(rid)?.let { return@withContext it }
                kotlinx.coroutines.delay(step); step = minOf(step + 300, 1_500)
            }
            null
        }

    // ---------------- (2.5) strumień skrzynki administratora ----------------
    @Volatile private var streamAt = 0L
    val streamAlive: Boolean get() = System.currentTimeMillis() - streamAt < 100_000
    private val streamHttp by lazy { http.newBuilder().readTimeout(100, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build() }

    /** Strumień (do anulowania korutyny): raporty i odpowiedzi od razu; zrywany – ponawiany z przerwą. */
    suspend fun stream() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        var fails = 0
        while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false) {
            val req = Request.Builder().url("$server/${RelayCrypto.adminTopic(code)}/json?since=${since.ifBlank { "all" }}").build()
            val call = streamHttp.newCall(req)
            val h = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw IOException("Przekaźnik: HTTP ${r.code}")
                    val src = r.body!!.source(); streamAt = System.currentTimeMillis(); fails = 0
                    while (true) {
                        val line = src.readUtf8Line() ?: break
                        streamAt = System.currentTimeMillis()
                        runCatching { handle(JSONObject(line)) }
                    }
                }
            } catch (e: Exception) { fails++ } finally { h?.dispose(); streamAt = 0 }
            kotlinx.coroutines.delay(listOf(2_000L, 8_000L, 20_000L, 45_000L)[(fails - 1).coerceIn(0, 3)])
        }
    }

    private fun send(d: Device, payload: JSONObject) {
        val blob = RelayCrypto.encrypt(d.code, payload.put("pin", d.pin).toString().toByteArray())
        val req = Request.Builder().url("$server/${RelayCrypto.topic(d.code)}").header("Filename", "dane.bin").header("Title", "IptvTv")
            .put(blob.toRequestBody("application/octet-stream".toMediaType())).build()
        http.newCall(req).execute().use { if (!it.isSuccessful) throw IOException("Przekaźnik: HTTP ${it.code}") }
    }

    fun command(d: Device, cmd: String, extra: Map<String, String> = emptyMap()) =
        send(d, JSONObject().put("type", "cmd").put("cmd", cmd).apply { extra.forEach { (k, v) -> put(k, v) } })

    /** Lista od administratora od razu staje się aktywna na urządzeniu (EPG puste = zostaje dotychczasowe). */
    fun sendList(d: Device, name: String, url: String, file: ByteArray?, epg: String, expiry: String) = send(d, JSONObject()
        .put("name", name).put("url", url).put("epg", epg).put("expiry", expiry).put("activate", true)
        .put("file", if (file != null && file.isNotEmpty()) Base64.encodeToString(file, Base64.NO_WRAP) else ""))

    fun sendApk(d: Device, apk: ByteArray) = send(d, JSONObject().put("type", "apk").put("apk", Base64.encodeToString(apk, Base64.NO_WRAP)))
}
