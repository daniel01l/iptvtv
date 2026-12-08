package pl.iptv.tv.appinstaller

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import pl.iptv.tv.appinstaller.CatalogAppItem.Companion.CAT_GAMES
import pl.iptv.tv.appinstaller.CatalogAppItem.Companion.CAT_MUSIC
import pl.iptv.tv.appinstaller.CatalogAppItem.Companion.CAT_TOOLS
import pl.iptv.tv.appinstaller.CatalogAppItem.Companion.CAT_TV
import pl.iptv.tv.appinstaller.CatalogAppItem.Companion.CAT_VOD
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * (po 7.46) Szybki instalator aplikacji – etap 1: katalog.
 * - [EMBEDDED] – katalog wbudowany (nazwy pakietów sprawdzone w Sklepie Play 8.12.2026), dostępny od razu i bez sieci.
 * - [sync] – opcjonalna aktualizacja z pliku JSON ([remoteUrl]; `{"apps":[…], "remove":[id…], "replace":false}`) na Dispatchers.IO
 *   z limitem [SYNC_TIMEOUT_MS], najwyżej co [SYNC_EVERY_MS]; wynik zapisywany w `filesDir/`[CACHE_FILE] i czytany przy kolejnym starcie.
 *   Pozycje zdalne zastępują wbudowane o tym samym `id` (np. nowy link), nowe są dopisywane; brak / błąd pliku – nic się nie zmienia.
 */
object AppCatalogRepository {
    private const val TAG = "AppCatalog"
    const val SYNC_TIMEOUT_MS = 5_000L
    const val SYNC_EVERY_MS = 12 * 3_600_000L
    const val CACHE_FILE = "app_catalog.json"
    private const val PREFS = "app_installer"
    /** Domyślny katalog zdalny (repozytorium wydań aplikacji); brak pliku = katalog wbudowany. */
    const val DEFAULT_URL = "https://raw.githubusercontent.com/daniel01l/iptvtv/main/apps.json"

    // leniwie: [EMBEDDED] jest zadeklarowany niżej (kolejność inicjalizacji obiektu)
    private val _items by lazy { MutableStateFlow(EMBEDDED) }
    val items: StateFlow<List<CatalogAppItem>> get() = _items
    private val lock = Mutex()
    private var cacheRead = false
    /** Udane synchronizacje (testy). */
    @Volatile var syncs = 0; private set
    internal var client: OkHttpClient = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    internal var urlForTest: String? = null
    internal var nowForTest: Long? = null

    fun remoteUrl(c: Context): String = urlForTest ?: c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("catalog_url", null) ?: DEFAULT_URL
    fun setRemoteUrl(c: Context, url: String?) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("catalog_url", url?.trim()?.ifBlank { null }).apply()

    fun byPackage(pkg: String) = _items.value.firstOrNull { it.packageName == pkg }
    fun byId(id: String) = _items.value.firstOrNull { it.id == id }

    /** Katalog z pamięci urządzenia (raz na proces; bez sieci). */
    suspend fun ensureLoaded(c: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (cacheRead) return@withLock
            cacheRead = true
            val f = File(c.filesDir, CACHE_FILE)
            if (f.isFile) runCatching { _items.value = merge(EMBEDDED, JSONObject(f.readText())) }.onFailure { Log.w(TAG, "pamięć katalogu: $it") }
        }
    }

    /** Aktualizacja ze zdalnego JSON. false – bez zmian (za wcześnie, brak sieci, błąd, limit czasu). */
    suspend fun sync(c: Context, force: Boolean = false): Boolean {
        ensureLoaded(c)
        val app = c.applicationContext
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = nowForTest ?: System.currentTimeMillis()
        if (!force && now - sp.getLong("last_sync", 0) < SYNC_EVERY_MS) return false
        val body = withTimeoutOrNull(SYNC_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    client.newCall(Request.Builder().url(remoteUrl(app)).header("Cache-Control", "no-cache").build()).execute().use { r ->
                        if (!r.isSuccessful) null else r.body?.string()
                    }
                }.onFailure { Log.i(TAG, "katalog zdalny: $it") }.getOrNull()
            }
        } ?: return false
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return false
        val merged = runCatching { merge(EMBEDDED, json) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        withContext(Dispatchers.IO) {
            runCatching {
                val f = File(app.filesDir, CACHE_FILE); val tmp = File(app.filesDir, "$CACHE_FILE.tmp")
                tmp.writeText(body); if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            }
        }
        sp.edit().putLong("last_sync", now).apply()
        _items.value = merged
        syncs++
        return true
    }

    /** Katalog wbudowany + plik zdalny (czysta funkcja – testy). */
    fun merge(base: List<CatalogAppItem>, json: JSONObject): List<CatalogAppItem> {
        val arr = json.optJSONArray("apps")
        val remote = buildList { if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { CatalogAppItem.fromJson(it) }?.let { add(it) } }
        if (json.optBoolean("replace", false) && remote.isNotEmpty()) return remote.distinctBy { it.id }
        val removed = buildSet { json.optJSONArray("remove")?.let { r -> for (i in 0 until r.length()) add(r.optString(i)) } }
        val byId = remote.associateBy { it.id }
        val out = base.filter { it.id !in removed }.map { byId[it.id] ?: it }.toMutableList()
        val known = out.map { it.id }.toSet()
        remote.filter { it.id !in known && it.id !in removed }.forEach { out += it }
        return out
    }

    internal fun resetForTest() { _items.value = EMBEDDED; cacheRead = false; syncs = 0; urlForTest = null; nowForTest = null }

    // ---------------------------------------------------------------- katalog wbudowany

    /** SmartTube – najnowsze wydanie z GitHuba: najpierw plik dla architektury urządzenia, potem uniwersalny. */
    private const val SMARTTUBE = "github:yuliskov/SmartTube|SmartTube_stable_[0-9.]+_{abi}\\.apk || github:yuliskov/SmartTube|SmartTube_stable_[0-9.]+_universal\\.apk"
    /** Kodi i VLC – na urządzeniach bez Sklepu Play pliki z oficjalnych serwerów (najnowsza wersja z listy katalogu). */
    private const val KODI = "index:https://mirrors.kodi.tv/releases/android/arm64-v8a/|kodi-[^\"/<>]*-arm64-v8a\\.apk || " +
        "index:https://mirrors.kodi.tv/releases/android/arm/|kodi-[^\"/<>]*-armeabi-v7a\\.apk"
    private const val VLC = "index:https://download.videolan.org/pub/videolan/vlc-android/|[0-9][0-9.]*/|VLC-Android-[0-9.]+-{abi}\\.apk"

    private fun play(id: String, name: String, pkg: String, cat: String, desc: String, color: String, logo: String = "", rec: Boolean = false, url: String? = null) =
        CatalogAppItem(id, name, pkg, cat, desc, null, InstallType.PLAY_STORE, url, null, rec, color, logo)

    val EMBEDDED: List<CatalogAppItem> = listOf(
        play("netflix", "Netflix", "com.netflix.ninja", CAT_VOD, "Filmy, seriale i produkcje oryginalne Netflix", "#E50914", "NETFLIX", true),
        play("youtube", "YouTube", "com.google.android.youtube.tv", CAT_VOD, "YouTube w wersji na telewizor", "#FF0000", "YouTube", true),
        CatalogAppItem("smarttube", "SmartTube", "org.smarttube.stable", CAT_VOD, "YouTube na TV bez reklam, ze SponsorBlock i 4K / 8K",
            null, InstallType.DIRECT_APK, SMARTTUBE, null, true, "#D32F2F", "SmartTube"),
        play("disney", "Disney+", "com.disney.disneyplus", CAT_VOD, "Disney, Pixar, Marvel, Star Wars i National Geographic", "#113CCF", "Disney+", true),
        play("max", "HBO Max", "com.wbd.stream", CAT_VOD, "HBO, Warner Bros., DC i Discovery", "#002BE7", "max", true),
        play("prime", "Prime Video", "com.amazon.amazonvideo.livingroom", CAT_VOD, "Filmy i seriale Amazon Prime", "#00A8E1", "prime video", true),
        play("skyshowtime", "SkyShowtime", "com.skyshowtime.skyshowtime.google", CAT_VOD, "Filmy i seriale Universal, Paramount i Sky", "#1F2CB0", "SkyShowtime", true),
        play("player", "Player", "pl.tvn.player.tv", CAT_VOD, "Seriale i programy TVN, kanały na żywo", "#2B2B2B", "Player", true),
        play("appletv", "Apple TV", "com.apple.atve.androidtv.appletv", CAT_VOD, "Apple TV+ i wypożyczalnia filmów", "#1C1C1E", "tv"),
        play("plex", "Plex", "com.plexapp.android", CAT_VOD, "Własna biblioteka filmów i darmowe kanały", "#E5A00D", "plex"),
        play("twitch", "Twitch", "tv.twitch.android.app", CAT_VOD, "Transmisje na żywo – gry i rozmowy", "#9146FF", "twitch"),
        play("canalplus", "CANAL+", "com.canal.android.canal", CAT_TV, "Kanały CANAL+ na żywo i na życzenie", "#111111", "CANAL+", true),
        play("polsatboxgo", "Polsat Box Go", "pl.cyfrowypolsat.cpgo", CAT_TV, "Kanały Polsatu, sport i filmy", "#1E5FD8", "Polsat Box Go", true),
        play("tvpvod", "TVP VOD", "com.tvp.vodtv.mobile", CAT_TV, "Seriale, filmy i kanały TVP", "#003399", "TVP VOD"),
        play("tvpsport", "TVP Sport", "pl.tvp.tvp_sport", CAT_TV, "Transmisje sportowe TVP na żywo", "#00A650", "TVP SPORT"),
        play("pilotwp", "Pilot WP", "pl.videostar", CAT_TV, "Telewizja online na żywo", "#E30613", "PILOT WP"),
        play("viaplay", "Viaplay", "com.viaplay.android", CAT_TV, "Sport na żywo, filmy i seriale", "#1E1E1E", "viaplay"),
        play("dazn", "DAZN", "com.dazn", CAT_TV, "Sport na żywo i na życzenie", "#0C161C", "DAZN"),
        play("spotify", "Spotify", "com.spotify.tv.android", CAT_MUSIC, "Muzyka i podcasty", "#1DB954", "Spotify", true),
        play("tidal", "TIDAL", "com.aspiro.tidal", CAT_MUSIC, "Muzyka w jakości HiFi", "#000000", "TIDAL"),
        play("vlc", "VLC", "org.videolan.vlc", CAT_TOOLS, "Odtwarzacz wszystkich formatów wideo i audio", "#FF8800", "VLC", true, VLC),
        play("kodi", "Kodi", "org.xbmc.kodi", CAT_TOOLS, "Centrum multimediów z wtyczkami", "#17B2E7", "KODI", true, KODI),
        play("downloader", "Downloader", "com.esaba.downloader", CAT_TOOLS, "Pobieranie plików i przeglądarka na pilota", "#F57C00", "Downloader"),
        play("sendfiles", "Send files to TV", "com.yablio.sendfilestotv", CAT_TOOLS, "Przesyłanie plików z telefonu na telewizor", "#3D5AFE", "Send files"),
        play("xplore", "X-plore", "com.lonelycatgames.Xplore", CAT_TOOLS, "Menedżer plików z dostępem do sieci i USB", "#2E7D32", "X-plore"),
        play("projectivy", "Projectivy Launcher", "com.spocky.projengmenu", CAT_TOOLS, "Ekran główny bez reklam dla Android TV", "#5E35B1", "Projectivy"),
        play("retroarch", "RetroArch", "com.retroarch", CAT_GAMES, "Emulatory konsol w jednej aplikacji", "#2B2B2B", "RetroArch"),
        play("lemuroid", "Lemuroid", "com.swordfish.lemuroid", CAT_GAMES, "Prosty emulator konsol retro", "#00897B", "Lemuroid"),
        play("ppsspp", "PPSSPP", "org.ppsspp.ppsspp", CAT_GAMES, "Emulator PSP", "#1565C0", "PPSSPP"),
    )
}
