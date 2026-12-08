package pl.iptv.tv.filemanager.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pl.iptv.tv.browser.BrowserPalette
import pl.iptv.tv.ui.BasicText
import pl.iptv.tv.ui.RawText
import pl.iptv.tv.ui.theme.tvFocusScale

/** Pozycja menu kontekstowego. */
data class FmAction(val key: String, val label: String, val icon: FmIcon, val detail: String = "", val danger: Boolean = false, val run: () -> Unit)

/** Nakładki eksploratora (zawsze jedna naraz). */
sealed interface FmOverlay {
    /** Menu kontekstowe pod D-pad (panel z prawej). */
    data class Actions(val title: String, val subtitle: String, val icon: FmIcon, val items: List<FmAction>) : FmOverlay
    /** Wybór jednej z opcji (sortowanie). */
    data class Choice(val title: String, val options: List<String>, val selected: Int, val onPick: (Int) -> Unit) : FmOverlay
    /** Potwierdzenie (usuwanie – [danger]). */
    data class Confirm(val title: String, val message: String, val okLabel: String, val danger: Boolean, val onOk: () -> Unit,
                       val extra: FmAction? = null) : FmOverlay
    /** Pole tekstowe (nowy folder, zmiana nazwy, nazwa ZIP). */
    data class Input(val title: String, val initial: String, val okLabel: String, val selectUntilDot: Boolean, val onOk: (String) -> Unit) : FmOverlay
    /** Lista „klucz: wartość” liczona w tle (właściwości). */
    data class Info(val title: String, val load: suspend () -> List<Pair<String, String>>) : FmOverlay
    /** (etap 3) Kod QR (wysyłanie plików z telefonu). */
    data class Qr(val title: String, val url: String, val text: String, val bitmap: android.graphics.Bitmap) : FmOverlay
}

/** Wspólne: przytrzymanie OK (≥ [LONG_PRESS_MS]) albo MENU → [onLong]; krótkie OK → [onClick]. Dotyk – `combinedClickable`. */
const val LONG_PRESS_MS = 550L

private class PressState { var down = false; var fired = false; var job: Job? = null; var menuDown = false }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.remoteClick(src: MutableInteractionSource, onLong: (() -> Unit)?, onClick: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val st = remember { PressState() }
    return this.onPreviewKeyEvent { e ->
        val k = e.key
        if (k == Key.Menu && onLong != null) {
            if (e.type == KeyEventType.KeyDown) st.menuDown = true
            else if (e.type == KeyEventType.KeyUp && st.menuDown) { st.menuDown = false; onLong() }
            return@onPreviewKeyEvent true
        }
        if (k != Key.DirectionCenter && k != Key.Enter && k != Key.NumPadEnter) return@onPreviewKeyEvent false
        when (e.type) {
            KeyEventType.KeyDown -> {
                if (e.nativeKeyEvent.repeatCount == 0) {
                    st.down = true; st.fired = false; st.job?.cancel()
                    if (onLong != null) st.job = scope.launch { delay(LONG_PRESS_MS); if (st.down) { st.fired = true; onLong() } }
                }
                true
            }
            KeyEventType.KeyUp -> {
                st.job?.cancel()
                val wasDown = st.down; st.down = false
                if (wasDown && !st.fired) onClick()
                st.fired = false
                true
            }
            else -> false
        }
    }.combinedClickable(interactionSource = src, indication = null, onLongClick = onLong, onClick = onClick)
}

/** Nakładka: przyciemnienie + panel. Fokus nie wychodzi poza nakładkę (D-pad), WSTECZ obsługuje ekran. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FileActionMenuOverlay(pal: BrowserPalette, overlay: FmOverlay, onClose: () -> Unit) {
    val first = remember(overlay) { FocusRequester() }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClose() }) {
        val panel = Modifier.background(pal.panel.copy(alpha = 0.98f), RoundedCornerShape(24.dp))
            .border(1.dp, pal.border, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
            .focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()
        when (overlay) {
            is FmOverlay.Actions -> Column(panel.align(Alignment.CenterEnd).padding(end = 24.dp).widthIn(max = 440.dp).fillMaxHeight(0.92f).padding(vertical = 18.dp)) {
                Header(pal, overlay.icon, overlay.title, overlay.subtitle)
                LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(overlay.items, key = { _, a -> a.key }) { i, a ->
                        MenuRow(pal, a.icon, a.label, a.detail, a.danger, selected = false,
                            mod = if (i == 0) Modifier.focusRequester(first) else Modifier) { onClose(); a.run() }
                    }
                }
            }
            is FmOverlay.Choice -> Column(panel.align(Alignment.CenterEnd).padding(end = 24.dp).widthIn(max = 420.dp).padding(vertical = 18.dp)) {
                Header(pal, FmIcon.SORT, overlay.title, "")
                Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    overlay.options.forEachIndexed { i, o ->
                        MenuRow(pal, if (i == overlay.selected) FmIcon.CHECK else FmIcon.SORT, o, "", false, selected = i == overlay.selected,
                            mod = if (i == overlay.selected) Modifier.focusRequester(first) else Modifier) { onClose(); overlay.onPick(i) }
                    }
                }
            }
            is FmOverlay.Confirm -> Column(panel.align(Alignment.Center).widthIn(max = 560.dp).padding(26.dp)) {
                BasicText(overlay.title, style = TextStyle(color = pal.text, fontSize = 22.sp, fontWeight = FontWeight.Bold))
                Spacer(Modifier.height(12.dp))
                BasicText(overlay.message, style = TextStyle(color = pal.text2, fontSize = 16.sp), modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()))
                Spacer(Modifier.height(22.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DialogButton(pal, "Anuluj", primary = false, danger = false, mod = if (overlay.danger) Modifier.focusRequester(first) else Modifier) { onClose() }
                    overlay.extra?.let { x -> DialogButton(pal, x.label, primary = false, danger = false, mod = Modifier) { onClose(); x.run() } }
                    DialogButton(pal, overlay.okLabel, primary = true, danger = overlay.danger, mod = if (!overlay.danger) Modifier.focusRequester(first) else Modifier) { onClose(); overlay.onOk() }
                }
            }
            is FmOverlay.Input -> Column(panel.align(Alignment.Center).widthIn(min = 420.dp, max = 600.dp).padding(26.dp)) {
                BasicText(overlay.title, style = TextStyle(color = pal.text, fontSize = 22.sp, fontWeight = FontWeight.Bold))
                Spacer(Modifier.height(16.dp))
                val dot = overlay.initial.lastIndexOf('.')
                var value by remember { mutableStateOf(TextFieldValue(overlay.initial, TextRange(0, if (overlay.selectUntilDot && dot > 0) dot else overlay.initial.length))) }
                val src = remember { MutableInteractionSource() }
                val focused by src.collectIsFocusedAsState()
                val submit = { if (value.text.isNotBlank()) { onClose(); overlay.onOk(value.text.trim()) } }
                BasicTextField(value, { value = it }, singleLine = true, interactionSource = src,
                    textStyle = TextStyle(color = pal.text, fontSize = 19.sp), cursorBrush = SolidColor(pal.focus),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(first).background(pal.field, RoundedCornerShape(14.dp))
                        .border(if (focused) 2.dp else 1.dp, if (focused) pal.focus else pal.border, RoundedCornerShape(14.dp)).padding(horizontal = 16.dp, vertical = 14.dp))
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DialogButton(pal, "Anuluj", primary = false, danger = false, mod = Modifier) { onClose() }
                    DialogButton(pal, overlay.okLabel, primary = true, danger = false, mod = Modifier) { submit() }
                }
            }
            is FmOverlay.Qr -> Column(panel.align(Alignment.Center).widthIn(max = 640.dp).padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText(overlay.title, style = TextStyle(color = pal.text, fontSize = 22.sp, fontWeight = FontWeight.Bold))
                Spacer(Modifier.height(14.dp))
                androidx.compose.foundation.Image(overlay.bitmap.asImageBitmap(), "QR", Modifier.size(220.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(8.dp))
                Spacer(Modifier.height(14.dp))
                BasicText(overlay.text, style = TextStyle(color = pal.text2, fontSize = 15.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
                Spacer(Modifier.height(18.dp))
                DialogButton(pal, "Zamknij", primary = true, danger = false, mod = Modifier.focusRequester(first)) { onClose() }
            }
            is FmOverlay.Info -> Column(panel.align(Alignment.Center).widthIn(min = 460.dp, max = 680.dp).padding(26.dp)) {
                RawText(overlay.title, style = TextStyle(color = pal.text, fontSize = 22.sp, fontWeight = FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(14.dp))
                val lines by produceState<List<Pair<String, String>>?>(null, overlay) { value = runCatching { overlay.load() }.getOrElse { listOf("Błąd" to (it.message ?: "")) } }
                val l = lines
                if (l == null) BasicText("Liczenie…", style = TextStyle(color = pal.text2, fontSize = 16.sp))
                else Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((k, v) in l) Row {
                        BasicText(k, style = TextStyle(color = pal.text2, fontSize = 15.sp), modifier = Modifier.width(170.dp))
                        BasicText(v, style = TextStyle(color = pal.text, fontSize = 15.sp), modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(20.dp))
                DialogButton(pal, "Zamknij", primary = true, danger = false, mod = Modifier.focusRequester(first)) { onClose() }
            }
        }
    }
    LaunchedEffect(overlay) { first.requestWhenReady() }
}

@Composable
private fun Header(pal: BrowserPalette, icon: FmIcon, title: String, subtitle: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        FmIconBox(icon, pal.accent, 30)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            RawText(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = pal.text, fontSize = 19.sp, fontWeight = FontWeight.Bold))
            if (subtitle.isNotEmpty()) BasicText(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = pal.text2, fontSize = 13.sp))
        }
    }
}

@Composable
fun MenuRow(pal: BrowserPalette, icon: FmIcon, label: String, detail: String, danger: Boolean, selected: Boolean, mod: Modifier, run: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val danger2 = Color(0xFFF87171)
    val fg = when { focused -> pal.focusText; danger -> danger2; else -> pal.text }
    Row(mod.fillMaxWidth().tvFocusScale(focused, 1.02f).clip(RoundedCornerShape(14.dp))
        .background(when { focused -> pal.focus; selected -> pal.accent.copy(alpha = 0.2f); else -> Color.Transparent })
        .remoteClick(src, null, run).padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        FmIconBox(icon, if (focused) pal.focusText else if (danger) danger2 else pal.text2, 22)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            BasicText(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = fg, fontSize = 17.sp, fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal))
            if (detail.isNotEmpty()) BasicText(detail, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (focused) pal.focusText.copy(alpha = 0.8f) else pal.text2, fontSize = 13.sp))
        }
    }
}

@Composable
fun DialogButton(pal: BrowserPalette, label: String, primary: Boolean, danger: Boolean, mod: Modifier, run: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val base = when { danger -> Color(0xFFDC2626); primary -> pal.accent; else -> pal.field }
    Box(mod.tvFocusScale(focused, 1.05f).height(48.dp).clip(RoundedCornerShape(24.dp))
        .background(if (focused) (if (danger) Color(0xFFEF4444) else pal.focus) else base)
        .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else pal.border, RoundedCornerShape(24.dp))
        .remoteClick(src, null, run).padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        BasicText(label, maxLines = 1, style = TextStyle(color = if (focused) (if (danger) Color.White else pal.focusText) else if (primary || danger) Color.White else pal.text,
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
    }
}

/** Prośba o fokus ponawiana co klatkę (element może powstać w kolejnej klatce). */
suspend fun FocusRequester.requestWhenReady(frames: Int = 30): Boolean {
    repeat(frames) {
        if (runCatching { requestFocus() }.isSuccess) return true
        androidx.compose.runtime.withFrameNanos { }
    }
    return false
}

