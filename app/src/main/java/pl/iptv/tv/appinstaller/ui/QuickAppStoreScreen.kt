package pl.iptv.tv.appinstaller.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.appinstaller.ApkDownloadManager
import pl.iptv.tv.appinstaller.ApkDownloadManager.DownloadState
import pl.iptv.tv.appinstaller.ApkDownloadManager.Phase
import pl.iptv.tv.appinstaller.AppCatalogRepository
import pl.iptv.tv.appinstaller.AppsRemote
import pl.iptv.tv.appinstaller.CatalogAppItem
import pl.iptv.tv.appinstaller.InstallType
import pl.iptv.tv.appinstaller.InstalledAppsTracker
import pl.iptv.tv.appinstaller.InstalledAppsTracker.Status
import pl.iptv.tv.appinstaller.TvPackageInstaller
import pl.iptv.tv.browser.BIcon
import pl.iptv.tv.browser.BIconBox
import pl.iptv.tv.browser.BrowserPalette
import pl.iptv.tv.filemanager.ui.FileActionMenuOverlay
import pl.iptv.tv.filemanager.ui.FmAction
import pl.iptv.tv.filemanager.ui.FmIcon
import pl.iptv.tv.filemanager.ui.FmIconBox
import pl.iptv.tv.filemanager.ui.FmOverlay
import pl.iptv.tv.filemanager.ui.remoteClick
import pl.iptv.tv.ui.BaseActivity
import pl.iptv.tv.ui.BasicText
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ui.RawText
import pl.iptv.tv.ui.TvResolution1080pProvider
import pl.iptv.tv.ui.theme.obsidianGlassBackdrop
import pl.iptv.tv.ui.theme.tvFocusScale
import java.io.File
import java.text.Normalizer

/**
 * (po 7.46) Szybki instalator aplikacji – etap 2: ekran „Pobierz aplikacje”.
 * - Wygląd z motywu aplikacji ([BrowserPalette] – Nowoczesny / v2 z tłem `obsidianGlassBackdrop`), zaokrąglenia i ramka fokusu
 *   jak w eksploratorze plików; jeden przystanek kursora na kartę (płynne przewijanie D-pad, stałe wymiary, `key` + `contentType`).
 * - Górny pasek: zakładki [TABS] (Polecane, kategorie, Zainstalowane – zmiana kursorem po [TAB_DELAY_MS]), wyszukiwarka (OK – pisanie,
 *   mikrofon – `RecognizerIntent`), „Własny APK” (link, kod QR z telefonu, plik z pamięci).
 * - Karta: logo ([AppLogos] – ostre, bez rozmycia), nazwa, opis, źródło („Sklep Play” / „Instalacja bezpośrednia”) i przycisk stanu:
 *   „Pobierz i zainstaluj” → pasek postępu z % i MB/s („OK – Anuluj”) → „Instalowanie…” → „Otwórz” (`getLaunchIntentForPackage`);
 *   MENU / przytrzymanie OK – menu: Otwórz, Aktualizuj, Sklep Play, Pobierz plik APK, Informacje, Odinstaluj.
 * - Stan zainstalowanych na żywo ([InstalledAppsTracker] – odbiornik pakietów odpinany w `onDispose`).
 */
class QuickAppStoreActivity : BaseActivity() {
    companion object {
        const val TAB_DELAY_MS = 200L
        val TABS = listOf("Polecane", CatalogAppItem.CAT_VOD, CatalogAppItem.CAT_TV, CatalogAppItem.CAT_MUSIC, "Narzędzia", "Gry", "Zainstalowane")
        const val TAB_INSTALLED = 6
        fun intent(c: Context): Intent = Intent(c, QuickAppStoreActivity::class.java)

        /** Tekst do wyszukiwania: małe litery bez polskich znaków. */
        fun norm(s: String): String = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace('ł', 'l')

        /** Pozycje zakładki (czysta funkcja – testy). */
        fun filter(items: List<CatalogAppItem>, tab: Int, query: String, installed: Set<String>): List<CatalogAppItem> {
            val q = norm(query.trim())
            if (q.isNotEmpty()) return items.filter { norm(it.name).contains(q) || norm(it.description).contains(q) || it.packageName.contains(q) }
            return when (tab) {
                0 -> items.filter { it.isRecommended }
                1 -> items.filter { it.category == CatalogAppItem.CAT_VOD }
                2 -> items.filter { it.category == CatalogAppItem.CAT_TV }
                3 -> items.filter { it.category == CatalogAppItem.CAT_MUSIC }
                4 -> items.filter { it.category == CatalogAppItem.CAT_TOOLS }
                5 -> items.filter { it.category == CatalogAppItem.CAT_GAMES }
                else -> items.filter { it.packageName in installed }
            }
        }
    }

    override val pausesLiveTv = true

    var tab by mutableIntStateOf(0); private set
    var query by mutableStateOf(""); private set
    var searchEditing by mutableStateOf(false); private set
    var overlay by mutableStateOf<FmOverlay?>(null); private set
    /** Element, który ma dostać kursor („a:” karta, „t:” zakładka, „s:” przycisk paska). */
    private var focusTarget by mutableStateOf<String?>(null)
    private var focusTick by mutableIntStateOf(0)
    var focusedKey: String? = null; private set
    private var restoreKey: String? = null
    private val gridState = LazyGridState()
    /** Pozycje w instalatorze systemowym w chwili wyjścia z ekranu (powrót bez instalacji → „Zainstaluj”). */
    private val installingOnPause = HashSet<String>()

    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let {
            query = it; focusFirstCard()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ComposeView(this).apply { setContent { TvResolution1080pProvider { Screen() } } })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() })
        ApkDownloadManager.cleanStale(this)
        lifecycleScope.launch { AppCatalogRepository.sync(this@QuickAppStoreActivity); InstalledAppsTracker.refresh(this@QuickAppStoreActivity) }
        focusOn("t:0")
    }

    override fun onResume() {
        super.onResume()
        AppsRemote.attach(this)
        InstalledAppsTracker.refresh(this)
        installingOnPause.forEach { ApkDownloadManager.onInstallerReturned(it) }
        installingOnPause.clear()
        if (TvPackageInstaller.resumePending(this)) toast("Instaluję…")
    }

    override fun onPause() {
        ApkDownloadManager.states.value.values.filter { it.phase == Phase.INSTALLING }.forEach { installingOnPause += it.id }
        super.onPause()
    }

    override fun onDestroy() {
        AppsRemote.detach(this)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { restoreKey = focusedKey; return }
        if (overlay != null) return
        (focusTarget ?: restoreKey)?.let { focusOn(it) }
        restoreKey = null
    }

    private fun toast(t: String) = I18n.makeToast(this, t, Toast.LENGTH_SHORT).show()

    fun focusOn(key: String) { focusTarget = key; focusTick++ }

    private fun focusFirstCard() { lifecycleScope.launch { delay(60); gridState.requestScrollToItem(0); focusOn("first") } }

    fun back() {
        when {
            overlay != null -> closeOverlay()
            searchEditing -> { searchEditing = false; focusOn("s:search") }
            query.isNotEmpty() -> { query = ""; focusOn("s:search") }
            focusedKey?.startsWith("a:") == true -> focusOn("t:$tab")
            else -> finish()
        }
    }

    private fun closeOverlay() { val back = focusedKey; overlay = null; back?.let { focusOn(it) } }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK || event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) back()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    fun selectTab(i: Int) { if (tab != i) { tab = i; gridState.requestScrollToItem(0) } }

    // ================================================================ akcje

    /** Główne działanie karty (OK) – zależne od stanu instalacji i pobierania. */
    fun primary(item: CatalogAppItem, status: Status, st: DownloadState?) {
        when {
            st != null && st.active -> { ApkDownloadManager.cancel(item.id); toast("Anulowano pobieranie") }
            st?.phase == Phase.INSTALLING || st?.phase == Phase.READY -> st.file?.let { TvPackageInstaller.installFile(this, item.id, item.packageName, File(it)) }
            status == Status.INSTALLED -> open(item)
            else -> install(item)
        }
    }

    fun open(item: CatalogAppItem) {
        if (!TvPackageInstaller.launch(this, item.packageName)) { toast("Ta aplikacja nie ma ekranu startowego – otwieram jej informacje"); TvPackageInstaller.appInfo(this, item.packageName) }
    }

    /** Instalacja / aktualizacja: Sklep Play albo pobranie pliku (pozycja bezpośrednia, urządzenie bez Sklepu Play). */
    fun install(item: CatalogAppItem) {
        val direct = item.installType != InstallType.PLAY_STORE || (!TvPackageInstaller.hasPlayStore(this) && item.hasDirect)
        if (direct && item.hasDirect) download(item)
        else if (!TvPackageInstaller.openPlayStore(this, item.packageName)) toast("Nie można otworzyć Sklepu Play ani przeglądarki")
    }

    fun download(item: CatalogAppItem) {
        if (!TvPackageInstaller.canInstall(this)) {
            toast("Zezwól na instalowanie aplikacji z D-iptv Player i wróć – pobieranie ruszy samo")
            TvPackageInstaller.requestPermission(this) { ApkDownloadManager.start(this, item) }
            return
        }
        ApkDownloadManager.start(this, item)
    }

    fun menu(item: CatalogAppItem, status: Status, st: DownloadState?) {
        val l = ArrayList<FmAction>()
        if (status != Status.NOT_INSTALLED) l += FmAction("open", "Otwórz", FmIcon.OPEN) { open(item) }
        if (st != null && st.active) l += FmAction("cancel", "Anuluj pobieranie", FmIcon.CLOSE, st.sizeText) { ApkDownloadManager.cancel(item.id) }
        else {
            if (status == Status.NOT_INSTALLED) l += FmAction("install", "Pobierz i zainstaluj", FmIcon.DOWNLOAD, sourceLabel(item)) { install(item) }
            if (status == Status.UPDATE) l += FmAction("update", "Aktualizuj", FmIcon.DOWNLOAD) { install(item) }
            if (item.hasDirect) l += FmAction("apk", if (status == Status.NOT_INSTALLED) "Pobierz plik APK (bez Sklepu Play)" else "Pobierz ponownie plik APK",
                FmIcon.APK, "Najnowsza wersja z oficjalnego źródła") { download(item) }
        }
        l += FmAction("play", "Pokaż w Sklepie Play", FmIcon.LINK, item.packageName) { TvPackageInstaller.openPlayStore(this, item.packageName) }
        if (status != Status.NOT_INSTALLED) {
            l += FmAction("info", "Informacje o aplikacji", FmIcon.INFO) { TvPackageInstaller.appInfo(this, item.packageName) }
            l += FmAction("uninstall", "Odinstaluj", FmIcon.DELETE, danger = true) { TvPackageInstaller.uninstall(this, item.packageName) }
        }
        overlay = FmOverlay.Actions(item.name, item.description, FmIcon.APK, l)
    }

    /** „Własny APK”: link, kod QR z telefonu albo plik z pamięci / pendrive'a. */
    fun customApk() {
        overlay = FmOverlay.Actions("Zainstaluj własny APK", "Link, telefon albo plik z pamięci", FmIcon.APK, listOf(
            FmAction("url", "Wklej link do pliku APK", FmIcon.LINK, "Bezpośredni adres .apk / .apks") {
                overlay = FmOverlay.Input("Adres pliku APK", "https://", "Pobierz", false) { u -> downloadUrl(u) }
            },
            FmAction("qr", "Wyślij z telefonu (kod QR)", FmIcon.QR, "Link albo plik .apk z telefonu") { showPhoneQr() },
            FmAction("file", "Plik z pamięci / pendrive'a", FmIcon.FOLDER, "Eksplorator plików – OK na pliku .apk") {
                startActivity(pl.iptv.tv.filemanager.ui.FileManagerActivity.intent(this))
            },
        ))
    }

    fun downloadUrl(u: String) {
        val url = u.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return toast("Podaj adres zaczynający się od http:// lub https://")
        val start = { ApkDownloadManager.startUrl(this, "url_" + Integer.toHexString(url.hashCode()), "", url,
            label = url.substringBefore('?').substringAfterLast('/').ifBlank { "Aplikacja z linku" }) }
        if (!TvPackageInstaller.canInstall(this)) { TvPackageInstaller.requestPermission(this) { start() }; return }
        start(); focusFirstCard()
    }

    private fun showPhoneQr() {
        lifecycleScope.launch {
            val ok = pl.iptv.tv.remote.RemoteServer.start(this@QuickAppStoreActivity)
            if (!ok) return@launch toast("Strona urządzenia nie działa – sprawdź sieć")
            val base = pl.iptv.tv.remote.RemoteServer.pageUrl("/apps") ?: return@launch toast("Brak połączenia z siecią lokalną")
            val pin = pl.iptv.tv.remote.RemoteServer.ensurePin()
            val url = "$base#pin=$pin"
            val bmp = withContext(Dispatchers.Default) { pl.iptv.tv.ui.QrCode.bitmap(url, 480) }
            overlay = FmOverlay.Qr("Zainstaluj z telefonu", url, "Zeskanuj kod telefonem w tej samej sieci Wi-Fi.\nWklej link albo wybierz plik .apk – instalacja ruszy na telewizorze.\n$base\nPIN: $pin", bmp)
        }
    }

    fun sourceLabel(item: CatalogAppItem): String = when {
        item.installType == InstallType.PLAY_STORE && (TvPackageInstaller.hasPlayStore(this) || !item.hasDirect) -> "Sklep Play"
        item.installType == InstallType.SPLIT_APK -> "Instalacja bezpośrednia (paczka)"
        else -> "Instalacja bezpośrednia"
    }

    // ================================================================ interfejs

    @Composable
    private fun Modifier.focusKey(key: String, alt: String? = null): Modifier {
        val fr = remember { FocusRequester() }
        LaunchedEffect(focusTarget, focusTick) {
            val t = focusTarget ?: return@LaunchedEffect
            if (t != key && t != alt) return@LaunchedEffect
            repeat(60) {
                if (focusedKey == key) { if (focusTarget == t) focusTarget = null; return@LaunchedEffect }
                runCatching { fr.requestFocus() }
                delay(16)
            }
        }
        return this.focusRequester(fr).onFocusChanged { if (it.isFocused) focusedKey = key else if (focusedKey == key) focusedKey = null }
    }

    @Composable
    private fun Screen() {
        val pal = remember { BrowserPalette.current() }
        val items by AppCatalogRepository.items.collectAsState()
        val installed by InstalledAppsTracker.rememberInstalledApps()
        val states by ApkDownloadManager.states.collectAsState()
        val shown = remember(items, tab, query, installed.keys) { filter(items, tab, query, installed.keys) }
        val custom = remember(states, items) { states.values.filter { s -> items.none { it.id == s.id } } }
        Box(Modifier.fillMaxSize().then(if (pal.v2) Modifier.obsidianGlassBackdrop() else Modifier.background(pal.bg))) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 18.dp)) {
                val cols = when { maxWidth >= 1150.dp -> 4; maxWidth >= 860.dp -> 3; maxWidth >= 560.dp -> 2; else -> 1 }
                val narrow = maxWidth < 760.dp
                Column(Modifier.fillMaxSize()) {
                    TopBar(pal, narrow)
                    Spacer(Modifier.height(12.dp))
                    Tabs(pal, installed.size)
                    Spacer(Modifier.height(10.dp))
                    LazyVerticalGrid(GridCells.Fixed(cols), Modifier.weight(1f).fillMaxWidth().focusGroup(), state = gridState,
                        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 10.dp, bottom = 32.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(custom, key = { "c:" + it.id }, contentType = { "custom" }) { s -> CustomCard(pal, s, first = s == custom.first()) }
                        items(shown, key = { "a:" + it.id }, contentType = { "app" }) { item ->
                            AppCard(pal, item, InstalledAppsTracker.statusOf(item, installed), states[item.id],
                                first = custom.isEmpty() && item === shown.first())
                        }
                        if (shown.isEmpty() && custom.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                            BasicText(if (query.isNotBlank()) "Nic nie znaleziono" else if (tab == TAB_INSTALLED) "Żadna aplikacja z katalogu nie jest jeszcze zainstalowana" else "Brak aplikacji",
                                Modifier.padding(24.dp), style = TextStyle(color = pal.text2, fontSize = 17.sp))
                        }
                    }
                }
            }
            overlay?.let { o -> FileActionMenuOverlay(pal, o) { closeOverlay() } }
        }
    }

    @Composable
    private fun TopBar(pal: BrowserPalette, narrow: Boolean) {
        Row(Modifier.fillMaxWidth().focusGroup(), verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(FmIcon.DOWNLOAD, pal.accent, 30)
            Spacer(Modifier.width(12.dp))
            if (!narrow) {
                BasicText("Pobierz aplikacje", style = TextStyle(color = pal.text, fontSize = 24.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                Spacer(Modifier.width(20.dp))
            }
            SearchPill(pal, Modifier.weight(1f))
            Spacer(Modifier.width(10.dp))
            BarButton(pal, "s:mic", null, BIcon.MIC) {
                runCatching {
                    voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_PROMPT, I18n.ts("Powiedz nazwę aplikacji")))
                }.onFailure { toast("Wyszukiwanie głosowe niedostępne na tym urządzeniu") }
            }
            Spacer(Modifier.width(10.dp))
            BarButton(pal, "s:apk", if (narrow) null else "Własny APK", null, FmIcon.APK) { customApk() }
        }
    }

    @Composable
    private fun SearchPill(pal: BrowserPalette, mod: Modifier) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val field = remember { FocusRequester() }
        Box(mod.height(52.dp)) {
            if (searchEditing) {
                BasicTextField(query, { query = it }, singleLine = true, textStyle = TextStyle(color = pal.text, fontSize = 18.sp), cursorBrush = SolidColor(pal.focus),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSearch = { searchEditing = false; focusFirstCard() }),
                    modifier = Modifier.fillMaxSize().focusRequester(field).clip(RoundedCornerShape(26.dp)).background(pal.field)
                        .border(2.dp, pal.focus, RoundedCornerShape(26.dp)).padding(horizontal = 20.dp, vertical = 14.dp))
                LaunchedEffect(Unit) { repeat(30) { if (runCatching { field.requestFocus() }.isSuccess) return@LaunchedEffect; delay(16) } }
            } else Row(Modifier.fillMaxSize().focusKey("s:search").clip(RoundedCornerShape(26.dp))
                .background(pal.field).border(if (focused) 2.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(26.dp))
                .remoteClick(src, null) { searchEditing = true }.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                FmIconBox(FmIcon.SEARCH, if (focused) pal.focus else pal.text2, 22)
                Spacer(Modifier.width(12.dp))
                if (query.isEmpty()) BasicText("Szukaj aplikacji (OK – pisz)", style = TextStyle(color = pal.text2, fontSize = 17.sp), maxLines = 1)
                else RawText(query, style = TextStyle(color = pal.text, fontSize = 17.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    private fun BarButton(pal: BrowserPalette, key: String, label: String?, b: BIcon?, f: FmIcon? = null, run: () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Row(Modifier.focusKey(key).tvFocusScale(focused, 1.05f).height(52.dp).clip(RoundedCornerShape(26.dp))
            .background(if (focused) pal.focus else pal.field).border(if (focused) 2.dp else 1.dp, if (focused) Color.White else pal.border, RoundedCornerShape(26.dp))
            .remoteClick(src, null, run).padding(horizontal = if (label == null) 14.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) {
            val tint = if (focused) pal.focusText else pal.text
            if (b != null) BIconBox(b, tint, 24) else if (f != null) FmIconBox(f, tint, 24)
            if (label != null) { Spacer(Modifier.width(10.dp)); BasicText(label, style = TextStyle(color = tint, fontSize = 16.sp, fontWeight = FontWeight.SemiBold), maxLines = 1) }
        }
    }

    @Composable
    private fun Tabs(pal: BrowserPalette, installedCount: Int) {
        LazyRow(Modifier.fillMaxWidth().focusGroup(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(TABS, key = { i, _ -> i }) { i, t ->
                val src = remember { MutableInteractionSource() }
                val focused by src.collectIsFocusedAsState()
                val active = i == tab && query.isEmpty()
                LaunchedEffect(focused) { if (focused) { delay(TAB_DELAY_MS); selectTab(i); if (query.isNotEmpty()) query = "" } }
                Box(Modifier.focusKey("t:$i").tvFocusScale(focused, 1.06f).height(44.dp).clip(RoundedCornerShape(22.dp))
                    .background(when { focused -> pal.focus; active -> pal.accent.copy(alpha = 0.24f); else -> pal.field })
                    .border(if (focused || active) 2.dp else 1.dp, when { focused -> Color.White; active -> pal.accent; else -> pal.border }, RoundedCornerShape(22.dp))
                    .remoteClick(src, null) { selectTab(i); query = ""; focusFirstCard() }.padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                    val label = if (i == TAB_INSTALLED && installedCount > 0) "${I18n.ts(t)} ($installedCount)" else t
                    BasicText(label, style = TextStyle(color = if (focused) pal.focusText else pal.text, fontSize = 16.sp,
                        fontWeight = if (active || focused) FontWeight.Bold else FontWeight.Medium), maxLines = 1)
                }
            }
        }
    }

    @Composable
    private fun Logo(item: CatalogAppItem, installed: Boolean, mod: Modifier) {
        val c = LocalContext.current
        val dens = LocalDensity.current
        val w = with(dens) { 144.dp.roundToPx() }; val h = with(dens) { 81.dp.roundToPx() }
        val url = item.iconUrl
        if (url != null && !installed) {
            coil.compose.AsyncImage(coil.request.ImageRequest.Builder(c).data(url).size(w, h).allowHardware(true).build(), item.name, mod, contentScale = ContentScale.Fit)
            return
        }
        val bmp by produceState<ImageBitmap?>(null, item.id, installed) { value = withContext(Dispatchers.IO) { AppLogos.get(c, item, installed, w, h) } }
        Box(mod.background(Color(0x14FFFFFF))) { bmp?.let { Image(it, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) } }
    }

    @Composable
    private fun CardFrame(pal: BrowserPalette, key: String, firstAlt: Boolean, onLong: (() -> Unit)?, onClick: () -> Unit,
                          content: @Composable androidx.compose.foundation.layout.BoxScope.(focused: Boolean) -> Unit) {
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        Box(Modifier.fillMaxWidth().height(CARD_H).focusKey(key, if (firstAlt) "first" else null).tvFocusScale(focused, 1.03f)
            .clip(RoundedCornerShape(20.dp)).background(if (focused) pal.panel else pal.panel.copy(alpha = if (pal.v2) 0.75f else 0.9f))
            .border(if (focused) 3.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(20.dp))
            .remoteClick(src, onLong, onClick).padding(14.dp)) { content(focused) }
    }

    @Composable
    private fun AppCard(pal: BrowserPalette, item: CatalogAppItem, status: Status, st: DownloadState?, first: Boolean) {
        CardFrame(pal, "a:" + item.id, first, onLong = { menu(item, status, st) }, onClick = { primary(item, status, st) }) { focused ->
            Row(Modifier.fillMaxSize()) {
                Logo(item, status != Status.NOT_INSTALLED, Modifier.width(144.dp).height(81.dp).clip(RoundedCornerShape(12.dp)))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    RawText(item.name, style = TextStyle(color = pal.text, fontSize = 18.sp, fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicText(item.description, style = TextStyle(color = pal.text2, fontSize = 13.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.weight(1f))
                    SourceBadge(pal, sourceLabel(item), item.installType == InstallType.PLAY_STORE && sourceLabel(item) == "Sklep Play")
                }
            }
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth()) { ActionArea(pal, status, st, focused) }
        }
    }

    @Composable
    private fun CustomCard(pal: BrowserPalette, st: DownloadState, first: Boolean) {
        CardFrame(pal, "a:" + st.id, first, onLong = null, onClick = {
            when {
                st.active -> ApkDownloadManager.cancel(st.id)
                st.file != null && (st.phase == Phase.INSTALLING || st.phase == Phase.READY) -> TvPackageInstaller.installFile(this, st.id, st.pkg, File(st.file))
                else -> ApkDownloadManager.dismiss(st.id)
            }
        }) { focused ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(81.dp).clip(RoundedCornerShape(12.dp)).background(pal.accent.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) { FmIconBox(FmIcon.APK, pal.accent, 40) }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    RawText(st.label.ifBlank { "Aplikacja" }, style = TextStyle(color = pal.text, fontSize = 18.sp, fontWeight = FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    BasicText("Własny APK", style = TextStyle(color = pal.text2, fontSize = 13.sp))
                }
            }
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth()) { ActionArea(pal, Status.NOT_INSTALLED, st, focused, custom = true) }
        }
    }

    @Composable
    private fun SourceBadge(pal: BrowserPalette, label: String, play: Boolean) {
        Row(Modifier.padding(bottom = 46.dp).clip(RoundedCornerShape(10.dp)).background((if (play) Color(0xFF34A853) else pal.accent).copy(alpha = 0.2f))
            .padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(7.dp)) { drawCircle(if (play) Color(0xFF34A853) else pal.accent) }
            Spacer(Modifier.width(6.dp))
            BasicText(label, style = TextStyle(color = pal.text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold), maxLines = 1)
        }
    }

    /** Dolny pasek karty: przycisk stanu albo postęp pobierania z „Anuluj”. */
    @Composable
    private fun ActionArea(pal: BrowserPalette, status: Status, st: DownloadState?, focused: Boolean, custom: Boolean = false) {
        val ok = Color(0xFF22C55E)
        val err = Color(0xFFF87171)
        if (st != null && st.active) {
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val t = when (st.phase) {
                        Phase.RESOLVING -> I18n.ts("Szukam najnowszej wersji…")
                        Phase.VERIFYING -> I18n.ts("Sprawdzanie pliku…")
                        else -> (if (st.percent >= 0) "${st.percent}%  ·  " else "") + st.sizeText + "  ·  " + st.speedText
                    }
                    RawText(t, Modifier.weight(1f), style = TextStyle(color = pal.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold), maxLines = 1)
                    Box(Modifier.clip(RoundedCornerShape(14.dp)).background(if (focused) err else err.copy(alpha = 0.18f)).padding(horizontal = 12.dp, vertical = 4.dp)) {
                        BasicText("Anuluj", style = TextStyle(color = if (focused) Color.White else err, fontSize = 13.sp, fontWeight = FontWeight.Bold))
                    }
                }
                Spacer(Modifier.height(6.dp))
                val frac = if (st.percent >= 0) st.percent / 100f else 0f
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(pal.border)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(pal.focus))
                }
            }
            return
        }
        val (label, color) = when {
            st?.phase == Phase.INSTALLING -> "Instalowanie… (OK – otwórz instalator)" to pal.accent
            st?.phase == Phase.READY -> "Zainstaluj" to pal.accent
            st?.phase == Phase.FAILED -> (st.error ?: "Błąd") to err
            custom -> "Gotowe" to ok
            status == Status.INSTALLED -> "Otwórz" to ok
            status == Status.UPDATE -> "Aktualizuj" to Color(0xFFF59E0B)
            else -> "Pobierz i zainstaluj" to pal.accent
        }
        Row(Modifier.fillMaxWidth().height(38.dp).clip(RoundedCornerShape(19.dp)).background(if (focused) color else color.copy(alpha = 0.2f))
            .padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            FmIconBox(when {
                st?.phase == Phase.FAILED -> FmIcon.INFO
                status == Status.INSTALLED && st == null -> FmIcon.OPEN
                else -> FmIcon.DOWNLOAD
            }, if (focused) Color.White else color, 18)
            Spacer(Modifier.width(8.dp))
            BasicText(label, Modifier.weight(1f), style = TextStyle(color = if (focused) Color.White else pal.text, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (st?.phase == Phase.FAILED) BasicText("OK – ponów", style = TextStyle(color = if (focused) Color.White else pal.text2, fontSize = 12.sp), maxLines = 1)
        }
    }
}

private val CARD_H = 172.dp
