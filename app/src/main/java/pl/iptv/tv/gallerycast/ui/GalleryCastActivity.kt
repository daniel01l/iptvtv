package pl.iptv.tv.gallerycast.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.gallerycast.CastItem
import pl.iptv.tv.gallerycast.CastMediaStore
import pl.iptv.tv.gallerycast.CastState
import pl.iptv.tv.gallerycast.GalleryCastServer
import pl.iptv.tv.gallerycast.VideoCmd
import pl.iptv.tv.remote.RemoteServer
import pl.iptv.tv.ui.CardSheet
import pl.iptv.tv.ui.PlayerIcon
import pl.iptv.tv.ui.PlayerSheet
import pl.iptv.tv.ui.QrCode
import pl.iptv.tv.ui.TvResolution
import pl.iptv.tv.ui.Ui
import java.io.File

/**
 * (po 7.46) Galeria z telefonu – etap 2: ekran telewizora.
 * - Pusta sesja: karta z kodem QR (`/cast#pin=…`) i instrukcją; pliki pojawiają się na żywo (WebSocket / [GalleryCastServer.state]).
 * - Zdjęcia: [CastPhotoViewer] (dekoder próbkowany + EXIF, przejścia 60 FPS), filmy: [CastVideoPlayer] (Media3 z pliku).
 * - Pilot: ◄ ► poprzednie / następne, OK – pauza filmu albo pokaz slajdów, ▼ – pasek miniatur (szybki skok), ▲ / MENU – opcje
 *   (pokaz, interwał 3 / 5 / 10 s, przejście, obrót, „Zapisz na stałe w pamięci TV” → `Pictures/DiptvCast` / `Movies/DiptvCast`),
 *   WSTECZ – koniec sesji (pliki z `cacheDir` usunięte).
 * - Ekran nie gaśnie podczas pokazu slajdów i odtwarzania filmu (`FLAG_KEEP_SCREEN_ON`).
 */
class GalleryCastActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(TvResolution.wrap(newBase)) }
    override fun applyOverrideConfiguration(o: android.content.res.Configuration?) { super.applyOverrideConfiguration(TvResolution.adjust(this, o)) }

    companion object {
        fun intent(c: Context) = Intent(c, GalleryCastActivity::class.java)
        const val BADGE_MS = 2600L
        const val STRIP_TAG = "gc_strip"
        const val EMPTY_TAG = "gc_empty"
        const val QR_TAG = "gc_qr"
        const val CORNER_TAG = "gc_corner"
        const val SAVE_DIR = "DiptvCast"
        /** Otwarty ekran (testy). */
        @Volatile var current: GalleryCastActivity? = null; private set
    }

    private val h = Handler(Looper.getMainLooper())
    lateinit var photo: CastPhotoViewer; private set
    private lateinit var playerView: PlayerView
    lateinit var video: CastVideoPlayer; private set
    private lateinit var ui: GalleryCastScreen
    private lateinit var root: FrameLayout
    private lateinit var empty: View
    private lateinit var waiting: GalleryCastScreen.Waiting
    private lateinit var corner: GalleryCastScreen.Corner
    private lateinit var receivingCard: TextView
    private lateinit var qrOverlay: View
    private lateinit var info: TextView
    private lateinit var showTag: TextView
    private lateinit var badge: TextView
    lateinit var strip: View; private set
    private lateinit var stripList: RecyclerView
    private val adapter = ThumbAdapter()
    private var shownKey: String? = null
    private var shownIndex = -1
    private var lastCount = 0
    private var timerKey: String? = null
    private val saved = HashSet<String>()
    private var sheet: PlayerSheet? = null
    /** Bieżący stan (testy). */
    val stateNow: CastState get() = GalleryCastServer.state.value
    val stripOpen: Boolean get() = strip.visibility == View.VISIBLE
    val emptyShown: Boolean get() = empty.visibility == View.VISIBLE
    /** (etap 3) Plakietka QR w rogu (tryb galerii) i karta „Odbieranie…” (testy). */
    val cornerShown: Boolean get() = corner.view.visibility == View.VISIBLE
    val receivingShown: Boolean get() = receivingCard.visibility == View.VISIBLE
    val statsText: String get() = waiting.stats.text.toString()
    val cornerText: String get() = corner.line.text.toString()

    private val advance = Runnable { if (GalleryCastServer.state.value.slideshow) GalleryCastServer.step(1) }

    override fun onCreate(savedInstanceState: Bundle?) {
        TvResolution.applyMetrics(resources); TvResolution.applyMetrics(applicationContext.resources)
        super.onCreate(savedInstanceState)
        current = this
        GalleryCastServer.begin(this)
        ui = GalleryCastScreen(this)
        root = FrameLayout(this).apply { background = ui.backdrop() }
        photo = CastPhotoViewer(this)
        playerView = PlayerView(this).apply {
            useController = false; visibility = View.GONE; setKeepContentOnPlayerReset(false)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT; setShutterBackgroundColor(Color.BLACK)
        }
        video = CastVideoPlayer(this, playerView, { GalleryCastServer.reportVideo(it); updateInfo(); keepScreen() },
            onEnded = { if (GalleryCastServer.state.value.slideshow) GalleryCastServer.step(1) },
            onError = { flash("Nie można odtworzyć filmu ($it)"); if (GalleryCastServer.state.value.slideshow) h.postDelayed(advance, 1500) })
        root.addView(photo, FrameLayout.LayoutParams(-1, -1))
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        info = ui.pill().apply { visibility = View.GONE }
        root.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(24), Ui.dp(20), Ui.dp(24), 0) })
        showTag = ui.pill().apply { visibility = View.GONE }
        root.addView(showTag, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(20), Ui.dp(24), 0) })
        val narrow = resources.configuration.screenWidthDp < 700
        val url = phoneUrl()
        waiting = ui.waiting(url, Prefs.remotePin, narrow)
        empty = waiting.view.apply { tag = EMPTY_TAG }
        root.addView(empty, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { setMargins(Ui.dp(16), Ui.dp(16), Ui.dp(16), Ui.dp(16)) })
        corner = ui.corner(url)
        corner.view.apply { tag = CORNER_TAG; visibility = View.GONE; setOnClickListener { qrOverlay.visibility = View.VISIBLE } }
        root.addView(corner.view, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, Ui.dp(24), Ui.dp(24)) })
        receivingCard = ui.pill().apply { visibility = View.GONE; textSize = 18f; setPadding(Ui.dp(24), Ui.dp(14), Ui.dp(24), Ui.dp(14)) }
        root.addView(receivingCard, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        qrOverlay = ui.waiting(url, Prefs.remotePin, narrow).view.apply { tag = QR_TAG; visibility = View.GONE }
        root.addView(qrOverlay, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        strip = buildStrip()
        root.addView(strip, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(Ui.dp(24), 0, Ui.dp(24), Ui.dp(20)) })
        badge = ui.pill().apply { visibility = View.GONE; textSize = 16f }
        root.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(40) })
        setContentView(root)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { GalleryCastServer.state.collect { render(it) } }
                launch { GalleryCastServer.commands.collect { onVideoCmd(it) } }
                launch { GalleryCastServer.stats.collect { renderStats(it) } }
            }
        }
    }

    /** Adres strony telefonu z kodem PIN (null – brak sieci). */
    fun phoneUrl(): String? { RemoteServer.ensurePin(); return RemoteServer.pageUrl(GalleryCastServer.PAGE + "#pin=" + Prefs.remotePin) }

    private fun buildStrip(): View {
        val box = ui.stripPanel().apply { tag = STRIP_TAG; visibility = View.GONE }
        box.addView(ui.text("Wszystkie ujęcia – OK: pokaż, ▲ / WSTECZ: zamknij", 14f, ui.pal.text2).apply { setPadding(Ui.dp(4), Ui.dp(4), 0, Ui.dp(4)) })
        stripList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@GalleryCastActivity, RecyclerView.HORIZONTAL, false)
            adapter = this@GalleryCastActivity.adapter; itemAnimator = null; clipToPadding = false; clipChildren = false
            setPadding(Ui.dp(6), Ui.dp(10), Ui.dp(6), Ui.dp(10)); setItemViewCacheSize(8)
        }
        box.clipChildren = false
        box.addView(stripList, LinearLayout.LayoutParams(-1, Ui.dp(140)))
        return box
    }

    // ---------------- stan ----------------

    private fun render(s: CastState) {
        if (!s.active) return
        val items = s.items
        if (items.isNotEmpty() && lastCount == 0) qrOverlay.visibility = View.GONE
        if (items.size > lastCount && lastCount > 0) flash("Nowe z telefonu: +${items.size - lastCount}  (razem ${items.size})")
        applyMode(items.isNotEmpty(), GalleryCastServer.stats.value)
        lastCount = items.size
        adapter.submit(items, s.index)
        val cur = s.current
        if (cur == null) {
            if (shownKey != null) { video.stop(); photo.clear(); playerView.visibility = View.GONE; shownKey = null }
        } else {
            val key = cur.id + "@" + s.rotationOf(cur.id)
            if (key != shownKey) {
                val dir = when {
                    shownIndex < 0 -> 1
                    shownIndex == items.size - 1 && s.index == 0 -> 1
                    shownIndex == 0 && s.index == items.size - 1 && items.size > 2 -> -1
                    s.index >= shownIndex -> 1
                    else -> -1
                }
                shownKey = key; shownIndex = s.index
                display(cur, s, dir)
            } else shownIndex = s.index
        }
        updateInfo()
        showTag.visibility = if (s.slideshow) View.VISIBLE else View.GONE
        showTag.text = "▶ Pokaz slajdów • co ${s.interval} s"
        schedule(s)
        keepScreen()
    }

    private var galleryMode: Boolean? = null

    /**
     * Ekran oczekiwania ↔ tryb galerii: pierwszy plik w drodze (albo odebrany) chowa kartę z kodem QR, zostaje plakietka QR w rogu
     * (kolejny telefon może dołączyć do wspólnego pokazu); tło motywu tylko na ekranie oczekiwania, w galerii – czerń.
     */
    private fun applyMode(hasItems: Boolean, st: pl.iptv.tv.gallerycast.CastStats) {
        val gallery = hasItems || st.receiving
        receivingCard.visibility = if (!hasItems && st.receiving) View.VISIBLE else View.GONE
        if (galleryMode == gallery) return
        galleryMode = gallery
        fade(empty, !gallery)
        fade(corner.view, gallery)
        if (gallery) root.setBackgroundColor(Color.BLACK) else root.background = ui.backdrop()
    }

    private fun fade(v: View, show: Boolean) {
        v.animate().cancel()
        if (!ui.animate) { v.visibility = if (show) View.VISIBLE else View.GONE; v.alpha = 1f; return }
        if (show) { if (v.visibility != View.VISIBLE) { v.alpha = 0f; v.visibility = View.VISIBLE }; v.animate().alpha(1f).setDuration(260).start() }
        else if (v.visibility == View.VISIBLE) v.animate().alpha(0f).setDuration(220).withEndAction { v.visibility = View.GONE; v.alpha = 1f }.start()
    }

    private fun renderStats(st: pl.iptv.tv.gallerycast.CastStats) {
        waiting.stats.text = ui.statsText(st)
        val inc = st.incoming.firstOrNull()
        if (inc != null) {
            val pct = if (inc.total > 0) (100 * inc.done / inc.total).toInt().coerceIn(0, 100) else -1
            corner.line.text = "Odbieranie: ${inc.name}" + (if (st.incoming.size > 1) " (+${st.incoming.size - 1})" else "") + (if (pct >= 0) " · $pct %" else "")
            corner.bar.visibility = View.VISIBLE; corner.bar.progress = if (pct >= 0) pct * 10 else 0
            receivingCard.text = "Odbieranie z telefonu: ${inc.name}" + (if (pct >= 0) "  $pct %" else "…")
        } else {
            corner.line.text = "Telefony: ${st.phones} · pliki: ${st.received}"
            corner.bar.visibility = View.GONE
        }
        applyMode(GalleryCastServer.state.value.items.isNotEmpty(), st)
    }

    private fun display(it: CastItem, s: CastState, dir: Int) {
        if (it.video) {
            photo.clear()
            playerView.visibility = View.VISIBLE
            video.play(it.id, it.file)
            return
        }
        if (video.currentId != null) { video.stop(); playerView.visibility = View.GONE }
        val rot = s.rotationOf(it.id)
        val key = it.id + "@" + rot
        val ready = CastPhotoDecoder.cached(it.id, rot)
        if (ready != null) { photo.show(key, ready, s.transition, dir, s.interval * 1000L); preload(s); return }
        lifecycleScope.launch {
            val bmp = CastPhotoDecoder.load(this@GalleryCastActivity, it.id, it.file, rot)
            if (shownKey != key) return@launch
            if (bmp == null) flash("Nie można otworzyć zdjęcia: ${it.name}")
            photo.show(key, bmp, s.transition, dir, s.interval * 1000L)
            preload(GalleryCastServer.state.value)
        }
    }

    /** Sąsiednie zdjęcia dekodowane z wyprzedzeniem (przejście bez czekania). */
    private fun preload(s: CastState) {
        if (s.items.size < 2) return
        for (d in intArrayOf(1, -1)) {
            val n = s.items[Math.floorMod(s.index + d, s.items.size)]
            if (n.video || CastPhotoDecoder.cached(n.id, s.rotationOf(n.id)) != null) continue
            lifecycleScope.launch { CastPhotoDecoder.load(this@GalleryCastActivity, n.id, n.file, s.rotationOf(n.id)) }
        }
    }

    private fun schedule(s: CastState) {
        val cur = s.current
        val k = if (s.slideshow && cur != null && !cur.video) "${cur.id}|${s.index}|${s.interval}|${s.items.size}" else null
        if (k == timerKey) return
        timerKey = k
        h.removeCallbacks(advance)
        if (k != null) h.postDelayed(advance, s.interval * 1000L + CastPhotoViewer.FADE_MS)
    }

    private fun keepScreen() {
        val on = GalleryCastServer.state.value.slideshow || video.playing
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun updateInfo() {
        val s = GalleryCastServer.state.value
        val cur = s.current ?: run { info.visibility = View.GONE; return }
        info.visibility = View.VISIBLE
        val v = GalleryCastServer.video.value
        val tail = if (cur.video && v.id == cur.id) "   ${if (v.playing) "▶" else "❚❚"} ${fmt(v.pos)} / ${fmt(v.dur)}" else ""
        info.text = "${s.index + 1} / ${s.items.size}   ${cur.name}$tail"
    }

    private fun fmt(ms: Long): String { val t = ms / 1000; return "%d:%02d".format(t / 60, t % 60) }

    private val hideBadge = Runnable { badge.animate().alpha(0f).setDuration(250).withEndAction { badge.visibility = View.GONE }.start() }
    fun flash(text: String) {
        badge.text = text; badge.visibility = View.VISIBLE; badge.alpha = 0f
        badge.animate().alpha(1f).setDuration(180).start()
        h.removeCallbacks(hideBadge); h.postDelayed(hideBadge, BADGE_MS)
    }

    private fun onVideoCmd(c: VideoCmd) {
        if (video.currentId == null) return
        when (c) {
            VideoCmd.Play -> video.resume(); VideoCmd.Pause -> video.pause(); VideoCmd.Toggle -> video.toggle()
            is VideoCmd.Seek -> video.seekTo(c.pos); is VideoCmd.SeekBy -> video.seekBy(c.delta)
        }
    }

    // ---------------- pilot ----------------

    fun openStrip() {
        val s = GalleryCastServer.state.value
        if (s.items.isEmpty()) return
        if (galleryMode == true) corner.view.visibility = View.INVISIBLE
        strip.visibility = View.VISIBLE; strip.alpha = 0f; strip.translationY = Ui.dp(60).toFloat()
        strip.animate().alpha(1f).translationY(0f).setDuration(200).start()
        stripList.scrollToPosition(s.index)
        focusThumb(s.index)
    }

    private fun focusThumb(i: Int, tries: Int = 0) {
        val v = stripList.findViewHolderForAdapterPosition(i)?.itemView
        if (v != null) { v.requestFocus(); return }
        if (tries < 10) stripList.post { focusThumb(i, tries + 1) }
    }

    fun closeStrip() {
        if (!stripOpen) return
        strip.animate().alpha(0f).translationY(Ui.dp(60).toFloat()).setDuration(160).withEndAction {
            strip.visibility = View.GONE; if (galleryMode == true) corner.view.visibility = View.VISIBLE }.start()
        window.decorView.requestFocus()
    }

    /** OK / PLAY: film – pauza / wznowienie, zdjęcie – pokaz slajdów. */
    fun okPressed() {
        val s = GalleryCastServer.state.value
        val cur = s.current ?: return
        if (cur.video) video.toggle()
        else { GalleryCastServer.setSlideshow(!s.slideshow); flash(if (!s.slideshow) "Pokaz slajdów: co ${s.interval} s" else "Pokaz slajdów zatrzymany") }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val code = e.keyCode
        if (stripOpen) {
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_UP -> { if (down) closeStrip(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> return true
            }
            return super.dispatchKeyEvent(e)
        }
        if (qrOverlay.visibility == View.VISIBLE && code in intArrayOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            if (!down) qrOverlay.visibility = View.GONE; return true
        }
        val handled = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP -> { if (down) GalleryCastServer.step(-1); true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN -> { if (down) GalleryCastServer.step(1); true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (down && e.repeatCount == 0) okPressed(); true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) { if (GalleryCastServer.state.value.current?.video == true) video.resume() else GalleryCastServer.setSlideshow(true) }; true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) { video.pause(); GalleryCastServer.setSlideshow(false) }; true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) video.seekBy(CastVideoPlayer.SEEK_STEP_MS); true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) video.seekBy(-CastVideoPlayer.SEEK_STEP_MS); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (down && e.repeatCount == 0) openStrip(); true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU -> { if (down && e.repeatCount == 0) openOptions(); true }
            KeyEvent.KEYCODE_BACK -> { if (!down && !e.isCanceled) askExit(); true }
            else -> false
        }
        return handled || super.dispatchKeyEvent(e)
    }

    // ---------------- opcje ----------------

    fun openOptions(focus: String? = null) {
        sheet = PlayerSheet(this, "Galeria z telefonu", PlayerIcon.GRID, side = true) {
            val s = GalleryCastServer.state.value
            val cur = s.current
            header("Pokaz slajdów")
            row("show", if (s.slideshow) "Zatrzymaj pokaz slajdów" else "Uruchom pokaz slajdów", if (s.slideshow) PlayerIcon.PAUSE else PlayerIcon.PLAY,
                close = false) { GalleryCastServer.setSlideshow(!s.slideshow); sheet?.refresh() }
            for (iv in GalleryCastServer.INTERVALS) row("iv$iv", "Zmiana co $iv s", PlayerIcon.SPEED, selected = s.interval == iv, indent = true, close = false) {
                GalleryCastServer.setSlideshow(s.slideshow, iv); sheet?.refresh() }
            header("Przejście między zdjęciami")
            GalleryCastServer.TRANSITIONS.forEachIndexed { i, n -> row("tr$i", n, PlayerIcon.STYLE, selected = s.transition == i, close = false) {
                GalleryCastServer.setTransition(i); sheet?.refresh() } }
            if (cur != null) {
                header("Bieżące ujęcie")
                if (!cur.video) row("rot", "Obróć zdjęcie o 90°", PlayerIcon.ROTATE, value = "${(s.rotationOf(cur.id) + CastMediaStore.exifDegrees(cur.file)) % 360}°",
                    close = false) { GalleryCastServer.rotate(cur.id); sheet?.refresh() }
                row("save", if (cur.id in saved) "Zapisano w pamięci TV" else "Zapisz na stałe w pamięci TV", PlayerIcon.BOOKMARK_ADD,
                    value = if (cur.video) "Movies/$SAVE_DIR" else "Pictures/$SAVE_DIR", selected = cur.id in saved) { save(cur) }
                row("strip", "Wszystkie ujęcia (miniatury)", PlayerIcon.GRID) { openStrip() }
            }
            if (s.items.isNotEmpty()) {
                header("Cała sesja (${s.items.size})")
                row("saveall", "Zapisz całą sesję w pamięci TV", PlayerIcon.BOOKMARK_ADD, value = "Pictures / Movies → $SAVE_DIR") { saveAll() }
                row("saveusb", "Zapisz całą sesję na nośniku USB / w folderze…", PlayerIcon.GRID, value = "Eksplorator plików") { saveToFolder() }
            }
            header("Telefon")
            row("qr", "Kod QR – dodaj zdjęcia z telefonu", PlayerIcon.PHONE, value = "${GalleryCastServer.clientCount} poł.") { qrOverlay.visibility = View.VISIBLE }
            row("end", "Zakończ pokaz i usuń przesłane pliki", PlayerIcon.CLOSE) { finish() }
        }.show(focus)
    }

    private fun askExit() {
        if (GalleryCastServer.state.value.items.isEmpty()) { finish(); return }
        sheet = PlayerSheet(this, "Zakończyć pokaz?", PlayerIcon.CLOSE) {
            message("Przesłane zdjęcia i filmy zostaną usunięte z pamięci telewizora. Zapisane na stałe (Pictures / Movies → $SAVE_DIR) zostają.")
            row("end", "Zakończ i usuń pliki", PlayerIcon.TRASH) { finish() }
            row("stay", "Wróć do pokazu", PlayerIcon.PLAY) {}
        }.show("stay")
    }

    /** Kopia z `cacheDir` do pamięci urządzenia (MediaStore; Android 8–9 – katalog publiczny). */
    fun save(it: CastItem) {
        if (it.id in saved) { flash("Już zapisano"); return }
        flash("Zapisywanie…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { CastSaver.save(this@GalleryCastActivity, it.file, it.name, it.video) } }
            res.onSuccess { where -> saved += it.id; flash("Zapisano: $where") }
                .onFailure { e -> flash("Nie udało się zapisać: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    /** Wszystkie ujęcia sesji do `Pictures/DiptvCast` i `Movies/DiptvCast` (już zapisane pomijane). */
    fun saveAll() {
        val list = GalleryCastServer.state.value.items.filter { it.id !in saved }
        if (list.isEmpty()) { flash("Cała sesja jest już zapisana"); return }
        flash("Zapisywanie ${list.size} plików…")
        lifecycleScope.launch {
            var ok = 0; var fail = 0
            for (it in list) {
                val r = withContext(Dispatchers.IO) { runCatching { CastSaver.save(this@GalleryCastActivity, it.file, it.name, it.video) } }
                if (r.isSuccess) { saved += it.id; ok++ } else fail++
                if ((ok + fail) % 5 == 0) flash("Zapisywanie… ${ok + fail} / ${list.size}")
            }
            flash(if (fail == 0) "Zapisano $ok plików (Pictures / Movies → $SAVE_DIR)" else "Zapisano $ok, nie udało się: $fail")
        }
    }

    /** Cała sesja do folderu wybranego w eksploratorze (pendrive, karta SD, pamięć) – kopia z oryginalnymi nazwami z telefonu. */
    fun saveToFolder() {
        val files = GalleryCastServer.sessionFiles()
        if (files.isEmpty()) { flash("Brak plików w sesji"); return }
        lastSaveIntent = pl.iptv.tv.filemanager.ui.FileManagerActivity.importIntent(this, "${files.size} z galerii", files.map { it.path })
        runCatching { startActivity(lastSaveIntent) }.onFailure { flash("Nie można otworzyć eksploratora plików") }
    }
    /** Ostatnia intencja zapisu (testy). */
    var lastSaveIntent: Intent? = null; private set

    // ---------------- cykl życia ----------------

    override fun onStart() {
        super.onStart()
        pl.iptv.tv.ui.Playback.player?.pause()      // nie grać równocześnie kanału TV
        shownKey = null; timerKey = null
    }

    override fun onStop() {
        super.onStop()
        h.removeCallbacks(advance); timerKey = null
        video.release()
        sheet?.dismiss()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) CastPhotoDecoder.trim()
    }

    override fun onDestroy() {
        super.onDestroy()
        h.removeCallbacksAndMessages(null)
        if (current === this) current = null
        if (isFinishing) { GalleryCastServer.end(); CastPhotoDecoder.trim() }
    }

    // ---------------- miniatury ----------------

    private inner class ThumbAdapter : RecyclerView.Adapter<ThumbAdapter.VH>() {
        var items: List<CastItem> = emptyList()
        var index = 0
        private var sig = ""

        fun submit(list: List<CastItem>, i: Int) {
            val ns = list.joinToString(",") { it.id }
            if (ns != sig) { sig = ns; items = list; index = i; notifyDataSetChanged(); return }
            if (i != index) { val o = index; index = i; notifyItemChanged(o); notifyItemChanged(i) }
        }

        inner class VH(val box: FrameLayout, val img: ImageView, val mark: TextView) : RecyclerView.ViewHolder(box)

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val box = FrameLayout(p.context).apply { isFocusable = true; clipToOutline = true; setPadding(Ui.dp(3), Ui.dp(3), Ui.dp(3), Ui.dp(3)) }
            val img = ImageView(p.context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF1E293B.toInt()) }
            val mark = TextView(p.context).apply { setTextColor(Color.WHITE); textSize = 12f; setPadding(Ui.dp(6), Ui.dp(2), Ui.dp(6), Ui.dp(2))
                background = GradientDrawable().apply { setColor(0xB3000000.toInt()); cornerRadius = Ui.dp(6).toFloat() } }
            box.addView(img, FrameLayout.LayoutParams(-1, -1))
            box.addView(mark, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, Ui.dp(6), Ui.dp(6)) })
            box.layoutParams = RecyclerView.LayoutParams(Ui.dp(180), Ui.dp(116)).apply { marginEnd = Ui.dp(10) }
            val vh = VH(box, img, mark)
            box.setOnClickListener { val pos = vh.bindingAdapterPosition; if (pos >= 0) { GalleryCastServer.go(pos); closeStrip() } }
            box.setOnFocusChangeListener { v, f -> ui.focusZoom(v, f) }
            return vh
        }

        private fun paint(vh: VH) { vh.box.background = ui.thumbFrame(vh.bindingAdapterPosition == index) }

        override fun onBindViewHolder(vh: VH, pos: Int) {
            val it = items[pos]
            vh.img.load(it.thumb) { size(Ui.dp(180), Ui.dp(116)); crossfade(false) }
            vh.img.rotation = 0f
            vh.mark.text = if (it.video) "▶ wideo" else "${pos + 1}"
            paint(vh)
        }

        override fun getItemCount() = items.size
    }
}

/** Zapis ujęcia na stałe: `Pictures/DiptvCast` albo `Movies/DiptvCast`. Zwraca opis miejsca. */
object CastSaver {
    fun save(c: Context, f: File, name: String, video: Boolean): String {
        val dirName = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val rel = "$dirName/${GalleryCastActivity.SAVE_DIR}"
        val mime = mimeOf(name, video)
        if (Build.VERSION.SDK_INT >= 29) {
            val uri = (if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel); put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val cr = c.contentResolver
            val out = cr.insert(uri, v) ?: throw java.io.IOException("Brak miejsca w bibliotece multimediów")
            try {
                cr.openOutputStream(out)?.use { o -> f.inputStream().use { it.copyTo(o, CastMediaStore.BUFFER) } } ?: throw java.io.IOException("Brak dostępu")
                cr.update(out, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) { runCatching { cr.delete(out, null, null) }; throw e }
            return rel
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(dirName), GalleryCastActivity.SAVE_DIR).apply { mkdirs() }
        var target = File(dir, name); var n = 2
        while (target.exists()) { target = File(dir, name.substringBeforeLast('.') + " ($n)." + name.substringAfterLast('.', "jpg")); n++ }
        f.copyTo(target)
        android.media.MediaScannerConnection.scanFile(c, arrayOf(target.path), arrayOf(mime), null)
        return rel
    }

    fun mimeOf(name: String, video: Boolean): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"; "heic" -> "image/heic"; "heif" -> "image/heif"
        "gif" -> "image/gif"; "bmp" -> "image/bmp"; "mov" -> "video/quicktime"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"
        "3gp" -> "video/3gpp"; "m4v", "mp4" -> "video/mp4"; else -> if (video) "video/mp4" else "image/jpeg"
    }
}
