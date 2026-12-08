package pl.iptv.tv.browser

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * (po 7.46, przeglądarka – etap 3) Telefon jako klawiatura przeglądarki – przez lokalny serwer HTTP aplikacji
 * ([pl.iptv.tv.remote.RemoteServer]: strona `/browser`, `POST /api/browser` z kodem PIN, kod QR obok paska adresu):
 * - [MODE_URL] – adres / fraza otwierana w przeglądarce (bez otwartej przeglądarki – start ekranu);
 * - [MODE_TEXT] / [MODE_ENTER] – tekst wpisany w aktywne pole strony (input / textarea / contenteditable, zdarzenia `input`),
 *   z [MODE_ENTER] także zatwierdzenie (Enter + wysłanie formularza); bez aktywnego pola – tekst w pasku adresu.
 * Aktywność przeglądarki trzymana słabym odwołaniem ([attach] / [detach]) – bez wycieku ekranu.
 */
object BrowserRemote {
    const val MODE_URL = "url"; const val MODE_TEXT = "text"; const val MODE_ENTER = "enter"
    const val MAX_TEXT = 4000
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var ref: WeakReference<BrowserActivity>? = null

    fun attach(a: BrowserActivity) { ref = WeakReference(a) }
    fun detach(a: BrowserActivity) { if (ref?.get() === a) ref = null }
    fun current(): BrowserActivity? = ref?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    /**
     * (ottbridge) Zastępczy odbiorca pisania z telefonu, gdy przeglądarka nie jest otwarta – np. ekran logowania operatora OTT
     * z własnym WebView. Rejestrowany słabym odwołaniem; `null` = brak.
     */
    interface TypeTarget { fun type(text: String, submit: Boolean); fun open(url: String); fun alive(): Boolean }
    @Volatile private var fallback: WeakReference<TypeTarget>? = null
    fun attachFallback(t: TypeTarget) { fallback = WeakReference(t) }
    fun detachFallback(t: TypeTarget) { if (fallback?.get() === t) fallback = null }
    private fun fallbackTarget(): TypeTarget? = fallback?.get()?.takeIf { it.alive() }

    /** Wywoływane z wątku serwera; odpowiedź dla telefonu (ok, komunikat). */
    fun receive(app: Context, mode: String, text: String): Pair<Boolean, String> {
        val t = text.trim().take(MAX_TEXT)
        if (Looper.myLooper() == Looper.getMainLooper()) return handle(app, mode, t)
        var res = false to "Telewizor nie odpowiada"
        val done = CountDownLatch(1)
        main.post { res = runCatching { handle(app, mode, t) }.getOrElse { false to "Błąd: ${it.message}" }; done.countDown() }
        done.await(3, TimeUnit.SECONDS)
        return res
    }

    private fun handle(app: Context, mode: String, t: String): Pair<Boolean, String> {
        if (t.isEmpty() && mode != MODE_ENTER) return false to "Pusty tekst"
        val a = current()
        return when (mode) {
            MODE_URL -> {
                if (BrowserStore.resolve(t) == null) return false to "Pusty adres"
                when {
                    a != null -> { a.remoteOpen(t); true to "Otwarto na telewizorze" }
                    fallbackTarget() != null -> { fallbackTarget()!!.open(t); true to "Otwarto na telewizorze" }
                    else -> runCatching { app.startActivity(BrowserActivity.intent(app, t).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true to "Otwieranie przeglądarki na telewizorze" }
                        .getOrElse { false to "Nie udało się otworzyć przeglądarki" }
                }
            }
            MODE_TEXT, MODE_ENTER -> (a?.let { { s: String, sub: Boolean -> it.remoteType(s, sub) } }
                ?: fallbackTarget()?.let { { s: String, sub: Boolean -> it.type(s, sub) } })
                ?.let { it(t, mode == MODE_ENTER); true to "Wysłano na telewizor" }
                ?: (false to "Przeglądarka nie jest otwarta na telewizorze")
            else -> false to "Nieznane polecenie"
        }
    }

    /** Strona dla telefonu (PIN z kodu QR w części `#pin=` – nie trafia do serwera). */
    fun page(deviceName: String): String = """<!doctype html><html lang="pl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Przeglądarka – telefon jako klawiatura</title><style>body{font-family:sans-serif;background:#0F141F;color:#F8FAFC;margin:0;padding:20px}
textarea,input,button{width:100%;box-sizing:border-box;font-size:18px;padding:12px;margin:6px 0;border-radius:12px;border:1px solid #334155;background:#121722;color:#F8FAFC}
textarea{min-height:110px}button{background:#3B82F6;border:0;font-weight:bold}button.s{background:#1E293B}small{color:#94A3B8}</style></head>
<body><h2>🌐 Przeglądarka: ${deviceName.replace("<", "")}</h2><p><small>Wpisz adres strony albo tekst – trafi na telewizor.</small></p>
<textarea id="t" placeholder="Adres strony albo tekst" autofocus></textarea>
<button onclick="s('url')">Otwórz na telewizorze</button>
<button class="s" onclick="s('text')">Wpisz w aktywne pole</button>
<button class="s" onclick="s('enter')">Wpisz i zatwierdź (Enter)</button>
<input id="p" placeholder="PIN z telewizora" inputmode="numeric"><p id="m"></p>
<script>var h=location.hash.match(/pin=(\d+)/);if(h)document.getElementById('p').value=h[1];
function s(m){fetch('/api/browser',{method:'POST',headers:{'x-pin':document.getElementById('p').value,'x-mode':m},body:document.getElementById('t').value})
.then(r=>r.json()).then(j=>{document.getElementById('m').textContent=j.message;if(j.ok&&m!='text')document.getElementById('t').value=''})
.catch(()=>document.getElementById('m').textContent='Brak połączenia z telewizorem')}</script></body></html>"""
}
