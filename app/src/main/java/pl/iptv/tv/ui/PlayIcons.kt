package pl.iptv.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * (po 7.46) Prawdziwe ikony aplikacji ze Sklepu Play – dla kafelków portali OTT („Telewizja internetowa”) i kart
 * szybkiego instalatora (aplikacje jeszcze niezainstalowane).
 * - Adres ikony z `og:image` strony aplikacji (play.google.com), rozmiar [SIZE] px (`=s512` – oryginał 512 × 512, bez
 *   zaokrągleń Google – kształt nadaje kafelek); plik `filesDir/`[DIR]`/<pakiet>.png`, brak ikony – znacznik na [MISS_TTL_MS].
 * - [tile] – ikona wpisana w kafelek o docelowym rozmiarze w pikselach: tło w kolorze brzegu ikony (logo „na całym kafelku”,
 *   bez pasków), tylko pomniejszanie z filtrowaniem – ostro w każdej rozdzielczości.
 */
object PlayIcons {
    private const val TAG = "PlayIcons"
    const val SIZE = 512
    const val DIR = "play_icons"
    const val MISS_TTL_MS = 24 * 3_600_000L
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    private val OG = Regex("<meta property=\"og:image\" content=\"(https://play-lh\\.googleusercontent\\.com/[^\"]+)\"")
    private val mem = LruCache<String, Bitmap>(48)
    private val locks = HashMap<String, Mutex>()
    internal var client: OkHttpClient = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    internal var pageBase = "https://play.google.com/store/apps/details?hl=pl&id="
    /** Testy / Robolectric: bez sieci. */
    internal var networkEnabled = android.os.Build.FINGERPRINT != "robolectric"
    @Volatile var fetches = 0; private set

    private fun dir(c: Context) = File(c.filesDir, DIR).apply { mkdirs() }
    private fun lock(pkg: String) = synchronized(locks) { locks.getOrPut(pkg) { Mutex() } }

    /** Tylko z pamięci / dysku (bez sieci) – do pierwszego rysowania. */
    fun cached(c: Context, pkg: String): Bitmap? {
        mem.get(pkg)?.let { return it }
        val f = File(dir(c), "$pkg.png")
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) }
            .getOrNull()?.also { mem.put(pkg, it) }
    }

    /** Ikona aplikacji [pkg] (dysk albo Sklep Play); null – brak sieci / aplikacji w sklepie. */
    suspend fun icon(c: Context, pkg: String): Bitmap? {
        if (pkg.isBlank()) return null
        cached(c, pkg)?.let { return it }
        return lock(pkg).withLock {
            cached(c, pkg)?.let { return@withLock it }
            val miss = File(dir(c), "$pkg.none")
            if (miss.isFile && System.currentTimeMillis() - miss.lastModified() < MISS_TTL_MS) return@withLock null
            if (!networkEnabled) return@withLock null
            withContext(Dispatchers.IO) {
                fetches++
                val bmp = runCatching { download(pkg) }.onFailure { Log.i(TAG, "$pkg: $it") }.getOrNull()
                if (bmp == null) { runCatching { miss.writeText("") }; return@withContext null }
                runCatching {
                    val tmp = File(dir(c), "$pkg.tmp"); tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    tmp.renameTo(File(dir(c), "$pkg.png")); miss.delete()
                }
                mem.put(pkg, bmp); bmp
            }
        }
    }

    /** Adres ikony z `og:image` z rozmiarem [SIZE] (bez zaokrągleń); czysta funkcja – testy. */
    fun iconUrl(html: String): String? = OG.find(html)?.groupValues?.get(1)?.let { u ->
        val base = u.substringBefore('=').ifBlank { u }
        "$base=s$SIZE"
    }

    private fun download(pkg: String): Bitmap? {
        val html = client.newCall(Request.Builder().url(pageBase + pkg).header("User-Agent", UA).header("Accept-Language", "pl").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            r.body?.string() ?: return null
        }
        val url = iconUrl(html) ?: return null
        val bytes = client.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            r.body?.bytes() ?: return null
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
    }

    /** Kolor tła ikony – piksel tuż przy rogu (ikony sklepu mają pełne tło). */
    fun edgeColor(icon: Bitmap): Int {
        val m = (icon.width * 0.04f).toInt().coerceAtLeast(1)
        val px = listOf(icon.getPixel(m, icon.height / 2), icon.getPixel(icon.width - 1 - m, icon.height / 2), icon.getPixel(icon.width / 2, m))
        return px.firstOrNull { android.graphics.Color.alpha(it) > 200 } ?: android.graphics.Color.rgb(20, 24, 32)
    }

    /** Brzegi ikony w jednym kolorze (pełne tło – logo wtapia się w kafelek bez rozmycia). */
    fun uniformEdges(icon: Bitmap): Boolean {
        val w = icon.width; val h = icon.height; val m = (w * 0.04f).toInt().coerceAtLeast(1)
        val px = listOf(icon.getPixel(m, h / 2), icon.getPixel(w - 1 - m, h / 2), icon.getPixel(w / 2, m), icon.getPixel(w / 2, h - 1 - m),
            icon.getPixel(m, m), icon.getPixel(w - 1 - m, h - 1 - m))
        val c0 = px[0]
        return px.all { c -> listOf(16, 8, 0).all { sh -> kotlin.math.abs(((c shr sh) and 0xFF) - ((c0 shr sh) and 0xFF)) <= 18 } }
    }

    /**
     * Ikona wpisana w prostokąt [w] × [h] px: tło w kolorze brzegu ikony, ikona na [fill] wysokości z zaokrągleniem [round]
     * (ułamek boku), pomniejszanie z filtrowaniem. Bitmapa ARGB_8888 (kolory bez pasm).
     */
    fun tile(icon: Bitmap, w: Int, h: Int, fill: Float = 0.9f, round: Float = 0.18f): Bitmap {
        val out = Bitmap.createBitmap(w.coerceAtLeast(8), h.coerceAtLeast(8), Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(edgeColor(icon))
        // tło z samej ikony: pomniejszona do 6 × 6 px i rozciągnięta z filtrowaniem = gładki gradient jej kolorów (bez „ramki” wokół
        // ikon z gradientem albo kształtem); ikona z przezroczystym tłem – zostaje kolor brzegu
        if (android.graphics.Color.alpha(icon.getPixel(1, 1)) > 200 && !uniformEdges(icon)) runCatching {
            val tiny = Bitmap.createScaledBitmap(icon, 6, 6, true)
            cv.drawBitmap(tiny, null, RectF(0f, 0f, out.width.toFloat(), out.height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
            cv.drawColor(0x33000000)
            tiny.recycle()
        }
        val side = min(out.width, out.height) * fill
        val l = (out.width - side) / 2f; val t = (out.height - side) / 2f
        val r = RectF(l, t, l + side, t + side)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        cv.save()
        if (round > 0) cv.clipPath(Path().apply { addRoundRect(r, side * round, side * round, Path.Direction.CW) })
        cv.drawBitmap(icon, null, r, p)
        cv.restore()
        return out
    }

    internal fun resetForTest() { mem.evictAll(); fetches = 0 }
}
