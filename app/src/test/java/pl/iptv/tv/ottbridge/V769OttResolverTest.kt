package pl.iptv.tv.ottbridge

import androidx.media3.common.C
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.core.OttStreamPayload
import pl.iptv.tv.ottbridge.export.OttM3uExporter
import pl.iptv.tv.ottbridge.resolver.Media3DrmFactory
import pl.iptv.tv.ottbridge.resolver.OttPlaybackInterceptor
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V769OttResolverTest {

    @Before fun setUp() { OttPluginRegistry.resetForTest(); OttPlaybackInterceptor.resetForTest() }
    @After fun tearDown() { OttPluginRegistry.resetForTest(); OttPlaybackInterceptor.resetForTest() }

    private class FakePlugin(
        override val providerId: String = "op",
        private val onResolve: (Int) -> OttStreamPayload,
        private val refreshOk: Boolean = true,
    ) : OttProviderPlugin {
        override val displayName = "Operator"
        override val brandColorHex = "#112233"
        override val logoAssetOrUrl = ""
        override val loginUrl = "https://op.test/login"
        var resolveCalls = 0; var refreshCalls = 0
        override fun isLoggedIn() = true
        override suspend fun refreshSession(): Boolean { refreshCalls++; return refreshOk }
        override suspend fun fetchChannelList() = listOf(OttChannel("c1", "Kanał 1"))
        override suspend fun resolveStream(channelId: String): OttStreamPayload { resolveCalls++; return onResolve(resolveCalls) }
    }

    private fun register(p: FakePlugin) = OttPluginRegistry.register(p.providerId, p.displayName) { p }

    // ---------- gate ----------

    @Test fun gateOnlyMatchesOttScheme() {
        assertTrue(OttPlaybackInterceptor.isOtt("iptv-ott://op/c1"))
        assertFalse(OttPlaybackInterceptor.isOtt("http://host/stream.m3u8"))
        assertFalse(OttPlaybackInterceptor.isOtt("udp://@239.0.0.1:1234"))
        assertFalse(OttPlaybackInterceptor.isOtt("/sdcard/a.ts"))
        assertFalse(OttPlaybackInterceptor.isOtt(null))
    }

    // ---------- resolve ----------

    @Test fun resolveReturnsPayloadForLoggedInPlugin() = runBlocking {
        val p = FakePlugin(onResolve = { OttStreamPayload("https://cdn/op/c1.mpd") })
        register(p)
        val out = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("op", "c1"))
        assertTrue(out is OttPlaybackInterceptor.Outcome.Stream)
        assertEquals("https://cdn/op/c1.mpd", (out as OttPlaybackInterceptor.Outcome.Stream).payload.manifestUrl)
        assertEquals(1, p.resolveCalls); assertEquals(0, p.refreshCalls)
    }

    @Test fun http401RefreshesSessionAndRetriesOnce() = runBlocking {
        val p = FakePlugin(onResolve = { n -> if (n == 1) throw OttException("401", httpStatus = 401) else OttStreamPayload("https://cdn/ok.mpd") })
        register(p)
        val out = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("op", "c1"))
        assertTrue(out is OttPlaybackInterceptor.Outcome.Stream)
        assertEquals(2, p.resolveCalls); assertEquals(1, p.refreshCalls)
        assertEquals(1, OttPlaybackInterceptor.refreshes); assertEquals(1, OttPlaybackInterceptor.retries)
    }

    @Test fun authFailsAfterRefreshShowsLoginMessage() = runBlocking {
        val p = FakePlugin(onResolve = { throw OttException("401", httpStatus = 401) })
        register(p)
        val out = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("op", "c1")) as OttPlaybackInterceptor.Outcome.Error
        assertEquals(OttPlaybackInterceptor.MSG_SESSION_EXPIRED, out.message)
        assertTrue(out.needsLogin)
        assertEquals(2, p.resolveCalls); assertEquals(1, p.refreshCalls)   // raz odświeżenie + jedno ponowienie
    }

    @Test fun refreshNotPossibleRetriesOnlyOnce() = runBlocking {
        val p = FakePlugin(onResolve = { throw OttException("403", httpStatus = 403) }, refreshOk = false)
        register(p)
        val out = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("op", "c1")) as OttPlaybackInterceptor.Outcome.Error
        assertTrue(out.needsLogin)
        assertEquals(1, p.resolveCalls)             // odświeżenie się nie powiodło → bez ponowienia resolve
        assertEquals(1, p.refreshCalls)
    }

    @Test fun concurrencyLimitShownWithoutLoginHint() = runBlocking {
        val p = FakePlugin(onResolve = { throw OttException("too many devices", httpStatus = 403, concurrencyLimit = true) })
        register(p)
        val out = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("op", "c1")) as OttPlaybackInterceptor.Outcome.Error
        assertEquals(OttPlaybackInterceptor.MSG_CONCURRENCY, out.message)
        assertFalse(out.needsLogin)
    }

    @Test fun unknownPluginAndBadUri() = runBlocking {
        val bad = OttPlaybackInterceptor.resolve("iptv-ott://") as OttPlaybackInterceptor.Outcome.Error
        assertEquals(OttPlaybackInterceptor.MSG_BAD_URI, bad.message)
        val noPlugin = OttPlaybackInterceptor.resolve(OttM3uExporter.uri("nieznany", "c1")) as OttPlaybackInterceptor.Outcome.Error
        assertEquals(OttPlaybackInterceptor.MSG_NO_PLUGIN, noPlugin.message)
    }

    // ---------- DRM / MediaItem ----------

    @Test fun mediaItemCarriesWidevineDrmAndHeaders() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        val payload = OttStreamPayload("https://cdn/live.mpd", drmScheme = C.WIDEVINE_UUID, licenseUrl = "https://lic/wv",
            drmHeaders = mapOf("X-Drm" to "t"), streamHeaders = mapOf("User-Agent" to "UA", "Referer" to "https://op", "Cookie" to "s=1"))
        val item = Media3DrmFactory.mediaItem(payload)
        val drm = item.localConfiguration!!.drmConfiguration!!
        assertEquals(C.WIDEVINE_UUID, drm.scheme)
        assertEquals("https://lic/wv", drm.licenseUri.toString())
        assertEquals("t", drm.licenseRequestHeaders["X-Drm"])
        assertTrue(drm.multiSession)
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_MPD, item.localConfiguration!!.mimeType)
        // UA wyjęty z nagłówków, reszta jako domyślne właściwości żądania
        Media3DrmFactory.dataSourceFactory(payload.streamHeaders)   // nie rzuca
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8, Media3DrmFactory.mimeType("https://x/a.m3u8?t=1"))
        assertNull(Media3DrmFactory.mimeType("https://x/plain"))
    }

    @Test fun noDrmPayloadHasNoDrmConfiguration() {
        val item = Media3DrmFactory.mediaItem(OttStreamPayload("https://cdn/clear.m3u8"))
        assertNull(item.localConfiguration!!.drmConfiguration)
    }
}
