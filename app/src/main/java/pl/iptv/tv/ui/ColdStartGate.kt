package pl.iptv.tv.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View

/**
 * (Po 7.40) Zimny start kanału z akcji startowej („Ostatni kanał” / „Wybrany kanał”, powrót po aktualizacji) – wspólne dla
 * Media3 ([Playback]) i LibVLC ([LibVlcEngine]):
 *
 *  1. **Bramka gotowości** ([await]) przed pierwszym `prepare()` / `play()`: sieć potwierdzona przez system
 *     (`NET_CAPABILITY_VALIDATED`, najwyżej [NET_LIMIT_MS]) i powierzchnia obrazu podpięta do okna z niezerowym rozmiarem
 *     (najwyżej [SURFACE_LIMIT_MS]). Tuż po włączeniu boxa Wi-Fi bywa „połączone”, ale bez działającego DNS / trasy – pierwszy
 *     strumień otwierał się wtedy w próżnię, a dekoder dostawał powierzchnię jeszcze przed pierwszym układem okna (zamrożona
 *     pierwsza klatka przy grającym dźwięku).
 *  2. **Strażnik pierwszej klatki** – wspólne stałe i budżet prób ([takeKick], [MAX_KICKS] na uruchomienie aplikacji); samo
 *     wykrywanie w silnikach (`Playback.coldWatch`, `LibVlcEngine.coldWatch`).
 *
 * Kanały włączane ręcznie i przełączanie ▲▼ nie przechodzą przez bramkę (bez żadnego opóźnienia).
 */
object ColdStartGate {
    const val TAG = "ColdStart"
    /** Limit czekania na potwierdzoną sieć tuż po rozruchu / gdy sieci jeszcze nie było. */
    const val NET_LIMIT_MS = 3_500L
    /**
     * Sieć podłączona od dawna, a mimo to niepotwierdzona (sieć bez dostępu do serwera sprawdzającego Google, lista z sieci
     * lokalnej): to stan trwały, nie „jeszcze się łączy” – krótki limit, żeby każde uruchomienie nie traciło [NET_LIMIT_MS].
     */
    const val NET_SETTLED_LIMIT_MS = 1_200L
    /** Urządzenie włączone najwyżej tyle temu = rozruch (pełny limit sieci). */
    const val RECENT_BOOT_MS = 3 * 60_000L
    const val SURFACE_LIMIT_MS = 1_500L
    const val POLL_MS = 40L

    /** Strażnik pierwszej klatki: okno obserwacji od gotowości / pierwszej klatki. */
    const val FIRST_FRAME_WINDOW_MS = 2_500L
    /** Licznik klatek stoi tyle przy płynącym czasie (dźwięku) – miękki restart strumienia. */
    const val FIRST_FRAME_STALL_MS = 1_500L
    /** LibVLC: brak wyjścia obrazu (`voutCount == 0`) tyle po zdarzeniu „Playing” mimo ścieżki obrazu. */
    const val VOUT_LIMIT_MS = 2_000L
    const val WATCH_TICK_MS = 250L
    /** Najwyżej tyle miękkich restartów na uruchomienie aplikacji (oba silniki razem) – martwy adres nie tworzy pętli. */
    const val MAX_KICKS = 2

    /** Bramka włączona (Robolectric – wył.: testy startu kanału bez czekania; testy bramki włączają). */
    var enabledForTest: Boolean? = null
    val enabled: Boolean get() = enabledForTest ?: (android.os.Build.FINGERPRINT != "robolectric")
    var validatedForTest: Boolean? = null
    var uptimeForTest: Long? = null

    /** Wykonane miękkie restarty w tym procesie (oba silniki). */
    @Volatile var kicks = 0; private set
    /** Przejścia przez bramkę / ostatni wynik (diagnostyka, testy). */
    @Volatile var passes = 0; private set
    @Volatile var lastWaitMs = 0L; private set
    @Volatile var lastNetOk = false; private set
    @Volatile var lastSurfaceOk = false; private set

    /** Pobiera jedną próbę z budżetu; false – limit wyczerpany. */
    @Synchronized fun takeKick(): Boolean { if (kicks >= MAX_KICKS) return false; kicks++; return true }
    val kicksLeft: Int get() = (MAX_KICKS - kicks).coerceAtLeast(0)

    fun resetForTest() { kicks = 0; pictureKicks = 0; pictureUntil = 0; passes = 0; lastWaitMs = 0; lastNetOk = false; lastSurfaceOk = false; enabledForTest = null; validatedForTest = null; uptimeForTest = null }

    private fun caps(c: Context): NetworkCapabilities? = runCatching {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    }.getOrNull()

    /** Aktywna sieć z dostępem do internetu potwierdzonym przez system. */
    fun networkValidated(c: Context): Boolean = validatedForTest ?: (caps(c)?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } == true)

    /** Limit czekania na sieć: pełny po rozruchu albo bez sieci na początku; krótki, gdy sieć jest od dawna i tylko niepotwierdzona. */
    fun netLimitMs(hadNetworkAtStart: Boolean, uptimeMs: Long): Long =
        if (!hadNetworkAtStart || uptimeMs < RECENT_BOOT_MS) NET_LIMIT_MS else NET_SETTLED_LIMIT_MS

    /** Czy [v] (SurfaceView / TextureView / kontener obrazu) jest w oknie, po układzie i ma gotową powierzchnię. */
    fun surfaceReady(v: View?): Boolean {
        if (v == null || !v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return false
        return when (v) {
            is SurfaceView -> runCatching { v.holder.surface?.isValid == true }.getOrDefault(false)
            is TextureView -> v.isAvailable
            else -> true
        }
    }

    /** Czy licznik klatek stoi wystarczająco długo (czysta reguła – testy). */
    fun stalled(nowMs: Long, lastProgressMs: Long): Boolean = lastProgressMs > 0 && nowMs - lastProgressMs >= FIRST_FRAME_STALL_MS

    // ---------------- (Po 7.42) strażnik obrazu na ekranie ----------------

    /**
     * Licznik klatek dekodera potrafi rosnąć przy stojącym obrazie (powierzchnia wymieniona w czasie rozruchu / negocjacji HDMI –
     * dekoder dalej „wyświetla” w starą). Dlatego po starcie kanału z akcji startowej przez [PICTURE_WINDOW_MS] porównywany jest
     * faktyczny obraz na ekranie (mała próbka co [PICTURE_TICK_MS]); [PICTURE_SAME] identycznych próbek z rzędu przy trwającym
     * odtwarzaniu = zamrożenie → restart strumienia z nowym dekoderem (najwyżej [PICTURE_KICKS] na uruchomienie aplikacji).
     */
    const val PICTURE_WINDOW_MS = 30_000L
    const val PICTURE_TICK_MS = 1_000L
    const val PICTURE_SAME = 3
    const val PICTURE_KICKS = 2
    const val SAMPLE_W = 32
    const val SAMPLE_H = 18
    /** Obserwacja obrazu trwa do tej chwili (uptimeMillis); 0 – wyłączona. */
    @Volatile var pictureUntil = 0L
    @Volatile var pictureKicks = 0; private set
    val pictureKicksLeft: Int get() = (PICTURE_KICKS - pictureKicks).coerceAtLeast(0)
    @Synchronized fun takePictureKick(): Boolean { if (pictureKicks >= PICTURE_KICKS) return false; pictureKicks++; return true }
    fun armPicture() { pictureUntil = SystemClock.uptimeMillis() + PICTURE_WINDOW_MS }

    /** Widoczny widok obrazu (SurfaceView / TextureView) w [root] – także wewnątrz kontenera LibVLC. */
    fun videoView(root: View?): View? {
        if (root == null || root.visibility != View.VISIBLE) return null
        if (root is SurfaceView || root is TextureView) return if (surfaceReady(root)) root else null
        if (root is android.view.ViewGroup) for (i in 0 until root.childCount) videoView(root.getChildAt(i))?.let { return it }
        return null
    }

    /**
     * Skrót próbki obrazu; null – obraz jednolity (czarny ekran, plansza jednego koloru: nie da się ocenić ruchu).
     * Najmłodsze bity kolorów pominięte (szum kompresji próbki nie ma znaczenia – zamrożona klatka jest identyczna).
     */
    fun signature(px: IntArray): Long? {
        var lo = 255; var hi = 0; var h = 1125899906842597L
        for (p in px) {
            val l = (((p shr 16) and 0xff) * 3 + ((p shr 8) and 0xff) * 6 + (p and 0xff)) / 10
            if (l < lo) lo = l; if (l > hi) hi = l
            h = 31 * h + (p and 0xF8F8F8)
        }
        return if (px.isEmpty() || hi - lo < 16) null else h
    }

    /** Próbka obrazu z [v] ([SAMPLE_W] × [SAMPLE_H]); [cb] na wątku [h] – null, gdy nie da się odczytać / ocenić. */
    fun sample(v: View, h: Handler, cb: (Long?) -> Unit) {
        runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(SAMPLE_W, SAMPLE_H, android.graphics.Bitmap.Config.ARGB_8888)
            fun done(ok: Boolean) {
                val sig = if (ok) runCatching { val px = IntArray(SAMPLE_W * SAMPLE_H); bmp.getPixels(px, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H); signature(px) }.getOrNull() else null
                runCatching { bmp.recycle() }
                cb(sig)
            }
            when (v) {
                is SurfaceView -> android.view.PixelCopy.request(v, bmp, { r -> done(r == android.view.PixelCopy.SUCCESS) }, h)
                is TextureView -> { val ok = v.getBitmap(bmp) != null; h.post { done(ok) } }
                else -> h.post { cb(null) }
            }
        }.onFailure { h.post { cb(null) } }
    }

    /** Czysta reguła zamrożenia: kolejne próbki przy trwającym odtwarzaniu; true – obraz stoi. */
    class PictureJudge {
        private var last: Long? = null
        var same = 0; private set
        fun reset() { last = null; same = 0 }
        fun feed(sig: Long?): Boolean {
            if (sig == null) { reset(); return false }
            if (sig == last) same++ else { last = sig; same = 1 }
            return same >= PICTURE_SAME
        }
    }

    /** Trwające czekanie ([cancel] – użytkownik przełączył kanał / ekran schowany). */
    class Wait internal constructor(private val h: Handler) {
        internal var tick: Runnable? = null
        @Volatile var done = false; private set
        fun cancel() { done = true; tick?.let { h.removeCallbacks(it) } }
        internal fun finish() { done = true }
    }

    /**
     * Czeka (na głównym wątku, odpytywanie co [POLL_MS]) na sieć i powierzchnię, potem wywołuje [go] – zawsze dokładnie raz,
     * także po upływie limitów (start mimo wszystko; dalej pilnują strażniki). Wszystko gotowe od razu – [go] synchronicznie,
     * bez opóźnienia. [alive] false – rezygnacja bez [go].
     */
    fun await(c: Context, surface: () -> Boolean, alive: () -> Boolean = { true }, go: () -> Unit): Wait {
        val h = Handler(Looper.getMainLooper())
        val w = Wait(h)
        val t0 = SystemClock.uptimeMillis()
        val hadNet = validatedForTest ?: (caps(c) != null)
        val netLimit = netLimitMs(hadNet, uptimeForTest ?: SystemClock.elapsedRealtime())
        fun finish(net: Boolean, surf: Boolean) {
            w.finish()
            passes++; lastWaitMs = SystemClock.uptimeMillis() - t0; lastNetOk = net; lastSurfaceOk = surf
            android.util.Log.i(TAG, "bramka startu: sieć ${if (net) "potwierdzona" else "niepotwierdzona (limit $netLimit ms)"}, " +
                "powierzchnia ${if (surf) "gotowa" else "niegotowa (limit)"}, czekanie $lastWaitMs ms")
            go()
        }
        if (!enabled) { finish(true, true); return w }
        val tick = object : Runnable {
            override fun run() {
                if (w.done) return
                if (!alive()) { w.cancel(); return }
                val waited = SystemClock.uptimeMillis() - t0
                val net = networkValidated(c); val surf = runCatching(surface).getOrDefault(true)
                val netDone = net || waited >= netLimit
                val surfDone = surf || waited >= SURFACE_LIMIT_MS
                if (netDone && surfDone) finish(net, surf) else h.postDelayed(this, POLL_MS)
            }
        }
        w.tick = tick
        tick.run()
        return w
    }
}
