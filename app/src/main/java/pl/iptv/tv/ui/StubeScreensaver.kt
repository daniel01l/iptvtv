package pl.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.YtLyrics
import kotlin.math.cos
import kotlin.math.sin

/**
 * (7.34) Wygaszacz STube z equalizerem: style, kolory (z okładki utworu albo z aktywnego motywu), ochrona matrycy przed
 * wypaleniem (powolne przesuwanie napisów co [DRIFT_MS]) i bieżąca linijka zsynchronizowanego tekstu.
 */
object StubeSaver {
    /** (7.45) Czas bezczynności do wygaszacza (min; 0 – nigdy) – opcje odtwarzania i Ustawienia. */
    val TIMES = listOf(0, 1, 3, 5, 10, 25)
    const val TIME_TITLE = "Wygaszacz po bezczynności"
    fun timeLabel(min: Int): String = if (min <= 0) "Nigdy" else "$min min"
    /** Pozycja zapisanego czasu na liście (dawne wartości 2 / 15 / 30 – najbliższa). */
    fun timeIndex(min: Int = pl.iptv.tv.data.Prefs.ytAmbientMin): Int = TIMES.indices.minByOrNull { kotlin.math.abs(TIMES[it] - min) } ?: 3
    /** Style equalizera (kolejność = zapis w [Prefs.ytSaverStyle]). */
    enum class Style(val label: String, val scene: Boolean = false) {
        NEON_PEAKS("Słupki Neon + Szczyty"),
        MIRROR_WAVE("Lustrzana Fala"),
        PULSAR("Pulsar Kołowy"),
        OLED_MINIMAL("OLED Minimal"),
        /** (Po 7.45) Ruchome sceny ([SaverScene]) – ogień reaguje na bas. */
        FIREPLACE("Kominek – ogień", true),
        EARTH("Ziemia z kosmosu", true),
    }
    /** Styl z napisami jak w „Pulsarze” (obraz na środku, tytuł pod nim, tekst u góry). */
    fun centered(s: Style) = s == Style.PULSAR || s == Style.EARTH

    const val STYLE_TITLE = "Styl wygaszacza"
    const val MUSIC_TOGGLE = "Wygaszacz z equalizerem podczas muzyki"
    const val MUSIC_NOTE = "W trybie muzycznym STube wygaszacz włącza się także podczas odtwarzania (po tym samym czasie bez pilota / dotyku): equalizer w rytm muzyki, tytuł, postęp i bieżący wers tekstu. Dowolny klawisz albo dotknięcie wraca do odtwarzacza – muzyka gra dalej."
    const val HINT = "dowolny klawisz / dotknięcie – powrót"
    /** Co tyle napisy zmieniają położenie (ochrona OLED / MiniLED), przesunięcie trwa [DRIFT_ANIM_MS]. */
    const val DRIFT_MS = 45_000L
    const val DRIFT_ANIM_MS = 4_000L
    const val DRIFT_X_DP = 28; const val DRIFT_Y_DP = 18
    const val TICK_MS = 500L
    /** (Po 7.40) Odświeżanie samego wersu tekstu / napisu – częściej niż reszty ekranu (wers zmienia się w swoim czasie, nie do 0,5 s później). */
    const val TEXT_TICK_MS = 100L
    /** Wyprzedzenie wersu – jak w oknie „Tekst” trybu muzycznego (wers pojawia się tuż przed śpiewem). */
    const val LYRIC_LEAD_MS = 250L
    const val SAVER_TILE = "Wygaszacz"

    /**
     * Czas piosenki (oś tekstu) dla pozycji filmu [videoPos] – ta sama reguła co okno „Tekst” ([YtMusicStage]): wyprzedzenie
     * [LYRIC_LEAD_MS], ręczne przesunięcie synchronizacji [delayMs] i długość fragmentów pominiętych przed tą pozycją przez
     * SponsorBlock ([skippedBefore] z [skippedTotal] w całym filmie) – liczona tylko, gdy przybliża długość filmu [durMs] do
     * długości tekstu [lyricLenSec] (albo któraś jest nieznana).
     */
    fun songPos(videoPos: Long, delayMs: Long, skippedBefore: Long, skippedTotal: Long, durMs: Long, lyricLenSec: Double): Long {
        val len = (lyricLenSec * 1000).toLong()
        val aware = skippedTotal > 0 && (len <= 0 || durMs <= 0 || Math.abs(durMs - skippedTotal - len) < Math.abs(durMs - len))
        return videoPos + LYRIC_LEAD_MS - delayMs - (if (aware) skippedBefore else 0)
    }
    /** Testy (Robolectric): bez pętli klatek i animacji przesunięcia. */
    @Volatile var testMode = false
    const val TAG = "stube_saver"; const val TAG_LYRIC = "stube_saver_lyric"; const val TAG_STYLE = "stube_saver_style"

    val style: Style get() = Style.values().let { it[Prefs.ytSaverStyle.coerceIn(0, it.size - 1)] }

    /** Następny styl (przycisk w wygaszaczu na ekranie dotykowym, opcje odtwarzacza). */
    fun nextStyle(): Style { Prefs.ytSaverStyle = (style.ordinal + 1) % Style.values().size; return style }

    /** Przesunięcie napisów w kroku [step] (−1..1 w obu osiach): kolejne kroki – inne miejsce, powtarza się po 8 krokach. */
    fun drift(step: Int): Pair<Float, Float> {
        val s = ((step % 8) + 8) % 8
        return cos(s * Math.PI / 4).toFloat() to sin(s * Math.PI * 3 / 4).toFloat()
    }

    /** Bieżący wers: ostatni o czasie ≤ [posMs]; przed pierwszym wersem / bez tekstu – null. */
    fun lyricAt(lines: List<YtLyrics.Line>, posMs: Long): String? {
        var lo = 0; var hi = lines.size - 1; var at = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (lines[mid].ms <= posMs) { at = mid; lo = mid + 1 } else hi = mid - 1 }
        return lines.getOrNull(at)?.text?.takeIf { it.isNotBlank() }
    }

    /** Kolory equalizera z aktywnego motywu: akcent i kolor zaznaczenia (v2 – błękitna ramka fokusu). */
    fun themeColors(): IntArray {
        val a = Ui.accent or 0xFF000000.toInt()
        val b = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else Ui.focus or 0xFF000000.toInt()
        return intArrayOf(a, if (b == a) shiftHue(a, 40f) else b)
    }

    /**
     * Kolory z okładki: dominujący nasycony odcień (średnia odcieni ważona nasyceniem i jasnością) w żywej, jasnej wersji
     * oraz odcień przesunięty o 38°. Okładka szara / czarno-biała – null (kolory motywu).
     */
    fun coverColors(bm: Bitmap?): IntArray? {
        val small = runCatching { Bitmap.createScaledBitmap(bm ?: return null, 12, 12, true) }.getOrNull() ?: return null
        val hsv = FloatArray(3); var x = 0.0; var y = 0.0; var weight = 0.0
        for (py in 0 until small.height) for (px in 0 until small.width) {
            Color.colorToHSV(small.getPixel(px, py), hsv)
            val w = (hsv[1] * hsv[2]).toDouble()
            x += cos(Math.toRadians(hsv[0].toDouble())) * w; y += sin(Math.toRadians(hsv[0].toDouble())) * w; weight += w
        }
        if (weight / (small.width * small.height) < 0.08) return null
        val hue = ((Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0).toFloat()
        return intArrayOf(Color.HSVToColor(floatArrayOf(hue, 0.72f, 1f)), Color.HSVToColor(floatArrayOf((hue + 38f) % 360f, 0.8f, 0.95f)))
    }

    fun shiftHue(color: Int, by: Float): Int {
        val hsv = FloatArray(3); Color.colorToHSV(color, hsv); hsv[0] = (hsv[0] + by + 360f) % 360f
        return Color.HSVToColor(hsv)
    }

    fun time(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

    // ---------------- (7.40) tekst na wygaszaczu: wers piosenki albo napisy filmu ----------------

    const val TEXT_TOGGLE = "Tekst piosenki / napisy na wygaszaczu"
    const val TEXT_NOTE = "Pod equalizerem: bieżący wers zsynchronizowanego tekstu piosenki, a przy filmach – napisy wideo (gdy film je ma). Tekst ma własne miejsce w każdym stylu – nie nachodzi na equalizer."
    const val TAG_TEXT = "stube_saver_text"
    /** Ostatni wers tekstu zostaje na ekranie najwyżej tyle (koniec utworu / długa przerwa). */
    const val LYRIC_HOLD_MS = 10_000L
    /** Napisy generowane automatycznie: krótsze kwestie to tylko przejścia między wierszami. */
    const val ROLL_MIN_MS = 60L

    /** Kwestia tekstu na wygaszaczu: widoczna od [startMs] do [endMs]. */
    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    val textOn: Boolean get() = runCatching { Prefs.ytSaverText }.getOrDefault(true)

    /** Kwestia trwająca w [posMs] (wyszukiwanie binarne po początku); przerwa między kwestiami – null. */
    fun cueAt(cues: List<Cue>, posMs: Long): String? {
        var lo = 0; var hi = cues.size - 1; var at = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (cues[mid].startMs <= posMs) { at = mid; lo = mid + 1 } else hi = mid - 1 }
        return cues.getOrNull(at)?.takeIf { posMs < it.endMs }?.text
    }

    /** Wersy zsynchronizowanego tekstu: każdy trwa do następnego (pusty wers = przerwa instrumentalna), ostatni – [LYRIC_HOLD_MS]. */
    fun fromLyrics(lines: List<YtLyrics.Line>): List<Cue> {
        val out = ArrayList<Cue>(lines.size)
        for (i in lines.indices) {
            val t = lines[i].text.trim(); if (t.isEmpty()) continue
            val end = lines.getOrNull(i + 1)?.ms ?: (lines[i].ms + LYRIC_HOLD_MS)
            if (end > lines[i].ms) out += Cue(lines[i].ms, minOf(end, lines[i].ms + 3 * LYRIC_HOLD_MS), t)
        }
        return out
    }

    private val SPACES = Regex("""\s+""")

    /**
     * Napisy filmu → kwestie (najwyżej 2 wiersze). Napisy automatyczne YouTube są „przewijane”: każda kwestia powtarza
     * poprzedni wiersz i dopisuje nowy, a między nimi są kwestie-przejścia po kilkanaście ms – tutaj zostaje tylko nowy wiersz
     * (bez powtórzeń i migotania). [rolling] – wymuszenie; inaczej rozpoznawane po udziale krótkich kwestii.
     */
    fun fromSubtitles(lines: List<pl.iptv.tv.data.StremioSubs.Line>, rolling: Boolean = false): List<Cue> {
        if (lines.isEmpty()) return emptyList()
        val roll = rolling || lines.count { it.endMs - it.startMs < ROLL_MIN_MS } * 5 >= lines.size
        val out = ArrayList<Cue>(lines.size)
        var prev: List<String> = emptyList()
        for (l in lines) {
            val rows = l.text.lines().map { SPACES.replace(it, " ").trim() }.filter { it.isNotEmpty() }
            if (rows.isEmpty()) continue
            if (!roll) { if (l.endMs > l.startMs) out += Cue(l.startMs, l.endMs, rows.take(2).joinToString("\n")); continue }
            val fresh = rows.filter { it !in prev }
            prev = rows
            if (l.endMs - l.startMs < ROLL_MIN_MS || fresh.isEmpty()) continue
            out += Cue(l.startMs, l.endMs, fresh.takeLast(2).joinToString("\n"))
        }
        // nowy wiersz zostaje do pojawienia się następnego (w oryginale znika na czas przejścia)
        if (roll) for (i in 0 until out.size - 1) { val gap = out[i + 1].startMs - out[i].endMs; if (gap in 1..400) out[i] = out[i].copy(endMs = out[i + 1].startMs) }
        return out
    }

    /**
     * Napisy filmu na wygaszacz: język zapamiętany w odtwarzaczu ([preferred]), język STube ([hl]), polski, angielski – w każdym
     * najpierw napisy autora, potem automatyczne; inaczej pierwsze napisy autora / pierwsze z listy.
     */
    fun pickSubtitle(list: List<pl.iptv.tv.data.YtSubtitle>, preferred: String, hl: String): pl.iptv.tv.data.YtSubtitle? {
        if (list.isEmpty()) return null
        for (code in listOf(preferred, hl, "pl", "en").filter { it.isNotBlank() }.distinct()) {
            val same = list.filter { it.lang.startsWith(code.take(2), true) }
            (same.firstOrNull { !it.auto } ?: same.firstOrNull())?.let { return it }
        }
        return list.firstOrNull { !it.auto } ?: list.first()
    }
}

/**
 * (7.34) Płótno equalizera: paski rysowane bezpośrednio na [Canvas] w `onDraw` (jedna warstwa, bez układania widoków i bez
 * tworzenia obiektów w klatce – pędzle, prostokąty i gradienty powstają raz / przy zmianie rozmiaru lub kolorów), odświeżane
 * z częstotliwością ekranu tylko wtedy, gdy widok jest na ekranie. Poziomy pasm: [StubeAudioSpectrumAnalyzer.frame].
 */
class StubeScreensaverVisualizer(c: Context) : View(c) {
    var style: StubeSaver.Style = StubeSaver.style
        set(v) { field = v; shaderKey = 0; updateScene(); invalidate() }

    /** (Po 7.45) Scena ruchoma dla stylów [StubeSaver.Style.scene] – liczona w wątku tła ([SceneWorker]) tylko na ekranie. */
    var scene: SaverScene? = null; private set
    private var worker: SceneWorker? = null
    private var bass = 0f

    private fun updateScene() {
        val want = style.takeIf { it.scene && isAttachedToWindow }
        val cur = scene
        val ok = cur != null && want != null && ((want == StubeSaver.Style.FIREPLACE) == (cur is FireScene))
        if (ok) return
        worker?.stop(); worker = null; cur?.release(); scene = null
        if (want == null) return
        val s = runCatching {
            if (want == StubeSaver.Style.FIREPLACE) FireScene(context, low) else EarthScene(context, low)
        }.getOrNull() ?: return
        s.host = this; scene = s
        if (!StubeSaver.testMode) worker = SceneWorker(s).also { it.start() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); updateScene() }
    override fun onDetachedFromWindow() { worker?.stop(); worker = null; scene?.release(); scene = null; super.onDetachedFromWindow() }
    /** Odtwarzanie trwa (false – paski opadają do zera). */
    var playing: () -> Boolean = { false }
    var cover: Bitmap? = null
        set(v) { field = v; coverShader = v?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
    private var c1 = Color.WHITE; private var c2 = Color.WHITE

    fun setColors(a: Int, b: Int) { c1 = a; c2 = b; shaderKey = 0; invalidate() }

    /**
     * (7.40) Pasy ekranu zajęte przez napisy (px od górnej / dolnej krawędzi) – equalizer rysuje się wyłącznie między nimi,
     * więc tytuł, postęp i tekst nigdy na niego nie nachodzą ([StubeScreensaver] liczy je dla każdego stylu z wymiarów napisów).
     */
    var topInset = 0f
        set(v) { if (v != field) { field = v; shaderKey = 0; invalidate() } }
    var bottomInset = 0f
        set(v) { if (v != field) { field = v; shaderKey = 0; invalidate() } }

    private fun neonBase(h: Float) = h - maxOf(bottomInset, h * 0.14f)
    private fun neonMax(h: Float) = minOf(h * 0.52f, neonBase(h) - topInset - 14f * d).coerceAtLeast(h * 0.12f)
    private fun mirrorMid(h: Float) = (topInset + h - bottomInset) / 2f
    private fun mirrorMax(h: Float) = minOf(h * 0.33f, (h - bottomInset - topInset) / 2f - 8f * d).coerceAtLeast(h * 0.08f)

    /**
     * Koło „Pulsar”: środek dokładnie w środku ekranu i promień zewnętrzny (koniec najdłuższych promieni) mieszczący się między
     * pasami napisów – [cx, cy, promień].
     */
    fun pulsarGeometry(w: Float, h: Float): FloatArray {
        val rOut = minOf(h / 2f - maxOf(topInset, bottomInset), w * 0.36f).coerceAtLeast(minOf(w, h) * 0.2f)
        return floatArrayOf(w / 2f, h / 2f, rOut)
    }

    /** Liczba narysowanych klatek i ostatnie poziomy (testy). */
    var frames = 0; private set
    var lastBands: FloatArray? = null; private set

    private val low get() = DevicePerformanceProfile.uiLow
    private val d = resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cap = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bg = Paint()
    private val rect = RectF()
    private val matrix = Matrix()
    private var coverShader: BitmapShader? = null
    private var shaderKey = 0
    private val peaks = FloatArray(StubeAudioSpectrumAnalyzer.BANDS)
    private val peakVel = FloatArray(StubeAudioSpectrumAnalyzer.BANDS)
    private var lastNs = 0L
    private var angle = 0f

    private fun mix(a: Int, b: Int, t: Float): Int {
        val u = 1f - t
        return Color.argb(255, (Color.red(a) * u + Color.red(b) * t).toInt(), (Color.green(a) * u + Color.green(b) * t).toInt(), (Color.blue(a) * u + Color.blue(b) * t).toInt())
    }
    private fun dim(c: Int, f: Float) = Color.argb(255, (Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())

    /** Gradienty zależne od rozmiaru, stylu i kolorów – tworzone tylko przy zmianie. */
    private fun ensureShaders(w: Float, h: Float) {
        val key = 31 * (31 * (31 * w.toInt() + h.toInt()) + c1) + c2 + style.ordinal * 7919
        if (key == shaderKey) return
        shaderKey = key
        when (style) {
            StubeSaver.Style.NEON_PEAKS -> {
                bar.shader = LinearGradient(0f, neonBase(h), 0f, neonBase(h) - neonMax(h), c2, c1, Shader.TileMode.CLAMP)
                bg.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(dim(c1, 0.10f), Color.BLACK, dim(c2, 0.16f)), null, Shader.TileMode.CLAMP)
            }
            StubeSaver.Style.MIRROR_WAVE -> {
                bar.shader = LinearGradient(0f, mirrorMid(h) - mirrorMax(h), 0f, mirrorMid(h) + mirrorMax(h), intArrayOf(c2, c1, c2), null, Shader.TileMode.CLAMP)
                bg.shader = LinearGradient(0f, 0f, w, h, intArrayOf(dim(c2, 0.12f), Color.BLACK, dim(c1, 0.12f)), null, Shader.TileMode.CLAMP)
            }
            StubeSaver.Style.PULSAR -> {
                bar.shader = null
                bg.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(Color.BLACK, dim(c1, 0.14f)), null, Shader.TileMode.CLAMP)
            }
            else -> { bar.shader = null; bg.shader = null }
        }
        glow.shader = bar.shader; glow.alpha = 46
        cap.color = if (style == StubeSaver.Style.NEON_PEAKS) Color.WHITE else c1
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastNs = now
        val play = playing()
        val bands = StubeAudioSpectrumAnalyzer.frame(now, play)
        lastBands = bands; frames++
        scene?.let { sc ->
            // bas (pierwsze pasma) – wygładzony, do reakcji sceny na muzykę
            var lv = 0f; val nb = minOf(6, bands.size); for (i in 0 until nb) lv += bands[i]
            lv = if (nb > 0) lv / nb else 0f
            bass += (lv - bass) * (if (lv > bass) 0.35f else 0.08f)
            sc.level = if (play) bass.coerceIn(0f, 1f) else 0f
            if (StubeSaver.testMode) sc.step()
            sc.draw(canvas, w, h, topInset, bottomInset, dt)
            if (sc.continuous && isShown && !StubeSaver.testMode) postInvalidateOnAnimation()
            return
        }
        ensureShaders(w, h)
        if (style == StubeSaver.Style.OLED_MINIMAL) canvas.drawColor(Color.BLACK) else canvas.drawRect(0f, 0f, w, h, bg)
        when (style) {
            StubeSaver.Style.NEON_PEAKS -> drawNeon(canvas, w, h, bands, dt)
            StubeSaver.Style.MIRROR_WAVE -> drawMirror(canvas, w, h, bands)
            StubeSaver.Style.PULSAR -> drawPulsar(canvas, w, h, bands, dt, play)
            StubeSaver.Style.OLED_MINIMAL -> drawOled(canvas, w, h, bands)
            else -> canvas.drawColor(Color.BLACK)          // scena niegotowa (np. styl zmieniony przed dołączeniem)
        }
        if (isShown && !StubeSaver.testMode) postInvalidateOnAnimation()
    }

    /** Pionowe paski z gradientem i znaczniki szczytów opadające z grawitacją. */
    private fun drawNeon(c: Canvas, w: Float, h: Float, b: FloatArray, dt: Float) {
        val n = b.size; val left = w * 0.06f; val slot = (w * 0.88f) / n; val bw = slot * 0.62f
        val base = neonBase(h); val maxH = neonMax(h); val r = bw * 0.3f; val capH = 3f * d
        for (i in 0 until n) {
            val x = left + i * slot + (slot - bw) / 2
            val top = base - maxOf(b[i] * maxH, 2f * d)
            rect.set(x, top, x + bw, base)
            if (!low) { rect.inset(-bw * 0.35f, -bw * 0.2f); c.drawRoundRect(rect, r * 2, r * 2, glow); rect.inset(bw * 0.35f, bw * 0.2f) }
            c.drawRoundRect(rect, r, r, bar)
            // szczyt: zostaje chwilę nad paskiem, potem spada z rosnącą prędkością
            if (b[i] >= peaks[i]) { peaks[i] = b[i]; peakVel[i] = 0f }
            else { peakVel[i] += 2.2f * dt; peaks[i] = maxOf(b[i], peaks[i] - peakVel[i] * dt) }
            val py = base - peaks[i] * maxH - capH - 2f * d
            c.drawRect(x, py, x + bw, py + capH, cap)
        }
    }

    /** Symetryczne słupki od środkowej osi z poświatą. */
    private fun drawMirror(c: Canvas, w: Float, h: Float, b: FloatArray) {
        val n = b.size; val left = w * 0.05f; val slot = (w * 0.9f) / n; val bw = slot * 0.56f
        val mid = mirrorMid(h); val maxH = mirrorMax(h); val r = bw * 0.5f
        for (i in 0 until n) {
            // bas na środku ekranu, wysokie tony na brzegach (fala rozchodzi się od środka)
            val k = if (i % 2 == 0) n / 2 + i / 2 else n / 2 - 1 - i / 2
            val x = left + k * slot + (slot - bw) / 2
            val half = maxOf(b[i] * maxH, 1.5f * d)
            rect.set(x, mid - half, x + bw, mid + half)
            if (!low) { rect.inset(-bw * 0.45f, -bw * 0.45f); c.drawRoundRect(rect, r * 2, r * 2, glow); rect.inset(bw * 0.45f, bw * 0.45f) }
            c.drawRoundRect(rect, r, r, bar)
        }
    }

    /** Obracająca się okładka w kole i promieniste paski; promień koła pulsuje z basem. */
    private fun drawPulsar(c: Canvas, w: Float, h: Float, b: FloatArray, dt: Float, play: Boolean) {
        // (7.40) środek koła = środek ekranu; całość (koło + najdłuższe promienie) mieści się między pasami napisów
        val geo = pulsarGeometry(w, h)
        val cx = geo[0]; val cy = geo[1]; val rOut = geo[2]
        val gap = minOf(10f * d, rOut * 0.06f); val rBase = rOut * 0.46f
        var bass = 0f; for (i in 0 until 6) bass += b[i]; bass /= 6f
        val r = rBase * (1f + 0.07f * bass)
        if (play) angle = (angle + 10f * dt) % 360f
        val sh = coverShader; val bm = cover
        if (sh != null && bm != null && !bm.isRecycled) {
            val s = 2f * r / minOf(bm.width, bm.height)
            matrix.reset(); matrix.postTranslate(-bm.width / 2f, -bm.height / 2f); matrix.postScale(s, s); matrix.postRotate(angle); matrix.postTranslate(cx, cy)
            sh.setLocalMatrix(matrix); disc.shader = sh; disc.color = Color.WHITE
        } else { disc.shader = null; disc.color = dim(c1, 0.35f) }
        c.drawCircle(cx, cy, r, disc)
        line.color = c1; line.strokeWidth = 2f * d; line.alpha = 200
        c.drawCircle(cx, cy, r + 3f * d, line)
        val n = b.size; val len = (rOut - rBase * 1.07f - gap).coerceAtLeast(4f * d)
        line.strokeWidth = maxOf(3f * d, (Math.PI * (r + gap) / n * 0.55).toFloat())
        for (i in 0 until n) {
            line.color = mix(c1, c2, i.toFloat() / (n - 1)); line.alpha = 235
            val a = Math.toRadians(-90.0 + (i + 0.5) * 180.0 / n)                 // prawa połowa od góry do dołu, lewa – odbicie
            val ca = cos(a).toFloat(); val sa = sin(a).toFloat()
            val r0 = r + gap; val r1 = r0 + maxOf(b[i] * len, 2f * d)
            c.drawLine(cx + ca * r0, cy + sa * r0, cx + ca * r1, cy + sa * r1, line)
            c.drawLine(cx - ca * r0, cy + sa * r0, cx - ca * r1, cy + sa * r1, line)
        }
    }

    /** Czarne tło i delikatny equalizer przy dolnej krawędzi (mało świecących pikseli). */
    private fun drawOled(c: Canvas, w: Float, h: Float, b: FloatArray) {
        val n = b.size; val left = w * 0.1f; val slot = (w * 0.8f) / n; val bw = slot * 0.4f
        val base = h * 0.93f; val maxH = h * 0.15f
        bar.color = dim(c1, 0.62f)
        for (i in 0 until n) {
            val x = left + i * slot + (slot - bw) / 2
            rect.set(x, base - maxOf(b[i] * maxH, 1.5f * d), x + bw, base)
            c.drawRoundRect(rect, bw / 2, bw / 2, bar)
        }
    }
}

/**
 * (7.34) Wygaszacz STube: equalizer ([StubeScreensaverVisualizer]) + tytuł, wykonawca, pasek postępu, czas, zegar i tekst.
 * Napisy zmieniają położenie co [StubeSaver.DRIFT_MS] (powoli, bez skoku). Dotknięcie wybudza ([onWake]); na ekranie dotykowym
 * przyciski stylu i tekstu działają bez wybudzania. Stan odtwarzacza przez [Source].
 *
 * (7.40) Tekst na wygaszaczu ([StubeSaver.textOn], przełącznik pod wyborem stylu): bieżący wers zsynchronizowanego tekstu piosenki,
 * a przy filmach – napisy wideo ([Source.subtitles]; automatyczne bez powtórzeń – [StubeSaver.fromSubtitles]). Tekst jest osobnym
 * widokiem z własnym pasem ekranu, a equalizer rysuje się wyłącznie poza pasami napisów ([layoutNow] → `topInset` / `bottomInset`):
 *  - Słupki Neon: tytuł i postęp u góry z lewej, tekst pod nimi na środku, słupki niżej;
 *  - Lustrzana Fala: tytuł u góry z lewej, fala w środku wolnej strefy, tekst pod falą;
 *  - Pulsar Kołowy: koło dokładnie w środku ekranu, tekst nad nim, tytuł i postęp pod nim (wyśrodkowane, jeden wiersz tytułu);
 *  - OLED Minimal: tytuł u góry z lewej, tekst na środku ekranu, cienkie słupki przy dolnej krawędzi.
 * Tekst wczytywany raz na utwór w tle (lifecycleScope), wyszukiwanie wersu binarne, zmiana wersu tylko przy innej treści –
 * bez układania widoków w każdej klatce.
 */
class StubeScreensaver(private val a: Activity, private val src: Source, private val onWake: () -> Unit) : FrameLayout(a) {
    interface Source {
        val videoId: String
        val title: String
        val artist: String
        val thumb: String
        val positionMs: Long
        val durationMs: Long
        /**
         * (Po 7.40) Pozycja na osi tekstu piosenki (długość tekstu [lyricLenSec] s): odtwarzacz podaje ją tak samo jak okno „Tekst”
         * ([StubeSaver.songPos] – bieżące przesunięcie synchronizacji i pominięte fragmenty); domyślnie sama pozycja z wyprzedzeniem.
         */
        fun lyricPositionMs(lyricLenSec: Double): Long = positionMs + StubeSaver.LYRIC_LEAD_MS
        /** Muzyka gra (także na odbiorniku Cast – wtedy bez próbek PCM, equalizer z symulacji). */
        val playing: Boolean
        /** (7.40) Napisy bieżącego filmu (WebVTT) – tekst na wygaszaczu, gdy to nie piosenka albo piosenka bez tekstu. */
        val subtitles: List<pl.iptv.tv.data.YtSubtitle> get() = emptyList()
        /** (7.40) Bieżący materiał to piosenka – najpierw zsynchronizowany tekst, napisy jako zapas (film – same napisy). */
        val music: Boolean get() = true
    }

    val visualizer = StubeScreensaverVisualizer(a)
    private val info = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val titleTv = TextView(a).apply { setTextColor(Color.WHITE); textSize = 24f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; typeface = Ui.typeface(android.graphics.Typeface.BOLD) }
    private val artistTv = TextView(a).apply { setTextColor(0xFFC9D1E0.toInt()); textSize = 16f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val progress = ProgressLine(a)
    private val timeTv = TextView(a).apply { setTextColor(0xFF9AA4B8.toInt()); textSize = 13f }
    private val lyricTv = TextView(a).apply {
        textSize = 20f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; tag = StubeSaver.TAG_LYRIC; gravity = Gravity.CENTER
        typeface = Ui.typeface(android.graphics.Typeface.BOLD); setShadowLayer(8f, 0f, 2f, Color.BLACK); visibility = View.GONE
    }
    private val clockTv = TextView(a).apply { setTextColor(0xFFDDE3EE.toInt()); textSize = 30f; alpha = 0.75f }
    private val hintTv = TextView(a).apply { setTextColor(0xFF8892A6.toInt()); textSize = 13f; text = StubeSaver.HINT }
    private fun pill(tagName: String, onClick: () -> Unit) = TextView(a).apply {
        setTextColor(Color.WHITE); textSize = 14f; tag = tagName; alpha = 0.8f; isClickable = true; maxLines = 1
        setPadding(Ui.dp(16), Ui.dp(9), Ui.dp(16), Ui.dp(9))
        background = GradientDrawable().apply { cornerRadius = Ui.dp(22).toFloat(); setColor(0x33FFFFFF); setStroke(Ui.dp(1), 0x55FFFFFF) }
        setOnClickListener { onClick() }
    }
    private val styleBtn = pill(StubeSaver.TAG_STYLE) { applyStyle(StubeSaver.nextStyle()) }
    private val textBtn = pill(StubeSaver.TAG_TEXT) { setTextEnabled(!StubeSaver.textOn) }
    private val buttons = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val touch = !Tutorial.isTv(a)
    private var cues: List<StubeSaver.Cue> = emptyList()
    private var delayMs = 0L
    /** Tekst na ekranie to zsynchronizowany tekst piosenki (oś czasu z [Source.lyricPositionMs]); false – napisy / kwestie testowe. */
    private var lyricCues = false
    private var lyricLen = 0.0
    private val textTick = object : Runnable { override fun run() { refreshText(); postDelayed(this, StubeSaver.TEXT_TICK_MS) } }
    private var boundId: String? = null
    private var job: Job? = null
    private var textJob: Job? = null
    private var driftStep = -1
    private val shownAt = android.os.SystemClock.uptimeMillis()
    /** Bieżący wers / napis pokazany w wygaszaczu i krok przesunięcia (testy). */
    val lyricShown: String get() = if (lyricTv.visibility == View.VISIBLE) lyricTv.text.toString() else ""
    val driftSteps get() = driftStep
    /** Wczytane kwestie tekstu (testy). */
    val cueCount get() = cues.size
    /** Widoki napisów do sprawdzenia układu (testy). */
    val infoView: View get() = info
    val lyricView: View get() = lyricTv

    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, StubeSaver.TICK_MS) } }

    init {
        tag = StubeSaver.TAG
        setBackgroundColor(Color.BLACK); isClickable = true; setOnClickListener { onWake() }
        addView(visualizer, LayoutParams(-1, -1))
        visualizer.playing = { src.playing }
        info.addView(titleTv); info.addView(artistTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(2) })
        info.addView(progress, LinearLayout.LayoutParams(-1, Ui.dp(4)).apply { topMargin = Ui.dp(12) })
        info.addView(timeTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(4) })
        addView(info); addView(lyricTv); addView(clockTv); addView(hintTv)
        if (touch) {
            buttons.addView(styleBtn); buttons.addView(textBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(10) })
            addView(buttons)
        }
        applyStyle(StubeSaver.style)
        refresh()
    }

    /** Styl equalizera i układ napisów dla niego. */
    fun applyStyle(s: StubeSaver.Style) {
        visualizer.style = s
        styleBtn.text = "Styl: " + s.label
        layoutNow()
        if (boundId != null) refresh()
    }

    /** Przełącznik tekstu na wygaszaczu (przycisk dotykowy, okno stylu w odtwarzaczu): zapis, wczytanie tekstu w razie potrzeby, układ. */
    fun setTextEnabled(on: Boolean) {
        Prefs.ytSaverText = on
        if (on && cues.isEmpty()) loadText() else if (!on) { textJob?.cancel(); lyricTv.visibility = View.GONE }
        layoutNow(); refresh()
    }

    /**
     * Układ napisów dla bieżącego stylu i rozmiaru ekranu oraz strefa equalizera ([StubeScreensaverVisualizer.topInset] /
     * `bottomInset`). Wysokości z pomiaru widoków; marginesy mieszczą przesunięcie przeciw wypaleniu (napisy nigdy nie wychodzą
     * poza ekran ani na equalizer). Pas tekstu jest rezerwowany, gdy tekst jest włączony i wczytany – equalizer nie skacze przy
     * każdej zmianie wersu.
     */
    fun layoutNow() {
        val s = visualizer.style
        val dm = resources.displayMetrics
        val sw = if (width > 0) width else dm.widthPixels; val sh = if (height > 0) height else dm.heightPixels
        val wide = sw > sh
        val drX = Ui.dp(StubeSaver.DRIFT_X_DP); val drY = Ui.dp(StubeSaver.DRIFT_Y_DP)
        val mx = (sw * 0.05f).toInt() + drX; val my = Ui.dp(24) + drY
        val rowH = Ui.dp(52)
        val pulsar = StubeSaver.centered(s)
        val textBand = StubeSaver.textOn && cues.isNotEmpty()
        // tytuł: jeden wiersz w „Pulsarze” (wyśrodkowany pod kołem) i na niskich ekranach poziomych – więcej miejsca dla equalizera
        titleTv.maxLines = if (pulsar || (wide && sh < Ui.dp(620))) 1 else 2
        info.gravity = if (pulsar) Gravity.CENTER_HORIZONTAL else Gravity.START
        titleTv.gravity = info.gravity; artistTv.gravity = info.gravity
        timeTv.visibility = if (pulsar) View.GONE else View.VISIBLE          // „Pulsar”: czas w wierszu wykonawcy
        val infoW = minOf(Ui.dp(if (pulsar) 620 else 520), sw - 2 * mx).coerceAtLeast(Ui.dp(120))
        info.measure(MeasureSpec.makeMeasureSpec(infoW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val infoH = info.measuredHeight
        val lyricH = lyricTv.lineHeight * 2 + Ui.dp(6)
        // wiersz zegara (i przycisków dotykowych): napisy z lewej zaczynają się pod nim na wąskim ekranie albo gdy są przyciski
        val underRow = !wide || touch
        val infoTop = my + if (underRow) rowH else 0
        var lyricW = minOf(Ui.dp(760), sw - 2 * mx).coerceAtLeast(Ui.dp(120))
        var top = 0; var bottom = 0
        val lyricLp: LayoutParams
        when (s) {
            StubeSaver.Style.PULSAR, StubeSaver.Style.EARTH -> {
                info.layoutParams = LayoutParams(infoW, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(mx, 0, mx, my) }
                val lyricTop = my + if (underRow) rowH else 0
                if (!underRow) lyricW = minOf(lyricW, sw - 2 * (mx + Ui.dp(130))).coerceAtLeast(Ui.dp(120))      // obok zegara
                lyricLp = LayoutParams(lyricW, lyricH, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = lyricTop }
                bottom = my + infoH + drY + Ui.dp(12)
                top = if (textBand) lyricTop + lyricH + drY + Ui.dp(10) else my + rowH
            }
            StubeSaver.Style.MIRROR_WAVE -> {
                info.layoutParams = LayoutParams(infoW, -2, Gravity.TOP or Gravity.START).apply { setMargins(mx, infoTop, mx, 0) }
                lyricLp = LayoutParams(lyricW, lyricH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = my }
                top = infoTop + infoH + drY + Ui.dp(12)
                bottom = if (textBand) my + lyricH + drY + Ui.dp(10) else Ui.dp(24)
            }
            StubeSaver.Style.OLED_MINIMAL -> {
                info.layoutParams = LayoutParams(infoW, -2, Gravity.TOP or Gravity.START).apply { setMargins(mx, infoTop, mx, 0) }
                lyricLp = LayoutParams(lyricW, lyricH, Gravity.CENTER)
            }
            else -> {
                info.layoutParams = LayoutParams(infoW, -2, Gravity.TOP or Gravity.START).apply { setMargins(mx, infoTop, mx, 0) }
                val lyricTop = infoTop + infoH + drY + Ui.dp(10)
                lyricLp = LayoutParams(lyricW, lyricH, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = lyricTop }
                top = (if (textBand) lyricTop + lyricH else infoTop + infoH) + drY + Ui.dp(12)
            }
        }
        lyricTv.layoutParams = lyricLp
        visualizer.topInset = top.toFloat(); visualizer.bottomInset = bottom.toFloat()
        clockTv.layoutParams = LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(mx, my, mx, 0) }
        hintTv.layoutParams = LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(mx, 0, mx, Ui.dp(14)) }
        // przyciski (ekran dotykowy) w wierszu zegara po lewej – nie zasłaniają equalizera
        if (touch) buttons.layoutParams = LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(16), my, 0, 0) }
        textBtn.text = "Tekst: " + if (StubeSaver.textOn) "wł." else "wył."
        // OLED Minimal – napisy przygaszone (mniej świecących pikseli)
        val dimmed = s == StubeSaver.Style.OLED_MINIMAL
        info.alpha = if (dimmed) 0.6f else 0.95f; clockTv.alpha = if (dimmed) 0.45f else 0.75f; lyricTv.alpha = if (dimmed) 0.7f else 1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post { layoutNow() }       // obrót telefonu / pierwszy pomiar – układ z faktycznych wymiarów
    }

    private fun bind() {
        boundId = src.videoId
        cues = emptyList(); lyricTv.visibility = View.GONE
        val theme = StubeSaver.themeColors()
        visualizer.cover = null; setColors(theme)
        job?.cancel(); textJob?.cancel()
        val owner = a as? LifecycleOwner ?: return
        val id = src.videoId; val thumb = src.thumb
        job = owner.lifecycleScope.launch {
            // okładka: mała kopia programowa (kolory + koło „Pulsar”) – ten sam ImageLoader i pamięć co miniatury STube
            if (thumb.isNotBlank()) runCatching {
                val req = coil.request.ImageRequest.Builder(a).data(STubeScreen.thumbUrl(thumb, 320)).size(320, 320).allowHardware(false).build()
                val bm = (coil.Coil.imageLoader(a).execute(req).drawable as? BitmapDrawable)?.bitmap
                if (bm != null && boundId == id) { visualizer.cover = squareOf(bm); StubeSaver.coverColors(bm)?.let(::setColors) }
            }
        }
        if (StubeSaver.textOn) loadText()
    }

    /**
     * Tekst bieżącego materiału (raz na utwór, w tle): piosenka – zsynchronizowany tekst ([YtLyrics]), a gdy go nie ma albo to film –
     * napisy wideo w języku odtwarzacza / STube / polskim ([StubeSaver.pickSubtitle]). Nic nie znaleziono – wygaszacz bez tekstu.
     */
    private fun loadText() {
        val owner = a as? LifecycleOwner ?: return
        val id = src.videoId; val title = src.title; val artist = src.artist; val sec = src.durationMs / 1000
        val music = src.music; val subs = src.subtitles
        textJob?.cancel()
        textJob = owner.lifecycleScope.launch {
            var found: List<StubeSaver.Cue> = emptyList(); var delay = 0L; var lyrics = false; var len = 0.0
            if (music) runCatching { YtLyrics.enhance(id, YtLyrics.find(title, artist, sec, id), subs, sec) }.getOrNull()?.takeIf { it.isSynced }?.let { r ->
                found = StubeSaver.fromLyrics(r.synced); delay = YtLyrics.delayFor(id); lyrics = true; len = r.duration
            }
            if (found.isEmpty()) StubeSaver.pickSubtitle(subs, runCatching { Prefs.ytSubLang }.getOrDefault(""), pl.iptv.tv.data.StubeLocale.hl)?.let { s ->
                found = runCatching {
                    val text = pl.iptv.tv.data.StremioApi.subtitleText(s.url)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { StubeSaver.fromSubtitles(pl.iptv.tv.data.StremioSubs.parse(text), s.auto) }
                }.getOrDefault(emptyList())
                delay = 0L; lyrics = false
            }
            if (boundId == id && StubeSaver.textOn && found.isNotEmpty()) { cues = found; delayMs = delay; lyricCues = lyrics; lyricLen = len; layoutNow(); refresh() }
        }
    }

    /** Kwestie tekstu podane wprost (testy układu i synchronizacji – bez sieci). */
    fun showCues(list: List<StubeSaver.Cue>, delay: Long = 0L, lyrics: Boolean = false, lyricLenSec: Double = 0.0) {
        textJob?.cancel(); cues = list; delayMs = delay; lyricCues = lyrics; lyricLen = lyricLenSec; layoutNow(); refresh()
    }

    /** Pozycja na osi bieżącego tekstu: piosenka – jak w oknie „Tekst” (źródło), napisy – pozycja filmu. */
    fun textPosition(): Long = if (lyricCues) src.lyricPositionMs(lyricLen) else src.positionMs - delayMs

    /** Sam wers / napis (co [StubeSaver.TEXT_TICK_MS]) – zmiana widoku tylko przy innej treści. */
    fun refreshText() {
        val line = if (StubeSaver.textOn && cues.isNotEmpty()) StubeSaver.cueAt(cues, textPosition()) else null
        if (line != null) { if (lyricTv.text.toString() != line) lyricTv.text = line; if (lyricTv.visibility != View.VISIBLE) lyricTv.visibility = View.VISIBLE }
        else if (lyricTv.visibility != View.INVISIBLE && lyricTv.visibility != View.GONE) lyricTv.visibility = View.INVISIBLE
    }

    private fun squareOf(bm: Bitmap): Bitmap {
        val s = minOf(bm.width, bm.height)
        return if (bm.width == bm.height) bm else Bitmap.createBitmap(bm, (bm.width - s) / 2, (bm.height - s) / 2, s, s)
    }

    private fun setColors(c: IntArray) {
        visualizer.setColors(c[0], c[1]); progress.color = c[0]; lyricTv.setTextColor(c[0]); progress.invalidate()
    }

    /** Odświeżenie napisów (co [StubeSaver.TICK_MS]): utwór, postęp, wers / napis, zegar, przesunięcie przeciw wypaleniu. */
    fun refresh() {
        if (boundId != src.videoId) bind()
        val title = src.title.ifBlank { "STube" }
        val titleChanged = titleTv.text.toString() != title
        if (titleChanged) titleTv.text = title
        val pos = src.positionMs; val dur = src.durationMs
        val time = if (dur > 0) StubeSaver.time(pos) + " / " + StubeSaver.time(dur) else StubeSaver.time(pos)
        val pulsar = StubeSaver.centered(visualizer.style)
        // „Pulsar”: wykonawca i czas w jednym wierszu pod tytułem (zwarty blok pod kołem)
        val artistLine = if (pulsar) listOf(src.artist, time).filter { it.isNotBlank() }.joinToString("   ·   ") else src.artist
        if (artistTv.text.toString() != artistLine) artistTv.text = artistLine
        val artistVis = if (artistLine.isBlank()) View.GONE else View.VISIBLE
        val artistChanged = artistTv.visibility != artistVis
        if (artistChanged) artistTv.visibility = artistVis
        progress.fraction = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f; progress.invalidate()
        if (timeTv.text.toString() != time) timeTv.text = time
        refreshText()
        val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        if (clockTv.text.toString() != clock) clockTv.text = clock
        val up = android.os.SystemClock.uptimeMillis() - shownAt
        if (up > 8_000 && hintTv.alpha == 1f) hintTv.animate().alpha(0f).setDuration(1500).start()
        if (titleChanged || artistChanged) layoutNow()          // inna wysokość bloku tytułu – strefa equalizera od nowa
        applyDrift((up / StubeSaver.DRIFT_MS).toInt())
    }

    /** Krok przesunięcia napisów: powolne przejście do nowego położenia (pierwszy krok – od razu). */
    fun applyDrift(step: Int) {
        if (step == driftStep) return
        val first = driftStep < 0
        driftStep = step
        val (fx, fy) = StubeSaver.drift(step)
        val dx = fx * Ui.dp(StubeSaver.DRIFT_X_DP); val dy = fy * Ui.dp(StubeSaver.DRIFT_Y_DP)
        for ((v, sign) in listOf(info to 1f, lyricTv to 1f, clockTv to -1f)) {
            if (first || StubeSaver.testMode) { v.translationX = dx * sign; v.translationY = dy * sign }
            else v.animate().translationX(dx * sign).translationY(dy * sign).setDuration(StubeSaver.DRIFT_ANIM_MS).start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        StubeAudioSpectrumAnalyzer.active = true
        removeCallbacks(tick); postDelayed(tick, StubeSaver.TICK_MS)
        removeCallbacks(textTick); postDelayed(textTick, StubeSaver.TEXT_TICK_MS)
    }

    override fun onDetachedFromWindow() {
        StubeAudioSpectrumAnalyzer.active = false
        removeCallbacks(tick); removeCallbacks(textTick); job?.cancel(); textJob?.cancel()
        super.onDetachedFromWindow()
    }

    /** Cienki pasek postępu utworu (tor + wypełnienie w kolorze equalizera). */
    private class ProgressLine(c: Context) : View(c) {
        var fraction = 0f
        var color = Color.WHITE
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat(); val w = width.toFloat()
            p.color = 0x33FFFFFF; r.set(0f, 0f, w, h); canvas.drawRoundRect(r, h / 2, h / 2, p)
            p.color = color; r.set(0f, 0f, w * fraction, h); canvas.drawRoundRect(r, h / 2, h / 2, p)
        }
    }
}
