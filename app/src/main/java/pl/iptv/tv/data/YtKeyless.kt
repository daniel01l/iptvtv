package pl.iptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Listy i wyszukiwanie YouTube bez klucza API i bez konta (strony YouTube przez NewPipeExtractor).
 * STube działa dzięki temu od razu po instalacji; z kluczem/kontem rzędy biorą dane z YouTube Data API v3,
 * a te listy są zapasem przy błędzie API (np. wyczerpany limit).
 */
object YtKeyless {
    const val MUSIC = "trending_music"; const val LIVE = "live"; const val GAMING = "trending_gaming"
    const val MOVIES = "trending_movies_and_shows"; const val PODCASTS = "trending_podcasts_episodes"
    const val TRENDING = "Trending"

    /** Źródło danych (testy podmieniają na wersję bez sieci). */
    interface Source {
        fun kiosk(id: String): List<YtVideo>
        fun search(q: String): List<YtVideo>
        /** Propozycje YouTube po filmie (lista „Następne” – kolejność z zachowań innych widzów). */
        fun related(id: String): List<YtVideo> = emptyList()
        /** (7.14) Playlista YouTube: nazwa i utwory (do [MAX] pozycji) – przesyłanie linków do STube. */
        fun playlist(id: String): Pair<String, List<YtVideo>> = "" to emptyList()
        /** (7.39) Kanał z adresu (@handle, /channel/UC…, /c/…): nazwa, awatar, id i najnowsze filmy (od najnowszego). */
        fun channel(url: String): ChannelData = ChannelData()
        /**
         * (7.17) Wyszukiwanie z rodzajem wyników ([StubeSearch.Filter]): filmy, kanały, playlisty, muzyka, na żywo.
         * Domyślnie (źródła testowe) – same filmy z [search]; „Na żywo” – filmy o czasie „P0D”.
         */
        fun searchItems(q: String, filter: StubeSearch.Filter): List<StubeSearch.Item> {
            val v = search(q).map { StubeSearch.Item.Video(it, it.duration == "P0D") }
            return when (filter) {
                StubeSearch.Filter.CHANNELS, StubeSearch.Filter.PLAYLISTS -> emptyList()
                StubeSearch.Filter.LIVE -> v.filter { it.live }
                else -> v
            }
        }
    }

    /** (7.39) Dane kanału: [videos] od najnowszego (pierwsza strona zakładki „Wideo”). */
    data class ChannelData(val id: String = "", val name: String = "", val avatar: String = "", val url: String = "", val videos: List<YtVideo> = emptyList())

    object NewPipeSource : Source {
        override fun channel(url: String): ChannelData {
            YtStreams.ensureInit()
            val yt = ServiceList.YouTube
            val info = org.schabi.newpipe.extractor.channel.ChannelInfo.getInfo(yt, url)
            val tab = info.tabs.firstOrNull { it.contentFilters.contains(org.schabi.newpipe.extractor.channel.tabs.ChannelTabs.VIDEOS) }
            val vids = if (tab == null) emptyList() else org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo.getInfo(yt, tab).relatedItems
                .filterIsInstance<StreamInfoItem>().mapNotNull(::video).map { v -> if (v.channel.isBlank()) v.copy(channel = info.name.orEmpty()) else v }
            return ChannelData(info.id.orEmpty(), info.name.orEmpty(), info.avatars.maxByOrNull { it.height }?.url.orEmpty(), info.url.orEmpty().ifBlank { url }, vids)
        }
        override fun kiosk(id: String): List<YtVideo> {
            YtStreams.ensureInit()
            val e = ServiceList.YouTube.kioskList.getExtractorById(id, null)
            e.fetchPage()
            return KioskInfo.getInfo(e).relatedItems.filterIsInstance<StreamInfoItem>().mapNotNull(::video)
        }
        override fun search(q: String): List<YtVideo> {
            YtStreams.ensureInit()
            val yt = ServiceList.YouTube
            return SearchInfo.getInfo(yt, yt.searchQHFactory.fromQuery(q.trim(), listOf("videos"), ""))
                .relatedItems.filterIsInstance<StreamInfoItem>().mapNotNull(::video)
        }
        override fun related(id: String): List<YtVideo> {
            YtStreams.ensureInit()
            return org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$id")
                .relatedItems.filterIsInstance<StreamInfoItem>().mapNotNull(::video)
        }
        override fun playlist(id: String): Pair<String, List<YtVideo>> {
            YtStreams.ensureInit()
            val yt = ServiceList.YouTube; val url = "https://www.youtube.com/playlist?list=$id"
            val info = org.schabi.newpipe.extractor.playlist.PlaylistInfo.getInfo(yt, url)
            val out = ArrayList<YtVideo>()
            info.relatedItems.filterIsInstance<StreamInfoItem>().mapNotNullTo(out, ::video)
            var next = info.nextPage
            while (next != null && out.size < StubeImport.MAX_ITEMS) {
                val page = org.schabi.newpipe.extractor.playlist.PlaylistInfo.getMoreItems(yt, url, next)
                page.items.filterIsInstance<StreamInfoItem>().mapNotNullTo(out, ::video); next = page.nextPage
            }
            return info.name.orEmpty() to out
        }
        override fun searchItems(q: String, filter: StubeSearch.Filter): List<StubeSearch.Item> {
            YtStreams.ensureInit()
            val yt = ServiceList.YouTube
            // filtry treści NewPipe: wszystko (pusta lista), filmy, kanały, playlisty, utwory YouTube Music
            val content = when (filter) {
                StubeSearch.Filter.ALL -> emptyList()
                StubeSearch.Filter.VIDEOS, StubeSearch.Filter.LIVE -> listOf("videos")
                StubeSearch.Filter.CHANNELS -> listOf("channels")
                StubeSearch.Filter.PLAYLISTS -> listOf("playlists")
                StubeSearch.Filter.MUSIC -> listOf("music_songs")
            }
            val items = SearchInfo.getInfo(yt, yt.searchQHFactory.fromQuery(q.trim(), content, "")).relatedItems.mapNotNull { i ->
                when (i) {
                    is StreamInfoItem -> video(i)?.let { StubeSearch.Item.Video(it, it.duration == "P0D") }
                    is org.schabi.newpipe.extractor.channel.ChannelInfoItem -> channelId(i.url)?.let { id ->
                        StubeSearch.Item.Channel(id, i.name.orEmpty(), i.thumbnails.maxByOrNull { it.height }?.url.orEmpty(), i.subscriberCount) }
                    is org.schabi.newpipe.extractor.playlist.PlaylistInfoItem -> playlistId(i.url)?.let { id ->
                        StubeSearch.Item.Playlist(YtPlaylist(id, i.name.orEmpty(), i.thumbnails.maxByOrNull { it.height }?.url.orEmpty(), i.streamCount.toInt()), i.uploaderName.orEmpty()) }
                    else -> null
                }
            }
            return if (filter == StubeSearch.Filter.LIVE) items.filter { it is StubeSearch.Item.Video && it.live } else items
        }
    }

    @Volatile var source: Source = NewPipeSource

    private const val TTL = 10 * 60_000L
    private val cache = HashMap<String, Pair<Long, List<YtVideo>>>()
    fun clearCache() { synchronized(cache) { cache.clear() }; synchronized(channelCache) { channelCache.clear() } }

    suspend fun kiosk(id: String, force: Boolean = false): List<YtVideo> = withContext(Dispatchers.IO) {
        if (!force) synchronized(cache) { cache[id]?.takeIf { System.currentTimeMillis() - it.first < TTL }?.let { return@withContext it.second } }
        val l = try { source.kiosk(id) } catch (e: Exception) { throw YtException(YtStreams.message(e)) }
        synchronized(cache) { cache[id] = System.currentTimeMillis() to l }
        l
    }

    suspend fun search(q: String): List<YtVideo> = withContext(Dispatchers.IO) {
        try { source.search(q) } catch (e: Exception) { throw YtException(YtStreams.message(e)) }
    }

    /** Propozycje po filmie [id] (pamięć podręczna jak listy – miksy nie pytają YouTube przy każdym otwarciu). */
    suspend fun related(id: String): List<YtVideo> = withContext(Dispatchers.IO) {
        val k = "rel:$id"
        synchronized(cache) { cache[k]?.takeIf { System.currentTimeMillis() - it.first < TTL }?.let { return@withContext it.second } }
        val l = try { source.related(id) } catch (e: Exception) { throw YtException(YtStreams.message(e)) }
        synchronized(cache) { cache[k] = System.currentTimeMillis() to l }
        l
    }

    /** Playlista YouTube [id] (przesyłanie linków): nazwa i utwory; błąd → [YtException]. */
    /**
     * Playlista [id]. (Po 7.40) Lista prywatna / tylko dla zalogowanych (ekstraktor bez konta jej nie widzi albo zwraca pustą)
     * oraz listy konta WL / LL – przez połączoną sesję ([YtSession.playlist]); bez sesji – komunikat, że trzeba połączyć konto.
     */
    suspend fun playlist(id: String): Pair<String, List<YtVideo>> = withContext(Dispatchers.IO) {
        val real = source === NewPipeSource
        if (real && id in YtSession.ACCOUNT_LISTS) return@withContext YtSession.playlist(id).let { (n, v) -> n.ifBlank { if (id == "WL") "Do obejrzenia" else "Polubione filmy" } to v }
        var failure: Exception? = null
        val open = try { source.playlist(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failure = e; "" to emptyList() }
        if (open.second.isNotEmpty() || !real || id.startsWith("RD")) { failure?.let { throw YtException(YtStreams.message(it)) }; return@withContext open }
        if (!YtSession.connected) throw YtException(YtSession.PRIVATE_NEEDS_SESSION, 401)
        YtSession.playlist(id).let { (n, v) -> n.ifBlank { open.first } to v }
    }

    private val playlistCache = HashMap<String, Pair<Long, Pair<String, List<YtVideo>>>>()

    /** (7.39) Playlista / składanka [id] z pamięcią [TTL] („Moje linki”, składanki konta) – powrót do źródła bez ponownego pobierania. */
    suspend fun playlistCached(id: String, force: Boolean = false): Pair<String, List<YtVideo>> {
        if (!force) synchronized(playlistCache) { playlistCache[id]?.takeIf { System.currentTimeMillis() - it.first < TTL }?.let { return it.second } }
        val r = playlist(id)
        if (r.second.isNotEmpty()) synchronized(playlistCache) { if (playlistCache.size > 30) playlistCache.clear(); playlistCache[id] = System.currentTimeMillis() to r }
        return r
    }

    /** (7.17) Wyszukiwanie z rodzajem wyników (panel wyszukiwania STube); błąd → [YtException]. */
    suspend fun searchItems(q: String, filter: StubeSearch.Filter): List<StubeSearch.Item> = withContext(Dispatchers.IO) {
        try { source.searchItems(q, filter) } catch (e: Exception) { throw YtException(YtStreams.message(e)) }
    }

    private val channelCache = HashMap<String, Pair<Long, ChannelData>>()

    /** (7.39) Kanał [url] z najnowszymi filmami (pamięć [TTL] – panel „Więcej z kanału” i propozycja następnego filmu nie pytają dwa razy). */
    suspend fun channel(url: String, force: Boolean = false): ChannelData = withContext(Dispatchers.IO) {
        val k = url.trim().removeSuffix("/")
        if (!force) synchronized(channelCache) { channelCache[k]?.takeIf { System.currentTimeMillis() - it.first < TTL }?.let { return@withContext it.second } }
        val real = source === NewPipeSource
        var failure: Exception? = null
        var d = try { source.channel(k) } catch (e: Exception) { failure = e; ChannelData(id = channelId(k).orEmpty(), url = k) }
        // (7.40) filmy ze strony kanału w języku STube (polskie tytuły, wiek filmu) – gdy się nie uda, zostają dane NewPipe
        if (real) (d.id.takeIf { it.startsWith("UC") } ?: channelId(d.url) ?: channelId(k))?.let { id ->
            val direct = YtSession.channelVideos(id).map { v -> v.copy(channel = v.channel.ifBlank { d.name }, channelUrl = v.channelUrl.ifBlank { d.url.ifBlank { k } }) }
            if (direct.isNotEmpty()) d = d.copy(videos = direct)
        }
        failure?.let { e -> if (d.videos.isEmpty()) throw YtException(YtStreams.message(e)) }
        synchronized(channelCache) { if (channelCache.size > 40) channelCache.clear(); channelCache[k] = System.currentTimeMillis() to d }
        d
    }

    /** Adres kanału z identyfikatora (UC…). */
    fun channelUrl(id: String) = "https://www.youtube.com/channel/$id"

    /** Kanał z adresu (/channel/UC…). */
    fun channelId(url: String): String? = Regex("/channel/([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
    /** Playlista z adresu (list=…). */
    fun playlistId(url: String): String? = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)

    /** Identyfikator z adresu filmu (watch?v=…, youtu.be/…, /shorts/…). */
    fun idOf(url: String): String? =
        Regex("(?:v=|youtu\\.be/|/shorts/|/live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    /** Czas w sekundach → ISO 8601 (jak w YouTube Data API); transmisja na żywo → „P0D”. */
    fun isoDuration(seconds: Long, live: Boolean = false): String {
        if (live || seconds < 0) return "P0D"
        if (seconds == 0L) return ""
        val h = seconds / 3600; val m = seconds % 3600 / 60; val s = seconds % 60
        return "PT" + (if (h > 0) "${h}H" else "") + (if (m > 0) "${m}M" else "") + (if (s > 0) "${s}S" else "")
    }

    fun video(i: StreamInfoItem): YtVideo? {
        val id = idOf(i.url) ?: return null
        val live = i.streamType == StreamType.LIVE_STREAM || i.streamType == StreamType.AUDIO_LIVE_STREAM
        // miniatura: największa z listy (YouTube podaje kilka rozmiarów)
        val thumb = i.thumbnails.maxByOrNull { it.height }?.url.orEmpty()
        // (7.22) wyświetlenia i awatar kanału (pionowy feed na telefonie); brak w wyniku – 0 / pusty
        val views = runCatching { i.viewCount }.getOrDefault(-1L).coerceAtLeast(0L)
        val avatar = runCatching { i.uploaderAvatars.maxByOrNull { it.height }?.url }.getOrNull().orEmpty()
        // (7.39) data publikacji (podpis „3 dni temu”) i adres kanału („Więcej z kanału”, następny film twórcy)
        val published = runCatching { i.uploadDate?.offsetDateTime()?.toInstant()?.toString() }.getOrNull().orEmpty()
        val chUrl = runCatching { i.uploaderUrl }.getOrNull().orEmpty()
        return YtVideo(id, i.name, i.uploaderName.orEmpty(), thumb, published, isoDuration(i.duration, live), views = views, channelThumb = avatar, channelUrl = chUrl)
    }
}
