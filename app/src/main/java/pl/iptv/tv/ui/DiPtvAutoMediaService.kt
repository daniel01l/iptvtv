package pl.iptv.tv.ui

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.QueueItem
import pl.iptv.tv.data.StubeLinks
import pl.iptv.tv.data.StubeQueue
import pl.iptv.tv.data.StubeSearch
import pl.iptv.tv.data.YtKeyless
import pl.iptv.tv.data.YtLyrics
import pl.iptv.tv.data.YtPlayable
import pl.iptv.tv.data.YtSession
import pl.iptv.tv.data.YtVideo
import java.util.concurrent.CopyOnWriteArraySet

/**
 * (7.40) Android Auto (Media Audio): biblioteka multimediów STube na ekranie samochodu (Media3 [MediaLibraryService], dla Android
 * Auto także `android.media.browse.MediaBrowserService`; deklaracja w `res/xml/automotive_app_desc.xml`).
 *
 * **Drzewo** ([ROOT_ID]): „Dla Ciebie” (zapisane „Moje linki”, składanki „Mix” i polecane z połączonej sesji YouTube; bez sesji –
 * popularna muzyka), „Muzyka” (kategoria Muzyka ze STube), „Na czasie” (popularne utwory), „Kolejka” (bieżący utwór + kolejka
 * trybu muzycznego). Utwory to odtwarzalne [MediaItem] (tytuł, wykonawca, okładka, `MEDIA_TYPE_MUSIC`), składanki i linki –
 * foldery z utworami.
 *
 * **Odtwarzanie**: ta sama sesja gra na jedynym odtwarzaczu STube ([YtEngine]) – wybór utworu w aucie to [YtEngine.load] +
 * [StubeQueue.replaceAll] (pozostałe utwory listy trafiają do kolejki), więc telefon i auto pokazują ten sam utwór, pozycję i
 * kolejkę w czasie rzeczywistym; ⏭ ⏮ ⏯ i przewijanie z kierownicy idą do tej samej kolejki ([AutoPlayer]). W aucie ścieżka
 * obrazu jest wyłączona ([YtEngine.setBackground]) – przy źródłach z osobnym dźwiękiem pobierany jest sam strumień audio.
 * Powiadomienie i pierwszy plan prowadzi [YtPlaybackService] (ta usługa trzyma do niej połączenie na czas życia).
 *
 * **Wyszukiwanie głosowe**: [Callback.onSearch] / [Callback.onGetSearchResult] oraz „odtwórz …” ([MediaItem.RequestMetadata.searchQuery])
 * – wyszukiwarka utworów STube ([YtKeyless.searchItems], filtr Muzyka).
 *
 * **Tekst piosenki**: Android Auto nie ma widoku tekstu, więc bieżący wers zsynchronizowanego tekstu ([YtLyrics], to samo
 * przesunięcie co w trybie muzycznym) jest podawany w wierszu wykonawcy ekranu „Teraz odtwarzane” ([Prefs.autoLyrics]).
 */
class DiPtvAutoMediaService : MediaLibraryService() {
    companion object {
        const val ROOT_ID = "diptv_root"
        const val FOR_YOU = "tab_for_you"; const val MUSIC = "tab_music"; const val TRENDING = "tab_trending"; const val QUEUE = "tab_queue"
        val TABS = listOf(FOR_YOU to "Dla Ciebie", MUSIC to "Muzyka", TRENDING to "Na czasie", QUEUE to "Kolejka")
        /** Przedrostki identyfikatorów: utwór, playlista / składanka YouTube, zapisany link. */
        const val P_VIDEO = "v:"; const val P_PLAYLIST = "pl:"; const val P_LINK = "link:"
        /** Identyfikator sesji – inny niż domyślny w [YtPlaybackService] (dwie sesje w jednej aplikacji muszą się różnić). */
        const val SESSION_ID = "diptv_auto"
        const val LYRIC_TICK_MS = 500L
        const val MAX_ITEMS = 100

        /** Utwór jako odtwarzalna pozycja listy auta. */
        fun videoItem(v: YtVideo): MediaItem = MediaItem.Builder().setMediaId(P_VIDEO + v.id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(v.title).setArtist(v.channel.removeSuffix(" - Topic").trim())
            .setArtworkUri(Uri.parse(v.thumb.ifBlank { "https://i.ytimg.com/vi/${v.id}/hqdefault.jpg" }))
            .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()

        /** Folder (zakładka, składanka, zapisany link). */
        fun folderItem(id: String, title: String, thumb: String = "", type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED): MediaItem =
            MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title)
                .apply { if (thumb.isNotBlank()) setArtworkUri(Uri.parse(thumb)) }
                .setIsPlayable(false).setIsBrowsable(true).setMediaType(type).build()).build()

        /** Strona [page] (od 0) listy po [size] pozycji. */
        fun <T> pageOf(list: List<T>, page: Int, size: Int): List<T> {
            if (size <= 0 || size == Int.MAX_VALUE) return list
            val from = page.coerceAtLeast(0).toLong() * size
            return if (from >= list.size) emptyList() else list.subList(from.toInt(), minOf(list.size.toLong(), from + size).toInt())
        }
    }

    private var session: MediaLibrarySession? = null
    private var autoPlayer: AutoPlayer? = null
    private var keepAlive: ListenableFuture<MediaController>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    /** Utwory z ostatnio pokazanych list (identyfikator → dane) i lista, z której pochodzą (reszta listy = kolejka po wyborze). */
    private val known = HashMap<String, YtVideo>()
    private val listings = HashMap<String, List<YtVideo>>()
    private val parentOf = HashMap<String, String>()
    private val searches = HashMap<String, List<YtVideo>>()

    override fun onCreate() {
        super.onCreate()
        val player = AutoPlayer(YtEngine.ensurePlayer(this), this)
        autoPlayer = player
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, YtPlayerActivity::class.java).putExtra(YtPlayerActivity.EXTRA_RESUME_CURRENT, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaLibrarySession.Builder(this, player, callback).setId(SESSION_ID).setSessionActivity(open).build()
        // usługa odtwarzania STube żyje razem z tą (jej sesja prowadzi powiadomienie i pierwszy plan podczas muzyki)
        keepAlive = runCatching { MediaController.Builder(this, SessionToken(this, ComponentName(this, YtPlaybackService::class.java))).buildAsync() }.getOrNull()
        YtEngine.listeners += engineListener
        if (YtEngine.active) loadLyrics()
    }

    // ---------------- drzewo ----------------

    private val root: MediaItem get() = folderItem(ROOT_ID, "D-iptv Player")
    private fun tabItem(id: String) = TABS.firstOrNull { it.first == id }?.let { folderItem(it.first, it.second, type = if (id == QUEUE) MediaMetadata.MEDIA_TYPE_PLAYLIST else MediaMetadata.MEDIA_TYPE_FOLDER_MIXED) }

    private fun remember(parent: String, list: List<YtVideo>): List<YtVideo> {
        val vids = list.filter { it.id.isNotBlank() && it.duration != "P0D" }.distinctBy { it.id }.take(MAX_ITEMS)
        listings[parent] = vids
        vids.forEach { known[it.id] = it; parentOf[it.id] = parent }
        return vids
    }

    private suspend fun kioskMusic(): List<YtVideo> = runCatching { YtKeyless.kiosk(YtKeyless.MUSIC) }.getOrDefault(emptyList())

    /** Pozycje folderu [parentId] (sieć w tle; błąd źródła – pusta lista zamiast awarii ekranu auta). */
    private suspend fun children(parentId: String): List<MediaItem>? = when {
        parentId == ROOT_ID -> TABS.mapNotNull { tabItem(it.first) }
        parentId == FOR_YOU -> {
            val folders = ArrayList<MediaItem>()
            runCatching { StubeLinks.all() }.getOrDefault(emptyList()).forEach { folders += folderItem(P_LINK + it.id, it.title, it.thumb, MediaMetadata.MEDIA_TYPE_PLAYLIST) }
            var vids: List<YtVideo> = emptyList()
            if (YtSession.connected && !YtSession.expired) runCatching { YtSession.home() }.getOrNull()?.let { p ->
                p.playlists.forEach { folders += folderItem(P_PLAYLIST + it.id, it.title, it.thumb, MediaMetadata.MEDIA_TYPE_PLAYLIST) }
                vids = p.videos
            }
            if (vids.isEmpty()) vids = kioskMusic()
            folders + remember(parentId, vids).map { videoItem(it) }
        }
        parentId == MUSIC -> {
            val cat = STubeScreen.CATEGORIES.firstOrNull { it.title == "Muzyka" }
            val vids = (if (cat != null) runCatching { STubeScreen.categoryRow(cat).load(null).tiles.filterIsInstance<STubeTile.Video>().map { it.v } }.getOrDefault(emptyList()) else emptyList())
                .ifEmpty { kioskMusic() }
            remember(parentId, vids).map { videoItem(it) }
        }
        parentId == TRENDING -> remember(parentId, kioskMusic()).map { videoItem(it) }
        parentId == QUEUE -> remember(parentId, queueVideos()).map { videoItem(it) }
        parentId.startsWith(P_PLAYLIST) -> remember(parentId, runCatching { YtKeyless.playlistCached(parentId.removePrefix(P_PLAYLIST)).second }.getOrDefault(emptyList())).map { videoItem(it) }
        parentId.startsWith(P_LINK) -> {
            val link = StubeLinks.all().firstOrNull { it.id == parentId.removePrefix(P_LINK) }
            remember(parentId, if (link == null) emptyList() else runCatching { StubeLinks.videos(link) }.getOrDefault(emptyList())).map { videoItem(it) }
        }
        else -> null
    }

    /** Bieżący utwór i dalsza kolejka trybu muzycznego (tylko pozycje STube). */
    private suspend fun queueVideos(): List<YtVideo> =
        listOfNotNull(YtEngine.video) + runCatching { StubeQueue.items() }.getOrDefault(emptyList()).filter { it.isVideo }.map { it.toVideo() }

    private suspend fun searchVideos(query: String): List<YtVideo> {
        val q = query.trim()
        if (q.isEmpty()) return kioskMusic()
        val music = runCatching { YtKeyless.searchItems(q, StubeSearch.Filter.MUSIC).filterIsInstance<StubeSearch.Item.Video>().map { it.video } }.getOrDefault(emptyList())
        return music.ifEmpty { runCatching { YtKeyless.search(q) }.getOrDefault(emptyList()) }
    }

    // ---------------- odtwarzanie ----------------

    /**
     * Żądanie odtworzenia z auta: pozycja listy ([P_VIDEO]…) albo polecenie głosowe „odtwórz …” (samo zapytanie). Wybrany utwór
     * startuje w silniku STube (sam dźwięk), a następne utwory tej samej listy zastępują kolejkę trybu muzycznego.
     */
    private suspend fun play(items: List<MediaItem>, startIndex: Int) {
        val first = items.getOrNull(if (startIndex in items.indices) startIndex else 0) ?: return
        val query = first.requestMetadata.searchQuery
        val list: List<YtVideo>; val at: Int
        if (!first.mediaId.startsWith(P_VIDEO) && !query.isNullOrBlank()) {
            list = remember("search:$query", searchVideos(query)); at = 0
        } else {
            val id = first.mediaId.removePrefix(P_VIDEO)
            val siblings = listings[parentOf[id]].orEmpty()
            val i = siblings.indexOfFirst { it.id == id }
            if (i >= 0) { list = siblings; at = i }
            else { list = listOf(known[id] ?: YtVideo(id, first.mediaMetadata.title?.toString().orEmpty(), first.mediaMetadata.artist?.toString().orEmpty())); at = 0 }
        }
        val v = list.getOrNull(at) ?: return
        // auto: bez ścieżki obrazu (osobny strumień audio – bez pobierania wideo w trasie); ekran telefonu po otwarciu włącza obraz sam
        if (YtPlayerActivity.active?.get() == null) YtEngine.setBackground(true)
        if (parentOf[v.id] == QUEUE && at > 0) {
            // utwór z zakładki „Kolejka”: wcześniejsze pozycje kolejki znikają, dalsze zostają
            runCatching { StubeQueue.replaceAll(list.drop(at + 1).map { QueueItem.of(it) }) }
        } else if (parentOf[v.id] != QUEUE) runCatching { StubeQueue.replaceAll(list.drop(at + 1).map { QueueItem.of(it) }) }
        YtEngine.load(this, v, fromStart = true)
        YtEngine.player?.playWhenReady = true
        session?.notifyChildrenChanged(QUEUE, Int.MAX_VALUE, null)
    }

    private fun <T> future(fallback: () -> T, block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        scope.launch {
            try { f.set(block()) } catch (e: CancellationException) { f.cancel(false); throw e } catch (e: Throwable) { f.set(fallback()) }
        }
        return f
    }

    private val callback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(root, params))

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when {
                mediaId == ROOT_ID -> root
                mediaId.startsWith(P_VIDEO) -> known[mediaId.removePrefix(P_VIDEO)]?.let { videoItem(it) }
                else -> tabItem(mediaId)
            }
            return com.google.common.util.concurrent.Futures.immediateFuture(if (item != null) LibraryResult.ofItem(item, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int,
                                   params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            future({ LibraryResult.ofItemList(ImmutableList.of<MediaItem>(), params) }) {
                val all = children(parentId)
                if (all == null) LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
                else LibraryResult.ofItemList(ImmutableList.copyOf(pageOf(all, page, pageSize)), params)
            }

        /** Wyszukiwanie (także głosowe): wyniki liczone w tle, auto dostaje powiadomienie i pobiera je przez [onGetSearchResult]. */
        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            scope.launch {
                val found = remember("search:$query", searchVideos(query))
                searches[query] = found
                runCatching { session.notifySearchResultChanged(browser, query, found.size, params) }
            }
            return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int,
                                       params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            future({ LibraryResult.ofItemList(ImmutableList.of<MediaItem>(), params) }) {
                val found = searches[query] ?: remember("search:$query", searchVideos(query)).also { searches[query] = it }
                LibraryResult.ofItemList(ImmutableList.copyOf(pageOf(found.map { videoItem(it) }, page, pageSize)), params)
            }

        /** Wybór utworu / polecenie głosowe: start w silniku STube; sesja nie dostaje własnej listy (odtwarzacz prowadzi [YtEngine]). */
        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int,
                                     startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            future({ MediaSession.MediaItemsWithStartPosition(ImmutableList.of<MediaItem>(), C.INDEX_UNSET, C.TIME_UNSET) }) {
                play(mediaItems, startIndex)
                MediaSession.MediaItemsWithStartPosition(ImmutableList.of<MediaItem>(), C.INDEX_UNSET, C.TIME_UNSET)
            }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
            future({ ArrayList<MediaItem>() as MutableList<MediaItem> }) { play(mediaItems, 0); ArrayList<MediaItem>() }
    }

    // ---------------- tekst piosenki w metadanych ----------------

    private var cues: List<StubeSaver.Cue> = emptyList()
    private var lyricDelay = 0L
    private var lyricJob: Job? = null
    private var lyricFor: String? = null

    private val engineListener = object : YtEngine.Listener {
        override fun onLoading(v: YtVideo) { cues = emptyList(); lyricFor = null; autoPlayer?.setLyric(null); session?.notifyChildrenChanged(QUEUE, Int.MAX_VALUE, null) }
        override fun onLoaded(p: YtPlayable) { loadLyrics() }
        override fun onStopped() { cues = emptyList(); lyricFor = null; autoPlayer?.setLyric(null); main.removeCallbacks(lyricTick) }
    }

    /** Zsynchronizowany tekst bieżącego utworu (raz na utwór, w tle) – tylko piosenki i tylko przy włączonym [Prefs.autoLyrics]. */
    private fun loadLyrics() {
        val v = YtEngine.video ?: return
        if (lyricFor == v.id || !Prefs.autoLyrics || !YtEngine.isSong(v, YtEngine.playable)) return
        lyricFor = v.id
        val title = YtEngine.playable?.title?.ifBlank { null } ?: v.title
        val artist = (YtEngine.playable?.channel?.ifBlank { null } ?: v.channel).removeSuffix("- Topic").trim()
        val sec = YtEngine.playable?.durationS ?: 0L
        lyricJob?.cancel()
        lyricJob = scope.launch {
            val r = runCatching { YtLyrics.find(title, artist, sec, v.id) }.getOrNull()?.takeIf { it.isSynced } ?: return@launch
            if (YtEngine.video?.id != v.id) return@launch
            cues = StubeSaver.fromLyrics(r.synced); lyricDelay = YtLyrics.delayFor(v.id)
            main.removeCallbacks(lyricTick); main.post(lyricTick)
        }
    }

    private val lyricTick = object : Runnable {
        override fun run() {
            val p = YtEngine.player
            if (cues.isEmpty() || p == null) return
            autoPlayer?.setLyric(if (Prefs.autoLyrics) StubeSaver.cueAt(cues, p.currentPosition - lyricDelay)?.replace('\n', ' ') else null)
            main.postDelayed(this, LYRIC_TICK_MS)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /** Powiadomienie odtwarzania i pierwszy plan prowadzi [YtPlaybackService] – bez drugiego powiadomienia dla tej samej muzyki. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {}

    override fun onDestroy() {
        YtEngine.listeners -= engineListener
        main.removeCallbacks(lyricTick); lyricJob?.cancel(); scope.cancel()
        session?.release(); session = null; autoPlayer = null
        keepAlive?.let { MediaController.releaseFuture(it) }; keepAlive = null
        super.onDestroy()
    }

    /**
     * Odtwarzacz sesji auta na silniku STube: metadane z [YtEngine.metadata] (+ bieżący wers tekstu w wierszu wykonawcy),
     * ⏭ – następny z kolejki / propozycji, ⏮ – poprzedni utwór (po pierwszych sekundach: od początku), stop – koniec odtwarzania.
     * Listą utworów zarządza [YtEngine] – polecenia sesji zmieniające listę odtwarzacza są tu puste (utwór wybiera [play]).
     */
    private class AutoPlayer(private val exo: ExoPlayer, private val ctx: Context) : ForwardingPlayer(exo) {
        private val raw = CopyOnWriteArraySet<Player.Listener>()
        private var lyric: String? = null
        private val nav = setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_STOP)

        /** Nowy wers (null – brak): ekran auta dostaje zmienione metadane tylko przy innej treści. */
        fun setLyric(line: String?) {
            val l = line?.takeIf { it.isNotBlank() }
            if (l == lyric) return
            lyric = l
            val m = getMediaMetadata()
            raw.forEach { runCatching { it.onMediaMetadataChanged(m) } }
        }

        override fun addListener(listener: Player.Listener) { raw += listener; super.addListener(listener) }
        override fun removeListener(listener: Player.Listener) { raw -= listener; super.removeListener(listener) }

        override fun getMediaMetadata(): MediaMetadata {
            val base = YtEngine.metadata()
            val l = lyric ?: return base
            return base.buildUpon().setArtist("♪ $l").setAlbumTitle(base.artist).build()
        }

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().addAll(*nav.toIntArray()).build()
        override fun isCommandAvailable(command: Int) = command in nav || super.isCommandAvailable(command)
        override fun seekToNext() = YtEngine.next()
        override fun seekToNextMediaItem() = YtEngine.next()
        override fun seekToPrevious() { if (exo.currentPosition > 5_000 || !YtEngine.canGoBack) exo.seekTo(0) else YtEngine.previous(ctx) }
        override fun seekToPreviousMediaItem() = seekToPrevious()
        override fun stop() = YtEngine.stop()
        /** Przygotowanie odtwarzacza prowadzi silnik (wczytanie strumieni trwa) – puste polecenie nie kończy bieżącego utworu. */
        override fun prepare() { if (exo.mediaItemCount > 0 && exo.playbackState == Player.STATE_IDLE) super.prepare() }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>) {}
        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {}
        override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) {}
        override fun setMediaItem(mediaItem: MediaItem) {}
        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {}
        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {}
        override fun addMediaItem(mediaItem: MediaItem) {}
        override fun addMediaItem(index: Int, mediaItem: MediaItem) {}
        override fun addMediaItems(mediaItems: MutableList<MediaItem>) {}
        override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {}
        override fun clearMediaItems() {}
        override fun removeMediaItem(index: Int) {}
        override fun removeMediaItems(fromIndex: Int, toIndex: Int) {}
    }
}
