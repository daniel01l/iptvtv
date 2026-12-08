package pl.iptv.tv.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import pl.iptv.tv.data.YtSession

/**
 * (7.39) Okno „Połącz konto YouTube (Sesja)”: przeglądarka systemowa (WebView) tworzona dopiero po otwarciu okna, z logowaniem
 * Google → YouTube. Po wykryciu ciasteczek zalogowanego konta w [CookieManager] ([YtSession.isLoggedCookie]: SAPISID /
 * `__Secure-3PAPISID` + SID) nagłówek Cookie trafia do szyfrowanego magazynu ([YtSession.save]), okno się zamyka, a WebView jest od
 * razu niszczony (`destroy()` – bez zajmowania pamięci na telewizorach 32-bitowych); kopia ciasteczek w przeglądarce aplikacji jest
 * usuwana. Urządzenie bez WebView (część Android TV) – komunikat zamiast awarii. Hasło wpisuje użytkownik wyłącznie na stronie Google.
 */
object YtSessionUi {
    const val TITLE = "Połącz konto YouTube"
    const val HINT = "Zaloguj się na stronie Google – po zalogowaniu okno zamknie się samo. Na telewizorze najwygodniej z myszką, klawiaturą albo pilotem z kursorem."
    const val CHECK_MS = 1_000L
    /** Przeglądarka mobilna bez znacznika „wv” (Google odrzuca logowanie w przeglądarkach osadzonych). */
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** (7.40) Zasłona na czas kończenia logowania (zamiast stron Google po haśle / kodzie). */
    const val FINISHING = "Zalogowano – łączenie z YouTube…"
    /** Po tylu sprawdzeniach z zalogowanym kontem Google, a bez sesji YouTube – przejście prosto do YouTube ([LOGIN_BOUNCES] prób). */
    const val BOUNCE_AFTER_TICKS = 2; const val LOGIN_BOUNCES = 2
    /** Tyle sprawdzeń czekania po ostatniej próbie – potem strona znowu widoczna (użytkownik kończy ręcznie). */
    const val REVEAL_AFTER_TICKS = 10

    /** Ciasteczka konta Google z przeglądarki aplikacji (zalogowany po haśle / kodzie – zanim powstanie sesja YouTube). */
    private fun googleCookies(): String? = runCatching { CookieManager.getInstance().getCookie("https://accounts.google.com") }.getOrNull()

    /** Otwarte okno (testy / jedno okno naraz). */
    var shown: Dialog? = null; private set

    private fun toast(a: Activity, s: String) = I18n.makeToast(a, s, Toast.LENGTH_LONG).show()

    /** Ciasteczka youtube.com z przeglądarki aplikacji (null – brak / WebView niedostępny). */
    private fun cookies(): String? = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull()

    @SuppressLint("SetJavaScriptEnabled")
    fun connect(a: Activity, onDone: (Boolean) -> Unit = {}) {
        shown?.let { runCatching { it.dismiss() } }
        val p = CardSheet.palette()
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(p.panel or 0xFF000000.toInt()) }
        val bar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(12), Ui.dp(10)) }
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(a).apply { text = TITLE; textSize = 18f; setTextColor(p.text); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        col.addView(TextView(a).apply { text = HINT; textSize = 12.5f; setTextColor(p.text2); maxLines = 3 })
        bar.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val close = CardSheet.pill(a, "Zamknij", p) { d.dismiss() }
        bar.addView(close, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(12) })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        val holder = FrameLayout(a)
        // (7.40) zasłona: po haśle / kodzie weryfikacyjnym strony Google o zabezpieczeniach konta nie są pokazywane
        val cover = TextView(a).apply {
            text = FINISHING; textSize = 18f; gravity = Gravity.CENTER; setTextColor(p.text); visibility = View.GONE
            setBackgroundColor(p.panel or 0xFF000000.toInt()); isClickable = true
        }
        root.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        d.setContentView(root)

        // WebView dopiero teraz (leniwie); brak komponentu WebView w systemie – komunikat
        val web = runCatching { WebView(a) }.getOrNull()
        if (web == null) { toast(a, "To urządzenie nie ma przeglądarki systemowej (WebView) – połączenie konta nie jest możliwe"); onDone(false); return }
        val main = Handler(Looper.getMainLooper())
        var done = false
        var destroyed = false
        fun destroyWeb() {
            if (destroyed) return
            destroyed = true
            runCatching { web.stopLoading(); web.webViewClient = pl.iptv.tv.browser.SafeWebViewClient(); (web.parent as? ViewGroup)?.removeView(web); web.removeAllViews(); web.destroy() }
        }
        fun check(): Boolean {
            if (done) return true
            val c = cookies() ?: return false
            if (!YtSession.isLoggedCookie(c) || !YtSession.save(c)) return false
            done = true
            // jedyna kopia sesji zostaje w szyfrowanym magazynie – przeglądarka aplikacji jest czyszczona
            runCatching { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); android.webkit.WebStorage.getInstance().deleteAllData() }
            toast(a, "✔ Konto YouTube połączone")
            d.dismiss()
            return true
        }
        // (7.40) konto Google już zalogowane (hasło + ewentualny kod z aplikacji uwierzytelniającej), a sesji YouTube jeszcze nie ma:
        // dalsze strony Google („zabezpiecz konto”, opcje odzyskiwania – na TV się zawieszają) są zasłaniane, a przeglądarka od razu
        // przechodzi na YouTube (ten sam adres logowania – z zalogowanym kontem to samo przekierowanie, które ustawia ciasteczka YouTube)
        var googleTicks = 0; var bounces = 0; var sinceBounce = 0; var revealed = false
        fun finishLogin() {
            if (done || destroyed || revealed || !YtSession.isLoggedCookie(googleCookies())) return
            cover.visibility = View.VISIBLE
            googleTicks++
            if (bounces > 0) sinceBounce++
            if (googleTicks >= BOUNCE_AFTER_TICKS && bounces < LOGIN_BOUNCES && (bounces == 0 || sinceBounce >= 5)) {
                bounces++; sinceBounce = 0
                runCatching { web.stopLoading(); web.loadUrl(YtSession.LOGIN_URL) }
            } else if (bounces >= LOGIN_BOUNCES && sinceBounce >= REVEAL_AFTER_TICKS) {
                revealed = true; cover.visibility = View.GONE; web.requestFocus()      // nie udało się samo – strona wraca, użytkownik kończy ręcznie
            }
        }
        val tick = object : Runnable { override fun run() { if (!done && d.isShowing) { if (!check()) finishLogin(); main.postDelayed(this, CHECK_MS) } } }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
            web.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; userAgentString = USER_AGENT; setSupportMultipleWindows(false) }
            web.isFocusable = true; web.isFocusableInTouchMode = true
            web.webViewClient = object : pl.iptv.tv.browser.SafeWebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { check() }
                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) { check() }
            }
            holder.addView(web, FrameLayout.LayoutParams(-1, -1))
            holder.addView(cover, FrameLayout.LayoutParams(-1, -1))
            web.loadUrl(YtSession.LOGIN_URL)
        }.onFailure { destroyWeb(); toast(a, "Nie udało się otworzyć strony logowania"); onDone(false); return }
        d.setOnDismissListener {
            main.removeCallbacks(tick)
            destroyWeb()
            if (shown === d) shown = null
            onDone(done)
        }
        d.setOnKeyListener { _, code, ev ->
            // WSTECZ: najpierw poprzednia strona logowania, potem zamknięcie okna
            if (code == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP && !destroyed && web.canGoBack()) { web.goBack(); true } else false
        }
        shown = d
        d.show()
        web.requestFocus()
        main.postDelayed(tick, CHECK_MS)
    }

    /** „Wyloguj i wyczyść sesję”: zapisane ciasteczka i dane przeglądarki aplikacji usunięte (po potwierdzeniu). */
    fun disconnect(a: Activity, onDone: () -> Unit = {}) {
        Dialogs.confirm(a, "Wylogować?", "Sesja konta YouTube zostanie usunięta z tego urządzenia („Dla Ciebie” i „Subskrypcje” znikną do ponownego połączenia).") {
            YtSession.clear()
            runCatching { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); android.webkit.WebStorage.getInstance().deleteAllData() }
            I18n.makeToast(a, "Sesja YouTube usunięta", Toast.LENGTH_SHORT).show()
            onDone()
        }
    }

    /** Opis stanu (Ustawienia). */
    fun state(): String = when {
        !YtSession.connected -> "✖ Niepołączone"
        YtSession.expired -> "⚠ Sesja wygasła – połącz ponownie"
        else -> "✔ Połączone" + YtSession.connectedAt.takeIf { it > 0 }?.let { " (" + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.ROOT).format(java.util.Date(it)) + ")" }.orEmpty()
    }
}
