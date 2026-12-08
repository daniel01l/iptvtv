package pl.iptv.tv.ottbridge.export

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pl.iptv.tv.data.ChannelEdits
import pl.iptv.tv.data.PlaylistInfo
import pl.iptv.tv.data.Playlists
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.sort.TelemanChannelSorter
import java.io.File

/**
 * Lista `.m3u` platformy OTT: `filesDir/ott_playlists/{providerId}.m3u`, w menedżerze list pod nazwą [OttProviderPlugin.displayName]
 * (włączona = zarejestrowana w [Playlists]; wyłączona – plik zostaje, listy nie ma w Ustawieniach → Listy).
 *
 * Wpis: `#EXTINF:-1 tvg-id tvg-name tvg-logo group-title ott-provider ott-id,Nazwa` + `iptv-ott://{providerId}/{channelId}`
 * (adres wewnętrzny – odtwarzanie przez wtyczkę w kolejnym etapie). Domyślnie jedna kategoria = nazwa platformy.
 *
 * Smart Merge przy odświeżeniu:
 *  - zmiany z edytora list (nazwy, kolejność, ukrycia, kategorie) są w `edits.json` pod kluczem kanału = jego adresem
 *    `iptv-ott://…` – zostają same; wycofane kanały są z nich usuwane, nowe wstawiane w zapisaną kolejność użytkownika
 *    według Teleman.pl ([Repository.mergeExternalEdits]);
 *  - ręczne zmiany w samym pliku: kolejność pliku zostaje (nowe kanały – za poprzednikiem w kolejności Teleman), nazwa /
 *    kategoria inna niż zapisana przy ostatnim eksporcie (plik `{providerId}.base.json`) – zostaje;
 *  - „Przywróć kolejność Teleman.pl” ([restoreTelemanOrder]) – plik w kolejności sortera, zapisana kolejność edytora
 *    dla tej listy usunięta (nazwy, ukrycia, kategorie zostają).
 */
object OttM3uExporter {
    const val SCHEME = "iptv-ott"
    const val DIR = "ott_playlists"
    private const val TAG = "OttM3uExporter"
    private const val STATE = "ottbridge_lists"

    data class Entry(val channelId: String, val name: String, val group: String, val tvgId: String = "",
                     val logo: String = "", val epgId: String = "")

    data class Result(val count: Int, val added: Int, val removed: Int, val playlistId: String?, val file: File)

    fun prefix(providerId: String) = "$SCHEME://$providerId/"
    fun uri(providerId: String, channelId: String) = prefix(providerId) + Uri.encode(channelId)

    /** (providerId, channelId) z adresu `iptv-ott://…` albo null. */
    fun parseUri(s: String): Pair<String, String>? {
        if (!s.startsWith("$SCHEME://")) return null
        val rest = s.removePrefix("$SCHEME://")
        val p = rest.substringBefore('/'); val c = rest.substringAfter('/', "")
        return if (p.isEmpty() || c.isEmpty()) null else p to Uri.decode(c)
    }

    fun dir(c: Context) = File(c.filesDir, DIR)
    fun file(c: Context, providerId: String) = File(dir(c), "$providerId.m3u")
    private fun baseFile(c: Context, providerId: String) = File(dir(c), "$providerId.base.json")

    // ------------------------------------------------------------------ format

    private fun attr(v: String) = v.replace('"', '\'').replace('\n', ' ').trim()

    fun render(providerId: String, entries: List<Entry>): String = buildString(entries.size * 160) {
        append("#EXTM3U\n")
        entries.forEach { e ->
            append("#EXTINF:-1")
            if (e.tvgId.isNotEmpty()) append(" tvg-id=\"").append(attr(e.tvgId)).append('"')
            append(" tvg-name=\"").append(attr(e.name)).append('"')
            if (e.logo.isNotEmpty()) append(" tvg-logo=\"").append(attr(e.logo)).append('"')
            append(" group-title=\"").append(attr(e.group)).append('"')
            append(" tvg-type=\"live\" ott-provider=\"").append(attr(providerId)).append("\" ott-id=\"").append(attr(e.channelId)).append('"')
            if (e.epgId.isNotEmpty() && e.epgId != e.tvgId) append(" ott-epg=\"").append(attr(e.epgId)).append('"')
            append(',').append(e.name.replace('\n', ' ')).append('\n')
            append(uri(providerId, e.channelId)).append('\n')
        }
    }

    private val ATTR = Regex("""([a-zA-Z0-9-]+)="([^"]*)"""")

    /** Wpisy pliku tej platformy (adresy `iptv-ott://{providerId}/…`), w kolejności pliku. */
    fun parse(providerId: String, text: String): List<Entry> {
        val out = ArrayList<Entry>(); val seen = HashSet<String>()
        var attrs: Map<String, String> = emptyMap(); var name = ""
        text.lineSequence().forEach { raw ->
            val l = raw.trim()
            when {
                l.startsWith("#EXTINF", true) -> {
                    val comma = l.indexOf(',', l.lastIndexOf('"').coerceAtLeast(0))
                    name = if (comma >= 0) l.substring(comma + 1).trim() else ""
                    attrs = ATTR.findAll(l).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                }
                l.isEmpty() || l.startsWith("#") -> Unit
                else -> {
                    val id = parseUri(l)?.takeIf { it.first == providerId }?.second
                    if (id != null && seen.add(id)) out += Entry(id, name.ifEmpty { attrs["tvg-name"].orEmpty() }, attrs["group-title"].orEmpty(),
                        attrs["tvg-id"].orEmpty(), attrs["tvg-logo"].orEmpty(), attrs["ott-epg"] ?: attrs["tvg-id"].orEmpty())
                    attrs = emptyMap(); name = ""
                }
            }
        }
        return out
    }

    /** Nazwy i kategorie zapisane przy ostatnim eksporcie (wartości platformy – różnica = zmiana użytkownika w pliku). */
    data class Baseline(val names: Map<String, String>, val groups: Map<String, String>) {
        fun toJson(): String = JSONObject().put("names", JSONObject(names as Map<*, *>)).put("groups", JSONObject(groups as Map<*, *>)).toString()
        companion object {
            fun fromJson(s: String): Baseline? = runCatching {
                val o = JSONObject(s)
                fun map(k: String) = o.optJSONObject(k)?.let { j -> j.keys().asSequence().associateWith { j.optString(it) } } ?: emptyMap()
                Baseline(map("names"), map("groups"))
            }.getOrNull()
        }
    }

    /**
     * Scalenie: [sorted] – kanały platformy w kolejności Teleman, [existing] – obecny plik (null – brak), [base] – wartości
     * z ostatniego eksportu. Zwraca wpisy pliku.
     */
    fun merge(sorted: List<OttChannel>, existing: List<Entry>?, base: Baseline?, defaultGroup: String, restoreOrder: Boolean = false): List<Entry> {
        val old = existing?.associateBy { it.channelId } ?: emptyMap()
        val fresh = sorted.associateBy { it.id }
        fun entry(c: OttChannel): Entry {
            val o = old[c.id]
            val userName = o != null && base?.names?.get(c.id)?.let { it != o.name } == true
            val userGroup = o != null && base?.groups?.get(c.id)?.let { it != o.group } == true
            return Entry(c.id, if (userName) o!!.name else c.name, if (userGroup) o!!.group else c.groupTitle.ifBlank { defaultGroup },
                c.tvgId, c.logoUrl, c.epgId.ifBlank { c.tvgId })
        }
        val sortedIds = sorted.map { it.id }
        val order = if (restoreOrder || existing.isNullOrEmpty()) sortedIds
            else ChannelEdits.insertMissing(existing.map { it.channelId }.filter { it in fresh }, sortedIds)
        return order.mapNotNull { fresh[it]?.let(::entry) }
    }

    // ------------------------------------------------------------------ stan list

    private fun state(c: Context) = c.applicationContext.getSharedPreferences(STATE, Context.MODE_PRIVATE)

    /** Lista platformy włączona (domyślnie tak – pierwszy eksport rejestruje ją w menedżerze list). */
    fun isEnabled(c: Context, providerId: String) = !state(c).getBoolean("off:$providerId", false)

    /** Lista platformy w menedżerze list (po ścieżce pliku) albo null. */
    fun playlistFor(c: Context, providerId: String): PlaylistInfo? {
        val path = file(c, providerId).absolutePath
        return Playlists.all().firstOrNull { it.source == path }
    }

    /**
     * Włącza / wyłącza listę platformy w menedżerze list. Wyłączenie aktywnej listy – aktywna staje się pierwsza inna
     * (zachowanie jak przy usunięciu listy w Ustawieniach). Plik i edycje zostają.
     */
    suspend fun setEnabled(c: Context, plugin: OttProviderPlugin, on: Boolean): PlaylistInfo? {
        val app = c.applicationContext
        state(app).edit().putBoolean("off:${plugin.providerId}", !on).apply()
        return if (on) { if (file(app, plugin.providerId).exists()) register(app, plugin) else null }
        else { playlistFor(app, plugin.providerId)?.let { Playlists.remove(it.id) }; null }
    }

    private fun register(c: Context, plugin: OttProviderPlugin): PlaylistInfo {
        val path = file(c, plugin.providerId).absolutePath
        playlistFor(c, plugin.providerId)?.let { p ->
            if (p.name != plugin.displayName) { p.name = plugin.displayName; Playlists.update(p) }
            return p
        }
        return Playlists.add(plugin.displayName, path)
    }

    // ------------------------------------------------------------------ eksport

    /**
     * Pobiera kanały ([channels] – gotowe, np. tuż po zalogowaniu; null – [OttProviderPlugin.fetchChannelList]), sortuje,
     * scala z poprzednim plikiem i edycjami, zapisuje i (gdy włączona) rejestruje listę. Wywołanie z wątku głównego albo
     * dowolnego – pliki na Dispatchers.IO, edycje na wątku głównym.
     */
    suspend fun export(c: Context, plugin: OttProviderPlugin, channels: List<OttChannel>? = null, restoreOrder: Boolean = false): Result {
        val app = c.applicationContext
        val list = channels ?: plugin.fetchChannelList()
        if (list.isEmpty()) throw OttException("${plugin.displayName}: pusta lista kanałów")
        // lista pobrana z sesji portalu = sesja działa (znacznik „zalogowano” w Ustawieniach i na kafelku)
        if (channels == null && plugin is pl.iptv.tv.ottbridge.providers.BaseWebLoginProvider)
            runCatching { pl.iptv.tv.ottbridge.core.OttRuntime.vaultOrNull()?.update(plugin.providerId) { it.copy(verified = true) }; plugin.primeLoginState() }
        runCatching { TelemanChannelSorter.syncInBackground(app) }
        val pid = plugin.providerId
        val (entries, removed, added) = withContext(Dispatchers.IO) {
            val f = file(app, pid)
            val existing = if (f.exists()) runCatching { parse(pid, f.readText()) }.getOrNull() else null
            val base = runCatching { Baseline.fromJson(baseFile(app, pid).readText()) }.getOrNull()
            val sorted = TelemanChannelSorter.sort(list.distinctBy { it.id }, TelemanChannelSorter.canonical(app))
            val merged = merge(sorted, existing, base, plugin.displayName, restoreOrder)
            val oldIds = existing?.map { it.channelId }?.toSet() ?: emptySet()
            val newIds = merged.map { it.channelId }.toSet()
            writeAtomic(f, render(pid, merged))
            writeAtomic(baseFile(app, pid), Baseline(sorted.associate { it.id to it.name },
                sorted.associate { it.id to it.groupTitle.ifBlank { plugin.displayName } }).toJson())
            Triple(merged, (oldIds - newIds).size, if (existing == null) 0 else (newIds - oldIds).size)
        }
        return afterWrite(app, plugin, entries, removed, added, restoreOrder)
    }

    /** „Przywróć kolejność Teleman.pl”: plik w kolejności sortera (nazwy platformy do sortowania), bez sieci. */
    suspend fun restoreTelemanOrder(c: Context, plugin: OttProviderPlugin): Result {
        val app = c.applicationContext; val pid = plugin.providerId
        val entries = withContext(Dispatchers.IO) {
            val f = file(app, pid)
            if (!f.exists()) throw OttException("${plugin.displayName}: brak listy – najpierw zaloguj się i pobierz kanały")
            val cur = parse(pid, f.readText())
            val base = runCatching { Baseline.fromJson(baseFile(app, pid).readText()) }.getOrNull()
            val byId = cur.associateBy { it.channelId }
            val sorted = TelemanChannelSorter.sortBy(cur, TelemanChannelSorter.canonical(app)) { base?.names?.get(it.channelId) ?: it.name }
            val out = sorted.map { byId.getValue(it.channelId) }
            writeAtomic(f, render(pid, out))
            out
        }
        return afterWrite(app, plugin, entries, 0, 0, restoreOrder = true)
    }

    private val refreshScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    private suspend fun afterWrite(app: Context, plugin: OttProviderPlugin, entries: List<Entry>, removed: Int, added: Int,
                                   restoreOrder: Boolean): Result {
        val pid = plugin.providerId
        val keys = entries.map { uri(pid, it.channelId) }
        val playlist = onMain {
            Repository.mergeExternalEdits(prefix(pid), keys, restoreOrder)
            if (isEnabled(app, pid)) register(app, plugin) else null
        }
        if (playlist != null) {
            // aktywna lista odświeżana w tle – wczytywanie dużej listy (blokada listy przy trwającym odświeżaniu) nie wstrzymuje
            // zakończenia logowania („cały czas pobiera listę”)
            if (Prefs.activePlaylist == playlist.id) refreshScope.launch {
                runCatching { Repository.loadPlaylist(playlist.source) }.onFailure { Log.w(TAG, "Odświeżenie aktywnej listy ${plugin.displayName}", it) }
            }
            else Repository.dropPlaylistCache(playlist.id)
        }
        return Result(entries.size, added, removed, playlist?.id, file(app, pid))
    }

    /** Wątek główny bez przełączania, gdy już na nim jesteśmy (runBlocking w testach na wątku głównym nie zakleszcza). */
    private suspend fun <T> onMain(block: () -> T): T =
        if (Looper.myLooper() == Looper.getMainLooper()) block() else withContext(Dispatchers.Main) { block() }

    private fun writeAtomic(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "rename ${f.name}" } }
    }
}
