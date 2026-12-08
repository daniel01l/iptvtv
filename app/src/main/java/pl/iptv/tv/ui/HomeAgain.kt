package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartActions
import java.lang.ref.WeakReference

/**
 * (Po 7.45) Ustawienia → Pilot: HOME naciśnięty, gdy na ekranie jest już sekcja Start pulpitu, otwiera ekran wybrany jako
 * akcja startowa (Ustawienia → „Po włączeniu aplikacji”). Pierwsze HOME (z innego ekranu / sekcji) – jak dotąd pulpit.
 *
 * Ekran otwierany jest wprost z widocznego pulpitu (jedno `startActivity`, bez przechodzenia przez listę kanałów i bez
 * osłony startu) – dlatego bez mignięć także na słabych urządzeniach. Wspólne dla obu dróg HOME: tryb launchera
 * ([pl.iptv.tv.HomeActivity]) i „Zastąp bieżący launcher” ([LauncherOverride]); ich ochrony przed powtórzeniami zostają.
 */
object HomeAgain {
    const val TITLE = "HOME na ekranie Start otwiera ekran startowy"
    const val NOTE = "Pierwsze naciśnięcie HOME otwiera Start. Kolejne – gdy Start jest już na ekranie – otwiera ekran wybrany w " +
        "System → „Po włączeniu aplikacji” (np. ostatni kanał, STube, Stremio). Działa, gdy aplikacja jest ekranem głównym " +
        "urządzenia (tryb launchera albo „Zastąp bieżący launcher”)."

    @Volatile private var ref: WeakReference<ModernHomeActivity>? = null
    /** Uruchomienia akcji i ostatnia wykonana (testy). */
    var runs = 0
    var lastAction = -1
    var lastIntent: Intent? = null
    /** Testy: przechwycenie otwieranego ekranu. */
    var launcher: ((Activity, Intent) -> Unit)? = null

    fun shown(a: ModernHomeActivity) { ref = WeakReference(a) }
    fun hidden(a: ModernHomeActivity) { if (ref?.get() === a) ref = null }
    fun resetForTest() { ref = null; runs = 0; lastAction = -1; lastIntent = null; launcher = null ; lastPressAt = -DOUBLE_MS * 10; doubles = 0 }

    /** Pulpit widoczny w tej chwili (między onStart a onStop). */
    val dashboard: ModernHomeActivity? get() = ref?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    /** Reguła: opcja włączona, na ekranie sekcja Start, akcja startowa to nie sam pulpit. */
    fun due(on: Boolean, onStart: Boolean, action: Int): Boolean = on && onStart && action != StartActions.DASHBOARD

    /** Ekran akcji startowej; null – nie ma czego otworzyć (brak kanału, wydanie bez STube / Stremio). */
    fun intentFor(a: Activity, action: Int, full: Boolean = pl.iptv.tv.BuildConfig.FULL_EDITION): Intent? {
        fun channel(key: String) = Repository.byKey(key)?.takeIf { !it.hidden }
        fun play(key: String?): Intent? = key?.let {
            Intent(a, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_CHANNEL, it).putExtra(PlayerActivity.EXTRA_GROUP, Repository.ALL)
        }
        fun list(start: Boolean) = Intent(a, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra(MainActivity.EXTRA_FROM_DASHBOARD, true).putExtra(MainActivity.EXTRA_SKIP_START, true)
            .putExtra(MainActivity.EXTRA_FROM_BOOT, start)
        // muzyka STube gra w tle – kanał by ją przerwał (jak akcja startowa)
        val music = runCatching { YtEngine.active && YtEngine.player?.playWhenReady == true }.getOrDefault(false)
        return when (action) {
            StartActions.LAST_CHANNEL -> if (music) null else play(channel(Prefs.lastChannel)?.key)
            StartActions.CHANNEL -> if (music) null else play((channel(Prefs.startChannel) ?: channel(Prefs.lastChannel))?.key)
            StartActions.GUIDE -> Intent(a, GuideActivity::class.java).putExtra(GuideActivity.EXTRA_CHANNEL, Prefs.lastChannel)
            StartActions.SETTINGS -> SettingsActivity.intentFrom(a)
            StartActions.EDITOR -> if (Repository.allChannels.isNotEmpty()) Intent(a, EditorActivity::class.java) else null
            StartActions.STUBE -> if (full) Intent(a, STubeActivity::class.java) else null
            StartActions.STREMIO -> if (full) Intent(a, StremioActivity::class.java) else null
            StartActions.APPS -> Intent(a, AppLibraryActivity::class.java)
            StartActions.DASHBOARD -> null
            // ulubione / ostatnie / wyszukiwarka: lista kanałów sama wykonuje akcję (gdy już istnieje pod pulpitem)
            StartActions.FAVORITES, StartActions.RECENT, StartActions.SEARCH -> list(MainActivity.alive)
            else -> list(false)
        }
    }

    /** HOME: true – otwarto ekran akcji startowej (pulpit nie jest otwierany ponownie). */
    fun handle(): Boolean {
        val a = dashboard ?: return false
        val action = Prefs.startAction
        if (!due(Prefs.homeAgainStart, a.sectionNow == 0, action)) return false
        val i = intentFor(a, action) ?: return false
        if (i.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false)) MainActivity.rearmStart()
        if (action == StartActions.LAST_CHANNEL || action == StartActions.CHANNEL)
            i.getStringExtra(PlayerActivity.EXTRA_CHANNEL)?.let { Prefs.lastChannel = it }
        val ok = runCatching { launcher?.invoke(a, i) ?: a.startActivity(i) }.isSuccess
        if (ok) { runs++; lastAction = action; lastIntent = i }
        return ok
    }

    // ---------------- (po 7.46) dwa szybkie HOME = ostatni kanał Live TV ----------------

    const val DOUBLE_MS = 1_500L
    const val DOUBLE_TITLE = "Dwa szybkie naciśnięcia HOME – ostatni kanał"
    const val DOUBLE_NOTE = "Drugie naciśnięcie HOME w ciągu 1,5 s włącza ostatnio oglądany kanał Live TV (tryb launchera albo „Zastąp bieżący launcher”)."
    @Volatile private var lastPressAt = -DOUBLE_MS * 10
    /** Wykonane przejścia na ostatni kanał (testy). */
    var doubles = 0

    /**
     * Naciśnięcie HOME: true – to drugie naciśnięcie w [DOUBLE_MS] (opcja włączona). Zapamiętuje naciśnięcie; drugie zeruje
     * licznik, więc trzecie zaczyna nową parę (bez kolejnych przełączeń).
     */
    fun isDouble(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        val dbl = peekDouble(now)
        lastPressAt = if (dbl) -DOUBLE_MS * 10 else now
        return dbl
    }

    /** Czy naciśnięcie w [now] byłoby drugim (bez zapamiętania). */
    fun peekDouble(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        runCatching { Prefs.homeDoubleLive }.getOrDefault(true) && now - lastPressAt in 0..DOUBLE_MS

    /** Zapamiętanie naciśnięcia obsłużonego jak zwykłe HOME (powtórzenia systemu się nie liczą). */
    fun notePress(now: Long = android.os.SystemClock.elapsedRealtime()) { lastPressAt = now }
    fun clearPress() { lastPressAt = -DOUBLE_MS * 10 }

    /** Ekran ostatniego kanału (null – brak kanału na liście, np. lista jeszcze niewczytana). */
    fun lastChannelIntent(c: android.content.Context): Intent? {
        val ch = Repository.byKey(Prefs.lastChannel)?.takeIf { !it.hidden } ?: return null
        return Intent(c, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_CHANNEL, ch.key)
            .putExtra(PlayerActivity.EXTRA_GROUP, Repository.ALL)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }

    /** Drugie HOME: otwiera ostatni kanał; false – nie ma kanału (zwykłe HOME). */
    fun openLastChannel(c: android.content.Context, start: (Intent) -> Unit = { c.startActivity(it) }): Boolean {
        val i = lastChannelIntent(c) ?: return false
        val ok = runCatching { (launcher?.let { l -> (c as? Activity)?.let { l(it, i) } } ?: start(i)) }.isSuccess
        if (ok) { doubles++; lastIntent = i }
        return ok
    }
}
