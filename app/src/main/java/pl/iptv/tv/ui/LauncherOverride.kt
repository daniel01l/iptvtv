package pl.iptv.tv.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import pl.iptv.tv.BootReceiver
import pl.iptv.tv.BuildConfig
import pl.iptv.tv.HomeActivity
import pl.iptv.tv.LauncherOverrideAccessibilityService
import pl.iptv.tv.data.Prefs

/**
 * (Po 7.40) „Zastąp bieżący launcher” – przycisk HOME zawsze otwiera pulpit aplikacji, bez ustawiania jej jako domyślnego
 * ekranu głównego i bez wyłączania fabrycznego launchera przez adb. Działa przez usługę ułatwień dostępu
 * ([LauncherOverrideAccessibilityService]): przechwycony klawisz HOME albo okno fabrycznego ekranu głównego → pulpit.
 *
 * Logika jest tutaj (usługa tylko przekazuje zdarzenia) – da się ją sprawdzić bez systemu. Tylko wydanie pełne
 * ([BuildConfig.FULL_EDITION]; usługa jest zadeklarowana w manifeście wariantu `full`).
 */
object LauncherOverride {
    const val TITLE = "Zastąp bieżący launcher"
    const val STATUS_TITLE = "Usługa ułatwień dostępu"
    const val STATUS_ON = "✔ Włączona"
    const val STATUS_NEEDED = "⚠ Wymaga włączenia w ustawieniach systemu"
    const val NOTE = "Przycisk HOME na pilocie zawsze otwiera pulpit D-iptv Player – bez zmiany domyślnego ekranu głównego " +
        "i bez komputera (adb). Wymaga włączenia usługi „D-iptv Player – zastąp bieżący launcher” w systemowych Ułatwieniach dostępu."
    const val SETUP_TEXT = "Aby przycisk HOME zawsze otwierał pulpit D-iptv Player, włącz usługę " +
        "„D-iptv Player – zastąp bieżący launcher” w systemowych Ułatwieniach dostępu.\n\n" +
        "Android 13 / 14: jeśli przełącznik usługi jest zablokowany (szary), otwórz Ustawienia → Aplikacje → D-iptv Player " +
        "i wybierz „Zezwól na ustawienia ograniczone”, a potem wróć do Ułatwień dostępu.\n\n" +
        "Usługa nie odczytuje treści ekranu – reaguje tylko na przycisk HOME i otwarcie fabrycznego ekranu głównego."
    const val OPEN_ACCESSIBILITY = "Otwórz Ułatwienia dostępu"
    const val OPEN_APP_INFO = "Informacje o aplikacji"
    const val NO_SCREEN = "Otwórz Ustawienia systemu → Ułatwienia dostępu i włącz usługę D-iptv Player"
    const val STATUS_KEY = "launcher_override_status"
    const val ALREADY_ON ="Usługa ułatwień dostępu jest włączona"

    /** Kolejne przekierowanie nie wcześniej niż po tym czasie (HOME + okno launchera = jedno otwarcie pulpitu). */
    const val DEBOUNCE_MS = 250L
    /** Ochrona przed pętlą: tyle przekierowań w [STORM_MS] wstrzymuje usługę na [STORM_PAUSE_MS] (fabryczny launcher zostaje). */
    const val STORM_COUNT = 6
    const val STORM_MS = 5_000L
    const val STORM_PAUSE_MS = 15_000L
    const val HOME_CACHE_MS = 60_000L

    /** Fabryczne ekrany główne znane z nazwy (gdy system nie pokazuje ich w zapytaniu o kategorię HOME). */
    val KNOWN_HOMES = setOf(
        "com.google.android.apps.tv.launcherx", "com.google.android.tvlauncher", "com.google.android.leanbacklauncher",
        "com.amazon.tv.launcher", "com.android.tv.launcher", "com.android.launcher3",
    )
    /** Ekran zastępczy ustawień (FallbackHome) – nie jest launcherem użytkownika. */
    private val IGNORED = setOf("com.android.settings", "com.android.tv.settings")

    const val FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP

    @Volatile var lastAt = -DEBOUNCE_MS * 10
    @Volatile var pausedUntil = 0L
    private val recent = ArrayDeque<Long>()
    /** Liczba otwarć pulpitu przez usługę (testy). */
    var redirects = 0
    /** Testy: zegar, uruchamianie ekranu, lista ekranów głównych, stan usługi w systemie. */
    var nowForTest: Long? = null
    var launcher: ((Context, Intent) -> Unit)? = null
    var homesForTest: Map<String, Set<String>>? = null
    var serviceForTest: Boolean? = null
    private var homes: Map<String, Set<String>> = emptyMap()
    private var homesAt = -HOME_CACHE_MS

    fun resetForTest() {
        lastAt = -DEBOUNCE_MS * 10; pausedUntil = 0; recent.clear(); redirects = 0
        nowForTest = null; launcher = null; homesForTest = null; serviceForTest = null; homesAt = -HOME_CACHE_MS
    }

    private fun now() = nowForTest ?: SystemClock.elapsedRealtime()

    /** Przełącznik w Ustawieniach (zapis); sam nie wystarcza – usługa musi być włączona w systemie ([serviceEnabled]). */
    fun wanted(): Boolean = BuildConfig.FULL_EDITION && runCatching { Prefs.launcherOverride }.getOrDefault(false)

    /** Przełącznik włączony i usługa działa: aplikacja zachowuje się jak w trybie launchera (HOME = pulpit). */
    fun active(c: Context): Boolean = wanted() && serviceEnabled(c)

    fun component(c: Context) = ComponentName(c, LauncherOverrideAccessibilityService::class.java)

    /** Czy lista włączonych usług ułatwień dostępu (ustawienie systemu, pozycje rozdzielone „:”) zawiera naszą usługę. */
    fun enabledIn(list: String?, cn: ComponentName): Boolean =
        list.orEmpty().split(':').any { it.isNotBlank() && ComponentName.unflattenFromString(it.trim()) == cn }

    fun serviceEnabled(c: Context): Boolean = serviceForTest ?: runCatching {
        enabledIn(Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), component(c))
    }.getOrDefault(false)

    fun setEnabled(c: Context, on: Boolean) {
        Prefs.launcherOverride = on
        runCatching { LauncherOverrideAccessibilityService.instance?.applyState() }
        runCatching { X25Theme.refreshLauncher(c) }
    }

    /** Lista ekranów głównych do ponownego odczytu (po zmianie domyślnego ekranu). */
    fun homesForget() { homesAt = -HOME_CACHE_MS }

    /** Pakiet → klasy ekranów głównych (kategoria HOME, także cel aliasu aktywności); bez tej aplikacji i ekranu zastępczego ustawień. */
    fun homeActivities(c: Context): Map<String, Set<String>> {
        homesForTest?.let { return it }
        val t = SystemClock.elapsedRealtime()
        if (t - homesAt < HOME_CACHE_MS) return homes
        val out = HashMap<String, MutableSet<String>>()
        runCatching {
            c.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0).forEach { r ->
                val ai = r.activityInfo ?: return@forEach
                if (ai.packageName == c.packageName || ai.packageName in IGNORED) return@forEach
                val set = out.getOrPut(ai.packageName) { HashSet() }
                set += ai.name
                ai.targetActivity?.let { set += it }
            }
        }
        homes = out; homesAt = t
        return out
    }

    /**
     * Czy okno należy do fabrycznego ekranu głównego. Liczy się aktywność z kategorii HOME – nie każde okno pakietu launchera
     * (panel boczny, wyszukiwarka, okna dialogowe Google TV zostają).
     */
    fun isSystemHome(c: Context, pkg: String?, cls: String?): Boolean {
        if (pkg.isNullOrEmpty() || pkg == c.packageName || pkg in IGNORED) return false
        val classes = homeActivities(c)[pkg]
        if (classes != null) return cls != null && cls in classes
        return pkg in KNOWN_HOMES && (cls == null || !cls.startsWith("android."))
    }

    /** Klawisz z usługi: true – pochłonięty (HOME przy włączonej opcji; pulpit otwierany przy puszczeniu). */
    fun onKey(c: Context, e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_HOME || !wanted()) return false
        if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) {
            // (po 7.46) drugie HOME w 1,5 s – ostatni kanał Live TV
            val t = now()
            if (HomeAgain.isDouble(t) && HomeAgain.openLastChannel(c) { i -> launcher?.invoke(c, i) ?: c.startActivity(i) }) lastAt = t
            else redirect(c)
        }
        return true
    }

    /** Zmiana okna z usługi: fabryczny ekran główny na wierzchu → pulpit. */
    fun onWindow(c: Context, pkg: String?, cls: String?): Boolean =
        wanted() && isSystemHome(c, pkg, cls) && redirect(c)

    /** Otwiera pulpit (z ograniczeniem częstości i ochroną przed pętlą); false – pominięte. */
    fun redirect(c: Context): Boolean {
        val t = now()
        if (t - lastAt < DEBOUNCE_MS || t < pausedUntil) return false
        recent.addLast(t); while (recent.isNotEmpty() && t - recent.first() > STORM_MS) recent.removeFirst()
        if (recent.size >= STORM_COUNT) { recent.clear(); pausedUntil = t + STORM_PAUSE_MS; return false }
        lastAt = t
        // (po 7.45) HOME, gdy Start jest już na ekranie – ekran akcji startowej (Ustawienia → Pilot)
        if (runCatching { HomeAgain.handle() }.getOrDefault(false)) { redirects++; return true }
        val i = intentFor(c)
        return runCatching { launcher?.invoke(c, i) ?: c.startActivity(i) }.isSuccess.also { if (it) redirects++ }
    }

    /**
     * Cel: pulpit (ekran główny Nowoczesny); pierwsze wywołanie tuż po włączeniu urządzenia, gdy aplikacja jeszcze nie działa –
     * lista kanałów z akcją startową (jak [HomeActivity] w trybie launchera).
     */
    fun intentFor(c: Context): Intent {
        runCatching { X25Theme.refreshLauncher(c) }
        val fresh = runCatching { HomeActivity.firstSinceBoot(c) }.getOrDefault(false)
        val woke = !fresh && runCatching { pl.iptv.tv.WakeStart.take(c) }.getOrDefault(false)
        if (woke) MainActivity.rearmStart()
        val first = (fresh && !MainActivity.alive && BootReceiver.realBoot()) || woke
        if (!first && runCatching { X25Theme.dashboardOn }.getOrDefault(false)) return X25Theme.dashboardIntent(c).addFlags(FLAGS)
        return Intent(c, MainActivity::class.java).addFlags(FLAGS)
            .putExtra(MainActivity.EXTRA_SKIP_START, !first).putExtra(MainActivity.EXTRA_FROM_BOOT, first)
    }

    // ---------------- Ustawienia: asystent włączenia usługi ----------------

    /** Okno z instrukcją (w tym „ustawienia ograniczone” Androida 13 / 14) i przejściem do systemowych Ułatwień dostępu. */
    fun showSetup(a: Activity): androidx.appcompat.app.AlertDialog =
        Ui.dialog(a).setTitle(TITLE).setMessage(SETUP_TEXT)
            .setPositiveButton(OPEN_ACCESSIBILITY) { _, _ -> openAccessibility(a) }
            .setNeutralButton(OPEN_APP_INFO) { _, _ -> openAppInfo(a) }
            .setNegativeButton("Anuluj", null).show()

    fun openAccessibility(a: Activity): Boolean {
        if (start(a, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) || start(a, Intent(Settings.ACTION_SETTINGS))) return true
        I18n.makeToast(a, NO_SCREEN, Toast.LENGTH_LONG).show()
        return false
    }

    fun openAppInfo(a: Activity): Boolean =
        start(a, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}"))) || openAccessibility(a)

    private fun start(a: Activity, i: Intent): Boolean = runCatching { a.startActivity(i) }.isSuccess
}
