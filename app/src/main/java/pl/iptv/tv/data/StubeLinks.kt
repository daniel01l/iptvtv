package pl.iptv.tv.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * (7.39) STube → „Dla Ciebie” → „Moje linki”: zapisane ręcznie (pole + wklejenie ze schowka) albo przesłane z telefonu adresy
 * YouTube – kanały (`youtube.com/@nazwa`, `/channel/UC…`, `/c/…`, `/user/…`), playlisty (`playlist?list=PL…`) i składanki „Mix”
 * (`watch?v=…&list=RD…`, `playlist?list=RD…`). (Po 7.40) Playlisty prywatne i listy konta „Do obejrzenia” (`list=WL`) / „Polubione”
 * (`list=LL`) – przez połączoną sesję YouTube ([YtSession.playlist]). Bez logowania: tytuł, miniatura i filmy przez ekstraktor STube ([YtKeyless]).
 * Lista w ustawieniach ([Prefs.stubeLinks] – JSON, najnowsze pierwsze, do [MAX]); filmy źródła w pamięci [YtKeyless] (10 min).
 */
object StubeLinks {
    const val KIND_CHANNEL = "channel"; const val KIND_PLAYLIST = "playlist"; const val KIND_MIX = "mix"
    const val MAX = 60
    const val ADD_LABEL = "+ Dodaj link YouTube"
    const val EMPTY_TEXT = "Brak zapisanych linków – dodaj kanał, playlistę albo składankę „Mix” przyciskiem „+ Dodaj link YouTube”."

    /** Zapisane źródło: [ref] – adres kanału albo identyfikator playlisty / składanki; [video] – film startowy składanki. */
    data class Link(val id: String, val kind: String, val ref: String, val title: String, val thumb: String = "", val video: String = "", val addedAt: Long = 0) {
        val kindLabel get() = when (kind) { KIND_CHANNEL -> "Kanał"; KIND_MIX -> "Składanka Mix"; else -> "Playlista" }
        /** Adres do otwarcia / udostępnienia. */
        val url get() = when (kind) {
            KIND_CHANNEL -> ref
            KIND_MIX -> if (video.isNotBlank()) "https://www.youtube.com/watch?v=$video&list=$ref" else "https://www.youtube.com/playlist?list=$ref"
            else -> "https://www.youtube.com/playlist?list=$ref"
        }
    }

    /** Rozpoznany adres (przed pobraniem tytułu). */
    data class Parsed(val kind: String, val ref: String, val video: String = "")

    private val LIST = Regex("""[?&]list=(WL|LL|[A-Za-z0-9_-]{10,})(?![A-Za-z0-9_-])""")
    private val VIDEO = Regex("""(?:[?&]v=|youtu\.be/)([A-Za-z0-9_-]{11})""")
    private val CHANNEL = Regex("""(?:https?://)?(?:www\.|m\.|music\.)?youtube\.com/(@[^/?#\s]+|channel/UC[A-Za-z0-9_-]{10,}|c/[^/?#\s]+|user/[^/?#\s]+)""", RegexOption.IGNORE_CASE)

    /**
     * Rodzaj adresu: składanka (lista `RD…`), playlista (inna lista), kanał; null – to nie jest kanał / playlista YouTube
     * (np. sam film bez listy). Z wklejonego tekstu brany jest pierwszy adres.
     */
    fun classify(text: String): Parsed? {
        val t = text.trim()
        val url = StubeImport.urlIn(t) ?: t.takeIf { it.contains("youtube.com/", true) || it.startsWith("@") } ?: return null
        if (!url.contains("youtu", true) && !url.startsWith("@")) return null
        LIST.find(url)?.groupValues?.get(1)?.let { list ->
            return if (list.startsWith("RD")) Parsed(KIND_MIX, list, VIDEO.find(url)?.groupValues?.get(1).orEmpty()) else Parsed(KIND_PLAYLIST, list)
        }
        if (url.startsWith("@") && url.length > 2 && !url.contains(' ')) return Parsed(KIND_CHANNEL, "https://www.youtube.com/$url")
        CHANNEL.find(url)?.groupValues?.get(1)?.let { return Parsed(KIND_CHANNEL, "https://www.youtube.com/" + it.trimEnd('/')) }
        return null
    }

    private fun decode(json: String): List<Link> = runCatching {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Link(it.optString("id"), it.optString("kind"), it.optString("ref"), it.optString("title"), it.optString("thumb"), it.optString("video"), it.optLong("at"))
        }.filter { it.id.isNotBlank() && it.ref.isNotBlank() }
    }.getOrDefault(emptyList())

    private fun encode(l: List<Link>): String = JSONArray().apply {
        l.forEach { put(JSONObject().put("id", it.id).put("kind", it.kind).put("ref", it.ref).put("title", it.title).put("thumb", it.thumb).put("video", it.video).put("at", it.addedAt)) }
    }.toString()

    /** Zmiana listy (ekran odświeża siatkę). */
    @Volatile var version = 0; private set

    fun all(): List<Link> = decode(runCatching { Prefs.stubeLinks }.getOrDefault(""))
    fun byId(id: String) = all().firstOrNull { it.id == id }
    private fun store(l: List<Link>) { Prefs.stubeLinks = encode(l.take(MAX)); version++ }

    private fun idOf(p: Parsed) = p.kind + ":" + p.ref.substringAfter("youtube.com/").lowercase()

    /** Już zapisany adres (ten sam kanał / lista). */
    fun find(p: Parsed): Link? = all().firstOrNull { it.id == idOf(p) }

    /**
     * Pobranie tytułu i miniatury źródła (w tle) i zapis na początku listy; istniejący wpis – odświeżony w miejscu.
     * Błąd sieci / nieistniejące źródło → [YtException].
     */
    suspend fun add(p: Parsed): Link {
        val fresh = resolve(p)
        val l = all().toMutableList()
        val i = l.indexOfFirst { it.id == fresh.id }
        if (i >= 0) l[i] = fresh.copy(addedAt = l[i].addedAt) else l.add(0, fresh)
        store(l)
        return fresh
    }

    /** Tytuł i miniatura z YouTube (kanał – nazwa i awatar; playlista / składanka – nazwa i miniatura pierwszego filmu). */
    suspend fun resolve(p: Parsed): Link = when (p.kind) {
        KIND_CHANNEL -> YtKeyless.channel(p.ref, force = true).let { c ->
            if (c.name.isBlank() && c.videos.isEmpty()) throw YtException("Nie znaleziono kanału")
            Link(idOf(p), p.kind, p.ref, c.name.ifBlank { p.ref.substringAfterLast('/') }, c.avatar, addedAt = System.currentTimeMillis())
        }
        else -> YtKeyless.playlistCached(p.ref, force = true).let { (name, vids) ->
            if (vids.isEmpty()) throw YtException("Lista jest pusta albo niedostępna")
            Link(idOf(p), p.kind, p.ref, name.ifBlank { if (p.kind == KIND_MIX) "Mix" else "Playlista" }, vids.first().thumb, p.video.ifBlank { vids.first().id }, System.currentTimeMillis())
        }
    }

    suspend fun refresh(id: String): Link? = byId(id)?.let { add(Parsed(it.kind, it.ref, it.video)) }

    fun remove(id: String) { store(all().filter { it.id != id }) }

    /** Filmy źródła: kanał – od najnowszych; playlista / składanka – w kolejności listy. */
    suspend fun videos(l: Link, force: Boolean = false): List<YtVideo> =
        if (l.kind == KIND_CHANNEL) YtKeyless.channel(l.ref, force).videos else YtKeyless.playlistCached(l.ref, force).second

    // ---------------- link przesłany z telefonu ----------------

    /** Ostatnio przesłany z telefonu adres kanału / playlisty / składanki – STube proponuje zapis w „Moje linki”. */
    @Volatile var pending: Parsed? = null; private set
    @Volatile var onPending: (() -> Unit)? = null
    fun offer(text: String): Boolean { val p = classify(text) ?: return false; pending = p; onPending?.invoke(); return true }
    fun takePending(): Parsed? = pending.also { pending = null }
}
