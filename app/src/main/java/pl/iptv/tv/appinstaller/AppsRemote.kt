package pl.iptv.tv.appinstaller

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.InputStream
import java.lang.ref.WeakReference

/**
 * (po 7.46) Szybki instalator – własny APK z telefonu (lokalny serwer stron [pl.iptv.tv.remote.RemoteServer], strona `/apps`).
 * - Link do pliku (`POST /api/apps/url`, treść = adres) → [ApkDownloadManager.startUrl]; plik `.apk` / `.apks` / `.xapk`
 *   (`POST /api/apps/upload`, nagłówek `x-name`, treść = surowy plik czytany strumieniem, bufor 64 KB) → `cacheDir/apk_downloads/`
 *   i od razu do instalatora.
 * - Wymaga PIN-u (`x-pin`) i otwartego ekranu „Pobierz aplikacje” ([attach]) – nikt nie wysyła aplikacji „w ciemno”.
 */
object AppsRemote {
    private const val TAG = "AppsRemote"
    const val URL_PATH = "/api/apps/url"
    const val UPLOAD = "/api/apps/upload"
    val EXTENSIONS = listOf(".apk", ".apks", ".xapk", ".apkm")
    private var target: WeakReference<Context>? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile var received = 0; private set

    fun attach(c: Context) { target = WeakReference(c) }
    fun detach(c: Context) { if (target?.get() === c) target = null }
    val attached get() = target?.get() != null

    fun receiveUrl(pinOk: Boolean, url: String): Pair<Boolean, String> {
        if (!pinOk) return false to "Błędny kod PIN"
        val c = target?.get() ?: return false to "Otwórz „Pobierz aplikacje” na telewizorze"
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false to "To nie jest adres http(s)"
        val id = "url_" + Integer.toHexString(u.hashCode())
        val name = u.substringBefore('?').substringAfterLast('/').ifBlank { "Aplikacja z linku" }
        main.post { ApkDownloadManager.startUrl(c, id, "", u, label = name) }
        received++
        return true to "Pobieranie na telewizorze: $name"
    }

    fun receiveFile(pinOk: Boolean, name: String, input: InputStream, length: Long): Pair<Boolean, String> {
        if (!pinOk) return false to "Błędny kod PIN"
        val c = target?.get() ?: return false to "Otwórz „Pobierz aplikacje” na telewizorze"
        val clean = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80)
        if (EXTENSIONS.none { clean.endsWith(it, true) }) return false to "Wyślij plik .apk, .apks albo .xapk"
        val id = "phone_" + Integer.toHexString(clean.hashCode())
        val dir = ApkDownloadManager.dir(c)
        val part = File(dir, "$id.part")
        return try {
            part.outputStream().use { o ->
                val buf = ByteArray(ApkDownloadManager.BUFFER)
                var done = 0L
                while (length < 0 || done < length) {
                    val n = input.read(buf, 0, if (length < 0) buf.size else minOf(buf.size.toLong(), length - done).toInt())
                    if (n < 0) break
                    o.write(buf, 0, n); done += n
                }
                if (length > 0 && done != length) throw IllegalStateException("Przesyłanie przerwane")
            }
            val kind = ApkDownloadManager.packageKind(part) ?: throw IllegalStateException("To nie jest pakiet aplikacji Android")
            val f = File(dir, id + if (kind == ApkDownloadManager.Kind.SPLIT) ".apks" else ".apk")
            f.delete(); if (!part.renameTo(f)) throw IllegalStateException("Błąd zapisu")
            received++
            main.post { ApkDownloadManager.addLocal(c, id, clean, f) }
            true to "Instalacja na telewizorze: $clean"
        } catch (e: Throwable) {
            part.delete(); Log.w(TAG, "odbiór $name: $e")
            false to (e.message ?: "Błąd zapisu")
        }
    }

    fun page(deviceName: String): String = """<!doctype html><html lang="pl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Zainstaluj aplikację na telewizorze</title><style>body{font-family:sans-serif;background:#0F141F;color:#F8FAFC;margin:0;padding:20px}
input,button{width:100%;box-sizing:border-box;font-size:18px;padding:12px;margin:6px 0;border-radius:12px;border:1px solid #334155;background:#121722;color:#F8FAFC}
button{background:#3B82F6;border:0;font-weight:bold}small{color:#94A3B8}h3{margin-top:26px}
.b{height:6px;border-radius:3px;background:#334155;margin-top:6px}.b i{display:block;height:6px;border-radius:3px;background:#38BDF8;width:0}</style></head>
<body><h2>📦 Zainstaluj aplikację: ${deviceName.replace("<", "")}</h2>
<input id="p" placeholder="PIN z telewizora" inputmode="numeric">
<h3>Link do pliku APK</h3><input id="u" placeholder="https://…/aplikacja.apk"><button onclick="url()">Pobierz na telewizorze</button><small id="um"></small>
<h3>Plik z telefonu</h3><small>.apk, .apks albo .xapk</small><input type="file" id="f" accept=".apk,.apks,.xapk,.apkm,application/vnd.android.package-archive">
<button onclick="up()">Wyślij i zainstaluj</button><div class="b"><i id="bar"></i></div><small id="fm"></small>
<script>var h=location.hash.match(/pin=(\d+)/);if(h)document.getElementById('p').value=h[1];
function pin(){return document.getElementById('p').value}
function msg(x,el){var m='';try{m=JSON.parse(x.responseText).message}catch(e){m=x.status};document.getElementById(el).textContent=m}
function url(){var x=new XMLHttpRequest();x.open('POST','$URL_PATH');x.setRequestHeader('x-pin',pin());x.onload=function(){msg(x,'um')};
x.onerror=function(){document.getElementById('um').textContent='Brak połączenia z telewizorem'};x.send(document.getElementById('u').value)}
function up(){var f=document.getElementById('f').files[0];if(!f)return;var x=new XMLHttpRequest();x.open('POST','$UPLOAD');x.setRequestHeader('x-pin',pin());
x.setRequestHeader('x-name',encodeURIComponent(f.name));x.upload.onprogress=function(e){if(e.lengthComputable)document.getElementById('bar').style.width=(100*e.loaded/e.total)+'%'};
x.onload=function(){msg(x,'fm')};x.onerror=function(){document.getElementById('fm').textContent='Brak połączenia z telewizorem'};x.send(f)}</script></body></html>"""
}
