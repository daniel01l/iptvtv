package pl.iptv.tv.filemanager

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Rodzaj nośnika w lewym panelu eksploratora. */
enum class VolumeKind { INTERNAL, SHORTCUT, SD, USB, SAF }

/**
 * Nośnik albo skrót. [path] – ścieżka w systemie plików albo (rodzaj [VolumeKind.SAF]) adres dokumentu `content://`
 * drzewa udostępnionego przez Storage Access Framework. [total] / [free] w bajtach, -1 – nieznane (jeszcze liczone / SAF).
 */
data class StorageVolumeInfo(
    val id: String,
    val title: String,
    val kind: VolumeKind,
    val path: String,
    val total: Long = -1,
    val free: Long = -1,
    val removable: Boolean = false,
    /** Nośnik widoczny, ale bez dostępu przez system plików (Android 11+ bez „dostępu do wszystkich plików”). */
    val needsAccess: Boolean = false,
) {
    val used: Long get() = if (total > 0 && free >= 0) total - free else -1
    val usedFraction: Float get() = if (total > 0 && free >= 0) ((total - free).toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * (po 7.46) Eksplorator plików – etap 1: wykrywanie pamięci wewnętrznej, skrótów (Pobrane, Dokumenty, Filmy, Muzyka, Obrazy),
 * kart microSD, pendrive'ów / dysków USB OTG i folderów udostępnionych przez SAF.
 * - Lista w [volumes] (StateFlow); odświeżana przy podpięciu / odpięciu nośnika (odbiornik [register] / [unregister] –
 *   w Compose przez [rememberStorageVolumes], który zdejmuje odbiornik w `onDispose`).
 * - Wolne i całkowite miejsce (`StatFs`) liczone zawsze na [Dispatchers.IO] – lista pojawia się od razu z -1, potem uzupełniona.
 * - Uprawnienia: [hasFileAccess], [allFilesIntent] (Android 11+ `MANAGE_EXTERNAL_STORAGE`), [openTreeIntent] / [onTreeGranted]
 *   (SAF z `takePersistableUriPermission` – dla USB / SD bez pełnego dostępu).
 */
object StorageVolumeProvider {
    private const val TAG = "FmVolumes"

    private val _volumes = MutableStateFlow<List<StorageVolumeInfo>>(emptyList())
    val volumes: StateFlow<List<StorageVolumeInfo>> = _volumes

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var receiver: BroadcastReceiver? = null
    private var users = 0
    /** Odświeżenia listy (testy). */
    @Volatile var refreshes = 0; private set

    /** Skróty systemowe: katalog publiczny → nazwa. */
    val SHORTCUTS = listOf(
        Environment.DIRECTORY_DOWNLOADS to "Pobrane",
        Environment.DIRECTORY_DOCUMENTS to "Dokumenty",
        Environment.DIRECTORY_MOVIES to "Filmy",
        Environment.DIRECTORY_MUSIC to "Muzyka",
        Environment.DIRECTORY_PICTURES to "Obrazy",
    )

    // ---------------------------------------------------------------- odbiornik nośników

    /** Rejestruje odbiornik nośników (licznik użytkowników – kilka ekranów naraz) i odświeża listę. */
    @Synchronized
    fun register(c: Context) {
        val app = c.applicationContext
        users++
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, i: Intent) {
                    Log.i(TAG, "nośnik: ${i.action} ${i.data}")
                    refresh(ctx)
                }
            }
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT); addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addDataScheme("file")
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else app.registerReceiver(r, f)
                receiver = r
            }.onFailure { Log.w(TAG, "odbiornik nośników: $it") }
        }
        refresh(app)
    }

    /** Zdejmuje odbiornik, gdy żaden ekran go już nie potrzebuje. */
    @Synchronized
    fun unregister(c: Context) {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0) receiver?.let { r -> runCatching { c.applicationContext.unregisterReceiver(r) }; receiver = null }
    }

    /** Czy odbiornik jest zarejestrowany (testy). */
    val registered: Boolean get() = receiver != null

    /** Lista nośników na żywo w Compose – odbiornik rejestrowany przy wejściu i zdejmowany w `onDispose`. */
    @Composable
    fun rememberStorageVolumes(): State<List<StorageVolumeInfo>> {
        val c = LocalContext.current
        DisposableEffect(Unit) {
            register(c)
            onDispose { unregister(c) }
        }
        return volumes.collectAsState()
    }

    // ---------------------------------------------------------------- wykrywanie

    /** Przelicza listę nośników: najpierw szybko (bez StatFs), potem miejsce na każdym – wszystko na [Dispatchers.IO]. */
    fun refresh(c: Context) {
        val app = c.applicationContext
        job?.cancel()
        job = scope.launch {
            refreshes++
            val base = runCatching { detect(app) }.getOrElse { Log.w(TAG, "wykrywanie: $it"); emptyList() }
            _volumes.value = base
            _volumes.value = base.map { withSpace(it) }
        }
    }

    /** Wykrywa nośniki (bez liczenia miejsca). Wołać poza głównym wątkiem. */
    fun detect(c: Context): List<StorageVolumeInfo> {
        val out = ArrayList<StorageVolumeInfo>()
        val primary = Environment.getExternalStorageDirectory()
        out += StorageVolumeInfo("internal", "Pamięć wewnętrzna", VolumeKind.INTERNAL, primary.absolutePath)
        for ((dir, name) in SHORTCUTS) {
            val f = File(primary, dir)
            out += StorageVolumeInfo("sc:$dir", name, VolumeKind.SHORTCUT, f.absolutePath)
        }
        val seen = HashSet<String>().apply { add(primary.absolutePath) }
        val access = hasFileAccess(c)
        val sm = c.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        sm?.storageVolumes?.forEach { v ->
            if (v.isPrimary) return@forEach
            val st = v.state
            if (st != Environment.MEDIA_MOUNTED && st != Environment.MEDIA_MOUNTED_READ_ONLY) return@forEach
            val dir = volumeDir(v) ?: return@forEach
            if (!seen.add(dir.absolutePath)) return@forEach
            val desc = runCatching { v.getDescription(c) }.getOrNull().orEmpty()
            val usb = isUsb(desc, dir.absolutePath)
            val kind = if (usb) VolumeKind.USB else VolumeKind.SD
            val title = desc.ifBlank { if (usb) "Dysk USB" else "Karta pamięci" }
            out += StorageVolumeInfo("vol:${dir.name}", title, kind, dir.absolutePath, removable = v.isRemovable,
                needsAccess = !access || !dir.canRead())
        }
        // zapas – katalogi aplikacji na innych nośnikach (stare Androidy bez StorageVolume.directory)
        runCatching { c.getExternalFilesDirs(null) }.getOrNull()?.filterNotNull()?.forEach { f ->
            val root = rootOf(f) ?: return@forEach
            if (!seen.add(root.absolutePath)) return@forEach
            val usb = isUsb("", root.absolutePath)
            out += StorageVolumeInfo("vol:${root.name}", if (usb) "Dysk USB" else "Karta pamięci",
                if (usb) VolumeKind.USB else VolumeKind.SD, root.absolutePath, removable = true, needsAccess = !access || !root.canRead())
        }
        // foldery udostępnione przez SAF
        runCatching { c.contentResolver.persistedUriPermissions }.getOrNull()?.forEach { p ->
            val tree = p.uri
            if (!DocumentsContract.isTreeUri(tree)) return@forEach
            val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return@forEach
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            out += StorageVolumeInfo("saf:$tree", safTitle(docId), VolumeKind.SAF, doc.toString(), removable = true)
        }
        return out
    }

    private fun volumeDir(v: android.os.storage.StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= 30) v.directory?.let { return it }
        // Android 8–10: ukryta metoda getPath()
        return runCatching { (v.javaClass.getMethod("getPath").invoke(v) as? String)?.let { File(it) } }.getOrNull()
            ?: v.uuid?.let { File("/storage/$it") }?.takeIf { it.exists() }
    }

    /** `/storage/XXXX-XXXX/Android/data/pakiet/files` → `/storage/XXXX-XXXX`. */
    internal fun rootOf(f: File): File? {
        val p = f.absolutePath
        val i = p.indexOf("/Android/")
        return if (i > 0) File(p.substring(0, i)) else null
    }

    internal fun isUsb(desc: String, path: String): Boolean {
        val d = desc.lowercase()
        return "usb" in d || "pendrive" in d || "otg" in d || "/usb" in path.lowercase() || "udisk" in path.lowercase()
    }

    private fun safTitle(docId: String): String {
        val (vol, rel) = docId.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val v = if (vol == "primary") "Pamięć wewnętrzna" else "Nośnik $vol"
        return if (rel.isBlank()) "$v (dostęp systemowy)" else "${rel.substringAfterLast('/')} ($v)"
    }

    /** Uzupełnia miejsce na nośniku (StatFs / zapytanie dostawcy). Wołać na [Dispatchers.IO]. */
    fun withSpace(v: StorageVolumeInfo): StorageVolumeInfo {
        if (v.kind == VolumeKind.SAF) return v
        val root = if (v.kind == VolumeKind.SHORTCUT) Environment.getExternalStorageDirectory().absolutePath else v.path
        return runCatching {
            val s = StatFs(root)
            v.copy(total = s.totalBytes, free = s.availableBytes)
        }.getOrElse { v }
    }

    // ---------------------------------------------------------------- uprawnienia

    /** Czy aplikacja ma dostęp do plików przez system plików (Android 11+: „dostęp do wszystkich plików”). */
    fun hasFileAccess(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        else c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Uprawnienia, o które trzeba poprosić w czasie działania (Android 8–10). */
    val RUNTIME_PERMISSIONS = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    /** Kolejne ekrany ustawień „Dostęp do wszystkich plików” (od najdokładniejszego) – na części TV nie istnieją. */
    fun allFilesIntents(c: Context): List<Intent> {
        val pkg = Uri.parse("package:" + c.packageName)
        val out = ArrayList<Intent>()
        if (Build.VERSION.SDK_INT >= 30) {
            out += Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)
            out += Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }
        out += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        return out
    }

    /** Otwiera pierwszy istniejący ekran zgody; false – żaden nie istnieje. */
    fun openAllFilesSettings(c: Context): Boolean {
        for (i in allFilesIntents(c)) {
            if (runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)) return true
        }
        return false
    }

    /** Polecenie nadania dostępu przez lokalne debugowanie (TV bez ekranu zgody). */
    fun adbGrantCommands(c: Context): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 30) add("appops set ${c.packageName} MANAGE_EXTERNAL_STORAGE allow")
        add("pm grant ${c.packageName} android.permission.READ_EXTERNAL_STORAGE")
        if (Build.VERSION.SDK_INT < 30) add("pm grant ${c.packageName} android.permission.WRITE_EXTERNAL_STORAGE")
    }

    /** Wybór folderu / nośnika przez Storage Access Framework (zapas dla USB / SD). */
    fun openTreeIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)

    /** Zapamiętuje trwały dostęp do drzewa z wyniku [openTreeIntent]; zwraca adres korzenia (content://) albo null. */
    fun onTreeGranted(c: Context, tree: Uri?): String? {
        if (tree == null) return null
        return runCatching {
            c.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            refresh(c)
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)).toString()
        }.onFailure { Log.w(TAG, "SAF: $it") }.getOrNull()
    }

    /** Zwalnia dostęp do drzewa SAF. */
    fun releaseTree(c: Context, v: StorageVolumeInfo) {
        if (v.kind != VolumeKind.SAF) return
        val tree = Uri.parse(v.id.removePrefix("saf:"))
        runCatching { c.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        refresh(c)
    }

    /** Nośnik, na którym leży [path] (najdłuższy pasujący korzeń; skróty pomijane). */
    fun volumeOf(path: String): StorageVolumeInfo? =
        _volumes.value.filter { it.kind != VolumeKind.SHORTCUT && (path == it.path || path.startsWith(it.path.trimEnd('/') + "/") ||
            (it.kind == VolumeKind.SAF && FsPath.isDoc(path) && FsPath.sameTree(path, it.path))) }
            .maxByOrNull { it.path.length }

    /** Testy: ustawia listę bez wykrywania. */
    internal fun setForTest(list: List<StorageVolumeInfo>) { _volumes.value = list }
}
