package pl.iptv.tv.ui

import android.graphics.Rect
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StremioSubs
import pl.iptv.tv.data.YtLyrics
import pl.iptv.tv.data.YtSubtitle
import java.time.Duration
import pl.iptv.tv.ui.StubeAudioSpectrumAnalyzer as An

/**
 * (7.40) Wygaszacz STube: tekst piosenki / napisy filmu (kwestie, napisy automatyczne bez powtórzeń, wybór języka, przełącznik)
 * oraz układ – w każdym stylu napisy mają własny pas, equalizer rysuje się poza nim, a „Pulsar Kołowy” stoi dokładnie w środku
 * ekranu między tekstem a tytułem.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V740SaverTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 100) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() { Prefs.init(ctx); An.resetForTest(); StubeSaver.testMode = true; Prefs.ytSaverStyle = 0; Prefs.ytSaverText = true }
    @After fun tearDown() { An.resetForTest(); StubeSaver.testMode = false; Prefs.ytSaverStyle = 0; Prefs.ytSaverText = true }

    /** (Po 7.40) Oś czasu tekstu jak w oknie „Tekst”: wyprzedzenie, ręczne przesunięcie, fragmenty pominięte przez SponsorBlock. */
    @Test fun songPositionMatchesLyricsWindowRule() {
        val lead = StubeSaver.LYRIC_LEAD_MS
        assertEquals(60_000 + lead, StubeSaver.songPos(60_000, 0, 0, 0, 200_000, 200.0))
        assertEquals(60_000 + lead - 1_500, StubeSaver.songPos(60_000, 1_500, 0, 0, 200_000, 200.0))            // tekst opóźniony ręcznie
        assertEquals(60_000 + lead + 750, StubeSaver.songPos(60_000, -750, 0, 0, 200_000, 200.0))
        // teledysk 230 s ze wstępem 30 s pominiętym przez SponsorBlock, tekst z płyty 200 s – pozycja filmu pomniejszona o wstęp
        assertEquals(60_000 + lead - 30_000, StubeSaver.songPos(60_000, 0, 30_000, 30_000, 230_000, 200.0))
        // pominięty fragment nie należy do różnicy długości (film i tekst równe) – bez korekty
        assertEquals(60_000 + lead, StubeSaver.songPos(60_000, 0, 30_000, 30_000, 200_000, 200.0))
        // długość tekstu nieznana – korekta stosowana
        assertEquals(60_000 + lead - 30_000, StubeSaver.songPos(60_000, 0, 30_000, 30_000, 230_000, 0.0))
    }

    /** Wygaszacz pokazuje ten sam wers co okno „Tekst”: pozycja z osi tekstu źródła, wers zmienia się w szybkim zegarze tekstu. */
    @Test fun screensaverLyricFollowsSourceLyricAxisAndFastTextTick() {
        val a = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        var pos = 40_000L; var delay = 0L; var asked = -1.0
        val src = object : StubeScreensaver.Source {
            override val videoId = "vid2"; override val title = "Utwór"; override val artist = "Wykonawca"; override val thumb = ""
            override val positionMs get() = pos; override val durationMs = 230_000L; override val playing = true
            override val music = false
            // film ze wstępem 30 s pominiętym przez SponsorBlock
            override fun lyricPositionMs(lyricLenSec: Double): Long { asked = lyricLenSec; return StubeSaver.songPos(pos, delay, 30_000, 30_000, durationMs, lyricLenSec) }
        }
        val s = StubeScreensaver(a, src) { }
        a.setContentView(s); idle()
        val cues = StubeSaver.fromLyrics(listOf(YtLyrics.Line(5_000, "Wstęp"), YtLyrics.Line(10_000, "Pierwszy"), YtLyrics.Line(12_000, "Drugi"), YtLyrics.Line(41_000, "Daleko")))
        s.showCues(cues, lyrics = true, lyricLenSec = 200.0)
        assertEquals(200.0, asked, 0.0)
        assertEquals(40_000 + StubeSaver.LYRIC_LEAD_MS - 30_000, s.textPosition())
        assertEquals("Pierwszy", s.lyricShown)                 // pozycja filmu 40 s = 10,25 s piosenki (nie „Drugi” / „Daleko”)
        // wers zmienia się z wyprzedzeniem, bez czekania na pełne odświeżenie ekranu
        pos = 41_800; s.refreshText()
        assertEquals("Drugi", s.lyricShown)
        // przesunięcie synchronizacji zmienione w oknie „Tekst” działa od razu (bez ponownego wczytania tekstu)
        delay = 2_000; s.refreshText()
        assertEquals("Pierwszy", s.lyricShown)
        // napisy filmu (nie tekst piosenki) – pozycja filmu bez korekt
        s.showCues(listOf(StubeSaver.Cue(39_000, 43_000, "Napis")), delay = 0)
        assertEquals(41_800, s.textPosition()); assertEquals("Napis", s.lyricShown)
        assertTrue(StubeSaver.TEXT_TICK_MS <= 100)
    }

    @Test fun lyricCuesLastUntilNextLineAndGapsAreEmpty() {
        val cues = StubeSaver.fromLyrics(listOf(YtLyrics.Line(1000, "Raz"), YtLyrics.Line(3000, "Dwa"), YtLyrics.Line(5000, ""), YtLyrics.Line(9000, "Trzy")))
        assertEquals(listOf(StubeSaver.Cue(1000, 3000, "Raz"), StubeSaver.Cue(3000, 5000, "Dwa"), StubeSaver.Cue(9000, 9000 + StubeSaver.LYRIC_HOLD_MS, "Trzy")), cues)
        assertNull(StubeSaver.cueAt(cues, 500)); assertEquals("Raz", StubeSaver.cueAt(cues, 1000)); assertEquals("Dwa", StubeSaver.cueAt(cues, 4999))
        assertNull("przerwa instrumentalna – bez tekstu", StubeSaver.cueAt(cues, 6000))
        assertEquals("Trzy", StubeSaver.cueAt(cues, 12_000)); assertNull(StubeSaver.cueAt(cues, 9000 + StubeSaver.LYRIC_HOLD_MS))
        assertNull(StubeSaver.cueAt(emptyList(), 100))
    }

    @Test fun rollingAutoCaptionsKeepOnlyTheNewLine() {
        // napisy automatyczne YouTube: kwestia powtarza poprzedni wiersz i dopisuje nowy, między nimi przejścia po 10 ms
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:03.000
            dzień dobry<00:00:01.500><c> wszystkim</c>

            00:00:03.000 --> 00:00:03.010
            dzień dobry wszystkim

            00:00:03.010 --> 00:00:05.000
            dzień dobry wszystkim
            dzisiaj<00:00:03.500><c> pokażę</c>

            00:00:05.000 --> 00:00:05.010
            dzisiaj pokażę

            00:00:05.010 --> 00:00:07.000
            dzisiaj pokażę
            nowy<00:00:05.500><c> film</c>
        """.trimIndent()
        val cues = StubeSaver.fromSubtitles(StremioSubs.parse(vtt), rolling = true)
        assertEquals(listOf("dzień dobry wszystkim", "dzisiaj pokażę", "nowy film"), cues.map { it.text })
        assertEquals(1000L, cues[0].startMs); assertEquals(3010L, cues[0].endMs)      // wiersz zostaje do pojawienia się następnego
        assertEquals("dzisiaj pokażę", StubeSaver.cueAt(cues, 4000))
        // rozpoznanie bez flagi (dużo kwestii-przejść)
        assertEquals(cues.map { it.text }, StubeSaver.fromSubtitles(StremioSubs.parse(vtt)).map { it.text })
        // zwykłe napisy autora – bez zmian, najwyżej dwa wiersze
        val plain = StubeSaver.fromSubtitles(listOf(StremioSubs.Line(0, 2000, "Tak.\nNie.\nMoże."), StremioSubs.Line(2500, 4000, "Tak.")))
        assertEquals(listOf("Tak.\nNie.", "Tak."), plain.map { it.text })
    }

    @Test fun subtitleLanguageForScreensaver() {
        val list = listOf(YtSubtitle("u1", "en", "English (auto)", auto = true), YtSubtitle("u2", "pl", "Polski (auto)", auto = true),
            YtSubtitle("u3", "en-US", "English"), YtSubtitle("u4", "de", "Deutsch"))
        assertEquals("u2", StubeSaver.pickSubtitle(list, "", "pl")!!.url)            // język STube
        assertEquals("u4", StubeSaver.pickSubtitle(list, "de", "pl")!!.url)          // zapamiętany w odtwarzaczu
        assertEquals("u3", StubeSaver.pickSubtitle(list, "", "en")!!.url)            // napisy autora przed automatycznymi
        assertEquals("u3", StubeSaver.pickSubtitle(list.filter { it.lang != "pl" }, "", "pl")!!.url)   // brak polskich – angielskie
        assertEquals("u4", StubeSaver.pickSubtitle(list.filter { it.url == "u4" }, "", "pl")!!.url)
        assertNull(StubeSaver.pickSubtitle(emptyList(), "pl", "pl"))
    }

    private fun rectOf(v: View): Rect = Rect(v.left + v.translationX.toInt(), v.top + v.translationY.toInt(), v.right + v.translationX.toInt(), v.bottom + v.translationY.toInt())

    @Test fun everyStyleKeepsTextOutOfTheEqualizerAndPulsarIsCentered() {
        val a = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        var pos = 2_000L
        val src = object : StubeScreensaver.Source {
            override val videoId = "vid1"; override val title = "Bardzo długi tytuł utworu, który na pewno nie zmieści się w jednym wierszu wygaszacza na telewizorze"
            override val artist = "Wykonawca"; override val thumb = ""
            override val positionMs get() = pos; override val durationMs = 180_000L; override val playing = true
            override val music = false                      // bez sieci: tekst podany wprost
        }
        val s = StubeScreensaver(a, src) { }
        a.setContentView(s); idle()
        val w = a.resources.displayMetrics.widthPixels; val h = a.resources.displayMetrics.heightPixels      // faktyczny rozmiar okna (px)
        fun layout() { s.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); s.layout(0, 0, w, h); idle() }
        layout()
        s.showCues(listOf(StubeSaver.Cue(1000, 4000, "Pierwszy wers piosenki\ndruga linia wersu"), StubeSaver.Cue(5000, 8000, "Drugi wers")))
        val driftY = Ui.dp(StubeSaver.DRIFT_Y_DP)
        for (st in StubeSaver.Style.values()) {
            s.applyStyle(st); layout(); layout()
            assertEquals("Pierwszy wers piosenki\ndruga linia wersu", s.lyricShown)
            val info = rectOf(s.infoView); val lyric = rectOf(s.lyricView); val v = s.visualizer
            assertTrue("$st: tytuł na ekranie $info", info.left >= 0 && info.top >= 0 && info.right <= w && info.bottom <= h)
            assertTrue("$st: tekst na ekranie $lyric", lyric.left >= 0 && lyric.top >= 0 && lyric.right <= w && lyric.bottom <= h)
            assertFalse("$st: tekst nie nachodzi na tytuł", Rect.intersects(info, lyric))
            when (st) {
                StubeSaver.Style.PULSAR -> {
                    val g = v.pulsarGeometry(w.toFloat(), h.toFloat())
                    assertEquals(w / 2f, g[0], 0.01f); assertEquals(h / 2f, g[1], 0.01f)                   // dokładnie na środku
                    assertTrue("koło ma sensowny rozmiar ${g[2]}", g[2] >= h * 0.2f)
                    // tekst nad kołem, tytuł pod kołem – także po przesunięciu przeciw wypaleniu
                    assertTrue("tekst nad kołem", lyric.bottom + driftY <= g[1] - g[2] + 1)
                    assertTrue("tytuł pod kołem", info.top - driftY >= g[1] + g[2] - 1)
                    assertEquals("blok tytułu wyśrodkowany", w / 2, (s.infoView.left + s.infoView.right) / 2)
                }
                StubeSaver.Style.NEON_PEAKS -> {
                    assertTrue("słupki pod napisami", v.topInset >= maxOf(info.bottom, lyric.bottom) + driftY)
                    assertTrue("słupki mają wysokość", h - h * 0.14f - v.topInset > h * 0.12f)
                }
                StubeSaver.Style.MIRROR_WAVE -> {
                    assertTrue("fala pod tytułem", v.topInset >= info.bottom + driftY)
                    assertTrue("fala nad tekstem", h - v.bottomInset <= lyric.top - driftY)
                    assertTrue("fala ma wysokość", h - v.bottomInset - v.topInset > h * 0.2f)
                }
                StubeSaver.Style.OLED_MINIMAL -> {
                    assertEquals("tekst na środku ekranu", h / 2, (s.lyricView.top + s.lyricView.bottom) / 2)
                    assertTrue("słupki przy dolnej krawędzi – pod tekstem", lyric.bottom < h * 0.78f)
                }
                // (Po 7.45) Ziemia – jak „Pulsar”: tekst nad kulą, tytuł pod nią; kominek – płomienie pod napisami
                StubeSaver.Style.EARTH -> {
                    assertTrue("kula pod tekstem", v.topInset >= lyric.bottom + driftY)
                    assertTrue("kula nad tytułem", h - v.bottomInset <= info.top - driftY + 1)
                    assertEquals("blok tytułu wyśrodkowany", w / 2, (s.infoView.left + s.infoView.right) / 2)
                }
                StubeSaver.Style.FIREPLACE -> assertTrue("ogień pod napisami", v.topInset >= maxOf(info.bottom, lyric.bottom) + driftY)
            }
        }
        // synchronizacja: przerwa między kwestiami – bez tekstu, potem następna kwestia
        pos = 4_500L; s.refresh(); assertEquals("", s.lyricShown)
        pos = 5_200L; s.refresh(); assertEquals("Drugi wers", s.lyricShown)
        // przełącznik: tekst znika, strefa equalizera rośnie; ponowne włączenie – tekst wraca
        s.applyStyle(StubeSaver.Style.NEON_PEAKS); layout()
        val withText = s.visualizer.topInset
        s.setTextEnabled(false); layout()
        assertFalse(Prefs.ytSaverText); assertEquals("", s.lyricShown); assertTrue(s.visualizer.topInset < withText)
        s.setTextEnabled(true); layout()
        assertTrue(Prefs.ytSaverText); assertEquals("Drugi wers", s.lyricShown); assertEquals(withText, s.visualizer.topInset, 0.01f)
        (s.parent as android.view.ViewGroup).removeView(s); idle()
    }
}
