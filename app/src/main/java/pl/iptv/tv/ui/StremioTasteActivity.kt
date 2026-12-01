package pl.iptv.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import pl.iptv.tv.data.StremioApi
import pl.iptv.tv.data.StremioMetaPreview
import pl.iptv.tv.data.StremioRecommendationEngine
import pl.iptv.tv.data.StremioStore
import pl.iptv.tv.data.StremioTaste
import pl.iptv.tv.data.TasteSeed

/**
 * (7.34) „Dopasuj rekomendacje” – konfigurator gustu dla rzędu „Dopasowane dla Ciebie”: wyszukanie i dodanie co najmniej
 * [StremioTaste.MIN_SEEDS] filmów / seriali (wskaźnik „2/3 tytułów”), podgląd dominujących gatunków i klimatu wyliczonego
 * z wybranych pozycji, usuwanie tytułów bazowych, przełącznik auto-uczenia z obejrzanych i przywracanie odrzuconych.
 * Ekran na widokach w stylu aktywnego motywu ([Ui.style] – jak „Wtyczki Stremio”); rzędy plakatów – te same karty, fokus
 * i nawigacja pilotem co na tablicy ([StremioPosterAdapter], [HRowRecycler]). Zmiany zapisują się od razu ([StremioTaste]).
 */
class StremioTasteActivity : BaseActivity() {
    override val pausesLiveTv = true

    companion object {
        const val TITLE = "Dopasuj rekomendacje"
        const val SEEDS_ROW = "Twoje tytuły bazowe"
        const val RESULTS_ROW = "Wyniki wyszukiwania"
        const val SEARCH = "Szukaj i dodaj tytuł"
        const val AUTO_ON = "Auto-uczenie z obejrzanych: włączone"
        const val AUTO_OFF = "Auto-uczenie z obejrzanych: wyłączone"
        const val RESET_DISMISSED = "Przywróć odrzucone"
        const val IN_TASTE_BADGE = "WE WZORCU"
        const val AUTO_NOTE = "Z obejrzanych"
        const val EMPTY_SEEDS = "Nie masz jeszcze tytułów bazowych – wybierz „Szukaj i dodaj tytuł” i wskaż co najmniej 3 ulubione filmy lub seriale."
        const val SEARCH_TIMEOUT_MS = 8_000L
        const val RESULTS_MAX = 40
        fun intent(c: Context) = Intent(c, StremioTasteActivity::class.java)

        /** Wskaźnik postępu, np. „2/3 tytułów – dodaj jeszcze 1” albo „✓ 4 tytuły bazowe – rekomendacje aktywne”. */
        fun progressText(total: Int): String {
            val min = StremioTaste.MIN_SEEDS
            return if (total >= min) "✓ $total " + StremioUi.plural(total, "tytuł bazowy", "tytuły bazowe", "tytułów bazowych") + " – rekomendacje aktywne"
            else "$total/$min tytułów – dodaj jeszcze ${min - total}"
        }

        /** Podgląd gustu: „Dominujące gatunki: Dramat 67 %, …  ·  Klimat: …  ·  Najczęściej: lata 2010.”. */
        fun profileText(seeds: List<TasteSeed>): String {
            val p = StremioRecommendationEngine.profile(seeds.filter { it.enriched })
            if (p.genres.isEmpty()) return ""
            return listOfNotNull("Dominujące gatunki: " + p.genres.joinToString(", ") { (g, pct) -> StremioRecommendationEngine.genrePl(g) + " $pct %" },
                p.mood.ifBlank { null }?.let { "Klimat: $it" }, p.decade.takeIf { it > 0 }?.let { "Najczęściej: lata $it." }).joinToString("   ·   ")
        }
    }

    private lateinit var progress: TextView
    private lateinit var profile: TextView
    private lateinit var autoBtn: TextView
    private lateinit var resetBtn: TextView
    private lateinit var searchBtn: TextView
    private lateinit var seedsStatus: TextView
    private lateinit var seedsList: RecyclerView
    private lateinit var resultsBox: LinearLayout
    private lateinit var resultsTitle: TextView
    private lateinit var resultsStatus: TextView
    private lateinit var resultsList: RecyclerView
    val seedsAdapter = StremioPosterAdapter()
    val resultsAdapter = StremioPosterAdapter()
    private var seeds: List<TasteSeed> = emptyList()
    private var renderJob: Job? = null
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StremioRecommendationEngine.init(this)
        val narrow = portraitPhone
        val side = Ui.dp(if (narrow) 14 else 40)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(side, Ui.dp(20), side, Ui.dp(16)) }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(StremioUi.text(this, TITLE, if (narrow) 22f else 26f, "accent", bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(StremioUi.button(this, "", PlayerIcon.CLOSE) { finish() }.apply { contentDescription = "Zamknij" })
        col.addView(header)
        progress = StremioUi.text(this, "", 18f, bold = true).apply { setPadding(Ui.dp(4), Ui.dp(10), 0, Ui.dp(2)) }
        col.addView(progress)
        profile = StremioUi.text(this, "", 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(2), 0, Ui.dp(10)) }
        col.addView(profile)

        // akcje: w poziomie obok siebie, na wąskim telefonie – jedna pod drugą (pełna szerokość, wygodny dotyk)
        val actions = LinearLayout(this).apply { orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun lp() = if (narrow) LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(8) } else LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(10) }
        searchBtn = StremioUi.button(this, SEARCH, PlayerIcon.SEARCH) { askSearch() }
        autoBtn = StremioUi.button(this, AUTO_ON, PlayerIcon.EYE) { StremioTaste.setAutoIncludeWatched(!StremioTaste.prefs.autoIncludeWatched) }
        resetBtn = StremioUi.button(this, RESET_DISMISSED, PlayerIcon.REFRESH) {
            StremioTaste.resetDismissed()
            I18n.makeToast(this, "Odrzucone tytuły mogą znów pojawiać się w rekomendacjach", Toast.LENGTH_SHORT).show()
        }
        listOf(searchBtn, autoBtn, resetBtn).forEach { actions.addView(it, lp()) }
        col.addView(actions)

        // tytuły bazowe
        col.addView(rowTitle(SEEDS_ROW, PlayerIcon.STAR))
        seedsStatus = StremioUi.text(this, EMPTY_SEEDS, 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(4), 0, Ui.dp(4)) }
        col.addView(seedsStatus)
        seedsList = posterRow(seedsAdapter)
        col.addView(seedsList, LinearLayout.LayoutParams(-1, -2))
        seedsAdapter.onClick = { t -> seedMenu(t) }
        seedsAdapter.onLongClick = { t -> seedMenu(t) }

        // wyniki wyszukiwania (pojawiają się po pierwszym wyszukiwaniu)
        resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        resultsTitle = rowTitle(RESULTS_ROW, PlayerIcon.SEARCH)
        resultsBox.addView(resultsTitle)
        resultsStatus = StremioUi.text(this, "", 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(4), 0, Ui.dp(4)) }
        resultsBox.addView(resultsStatus)
        resultsList = posterRow(resultsAdapter)
        resultsBox.addView(resultsList, LinearLayout.LayoutParams(-1, -2))
        resultsAdapter.onClick = { t -> toggle(t) }
        resultsAdapter.onLongClick = { t -> toggle(t) }
        col.addView(resultsBox)

        val scroll = ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; clipChildren = false; addView(col, -1, -2) }
        setThemedContent(scroll)
        searchBtn.post { searchBtn.requestFocus() }
        // każda zmiana preferencji (także z ekranu szczegółów / tablicy) – widok od razu aktualny
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { StremioTaste.state.collect { render() } } }
    }

    private fun rowTitle(t: String, icon: String) = StremioUi.text(this, t, 18f * Ui.geo.headerScale, "accent", bold = true).apply {
        setPadding(Ui.dp(4), Ui.dp(14), 0, Ui.dp(2)); compoundDrawablePadding = Ui.dp(8); gravity = Gravity.CENTER_VERTICAL
        setCompoundDrawables(StremioUi.icon(icon, 20, accent = true), null, null, null)
    }

    private fun posterRow(a: StremioPosterAdapter) = HRowRecycler(this).apply {
        layoutManager = LinearLayoutManager(this@StremioTasteActivity, LinearLayoutManager.HORIZONTAL, false)
        adapter = a; itemAnimator = null
        setPadding(Ui.dp(6), Ui.dp(8), Ui.dp(40), Ui.dp(10)); clipToPadding = false
        setItemViewCacheSize(10)
    }

    private fun seedTile(s: TasteSeed) = StremioTile(
        StremioMetaPreview(s.imdbId, s.type, s.title, s.posterUrl, releaseInfo = if (s.year > 0) s.year.toString() else "",
            imdbRating = if (s.rating > 0) s.rating.toString() else ""),
        note = if (s.auto) AUTO_NOTE else s.genres.take(2).joinToString(", ") { StremioRecommendationEngine.genrePl(it) })

    /** Przelicza widok z bieżących preferencji: przyciski, tytuły bazowe (ręczne + z obejrzanych), postęp i podgląd gustu. */
    private fun render() {
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            val p = StremioTaste.prefs
            autoBtn.text = if (p.autoIncludeWatched) AUTO_ON else AUTO_OFF
            autoBtn.isActivated = p.autoIncludeWatched
            resetBtn.text = "$RESET_DISMISSED (${p.dismissedIds.size})"
            if (p.dismissedIds.isEmpty() && resetBtn.hasFocus()) autoBtn.requestFocus()
            resetBtn.visibility = if (p.dismissedIds.isEmpty()) View.GONE else View.VISIBLE
            show(StremioRecommendationEngine.effectiveSeeds(p))
            // gatunki / obsada tytułów bez metadanych – z sieci (zapis w preferencjach wywoła ponowne odświeżenie)
            show(runCatching { StremioRecommendationEngine.enrich(seeds) }.getOrDefault(seeds))
            markResults()
        }
    }

    private fun show(list: List<TasteSeed>) {
        seeds = list
        progress.text = progressText(list.size)
        profile.text = profileText(list)
        profile.visibility = if (profile.text.isNullOrBlank()) View.GONE else View.VISIBLE
        seedsStatus.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val tiles = list.map(::seedTile)
        if (tiles == seedsAdapter.items) return
        val had = seedsList.findFocus()?.let { f -> seedsList.findContainingViewHolder(f)?.bindingAdapterPosition }
        seedsAdapter.items.clear(); seedsAdapter.items += tiles; seedsAdapter.notifyDataSetChanged()
        if (had != null && had >= 0) { if (tiles.isEmpty()) searchBtn.requestFocus() else seedsList.focusPosition(had.coerceAtMost(tiles.size - 1)) }
    }

    /** OK / przytrzymanie na tytule bazowym: usunięcie ze wzorca; tytuł z historii – dodanie na stałe albo pominięcie. */
    private fun seedMenu(t: StremioTile) {
        val s = seeds.firstOrNull { it.imdbId == t.meta.id } ?: return
        val items = if (s.auto) listOf(
            CardSheet.Action("Dodaj na stałe do mojego gustu", PlayerIcon.PLUS, key = "taste_keep") { StremioTaste.addSeed(s) },
            CardSheet.Action("Nie uwzględniaj tego tytułu", PlayerIcon.CLOSE, key = "taste_skip") { StremioTaste.dismiss(s.imdbId) })
        else listOf(CardSheet.Action("Usuń z mojego gustu", PlayerIcon.CLOSE, key = "taste_remove") {
            StremioTaste.removeSeed(s.imdbId)
            I18n.makeToast(this, "Usunięto ze wzorca: ${s.title}", Toast.LENGTH_SHORT).show()
        })
        CardSheet.actions(this, s.title, items, subtitle = StremioUi.typeName(s.type) + (if (s.year > 0) " · ${s.year}" else ""))
    }

    private fun askSearch() = Dialogs.input(this, "Szukaj filmu lub serialu", "", "Tytuł…") { q -> if (q.isNotBlank()) search(q) }

    /** Wyszukiwanie tytułu we włączonych wtyczkach z wyszukiwarką filmów / seriali (bez wtyczek – Cinemeta); wyniki w rzędzie plakatów. */
    fun search(q: String) {
        searchJob?.cancel()
        resultsBox.visibility = View.VISIBLE
        resultsStatus.text = "Szukanie: $q…"; resultsStatus.visibility = View.VISIBLE
        resultsAdapter.items.clear(); resultsAdapter.notifyDataSetChanged()
        searchJob = lifecycleScope.launch {
            val addons = runCatching { StremioStore.enabledAddons() }.getOrDefault(emptyList())
                .filter { a -> a.searchCatalogs.any { (it.type == "movie" || it.type == "series") && !StremioActivity.isHiddenCatalog(a, it) } }.take(4)
                .ifEmpty { listOfNotNull(runCatching { StremioApi.manifest(StremioApi.CINEMETA) }.getOrNull()) }
            val found = coroutineScope {
                addons.flatMap { a -> a.searchCatalogs.filter { (it.type == "movie" || it.type == "series") && !StremioActivity.isHiddenCatalog(a, it) }.take(2).map { c ->
                    async { runCatching { withTimeoutOrNull(SEARCH_TIMEOUT_MS) { StremioApi.catalog(a, c, q) } }.getOrNull().orEmpty() }
                } }.awaitAll().flatten()
            }.filter { StremioTaste.canSeed(it.id) && (it.type == "movie" || it.type == "series") }.distinctBy { it.id }.take(RESULTS_MAX)
            if (isFinishing || isDestroyed) return@launch
            if (found.isEmpty()) { resultsStatus.text = "Brak wyników dla: $q"; searchBtn.requestFocus(); return@launch }
            resultsStatus.visibility = View.GONE
            resultsAdapter.items += found.map(::resultTile); resultsAdapter.notifyDataSetChanged()
            resultsList.focusPosition(0)
        }
    }

    private fun resultTile(m: StremioMetaPreview) = StremioTile(m, badge = if (StremioTaste.isSeed(m.id)) IN_TASTE_BADGE else "")

    /** Odznaka „WE WZORCU” na wynikach po każdej zmianie tytułów bazowych (te same widoki – fokus zostaje). */
    private fun markResults() {
        resultsAdapter.items.forEachIndexed { i, t ->
            val now = resultTile(t.meta)
            if (now != t) { resultsAdapter.items[i] = now; resultsAdapter.notifyItemChanged(i) }
        }
    }

    /** OK na wyniku: dodanie do wzorca gustu albo usunięcie z niego. */
    private fun toggle(t: StremioTile) {
        val was = StremioTaste.isSeed(t.meta.id)
        val now = StremioTaste.toggleSeed(t.meta)
        I18n.makeToast(this, when {
            now -> "Dodano do mojego gustu: ${t.meta.name}"
            was -> "Usunięto ze wzorca: ${t.meta.name}"
            else -> "Wzorzec jest pełny (najwyżej ${StremioTaste.MAX_SEEDS} tytułów)"
        }, Toast.LENGTH_SHORT).show()
    }
}
