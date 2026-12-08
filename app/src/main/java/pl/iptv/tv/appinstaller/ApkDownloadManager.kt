package pl.iptv.tv.appinstaller

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import pl.iptv.tv.filemanager.NaturalOrder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

/**
 * (po 7.46) Szybki instalator – etap 1: pobieranie pakietów.
 * - Strumieniowo na Dispatchers.IO (bufor [BUFFER] 64 KB) do `cacheDir/`[DIR] (`<id>.part` → `<id>.apk` / `.apks`), postęp w [states]
 *   (procent, MB/s) co [EMIT_MS]; SHA-256 liczone w locie i porównywane z [CatalogAppItem.expectedSha256] albo z plikiem `.sha256`
 *   obok pliku na serwerze (VLC); niezgodność = plik usunięty.
 * - Adres najnowszej wersji z „przepisu” ([ApkSourceResolver]); przed pobraniem sprawdzane wolne miejsce.
 * - Po pobraniu od razu [TvPackageInstaller.install] (rodzaj pliku z zawartości ZIP: pojedynczy APK albo paczka podzielona).
 * - Instalacja wykryta przez [InstalledAppsTracker] → [onPackageAdded] usuwa plik (oszczędność miejsca); pliki starsze niż
 *   [STALE_MS] usuwa [cleanStale].
 */
object ApkDownloadManager {
    private const val TAG = "ApkDownload"
    const val DIR = "apk_downloads"
    const val BUFFER = 64 * 1024
    const val EMIT_MS = 300L
    const val STALE_MS = 24 * 3_600_000L
    /** Zapas miejsca ponad rozmiar pliku (paczka jest jeszcze kopiowana do sesji instalatora). */
    const val RESERVE_BYTES = 64L * 1024 * 1024

    /** [READY] – plik pobrany, instalator zamknięty bez instalacji (np. „Anuluj” w oknie systemu): „Zainstaluj” bez ponownego pobierania. */
    enum class Phase { RESOLVING, DOWNLOADING, VERIFYING, INSTALLING, READY, FAILED }

    data class DownloadState(val id: String, val pkg: String, val phase: Phase, val done: Long = 0, val total: Long = -1,
                             val bytesPerSec: Long = 0, val file: String? = null, val error: String? = null,
                             /** Nazwa pozycji spoza katalogu (własny APK). */ val label: String = "",
                             /** Pakiet odczytany z pobranego pliku (gdy różni się od katalogowego). */ val realPkg: String = "") {
        val percent: Int get() = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1
        val active: Boolean get() = phase == Phase.RESOLVING || phase == Phase.DOWNLOADING || phase == Phase.VERIFYING
        val speedText: String get() = String.format(java.util.Locale("pl"), "%.1f MB/s", bytesPerSec / 1_048_576.0)
        val sizeText: String get() {
            fun mb(b: Long) = String.format(java.util.Locale("pl"), "%.1f", b / 1_048_576.0)
            return if (total > 0) "${mb(done)} z ${mb(total)} MB" else "${mb(done)} MB"
        }
    }

    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    @Volatile private var appCtx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    /** Pakiet → pobrany plik (do usunięcia po instalacji). */
    private val files = HashMap<String, File>()
    /** Testy: bez automatycznej instalacji po pobraniu. */
    internal var autoInstall = true
    internal var http: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).build()

    fun dir(c: Context) = File(c.cacheDir, DIR).apply { mkdirs() }

    private fun update(id: String, f: (DownloadState?) -> DownloadState?) {
        synchronized(_states) {
            val m = _states.value.toMutableMap()
            val n = f(m[id]); if (n == null) m.remove(id) else m[id] = n
            _states.value = m
        }
    }

    fun stateOf(id: String) = _states.value[id]
    fun dismiss(id: String) = update(id) { null }

    /** Pobranie i instalacja pozycji katalogu (adres z [CatalogAppItem.downloadUrl]). */
    fun start(c: Context, item: CatalogAppItem) { startUrl(c, item.id, item.packageName, item.downloadUrl ?: return, item.expectedSha256, item.name) }

    /** Pobranie z dowolnego adresu (własny APK – „z adresu / kodu QR”); [pkg] może być pusty. */
    @Synchronized
    fun startUrl(c: Context, id: String, pkg: String, recipe: String, sha256: String? = null, label: String = "") {
        if (jobs[id]?.isActive == true) return
        val app = c.applicationContext
        appCtx = app
        update(id) { DownloadState(id, pkg, Phase.RESOLVING, label = label) }
        jobs[id] = scope.launch {
            val part = File(dir(app), "$id.part")
            try {
                val res = ApkSourceResolver.resolve(recipe, http)
                val f = download(app, id, pkg, res.url, part, (sha256 ?: res.sha256)?.lowercase())
                onDownloaded(app, id, pkg, f)
            } catch (e: CancellationException) {
                part.delete(); throw e
            } catch (e: Throwable) {
                part.delete()
                Log.w(TAG, "$id: $e")
                update(id) { it?.copy(phase = Phase.FAILED, error = e.message ?: "Błąd pobierania") }
            } finally {
                synchronized(this@ApkDownloadManager) { jobs.remove(id) }
            }
        }
    }

    /** Przerwanie pobierania: plik częściowy usunięty, kafelek wraca do „Pobierz i zainstaluj”. */
    @Synchronized
    fun cancel(id: String) {
        jobs.remove(id)?.cancel()
        appCtx?.let { File(dir(it), "$id.part").delete() }
        update(id) { null }
    }

    private suspend fun download(c: Context, id: String, pkg: String, url: String, part: File, sha: String?): File {
        val req = Request.Builder().url(url).header("User-Agent", "D-iptv Player").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Serwer odpowiedział: HTTP ${r.code}")
            val body = r.body ?: throw IllegalStateException("Pusta odpowiedź serwera")
            val total = body.contentLength()
            val free = runCatching { StatFs(c.cacheDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            if (total > 0 && free in 1 until total + RESERVE_BYTES) throw IllegalStateException("Za mało wolnego miejsca (potrzeba ${total / 1_048_576 + 64} MB)")
            update(id) { it?.copy(phase = Phase.DOWNLOADING, done = 0, total = total) }
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(BUFFER)
            var done = 0L; var lastDone = 0L; var lastT = System.nanoTime()
            part.outputStream().use { out ->
                body.byteStream().use { inp ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        val now = System.nanoTime()
                        if ((now - lastT) / 1_000_000 >= EMIT_MS) {
                            val bps = (done - lastDone) * 1_000_000_000 / (now - lastT).coerceAtLeast(1)
                            lastDone = done; lastT = now
                            val d = done
                            update(id) { it?.copy(phase = Phase.DOWNLOADING, done = d, total = total, bytesPerSec = bps) }
                        }
                    }
                }
                runCatching { out.fd.sync() }
            }
            if (total > 0 && done != total) throw IllegalStateException("Pobieranie przerwane (${done} z ${total} B)")
            update(id) { it?.copy(phase = Phase.VERIFYING, done = done, total = if (total > 0) total else done) }
            if (sha != null) {
                val got = md.digest().joinToString("") { "%02x".format(it) }
                if (got != sha) throw IllegalStateException("Suma kontrolna SHA-256 się nie zgadza – plik uszkodzony albo podmieniony")
            }
            val kind = packageKind(part) ?: throw IllegalStateException("Pobrany plik nie jest pakietem aplikacji Android")
            val dst = File(part.parentFile, id + if (kind == Kind.SPLIT) ".apks" else ".apk")
            dst.delete()
            if (!part.renameTo(dst)) throw IllegalStateException("Nie można zapisać pliku")
            return dst
        }
    }

    enum class Kind { APK, SPLIT }

    /** Rodzaj pakietu z zawartości ZIP: AndroidManifest.xml w korzeniu – APK; pliki `.apk` w środku – paczka podzielona. */
    fun packageKind(f: File): Kind? = runCatching {
        ZipFile(f).use { z ->
            var apks = 0
            for (e in z.entries()) {
                if (e.name == "AndroidManifest.xml") return@use Kind.APK
                if (!e.isDirectory && e.name.endsWith(".apk", true)) apks++
            }
            if (apks > 0) Kind.SPLIT else null
        }
    }.getOrNull()

    /** Nazwa pakietu z samego pliku APK (katalog może mieć nieaktualną – np. SmartTube zmienił pakiet). */
    /** Testy: Robolectric na Windows trzyma plik otwarty po odczycie (blokada usuwania). */
    internal var readArchive = true
    fun archivePackage(c: Context, f: File): String? = if (!readArchive) null else runCatching {
        @Suppress("DEPRECATION") c.packageManager.getPackageArchiveInfo(f.absolutePath, 0)?.packageName
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun onDownloaded(c: Context, id: String, catalogPkg: String, f: File) {
        val real = if (packageKind(f) == Kind.APK) archivePackage(c, f) else null
        if (real != null && catalogPkg.isNotEmpty() && real != catalogPkg) Log.w(TAG, "$id: pakiet w pliku $real, w katalogu $catalogPkg")
        synchronized(files) { if (catalogPkg.isNotEmpty()) files[catalogPkg] = f; if (real != null) files[real] = f }
        if (real != null) update(id) { it?.copy(realPkg = real) }
        update(id) { (it ?: DownloadState(id, catalogPkg, Phase.INSTALLING)).copy(phase = Phase.INSTALLING, file = f.absolutePath) }
        if (!autoInstall) return
        main.post { TvPackageInstaller.installFile(c, id, real ?: catalogPkg, f) }
    }

    /** Gotowy plik z zewnątrz (wysłany z telefonu) – od razu do instalacji. */
    fun addLocal(c: Context, id: String, label: String, f: File) {
        val pkg = if (packageKind(f) == Kind.APK) archivePackage(c, f).orEmpty() else ""
        if (pkg.isNotEmpty()) synchronized(files) { files[pkg] = f }
        update(id) { DownloadState(id, pkg, Phase.INSTALLING, f.length(), f.length(), file = f.absolutePath, label = label, realPkg = pkg) }
        if (autoInstall) main.post { TvPackageInstaller.installFile(c.applicationContext, id, pkg, f) }
    }

    /** Wynik instalatora: niepowodzenie / anulowanie – komunikat na kafelku (plik zostaje do ponowienia). */
    fun onInstallFailed(id: String, message: String) =
        update(id) { it?.copy(phase = Phase.FAILED, error = message) }

    /** Powrót z instalatora systemowego bez instalacji – plik czeka ([Phase.READY]); bez pliku – stan wyczyszczony. */
    fun onInstallerReturned(id: String) = update(id) { s ->
        if (s == null || s.phase != Phase.INSTALLING) s else if (s.file != null && File(s.file).isFile) s.copy(phase = Phase.READY) else null
    }

    /** Pakiet zainstalowany: plik z `cacheDir` usunięty, stan wyczyszczony. */
    fun onPackageAdded(c: Context, pkg: String) {
        val f = synchronized(files) { files.remove(pkg)?.also { d -> files.values.removeAll { it == d } } }
        f?.delete()
        _states.value.values.filter { it.pkg == pkg || it.realPkg == pkg }.forEach { s -> s.file?.let { File(it).delete() }; dismiss(s.id) }
    }

    /** Pliki porzucone (instalacja przerwana, aplikacja zamknięta) – starsze niż [STALE_MS]. */
    fun cleanStale(c: Context, now: Long = System.currentTimeMillis()) {
        val d = File(c.cacheDir, DIR)
        val busy = _states.value.values.mapNotNull { it.file }.toSet()
        d.listFiles()?.forEach { if (it.absolutePath !in busy && now - it.lastModified() > STALE_MS) it.delete() }
    }

    internal fun resetForTest() { synchronized(this) { jobs.values.forEach { it.cancel() }; jobs.clear() }; _states.value = emptyMap(); synchronized(files) { files.clear() }; autoInstall = true; readArchive = true }
}

/**
 * Adres pliku z „przepisu” (`downloadUrl` katalogu). Kilka wariantów rozdzielonych „ || ” – pierwszy, który da adres.
 * - zwykły adres http(s) – bez zmian;
 * - `github:właściciel/repo|wzorzec` – najnowsze wydanie (API GitHuba), plik pasujący do wzorca;
 * - `index:adres|wzorzec` albo `index:adres|wzorzecKatalogu/|wzorzecPliku` – lista plików serwera (np. Kodi, VLC), najnowsza wersja
 *   (kolejność naturalna); plik `<nazwa>.sha256` obok – suma kontrolna.
 * `{abi}` – kolejne architektury urządzenia (`Build.SUPPORTED_ABIS`); wariant wymieniający architekturę, której urządzenie nie ma, jest pomijany.
 */
object ApkSourceResolver {
    data class Resolved(val url: String, val sha256: String? = null)
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    internal var abisForTest: List<String>? = null
    internal var githubApi = "https://api.github.com"
    fun abis(): List<String> = abisForTest ?: Build.SUPPORTED_ABIS.toList()

    fun resolve(recipe: String, http: OkHttpClient): Resolved {
        var last: Throwable? = null
        for (raw in recipe.split(" || ").map { it.trim() }.filter { it.isNotEmpty() }) {
            val variants = if ("{abi}" in raw) abis().map { raw.replace("{abi}", it) } else listOf(raw)
            for (v in variants) {
                if ("{abi}" !in raw && KNOWN_ABIS.any { a -> a !in abis() && mentions(v, a) }) continue
                try { return resolveOne(v, http) } catch (e: Throwable) { last = e }
            }
        }
        throw IllegalStateException(last?.message ?: "Nie znaleziono pliku dla tego urządzenia")
    }

    private fun mentions(s: String, abi: String) = Regex("(?<![A-Za-z0-9_])" + Regex.escape(abi) + "(?![A-Za-z0-9_])").containsMatchIn(s)

    private fun get(http: OkHttpClient, url: String, accept: String? = null): String =
        http.newCall(Request.Builder().url(url).header("User-Agent", "D-iptv Player").apply { accept?.let { header("Accept", it) } }.build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}: $url")
            r.body?.string() ?: ""
        }

    private fun resolveOne(v: String, http: OkHttpClient): Resolved = when {
        v.startsWith("github:") -> {
            val (repo, pattern) = v.removePrefix("github:").split("|", limit = 2).let { it[0] to Regex(it.getOrElse(1) { "\\.apk$" }) }
            val j = JSONObject(get(http, "$githubApi/repos/$repo/releases/latest", "application/vnd.github+json"))
            val assets = j.optJSONArray("assets")
            var hit: String? = null
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (pattern.matches(a.optString("name"))) { hit = a.optString("browser_download_url"); break }
            }
            Resolved(hit?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException("Brak pliku w wydaniu $repo"))
        }
        v.startsWith("index:") -> {
            val parts = v.removePrefix("index:").split("|")
            var base = parts[0].let { if (it.endsWith("/")) it else "$it/" }
            for (dirPattern in parts.drop(1).dropLast(1)) {
                val d = newest(links(get(http, base)), Regex(dirPattern)) ?: throw IllegalStateException("Brak wersji na serwerze")
                base += d
            }
            val all = links(get(http, base))
            val file = newest(all, Regex(parts.last())) ?: throw IllegalStateException("Brak pliku dla tego urządzenia")
            val sha = if ("$file.sha256" in all) runCatching { get(http, base + file + ".sha256").trim().split(Regex("\\s+")).first().lowercase() }
                .getOrNull()?.takeIf { it.length == 64 } else null
            Resolved(base + file, sha)
        }
        v.startsWith("http://") || v.startsWith("https://") -> Resolved(v)
        else -> throw IllegalStateException("Nieznany adres: $v")
    }

    /** Odnośniki z listy katalogu serwera (`href="…"`), bez parametrów i ścieżek wyżej. */
    fun links(html: String): List<String> = Regex("href=\"([^\"?#]+)\"").findAll(html).map { it.groupValues[1] }
        .map { it.substringAfterLast('/', it).let { n -> if (it.endsWith("/")) it.trimEnd('/').substringAfterLast('/') + "/" else n } }
        .filter { it.isNotEmpty() && it != "../" && it != "./" }.distinct().toList()

    fun newest(names: List<String>, pattern: Regex): String? = names.filter { pattern.matches(it) }.maxWithOrNull(NaturalOrder)
}
