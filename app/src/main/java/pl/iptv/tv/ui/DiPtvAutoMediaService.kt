package pl.iptv.tv.ui

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.R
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
 * **Drzewo** ([ROOT_ID], najwyżej 4 zakładki – tyle pokazuje Android Auto): „Dla Ciebie” (zapisane „Moje linki”, składanki „Mix”
 * i polecane z połączonej sesji YouTube; bez sesji – popularna muzyka), „Muzyka” (folder „Na czasie” + kategoria Muzyka ze STube),
 * „Kolejka” (bieżący utwór + kolejka trybu muzycznego, a przy pustej kolejce – propozycje), „Korektor” (presety z krzywą,
 * wizualizacja na okładce, tekst w aucie).
 *
 * **Odtwarzanie**: ta sama sesja gra na jedynym odtwarzaczu STube ([YtEngine]) – wybór utworu w aucie to [YtEngine.load] +
 * [StubeQueue.replaceAll]. (Po 7.45) Odtwarzacz sesji ([AutoPlayer]) wystawia własną oś czasu ([QueueTimeline]: bieżący utwór +
 * kolejka z tytułami i okładkami) – ekran kolejki Android Auto pokazuje to samo co telefon, a wybór pozycji przechodzi do niej.
 *
 * **Tekst piosenki** (Po 7.45): ten sam tekst co na telefonie ([YtLyrics.shownFor] – wersja wybrana / pokazana w odtwarzaczu) i ta
 * sama oś czasu ([StubeSaver.songPos]: wyprzedzenie, bieżące przesunięcie synchronizacji – zmiana na telefonie działa od razu,
 * fragmenty pominięte przez SponsorBlock); wers zmieniany na granicy wiersza, nie co stały odstęp.
 *
 * **Korektor** (Po 7.45): przyciski „Teraz odtwarzane” ([CMD_EQ] – następny preset, [CMD_VIZ] – wizualizacja), lista presetów
 * w zakładce „Korektor”, a widmo, krzywa i wers rysowane na okładce ([AutoEqViz]).
 */
class DiPtvAutoMediaService : MediaLibraryService() {
    companion object {
        const val ROOT_ID = "diptv_root"
        const val FOR_YOU = "tab_for_you"; const val MUSIC = "tab_music"; const val TRENDING = "tab_trending"; const val QUEUE = "tab_queue"
        const val EQ = "tab_eq"; const val QUEUE_EMPTY = "q_empty"
        val TABS = listOf(FOR_YOU to "Dla Ciebie", MUSIC to "Muzyka", QUEUE to "Kolejka", EQ to "Korektor")
        /** Przedrostki identyfikatorów: utwór, playlista / składanka YouTube, zapisany link, preset korektora. */
        const val P_VIDEO = "v:"; const val P_PLAYLIST = "pl:"; const val P_LINK = "link:"; const val P_EQ = "eq:"
        const val EQ_VIZ = "eq_viz"; const val EQ_LYRICS = "eq_lyrics"
        /** Identyfikator sesji – inny niż domyślny w [YtPlaybackService] (dwie sesje w jednej aplikacji muszą się różnić). */
        const val SESSION_ID = "diptv_auto"
        const val LYRIC_TICK_MS = 500L
        const val LYRIC_MIN_TICK_MS = 40L
        const val HOUSEKEEP_MS = 1_000L
        const val MAX_ITEMS = 100
        /** Najwięcej pozycji osi czasu (ekran kolejki auta). */
        const val QUEUE_MAX = 50
        const val RELATED_MAX = 20
        const val CMD_EQ = "pl.iptv.tv.auto.EQ_NEXT"; const val CMD_VIZ = "pl.iptv.tv.auto.EQ_VIZ"

        /** Utwór jako odtwarzalna pozycja listy auta. */
        fun videoItem(v: YtVideo): MediaItem = MediaItem.Builder().setMediaId(P_VIDEO + v.id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(v.title).setArtist(v.channel.removeSuffix(" - Topic").trim())
            .setArtworkUri(Uri.parse(v.thumb.ifBlank { "https://i.ytimg.com/vi/${v.id}/hqdefault.jpg" }))
            .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()

        /** Folder (zakładka, składanka, zapisany link). */
        fun folderItem(id: String, title: String, thumb: String = "", type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, subtitle: String? = null): MediaItem =
            MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title)
                .apply { if (thumb.isNotBlank()) setArtworkUri(Uri.parse(thumb)); if (subtitle != null) setSubtitle(subtitle).setArtist(subtitle) }
                .setIsPlayable(false).setIsBrowsable(true).setMediaType(type).build()).build()

        /** Pozycja-przełącznik (preset korektora, opcja): „odtwarzalna”, wybór zmienia ustawienie zamiast utworu. */
        fun actionItem(id: String, title: String, subtitle: String, art: ByteArray? = null): MediaItem =
            MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtist(subtitle)
                .apply { if (art != null) setArtworkData(art, MediaMetadata.PICTURE_TYPE_OTHER) }
                .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()

        /** Strona [page] (od 0) listy po [size] pozycji. */
        fun <T> pageOf(list: List<T>, page: Int, size: Int): List<T> {
            if (size <= 0 || size == Int.MAX_VALUE) return list
            val from = page.coerceAtLeast(0).toLong() * size
            return if (from >= list.size) emptyList() else list.subList(from.toInt(), minOf(list.size.toLong(), from + size).toInt())
        }

        /** Następna granica wersu (początek albo koniec kwestii) po [songMs] – moment kolejnej zmiany tekstu; null – brak. */
        fun nextBoundary(cues: List<StubeSaver.Cue>, songMs: Long): Long? {
            var best: Long? = null
            for (c in cues) {
                if (c.startMs > songMs && (best == null || c.startMs < best)) best = c.startMs
                if (c.endMs > songMs && (best == null || c.endMs < best)) best = c.endMs
            }
            return best
        }

        /** Nazwa presetu korektora. */
        fun presetName(p: Int = Prefs.ytEqPreset): String = YtEq.PRESETS.getOrElse(p) { YtEq.PRESETS[0] }

        /** Ostatnio uruchomiona usługa (testy). */
        @Volatile var instance: DiPtvAutoMediaService? = null; private set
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
    private var queueVersion = -1
    private val viz = AutoEqViz()

    override fun onCreate() {
        super.onCreate()
        instance = this
        val player = AutoPlayer(YtEngine.ensurePlayer(this), this) { i -> playTimelineAt(i) }
        autoPlayer = player
        val open = PendingIntent.getActivity(this, 1,
            Intent(this, YtPlayerActivity::class.java).putExtra(YtPlayerActivity.EXTRA_RESUME_CURRENT, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        @Suppress("DEPRECATION")
        session = MediaLibrarySession.Builder(this, player, callback).setId(SESSION_ID).setSessionActivity(open).setCustomLayout(buttons()).build()
        // usługa odtwarzania STube żyje razem z tą (jej sesja prowadzi powiadomienie i pierwszy plan podczas muzyki)
        keepAlive = runCatching { MediaController.Builder(this, SessionToken(this, ComponentName(this, YtPlaybackService::class.java))).buildAsync() }.getOrNull()
        YtEngine.listeners += engineListener
        // zmiana tekstu / synchronizacji na telefonie – od razu w aucie
        scope.launch { YtLyrics.changes.drop(1).collect { loadLyrics(force = true) } }
        if (YtEngine.active) { loadLyrics(); refreshQueue() }
        main.post(housekeep)
    }

    // ---------------- drzewo ----------------

    private val root: MediaItem get() = folderItem(ROOT_ID, "D-iptv Player")
    private fun tabItem(id: String) = TABS.firstOrNull { it.first == id }?.let { folderItem(it.first, it.second) }
        ?: if (id == TRENDING) folderItem(TRENDING, "Na czasie") else null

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
            listOf(folderItem(TRENDING, "Na czasie")) + remember(parentId, vids).map { videoItem(it) }
        }
        parentId == TRENDING || parentId == QUEUE_EMPTY -> remember(parentId, kioskMusic()).map { videoItem(it) }
        parentId == QUEUE -> {
            runCatching { StubeQueue.items() }
            val vids = remember(parentId, listOfNotNull(YtEngine.video) + upcoming())
            if (vids.isEmpty()) listOf(folderItem(QUEUE_EMPTY, "Kolejka jest pusta", subtitle = "Posłuchaj utworów „Na czasie”"))
            else vids.map { videoItem(it) }
        }
        parentId == EQ -> eqItems()
        parentId.startsWith(P_PLAYLIST) -> remember(parentId, runCatching { YtKeyless.playlistCached(parentId.removePrefix(P_PLAYLIST)).second }.getOrDefault(emptyList())).map { videoItem(it) }
        parentId.startsWith(P_LINK) -> {
            val link = StubeLinks.all().firstOrNull { it.id == parentId.removePrefix(P_LINK) }
            remember(parentId, if (link == null) emptyList() else runCatching { StubeLinks.videos(link) }.getOrDefault(emptyList())).map { videoItem(it) }
        }
        else -> null
    }

    /**
     * Następne utwory: kolejka trybu muzycznego (tylko pozycje STube, synchronicznie z [StubeQueue.cached]); przy pustej kolejce –
     * propozycje do bieżącego utworu (to, co zagra autoodtwarzanie).
     */
    private fun upcoming(): List<YtVideo> {
        val cur = YtEngine.video?.id
        val q = StubeQueue.cached.filter { it.isVideo }.map { it.toVideo() }.filter { it.id != cur }
        if (q.isNotEmpty()) return q.take(QUEUE_MAX)
        return YtEngine.playable?.related.orEmpty().filter { it.id != cur && it.duration != "P0D" }.distinctBy { it.id }.take(RELATED_MAX)
    }

    private suspend fun searchVideos(query: String): List<YtVideo> {
        val q = query.trim()
        if (q.isEmpty()) return kioskMusic()
        val music = runCatching { YtKeyless.searchItems(q, StubeSearch.Filter.MUSIC).filterIsInstance<StubeSearch.Item.Video>().map { it.video } }.getOrDefault(emptyList())
        return music.ifEmpty { runCatching { YtKeyless.search(q) }.getOrDefault(emptyList()) }
    }

    // ---------------- korektor ----------------

    private fun eqItems(): List<MediaItem> {
        val cur = Prefs.ytEqPreset
        val presets = YtEq.PRESETS.indices.map { i ->
            actionItem(P_EQ + i, (if (i == cur) "✓ " else "") + YtEq.PRESETS[i], if (i == cur) "Aktywny" else "Wybierz preset", AutoEqViz.presetIcon(i))
        }
        return presets + listOf(
            actionItem(EQ_VIZ, "Wizualizacja korektora: " + (if (Prefs.autoEqViz) "wł." else "wył."), "Widmo i krzywa na okładce utworu"),
            actionItem(EQ_LYRICS, "Tekst piosenki w aucie: " + (if (Prefs.autoLyrics) "wł." else "wył."), "Bieżący wers pod tytułem i na okładce"))
    }

    /** Wybór z listy „Korektor” (true – to było ustawienie, nie utwór). */
    private fun handleAction(id: String): Boolean {
        when {
            id.startsWith(P_EQ) -> setPreset(id.removePrefix(P_EQ).toIntOrNull() ?: return true)
            id == EQ_VIZ -> setViz(!Prefs.autoEqViz)
            id == EQ_LYRICS -> { Prefs.autoLyrics = !Prefs.autoLyrics; if (Prefs.autoLyrics) loadLyrics(force = true) else { autoPlayer?.setLyric(null); main.removeCallbacks(lyricTick) } }
            else -> return false
        }
        session?.notifyChildrenChanged(EQ, Int.MAX_VALUE, null)
        return true
    }

    /** Preset korektora (to samo ustawienie co panel korektora na telefonie). */
    fun setPreset(p: Int) {
        Prefs.ytEqPreset = p.coerceIn(0, YtEq.PRESETS.size - 1)
        YtEngine.eq?.apply(Prefs.ytEqPreset)
        refreshButtons(); renderViz(force = true)
        session?.notifyChildrenChanged(EQ, Int.MAX_VALUE, null)
    }

    private fun setViz(on: Boolean) {
        Prefs.autoEqViz = on
        if (!on) { StubeAudioSpectrumAnalyzer.autoActive = false; autoPlayer?.setArtwork(null) } else renderViz(force = true)
        refreshButtons()
    }

    private val eqCommand = SessionCommand(CMD_EQ, Bundle.EMPTY)
    private val vizCommand = SessionCommand(CMD_VIZ, Bundle.EMPTY)

    /** Przyciski ekranu „Teraz odtwarzane”: następny preset korektora (z nazwą bieżącego) i wizualizacja. */
    @Suppress("DEPRECATION")
    private fun buttons(): ImmutableList<CommandButton> = ImmutableList.of(
        CommandButton.Builder().setDisplayName("Korektor: " + presetName()).setIconResId(R.drawable.ic_auto_eq).setSessionCommand(eqCommand).build(),
        CommandButton.Builder().setDisplayName("Wizualizacja: " + (if (Prefs.autoEqViz) "wł." else "wył.")).setIconResId(R.drawable.ic_auto_viz).setSessionCommand(vizCommand).build())

    @Suppress("DEPRECATION")
    private fun refreshButtons() { runCatching { session?.setCustomLayout(buttons()) } }

    // ---------------- odtwarzanie ----------------

    /**
     * Żądanie odtworzenia z auta: pozycja listy ([P_VIDEO]…) albo polecenie głosowe „odtwórz …” (samo zapytanie). Wybrany utwór
     * startuje w silniku STube (sam dźwięk), a następne utwory tej samej listy zastępują kolejkę trybu muzycznego.
     */
    private suspend fun play(items: List<MediaItem>, startIndex: Int) {
        val first = items.getOrNull(if (startIndex in items.indices) startIndex else 0) ?: return
        if (handleAction(first.mediaId)) return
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
        if (parentOf[v.id] == QUEUE) { playUpcoming(v); return }
        startVideo(v, list.drop(at + 1))
    }

    /** Start utworu [v] z kolejką [rest]. */
    private suspend fun startVideo(v: YtVideo, rest: List<YtVideo>?) {
        // auto: bez ścieżki obrazu (osobny strumień audio – bez pobierania wideo w trasie); ekran telefonu po otwarciu włącza obraz sam
        if (YtPlayerActivity.active?.get() == null) YtEngine.setBackground(true)
        if (rest != null) runCatching { StubeQueue.replaceAll(rest.map { QueueItem.of(it) }) }
        YtEngine.load(this, v, fromStart = true)
        YtEngine.player?.playWhenReady = true
        refreshQueue()
    }

    /** Utwór z kolejki (lista „Kolejka” albo ekran kolejki auta): wcześniejsze pozycje kolejki znikają, dalsze zostają. */
    private suspend fun playUpcoming(v: YtVideo) {
        if (v.id == YtEngine.video?.id) { YtEngine.player?.playWhenReady = true; return }
        val q = runCatching { StubeQueue.items() }.getOrDefault(emptyList())
        val i = q.indexOfFirst { it.isVideo && it.ref == v.id }
        startVideo(v, if (i >= 0) q.drop(i + 1).filter { it.isVideo }.map { it.toVideo() } else null)
    }

    /** Wybór pozycji [index] osi czasu (ekran kolejki auta; 0 – bieżący utwór). */
    private fun playTimelineAt(index: Int) {
        val v = autoPlayer?.videoAt(index) ?: return
        scope.launch { playUpcoming(v) }
    }

    /** Kolejka zmieniona (telefon, auto, koniec utworu): nowa oś czasu odtwarzacza i lista „Kolejka”. */
    private fun refreshQueue() {
        queueVersion = StubeQueue.version
        scope.launch {
            runCatching { StubeQueue.items() }
            autoPlayer?.setUpcoming(upcoming())
            session?.notifyChildrenChanged(QUEUE, Int.MAX_VALUE, null)
        }
    }

    private fun <T> future(fallback: () -> T, block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        scope.launch {
            try { f.set(block()) } catch (e: CancellationException) { f.cancel(false); throw e } catch (e: Throwable) { f.set(fallback()) }
        }
        return f
    }

    private val callback = object : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(eqCommand).add(vizCommand).build())
                .build()

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_EQ -> setPreset((Prefs.ytEqPreset + 1) % YtEq.PRESETS.size)
                CMD_VIZ -> setViz(!Prefs.autoEqViz)
                else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(root, params))

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when {
                mediaId == ROOT_ID -> root
                mediaId.startsWith(P_VIDEO) -> known[mediaId.removePrefix(P_VIDEO)]?.let { videoItem(it) }
                mediaId.startsWith(P_EQ) || mediaId == EQ_VIZ || mediaId == EQ_LYRICS -> eqItems().firstOrNull { it.mediaId == mediaId }
                else -> tabItem(mediaId)
            }
            return Futures.immediateFuture(if (item != null) LibraryResult.ofItem(item, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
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
            return Futures.immediateFuture(LibraryResult.ofVoid())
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

    // ---------------- tekst piosenki ----------------

    private var cues: List<StubeSaver.Cue> = emptyList()
    private var lyricLen = 0.0
    private var lyricJob: Job? = null
    private var lyricFor: String? = null
    /** Liczba przeliczeń wersu (testy). */
    var lyricTicks = 0; private set

    private val engineListener = object : YtEngine.Listener {
        override fun onLoading(v: YtVideo) { cues = emptyList(); lyricFor = null; cover = null; coverFor = null; autoPlayer?.setLyric(null); refreshQueue() }
        override fun onLoaded(p: YtPlayable) { loadLyrics(); refreshQueue(); renderViz(force = true) }
        override fun onStopped() { cues = emptyList(); lyricFor = null; autoPlayer?.setLyric(null); main.removeCallbacks(lyricTick); refreshQueue() }
    }

    /**
     * Zsynchronizowany tekst bieżącego utworu: najpierw ten, który pokazuje telefon ([YtLyrics.shownFor] – także wersja wybrana
     * ręcznie), inaczej [YtLyrics.find] (ten sam klucz filmu co na telefonie). [force] – ponownie (zmiana na telefonie).
     */
    fun loadLyrics(force: Boolean = false) {
        val v = YtEngine.video ?: return
        if (!Prefs.autoLyrics) return
        if (!force && lyricFor == v.id) return
        val phone = YtLyrics.shownFor(v.id)
        if (phone == null && !YtEngine.isSong(v, YtEngine.playable)) { main.post(lyricTick); return }
        lyricFor = v.id
        val title = YtEngine.playable?.title?.ifBlank { null } ?: v.title
        val artist = (YtEngine.playable?.channel?.ifBlank { null } ?: v.channel).removeSuffix("- Topic").trim()
        val sec = YtEngine.playable?.durationS ?: 0L
        lyricJob?.cancel()
        lyricJob = scope.launch {
            val subs = YtEngine.playable?.takeIf { YtEngine.video?.id == v.id }?.subtitles.orEmpty()
            val r = (phone ?: runCatching { YtLyrics.enhance(v.id, YtLyrics.find(title, artist, sec, v.id), subs, sec) }.getOrNull())?.takeIf { it.isSynced }
            if (YtEngine.video?.id != v.id) return@launch
            cues = r?.let { StubeSaver.fromLyrics(it.synced) } ?: emptyList(); lyricLen = r?.duration ?: 0.0
            main.removeCallbacks(lyricTick); main.post(lyricTick)
        }
    }

    /** Czas piosenki (oś tekstu) dla bieżącej pozycji – ta sama reguła co okno „Tekst” na telefonie. */
    private fun songPosition(): Long? {
        val p = YtEngine.player ?: return null
        val id = YtEngine.video?.id ?: return null
        val pos = p.currentPosition
        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        return StubeSaver.songPos(pos, YtLyrics.delayFor(id), YtEngine.skippedBefore(pos), YtEngine.skippedBefore(Long.MAX_VALUE), dur, lyricLen)
    }

    /** Wers na granicy wiersza: następne sprawdzenie dokładnie przy kolejnej zmianie tekstu (najwyżej co [LYRIC_TICK_MS]). */
    private val lyricTick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val p = YtEngine.player
            val song = songPosition()
            if (cues.isEmpty() || p == null || song == null || !Prefs.autoLyrics) { autoPlayer?.setLyric(null); return }
            lyricTicks++
            if (autoPlayer?.setLyric(StubeSaver.cueAt(cues, song)?.replace('\n', ' ')) == true) renderViz(force = true)
            val speed = p.playbackParameters.speed.takeIf { it > 0f } ?: 1f
            val wait = if (!p.isPlaying) LYRIC_TICK_MS
            else nextBoundary(cues, song)?.let { ((it - song) / speed).toLong() + 15 }?.coerceIn(LYRIC_MIN_TICK_MS, LYRIC_TICK_MS) ?: LYRIC_TICK_MS
            main.postDelayed(this, wait)
        }
    }

    // ---------------- wizualizacja korektora ----------------

    private var cover: Bitmap? = null
    private var coverFor: String? = null
    private var coverJob: Job? = null
    private var lastViz = 0L

    /** Okładka utworu (raz na utwór, w tle, mały rozmiar – bez sprzętowej bitmapy, bo jest rysowana na płótnie). */
    private fun loadCover() {
        val v = YtEngine.video ?: return
        if (coverFor == v.id) return
        coverFor = v.id
        val url = v.thumb.ifBlank { "https://i.ytimg.com/vi/${v.id}/hqdefault.jpg" }
        coverJob?.cancel()
        coverJob = scope.launch {
            val b = runCatching {
                val r = coil.Coil.imageLoader(this@DiPtvAutoMediaService).execute(coil.request.ImageRequest.Builder(this@DiPtvAutoMediaService)
                    .data(url).size(AutoEqViz.PX).allowHardware(false).build())
                (r as? coil.request.SuccessResult)?.drawable?.toBitmap()
            }.getOrNull()
            if (YtEngine.video?.id == v.id) { cover = b; renderViz(force = true) }
        }
    }

    /** Klatka wizualizacji (gdy włączona i coś gra): widmo, krzywa presetu i wers na okładce. */
    fun renderViz(force: Boolean = false) {
        val ap = autoPlayer ?: return
        val p = YtEngine.player
        if (!Prefs.autoEqViz || YtEngine.video == null || p == null) { StubeAudioSpectrumAnalyzer.autoActive = false; ap.setArtwork(null); return }
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && now - lastViz < AutoEqViz.TICK_MS - 50) return
        lastViz = now
        StubeAudioSpectrumAnalyzer.autoActive = p.isPlaying
        loadCover()
        val a = StubeAudioSpectrumAnalyzer
        val spec = if (a.active) a.spectrum.value else a.frame(System.nanoTime(), p.isPlaying)
        val eq = YtEngine.eq?.takeIf { it.available }
        val curve = if (eq != null && eq.centersHz.isNotEmpty()) YtEq.levels(Prefs.ytEqPreset, eq.centersHz, eq.min, eq.max).map { it / 100f }
            else AutoEqViz.curveDb(Prefs.ytEqPreset, AutoEqViz.DEFAULT_BANDS)
        val bytes = runCatching { viz.render(cover, spec, curve, presetName(), if (Prefs.autoLyrics) ap.lyricNow else null) }.getOrNull() ?: return
        ap.setArtwork(bytes)
    }

    /** Co sekundę: wizualizacja i zmiany kolejki z telefonu. */
    private val housekeep = object : Runnable {
        override fun run() {
            if (StubeQueue.version != queueVersion) refreshQueue()
            if (YtEngine.player?.isPlaying == true) renderViz() else StubeAudioSpectrumAnalyzer.autoActive = false
            main.postDelayed(this, HOUSEKEEP_MS)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /** Powiadomienie odtwarzania i pierwszy plan prowadzi [YtPlaybackService] – bez drugiego powiadomienia dla tej samej muzyki. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {}

    override fun onDestroy() {
        YtEngine.listeners -= engineListener
        main.removeCallbacks(lyricTick); main.removeCallbacks(housekeep); lyricJob?.cancel(); coverJob?.cancel(); scope.cancel()
        StubeAudioSpectrumAnalyzer.autoActive = false
        session?.release(); session = null; autoPlayer = null
        keepAlive?.let { MediaController.releaseFuture(it) }; keepAlive = null
        viz.release()
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Oś czasu sesji auta: okno 0 – bieżący utwór (długość / przewijanie z odtwarzacza), dalej kolejka. Okresy = okna (po jednym).
     */
    class QueueTimeline(private val items: List<MediaItem>, private val durationUs: Long, private val seekable: Boolean,
                        private val live: Boolean, private val liveConfig: MediaItem.LiveConfiguration?) : Timeline() {
        override fun getWindowCount() = items.size
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            val cur = windowIndex == 0
            return window.set(windowIndex, items[windowIndex], null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, cur && seekable, cur && live,
                if (cur && live) (liveConfig ?: MediaItem.LiveConfiguration.UNSET) else null, 0, if (cur) durationUs else C.TIME_UNSET, windowIndex, windowIndex, 0)
        }
        override fun getPeriodCount() = items.size
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(if (setIds) periodIndex else null, if (setIds) periodIndex else null, periodIndex, if (periodIndex == 0) durationUs else C.TIME_UNSET, 0)
        override fun getIndexOfPeriod(uid: Any): Int = (uid as? Int)?.takeIf { it in items.indices } ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
    }

    /**
     * Odtwarzacz sesji auta na silniku STube: metadane z [YtEngine.metadata] (+ bieżący wers tekstu w wierszu wykonawcy, okładka
     * z wizualizacją), oś czasu [QueueTimeline] (bieżący + kolejka – ekran kolejki auta), ⏭ – następny z kolejki / propozycji,
     * ⏮ – poprzedni utwór (po pierwszych sekundach: od początku), stop – koniec odtwarzania. Słuchacze sesji dostają zdarzenia
     * odtwarzacza z tą osią czasu ([Relay]). Listą utworów zarządza [YtEngine] – polecenia zmieniające listę są tu puste.
     */
    class AutoPlayer(private val exo: ExoPlayer, private val ctx: Context, private val select: (Int) -> Unit) : ForwardingPlayer(exo) {
        private val raw = CopyOnWriteArraySet<Player.Listener>()
        private val relays = HashMap<Player.Listener, Relay>()
        private var lyric: String? = null
        private var artwork: ByteArray? = null
        private var upcoming: List<YtVideo> = emptyList()
        private var cachedKey: Any? = null
        private var cachedTimeline: Timeline = Timeline.EMPTY
        private val nav = setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE)
        /** Bieżący wers (null – brak). */
        val lyricNow: String? get() = lyric

        /** Nowy wers (null – brak): ekran auta dostaje zmienione metadane tylko przy innej treści. True – wers się zmienił. */
        fun setLyric(line: String?): Boolean {
            val l = line?.takeIf { it.isNotBlank() }
            if (l == lyric) return false
            lyric = l; metadataChanged(); return true
        }

        /** Okładka z wizualizacją (JPEG; null – zwykła okładka utworu). */
        fun setArtwork(bytes: ByteArray?) {
            if (bytes == null && artwork == null) return
            artwork = bytes; metadataChanged()
        }

        /** Następne utwory (kolejka / propozycje) – nowa oś czasu dla ekranu kolejki. */
        fun setUpcoming(list: List<YtVideo>) {
            if (list.map { it.id } == upcoming.map { it.id }) return
            upcoming = list; timelineChanged()
        }

        /** Utwór pozycji [index] osi czasu (0 – bieżący). */
        fun videoAt(index: Int): YtVideo? = if (index == 0) YtEngine.video else upcoming.getOrNull(index - 1)

        private fun metadataChanged() {
            val m = getMediaMetadata()
            raw.forEach { runCatching { it.onMediaMetadataChanged(m) } }
        }

        private fun timelineChanged() {
            val t = getCurrentTimeline()
            raw.forEach { runCatching { it.onTimelineChanged(t, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) } }
        }

        /** Bieżący utwór jako pozycja osi czasu (metadane sesji, identyfikator utworu). */
        private fun currentItem(): MediaItem? {
            val v = YtEngine.video ?: return null
            return MediaItem.Builder().setMediaId(P_VIDEO + v.id).setMediaMetadata(YtEngine.metadata()).build()
        }

        override fun getCurrentTimeline(): Timeline {
            val v = YtEngine.video ?: return Timeline.EMPTY
            val dur = exo.duration
            val live = exo.isCurrentMediaItemLive
            val key = listOf(v.id, upcoming.map { it.id }, dur, live, exo.isCurrentMediaItemSeekable)
            if (key == cachedKey) return cachedTimeline
            val items = listOfNotNull(currentItem()) + upcoming.map { videoItem(it) }
            cachedTimeline = QueueTimeline(items, if (dur == C.TIME_UNSET) C.TIME_UNSET else dur * 1000, exo.isCurrentMediaItemSeekable, live,
                exo.currentMediaItem?.liveConfiguration)
            cachedKey = key
            return cachedTimeline
        }
        override fun getCurrentMediaItemIndex() = 0
        override fun getCurrentPeriodIndex() = 0
        override fun getMediaItemCount() = getCurrentTimeline().windowCount
        override fun getMediaItemAt(index: Int): MediaItem = getCurrentTimeline().getWindow(index, Timeline.Window()).mediaItem
        override fun getCurrentMediaItem(): MediaItem? = currentItem()
        override fun getNextMediaItemIndex() = if (getMediaItemCount() > 1) 1 else C.INDEX_UNSET
        override fun getPreviousMediaItemIndex() = C.INDEX_UNSET
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true

        override fun addListener(listener: Player.Listener) {
            raw += listener
            val r = Relay(listener); synchronized(relays) { relays[listener] = r }
            exo.addListener(r)
        }
        override fun removeListener(listener: Player.Listener) {
            raw -= listener
            synchronized(relays) { relays.remove(listener) }?.let { exo.removeListener(it) }
        }

        /** Zdarzenia odtwarzacza dla słuchaczy sesji – z tym odtwarzaczem, jego osią czasu i metadanymi (nie z ExoPlayera). */
        inner class Relay(private val l: Player.Listener) : Player.Listener {
            // Kotlin nie deleguje domyślnych metod interfejsu Javy (`by l` nic by nie przekazał) – każde zdarzenie jawnie
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = l.onTracksChanged(tracks)
            override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = l.onPlaylistMetadataChanged(mediaMetadata)
            override fun onIsLoadingChanged(isLoading: Boolean) = l.onIsLoadingChanged(isLoading)
            @Deprecated("Media3") override fun onLoadingChanged(isLoading: Boolean) = @Suppress("DEPRECATION") l.onLoadingChanged(isLoading)
            override fun onTrackSelectionParametersChanged(parameters: androidx.media3.common.TrackSelectionParameters) = l.onTrackSelectionParametersChanged(parameters)
            @Deprecated("Media3") override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) = @Suppress("DEPRECATION") l.onPlayerStateChanged(playWhenReady, playbackState)
            override fun onPlaybackStateChanged(playbackState: Int) = l.onPlaybackStateChanged(playbackState)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = l.onPlayWhenReadyChanged(playWhenReady, reason)
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) = l.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
            override fun onIsPlayingChanged(isPlaying: Boolean) = l.onIsPlayingChanged(isPlaying)
            override fun onRepeatModeChanged(repeatMode: Int) = l.onRepeatModeChanged(repeatMode)
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = l.onShuffleModeEnabledChanged(shuffleModeEnabled)
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) = l.onPlayerError(error)
            override fun onPlayerErrorChanged(error: androidx.media3.common.PlaybackException?) = l.onPlayerErrorChanged(error)
            @Deprecated("Media3") override fun onPositionDiscontinuity(reason: Int) = @Suppress("DEPRECATION") l.onPositionDiscontinuity(reason)
            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) = l.onPlaybackParametersChanged(playbackParameters)
            override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) = l.onSeekBackIncrementChanged(seekBackIncrementMs)
            override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) = l.onSeekForwardIncrementChanged(seekForwardIncrementMs)
            override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) = l.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
            override fun onAudioSessionIdChanged(audioSessionId: Int) = l.onAudioSessionIdChanged(audioSessionId)
            override fun onAudioAttributesChanged(audioAttributes: androidx.media3.common.AudioAttributes) = l.onAudioAttributesChanged(audioAttributes)
            override fun onVolumeChanged(volume: Float) = l.onVolumeChanged(volume)
            override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = l.onSkipSilenceEnabledChanged(skipSilenceEnabled)
            override fun onDeviceInfoChanged(deviceInfo: androidx.media3.common.DeviceInfo) = l.onDeviceInfoChanged(deviceInfo)
            override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = l.onDeviceVolumeChanged(volume, muted)
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) = l.onVideoSizeChanged(videoSize)
            override fun onSurfaceSizeChanged(width: Int, height: Int) = l.onSurfaceSizeChanged(width, height)
            override fun onRenderedFirstFrame() = l.onRenderedFirstFrame()
            @Deprecated("Media3") override fun onCues(cues: MutableList<androidx.media3.common.text.Cue>) = @Suppress("DEPRECATION") l.onCues(cues)
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) = l.onCues(cueGroup)
            override fun onMetadata(metadata: androidx.media3.common.Metadata) = l.onMetadata(metadata)
            override fun onEvents(player: Player, events: Player.Events) = l.onEvents(this@AutoPlayer, events)
            override fun onTimelineChanged(timeline: Timeline, reason: Int) = l.onTimelineChanged(getCurrentTimeline(), reason)
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = l.onMediaItemTransition(getCurrentMediaItem(), reason)
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = l.onMediaMetadataChanged(getMediaMetadata())
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) = l.onAvailableCommandsChanged(getAvailableCommands())
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) =
                l.onPositionDiscontinuity(fix(oldPosition), fix(newPosition), reason)
            private fun fix(p: Player.PositionInfo) = Player.PositionInfo(0, 0, getCurrentMediaItem(), 0, 0, p.positionMs, p.contentPositionMs, p.adGroupIndex, p.adIndexInAdGroup)
            override fun equals(other: Any?) = other is Relay && other.l == l
            override fun hashCode() = l.hashCode()
        }

        override fun getMediaMetadata(): MediaMetadata {
            val base = YtEngine.metadata()
            val l = lyric; val art = artwork
            if (l == null && art == null) return base
            return base.buildUpon().apply {
                if (l != null) setArtist("♪ $l").setAlbumTitle(base.artist)
                if (art != null) setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }.build()
        }

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().addAll(*nav.toIntArray()).build()
        override fun isCommandAvailable(command: Int) = command in nav || super.isCommandAvailable(command)
        override fun seekToNext() = YtEngine.next()
        override fun seekToNextMediaItem() = YtEngine.next()
        override fun seekToPrevious() { if (exo.currentPosition > 5_000 || !YtEngine.canGoBack) exo.seekTo(0) else YtEngine.previous(ctx) }
        override fun seekToPreviousMediaItem() = seekToPrevious()
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (mediaItemIndex == 0) exo.seekTo(if (positionMs == C.TIME_UNSET) 0 else positionMs) else select(mediaItemIndex)
        }
        override fun seekToDefaultPosition(mediaItemIndex: Int) { if (mediaItemIndex == 0) exo.seekTo(0) else select(mediaItemIndex) }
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
