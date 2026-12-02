package pl.iptv.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import pl.iptv.tv.data.StremioMetaPreview
import pl.iptv.tv.data.StremioSearch

/**
 * (7.39) Wyszukiwarka Stremio – osobne okno z wynikami na żywo:
 *  - pole frazy (klawiatura systemowa; telefon i TV), pod nim podpowiedzi na żywo – tytuły po polsku i po angielsku
 *    ([StremioSearch.Results.suggestions]; OK / dotknięcie wpisuje tytuł);
 *  - zakładki „Filmy (N)” / „Seriale (N)” na górze – pierwsza ta, której dotyczy fraza (trafniejszy pierwszy wynik);
 *  - siatka plakatów: najtrafniejsze pierwsze, części jednej serii filmów obok siebie (najnowsza z lewej), serial jako jeden
 *    kafelek z podpisem „rok pierwszego sezonu • liczba sezonów” (liczba dociągana w tle).
 * Fraza: `debounce` → `flatMapLatest` (nowa litera anuluje poprzednie zapytania), wyniki z pamięci od razu. Siatka po każdej
 * zmianie wyników wraca na początek; układ (liczba kolumn) liczony z szerokości – TV, telefon poziomo i pionowo.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class StremioSearchActivity : BaseActivity() {
    override val pausesLiveTv = true
    override val v2ModuleTitle: String? get() = "Stremio • Szukaj"

    private lateinit var field: EditText
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView
    private lateinit var hints: LinearLayout
    private lateinit var hintScroll: HorizontalScrollView
    private lateinit var tabMovies: TextView
    private lateinit var tabSeries: TextView
    private val adapter = StremioPosterAdapter()
    private val query = MutableStateFlow("")
    private var seasonsJob: Job? = null

    /** Ostatnie wyniki, wybrana zakładka („movie” / „series”) i czy wybrał ją użytkownik (testy). */
    var results = StremioSearch.Results(); private set
    var type = "movie"; private set
    private var typePicked = false
    val tiles: List<StremioTile> get() = adapter.items
    val suggestionViews: List<View> get() = (0 until hints.childCount).map(hints::getChildAt)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StremioSearch.hidden = { a, c -> StremioActivity.isHiddenCatalog(a, c) }
        setThemedContent(build())
        intent.getStringExtra(EXTRA_TYPE)?.takeIf { it == "movie" || it == "series" }?.let { type = it; typePicked = true }
        val q = savedInstanceState?.getString("q") ?: intent.getStringExtra(EXTRA_QUERY).orEmpty()
        if (q.isNotBlank()) { field.setText(q); field.setSelection(q.length); query.value = q }
        adapter.onClick = { t -> open(t.meta) }
        refreshTabs()
        field.post { field.requestFocus(); if (q.isBlank()) showKeyboard() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                query.map { it.trim() }.debounce { if (it.length < StremioSearch.MIN_CHARS || StremioSearch.cached(it) != null) 0L else StremioSearch.DEBOUNCE_MS }
                    .distinctUntilChanged().flatMapLatest { StremioSearch.search(it) }.collect { render(it) }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("q", query.value) }

    private fun build(): View {
        val narrow = resources.configuration.screenWidthDp < 600
        val side = Ui.dp(if (narrow) 12 else 28)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(side, Ui.dp(if (narrow) 10 else 16), side, Ui.dp(4)) }
        field = EditText(this).apply {
            hint = HINT; tag = "field"; setSingleLine(); textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(Ui.dp(18), Ui.dp(11), Ui.dp(18), Ui.dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query.value = s?.toString().orEmpty() }
            })
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { hideKeyboard(); focusFirstResult(); true } else false
            }
        }
        root.addView(field, LinearLayout.LayoutParams(-1, -2))
        // podpowiedzi na żywo (tytuły PL / EN) – jeden przewijany rząd o stałej wysokości (pisanie nie przesuwa wyników)
        hints = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false
            setPadding(Ui.dp(2), Ui.dp(8), Ui.dp(24), Ui.dp(4)) }
        hintScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; isFocusable = false; addView(hints) }
        root.addView(hintScroll, LinearLayout.LayoutParams(-1, Ui.dp(52)))
        // zakładki rodzaju – na górze, nad wynikami
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false; setPadding(Ui.dp(2), Ui.dp(4), 0, Ui.dp(6)) }
        tabMovies = MobilePortraitScaffold.chip(this, MOVIES, true) { setType("movie", byUser = true) }.apply { setTag(pl.iptv.tv.R.id.row_key, TAB_TAG + "movie") }
        tabSeries = MobilePortraitScaffold.chip(this, SERIES, false) { setType("series", byUser = true) }.apply { setTag(pl.iptv.tv.R.id.row_key, TAB_TAG + "series") }
        tabs.addView(tabMovies, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) })
        tabs.addView(tabSeries, LinearLayout.LayoutParams(-2, -2))
        root.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        status = TextView(this).apply { tag = "text2"; textSize = 14f; setPadding(Ui.dp(4), Ui.dp(2), 0, Ui.dp(6)); text = START_TEXT }
        root.addView(status)
        val cell = Ui.dp(StremioUi.POSTER_W + 22)
        val span = ((resources.displayMetrics.widthPixels - side * 2) / cell).coerceAtLeast(2)
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@StremioSearchActivity, span); adapter = this@StremioSearchActivity.adapter
            clipToPadding = false; clipChildren = false; itemAnimator = null; setHasFixedSize(true)
            setPadding(0, Ui.dp(6), 0, Ui.dp(32)); isFocusable = false; descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    private fun showKeyboard() { (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
    private fun hideKeyboard() { (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(field.windowToken, 0) }
    private fun focusFirstResult() { if (adapter.items.isNotEmpty()) grid.focusPosition(0, fallback = field) }

    fun setQuery(q: String) { field.setText(q); field.setSelection(q.length); query.value = q }

    /** Zakładka Filmy / Seriale; [byUser] – wybór ręczny zostaje przy kolejnych literach (automatyczny – wg trafności wyników). */
    fun setType(t: String, byUser: Boolean = false) {
        if (byUser) typePicked = true
        val changed = t != type
        type = t
        refreshTabs()
        if (changed) showList(scrollTop = true)
    }

    private fun refreshTabs() {
        tabMovies.isSelected = type == "movie"; tabSeries.isSelected = type == "series"
        tabMovies.text = MOVIES + results.movies.size.takeIf { it > 0 }?.let { " ($it)" }.orEmpty()
        tabSeries.text = SERIES + results.series.size.takeIf { it > 0 }?.let { " ($it)" }.orEmpty()
        // zakładka rodzaju, którego dotyczy fraza – pierwsza od lewej
        val bar = tabMovies.parent as? LinearLayout ?: return
        val first = if (results.empty) "movie" else results.firstType()
        val want = if (first == "series") tabSeries else tabMovies
        if (bar.getChildAt(0) !== want) {
            val focused = bar.findFocus()
            bar.removeAllViews()
            val other = if (want === tabSeries) tabMovies else tabSeries
            bar.addView(want, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) }); bar.addView(other, LinearLayout.LayoutParams(-2, -2))
            focused?.requestFocus()
        }
    }

    private fun render(r: StremioSearch.Results) {
        val newQuery = r.query != results.query
        results = r
        // zakładka: pierwsza z wynikami wg trafności – dopóki użytkownik sam nie wybrał (pusta wybrana zakładka też ustępuje)
        val auto = r.firstType()
        if (!r.empty && (!typePicked || (if (type == "movie") r.movies else r.series).isEmpty())) type = if ((if (auto == "movie") r.movies else r.series).isNotEmpty()) auto else if (r.movies.isNotEmpty()) "movie" else "series"
        if (newQuery && r.empty && !typePicked) type = "movie"
        refreshTabs()
        showHints(r.suggestions)
        showList(scrollTop = newQuery)
        status.text = when {
            r.query.length < StremioSearch.MIN_CHARS -> START_TEXT
            r.empty && r.loading -> "Szukanie: ${r.query}…"
            r.empty -> "Brak wyników dla „${r.query}” – sprawdź pisownię albo wpisz tytuł po angielsku."
            r.loading -> "Szukanie w pozostałych źródłach…"
            else -> ""
        }
        status.visibility = if (status.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun showHints(list: List<String>) {
        if (suggestionViews.map { (it as TextView).text.toString() } == list) return
        val hadFocus = hints.findFocus() != null
        hints.removeAllViews()
        list.forEach { s ->
            hints.addView(MobilePortraitScaffold.chip(this, s, false) { setQuery(s); hideKeyboard(); grid.post { focusFirstResult() } }.apply {
                textSize = 13f; setPadding(Ui.dp(14), Ui.dp(7), Ui.dp(14), Ui.dp(7)); setTag(pl.iptv.tv.R.id.row_key, HINT_TAG)
                setCompoundDrawables(PlayerIcon(PlayerIcon.SEARCH, textColors).apply { setBounds(0, 0, Ui.dp(14), Ui.dp(14)) }, null, null, null); compoundDrawablePadding = Ui.dp(6)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) })
        }
        hintScroll.scrollTo(0, 0)
        if (hadFocus) (hints.getChildAt(0) ?: field).requestFocus()
    }

    private fun note(m: StremioMetaPreview) = if (m.type == "series") StremioSearch.seriesNote(m, StremioSearch.seasonsCached(m.id)) else ""

    /** Kafelki wybranej zakładki; te same pozycje – bez przebudowy (fokus zostaje), nowe – od pierwszego wiersza. */
    private fun showList(scrollTop: Boolean) {
        val list = if (type == "movie") results.movies else results.series
        val fresh = list.map { StremioTile(it, note = note(it)) }
        if (fresh != adapter.items) {
            val keepFocus = grid.findFocus() != null
            adapter.items.clear(); adapter.items += fresh
            adapter.notifyDataSetChanged()
            if (scrollTop || !keepFocus) grid.scrollToPosition(0)
            if (keepFocus) { if (fresh.isEmpty()) field.requestFocus() else if (scrollTop) grid.focusPosition(0, fallback = field) }
        } else if (scrollTop) grid.scrollToPosition(0)
        // liczba sezonów pierwszych seriali – w tle, podpis kafelka dopisywany w miejscu
        seasonsJob?.cancel()
        if (type == "series" && list.isNotEmpty()) seasonsJob = lifecycleScope.launch {
            runCatching {
                StremioSearch.seasons(list) { id, _ ->
                    runOnUiThread {
                        val i = adapter.items.indexOfFirst { it.meta.id == id }
                        if (i >= 0) { adapter.items[i] = adapter.items[i].copy(note = note(adapter.items[i].meta)); adapter.notifyItemChanged(i) }
                    }
                }
            }
        }
    }

    /** Otwarcie tytułu: pozycja z listy M3U – moduł VOD; identyfikator TMDB – najpierw odpowiednik IMDb; inaczej opis ze źródłami. */
    private fun open(m: StremioMetaPreview) {
        when {
            pl.iptv.tv.data.M3uVod.isM3uId(m.id) -> M3uVodUi.open(this, m.id)
            pl.iptv.tv.data.StremioTmdb.isTmdbId(m.id) -> lifecycleScope.launch {
                val r = runCatching { pl.iptv.tv.data.StremioTmdb.resolve(m) }.getOrNull()
                if (isFinishing || isDestroyed) return@launch
                if (r == null) I18n.makeToast(this@StremioSearchActivity, "Tego tytułu nie ma jeszcze w katalogach Stremio: ${m.name}", android.widget.Toast.LENGTH_SHORT).show()
                else startActivity(StremioDetailActivity.intent(this@StremioSearchActivity, r, null))
            }
            else -> startActivity(StremioDetailActivity.intent(this, m, null))
        }
    }

    /** Pilot: ▼ z pola → podpowiedzi / zakładki, ▼ z zakładek → pierwszy plakat, ▲ z pierwszego wiersza siatki → zakładki; krawędzie bez ucieczki kursora. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val f = window.decorView.findFocus()
            val tabsBar = tabMovies.parent as? LinearLayout
            val inGrid = f != null && grid.findContainingViewHolder(f) != null
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> when {
                    f === field -> { hideKeyboard(); (hints.getChildAt(0) ?: currentTab()).requestFocus(); return true }
                    f != null && f.parent === hints -> { currentTab().requestFocus(); return true }
                    f != null && f.parent === tabsBar -> { if (adapter.items.isNotEmpty()) focusFirstResult(); return true }
                }
                KeyEvent.KEYCODE_DPAD_UP -> when {
                    inGrid -> { val pos = grid.findContainingViewHolder(f!!)?.bindingAdapterPosition ?: 0
                        if (pos < (grid.layoutManager as GridLayoutManager).spanCount) { grid.scrollToPosition(0); currentTab().requestFocus(); return true } }
                    f != null && f.parent === tabsBar -> { (hints.getChildAt(0) ?: field).requestFocus(); return true }
                    f != null && f.parent === hints -> { field.requestFocus(); return true }
                    f === field -> return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (f != null && (f.parent === tabsBar || f.parent === hints)) { val p = f.parent as LinearLayout; val i = p.indexOfChild(f); if (i > 0) p.getChildAt(i - 1).requestFocus(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (f != null && (f.parent === tabsBar || f.parent === hints)) { val p = f.parent as LinearLayout; val i = p.indexOfChild(f); if (i < p.childCount - 1) p.getChildAt(i + 1).requestFocus(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun currentTab(): View = if (type == "series") tabSeries else tabMovies

    companion object {
        const val EXTRA_QUERY = "q"; const val EXTRA_TYPE = "type"
        /** Tablica Stremio otwiera to okno zamiast wyników w miejscu (w testach Robolectric starej tablicy – wyłączone). */
        @Volatile var SCREEN = android.os.Build.FINGERPRINT != "robolectric"
        const val HINT = "Szukaj filmów i seriali – po polsku lub po angielsku…"
        const val MOVIES = "Filmy"; const val SERIES = "Seriale"
        const val START_TEXT = "Wpisz co najmniej 2 znaki – wyniki pojawiają się podczas pisania."
        const val TAB_TAG = "stremio_search_tab:"; const val HINT_TAG = "stremio_search_hint"
        /** [type] – „movie” / „series”: zakładka wybrana na starcie (z zakładki Filmy / Seriale tablicy); null – wg trafności. */
        fun intent(c: Context, query: String = "", type: String? = null) = Intent(c, StremioSearchActivity::class.java).putExtra(EXTRA_QUERY, query).putExtra(EXTRA_TYPE, type)
    }
}
