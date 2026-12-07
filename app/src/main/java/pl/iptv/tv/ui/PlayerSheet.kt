package pl.iptv.tv.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * (Po 7.45) Okno odtwarzacza w stylu motywu (Nowoczesny / Nowoczesny v2 – paleta, panel i karty z [CardSheet]): wiersze z rysowaną
 * ikoną ([PlayerIcon]), wartością po prawej i znacznikiem ✓ bieżącego wyboru, nagłówki sekcji, suwaki (◄ ► pilotem, − / + dotykiem)
 * i uwagi. Treść opisuje [content] – [refresh] buduje ją od nowa, kursor zostaje na wierszu o tym samym kluczu (zwijane grupy,
 * wybór w miejscu). Suwak zmienia wartość bez przebudowy okna (płynnie przy przytrzymaniu strzałki).
 * [side] – wąskie okno z prawej, prawie bez przyciemnienia (obraz widoczny przy ustawianiu kolorów).
 */
class PlayerSheet(private val a: Activity, private val title: String, private val icon: String? = null, private val side: Boolean = false,
                  private val content: Builder.() -> Unit) {
    companion object {
        const val TAG = "player_sheet"
        const val ROW = "ps:"
        const val SIDE_WIDTH_DP = 400
        const val WIDTH_DP = 520
        const val SIDE_DIM = 0.12f
        /** Otwarte okno (testy; zamykane przy wstrzymaniu ekranu). */
        @Volatile var current: PlayerSheet? = null; private set
        fun closeAll() { runCatching { current?.takeIf { !it.sticky }?.dismiss() } }
    }

    sealed class Item {
        class Header(val text: String) : Item()
        class Note(val text: String, val strong: Boolean = false) : Item()
        class Row(val key: String, val label: String, val icon: String?, val value: String, val selected: Boolean, val indent: Boolean,
                  val close: Boolean, val detail: String = "", val run: () -> Unit) : Item()
        class Slider(val key: String, val label: String, val icon: String?, val min: Int, val max: Int, val step: Int, val value: Int,
                     val format: (Int) -> String, val onChange: (Int) -> Unit) : Item()
    }

    class Builder {
        val items = ArrayList<Item>()
        fun header(text: String) { items += Item.Header(text) }
        fun note(text: String) { items += Item.Note(text) }
        /** Wyraźny komunikat (treść okna błędu / pytania) – większy, w kolorze tekstu. */
        fun message(text: String) { items += Item.Note(text, strong = true) }
        /** [close] – wybór zamyka okno (inaczej okno odświeża się w miejscu). */
        fun row(key: String, label: String, icon: String? = null, value: String = "", selected: Boolean = false, indent: Boolean = false,
                close: Boolean = true, detail: String = "", run: () -> Unit) { items += Item.Row(key, label, icon, value, selected, indent, close, detail, run) }
        fun slider(key: String, label: String, icon: String? = null, min: Int, max: Int, step: Int, value: Int, format: (Int) -> String, onChange: (Int) -> Unit) {
            items += Item.Slider(key, label, icon, min, max, step, value.coerceIn(min, max), format, onChange)
        }
    }

    private val p = CardSheet.palette()
    private val d = Dialog(a)
    private val list = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; clipToPadding = false; clipChildren = false
        setPadding(Ui.dp(CardSheet.ROOM_X_DP), Ui.dp(CardSheet.ROOM_Y_DP), Ui.dp(CardSheet.ROOM_X_DP), Ui.dp(CardSheet.ROOM_Y_DP))
    }
    private val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipToPadding = false; addView(list) }
    private var items: List<Item> = emptyList()
    /** Bieżące wartości suwaków (klucz → wartość). */
    private val sliderValues = HashMap<String, Int>()
    val isShowing: Boolean get() = d.isShowing
    /** WSTECZ / dotknięcie poza oknem (nie wybór wiersza) – np. okno błędu zamyka wtedy odtwarzacz. */
    var onCancel: (() -> Unit)? = null
    /** Okno zostaje przy wstrzymaniu ekranu (okno błędu – decyzja nadal potrzebna po powrocie). */
    var sticky = false
    fun cancel() { runCatching { d.cancel() } }
    val notes: List<String> get() = items.filterIsInstance<Item.Note>().map { it.text }

    /** Klucze wierszy i suwaków w kolejności (testy). */
    val keys: List<String> get() = items.mapNotNull { when (it) { is Item.Row -> it.key; is Item.Slider -> it.key; else -> null } }
    val headers: List<String> get() = items.filterIsInstance<Item.Header>().map { it.text }
    fun row(key: String): Item.Row? = items.filterIsInstance<Item.Row>().firstOrNull { it.key == key }
    fun sliderValue(key: String): Int? = sliderValues[key]
    val focusedKey: String? get() = (d.currentFocus?.tag as? String)?.takeIf { it.startsWith(ROW) }?.removePrefix(ROW)
    private fun view(key: String): View? = list.findViewWithTag(ROW + key)
    /** Kliknięcie wiersza / krok suwaka (testy, skróty). */
    fun click(key: String) { view(key)?.performClick() }
    fun arrow(key: String, right: Boolean) { sliderSteps[key]?.invoke(if (right) 1 else -1) }
    private val sliderSteps = HashMap<String, (Int) -> Unit>()

    fun show(focus: String? = null): PlayerSheet {
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; tag = TAG; background = CardSheet.panelBg(p); setPadding(Ui.dp(18), Ui.dp(16), Ui.dp(18), Ui.dp(14))
        }
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(8), 0, Ui.dp(8), Ui.dp(8)) }
        if (icon != null) head.addView(ImageView(a).apply { setImageDrawable(PlayerIcon(icon, android.content.res.ColorStateList.valueOf(p.accent))) },
            LinearLayout.LayoutParams(Ui.dp(24), Ui.dp(24)).apply { marginEnd = Ui.dp(12) })
        head.addView(TextView(a).apply { text = title; textSize = 19f; setTextColor(p.text); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(head)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        d.setContentView(root)
        CardSheet.window(d, a, maxWidthDp = if (side) SIDE_WIDTH_DP else WIDTH_DP)
        if (side) d.window?.let { w ->
            w.setGravity(Gravity.END or Gravity.CENTER_VERTICAL); w.setDimAmount(SIDE_DIM)
            w.attributes = w.attributes.apply { x = Ui.dp(16) }
        }
        rebuild()
        d.setOnShowListener { runCatching { I18n.attach(d.window) }; focusOn(focus) }
        d.setOnDismissListener { if (current === this) current = null }
        d.setOnCancelListener { onCancel?.invoke() }
        current?.takeIf { it !== this }?.let { runCatching { it.d.dismiss() } }
        current = this
        runCatching { d.show() }
        return this
    }

    fun dismiss() { runCatching { d.dismiss() } }

    /** Treść od nowa; kursor na wierszu [focus] (domyślnie – tam, gdzie był). */
    fun refresh(focus: String? = focusedKey) {
        if (!d.isShowing && current !== this) return
        val keeper = runCatching { Ui.parkFocus(scroll.parent as? ViewGroup) }.getOrNull()
        rebuild()
        val target = (focus?.let { view(it) }) ?: firstFocusable()
        if (keeper != null) runCatching { Ui.releaseFocus(keeper, target) }.onFailure { target?.requestFocus() } else target?.requestFocus()
    }

    private fun firstFocusable(): View? = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable }

    private fun focusOn(key: String?) {
        val selected = items.filterIsInstance<Item.Row>().firstOrNull { it.selected }?.key
        ((key ?: selected)?.let { view(it) } ?: firstFocusable())?.requestFocus()
    }

    private fun rebuild() {
        val b = Builder(); b.content(); items = b.items
        list.removeAllViews(); sliderValues.clear(); sliderSteps.clear()
        val focusables = ArrayList<View>()
        items.forEachIndexed { i, it ->
            val v = when (it) {
                is Item.Header -> TextView(a).apply { text = it.text.uppercase(); textSize = 12f; setTextColor(p.text2); letterSpacing = 0.06f
                    setTypeface(typeface, Typeface.BOLD); setPadding(Ui.dp(8), Ui.dp(if (i == 0) 2 else 12), Ui.dp(8), Ui.dp(6)) }
                is Item.Note -> TextView(a).apply { text = it.text; textSize = if (it.strong) 15f else 12.5f; setTextColor(if (it.strong) p.text else p.text2)
                    if (it.strong) setLineSpacing(Ui.dp(3).toFloat(), 1f); setPadding(Ui.dp(8), Ui.dp(6), Ui.dp(8), Ui.dp(if (it.strong) 12 else 6)) }
                is Item.Row -> rowView(it).also { r -> focusables += r }
                is Item.Slider -> sliderView(it).also { r -> focusables += r }
            }
            list.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (it is Item.Row || it is Item.Slider) bottomMargin = Ui.dp(6) })
        }
        focusables.firstOrNull()?.let { it.nextFocusUpId = it.id }
        focusables.lastOrNull()?.let { it.nextFocusDownId = it.id }
    }

    private fun card(key: String, indent: Boolean) = LinearLayout(a).apply {
        gravity = Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true; id = View.generateViewId(); tag = ROW + key
        background = CardSheet.cardBg(p); setPadding(Ui.dp(if (indent) 42 else 14), Ui.dp(10), Ui.dp(14), Ui.dp(10)); minimumHeight = Ui.dp(46)
        CardSheet.focusScale(this)
    }

    private fun iconView(name: String) = ImageView(a).apply { setImageDrawable(PlayerIcon(name, CardSheet.textColors(p))); isDuplicateParentStateEnabled = true }

    private fun rowView(r: Item.Row): View = card(r.key, r.indent).apply {
        orientation = LinearLayout.HORIZONTAL; contentDescription = r.label + (if (r.selected) ", wybrane" else "")
        r.icon?.let { addView(iconView(it), LinearLayout.LayoutParams(Ui.dp(22), Ui.dp(22)).apply { marginEnd = Ui.dp(12) }) }
        val labelTv = TextView(a).apply { text = r.label; textSize = if (r.indent) 14.5f else 15.5f; setTextColor(CardSheet.textColors(p, secondary = r.indent && !r.selected))
            isDuplicateParentStateEnabled = true; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            if (r.selected || !r.indent) setTypeface(typeface, Typeface.BOLD) }
        if (r.detail.isBlank()) addView(labelTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        else addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true
            addView(labelTv)
            addView(TextView(a).apply { text = r.detail; textSize = 12.5f; setTextColor(CardSheet.textColors(p, secondary = true)); isDuplicateParentStateEnabled = true
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (r.value.isNotBlank()) addView(TextView(a).apply { text = r.value; textSize = 13.5f; setTextColor(CardSheet.textColors(p, secondary = true)); isDuplicateParentStateEnabled = true
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.END },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = Ui.dp(10) })
        if (r.selected) addView(iconView(PlayerIcon.CHECK), LinearLayout.LayoutParams(Ui.dp(20), Ui.dp(20)).apply { marginStart = Ui.dp(10) })
        setOnClickListener { if (r.close) { dismiss(); r.run() } else { r.run(); if (d.isShowing) refresh(r.key) } }
    }

    private fun sliderView(s: Item.Slider): View = card(s.key, false).apply {
        orientation = LinearLayout.VERTICAL
        sliderValues[s.key] = s.value
        val top = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isDuplicateParentStateEnabled = true }
        s.icon?.let { top.addView(iconView(it), LinearLayout.LayoutParams(Ui.dp(22), Ui.dp(22)).apply { marginEnd = Ui.dp(12) }) }
        top.addView(TextView(a).apply { text = s.label; textSize = 15.5f; setTextColor(CardSheet.textColors(p)); isDuplicateParentStateEnabled = true; setTypeface(typeface, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valueTv = TextView(a).apply { textSize = 14f; setTextColor(CardSheet.textColors(p)); isDuplicateParentStateEnabled = true; setTypeface(typeface, Typeface.BOLD) }
        top.addView(valueTv)
        addView(top)
        val fill = View(a).apply { background = GradientDrawable().apply { cornerRadius = Ui.dp(3).toFloat(); setColor(p.accent) } }
        val rest = View(a)
        val bar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { cornerRadius = Ui.dp(3).toFloat(); setColor(Ui.withAlpha(p.text2, 0x40)) } }
        bar.addView(fill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)); bar.addView(rest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        fun show(v: Int) {
            valueTv.text = s.format(v)
            val f = if (s.max > s.min) (v - s.min).toFloat() / (s.max - s.min) else 0f
            (fill.layoutParams as LinearLayout.LayoutParams).weight = f; (rest.layoutParams as LinearLayout.LayoutParams).weight = 1f - f
            bar.requestLayout()
            contentDescription = s.label + ": " + s.format(v)
        }
        fun step(dir: Int) {
            val cur = sliderValues[s.key] ?: s.value
            val next = (cur + dir * s.step).coerceIn(s.min, s.max)
            if (next == cur) return
            sliderValues[s.key] = next; show(next); s.onChange(next)
        }
        sliderSteps[s.key] = { dir -> step(dir) }
        fun knob(sign: String, dir: Int) = TextView(a).apply { text = sign; textSize = 18f; gravity = Gravity.CENTER; setTextColor(CardSheet.textColors(p)); isDuplicateParentStateEnabled = false
            isClickable = true; isFocusable = false; setOnClickListener { step(dir) } }
        val line = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val touch = !Tutorial.isTv(a)
        if (touch) line.addView(knob("−", -1), LinearLayout.LayoutParams(Ui.dp(40), Ui.dp(36)))
        line.addView(bar, LinearLayout.LayoutParams(0, Ui.dp(6), 1f))
        if (touch) line.addView(knob("+", 1), LinearLayout.LayoutParams(Ui.dp(40), Ui.dp(36)))
        addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(if (touch) 2 else 8) })
        show(s.value)
        setOnKeyListener { _, code, e ->
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_DOWN) step(if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
            true
        }
    }
}
