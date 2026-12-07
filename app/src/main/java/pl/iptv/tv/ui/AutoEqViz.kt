package pl.iptv.tv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextPaint
import android.text.TextUtils
import pl.iptv.tv.data.Prefs
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * (Po 7.45) Android Auto: obraz „Teraz odtwarzane” z korektorem. Android Auto nie pozwala aplikacji multimedialnej rysować
 * własnych widoków, więc widmo (słupki z [StubeAudioSpectrumAnalyzer]), krzywa bieżącego presetu korektora ([YtEq]) i bieżący wers
 * tekstu są rysowane na okładce utworu i podawane w metadanych sesji (bajty JPEG, [render] co [AutoEqViz.TICK_MS]).
 * Jedna bitmapa i jedno płótno na cały czas życia – w klatce bez alokacji poza strumieniem JPEG.
 */
class AutoEqViz {
    companion object {
        const val PX = 480
        const val TICK_MS = 1_000L
        const val BARS = 20
        const val QUALITY = 82
        /** Środki pasm typowego korektora (gdy urządzenie nie udostępnia efektu). */
        val DEFAULT_BANDS = listOf(60, 230, 910, 3600, 14_000)
        const val ACCENT = 0xFF38BDF8.toInt(); const val ACCENT2 = 0xFF6D28D9.toInt()

        /** Krzywa presetu [preset] w dB dla pasm [hz] (bez efektu urządzenia – ta sama reguła co [YtEq.levels]). */
        fun curveDb(preset: Int, hz: List<Int>, custom: List<Int> = Prefs.ytEqCustom): List<Float> =
            YtEq.levels(preset, hz, -1500, 1500, custom).map { it / 100f }

        /** Miniatura presetu (lista „Korektor” w aucie): sama krzywa na ciemnym tle, PNG. */
        fun presetIcon(preset: Int, px: Int = 160): ByteArray {
            val b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888); val c = Canvas(b)
            c.drawColor(0xFF0B1222.toInt())
            val pad = px * 0.12f
            drawCurve(c, RectF(pad, pad, px - pad, px - pad), curveDb(preset, DEFAULT_BANDS), px / 40f, fill = true)
            return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it); b.recycle() }.toByteArray()
        }

        private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.WHITE }
        private val curveFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF; strokeWidth = 1.5f }

        /** Krzywa [db] (±12 dB na wysokości [r]) wygładzona krzywymi Béziera; [fill] – półprzezroczyste wypełnienie do zera. */
        fun drawCurve(c: Canvas, r: RectF, db: List<Float>, width: Float, fill: Boolean) {
            if (db.isEmpty()) return
            val mid = r.centerY()
            c.drawLine(r.left, mid, r.right, mid, zeroPaint)
            val pts = db.mapIndexed { i, d -> (r.left + r.width() * (if (db.size == 1) 0.5f else i / (db.size - 1f))) to (mid - (d.coerceIn(-12f, 12f) / 12f) * r.height() / 2f) }
            val path = Path().apply {
                moveTo(pts[0].first, pts[0].second)
                for (i in 1 until pts.size) {
                    val (x0, y0) = pts[i - 1]; val (x1, y1) = pts[i]; val mx = (x0 + x1) / 2f
                    cubicTo(mx, y0, mx, y1, x1, y1)
                }
            }
            if (fill) {
                val f = Path(path).apply { lineTo(pts.last().first, mid); lineTo(pts[0].first, mid); close() }
                curveFill.shader = LinearGradient(0f, r.top, 0f, r.bottom, 0x8038BDF8.toInt(), 0x306D28D9, Shader.TileMode.CLAMP)
                c.drawPath(f, curveFill)
            }
            curvePaint.strokeWidth = width
            curvePaint.shader = LinearGradient(r.left, 0f, r.right, 0f, ACCENT, 0xFFA78BFA.toInt(), Shader.TileMode.CLAMP)
            c.drawPath(path, curvePaint)
        }
    }

    private val bmp = Bitmap.createBitmap(PX, PX, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bmp)
    private val coverPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint().apply { shader = LinearGradient(0f, PX * 0.30f, 0f, PX.toFloat(), 0x00000000, 0xE6000000.toInt(), Shader.TileMode.CLAMP) }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, PX * 0.55f, 0f, PX * 0.92f, ACCENT, ACCENT2, Shader.TileMode.CLAMP) }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); textSize = PX * 0.042f; isFakeBoldText = true }
    private val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = PX * 0.062f; isFakeBoldText = true; setShadowLayer(8f, 0f, 2f, 0xCC000000.toInt()) }
    private val bars = FloatArray(BARS)
    private val src = Rect(); private val dst = Rect(0, 0, PX, PX)
    private val out = ByteArrayOutputStream(64 * 1024)
    /** Licznik klatek (testy). */
    var frames = 0; private set

    /**
     * Klatka: okładka [cover] (null – gradient), słupki z widma [spectrum] (poziomy 0..1 dowolnej liczby pasm), krzywa korektora
     * [curve] (dB) z nazwą [presetName] i wers [lyric]. Zwraca JPEG.
     */
    fun render(cover: Bitmap?, spectrum: FloatArray?, curve: List<Float>, presetName: String, lyric: String?): ByteArray {
        val c = canvas
        if (cover != null && !cover.isRecycled) {
            val s = minOf(cover.width, cover.height)
            src.set((cover.width - s) / 2, (cover.height - s) / 2, (cover.width + s) / 2, (cover.height + s) / 2)
            c.drawBitmap(cover, src, dst, coverPaint)
        } else {
            coverPaint.shader = LinearGradient(0f, 0f, PX.toFloat(), PX.toFloat(), 0xFF0B1222.toInt(), 0xFF2A1458.toInt(), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, PX.toFloat(), PX.toFloat(), coverPaint); coverPaint.shader = null
        }
        c.drawRect(0f, 0f, PX.toFloat(), PX.toFloat(), shade)
        // słupki widma (pasma uśrednione do BARS)
        java.util.Arrays.fill(bars, 0f)
        if (spectrum != null && spectrum.isNotEmpty()) for (i in 0 until BARS) {
            val a = i * spectrum.size / BARS; val b = max(a + 1, (i + 1) * spectrum.size / BARS)
            var s = 0f; for (k in a until b) s += spectrum[k]; bars[i] = (s / (b - a)).coerceIn(0f, 1f)
        }
        val left = PX * 0.06f; val right = PX * 0.94f; val bottom = PX * 0.92f; val top = PX * 0.56f
        val w = (right - left) / BARS; val gap = w * 0.28f
        for (i in 0 until BARS) {
            val h = max(PX * 0.012f, bars[i] * (bottom - top))
            c.drawRoundRect(left + i * w + gap / 2, bottom - h, left + (i + 1) * w - gap / 2, bottom, w * 0.25f, w * 0.25f, barPaint)
            c.drawRect(left + i * w + gap / 2, bottom - h - PX * 0.008f, left + (i + 1) * w - gap / 2, bottom - h - PX * 0.002f, capPaint)
        }
        // krzywa korektora nad słupkami + nazwa presetu
        drawCurve(c, RectF(left, PX * 0.40f, right, PX * 0.56f), curve, PX * 0.008f, fill = false)
        c.drawText("Korektor: $presetName", left, PX * 0.385f, label)
        // bieżący wers – duży, nad korektorem
        if (!lyric.isNullOrBlank()) {
            val t = TextUtils.ellipsize(lyric, lyricPaint, (right - left) * 2f, TextUtils.TruncateAt.END).toString()
            val split = if (lyricPaint.measureText(t) <= right - left) listOf(t) else splitTwo(t, right - left)
            var y = PX * 0.10f + lyricPaint.textSize
            for (line in split.take(2)) { c.drawText(line, left, y, lyricPaint); y += lyricPaint.textSize * 1.2f }
        }
        frames++
        out.reset(); bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
        return out.toByteArray()
    }

    /** Podział wersu na dwa wiersze przy spacji najbliższej połowy (drugi przycinany wielokropkiem). */
    private fun splitTwo(t: String, width: Float): List<String> {
        var cut = t.length / 2
        val sp = (0 until t.length).filter { t[it] == ' ' }.minByOrNull { Math.abs(it - cut) }
        if (sp != null) cut = sp
        val a = t.substring(0, cut).trim(); val b = t.substring(cut).trim()
        return listOf(TextUtils.ellipsize(a, lyricPaint, width, TextUtils.TruncateAt.END).toString(), TextUtils.ellipsize(b, lyricPaint, width, TextUtils.TruncateAt.END).toString())
    }

    fun release() { runCatching { bmp.recycle() } }
}
