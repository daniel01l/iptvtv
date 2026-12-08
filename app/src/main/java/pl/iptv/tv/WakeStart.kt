package pl.iptv.tv

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StartActions
import pl.iptv.tv.ui.MainActivity

/**
 * (Po 7.45) Akcja startowa po WYBUDZENIU urządzenia. Boxy i telewizory przy „wyłączeniu” pilotem zwykle tylko zasypiają –
 * system nie startuje od nowa (licznik rozruchów bez zmian, proces aplikacji często żyje), więc po „włączeniu” wracał ostatni
 * ekran (STube, Stremio, pulpit) zamiast wybranego w „Po włączeniu aplikacji”. Wygaszenie ekranu jest zapisywane (także na
 * wypadek zabicia procesu w uśpieniu); pierwszy ekran aplikacji pokazany po przerwie ≥ [MIN_OFF_MS] (albo pierwsze HOME)
 * uruchamia akcję startową jak po rozruchu. Tylko w trybie launchera albo na TV z „Uruchamiaj po włączeniu”.
 */
object WakeStart {
    /** Krótsze wygaszenie (pomyłka, mignięcie HDMI) – bez akcji. */
    const val MIN_OFF_MS = 15_000L
    /** Po tylu ms od włączenia ekranu powrót do aplikacji (z innej) nie jest już „startem”. */
    const val WINDOW_MS = 90_000L

    var enabledForTest: Boolean? = null
    var tvForTest: Boolean? = null
    var interactiveForTest: Boolean? = null
    /** Uruchomienia akcji startowej po wybudzeniu (testy). */
    var launches = 0
    var lastIntent: Intent? = null
    @Volatile private var screenOnAt = 0L
    @Volatile private var registered = false

    val enabled: Boolean get() = enabledForTest ?: (android.os.Build.FINGERPRINT != "robolectric")
    var processStartForTest: Long? = null
    private fun processStart(): Long = processStartForTest ?: runCatching { android.os.Process.getStartElapsedRealtime() }.getOrDefault(0L)

    fun resetForTest() { processStartForTest = null; enabledForTest = null; tvForTest = null; interactiveForTest = null; launches = 0; lastIntent = null; screenOnAt = 0 }

    private fun interactive(c: Context): Boolean = interactiveForTest
        ?: runCatching { (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive }.getOrDefault(true)

    fun init(app: Context) {
        if (registered || !enabled) return
        registered = true
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }
        androidx.core.content.ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == Intent.ACTION_SCREEN_OFF) onScreenOff(c) else onScreenOn(c)
            }
        }, f, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun onScreenOff(c: Context, now: Long = SystemClock.elapsedRealtime()) {
        screenOnAt = 0
        runCatching { Prefs.wakeOff = HomeActivity.bootId(c) + "|" + now }
    }

    fun onScreenOn(c: Context, now: Long = SystemClock.elapsedRealtime()) {
        screenOnAt = now
        // ekran aplikacji wrócił przed komunikatem systemu – sprawdzenie od razu
        if (IptvApp.isForeground) IptvApp.topActivity?.let { onResumed(it, now) }
    }

    /** Czy akcja startowa po wybudzeniu jest w ogóle chciana (ustawienia, tryb urządzenia, nic nie gra w tle). */
    fun wanted(c: Context): Boolean {
        if (Prefs.startAction == StartActions.LIST || !Prefs.setupDone) return false
        val launcher = runCatching { pl.iptv.tv.ui.X25Theme.refreshLauncher(c); pl.iptv.tv.ui.X25Theme.launcherHome }.getOrDefault(false)
        val tv = tvForTest ?: runCatching { pl.iptv.tv.ui.TvResolution.isTv(c) }.getOrDefault(false)
        if (!launcher && !(tv && Prefs.bootStart)) return false
        // muzyka STube grająca przy wygaszonym ekranie, trwające przesyłanie – użytkownik nie „włącza” urządzenia od nowa
        if (runCatching { pl.iptv.tv.ui.YtEngine.active && pl.iptv.tv.ui.YtEngine.player?.playWhenReady == true }.getOrDefault(false)) return false
        if (runCatching { pl.iptv.tv.ui.CastHub.casting }.getOrDefault(false)) return false
        return true
    }

    /**
     * Czy właśnie nastąpiło „włączenie” po uśpieniu (zapis wygaszenia z tego rozruchu, przerwa ≥ [MIN_OFF_MS], ekran włączony,
     * najwyżej [WINDOW_MS] po włączeniu). Zużywa zapis – jedno wybudzenie = jedna akcja.
     */
    fun take(c: Context, now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!enabled) return false
        val raw = runCatching { Prefs.wakeOff }.getOrDefault("")
        if (raw.isEmpty() || !interactive(c)) return false
        Prefs.wakeOff = ""
        val at = raw.substringAfter('|', "").toLongOrNull() ?: return false
        if (raw.substringBefore('|') != HomeActivity.bootId(c)) return false
        if (now - at < MIN_OFF_MS) return false
        val on = screenOnAt
        if (on > 0 && now - on > WINDOW_MS) return false
        // (po 7.46) brak zapisu włączenia ekranu (proces uruchomiony od nowa): tylko tuż po starcie procesu – dawniej zapis wygaszenia
        // z dawnej przerwy uruchamiał akcję startową przy dowolnym późniejszym ekranie (przeskok do Live TV w trakcie pracy)
        if (on == 0L && now - processStart() > WINDOW_MS) return false
        return wanted(c)
    }

    private val SKIP = setOf("LockActivity", "SetupActivity", "UpdateActivity", "HomeActivity", "ReminderActivity")

    /** Ekran aplikacji pokazany – po wybudzeniu przejście do akcji startowej (lista kanałów wykonuje ją jak po rozruchu). */
    fun onResumed(a: Activity, now: Long = SystemClock.elapsedRealtime()) {
        if (!enabled || a.javaClass.simpleName in SKIP) return
        if (!take(a, now)) return
        launch(a)
    }

    fun launch(c: Context) {
        MainActivity.rearmStart()
        val i = Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_FROM_BOOT, true)
        launches++; lastIntent = i
        runCatching { c.startActivity(i) }
    }
}
