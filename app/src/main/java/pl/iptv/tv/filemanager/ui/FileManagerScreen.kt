package pl.iptv.tv.filemanager.ui

import pl.iptv.tv.ui.edgeFade
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.browser.BrowserPalette
import pl.iptv.tv.data.LocalAdb
import pl.iptv.tv.data.Playlists
import pl.iptv.tv.data.Repository
import pl.iptv.tv.filemanager.FileFormat
import pl.iptv.tv.filemanager.FileNode
import pl.iptv.tv.filemanager.FileRepository
import pl.iptv.tv.filemanager.FileTransferProgress
import pl.iptv.tv.filemanager.FileType
import pl.iptv.tv.filemanager.FsPath
import pl.iptv.tv.filemanager.SortMode
import pl.iptv.tv.filemanager.StorageVolumeInfo
import pl.iptv.tv.filemanager.StorageVolumeProvider
import pl.iptv.tv.filemanager.VolumeKind
import pl.iptv.tv.ui.BaseActivity
import pl.iptv.tv.ui.BasicText
import pl.iptv.tv.ui.RawText
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ui.MainActivity
import pl.iptv.tv.ui.TvResolution1080pProvider
import pl.iptv.tv.ui.theme.obsidianGlassBackdrop
import pl.iptv.tv.ui.theme.tvFocusScale
import java.io.File

/**
 * (po 7.46) Eksplorator plików – etap 2: ekran główny.
 * - Lewy panel: nośniki ([StorageVolumeProvider] – pamięć wewnętrzna, skróty, karty SD, dyski USB, foldery SAF) z paskiem zajętości.
 * - Prawy panel: klikalna ścieżka, przełącznik lista / siatka, sortowanie, filtr (wyszukiwanie rekurencyjne), nowy folder,
 *   „Wklej tutaj” (gdy schowek niepusty), pasek trybu wielokrotnego wyboru i pasek postępu operacji ([FileRepository.progress]).
 * - Listy `LazyColumn` / `LazyVerticalGrid` z kluczem `path`; fokus zapamiętywany dla każdego katalogu – WSTECZ wraca
 *   kursorem na folder, z którego wyszliśmy.
 * - Przytrzymanie OK albo MENU – menu kontekstowe ([FileActionMenuOverlay]).
 * Kolory i fokus – paleta motywu ([BrowserPalette]: Nowoczesny / Nowoczesny v2).
 */
class FileManagerActivity : BaseActivity(), pl.iptv.tv.filemanager.DiptvFileRouter.Host, pl.iptv.tv.filemanager.FilesRemote.Target {
    companion object {
        const val EXTRA_PATH = "path"
        private const val PREFS = "file_manager"
        private const val SEARCH_DEBOUNCE_MS = 350L
        private const val PROGRESS_HIDE_MS = 3500L
        fun intent(c: Context, path: String? = null): Intent =
            Intent(c, FileManagerActivity::class.java).apply { path?.let { putExtra(EXTRA_PATH, it) } }

        const val EXTRA_IMPORT = "import"
        /** (galeria z telefonu, etap 3) Pliki do zapisania w folderze wybranym przez użytkownika (pasek: „Zapisz tutaj”). */
        class ImportRequest(val label: String, val paths: List<String>)
        /** Prośba przekazywana obok intencji (długie listy ścieżek nie idą przez Binder). */
        @Volatile private var nextImport: ImportRequest? = null
        fun importIntent(c: Context, label: String, paths: List<String>, path: String? = null): Intent {
            nextImport = ImportRequest(label, paths)
            return intent(c, path).putExtra(EXTRA_IMPORT, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }

    /** Pliki czekające na wybór folderu docelowego („Zapisz tutaj”). */
    var pendingImport by mutableStateOf<ImportRequest?>(null); private set

    private fun takeImport(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_IMPORT, false) != true) return
        pendingImport = nextImport ?: return
        nextImport = null
        toast("Wybierz folder (pendrive / pamięć) i „Zapisz tutaj”")
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); takeImport(intent) }

    /** Kopia plików z [pendingImport] do bieżącego folderu (postęp na pasku eksploratora). */
    fun importHere() {
        val r = pendingImport ?: return
        val d = dir ?: return
        if (FileRepository.busy) return toast("Trwa inna operacja na plikach")
        lifecycleScope.launch {
            val nodes = r.paths.mapNotNull { FileRepository.node(it) }
            if (nodes.isEmpty()) { pendingImport = null; return@launch toast("Pliki sesji nie są już dostępne") }
            runCatching { FileRepository.copy(nodes, d, false) }.onSuccess { pendingImport = null }.onFailure { toast(it.message ?: "") }
        }
    }

    override val pausesLiveTv = true

    // ---- stan ekranu ----
    var dir by mutableStateOf<String?>(null); private set
    var root by mutableStateOf<StorageVolumeInfo?>(null); private set
    var entries by mutableStateOf<List<FileNode>>(emptyList()); private set
    private var loading by mutableStateOf(false)
    private var loadError by mutableStateOf<String?>(null)
    var sort by mutableStateOf(SortMode.NAME_ASC); private set
    var grid by mutableStateOf(false); private set
    private var showHidden by mutableStateOf(false)
    var filter by mutableStateOf(""); private set
    /** Pole filtra w trybie pisania – dopiero po OK (samo przejście kursorem nie otwiera klawiatury). */
    var filterEditing by mutableStateOf(false); private set
    var searchResults by mutableStateOf<List<FileNode>?>(null); private set
    private var searching by mutableStateOf(false)
    var clip by mutableStateOf<List<FileNode>>(emptyList()); private set
    var clipMove by mutableStateOf(false); private set
    var selectMode by mutableStateOf(false); private set
    var selected by mutableStateOf<Set<String>>(emptySet()); private set
    var overlay by mutableStateOf<FmOverlay?>(null); private set
    private var hasAccess by mutableStateOf(true)
    private var accessAsked = false

    /** Element, który ma dostać fokus („f:” plik, „v:” nośnik, „t:” przycisk, „c:” ścieżka). */
    var focusTarget by mutableStateOf<String?>(null); private set
    private var focusTick by mutableIntStateOf(0)
    /** Klucz elementu z fokusem (testy). */
    var focusedKey: String? = null; private set
    /** Próby przeniesienia fokusu i ostatni błąd (diagnostyka, testy). */
    var focusAttempts = 0; private set
    var focusErrors: String? = null; private set
    /** Ostatni plik z fokusem w bieżącym katalogu. */
    var lastFocused: String? = null; private set
    /** Katalog → plik z fokusem (powrót kursora po WSTECZ / ponownym wejściu). */
    val focusMemory = HashMap<String, String>()

    private val listState = LazyListState()
    private val gridState = LazyGridState()
    private var loadJob: Job? = null
    private var searchJob: Job? = null

    private val treePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val doc = StorageVolumeProvider.onTreeGranted(this, r.data?.data) ?: return@registerForActivityResult
        openVolume(StorageVolumeInfo("saf:new", FsPath.name(doc).ifBlank { "Udostępniony folder" }, VolumeKind.SAF, doc))
    }
    private val permRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { recheckAccess() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileRepository.init(this)
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        sort = runCatching { SortMode.valueOf(sp.getString("sort", null) ?: "") }.getOrDefault(SortMode.NAME_ASC)
        grid = sp.getBoolean("grid", false)
        showHidden = sp.getBoolean("hidden", false)
        setContentView(ComposeView(this).apply { setContent { TvResolution1080pProvider { Screen() } } })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() })
        hasAccess = StorageVolumeProvider.hasFileAccess(this)
        val start = intent.getStringExtra(EXTRA_PATH)
        val internal = StorageVolumeInfo("internal", "Pamięć wewnętrzna", VolumeKind.INTERNAL, Environment.getExternalStorageDirectory().absolutePath)
        if (start != null) { root = internal.takeIf { start.startsWith(it.path) } ?: StorageVolumeInfo("start", FsPath.name(start), VolumeKind.SHORTCUT, start); openDir(start) }
        else if (hasAccess) openVolume(internal)
        else { focusTarget = "v:internal"; askAccess() }
        takeImport(intent)
    }

    override fun onResume() {
        super.onResume()
        recheckAccess()
        pl.iptv.tv.filemanager.FilesRemote.attach(this)
        // (etap 3) powrót z ekranu zgody „Instalowanie nieznanych aplikacji” – czekający APK instaluje się sam
        pl.iptv.tv.filemanager.ApkInstallerHelper.resumePending(this)?.let { toast(pl.iptv.tv.filemanager.ApkInstallerHelper.message(it)) }
    }

    /** Element z kursorem w chwili utraty fokusu okna (okno systemowe, odtwarzacz, ustawienia). */
    private var restoreKey: String? = null

    /**
     * Compose po odzyskaniu fokusu okna stawia kursor na pierwszym elemencie ekranu – tu wraca on na element sprzed utraty
     * (albo na prośbę złożoną, zanim okno miało fokus: start ekranu, powrót z podglądu).
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { restoreKey = focusedKey; return }
        if (overlay != null || preview != null) return
        (focusTarget ?: wantedKey ?: restoreKey ?: lastFocused?.let { "f:$it" })?.let { focusOn(it) }
        restoreKey = null
    }

    override fun onDestroy() {
        pl.iptv.tv.filemanager.FilesRemote.detach(this)
        super.onDestroy()
    }

    private fun recheckAccess() {
        val now = StorageVolumeProvider.hasFileAccess(this)
        if (now != hasAccess) {
            hasAccess = now
            StorageVolumeProvider.refresh(this)
            if (now) { if (dir == null) openVolume(StorageVolumeInfo("internal", "Pamięć wewnętrzna", VolumeKind.INTERNAL,
                Environment.getExternalStorageDirectory().absolutePath)) else reload() }
        }
    }

    private fun savePrefs() = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
        .putString("sort", sort.name).putBoolean("grid", grid).putBoolean("hidden", showHidden).apply()

    private fun toast(t: String) = I18n.makeToast(this, t, Toast.LENGTH_SHORT).show()

    // ================================================================ nawigacja

    fun openVolume(v: StorageVolumeInfo) {
        if (v.needsAccess && !hasAccess) { askAccess(); return }
        root = v
        clearFilter()
        openDir(v.path)
    }

    /** Otwiera katalog; kursor na [focus] (domyślnie – zapamiętany element katalogu, inaczej pierwszy). */
    fun openDir(path: String, focus: String? = focusMemory[path]) {
        loadJob?.cancel()
        if (dir != path) { selectMode = false; selected = emptySet() }
        dir = path
        loading = true; loadError = null
        loadJob = lifecycleScope.launch {
            val list = runCatching { FileRepository.list(path, sort, showHidden) }
            loading = false
            list.onSuccess { entries = it }.onFailure { entries = emptyList(); loadError = it.message ?: "Nie można odczytać folderu" }
            if (!hasAccess && entries.isEmpty() && !FsPath.isDoc(path)) loadError = "Brak dostępu do plików – nadaj uprawnienie z lewego panelu"
            val shown = visible()
            val idx = shown.indexOfFirst { it.path == focus }.takeIf { it >= 0 } ?: 0
            if (grid) gridState.requestScrollToItem(idx) else listState.requestScrollToItem(idx)   // bez zawieszania (trwające przewijanie za fokusem nie blokuje wczytania)
            focusOn(shown.getOrNull(idx)?.let { "f:" + it.path } ?: "c:" + path)
        }
    }

    private fun reload(focus: String? = lastFocused) { dir?.let { openDir(it, focus) } }

    /** Katalog wyżej; false – jesteśmy w korzeniu nośnika / skrótu. */
    fun goUp(): Boolean {
        val d = dir ?: return false
        val r = root
        if (r != null && same(d, r.path)) return false
        val p = FsPath.parent(d) ?: return false
        clearFilter()
        openDir(p, focus = d)
        return true
    }

    private fun same(a: String, b: String) = a.trimEnd('/') == b.trimEnd('/')

    fun back() {
        when {
            overlay != null -> closeOverlay()
            preview != null -> closePreview()
            pendingExtract != null -> { pendingExtract = null; toast("Anulowano wypakowywanie") }
            pendingImport != null -> { pendingImport = null; toast("Anulowano zapisywanie") }
            filterEditing -> { filterEditing = false; focusOn("t:filter") }
            filter.isNotEmpty() -> { clearFilter(); focusOn(lastFocused?.let { "f:$it" } ?: "t:filter") }
            selectMode -> { selectMode = false; selected = emptySet() }
            goUp() -> {}
            focusedKey?.startsWith("v:") != true && root != null -> focusOn("v:" + root!!.id)
            else -> finish()
        }
    }

    /**
     * Element, na którym ma stać kursor, dopóki użytkownik nie naciśnie klawisza. Compose przy zmianie fokusu okna (start ekranu,
     * powrót z odtwarzacza / ustawień systemu) sam stawia kursor na pierwszym elemencie ekranu – wtedy kursor wraca tutaj.
     */
    private var wantedKey: String? = null

    fun focusOn(key: String) { wantedKey = key; focusTarget = key; focusTick++ }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) wantedKey = null
        // WSTECZ obsługiwany tutaj: w nakładce / podglądzie fokus jest uwięziony (wyjście = Cancel), a Compose
        // zużywał wtedy klawisz na próbę wyjścia fokusu – menu i podglądu nie dało się zamknąć pilotem
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK || event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) back()
            return true
        }
        // ◄ z listy plików – zawsze na otwarty nośnik (nie na ten, który akurat leży na tej samej wysokości)
        if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && !grid && overlay == null && preview == null &&
            focusedKey?.startsWith("f:") == true && root != null) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) focusOn("v:" + root!!.id)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean { wantedKey = null; return super.dispatchTouchEvent(ev) }

    private fun onFocused(key: String) {
        focusedKey = key
        wantedKey?.let { w -> if (w != key && overlay == null && preview == null) { focusTarget = w; focusTick++ } }
        if (key.startsWith("f:")) { val p = key.substring(2); lastFocused = p; dir?.let { focusMemory[it] = p } }
    }

    /** Elementy na ekranie: wyniki wyszukiwania albo zawartość katalogu (filtr lokalny od razu, rekurencyjny po chwili). */
    fun visible(): List<FileNode> {
        val f = filter.trim()
        if (f.isEmpty()) return entries
        return searchResults ?: entries.filter { it.name.contains(f, ignoreCase = true) }
    }

    fun setFilterText(t: String) {
        filter = t
        searchJob?.cancel(); searchResults = null
        val d = dir ?: return
        if (t.isBlank()) { searching = false; return }
        searchJob = lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            searching = true
            val acc = ArrayList<FileNode>()
            runCatching { FileRepository.search(d, t, showHidden = showHidden) }.onSuccess { acc += it }
            searchResults = acc.sortedWith(sort.comparator())
            searching = false
        }
    }

    private fun clearFilter() { searchJob?.cancel(); filter = ""; searchResults = null; searching = false }

    fun setSortMode(m: SortMode) {
        sort = m; savePrefs()
        entries = entries.sortedWith(m.comparator()); searchResults = searchResults?.sortedWith(m.comparator())
    }

    fun toggleView() { grid = !grid; savePrefs(); lastFocused?.let { focusOn("f:$it") } }

    // ================================================================ zaznaczanie

    fun toggleSelect(n: FileNode) {
        selected = if (n.path in selected) selected - n.path else selected + n.path
        if (!selectMode) selectMode = true
    }

    fun selectAll() { selectMode = true; selected = visible().mapTo(HashSet()) { it.path } }
    fun selectNone() { selected = emptySet() }
    private fun selectedNodes(): List<FileNode> = visible().filter { it.path in selected }

    // ================================================================ akcje

    fun click(n: FileNode) {
        when {
            selectMode -> toggleSelect(n)
            n.isDir -> { clearFilter(); openDir(n.path) }
            else -> openFile(n)
        }
    }

    private fun uriFor(n: FileNode): Uri? =
        if (n.isDoc) Uri.parse(n.path)
        else runCatching { FileProvider.getUriForFile(this, "$packageName.fileprovider", File(n.path)) }.getOrNull()

    private fun openExternal(n: FileNode, mime: String = n.mime ?: pl.iptv.tv.filemanager.FileTypes.mimeOf(n.name)) {
        val u = uriFor(n) ?: return toast("Nie można udostępnić tego pliku innej aplikacji")
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, I18n.ts("Otwórz za pomocą"))) }
        catch (e: ActivityNotFoundException) { toast("Brak aplikacji do otwarcia tego pliku") }
    }

    /** (etap 3) Otwarcie pliku – [pl.iptv.tv.filemanager.DiptvFileRouter] wg rozszerzenia. */
    fun openFile(n: FileNode): pl.iptv.tv.filemanager.DiptvFileRouter.Route = pl.iptv.tv.filemanager.DiptvFileRouter.open(this, n, visible())

    // ---------------------------------------------------------------- (etap 3) akcje routera

    /** Ostatnio uruchomiony odtwarzacz (testy). */
    var lastPlayIntent: Intent? = null; private set

    override fun choosePlaylistAction(n: FileNode) {
        overlay = FmOverlay.Actions(n.name, "Lista kanałów M3U", FmIcon.PLAYLIST, listOf(
            FmAction("add", "Dodaj jako nową listę w Live TV", FmIcon.PLAYLIST, "Rejestracja w menedżerze list i włączenie") { addPlaylist(n) },
            FmAction("edit", "Otwórz w edytorze tekstowym", FmIcon.TEXT) { previewText(n) },
            FmAction("ext", "Otwórz w innej aplikacji", FmIcon.OPEN) { openExternal(n) }))
    }

    override fun playMedia(items: List<FileNode>, index: Int, audio: Boolean) {
        val i = LocalPlayerActivity.intent(this, items.map { it.path }, index, audio)
        lastPlayIntent = i
        startActivity(i)
    }

    override fun installApk(n: FileNode) {
        toast(pl.iptv.tv.filemanager.ApkInstallerHelper.message(pl.iptv.tv.filemanager.ApkInstallerHelper.install(this, n.path)))
    }

    override fun chooseZipAction(n: FileNode) {
        overlay = FmOverlay.Actions(n.name, FileFormat.size(n.size) + "  •  archiwum ZIP", FmIcon.ARCHIVE, listOf(
            FmAction("list", "Podgląd zawartości", FmIcon.INFO) { showZipListing(n) },
            FmAction("here", "Wypakuj tutaj", FmIcon.UNZIP, "Do nowego folderu „${n.name.substringBeforeLast('.')}”") { unzip(n) },
            FmAction("pick", "Wypakuj do wybranego folderu…", FmIcon.FOLDER, "Przejdź do folderu i wybierz „Wypakuj tutaj”") {
                pendingExtract = n; toast("Przejdź do folderu docelowego i wybierz „Wypakuj tutaj”") },
            FmAction("ext", "Otwórz w innej aplikacji", FmIcon.OPEN) { openExternal(n) }))
    }

    private fun showZipListing(n: FileNode) {
        overlay = FmOverlay.Info(n.name) {
            val z = FileRepository.zipEntries(n, limit = 400)
            buildList {
                add("Zawartość" to "${z.total} elementów, ${FileFormat.size(z.bytes)} po rozpakowaniu")
                for (e in z.items) add((if (e.isDir) "📁 " else "") + e.name to if (e.isDir) "" else FileFormat.size(e.size))
                if (z.more) add("…" to "i ${z.total - z.items.size} kolejnych")
            }
        }
    }

    override fun previewImages(items: List<FileNode>, index: Int) { preview = FmPreview.Images(items, index) }

    override fun previewText(n: FileNode) { preview = FmPreview.Text(TextDoc(n)) }

    override fun openExternal(n: FileNode) = openExternal(n, n.mime ?: pl.iptv.tv.filemanager.FileTypes.mimeOf(n.name))

    /** Podgląd pełnoekranowy (obrazy / tekst); null – brak. */
    var preview by mutableStateOf<FmPreview?>(null); private set
    /** Archiwum czekające na wybór folderu docelowego („Wypakuj tutaj” na pasku). */
    var pendingExtract by mutableStateOf<FileNode?>(null); private set

    fun closePreview(force: Boolean = false) {
        val p = preview
        if (!force && p is FmPreview.Text && p.doc.dirty) {
            overlay = FmOverlay.Confirm("Zapisać zmiany?", "Plik „${p.doc.node.name}” został zmieniony.", "Zapisz", danger = false,
                onOk = { savePreview(close = true) }, extra = FmAction("discard", "Odrzuć zmiany", FmIcon.CLOSE) { closePreview(force = true) })
            return
        }
        val focus = when (p) { is FmPreview.Images -> p.items.getOrNull(p.index)?.path; is FmPreview.Text -> p.doc.node.path; null -> null }
        preview = null
        focus?.let { f -> if (visible().any { it.path == f }) focusOn("f:$f") else lastFocused?.let { focusOn("f:$it") } }
    }

    fun savePreview(close: Boolean = false) {
        val p = preview as? FmPreview.Text ?: return
        lifecycleScope.launch {
            runCatching { p.doc.save() }.onSuccess { toast("Zapisano"); reload(p.doc.node.path); if (close) closePreview(force = true) }
                .onFailure { toast("Nie można zapisać: ${it.message ?: ""}") }
        }
    }

    fun extractHere() {
        val z = pendingExtract ?: return
        val d = dir ?: return
        if (FileRepository.busy) return toast("Trwa inna operacja na plikach")
        pendingExtract = null
        FileRepository.unzip(z, d)
    }

    // ---------------------------------------------------------------- (etap 3) pliki z telefonu

    override val uploadDir: String? get() = dir
    /** Przesyłany plik (pasek postępu). */
    private var upload by mutableStateOf<Pair<String, Float>?>(null)

    override fun onUploaded(path: String) {
        upload = null
        toast("Odebrano z telefonu: " + FsPath.name(path))
        if (FsPath.parent(path)?.let { same(it, dir ?: "") } == true) reload(path)
    }

    override fun onUploadProgress(name: String, done: Long, total: Long) {
        upload = name to (if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else -1f)
    }

    /** Nośniki ruchome podpięte w tej sesji (testy). */
    val mounted = ArrayList<String>()

    internal fun onVolumesChanged(vols: List<StorageVolumeInfo>, known: HashSet<String>) {
        val removable = vols.filter { it.kind == VolumeKind.USB || it.kind == VolumeKind.SD }
        val ids = removable.mapTo(HashSet()) { it.id }
        if (known.isNotEmpty() || ids.isNotEmpty()) {
            val first = known.isEmpty() && !knownInit
            for (v in removable) if (v.id !in known && !first) { mounted += v.id; toast("Podłączono: ${v.title}") }
            val gone = known - ids
            val r = root
            if (r != null && r.id in gone) {
                toast("Odłączono nośnik: ${r.title}")
                openVolume(StorageVolumeInfo("internal", "Pamięć wewnętrzna", VolumeKind.INTERNAL, Environment.getExternalStorageDirectory().absolutePath))
                focusOn("v:internal")
            }
        }
        knownInit = true
        known.clear(); known.addAll(ids)
    }
    private var knownInit = false

    fun showPhoneUpload() {
        val ok = pl.iptv.tv.remote.RemoteServer.start(this)
        val base = pl.iptv.tv.remote.RemoteServer.pageUrl("/files")
        if (!ok || base == null) return toast("Brak sieci lokalnej – kod QR niedostępny")
        val pin = pl.iptv.tv.remote.RemoteServer.ensurePin()
        val url = "$base#pin=$pin"
        overlay = FmOverlay.Qr("Wyślij plik z telefonu", url, "Zeskanuj telefonem (ta sama sieć Wi-Fi). Pliki trafią do folderu: " +
            (crumbs().lastOrNull()?.first ?: "") + "\n$base\nPIN: $pin", pl.iptv.tv.ui.QrCode.bitmap(url, 480))
    }

    private fun addPlaylist(n: FileNode) {
        toast("Wczytywanie listy kanałów…")
        lifecycleScope.launch {
            try {
                val info = Playlists.add(n.name.substringBeforeLast('.'), n.path)
                Repository.switchPlaylist(info.id)
                startActivity(Intent(this@FileManagerActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            } catch (e: Throwable) { toast("Nie udało się wczytać listy: ${e.message ?: ""}") }
        }
    }

    fun showMenu(n: FileNode?) {
        if (selectMode && selected.isNotEmpty()) { showSelectionMenu(); return }
        if (n == null) return
        val items = ArrayList<FmAction>()
        items += FmAction("open", if (n.isDir) "Otwórz folder" else "Otwórz", FmIcon.OPEN) { selectMode = false; selected = emptySet(); click(n) }
        items += FmAction("select", "Zaznacz wiele", FmIcon.SELECT, "Tryb wielokrotnego wyboru") { selectMode = true; selected = setOf(n.path) }
        items += FmAction("copy", "Kopiuj", FmIcon.COPY) { toClip(listOf(n), move = false) }
        items += FmAction("cut", "Wytnij", FmIcon.CUT) { toClip(listOf(n), move = true) }
        items += FmAction("rename", "Zmień nazwę", FmIcon.RENAME) { askRename(n) }
        items += FmAction("delete", "Usuń", FmIcon.DELETE, danger = true) { askDelete(listOf(n)) }
        if (n.ext == "zip") items += FmAction("unzip", "Rozpakuj ZIP", FmIcon.UNZIP, "Do nowego folderu obok") { unzip(n) }
        else items += FmAction("zip", "Spakuj do ZIP", FmIcon.ZIP) { askZip(listOf(n)) }
        if (!n.isDir) items += FmAction("ext", "Otwórz w innej aplikacji", FmIcon.OPEN) { openExternal(n) }
        items += FmAction("props", "Właściwości", FmIcon.INFO) { showProps(n) }
        overlay = FmOverlay.Actions(n.name, if (n.isDir) "Folder" else FileFormat.size(n.size) + " • " + FileFormat.date(n.modified), FmIcon.of(n.type), items)
    }

    fun showSelectionMenu() {
        val nodes = selectedNodes()
        val items = ArrayList<FmAction>()
        items += FmAction("all", "Zaznacz wszystko", FmIcon.SELECT) { selectAll() }
        items += FmAction("none", "Odznacz wszystko", FmIcon.CLOSE) { selectNone() }
        if (nodes.isNotEmpty()) {
            items += FmAction("copy", "Kopiuj zaznaczone", FmIcon.COPY) { toClip(nodes, move = false) }
            items += FmAction("cut", "Wytnij zaznaczone", FmIcon.CUT) { toClip(nodes, move = true) }
            items += FmAction("zip", "Spakuj zaznaczone do ZIP", FmIcon.ZIP) { askZip(nodes) }
            items += FmAction("delete", "Usuń zaznaczone", FmIcon.DELETE, danger = true) { askDelete(nodes) }
        }
        items += FmAction("end", "Zakończ zaznaczanie", FmIcon.CHECK) { selectMode = false; selected = emptySet() }
        overlay = FmOverlay.Actions(pl.iptv.tv.ui.I18n.ts("Zaznaczono: ${nodes.size}"), "Tryb wielokrotnego wyboru", FmIcon.SELECT, items)
    }

    fun closeOverlay() {
        overlay = null
        focusOn(lastFocused?.let { "f:$it" } ?: focusedKey ?: "t:view")
    }

    private fun toClip(nodes: List<FileNode>, move: Boolean) {
        clip = nodes; clipMove = move
        selectMode = false; selected = emptySet()
        toast((if (move) "Wycięto" else "Skopiowano") + ": ${nodes.size} – przejdź do folderu docelowego i wybierz „Wklej tutaj”")
    }

    fun paste() {
        val d = dir ?: return
        if (clip.isEmpty()) return
        if (FileRepository.busy) return toast("Trwa inna operacja na plikach")
        runCatching { FileRepository.copy(clip, d, clipMove) }.onFailure { return toast(it.message ?: "") }
        if (clipMove) clip = emptyList()
    }

    private fun askRename(n: FileNode) {
        overlay = FmOverlay.Input("Zmień nazwę", n.name, "Zmień", selectUntilDot = !n.isDir) { name ->
            lifecycleScope.launch {
                runCatching { FileRepository.rename(n, name) }.onSuccess { reload(it) }.onFailure { toast(it.message ?: "Nie można zmienić nazwy") }
            }
        }
    }

    fun askNewFolder() {
        val d = dir ?: return
        overlay = FmOverlay.Input("Nowy folder", "Nowy folder", "Utwórz", selectUntilDot = false) { name ->
            lifecycleScope.launch {
                runCatching { FileRepository.createFolder(d, name) }.onSuccess { reload(it) }.onFailure { toast(it.message ?: "Nie można utworzyć folderu") }
            }
        }
    }

    private fun askDelete(nodes: List<FileNode>) {
        val msg = if (nodes.size == 1) "„${nodes[0].name}”" + (if (nodes[0].isDir) " razem z całą zawartością" else "") + " zostanie trwale usunięty. Tej operacji nie można cofnąć."
            else "${nodes.size} elementów (foldery razem z zawartością) zostanie trwale usuniętych. Tej operacji nie można cofnąć."
        overlay = FmOverlay.Confirm("Usunąć?", msg, "Usuń", danger = true, onOk = {
            if (FileRepository.busy) toast("Trwa inna operacja na plikach")
            else { selectMode = false; selected = emptySet(); FileRepository.delete(nodes) }
        })
    }

    private fun askZip(nodes: List<FileNode>) {
        val d = dir ?: return
        val base = if (nodes.size == 1) nodes[0].name.let { if (nodes[0].isDir) it else it.substringBeforeLast('.') } else "Archiwum"
        overlay = FmOverlay.Input("Spakuj do ZIP", "$base.zip", "Spakuj", selectUntilDot = true) { name ->
            if (FileRepository.busy) toast("Trwa inna operacja na plikach")
            else { selectMode = false; selected = emptySet(); FileRepository.zip(nodes, d, name) }
        }
    }

    private fun unzip(n: FileNode) {
        val d = FsPath.parent(n.path) ?: dir ?: return
        if (FileRepository.busy) return toast("Trwa inna operacja na plikach")
        FileRepository.unzip(n, d)
    }

    private fun showProps(n: FileNode) {
        overlay = FmOverlay.Info(n.name) {
            val p = FileRepository.properties(n)
            buildList {
                add("Nazwa" to p.name)
                add("Pełna ścieżka" to p.path)
                add("Rodzaj" to if (p.isDir) "Folder" else (p.mime ?: "plik"))
                add("Rozmiar" to FileFormat.size(p.size) + "  (" + FileFormat.exact(p.size) + ")")
                if (p.isDir) add("Zawartość" to "${p.files} plików, ${p.dirs} folderów")
                add("Zmodyfikowano" to FileFormat.date(p.modified))
                add("Uprawnienia" to p.permissions)
                add("Odczyt / zapis" to (if (p.readable) "tak" else "nie") + " / " + (if (p.writable) "tak" else "nie"))
                if (p.hidden) add("Ukryty" to "tak")
            }
        }
    }

    // ================================================================ dostęp do plików

    fun askAccess() {
        accessAsked = true
        val items = ArrayList<FmAction>()
        if (Build.VERSION.SDK_INT >= 30) items += FmAction("settings", "Zezwól na dostęp do wszystkich plików", FmIcon.KEY, "Ustawienia systemu") {
            if (!StorageVolumeProvider.openAllFilesSettings(this)) toast("Ten system nie ma ekranu zgody – użyj lokalnego debugowania albo wyboru folderu")
        } else items += FmAction("perm", "Zezwól na dostęp do plików", FmIcon.KEY) { permRequest.launch(StorageVolumeProvider.RUNTIME_PERMISSIONS) }
        items += FmAction("adb", "Nadaj przez lokalne debugowanie (ADB)", FmIcon.KEY, "Dla TV bez ekranu zgody – wymaga włączonego debugowania USB") { grantViaAdb() }
        items += FmAction("saf", "Wybierz folder albo nośnik USB / SD", FmIcon.LINK, "Dostęp systemowy (Storage Access Framework)") { pickTree() }
        overlay = FmOverlay.Actions(pl.iptv.tv.ui.I18n.ts("Dostęp do plików"), "Eksplorator potrzebuje uprawnienia do pamięci", FmIcon.KEY, items)
    }

    fun pickTree() {
        try { treePicker.launch(StorageVolumeProvider.openTreeIntent()) } catch (e: ActivityNotFoundException) { toast("Brak systemowego wyboru folderów na tym urządzeniu") }
    }

    private fun grantViaAdb() {
        toast("Łączenie z lokalnym debugowaniem…")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { LocalAdb.shell(this@FileManagerActivity, StorageVolumeProvider.adbGrantCommands(this@FileManagerActivity)) }.isSuccess
            }
            recheckAccess()
            toast(if (hasAccess) "Dostęp do plików nadany" else if (ok) "Polecenie wysłane – jeśli dostęp nie działa, uruchom eksplorator ponownie"
                else "Lokalne debugowanie niedostępne – włącz „Debugowanie USB” w opcjach programisty")
        }
    }

    // ================================================================ interfejs

    @Composable
    private fun Modifier.focusKey(key: String): Modifier {
        val fr = remember { FocusRequester() }
        LaunchedEffect(focusTarget, focusTick) {
            if (focusTarget != key) return@LaunchedEffect
            // prośba ponawiana, aż element naprawdę ma fokus ([focusedKey]); przed fokusem okna `requestFocus` nic nie robi,
            // a Compose stawiałby potem kursor na pierwszym elemencie ekranu
            repeat(90) {
                if (focusedKey == key) { if (focusTarget == key) focusTarget = null; return@LaunchedEffect }
                focusAttempts++
                runCatching { fr.requestFocus() }.onFailure { focusErrors = it.toString() }
                kotlinx.coroutines.delay(16)
            }
        }
        return this.focusRequester(fr).onFocusChanged { if (it.isFocused) onFocused(key) else if (focusedKey == key) focusedKey = null }
    }

    @Composable
    private fun Screen() {
        val pal = remember { BrowserPalette.current() }
        val vols by StorageVolumeProvider.rememberStorageVolumes()
        val prog by FileRepository.progress.collectAsState()
        // (etap 3) podpięcie / odpięcie pendrive'a lub karty: komunikat, a gdy zniknął otwarty nośnik – powrót do pamięci wewnętrznej
        val known = remember { HashSet<String>() }
        LaunchedEffect(vols) { onVolumesChanged(vols, known) }
        LaunchedEffect(prog.finished, prog.op, prog.target) {
            if (prog.finished && prog.op != FileTransferProgress.Op.NONE) {
                when {
                    prog.error != null -> toast("${prog.op.label}: ${prog.error}")
                    prog.cancelled -> toast("${prog.op.label} – przerwano")
                }
                reload()
                StorageVolumeProvider.refresh(this@FileManagerActivity)
                delay(PROGRESS_HIDE_MS); FileRepository.dismiss()
            }
        }
        Box(Modifier.fillMaxSize().then(if (pal.v2) Modifier.obsidianGlassBackdrop() else Modifier.background(pal.bg))) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp)) {
                val narrow = maxWidth < 640.dp
                if (narrow) Column(Modifier.fillMaxSize()) {
                    VolumeStrip(pal, vols)
                    Spacer(Modifier.height(10.dp))
                    MainPanel(pal, prog, Modifier.weight(1f), narrow = true)
                } else Row(Modifier.fillMaxSize()) {
                    VolumePanel(pal, vols, Modifier.width(280.dp).fillMaxHeight())
                    Spacer(Modifier.width(18.dp))
                    MainPanel(pal, prog, Modifier.weight(1f), narrow = false)
                }
            }
            preview?.let { p -> FilePreviewDialog(pal, p, onIndex = { i -> (p as? FmPreview.Images)?.let { preview = it.copy(index = i) } },
                onSave = { savePreview() }, onClose = { closePreview() }) }
            overlay?.let { o -> FileActionMenuOverlay(pal, o) { closeOverlay() } }
        }
    }

    // ---------------------------------------------------------------- lewy panel

    @Composable
    private fun VolumePanel(pal: BrowserPalette, vols: List<StorageVolumeInfo>, mod: Modifier) {
        Column(mod.background(pal.panel, RoundedCornerShape(22.dp)).border(1.dp, pal.border, RoundedCornerShape(22.dp)).padding(vertical = 14.dp)) {
            Row(Modifier.padding(horizontal = 18.dp).padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                FmIconBox(FmIcon.FOLDER, FmIcon.tint(FileType.FOLDER), 28)
                Spacer(Modifier.width(10.dp))
                BasicText("Pliki", style = TextStyle(color = pal.text, fontSize = 22.sp, fontWeight = FontWeight.Bold))
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!hasAccess) item(key = "access") { AccessCard(pal) }
                val main = vols.filter { it.kind != VolumeKind.SHORTCUT }
                val shortcuts = vols.filter { it.kind == VolumeKind.SHORTCUT }
                items(main, key = { "v:" + it.id }) { VolumeItem(pal, it) }
                if (shortcuts.isNotEmpty()) item(key = "h:sc") { SectionLabel(pal, "Skróty") }
                items(shortcuts, key = { "v:" + it.id }) { VolumeItem(pal, it) }
                item(key = "saf") {
                    PanelButton(pal, FmIcon.LINK, "Dodaj folder / nośnik", "Dostęp systemowy (USB, SD)", "v:saf") { pickTree() }
                }
            }
        }
    }

    @Composable
    private fun SectionLabel(pal: BrowserPalette, t: String) =
        BasicText(t.uppercase(), style = TextStyle(color = pal.text2, fontSize = 12.sp, fontWeight = FontWeight.Bold), modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp))

    @Composable
    private fun AccessCard(pal: BrowserPalette) {
        PanelButton(pal, FmIcon.KEY, "Nadaj dostęp do plików", "Wymagane do przeglądania pamięci", "v:access", warn = true) { askAccess() }
    }

    @Composable
    private fun PanelButton(pal: BrowserPalette, icon: FmIcon, title: String, sub: String, key: String, warn: Boolean = false, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Row(Modifier.fillMaxWidth().focusKey(key).tvFocusScale(focused, 1.03f).clip(RoundedCornerShape(14.dp))
            .background(if (focused) pal.focus else if (warn) Color(0x33F59E0B) else Color.Transparent)
            .remoteClick(src, null, run).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(icon, if (focused) pal.focusText else if (warn) Color(0xFFF59E0B) else pal.text2, 26)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (focused) pal.focusText else pal.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                BasicText(sub, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (focused) pal.focusText.copy(alpha = 0.75f) else pal.text2, fontSize = 12.sp))
            }
        }
    }

    @Composable
    private fun VolumeItem(pal: BrowserPalette, v: StorageVolumeInfo) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val active = root?.id == v.id || root?.path == v.path
        val fg = if (focused) pal.focusText else pal.text
        Column(Modifier.fillMaxWidth().focusKey("v:" + v.id).tvFocusScale(focused, 1.03f).clip(RoundedCornerShape(14.dp))
            .background(when { focused -> pal.focus; active -> pal.accent.copy(alpha = 0.2f); else -> Color.Transparent })
            .then(if (active && !focused) Modifier.border(1.5.dp, pal.accent.copy(alpha = 0.7f), RoundedCornerShape(14.dp)) else Modifier)
            .remoteClick(src, if (v.kind == VolumeKind.SAF) ({ volumeMenu(v) }) else null) { openVolume(v) }
            .padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FmIconBox(FmIcon.of(v.kind, v.path), if (focused) pal.focusText else if (v.kind == VolumeKind.SHORTCUT) pal.text2 else pal.accent, 24)
                Spacer(Modifier.width(12.dp))
                BasicText(v.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    style = TextStyle(color = fg, fontSize = 15.sp, fontWeight = if (active || focused) FontWeight.SemiBold else FontWeight.Normal))
            }
            if (v.kind != VolumeKind.SHORTCUT && v.kind != VolumeKind.SAF) {
                Spacer(Modifier.height(8.dp))
                UsageBar(pal, v.usedFraction, focused)
                Spacer(Modifier.height(4.dp))
                BasicText(if (v.total > 0) "Wolne ${FileFormat.size(v.free)} z ${FileFormat.size(v.total)}" else if (v.needsAccess) "Brak dostępu" else "Liczenie…",
                    style = TextStyle(color = if (focused) pal.focusText.copy(alpha = 0.8f) else pal.text2, fontSize = 12.sp))
            }
        }
    }

    private fun volumeMenu(v: StorageVolumeInfo) {
        overlay = FmOverlay.Actions(pl.iptv.tv.ui.I18n.ts(v.title), "Dostęp systemowy", FmIcon.LINK, listOf(
            FmAction("open", "Otwórz", FmIcon.OPEN) { openVolume(v) },
            FmAction("release", "Usuń z listy (cofnij dostęp)", FmIcon.DELETE, danger = true) { StorageVolumeProvider.releaseTree(this, v) }))
    }

    @Composable
    private fun UsageBar(pal: BrowserPalette, fraction: Float, focused: Boolean) {
        val full = fraction > 0.9f
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (focused) pal.focusText.copy(alpha = 0.25f) else pal.border)) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(3.dp))
                .background(if (full) Color(0xFFEF4444) else if (focused) pal.focusText else pal.accent))
        }
    }

    @Composable
    private fun VolumeStrip(pal: BrowserPalette, vols: List<StorageVolumeInfo>) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            if (!hasAccess) item(key = "access") { Chip(pal, FmIcon.KEY, "Nadaj dostęp", "v:access", active = false) { askAccess() } }
            items(vols, key = { "v:" + it.id }) { v -> Chip(pal, FmIcon.of(v.kind, v.path), v.title, "v:" + v.id, active = root?.id == v.id) { openVolume(v) } }
            item(key = "saf") { Chip(pal, FmIcon.LINK, "Dodaj nośnik", "v:saf", active = false) { pickTree() } }
        }
    }

    @Composable
    private fun Chip(pal: BrowserPalette, icon: FmIcon, label: String, key: String, active: Boolean, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Row(Modifier.focusKey(key).tvFocusScale(focused, 1.05f).height(40.dp).clip(RoundedCornerShape(20.dp))
            .background(when { focused -> pal.focus; active -> pal.accent.copy(alpha = 0.25f); else -> pal.field })
            .border(1.dp, if (active && !focused) pal.accent else pal.border, RoundedCornerShape(20.dp))
            .remoteClick(src, null, run).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(icon, if (focused) pal.focusText else pal.text2, 18)
            Spacer(Modifier.width(8.dp))
            BasicText(label, maxLines = 1, style = TextStyle(color = if (focused) pal.focusText else pal.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold))
        }
    }

    // ---------------------------------------------------------------- prawy panel

    @Composable
    private fun MainPanel(pal: BrowserPalette, prog: FileTransferProgress, mod: Modifier, narrow: Boolean) {
        Column(mod.fillMaxHeight()) {
            Breadcrumbs(pal)
            Spacer(Modifier.height(10.dp))
            Toolbar(pal, narrow, prog.active)
            if (selectMode) { Spacer(Modifier.height(8.dp)); SelectionBar(pal) }
            Spacer(Modifier.height(8.dp))
            val shown = visible()
            StatusLine(pal, shown.size)
            Spacer(Modifier.height(6.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    dir == null -> Empty(pal, if (hasAccess) "Wybierz nośnik z listy" else "Nadaj dostęp do plików albo wybierz folder (dostęp systemowy)")
                    loading && entries.isEmpty() -> Empty(pal, "Wczytywanie…")
                    loadError != null && shown.isEmpty() -> Empty(pal, loadError!!)
                    shown.isEmpty() -> Empty(pal, if (filter.isNotBlank()) (if (searching) "Szukanie…" else "Brak wyników dla „$filter”") else "Folder jest pusty")
                    grid -> LazyVerticalGrid(GridCells.Adaptive(if (narrow) 120.dp else 150.dp), state = gridState, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(shown, key = { it.path }, contentType = { "tile" }) { FileTile(pal, it) }
                    }
                    else -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(shown, key = { it.path }, contentType = { "row" }) { FileRow(pal, it, narrow) }
                    }
                }
            }
            if (prog.op != FileTransferProgress.Op.NONE) { Spacer(Modifier.height(8.dp)); TransferBar(pal, prog) }
            upload?.let { (name, f) ->
                Spacer(Modifier.height(8.dp))
                BasicText("Odbieranie z telefonu: $name" + if (f >= 0) "  ${(f * 100).toInt()}%" else "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = pal.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(horizontal = 8.dp))
            }
        }
    }

    @Composable
    private fun Empty(pal: BrowserPalette, t: String) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        BasicText(t, style = TextStyle(color = pal.text2, fontSize = 17.sp, textAlign = TextAlign.Center))
    }

    /** Ścieżka od korzenia nośnika do bieżącego katalogu. */
    fun crumbs(): List<Pair<String, String>> {
        val r = root ?: return emptyList()
        val out = ArrayList<Pair<String, String>>()
        var p: String? = dir
        var guard = 0
        while (p != null && guard++ < 64) {
            val isRoot = same(p, r.path)
            out.add(0, (if (isRoot) r.title else FsPath.name(p)) to p)
            if (isRoot) break
            p = FsPath.parent(p)
        }
        return out
    }

    @Composable
    private fun Breadcrumbs(pal: BrowserPalette) {
        val list = crumbs()
        val state = remember { LazyListState() }
        LaunchedEffect(list.size) { if (list.isNotEmpty()) state.scrollToItem(list.size - 1) }
        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)) {
            items(list.size, key = { list[it].second }) { i ->
                val (label, path) = list[i]
                val last = i == list.size - 1
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Crumb(pal, label, path, last, raw = i > 0)
                    if (!last) BasicText("›", style = TextStyle(color = pal.text2, fontSize = 20.sp), modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
        }
    }

    @Composable
    private fun Crumb(pal: BrowserPalette, label: String, path: String, last: Boolean, raw: Boolean = true) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Box(Modifier.focusKey("c:$path").tvFocusScale(focused, 1.05f).clip(RoundedCornerShape(12.dp))
            .background(when { focused -> pal.focus; last -> pal.field; else -> Color.Transparent })
            .remoteClick(src, null) { if (!same(path, dir ?: "")) { clearFilter(); openDir(path, focus = childOnPath(path)) } }
            .padding(horizontal = 12.dp, vertical = 7.dp)) {
            RawText(if (raw) label else pl.iptv.tv.ui.I18n.ts(label), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp),
                style = TextStyle(color = if (focused) pal.focusText else if (last) pal.text else pal.text2, fontSize = 16.sp,
                    fontWeight = if (last || focused) FontWeight.SemiBold else FontWeight.Normal))
        }
    }

    /** Element ścieżki bieżącego katalogu leżący bezpośrednio w [ancestor] (fokus po skoku wyżej). */
    private fun childOnPath(ancestor: String): String? {
        var p: String? = dir; var prev: String? = null; var guard = 0
        while (p != null && guard++ < 64) { if (same(p, ancestor)) return prev ?: focusMemory[ancestor]; prev = p; p = FsPath.parent(p) }
        return focusMemory[ancestor]
    }

    @Composable
    private fun Toolbar(pal: BrowserPalette, narrow: Boolean, busy: Boolean) {
        // (po 7.46) akcje oczekujące (wklej / wypakuj / zapisz tutaj) zaraz za filtrem – zawsze widoczne, nie za krawędzią paska
        val ls = androidx.compose.foundation.lazy.rememberLazyListState()
        LazyRow(Modifier.edgeFade(ls.canScrollBackward, ls.canScrollForward, pl.iptv.tv.ui.DevicePerformanceProfile.uiLow, under = pal.bg), state = ls,
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, contentPadding = PaddingValues(vertical = 4.dp, horizontal = 4.dp)) {
            item(key = "filter") { FilterField(pal, if (narrow) 200 else 280) }
            if (pendingExtract != null && dir != null && !busy) item(key = "extract") {
                ToolButton(pal, FmIcon.UNZIP, "Wypakuj tutaj: ${pendingExtract!!.name}", "t:extract", primary = true) { extractHere() }
            }
            if (pendingImport != null && dir != null && !busy) item(key = "import") {
                ToolButton(pal, FmIcon.PASTE, "Zapisz tutaj: ${pendingImport!!.label}", "t:import", primary = true) { importHere() }
            }
            if (clip.isNotEmpty() && dir != null && !busy) item(key = "paste") {
                ToolButton(pal, FmIcon.PASTE, "Wklej tutaj (${clip.size})", "t:paste", primary = true) { paste() }
            }
            item(key = "view") { ToolButton(pal, if (grid) FmIcon.LIST else FmIcon.GRID, if (narrow) "" else if (grid) "Lista" else "Siatka", "t:view") { toggleView() } }
            item(key = "sort") {
                ToolButton(pal, FmIcon.SORT, if (narrow) "" else sort.label, "t:sort") {
                    overlay = FmOverlay.Choice("Sortowanie", SortMode.entries.map { it.label }, sort.ordinal) { setSortMode(SortMode.entries[it]) }
                }
            }
            item(key = "mkdir") { ToolButton(pal, FmIcon.NEW_FOLDER, if (narrow) "" else "Nowy folder", "t:mkdir", enabled = dir != null) { askNewFolder() } }
            item(key = "select") { ToolButton(pal, FmIcon.SELECT, if (narrow) "" else "Zaznacz", "t:select", enabled = dir != null, active = selectMode) {
                if (selectMode) { selectMode = false; selected = emptySet() } else { selectMode = true } } }
            item(key = "hidden") { ToolButton(pal, FmIcon.INFO, if (narrow) "" else if (showHidden) "Ukryte: tak" else "Ukryte: nie", "t:hidden", active = showHidden) {
                showHidden = !showHidden; savePrefs(); reload() } }
            item(key = "phone") { ToolButton(pal, FmIcon.QR, if (narrow) "" else "Wyślij z telefonu (QR)", "t:phone", enabled = dir != null) { showPhoneUpload() } }
        }
    }

    @Composable
    private fun FilterField(pal: BrowserPalette, widthDp: Int) {
        val src = remember { MutableInteractionSource() }
        val inner = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val typing by inner.collectIsFocusedAsState()
        val field = remember { FocusRequester() }
        LaunchedEffect(filterEditing) {
            if (!filterEditing) return@LaunchedEffect
            repeat(30) { if (runCatching { field.requestFocus() }.isSuccess) return@LaunchedEffect; kotlinx.coroutines.delay(16) }
        }
        LaunchedEffect(typing) { if (!typing && filterEditing) { kotlinx.coroutines.delay(50); if (!typing) filterEditing = false } }
        val lit = focused || typing
        // kapsuła sama przyjmuje kursor; OK / dotknięcie – dopiero wtedy pole tekstowe (klawiatura)
        Row(Modifier.width(widthDp.dp).height(46.dp).clip(RoundedCornerShape(23.dp)).background(pal.field)
            .border(if (lit) 2.dp else 1.dp, if (lit) pal.focus else pal.border, RoundedCornerShape(23.dp))
            .focusKey("t:filter").clickable(src, null) { filterEditing = true }.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(FmIcon.SEARCH, pal.text2, 18)
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (filter.isEmpty()) BasicText("Szukaj w tym folderze", maxLines = 1, style = TextStyle(color = pal.text2, fontSize = 15.sp))
                BasicTextField(filter, { setFilterText(it) }, singleLine = true, interactionSource = inner,
                    textStyle = TextStyle(color = pal.text, fontSize = 15.sp), cursorBrush = SolidColor(pal.focus),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSearch = {
                        filterEditing = false
                        visible().firstOrNull()?.let { focusOn("f:" + it.path) } ?: focusOn("t:filter")
                    }),
                    modifier = Modifier.fillMaxWidth().focusProperties { canFocus = filterEditing }.focusRequester(field))
            }
        }
    }

    @Composable
    private fun ToolButton(pal: BrowserPalette, icon: FmIcon, label: String, key: String, enabled: Boolean = true, active: Boolean = false,
                           primary: Boolean = false, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val bg = when { focused -> pal.focus; primary -> pal.accent; active -> pal.accent.copy(alpha = 0.25f); else -> pal.field }
        val fg = when { focused -> pal.focusText; primary -> Color.White; !enabled -> pal.text2.copy(alpha = 0.5f); else -> pal.text }
        Row(Modifier.focusKey(key).tvFocusScale(focused, 1.06f).height(46.dp).clip(RoundedCornerShape(23.dp)).background(bg)
            .border(1.dp, if (active && !focused) pal.accent else pal.border, RoundedCornerShape(23.dp))
            .remoteClick(src, null) { if (enabled) run() }.padding(horizontal = if (label.isEmpty()) 12.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(icon, fg, 20)
            if (label.isNotEmpty()) { Spacer(Modifier.width(8.dp)); BasicText(label, maxLines = 1, style = TextStyle(color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)) }
        }
    }

    @Composable
    private fun SelectionBar(pal: BrowserPalette) {
        val n = selected.size
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, contentPadding = PaddingValues(vertical = 4.dp, horizontal = 4.dp),
            modifier = Modifier.fillMaxWidth().background(pal.accent.copy(alpha = 0.12f), RoundedCornerShape(23.dp)).padding(horizontal = 6.dp)) {
            item(key = "count") { BasicText("Zaznaczono: $n", style = TextStyle(color = pal.text, fontSize = 15.sp, fontWeight = FontWeight.Bold), modifier = Modifier.padding(horizontal = 10.dp)) }
            item(key = "all") { ToolButton(pal, FmIcon.SELECT, "Zaznacz wszystko", "s:all") { selectAll() } }
            item(key = "none") { ToolButton(pal, FmIcon.CLOSE, "Odznacz wszystko", "s:none") { selectNone() } }
            item(key = "copy") { ToolButton(pal, FmIcon.COPY, "Kopiuj", "s:copy", enabled = n > 0) { toClip(selectedNodes(), false) } }
            item(key = "cut") { ToolButton(pal, FmIcon.CUT, "Wytnij", "s:cut", enabled = n > 0) { toClip(selectedNodes(), true) } }
            item(key = "del") { ToolButton(pal, FmIcon.DELETE, "Usuń", "s:del", enabled = n > 0) { askDelete(selectedNodes()) } }
            item(key = "end") { ToolButton(pal, FmIcon.CHECK, "Gotowe", "s:end") { selectMode = false; selected = emptySet() } }
        }
    }

    @Composable
    private fun StatusLine(pal: BrowserPalette, count: Int) {
        val t = when {
            filter.isNotBlank() && searching -> "Szukanie „$filter” w podfolderach…  ($count)"
            filter.isNotBlank() -> "Wyniki dla „$filter”: $count"
            else -> "$count " + if (count == 1) "element" else "elementów"
        }.let { pl.iptv.tv.ui.I18n.ts(it) } +
            (if (clip.isNotEmpty()) "   •   " + pl.iptv.tv.ui.I18n.ts("W schowku: ${clip.size} (${if (clipMove) "wytnij" else "kopiuj"})") else "") +
            "   •   " + pl.iptv.tv.ui.I18n.ts("Przytrzymaj OK lub MENU – opcje")
        BasicText(t, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = pal.text2, fontSize = 13.sp), modifier = Modifier.padding(horizontal = 8.dp))
    }

    private fun detail(n: FileNode): String =
        if (n.isDir) "Folder  •  " + FileFormat.date(n.modified) else FileFormat.size(n.size) + "  •  " + FileFormat.date(n.modified)

    @Composable
    private fun FileRow(pal: BrowserPalette, n: FileNode, narrow: Boolean) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val sel = n.path in selected
        val cut = clipMove && clip.any { it.path == n.path }
        Row(Modifier.fillMaxWidth().focusKey("f:" + n.path).tvFocusScale(focused, 1.015f).height(64.dp).clip(RoundedCornerShape(14.dp))
            .background(when { focused -> pal.accent.copy(alpha = 0.28f); sel -> pal.accent.copy(alpha = 0.16f); else -> pal.panel.copy(alpha = 0.55f) })
            .border(if (focused) 2.dp else 1.dp, if (focused) pal.focus else if (sel) pal.accent.copy(alpha = 0.6f) else Color.Transparent, RoundedCornerShape(14.dp))
            .remoteClick(src, { showMenu(n) }) { click(n) }.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selectMode) { CheckBox(pal, sel); Spacer(Modifier.width(12.dp)) }
            FmIconBox(FmIcon.of(n.type), FmIcon.tint(n.type).copy(alpha = if (cut || n.hidden) 0.45f else 1f), 34)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                RawText(n.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = if (focused) pal.text else pal.text.copy(alpha = if (cut) 0.55f else 0.92f), fontSize = 17.sp,
                        fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal))
                BasicText(detail(n), maxLines = 1, style = TextStyle(color = pal.text2, fontSize = 13.sp))
            }
            if (!narrow && filter.isNotBlank() && dir != null) {
                RawText(relativeParent(n), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 280.dp),
                    style = TextStyle(color = pal.text2, fontSize = 12.sp))
            }
            if (n.isDir && !selectMode) { Spacer(Modifier.width(8.dp)); BasicText("›", style = TextStyle(color = pal.text2, fontSize = 22.sp)) }
        }
    }

    /** Folder wyniku wyszukiwania względem bieżącego katalogu. */
    private fun relativeParent(n: FileNode): String {
        val p = FsPath.parent(n.path) ?: return ""
        val d = dir ?: return ""
        if (same(p, d)) return ""
        return if (FsPath.isDoc(p)) FsPath.name(p) else p.removePrefix(d.trimEnd('/')).trimStart('/')
    }

    @Composable
    private fun CheckBox(pal: BrowserPalette, on: Boolean) {
        Box(Modifier.size(24.dp).clip(RoundedCornerShape(7.dp)).background(if (on) pal.accent else Color.Transparent)
            .border(2.dp, if (on) pal.accent else pal.text2, RoundedCornerShape(7.dp)), contentAlignment = Alignment.Center) {
            if (on) FmIconBox(FmIcon.CHECK, Color.White, 18)
        }
    }

    @Composable
    private fun FileTile(pal: BrowserPalette, n: FileNode) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val sel = n.path in selected
        val cut = clipMove && clip.any { it.path == n.path }
        val ctx = LocalContext.current
        Column(Modifier.focusKey("f:" + n.path).tvFocusScale(focused, 1.07f).remoteClick(src, { showMenu(n) }) { click(n) },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().aspectRatio(1.15f).clip(RoundedCornerShape(16.dp))
                .background(when { focused -> pal.accent.copy(alpha = 0.28f); sel -> pal.accent.copy(alpha = 0.16f); else -> pal.panel.copy(alpha = 0.6f) })
                .border(if (focused) 3.dp else 1.dp, if (focused) pal.focus else if (sel) pal.accent else pal.border, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center) {
                if (n.type == FileType.IMAGE) {
                    AsyncImage(ImageRequest.Builder(ctx).data(if (n.isDoc) Uri.parse(n.path) else File(n.path)).size(256).crossfade(false).build(),
                        contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else FmIconBox(FmIcon.of(n.type), FmIcon.tint(n.type).copy(alpha = if (cut || n.hidden) 0.45f else 1f), 56)
                if (selectMode) Box(Modifier.align(Alignment.TopStart).padding(8.dp)) { CheckBox(pal, sel) }
            }
            Spacer(Modifier.height(6.dp))
            RawText(n.name, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(),
                style = TextStyle(color = if (focused) pal.text else pal.text2, fontSize = 14.sp, textAlign = TextAlign.Center,
                    fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal))
        }
    }

    @Composable
    private fun TransferBar(pal: BrowserPalette, p: FileTransferProgress) {
        Row(Modifier.fillMaxWidth().background(pal.panel, RoundedCornerShape(18.dp)).border(1.dp, pal.border, RoundedCornerShape(18.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val head = when {
                    p.error != null -> "${p.op.label} – błąd: ${p.error}"
                    p.cancelled -> "${p.op.label} – przerwano"
                    p.finished -> "${p.op.label} – zakończono"
                    else -> "${p.op.label}: ${p.fileName}"
                }
                BasicText(head, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (p.error != null) Color(0xFFF87171) else pal.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(pal.border)) {
                    Box(Modifier.fillMaxWidth(p.percent / 100f).fillMaxHeight().background(pal.accent))
                }
                Spacer(Modifier.height(4.dp))
                val speed = if (p.speedMBs > 0.05f && p.op != FileTransferProgress.Op.DELETE) String.format(java.util.Locale.ROOT, "  •  %.1f MB/s", p.speedMBs).replace('.', ',') else ""
                val bytes = if (p.totalBytes > 0) "  •  ${FileFormat.size(p.doneBytes)} / ${FileFormat.size(p.totalBytes)}" else ""
                BasicText("${p.percent}%  •  ${p.doneFiles} / ${p.totalFiles} plików$bytes$speed", maxLines = 1, style = TextStyle(color = pal.text2, fontSize = 12.sp))
            }
            if (p.active) { Spacer(Modifier.width(14.dp)); ToolButton(pal, FmIcon.CLOSE, "Przerwij", "t:cancel") { FileRepository.cancel() } }
        }
    }
}
