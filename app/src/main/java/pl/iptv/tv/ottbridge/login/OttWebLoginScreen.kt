package pl.iptv.tv.ottbridge.login

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.browser.BrowserRemote
import pl.iptv.tv.browser.VirtualCursorOverlay
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.core.OttSessionVault
import pl.iptv.tv.ottbridge.export.OttM3uExporter
import pl.iptv.tv.ui.BaseActivity
import pl.iptv.tv.ui.CardSheet
import pl.iptv.tv.ui.Ui

/**
 * Logowanie do portalu operatora i przechwycenie sesji. Wygląd z aktywnego motywu, kursor D-pad ([VirtualCursorOverlay] –
 * ta sama warstwa co w przeglądarce) i kod QR do pisania z telefonu ([BrowserRemote] – zastępczy odbiorca, gdy przeglądarka
 * nie jest otwarta). Strona logowania dostaje wstrzyknięty skrypt [OttSessionCapture] (fetch / XHR, [android.webkit.JavascriptInterface]);
 * tokeny, ciasteczka i prawdziwe endpointy (katalog, `.mpd`, licencja Widevine) trafiają do [OttSessionVault].
 *
 * Po wykryciu sesji (albo „Gotowe”): zapis do magazynu, natychmiastowy eksport listy `.m3u` ([OttM3uExporter]), wyczyszczenie
 * pamięci WebView i jego całkowite zniszczenie (`stopLoading` → `about:blank` → `removeAllViews` → `destroy`).
 */
class OttWebLoginScreen : BaseActivity(), VirtualCursorOverlay.Host, BrowserRemote.TypeTarget {

    private lateinit var plugin: OttProviderPlugin
    private lateinit var capture: OttSessionCapture
    private var web: WebView? = null
    private var overlay: VirtualCursorOverlay? = null
    private lateinit var root: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var status: TextView
    private val main = Handler(Looper.getMainLooper())
    private var finishing = false
    private var usableTicks = 0
    /** Liczba zapytań w chwili nieudanej próby utworzenia listy (-1 – nie było). */
    private var failedAt = -1
    private var barVisible = true
    override val pausesLiveTv: Boolean get() = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_PROVIDER).orEmpty()
        val p = OttPluginRegistry.get(id)
        if (p == null) { I18n.makeToast(this, "Nieznany operator: $id", Toast.LENGTH_LONG).show(); finish(); return }
        plugin = p
        capture = OttSessionCapture(p.providerId)

        val pal = CardSheet.palette()
        root = FrameLayout(this).apply { setBackgroundColor(pal.panel or 0xFF000000.toInt()) }

        val w = runCatching { WebView(this) }.getOrNull()
        if (w == null) { I18n.makeToast(this, "To urządzenie nie ma przeglądarki systemowej (WebView)", Toast.LENGTH_LONG).show(); finish(); return }
        web = w
        root.addView(w, FrameLayout.LayoutParams(-1, -1))

        bar = buildBar(pal)
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val ov = VirtualCursorOverlay(this, this)
        overlay = ov
        root.addView(ov, FrameLayout.LayoutParams(-1, -1))
        bar.bringToFront()
        setThemedContent(root)
        setupWeb(w)
        BrowserRemote.attachFallback(this)
        w.loadUrl(intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: plugin.loginUrl)
        w.requestFocus()
    }

    private fun buildBar(pal: CardSheet.Palette): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(pal.panel or 0xFF000000.toInt()); setPadding(Ui.dp(16), Ui.dp(8), Ui.dp(12), Ui.dp(8))
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(context).apply {
            text = I18n.ts("Zaloguj się: ") + plugin.displayName; textSize = 16f; setTextColor(pal.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        status = TextView(context).apply {
            text = I18n.ts(HINT); textSize = 12f; setTextColor(pal.text2); maxLines = 2
        }
        col.addView(status)
        addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        addView(CardSheet.pill(context, I18n.ts("Gotowe"), pal) { completeLogin(manual = true) },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
        addView(CardSheet.pill(context, I18n.ts("Kod QR"), pal) { showQr() },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
        addView(CardSheet.pill(context, I18n.ts("Zamknij"), pal) { finish() },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
    }

    private fun setupWeb(w: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            @Suppress("DEPRECATION") setSupportMultipleWindows(false)
        }
        // wersja komputerowa portali – mobilna przekierowuje do pobrania aplikacji zamiast logowania
        pl.iptv.tv.browser.BrowserUa.applyDesktop(this, w)
        pl.iptv.tv.browser.ConsentBlocker.install(w)
        w.addJavascriptInterface(capture.bridge(), BRIDGE)
        w.isFocusable = true; w.isFocusableInTouchMode = true
        pl.iptv.tv.browser.WebSafety.watchRenderer(w) { status.text = I18n.ts("Strona nie odpowiada – wczytuję ponownie…") }
        w.webViewClient = object : pl.iptv.tv.browser.SafeWebViewClient() {
            /** Awaria renderera: nowy WebView z tą samą stroną zamiast zamknięcia aplikacji. */
            override fun onRendererGone(view: WebView, crashed: Boolean) {
                if (web !== view) return
                web = null
                if (isFinishing || isDestroyed) return
                val again = runCatching { WebView(this@OttWebLoginScreen) }.getOrNull() ?: run { finish(); return }
                web = again
                root.addView(again, 0, FrameLayout.LayoutParams(-1, -1))
                setupWeb(again)
                again.loadUrl(capture.pageUrl.takeIf { it.startsWith("http") } ?: plugin.loginUrl)
                status.text = I18n.ts("Strona przestała działać – wczytano ponownie")
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                url?.let { capture.pageUrl = it }
                view.evaluateJavascript(pl.iptv.tv.browser.BrowserUa.DESKTOP_JS, null)
                view.evaluateJavascript(OttSessionCapture.js(BRIDGE), null)   // hak fetch/XHR tuż po starcie strony
                view.evaluateJavascript(pl.iptv.tv.browser.ConsentBlocker.script(), null)
            }
            /** Odnośniki do sklepu z aplikacjami / instalacji aplikacji – zostajemy na stronie logowania (wersja WWW). */
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url?.toString().orEmpty()
                if (isAppRedirect(u)) {
                    status.text = I18n.ts("Strona chciała otworzyć sklep z aplikacjami – zostajemy w wersji WWW")
                    return true
                }
                return false
            }
            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(OttSessionCapture.js(BRIDGE), null)
                view.evaluateJavascript(pl.iptv.tv.browser.ConsentBlocker.script(), null)
                captureCookies(url); maybeAuto()
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) { url?.let { capture.pageUrl = it }; captureCookies(url) }
            /** `.mpd` / `.m3u8` i licencje widać też jako zasoby – nagłówków `fetch` tu nie ma, ale adres wystarcza. */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url?.toString()
                if (u != null) capture.note(request.method ?: "GET", u, request.requestHeaders?.let { org.json.JSONObject(it as Map<*, *>).toString() }, null)
                return null
            }
        }
    }

    private fun captureCookies(url: String?) {
        val host = url ?: plugin.loginUrl
        runCatching { CookieManager.getInstance().getCookie(host) }.getOrNull()?.takeIf { it.isNotBlank() }?.let { capture.cookies = it }
    }

    /** Po pojawieniu się tokenu + endpointu przez kilka sprawdzeń – automatyczne dokończenie (bez czekania na „Gotowe”). */
    private fun maybeAuto() {
        if (finishing) return
        // po nieudanej próbie – automat dopiero, gdy strona wyśle nowe zapytania (np. dokończone logowanie)
        val ready = capture.usable && capture.requests > failedAt + 3
        usableTicks = if (ready) usableTicks + 1 else 0
        if (failedAt < 0) status.text = I18n.ts(if (ready) "Wykryto sesję – kończę…" else HINT)
        if (usableTicks >= AUTO_TICKS) completeLogin(manual = false) else main.postDelayed(::maybeAuto, CHECK_MS)
    }

    /**
     * Zapis sesji i próba utworzenia listy. Strona logowania zostaje otwarta, dopóki lista się nie uda – dawniej WebView był
     * niszczony przed pobraniem listy, a błąd (np. przechwycony zły adres) zamykał ekran po sekundzie bez możliwości zalogowania.
     */
    private fun completeLogin(manual: Boolean) {
        if (finishing) return
        if (!manual && !capture.usable) return
        captureCookies(web?.url)
        if (manual && capture.requests == 0) { status.text = I18n.ts(HINT); return }
        finishing = true
        status.text = I18n.ts("Zapisywanie i tworzenie listy…")
        val vault = OttSessionVault.get(this)
        lifecycleScope.launch {
            val saved = runCatching {
                val base = vault.load(plugin.providerId)
                vault.save(capture.mergeInto(base))
            }.isSuccess
            (plugin as? pl.iptv.tv.ottbridge.providers.BaseWebLoginProvider)?.let { runCatching { it.primeLoginState() } }
            if (!saved) { finishing = false; status.text = I18n.ts("Nie udało się zapisać sesji – spróbuj ponownie"); return@launch }
            status.text = I18n.ts("Pobieranie listy kanałów z portalu…")
            val result = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(EXPORT_LIMIT_MS) { OttM3uExporter.export(this@OttWebLoginScreen, plugin) }
                    ?: throw OttException(I18n.ts("portal nie oddał listy kanałów w ${EXPORT_LIMIT_MS / 1000} s"))
            }
            if (result.isFailure) {
                val e = result.exceptionOrNull()
                val why = if (e is OttException && e.needsLogin) I18n.ts("Sesja niepełna – dokończ logowanie na stronie")
                    else I18n.ts("Listy nie udało się jeszcze pobrać: ") + (e?.message ?: "").take(120)
                // ekran zostaje: logowanie można dokończyć, a „Gotowe” spróbuje ponownie; automat czeka na nowe zapytania strony
                finishing = false; failedAt = capture.requests; usableTicks = 0
                status.text = why + I18n.ts(" · „Gotowe” – ponów")
                if (manual) I18n.makeToast(this@OttWebLoginScreen, why, Toast.LENGTH_LONG).show()
                main.postDelayed(::maybeAuto, CHECK_MS)
                return@launch
            }
            runCatching { vault.update(plugin.providerId) { it.copy(verified = true) } }
            (plugin as? pl.iptv.tv.ottbridge.providers.BaseWebLoginProvider)?.let { runCatching { it.primeLoginState() } }
            destroyWeb()
            I18n.makeToast(this@OttWebLoginScreen, I18n.ts("Lista „") + plugin.displayName + I18n.ts("” gotowa: ") + result.getOrThrow().count + I18n.ts(" kanałów"), Toast.LENGTH_LONG).show()
            // (ottbridge) kafelek portalu na Start: po utworzeniu listy przejdź od razu do Live TV na kategorii portalu
            if (intent.getBooleanExtra(EXTRA_OPEN_LIVE, false))
                runCatching { pl.iptv.tv.ottbridge.OttLauncher.switchAndOpen(this@OttWebLoginScreen, plugin) }
            finish()
        }
    }

    private fun destroyWeb() {
        val w = web ?: return; web = null
        runCatching {
            w.stopLoading(); w.webViewClient = pl.iptv.tv.browser.SafeWebViewClient(); w.loadUrl("about:blank")
            w.clearHistory(); w.clearCache(true)
            (w.parent as? ViewGroup)?.removeView(w); w.removeAllViews(); w.destroy()
        }
        runCatching { CookieManager.getInstance().flush() }
    }

    private fun showQr() {
        val ok = pl.iptv.tv.remote.RemoteServer.start(this)
        val base = pl.iptv.tv.remote.RemoteServer.pageUrl("/browser")
        if (!ok || base == null) { I18n.makeToast(this, "Brak sieci lokalnej – kod QR niedostępny", Toast.LENGTH_LONG).show(); return }
        val pin = pl.iptv.tv.remote.RemoteServer.ensurePin()
        val pal = CardSheet.palette()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Ui.dp(20), Ui.dp(8), Ui.dp(20), Ui.dp(4))
            addView(pl.iptv.tv.ui.QrCode.image(this@OttWebLoginScreen, "$base#pin=$pin", 220))
            addView(TextView(this@OttWebLoginScreen).apply {
                setTextColor(pal.text); textSize = 14f; gravity = Gravity.CENTER; setPadding(0, Ui.dp(10), 0, 0)
                text = I18n.ts("Zeskanuj telefonem (ta sama sieć Wi-Fi) i wpisuj adres lub login/hasło na stronie operatora.") +
                    "\n" + base + "\nPIN: " + pin
            })
        }
        Ui.dialog(this).setTitle(I18n.ts("Telefon jako klawiatura")).setView(box).setNegativeButton(I18n.ts("Zamknij"), null).show()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_MENU) { if (e.action == KeyEvent.ACTION_UP) toggleBar(); return true }
        if (!barVisible && overlay?.onKey(e) == true) return true
        return super.dispatchKeyEvent(e)
    }

    private fun toggleBar() { barVisible = !barVisible; bar.visibility = if (barVisible) View.VISIBLE else View.GONE
        if (barVisible) bar.bringToFront() else web?.requestFocus() }

    // ---- VirtualCursorOverlay.Host ----
    override fun target(): View? = web
    override fun web(): WebView? = web

    // ---- BrowserRemote.TypeTarget (telefon jako klawiatura) ----
    override fun alive() = !isFinishing && !isDestroyed && web != null
    override fun open(url: String) { main.post { web?.loadUrl(pl.iptv.tv.browser.BrowserStore.resolve(url) ?: url) } }
    override fun type(text: String, submit: Boolean) {
        main.post {
            val w = web ?: return@post
            val js = "(function(t,s){var e=document.activeElement;while(e&&e.shadowRoot&&e.shadowRoot.activeElement)e=e.shadowRoot.activeElement;" +
                "if(!e||!(e.isContentEditable||/^(INPUT|TEXTAREA)$/.test(e.tagName)))return 0;" +
                "if(t){if(e.isContentEditable){document.execCommand('insertText',false,t);}else{" +
                "var p=e.selectionStart==null?e.value.length:e.selectionStart,q=e.selectionEnd==null?p:e.selectionEnd;" +
                "var d=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');var nv=e.value.slice(0,p)+t+e.value.slice(q);" +
                "if(d&&d.set)d.set.call(e,nv);else e.value=nv;try{e.selectionStart=e.selectionEnd=p+t.length}catch(x){}" +
                "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}}" +
                "if(s){var o={key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true};e.dispatchEvent(new KeyboardEvent('keydown',o));" +
                "e.dispatchEvent(new KeyboardEvent('keyup',o));var f=e.form;if(f){if(f.requestSubmit)f.requestSubmit();else f.submit();}}return 1;})(" +
                org.json.JSONObject.quote(text) + "," + submit + ")"
            w.evaluateJavascript(js, null)
        }
    }

    override fun onDestroy() {
        BrowserRemote.detachFallback(this)
        main.removeCallbacksAndMessages(null)
        destroyWeb()
        overlay?.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROVIDER = "ott_provider"
        /** Konkretna ścieżka logowania (druga metoda SSO); brak – [OttProviderPlugin.loginUrl]. */
        const val EXTRA_URL = "ott_url"
        /** Po utworzeniu listy przejść od razu do Live TV na kategorii portalu (kafelek na Start). */
        const val EXTRA_OPEN_LIVE = "ott_open_live"
        const val BRIDGE = "OttCap"
        const val CHECK_MS = 1200L
        const val AUTO_TICKS = 2
        /** Najdłuższe tworzenie listy po zalogowaniu – potem komunikat i możliwość ponowienia (zamiast niekończącego się czekania). */
        const val EXPORT_LIMIT_MS = 45_000L
        private const val HINT = "Zaloguj się na stronie operatora. Listę kanałów utworzę po wykryciu sesji."

        /** Adres prowadzący do sklepu z aplikacjami albo uruchomienia aplikacji zamiast strony. */
        fun isAppRedirect(u: String): Boolean {
            val l = u.lowercase()
            if (l.startsWith("market:") || l.startsWith("intent:") || l.startsWith("itms") || l.startsWith("android-app:")) return true
            val host = runCatching { android.net.Uri.parse(u).host.orEmpty().lowercase() }.getOrDefault("")
            return host == "play.google.com" || host == "apps.apple.com" || host == "itunes.apple.com" ||
                host.endsWith("app.link") || host == "appgallery.huawei.com" || host.endsWith(".onelink.me")
        }

        fun intent(c: Context, providerId: String, url: String? = null): Intent =
            Intent(c, OttWebLoginScreen::class.java).putExtra(EXTRA_PROVIDER, providerId).apply { if (!url.isNullOrBlank()) putExtra(EXTRA_URL, url) }
    }
}
