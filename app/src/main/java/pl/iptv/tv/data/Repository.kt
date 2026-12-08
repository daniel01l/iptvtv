package pl.iptv.tv.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object Repository {
    const val DEFAULT_UA = "IptvTv/1.0 (Android TV) ExoPlayer"
    private lateinit var app: Context

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true)
            .build()
    }

    /** Lista z pliku, bez edycji. */
    @Volatile private var raw: List<Channel> = emptyList()
    /** Wszystkie kanały po edycji (także ukryte) – dla edytora. */
    @Volatile var allChannels: List<Channel> = emptyList(); private set
    /** Kanały widoczne. */
    @Volatile var channels: List<Channel> = emptyList(); private set
    @Volatile var epg: EpgData = EpgData.EMPTY; private set
    /**
     * (po 7.45) Sygnał „program TV się zmienił” – nowe dane (z pamięci / sieci), ponowne przypisanie do kanałów albo zmiana
     * zegara urządzenia ([touchEpg]). Ekrany pokazujące bieżącą audycję odświeżają się po nim (dawniej EPG wczytane po
     * narysowaniu ekranu zostawało niewidoczne – „Brak informacji o programie” do następnego wejścia).
     */
    val epgVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun touchEpg() { epgVersion.value = epgVersion.value + 1 }
    /** Okno czasu (od, do) wczytanych danych EPG; null – nic nie wczytano. */
    @Volatile var epgWindow: Pair<Long, Long>? = null; private set
    /** Czy okno wczytanych danych obejmuje [now] z zapasem doby (zegar ustawiony po rozruchu, aplikacja działająca dniami). */
    fun epgWindowOk(now: Long = System.currentTimeMillis(), w: Pair<Long, Long>? = epgWindow): Boolean =
        w == null || (now - 86_400_000L >= w.first && now + 86_400_000L <= w.second)
    /** Czy dane obejmują bieżącą chwilę: próbka widocznych kanałów z programem – ile ma trwającą audycję. */
    fun epgCoversNow(now: Long = System.currentTimeMillis()): Boolean {
        var data = 0; var cur = 0
        for (ch in channels) {
            if (programmes(ch).isEmpty()) continue
            data++; if (current(ch, now) != null) cur++
            if (data >= pl.iptv.tv.ui.EpgAuto.COVER_SAMPLE) break
        }
        return pl.iptv.tv.ui.EpgAuto.covers(data, cur)
    }
    private val epgCacheLock = kotlinx.coroutines.sync.Mutex()
    private var byKey: Map<String, Channel> = emptyMap()
    private var edits = EditStore()

    const val ALL = "Wszystkie"
    const val FAV = "★ Ulubione"
    const val RECENT = "🕘 Ostatnio oglądane"
    const val SEARCH = "🔍 Wyniki wyszukiwania"

    fun init(ctx: Context) {
        app = ctx.applicationContext; Prefs.init(app)
        edits = runCatching { EditStore.fromJson(editsFile.readText()) }.getOrDefault(EditStore())
        Reminders.init(File(app.filesDir, "reminders.json"))
        Recordings.init(File(app.filesDir, "recordings.json"))
        Playlists.migrate()
        runCatching { pl.iptv.tv.ottbridge.core.OttRuntime.init(app) }   // (ottbridge) kontekst dla magazynu sesji OTT
    }

    private fun suffix(id: String = Prefs.activePlaylist) = if (id == Playlists.MAIN) "" else "_$id"
    private val playlistCache get() = File(app.filesDir, "playlist${suffix()}.m3u")
    /** (7.28) Bufor strumieniowego wczytywania list M3U (pobieranie i odczyt wierszy). */
    private const val STREAM_BUF = 64 * 1024
    private val epgCache get() = File(app.filesDir, "epg${suffix()}.xml.dat")
    private val epgBin get() = File(app.filesDir, "epg${suffix()}.bin")
    private val editsFile get() = File(app.filesDir, "edits.json")

    val userAgent get() = Prefs.userAgent.ifBlank { DEFAULT_UA }

    fun byKey(key: String): Channel? = byKey[key]

    /** Prawdziwe grupy (z uwzględnieniem edycji), tylko widoczne kanały. */
    val realGroups: List<String> get() = channels.map { it.group }.distinct()

    /** Grupy do wyświetlenia na liście, z grupami specjalnymi zależnie od ustawień. */
    fun groups(): List<String> = allGroups().filter { it !in Prefs.groupHidden }.ifEmpty { listOf(ALL) }

    /** Wszystkie kategorie (także ukryte) w kolejności ustawionej przez użytkownika. */
    fun allGroups(): List<String> {
        val base = buildList {
            if (Prefs.showFavGroup && favorites().isNotEmpty()) add(FAV)
            if (Prefs.showRecentGroup && recent().isNotEmpty()) add(RECENT)
            add(ALL)
            addAll(realGroups)
        }
        val order = Prefs.groupOrder
        return (order.filter { it in base } + base.filter { it !in order })
    }

    fun moveGroup(g: String, delta: Int) {
        val l = allGroups().toMutableList(); val i = l.indexOf(g); val j = (i + delta).coerceIn(0, l.size - 1)
        if (i < 0 || i == j) return
        l.add(j, l.removeAt(i)); Prefs.groupOrder = l
    }

    fun toggleGroupVisible(g: String) {
        Prefs.groupHidden = if (g in Prefs.groupHidden) Prefs.groupHidden - g else Prefs.groupHidden + g
    }

    fun resetGroupLayout() { Prefs.groupOrder = emptyList(); Prefs.groupHidden = emptyList() }

    fun channelsFor(group: String): List<Channel> = when (group) {
        ALL -> channels
        FAV -> favorites()
        RECENT -> recent()
        else -> channels.filter { it.group == group }
    }

    fun search(q: String): List<Channel> {
        val t = q.trim()
        if (t.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        return channels.filter {
            it.name.contains(t, true) || it.number.toString() == t ||
                (current(it, now)?.title?.contains(t, true) == true)
        }
    }

    // ---------------- Ulubione / ostatnie ----------------

    fun isFav(ch: Channel) = ch.key in Prefs.favorites
    fun toggleFav(ch: Channel): Boolean {
        val l = Prefs.favorites.toMutableList()
        val added = if (l.remove(ch.key)) false else { l.add(ch.key); true }
        Prefs.favorites = l
        return added
    }
    fun favorites(): List<Channel> = Prefs.favorites.mapNotNull { k -> byKey[k]?.takeIf { !it.hidden } }

    fun addRecent(ch: Channel) {
        val l = Prefs.recent.toMutableList()
        l.remove(ch.key); l.add(0, ch.key)
        Prefs.recent = l.take(50)
    }
    fun recent(limit: Int = Prefs.recentLimit): List<Channel> =
        Prefs.recent.mapNotNull { k -> byKey[k]?.takeIf { !it.hidden } }.take(limit)
    fun clearRecent() { Prefs.recent = emptyList() }

    // ---------------- Edycja listy ----------------

    fun override(key: String): ChannelOverride = edits.items[key]?.copy() ?: ChannelOverride()

    fun edit(key: String, block: (ChannelOverride) -> Unit) {
        val o = edits.items.getOrPut(key) { ChannelOverride() }
        block(o)
        val ch = allChannels.firstOrNull { it.key == key }
        if (ch != null) {
            if (o.name == ch.origName) o.name = null
            if (o.group == ch.origGroup) o.group = null
        }
        if (o.isEmpty()) edits.items.remove(key)
        commitEdits()
    }

    /** Przenosi kanał [key] na pozycję kanału [targetKey] (w pełnej kolejności). */
    fun moveChannel(key: String, targetKey: String) {
        val newOrder = ChannelEdits.move(allChannels.map { it.key }, key, targetKey)
        edits.order.clear(); edits.order.addAll(newOrder)
        commitEdits()
    }

    fun renameGroup(old: String, new: String) {
        allChannels.filter { it.group == old }.forEach { c ->
            edits.items.getOrPut(c.key) { ChannelOverride() }.group = new.takeIf { it != c.origGroup }
        }
        edits.items.entries.removeAll { it.value.isEmpty() }
        commitEdits()
    }

    fun setGroupHidden(group: String, hidden: Boolean) {
        allChannels.filter { it.group == group }.forEach { c ->
            edits.items.getOrPut(c.key) { ChannelOverride() }.hidden = hidden
        }
        edits.items.entries.removeAll { it.value.isEmpty() }
        commitEdits()
    }

    fun resetChannel(key: String) { edits.items.remove(key); commitEdits() }

    fun resetAllEdits() { edits = EditStore(); commitEdits() }

    /**
     * (ottbridge) Edycje kanałów listy wygenerowanej z platformy OTT – klucze z przedrostkiem [prefix] (`iptv-ott://operator/`).
     * Wycofane kanały (spoza [keys]) znikają z kolejności i edycji; nowe trafiają w zapisaną kolejność użytkownika tuż za
     * poprzednikiem z [keys] (kolejność Teleman.pl), a gdy go brak – przed następnikiem. [restoreOrder] – kanały tej listy
     * wypadają z zapisanej kolejności (wraca kolejność pliku); nazwy, ukrycia i kategorie zostają. Wywoływać na głównym wątku.
     */
    fun mergeExternalEdits(prefix: String, keys: List<String>, restoreOrder: Boolean = false) {
        if (prefix.isEmpty()) return
        val keep = keys.toHashSet()
        var changed = edits.items.keys.removeAll { it.startsWith(prefix) && it !in keep }
        val before = edits.order.size
        edits.order.removeAll { it.startsWith(prefix) && (restoreOrder || it !in keep) }
        if (edits.order.size != before) changed = true
        if (!restoreOrder && edits.order.any { it.startsWith(prefix) }) {
            val merged = ChannelEdits.insertMissing(edits.order, keys)
            if (merged.size != edits.order.size) { edits.order.clear(); edits.order.addAll(merged); changed = true }
        }
        if (changed) commitEdits()
    }

    /** (ottbridge) Usuwa kopię listy [id] w pamięci aplikacji – następne przełączenie na nią czyta źródło od nowa. */
    fun dropPlaylistCache(id: String) { runCatching { File(app.filesDir, "playlist${suffix(id)}.m3u").delete() } }

    /** (ottbridge) Plik kopii listy [id] (testy). */
    fun playlistCacheFile(id: String): File = File(app.filesDir, "playlist${suffix(id)}.m3u")

    /** Pusta lista kanałów w pamięci (np. po usunięciu wszystkich list). */
    fun clearPlaylist() { raw = emptyList(); epg = EpgData.EMPTY; rebuild() }

    /** Po przywróceniu kopii zapasowej: edycje, aktywna lista i EPG wczytane od nowa (bez restartu aplikacji). */
    suspend fun reloadAfterRestore(): Int {
        edits = runCatching { EditStore.fromJson(editsFile.readText()) }.getOrDefault(EditStore())
        raw = emptyList(); epg = EpgData.EMPTY; rebuild()
        Playlists.active()?.let { Playlists.applyToPrefs(it) }
        val src = Prefs.playlistSource
        if (!loadPlaylistFromCache() && src.isNotBlank()) loadPlaylist(src)
        if (!loadEpgFromCache() && Prefs.effectiveEpgUrl.isNotBlank()) runCatching { loadEpg() }
        return allChannels.size
    }

    /**
     * (7.17) Sesja edycji (Edytor listy): zmiany nazw, ukrycia, grup i kolejności trafiają od razu do pamięci (lista działa
     * na bieżąco), a do pliku – jednym zbiorczym zapisem w tle ([flushEdits]) przy zatwierdzeniu lub wyjściu z edytora.
     * Poza sesją każda zmiana zapisuje się jak dotąd od razu.
     */
    @Volatile var editSession = false
    /** Zmiany od ostatniego zapisu pliku (sesja edycji). */
    @Volatile var editsDirty = false; private set
    /** Liczba zapisów pliku edycji (diagnostyka i testy). */
    @Volatile var editWrites = 0; private set
    private val editWriteLock = Any()

    private fun commitEdits() {
        if (editSession) editsDirty = true else writeEdits(edits.toJson())
        rebuild()
    }

    /** Zapis pliku edycji: plik tymczasowy + zamiana (przerwany zapis nie psuje poprzedniej wersji). */
    private fun writeEdits(json: String) = synchronized(editWriteLock) {
        runCatching {
            val tmp = File(editsFile.path + ".tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(editsFile)) { editsFile.writeText(json); tmp.delete() }
            editWrites++
        }
    }

    /**
     * Zbiorczy zapis buforowanych zmian (koniec sesji edycji): stan zrzucony na wątku wywołującym, zapis na [Dispatchers.IO].
     * Nic nie zmieniono – bez zapisu.
     */
    suspend fun flushEdits() {
        if (!editsDirty) return
        val json = edits.toJson(); editsDirty = false
        withContext(Dispatchers.IO) { writeEdits(json) }
    }

    /** Wersja bez korutyn (zamknięcie ekranu): zapis w tle na wątku roboczym. */
    fun flushEditsAsync() {
        if (!editsDirty) return
        val json = edits.toJson(); editsDirty = false
        Thread({ writeEdits(json) }, "EditsFlush").start()
    }

    /** Przełącza aktywną listę: wczytuje jej kopię (lub pobiera) i EPG. */
    suspend fun switchPlaylist(id: String, progress: ((String) -> Unit)? = null,
                               choose: (suspend (live: Int, vod: Int) -> PlaylistScope?)? = null, epgInBackground: Boolean = false): Int {
        val p = Playlists.all().firstOrNull { it.id == id } ?: throw IOException("Brak listy")
        Playlists.captureActive()
        Prefs.activePlaylist = id
        val keepEpg = Prefs.effectiveEpgUrl
        Playlists.applyToPrefs(p); Prefs.playlistEpgUrl = ""
        // lista bez własnego EPG zachowuje dotychczasowy adres (nie trzeba go wpisywać ponownie)
        if (Prefs.epgUrl.isBlank() && keepEpg.isNotBlank()) { Prefs.epgUrl = keepEpg; Playlists.update(p.copy(epg = keepEpg)) }
        // (7.39) poza głównym wątkiem: przebudowa czeka na blokadę trwającej przebudowy poprzedniej (ogromnej) listy –
        // na głównym wątku zawieszało to aplikację przy zmianie aktywnej listy
        withContext(Dispatchers.Default) { raw = emptyList(); epg = EpgData.EMPTY; rebuild() }
        if (!loadPlaylistFromCache()) loadPlaylist(p.source, progress, choose)
        // (7.32) kreator: program TV pobiera się w tle – lista gotowa od razu, kolejne kroki nie czekają na EPG
        if (epgInBackground) { if (!loadEpgFromCache() && Prefs.effectiveEpgUrl.isNotBlank()) loadEpgInBackground(); return allChannels.size }
        if (!loadEpgFromCache() && Prefs.effectiveEpgUrl.isNotBlank()) {
            if (progress != null) withContext(Dispatchers.Main) { progress("Lista wczytana – pobieranie programu TV…") }
            runCatching { loadEpg() }
        }
        return allChannels.size
    }

    /** Usuwa pliki pamięci podręcznej listy. */
    fun deletePlaylistFiles(id: String) {
        File(app.filesDir, "playlist${suffix(id)}.m3u").delete(); File(app.filesDir, "epg${suffix(id)}.xml.dat").delete()
        File(app.filesDir, "epg${suffix(id)}.bin").delete()
        runCatching { PlaylistState.remove(id) }
    }

    /** Ponownie nakłada edycje i ustawienia catch-up (np. po zmianie w ustawieniach). */
    fun reapply() {
        // (7.32) ogromna lista: przebudowa (edycje, catch-up, podział Live TV / VOD, dopasowanie EPG) trwa sekundy – z głównego
        // wątku idzie w tło (dawniej zawieszała aplikację, np. przy wyborze typu catch-up); ekrany odświeża [version]
        if (raw.size >= ASYNC_REBUILD_MIN && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            epgScope.launch(Dispatchers.Default) { runCatching { rebuild() } }
        } else rebuild()
    }
    /** Przebudowa poza głównym wątkiem – wraca po zakończeniu (kreator: stan po zmianie catch-up). */
    suspend fun reapplyAsync() { withContext(Dispatchers.Default) { rebuild() } }
    /** Od tylu pozycji listy [reapply] z głównego wątku działa w tle. */
    const val ASYNC_REBUILD_MIN = 20_000
    private val rebuildLock = Any()

    private fun withCatchupDefault(c: Channel): Channel {
        val t = Prefs.catchupDefaultType
        if (t.isBlank() || (c.hasCatchup && !Prefs.catchupForce)) return c
        return c.copy(
            catchupType = t,
            catchupSource = if (Prefs.catchupForce || c.catchupSource.isBlank()) Prefs.catchupDefaultSource else c.catchupSource,
            catchupDays = Prefs.catchupDefaultDays,
        )
    }

    /** Zmienia się przy każdej przebudowie listy (ekrany odświeżają się tylko, gdy coś się zmieniło). */
    @Volatile var version = 0; private set

    /**
     * (v2) Pozycja VOD (film / odcinek serialu wg [M3uVod.classify]) – wynik zapamiętany po kluczu i adresie (kolejne przebudowy
     * listy, np. po edycji, nie liczą wzorców od nowa).
     */
    private val vodKind = HashMap<String, Boolean>()
    fun isVod(c: Channel): Boolean {
        val k = c.key + '\u0000' + c.url + '\u0000' + c.group + '\u0000' + c.tvgType
        if (vodKind.size > 60_000) vodKind.clear()
        return vodKind.getOrPut(k) { M3uVod.isStrongVod(c) && M3uVod.classify(c) != M3uVod.Kind.LIVE }
    }

    private fun rebuild(): Unit = synchronized(rebuildLock) {
        version++
        val all = ChannelEdits.apply(raw, edits).map(::withCatchupDefault)
        allChannels = all
        val visible = all.filter { !it.hidden && !Parental.hideFromLists(it) }
        byKey = all.associateBy { it.key }
        // (7.23) filmy i seriale z listy – katalog VOD budowany w tle (Dispatchers.Default), bez blokowania wątku UI
        VodLibrary.invalidate(version, visible)           // widoczne pozycje (bez ukrytych i zablokowanych kontrolą rodzicielską)
        // (v2) filmy i odcinki seriali z listy tylko w module VOD (Stremio) – lista Live TV, grupy, zapping i EPG bez nich
        // (`Prefs.vodSeparate`, domyślnie wł.; Edytor i allChannels – wszystkie pozycje, jak dotąd)
        channels = if (runCatching { Prefs.vodSeparate }.getOrDefault(false)) visible.filter { !isVod(it) } else visible
        mapEpg()
    }

    /** Po zmianie mapowania EPG: jeśli brakuje danych nowego kanału – ponowne parsowanie cache. */
    suspend fun refreshEpgMapping() {
        val missing = allChannels.any { c ->
            val o = c.epgOverride
            !o.isNullOrEmpty() && epg.programmes[o] == null && epg.idByLower[o.lowercase()] == null
        }
        if (missing) loadEpgFromCache(force = true) else mapEpg()
    }

    // ---------------- Playlista ----------------

    /** Wczytuje playlistę z dowolnego źródła i zapisuje kopię w cache. */
    /**
     * [progress] – stan na żywo (główny wątek, najwyżej co 300 ms); [choose] – pytanie o zakres, gdy źródło ma jednocześnie Live TV i
     * VOD (liczby pozycji; dla API Xtream – liczby kategorii): zwraca zakres albo null = anulowanie. Bez [choose] (odświeżanie w tle)
     * – zakres zapamiętany dla tego źródła ([PlaylistState]), inaczej wszystko.
     *
     * Adres Xtream `get.php` → szybkie API `player_api.php` ([Xtream]); przy każdym błędzie API – zwykły strumieniowy parser M3U tego
     * samego adresu (zapisane źródło zostaje bez zmian). Pozostałe źródła: treść → plik tymczasowy ([PlaylistSource.fetch] – GZIP, XSPF,
     * JSON, tekst) → parser wierszy. Pełna kopia zostaje w pamięci podręcznej, zakres jest filtrem parsera – „Dociągnij VOD”
     * ([loadVodPart]) dla zwykłych list nie pobiera niczego ponownie.
     */
    suspend fun loadPlaylist(source: String, progress: ((String) -> Unit)? = null,
                             choose: (suspend (live: Int, vod: Int) -> PlaylistScope?)? = null): Int = withContext(Dispatchers.IO) {
        playlistLock.withLock {
            val p = PlaylistProgress(progress)
            val src = source.trim()
            val real = withToken(src)
            val id = Prefs.activePlaylist
            val saved = PlaylistState.get(id)?.takeIf { it.source == src }
            // (7.33) kopia listy, dla której zaczęto wczytywanie – nie „bieżącej w chwili zakończenia” (odświeżanie starej listy
            // w tle, kończące się po przełączeniu, nadpisywało kanały, kopię i adres nowej listy)
            val cache = File(app.filesDir, "playlist${suffix(id)}.m3u")
            val tmp = File(cache.path + ".part")
            try {
                var api = false
                var scope = PlaylistScope.ALL
                var pl: Playlist? = null
                val creds = if (PlaylistSource.isRemote(real)) Xtream.detect(real) else null
                if (creds != null) {
                    try {
                        val info = Xtream.probe(creds, p)
                        scope = pickScope(info.hasLive && info.hasVod, info.live.size, info.vod.size + info.series.size, saved, choose)
                        scope = xtreamToFile(creds, info, tmp, scope, p)
                        pl = parseFile(tmp, PlaylistScope.ALL, p)
                        if (pl.channels.isEmpty()) throw IOException("API: pusta lista")
                        api = true
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: PlaylistCancelledException) { throw e }
                    catch (e: OutOfMemoryError) { throw e }
                    catch (_: Throwable) { pl = null; scope = PlaylistScope.ALL; p.now("Szybkie API niedostępne – pobieranie listy M3U…") }
                }
                if (pl == null) {
                    PlaylistSource.fetch(app, real, tmp, p)
                    scope = when {
                        choose != null -> {
                            p.now("Sprawdzanie zawartości listy…")
                            val st = M3uParser.Stats()
                            reader(tmp).use { M3uParser.parse(it, stats = st, collect = false) { l, v -> p.tick { "Sprawdzanie: $l kanałów TV, $v VOD…" } } }
                            if (st.live + st.vod == 0) throw PlaylistFormatException("Lista nie zawiera kanałów")
                            pickScope(st.live > 0 && st.vod > 0, st.live, st.vod, saved, choose)
                        }
                        else -> saved?.scope ?: PlaylistScope.ALL
                    }
                    pl = parseFile(tmp, scope, p)
                    // zapamiętany zakres nie pasuje już do listy (np. dostawca usunął kanały) – wszystko
                    if (pl.channels.isEmpty() && scope != PlaylistScope.ALL) { scope = PlaylistScope.ALL; pl = parseFile(tmp, scope, p) }
                }
                val list = pl ?: throw IOException("Lista nie zawiera kanałów")
                if (list.channels.isEmpty()) throw PlaylistFormatException("Lista nie zawiera kanałów")
                if (!tmp.renameTo(cache)) { cache.delete(); if (!tmp.renameTo(cache)) { tmp.copyTo(cache, true); tmp.delete() } }
                PlaylistState.put(id, PlaylistState.Entry(src, scope, api))
                // w trakcie wczytywania aktywna stała się inna lista: kopia tej zapisana, ale pamięć i ustawienia należą do nowej
                if (Prefs.activePlaylist != id) { staleLoads++; return@withLock list.channels.size }
                Prefs.playlistSource = source
                Playlists.syncActive(source)
                applyPlaylist(list)
                list.channels.size
            } finally { tmp.delete() }
        }
    }

    // ---------------- (7.33) VOD z innych list (osobna lista VOD, szukanie we wszystkich listach) ----------------

    private fun cacheOf(id: String) = File(app.filesDir, "playlist${suffix(id)}.m3u")
    /** Kopia listy [id] jest na urządzeniu (lista była już wczytana). */
    fun hasListCache(id: String): Boolean = ::app.isInitialized && cacheOf(id).exists()
    /** Znacznik kopii listy [id] (zmienia się po odświeżeniu) – klucz pamięci katalogów innych list. */
    fun listStamp(id: String): Long = if (::app.isInitialized) cacheOf(id).let { it.lastModified() xor it.length() } else 0L

    /** Filmy i seriale z kopii listy [id] (parser z zakresem VOD – bez kanałów Live TV); brak kopii – pusto. Wywoływać poza głównym wątkiem. */
    fun vodChannelsOf(id: String): List<Channel> {
        if (!hasListCache(id)) return emptyList()
        return runCatching { reader(cacheOf(id)).use { M3uParser.parse(it, PlaylistScope.VOD) }.channels }.getOrDefault(emptyList())
    }

    /**
     * Pobiera kopię listy [id], jeśli jej nie ma (lista dodana, ale nigdy nieaktywna) – bez zmiany aktywnej listy, kanałów w pamięci
     * i ustawień. Zwykłe pobranie strumieniowe ([PlaylistSource.fetch]: M3U / GZIP / XSPF / JSON).
     */
    suspend fun ensureListCache(id: String, progress: ((String) -> Unit)? = null): Boolean = withContext(Dispatchers.IO) {
        if (hasListCache(id)) return@withContext true
        val p = Playlists.all().firstOrNull { it.id == id } ?: return@withContext false
        if (p.source.isBlank()) return@withContext false
        playlistLock.withLock {
            val tmp = File(cacheOf(id).path + ".part")
            try {
                PlaylistSource.fetch(app, p.source.trim().replace("{token}", p.token), tmp, PlaylistProgress(progress))
                if (!tmp.renameTo(cacheOf(id))) { tmp.copyTo(cacheOf(id), true); tmp.delete() }
                true
            } finally { tmp.delete() }
        }
    }

    /** (7.33) Wczytania zakończone po zmianie aktywnej listy (wynik nie trafił do pamięci) – diagnostyka i testy. */
    @Volatile var staleLoads = 0; private set
    /** Jedno wczytywanie listy naraz (kreator, Ustawienia, odświeżanie w tle, dociąganie VOD) – wspólny plik tymczasowy. */
    private val playlistLock = kotlinx.coroutines.sync.Mutex()

    private fun reader(f: File) = f.inputStream().reader(Charsets.UTF_8).buffered(STREAM_BUF)

    private fun parseFile(f: File, scope: PlaylistScope, p: PlaylistProgress?): Playlist {
        p?.now("Przetwarzanie listy…")
        return reader(f).use { r -> M3uParser.parse(r, scope) { l, v -> p?.tick { "Przetwarzanie: $l kanałów TV, $v VOD…" } } }
    }

    /** Zakres: lista mieszana + pytanie → wybór użytkownika (null = anulowanie); mieszana bez pytania → zapamiętany; inaczej wszystko. */
    private suspend fun pickScope(mixed: Boolean, live: Int, vod: Int, saved: PlaylistState.Entry?,
                                  choose: (suspend (Int, Int) -> PlaylistScope?)?): PlaylistScope = when {
        !mixed -> PlaylistScope.ALL
        choose != null -> choose(live, vod) ?: throw PlaylistCancelledException()
        else -> saved?.scope ?: PlaylistScope.ALL
    }

    /** Sekcje API Xtream wg [scope] → plik M3U. Kanały pobrane, a VOD zawiodło – zostają kanały (VOD do dociągnięcia później). */
    private fun xtreamToFile(c: Xtream.Creds, info: Xtream.Info, f: File, scope: PlaylistScope, p: PlaylistProgress, append: File? = null): PlaylistScope {
        var result = scope
        f.outputStream().buffered(STREAM_BUF).use { out ->
            append?.inputStream()?.use { it.copyTo(out, STREAM_BUF) }
            val w = out.writer(Charsets.UTF_8)
            if (append == null) PlaylistSource.header(w) else w.write("\n")
            var live = 0
            if (scope != PlaylistScope.VOD && info.hasLive) live = Xtream.writeLive(c, info, w, p)
            if (scope != PlaylistScope.LIVE && info.hasVod) {
                try { Xtream.writeVod(c, info, w, p) }
                catch (t: Throwable) {
                    if (live == 0 || t is OutOfMemoryError || t is kotlinx.coroutines.CancellationException) throw t
                    result = PlaylistScope.LIVE
                }
            }
            w.flush()
        }
        return result
    }

    /** Aktywna lista ma niewczytaną część VOD (wybrano „Najpierw Live TV” / „Tylko Live TV”) – przycisk „Dociągnij VOD dla tej listy”. */
    fun vodPending(): Boolean = runCatching { PlaylistState.get()?.scope == PlaylistScope.LIVE }.getOrDefault(false)

    /**
     * Dociąga VOD aktywnej listy bez ruszania kanałów Live TV. Zwykła lista / plik – pełna kopia jest już w pamięci podręcznej
     * (ponowny odczyt z zakresem „wszystko”, bez sieci); API Xtream – `get_vod_streams` + `get_series` dopisane do kopii.
     * Zwraca liczbę dodanych pozycji.
     */
    suspend fun loadVodPart(progress: ((String) -> Unit)? = null): Int {
        val id = Prefs.activePlaylist
        val st = PlaylistState.get(id) ?: throw IOException("Lista nie ma części VOD do dociągnięcia")
        val before = allChannels.size
        var done = false
        if (st.api && playlistCache.exists()) done = withContext(Dispatchers.IO) { playlistLock.withLock {
            val p = PlaylistProgress(progress)
            val tmp = File(playlistCache.path + ".part")
            try {
                val creds = Xtream.detect(withToken(st.source)) ?: return@withLock false
                val info = Xtream.probe(creds, p)
                if (!info.hasVod) throw IOException("Ta lista nie zawiera VOD")
                xtreamToFile(creds, info, tmp, PlaylistScope.VOD, p, append = playlistCache)
                val pl = parseFile(tmp, PlaylistScope.ALL, p)
                if (pl.channels.size <= before) return@withLock false
                if (!tmp.renameTo(playlistCache)) { tmp.copyTo(playlistCache, true); tmp.delete() }
                PlaylistState.put(id, st.copy(scope = PlaylistScope.ALL))
                applyPlaylist(pl)
                true
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: OutOfMemoryError) { throw e }
            catch (_: Throwable) { false }                              // API zawiodło – niżej pełne pobranie M3U
            finally { tmp.delete() }
        } }
        if (!done) {
            PlaylistState.put(id, st.copy(scope = PlaylistScope.ALL, api = false))
            try {
                if (st.api || !playlistCache.exists() || !loadPlaylistFromCache(progress)) loadPlaylist(st.source, progress)
            } catch (t: Throwable) { PlaylistState.put(id, st); throw t }
        }
        return (allChannels.size - before).coerceAtLeast(0)
    }

    suspend fun loadPlaylistFromCache(progress: ((String) -> Unit)? = null): Boolean = withContext(Dispatchers.IO) {
        val id = Prefs.activePlaylist
        val cache = playlistCache
        if (!cache.exists()) return@withContext false
        // kopia zwykłej listy jest pełna – zakres nakłada parser; kopia z API Xtream zawiera tylko pobrane sekcje
        val scope = PlaylistState.get()?.takeIf { !it.api }?.scope ?: PlaylistScope.ALL
        val pl: Playlist = try { parseFile(cache, scope, progress?.let { PlaylistProgress(it) }) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Throwable) { return@withContext false }
        if (Prefs.activePlaylist != id) { staleLoads++; return@withContext true }      // (7.33) w międzyczasie aktywna inna lista
        applyPlaylist(pl)
        true
    }

    private fun applyPlaylist(pl: Playlist) {
        Prefs.playlistEpgUrl = pl.epgUrls.firstOrNull() ?: ""
        raw = pl.channels
        rebuild()
    }

    /** Adres z podstawionym tokenem aktywnej listy ({token}). */
    fun withToken(s: String) = s.replace("{token}", Playlists.active()?.token.orEmpty())

    private fun openSource(source: String): InputStream {
        val s = withToken(source.trim())
        return when {
            s.startsWith("http://", true) || s.startsWith("https://", true) -> download(s)
            s.startsWith("content://") -> app.contentResolver.openInputStream(Uri.parse(s))
                ?: throw IOException("Nie można otworzyć pliku")
            s.startsWith("file://") -> File(Uri.parse(s).path!!).inputStream()
            else -> File(s).inputStream()
        }
    }

    private fun download(url: String): InputStream {
        val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) { resp.close(); throw IOException("HTTP ${resp.code} dla $url") }
        return resp.body!!.byteStream()
    }

    // ---------------- EPG ----------------

    private fun window(): Pair<Long, Long> {
        val now = System.currentTimeMillis()
        // przewodnik pokazuje 7 dni wstecz; dłużej, jeśli archiwum kanału jest dłuższe
        val cu = allChannels.maxOfOrNull { it.catchupDays } ?: 0
        // słabsze urządzenia: tylko zakres archiwum (min. 1 dzień) i 3 dni naprzód – mniej pamięci i szybsze wczytywanie
        val back = if (Prefs.lowPerf) cu.coerceIn(1, 14) else cu.coerceIn(7, 14)
        val ahead = if (Prefs.lowPerf) Prefs.lowEpgAhead.coerceIn(1, 7) else 7
        return (now - back * 86_400_000L - 3_600_000L) to (now + ahead * 86_400_000L)
    }

    /** Wykonuje [block] z niskim priorytetem wątku (parsowanie EPG nie zabiera CPU odtwarzaczowi i interfejsowi). */
    private inline fun <T> lowPriority(block: () -> T): T {
        val tid = android.os.Process.myTid(); val old = runCatching { android.os.Process.getThreadPriority(tid) }.getOrDefault(0)
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
        try { return block() } finally { runCatching { android.os.Process.setThreadPriority(old) } }
    }

    /** Kilka adresów EPG oddzielonych spacją, przecinkiem, średnikiem lub nową linią. */
    fun epgUrls(url: String = Prefs.effectiveEpgUrl): List<String> =
        // pojedynczy plik ze spacją w ścieżce lub adres content://
        if (url.trim().startsWith("content://") || (url.isNotBlank() && File(url.trim()).exists())) listOf(url.trim()) else url.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun epgCacheFile(i: Int) = if (i == 0) epgCache else File(epgCache.path + ".$i")

    /** Łączy dane z kilku plików XMLTV (ten sam kanał: programy z obu, bez powtórzeń). */
    private fun merge(parts: List<EpgData>): EpgData {
        if (parts.size == 1) return parts[0]
        val progs = HashMap<String, List<Programme>>()
        for (d in parts) for ((k, v) in d.programmes) {
            val old = progs[k]
            progs[k] = if (old == null) v else (old + v).distinctBy { it.start }.sortedBy { it.start }
        }
        fun <V> m(f: (EpgData) -> Map<String, V>) = HashMap<String, V>().apply { parts.asReversed().forEach { putAll(f(it)) } }
        return EpgData(progs, m { it.idByLower }, m { it.idByName }, m { it.icons }, m { it.channelNames })
    }

    /** Pobieranie EPG podczas oglądania jest spowalniane, by nie zabierać łącza odtwarzaczowi (słabsze urządzenia). */
    private fun throttled(input: java.io.InputStream): java.io.InputStream {
        val playing = pl.iptv.tv.ui.Playback.isPlayingNow
        if (!playing) return input
        val bps = if (Prefs.lowPerf) Prefs.lowEpgKbps.coerceIn(100, 5000) * 1000L else 2_500_000L
        return object : java.io.FilterInputStream(input) {
            private val t0 = System.nanoTime(); private var n = 0L
            private fun pace() { val want = n * 1_000_000_000L / bps; val dt = System.nanoTime() - t0; if (want > dt) Thread.sleep((want - dt) / 1_000_000) }
            override fun read(b: ByteArray, off: Int, len: Int): Int { val r = super.read(b, off, minOf(len, 16 * 1024)); if (r > 0) { n += r; pace() }; return r }
            override fun read(): Int { val r = super.read(); if (r >= 0) { n++; if (n % 16384 == 0L) pace() }; return r }
        }
    }

    private fun maxDesc() = if (Prefs.lowPerf) Prefs.lowDescLen.coerceAtLeast(50) else Int.MAX_VALUE

    /** Znacznik „trwa wczytywanie EPG” – jeśli aplikacja padnie w trakcie, następny start to wykryje ([epgCrashed]). */
    private inline fun <T> guardedParse(block: () -> T): T {
        Prefs.epgParsing = true
        try { return block().also { Prefs.epgCrashes = 0 } } finally { Prefs.epgParsing = false }
    }

    /** Wywoływane przy starcie aplikacji: poprzednie wczytywanie EPG zakończyło się awarią (brak pamięci). */
    fun epgCrashed(): Boolean {
        if (!Prefs.epgParsing) return false
        Prefs.epgParsing = false
        Prefs.epgCrashes = Prefs.epgCrashes + 1
        Prefs.lowPerf = true                       // od razu lżejsze wczytywanie (krótszy zakres, krótsze opisy)
        return true
    }

    /** Po dwóch awariach z rzędu EPG nie jest wczytywane automatycznie (bez pętli: zacinanie → zamknięcie → od nowa). */
    val epgAutoBlocked get() = Prefs.epgCrashes >= 2

    /** (7.28) Zasięg pobierania EPG niezależny od ekranu – kreator / Ustawienia mogą się zamknąć, a EPG wczytuje się dalej w tle. */
    private val epgScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val epgLock = Any()
    @Volatile private var epgRun: kotlinx.coroutines.Deferred<Int>? = null
    @Volatile private var epgRunUrl: String? = null

    /** Trwa pobieranie / parsowanie EPG (np. z kreatora pierwszego uruchomienia). */
    val epgLoading: Boolean get() = epgRun?.isActive == true

    /**
     * (7.28) Wczytanie EPG w tle: pobieranie i strumieniowe parsowanie (XmlPullParser, .xml / .xml.gz) na Dispatchers.IO z priorytetem
     * THREAD_PRIORITY_BACKGROUND; dane podmieniane raz po zakończeniu (bez odświeżania UI przy każdej audycji). To samo
     * wczytywanie trwające dla tego adresu jest współdzielone (bez podwójnego pobierania z kreatora, START i Ustawień);
     * anulowanie wywołującego (zamknięty ekran) nie przerywa pobierania.
     */
    suspend fun loadEpg(url: String = Prefs.effectiveEpgUrl): Int {
        val run = synchronized(epgLock) {
            epgRun?.takeIf { it.isActive && epgRunUrl == url }
                ?: epgScope.async { loadEpgNow(url) }.also { epgRun = it; epgRunUrl = url }
        }
        return run.await()
    }

    /** (7.28) Start wczytywania EPG bez czekania na wynik ([onDone] – na wątku głównym, gdy ekran jeszcze żyje). */
    fun loadEpgInBackground(url: String = Prefs.effectiveEpgUrl, onDone: ((Result<Int>) -> Unit)? = null) {
        epgScope.launch {
            val r = runCatching { loadEpg(url) }
            onDone?.let { cb -> withContext(Dispatchers.Main) { cb(r) } }
        }
    }

    private suspend fun loadEpgNow(url: String): Int = withContext(Dispatchers.IO) { lowPriority {
        val urls = epgUrls(url)
        if (urls.isEmpty()) throw IOException("Brak adresu EPG")
        // słabsze urządzenie: stare dane zwalniane przed wczytaniem nowych (bez podwójnego zużycia pamięci)
        if (Prefs.lowPerf && epg.programmes.isNotEmpty()) { epg = EpgData.EMPTY; mapEpg() }
        val (from, to) = window()
        val parts = ArrayList<EpgData>()
        var lastErr: Throwable? = null
        urls.forEachIndexed { i, u ->
            val tmp = File(app.filesDir, "epg.tmp")
            runCatching {
                openSource(u).use { input -> throttled(input).use { t -> tmp.outputStream().use { t.copyTo(it, 64 * 1024) } } }
                parts += guardedParse { tmp.inputStream().use { XmltvParser.parse(it, allChannels, from, to, maxDesc()) } }
                epgCacheFile(i).delete(); tmp.renameTo(epgCacheFile(i))
            }.onFailure { lastErr = it; tmp.delete() }
        }
        if (parts.isEmpty()) throw (lastErr ?: IOException("Brak danych EPG"))
        var i = urls.size; while (epgCacheFile(i).exists()) { epgCacheFile(i).delete(); i++ }
        val data = merge(parts)
        Prefs.lastEpgUpdate = System.currentTimeMillis()
        epg = data.deduped()          // (7.17) wspólne teksty powtórek i seriali – mniej pamięci
        epgWindow = from to to
        mapEpg()
        runCatching { EpgBinary.write(epgBin, data, EpgBinary.signature(allChannels)) }
        data.programmes.values.sumOf { it.size }
    } }

    /**
     * EPG z pamięci urządzenia. (po 7.45) Jedno wczytanie naraz: wywołanie czekające na inne, które już wczytało dane, nie
     * czyta pliku drugi raz (pulpit, lista kanałów i [pl.iptv.tv.ui.EpgAuto] proszą o to samo po starcie); [force] – zawsze
     * od nowa (zmieniona lista kanałów, okno czasu po zmianie zegara).
     */
    suspend fun loadEpgFromCache(force: Boolean = false): Boolean = epgCacheLock.withLock { withContext(Dispatchers.IO) { lowPriority {
        if (!force && epg.programmes.isNotEmpty()) return@withContext true
        val (from, to) = window()
        // szybka ścieżka: gotowe, przetworzone EPG (bez parsowania XML)
        EpgBinary.read(epgBin, EpgBinary.signature(allChannels), from, to)?.let { epg = it; epgWindow = from to to; mapEpg(); return@withContext true }
        if (!epgCache.exists()) return@withContext false
        val files = generateSequence(0) { it + 1 }.map { epgCacheFile(it) }.takeWhile { it.exists() }.toList()
        val data = runCatching { merge(files.map { f -> guardedParse { f.inputStream().use { XmltvParser.parse(it, allChannels, from, to, maxDesc()) } } }) }
            .getOrNull() ?: return@withContext false
        epg = data.deduped()
        epgWindow = from to to
        mapEpg()
        runCatching { EpgBinary.write(epgBin, data, EpgBinary.signature(allChannels)) }
        true
    } } }

    private fun mapEpg() {
        val e = epg
        allChannels.forEach { ch ->
            ch.epgKey = e.keyFor(ch)
            ch.epgIcon = ch.epgKey?.let { e.icons[it] }
        }
        episodeIndex = null
        touchEpg()
        prepareIndexAsync()
        if (e.programmes.isNotEmpty() && ::app.isInitialized) {
            Reminders.expandRules(channels, ::programmes, System.currentTimeMillis())
            pl.iptv.tv.reminders.ReminderScheduler.schedule(app)
        }
    }

    // ---------------- wyszukiwanie w programie / odcinki ----------------

    data class Hit(val channel: Channel, val programme: Programme)

    enum class When { ALL, ARCHIVE, NOW, UPCOMING }

    /** Szuka w tytułach i tytułach odcinków (opcjonalnie w opisach) na wszystkich widocznych kanałach. */
    fun searchProgrammes(q: String, inDesc: Boolean, w: When = When.ALL, limit: Int = 400): List<Hit> {
        val t = q.trim()
        if (t.length < 2) return emptyList()
        val now = System.currentTimeMillis()
        val out = ArrayList<Hit>()
        for (ch in channels) for (p in programmes(ch)) {
            val ok = when (w) {
                When.ALL -> true
                When.ARCHIVE -> p.end <= now && isInArchive(ch, p, now)
                When.NOW -> p.isNow(now)
                When.UPCOMING -> p.start > now
            }
            if (!ok) continue
            if (p.title.contains(t, true) || p.subTitle.contains(t, true) || p.episode.equals(t, true) ||
                (inDesc && p.desc.contains(t, true))) out += Hit(ch, p)
        }
        // ta sama audycja na kilku wersjach kanału (HD/SD) zostaje – użytkownik wybiera kanał
        return out.sortedBy { it.programme.start }.let { if (it.size > limit) it.take(limit) else it }
    }

    fun isInArchive(ch: Channel, p: Programme, now: Long = System.currentTimeMillis()) =
        ch.hasCatchup && p.start <= now && p.start >= now - ch.catchupDays * 86_400_000L

    @Volatile private var episodeIndex: Map<String, List<Hit>>? = null

    private fun buildIndex(): Map<String, List<Hit>> {
        val m = HashMap<String, ArrayList<Hit>>()
        for (ch in channels) for (p in programmes(ch)) m.getOrPut(Series.key(p.title)) { ArrayList() }.add(Hit(ch, p))
        m.values.forEach { l -> l.sortBy { it.programme.start } }
        return m
    }

    @Synchronized private fun index(): Map<String, List<Hit>> = episodeIndex ?: buildIndex().also { episodeIndex = it }

    /** Buduje indeks odcinków w tle (wywoływane po wczytaniu EPG), by nie blokować interfejsu. */
    fun prepareIndexAsync() {
        if (epg.programmes.isEmpty()) return
        Thread({ runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST) }; runCatching { index() } }, "EpisodeIndex").start()
    }

    /** Wszystkie emisje tej samej serii (wszystkie kanały), posortowane wg czasu. */
    fun episodes(p: Programme): List<Hit> = index()[Series.key(p.title)] ?: emptyList()

    /** Następny odcinek tylko jeśli indeks jest gotowy – do opisów odświeżanych przy przewijaniu. */
    fun nextEpisodeIfReady(ch: Channel, p: Programme): Hit? = if (episodeIndex == null) null else nextEpisode(ch, p)

    /**
     * Następny odcinek po [p]: pierwsza późniejsza emisja tej serii, która nie jest
     * tym samym odcinkiem. Preferuje ten sam kanał przy równoczesnych emisjach.
     */
    fun nextEpisode(ch: Channel, p: Programme): Hit? {
        val from = maxOf(p.start, System.currentTimeMillis() - 1)
        val later = episodes(p).filter { it.programme.start > from && Series.isDifferentEpisode(p, it.programme) }
        val first = later.firstOrNull() ?: return null
        return later.firstOrNull { it.programme.start == first.programme.start && it.channel.key == ch.key } ?: first
    }

    fun programmes(ch: Channel): List<Programme> = ch.epgKey?.let { epg.programmes[it] } ?: emptyList()

    /** Indeks pierwszego programu kończącego się po [t] (lista posortowana wg startu). */
    private fun firstEndingAfter(l: List<Programme>, t: Long): Int {
        var lo = 0; var hi = l.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (l[mid].end <= t) lo = mid + 1 else hi = mid }
        return lo
    }

    /** Programy nachodzące na okno [from, to) – wyszukiwanie binarne zamiast przeglądania całej listy. */
    fun programmesIn(ch: Channel, from: Long, to: Long): List<Programme> {
        val l = programmes(ch); var i = firstEndingAfter(l, from); val out = ArrayList<Programme>()
        while (i < l.size && l[i].start < to) { out += l[i]; i++ }
        return out
    }

    fun current(ch: Channel, now: Long = System.currentTimeMillis()): Programme? {
        val l = programmes(ch); val i = firstEndingAfter(l, now)
        return l.getOrNull(i)?.takeIf { it.start <= now }
    }

    fun next(ch: Channel, now: Long = System.currentTimeMillis()): Programme? {
        val l = programmes(ch); var i = firstEndingAfter(l, now)
        while (i < l.size && l[i].start < now) i++
        return l.getOrNull(i)
    }

    // ---------------- Picony ----------------

    /**
     * Kolejność: tvg-logo (absolutny URL, lub względny doklejany do adresu picon),
     * szablon picon ({id}, {name}, {name_raw}), ikona z EPG.
     */
    fun piconFor(ch: Channel): String? {
        val base = Prefs.piconUrl.trim()
        val logo = ch.logo
        if (logo.startsWith("http", true) || logo.startsWith("file:") || logo.startsWith("content:")) return logo
        if (base.isNotEmpty()) {
            if (logo.isNotEmpty()) return base.trimEnd('/') + "/" + logo.trimStart('/')
            val nameKey = ch.tvgName.ifBlank { ch.name }
            val safe = nameKey.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), "")
            return if (base.contains('{')) {
                base.replace("{id}", enc(ch.tvgId))
                    .replace("{name_raw}", enc(nameKey))
                    .replace("{name}", enc(safe))
            } else base.trimEnd('/') + "/" + enc(safe) + ".png"
        }
        return ch.epgIcon
    }

    /** Kolejne źródła logo: wg ustawień (picony/tvg-logo), potem samo tvg-logo, potem ikona z EPG. */
    fun piconCandidates(ch: Channel): List<String> {
        val out = ArrayList<String>(3)
        piconFor(ch)?.let { out += it }
        if (ch.logo.startsWith("http", true)) out += ch.logo
        ch.epgIcon?.takeIf { it.startsWith("http", true) }?.let { out += it }
        return out.distinct()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---------------- Tło ----------------
    val bgImageFile: File get() = File(app.filesDir, "background.img")

    /** Zapisuje obraz tła z linku http lub z content:// */
    suspend fun saveBackground(source: String) = withContext(Dispatchers.IO) {
        val tmp = File(app.filesDir, "background.tmp")
        openSource(source).use { input -> tmp.outputStream().use { input.copyTo(it) } }
        if (tmp.length() == 0L) throw IOException("Pusty plik")
        tmp.renameTo(bgImageFile)
        Prefs.bgImageOn = true
    }
}
