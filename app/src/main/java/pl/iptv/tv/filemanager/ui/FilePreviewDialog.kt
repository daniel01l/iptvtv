package pl.iptv.tv.filemanager.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.browser.BrowserPalette
import pl.iptv.tv.filemanager.FileFormat
import pl.iptv.tv.filemanager.FileNode
import pl.iptv.tv.filemanager.FileRepository
import pl.iptv.tv.filemanager.FsPath
import pl.iptv.tv.ui.BasicText
import pl.iptv.tv.ui.RawText
import java.io.File
import java.io.InputStream

/** Pełnoekranowy podgląd w eksploratorze (jeden naraz). */
sealed interface FmPreview {
    /** Obrazy katalogu, ◄ ► – poprzedni / następny. */
    data class Images(val items: List<FileNode>, val index: Int) : FmPreview
    /** Tekst (porcjami) z prostą edycją. */
    data class Text(val doc: TextDoc) : FmPreview
}

/**
 * Bezpieczne wczytywanie obrazów: wymiary z nagłówka, `inSampleSize` (potęga 2) tak, by bitmapa nie przekraczała ekranu –
 * zdjęcie 4K / 48 Mpx zajmuje kilka MB zamiast setek (bez `OutOfMemoryError` na 2 GB RAM), obrót wg EXIF, pamięć ostatnich 3.
 */
object PreviewImages {
    const val MAX_W = 1920
    const val MAX_H = 1080
    private val cache = object : LruCache<String, Bitmap>(3) {}
    /** Wczytania z dysku (testy – sąsiednie obrazy z pamięci). */
    @Volatile var decodes = 0; private set

    private fun open(c: Context, path: String): InputStream? =
        if (FsPath.isDoc(path)) c.contentResolver.openInputStream(Uri.parse(path)) else File(path).inputStream()

    fun sampleSize(w: Int, h: Int, maxW: Int = MAX_W, maxH: Int = MAX_H): Int {
        var s = 1
        while (w / (s * 2) >= maxW || h / (s * 2) >= maxH) s *= 2
        if (w / s > maxW * 2 || h / s > maxH * 2) s *= 2
        return s
    }

    fun cached(path: String): Bitmap? = cache.get(path)

    suspend fun load(c: Context, path: String, lite: Boolean = pl.iptv.tv.ui.DevicePerformanceProfile.lite): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(path)?.let { return@withContext it }
        runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open(c, path)?.use { BitmapFactory.decodeStream(it, null, o) }
            if (o.outWidth <= 0 || o.outHeight <= 0) return@runCatching null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(o.outWidth, o.outHeight, if (lite) MAX_W / 2 else MAX_W, if (lite) MAX_H / 2 else MAX_H)
                inPreferredConfig = if (lite) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
            }
            var b = open(c, path)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return@runCatching null
            decodes++
            val deg = runCatching { open(c, path)?.use { when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90; android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0 } } ?: 0 }.getOrDefault(0)
            if (deg != 0) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
            b
        }.getOrNull()?.also { cache.put(path, it) }
    }
}

/**
 * Dokument tekstowy w podglądzie: wczytywany porcjami po [FileRepository.TEXT_CHUNK] (wielomegowe logi nie zawieszają interfejsu),
 * edycja tylko pliku wczytanego w całości i nie większego niż [EDIT_MAX].
 */
class TextDoc(val node: FileNode) {
    companion object { const val EDIT_MAX = 512 * 1024; const val LINE_MAX = 4000 }
    val lines = mutableStateListOf<String>()
    var loading by mutableStateOf(false); private set
    var eof by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var editing by mutableStateOf(false); private set
    var text by mutableStateOf("")
    var dirty by mutableStateOf(false); private set
    var size by mutableStateOf(-1L); private set
    private var next = 0L
    private var charset: String? = null
    private var tail = ""
    private var crlf = false

    val canEdit: Boolean get() = eof && (size in 0..EDIT_MAX.toLong()) && error == null

    suspend fun loadMore() {
        if (loading || eof) return
        loading = true
        try {
            val ch = FileRepository.readTextChunk(node.path, next, charset = charset)
            charset = ch.charset; next = ch.next; size = ch.fileSize
            if (lines.isEmpty() && ch.text.contains("\r\n")) crlf = true
            val all = tail + ch.text.replace("\r\n", "\n")
            val parts = all.split('\n')
            tail = if (ch.eof) "" else parts.last()
            val done = if (ch.eof) parts else parts.dropLast(1)
            lines.addAll(done.map { if (it.length > LINE_MAX) it.take(LINE_MAX) + " …" else it })
            eof = ch.eof
        } catch (e: Throwable) { error = e.message ?: "Nie można odczytać pliku" } finally { loading = false }
    }

    fun startEdit(): Boolean { if (!canEdit) return false; text = lines.joinToString("\n"); editing = true; return true }
    fun edit(t: String) { text = t; dirty = true }
    fun stopEdit() { editing = false }

    suspend fun save() {
        FileRepository.writeText(node.path, if (crlf) text.replace("\n", "\r\n") else text, charset ?: "UTF-8")
        lines.clear(); lines.addAll(text.split('\n'))
        dirty = false
    }
}

/** Podgląd pełnoekranowy (obrazy / tekst). WSTECZ obsługuje ekran eksploratora. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun FilePreviewDialog(pal: BrowserPalette, preview: FmPreview, onIndex: (Int) -> Unit, onSave: () -> Unit, onClose: () -> Unit) {
    // fokus nie wychodzi z podglądu na listę pod spodem; dotknięcia też nie przechodzą
    Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
        .focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()) {
        when (preview) {
            is FmPreview.Images -> ImagePreview(preview, onIndex)
            is FmPreview.Text -> TextPreview(pal, preview.doc, onSave, onClose)
        }
    }
}

@Composable
private fun ImagePreview(p: FmPreview.Images, onIndex: (Int) -> Unit) {
    val c = LocalContext.current
    val node = p.items[p.index]
    val focus = remember { FocusRequester() }
    var info by remember { mutableStateOf(true) }
    val bmp by produceState(PreviewImages.cached(node.path), node.path) { value = PreviewImages.load(c, node.path) }
    LaunchedEffect(p.index) {
        info = true
        // sąsiednie obrazy z wyprzedzeniem – przełączanie ◄ ► bez czekania
        p.items.getOrNull(p.index + 1)?.let { PreviewImages.load(c, it.path) }
        p.items.getOrNull(p.index - 1)?.let { PreviewImages.load(c, it.path) }
        delay(3500); info = false
    }
    Box(Modifier.fillMaxSize().background(Color.Black).focusRequester(focus).onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent e.key in listOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionCenter, Key.Enter)
        when (e.key) {
            Key.DirectionRight, Key.ChannelUp, Key.MediaNext -> { if (p.index < p.items.size - 1) onIndex(p.index + 1); true }
            Key.DirectionLeft, Key.ChannelDown, Key.MediaPrevious -> { if (p.index > 0) onIndex(p.index - 1); true }
            Key.DirectionCenter, Key.Enter -> { info = !info; true }
            else -> false
        }
    }.focusable(), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), node.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else BasicText("Wczytywanie…", style = TextStyle(color = Color.White, fontSize = 18.sp))
        if (info) Row(Modifier.align(Alignment.BottomCenter).padding(24.dp).background(Color(0xB3000000), RoundedCornerShape(16.dp))
            .padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText("${p.index + 1} / ${p.items.size}", style = TextStyle(color = Color(0xFF38BDF8), fontSize = 16.sp, fontWeight = FontWeight.Bold))
            Spacer(Modifier.width(14.dp))
            RawText(node.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Color.White, fontSize = 16.sp))
            Spacer(Modifier.width(14.dp))
            BasicText(FileFormat.size(node.size) + (if (b != null) "  •  ${b.width}×${b.height}" else "") + "   ◄ ►", style = TextStyle(color = Color(0xFFCBD5E1), fontSize = 14.sp))
        }
    }
    LaunchedEffect(Unit) { focus.requestWhenReady() }
}

@Composable
private fun TextPreview(pal: BrowserPalette, doc: TextDoc, onSave: () -> Unit, onClose: () -> Unit) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val content = remember { FocusRequester() }
    val editor = remember { FocusRequester() }
    LaunchedEffect(doc) { doc.loadMore() }
    // dociąganie kolejnej porcji, gdy lista zbliża się do końca
    val nearEnd = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let { it >= doc.lines.size - 30 } ?: false
    LaunchedEffect(nearEnd, doc.lines.size) { if (nearEnd && !doc.eof) doc.loadMore() }
    Column(Modifier.fillMaxSize().background(pal.bg).padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FmIconBox(FmIcon.TEXT, pal.accent, 28)
            Column(Modifier.weight(1f)) {
                RawText(doc.node.name + if (doc.dirty) "  •" else "", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = pal.text, fontSize = 20.sp, fontWeight = FontWeight.Bold))
                BasicText(FileFormat.size(doc.size) + "  •  ${doc.lines.size} wierszy" + (if (!doc.eof) "  •  wczytano część" else "") +
                    (if (doc.editing) "  •  edycja" else ""), style = TextStyle(color = pal.text2, fontSize = 13.sp))
            }
            if (!doc.eof) DialogButton(pal, if (doc.loading) "Wczytywanie…" else "Wczytaj więcej", primary = false, danger = false, mod = Modifier) {
                scope.launch { doc.loadMore() } }
            if (doc.editing) DialogButton(pal, "Zapisz", primary = true, danger = false, mod = Modifier) { onSave() }
            else if (doc.canEdit) DialogButton(pal, "Edytuj", primary = false, danger = false, mod = Modifier) {
                if (doc.startEdit()) scope.launch { editor.requestWhenReady() } }
            if (doc.editing) DialogButton(pal, "Podgląd", primary = false, danger = false, mod = Modifier) { doc.stopEdit(); scope.launch { content.requestWhenReady() } }
            DialogButton(pal, "Zamknij", primary = false, danger = false, mod = Modifier) { onClose() }
        }
        Spacer(Modifier.padding(top = 10.dp))
        val src = remember { MutableInteractionSource() }
        val focused by src.collectIsFocusedAsState()
        val frame = Modifier.weight(1f).fillMaxWidth().background(pal.panel.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
            .border(if (focused) 2.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(16.dp)).padding(14.dp)
        val mono = TextStyle(color = pal.text, fontSize = 15.sp, fontFamily = FontFamily.Monospace)
        when {
            doc.error != null -> Box(frame, contentAlignment = Alignment.Center) { BasicText(doc.error!!, style = TextStyle(color = Color(0xFFF87171), fontSize = 16.sp)) }
            doc.editing -> BasicTextField(doc.text, { doc.edit(it) }, textStyle = mono, cursorBrush = SolidColor(pal.focus), interactionSource = src,
                modifier = frame.focusRequester(editor))
            else -> LazyColumn(state = list, modifier = frame.focusRequester(content).onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val first = list.firstVisibleItemIndex
                val page = (list.layoutInfo.visibleItemsInfo.size - 2).coerceAtLeast(1)
                when (e.key) {
                    Key.DirectionDown -> { scope.launch { list.scrollToItem((first + 3).coerceAtMost((doc.lines.size - 1).coerceAtLeast(0))) }; true }
                    Key.DirectionUp -> if (first == 0 && list.firstVisibleItemScrollOffset == 0) false else { scope.launch { list.scrollToItem((first - 3).coerceAtLeast(0)) }; true }
                    Key.ChannelDown, Key.PageDown -> { scope.launch { list.scrollToItem((first + page).coerceAtMost((doc.lines.size - 1).coerceAtLeast(0))) }; true }
                    Key.ChannelUp, Key.PageUp -> { scope.launch { list.scrollToItem((first - page).coerceAtLeast(0)) }; true }
                    else -> false
                }
            }.focusable(interactionSource = src)) {
                itemsIndexed(doc.lines, key = null) { i, l ->
                    Row {
                        BasicText((i + 1).toString().padStart(4), style = mono.copy(color = pal.text2))
                        Spacer(Modifier.width(12.dp))
                        RawText(l, style = mono)
                    }
                }
            }
        }
    }
    LaunchedEffect(doc) { content.requestWhenReady() }
}
