package pl.iptv.tv.update

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import pl.iptv.tv.IptvApp
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import java.io.File
import java.io.IOException
import java.net.URI

/**
 * Aktualizacja aplikacji: z adresu (JSON/APK), z pliku lub odebrana z telefonu.
 * Przed instalacją: ta sama nazwa pakietu, ten sam podpis, wyższa wersja.
 *
 * (7.40) Gdy aplikacja jest na ekranie, cały proces prowadzi [UpdateActivity] (pobieranie z postępem → sprawdzenie → instalacja
 * z postępem), a stan trzyma [state] – niezależnie od ekranu. Po podmianie pakietu aplikacja wraca na ekran, z którego ruszyła
 * aktualizacja ([UpdateResume]). Bez ekranu (aplikacja w tle) – dawna cicha ścieżka ([handleIncoming]).
 */
object Updater {
    data class Info(val versionCode: Long, val versionName: String, val apkUrl: String, val notes: String)

    /** Etapy aktualizacji z ekranem postępu. */
    enum class Stage { IDLE, CHECKING, DOWNLOADING, VERIFYING, NEED_PERMISSION, INSTALLING, CONFIRM, UP_TO_DATE, FAILED, DONE }

    /** [progress] 0…1 albo −1 (nieokreślony); [version] – instalowana wersja (gdy znana). */
    data class State(val stage: Stage = Stage.IDLE, val progress: Float = -1f, val message: String = "", val version: String = "", val notes: String = "")

    /** Źródło aktualizacji: adres z ustawień, znana już nowsza wersja albo gotowy plik. */
    sealed class Source {
        object Url : Source()
        class Known(val info: Info) : Source()
        class Apk(val file: File) : Source()
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> get() = _state
    private var job: Job? = null
    private var lastSource: Source? = null
    private var permission: CompletableDeferred<Unit>? = null
    private var sessionId = -1
    /** Okno potwierdzenia systemu (Android < 12 albo pierwsza aktualizacja) – do ponownego pokazania z ekranu postępu. */
    @Volatile var confirmIntent: Intent? = null; private set
    @Volatile private var pendingAuto: Info? = null

    /** Ekran postępu włączony (Robolectric – wył.: testy sprawdzają cichą ścieżkę; [uiForTest] włącza). */
    var uiForTest: Boolean? = null
    val uiEnabled: Boolean get() = uiForTest ?: (Build.FINGERPRINT != "robolectric")
    /** Opóźnienie automatycznego sprawdzenia po starcie (zimny start bez dodatkowej pracy w tle). */
    const val AUTO_DELAY_MS = 8_000L
    const val AUTO_EVERY_MS = 6 * 3_600_000L
    /** Brak wyniku instalacji po tym czasie (bez okna potwierdzenia) – komunikat zamiast wiecznego postępu. */
    const val INSTALL_TIMEOUT_MS = 4 * 60_000L
    const val BUSY = "Aktualizacja już trwa"

    val busy: Boolean get() = job?.isActive == true

    fun currentCode(c: Context): Long = PackageInfoCompat.getLongVersionCode(c.packageManager.getPackageInfo(c.packageName, 0))
    fun currentName(c: Context): String = c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?"

    fun canInstall(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    /** Serwer GitHub czasem chwilowo odpowiada błędem 5xx (np. 504) – ponowienia, potem obejście przez API GitHub. */
    private val GH = Regex("^https?://[^/]+/([^/]+)/([^/]+)/releases/(?:latest/download|download/[^/]+)/([^/?]+)")
    var retryDelaysMs = listOf(2_000L, 5_000L)

    /** Pobieranie pliku aktualizacji: bez limitu czasu całego żądania (duży plik na wolnym łączu), długi odczyt. */
    private val bulkHttp by lazy { Repository.http.newBuilder().readTimeout(90, java.util.concurrent.TimeUnit.SECONDS).build() }

    private class Cancelled : RuntimeException()

    /** Żądanie z ponowieniami (błędy sieci i 5xx; 4xx – od razu błąd), na końcu obejście przez API GitHub. */
    private fun <T> request(url: String, http: okhttp3.OkHttpClient = Repository.http, read: (Response) -> T): T {
        var last: Exception? = null
        for (attempt in 0..retryDelaysMs.size) {
            try {
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (r.isSuccessful) return read(r)
                    if (r.code < 500) throw IOException("HTTP ${r.code}")       // 4xx – ponawianie nic nie da
                    last = IOException("HTTP ${r.code}")
                }
            } catch (e: IOException) { if (e.message?.startsWith("HTTP 4") == true) throw e; last = e }
            if (attempt < retryDelaysMs.size) Thread.sleep(retryDelaysMs[attempt])
        }
        // obejście: plik z najnowszego wydania przez API (inny serwer niż strona github.com)
        GH.find(url)?.let { m ->
            try { return viaApi(http, m.groupValues[1], m.groupValues[2], m.groupValues[3], read) } catch (e: Cancelled) { throw e } catch (_: Exception) {}
        }
        throw IOException("Serwer aktualizacji chwilowo nie odpowiada (${last?.message}). Spróbuj ponownie za kilka minut.")
    }

    fun fetch(url: String): ByteArray = request(url) { it.body!!.bytes() }

    var apiBase = "https://api.github.com"

    private fun <T> viaApi(http: okhttp3.OkHttpClient, owner: String, repo: String, name: String, read: (Response) -> T): T {
        val rel = Repository.http.newCall(Request.Builder().url("$apiBase/repos/$owner/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("API HTTP ${r.code}"); JSONObject(r.body!!.string())
        }
        val assets = rel.getJSONArray("assets")
        val a = (0 until assets.length()).map { assets.getJSONObject(it) }.first { it.optString("name") == name }
        return http.newCall(Request.Builder().url(a.getString("url")).header("Accept", "application/octet-stream").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("API HTTP ${r.code}"); read(r)
        }
    }

    /**
     * Pobranie do pliku strumieniowo (bez trzymania ~100 MB w pamięci), z postępem (pobrane, całość albo −1) i przerwaniem
     * ([alive] = false). Przerwane w połowie połączenie – ponowienie od początku.
     */
    fun fetchTo(url: String, out: File, alive: () -> Boolean = { true }, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        request(url, bulkHttp) { r ->
            val body = r.body!!
            val total = body.contentLength()
            var done = 0L
            var shown = 0L
            onProgress(0, total)
            out.outputStream().use { o ->
                body.byteStream().use { i ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (!alive()) throw Cancelled()
                        val n = i.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        // postęp najwyżej co ~1 % / 512 KB – bez zalewania głównego wątku
                        if (done - shown >= (if (total > 0) total / 100 else 512 * 1024L).coerceAtLeast(64 * 1024L)) { shown = done; onProgress(done, total) }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("Pobrano niepełny plik ($done z $total bajtów)")
            onProgress(done, if (total > 0) total else done)
        }
    }

    /**
     * Manifest: {"versionCode":15,"versionName":"2.4","apk":"IptvTv.apk","notes":"…"}; adres .apk = bez manifestu.
     * (7.40) Opcjonalne "apks": {"arm64-v8a":"…","armeabi-v7a":"…"} – mniejszy plik dla architektury urządzenia ([abis]);
     * bez pasującego wpisu – plik uniwersalny z "apk".
     */
    fun parseManifest(base: String, body: String, abis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()): Info {
        val o = JSONObject(body)
        val universal = o.optString("apk").ifBlank { o.optString("url") }
        // tylko główna architektura urządzenia: plik dla drugiej (np. 32-bit na urządzeniu 64-bit) zmieniłby tryb pracy aplikacji
        val forAbi = o.optJSONObject("apks")?.let { m -> abis.firstOrNull()?.let { m.optString(it) } }.orEmpty()
        val apk = forAbi.ifBlank { universal }
        require(apk.isNotBlank()) { "Manifest bez adresu pliku apk" }
        return Info(o.optLong("versionCode"), o.optString("versionName"), if (apk.startsWith("http")) apk else URI(base).resolve(apk).toString(), o.optString("notes"))
    }

    /** Sprawdza adres aktualizacji; null = brak nowszej wersji. Poza wątkiem głównym. */
    suspend fun check(c: Context, url: String = Prefs.updateUrl.trim()): Info? = withContext(Dispatchers.IO) {
        require(url.isNotBlank()) { "Brak adresu aktualizacji" }
        Prefs.updateLastCheck = System.currentTimeMillis()
        if (url.substringBefore('?').endsWith(".apk", true)) return@withContext Info(-1, "", url, "")
        val body = String(fetch(url))
        parseManifest(url, body).takeIf { it.versionCode > currentCode(c) }
    }

    suspend fun download(c: Context, url: String, onProgress: (Long, Long) -> Unit = { _, _ -> }): File = withContext(Dispatchers.IO) {
        val f = File(c.cacheDir, "update.apk")
        val ctx = coroutineContext
        try { fetchTo(url, f, { ctx.isActive }, onProgress) } catch (_: Cancelled) { f.delete(); throw kotlinx.coroutines.CancellationException("Anulowano") }
        f
    }

    /** Odciski SHA-256 certyfikatów (bieżące i z historii rotacji klucza). */
    @Suppress("DEPRECATION")
    @SuppressLint("PackageManagerGetSignatures")
    private fun signatures(pi: PackageInfo?): Set<String> {
        if (pi == null) return emptySet()
        val sigs = ArrayList<android.content.pm.Signature>()
        if (Build.VERSION.SDK_INT >= 28) pi.signingInfo?.let { si ->
            (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)?.let { sigs += it }
        }
        pi.signatures?.let { sigs += it }
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return sigs.map { md.digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("PackageManagerGetSignatures")
    private fun archiveSignatures(pm: PackageManager, path: String): Set<String> {
        // część urządzeń (zwłaszcza Android TV) nie zwraca podpisu pliku przy jednej z flag – próbujemy obu
        val flags = if (Build.VERSION.SDK_INT >= 28) listOf(PackageManager.GET_SIGNING_CERTIFICATES, PackageManager.GET_SIGNATURES) else listOf(PackageManager.GET_SIGNATURES)
        for (f in flags) {
            val pi = runCatching { pm.getPackageArchiveInfo(path, f) }.getOrNull() ?: continue
            pi.applicationInfo?.let { it.sourceDir = path; it.publicSourceDir = path }
            signatures(pi).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptySet()
    }

    @Suppress("DEPRECATION")
    private val sigFlag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    /** Zwraca opis błędu lub null, gdy plik jest poprawną nowszą wersją tej aplikacji. */
    fun verify(c: Context, f: File): String? {
        val pm = c.packageManager
        val pi = pm.getPackageArchiveInfo(f.path, 0) ?: return "To nie jest poprawny plik APK"
        if (pi.packageName != c.packageName) return "To inna aplikacja (${pi.packageName})"
        val mine = signatures(pm.getPackageInfo(c.packageName, sigFlag))
        val theirs = archiveSignatures(pm, f.path)
        // podpis pliku nieczytelny na tym urządzeniu: sprawdzi go system przy instalacji (inny podpis zostanie odrzucony)
        if (mine.isNotEmpty() && theirs.isNotEmpty() && mine.intersect(theirs).isEmpty()) return SIG_MISMATCH
        if (PackageInfoCompat.getLongVersionCode(pi) <= currentCode(c)) return "To nie jest nowsza wersja (${pi.versionName})"
        return null
    }

    const val SIG_MISMATCH = "Zainstalowana aplikacja ma inny podpis niż aktualizacja (pochodzi z innej kompilacji). " +
        "Zrób kopię zapasową ustawień (Funkcje → Kopia zapasowa), odinstaluj aplikację i zainstaluj nowy plik ręcznie – kolejne aktualizacje będą już automatyczne."

    /**
     * Instalacja przez PackageInstaller (Android 12+: bez pytania, gdy to możliwe). Kopiowanie do sesji zgłasza postęp
     * systemowi (`setStagingProgress`) – ekran postępu czyta go razem z postępem samej instalacji ([watchSession]).
     */
    fun install(c: Context, f: File) {
        markInstalling(c)
        val pi = c.packageManager.packageInstaller
        // porzucone sesje wcześniejszych, przerwanych prób – zwolnienie miejsca (APK ~100 MB każda)
        runCatching { pi.mySessions.forEach { s -> runCatching { pi.abandonSession(s.sessionId) } } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            runCatching { setSize(f.length()) }
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        sessionId = id
        main.post { watchSession(c.applicationContext, id) }
        pi.openSession(id).use { s ->
            val total = f.length().coerceAtLeast(1)
            s.openWrite("update.apk", 0, f.length()).use { o ->
                f.inputStream().use { i ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        val n = i.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        runCatching { s.setStagingProgress(done.toFloat() / total) }
                    }
                }
                s.fsync(o)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, InstallReceiver::class.java), flags).intentSender)
        }
    }

    private var sessionCallback: PackageInstaller.SessionCallback? = null

    /** Postęp sesji instalacji (kopiowanie + instalacja przez system) → [state]. */
    private fun watchSession(app: Context, id: Int) {
        val pi = app.packageManager.packageInstaller
        sessionCallback?.let { runCatching { pi.unregisterSessionCallback(it) } }
        val cb = object : PackageInstaller.SessionCallback() {
            override fun onCreated(sessionId: Int) {}
            override fun onBadgingChanged(sessionId: Int) {}
            override fun onActiveChanged(sessionId: Int, active: Boolean) {}
            override fun onProgressChanged(sessionId: Int, progress: Float) {
                if (sessionId != id) return
                val s = _state.value
                if (s.stage == Stage.INSTALLING && progress > s.progress) _state.value = s.copy(progress = progress.coerceIn(0f, 1f))
            }
            override fun onFinished(sessionId: Int, success: Boolean) {
                if (sessionId != id) return
                runCatching { pi.unregisterSessionCallback(this) }; if (sessionCallback === this) sessionCallback = null
            }
        }
        sessionCallback = cb
        runCatching { pi.registerSessionCallback(cb, main) }
    }

    private fun toast(c: Context, s: String) = main.post { pl.iptv.tv.ui.I18n.makeToast(c.applicationContext, s, Toast.LENGTH_LONG).show() }

    // ---------- (7.40) aktualizacja z ekranem postępu ----------

    private fun set(stage: Stage, progress: Float = -1f, message: String = "", version: String = _state.value.version, notes: String = _state.value.notes) {
        _state.value = State(stage, progress, message, version, notes)
    }

    private fun fail(message: String) { UpdateResume.disarm(); set(Stage.FAILED, message = message) }

    /**
     * Rozpoczyna aktualizację z ekranem postępu. false – ekranu nie da się pokazać (aplikacja w tle, testy) i nic nie ruszyło.
     * Zapamiętuje ekran na wierzchu – po instalacji aplikacja wraca na niego sama.
     */
    fun begin(c: Context, src: Source): Boolean {
        if (!uiEnabled) return false
        val top = IptvApp.topActivity
        if (busy) { showScreen(top ?: c); return true }
        if (!IptvApp.isForeground && c !is Activity) return false
        if (top !is UpdateActivity) UpdateResume.capture(top ?: (c as? Activity))
        lastSource = src
        confirmIntent = null
        _state.value = State(Stage.CHECKING)
        val app = c.applicationContext
        job = scope.launch { run(app, src) }
        showScreen(top ?: c)
        return true
    }

    /** Ponowienie po błędzie (to samo źródło). */
    fun retry(c: Context) { val s = lastSource ?: Source.Url; job?.cancel(); job = null; _state.value = State(); begin(c, s) }

    /** Rezygnacja (WSTECZ / „Zamknij”): przerwane pobieranie, porzucona sesja, brak powrotu po aktualizacji. */
    fun cancel(c: Context) {
        job?.cancel(); job = null
        permission = null; confirmIntent = null
        UpdateResume.disarm()
        if (sessionId >= 0) { runCatching { c.packageManager.packageInstaller.abandonSession(sessionId) }; sessionId = -1 }
        _state.value = State()
    }

    /** Zgoda na instalowanie nadana (powrót z ustawień systemu) – aktualizacja idzie dalej sama. */
    fun permissionGranted() { permission?.complete(Unit) }

    private fun showScreen(c: Context) {
        runCatching { c.startActivity(Intent(c, UpdateActivity::class.java).apply { if (c !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
    }

    private suspend fun run(c: Context, src: Source) {
        try {
            val file = when (src) {
                is Source.Apk -> src.file
                else -> {
                    val info = (src as? Source.Known)?.info ?: check(c)
                    if (info == null) { set(Stage.UP_TO_DATE, message = "Masz najnowszą wersję (${currentName(c)})"); return }
                    set(Stage.DOWNLOADING, 0f, version = info.versionName, notes = info.notes)
                    download(c, info.apkUrl) { done, total ->
                        main.post { if (_state.value.stage == Stage.DOWNLOADING) _state.value = _state.value.copy(progress = if (total > 0) done.toFloat() / total else -1f,
                            message = sizeText(done, total)) }
                    }
                }
            }
            set(Stage.VERIFYING)
            val (error, name) = withContext(Dispatchers.IO) {
                verify(c, file) to runCatching { c.packageManager.getPackageArchiveInfo(file.path, 0)?.versionName }.getOrNull().orEmpty()
            }
            if (error != null) { fail(error); return }
            if (_state.value.version.isBlank() && name.isNotBlank()) _state.value = _state.value.copy(version = name)
            if (!canInstall(c)) {
                set(Stage.NEED_PERMISSION)
                permission = CompletableDeferred<Unit>().also { it.await() }
                permission = null
            }
            UpdateResume.arm(c)
            set(Stage.INSTALLING, 0f)
            withContext(Dispatchers.IO) { install(c, file) }
            // dalej: wynik z systemu (InstallReceiver) albo – przy powodzeniu – koniec procesu; brak jednego i drugiego = komunikat
            kotlinx.coroutines.delay(INSTALL_TIMEOUT_MS)
            if (_state.value.stage == Stage.INSTALLING) fail("Instalacja nie zakończyła się. Spróbuj ponownie albo zainstaluj plik ręcznie.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** „12,4 z 98,7 MB” (albo samo pobrane, gdy serwer nie podał rozmiaru). */
    fun sizeText(done: Long, total: Long): String {
        fun mb(b: Long) = String.format(java.util.Locale("pl"), "%.1f", b / 1_048_576.0)
        return if (total > 0) "${mb(done)} z ${mb(total)} MB" else "${mb(done)} MB"
    }

    /** Wynik instalacji z systemu ([InstallReceiver]). */
    fun onInstallResult(c: Context, status: Int, message: String, confirm: Intent?) {
        val screen = _state.value.stage == Stage.INSTALLING || _state.value.stage == Stage.CONFIRM
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                confirm ?: return
                if (screen) { confirmIntent = confirm; set(Stage.CONFIRM); showConfirm(c) }
                else runCatching { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                val text = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Instalacja anulowana"
                    PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> SIG_MISMATCH
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Za mało wolnego miejsca na urządzeniu"
                    else -> message.ifBlank { "Instalacja nieudana" }
                }
                sessionId = -1
                if (screen) { job?.cancel(); job = null; fail(text) }
                else { UpdateResume.disarm(); toast(c, "Aktualizacja nieudana: $text") }
            }
        }
    }

    /** Systemowe okno potwierdzenia nad ekranem postępu (bez wychodzenia z aplikacji). */
    fun showConfirm(c: Context) {
        val i = confirmIntent ?: return
        val from: Context = IptvApp.topActivity ?: c
        runCatching { from.startActivity(Intent(i).apply { if (from !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
    }

    /** Plik odebrany z telefonu / pobrany: sprawdź i zainstaluj. Zwraca (sukces, komunikat). */
    fun handleIncoming(c: Context, f: File): Pair<Boolean, String> {
        if (busy) return false to BUSY
        // aplikacja na ekranie: pełny proces z postępem i powrotem na ten sam ekran
        if (begin(c, Source.Apk(f))) return true to "Aktualizacja wysłana – trwa instalacja na urządzeniu"
        verify(c, f)?.let { toast(c, "Aktualizacja odrzucona: $it"); return false to it }
        if (!canInstall(c)) {
            val m = "Brak zgody na instalowanie aktualizacji – nadaj ją w Ustawienia → Aktualizacja"
            toast(c, m); return false to m
        }
        toast(c, "Instalowanie aktualizacji…")
        Thread({ runCatching { install(c, f) }.onFailure { toast(c, "Błąd instalacji: ${it.message}") } }, "UpdateInstall").start()
        return true to "Aktualizacja wysłana – trwa instalacja na urządzeniu"
    }

    /** Pełny proces: sprawdź → pobierz → zainstaluj. */
    suspend fun updateFromUrl(c: Context): String {
        if (busy) return BUSY
        if (withContext(Dispatchers.Main) { begin(c, Source.Url) }) return "Aktualizacja uruchomiona na urządzeniu"
        val info = check(c) ?: return "Masz najnowszą wersję (${currentName(c)})"
        val f = download(c, info.apkUrl)
        val (ok, msg) = handleIncoming(c, f)
        return if (ok) "Aktualizacja do ${info.versionName.ifBlank { "nowej wersji" }}…" else msg
    }

    /** Czy teraz nie wolno przerywać pracy aplikacji automatyczną aktualizacją (trwa nagrywanie albo przesyłanie na telewizor). */
    private fun autoBlocked(): Boolean =
        runCatching { pl.iptv.tv.data.Recordings.all().any { it.state == pl.iptv.tv.data.RecJob.RECORDING } }.getOrDefault(false) ||
            runCatching { pl.iptv.tv.ui.CastHub.casting }.getOrDefault(false)

    private var autoScheduled = false

    /**
     * Automatyczne sprawdzenie (co 6 godzin; przy starcie i przy każdym powrocie aplikacji na ekran). (7.40) Dopiero
     * [AUTO_DELAY_MS] po starcie – zimny start i akcja startowa bez dodatkowej pracy sieci; znaleziona wersja instaluje się
     * z ekranem postępu, gdy aplikacja jest widoczna (w tle – czeka na powrót na ekran).
     */
    fun autoCheck(c: Context) {
        if (!Prefs.updateAuto || Prefs.updateUrl.isBlank() || autoScheduled || busy) return
        if (System.currentTimeMillis() - Prefs.updateLastCheck < AUTO_EVERY_MS) return
        val app = c.applicationContext
        autoScheduled = true
        main.postDelayed({
            Thread({
                val info = runCatching { kotlinx.coroutines.runBlocking { check(app) } }.getOrNull()
                main.post {
                    autoScheduled = false
                    if (info != null && info.versionCode > 0) offer(app, info)
                }
            }, "UpdateCheck").apply { priority = Thread.MIN_PRIORITY }.start()
        }, if (uiEnabled) AUTO_DELAY_MS else 0L)
    }

    private fun offer(app: Context, info: Info) {
        if (!uiEnabled) {
            // bez ekranu postępu (testy): dawna cicha ścieżka
            Thread({ runCatching { kotlinx.coroutines.runBlocking { download(app, info.apkUrl) } }.getOrNull()?.let { handleIncoming(app, it) } }, "UpdateDownload").start()
            return
        }
        if (autoBlocked() || !IptvApp.isForeground || !begin(app, Source.Known(info))) pendingAuto = info
    }

    /** Aplikacja wróciła na ekran: odłożona automatyczna aktualizacja albo kolejne sprawdzenie (aplikacja działająca całymi dniami). */
    fun onForeground(a: Activity) {
        if (a is UpdateActivity) { main.removeCallbacks(raiseDone); return }
        if (uiEnabled) { loadDone(a); if (_state.value.stage == Stage.DONE) { main.removeCallbacks(raiseDone); main.postDelayed(raiseDone, DONE_DELAY_MS); return } }
        val info = pendingAuto
        if (info != null) { if (!autoBlocked() && !busy) { pendingAuto = null; begin(a, Source.Known(info)) } }
        else if (uiEnabled) autoCheck(a)
    }

    // ---------------- (po 7.45) krok 4 „Co nowego” po instalacji, sprawdzenie zaraz po ekranie zgody ----------------

    const val POINTS_MAX = 7
    const val POINT_CHARS = 170
    /** Ekran „Co nowego” pokazywany po tylu ms spokoju od pokazania ekranu aplikacji (powrót na ekran sprzed aktualizacji trwa). */
    const val DONE_DELAY_MS = 1_500L
    const val DONE_MAX_AGE_MS = 24 * 3_600_000L
    private val VERSION_PREFIX = Regex("^(Player|Wersja|D-iptv Player)?\\s*v?\\d+(\\.\\d+)*\\s*[:–-]\\s*", RegexOption.IGNORE_CASE)
    @Volatile private var doneLoaded = false
    /** Pokazania ekranu „Co nowego” (testy). */
    var doneShows = 0; private set
    var firstRunChecks = 0; private set

    private val POINT_SPLIT = Regex("[\\n;•]|\\.\\s+(?=\\p{Lu})")
    private val LANG_SPLIT = Regex("(?<=[.!)])\\s+/\\s+(?=\\p{Lu})")
    /** Opis dwujęzyczny „English. / Polski.” → część w języku interfejsu ([polish]); jeden język – bez zmian. */
    fun localized(notes: String, polish: Boolean = runCatching { Prefs.language == "pl" }.getOrDefault(true)): String {
        val halves = notes.split(LANG_SPLIT)
        return if (halves.size == 2) halves[if (polish) 1 else 0].trim() else notes
    }

    /** Opis zmian jako kilka czytelnych punktów (podział po wierszach / średnikach / punktorach; długi jeden akapit – po zdaniach). */
    fun points(notes: String, max: Int = POINTS_MAX): List<String> {
        fun clean(s: String) = s.trim().trimStart('-', '–', '*', ' ').trim().trimEnd('.', ',', ';').trim()
        val parts = localized(notes).replace(VERSION_PREFIX, "").split(POINT_SPLIT).map { clean(it) }.filter { it.length >= 3 }
        return parts.map { p -> p.replaceFirstChar { it.uppercase() } }.map { if (it.length > POINT_CHARS) it.take(POINT_CHARS - 1).trimEnd() + "…" else it }.take(max)
    }

    /** Tuż przed instalacją: z jakiej wersji i z jakim opisem zmian – nowa wersja pokaże po starcie krok 4. */
    private fun markInstalling(c: Context) = runCatching {
        val s = _state.value
        Prefs.updateDone = JSONObject().put("from", currentCode(c)).put("name", currentName(c)).put("notes", s.notes).put("at", System.currentTimeMillis()).toString()
    }

    /** Zapis sprzed instalacji → stan [Stage.DONE] (raz na proces); nieudana instalacja (ta sama wersja) i stary zapis – pomijane. */
    fun loadDone(c: Context, now: Long = System.currentTimeMillis()) {
        if (doneLoaded) return
        doneLoaded = true
        val raw = Prefs.updateDone; if (raw.isBlank()) return
        val o = runCatching { JSONObject(raw) }.getOrNull()
        if (o == null || now - o.optLong("at") > DONE_MAX_AGE_MS) { Prefs.updateDone = ""; return }
        if (currentCode(c) <= o.optLong("from") || busy) return
        _state.value = State(Stage.DONE, 1f, o.optString("name"), currentName(c), o.optString("notes"))
    }

    private val raiseDone = Runnable {
        val top = IptvApp.topActivity
        if (_state.value.stage == Stage.DONE && IptvApp.isForeground && top != null && top !is UpdateActivity) {
            doneShows++
            runCatching { top.startActivity(Intent(top, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
        }
    }

    /** „OK” na kroku 4: ekran aktualizacji zamknięty, opis zmian już się nie pokaże. */
    fun ack() { main.removeCallbacks(raiseDone); Prefs.updateDone = ""; if (_state.value.stage == Stage.DONE) _state.value = State() }

    /**
     * Pierwsze uruchomienie, zaraz po ekranie zgody: ciche sprawdzenie wersji; jest nowsza – zwykły ekran aktualizacji
     * (ten sam co z Ustawień), nie ma – nic się nie pokazuje.
     */
    fun firstRunCheck(a: Activity) {
        if (!uiEnabled || busy || Prefs.updateUrl.isBlank()) return
        firstRunChecks++
        val app = a.applicationContext
        scope.launch {
            val info = runCatching { check(app) }.getOrNull() ?: return@launch
            if (info.versionCode > 0 && !busy && IptvApp.isForeground) begin(IptvApp.topActivity ?: app, Source.Known(info))
        }
    }

    fun resetForTest() { main.removeCallbacks(raiseDone); doneLoaded = false; doneShows = 0; firstRunChecks = 0; job?.cancel(); job = null; _state.value = State(); pendingAuto = null; autoScheduled = false; uiForTest = null; confirmIntent = null; sessionId = -1 }
}

/** Wynik instalacji; prośba o potwierdzenie otwiera systemowe okno. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        Updater.onInstallResult(c, i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty(), confirm)
    }
}

/**
 * Po aktualizacji z ekranu postępu aplikacja uruchamia się ponownie i wraca na ekran, z którego ruszyła ([UpdateResume]).
 * Start bezpośredni; gdy system go wstrzyma (ograniczenia startu z tła), ten sam start zleca alarm „budzika”, a na końcu
 * zostaje powiadomienie. Aktualizacja wykonana poza aplikacją (np. z pliku w systemowym instalatorze) niczego nie otwiera.
 */
class UpdatedReceiver : BroadcastReceiver() {
    companion object {
        const val ALARM_MS = 2_500L
        const val NOTIFY_MS = 7_000L
        const val CHANNEL = "update"
        const val NOTIFICATION_ID = 7400
        private const val REQ = 960

        fun launchIntent(c: Context): Intent = Intent(c, pl.iptv.tv.ui.MainActivity::class.java)
            // bez CLEAR_TOP: spóźniony zapasowy start (alarm, powiadomienie) nie zamyka ekranu, na który aplikacja już wróciła
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(pl.iptv.tv.ui.MainActivity.EXTRA_AFTER_UPDATE, true)

        private fun pending(c: Context) = PendingIntent.getActivity(c, REQ, launchIntent(c), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /** Aplikacja jest już na ekranie – zapasowe sposoby powrotu niepotrzebne. */
        fun cancelFallbacks(c: Context) {
            runCatching { (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(c)) }
            runCatching { (c.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(NOTIFICATION_ID) }
        }
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        runCatching { Prefs.init(c) }
        if (runCatching { UpdateResume.pending(c) }.getOrNull() == null) return
        val app = c.applicationContext
        if (UpdateResume.claimLaunch()) runCatching { app.startActivity(launchIntent(app)) }
        // zapas 1: alarm „budzika” (system pozwala mu otworzyć ekran także wtedy, gdy start z tła jest wstrzymany)
        runCatching {
            val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                pending(app).let { am.setAlarmClock(AlarmManager.AlarmClockInfo(System.currentTimeMillis() + ALARM_MS, it), it) }
        }
        // zapas 2: powiadomienie „dotknij, aby wrócić” – tylko gdy po chwili aplikacji nadal nie ma na ekranie
        val result = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { if (!IptvApp.isForeground && UpdateResume.pending(app) != null) notifyReady(app) }
            runCatching { result.finish() }
        }, NOTIFY_MS)
    }

    private fun notifyReady(c: Context) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Aktualizacja", android.app.NotificationManager.IMPORTANCE_HIGH))
        val n = androidx.core.app.NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Aktualizacja zainstalowana")
            .setContentText("Dotknij, aby wrócić do aplikacji")
            .setAutoCancel(true).setContentIntent(pending(c))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH).build()
        nm.notify(NOTIFICATION_ID, n)
    }
}
