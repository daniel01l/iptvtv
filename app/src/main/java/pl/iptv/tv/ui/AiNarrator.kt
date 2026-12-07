package pl.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.NarratorTts
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StremioSubs
import pl.iptv.tv.data.StremioSubtitle
import pl.iptv.tv.data.SubTranslate
import java.io.File

/**
 * (7.40) Lektor AI (PL) w odtwarzaczach Stremio (Media3 i LibVLC): stałe, tryby i przygotowanie tekstu kwestii.
 * Lektor czyta polskie napisy z wtyczek – natywne albo przetłumaczone z angielskiego istniejącym tłumaczeniem
 * ([SubTranslate] przez [pl.iptv.tv.data.StremioSubSearch.load]) – nie ma własnego tłumaczenia. Tryb [OFF] nie tworzy żadnych
 * obiektów (silnik, pliki, zegar) – aplikacja działa jak dotąd.
 */
object AiNarrator {
    const val TITLE = "Lektor AI (PL)"
    const val OFF = 0; const val AUTO = 1; const val ALWAYS = 2
    val MODE_LABELS = listOf("Wyłączony", "Automatyczny (gdy brak polskiego audio)", "Zawsze włączony")
    val MODE_NOTES = listOf(
        "Bez lektora – napisy i dźwięk jak dotąd",
        "Lektor włącza się sam, gdy film nie ma polskiej ścieżki dźwięku – czyta polskie napisy (albo przetłumaczone z angielskiego)",
        "Lektor czyta polskie napisy przy każdym filmie",
    )
    val MODE_SHORT = listOf("wyłączony", "automatyczny", "zawsze")
    const val SHOW_SUBS = "Pokaż napisy podczas pracy Lektora AI"
    const val VOICE_TITLE = "Głos lektora"
    const val MODE_HEADER = "Tryb pracy"; const val OPTIONS_HEADER = "Ustawienia"
    const val DUCK_TITLE = "Głośność filmu podczas kwestii lektora"
    /** Poziomy do wyboru: 10…100 % co 10 (100 % – bez ściszania); domyślnie [DUCK_DEFAULT]. */
    val DUCK_LEVELS = (10..100 step 10).toList()
    const val DUCK_DEFAULT = 40
    /** Pozycja listy najbliższa zapisanej wartości (także dawne 15 / 22 / 55 %). */
    fun duckIndex(percent: Int): Int = DUCK_LEVELS.indices.minByOrNull { Math.abs(DUCK_LEVELS[it] - percent) } ?: DUCK_LEVELS.indexOf(DUCK_DEFAULT)
    const val NOTE = "Lektor czyta polskie napisy z wtyczek (także „Polski – tłumaczenie AI”) i na czas kwestii ścisza dźwięk filmu. Do usługi głosu wysyłany jest tylko tekst napisów. Napisów wbudowanych w plik lektor nie czyta. Przy dźwięku wysyłanym do amplitunera bez dekodowania (passthrough) ściszanie może nie działać."
    const val NO_SUBS = "Lektor AI: brak polskich napisów z wtyczek (ani angielskich do przetłumaczenia)"
    const val NO_KEY = "Lektor AI: brak klucza wybranego głosu – czyta głos systemowy (Ustawienia Stremio → Lektor AI)"
    const val SERVICE_DOWN = "Lektor AI: usługa głosu nie odpowiada – chwilowo czyta głos systemowy"
    const val NO_VOICE = "Lektor AI: nie udało się wygenerować głosu (brak sieci / brak polskiego głosu w urządzeniu)"

    /** Ile kwestii do przodu ma gotowy plik dźwięku. */
    const val AHEAD = 4
    /** Limit katalogu plików lektora (czyszczony w całości po wyjściu z odtwarzacza). */
    const val CACHE_BYTES = 30L * 1024 * 1024
    const val DIR = "narrator"
    /** Płynne ściszanie / przywracanie dźwięku filmu. */
    const val DUCK_MS = 150L
    const val MAX_SPEED = 1.30f
    const val TICK_MS = 40L
    /** Kwestia spóźniona o więcej (brak pliku na czas, wejście w środek po przewinięciu) jest pomijana. */
    const val LATE_MS = 1200L
    /** Na tyle przed kwestią plik jest otwierany w odtwarzaczu kwestii (start dokładnie w czasie napisu). */
    const val PREPARE_AHEAD_MS = 2500L
    /** Skok pozycji filmu większy niż tyle = przewinięcie. */
    const val SEEK_JUMP_MS = 1500L
    /** Po błędzie usługi przez tyle czasu czyta głos systemowy. */
    const val FALLBACK_MS = 60_000L
    const val MERGE_GAP_MS = 250L; const val MERGE_MAX_CHARS = 160

    val mode: Int get() = runCatching { Prefs.narratorMode }.getOrDefault(OFF)

    private val TAGS = Regex("""<[^>]{0,40}>|\{[^}]{0,40}\}""")
    private val NOISE = Regex("""\[[^\]]{0,60}\]|\([^)]{0,60}\)|[♪♫#*_~]+""")
    private val SPACES = Regex("""\s+""")
    private val ENDS = setOf('.', '!', '?', '…', ':', ';', ',', '"', '”')

    /**
     * Tekst kwestii do przeczytania: bez znaczników (`<i>`, `{\an8}`, HTML), opisów dźwięków („[muzyka]”, „(śmiech)”, ♪) i myślników
     * dialogowych; wiersze połączone w zdania (kwestie dwóch osób rozdzielone kropką). Pusty – nic do czytania.
     */
    fun clean(text: String): String {
        val sb = StringBuilder()
        for (raw in TAGS.replace(text.replace("&nbsp;", " ").replace("&amp;", "&"), " ").lines()) {
            var row = NOISE.replace(raw, " ").trim()
            val dialog = row.startsWith("-") || row.startsWith("–") || row.startsWith("—")
            row = row.trimStart('-', '–', '—', ' ').trim()
            if (row.none { it.isLetterOrDigit() }) continue
            if (sb.isNotEmpty()) { if (dialog && sb.last() !in ENDS) sb.append('.'); sb.append(' ') }
            sb.append(row)
        }
        return SPACES.replace(sb, " ").trim()
    }

    /**
     * Kwestie lektora z wierszy napisów: oczyszczone ([clean]), puste pominięte; kolejne wiersze jednego zdania (pierwszy bez znaku
     * końca, przerwa do [MERGE_GAP_MS], razem do [MERGE_MAX_CHARS] znaków) połączone w jedną kwestię – naturalna intonacja.
     */
    fun cues(lines: List<StremioSubs.Line>): List<AiNarratorEngine.Cue> {
        val out = ArrayList<AiNarratorEngine.Cue>(lines.size)
        for (l in lines) {
            val t = clean(l.text)
            if (t.isEmpty() || l.endMs <= l.startMs) continue
            val prev = out.lastOrNull()
            if (prev != null && l.startMs >= prev.startMs && l.startMs - prev.endMs <= MERGE_GAP_MS && prev.text.last() !in ENDS && prev.text.length + t.length < MERGE_MAX_CHARS)
                out[out.size - 1] = AiNarratorEngine.Cue(prev.startMs, maxOf(prev.endMs, l.endMs), prev.text + " " + t)
            else out += AiNarratorEngine.Cue(l.startMs, l.endMs, t)
        }
        return out
    }

    /** Napisy, które lektor może czytać: polskie albo „Polski – tłumaczenie AI”. */
    fun isPolishSource(s: StremioSubtitle): Boolean = StremioDecoders.isPolishSubtitle(s.lang) || SubTranslate.isTranslated(s)

    const val TEST_TITLE = "Testuj głos lektora"
    const val TEST_TEXT = "Dzień dobry. Tak brzmi lektor w tym odtwarzaczu."
    const val TEST_WORKING = "Lektor AI: przygotowuję próbkę głosu…"
    private var testPlayer: MediaPlayer? = null

    /**
     * „Testuj głos lektora”: krótka próbka tym samym łańcuchem silników co w odtwarzaczu ([NarratorTts.chain] – wybrany głos,
     * zapasowe usługi z kluczem, systemowy TTS do pliku) – od razu słychać, który silnik działa; komunikat podaje użyty głos
     * i to, czy wcześniejszy z łańcucha zawiódł. Plik próbki i odtwarzacz są zwalniane po odtworzeniu.
     */
    fun test(a: Activity, scope: CoroutineScope) {
        I18n.makeToast(a, TEST_WORKING, Toast.LENGTH_SHORT).show()
        scope.launch {
            var used = -1; var file: File? = null; val errors = ArrayList<String>()
            withContext(Dispatchers.IO) {
                val dir = File(a.cacheDir, DIR); dir.mkdirs()
                for (v in NarratorTts.chain()) {
                    val f = File(dir, "test-$v." + NarratorTts.extension(v))
                    val ok = try { NarratorTts.synth(a.applicationContext, TEST_TEXT, v, f); true } catch (e: CancellationException) { throw e } catch (e: Throwable) { errors += NarratorTts.describe(v, e); false }
                    if (ok) { used = v; file = f; break }
                }
                if (used == NarratorTts.SYSTEM) NarratorTts.release()
            }
            val f = file
            if (a.isFinishing) { f?.delete(); return@launch }
            if (f == null) { I18n.makeToast(a, NO_VOICE + errors.joinToString("") { "\n$it" }, Toast.LENGTH_LONG).show(); return@launch }
            I18n.makeToast(a, TITLE + ": " + NarratorTts.LABELS.getOrElse(used) { "" } + errors.joinToString("") { "\nNie zadziałał – $it" }, Toast.LENGTH_LONG).show()
            runCatching { testPlayer?.release() }
            val mp = MediaPlayer(); testPlayer = mp
            try {
                mp.setDataSource(f.absolutePath)
                mp.setOnCompletionListener { p -> runCatching { p.release() }; if (testPlayer === p) testPlayer = null; f.delete() }
                mp.setOnPreparedListener { p -> runCatching { p.start() } }
                mp.prepareAsync()
            } catch (e: Throwable) { runCatching { mp.release() }; testPlayer = null; f.delete(); I18n.makeToast(a, NO_VOICE, Toast.LENGTH_LONG).show() }
        }
    }
}

/**
 * (7.40) Silnik Lektora AI: z listy kwestii ([setCues]) przygotowuje z wyprzedzeniem pliki dźwięku ([AiNarrator.AHEAD] najbliższych,
 * Dispatchers.IO, najwyżej 2 zapytania naraz, katalog `cacheDir/narrator` z limitem [AiNarrator.CACHE_BYTES]) i odtwarza każdą
 * dokładnie w czasie jej napisu lekkim odtwarzaczem systemowym (osobny od filmu), otwieranym [AiNarrator.PREPARE_AHEAD_MS] wcześniej.
 * Nagranie dłuższe niż czas do następnej kwestii jest przyspieszane (do [AiNarrator.MAX_SPEED], bez zmiany wysokości głosu).
 * Na czas kwestii dźwięk filmu jest płynnie ściszany ([Host.setVolume], [AiNarrator.DUCK_MS]) i potem przywracany.
 * Pauza, przewinięcie, zmiana napisów – bieżąca kwestia milknie od razu, głośność wraca, bufor liczony od nowej pozycji.
 * Zegar ([AiNarrator.TICK_MS]) chodzi tylko między [start] a [stop]; wszystkie pola – główny wątek. [release] zwalnia odtwarzacze,
 * silnik mowy i usuwa pliki.
 */
class AiNarratorEngine(ctx: Context, private val scope: CoroutineScope, private val host: Host) {
    interface Host {
        /** Pozycja filmu (ms). */
        fun positionMs(): Long
        fun isPlaying(): Boolean
        /** Prędkość odtwarzania filmu (1 = normalna). */
        fun speed(): Float
        /** Głośność dźwięku filmu 0…1 (ściszanie pod lektora). */
        fun setVolume(volume: Float)
    }

    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    private val app = ctx.applicationContext
    private val dir = File(app.cacheDir, AiNarrator.DIR)
    private val main = Handler(Looper.getMainLooper())
    private val gate = Semaphore(2)
    private var cues: List<Cue> = emptyList()
    /** Przesunięcie napisów (dodatnie – później), jak w warstwie napisów. */
    var delayMs = 0L
    var running = false; private set
    private var released = false
    private var generation = 0
    private val files = HashMap<Int, File>()
    private val jobs = HashMap<Int, Job>()
    private val failed = HashSet<Int>()
    /** Ostatnia kwestia rozpoczęta albo pominięta. */
    private var spoken = -1
    private var lastPos = Long.MIN_VALUE
    private var lastTick = 0L
    private var volume = 1f
    private var duck = AiNarrator.DUCK_DEFAULT / 100f
    /** Przyczyna ostatniej nieudanej syntezy (do komunikatu). */
    @Volatile private var lastError = ""
    private var clip: MediaPlayer? = null
    private var clipRate = 1f
    private var next: MediaPlayer? = null
    private var nextIndex = -1
    private var nextReady = false
    private var nextDurMs = 0
    @Volatile private var fallbackUntil = 0L
    private val notified = HashSet<String>()
    /** Jednorazowe komunikaty (brak klucza, usługa nie odpowiada) – ekran pokazuje je użytkownikowi. */
    var onProblem: ((String) -> Unit)? = null
    /** Liczba rozpoczętych kwestii (testy). */
    var started = 0; private set
    /** Lektor właśnie mówi. */
    val speaking: Boolean get() = clip != null

    /** Nowe napisy: bufor i bieżąca kwestia od zera. */
    fun setCues(list: List<Cue>) {
        generation++
        jobs.values.forEach { it.cancel() }; jobs.clear(); files.clear(); failed.clear()
        stopClip(); dropNext()
        cues = list; spoken = -1; lastPos = Long.MIN_VALUE
    }

    fun start() {
        if (running || released) return
        running = true; lastPos = Long.MIN_VALUE; lastTick = 0L
        applySettings()
        main.removeCallbacks(tick); main.post(tick)
    }

    /** Poziom ściszenia filmu z ustawień (zmiana w trakcie działa od następnej kwestii). */
    fun applySettings() { duck = (Prefs.narratorDuck / 100f).coerceIn(0f, 1f) }

    /** Lektor milknie, zegar staje, zapytania przerwane, dźwięk filmu z powrotem na 100 %. */
    fun stop() {
        if (!running && clip == null && next == null && jobs.isEmpty()) return
        running = false
        main.removeCallbacks(tick)
        stopClip(); dropNext()
        jobs.values.forEach { it.cancel() }; jobs.clear()
        if (volume != 1f) { volume = 1f; runCatching { host.setVolume(1f) } }
    }

    /** Wyjście z odtwarzacza: wszystko zwolnione, pliki lektora usunięte (w tle). */
    fun release() {
        stop()
        released = true; generation++; files.clear(); cues = emptyList(); onProblem = null
        NarratorTts.release()
        val d = dir
        Thread({ runCatching { d.listFiles()?.forEach { it.delete() } } }, "NarratorCleanup").start()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val dt = if (lastTick == 0L) AiNarrator.TICK_MS else (now - lastTick).coerceIn(1L, 500L)
            lastTick = now
            runCatching { step(dt) }
            main.postDelayed(this, AiNarrator.TICK_MS)
        }
    }

    private fun step(dt: Long) {
        val pos = host.positionMs() - delayMs
        val playing = host.isPlaying()
        val sp = host.speed().let { if (it.isNaN() || it <= 0f) 1f else it.coerceIn(0.25f, 4f) }
        if (lastPos != Long.MIN_VALUE && Math.abs((pos - lastPos) - (if (playing) (dt * sp).toLong() else 0L)) > AiNarrator.SEEK_JUMP_MS) jump(pos)
        lastPos = pos
        if (!playing) {
            // pauza / buforowanie filmu: kwestia milknie od razu, dźwięk filmu wraca
            if (clip != null) stopClip()
            ramp(dt, 1f)
            return
        }
        val i = indexAt(pos)
        prefetch(i)
        val c = cues.getOrNull(i)
        if (c != null && i > spoken) {
            val until = c.startMs - pos
            if (until <= AiNarrator.PREPARE_AHEAD_MS) prepareNext(i)
            if (until <= 0) {
                val busy = clip != null
                when {
                    -until > AiNarrator.LATE_MS -> spoken = i
                    failed.contains(i) -> spoken = i
                    busy && remainingMs() <= 500 -> {}                      // poprzednia kwestia kończy zdanie
                    nextIndex == i && nextReady -> { if (busy) stopClip(); startClip(i, pos, sp) }
                }
            }
        }
        ramp(dt, if (clip != null) duck else 1f)
    }

    /** Indeks kwestii trwającej w [pos] albo najbliższej następnej (rozmiar listy – koniec napisów). */
    private fun indexAt(pos: Long): Int {
        var lo = 0; var hi = cues.size - 1; var idx = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (cues[mid].startMs <= pos) { idx = mid; lo = mid + 1 } else hi = mid - 1 }
        return if (idx >= 0 && cues[idx].endMs > pos) idx else idx + 1
    }

    /** Przewinięcie: cisza, głośność wraca (płynnie w kolejnych krokach), bufor od nowej pozycji. */
    private fun jump(pos: Long) {
        stopClip(); dropNext()
        val i = indexAt(pos)
        spoken = i - 1
        val keep = i until i + AiNarrator.AHEAD + 2
        jobs.keys.filter { it !in keep }.forEach { k -> jobs.remove(k)?.cancel() }
        files.keys.filter { it < i - 1 || it > i + 40 }.forEach { files.remove(it) }
        failed.clear()
    }

    private fun ramp(dt: Long, target: Float) {
        if (volume == target) return
        val step = (dt.toFloat() / AiNarrator.DUCK_MS) * (1f - duck).coerceAtLeast(0.05f)
        volume = if (target < volume) maxOf(target, volume - step) else minOf(target, volume + step)
        runCatching { host.setVolume(volume) }
    }

    // ---------------- bufor plików (z wyprzedzeniem) ----------------

    private fun prefetch(from: Int) {
        for (k in from until minOf(from + AiNarrator.AHEAD, cues.size)) {
            if (k < 0 || files.containsKey(k) || jobs.containsKey(k) || failed.contains(k)) continue
            val gen = generation; val text = cues[k].text
            jobs[k] = scope.launch(Dispatchers.IO) {
                val f = try { gate.withPermit { produce(text) } } catch (e: CancellationException) { throw e } catch (e: Throwable) { null }
                withContext(Dispatchers.Main) { if (gen == generation) { jobs.remove(k); if (f != null) files[k] = f else failed += k } }
            }
        }
    }

    /** Plik dźwięku kwestii: wybrany głos, a gdy brak klucza / usługa nie odpowiada – głos systemowy (offline). */
    private suspend fun produce(text: String): File? {
        // łańcuch zapasowy ([NarratorTts.chain]): każda usługa po błędzie (brak sieci, odrzucony klucz, limit) jest pomijana przez
        // [AiNarrator.FALLBACK_MS], kwestię czyta następna, a na końcu zawsze systemowy TTS – lektor nie staje i się nie wyłącza
        val sel = Prefs.narratorVoice.coerceIn(NarratorTts.LABELS.indices)
        if (Prefs.narratorEngine != NarratorTts.ENGINE_SYSTEM && sel != NarratorTts.SYSTEM && !NarratorTts.configured(sel)) problem(AiNarrator.NO_KEY)
        val now = SystemClock.uptimeMillis()
        for (voice in NarratorTts.chain()) {
            if (voice != NarratorTts.SYSTEM && now < (down[voice] ?: 0L)) continue
            synthTo(text, voice)?.let { return it }
            if (voice != NarratorTts.SYSTEM) { down[voice] = SystemClock.uptimeMillis() + AiNarrator.FALLBACK_MS; problem(AiNarrator.SERVICE_DOWN + lastError.let { e -> if (e.isBlank()) "" else " – $e" }) }
        }
        problem(AiNarrator.NO_VOICE)
        return null
    }
    /** Usługa głosu → czas (uptime), do którego jest pomijana po błędzie. */
    private val down = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private suspend fun synthTo(text: String, voice: Int): File? {
        val name = java.security.MessageDigest.getInstance("SHA-1").digest((NarratorTts.voiceTag(voice) + "|" + text).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val file = File(dir, name + "." + NarratorTts.extension(voice))
        if (file.exists() && file.length() > 100) { file.setLastModified(System.currentTimeMillis()); return file }
        return try {
            dir.mkdirs()
            NarratorTts.synth(app, text, voice, file)
            trim()
            file
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { lastError = NarratorTts.describe(voice, e); null }
    }

    /** Katalog plików w limicie [AiNarrator.CACHE_BYTES] – najstarsze (już przeczytane) kwestie usuwane. */
    private fun trim() = synchronized(gate) {
        val list = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }?.sortedBy { it.lastModified() } ?: return@synchronized
        var total = list.sumOf { it.length() }
        for (f in list) { if (total <= AiNarrator.CACHE_BYTES) break; total -= f.length(); f.delete() }
    }

    private fun problem(msg: String) {
        main.post { if (!released && notified.add(msg)) onProblem?.invoke(msg) }
    }

    // ---------------- odtwarzanie kwestii ----------------

    /** Plik najbliższej kwestii otwarty zawczasu (asynchronicznie) – start w czasie napisu bez opóźnienia. */
    private fun prepareNext(i: Int) {
        if (nextIndex == i) return
        val f = files[i] ?: return
        dropNext()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(f.absolutePath)
            mp.setOnPreparedListener { p -> if (next === p) { nextReady = true; nextDurMs = runCatching { p.duration }.getOrDefault(0) } }
            mp.setOnErrorListener { p, _, _ -> if (next === p) { dropNext(); failed += i } else if (clip === p) stopClip(); true }
            next = mp; nextIndex = i; nextReady = false; nextDurMs = 0
            mp.prepareAsync()
        } catch (e: Throwable) {
            runCatching { mp.release() }
            next = null; nextIndex = -1; nextReady = false; failed += i; files.remove(i)
        }
    }

    private fun dropNext() {
        val p = next ?: return
        next = null; nextIndex = -1; nextReady = false
        runCatching { p.setOnPreparedListener(null); p.setOnErrorListener(null); p.release() }
    }

    /** Czas (ms rzeczywiste) do końca bieżącej kwestii. */
    private fun remainingMs(): Long {
        val p = clip ?: return 0
        return runCatching { ((p.duration - p.currentPosition) / clipRate).toLong() }.getOrDefault(0L)
    }

    private fun startClip(i: Int, pos: Long, filmSpeed: Float) {
        val mp = next ?: return
        next = null; nextIndex = -1; nextReady = false
        // okno do początku następnej kwestii (czas rzeczywisty); bez następnej – bez ograniczenia
        val nextStart = cues.getOrNull(i + 1)?.startMs
        var rate = 1f
        if (nextStart != null && nextDurMs > 0) {
            val window = (nextStart - pos - 60) / filmSpeed
            if (window < nextDurMs) rate = if (window <= 0f) AiNarrator.MAX_SPEED else (nextDurMs / window).coerceIn(1f, AiNarrator.MAX_SPEED)
        }
        clip = mp; clipRate = rate; spoken = i; started++
        mp.setOnCompletionListener { p -> if (clip === p) stopClip() }
        try {
            if (rate > 1.01f) mp.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1f)
            mp.start()
        } catch (e: Throwable) { stopClip() }
    }

    private fun stopClip() {
        val p = clip ?: return
        clip = null; clipRate = 1f
        runCatching { p.setOnCompletionListener(null); p.setOnErrorListener(null) }
        runCatching { if (p.isPlaying) p.stop() }
        runCatching { p.release() }
    }
}

/**
 * (7.40) Podpięcie Lektora AI pod odtwarzacz Stremio (wspólne dla Media3 i LibVLC): decyduje, czy lektor ma pracować
 * ([AiNarrator.mode]; automatyczny – tylko gdy film nie ma polskiej ścieżki dźwięku), podaje silnikowi wiersze **tych samych**
 * napisów z wtyczek, które rysuje odtwarzacz (polskie albo przetłumaczone – [AiNarrator.isPolishSource]); gdy odtwarzacz ma inne
 * napisy / wbudowane / żadne, sam wybiera polskie z wtyczek, a bez nich – pozycję „Polski – tłumaczenie AI” (istniejące tłumaczenie).
 * Podczas pracy lektora napisy na ekranie są ukryte (chyba że [Prefs.narratorShowSubs]); po wyłączeniu wracają. [sync] jest
 * tanie i bezpieczne do wywoływania z zegara odtwarzacza; silnik powstaje dopiero, gdy lektor ma coś czytać.
 */
class AiNarratorLink(private val a: Activity, private val scope: CoroutineScope, private val b: Bridge) {
    interface Bridge : AiNarratorEngine.Host {
        /** Film ma polską ścieżkę dźwięku (null – ścieżki jeszcze nieznane). */
        fun polishAudio(): Boolean?
        /** Użytkownik sam wybrał napisy w tym filmie (automat ich nie zmienia). */
        fun subsManual(): Boolean
        fun currentSub(): StremioSubtitle?
        fun lines(): List<StremioSubs.Line>
        fun addonSubs(): List<StremioSubtitle>
        /** Wyszukiwanie napisów we wtyczkach zakończone. */
        fun addonSubsLoaded(): Boolean
        /** Wczytanie napisów z wtyczki (po cichu) – po wczytaniu staną się [currentSub] / [lines]. */
        fun selectSub(s: StremioSubtitle)
        fun subDelayMs(): Long
        /** Rysowanie napisów na ekranie włączone / ukryte. */
        fun showSubs(show: Boolean)
        /** Lektor nie może pracować (np. trwa przesyłanie na inny ekran). */
        fun blocked(): Boolean = false
    }

    private var engine: AiNarratorEngine? = null
    private var boundKey: String? = null
    private var asked = false
    private var warned = false
    private var forced = false
    private var subsShown = true
    /** Lektor pracuje (czyta napisy bieżącego filmu). */
    var active = false; private set

    /** Nowe źródło / odcinek: decyzje od nowa (silnik zostaje do ponownego użycia, milczy). */
    fun reset() {
        asked = false; warned = false; forced = false; boundKey = null
        engine?.stop(); active = false
        setSubs(true)
    }

    private fun setSubs(show: Boolean) { if (show != subsShown) { subsShown = show; b.showSubs(show) } }

    private fun toast(s: String) { if (!a.isFinishing) I18n.makeToast(a, s, Toast.LENGTH_LONG).show() }

    /** Stan lektora zgodny z ustawieniami, ścieżkami filmu i wczytanymi napisami (wywoływane cyklicznie i po każdej zmianie). */
    fun sync() {
        val mode = AiNarrator.mode
        if (mode == AiNarrator.OFF && engine == null) { if (!subsShown) setSubs(true); return }
        val want = !b.blocked() && when (mode) { AiNarrator.OFF -> false; AiNarrator.ALWAYS -> true; else -> b.polishAudio() == false }
        val sub = b.currentSub(); val ls = b.lines()
        val ok = sub != null && ls.isNotEmpty() && AiNarrator.isPolishSource(sub)
        if (want && !ok && !asked && b.addonSubsLoaded() && (forced || !b.subsManual())) {
            val list = b.addonSubs()
            val pick = list.firstOrNull { StremioDecoders.isPolishSubtitle(it.lang) } ?: list.firstOrNull { SubTranslate.isTranslated(it) }
            asked = true
            if (pick != null) { b.selectSub(pick); return }
            if (!warned) { warned = true; toast(AiNarrator.NO_SUBS) }
        }
        if (want && ok) {
            val e = engine ?: AiNarratorEngine(a, scope, b).also { it.onProblem = { m -> toast(m) }; engine = it }
            val key = sub!!.url + "|" + ls.size
            if (key != boundKey) { boundKey = key; e.setCues(AiNarrator.cues(ls)) }
            e.delayMs = b.subDelayMs()
            e.applySettings()
            e.start()
            active = true
        } else {
            engine?.stop(); active = false
            if (!ok) boundKey = null
        }
        setSubs(!(active && !Prefs.narratorShowSubs))
    }

    /** Odtwarzacz filmu zatrzymany / zwalniany: lektor milknie (głośność przywrócona, zanim odtwarzacz zniknie). */
    fun stop() { engine?.stop(); active = false }

    /** Zamknięcie ekranu: silnik, odtwarzacze kwestii i pliki zwolnione. */
    fun release() { engine?.release(); engine = null; active = false; boundKey = null }

    /** Podpis pozycji menu odtwarzacza: tryb i stan. */
    fun label(): String = AiNarrator.TITLE + ": " + AiNarrator.MODE_SHORT.getOrElse(AiNarrator.mode) { "" } + if (active) "  ·  czyta" else ""

    private fun setMode(m: Int) {
        Prefs.narratorMode = m
        asked = false; warned = false; forced = m != AiNarrator.OFF
        sync()
        toast(AiNarrator.TITLE + ": " + AiNarrator.MODE_LABELS[m] + when {
            m == AiNarrator.OFF -> ""
            active -> ""
            m == AiNarrator.AUTO && b.polishAudio() == true -> " – ten film ma polski dźwięk"
            else -> " – przygotowuję napisy…"
        })
    }

    /** Menu podręczne odtwarzacza (pilot i dotyk, okno w stylu motywu): tryb, napisy na ekranie, głos. */
    fun menu() {
        PlayerSheet(a, AiNarrator.TITLE, PlayerIcon.MIC) {
            header(AiNarrator.MODE_HEADER)
            AiNarrator.MODE_LABELS.forEachIndexed { i, l -> row("mode$i", l, selected = i == AiNarrator.mode, close = false) { setMode(i) } }
            header(AiNarrator.OPTIONS_HEADER)
            row("subs", AiNarrator.SHOW_SUBS, PlayerIcon.CC, value = if (Prefs.narratorShowSubs) "Tak" else "Nie", close = false) { Prefs.narratorShowSubs = !Prefs.narratorShowSubs; sync() }
            val voice = Prefs.narratorVoice.coerceIn(NarratorTts.LABELS.indices)
            row("voice", AiNarrator.VOICE_TITLE, PlayerIcon.AUDIO, detail = NarratorTts.LABELS[voice]) { voiceMenu() }
        }.show()
    }

    /** Wybór głosu – to samo okno w stylu motywu (opis usługi pod nazwą). */
    fun voiceMenu() {
        PlayerSheet(a, AiNarrator.VOICE_TITLE, PlayerIcon.AUDIO) {
            val voice = Prefs.narratorVoice.coerceIn(NarratorTts.LABELS.indices)
            NarratorTts.LABELS.forEachIndexed { i, l -> row("voice$i", l, selected = i == voice, close = false, detail = NarratorTts.NOTES.getOrElse(i) { "" }) { Prefs.narratorVoice = i; voiceChanged() } }
        }.show()
    }

    /** Inny głos / klucz: bufor od nowa (pliki poprzedniego głosu nie są używane). */
    fun voiceChanged() { boundKey = null; sync() }
}
