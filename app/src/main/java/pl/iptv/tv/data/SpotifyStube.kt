package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * (7.45) Spotify w STube: playlisty konta, ostatnio słuchane i wyszukiwanie ([SpotifyAccount] – oficjalne Web API) pokazywane
 * jak listy STube. Spotify nie udostępnia dźwięku innym aplikacjom – każdy utwór jest dopasowywany do filmu YouTube
 * ([StubeImport.pick], jak przy imporcie playlist), stronami po [PAGE] (lista 300 utworów nie czeka na 300 wyszukiwań).
 */
object SpotifyStube {
    /** Przedrostek identyfikatora listy STube: „sp:” + odwołanie ([SpotifyAccount.tracks]: playlist/ID, album/ID, liked/me, search/fraza). */
    const val PREFIX = "sp:"
    const val PAGE = 20
    const val PARALLEL = 6
    const val TTL_MS = 10 * 60_000L
    const val TAB = "Spotify"
    const val SEARCH = "Szukaj w Spotify"
    const val SEARCH_HINT = "Utwór, wykonawca, album albo playlista"
    const val LIKED = "Polubione utwory"
    const val RECENT_PREFIX = "Ostatnio: "
    const val RECONNECT = "Połącz konto Spotify ponownie – ostatnio słuchane i polubione wymagają nowej zgody"

    private class Loaded(val at: Long, val tracks: List<StubeImport.Track>, val lists: List<SpotifyAccount.Item>)
    private val loaded = ConcurrentHashMap<String, Loaded>()
    private val matched = ConcurrentHashMap<String, YtVideo>()
    private val missed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Wyszukiwarka YouTube dla dopasowania (testy podmieniają). */
    @Volatile var searcher: suspend (String) -> List<YtVideo> = { YtKeyless.search(it) }
    /** Liczba wyszukiwań YouTube (testy). */
    @Volatile var searches = 0; private set

    fun clear() { loaded.clear(); matched.clear(); missed.clear(); searches = 0 }

    private suspend fun load(ref: String, force: Boolean): Loaded {
        loaded[ref]?.takeIf { !force && System.currentTimeMillis() - it.at < TTL_MS }?.let { return it }
        val l = if (ref.startsWith("search/")) SpotifyAccount.search(ref.removePrefix("search/")).let { Loaded(System.currentTimeMillis(), it.second, it.first) }
            else Loaded(System.currentTimeMillis(), SpotifyAccount.tracks(ref).second, emptyList())
        loaded[ref] = l
        return l
    }

    /** Playlisty i albumy znalezione dla listy wyszukiwania [ref] (inne listy – pusto). */
    suspend fun lists(ref: String): List<SpotifyAccount.Item> = if (ref.startsWith("search/")) load(ref, false).lists else emptyList()

    /** Strona filmów listy [ref] od pozycji [token] (null – początek) i znacznik następnej strony (null – koniec). */
    suspend fun page(ref: String, token: String?, force: Boolean = false): Pair<List<YtVideo>, String?> = withContext(Dispatchers.IO) {
        val all = load(ref, force && token == null).tracks
        val from = (token?.toIntOrNull() ?: 0).coerceIn(0, all.size)
        val to = minOf(all.size, from + PAGE)
        match(all.subList(from, to)) to (if (to < all.size) to.toString() else null)
    }

    /** Filmy YouTube dla utworów (kolejność zachowana, bez powtórzeń; niedopasowane pominięte). */
    suspend fun match(tracks: List<StubeImport.Track>): List<YtVideo> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        tracks.map { t ->
            async {
                val key = (t.artist + "|" + t.title).lowercase()
                matched[key] ?: if (key in missed) null else gate.withPermit {
                    searches++
                    val v = runCatching { StubeImport.pick(t, searcher("${t.artist} ${t.title}".trim())) }.getOrNull()
                    if (v != null) matched[key] = v else missed.add(key)
                    v
                }
            }
        }.awaitAll().filterNotNull().distinctBy { it.id }
    }
}
