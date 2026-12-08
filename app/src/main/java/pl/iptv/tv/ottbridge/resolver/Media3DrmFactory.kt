package pl.iptv.tv.ottbridge.resolver

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import pl.iptv.tv.ottbridge.core.OttStreamPayload

/**
 * Buduje źródło Media3 dla strumienia OTT: [MediaItem] z manifestem i (gdy jest) konfiguracją DRM Widevine
 * ([C.WIDEVINE_UUID], `licenseUrl`, `drmHeaders`, `multiSession = true`) oraz `DataSource.Factory` na
 * [DefaultHttpDataSource] z wstrzykniętymi nagłówkami strumienia (`User-Agent`, `Referer`, `Cookie`…).
 *
 * Dotyczy wyłącznie adresów `iptv-ott://` – zwykłe strumienie idą dotychczasową ścieżką [pl.iptv.tv.ui.Playback.mediaSource].
 */
object Media3DrmFactory {

    fun mimeType(manifestUrl: String): String? {
        val u = manifestUrl.substringBefore('?').substringBefore('#').lowercase()
        return when {
            u.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            u.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            u.endsWith(".ism") || u.contains("/manifest") -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    fun mediaItem(payload: OttStreamPayload): MediaItem {
        val b = MediaItem.Builder().setUri(payload.manifestUrl)
        mimeType(payload.manifestUrl)?.let { b.setMimeType(it) }
        if (payload.hasDrm) {
            val scheme = payload.drmScheme ?: C.WIDEVINE_UUID
            b.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(scheme)
                    .setLicenseUri(payload.licenseUrl)
                    .setLicenseRequestHeaders(payload.drmHeaders)
                    .setMultiSession(true)
                    .setForceDefaultLicenseUri(true)
                    .build()
            )
        }
        return b.build()
    }

    /** `User-Agent` wyjęty z nagłówków (klucz bez względu na wielkość liter); reszta trafia jako nagłówki domyślne. */
    fun dataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        val rest = headers.filterKeys { !it.equals("User-Agent", true) }
        return DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setKeepPostFor302Redirects(true)
            .apply { if (!ua.isNullOrBlank()) setUserAgent(ua) }
            .setDefaultRequestProperties(rest)
    }

    fun mediaSource(c: Context, payload: OttStreamPayload): MediaSource {
        val item = mediaItem(payload)
        val factory = DefaultMediaSourceFactory(c.applicationContext)
            .setDataSourceFactory(dataSourceFactory(payload.streamHeaders))
        return factory.createMediaSource(item)
    }
}
