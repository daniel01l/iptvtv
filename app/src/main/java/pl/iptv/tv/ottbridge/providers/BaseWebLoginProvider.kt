package pl.iptv.tv.ottbridge.providers

import android.net.Uri
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import pl.iptv.tv.data.Repository
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.core.OttRuntime
import pl.iptv.tv.ottbridge.core.OttSession
import pl.iptv.tv.ottbridge.core.OttStreamPayload
import java.util.UUID

/**
 * Wspólna podstawa wtyczek logujących się przez WebView ([pl.iptv.tv.ottbridge.login.OttWebLoginScreen]). Sesja (token,
 * ciasteczka, przechwycone endpointy katalogu / odtwarzania / licencji) jest w [pl.iptv.tv.ottbridge.core.OttSessionVault];
 * ta klasa dokłada do niej generyczne, operatoro-niezależne pobieranie listy kanałów i rozwiązywanie strumienia:
 *
 *  - [fetchChannelList] – GET na przechwycony `channelListEndpoint` z nagłówkami sesji, a z odpowiedzi JSON heurystycznie
 *    wyłuskuje największą tablicę obiektów wyglądających na kanały ([parseChannels]).
 *  - [resolveStream] – podstawia `{id}` w `playbackEndpoint`, GET, a z JSON wyciąga manifest (`.mpd` / `.m3u8`) i adres
 *    licencji ([findStream]); przy DASH + licencji buduje DRM Widevine.
 *
 * Heurystyka działa tam, gdzie portal zwraca czytelny JSON; operatorzy o nietypowym API wymagają własnego nadpisania
 * [fetchChannelList] / [resolveStream]. Brak przechwyconego endpointu albo poświadczeń → [OttException] z `needsLogin`.
 *
 * ZERO REGRESJI: klasa dotyka wyłącznie magazynu OTT i sieci; nie rusza odtwarzacza, listy M3U ani motywów.
 */
abstract class BaseWebLoginProvider : OttProviderPlugin {

    /** Klient HTTP (podmieniany w testach). */
    var client: () -> OkHttpClient = { Repository.http }

    @Volatile private var cache: OttSession? = null

    /** Sesja z magazynu (raz, potem z pamięci); [force] – ponowny odczyt (po zalogowaniu). */
    protected suspend fun session(force: Boolean = false): OttSession {
        if (!force) cache?.let { return it }
        val s = (OttRuntime.vaultOrNull()?.load(providerId) ?: OttSession(providerId)).sanitized()
        cache = s
        return s
    }

    override fun isLoggedIn(): Boolean = cache?.loggedIn == true

    /** Przeczytaj stan logowania z magazynu i zapamiętaj (np. przed pokazaniem statusu w Ustawieniach). */
    suspend fun primeLoginState(): Boolean { session(force = true); return isLoggedIn() }   // isLoggedIn – także nadpisane (Demo)

    /**
     * Domyślnie odświeżenie bez portalowego API nie jest możliwe – trzeba zalogować się ponownie. Operatorzy z własnym
     * mechanizmem (np. wymiana `refresh_token`) nadpisują tę metodę.
     */
    override suspend fun refreshSession(): Boolean = false

    override suspend fun fetchChannelList(): List<OttChannel> {
        guestChannels()?.let { if (it.isNotEmpty()) return it }
        val s = session(force = true)
        if (s.channelListEndpoint.isBlank())
            throw OttException("${displayName}: nie przechwycono adresu listy kanałów – zaloguj się ponownie", needsLogin = !s.hasCredentials)
        val body = getIo(s.channelListEndpoint, s)
        val channels = parseChannels(body)
        if (channels.isEmpty()) throw OttException("${displayName}: nie rozpoznano listy kanałów (nietypowe API portalu)", needsLogin = !s.hasCredentials)
        return channels
    }

    override suspend fun resolveStream(channelId: String): OttStreamPayload {
        val s = session()
        val ep = s.playbackEndpoint
        if (ep.isBlank()) throw OttException("${displayName}: brak adresu odtwarzania – zaloguj się ponownie", needsLogin = !s.hasCredentials)
        val url = ep.replace("{id}", Uri.encode(channelId)).let { if (it == ep && !ep.contains(channelId)) appendId(ep, channelId) else it }
        val body = getIo(url, s)
        val (manifest, license) = findStream(body) ?: throw OttException("${displayName}: nie znaleziono strumienia kanału", needsLogin = false)
        val widevine = manifest.endsWith(".mpd", true) || manifest.contains(".mpd?", true)
        return OttStreamPayload(
            manifestUrl = manifest,
            drmScheme = if (widevine && license != null) androidx.media3.common.C.WIDEVINE_UUID else null,
            licenseUrl = license,
            drmHeaders = drmHeaders(s),
            streamHeaders = streamHeaders(s),
        )
    }

    private fun appendId(ep: String, id: String): String =
        if (ep.endsWith("/")) ep + Uri.encode(id) else "$ep/${Uri.encode(id)}"

    // ------------------------------------------------------------------ HTTP

    /** GET z nagłówkami sesji; 401/403 → [OttException] z kodem (bramka odtwarzacza odświeży sesję i ponowi). */
    /**
     * Zawsze w wątku sieci i z twardym limitem całego zapytania: przechwycony adres bywał strumieniem zdarzeń / długim
     * odpytywaniem – sam limit odczytu (odnawiany przy każdym bajcie) dawał niekończące się „pobieranie listy”.
     */
    private suspend fun getIo(url: String, s: OttSession): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { get(url, s) }

    private fun get(url: String, s: OttSession): String {
        val req = Request.Builder().url(url)
        streamHeaders(s).forEach { (k, v) -> if (v.isNotBlank()) req.header(k, v) }
        req.header("Accept", "application/json, text/plain, */*")
        val http = client().newBuilder()
            .connectTimeout(CONNECT_S, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(READ_S, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(CALL_S, java.util.concurrent.TimeUnit.SECONDS).build()
        val r = try { http.newCall(req.build()).execute() }
            catch (e: java.io.InterruptedIOException) { throw OttException("${displayName}: serwer nie odpowiedział w ${CALL_S} s") }
            catch (e: java.io.IOException) { throw OttException("${displayName}: błąd połączenia (${e.message ?: e.javaClass.simpleName})") }
        r.use {
            if (!it.isSuccessful) throw OttException("${displayName}: HTTP ${it.code}", httpStatus = it.code)
            val type = it.header("Content-Type").orEmpty()
            if (type.contains("event-stream", true))
                throw OttException("${displayName}: przechwycony adres to strumień zdarzeń, nie lista kanałów – zaloguj się ponownie", needsLogin = true)
            val text = try { readLimited(it.body?.byteStream()) }
                catch (e: OttException) { throw e }
                catch (e: java.io.IOException) { throw OttException("${displayName}: serwer nie oddał listy w ${CALL_S} s (${e.message ?: e.javaClass.simpleName})") }
            return text
        }
    }

    private fun readLimited(input: java.io.InputStream?): String {
        if (input == null) return ""
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        input.use { while (true) { val n = it.read(buf); if (n < 0) break; out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw OttException("${displayName}: odpowiedź za duża (> ${MAX_BODY / 1_048_576} MB) – to nie jest lista kanałów") } }
        return out.toString(Charsets.UTF_8.name())
    }

    protected fun streamHeaders(s: OttSession): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        s.capturedHeaders().forEach { (k, v) -> if (v.isNotBlank()) h[k] = v }
        if (s.accessToken.isNotBlank() && h.keys.none { it.equals("Authorization", true) }) h["Authorization"] = s.accessToken
        if (s.cookies.isNotBlank()) h["Cookie"] = s.cookies
        if (h.keys.none { it.equals("User-Agent", true) }) h["User-Agent"] = Repository.userAgent
        return h
    }

    protected fun drmHeaders(s: OttSession): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        if (s.accessToken.isNotBlank()) h["Authorization"] = s.accessToken
        s.capturedHeaders().forEach { (k, v) -> if (k.lowercase() in DRM_HEADER_KEYS && v.isNotBlank()) h[k] = v }
        if (s.cookies.isNotBlank()) h["Cookie"] = s.cookies
        return h
    }

    companion object {
        private const val TAG = "OttBaseProvider"
        const val CONNECT_S = 12L
        @Volatile var READ_S = 15L
        /** Limit całego zapytania (połączenie + odczyt). */
        @Volatile var CALL_S = 25L
        const val MAX_BODY = 12L * 1_048_576
        private val DRM_HEADER_KEYS = setOf("authorization", "x-drm-token", "x-playback-session-id", "x-dt-auth-token", "x-axdrm-message")

        private val NAME_KEYS = listOf("name", "title", "channelName", "displayName", "label", "caption")
        private val ID_KEYS = listOf("id", "channelId", "uid", "guid", "code", "slug", "externalId", "stationId")
        private val LOGO_KEYS = listOf("logo", "logoUrl", "image", "icon", "thumbnail", "poster", "cover", "img")
        private val GROUP_KEYS = listOf("group", "groupTitle", "category", "categoryName", "genre", "section")
        private val EPG_KEYS = listOf("epgId", "epg_id", "tvgId", "tvg_id", "xmltvId", "epg")
        private val MANIFEST_RE = Regex("""https?://[^"'\s]+?\.(?:mpd|m3u8)(?:\?[^"'\s]*)?""", RegexOption.IGNORE_CASE)

        private fun firstString(o: JSONObject, keys: List<String>): String {
            keys.forEach { k -> o.optString(k).takeIf { it.isNotBlank() && it != "null" }?.let { return it } }
            return ""
        }

        /** Zbiera wszystkie tablice JSON z drzewa (do pewnej głębokości). */
        private fun arrays(root: Any?, depth: Int, out: MutableList<JSONArray>) {
            if (depth < 0) return
            when (root) {
                is JSONArray -> {
                    out += root
                    for (i in 0 until root.length()) arrays(root.opt(i), depth - 1, out)
                }
                is JSONObject -> root.keys().forEach { arrays(root.opt(it), depth - 1, out) }
            }
        }

        /** Element wygląda na kanał: ma nazwę i identyfikator (albo nazwę i jakiś adres strumienia / logo). */
        private fun looksLikeChannel(o: JSONObject): Boolean {
            val hasName = NAME_KEYS.any { o.optString(it).isNotBlank() }
            val hasId = ID_KEYS.any { o.optString(it).isNotBlank() }
            return hasName && hasId
        }

        private fun toChannel(o: JSONObject): OttChannel? {
            val name = firstString(o, NAME_KEYS).ifBlank { return null }
            val id = firstString(o, ID_KEYS).ifBlank { return null }
            return OttChannel(id = id, name = name, tvgId = firstString(o, EPG_KEYS),
                logoUrl = firstString(o, LOGO_KEYS), groupTitle = firstString(o, GROUP_KEYS), epgId = firstString(o, EPG_KEYS))
        }

        /** Największa tablica obiektów-kanałów z odpowiedzi JSON (heurystyka – portal o typowym API). */
        fun parseChannels(json: String): List<OttChannel> {
            val root = runCatching { val t = json.trim(); if (t.startsWith("[")) JSONArray(t) else JSONObject(t) }.getOrNull() ?: return emptyList()
            val all = ArrayList<JSONArray>()
            arrays(root, depth = 6, out = all)
            var best: List<OttChannel> = emptyList()
            for (arr in all) {
                val list = ArrayList<OttChannel>()
                val seen = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!looksLikeChannel(o)) { list.clear(); break }      // niejednorodna tablica – to nie lista kanałów
                    toChannel(o)?.let { if (seen.add(it.id)) list += it }
                }
                if (list.size > best.size) best = list
            }
            return best
        }

        /** (manifest, licenseUrl?) z odpowiedzi JSON odtwarzania. */
        fun findStream(json: String): Pair<String, String?>? {
            val manifest = MANIFEST_RE.find(json)?.value ?: return null
            val o = runCatching { JSONObject(json.trim()) }.getOrNull()
            val license = o?.let { licenseFrom(it, 6) }
                ?: Regex("""https?://[^"'\s]+?(?:license|licence|widevine|/wv|drm)[^"'\s]*""", RegexOption.IGNORE_CASE)
                    .find(json)?.value?.takeIf { it != manifest }
            return manifest to license
        }

        private val LICENSE_KEYS = listOf("licenseUrl", "licenseServerUrl", "laUrl", "widevineLicenseUrl", "drmLicenseUrl", "licenseServer", "wvLicenseUrl")
        private fun licenseFrom(o: JSONObject, depth: Int): String? {
            LICENSE_KEYS.forEach { k -> o.optString(k).takeIf { it.startsWith("http") }?.let { return it } }
            if (depth <= 0) return null
            o.keys().forEach { k ->
                o.optJSONObject(k)?.let { licenseFrom(it, depth - 1)?.let { v -> return v } }
                o.optJSONArray(k)?.let { arr -> for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { licenseFrom(it, depth - 1)?.let { v -> return v } } }
            }
            return null
        }

        /** Stabilny identyfikator kanału z nazwy (gdy portal nie daje własnego id). */
        fun idFromName(name: String): String = "n" + UUID.nameUUIDFromBytes(name.lowercase().trim().toByteArray()).toString().take(12)
    }
}
