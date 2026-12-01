package pl.iptv.tv.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.data.StremioRecommendationEngine as Reco
import pl.iptv.tv.data.StubePlaylistGeneratorEngine as Gen

/**
 * (7.34) Czyste funkcje nowych silników: Kreator playlisty STube (układanie listy, filtry, nazwy) i rekomendacje Stremio
 * „Dopasowane dla Ciebie” (zapis preferencji, punktacja, profil gustu).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V734Test {
    private fun v(id: String, title: String, channel: String = "Kanał") = YtVideo(id, title, channel, duration = "PT3M30S")
    private fun t(id: String, artist: String, base: Boolean, title: String = "$artist – Utwór $id") =
        GeneratedTrack(v(id, title, artist), artist, base, Gen.norm(artist))

    @Test fun nonStudioVersionsAndTrackKeys() {
        listOf("Queen – Bohemian Rhapsody (Live at Wembley)", "Artist - Song [Live]", "Koncert w Opolu", "Song (cover)", "Hit karaoke",
            "Song slowed + reverb", "Lofi 10 hours", "Song nightcore").forEach { assertTrue(it, Gen.isNonStudio(it)) }
        listOf("Queen – Bohemian Rhapsody (Official Video)", "Live Forever – Oasis", "Alive – Pearl Jam", "Discover – Artist").forEach { assertFalse(it, Gen.isNonStudio(it)) }
        // ten sam utwór: teledysk z kanału artysty, wersja remaster i kanał „- Topic”
        val a = Gen.trackKey(v("1", "Queen – Bohemian Rhapsody (Official Video)", "Queen Official"))
        assertEquals(a, Gen.trackKey(v("2", "Queen – Bohemian Rhapsody [HD]", "Inny")))
        assertEquals(Gen.trackKey(v("3", "Bohemian Rhapsody", "Queen - Topic")), Gen.trackKey(v("4", "Bohemian Rhapsody (Remastered 2011)", "Queen")))
        assertNotEquals(a, Gen.trackKey(v("5", "Queen – Radio Ga Ga", "Queen Official")))
        assertEquals("queen", Gen.artistOf(v("1", "Queen – Bohemian Rhapsody", "X")))
        assertEquals(StubeTrackSeed("Tytuł", "Wykonawca"), StubeTrackSeed.parse("Wykonawca – Tytuł"))
        assertEquals(StubeTrackSeed("Sam tytuł"), StubeTrackSeed.parse(" Sam tytuł "))
    }

    @Test fun assembleKeepsRatioRemovesDuplicatesAndSpreadsArtists() {
        val base = listOf((1..20).map { t("a$it", "Queen", true) }, (1..20).map { t("b$it", "ABBA", true) })
        val disc = (1..6).map { b -> (1..10).map { t("d$b-$it", "Odkrycie$b", false) } }
        val (list, spare) = Gen.assemble(base, disc, 20, 0.6)
        assertEquals(20, list.size)
        assertEquals(12, list.count { it.base })
        assertEquals(20, list.map { it.video.id }.toSet().size)
        for (i in 1 until list.size) assertNotEquals("sąsiedzi $i", list[i - 1].artist, list[i].artist)
        assertTrue(spare.isNotEmpty())
        assertTrue(spare.none { s -> list.any { it.video.id == s.video.id } })
        // odkrycia: najpierw najwyżej DISC_PER_ARTIST utworów jednego wykonawcy
        assertTrue(list.filter { !it.base }.groupingBy { it.artist }.eachCount().values.all { it <= Gen.DISC_PER_ARTIST })

        // duplikat po id i po tytule (inny film tego samego utworu) – tylko raz
        val dup = listOf(listOf(t("x1", "Queen", true, "Queen – Hit"), t("x1", "Queen", true, "Queen – Hit")), listOf(t("x2", "Queen", true, "Queen – Hit (Official Video)")))
        assertEquals(1, Gen.assemble(dup, emptyList(), 10, 1.0).first.size)

        // brak odkryć – cała lista z bazy; brak bazy – cała z odkryć; mniej kandydatów niż trzeba – tyle, ile jest
        assertEquals(20, Gen.assemble(base, emptyList(), 20, 0.3).first.count { it.base })
        assertEquals(0, Gen.assemble(emptyList(), disc, 20, 0.6).first.count { it.base })
        assertEquals(3, Gen.assemble(listOf((1..3).map { t("s$it", "Solo", true) }), emptyList(), 20, 1.0).first.size)
        assertTrue(Gen.assemble(emptyList(), emptyList(), 20, 0.6).first.isEmpty())
    }

    @Test fun reshuffleMovesPreviousTracksToTheEnd() {
        val base = listOf((1..30).map { t("a$it", "Wykonawca$it", true) })
        val first = Gen.assemble(base, emptyList(), 10, 1.0).first.map { it.video.id }.toSet()
        val again = Gen.assemble(base, emptyList(), 10, 1.0, exclude = first, rnd = java.util.Random(7)).first.map { it.video.id }
        assertEquals(10, again.size)
        assertTrue(again.none { it in first })
    }

    @Test fun spreadReplacementAndNames() {
        val one = (1..4).map { t("q$it", "Queen", true) }
        assertEquals(4, Gen.spread(one).size)                                 // jeden wykonawca – nic nie ginie
        val mix = Gen.spread(one + t("z", "ABBA", true))
        assertEquals(5, mix.size)
        assertEquals(mix.map { it.video.id }.toSet(), (one.map { it.video.id } + "z").toSet())

        val current = listOf(t("1", "Queen", true), t("2", "ABBA", true), t("3", "Kult", true))
        val spare = listOf(t("1", "Queen", true), t("9", "ABBA", true), t("8", "Lady Pank", false), t("7", "Perfect", true))
        assertEquals("7", Gen.replacement(current, 0, spare)!!.video.id)     // ta sama pula, inny niż sąsiad (ABBA), bez powtórki
        assertNull(Gen.replacement(current, 0, listOf(t("1", "Queen", true))))
        assertNull(Gen.replacement(current, 9, spare))

        assertEquals("1 utwór", Gen.countLabel(1)); assertEquals("22 utwory", Gen.countLabel(22)); assertEquals("12 utworów", Gen.countLabel(12))
        assertEquals("Lata 80. i 90.", Gen.decadesLabel(setOf(DecadeRange.D90S, DecadeRange.D80S)))
        assertEquals("Mix: Impreza • Lata 90. • 40 utworów", Gen.autoName(PlaylistGeneratorCriteria(OccasionPreset.IMPREZA, decades = setOf(DecadeRange.D90S)), 40))
        assertEquals("Mix: Queen, ABBA +1 • Rock • 20 utworów",
            Gen.autoName(PlaylistGeneratorCriteria(seedArtists = listOf("Queen", "ABBA", "Kult"), genres = setOf("Rock")), 20))
        assertTrue(PlaylistGeneratorCriteria().isEmpty)
        assertEquals("Queen – Hit\nABBA – Waterloo", Gen.shareText(listOf(v("1", "Queen – Hit (Official Video)"), v("2", "Waterloo", "ABBA - Topic"))))
        // domyślne gatunki okazji istnieją w słowniku gatunków
        OccasionPreset.values().forEach { p -> assertTrue(p.name, p.genres.all { g -> Gen.GENRES.any { it.name == g } }) }
    }

    @Test fun tastePrefsRoundTripAndSeedRules() {
        val p = TastePrefs(listOf(TasteSeed("tt1", "Incepcja", "movie", "p.jpg", listOf("Sci-Fi", "Action"), listOf("A"), listOf("Nolan"), 2010, 8.8, "opis"),
            TasteSeed("tt2", "Dark", "series")), autoIncludeWatched = false, dismissedIds = linkedSetOf("tt9", "tt8"))
        assertEquals(p, StremioTaste.parse(StremioTaste.encode(p)))
        assertEquals(TastePrefs(), StremioTaste.parse(""))
        assertTrue(StremioTaste.parse("""{"seeds":[{"id":""}]}""").seedItems.isEmpty())
        assertEquals("tt0903747", StremioTaste.baseId("tt0903747:1:2"))
        assertTrue(StremioTaste.canSeed("tt1"))
        assertFalse(StremioTaste.canSeed("")); assertFalse(StremioTaste.canSeed("tmdb:movie:5")); assertFalse(StremioTaste.canSeed("m3u:m:abc"))
    }

    @Test fun recommendationScoreProfileAndFilters() {
        val seed = TasteSeed("tt1", "Incepcja", "movie", genres = listOf("Sci-Fi", "Action", "Thriller"), cast = listOf("Leonardo DiCaprio", "Tom Hardy"),
            director = listOf("Christopher Nolan"), year = 2010, rating = 8.8, description = "A thief who steals corporate secrets through dream sharing technology")
        val close = StremioMetaPreview("tt2", "movie", "Tenet", description = "A secret agent bends time through technology", releaseInfo = "2020",
            imdbRating = "7.3", genres = listOf("Science Fiction", "Action"), cast = listOf("Tom Hardy"), director = listOf("christopher nolan"))
        val far = StremioMetaPreview("tt3", "series", "Ranczo", description = "Komedia o wsi", releaseInfo = "1975", imdbRating = "5.0", genres = listOf("Comedy"))
        val a = Reco.score(seed, close); val b = Reco.score(seed, far)
        assertTrue(a.total > b.total)
        assertEquals(1.0, a.people, 1e-9)                                     // wspólny reżyser (bez względu na wielkość liter) + obsada
        assertEquals(0.0, b.people, 1e-9)
        assertTrue(a.genre > 0.4); assertEquals(0.0, b.genre, 1e-9)
        listOf(a, b).forEach { p -> listOf(p.genre, p.people, p.era, p.format).forEach { assertTrue(it in 0.0..1.0) } }
        // gotowe słowa kluczowe dają ten sam wynik co liczone w miejscu
        assertEquals(a, Reco.score(seed, close, emptySet(), Reco.keywords(seed.title + " " + seed.description), Reco.keywords(close.name + " " + close.description)))
        assertEquals(1.0, Reco.W_GENRE + Reco.W_PEOPLE + Reco.W_ERA + Reco.W_FORMAT, 1e-9)

        assertEquals(Reco.MIN_PERCENT, Reco.percentOf(0.0)); assertEquals(Reco.MAX_PERCENT, Reco.percentOf(1.0)); assertEquals(80, Reco.percentOf(0.64))
        assertEquals("Sci-Fi", Reco.normGenre("science fiction")); assertEquals("Comedy", Reco.normGenre("komedia")); assertEquals("Anime", Reco.normGenre("Anime"))
        assertEquals("Kryminał", Reco.genrePl("Crime"))
        assertTrue("dream" in Reco.keywords("The dream of a young man")); assertFalse("young" in Reco.keywords("The dream of a young man"))

        val seeds = listOf(seed, seed.copy(imdbId = "tt4", genres = listOf("Sci-Fi", "Drama"), year = 2014), seed.copy(imdbId = "tt5", genres = emptyList(), year = 2012))
        val w = Reco.genreWeights(seeds)
        assertEquals("Sci-Fi" to 1.0, w.first())
        val prof = Reco.profile(seeds)
        assertEquals("Sci-Fi" to 100, prof.genres.first()); assertEquals(2010, prof.decade); assertTrue(prof.mood.isNotBlank())
        assertEquals(0, Reco.profile(emptyList()).decade)

        val items = listOf(Reco.Recommendation(close, 90, "tt1", "Incepcja", "Sci-Fi", gem = true), Reco.Recommendation(far, 40, "tt1", "Incepcja", "", gem = false))
        assertEquals(listOf("tt2"), Reco.filter(items, Reco.FILTER_MOVIES).map { it.meta.id })
        assertEquals(listOf("tt3"), Reco.filter(items, Reco.FILTER_SERIES).map { it.meta.id })
        assertEquals(listOf("tt2"), Reco.filter(items, Reco.FILTER_GEMS).map { it.meta.id })
        assertEquals(2, Reco.filter(items, Reco.FILTER_ALL).size)
        assertEquals("Podobne do: Incepcja • Sci-Fi", items[0].reason); assertEquals("Podobne do: Incepcja", items[1].reason)
    }
}
