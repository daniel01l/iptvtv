package pl.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * (Po 7.40) Aplikacje pulpitu Start: wszystkie uruchamialne aplikacje urządzenia ([Intent.CATEGORY_LEANBACK_LAUNCHER]
 * i [Intent.CATEGORY_LAUNCHER] – także aplikacje „telefoniczne” zainstalowane z APK), z banerem TV 16:9 (jeśli aplikacja go ma)
 * i ikoną. Obrazy rysowane raz, w tle, od razu w rozmiarze kafelka w pikselach ekranu ([bannerPx] / [iconPx]) – bez skalowania
 * przy rysowaniu (ostre krawędzie), pamięć wg składnika i daty aktualizacji pakietu (powrót na pulpit nie dekoduje od nowa).
 */
object StartApps {
    const val CAT_ALL = 0; const val CAT_VIDEO = 1; const val CAT_TOOLS = 2; const val CAT_GAMES = 3
    val FILTERS = listOf("Wszystkie", "Wideo i TV", "Narzędzia i System", "Gry")

    @androidx.compose.runtime.Immutable
    class App(val id: String, val pkg: String, val label: String, val banner: ImageBitmap?, val icon: ImageBitmap?,
              val category: Int, val system: Boolean, val intent: Intent, val stamp: Long)

    private val VIDEO_WORDS = listOf("tv", "video", "wideo", "player", "netflix", "youtube", "kodi", "vlc", "iptv", "hbo", "max", "disney",
        "prime", "plex", "stremio", "canal", "polsat", "tvp", "tvn", "music", "muzyk", "spotify", "tidal", "radio", "twitch", "film", "kino", "stream", "cast")

    private val cache = HashMap<String, App>()
    /** Liczba narysowanych obrazów (testy – powrót na pulpit nie rysuje ponownie). */
    @Volatile var renders = 0; private set

    /** Szerokość banera w px: największy kafelek rzędu ulubionych (TV 220 dp) – jeden rozmiar dla rzędu i siatki. */
    // (Po 7.45) tryb szybki / słabsze urządzenie: mniejsze bitmapy (baner 640 × 360 ARGB ≈ 0,9 MB – przy 100 aplikacjach ~90 MB pamięci)
    private fun lite() = runCatching { DevicePerformanceProfile.uiLow }.getOrDefault(false)
    private fun bannerPx() = Ui.dp(288).coerceAtMost(if (lite()) 400 else 640)
    private fun iconPx() = Ui.dp(128).coerceAtMost(if (lite()) 192 else 320)      // także „logo na całym kafelku” – ikona nie może być rozmyta

    private fun categoryOf(ai: ApplicationInfo?, label: String, pkg: String, leanback: Boolean, system: Boolean): Int {
        if (ai != null) {
            @Suppress("DEPRECATION")
            if (ai.flags and ApplicationInfo.FLAG_IS_GAME != 0) return CAT_GAMES
            if (Build.VERSION.SDK_INT >= 26) when (ai.category) {
                ApplicationInfo.CATEGORY_GAME -> return CAT_GAMES
                ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_AUDIO, ApplicationInfo.CATEGORY_IMAGE, ApplicationInfo.CATEGORY_NEWS -> return CAT_VIDEO
                ApplicationInfo.CATEGORY_PRODUCTIVITY, ApplicationInfo.CATEGORY_MAPS -> return CAT_TOOLS
            }
        }
        val text = (label + " " + pkg).lowercase()
        if (text.contains("game") || text.contains(".gry")) return CAT_GAMES
        if (text.contains("setting") || text.contains("ustawien") || text.contains("file") || text.contains("plik")) return CAT_TOOLS
        if (VIDEO_WORDS.any { w -> text.split(' ', '.', '_', '-').any { it == w || (w.length > 3 && it.startsWith(w)) } }) return CAT_VIDEO
        return if (leanback && !system) CAT_VIDEO else CAT_TOOLS
    }

    /**
     * Obraz aplikacji z zasobów najwyższej gęstości (xxxhdpi). Zwykłe `loadIcon` bierze wariant dla gęstości ekranu – na TV (siatka
     * 1080p, gęstość 2) ikona 96 px rozciągana na kafelek była rozmyta / z widocznymi pikselami.
     */
    private fun hiRes(pm: android.content.pm.PackageManager, ai: ApplicationInfo?, res: Int): android.graphics.drawable.Drawable? {
        if (ai == null || res == 0) return null
        return runCatching { pm.getResourcesForApplication(ai).getDrawableForDensity(res, android.util.DisplayMetrics.DENSITY_XXXHIGH, null) }.getOrNull()
    }

    /** Lista aplikacji (alfabetycznie); obrazy z pamięci, nowe / zaktualizowane rysowane w tle. */
    suspend fun load(c: Context): List<App> = withContext(Dispatchers.IO) {
        val pm = c.packageManager
        val out = LinkedHashMap<String, App>()
        val seenPkg = HashSet<String>()
        val bw = bannerPx(); val bh = bw * 9 / 16; val ip = iconPx()
        for (cat in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val list = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0) }.getOrDefault(emptyList())
            for (ri in list) {
                val info = ri.activityInfo ?: continue
                val pkg = info.packageName
                if (pkg == c.packageName || !seenPkg.add(pkg)) continue
                val id = android.content.ComponentName(pkg, info.name).flattenToString()
                val stamp = runCatching { pm.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(0L)
                val cached = synchronized(cache) { cache[id] }
                if (cached != null && cached.stamp == stamp) { out[id] = cached; continue }
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                val ai = info.applicationInfo
                val system = ai != null && ai.flags and ApplicationInfo.FLAG_SYSTEM != 0
                val banner = runCatching { (hiRes(pm, ai, info.banner.takeIf { it != 0 } ?: ai?.banner ?: 0) ?: info.loadBanner(pm) ?: ai?.loadBanner(pm))?.toBitmap(bw, bh)?.asImageBitmap() }.getOrNull()
                val icon = if (banner != null) null else runCatching { (hiRes(pm, ai, info.iconResource) ?: info.loadIcon(pm)).toBitmap(ip, ip).asImageBitmap() }.getOrNull()
                renders++
                val launch = Intent(Intent.ACTION_MAIN).addCategory(cat).setClassName(pkg, info.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val app = App(id, pkg, label, banner, icon, categoryOf(ai, label, pkg, cat == Intent.CATEGORY_LEANBACK_LAUNCHER, system), system, launch, stamp)
                synchronized(cache) { cache[id] = app }
                out[id] = app
            }
        }
        // odinstalowane – z pamięci
        synchronized(cache) { cache.keys.retainAll(out.keys) }
        out.values.sortedBy { it.label.lowercase() }
    }

    fun launch(a: Activity, app: App) {
        if (runCatching { a.startActivity(app.intent) }.isFailure) X25Actions.toast(a, "Nie można uruchomić: ${app.label}")
    }

    fun info(a: Activity, app: App) {
        runCatching { a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}"))) }
            .onFailure { X25Actions.toast(a, "Brak ustawień systemu") }
    }

    /** Systemowe okno odinstalowania (potwierdza użytkownik); aplikacji systemowej nie da się usunąć – informacje o aplikacji. */
    fun uninstall(a: Activity, app: App) {
        if (app.system) { X25Actions.toast(a, "Aplikacji systemowej nie można odinstalować – można ją wyłączyć w informacjach o aplikacji"); info(a, app); return }
        runCatching { a.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.pkg}"))) }
            .onFailure { info(a, app) }
    }

    fun resetForTest() { synchronized(cache) { cache.clear() }; renders = 0 }
}
