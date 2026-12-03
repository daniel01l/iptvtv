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

    fun resetForTest() { kicks = 0; passes = 0; lastWaitMs = 0; lastNetOk = false; lastSurfaceOk = false; enabledForTest = null; validatedForTest = null; uptimeForTest = null }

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
