package pl.iptv.tv.browser

import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient

/** Zdarzenia kart przeglądarki – implementuje [BrowserActivity]. */
interface TvWebCallbacks {
    /** Odnośnik spoza http(s) obsłużony przez system (true – nie ładować w karcie). */
    fun external(u: Uri): Boolean
    /** Nawigacja w obrębie karty – zmiana User-Agenta domeny (true – adres wczytany ponownie z nowym UA). */
    fun navigate(tab: TvWebViewHost.Tab, view: WebView, url: String): Boolean
    fun pageStarted(tab: TvWebViewHost.Tab, url: String)
    fun pageFinished(tab: TvWebViewHost.Tab, url: String)
    fun history(tab: TvWebViewHost.Tab, url: String)
    fun progress(tab: TvWebViewHost.Tab, p: Int)
    fun title(tab: TvWebViewHost.Tab, title: String)
    fun blocked(tab: TvWebViewHost.Tab)
    /** (etap 3) Na stronie wykryto strumień wideo ([TvWebViewHost.Tab.streams]). */
    fun streamFound(tab: TvWebViewHost.Tab) {}
    fun renderGone(tab: TvWebViewHost.Tab, crashed: Boolean)
    fun showCustom(view: View, cb: WebChromeClient.CustomViewCallback)
    fun hideCustom()
    /** `window.open` / `target=_blank`: true – obsłużone ([msg] wysłany albo okno zablokowane). */
    fun createWindow(tab: TvWebViewHost.Tab, userGesture: Boolean, msg: Message): Boolean
    fun closeWindow(tab: TvWebViewHost.Tab)
}

/**
 * (po 7.46, przeglądarka – etap 2) Klient strony jednej karty: bloker reklam w [shouldInterceptRequest] (wątek sieci WebView –
 * tylko odczyt zbioru domen i licznik), User-Agent domeny przy nawigacji, przeżycie awarii procesu renderującego
 * ([onRenderProcessGone] – karta usypiana zamiast zamknięcia całej aplikacji; na 2 GB system zabija renderery kart w tle).
 */
class TvWebViewClient(private val tab: TvWebViewHost.Tab, private val cb: TvWebCallbacks) : WebViewClient() {
    companion object { @Volatile var redirectsBlocked = 0 }

    override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
        if (req.isForMainFrame) return null
        val u = req.url; val s = u.scheme ?: return null
        if (s != "http" && s != "https") return null
        val h = req.requestHeaders
        if (tab.streams.inspect(u, h["Accept"] ?: h["accept"], tab.ua, h["Referer"] ?: h["referer"], tab.url, tab.title)) view.post { cb.streamFound(tab) }
        if (!tab.adblock) return null
        if (!AdBlocker.isAd(u.host)) return null
        tab.blocked.incrementAndGet(); AdBlocker.blockedTotal.incrementAndGet()
        view.post { cb.blocked(tab) }
        return AdBlocker.empty()
    }

    override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
        if (cb.external(req.url)) return true
        if (!req.isForMainFrame) return false
        // przejęcie kliknięcia (np. „Play”) przez reklamę: przekierowanie całej strony na domenę reklamową – zablokowane,
        // strona zostaje, a kolejne kliknięcie trafia już w odtwarzacz
        if (tab.adblock && AdBlocker.isAd(req.url.host) && view.url?.startsWith("http") == true) {
            tab.blocked.incrementAndGet(); AdBlocker.blockedTotal.incrementAndGet(); redirectsBlocked++
            view.post { cb.blocked(tab) }
            return true
        }
        return cb.navigate(tab, view, req.url.toString())
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { cb.pageStarted(tab, url) }
    override fun onPageFinished(view: WebView, url: String) { cb.pageFinished(tab, url) }
    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { cb.history(tab, url) }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        WebSafety.gone++
        // WebView spoza karty (uśpionej / zamkniętej w międzyczasie) – tylko sprzątnięcie
        if (tab.web !== view) { WebSafety.dispose(view); return true }
        runCatching { cb.renderGone(tab, runCatching { detail.didCrash() }.getOrDefault(true)) }.onFailure { WebSafety.dispose(view) }
        return true
    }
}

/** (po 7.46, etap 2) Postęp, tytuł, pełny ekran wideo i Anti-Popup ([onCreateWindow]). */
class TvWebChromeClient(private val tab: TvWebViewHost.Tab, private val cb: TvWebCallbacks) : WebChromeClient() {
    override fun onProgressChanged(view: WebView, p: Int) = cb.progress(tab, p)
    /** Komunikaty konsoli stron w dzienniku (tylko ostrzeżenia / błędy i znaczniki skryptów aplikacji) – diagnoza zawieszeń. */
    override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
        val lvl = m.messageLevel()
        if (lvl == android.webkit.ConsoleMessage.MessageLevel.ERROR || m.message().startsWith("[diptv]"))
            android.util.Log.d("BrowserConsole", m.message().take(300) + " @" + m.sourceId().takeLast(60) + ":" + m.lineNumber())
        return true
    }
    override fun onReceivedTitle(view: WebView, title: String?) = cb.title(tab, title.orEmpty())
    override fun onShowCustomView(view: View, callback: CustomViewCallback) = cb.showCustom(view, callback)
    override fun onHideCustomView() = cb.hideCustom()
    override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean =
        cb.createWindow(tab, isUserGesture, resultMsg)
    override fun onCloseWindow(window: WebView) = cb.closeWindow(tab)
}
