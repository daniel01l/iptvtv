package pl.iptv.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * (Po 7.45) Ruchome sceny wygaszacza STube ([StubeSaver.Style.FIREPLACE], [StubeSaver.Style.EARTH]).
 *
 * Obraz liczony jest w osobnym wątku ([SceneWorker]) do tablicy pikseli w niskiej rozdzielczości, a wątek główny tylko kopiuje
 * gotową klatkę do bitmapy i rysuje ją przeskalowaną z filtrowaniem (płynny obraz bez obciążania wątku interfejsu – tekst
 * i zegar wygaszacza nie przycinają). Dwie tablice: wątek tła pisze do jednej, główny czyta drugą ([swap] pod zamkiem).
 * Na słabszych urządzeniach ([DevicePerformanceProfile.uiLow]) mniejsza siatka i mniej klatek.
 */
abstract class SaverScene(protected val ctx: Context, val bw: Int, val bh: Int) {
    /** Klatki obliczeń na sekundę. */
    abstract val fps: Int
    /** true – widok odrysowywany co klatkę ekranu (cząstki); false – tylko po nowej klatce z wątku tła. */
    open val continuous: Boolean = false
    /** Głośność basu 0..1 (wygładzona) – scena może reagować na muzykę. */
    @Volatile var level = 0f
    @Volatile var host: View? = null

    private var work = IntArray(bw * bh)
    private var ready = IntArray(bw * bh)
    private val lock = Any()
    private var fresh = false
    protected val frame: Bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    /** Liczba obliczonych klatek (testy). */
    @Volatile var computed = 0; private set

    /** Przygotowanie danych (wątek tła, raz). false – scena jeszcze niegotowa. */
    protected open fun prepare(): Boolean = true
    /** Obliczenie klatki do [out] (wątek tła); [t] – czas sceny w s. */
    protected abstract fun compute(out: IntArray, t: Double, dt: Float)

    private var prepared = false
    private var t0 = 0L
    private var lastNs = 0L

    /** Jedna klatka obliczeń (wątek tła; w testach – od razu). */
    fun step() {
        if (!prepared) { prepared = prepare(); if (!prepared) return; t0 = System.nanoTime(); lastNs = t0 }
        val now = System.nanoTime()
        val dt = ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.12f); lastNs = now
        compute(work, (now - t0) / 1e9, dt)
        synchronized(lock) { val x = ready; ready = work; work = x; fresh = true }
        computed++
        host?.postInvalidateOnAnimation()
    }

    /** Testy: klatka w chwili [t] s (przygotowanie danych w razie potrzeby); null – dane niegotowe. */
    fun renderForTest(t: Double): IntArray? {
        if (!prepared) { prepared = prepare(); if (!prepared) return null }
        val o = IntArray(bw * bh); compute(o, t, 1f / fps)
        synchronized(lock) { System.arraycopy(o, 0, ready, 0, o.size); fresh = true }
        return o
    }

    /** Nowa klatka do bitmapy (wątek główny, przed rysowaniem). */
    protected fun swap(): Boolean = synchronized(lock) {
        if (!fresh) return false
        frame.setPixels(ready, 0, bw, 0, 0, bw, bh); fresh = false; true
    }

    /** Rysowanie sceny na całym widoku; [top] / [bottom] – pasy zajęte przez napisy. */
    abstract fun draw(c: Canvas, w: Float, h: Float, top: Float, bottom: Float, dt: Float)

    open fun release() { host = null }

    protected companion object {
        fun clamp255(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
        fun smoothstep(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3 - 2 * t) }
        /** Szum wartości (powtarzalny w osi X z okresem [px] komórek). */
        fun hash(x: Int, y: Int, seed: Int): Float {
            var h = x * 374761393 + y * 668265263 + seed * 1442695041
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f
        }
        fun noise(x: Float, y: Float, px: Int, seed: Int): Float {
            val xf = floor(x); val yf = floor(y)
            val ix = xf.toInt(); val iy = yf.toInt()
            val fx = x - xf; val fy = y - yf
            val sx = fx * fx * (3 - 2 * fx); val sy = fy * fy * (3 - 2 * fy)
            val x0 = Math.floorMod(ix, px); val x1 = Math.floorMod(ix + 1, px)
            val a = hash(x0, iy, seed); val b = hash(x1, iy, seed)
            val c = hash(x0, iy + 1, seed); val d = hash(x1, iy + 1, seed)
            return (a + (b - a) * sx) + ((c + (d - c) * sx) - (a + (b - a) * sx)) * sy
        }
        /** Szum fraktalny 0..1 (oktawy o podwajanej częstotliwości, okres X rośnie razem z nią). */
        fun fbm(x: Float, y: Float, px: Int, oct: Int, seed: Int): Float {
            var s = 0f; var a = 0.5f; var f = 1f; var n = 0f
            for (o in 0 until oct) { s += a * noise(x * f, y * f, px * f.toInt(), seed + o * 31); n += a; a *= 0.5f; f *= 2f }
            return s / n
        }
    }
}

/** Wątek obliczeń sceny: [SaverScene.step] co 1/fps s, do [stop]. */
class SceneWorker(private val scene: SaverScene) {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY + 2)
            val periodNs = 1_000_000_000L / scene.fps
            var next = System.nanoTime()
            while (running) {
                runCatching { scene.step() }.onFailure { android.util.Log.w("StubeSaver", "scena: ${it.message}") }
                next += periodNs
                val wait = next - System.nanoTime()
                if (wait > 0) try { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } catch (_: InterruptedException) { break }
                else next = System.nanoTime()           // za wolno – bez nadrabiania (bez serii klatek)
            }
        }, "StubeSaverScene").apply { isDaemon = true; start() }
    }

    fun stop() { running = false; thread?.interrupt(); thread = null }
}

/**
 * „Kominek”: zdjęcie kominka (od użytkownika) z ruchomymi płomieniami w miejscu nieruchomych – symulacja ciepła (unoszenie,
 * mieszanie, chłodzenie mapą szumu, podmuch) w siatce dopasowanej do pasa ognia na zdjęciu, polana ze zdjęcia przed ogniem,
 * migoczący żar węgli, iskry i drganie jasności całego obrazu. Przy muzyce ogień mocniej buzuje w rytm basu.
 */
class FireScene(ctx: Context, private val lowQ: Boolean) : SaverScene(ctx, if (lowQ) 112 else 176, if (lowQ) 140 else 220) {
    override val fps = if (lowQ) 24 else 30
    override val continuous = !lowQ
    private val gw = bw; private val gh = bh
    private val sub = if (lowQ) 2 else 3
    private val heat = IntArray(gw * (gh + 2))
    private val coolH = gh * 3
    private val cool = IntArray(gw * coolH)
    private val palette = IntArray(256)
    private val shift = IntArray(gh)
    private var scroll = 0
    private var intensity = 1f
    private val rnd = java.util.Random(7)

    init {
        // barwy płomienia jak na zdjęciu: pomarańczowe brzegi → żółć → prawie biały rdzeń; ciemne końce gasną (ADD)
        val stops = floatArrayOf(0.07f, 0.18f, 0.30f, 0.44f, 0.60f, 0.84f)
        val cols = arrayOf(intArrayOf(0, 0, 0), intArrayOf(120, 32, 2), intArrayOf(236, 108, 20), intArrayOf(255, 178, 70),
            intArrayOf(255, 226, 152), intArrayOf(255, 250, 232))
        for (i in 0 until 256) {
            val t = i / 255f
            if (t < stops[0]) { palette[i] = Color.BLACK; continue }
            var k = 0; while (k < stops.size - 2 && t > stops[k + 1]) k++
            val f = smoothstep(stops[k], stops[k + 1], t)
            val a = cols[k]; val b = cols[k + 1]
            palette[i] = Color.rgb((a[0] + (b[0] - a[0]) * f).toInt(), (a[1] + (b[1] - a[1]) * f).toInt(), (a[2] + (b[2] - a[2]) * f).toInt())
        }
        // mapa chłodzenia: szum ostrych „języków”, powtarzalny w osi Y (przewija się w kółko – bez szwu)
        val mean = 255f * 16 / (gh * 0.86f) * 0.95f
        val per = Math.round(coolH * 0.16f).coerceAtLeast(2); val sc = per.toFloat() / coolH
        for (y in 0 until coolH) for (x in 0 until gw) {
            val n = fbm(y * sc * 0.8f, x * sc * 1.6f, per, 4, 11)
            cool[y * gw + x] = (mean * (0.10f + 2.6f * n * n * n)).toInt()
        }
    }

    override fun prepare(): Boolean {
        if (photo == null) runCatching { buildPhoto() }.onFailure { android.util.Log.w("StubeSaver", "kominek: ${it.message}") }
        return true                                       // bez zdjęcia – sam ogień na czerni
    }

    override fun compute(out: IntArray, t: Double, dt: Float) {
        intensity += ((1f + 0.32f * level) - intensity) * 0.15f
        val tf = t.toFloat()
        val top = (4080 * intensity).toInt()
        repeat(sub) { s ->
            val ts = tf + s * 0.011f
            // źródło pod siatką: duży środkowy płomień i boczne języki jak na zdjęciu + „dysze” + migotanie
            for (row in gh until gh + 2) for (x in 0 until gw) {
                val u = x.toFloat() / gw
                // języki jak na zdjęciu: dwa wysokie w środku, mniejszy między nimi, boczne przy lewym i prawym polanie
                val base = 0.20f * exp(-((u - 0.5f) / 0.40f).pow(4)) + 1.05f * exp(-((u - 0.43f) / 0.07f).pow(2)) +
                    1.10f * exp(-((u - 0.60f) / 0.075f).pow(2)) + 0.70f * exp(-((u - 0.515f) / 0.05f).pow(2)) +
                    0.80f * exp(-((u - 0.13f) / 0.045f).pow(2)) + 0.75f * exp(-((u - 0.84f) / 0.05f).pow(2))
                val jets = noise(u * 34f + ts * 0.7f, row * 0.4f, 1 shl 20, 3)
                val n = 0.55f * jets * jets * 1.6f + 0.45f * noise(u * 8f - ts * 0.45f, 5f, 1 shl 20, 5)
                val v = (top * base * (0.36f + 1.15f * n)).toInt() - rnd.nextInt(900)
                heat[row * gw + x] = v.coerceIn(0, 4080)
            }
            val gust = sin(ts * 0.37f) * 0.22f + sin(ts * 0.91f + 1.3f) * 0.14f
            for (y in 0 until gh) shift[y] = Math.round(gust + 0.6f * sin(y * 0.09f + ts * 2.1f))
            val ci = if (intensity > 1f) 1f / intensity else 1f
            for (y in 0 until gh) {
                val o = shift[y]
                val b1 = (y + 1) * gw; val b2 = (y + 2) * gw; val cy = ((y + scroll) % coolH) * gw; val r0 = y * gw
                heat[r0] = 0; heat[r0 + gw - 1] = 0
                for (x in 1 until gw - 1) {
                    val xs = (x + o).coerceIn(1, gw - 2)
                    val sum = heat[b1 + xs - 1] + heat[b1 + xs] + heat[b1 + xs + 1] + heat[b2 + xs]
                    val v = (sum shr 2) - (cool[cy + x] * ci).toInt()
                    heat[r0 + x] = if (v < 0) 0 else v
                }
            }
            scroll = (scroll + 1) % coolH
        }
        val fadeRows = gh / 6; val baseRows = gh * 82 / 100
        for (y in 0 until gh) {
            val r0 = y * gw
            if (y >= baseRows) { val k = 256 - (y - baseRows) * 110 / (gh - baseRows); for (x in 0 until gw) out[r0 + x] = palette[(heat[r0 + x] shr 4) * k shr 8]; continue }
            if (y >= fadeRows) { for (x in 0 until gw) out[r0 + x] = palette[heat[r0 + x] shr 4]; continue }
            val k = y * 256 / fadeRows
            for (x in 0 until gw) out[r0 + x] = palette[(heat[r0 + x] shr 4) * k shr 8]
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Zdjęcie kominka (`assets/saver/fireplace.webp`, od użytkownika): nieruchome płomienie ze zdjęcia zastąpione ruchomymi.
    // Warstwy liczone raz w wątku obliczeń: tło bez płomieni, polana (przed ogniem) i dwie maski żaru (migotanie).

    private class Photo(val w: Int, val h: Int, val bg: Bitmap, val logs: Bitmap, val emberA: Bitmap, val emberB: Bitmap)
    @Volatile private var photo: Photo? = null
    /** Zdjęcie przygotowane (testy). */
    val layersReady get() = photo != null

    /** Wielokąty polan na zdjęciu (px zdjęcia 1280 × 723): lewe, środkowe, prawe, dolne prawe. */
    private val logPolys = arrayOf(
        floatArrayOf(362f, 500f, 378f, 468f, 500f, 400f, 602f, 342f, 612f, 420f, 560f, 472f, 472f, 540f, 442f, 598f, 372f, 592f),
        floatArrayOf(620f, 323f, 652f, 333f, 657f, 362f, 632f, 470f, 607f, 602f, 584f, 607f, 550f, 586f, 574f, 470f),
        floatArrayOf(654f, 352f, 692f, 343f, 800f, 420f, 917f, 500f, 917f, 562f, 872f, 598f, 800f, 560f, 700f, 474f, 660f, 442f),
        floatArrayOf(648f, 440f, 702f, 450f, 792f, 528f, 762f, 572f, 700f, 566f, 650f, 502f),
    )

    private fun buildPhoto() {
        val src = ctx.assets.open(PHOTO).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) } ?: return
        val pw = src.width; val ph = src.height
        val kx = pw / 1280f; val ky = ph / 723f
        val px = IntArray(pw * ph); src.getPixels(px, 0, pw, 0, 0, pw, ph); src.recycle()
        // maska polan (wygładzony wielokąt)
        val maskBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val path = Path()
        for (p in logPolys) { path.moveTo(p[0] * kx, p[1] * ky); var i = 2; while (i < p.size) { path.lineTo(p[i] * kx, p[i + 1] * ky); i += 2 }; path.close() }
        Canvas(maskBmp).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        val mask = IntArray(pw * ph); maskBmp.getPixels(mask, 0, pw, 0, 0, pw, ph); maskBmp.recycle()
        // płomienie na zdjęciu: jasne, ciepłe piksele w pasie ognia
        val fx0 = (FX0 - 30) * kx; val fx1 = (FX1 + 40) * kx; val fy0 = FY0 * ky; val fy1 = 545f * ky
        val wgt = FloatArray(pw * ph)
        for (y in 0 until ph) for (x in 0 until pw) {
            if (x < fx0 || x > fx1 || y < fy0 || y > fy1) continue
            val c = px[y * pw + x]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val lum = (r * 3 + g * 6 + b) / 10
            if (r < 120 || (r < b + 40 && lum < 200)) continue           // ciepłe jasne albo prawie białe (rdzeń)
            wgt[y * pw + x] = smoothstep(82f, 160f, lum.toFloat())
        }
        // poświata wokół płomieni też do usunięcia (rozmyta maska)
        val blur = boxBlur(boxBlur(wgt, pw, ph, (11 * kx).toInt().coerceAtLeast(2)), pw, ph, (8 * kx).toInt().coerceAtLeast(2))
        // kolor ściany za ogniem: znormalizowane rozmycie pikseli bez płomieni i polan (połowa rozdzielczości) – kolor z okolicy
        val hw = (pw + 1) / 2; val hh = (ph + 1) / 2
        val cr = FloatArray(hw * hh); val cg = FloatArray(hw * hh); val cb = FloatArray(hw * hh); val cw = FloatArray(hw * hh)
        for (y in 0 until ph) for (x in 0 until pw) {
            val i = y * pw + x
            val keep = (1f - min(1f, blur[i] * 2f)) * (1f - (mask[i] ushr 24) / 255f)
            if (keep <= 0f) continue
            val c = px[i]; val j = (y / 2) * hw + x / 2
            cr[j] += ((c shr 16) and 255) * keep; cg[j] += ((c shr 8) and 255) * keep; cb[j] += (c and 255) * keep; cw[j] += keep
        }
        val br = (22 * kx).toInt().coerceAtLeast(3)
        var fr = cr; var fg2 = cg; var fb = cb; var fwt = cw
        repeat(2) { fr = boxBlur(fr, hw, hh, br); fg2 = boxBlur(fg2, hw, hh, br); fb = boxBlur(fb, hw, hh, br); fwt = boxBlur(fwt, hw, hh, br) }
        val lr2 = FloatArray(hw * hh); val lg2 = FloatArray(hw * hh); val lb2 = FloatArray(hw * hh); val lw2 = FloatArray(hw * hh)
        for (y in 0 until ph) for (x in 0 until pw) {
            val i = y * pw + x
            val keep = ((mask[i] ushr 24) / 255f) * (1f - min(1f, blur[i] * 2.2f))
            if (keep <= 0f) continue
            val c = px[i]; val j = (y / 2) * hw + x / 2
            lr2[j] += ((c shr 16) and 255) * keep; lg2[j] += ((c shr 8) and 255) * keep; lb2[j] += (c and 255) * keep; lw2[j] += keep
        }
        val lbr = (9 * kx).toInt().coerceAtLeast(2)
        var gr = lr2; var gg3 = lg2; var gb = lb2; var gwt = lw2
        repeat(3) { gr = boxBlur(gr, hw, hh, lbr); gg3 = boxBlur(gg3, hw, hh, lbr); gb = boxBlur(gb, hw, hh, lbr); gwt = boxBlur(gwt, hw, hh, lbr) }
        fun logAt(x: Int, y: Int): Int {
            val j = (y / 2).coerceAtMost(hh - 1) * hw + (x / 2).coerceAtMost(hw - 1)
            val wv = gwt[j]
            if (wv < 1e-4f) return Color.rgb(30, 20, 14)
            return Color.rgb(clamp255((gr[j] / wv).toInt()), clamp255((gg3[j] / wv).toInt()), clamp255((gb[j] / wv).toInt()))
        }
        fun estAt(x: Int, y: Int): Int {
            val j = (y / 2).coerceAtMost(hh - 1) * hw + (x / 2).coerceAtMost(hw - 1)
            val wv = fwt[j]
            if (wv < 1e-4f) return Color.rgb(40, 22, 12)
            return Color.rgb(clamp255((fr[j] / wv).toInt()), clamp255((fg2[j] / wv * 0.97f).toInt()), clamp255((fb[j] / wv * 0.95f).toInt()))
        }
        val bg = IntArray(pw * ph); val lg = IntArray(pw * ph); val ea = IntArray(pw * ph); val eb = IntArray(pw * ph)
        for (y in 0 until ph) for (x in 0 until pw) {
            val i = y * pw + x
            val c = px[i]
            val m = (mask[i] ushr 24) / 255f
            val wv = max(wgt[i], min(1f, blur[i] * 2.6f))
            // tło: płomienie i ich poświata → kolor ściany (pod polanami bez znaczenia – zakryje je warstwa polan)
            bg[i] = if (wv > 0f) mixc(c, estAt(x, y), wv) else c
            // polana: piksele zdjęcia w wielokątach; płomienie ze zdjęcia przed polaną → zwęglone drewno
            if (m > 0f) {
                // płomień ze zdjęcia przed polaną – zastąpiony drewnem z sąsiedztwa
                val fw = min(1f, max(wgt[i], blur[i] * 1.8f))
                val lc = if (fw > 0f) mixc(c, logAt(x, y), fw) else c
                lg[i] = (((m * 255).toInt()) shl 24) or (lc and 0xFFFFFF)
            }
            // żar: pomarańczowe, jasne piksele w dolnej części (węgle, rozżarzone szczeliny polan)
            val ex = (x / kx - 655f) / 290f; val ey = (y / ky - 585f) / 58f
            val inCoals = ex * ex + ey * ey < 1f
            if (inCoals || (m > 0.5f && y > 430 * ky)) {
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                val e = smoothstep(120f, 225f, r.toFloat()) * smoothstep(1.4f, 2.3f, r / (g + 1f)) * (if (b < 110) 1f else 0f) * (if (inCoals) 1f else 0.7f)
                if (e > 0.02f) {
                    val nx = x / kx; val ny = y / ky
                    val ma = 0.30f + 0.95f * noise(nx * 0.045f, ny * 0.045f, 1 shl 20, 51)
                    val mb = 0.30f + 0.95f * noise(nx * 0.045f, ny * 0.045f, 1 shl 20, 57)
                    ea[i] = scaleC(c, e * ma * 0.75f); eb[i] = scaleC(c, e * mb * 0.75f)
                }
            }
        }
        photo = Photo(pw, ph, Bitmap.createBitmap(bg, pw, ph, Bitmap.Config.ARGB_8888), Bitmap.createBitmap(lg, pw, ph, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(ea, pw, ph, Bitmap.Config.ARGB_8888), Bitmap.createBitmap(eb, pw, ph, Bitmap.Config.ARGB_8888))
        host?.postInvalidateOnAnimation()
    }

    private fun mixc(a: Int, b: Int, t: Float): Int {
        val u = 1f - t
        return Color.rgb((((a shr 16) and 255) * u + ((b shr 16) and 255) * t).toInt(), (((a shr 8) and 255) * u + ((b shr 8) and 255) * t).toInt(),
            ((a and 255) * u + (b and 255) * t).toInt())
    }
    private fun scaleC(c: Int, k: Float): Int =
        Color.rgb(clamp255((((c shr 16) and 255) * k).toInt()), clamp255((((c shr 8) and 255) * k).toInt()), clamp255(((c and 255) * k).toInt()))

    /** Rozmycie pudełkowe (dwa przejścia: poziome i pionowe). */
    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        for (y in 0 until h) { var acc = 0f; val o = y * w
            for (x in -r..r) acc += src[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) { tmp[o + x] = acc / (2 * r + 1); acc += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)] } }
        for (x in 0 until w) { var acc = 0f
            for (y in -r..r) acc += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) { out[y * w + x] = acc / (2 * r + 1); acc += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x] } }
        return out
    }

    // --- rysowanie (wątek główny) ---
    private val add = PorterDuffXfermode(PorterDuff.Mode.ADD)
    private val firePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = add }
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = add; alpha = 26 }
    private val lightPaint = Paint().apply { xfermode = add }
    private val emberPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = add }
    private val layerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = add }
    private var sizeKey = 0L
    private val dst = RectF(); private val glowDst = RectF(); private val src = Rect(0, 0, bw, bh); private val photoDst = RectF()
    private var ps = 1f; private var pox = 0f; private var poy = 0f
    private val d = ctx.resources.displayMetrics.density

    private val maxSparks = if (lowQ) 20 else 48
    private val sx = FloatArray(maxSparks); private val sy = FloatArray(maxSparks)
    private val svx = FloatArray(maxSparks); private val svy = FloatArray(maxSparks)
    private val slife = FloatArray(maxSparks); private val sage = FloatArray(maxSparks); private val ssize = FloatArray(maxSparks)
    private var spawnAcc = 0f
    private var flick = 1f; private var flickT = 0f; private var fl = 1f
    private var shown = 0f
    private var filterK = -1

    /** Zdjęcie (1280 × 723) wypełnia ekran z przycięciem; płomienie i iskry w tych samych współrzędnych. */
    private fun mapX(x: Float) = pox + x * ps
    private fun mapY(y: Float) = poy + y * ps

    private fun layout(w: Float, h: Float) {
        val key = (w.toLong() shl 32) or h.toLong()
        if (key == sizeKey) return
        sizeKey = key
        ps = max(w / 1280f, h / 723f)
        pox = (w - 1280f * ps) / 2f; poy = (h - 723f * ps) / 2f
        photoDst.set(pox, poy, pox + 1280f * ps, poy + 723f * ps)
        dst.set(mapX(FX0), mapY(FY0), mapX(FX1), mapY(FY1))
        val fw = dst.width(); val fh = dst.height()
        glowDst.set(dst.left - fw * 0.10f, dst.top - fh * 0.05f, dst.right + fw * 0.10f, dst.bottom + fh * 0.03f)
        lightPaint.shader = RadialGradient(mapX(640f), mapY(380f), 700f * ps,
            intArrayOf(Color.rgb(255, 130, 50), Color.rgb(110, 40, 10), Color.TRANSPARENT), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas, w: Float, h: Float, top: Float, bottom: Float, dt: Float) {
        layout(w, h)
        swap()
        flickT -= dt
        if (flickT <= 0f) { flickT = 0.06f + Math.random().toFloat() * 0.12f; flick = 0.80f + Math.random().toFloat() * 0.30f + level * 0.25f }
        fl += (flick - fl) * min(1f, dt * 9f)
        val p = photo
        shown = if (p == null) 0f else if (StubeSaver.testMode) 1f else min(1f, shown + dt / 0.8f)
        c.drawColor(Color.BLACK)
        // jasność zdjęcia drga razem z ogniem (filtr zmieniany tylko przy innej wartości)
        val k = (200 + 55 * fl.coerceIn(0.6f, 1.15f)).toInt().coerceIn(0, 255)
        if (k != filterK) { filterK = k; layerPaint.colorFilter = android.graphics.LightingColorFilter(Color.rgb(k, (k * 0.97f).toInt(), (k * 0.93f).toInt()), 0) }
        layerPaint.alpha = (255 * shown).toInt()
        if (p != null) c.drawBitmap(p.bg, null, photoDst, layerPaint)
        lightPaint.alpha = (fl.coerceIn(0f, 1.2f) * 0.16f * 255 * shown).toInt().coerceIn(0, 255)
        c.drawRect(photoDst, lightPaint)
        c.drawBitmap(frame, src, glowDst, glowPaint)
        c.drawBitmap(frame, src, dst, firePaint)
        if (p != null) {
            c.drawBitmap(p.logs, null, photoDst, layerPaint)
            val tt = System.nanoTime() / 1e9f
            val ph = 0.5f + 0.5f * sin(tt * 0.9f) * cos(tt * 0.37f)
            val ek = fl.coerceIn(0.6f, 1.2f) * shown
            emberPaint.alpha = (255 * ek * (1f - ph * 0.85f)).toInt().coerceIn(0, 255); c.drawBitmap(p.emberA, null, photoDst, emberPaint)
            emberPaint.alpha = (255 * ek * (0.15f + ph * 0.85f)).toInt().coerceIn(0, 255); c.drawBitmap(p.emberB, null, photoDst, emberPaint)
        }
        drawSparks(c, dt)
    }

    private fun drawSparks(c: Canvas, dt: Float) {
        spawnAcc += dt * (if (lowQ) 4f else 7f) * (1f + level * 2.2f)
        while (spawnAcc >= 1f) {
            spawnAcc -= 1f
            val i = (0 until maxSparks).firstOrNull { sage[it] >= slife[it] } ?: break
            sx[i] = mapX(560f + Math.random().toFloat() * 160f); sy[i] = mapY(330f + Math.random().toFloat() * 80f)
            svx[i] = (Math.random().toFloat() - 0.5f) * 40f * d; svy[i] = -(70f + Math.random().toFloat() * 150f) * d
            slife[i] = 0.8f + Math.random().toFloat() * 1.8f; sage[i] = 0f; ssize[i] = (0.7f + Math.random().toFloat() * 1.2f) * d
        }
        val tt = System.nanoTime() / 1e9f
        for (i in 0 until maxSparks) {
            if (sage[i] >= slife[i]) continue
            sage[i] += dt
            svx[i] += sin(tt * 3f + i) * 30f * d * dt
            svy[i] *= (1f - 0.25f * dt)
            sx[i] += svx[i] * dt; sy[i] += svy[i] * dt
            val f = 1f - sage[i] / slife[i]
            val tw = 0.6f + 0.4f * sin(tt * 23f + i * 1.7f)
            sparkPaint.color = Color.argb((255 * f * tw).toInt().coerceIn(0, 255), 255, (140 + 90 * f).toInt(), (30 + 70 * f * f).toInt())
            c.drawCircle(sx[i], sy[i], ssize[i] * (0.5f + 0.5f * f), sparkPaint)
        }
    }

    override fun release() { super.release(); photo = null }

    private companion object {
        const val PHOTO = "saver/fireplace.webp"
        /** Pas płomieni na zdjęciu (px zdjęcia): podstawa schowana za polanami, szczyt przy górnej krawędzi otworu. */
        const val FX0 = 440f; const val FX1 = 840f; const val FY0 = 52f; const val FY1 = 565f
    }
}

/**
 * „Ziemia z kosmosu”: obracająca się kula z mapą NASA Blue Marble (dzień) i światłami miast (noc) – domena publiczna,
 * `assets/saver/earth_*.jpg` – chmury z szumu fraktalnego (inna prędkość niż ląd), terminator z miękkim przejściem,
 * odblask słońca na oceanach, rozpraszanie atmosferyczne na brzegu tarczy i poświata atmosfery, nachylenie osi, gwiazdy.
 * Rzutowanie kuli policzone raz na rozmiar (tablice współrzędnych i oświetlenia na piksel tarczy) – w każdej klatce tylko
 * przesunięcie długości geograficznej i próbkowanie tekstur (liniowo w poziomie – bez migotania przy obrocie).
 */
class EarthScene(ctx: Context, low: Boolean) : SaverScene(ctx, if (low) 300 else 460, if (low) 300 else 460) {
    override val fps = if (low) 20 else 30
    private val lowQ = low
    private val dsz = bw
    private var texW = 0; private var texH = 0; private var mask = 0
    private var day = IntArray(0)
    private var night = ByteArray(0)
    private val cw = if (low) 256 else 512; private val chh = cw / 2; private val cmask = cw - 1
    private val cloud = ByteArray(cw * chh)
    // tablice pikseli tarczy
    private var n = 0
    private lateinit var pos: IntArray; private lateinit var uFix: IntArray; private lateinit var vRow: IntArray; private lateinit var cRow: IntArray
    private lateinit var shade: IntArray; private lateinit var nightF: IntArray; private lateinit var spec: IntArray
    private lateinit var atmo: IntArray; private lateinit var alpha: IntArray; private lateinit var cloudLit: IntArray
    /** Gotowe tekstury (testy). */
    @Volatile var loaded = false; private set

    override fun prepare(): Boolean {
        val tex = Textures.get(ctx, lowQ) ?: return false
        texW = tex.w; texH = tex.h; mask = texW - 1; day = tex.day; night = tex.night
        buildClouds()
        buildDisc()
        loaded = true
        return true
    }

    /** Wspólne tekstury (zostają w pamięci tylko, dopóki ktoś ich używa – słabe odwołanie). */
    object Textures {
        class T(val w: Int, val h: Int, val day: IntArray, val night: ByteArray)
        private var cache: java.lang.ref.WeakReference<T>? = null
        private var cacheLow = false
        @Synchronized fun get(c: Context, low: Boolean): T? {
            cache?.get()?.let { if (cacheLow == low) return it }
            return runCatching {
                val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inSampleSize = if (low) 2 else 1 }
                val db = c.assets.open("saver/earth_day.jpg").use { BitmapFactory.decodeStream(it, null, o) } ?: return null
                val nb = c.assets.open("saver/earth_night.jpg").use { BitmapFactory.decodeStream(it, null, o) } ?: return null
                val w = db.width; val h = db.height
                val d = IntArray(w * h); db.getPixels(d, 0, w, 0, 0, w, h); db.recycle()
                val np = IntArray(nb.width * nb.height); nb.getPixels(np, 0, nb.width, 0, 0, nb.width, nb.height)
                val nwid = nb.width; val nhei = nb.height; nb.recycle()
                val nt = ByteArray(w * h)
                for (y in 0 until h) { val sy = y * nhei / h; for (x in 0 until w) nt[y * w + x] = (np[sy * nwid + x * nwid / w] and 0xFF).toByte() }
                // oceany: maska w kanale alfa, kolor pogłębiony (mapa ma płaski granat)
                for (i in d.indices) {
                    val p = d[i]; val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
                    if (b > 36 && b > r * 2 && b > g * 2) {
                        val k = (b - 40).coerceIn(0, 60)
                        d[i] = (0xFF shl 24) or (((r + 6) / 2) shl 16) or (((g + 26 + k / 4) * 3 / 4) shl 8) or ((b + 70) / 2 + 12)
                    } else d[i] = p and 0x00FFFFFF
                }
                T(w, h, d, nt).also { cache = java.lang.ref.WeakReference(it); cacheLow = low }
            }.onFailure { android.util.Log.w("StubeSaver", "tekstury Ziemi: ${it.message}") }.getOrNull()
        }
    }

    private fun buildClouds() {
        val p = 6
        for (y in 0 until chh) {
            val lat = (0.5f - (y + 0.5f) / chh) * 180f
            val band = (0.32f + 0.5f * exp(-(lat / 9f) * (lat / 9f)) + 0.62f * exp(-((abs(lat) - 52f) / 15f).pow(2)) - 0.18f * exp(-((abs(lat) - 25f) / 8f).pow(2)))
                .coerceIn(0.1f, 1f)
            for (x in 0 until cw) {
                val fx = x.toFloat() / cw * p; val fy = y.toFloat() / chh * p * 0.5f
                val wx = fbm(fx + 3.1f, fy, p, 3, 91) * 1.6f; val wy = fbm(fx, fy + 7.7f, p, 3, 93) * 1.1f
                val v = fbm(fx * 2f + wx * 2f, fy * 2f + wy, p * 2, if (lowQ) 4 else 6, 17)
                val dens = smoothstep(0.46f - 0.1f * band, 0.74f - 0.06f * band, v) * band
                cloud[y * cw + x] = (dens.coerceIn(0f, 1f) * 235).toInt().toByte()
            }
        }
    }

    private fun buildDisc() {
        val r = dsz / 2f - 1f; val c0 = dsz / 2f
        val camLat = Math.toRadians(14.0).toFloat(); val cl = cos(camLat); val sl = sin(camLat)
        // słońce z lewej z przodu, lekko z góry; połówkowy wektor dla odblasku
        var lx = -0.86f; var ly = 0.22f; var lz = 0.46f
        run { val m = sqrt(lx * lx + ly * ly + lz * lz); lx /= m; ly /= m; lz /= m }
        var hx = lx; var hy = ly; var hz = lz + 1f
        run { val m = sqrt(hx * hx + hy * hy + hz * hz); hx /= m; hy /= m; hz /= m }
        val idx = ArrayList<Int>()
        for (y in 0 until dsz) for (x in 0 until dsz) {
            val dx = x + 0.5f - c0; val dy = y + 0.5f - c0
            if (sqrt(dx * dx + dy * dy) < r + 0.5f) idx += y * dsz + x
        }
        n = idx.size
        pos = IntArray(n); uFix = IntArray(n); vRow = IntArray(n); cRow = IntArray(n); shade = IntArray(n); nightF = IntArray(n)
        spec = IntArray(n); atmo = IntArray(n); alpha = IntArray(n); cloudLit = IntArray(n)
        for (k in 0 until n) {
            val p = idx[k]; pos[k] = p
            val px = p % dsz; val py = p / dsz
            val dx = px + 0.5f - c0; val dy = py + 0.5f - c0
            val dist = sqrt(dx * dx + dy * dy)
            alpha[k] = ((r + 0.5f - dist).coerceIn(0f, 1f) * 255).toInt()
            val rr = min(dist, r * 0.9995f)
            val nx = if (dist > 0f) dx / dist * rr / r else 0f
            val ny = -(if (dist > 0f) dy / dist * rr / r else 0f)
            val nz = sqrt(max(0f, 1f - nx * nx - ny * ny))
            // do układu planety (obrót wokół osi X o szerokość kamery)
            val y2 = ny * cl + nz * sl; val z2 = -ny * sl + nz * cl
            val lat = asin(y2.coerceIn(-1f, 1f)); val lon = atan2(nx, z2)
            val u = ((lon / (2 * Math.PI) + 0.5) * texW).coerceIn(0.0, texW - 1e-3)
            uFix[k] = (u * 65536).toInt()
            val v = ((0.5 - lat / Math.PI) * texH).toInt().coerceIn(0, texH - 1)
            vRow[k] = v * texW
            cRow[k] = (v * chh / texH).coerceIn(0, chh - 1) * cw
            val diff = nx * lx + ny * ly + nz * lz
            val dayF = smoothstep(-0.12f, 0.22f, diff)
            val lit = 0.035f + 0.965f * max(0f, diff).pow(0.85f) * 1.12f
            shade[k] = (min(lit, 1.15f) * dayF * 256).toInt().coerceAtLeast(6)
            nightF[k] = (smoothstep(0.08f, -0.16f, diff) * 256).toInt()
            val nh = max(0f, nx * hx + ny * hy + nz * hz)
            spec[k] = (nh.pow(55f) * 170f * dayF + nh.pow(9f) * 18f * dayF).toInt()
            cloudLit[k] = (min(1f, 0.04f + max(0f, diff) * 1.08f) * 248 * dayF + 5).toInt()
            // rozpraszanie: błękit przy brzegu, cieplejszy na granicy dnia i nocy
            val rim = (1f - nz).pow(2.6f)
            val litRim = smoothstep(-0.25f, 0.35f, diff)
            val term = exp(-((diff - 0.02f) / 0.09f) * ((diff - 0.02f) / 0.09f)) * 0.35f
            val ar = (rim * litRim * 70f + term * 40f).toInt(); val ag = (rim * litRim * 140f + term * 18f).toInt(); val ab = (rim * litRim * 255f + term * 6f).toInt()
            atmo[k] = (clamp255(ar) shl 16) or (clamp255(ag) shl 8) or clamp255(ab)
        }
    }

    override fun compute(out: IntArray, t: Double, dt: Float) {
        // obrót: pełny w ok. 4 min; chmury nieco szybciej (wiatr)
        val rot = (((t / ROTATION_S) % 1.0) * texW * 65536).toInt()
        val crot = (((t / CLOUD_ROTATION_S) % 1.0) * cw * 65536).toInt()
        val shiftC = Integer.numberOfTrailingZeros(texW / cw)
        val nb = night; val dy = day; val cl = cloud
        val boost = (level * 40f).toInt()
        for (k in 0 until n) {
            val u = uFix[k] + rot
            val ui = (u ushr 16) and mask; val f = (u ushr 8) and 255; val g = 256 - f
            val row = vRow[k]
            val i0 = row + ui; val i1 = row + ((ui + 1) and mask)
            val c0 = dy[i0]; val c1 = dy[i1]
            var r = (((c0 shr 16) and 255) * g + ((c1 shr 16) and 255) * f) shr 8
            var gg = (((c0 shr 8) and 255) * g + ((c1 shr 8) and 255) * f) shr 8
            var b = ((c0 and 255) * g + (c1 and 255) * f) shr 8
            val cu = (uFix[k] ushr shiftC) + crot
            val cui = (cu ushr 16) and cmask; val cf = (cu ushr 8) and 255
            val crow = cRow[k]
            val cld = ((cl[crow + cui].toInt() and 255) * (256 - cf) + (cl[crow + ((cui + 1) and cmask)].toInt() and 255) * cf) shr 8
            val sh = shade[k]
            r = r * sh shr 8; gg = gg * sh shr 8; b = b * sh shr 8
            if ((c0 ushr 24) != 0) { val sp = spec[k] * (255 - cld) shr 8; r += sp * 7 / 8; gg += sp * 15 / 16; b += sp }
            val cv = cloudLit[k]
            r += (cv - r) * cld shr 8; gg += (cv - gg) * cld shr 8; b += (cv + 4 - b) * cld shr 8
            val nf = nightF[k]
            if (nf > 0) {
                var nl = ((nb[i0].toInt() and 255) * g + (nb[i1].toInt() and 255) * f) shr 8
                nl = (nl * nf shr 8) * (255 - cld) shr 8
                r += nl; gg += nl * 190 shr 8; b += nl * 110 shr 8
            }
            val a = atmo[k]
            r += (a shr 16) and 255; gg += (a shr 8) and 255; b += (a and 255) + (if (boost > 0) ((a and 255) * boost shr 8) else 0)
            out[pos[k]] = (alpha[k] shl 24) or (clamp255(r) shl 16) or (clamp255(gg) shl 8) or clamp255(b)
        }
    }

    // --- rysowanie ---
    private val planetPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sunHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPaints = Array(4) { i -> Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; color = Color.argb(70 + i * 55, 220, 228, 255) } }
    private val twinklePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val nebulaPaint = Paint()
    private var stars: Array<FloatArray> = emptyArray()
    private var twinkle = FloatArray(0)
    private var key = 0L
    private var pcx = 0f; private var pcy = 0f; private var pr = 0f
    private val pdst = RectF()
    private var shown = false; private var fade = 0f

    private fun layout(w: Float, h: Float, top: Float, bottom: Float) {
        val k = (w.toLong() shl 40) or (h.toLong() shl 20) or ((top.toLong() and 0x3FF) shl 10) or (bottom.toLong() and 0x3FF)
        if (k == key) return
        key = k
        pcx = w / 2f; pcy = (top + h - bottom) / 2f
        pr = min((h - top - bottom) / 2f * 0.9f, w * 0.31f).coerceAtLeast(min(w, h) * 0.18f)
        pdst.set(pcx - pr, pcy - pr, pcx + pr, pcy + pr)
        haloPaint.shader = RadialGradient(pcx, pcy, pr * 1.14f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(60, 90, 160, 255), Color.argb(18, 70, 130, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.86f, 0.882f, 0.93f, 1f), Shader.TileMode.CLAMP)
        // jaśniejsza poświata od strony słońca (lewa góra – przed nachyleniem osi)
        sunHaloPaint.shader = RadialGradient(pcx - pr * SUN_OFF, pcy - pr * SUN_OFF * 0.25f, pr * 1.12f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(170, 140, 195, 255), Color.argb(50, 90, 150, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.86f, 0.895f, 0.94f, 1f), Shader.TileMode.CLAMP)
        nebulaPaint.shader = LinearGradient(0f, h, w, 0f, intArrayOf(Color.rgb(2, 3, 8), Color.rgb(10, 8, 24), Color.rgb(3, 4, 10)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        val rnd = java.util.Random(42)
        val count = ((w * h) / 2600f).toInt().coerceIn(200, if (lowQ) 400 else 900)
        val lists = Array(4) { ArrayList<Float>() }
        repeat(count) {
            val x = rnd.nextFloat() * w; val y = rnd.nextFloat() * h
            val dx = x - pcx; val dy = y - pcy
            if (dx * dx + dy * dy < pr * pr * 1.3f) return@repeat
            val b = rnd.nextFloat().pow(3f)
            val bucket = (b * 3.99f).toInt()
            lists[bucket] += x; lists[bucket] += y
        }
        stars = Array(4) { lists[it].toFloatArray() }
        for (i in 0 until 4) starPaints[i].strokeWidth = (0.9f + i * 0.45f) * ctx.resources.displayMetrics.density
        twinkle = FloatArray(14 * 3).also { a ->
            var i = 0
            while (i < a.size) {
                val x = rnd.nextFloat() * w; val y = rnd.nextFloat() * h
                val dx = x - pcx; val dy = y - pcy
                if (dx * dx + dy * dy < pr * pr * 1.5f) continue
                a[i] = x; a[i + 1] = y; a[i + 2] = rnd.nextFloat() * 6.28f; i += 3
            }
        }
    }

    override fun draw(c: Canvas, w: Float, h: Float, top: Float, bottom: Float, dt: Float) {
        layout(w, h, top, bottom)
        c.drawRect(0f, 0f, w, h, nebulaPaint)
        for (i in 0 until 4) if (stars[i].isNotEmpty()) c.drawPoints(stars[i], starPaints[i])
        val tt = System.nanoTime() / 1e9f
        val dd = ctx.resources.displayMetrics.density
        for (i in twinkle.indices step 3) {
            val a = 0.35f + 0.65f * (0.5f + 0.5f * sin(tt * 1.3f + twinkle[i + 2]))
            twinklePaint.color = Color.argb((230 * a).toInt(), 235, 240, 255)
            c.drawCircle(twinkle[i], twinkle[i + 1], 1.5f * dd, twinklePaint)
        }
        if (swap()) shown = true
        if (!shown) return
        fade = if (StubeSaver.testMode) 1f else min(1f, fade + dt / 1.2f)
        val ha = (255 * fade).toInt()
        haloPaint.alpha = ha; c.drawCircle(pcx, pcy, pr * 1.14f, haloPaint)
        c.save()
        c.rotate(-AXIAL_TILT, pcx, pcy)
        sunHaloPaint.alpha = ha; c.drawCircle(pcx - pr * SUN_OFF, pcy - pr * SUN_OFF * 0.25f, pr * 1.12f, sunHaloPaint)
        planetPaint.alpha = ha
        c.drawBitmap(frame, null, pdst, planetPaint)
        c.restore()
    }

    companion object {
        const val ROTATION_S = 240.0
        const val CLOUD_ROTATION_S = 200.0
        const val AXIAL_TILT = 18f
        /** Przesunięcie jasnej poświaty w stronę słońca (ułamek promienia) – po nocnej stronie schowana za kulą. */
        const val SUN_OFF = 0.07f
    }
}
