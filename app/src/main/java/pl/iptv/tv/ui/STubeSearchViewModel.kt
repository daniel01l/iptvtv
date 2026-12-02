package pl.iptv.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import pl.iptv.tv.data.StubeSearch
import pl.iptv.tv.data.YtKeyless

/** Stan prawej kolumny panelu wyszukiwania STube. */
sealed interface StubeSearchState {
    /** Puste pole – podpowiedzi (ostatnio oglądane). */
    data object Idle : StubeSearchState
    data class Loading(val query: String, val filter: StubeSearch.Filter) : StubeSearchState
    /** [shown] – fraza faktycznie wyszukana (dokończona podpowiedzią YouTube), pusta = [query]. */
    data class Results(val query: String, val filter: StubeSearch.Filter, val items: List<StubeSearch.Item>, val shown: String = "") : StubeSearchState
    data class Error(val query: String, val message: String) : StubeSearchState
}

/**
 * (7.17) Wyszukiwanie na żywo w STube: [searchQuery] (klawiatura ekranowa, głos, historia) i [selectedFilter] łączone przez
 * `combine` → `debounce` (pisanie: [DEBOUNCE_MS]; zmiana filtra – bez opóźnienia) → `distinctUntilChanged` →
 * `flatMapLatest` (nowa litera anuluje poprzednie, nieaktualne zapytanie sieciowe). Wynik: [results].
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class STubeSearchViewModel : ViewModel() {
    private val query = MutableStateFlow("")
    private val filter = MutableStateFlow(StubeSearch.Filter.ALL)
    val searchQuery: StateFlow<String> = query.asStateFlow()
    val selectedFilter: StateFlow<StubeSearch.Filter> = filter.asStateFlow()

    private val historyFlow = MutableStateFlow<List<String>>(emptyList())
    /** Historia wyszukiwania (najnowsze pierwsze, ≤ [StubeSearch.HISTORY_MAX]). */
    val history: StateFlow<List<String>> = historyFlow.asStateFlow()

    /** Liczba zapytań wysłanych do źródła (testy: anulowane litery nie pytają sieci). */
    @Volatile var requests = 0; private set

    /** Ostatni filtr po `debounce` – zmiana filtra przechodzi od razu, kolejne litery czekają [DEBOUNCE_MS]. */
    private var lastFilter: StubeSearch.Filter? = null

    val results: StateFlow<StubeSearchState> = combine(query, filter) { q, f -> q.trim() to f }
        .debounce { (q, f) ->
            val immediate = f != lastFilter || q.isEmpty()
            lastFilter = f
            if (immediate) 0L else DEBOUNCE_MS
        }
        .distinctUntilChanged()
        .flatMapLatest { (q, f) ->
            flow {
                if (q.isEmpty()) { emit(StubeSearchState.Idle); return@flow }
                // (7.39) wynik z pamięci (cofnięta litera, ta sama fraza) – od razu, bez sieci
                cached(q, f)?.let { emit(it); return@flow }
                emit(StubeSearchState.Loading(q, f))
                // niedokończone słowo: wyszukiwana jest najlepsza podpowiedź YouTube zaczynająca się od wpisanego tekstu
                // („ksiaz” → „książulo”) – wyniki na żywo trafne już po kilku literach
                val shown = runCatching { StubeSearch.bestQuery(q, complete(q)) }.getOrDefault(q)
                requests++
                val r = runCatching { engine(shown, f) }
                emit(r.fold({ StubeSearchState.Results(q, f, StubeSearch.rank(it.distinctBy { i -> i.key }, shown), shown).also { res -> if (res.items.isNotEmpty()) remember(q, f, res) } },
                    { StubeSearchState.Error(q, it.message ?: "Błąd wyszukiwania") }))
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, StubeSearchState.Idle)

    init { refreshHistory() }

    fun setQuery(q: String) { query.value = q.take(MAX_LEN) }
    fun type(s: String) { setQuery(query.value + s) }
    fun backspace() { if (query.value.isNotEmpty()) setQuery(query.value.dropLast(1)) }
    fun clear() { setQuery("") }
    fun setFilter(f: StubeSearch.Filter) { filter.value = f }

    /** Hasło do historii (otwarty wynik, głos) – zapis w tle, lista odświeżana. */
    fun remember(q: String = query.value) {
        val t = q.trim(); if (t.isEmpty()) return
        viewModelScope.launch { runCatching { StubeSearch.remember(t) }; refreshHistory() }
    }
    fun forget(q: String) { viewModelScope.launch { runCatching { StubeSearch.forget(q) }; refreshHistory() } }
    fun clearHistory() { viewModelScope.launch { runCatching { pl.iptv.tv.data.StubeHistory.clearSearches() }; refreshHistory() } }

    private val resultCache = object : LinkedHashMap<String, Pair<Long, StubeSearchState.Results>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, StubeSearchState.Results>>) = size > CACHE_MAX
    }
    private fun key(q: String, f: StubeSearch.Filter) = pl.iptv.tv.data.StubeLocale.gl + "|" + f.name + "|" + q.lowercase()
    private fun cached(q: String, f: StubeSearch.Filter) = synchronized(resultCache) { resultCache[key(q, f)] }?.takeIf { System.currentTimeMillis() - it.first < CACHE_TTL_MS }?.second
    private fun remember(q: String, f: StubeSearch.Filter, r: StubeSearchState.Results) { synchronized(resultCache) { resultCache[key(q, f)] = System.currentTimeMillis() to r } }

    fun refreshHistory() { viewModelScope.launch { historyFlow.value = runCatching { StubeSearch.history() }.getOrDefault(emptyList()) } }

    companion object {
        const val DEBOUNCE_MS = 220L
        /** (7.39) Pamięć wyników na żywo (fraza + filtr): liczba fraz i czas ważności. */
        const val CACHE_MAX = 40; const val CACHE_TTL_MS = 10 * 60_000L
        /** Podpowiedzi YouTube do dokończenia wpisywanej frazy (testy podmieniają; w Robolectric – brak, bez sieci). */
        @Volatile var complete: suspend (String) -> List<String> = { q -> if (android.os.Build.FINGERPRINT == "robolectric") emptyList() else pl.iptv.tv.data.YtSuggest.fetch(q) }
        const val MAX_LEN = 100
        /** Źródło wyników (testy podmieniają). */
        @Volatile var engine: suspend (String, StubeSearch.Filter) -> List<StubeSearch.Item> = { q, f -> YtKeyless.searchItems(q, f) }
    }
}
