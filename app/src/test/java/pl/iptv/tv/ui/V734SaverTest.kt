package pl.iptv.tv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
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
import pl.iptv.tv.data.YtLyrics
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import pl.iptv.tv.ui.StubeAudioSpectrumAnalyzer as An

/**
 * (7.34) Wygaszacz STube z equalizerem: analiza widma z próbek PCM potoku audio (bez mikrofonu), wygładzanie, symulacja
 * zapasowa, procesor przepuszczający dźwięk bez zmian, 4 style, kolory, bieżący wers tekstu, przesuwanie napisów.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V734SaverTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun setup() { Prefs.init(ctx); An.resetForTest(); StubeSaver.testMode = true; Prefs.ytSaverStyle = 0 }
    @After fun tearDown() { An.resetForTest(); StubeSaver.testMode = false; Prefs.ytSaverStyle = 0 }

    private fun sine(hz: Float, rate: Int = 48_000, amp: Float = 0.5f) = FloatArray(An.FFT_SIZE) { amp * sin(2.0 * PI * hz * it / rate).toFloat() }
    private fun bandOf(hz: Float) = (0 until An.BANDS).last { An.bandHz(it) <= hz }
    /** Kilka klatek po 16 ms – wygładzanie dochodzi do poziomu docelowego. */
    private fun settle(samples: FloatArray, playing: Boolean = true, frames: Int = 30): FloatArray {
        var t = 1_000_000_000L; var out = FloatArray(0)
        repeat(frames) { An.feed(samples, 48_000, t); out = An.frame(t, playing).copyOf(); t += 16_000_000L }
        return out
    }

    @Test fun spectrumFromPcmPutsEnergyInTheRightBand() {
        assertEquals(40, An.BANDS); assertTrue(An.BANDS in 32..48)
        assertEquals(An.MIN_HZ, An.bandHz(0), 0.01f); assertEquals(An.MAX_HZ, An.bandHz(An.BANDS), 1f)
        val bass = settle(sine(80f))
        val bb = bandOf(80f)
        assertTrue(An.fromPcm)
        assertTrue("bas w paśmie $bb: ${bass[bb]}", bass[bb] > 0.6f)
        assertTrue("wysokie tony ciche", bass.drop(An.BANDS / 2).all { it < 0.25f })
        An.resetForTest()
        val high = settle(sine(6000f))
        val hb = bandOf(6000f)
        assertTrue(high[hb] > 0.6f); assertTrue(high.take(An.BANDS / 4).all { it < 0.25f })
        // cichszy sygnał – niższy pasek; cisza – zero
        An.resetForTest()
        assertTrue(settle(sine(80f, amp = 0.02f))[bb] < bass[bb])
        An.resetForTest()
        assertTrue(settle(FloatArray(An.FFT_SIZE)).all { it == 0f })
    }

    @Test fun smoothingStateFlowAndSimulationFallback() {
        // narastanie szybkie, opadanie wolne i liniowe
        val up = An.smooth(0f, 1f, 1f / 60f); assertEquals(An.ATTACK, up, 0.01f)
        assertEquals(1f - An.DECAY_PER_S / 60f, An.smooth(1f, 0f, 1f / 60f), 0.001f)
        assertEquals(0.4f, An.smooth(0.41f, 0.4f, 1f / 60f), 0.0001f)                // nie schodzi poniżej celu
        assertEquals(0f, An.level(0f, 0), 0.001f); assertEquals(1f, An.level(1f, 0), 0.001f)
        // StateFlow: dwie naprzemienne tablice – nowa referencja w każdej klatce, bez tworzenia obiektów
        val seen = HashSet<Int>(); var t = 1_000_000_000L; var prev: FloatArray? = null
        repeat(20) { val f = An.frame(t, true); assertNotSame(prev, f); assertSame(f, An.spectrum.value); seen += System.identityHashCode(f); prev = f; t += 16_000_000L }
        assertEquals(2, seen.size)
        // bez próbek PCM (Cast) – symulacja: paski pracują i zmieniają się w czasie; bez odtwarzania opadają do zera
        assertFalse(An.fromPcm)
        val a = FloatArray(An.BANDS); val b = FloatArray(An.BANDS)
        An.simulate(1.0f, a); An.simulate(1.3f, b)
        assertTrue(a.all { it in 0f..1f }); assertTrue(a.any { it > 0.2f }); assertFalse(a.contentEquals(b))
        assertTrue(An.spectrum.value.any { it > 0.1f })
        repeat(80) { An.frame(t, false); t += 16_000_000L }
        assertTrue(An.spectrum.value.all { it == 0f })
        // stare próbki (ponad 350 ms) – źródło uznane za niedostępne
        An.feed(sine(80f), 48_000, t); An.frame(t + 10_000_000L, true); assertTrue(An.fromPcm)
        An.frame(t + An.STALE_NS + 20_000_000L, true); assertFalse(An.fromPcm)
    }

    @Test fun processorPassesAudioUnchangedAndFeedsAnalyzerOnlyWhenActive() {
        val p = StubeSpectrumProcessor()
        val fmt = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(fmt, p.configure(fmt)); assertTrue(p.isActive); p.flush()
        fun block(hz: Float): ByteBuffer {
            val b = ByteBuffer.allocateDirect(An.FFT_SIZE * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until An.FFT_SIZE) { val s = (16000 * sin(2.0 * PI * hz * i / 48_000)).toInt().toShort(); b.putShort(s); b.putShort(s) }
            b.flip(); return b
        }
        // wygaszacz schowany – próbki nie są kopiowane do analizatora, dźwięk przechodzi bez zmian
        val src = block(100f); val copy = ByteArray(src.remaining()).also { src.duplicate().get(it) }
        p.queueInput(src)
        val out = p.output; val got = ByteArray(out.remaining()).also { out.get(it) }
        assertArrayEquals(copy, got); assertFalse(src.hasRemaining())
        An.frame(System.nanoTime(), true); assertFalse(An.fromPcm)
        // pusty bufor potoku (wspólny EMPTY_BUFFER) – bez wyjątku (błąd 7.31 w innym procesorze)
        p.queueInput(AudioProcessor.EMPTY_BUFFER)
        // wygaszacz na ekranie – próbki trafiają do analizatora
        An.active = true
        p.queueInput(block(100f)); p.output
        var t = System.nanoTime(); var f = FloatArray(0)
        repeat(15) { p.queueInput(block(100f)); p.output; f = An.frame(t, true); t += 16_000_000L }   // 240 ms – w oknie świeżości próbek
        assertTrue(An.fromPcm); assertTrue(f[bandOf(100f)] > 0.5f)
        // PCM float też; format zakodowany (passthrough) – procesor nieaktywny, dźwięk go omija
        assertTrue(StubeSpectrumProcessor().apply { configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)) }.isActive)
        assertFalse(StubeSpectrumProcessor().apply { configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_AC3)) }.isActive)
    }

    @Test fun stylesColorsLyricLineAndDrift() {
        assertEquals(listOf("Słupki Neon + Szczyty", "Lustrzana Fala", "Pulsar Kołowy", "OLED Minimal", "Kominek – ogień", "Ziemia z kosmosu"), StubeSaver.Style.values().map { it.label })
        assertEquals(StubeSaver.Style.NEON_PEAKS, StubeSaver.style)
        assertEquals(StubeSaver.Style.MIRROR_WAVE, StubeSaver.nextStyle()); assertEquals(1, Prefs.ytSaverStyle)
        repeat(4) { StubeSaver.nextStyle() }; assertEquals(StubeSaver.Style.NEON_PEAKS, StubeSaver.nextStyle())
        Prefs.ytSaverStyle = 99; assertEquals(StubeSaver.Style.EARTH, StubeSaver.style); Prefs.ytSaverStyle = 0
        // kolory: okładka nasycona → jej odcień, szara → null (motyw), motyw – dwa różne kolory
        val red = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 20, 30)) }
        val c = StubeSaver.coverColors(red)!!
        val hsv = FloatArray(3); Color.colorToHSV(c[0], hsv); assertTrue(hsv[0] < 20f || hsv[0] > 340f); assertNotEquals(c[0], c[1])
        assertNull(StubeSaver.coverColors(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) })); assertNull(StubeSaver.coverColors(null))
        StubeSaver.themeColors().let { assertEquals(2, it.size); assertNotEquals(it[0], it[1]) }
        // bieżący wers zsynchronizowanego tekstu
        val lines = listOf(YtLyrics.Line(1000, "Raz"), YtLyrics.Line(2500, "Dwa"), YtLyrics.Line(4000, ""), YtLyrics.Line(6000, "Trzy"))
        assertNull(StubeSaver.lyricAt(lines, 500)); assertEquals("Raz", StubeSaver.lyricAt(lines, 1000)); assertEquals("Dwa", StubeSaver.lyricAt(lines, 3999))
        assertNull(StubeSaver.lyricAt(lines, 4500)); assertEquals("Trzy", StubeSaver.lyricAt(lines, 99_000)); assertNull(StubeSaver.lyricAt(emptyList(), 100))
        // ochrona przed wypaleniem: co 45 s inne położenie, w granicach
        assertEquals(45_000L, StubeSaver.DRIFT_MS)
        val spots = (0 until 8).map { StubeSaver.drift(it) }
        assertTrue(spots.all { it.first in -1f..1f && it.second in -1f..1f }); assertTrue(spots.toSet().size >= 6)
        assertNotEquals(StubeSaver.drift(0), StubeSaver.drift(1)); assertEquals(StubeSaver.drift(0), StubeSaver.drift(8))
        assertEquals("3:05", StubeSaver.time(185_000))
    }

    @Test fun screensaverShowsTrackInfoDrawsEveryStyleAndWakesOnTouch() {
        val a = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        var pos = 61_000L; var woke = 0
        val src = object : StubeScreensaver.Source {
            override val videoId = "vid1"; override val title = "Wykonawca – Piosenka"; override val artist = "Wykonawca"; override val thumb = ""
            override val positionMs get() = pos; override val durationMs = 180_000L; override val playing = true
        }
        val s = StubeScreensaver(a, src) { woke++ }
        a.setContentView(s); idle()
        assertTrue("analizator pracuje tylko przy wygaszaczu na ekranie", An.active)
        val texts = { mutableListOf<String>().also { l -> fun w(v: View) { if (v is TextView && v.visibility == View.VISIBLE) l += v.text.toString(); if (v is android.view.ViewGroup) (0 until v.childCount).forEach { w(v.getChildAt(it)) } }; w(s) } }
        assertTrue(texts().containsAll(listOf("Wykonawca – Piosenka", "Wykonawca", "1:01 / 3:00", StubeSaver.HINT)))
        assertEquals("", s.lyricShown)
        pos = 62_000L; s.refresh(); assertTrue("1:02 / 3:00" in texts())
        // każdy styl rysuje paski (klatka na płótnie), poziomy z symulacji – brak PCM w teście
        val bm = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888); val canvas = Canvas(bm)
        s.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY)); s.layout(0, 0, 960, 540)
        for (st in StubeSaver.Style.values()) {
            s.applyStyle(st); val before = s.visualizer.frames
            repeat(3) { s.draw(canvas) }
            assertEquals(st, s.visualizer.style); assertEquals(before + 3, s.visualizer.frames)
            assertEquals(An.BANDS, s.visualizer.lastBands!!.size)
        }
        assertTrue(s.visualizer.lastBands!!.any { it > 0.05f })
        // przesunięcie napisów w kolejnym kroku (45 s) – inne położenie
        s.applyDrift(0); val x0 = s.getChildAt(1).translationX; val y0 = s.getChildAt(1).translationY
        s.applyDrift(1); assertTrue(x0 != s.getChildAt(1).translationX || y0 != s.getChildAt(1).translationY); assertEquals(1, s.driftSteps)
        // dotknięcie wybudza; po zdjęciu z ekranu analizator przestaje czytać próbki
        s.performClick(); assertEquals(1, woke)
        (s.parent as android.view.ViewGroup).removeView(s); idle()
        assertFalse(An.active)
    }
}
