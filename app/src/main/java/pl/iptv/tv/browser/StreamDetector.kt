package pl.iptv.tv.browser

import android.net.Uri
import android.webkit.CookieManager
import pl.iptv.tv.data.StremioStream

/** Wykryty strumień wideo strony z nagłówkami potrzebnymi do odtworzenia poza WebView. */
data class DetectedStream(
    val url: String, val mime: String, val userAgent: String, val referer: String, val cookie: String,
    val pageUrl: String, val pageTitle: String, val at: Long = System.currentTimeMillis(),
) {
    val manifest get() = mime == MIME_HLS || mime == MIME_DASH

    /** Nagłówki dla odtwarzacza (puste pomijane); ciasteczka czytane na nowo – mogły się zmienić po wykryciu. */
    fun headers(): Map<String, String> = buildMap {
        if (userAgent.isNotBlank()) put("User-Agent", userAgent)
        if (referer.isNotBlank()) {
            put("Referer", referer)
            runCatching { Uri.parse(referer).let { u -> if (u.scheme != null && u.host != null) put("Origin", "${u.scheme}://${u.host}") } }
        }
        val c = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty().ifBlank { cookie }
        if (c.isNotBlank()) put("Cookie", c)
    }

    fun toStremio(): StremioStream = StremioStream("Przeglądarka", "", BrowserStore.hostOf(pageUrl).ifBlank { BrowserStore.hostOf(url) },
        pageTitle, "", url = url, headers = headers())

    companion object {
        const val MIME_HLS = "application/vnd.apple.mpegurl"
        const val MIME_DASH = "application/dash+xml"
        const val MIME_MP4 = "video/mp4"
    }
}

/**
 * (po 7.46, przeglądarka – etap 3) Wykrywanie strumieni wideo w zapytaniach strony ([TvWebViewClient.shouldInterceptRequest],
 * wątek sieci WebView – bez zapytań sieciowych, tylko adres i nagłówki zapytania):
 * - rozpoznanie: rozszerzenie ścieżki `.m3u8` / `.mpd` / `.mp4`, parametry adresu wskazujące format (`format=m3u8`, `mime=application/x-mpegURL`,
 *   `type=dash`…) oraz nagłówek `Accept` z `application/vnd.apple.mpegurl` / `application/dash+xml` (odtwarzacze HLS / DASH tak pytają);
 *   typ odpowiedzi (`Content-Type`) nie jest znany w chwili zapytania – adres bez żadnej z tych wskazówek nie zostanie rozpoznany;
 * - wybór na stronę: pierwszy manifest HLS / DASH (zwykle lista główna – kolejne `.m3u8` to warianty jakości) ma pierwszeństwo przed `.mp4`;
 *   segmenty (`.ts`, `.m4s`, `.aac`…) i domeny reklam ([AdBlocker]) pomijane; nowa strona (główna ramka) – [reset].
 */
class StreamDetector {
    @Volatile var last: DetectedStream? = null; private set
    @Volatile var count = 0; private set

    fun reset() { last = null; count = 0 }

    /** Sprawdza zapytanie; true – zapamiętany nowy strumień. */
    fun inspect(url: Uri, accept: String?, ua: String, referer: String?, pageUrl: String, pageTitle: String): Boolean {
        val mime = kindOf(url, accept) ?: return false
        if (AdBlocker.isAd(url.host)) return false
        count++
        val cur = last
        if (cur != null && (cur.manifest || mime == DetectedStream.MIME_MP4)) return false   // manifest już jest / kolejne mp4 – zostaje pierwszy
        val u = url.toString()
        val cookie = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull().orEmpty()
        last = DetectedStream(u, mime, ua, referer?.takeIf { it.isNotBlank() } ?: pageUrl, cookie, pageUrl, pageTitle)
        return true
    }

    companion object {
        private val SEGMENTS = setOf("ts", "m4s", "aac", "m4a", "mp3", "vtt", "webvtt", "key", "jpg", "png", "webp", "js", "css")
        private val HLS_HINT = Regex("(^|[=/._-])(m3u8|hls|x-mpegurl|vnd\\.apple\\.mpegurl)($|[&?/._-])", RegexOption.IGNORE_CASE)
        private val DASH_HINT = Regex("(^|[=/._-])(mpd|dash\\+xml)($|[&?/._-])", RegexOption.IGNORE_CASE)

        /** Typ strumienia z adresu / nagłówka Accept; null – nie wideo (testy). */
        fun kindOf(url: Uri, accept: String?): String? {
            val s = url.scheme?.lowercase(); if (s != "http" && s != "https") return null
            val path = url.path.orEmpty().lowercase()
            val ext = path.substringAfterLast('/').substringAfterLast('.', "")
            when (ext) {
                "m3u8" -> return DetectedStream.MIME_HLS
                "mpd" -> return DetectedStream.MIME_DASH
                "mp4", "m4v" -> return DetectedStream.MIME_MP4
            }
            if (ext in SEGMENTS) return null
            val a = accept.orEmpty().lowercase()
            if ("mpegurl" in a) return DetectedStream.MIME_HLS
            if ("dash+xml" in a) return DetectedStream.MIME_DASH
            val q = runCatching { url.encodedQuery?.let { Uri.decode(it) } }.getOrNull().orEmpty()
            if (q.isNotEmpty()) {
                if (Regex("(format|type|mime|ext|output|protocol)=", RegexOption.IGNORE_CASE).containsMatchIn(q)) {
                    if (HLS_HINT.containsMatchIn(q)) return DetectedStream.MIME_HLS
                    if (DASH_HINT.containsMatchIn(q)) return DetectedStream.MIME_DASH
                }
            }
            return null
        }
    }
}
