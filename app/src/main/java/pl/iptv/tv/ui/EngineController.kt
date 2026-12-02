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
        "--network-caching=$CACHING_MS", "--live-caching=$CACHING_MS",
        "--deinterlace=-1", "--deinterlace-mode=yadif",
        if (hw) "--avcodec-hw=any" else "--avcodec-hw=none", "--http-reconnect", "--no-stats",
        "--no-video-title-show", "--no-sub-autodetect-file",
    )

    /** Opcje strumienia na obiekcie `Media` (demuxer sieciowy czyta je stąd, nie z instancji) – przed `mp.media = m`. */
    private fun mediaOptions() = listOf(":network-caching=$CACHING_MS", ":live-caching=$CACHING_MS", ":http-reconnect")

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
        main.removeCallbacks(reconnect)
        if (last?.first?.key != ch.key || last?.second != url) reconnects = 0
        last = Triple(ch, url, cfg); fpsReported = false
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
            control.post {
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
                    } catch (t: Throwable) {
                        android.util.Log.w(TAG, "LibVLC start: ${t.javaClass.simpleName}: ${t.message}")
                        main.post { if (gen == generation) { release(); onFailure?.invoke(t.message ?: t.javaClass.simpleName) } }
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "LibVLC niedostępny: ${t.javaClass.simpleName}: ${t.message}")
            release(); onFailure?.invoke(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun onEvent(p: org.videolan.libvlc.MediaPlayer, e: org.videolan.libvlc.MediaPlayer.Event) {
        when (e.type) {
            org.videolan.libvlc.MediaPlayer.Event.Playing -> { reconnects = 0; last?.third?.audioDelayMs?.takeIf { it != 0 }?.let { d -> runCatching { p.setAudioDelay(d * 1000L) } }; onPlaying?.invoke() }
            org.videolan.libvlc.MediaPlayer.Event.Vout -> if (!fpsReported) runCatching {
                p.currentVideoTrack?.let { t -> if (t.frameRateDen > 0 && t.frameRateNum > 0) { fpsReported = true; onVideoFps?.invoke(t.frameRateNum.toFloat() / t.frameRateDen) } }
            }
            org.videolan.libvlc.MediaPlayer.Event.EncounteredError, org.videolan.libvlc.MediaPlayer.Event.EndReached ->
                if (reconnects < RECONNECT_MAX) { reconnects++; main.postDelayed(reconnect, RECONNECT_MS) }
                else onFailure?.invoke("Strumień nie odpowiada (LibVLC)")
        }
    }

    /** Ponowne połączenie po błędzie strumienia – także w tle (bez przywracania obrazu: ekran odtwarzacza jest schowany). */
    private var internalStart = false
    private val reconnect = Runnable { last?.let { (c, u, cfg) -> if (player != null) { internalStart = true; try { start(c, u, cfg) } finally { internalStart = false } } } }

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
        main.removeCallbacks(reconnect)
        player?.let { p -> runCatching { p.setEventListener(null) }; runCatching { p.stop() }; runCatching { p.detachViews() }; runCatching { p.release() } }
        player = null
        layout?.let { v -> runCatching { (v.parent as? ViewGroup)?.removeView(v) } }
        layout = null
        releaseNative()
    } }

    private fun releaseNative() {
        player?.let { p -> runCatching { p.stop() }; runCatching { p.detachViews() }; runCatching { p.release() } }; player = null; playingUrl = null
        libVlc?.let { runCatching { it.release() } }; libVlc = null; libHw = null
    }

    companion object {
        const val TAG = "LibVlcEngine"
        const val VLC_VIEW_TAG = "vlc_video_layout"
        /** Bufor sieciowy / strumieni na żywo LibVLC (ms; dawniej 1200 – przycięcia i skoki obrazu przy wahaniach sieci). */
        const val CACHING_MS = 1000
        /** Wspólny wątek sterujący (stop / nowy adres / play) – jedna kolejka dla wszystkich instancji silnika. */
        private val control: Handler by lazy { Handler(android.os.HandlerThread("VlcControl").apply { start() }.looper) }
        const val RECONNECT_MAX = 3
        const val RECONNECT_MS = 2_000L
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

    fun releaseVlc() { vlc?.release(); vlc = null; if (backgroundOwner?.get() === this) backgroundOwner = null }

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
