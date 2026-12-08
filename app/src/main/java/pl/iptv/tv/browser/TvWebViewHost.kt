package pl.iptv.tv.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * (po 7.46, przeglądarka – etap 2) Karty przeglądarki z twardym limitem pamięci (urządzenia z 2 GB RAM):
 * - w pamięci najwyżej [MAX_LIVE] obiekty [WebView] naraz; otwarcie / obudzenie kolejnej karty usypia najdawniej używaną
 *   kartę w tle ([sleep]: miniatura JPEG [THUMB_W] × [THUMB_H] + adres, potem `stopLoading()` → `loadUrl("about:blank")` →
 *   `removeAllViews()` → `destroy()`); uśpiona karta budzi się przy wyborze (nowy WebView, ten sam adres);
 * - [trim] (onTrimMemory ≥ RUNNING_LOW): usypia wszystko poza aktywną i czyści pamięć podręczną RAM aktywnej (`clearCache(false)`);
 * - karty w tle: `onPause()` i niski priorytet procesu renderującego (system może go zabić – [TvWebViewClient] przeżywa awarię);
 * - widoczny jest tylko WebView aktywnej karty (pozostałe GONE w tym samym kontenerze).
 * Tworzenie i konfigurację WebView (klienci, ustawienia, User-Agent) dostarcza [Factory] – host zarządza wyłącznie życiem obiektów.
 */
class TvWebViewHost(private val ctx: Context, private val container: FrameLayout, private val factory: Factory) {

    interface Factory {
        /** Nowy, skonfigurowany WebView karty (null – brak składnika WebView). */
        fun create(tab: Tab): WebView?
        /** Wczytanie adresu (z User-Agentem domeny). */
        fun load(tab: Tab, web: WebView, url: String)
        /** Zmiana listy kart / aktywnej karty (odświeżenie interfejsu). */
        fun changed() {}
    }

    class Tab internal constructor(val id: Int, @Volatile var url: String) {
        @Volatile var title = ""
        var web: WebView? = null; internal set
        var thumb: File? = null; internal set
        var lastUsed = SystemClock.uptimeMillis(); internal set
        /** Liczba zablokowanych reklam (od otwarcia karty). */
        val blocked = AtomicInteger()
        /** Bloker reklam dla bieżącej strony karty (ustawiany przy starcie strony – czytany w wątku sieci). */
        @Volatile var adblock = true
        /** (etap 3) User-Agent bieżącej strony (czytany w wątku sieci – WebSettings tylko w wątku głównym). */
        @Volatile var ua = ""
        /** (etap 3) Strumienie wideo strony. */
        val streams = StreamDetector()
        val sleeping get() = web == null
    }

    /**
     * Limit WebView w pamięci: [MAX_LIVE], a na urządzeniu z małą pamięcią (< [LOW_RAM_BYTES], tryb low RAM) [MAX_LIVE_LOW] –
     * trzy strony naraz na 2 GB (także emulatory typu LDPlayer z 2 GB) kończyły się zabiciem renderera albo całej aplikacji.
     */
    val maxLive: Int by lazy {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { runCatching { am?.getMemoryInfo(it) } }
        val low = am?.isLowRamDevice == true || (mi.totalMem in 1 until LOW_RAM_BYTES)
        if (low) MAX_LIVE_LOW else MAX_LIVE
    }

    companion object {
        const val MAX_LIVE = 3
        const val MAX_LIVE_LOW = 2
        const val LOW_RAM_BYTES = 3L * 1024 * 1024 * 1024
        const val MAX_TABS = 12
        const val THUMB_W = 480
        const val THUMB_H = 270
        const val THUMB_QUALITY = 80
        /** Liczniki procesu (testy). */
        @Volatile var created = 0; private set
        @Volatile var destroyed = 0; private set
    }

    private var nextId = 1
    val tabs = ArrayList<Tab>()
    var active: Tab? = null; private set
    private val thumbDir by lazy { File(ctx.cacheDir, "browser_tabs").apply { mkdirs(); listFiles()?.forEach { it.delete() } } }

    fun live() = tabs.filter { it.web != null }
    /** Ostatni błąd miniatury (diagnostyka, testy). */
    var lastThumbError: Throwable? = null; private set

    /** Nowa karta z adresem (null – pusta, np. okno strony – [Tab.web] gotowy do przekazania w `WebViewTransport`). */
    fun open(url: String?, activate: Boolean = true): Tab? {
        if (tabs.size >= MAX_TABS) tabs.filter { it !== active }.minByOrNull { it.lastUsed }?.let { close(it) }
        val t = Tab(nextId++, url.orEmpty())
        tabs += t
        makeRoom(except = t)
        val w = createWeb(t) ?: run { tabs -= t; return null }
        if (activate) activate(t, wake = false)
        else { w.visibility = View.GONE; background(w) }
        if (url != null) factory.load(t, w, url)
        factory.changed()
        return t
    }

    /** Karta na wierzch (uśpiona – obudzona z zapisanym adresem). */
    fun activate(t: Tab, wake: Boolean = true) {
        if (t !in tabs) return
        val prev = active
        if (prev != null && prev !== t) prev.web?.let { w -> captureThumb(prev); w.visibility = View.GONE; background(w) }
        active = t; t.lastUsed = SystemClock.uptimeMillis()
        if (wake && t.web == null) {
            makeRoom(except = t)
            val w = createWeb(t) ?: return
            if (t.url.isNotEmpty()) factory.load(t, w, t.url)
        }
        t.web?.let { w ->
            w.visibility = View.VISIBLE; w.onResume()
            runCatching { w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
        }
        factory.changed()
    }

    /** Usypia karty w tle, gdy w pamięci jest już [MAX_LIVE] WebView (najdawniej używane pierwsze). */
    private fun makeRoom(except: Tab) {
        while (live().size >= maxLive) {
            val victim = live().filter { it !== except && it !== active }.minByOrNull { it.lastUsed }
                ?: live().filter { it !== except }.minByOrNull { it.lastUsed } ?: return
            sleep(victim)
        }
    }

    private fun createWeb(t: Tab): WebView? {
        val w = factory.create(t) ?: return null
        created++
        t.web = w
        container.addView(w, FrameLayout.LayoutParams(-1, -1))
        return w
    }

    private fun background(w: WebView) {
        w.onPause()
        runCatching { w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true) }
    }

    /** Uśpienie: miniatura + adres, WebView całkowicie zniszczony. */
    fun sleep(t: Tab, capture: Boolean = true) {
        val w = t.web ?: return
        if (capture && (t.thumb == null || t === active)) captureThumb(t)
        w.url?.takeIf { it.startsWith("http") }?.let { t.url = it }
        w.title?.takeIf { it.isNotBlank() }?.let { t.title = it }
        t.web = null
        destroy(w)
        factory.changed()
    }

    private fun destroy(w: WebView) {
        runCatching { w.stopLoading() }
        runCatching { w.loadUrl("about:blank") }
        runCatching { w.removeAllViews() }
        (w.parent as? ViewGroup)?.removeView(w)
        runCatching { w.destroy() }
        destroyed++
    }

    fun close(t: Tab) {
        t.web?.let { destroy(it) }; t.web = null
        t.thumb?.delete(); t.thumb = null
        val i = tabs.indexOf(t); tabs.remove(t)
        if (active === t) {
            active = null
            (tabs.getOrNull(i) ?: tabs.lastOrNull())?.let { activate(it) }
        }
        factory.changed()
    }

    /** Awaria / zabicie procesu renderującego: WebView karty jest bezużyteczny – niszczony bez miniatury. */
    fun renderGone(t: Tab) {
        val w = t.web ?: return
        t.web = null; destroy(w)
        factory.changed()
    }

    /** onTrimMemory ≥ RUNNING_LOW: tylko aktywna karta w pamięci, jej pamięć podręczna RAM wyczyszczona. */
    fun trim() {
        tabs.filter { it !== active && it.web != null }.forEach { sleep(it, capture = it.thumb == null) }
        active?.web?.let { runCatching { it.clearCache(false) } }
    }

    fun destroyAll() {
        tabs.forEach { t -> t.web?.let { destroy(it) }; t.web = null }
        tabs.clear(); active = null
        runCatching { thumbDir.listFiles()?.forEach { it.delete() } }
    }

    /** Rysuje widoczną część [v] do JPEG [THUMB_W] × [THUMB_H] (wypełnienie z przycięciem) i zwraca plik. */
    fun writeThumb(v: View, f: File): File {
        val bmp = Bitmap.createBitmap(THUMB_W, THUMB_H, Bitmap.Config.RGB_565)
        val c = Canvas(bmp)
        val s = maxOf(THUMB_W.toFloat() / v.width, THUMB_H.toFloat() / v.height)
        c.scale(s, s); c.translate(-v.scrollX.toFloat(), -v.scrollY.toFloat())
        v.draw(c)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, it) }
        bmp.recycle()
        return f
    }

    /** Miniatura karty (JPEG 480 × 270, kadr od góry strony). */
    fun captureThumb(t: Tab) {
        val w = t.web ?: return
        if (w.width <= 0 || w.height <= 0) {      // karta jeszcze nie rozłożona (otwarta i od razu w tle) – rozmiar kontenera
            val cw = container.width; val ch = container.height
            if (cw <= 0 || ch <= 0) return
            w.measure(View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(ch, View.MeasureSpec.EXACTLY))
            w.layout(0, 0, cw, ch)
        }
        if (w.width <= 0 || w.height <= 0) { lastThumbError = IllegalStateException("rozmiar ${w.width}x${w.height}"); return }
        runCatching { t.thumb = writeThumb(w, File(thumbDir, "tab_${t.id}.jpg")) }.onFailure { lastThumbError = it }
    }
}
