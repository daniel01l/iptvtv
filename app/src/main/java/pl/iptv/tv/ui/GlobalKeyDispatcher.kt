package pl.iptv.tv.ui

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import pl.iptv.tv.data.GlobalKeys
import pl.iptv.tv.data.GlobalKeys.Act
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository

/**
 * (po 7.46) Wykonanie przypisań [GlobalKeys]: w każdym ekranie aplikacji ([dispatch] – z `dispatchKeyEvent`) i, po włączeniu,
 * w całym systemie ([systemKey] – z usługi ułatwień dostępu, gdy aplikacji nie ma na ekranie).
 *
 * Klawisz bez przypisań nie przechodzi przez automat (zero opóźnienia). Pole tekstowe z fokusem – klawisze bez zmian.
 */
object GlobalKeyDispatcher {
    const val SYSTEM_TITLE = "Przypisania działają też poza aplikacją"
    const val SYSTEM_NOTE = "Wymaga usługi ułatwień dostępu D-iptv Player (Ustawienia → System → „Zastąp bieżący launcher” albo " +
        "„Pełna konfiguracja launchera”). Poza aplikacją przejmowane są tylko klawisze inne niż strzałki, OK, WSTECZ i HOME – " +
        "przypisany klawisz przestaje wtedy działać po swojemu w innych aplikacjach."

    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Wykonane akcje (testy). */
    val ran = ArrayList<Act>()
    /** Testy: przechwycenie otwieranego ekranu zamiast startActivity. */
    var starter: ((Context, Intent) -> Unit)? = null

    fun resetForTest() { ran.clear(); starter = null; appDetector = null; sysDetector = null; replaying = false }

    private val scheduler: (Long, () -> Unit) -> (() -> Unit) = { ms, f -> val r = Runnable(f); main.postDelayed(r, ms); { main.removeCallbacks(r) } }

    // ---------------- w aplikacji ----------------

    private var appDetector: GlobalKeys.Detector? = null
    private var appRef: java.lang.ref.WeakReference<Activity>? = null
    private var replaying = false

    /**
     * Klawisz w ekranie [a]: true – obsłużony przez przypisania. [skip] – klawisz należy do ekranu (np. odtwarzacz Live TV
     * z własnym układem przycisków).
     */
    fun dispatch(a: Activity, e: KeyEvent, skip: (Int) -> Boolean = { false }): Boolean {
        if (replaying) return false
        val code = e.keyCode
        if (code in GlobalKeys.NEVER || !GlobalKeys.has(code) || skip(code)) return false
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return false
        if (a.currentFocus is android.widget.EditText && code !in MEDIA_SAFE) return false
        if (appRef?.get() !== a) { appDetector?.flush(); appDetector = null; appRef = java.lang.ref.WeakReference(a) }
        val d = appDetector ?: GlobalKeys.Detector(scheduler, { act -> appRef?.get()?.let { run(it, act) } }, { c -> appRef?.get()?.let { replay(it, c) } })
            .also { appDetector = it }
        return d.onKey(code, e.action == KeyEvent.ACTION_DOWN, e.repeatCount, e.eventTime)
    }

    /** Klawisze, które nigdy nie piszą w polu tekstowym (kolorowe, multimedialne) – działają także przy polu z fokusem. */
    private val MEDIA_SAFE = setOf(KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_PROG_GREEN, KeyEvent.KEYCODE_PROG_YELLOW, KeyEvent.KEYCODE_PROG_BLUE,
        KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_BOOKMARK)

    /** Brak przypisania pojedynczego kliknięcia: zwykłe działanie klawisza (zdarzenia odtworzone z pominięciem automatu). */
    private fun replay(a: Activity, code: Int) {
        if (a.isFinishing || a.isDestroyed) return
        val t = android.os.SystemClock.uptimeMillis()
        replaying = true
        try {
            a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        } finally { replaying = false }
    }

    // ---------------- w całym systemie (usługa ułatwień dostępu) ----------------

    private var sysDetector: GlobalKeys.Detector? = null

    /** Czy usługa ma filtrować klawisze dla przypisań (włączone i jest co najmniej jedno przypisanie dozwolone w systemie). */
    fun systemWanted(): Boolean = runCatching { Prefs.globalKeysSystem }.getOrDefault(false) &&
        GlobalKeys.entries().any { GlobalKeys.systemAllowed(it.second) }

    /** Klawisz z usługi, gdy aplikacji nie ma na ekranie: true – pochłonięty. */
    fun systemKey(s: Context, e: KeyEvent): Boolean {
        if (!systemWanted() || pl.iptv.tv.IptvApp.isForeground) return false
        val code = e.keyCode
        if (!GlobalKeys.systemAllowed(code) || !GlobalKeys.has(code)) return false
        val d = sysDetector ?: GlobalKeys.Detector(scheduler, { act -> run(s, act) }, { }).also { sysDetector = it }
        return d.onKey(code, e.action == KeyEvent.ACTION_DOWN, e.repeatCount, e.eventTime)
    }

    // ---------------- akcje ----------------

    private fun start(c: Context, i: Intent): Boolean {
        if (c !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { starter?.invoke(c, i) ?: c.startActivity(i) }.isSuccess
    }

    fun run(c: Context, act: Act): Boolean {
        ran += act
        val a = c as? Activity
        return runCatching {
            when (act) {
                Act.DASHBOARD -> start(c, X25Theme.dashboardIntent(c))
                Act.LAST_CHANNEL -> HomeAgain.lastChannelIntent(c)?.let { start(c, it) } ?: start(c, listIntent(c))
                Act.CHANNEL_LIST -> start(c, listIntent(c))
                Act.GUIDE -> start(c, Intent(c, GuideActivity::class.java).putExtra(GuideActivity.EXTRA_CHANNEL, Prefs.lastChannel))
                Act.EPG_SEARCH -> start(c, Intent(c, EpgSearchActivity::class.java))
                Act.STUBE -> pl.iptv.tv.BuildConfig.FULL_EDITION && start(c, Intent(c, STubeActivity::class.java))
                Act.STREMIO -> pl.iptv.tv.BuildConfig.FULL_EDITION && start(c, Intent(c, StremioActivity::class.java))
                Act.VOD -> pl.iptv.tv.BuildConfig.FULL_EDITION && start(c, StremioActivity.vodIntent(c))
                Act.SEARCH -> start(c, Intent(c, SearchActivity::class.java))
                Act.SETTINGS -> start(c, if (a != null) SettingsActivity.intentFrom(a) else Intent(c, SettingsActivity::class.java))
                Act.APPS -> start(c, Intent(c, AppLibraryActivity::class.java))
                Act.RECORDINGS -> start(c, Intent(c, SettingsActivity::class.java).putExtra("tab", ModernHomeActivity.REC_SETTINGS_TAB))
                Act.EDIT_START -> {
                    val home = HomeAgain.dashboard
                    if (home != null && a === home) { StartEditMode.open(home); true }
                    else start(c, X25Theme.dashboardIntent(c).putExtra(ModernHomeActivity.EXTRA_EDIT, true))
                }
                Act.BACK -> if (a != null) { (a as? androidx.activity.ComponentActivity)?.onBackPressedDispatcher?.onBackPressed() ?: @Suppress("DEPRECATION") a.onBackPressed(); true }
                    else (c as? AccessibilityService)?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
                Act.MUTE -> {
                    val am = c.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, android.media.AudioManager.FLAG_SHOW_UI); true
                }
                Act.INPUTS -> TvInputs.choose(c)
                Act.HDMI_NEXT -> TvInputs.next(c)
                Act.SYS_HOME -> start(c, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
                Act.SYS_SETTINGS -> start(c, Intent(android.provider.Settings.ACTION_SETTINGS))
                Act.POWER -> if (a != null) { StartSystem.powerMenu(a); true }
                    else (c as? AccessibilityService)?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG) ?: false
                Act.SLEEP -> {
                    val svc = (c as? AccessibilityService) ?: pl.iptv.tv.LauncherOverrideAccessibilityService.instance
                    if (svc != null && android.os.Build.VERSION.SDK_INT >= 28) svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    else if (a != null) { StartSystem.powerMenu(a); true } else false
                }
            }
        }.getOrDefault(false)
    }

    private fun listIntent(c: Context) = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        .putExtra(MainActivity.EXTRA_FROM_DASHBOARD, true).putExtra(MainActivity.EXTRA_SKIP_START, true)

    /** Nazwa kanału do komunikatów (ostatni kanał). */
    fun lastChannelName(): String = Repository.byKey(Prefs.lastChannel)?.name.orEmpty()
}
