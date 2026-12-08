package pl.iptv.tv.filemanager

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * (po 7.46) Eksplorator plików – etap 3: instalacja pakietu APK z dysku.
 * - Instalator systemowy przez `FileProvider` (`content://…fileprovider/…` + `FLAG_GRANT_READ_URI_PERMISSION`); dokument SAF – jego adres.
 * - Android 8–14: bez zgody „Instalowanie nieznanych aplikacji” (`REQUEST_INSTALL_PACKAGES`, `canRequestPackageInstalls`) najpierw ekran
 *   tej zgody dla aplikacji ([Result.NEED_PERMISSION]) – po powrocie eksplorator ponawia instalację ([pending]).
 */
object ApkInstallerHelper {
    enum class Result { STARTED, NEED_PERMISSION, NO_INSTALLER, BAD_FILE }

    /** APK czekający na zgodę – instalowany po powrocie z ustawień. */
    var pending: String? = null; private set
    /** Ostatnia intencja (testy). */
    var lastIntent: Intent? = null; private set

    fun authority(c: Context) = c.packageName + ".fileprovider"

    fun canInstall(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) runCatching { c.packageManager.canRequestPackageInstalls() }.getOrDefault(false) else true

    /** Uri pliku do przekazania instalatorowi (null – nie da się udostępnić). */
    fun uriFor(c: Context, path: String): Uri? =
        if (FsPath.isDoc(path)) Uri.parse(path)
        else runCatching { FileProvider.getUriForFile(c, authority(c), File(path)) }.getOrNull()

    fun installIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun install(a: Activity, path: String): Result {
        if (!FsPath.isDoc(path) && !File(path).isFile) return Result.BAD_FILE
        if (!canInstall(a)) {
            pending = path
            val pkg = Uri.parse("package:" + a.packageName)
            val ok = runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg)) }.isSuccess ||
                runCatching { a.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }.isSuccess
            return if (ok) Result.NEED_PERMISSION else { pending = null; Result.NO_INSTALLER }
        }
        pending = null
        val u = uriFor(a, path) ?: return Result.BAD_FILE
        val i = installIntent(u)
        lastIntent = i
        return try { a.startActivity(i); Result.STARTED } catch (e: ActivityNotFoundException) { Result.NO_INSTALLER }
    }

    /** Po powrocie z ustawień zgody: zgoda jest → instalacja czekającego pliku. */
    fun resumePending(a: Activity): Result? {
        val p = pending ?: return null
        if (!canInstall(a)) { pending = null; return null }
        return install(a, p)
    }

    fun message(r: Result): String = when (r) {
        Result.STARTED -> "Otwieram instalator…"
        Result.NEED_PERMISSION -> "Zezwól na instalowanie aplikacji z tego źródła i wróć – instalacja ruszy sama"
        Result.NO_INSTALLER -> "Ten system nie ma instalatora pakietów dostępnego dla aplikacji"
        Result.BAD_FILE -> "Nie można odczytać pliku APK"
    }

    internal fun resetForTest() { pending = null; lastIntent = null }
}
