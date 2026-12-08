package pl.iptv.tv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.text.Cue
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.launch
import org.json.JSONObject
import pl.iptv.tv.R
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StremioProgress
import pl.iptv.tv.data.StremioStore
import pl.iptv.tv.data.StremioStream
import pl.iptv.tv.data.StremioSubSearch
import pl.iptv.tv.data.StremioSubs
import pl.iptv.tv.data.StremioSubtitle
import pl.iptv.tv.data.StubeHistory

/**
 * (7.36) Odtwarzacz Stremio na wbudowanym LibVLC (Ustawienia Stremio → Silnik odtwarzacza → „LibVLC”).
 *
 * (7.37) Wygląd i zachowanie jak w odtwarzaczu Media3 ([StremioPlayerActivity]) – w obu motywach:
 *  - Nowoczesny: dolny pas z gradientem, pasek postępu między czasami, ⏪ ⏯ ⏩ z lewej, ikony funkcji z prawej (podpis nad
 *    zaznaczoną ikoną), tytuł u góry z lewej;
 *  - Nowoczesny v2: pływający szklany panel z postępem na obramowaniu, czas nad paskiem, kapsuły ikon, ⏯ jako niebieskie kółko,
 *    tytuł i jakość obrazu w pigułkach u góry, wskaźnik przewijania nad panelem.
 * Te same stany paska ([Bar]): schowany → ◄ ► przewijają o 10 s z samym paskiem postępu i wskaźnikiem sumy (chowa się po 1,5 s),
 * OK – pełny pasek z kursorem na ⏯ (5 s, w pauzie zostaje), przytrzymanie OK / MENU – menu opcji, ▲ – pełny pasek z kursorem na
 * pierwszej ikonie, WSTECZ – najpierw chowa pasek; ◄ ► na samym pasku postępu – 1,5 min. Telefon: dotknięcie pokazuje / chowa
 * pasek, podwójne dotknięcie boku ekranu przewija. Napisy z wtyczek rysuje ta sama warstwa co w Media3 (rozmiar, kolor,
 * położenie, opóźnienie – wspólne ustawienia), wbudowane – LibVLC. „Następny odcinek” pod koniec odcinka i po jego zakończeniu.
 * Poza tym ekranem zostają: Cast, obraz w obrazie i panel „Inne odcinki” (są w odtwarzaczu Media3 – ikona „Media3”).
 */
class StremioVlcPlayerActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(TvResolution.wrap(newBase)) }
    override fun applyOverrideConfiguration(o: android.content.res.Configuration?) { super.applyOverrideConfiguration(TvResolution.adjust(this, o)) }

    companion object {
        const val TAG = "StremioVlc"
        const val EXTRA_POSITION = "vlc_position"
        const val SEEK_STEP_MS = 10_000L
        const val TIMEBAR_STEP_MS = 90_000L
        const val SEEK_BAR_MS = 1_500L
        const val FULL_BAR_MS = 5_000L
        const val TICK_MS = 100L
        const val SAVE_EVERY_TICKS = 100         // co 10 s
        /** Bufor sieci LibVLC: 1 s (7.36: 1,5 s) – odtwarzanie rusza po zebraniu tego zapasu. */
        const val CACHING_MS = 1000

        /**
         * (7.38) Biblioteki natywne LibVLC wczytane wcześniej, w tle (ekran szczegółów tytułu przy silniku LibVLC) – pierwsze
         * uruchomienie odtwarzacza nie czeka na ich ładowanie (na słabszych boxach nawet ponad sekundę).
         * (7.40) Z kontekstem [c] w tle powstaje też od razu sam silnik ([library]) – start filmu nie czeka na jego inicjalizację.
         */
        fun warmUp(c: Context? = null) {
            if (warmed && (c == null || shared != null)) return
            warmed = true
            val app = c?.applicationContext
            Thread({
                runCatching { org.videolan.libvlc.LibVLC.loadLibraries() }
                if (app != null) runCatching { library(app); sharedHandler.post { libraryIdle() } }
            }, "VlcWarmUp").apply { priority = Thread.MIN_PRIORITY }.start()
        }
        @Volatile private var warmed = false

        /** Opcje silnika (stałe – jeden silnik dla kolejnych filmów). */
        private val OPTIONS = arrayListOf("--network-caching=$CACHING_MS", "--file-caching=$CACHING_MS", "--http-reconnect", "--stats",
            "--no-video-title-show", "--avcodec-hw=any", "--subsdec-encoding=Windows-1250", "--no-sub-autodetect-file")
        private val sharedLock = Any()
        @Volatile private var shared: org.videolan.libvlc.LibVLC? = null
        private val sharedHandler = Handler(Looper.getMainLooper())
        private var sharedUsers = 0
        private val dropShared = Runnable {
            val s = synchronized(sharedLock) { if (sharedUsers > 0) null else { val x = shared; shared = null; x } }
            if (s != null) Thread({ runCatching { s.release() } }, "VlcIdleRelease").start()
        }
        /** Silnik bez odtwarzacza zwalniany po tylu ms (nie zajmuje pamięci, gdy Stremio nie jest używane). */
        const val SHARED_IDLE_MS = 180_000L

        /**
         * (7.40) Wspólny silnik LibVLC: tworzony raz (w tle przy [warmUp] albo przy pierwszym filmie) i używany przez kolejne
         * odtworzenia – dawniej każdy start filmu i każdy powrót do odtwarzacza tworzył silnik od nowa.
         */
        fun library(c: Context): org.videolan.libvlc.LibVLC = synchronized(sharedLock) {
            sharedHandler.removeCallbacks(dropShared)
            sharedUsers++
            shared ?: org.videolan.libvlc.LibVLC(c.applicationContext, OPTIONS).also { shared = it }
        }

        /** Odtwarzacz zwolniony: silnik zostaje na [SHARED_IDLE_MS] (następny film / odcinek startuje szybciej), potem jest zwalniany. */
        fun libraryIdle() {
            val free = synchronized(sharedLock) { sharedUsers = (sharedUsers - 1).coerceAtLeast(0); sharedUsers == 0 }
            sharedHandler.removeCallbacks(dropShared)
            if (free) sharedHandler.postDelayed(dropShared, SHARED_IDLE_MS)
        }

        /** Start uznany za zablokowany, gdy po zgłoszeniu „odtwarzanie” czas filmu nie ruszył przez tyle ms – wtedy ponowienie pozycji. */
        const val START_KICK_MS = 3_500L
        /** Najwięcej ponowień pozycji przy starcie; potem jeden pełny restart odtwarzacza od tej samej pozycji. */
        const val START_KICKS = 2
        /** Odtwarzanie stoi (bez buforowania i bez pauzy) dłużej niż tyle – ponowienie pozycji; nie częściej niż [STALL_COOLDOWN_MS]. */
        const val STALL_MS = 8_000L
        const val STALL_COOLDOWN_MS = 20_000L
        /** Czas filmu musi urosnąć o tyle, żeby start uznać za faktyczny (obraz i dźwięk idą). */
        const val STARTED_AFTER_MS = 300L
        /** Obraz uznany za zamrożony, gdy przy idącym dźwięku żadna klatka nie została wyświetlona przez tyle ms. */
        const val FREEZE_MS = 3_500L
        /** Kolejne zamrożenie w tym czasie od poprzedniego = odświeżenie pozycji nie pomogło – następny tryb obrazu. */
        const val FREEZE_REPEAT_MS = 45_000L
        /** Tryby obrazu: zwykły (dekoder sprzętowy), bezpieczny (większy bufor, bez odrzucania spóźnionych klatek), programowy. */
        const val VIDEO_NORMAL = 0; const val VIDEO_SAFE = 1; const val VIDEO_SOFTWARE = 2
        const val SAFE_CACHING_MS = 3_000
        fun nextVideoMode(mode: Int): Int = (mode + 1).coerceAtMost(VIDEO_SOFTWARE)

        /**
         * Zapas pobierania z wyprzedzeniem (KiB) wg pamięci urządzenia: LibVLC czyta dalej w tle niezależnie od krótkiego bufora
         * startu, więc chwilowe spowolnienie łącza nie zatrzymuje filmu (domyślne 16 MiB to przy 4K ok. 1,5 s materiału).
         */
        fun prefetchKb(totalRamBytes: Long): Int = when {
            totalRamBytes in 1 until 2_300_000_000L -> 32_768
            totalRamBytes in 1 until 3_600_000_000L -> 65_536
            else -> 131_072
        }
        const val DELAY_STEP = 250
        const val DOUBLE_TAP_SIDE = 0.4f
        const val CONTROLS_TAG = "vlc_controls"
        const val PLAY_TAG = "vlc_play"
        private const val ICON_KEY = "icon"
        val SCALES = listOf("Dopasuj", "Wypełnij (przytnij)", "Rozciągnij", "16:9", "4:3", "Oryginalny rozmiar")

        /** Ten sam zestaw danych co [StremioPlayerActivity.intent] + pozycja startu ([positionMs] < 0 – z historii oglądania). */
        fun intent(c: Context, from: Intent, s: StremioStream, videoId: String, label: String, positionMs: Long): Intent =
            Intent(c, StremioVlcPlayerActivity::class.java)
                .putExtra(StremioPlayerActivity.EXTRA_TYPE, from.getStringExtra(StremioPlayerActivity.EXTRA_TYPE))
                .putExtra(StremioPlayerActivity.EXTRA_META, from.getStringExtra(StremioPlayerActivity.EXTRA_META))
                .putExtra(StremioPlayerActivity.EXTRA_NAME, from.getStringExtra(StremioPlayerActivity.EXTRA_NAME))
                .putExtra(StremioPlayerActivity.EXTRA_POSTER, from.getStringExtra(StremioPlayerActivity.EXTRA_POSTER))
                .putExtra(StremioPlayerActivity.EXTRA_VIDEO, videoId).putExtra(StremioPlayerActivity.EXTRA_LABEL, label)
                .putExtra(StremioPlayerActivity.EXTRA_STREAM, s.toJson().toString()).putExtra(EXTRA_POSITION, positionMs)
    }

    /** Pasek: schowany, sam postęp z przesunięciem (◄► bez menu), pełny (przyciski, fokus na ⏯) – jak w odtwarzaczu Media3. */
    enum class Bar { HIDDEN, SEEK, FULL }
    var bar = Bar.HIDDEN; private set

    private val handler = Handler(Looper.getMainLooper())
    private var lib: org.videolan.libvlc.LibVLC? = null
    private var mp: org.videolan.libvlc.MediaPlayer? = null
    private lateinit var stream: StremioStream
    private val type get() = intent.getStringExtra(StremioPlayerActivity.EXTRA_TYPE).orEmpty()
    private val metaId get() = intent.getStringExtra(StremioPlayerActivity.EXTRA_META).orEmpty()
    private val videoId get() = intent.getStringExtra(StremioPlayerActivity.EXTRA_VIDEO).orEmpty()
    private val label get() = intent.getStringExtra(StremioPlayerActivity.EXTRA_LABEL).orEmpty()
    private val name get() = intent.getStringExtra(StremioPlayerActivity.EXTRA_NAME).orEmpty()
    private val v2 = ModernV2.lookOn(Prefs.stremioPlayerLook)      // (7.45) własny wygląd odtwarzacza Stremio

    private lateinit var rootView: FrameLayout
    private lateinit var video: org.videolan.libvlc.util.VLCVideoLayout
    private lateinit var subView: SubtitleView
    private lateinit var controls: LinearLayout
    private lateinit var buttonsRow: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var timeBar: androidx.media3.ui.DefaultTimeBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var seekBadge: TextView
    private lateinit var playBtn: TextView
    private lateinit var rewBtn: TextView
    private lateinit var fwdBtn: TextView
    private lateinit var nextBtn: TextView
    private lateinit var loading: ProgressBar
    private var v2Border: StubeV2Controls.ProgressBorder? = null
    private var v2Quality: TextView? = null

    private var startAtMs = -1L
    private var lastPos = 0L
    private var lastDur = 0L
    /** Ostatnia pozycja zgłoszona przez LibVLC i chwila zgłoszenia (LibVLC odświeża czas co ~300 ms – między zgłoszeniami liczymy sami). */
    private var vlcTime = 0L
    private var vlcStamp = 0L
    private var playedMs = 0L
    private var ticks = 0
    private var ended = false
    private var failed = false
    private var langApplied = false
    private var creditedKey: String? = null
    private var watchedMarked = false
    private var scaleIndex = 0
    private var seekAccum = 0L
    private var seekStamp = 0L
    private var pausedByUser = false
    /** (7.40) Czas filmu faktycznie ruszył (do tego czasu kółko ładowania zostaje); pozycja startu; ostatni postęp buforowania (%). */
    var started = false; private set
    private var startTarget = 0L
    private var firstTime = -1L
    private var bufferingPct = 0f
    /** Ponowienia pozycji przy zablokowanym starcie / zastoju i restart odtwarzacza (testy, dziennik). */
    var kicks = 0; private set
    var stallKicks = 0; private set
    private var restarted = false
    private var lastAdvanceAt = 0L
    private var lastAdvancePos = -1L
    private var lastKickAt = 0L
    private var bufferWaits = 0
    private var lastBufferTime = -1L
    /** Strażnik obrazu: ostatni licznik wyświetlonych klatek, od kiedy stoi, czy statystyki działają, tryb obrazu tego seansu. */
    private var lastShown = -1
    private var frozenSince = 0L
    private var statsWork = false
    private var lastFreezeAt = 0L
    var videoMode = VIDEO_NORMAL; private set
    var freezes = 0; private set
    private var startedAt = 0L
    private var playIcon = ""
    private var dialog: android.app.Dialog? = null
    /** (po 7.45) Okno błędu w stylu motywu (testy). */
    var failureSheet: PlayerSheet? = null; private set
    private var nextVideo: pl.iptv.tv.data.StremioVideo? = null

    // napisy z wtyczek (rysowane tutaj – jak w Media3) i wbudowane (LibVLC)
    private var addonSubs: List<StremioSubtitle> = emptyList()
    private var externalSub: StremioSubtitle? = null
    private var lines: List<StremioSubs.Line> = emptyList()
    private var subsOff = false
    private var langManual = false
    private var subDelayMs = Prefs.stremioSubDelay
    private var shownCue: String? = null
    /** Film ma polską ścieżkę dźwięku (null – ścieżki jeszcze nieznane) / wyszukiwanie napisów we wtyczkach zakończone. */
    private var polishAudioKnown: Boolean? = null
    private var addonSubsLoaded = false

    /**
     * (7.40) Lektor AI (PL) – to samo podpięcie co w odtwarzaczu Media3 ([AiNarratorLink]): czyta napisy z wtyczek rysowane przez tę
     * warstwę ([lines]), ścisza dźwięk LibVLC na czas kwestii, ukrywa napisy na ekranie.
     */
    private val narratorBridge = object : AiNarratorLink.Bridge {
        override fun positionMs(): Long = if (mp == null) lastPos else positionNow()
        override fun isPlaying(): Boolean = mp?.isPlaying == true
        override fun speed(): Float = runCatching { mp?.rate }.getOrNull() ?: 1f
        override fun setVolume(volume: Float) { runCatching { mp?.setVolume((volume * 100f).toInt().coerceIn(0, 100)) } }
        override fun polishAudio(): Boolean? = polishAudioKnown
        override fun subsManual(): Boolean = langManual
        override fun currentSub(): StremioSubtitle? = if (subsOff) null else externalSub
        override fun lines(): List<StremioSubs.Line> = this@StremioVlcPlayerActivity.lines
        override fun addonSubs(): List<StremioSubtitle> = this@StremioVlcPlayerActivity.addonSubs
        override fun addonSubsLoaded(): Boolean = this@StremioVlcPlayerActivity.addonSubsLoaded
        override fun selectSub(s: StremioSubtitle) { selectExternal(s, quiet = true) }
        override fun subDelayMs(): Long = this@StremioVlcPlayerActivity.subDelayMs.toLong()
        override fun showSubs(show: Boolean) { if (this@StremioVlcPlayerActivity::subView.isInitialized) subView.visibility = if (show) View.VISIBLE else View.INVISIBLE }
    }
    private val narrator by lazy { AiNarratorLink(this, lifecycleScope, narratorBridge) }

    val playing: Boolean get() = mp?.isPlaying == true

    override fun onCreate(savedInstanceState: Bundle?) {
        TvResolution.applyMetrics(resources); TvResolution.applyMetrics(applicationContext.resources)
        super.onCreate(savedInstanceState)
        ModernV2.forced = v2
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // jedno odtwarzanie naraz: telewizja i film STube w tle zatrzymane
        Playback.suspendForApp(); runCatching { YtEngine.stop() }
        val json = intent.getStringExtra(StremioPlayerActivity.EXTRA_STREAM)
        if (json.isNullOrBlank()) { finish(); return }
        stream = runCatching { StremioStream.fromJson(JSONObject(json)) }.getOrElse { finish(); return }
        startAtMs = savedInstanceState?.getLong(EXTRA_POSITION, -1L) ?: intent.getLongExtra(EXTRA_POSITION, -1L)
        setContentView(build())
        updatePortraitBar()
        runCatching { TvResolution.fullscreen(this, true) }
        addonSubs = StremioSubSearch.rank(stream.subtitles.filter(StremioSubSearch::usable), Prefs.stremioSubLang)
        lifecycleScope.launch { loadAddonSubs() }
        lifecycleScope.launch {
            if (type == "series") nextVideo = runCatching { StremioMetas.get(type, metaId)?.next(videoId) }.getOrNull()
            nextBtn.text = nextVideo?.let { "Następny odcinek · ${it.label.substringBefore(" – ")}" } ?: "Następny odcinek"
        }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putLong(EXTRA_POSITION, lastPos) }
    private val v2DialogHook: (androidx.appcompat.app.AlertDialog) -> Unit = { StremioV2Hud.decorate(it) }
    override fun onResume() { super.onResume(); ModernV2.forced = v2; if (v2) Ui.dialogHook = v2DialogHook }
    override fun onPause() { super.onPause(); PlayerSheet.closeAll(); ModernV2.forced = null; if (Ui.dialogHook === v2DialogHook) Ui.dialogHook = null }

    /** (7.45) Drugi wygląd odtwarzacza (Nowoczesny ↔ Nowoczesny v2) – ekran otwierany ponownie od bieżącej pozycji. */
    fun toggleLook() {
        Prefs.stremioPlayerLook = ModernV2.toggled(Prefs.stremioPlayerLook)
        saveProgress()
        releasePlayer()
        startActivity(Intent(this, StremioPlayerActivity::class.java).putExtras(intent).putExtra(EXTRA_POSITION, -1L).putExtra(StremioPlayerActivity.EXTRA_FORCE_MEDIA3, false).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION))
        finish(); overridePendingTransition(0, 0)
    }

    // ---------------- widok ----------------

    private val narrow get() = resources.configuration.screenWidthDp < 600
    private val margin get() = Ui.dp(StremioPlayerActivity.V2_MARGIN_DP)

    private fun build(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); isFocusable = true; isFocusableInTouchMode = false }
        rootView = root
        video = org.videolan.libvlc.util.VLCVideoLayout(this).apply { isFocusable = false; isClickable = false }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        subView = SubtitleView(this).apply { setApplyEmbeddedStyles(false); setApplyEmbeddedFontSizes(false) }
        root.addView(subView, FrameLayout.LayoutParams(-1, -1))
        applySubStyle()
        loading = ProgressBar(this).apply { isIndeterminate = true }
        root.addView(loading, FrameLayout.LayoutParams(Ui.dp(48), Ui.dp(48), Gravity.CENTER))
        titleView = TextView(this).apply {
            text = name + (if (label.isNotBlank()) "  ·  $label" else "")
            setTextColor(Color.WHITE); textSize = 22f; setTypeface(typeface, android.graphics.Typeface.BOLD); setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(Ui.dp(40), Ui.dp(22), Ui.dp(40), 0); maxLines = 2; visibility = View.GONE; gravity = Gravity.START
        }
        root.addView(titleView, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START))
        root.addView(buildControls(), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { if (v2) setMargins(margin, 0, margin, margin) })
        if (v2) setupV2Top(root)
        // dotyk (telefon): pojedyncze dotknięcie – pasek pokaż / schowaj, podwójne z boku – przewinięcie o 10 s
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean { setBar(if (bar == Bar.FULL) Bar.HIDDEN else Bar.FULL); return true }
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                val w = root.width.coerceAtLeast(1)
                when { e.x < w * DOUBLE_TAP_SIDE -> seekBy(-SEEK_STEP_MS); e.x > w * (1 - DOUBLE_TAP_SIDE) -> seekBy(SEEK_STEP_MS); else -> togglePlay() }
                return true
            }
        })
        root.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
        return root
    }

    private val caption: TextView by lazy {
        TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 1; alpha = 0f
            setPadding(Ui.dp(12), Ui.dp(4), Ui.dp(12), Ui.dp(4))
            background = GradientDrawable().apply { cornerRadius = Ui.dp(12).toFloat(); setColor(pl.iptv.tv.ui.theme.ObsidianViews.overlay(0xE6000000.toInt())); setStroke(Ui.dp(1), PlayerChrome.STREMIO) }
        }
    }
    private val captionBox by lazy { FrameLayout(this).apply { clipChildren = false; clipToPadding = false; addView(caption, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START)) } }

    private fun iconButton(icon: String, text: String, onClick: () -> Unit) = PlayerChrome.button(this, icon, "", onClick).apply {
        setTag(R.id.row_key, ICON_KEY)
        contentDescription = text
        val base = onFocusChangeListener
        setOnFocusChangeListener { v, has ->
            base?.onFocusChange(v, has)
            if (has) showCaption(v) else v.post { if (controls.findFocus()?.getTag(R.id.row_key) != ICON_KEY) caption.animate().alpha(0f).setDuration(110).start() }
        }
    }

    private fun showCaption(v: View) {
        caption.text = v.contentDescription
        caption.post {
            val box = IntArray(2).also { captionBox.getLocationInWindow(it) }
            val at = IntArray(2).also { v.getLocationInWindow(it) }
            caption.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED); val cw = caption.measuredWidth
            val x = at[0] - box[0] + v.width / 2 - cw / 2
            caption.translationX = x.coerceIn(0, (captionBox.width - cw).coerceAtLeast(0)).toFloat()
            caption.animate().alpha(1f).setDuration(110).start()
        }
    }

    /** Rząd przycisków albo – na wąskim ekranie – jego przewijany pojemnik (to on jest chowany przy samym pasku postępu). */
    private lateinit var rowHost: View

    private fun buildControls(): View {
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; tag = CONTROLS_TAG
            setPadding(Ui.dp(36), Ui.dp(28), Ui.dp(36), Ui.dp(18)); clipChildren = false; clipToPadding = false
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xE6000000.toInt(), 0x99000000.toInt(), 0x00000000))
            isClickable = true                                           // dotyk w panelu nie chowa paska
        }
        seekBadge = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); visibility = View.GONE
            setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(6))
            background = GradientDrawable().apply { cornerRadius = Ui.dp(18).toFloat(); setColor(pl.iptv.tv.ui.theme.ObsidianViews.overlay(0xCC000000.toInt())); setStroke(Ui.dp(2), PlayerChrome.STREMIO) }
        }
        controls.addView(seekBadge, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = Ui.dp(10) })
        fun timeText() = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; setShadowLayer(4f, 0f, 1f, Color.BLACK); text = "0:00" }
        posText = timeText(); durText = timeText().apply { text = "--:--" }
        timeBar = androidx.media3.ui.DefaultTimeBar(this).apply {
            setPlayedColor(PlayerChrome.STREMIO); setScrubberColor(PlayerChrome.STREMIO); setBufferedColor(0x66FFFFFF); setUnplayedColor(0x33FFFFFF)
            setKeyTimeIncrement(TIMEBAR_STEP_MS); isFocusable = true
            addListener(object : androidx.media3.ui.TimeBar.OnScrubListener {
                override fun onScrubStart(t: androidx.media3.ui.TimeBar, position: Long) { handler.removeCallbacks(hideBar) }
                override fun onScrubMove(t: androidx.media3.ui.TimeBar, position: Long) { posText.text = StremioUi.fmt(position) }
                override fun onScrubStop(t: androidx.media3.ui.TimeBar, position: Long, canceled: Boolean) { if (!canceled) seekTo(position); scheduleHide() }
            })
        }
        if (v2) {
            val timeRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            timeRow.addView(posText); timeRow.addView(TextView(this).apply { text = " / "; textSize = 14f; setTextColor(pl.iptv.tv.ui.theme.ObsidianGlass.TEXT2) }); timeRow.addView(durText)
            controls.addView(timeRow, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(4) })
            controls.addView(timeBar, LinearLayout.LayoutParams(-1, Ui.dp(28)))
        } else {
            val progressRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            progressRow.addView(posText)
            progressRow.addView(timeBar, LinearLayout.LayoutParams(0, Ui.dp(26), 1f).apply { marginStart = Ui.dp(12); marginEnd = Ui.dp(12) })
            progressRow.addView(durText)
            controls.addView(progressRow, LinearLayout.LayoutParams(-1, -2))
        }
        buttonsRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        fun left(icon: String, t: String, a: () -> Unit) = iconButton(icon, t) { a(); scheduleHide() }
            .also { buttonsRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(10) }) }
        rewBtn = left(PlayerIcon.REW, "Do tyłu 10 s") { seekBy(-SEEK_STEP_MS, badge = false) }
        playBtn = left(PlayerIcon.PAUSE, "Pauza") { togglePlay() }.apply { tag = "keepcolor nozoom $PLAY_TAG" }
        fwdBtn = left(PlayerIcon.FWD, "Do przodu 10 s") { seekBy(SEEK_STEP_MS, badge = false) }
        nextBtn = PlayerChrome.button(this, PlayerIcon.NEXT, "Następny odcinek") { playNext() }.apply { visibility = View.GONE }
        buttonsRow.addView(nextBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(6) })
        val spacer = View(this); buttonsRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        topBar = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        fun btn(icon: String, t: String, a: () -> Unit) = iconButton(icon, t) { a(); scheduleHide() }
            .also { topBar.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(10) }) }
        // kolejność jak w odtwarzaczu Media3: Audio, Napisy, Opóźnienie, Styl, Obraz; na końcu przejście do Media3
        // (Po 7.43) „Inne źródła” przed dźwiękiem – jak w odtwarzaczu Media3
        btn(PlayerIcon.PLUG, StremioSourceSwitch.TITLE) { otherSources() }
        btn(PlayerIcon.AUDIO, "Ścieżka dźwięku") { audioMenu() }
        btn(PlayerIcon.CC, "Napisy") { subtitlesMenu() }
        btn(PlayerIcon.DELAY, "Opóźnienie napisów") { delayMenu() }
        btn(PlayerIcon.STYLE, "Styl napisów") { styleMenu() }
        btn(PlayerIcon.ASPECT, "Dopasowanie obrazu") { pictureMenu() }
        btn(PlayerIcon.SETTINGS, "Odtwórz w Media3 (Cast, okno, inne odcinki)") { openInMedia3() }
        buttonsRow.addView(topBar)
        controls.addView(captionBox, LinearLayout.LayoutParams(-1, Ui.dp(30)).apply { topMargin = Ui.dp(6) })
        if (narrow) {
            // wąski ekran: rząd przycisków przewijany w poziomie (kolejność bez zmian, nic nie wychodzi poza ekran)
            spacer.visibility = View.GONE
            rowHost = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; clipChildren = false; clipToPadding = false; addView(buttonsRow) }
        } else rowHost = buttonsRow
        controls.addView(rowHost, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(2) })
        if (v2) styleV2Controls()
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(controls) { _, ins ->
            navBottom = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom; placeControls(); ins
        }
        return controls
    }

    /** (v2) Szklany panel z postępem na obramowaniu, kapsuły ikon, ⏯ – niebieskie kółko (jak [StremioPlayerActivity]). */
    private fun styleV2Controls() {
        val G = pl.iptv.tv.ui.theme.ObsidianGlass; val low = DevicePerformanceProfile.uiLow
        controls.background = StubeV2Controls.ProgressBorder().also { v2Border = it }
        controls.setPadding(Ui.dp(18), Ui.dp(8), Ui.dp(18), Ui.dp(8))
        (timeBar.layoutParams as? LinearLayout.LayoutParams)?.let { it.height = Ui.dp(20); timeBar.layoutParams = it }
        (captionBox.layoutParams as? LinearLayout.LayoutParams)?.let { it.height = Ui.dp(24); it.topMargin = Ui.dp(2); captionBox.layoutParams = it }
        caption.textSize = 13f; caption.setPadding(Ui.dp(10), Ui.dp(2), Ui.dp(10), Ui.dp(2))
        val icons = (0 until topBar.childCount).map { topBar.getChildAt(it) }
        for (b in listOf<View>(rewBtn, playBtn, fwdBtn) + icons) (b as? TextView)?.let { t -> val pd = Ui.dp(if (t === playBtn) 10 else 8); t.setPadding(pd, pd, pd, pd); t.minWidth = 0; t.minHeight = 0 }
        timeBar.setPlayedColor(G.FOCUS_RING); timeBar.setScrubberColor(G.FOCUS_RING)
        timeBar.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), G.focus(12, low)); addState(intArrayOf(), android.graphics.drawable.ColorDrawable(0)) }
        for (b in listOf<View>(rewBtn, fwdBtn) + icons) b.background = G.pillTab(60, low)
        playBtn.background = G.button(true, 60, low)
        nextBtn.background = G.pillTab(40, low)
        seekBadge.background = G.glassDialog(16, G.OVERLAY_FILL); caption.background = G.glassDialog(12, G.OVERLAY_FILL)
    }

    /** (v2) Górne pigułki: tytuł z lewej (na telefonie z ◄), jakość obrazu z prawej; wskaźnik przewijania nad panelem. */
    private fun setupV2Top(root: FrameLayout) {
        val G = pl.iptv.tv.ui.theme.ObsidianGlass
        titleView.apply {
            background = G.glassDialog(16, StremioPlayerActivity.TITLE_FILL); setShadowLayer(0f, 0f, 0f, 0); textSize = 15f
            setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(6)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
            maxWidth = (resources.displayMetrics.widthPixels * 0.5f).toInt()
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(margin, margin, 0, 0) }
            if (!Tutorial.isTv(this@StremioVlcPlayerActivity)) {
                setCompoundDrawables(PlayerIcon(PlayerIcon.BACK, android.content.res.ColorStateList.valueOf(Color.WHITE)).apply { setBounds(0, 0, Ui.dp(18), Ui.dp(18)) }, null, null, null)
                compoundDrawablePadding = Ui.dp(10); isClickable = true; setOnClickListener { finish() }
            }
        }
        v2Quality = TextView(this).apply {
            textSize = 13f; setTextColor(Color.WHITE); setTypeface(typeface, android.graphics.Typeface.BOLD); visibility = View.GONE; isFocusable = false
            setPadding(Ui.dp(12), Ui.dp(5), Ui.dp(12), Ui.dp(5)); background = G.glassDialog(16, StremioPlayerActivity.TITLE_FILL); tag = StremioPlayerActivity.V2_QUALITY_TAG
        }
        root.addView(v2Quality, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, margin, margin, 0) })
        (seekBadge.parent as? android.view.ViewGroup)?.removeView(seekBadge)
        seekBadge.textSize = 15f; seekBadge.setPadding(Ui.dp(14), Ui.dp(5), Ui.dp(16), Ui.dp(5)); seekBadge.compoundDrawablePadding = Ui.dp(8)
        root.addView(seekBadge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(StremioPlayerActivity.V2_MARGIN_DP + 72) })
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(titleView) { v, ins ->
            val t = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout()).top
            for (x in listOfNotNull(v, v2Quality)) (x.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> val m = margin + t; if (lp.topMargin != m) { lp.topMargin = m; x.layoutParams = lp } }
            ins
        }
    }

    private fun syncV2Top() {
        val q = v2Quality ?: return
        q.visibility = if (titleView.visibility == View.VISIBLE && q.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    // ---------------- telefon pionowo: pasek ikon w strefie kciuka (jak w odtwarzaczu Media3) ----------------

    private var navBottom = 0
    private var portraitBar: LinearLayout? = null
    private var portraitBarH = 0
    private val portraitNow get() = portraitBar?.visibility == View.VISIBLE

    /** Dolny odstęp panelu: nad pionowym paskiem ikon albo nad paskiem nawigacji systemu (v2 – dodatkowo margines pływającego panelu). */
    private fun placeControls() {
        if (!::controls.isInitialized) return
        val base = if (portraitNow) portraitBarH else navBottom
        (controls.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val m = if (v2) base + (if (portraitNow) Ui.dp(6) else margin) else if (portraitNow) base else 0
            if (lp.bottomMargin != m) { lp.bottomMargin = m; controls.layoutParams = lp }
        }
        if (!v2) controls.setPadding(controls.paddingLeft, controls.paddingTop, controls.paddingRight, Ui.dp(18) + (if (portraitNow) 0 else navBottom))
    }

    /**
     * Pion telefonu: ikony funkcji (Audio, Napisy, Obraz, Media3, Obróć) w dolnym pasku [PortraitPlayerUi] – tym samym co w
     * odtwarzaczu Media3 i Live TV (motyw v1 / v2 z palety paska); w panelu zostają czas, pasek postępu i ⏪ ⏯ ⏩ na środku.
     * Poziomo / TV – ikony z prawej strony panelu, jak dotąd. Wywoływane po zbudowaniu widoku i po każdym obrocie.
     */
    private fun updatePortraitBar() {
        val show = PortraitPlayerUi.active(this)
        if (show && portraitBar == null) portraitBar = PortraitPlayerUi.attachBar(this, rootView, listOf(
            PortraitPlayerUi.Icon("audio", PlayerIcon.AUDIO, "Audio") { audioMenu() },
            PortraitPlayerUi.Icon("tracks", PlayerIcon.CC, "Napisy") { subtitlesMenu() },
            PortraitPlayerUi.Icon("delay", PlayerIcon.DELAY, "Opóźnienie") { delayMenu() },
            PortraitPlayerUi.Icon("aspect", PlayerIcon.ASPECT, "Obraz") { pictureMenu() },
            PortraitPlayerUi.Icon("media3", PlayerIcon.SETTINGS, "Media3") { openInMedia3() },
            PortraitPlayerUi.Icon("rotate", PlayerIcon.ROTATE, "Obróć") { PortraitPlayerUi.rotateToLandscape(this) },
        )) { h -> portraitBarH = h; placeControls() }
        portraitBar?.visibility = if (show) View.VISIBLE else View.GONE
        topBar.visibility = if (show) View.GONE else View.VISIBLE
        captionBox.layoutParams = captionBox.layoutParams.apply { height = if (show) 0 else Ui.dp(if (v2) 24 else 30) }
        buttonsRow.gravity = if (show) Gravity.CENTER else Gravity.CENTER_VERTICAL
        (rowHost as? android.widget.HorizontalScrollView)?.isFillViewport = show
        placeControls()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rootView.isInitialized) { updatePortraitBar(); rootView.post { applyScale() } }
    }

    // ---------------- pasek: stany ----------------


    private val hideBar = Runnable { if (dialog?.isShowing != true) setBar(Bar.HIDDEN) }

    fun setBar(m: Bar) {
        handler.removeCallbacks(hideBar)
        val was = bar; bar = m
        if (m == Bar.HIDDEN) {
            seekAccum = 0
            seekBadge.visibility = View.GONE
            if (controls.findFocus() != null) rootView.requestFocus()
            controls.animate().alpha(0f).setDuration(220).withEndAction { if (bar == Bar.HIDDEN) controls.visibility = View.GONE }.start()
            titleView.visibility = View.GONE; syncV2Top()
            return
        }
        controls.animate().cancel(); controls.alpha = 1f; controls.visibility = View.VISIBLE
        rowHost.visibility = if (m == Bar.FULL) View.VISIBLE else View.GONE
        captionBox.visibility = rowHost.visibility
        seekBadge.visibility = if (m == Bar.SEEK) View.VISIBLE else View.GONE
        titleView.visibility = if (m == Bar.FULL) View.VISIBLE else View.GONE; syncV2Top()
        if (m == Bar.SEEK && controls.findFocus() != null) rootView.requestFocus()
        if (m == Bar.FULL) { updateControls(); updateNextVisibility(); if (was != Bar.FULL) playBtn.requestFocus() }
        scheduleHide()
    }

    /** Pasek chowa się sam: po serii ◄► po 1,5 s, pełny – po 5 s (w pauzie zostaje). */
    private fun scheduleHide() {
        handler.removeCallbacks(hideBar)
        when (bar) {
            Bar.SEEK -> handler.postDelayed(hideBar, SEEK_BAR_MS)
            Bar.FULL -> if (!pausedByUser) handler.postDelayed(hideBar, FULL_BAR_MS)
            Bar.HIDDEN -> {}
        }
    }

    private fun firstIcon(): View? = (0 until topBar.childCount).map { topBar.getChildAt(it) }.firstOrNull { it.visibility == View.VISIBLE && it.isFocusable }

    private fun updateControls(position: Long = -1) {
        val pos = if (position >= 0) position else lastPos; val dur = lastDur
        timeBar.setDuration(dur); timeBar.setPosition(pos)
        posText.text = StremioUi.fmt(pos); durText.text = if (dur > 0) StremioUi.fmt(dur) else "--:--"
        v2Border?.progress = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
        val icon = if (pausedByUser) PlayerIcon.PLAY else PlayerIcon.PAUSE
        if (playIcon != icon) {
            playIcon = icon
            playBtn.setCompoundDrawables(PlayerIcon(icon, PlayerChrome.colors()).apply { setBounds(0, 0, Ui.dp(20), Ui.dp(20)) }, null, null, null)
            playBtn.contentDescription = if (icon == PlayerIcon.PAUSE) "Pauza" else "Odtwórz"
            if (playBtn.isFocused) showCaption(playBtn)
        }
    }

    private fun updateNextVisibility() {
        val due = nextVideo != null && lastDur > 0 && lastPos >= lastDur * pl.iptv.tv.data.StremioResume.NEXT_FRACTION
        nextBtn.visibility = if (due) View.VISIBLE else View.GONE
    }

    // ---------------- odtwarzacz ----------------

    override fun onStart() {
        super.onStart()
        if (mp == null && !ended && !failed && !isFinishing && ::stream.isInitialized) lifecycleScope.launch {
            val at = if (startAtMs >= 0) startAtMs else runCatching { StremioStore.progressOf(metaId) }.getOrNull()
                ?.takeIf { it.videoId == videoId && it.positionMs > 10_000 && !it.finished }?.positionMs ?: 0L
            if (mp == null && !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                if (startAtMs < 0 && at > 0) I18n.makeToast(this@StremioVlcPlayerActivity, "Wznowiono od ${StremioUi.fmt(at)}", Toast.LENGTH_SHORT).show()
                startPlayer(at)
            }
        }
    }

    private fun header(key: String) = stream.headers.entries.firstOrNull { it.key.equals(key, true) }?.value

    private fun startPlayer(atMs: Long) {
        subDelayMs = pl.iptv.tv.data.StremioSubDelay.load(delayKey())      // (7.40) przesunięcie zapamiętane dla tego filmu / odcinka
        try {
            startedAt = android.os.SystemClock.uptimeMillis()
            val l = library(applicationContext).also { lib = it }      // (7.40) wspólny silnik – bez tworzenia od nowa przy każdym filmie
            val p = org.videolan.libvlc.MediaPlayer(l).also { mp = it }
            p.attachViews(video, null, true, false)
            p.setEventListener { e -> onEvent(p, e) }
            val m = org.videolan.libvlc.Media(l, Uri.parse(stream.url))
            // (7.40) tryb bezpieczny obrazu (po zamrożeniach): większy bufor i bez odrzucania spóźnionych klatek
            m.addOption(":network-caching=${if (videoMode >= VIDEO_SAFE) SAFE_CACHING_MS else CACHING_MS}"); m.addOption(":http-reconnect")
            if (videoMode >= VIDEO_SAFE) { m.addOption(":no-drop-late-frames"); m.addOption(":no-skip-frames") }
            // (7.40) większy zapas pobierania z wyprzedzeniem (opcja źródła – nieznana w danej wersji biblioteki jest pomijana)
            val ram = runCatching { android.app.ActivityManager.MemoryInfo().also { (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it) }.totalMem }.getOrDefault(0L)
            m.addOption(":prefetch-buffer-size=${prefetchKb(ram)}")
            (header("User-Agent") ?: pl.iptv.tv.data.Repository.userAgent).takeIf { it.isNotBlank() }?.let { m.addOption(":http-user-agent=$it") }
            header("Referer")?.let { m.addOption(":http-referrer=$it") }
            if (atMs > 0) m.addOption(":start-time=${atMs / 1000}")
            m.setHWDecoderEnabled(videoMode < VIDEO_SOFTWARE, false)
            p.media = m; m.release()
            lastPos = atMs; vlcTime = atMs; vlcStamp = 0; langApplied = false; ended = false; pausedByUser = false
            started = false; startTarget = atMs; firstTime = -1; bufferingPct = 0f; kicks = 0; bufferWaits = 0
            lastShown = -1; frozenSince = 0L; statsWork = false
            handler.removeCallbacks(startWatch)
            loading.visibility = View.VISIBLE
            p.play()
            applyScale()
            if (subDelayMs != 0) runCatching { p.setSpuDelay(subDelayMs * 1000L) }
            handler.removeCallbacks(tick); handler.postDelayed(tick, TICK_MS)
            setBar(Bar.FULL)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "LibVLC niedostępny: ${t.javaClass.simpleName}: ${t.message}")
            releasePlayer()
            showFailure("Silnik LibVLC nie uruchomił się na tym urządzeniu (${t.message ?: t.javaClass.simpleName})")
        }
    }

    private fun onEvent(p: org.videolan.libvlc.MediaPlayer, e: org.videolan.libvlc.MediaPlayer.Event) {
        if (mp !== p || isFinishing) return
        when (e.type) {
            org.videolan.libvlc.MediaPlayer.Event.Playing -> {
                if (startedAt > 0) android.util.Log.i(TAG, "stan „odtwarzanie” po ${android.os.SystemClock.uptimeMillis() - startedAt} ms")
                // (7.40) kółko ładowania zostaje, dopóki czas filmu faktycznie nie ruszy ([markStarted]) – „odtwarzanie” LibVLC zgłasza
                // przed pierwszą klatką; gdyby start utknął, strażnik ponawia pozycję (to, co pomagało ręcznie: pauza, przewinięcie, start)
                pausedByUser = false; updateControls(); syncLoading()
                if (!started) { handler.removeCallbacks(startWatch); handler.postDelayed(startWatch, START_KICK_MS) }
                handler.removeCallbacks(langRun); handler.postDelayed(langRun, 1200); scheduleHide(); updateQuality()
            }
            org.videolan.libvlc.MediaPlayer.Event.Paused -> { updateControls(); handler.removeCallbacks(hideBar); syncLoading() }
            org.videolan.libvlc.MediaPlayer.Event.Buffering -> { bufferingPct = e.buffering; syncLoading() }
            org.videolan.libvlc.MediaPlayer.Event.TimeChanged -> if (!seeking()) {
                vlcTime = e.timeChanged; vlcStamp = android.os.SystemClock.uptimeMillis()
                if (!started) { if (firstTime < 0) firstTime = e.timeChanged else if (e.timeChanged - firstTime >= STARTED_AFTER_MS) markStarted() }
            }
            org.videolan.libvlc.MediaPlayer.Event.LengthChanged -> { lastDur = p.length.coerceAtLeast(0); if (bar != Bar.HIDDEN) updateControls() }
            org.videolan.libvlc.MediaPlayer.Event.Vout -> updateQuality()
            org.videolan.libvlc.MediaPlayer.Event.ESAdded -> if (!langApplied) { handler.removeCallbacks(langRun); handler.postDelayed(langRun, 800) }
            org.videolan.libvlc.MediaPlayer.Event.EndReached -> onEnded()
            org.videolan.libvlc.MediaPlayer.Event.EncounteredError -> { failed = true; saveProgress(); releasePlayer(); showFailure("LibVLC nie odtworzył tego źródła") }
        }
    }

    /** Kółko ładowania: widoczne przed faktycznym startem i przy każdym buforowaniu (także w trakcie oglądania); w pauzie użytkownika – nie. */
    private fun syncLoading() {
        val show = mp != null && !pausedByUser && (!started || bufferingPct < 100f)
        val v = if (show) View.VISIBLE else View.GONE
        if (loading.visibility != v) loading.visibility = v
    }

    /** Czas filmu ruszył: obraz i dźwięk idą – koniec ładowania i strażnika startu. */
    private fun markStarted() {
        if (started) return
        started = true
        handler.removeCallbacks(startWatch)
        if (startedAt > 0) { android.util.Log.i(TAG, "film ruszył po ${android.os.SystemClock.uptimeMillis() - startedAt} ms (ponowienia: $kicks)"); startedAt = 0 }
        lastAdvanceAt = android.os.SystemClock.uptimeMillis(); lastAdvancePos = -1
        syncLoading()
    }

    /**
     * (7.40) Strażnik startu: LibVLC zgłosił „odtwarzanie”, a czas filmu stoi (czarny ekran po zniknięciu kółka) – ponowienie bieżącej
     * pozycji (najwyżej [START_KICKS] razy), a gdy to nie pomoże – jeden restart odtwarzacza od tej samej pozycji. Trwające
     * buforowanie (wolne łącze) nie jest przerywane – strażnik czeka.
     */
    private val startWatch = object : Runnable {
        override fun run() {
            val p = mp ?: return
            if (started || isFinishing) return
            // trwa buforowanie (wolne łącze) – czekamy, ale nie bez końca (brak zgłoszenia końca buforowania nie blokuje ratunku)
            if (pausedByUser || (bufferingPct < 100f && ++bufferWaits <= 3)) { handler.postDelayed(this, START_KICK_MS); return }
            val at = maxOf(lastPos, startTarget)
            if (kicks < START_KICKS) {
                kicks++
                android.util.Log.w(TAG, "start stoi – ponowienie pozycji ($kicks)")
                firstTime = -1
                runCatching { if (!p.isPlaying) p.play(); p.time = at }
                handler.postDelayed(this, START_KICK_MS + 1_500)
            } else if (!restarted) {
                restarted = true
                android.util.Log.w(TAG, "start stoi – restart odtwarzacza")
                releasePlayer(); startPlayer(at)
            }
        }
    }

    /** Strażnik zastoju w trakcie oglądania (z zegara): odtwarzanie „trwa”, nic się nie buforuje, a czas stoi – ponowienie pozycji. */
    private fun watchStall(p: org.videolan.libvlc.MediaPlayer) {
        val now = android.os.SystemClock.uptimeMillis()
        // czas filmu właśnie postępuje, a koniec buforowania nie został zgłoszony – kółko nie zostaje na obrazie
        if (started && bufferingPct < 100f && p.isPlaying && !seeking() && vlcStamp > 0 && now - vlcStamp < 600 && vlcTime != lastBufferTime) {
            if (lastBufferTime >= 0 && vlcTime > lastBufferTime) { bufferingPct = 100f; syncLoading() }
        }
        lastBufferTime = vlcTime
        if (!started || pausedByUser || !p.isPlaying || bufferingPct < 100f || seeking()) { lastAdvanceAt = now; lastAdvancePos = lastPos; return }
        if (lastPos != lastAdvancePos) { lastAdvancePos = lastPos; lastAdvanceAt = now; return }
        if (now - lastAdvanceAt > STALL_MS && now - lastKickAt > STALL_COOLDOWN_MS) {
            lastKickAt = now; lastAdvanceAt = now; stallKicks++
            android.util.Log.w(TAG, "odtwarzanie stoi – ponowienie pozycji")
            runCatching { p.time = lastPos }
        }
    }

    /**
     * (7.40) Strażnik zamrożonego obrazu (co sekundę, ze statystyk LibVLC): dźwięk i czas filmu idą, a licznik wyświetlonych klatek
     * stoi dłużej niż [FREEZE_MS] – typowe dla dekodera sprzętowego, który odrzuca spóźnione klatki. Kolejno ([nextVideoMode]):
     * odświeżenie bieżącej pozycji (opróżnia dekoder), restart od tej pozycji w trybie bezpiecznym (większy bufor, bez odrzucania
     * spóźnionych klatek), restart z dekoderem programowym. Bez statystyk (licznik nigdy nie ruszył) strażnik nic nie robi.
     */
    private fun watchVideo(p: org.videolan.libvlc.MediaPlayer) {
        val now = android.os.SystemClock.uptimeMillis()
        val timeMoves = vlcStamp > 0 && now - vlcStamp < 1_000
        if (!started || pausedByUser || !p.isPlaying || bufferingPct < 100f || seeking() || !timeMoves || runCatching { p.videoTracksCount > 0 && p.videoTrack >= 0 }.getOrDefault(false).not()) {
            frozenSince = 0L; return
        }
        val st = runCatching { val m = p.media; val s = m?.stats; m?.release(); s }.getOrNull() ?: return
        val shown = st.displayedPictures
        if (shown > 0) statsWork = true
        if (shown != lastShown) { lastShown = shown; frozenSince = now; return }
        if (!statsWork) return
        if (frozenSince == 0L) { frozenSince = now; return }
        if (now - frozenSince < FREEZE_MS) return
        frozenSince = now; freezes++
        android.util.Log.w(TAG, "obraz stoi przy grającym dźwięku (klatki: $shown, odrzucone: ${st.lostPictures}, tryb: $videoMode, zdarzenie: $freezes)")
        val recent = now - lastFreezeAt < FREEZE_REPEAT_MS
        lastFreezeAt = now
        if (!recent) { runCatching { p.time = lastPos }; return }           // pierwsze zamrożenie: samo odświeżenie pozycji
        val next = nextVideoMode(videoMode)
        if (next == videoMode) { runCatching { p.time = lastPos }; return }
        videoMode = next
        I18n.makeToast(this, if (next == VIDEO_SOFTWARE) "LibVLC: obraz stawał – dekoder programowy" else "LibVLC: obraz stawał – tryb bezpieczny obrazu", Toast.LENGTH_LONG).show()
        val at = lastPos
        releasePlayer(); startPlayer(at)
    }

    /** (v2) Pigułka jakości z rozmiaru obrazu („4K”, „1080p”) – te same klasy co w odtwarzaczu Media3. */
    private fun updateQuality() {
        val q = v2Quality ?: return
        val t = runCatching { mp?.currentVideoTrack }.getOrNull() ?: return
        if (t.width <= 0 || t.height <= 0) return
        val text = StremioV2Hud.quality(androidx.media3.common.Format.Builder().setWidth(t.width).setHeight(t.height).build())
        if (q.text.toString() != text) { q.text = text; syncV2Top() }
    }

    /** Bieżąca pozycja: ostatni czas z LibVLC + czas, który upłynął od zgłoszenia (płynny pasek i napisy co 100 ms). */
    private fun positionNow(): Long {
        val p = mp ?: return lastPos
        if (seeking()) return lastPos
        if (vlcStamp == 0L) return p.time.takeIf { it > 0 } ?: lastPos
        val extra = if (p.isPlaying) (android.os.SystemClock.uptimeMillis() - vlcStamp).coerceIn(0, 1000) else 0
        return vlcTime + extra
    }

    fun togglePlay() {
        val p = mp ?: return
        if (p.isPlaying) { pausedByUser = true; p.pause() } else { pausedByUser = false; p.play() }
        updateControls()
        if (bar == Bar.HIDDEN) setBar(Bar.SEEK) else scheduleHide()
    }

    private fun seekTo(ms: Long) {
        val p = mp ?: return
        val t = if (lastDur > 0) ms.coerceIn(0, (lastDur - 1_000).coerceAtLeast(0)) else ms.coerceAtLeast(0)
        runCatching { p.time = t }
        lastPos = t; vlcTime = t; vlcStamp = 0; seekStamp = android.os.SystemClock.uptimeMillis()
        shownCue = null
    }
    /** LibVLC przez chwilę po przewinięciu zgłasza jeszcze starą pozycję – seria ◄ ► liczy od docelowej. */
    private fun seeking() = android.os.SystemClock.uptimeMillis() - seekStamp < 1200

    /** Przewinięcie o [delta]; [badge] – wskaźnik serii (◄► bez menu) z łączną wartością. */
    fun seekBy(delta: Long, badge: Boolean = true) {
        if (mp == null) return
        seekTo(positionNow() + delta)
        if (badge) {
            seekAccum += delta
            val abs = kotlin.math.abs(seekAccum)
            val txt = if (abs >= 60_000) "${abs / 60_000} min ${(abs % 60_000) / 1000} s".replace(" 0 s", "") else "${abs / 1000} s"
            // (7.40) ikona przewijania rysowana w kolorze motywu w obu motywach (bez emoji)
            seekBadge.text = (if (seekAccum < 0) "−" else "+") + txt
            PlayerChrome.badgeIcon(seekBadge, if (seekAccum < 0) PlayerIcon.REW else PlayerIcon.FWD)
            if (bar != Bar.FULL) setBar(Bar.SEEK) else scheduleHide()
        }
        updateControls(lastPos)
    }

    private val tick = object : Runnable {
        override fun run() {
            val p = mp ?: return
            lastPos = positionNow()
            p.length.takeIf { it > 0 }?.let { lastDur = it }
            watchStall(p)
            // restart odtwarzacza przez strażnika obrazu uruchamia własny zegar – ten kończy pracę
            if (ticks % 10 == 0) { watchVideo(p); if (mp !== p) return }
            if (p.isPlaying) {
                playedMs += TICK_MS
                if (loading.visibility == View.VISIBLE) loading.visibility = View.GONE
                if (playedMs >= StremioStore.WATCHED_AFTER_MS) markWatched()
            }
            // napisy z wtyczki: ta sama warstwa i opóźnienie co w odtwarzaczu Media3
            if (externalSub != null && !subsOff) {
                val cue = StremioSubs.at(lines, lastPos, subDelayMs.toLong())
                if (cue != shownCue) { shownCue = cue; subView.setCues(cue?.let { listOf(Cue.Builder().setText(it).build()) } ?: emptyList()) }
            }
            if (bar != Bar.HIDDEN) { updateControls(); if (bar == Bar.FULL && ticks % 10 == 0) updateNextVisibility() }
            if (ticks % 5 == 0) narrator.sync()                  // (7.40) Lektor AI – stan co 0,5 s
            if (++ticks % SAVE_EVERY_TICKS == 0) saveProgress()
            handler.postDelayed(this, TICK_MS)
        }
    }

    // ---------------- klawisze ----------------

    private var okDown = false
    private var okLong = false
    private var backHid = false
    private val holdOk = Runnable { if (okDown && !okLong && !isFinishing) { okLong = true; optionsMenu() } }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (GlobalKeyDispatcher.dispatch(this, e)) return true      // (po 7.46) przypisania klawiszy w całej aplikacji
        val full = bar == Bar.FULL
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (e.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT && e.repeatCount == 0 && nextVideo != null) { playNext(); return true }
            if (full) scheduleHide()
            when (e.keyCode) {
                KeyEvent.KEYCODE_MENU -> { optionsMenu(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { togglePlay(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { pausedByUser = false; mp?.play(); updateControls(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { pausedByUser = true; mp?.pause(); updateControls(); return true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { finish(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(SEEK_STEP_MS); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-SEEK_STEP_MS); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (!full) {
                    seekBy(if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -SEEK_STEP_MS else SEEK_STEP_MS); return true
                }
                // krótkie OK (po puszczeniu) – pasek z fokusem na ⏯; przytrzymanie – menu opcji
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (!full) {
                    if (e.repeatCount == 0) { okDown = true; okLong = false; handler.removeCallbacks(holdOk); handler.postDelayed(holdOk, PlayerActivity.HOLD_OK_MS) }
                    else if (okDown && !okLong) { handler.removeCallbacks(holdOk); holdOk.run() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> if (!full) { setBar(Bar.FULL); firstIcon()?.requestFocus(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (!full) { setBar(Bar.FULL); return true }
                KeyEvent.KEYCODE_BACK -> if (bar != Bar.HIDDEN) { setBar(Bar.HIDDEN); backHid = true; return true }
            }
        }
        if (e.action == KeyEvent.ACTION_UP && okDown && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            okDown = false; handler.removeCallbacks(holdOk)
            if (!okLong) setBar(Bar.FULL)
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP && backHid) { backHid = false; return true }
        return super.dispatchKeyEvent(e)
    }

    // ---------------- menu: opcje, dźwięk, napisy, obraz ----------------

    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        handler.removeCallbacks(hideBar)
        dialog?.dismiss()
        val d = Ui.dialog(this).setTitle(title).setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .setNegativeButton("Anuluj", null).show()
        dialog = d
        d.setOnDismissListener { if (dialog === d) dialog = null; scheduleHide() }
    }

    /** (po 7.45) Okna odtwarzacza w stylu motywu ([PlayerSheet]) – te same co w odtwarzaczu Media3. */
    private fun sheet(title: String, icon: String, content: PlayerSheet.Builder.() -> Unit, focus: String? = null): PlayerSheet {
        handler.removeCallbacks(hideBar); dialog?.dismiss()
        return PlayerSheet(this, title, icon, content = content).show(focus)
    }

    private fun optionsMenu() { sheet("Opcje", PlayerIcon.SETTINGS, {
        row("subs", "Napisy", PlayerIcon.CC) { subtitlesMenu() }
        row("audio", "Ścieżka dźwięku", PlayerIcon.AUDIO) { audioMenu() }
        row("narrator", narrator.label(), PlayerIcon.MIC) { narrator.menu() }
        row("picture", "Dopasowanie obrazu", PlayerIcon.ASPECT, value = SCALES.getOrElse(scaleIndex) { "" }) { pictureMenu() }
        row("sources", "Inne źródła", PlayerIcon.PLUG) { otherSources() }
        if (nextVideo != null) row("next", "Następny odcinek", PlayerIcon.NEXT) { playNext() }
        row("look", ModernV2.LOOK_VIDEO, PlayerIcon.STYLE, value = ModernV2.lookName(Prefs.stremioPlayerLook)) { toggleLook() }
        row("media3", "Odtwórz w Media3 (Cast, okno, kolory obrazu)", PlayerIcon.TVSET) { openInMedia3() }
    }) }

    private fun usDelayLabel(us: Long) = String.format(java.util.Locale.US, "%+.2f s", us / 1_000_000f)

    private fun audioMenu() {
        val p = mp ?: return
        sheet("Ścieżka dźwięku", PlayerIcon.AUDIO, {
            val cur = p.audioTrack
            val tracks = p.audioTracks.orEmpty().filter { it.id >= 0 }
            tracks.forEach { t -> row("a${t.id}", t.name ?: "Ścieżka ${t.id}", PlayerIcon.AUDIO, selected = t.id == cur) { mp?.setAudioTrack(t.id) } }
            if (tracks.isEmpty()) note("Brak ścieżek dźwięku do wyboru")
            slider("adelay", "Opóźnienie dźwięku", PlayerIcon.DELAY, -5000, 5000, 50, (p.audioDelay / 1000L).toInt(), { usDelayLabel(it * 1000L) }) { ms -> mp?.setAudioDelay(ms * 1000L) }
            row("narrator", narrator.label(), PlayerIcon.MIC) { narrator.menu() }
        })
    }

    private class SubEntry(val label: String, val selected: Boolean, val offer: Boolean = false, val action: () -> Unit)
    private var subsExpanded = false

    private fun subOff(): SubEntry {
        val cur = if (externalSub != null || subsOff) -1 else (mp?.spuTrack ?: -1)
        return SubEntry("Wyłączone", subsOff || (externalSub == null && cur < 0)) { langManual = true; subsOff = true; clearExternal(); mp?.setSpuTrack(-1) }
    }

    /** (po 7.45) Kolejność jak w Media3 ([pl.iptv.tv.data.StremioSubLayout]); tłumaczenie napisów wbudowanych otwiera film w Media3. */
    private fun subLayout(): pl.iptv.tv.data.StremioSubLayout.Result<SubEntry> {
        val L = pl.iptv.tv.data.StremioSubLayout; val T = pl.iptv.tv.data.SubTranslate
        val p = mp ?: return pl.iptv.tv.data.StremioSubLayout.Result(emptyList(), emptyList())
        val cur = if (externalSub != null || subsOff) -1 else p.spuTrack
        val embedded = p.spuTracks.orEmpty().filter { it.id >= 0 }
        fun pol(name: String?) = StremioDecoders.isPolish(null, name)
        fun eng(name: String?) = !pol(name) && StremioDecoders.isEnglish(null, name)
        val addons = StremioSubSearch.rank(addonSubs, Prefs.stremioSubLang, reserved = T.MAX_OFFERS).filterNot { T.isTranslated(it) }
        fun polish(s: StremioSubtitle) = StremioDecoders.isPolishSubtitle(s.lang)
        fun english(s: StremioSubtitle) = !polish(s) && StremioDecoders.isEnglishSubtitle(s.lang)
        val (embOffers, addonOffers) = if (Prefs.stremioSubTranslate) L.offers(embedded.count { eng(it.name) }, addons.count { english(it) }) else 0 to 0
        val slots = ArrayList<pl.iptv.tv.data.StremioSubLayout.Slot<SubEntry>>()
        var eo = 0
        embedded.forEach { t ->
            val offer = if (eng(t.name) && eo < embOffers) { eo++; SubEntry(T.OFFER_IN_MEDIA3, false, offer = true) { openInMedia3() } } else null
            slots += pl.iptv.tv.data.StremioSubLayout.Slot(SubEntry("Wbudowane: " + (t.name ?: "ścieżka ${t.id}"), t.id == cur) { langManual = true; subsOff = false; clearExternal(); mp?.setSpuTrack(t.id) },
                pol(t.name), eng(t.name), true, offer)
        }
        val seen = HashMap<String, Int>(); var ao = 0
        addons.forEach { s ->
            val k = s.lang.lowercase() + "|" + s.addon; val no = (seen[k] ?: 0) + 1; seen[k] = no
            val offer = if (english(s) && ao < addonOffers) { ao++; T.offer(s).let { o -> SubEntry(T.OFFER_LABEL, externalSub?.url == o.url, offer = true) { langManual = true; selectExternal(o) } } } else null
            slots += pl.iptv.tv.data.StremioSubLayout.Slot(SubEntry("${StremioSubs.langName(s.lang)}${if (no > 1) " ($no)" else ""}  ·  ${s.addon}", externalSub?.url == s.url) { langManual = true; selectExternal(s) },
                polish(s), english(s), false, offer)
        }
        return L.arrange(slots)
    }

    private fun subtitlesMenu(focus: String? = null) {
        if (mp == null) return
        if (focus == null) subsExpanded = subLayout().rest.any { it.selected }
        val P = StremioPlayerActivity
        sheet("Napisy", PlayerIcon.CC, {
            val lay = subLayout()
            lay.top.forEachIndexed { i, e -> row("t$i", e.label.trim(), if (e.offer) null else PlayerIcon.CC, selected = e.selected, indent = e.offer) { e.action() } }
            val off = subOff()
            row("off", off.label, PlayerIcon.CLOSE, selected = off.selected) { off.action() }
            if (lay.rest.isNotEmpty()) {
                row("rest", pl.iptv.tv.data.StremioSubLayout.REST_TITLE + " (${lay.rest.count { !it.offer }})", PlayerIcon.QUEUE, value = if (subsExpanded) "▲" else "▼", close = false) { subsExpanded = !subsExpanded }
                if (subsExpanded) lay.rest.forEachIndexed { i, e -> row("r$i", e.label.trim(), selected = e.selected, indent = true) { e.action() } }
            }
            row("delay", P.SUB_DELAY_TITLE, PlayerIcon.DELAY, value = delayLabel()) { delayMenu() }
            row("style", P.SUB_STYLE_TITLE, PlayerIcon.STYLE) { styleMenu() }
            row("search", P.SUBS_SEARCH_AGAIN.removePrefix("⟳ "), PlayerIcon.REFRESH) {
                I18n.makeToast(this@StremioVlcPlayerActivity, "Szukanie napisów…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch { runCatching { loadAddonSubs(fresh = true) }; if (!isFinishing && mp != null) subtitlesMenu() } }
            row("narrator", narrator.label(), PlayerIcon.MIC) { narrator.menu() }
            if (lay.top.isEmpty() && lay.rest.isEmpty()) note("Brak napisów (włącz wtyczkę napisów, np. OpenSubtitles)")
        }, focus)
    }

    private fun clearExternal() { externalSub = null; lines = emptyList(); shownCue = null; subView.setCues(emptyList()) }

    /** Napisy z wtyczki: wczytane i rysowane tutaj (jak w Media3); nieudane – następne tego samego języka. */
    fun selectExternal(s: StremioSubtitle, quiet: Boolean = false) {
        // (7.39) tłumaczenie AI trwa kilka sekund – informacja od razu (film gra dalej)
        if (pl.iptv.tv.data.SubTranslate.isTranslated(s)) I18n.makeToast(this, pl.iptv.tv.data.SubTranslate.WORKING, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val fps = runCatching { mp?.currentVideoTrack?.let { t -> if (t.frameRateDen > 0) t.frameRateNum.toFloat() / t.frameRateDen else 0f } }.getOrNull() ?: 0f
            val got = runCatching { StremioSubSearch.loadFirstWorking(StremioSubSearch.sameLanguage(addonSubs, s), fps) }.getOrNull()
            if (got != null) {
                val (used, l) = got
                lines = l; externalSub = used; subsOff = false; shownCue = null
                runCatching { mp?.setSpuTrack(-1) }                    // bez podwójnych napisów (wbudowane wyłączone)
                if (!quiet) Prefs.stremioSubLang = used.lang.ifBlank { Prefs.stremioSubLang }
                if (!quiet) I18n.makeToast(this@StremioVlcPlayerActivity, "Napisy: ${StremioSubs.langName(used.lang)} (${used.addon})" +
                    (if (used.url != s.url) " – poprzednie nie wczytały się" else ""), Toast.LENGTH_SHORT).show()
            } else if (!quiet) I18n.makeToast(this@StremioVlcPlayerActivity, "Nie udało się wczytać napisów (${StremioSubs.langName(s.lang)}) – spróbuj innych z listy", Toast.LENGTH_LONG).show()
        }
    }

    private fun delayLabel() = pl.iptv.tv.data.StremioSubDelay.label(subDelayMs)

    /** Film / odcinek, dla którego zapamiętywane jest przesunięcie napisów (wspólne z odtwarzaczem Media3). */
    private fun delayKey() = videoId.ifBlank { metaId }

    /** Przesuwa napisy o [deltaMs] (dodatnie – później): z wtyczek – w naszej warstwie, wbudowane – w LibVLC. */
    private fun changeDelay(deltaMs: Int) = setDelay(subDelayMs + deltaMs)

    /** (7.40) Przesunięcie zapisywane dla tego filmu / odcinka ([pl.iptv.tv.data.StremioSubDelay]); działa od razu. */
    private fun setDelay(ms: Int) {
        subDelayMs = pl.iptv.tv.data.StremioSubDelay.clamp(ms.toLong())
        pl.iptv.tv.data.StremioSubDelay.save(delayKey(), subDelayMs)
        runCatching { mp?.setSpuDelay(subDelayMs * 1000L) }; shownCue = null
    }

    /** (7.40) Dopasowanie do dialogu (napisy z wtyczki): następna / bieżąca kwestia zaczyna się w tej chwili filmu. */
    private fun snapDelay(next: Boolean) {
        if (externalSub == null) return
        pl.iptv.tv.data.StremioSubDelay.snap(lines, positionNow(), subDelayMs, next)?.let { setDelay(it) }
    }

    private fun delayMenu() {
        val D = pl.iptv.tv.data.StremioSubDelay
        sheet(StremioPlayerActivity.SUB_DELAY_TITLE, PlayerIcon.DELAY, {
            slider("delay", "+ napisy później, − wcześniej", PlayerIcon.DELAY, -D.RANGE_MS, D.RANGE_MS, 50, subDelayMs, { D.label(it) }) { setDelay(it) }
            if (externalSub != null && lines.isNotEmpty()) {
                row("snap_next", D.SNAP_NEXT, PlayerIcon.FWD, close = false) { snapDelay(true) }
                row("snap_cur", D.SNAP_CURRENT, PlayerIcon.PLAY, close = false) { snapDelay(false) }
            }
            row("plus", "+ 1 s", close = false) { changeDelay(1000) }
            row("minus", "− 1 s", close = false) { changeDelay(-1000) }
            row("zero", "Wyzeruj", PlayerIcon.REFRESH, close = false) { setDelay(0) }
            row("default", D.SET_DEFAULT, value = D.label(Prefs.stremioSubDelay), close = false) { D.setDefault(delayKey(), subDelayMs) }
        })
    }

    private fun applySubStyle() {
        val P = StremioPlayerActivity
        val color = P.SUB_COLORS.getOrElse(Prefs.stremioSubColor) { P.SUB_COLORS[0] }.first
        subView.setStyle(CaptionStyleCompat(color, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        subView.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * P.SUB_SIZES.getOrElse(Prefs.stremioSubSize) { P.SUB_SIZES[1] }.first)
        subView.setBottomPaddingFraction(P.SUB_POSITIONS.getOrElse(Prefs.stremioSubPos) { P.SUB_POSITIONS[1] }.first)
    }

    private fun styleMenu() {
        val P = StremioPlayerActivity
        sheet(P.SUB_STYLE_TITLE, PlayerIcon.STYLE, {
            header(P.SUB_SIZE)
            P.SUB_SIZES.forEachIndexed { i, s -> row("size$i", s.second, selected = i == Prefs.stremioSubSize.coerceIn(P.SUB_SIZES.indices), close = false) { Prefs.stremioSubSize = i; applySubStyle() } }
            header(P.SUB_COLOR)
            P.SUB_COLORS.forEachIndexed { i, s -> row("color$i", s.second, selected = i == Prefs.stremioSubColor.coerceIn(P.SUB_COLORS.indices), close = false) { Prefs.stremioSubColor = i; applySubStyle() } }
            header(P.SUB_POSITION)
            P.SUB_POSITIONS.forEachIndexed { i, s -> row("pos$i", s.second, selected = i == Prefs.stremioSubPos.coerceIn(P.SUB_POSITIONS.indices), close = false) { Prefs.stremioSubPos = i; applySubStyle() } }
            note("Styl dotyczy napisów z wtyczek (wbudowane rysuje LibVLC)")
        })
    }

    private fun pictureMenu() { sheet("Dopasowanie obrazu", PlayerIcon.ASPECT, {
        SCALES.forEachIndexed { i, n -> row("scale$i", n, selected = i == scaleIndex, close = false) { scaleIndex = i; applyScale() } }
        note("Kolory obrazu (jasność, kontrast, nasycenie) są dostępne w odtwarzaczu Media3 – „Opcje” → „Odtwórz w Media3”.")
    }) }

    private fun applyScale() {
        val t = when (scaleIndex) {
            1 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_FIT_SCREEN; 2 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_FILL
            3 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_16_9; 4 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_4_3
            5 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_ORIGINAL; else -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_BEST_FIT
        }
        runCatching { mp?.videoScale = t }
    }

    // ---------------- język i napisy z wtyczek ----------------

    private suspend fun loadAddonSubs(fresh: Boolean = false) {
        val found = runCatching { StremioSubSearch.search(type, metaId, videoId, stream, fresh) }.getOrDefault(emptyList())
        addonSubs = StremioSubSearch.rank(found, Prefs.stremioSubLang)
        addonSubsLoaded = true
        // ścieżki już sprawdzone bez wyników wtyczek – jeszcze raz, teraz z napisami z wtyczek
        if (langApplied && mp != null && !langManual && externalSub == null) { langApplied = false; handler.post(langRun) }
    }

    /** Polski dźwięk, gdy jest; inaczej polskie napisy – wbudowane, potem z wtyczek (ręczny wybór zostaje). */
    private val langRun = Runnable {
        val p = mp ?: return@Runnable
        if (langApplied || langManual) return@Runnable
        langApplied = true
        runCatching {
            val audio = p.audioTracks.orEmpty().filter { it.id >= 0 }
            val plAudio = audio.firstOrNull { StremioDecoders.isPolish(null, it.name) }
            val polishAudio = plAudio != null || (stream.claimsPolishAudio && audio.size <= 1)
            if (audio.isNotEmpty()) polishAudioKnown = polishAudio
            if (plAudio != null && p.audioTrack != plAudio.id) p.setAudioTrack(plAudio.id)
            if (polishAudio) { if (!subsOff && externalSub == null) p.setSpuTrack(-1); return@runCatching }
            // (po 7.45) bez polskiego dźwięku drugim wyborem jest angielski (napisy polskie – jak dotąd – niżej)
            audio.firstOrNull { StremioDecoders.isEnglish(null, it.name) }?.let { if (p.audioTrack != it.id) p.setAudioTrack(it.id) }
            val plSpu = p.spuTracks.orEmpty().filter { it.id >= 0 }.firstOrNull { StremioDecoders.isPolish(null, it.name) }
            if (plSpu != null) { if (p.spuTrack != plSpu.id) p.setSpuTrack(plSpu.id) }
            else addonSubs.firstOrNull { StremioDecoders.isPolishSubtitle(it.lang) }?.let { selectExternal(it, quiet = true) }
        }
    }

    // ---------------- postęp, następny odcinek, koniec, błąd ----------------

    private fun progressRow(nextShown: Boolean): StremioProgress {
        val pos = lastPos; val dur = lastDur
        val next = nextShown || (dur > 0 && pos >= dur * pl.iptv.tv.data.StremioResume.NEXT_FRACTION)
        return StremioProgress(metaId, type, name, intent.getStringExtra(StremioPlayerActivity.EXTRA_POSTER).orEmpty(), videoId, label.substringBefore(" – "),
            pos, dur, System.currentTimeMillis(), nextShown = next, addonUrl = stream.addonUrl, bingeGroup = stream.bingeGroup, quality = stream.quality)
    }

    fun saveProgress(push: Boolean = false) {
        if (!::stream.isInitialized || lastPos < 5_000) return
        if (metaId.startsWith(StremioPlayerActivity.WEB_PREFIX)) return     // (po 7.46) wideo ze strony – bez historii oglądania
        if (creditedKey != stream.key && pl.iptv.tv.data.StremioAddonScores.watched(lastPos, lastDur)) {
            creditedKey = stream.key; pl.iptv.tv.data.StremioAddonScores.credit(stream.addonUrl)
        }
        val row = progressRow(false)
        StubeHistory.scope.launch { runCatching { StremioStore.saveProgress(row, push) } }
    }

    private fun markWatched() {
        if (type != "series" || watchedMarked) return
        val v = StremioMetas.cached(type, metaId)?.videos?.firstOrNull { it.id == videoId } ?: return
        watchedMarked = true
        val poster = intent.getStringExtra(StremioPlayerActivity.EXTRA_POSTER).orEmpty(); val n = name; val t = type; val m = metaId
        StubeHistory.scope.launch { runCatching { StremioStore.setWatched(m, v, t, n, poster, true) } }
    }

    /**
     * Następny odcinek: postęp bieżącego zapisany ze znacznikiem „następny”, a odcinek i źródło wybiera ta sama ścieżka co
     * „Wznów” ([StremioPlayerActivity.resumeIntent] – ta sama wtyczka / grupa / jakość); silnik z Ustawień, więc znowu LibVLC.
     */
    fun playNext() {
        if (nextVideo == null || isFinishing) return
        val row = progressRow(true).let { if (it.positionMs < 5_000) it.copy(positionMs = 5_000) else it }
        releasePlayer()
        lifecycleScope.launch {
            runCatching { StremioStore.saveProgress(row, true) }
            if (!isFinishing) { startActivity(StremioPlayerActivity.resumeIntent(this@StremioVlcPlayerActivity, row)); finish() }
        }
    }

    private fun onEnded() {
        ended = true
        if (lastDur > 0) lastPos = lastDur
        if (nextVideo != null) { playNext(); return }
        saveProgress(push = true)
        releasePlayer()
        finish()
    }

    /** Ten sam tytuł i źródło w odtwarzaczu Media3 od bieżącej pozycji (silnik w Ustawieniach bez zmian). */
    /** (Po 7.43) Okno „Inne źródła”: wybrane źródło otwierane od zapisanego miejsca (ten sam silnik – wybór w Ustawieniach Stremio). */
    fun otherSources() {
        StremioSourceSwitch.show(this, type, videoId.ifBlank { intent.getStringExtra(StremioPlayerActivity.EXTRA_META).orEmpty() }, if (::stream.isInitialized) stream else null) { pick ->
            saveProgress()
            releasePlayer()
            startActivity(Intent(this, StremioPlayerActivity::class.java).putExtras(intent).putExtra(StremioPlayerActivity.EXTRA_STREAM, pick.toJson().toString())
                .putExtra(StremioPlayerActivity.EXTRA_FORCE_MEDIA3, false))
            finish()
        }
    }

    fun openInMedia3() {
        saveProgress()
        releasePlayer()
        startActivity(Intent(this, StremioPlayerActivity::class.java).putExtras(intent).putExtra(StremioPlayerActivity.EXTRA_FORCE_MEDIA3, true))
        finish()
    }

    private fun showFailure(msg: String) {
        if (isFinishing || isDestroyed) return
        loading.visibility = View.GONE
        dialog?.dismiss()
        handler.removeCallbacks(hideBar)
        failureSheet = PlayerSheet(this, "Nie udało się odtworzyć", PlayerIcon.CLOSE) {
            message("$msg.\nMożesz odtworzyć to źródło odtwarzaczem Media3 albo wybrać inne źródło.")
            row("media3", "Odtwórz w Media3", PlayerIcon.TVSET) { failed = false; openInMedia3() }
            row("other", StremioPlayerActivity.FAIL_OTHER, PlayerIcon.PLUG) { finish() }
        }.also { it.onCancel = { finish() }; it.sticky = true }.show()
    }

    private fun positionOf(p: org.videolan.libvlc.MediaPlayer): Long = if (seeking()) lastPos else runCatching { p.time }.getOrDefault(-1).takeIf { it > 0 } ?: lastPos

    private fun releasePlayer() {
        handler.removeCallbacks(tick); handler.removeCallbacks(langRun); handler.removeCallbacks(hideBar); handler.removeCallbacks(startWatch)
        narrator.stop()
        val p = mp; val l = lib
        mp = null; lib = null
        // (7.40) silnik jest wspólny – zostaje na kolejny film / powrót do odtwarzacza, zwalniany po bezczynności
        if (l != null) libraryIdle()
        if (p == null) return
        if (!ended) lastPos = positionOf(p)
        runCatching { p.setEventListener(null) }
        runCatching { p.detachViews() }
        // stop() LibVLC czeka na wątek wejścia (sieć) – poza głównym wątkiem, żeby wyjście z odtwarzacza było natychmiastowe
        Thread({ runCatching { p.stop() }; runCatching { p.release() } }, "StremioVlcRelease").start()
    }

    override fun onStop() {
        super.onStop()
        mp?.let { p -> lastPos = positionOf(p); saveProgress(push = true); startAtMs = lastPos; releasePlayer() }
    }

    override fun onDestroy() { ModernV2.forced = null; dialog?.dismiss(); releasePlayer(); narrator.release(); handler.removeCallbacksAndMessages(null); super.onDestroy() }
}
