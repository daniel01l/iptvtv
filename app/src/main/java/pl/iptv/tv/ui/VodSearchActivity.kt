package pl.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.M3uVod
import pl.iptv.tv.data.StremioMetaPreview
import pl.iptv.tv.data.VodCatalog
import pl.iptv.tv.data.VodLibrary

/**
 * (7.32) Filtry katalogu VOD z list M3U – czyste obliczenia (testy bez ekranu): [entries] raz na katalog (tytuł, rok, gatunki,
 * polski dźwięk / napisy z oznaczeń w nazwie i grupie – [M3uVod.hasPolishAudio] / [M3uVod.hasPolishSubs]), [filter] – każdy
 * warunek opcjonalny (sama fraza, same filtry albo oba).
 */
object VodSearch {
    const val TYPE_ALL = 0; const val TYPE_MOVIES = 1; const val TYPE_SERIES = 2
    val TYPES = listOf("Wszystko", "Filmy", "Seriale")
    const val ANY_YEAR = "Dowolny"
    /** Najwięcej wyników na ekranie (reszta – po zawężeniu filtrów). */
    const val MAX_RESULTS = 300

    data class Entry(val id: String, val series: Boolean, val title: String, val year: String, val genres: List<String>,
                     val poster: String, val polishAudio: Boolean, val polishSubs: Boolean, val note: String = "") {
        val key = title.lowercase()
    }

    data class Query(val text: String = "", val type: Int = TYPE_ALL, val genre: String = M3uVod.ALL, val year: String = ANY_YEAR,
                     val polishAudio: Boolean = false, val polishSubs: Boolean = false) {
        /** Żaden warunek nie jest ustawiony. */
        val empty get() = text.isBlank() && type == TYPE_ALL && genre == M3uVod.ALL && year == ANY_YEAR && !polishAudio && !polishSubs
    }

    fun entries(cat: VodCatalog): List<Entry> =
        cat.movies.map { m -> Entry(m.id, false, m.title, m.year, m.genres, m.poster, M3uVod.hasPolishAudio(m.channel), M3uVod.hasPolishSubs(m.channel)) } +
        cat.series.map { s ->
            val first = s.episodes.firstOrNull()?.channel
            Entry(s.id, true, s.title, first?.let { M3uVod.yearOf(it.name) }.orEmpty(), s.genres, s.poster,
                first?.let { M3uVod.hasPolishAudio(it) } == true, first?.let { M3uVod.hasPolishSubs(it) } == true,
                "${s.episodes.size} " + StremioUi.plural(s.episodes.size, "odcinek", "odcinki", "odcinków"))
        }

    fun filter(all: List<Entry>, q: Query): List<Entry> {
        val t = q.text.trim().lowercase()
        return all.filter { e ->
            (q.type == TYPE_ALL || (q.type == TYPE_SERIES) == e.series) &&
                (q.genre == M3uVod.ALL || q.genre in e.genres) &&
                (q.year == ANY_YEAR || e.year == q.year) &&
                (!q.polishAudio || e.polishAudio) && (!q.polishSubs || e.polishSubs) &&
                (t.isEmpty() || t in e.key)
        }
    }

    /** Lata do wyboru (malejąco) z pozycji typu [type]. */
    fun years(all: List<Entry>, type: Int): List<String> =
        all.asSequence().filter { type == TYPE_ALL || (type == TYPE_SERIES) == it.series }.map { it.year }.filter { it.isNotBlank() }.distinct().sortedDescending().toList()

    /** Gatunki do wyboru: „Wszystkie”, alfabetycznie, „Pozostałe” na końcu. */
    fun genres(all: List<Entry>, type: Int): List<String> {
        val g = all.asSequence().filter { type == TYPE_ALL || (type == TYPE_SERIES) == it.series }.flatMap { it.genres }.distinct().toList()
        return listOf(M3uVod.ALL) + g.filter { it != M3uVod.OTHER }.sortedWith(String.CASE_INSENSITIVE_ORDER) + (if (M3uVod.OTHER in g) listOf(M3uVod.OTHER) else emptyList())
    }
}

/**
 * (7.32) Wybór z siatki (gatunki, lata): okno z pozycjami w kilku kolumnach zamiast długiego przewijanego rzędu pigułek – cała
 * lista widoczna naraz, kursor od razu na wybranej. Kolory z [CardSheet.palette] (każdy motyw).
 */
object GridPicker {
    const val ITEM_TAG = "grid_pick:"
    @Volatile var last: android.app.Dialog? = null; private set

    fun show(a: Activity, title: String, options: List<String>, selected: String, onPick: (String) -> Unit): android.app.Dialog {
        val pal = CardSheet.palette()
        val d = android.app.Dialog(a)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val dm = a.resources.displayMetrics
        val wide = dm.widthPixels > dm.heightPixels
        val width = (dm.widthPixels * (if (wide) 0.78f else 0.94f)).toInt()
        val cols = (width / Ui.dp(168)).coerceIn(2, 6)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = CardSheet.panelBg(pal); setPadding(Ui.dp(20), Ui.dp(18), Ui.dp(20), Ui.dp(16)) }
        root.addView(TextView(a).apply { text = title; textSize = 20f; setTextColor(pal.text); setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(Ui.dp(4), 0, 0, Ui.dp(10)) })
        val list = RecyclerView(a).apply {
            layoutManager = GridLayoutManager(a, cols); clipToPadding = false; setPadding(Ui.dp(4), Ui.dp(4), Ui.dp(4), Ui.dp(4)); itemAnimator = null; tag = "nopad nopivot"
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = options.size
                override fun onCreateViewHolder(p: android.view.ViewGroup, t: Int) = object : RecyclerView.ViewHolder(
                    MobilePortraitScaffold.chip(a, "", false) {}.apply {
                        layoutParams = RecyclerView.LayoutParams(-1, -2).apply { setMargins(Ui.dp(4), Ui.dp(4), Ui.dp(4), Ui.dp(4)) }
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }) {}
                override fun onBindViewHolder(h: RecyclerView.ViewHolder, i: Int) {
                    val v = h.itemView as TextView; val o = options[i]
                    v.text = o; v.isSelected = o == selected; v.setTag(pl.iptv.tv.R.id.row_key, ITEM_TAG + o)
                    v.setOnClickListener { d.dismiss(); onPick(o) }
                }
            }
        }
        root.addView(list, LinearLayout.LayoutParams(-1, -2))
        d.setContentView(root)
        d.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            w.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setDimAmount(0.7f)
        }
        // wysokość siatki ograniczona do ekranu (reszta przewijana)
        val rows = (options.size + cols - 1) / cols
        list.layoutParams = (list.layoutParams as LinearLayout.LayoutParams).apply { height = minOf(rows * Ui.dp(50) + Ui.dp(8), (dm.heightPixels * 0.68f).toInt()) }
        d.show(); last = d
        val at = options.indexOf(selected).coerceAtLeast(0)
        list.scrollToPosition(at)
        list.post { list.findViewHolderForAdapterPosition(at)?.itemView?.requestFocus() }
        return d
    }
}

/**
 * (7.32) Wyszukiwarka VOD (filmy i seriale z list M3U) – osobne okno, jak wyszukiwarka STube: pole frazy (opcjonalne) i filtry
 * Typ / Gatunek / Rok / Polski dźwięk / Polskie napisy. Wyniki pokazują się od razu po zmianie dowolnego filtra – bez wpisywania
 * frazy (np. sam gatunek i rok). Katalog z [VodLibrary] (bez sieci), filtrowanie poza głównym wątkiem; wybór – [M3uVodUi.open]
 * (film – odtwarzacz, serial – sezony i odcinki).
 */
class VodSearchActivity : BaseActivity() {
    override val pausesLiveTv = true
    override val v2ModuleTitle: String? get() = "VOD • Szukaj"

    private lateinit var field: EditText
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView
    private lateinit var genreChip: TextView
    private lateinit var yearChip: TextView
    private lateinit var audioChip: TextView
    private lateinit var subsChip: TextView
    private val typeChips = ArrayList<TextView>()
    private val adapter = StremioPosterAdapter()
    private var all: List<VodSearch.Entry> = emptyList()
    private var job: Job? = null
    /** Bieżące warunki (testy). */
    var query = VodSearch.Query(); private set
    /** Wyniki na ekranie (testy). */
    val results: List<StremioTile> get() = adapter.items
    /** Liczba wszystkich trafień (na ekranie najwyżej [VodSearch.MAX_RESULTS]). */
    var found = 0; private set
    /** Liczba wykonanych filtrowań (testy). */
    var searches = 0; private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        query = VodSearch.Query(
            text = intent.getStringExtra(EXTRA_QUERY).orEmpty(),
            type = intent.getIntExtra(EXTRA_TYPE, VodSearch.TYPE_ALL).coerceIn(0, 2),
            genre = intent.getStringExtra(EXTRA_GENRE)?.takeIf { it.isNotBlank() } ?: M3uVod.ALL)
        setThemedContent(build())
        field.setText(query.text)
        refreshChips()
        adapter.onClick = { t -> M3uVodUi.open(this, t.meta.id) }
        status.text = LOADING
        loadEntries()
        field.post { if (query.text.isBlank()) typeChips.getOrNull(query.type)?.requestFocus() else field.requestFocus() }
    }

    /** (7.33) Szukanie we wszystkich dodanych listach ([VodLibrary.allLists]) zamiast samej listy VOD – zapamiętane. */
    var allLists = pl.iptv.tv.data.Prefs.vodSearchAll; private set
    private var allChip: TextView? = null
    private var loadJob: Job? = null

    fun setAllLists(on: Boolean) { allLists = on; pl.iptv.tv.data.Prefs.vodSearchAll = on; refreshChips(); loadEntries() }

    /** Pozycje katalogu (jedna lista albo wszystkie) – poza głównym wątkiem; potem filtrowanie z bieżącymi warunkami. */
    private fun loadEntries() {
        loadJob?.cancel(); status.text = LOADING
        loadJob = lifecycleScope.launch {
            val cat = if (allLists) VodLibrary.allLists() else VodLibrary.current()
            all = withContext(Dispatchers.Default) { VodSearch.entries(cat) }
            if (query.genre !in VodSearch.genres(all, query.type)) query = query.copy(genre = M3uVod.ALL)
            if (query.year != VodSearch.ANY_YEAR && query.year !in VodSearch.years(all, query.type)) query = query.copy(year = VodSearch.ANY_YEAR)
            refreshChips(); run(0)
        }
    }

    private fun build(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(28), Ui.dp(16), Ui.dp(28), Ui.dp(8)) }
        field = EditText(this).apply {
            hint = HINT; tag = "field"; setSingleLine(); textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { val t = s?.toString().orEmpty(); if (t != query.text) { query = query.copy(text = t); run(DEBOUNCE_MS) } }
            })
            setOnEditorActionListener { v, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(v); grid.requestFocus(); true } else false }
        }
        root.addView(field, LinearLayout.LayoutParams(-1, -2))
        // filtry: jeden przewijany rząd pigułek (wybrane – podświetlone); gatunek i rok – okno z siatką
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false; setPadding(Ui.dp(2), Ui.dp(10), Ui.dp(24), Ui.dp(8)) }
        fun add(v: TextView, key: String) { v.setTag(pl.iptv.tv.R.id.row_key, FILTER_TAG + key); chips.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) }) }
        VodSearch.TYPES.forEachIndexed { i, name ->
            MobilePortraitScaffold.chip(this, name, false) { setType(i) }.also { typeChips += it; add(it, "type$i") }
        }
        genreChip = MobilePortraitScaffold.chip(this, "", false) { pickGenre() }.also { add(it, "genre") }
        yearChip = MobilePortraitScaffold.chip(this, "", false) { pickYear() }.also { add(it, "year") }
        audioChip = MobilePortraitScaffold.chip(this, POLISH_AUDIO, false) { query = query.copy(polishAudio = !query.polishAudio); refreshChips(); run(0) }.also { add(it, "audio") }
        subsChip = MobilePortraitScaffold.chip(this, POLISH_SUBS, false) { query = query.copy(polishSubs = !query.polishSubs); refreshChips(); run(0) }.also { add(it, "subs") }
        // (7.33) więcej niż jedna dodana lista – przełącznik „Wszystkie listy”
        if (pl.iptv.tv.data.Playlists.all().size > 1) allChip = MobilePortraitScaffold.chip(this, ALL_LISTS, false) { setAllLists(!allLists) }.also { add(it, "lists") }
        add(MobilePortraitScaffold.chip(this, CLEAR, false) { clear() }, "clear")
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; addView(chips) }, LinearLayout.LayoutParams(-1, -2))
        status = TextView(this).apply { tag = "text2"; textSize = 14f; setPadding(Ui.dp(4), Ui.dp(2), 0, Ui.dp(6)) }
        root.addView(status)
        val cell = Ui.dp(StremioUi.POSTER_W + 22)
        val span = ((resources.displayMetrics.widthPixels - Ui.dp(56)) / cell).coerceAtLeast(2)
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@VodSearchActivity, span); adapter = this@VodSearchActivity.adapter
            clipToPadding = false; clipChildren = false; itemAnimator = null; setHasFixedSize(true)
            setPadding(0, Ui.dp(4), 0, Ui.dp(24))
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    private fun hideKeyboard(v: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    fun setType(t: Int) {
        var q = query.copy(type = t.coerceIn(0, 2))
        // gatunek / rok spoza nowego typu – z powrotem „dowolny”
        if (q.genre !in VodSearch.genres(all, q.type)) q = q.copy(genre = M3uVod.ALL)
        if (q.year != VodSearch.ANY_YEAR && q.year !in VodSearch.years(all, q.type)) q = q.copy(year = VodSearch.ANY_YEAR)
        query = q; refreshChips(); run(0)
    }
    fun setGenre(g: String) { query = query.copy(genre = g); refreshChips(); run(0) }
    fun setYear(y: String) { query = query.copy(year = y); refreshChips(); run(0) }
    fun setPolish(audio: Boolean, subs: Boolean) { query = query.copy(polishAudio = audio, polishSubs = subs); refreshChips(); run(0) }
    fun clear() { field.setText(""); query = VodSearch.Query(); refreshChips(); run(0) }

    private fun pickGenre() = GridPicker.show(this, GENRE, VodSearch.genres(all, query.type), query.genre) { setGenre(it) }
    private fun pickYear() = GridPicker.show(this, YEAR, listOf(VodSearch.ANY_YEAR) + VodSearch.years(all, query.type), query.year) { setYear(it) }

    private fun refreshChips() {
        typeChips.forEachIndexed { i, c -> c.isSelected = i == query.type }
        genreChip.text = "$GENRE: ${query.genre} ▾"; genreChip.isSelected = query.genre != M3uVod.ALL
        yearChip.text = "$YEAR: ${query.year} ▾"; yearChip.isSelected = query.year != VodSearch.ANY_YEAR
        audioChip.isSelected = query.polishAudio; audioChip.text = (if (query.polishAudio) "✓ " else "") + POLISH_AUDIO
        allChip?.let { it.isSelected = allLists; it.text = (if (allLists) "✓ " else "") + ALL_LISTS }
        subsChip.isSelected = query.polishSubs; subsChip.text = (if (query.polishSubs) "✓ " else "") + POLISH_SUBS
    }

    /** Filtrowanie po [delayMs] (wpisywanie – z opóźnieniem, pigułki – od razu); poprzednie niedokończone jest przerywane. */
    private fun run(delayMs: Long) {
        job?.cancel()
        job = lifecycleScope.launch {
            if (delayMs > 0) delay(delayMs)
            val q = query
            val hits = withContext(Dispatchers.Default) { VodSearch.filter(all, q) }
            searches++; found = hits.size
            adapter.items.clear()
            adapter.items += hits.take(VodSearch.MAX_RESULTS).map { e ->
                StremioTile(StremioMetaPreview(e.id, if (e.series) "series" else "movie", e.title, e.poster, releaseInfo = e.year, genres = e.genres), note = e.note)
            }
            adapter.notifyDataSetChanged()
            grid.scrollToPosition(0)
            status.text = when {
                all.isEmpty() -> EMPTY_CATALOG
                hits.isEmpty() -> NO_RESULTS
                hits.size > VodSearch.MAX_RESULTS -> "Znaleziono ${hits.size} – pokazano pierwsze ${VodSearch.MAX_RESULTS}. Zawęź filtry."
                else -> "Znaleziono: ${hits.size}"
            }
        }
    }

    companion object {
        const val EXTRA_QUERY = "q"; const val EXTRA_TYPE = "type"; const val EXTRA_GENRE = "genre"
        const val DEBOUNCE_MS = 250L
        const val FILTER_TAG = "vod_filter:"
        const val HINT = "Tytuł (opcjonalnie) – możesz szukać samymi filtrami"
        const val GENRE = "Gatunek"; const val YEAR = "Rok"
        const val POLISH_AUDIO = "Polski dźwięk"; const val POLISH_SUBS = "Polskie napisy"
        const val CLEAR = "✕ Wyczyść filtry"
        const val ALL_LISTS = "Wszystkie listy"
        const val LOADING = "Przygotowanie katalogu…"
        const val NO_RESULTS = "Brak pozycji dla wybranych filtrów."
        const val EMPTY_CATALOG = "Lista nie zawiera filmów ani seriali."
        fun intent(c: Context, query: String = "", type: Int = VodSearch.TYPE_ALL, genre: String = "") = Intent(c, VodSearchActivity::class.java)
            .putExtra(EXTRA_QUERY, query).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_GENRE, genre)
    }
}
