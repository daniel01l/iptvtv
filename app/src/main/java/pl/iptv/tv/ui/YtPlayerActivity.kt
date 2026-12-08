package pl.iptv.tv.ui

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import androidx.lifecycle.repeatOnLifecycle
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.QueueItem
import pl.iptv.tv.data.SbSegment
import pl.iptv.tv.data.SponsorBlock
import pl.iptv.tv.data.StubeQueue
import pl.iptv.tv.data.YtChapter
import pl.iptv.tv.data.YtChapters
import pl.iptv.tv.data.YtPlayable
import pl.iptv.tv.data.YtStreams
import pl.iptv.tv.data.YtVideo
import pl.iptv.tv.data.YtKeyless
import pl.iptv.tv.data.YtLyrics
import coil.load

/**
 * Odtwarzacz STube – ekran-klient: obraz i sterowanie przez [MediaController] połączony z [YtPlaybackService] ([YtEngine]).
 * Ekran nie posiada odtwarzacza: przy WSTECZ / HOME odpina tylko powierzchnię wideo i zwalnia kontroler – dźwięk gra dalej
 * (mini-player w STube i menu). Nakładka (10-foot UI): tytuł i kanał, rozdziały, „Co następuje”, przyciski: prędkość, jakość,
 * audio, napisy, dźwięk (korektor), rozdziały, kolejka, obraz w obrazie (PiP).
 * Pilot: OK przy ukrytym pasku – tylko pokazuje pasek (pauza: przycisk ⏯ na pasku lub Play/Pause na pilocie), ◄► 10 s,
 * ▲▼ rozdziały, MENU – opcje. Błąd strumienia – okno: SmartTube / YouTube / Zamknij.
 */
class YtPlayerActivity : AppCompatActivity() {
    /** (7.20) Siatka interfejsu TV 960 × 540 dp (1920 × 1080) niezależnie od DPI systemu – [pl.iptv.tv.ui.TvResolution]. */
    override fun attachBaseContext(newBase: android.content.Context) { super.attachBaseContext(pl.iptv.tv.ui.TvResolution.wrap(newBase)) }
    override fun applyOverrideConfiguration(o: android.content.res.Configuration?) { super.applyOverrideConfiguration(pl.iptv.tv.ui.TvResolution.adjust(this, o)) }

    companion object {
        /** (v2) Pigułki panelu odtwarzacza w Nowoczesnym v2. */
        const val V2_OPTIONS = "Opcje wideo"; const val V2_QUEUE = "Kolejka odtwarzania"; const val V2_MUSIC = "Tryb muzyczny"
        const val V2_QUEUE_SHORT = "Kolejka"
        /** (v2, pion) Rozmiar ikon funkcji pod tytułem (dp). */
        const val PORTRAIT_ACTION_DP = 42
        const val EXTRA_ID = "id"; const val EXTRA_TITLE = "title"
        const val EXTRA_CHANNEL = "channel"; const val EXTRA_THUMB = "thumb"; const val EXTRA_FROM_START = "from_start"
        /** Otwarcie bieżącego filmu silnika (mini-player, powiadomienie) – bez wczytywania od nowa. */
        const val EXTRA_RESUME_CURRENT = "resume_current"
        const val SEEK_STEP_MS = 10_000L
        /** (7.40) ◄ ► na pasku postępu (panel widoczny, kursor na pasku): krok 1 min; na ⏯ i przy ukrytym panelu – [SEEK_STEP_MS]. */
        const val BAR_STEP_MS = 60_000L
        /** (7.40) Znacznik okna „Opcje wideo” ([YtMusicStage.optionsId]) – odświeżane na żywo przy zmianie ścieżek. */
        const val VIDEO_OPTIONS_ID = "video_options"
        /** (7.23) Arkusz wyniku wyszukiwarki „Dodaj do kolejki”. */
        const val QUEUE_ADD = "Dodaj"; const val QUEUE_ADD_NEXT = "Dodaj i odtwórz następnie"
        /** (7.23) Pigułka „Proponowane / Co następuje”: od [UP_NEXT_FRACTION] długości utworu, przez [UP_NEXT_MS] z ładującym się obramowaniem. */
        const val UP_NEXT_FRACTION = 0.95; const val UP_NEXT_MS = 10_000L; const val UP_NEXT_TICK_MS = 500L
        /** (7.23) Podwójne stuknięcie: lewy / prawy pas tej szerokości (ułamek obrazu) przewija o [SEEK_STEP_MS]. */
        const val DOUBLE_TAP_SIDE = 0.4f
        const val SAVE_EVERY_MS = YtEngine.SAVE_EVERY_MS
        const val START_TIMEOUT_MS = YtEngine.START_TIMEOUT_MS
        /** (7.39) Przycisk i zakładka panelu: filmy kanału bieżącego filmu od najnowszych, z oznaczeniem obejrzanych. */
        const val MORE_FROM_CHANNEL = "Więcej z kanału"
        const val OTHER_LYRICS = "Wczytaj inny tekst"; const val SYNC_PICK = "Zaznacz wers, który zaczyna się teraz"
        const val TAB_RELATED = 0; const val TAB_QUEUE = 1; const val TAB_CHANNEL = 2; const val TAB_SIMILAR = 3
        /** Najwięcej kafelków na półce muzycznej; odliczanie autoodtwarzania po końcu filmu. */
        const val SHELF_MAX = 12; const val AUTOPLAY_MS = 8_000L
        const val AMBIENT_TICK_MS = 15_000L
        /** Bieżący ekran odtwarzacza (polecenia z telefonu). */
        @Volatile var active: java.lang.ref.WeakReference<YtPlayerActivity>? = null

        fun intent(c: Context, id: String, title: String = "") =
            Intent(c, YtPlayerActivity::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_TITLE, title)

        /** Film z kafelka STube: dane do rzędu „Kontynuuj oglądanie”; [fromStart] – bez wznawiania od zapisanej pozycji. */
        fun intent(c: Context, v: YtVideo, fromStart: Boolean = false) = intent(c, v.id, v.title)
            .putExtra(EXTRA_CHANNEL, v.channel).putExtra(EXTRA_THUMB, v.thumb).putExtra(EXTRA_FROM_START, fromStart)

        /** Powrót do filmu grającego w tle (pełny ekran z mini-playera). */
        fun resumeIntent(c: Context) = Intent(c, YtPlayerActivity::class.java).putExtra(EXTRA_RESUME_CURRENT, true)

        /**
         * (7.20) Zwiastun ze Stremio: ten sam odtwarzacz, ale wyjście (WSTECZ, HOME) całkowicie go zatrzymuje i zwalnia
         * (`stop()` + `release()`) – bez grania w tle, mini-odtwarzacza i okna PiP. Tylko dla zwiastunów Stremio.
         */
        const val EXTRA_TRAILER = "trailer"
        fun trailerIntent(c: Context, v: YtVideo) = intent(c, v, fromStart = true).putExtra(EXTRA_TRAILER, true)
    }

    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var skipLabel: TextView
    private lateinit var infoBox: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var channelView: TextView
    private lateinit var chapterLabel: TextView
    /** (7.23) Pigułka „Proponowane / Co następuje” – tylko od 95 % utworu, przez 10 s ([UpNextPill]). */
    private lateinit var upNextLabel: UpNextPill
    /** Film, dla którego pigułka już się pojawiła (raz na utwór). */
    private var upNextShownFor: String? = null
    val upNextPill: UpNextPill? get() = if (::upNextLabel.isInitialized) upNextLabel else null
    private lateinit var optionsBar: LinearLayout
    private lateinit var optionsScroll: TileScrollView
    /** (7.40) „Opcje wideo” – jedno okno z jakością, prędkością, ścieżką dźwięku, napisami i korektorem ([videoOptions]). */
    private lateinit var optionsBtn: TextView
    lateinit var saverBtn: TextView; private set
    private lateinit var chaptersBtn: TextView
    private lateinit var queueBtn: TextView
    /** (7.39) „Więcej z kanału” – filmy twórcy od najnowszych (nie przy piosenkach). */
    private lateinit var channelBtn: TextView
    private lateinit var pipBtn: TextView
    private lateinit var audioOnlyBtn: TextView
    private lateinit var musicBtn: TextView
    /** (7.9) Widok muzyczny: okładka, sterowanie, kolejka i tekst – zamiast paska wideo przy utworach. */
    lateinit var stage: YtMusicStage; private set
    private var stageSig = ""
    private var stageBackground: Boolean? = null

    /** Klient usługi (MediaController); null – rozłączony (ekran schowany). */
    var client: YtClient? = null; private set
    private var connecting: com.google.common.util.concurrent.ListenableFuture<*>? = null
    val player: Player? get() = client?.player
    /** Okno awaryjne (testy). */
    var fallbackDialog: AlertDialog? = null; private set
    val segments: List<SbSegment> get() = if (YtEngine.video?.id == videoId) YtEngine.segments else emptyList()
    val lastSkipped: SbSegment? get() = YtEngine.lastSkipped
    val eq: YtEqSession? get() = YtEngine.eq
    val chapters: List<YtChapter> get() = current?.chapters.orEmpty()
    val related: List<YtVideo> get() = current?.related.orEmpty()
    /** Propozycje po utworze: bez składanek i wideo z kilkunastoma piosenkami, bez ostatnio słuchanych, wielu wykonawców ([pl.iptv.tv.data.StubeMixes.suggest]). */
    val suggestions: List<YtVideo> get() {
        // (7.39) zwykły film twórcy: pierwsza propozycja = kolejny nowszy film tego kanału, dalej filmy (nie piosenki); piosenka – piosenki
        val song = current?.let { YtEngine.isSong(video, it) }
        val base = pl.iptv.tv.data.StubeMixes.suggest(related, videoId, titleView.text.toString(), current?.channel?.ifBlank { null } ?: video.channel, YtEngine.recentIds, pl.iptv.tv.data.StubeTaste.current(), song)
        val next = if (song == false && YtEngine.video?.id == videoId) YtEngine.channelNext?.takeIf { it.id != videoId } else null
        return if (next == null) base else listOf(next) + base.filter { it.id != next.id }
    }
    /** Dane bieżącego filmu (gdy silnik gra film tego ekranu). */
    private val current: YtPlayable? get() = YtEngine.playable?.takeIf { YtEngine.video?.id == videoId }

    /** (po 7.46) Tekst dopasowany do napisów bieżącego filmu ([YtLyrics.enhance]); bez napisów / dopasowania – [r]. */
    private suspend fun alignLyrics(id: String?, r: YtLyrics.Result?, sec: Long): YtLyrics.Result? {
        if (id == null || id != videoId) return r
        val subs = current?.subtitles.orEmpty()
        return runCatching { YtLyrics.enhance(id, r, subs, sec) }.getOrDefault(r)
    }
    private val live get() = current is YtPlayable.Live

    private val videoId get() = (if (intent.getBooleanExtra(EXTRA_RESUME_CURRENT, false)) YtEngine.video?.id else null) ?: intent.getStringExtra(EXTRA_ID).orEmpty()
    private val videoUrl get() = "https://www.youtube.com/watch?v=$videoId"
    private val video get() = (if (intent.getBooleanExtra(EXTRA_RESUME_CURRENT, false)) YtEngine.video else null)
        ?: YtVideo(videoId, intent.getStringExtra(EXTRA_TITLE).orEmpty(), intent.getStringExtra(EXTRA_CHANNEL).orEmpty(), intent.getStringExtra(EXTRA_THUMB).orEmpty())
    /** „Od początku” – tylko pierwsze wczytanie tego ekranu. */
    private var fromStartPending = false
    /**
     * (7.23) Film z intentu czeka na wczytanie (nowe otwarcie ekranu / nowy film z zewnątrz w [onNewIntent]). Po wczytaniu false:
     * od tej chwili jedynym źródłem prawdy o bieżącym utworze jest silnik ([YtEngine.video]) – intent tylko go odzwierciedla.
     * Dawniej po zablokowaniu telefonu (onStop odpinał słuchacza silnika) kolejka grała dalej w tle, intent zostawał przy utworze
     * z chwili blokady, a po odblokowaniu [connect] uznawał go za „inny film” i uruchamiał go ponownie.
     */
    private var loadPending = false
    /** Ekran schowany ([onStop]), gdy silnik coś grał – brak filmu po powrocie = koniec w tle, a nie film do wczytania. */
    private var hiddenWhilePlaying = false
    /** Liczba dopasowań ekranu do utworu silnika po powrocie z tła (testy). */
    var followedEngine = 0; private set

    /**
     * (7.23) Ekran wraca (odblokowanie, powrót z tła, odtworzenie aktywności): bieżący utwór i jego miejsce w kolejce zawsze z silnika,
     * nigdy z intentu / stanu zapamiętanego przed blokadą. Zmiana utworu – nowy intent, tytuł, widok muzyczny, panel pionowy i kursor
     * listy „Następne” na faktycznie odtwarzanym utworze. Nic nie jest wczytywane ani uruchamiane od nowa.
     */
    private fun followEngine() {
        if (loadPending || trailerMode) return
        val v = YtEngine.video ?: return
        if (v.id == videoId && !intent.getBooleanExtra(EXTRA_RESUME_CURRENT, false)) return
        val changed = v.id != videoId
        setIntent(intent(this, v))
        fromStartPending = false
        if (changed) {
            followedEngine++
            // odliczanie / panel końca dotyczyły utworu sprzed blokady – nieaktualne
            cancelAutoplay(); if (endedPanel) { endedPanel = false; panel?.close() }
            stageSig = ""
        }
        showTitle()
    }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Przycisk paska opcji w stylu YouTube na TV: kapsuła z cienką ikoną ([PlayerIcon]) i krótkim podpisem,
     * zaznaczona – biała z ciemną ikoną, lekko powiększona ([PlayerChrome.button]).
     */
    private fun barButton(icon: String, text: String, onClick: () -> Unit) = PlayerChrome.button(this, icon, text, onClick).also {
        optionsBar.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(10) })
    }

    private lateinit var autoplayBtn: TextView
    /** Półka „Następne utwory” (muzyka): autoodtwarzanie i kafelki propozycji – nad paskiem postępu. */
    private lateinit var shelf: LinearLayout
    private lateinit var shelfRow: LinearLayout
    private lateinit var shelfAutoplay: TextView
    private var shelfFor: String? = null
    /** Uchwyt „▲” pod paskiem postępu: wysuwa półkę propozycji od dołu (OK / ▼ na uchwycie). */
    private lateinit var shelfHandle: TextView
    private var shelfOpen = false
    val shelfHandleShown get() = ::shelfHandle.isInitialized && shelfHandle.visibility == View.VISIBLE
    /** Ostatnio zaznaczony kafelek półki (powrót ▼ na to samo miejsce). */
    private var shelfFocus = 0
    val shelfShown get() = ::shelf.isInitialized && shelf.visibility == View.VISIBLE
    /** Kafelki półki (testy). */
    val shelfTiles: List<View> get() = if (::shelfRow.isInitialized) (0 until shelfRow.childCount).map(shelfRow::getChildAt) else emptyList()
    /** Bieżący film to muzyka (oznaczenia w tytule, kanał wykonawcy). */
    val isMusic: Boolean get() {
        val title = titleView.text.toString(); val ch = current?.channel?.ifBlank { null } ?: video.channel
        // znaczniki muzyki w tytule / kanale albo „Wykonawca – Tytuł” krótkiego filmu (utwory z miksów często nie mają „official video”)
        return pl.iptv.tv.data.StubeMixes.isMusicVideo(title, ch) ||
            pl.iptv.tv.data.StubeMixes.isTrack(YtVideo(videoId, title, ch, duration = YtKeyless.isoDuration(current?.durationS ?: 0)))
    }

    override fun onResume() { super.onResume(); applyLook(); StubeTheme.enter(); followEngine() }
    override fun onPause() { super.onPause(); StubeTheme.exit(); ModernV2.forced = null }

    /** (7.45) Wygląd bieżącego widoku: tryb muzyczny i odtwarzacz teledysku mają osobny wybór (niezależny od motywu aplikacji). */
    private fun applyLook() { ModernV2.forced = ModernV2.lookOn(if (stageShown) Prefs.ytStageLook else Prefs.ytVideoLook) }
    /** Widok muzyczny budowany w swoim wyglądzie ([Prefs.ytStageLook]). */
    private fun newStage(): YtMusicStage {
        ModernV2.forced = ModernV2.lookOn(Prefs.ytStageLook)
        return try { YtMusicStage(this, stageHost).apply { visibility = View.GONE } } finally { applyLook() }
    }
    /** Przełączenie wyglądu trybu muzycznego (tylko on – nowy widok, ten sam silnik). */
    fun toggleStageLook() {
        Prefs.ytStageLook = ModernV2.toggled(Prefs.ytStageLook)
        val root = rootView ?: return
        val idx = root.indexOfChild(stage).takeIf { it >= 0 } ?: return
        stage.closeOptions(refocus = false)
        root.removeView(stage)
        stage = newStage()
        root.addView(stage, idx, FrameLayout.LayoutParams(-1, -1))
        stage.onOptions = { open -> if (!stageShown) playerView.controllerShowTimeoutMs = if (open) 0 else 4000 }
        stageSig = ""
        updateStage(); applyLook()
        toast(ModernV2.LOOK_STAGE + ": " + ModernV2.lookName(Prefs.ytStageLook))
    }
    /** Przełączenie wyglądu odtwarzacza teledysku / filmu (ekran budowany od nowa; odtwarzanie trwa w usłudze). */
    fun toggleVideoLook() {
        Prefs.ytVideoLook = ModernV2.toggled(Prefs.ytVideoLook)
        toast(ModernV2.LOOK_VIDEO + ": " + ModernV2.lookName(Prefs.ytVideoLook))
        stage.closeOptions(refocus = false)
        recreate()
    }
    /** (7.45) Czas bezczynności do wygaszacza – z opcji odtwarzania. */
    private fun saverTimeMenu() {
        val opts = StubeSaver.TIMES.map { m ->
            YtMusicStage.Opt(PlayerIcon.SAVER, (if (m == StubeSaver.TIMES[StubeSaver.timeIndex()]) "✔ " else "") + StubeSaver.timeLabel(m)) { Prefs.ytAmbientMin = m; lastInput = android.os.SystemClock.uptimeMillis() }
        }
        stage.showOptions(StubeSaver.TIME_TITLE, opts, headerIcon = PlayerIcon.SAVER, into = if (stageShown) null else rootView, focus = StubeSaver.timeIndex())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        pl.iptv.tv.ui.TvResolution.applyMetrics(resources); pl.iptv.tv.ui.TvResolution.applyMetrics(applicationContext.resources)   // (7.20) siatka TV 960 × 540 dp
        super.onCreate(savedInstanceState)
        applyLook()      // (7.45) własny wygląd odtwarzacza – przed budową widoków
        // kolory motywu STube (znaczniki rozdziałów, przyciski, okna)
        StubeTheme.enter()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // kanał IPTV (podgląd / tło menu) zatrzymany – dwa odtwarzacze naraz to brak dekoderów na wielu TV
        Playback.suspendForApp()          // kanał wróci po wyjściu z odtwarzacza (resumeAfterApp w ekranach menu)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = true; controllerShowTimeoutMs = 4000; setShowNextButton(false); setShowPreviousButton(false)
            setKeepContentOnPlayerReset(true)
            // (7.40) bez ⏪ ⏩ obok ⏯ – przewijanie strzałkami ◄ ► na ⏯ (10 s) i na pasku postępu (1 min)
            setShowRewindButton(false); setShowFastForwardButton(false)
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER; setPadding(Ui.dp(24), Ui.dp(16), Ui.dp(24), Ui.dp(16))
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        // widok muzyczny nad obrazem i komunikatem wczytywania, pod nakładkami (SponsorBlock, odliczanie autoodtwarzania)
        stage = newStage()
        root.addView(stage, FrameLayout.LayoutParams(-1, -1))
        // komunikat SponsorBlock – duży, w rogu, czytelny z kanapy
        skipLabel = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; visibility = View.GONE; setPadding(Ui.dp(18), Ui.dp(10), Ui.dp(18), Ui.dp(10))
            background = GradientDrawable().apply { setColor(pl.iptv.tv.ui.theme.ObsidianViews.overlay(0xD0101010.toInt())); cornerRadius = Ui.dp(22).toFloat(); setStroke(Ui.dp(2), Ui.accent) }
        }
        root.addView(skipLabel, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, Ui.dp(40), Ui.dp(150)) })

        // u góry (z paskiem odtwarzania): tytuł i kanał (czytelne z ok. 3 m), rozdział, przyciski opcji
        infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(Ui.dp(32), Ui.dp(20), Ui.dp(32), Ui.dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 26f; setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END; setShadowLayer(6f, 0f, 2f, Color.BLACK)
        }
        channelView = TextView(this).apply { setTextColor(0xFFDDDDDD.toInt()); textSize = 17f; maxLines = 1; setShadowLayer(4f, 0f, 1f, Color.BLACK) }
        chapterLabel = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; visibility = View.GONE; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(6))
            background = GradientDrawable().apply { setColor(pl.iptv.tv.ui.theme.ObsidianViews.overlay(0xC0101010.toInt())); cornerRadius = Ui.dp(16).toFloat() }
        }
        optionsBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(10), Ui.dp(6), Ui.dp(10), Ui.dp(6)); clipChildren = false; clipToPadding = false }
        // (7.40) jakość, prędkość, ścieżka dźwięku, napisy i korektor – w jednym oknie „Opcje wideo” (oba motywy)
        optionsBtn = barButton(PlayerIcon.SETTINGS, V2_OPTIONS) { videoOptions() }
        chaptersBtn = barButton(PlayerIcon.CHAPTERS, "Rozdziały") { chaptersMenu() }.apply { visibility = View.GONE }
        queueBtn = barButton(PlayerIcon.QUEUE, "Następne") { openPanel(TAB_RELATED) }
        channelBtn = barButton(PlayerIcon.TVSET, MORE_FROM_CHANNEL) { openPanel(TAB_CHANNEL) }.apply { visibility = View.GONE }
        autoplayBtn = barButton(PlayerIcon.AUTOPLAY, "") { toggleAutoplay() }
        pipBtn = barButton(PlayerIcon.PIP, "Okno") { enterPip() }
        CastHub.bind(barButton(PlayerIcon.CAST, "Przesyłaj") { castClick() })      // (7.25) tylko przy urządzeniach w pobliżu
        // (7.5) telefon: sam dźwięk – obraz odpięty (bez dekodowania), słuchanie przy wyłączonym / zablokowanym ekranie
        audioOnlyBtn = barButton(PlayerIcon.AUDIO_ONLY, "Tylko dźwięk") { toggleAudioOnly() }.apply { visibility = if (Tutorial.isTv(this@YtPlayerActivity)) View.GONE else View.VISIBLE }
        musicBtn = barButton(PlayerIcon.MUSIC, "Widok muzyczny") { setMusicView(true) }.apply { visibility = View.GONE }
        // (Po 7.40) kafelek wygaszacza: equalizer z tekstem / napisami od razu (bez czekania na bezczynność)
        saverBtn = barButton(PlayerIcon.SAVER, StubeSaver.SAVER_TILE) { showAmbient() }
        // (7.40) rząd kafelków: miękkie wygaszanie przy granicy, łagodne przewijanie za zaznaczonym kafelkiem ([TileScrollView])
        optionsScroll = TileScrollView(this).apply { addView(optionsBar) }
        stage.onOptions = { open -> if (!stageShown) playerView.controllerShowTimeoutMs = if (open) 0 else 4000 }   // pasek nie chowa się pod oknem opcji
        infoBox.addView(titleView); infoBox.addView(channelView)
        infoBox.addView(chapterLabel, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(8) })
        infoBox.addView(optionsScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(12) })
        root.addView(infoBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        // (7.23) „Proponowane / Co następuje” – pigułka od 95 % utworu, przez 10 s, w dolnej części obrazu po prawej (strona następnego)
        upNextLabel = UpNextPill(this).apply { maxWidth = Ui.dp(420); setOnClickListener { playUpNext() } }
        root.addView(upNextLabel, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, Ui.dp(24), Ui.dp(64)) })
        root.addView(buildShelf(), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = Ui.dp(96) })
        shelfHandle = TextView(this).apply {
            text = "⌃"; textSize = 20f; gravity = Gravity.CENTER; isFocusable = true; isClickable = true; visibility = View.GONE; contentDescription = "Następne utwory"
            setPadding(Ui.dp(34), 0, Ui.dp(34), 0); tag = "keepcolor nozoom"
            setTextColor(PlayerChrome.colors())
            background = PlayerChrome.pillBg()
            setOnClickListener { openShelf() }
        }
        root.addView(shelfHandle, FrameLayout.LayoutParams(-2, Ui.dp(30), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(6) })
        // przewijanie ◄► przy ukrytym pasku: tylko cienki pasek postępu z przesunięciem (pełne menu – po OK)
        seekBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE
            setPadding(Ui.dp(40), Ui.dp(24), Ui.dp(40), Ui.dp(28))
            // (7.40) bez przyciemnienia obrazu – plakietka czasu ma własne tło, pasek postępu jest czytelny bez gradientu
        }
        seekBadge = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD); setShadowLayer(6f, 0f, 2f, Color.BLACK)
            setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(6))
            background = GradientDrawable().apply { setColor(pl.iptv.tv.ui.theme.ObsidianViews.overlay(0xC0101010.toInt())); cornerRadius = Ui.dp(18).toFloat() }
        }
        seekProgress = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(Ui.accent or 0xFF000000.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x66FFFFFF)
        }
        seekBox.addView(seekBadge, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = Ui.dp(10) })
        seekBox.addView(seekProgress, LinearLayout.LayoutParams(-1, Ui.dp(6)))
        root.addView(seekBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> onControllerVisibility(v) })
        if (ModernV2.active) setupV2Controls()      // (v2) dolny pływający panel, pigułka jakości, ikony na obrazie (pion)
        // (7.22) telefon pionowo: panel pod przypiętym obrazem 16:9 (Następne wideo / Tekst / Tryb muzyczny)
        rootView = root
        portraitPanel = YtPortraitPanel(this, portraitHost).apply { visibility = View.GONE }
        root.addView(portraitPanel, root.indexOfChild(playerView) + 1, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        applyOrientationRequest(); applyOrientationLayout()
        // pasek postępu jak w YouTube: czerwony, ◄► na pasku przewija o 10 s
        PlayerChrome.styleTimeBar(playerView, PlayerChrome.YT_RED, BAR_STEP_MS)
        // (7.40) pasek postępu z kursorem (▼ z ⏯) – delikatne podświetlenie, żeby było widać, że ◄ ► przewijają teraz co minutę
        if (v2c == null) playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(Ui.withAlpha(Color.WHITE, 0x26)); cornerRadius = Ui.dp(10).toFloat() })
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        hideSettingsGear()
        fromStartPending = intent.getBooleanExtra(EXTRA_FROM_START, false) && savedInstanceState == null
        // (7.23) odtworzona aktywność (savedInstanceState) – film z intentu był już wczytany, bieżący utwór z silnika
        loadPending = savedInstanceState == null && !intent.getBooleanExtra(EXTRA_RESUME_CURRENT, false)
        if (videoId.isBlank()) { finish(); return }
        showTitle()
        handler.postDelayed(idleTick, AMBIENT_TICK_MS)
        lifecycleScope.launch { StubeQueue.items(); updateButtons() }
    }

    override fun onStart() {
        super.onStart()
        active = java.lang.ref.WeakReference(this)
        uiStarted = true
        YtEngine.onChannelNext = { if (!isFinishing && uiStarted) { updateButtons(); panel?.takeIf { it.isOpen && it.tab == TAB_RELATED && it.entries.isEmpty() }?.reload() } }
        YtEngine.listeners += engineListener
        followEngine()      // (7.23) kolejka mogła przejść dalej w tle (zablokowany telefon) – ekran na faktycznie grany utwór
        CastHub.attach(this, CastHub.Kind.STUBE, castLocal)       // (7.25) urządzenia w pobliżu
        connect()
        handler.removeCallbacks(upNextTick); handler.postDelayed(upNextTick, UP_NEXT_TICK_MS)
    }

    /** Połączenie z usługą; film tego ekranu wczytywany tylko, gdy silnik gra coś innego (powrót z tła – bez przerwy). */
    private fun connect() {
        if (client != null || connecting != null) return
        connecting = YtClients.connect(this) { c ->
            connecting = null
            if (!uiStarted) { c.release(); return@connect }
            client = c
            c.player.addListener(playerListener)
            playerView.player = c.player
            c.setBackground(YtEngine.audioOnly)
            applyAudioOnlyView()
            followEngine()
            stageBackground = null; updateStage()
            val same = YtEngine.video?.id == videoId
            when {
                same && YtEngine.error != null -> showFallback(YtEngine.error!!)
                same -> { syncUi(); if (stageShown) stage.refresh() }
                // (7.23) silnik skończył w tle (koniec kolejki, ✖ w powiadomieniu) – bez ponownego startu utworu z chwili blokady
                !loadPending && hiddenWhilePlaying && YtEngine.video == null -> { if (!isFinishing) finish() }
                else -> { status.visibility = View.GONE      // (7.23) bez napisu „Wczytywanie – tytuł” na środku obrazu
                    loadPending = false
                    c.load(video, fromStartPending); fromStartPending = false }
            }
        }
    }

    /**
     * Ekran znika (WSTECZ, HOME, inna aplikacja): odpięcie powierzchni wideo i zwolnienie kontrolera – BEZ pauzy i zwalniania
     * odtwarzacza (dźwięk gra dalej w usłudze, obraz wyłączony dla oszczędności dekodera).
     */
    override fun onStop() {
        super.onStop()
        uiStarted = false
        handler.removeCallbacks(upNextTick); upNextLabel.hide()
        hiddenWhilePlaying = YtEngine.video != null
        YtEngine.onChannelNext = null
        CastHub.detach(this)
        YtEngine.listeners -= engineListener
        disconnect()
        // (7.20) zwiastun Stremio: po wyjściu odtwarzacz całkowicie zatrzymany i zwolniony (bez tła i mini-odtwarzacza)
        if (trailerMode) closeTrailer()
    }

    /** (7.20) Ekran otwarty jako zwiastun Stremio ([EXTRA_TRAILER]). */
    val trailerMode: Boolean get() = intent?.getBooleanExtra(EXTRA_TRAILER, false) == true

    private fun closeTrailer() {
        YtEngine.stop(); YtEngine.releasePlayer()
        if (!isFinishing) finish()
    }

    /** Ekran widoczny (między onStart i onStop) – odpowiedź kontrolera po onStop jest odrzucana. */
    private var uiStarted = false

    private fun disconnect() {
        (connecting as? java.util.concurrent.Future<*>)?.cancel(true); connecting = null
        val c = client ?: return
        if (YtEngine.active) c.setBackground(true)
        if (::stage.isInitialized) stage.attachVideo(false)      // (v2) teledysk w karcie trybu muzycznego – odpięty razem z kontrolerem
        c.player.removeListener(playerListener)
        playerView.player = null          // clearVideoSurface – obraz odpięty od odtwarzacza
        c.release()                       // tylko kontroler; odtwarzacz w usłudze gra dalej
        client = null
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        if (!i.getBooleanExtra(EXTRA_RESUME_CURRENT, false) && i.getStringExtra(EXTRA_ID) != YtEngine.video?.id) stageSticky = false   // film wybrany z zewnątrz – znowu decydują jego znaczniki
        if (i.getBooleanExtra(EXTRA_RESUME_CURRENT, false) || i.getStringExtra(EXTRA_ID) == YtEngine.video?.id) { loadPending = false; followEngine(); syncUi(); return }
        // inny film (STube, telefon) w tym samym oknie – także w trybie PiP
        fromStartPending = i.getBooleanExtra(EXTRA_FROM_START, false)
        loadPending = true    // (7.23) jawny wybór nowego filmu – jedyny przypadek, w którym intent wygrywa z silnikiem
        showTitle()
        client?.let { loadPending = false; it.load(video, fromStartPending); fromStartPending = false }
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000; val h = s / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    // ---------------- zdarzenia silnika i odtwarzacza ----------------

    private val engineListener = object : YtEngine.Listener {
        override fun onLoading(v: YtVideo) {
            if (v.id != videoId) { setIntent(intent(this@YtPlayerActivity, v)) }   // następny z kolejki – ten sam ekran
            showTitle()
            upNextLabel.hide()
            if (!status.text.endsWith("Tylko dźwięk")) status.visibility = View.GONE   // (7.23) bez napisu ładowania na środku
        }
        override fun onLoaded(p: YtPlayable) {
            syncUi()
            // (7.25) kolejka przeszła dalej w trakcie przesyłania – następny utwór na odbiornik, lokalnie cisza
            if (CastHub.isCasting(CastHub.Kind.STUBE)) { YtEngine.player?.let { p -> p.pause(); p.stop() }; runCatching { castMedia() }.getOrNull()?.let { CastHub.switchMedia(it) } }
        }
        override fun onError(reason: String): Boolean { showFallback(reason); return true }
        override fun onSkipped(seg: SbSegment) {
            skipLabel.text = "Pominięto: ${SponsorBlock.label(seg.category)}"
            PlayerChrome.badgeIcon(skipLabel, PlayerIcon.NEXT)
            skipLabel.visibility = View.VISIBLE
            handler.removeCallbacks(hideSkip); handler.postDelayed(hideSkip, 3000)
        }
        override fun onEnded(): Boolean {
            if (stageShown || suggestions.isEmpty() || isFinishing || isInPip) return false   // widok muzyczny: bez okna z teledyskiem – silnik gra następną propozycję
            endedPanel = true; openPanel(TAB_RELATED); startAutoplay(); return true
        }
        override fun onQueueChannel(q: QueueItem): Boolean { QueueUi.play(this@YtPlayerActivity, q); finish(); return true }
        override fun onStopped() { if (!isFinishing) finish() }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_READY) status.visibility = View.GONE }
        override fun onIsPlayingChanged(isPlaying: Boolean) { keepScreen(); updateAutoPip(); if (isPlaying && !ambientMusic) hideAmbient(); if (::stage.isInitialized) stage.updatePlay() }
        override fun onTracksChanged(tracks: Tracks) { applySavedQuality(); updateButtons(); refreshVideoOptions() }
    }

    /** Tytuł, kanał, rozdziały, przyciski i „Co następuje” wg bieżącego filmu. */
    private fun syncUi() {
        showTitle()
        showChapters(chapters)
        updateButtons()
        keepScreen()
        if (player?.playbackState == Player.STATE_READY) status.visibility = View.GONE
    }

    private fun showTitle() {
        val p = current
        titleView.text = p?.title?.ifBlank { null } ?: video.title.ifBlank { "STube" }
        val ch = p?.channel?.ifBlank { null } ?: video.channel
        channelView.text = listOfNotNull(ch.ifBlank { null }?.let { "📺 $it" }, if (live) "● NA ŻYWO" else null).joinToString("  •  ")
        channelView.visibility = if (channelView.text.isNullOrBlank()) View.GONE else View.VISIBLE
        updateStage()
    }

    // ---------------- rozdziały ----------------

    /** Rozdziały na osi czasu: znaczniki na pasku postępu (kolor akcentu motywu) i przycisk listy. */
    private fun showChapters(list: List<YtChapter>) {
        val marks = list.drop(1).map { it.startMs }.toLongArray()
        playerView.setExtraAdGroupMarkers(marks, BooleanArray(marks.size))
        playerView.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
            setAdMarkerColor(Ui.accent or 0xFF000000.toInt()); setPlayedAdMarkerColor(Ui.withAlpha(Ui.accent, 0xB0))
        }
        chaptersBtn.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        updateChapterLabel()
    }

    /** Indeks bieżącego rozdziału (-1 – brak rozdziałów). */
    val chapterIndex get() = YtChapters.indexAt(chapters, player?.currentPosition ?: 0)

    private fun updateChapterLabel() {
        val i = chapterIndex
        chapterLabel.text = if (i < 0) "" else "☰ ${i + 1}/${chapters.size}  ·  ${chapters[i].title}"
        chapterLabel.visibility = if (i >= 0) View.VISIBLE else View.GONE
    }

    /** ▼ następny / ▲ poprzedni (albo początek bieżącego) rozdział; false – brak celu. */
    fun jumpChapter(next: Boolean): Boolean {
        val p = player ?: return false
        val pos = p.currentPosition
        val to = (if (next) YtChapters.nextStart(chapters, pos) else YtChapters.prevStart(chapters, pos)) ?: return false
        p.seekTo(to)
        playerView.showController()
        updateChapterLabel()
        return true
    }

    private fun chaptersMenu() {
        if (chapters.isEmpty()) { toast("Ten film nie ma rozdziałów"); return }
        val cur = chapterIndex
        playerMenu("Rozdziały", chapters.mapIndexed { i, c ->
            ((if (i == cur) "▶  " else "     ") + clock(c.startMs) + "   " + c.title) to { player?.seekTo(c.startMs); playerView.showController(); updateChapterLabel() }
        })
    }

    // ---------------- prędkość ----------------

    /** Dostępne prędkości (procent). */
    val SPEEDS = YtEngine.SPEEDS
    private fun speedLabel(pct: Int) = (if (pct % 10 == 0) "%.1f×" else "%.2f×").format(java.util.Locale.US, pct / 100f)

    fun setSpeed(pct: Int) {
        Prefs.ytSpeedPct = pct
        player?.setPlaybackSpeed(if (live) 1f else pct / 100f)
        updateButtons()
    }

    private fun speedMenu() {
        if (live) { toast("Transmisja na żywo – prędkość 1.0×"); return }
        val cur = Prefs.ytSpeedPct.takeIf { it in SPEEDS } ?: 100
        playerMenu("Prędkość odtwarzania", SPEEDS.map { pct ->
            ((if (pct == cur) "✔  " else "     ") + speedLabel(pct) + if (pct == 100) "  (normalna)" else "") to { setSpeed(pct) }
        }, PlayerIcon.SPEED)
    }

    // ---------------- jakość, ścieżki dźwięku, napisy (TrackSelectionParameters) ----------------

    /** Grupy ścieżek danego typu z bieżących ścieżek odtwarzacza. */
    private fun groups(type: Int): List<Tracks.Group> = player?.currentTracks?.groups.orEmpty().filter { it.type == type && it.length > 0 }

    /** Dostępne wysokości obrazu (od najwyższej) – menu jakości. */
    fun qualities(): List<Int> = groups(C.TRACK_TYPE_VIDEO).flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).let { f -> VideoQuality.classOf(f.width, f.height) } } }
        .filter { it > 0 }.distinct().sortedDescending()

    /** Klasa bieżącego obrazu (wybrana ścieżka) – 1080, 720…; 0 – nieznana. */
    private fun playingHeight(): Int = groups(C.TRACK_TYPE_VIDEO).firstNotNullOfOrNull { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).let { f -> VideoQuality.classOf(f.width, f.height) } } }
        ?: (YtEngine.player as? androidx.media3.exoplayer.ExoPlayer)?.videoFormat?.let { VideoQuality.classOf(it.width, it.height) } ?: 0

    /**
     * Jakość: 0 = automatycznie (do limitu z Ustawień), inaczej klasa [h] (1080, 720…) – **wymuszona**: ścieżki tej klasy jako
     * nadpisanie wyboru (dawniej sam limit wysokości – odtwarzacz schodził niżej, a pigułka pokazywała inną jakość niż wybrana).
     */
    fun setQuality(h: Int) {
        Prefs.ytQuality = h
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(if (h > 0) VideoQuality.widthOf(h) else Int.MAX_VALUE, if (h > 0) h else YtStreams.maxHeight)
        if (h > 0) groups(C.TRACK_TYPE_VIDEO).firstOrNull()?.let { g ->
            val idx = (0 until g.length).filter { g.getTrackFormat(it).let { f -> VideoQuality.classOf(f.width, f.height) } == h }
            if (idx.isNotEmpty()) b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, idx))
        }
        p.trackSelectionParameters = b.build()
        qualityForced = videoId
        updateButtons()
    }
    /** Film, dla którego wymuszono już zapisaną jakość ([applySavedQuality]). */
    private var qualityForced: String? = null

    /** Nowy film z zapisaną stałą jakością: po poznaniu ścieżek – wymuszenie tej klasy (silnik ustawia tylko limit). */
    private fun applySavedQuality() {
        if (Prefs.ytQuality <= 0 || qualityForced == videoId || groups(C.TRACK_TYPE_VIDEO).isEmpty()) return
        if (Prefs.ytQuality in qualities()) setQuality(Prefs.ytQuality) else qualityForced = videoId
    }

    /** Etykieta pigułki jakości – ta sama co zaznaczenie w oknie „Jakość obrazu”: stała – wybrana klasa, auto – „Auto 1080p”. */
    fun qualityPillText(fps: Float = 0f): String {
        val playing = playingHeight()
        val fixed = Prefs.ytQuality.takeIf { it > 0 && it in qualities() }
        return if (fixed != null) VideoQuality.label(fixed, fps) else if (playing > 0) "Auto " + VideoQuality.label(playing, fps) else ""
    }

    private fun qualityMenu() {
        val qs = qualities()
        if (qs.isEmpty()) { toast("Jakość niedostępna dla tego filmu"); return }
        val cur = Prefs.ytQuality.takeIf { it in qs } ?: 0
        playerMenu(icon = PlayerIcon.QUALITY, title = "Jakość obrazu", items = listOf((if (cur == 0) "✔  " else "     ") + "Automatycznie" + (playingHeight().takeIf { it > 0 }?.let { " (teraz ${VideoQuality.label(it)})" } ?: "") to { setQuality(0) }) +
            qs.map { h -> ((if (cur == h) "✔  " else "     ") + VideoQuality.label(h) + if (h in 1080..1440) " HD" else "") to { setQuality(h) } })
    }

    /** Opis ścieżki: nazwa z manifestu, język albo numer. */
    private fun label(f: androidx.media3.common.Format, i: Int): String =
        f.label?.ifBlank { null } ?: f.language?.takeIf { it.isNotBlank() && it != "und" }?.let { java.util.Locale.forLanguageTag(it).getDisplayName(java.util.Locale("pl")) } ?: "Ścieżka ${i + 1}"

    /** Wybór ścieżki [type] z grupy [g] (null – wyłączenie, tylko napisy). */
    fun selectTrack(type: Int, g: Tracks.Group?, index: Int = 0) {
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
        if (g == null) b.setTrackTypeDisabled(type, true)
        else b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, index))
        if (type == C.TRACK_TYPE_TEXT) Prefs.ytSubLang = g?.getTrackFormat(index)?.language.orEmpty()
        p.trackSelectionParameters = b.build()
        updateButtons()
    }

    private fun audioMenu() {
        val gs = groups(C.TRACK_TYPE_AUDIO)
        if (gs.size < 2) { toast("Ten film ma jedną ścieżkę dźwięku" + (gs.firstOrNull()?.let { " (${label(it.getTrackFormat(0), 0)})" } ?: "")); return }
        playerMenu(icon = PlayerIcon.AUDIO, title = "Ścieżka dźwięku", items = gs.mapIndexed { i, g ->
            ((if (g.isSelected) "✔  " else "     ") + label(g.getTrackFormat(0), i)) to { selectTrack(C.TRACK_TYPE_AUDIO, g) }
        })
    }

    private fun subtitlesMenu() {
        val gs = groups(C.TRACK_TYPE_TEXT)
        if (gs.isEmpty()) { toast("Brak napisów dla tego filmu"); return }
        val anyOn = gs.any { it.isSelected }
        playerMenu(icon = PlayerIcon.CC, title = "Napisy", items = listOf((if (!anyOn) "✔  " else "     ") + "Wyłączone" to { selectTrack(C.TRACK_TYPE_TEXT, null) }) +
            gs.mapIndexed { i, g -> ((if (g.isSelected) "✔  " else "     ") + label(g.getTrackFormat(0), i)) to { selectTrack(C.TRACK_TYPE_TEXT, g) } })
    }

    private fun updateButtons() {
        queueBtn.text = "Następne" + StubeQueue.cached.size.takeIf { it > 0 }?.let { " ($it)" }.orEmpty()
        autoplayBtn.text = autoplayLabel()
        pipBtn.visibility = if (pipSupported && !YtEngine.audioOnly) View.VISIBLE else View.GONE
        channelBtn.visibility = if (channelAvailable) View.VISIBLE else View.GONE
        audioOnlyBtn.text = if (YtEngine.audioOnly) "Obraz" else "Tylko dźwięk"
        if (v2c != null) { v2Buttons(); refreshPortraitActions() }
        updateUpNext()
        updateShelf()
        updateStage()
    }

    // ---------------- autoodtwarzanie i półka muzyczna ----------------

    private fun autoplayLabel() = "Autoodtwarzanie: " + if (Prefs.ytAutoplay) "wł." else "wył."

    /** Przełącznik autoodtwarzania (pasek opcji, półka muzyczna, MENU) – działa od razu, także dla gry w tle. */
    fun toggleAutoplay() {
        Prefs.ytAutoplay = !Prefs.ytAutoplay
        if (!Prefs.ytAutoplay) cancelAutoplay()
        autoplayBtn.text = autoplayLabel(); shelfAutoplay.text = autoplayLabel(); if (v2c != null) v2Buttons()
        playerView.showController()
    }

    private fun buildShelf(): View {
        shelf = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(Ui.dp(40), Ui.dp(28), Ui.dp(40), 0)
            // ciemny gradient od góry: kontrolki środka paska nie prześwitują spod półki
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xE6000000.toInt(), 0xF0000000.toInt()))
            clipChildren = false; clipToPadding = false }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        head.addView(TextView(this).apply { text = "Następne utwory"; setTextColor(Color.WHITE); textSize = 17f; typeface = Ui.typeface(android.graphics.Typeface.BOLD)
            setShadowLayer(6f, 0f, 1f, Color.BLACK) }, LinearLayout.LayoutParams(0, -2, 1f))
        shelfAutoplay = PlayerChrome.button(this, PlayerIcon.AUTOPLAY, autoplayLabel()) { toggleAutoplay() }
        head.addView(shelfAutoplay)
        shelf.addView(head, LinearLayout.LayoutParams(-1, -2))
        shelfRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(Ui.dp(4), Ui.dp(10), Ui.dp(4), Ui.dp(8)) }
        shelf.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; clipChildren = false; clipToPadding = false
            isSmoothScrollingEnabled = true; addView(shelfRow) }, LinearLayout.LayoutParams(-1, -2))
        return shelf
    }

    /** Kafelek propozycji: miniatura 16:9, tytuł i wykonawca; OK – od razu ten utwór. */
    private fun shelfTile(v: YtVideo): View {
        val w = Ui.dp(196); val h = Ui.dp(110)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; isFocusable = true; isClickable = true; setPadding(Ui.dp(4), Ui.dp(4), Ui.dp(4), Ui.dp(6))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { cornerRadius = Ui.dp(12).toFloat(); setColor(0x26FFFFFF); setStroke(Ui.dp(3), if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else Color.WHITE) })   // (v2) ramka fokusu karuzeli
                addState(intArrayOf(), GradientDrawable().apply { cornerRadius = Ui.dp(12).toFloat(); setColor(Color.TRANSPARENT) })
            }
            setOnClickListener { cancelAutoplay(); playNow(v) }
            setOnFocusChangeListener { x, has -> Ui.focusZoom(x, has, 1.07f) }
            contentDescription = v.title
        }
        val img = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0x33FFFFFF) }
        Ui.roundClip(img, Ui.dp(8).toFloat())
        // rozmiar widoku (dawniej połowa – rozmyta miniatura) i mały wariant adresu miniatury dla kafelków ≤ 400 px
        if (v.thumb.isNotBlank()) img.load(STubeScreen.thumbUrl(v.thumb, w)) { crossfade(false); size(w, h); scale(coil.size.Scale.FILL) }
        box.addView(img, LinearLayout.LayoutParams(w, h))
        box.addView(TextView(this).apply { text = v.title; setTextColor(Color.WHITE); textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(Ui.dp(2), Ui.dp(6), 0, 0) }, LinearLayout.LayoutParams(w, -2))
        box.addView(TextView(this).apply { text = v.channel; setTextColor(0xFFBBBBBB.toInt()); textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(Ui.dp(2), 0, 0, 0) }, LinearLayout.LayoutParams(w, -2))
        return box
    }

    /**
     * Półka propozycji (muzyka, zwykły odtwarzacz): domyślnie schowana; pod paskiem postępu jest uchwyt „⌃” (▼ z kontrolek),
     * a OK / ▼ na nim wysuwa półkę od dołu. Znika razem z paskiem. W widoku muzycznym propozycje są po prawej stronie ekranu.
     */
    private fun updateShelf() {
        if (!::shelf.isInitialized) return
        val avail = isMusic && suggestions.isNotEmpty() && playerView.isControllerFullyVisible && !isInPip && !stageShown
        if (!avail) shelfOpen = false
        val show = avail && shelfOpen
        if (show && shelfFor != videoId) {
            shelfFor = videoId
            shelfRow.removeAllViews()
            suggestions.take(SHELF_MAX).forEach { shelfRow.addView(shelfTile(it), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(14) }) }
        }
        if (show && shelf.visibility != View.VISIBLE) {
            shelf.visibility = View.VISIBLE
            shelf.translationY = Ui.dp(220).toFloat(); shelf.alpha = 0f
            shelf.animate().translationY(0f).alpha(1f).setDuration(220).start()
        } else if (!show) { shelf.animate().cancel(); shelf.translationY = 0f; shelf.alpha = 1f; shelf.visibility = View.GONE }
        shelfHandle.visibility = if (avail && !shelfOpen) View.VISIBLE else View.GONE
        // (v2) uchwyt nad pływającym panelem sterowania (nie nachodzi na pigułki)
        if (v2c != null && !portraitActive) (shelfHandle.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> val m = (v2c?.panel?.height ?: 0) + Ui.dp(28); if (lp.bottomMargin != m) { lp.bottomMargin = m; shelfHandle.layoutParams = lp } }
        // (7.40, v2) półka nad dwuwierszowym panelem (wyższy niż dawny jednowierszowy)
        if (v2c != null && !portraitActive) (shelf.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> val m = maxOf(Ui.dp(96), (v2c?.panel?.height ?: 0) + Ui.dp(28)); if (lp.bottomMargin != m) { lp.bottomMargin = m; shelf.layoutParams = lp } }
        if (show) upNextLabel.hide()
    }

    /** Wysuwa półkę od dołu i zaznacza ostatnio wybrany kafelek. */
    fun openShelf() {
        shelfOpen = true; shelfFor = null; updateShelf()
        playerView.showController()
        (shelfRow.getChildAt(shelfFocus.coerceIn(0, maxOf(0, shelfRow.childCount - 1))) ?: shelfAutoplay).requestFocus()
    }

    /** Chowa półkę; fokus wraca na uchwyt. */
    fun closeShelf() {
        shelfOpen = false; updateShelf()
        if (shelfHandle.visibility == View.VISIBLE) shelfHandle.requestFocus()
    }

    /** Odliczanie autoodtwarzania po końcu filmu (panel propozycji otwarty; dowolny klawisz – anulowanie). */
    private var autoplayAt = 0L
    val autoplayPending get() = autoplayAt > 0
    private val autoplayTick = object : Runnable {
        override fun run() {
            val next = suggestions.firstOrNull() ?: run { cancelAutoplay(); return }
            val left = ((autoplayAt - android.os.SystemClock.uptimeMillis()) / 1000).toInt()
            if (left <= 0) { autoplayAt = 0; skipLabel.visibility = View.GONE; playNow(next); return }
            skipLabel.text = "Za $left s: ${next.title}\nWSTECZ lub dowolny klawisz – anuluj"
            PlayerChrome.badgeIcon(skipLabel, PlayerIcon.PLAY)
            skipLabel.visibility = View.VISIBLE
            handler.postDelayed(this, 500)
        }
    }

    private fun startAutoplay() {
        if (!Prefs.ytAutoplay || suggestions.isEmpty()) return
        autoplayAt = android.os.SystemClock.uptimeMillis() + AUTOPLAY_MS
        handler.removeCallbacks(autoplayTick); handler.post(autoplayTick)
    }

    private fun cancelAutoplay() {
        if (autoplayAt == 0L) return
        autoplayAt = 0; handler.removeCallbacks(autoplayTick); skipLabel.visibility = View.GONE
    }

    /** „Co następuje”: pierwsza pozycja kolejki (film / kanał TV), a bez kolejki – pierwsza propozycja. */
    private fun updateUpNext() {
        val q = StubeQueue.cached.firstOrNull { !(it.isVideo && it.ref == videoId) }
        val text = when {
            q != null && q.isVideo -> "Co następuje:  ${q.title}" + q.subtitle.ifBlank { null }?.let { "\n$it" }.orEmpty()
            q != null -> {
                val prog = pl.iptv.tv.data.Repository.byKey(q.ref)?.let { pl.iptv.tv.data.Repository.current(it) }
                "Co następuje:  ${q.title}" + (prog?.let { "\n${it.title} • do ${Fmt.time(it.end)}" } ?: "")
            }
            suggestions.isNotEmpty() -> "Proponowane:  ${suggestions.first().title}"
            else -> ""
        }
        upNextText = text
        PlayerChrome.badgeIcon(upNextLabel, if (text.isEmpty()) null else PlayerIcon.NEXT)      // (7.40) rysowana ikona zamiast emoji
        // (7.23) bez pokazywania przy kontrolkach – tylko aktualizacja treści już widocznej pigułki
        if (upNextLabel.shown && text.isNotEmpty()) upNextLabel.text = text else if (text.isEmpty()) upNextLabel.hide()
    }
    private var upNextText = ""

    /**
     * (7.23) Co [UP_NEXT_TICK_MS]: przy [UP_NEXT_FRACTION] długości utworu (raz na utwór, nie transmisja, poza PiP i półką) pigułka
     * „Proponowane / Co następuje” na [UP_NEXT_MS] z ładującym się obramowaniem; po tym czasie znika sama.
     */
    private val upNextTick = object : Runnable {
        override fun run() { checkUpNext(); handler.postDelayed(this, UP_NEXT_TICK_MS) }
    }

    /** [posMs] / [durMs] – pozycja i długość (domyślnie z odtwarzacza; testy podają własne). */
    fun checkUpNext(posMs: Long? = null, durMs: Long? = null) {
        val p = player
        if (live || isInPip || upNextShownFor == videoId) return
        val dur = (durMs ?: p?.duration)?.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        val pos = posMs ?: p?.currentPosition ?: return
        // 10 s przed końcem (krótkie utwory: od [UP_NEXT_FRACTION]) – na [UP_NEXT_MS]
        if (dur - pos > UP_NEXT_MS && pos < dur * UP_NEXT_FRACTION) return
        if (dur - pos > UP_NEXT_MS && dur > UP_NEXT_MS * 4) return
        updateUpNext()
        if (upNextText.isEmpty() || shelfShown) return
        upNextShownFor = videoId
        placeUpNext()
        upNextLabel.start(upNextText)
    }

    /** Pigułka w dolnej części obrazu: w pionie – nad dolną krawędzią przypiętego okna 16:9, w poziomie – nad dolną krawędzią ekranu. */
    private fun placeUpNext() {
        val lp = upNextLabel.layoutParams as FrameLayout.LayoutParams
        if (portraitActive) {
            val pv = playerView.layoutParams as FrameLayout.LayoutParams
            upNextLabel.measure(View.MeasureSpec.makeMeasureSpec(Ui.dp(420), View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
            lp.gravity = Gravity.END or Gravity.TOP
            lp.setMargins(0, (pv.topMargin + pv.height - upNextLabel.measuredHeight - Ui.dp(12)).coerceAtLeast(0), Ui.dp(12), 0)
        } else { lp.gravity = Gravity.END or Gravity.BOTTOM; lp.setMargins(0, 0, Ui.dp(24), if (v2c != null) (v2c?.panel?.height ?: 0) + Ui.dp(32) else Ui.dp(64)) }   // (v2) nad panelem sterowania
        upNextLabel.layoutParams = lp
    }

    /**
     * Pigułka „Następne” na ekranie: OK – następna pozycja od razu, WSTECZ – pigułka znika i otwiera się kolejka odtwarzania
     * (panel „Następne”); zwolnienie klawisza też pochłonięte. Inne klawisze – jak dotąd.
     */
    private var upNextKeyDown = false
    private fun upNextKey(e: KeyEvent): Boolean {
        val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = e.keyCode == KeyEvent.KEYCODE_BACK
        if (e.action == KeyEvent.ACTION_UP && upNextKeyDown && (ok || back)) { upNextKeyDown = false; return true }
        if (!upNextLabel.shown || (!ok && !back) || e.action != KeyEvent.ACTION_DOWN || panel?.isOpen == true) return false
        if (::stage.isInitialized && stage.optionsOpen) return false
        upNextKeyDown = true
        if (ok) playUpNext() else { upNextLabel.hide(); openPanel(TAB_RELATED) }
        return true
    }

    /** Dotknięcie pigułki: następna pozycja kolejki albo pierwsza propozycja – od razu. */
    private fun playUpNext() {
        upNextLabel.hide()
        val q = StubeQueue.cached.firstOrNull { !(it.isVideo && it.ref == videoId) }
        when {
            q != null -> YtEngine.next()
            suggestions.isNotEmpty() -> playNow(suggestions.first())
        }
    }

    // ---------------- widok muzyczny (7.9) ----------------

    /** Widok muzyczny na ekranie: utwór (nie transmisja), włączony ([Prefs.ytMusicView]), poza trybem PiP i oknem awaryjnym. */
    val stageWanted: Boolean get() = Prefs.ytMusicView && !live && (isMusic || stageSticky) && !isInPip && fallbackDialog?.isShowing != true
    /** Widok muzyczny już był na ekranie w tym oknie – zostaje dla kolejnych utworów (autoodtwarzanie, kolejka, poprzedni), także gdy tytuł nie ma znaczników muzyki. */
    private var stageSticky = false
    val stageShown get() = ::stage.isInitialized && stage.visibility == View.VISIBLE
    val stageForTest get() = stage

    private fun stageArtist() = (current?.channel?.ifBlank { null } ?: video.channel).removeSuffix("- Topic").trim()
    private fun stageThumb() = video.thumb.ifBlank { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }

    /** Pokazuje / chowa widok muzyczny wg [stageWanted]; odświeża tytuł, okładkę i listę „Następne”. */
    private fun updateStage() {
        if (!::stage.isInitialized || !::musicBtn.isInitialized) return
        val want = stageWanted
        val was = stage.visibility == View.VISIBLE
        if (want) {
            stageSticky = true
            stage.bind(videoId, titleView.text.toString(), stageArtist(), stageThumb())
            val sig = "$videoId|${StubeQueue.version}|${suggestions.size}"
            if (sig != stageSig) { stageSig = sig; stage.refresh() } else stage.updatePlay()
        }
        if (want != was) {
            stage.visibility = if (want) View.VISIBLE else View.GONE
            applyLook()
            playerView.useController = !want && !isInPip
            if (want) {
                playerView.hideController(); infoBox.visibility = View.GONE; shelf.visibility = View.GONE
                if (panel?.isOpen != true) stage.focusDefault()
            }
        }
        // (v2) Nowoczesny v2: teledysk w szklanej karcie trybu muzycznego – ten sam odtwarzacz (bez nowego strumienia); powrót do
        // zwykłego widoku – obraz wraca na główny PlayerView. Tylko dźwięk / PiP – okładka
        val stageVideo = want && stage.v2Layout && !YtEngine.audioOnly && !isInPip && client != null && !Prefs.ytStagePoster      // „Włącz plakat” – okładka
        val hadVideo = stage.showsVideo
        stage.attachVideo(stageVideo)
        if (hadVideo && !stageVideo) client?.let { playerView.player = null; playerView.player = it.player }
        // widok muzyczny zasłania obraz – dekoder obrazu niepotrzebny (oszczędność); teledysk / zwykły widok włącza go z powrotem
        val bg = want && !stageVideo
        client?.let { if (stageBackground != bg) { stageBackground = bg; it.setBackground(bg || YtEngine.audioOnly) } }
        // przełącznik widoku muzycznego zawsze pod ręką (nie tylko przy tytułach z oznaczeniami muzyki)
        musicBtn.visibility = if (!want && !live && !isInPip) View.VISIBLE else View.GONE
        if (want && was && stage.findFocus() == null && panel?.isOpen != true && fallbackDialog?.isShowing != true) stage.focusDefault()
        // (7.22) panel pionowy: tytuł, kanał, lista „Następne wideo”
        if (portraitActive) portraitPanel?.bind(titleView.text.toString(), (current?.channel?.ifBlank { null } ?: video.channel), videoId)
        // muzyka ↔ teledysk: system (Android 12+) od razu wie, czy przy wyjściu z aplikacji wejść w okno, czy grać w tle
        updateAutoPip()
    }

    /** Przełącznik widoku: muzyka (okładka, kolejka, tekst) ↔ teledysk (zwykły odtwarzacz wideo z paskiem). */
    fun setMusicView(on: Boolean) {
        Prefs.ytMusicView = on
        if (on) stageSticky = true
        updateStage()
        if (on) playerView.hideController() else playerView.showController()
    }

    /** (v2) Głośność sprzed wyciszenia (przycisk „Wyciszenie” w trybie muzycznym w pionie). */
    private var mutedVolume = 1f
    private val stageHost = object : YtMusicStage.Host {
        override val player: Player? get() = this@YtPlayerActivity.player
        override fun playPause() { player?.let { if (it.isPlaying) it.pause() else it.play() }; stage.updatePlay() }
        override fun previous() { YtEngine.previous(this@YtPlayerActivity) }
        override fun next() { YtEngine.next() }
        override fun shuffle(): Boolean {
            YtEngine.shuffle = !YtEngine.shuffle
            if (YtEngine.shuffle) lifecycleScope.launch { StubeQueue.shuffle(); stageSig = ""; updateStage() }
            toast(if (YtEngine.shuffle) "Losowa kolejność włączona" else "Losowa kolejność wyłączona")
            return YtEngine.shuffle
        }
        override fun repeat(): Boolean {
            YtEngine.repeatOne = !YtEngine.repeatOne
            toast(if (YtEngine.repeatOne) "Powtarzanie utworu" else "Powtarzanie wyłączone")
            return YtEngine.repeatOne
        }
        override fun toVideo() = setMusicView(false)
        override fun options() = optionsMenu()
        override fun screensaver() = showAmbient()
        // (v2) tryb muzyczny w pionie: wstecz, Cast, wyciszenie, ♡ (Do obejrzenia później), udostępnij
        override fun back() = onBackPressedDispatcher.onBackPressed()
        override fun cast() = castClick()
        override fun toggleMute(): Boolean { val p = player ?: return false; if (p.volume > 0f) { mutedVolume = p.volume; p.volume = 0f } else p.volume = mutedVolume.takeIf { it > 0f } ?: 1f; return p.volume == 0f }
        override fun like(): Boolean { lifecycleScope.launch { if (pl.iptv.tv.data.StubeHistory.addWatchLater(video)) toast("Dodano do „Do obejrzenia później”") }; return true }
        override fun share() { ShareLinks.share(this@YtPlayerActivity, titleView.text.toString(), ShareLinks.youtube(videoId, YtEngine.player?.currentPosition ?: 0)) }
        // (v2) plakat / teledysk w karcie, wyszukiwanie w oknie kolejki i dodawanie (jak „Dodaj do kolejki” w pionie)
        override fun posterChanged() = updateStage()
        override suspend fun search(q: String): List<YtVideo> = YtKeyless.search(q)
        override fun addToQueue(v: YtVideo, next: Boolean) { lifecycleScope.launch {
            StubeQueue.add(QueueItem.of(v), next = next)
            toast(if (next) "Odtworzy się następnie: ${v.title}" else "Dodano do kolejki: ${v.title}")
            stageSig = ""; updateStage(); updateButtons() } }
        override fun pick(e: YtMusicStage.Entry) {
            val q = e.queue
            if (q != null) lifecycleScope.launch {
                StubeQueue.remove(q.id)
                if (q.isVideo) playNow(q.toVideo()) else { QueueUi.play(this@YtPlayerActivity, q); YtEngine.stop(); finish() }
            } else e.video?.let { playNow(it) }
        }
        override fun playNext(e: YtMusicStage.Entry) {
            val item = e.queue ?: e.video?.let { QueueItem.of(it) } ?: return
            lifecycleScope.launch {
                StubeQueue.add(item, next = true)                             // ta sama operacja co „Odtwórz jako następny” w menu
                toast("Odtworzy się następnie: ${e.title}")
                stageSig = ""; updateStage(); updateButtons() }
        }
        override fun remove(e: YtMusicStage.Entry) {
            val q = e.queue; val v = e.video
            lifecycleScope.launch {
                if (q != null) StubeQueue.remove(q.id)
                if (v != null) {
                    // odrzucony utwór: kara dla wykonawcy / gatunku, kolejka dopasowuje się w tle (podobne znikają), propozycje go nie pokażą
                    pl.iptv.tv.data.StubeTaste.recordDislike(v.id, v.title, v.channel)
                    runCatching { YtEngine.adaptQueue(v) }
                }
                stageSig = ""; updateStage()
            }
        }
        /** Bieżący utwór, potem kolejka STube / TV; pusta kolejka – propozycje (podobne utwory). */
        override fun entries(): List<YtMusicStage.Entry> {
            val cur = YtMusicStage.Entry(titleView.text.toString(), stageArtist(), stageThumb(), video, current = true)
            val queued = StubeQueue.cached.filter { !(it.isVideo && it.ref == videoId) }.map { YtMusicStage.Entry(it.title, it.subtitle, it.thumb, if (it.isVideo) it.toVideo() else null, it) }
            // (7.34) kolejka, a pod nią propozycje (bez pozycji już w kolejce) – dodanie utworu „jako następny” nie chowa reszty listy;
            // kolejność zgodna z odtwarzaniem: najpierw kolejka, po niej propozycje
            val inQueue = queued.mapNotNullTo(HashSet()) { it.video?.id }
            val rest = suggestions.filter { it.id != videoId && it.id !in inQueue }.take(25).map { YtMusicStage.Entry(it.title, it.channel, it.thumb, it) }
            return listOf(cur) + queued + rest
        }
        override fun wantLyrics() {
            val id = videoId; val title = titleView.text.toString(); val ch = stageArtist()
            val sec = (player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L) / 1000
            lifecycleScope.launch {
                val t = YtLyrics.find(title, ch, sec, id)
                if (videoId == id && ::stage.isInitialized) { stage.setLyricDelay(YtLyrics.delayFor(id)); stage.setLyrics(t); YtLyrics.shown(id, t) }
                // (po 7.46) dopasowanie do napisów tego filmu – podmiana, gdy się uda (tekst widać od razu, synchronizacja po chwili)
                val a = alignLyrics(id, t, sec)
                if (a !== t && videoId == id && ::stage.isInitialized) { stage.setLyrics(a); YtLyrics.shown(id, a) }
            }
        }
        override fun lyricDelayChanged(ms: Long) { YtLyrics.saveDelay(videoId, ms) }
        override fun skippedBefore(posMs: Long): Long = YtEngine.skippedBefore(posMs, segments)
    }

    // ---------------- obraz w obrazie (PiP) ----------------

    // ---------------- (7.22) telefon pionowo (9:16) ----------------

    private var rootView: FrameLayout? = null
    /** Panel pod obrazem w pionie (null przed onCreate). */
    var portraitPanel: YtPortraitPanel? = null; private set
    /** Układ pionowy: wyłącznie telefon / tablet trzymany pionowo, poza oknem PiP (TV i poziomo – bez zmian). */
    val portraitActive: Boolean get() = MobilePortraitScaffold.active(this) && !isInPip
    /** Układ widoku muzycznego (szeroki / pionowy), w którym go zbudowano – po obrocie budowany od nowa. */
    private var stageWideBuilt: Boolean? = null
    private fun wideNow() = resources.displayMetrics.let { it.widthPixels >= it.heightPixels * 1.15f }

    /**
     * Telefon (nie TV): obrót także do pionu, gdy w Ustawieniach → Wygląd wybrano orientację pionową / automatyczną
     * ([Prefs.orientation] 1 / 2); domyślnie jak dotąd – tylko poziomo. Ekran ma `configChanges` – obrót nie tworzy go od nowa,
     * a film gra dalej w usłudze ([YtEngine]) bez ponownego startu strumienia.
     */
    private fun applyOrientationRequest() {
        OrientationPolicy.apply(this)   // (7.23) wspólna polityka – także przed onCreate (IptvApp), manifest „behind”
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationLayout()
    }

    /**
     * Pion: obraz 16:9 przypięty u góry (pod paskiem stanu), pod nim [YtPortraitPanel] z paskiem akcji przeniesionym z nakładki.
     * Poziom / TV / PiP: dawny układ (obraz na cały ekran, tytuł i przyciski w nakładce). Ten sam odtwarzacz i widok obrazu.
     */
    fun applyOrientationLayout() {
        val panel = portraitPanel ?: return
        if (portraitActive) {
            val top = rootView?.let { r -> androidx.core.view.ViewCompat.getRootWindowInsets(r)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top } ?: 0
            val videoH = resources.displayMetrics.widthPixels * 9 / 16
            playerView.layoutParams = FrameLayout.LayoutParams(-1, videoH, Gravity.TOP).apply { topMargin = top }
            // (7.22) jednolity pasek ikon w strefie kciuka (pełne opcje – „Jakość” → „Więcej opcji”)
            if (panel.actions.childCount == 0) panel.actions.addView(PortraitPlayerUi.bar(this, portraitIcons()), FrameLayout.LayoutParams(-1, -2))
            PortraitPlayerUi.bindCast(panel.actions)
            PortraitPlayerUi.bindCast(panel.actions)
            panel.layoutParams = FrameLayout.LayoutParams(-1, -1).apply { topMargin = top + videoH }
            panel.visibility = View.VISIBLE
            infoBox.visibility = View.GONE
            panel.bind(titleView.text.toString(), (current?.channel?.ifBlank { null } ?: video.channel), videoId)
        } else {
            playerView.layoutParams = FrameLayout.LayoutParams(-1, -1)
            panel.visibility = View.GONE; panel.titleView.text = ""; panel.channelView.text = ""     // bez zdublowanego tytułu poza pionem
        }
        placeV2()      // (v2) panel sterowania: pion – pod wideo, poziom – w kontrolerze
        rebuildStageIfNeeded()
    }

    /** Widok muzyczny po obrocie: układ szeroki ↔ pionowy (duża okładka, sterowanie w zasięgu kciuka) – nowy widok, ten sam silnik. */
    private fun rebuildStageIfNeeded() {
        if (!::stage.isInitialized) return
        val wide = wideNow()
        val built = stageWideBuilt ?: wide.also { stageWideBuilt = it }
        if (wide == built) return
        stageWideBuilt = wide
        val root = rootView ?: return
        val idx = root.indexOfChild(stage).takeIf { it >= 0 } ?: return
        stage.closeOptions(refocus = false)       // (7.23) okno opcji mogło być otwarte nad wideo (w rootView)
        root.removeView(stage)
        stage = newStage()
        root.addView(stage, idx, FrameLayout.LayoutParams(-1, -1))
        stageSig = ""
        updateStage()
    }

    /** Ostatnio otwarty arkusz (testy). */
    var lastSheet: PortraitSheet? = null; private set

    /**
     * (7.22 / 7.23) Pasek ikon w pionie – dokładnie: Muzyka, Tekst, Opcje odtwarzania (to samo okno co ☰ w widoku muzycznym), Obróć.
     * „Silnik” usunięty (ustawienia silnika – Ustawienia → Odtwarzanie).
     */
    // ---------------- (7.25) przesyłanie (Cast) ----------------

    /** Odtwarzanie lokalne STube (silnik w usłudze): pauza / wznowienie od pozycji z odbiornika. */
    val castLocal = object : CastHub.Local {
        // (7.28) przesyłanie: lokalny odtwarzacz zatrzymany (bez równoległego pobierania), wznowienie – prepare od pozycji z odbiornika
        override fun pause() { YtEngine.player?.let { p -> p.pause(); p.stop() } }
        override fun resume(positionMs: Long) { YtEngine.player?.let { p -> if (positionMs > 0 && !YtEngine.live) p.seekTo(positionMs)
            if (p.playbackState == androidx.media3.common.Player.STATE_IDLE) p.prepare(); p.play() } }
        // (7.28) pilot Cast: kolejka STube – następny / poprzedni / wybór pozycji (wczytanie w silniku → engineListener.onLoaded → switchMedia)
        override fun next(): Boolean { YtEngine.next(); return true }
        override fun previous(): Boolean { YtEngine.previous(this@YtPlayerActivity); return true }
        override val itemsTitle: String get() = "Kolejka"
        override fun items(): List<CastHub.Item> = pl.iptv.tv.data.StubeQueue.cached.filter { it.isVideo }.map { q ->
            CastHub.Item(q.title.ifBlank { q.ref }, q.ref == YtEngine.video?.id) {
                lifecycleScope.launch { pl.iptv.tv.data.StubeQueue.remove(q.id) }
                YtEngine.load(this@YtPlayerActivity, q.toVideo(), fromStart = true)
            }
        }
    }

    /**
     * Bieżący film: transmisja na żywo – HLS / DASH, film – strumień z obrazem i dźwiękiem (odbiorniki Cast nie łączą osobnych
     * ścieżek obrazu i dźwięku z YouTube). Brak takiego strumienia – [CastHub.Unsupported] z komunikatem.
     */
    fun castMedia(): CastHub.Media? {
        val v = YtEngine.video ?: return null
        val p = YtEngine.playable ?: return null
        val title = p.title.ifBlank { v.title }
        val image = "https://i.ytimg.com/vi/${v.id}/hqdefault.jpg"
        return when (p) {
            is YtPlayable.Live -> {
                val url = p.hlsUrl ?: p.dashUrl ?: return null
                CastHub.Media(url, title, v.channel, if (p.hlsUrl != null) "application/x-mpegURL" else "application/dash+xml", live = true, image = image)
            }
            is YtPlayable.Muxed -> CastHub.Media(p.stream.url, title, p.channel.ifBlank { v.channel }, "video/mp4", image = image, positionMs = YtEngine.player?.currentPosition ?: 0)
            is YtPlayable.Split -> {
                val m = p.muxed ?: throw CastHub.Unsupported("Ten film YouTube ma tylko osobny obraz i dźwięk – odbiornik Cast go nie odtworzy")
                CastHub.Media(m.url, title, p.channel.ifBlank { v.channel }, "video/mp4", image = image, positionMs = YtEngine.player?.currentPosition ?: 0)
            }
        }
    }

    private fun castClick() {
        // (Po 7.43) telefon: obok Cast / DLNA – telewizor z YouTube połączony kodem (film pobiera sam telewizor, więc działa też
        // dla filmów z osobnym obrazem i dźwiękiem, których odbiornik Cast nie odtworzy)
        if (Tutorial.isTv(this) || CastHub.casting || !pl.iptv.tv.BuildConfig.FULL_EDITION) { CastHub.click(this, CastHub.Kind.STUBE, castLocal) { castMedia() }; return }
        CardSheet.actions(this, "Przesyłaj", listOf(
            CardSheet.Action(pl.iptv.tv.data.YtLoungeRemote.TITLE, PlayerIcon.TVSET, "Telewizor z aplikacją YouTube albo STube – bez Cast", "cast:code") { tvCode() },
            CardSheet.Action("Google Cast / DLNA", PlayerIcon.CAST, "Odbiorniki w tej samej sieci Wi-Fi", "cast:cast") { CastHub.click(this, CastHub.Kind.STUBE, castLocal) { castMedia() } }))
    }

    /** Bieżący film na telewizor sparowany kodem; po przyjęciu lokalne odtwarzanie wstrzymane. */
    fun tvCode() {
        val q = pl.iptv.tv.data.StubeQueue.cached.filter { it.isVideo }.map { it.ref }
        YtRemoteUi.open(this, YtRemoteUi.Now(videoId, YtEngine.player?.currentPosition ?: 0L, q) { runCatching { YtEngine.player?.pause() } })
    }

    private fun portraitIcons() = listOfNotNull(
        // (v2) Muzyka i Tekst – ikony pod tytułem, na belce bez powtórzeń
        if (ModernV2.active) null else PortraitPlayerUi.Icon("music", PlayerIcon.MUSIC, "Muzyka") { setMusicView(!stageShown) },
        if (ModernV2.active) null else PortraitPlayerUi.Icon("lyrics", PlayerIcon.LYRICS, "Tekst") { if (stageShown) stage.selectTab(YtMusicStage.TAB_LYRICS) else portraitPanel?.toggleLyrics() },
        PortraitPlayerUi.Icon("options", PlayerIcon.CHAPTERS, "Opcje odtwarzania") { showMusicOptions() },
        PortraitPlayerUi.Icon("cast", PlayerIcon.CAST, "Przesyłaj") { castClick() },
        PortraitPlayerUi.Icon("rotate", PlayerIcon.ROTATE, "Obróć") { PortraitPlayerUi.rotateToLandscape(this) },
    )

    /**
     * (7.23) Wybrany w wyszukiwarce „Dodaj do kolejki” utwór [v]: „Dodaj” (na koniec kolejki) albo „Dodaj i odtwórz następnie”
     * (zaraz za bieżącym, po wcześniej dodanych w ten sposób – [StubeQueue.add] z next). Po wyborze – [onAdded] (czyszczenie pola).
     */
    fun queueChoiceSheet(v: YtVideo, onAdded: () -> Unit): PortraitSheet {
        val s = PortraitSheet(this, v.title.ifBlank { "Dodaj do kolejki" })
        if (v.channel.isNotBlank()) s.info(v.channel)
        fun add(next: Boolean) = lifecycleScope.launch {
            StubeQueue.add(QueueItem.of(v), next = next)
            toast(if (next) "Odtworzy się następnie: ${v.title}" else "Dodano do kolejki: ${v.title}")
            onAdded()
            stageSig = ""; updateStage(); updateButtons()
        }
        s.action(QUEUE_ADD) { add(false) }
        s.action(QUEUE_ADD_NEXT) { add(true) }
        s.show(); lastSheet = s; return s
    }

    private val portraitHost = object : YtPortraitPanel.Host {
        override fun entries() = stageHost.entries()
        override fun pick(e: YtMusicStage.Entry) = stageHost.pick(e)
        override fun playNext(e: YtMusicStage.Entry) = stageHost.playNext(e)
        override fun remove(e: YtMusicStage.Entry) = stageHost.remove(e)
        override fun next() = stageHost.next()
        override fun openMusic() = setMusicView(true)
        override fun positionMs() = player?.currentPosition ?: 0L
        override fun seekTo(ms: Long) { player?.seekTo(ms) }
        override suspend fun lyrics(): YtLyrics.Result? {
            val sec = (player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L) / 1000
            val id = videoId
            return alignLyrics(id, YtLyrics.find(titleView.text.toString(), stageArtist(), sec, id), sec)
        }
        override fun lyricDelayMs() = YtLyrics.delayFor(videoId)
        override suspend fun search(q: String): List<YtVideo> = YtKeyless.search(q)
        override fun searchPicked(v: YtVideo, onAdded: () -> Unit) { queueChoiceSheet(v, onAdded) }
    }

    val pipSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private val isInPip get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    /** Pływające okno w rogu: film gra dalej, a menu IPTV / STube można przeglądać pod spodem. */
    fun enterPip(): Boolean {
        if (trailerMode) return false                    // (7.20) zwiastun Stremio – bez pływającego okna
        if (!pipSupported) { toast("Obraz w obrazie niedostępny na tym urządzeniu"); return false }
        playerView.hideController()
        val ratio = player?.videoSize?.let { v -> if (v.width > 0 && v.height > 0) Rational(v.width, v.height) else null } ?: Rational(16, 9)
        val safe = ratio.toFloat().let { if (it > 2.39f) Rational(239, 100) else if (it < 1 / 2.39f) Rational(100, 239) else ratio }
        return runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(safe).build()) }.getOrDefault(false)
    }

    /**
     * (7.5) Telefon / tablet: wyjście z aplikacji (HOME, gest) w trakcie filmu – od razu pływające okno (jak YouTube).
     * Nie na TV, nie w trybie samego dźwięku (wtedy gra w tle z powiadomieniem) i nie w pauzie.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (autoPipAllowed()) enterPip()
    }

    /**
     * Tryb muzyczny na ekranie (okładka / tekst / kolejka) – wyjście z aplikacji = samo odtwarzanie w tle (usługa +
     * powiadomienie), bez pływającego okna; okno tylko w trybie teledysku (zwykły odtwarzacz wideo).
     */
    private val musicMode get() = stageShown || stageWanted

    private fun autoPipAllowed() = !trailerMode && pipSupported && !Tutorial.isTv(this) && !YtEngine.audioOnly && !musicMode && !isInPip && player?.isPlaying == true

    /** Android 12+: płynne przejście w okno przy wyjściu z aplikacji (system animuje przejście zamiast przełączenia). */
    private fun updateAutoPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !pipSupported || Tutorial.isTv(this)) return
        runCatching { setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(autoPipAllowed()).build()) }
    }

    /**
     * (7.5) Tylko dźwięk (telefon): ścieżka obrazu wyłączona w silniku (dekoder obrazu zwolniony – mniej baterii, bez błędów
     * dekodera przy wyłączonym ekranie), powierzchnia obrazu odpięta; ekran może zgasnąć – dźwięk gra dalej w usłudze
     * z powiadomieniem (odtwórz / pauza, poprzedni / następny, zatrzymaj).
     */
    fun toggleAudioOnly() {
        YtEngine.audioOnly = !YtEngine.audioOnly
        client?.setBackground(YtEngine.audioOnly)
        applyAudioOnlyView()
        updateButtons(); updateAutoPip(); keepScreen()
        toast(if (YtEngine.audioOnly) "Tylko dźwięk – możesz wyłączyć ekran, film gra dalej" else "Obraz włączony")
    }

    /** Powierzchnia obrazu: w trybie samego dźwięku schowana (zwolniona), status z tytułem zamiast obrazu. */
    private fun applyAudioOnlyView() {
        val on = YtEngine.audioOnly
        playerView.videoSurfaceView?.visibility = if (on) View.INVISIBLE else View.VISIBLE
        if (on) { status.visibility = View.VISIBLE; status.text = "♪ " + video.title.ifBlank { "STube" } + "\n\nTylko dźwięk" }
        else if (status.text.endsWith("Tylko dźwięk")) status.visibility = View.GONE
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        // w oknie PiP: sam obraz (bez paska i nakładek); powrót – pełny odtwarzacz
        playerView.useController = !inPip && !stageShown
        updateStage()
        if (inPip) { infoBox.visibility = View.GONE; upNextLabel.hide(); panel?.close(); hideAmbient() }
        // okno PiP zamknięte (✕) – koniec odtwarzania; rozwinięte – ekran wraca do zwykłego trybu
        else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) { YtEngine.stop(); finish() }
        // (7.22) PiP – sam obraz; powrót – układ pionowy / poziomy wg orientacji
        applyOrientationLayout()
    }

    // ---------------- korektor ----------------

    /**
     * Panel dźwięku: presety (rząd przycisków) i suwaki pasm – ▲▼ między elementami, ◄► zmienia pasmo o 1 dB
     * (zmiana pasma = preset „Własny”). Dźwięk zmienia się od razu, film gra dalej.
     */
    fun eqPanel(): AlertDialog? {
        val s = eq
        if (s == null || !s.available || s.bands == 0) { toast("Korektor dźwięku niedostępny na tym urządzeniu"); return null }
        val presetViews = mutableListOf<TextView>()
        val bars = mutableListOf<android.widget.SeekBar>(); val values = mutableListOf<TextView>()
        var syncing = false
        fun refresh() {
            syncing = true
            presetViews.forEachIndexed { i, v -> v.text = (if (i == Prefs.ytEqPreset) "✔ " else "") + YtEq.PRESETS[i] }
            s.current().forEachIndexed { b, mb -> bars.getOrNull(b)?.progress = (mb - s.min) / YtEq.STEP_MB; values.getOrNull(b)?.text = YtEq.dbLabel(mb) }
            updateButtons()
            syncing = false
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(20), Ui.dp(6), Ui.dp(20), Ui.dp(4)) }
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        YtEq.PRESETS.indices.forEach { i ->
            presets.addView(TextView(this).apply {
                tag = "item"; textSize = 16f; isFocusable = true; isClickable = true; setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(8))
                setOnClickListener {
                    if (i == YtEq.CUSTOM && Prefs.ytEqCustom.isEmpty()) Prefs.ytEqCustom = s.current()
                    Prefs.ytEqPreset = i; s.apply(i); refresh()
                }
            }.also { presetViews += it }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) })
        }
        box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(presets) })
        box.addView(TextView(this).apply { tag = "text2"; textSize = 14f; text = "Pasma: ▲▼ wybór, ◄► ±1 dB"; setPadding(0, Ui.dp(12), 0, Ui.dp(4)) })
        val focusBg = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { setColor(Ui.withAlpha(Ui.focus, 0x60)); cornerRadius = Ui.dp(10).toFloat() })
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        s.centersHz.forEachIndexed { b, hz ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(2), 0, Ui.dp(2)) }
            row.addView(TextView(this).apply { text = YtEq.hzLabel(hz); textSize = 16f }, LinearLayout.LayoutParams(Ui.dp(88), -2))
            val value = TextView(this).apply { textSize = 16f; gravity = Gravity.END }
            val bar = android.widget.SeekBar(this).apply {
                max = (s.max - s.min) / YtEq.STEP_MB; keyProgressIncrement = 1; isFocusable = true
                background = focusBg.constantState?.newDrawable()?.mutate()
                setPadding(Ui.dp(16), Ui.dp(14), Ui.dp(16), Ui.dp(14))
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.accent or 0xFF000000.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(Ui.accent or 0xFF000000.toInt())
                contentDescription = YtEq.hzLabel(hz)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                        if (syncing) return
                        s.setBand(b, s.min + progress * YtEq.STEP_MB); refresh()
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
                })
            }
            row.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(value, LinearLayout.LayoutParams(Ui.dp(72), -2))
            bars += bar; values += value
            box.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        Ui.style(box)
        refresh()
        val d = Ui.dialog(this).setTitle("Dźwięk – korektor")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setNeutralButton("Płaski") { _, _ -> Prefs.ytEqPreset = YtEq.FLAT; s.apply(YtEq.FLAT); updateButtons() }
            .setPositiveButton("Zamknij", null)
            .create()
        d.show()
        // fokus na wybranym presecie – od razu ◄► między presetami, ▼ do suwaków
        presetViews.getOrNull(Prefs.ytEqPreset)?.let { v -> v.requestFocus(); d.window?.decorView?.post { v.requestFocus() } }
        eqDialog = d
        return d
    }

    /** Okno korektora (testy). */
    var eqDialog: AlertDialog? = null; private set

    /** Menu wyboru: w widoku muzycznym – okno w stylu widoku ([YtMusicStage.showOptions]), inaczej zwykłe okno systemowe z motywem. */
    private fun playerMenu(title: String, items: List<Pair<String, () -> Unit>>, icon: String = PlayerIcon.CHAPTERS) {
        // (7.40) podmenu okna „Opcje wideo”: to samo okno w stylu motywu; po wyborze i po WSTECZ – powrót do „Opcji wideo”
        val back = pendingBack; pendingBack = null; optionsBack = null
        if (back != null && ::stage.isInitialized) {
            optionsBack = back
            stage.showOptions(title, items.map { (l, a) -> YtMusicStage.Opt("", l, action = { optionsBack = null; a(); back() }) }, headerIcon = icon, into = if (stageShown) null else rootView)
            return
        }
        // (7.40) oba motywy: to samo okno co „Opcje odtwarzania” trybu muzycznego (panel motywu, nagłówek z ikoną, ✔ przy wybranej
        // pozycji) – dawniej w Nowoczesnym zwykłe okno systemowe z listą
        if (::stage.isInitialized) stage.showOptions(title, items.map { (l, a) -> YtMusicStage.Opt("", l, action = a) }, headerIcon = icon, into = if (stageShown) null else rootView)
        else Dialogs.menu(this, title, items)
    }

    /** Podmenu otwierane z „Opcji wideo”: powrót ustawiany tuż przed wywołaniem menu ([playerMenu] go zabiera). */
    private var pendingBack: (() -> Unit)? = null
    /** Otwarte podmenu „Opcji wideo”: WSTECZ wraca do okna opcji (zamiast zamykać wszystko). */
    private var optionsBack: (() -> Unit)? = null
    /** Klucze wierszy otwartego okna „Opcje wideo” (kolejność wierszy). */
    private var videoOptionKeys: List<String> = emptyList()

    /** WSTECZ w oknie opcji: podmenu „Opcji wideo” → z powrotem do nich, inaczej zamknięcie okna. */
    private fun closeOptionsBack() {
        val b = optionsBack; optionsBack = null
        stage.closeOptions()
        b?.invoke()
    }

    /**
     * (7.40) Okno „Opcje wideo” (jeden kafelek zamiast osobnych Jakość / Dźwięk / Prędkość / Napisy), w stylu bieżącego motywu
     * ([YtMusicStage.showOptions] – v2: szkło, Nowoczesny: panel motywu): wiersz = ustawienie z bieżącą wartością po prawej; OK otwiera
     * listę wyboru, wybór działa od razu na odtwarzanym filmie i wraca do tego okna z nową wartością (kursor na tym samym wierszu),
     * WSTECZ z listy – też tutaj. Wartości odświeżają się na żywo przy zmianie ścieżek odtwarzacza ([refreshVideoOptions]).
     * Wiersze tylko dla dostępnych ustawień (transmisja – bez prędkości, jedna ścieżka dźwięku / brak napisów – bez wiersza).
     */
    fun videoOptions(focusKey: String = "") {
        if (!::stage.isInitialized || isFinishing) return
        optionsBack = null; pendingBack = null
        val keys = ArrayList<String>(); val opts = ArrayList<YtMusicStage.Opt>()
        fun row(key: String, icon: String, label: String, value: String, open: () -> Unit) {
            keys += key
            opts += YtMusicStage.Opt(icon, label, value) { pendingBack = { videoOptions(key) }; open(); pendingBack = null }
        }
        if (qualities().isNotEmpty()) row("quality", PlayerIcon.QUALITY, "Jakość obrazu", qualityPillText().ifBlank { "Auto" }) { qualityMenu() }
        if (!live) row("speed", PlayerIcon.SPEED, "Prędkość odtwarzania", speedLabel(Prefs.ytSpeedPct.takeIf { it in SPEEDS } ?: 100)) { speedMenu() }
        val audio = groups(C.TRACK_TYPE_AUDIO)
        if (audio.size > 1) row("audio", PlayerIcon.AUDIO, "Ścieżka dźwięku", audio.indexOfFirst { it.isSelected }.takeIf { it >= 0 }?.let { label(audio[it].getTrackFormat(0), it) }.orEmpty()) { audioMenu() }
        val subs = groups(C.TRACK_TYPE_TEXT)
        // wiersz „Napisy” zawsze widoczny: film bez napisów – wartość „Brak” (OK tylko informuje i zostawia okno otwarte)
        if (subs.isNotEmpty()) row("subs", PlayerIcon.CC, "Napisy", subs.indexOfFirst { it.isSelected }.takeIf { it >= 0 }?.let { label(subs[it].getTrackFormat(0), it) } ?: "Wyłączone") { subtitlesMenu() }
        else { keys += "subs"; opts += YtMusicStage.Opt(PlayerIcon.CC, "Napisy", "Brak") { toast("Brak napisów dla tego filmu"); videoOptions("subs") } }
        keys += "eq"; opts += YtMusicStage.Opt(PlayerIcon.EQ, "Dźwięk – korektor", YtEq.PRESETS.getOrElse(Prefs.ytEqPreset) { "Płaski" }) { eqPanel()?.setOnDismissListener { videoOptions("eq") } }
        keys += "look"; opts += YtMusicStage.Opt(PlayerIcon.TUNE, ModernV2.LOOK_VIDEO, ModernV2.lookName(Prefs.ytVideoLook)) { toggleVideoLook() }
        keys += "more"; opts += YtMusicStage.Opt(PlayerIcon.CHAPTERS, "Więcej opcji…") { optionsMenu() }
        videoOptionKeys = keys
        stage.showOptions(V2_OPTIONS, opts, headerIcon = PlayerIcon.SETTINGS, into = if (stageShown) null else rootView, id = VIDEO_OPTIONS_ID, focus = keys.indexOf(focusKey))
    }

    /** Okno „Opcje wideo” otwarte (testy). */
    val videoOptionsShown: Boolean get() = ::stage.isInitialized && stage.optionsId == VIDEO_OPTIONS_ID

    /** Zmiana ścieżek odtwarzacza (inna jakość, napisy, dźwięk) przy otwartym oknie „Opcje wideo” – wartości od razu aktualne, kursor zostaje. */
    private fun refreshVideoOptions() {
        if (!videoOptionsShown) return
        videoOptions(videoOptionKeys.getOrNull(stage.focusedOption).orEmpty())
    }

    /**
     * (7.16) Ręczna synchronizacja tekstu: szybkie dopasowanie („teraz śpiewany jest następny / poprzedni wiersz”) i korekta co 0,5 s / 0,1 s;
     * przesunięcie zapamiętywane dla filmu. Okno otwiera się ponownie po każdej zmianie.
     */
    /**
     * (Po 7.43) „Wczytaj inny tekst”: wszystkie wersje znalezione w bazach (z czasem pierwsze, najbliższe długością filmu) – wybrana
     * zapamiętywana dla filmu; przesunięcie synchronizacji zerowane (dotyczyło poprzedniego tekstu).
     */
    private fun lyricsPickMenu() {
        val id = videoId; val title = titleView.text.toString(); val ch = stageArtist()
        val sec = (player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L) / 1000
        toast("Szukanie innych wersji tekstu…")
        lifecycleScope.launch {
            val list = runCatching { YtLyrics.candidates(title, ch, sec) }.getOrDefault(emptyList())
            if (videoId != id || isFinishing || !::stage.isInitialized) return@launch
            lyricCandidates = list
            if (list.isEmpty()) { toast("Nie znaleziono innego tekstu"); return@launch }
            val opts = list.map { c ->
                val name = listOf(c.artist, c.title).filter { it.isNotBlank() }.joinToString(" – ").ifBlank { title }
                val d = c.result.duration.toLong()
                val info = listOfNotNull(c.source, if (c.result.isSynced) "z czasem" else "bez czasu", if (d > 0) "%d:%02d".format(d / 60, d % 60) else null).joinToString(" · ")
                YtMusicStage.Opt(PlayerIcon.LYRICS, name, info) { pickLyrics(c) }
            } + YtMusicStage.Opt(PlayerIcon.REFRESH, "Szukaj automatycznie od nowa") {
                lifecycleScope.launch { YtLyrics.forget(title, ch, id); YtLyrics.saveDelay(id, 0); if (videoId == id) { stage.setLyricDelay(0); stage.resetLyrics(); stageHost.wantLyrics() } }
            }
            stage.showOptions(OTHER_LYRICS, opts, PlayerIcon.LYRICS, into = if (stageShown) null else rootView)
        }
    }

    /** Wersje tekstu z ostatniego „Wczytaj inny tekst” (testy). */
    var lyricCandidates: List<YtLyrics.Candidate> = emptyList(); private set

    fun pickLyrics(c: YtLyrics.Candidate) {
        val id = videoId; val title = titleView.text.toString(); val ch = stageArtist()
        lifecycleScope.launch {
            YtLyrics.choose(title, ch, id, c.result); YtLyrics.saveDelay(id, 0)
            if (videoId == id && ::stage.isInitialized) { stage.setLyricDelay(0); stage.setLyrics(c.result); toast("Tekst zmieniony – " + c.source) }
        }
    }

    private fun lyricsSyncMenu() {
        fun again(block: () -> Unit): () -> Unit = { block(); lyricsSyncMenu() }
        stage.showOptions("Synchronizacja tekstu (${stage.delayLabel()})", listOf(
            YtMusicStage.Opt(PlayerIcon.LYRICS, SYNC_PICK) { if (stage.startSync()) toast(if (Tutorial.isTv(this)) "▲▼ wybierz wers, OK – gdy zaczyna być śpiewany" else YtMusicStage.SYNC_TOUCH_HINT) },
            YtMusicStage.Opt(PlayerIcon.LYRICS, "Teraz śpiewany jest następny wiersz", action = again { stage.snapLyrics(true) }),
            YtMusicStage.Opt(PlayerIcon.LYRICS, "Teraz śpiewany jest poprzedni wiersz", action = again { stage.snapLyrics(false) }),
            YtMusicStage.Opt(PlayerIcon.DELAY, "Opóźnij tekst o 0,5 s", action = again { stage.nudgeLyrics(500) }),
            YtMusicStage.Opt(PlayerIcon.DELAY, "Przyspiesz tekst o 0,5 s", action = again { stage.nudgeLyrics(-500) }),
            YtMusicStage.Opt(PlayerIcon.DELAY, "Opóźnij tekst o 0,1 s", action = again { stage.nudgeLyrics(100) }),
            YtMusicStage.Opt(PlayerIcon.DELAY, "Przyspiesz tekst o 0,1 s", action = again { stage.nudgeLyrics(-100) }),
            YtMusicStage.Opt(PlayerIcon.REFRESH, "Zeruj synchronizację") { stage.nudgeLyrics(-stage.lyricDelayMs) },
            YtMusicStage.Opt(PlayerIcon.LYRICS, OTHER_LYRICS) { lyricsPickMenu() },
        ), PlayerIcon.LYRICS)
    }

    /** Opcje widoku muzycznego: ikony, wartości po prawej, wszystko w jednym oknie ze stylem motywu. */
    private fun showMusicOptions() {
        val opts = buildList {
            add(YtMusicStage.Opt(PlayerIcon.SPEED, "Prędkość", speedLabel(if (live) 100 else Prefs.ytSpeedPct)) { speedMenu() })
            add(YtMusicStage.Opt(PlayerIcon.QUALITY, "Jakość", if (Prefs.ytQuality > 0) "${Prefs.ytQuality}p" else "Auto") { qualityMenu() })
            if (groups(C.TRACK_TYPE_AUDIO).size > 1) add(YtMusicStage.Opt(PlayerIcon.AUDIO, "Ścieżka dźwięku") { audioMenu() })
            if (groups(C.TRACK_TYPE_TEXT).isNotEmpty()) add(YtMusicStage.Opt(PlayerIcon.CC, "Napisy") { subtitlesMenu() })
            add(YtMusicStage.Opt(PlayerIcon.EQ, "Dźwięk – korektor", YtEq.PRESETS.getOrElse(Prefs.ytEqPreset) { "Płaski" }) { eqPanel() })
            if (chapters.isNotEmpty()) add(YtMusicStage.Opt(PlayerIcon.CHAPTERS, "Rozdziały", "${chapters.size}") { chaptersMenu() })
            add(YtMusicStage.Opt(PlayerIcon.AUTOPLAY, "Autoodtwarzanie", if (Prefs.ytAutoplay) "wł." else "wył.") { toggleAutoplay() })
            add(YtMusicStage.Opt(PlayerIcon.LYRICS, "Teksty piosenek", if (Prefs.ytLyrics) "wł." else "wył.") {
                Prefs.ytLyrics = !Prefs.ytLyrics; stage.resetLyrics(); toast("Teksty piosenek " + if (Prefs.ytLyrics) "włączone" else "wyłączone")
            })
            if (stageShown && stage.hasSyncedLyrics) add(YtMusicStage.Opt(PlayerIcon.LYRICS, "Synchronizacja tekstu", stage.delayLabel()) { lyricsSyncMenu() })
            if (!Tutorial.isTv(this@YtPlayerActivity) && pl.iptv.tv.BuildConfig.FULL_EDITION && videoId.isNotBlank()) add(YtMusicStage.Opt(PlayerIcon.CAST, pl.iptv.tv.data.YtLoungeRemote.TITLE) { tvCode() })
            if (stageShown && Prefs.ytLyrics) add(YtMusicStage.Opt(PlayerIcon.LYRICS, OTHER_LYRICS) { lyricsPickMenu() })
            if (stageShown) add(YtMusicStage.Opt(PlayerIcon.VIDEO, "Teledysk (wideo)") { setMusicView(false) })
            else if (!live) add(YtMusicStage.Opt(PlayerIcon.MUSIC, "Widok muzyczny") { setMusicView(true) })
            if (!Tutorial.isTv(this@YtPlayerActivity)) add(YtMusicStage.Opt(PlayerIcon.AUDIO_ONLY, "Tylko dźwięk", if (YtEngine.audioOnly) "wł." else "wył.") { toggleAudioOnly() })
            if (pipSupported && !YtEngine.audioOnly) add(YtMusicStage.Opt(PlayerIcon.PIP, "Obraz w obrazie") { enterPip() })
            add(YtMusicStage.Opt(PlayerIcon.QUEUE, "Propozycje i kolejka") { openPanel(TAB_RELATED) })
            if (channelAvailable) add(YtMusicStage.Opt(PlayerIcon.TVSET, MORE_FROM_CHANNEL) { openPanel(TAB_CHANNEL) })
            add(YtMusicStage.Opt(PlayerIcon.INFO, "SponsorBlock", if (Prefs.sbEnabled) "wł." else "wył.") {
                Prefs.sbEnabled = !Prefs.sbEnabled
                toast("SponsorBlock " + if (Prefs.sbEnabled) "włączony (od następnego filmu)" else "wyłączony (od następnego filmu)")
            })
            if (stageShown) add(YtMusicStage.Opt(PlayerIcon.TUNE, ModernV2.LOOK_STAGE, ModernV2.lookName(Prefs.ytStageLook)) { toggleStageLook() })
            else add(YtMusicStage.Opt(PlayerIcon.TUNE, ModernV2.LOOK_VIDEO, ModernV2.lookName(Prefs.ytVideoLook)) { toggleVideoLook() })
            add(YtMusicStage.Opt(PlayerIcon.SAVER, StubeSaver.TIME_TITLE, StubeSaver.timeLabel(StubeSaver.TIMES[StubeSaver.timeIndex()])) { saverTimeMenu() })
            add(YtMusicStage.Opt(PlayerIcon.SAVER, "Wygaszacz teraz") { showAmbient() })
            add(YtMusicStage.Opt(PlayerIcon.INFO, StubeSaver.STYLE_TITLE, StubeSaver.style.label) { saverStyleMenu() })
            // systemowe udostępnianie linku YouTube (z bieżącą pozycją)
            if (videoId.isNotBlank()) add(YtMusicStage.Opt(PlayerIcon.SHARE, ShareLinks.TITLE) { ShareLinks.share(this@YtPlayerActivity, titleView.text.toString(), ShareLinks.youtube(videoId, YtEngine.player?.currentPosition ?: 0)) })
            add(YtMusicStage.Opt(PlayerIcon.STOP, "Zatrzymaj odtwarzanie") { YtEngine.stop(); finish() })
        }
        // (7.23) przycisk „Opcje odtwarzania” (pasek w pionie) – to samo okno także nad zwykłym wideo
        stage.showOptions("Opcje odtwarzania", opts, into = if (stageShown) null else rootView)
    }

    /** Opcje odtwarzania (MENU na pilocie). */
    /**
     * Opcje odtwarzania (MENU na pilocie, „Więcej opcji…”). (7.40) W obu motywach to samo okno co w trybie muzycznym
     * ([showMusicOptions] – panel motywu, rysowane ikony, wartości po prawej); dawna lista systemowa z emoji w Nowoczesnym usunięta.
     */
    private fun optionsMenu() = showMusicOptions()

    // ---------------- koniec filmu, kolejka, panel boczny ----------------

    /** Panel otwarty po końcu filmu – jego zamknięcie zamyka odtwarzacz. */
    private var endedPanel = false
    var panel: SidePanel? = null; private set

    /** Panel boczny: „Propozycje” (podobne filmy) i „Kolejka” (filmy STube i kanały TV). */
    fun openPanel(tab: Int = TAB_RELATED) {
        val p = panel ?: SidePanel(this, listOf(
            SidePanel.Tab("▶ Propozycje", "Brak propozycji dla tego filmu") { suggestions.map { v -> QueueUi.videoEntry(this, v, { panel?.reload(); updateButtons() }) { playNow(it) } } },
            SidePanel.Tab("☰ Kolejka", "Kolejka jest pusta – długie OK na filmie (STube, propozycje) lub kanale (TV) → „Dodaj do kolejki”") {
                QueueUi.entries(this, { panel?.reload(); updateButtons() }) { q ->
                    lifecycleScope.launch {
                        StubeQueue.remove(q.id)
                        if (q.isVideo) { panel?.close(); playNow(q.toVideo()) } else { QueueUi.play(this@YtPlayerActivity, q); YtEngine.stop(); finish() }
                    }
                }
            },
            // bogatsze propozycje: więcej od tego twórcy i z powiązanej kategorii (gatunek muzyczny / słowa tytułu)
            SidePanel.Tab("▶ " + MORE_FROM_CHANNEL, "Brak innych filmów tego kanału") { channelEntries() },
            SidePanel.Tab("▶ Podobne", "Brak podobnych filmów") { moreLike(categoryQuery()) },
        )) { cancelAutoplay(); if (endedPanel) { endedPanel = false; YtEngine.stop(); finish() } }.also { panel = it }
        playerView.hideController()
        p.open(tab)
    }

    /** (7.39) Przycisk „Więcej z kanału”: zwykły film (nie piosenka, nie widok muzyczny) ze znanym kanałem. */
    val channelAvailable: Boolean get() = !isMusic && !stageShown && (YtEngine.channelUrl(video).isNotBlank() || channelQuery().isNotBlank())

    /**
     * (7.39) Filmy kanału bieżącego filmu od najnowszych (NewPipe – zakładka „Wideo” kanału; bez adresu kanału – wyszukiwanie po
     * nazwie jak dotąd): bieżący oznaczony „teraz”, obejrzane – ✓ „Obejrzano”, rozpoczęte – pasek i „Obejrzano N %”, pod tytułem
     * wiek filmu.
     */
    suspend fun channelEntries(): List<SidePanel.Entry> {
        val url = YtEngine.channelUrl(video)
        val list = (if (url.isNotBlank()) YtEngine.channelVideos.takeIf { it.isNotEmpty() && YtEngine.video?.id == videoId }
            ?: runCatching { YtKeyless.channel(url).videos }.getOrDefault(emptyList()) else emptyList()).ifEmpty { return moreLike(channelQuery()) }
        return list.filter { it.duration != "P0D" }.take(40).map { v ->
            val e = QueueUi.videoEntry(this, v, { panel?.reload(); updateButtons() }) { playNow(it) }
            val f = pl.iptv.tv.data.StubeHistory.fractionOf(v.id) ?: 0f
            val done = f >= pl.iptv.tv.data.StubeMixes.CHANNEL_WATCHED || pl.iptv.tv.data.StubeHistory.cached(v.id)?.finished == true
            val age = STubeScreen.ago(v.publishedAt)
            e.copy(watched = done, progress = if (done || f <= 0f) null else f,
                sub = listOfNotNull(if (v.id == videoId) "▶ teraz" else null, if (!done && f > 0.02f) "Obejrzano ${(f * 100).toInt()} %" else null, age).joinToString(" • ").ifBlank { v.channel })
        }
    }

    private fun channelQuery() = (current?.channel?.ifBlank { null } ?: video.channel).removeSuffix(" - Topic").trim()

    /** Zapytanie „podobnych”: gatunek muzyczny filmu albo najważniejsze słowa tytułu. */
    fun categoryQuery(): String {
        val t = titleView.text.toString()
        pl.iptv.tv.data.StubeMixes.GENRES.firstOrNull { it.pattern.containsMatchIn(t + " " + channelQuery()) }?.let { return it.queries.first() }
        return pl.iptv.tv.data.StubeMixes.tokens(t).take(3).joinToString(" ").ifBlank { channelQuery() } + if (isMusic) " music" else ""
    }

    private suspend fun moreLike(q: String): List<SidePanel.Entry> {
        if (q.isBlank()) return emptyList()
        val list = runCatching { YtKeyless.search(q) }.getOrDefault(emptyList()).filter { it.id != videoId && it.duration != "P0D" }.take(25)
        return list.map { v -> QueueUi.videoEntry(this, v, { panel?.reload(); updateButtons() }) { playNow(it) } }
    }

    /** Film z propozycji / kolejki / telefonu teraz – w tym samym oknie (pozycja bieżącego zapisana w historii). */
    fun playNow(v: YtVideo) {
        cancelAutoplay()
        endedPanel = false
        panel?.close()
        lifecycleScope.launch { StubeQueue.removeRef(QueueItem.KIND_YT, v.id) }
        setIntent(intent(this, v))
        loadPending = false
        showTitle()
        client?.load(v, false) ?: YtEngine.load(this, v)
    }

    // ---------------- wygaszacz (tryb ambient) ----------------

    private var lastInput = android.os.SystemClock.uptimeMillis()
    private var ambient: View? = null
    val ambientShown get() = ambient != null

    /** Ekran nie gaśnie tylko w trakcie odtwarzania – w pauzie system może włączyć wygaszacz / uśpić TV (oszczędzanie energii). */
    private fun keepScreen() {
        // (7.5) tylko dźwięk – ekran może zgasnąć (oszczędzanie baterii), dźwięk gra dalej w usłudze
        if (player?.playWhenReady == true && !YtEngine.audioOnly) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Wygaszacz pokazany podczas odtwarzania muzyki (nie w pauzie) – zmiana utworu / wznowienie go nie chowa. */
    private var ambientMusic = false

    /** (7.34) Stan odtwarzacza dla wygaszacza: przy przesyłaniu (Cast) lokalny odtwarzacz stoi – equalizer z symulacji. */
    private val saverSource = object : StubeScreensaver.Source {
        override val videoId get() = this@YtPlayerActivity.videoId
        override val title get() = titleView.text.toString()
        override val artist get() = stageArtist()
        override val thumb get() = stageThumb()
        override val positionMs get() = player?.currentPosition ?: 0L
        override val durationMs get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        override val playing get() = player?.isPlaying == true || CastHub.casting
        override val subtitles get() = current?.subtitles.orEmpty()
        override val music get() = isMusic
        // ta sama oś czasu co okno „Tekst”: bieżące przesunięcie synchronizacji (także zmienione przed chwilą) i fragmenty pominięte przez SponsorBlock
        override fun lyricPositionMs(lyricLenSec: Double): Long {
            val pos = positionMs
            return StubeSaver.songPos(pos, YtLyrics.delayFor(videoId), stageHost.skippedBefore(pos), stageHost.skippedBefore(Long.MAX_VALUE), durationMs, lyricLenSec)
        }
    }

    /**
     * (7.34) Wygaszacz STube z equalizerem ([StubeScreensaver]): po [Prefs.ytAmbientMin] min bez pilota / dotyku – w pauzie
     * (jak dotąd) oraz podczas muzyki w trybie muzycznym ([Prefs.ytSaverMusic]). Styl equalizera: [StubeSaver.style].
     * Napisy przesuwają się co 45 s (bez wypalania matrycy). Dowolny klawisz / dotknięcie wraca do odtwarzacza, muzyka gra dalej.
     */
    fun showAmbient() {
        if (ambient != null || isFinishing || isInPip) return
        val root = findViewById<ViewGroup>(android.R.id.content)
        ambientMusic = player?.isPlaying == true
        val box = StubeScreensaver(this, saverSource) { hideAmbient() }
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        ambient = box
        playerView.hideController()
    }

    fun hideAmbient() {
        val v = ambient ?: return
        (v.parent as? ViewGroup)?.removeView(v)
        ambient = null; ambientMusic = false
        lastInput = android.os.SystemClock.uptimeMillis()
    }

    private fun updateAmbient() { (ambient as? StubeScreensaver)?.refresh() }

    /** (7.34) Wybór stylu equalizera wygaszacza (opcje odtwarzacza); otwarty wygaszacz zmienia styl od razu. */
    /**
     * (7.34) Wybór stylu equalizera wygaszacza (opcje odtwarzacza); wybrany styl od razu pokazuje wygaszacz.
     * (7.40) Pod stylami przełącznik „Tekst piosenki / napisy na wygaszaczu” ([StubeSaver.textOn]) – okno zostaje otwarte z nową
     * wartością (kursor na przełączniku); okno w stylu trybu muzycznego w obu motywach.
     */
    private fun saverStyleMenu(focus: Int = -1) {
        val styles = StubeSaver.Style.values()
        val opts = styles.map { s ->
            YtMusicStage.Opt(PlayerIcon.EQ, (if (s == StubeSaver.style) "✔ " else "") + s.label) { Prefs.ytSaverStyle = s.ordinal; (ambient as? StubeScreensaver)?.applyStyle(s); showAmbient() }
        } + YtMusicStage.Opt(PlayerIcon.LYRICS, StubeSaver.TEXT_TOGGLE, if (StubeSaver.textOn) "wł." else "wył.") {
            Prefs.ytSaverText = !StubeSaver.textOn
            (ambient as? StubeScreensaver)?.setTextEnabled(StubeSaver.textOn)
            saverStyleMenu(styles.size)
        }
        if (::stage.isInitialized) stage.showOptions(StubeSaver.STYLE_TITLE, opts, headerIcon = PlayerIcon.EQ, into = if (stageShown) null else rootView, focus = focus)
    }

    /** Wygaszacz należy się teraz: pauza albo (tryb muzyczny + muzyka gra + włączone w Ustawieniach). */
    private fun ambientDue(p: Player): Boolean =
        !p.playWhenReady || (Prefs.ytSaverMusic && p.isPlaying && stageShown)

    private val idleTick = object : Runnable {
        override fun run() {
            val p = player
            val min = Prefs.ytAmbientMin
            if (ambient != null) updateAmbient()
            else if (p != null && min > 0 && ambientDue(p) && panel?.isOpen != true && fallbackDialog?.isShowing != true &&
                android.os.SystemClock.uptimeMillis() - lastInput >= min * 60_000L) showAmbient()
            if (playerView.isControllerFullyVisible) { updateChapterLabel(); updateUpNext() }
            handler.postDelayed(this, AMBIENT_TICK_MS)
        }
    }

    // ---------------- sterowanie z telefonu ([pl.iptv.tv.remote.StubeRemote]) ----------------

    /** Polecenie z telefonu: toggle, play, pause, seek (ms), chapter_next/prev, next (kolejka), stop. */
    fun remote(cmd: String, arg: Long = 0): Boolean {
        val p = player
        lastInput = android.os.SystemClock.uptimeMillis(); hideAmbient()
        when (cmd) {
            "toggle" -> p?.let { it.playWhenReady = !it.playWhenReady } ?: return false
            "play" -> p?.playWhenReady = true
            "pause" -> p?.playWhenReady = false
            "seek" -> p?.let { it.seekTo((it.currentPosition + arg).coerceAtLeast(0)) } ?: return false
            "chapter_next" -> return jumpChapter(true)
            "chapter_prev" -> return jumpChapter(false)
            "next" -> YtEngine.next()
            "stop" -> { YtEngine.stop(); finish() }
            else -> return false
        }
        playerView.showController()
        return true
    }

    /** Stan dla telefonu. */
    fun remoteStatus(): org.json.JSONObject = org.json.JSONObject().apply {
        val p = player
        put("id", videoId); put("title", titleView.text.toString())
        put("playing", p?.isPlaying == true); put("position", p?.currentPosition ?: 0)
        put("duration", p?.duration?.takeIf { it != C.TIME_UNSET } ?: 0); put("live", live)
        put("chapter", chapterIndex.takeIf { it >= 0 }?.let { chapters[it].title } ?: "")
    }

    /** (7.23) Ikona ustawień Media3 (koło zębate) usunięta z nakładki – opcje: „Opcje odtwarzania” / MENU. */
    private fun hideSettingsGear() {
        val gear = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings) ?: return
        gear.visibility = View.GONE
        // układ paska Media3 przenosi przyciski przy zmianie szerokości – ikona zostaje schowana
        gear.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> if (v.visibility != View.GONE) v.post { v.visibility = View.GONE } }
    }
    /** Ikona ustawień widoczna (testy). */
    val settingsGearShown: Boolean get() = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility == View.VISIBLE

    /**
     * (7.23) Podwójne stuknięcie w obraz: lewy pas ([DOUBLE_TAP_SIDE] szerokości) – przewinięcie do tyłu, prawy – do przodu
     * o [SEEK_STEP_MS] (kolejne stuknięcia sumują się w plakietce [seekHidden]). Pojedyncze stuknięcie – jak dotąd (pasek).
     */
    private val doubleTap by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean = doubleTapAt(e.x, e.y)
        })
    }

    /** Podwójne stuknięcie w punkcie okna ([x], [y]); true – przewinięto (testy). */
    fun doubleTapAt(x: Float, y: Float): Boolean {
        val p = player ?: return false
        if (live || stageShown || isInPip || panel?.isOpen == true || (::stage.isInitialized && stage.optionsOpen)) return false
        val loc = IntArray(2); playerView.getLocationInWindow(loc)
        val lx = x - loc[0]; val ly = y - loc[1]
        if (ly < 0 || ly > playerView.height || playerView.width <= 0) return false
        val dir = when {
            lx < playerView.width * DOUBLE_TAP_SIDE -> -1
            lx > playerView.width * (1 - DOUBLE_TAP_SIDE) -> 1
            else -> return false
        }
        seekHidden(p, dir, 0)
        return true
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // (7.34) dotyk liczy się jak pilot: wygaszacz nie włącza się w trakcie obsługi ekranu
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN && ambient == null) lastInput = android.os.SystemClock.uptimeMillis()
        if (!Tutorial.isTv(this)) doubleTap.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    // ---------------- (v2) Nowoczesny v2: dolny panel, pigułka jakości, ikony na obrazie ----------------

    /** Panel sterowania v2 ([StubeV2Controls]); null – inne motywy (kontroler odtwarzacza jak dotąd). */
    var v2c: StubeV2Controls? = null; private set
    private var v2TopRow: LinearLayout? = null
    private val v2PortraitIcons = ArrayList<View>()

    private fun setupV2Controls() {
        val v = StubeV2Controls(this, { player }, { YtEngine.previous(this) }, { player?.let { if (it.isPlaying) it.pause() else it.play() } }, { YtEngine.next() })
        v2c = v
        // pigułki: „Opcje wideo” (prędkość, jakość, audio, napisy, dźwięk, rozdziały…), „Kolejka odtwarzania”, „Tryb muzyczny”,
        // „Autoodtwarzanie”, „PiP” oraz dotychczasowe (Przesyłaj, Tylko dźwięk, Rozdziały) – te same akcje
        musicBtn.text = V2_MUSIC
        (optionsScroll.parent as? ViewGroup)?.removeView(optionsScroll)
        // przewijany rząd pigułek przycina zawartość do swojego obszaru (dawniej przewinięte pigułki nachodziły na ⏮ ⏯ ⏭)
        optionsBar.setPadding(Ui.dp(6), Ui.dp(4), Ui.dp(6), Ui.dp(4))
        v.pills.addView(optionsScroll, FrameLayout.LayoutParams(-1, -2))
        v2Buttons()
        // kontroler: domyślne paski Media3 ukryte (panel v2 przejmuje ⏮ ⏯ ⏭ i oś czasu)
        hideMedia3Controls()
        // u góry obrazu: ◄ wstecz (pion), pigułka jakości, Cast i wyciszenie (pion)
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isFocusable = false }
        fun icon(kind: String, desc: String, onClick: () -> Unit) = PlayerChrome.button(this, kind, "") { onClick() }.apply { contentDescription = desc }
        val back = icon(PlayerIcon.BACK, "Wstecz") { onBackPressedDispatcher.onBackPressed() }
        val cast = icon(PlayerIcon.CAST, "Przesyłaj") { castClick() }
        val mute = icon(PlayerIcon.AUDIO, "Wycisz") {}
        mute.setOnClickListener { stageHost.toggleMute().let { m -> mute.contentDescription = if (m) "Włącz dźwięk" else "Wycisz"
            mute.setCompoundDrawables(PlayerIcon(if (m) PlayerIcon.MUTE else PlayerIcon.AUDIO, PlayerChrome.colors()).apply { setBounds(0, 0, Ui.dp(20), Ui.dp(20)) }, null, null, null) } }
        top.addView(back, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(10) })
        top.addView(v.quality, LinearLayout.LayoutParams(-2, -2))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        // (v2, pion) „Otwórz w oknie” (obraz w obrazie) obok Cast
        val pip = icon(PlayerIcon.PIP, "Otwórz w oknie") { enterPip() }.apply { visibility = if (pipSupported) View.VISIBLE else View.GONE }
        if (pipSupported) top.addView(pip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) })
        top.addView(cast, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) }); top.addView(mute)
        v2PortraitIcons.clear(); v2PortraitIcons += listOf(back, cast, mute); if (pipSupported) v2PortraitIcons += pip
        // pigułka jakości: dotknięcie / OK – okno wyboru jakości
        v.quality.isClickable = true; v.quality.contentDescription = "Jakość obrazu"; v.quality.setOnClickListener { qualityMenu() }
        v.qualityText = { fps -> qualityPillText(fps) }
        v2TopRow = top
        (playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_controller))?.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(Ui.dp(24), Ui.dp(16), Ui.dp(24), 0) })
        lifecycleScope.launch { repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { while (true) { v2c?.update(); kotlinx.coroutines.delay(StubeV2Controls.TICK_MS) } } }
        placeV2()
    }

    /** Panel v2: poziom / TV – pływający panel u dołu kontrolera; pion telefonu – pod wideo i pod tytułem ([YtPortraitPanel.v2Top] / [YtPortraitPanel.v2Below]). */
    private fun placeV2() {
        val v = v2c ?: return
        val panel = portraitPanel
        val ctl = playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_controller)
        if (portraitActive && panel != null && ctl != null) {
            // (v2, pion) ⏮ ⏯ ⏭ i pasek postępu na obrazie (jak w zwykłym odtwarzaczu); pod tytułem – ikony funkcji
            v.placePortraitOverlay(ctl)
            panel.v2Below.removeAllViews(); panel.v2Below.addView(portraitActionRow(), FrameLayout.LayoutParams(-1, -2))
        } else {
            panel?.v2Below?.removeAllViews()
            ctl?.let { v.placeLandscape(it) }
        }
        v2PortraitIcons.forEach { it.visibility = if (portraitActive && (it.contentDescription != "Otwórz w oknie" || (pipSupported && !YtEngine.audioOnly))) View.VISIBLE else View.GONE }
        v2TopRow?.let { (it.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> val m = Ui.dp(if (portraitActive) 8 else 24); lp.setMargins(m, Ui.dp(if (portraitActive) 8 else 16), m, 0); it.layoutParams = lp } }
        // poziom: tytuł pod pigułką jakości
        infoBox.setPadding(Ui.dp(32), Ui.dp(if (portraitActive) 20 else 60), Ui.dp(32), Ui.dp(28))
    }

    /** (v2, pion) Ikony pod tytułem (bez podpisów): klucz → przycisk (testy, stan zaznaczenia). */
    val portraitActions = LinkedHashMap<String, TextView>()

    /**
     * (v2, pion) Rząd okrągłych ikon pod tytułem: Kolejka odtwarzania, Tekst, Tryb muzyczny (z plakatem), Tylko dźwięk,
     * Autoodtwarzanie – same ikony (opis w contentDescription), aktywne przełączniki z ramką `#38BDF8`.
     */
    private fun portraitActionRow(): View {
        val G = pl.iptv.tv.ui.theme.ObsidianGlass
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false; setPadding(0, Ui.dp(6), 0, Ui.dp(2)) }
        portraitActions.clear()
        fun add(key: String, icon: String, desc: String, onClick: () -> Unit) {
            val b = TextView(this).apply {
                contentDescription = desc; isFocusable = true; isClickable = true; gravity = Gravity.CENTER; tag = "keepcolor nozoom"
                val p = (Ui.dp(PORTRAIT_ACTION_DP) - Ui.dp(22)) / 2; setPadding(p, p, p, p)
                background = G.pillTab(60, pl.iptv.tv.ui.DevicePerformanceProfile.uiLow)
                setCompoundDrawables(PlayerIcon(icon, android.content.res.ColorStateList.valueOf(Color.WHITE)).apply { setBounds(0, 0, Ui.dp(22), Ui.dp(22)) }, null, null, null)
                setOnClickListener { onClick(); refreshPortraitActions() }
            }
            portraitActions[key] = b
            row.addView(b, LinearLayout.LayoutParams(Ui.dp(PORTRAIT_ACTION_DP), Ui.dp(PORTRAIT_ACTION_DP)).apply { marginEnd = Ui.dp(10) })
        }
        add("queue", PlayerIcon.QUEUE, V2_QUEUE) { portraitPanel?.selectTab(YtPortraitPanel.TAB_NEXT) }
        add("lyrics", PlayerIcon.LYRICS, "Tekst") { portraitPanel?.toggleLyrics() }
        add("channel", PlayerIcon.TVSET, MORE_FROM_CHANNEL) { openPanel(TAB_CHANNEL) }
        add("music", PlayerIcon.MUSIC, V2_MUSIC) { Prefs.ytStagePoster = true; setMusicView(true) }
        if (!Tutorial.isTv(this)) add("audio", PlayerIcon.AUDIO_ONLY, "Tylko dźwięk") { toggleAudioOnly() }
        add("autoplay", PlayerIcon.AUTOPLAY, "Autoodtwarzanie") { toggleAutoplay() }
        add("saver", PlayerIcon.SAVER, StubeSaver.SAVER_TILE) { showAmbient() }
        refreshPortraitActions()
        return android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; addView(row) }
    }

    /** Stan przełączników pod tytułem (aktywny – zaznaczony). */
    private fun refreshPortraitActions() {
        portraitActions["queue"]?.isSelected = portraitPanel?.tab == YtPortraitPanel.TAB_NEXT
        portraitActions["lyrics"]?.isSelected = portraitPanel?.tab == YtPortraitPanel.TAB_LYRICS
        portraitActions["audio"]?.isSelected = YtEngine.audioOnly
        portraitActions["channel"]?.visibility = if (channelAvailable) View.VISIBLE else View.GONE
        portraitActions["autoplay"]?.let { it.isSelected = Prefs.ytAutoplay; it.contentDescription = autoplayLabel() }
    }

    /** v2: przyciski szczegółowe (prędkość, jakość, audio, napisy, dźwięk) w „Opcje wideo”; „Kolejka odtwarzania (N)”. */
    private fun v2Buttons() {
        queueBtn.text = V2_QUEUE_SHORT + StubeQueue.cached.size.takeIf { it > 0 }?.let { " ($it)" }.orEmpty()
        // autoodtwarzanie – sama ikona (stan w zaznaczeniu i opisie): wszystkie pigułki mieszczą się w panelu bez przewijania i ucinania
        fun iconOnly(b: TextView, desc: String) { b.text = ""; b.compoundDrawablePadding = 0; b.setPadding(Ui.dp(12), Ui.dp(9), Ui.dp(12), Ui.dp(9)); b.contentDescription = desc }
        iconOnly(autoplayBtn, autoplayLabel()); autoplayBtn.isActivated = Prefs.ytAutoplay
        iconOnly(musicBtn, V2_MUSIC); iconOnly(saverBtn, StubeSaver.SAVER_TILE)
        for (b in listOf(pipBtn, audioOnlyBtn)) if (b.text.isNotEmpty()) iconOnly(b, b.text.toString())
    }

    /** ⏯ do fokusu: v2 – okrągły przycisk panelu, inaczej przycisk kontrolera Media3. */
    private fun playPauseView(): View? = v2c?.play ?: playerView.findViewById(androidx.media3.ui.R.id.exo_play_pause)

    /** (v2) Domyślne kontrolki Media3 (środkowe ⏮ ⏪ ⏯ ⏩ ⏭, dolny pasek, oś czasu) ukryte – panel v2 je zastępuje. */
    private fun hideMedia3Controls() {
        for (id in listOf(androidx.media3.ui.R.id.exo_bottom_bar, androidx.media3.ui.R.id.exo_progress, androidx.media3.ui.R.id.exo_center_controls,
                androidx.media3.ui.R.id.exo_play_pause, androidx.media3.ui.R.id.exo_prev, androidx.media3.ui.R.id.exo_next,
                androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount))
            playerView.findViewById<View>(id)?.let { it.visibility = View.GONE; it.isFocusable = false }
    }

    private fun onControllerVisibility(v: Int) {
        // (v2) kontroler pokazany: kontrolki Media3 ukryte (Media3 przywraca ich widoczność), fokus zawsze na ⏯ panelu
        if (v == View.VISIBLE) v2c?.let { c -> hideMedia3Controls(); if (!portraitActive) c.play.post { if (playerView.isControllerFullyVisible) c.play.requestFocus() } }
        // (7.22) telefon pionowo: tytuł i przyciski w panelu pod obrazem – bez nakładki na wideo
        infoBox.visibility = if (isInPip || portraitActive) View.GONE else v
        updateChapterLabel(); updateUpNext(); updateShelf()
    }

    private fun toast(s: String) = I18n.makeToast(this, s, android.widget.Toast.LENGTH_SHORT).show()

    /** Pozycja do historii oglądania (pasek na kafelku STube, wznawianie) – zapis w silniku. */
    fun saveProgress() = YtEngine.saveProgress()

    /** Pominięcie segmentu SponsorBlock (silnik; testy). */
    fun skipIfNeeded(posMs: Long) = YtEngine.skipIfNeeded(posMs)
    private val hideSkip = Runnable { skipLabel.visibility = View.GONE }

    fun errorMessage(e: androidx.media3.common.PlaybackException, http: Int = 0) = YtEngine.errorMessage(e, http)

    /** Okno awaryjne – czytelne na TV, fokus od razu na „Odtwórz w SmartTube”. */
    fun showFallback(reason: String) {
        if (isFinishing || isDestroyed || fallbackDialog?.isShowing == true) return
        status.visibility = View.GONE
        // kolejność przycisków na TV (układ pionowy): SmartTube → YouTube → Zamknij
        val url = videoUrl
        val d = Ui.dialog(this).setTitle("Nie można odtworzyć filmu")
            .setMessage("$reason\n\nWybierz inny sposób odtwarzania:")
            .setPositiveButton("Odtwórz w SmartTube") { _, _ ->
                YtEngine.stop()
                if (SmartTubeIntegrationHelper.play(this, url) { finish() }) finish()
            }
            .setNegativeButton("Odtwórz w YouTube") { _, _ -> YtEngine.stop(); SmartTubeIntegrationHelper.playInYouTube(this, url); finish() }
            .setNeutralButton("Zamknij") { _, _ -> YtEngine.stop(); finish() }
            .setOnCancelListener { YtEngine.stop(); finish() }
            .create()
        fallbackDialog = d
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    // ---------------- pilot ----------------

    /**
     * Klawisze (odpowiednik onPreviewKeyEvent): OK przy ukrytym pasku tylko pokazuje pasek (z fokusem na ⏯) – nie pauzuje;
     * pauza: przycisk ⏯ na pasku albo Play/Pause na pilocie. ◄► 10 s, ▲▼ rozdziały, MENU – opcje.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (GlobalKeyDispatcher.dispatch(this, event)) return true      // (po 7.46) przypisania klawiszy w całej aplikacji
        val p = player
        if (event.action == KeyEvent.ACTION_DOWN) lastInput = android.os.SystemClock.uptimeMillis()
        // wygaszacz: dowolny klawisz wraca do odtwarzacza (bez wykonania akcji)
        if (ambient != null) { if (event.action == KeyEvent.ACTION_UP) hideAmbient(); return true }
        // odliczanie autoodtwarzania: dowolny klawisz je przerywa (sam klawisz działa dalej – np. WSTECZ zamyka ekran końcowy)
        if (event.action == KeyEvent.ACTION_DOWN) cancelAutoplay()
        // panel boczny prowadzi nawigację sam (fokus nie wychodzi do kontrolek pod spodem)
        if (upNextKey(event)) return true      // pigułka „Następne”: OK – od razu następne, WSTECZ – kolejka
        if (panel?.onKey(event) == true) return true
        if (panel?.isOpen == true) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) optionsMenu(); return true }
        if (event.keyCode == KeyEvent.KEYCODE_WINDOW) { if (event.action == KeyEvent.ACTION_DOWN) enterPip(); return true }
        // (7.23) okno opcji otwarte nad zwykłym wideo: WSTECZ zamyka je
        if (!stageShown && ::stage.isInitialized && stage.optionsOpen) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_DOWN) closeOptionsBack(); return true }
            // (7.40) kursor nie wychodzi z okna: ▲ ▼ po wierszach (na krańcach zostaje), ◄ ► bez ruchu
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val rows = stage.optionRows; val i = stage.focusedOption
                        rows.getOrNull(if (i < 0) 0 else i + if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1)?.requestFocus()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            }
            return super.dispatchKeyEvent(event)
        }
        // widok muzyczny prowadzi fokus sam (przyciski, pasek, lista, tekst); klawisze multimedialne działają jak w odtwarzaczu
        if (stageShown) {
            // okno opcji w widoku muzycznym: WSTECZ zamyka je (nie cały odtwarzacz)
            if (stage.optionsOpen && event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_DOWN) closeOptionsBack(); return true }
            if (stage.optionsOpen) return super.dispatchKeyEvent(event)
            // (7.17) WSTECZ w polu tekstu – z powrotem na kafelek „Tekst” (dalsza nawigacja w widoku muzycznym), nie wyjście do STube
            if (event.keyCode == KeyEvent.KEYCODE_BACK && stage.handleBack(event)) return true
            if (stage.handleKey(event)) return true
            val down = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (down) stageHost.playPause(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) p?.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) p?.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) YtEngine.next(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) YtEngine.previous(this); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down && p != null) p.seekTo(p.currentPosition + SEEK_STEP_MS); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down && p != null) p.seekTo((p.currentPosition - SEEK_STEP_MS).coerceAtLeast(0)); return true }
            }
            return super.dispatchKeyEvent(event)
        }
        val hidden = !playerView.isControllerFullyVisible
        if (hidden && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            // OK: wyłącznie pokazanie paska (oba zdarzenia pochłonięte – puszczenie OK nie „klika” przycisku ⏯)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showControllerOk = true
            if (event.action == KeyEvent.ACTION_UP && showControllerOk) { showControllerOk = false; playerView.showController() }
            return true
        }
        if (event.action == KeyEvent.ACTION_UP && showControllerOk && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
            showControllerOk = false; return true
        }
        // (7.40) ◄ ► przy ukrytym panelu: puszczenie klawisza też pochłonięte – dawniej trafiało do PlayerView, który na każdą
        // strzałkę pokazywał cały panel (kafelki u góry, przyciemnienie obrazu). Zostaje sam dolny pasek postępu z czasem.
        if (hidden && p != null && event.action != KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) return true
        if (event.action == KeyEvent.ACTION_DOWN && p != null && hidden) {
            when (event.keyCode) {
                // pasek ukryty: ◄► przewija o 10 s (jak w aplikacjach YouTube na TV)
                KeyEvent.KEYCODE_DPAD_LEFT -> { seekHidden(p, -1, event.repeatCount); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (!p.isCurrentMediaItemLive) seekHidden(p, 1, event.repeatCount); return true }
                // ▲▼ przy ukrytym pasku: poprzedni / następny rozdział (bez rozdziałów – pokazanie paska)
                KeyEvent.KEYCODE_DPAD_UP -> if (chapters.isNotEmpty()) { jumpChapter(next = false); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (chapters.isNotEmpty()) { if (!jumpChapter(next = true)) playerView.showController(); return true }
            }
        }
        // pasek widoczny: ▲ z kontrolek odtwarzacza → przyciski opcji u góry, ▼ z przycisków → ⏯ (PlayerView sam tam nie prowadzi)
        if (event.action == KeyEvent.ACTION_DOWN && !hidden && !isInPip) {
            val f = window.decorView.findFocus()
            // (7.40) wspólna nawigacja obu motywów: ⏯ – ◄ ► przewijają o 10 s, ▲ pierwszy kafelek funkcji, ▼ pasek postępu;
            // pasek postępu – ◄ ► o 1 min, ▲ wraca na ⏯; kafelki – ◄ ► po kolei (na krańcach kursor zostaje), ▼ na ⏯
            val key = event.keyCode
            val arrow = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT || key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
            if (f != null && p != null && arrow) {
                val play = playPauseView(); val bar = timeBarView(); val c2 = v2c
                val dir = if (key == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                fun go(v: View?): Boolean { if (v != null && v.isShown) v.requestFocus(); playerView.showController(); return true }
                when {
                    f === play -> return when (key) {
                        KeyEvent.KEYCODE_DPAD_UP -> go(optionTiles().firstOrNull())
                        KeyEvent.KEYCODE_DPAD_DOWN -> go(bar)
                        else -> { seekShown(p, dir, SEEK_STEP_MS); true }
                    }
                    f === bar -> when (key) {
                        KeyEvent.KEYCODE_DPAD_UP -> return go(play)
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (!shelfHandleShown && !shelfShown) return go(null)      // z półką – niżej: uchwyt / kafelki półki
                        else -> { seekShown(p, dir, BAR_STEP_MS); return true }
                    }
                    // rząd funkcji (v2: ⏮ ⏭ i kafelki tuż za ⏯): ◄ ► po kolei; ◄ z pierwszej pozycji w v2 wchodzi na ⏯ (stoi obok –
                    // kursor go nie przeskakuje), w Nowoczesnym kursor zostaje; ▼ – ⏯
                    optionTiles().contains(f) -> {
                        val tiles = optionTiles(); val i = tiles.indexOf(f)
                        return when (key) {
                            KeyEvent.KEYCODE_DPAD_DOWN -> go(play)
                            KeyEvent.KEYCODE_DPAD_UP -> go(null)
                            KeyEvent.KEYCODE_DPAD_LEFT -> go(if (i > 0) tiles[i - 1] else if (c2 != null) play else null)
                            else -> go(tiles.getOrNull(i + 1))
                        }
                    }
                }
            }
            // uchwyt pod paskiem postępu: ▼ z kontrolek → uchwyt; OK / ▼ na uchwycie wysuwa półkę od dołu, ▲ wraca na ⏯
            if (shelfHandleShown && f != null) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !isInside(f, shelfHandle) && isInside(f, playerView)) { shelfHandle.requestFocus(); playerView.showController(); return true }
                if (isInside(f, shelfHandle)) {
                    playerView.showController()
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { openShelf(); return true }
                        KeyEvent.KEYCODE_DPAD_UP -> { (timeBarView()?.takeIf { it.isShown } ?: playPauseView())?.requestFocus(); return true }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
                    }
                }
            }
            // półka wysunięta: w niej pasek nie znika; ▲ z kafelków – schowanie półki (fokus na uchwycie), ▼ z kontrolek – kafelki
            if (shelfShown && f != null) {
                val inShelf = isInside(f, shelf)
                if (inShelf) playerView.showController()
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !inShelf && isInside(f, playerView)) {
                    (shelfRow.getChildAt(shelfFocus.coerceIn(0, maxOf(0, shelfRow.childCount - 1))) ?: shelfAutoplay).requestFocus()
                    playerView.showController(); return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && inShelf && isInside(f, shelfRow)) {
                    shelfFocus = shelfRow.indexOfChild(f).coerceAtLeast(0)
                    closeShelf(); return true
                }
                // na skraju półki ◄► nie wychodzą poza nią (fokus nie „przeskakuje” na kontrolki obok)
                if (inShelf && isInside(f, shelfRow) && ((event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && shelfRow.indexOfChild(f) == 0) ||
                        (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && shelfRow.indexOfChild(f) == shelfRow.childCount - 1))) return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK && playerView.isControllerFullyVisible && p != null) {
            playerView.hideController(); return true
        }
        return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    /** Pasek postępu z fokusem: v2 – pasek panelu, inaczej oś czasu kontrolera Media3. */
    private fun timeBarView(): View? = v2c?.timeBar ?: playerView.findViewById(androidx.media3.ui.R.id.exo_progress)

    /** Widoczne kafelki funkcji (rząd przycisków: u góry w Nowoczesnym, w panelu w v2) – od lewej. */
    private fun optionTiles(): List<View> =
        // (v2) ⏮ ⏭ stoją za ⏯ jako pierwsze pozycje rzędu funkcji (▲ z ⏯ wchodzi na ⏮, ◄ z ⏮ wraca na ⏯)
        listOfNotNull(v2c?.prev, v2c?.next).filter { it.isShown && it.isFocusable } +
            (if (!optionsBar.isShown) emptyList() else (0 until optionsBar.childCount).map(optionsBar::getChildAt).filter { it.visibility == View.VISIBLE && it.isFocusable })

    /** Panel sterowania widoczny w całości (testy). */
    val controllerShown: Boolean get() = playerView.isControllerFullyVisible

    /**
     * (7.40) Przewinięcie przy widocznym panelu (kursor na ⏯ – [SEEK_STEP_MS], na pasku postępu – [BAR_STEP_MS]): każde naciśnięcie
     * dodaje krok do bieżącej pozycji (dwa naciśnięcia = dwa kroki), panel zostaje na ekranie z aktualnym czasem.
     */
    private fun seekShown(p: Player, dir: Int, stepMs: Long) {
        if (!p.isCurrentMediaItemLive) {
            val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            p.seekTo((p.currentPosition + dir * stepMs).coerceIn(0, dur))
            v2c?.update()
        }
        playerView.showController()
    }

    private fun isInside(v: View, parent: View): Boolean {
        var x: View? = v
        while (x != null) { if (x === parent) return true; x = x.parent as? View }
        return false
    }

    /** OK wciśnięte przy ukrytym pasku – pokazanie paska po puszczeniu. */
    private var showControllerOk = false

    private lateinit var seekBox: LinearLayout
    private lateinit var seekBadge: TextView
    private lateinit var seekProgress: android.widget.ProgressBar
    private var seekAccum = 0L
    private val hideSeek = Runnable { seekAccum = 0; if (::seekBox.isInitialized) seekBox.visibility = View.GONE }
    /** Widoczny pasek przewijania ◄► (testy). */
    val seekBarShown get() = ::seekBox.isInitialized && seekBox.visibility == View.VISIBLE

    /** ◄► przy ukrytym pasku: przewinięcie ([SEEK_STEP_MS], przy przytrzymaniu większe) i cienki pasek z przesunięciem – bez pełnego menu. */
    private fun seekHidden(p: Player, dir: Int, repeat: Int) {
        // (7.40) zawsze 10 s na naciśnięcie (dwa naciśnięcia = 20 s; przytrzymanie = kolejne kroki po 10 s)
        val step = SEEK_STEP_MS
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (p.currentPosition + dir * step).coerceIn(0, dur)
        seekAccum += target - p.currentPosition
        p.seekTo(target)
        fun fmt(ms: Long) = (ms / 1000).let { s -> if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
        val sign = if (seekAccum >= 0) "+" else "−"
        seekBadge.text = "$sign${Math.abs(seekAccum) / 1000} s   ${fmt(target)}" + if (p.duration > 0) " / ${fmt(p.duration)}" else ""
        seekProgress.progress = if (p.duration > 0) (target * 1000 / p.duration).toInt() else 0
        // (7.23) w pionie plakietka na dole przypiętego okna 16:9 (nie na panelu pod obrazem)
        (seekBox.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (portraitActive) {
                val pv = playerView.layoutParams as FrameLayout.LayoutParams
                seekBox.measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
                lp.gravity = Gravity.TOP; lp.topMargin = (pv.topMargin + pv.height - seekBox.measuredHeight).coerceAtLeast(0)
            } else { lp.gravity = Gravity.BOTTOM; lp.topMargin = 0 }
            seekBox.layoutParams = lp
        }
        // (7.40) sam dolny pasek postępu wysuwa się od dołu (bez pełnego panelu)
        if (seekBox.visibility != View.VISIBLE && !pl.iptv.tv.ui.DevicePerformanceProfile.uiLow) {
            seekBox.animate().cancel(); seekBox.translationY = Ui.dp(36).toFloat(); seekBox.alpha = 0f
            seekBox.animate().translationY(0f).alpha(1f).setDuration(140).start()
        }
        seekBox.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeek); handler.postDelayed(hideSeek, 1500)
    }

    override fun onDestroy() {
        super.onDestroy(); handler.removeCallbacksAndMessages(null)
        panel?.close()
        YtEngine.listeners -= engineListener
        disconnect()
        if (active?.get() === this) { active = null; ModernV2.forced = null }
    }
}
