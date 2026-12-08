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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.inset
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
        // (po 7.46) wbudowane moduły D-iptv Player jako osobne „aplikacje”: Galeria (Cast), Przeglądarka, Pliki, Pobierz aplikacje
        for (m in runCatching { modules(c, bw, bh) }.onFailure { android.util.Log.w("StartApps", "moduły", it) }.getOrDefault(emptyList())) out[m.id] = m
        // odinstalowane – z pamięci
        synchronized(cache) { cache.keys.retainAll(out.keys) }
        out.values.sortedBy { it.label.lowercase() }
    }

    // ---------------------------------------------------------------- moduły wbudowane

    const val MODULE_PREFIX = "diptv:"
    /** Moduł: id, nazwa, ikona ([X25Icons]), kolor banera, kategoria filtra, ekran. */
    private class Module(val key: String, val label: String, val icon: String, val color: Long, val cat: Int, val cls: Class<*>)
    private val MODULES = listOf(
        Module("appstore", "Pobierz aplikacje", X25Icons.APPSTORE, 0xFF2F80ED, CAT_TOOLS, pl.iptv.tv.appinstaller.ui.QuickAppStoreActivity::class.java),
        Module("gallery", "Galeria z telefonu (Cast)", X25Icons.GALLERY, 0xFF7C3AED, CAT_VIDEO, pl.iptv.tv.gallerycast.ui.GalleryCastActivity::class.java),
        Module("browser", "Przeglądarka", X25Icons.BROWSER, 0xFF0E9F6E, CAT_TOOLS, pl.iptv.tv.browser.BrowserActivity::class.java),
        Module("files", "Pliki (eksplorator)", X25Icons.FILES, 0xFFD97706, CAT_TOOLS, pl.iptv.tv.filemanager.ui.FileManagerActivity::class.java),
    )

    fun isModule(app: App) = app.id.startsWith(MODULE_PREFIX)

    private fun modules(c: Context, bw: Int, bh: Int): List<App> = MODULES.map { m ->
        val id = MODULE_PREFIX + m.key
        synchronized(cache) { cache[id] }?.takeIf { it.banner?.width == bw } ?: App(id, c.packageName, m.label, runCatching { moduleBanner(m, bw, bh) }.onFailure { android.util.Log.w("StartApps", "baner modułu", it) }.getOrNull(), null, m.cat, false,
            Intent(c, m.cls), 0L).also { renders++; synchronized(cache) { cache[id] = it } }
    }

    /** Baner 16:9 modułu: gradient koloru modułu, ikona i nazwa – rysowane wektorowo w docelowym rozmiarze (ostre). */
    private fun moduleBanner(m: Module, w: Int, h: Int): ImageBitmap {
        val img = ImageBitmap(w, h, androidx.compose.ui.graphics.ImageBitmapConfig.Argb8888)
        val canvas = androidx.compose.ui.graphics.Canvas(img)
        val base = androidx.compose.ui.graphics.Color(m.color)
        androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvas,
            androidx.compose.ui.geometry.Size(w.toFloat(), h.toFloat())) {
            drawRect(androidx.compose.ui.graphics.Brush.linearGradient(listOf(base, androidx.compose.ui.graphics.lerp(base, androidx.compose.ui.graphics.Color.Black, 0.45f)),
                androidx.compose.ui.geometry.Offset.Zero, androidx.compose.ui.geometry.Offset(w.toFloat(), h.toFloat())))
            val side = h * 0.42f
            val l = w * 0.5f - side / 2; val t = h * 0.14f
            inset(l, t, w - l - side, h - t - side) { X25Icons.draw(this, m.icon, androidx.compose.ui.graphics.Color.White) }
        }
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = android.graphics.Color.WHITE; textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD); textSize = h * 0.13f
        }
        val label = runCatching { I18n.ts(m.label) }.getOrDefault(m.label)
        val maxW = w * 0.86f
        if (p.measureText(label) > maxW) p.textSize *= maxW / p.measureText(label)
        canvas.nativeCanvas.drawText(label, w / 2f, h * 0.8f, p)
        return img
    }

    fun launch(a: Activity, app: App) {
        if (isModule(app)) { if (runCatching { a.startActivity(Intent(app.intent).setFlags(0)) }.isFailure) X25Actions.toast(a, "Nie można otworzyć: ${app.label}"); return }
        if (runCatching { a.startActivity(app.intent) }.isFailure) X25Actions.toast(a, "Nie można uruchomić: ${app.label}")
    }

    fun info(a: Activity, app: App) {
        runCatching { a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}"))) }
            .onFailure { X25Actions.toast(a, "Brak ustawień systemu") }
    }

    /** Systemowe okno odinstalowania (potwierdza użytkownik); aplikacji systemowej nie da się usunąć – informacje o aplikacji. */
    fun uninstall(a: Activity, app: App) {
        if (isModule(app)) { X25Actions.toast(a, "To wbudowany moduł D-iptv Player – można go odpiąć albo ukryć w sekcji"); return }
        if (app.system) { X25Actions.toast(a, "Aplikacji systemowej nie można odinstalować – można ją wyłączyć w informacjach o aplikacji"); info(a, app); return }
        runCatching { a.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.pkg}"))) }
            .onFailure { info(a, app) }
    }

    fun resetForTest() { synchronized(cache) { cache.clear() }; renders = 0 }
}
