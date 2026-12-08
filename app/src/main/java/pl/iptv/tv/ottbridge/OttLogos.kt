package pl.iptv.tv.ottbridge

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import kotlin.math.max
import kotlin.math.min

/**
 * Rysowane, ostre logo portalu OTT na kafelek Start (bez pobierania rastrowych znaków towarowych): prostokąt w kolorze marki
 * z delikatnym pionowym gradientem i białym, pogrubionym znakiem słownym ([OttProviderPlugin.logoText]) dopasowanym do
 * szerokości. Wektorowe – pozostaje ostre w każdej rozdzielczości kafelka. Gdy portal poda własny adres logo
 * ([OttProviderPlugin.logoAssetOrUrl]), kafelek użyje go zamiast tego rysunku (Coil).
 */
object OttLogos {
    /**
     * (po 7.46) Aplikacja portalu w Sklepie Play (nazwy sprawdzone 8.12.2026) – źródło prawdziwego logo w 512 px
     * ([pl.iptv.tv.ui.PlayIcons]); bez wpisu (Demo, Gonet – brak polskiej aplikacji) zostaje logo słowne.
     */
    val PLAY_PACKAGES = mapOf(
        "cplus" to "com.canal.android.canal", "polsatboxgo" to "pl.cyfrowypolsat.cpgo", "pilotwp" to "pl.videostar",
        "sweettv" to "tv.sweet.player", "megogo" to "com.megogo.application", "player" to "pl.tvn.player.tv",
        "tvpvod" to "com.tvp.vodtv.mobile", "vectra" to "pl.tvsmart.app", "playnow" to "com.play.playnow",
        "orangetv" to "com.orange.pl.orangetvgo", "toyago" to "pl.net.toya.dottv", "inea" to "pl.inea.onlinetv", "netiago" to "pl.netiago")

    /** Prawdziwe logo portalu w docelowym rozmiarze (sieć przy pierwszym razie, potem dysk); null – logo słowne. */
    suspend fun real(c: android.content.Context, plugin: OttProviderPlugin, wPx: Int, hPx: Int): Bitmap? {
        val pkg = PLAY_PACKAGES[plugin.providerId] ?: return null
        val icon = pl.iptv.tv.ui.PlayIcons.icon(c, pkg) ?: return null
        return pl.iptv.tv.ui.PlayIcons.tile(icon, wPx, hPx)
    }


    fun bitmap(plugin: OttProviderPlugin, wPx: Int, hPx: Int): Bitmap {
        val w = max(16, wPx); val h = max(9, hPx)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val brand = runCatching { Color.parseColor(plugin.brandColorHex) }.getOrDefault(Color.parseColor("#2F80ED"))
        val top = blend(brand, Color.WHITE, 0.14f)
        val bottom = blend(brand, Color.BLACK, 0.22f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, bottom, Shader.TileMode.CLAMP)
        }
        val radius = h * 0.14f
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, bg)

        val text = plugin.logoText.trim().ifEmpty { plugin.displayName }
        val ink = if (luminance(brand) > 0.62) Color.parseColor("#0B1020") else Color.WHITE
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER; letterSpacing = 0.02f
        }
        // dopasowanie wielkości tekstu do szerokości (margines 16 %) i wysokości
        var size = h * 0.42f
        tp.textSize = size
        val maxW = w * 0.84f
        val tw = tp.measureText(text)
        if (tw > maxW) { size *= maxW / tw; tp.textSize = size }
        size = min(size, h * 0.5f); tp.textSize = size
        val fm = tp.fontMetrics
        val baseline = h / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(text, w / 2f, baseline, tp)
        return bmp
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val r = (Color.red(a) * (1 - t) + Color.red(b) * t).toInt()
        val g = (Color.green(a) * (1 - t) + Color.green(b) * t).toInt()
        val bl = (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), bl.coerceIn(0, 255))
    }

    private fun luminance(c: Int): Double =
        (0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)) / 255.0
}
