package pl.iptv.tv.gallerycast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/** Element sesji galerii: plik w `cacheDir/gallery_cast_session/`. [taken] – czas wykonania (z telefonu, do kolejności „z wyjazdu”). */
data class CastItem(val id: String, val name: String, val file: File, val video: Boolean, val size: Long, val taken: Long, val thumb: File?)

/**
 * (po 7.46) Galeria z telefonu – etap 1: pliki sesji.
 * - Zapis wyłącznie strumieniem: treść `multipart/form-data` czytana buforem [BUFFER] 64 KB prosto do pliku ([MultipartReader]) –
 *   żaden plik (zdjęcie 50 MP, film 4K) nie trafia w całości do pamięci.
 * - Ochrona miejsca: przed zapisem [RESERVE_BYTES] wolnego miejsca musi zostać (boksy 8 / 32 GB).
 * - Sprzątanie: katalog sesji przenoszony (szybka zmiana nazwy) do kosza i usuwany w tle – przy końcu sesji ([clear]) i raz przy starcie
 *   procesu ([cleanStale]; sesja żyje tylko w pamięci procesu, więc pliki z poprzedniego procesu są zawsze śmieciami).
 */
object CastMediaStore {
    private const val TAG = "GalleryCast"
    const val DIR = "gallery_cast_session"
    private const val TRASH = "gallery_cast_trash_"
    const val BUFFER = 64 * 1024
    const val RESERVE_BYTES = 512L * 1024 * 1024
    const val THUMB_PX = 480
    val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")
    val VIDEO_EXT = setOf("mp4", "mov", "m4v", "3gp", "mkv", "webm")

    private val ids = AtomicInteger(0)
    @Volatile private var cleaned = false
    /** Usunięte katalogi (testy). */
    @Volatile var cleanups = 0; private set
    /** Wolne miejsce (testy podmieniają – Robolectric zwraca 0). */
    var freeBytes: (File) -> Long = { d -> runCatching { android.os.StatFs(d.path).availableBytes }.getOrDefault(Long.MAX_VALUE) }

    fun dir(c: Context): File = File(c.cacheDir, DIR)

    /** Raz na proces: pozostałości poprzedniego procesu (sesja nie przeżywa zabicia procesu) – do kosza i usunięcie w tle. */
    @Synchronized fun cleanStale(c: Context) {
        if (cleaned) return
        cleaned = true
        moveToTrash(c)
        c.cacheDir.listFiles()?.filter { it.name.startsWith(TRASH) }?.forEach { deleteAsync(it) }
    }

    /** Koniec sesji: wszystkie pliki sesji usunięte (w tle; katalog od razu pusty dla następnej sesji). */
    @Synchronized fun clear(c: Context) { cleaned = true; moveToTrash(c) }

    private fun moveToTrash(c: Context) {
        val d = dir(c)
        if (!d.exists()) return
        val t = File(c.cacheDir, TRASH + System.nanoTime())
        if (d.renameTo(t)) deleteAsync(t) else deleteAsync(d)
    }

    private fun deleteAsync(f: File) {
        cleanups++
        val run = Runnable { runCatching { f.deleteRecursively() } }
        if (android.os.Build.FINGERPRINT == "robolectric") run.run() else Thread(run, "GalleryCastClean").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    fun kindOf(name: String, mime: String?): Boolean? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext in VIDEO_EXT -> true
            ext in IMAGE_EXT -> false
            mime?.startsWith("video/") == true -> true
            mime?.startsWith("image/") == true -> false
            else -> null
        }
    }

    fun cleanName(n: String): String = n.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f\"*:<>?|]"), "_").trim().take(120).ifBlank { "plik" }

    /**
     * Odbiór jednego żądania `multipart/form-data` (wątek serwera). Pole pliku: `file`; opcjonalne `taken` (ms, data wykonania).
     * Zwraca zapisany element; wyjątek – nic nie zostaje na dysku.
     */
    fun receive(c: Context, contentType: String, input: InputStream, length: Long, progress: ((String, Long) -> Unit)? = null): CastItem {
        val boundary = Regex("boundary=\"?([^\";]+)\"?").find(contentType)?.groupValues?.get(1) ?: throw IOException("Brak granicy multipart")
        val d = dir(c).apply { mkdirs() }
        if (length > 0 && freeBytes(d) - length < RESERVE_BYTES) throw IOException("Za mało miejsca na telewizorze")
        val reader = MultipartReader(input, boundary)
        var taken = 0L; var saved: Triple<File, String, Boolean>? = null; var size = 0L
        try {
            while (true) {
                val part = reader.nextPart() ?: break
                if (part.filename == null) {
                    val v = reader.readSmall(4096)
                    if (part.name == "taken") taken = v.trim().toLongOrNull() ?: 0L
                    continue
                }
                if (saved != null) { reader.skipBody(); continue }
                val name = cleanName(part.filename)
                val video = kindOf(name, part.contentType) ?: run { reader.skipBody(); throw IOException("Nieobsługiwany plik: $name") }
                val id = ids.incrementAndGet().toString()
                val tmp = File(d, "u_$id.part")
                progress?.invoke(name, 0)
                try {
                    FileOutputStream(tmp).use { o ->
                        size = reader.copyBody(o) { done ->
                            if (done % (32L * BUFFER) < BUFFER && freeBytes(d) < RESERVE_BYTES / 2) throw IOException("Za mało miejsca na telewizorze")
                            progress?.invoke(name, done)
                        }
                        runCatching { o.fd.sync() }
                    }
                } catch (e: Throwable) { tmp.delete(); throw e }
                // (etap 3) każdy element we własnym folderze z oryginalną nazwą – zapis sesji na USB / w pamięci zachowuje nazwy z telefonu
                val f = File(File(d, id).apply { mkdirs() }, name)
                if (!tmp.renameTo(f)) { tmp.delete(); File(d, id).delete(); throw IOException("Błąd zapisu") }
                saved = Triple(f, name, video)
            }
        } catch (e: Throwable) { saved?.first?.parentFile?.deleteRecursively(); throw e }
        val (f, name, video) = saved ?: throw IOException("Brak pliku w żądaniu")
        if (size == 0L) { f.parentFile?.deleteRecursively(); throw IOException("Pusty plik") }
        val id = f.parentFile!!.name
        return CastItem(id, name, f, video, size, if (taken > 0) taken else System.currentTimeMillis(), thumbnail(f, video, id))
    }

    /** Miniatura 480 px (JPEG w `thumbs/`): zdjęcie – próbkowane z poprawką EXIF, film – klatka z 1. sekundy. Null – nie da się. */
    fun thumbnail(f: File, video: Boolean, id: String): File? = runCatching {
        val out = File(File(f.parentFile?.parentFile, "thumbs").apply { mkdirs() }, "$id.jpg")
        val bmp: Bitmap = if (video) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(f.path)
                val frame = (if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_PX, THUMB_PX)
                    else r.getFrameAtTime(1_000_000)) ?: return null
                scale(frame)
            } finally { runCatching { r.release() } }
        } else {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth <= 0) return null
            o.inJustDecodeBounds = false
            o.inSampleSize = sampleFor(o.outWidth, o.outHeight, THUMB_PX, THUMB_PX)
            o.inPreferredConfig = Bitmap.Config.RGB_565
            val b = BitmapFactory.decodeFile(f.path, o) ?: return null
            rotate(scale(b), exifDegrees(f))
        }
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        bmp.recycle()
        out
    }.onFailure { Log.w(TAG, "miniatura ${f.name}: $it") }.getOrNull()

    /** Największa potęga 2, przy której obraz mieści się w [maxW] × [maxH]. */
    fun sampleFor(w: Int, h: Int, maxW: Int, maxH: Int): Int {
        var s = 1
        while (w / s > maxW || h / s > maxH) s *= 2
        return s
    }

    private fun scale(b: Bitmap): Bitmap {
        val k = minOf(1f, THUMB_PX.toFloat() / maxOf(b.width, b.height))
        if (k >= 1f) return b
        val s = Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
        if (s !== b) b.recycle()
        return s
    }

    fun exifDegrees(f: File): Int = runCatching {
        when (android.media.ExifInterface(f.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90, android.media.ExifInterface.ORIENTATION_TRANSPOSE -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270, android.media.ExifInterface.ORIENTATION_TRANSVERSE -> 270
            else -> 0
        }
    }.getOrDefault(0)

    /** Obrót bitmapy (stara zwalniana). */
    fun rotate(b: Bitmap, deg: Int): Bitmap {
        val d = ((deg % 360) + 360) % 360
        if (d == 0) return b
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(d.toFloat()) }, true)
        if (r !== b) b.recycle()
        return r
    }
}

/**
 * Strumieniowy czytnik `multipart/form-data`: treść części przepisywana do celu w porcjach [CastMediaStore.BUFFER], w pamięci tylko
 * bufor + długość ogranicznika. Ogranicznik `\r\n--granica` szukany w buforze; strumień traktowany tak, jakby zaczynał się od `\r\n`
 * (pierwsza granica nie ma znaku końca wiersza przed sobą).
 */
class MultipartReader(private val input: InputStream, boundary: String) {
    class Part(val name: String?, val filename: String?, val contentType: String?)

    private val delim = ("\r\n--$boundary").toByteArray(Charsets.ISO_8859_1)
    private val buf = ByteArray(CastMediaStore.BUFFER + delim.size * 2)
    private var start = 0
    private var end = 0
    private var eof = false
    private var started = false
    private var finished = false

    init { buf[0] = '\r'.code.toByte(); buf[1] = '\n'.code.toByte(); end = 2 }

    private fun fill(): Boolean {
        if (eof) return false
        if (start > 0) { System.arraycopy(buf, start, buf, 0, end - start); end -= start; start = 0 }
        if (end == buf.size) return true
        val r = input.read(buf, end, buf.size - end)
        if (r < 0) { eof = true; return false }
        end += r; return true
    }

    private fun indexOfDelim(): Int {
        var i = start
        val last = end - delim.size
        val first = delim[0]
        while (i <= last) {
            if (buf[i] == first) { var k = 1; while (k < delim.size && buf[i + k] == delim[k]) k++; if (k == delim.size) return i }
            i++
        }
        return -1
    }

    /** Przepisanie treści bieżącej części do [out] (do ogranicznika). Zwraca liczbę bajtów. */
    fun copyBody(out: java.io.OutputStream?, onBytes: ((Long) -> Unit)? = null): Long {
        var total = 0L
        while (true) {
            val at = indexOfDelim()
            if (at >= 0) {
                val n = at - start
                if (n > 0) { out?.write(buf, start, n); total += n }
                start = at + delim.size
                onBytes?.invoke(total)
                return total
            }
            val safe = end - start - (delim.size - 1)
            if (safe > 0) { out?.write(buf, start, safe); start += safe; total += safe; onBytes?.invoke(total) }
            if (!fill()) throw IOException("Przerwane przesyłanie")
        }
    }

    fun skipBody() { copyBody(null) }

    fun readSmall(max: Int): String {
        val o = java.io.ByteArrayOutputStream()
        copyBody(object : java.io.OutputStream() {
            override fun write(b: Int) { if (o.size() < max) o.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, minOf(len, max - o.size()).coerceAtLeast(0)) }
        })
        return o.toString("UTF-8")
    }

    private fun readByte(): Int {
        if (start >= end && !fill()) return -1
        if (start >= end) return -1
        return buf[start++].toInt() and 0xFF
    }

    private fun readLine(): String? {
        val o = java.io.ByteArrayOutputStream()
        while (true) {
            val b = readByte(); if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) o.write(b)
            if (o.size() > 8192) throw IOException("Za długi nagłówek części")
        }
        return o.toString("UTF-8")
    }

    /** Następna część (po jej nagłówkach) albo null – koniec. */
    fun nextPart(): Part? {
        if (finished) return null
        if (!started) { started = true; skipBody() }
        val a = readByte(); val b = readByte()
        if (a == '-'.code && b == '-'.code || a < 0) { finished = true; return null }
        if (a != '\r'.code || b != '\n'.code) throw IOException("Błędny format multipart")
        var name: String? = null; var filename: String? = null; var type: String? = null
        while (true) {
            val line = readLine() ?: throw IOException("Przerwane przesyłanie")
            if (line.isEmpty()) break
            val low = line.lowercase()
            if (low.startsWith("content-disposition:")) {
                name = Regex("(?i)\\bname=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                filename = Regex("(?i)filename\\*=UTF-8''([^;]+)").find(line)?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                    ?: Regex("(?i)filename=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
            } else if (low.startsWith("content-type:")) type = line.substringAfter(':').trim()
        }
        return Part(name, filename, type)
    }
}
