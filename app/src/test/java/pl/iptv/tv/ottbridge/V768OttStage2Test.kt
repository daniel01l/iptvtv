package pl.iptv.tv.ottbridge

import android.content.Context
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
import pl.iptv.tv.data.ChannelEdits
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.export.OttM3uExporter
import pl.iptv.tv.ottbridge.login.OttSessionCapture
import pl.iptv.tv.ottbridge.sort.TelemanChannelSorter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V768OttStage2Test {
    private val c: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() { TelemanChannelSorter.resetForTest() }
    @After fun tearDown() { TelemanChannelSorter.resetForTest() }

    private fun ch(name: String, id: String = name) = OttChannel(id, name)
    private fun names(list: List<OttChannel>) = list.map { it.name }

    // ---------------- sorter ----------------

    @Test fun telemanStationsKeepTheirCanonicalOrderRegardlessOfInput() {
        val input = listOf("TVN", "Polsat", "TVP 1", "HBO", "TVP 2").map { ch(it) }
        assertEquals(listOf("TVP 1", "TVP 2", "Polsat", "TVN", "HBO"), names(TelemanChannelSorter.sort(input)))
    }

    @Test fun numberedSeriesStaysContiguousAfterItsLowerMembers() {
        // CANAL+ Sport (z Teleman, zakotwiczony) → CANAL+ Sport 2/3/4 tuż za nim, przed CANAL+ Sport 5 (też z Teleman)
        val input = listOf("CANAL+ Sport 5", "CANAL+ Sport 3", "CANAL+ Sport", "CANAL+ Sport 2", "CANAL+ Sport 4").map { ch(it) }
        assertEquals(listOf("CANAL+ Sport", "CANAL+ Sport 2", "CANAL+ Sport 3", "CANAL+ Sport 4", "CANAL+ Sport 5"), names(TelemanChannelSorter.sort(input)))
    }

    @Test fun seriesWithoutTelemanMemberStaysTogetherAscending() {
        val input = listOf("Eleven Sports 3", "Eleven Sports 1", "Eleven Sports 2").map { ch(it) }
        assertEquals(listOf("Eleven Sports 1", "Eleven Sports 2", "Eleven Sports 3"), names(TelemanChannelSorter.sort(input)))
    }

    @Test fun brandAnchorsToTelemanFamilyAndThemesFollowInSpecOrder() {
        val input = listOf("Discovery Channel", "Zzz Film", "Nick Jr", "Polsat Sport Extra", "Eurosport 1", "TVP 1").map { ch(it) }
        val out = names(TelemanChannelSorter.sort(input))
        assertEquals("TVP 1", out.first())
        // rodzina z członkiem z Teleman (polsat) kotwiczy się w bloku Teleman – przed blokiem kanałów czysto tematycznych
        assertTrue("marka z rodziny Teleman przed blokiem tematycznym", out.indexOf("Polsat Sport Extra") < out.indexOf("Zzz Film"))
        // bloki tematyczne w kolejności z opisu: sport, film, dzieci, …, dokument
        assertTrue(out.indexOf("Zzz Film") < out.indexOf("Nick Jr"))        // film przed dzieci
        assertTrue(out.indexOf("Nick Jr") < out.indexOf("Discovery Channel")) // dzieci przed dokumentem
        assertTrue("Eurosport (Teleman) na początku", out.indexOf("Eurosport 1") < out.indexOf("Zzz Film"))
    }

    @Test fun seriesNumberHelpersAndTheme() {
        assertEquals("canalplus extra" to 4, TelemanChannelSorter.series("CANAL+ Extra 4"))
        assertEquals("tvn" to 0, TelemanChannelSorter.series("TVN"))               // „24” > limit, nazwa bez numeru serii
        assertEquals("tvn 24" to 0, TelemanChannelSorter.series("TVN 24"))
        assertEquals("canalplus", TelemanChannelSorter.family("CANAL+ Premium"))
        assertEquals("sport", TelemanChannelSorter.theme("Polsat Sport 1"))
        assertEquals("dzieci", TelemanChannelSorter.theme("MiniMini+"))
        assertEquals("dokument", TelemanChannelSorter.theme("Discovery Channel"))
        assertNull(TelemanChannelSorter.theme("Jakiś Kanał"))
    }

    @Test fun pageParserReadsStationNames() {
        val html = """<div class="name">TVP 1</div> junk <div class="name">Polsat &amp; co</div>"""
        assertEquals(listOf("TVP 1", "Polsat & co"), TelemanChannelSorter.parsePage(html))
    }

    // ---------------- capture ----------------

    @Test fun captureClassifiesEndpointsAndToken() {
        val cap = OttSessionCapture("op")
        cap.note("GET", "https://api.op.pl/v3/tv/channels?lang=pl", """{"Authorization":"Bearer ABC"}""", null)
        cap.note("GET", "https://cdn.op.pl/live/123456/manifest.mpd", null, null)
        cap.note("POST", "https://lic.op.pl/widevine/proxy", null, null)
        val s = cap.snapshot("dev-1")
        assertEquals("Bearer ABC", s.accessToken)
        assertEquals("https://api.op.pl/v3/tv/channels", s.channelListEndpoint)
        assertTrue(s.playbackEndpoint.endsWith("/manifest.mpd") || s.playbackEndpoint.contains("{id}"))
        assertEquals("https://lic.op.pl/widevine/proxy", s.licenseEndpoint)
        assertEquals("Bearer ABC", s.capturedHeaders()["Authorization"])
        assertFalse(cap.usable)                                   // bez wysłanego logowania – nic się nie kończy samo
        cap.note("POST", "https://api.op.pl/v3/auth/login", null, "{\"login\":\"a\",\"password\":\"b\"}")
        assertTrue(cap.usable)
    }

    /** (po 7.46) Zgłoszenie: ekran logowania zamykał się po sekundzie z „Expected URL scheme … /_next…”. */
    @Test fun relativeAndStaticUrlsAreNeverEndpointsAndPageCookiesAreNotALogin() {
        val cap = OttSessionCapture("op")
        cap.pageUrl = "https://portal.op.pl/logowanie"
        cap.cookies = "consent=1; _ga=GA1"
        cap.note("GET", "/_next/data/build123/pl/live.json", null, null)
        cap.note("GET", "https://www.googletagmanager.com/gtm.js?id=X", null, null)
        cap.note("GET", "/static/channels/logo.png", null, null)
        assertEquals("", cap.snapshot("d").channelListEndpoint)
        assertFalse(cap.usable)
        cap.note("GET", "/api/v1/channels?x=1", "{\"Authorization\":\"Bearer T\"}", null)   // względny adres API → bezwzględny
        assertEquals("https://portal.op.pl/api/v1/channels", cap.snapshot("d").channelListEndpoint)
        assertFalse(cap.usable)
        assertEquals("https://a.pl/x/y", OttSessionCapture.absolute("y", "https://a.pl/x/z"))
        assertNull(OttSessionCapture.absolute("/a", ""))
        // stara, błędna sesja: względny endpoint i niepotwierdzona → nie jest „zalogowana”
        val bad = pl.iptv.tv.ottbridge.core.OttSession("op", cookies = "a=1", channelListEndpoint = "/_next/data/x.json")
        assertFalse(bad.loggedIn); assertEquals("", bad.sanitized().channelListEndpoint)
        assertFalse(bad.copy(channelListEndpoint = "https://a.pl/ch").loggedIn)
        assertTrue(bad.copy(channelListEndpoint = "https://a.pl/ch", verified = true).loggedIn)
    }

    @Test fun captureReadsTokenFromJsonBodyAndTemplatesId() {
        assertEquals(OttSessionCapture.Kind.LICENSE, OttSessionCapture.classify("POST", "https://x/getLicense"))
        assertEquals(OttSessionCapture.Kind.PLAYBACK, OttSessionCapture.classify("GET", "https://x/a.m3u8"))
        assertEquals(OttSessionCapture.Kind.CHANNELS, OttSessionCapture.classify("GET", "https://x/api/lineup"))
        val (t, r) = OttSessionCapture.tokensFromJson("""{"data":{"access_token":"XYZ12345","refresh_token":"R999"}}""")!!
        assertEquals("Bearer XYZ12345", t); assertEquals("R999", r)
        assertEquals("https://x/api/user/{id}/channels", OttSessionCapture.template("https://x/api/user/user-9930182/channels?x=1"))
    }

    // ---------------- insertMissing / smart merge order ----------------

    @Test fun insertMissingPlacesNewItemsAfterTheirSortedPredecessor() {
        val current = listOf("a", "c")                 // użytkownik zostawił a, c (b usunięte wcześniej)
        val sorted = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b", "c", "d"), ChannelEdits.insertMissing(current, sorted))
        // użytkownik zamienił kolejnością (c przed a); nowe doczepiane za swoim poprzednikiem z sorted (d po c, b po a)
        assertEquals(listOf("c", "d", "a", "b"), ChannelEdits.insertMissing(listOf("c", "a"), sorted))
    }

    // ---------------- exporter ----------------

    @Test fun exportMergeKeepsUserEditsDropsRemovedInsertsNewSorted() {
        val pid = "op"
        // poprzedni plik: użytkownik zmienił nazwę TVN i kategorię, usunął Polsat; kolejność: TVN, TVP 1
        val existing = listOf(
            OttM3uExporter.Entry("tvn", "TVN (moje)", "Ulubione"),
            OttM3uExporter.Entry("tvp1", "TVP 1", "Operator"),
        )
        val base = OttM3uExporter.Baseline(mapOf("tvn" to "TVN", "tvp1" to "TVP 1"), mapOf("tvn" to "Operator", "tvp1" to "Operator"))
        // świeże kanały z platformy (Polsat wrócił, doszło TVP 2)
        val fresh = listOf(ch("TVP 1", "tvp1"), ch("TVP 2", "tvp2"), ch("Polsat", "polsat"), ch("TVN", "tvn"))
        val merged = OttM3uExporter.merge(TelemanChannelSorter.sort(fresh), existing, base, "Operator")
        val byId = merged.associateBy { it.channelId }
        assertEquals("TVN (moje)", byId["tvn"]!!.name)       // ręczna nazwa zachowana
        assertEquals("Ulubione", byId["tvn"]!!.group)        // ręczna kategoria zachowana
        assertTrue("TVP 2 dodane", "tvp2" in byId)
        assertTrue("Polsat dodany z powrotem", "polsat" in byId)
        // kolejność: zachowana (tvn, tvp1) + nowe wstawione wg Teleman (tvp2 po tvp1, polsat po tvp2)
        assertEquals(listOf("tvn", "tvp1", "tvp2", "polsat"), merged.map { it.channelId })

        // render + ponowny parse zwraca te same adresy iptv-ott://
        val text = OttM3uExporter.render(pid, merged)
        assertTrue(text.contains("iptv-ott://op/tvn"))
        assertEquals(merged.map { it.channelId }, OttM3uExporter.parse(pid, text).map { it.channelId })
    }

    @Test fun restoreTelemanOrderReordersByCanonicalNames() {
        val existing = listOf(OttM3uExporter.Entry("tvn", "x", "g"), OttM3uExporter.Entry("tvp1", "y", "g"))
        val base = OttM3uExporter.Baseline(mapOf("tvn" to "TVN", "tvp1" to "TVP 1"), emptyMap())
        val byId = existing.associateBy { it.channelId }
        val sorted = TelemanChannelSorter.sortBy(existing, TelemanChannelSorter.canonical()) { base.names[it.channelId] ?: it.name }
        assertEquals(listOf("tvp1", "tvn"), sorted.map { it.channelId })
        assertEquals("TVP 1", base.names[sorted.first().channelId])
        assertTrue(byId.containsKey("tvn"))
    }

    @Test fun uriRoundTrip() {
        assertEquals("op" to "ch 1/x", OttM3uExporter.parseUri(OttM3uExporter.uri("op", "ch 1/x")))
        assertFalse(OttM3uExporter.isEnabled(c, "op") != true)   // domyślnie włączona
    }
}
