package pl.iptv.tv.gallerycast.ui

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import pl.iptv.tv.gallerycast.CastVideo
import java.io.File

/**
 * (po 7.46) Galeria z telefonu – etap 2: nagrania z telefonu (MP4 / MOV, H.264 / HEVC) w Media3 prosto z pliku w `cacheDir`
 * (bez buforowania sieciowego). Dekodery sprzętowe systemu (4K 60 kl/s), FFmpeg za nimi dla dźwięku (AC3 / E-AC3), zapasowy dekoder
 * przy błędzie. Odtwarzacz tworzony przy pierwszym filmie i zwalniany w [release] (ekran zatrzymany).
 * Stan co [TICK_MS] do [onStatus] (telefony widzą pozycję), koniec – [onEnded] (pokaz slajdów przechodzi dalej).
 */
class CastVideoPlayer(private val c: Context, private val view: PlayerView, private val onStatus: (CastVideo) -> Unit,
                      private val onEnded: () -> Unit, private val onError: (String) -> Unit) {
    companion object { const val TICK_MS = 1000L; const val SEEK_STEP_MS = 10_000L }

    var player: ExoPlayer? = null; private set
    var currentId: String? = null; private set
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { report(); h.postDelayed(this, TICK_MS) } }

    private fun ensure(): ExoPlayer = player ?: run {
        val rf = DefaultRenderersFactory(c).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON).setEnableDecoderFallback(true)
        ExoPlayer.Builder(c, rf).build().also { p ->
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    report()
                    if (state == Player.STATE_ENDED) onEnded()
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) = report()
                override fun onPlayerError(error: PlaybackException) { onError(error.errorCodeName) }
            })
            player = p
            view.player = p
        }
    }

    fun play(id: String, f: File, autoPlay: Boolean = true) {
        val p = ensure()
        currentId = id
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(f)))
        p.prepare(); p.playWhenReady = autoPlay
        h.removeCallbacks(tick); h.post(tick)
    }

    val playing: Boolean get() = player?.isPlaying == true
    fun pause() { player?.pause() }
    fun resume() { player?.let { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0); it.play() } }
    fun toggle() { if (playing) pause() else resume() }
    fun seekTo(ms: Long) { player?.let { it.seekTo(ms.coerceIn(0, it.duration.takeIf { d -> d > 0 } ?: Long.MAX_VALUE)) } }
    fun seekBy(d: Long) { player?.let { seekTo(it.currentPosition + d) } }

    /** Film znika z ekranu (zdjęcie): zatrzymanie bez zwalniania dekoderów. */
    fun stop() {
        h.removeCallbacks(tick)
        player?.let { it.stop(); it.clearMediaItems() }
        currentId = null
        onStatus(CastVideo())
    }

    fun release() {
        h.removeCallbacks(tick)
        view.player = null
        player?.release(); player = null
        currentId = null
    }

    private fun report() {
        val p = player ?: return
        val id = currentId ?: return
        onStatus(CastVideo(id, p.isPlaying, p.currentPosition.coerceAtLeast(0), p.duration.takeIf { it > 0 } ?: 0))
    }
}
