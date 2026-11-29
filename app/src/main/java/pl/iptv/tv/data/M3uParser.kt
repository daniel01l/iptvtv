package pl.iptv.tv.data

import java.io.BufferedReader
import java.io.Reader

object M3uParser {
    private val attrRegex = Regex("""([A-Za-z0-9_\-]+)=(?:"([^"]*)"|'([^']*)'|([^\s,"]+))""")

    fun parseAttrs(s: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (m in attrRegex.findAll(s)) {
            val v = m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: ""
            map[m.groupValues[1].lowercase()] = v.trim()
        }
        return map
    }

    /** Zwraca nazwę kanału: tekst po pierwszym przecinku poza cudzysłowami. */
    private fun extractName(line: String): String {
        var inQuote = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuote = !inQuote
            else if (c == ',' && !inQuote) return line.substring(i + 1).trim()
        }
        return ""
    }

    /** Liczniki pozycji źródła (wszystkich – także pominiętych przez zakres). */
    class Stats { var live = 0; var vod = 0; var skipped = 0 }

    /** Co ile pozycji parser zgłasza postęp ([parse] `onEntry`). */
    const val BATCH = 1000

    private val VIDEO_EXT = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "wmv", "flv", "mpg", "mpeg", "divx", "xvid")
    private val VOD_TYPES = setOf("movie", "movies", "vod", "film", "series", "serial", "episode", "show", "tvshow")
    private val LIVE_TYPES = setOf("live", "stream", "channel")
    private val VOD_GROUP = Regex("""\b(vod|filmy?|movies?|seriale?|series|kino|cinema)\b""", RegexOption.IGNORE_CASE)

    /**
     * Pozycja jednoznacznie VOD (jak [M3uVod.isStrongVod], ale bez tworzenia obiektu kanału): `tvg-type` filmu / serialu, ścieżka
     * `/movie/`, `/series/`, `/vod/`, adres serialu Xtream albo plik wideo (.mp4, .mkv, .avi, .mov, .m4v…).
     */
    fun isStrongVod(url: String, type: String): Boolean {
        if (type.isNotEmpty()) { val t = type.lowercase(); if (t in LIVE_TYPES) return false; if (t in VOD_TYPES) return true }
        if (url.startsWith(Xtream.SERIES_SCHEME)) return true
        val u = url.substringBefore('|').substringBefore('?')
        if (u.contains("/movie/", true) || u.contains("/series/", true) || u.contains("/vod/", true)) return true
        val dot = u.lastIndexOf('.')
        return dot > u.lastIndexOf('/') && u.substring(dot + 1).lowercase() in VIDEO_EXT
    }

    /** Pozycja z grupy VOD („VOD”, „Filmy”, „Seriale”, „Movies”, „Series”) bez adresu strumienia na żywo – trafia też do zakresu VOD. */
    private fun isGroupVod(url: String, group: String): Boolean {
        val u = url.substringBefore('|').substringBefore('?')
        return !u.endsWith(".ts", true) && !u.contains(".m3u8", true) && VOD_GROUP.containsMatchIn(group)
    }

    fun parse(text: String): Playlist = parse(text.reader())

    /**
     * Strumieniowy parser listy. [scope] – które pozycje stają się kanałami (pominięte nie tworzą obiektów i nie parsują atrybutów –
     * „Tylko Live TV” na liście z 200 000 filmów zajmuje pamięć samych kanałów); [collect] = false – samo policzenie Live / VOD
     * ([stats]) do wykrycia listy mieszanej; [onEntry] – co [BATCH] pozycji (postęp, przerwanie korutyny).
     * Powtarzające się napisy (grupa, typ, gatunek, nagłówki) są współdzielone, uszkodzone wiersze – pomijane.
     */
    fun parse(reader: Reader, scope: PlaylistScope = PlaylistScope.ALL, stats: Stats? = null, collect: Boolean = true,
              onEntry: ((live: Int, vod: Int) -> Unit)? = null): Playlist {
        val br = if (reader is BufferedReader) reader else BufferedReader(reader, 64 * 1024)
        val channels = ArrayList<Channel>()
        val epgUrls = ArrayList<String>()
        var header: Map<String, String> = emptyMap()
        val st = stats ?: Stats()

        var extinf: String? = null
        var extGroup = ""
        var ua = ""
        var ref = ""
        val seen = HashSet<String>()
        val dup = HashMap<String, Int>()
        val pool = HashMap<String, String>()
        fun share(s: String): String = if (s.isEmpty()) "" else pool.getOrPut(s) { s }
        var total = 0

        while (true) {
            val line = (br.readLine() ?: break).trim().removePrefix("﻿")
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXTM3U", true) -> {
                    header = parseAttrs(line)
                    listOf("url-tvg", "x-tvg-url", "tvg-url").forEach { k ->
                        header[k]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                            ?.let { epgUrls.addAll(it) }
                    }
                }
                line.startsWith("#EXTINF", true) -> extinf = line
                line.startsWith("#EXTGRP:", true) -> extGroup = line.substring(8).trim()
                line.startsWith("#EXTVLCOPT:", true) -> {
                    val opt = line.substring(11).trim()
                    when {
                        opt.startsWith("http-user-agent=", true) -> ua = opt.substringAfter('=')
                        opt.startsWith("http-referrer=", true) -> ref = opt.substringAfter('=')
                    }
                }
                line.startsWith("#") -> {}
                // wiersz bez #EXTINF, który nie jest adresem (strona HTML, JSON, śmieci binarne) – pomijany
                extinf == null && (line[0] == '<' || line[0] == '{' || line[0] == '[' || (!line.contains("://") && line[0] != '/')) -> st.skipped++
                else -> {
                    val inf = extinf
                    // atrybuty parsowane dopiero, gdy są potrzebne (typ – gdy wiersz go zawiera; reszta – tylko dla pozycji w zakresie)
                    var parsed: Map<String, String>? = null
                    var name = ""
                    fun attrs(): Map<String, String> {
                        parsed?.let { return it }
                        val m = if (inf == null) emptyMap() else {
                            name = extractName(inf)
                            parseAttrs(if (name.isEmpty()) inf else inf.substringBefore(",$name"))
                        }
                        parsed = m
                        return m
                    }
                    val type = if (inf != null && inf.contains("type=", true)) (attrs()["tvg-type"] ?: attrs()["type"] ?: "") else ""
                    val strong = isStrongVod(line, type)
                    if (strong) st.vod++ else st.live++
                    val keep = collect && when (scope) {
                        PlaylistScope.ALL -> true
                        PlaylistScope.LIVE -> !strong
                        PlaylistScope.VOD -> strong || isGroupVod(line, attrs()["group-title"] ?: extGroup)
                    }
                    if (keep) {
                        val at = attrs()
                        val days = (at["catchup-days"] ?: at["tvg-rec"] ?: at["timeshift"]
                            ?: header["catchup-days"] ?: header["tvg-rec"] ?: "0").toIntOrNull() ?: 0
                        var ctype = at["catchup"] ?: at["catchup-type"] ?: header["catchup"] ?: ""
                        if (ctype.isEmpty() && (at["tvg-rec"] ?: at["timeshift"] ?: "0") != "0") ctype = "default"
                        val chName = name.ifEmpty { at["tvg-name"] ?: "Kanał ${channels.size + 1}" }
                        val n = if (seen.add(line)) 0 else (dup[line] ?: 0) + 1
                        if (n > 0) dup[line] = n
                        val tvgName = at["tvg-name"] ?: ""
                        channels += Channel(
                            key = if (n == 0) line else "$line#$n",
                            number = channels.size + 1,
                            name = chName,
                            url = line,
                            group = share((at["group-title"] ?: extGroup).ifEmpty { "Inne" }),
                            tvgId = at["tvg-id"] ?: "",
                            tvgName = if (tvgName == chName) chName else tvgName,
                            logo = at["tvg-logo"] ?: at["logo"] ?: "",
                            catchupType = share(ctype),
                            catchupSource = share(at["catchup-source"] ?: header["catchup-source"] ?: ""),
                            catchupDays = if (days == 0 && ctype.isNotEmpty()) 7 else days,
                            userAgent = share(ua.ifEmpty { at["http-user-agent"] ?: at["user-agent"] ?: "" }),
                            referrer = share(ref.ifEmpty { at["http-referrer"] ?: at["referrer"] ?: "" }),
                            tvgType = share(at["tvg-type"] ?: at["type"] ?: ""),
                            genre = share(at["tvg-genre"] ?: at["genre"] ?: at["category"] ?: ""),
                        )
                    }
                    extinf = null; extGroup = ""; ua = ""; ref = ""
                    if (++total % BATCH == 0) onEntry?.invoke(st.live, st.vod)
                }
            }
        }
        onEntry?.invoke(st.live, st.vod)
        return Playlist(channels, epgUrls.distinct())
    }
}
