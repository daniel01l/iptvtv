package pl.iptv.tv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Przedział czasowy (dekada) – wskazówka w zapytaniach („80s”, „lata 80”). */
enum class DecadeRange(val id: String, val label: String, val short: String, val pl: String) {
    D70S("70s", "Lata 70.", "70.", "lata 70"),
    D80S("80s", "Lata 80.", "80.", "lata 80"),
    D90S("90s", "Lata 90.", "90.", "lata 90"),
    D2000S("2000s", "Lata 2000.", "2000.", "lata 2000"),
    D2010S("2010s", "Lata 2010.", "2010.", "lata 2010"),
    D2020S("2020s", "Lata 2020.", "2020.", "lata 2020"),
}

/**
 * Szablon okazji / nastroju: domyślne gatunki ([genres] – nazwy z [StubePlaylistGeneratorEngine.GENRES]) i dekady, gdy użytkownik
 * nie wybrał własnych, oraz zapytania o charakterze brzmienia ([queries]); [polish] – gatunki szukane w polskiej odmianie.
 */
enum class OccasionPreset(val label: String, val genres: Set<String>, val queries: List<String>,
                          val decades: Set<DecadeRange> = emptySet(), val polish: Boolean = false) {
    IMPREZA("Impreza", setOf("Pop", "Elektronika/Dance"), listOf("party songs official video", "imprezowe hity teledysk", "dance party songs")),
    TRENING("Trening", setOf("Elektronika/Dance", "Hip-Hop/Rap", "Rock"), listOf("workout songs official video", "gym motivation songs", "muzyka na trening teledysk")),
    AUTO("W trasę (auto)", setOf("Pop", "Rock"), listOf("road trip songs official video", "driving songs", "piosenki do auta teledysk")),
    RELAKS("Relaks", setOf("Jazz/Chill", "R&B/Soul"), listOf("relaxing songs official video", "chill acoustic songs", "spokojne piosenki teledysk")),
    SKUPIENIE("Skupienie", setOf("Klasyczna", "Jazz/Chill"), listOf("focus music instrumental piece", "study piano pieces", "calm instrumental songs")),
    POLSKIE_HITY("Polskie hity", setOf("Pop", "Rock", "Polski Rap"), listOf("polskie hity teledysk", "polskie przeboje teledysk", "polskie piosenki official video"), polish = true),
    RETRO_80_90("Retro 80/90", setOf("Pop", "Rock", "Elektronika/Dance"), listOf("80s songs official video", "90s songs official video", "przeboje lat 80 teledysk", "przeboje lat 90 teledysk"),
        decades = setOf(DecadeRange.D80S, DecadeRange.D90S)),
}

/** Proporcja „baza : odkrycia”; [baseShare] – część listy ze wskazanych wykonawców / utworów. */
enum class DiscoveryRatio(val label: String, val baseShare: Double) {
    EXACT_ONLY("Tylko wskazani", 1.0),
    BALANCED("Zbalansowany (60 / 40)", 0.6),
    DISCOVERY("Odkrywanie (30 / 70)", 0.3),
}

/**
 * (7.35) Pochodzenie utworów: [MIXED] – bez ograniczeń, [POLISH] – zapytania w polskiej odmianie i odsiew wykonawców spoza
 * polskich wyników, [FOREIGN] – zapytania ogólne bez utworów rozpoznanych jako polskie ([StubePlaylistGeneratorEngine.looksPolish]).
 * Wskazani wykonawcy / utwory bazowe nie są filtrowani (wybór użytkownika).
 */
enum class TrackOrigin(val label: String) { MIXED("Mieszane"), POLISH("Polskie"), FOREIGN("Zagraniczne") }

/** Utwór bazowy: tytuł i (opcjonalnie) wykonawca; [videoId] – znany film (szybki chip z historii STube). */
data class StubeTrackSeed(val title: String, val artist: String = "", val videoId: String = "") {
    val label: String get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" – ")

    companion object {
        /** „Wykonawca – Tytuł” (myślnik / półpauza ze spacjami) albo sam tytuł. */
        fun parse(text: String): StubeTrackSeed {
            val t = text.trim()
            val m = Regex("""\s[-–—]\s""").find(t) ?: return StubeTrackSeed(t)
            return StubeTrackSeed(t.substring(m.range.last + 1).trim(), t.substring(0, m.range.first).trim())
        }
    }
}

/** Kryteria Kreatora playlisty („Mix na okazję”) – dowolna kombinacja; puste ([isEmpty]) nie dają listy. */
data class PlaylistGeneratorCriteria(
    val occasionPreset: OccasionPreset? = null,
    val seedArtists: List<String> = emptyList(),
    val seedTracks: List<StubeTrackSeed> = emptyList(),
    val genres: Set<String> = emptySet(),
    val decades: Set<DecadeRange> = emptySet(),
    val discoveryRatio: DiscoveryRatio = DiscoveryRatio.BALANCED,
    val preferStudioVersions: Boolean = true,
    val targetCount: Int = 40,
    val origin: TrackOrigin = TrackOrigin.MIXED,
) {
    val isEmpty: Boolean get() = occasionPreset == null && seedArtists.isEmpty() && seedTracks.isEmpty() && genres.isEmpty() && decades.isEmpty() && origin == TrackOrigin.MIXED
    val hasSeeds: Boolean get() = seedArtists.isNotEmpty() || seedTracks.isNotEmpty()
}

/** Utwór wygenerowanej listy: [source] – skąd pochodzi (podpis w podglądzie), [base] – ze wskazanych, [artist] – klucz wykonawcy. */
data class GeneratedTrack(val video: YtVideo, val source: String, val base: Boolean, val artist: String)

/** Wynik: [tracks] – playlista, [spare] – zapas na wymianę pojedynczych utworów, [error] – komunikat zamiast listy. */
class GeneratedPlaylist(val criteria: PlaylistGeneratorCriteria, val tracks: List<GeneratedTrack>, val spare: List<GeneratedTrack>, val error: String? = null) {
    val ok: Boolean get() = error == null && tracks.isNotEmpty()
}

/**
 * (Po 7.33) Silnik Kreatora playlisty STube: z kryteriów ([PlaylistGeneratorCriteria]) układa listę utworów.
 *
 * Kandydaci – równolegle na `Dispatchers.IO`, najwyżej [PARALLEL] zapytań naraz ([Semaphore]): wyszukiwanie bez klucza
 * ([YtKeyless.search], zapasowo API), utwory z wyszukiwarki muzycznej ([YtKeyless.searchItems]) i propozycje „po utworze”
 * ([YtKeyless.related]) dla podobnych wykonawców. Każde źródło to osobny „koszyk” (wykonawca, utwór bazowy, gatunek × dekada,
 * okazja, podobni do…). Filtry: bez transmisji, składanek, vlogów i długich wideo ([StubeMixes.isNonTrack]); wersje studyjne –
 * bez live / koncertów / coverów / karaoke / reakcji / wersji godzinnych / slowed ([isNonStudio]).
 *
 * Układanie ([assemble], czysta funkcja): koszyki bazowe i „odkrycia” przeplatane Round-Robin z usuwaniem duplikatów po id filmu
 * i po znormalizowanym tytule ([trackKey]), udział bazy wg [DiscoveryRatio], na końcu rozsunięcie wykonawców ([spread]) –
 * dwa utwory jednego artysty nie stoją obok siebie, o ile na liście jest ktoś inny.
 * Dekady i gatunki są wskazówką zapytań (YouTube nie podaje roku wydania utworu) – nie twardym filtrem.
 */
object StubePlaylistGeneratorEngine {
    /** Gatunek kreatora: nazwa na chipie, fraza zapytania (ogólna i polska odmiana dla szablonu „Polskie hity”). */
    data class Genre(val name: String, val term: String, val termPl: String)

    val GENRES = listOf(
        Genre("Pop", "pop", "polski pop"),
        Genre("Rock", "rock", "polski rock"),
        Genre("Hip-Hop/Rap", "hip hop rap", "polski hip hop"),
        Genre("Elektronika/Dance", "dance electronic", "polska muzyka klubowa"),
        Genre("Polski Rap", "polski rap", "polski rap"),
        Genre("R&B/Soul", "r&b soul", "polskie r&b soul"),
        Genre("Metal", "metal", "polski metal"),
        Genre("Jazz/Chill", "jazz chill", "polski jazz"),
        Genre("Klasyczna", "classical music", "muzyka klasyczna"),
    )
    val COUNTS = listOf(20, 40, 75)

    const val PARALLEL = 3
    const val QUERY_TIMEOUT_MS = 12_000L
    /** Najwięcej koszyków „gatunek × dekada” w jednym przebiegu (każdy to 1–2 zapytania). */
    const val MAX_STYLE_BUCKETS = 12
    /** Najwięcej filmów-zalążków „podobni do…” (każdy to jedno zapytanie o propozycje). */
    const val MAX_RELATED = 8
    /** Odkrycia: tyle utworów jednego wykonawcy w pierwszej kolejności (kolejne dopiero, gdy brakuje innych). */
    const val DISC_PER_ARTIST = 2
    /** Rodzaj zapisanej playlisty w [ImportedPlaylist.kind] (ta sama tabela i biblioteka co playlisty przesłane z telefonu). */
    const val KIND = "gen"
    const val EMPTY_CRITERIA = "Wybierz okazję, wykonawcę, utwór, gatunek albo dekadę"
    const val NOTHING_FOUND = "Nie znaleziono utworów dla tych kryteriów – zmień wybór albo sprawdź połączenie z siecią"

    // ---------- filtry i klucze (czyste funkcje) ----------

    private val NON_STUDIO = Regex("""(?i)\(live|live\)|\[live|[-–—] live\b|\blive (at|in|from|on|version|session|performance|w|z)\b|\blive$|na żywo|concert|koncert|\bcovers?\b|karaoke|reaction|reakcj|\b\d+ ?(hours?|godzin\w*|h)\b|slowed|reverb|sped ?up|nightcore|8d audio""")
    private val TITLE_NOISE = Regex("""(?i)\(.*?\)|\[.*?]|[-–—]\s*(\d{4}\s*)?remaster.*|official\s*(music\s*)?(video|audio)|teledysk|\blyrics?\b|\b(hd|hq|4k)\b|\b(ft|feat)\b\.?.*""")
    private val SEP = Regex("""\s[-–—]\s""")

    /**
     * (7.35) Film o piosence zamiast piosenki – odrzucany zawsze (także bez „Tylko wersje studyjne”): reakcje, recenzje, analizy,
     * omówienia tekstu, lekcje i chwyty, kulisy, zapowiedzi, parodie, rankingi, zestawienia, wywiady, układy taneczne, gameplaye.
     */
    private val NOT_SONG = Regex("""(?i)\breact(s|ing|ion|ions)?\b|\breakcj\w*|\breaguj\w*|first time (hearing|listening|reaction)|pierwszy raz (słucham|slucham|słyszę)|\bocenia\w*|\brecenzj\w*|\breview\b|\banaliz\w*|\banalysis\b|\bbreakdown\b|\bexplained\b|meaning of|znaczenie (tekstu|piosenki)|o czym jest|\binterpretacj\w*|making of|behind the scenes|\bkulisy\b|\bbackstage\b|\bteaser\b|\bzapowied[zź]\b|\bsnippet\b|\bpreview\b|\btrailer\b|\bparod\w+|\branking\b|\btop ?\d+\b|\bversus\b|\btutorial\b|\blesson\b|\blekcj\w*|how to (play|sing|dance)|jak (zagra[cć]|za[sś]piewa[cć]|zata[nń]czy[cć])|\bchwyty\b|\bakordy\b|\bchords\b|(drum|guitar|piano|bass|violin|sax\w*|ukulele|fingerstyle|instrumental|dance) cover|\bchoreograph\w*|\bchoreografi\w*|dance (practice|tutorial)|\bmashup\b|\bmedley\b|\bpodcast\b|\bwywiad\b|\binterview\b|\bgameplay\b|\bvlog\w*|#shorts|\btiktok\b|\bcompilation\b|\bskładank\w*|\bquiz\b|zgadnij|guess the|\bchallenge\b|\bprank\b|\bunboxing\b|\bodcinek\b|\bepisode\b|\bdokument\w*|\bdocumentary\b|historia (zespołu|piosenki|utworu)|story of|\bcommentary\b|\bkomentarz\b|\bfan ?made\b|\bai cover\b""")
    private val NOT_SONG_CHANNEL = Regex("""(?i)\breact(s|ion|ions)?\b|\breakcj\w*|\brecenzj\w*|\breviews?\b|\bpodcast\b|\btutorials?\b|\blessons?\b|\bkaraoke\b""")

    /** Film, który nie jest piosenką (reakcja, recenzja, lekcja, kulisy…) – po tytule albo nazwie kanału. */
    fun isNotSong(title: String, channel: String = ""): Boolean = NOT_SONG.containsMatchIn(title) || NOT_SONG_CHANNEL.containsMatchIn(channel)

    private val PL_CHARS = Regex("[ąćęłńóśźżĄĆĘŁŃÓŚŹŻ]")
    private val PL_WORDS = Regex("""(?i)\b(teledysk|oficjaln\w+|tekst|piosenk\w*|nie|się|jest|jak|dla|moja|moje|mój|twoja|twoje|kocham|miłość|serce|życie|polsk\w+|disco polo|gdy|kiedy|tylko|jeszcze|będzie|chcę|wszystko|zawsze|nigdy|bez ciebie|do mnie|na zawsze)\b""")

    /** Utwór rozpoznany jako polski: polskie znaki albo typowe polskie słowa w tytule / nazwie kanału (heurystyka – YouTube nie podaje języka). */
    fun looksPolish(title: String, channel: String = ""): Boolean =
        PL_CHARS.containsMatchIn(title) || PL_CHARS.containsMatchIn(channel) || PL_WORDS.containsMatchIn(title)

    /** Nagranie niestudyjne: live, koncert, cover, karaoke, reakcja, wersja godzinna, slowed / sped up. */
    fun isNonStudio(title: String): Boolean = NON_STUDIO.containsMatchIn(title)

    /** Same litery i cyfry małymi literami (porównywanie nazw i tytułów). */
    fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Znormalizowany tytuł utworu: bez nawiasów, dopisków „official video” / „lyrics” / „feat.” / „remastered”; tytuł bez
     * „Wykonawca – ” dostaje wykonawcę z kanału – ten sam utwór z kanału artysty i z kanału „– Topic” ma zwykle ten sam klucz.
     */
    fun trackKey(v: YtVideo): String {
        val t = v.title.replace(TITLE_NOISE, " ")
        return norm(if (SEP.containsMatchIn(t)) t else StubeMixes.artistKey(v.channel) + " " + t).ifEmpty { v.id }
    }

    /** Klucz wykonawcy filmu: część tytułu przed „ – ” albo kanał (bez „- Topic” / VEVO); nieznany – id filmu (zawsze „inny”). */
    fun artistOf(v: YtVideo): String {
        val fromTitle = SEP.find(v.title)?.let { v.title.substring(0, it.range.first) }?.takeIf { it.trim().length in 2..45 }
        return norm(fromTitle ?: StubeMixes.artistKey(v.channel)).ifEmpty { v.id }
    }

    /** Nazwa wykonawcy do pokazania (szybkie chipy z historii): z tytułu „Wykonawca – Tytuł” albo z nazwy kanału. */
    fun displayArtist(title: String, channel: String): String? {
        val fromTitle = SEP.find(title)?.let { title.substring(0, it.range.first).trim() }?.takeIf { it.length in 2..40 }
        return (fromTitle ?: channel.trim().removeSuffix("- Topic").removeSuffix("VEVO").trim()).ifBlank { null }
    }

    private fun usable(v: YtVideo): Boolean {
        if (v.id.isBlank() || v.duration == "P0D" || StubeMixes.isNonTrack(v) || isNotSong(v.title, v.channel)) return false
        val sec = StubeMixes.durationSec(v.duration)
        return sec == 0 || sec >= 60                                     // bez krótkich form (shorts, zapowiedzi)
    }

    // ---------- nazwa playlisty ----------

    private fun plural(n: Int, one: String, few: String, many: String) =
        if (n == 1) one else if (n % 10 in 2..4 && n % 100 !in 12..14) few else many

    fun countLabel(n: Int) = "$n " + plural(n, "utwór", "utwory", "utworów")

    fun decadesLabel(d: Set<DecadeRange>): String? {
        val s = d.sortedBy { it.ordinal }
        return when (s.size) {
            0 -> null
            1 -> s[0].label
            2 -> "Lata ${s[0].short} i ${s[1].short}"
            else -> "Lata ${s.first().short}–${s.last().short}"
        }
    }

    /** Automatyczna nazwa, np. „Mix: Impreza • Lata 90. • 40 utworów” albo „Mix: Queen, ABBA +2 • Rock • 20 utworów”. */
    fun autoName(c: PlaylistGeneratorCriteria, count: Int): String {
        val who = (c.seedArtists + c.seedTracks.map { it.title }).filter { it.isNotBlank() }
        val parts = listOfNotNull(
            c.occasionPreset?.label,
            c.origin.takeIf { it != TrackOrigin.MIXED }?.label,
            who.takeIf { it.isNotEmpty() }?.let { it.take(2).joinToString(", ") { n -> n.take(24) } + (if (it.size > 2) " +${it.size - 2}" else "") },
            c.genres.takeIf { it.isNotEmpty() }?.let { g -> g.take(2).joinToString(", ") + (if (g.size > 2) " +${g.size - 2}" else "") },
            decadesLabel(c.decades),
            countLabel(count),
        )
        return "Mix: " + parts.joinToString(" • ")
    }

    // ---------- historia STube (szybkie chipy) ----------

    /** Ostatnio słuchani wykonawcy (historia oglądania – tylko muzyka), od najnowszych, bez powtórzeń. */
    suspend fun recentArtists(limit: Int = 10): List<String> =
        StubeHistory.watched(150).filter { StubeMixes.isTrack(it.toVideo()) }.mapNotNull { displayArtist(it.title, it.channel) }
            .distinctBy(::norm).take(limit)

    /** Ostatnio słuchane utwory jako gotowe utwory bazowe (ze znanym id filmu). */
    suspend fun recentTracks(limit: Int = 8): List<StubeTrackSeed> =
        StubeHistory.watched(150).filter { StubeMixes.isTrack(it.toVideo()) }.distinctBy { trackKey(it.toVideo()) }.take(limit).map { p ->
            val m = SEP.find(p.title)
            if (m != null) StubeTrackSeed(p.title.substring(m.range.last + 1).replace(TITLE_NOISE, " ").trim().ifBlank { p.title }, p.title.substring(0, m.range.first).trim(), p.videoId)
            else StubeTrackSeed(p.title.replace(TITLE_NOISE, " ").trim().ifBlank { p.title }, displayArtist("", p.channel).orEmpty(), p.videoId)
        }

    // ---------- źródła kandydatów ----------

    /** Koszyk kandydatów: [fetches] – zapytania (każde osobno pod semaforem), [accept] – filtr wyników, [artist] – stały klucz wykonawcy. */
    private class Source(val label: String, val base: Boolean, val artist: String?, val accept: (YtVideo) -> Boolean,
                         val fetches: List<suspend () -> List<YtVideo>>) {
        var items: List<YtVideo> = emptyList()
        fun tracks() = items.map { GeneratedTrack(it, label, base, artist ?: artistOf(it)) }
    }

    private suspend fun guarded(block: suspend () -> List<YtVideo>): List<YtVideo> = try {
        withTimeoutOrNull(QUERY_TIMEOUT_MS) { block() }.orEmpty()
    } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }

    private suspend fun videos(q: String): List<YtVideo> = guarded {
        try { YtKeyless.search(q) } catch (e: YtException) { if (YouTubeRepository.publicAvailable) YouTubeRepository.search(q) else throw e }
    }

    /** Utwory z wyszukiwarki muzycznej (wersje albumowe – kanały wykonawców). */
    private suspend fun songs(q: String): List<YtVideo> = guarded {
        YtKeyless.searchItems(q, StubeSearch.Filter.MUSIC).mapNotNull { (it as? StubeSearch.Item.Video)?.takeIf { v -> !v.live }?.video }
    }

    private suspend fun related(id: String): List<YtVideo> = guarded { YtKeyless.related(id) }

    private suspend fun run(sources: List<Source>, gate: Semaphore, tick: () -> Unit) = coroutineScope {
        sources.map { s ->
            async {
                val lists = s.fetches.map { f -> async { gate.withPermit { f() }.also { tick() } } }.awaitAll()
                s.items = StubeMixes.interleave(lists).filter(s.accept).distinctBy { it.id }
            }
        }.awaitAll()
    }

    /**
     * Generuje playlistę. [exclude] – filmy poprzedniego zestawu („Wymieszaj ponownie”: trafiają na koniec koszyków, więc wracają
     * tylko, gdy brakuje nowych), [salt] – numer kolejnego losowania (0 – kolejność trafności, większe – tasowanie koszyków),
     * [onProgress] – wykonane / wszystkie zapytania (wywoływane z wątków IO).
     */
    suspend fun generate(c: PlaylistGeneratorCriteria, exclude: Set<String> = emptySet(), salt: Int = 0,
                         onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): GeneratedPlaylist = withContext(Dispatchers.IO) {
        if (c.isEmpty) return@withContext GeneratedPlaylist(c, emptyList(), emptyList(), EMPTY_CRITERIA)
        val rnd = java.util.Random(c.hashCode() * 31L + salt)
        val gate = Semaphore(PARALLEL)
        val studio = c.preferStudioVersions
        val artists = c.seedArtists.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy(::norm)
        val seeds = c.seedTracks.filter { it.title.isNotBlank() || it.videoId.isNotBlank() }.distinctBy { norm(it.artist + it.title) + it.videoId }
        val hasSeeds = artists.isNotEmpty() || seeds.isNotEmpty()
        val discover = c.discoveryRatio != DiscoveryRatio.EXACT_ONLY || !hasSeeds
        val want = c.targetCount.coerceIn(5, StubeQueue.MAX)
        val preset = c.occasionPreset
        val decades = c.decades.ifEmpty { preset?.decades.orEmpty() }.sortedBy { it.ordinal }
        val genres = c.genres.ifEmpty { if (hasSeeds && c.decades.isEmpty() && preset == null) emptySet() else preset?.genres.orEmpty() }
            .mapNotNull { n -> GENRES.firstOrNull { it.name == n } }
        val seedArtistKeys = artists.map(::norm).filter { it.isNotEmpty() }
        val foreign = c.origin == TrackOrigin.FOREIGN

        // --- etap 1: wykonawcy, utwory bazowe, styl (gatunek × dekada, okazja) ---
        val artistSources = artists.map { a ->
            val key = norm(a)
            val keepLive = isNonStudio(a)                              // nazwa wykonawcy sama pasuje do filtru – nie odrzucamy jego utworów
            val perArtist = when { artists.size <= 1 -> 3; artists.size <= 3 -> 2; else -> 1 }
            val variants = (listOf(a) + decades.shuffled(rnd).take(2).map { "$a ${it.id}" } + listOf("$a official music video", "$a teledysk")).distinct().take(perArtist)
            val fetches = ArrayList<suspend () -> List<YtVideo>>()
            if (artists.size <= 12 || studio) fetches += suspend { songs(a) }
            if (artists.size <= 12 || !studio) variants.forEach { q -> fetches += suspend { videos(q) } }
            Source(a, true, key.ifEmpty { null }, { v -> usable(v) && (keepLive || !studio || !isNonStudio(v.title)) && (key.isEmpty() || norm(v.title + " " + v.channel).contains(key)) }, fetches)
        }
        val trackSources = seeds.map { s ->
            Source(s.label.ifBlank { s.videoId }, true, null, { v -> v.id.isNotBlank() && v.duration != "P0D" }, listOf(suspend {
                if (s.videoId.isNotBlank()) listOf(YtVideo(s.videoId, s.label, s.artist, "https://i.ytimg.com/vi/${s.videoId}/hqdefault.jpg"))
                else {
                    val found = videos(s.label)
                    listOfNotNull(StubeImport.pick(StubeImport.Track(s.artist, s.title), found) ?: found.firstOrNull { usable(it) })
                }
            }))
        }
        val styleSources = ArrayList<Source>()
        if (discover) {
            val accept = { v: YtVideo -> usable(v) && StubeMixes.isTrack(v) && (!studio || !isNonStudio(v.title)) && (!foreign || !looksPolish(v.title, v.channel)) }
            val polish = (preset?.polish == true || c.origin == TrackOrigin.POLISH) && !foreign
            val combos = genres.flatMap { g -> if (decades.isEmpty()) listOf(g to null) else decades.map { d -> g to d } }.shuffled(rnd).take(MAX_STYLE_BUCKETS)
            combos.forEach { (g, d) ->
                val q = if (polish) listOf("${g.termPl} ${d?.pl.orEmpty()} teledysk", "${g.termPl} piosenki ${d?.pl.orEmpty()}")
                    else listOf("${g.term} ${d?.id.orEmpty()} official music video", "${g.term} songs ${d?.id.orEmpty()}")
                val use = q.map { it.replace(Regex("\\s+"), " ").trim() }.take(if (combos.size <= 6) 2 else 1)
                styleSources += Source(listOfNotNull(g.name, d?.label).joinToString(" • "), !hasSeeds, null, accept, use.map { qq -> suspend { videos(qq) } })
            }
            if (genres.isEmpty()) decades.forEach { d ->
                styleSources += Source(d.label, !hasSeeds, null, accept,
                    (if (polish) listOf("polskie przeboje ${d.pl} teledysk", "polskie piosenki ${d.pl}") else if (foreign) listOf("${d.id} songs official music video", "${d.id} hits official video")
                        else listOf("${d.id} songs official music video", "przeboje ${d.pl} teledysk")).map
 { qq -> suspend { videos(qq) } })
            }
            preset?.let { p ->
                val pool = when {
                    polish -> (p.queries.filter { looksPolish(it) || it.contains("teledysk") } + "polskie ${p.label.lowercase()} piosenki teledysk").distinct()
                    foreign -> p.queries.filter { !looksPolish(it) && !it.contains("teledysk") }.ifEmpty { listOf("${p.label} songs official music video") }
                    else -> p.queries
                }
                val qs = (if (salt == 0) pool else pool.shuffled(rnd)).take(3)

                styleSources += Source(p.label, !hasSeeds, null, accept, qs.map { qq -> suspend { videos(qq) } })
            }
        }
        // samo pochodzenie (bez okazji, gatunku i dekady): ogólne przeboje w wybranej odmianie
        if (discover && styleSources.isEmpty() && c.origin != TrackOrigin.MIXED) {
            val accept = { v: YtVideo -> usable(v) && StubeMixes.isTrack(v) && (!studio || !isNonStudio(v.title)) && (!foreign || !looksPolish(v.title, v.channel)) }
            val qs = if (foreign) listOf("top hits official music video", "best pop songs official video", "rock hits official music video")
                else listOf("polskie hity teledysk", "polskie piosenki official video", "polskie przeboje teledysk")
            styleSources += Source(c.origin.label, !hasSeeds, null, accept, (if (salt == 0) qs else qs.shuffled(rnd)).map { qq -> suspend { videos(qq) } })
        }
        val first = artistSources + trackSources + styleSources
        val relatedPlan = if (discover && hasSeeds) minOf(MAX_RELATED, artists.size * (if (c.discoveryRatio == DiscoveryRatio.DISCOVERY) 2 else 1) + seeds.size) else 0
        val total = first.sumOf { it.fetches.size } + relatedPlan
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val tick = { onProgress(done.incrementAndGet().coerceAtMost(total), total) }
        run(first, gate, tick)

        // (7.35) pochodzenie w propozycjach „podobne do…”: polskie – utwór rozpoznany jako polski albo wykonawca z polskich wyników
        // etapu 1; zagraniczne – bez rozpoznanych jako polskie
        val polishArtists: Set<String> = if (c.origin == TrackOrigin.POLISH) styleSources.flatMap { s -> s.items.map { artistOf(it) } }.toHashSet() else emptySet()
        val originOk = { v: YtVideo -> when (c.origin) {
            TrackOrigin.MIXED -> true
            TrackOrigin.FOREIGN -> !looksPolish(v.title, v.channel)
            TrackOrigin.POLISH -> looksPolish(v.title, v.channel) || artistOf(v) in polishArtists
        } }

        // --- etap 2: podobni wykonawcy – propozycje po utworach wskazanych artystów i po utworach bazowych ---
        val relatedSources = ArrayList<Source>()
        if (relatedPlan > 0) {
            val accept = { v: YtVideo ->
                usable(v) && StubeMixes.isTrack(v) && (!studio || !isNonStudio(v.title)) && originOk(v) &&
                    norm(v.title + " " + v.channel).let { hay -> seedArtistKeys.none { hay.contains(it) } }
            }
            val perArtist = if (c.discoveryRatio == DiscoveryRatio.DISCOVERY) 2 else 1
            val plan = ArrayList<Pair<String, String>>()               // etykieta → id filmu-zalążka
            trackSources.forEach { s -> s.items.firstOrNull()?.let { plan += s.label to it.id } }
            artistSources.shuffled(rnd).forEach { s -> s.items.take(perArtist).forEach { plan += s.label to it.id } }
            plan.distinctBy { it.second }.take(MAX_RELATED).forEach { (label, id) ->
                relatedSources += Source("Podobne do: $label", false, null, accept, listOf(suspend { related(id) }))
            }
            run(relatedSources, gate, tick)
        }
        onProgress(total, total)

        val all = first + relatedSources
        val (list, spare) = assemble(all.filter { it.base }.map { it.tracks() }, all.filter { !it.base }.map { it.tracks() },
            want, if (hasSeeds) c.discoveryRatio.baseShare else 1.0, exclude, if (salt == 0) null else rnd)
        if (list.isEmpty()) GeneratedPlaylist(c, emptyList(), emptyList(), NOTHING_FOUND) else GeneratedPlaylist(c, list, spare)
    }

    // ---------- układanie listy (czyste funkcje – testy) ----------

    /**
     * Round-Robin po koszykach [base] (wskazani) i [disc] (odkrycia) z usuwaniem duplikatów (id filmu, [trackKey]); z bazy
     * `want × share` utworów, reszta z odkryć (braki jednej puli uzupełnia druga), przeplot proporcjonalny i [spread].
     * [exclude] – na koniec koszyków; [rnd] – tasowanie koszyków (null – kolejność źródeł). Zwraca listę i zapas na wymiany.
     */
    fun assemble(base: List<List<GeneratedTrack>>, disc: List<List<GeneratedTrack>>, want: Int, share: Double,
                 exclude: Set<String> = emptySet(), rnd: java.util.Random? = null): Pair<List<GeneratedTrack>, List<GeneratedTrack>> {
        val seenId = HashSet<String>(); val seenKey = HashSet<String>()
        fun order(b: List<GeneratedTrack>) = (if (rnd != null) b.shuffled(rnd) else b).sortedBy { if (it.video.id in exclude) 1 else 0 }
        fun pool(buckets: List<List<GeneratedTrack>>, cap: Int): List<GeneratedTrack> {
            val lists = buckets.map(::order).filter { it.isNotEmpty() }
            val idx = IntArray(lists.size); val perArtist = HashMap<String, Int>()
            val out = ArrayList<GeneratedTrack>(); val late = ArrayList<GeneratedTrack>()
            var progress = true
            while (progress) {
                progress = false
                for (i in lists.indices) {
                    val l = lists[i]
                    while (idx[i] < l.size) {
                        val t = l[idx[i]++]
                        if (!seenId.add(t.video.id) || !seenKey.add(trackKey(t.video))) continue
                        progress = true
                        val n = (perArtist[t.artist] ?: 0) + 1; perArtist[t.artist] = n
                        if (cap > 0 && n > cap) { late += t; continue }   // ponad limit wykonawcy – na koniec puli, koszyk daje następny
                        out += t; break
                    }
                }
            }
            return out + late
        }
        val bp = pool(base, 0); val dp = pool(disc, DISC_PER_ARTIST)
        var nB = when { dp.isEmpty() -> want; bp.isEmpty() -> 0; else -> Math.round(want * share).toInt() }.coerceAtMost(bp.size)
        val nD = (want - nB).coerceIn(0, dp.size)
        nB = (want - nD).coerceIn(0, bp.size)
        val total = nB + nD
        val mixed = ArrayList<GeneratedTrack>(total); var bi = 0; var di = 0; var acc = 0
        while (bi < nB || di < nD) {
            acc += nB
            if (bi < nB && (acc >= total || di >= nD)) { if (acc >= total) acc -= total; mixed += bp[bi++] } else mixed += dp[di++]
        }
        return spread(mixed) to (bp.drop(nB) + dp.drop(nD))
    }

    /**
     * Rozsunięcie wykonawców: kolejny utwór to pierwszy z pozostałych o innym wykonawcy niż poprzedni; gdy zostaje już tylko jeden
     * artysta, jego utwory są wstawiane między wcześniejsze pary innych wykonawców. Powtórzenia obok siebie zostają wyłącznie
     * wtedy, gdy innych wykonawców po prostu brakuje (np. „Tylko wskazani” z jednym artystą).
     */
    fun spread(list: List<GeneratedTrack>): List<GeneratedTrack> {
        val rest = java.util.LinkedList(list); val out = ArrayList<GeneratedTrack>(list.size)
        while (rest.isNotEmpty()) {
            val last = out.lastOrNull()?.artist
            val iter = rest.iterator(); var picked: GeneratedTrack? = null
            while (iter.hasNext()) { val t = iter.next(); if (t.artist != last) { picked = t; iter.remove(); break } }
            out += picked ?: break
        }
        for (t in rest) {
            var at = -1
            for (i in 1 until out.size) if (out[i - 1].artist != t.artist && out[i].artist != t.artist) { at = i; break }
            if (at < 0 && out.isNotEmpty() && out[0].artist != t.artist) at = 0
            if (at >= 0) out.add(at, t) else out += t
        }
        return out
    }

    /**
     * Zamiennik utworu [index] z zapasu [spare]: nie powtarza filmu ani tytułu z listy; najpierw z tej samej puli (baza / odkrycia)
     * i o innym wykonawcy niż sąsiedzi, potem dowolny inny. Null – zapas wyczerpany.
     */
    fun replacement(current: List<GeneratedTrack>, index: Int, spare: List<GeneratedTrack>): GeneratedTrack? {
        val old = current.getOrNull(index) ?: return null
        val ids = current.mapTo(HashSet()) { it.video.id }; val keys = current.mapTo(HashSet()) { trackKey(it.video) }
        val near = setOfNotNull(current.getOrNull(index - 1)?.artist, current.getOrNull(index + 1)?.artist)
        val free = spare.filter { it.video.id !in ids && trackKey(it.video) !in keys }
        return free.firstOrNull { it.base == old.base && it.artist !in near } ?: free.firstOrNull { it.artist !in near } ?: free.firstOrNull()
    }

    /** Lista „Wykonawca – Tytuł” (po jednej pozycji w linii) – format, który STube na drugim urządzeniu przyjmuje jako playlistę. */
    fun shareText(videos: List<YtVideo>): String = videos.joinToString("\n") { v ->
        val t = v.title.replace(TITLE_NOISE, " ").replace(Regex("\\s+"), " ").trim().ifBlank { v.title }
        if (SEP.containsMatchIn(t)) t else listOfNotNull(displayArtist("", v.channel), t).joinToString(" – ")
    }
}
