package pl.iptv.tv.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.ui.BaseActivity
import pl.iptv.tv.ui.BasicText
import pl.iptv.tv.ui.Dialogs
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ui.ModernV2
import pl.iptv.tv.ui.TvResolution1080pProvider
import pl.iptv.tv.ui.Ui
import pl.iptv.tv.ui.theme.ObsidianGlass
import pl.iptv.tv.ui.theme.obsidianGlassBackdrop
import pl.iptv.tv.ui.theme.tvFocusScale

/**
 * (po 7.46) Przeglądarka internetowa na pilota – etap 1.
 * - Ekran startowy [SpeedDial] w Compose: pasek adresu z mikrofonem (`RecognizerIntent`) i kafelki ulubionych stron
 *   ([BrowserStore], ikony [FaviconLoader]). Na tym ekranie NIE ma WebView (0 MB narzutu) – tworzy go dopiero [ensureWeb]
 *   przy pierwszym otwarciu strony (kafelek / zatwierdzony adres / [EXTRA_URL]).
 * - Strona: WebView pod [VirtualCursorOverlay] (tryb kursora – domyślny) albo z fokusem D-pad (tryb [Prefs.browserCursor] = false),
 *   CH+/CH− i PageUp/PageDown – skok o 80 % ekranu, MENU – pasek narzędzi, niebieski klawisz – przełącznik trybu,
 *   pasek adresu chowany przy przewijaniu w dół (immersyjnie), wraca przy przewinięciu w górę / na górze strony.
 * - Pełny ekran wideo HTML5 (`onShowCustomView`) – kursor klika w warstwę wideo.
 */
@OptIn(ExperimentalFoundationApi::class)
class BrowserActivity : BaseActivity(), VirtualCursorOverlay.Host, TvWebViewHost.Factory, TvWebCallbacks {
    override val pausesLiveTv = true

    companion object {
        const val EXTRA_URL = "url"
        /** Przewinięcie o tyle px w dół chowa pasek adresu (immersyjnie). */
        const val HIDE_SCROLL_PX = 12
        /** Komunikat o zablokowanym oknie – czas widoczności. */
        const val POPUP_SHOW_MS = 8000L
        /** Okno-pułapka zablokowanego okna: najdłużej tyle czeka na adres. */
        const val POPUP_CAPTURE_MS = 4000L
        /** Druga awaria renderera aktywnej karty w tym czasie – powrót do ulubionych zamiast pętli wczytywania. */
        const val CRASH_WINDOW_MS = 15_000L
        fun intent(c: Context, url: String? = null) = Intent(c, BrowserActivity::class.java).apply { url?.let { putExtra(EXTRA_URL, it) } }
        /** (etap 3) Strona przypięta do pulpitu: od razu pełny ekran (bez paska adresu), User-Agent zapisany przy przypinaniu. */
        const val EXTRA_KIOSK = "kiosk"; const val EXTRA_UA = "ua"
        /** [focusedSite] – kursor w polu adresu. */
        const val ADDRESS_FOCUS = "address"
        fun kioskIntent(c: Context, url: String, ua: Int) = intent(c, url).putExtra(EXTRA_KIOSK, true).putExtra(EXTRA_UA, ua)
        /** Klawisze pilota przewijające wideo: strzałki – 10 s, przewijanie szybkie – 30 s. */
        const val SEEK_ARROW_S = 10; const val SEEK_FAST_S = 30

        /** Ile razy powstał WebView w tym procesie (testy – leniwa inicjalizacja). */
        @Volatile var webCreated = 0; private set
        /** Testy: adres poznany przez pułapkę bieżącego okna. */
        internal var popupFinish: ((String?) -> Unit)? = null
        /** Okna reklamowe (listy popup / domeny reklam) zablokowane po cichu. */
        @Volatile var popupAdsBlocked = 0
    }

    enum class Scr { DIAL, WEB, TABS }

    // ---- stan interfejsu ----
    var screen by mutableStateOf(Scr.DIAL); private set
    val webMode get() = screen == Scr.WEB
    var barVisible by mutableStateOf(true); private set
    var barActive by mutableStateOf(false); private set
    var cursorMode by mutableStateOf(Prefs.browserCursor); private set
    private var address by mutableStateOf(TextFieldValue(""))
    /** Tekst paska adresu (testy). */
    val addressText get() = address.text
    private var pageTitle by mutableStateOf("")
    private var progress by mutableFloatStateOf(0f)
    private var canBack by mutableStateOf(false)
    private var canForward by mutableStateOf(false)
    private var pageUrl by mutableStateOf("")
    private var tabsTick by mutableStateOf(0)
    /** Zablokowane okno (adres; "" – adres nieznany); null – brak komunikatu. */
    var popupUrl by mutableStateOf<String?>(null); private set
    /** Zablokowane okna tej sesji (menu „Zablokowane okna”). */
    val blockedPopups = ArrayList<String>()
    /** (etap 3) Strona przypięta – pełny ekran bez paska adresu; WSTECZ bez historii zamyka kartę. */
    var kiosk by mutableStateOf(false); private set
    private var kioskTab = -1
    /** (etap 3) Zmiana wykrytych strumieni (odświeżenie przycisku „Odtwórz w odtwarzaczu TV”). */
    private var streamTick by mutableStateOf(0)
    /** Ostatnie polecenie JS dla elementu wideo (testy). */
    var lastVideoJs = ""; private set
    /** Wywołania onTrimMemory obsłużone (testy). */
    var trims = 0; private set

    // ---- widoki ----
    private lateinit var root: FrameLayout
    private lateinit var webBox: FrameLayout
    private lateinit var fullBox: FrameLayout
    private lateinit var ui: ComposeView
    private var overlay: VirtualCursorOverlay? = null
    /** Karty; WebView powstaje leniwie – dopiero przy pierwszej stronie. */
    lateinit var tabs: TvWebViewHost; private set
    /** WebView aktywnej karty (null – brak kart albo karta uśpiona). */
    val web: WebView? get() = if (::tabs.isInitialized) tabs.active?.web else null
    private var custom: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var newTabPending = false
    private var popupTrap: WebView? = null
    private var lastCrash = 0L
    private var barBottom = 0f
    private var snackRect: android.graphics.RectF? = null
    private val hidePopup = Runnable { popupUrl = null }
    private var popupTimeout: Runnable? = null

    /** Prośba o fokus startowy ekranu (ulubione / karty / pasek) – spełniana, gdy element jest już zbudowany. */
    private var focusAsk by mutableStateOf(0)
    /** Kafelek ulubionych z fokusem (testy, diagnostyka). */
    var focusedSite: String? = null; private set
    private val dialFocus = FocusRequester()
    private val barFocus = FocusRequester()
    private val tabsFocus = FocusRequester()

    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { go(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        webBox = FrameLayout(this).apply { visibility = View.GONE }
        fullBox = FrameLayout(this).apply { visibility = View.GONE; setBackgroundColor(android.graphics.Color.BLACK) }
        ui = ComposeView(this).apply { setContent { TvResolution1080pProvider { Screen() } } }
        root.addView(webBox, FrameLayout.LayoutParams(-1, -1))
        root.addView(fullBox, FrameLayout.LayoutParams(-1, -1))
        root.addView(ui, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        tabs = TvWebViewHost(this, webBox, this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() })
        openFrom(intent, fresh = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent, fresh = false)
    }

    /** Adres z intencji (kafelek pulpitu – tryb pełnoekranowy z User-Agentem kafelka). */
    private fun openFrom(i: Intent, fresh: Boolean) {
        val url = i.getStringExtra(EXTRA_URL) ?: return
        val isKiosk = i.getBooleanExtra(EXTRA_KIOSK, false)
        if (isKiosk) BrowserStore.resolve(url)?.let { u -> i.getIntExtra(EXTRA_UA, -1).takeIf { it >= 0 }?.let { BrowserUa.setMode(u, it) } }
        newTabPending = !fresh && tabs.active != null
        go(url)
        if (isKiosk) { kiosk = true; kioskTab = tabs.active?.id ?: -1; barVisible = false; applyMode() }
    }

    override fun onResume() { super.onResume(); BrowserRemote.attach(this); if (webMode) web?.onResume() }
    override fun onPause() { overlay?.release(); web?.onPause(); runCatching { CookieManager.getInstance().flush() }; super.onPause() }
    override fun onDestroy() {
        BrowserRemote.detach(this)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        popupTimeout?.let { root.removeCallbacks(it) }; popupTimeout = null
        root.removeCallbacks(hidePopup)
        popupTrap?.let { runCatching { it.destroy() } }; popupTrap = null
        if (::tabs.isInitialized) tabs.destroyAll()
        super.onDestroy()
    }

    /** Mało pamięci: tylko aktywna karta zostaje w RAM, pamięć podręczna RAM WebView i ikon wyczyszczona. */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && ::tabs.isInitialized) {
            tabs.trim(); FaviconLoader.trim(); trims++
        }
    }

    // ---- nawigacja ----

    /** Wpis z paska adresu / głosu / kafelka → strona w aktywnej karcie (albo w nowej – „Nowa karta”). Tu powstaje WebView. */
    fun go(input: String) {
        val url = BrowserStore.resolve(input) ?: return
        val cur = tabs.active
        if (newTabPending || cur == null) {
            newTabPending = false
            tabs.open(url) ?: return
        } else {
            val w = cur.web
            if (w == null) { cur.url = url; tabs.activate(cur) } else load(cur, w, url)
        }
        address = TextFieldValue(url)
        showWeb()
    }

    // ---- TvWebViewHost.Factory ----

    @SuppressLint("SetJavaScriptEnabled")
    override fun create(tab: TvWebViewHost.Tab): WebView? {
        val w = try { WebView(this) } catch (t: Throwable) {
            I18n.makeToast(this, "Przeglądarka niedostępna – brak składnika Android System WebView", Toast.LENGTH_LONG).show(); return null
        }
        webCreated++
        if (!AdBlocker.loaded) { val app = applicationContext; Thread({ AdBlocker.load(app); FilterLists.ensure(app) }, "AdBlockLoad").start() }
        w.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true; loadWithOverviewMode = true
            builtInZoomControls = true; displayZoomControls = false; setSupportZoom(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(true)                    // okna stron przez onCreateWindow (Anti-Popup / nowa karta)
            javaScriptCanOpenWindowsAutomatically = true       // bez tego WebView po cichu odrzuca okna – nie byłoby komunikatu
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.isFocusable = true; w.isFocusableInTouchMode = true
        w.webViewClient = TvWebViewClient(tab, this)
        if (FilterLists.enabled) w.addJavascriptInterface(FilterLists.Bridge(), FilterLists.BRIDGE)   // tylko odczyt reguł CSS
        ConsentBlocker.install(w)                // wersja komputerowa + okna zgód na starcie każdego dokumentu i ramki
        WebSafety.watchRenderer(w) { if (tab === tabs.active) I18n.makeToast(this, "Strona nie odpowiada – wczytuję ponownie", Toast.LENGTH_SHORT).show() }
        w.webChromeClient = TvWebChromeClient(tab, this)
        w.setOnScrollChangeListener { _, _, y, _, oy ->
            if (tab !== tabs.active) return@setOnScrollChangeListener
            if (y - oy > HIDE_SCROLL_PX && y > 0) { if (!barActive) barVisible = false }
            else if (oy - y > HIDE_SCROLL_PX || y == 0) barVisible = true
        }
        ensureOverlay()
        return w
    }

    override fun load(tab: TvWebViewHost.Tab, web: WebView, url: String) {
        applyUa(web, url); tab.ua = web.settings.userAgentString
        tab.url = url; tab.adblock = adblockFor(url)
        web.loadUrl(url)
    }

    override fun changed() {
        tabsTick++
        val t = tabs.active
        pageUrl = t?.web?.url ?: t?.url.orEmpty(); pageTitle = t?.title.orEmpty()
        refreshNav()
    }

    private fun ensureOverlay() {
        if (overlay != null) return
        val ov = VirtualCursorOverlay(this, this)
        ov.visibility = View.GONE
        root.addView(ov, FrameLayout.LayoutParams(-1, -1))
        ui.bringToFront()
        overlay = ov
    }

    /** User-Agent domeny; true – zmieniony. */
    private fun applyUa(w: WebView, url: String): Boolean {
        if (!url.startsWith("http")) return false
        val mode = BrowserUa.modeFor(url)
        val ua = BrowserUa.string(this, mode)
        if (w.settings.userAgentString == ua) return false
        w.settings.userAgentString = ua
        BrowserUa.applyMetadata(w, desktop = mode == BrowserUa.DESKTOP, ua = ua)     // Client Hints zgodne z trybem
        return true
    }

    private fun adblockFor(url: String) = AdBlocker.enabled && !AdBlocker.isAllowedSite(BrowserStore.hostOf(url))

    // ---- TvWebCallbacks ----

    /** Odnośniki spoza http(s): intent:, market:, tel: … – aplikacja systemu albo adres zapasowy. */
    override fun external(u: Uri): Boolean {
        val s = u.scheme?.lowercase() ?: return false
        if (s in setOf("http", "https", "about", "data", "file", "javascript", "blob")) return false
        runCatching {
            val i = if (s == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
            i.addCategory(Intent.CATEGORY_BROWSABLE); i.component = null; i.selector = null
            try { startActivity(i) } catch (e: Exception) {
                i.getStringExtra("browser_fallback_url")?.let { web?.loadUrl(it) }
                    ?: I18n.makeToast(this, "Brak aplikacji do otwarcia tego odnośnika", Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    override fun navigate(tab: TvWebViewHost.Tab, view: WebView, url: String): Boolean {
        tab.adblock = adblockFor(url)
        if (!applyUa(view, url)) return false
        tab.ua = view.settings.userAgentString
        view.loadUrl(url); return true          // inna domena z innym User-Agentem – wczytanie od nowa z właściwym
    }

    override fun pageStarted(tab: TvWebViewHost.Tab, url: String) {
        tab.url = url; tab.adblock = adblockFor(url); tab.streams.reset()
        tab.web?.let { tab.ua = it.settings.userAgentString; injectPageScripts(it, url) }
        if (tab !== tabs.active) return
        streamTick++
        pageUrl = url; if (!barActive) address = TextFieldValue(url); barVisible = true; refreshNav()
    }
    override fun pageFinished(tab: TvWebViewHost.Tab, url: String) {
        tab.web?.let { injectPageScripts(it, url) }
        BrowserStore.remember(url); tabsTick++
        if (tab === tabs.active) refreshNav()
    }
    /** Wersja komputerowa w JS (tryb Desktop) i zamykanie okien zgód – na starcie i po wczytaniu strony (idempotentne). */
    private fun injectPageScripts(w: WebView, url: String) {
        if (!url.startsWith("http") || !WebSafety.usable(w)) return
        runCatching {
            if (BrowserUa.modeFor(url) == BrowserUa.DESKTOP) w.evaluateJavascript(BrowserUa.DESKTOP_JS, null)
            w.evaluateJavascript(FilterLists.JS, null); w.evaluateJavascript(PageMedia.script(), null)
            ConsentBlocker.script().takeIf { it.isNotEmpty() }?.let { w.evaluateJavascript(it, null) }
        }
    }

    override fun history(tab: TvWebViewHost.Tab, url: String) { tab.url = url; if (tab === tabs.active) { pageUrl = url; refreshNav() } }
    override fun progress(tab: TvWebViewHost.Tab, p: Int) { if (tab === tabs.active) progress = p / 100f }
    override fun title(tab: TvWebViewHost.Tab, title: String) { tab.title = title; if (tab === tabs.active) pageTitle = title }
    override fun blocked(tab: TvWebViewHost.Tab) {}
    override fun streamFound(tab: TvWebViewHost.Tab) { if (tab === tabs.active) streamTick++ }

    override fun renderGone(tab: TvWebViewHost.Tab, crashed: Boolean) {
        val wasActive = tab === tabs.active
        tabs.renderGone(tab)
        if (!wasActive) return                      // karta w tle – obudzi się przy wyborze
        val now = SystemClock.uptimeMillis()
        if (now - lastCrash < CRASH_WINDOW_MS) {
            I18n.makeToast(this, "Strona przestała działać – za mało pamięci", Toast.LENGTH_LONG).show(); showDial()
        } else {
            I18n.makeToast(this, "Strona wczytana ponownie (brak pamięci)", Toast.LENGTH_SHORT).show(); tabs.activate(tab)
        }
        lastCrash = now
    }

    override fun showCustom(view: View, cb: WebChromeClient.CustomViewCallback) {
        hideCustom(); custom = view; customCallback = cb
        fullBox.addView(view, FrameLayout.LayoutParams(-1, -1)); fullBox.visibility = View.VISIBLE
        barVisible = false; overlay?.bringToFront(); ui.bringToFront()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)     // film na pełnym ekranie – bez wygaszacza
    }
    override fun hideCustom() {
        custom?.let { fullBox.removeView(it) }
        custom = null; fullBox.visibility = View.GONE
        runCatching { customCallback?.onCustomViewHidden() }; customCallback = null
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        barVisible = !kiosk
    }

    /**
     * Anti-Popup: okno otwarte jawną akcją (kliknięcie OK – prawdziwe zdarzenie dotyku) → nowa karta (limit pamięci kart);
     * okno bez akcji użytkownika → zablokowane: adres przechwytuje niewidoczna pułapka (WebView bez widoku, niszczony
     * od razu po poznaniu adresu), na dole ekranu komunikat z „Otwórz”.
     */
    override fun createWindow(tab: TvWebViewHost.Tab, userGesture: Boolean, msg: Message): Boolean {
        val transport = msg.obj as? WebView.WebViewTransport ?: return false
        val pageHost = BrowserStore.hostOf(tab.url)
        if (userGesture && !Prefs.browserPopupStrict && !FilterLists.enabled) {
            val t = tabs.open(null) ?: return false
            transport.webView = t.web; msg.sendToTarget()
            showWeb(); return true
        }
        popupTrap?.let { runCatching { it.destroy() } }
        val trap = try { WebView(this) } catch (t: Throwable) { onPopupBlocked(null); return false }
        popupTrap = trap
        var done = false
        fun finish(url: String?) {
            if (done) return; done = true
            // (po 7.46) okno po kliknięciu: reklama z list (popup) – zawsze zablokowane po cichu; ta sama witryna – nowa karta;
            // inna domena – zablokowane z „Otwórz” (tryb ścisły) albo nowa karta
            val host = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
            if (url != null && host != null && (FilterLists.isPopupAd(host) || AdBlocker.isAd(host))) {
                popupAdsBlocked++; tab.blocked.incrementAndGet(); AdBlocker.blockedTotal.incrementAndGet()
                trap.post { if (popupTrap === trap) popupTrap = null; runCatching { trap.stopLoading(); trap.destroy() } }
                return
            }
            if (userGesture && url != null && url.startsWith("http") &&
                (!Prefs.browserPopupStrict || BrowserStore.sameRoot("https://$pageHost", url))) {
                trap.post { if (popupTrap === trap) popupTrap = null; runCatching { trap.stopLoading(); trap.destroy() } }
                newTabPending = true; go(url); return
            }
            onPopupBlocked(url)
            trap.post { if (popupTrap === trap) popupTrap = null; runCatching { trap.stopLoading(); trap.destroy() } }
        }
        popupFinish = ::finish
        trap.settings.javaScriptEnabled = false
        trap.webViewClient = object : SafeWebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean { finish(req.url.toString()); return true }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { if (url.startsWith("http")) { view.stopLoading(); finish(url) } }
        }
        transport.webView = trap; msg.sendToTarget()
        popupTimeout?.let { root.removeCallbacks(it) }
        popupTimeout = Runnable { finish(null) }.also { root.postDelayed(it, POPUP_CAPTURE_MS) }
        return true
    }

    override fun closeWindow(tab: TvWebViewHost.Tab) {
        tabs.close(tab)
        if (tabs.active == null) showDial() else if (webMode) applyMode()
    }

    private fun onPopupBlocked(url: String?) {
        if (isDestroyed) return
        url?.takeIf { it.startsWith("http") }?.let { if (it !in blockedPopups) blockedPopups += it }
        popupUrl = url?.takeIf { it.startsWith("http") } ?: ""
        root.removeCallbacks(hidePopup); root.postDelayed(hidePopup, POPUP_SHOW_MS)
    }

    fun openBlockedPopup(url: String) {
        root.removeCallbacks(hidePopup); popupUrl = null
        newTabPending = true; go(url)
    }

    // ---- ekrany ----

    private fun refreshNav() { canBack = web?.canGoBack() == true; canForward = web?.canGoForward() == true }

    private fun showWeb() {
        if (tabs.active == null) { showDial(); return }
        screen = Scr.WEB; barActive = false; barVisible = true
        webBox.visibility = View.VISIBLE
        applyMode()
    }

    fun showDial() {
        overlay?.release()
        web?.onPause()
        screen = Scr.DIAL; barActive = false; barVisible = true
        webBox.visibility = View.GONE; overlay?.visibility = View.GONE
        ui.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        focusAsk++
    }

    /** Przełącznik kart (miniatury; aktywna – świeża miniatura). */
    fun showTabs() {
        overlay?.release()
        tabs.active?.let { tabs.captureThumb(it) }
        web?.onPause()
        screen = Scr.TABS; barActive = false; tabsTick++
        webBox.visibility = View.GONE; overlay?.visibility = View.GONE
        ui.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        focusAsk++
    }

    fun newTab() { newTabPending = true; address = TextFieldValue(""); showDial() }

    fun switchTo(t: TvWebViewHost.Tab) { tabs.activate(t); address = TextFieldValue(t.url); showWeb() }

    /** Fokus i warstwy zależne od trybu (kursor / D-pad) i aktywności paska. */
    private fun applyMode() {
        if (!webMode) return
        web?.onResume()
        overlay?.visibility = if (cursorMode && !barActive) View.VISIBLE else View.GONE
        if (barActive) {
            ui.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            focusAsk++
        } else {
            ui.clearFocus()
            ui.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            (custom ?: web)?.requestFocus()
        }
    }

    fun activateBar() { if (!webMode || kiosk) return; overlay?.release(); barVisible = true; barActive = true; address = TextFieldValue(pageUrl.ifBlank { address.text }); applyMode() }
    fun leaveBar() { barActive = false; applyMode() }

    fun toggleMode() {
        cursorMode = !cursorMode; Prefs.browserCursor = cursorMode
        overlay?.release(); applyMode()
        I18n.makeToast(this, if (cursorMode) "Tryb: kursor" else "Tryb: fokus D-pad", Toast.LENGTH_SHORT).show()
    }

    private fun back() {
        when {
            custom != null -> hideCustom()
            screen == Scr.TABS -> if (tabs.active != null) showWeb() else showDial()
            webMode && barActive -> leaveBar()
            webMode && web?.canGoBack() == true -> web?.goBack()
            webMode && kiosk -> leaveKiosk(close = true)
            webMode -> showDial()
            newTabPending && tabs.active != null -> { newTabPending = false; showWeb() }
            else -> finish()
        }
    }

    fun startVoice() {
        val speech = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (Prefs.language == "en") "en-US" else "pl-PL")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, I18n.ts("Powiedz adres strony albo czego szukasz"))
        runCatching { voice.launch(speech) }.onFailure { I18n.makeToast(this, "Wyszukiwanie głosowe jest niedostępne na tym urządzeniu", Toast.LENGTH_SHORT).show() }
    }

    // ---- menu strony (pasek → „Opcje”) ----

    fun pageMenu() {
        val url = pageUrl; val host = BrowserStore.hostOf(url)
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (host.isNotEmpty()) {
            val mode = BrowserUa.modeFor(url)
            BrowserUa.LABELS.forEachIndexed { i, l -> items += ((if (i == mode) "✓ " else "    ") + "User-Agent: " + l) to { setUa(url, i) } }
        }
        val blockedHere = tabs.active?.blocked?.get() ?: 0
        items += (if (AdBlocker.enabled) "Bloker reklam: włączony (zablokowano $blockedHere)" else "Bloker reklam: wyłączony") to { toggleAdblock() }
        if (AdBlocker.enabled && host.isNotEmpty()) {
            if (AdBlocker.isAllowedSite(host)) items += "Włącz bloker na $host" to { setSiteAdblock(host, true) }
            else items += "Wyłącz bloker na $host" to { setSiteAdblock(host, false) }
        }
        items += (if (ConsentBlocker.enabled) "Okna zgód (cookies): zamykane automatycznie" else "Okna zgód (cookies): pokazywane") to {
            ConsentBlocker.enabled = !ConsentBlocker.enabled
            tabs.tabs.forEach { t -> t.web?.let { ConsentBlocker.refresh(it) } }
            web?.reload()
        }
        items += filtersLabel() to { filtersMenu() }
        items += (if (Prefs.browserPopupStrict) "Okna po kliknięciu: inne witryny blokowane" else "Okna po kliknięciu: otwierane w nowej karcie") to {
            Prefs.browserPopupStrict = !Prefs.browserPopupStrict
        }
        items += (if (Prefs.browserAutoFull) "Pełny ekran wideo po uruchomieniu: włączony" else "Pełny ekran wideo po uruchomieniu: wyłączony") to {
            Prefs.browserAutoFull = !Prefs.browserAutoFull
            tabs.tabs.forEach { t -> t.web?.let { PageMedia.refresh(it) } }; web?.reload()
        }
        if (blockedPopups.isNotEmpty()) items += "Zablokowane okna (${blockedPopups.size})" to { popupsMenu() }
        if (tabs.active?.streams?.last != null) items.add(0, "Odtwórz w odtwarzaczu TV" to { playInTv() })
        if (pageUrl.startsWith("http")) items += "Przypnij do ekranu głównego launchera" to { pinToStart() }
        if (kiosk) items += "Pokaż pasek adresu" to { leaveKiosk(close = false) }
        items += "Telefon jako klawiatura (kod QR)" to { showPhoneQr() }
        items += "Nowa karta" to { newTab() }
        items += "Karty (${tabs.tabs.size})" to { showTabs() }
        Dialogs.menu(this, pageTitle.ifBlank { host.ifBlank { "Przeglądarka" } }, items)
    }

    private fun filtersLabel(): String {
        if (!FilterLists.enabled) return "Listy filtrów reklam (EasyList): wyłączone"
        val at = FilterLists.updatedAt(this)
        val date = if (at == 0L) "jeszcze nie pobrane" else java.text.SimpleDateFormat("dd.MM", java.util.Locale.ROOT).format(java.util.Date(at))
        return "Listy filtrów reklam (EasyList): ${FilterLists.ruleCount} reguł · $date"
    }

    /** Listy filtrów: włącz / wyłącz, pobierz teraz. */
    private fun filtersMenu() {
        val app = applicationContext
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += (if (FilterLists.enabled) "Wyłącz listy filtrów" else "Włącz listy filtrów") to {
            Prefs.browserFilters = !Prefs.browserFilters
            if (FilterLists.enabled) Thread({ FilterLists.ensure(app) }, "AdFilters").start()
            I18n.makeToast(this, "Zmiana obowiązuje dla nowych kart", Toast.LENGTH_SHORT).show()
        }
        if (FilterLists.enabled) items += "Zaktualizuj listy teraz" to {
            I18n.makeToast(this, "Pobieranie list filtrów…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { FilterLists.update(app) }
                I18n.makeToast(this@BrowserActivity, if (ok) I18n.ts("Listy filtrów: ") + FilterLists.ruleCount + I18n.ts(" reguł")
                    else I18n.ts("Nie udało się pobrać list: ") + FilterLists.lastError, Toast.LENGTH_LONG).show()
                web?.reload()
            }
        }
        Dialogs.menu(this, "Listy filtrów reklam", items)
    }

    private fun popupsMenu() = Dialogs.menu(this, "Zablokowane okna", blockedPopups.reversed().map { u -> u to { openBlockedPopup(u) } })

    fun setUa(url: String, mode: Int) {
        BrowserUa.setMode(url, mode)
        web?.let { if (applyUa(it, url)) it.reload() }
    }

    private fun toggleAdblock() {
        Prefs.browserAdblock = !Prefs.browserAdblock
        tabs.tabs.forEach { it.adblock = adblockFor(it.url) }
        web?.reload()
    }

    private fun setSiteAdblock(host: String, on: Boolean) {
        AdBlocker.setAllowedSite(host, !on)
        tabs.tabs.forEach { it.adblock = adblockFor(it.url) }
        web?.reload()
    }

    fun tabMenu(t: TvWebViewHost.Tab) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "Przełącz na kartę" to { switchTo(t) }
        items += "Zamknij kartę" to { closeTab(t) }
        if (tabs.tabs.size > 1) items += "Zamknij pozostałe karty" to { tabs.tabs.filter { it !== t }.toList().forEach { tabs.close(it) }; tabsTick++ }
        Dialogs.menu(this, t.title.ifBlank { BrowserStore.hostOf(t.url).ifBlank { "Karta" } }, items)
    }

    fun closeTab(t: TvWebViewHost.Tab) {
        tabs.close(t)
        if (tabs.tabs.isEmpty() && screen != Scr.DIAL) showDial()
    }

    // ---- etap 3: wideo, przypinanie, telefon ----

    /** Wykryty strumień aktywnej karty → wbudowany odtwarzacz (nagłówki User-Agent / Referer / Origin / Cookie); wideo strony wstrzymane. */
    fun playInTv(): Boolean {
        val st = tabs.active?.streams?.last ?: run { I18n.makeToast(this, "Na tej stronie nie wykryto wideo – uruchom film na stronie", Toast.LENGTH_SHORT).show(); return false }
        web?.evaluateJavascript(PageMedia.command("pause"), null)
        if (custom != null) hideCustom()
        val id = pl.iptv.tv.ui.StremioPlayerActivity.WEB_PREFIX + Integer.toHexString(st.url.hashCode())
        val title = pageTitle.ifBlank { BrowserStore.hostOf(st.pageUrl) }
        startActivity(pl.iptv.tv.ui.StremioPlayerActivity.intent(this, "movie", id, title, "", id, "", st.toStremio())
            .putExtra(pl.iptv.tv.ui.StremioPlayerActivity.EXTRA_MIME, st.mime))
        return true
    }

    /**
     * Klawisze multimedialne na element `<video>`: ⏯ / ▶ / ⏸, ⏩ / ⏪ (±30 s); w pełnym ekranie także ◄ ► (±10 s) i OK (⏯).
     * Gdy strona nie ma dostępnego elementu wideo – klawisz trafia do WebView.
     */
    private fun mediaKey(e: KeyEvent): Boolean {
        val full = custom != null
        val cmd = when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "toggle"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "fwd30"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "back30"
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (full) "fwd" else null
            KeyEvent.KEYCODE_DPAD_LEFT -> if (full) "back" else null
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (full) "toggle" else null
            else -> null
        }
        // (po 7.46) polecenie na wideo strony, a gdy go nie ma – do osadzonych odtwarzaczy w ramkach (postMessage, [PageMedia])
        val js = cmd?.let { PageMedia.command(it) } ?: return false
        if (e.action != KeyEvent.ACTION_DOWN) return true
        val w = web ?: return false
        lastVideoJs = js
        val code = e.keyCode; val target = custom ?: w
        w.evaluateJavascript(js) { r ->
            if (r == "0" && !isDestroyed) {        // ani <video>, ani ramek – klawisz do WebView / warstwy pełnego ekranu
                target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            }
        }
        return true
    }

    /** Kafelek strony w sekcji mieszanej pulpitu: adres, tytuł, ikona (pobrana do pamięci ikon), bieżący User-Agent domeny. */
    fun pinToStart() {
        val url = pageUrl.takeIf { it.startsWith("http") } ?: return
        val title = pageTitle.ifBlank { BrowserStore.titleOf(url) }
        val item = pl.iptv.tv.data.StartLayout.webItem(url, title, BrowserUa.modeFor(url))
        val app = applicationContext
        lifecycleScope.launch { FaviconLoader.load(app, url) }
        fun put(id: String?) {
            val s = pl.iptv.tv.data.StartLayout.addToMix(item, id)
            I18n.makeToast(this, if (s == null) "Nie można dodać – ekran Start ma już komplet sekcji albo kafelków"
                else "Przypięto do Start: " + pl.iptv.tv.ui.StartContent.titleOf(s), Toast.LENGTH_SHORT).show()
        }
        val mixes = pl.iptv.tv.data.StartLayout.mixSections()
        if (mixes.size <= 1) put(mixes.firstOrNull()?.id)
        else Dialogs.menu(this, "Przypnij do ekranu głównego launchera",
            mixes.map { s -> pl.iptv.tv.ui.StartContent.titleOf(s) to { put(s.id) } } + ("＋ Nowa sekcja" to { put("") }))
    }

    /** Wyjście ze strony przypiętej: [close] – karta zamknięta (bez innych kart – zamknięcie przeglądarki); inaczej zwykły widok z paskiem. */
    fun leaveKiosk(close: Boolean) {
        val t = tabs.tabs.firstOrNull { it.id == kioskTab }
        kiosk = false; kioskTab = -1
        if (close && t != null) {
            tabs.close(t)
            if (tabs.active == null) { finish(); return }
        }
        barVisible = true; showWeb()
    }

    /** Kod QR do strony `/browser` lokalnego serwera (adres / tekst z telefonu, PIN w adresie). */
    fun showPhoneQr() {
        val ok = pl.iptv.tv.remote.RemoteServer.start(this)
        val base = pl.iptv.tv.remote.RemoteServer.pageUrl("/browser")
        if (!ok || base == null) { I18n.makeToast(this, "Brak sieci lokalnej – kod QR niedostępny", Toast.LENGTH_LONG).show(); return }
        val pin = pl.iptv.tv.remote.RemoteServer.ensurePin()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(Ui.dp(20), Ui.dp(8), Ui.dp(20), Ui.dp(4))
            addView(pl.iptv.tv.ui.QrCode.image(this@BrowserActivity, "$base#pin=$pin", 220))
            addView(android.widget.TextView(this@BrowserActivity).apply {
                setTextColor(Ui.text); textSize = 15f; gravity = android.view.Gravity.CENTER; setPadding(0, Ui.dp(10), 0, 0)
                text = I18n.ts("Zeskanuj telefonem (ta sama sieć Wi-Fi) i wpisz adres albo tekst.") + "\n" + base + "\nPIN: " + pin
            })
        }
        Ui.dialog(this).setTitle("Telefon jako klawiatura").setView(box).setNegativeButton("Zamknij", null).show()
    }

    /** Z telefonu: adres w bieżącej karcie. */
    fun remoteOpen(input: String) { if (kiosk) leaveKiosk(close = false); go(input) }

    /** Z telefonu: tekst w aktywne pole strony ([submit] – Enter / wysłanie formularza); bez pola – pasek adresu. */
    fun remoteType(text: String, submit: Boolean) {
        val w = web
        if (!webMode || barActive || w == null) {
            if (screen == Scr.TABS) showDial()
            address = TextFieldValue(text, TextRange(text.length))
            if (submit && text.isNotBlank()) go(text)
            return
        }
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
        w.evaluateJavascript(js) { r ->
            if (r != "1" && !isDestroyed && text.isNotBlank()) {       // na stronie nie ma aktywnego pola – tekst w pasku adresu
                activateBar(); address = TextFieldValue(text, TextRange(text.length))
                I18n.makeToast(this, "Brak aktywnego pola na stronie – tekst w pasku adresu", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- klawisze ----
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.keyCode == KeyEvent.KEYCODE_PROG_GREEN && screen != Scr.DIAL) { if (!down) { if (screen == Scr.TABS) showWeb() else showTabs() }; return true }
        if (webMode && !barActive && mediaKey(e)) return true
        if (webMode && !barActive) {
            if (kiosk && e.keyCode == KeyEvent.KEYCODE_MENU) { if (!down) pageMenu(); return true }
            when (e.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { if (down) overlay?.page(false); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { if (down) overlay?.page(true); return true }
                KeyEvent.KEYCODE_MENU -> { if (!down) activateBar(); return true }
                KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_BOOKMARK -> { if (!down) toggleMode(); return true }
                KeyEvent.KEYCODE_PROG_YELLOW -> { if (!down) pageMenu(); return true }
            }
            if (cursorMode && overlay?.onKey(e) == true) return true
        }
        return super.dispatchKeyEvent(e)
    }

    /**
     * Okno wraca na wierzch (start, powrót z odtwarzacza / ustawień): Compose przy odzyskaniu fokusu stawia kursor na pierwszym
     * polu (pasek adresu – OK otwierałby klawiaturę) – na ulubionych / kartach kursor wraca na kafelek, o ile nie był na innym.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { overlay?.release(); return }
        if ((screen == Scr.DIAL && focusedSite == null) || screen == Scr.TABS) focusAsk++
    }

    // ---- VirtualCursorOverlay.Host ----
    override fun target(): View? = custom ?: web
    override fun web(): WebView? = web
    /** Kursor nad paskiem narzędzi albo komunikatem o oknie – dotknięcie trafia do Compose (przyciski paska działają kursorem). */
    override fun targetAt(xWin: Float, yWin: Float): View? {
        if (webMode && custom == null) {
            if (!kiosk && (barVisible || barActive) && yWin < barBottom) return ui
            if (popupUrl != null && snackRect?.contains(xWin, yWin) == true) return ui
        }
        return target()
    }
    override fun onTopReached() { if (kiosk) return; if (barVisible) activateBar() else barVisible = true }
    override fun onScrolledBy(dy: Int) { if (dy > 0 && !barActive) barVisible = false else if (dy < 0) barVisible = true }

    // ---- ulubione ----
    fun tileMenu(s: DialSite) {
        val list = BrowserStore.dial.value; val i = list.indexOf(s)
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "Otwórz" to { go(s.url) }
        if (i > 0) items += "Przesuń w lewo" to { BrowserStore.move(s.url, -1) }
        if (i in 0 until list.lastIndex) items += "Przesuń w prawo" to { BrowserStore.move(s.url, 1) }
        items += "Zmień nazwę" to { Dialogs.input(this, "Nazwa kafelka", s.title) { BrowserStore.rename(s.url, it) } }
        items += "Usuń z ulubionych" to { BrowserStore.remove(s.url) }
        Dialogs.menu(this, s.title, items)
    }

    fun addSite(prefill: String = "") {
        Dialogs.input(this, "Dodaj stronę do ulubionych", prefill, hint = "np. onet.pl") { t ->
            if (BrowserStore.normalize(t) == null) I18n.makeToast(this, "To nie wygląda na adres strony", Toast.LENGTH_SHORT).show()
            else if (!BrowserStore.add(t)) I18n.makeToast(this, "Ta strona jest już w ulubionych", Toast.LENGTH_SHORT).show()
        }
    }

    fun toggleFavorite() {
        val u = pageUrl.ifBlank { return }
        if (BrowserStore.contains(u)) { BrowserStore.dial.value.firstOrNull { BrowserStore.sameSite(it.url, u) }?.let { BrowserStore.remove(it.url) } }
        else BrowserStore.add(u, pageTitle)
        favTick++
    }
    private var favTick by mutableStateOf(0)

    // ================= Compose =================

    @Composable
    private fun Screen() {
        val pal = remember { BrowserPalette.current() }
        Box(Modifier.fillMaxSize()) {
            when (screen) {
                Scr.DIAL -> Box(Modifier.fillMaxSize().then(if (pal.v2) Modifier.obsidianGlassBackdrop() else Modifier.background(pal.bg))) { SpeedDial(pal) }
                Scr.TABS -> Box(Modifier.fillMaxSize().then(if (pal.v2) Modifier.obsidianGlassBackdrop() else Modifier.background(pal.bg))) { TabsScreen(pal) }
                Scr.WEB -> {
                    AnimatedVisibility(visible = !kiosk && (barVisible || barActive), enter = slideInVertically { -it } + fadeIn(), exit = slideOutVertically { -it } + fadeOut()) {
                        WebBar(pal)
                    }
                    val pu = popupUrl
                    if (pu != null) PopupNotice(pal, pu, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    /** Dyskretny komunikat o zablokowanym oknie (dół ekranu; „Otwórz” – nowa karta). Klikany kursorem ([targetAt]). */
    @Composable
    private fun PopupNotice(pal: BrowserPalette, url: String, mod: Modifier) {
        Row(mod.padding(bottom = 28.dp).clip(RoundedCornerShape(24.dp)).background(pal.bar)
            .border(1.dp, pal.border, RoundedCornerShape(24.dp)).padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
            .onGloballyPositioned { c -> val r = c.boundsInWindow(); snackRect = android.graphics.RectF(r.left, r.top, r.right, r.bottom) },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText("Zablokowano wyskakujące okno" + (if (url.isNotEmpty()) " · " + BrowserStore.hostOf(url) else ""),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = pal.text, fontSize = 15.sp))
            if (url.isNotEmpty()) TextButton(pal, "Otwórz") { openBlockedPopup(url) }
            BarButton(pal, BIcon.CLOSE, "Zamknij") { popupUrl = null }
        }
    }

    @Composable
    private fun TextButton(pal: BrowserPalette, label: String, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Box(Modifier.height(38.dp).clip(RoundedCornerShape(19.dp)).background(if (focused) pal.focus else pal.accent.copy(alpha = 0.25f))
            .combinedClickable(interactionSource = src, indication = null) { run() }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            BasicText(label, style = TextStyle(color = if (focused) pal.focusText else pal.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
        }
    }

    @Composable
    private fun TabsScreen(pal: BrowserPalette) {
        @Suppress("UNUSED_VARIABLE") val tick = tabsTick
        val list = tabs.tabs.toList()
        val liveCount = list.count { !it.sleeping }
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BIconBox(BIcon.TABS, pal.accent, 30)
                Spacer(Modifier.width(12.dp))
                BasicText("Karty", style = TextStyle(color = pal.text, fontSize = 24.sp, fontWeight = FontWeight.Bold))
                Spacer(Modifier.width(16.dp))
                BasicText("${list.size} / ${TvWebViewHost.MAX_TABS} · w pamięci $liveCount / ${tabs.maxLive}",
                    style = TextStyle(color = pal.text2, fontSize = 15.sp))
            }
            Spacer(Modifier.height(16.dp))
            LazyVerticalGrid(GridCells.Adaptive(250.dp), contentPadding = PaddingValues(vertical = 12.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
                items(list, key = { it.id }, contentType = { "tab" }) { t ->
                    TabCard(pal, t, if (t === tabs.active || (tabs.active == null && t === list.first())) Modifier.focusRequester(tabsFocus) else Modifier)
                }
                item(key = "+new", contentType = "new") { NewTabCard(pal, if (list.isEmpty()) Modifier.focusRequester(tabsFocus) else Modifier) }
            }
        }
        LaunchedEffect(focusAsk) { tabsFocus.requestWhenReady() }
    }

    @Composable
    private fun TabCard(pal: BrowserPalette, t: TvWebViewHost.Tab, mod: Modifier) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val f = t.thumb
        val stamp = f?.lastModified() ?: 0L
        val thumb by produceState<Bitmap?>(null, f?.path, stamp) {
            value = f?.let { file -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { android.graphics.BitmapFactory.decodeFile(file.path) }.getOrNull() } }
        }
        val isActive = t === tabs.active
        Column(mod.tvFocusScale(focused, 1.06f).onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyUp && it.key == Key.Menu) { tabMenu(t); true } else false
        }.combinedClickable(interactionSource = src, indication = null, onLongClick = { tabMenu(t) }) { switchTo(t) }) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)).background(pal.panel)
                .border(if (focused) 3.dp else if (isActive) 2.dp else 1.dp, if (focused) pal.focus else if (isActive) pal.accent else pal.border, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center) {
                val b = thumb
                if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else BIconBox(BIcon.GLOBE, pal.text2, 44)
                if (t.sleeping) Box(Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xCC000000)).padding(horizontal = 10.dp, vertical = 3.dp)) {
                    BasicText("Uśpiona", style = TextStyle(color = Color.White, fontSize = 12.sp))
                }
            }
            Spacer(Modifier.height(8.dp))
            BasicText(t.title.ifBlank { BrowserStore.hostOf(t.url).ifBlank { "Nowa karta" } }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = if (focused) pal.text else pal.text2, fontSize = 15.sp, fontWeight = if (focused || isActive) FontWeight.SemiBold else FontWeight.Normal))
            BasicText(BrowserStore.hostOf(t.url), maxLines = 1, style = TextStyle(color = pal.text2, fontSize = 12.sp))
        }
    }

    @Composable
    private fun NewTabCard(pal: BrowserPalette, mod: Modifier) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Column(mod.tvFocusScale(focused, 1.06f).combinedClickable(interactionSource = src, indication = null) { newTab() }) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)).background(pal.panel.copy(alpha = 0.5f))
                .border(if (focused) 3.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                BIconBox(BIcon.ADD, if (focused) pal.focus else pal.text2, 40)
            }
            Spacer(Modifier.height(8.dp))
            BasicText("Nowa karta", style = TextStyle(color = pal.text2, fontSize = 15.sp))
        }
    }

    @Composable
    private fun SpeedDial(pal: BrowserPalette) {
        val sites by BrowserStore.dial.collectAsState()
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BIconBox(BIcon.GLOBE, pal.accent, 34)
                Spacer(Modifier.width(12.dp))
                BasicText("Przeglądarka", style = TextStyle(color = pal.text, fontSize = 24.sp, fontWeight = FontWeight.Bold))
            }
            Spacer(Modifier.height(18.dp))
            AddressField(pal, Modifier.fillMaxWidth(), dial = true)
            Spacer(Modifier.height(22.dp))
            BasicText("Ulubione strony", style = TextStyle(color = pal.text2, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
            Spacer(Modifier.height(8.dp))
            LazyVerticalGrid(GridCells.Adaptive(170.dp), contentPadding = PaddingValues(vertical = 12.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.fillMaxSize()) {
                items(sites, key = { it.url }, contentType = { "site" }) { s ->
                    DialTile(pal, s, if (s == sites.firstOrNull()) Modifier.focusRequester(dialFocus) else Modifier)
                }
                item(key = "+add", contentType = "add") { AddTile(pal, if (sites.isEmpty()) Modifier.focusRequester(dialFocus) else Modifier) }
            }
        }
        LaunchedEffect(focusAsk) { dialFocus.requestWhenReady() }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun DialTile(pal: BrowserPalette, s: DialSite, mod: Modifier) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val ctx = LocalContext.current
        val icon by produceState(FaviconLoader.cached(s.url), s.url) { value = FaviconLoader.load(ctx, s.url) }
        LaunchedEffect(focused) { if (focused) focusedSite = s.url else if (focusedSite == s.url) focusedSite = null }
        Column(mod.tvFocusScale(focused, 1.08f).onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyUp && it.key == Key.Menu) { tileMenu(s); true } else false
        }.combinedClickable(interactionSource = src, indication = null, onLongClick = { tileMenu(s) }) { go(s.url) },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(16.dp)).background(pal.panel)
                .border(if (focused) 3.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center) {
                val b = icon
                if (b != null) Image(b.asImageBitmap(), null, Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Fit)
                else Box(Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)).background(monogramColor(s.url)), contentAlignment = Alignment.Center) {
                    BasicText(s.title.take(1).uppercase(), style = TextStyle(color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold))
                }
            }
            Spacer(Modifier.height(8.dp))
            BasicText(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = if (focused) pal.text else pal.text2, fontSize = 15.sp, textAlign = TextAlign.Center, fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal))
        }
    }

    @Composable
    private fun AddTile(pal: BrowserPalette, mod: Modifier) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Column(mod.tvFocusScale(focused, 1.08f).combinedClickable(interactionSource = src, indication = null) { addSite() },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(16.dp)).background(pal.panel.copy(alpha = 0.5f))
                .border(if (focused) 3.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                BIconBox(BIcon.ADD, if (focused) pal.focus else pal.text2, 40)
            }
            Spacer(Modifier.height(8.dp))
            BasicText("Dodaj stronę", style = TextStyle(color = pal.text2, fontSize = 15.sp))
        }
    }

    @Composable
    private fun AddressField(pal: BrowserPalette, mod: Modifier, dial: Boolean) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Row(mod.height(52.dp).clip(RoundedCornerShape(26.dp)).background(pal.field)
            .border(if (focused) 2.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(26.dp)).padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BIconBox(BIcon.SEARCH, pal.text2, 20)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (address.text.isEmpty()) BasicText("Wpisz adres albo szukaj w Google", style = TextStyle(color = pal.text2, fontSize = 17.sp))
                BasicTextField(address, { address = it }, singleLine = true, interactionSource = src,
                    textStyle = TextStyle(color = pal.text, fontSize = 17.sp), cursorBrush = SolidColor(pal.focus),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onGo = { go(address.text) }, onDone = { go(address.text) }, onSearch = { go(address.text) }),
                    modifier = Modifier.fillMaxWidth().then(if (!dial) Modifier.focusRequester(barFocus) else Modifier))
            }
            BarButton(pal, BIcon.MIC, "Wyszukiwanie głosowe") { startVoice() }
            BarButton(pal, BIcon.QR, "Telefon jako klawiatura (kod QR)") { showPhoneQr() }
        }
        LaunchedEffect(focused) { if (focused) address = address.copy(selection = TextRange(0, address.text.length)) }
        if (dial) LaunchedEffect(focused) { if (focused) focusedSite = ADDRESS_FOCUS else if (focusedSite == ADDRESS_FOCUS) focusedSite = null }
        if (!dial) LaunchedEffect(src) {
            src.interactions.collect { if (it is androidx.compose.foundation.interaction.PressInteraction.Release && !barActive) activateBar() }
        }
    }

    @Composable
    private fun WebBar(pal: BrowserPalette) {
        Column(Modifier.fillMaxWidth().background(pal.bar.copy(alpha = 1f))   /* (po 7.46) kryjący – strona nie prześwituje spod przycisków */.onGloballyPositioned { barBottom = it.boundsInWindow().bottom }.onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown) { leaveBar(); true } else false
        }) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BarButton(pal, BIcon.BACK, "Wstecz", enabled = canBack) { web?.goBack() }
                BarButton(pal, BIcon.FORWARD, "Dalej", enabled = canForward) { web?.goForward() }
                BarButton(pal, BIcon.RELOAD, "Odśwież") { web?.reload(); leaveBar() }
                BarButton(pal, BIcon.HOME, "Ulubione strony") { showDial() }
                AddressField(pal, Modifier.weight(1f), dial = false)
                val fav = remember(pageUrl, favTick) { BrowserStore.contains(pageUrl) }
                BarButton(pal, if (fav) BIcon.STAR_ON else BIcon.STAR, if (fav) "Usuń z ulubionych" else "Dodaj do ulubionych") { toggleFavorite() }
                val hasStream = remember(streamTick, tabsTick) { tabs.active?.streams?.last != null }
                if (hasStream) BarButton(pal, BIcon.PLAY, "Odtwórz w odtwarzaczu TV") { playInTv() }
                BarButton(pal, BIcon.TABS, "Karty (${tabs.tabs.size})") { showTabs() }
                BarButton(pal, BIcon.MORE, "Opcje strony") { pageMenu() }
                BarButton(pal, if (cursorMode) BIcon.CURSOR else BIcon.DPAD, if (cursorMode) "Tryb: kursor" else "Tryb: fokus D-pad") { toggleMode() }
            }
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (progress in 0.01f..0.99f) Box(Modifier.fillMaxWidth(progress).height(3.dp).background(pal.focus))
            }
        }
        LaunchedEffect(barActive, focusAsk) { if (barActive) barFocus.requestWhenReady() }
    }

    @Composable
    private fun BarButton(pal: BrowserPalette, icon: BIcon, label: String, enabled: Boolean = true, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Box(Modifier.size(44.dp).clip(CircleShape).background(if (focused) pal.focus else Color.Transparent)
            .combinedClickable(interactionSource = src, indication = null, enabled = enabled, onClickLabel = I18n.ts(label)) { run() },
            contentAlignment = Alignment.Center) {
            BIconBox(icon, when { focused -> pal.focusText; enabled -> pal.text; else -> pal.text2.copy(alpha = 0.4f) }, 22)
        }
    }

    private fun monogramColor(url: String): Color {
        val hues = listOf(0xFF2F80ED, 0xFF6D28D9, 0xFF059669, 0xFFDC2626, 0xFFD97706, 0xFF0891B2, 0xFFDB2777, 0xFF4F46E5)
        return Color(hues[(BrowserStore.hostOf(url).hashCode() and 0x7fffffff) % hues.size])
    }
}

/** Kolory przeglądarki z motywu aplikacji (Nowoczesny / Nowoczesny v2). */
data class BrowserPalette(val v2: Boolean, val bg: Color, val panel: Color, val field: Color, val bar: Color, val border: Color,
                          val accent: Color, val focus: Color, val focusText: Color, val text: Color, val text2: Color) {
    companion object {
        fun current(): BrowserPalette {
            val v2 = runCatching { ModernV2.active }.getOrDefault(false)
            return if (v2) BrowserPalette(true, Color(ObsidianGlass.BG_TOP), Color(0xCC10192E), Color(0xB30D1426), Color(0xE60B1222),
                Color(0x29FFFFFF), Color(ObsidianGlass.ACCENT), Color(ObsidianGlass.FOCUS_RING), Color(0xFF050811), Color(0xFFF8FAFC), Color(0xFF94A3B8))
            else BrowserPalette(false, Color(Ui.bg), Color(Ui.panel), Color(Ui.panel).copy(alpha = 0.9f), Color(Ui.bg).copy(alpha = 0.92f),
                Color(0x22FFFFFF), Color(Ui.accent), Color(Ui.accent), Color(Ui.focusText), Color(Ui.text), Color(Ui.text2))
        }
    }
}

/**
 * Fokus na element, który może jeszcze nie istnieć (siatka buduje kafelki w kolejnej klatce): ponawiane co klatkę, najwyżej [frames] razy.
 * Wcześniej prośba w pierwszej klatce przepadała – kursor był na ekranie, ale pierwsze OK nic nie robiło.
 */
private suspend fun FocusRequester.requestWhenReady(frames: Int = 30) {
    repeat(frames) {
        if (runCatching { requestFocus() }.isSuccess) return
        androidx.compose.runtime.withFrameNanos { }
    }
}
