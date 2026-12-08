package pl.iptv.tv.gallerycast.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.iptv.tv.gallerycast.CastMediaStore
import java.io.File

/**
 * (po 7.46) Galeria z telefonu – etap 2: bezpieczne dekodowanie zdjęć 12–50 MP.
 * - `inJustDecodeBounds` → `inSampleSize` (potęga 2) tak, by obraz zmieścił się w rozmiarze ekranu (najwyżej 3840 × 2160),
 *   ARGB_8888 – zwykłe urządzenia, RGB_565 – mało RAM ([lowRam]: urządzenie „low RAM”, klasa pamięci ≤ 192 MB albo tryb szybki UI).
 * - Orientacja z EXIF + ręczny obrót (90° krokami) – bitmapa obracana raz i trzymana w pamięci podręcznej ([cache], limit bajtów).
 */
object CastPhotoDecoder {
    const val MAX_W = 3840
    const val MAX_H = 2160
    /** Dekodowania (testy). */
    @Volatile var decodes = 0; private set

    private var cacheBytes = 0
    private val cache: LruCache<String, Bitmap> by lazy {
        object : LruCache<String, Bitmap>(cacheBytes.coerceAtLeast(8 * 1024 * 1024)) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
    }

    fun lowRam(c: Context): Boolean {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.isLowRamDevice == true || (am?.memoryClass ?: 256) <= 192 || pl.iptv.tv.ui.DevicePerformanceProfile.lite
    }

    /** Granica rozmiaru: ekran (bez powiększania ponad 4K). */
    fun target(c: Context): Pair<Int, Int> {
        val dm = c.resources.displayMetrics
        val w = maxOf(dm.widthPixels, dm.heightPixels).coerceIn(1280, MAX_W)
        val h = minOf(dm.widthPixels, dm.heightPixels).coerceIn(720, MAX_H)
        return w to h
    }

    private fun init(c: Context) {
        if (cacheBytes > 0) return
        val max = Runtime.getRuntime().maxMemory()
        cacheBytes = (max / (if (lowRam(c)) 10 else 6)).coerceAtMost(96L * 1024 * 1024).toInt()
    }

    fun cached(id: String, deg: Int): Bitmap? = cache.get("$id@$deg")

    /** Zdjęcie gotowe do wyświetlenia (wątek IO): obrót = EXIF + [extraDeg]. Null – plik nieczytelny. */
    suspend fun load(c: Context, id: String, f: File, extraDeg: Int): Bitmap? = withContext(Dispatchers.IO) {
        init(c)
        val deg = ((extraDeg % 360) + 360) % 360
        cache.get("$id@$deg")?.let { return@withContext it }
        val base = cache.get("$id@0") ?: decode(c, f)?.also { cache.put("$id@0", it) } ?: return@withContext null
        if (deg == 0) return@withContext base
        val copy = base.copy(base.config ?: Bitmap.Config.ARGB_8888, false) ?: return@withContext base
        CastMediaStore.rotate(copy, deg).also { cache.put("$id@$deg", it) }
    }

    /** Dekodowanie próbkowane z poprawką EXIF. */
    fun decode(c: Context, f: File): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        val exif = CastMediaStore.exifDegrees(f)
        val (tw, th) = target(c)
        // zdjęcie pionowe po obrocie EXIF mieści się w ekranie wysokością – granica liczona dla obróconych wymiarów
        val (w, h) = if (exif == 90 || exif == 270) o.outHeight to o.outWidth else o.outWidth to o.outHeight
        val low = lowRam(c)
        o.inJustDecodeBounds = false
        o.inSampleSize = CastMediaStore.sampleFor(w, h, if (low) tw * 3 / 4 else tw, if (low) th * 3 / 4 else th)
            .let { s -> if (w / s > MAX_W || h / s > MAX_H) s * 2 else s }
        o.inPreferredConfig = if (low) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        decodes++
        val b = BitmapFactory.decodeFile(f.path, o) ?: return null
        CastMediaStore.rotate(b, exif)
    }.getOrNull()

    fun trim() { if (cacheBytes > 0) cache.evictAll() }
}

/**
 * Widok zdjęć z przejściami 60 FPS: dwa [ImageView] (bieżący / następny), animowane tylko właściwościami widoku (alpha, przesunięcie,
 * skala – RenderNode, bez ponownego rysowania bitmapy). Przejścia: 0 – przenikanie, 1 – Ken Burns (przenikanie + powolny najazd
 * kamery na czas pokazu), 2 – przesunięcie w kierunku ruchu.
 */
class CastPhotoViewer(c: Context) : FrameLayout(c) {
    companion object {
        const val FADE_MS = 450L
        const val SLIDE_MS = 420L
        const val KEN_SCALE = 1.12f
    }

    private val views = arrayOf(img(), img())
    private var front = 0
    /** Wyświetlone zdjęcia (testy). */
    var shown = 0; private set
    var currentKey: String? = null; private set

    init { views.forEach { addView(it, LayoutParams(-1, -1)) } }   // (etap 3) bez własnego tła – ekran oczekiwania pokazuje tło motywu

    private fun img() = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; alpha = 0f }

    /**
     * Pokazanie [bmp]: [transition] jak wyżej, [dir] – kierunek (+1 następne, −1 poprzednie), [holdMs] – czas pokazu
     * (najazd Ken Burns rozłożony na cały ten czas).
     */
    fun show(key: String, bmp: Bitmap?, transition: Int, dir: Int, holdMs: Long, animate: Boolean = true) {
        currentKey = key
        val old = views[front]; front = 1 - front
        val cur = views[front]
        cur.animate().cancel(); old.animate().cancel()
        cur.setImageBitmap(bmp)
        cur.scaleX = 1f; cur.scaleY = 1f; cur.translationX = 0f; cur.translationY = 0f
        bringChildToFront(cur)
        shown++
        val w = width.toFloat().takeIf { it > 0 } ?: resources.displayMetrics.widthPixels.toFloat()
        val clearOld = Runnable { if (views[front] !== old) { old.alpha = 0f; old.setImageDrawable(null); old.translationX = 0f } }
        if (!animate) { cur.alpha = 1f; clearOld.run(); return }
        when (transition) {
            2 -> {
                cur.alpha = 1f; cur.translationX = w * dir
                cur.animate().translationX(0f).setDuration(SLIDE_MS).setInterpolator(DecelerateInterpolator(1.6f)).withLayer().start()
                old.animate().translationX(-w * dir).setDuration(SLIDE_MS).setInterpolator(DecelerateInterpolator(1.6f)).withLayer().withEndAction(clearOld).start()
            }
            else -> {
                cur.alpha = 0f
                cur.animate().alpha(1f).setDuration(FADE_MS).setInterpolator(LinearInterpolator()).withLayer().withEndAction {
                    clearOld.run()
                    if (transition == 1 && bmp != null) kenBurns(cur, holdMs)
                }.start()
                old.animate().alpha(0f).setDuration(FADE_MS).withLayer().start()
            }
        }
    }

    private fun kenBurns(v: ImageView, ms: Long) {
        if (pl.iptv.tv.ui.DevicePerformanceProfile.uiLow) return
        val dx = (if (shown % 2 == 0) 1 else -1) * v.width * 0.03f
        val dy = (if (shown % 3 == 0) 1 else -1) * v.height * 0.02f
        v.animate().scaleX(KEN_SCALE).scaleY(KEN_SCALE).translationX(dx).translationY(dy)
            .setDuration(ms.coerceAtLeast(2000)).setInterpolator(LinearInterpolator()).start()
    }

    /** Ukrycie (film na ekranie): bitmapy zwolnione z widoków. */
    fun clear() {
        currentKey = null
        views.forEach { it.animate().cancel(); it.alpha = 0f; it.setImageDrawable(null) }
    }

    val hasImage: Boolean get() = (views[front].drawable != null)
    fun frontView(): View = views[front]
}
