package pl.iptv.tv.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.SpotifyAccount

/**
 * (Po 7.40) Połączenie konta Spotify (prywatne playlisty w „＋ Dodaj playlistę”): najpierw jednorazowo „Client ID” własnej
 * aplikacji Spotify ([setup] – instrukcja z adresem przekierowania), potem logowanie na stronie Spotify w oknie aplikacji
 * ([connect]); przekierowanie z kodem jest przechwytywane w oknie i wymieniane na tokeny ([SpotifyAccount.exchange]).
 */
object SpotifyAccountUi {
    const val TITLE = "Połącz konto Spotify"
    const val HINT = "Zaloguj się na konto, które ma dostęp do prywatnej playlisty. Aplikacja dostaje tylko odczyt playlist."
    const val SETUP_TITLE = "Spotify – Client ID"
    const val SETUP_TEXT = "Prywatne playlisty Spotify są dostępne tylko przez oficjalne logowanie. Potrzebny jest jednorazowo własny „Client ID” (bezpłatny):\n\n" +
        "1. Na komputerze albo telefonie otwórz developer.spotify.com/dashboard i zaloguj się kontem Spotify.\n" +
        "2. „Create app” – nazwa dowolna, w „Redirect URIs” wpisz dokładnie:\n   ${SpotifyAccount.REDIRECT}\n   i zaznacz „Web API”.\n" +
        "3. Skopiuj „Client ID” z ustawień aplikacji i wpisz go tutaj."
    const val ENTER_ID = "Wpisz Client ID"
    const val BAD_ID = "To nie jest Client ID Spotify (32 znaki: cyfry i litery a–f)"
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    var shown: Dialog? = null; private set

    private fun toast(a: Activity, s: String) = I18n.makeToast(a, s, Toast.LENGTH_LONG).show()

    fun state(): String = when {
        SpotifyAccount.connected -> "✔ połączono"
        SpotifyAccount.clientId.isNotBlank() -> "Client ID zapisany – niepołączono"
        else -> "niepołączono"
    }

    private fun clipboard(c: Context): String? =
        runCatching { (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(c)?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Instrukcja i pole „Client ID”; po zapisaniu – od razu logowanie. */
    fun setup(a: Activity, onDone: (Boolean) -> Unit = {}) {
        fun save(v: String) {
            val id = SpotifyAccount.cleanClientId(v)
            if (id.isBlank()) { toast(a, BAD_ID); onDone(false) } else { SpotifyAccount.clientId = id; login(a, onDone) }
        }
        Ui.dialog(a).setTitle(SETUP_TITLE).setMessage(SETUP_TEXT)
            .setPositiveButton(ENTER_ID) { _, _ ->
                Dialogs.input(a, SETUP_TITLE, SpotifyAccount.clientId, "32 znaki", neutral = "Wklej" to {
                    val t = clipboard(a); if (t == null) { toast(a, "Schowek jest pusty"); onDone(false) } else save(t)
                }, onCancel = { onDone(false) }) { v -> save(v) }
            }
            .setNegativeButton("Anuluj") { _, _ -> onDone(false) }
            .setOnCancelListener { onDone(false) }.show()
    }

    /** Połączenie konta: bez zapisanego „Client ID” najpierw [setup]. */
    fun connect(a: Activity, onDone: (Boolean) -> Unit = {}) {
        if (SpotifyAccount.clientId.isBlank()) setup(a, onDone) else login(a, onDone)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun login(a: Activity, onDone: (Boolean) -> Unit) {
        shown?.let { runCatching { it.dismiss() } }
        val p = CardSheet.palette()
        var replaced = false
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(p.panel or 0xFF000000.toInt()) }
        val bar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(12), Ui.dp(10)) }
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(a).apply { text = TITLE; textSize = 18f; setTextColor(p.text); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        col.addView(TextView(a).apply { text = HINT; textSize = 12.5f; setTextColor(p.text2); maxLines = 3 })
        bar.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(CardSheet.pill(a, "Zmień Client ID", p) { replaced = true; d.dismiss(); setup(a, onDone) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(12) })
        bar.addView(CardSheet.pill(a, "Zamknij", p) { d.dismiss() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        val holder = FrameLayout(a)
        root.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        d.setContentView(root)

        val web = runCatching { WebView(a) }.getOrNull()
        if (web == null) { toast(a, "To urządzenie nie ma przeglądarki systemowej (WebView) – połączenie konta nie jest możliwe"); onDone(false); return }
        val verifier = SpotifyAccount.newVerifier()
        val state = SpotifyAccount.newVerifier().take(16)
        var done = false; var handled = false; var destroyed = false
        fun destroyWeb() {
            if (destroyed) return
            destroyed = true
            runCatching { web.stopLoading(); web.webViewClient = pl.iptv.tv.browser.SafeWebViewClient(); (web.parent as? ViewGroup)?.removeView(web); web.removeAllViews(); web.destroy() }
        }
        /** Przekierowanie z kodem (albo błędem) – nigdy nie jest wczytywane; true = adres obsłużony. */
        fun redirect(url: String?): Boolean {
            if (url == null || !url.startsWith(SpotifyAccount.REDIRECT)) return false
            if (handled) return true
            handled = true
            val u = Uri.parse(url)
            val code = u.getQueryParameter("code")
            if (code.isNullOrBlank() || u.getQueryParameter("state") != state) {
                toast(a, "Spotify: logowanie przerwane" + (u.getQueryParameter("error")?.let { " ($it)" } ?: "")); d.dismiss(); return true
            }
            val scope = (a as? LifecycleOwner)?.lifecycleScope
            if (scope == null) { d.dismiss(); return true }
            scope.launch {
                runCatching { SpotifyAccount.exchange(code, verifier) }
                    .onSuccess { done = true; toast(a, "✔ Konto Spotify połączone") }
                    .onFailure { e -> if (e is kotlinx.coroutines.CancellationException) throw e; toast(a, "Spotify: ${e.message ?: "błąd logowania"}") }
                runCatching { d.dismiss() }
            }
            return true
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            web.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; userAgentString = USER_AGENT; setSupportMultipleWindows(false) }
            web.isFocusable = true; web.isFocusableInTouchMode = true
            web.webViewClient = object : pl.iptv.tv.browser.SafeWebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = redirect(request?.url?.toString())
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) { if (redirect(url)) runCatching { view?.stopLoading() } }
            }
            holder.addView(web, FrameLayout.LayoutParams(-1, -1))
            web.loadUrl(SpotifyAccount.authUrl(verifier, state))
        }.onFailure { destroyWeb(); toast(a, "Nie udało się otworzyć strony logowania"); onDone(false); return }
        d.setOnDismissListener {
            // dane logowania przeglądarki aplikacji nie zostają (tokeny są w szyfrowanym magazynie)
            runCatching { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); android.webkit.WebStorage.getInstance().deleteAllData() }
            destroyWeb()
            if (shown === d) shown = null
            if (!replaced) onDone(done)
        }
        d.setOnKeyListener { _, code, ev ->
            if (code == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP && !destroyed && web.canGoBack()) { web.goBack(); true } else false
        }
        shown = d
        d.show()
        web.requestFocus()
    }

    fun disconnect(a: Activity, onDone: () -> Unit = {}) {
        Dialogs.confirm(a, "Odłączyć Spotify?", "Połączenie konta Spotify zostanie usunięte z tego urządzenia (zapisane playlisty zostają).") {
            SpotifyAccount.clear()
            I18n.makeToast(a, "Konto Spotify odłączone", Toast.LENGTH_SHORT).show()
            onDone()
        }
    }
}
