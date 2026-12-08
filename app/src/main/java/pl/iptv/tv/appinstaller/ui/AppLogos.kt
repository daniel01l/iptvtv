package pl.iptv.tv.appinstaller.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import pl.iptv.tv.appinstaller.CatalogAppItem
import kotlin.math.min

/**
 * (po 7.46) Logo kafelka sklepu – zawsze ostre, bez przeskalowania w górę:
 * - aplikacja zainstalowana – jej baner TV (16:9) albo ikona z zasobów najwyższej gęstości (`DENSITY_XXXHIGH`), rysowana raz
 *   w docelowym rozmiarze na tle w kolorze marki;
 * - niezainstalowana bez [CatalogAppItem.iconUrl] – ikona ze Sklepu Play ([pl.iptv.tv.ui.PlayIcons]), a bez sieci – logo słowne rysowane wektorowo (gradient koloru marki + nazwa).
 * Bitmapy ARGB_8888 (bez RGB_565 – kolory marek bez pasm), pamięć [CACHE] wpisów.
 */
object AppLogos {
    private const val CACHE = 64
    private val cache = LruCache<String, ImageBitmap>(CACHE)
    @Volatile var renders = 0; private set

    suspend fun get(c: Context, item: CatalogAppItem, installed: Boolean, wPx: Int, hPx: Int): ImageBitmap {
        val key = "${item.id}|$installed|$wPx"
        cache.get(key)?.let { return it }
        // niezainstalowana: prawdziwa ikona ze Sklepu Play (512 px, pamięć na dysku), dopiero bez niej logo słowne
        val bmp = (if (installed) fromPackage(c, item, wPx, hPx) else null)
            ?: pl.iptv.tv.ui.PlayIcons.icon(c, item.packageName)?.let { pl.iptv.tv.ui.PlayIcons.tile(it, wPx, hPx) }
            ?: wordmark(item, wPx, hPx)
        renders++
        return bmp.asImageBitmap().also { cache.put(key, it) }
    }

    private fun hiRes(pm: PackageManager, pkg: String, res: Int): Drawable? = runCatching {
        if (res == 0) null else pm.getResourcesForApplication(pkg).getDrawableForDensity(res, DisplayMetrics.DENSITY_XXXHIGH, null)
    }.getOrNull()

    private fun fromPackage(c: Context, item: CatalogAppItem, w: Int, h: Int): Bitmap? {
        val pm = c.packageManager
        val ai = runCatching { pm.getApplicationInfo(item.packageName, 0) }.getOrNull() ?: return null
        val banner = hiRes(pm, item.packageName, ai.banner) ?: runCatching { pm.getApplicationBanner(ai) }.getOrNull()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        if (banner != null) {
            // baner wpisany w 16:9 bez zniekształceń (proporcje własne)
            val bw = banner.intrinsicWidth.takeIf { it > 0 } ?: w; val bh = banner.intrinsicHeight.takeIf { it > 0 } ?: h
            val s = min(w / bw.toFloat(), h / bh.toFloat())
            val dw = (bw * s).toInt(); val dh = (bh * s).toInt()
            background(cv, item, w, h, dark = true)
            banner.setBounds((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2); banner.draw(cv)
            return bmp
        }
        val icon = hiRes(pm, item.packageName, ai.icon) ?: runCatching { pm.getApplicationIcon(ai) }.getOrNull() ?: return null
        background(cv, item, w, h, dark = false)
        val side = (h * 0.74f).toInt()
        icon.setBounds((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2); icon.draw(cv)
        return bmp
    }

    private fun brand(item: CatalogAppItem) = runCatching { Color.parseColor(item.brandColor) }.getOrDefault(Color.parseColor("#2F80ED"))

    private fun background(cv: Canvas, item: CatalogAppItem, w: Int, h: Int, dark: Boolean) {
        val b = brand(item)
        val top = if (dark) blend(b, Color.BLACK, 0.55f) else blend(b, Color.WHITE, 0.12f)
        val bottom = if (dark) blend(b, Color.BLACK, 0.75f) else blend(b, Color.BLACK, 0.25f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, bottom, Shader.TileMode.CLAMP) }
        cv.drawRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
    }

    fun wordmark(item: CatalogAppItem, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w.coerceAtLeast(16), h.coerceAtLeast(9), Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        background(cv, item, bmp.width, bmp.height, dark = false)
        val b = brand(item)
        val ink = if (luminance(b) > 0.62) Color.parseColor("#0B1020") else Color.WHITE
        val text = item.logoText.ifBlank { item.name }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = ink; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER
        }
        var size = bmp.height * 0.36f; tp.textSize = size
        val maxW = bmp.width * 0.82f
        val tw = tp.measureText(text); if (tw > maxW) { size *= maxW / tw; tp.textSize = size }
        val fm = tp.fontMetrics
        cv.drawText(text, bmp.width / 2f, bmp.height / 2f - (fm.ascent + fm.descent) / 2f, tp)
        return bmp
    }

    private fun blend(a: Int, b: Int, t: Float) = Color.rgb((Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(), (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
    private fun luminance(c: Int) = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0

    fun clear() { cache.evictAll() }
}
