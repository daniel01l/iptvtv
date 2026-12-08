package pl.iptv.tv.filemanager.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import pl.iptv.tv.data.StremioStream
import pl.iptv.tv.filemanager.FsPath
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ui.Playback
import pl.iptv.tv.ui.StremioPlayerActivity
import pl.iptv.tv.ui.StremioVlcPlayerActivity
import pl.iptv.tv.ui.TvResolution
import pl.iptv.tv.ui.Ui
import java.io.File

/**
 * (po 7.46) Eksplorator plików – etap 3: odtwarzacz plików lokalnych (wideo i muzyka) na Media3.
 * - Lista sąsiednich plików tego samego rodzaju z katalogu ([EXTRA_ITEMS], start od [EXTRA_INDEX]) – następny / poprzedni odcinek:
 *   CH+ / CH−, ⏭ / ⏮ pilota, przyciski paska Media3; nazwa i „n / N” w górnej plakietce.
 * - Dźwięk: dekodery systemu + FFmpeg (AC3 / DTS / E-AC3 w MKV), tryb muzyczny ([EXTRA_AUDIO]) – pasek zawsze widoczny.
 * - Błąd Media3 (kodek / kontener) przy pliku z dysku → ten sam plik w LibVLC ([StremioVlcPlayerActivity], adres `file://`).
 */
class LocalPlayerActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(TvResolution.wrap(newBase)) }
    override fun applyOverrideConfiguration(o: android.content.res.Configuration?) { super.applyOverrideConfiguration(TvResolution.adjust(this, o)) }

    companion object {
        const val EXTRA_ITEMS = "items"
        const val EXTRA_INDEX = "index"
        const val EXTRA_AUDIO = "audio"
        private const val TITLE_TAG = "local_title"

        fun intent(c: Context, items: List<String>, index: Int, audio: Boolean): Intent =
            Intent(c, LocalPlayerActivity::class.java).putStringArrayListExtra(EXTRA_ITEMS, ArrayList(items))
                .putExtra(EXTRA_INDEX, index.coerceIn(0, (items.size - 1).coerceAtLeast(0))).putExtra(EXTRA_AUDIO, audio)

        /** Uri elementu listy (ścieżka pliku albo dokument `content://`). */
        fun uriOf(item: String): Uri = if (FsPath.isDoc(item)) Uri.parse(item) else Uri.fromFile(File(item))

        /** Intencja LibVLC dla pliku z dysku (null – dokument SAF, LibVLC go nie otworzy). */
        fun vlcIntent(c: Context, item: String): Intent? {
            if (FsPath.isDoc(item)) return null
            val name = File(item).name
            val from = Intent().putExtra(StremioPlayerActivity.EXTRA_TYPE, "movie")
                .putExtra(StremioPlayerActivity.EXTRA_META, StremioPlayerActivity.WEB_PREFIX + "file")
                .putExtra(StremioPlayerActivity.EXTRA_NAME, name)
            val s = StremioStream("Pliki", "", name, name, url = Uri.fromFile(File(item)).toString(), filename = name)
            return StremioVlcPlayerActivity.intent(c, from, s, StremioPlayerActivity.WEB_PREFIX + "file:" + item.hashCode(), name, 0)
        }
    }

    var player: ExoPlayer? = null; private set
    private lateinit var view: PlayerView
    private lateinit var title: TextView
    var items: List<String> = emptyList(); private set
    private var audio = false
    private var vlcTried = false
    private var resumeIndex = -1
    private var resumePos = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        TvResolution.applyMetrics(resources); TvResolution.applyMetrics(applicationContext.resources)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        items = intent.getStringArrayListExtra(EXTRA_ITEMS).orEmpty()
        audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
        if (items.isEmpty()) { finish(); return }
        resumeIndex = savedInstanceState?.getInt("i", -1) ?: -1
        resumePos = savedInstanceState?.getLong("p", 0L) ?: 0L
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        view = PlayerView(this).apply {
            id = android.R.id.content + 1
            setShowNextButton(true); setShowPreviousButton(true)
            if (audio) { controllerShowTimeoutMs = 0; controllerHideOnTouch = false; defaultArtwork = musicArtwork() }
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> title.visibility = if (v == View.VISIBLE || audio) View.VISIBLE else View.GONE })
        }
        title = TextView(this).apply {
            tag = TITLE_TAG; setTextColor(Color.WHITE); textSize = 18f; maxLines = 2
            setPadding(Ui.dp(18), Ui.dp(10), Ui.dp(18), Ui.dp(10))
            background = GradientDrawable().apply { setColor(0xB3000000.toInt()); cornerRadius = Ui.dp(14).toFloat() }
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(title, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(24), Ui.dp(20), Ui.dp(24), 0) })
        setContentView(root)
    }

    private fun musicArtwork() = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF1E3A8A.toInt(), 0xFF6D28D9.toInt()))

    override fun onStart() {
        super.onStart()
        if (items.isEmpty()) return
        Playback.player?.pause()          // nie grać równocześnie kanału TV
        val rf = DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON).setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(this, rf).build()
        player = p
        view.player = p
        p.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = updateTitle()
            override fun onPlayerError(error: PlaybackException) = onError(error)
        })
        val start = if (resumeIndex >= 0) resumeIndex else intent.getIntExtra(EXTRA_INDEX, 0)
        p.setMediaItems(items.map { MediaItem.Builder().setUri(uriOf(it)).setMediaId(it)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(nameOf(it)).build()).build() }, start.coerceIn(0, items.size - 1), resumePos)
        p.prepare(); p.playWhenReady = true
        updateTitle()
        view.showController()
    }

    override fun onStop() {
        super.onStop()
        player?.let { resumeIndex = it.currentMediaItemIndex; resumePos = it.currentPosition; it.release() }
        player = null
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        player?.let { out.putInt("i", it.currentMediaItemIndex); out.putLong("p", it.currentPosition) } ?: run { out.putInt("i", resumeIndex); out.putLong("p", resumePos) }
    }

    private fun nameOf(item: String) = FsPath.name(item)

    private fun updateTitle() {
        val p = player ?: return
        val i = p.currentMediaItemIndex
        title.text = (if (items.size > 1) "${i + 1} / ${items.size}   " else "") + nameOf(items.getOrElse(i) { "" })
    }

    /** Bieżąca pozycja listy (testy). */
    val index: Int get() = player?.currentMediaItemIndex ?: -1

    private fun onError(e: PlaybackException) {
        val item = items.getOrNull(player?.currentMediaItemIndex ?: 0) ?: return
        val vlc = if (!vlcTried) vlcIntent(this, item) else null
        if (vlc != null && runCatching { startActivity(vlc) }.isSuccess) {
            vlcTried = true
            I18n.makeToast(this, "Media3 nie odtworzył pliku – otwieram w LibVLC", Toast.LENGTH_SHORT).show()
            finish()
        } else {
            I18n.makeToast(this, "Nie można odtworzyć pliku: ${e.errorCodeName}", Toast.LENGTH_LONG).show()
            if (player?.hasNextMediaItem() == true) { player?.seekToNextMediaItem(); player?.prepare() }
        }
    }

    fun next(): Boolean = player?.takeIf { it.hasNextMediaItem() }?.let { it.seekToNextMediaItem(); true } ?: false
    fun previous(): Boolean = player?.takeIf { it.hasPreviousMediaItem() }?.let { it.seekToPreviousMediaItem(); true } ?: false

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        when (e.keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down && e.repeatCount == 0) { next(); view.showController() }; return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down && e.repeatCount == 0) { previous(); view.showController() }; return true }
        }
        return view.dispatchKeyEvent(e) || super.dispatchKeyEvent(e)
    }
}
