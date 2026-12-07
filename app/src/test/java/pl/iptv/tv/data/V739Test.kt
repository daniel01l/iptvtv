package pl.iptv.tv.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.ui.STubeScreen

/**
 * (7.39) Wyszukiwarka Stremio (trafność, serie filmów obok siebie – najnowsza pierwsza, jeden kafelek na serial, liczba sezonów,
 * tłumaczenie frazy), STube: następny film kanału zamiast piosenki, wyniki na żywo, „Moje linki”, sesja YouTube (SAPISIDHASH,
 * parser InnerTube), sekcje konta tylko z kontem / kluczem.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V739Test {
    private fun m(id: String, name: String, year: String = "", type: String = "movie", poster: String = "p") = StremioMetaPreview(id, type, name, poster, releaseInfo = year)
    private val S = StremioSearch

    @Test fun stremioSearchRanksBestMatchAndKeepsFranchiseTogetherNewestFirst() {
        assertEquals(100, S.score("Shrek", "shrek")); assertTrue(S.score("shre", "Shrek 2") > S.score("shre", "The Making of Shrek"))
        assertEquals("shrek", S.franchiseKey("Shrek 2")); assertEquals("shrek", S.franchiseKey("Shrek: Forever After"))
        assertEquals("fast and the furious", S.franchiseKey("The Fast and the Furious")); assertEquals("rocky", S.franchiseKey("Rocky IV"))
        val list = listOf(m("tt1", "Shrek", "2001"), m("tt9", "Shrekless", "2010"), m("tt2", "Shrek 2", "2004"), m("tt5", "Puss in Boots", "2011"),
            m("tt3", "Shrek the Third", "2007"), m("tt4", "Shrek Forever After", "2010"))
        val out = S.arrange("shrek", list).map { it.name }
        // seria „Shrek” razem, od najnowszej; pozostałe za nią wg trafności
        assertEquals(listOf("Shrek Forever After", "Shrek the Third", "Shrek 2", "Shrek"), out.take(4))
        assertEquals("Puss in Boots", out.last())
        // bez powtórzeń
        assertEquals(2, S.arrange("alien", listOf(m("tt1", "Alien", "1979"), m("tt1", "Alien", "1979"), m("tt2", "Aliens", "1986"))).size)
    }

    @Test fun stremioSearchShowsSeriesOnceWithSeasonCount() {
        val list = listOf(m("x:1", "Breaking Bad Season 2", "2009", "series"), m("tt0903747", "Breaking Bad", "2008-2013", "series"),
            m("x:2", "Breaking Bad: Sezon 3", "2010", "series"), m("tt3", "Better Call Saul", "2015", "series"))
        val out = S.arrangeSeries("breaking bad", list)
        assertEquals(listOf("tt0903747", "tt3"), out.map { it.id })
        assertEquals("2008 • 5 sezonów", S.seriesNote(out[0], 5)); assertEquals("2008", S.seriesNote(out[0], null))
        assertEquals("1 sezon", S.seasonsLabel(1)); assertEquals("3 sezony", S.seasonsLabel(3)); assertEquals("12 sezonów", S.seasonsLabel(12)); assertEquals("22 sezony", S.seasonsLabel(22))
        // zakładka na górze: rodzaj z trafniejszym pierwszym wynikiem
        assertEquals("series", StremioSearch.Results("breaking bad", listOf(m("tt7", "Bad Boys", "1995")), out).firstType())
        assertEquals("movie", StremioSearch.Results("shrek", listOf(m("tt1", "Shrek", "2001")), emptyList()).firstType())
    }

    @Test fun polishTitleTranslatedFromWikipediaLangLinks() {
        val body = """{"query":{"pages":{"1":{"index":2,"title":"Kac Vegas w Bangkoku","langlinks":[{"lang":"en","*":"The Hangover Part II"}]},
            "2":{"index":1,"title":"Kac Vegas","langlinks":[{"lang":"en","*":"The Hangover (2009 film)"}]},"3":{"index":3,"title":"Kac"}}}}"""
        val t = S.parseWiki(body)
        assertEquals(listOf("The Hangover", "The Hangover Part II"), t.map { it.original })
        assertEquals("Kac Vegas", t[0].local); assertEquals("movie", t[0].type); assertEquals("2009", t[0].year)
        assertTrue(S.parseWiki("nie json").isEmpty())
        // polska nazwa liczy się do trafności (alt) i grupowania serii po oryginalnym tytule
        val out = S.arrange("kac vegas", listOf(m("tt2", "The Hangover Part II", "2011"), m("tt9", "Vegas Vacation", "1997"), m("tt1", "Kac Vegas", "2009")),
            mapOf("tt1" to "The Hangover"))
        assertEquals(listOf("tt2", "tt1"), out.take(2).map { it.id })
    }

    private fun v(id: String, title: String, ch: String = "Książulo", dur: String = "PT20M") = YtVideo(id, title, ch, duration = dur)

    @Test fun afterCreatorVideoNextNewerFromChannelNotASong() {
        val channel = listOf(v("n3", "Test kebaba #3"), v("n2", "Test kebaba #2"), v("s1", "Short", dur = "PT30S"), v("n1", "Test kebaba #1"), v("n0", "Test kebaba #0"))
        // oglądany #1 → kolejny nowszy to #2 (Shorts pominięty)
        assertEquals("n2", StubeMixes.nextFromChannel(channel, "n1", { null })?.id)
        // #2 już obejrzany → #3
        assertEquals("n3", StubeMixes.nextFromChannel(channel, "n1", { if (it == "n2") 0.97f else null })?.id)
        // oglądany najnowszy → najnowszy nieobejrzany starszy
        assertEquals("n2", StubeMixes.nextFromChannel(channel, "n3", { null })?.id)
        // wszystko obejrzane → brak
        assertNull(StubeMixes.nextFromChannel(channel, "n3", { 1f }))
        // propozycje po zwykłym filmie: bez piosenek na początku, filmy tego samego kanału pierwsze
        val related = listOf(v("m1", "Sanah - Szampan (Official Video)", "sanahVEVO", "PT3M"), v("a", "Vlog z Warszawy", "Inny kanał"), v("b", "Test burgera", "Książulo"))
        assertEquals(listOf("b", "a", "m1"), StubeMixes.suggest(related, "n1", "Test kebaba #1", "Książulo", currentIsSong = false).map { it.id })
        // po piosence – jak dotąd piosenki
        assertEquals(listOf("m1"), StubeMixes.suggest(related, "x", "Dawid Podsiadło - Małomiasteczkowy (Official Video)", "DawidPodsiadloVEVO", currentIsSong = true).map { it.id })
    }

    @Test fun liveSearchCompletesTypedWordAndPutsMatchingChannelFirst() {
        assertEquals("książulo", StubeSearch.bestQuery("ksiaz", listOf("książulo", "książę i żebrak")))
        assertEquals("genzie", StubeSearch.bestQuery("genz", listOf("mortalcio", "genzie")))
        assertEquals("kuba", StubeSearch.bestQuery("kuba ", listOf("kuba klawiter")))   // spacja = słowo skończone – bez dokańczania
        assertEquals("x", StubeSearch.bestQuery("x", listOf("xd")))
        val items = listOf(StubeSearch.Item.Video(v("1", "Książulo testuje")), StubeSearch.Item.Channel("UC1", "Książulo"), StubeSearch.Item.Video(v("2", "Inny film")))
        assertTrue(StubeSearch.rank(items, "ksiazulo").first() is StubeSearch.Item.Channel)
    }

    @Test fun myLinksRecognizeChannelsPlaylistsAndMixes() {
        val L = StubeLinks
        assertEquals(StubeLinks.Parsed(L.KIND_CHANNEL, "https://www.youtube.com/@ksiazulo"), L.classify("https://youtube.com/@ksiazulo?si=abc"))
        assertEquals(L.KIND_CHANNEL, L.classify("Zobacz: https://www.youtube.com/channel/UCabcdefghijklmnopqrstuv/videos")?.kind)
        assertEquals(L.KIND_CHANNEL, L.classify("https://www.youtube.com/c/NazwaKanalu")?.kind)
        assertEquals(StubeLinks.Parsed(L.KIND_PLAYLIST, "PLabcdefghijklmnop"), L.classify("https://www.youtube.com/playlist?list=PLabcdefghijklmnop"))
        assertEquals(StubeLinks.Parsed(L.KIND_MIX, "RDdQw4w9WgXcQ", "dQw4w9WgXcQ"), L.classify("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ&start_radio=1"))
        assertEquals(L.KIND_MIX, L.classify("https://www.youtube.com/playlist?list=RDCLAK5uy_abcdefghijk")?.kind)
        assertNull(L.classify("https://www.youtube.com/watch?v=dQw4w9WgXcQ")); assertNull(L.classify("http://example.com/lista.m3u")); assertNull(L.classify("zwykły tekst"))
    }

    @Test fun youtubeSessionCookieHashAndInnerTubeParser() {
        val Y = YtSession
        val cookie = "VISITOR_INFO1_LIVE=x; SID=abc; __Secure-3PSID=def; SAPISID=sap123/xyz; LOGIN_INFO=q"
        assertTrue(Y.isLoggedCookie(cookie)); assertEquals("sap123/xyz", Y.sapisidFrom(cookie))
        assertEquals("p3", Y.sapisidFrom("__Secure-3PAPISID=p3; __Secure-3PSID=s")); assertFalse(Y.isLoggedCookie("VISITOR_INFO1_LIVE=x; PREF=hl=pl")); assertFalse(Y.isLoggedCookie(null))
        val h = Y.authHeader("sap123/xyz", Y.ORIGIN, 1700000000)
        assertTrue(Regex("^SAPISIDHASH 1700000000_[0-9a-f]{40}$").matches(h)); assertEquals(h, Y.authHeader("sap123/xyz", Y.ORIGIN, 1700000000))
        assertNotEquals(h, Y.authHeader("inny", Y.ORIGIN, 1700000000))
        assertEquals("PT12M34S", Y.clockToIso("12:34")); assertEquals("PT1H2M3S", Y.clockToIso("1:02:03")); assertEquals("", Y.clockToIso("NA ŻYWO"))
        val json = JSONObject("""{"contents":{"richGridRenderer":{"contents":[
            {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"runs":[{"text":"Pierwszy film"}]},
               "ownerText":{"runs":[{"text":"Kanał A","navigationEndpoint":{"browseEndpoint":{"browseId":"UCxyz"}}}]},"lengthText":{"simpleText":"12:34"},
               "thumbnail":{"thumbnails":[{"url":"//i.ytimg.com/a.jpg","width":120},{"url":"https://i.ytimg.com/b.jpg","width":480}]}}}}},
            {"richItemRenderer":{"content":{"radioRenderer":{"playlistId":"RDaaaaaaaaaaa","title":{"simpleText":"Mix – Kanał A"},"thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/m.jpg","width":320}]}}}}},
            {"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"bbbbbbbbbbb","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
               "contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/c.jpg","width":336}]},"overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"1:02:03"}}]}}]}},
               "metadata":{"lockupMetadataViewModel":{"title":{"content":"Drugi film"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Kanał B"}}]}]}}}}}}}},
            {"richItemRenderer":{"content":{"shortsLockupViewModel":{"entityId":"s1"}}}},
            {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"Powtórzony"}}}}},
            {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"TOKEN123"}}}}]}}}""")
        val p = Y.parse(json)
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb"), p.videos.map { it.id })
        assertEquals("Pierwszy film", p.videos[0].title); assertEquals("Kanał A", p.videos[0].channel); assertEquals("PT12M34S", p.videos[0].duration)
        assertEquals("https://i.ytimg.com/b.jpg", p.videos[0].thumb); assertEquals("https://www.youtube.com/channel/UCxyz", p.videos[0].channelUrl)
        assertEquals("Drugi film", p.videos[1].title); assertEquals("Kanał B", p.videos[1].channel); assertEquals("PT1H2M3S", p.videos[1].duration)
        assertEquals(listOf("RDaaaaaaaaaaa"), p.playlists.map { it.id }); assertEquals("TOKEN123", p.continuation)
        assertTrue(Y.loggedOut(JSONObject("""{"responseContext":{"mainAppWebResponseContext":{"loggedOut":true}}}"""))); assertFalse(Y.loggedOut(json))
    }

    @Test fun accountRowsOnlyWithAccountSessionOrApiKey() {
        val R = STubeScreen
        // bez konta, sesji i klucza – żadnej sekcji „Dla Ciebie” (zachęty do logowania) ani „Subskrypcje”
        val none = R.rowIds(loggedIn = false, personal = false, query = null, hasKey = false, session = false)
        assertFalse(R.ROW_LOGIN in none); assertFalse(R.ROW_FOR_YOU in none); assertFalse(R.ROW_SUBS in none); assertTrue(R.ROW_TRENDING in none)
        // sam klucz API – jak dotąd zachęta do logowania
        assertTrue(R.ROW_LOGIN in R.rowIds(false, false, null, hasKey = true))
        // sesja YouTube – oba rzędy bez konta OAuth i klucza
        val s = R.rowIds(false, false, null, hasKey = false, session = true)
        assertTrue(R.ROW_FOR_YOU in s); assertTrue(R.ROW_SUBS in s); assertFalse(R.ROW_LOGIN in s)
        // kategoria „Dla Ciebie” z trzema podzakładkami – ostatnia w tablicy (klucze zapisanej kolejności paska bez zmian)
        val c = R.CATEGORIES.last()
        assertEquals(R.CAT_FOR_YOU, c.id); assertEquals(listOf("Strona główna", "Subskrypcje", "Moje linki", "Spotify"), c.subs.map { it.title }); assertEquals(8, R.CATEGORIES.size)
    }
}
