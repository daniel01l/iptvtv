package pl.iptv.tv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import java.io.File
import java.time.Duration
import pl.iptv.tv.ui.StubeAudioSpectrumAnalyzer as An

/**
 * (Po 7.45) Ruchome sceny wygaszacza STube: „Kominek – ogień” (symulacja płomieni, reakcja na bas) i „Ziemia z kosmosu”
 * (tekstury NASA, dzień / noc, obrót). Prawdziwe rysowanie (NATIVE) – podgląd zapisywany w `app/build/saver-preview/`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class V760SaverScenesTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() { Prefs.init(ctx); An.resetForTest(); StubeSaver.testMode = true; Prefs.ytSaverStyle = 0 }
    @After fun tearDown() { An.resetForTest(); StubeSaver.testMode = false; Prefs.ytSaverStyle = 0 }

    private fun lum(p: Int) = (Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10

    private fun preview(name: String, scene: SaverScene, w: Int = 960, h: Int = 540, top: Float = 120f, bottom: Float = 0f): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        scene.draw(Canvas(b), w.toFloat(), h.toFloat(), top, bottom, 1f / 30)
        scene.renderForTest(3.0)                                   // warstwy paleniska liczone w wątku obliczeń – tu od razu
        scene.draw(Canvas(b), w.toFloat(), h.toFloat(), top, bottom, 1f / 30)
        runCatching { File("build/saver-preview").mkdirs(); File("build/saver-preview/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        return b
    }

    @Test fun fireplaceFlamesRiseFromLogsAndReactToBass() {
        val calm = FireScene(ctx, false); val loud = FireScene(ctx, false)
        loud.level = 1f
        var a: IntArray? = null; var b: IntArray? = null
        for (i in 0 until 90) { a = calm.renderForTest(i / 30.0); b = loud.renderForTest(i / 30.0) }
        val w = calm.bw; val h = calm.bh
        fun rowLum(px: IntArray, y: Int) = (w / 4 until w * 3 / 4).sumOf { lum(px[y * w + it]) } / (w / 2)
        assertTrue("płomienie przy polanach ${rowLum(a!!, h - 2)}", rowLum(a!!, h - 2) > 60)
        assertTrue("góra siatki prawie bez ognia ${rowLum(a, 0)}", rowLum(a, 0) < 20)
        assertTrue("boki paleniska ciemne", lum(a[(h - 2) * w + 1]) < 20)
        // bas – wyższe i jaśniejsze płomienie
        assertTrue(b!!.sumOf { lum(it) } > a.sumOf { lum(it) } * 1.1)
        val shot = preview("fireplace", calm, top = 60f)
        repeat(40) { calm.renderForTest(3.0 + it / 30.0) }; preview("fireplace2", calm, top = 60f)
        assertTrue("palenisko narysowane", calm.layersReady)
        assertTrue(lum(shot.getPixel(480, 380)) > lum(shot.getPixel(40, 40)))
    }

    @Test fun earthRotatesWithDayNightAndTransparentOutside() {
        val e = EarthScene(ctx, false)
        val f0 = e.renderForTest(0.0)
        assertNotNull("tekstury z assets/saver", f0); assertTrue(e.loaded)
        val n = e.bw; val c = n / 2
        assertEquals(255, f0!![c * n + c] ushr 24)
        assertEquals("poza tarczą przezroczyście", 0, f0[2 * n + 2] ushr 24)
        // słońce z lewej: lewa połowa (dzień) jaśniejsza od prawej (noc)
        fun side(px: IntArray, from: Int, to: Int) = (n / 3 until n * 2 / 3).sumOf { y -> (from until to).sumOf { x -> lum(px[y * n + x]) } }
        preview("earth", e, top = 70f, bottom = 110f)
        val day = side(f0, n / 5, n * 2 / 5); val night = side(f0, n * 3 / 4, n * 9 / 10)
        assertTrue("dzień $day, noc $night", day > night * 2)
        // obrót: po 20 s inny obraz tarczy, a tło dalej przezroczyste
        val f1 = e.renderForTest(20.0)!!
        val changed = (0 until n * n).count { f0[it] != f1[it] }
        assertTrue("$changed", changed > n * n / 4)
        val shot = preview("earth", e, top = 70f, bottom = 110f)
        assertTrue(lum(shot.getPixel(480, 285)) > 10)
        // pełny obrót lądu i chmur (wspólna wielokrotność okresów) – ta sama klatka
        val loop = e.renderForTest(1200.0)!!
        assertTrue((0 until n * n).count { f0[it] != loop[it] } < n * n / 20)
        // wersja lekka (słabsze urządzenia)
        val lite = EarthScene(ctx, true)
        assertNotNull(lite.renderForTest(5.0)); assertEquals(300, lite.bw)
    }

    @Test fun screensaverUsesSceneOnlyForSceneStylesAndCentersTextForEarth() {
        val a = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        val src = object : StubeScreensaver.Source {
            override val videoId = "v"; override val title = "Utwór"; override val artist = "Wykonawca"; override val thumb = ""
            override val positionMs = 10_000L; override val durationMs = 200_000L; override val playing = true
        }
        val s = StubeScreensaver(a, src) { }
        a.setContentView(s); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertNull(s.visualizer.scene)
        s.applyStyle(StubeSaver.Style.EARTH)
        assertTrue(s.visualizer.scene is EarthScene)
        assertTrue(StubeSaver.centered(StubeSaver.Style.EARTH))
        s.applyStyle(StubeSaver.Style.FIREPLACE)
        assertTrue(s.visualizer.scene is FireScene)
        // rysowanie w trybie testów liczy klatkę od razu
        val b = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)
        s.visualizer.draw(Canvas(b))
        assertTrue(s.visualizer.scene!!.computed > 0)
        s.applyStyle(StubeSaver.Style.NEON_PEAKS)
        assertNull("scena zwolniona", s.visualizer.scene)
        assertEquals(listOf("Kominek – ogień", "Ziemia z kosmosu"), StubeSaver.Style.values().filter { it.scene }.map { it.label })
    }
}
