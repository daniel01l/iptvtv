package pl.iptv.tv.ottbridge.login

import android.webkit.JavascriptInterface
import org.json.JSONObject
import pl.iptv.tv.ottbridge.core.OttSession

/**
 * Przechwytywanie sesji operatora z zapytań strony logowania.
 *
 * `shouldInterceptRequest` w WebView nie widzi nagłówka `Authorization` z `fetch()` / `XHR` ani treści `POST`, dlatego strona
 * dostaje wstrzyknięty skrypt ([JS]) obejmujący `window.fetch` i `XMLHttpRequest`; każde zapytanie zgłasza mostkowi
 * [Bridge] ([JavascriptInterface]). Z tego budowane są: token autoryzacyjny, prawdziwe endpointy katalogu kanałów,
 * manifestów `.mpd` / `.m3u8` i licencji Widevine oraz zestaw nagłówków API.
 *
 * Mostek wywoływany jest z wątku JS (nie główny) – [note] jedynie uzupełnia [current] (z synchronizacją); zapis do
 * [pl.iptv.tv.ottbridge.core.OttSessionVault] robi ekran (na IO). Klasyfikacja ([classify]) jest czysta – testy bez WebView.
 */
class OttSessionCapture(private val providerId: String) {

    enum class Kind { CHANNELS, PLAYBACK, LICENSE, AUTH, OTHER }

    @Volatile var cookies: String = ""
    private var accessToken = ""
    private var refreshToken = ""
    private var channelsEp = ""
    private var playbackEp = ""
    private var licenseEp = ""
    private val headers = LinkedHashMap<String, String>()
    private val lock = Any()

    /** Ile zapytań przyjęto (testy / wskaźnik na ekranie). */
    @Volatile var requests = 0; private set
    /** Adres bieżącej strony – baza dla adresów względnych z `fetch` / XHR (ustawia ekran logowania). */
    @Volatile var pageUrl: String = ""
    /** Widziano wysłanie formularza logowania (POST na adres logowania / z hasłem w treści). */
    @Volatile var loginSeen = false; private set

    /**
     * Czy zebrano sesję po faktycznym zalogowaniu: wysłane logowanie + token albo ciasteczka + bezwzględny endpoint katalogu
     * lub odtwarzania. Dawniej wystarczały ciasteczka strony i dowolny adres z „live” / „program” w nazwie – ekran kończył
     * „logowanie” sam po 2 s, zanim użytkownik cokolwiek wpisał (fałszywe „Zalogowano”, adres `/_next/…` bez schematu).
     */
    val usable: Boolean get() = synchronized(lock) {
        loginSeen && (accessToken.isNotEmpty() || cookies.isNotEmpty()) && (channelsEp.isNotEmpty() || playbackEp.isNotEmpty())
    }

    fun snapshot(deviceId: String): OttSession = synchronized(lock) {
        OttSession(providerId, accessToken = accessToken, refreshToken = refreshToken, deviceId = deviceId, cookies = cookies,
            channelListEndpoint = channelsEp, playbackEndpoint = playbackEp, licenseEndpoint = licenseEp)
            .withCapturedHeaders(headers)
    }

    /** Scala przechwycone wartości z dotychczasową sesją (zachowuje to, czego ta tura nie złapała). */
    fun mergeInto(base: OttSession): OttSession = synchronized(lock) {
        val h = LinkedHashMap(base.capturedHeaders()); h.putAll(headers)
        base.copy(
            accessToken = accessToken.ifEmpty { base.accessToken },
            refreshToken = refreshToken.ifEmpty { base.refreshToken },
            cookies = cookies.ifEmpty { base.cookies },
            channelListEndpoint = channelsEp.ifEmpty { base.sanitized().channelListEndpoint },
            playbackEndpoint = playbackEp.ifEmpty { base.sanitized().playbackEndpoint },
            licenseEndpoint = licenseEp.ifEmpty { base.sanitized().licenseEndpoint },
        ).withCapturedHeaders(h)
    }

    /** Zgłoszenie zapytania (z [Bridge] albo z `shouldInterceptRequest` dla zasobów `.mpd` / licencji). */
    fun note(method: String, rawUrl: String, headersJson: String?, body: String?) {
        if (rawUrl.isBlank() || rawUrl.startsWith("data:") || rawUrl.startsWith("blob:")) return
        val url = absolute(rawUrl, pageUrl) ?: return
        requests++
        val hdr = parseHeaders(headersJson)
        if (isLoginSubmit(method, url, body)) loginSeen = true
        if (isStatic(url)) return
        synchronized(lock) {
            authFrom(hdr, body)?.let { (t, r) -> if (t.isNotEmpty()) accessToken = t; if (!r.isNullOrEmpty()) refreshToken = r }
            rememberApiHeaders(hdr)
            when (classify(method, url, hdr, body)) {
                Kind.CHANNELS -> if (channelsEp.isEmpty()) channelsEp = template(url)
                Kind.PLAYBACK -> if (playbackEp.isEmpty()) playbackEp = template(url)
                Kind.LICENSE -> if (licenseEp.isEmpty()) licenseEp = url.substringBefore('#')
                else -> {}
            }
        }
    }

    private fun authFrom(hdr: Map<String, String>, body: String?): Pair<String, String?>? {
        hdr.entries.firstOrNull { it.key.equals("authorization", true) }?.value?.takeIf { it.isNotBlank() }?.let { return it to null }
        hdr.entries.firstOrNull { it.key.equals("x-access-token", true) || it.key.equals("x-auth-token", true) }?.value
            ?.takeIf { it.isNotBlank() }?.let { return it to null }
        return tokensFromJson(body)
    }

    private fun rememberApiHeaders(hdr: Map<String, String>) {
        hdr.forEach { (k, v) -> if (k.lowercase() in API_HEADERS && v.isNotBlank() && v.length <= 512) headers[k] = v }
    }

    companion object {
        /** Adres bezwzględny http(s) (względny – wobec [base]); null – inny schemat albo nie da się złożyć. */
        fun absolute(url: String, base: String): String? {
            val u = url.trim()
            if (u.startsWith("http://", true) || u.startsWith("https://", true)) return u
            if (base.isBlank()) return null
            return runCatching { java.net.URI(base).resolve(u).toString() }.getOrNull()
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        }

        private val STATIC_EXT = Regex("\\.(js|mjs|css|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|map|mp3|html?)(\\?|#|$)", RegexOption.IGNORE_CASE)
        private val STATIC_PATHS = listOf("/_next/static", "/_next/data", "/_next/image", "/static/", "/assets/", "/fonts/", "/images/")
        private val TRACKERS = listOf("google-analytics", "googletagmanager", "doubleclick", "facebook.", "hotjar", "gemius", "cookiebot",
            "onetrust", "cookielaw", "sentry", "newrelic", "nr-data", "adform", "criteo", "tiktok", "scorecardresearch", "chartbeat")

        /** Zasoby strony (skrypty, obrazy, dane stron Next.js) i analityka – nigdy nie są API katalogu ani odtwarzania. */
        fun isStatic(url: String): Boolean {
            val u = url.lowercase()
            if (TRACKERS.any { u.contains(it) }) return true
            if (STATIC_PATHS.any { u.contains(it) }) return true
            val path = u.substringBefore('?').substringBefore('#')
            return STATIC_EXT.containsMatchIn(path) && !path.endsWith(".m3u8") && !path.endsWith(".mpd")
        }

        private val LOGIN_HINTS = listOf("login", "signin", "sign-in", "sign_in", "authenticate", "/auth", "oauth", "/token", "sso",
            "session", "logowanie", "account", "credentials", "password")

        /** POST formularza logowania: adres logowania albo hasło w treści. */
        fun isLoginSubmit(method: String, url: String, body: String?): Boolean {
            if (!method.equals("POST", true) && !method.equals("PUT", true)) return false
            val u = url.lowercase(); val b = body?.lowercase().orEmpty()
            return LOGIN_HINTS.any { u.contains(it) } || b.contains("password") || b.contains("haslo") || b.contains("\"pass\"")
        }

        /** Nagłówki API warte zapamiętania do późniejszych zapytań (poza Authorization/Cookie – te są osobno). */
        private val API_HEADERS = setOf("authorization", "x-access-token", "x-auth-token", "x-api-key", "x-device-id",
            "x-client-id", "x-client-version", "x-session-id", "x-user-agent", "user-agent", "x-forwarded-for", "x-platform",
            "x-tenant", "x-profile-id", "referer", "origin", "x-drm-token", "x-playback-session-id")

        private val CHANNEL_HINTS = listOf("channel", "channels", "lineup", "linear", "epg", "guide", "catalog", "live",
            "stations", "programme", "program", "playlist", "content/live", "tv/channels", "grid")
        private val PLAYBACK_HINTS = listOf(".mpd", ".m3u8", "manifest", "/playback", "/play", "/stream", "getstream",
            "/dash", "/hls", "mpd?", "m3u8?", "/media", "entitlement")
        private val LICENSE_HINTS = listOf("license", "licence", "widevine", "/wv", "getlicense", "drm/license", "/drm",
            "playready", " /ck", "certificate", "proxy/license")

        /** Rodzaj zapytania po adresie, treści i nagłówkach (czysta funkcja – testowalna). */
        fun classify(method: String, url: String, hdr: Map<String, String> = emptyMap(), body: String? = null): Kind {
            val u = url.lowercase()
            val ct = (hdr.entries.firstOrNull { it.key.equals("content-type", true) }?.value ?: "").lowercase()
            if (LICENSE_HINTS.any { u.contains(it.trim()) }) return Kind.LICENSE
            // POST binarny bez wskazówki w adresie – prawdopodobnie licencja DRM (challenge Widevine)
            if (method.equals("POST", true) && (ct.contains("octet-stream") || ct.isEmpty() && bodyLooksBinary(body)) &&
                PLAYBACK_HINTS.none { u.contains(it) }) return Kind.LICENSE
            if (PLAYBACK_HINTS.any { u.contains(it) }) return Kind.PLAYBACK
            if (CHANNEL_HINTS.any { u.contains(it) }) return Kind.CHANNELS
            if (hdr.keys.any { it.equals("authorization", true) }) return Kind.AUTH
            return Kind.OTHER
        }

        private fun bodyLooksBinary(body: String?): Boolean {
            val b = body ?: return false
            if (b.length < 8) return false
            return b.take(64).count { it.code < 32 && it != '\n' && it != '\r' && it != '\t' } > 2
        }

        /** Token/refresh z treści JSON (access_token, token, jwt, authToken…). */
        fun tokensFromJson(body: String?): Pair<String, String?>? {
            val b = body?.trim() ?: return null
            if (!b.startsWith("{")) return null
            val o = runCatching { JSONObject(b) }.getOrNull() ?: return null
            fun find(keys: List<String>, node: JSONObject, depth: Int, min: Int): String? {
                keys.forEach { k -> node.optString(k).takeIf { it.isNotBlank() && it.length in min..4096 }?.let { return it } }
                if (depth <= 0) return null
                node.keys().forEach { key -> node.optJSONObject(key)?.let { find(keys, it, depth - 1, min)?.let { v -> return v } } }
                return null
            }
            val access = find(listOf("access_token", "accessToken", "token", "jwt", "id_token", "authToken", "sessionToken"), o, 3, 8)
                ?: return null
            val refresh = find(listOf("refresh_token", "refreshToken"), o, 3, 3)
            return (if (access.startsWith("Bearer", true)) access else "Bearer $access") to refresh
        }

        /** Endpoint jako szablon: identyfikatory w ścieżce → `{id}`, zapytanie usunięte (do podstawień w kolejnych etapach). */
        fun template(url: String): String {
            val base = url.substringBefore('?').substringBefore('#')
            val out = base.split('/').joinToString("/") { seg ->
                when {
                    seg.isEmpty() || seg.contains(':') || seg.contains('.') && seg.indexOf('.') == 0 -> seg
                    seg.length >= 6 && seg.any(Char::isDigit) && seg.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
                        seg.count(Char::isDigit) >= 3 -> "{id}"
                    else -> seg
                }
            }
            return out
        }

        private fun parseHeaders(json: String?): Map<String, String> {
            if (json.isNullOrBlank()) return emptyMap()
            return runCatching {
                val o = JSONObject(json)
                o.keys().asSequence().associateWith { o.optString(it) }
            }.getOrDefault(emptyMap())
        }

        /**
         * Skrypt wstrzykiwany na początku każdej strony logowania: obejmuje `fetch` i `XMLHttpRequest`, przekazuje do mostka
         * [Bridge] metodę, adres, nagłówki i (skróconą) treść żądania. [name] – nazwa mostka w `window`.
         */
        fun js(name: String): String = """
            (function(){
              if(window.__ott_hooked)return; window.__ott_hooked=true;
              var B=window.$name; if(!B)return;
              var MAX=20000;
              function hj(h){try{var o={};if(!h)return'{}';
                if(h.forEach){h.forEach(function(v,k){o[k]=v});}
                else if(typeof h==='object'){for(var k in h){if(h.hasOwnProperty(k))o[k]=h[k];}}
                return JSON.stringify(o);}catch(e){return'{}';}}
              function abs(u){try{return new URL(u,location.href).href;}catch(e){return u;}}
              function send(m,u,h,b){try{var s=(typeof b==='string')?b:'';if(s.length>MAX)s=s.substring(0,MAX);B.onRequest(m||'GET',abs(u||''),h,s);}catch(e){}}
              var of=window.fetch;
              if(of)window.fetch=function(i,init){try{var u=(typeof i==='string')?i:(i&&i.url)||'';var m=(init&&init.method)||(i&&i.method)||'GET';
                var h=(init&&init.headers)||(i&&i.headers);var b=(init&&init.body);send(m,u,hj(h),b);}catch(e){}return of.apply(this,arguments);};
              var OX=window.XMLHttpRequest;
              if(OX){var op=OX.prototype.open,sd=OX.prototype.send,sh=OX.prototype.setRequestHeader;
                OX.prototype.open=function(m,u){this.__m=m;this.__u=u;this.__h={};return op.apply(this,arguments);};
                OX.prototype.setRequestHeader=function(k,v){try{this.__h[k]=v;}catch(e){}return sh.apply(this,arguments);};
                OX.prototype.send=function(b){try{send(this.__m,this.__u,JSON.stringify(this.__h||{}),b);}catch(e){}return sd.apply(this,arguments);};}
            })();
        """.trimIndent()
    }

    /** Mostek JS → Kotlin. Metody wołane z wątku JS. */
    inner class Bridge {
        @JavascriptInterface
        fun onRequest(method: String?, url: String?, headersJson: String?, body: String?) {
            runCatching { note(method ?: "GET", url ?: "", headersJson, body) }
        }
    }

    fun bridge() = Bridge()
}
