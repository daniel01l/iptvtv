package pl.iptv.tv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * (7.39) Sesja konta YouTube dla STube → „Dla Ciebie”: nagłówek `Cookie` zalogowanej przeglądarki (logowanie Google w oknie
 * [pl.iptv.tv.ui.YtSessionUi], WebView niszczony zaraz po odczytaniu ciasteczek) i zapytania InnerTube `youtubei/v1/browse`
 * z nagłówkiem `Authorization: SAPISIDHASH …` (skrót SHA-1 z czasu, ciasteczka SAPISID i adresu źródła):
 *  - `FEwhat_to_watch` – strona główna konta (polecane filmy i składanki „Mix”),
 *  - `FEsubscriptions` – najnowsze filmy z subskrypcji.
 * Ciasteczka wyłącznie lokalnie, w EncryptedSharedPreferences (osobny plik – poza kopią zapasową ustawień); bez Keystore – tylko
 * w pamięci do zamknięcia aplikacji. Wygasła / odrzucona sesja → [SessionExpired] (ekran pokazuje „Połącz ponownie”), nigdy awaria.
 * Sieć i parsowanie JSON na Dispatchers.IO, pierwsze strony w pamięci [TTL_MS].
 */
object YtSession {
    private const val FILE = "yt_session"
    private const val K_COOKIE = "cookie"; private const val K_SAPISID = "sapisid"; private const val K_AT = "at"

    const val HOME = "FEwhat_to_watch"
    const val SUBS = "FEsubscriptions"
    const val ORIGIN = "https://www.youtube.com"
    const val CLIENT_VERSION = "2.20250312.04.00"
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val TTL_MS = 10 * 60_000L
    /** Adres logowania Google z powrotem na YouTube (okno sesji). */
    const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fwww.youtube.com%2F"
    const val CONNECT = "Połącz konto YouTube (Sesja)"
    const val DISCONNECT = "Wyloguj i wyczyść sesję"
    const val EXPIRED_TEXT = "Sesja YouTube wygasła albo nie jest połączona"

    /** Adres API (testy podmieniają). */
    var base = "https://www.youtube.com"

    class SessionExpired(message: String = EXPIRED_TEXT) : YtException(message, 401)

    /** Strona wyników: filmy, playlisty / składanki („Mix”) i token następnej strony. */
    data class Page(val videos: List<YtVideo> = emptyList(), val playlists: List<YtPlaylist> = emptyList(), val continuation: String? = null)

    // ---------------- magazyn ----------------

    private var app: Context? = null
    @Volatile private var opened = false
    @Volatile private var sp: SharedPreferences? = null
    private val mem = HashMap<String, String>()

    fun init(ctx: Context) { app = ctx.applicationContext }

    /** Testy: własny magazyn (null = tylko pamięć). */
    fun useStorage(s: SharedPreferences?) { synchronized(this) { sp = s; opened = true; mem.clear() }; clearCache() }

    private fun store(): SharedPreferences? {
        if (opened) return sp
        synchronized(this) {
            if (opened) return sp
            val c = app
            sp = if (c == null) null else runCatching { open(c) }.recoverCatching {
                c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().commit(); open(c)
            }.onFailure { android.util.Log.w("YtSession", "Brak szyfrowanego magazynu – sesja tylko w pamięci", it) }.getOrNull()
            opened = true
            return sp
        }
    }

    private fun open(c: Context): SharedPreferences {
        val key = MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(c, FILE, key, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }

    private fun str(k: String): String = store()?.let { runCatching { it.getString(k, "") }.getOrNull() }?.takeIf { it.isNotEmpty() }
        ?: synchronized(this) { mem[k] } ?: ""

    private fun write(values: Map<String, String>) {
        synchronized(this) { mem.putAll(values) }
        store()?.let { s -> runCatching { s.edit().apply { values.forEach { (k, v) -> putString(k, v) } }.apply() } }
    }

    val cookie: String get() = str(K_COOKIE)
    val sapisid: String get() = str(K_SAPISID)
    /** Kiedy połączono (ms) – opis w Ustawieniach. */
    val connectedAt: Long get() = str(K_AT).toLongOrNull() ?: 0L
    /** Sesja zapisana (nagłówek Cookie z ciasteczkiem SAPISID). */
    val connected: Boolean get() = runCatching { cookie.isNotBlank() && sapisid.isNotBlank() }.getOrDefault(false)
    /** Ostatnie zapytanie odrzucone – ekran proponuje ponowne połączenie (zerowane przy zapisie nowej sesji). */
    @Volatile var expired = false; private set
    /** Zmiana stanu sesji (połączenie / wylogowanie) – ekrany STube przebudowują rzędy. */
    @Volatile var version = 0; private set

    /** Ciasteczko [name] z nagłówka Cookie („a=1; b=2”). */
    fun cookieValue(header: String, name: String): String? =
        header.split(';').map { it.trim() }.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotBlank() }

    /** SAPISID z nagłówka Cookie (albo `__Secure-3PAPISID` – ta sama wartość w nowszych sesjach). */
    fun sapisidFrom(header: String): String? = cookieValue(header, "SAPISID") ?: cookieValue(header, "__Secure-3PAPISID")

    /** Zalogowana sesja YouTube w nagłówku Cookie: SAPISID (albo `__Secure-3PAPISID`) i identyfikator sesji (SID / `__Secure-3PSID`). */
    fun isLoggedCookie(header: String?): Boolean {
        val h = header ?: return false
        return sapisidFrom(h) != null && (cookieValue(h, "SID") != null || cookieValue(h, "__Secure-3PSID") != null)
    }

    /** Zapis sesji z nagłówka Cookie; false – brak ciasteczek zalogowanego konta. */
    fun save(cookieHeader: String): Boolean {
        val h = cookieHeader.trim()
        if (!isLoggedCookie(h)) return false
        write(mapOf(K_COOKIE to h, K_SAPISID to sapisidFrom(h)!!, K_AT to System.currentTimeMillis().toString()))
        expired = false; version++; clearCache()
        return true
    }

    /** Wylogowanie: ciasteczka usunięte z magazynu i pamięci. */
    fun clear() {
        synchronized(this) { mem.clear() }
        store()?.let { s -> runCatching { s.edit().clear().apply() } }
        expired = false; version++; clearCache()
    }

    // ---------------- zapytania ----------------

    /** `SAPISIDHASH <czas>_<sha1(czas + " " + SAPISID + " " + źródło)>` – autoryzacja zapytań InnerTube zalogowanej przeglądarki. */
    fun authHeader(sapisid: String, origin: String = ORIGIN, nowS: Long = System.currentTimeMillis() / 1000): String {
        val sha = java.security.MessageDigest.getInstance("SHA-1").digest("$nowS $sapisid $origin".toByteArray(Charsets.UTF_8))
        return "SAPISIDHASH ${nowS}_" + sha.joinToString("") { "%02x".format(it) }
    }

    private val client by lazy { Repository.http.newBuilder().callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build() }
    private val cache = HashMap<String, Pair<Long, Page>>()
    fun clearCache() = synchronized(cache) { cache.clear() }

    /** Strona główna konta (polecane + składanki); [continuation] – następna strona. */
    suspend fun home(continuation: String? = null, force: Boolean = false): Page = browse(HOME, continuation, force)
    /** Najnowsze filmy z subskrybowanych kanałów. */
    suspend fun subscriptions(continuation: String? = null, force: Boolean = false): Page = browse(SUBS, continuation, force)

    suspend fun browse(browseId: String, continuation: String? = null, force: Boolean = false): Page = withContext(Dispatchers.IO) {
        if (!connected) throw SessionExpired()
        if (continuation == null && !force) synchronized(cache) { cache[browseId]?.takeIf { System.currentTimeMillis() - it.first < TTL_MS }?.let { return@withContext it.second } }
        val body = JSONObject().put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", CLIENT_VERSION)
            .put("hl", StubeLocale.hl).put("gl", StubeLocale.gl)))
        if (continuation != null) body.put("continuation", continuation) else body.put("browseId", browseId)
        val req = Request.Builder().url("$base/youtubei/v1/browse?prettyPrint=false")
            .header("Cookie", cookie).header("Authorization", authHeader(sapisid))
            .header("X-Origin", ORIGIN).header("Origin", ORIGIN).header("Referer", "$ORIGIN/")
            .header("X-Goog-AuthUser", "0").header("X-Youtube-Client-Name", "1").header("X-Youtube-Client-Version", CLIENT_VERSION)
            .header("User-Agent", USER_AGENT).header("Accept-Language", StubeLocale.acceptLanguage)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val json = try {
            client.newCall(req).execute().use { r ->
                if (r.code == 401 || r.code == 403) { expired = true; throw SessionExpired() }
                if (!r.isSuccessful) throw YtException("YouTube: HTTP ${r.code}", r.code)
                JSONObject(r.body?.string().orEmpty())
            }
        } catch (e: YtException) { throw e } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { throw YtException("Brak połączenia z YouTube (${e.javaClass.simpleName})") }
        if (loggedOut(json)) { expired = true; throw SessionExpired() }
        expired = false
        val page = parse(json)
        if (continuation == null && (page.videos.isNotEmpty() || page.playlists.isNotEmpty())) synchronized(cache) { cache[browseId] = System.currentTimeMillis() to page }
        page
    }

    /** Odpowiedź dla niezalogowanego (sesja wygasła): znacznik `loggedOut` w kontekście odpowiedzi. */
    fun loggedOut(json: JSONObject): Boolean =
        json.optJSONObject("responseContext")?.optJSONObject("mainAppWebResponseContext")?.optBoolean("loggedOut", false) == true

    // ---------------- parsowanie (czyste – testy) ----------------

    private val VIDEO_KEYS = setOf("videoRenderer", "compactVideoRenderer", "gridVideoRenderer", "playlistVideoRenderer")
    private val LIST_KEYS = setOf("radioRenderer", "compactRadioRenderer", "playlistRenderer", "gridPlaylistRenderer", "compactPlaylistRenderer")
    private val SKIP_KEYS = setOf("shortsLockupViewModel", "reelItemRenderer", "reelShelfRenderer", "richShelfRenderer_shorts", "adSlotRenderer", "promotedVideoRenderer")
    private val CLOCK = Regex("""^(?:(\d+):)?(\d{1,2}):(\d{2})$""")

    /**
     * Filmy i playlisty / składanki z odpowiedzi `browse` (także strony kontynuacji), w kolejności z odpowiedzi, bez powtórzeń:
     * klasyczne `videoRenderer` / `radioRenderer` / `playlistRenderer` oraz nowsze `lockupViewModel`; Shorts i reklamy pominięte.
     */
    fun parse(json: JSONObject): Page {
        val videos = LinkedHashMap<String, YtVideo>(); val lists = LinkedHashMap<String, YtPlaylist>()
        var token: String? = null
        fun walk(n: Any?) {
            when (n) {
                is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
                is JSONObject -> {
                    val it = n.keys()
                    while (it.hasNext()) {
                        val k = it.next(); val v = n.opt(k)
                        when {
                            k in SKIP_KEYS -> {}
                            k in VIDEO_KEYS && v is JSONObject -> video(v)?.let { x -> videos.putIfAbsent(x.id, x) }
                            k in LIST_KEYS && v is JSONObject -> playlist(v)?.let { x -> lists.putIfAbsent(x.id, x) }
                            k == "lockupViewModel" && v is JSONObject -> lockup(v, videos, lists)
                            k == "continuationItemRenderer" && v is JSONObject ->
                                v.optJSONObject("continuationEndpoint")?.optJSONObject("continuationCommand")?.optString("token")?.takeIf { t -> t.isNotBlank() }?.let { t -> token = t }
                            else -> walk(v)
                        }
                    }
                }
            }
        }
        walk(json)
        return Page(videos.values.toList(), lists.values.toList(), token)
    }

    private fun text(o: JSONObject?): String {
        o ?: return ""
        o.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        o.optString("content").takeIf { it.isNotBlank() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    private fun bestThumb(o: JSONObject?): String {
        val a = o?.optJSONArray("thumbnails") ?: o?.optJSONArray("sources") ?: return ""
        var best = ""; var w = -1
        for (i in 0 until a.length()) { val t = a.optJSONObject(i) ?: continue; val tw = t.optInt("width", i); if (tw >= w) { w = tw; best = t.optString("url") } }
        return if (best.startsWith("//")) "https:$best" else best
    }

    private val VIEWS = Regex("wyświetle|views|ogląda|watching|widz", RegexOption.IGNORE_CASE)
    private val REL = Regex("""(\d+)\s*(\p{L}+)""")
    private val REL_MARK = Regex("temu|ago", RegexOption.IGNORE_CASE)

    /**
     * Wiek filmu z tekstu YouTube („3 godziny temu”, „2 dni temu”, „Transmisja zakończona 5 godzin temu”, „2 weeks ago”) →
     * przybliżona data publikacji ISO 8601 (teraz − wiek; tydzień = 7 dni, miesiąc = 30, rok = 365) – podpis kafelka liczy z niej
     * godziny / dni ([pl.iptv.tv.ui.STubeScreen.ago]). Tekst bez wieku (liczba wyświetleń, zapowiedź premiery) – pusty.
     */
    fun relativeToIso(s: String, now: Long = System.currentTimeMillis()): String {
        if (s.isBlank() || !REL_MARK.containsMatchIn(s)) return ""
        for (m in REL.findAll(s)) {
            val n = m.groupValues[1].toLongOrNull() ?: continue
            val u = m.groupValues[2].lowercase()
            val unitMs = when {
                u.startsWith("sek") || u.startsWith("sec") -> 1_000L
                u.startsWith("min") -> 60_000L
                u.startsWith("godz") || u.startsWith("hour") || u == "hr" || u == "hrs" -> 3_600_000L
                u.startsWith("dzie") || u.startsWith("dni") || u.startsWith("day") -> 86_400_000L
                u.startsWith("tydz") || u.startsWith("tyg") || u.startsWith("week") -> 7 * 86_400_000L
                u.startsWith("mies") || u.startsWith("month") -> 30 * 86_400_000L
                u == "rok" || u.startsWith("lat") || u.startsWith("year") -> 365 * 86_400_000L
                else -> continue
            }
            // zapas 1 s – zaokrąglenie w dół daje z powrotem tę samą liczbę jednostek
            return java.time.Instant.ofEpochMilli(now - n * unitMs - 1_000L).toString()
        }
        return ""
    }

    /** Parametr zakładki „Wideo” kanału (najnowsze filmy). */
    const val CHANNEL_VIDEOS = "EgZ2aWRlb3PyBgQKAjoA"

    /**
     * Najnowsze filmy kanału [channelId] (UC…) prosto ze strony kanału w języku / regionie STube – tytuły w tłumaczeniu YouTube
     * (po polsku jak w „Dla Ciebie”), z wiekiem filmu; z połączoną sesją – jako zalogowany, bez niej – anonimowo. Błąd / pusto –
     * pusta lista (wywołujący zostaje przy danych NewPipe); nie zmienia stanu sesji.
     */
    suspend fun channelVideos(channelId: String): List<YtVideo> = withContext(Dispatchers.IO) {
        if (!channelId.startsWith("UC")) return@withContext emptyList()
        runCatching {
            val body = JSONObject().put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", CLIENT_VERSION)
                .put("hl", StubeLocale.hl).put("gl", StubeLocale.gl))).put("browseId", channelId).put("params", CHANNEL_VIDEOS)
            val rb = Request.Builder().url("$base/youtubei/v1/browse?prettyPrint=false")
                .header("X-Origin", ORIGIN).header("Origin", ORIGIN).header("Referer", "$ORIGIN/")
                .header("X-Youtube-Client-Name", "1").header("X-Youtube-Client-Version", CLIENT_VERSION)
                .header("User-Agent", USER_AGENT).header("Accept-Language", StubeLocale.acceptLanguage)
            if (connected && !expired) rb.header("Cookie", cookie).header("Authorization", authHeader(sapisid)).header("X-Goog-AuthUser", "0")
            client.newCall(rb.post(body.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
                if (!r.isSuccessful) emptyList() else parse(JSONObject(r.body?.string().orEmpty())).videos
            }
        }.getOrDefault(emptyList())
    }

    // ---------------- prywatne playlisty (Po 7.40) ----------------

    const val PRIVATE_NEEDS_SESSION = "Lista jest prywatna albo niedostępna – połącz konto YouTube (Sesja), które ma do niej dostęp"
    const val PRIVATE_NO_ACCESS = "Połączone konto YouTube nie ma dostępu do tej listy (prywatna innego konta albo usunięta)"
    /** Listy konta dostępne tylko po zalogowaniu: „Do obejrzenia” i „Polubione”. */
    val ACCOUNT_LISTS = setOf("WL", "LL")

    /** Nazwa playlisty z odpowiedzi `browse` (kilka formatów nagłówka); pusta – nieznana. */
    fun playlistTitle(json: JSONObject): String {
        json.optJSONObject("metadata")?.optJSONObject("playlistMetadataRenderer")?.optString("title")?.takeIf { it.isNotBlank() }?.let { return it }
        val h = json.optJSONObject("header")
        text(h?.optJSONObject("playlistHeaderRenderer")?.optJSONObject("title")).takeIf { it.isNotBlank() }?.let { return it }
        h?.optJSONObject("pageHeaderRenderer")?.optString("pageTitle")?.takeIf { it.isNotBlank() }?.let { return it }
        return json.optJSONObject("microformat")?.optJSONObject("microformatDataRenderer")?.optString("title").orEmpty()
    }

    /** Token następnej strony listy filmów playlisty – także zagnieżdżony w `commandExecutorCommand` (nowszy format). */
    fun playlistToken(json: JSONObject): String? {
        fun inside(n: Any?): String? {
            when (n) {
                is JSONArray -> for (i in 0 until n.length()) inside(n.opt(i))?.let { return it }
                is JSONObject -> {
                    n.optJSONObject("continuationCommand")?.optString("token")?.takeIf { it.isNotBlank() }?.let { return it }
                    val it = n.keys(); while (it.hasNext()) inside(n.opt(it.next()))?.let { t -> return t }
                }
            }
            return null
        }
        fun walk(n: Any?): String? {
            when (n) {
                is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))?.let { return it }
                is JSONObject -> {
                    val it = n.keys()
                    while (it.hasNext()) { val k = it.next(); val v = n.opt(k); (if (k == "continuationItemRenderer") inside(v) else walk(v))?.let { t -> return t } }
                }
            }
            return null
        }
        return walk(json)
    }

    /** Filmy playlisty w kolejności listy (same pozycje listy – bez propozycji z boku strony). */
    fun playlistVideos(json: JSONObject): List<YtVideo> {
        val out = LinkedHashMap<String, YtVideo>()
        fun walk(n: Any?) {
            when (n) {
                is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
                is JSONObject -> {
                    val it = n.keys()
                    while (it.hasNext()) {
                        val k = it.next(); val v = n.opt(k)
                        if (k == "playlistVideoRenderer" && v is JSONObject) video(v)?.let { x -> out.putIfAbsent(x.id, x) } else walk(v)
                    }
                }
            }
        }
        walk(json)
        return if (out.isNotEmpty()) out.values.toList() else parse(json).videos
    }

    /**
     * Playlista [id] czytana jako zalogowane konto (połączona sesja): prywatne listy tego konta, listy udostępnione mu przez
     * właściciela oraz „Do obejrzenia” (WL) / „Polubione” (LL). Wszystkie strony do [max] filmów. Bez sesji → [SessionExpired];
     * konto bez dostępu → [YtException] z [PRIVATE_NO_ACCESS].
     */
    suspend fun playlist(id: String, max: Int = StubeImport.MAX_ITEMS): Pair<String, List<YtVideo>> = withContext(Dispatchers.IO) {
        if (!connected) throw SessionExpired(PRIVATE_NEEDS_SESSION)
        fun call(body: JSONObject): JSONObject {
            body.put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", CLIENT_VERSION)
                .put("hl", StubeLocale.hl).put("gl", StubeLocale.gl)))
            val req = Request.Builder().url("$base/youtubei/v1/browse?prettyPrint=false")
                .header("Cookie", cookie).header("Authorization", authHeader(sapisid))
                .header("X-Origin", ORIGIN).header("Origin", ORIGIN).header("Referer", "$ORIGIN/")
                .header("X-Goog-AuthUser", "0").header("X-Youtube-Client-Name", "1").header("X-Youtube-Client-Version", CLIENT_VERSION)
                .header("User-Agent", USER_AGENT).header("Accept-Language", StubeLocale.acceptLanguage)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            return try {
                client.newCall(req).execute().use { r ->
                    if (r.code == 401 || r.code == 403) { expired = true; throw SessionExpired() }
                    if (!r.isSuccessful) throw YtException(if (r.code == 404 || r.code == 400) PRIVATE_NO_ACCESS else "YouTube: HTTP ${r.code}", r.code)
                    JSONObject(r.body?.string().orEmpty())
                }
            } catch (e: YtException) { throw e } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { throw YtException("Brak połączenia z YouTube (${e.javaClass.simpleName})") }
        }
        val first = call(JSONObject().put("browseId", "VL$id"))
        if (loggedOut(first)) { expired = true; throw SessionExpired() }
        expired = false
        val title = playlistTitle(first)
        val out = LinkedHashMap<String, YtVideo>()
        playlistVideos(first).forEach { out.putIfAbsent(it.id, it) }
        var token = playlistToken(first); var pages = 0
        while (token != null && out.size < max && pages++ < 40) {
            val next = runCatching { call(JSONObject().put("continuation", token)) }.getOrNull() ?: break
            val before = out.size
            playlistVideos(next).forEach { out.putIfAbsent(it.id, it) }
            token = playlistToken(next).takeIf { out.size > before }
        }
        if (out.isEmpty() && title.isBlank()) throw YtException(PRIVATE_NO_ACCESS, 404)
        title to out.values.take(max)
    }

    /** „1:02:03” / „12:34” → ISO 8601; inny tekst – pusty. */
    fun clockToIso(s: String): String {
        val m = CLOCK.find(s.trim()) ?: return ""
        val sec = (m.groupValues[1].toLongOrNull() ?: 0) * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toLong()
        return YtKeyless.isoDuration(sec)
    }

    const val MEMBERS_TOGGLE = "Pokazuj filmy tylko dla wspierających"
    private val MEMBERS = Regex("BADGE_STYLE_TYPE_MEMBERS_ONLY|BADGE_MEMBERS_ONLY|MEMBERS_ONLY|Tylko dla wspieraj|Dla wspieraj|Members[ -]only|Members first|Tylko dla członków", RegexOption.IGNORE_CASE)
    /** (Po 7.43) Pozycja oznaczona przez YouTube jako dostępna tylko dla wspierających kanał (plakietka w danych kafelka). */
    fun membersOnly(r: JSONObject): Boolean = MEMBERS.containsMatchIn(r.toString())
    private fun hideMembers(r: JSONObject) = !runCatching { Prefs.ytMembersVideos }.getOrDefault(false) && membersOnly(r)

    private fun video(r: JSONObject): YtVideo? {
        if (hideMembers(r)) return null
        val id = r.optString("videoId").ifBlank { return null }
        val title = text(r.optJSONObject("title")).ifBlank { return null }
        val owner = r.optJSONObject("ownerText") ?: r.optJSONObject("longBylineText") ?: r.optJSONObject("shortBylineText")
        val chId = owner?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        val live = r.toString().let { it.contains("BADGE_STYLE_TYPE_LIVE_NOW") || it.contains("\"style\":\"LIVE\"") }
        val dur = if (live) "P0D" else clockToIso(text(r.optJSONObject("lengthText")))
        val avatar = bestThumb(r.optJSONObject("channelThumbnailSupportedRenderers")?.optJSONObject("channelThumbnailWithLinkRenderer")?.optJSONObject("thumbnail"))
        return YtVideo(id, title, text(owner), bestThumb(r.optJSONObject("thumbnail")).ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" }, relativeToIso(text(r.optJSONObject("publishedTimeText"))), dur,
            channelThumb = avatar, channelUrl = if (chId.startsWith("UC")) YtKeyless.channelUrl(chId) else "")
    }

    private fun playlist(r: JSONObject): YtPlaylist? {
        val id = r.optString("playlistId").ifBlank { return null }
        val title = text(r.optJSONObject("title")).ifBlank { return null }
        val thumb = bestThumb(r.optJSONObject("thumbnail")).ifBlank {
            r.optJSONArray("thumbnails")?.optJSONObject(0)?.let(::bestThumb).orEmpty()
        }
        return YtPlaylist(id, title, thumb, r.optString("videoCount").filter { it.isDigit() }.toIntOrNull() ?: -1)
    }

    /** Pierwszy tekst-zegar („12:34”) w poddrzewie (plakietka czasu miniatury nowego formatu). */
    private fun findClock(n: Any?): String? {
        when (n) {
            is String -> if (CLOCK.matches(n.trim())) return n.trim()
            is JSONArray -> for (i in 0 until n.length()) findClock(n.opt(i))?.let { return it }
            is JSONObject -> { val it = n.keys(); while (it.hasNext()) findClock(n.opt(it.next()))?.let { c -> return c } }
        }
        return null
    }

    /** Pierwsza lista `sources` obrazu w poddrzewie. */
    private fun findImage(n: Any?): String {
        when (n) {
            is JSONArray -> for (i in 0 until n.length()) findImage(n.opt(i)).takeIf { it.isNotBlank() }?.let { return it }
            is JSONObject -> {
                if (n.optJSONArray("sources") != null) bestThumb(n).takeIf { it.isNotBlank() }?.let { return it }
                val it = n.keys(); while (it.hasNext()) findImage(n.opt(it.next())).takeIf { s -> s.isNotBlank() }?.let { s -> return s }
            }
        }
        return ""
    }

    private fun lockup(r: JSONObject, videos: MutableMap<String, YtVideo>, lists: MutableMap<String, YtPlaylist>) {
        val id = r.optString("contentId").ifBlank { return }
        val type = r.optString("contentType")
        val meta = r.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
        val title = text(meta?.optJSONObject("title")).ifBlank { return }
        val image = findImage(r.optJSONObject("contentImage"))
        if (type.contains("VIDEO")) {
            if (hideMembers(r)) return
            val rows = meta?.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
            // części metadanych: kanał (pierwsza część niebędąca liczbą wyświetleń ani wiekiem – na stronie kanału brak) i wiek („3 dni temu”)
            val parts = ArrayList<String>()
            if (rows != null) for (i in 0 until rows.length()) rows.optJSONObject(i)?.optJSONArray("metadataParts")?.let { a ->
                for (j in 0 until a.length()) text(a.optJSONObject(j)?.optJSONObject("text")).takeIf { it.isNotBlank() }?.let(parts::add) }
            val published = parts.firstNotNullOfOrNull { relativeToIso(it).ifBlank { null } }.orEmpty()
            val channel = parts.firstOrNull()?.takeIf { relativeToIso(it).isBlank() && !VIEWS.containsMatchIn(it) }.orEmpty()
            val raw = r.optJSONObject("contentImage")?.toString().orEmpty()
            val live = raw.contains("LIVE", false) && findClock(r.optJSONObject("contentImage")) == null
            val dur = if (live) "P0D" else findClock(r.optJSONObject("contentImage"))?.let(::clockToIso).orEmpty()
            videos.putIfAbsent(id, YtVideo(id, title, channel, image.ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" }, published, dur))
        } else if (type.contains("PLAYLIST") || type.contains("ALBUM") || type.contains("PODCAST") || id.startsWith("RD") || id.startsWith("PL")) {
            lists.putIfAbsent(id, YtPlaylist(id, title, image))
        }
    }
}
