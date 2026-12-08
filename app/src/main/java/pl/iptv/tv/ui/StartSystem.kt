package pl.iptv.tv.ui

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.iptv.tv.LauncherOverrideAccessibilityService
import pl.iptv.tv.data.X25Action
import java.io.File

/**
 * (Po 7.40) Stan urządzenia na pulpicie Start: sieć, Bluetooth, pamięć RAM (z „1-Click Boost”), zasilanie, pamięć wewnętrzna
 * i nośniki wymienne (USB / karta SD). Odczyty są tanie i wykonywane w tle ([read]); nic tu nie nasłuchuje na stałe –
 * ekran odświeża stan przy powrocie, co [REFRESH_MS] i po zdarzeniu nośnika.
 */
object StartSystem {
    const val REFRESH_MS = 15_000L
    const val NET_WIFI = 1; const val NET_ETH = 2; const val NET_MOBILE = 3; const val NET_NONE = 0

    @androidx.compose.runtime.Immutable
    data class Volume(val id: String, val label: String, val freeBytes: Long, val totalBytes: Long, val path: String, val uuid: String)

    @androidx.compose.runtime.Immutable
    data class Status(
        val net: Int = NET_NONE, val netName: String = "", val btOn: Boolean = false, val btKnown: Boolean = false, val btDevices: Int = -1,
        val ramFree: Long = 0, val ramTotal: Long = 0, val diskFree: Long = 0, val diskTotal: Long = 0, val volumes: List<Volume> = emptyList(),
    )

    /** Testy: stan podstawiony zamiast odczytu z systemu. */
    @Volatile var statusForTest: Status? = null
    /** Ostatnio otwarta akcja systemu / wynik zwalniania pamięci (testy). */
    @Volatile var lastAction: String? = null
    @Volatile var lastBoostKilled = 0

    fun gb(bytes: Long): String = if (bytes >= 10L * 1024 * 1024 * 1024) "${bytes / (1024 * 1024 * 1024)} GB"
        else if (bytes >= 1024L * 1024 * 1024) String.format(java.util.Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        else "${bytes / (1024 * 1024)} MB"

    suspend fun read(c: Context): Status = statusForTest ?: withContext(Dispatchers.IO) {
        val (net, name) = runCatching { network(c) }.getOrDefault(NET_NONE to "")
        val bt = runCatching { bluetooth(c) }.getOrDefault(Triple(false, false, -1))
        val mi = runCatching { ActivityManager.MemoryInfo().also { (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) } }.getOrNull()
        val fs = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        Status(net, name, bt.first, bt.second, bt.third, mi?.availMem ?: 0, mi?.totalMem ?: 0,
            fs?.availableBytes ?: 0, fs?.totalBytes ?: 0, runCatching { volumes(c) }.getOrDefault(emptyList()))
    }

    /** Aktywna sieć i jej nazwa (SSID tylko, gdy system ją udostępnia – wymaga zgody na lokalizację; inaczej adres IP). */
    private fun network(c: Context): Pair<Int, String> {
        val cm = c.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return NET_NONE to "") ?: return NET_NONE to ""
        val ip = runCatching { pl.iptv.tv.remote.RemoteServer.localIps().firstOrNull() }.getOrNull().orEmpty()
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NET_ETH to ip
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                @Suppress("DEPRECATION")
                val ssid = runCatching {
                    (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.trim('"')
                }.getOrNull()?.takeIf { it.isNotBlank() && !it.contains("unknown", ignoreCase = true) }
                NET_WIFI to (ssid ?: ip)
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NET_MOBILE to ""
            else -> NET_ETH to ip
        }
    }

    /**
     * Bluetooth: (włączony, stan znany, liczba połączonych urządzeń albo −1). Liczba – sparowane urządzenia zgłaszające
     * połączenie (wymaga zgody BLUETOOTH_CONNECT na Androidzie 12+); bez zgody – same połączone urządzenia dźwięku.
     */
    private fun bluetooth(c: Context): Triple<Boolean, Boolean, Int> {
        val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return Triple(false, false, -1)
        val granted = Build.VERSION.SDK_INT < 31 || c.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED
        val on = runCatching { adapter.isEnabled }.getOrNull() ?: return Triple(false, false, -1)
        if (!on) return Triple(false, true, 0)
        val audio = runCatching {
            (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .count { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) }
        }.getOrDefault(0).coerceAtMost(1)
        if (!granted) return Triple(true, true, if (audio > 0) audio else -1)
        val connected = runCatching {
            @Suppress("MissingPermission")
            adapter.bondedDevices.count { d -> runCatching { d.javaClass.getMethod("isConnected").invoke(d) as? Boolean }.getOrNull() == true }
        }.getOrNull()
        return Triple(true, true, connected ?: if (audio > 0) audio else -1)
    }

    /** Zamontowane nośniki wymienne (USB, karta SD). */
    private fun volumes(c: Context): List<Volume> {
        val sm = c.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        return sm.storageVolumes.filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }.mapNotNull { v ->
            val dir: File? = if (Build.VERSION.SDK_INT >= 30) v.directory
                else runCatching { v.javaClass.getMethod("getPath").invoke(v) as? String }.getOrNull()?.let { File(it) }
            val fs = dir?.let { runCatching { StatFs(it.path) }.getOrNull() }
            val uuid = v.uuid.orEmpty()
            Volume(uuid.ifBlank { dir?.path ?: return@mapNotNull null }, runCatching { v.getDescription(c) }.getOrNull().orEmpty().ifBlank { "Nośnik USB" },
                fs?.availableBytes ?: 0, fs?.totalBytes ?: 0, dir?.path.orEmpty(), uuid)
        }
    }

    private fun start(a: Activity, i: Intent, tag: String): Boolean =
        if (runCatching { i.resolveActivity(a.packageManager) != null }.getOrDefault(false) && runCatching { a.startActivity(i) }.isSuccess) { lastAction = tag; true } else false

    /** Pierwsza dostępna akcja ustawień z [actions]; na końcu ogólne ustawienia systemu. */
    fun openSettings(a: Activity, vararg actions: String): Boolean = SettingsLauncher.open(a, actions.toList()) { lastAction = it }

    /** Systemowy menedżer plików na nośniku [v]; bez niego – ustawienia pamięci. */
    fun openVolume(a: Activity, v: Volume) {
        if (v.uuid.isNotBlank()) {
            val root = android.provider.DocumentsContract.buildRootUri("com.android.externalstorage.documents", v.uuid)
            if (start(a, Intent(Intent.ACTION_VIEW).setDataAndType(root, "vnd.android.document/root").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "volume")) return
        }
        if (start(a, Intent(Intent.ACTION_VIEW).setType("vnd.android.document/root"), "files")) return
        openSettings(a, Settings.ACTION_MEMORY_CARD_SETTINGS, Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
    }

    /**
     * „1-Click Boost”: zamyka procesy aplikacji działające w tle (system pozwala zwolnić tylko procesy w tle – odtwarzanie
     * i usługi pierwszoplanowe zostają) i zwraca zwolnioną pamięć w bajtach (≥ 0).
     */
    suspend fun boost(c: Context): Long = withContext(Dispatchers.IO) {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        fun avail() = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
        val before = runCatching { avail() }.getOrDefault(0L)
        var n = 0
        runCatching {
            c.packageManager.getInstalledApplications(0).forEach { ai ->
                if (ai.packageName != c.packageName && runCatching { am.killBackgroundProcesses(ai.packageName) }.isSuccess) n++
            }
        }
        lastBoostKilled = n
        runCatching { Runtime.getRuntime().gc() }
        kotlinx.coroutines.delay(350)
        (runCatching { avail() }.getOrDefault(before) - before).coerceAtLeast(0L)
    }

    // ---------------- zasilanie ----------------

    const val POWER_TITLE = "Zasilanie"
    const val POWER_MENU = "Menu zasilania systemu"; const val POWER_SLEEP = "Uśpij urządzenie"; const val POWER_SAVER = "Wygaszacz ekranu"
    const val POWER_SETUP = "Włącz usługę zasilania…"
    const val POWER_NOTE = "Uśpienie i restart wykonuje system. Aplikacja może je wywołać tylko przez usługę ułatwień dostępu D-iptv Player – włącz ją raz w ustawieniach systemu."

    /** Usługa ułatwień dostępu aplikacji (jeśli włączona w systemie) – jedyna droga do menu zasilania / uśpienia bez uprawnień systemowych. */
    private fun service(): AccessibilityService? = runCatching { LauncherOverrideAccessibilityService.instance }.getOrNull()

    /** Okno zasilania: menu zasilania systemu (wyłącz / restart), uśpienie, wygaszacz; bez usługi – instrukcja włączenia. */
    fun powerMenu(a: Activity) {
        val s = service()
        val items = ArrayList<CardSheet.Action>()
        if (s != null) {
            items += CardSheet.Action(POWER_MENU, PlayerIcon.POWER, "Wyłącz, uruchom ponownie") {
                lastAction = "power_dialog"; runCatching { s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG) } }
            if (Build.VERSION.SDK_INT >= 28) items += CardSheet.Action(POWER_SLEEP, PlayerIcon.SLEEP, "Wygasza ekran i usypia urządzenie") {
                lastAction = "sleep"; runCatching { s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) } }
        }
        items += CardSheet.Action(POWER_SAVER, PlayerIcon.TVSET, "Uruchamia wygaszacz ekranu systemu") {
            if (!start(a, Intent(Intent.ACTION_MAIN).setClassName("com.android.systemui", "com.android.systemui.Somnambulator").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "dream"))
                openSettings(a, "android.settings.DREAM_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS)
        }
        if (s == null) items += CardSheet.Action(POWER_SETUP, PlayerIcon.SETTINGS, "Uśpienie i restart z pulpitu") {
            Ui.dialog(a).setTitle(POWER_TITLE).setMessage(POWER_NOTE)
                .setPositiveButton("Otwórz Ułatwienia dostępu") { _, _ -> openSettings(a, Settings.ACTION_ACCESSIBILITY_SETTINGS) }
                .setNegativeButton("Zamknij", null).show()
        }
        CardSheet.actions(a, POWER_TITLE, items)
    }

    // ---------------- ikony ----------------

    const val IC_RAM = "ss:ram"; const val IC_USB = "ss:usb"; const val IC_ANDROID = "ss:android"; const val IC_APP = "ss:app"; const val IC_PLUS = "ss:plus"
    const val IC_CUSTOMIZE = "ss:customize"; const val IC_MOBILE = "ss:mobile"
    const val IC_UPDATE = "ss:update"; const val IC_CALENDAR = "ss:calendar"; const val IC_BALL = "ss:ball"; const val IC_WEATHER = "ss:weather"; const val IC_TABLE = "ss:table"
    const val IC_INPUT = "ss:input"

    /** Ikona pulpitu Start: własne rysunki, klucze [SystemShortcuts] albo ikony motywu ([ModernIcons] / [X25Icons]). */
    fun draw(s: DrawScope, key: String, c: Color) = with(s) {
        val m = size.minDimension; val ox = (size.width - m) / 2; val oy = (size.height - m) / 2
        fun p(x: Float, y: Float) = Offset(ox + x * m, oy + y * m)
        val sw = m * 0.085f; val st = Stroke(sw, cap = StrokeCap.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c, p(x1, y1), p(x2, y2), sw, StrokeCap.Round)
        when (key) {
            IC_RAM -> {
                drawRoundRect(c, p(0.24f, 0.24f), Size(0.52f * m, 0.52f * m), CornerRadius(0.08f * m), style = st)
                drawRect(c, p(0.4f, 0.4f), Size(0.2f * m, 0.2f * m))
                for (i in 0..2) { val t = 0.34f + i * 0.16f; line(t, 0.1f, t, 0.24f); line(t, 0.76f, t, 0.9f); line(0.1f, t, 0.24f, t); line(0.76f, t, 0.9f, t) }
            }
            IC_USB -> {
                drawRoundRect(c, p(0.3f, 0.36f), Size(0.4f * m, 0.54f * m), CornerRadius(0.07f * m), style = st)
                drawRoundRect(c, p(0.38f, 0.12f), Size(0.24f * m, 0.24f * m), CornerRadius(0.03f * m), style = st)
                line(0.46f, 0.22f, 0.46f, 0.26f); line(0.54f, 0.22f, 0.54f, 0.26f)
            }
            IC_ANDROID -> {
                drawArc(c, 180f, 180f, false, p(0.2f, 0.3f), Size(0.6f * m, 0.6f * m), style = st)
                line(0.2f, 0.6f, 0.8f, 0.6f); line(0.3f, 0.2f, 0.37f, 0.33f); line(0.7f, 0.2f, 0.63f, 0.33f)
                drawCircle(c, 0.035f * m, p(0.4f, 0.47f)); drawCircle(c, 0.035f * m, p(0.6f, 0.47f))
                line(0.26f, 0.72f, 0.74f, 0.72f); line(0.26f, 0.84f, 0.74f, 0.84f)
            }
            IC_APP -> {
                drawRoundRect(c, p(0.14f, 0.14f), Size(0.72f * m, 0.72f * m), CornerRadius(0.2f * m), style = st)
                drawPath(androidx.compose.ui.graphics.Path().apply { moveTo(p(0.42f, 0.34f).x, p(0.42f, 0.34f).y); lineTo(p(0.42f, 0.66f).x, p(0.42f, 0.66f).y); lineTo(p(0.68f, 0.5f).x, p(0.68f, 0.5f).y); close() }, c)
            }
            IC_PLUS -> { line(0.5f, 0.2f, 0.5f, 0.8f); line(0.2f, 0.5f, 0.8f, 0.5f) }
            IC_CUSTOMIZE -> {
                // suwaki: trzy linie z uchwytami
                for (i in 0..2) { val y = 0.24f + i * 0.26f; line(0.12f, y, 0.88f, y); drawCircle(c, 0.085f * m, p(if (i == 1) 0.34f else 0.64f, y)) }
            }
            IC_UPDATE -> {
                // strzałka w dół do tacki
                line(0.5f, 0.14f, 0.5f, 0.6f); line(0.32f, 0.44f, 0.5f, 0.62f); line(0.68f, 0.44f, 0.5f, 0.62f)
                line(0.18f, 0.66f, 0.18f, 0.84f); line(0.18f, 0.84f, 0.82f, 0.84f); line(0.82f, 0.84f, 0.82f, 0.66f)
            }
            IC_CALENDAR -> {
                drawRoundRect(c, p(0.16f, 0.22f), Size(0.68f * m, 0.62f * m), CornerRadius(0.08f * m), style = st)
                line(0.16f, 0.4f, 0.84f, 0.4f); line(0.34f, 0.12f, 0.34f, 0.28f); line(0.66f, 0.12f, 0.66f, 0.28f)
                drawCircle(c, 0.045f * m, p(0.36f, 0.56f)); drawCircle(c, 0.045f * m, p(0.5f, 0.56f)); drawCircle(c, 0.045f * m, p(0.64f, 0.56f)); drawCircle(c, 0.045f * m, p(0.36f, 0.7f))
            }
            IC_BALL -> {
                drawCircle(c, 0.36f * m, p(0.5f, 0.5f), style = st)
                drawCircle(c, 0.09f * m, p(0.5f, 0.5f))
                line(0.5f, 0.14f, 0.5f, 0.41f); line(0.19f, 0.68f, 0.42f, 0.55f); line(0.81f, 0.68f, 0.58f, 0.55f)
            }
            IC_WEATHER -> {
                drawCircle(c, 0.17f * m, p(0.5f, 0.5f), style = st)
                for (i in 0..7) { val an = Math.toRadians(i * 45.0); val cx = Math.cos(an).toFloat(); val sy = Math.sin(an).toFloat(); line(0.5f + cx * 0.28f, 0.5f + sy * 0.28f, 0.5f + cx * 0.38f, 0.5f + sy * 0.38f) }
            }
            IC_TABLE -> { for (i in 0..3) { val y = 0.22f + i * 0.19f; drawCircle(c, 0.04f * m, p(0.18f, y)); line(0.32f, y, 0.86f - i * 0.1f, y) } }
            IC_INPUT -> {
                // wejście: ekran z wtyczką wchodzącą od lewej
                drawRoundRect(c, p(0.3f, 0.2f), Size(0.56f * m, 0.46f * m), CornerRadius(0.06f * m), style = st)
                line(0.48f, 0.82f, 0.68f, 0.82f); line(0.58f, 0.66f, 0.58f, 0.82f)
                line(0.08f, 0.43f, 0.46f, 0.43f); line(0.34f, 0.31f, 0.46f, 0.43f); line(0.34f, 0.55f, 0.46f, 0.43f)
            }
            IC_MOBILE -> { for (i in 0..3) line(0.2f + i * 0.2f, 0.84f, 0.2f + i * 0.2f, 0.66f - i * 0.16f) }
            SystemShortcuts.WIFI, SystemShortcuts.BLUETOOTH, SystemShortcuts.SOUND, SystemShortcuts.DISPLAY, SystemShortcuts.STORAGE,
            SystemShortcuts.DATE, SystemShortcuts.LANGUAGE, SystemShortcuts.ACCESS -> SystemShortcuts.draw(this, key, c)
            else -> ModernIcons.draw(this, key, c)
        }
    }

    /** Ikona kafelka funkcji ([X25Action] / [ModernIcons]) – skrót dla sekcji treści. */
    val IC_SETTINGS get() = X25Action.SETTINGS
}
