package pl.iptv.tv.ottbridge.providers

import androidx.media3.common.C
import pl.iptv.tv.ottbridge.core.OttCategory
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttStreamPayload

/**
 * Wtyczka testowa (MPEG-DASH / Widevine) do sprawdzenia bramki `iptv-ott://`, DRM i wstrzykiwania nagłówków bez
 * konta operatora. Kanały i strumienie są publicznymi materiałami testowymi (Axinom, Apple) – nie wymagają logowania:
 *  - „Demo Widevine 1080p” – DASH z Widevine (publiczny token testowy Axinom w nagłówku licencji),
 *  - „Demo HLS (bez DRM)” – czysty strumień HLS Apple.
 *
 * Dzięki niej cały łańcuch (eksport listy `.m3u`, Smart Merge, kafelek na Start, bramka odtwarzacza, licencja Widevine)
 * da się zweryfikować na dowolnym urządzeniu.
 */
class DemoWidevineProvider : BaseWebLoginProvider() {
    override val providerId = ID
    override val displayName = "Demo (Widevine test)"
    override val brandColorHex = "#5B21B6"
    override val logoAssetOrUrl = ""
    override val logoText = "DEMO"
    override val category = OttCategory.VOD
    override val loginUrl = "https://example.com/"

    override fun isLoggedIn() = true   // materiały publiczne – zawsze „gotowe”

    override suspend fun fetchChannelList(): List<OttChannel> = listOf(
        OttChannel(id = "wv1080", name = "Demo Widevine 1080p", groupTitle = displayName),
        OttChannel(id = "hlsclear", name = "Demo HLS (bez DRM)", groupTitle = displayName),
    )

    override suspend fun resolveStream(channelId: String): OttStreamPayload = when (channelId) {
        "wv1080" -> OttStreamPayload(
            manifestUrl = "https://media.axprod.net/TestVectors/v7-MultiDRM-SingleKey/Manifest_1080p.mpd",
            drmScheme = C.WIDEVINE_UUID,
            licenseUrl = "https://drm-widevine-licensing.axtest.net/AcquireLicense",
            drmHeaders = mapOf("X-AxDRM-Message" to AX_TOKEN),
            streamHeaders = mapOf("User-Agent" to "D-iptv/OTT"),
        )
        "hlsclear" -> OttStreamPayload(
            manifestUrl = "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/bipbop_4x3_variant.m3u8",
            streamHeaders = mapOf("User-Agent" to "D-iptv/OTT"),
        )
        else -> throw OttException("$displayName: nieznany kanał $channelId")
    }

    companion object {
        const val ID = "demowv"
        /** Publiczny token testowy Axinom (ten sam co w przykładach ExoPlayer). */
        private const val AX_TOKEN =
            "eyJ0eXAiOiJKV1QiLCJhbGciOiJIUzI1NiJ9.eyJ2ZXJzaW9uIjoxLCJjb21fa2V5X2lkIjoiYjMzNjRlYjUtNTFmNi00YWUzLThjOTgtMzNjZWQ1ZTMxYzc4IiwibWVzc2FnZSI6eyJ0eXBlIjoiZW50aXRsZW1lbnRfbWVzc2FnZSIsImtleXMiOlt7ImlkIjoiOWViNDA1MGQtZTQ0Yi00ODAyLTkzMmUtMjdkNzUwODNlMjY2IiwiZW5jcnlwdGVkX2tleSI6ImxLM09qSExZVzI0Y3Iya3RSNzRmbnc9PSJ9XX19.4lWwW46k-oWcah8oN18LPj5OLS5ZU-_AQv7fe0JhNjA"
    }
}
