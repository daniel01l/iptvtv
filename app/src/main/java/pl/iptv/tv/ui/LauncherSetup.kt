package pl.iptv.tv.ui

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.LocalAdb

/**
 * (Po 7.41) „Pełna konfiguracja launchera” – bez komputera. Google TV (m.in. TCL) nie ma w ustawieniach wyboru ekranu głównego,
 * a część producentów sama wyłącza usługi ułatwień dostępu aplikacji spoza sklepu. Po włączeniu „Debugowania USB” aplikacja łączy
 * się z debugowaniem własnego urządzenia ([LocalAdb]) i wykonuje polecenia dotyczące wyłącznie siebie ([commands]): ustawienie
 * domyślnego ekranu głównego, zgody specjalnego dostępu, wyłączenie oszczędzania energii oraz uprawnienie WRITE_SECURE_SETTINGS,
 * dzięki któremu sama włącza z powrotem swoją usługę ułatwień dostępu, gdy system ją wyłączy ([ensureService]).
 */
object LauncherSetup {
    const val TITLE = "Pełna konfiguracja launchera"
    const val ROW_NOTE = "Ustawia D-iptv Player jako ekran główny (HOME), nadaje zgody specjalnego dostępu i pilnuje usługi ułatwień dostępu – bez komputera, przez debugowanie włączone na tym urządzeniu."
    const val INTRO = "Telewizory z Google TV nie pozwalają wybrać ekranu głównego w ustawieniach, a część producentów (np. TCL) sama wyłącza usługi ułatwień dostępu. " +
        "Aplikacja może ustawić wszystko sama przez debugowanie tego urządzenia:\n\n" +
        "1. Ustawienia systemu → System → Informacje → kliknij 7 razy „Kompilacja systemu operacyjnego Android TV” (pojawią się opcje programisty).\n" +
        "2. Ustawienia systemu → System → Opcje programisty → włącz „Debugowanie USB”.\n" +
        "3. Wróć tutaj i wybierz „Połącz i skonfiguruj”. W oknie „Zezwolić na debugowanie?” zaznacz „Zawsze zezwalaj” i wybierz „Zezwól”."
    const val OUTRO = "Po konfiguracji debugowanie można wyłączyć – ustawienia zostają."
    const val CONNECT = "Połącz i skonfiguruj"
    const val DEV_OPTIONS = "Opcje programisty"
    const val RESTORE = "Przywróć fabryczny ekran główny"
    const val WAIT_PROMPT = "Potwierdź na ekranie okno „Zezwolić na debugowanie?” (zaznacz „Zawsze zezwalaj”)…"
    const val DONE_OK = "✔ Gotowe – D-iptv Player jest ekranem głównym"
    const val DONE_PARTIAL = "Konfiguracja zakończona – HOME obsługuje usługa ułatwień dostępu (system nadal uruchamia własny ekran główny). Żeby HOME otwierał D-iptv Player bezpośrednio, użyj „Wyłącz fabryczny ekran główny” w Ustawieniach."
    const val STOCK_OFF = "Wyłącz fabryczny ekran główny"
    const val STOCK_OFF_TEXT = "Fabryczny ekran główny (np. Google TV) zostanie wyłączony, a przycisk HOME będzie otwierał D-iptv Player bezpośrednio – bez mignięcia i bez usługi ułatwień dostępu.\n\n" +
        "Uwaga: rekomendacje i wyszukiwarka fabrycznego ekranu przestaną działać do czasu przywrócenia. Przed odinstalowaniem D-iptv Player wybierz „Przywróć fabryczny ekran główny” – inaczej do przywrócenia potrzebny będzie komputer (adb) albo reset urządzenia. Wymaga włączonego debugowania."
    const val STOCK_ON_TEXT = "Fabryczny ekran główny zostanie włączony z powrotem. Wymaga włączonego debugowania."
    const val RUN = "Wykonaj"
    const val DONE_FAIL = "Nie udało się ustawić ekranu głównego ani usługi – szczegóły powyżej"
    const val OFF_TEXT = "✖ Debugowanie jest wyłączone – włącz „Debugowanie USB” w opcjach programisty (kroki 1–2) i spróbuj ponownie"
    const val HEAL_MIN_MS = 2_000L
    const val CONTENT_MAX = 0.44f

    class Step(val label: String, val cmd: String)

    private const val SECURE = "android.permission.WRITE_SECURE_SETTINGS"

    fun homeComponent(c: Context) = c.packageName + "/pl.iptv.tv.HomeActivity"

    /** Lista usług ułatwień dostępu z dopisaną naszą (bez powtórzeń). */
    fun withService(list: String?, flat: String): String {
        val parts = list.orEmpty().split(':').map { it.trim() }.filter { it.isNotEmpty() }
        val cn = android.content.ComponentName.unflattenFromString(flat)
        return if (parts.any { android.content.ComponentName.unflattenFromString(it) == cn }) parts.joinToString(":") else (parts + flat).joinToString(":")
    }

    /** Polecenia konfiguracji (wszystkie dotyczą wyłącznie tej aplikacji); [services] – bieżąca lista usług ułatwień dostępu. */
    fun commands(c: Context, sdk: Int = Build.VERSION.SDK_INT, services: String? = null, withService: Boolean = true): List<Step> {
        val p = c.packageName
        val out = ArrayList<Step>()
        out += Step("Uprawnienie do pilnowania usługi", "pm grant $p $SECURE")
        out += Step("Ekran główny (HOME)", "cmd package set-home-activity ${homeComponent(c)}")
        if (sdk >= 33) out += Step("Ustawienia ograniczone", "appops set $p ACCESS_RESTRICTED_SETTINGS allow")
        out += Step("Wyświetlanie nad innymi aplikacjami", "appops set $p SYSTEM_ALERT_WINDOW allow")
        out += Step("Modyfikacja ustawień systemu", "appops set $p WRITE_SETTINGS allow")
        out += Step("Dostęp do danych o użyciu", "appops set $p GET_USAGE_STATS allow")
        if (sdk >= 30) out += Step("Dostęp do wszystkich plików", "appops set $p MANAGE_EXTERNAL_STORAGE allow")
        if (sdk >= 31) out += Step("Alarmy i przypomnienia", "appops set $p SCHEDULE_EXACT_ALARM allow")
        if (sdk >= 33) out += Step("Włączanie ekranu", "appops set $p TURN_SCREEN_ON allow")
        out += Step("Instalowanie aktualizacji", "appops set $p REQUEST_INSTALL_PACKAGES allow")
        out += Step("Działanie w tle", "appops set $p RUN_ANY_IN_BACKGROUND allow")
        out += Step("Optymalizacja zużycia energii – wyłączona", "dumpsys deviceidle whitelist +$p")
        if (sdk >= 33) out += Step("Powiadomienia", "pm grant $p android.permission.POST_NOTIFICATIONS")
        if (withService) {
            val flat = LauncherOverride.component(c).flattenToString()
            out += Step("Usługa ułatwień dostępu", "settings put secure enabled_accessibility_services '${withService(services, flat)}'")
            out += Step("Ułatwienia dostępu – włączone", "settings put secure accessibility_enabled 1")
        }
        return out
    }

    /** Wynik polecenia powłoki wygląda na błąd. */
    fun failed(output: String): Boolean = Regex("(?im)exception|^error|unknown (command|permission|package|operation)|not (found|allowed)|failure|bad |inaccessible").containsMatchIn(output)

    fun canWriteSecure(c: Context): Boolean = runCatching { c.checkSelfPermission(SECURE) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    @Volatile private var healedAt = 0L
    /** Ile razy aplikacja sama włączyła z powrotem swoją usługę (testy / diagnostyka). */
    @Volatile var heals = 0; private set
    fun resetForTest() { healedAt = 0L; heals = 0 }

    /**
     * Usługa „Zastąp bieżący launcher” wyłączona przez system, a opcja jest włączona: z uprawnieniem WRITE_SECURE_SETTINGS (po pełnej
     * konfiguracji) aplikacja wpisuje ją z powrotem na listę usług ułatwień dostępu. Najwyżej raz na [HEAL_MIN_MS]. true = usługa włączona.
     */
    fun ensureService(c: Context): Boolean {
        if (!LauncherOverride.wanted()) return false
        if (LauncherOverride.serviceEnabled(c)) return true
        if (!canWriteSecure(c)) return false
        val now = SystemClock.elapsedRealtime()
        if (healedAt != 0L && now - healedAt < HEAL_MIN_MS) return false
        healedAt = now
        return runCatching {
            val cr = c.contentResolver
            val list = withService(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), LauncherOverride.component(c).flattenToString())
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list)
            Settings.Secure.putString(cr, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
            heals++
            android.util.Log.i("LauncherSetup", "usługa ułatwień dostępu włączona ponownie ($heals)")
            true
        }.getOrDefault(false)
    }

    // ---------------- stan specjalnego dostępu ----------------

    private fun op(c: Context, op: String): Boolean = runCatching {
        val m = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION") val r = m.checkOpNoThrow(op, android.os.Process.myUid(), c.packageName)
        r == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** Stan zgód specjalnego dostępu (nazwa jak w ustawieniach systemu → nadana). */
    fun access(c: Context): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        out += "Ekran główny (HOME)" to runCatching { SystemTools.isLauncherEnabled(c) && SystemTools.isDefaultHome(c) }.getOrDefault(false)
        out += "Usługa ułatwień dostępu" to LauncherOverride.serviceEnabled(c)
        out += "Pilnowanie usługi (sama się włącza)" to canWriteSecure(c)
        out += "Optymalizacja zużycia energii – wyłączona" to runCatching { (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName) }.getOrDefault(false)
        out += "Dostęp do danych o użyciu" to op(c, AppOpsManager.OPSTR_GET_USAGE_STATS)
        if (Build.VERSION.SDK_INT >= 30) out += "Dostęp do wszystkich plików" to runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        out += "Wyświetlanie nad innymi aplikacjami" to runCatching { Settings.canDrawOverlays(c) }.getOrDefault(false)
        out += "Modyfikacja ustawień systemu" to runCatching { Settings.System.canWrite(c) }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= 31) out += "Alarmy i przypomnienia" to runCatching { (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms() }.getOrDefault(false)
        return out
    }

    fun accessText(c: Context): String = access(c).joinToString("\n") { (n, ok) -> (if (ok) "✔ " else "✖ ") + n }
    fun summary(c: Context): String = access(c).let { l -> "${l.count { it.second }} / ${l.size}" }

    // ---------------- przebieg ----------------

    /**
     * Pełna konfiguracja: włącza tryb launchera i opcję „Zastąp bieżący launcher”, łączy się z debugowaniem i wykonuje [commands].
     * [log] – kolejne wiersze dla okna (wątek główny). Zwraca opis końcowy.
     */
    suspend fun run(a: Activity, log: (String) -> Unit): String {
        runCatching { SystemTools.setLauncherEnabled(a, true) }
        if (pl.iptv.tv.BuildConfig.FULL_EDITION) LauncherOverride.setEnabled(a, true)
        val services = runCatching { Settings.Secure.getString(a.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }.getOrNull()
        val steps = commands(a, services = services, withService = pl.iptv.tv.BuildConfig.FULL_EDITION)
        log("Łączenie z debugowaniem urządzenia…")
        val outs = try {
            withContext(Dispatchers.IO) { LocalAdb.shell(a.applicationContext, steps.map { it.cmd }) { a.runOnUiThread { log(WAIT_PROMPT) } } }
        } catch (e: LocalAdb.AdbException) {
            log(if (e.kind == LocalAdb.Kind.OFF) OFF_TEXT else "✖ " + (e.message ?: "błąd debugowania"))
            return DONE_FAIL
        }
        steps.forEachIndexed { i, s ->
            val o = outs.getOrNull(i).orEmpty()
            log((if (failed(o)) "✖ " else "✔ ") + s.label + (if (failed(o)) " – " + o.lineSequence().firstOrNull().orEmpty().take(90) else ""))
        }
        LauncherOverride.homesForget()
        runCatching { X25Theme.refreshLauncher(a) }
        ensureService(a)
        val home = runCatching { SystemTools.isDefaultHome(a) }.getOrDefault(false)
        return if (home) DONE_OK else if (LauncherOverride.serviceEnabled(a)) DONE_PARTIAL else DONE_FAIL
    }

    /** Pakiety fabrycznych ekranów głównych (do wyłączenia) – bez tej aplikacji i ekranu zastępczego ustawień. */
    fun stockPackages(c: Context): List<String> = LauncherOverride.homeActivities(c).keys.filter { PKG.matches(it) }.sorted()
    private val PKG = Regex("[A-Za-z0-9_.]+")

    fun stockOff(): List<String> = runCatching { pl.iptv.tv.data.Prefs.launcherStockOff }.getOrDefault("").split(',').filter { PKG.matches(it) }

    fun stockOffCommands(c: Context, pkgs: List<String>): List<String> = pkgs.map { "pm disable-user --user 0 $it" } + "cmd package set-home-activity ${homeComponent(c)}"
    fun stockOnCommands(pkgs: List<String>): List<String> = pkgs.map { "pm enable $it" }

    private suspend fun adb(a: Activity, cmds: List<String>, log: (String) -> Unit): List<String>? = try {
        withContext(Dispatchers.IO) { LocalAdb.shell(a.applicationContext, cmds) { a.runOnUiThread { log(WAIT_PROMPT) } } }
    } catch (e: LocalAdb.AdbException) { log(if (e.kind == LocalAdb.Kind.OFF) OFF_TEXT else "✖ " + (e.message ?: "błąd debugowania")); null }

    /** Wyłączenie fabrycznego ekranu głównego: HOME trafia prosto do tej aplikacji. Zapamiętuje wyłączone pakiety ([stockOff]). */
    suspend fun disableStock(a: Activity, log: (String) -> Unit) {
        runCatching { SystemTools.setLauncherEnabled(a, true) }
        LauncherOverride.homesForget()
        val pkgs = stockPackages(a)
        if (pkgs.isEmpty()) { log("✖ Nie znaleziono innego ekranu głównego"); return }
        val o = adb(a, stockOffCommands(a, pkgs), log) ?: return
        val done = pkgs.filterIndexed { i, _ -> !failed(o.getOrNull(i).orEmpty()) }
        if (done.isNotEmpty()) pl.iptv.tv.data.Prefs.launcherStockOff = (stockOff() + done).distinct().joinToString(",")
        LauncherOverride.homesForget(); runCatching { X25Theme.refreshLauncher(a) }
        log(if (done.size == pkgs.size && runCatching { SystemTools.isDefaultHome(a) }.getOrDefault(false)) DONE_OK else "✖ " + STOCK_OFF + " – " + o.joinToString(" ").take(120))
    }

    /** Przywrócenie fabrycznego ekranu głównego wyłączonego przez [disableStock]. */
    suspend fun restoreStock(a: Activity, log: (String) -> Unit) {
        val pkgs = stockOff()
        if (pkgs.isEmpty()) { log("✖ Nie znaleziono innego ekranu głównego"); return }
        val o = adb(a, stockOnCommands(pkgs), log) ?: return
        val left = pkgs.filterIndexed { i, _ -> failed(o.getOrNull(i).orEmpty()) }
        pl.iptv.tv.data.Prefs.launcherStockOff = left.joinToString(",")
        LauncherOverride.homesForget(); runCatching { X25Theme.refreshLauncher(a) }
        log((if (left.isEmpty()) "✔ " else "✖ ") + RESTORE)
    }

    /** Okno potwierdzenia z przebiegiem ([STOCK_OFF] / [RESTORE]). */
    fun confirm(a: Activity, title: String, text: String, onChanged: () -> Unit = {}, action: suspend ((String) -> Unit) -> Unit): AlertDialog {
        shown?.let { runCatching { it.dismiss() } }
        val tv = TextView(a).apply { textSize = 14f; this.text = text; setPadding(Ui.dp(24), Ui.dp(8), Ui.dp(24), Ui.dp(4)) }
        val d = Ui.dialog(a).setTitle(title).setView(ScrollView(a).apply { addView(tv) }).setPositiveButton(RUN, null).setNegativeButton("Zamknij", null).create()
        d.setOnDismissListener { if (shown === d) shown = null; onChanged() }
        d.show(); shown = d
        var busy = false; var first = true
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val scope = (a as? LifecycleOwner)?.lifecycleScope ?: return@setOnClickListener
            if (busy) return@setOnClickListener
            busy = true; first = true
            scope.launch {
                runCatching { action { s -> tv.text = if (first) s else "${tv.text}\n$s"; first = false } }.onFailure { e -> if (e is kotlinx.coroutines.CancellationException) throw e }
                busy = false
            }
        }
        return d
    }

    private fun openDeveloperOptions(a: Activity) {
        for (i in listOf(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), Intent(Settings.ACTION_SETTINGS)))
            if (runCatching { a.startActivity(i) }.isSuccess) return
    }

    /** Otwarte okno (testy / jedno naraz). */
    @Volatile var shown: AlertDialog? = null; private set

    fun show(a: Activity, onChanged: () -> Unit = {}): AlertDialog {
        shown?.let { runCatching { it.dismiss() } }
        val intro = TextView(a).apply { tag = "text2"; textSize = 14f; text = INTRO }
        val outro = TextView(a).apply { tag = "text2"; textSize = 14f; text = OUTRO; setPadding(0, Ui.dp(8), 0, 0) }
        val state = TextView(a).apply { textSize = 14f; text = accessText(a); setPadding(0, Ui.dp(10), 0, 0) }
        val logTv = TextView(a).apply { textSize = 14f; visibility = View.GONE; setPadding(0, Ui.dp(10), 0, 0) }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(24), Ui.dp(8), Ui.dp(24), Ui.dp(4)); addView(intro); addView(outro); addView(state); addView(logTv) }
        // trzy przyciski okna stoją w kolumnie – treść najwyżej [CONTENT_MAX] wysokości ekranu, reszta przewijana
        val maxH = (a.resources.displayMetrics.heightPixels * CONTENT_MAX).toInt()
        val scroll = object : ScrollView(a) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }.apply { addView(box); isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(Ui.dp(24)) }
        val d = Ui.dialog(a).setTitle(TITLE).setView(scroll)
            .setPositiveButton(CONNECT, null).setNeutralButton(DEV_OPTIONS, null).setNegativeButton("Zamknij", null).create()
        var busy = false
        fun log(s: String) { logTv.visibility = View.VISIBLE; logTv.text = if (logTv.text.isNullOrEmpty()) s else "${logTv.text}\n$s"; scroll.post { scroll.fullScroll(View.FOCUS_DOWN) } }
        d.setOnDismissListener { if (shown === d) shown = null; onChanged() }
        d.show(); shown = d
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val scope = (a as? LifecycleOwner)?.lifecycleScope ?: return@setOnClickListener
            if (busy) return@setOnClickListener
            busy = true; intro.visibility = View.GONE; outro.visibility = View.GONE; logTv.text = ""
            scope.launch {
                val end = runCatching { run(a) { log(it) } }.getOrElse { e -> if (e is kotlinx.coroutines.CancellationException) throw e; DONE_FAIL }
                log("\n$end"); state.text = accessText(a); busy = false
            }
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { openDeveloperOptions(a) }
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        return d
    }
}
