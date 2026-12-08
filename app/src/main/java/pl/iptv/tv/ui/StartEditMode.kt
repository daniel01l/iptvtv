package pl.iptv.tv.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StartLayout.Section
import java.io.File

/**
 * (Po 7.40) Tryb Edycji Pulpitu na żywo – ikona „Edytuj pulpit” na pasku stanu ekranu Start (Nowoczesny i Nowoczesny v2).
 *
 * Panel boczny (z prawej; telefon w pionie – od dołu) bez przyciemnienia tła: pulpit pod spodem jest cały czas widoczny
 * i przebudowuje się po każdej zmianie. Panel niczego nie rysuje na pulpicie sam – wyłącznie zmienia [StartLayout]
 * (zapis w [pl.iptv.tv.data.Prefs] od razu), a [StartLayout.changes] ([kotlinx.coroutines.flow.StateFlow]) zbierają:
 * lista sekcji pulpitu ([StartScreen.Sections]), pasek boczny Nowoczesnego, górne zakładki Nowoczesnego v2 i ten panel.
 *
 * Strony panelu (stos, WSTECZ – poziom wyżej): pulpit (pasek nawigacji, lista sekcji, dodawanie, kopia / import, układ
 * domyślny) → zakładki paska (kolejność ◄ ►, ukrywanie) → sekcja (kolejność, widoczność, nazwa, źródło, elementy, wygląd
 * kart) → elementy sekcji (kolejność ◄ ►, usuwanie, dodawanie). Wiersze wyboru zmieniają wartość strzałkami ◄ ► albo OK –
 * bez podokien, więc efekt widać od razu. Kursor po każdej zmianie zostaje na tym samym wierszu (klucz wiersza), a po
 * zamknięciu panelu wraca na pierwszy kafelek ostatnio edytowanej sekcji ([StartScreen.endEdit]).
 */
object StartEditMode {
    const val TITLE = "Edytuj pulpit"
    const val NAV_TITLE = "Zakładki paska nawigacji"; const val SECTIONS_HEADER = "Sekcje pulpitu"; const val NAV_HEADER = "Pasek nawigacji"
    const val BACKUP_HEADER = "Kopia i przywracanie"; const val LOOK_HEADER = "Wygląd kart"
    const val EXPORT = "Eksportuj konfigurację (JSON)"; const val IMPORT = "Importuj konfigurację"; const val RESET = "Przywróć układ domyślny"
    const val DONE = "Gotowe"
    const val BAR_TITLE = "Górny pasek pulpitu"; const val BAR_LOOK = "Wygląd pigułek"; const val BAR_CLOCK = "Zegar i data"; const val BAR_ADD = "Dodaj / wybierz pigułki"
    const val BAR_REMOVE = "Usuń z paska"; const val WIDGET_LOOK = "Styl widżetów"; const val BUTTON_LOOK = "Wygląd przycisków"; const val COVER = "Wygląd kafelka"; const val SHAPE = "Kształt kafelka"; const val CAL_AUTO = "Mecze obserwowanych w kalendarzu"
    const val CAL_VIEW = "Widok kalendarza"; const val CAL_LOOK = "Wygląd dni"; const val CAL_INFO = "Szczegóły wydarzeń"; const val CAL_SHOW = "Pokazuj: "
    const val MOVE_UP = "Przesuń w górę"; const val MOVE_DOWN = "Przesuń w dół"
    const val MOVE_EARLIER = "Przesuń wcześniej"; const val MOVE_LATER = "Przesuń dalej"
    const val VISIBLE = "Widoczna na pulpicie"; const val TAB_VISIBLE = "Widoczna na pasku"
    const val HEADER_NAME = "Nazwa nagłówka"; const val SOURCE = "Źródło sekcji"; const val ITEMS = "Elementy sekcji"
    const val SIZE = "Rozmiar kart"; const val RATIO = "Proporcje kart"; const val LAYOUT = "Układ"; const val COLUMNS = "Kolumny siatki"
    const val LABELS = "Etykiety pod kafelkami"; const val ALPHA = "Przezroczystość kart"; const val GAP = "Odstępy między kafelkami"
    const val FOCUS = "Styl obramowania fokusu"; const val STYLE_RESET = "Przywróć wygląd domyślny"; const val REMOVE = "Usuń sekcję"
    const val PICK_ITEMS = "Dodaj / wybierz elementy"; const val ITEM_REMOVE = "Usuń z sekcji"
    /** (po 7.46) Wygląd pojedynczego widżetu. */
    const val BAR_HIDE = "Ukryj górny pasek pulpitu"
    const val W_SIZE = "Rozmiar tego widżetu"; const val W_RATIO = "Proporcje tego widżetu"; const val W_SHAPE = "Kształt tego widżetu"; const val W_STYLE = "Styl tego widżetu"
    const val YES = "Tak"; const val NO = "Nie"; const val HIDDEN = "ukryta"; const val DEFAULT_NAME = "domyślna"; const val AUTO = "Automatycznie"
    const val ARROWS_HINT = "◄ ► – kolejność, OK – opcje"
    const val SEC_TABS = "Zakładki sekcji"; const val SEC_TAB_ADD = "＋ Dodaj zakładkę"
    const val TAG = "edit:"
    const val PANEL_WIDTH_DP = 400; const val PANEL_WIDTH_FRACTION = 0.42f; const val PANEL_HEIGHT_FRACTION = 0.58f; const val PANEL_ALPHA = 0xE6

    /** Otwarty panel edycji (testy). */
    @Volatile var shown: android.app.Dialog? = null; private set
    private var panel: Panel? = null

    /** Klucz wiersza pod kursorem i klucze wierszy bieżącej strony (testy). */
    val focusedRow: String? get() = (shown?.currentFocus?.tag as? String)?.removePrefix(TAG)
    val rowKeys: List<String> get() = panel?.rows?.keys?.toList() ?: emptyList()
    /** Kliknięcie wiersza [key] / strzałka na wierszu (testy – to samo co OK / ◄ ► pilotem). */
    fun click(key: String) { panel?.rows?.get(key)?.performClick() }
    fun arrow(key: String, right: Boolean) { panel?.arrows?.get(key)?.let { (l, r) -> (if (right) r else l)?.invoke() } }

    /** Otwarcie trybu edycji; [sectionId] – od razu strona tej sekcji (przytrzymanie nagłówka, „Edytuj sekcję” w menu sekcji). */
    fun open(a: ModernHomeActivity, sectionId: String? = null) {
        val cur = panel
        if (cur != null && cur.dialog.isShowing && cur.a === a) { if (sectionId != null) cur.go(Page.Sec(sectionId)); return }
        Panel(a, sectionId).show()
    }

    fun close() { panel?.dialog?.dismiss() }

    private sealed class Page {
        object Main : Page()
        object Nav : Page()
        data class Tab(val id: String) : Page()
        data class Sec(val id: String) : Page()
        data class Items(val id: String) : Page()
        data class SecTabs(val id: String) : Page()
        data class Item(val id: String, val key: String) : Page()
        object Bar : Page()
        data class BarItem(val id: String) : Page()
    }

    private class Panel(val a: ModernHomeActivity, start: String?) {
        val p = CardSheet.palette()
        val dialog = android.app.Dialog(a)
        val stack = ArrayList<Page>().apply { add(Page.Main); if (start != null && StartLayout.section(start) != null) add(Page.Sec(start)) }
        val rows = LinkedHashMap<String, View>()
        val arrows = HashMap<String, Pair<(() -> Unit)?, (() -> Unit)?>>()
        private val lastKey = HashMap<Page, String>()
        private var job: Job? = null
        private val titleTv = TextView(a).apply { textSize = 19f; setTextColor(p.text); maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTypeface(typeface, Typeface.BOLD) }
        private val subTv = TextView(a).apply { textSize = 12f; setTextColor(p.text2); maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        private val list = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; clipToPadding = false; clipChildren = false
            setPadding(Ui.dp(4), Ui.dp(4), Ui.dp(4), Ui.dp(8))
        }
        private val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipToPadding = false; addView(list) }

        private fun toast(t: String) = X25Actions.toast(a, t)
        private val screen get() = a.startScreen

        fun show() {
            val root = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(16), Ui.dp(16), Ui.dp(16), Ui.dp(12))
                // półprzezroczysty panel: v2 – szkło okien motywu, Nowoczesny – panel motywu z kryciem 90 % (pulpit prześwituje)
                background = if (ModernV2.active) CardSheet.panelBg(p)
                    else GradientDrawable().apply { setColor((p.panel and 0x00FFFFFF) or (PANEL_ALPHA shl 24)); cornerRadius = Ui.dp(20).toFloat(); setStroke(Ui.dp(1), p.specular) }
            }
            root.addView(titleTv, LinearLayout.LayoutParams(-1, -2).apply { marginStart = Ui.dp(6) })
            root.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { marginStart = Ui.dp(6); bottomMargin = Ui.dp(8) })
            root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            val frame = FrameLayout(a).apply { setPadding(Ui.dp(10), Ui.dp(10), Ui.dp(10), Ui.dp(10)); addView(root, FrameLayout.LayoutParams(-1, -1)) }
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(frame)
            dialog.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                // bez przyciemnienia – pulpit obok panelu zostaje w pełni widoczny (podgląd zmian na żywo)
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val dm = a.resources.displayMetrics
                if (dm.heightPixels > dm.widthPixels) { w.setGravity(Gravity.BOTTOM); w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (dm.heightPixels * PANEL_HEIGHT_FRACTION).toInt()) }
                else { w.setGravity(Gravity.END); w.setLayout(maxOf(Ui.dp(300), minOf(Ui.dp(PANEL_WIDTH_DP), (dm.widthPixels * PANEL_WIDTH_FRACTION).toInt())), ViewGroup.LayoutParams.MATCH_PARENT) }
            }
            dialog.setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_BACK) { if (ev.action == KeyEvent.ACTION_UP) back(); true } else false
            }
            dialog.setOnShowListener { I18n.attach(dialog.window) }
            dialog.setOnDismissListener {
                job?.cancel(); job = null
                if (shown === dialog) shown = null
                if (panel === this) panel = null
                screen.endEdit()
            }
            shown = dialog; panel = this
            screen.beginEdit((stack.last() as? Page.Sec)?.id)
            dialog.show()
            // synchronizacja na żywo: panel sam też słucha układu (zmiana z podokna – wybór aplikacji, źródła, import – odświeża stronę)
            job = a.lifecycleScope.launch { StartLayout.changes.collect { if (dialog.isShowing) render() } }
        }

        fun go(page: Page) {
            focusedKey()?.let { lastKey[stack.last()] = it }
            if (stack.last() != page) stack += page
            render(lastKey[page] ?: FIRST)
        }

        private fun back() {
            if (stack.size <= 1) { dialog.dismiss(); return }
            stack.removeAt(stack.size - 1)
            render(lastKey[stack.last()] ?: FIRST)
        }

        private fun focusedKey(): String? = (dialog.currentFocus?.tag as? String)?.takeIf { it.startsWith(TAG) }?.removePrefix(TAG)

        /** Przebudowa bieżącej strony; kursor zostaje na wierszu o tym samym kluczu ([want] – wskazany wiersz, np. po powrocie). */
        fun render(want: String? = null) {
            // strona sekcji / elementu, którego już nie ma (usunięcie, import) – poziom wyżej
            while (stack.size > 1 && !exists(stack.last())) stack.removeAt(stack.size - 1)
            val page = stack.last()
            val keep = want?.takeIf { it != FIRST } ?: if (want == FIRST) null else focusedKey()
            list.removeAllViews(); rows.clear(); arrows.clear()
            when (page) {
                Page.Main -> main()
                Page.Nav -> nav()
                is Page.Tab -> tab(page.id)
                is Page.Sec -> section(page.id)
                is Page.Items -> items(page.id)
                is Page.SecTabs -> secTabs(page.id)
                is Page.Item -> item(page.id, page.key)
                Page.Bar -> bar()
                is Page.BarItem -> barItem(page.id)
            }
            // podgląd na pulpicie: edytowana sekcja podświetlona i w polu widzenia
            when (page) {
                is Page.Sec -> screen.editTarget(page.id); is Page.Items -> screen.editTarget(page.id); is Page.SecTabs -> screen.editTarget(page.id); is Page.Item -> screen.editTarget(page.id)
                else -> Unit
            }
            fun target() = keep?.let { rows[it] } ?: rows.values.firstOrNull()
            target()?.requestFocus()
            list.post { if ((dialog.currentFocus?.tag as? String)?.startsWith(TAG) != true) target()?.requestFocus() }
        }

        private fun exists(page: Page) = when (page) {
            is Page.Sec -> StartLayout.section(page.id) != null
            is Page.Items -> StartLayout.section(page.id) != null
            is Page.SecTabs -> StartLayout.section(page.id) != null
            is Page.Item -> StartLayout.section(page.id)?.let { page.key in StartLayout.itemsOf(it) } == true
            is Page.BarItem -> page.id in StartLayout.bar()
            else -> true
        }

        // ---------------- wiersze ----------------

        private fun head(title: String, sub: String) { titleTv.text = title; subTv.text = sub; subTv.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE }

        private fun label(text: String) {
            list.addView(TextView(a).apply { this.text = text; textSize = 12f; setTextColor(p.accent); setTypeface(typeface, Typeface.BOLD); setPadding(Ui.dp(6), Ui.dp(12), 0, Ui.dp(6)) })
        }

        /**
         * Wiersz panelu: ikona, etykieta z opisem, wartość po prawej. [onLeft] / [onRight] – strzałki pilota na wierszu
         * (zmiana wartości / kolejności bez podokna); [onFocus] – wiersz pod kursorem (podgląd sekcji na pulpicie).
         */
        private fun row(key: String, icon: String?, text: String, value: String = "", desc: String = "", onLeft: (() -> Unit)? = null, onRight: (() -> Unit)? = null,
                        onFocus: (() -> Unit)? = null, onClick: () -> Unit) {
            val card = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                isFocusable = true; isClickable = true; id = View.generateViewId(); tag = TAG + key; contentDescription = if (value.isBlank()) text else "$text: $value"
                background = CardSheet.cardBg(p); setPadding(Ui.dp(12), Ui.dp(9), Ui.dp(12), Ui.dp(9))
                if (icon != null) addView(ImageView(a).apply { setImageDrawable(PlayerIcon(icon, CardSheet.textColors(p))); isDuplicateParentStateEnabled = true },
                    LinearLayout.LayoutParams(Ui.dp(20), Ui.dp(20)).apply { marginEnd = Ui.dp(12) })
                val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true }
                col.addView(TextView(a).apply { this.text = text; textSize = 14.5f; setTextColor(CardSheet.textColors(p)); isDuplicateParentStateEnabled = true
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setTypeface(typeface, Typeface.BOLD) })
                if (desc.isNotBlank()) col.addView(TextView(a).apply { this.text = desc; textSize = 11.5f; setTextColor(CardSheet.textColors(p, secondary = true)); isDuplicateParentStateEnabled = true
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                if (value.isNotBlank()) addView(TextView(a).apply {
                    this.text = if (onLeft != null || onRight != null) "‹ $value ›" else value
                    textSize = 12.5f; setTextColor(CardSheet.textColors(p, secondary = true)); isDuplicateParentStateEnabled = true
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.END
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(10) })
                setOnClickListener { onClick() }
                if (onLeft != null || onRight != null) setOnKeyListener { _, code, ev ->
                    val f = when (code) { KeyEvent.KEYCODE_DPAD_LEFT -> onLeft; KeyEvent.KEYCODE_DPAD_RIGHT -> onRight; else -> null }
                    if (f == null) false else { if (ev.action == KeyEvent.ACTION_DOWN) f(); true }
                }
                if (onFocus != null) setOnFocusChangeListener { _, has -> if (has) onFocus() }
            }
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(6) })
            rows[key] = card
            arrows[key] = onLeft to onRight
        }

        /** Wiersz wyboru: ◄ ► i OK przełączają wartość w miejscu (cyklicznie) – zmiana od razu widoczna na pulpicie. */
        private fun choice(key: String, icon: String, text: String, options: List<String>, index: Int, desc: String = "", set: (Int) -> Unit) {
            if (options.isEmpty()) return
            val i = index.coerceIn(0, options.size - 1)
            fun step(d: Int) = set((i + d + options.size) % options.size)
            row(key, icon, text, options[i], desc, onLeft = { step(-1) }, onRight = { step(1) }) { step(1) }
        }

        private fun toggle(key: String, icon: String, text: String, on: Boolean, desc: String = "", set: (Boolean) -> Unit) =
            choice(key, icon, text, listOf(NO, YES), if (on) 1 else 0, desc) { set(it == 1) }

        // ---------------- strony ----------------

        private fun main() {
            head(TITLE, "Zmiany widać od razu na pulpicie i zapisują się same")
            label(NAV_HEADER)
            row("nav", PlayerIcon.TUNE, NAV_TITLE, desc = StartLayout.navVisible().joinToString(" · ") { StartLayout.TAB_LABELS[it] ?: it }) { go(Page.Nav) }
            row("bar", PlayerIcon.TUNE, BAR_TITLE, desc = StartLayout.bar().joinToString(" · ") { I18n.ts(StartLayout.barLabel(it)) }) { go(Page.Bar) }
            label(SECTIONS_HEADER)
            val secs = StartLayout.sections()
            secs.forEach { s ->
                row("s:" + s.id, StartCustomizeUi.kindIcon(s.type), StartContent.titleOf(s), if (s.hidden) HIDDEN else "",
                    onFocus = { screen.editTarget(s.id.takeIf { !s.hidden }) }) { go(Page.Sec(s.id)) }
            }
            row("add", PlayerIcon.PLUS, StartCustomizeUi.ADD, desc = "Funkcje D-iptv Player, aplikacje, system, sport i wyniki, kalendarz") {
                StartCustomizeUi.add(a) { s -> go(Page.Sec(s.id)) }
            }
            label(BACKUP_HEADER)
            row("export", PlayerIcon.SHARE, EXPORT, desc = "Sekcje, wygląd, przypięte aplikacje, pasek nawigacji") { export() }
            row("import", PlayerIcon.DOWN, IMPORT, desc = "Z pliku kopii, schowka albo wklejonego tekstu") { restore() }
            row("reset", PlayerIcon.REFRESH, RESET, desc = "Sekcje i pasek nawigacji jak po instalacji") {
                Dialogs.confirm(a, RESET, "Przywrócić układ domyślny pulpitu i paska nawigacji? Dodane sekcje znikną (przypięte aplikacje zostają).") { StartLayout.resetAll() }
            }
            row("done", PlayerIcon.CHECK, DONE) { dialog.dismiss() }
        }

        private fun tabIcon(id: String) = when (id) {
            StartLayout.TAB_HOME -> PlayerIcon.HOME; StartLayout.TAB_LIVE -> PlayerIcon.TVSET; StartLayout.TAB_STUBE -> PlayerIcon.VIDEO
            StartLayout.TAB_STREMIO -> PlayerIcon.FILM; StartLayout.TAB_LISTS -> PlayerIcon.QUEUE; else -> PlayerIcon.CINEMA
        }

        private fun nav() {
            head(NAV_TITLE, ARROWS_HINT)
            val hidden = StartLayout.navHidden()
            StartLayout.navOrder().forEachIndexed { i, id ->
                row("t:$id", tabIcon(id), StartLayout.TAB_LABELS[id] ?: id, if (id in hidden) HIDDEN else (i + 1).toString(),
                    desc = if (id == StartLayout.TAB_VOD) "Pokazywana, gdy lista ma filmy lub seriale" else "",
                    onLeft = { StartLayout.moveTab(id, -1) }, onRight = { StartLayout.moveTab(id, 1) }) { go(Page.Tab(id)) }
            }
        }

        private fun tab(id: String) {
            head(StartLayout.TAB_LABELS[id] ?: id, NAV_TITLE)
            row("up", PlayerIcon.LEFT, MOVE_EARLIER, desc = "W lewo na górnym pasku, w górę na pasku bocznym") { StartLayout.moveTab(id, -1) }
            row("down", PlayerIcon.RIGHT, MOVE_LATER, desc = "W prawo na górnym pasku, w dół na pasku bocznym") { StartLayout.moveTab(id, 1) }
            if (id == StartLayout.TAB_HOME) row("vis", PlayerIcon.EYE, TAB_VISIBLE, YES, desc = "Zakładka Start jest zawsze widoczna") { toast("Zakładki Start nie można ukryć") }
            else toggle("vis", PlayerIcon.EYE, TAB_VISIBLE, id !in StartLayout.navHidden()) { StartLayout.setTabHidden(id, !it) }
        }

        // ---------------- górny pasek pulpitu ----------------

        private fun barIcon(id: String) = when (id) {
            StartLayout.BAR_POWER -> PlayerIcon.POWER; StartLayout.BAR_EDIT -> PlayerIcon.EDIT; StartLayout.BAR_SETTINGS -> PlayerIcon.SETTINGS
            StartLayout.BAR_SEARCH -> PlayerIcon.SEARCH; StartLayout.BAR_GUIDE -> PlayerIcon.CHAPTERS; StartLayout.BAR_APPS -> PlayerIcon.GRID
            StartLayout.BAR_SCORES -> PlayerIcon.SPORT; StartLayout.BAR_INPUTS -> PlayerIcon.TVSET; StartLayout.BAR_UPDATE -> PlayerIcon.DOWN; StartLayout.BAR_REMINDERS -> PlayerIcon.CHECK
            StartLayout.BAR_BROWSER -> PlayerIcon.SEARCH
            StartLayout.BAR_FILES -> PlayerIcon.GRID
            StartLayout.BAR_GALLERY -> PlayerIcon.PHONE
            StartLayout.BAR_APPSTORE -> PlayerIcon.DOWN
            else -> PlayerIcon.TUNE
        }

        private fun bar() {
            head(BAR_TITLE, ARROWS_HINT)
            choice("look", PlayerIcon.ASPECT, BAR_LOOK, StartLayout.BAR_LOOKS, StartLayout.barLook) { StartLayout.barLook = it }
            toggle("clock", PlayerIcon.EYE, BAR_CLOCK, StartLayout.barClock, desc = "Godzina i data z prawej strony paska") { StartLayout.barClock = it }
            toggle("hidden", PlayerIcon.EYE, BAR_HIDE, StartLayout.barHidden, desc = "Edycja pulpitu nadal pod MENU / przytrzymaniem OK na kafelku") { StartLayout.barHidden = it }
            row("pick", PlayerIcon.PLUS, BAR_ADD, desc = "Pogoda, aktualizacja, ustawienia, szukaj, program TV, wyniki… (najwyżej ${StartLayout.BAR_MAX})") {
                val before = StartLayout.bar()
                val all = StartLayout.BAR_ITEMS
                Dialogs.multi(a, BAR_TITLE, all.map { it.second }, BooleanArray(all.size) { all[it].first in before }) { checked ->
                    val on = all.filterIndexed { i, _ -> checked[i] }.map { it.first }
                    StartLayout.setBar((before.filter { it in on } + on.filter { it !in before }).take(StartLayout.BAR_MAX))
                }
            }
            StartLayout.bar().forEachIndexed { i, id ->
                row("b:$id", barIcon(id), StartLayout.barLabel(id), (i + 1).toString(),
                    onLeft = { StartLayout.moveBar(id, -1) }, onRight = { StartLayout.moveBar(id, 1) }) { go(Page.BarItem(id)) }
            }
        }

        private fun barItem(id: String) {
            head(StartLayout.barLabel(id), BAR_TITLE)
            row("up", PlayerIcon.LEFT, MOVE_EARLIER) { StartLayout.moveBar(id, -1) }
            row("down", PlayerIcon.RIGHT, MOVE_LATER) { StartLayout.moveBar(id, 1) }
            if (id == StartLayout.BAR_EDIT) row("remove", PlayerIcon.TRASH, BAR_REMOVE, desc = "Ta pigułka jest zawsze na pasku – otwiera edycję pulpitu") { toast("Pigułki „Edytuj pulpit” nie można usunąć") }
            else row("remove", PlayerIcon.TRASH, BAR_REMOVE) { StartLayout.removeBar(id) }
        }

        private fun section(id: String) {
            val s = StartLayout.section(id) ?: return
            val all = StartLayout.sections()
            val st = s.style
            head(StartContent.titleOf(s), "Sekcja ${all.indexOfFirst { it.id == id } + 1} z ${all.size}")
            row("up", PlayerIcon.UP, MOVE_UP) { StartLayout.move(id, -1) }
            row("down", PlayerIcon.DOWN, MOVE_DOWN) { StartLayout.move(id, 1) }
            row("top", PlayerIcon.UP, "Na początek pulpitu") { StartLayout.move(id, -1000) }
            row("bottom", PlayerIcon.DOWN, "Na koniec pulpitu") { StartLayout.move(id, 1000) }
            toggle("vis", PlayerIcon.EYE, VISIBLE, !s.hidden, desc = "Ukryta sekcja zachowuje całą konfigurację") { StartLayout.setHidden(id, !it) }
            row("title", PlayerIcon.EDIT, HEADER_NAME, s.title.ifBlank { DEFAULT_NAME }) {
                Dialogs.input(a, HEADER_NAME, s.title, hint = StartContent.titleOf(s.copy(title = "")), neutral = "Domyślna" to { StartLayout.setTitle(id, "") }) { StartLayout.setTitle(id, it) }
            }
            if (s.type in StartLayout.CONFIGURABLE && s.type != StartLayout.MACROS) row("source", PlayerIcon.TUNE, SOURCE, desc = StartContent.titleOf(s.copy(title = ""))) { StartCustomizeUi.configure(a, s) }
            if (s.type in StartLayout.TABBED) row("tabs", PlayerIcon.GRID, SEC_TABS, StartLayout.tabsOf(s).size.takeIf { it > 0 }?.toString() ?: NO,
                desc = StartLayout.tabsOf(s).joinToString(" · ") { StartContent.tabLabel(s, it) }.ifBlank { "Kilka źródeł w jednej sekcji – przełączane pigułkami pod nagłówkiem" }) { go(Page.SecTabs(id)) }
            if (s.type == StartLayout.CALENDAR) toggle("calauto", PlayerIcon.SPORT, CAL_AUTO, runCatching { pl.iptv.tv.data.Prefs.startCalendarAuto }.getOrDefault(true),
                desc = "Mecze obserwowanych lig i drużyn wpisywane automatycznie") { v ->
                pl.iptv.tv.data.Prefs.startCalendarAuto = v; screen.content.reloadTypes(setOf(StartLayout.CALENDAR)); render()
            }
            if (s.type == StartLayout.CALENDAR) {
                // (7.46) widok, wygląd dni, szczegóły wydarzeń i rodzaje wydarzeń – zmieniane w miejscu, kalendarz pod panelem przebudowuje się od razu
                val views = pl.iptv.tv.data.StartCalendar.VIEWS
                choice("calview", PlayerIcon.CHAPTERS, CAL_VIEW, views.map { it.second }, views.indexOfFirst { it.first == s.arg.ifBlank { pl.iptv.tv.data.StartCalendar.VIEW_WEEK } }.coerceAtLeast(0)) { v ->
                    StartLayout.setArg(id, views[v].first) }
                if (s.arg != pl.iptv.tv.data.StartCalendar.VIEW_AGENDA) {
                    choice("callook", PlayerIcon.STYLE, CAL_LOOK, StartLayout.CAL_LOOKS, st.cal, desc = "Kształt rogów ustawia „$SHAPE”, wysokość dni – „$SIZE”") { v -> StartLayout.setStyle(id) { it.copy(cal = v) } }
                    choice("calinfo", PlayerIcon.CC, CAL_INFO, StartLayout.CAL_INFO_LABELS, st.calInfo,
                        desc = "Automatycznie: od rozmiaru „Duży” i w widoku trzech dni – tytuł z programu TV i kanał (dla meczów także stacja z transmisją)") { v -> StartLayout.setStyle(id) { it.copy(calInfo = v) } }
                }
                StartLayout.CAL_KINDS.forEachIndexed { i, (_, name) ->
                    toggle("calk$i", PlayerIcon.EYE, CAL_SHOW + name, st.calHide and (1 shl i) == 0) { on ->
                        StartLayout.setStyle(id) { it.copy(calHide = if (on) it.calHide and (1 shl i).inv() else it.calHide or (1 shl i)) }
                        screen.content.reloadTypes(setOf(StartLayout.CALENDAR))
                    }
                }
            }
            if (StartLayout.hasOwnItems(s)) row("items", PlayerIcon.GRID, ITEMS, StartLayout.itemsOf(s).size.toString(), desc = "Kolejność, dodawanie i usuwanie pozycji") { go(Page.Items(id)) }

            label(LOOK_HEADER)
            fun style(f: (StartLayout.Style) -> StartLayout.Style) = StartLayout.setStyle(id, f)
            val fixed = StartLayout.layoutFixed(s.type)
            val grid = st.layout == StartLayout.LAYOUT_GRID
            val block = StartLayout.isBlock(s.type)
            val order = StartLayout.SCALE_ORDER
            if (s.type != StartLayout.SC_TABLE) choice("scale", PlayerIcon.ASPECT, SIZE, order.map { StartLayout.SCALE_LABELS[it] }, order.indexOf(st.scale).coerceAtLeast(0),
                desc = if (!block && (grid || fixed)) "W siatce rozmiar wynika z liczby kolumn" else "") { v -> style { it.copy(scale = order[v]) } }
            if (s.type == StartLayout.WIDGETS) choice("wlook", PlayerIcon.STYLE, WIDGET_LOOK, StartLayout.WIDGET_LOOKS, st.widget,
                desc = "Szkło, minimalistyczny, neon, gradient, kolor akcentu, obrys albo jasna kartka") { v -> style { it.copy(widget = v) } }
            if (s.type == StartLayout.MACROS) choice("btnlook", PlayerIcon.STYLE, BUTTON_LOOK, StartLayout.BUTTON_LOOKS, st.btn,
                desc = "Karty z opisem albo przyciski: okrągłe, pigułki, kwadratowe, kolorowe, neonowe") { v -> style { it.copy(btn = v) } }
            if (StartLayout.coverFor(s.type)) choice("cover", PlayerIcon.STYLE, COVER, StartLayout.COVER_LABELS, st.cover,
                desc = "Logo kanału / ikona aplikacji albo skrótu na całej powierzchni") { v -> style { it.copy(cover = v) } }
            if (s.type != StartLayout.SC_TABLE) choice("shape", PlayerIcon.STYLE, SHAPE, StartLayout.SHAPE_LABELS, st.shape) { v -> style { it.copy(shape = v) } }
            val ratios = StartLayout.ratiosFor(s.type)
            if (ratios.size > 1) choice("ratio", PlayerIcon.ASPECT, RATIO, ratios.map { StartLayout.RATIO_LABELS[it] }, ratios.indexOf(st.ratio).coerceAtLeast(0)) { v -> style { it.copy(ratio = ratios[v]) } }
            val counts = (StartLayout.COLUMNS_MIN..StartLayout.COLUMNS_MAX).toList()
            if (block) {
                // tabela / kalendarz: jeden blok na szerokość ekranu – bez wyboru układu
            } else if (fixed) {
                // (7.42) „Wszystkie aplikacje”: siatka (kolumny z szerokości ekranu albo własne) albo pozioma karuzela
                val car = st.layout == StartLayout.LAYOUT_CAROUSEL
                choice("layout", PlayerIcon.GRID, LAYOUT, listOf(StartLayout.LAYOUT_LABELS[1], StartLayout.LAYOUT_LABELS[0]), if (car) 1 else 0) { v ->
                    style { it.copy(layout = if (v == 1) StartLayout.LAYOUT_CAROUSEL else StartLayout.LAYOUT_ROW) } }
                if (!car)
                // „Wszystkie aplikacje” – zawsze siatka: kolumny z szerokości ekranu albo własna liczba
                choice("cols", PlayerIcon.GRID, COLUMNS, listOf(AUTO) + counts.map { it.toString() }, if (grid) counts.indexOf(st.columns) + 1 else 0) { v ->
                    style { if (v == 0) it.copy(layout = StartLayout.LAYOUT_ROW) else it.copy(layout = StartLayout.LAYOUT_GRID, columns = counts[v - 1]) }
                }
            } else {
                choice("layout", PlayerIcon.GRID, LAYOUT, StartLayout.LAYOUT_LABELS, st.layout) { v -> style { it.copy(layout = v) } }
                if (grid) choice("cols", PlayerIcon.GRID, COLUMNS, counts.map { it.toString() }, counts.indexOf(st.columns).coerceAtLeast(0),
                    desc = "Telefon w pionie – najwyżej 3 kolumny") { v -> style { it.copy(columns = counts[v]) } }
            }
            if (!block) toggle("labels", PlayerIcon.CC, LABELS, st.labels) { v -> style { it.copy(labels = v) } }
            if (!block) choice("alpha", PlayerIcon.EYE, ALPHA, StartLayout.ALPHAS.map { if (it >= 100) "Brak" else "${100 - it}%" }, st.alpha,
                desc = "Karta pod kursorem jest zawsze w pełni widoczna") { v -> style { it.copy(alpha = v) } }
            if (!block) choice("gap", PlayerIcon.TUNE, GAP, StartLayout.GAP_LABELS, st.gap) { v -> style { it.copy(gap = v) } }
            if (s.type != StartLayout.SC_TABLE) choice("focus", PlayerIcon.STAR, FOCUS, StartLayout.FOCUS_LABELS, st.focus) { v -> style { it.copy(focus = v) } }
            choice("head", PlayerIcon.EDIT, "Nagłówek sekcji", StartLayout.HEAD_LABELS, st.head, desc = "Rozmiar nazwy sekcji albo sekcja bez nagłówka") { v -> style { it.copy(head = v) } }
            choice("dot", PlayerIcon.STYLE, "Kolor znacznika nagłówka", StartLayout.DOT_LABELS, st.dot) { v -> style { it.copy(dot = v) } }
            if (!block) choice("max", PlayerIcon.TUNE, "Limit kafelków", StartLayout.LIMITS.map { if (it == 0) "Bez limitu" else it.toString() }, StartLayout.LIMITS.indexOf(st.max).coerceAtLeast(0),
                desc = "Mniej kafelków – krótsza sekcja i szybszy pulpit na słabszych urządzeniach") { v -> style { it.copy(max = StartLayout.LIMITS[v]) } }
            row("style_all", PlayerIcon.STYLE, "Zastosuj ten wygląd do wszystkich sekcji", desc = "Rozmiar, proporcje, kształt, odstępy, fokus i nagłówek") {
                Dialogs.confirm(a, "Zastosuj ten wygląd do wszystkich sekcji", "Wygląd sekcji „${StartContent.titleOf(s)}” zastąpi wygląd pozostałych sekcji pulpitu.") { StartLayout.styleToAll(id) }
            }
            if (s.type in StartLayout.MULTI) row("dup", PlayerIcon.PLUS, "Duplikuj sekcję", desc = "Kopia ze źródłem, elementami i wyglądem – pod tą sekcją") {
                StartLayout.duplicate(id)?.let { go(Page.Sec(it.id)) } ?: toast("Nie można dodać kolejnej sekcji")
            }
            if (!st.isDefault) row("style_reset", PlayerIcon.REFRESH, STYLE_RESET) { style { StartLayout.DEFAULT_STYLE }; render("scale") }
            row("remove", PlayerIcon.TRASH, REMOVE, desc = "Sekcję można też tylko ukryć") {
                Dialogs.confirm(a, REMOVE, "Usunąć sekcję „${StartContent.titleOf(s)}” z pulpitu?") { StartLayout.remove(id) }
            }
        }

        private fun itemLabel(s: Section, key: String): String = when {
            s.type == StartLayout.MIX -> s.names[key] ?: StartLayout.mixLabel(key) { id -> screen.appsNow.firstOrNull { it.id == id }?.label }
            s.type == StartLayout.MACROS -> StartLayout.macroLabel(key) { k -> Repository.byKey(k)?.name }
            s.type == StartLayout.WIDGETS -> StartLayout.widgetLabel(key)
            s.type == StartLayout.FAV || s.type == StartLayout.APP_GROUP -> screen.appsNow.firstOrNull { it.id == key }?.label ?: key.substringBefore('/')
            s.type in StartLayout.WITH_ITEMS -> StartLayout.sysLabel(key)
            else -> Repository.byKey(key)?.name ?: key
        }

        private fun itemIcon(s: Section) = when {
            s.type == StartLayout.FAV || s.type == StartLayout.APP_GROUP -> PlayerIcon.GRID
            s.type in StartLayout.WITH_ITEMS -> PlayerIcon.SETTINGS
            else -> PlayerIcon.TVSET
        }

        private fun pickItems(s: Section) {
            when {
                s.type == StartLayout.FAV -> screen.addApps()
                s.type == StartLayout.APP_GROUP -> screen.pickGroupApps(s)
                s.type == StartLayout.MIX -> StartCustomizeUi.mixAdd(a, s.id)
                s.type == StartLayout.MACROS -> StartCustomizeUi.macroPick(a, s.id)
                s.type == StartLayout.WIDGETS -> {
                    val before = StartLayout.itemsOf(s)
                    val keys = StartLayout.WIDGET_ITEMS.map { it.first }
                    Dialogs.multi(a, "Widżety", StartLayout.WIDGET_ITEMS.map { it.second }, BooleanArray(keys.size) { keys[it] in before }) { checked ->
                        val on = keys.filterIndexed { i, _ -> checked[i] }
                        if (on.isEmpty()) toast("Sekcja musi mieć co najmniej jeden element") else StartLayout.setItems(s.id, before.filter { it in on } + on.filter { it !in before })
                    }
                }
                s.type in StartLayout.WITH_ITEMS -> {
                    val before = StartLayout.itemsOf(s)
                    val all = StartLayout.sysItems()
                    val keys = all.map { it.first }
                    Dialogs.multi(a, StartContent.titleOf(s), all.map { it.second }, BooleanArray(keys.size) { keys[it] in before }) { checked ->
                        val on = keys.filterIndexed { i, _ -> checked[i] }
                        if (on.isEmpty()) toast("Sekcja musi mieć co najmniej jeden element") else StartLayout.setItems(s.id, before.filter { it in on } + on.filter { it !in before })
                    }
                }
                else -> StartCustomizeUi.configure(a, s)
            }
        }

        private fun items(id: String) {
            val s = StartLayout.section(id) ?: return
            val list = StartLayout.itemsOf(s)
            head(StartContent.titleOf(s), "$ITEMS · $ARROWS_HINT")
            row("pick", PlayerIcon.PLUS, PICK_ITEMS) { pickItems(s) }
            val icon = itemIcon(s)
            list.forEachIndexed { i, key ->
                row("i:$key", icon, itemLabel(s, key), (i + 1).toString(),
                    onLeft = { StartLayout.moveItem(id, key, -1) }, onRight = { StartLayout.moveItem(id, key, 1) }) { go(Page.Item(id, key)) }
            }
        }

        /** (Po 7.43) Zakładki sekcji: dodawanie źródeł pasujących do rodzaju sekcji, kolejność ◄ ►, OK – menu zakładki. */
        private fun secTabs(id: String) {
            val s = StartLayout.section(id) ?: return
            val tabs = s.tabs.ifEmpty { listOf(s.arg) }
            head(StartContent.titleOf(s), "$SEC_TABS · $ARROWS_HINT")
            row("tabadd", PlayerIcon.PLUS, SEC_TAB_ADD, desc = "Kolejne źródło tej sekcji jako zakładka (najwyżej ${StartLayout.TAB_MAX})") {
                StartCustomizeUi.pickTab(a, s) { arg -> if (!StartLayout.addSectionTab(id, arg)) toast("Ta zakładka już jest albo osiągnięto limit") }
            }
            tabs.forEachIndexed { i, arg ->
                row("tb:$arg", if (arg == s.arg) PlayerIcon.PLAY else PlayerIcon.GRID, StartContent.tabLabel(s, arg), (i + 1).toString(),
                    desc = if (arg == s.arg) "Zakładka pokazywana teraz" else "",
                    onLeft = { StartLayout.moveSectionTab(id, arg, -1) }, onRight = { StartLayout.moveSectionTab(id, arg, 1) }) {
                    CardSheet.actions(a, StartContent.tabLabel(s, arg), listOfNotNull(
                        CardSheet.Action("Pokaż tę zakładkę", PlayerIcon.PLAY) { StartLayout.selectSectionTab(id, arg) }.takeIf { s.tabs.isNotEmpty() && arg != s.arg },
                        CardSheet.Action("Na początek", PlayerIcon.UP) { StartLayout.moveSectionTab(id, arg, -1000) }.takeIf { s.tabs.isNotEmpty() },
                        CardSheet.Action("Na koniec", PlayerIcon.DOWN) { StartLayout.moveSectionTab(id, arg, 1000) }.takeIf { s.tabs.isNotEmpty() },
                        CardSheet.Action("Zmień źródło zakładki", PlayerIcon.TUNE) {
                            StartCustomizeUi.pickTab(a, s) { n -> if (s.tabs.isEmpty()) StartLayout.setArg(id, n) else { StartLayout.selectSectionTab(id, arg); StartLayout.setArg(id, n) } } },
                        CardSheet.Action("Usuń zakładkę", PlayerIcon.TRASH) { StartLayout.removeSectionTab(id, arg) }.takeIf { s.tabs.isNotEmpty() }))
                }
            }
        }

        private fun item(id: String, key: String) {
            val s = StartLayout.section(id) ?: return
            head(itemLabel(s, key), StartContent.titleOf(s))
            row("up", PlayerIcon.LEFT, MOVE_EARLIER, desc = "W lewo w karuzeli, wcześniej w siatce") { StartLayout.moveItem(id, key, -1) }
            row("down", PlayerIcon.RIGHT, MOVE_LATER, desc = "W prawo w karuzeli, dalej w siatce") { StartLayout.moveItem(id, key, 1) }
            row("first", PlayerIcon.UP, "Na początek sekcji") { StartLayout.moveItem(id, key, -1000) }
            row("last", PlayerIcon.DOWN, "Na koniec sekcji") { StartLayout.moveItem(id, key, 1000) }
            if (s.type == StartLayout.MIX) row("rename", PlayerIcon.EDIT, StartScreen.TILE_RENAME, s.names[key] ?: DEFAULT_NAME) {
                Dialogs.input(a, StartScreen.TILE_RENAME, s.names[key].orEmpty(), hint = StartLayout.mixLabel(key), neutral = "Domyślna" to { StartLayout.setName(id, key, "") }) { StartLayout.setName(id, key, it) }
            }
            // (po 7.46) widżet: własny rozmiar, proporcje, kształt i styl (inne niż reszta sekcji)
            if (s.type == StartLayout.WIDGETS) {
                val L = StartLayout
                val il = s.looks[key] ?: StartLayout.ItemLook()
                fun opts(l: List<String>) = listOf(L.INHERIT) + l
                choice("wsize", PlayerIcon.ASPECT, W_SIZE, opts(L.ITEM_SIZES.map { it.first }), il.size + 1) { v -> L.setLook(id, key) { it.copy(size = v - 1) } }
                choice("wratio", PlayerIcon.ASPECT, W_RATIO, opts(L.ITEM_RATIOS.map { it.first }), il.ratio + 1) { v -> L.setLook(id, key) { it.copy(ratio = v - 1) } }
                choice("wshape", PlayerIcon.ASPECT, W_SHAPE, opts(L.SHAPE_LABELS), il.shape + 1) { v -> L.setLook(id, key) { it.copy(shape = v - 1) } }
                choice("wstyle", PlayerIcon.STYLE, W_STYLE, opts(L.WIDGET_LOOKS), il.look + 1) { v -> L.setLook(id, key) { it.copy(look = v - 1) } }
            }
            row("remove", PlayerIcon.TRASH, ITEM_REMOVE) {
                if ((s.type in StartLayout.WITH_ITEMS || s.type == StartLayout.MACROS) && s.type != StartLayout.APP_GROUP && s.type != StartLayout.MIX && StartLayout.itemsOf(s).size <= 1) toast("Sekcja musi mieć co najmniej jeden element")
                else StartLayout.removeItem(id, key)
            }
        }

        // ---------------- kopia konfiguracji ----------------

        private fun backupFile() = File(a.getExternalFilesDir(null) ?: a.filesDir, StartLayout.EXPORT_FILE)
        private fun clipboard() = a.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        private fun export() {
            val json = StartLayout.exportJson()
            val file = runCatching { backupFile().also { it.writeText(json) } }.getOrNull()
            val copied = runCatching { clipboard()?.setPrimaryClip(ClipData.newPlainText("D-iptv Player", json)) }.isSuccess
            val msg = (if (file != null) "Zapisano kopię konfiguracji pulpitu:" + "\n" + file.absolutePath else "Nie udało się zapisać pliku kopii.") +
                (if (copied) "\n\n" + "Treść kopii skopiowano też do schowka." else "")
            val b = Ui.dialog(a).setTitle(EXPORT).setMessage(msg).setPositiveButton("OK", null)
            if (!TvResolution.isTv(a)) b.setNeutralButton("Udostępnij") { _, _ -> ShareLinks.share(a, "D-iptv Player – pulpit", json) }
            b.show()
        }

        private fun restore() {
            val file = backupFile()
            val clip = runCatching { clipboard()?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(a)?.toString() }.getOrNull().orEmpty()
            val acts = ArrayList<CardSheet.Action>()
            if (file.exists()) acts += CardSheet.Action("Z pliku kopii", PlayerIcon.DOWN, description = file.name) { applyImport(runCatching { file.readText() }.getOrDefault("")) }
            if (clip.contains(StartLayout.EXPORT_FORMAT)) acts += CardSheet.Action("Ze schowka", PlayerIcon.CHECK, description = "Skopiowana kopia konfiguracji") { applyImport(clip) }
            acts += CardSheet.Action("Wklej tekst kopii…", PlayerIcon.EDIT, description = "Treść pliku JSON z innego urządzenia") {
                Dialogs.input(a, IMPORT, "", hint = "{ \"format\": \"${StartLayout.EXPORT_FORMAT}\" … }") { applyImport(it) }
            }
            CardSheet.actions(a, IMPORT, acts)
        }

        private fun applyImport(text: String) {
            if (!text.contains(StartLayout.EXPORT_FORMAT)) { toast("To nie jest kopia konfiguracji pulpitu"); return }
            Dialogs.confirm(a, IMPORT, "Zastąpić bieżący układ pulpitu konfiguracją z kopii?") {
                toast(if (StartLayout.importJson(text)) "Wczytano konfigurację pulpitu" else "To nie jest kopia konfiguracji pulpitu")
            }
        }
    }

    private const val FIRST = "\u0000first"
}
