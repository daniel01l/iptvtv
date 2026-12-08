package pl.iptv.tv.appinstaller

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * (po 7.46) Szybki instalator – etap 1: które aplikacje z katalogu są na urządzeniu.
 * - [installed] – pakiet → [Info] (wersja, czy da się uruchomić); liczone na Dispatchers.IO przez `PackageManager`.
 * - Na żywo: odbiornik `ACTION_PACKAGE_ADDED` / `REMOVED` / `REPLACED` (schemat „package”) zarejestrowany tylko, gdy ktoś słucha
 *   ([register] / [unregister] z licznikiem; Compose – [rememberInstalledApps] odpina w `onDispose`).
 * - Instalacja wykryta zdarzeniem → [ApkDownloadManager.onPackageAdded] (usunięcie pobranego pliku z `cacheDir`).
 */
object InstalledAppsTracker {
    private const val TAG = "AppTracker"

    data class Info(val versionCode: Long, val versionName: String, val launchable: Boolean)
    enum class Status { NOT_INSTALLED, INSTALLED, UPDATE }

    private val _installed = MutableStateFlow<Map<String, Info>>(emptyMap())
    val installed: StateFlow<Map<String, Info>> = _installed
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var receiver: BroadcastReceiver? = null
    private var users = 0
    private var app: Context? = null
    /** Zdarzenia pakietów (testy). */
    @Volatile var events = 0; private set

    fun statusOf(item: CatalogAppItem, map: Map<String, Info> = _installed.value): Status {
        val i = map[item.packageName] ?: return Status.NOT_INSTALLED
        val latest = item.latestVersionCode
        return if (latest != null && i.versionCode in 1 until latest) Status.UPDATE else Status.INSTALLED
    }

    fun info(c: Context, pkg: String): Info? {
        val pm = c.packageManager
        val pi = runCatching {
            @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0)) else pm.getPackageInfo(pkg, 0)
        }.getOrNull() ?: return null
        val vc = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        val launch = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
        return Info(vc, pi.versionName.orEmpty(), launch != null)
    }

    /** Pełne przeliczenie dla pakietów katalogu (w tle). */
    fun refresh(c: Context) {
        val ctx = c.applicationContext
        scope.launch {
            val out = HashMap<String, Info>()
            for (it in AppCatalogRepository.items.value) info(ctx, it.packageName)?.let { i -> out[it.packageName] = i }
            _installed.value = out
        }
    }

    /** Zmiana jednego pakietu (zdarzenie systemowe). */
    internal fun onPackageChanged(c: Context, pkg: String, added: Boolean) {
        events++
        val ctx = c.applicationContext
        scope.launch {
            // REMOVED przy aktualizacji (replacing) – pakiet nadal jest; stan zawsze z PackageManager
            val i = info(ctx, pkg)
            _installed.value = _installed.value.toMutableMap().apply { if (i != null) put(pkg, i) else remove(pkg) }
            if (i != null) ApkDownloadManager.onPackageAdded(ctx, pkg)
        }
    }

    @Synchronized fun register(c: Context) {
        users++
        refresh(c)
        if (receiver != null) return
        val ctx = c.applicationContext
        app = ctx
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                val pkg = i.data?.schemeSpecificPart ?: return
                onPackageChanged(context, pkg, i.action != Intent.ACTION_PACKAGE_REMOVED)
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else ctx.registerReceiver(r, f)
            receiver = r
        }.onFailure { Log.w(TAG, "odbiornik pakietów: $it") }
    }

    @Synchronized fun unregister() {
        users = (users - 1).coerceAtLeast(0)
        if (users > 0) return
        val r = receiver ?: return
        runCatching { app?.unregisterReceiver(r) }
        receiver = null; app = null
    }

    val registered: Boolean get() = receiver != null

    /** Compose: stan zainstalowanych z odbiornikiem na czas obecności na ekranie. */
    @Composable
    fun rememberInstalledApps(): State<Map<String, Info>> {
        val c = LocalContext.current
        DisposableEffect(Unit) { register(c); onDispose { unregister() } }
        return installed.collectAsState()
    }

    internal fun resetForTest() { _installed.value = emptyMap(); events = 0 }
}
