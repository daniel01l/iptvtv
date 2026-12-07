package pl.iptv.tv.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository

/**
 * (Po 7.45) Program TV zawsze aktualny – niezależnie od ekranu, na którym aplikacja wystartowała (pulpit Start, Live TV, odtwarzacz):
 *  - EPG z pamięci urządzenia wczytywane od razu po liście kanałów (dawniej dopiero po odświeżeniu listy z sieci – minuty
 *    przy dużej liście – a ekrany pokazywały „Brak informacji o programie”);
 *  - ustawienie zegara po rozruchu (boxy bez podtrzymania czasu startują z godziną ostatniego wyłączenia, poprawia ją dopiero
 *    sieć) i zmiana strefy: ekrany liczą „teraz” od nowa ([Repository.epgVersion]), okno danych sprawdzane ponownie;
 *  - dane nie obejmują bieżącej chwili albo są przeterminowane → pobranie z sieci, z ponawianiem ([RETRY_DELAYS]) – sieć po
 *    włączeniu urządzenia często nie jest jeszcze gotowa, a dawniej była jedna próba na uruchomienie aplikacji;
 *  - aplikacja działająca dniami (tryb launchera): sprawdzenie przy powrocie na ekran, najwyżej co [CHECK_MIN_MS].
 * Ekrany odświeża [Repository.epgVersion] (pulpit, lista kanałów, pasek informacji odtwarzacza).
 */
object EpgAuto {
    const val CHECK_MIN_MS = 5 * 60_000L
    /** Skok zegara uznawany za zmianę czasu (nie drobną korektę NTP). */
    const val CLOCK_JUMP_MS = 90_000L
    /** Kolejne próby pobrania po nieudanej (ms); ostatnia powtarzana. */
    val RETRY_DELAYS = listOf(20_000L, 60_000L, 180_000L, 600_000L, 1_800_000L)
    /** Ocena, czy dane obejmują bieżącą chwilę: próbka kanałów z programem, minimalny udział z trwającą audycją. */
    const val COVER_SAMPLE = 60
    const val COVER_MIN = 0.2
    private const val TAG = "EpgAuto"

    /** Robolectric – wyłączone (praca w tle między testami); testy włączają. */
    var enabledForTest: Boolean? = null
    val enabled: Boolean get() = enabledForTest ?: (android.os.Build.FINGERPRINT != "robolectric")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null
    @Volatile private var retryJob: Job? = null
    @Volatile private var lastCheckAt = -CHECK_MIN_MS * 10
    @Volatile private var offset = Long.MIN_VALUE
    @Volatile private var attempt = 0
    private var registered = false
    /** Liczniki (testy / dziennik). */
    @Volatile var clockJumps = 0
    @Volatile var checks = 0
    @Volatile var downloads = 0
    @Volatile var failures = 0

    fun resetForTest() {
        job?.cancel(); retryJob?.cancel(); job = null; retryJob = null; lastCheckAt = -CHECK_MIN_MS * 10; offset = Long.MIN_VALUE
        attempt = 0; clockJumps = 0; checks = 0; downloads = 0; failures = 0; enabledForTest = null
    }

    // ---------------- reguły (czyste) ----------------

    /** Dane obejmują „teraz”: z kanałów mających program wystarczająco wiele ma trwającą audycję. */
    fun covers(withData: Int, current: Int): Boolean = withData > 0 && current >= withData * COVER_MIN

    /** Czy pobrać EPG z sieci. */
    fun needsNetwork(url: String, blocked: Boolean, empty: Boolean, stale: Boolean, covers: Boolean): Boolean =
        url.isNotBlank() && !blocked && (empty || stale || !covers)

    /** Zegar ścienny przesunął się względem czasu od rozruchu o co najmniej [CLOCK_JUMP_MS]. */
    fun jumped(oldOffset: Long, newOffset: Long): Boolean = oldOffset != Long.MIN_VALUE && kotlin.math.abs(newOffset - oldOffset) >= CLOCK_JUMP_MS

    fun retryDelay(n: Int): Long = RETRY_DELAYS[n.coerceIn(0, RETRY_DELAYS.size - 1)]

    private fun stale(now: Long) = now - Prefs.lastEpgUpdate > Prefs.epgRefreshDays * 86_400_000L

    // ---------------- podpięcie ----------------

    fun init(c: Context) {
        offset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        if (registered || !enabled) return
        registered = true
        val f = IntentFilter().apply { addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_DATE_CHANGED) }
        runCatching {
            c.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, i: Intent) { onClockChanged(zone = i.action == Intent.ACTION_TIMEZONE_CHANGED) }
            }, f)
        }
    }

    /** Zmiana czasu / strefy (także wykryta przy sprawdzeniu): ekrany liczą „teraz” od nowa, dane sprawdzane od razu. */
    fun onClockChanged(zone: Boolean = false, newOffset: Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()): Boolean {
        val jump = jumped(offset, newOffset)
        offset = newOffset
        if (!jump && !zone) return false
        if (jump) clockJumps++
        runCatching { android.util.Log.i(TAG, "zmiana zegara – program TV liczony od nowa") }
        Repository.touchEpg()
        check(force = true)
        return true
    }

    /** MainActivity: jednorazowa próba pobrania nie powiodła się – ponawianie w tle. */
    fun failed() { if (enabled) scheduleRetry() }

    /**
     * Sprawdzenie (z ekranów przy powrocie na wierzch; [force] – bez ograniczenia częstości): EPG z pamięci, gdy pusto albo
     * okno danych nie obejmuje już bieżącej chwili; potem – gdy trzeba – pobranie z sieci.
     */
    fun check(force: Boolean = false) {
        if (!enabled) return
        val t = SystemClock.elapsedRealtime()
        if (!force && t - lastCheckAt < CHECK_MIN_MS) return
        if (job?.isActive == true) return
        lastCheckAt = t
        job = scope.launch { runCatching { run() }.onFailure { runCatching { android.util.Log.w(TAG, "sprawdzenie: $it") } } }
    }

    private suspend fun run() {
        checks++
        // zegar zmieniony bez komunikatu systemu
        val off = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        if (jumped(offset, off)) { clockJumps++; Repository.touchEpg() }
        offset = off
        if (Repository.allChannels.isEmpty() || Repository.epgAutoBlocked) return
        val now = System.currentTimeMillis()
        if (Repository.epg.programmes.isEmpty()) Repository.loadEpgFromCache()
        else if (!Repository.epgWindowOk(now)) Repository.loadEpgFromCache(force = true)
        val empty = Repository.epg.programmes.isEmpty()
        val cov = empty || Repository.epgCoversNow(now)
        if (!needsNetwork(Prefs.effectiveEpgUrl, Repository.epgAutoBlocked, empty, stale(now), cov)) { attempt = 0; return }
        // słabsze urządzenie: nie w trakcie oglądania, gdy dane są i obejmują „teraz” (jak dotąd – bez zacinania obrazu)
        if (!empty && cov && Prefs.lowPerf && Playback.isPlayingNow) return
        download()
    }

    private suspend fun download() {
        downloads++
        val r = runCatching { Repository.loadEpg() }
        if (r.isSuccess) { attempt = 0; retryJob?.cancel(); retryJob = null; runCatching { android.util.Log.i(TAG, "program TV pobrany: ${r.getOrNull()} audycji") } }
        else { failures++; runCatching { android.util.Log.w(TAG, "pobieranie nieudane (${r.exceptionOrNull()?.message}) – ponowienie") }; scheduleRetry() }
    }

    private fun scheduleRetry() {
        if (retryJob?.isActive == true) return
        val d = retryDelay(attempt); attempt++
        retryJob = scope.launch { delay(d); retryJob = null; check(force = true) }
    }
}
