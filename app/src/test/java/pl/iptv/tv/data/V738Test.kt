package pl.iptv.tv.data

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.data.AddonSearchRules as R

/**
 * (7.38) Źródła Stremio: P2P jako osobny rodzaj (nie wycinany po cichu), ręczna kolejność wtyczek nadrzędna w każdej
 * rozdzielczości, w obrębie wtyczki polskie audio → polskie napisy → reszta.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V738Test {
    @Before fun setUp() { R.resetForTest(); Prefs.stremioAddonScores = "" }
    @After fun tearDown() { R.resetForTest(); Prefs.stremioAddonScores = "" }

    private fun url(a: String) = "https://$a.example/manifest.json"
    private fun http(a: String, title: String, i: Int = 0) = StremioStream(a, url(a), name = "1080p", title = title, url = "https://$a.example/f$i.mkv")
    private fun cloud(a: String, title: String, i: Int = 0) = StremioStream(a, url(a), name = "[RD+] 1080p", title = "$title ⚡", url = "https://$a.example/resolve/realdebrid/c$i/f.mkv")
    private fun p2p(a: String, title: String, i: Int = 0) = StremioStream(a, url(a), name = "1080p", title = title, infoHash = "hash$a$i")

    @Test fun p2pIsItsOwnSourceKind() {
        assertEquals(4, R.KINDS.size); assertTrue(R.KIND_P2P in R.KINDS)
        assertEquals(R.KIND_P2P, R.kindOf(p2p("t", "Film")))
        assertEquals(R.KIND_CACHED, R.kindOf(cloud("t", "Film")))
        assertEquals(R.KIND_DIRECT, R.kindOf(http("t", "Film")))
        val all = (1..7).map { cloud("t", "Film $it", it) } + (1..7).map { p2p("t", "Film $it", it) }
        // wszystkie rodzaje, limit 5: 5 z chmury + 5 P2P (dawniej P2P w ogóle nie trafiały na listę)
        val shown = R.apply(url("t"), all)
        assertEquals(5, shown.count { it.isDebridCached() }); assertEquals(5, shown.count { it.kind == StremioStream.Kind.TORRENT })
        // tylko chmura
        R.update(url("t")) { it.copy(kinds = setOf(R.KIND_CACHED)) }
        assertTrue(R.apply(url("t"), all).all { it.isDebridCached() }); assertEquals(5, R.apply(url("t"), all).size)
        // tylko P2P
        R.update(url("t")) { it.copy(kinds = setOf(R.KIND_P2P)) }
        assertTrue(R.apply(url("t"), all).all { it.kind == StremioStream.Kind.TORRENT })
    }

    @Test fun manualAddonOrderComesFirstInEveryResolution() {
        val list = listOf(cloud("a", "Film"), http("b", "Film Lektor PL"), http("c", "Film"), http("a", "Film napisy PL", 2))
        // kolejność automatyczna: polskie audio, polskie napisy, dalej gotowe w chmurze
        assertEquals(listOf("b", "a", "a", "c"), StremioAddonScores.order(list).map { it.addonName })
        assertTrue(StremioAddonScores.order(list)[1].title.contains("napisy"))
        // ręczna kolejność z Menedżera Wtyczek: c, a, b – nadrzędna (także nad chmurą i polską wersją z innych wtyczek)
        R.setOrder(listOf(url("c"), url("a"), url("b")))
        val o = StremioAddonScores.order(list)
        assertEquals(listOf("c", "a", "a", "b"), o.map { it.addonName })
        // w obrębie wtyczki „a”: polskie napisy przed źródłem bez polskiej wersji (choć tamto jest z chmury)
        assertTrue(o[1].title.contains("napisy")); assertTrue(o[2].isDebridCached())
        // na samą górę / na sam dół
        R.moveToEdge(listOf(url("c"), url("a"), url("b")), url("b"), toTop = true)
        assertEquals("b", StremioAddonScores.order(list).first().addonName)
        R.resetOrder()
        assertEquals("b", StremioAddonScores.order(list).first().addonName)        // automatyczna: polskie audio pierwsze
    }

    @Test fun polishVersionsSurviveTheLimitWithinAddon() {
        val plain = (1..8).map { cloud("a", "Film $it", it) }
        val subs = cloud("a", "Film napisy PL", 20); val lektor = cloud("a", "Film Lektor PL", 21)
        R.update(url("a")) { it.copy(maxResultsPerResolution = 3) }
        val shown = R.apply(url("a"), plain + subs + lektor)
        assertEquals(3, shown.size)
        assertEquals(lektor, shown[0]); assertEquals(subs, shown[1])               // polskie audio, potem polskie napisy
        assertEquals(0, StremioStreams.polishRank(lektor)); assertEquals(1, StremioStreams.polishRank(subs)); assertEquals(2, StremioStreams.polishRank(plain[0]))
    }
    @Test fun sourcesGroupedByAddonInManagerOrder() {
        val a4k = StremioStream("a", url("a"), name = "4K", title = "Film", url = "https://a.example/4k.mkv")
        val list = listOf(http("a", "Film"), http("b", "Film Lektor PL"), a4k, http("a", "Film napisy PL", 2), cloud("c", "Film"))
        // bez ręcznej kolejności – kolejność odpowiedzi wtyczek; w grupie od najwyższej rozdzielczości, polskie wersje pierwsze
        val g = StremioAddonScores.byAddon(list)
        assertEquals(listOf("@a", "@b", "@c"), g.map { it.first })
        assertEquals(a4k, g[0].second[0]); assertTrue(g[0].second[1].title.contains("napisy")); assertEquals(3, g[0].second.size)
        // kolejność z Menedżera Wtyczek
        R.setOrder(listOf(url("c"), url("b"), url("a")))
        assertEquals(listOf("@c", "@b", "@a"), StremioAddonScores.byAddon(list).map { it.first })
        // dwie wtyczki o tej samej nazwie – osobne grupy
        val twin = StremioStream("a", "https://other.example/manifest.json", name = "1080p", title = "Film", url = "https://other.example/f.mkv")
        assertTrue("@a (2)" in StremioAddonScores.byAddon(list + twin).map { it.first })
        assertEquals(0, Prefs.stremioSourceGroups)
    }

    @Test fun aiSongsAreNotTracks() {
        fun v(title: String, channel: String = "Artist - Topic") = YtVideo("id", title, channel, duration = "PT3M10S")
        listOf("Sanah - Szampan (AI Cover)", "Rock ballad made with Suno", "Piosenka wygenerowana przez AI", "Hit lata [AI]", "Disco polo – sztuczna inteligencja śpiewa",
            "Frank Sinatra AI cover of Bad Guy", "Nowy utwór #aimusic", "AI Generated Synthwave").forEach { assertTrue(it, StubeMixes.isAiSong(it)); assertTrue(it, StubeMixes.isNonTrack(v(it))) }
        assertTrue(StubeMixes.isNonTrack(v("Letni wieczór", "Polskie AI Music")))
        assertTrue(StubeMixes.isNonTrack(v("Letni wieczór", "Suno Hits PL")))
        listOf("Michel Teló - Ai Se Eu Te Pego", "AI - Story", "Aitana - Mon Amour #aitana", "Sia - Chandelier", "Audioslave - Like a Stone", "Dawid Podsiadło - Małomiasteczkowy")
            .forEach { assertFalse(it, StubeMixes.isAiSong(it)); assertFalse(it, StubeMixes.isNonTrack(v(it))) }
        assertFalse(StubeMixes.isAiSong("Piosenka", "Studio Accantus")); assertFalse(StubeMixes.isAiSong("Piosenka", "Thai Music"))
    }
}
