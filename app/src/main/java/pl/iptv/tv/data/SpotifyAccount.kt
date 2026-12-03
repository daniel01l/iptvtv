package pl.iptv.tv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject

/**
 * (Po 7.40) Konto Spotify do odczytu prywatnych playlist w STube („＋ Dodaj playlistę”). Oficjalna droga: Spotify Web API,
 * logowanie Authorization Code + PKCE (bez sekretu klienta) z zakresem tylko do odczytu playlist. Wymaga własnego „Client ID”
 * aplikacji z developer.spotify.com (darmowe; adres przekierowania [REDIRECT]) – aplikacja nie zawiera żadnego klucza.
 * Tokeny w szyfrowanym magazynie ([FILE]); token dostępu odświeżany w razie potrzeby. Publiczne playlisty nadal bez konta
 * (strona osadzana – [StubeImport]).
 */
object SpotifyAccount {
    private const val FILE = "spotify_session"
    private const val K_CLIENT = "client"; private const val K_REFRESH = "refresh"; private const val K_ACCESS = "access"; private const val K_EXP = "exp"

    /** Adres przekierowania do wpisania w panelu Spotify (przechwytywany w oknie logowania – nic pod nim nie nasłuchuje). */
    const val REDIRECT = "http://127.0.0.1:8765/spotify-callback"
    const val SCOPES = "playlist-read-private playlist-read-collaborative user-read-recently-played user-library-read"
    const val DASHBOARD = "https://developer.spotify.com/dashboard"
    const val CONNECT = "Połącz konto Spotify"
    const val DISCONNECT = "Odłącz konto Spotify"
    const val NEEDS_ACCOUNT = "Playlista Spotify jest prywatna albo niedostępna bez logowania – połącz konto Spotify, które ma do niej dostęp"
    const val NO_ACCESS = "Połączone konto Spotify nie ma dostępu do tej playlisty"
    const val EXPIRED = "Połączenie ze Spotify wygasło – połącz konto ponownie"

    /** Adresy usług (testy podmieniają). */
    @Volatile var authBase = "https://accounts.spotify.com"
    @Volatile var apiBase = "https://api.spotify.com/v1"

    private var app: Context? = null
    @Volatile private var opened = false
    @Volatile private var sp: SharedPreferences? = null
    private val mem = HashMap<String, String>()
    /** Zmiana stanu konta (ekrany odświeżają wiersze). */
    @Volatile var version = 0; private set

    fun init(ctx: Context) { app = ctx.applicationContext }
    /** Testy: własny magazyn (null = tylko pamięć). */
    fun useStorage(s: SharedPreferences?) { synchronized(this) { sp = s; opened = true; mem.clear() } }

    private fun store(): SharedPreferences? {
        if (opened) return sp
        synchronized(this) {
            if (opened) return sp
            val c = app
            sp = if (c == null) null else runCatching {
                val key = MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
                EncryptedSharedPreferences.create(c, FILE, key, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
            }.onFailure { android.util.Log.w("SpotifyAccount", "Brak szyfrowanego magazynu – konto tylko w pamięci", it) }.getOrNull()
            opened = true
            return sp
        }
    }

    private fun str(k: String): String = store()?.let { runCatching { it.getString(k, "") }.getOrNull() }?.takeIf { it.isNotEmpty() }
        ?: synchronized(this) { mem[k] } ?: ""

    private fun write(values: Map<String, String>) {
        synchronized(this) { values.forEach { (k, v) -> if (v.isEmpty()) mem.remove(k) else mem[k] = v } }
        store()?.let { s -> runCatching { s.edit().apply { values.forEach { (k, v) -> if (v.isEmpty()) remove(k) else putString(k, v) } }.commit() } }
        version++
    }

    var clientId: String
        get() = str(K_CLIENT)
        set(v) { write(mapOf(K_CLIENT to cleanClientId(v))) }
    val connected: Boolean get() = runCatching { clientId.isNotBlank() && str(K_REFRESH).isNotBlank() }.getOrDefault(false)

    /** Client ID z wpisu użytkownika (32 znaki szesnastkowe – także wyłuskany z wklejonego tekstu); pusty – niepoprawny. */
    fun cleanClientId(s: String): String = Regex("[0-9a-fA-F]{32}").find(s.trim())?.value?.lowercase().orEmpty()

    fun clear() { write(mapOf(K_REFRESH to "", K_ACCESS to "", K_EXP to "")) }

    // ---------------- PKCE ----------------

    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    fun newVerifier(): String = b64(ByteArray(48).also { java.security.SecureRandom().nextBytes(it) })
    fun challenge(verifier: String): String = b64(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** Adres strony logowania Spotify. */
    fun authUrl(verifier: String, state: String): String = okhttp3.HttpUrl.Builder().scheme("https").host("x").build().newBuilder()
        .addQueryParameter("client_id", clientId).addQueryParameter("response_type", "code").addQueryParameter("redirect_uri", REDIRECT)
        .addQueryParameter("code_challenge_method", "S256").addQueryParameter("code_challenge", challenge(verifier))
        .addQueryParameter("scope", SCOPES).addQueryParameter("state", state).build().encodedQuery.let { "$authBase/authorize?$it" }

    private val http by lazy { Repository.http.newBuilder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build() }

    private fun tokenCall(form: FormBody): JSONObject {
        val req = Request.Builder().url("$authBase/api/token").post(form).build()
        return try {
            http.newCall(req).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val why = runCatching { JSONObject(body).let { it.optString("error_description").ifBlank { it.optString("error") } } }.getOrDefault("")
                    throw YtException(if (r.code == 400 || r.code == 401) "$EXPIRED${if (why.isNotBlank()) " ($why)" else ""}" else "Spotify: HTTP ${r.code}", if (r.code == 400) 401 else r.code)
                }
                JSONObject(body)
            }
        } catch (e: YtException) { throw e } catch (e: Exception) { throw YtException("Brak połączenia ze Spotify (${e.javaClass.simpleName})") }
    }

    private fun saveTokens(j: JSONObject) {
        val access = j.optString("access_token")
        if (access.isBlank()) throw YtException(EXPIRED, 401)
        val m = HashMap<String, String>()
        m[K_ACCESS] = access; m[K_EXP] = (System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 60) * 1000).toString()
        j.optString("refresh_token").takeIf { it.isNotBlank() }?.let { m[K_REFRESH] = it }
        write(m)
    }

    /** Wymiana kodu z przekierowania na tokeny (koniec logowania). */
    suspend fun exchange(code: String, verifier: String) = withContext(Dispatchers.IO) {
        saveTokens(tokenCall(FormBody.Builder().add("grant_type", "authorization_code").add("code", code).add("redirect_uri", REDIRECT)
            .add("client_id", clientId).add("code_verifier", verifier).build()))
    }

    private fun accessToken(forceRefresh: Boolean = false): String {
        val a = str(K_ACCESS); val exp = str(K_EXP).toLongOrNull() ?: 0
        if (!forceRefresh && a.isNotBlank() && System.currentTimeMillis() < exp) return a
        val refresh = str(K_REFRESH).ifBlank { throw YtException(NEEDS_ACCOUNT, 401) }
        try {
            saveTokens(tokenCall(FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh).add("client_id", clientId).build()))
        } catch (e: YtException) { if (e.http == 401) clear(); throw e }
        return str(K_ACCESS)
    }

    private fun get(url: String): JSONObject? {
        fun once(token: String) = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").build()).execute().use { r -> r.code to r.body?.string().orEmpty() }
        return try {
            var (code, body) = once(accessToken())
            if (code == 401) once(accessToken(forceRefresh = true)).let { code = it.first; body = it.second }
            when {
                code in 200..299 -> JSONObject(body)
                code == 404 || code == 403 || code == 400 -> null
                else -> throw YtException("Spotify: HTTP $code", code)
            }
        } catch (e: YtException) { throw e } catch (e: Exception) { throw YtException("Brak połączenia ze Spotify (${e.javaClass.simpleName})") }
    }

    // ---------------- playlisty ----------------

    /**
     * Utwory z odpowiedzi listy pozycji (playlista: `items[].track` albo `items[].item`; album: `items[]` wprost) i adres
     * następnej strony. Odcinki podcastów i pozycje bez tytułu pominięte. Czysta funkcja.
     */
    fun parseItems(json: JSONObject): Pair<List<StubeImport.Track>, String?> {
        val a = json.optJSONArray("items")
        val out = ArrayList<StubeImport.Track>()
        if (a != null) for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val t = o.optJSONObject("track") ?: o.optJSONObject("item") ?: o
            val name = t.optString("name")
            if (name.isBlank() || t.optString("type") == "episode") continue
            val artists = t.optJSONArray("artists")
            val artist = if (artists == null) "" else (0 until minOf(artists.length(), 2)).mapNotNull { artists.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }.joinToString(", ")
            out.add(StubeImport.Track(artist, name, (t.optLong("duration_ms") / 1000).toInt()))
        }
        return out to json.optString("next").takeIf { it.startsWith("http") }
    }

    /**
     * Nazwa i utwory playlisty / albumu [ref] („playlist/ID”, „album/ID”) czytane jako połączone konto – także playlisty prywatne
     * i wspólne. Brak konta → [YtException] 401 ([NEEDS_ACCOUNT]); konto bez dostępu → [NO_ACCESS].
     */
    suspend fun tracks(ref: String, max: Int = StubeImport.MAX_ITEMS): Pair<String, List<StubeImport.Track>> = withContext(Dispatchers.IO) {
        if (!connected) throw YtException(NEEDS_ACCOUNT, 401)
        val kind = ref.substringBefore('/'); val id = ref.substringAfter('/')
        val out = ArrayList<StubeImport.Track>()
        when (kind) {
            "liked" -> {
                var page: JSONObject? = get("$apiBase/me/tracks?limit=50")
                while (page != null && out.size < max) { val (list, next) = parseItems(page); out.addAll(list); page = next?.let { get(it) } }
                "" to out.take(max)
            }
            "album" -> {
                val head = get("$apiBase/albums/$id") ?: throw YtException(NO_ACCESS, 404)
                val albumArtist = head.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
                var page: JSONObject? = head.optJSONObject("tracks")
                while (page != null && out.size < max) {
                    val (list, next) = parseItems(page)
                    out.addAll(list.map { if (it.artist.isBlank()) it.copy(artist = albumArtist) else it })
                    page = next?.let { get(it) }
                }
                head.optString("name") to out.take(max)
            }
            "playlist" -> {
                val head = get("$apiBase/playlists/$id?fields=name") ?: throw YtException(NO_ACCESS, 404)
                // nowsza ścieżka „items”, starsza „tracks” – zależnie od wersji interfejsu Spotify
                var page: JSONObject? = get("$apiBase/playlists/$id/items?limit=100") ?: get("$apiBase/playlists/$id/tracks?limit=100")
                while (page != null && out.size < max) {
                    val (list, next) = parseItems(page)
                    out.addAll(list)
                    page = next?.let { get(it) }
                }
                head.optString("name") to out.take(max)
            }
            else -> throw YtException(NO_ACCESS, 404)
        }
    }

    // ---------------- (7.45) biblioteka konta, ostatnio słuchane, wyszukiwanie ----------------

    /** Playlista / album na liście: [ref] jak w [tracks] („playlist/ID”, „album/ID”). */
    data class Item(val ref: String, val name: String, val image: String = "", val count: Int = -1)

    private fun image(o: JSONObject?): String = o?.optJSONArray("images")?.optJSONObject(0)?.optString("url").orEmpty()

    /** Playlisty / albumy z tablicy `items` (puste pozycje – usunięte playlisty – pominięte). Czysta funkcja. */
    fun parseLists(a: org.json.JSONArray?, kind: String): List<Item> {
        val out = ArrayList<Item>()
        if (a != null) for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val id = o.optString("id"); val name = o.optString("name")
            if (id.isBlank() || name.isBlank()) continue
            val count = if (kind == "album") o.optInt("total_tracks", -1) else (o.optJSONObject("tracks") ?: o.optJSONObject("items"))?.optInt("total", -1) ?: -1
            out.add(Item("$kind/$id", name, image(o), count))
        }
        return out
    }

    /** Playlisty konta (własne i obserwowane). */
    suspend fun myPlaylists(max: Int = 100): List<Item> = withContext(Dispatchers.IO) {
        if (!connected) throw YtException(NEEDS_ACCOUNT, 401)
        val out = ArrayList<Item>()
        var page: JSONObject? = get("$apiBase/me/playlists?limit=50")
        while (page != null && out.size < max) {
            out.addAll(parseLists(page.optJSONArray("items"), "playlist"))
            page = page.optString("next").takeIf { it.startsWith("http") }?.let { get(it) }
        }
        out.take(max)
    }

    /**
     * Ostatnio słuchane playlisty i albumy (z historii odtwarzania: kontekst utworu), najnowsze pierwsze, bez powtórzeń.
     * Czysta funkcja: album – nazwa i okładka z utworu; playlista – sama referencja (nazwa dociągana w [recent]).
     */
    fun parseRecent(json: JSONObject): List<Item> {
        val a = json.optJSONArray("items") ?: return emptyList()
        val out = LinkedHashMap<String, Item>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val uri = o.optJSONObject("context")?.optString("uri").orEmpty().split(":")
            if (uri.size < 3 || uri[uri.size - 2] !in setOf("playlist", "album")) continue
            val ref = uri[uri.size - 2] + "/" + uri.last()
            if (ref in out) continue
            val album = o.optJSONObject("track")?.optJSONObject("album")
            out[ref] = if (ref.startsWith("album/")) Item(ref, album?.optString("name").orEmpty(), image(album)) else Item(ref, "")
        }
        return out.values.toList()
    }

    /** Ostatnio słuchane playlisty / albumy; null – konto połączone bez zgody na historię (trzeba połączyć ponownie). */
    suspend fun recent(max: Int = 8): List<Item>? = withContext(Dispatchers.IO) {
        if (!connected) throw YtException(NEEDS_ACCOUNT, 401)
        val j = get("$apiBase/me/player/recently-played?limit=50") ?: return@withContext null
        parseRecent(j).take(max).mapNotNull { it0 ->
            if (it0.name.isNotBlank()) it0 else runCatching { get("$apiBase/playlists/${it0.ref.substringAfter('/')}?fields=name,images") }.getOrNull()
                ?.let { h -> it0.copy(name = h.optString("name"), image = image(h)) }?.takeIf { it.name.isNotBlank() }
        }
    }

    /** Wyniki wyszukiwania: playlisty i albumy + utwory. */
    fun parseSearch(json: JSONObject): Pair<List<Item>, List<StubeImport.Track>> {
        val lists = parseLists(json.optJSONObject("playlists")?.optJSONArray("items"), "playlist") + parseLists(json.optJSONObject("albums")?.optJSONArray("items"), "album")
        return lists to (json.optJSONObject("tracks")?.let { parseItems(it).first } ?: emptyList())
    }

    suspend fun search(q: String): Pair<List<Item>, List<StubeImport.Track>> = withContext(Dispatchers.IO) {
        if (!connected) throw YtException(NEEDS_ACCOUNT, 401)
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("x").addQueryParameter("q", q.trim()).addQueryParameter("type", "track,playlist,album")
            .addQueryParameter("limit", "10").build().encodedQuery
        parseSearch(get("$apiBase/search?$url") ?: return@withContext emptyList<Item>() to emptyList())
    }
}
