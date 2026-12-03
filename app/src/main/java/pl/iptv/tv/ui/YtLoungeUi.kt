package pl.iptv.tv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.QueueItem
import pl.iptv.tv.data.StubeQueue
import pl.iptv.tv.data.YtLounge
import pl.iptv.tv.data.YtVideo

/**
 * (Po 7.42) Odtwarzacz STube jako ekran aplikacji YouTube na telefonie: polecenia z [YtLounge] trafiają do [YtEngine]
 * (ten sam odtwarzacz, kolejka i ekran co przy zwykłym odtwarzaniu), a stan odtwarzania wraca do telefonu.
 */
object YtLoungeHost : YtLounge.Host {
    const val TICK_MS = 500L
    const val IDLE_TICK_MS = 2_000L
    const val QUEUE_TITLES = 25
    const val TITLE_WAIT_MS = 2_500L
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var app: Context
    @Volatile private var cached: YtLounge.Snapshot? = null
    /** Pozycja startowa zlecona z telefonu: film → ms (ustawiana po wczytaniu). */
    @Volatile private var pendingSeek: Pair<String, Long>? = null
    /** Filmy uruchomione z telefonu (testy, diagnostyka). */
    @Volatile var plays = 0; private set
    @Volatile var lastPlayed: List<String> = emptyList(); private set

    private val engineListener = object : YtEngine.Listener {
        override fun onLoaded(p: pl.iptv.tv.data.YtPlayable) {
            val s = pendingSeek ?: return
            if (YtEngine.video?.id == s.first) { pendingSeek = null; runCatching { YtEngine.player?.seekTo(s.second) } }
            refresh()
        }
        override fun onStopped() { refresh() }
    }

    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!YtLounge.enabled) return
            refresh(); YtLounge.tick()
            main.postDelayed(this, if (YtLounge.status.value.phase == YtLounge.Phase.LINKED) TICK_MS else IDLE_TICK_MS)
        }
    }

    fun init(c: Context) {
        app = c.applicationContext
        YtLounge.host = this
        YtEngine.listeners.add(engineListener)
        if (Prefs.ytLoungeOn && pl.iptv.tv.BuildConfig.FULL_EDITION && android.os.Build.FINGERPRINT != "robolectric") enable()
    }

    /** Włącza kanał poleceń i zegar stanu (zapis w [Prefs.ytLoungeOn]). */
    fun enable() { YtLounge.setEnabled(true); main.removeCallbacks(ticker); main.postDelayed(ticker, TICK_MS) }
    fun disable() { YtLounge.setEnabled(false); main.removeCallbacks(ticker); cached = null }

    private fun refresh() {
        val p = YtEngine.player; val v = YtEngine.video
        cached = if (v == null) null else {
            val st = when {
                p == null -> YtLounge.ST_LOADING
                p.playbackState == androidx.media3.common.Player.STATE_READY -> if (p.playWhenReady) YtLounge.ST_PLAYING else YtLounge.ST_PAUSED
                p.playbackState == androidx.media3.common.Player.STATE_ENDED -> YtLounge.ST_PAUSED
                else -> YtLounge.ST_LOADING
            }
            val dur = p?.duration?.takeIf { it > 0 } ?: 0L
            YtLounge.Snapshot(v.id, (p?.currentPosition ?: 0L).coerceAtLeast(0) / 1000.0, dur / 1000.0, st, hasNext = true, hasPrevious = YtEngine.canGoBack)
        }
    }

    private fun onMain(block: () -> Unit) { main.post { runCatching(block).onFailure { android.util.Log.w(YtLounge.TAG, "polecenie: ${it.message}") }; refresh() } }

    override fun snapshot(): YtLounge.Snapshot? = cached

    override fun play(ids: List<String>, index: Int, startSec: Double) {
        plays++; lastPlayed = ids
        scope.launch {
            val vids = ids.map { stub(it) }
            var first = vids[index.coerceIn(0, vids.size - 1)]
            // (Po 7.43) tytuł i kanał przed startem (krótki limit): tekst piosenki szukany jest po tytule – z samym identyfikatorem
            // („YouTube (id)”) trafiał się tekst innego utworu albo innej wersji
            if (!(YtEngine.video?.id == first.id && YtEngine.active))
                kotlinx.coroutines.withTimeoutOrNull(TITLE_WAIT_MS) { withContext(Dispatchers.IO) { describe(first.id) } }?.let { first = first.copy(title = it.first, channel = it.second) }
            setQueue(ids.drop(index + 1))
            val startMs = (startSec * 1000).toLong()
            pendingSeek = if (startMs > 3_000) first.id to startMs else null
            if (YtEngine.video?.id == first.id && YtEngine.active) {          // ten sam film już gra – tylko pozycja
                pendingSeek = null
                runCatching { YtEngine.player?.let { it.seekTo(startMs); it.play() } }
            } else open(first)
            refresh()
        }
    }

    /** Ekran odtwarzacza, gdy aplikacja jest na ekranie (albo ma zgodę na okna nad innymi); inaczej sam dźwięk w tle. */
    private fun open(v: YtVideo) {
        val visible = pl.iptv.tv.IptvApp.topActivity != null || runCatching { android.provider.Settings.canDrawOverlays(app) }.getOrDefault(false)
        if (visible) {
            val from = pl.iptv.tv.IptvApp.topActivity
            val i = YtPlayerActivity.intent(from ?: app, v, fromStart = true)
            if (from != null) from.startActivity(i) else app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else { YtEngine.setBackground(true); YtEngine.load(app, v, fromStart = true) }
    }

    override fun enqueue(id: String, next: Boolean) {
        scope.launch {
            val d = withContext(Dispatchers.IO) { describe(id) }
            val v = stub(id).let { s -> if (d != null) s.copy(title = d.first, channel = d.second) else s }
            runCatching { StubeQueue.add(QueueItem.of(v), next = next) }
        }
    }

    override fun updateQueue(ids: List<String>) {
        scope.launch {
            val cur = YtEngine.video?.id
            val rest = if (cur != null && cur in ids) ids.drop(ids.indexOf(cur) + 1) else ids
            setQueue(rest)
        }
    }

    private fun stub(id: String) = YtVideo(id, "YouTube ($id)", "", thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg")
    private val titles = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    @Volatile private var queueGen = 0

    /** Tytuł i kanał filmu (publiczny opis osadzania YouTube) – kolejka z telefonu przychodzi jako same identyfikatory. */
    private fun describe(id: String): Pair<String, String>? = titles[id] ?: runCatching {
        val url = "https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode("https://www.youtube.com/watch?v=$id", "UTF-8")
        pl.iptv.tv.data.Repository.http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) null else org.json.JSONObject(r.body?.string().orEmpty()).let { o -> (o.optString("title") to o.optString("author_name")).takeIf { it.first.isNotBlank() } }
        }
    }.getOrNull()?.also { titles[id] = it }

    /** Kolejka „Następne” z telefonu: od razu (z miniaturami), a tytuły dopisywane w tle – o ile kolejka nie zmieniła się w międzyczasie. */
    private suspend fun setQueue(ids: List<String>) {
        val gen = ++queueGen
        fun items(known: Map<String, Pair<String, String>>) = ids.map { id -> known[id]?.let { QueueItem.of(stub(id).copy(title = it.first, channel = it.second)) } ?: QueueItem.of(stub(id)) }
        runCatching { StubeQueue.replaceAll(items(titles)) }
        val missing = ids.filter { !titles.containsKey(it) }.take(QUEUE_TITLES)
        if (missing.isEmpty()) return
        scope.launch {
            withContext(Dispatchers.IO) { missing.forEach { describe(it) } }
            if (gen != queueGen) return@launch
            // tylko gdy kolejka jest nadal tą z telefonu (użytkownik nie zmienił jej pilotem, nic nie zostało odtworzone)
            val now = runCatching { StubeQueue.items().map { it.ref } }.getOrDefault(emptyList())
            if (now == ids.take(pl.iptv.tv.data.StubeQueue.MAX)) runCatching { StubeQueue.replaceAll(items(titles)) }
        }
    }

    override fun resume() = onMain { YtEngine.player?.play() }
    override fun pause() = onMain { YtEngine.player?.pause() }
    override fun stop() = onMain { pendingSeek = null; YtEngine.stop() }
    override fun seek(sec: Double) = onMain { YtEngine.player?.seekTo((sec * 1000).toLong().coerceAtLeast(0)) }
    override fun next() = onMain { YtEngine.next() }
    override fun previous() = onMain { YtEngine.previous(app) }

    private fun audio() = app.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
    override fun setVolume(percent: Int) {
        runCatching { val a = audio(); val max = a.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            a.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(percent * max / 100f), 0) }
    }
    override fun volume(): Int = runCatching { val a = audio(); val max = a.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        a.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100 / max }.getOrDefault(100)

    override fun remoteConnected(name: String) {
        main.post { runCatching { I18n.makeToast(app, "STube: połączono z telefonem – $name", android.widget.Toast.LENGTH_LONG).show() } }
    }
}

/** Okno „Połącz z aplikacją YouTube”: duży kod do wpisania w telefonie i stan połączenia na żywo. */
object YtLoungeUi {
    const val STEP_1 = "1.  W aplikacji YouTube na telefonie dotknij ikony przesyłania (albo: Ustawienia → Oglądaj na telewizorze)."
    const val STEP_2 = "2.  Wybierz „Połącz za pomocą kodu z telewizora” i wpisz ten kod:"
    const val CODE_LOADING = "··· ··· ··· ···"
    const val CODE_FAILED = "Nie udało się pobrać kodu – sprawdź połączenie z internetem"
    const val WAITING = "Oczekiwanie na telefon…"
    const val CONNECTING = "Łączenie z YouTube…"
    const val LINKED = "✔ Połączono: "
    const val INFO = "Po połączeniu filmy, kolejka, pauza, przewijanie i głośność są sterowane z aplikacji YouTube. Telefon zapamięta ten ekran – następnym razem pojawi się na liście urządzeń bez kodu."
    const val NEW_CODE = "Nowy kod"
    const val TURN_OFF = "Wyłącz łączenie"
    const val TAG_CODE = "lounge_code"
    const val TAG_STATE = "lounge_state"

    @Volatile var current: AlertDialog? = null; private set

    fun statusText(s: YtLounge.Status): String = when (s.phase) {
        YtLounge.Phase.LINKED -> LINKED + s.remotes.joinToString(", ")
        YtLounge.Phase.READY -> WAITING
        YtLounge.Phase.OFF -> "✖ Wyłączone"
        else -> CONNECTING
    }

    /** Opis stanu do wiersza ustawień. */
    fun state(): String = if (!Prefs.ytLoungeOn) "✖ Wyłączone" else YtLounge.status.value.let { if (it.phase == YtLounge.Phase.LINKED) statusText(it) else "✔ Włączone" }

    fun show(a: AppCompatActivity, onChanged: () -> Unit = {}): AlertDialog {
        YtLoungeHost.enable()
        val d0 = a.resources.displayMetrics.density
        fun px(v: Int) = (v * d0).toInt()
        val step1 = TextView(a).apply { text = STEP_1; tag = "text2"; textSize = 15f }
        val step2 = TextView(a).apply { text = STEP_2; tag = "text2"; textSize = 15f; setPadding(0, px(6), 0, 0) }
        val narrow = a.resources.configuration.screenWidthDp < 600
        val code = TextView(a).apply {
            tag = TAG_CODE; text = CODE_LOADING; textSize = if (narrow) 30f else 46f; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER; setPadding(0, px(10), 0, px(6)); maxLines = 1
        }
        val state = TextView(a).apply { tag = TAG_STATE; textSize = 16f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD); setPadding(0, 0, 0, px(8)); text = CONNECTING }
        val info = TextView(a).apply { tag = "text2"; textSize = 13f; gravity = Gravity.CENTER; text = INFO }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(24), px(8), px(24), px(4))
            listOf(step1, step2, code, state, info).forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }
        var job: Job? = null
        fun loadCode(force: Boolean) {
            code.text = CODE_LOADING
            a.lifecycleScope.launch {
                val c = withContext(Dispatchers.IO) { runCatching { YtLounge.pairingCode(force) }.getOrNull() }
                if (c != null) { code.textSize = if (narrow) 30f else 46f; code.text = YtLounge.formatCode(c) }
                else { code.textSize = 16f; code.text = CODE_FAILED }
            }
        }
        val d = Ui.dialog(a).setTitle("📱 " + YtLounge.TITLE).setView(android.widget.ScrollView(a).apply { addView(box) })
            .setPositiveButton("Gotowe", null)
            .setNeutralButton(NEW_CODE, null)
            .setNegativeButton(TURN_OFF) { _, _ -> YtLoungeHost.disable(); onChanged() }
            .create()
        d.setOnDismissListener { job?.cancel(); current = null; onChanged() }
        d.show()
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { loadCode(true) }
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        loadCode(false)
        // stan na żywo; kod wygasa po kilku minutach – odświeżany, dopóki okno jest otwarte i telefon jeszcze się nie połączył
        job = a.lifecycleScope.launch {
            launch { YtLounge.status.collect { state.text = statusText(it) } }
            while (true) {
                kotlinx.coroutines.delay(YtLounge.CODE_TTL_MS)
                if (YtLounge.status.value.phase != YtLounge.Phase.LINKED) loadCode(true)
            }
        }
        current = d
        return d
    }

    /** Wybór sposobu sterowania z telefonu (ikona telefonu w STube). */
    fun choose(a: AppCompatActivity, onChanged: () -> Unit = {}) {
        if (!pl.iptv.tv.BuildConfig.FULL_EDITION) { StubeRemoteUi.show(a, onChanged); return }
        Dialogs.menu(a, "📱 Połącz z telefonem", listOfNotNull(
            // telefon / tablet: to urządzenie jako pilot telewizora (kod pokazany przez telewizor)
            ("Steruj telewizorem – wpisz kod z telewizora" to { YtRemoteUi.open(a, null); Unit }).takeIf { !Tutorial.isTv(a) },
            "Aplikacja YouTube – kod z telewizora" to { show(a, onChanged); Unit },
            "Strona pilota w przeglądarce (ta sama sieć Wi-Fi)" to { StubeRemoteUi.show(a, onChanged); Unit }))
    }
}

/**
 * (Po 7.43) Telefon → telewizor kodem z telewizora ([pl.iptv.tv.data.YtLoungeRemote]): wpisanie kodu, wysłanie bieżącego filmu
 * i podstawowe sterowanie (pauza, wznowienie, następny, zatrzymanie). Zastępuje Cast dla filmów, których odbiornik Cast nie odtworzy.
 */
object YtRemoteUi {
    const val PLAY_HERE = "Odtwórz na telewizorze"
    const val NEW_CODE = "Połącz z innym telewizorem (nowy kod)"
    const val FORGET = "Zapomnij telewizor"

    /** Film do wysłania: identyfikator, pozycja (ms), dalsza kolejka; [onSent] – po przyjęciu przez telewizor (np. pauza lokalna). */
    class Now(val videoId: String, val positionMs: Long, val queue: List<String>, val onSent: () -> Unit = {})

    private fun run(a: AppCompatActivity, ok: String?, block: () -> Unit, then: () -> Unit = {}) {
        a.lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) { runCatching(block).exceptionOrNull() }
            if (a.isFinishing) return@launch
            if (err != null) I18n.makeToast(a, err.message ?: "Błąd połączenia z telewizorem", android.widget.Toast.LENGTH_LONG).show()
            else { if (ok != null) I18n.makeToast(a, ok, android.widget.Toast.LENGTH_SHORT).show(); then() }
        }
    }

    /** Okno kodu; po sparowaniu – od razu wysłanie [now] (gdy jest) albo menu sterowania. */
    fun askCode(a: AppCompatActivity, now: Now?) {
        Dialogs.input(a, pl.iptv.tv.data.YtLoungeRemote.TITLE, "", hint = pl.iptv.tv.data.YtLoungeRemote.CODE_HINT) { code ->
            var name = ""
            run(a, null, { name = pl.iptv.tv.data.YtLoungeRemote.pair(code).name }) {
                I18n.makeToast(a, "Połączono: $name", android.widget.Toast.LENGTH_SHORT).show()
                if (now != null) play(a, now) else open(a, null)
            }
        }
    }

    private fun play(a: AppCompatActivity, now: Now) =
        run(a, "Wysłano na telewizor", { pl.iptv.tv.data.YtLoungeRemote.play(now.videoId, now.positionMs, now.queue) }) { now.onSent() }

    /** Menu: bez sparowanego telewizora – okno kodu; inaczej wysłanie filmu i sterowanie. */
    fun open(a: AppCompatActivity, now: Now?) {
        val R = pl.iptv.tv.data.YtLoungeRemote
        val tv = R.tv() ?: run { askCode(a, now); return }
        CardSheet.actions(a, "Telewizor: ${tv.name}", listOfNotNull(
            now?.let { n -> CardSheet.Action(PLAY_HERE, PlayerIcon.CAST, "Bieżący film od tego samego miejsca, potem kolejka", "tv:play") { play(a, n) } },
            CardSheet.Action("Pauza", PlayerIcon.PAUSE, key = "tv:pause") { run(a, null, { R.pause() }) },
            CardSheet.Action("Wznów", PlayerIcon.PLAY, key = "tv:resume") { run(a, null, { R.resume() }) },
            CardSheet.Action("Następny", PlayerIcon.NEXT, key = "tv:next") { run(a, null, { R.next() }) },
            CardSheet.Action("Zatrzymaj na telewizorze", PlayerIcon.STOP, key = "tv:stop") { run(a, null, { R.stop() }) },
            CardSheet.Action(NEW_CODE, PlayerIcon.TVSET, key = "tv:code") { askCode(a, now) },
            CardSheet.Action(FORGET, PlayerIcon.TRASH, key = "tv:forget") { R.forget() },
        ))
    }
}
