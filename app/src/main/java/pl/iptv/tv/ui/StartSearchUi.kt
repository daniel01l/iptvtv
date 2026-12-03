package pl.iptv.tv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import pl.iptv.tv.data.StremioSearch
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.YtSuggest

/**
 * (Po 7.42) Pole wyszukiwania STube / Stremio z pulpitu Start. Pole na pulpicie po OK / dotknięciu staje się polem edycji
 * przypiętym do GÓRNEJ krawędzi ekranu, z podpowiedziami na żywo pod spodem – klawiatura ekranowa (zawsze od dołu) nie
 * zasłania ani wpisywanego tekstu, ani podpowiedzi (lista skraca się do miejsca nad klawiaturą).
 * Podpowiedzi: STube – historia + podpowiedzi YouTube ([YtSuggest]); Stremio – podpowiedzi i tytuły z [StremioSearch].
 * Każda zmiana tekstu unieważnia poprzednie zapytanie ([seq]) – starsza odpowiedź nigdy nie nadpisuje nowszej.
 */
object StartSearchUi {
    const val STUBE = "stube"; const val STREMIO = "stremio"
    const val HINT_STUBE = "Szukaj w STube…"; const val HINT_STREMIO = "Szukaj filmów i seriali w Stremio…"
    const val DEBOUNCE_MS = 180L
    const val MAX_ROWS = 8
    const val TAG_FIELD = "start_search_field"; const val TAG_ROW = "start_search_row"
    const val RECENT = "Ostatnio szukane"; const val LIVE = "Podpowiedzi"

    /** Klawiatura telewizorów bywa „pływająca” – nie zgłasza wysokości ani nie zmniejsza okna; zajmuje wtedy dolną część ekranu. */
    const val TV_FLOATING_IME_TOP = 0.54f

    /**
     * Dolna granica listy podpowiedzi (px od góry ekranu): nad klawiaturą. [visibleBottom] – dół widocznej części okna (okno
     * zmniejszone przez klawiaturę), [imeHeight] – wysokość zgłoszona przez system; na TV zawsze najwyżej [TV_FLOATING_IME_TOP]
     * ekranu. Czysta – testy.
     */
    fun bottomLimit(visibleBottom: Int, screenH: Int, imeShown: Boolean, imeHeight: Int, tv: Boolean): Int {
        val base = if (imeShown && imeHeight > 0) minOf(visibleBottom, screenH - imeHeight) else visibleBottom
        // TV: pływająca klawiatura nie zgłasza ani widoczności, ani wysokości – lista zawsze w górnej części ekranu (przewijana pilotem)
        return if (tv) minOf(base, (screenH * TV_FLOATING_IME_TOP).toInt()) else base
    }

    fun hint(kind: String) = if (kind == STREMIO) HINT_STREMIO else HINT_STUBE

    /** Bieżące okno i jego stan (testy). */
    @Volatile var current: Dialog? = null; private set
    @Volatile var shownRows: List<String> = emptyList(); private set
    @Volatile var shownFor: String = ""; private set
    /** Ostatnio otwarte wyniki: rodzaj → fraza. */
    @Volatile var lastOpened: Pair<String, String>? = null; private set
    /** Źródło podpowiedzi (testy podmieniają). */
    @Volatile var source: (suspend (kind: String, q: String) -> List<String>)? = null

    /** Podpowiedzi dla frazy: bez powtórzeń (bez rozróżniania wielkości liter), najwyżej [MAX_ROWS]; czysta – testy. */
    fun merge(vararg lists: List<String>): List<String> {
        val seen = HashSet<String>(); val out = ArrayList<String>()
        for (l in lists) for (x in l) { val t = x.trim(); if (t.isNotEmpty() && seen.add(t.lowercase()) && out.size < MAX_ROWS) out += t }
        return out
    }

    private suspend fun stube(q: String): List<String> {
        val own = runCatching { StubeHistory.suggestions(q, 4) }.getOrDefault(emptyList())
        if (q.trim().length < 2) return merge(own)
        return merge(own.take(2), runCatching { YtSuggest.fetch(q) }.getOrDefault(emptyList()), own)
    }

    fun open(a: android.app.Activity, kind: String, q: String) {
        val t = q.trim(); if (t.isEmpty()) return
        lastOpened = kind to t
        runCatching {
            if (kind == STREMIO) a.startActivity(Intent(a, StremioSearchActivity::class.java).putExtra(StremioSearchActivity.EXTRA_QUERY, t))
            else { a.startActivity(STubeSearchActivity.intent(a, t)); (a as? AppCompatActivity)?.lifecycleScope?.launch { runCatching { StubeHistory.addSearch(t) } } }
        }
    }

    fun show(a: AppCompatActivity, kind: String, initial: String = ""): Dialog {
        current?.let { runCatching { it.dismiss() } }
        val d0 = a.resources.displayMetrics.density
        fun px(v: Int) = (v * d0).toInt()
        val v2 = ModernV2.active
        val d = Dialog(a, android.R.style.Theme_Translucent_NoTitleBar)
        val field = EditText(a).apply {
            tag = TAG_FIELD; setSingleLine(); hint = hint(kind); textSize = 18f
            setTextColor(Ui.text); setHintTextColor(Ui.text2); background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(px(18), px(12), px(18), px(12)); setText(initial); setSelection(text.length)
        }
        val fieldBox = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = px(26).toFloat(); setColor(if (v2) 0xF20C1426.toInt() else (Ui.color("panel") and 0x00FFFFFF) or 0xF5000000.toInt())
                setStroke(px(2), if (v2) 0xFF38BDF8.toInt() else Ui.accent)
            }
            addView(TextView(a).apply { text = "🔎"; textSize = 18f; setPadding(px(18), 0, 0, 0) })
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val caption = TextView(a).apply { textSize = 12f; setTextColor(Ui.text2); setPadding(px(22), px(8), px(22), px(2)); visibility = View.GONE }
        val rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(rows) }
        val listBox = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(18).toFloat(); setColor(if (v2) 0xF20C1426.toInt() else (Ui.color("panel") and 0x00FFFFFF) or 0xF5000000.toInt()) }
            setPadding(0, px(4), 0, px(6))
            addView(caption); addView(scroll, LinearLayout.LayoutParams(-1, -2))
        }
        val panel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldBox, LinearLayout.LayoutParams(-1, -2))
            addView(listBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        }
        val root = android.widget.FrameLayout(a).apply {
            setBackgroundColor(0x99000000.toInt())
            val w = minOf(a.resources.displayMetrics.widthPixels - px(24), px(720))
            addView(panel, android.widget.FrameLayout.LayoutParams(w, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = px(if (TvResolution.isTv(a)) 28 else 12) })
            setOnClickListener { d.dismiss() }
        }
        d.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(-1, -1)
            @Suppress("DEPRECATION") setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        // lista nigdy pod klawiaturą: wysokość = widoczna część okna (nad klawiaturą) − pole − marginesy
        var imeShown = false; var imeHeight = 0
        val tv = TvResolution.isTv(a)
        val fit = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            val r = android.graphics.Rect(); root.getWindowVisibleDisplayFrame(r)
            val loc = IntArray(2); listBox.getLocationOnScreen(loc)
            val bottom = bottomLimit(r.bottom, root.height, imeShown, imeHeight, tv)
            val room = (bottom - loc[1] - caption.height - px(22)).coerceAtLeast(px(44))
            val want = rows.height.coerceAtMost(room)
            val lp = scroll.layoutParams
            if (rows.height > 0 && lp.height != want) { lp.height = want; scroll.layoutParams = lp }
        }
        root.viewTreeObserver.addOnGlobalLayoutListener(fit)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, ins ->
            val t = androidx.core.view.WindowInsetsCompat.Type.ime()
            imeShown = ins.isVisible(t); imeHeight = ins.getInsets(t).bottom
            root.post { fit.onGlobalLayout() }
            ins
        }

        var seq = 0
        var job: Job? = null
        fun go(q: String) { val t = q.trim(); if (t.isEmpty()) return; d.dismiss(); open(a, kind, t) }
        fun render(forQuery: String, list: List<String>) {
            shownRows = list; shownFor = forQuery
            rows.removeAllViews()
            caption.text = if (forQuery.isBlank()) RECENT else LIVE
            caption.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            listBox.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            val focusBg = { android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(if (v2) 0x552F80ED else Ui.accent); if (v2) setStroke(px(2), 0xFF38BDF8.toInt()) })
                addState(intArrayOf(android.R.attr.state_pressed), android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(0x33FFFFFF) })
                addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
            } }
            list.forEachIndexed { i, s ->
                rows.addView(TextView(a).apply {
                    tag = TAG_ROW; text = s; textSize = 16f; setTextColor(Ui.text); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(px(18), px(if (tv) 7 else 10), px(18), px(if (tv) 7 else 10)); isFocusable = true; isClickable = true; background = focusBg()
                    setOnClickListener { go(s) }
                    // ► przenosi podpowiedź do pola (dalsze pisanie), ▲ z pierwszej wraca do pola
                    setOnKeyListener { _, code, e ->
                        if (e.action != KeyEvent.ACTION_DOWN) false
                        else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { field.setText(s); field.setSelection(field.text.length); field.requestFocus(); true }
                        else if (code == KeyEvent.KEYCODE_DPAD_UP && i == 0) { field.requestFocus(); true }
                        else false
                    }
                }, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = px(6); rightMargin = px(6) })
            }
            scroll.layoutParams = scroll.layoutParams.apply { height = -2 }
            scroll.scrollTo(0, 0)
        }
        fun query(text: String, wait: Boolean) {
            val mine = ++seq
            job?.cancel()
            job = a.lifecycleScope.launch {
                if (wait) delay(DEBOUNCE_MS)
                val q = text.trim()
                val custom = source
                if (custom != null) { val l = custom(kind, q); if (mine == seq) render(q, merge(l)) }
                else if (kind == STREMIO) {
                    if (q.length < 2) { if (mine == seq) render(q, emptyList()); return@launch }
                    StremioSearch.search(q).collectLatest { r ->
                        if (mine != seq) return@collectLatest
                        render(q, merge(r.suggestions, (r.movies.take(5).map { it.name } + r.series.take(5).map { it.name })))
                    }
                } else { val l = stube(q); if (mine == seq) render(q, l) }
            }
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a1: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query(s?.toString().orEmpty(), wait = true) }
        })
        field.setOnEditorActionListener { _, id, e ->
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_DONE || id == EditorInfo.IME_ACTION_GO || (e != null && e.keyCode == KeyEvent.KEYCODE_ENTER && e.action == KeyEvent.ACTION_DOWN)) { go(field.text.toString()); true } else false
        }
        field.setOnKeyListener { _, code, e ->
            if (e.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN && rows.childCount > 0) { rows.getChildAt(0).requestFocus(); true } else false
        }
        d.setOnDismissListener {
            seq++; job?.cancel(); if (current === d) current = null
            runCatching { root.viewTreeObserver.removeOnGlobalLayoutListener(fit) }
            runCatching { (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0) }
        }
        d.show()
        runCatching { I18n.attach(d.window) }
        current = d
        field.requestFocus()
        field.post { runCatching { (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) } }
        query(initial, wait = false)
        return d
    }
}
