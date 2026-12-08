package pl.iptv.tv.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * (po 7.46, przeglądarka – etap 1) Ikony kafelków ulubionych stron – bez WebView:
 * 1. strona główna (pierwsze [HTML_MAX] bajtów) → `<link rel="apple-touch-icon">` / `icon` – największa wg `sizes`
 *    (apple-touch-icon ma pierwszeństwo przy równym rozmiarze, bo zwykle jest 180 px i bez przezroczystych marginesów),
 * 2. zapas: `/apple-touch-icon.png`, `/favicon.ico`.
 * Wynik – pamięć RAM ([LruCache]) i plik `cacheDir/favicons/<sha1>.png` (także brak ikony – plik pusty, ponowna próba po [MISS_TTL_MS]).
 */
object FaviconLoader {
    const val HTML_MAX = 256 * 1024
    const val ICON_MAX = 512 * 1024
    const val TARGET_PX = 192
    const val MISS_TTL_MS = 24 * 3600_000L
    private const val UA = "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    private val mem = LruCache<String, Bitmap>(64)
    private val gate = Semaphore(4)
    var client: OkHttpClient = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS).followRedirects(true).build()

    /** Liczba pobrań z sieci (testy). */
    @Volatile var fetches = 0; private set

    data class Link(val href: String, val size: Int, val apple: Boolean)

    fun cached(url: String): Bitmap? = mem.get(key(url))

    /** Mało pamięci (onTrimMemory) – ikony zostają tylko na dysku. */
    fun trim() = mem.evictAll()

    suspend fun load(c: Context, url: String): Bitmap? {
        val k = key(url)
        mem.get(k)?.let { return it }
        return withContext(Dispatchers.IO) {
            val f = File(File(c.cacheDir, "favicons").apply { mkdirs() }, "$k.png")
            if (f.exists()) {
                if (f.length() > 0) BitmapFactory.decodeFile(f.path)?.let { mem.put(k, it); return@withContext it }
                else if (System.currentTimeMillis() - f.lastModified() < MISS_TTL_MS) return@withContext null
            }
            val bmp = gate.withPermit { runCatching { fetch(url) }.getOrNull() }
            runCatching {
                if (bmp != null) f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } else f.writeBytes(ByteArray(0))
            }
            bmp?.also { mem.put(k, it) }
        }
    }

    private fun fetch(site: String): Bitmap? {
        val base = site.toHttpUrlOrNull() ?: return null
        fetches++
        val html = get(base.toString(), HTML_MAX)?.toString(Charsets.UTF_8).orEmpty()
        val candidates = links(html).sortedWith(compareByDescending<Link> { it.size.coerceAtMost(512) }.thenByDescending { it.apple })
            .mapNotNull { base.resolve(it.href)?.toString() } +
            listOfNotNull(base.resolve("/apple-touch-icon.png")?.toString(), base.resolve("/favicon.ico")?.toString())
        for (u in candidates.distinct()) {
            val bytes = get(u, ICON_MAX) ?: continue
            val b = decode(bytes) ?: continue
            if (b.width >= 16) return b
        }
        return null
    }

    private fun get(url: String, max: Int): ByteArray? = runCatching {
        client.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            val s = r.body?.byteStream() ?: return@use null
            val buf = java.io.ByteArrayOutputStream(); val tmp = ByteArray(8192)
            while (buf.size() < max) { val n = s.read(tmp); if (n < 0) break; buf.write(tmp, 0, n) }
            buf.toByteArray()
        }
    }.getOrNull()

    private fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= TARGET_PX) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private val LINK = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private fun attr(tag: String, name: String) =
        Regex("\\b$name\\s*=\\s*(\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE).find(tag)?.let { m ->
            m.groupValues[2].ifEmpty { m.groupValues[3] }.ifEmpty { m.groupValues[4] }
        }

    /** Ikony z nagłówka strony (testy). */
    fun links(html: String): List<Link> = LINK.findAll(html).mapNotNull { m ->
        val tag = m.value
        val rel = attr(tag, "rel")?.lowercase() ?: return@mapNotNull null
        val href = attr(tag, "href")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val apple = "apple-touch-icon" in rel
        if (!apple && rel.split(' ').none { it == "icon" }) return@mapNotNull null
        val size = attr(tag, "sizes")?.lowercase()?.split(' ')?.mapNotNull { it.substringBefore('x').toIntOrNull() }?.maxOrNull()
            ?: if (apple) 180 else 16
        Link(href.replace("&amp;", "&"), size, apple)
    }.toList()

    private fun key(url: String): String = MessageDigest.getInstance("SHA-1").digest(BrowserStore.hostOf(url).lowercase().toByteArray())
        .joinToString("") { "%02x".format(it) }
}
