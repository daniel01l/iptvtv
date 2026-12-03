package pl.iptv.tv.data

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * (Po 7.43) Telefon jako pilot ekranu YouTube: kod pokazany przez telewizor (aplikacja YouTube na TV, STube na innym urządzeniu –
 * „Połącz za pomocą kodu z telewizora”) → ekran z usługi parowania ([YtLounge.base] `pairing/get_screen`) → polecenia kanałem
 * `bc/bind` jako urządzenie REMOTE_CONTROL (`setPlaylist`, `pause`, `play`, `seekTo`, `next`, `previous`, `stopVideo`).
 * Zastępuje Cast tam, gdzie film ma osobny obraz i dźwięk (odbiornik Cast go nie odtworzy) – telewizor pobiera film sam.
 * Sparowany ekran zapisany w [Prefs.ytRemoteTv] ({s, t, n, d}); wszystkie wywołania blokujące – poza głównym wątkiem.
 */
object YtLoungeRemote {
    const val TAG = "YtLoungeRemote"
    const val TITLE = "Odtwórz na telewizorze (kod z telewizora)"
    const val CODE_HINT = "Kod z telewizora (12 cyfr)"

    class Tv(val screenId: String, val token: String, val name: String, val device: String)
    class Error(msg: String) : Exception(msg)

    private val http: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build() }
    private class Session(val sid: String, val gsession: String) { var rid = 1000 + (Math.random() * 80_000).toInt(); var ofs = 0 }
    @Volatile private var session: Session? = null
    @Volatile private var cached: Tv? = null
    /** Polecenia wysłane do telewizora (testy, diagnostyka). */
    @Volatile var sent = 0; private set

    fun tv(): Tv? = cached ?: runCatching {
        val o = JSONObject(Prefs.ytRemoteTv)
        Tv(o.getString("s"), o.getString("t"), o.optString("n").ifBlank { "Telewizor" }, o.getString("d")).takeIf { it.screenId.isNotBlank() }
    }.getOrNull().also { cached = it }

    private fun save(t: Tv?) {
        cached = t; session = null
        Prefs.ytRemoteTv = if (t == null) "" else JSONObject().put("s", t.screenId).put("t", t.token).put("n", t.name).put("d", t.device).toString()
    }

    fun forget() = save(null)

    private fun text(req: Request): String = http.newCall(req).execute().use { r ->
        val b = r.body?.string().orEmpty()
        if (!r.isSuccessful) throw YtLounge.HttpError(r.code, b.take(160))
        b
    }

    /** Parowanie kodem z telewizora (cyfry; spacje i myślniki pomijane). Zły / nieaktualny kod – [Error]. */
    fun pair(code: String): Tv {
        val digits = code.filter { it.isDigit() }
        if (digits.length < 8) throw Error("Kod ma 12 cyfr – przepisz go z ekranu telewizora")
        val body = try { text(Request.Builder().url("${YtLounge.base}/pairing/get_screen").post(FormBody.Builder().add("pairing_code", digits).build()).build()) }
            catch (e: YtLounge.HttpError) { throw Error(if (e.code == 404 || e.code == 400) "Kod nie pasuje albo wygasł – pokaż na telewizorze nowy kod" else "Usługa parowania: HTTP ${e.code}") }
        val s = runCatching { JSONObject(body).getJSONObject("screen") }.getOrNull() ?: throw Error("Nieznana odpowiedź usługi parowania")
        val tv = Tv(s.optString("screenId"), s.optString("loungeToken"), s.optString("name").ifBlank { "Telewizor" }, tv()?.device ?: java.util.UUID.randomUUID().toString())
        if (tv.screenId.isBlank() || tv.token.isBlank()) throw Error("Kod nie pasuje albo wygasł – pokaż na telewizorze nowy kod")
        save(tv)
        return tv
    }

    private fun refreshToken(t: Tv): Tv {
        val body = text(Request.Builder().url("${YtLounge.base}/pairing/get_lounge_token_batch").post(FormBody.Builder().add("screen_ids", t.screenId).build()).build())
        val token = JSONObject(body).getJSONArray("screens").getJSONObject(0).getString("loungeToken")
        return Tv(t.screenId, token, t.name, t.device).also { save(it) }
    }

    private fun query(t: Tv, ses: Session?): String {
        fun e(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val name = "STube – " + (android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "telefon")
        val b = StringBuilder("device=REMOTE_CONTROL&id=").append(e(t.device)).append("&name=").append(e(name)).append("&app=youtube-desktop&mdx-version=3")
            .append("&loungeIdToken=").append(e(t.token)).append("&VER=8&v=2&zx=").append(java.lang.Long.toString((Math.random() * Long.MAX_VALUE).toLong(), 36))
        if (ses != null) b.append("&SID=").append(e(ses.sid)).append("&gsessionid=").append(e(ses.gsession))
        return b.toString()
    }

    private fun bind(t: Tv): Session {
        val rid = 1000 + (Math.random() * 80_000).toInt()
        val body = text(Request.Builder().url("${YtLounge.base}/bc/bind?" + query(t, null) + "&RID=$rid&CVER=1").post(FormBody.Builder().add("count", "0").build()).build())
        var sid = ""; var gs = ""
        for ((_, m) in YtLounge.parseChunks(java.io.StringReader(body))) when (m.optString(0)) { "c" -> sid = m.optString(1); "S" -> gs = m.optString(1) }
        if (sid.isBlank()) throw Error("Telewizor nie odpowiada – sprawdź, czy jest włączony")
        return Session(sid, gs).apply { this.rid = rid + 1 }.also { session = it }
    }

    /** Polecenie do sparowanego telewizora; wygasły żeton / sesja – jedno ponowienie z nowym żetonem i połączeniem. */
    @Synchronized fun send(cmd: String, args: Map<String, String> = emptyMap()) {
        var t = tv() ?: throw Error("Najpierw połącz telewizor kodem")
        fun once() {
            val ses = session ?: bind(t)
            val f = FormBody.Builder().add("count", "1").add("ofs", (ses.ofs++).toString()).add("req0__sc", cmd)
            for ((k, v) in args) f.add("req0_$k", v)
            text(Request.Builder().url("${YtLounge.base}/bc/bind?" + query(t, ses) + "&RID=${ses.rid++}&AID=0").post(f.build()).build())
        }
        try { once() } catch (e: Exception) {
            if (e is Error) throw e
            session = null
            try { t = refreshToken(t); once() } catch (e2: Exception) {
                session = null
                throw Error(if (e2 is YtLounge.HttpError && (e2.code == 401 || e2.code == 403 || e2.code == 404)) "Telewizor nie jest już połączony – wpisz nowy kod" else "Brak połączenia z telewizorem (${e2.message ?: "sieć"})")
            }
        }
        sent++
    }

    /** Film [videoId] od [positionMs] na telewizorze; [queue] – następne filmy (kolejka STube). */
    fun play(videoId: String, positionMs: Long = 0, queue: List<String> = emptyList()) {
        val ids = (listOf(videoId) + queue.filter { it != videoId }).take(50)
        send("setPlaylist", mapOf("videoId" to videoId, "currentTime" to (positionMs / 1000).toString(), "currentIndex" to "0", "videoIds" to ids.joinToString(","), "listId" to "", "audioOnly" to "false"))
    }
    fun pause() = send("pause")
    fun resume() = send("play")
    fun next() = send("next")
    fun previous() = send("previous")
    fun stop() = send("stopVideo")
    fun seek(sec: Long) = send("seekTo", mapOf("newTime" to sec.toString()))

    fun resetForTest() { cached = null; session = null; sent = 0 }
}
