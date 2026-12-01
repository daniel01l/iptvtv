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
    /** Style equalizera (kolejność = zapis w [Prefs.ytSaverStyle]). */
    enum class Style(val label: String) {
        NEON_PEAKS("Słupki Neon + Szczyty"),
        MIRROR_WAVE("Lustrzana Fala"),
        PULSAR("Pulsar Kołowy"),
        OLED_MINIMAL("OLED Minimal"),
    }

    const val STYLE_TITLE = "Styl wygaszacza"
    const val MUSIC_TOGGLE = "Wygaszacz z equalizerem podczas muzyki"
    const val MUSIC_NOTE = "W trybie muzycznym STube wygaszacz włącza się także podczas odtwarzania (po tym samym czasie bez pilota / dotyku): equalizer w rytm muzyki, tytuł, postęp i bieżący wers tekstu. Dowolny klawisz albo dotknięcie wraca do odtwarzacza – muzyka gra dalej."
    const val HINT = "dowolny klawisz / dotknięcie – powrót"
    /** Co tyle napisy zmieniają położenie (ochrona OLED / MiniLED), przesunięcie trwa [DRIFT_ANIM_MS]. */
    const val DRIFT_MS = 45_000L
    const val DRIFT_ANIM_MS = 4_000L
    const val DRIFT_X_DP = 28; const val DRIFT_Y_DP = 18
    const val TICK_MS = 500L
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
}

/**
 * (7.34) Płótno equalizera: paski rysowane bezpośrednio na [Canvas] w `onDraw` (jedna warstwa, bez układania widoków i bez
 * tworzenia obiektów w klatce – pędzle, prostokąty i gradienty powstają raz / przy zmianie rozmiaru lub kolorów), odświeżane
 * z częstotliwością ekranu tylko wtedy, gdy widok jest na ekranie. Poziomy pasm: [StubeAudioSpectrumAnalyzer.frame].
 */
class StubeScreensaverVisualizer(c: Context) : View(c) {
    var style: StubeSaver.Style = StubeSaver.style
        set(v) { field = v; shaderKey = 0; invalidate() }
    /** Odtwarzanie trwa (false – paski opadają do zera). */
    var playing: () -> Boolean = { false }
    var cover: Bitmap? = null
        set(v) { field = v; coverShader = v?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
    private var c1 = Color.WHITE; private var c2 = Color.WHITE

    fun setColors(a: Int, b: Int) { c1 = a; c2 = b; shaderKey = 0; invalidate() }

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
                bar.shader = LinearGradient(0f, h * 0.86f, 0f, h * 0.34f, c2, c1, Shader.TileMode.CLAMP)
                bg.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(dim(c1, 0.10f), Color.BLACK, dim(c2, 0.16f)), null, Shader.TileMode.CLAMP)
            }
            StubeSaver.Style.MIRROR_WAVE -> {
                bar.shader = LinearGradient(0f, h * 0.16f, 0f, h * 0.84f, intArrayOf(c2, c1, c2), null, Shader.TileMode.CLAMP)
                bg.shader = LinearGradient(0f, 0f, w, h, intArrayOf(dim(c2, 0.12f), Color.BLACK, dim(c1, 0.12f)), null, Shader.TileMode.CLAMP)
            }
            StubeSaver.Style.PULSAR -> {
                bar.shader = null
                bg.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(Color.BLACK, dim(c1, 0.14f)), null, Shader.TileMode.CLAMP)
            }
            StubeSaver.Style.OLED_MINIMAL -> { bar.shader = null; bg.shader = null }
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
        ensureShaders(w, h)
        if (style == StubeSaver.Style.OLED_MINIMAL) canvas.drawColor(Color.BLACK) else canvas.drawRect(0f, 0f, w, h, bg)
        when (style) {
            StubeSaver.Style.NEON_PEAKS -> drawNeon(canvas, w, h, bands, dt)
            StubeSaver.Style.MIRROR_WAVE -> drawMirror(canvas, w, h, bands)
            StubeSaver.Style.PULSAR -> drawPulsar(canvas, w, h, bands, dt, play)
            StubeSaver.Style.OLED_MINIMAL -> drawOled(canvas, w, h, bands)
        }
        if (isShown && !StubeSaver.testMode) postInvalidateOnAnimation()
    }

    /** Pionowe paski z gradientem i znaczniki szczytów opadające z grawitacją. */
    private fun drawNeon(c: Canvas, w: Float, h: Float, b: FloatArray, dt: Float) {
        val n = b.size; val left = w * 0.06f; val slot = (w * 0.88f) / n; val bw = slot * 0.62f
        val base = h * 0.86f; val maxH = h * 0.52f; val r = bw * 0.3f; val capH = 3f * d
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
        val mid = h * 0.5f; val maxH = h * 0.33f; val r = bw * 0.5f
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
        val cx = w / 2; val cy = h * 0.44f
        var bass = 0f; for (i in 0 until 6) bass += b[i]; bass /= 6f
        val r = minOf(w, h) * 0.19f * (1f + 0.07f * bass)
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
        val n = b.size; val len = minOf(w, h) * 0.2f; val gap = 10f * d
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
 * (7.34) Wygaszacz STube: equalizer ([StubeScreensaverVisualizer]) + tytuł, wykonawca, pasek postępu, czas, zegar i bieżący
 * wers zsynchronizowanego tekstu. Napisy zmieniają położenie co [StubeSaver.DRIFT_MS] (powoli, bez skoku). Dotknięcie
 * wybudza ([onWake]); na ekranie dotykowym przycisk stylu przełącza styl bez wybudzania. Stan odtwarzacza przez [Source].
 */
class StubeScreensaver(private val a: Activity, private val src: Source, private val onWake: () -> Unit) : FrameLayout(a) {
    interface Source {
        val videoId: String
        val title: String
        val artist: String
        val thumb: String
        val positionMs: Long
        val durationMs: Long
        /** Muzyka gra (także na odbiorniku Cast – wtedy bez próbek PCM, equalizer z symulacji). */
        val playing: Boolean
    }

    val visualizer = StubeScreensaverVisualizer(a)
    private val info = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val titleTv = TextView(a).apply { setTextColor(Color.WHITE); textSize = 24f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; typeface = Ui.typeface(android.graphics.Typeface.BOLD) }
    private val artistTv = TextView(a).apply { setTextColor(0xFFC9D1E0.toInt()); textSize = 16f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val progress = ProgressLine(a)
    private val timeTv = TextView(a).apply { setTextColor(0xFF9AA4B8.toInt()); textSize = 13f }
    private val lyricTv = TextView(a).apply { textSize = 19f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; tag = StubeSaver.TAG_LYRIC; typeface = Ui.typeface(android.graphics.Typeface.BOLD) }
    private val clockTv = TextView(a).apply { setTextColor(0xFFDDE3EE.toInt()); textSize = 30f; alpha = 0.75f }
    private val hintTv = TextView(a).apply { setTextColor(0xFF8892A6.toInt()); textSize = 13f; text = StubeSaver.HINT }
    private val styleBtn = TextView(a).apply {
        setTextColor(Color.WHITE); textSize = 14f; tag = StubeSaver.TAG_STYLE; alpha = 0.8f; isClickable = true
        setPadding(Ui.dp(16), Ui.dp(9), Ui.dp(16), Ui.dp(9))
        background = GradientDrawable().apply { cornerRadius = Ui.dp(22).toFloat(); setColor(0x33FFFFFF); setStroke(Ui.dp(1), 0x55FFFFFF) }
        setOnClickListener { applyStyle(StubeSaver.nextStyle()) }
    }
    private var lines: List<YtLyrics.Line> = emptyList()
    private var delayMs = 0L
    private var boundId: String? = null
    private var job: Job? = null
    private var driftStep = -1
    private val shownAt = android.os.SystemClock.uptimeMillis()
    /** Bieżący wers pokazany w wygaszaczu i krok przesunięcia (testy). */
    val lyricShown: String get() = if (lyricTv.visibility == View.VISIBLE) lyricTv.text.toString() else ""
    val driftSteps get() = driftStep

    private val tick = object : Runnable { override fun run() { refresh(); postDelayed(this, StubeSaver.TICK_MS) } }

    init {
        tag = StubeSaver.TAG
        setBackgroundColor(Color.BLACK); isClickable = true; setOnClickListener { onWake() }
        addView(visualizer, LayoutParams(-1, -1))
        visualizer.playing = { src.playing }
        info.addView(titleTv); info.addView(artistTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(2) })
        info.addView(progress, LinearLayout.LayoutParams(-1, Ui.dp(4)).apply { topMargin = Ui.dp(12) })
        info.addView(timeTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(4) })
        info.addView(lyricTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(14) })
        addView(info); addView(clockTv); addView(hintTv)
        if (!Tutorial.isTv(a)) addView(styleBtn)
        applyStyle(StubeSaver.style)
        refresh()
    }

    /** Układ napisów zależny od stylu (paski nie zasłaniają tekstu) i kolory. */
    fun applyStyle(s: StubeSaver.Style) {
        visualizer.style = s
        styleBtn.text = "Styl: " + s.label
        // marginesy mieszczą przesunięcie przeciw wypaleniu (napisy nigdy nie wychodzą poza ekran); zegar nad kolumną napisów
        val sw = resources.displayMetrics.widthPixels
        val mx = (sw * 0.05f).toInt() + Ui.dp(StubeSaver.DRIFT_X_DP); val my = Ui.dp(40) + Ui.dp(StubeSaver.DRIFT_Y_DP)
        val w = minOf(Ui.dp(520), sw - 2 * mx)
        val clockH = Ui.dp(52)
        val pulsar = s == StubeSaver.Style.PULSAR
        info.gravity = if (pulsar) Gravity.CENTER_HORIZONTAL else Gravity.START
        titleTv.gravity = info.gravity; lyricTv.gravity = info.gravity
        info.layoutParams = LayoutParams(w, -2, if (pulsar) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.TOP or Gravity.START).apply { setMargins(mx, my + (if (pulsar) 0 else clockH), mx, my + Ui.dp(if (!pulsar) 0 else if (Tutorial.isTv(a)) 30 else 96)) }   // telefon: nad przyciskiem stylu
        clockTv.layoutParams = LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(mx, my, mx, 0) }
        hintTv.layoutParams = LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(mx, 0, mx, Ui.dp(14)) }
        // przycisk stylu (ekran dotykowy) w wierszu zegara po lewej – nie zasłania pasków przy dolnej krawędzi
        styleBtn.layoutParams = LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(16), my, 0, 0) }
        // OLED Minimal – napisy przygaszone (mniej świecących pikseli)
        val dimmed = s == StubeSaver.Style.OLED_MINIMAL
        info.alpha = if (dimmed) 0.6f else 0.95f; clockTv.alpha = if (dimmed) 0.45f else 0.75f
    }

    private fun bind() {
        boundId = src.videoId
        lines = emptyList(); lyricTv.visibility = View.GONE
        val theme = StubeSaver.themeColors()
        visualizer.cover = null; setColors(theme)
        job?.cancel()
        val owner = a as? LifecycleOwner ?: return
        val id = src.videoId; val title = src.title; val artist = src.artist; val thumb = src.thumb; val sec = src.durationMs / 1000
        job = owner.lifecycleScope.launch {
            // okładka: mała kopia programowa (kolory + koło „Pulsar”) – ten sam ImageLoader i pamięć co miniatury STube
            if (thumb.isNotBlank()) runCatching {
                val req = coil.request.ImageRequest.Builder(a).data(STubeScreen.thumbUrl(thumb, 320)).size(320, 320).allowHardware(false).build()
                val bm = (coil.Coil.imageLoader(a).execute(req).drawable as? BitmapDrawable)?.bitmap
                if (bm != null && boundId == id) { visualizer.cover = squareOf(bm); StubeSaver.coverColors(bm)?.let(::setColors) }
            }
            runCatching { YtLyrics.find(title, artist, sec, id) }.getOrNull()?.takeIf { it.isSynced }?.let { r ->
                if (boundId == id) { lines = r.synced; delayMs = YtLyrics.delayFor(id); refresh() }
            }
        }
    }

    private fun squareOf(bm: Bitmap): Bitmap {
        val s = minOf(bm.width, bm.height)
        return if (bm.width == bm.height) bm else Bitmap.createBitmap(bm, (bm.width - s) / 2, (bm.height - s) / 2, s, s)
    }

    private fun setColors(c: IntArray) {
        visualizer.setColors(c[0], c[1]); progress.color = c[0]; lyricTv.setTextColor(c[0]); progress.invalidate()
    }

    /** Odświeżenie napisów (co [StubeSaver.TICK_MS]): utwór, postęp, wers, zegar, przesunięcie przeciw wypaleniu. */
    fun refresh() {
        if (boundId != src.videoId) bind()
        titleTv.text = src.title.ifBlank { "STube" }
        artistTv.text = src.artist; artistTv.visibility = if (src.artist.isBlank()) View.GONE else View.VISIBLE
        val pos = src.positionMs; val dur = src.durationMs
        progress.fraction = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f; progress.invalidate()
        timeTv.text = if (dur > 0) StubeSaver.time(pos) + " / " + StubeSaver.time(dur) else StubeSaver.time(pos)
        val line = StubeSaver.lyricAt(lines, pos - delayMs)
        if (line != null) { if (lyricTv.text.toString() != line) lyricTv.text = line; lyricTv.visibility = View.VISIBLE } else lyricTv.visibility = View.GONE
        clockTv.text = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        val up = android.os.SystemClock.uptimeMillis() - shownAt
        if (up > 8_000 && hintTv.alpha == 1f) hintTv.animate().alpha(0f).setDuration(1500).start()
        applyDrift((up / StubeSaver.DRIFT_MS).toInt())
    }

    /** Krok przesunięcia napisów: powolne przejście do nowego położenia (pierwszy krok – od razu). */
    fun applyDrift(step: Int) {
        if (step == driftStep) return
        val first = driftStep < 0
        driftStep = step
        val (fx, fy) = StubeSaver.drift(step)
        val dx = fx * Ui.dp(StubeSaver.DRIFT_X_DP); val dy = fy * Ui.dp(StubeSaver.DRIFT_Y_DP)
        for ((v, sign) in listOf(info to 1f, clockTv to -1f)) {
            if (first || StubeSaver.testMode) { v.translationX = dx * sign; v.translationY = dy * sign }
            else v.animate().translationX(dx * sign).translationY(dy * sign).setDuration(StubeSaver.DRIFT_ANIM_MS).start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        StubeAudioSpectrumAnalyzer.active = true
        removeCallbacks(tick); postDelayed(tick, StubeSaver.TICK_MS)
    }

    override fun onDetachedFromWindow() {
        StubeAudioSpectrumAnalyzer.active = false
        removeCallbacks(tick); job?.cancel()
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
