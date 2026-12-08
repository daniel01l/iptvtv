package pl.iptv.tv.ottbridge

import androidx.media3.common.C
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.ottbridge.core.OttCategory
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.providers.BaseWebLoginProvider
import pl.iptv.tv.ottbridge.providers.DemoWidevineProvider

/**
 * (ottbridge etap 4) Komplet wtyczek polskich platform OTT: rejestr (leniwość), podwójne ścieżki SSO, kategorie i tryb
 * gościa (TVP), wtyczka testowa Widevine oraz generyczne heurystyki listy kanałów / strumienia z [BaseWebLoginProvider].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V770OttStage4Test {

    @Before fun setUp() { OttPluginRegistry.resetForTest() }
    @After fun tearDown() { OttPluginRegistry.resetForTest() }

    @Test fun registryHasDemoAndFourteenProvidersLazily() {
        val ids = OttPluginRegistry.available().map { it.first }
        assertEquals("wtyczka testowa + 14 platform", 15, ids.size)
        assertTrue(ids.contains(DemoWidevineProvider.ID))
        listOf("cplus", "polsatboxgo", "pilotwp", "sweettv", "megogo", "player", "tvpvod", "gonettv",
            "vectra", "playnow", "orangetv", "toyago", "inea", "netiago").forEach { assertTrue(it, ids.contains(it)) }
        assertEquals("available() nie tworzy wtyczek", 0, OttPluginRegistry.created)
        assertNotNull(OttPluginRegistry.get("cplus"))
        assertEquals(1, OttPluginRegistry.created)
    }

    @Test fun dualSsoPathsAndSinglePath() {
        val polsat = OttPluginRegistry.get("polsatboxgo")!!
        assertEquals("Polsat Box Go ma 2 metody (konto + iPolsat Box)", 2, polsat.authPaths().size)
        assertNotNull(polsat.secondaryLoginUrl)
        val player = OttPluginRegistry.get("player")!!
        assertEquals(2, player.authPaths().size)
        assertTrue(player.authPaths().any { it.label.contains("CANAL+", true) })
        val sweet = OttPluginRegistry.get("sweettv")!!
        assertEquals("SWEET.TV – jedna metoda", 1, sweet.authPaths().size)
        assertNull(sweet.secondaryLoginUrl)
    }

    @Test fun categoriesSplitVodAndOperators() {
        val all = OttPluginRegistry.available().mapNotNull { OttPluginRegistry.get(it.first) }
        val vod = all.filter { it.category == OttCategory.VOD }.map { it.providerId }
        val op = all.filter { it.category == OttCategory.OPERATOR }.map { it.providerId }
        assertTrue(vod.containsAll(listOf("cplus", "polsatboxgo", "player", "tvpvod")))
        assertTrue(op.containsAll(listOf("vectra", "playnow", "orangetv", "toyago", "inea", "netiago")))
    }

    @Test fun tvpHasGuestModeAndSso() {
        val tvp = OttPluginRegistry.get("tvpvod")!!
        assertNotNull("TVP – darmowe kanały bez logowania", tvp.guestLabel)
        assertTrue(tvp.allowedAuthDomains.any { it.contains("sso.tvp.pl") })
    }

    @Test fun allowedAuthDomainsCoverSsoAndPlayer() {
        assertTrue(OttPluginRegistry.get("cplus")!!.allowedAuthDomains.containsAll(listOf("canalplus.com", "mycanal.fr")))
        assertTrue(OttPluginRegistry.get("playnow")!!.allowedAuthDomains.containsAll(listOf("playnow.pl", "play.pl")))
    }

    @Test fun demoResolvesWidevineAndClearStreams() = runBlocking {
        val demo = DemoWidevineProvider()
        assertTrue(demo.isLoggedIn())
        assertEquals(2, demo.fetchChannelList().size)
        val wv = demo.resolveStream("wv1080")
        assertTrue(wv.hasDrm)
        assertEquals(C.WIDEVINE_UUID, wv.drmScheme)
        assertTrue(wv.manifestUrl.endsWith(".mpd"))
        assertTrue(wv.drmHeaders.containsKey("X-AxDRM-Message"))
        val clear = demo.resolveStream("hlsclear")
        assertNull(clear.drmScheme)
        assertTrue(clear.manifestUrl.endsWith(".m3u8"))
    }

    @Test fun genericChannelParserFindsLargestChannelArray() {
        val json = """
            {"meta":{"count":3},"data":{"categories":[{"name":"Sport"}],
              "channels":[
                {"id":"101","name":"Kanał A","logo":"http://x/a.png","category":"Sport","tvgId":"a.pl"},
                {"id":"102","title":"Kanał B","image":"http://x/b.png"},
                {"channelId":"103","displayName":"Kanał C"}
              ]}}
        """.trimIndent()
        val list = BaseWebLoginProvider.parseChannels(json)
        assertEquals(3, list.size)
        assertEquals("101", list[0].id)
        assertEquals("Kanał A", list[0].name)
        assertEquals("Kanał B", list[1].name)
        assertEquals("103", list[2].id)
    }

    @Test fun genericStreamFinderExtractsManifestAndLicense() {
        val dash = """{"playback":{"manifestUrl":"https://cdn.op.pl/live/101/manifest.mpd?t=9","drm":{"widevine":{"licenseUrl":"https://lic.op.pl/wv?ch=101"}}}}"""
        val (m, lic) = BaseWebLoginProvider.findStream(dash)!!
        assertTrue(m.endsWith(".mpd?t=9"))
        assertEquals("https://lic.op.pl/wv?ch=101", lic)
        val hls = """{"url":"https://cdn.op.pl/live/102/index.m3u8"}"""
        val (m2, lic2) = BaseWebLoginProvider.findStream(hls)!!
        assertTrue(m2.endsWith(".m3u8"))
        assertNull(lic2)
        assertNull(BaseWebLoginProvider.findStream("""{"error":"no stream"}"""))
    }

    @Test fun logoBitmapHasRequestedSize() {
        val bmp = OttLogos.bitmap(OttPluginRegistry.get("cplus")!!, 190, 107)
        assertEquals(190, bmp.width)
        assertEquals(107, bmp.height)
    }
}
