package pl.iptv.tv.data

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.data.AddonSearchRules as R
import pl.iptv.tv.data.StubePlaylistGeneratorEngine as Gen

/**
 * (7.35) Kreator playlisty: pochodzenie utworów i odsiew filmów, które nie są piosenką; reguły źródeł wtyczek Stremio
 * (rodzaj źródeł, kodeki, dźwięk, przesunięcie na początek / koniec); nowe miejsca startu aplikacji.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V735Test {
    @Before fun setUp() { R.resetForTest() }
    @After fun tearDown() { R.resetForTest() }

    @Test fun reactionsReviewsAndLessonsAreNotSongs() {
        listOf("REAKCJA na sanah – Szampan", "Vocal coach reacts to Queen", "First time hearing Bohemian Rhapsody", "Queen – Bohemian Rhapsody REACTION",
            "Recenzja płyty Dawida Podsiadło", "Jak zagrać Wonderwall – chwyty", "Hotel California guitar cover", "Behind the scenes – Thriller",
            "Top 10 piosenek Queen", "Analiza tekstu: Mata – Patointeligencja", "Reaguję na polskie hity", "Making of the video").forEach { assertTrue(it, Gen.isNotSong(it)) }
        assertTrue(Gen.isNotSong("Queen – Bohemian Rhapsody", "Music Reactions"))
        listOf("Queen – Bohemian Rhapsody (Official Video)", "sanah – Szampan", "Dawid Podsiadło – Małomiasteczkowy", "Imagine Dragons - Believer",
            "Daft Punk – Around the World", "Kult – Arahja (Official Audio)").forEach { assertFalse(it, Gen.isNotSong(it, "Kanał")) }
    }

    @Test fun originRecognitionAndPlaylistName() {
        assertTrue(Gen.looksPolish("Dawid Podsiadło – Małomiasteczkowy"))
        assertTrue(Gen.looksPolish("Kult – Arahja (oficjalny teledysk)"))
        assertTrue(Gen.looksPolish("Song", "Męskie Granie"))
        assertFalse(Gen.looksPolish("Imagine Dragons - Believer (Official Music Video)", "ImagineDragonsVEVO"))
        assertFalse(PlaylistGeneratorCriteria(origin = TrackOrigin.POLISH).isEmpty)
        assertTrue(PlaylistGeneratorCriteria().isEmpty)
        val name = Gen.autoName(PlaylistGeneratorCriteria(occasionPreset = OccasionPreset.IMPREZA, origin = TrackOrigin.FOREIGN), 40)
        assertTrue(name, name.contains("Zagraniczne"))
        assertFalse(Gen.autoName(PlaylistGeneratorCriteria(occasionPreset = OccasionPreset.IMPREZA), 40).contains("Mieszane"))
    }

    private fun s(addon: String, title: String, url: String = "https://cdn.example/f.mkv") = StremioStream("Wtyczka", addon, name = title, url = url)

    @Test fun streamCodecAndAudioDetection() {
        assertEquals("hevc", StremioStreams.codec("Film.2024.2160p.WEB-DL.DV.HDR.HEVC.Atmos"))
        assertEquals("hevc", StremioStreams.codec("Movie 1080p x265 10bit"))
        assertEquals("h264", StremioStreams.codec("Movie.1080p.BluRay.x264.DTS"))
        assertEquals("av1", StremioStreams.codec("Movie 1080p AV1 Opus"))
        assertEquals("other", StremioStreams.codec("Movie 1080p WEBRip"))
        assertEquals(listOf("atmos", "truehd"), StremioStreams.audioTypes("Movie 2160p TrueHD 7.1 Atmos"))
        assertEquals(listOf("dts"), StremioStreams.audioTypes("Movie.1080p.BluRay.x264.DTS-HD.MA"))
        assertEquals(listOf("dolby"), StremioStreams.audioTypes("Movie 1080p WEB-DL DDP5.1 H.264"))
        assertEquals(listOf("dolby"), StremioStreams.audioTypes("Movie 1080p E-AC3"))
        assertEquals(listOf("aac"), StremioStreams.audioTypes("Movie 720p AAC"))
        assertEquals(listOf("other"), StremioStreams.audioTypes("Movie 720p"))
    }

    @Test fun addonRulesFilterByCodecAudioAndKindAndSurviveReload() {
        val a = "https://addon.example/manifest.json"
        val hevc = s(a, "Film 1080p HEVC Atmos"); val avc = s(a, "Film 1080p x264 AAC"); val plain = s(a, "Film 1080p")
        val dl = s(a, "Film 1080p x264 AAC [RD download]", "https://addon.example/resolve/realdebrid/abc/file.mkv")
        assertEquals(4, R.apply(a, listOf(hevc, avc, plain, dl)).size)
        R.update(a) { it.copy(codecs = setOf("h264")) }
        assertEquals(listOf(avc, dl), R.apply(a, listOf(hevc, avc, plain, dl)))
        R.update(a) { it.copy(codecs = R.CODECS.toSet(), audio = setOf("atmos", R.OTHER)) }
        assertEquals(listOf(hevc, plain), R.apply(a, listOf(hevc, avc, plain, dl)))
        R.update(a) { it.copy(audio = R.AUDIO.toSet(), kinds = setOf(R.KIND_DIRECT)) }
        assertEquals(R.KIND_DOWNLOAD, R.kindOf(dl))
        assertEquals(listOf(hevc, avc, plain), R.filter(listOf(hevc, avc, plain, dl)))
        // źródła innej wtyczki – bez zmian
        val other = s("https://other.example/manifest.json", "Film 1080p x264 [RD download]", "https://other.example/resolve/realdebrid/x/f.mkv")
        assertEquals(listOf(other), R.filter(listOf(other)))
        assertEquals("Bezpośrednie / pozostałe", R.summary(R.KINDS, R.ruleFor(a).kinds, R::kindLabel))
        assertEquals("wszystkie", R.summary(R.CODECS, R.ruleFor(a).codecs, R::codecLabel))
    }

    @Test fun addonMovesToTopAndBottom() {
        val all = listOf("https://a.example/manifest.json", "https://b.example/manifest.json", "https://c.example/manifest.json")
        R.moveToEdge(all, all[2], toTop = true)
        assertEquals(listOf(all[2], all[0], all[1]), R.sorted(all) { it })
        R.moveToEdge(R.sorted(all) { it }, all[2], toTop = false)
        assertEquals(all, R.sorted(all) { it })
        R.moveToEdge(all, all[0], toTop = false)
        assertEquals(listOf(all[1], all[2], all[0]), R.sorted(all) { it })
        assertTrue(R.customOrder)
    }

    @Test fun stremioEngineChoiceIncludesBuiltInVlc() {
        val S = pl.iptv.tv.ui.StremioSettingsUi
        assertEquals(4, S.ENGINE_LABELS.size); assertEquals(S.ENGINE_LABELS.size, S.ENGINE_NOTES.size)
        assertEquals("LibVLC (wbudowany)", S.ENGINE_LABELS[S.ENGINE_VLC])
        Prefs.stremioPlayerKind = S.ENGINE_VLC; assertEquals(3, Prefs.stremioPlayerKind)
        Prefs.stremioPlayerKind = 9; assertEquals(3, Prefs.stremioPlayerKind)
        Prefs.stremioPlayerKind = 0
    }

    @Test fun startActionsHaveDashboardStubeStremioAndApps() {
        assertEquals(13, StartActions.LABELS.size)
        assertEquals("Pulpit", StartActions.LABELS[StartActions.DASHBOARD])
        assertEquals("Menu STube", StartActions.LABELS[StartActions.STUBE])
        assertEquals("Menu Stremio", StartActions.LABELS[StartActions.STREMIO])
        assertEquals("Wszystkie aplikacje", StartActions.LABELS[StartActions.APPS])
        assertEquals("Edytor listy kanałów", StartActions.LABELS[StartActions.EDITOR])
    }
}
