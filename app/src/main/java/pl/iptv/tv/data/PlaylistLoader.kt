package pl.iptv.tv.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.util.JsonToken
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.Writer
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Zakres wczytywanej listy: wszystko, same kanały Live TV albo sama biblioteka VOD (filmy i seriale). */
enum class PlaylistScope { ALL, LIVE, VOD }

/** Serwer odpowiedział kodem błędu (komunikat „HTTP 404 dla …” jak dotąd). */
class HttpStatusException(val code: Int, url: String) : IOException("HTTP $code dla $url")
/** Treść nie jest listą (np. strona HTML zamiast M3U). */
class PlaylistFormatException(msg: String) : IOException(msg)
/** Użytkownik zamknął okno wyboru zakresu – wczytywanie przerwane, dotychczasowa lista bez zmian. */
class PlaylistCancelledException : IOException("Anulowano wczytywanie listy")

/**
 * Postęp wczytywania do interfejsu: tekst trafia na główny wątek najwyżej co [INTERVAL_MS] (lista z 50 000+ pozycji nie zasypuje
 * kolejki UI); [now] – od razu (zmiana etapu).
 */
class PlaylistProgress(private val sink: ((String) -> Unit)?) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var last = 0L
    fun now(text: String) { last = System.currentTimeMillis(); post(text) }
    fun tick(text: () -> String) {
        if (sink == null) return
        val t = System.currentTimeMillis()
        if (t - last < INTERVAL_MS) return
        last = t; post(text())
    }
    private fun post(text: String) { val s = sink ?: return; main.post { s(text) } }
    companion object {
        const val INTERVAL_MS = 300L
        fun mb(bytes: Long): String = if (bytes < 1024 * 1024) "${bytes / 1024} KB" else String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
    }
}

/** Zapamiętany zakres listy (wg identyfikatora): źródło, zakres i czy kopia lokalna pochodzi z API Xtream (zawiera tylko pobrane sekcje). */
object PlaylistState {
    data class Entry(val source: String, val scope: PlaylistScope, val api: Boolean)

    private fun all(): JSONObject = runCatching { JSONObject(Prefs.playlistScopes) }.getOrDefault(JSONObject())

    fun get(id: String = Prefs.activePlaylist): Entry? = runCatching {
        val o = all().optJSONObject(id) ?: return null
        Entry(o.optString("src"), PlaylistScope.valueOf(o.optString("scope", "ALL")), o.optBoolean("api"))
    }.getOrNull()

    fun put(id: String, e: Entry) {
        Prefs.playlistScopes = all().put(id, JSONObject().put("src", e.source).put("scope", e.scope.name).put("api", e.api)).toString()
    }

    fun remove(id: String) { Prefs.playlistScopes = all().apply { remove(id) }.toString() }
}

/** Zrozumiały opis przyczyny błędu wczytywania (kod HTTP, limit czasu, brak dostępu do pliku, format, pamięć). */
object PlaylistErrors {
    fun describe(t: Throwable): String = when (t) {
        is HttpStatusException -> "serwer odpowiedział kodem HTTP ${t.code}" + when (t.code) {
            401, 403 -> " – sprawdź login, hasło i ważność konta"
            404 -> " – adres listy nie istnieje"
            in 500..599 -> " – błąd po stronie dostawcy, spróbuj później"
            else -> ""
        }
        is PlaylistCancelledException, is PlaylistFormatException -> t.message.orEmpty()
        is OutOfMemoryError -> "za mało pamięci na tę listę – wybierz „Najpierw Live TV (VOD później)”"
        is java.net.SocketTimeoutException -> "przekroczono czas oczekiwania na serwer (timeout)"
        is java.net.UnknownHostException -> "nie znaleziono serwera – sprawdź adres i połączenie z internetem"
        is java.net.ConnectException -> "nie można połączyć się z serwerem"
        is javax.net.ssl.SSLException -> "błąd bezpiecznego połączenia (SSL)"
        is java.io.FileNotFoundException, is SecurityException -> "brak dostępu do pliku – wybierz go ponownie („Wybierz plik”)"
        is java.io.InterruptedIOException -> "przekroczono czas oczekiwania na serwer (timeout)"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }
}

/**
 * Strumieniowe otwieranie źródła listy (adres http/https, `content://`, `file://`, ścieżka) i sprowadzenie treści do tekstu M3U:
 * GZIP wykrywany po nagłówku `1F 8B` (także podwójny – plik .gz wysłany z `Content-Encoding: gzip`), XSPF i JSON zamieniane na
 * wpisy `#EXTINF` w locie, zwykły tekst (.m3u / .m3u8 / .txt) kopiowany blokami 64 KB. Nigdy cała treść w pamięci.
 */
object PlaylistSource {
    const val BUF = 64 * 1024
    const val LIST_UA = "VLC/3.0.20 LibVLC/3.0.20"

    /** Pobieranie całych list: bez limitu łącznego czasu (lista 200 MB na wolnym łączu trwa dłużej niż 90 s) – zawieszenie przerywa `readTimeout`. */
    val bulkHttp: OkHttpClient by lazy {
        Repository.http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true).build()
    }
    /** Krótkie zapytania API (logowanie, kategorie, odcinki serialu): całość najwyżej 90 s. */
    val apiHttp: OkHttpClient by lazy { bulkHttp.newBuilder().callTimeout(90, TimeUnit.SECONDS).build() }

    val userAgent: String get() = runCatching { Prefs.userAgent }.getOrDefault("").ifBlank { LIST_UA }

    fun isRemote(s: String) = s.startsWith("http://", true) || s.startsWith("https://", true)

    fun http(url: String, client: OkHttpClient = bulkHttp): InputStream {
        val req = Request.Builder().url(url).header("User-Agent", userAgent).header("Accept-Encoding", "gzip").header("Accept", "*/*").build()
        val resp = client.newCall(req).execute()
        if (!resp.isSuccessful) { val c = resp.code; resp.close(); throw HttpStatusException(c, url.substringBefore('?')) }
        return resp.body?.byteStream() ?: run { resp.close(); throw IOException("Pusta odpowiedź serwera") }
    }

    private fun open(app: Context, s: String): InputStream = when {
        isRemote(s) -> http(s)
        s.startsWith("content://") -> app.contentResolver.openInputStream(Uri.parse(s)) ?: throw java.io.FileNotFoundException("Nie można otworzyć pliku")
        s.startsWith("file://") -> File(Uri.parse(s).path ?: s.removePrefix("file://")).inputStream()
        else -> File(s).inputStream()
    }

    private class Counting(inp: InputStream, val onBytes: (Long) -> Unit) : FilterInputStream(inp) {
        var n = 0L
        override fun read(): Int { val r = super.read(); if (r >= 0) { n++; if ((n and 0xFFFFL) == 0L) onBytes(n) }; return r }
        override fun read(b: ByteArray, off: Int, len: Int): Int { val r = super.read(b, off, len); if (r > 0) { n += r; onBytes(n) }; return r }
    }

    /** Zdejmuje kompresję GZIP (do dwóch warstw) – wykrywaną po pierwszych bajtach. */
    fun plain(input: InputStream): BufferedInputStream {
        var b = BufferedInputStream(input, BUF)
        repeat(2) {
            b.mark(4); val a = b.read(); val c = b.read(); b.reset()
            if (a == 0x1F && c == 0x8B) b = BufferedInputStream(GZIPInputStream(b, BUF), BUF) else return b
        }
        return b
    }

    /** Źródło [source] → plik [dest] z tekstem M3U. Postęp: „Pobieranie listy… (X MB)” / „Odczyt pliku… (X MB)”. */
    fun fetch(app: Context, source: String, dest: File, p: PlaylistProgress) {
        val label = if (isRemote(source)) "Pobieranie listy…" else "Odczyt pliku…"
        p.now(label)
        open(app, source).use { raw ->
            val inp = plain(Counting(raw) { n -> p.tick { "$label (${PlaylistProgress.mb(n)})" } })
            inp.mark(4096)
            val head = ByteArray(2048); val got = inp.read(head).coerceAtLeast(0); inp.reset()
            val start = String(head, 0, got, Charsets.UTF_8).removePrefix("﻿").trimStart()
            val low = start.take(400).lowercase()
            dest.outputStream().buffered(BUF).use { out ->
                when {
                    low.startsWith("<!doctype html") || low.startsWith("<html") ->
                        throw PlaylistFormatException("błąd formatu – serwer zwrócił stronę HTML zamiast listy (sprawdź adres i dane logowania)")
                    low.startsWith("<") -> out.writer(Charsets.UTF_8).let { w -> xspf(inp, w); w.flush() }
                    low.startsWith("[") || low.startsWith("{") -> out.writer(Charsets.UTF_8).let { w -> json(inp, w); w.flush() }
                    else -> inp.copyTo(out, BUF)
                }
            }
        }
    }

    // ---------------- zapis wpisów M3U ----------------

    private fun clean(s: String) = s.replace('"', '\'').replace('\n', ' ').replace('\r', ' ').trim()

    fun header(w: Writer) { w.write("#EXTM3U\n") }

    /** Jeden wpis listy; puste atrybuty pomijane. */
    fun entry(w: Writer, name: String, url: String, vararg attrs: Pair<String, String?>) {
        if (url.isBlank()) return
        w.write("#EXTINF:-1")
        for ((k, v) in attrs) if (!v.isNullOrBlank()) { w.write(" "); w.write(k); w.write("=\""); w.write(clean(v)); w.write("\"") }
        w.write(","); w.write(name.replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "?" }); w.write("\n")
        w.write(url.trim()); w.write("\n")
    }

    // ---------------- XSPF ----------------

    private fun xspf(input: InputStream, w: Writer) {
        val x = android.util.Xml.newPullParser()
        x.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        x.setInput(input, null)
        header(w)
        var loc = ""; var title = ""; var image = ""; var album = ""; var tag = ""; var inTrack = false
        var ev = x.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> { tag = x.name.substringAfter(':').lowercase(); if (tag == "track") { inTrack = true; loc = ""; title = ""; image = ""; album = "" } }
                org.xmlpull.v1.XmlPullParser.TEXT -> if (inTrack) { val t = x.text?.trim().orEmpty(); if (t.isNotEmpty()) when (tag) {
                    "location" -> loc += t; "title" -> title += t; "image" -> image += t; "album" -> album += t } }
                org.xmlpull.v1.XmlPullParser.END_TAG -> { if (x.name.substringAfter(':').lowercase() == "track") {
                    inTrack = false; entry(w, title.ifBlank { loc.substringAfterLast('/') }, loc, "tvg-logo" to image, "group-title" to album) }; tag = "" }
            }
            ev = try { x.next() } catch (_: Exception) { break }       // uszkodzony koniec pliku – zostaje to, co odczytano
        }
    }

    // ---------------- JSON (tablica pozycji albo obiekt z tablicami) ----------------

    private val J_URL = listOf("url", "stream_url", "link", "src", "direct_source", "stream")
    private val J_NAME = listOf("name", "title", "stream_display_name", "channel")
    private val J_GROUP = listOf("group", "group-title", "group_title", "category", "category_name", "genre")
    private val J_LOGO = listOf("logo", "tvg-logo", "tvg_logo", "icon", "stream_icon", "image", "poster", "cover")
    private val J_ID = listOf("tvg-id", "tvg_id", "epg_channel_id", "epg_id")
    private val J_TYPE = listOf("tvg-type", "type", "stream_type")

    private fun json(input: InputStream, w: Writer) {
        header(w)
        val r = JsonReader(input.reader(Charsets.UTF_8)); r.isLenient = true
        fun walk() {
            when (r.peek()) {
                JsonToken.BEGIN_ARRAY -> { r.beginArray(); while (r.hasNext()) walk(); r.endArray() }
                JsonToken.BEGIN_OBJECT -> {
                    val m = HashMap<String, String>()
                    r.beginObject()
                    while (r.hasNext()) {
                        val k = r.nextName().lowercase()
                        when (r.peek()) {
                            JsonToken.BEGIN_ARRAY, JsonToken.BEGIN_OBJECT -> walk()
                            JsonToken.NULL -> r.nextNull()
                            JsonToken.BOOLEAN -> r.nextBoolean()
                            else -> m[k] = r.nextString()
                        }
                    }
                    r.endObject()
                    fun pick(keys: List<String>) = keys.firstNotNullOfOrNull { m[it]?.takeIf { v -> v.isNotBlank() } }
                    val url = pick(J_URL)
                    if (url != null && (url.contains("://") || url.startsWith("/")))
                        entry(w, pick(J_NAME) ?: url.substringAfterLast('/'), url, "tvg-id" to pick(J_ID), "tvg-logo" to pick(J_LOGO), "group-title" to pick(J_GROUP), "tvg-type" to pick(J_TYPE))
                }
                else -> r.skipValue()
            }
        }
        runCatching { walk() }.onFailure { if (it is OutOfMemoryError) throw it }      // ucięty plik – zostaje to, co odczytano
    }
}

/**
 * Xtream Codes: adres `…/get.php?username=…&password=…` → szybkie API JSON `player_api.php` (kategorie, kanały, filmy, seriale
 * czytane strumieniowo i zapisywane jako wpisy M3U do pliku kopii – reszta aplikacji, tryb offline i pamięć podręczna bez zmian).
 * Odcinki seriali – na żądanie ([episodes]); serial na liście to jedna pozycja z adresem [SERIES_SCHEME].
 */
object Xtream {
    data class Creds(val base: String, val user: String, val pass: String, val output: String)
    class Info(val live: Map<String, String>, val vod: Map<String, String>, val series: Map<String, String>) {
        val hasLive get() = live.isNotEmpty()
        val hasVod get() = vod.isNotEmpty() || series.isNotEmpty()
    }
    data class Ep(val id: String, val season: Int, val num: Int, val title: String, val ext: String)

    const val SERIES_SCHEME = "xtream-series://"
    /** Identyfikator odcinka pobranego na żądanie: `m3u:e:xs:<serial>:<sezon>:<odcinek>:<id>.<rozszerzenie>`. */
    const val EPISODE_PREFIX = M3uVod.EPISODE_PREFIX + "xs:"

    fun detect(url: String): Creds? {
        val u = url.trim().toHttpUrlOrNull() ?: return null
        val path = u.encodedPath
        if (!path.endsWith("/get.php", true)) return null
        val user = u.queryParameter("username").orEmpty(); val pass = u.queryParameter("password").orEmpty()
        if (user.isEmpty() || pass.isEmpty()) return null
        val port = if (u.port != HttpUrl.defaultPort(u.scheme)) ":${u.port}" else ""
        val out = when (u.queryParameter("output").orEmpty().lowercase()) { "m3u8", "hls" -> "m3u8"; else -> "ts" }
        return Creds("${u.scheme}://${u.host}$port${path.dropLast("/get.php".length)}", user, pass, out)
    }

    /** Dane logowania aktywnej listy (gdy jest adresem Xtream). */
    fun active(): Creds? = runCatching { detect(Repository.withToken(Prefs.playlistSource)) }.getOrNull()

    private fun api(c: Creds, action: String?, extra: Pair<String, String>? = null): String {
        val b = (c.base + "/player_api.php").toHttpUrlOrNull()?.newBuilder() ?: throw IOException("Błędny adres API")
        b.addQueryParameter("username", c.user).addQueryParameter("password", c.pass)
        if (action != null) b.addQueryParameter("action", action)
        if (extra != null) b.addQueryParameter(extra.first, extra.second)
        return b.build().toString()
    }

    private fun reader(c: Creds, action: String?, bulk: Boolean, extra: Pair<String, String>? = null): JsonReader =
        JsonReader(PlaylistSource.plain(PlaylistSource.http(api(c, action, extra), if (bulk) PlaylistSource.bulkHttp else PlaylistSource.apiHttp)).reader(Charsets.UTF_8))
            .apply { isLenient = true }

    /** Wartość prosta jako tekst (API zwraca liczby raz jako liczby, raz jako tekst); złożone – pomijane. */
    private fun scalar(r: JsonReader): String = when (r.peek()) {
        JsonToken.NULL -> { r.nextNull(); "" }
        JsonToken.BOOLEAN -> if (r.nextBoolean()) "1" else "0"
        JsonToken.STRING, JsonToken.NUMBER -> r.nextString()
        else -> { r.skipValue(); "" }
    }

    /** Tablica obiektów → [each] z polami prostymi bieżącego obiektu (mapa używana ponownie). Zwraca liczbę obiektów. */
    private fun objects(r: JsonReader, each: (Map<String, String>) -> Unit): Int {
        var n = 0
        val m = HashMap<String, String>()
        if (r.peek() != JsonToken.BEGIN_ARRAY) throw PlaylistFormatException("Niepoprawna odpowiedź API")
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
            m.clear(); r.beginObject()
            while (r.hasNext()) { val k = r.nextName(); val v = scalar(r); if (v.isNotEmpty()) m[k] = v }
            r.endObject(); n++; each(m)
        }
        r.endArray()
        return n
    }

    private fun categories(c: Creds, action: String): Map<String, String> = runCatching {
        val out = HashMap<String, String>()
        reader(c, action, false).use { r -> objects(r) { m -> m["category_id"]?.let { id -> out[id] = m["category_name"] ?: id } } }
        out as Map<String, String>
    }.getOrElse { if (it is OutOfMemoryError) throw it; emptyMap() }

    /** Lekkie sprawdzenie konta i zawartości: logowanie + kategorie Live / VOD / seriali (bez pobierania list pozycji). */
    fun probe(c: Creds, p: PlaylistProgress): Info {
        p.now("Łączenie z serwerem (API)…")
        var auth = ""; var seen = false
        reader(c, null, false).use { r ->
            if (r.peek() != JsonToken.BEGIN_OBJECT) throw PlaylistFormatException("Niepoprawna odpowiedź API")
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() == "user_info" && r.peek() == JsonToken.BEGIN_OBJECT) {
                    seen = true; r.beginObject()
                    while (r.hasNext()) { if (r.nextName() == "auth") auth = scalar(r) else r.skipValue() }
                    r.endObject()
                } else r.skipValue()
            }
            r.endObject()
        }
        if (!seen || auth == "0") throw IOException("API: brak autoryzacji")
        p.now("Pobieranie kategorii (API)…")
        val info = Info(categories(c, "get_live_categories"), categories(c, "get_vod_categories"), categories(c, "get_series_categories"))
        if (!info.hasLive && !info.hasVod) throw IOException("API: brak kategorii")
        return info
    }

    fun writeLive(c: Creds, info: Info, w: Writer, p: PlaylistProgress): Int {
        p.now("Pobieranie kanałów TV (API)…")
        var n = 0
        reader(c, "get_live_streams", true).use { r -> objects(r) { m ->
            val id = m["stream_id"] ?: return@objects
            val archive = m["tv_archive"] == "1"
            PlaylistSource.entry(w, m["name"] ?: "Kanał $id", m["direct_source"]?.takeIf { it.contains("://") } ?: "${c.base}/live/${c.user}/${c.pass}/$id.${c.output}",
                "tvg-id" to m["epg_channel_id"], "tvg-logo" to m["stream_icon"], "group-title" to (info.live[m["category_id"]] ?: "Inne"), "tvg-type" to "live",
                "catchup" to (if (archive) "xc" else null), "catchup-days" to (if (archive) m["tv_archive_duration"] ?: "7" else null))
            n++; p.tick { "Pobieranie kanałów TV (API)… $n" }
        } }
        return n
    }

    fun writeVod(c: Creds, info: Info, w: Writer, p: PlaylistProgress): Int {
        var n = 0
        if (info.vod.isNotEmpty()) {
            p.now("Pobieranie VOD (API)…")
            reader(c, "get_vod_streams", true).use { r -> objects(r) { m ->
                val id = m["stream_id"] ?: return@objects
                PlaylistSource.entry(w, m["name"] ?: "Film $id", m["direct_source"]?.takeIf { it.contains("://") } ?: "${c.base}/movie/${c.user}/${c.pass}/$id.${m["container_extension"] ?: "mp4"}",
                    "tvg-logo" to m["stream_icon"], "group-title" to (info.vod[m["category_id"]] ?: "VOD"), "tvg-type" to "movie")
                n++; p.tick { "Pobieranie VOD (API)… $n" }
            } }
        }
        if (info.series.isNotEmpty()) {
            p.now("Pobieranie seriali (API)…")
            var s = 0
            reader(c, "get_series", true).use { r -> objects(r) { m ->
                val id = m["series_id"] ?: return@objects
                PlaylistSource.entry(w, m["name"] ?: "Serial $id", SERIES_SCHEME + id, "tvg-logo" to m["cover"], "group-title" to (info.series[m["category_id"]] ?: "Seriale"),
                    "tvg-type" to "series", "tvg-genre" to m["genre"])
                n++; s++; p.tick { "Pobieranie seriali (API)… $s" }
            } }
        }
        return n
    }

    fun seriesId(url: String): String? = if (url.startsWith(SERIES_SCHEME)) url.removePrefix(SERIES_SCHEME).takeIf { it.isNotBlank() } else null

    /** Odcinki serialu [seriesId] (`get_series_info`) – wywoływać poza głównym wątkiem. */
    fun episodes(c: Creds, seriesId: String): List<Ep> {
        val out = ArrayList<Ep>()
        reader(c, "get_series_info", false, "series_id" to seriesId).use { r ->
            fun episode(seasonHint: Int) {
                val m = HashMap<String, String>()
                r.beginObject()
                while (r.hasNext()) { val k = r.nextName(); val v = scalar(r); if (v.isNotEmpty()) m[k] = v }
                r.endObject()
                val id = m["id"] ?: return
                out += Ep(id, m["season"]?.toIntOrNull() ?: seasonHint, m["episode_num"]?.toIntOrNull() ?: (out.size + 1), m["title"].orEmpty(), m["container_extension"] ?: "mp4")
            }
            fun list(seasonHint: Int) { r.beginArray(); while (r.hasNext()) { if (r.peek() == JsonToken.BEGIN_OBJECT) episode(seasonHint) else if (r.peek() == JsonToken.BEGIN_ARRAY) list(seasonHint) else r.skipValue() }; r.endArray() }
            if (r.peek() != JsonToken.BEGIN_OBJECT) throw PlaylistFormatException("Niepoprawna odpowiedź API")
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "episodes") { r.skipValue(); continue }
                when (r.peek()) {
                    JsonToken.BEGIN_OBJECT -> { r.beginObject(); while (r.hasNext()) { val s = r.nextName().toIntOrNull() ?: 1; if (r.peek() == JsonToken.BEGIN_ARRAY) list(s) else r.skipValue() }; r.endObject() }
                    JsonToken.BEGIN_ARRAY -> list(1)
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }
        return out.sortedWith(compareBy({ it.season }, { it.num }))
    }

    fun episodeId(seriesId: String, e: Ep) = "$EPISODE_PREFIX$seriesId:${e.season}:${e.num}:${e.id}.${e.ext}"
    fun episodeUrl(c: Creds, e: Ep) = "${c.base}/series/${c.user}/${c.pass}/${e.id}.${e.ext}"

    /** Kanał (adres) odcinka o identyfikatorze z [episodeId] – wznawianie „Kontynuuj oglądanie” bez zapytań do sieci. */
    fun episodeChannel(id: String): Channel? {
        if (!id.startsWith(EPISODE_PREFIX)) return null
        val file = id.substringAfterLast(':').takeIf { it.isNotBlank() } ?: return null
        val c = active() ?: return null
        val url = "${c.base}/series/${c.user}/${c.pass}/$file"
        return Channel(key = url, name = "", url = url, group = "")
    }
}
