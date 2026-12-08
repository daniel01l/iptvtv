package pl.iptv.tv.browser

import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * (po 7.46) Odporność WebView na awarie i zawieszenia.
 *
 * Wszystkie WebView aplikacji dzielą jeden proces renderujący: gdy on padnie (brak pamięci, błąd strony), system woła
 * `onRenderProcessGone` w KAŻDYM WebView – a domyślna implementacja (false) zamyka całą aplikację. Dawniej obsługiwały to
 * tylko karty przeglądarki; ekran logowania OTT, okna-pułapki wyskakujących okien i logowanie YouTube / Spotify nie –
 * stąd „przeglądarka potrafi się wyłączyć”. [SafeWebViewClient] – podstawa każdego klienta w aplikacji.
 *
 * [watchRenderer] – zawieszona strona (pętla JS, ciężka reklama): po [HANG_STRIKES] sygnałach „nie odpowiada”
 * (Android 10+, WebView z obsługą) proces renderujący jest kończony, a ekran wczytuje stronę od nowa zamiast stać.
 */
open class SafeWebViewClient : WebViewClient() {
    /** Po awarii renderera (WebView już odpięty i zniszczony). */
    open fun onRendererGone(view: WebView, crashed: Boolean) {}

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        val crashed = runCatching { detail.didCrash() }.getOrDefault(true)
        WebSafety.gone++
        Log.w(WebSafety.TAG, "renderer zakończony (${if (crashed) "awaria" else "brak pamięci"}) – WebView zniszczony bez zamykania aplikacji")
        WebSafety.dispose(view)
        runCatching { onRendererGone(view, crashed) }
        return true
    }
}

object WebSafety {
    const val TAG = "WebSafety"
    /** Liczba kolejnych sygnałów „nie odpowiada” (co ~5 s) przed zakończeniem renderera. */
    const val HANG_STRIKES = 3
    @Volatile var gone = 0
    @Volatile var terminated = 0

    /** Odpięcie i zniszczenie bez wyjątków (także WebView po awarii renderera). */
    fun dispose(w: WebView) {
        runCatching { w.stopLoading() }
        runCatching { (w.parent as? ViewGroup)?.removeView(w) }
        runCatching { w.removeAllViews() }
        runCatching { w.destroy() }
    }

    /** Czy na WebView można jeszcze wołać metody (nie zniszczony, w oknie). */
    fun usable(w: WebView?): Boolean = w != null && w.isAttachedToWindow

    /** Strażnik zawieszonej strony; [onHang] – przed zakończeniem renderera (np. komunikat). */
    fun watchRenderer(w: WebView, onHang: (WebView) -> Unit = {}) {
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) return
            androidx.webkit.WebViewCompat.setWebViewRenderProcessClient(w, object : androidx.webkit.WebViewRenderProcessClient() {
                var strikes = 0
                override fun onRenderProcessUnresponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) {
                    strikes++
                    Log.w(TAG, "strona nie odpowiada ($strikes/$HANG_STRIKES)")
                    if (strikes < HANG_STRIKES) return
                    strikes = 0
                    runCatching { onHang(view) }
                    val canKill = androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)
                    if (canKill && renderer?.terminate() == true) terminated++      // → onRenderProcessGone → nowa strona
                }
                override fun onRenderProcessResponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) { strikes = 0 }
            })
        }
    }
}
