package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import pl.iptv.tv.data.Channel
import pl.iptv.tv.data.ChannelEngineConfig
import pl.iptv.tv.data.ChannelEngineOverrides
import pl.iptv.tv.data.Prefs

/**
 * (7.29+) Warstwa silników Live TV: Media3 / ExoPlayer (dotychczasowy [Playback]), wbudowany LibVLC ([LibVlcEngine]) i odtwarzacz
 * zewnętrzny ([ExternalPlayerLauncher]); jedna hierarchia ustawień ([resolveEffectivePlaybackConfig]) i jeden właściciel
 * powierzchni obrazu ([EngineController]).
 *
 * Zasady:
 *  - **Cast / DLNA ma pierwszeństwo**: przy trwającej sesji wszystkie lokalne silniki są zatrzymane, strumień obsługuje
 *    `CastHub` (+ `CastProxy`) – [PlayerKind.CAST].
 *  - **Jeden silnik naraz**: przed startem innego silnika poprzedni jest synchronicznie zwalniany (`release()` + usunięcie
 *    jego widoku z drzewa) – sprzętowy dekoder `MediaCodec` boxa (Realtek / Amlogic / MediaTek) jest wolny, bez czarnego obrazu.
 *  - Stremio i STube mają własne odtwarzacze Media3 (`StremioDecoders` / `YtEngine`) bez ustawień per kanał – resolver zwraca
 *    dla nich zawsze Media3 albo CAST (sesja Cast prowadzona przez `CastHub` jak dotąd).
 */
enum class PlayerKind(val label: String) {
    MEDIA3("Media3 / ExoPlayer"), LIBVLC("LibVLC (wbudowany)"), EXTERNAL("Odtwarzacz zewnętrzny"), CAST("Cast / DLNA");

    companion object {
        /** Wartość zapisu (`Prefs.playerKind` / [ChannelEngineConfig.playerKind]) → rodzaj; 0 (Auto / Domyślny) = Media3. */
        fun of(stored: Int) = when (stored) {
            ChannelEngineConfig.KIND_LIBVLC -> LIBVLC; ChannelEngineConfig.KIND_EXTERNAL -> EXTERNAL; else -> MEDIA3
        }
        /** Etykiety Ustawień (globalnie): 0 = Auto (Media3). */
        val GLOBAL_LABELS = listOf("Auto (Media3)", MEDIA3.label, LIBVLC.label, EXTERNAL.label)
    }
}

/** Ustawienia globalne Live TV (Ustawienia → Odtwarzanie → Silnik i akceleracja). */
data class GlobalPlaybackSettings(
    val playerKind: Int, val hwDecoder: Boolean, val afr: Boolean, val audioDelayMs: Int, val tunneling: Boolean,
) {
    companion object {
        fun current() = GlobalPlaybackSettings(Prefs.playerKind, Prefs.hwAccel && Prefs.playerEngine != Playback.ENGINE_SOFTWARE,
            Prefs.autoFrameRate, Prefs.audioDelayMs, Prefs.playerEngine == 2)
    }
}

/** Efektywna konfiguracja odtwarzania jednego kanału (wynik [resolveEffectivePlaybackConfig]). */
data class EffectivePlaybackConfig(
    val kind: PlayerKind, val hwDecoder: Boolean, val afr: Boolean, val audioDelayMs: Int,
    /** Tunelowanie – tylko Media3 (LibVLC / zewnętrzny – zawsze false). */
    val tunneling: Boolean,
    /** Rodzaj odtwarzacza z nadpisania kanału (false – z Ustawień). */
    val kindFromChannel: Boolean,
)

/**
 * (7.29+) Jedna reguła dla Live TV (i wspólna dla odtwarzaczy Stremio / STube – tam bez kanału):
 *  1) [isCastActive] → [PlayerKind.CAST] (lokalne silniki zatrzymane),
 *  2) jawny wybór kanału (`Silnik kanału`: Media3 / LibVLC / Zewnętrzny) nadpisuje globalny; parametry kanału z wartością
 *     „Domyślny” (AFR, opóźnienie dźwięku) dziedziczą globalne; dekoder / tunelowanie – z zapisu kanału (okno zapisuje je jawnie),
 *  3) bez nadpisania – ustawienia globalne (`Auto` = Media3).
 */
fun resolveEffectivePlaybackConfig(channelKey: String?, globalSettings: GlobalPlaybackSettings, isCastActive: Boolean): EffectivePlaybackConfig {
    val o = channelKey?.let { ChannelEngineOverrides.getByKey(it) }
    val kindStored = o?.playerKind?.takeIf { it != ChannelEngineConfig.KIND_DEFAULT }
    val kind = when {
        isCastActive -> PlayerKind.CAST
        kindStored != null -> PlayerKind.of(kindStored)
        else -> PlayerKind.of(globalSettings.playerKind)
    }
    val hw = o?.let { it.hwAccel && it.engine != Playback.ENGINE_SOFTWARE } ?: globalSettings.hwDecoder
    val afr = o?.afrOn(globalSettings.afr) ?: globalSettings.afr
    // przesunięcie dźwięku – zapis kanału (okno przesunięcia / „Silnik kanału”), inaczej globalne; podgląd z okna ma pierwszeństwo
    val delay = channelKey?.let { k -> pl.iptv.tv.data.AudioDelay.previewMs?.takeIf { pl.iptv.tv.data.AudioDelay.key == k } ?: ChannelEngineOverrides.delayForKey(k) }
        ?: globalSettings.audioDelayMs
    val tunnel = kind == PlayerKind.MEDIA3 && (o?.let { it.engine == 2 } ?: globalSettings.tunneling)
    return EffectivePlaybackConfig(kind, hw, kind != PlayerKind.EXTERNAL && kind != PlayerKind.CAST && afr, delay, tunnel, kindStored != null)
}

/**
 * Przesunięcie dźwięku Media3 w czasie rzeczywistym (PCM 16 bit / float): przy każdym buforze porównuje bieżące
 * [pl.iptv.tv.data.AudioDelay.liveMs] z już zastosowanym przesunięciem – opóźnienie dodatnie (dźwięk później) wstawia ciszę,
 * ujemne (dźwięk wcześniej) pomija ramki. Zegar odtwarzania liczony z ramek wyjścia, więc obraz dopasowuje się od razu, bez
 * przebudowy odtwarzacza. Po flush (przełączenie kanału / przewinięcie) przesunięcie stosowane od nowa.
 */
class AudioDelayProcessor : androidx.media3.common.audio.BaseAudioProcessor() {
    private var bpf = 0
    private var rate = 0
    private var applied = 0L
    private var silence = 0L
    private var drop = 0L

    override fun onConfigure(f: androidx.media3.common.audio.AudioProcessor.AudioFormat): androidx.media3.common.audio.AudioProcessor.AudioFormat {
        if (f.encoding != androidx.media3.common.C.ENCODING_PCM_16BIT && f.encoding != androidx.media3.common.C.ENCODING_PCM_FLOAT)
            return androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET
        bpf = f.bytesPerFrame; rate = f.sampleRate
        return f
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        // pusty bufor (potok Media3 podaje wspólny EMPTY_BUFFER, ten sam, który zwraca replaceOutputBuffer(0)) – nic do zrobienia
        if (!inputBuffer.hasRemaining()) return
        if (bpf <= 0 || rate <= 0) { val o = replaceOutputBuffer(inputBuffer.remaining()); o.put(inputBuffer); o.flip(); return }
        val target = pl.iptv.tv.data.AudioDelay.liveMs.toLong() * rate / 1000
        val diff = target - applied
        if (diff > 0) {
            val undo = minOf(diff, drop); drop -= undo; silence += diff - undo
        } else if (diff < 0) {
            val cut = minOf(-diff, silence); silence -= cut; drop += -diff - cut
        }
        applied = target
        val inFrames = inputBuffer.remaining() / bpf
        val skip = minOf(drop, inFrames.toLong()).toInt()
        drop -= skip
        inputBuffer.position(inputBuffer.position() + skip * bpf)
        val sil = silence.toInt(); silence = 0
        val size = sil * bpf + inputBuffer.remaining()
        if (size == 0) return                                      // cały bufor pominięty (ujemne przesunięcie)
        val out = replaceOutputBuffer(size)
        if (sil > 0) out.put(ByteArray(sil * bpf))
        out.put(inputBuffer)
        out.flip()
    }

    override fun onFlush() { applied = 0; silence = 0; drop = 0 }
    override fun onReset() { onFlush(); bpf = 0; rate = 0 }
}

/** Ścieżka audio / napisów silnika (id silnika, podpis). */
data class EngineTrack(val id: Int, val label: String, val selected: Boolean)

/** (7.29+) Wspólny interfejs silników obrazu Live TV – HUD, EPG, OSD przełączania i menu działają niezależnie od silnika. */
interface UnifiedPlayerEngine {
    val kind: PlayerKind
    fun start(ch: Channel, url: String, cfg: EffectivePlaybackConfig)
    /** Synchroniczne zwolnienie dekoderów, połączeń i widoku obrazu (przed startem innego silnika). */
    fun release()
    fun audioTracks(): List<EngineTrack> = emptyList()
    fun subtitleTracks(): List<EngineTrack> = emptyList()
    fun selectAudio(id: Int) {}
    fun selectSubtitle(id: Int) {}
    fun setAudioDelay(ms: Int) {}
}

/** Media3 – istniejący [Playback] (jedyny właściciel ExoPlayera Live TV; ścieżki / OSD / ponawianie – jak dotąd). */
class Media3Engine(private val a: Activity) : UnifiedPlayerEngine {
    override val kind = PlayerKind.MEDIA3
    override fun start(ch: Channel, url: String, cfg: EffectivePlaybackConfig) { Playback.play(a, ch, url) }
    override fun release() { Playback.stop() }
}

/**
 * (7.29+) Wbudowany LibVLC 3.6: własny `VLCVideoLayout` wstawiany w miejsce obrazu Media3 (pod nakładki HUD / OSD / panele),
 * nagłówki kanału (User-Agent, Referer), bufor sieci [CACHING_MS], usuwanie przeplotu (automatyczne, yadif – płynne 50 kl/s na kanałach
 * sportowych), dekoder HW (`--avcodec-hw=any`) / SW (`none`), opóźnienie dźwięku (`setAudioDelay`), ponowne połączenie po
 * błędzie (Auto-Reconnect, [RECONNECT_MAX] × [RECONNECT_MS]). Brak biblioteki natywnej (np. testy JVM, nieobsługiwane ABI) –
 * [start] zgłasza [onFailure] (kontroler wraca do Media3).
 */
class LibVlcEngine(private val a: Activity, private val container: ViewGroup, private val index: Int) : UnifiedPlayerEngine {
    override val kind = PlayerKind.LIBVLC
    var onFailure: ((String) -> Unit)? = null
    /** Klatkaż obrazu po starcie (AFR). */
    var onVideoFps: ((Float) -> Unit)? = null
    var onPlaying: (() -> Unit)? = null

    private var libVlc: org.videolan.libvlc.LibVLC? = null
    private var player: org.videolan.libvlc.MediaPlayer? = null
    private var layout: org.videolan.libvlc.util.VLCVideoLayout? = null
    private var libHw: Boolean? = null
    private val main = Handler(Looper.getMainLooper())
    private var reconnects = 0
    private var last: Triple<Channel, String, EffectivePlaybackConfig>? = null
    private var fpsReported = false
    /** Adres strumienia ustawionego w odtwarzaczu (null – nic). */
    private var playingUrl: String? = null

    val active get() = player != null

    /**
     * (7.35) Opcje instancji. Bez `clock-jitter=0` / `clock-synchro=0` z 7.34: zerowy dopuszczalny jitter sprawiał, że przy każdym
     * spóźnionym PCR (zwykłe na Wi-Fi / u dostawców IPTV) LibVLC resetował zegar – obraz w ogóle nie ruszał albo stał. Zegar i
     * kompensacja jittera – domyślne. Usuwanie przeplotu automatyczne (−1: tylko materiał z przeplotem; przy dekoderze sprzętowym
     * MediaCodec wymuszony filtr i tak był odrzucany – przy każdej zmianie formatu od nowa).
     */
    private fun options(hw: Boolean) = arrayListOf(
        "--network-caching=$cachingMs", "--live-caching=$cachingMs",
        "--deinterlace=-1", "--deinterlace-mode=yadif",
        if (hw) "--avcodec-hw=any" else "--avcodec-hw=none", "--http-reconnect", "--stats",
        // (Po 7.40) spóźnione klatki porzucane / pomijane zamiast narastającego opóźnienia obrazu (jawnie – niezależnie od domyślnych)
        "--drop-late-frames", "--skip-frames",
        "--no-video-title-show", "--no-sub-autodetect-file",
    )

    /**
     * Opcje strumienia na obiekcie `Media` (demuxer sieciowy czyta je stąd, nie z instancji) – przed `mp.media = m`.
     * (Po 7.40) bufor [cachingMs]: [CACHING_MS] 500 ms (szybki start po zmianie kanału), a dla kanału, który przy takim buforze
     * się przycina ([REBUFFER_TRIGGER] przycięcia w [REBUFFER_WINDOW_MS]) – [CACHING_SAFE_MS] do końca sesji ([slowChannels]).
     */
    private fun mediaOptions() = listOf(":network-caching=$cachingMs", ":live-caching=$cachingMs", ":http-reconnect")

    /** Bufor sieci bieżącego kanału (ms). */
    var cachingMs = CACHING_MS; private set
    private val rebufferAt = ArrayDeque<Long>()
    /** Strumień tego startu choć raz ruszył („Playing”) – błąd przed tym przy dekoderze sprzętowym kończy się próbą programową. */
    private var everPlayed = false
    private var softwareFallback = false
    /** Starty z dekoderem programowym po błędach sprzętowego / podniesienia bufora po przycięciach (testy, diagnostyka). */
    var softwareFallbacks = 0; private set
    var cachingRaises = 0; private set

    /** Przycięcie (buforowanie w trakcie odtwarzania): drugie w oknie – większy bufor dla tego kanału i ponowne połączenie. */
    private fun onRebuffer(now: Long) {
        pl.iptv.tv.remote.LiveProbe.rebuffer("LibVLC")
        rebufferAt.addLast(now)
        while (rebufferAt.isNotEmpty() && now - rebufferAt.first() > REBUFFER_WINDOW_MS) rebufferAt.removeFirst()
        if (rebufferAt.size < REBUFFER_TRIGGER || cachingMs >= CACHING_SAFE_MS || background) return
        rebufferAt.clear()
        last?.first?.key?.let { slowChannels += it }
        cachingRaises++
        android.util.Log.i(TAG, "przycięcia przy buforze $cachingMs ms – kanał dostaje $CACHING_SAFE_MS ms")
        main.removeCallbacks(reconnect); main.post(reconnect)
    }

    /** Wstępne zatrzymania strumienia przy serii zmian kanału / miękkie restarty strażnika buforowania (testy, diagnostyka). */
    var preStops = 0; private set
    var bufferResets = 0; private set

    /**
     * (Po 7.40) Zapowiedź zmiany kanału (seria ▲▼ – nowy kanał ruszy po opóźnieniu przełączania): bieżący strumień zatrzymany
     * OD RAZU na wątku sterującym – natywny moduł HTTP zamyka gniazdo u dostawcy, zanim otworzy się następne (limit jednego
     * połączenia). Odpowiednik [Playback.prepareSwitch]; dawniej LibVLC grał stary kanał przez całe opóźnienie.
     */
    fun prepareSwitch() {
        val mp = player ?: return
        if (background || playingUrl == null) return
        val gen = generation
        requestedAt = 0                      // powrót na ten sam kanał po zatrzymaniu to nowy start, nie powtórzone żądanie
        main.removeCallbacks(reconnect); main.removeCallbacks(coldWatch); main.removeCallbacks(bufferWatch); coldGen = 0; bufferGen = 0
        control.post {
            synchronized(lock) {
                if (gen != generation || player !== mp || playingUrl == null) return@synchronized
                runCatching { mp.stop() }; playingUrl = null; preStops++
            }
        }
    }

    /** Numer ostatniego żądania startu – starsze (szybkie przełączanie kanałów) są pomijane na wątku sterującym. */
    @Volatile private var generation = 0
    private val lock = Any()

    /** (7.40) Kanał gra w tle pod menu: obraz odpięty, dźwięk idzie dalej ([toBackground] / [toForeground]). */
    var background = false; private set
    /** Liczba powrotów z tła bez ponownego startu strumienia (testy, diagnostyka). */
    var resumedFromBackground = 0; private set

    /**
     * (7.40) Ekran odtwarzacza schowany pod menu (Ustawienia, Program TV, menu ikon): ten sam odtwarzacz LibVLC gra dalej – widok
     * obrazu odpięty i ścieżka obrazu wyłączona (bez dekodowania), dźwięk bez przerwy i bez zmiany silnika. Dawniej (7.39) kanał
     * przechodził wtedy na Media3 – słychać było inną głośność i chwilę przerwy. false – nic nie gra.
     */
    fun toBackground(): Boolean {
        val p = player ?: return false
        if (background) return true
        synchronized(lock) { runCatching { p.setVideoTrackEnabled(false) }; runCatching { p.detachViews() } }
        background = true
        return true
    }

    /** Powrót na ekran odtwarzacza: widok obrazu podpięty z powrotem, ścieżka obrazu włączona (dźwięk nieprzerwany). */
    fun toForeground() {
        if (!background) return
        background = false
        val p = player ?: return; val lay = layout ?: return
        synchronized(lock) { runCatching { p.attachViews(lay, null, false, false) }; runCatching { p.setVideoTrackEnabled(true) } }
    }

    override fun start(ch: Channel, url: String, cfg: EffectivePlaybackConfig) {
        // (7.40) powrót z tła na ten sam kanał: strumień już gra – tylko obraz z powrotem, bez ponownego łączenia
        if (background && !internalStart) {
            toForeground()
            if (playingUrl == url && last?.first?.key == ch.key && libHw == cfg.hwDecoder && runCatching { player?.isPlaying == true }.getOrDefault(false)) {
                last = Triple(ch, url, cfg); resumedFromBackground++
                return
            }
        }
        // (Po 7.40) to samo żądanie tuż po poprzednim (onStart → onResume / zmiana fokusu okna przy starcie launchera): pierwszy
        // `play()` jeszcze trwa albo właśnie ruszył – drugi przerwałby go (`stop()` + nowe połączenie = zamrożona pierwsza klatka)
        val nowMs = android.os.SystemClock.uptimeMillis()
        if (!internalStart && player != null && last?.first?.key == ch.key && last?.second == url && libHw == cfg.hwDecoder &&
            nowMs - requestedAt < DUPLICATE_START_MS) { last = Triple(ch, url, cfg); duplicateStarts++; coldArmed = false; return }
        requestedAt = nowMs
        main.removeCallbacks(reconnect); main.removeCallbacks(coldWatch); main.removeCallbacks(surfaceWait)
        if (last?.first?.key != ch.key || last?.second != url) { reconnects = 0; everPlayed = false; softwareFallback = false; rebufferAt.clear() }
        cachingMs = if (ch.key in slowChannels) CACHING_SAFE_MS else CACHING_MS
        main.removeCallbacks(bufferWatch); bufferGen = 0
        last = Triple(ch, url, cfg); fpsReported = false
        val cold = coldArmed && !internalStart; coldArmed = false
        coldGen = 0; resetWatchState()
        try {
            // inny tryb dekodera – nowa instancja LibVLC (opcje instancji stałe)
            if (libHw != cfg.hwDecoder) synchronized(lock) { releaseNative() }
            val lib = libVlc ?: org.videolan.libvlc.LibVLC(a.applicationContext, options(cfg.hwDecoder)).also { libVlc = it; libHw = cfg.hwDecoder }
            val lay = layout ?: org.videolan.libvlc.util.VLCVideoLayout(a).also { v ->
                layout = v; v.isFocusable = false; v.tag = VLC_VIEW_TAG
                container.addView(v, index.coerceIn(0, container.childCount), ViewGroup.LayoutParams(-1, -1))
            }
            val mp = player ?: org.videolan.libvlc.MediaPlayer(lib).also { p ->
                player = p
                p.attachViews(lay, null, false, false)
                p.setEventListener { e -> onEvent(p, e) }
            }
            val ua = ch.userAgent.ifBlank { pl.iptv.tv.data.Repository.userAgent }
            val gen = ++generation
            // (7.35) zatrzymanie poprzedniego strumienia + nowy adres + start poza głównym wątkiem: `stop()` LibVLC czeka na wątek
            // wejścia (do kilku sekund przy wolnym serwerze) i blokowało interfejs przy każdej zmianie kanału. Kolejność zostaje
            // (najpierw stop – dostawcy z limitem jednego połączenia, 7.33), a przy szybkim przełączaniu wykonywane jest tylko
            // ostatnie żądanie (starsze pomijane po numerze).
            if (cold && ColdStartGate.kicksLeft > 0) coldGen = gen
            // (Po 7.40) `play()` dopiero, gdy widok obrazu jest w oknie, po układzie (szerokość i wysokość > 0) i podpięty do
            // wyjścia obrazu – przy pierwszym starcie widok powstał przed chwilą; start w tej samej klatce dawał wyjście obrazu
            // o rozmiarze 0 × 0 (czarny / zamrożony obraz do zmiany kanału). Gotowy widok (zmiana kanału) – bez opóźnienia.
            whenSurfaceReady(gen, lay, mp) { control.post {
                synchronized(lock) {
                    if (gen != generation || player !== mp) return@synchronized
                    try {
                        if (playingUrl != null) runCatching { mp.stop() }
                        playingUrl = url
                        val m = org.videolan.libvlc.Media(lib, Uri.parse(url))
                        m.addOption(":http-user-agent=$ua")
                        if (ch.referrer.isNotBlank()) m.addOption(":http-referrer=${ch.referrer}")
                        mediaOptions().forEach { m.addOption(it) }
                        m.setHWDecoderEnabled(cfg.hwDecoder, false)
                        mp.media = m; m.release()
                        mp.setAudioDelay(cfg.audioDelayMs * 1000L)
                        mp.play()
                        if (background) runCatching { mp.setVideoTrackEnabled(false) }      // w tle – nadal sam dźwięk
                        playStartedAt = android.os.SystemClock.uptimeMillis()
                        if (coldGen == gen) main.post { if (gen == generation) { main.removeCallbacks(coldWatch); main.postDelayed(coldWatch, ColdStartGate.WATCH_TICK_MS) } }
                        if (!background) main.post { if (gen == generation) { bufferGen = gen; bufferKicked = false; main.removeCallbacks(bufferWatch); main.postDelayed(bufferWatch, BUFFER_STALL_MS) } }
                    } catch (t: Throwable) {
                        android.util.Log.w(TAG, "LibVLC start: ${t.javaClass.simpleName}: ${t.message}")
                        main.post { if (gen == generation) { release(); onFailure?.invoke(t.message ?: t.javaClass.simpleName) } }
                    }
                }
            } }
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "LibVLC niedostępny: ${t.javaClass.simpleName}: ${t.message}")
            release(); onFailure?.invoke(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun onEvent(p: org.videolan.libvlc.MediaPlayer, e: org.videolan.libvlc.MediaPlayer.Event) {
        when (e.type) {
            org.videolan.libvlc.MediaPlayer.Event.Playing -> { pl.iptv.tv.remote.LiveProbe.playing("LibVLC"); if (playingAt == 0L) playingAt = android.os.SystemClock.uptimeMillis(); everPlayed = true; reconnects = 0; last?.third?.audioDelayMs?.takeIf { it != 0 }?.let { d -> runCatching { p.setAudioDelay(d * 1000L) } }; onPlaying?.invoke() }
            org.videolan.libvlc.MediaPlayer.Event.Vout -> {
                voutCount = runCatching { e.voutCount }.getOrDefault(0)
                if (voutCount > 0) pl.iptv.tv.remote.LiveProbe.frame("LibVLC")
                if (!fpsReported) runCatching {
                    p.currentVideoTrack?.let { t -> if (t.frameRateDen > 0 && t.frameRateNum > 0) { fpsReported = true; onVideoFps?.invoke(t.frameRateNum.toFloat() / t.frameRateDen) } }
                }
            }
            org.videolan.libvlc.MediaPlayer.Event.TimeChanged -> { val t = runCatching { e.timeChanged }.getOrDefault(0L); if (t != lastTime) { lastTime = t; timeAt = android.os.SystemClock.uptimeMillis(); timeEvents++ } }
            org.videolan.libvlc.MediaPlayer.Event.Buffering -> {
                val b = runCatching { e.buffering }.getOrDefault(100f); val now = android.os.SystemClock.uptimeMillis()
                if (b != buffering) bufferingAt = now
                // przycięcie = buforowanie w trakcie odtwarzania (nie pierwsze napełnianie bufora po starcie)
                if (b < 100f && buffering >= 100f && playingAt > 0 && now - playingAt > REBUFFER_GRACE_MS) onRebuffer(now)
                buffering = b
            }
            org.videolan.libvlc.MediaPlayer.Event.EncounteredError, org.videolan.libvlc.MediaPlayer.Event.EndReached ->
                if (reconnects < RECONNECT_MAX) {
                    reconnects++
                    // (Po 7.40) ostatnia próba kanału, który ani razu nie ruszył na dekoderze sprzętowym – programowy (potem dopiero Media3)
                    if (reconnects == RECONNECT_MAX && !everPlayed && last?.third?.hwDecoder == true) softwareFallback = true
                    main.postDelayed(reconnect, RECONNECT_MS)
                }
                else { pl.iptv.tv.remote.LiveProbe.error("LibVLC", "strumień nie odpowiada po $RECONNECT_MAX próbach"); onFailure?.invoke("Strumień nie odpowiada (LibVLC)") }
        }
    }

    /** Ponowne połączenie po błędzie strumienia – także w tle (bez przywracania obrazu: ekran odtwarzacza jest schowany). */
    private var internalStart = false
    private val reconnect = Runnable { last?.let { (c, u, cfg) -> if (player != null) {
        val use = if (softwareFallback && cfg.hwDecoder) cfg.copy(hwDecoder = false).also { softwareFallbacks++; android.util.Log.w(TAG, "dekoder sprzętowy nie ruszył – próba programowa") } else cfg
        internalStart = true; try { start(c, u, use) } finally { internalStart = false }
    } } }

    // ---------- (Po 7.40) zimny start: powierzchnia, strażnik pierwszej klatki, podwójny start ----------

    /** Czas ostatniego żądania startu (ochrona przed podwójnym `play()` – [DUPLICATE_START_MS]). */
    private var requestedAt = 0L
    /** Pominięte powtórzone żądania startu / miękkie restarty strażnika (testy, diagnostyka). */
    var duplicateStarts = 0; private set
    var coldRestarts = 0; private set
    private var coldArmed = false
    /** Numer żądania startu pilnowanego przez strażnika (0 – brak). */
    @Volatile private var coldGen = 0
    @Volatile private var playingAt = 0L
    @Volatile private var voutCount = 0
    @Volatile private var lastTime = -1L
    @Volatile private var timeAt = 0L
    @Volatile private var timeEvents = 0
    @Volatile private var buffering = 100f
    private var pictures = -1
    private var picturesAt = 0L
    private var statsWork = false
    private var seenTime = 0

    /** (Po 7.42) Widok obrazu i stan odtwarzania – strażnik obrazu na ekranie ([ColdStartGate.PictureJudge]). */
    val videoRoot: View? get() = layout
    val playingNow: Boolean get() = !background && runCatching { player?.isPlaying == true }.getOrDefault(false)
    @Volatile var pictureRestarts = 0; private set
    /** Obraz na ekranie stoi przy trwającym odtwarzaniu: `stop()` → widoki podpięte od nowa → `play()`. */
    fun pictureRestart(): Boolean {
        val mp = player ?: return false
        pictureRestarts++
        android.util.Log.w(TAG, "obraz na ekranie stoi przy trwającym odtwarzaniu – restart z widokiem podpiętym od nowa")
        main.removeCallbacks(coldWatch)
        softRestart(generation, mp, reattach = true)
        return true
    }

    /** Najbliższy [start] (kanał z akcji startowej) dostaje strażnika pierwszej klatki. */
    fun armColdStart() { coldArmed = true }

    private fun resetWatchState() { playingAt = 0; voutCount = 0; lastTime = -1; timeAt = 0; timeEvents = 0; buffering = 100f; bufferingAt = 0; pictures = -1; picturesAt = 0; statsWork = false; seenTime = 0 }

    /** Widok obrazu w oknie, po układzie i podpięty do wyjścia obrazu LibVLC. */
    private fun surfaceReady(lay: View, mp: org.videolan.libvlc.MediaPlayer): Boolean =
        lay.isAttachedToWindow && lay.width > 0 && lay.height > 0 &&
            // podpięcie do wyjścia obrazu sprawdzane tylko do pierwszego startu na tym widoku: gdyby biblioteka zgłaszała je
            // inaczej, każda zmiana kanału czekałaby pełny limit – po pierwszym przejściu wystarcza układ widoku
            (surfaceChecked || runCatching { mp.getVLCVout().areViewsAttached() }.getOrDefault(true))
    private var surfaceChecked = false

    private var surfaceWait: Runnable = Runnable {}

    /** [go] od razu przy gotowym widoku (albo w tle – sam dźwięk); inaczej po układzie, najwyżej po [ColdStartGate.SURFACE_LIMIT_MS]. */
    private fun whenSurfaceReady(gen: Int, lay: View, mp: org.videolan.libvlc.MediaPlayer, go: () -> Unit) {
        if (background) { go(); return }
        if (surfaceReady(lay, mp)) { surfaceChecked = true; go(); return }
        val t0 = android.os.SystemClock.uptimeMillis()
        val r = object : Runnable {
            override fun run() {
                if (gen != generation || player !== mp) return
                val waited = android.os.SystemClock.uptimeMillis() - t0
                if (background || surfaceReady(lay, mp) || waited >= ColdStartGate.SURFACE_LIMIT_MS) {
                    if (waited >= ColdStartGate.SURFACE_LIMIT_MS) android.util.Log.w(TAG, "widok obrazu niegotowy po $waited ms – start mimo to")
                    surfaceChecked = true
                    go()
                } else main.postDelayed(this, 50)
            }
        }
        surfaceWait = r
        main.post(r)
    }

    /**
     * Strażnik pierwszej klatki zimnego startu (główny wątek, co [ColdStartGate.WATCH_TICK_MS], od zdarzenia „Playing”):
     *  - **brak wyjścia obrazu**: strumień ma ścieżkę obrazu, a po [ColdStartGate.VOUT_LIMIT_MS] `voutCount == 0`,
     *  - **zamrożona pierwsza klatka**: wyjście obrazu jest, czas strumienia płynie (zdarzenia `TimeChanged`), a licznik
     *    wyświetlonych klatek (statystyki LibVLC, tylko gdy na tym urządzeniu działają) stoi [ColdStartGate.FIRST_FRAME_STALL_MS],
     *  - **całość stoi**: czas ruszył i zatrzymał się na [ColdStartGate.FIRST_FRAME_STALL_MS] bez buforowania.
     * Wtedy miękki restart ([softRestart]: `stop()` → `play()` tego samego `Media`), najwyżej [ColdStartGate.MAX_KICKS] na
     * uruchomienie aplikacji. Radio (bez ścieżki obrazu), buforowanie i gra w tle nie są oceniane. Okno obserwacji:
     * [ColdStartGate.FIRST_FRAME_WINDOW_MS] od „Playing” – potem strażnik kończy, gdy obraz płynie.
     */
    private val coldWatch = object : Runnable {
        override fun run() {
            val p = player; val gen = coldGen
            if (p == null || gen == 0 || gen != generation || background) { coldGen = 0; return }
            val now = android.os.SystemClock.uptimeMillis()
            val at = playingAt
            if (at == 0L) { main.postDelayed(this, ColdStartGate.WATCH_TICK_MS); return }     // jeszcze się łączy – sprawa ponowień
            val since = now - at
            val hasVideo = runCatching { p.videoTracks?.any { it.id >= 0 } == true }.getOrDefault(false)
            val shown = runCatching { val m = p.media; val st = m?.stats; m?.release(); st?.displayedPictures ?: -1 }.getOrDefault(-1)
            if (shown > 0) statsWork = true
            val timeMoved = timeEvents != seenTime; seenTime = timeEvents
            val busy = buffering < 100f
            if (shown != pictures || busy || picturesAt == 0L) { pictures = shown; picturesAt = now }
            val noVout = hasVideo && voutCount == 0 && since >= ColdStartGate.VOUT_LIMIT_MS
            // klatki stoją, a czas płynie (dźwięk gra): po pierwszej klatce albo bez żadnej klatki mimo wyjścia obrazu
            val timeRuns = timeAt > 0 && now - timeAt < 1_000
            val frozenVideo = hasVideo && voutCount > 0 && !busy && timeRuns && ColdStartGate.stalled(now, picturesAt) &&
                statsWork
            val frozenAll = !busy && timeAt > 0 && ColdStartGate.stalled(now, timeAt) && runCatching { p.isPlaying }.getOrDefault(false)
            if (noVout || frozenVideo || frozenAll) {
                if (!ColdStartGate.takeKick()) { coldGen = 0; return }
                coldRestarts++
                android.util.Log.w(TAG, "zimny start: " + (if (noVout) "brak wyjścia obrazu po $since ms" else if (frozenVideo) "obraz stoi przy płynącym czasie" else "czas strumienia stoi") +
                    " – miękki restart (próba ${ColdStartGate.kicks} z ${ColdStartGate.MAX_KICKS})")
                softRestart(gen, p, reattach = ColdStartGate.kicks >= ColdStartGate.MAX_KICKS)
                return
            }
            val flowing = if (statsWork) shown > 0 && now - picturesAt < 2 * ColdStartGate.WATCH_TICK_MS || timeMoved else timeMoved
            if (since >= ColdStartGate.FIRST_FRAME_WINDOW_MS + ColdStartGate.FIRST_FRAME_STALL_MS && (flowing || !hasVideo) && !noVout) {
                android.util.Log.i(TAG, "zimny start: obraz płynie (wyjścia obrazu: $voutCount, klatek: $shown, po $since ms)")
                coldGen = 0; return
            }
            if (since >= COLD_GIVE_UP_MS) { coldGen = 0; return }
            main.postDelayed(this, ColdStartGate.WATCH_TICK_MS)
        }
    }

    // ---------- (Po 7.40) strażnik buforowania po zmianie kanału ----------

    @Volatile private var playStartedAt = 0L
    @Volatile private var bufferingAt = 0L
    private var bufferGen = 0
    private var bufferKicked = false

    /**
     * Po starcie kanału: brak zdarzenia „Playing” przez [BUFFER_STALL_MS] od `play()` albo buforowanie stojące w miejscu
     * (ta sama wartość < 100 %) przez [BUFFER_STALL_MS] → JEDEN miękki restart połączenia ([softRestart]) na ten start.
     * Kończy, gdy czas strumienia płynie przy pełnym buforze albo po [BUFFER_WATCH_MAX_MS]; w tle nie działa.
     */
    private val bufferWatch = object : Runnable {
        override fun run() {
            val p = player; val gen = bufferGen
            if (p == null || gen == 0 || gen != generation || background || bufferKicked) return
            val now = android.os.SystemClock.uptimeMillis()
            val noPlaying = playingAt == 0L && now - playStartedAt >= BUFFER_STALL_MS
            val stuck = playingAt != 0L && buffering < 100f && bufferingAt > 0 && now - bufferingAt >= BUFFER_STALL_MS
            if (noPlaying || stuck) {
                bufferKicked = true; bufferResets++
                android.util.Log.w(TAG, (if (noPlaying) "brak startu strumienia" else "buforowanie stoi na ${buffering.toInt()} %") +
                    " od $BUFFER_STALL_MS ms – miękki restart połączenia")
                softRestart(gen, p, reattach = false)
                return
            }
            if (playingAt != 0L && buffering >= 100f && timeEvents > 0) return        // gra
            if (now - playStartedAt < BUFFER_WATCH_MAX_MS) main.postDelayed(this, 500)
        }
    }

    /** `stop()` → `play()` na tym samym `Media` (wątek sterujący, pod zamkiem);
 ostatnia próba – widok obrazu podpięty od nowa. */
    private fun softRestart(gen: Int, mp: org.videolan.libvlc.MediaPlayer, reattach: Boolean) {
        resetWatchState()
        val lay = layout
        control.post {
            synchronized(lock) {
                if (gen != generation || player !== mp) return@synchronized
                runCatching {
                    mp.stop()
                    if (reattach && lay != null && !background) { runCatching { mp.detachViews() }; mp.attachViews(lay, null, false, false) }
                    mp.play()
                    playStartedAt = android.os.SystemClock.uptimeMillis()
                }.onFailure { android.util.Log.w(TAG, "miękki restart: ${it.javaClass.simpleName}: ${it.message}") }
            }
            main.post { if (gen == generation && coldGen == gen) { main.removeCallbacks(coldWatch); main.postDelayed(coldWatch, ColdStartGate.WATCH_TICK_MS) } }
        }
    }

    override fun audioTracks(): List<EngineTrack> {
        val p = player ?: return emptyList(); val cur = p.audioTrack
        return p.audioTracks.orEmpty().filter { it.id >= 0 }.map { EngineTrack(it.id, it.name ?: "Ścieżka ${it.id}", it.id == cur) }
    }
    override fun subtitleTracks(): List<EngineTrack> {
        val p = player ?: return emptyList(); val cur = p.spuTrack
        return p.spuTracks.orEmpty().map { EngineTrack(it.id, if (it.id < 0) "Wyłączone" else it.name ?: "Napisy ${it.id}", it.id == cur) }
    }
    override fun selectAudio(id: Int) { player?.setAudioTrack(id) }
    override fun selectSubtitle(id: Int) { player?.setSpuTrack(id) }
    override fun setAudioDelay(ms: Int) { player?.setAudioDelay(ms * 1000L) }

    /** Zatrzymanie, odpięcie i zwolnienie odtwarzacza i widoku (instancja LibVLC zostaje do [releaseNative]). */
    override fun release() { synchronized(lock) {
        generation++; background = false
        main.removeCallbacks(reconnect); main.removeCallbacks(coldWatch); main.removeCallbacks(surfaceWait); main.removeCallbacks(bufferWatch)
        coldGen = 0; bufferGen = 0; coldArmed = false; requestedAt = 0
        player?.let { p -> runCatching { p.setEventListener(null) }; runCatching { p.stop() }; runCatching { p.detachViews() }; runCatching { p.release() } }
        player = null
        layout?.let { v -> runCatching { (v.parent as? ViewGroup)?.removeView(v) } }
        layout = null; surfaceChecked = false
        releaseNative()
    } }

    private fun releaseNative() {
        player?.let { p -> runCatching { p.stop() }; runCatching { p.detachViews() }; runCatching { p.release() } }; player = null; playingUrl = null
        libVlc?.let { runCatching { it.release() } }; libVlc = null; libHw = null
    }

    companion object {
        const val TAG = "LibVlcEngine"
        const val VLC_VIEW_TAG = "vlc_video_layout"
        /**
         * Bufor sieciowy / strumieni na żywo LibVLC (ms). (Po 7.40) 500 – szybki start po zmianie kanału; kanał, który się przy
         * nim przycina, dostaje [CACHING_SAFE_MS] (dawne 1000) do końca sesji.
         */
        const val CACHING_MS = 500
        const val CACHING_SAFE_MS = 1000
        const val REBUFFER_TRIGGER = 2
        const val REBUFFER_WINDOW_MS = 25_000L
        /** Buforowanie w tym czasie od „Playing” to jeszcze start, nie przycięcie. */
        const val REBUFFER_GRACE_MS = 3_000L
        /** Kanały z podniesionym buforem w tej sesji aplikacji. */
        val slowChannels: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        /** Strażnik buforowania po zmianie kanału: próg zastoju i najdłuższy czas obserwacji jednego startu. */
        const val BUFFER_STALL_MS = 4_000L
        const val BUFFER_WATCH_MAX_MS = 20_000L
        /** Wspólny wątek sterujący (stop / nowy adres / play) – jedna kolejka dla wszystkich instancji silnika. */
        private val control: Handler by lazy { Handler(android.os.HandlerThread("VlcControl").apply { start() }.looper) }
        const val RECONNECT_MAX = 3
        const val RECONNECT_MS = 2_000L
        /** (Po 7.40) To samo żądanie startu w tym czasie od poprzedniego jest pomijane (pierwszy `play()` nie jest przerywany). */
        const val DUPLICATE_START_MS = 2_000L
        /** Strażnik pierwszej klatki kończy najpóźniej po tym czasie od „Playing”. */
        const val COLD_GIVE_UP_MS = 12_000L
    }
}

/**
 * (7.29+) Odtwarzacz zewnętrzny (wybór systemowy, np. VLC / MX Player / Just Player): ACTION_VIEW z tytułem i nagłówkami.
 * Ochrona przed pętlą: ten sam kanał i adres uruchamiany najwyżej raz na „wejście” – powrót do aplikacji nie otwiera go
 * ponownie ([shouldLaunch]); ponowne otwarcie tylko na żądanie (OK) albo po przełączeniu na inny kanał.
 */
object ExternalPlayerLauncher {
    const val INFO = "Ustawienia obrazu, dźwięku i AFR obsługuje wybrana aplikacja zewnętrzna"
    const val PLAYING = "Kanał odtwarzany w aplikacji zewnętrznej\nOK – otwórz ponownie • ▲▼ – zmiana kanału"
    const val NO_APP = "Brak aplikacji do odtwarzania wideo – zainstaluj np. VLC"
    @Volatile var lastKey: String? = null; private set
    @Volatile var launches = 0; private set

    fun keyOf(ch: Channel, url: String) = ch.key + "|" + url
    fun shouldLaunch(ch: Channel, url: String) = lastKey != keyOf(ch, url)
    fun forget() { lastKey = null }

    /** Uruchomienie (bez sprawdzania pętli – [force] z OK). Zwraca false, gdy nie ma aplikacji. */
    fun launch(a: Activity, ch: Channel, url: String): Boolean {
        val headers = buildMap { put("User-Agent", ch.userAgent.ifBlank { pl.iptv.tv.data.Repository.userAgent }); if (ch.referrer.isNotBlank()) put("Referer", ch.referrer) }
        val view = StremioDecoders.externalView(url, ch.name, 0, headers)
        lastKey = keyOf(ch, url)
        return try {
            a.startActivity(Intent.createChooser(view, ch.name)); launches++; true
        } catch (t: Throwable) { false }
    }
}

/**
 * (7.29+) Właściciel silnika Live TV w [PlayerActivity]: przełączanie Media3 ↔ LibVLC ↔ zewnętrzny ↔ Cast zawsze przez
 * synchroniczne zwolnienie poprzedniego silnika ([switchTo]) – nigdy dwa dekodery naraz.
 */
class EngineController(private val a: Activity, private val videoView: () -> View) {
    var current: PlayerKind = PlayerKind.MEDIA3; private set
    var vlc: LibVlcEngine? = null; private set
    var onVlcFailure: ((String) -> Unit)? = null
    var onVlcFps: ((Float) -> Unit)? = null
    /** Liczba przełączeń silnika (diagnostyka / testy). */
    var switches = 0; private set

    val vlcActive get() = current == PlayerKind.LIBVLC && vlc?.active == true

    /** Przejście na [kind]: poprzedni silnik zwolniony synchronicznie, widok obrazu Media3 ukryty / przywrócony. */
    fun switchTo(kind: PlayerKind) {
        if (kind == current && kind != PlayerKind.LIBVLC) return
        if (kind != current) switches++
        when (kind) {
            PlayerKind.MEDIA3 -> { releaseVlc(); videoView().visibility = View.VISIBLE }
            PlayerKind.LIBVLC -> {
                if (current != PlayerKind.LIBVLC && Playback.active) Playback.stop()     // MediaCodec Media3 zwolniony przed LibVLC
                videoView().visibility = View.INVISIBLE
                if (vlc == null) {
                    val v = videoView(); val parent = v.parent as ViewGroup
                    vlc = LibVlcEngine(a, parent, parent.indexOfChild(v) + 1).also { e ->
                        e.onFailure = { msg -> onVlcFailure?.invoke(msg) }
                        e.onVideoFps = { f -> onVlcFps?.invoke(f) }
                    }
                }
            }
            PlayerKind.EXTERNAL, PlayerKind.CAST -> { releaseVlc(); if (kind == PlayerKind.EXTERNAL && Playback.active) Playback.stop(); videoView().visibility = View.VISIBLE }
        }
        current = kind
    }

    /**
     * (Po 7.40) Zapowiedź zmiany kanału dla bieżącego silnika (seria ▲▼): połączenie porzucanego kanału zamykane od razu –
     * Media3 [Playback.prepareSwitch], LibVLC [LibVlcEngine.prepareSwitch].
     */
    fun prepareSwitch() {
        when (current) {
            PlayerKind.MEDIA3 -> Playback.prepareSwitch()
            PlayerKind.LIBVLC -> vlc?.prepareSwitch()
            else -> {}
        }
    }

    fun releaseVlc() {
 vlc?.release(); vlc = null; if (backgroundOwner?.get() === this) backgroundOwner = null }

    /** Wyjście z odtwarzacza / koniec: LibVLC zwolniony (Media3 – zarządza nim [Playback], jak dotąd). */
    fun releaseAll() { releaseVlc(); if (current == PlayerKind.LIBVLC) { current = PlayerKind.MEDIA3; videoView().visibility = View.VISIBLE } }

    /**
     * (7.40) Kanał z LibVLC zostaje w tle pod menu (ten sam silnik, sam dźwięk – [LibVlcEngine.toBackground]); true – gra w tle.
     * Tło kończy [stopBackground] (start innego odtwarzania Live TV, STube / Stremio, wyjście z aplikacji) albo powrót na ekran
     * odtwarzacza (`start` tego samego kanału przywraca obraz).
     */
    fun keepInBackground(): Boolean {
        if (!vlcActive || vlc?.toBackground() != true) return false
        backgroundOwner = java.lang.ref.WeakReference(this)
        return true
    }

    companion object {
        /** Kontroler, którego LibVLC gra teraz w tle (najwyżej jeden). */
        @Volatile private var backgroundOwner: java.lang.ref.WeakReference<EngineController>? = null
        val backgroundActive: Boolean get() = backgroundOwner?.get()?.vlc?.background == true

        /** Koniec gry w tle: LibVLC zwolniony (inny dźwięk ma pierwszeństwo – nigdy dwa strumienie naraz). */
        fun stopBackground() {
            val c = backgroundOwner?.get(); backgroundOwner = null
            if (c != null && c.vlc?.background == true) c.releaseAll()
        }
    }
}
