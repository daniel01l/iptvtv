package pl.iptv.tv.appinstaller

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import pl.iptv.tv.IptvApp
import pl.iptv.tv.ui.I18n
import java.io.File
import java.util.zip.ZipFile

/**
 * (po 7.46) Szybki instalator – etap 1: instalacja.
 * - [PLAY_STORE][InstallType.PLAY_STORE] – karta aplikacji w Sklepie Play (`market://details?id=`), bez Sklepu – strona Play
 *   w przeglądarce systemu, a bez niej we wbudowanej przeglądarce; pozycja z [CatalogAppItem.downloadUrl] na urządzeniu bez
 *   Sklepu Play idzie ścieżką bezpośrednią.
 * - Pojedynczy APK – instalator systemowy przez `FileProvider` (`FLAG_GRANT_READ_URI_PERMISSION`); bez zgody „Instalowanie
 *   nieznanych aplikacji” najpierw ekran tej zgody, a po powrocie ([resumePending] z `onResume`) instalacja rusza sama.
 * - Paczka podzielona (`.apks` / `.xapk`: `base.apk` + `split_config.*.apk`) – `PackageInstaller.Session`: każdy plik `.apk` z ZIP
 *   strumieniem prosto do sesji (bez wypakowywania na dysk i do RAM), podziały innej architektury pominięte; wynik – [AppInstallReceiver].
 */
object TvPackageInstaller {
    private const val TAG = "TvInstaller"
    const val PLAY_PACKAGE = "com.android.vending"
    private const val BUFFER = 64 * 1024
    private val KNOWN_ABIS = listOf("arm64_v8a", "armeabi_v7a", "x86_64", "x86")

    enum class Result { STARTED, NEED_PERMISSION, NO_INSTALLER, BAD_FILE }

    /** Czynność czekająca na zgodę instalowania (wykonywana po powrocie z ustawień). */
    private var pending: (() -> Unit)? = null
    /** Ostatnia intencja (testy). */
    var lastIntent: Intent? = null; private set
    /** Ostatnio zatwierdzone sesje (testy). */
    @Volatile var sessionsCommitted = 0; private set
    @Volatile var lastSessionFiles: List<String> = emptyList(); private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun hasPlayStore(c: Context): Boolean = runCatching { c.packageManager.getApplicationInfo(PLAY_PACKAGE, 0).enabled }.getOrDefault(false)

    fun canInstall(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) runCatching { c.packageManager.canRequestPackageInstalls() }.getOrDefault(false) else true

    /** Karta w Sklepie Play; false – nie udało się otworzyć niczego. */
    fun openPlayStore(a: Activity, pkg: String): Boolean {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (hasPlayStore(a) && start(a, Intent(market).setPackage(PLAY_PACKAGE))) return true
        if (start(a, market)) return true
        val web = "https://play.google.com/store/apps/details?id=$pkg"
        if (start(a, Intent(Intent.ACTION_VIEW, Uri.parse(web)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) return true
        return start(a, pl.iptv.tv.browser.BrowserActivity.intent(a, web))
    }

    private fun start(a: Context, i: Intent): Boolean {
        lastIntent = i
        return try { a.startActivity(i); true } catch (e: ActivityNotFoundException) { false } catch (e: SecurityException) { false }
    }

    /** Uruchomienie zainstalowanej aplikacji (Android TV – wejście launchera TV, potem zwykłe). */
    fun launch(a: Activity, pkg: String): Boolean {
        val pm = a.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return false
        return start(a, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun uninstall(a: Activity, pkg: String): Boolean =
        start(a, Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    fun appInfo(a: Activity, pkg: String): Boolean =
        start(a, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Ekran zgody „Instalowanie nieznanych aplikacji”; [then] – po powrocie ze zgodą. */
    fun requestPermission(a: Context, then: () -> Unit): Result {
        pending = then
        val pkgUri = Uri.parse("package:" + a.packageName)
        val ok = start(a, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) ||
            start(a, Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (!ok) pending = null
        return if (ok) Result.NEED_PERMISSION else Result.NO_INSTALLER
    }

    /** Po powrocie z ustawień: zgoda jest → czekająca instalacja. true – ruszyła. */
    fun resumePending(c: Context): Boolean {
        val p = pending ?: return false
        if (!canInstall(c)) { pending = null; return false }
        pending = null; p(); return true
    }

    fun hasPending() = pending != null

    /** Instalacja pobranego pliku (rodzaj z zawartości). Woła się na głównym wątku. */
    fun installFile(c: Context, id: String, pkg: String, f: File): Result {
        val ctx: Context = IptvApp.topActivity ?: c
        if (!f.isFile) { ApkDownloadManager.onInstallFailed(id, "Plik zniknął – pobierz ponownie"); return Result.BAD_FILE }
        if (!canInstall(ctx)) {
            toast(ctx, "Zezwól na instalowanie aplikacji z D-iptv Player i wróć – instalacja ruszy sama")
            return requestPermission(ctx) { installFile(c, id, pkg, f) }
        }
        return if (ApkDownloadManager.packageKind(f) == ApkDownloadManager.Kind.SPLIT) { installSplit(ctx, id, pkg, f); Result.STARTED }
        else installApk(ctx, id, f)
    }

    fun installApk(c: Context, id: String, f: File): Result {
        val uri = runCatching { FileProvider.getUriForFile(c, c.packageName + ".fileprovider", f) }.getOrNull()
            ?: return Result.BAD_FILE.also { ApkDownloadManager.onInstallFailed(id, "Nie można udostępnić pliku instalatorowi") }
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        return if (start(c, i)) Result.STARTED else Result.NO_INSTALLER.also { ApkDownloadManager.onInstallFailed(id, "Brak instalatora pakietów w systemie") }
    }

    /** Pliki paczki do zainstalowania: wszystkie `.apk` poza podziałami architektur, których urządzenie nie ma. */
    fun splitEntries(names: List<String>, abis: List<String> = ApkSourceResolver.abis()): List<String> {
        val apks = names.filter { it.endsWith(".apk", true) && !it.endsWith("/") }
        val dev = abis.map { it.replace('-', '_') }
        fun abiOf(n: String): String? { val b = n.substringAfterLast('/').lowercase(); return KNOWN_ABIS.firstOrNull { b.contains("config.$it.") || b.endsWith("config.$it.apk") } }
        val keep = apks.filter { n -> abiOf(n)?.let { it in dev } ?: true }
        // bez żadnego podziału z architekturą urządzenia (paczka tylko na inne) – i tak wszystkie: system zgłosi czytelny błąd
        val hasAbi = apks.any { abiOf(it) != null }
        return if (hasAbi && keep.none { abiOf(it) != null }) apks else keep
    }

    fun installSplit(c: Context, id: String, pkg: String, f: File) {
        val app = c.applicationContext
        scope.launch {
            try {
                ZipFile(f).use { z ->
                    val all = z.entries().toList()
                    val names = splitEntries(all.map { it.name })
                    if (names.isEmpty()) throw IllegalStateException("Paczka nie zawiera plików APK")
                    val pi = app.packageManager.packageInstaller
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        runCatching { setSize(names.sumOf { n -> all.first { it.name == n }.size.coerceAtLeast(0) }) }
                    }
                    val sid = pi.createSession(params)
                    try {
                        pi.openSession(sid).use { s ->
                            val buf = ByteArray(BUFFER)
                            names.forEachIndexed { idx, n ->
                                val e = z.getEntry(n)
                                s.openWrite("${idx}_" + n.substringAfterLast('/'), 0, e.size.takeIf { it > 0 } ?: -1).use { o ->
                                    z.getInputStream(e).use { inp -> while (true) { val r = inp.read(buf); if (r < 0) break; o.write(buf, 0, r) } }
                                    s.fsync(o)
                                }
                                runCatching { s.setStagingProgress((idx + 1f) / names.size) }
                            }
                            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                            val cb = Intent(app, AppInstallReceiver::class.java).putExtra(AppInstallReceiver.EXTRA_ID, id).putExtra(AppInstallReceiver.EXTRA_PKG, pkg)
                            lastSessionFiles = names
                            s.commit(PendingIntent.getBroadcast(app, sid, cb, flags).intentSender)
                            sessionsCommitted++
                        }
                    } catch (e: Throwable) { runCatching { pi.abandonSession(sid) }; throw e }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "paczka $id: $e")
                ApkDownloadManager.onInstallFailed(id, e.message ?: "Instalacja paczki nieudana")
            }
        }
    }

    /** Wynik sesji ([AppInstallReceiver]). */
    fun onSessionResult(c: Context, id: String, pkg: String, status: Int, message: String, confirm: Intent?) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> confirm?.let { start(IptvApp.topActivity ?: c, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS -> { toast(c, "Zainstalowano"); if (pkg.isNotEmpty()) ApkDownloadManager.onPackageAdded(c, pkg) else ApkDownloadManager.dismiss(id) }
            else -> ApkDownloadManager.onInstallFailed(id, when (status) {
                PackageInstaller.STATUS_FAILURE_ABORTED -> "Instalacja anulowana"
                PackageInstaller.STATUS_FAILURE_CONFLICT -> "Konflikt z zainstalowaną wersją (inny podpis) – odinstaluj ją najpierw"
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Aplikacja nie pasuje do tego urządzenia"
                PackageInstaller.STATUS_FAILURE_STORAGE -> "Za mało wolnego miejsca na urządzeniu"
                PackageInstaller.STATUS_FAILURE_BLOCKED -> "Instalacja zablokowana przez system"
                else -> message.ifBlank { "Instalacja nieudana" }
            })
        }
    }

    private fun toast(c: Context, t: String) = runCatching { I18n.makeToast(c, t, Toast.LENGTH_LONG).show() }

    internal fun resetForTest() { pending = null; lastIntent = null; sessionsCommitted = 0; lastSessionFiles = emptyList() }
}

/** Wynik sesji instalacji paczki podzielonej. */
class AppInstallReceiver : BroadcastReceiver() {
    companion object { const val EXTRA_ID = "id"; const val EXTRA_PKG = "pkg" }
    override fun onReceive(c: Context, i: Intent) {
        @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        TvPackageInstaller.onSessionResult(c, i.getStringExtra(EXTRA_ID).orEmpty(), i.getStringExtra(EXTRA_PKG).orEmpty(),
            i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE), i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty(), confirm)
    }
}
