package pl.iptv.tv.filemanager

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.InputStream
import java.lang.ref.WeakReference

/**
 * (po 7.46) Eksplorator plików – etap 3: odbiór plików z telefonu przez lokalny serwer stron ([pl.iptv.tv.remote.RemoteServer]).
 * - Strona `/files` (kod QR w eksploratorze, PIN w `#pin=`) – wybór plików, wysyłka po jednym `POST /api/files/upload`
 *   (nagłówki `x-pin`, `x-name`, treść = surowy plik; postęp w przeglądarce telefonu).
 * - Plik trafia strumieniem (bufor 64 KB – także wielogigabajtowe filmy) do katalogu otwartego właśnie w eksploratorze ([Target]);
 *   bez otwartego eksploratora odbiór jest odrzucany (nikt nie wysyła plików „w ciemno”).
 */
object FilesRemote {
    private const val TAG = "FmRemote"

    /** Eksplorator przyjmujący pliki: bieżący katalog i odświeżenie po zapisie (wołane na głównym wątku). */
    interface Target {
        val uploadDir: String?
        fun onUploaded(path: String)
        fun onUploadProgress(name: String, done: Long, total: Long) {}
    }

    private var target: WeakReference<Target>? = null
    private val main = Handler(Looper.getMainLooper())
    /** Przyjęte pliki (testy). */
    @Volatile var received = 0; private set

    fun attach(t: Target) { target = WeakReference(t) }
    fun detach(t: Target) { if (target?.get() === t) target = null }
    val attached: Boolean get() = target?.get() != null

    /** Odbiór pliku (wątek serwera). Zwraca (ok, komunikat dla telefonu). */
    fun receive(pinOk: Boolean, name: String, input: InputStream, length: Long): Pair<Boolean, String> {
        if (!pinOk) return false to "Błędny kod PIN"
        val t = target?.get() ?: return false to "Otwórz eksplorator plików na telewizorze"
        val dir = t.uploadDir ?: return false to "Wybierz folder w eksploratorze na telewizorze"
        if (name.isBlank()) return false to "Brak nazwy pliku"
        return try {
            var last = 0L
            val path = FileRepository.receiveStream(dir, name, input, length) { done ->
                if (done - last >= 2 * 1024 * 1024 || done == length) { last = done; main.post { target?.get()?.onUploadProgress(name, done, length) } }
            }
            received++
            main.post { target?.get()?.onUploaded(path) }
            true to "Zapisano: ${FsPath.name(path)}"
        } catch (e: Throwable) {
            Log.w(TAG, "odbiór $name: $e")
            false to (e.message ?: "Błąd zapisu")
        }
    }

    fun page(deviceName: String): String = """<!doctype html><html lang="pl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Wyślij pliki na telewizor</title><style>body{font-family:sans-serif;background:#0F141F;color:#F8FAFC;margin:0;padding:20px}
input,button{width:100%;box-sizing:border-box;font-size:18px;padding:12px;margin:6px 0;border-radius:12px;border:1px solid #334155;background:#121722;color:#F8FAFC}
button{background:#3B82F6;border:0;font-weight:bold}small{color:#94A3B8}.f{margin:8px 0;padding:10px;border-radius:10px;background:#121722}
.b{height:6px;border-radius:3px;background:#334155;margin-top:6px}.b i{display:block;height:6px;border-radius:3px;background:#38BDF8;width:0}</style></head>
<body><h2>📁 Wyślij pliki: ${deviceName.replace("<", "")}</h2><p><small>Pliki (listy .m3u, napisy .srt, filmy, paczki .apk) trafią do folderu otwartego w eksploratorze na telewizorze.</small></p>
<input type="file" id="f" multiple><button onclick="go()">Wyślij</button>
<input id="p" placeholder="PIN z telewizora" inputmode="numeric"><div id="l"></div>
<script>var h=location.hash.match(/pin=(\d+)/);if(h)document.getElementById('p').value=h[1];
function one(file,cb){var d=document.createElement('div');d.className='f';d.innerHTML='<b></b><div class="b"><i></i></div><small></small>';
d.querySelector('b').textContent=file.name;document.getElementById('l').appendChild(d);
var x=new XMLHttpRequest();x.open('POST','/api/files/upload');x.setRequestHeader('x-pin',document.getElementById('p').value);
x.setRequestHeader('x-name',encodeURIComponent(file.name));
x.upload.onprogress=function(e){if(e.lengthComputable)d.querySelector('i').style.width=(100*e.loaded/e.total)+'%'};
x.onload=function(){var m='';try{m=JSON.parse(x.responseText).message}catch(e){m=x.status};d.querySelector('small').textContent=m;d.querySelector('i').style.width='100%';cb()};
x.onerror=function(){d.querySelector('small').textContent='Brak połączenia z telewizorem';cb()};x.send(file)}
function go(){var fs=Array.from(document.getElementById('f').files),i=0;function n(){if(i<fs.length)one(fs[i++],n)}n()}</script></body></html>"""
}
