package pl.iptv.tv.ui

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import pl.iptv.tv.R
import pl.iptv.tv.data.StremioAddon
import pl.iptv.tv.data.StremioApi
import pl.iptv.tv.data.StremioMeta
import pl.iptv.tv.data.StremioMetaPreview
import pl.iptv.tv.data.StremioProgress
import pl.iptv.tv.data.StremioStore

/** Wspólne elementy ekranów Stremio (widoki w stylu motywu – [Ui.style]: zaznaczenie, powiększenie, X25). */
object StremioUi {
    const val POSTER_W = 150; const val POSTER_H = 222
    /** (7.17) Wysokość plakatu (dp): „Obsidian Stream” – dokładnie 2:3 do szerokości, inne motywy – jak dotąd. */
    val posterH: Int get() = if (pl.iptv.tv.ui.theme.ObsidianViews.active) POSTER_W * 3 / 2 else POSTER_H
    /** Skala zaznaczonego plakatu (warstwa GPU – animacja właściwości widoku, bez przebudowy układu). */
    const val POSTER_FOCUS_SCALE = 1.07f
    /** (v2) Mniejsze powiększenie na TV (ramka mieści się w odstępie rzędu), telefon (dotyk) – bez powiększenia. */
    const val POSTER_FOCUS_SCALE_V2 = 1.04f
    fun posterScale(c: Context): Float = when {
        !ModernV2.active -> POSTER_FOCUS_SCALE
        MobilePortraitScaffold.active(c) -> 1f
        else -> POSTER_FOCUS_SCALE_V2
    }

    /** Odmiana liczebnika: 1 źródło, 2–4 źródła, 5+ źródeł (12–14 – „źródeł”). */
    fun plural(n: Int, one: String, few: String, many: String) = when {
        n == 1 -> one
        n % 10 in 2..4 && n % 100 !in 12..14 -> few
        else -> many
    }

    /** Przycisk w stylu motywu; [icon] – rysowana ikona ([PlayerIcon]) zamiast emoji, zmienia kolor wraz z zaznaczeniem. */
    fun button(c: Context, text: String, icon: String? = null, onClick: () -> Unit) = TextView(c).apply {
        this.text = text; tag = if (ModernV2.active) "item nozoom" else "item"; isFocusable = true; isClickable = true; textSize = 16f; gravity = Gravity.CENTER
        setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10)); setOnClickListener { onClick() }
        if (icon != null) {
            setCompoundDrawables(icon(icon, 20), null, null, null)
            compoundDrawablePadding = if (text.isEmpty()) 0 else Ui.dp(8)
            if (text.isEmpty()) setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10))
        }
    }

    /** Ikona w kolorach zaznaczenia motywu (zaznaczona – kolor tekstu zaznaczenia, zwykła – kolor tekstu). */
    fun icon(kind: String, dp: Int, accent: Boolean = false): PlayerIcon {
        val on = Ui.focusText; val off = if (accent) Ui.accent or 0xFF000000.toInt() else Ui.text
        val st = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_activated), intArrayOf()), intArrayOf(on, on, on, off))
        return PlayerIcon(kind, st).apply { setBounds(0, 0, Ui.dp(dp), Ui.dp(dp)) }
    }

    fun text(c: Context, t: String = "", size: Float = 15f, tag2: String? = null, bold: Boolean = false, lines: Int = 0) = TextView(c).apply {
        text = t; textSize = size; if (tag2 != null) tag = tag2; if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    }

    fun typeName(type: String) = when (type) { "movie" -> "Film"; "series" -> "Serial"; "channel" -> "Kanał"; "tv" -> "TV"; else -> type }

    fun metaLine(type: String, year: String, rating: String, genres: List<String>) =
        listOfNotNull(typeName(type), year.ifBlank { null }, rating.takeIf { it.isNotBlank() && it != "0" }?.let { "★ $it" }, genres.take(3).joinToString(", ").ifBlank { null })
            .joinToString("   ·   ")


    /**
     * (7.20) Odznaka pozycji rankingu „#1”–„#10” na plakacie Top 10: wypełnienie w akcencie aktywnego motywu, tekst o wysokim
     * kontraście (biały / czarny wg jasności akcentu), zaokrąglenie 8 dp, cienka jasna obwódka – czytelna na każdym plakacie.
     */
    fun rankBadge(c: Context) = TextView(c).apply {
        val pal = CardSheet.palette()
        val ink = if (androidx.core.graphics.ColorUtils.calculateLuminance(pal.accent) > 0.55) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        tag = "keepcolor"; setTag(R.id.row_key, RANK_TAG); textSize = 14f; setTypeface(typeface, android.graphics.Typeface.BOLD); setTextColor(ink)
        includeFontPadding = false; setPadding(Ui.dp(8), Ui.dp(3), Ui.dp(8), Ui.dp(4)); visibility = View.GONE
        background = GradientDrawable().apply { setColor(pal.accent or 0xFF000000.toInt()); cornerRadius = Ui.dp(8).toFloat(); setStroke(Ui.dp(1), CardSheet.withAlpha(android.graphics.Color.WHITE, 0x66)) }
        elevation = Ui.dp(2).toFloat()
    }
    const val RANK_TAG = "rank_badge"

    /**
     * (7.34) Pigułka nad rzędem („Wszystkie / Filmy / Seriale / Ukryte perełki”, „Dopasuj rekomendacje”): w „Obsidian Stream”
     * (Nowoczesny v1 / v2, poziomo) – ta sama pigułka co zakładki tablicy ([pl.iptv.tv.ui.theme.ObsidianViews.pill]: fokus,
     * wybrana, spoczynek z tokenów motywu), w pozostałych motywach i w pionie – pigułka z palety motywu ([MobilePortraitScaffold.chip]).
     */
    fun rowChip(c: Context, label: String, selected: Boolean, onClick: () -> Unit): TextView {
        if (!(pl.iptv.tv.ui.theme.ObsidianViews.active && !MobilePortraitScaffold.active(c)))
            return MobilePortraitScaffold.chip(c, label, selected, onClick).apply { textSize = 13f; setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(6)) }
        val O = pl.iptv.tv.ui.theme.ObsidianViews
        return TextView(c).apply {
            text = label; textSize = 13f; maxLines = 1; isSingleLine = true; tag = "keepcolor nozoom"; isFocusable = true; isClickable = true; gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(6))
            background = O.pill(rest = 0x1FFFFFFF); setTextColor(O.pillText()); isSelected = selected
            setOnClickListener { onClick() }
        }
    }

    /**
     * (7.22) Subtelna odznaka na plakacie (np. „W KINACH”) i pigułka oceny „★ 7.4”: tło – panel aktywnego motywu (ok. 80 %),
     * tekst – akcent (odznaka) / tekst motywu (ocena), cienka obwódka specular; wewnątrz plakatu (przycinane razem z nim –
     * przy powiększeniu fokusu nic nie wystaje). Te same tokeny w każdym motywie ([CardSheet.palette]).
     */
    fun posterBadge(c: Context, accentText: Boolean, tag2: String) = TextView(c).apply {
        val pal = CardSheet.palette()
        tag = "keepcolor"; setTag(R.id.row_key, tag2); textSize = if (accentText) 10f else 11f; setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(if (accentText) pal.accent or 0xFF000000.toInt() else pal.text); includeFontPadding = false
        if (accentText) letterSpacing = 0.08f
        setPadding(Ui.dp(7), Ui.dp(3), Ui.dp(7), Ui.dp(3)); visibility = View.GONE
        background = GradientDrawable().apply { setColor(CardSheet.withAlpha(pal.panel, 0xCC)); cornerRadius = Ui.dp(8).toFloat(); setStroke(Ui.dp(1), pal.specular) }
    }
    const val BADGE_TAG = "poster_badge"
    const val RATING_TAG = "poster_rating"
    /** (7.22) Odznaka rzędu „Obecnie w kinach”. */
    const val IN_CINEMAS_BADGE = "W KINACH"

    fun fmt(ms: Long): String { val s = ms / 1000; return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format("%d:%02d", s / 60, s % 60) }
}

/** Metadane (Cinemeta i inne wtyczki „meta”) z pamięcią podręczną. */
object StremioMetas {
    private val cache = HashMap<String, StremioMeta>()
    private fun key(type: String, id: String) = "${pl.iptv.tv.data.StremioTmdb.language()}/$type/$id"
    fun cached(type: String, id: String) = synchronized(cache) { cache[key(type, id)] }

    /**
     * Metadane tytułu. (7.20) Aplikacja po polsku: wtyczka TMDB (zwykle skonfigurowana z językiem) przed Cinemetą, a opis,
     * tytuł i gatunki z TMDB `pl-PL` ([pl.iptv.tv.data.StremioTmdb.localize]); brak polskiego tłumaczenia – dane angielskie.
     */
    suspend fun get(type: String, id: String): StremioMeta? {
        if (pl.iptv.tv.data.M3uVod.isM3uId(id) || id.startsWith(StremioPlayerActivity.WEB_PREFIX)) return null            // (7.23) pozycja z listy M3U – bez zapytań do wtyczek
        cached(type, id)?.let { return it }
        val polish = pl.iptv.tv.data.StremioTmdb.polishWanted
        val addons = StremioStore.addons().map { it.first }.filter { it.supports("meta", type, id) }
            .sortedBy { a -> when { polish && a.transportUrl.contains("tmdb", ignoreCase = true) -> 0; a.transportUrl == StremioApi.CINEMETA -> 1; else -> 2 } }
            .ifEmpty { listOfNotNull(runCatching { StremioApi.manifest(StremioApi.CINEMETA) }.getOrNull()) }
        for (a in addons) {
            val raw = runCatching { StremioApi.meta(a, type, id) }.getOrNull() ?: continue
            val m = runCatching { pl.iptv.tv.data.StremioTmdb.localize(raw) }.getOrDefault(raw)
            synchronized(cache) { cache[key(type, id)] = m }
            return m
        }
        return null
    }

    fun clear() = synchronized(cache) { cache.clear() }

    /** Tytuł bazowy serii filmowej: bez numeru części i podtytułu („Matrix: Reaktywacja”, „Shrek 2” → „Matrix”, „Shrek”); za krótki – pusty. */
    fun baseTitle(name: String): String = name.substringBefore(":").substringBefore(" - ")
        .replace(Regex("(?i)\\s+(part|część|czesc|chapter)?\\s*([0-9]{1,2}|[ivx]{1,4})$"), "").trim().takeIf { it.length >= 3 }.orEmpty()

    /**
     * (7.11) Inne części filmu (sequele / prequele / powiązane), jeśli istnieją: wyszukiwanie po tytule bazowym we włączonych
     * wtyczkach z wyszukiwaniem filmów, tylko pozycje zaczynające się tym tytułem, bez bieżącego filmu, od najstarszych.
     * Wtyczki, które zawiodą lub przekroczą czas, są pomijane po cichu.
     */
    suspend fun parts(name: String, currentId: String): List<StremioMetaPreview> {
        val base = baseTitle(name)
        if (base.isEmpty()) return emptyList()
        val addons = StremioStore.enabledAddons().filter { a -> a.searchCatalogs.any { it.type == "movie" } }.take(4)
        val found = coroutineScope {
            addons.map { a -> async(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { kotlinx.coroutines.withTimeoutOrNull(6_000) {
                    a.searchCatalogs.filter { it.type == "movie" }.take(1).flatMap { c -> StremioApi.catalog(a, c, base) }
                } }.getOrNull().orEmpty()
            } }.flatMap { it.await() }
        }
        val b = base.lowercase()
        return found.filter { it.type == "movie" && it.id != currentId && it.name.lowercase().startsWith(b) }
            .distinctBy { it.id }.sortedBy { it.releaseInfo.take(4).toIntOrNull() ?: 9999 }.take(20)
    }

    /**
     * (7.20) Wszystkie części serii filmu / bajki razem z bieżącą ([current]), chronologicznie wg premiery: kolekcja TMDB
     * (`belongs_to_collection`, język aplikacji), a bez niej – wyszukiwanie po tytule ([parts]). Pojedynczy film – lista
     * z jedną pozycją (ikona „Inne części” w odtwarzaczu ukryta – [hasOtherParts]).
     */
    suspend fun relatedParts(current: StremioMetaPreview): List<StremioMetaPreview> {
        val col = runCatching { pl.iptv.tv.data.StremioTmdb.collectionParts(current.id.substringBefore(':')) }.getOrNull()
        val list = if (!col.isNullOrEmpty()) col else parts(current.name, current.id)
        val withCurrent = if (list.any { it.id == current.id }) list else list + current
        return withCurrent.distinctBy { it.id }.sortedWith(compareBy({ yearOf(it) }, { it.released.ifBlank { "9999" } }, { it.name }))
    }

    private fun yearOf(p: StremioMetaPreview) = (p.released.take(4).ifBlank { p.releaseInfo.take(4) }).toIntOrNull() ?: 9999

    /** Ikona „Inne odcinki / części”: serial z więcej niż jednym odcinkiem albo film z co najmniej 2 częściami (z bieżącą). */
    fun hasOtherParts(series: Boolean, episodes: Int, relatedParts: Int): Boolean = if (series) episodes > 1 else relatedParts > 1
}

/** Kafelek plakatu: pozycja katalogu (opcjonalnie z postępem oglądania). */
/** [note] – podpis zamiast domyślnego (np. „Sezon 2 · 60%”), [fraction] – pasek na plakacie (np. procent obejrzanego sezonu). */
data class StremioTile(val meta: StremioMetaPreview, val progress: StremioProgress? = null, val note: String = "", val fraction: Float? = null,
                       /** (7.20) Pozycja w rankingu „Top 10” (1–10; 0 – bez odznaki). */
                       val rank: Int = 0,
                       /** (7.22) Odznaka na plakacie (np. [StremioUi.IN_CINEMAS_BADGE]); pusta – bez odznaki. */
                       val badge: String = "",
                       /** (7.34) Uzasadnienie rekomendacji do panelu opisu (np. „89% dopasowania · Podobne do: … • Dramat”). */
                       val reason: String = "",
                       /** (7.34) Tekst na karcie zamiast plakatu (karta startowa / informacyjna rzędu „Dopasowane dla Ciebie”). */
                       val cardText: String = "")

/** Rząd plakatów (katalog / wyniki wyszukiwania / „Kontynuuj oglądanie”). */
class StremioPosterAdapter(val items: MutableList<StremioTile> = mutableListOf()) : RecyclerView.Adapter<StremioPosterAdapter.VH>() {
    var onClick: (StremioTile) -> Unit = {}
    var onLongClick: (StremioTile) -> Unit = {}
    var onFocus: (StremioTile) -> Unit = {}

    class VH(val root: LinearLayout, val poster: ImageView, val initials: TextView, val bar: View, val barBox: FrameLayout,
             val title: TextView, val sub: TextView, val rating: TextView? = null, val rank: TextView? = null,
             val badge: TextView? = null, val obsidian: Boolean = false) : RecyclerView.ViewHolder(root)

    /** (7.17) Stałe identyfikatory pozycji (typ + id tytułu) i jeden typ widoku „plakat” – odświeżenie rzędu bez gubienia fokusu. */
    init { setHasStableIds(true) }
    override fun getItemId(position: Int): Long = items.getOrNull(position)?.meta?.let { (it.type + "/" + it.id).hashCode().toLong() } ?: RecyclerView.NO_ID
    override fun getItemViewType(position: Int) = VIEW_POSTER
    companion object { const val VIEW_POSTER = 1 }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val c = parent.context
        val obsidian = pl.iptv.tv.ui.theme.ObsidianViews.active
        val O = pl.iptv.tv.ui.theme.ObsidianViews
        val w = Ui.dp(StremioUi.POSTER_W); val ph = Ui.dp(StremioUi.posterH)
        val radius = Ui.dp(if (obsidian) O.RADIUS_DP else 8).toFloat()
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; tag = if (obsidian) "keepcolor nozoom" else "item"; isFocusable = true; isClickable = true
            setPadding(Ui.dp(5), Ui.dp(5), Ui.dp(5), Ui.dp(7))
            layoutParams = RecyclerView.LayoutParams(w + Ui.dp(10), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = Ui.dp(12) }
        }
        val frame = FrameLayout(c)
        val initials = TextView(c).apply { tag = "text2"; textSize = 20f; gravity = Gravity.CENTER; setPadding(Ui.dp(8), 0, Ui.dp(8), 0) }
        frame.addView(initials, FrameLayout.LayoutParams(w, ph))
        val poster = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(poster, FrameLayout.LayoutParams(w, ph))
        frame.background = if (obsidian) O.glass() else GradientDrawable().apply { setColor(Ui.withAlpha(Ui.text2, 0x26)); cornerRadius = radius }
        Ui.roundClip(frame, radius)
        // (7.17) „Obsidian Stream”: obwódka plakatu – zaznaczony: 2 dp w akcencie + poświata (cień w kolorze akcentu), zwykły: krawędź specular
        var rating: TextView? = null
        if (obsidian) {
            frame.isDuplicateParentStateEnabled = true
            if (android.os.Build.VERSION.SDK_INT >= 23) frame.foreground = android.graphics.drawable.StateListDrawable().apply {
                // (v2) Nowoczesny v2: wyraźna niebieska ramka 3 dp (#60A5FA), poświata w kolorze #2F80ED (cień)
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { cornerRadius = radius; setStroke(Ui.dp(if (ModernV2.active) 3 else 2), if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else O.ACCENT) })
                addState(intArrayOf(), GradientDrawable().apply { cornerRadius = radius; setStroke(Ui.dp(1), O.SPECULAR) })
            }
            if (android.os.Build.VERSION.SDK_INT >= 28) { val glow = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS else O.ACCENT; frame.outlineSpotShadowColor = glow; frame.outlineAmbientShadowColor = glow }
        }
        // dyskretna pigułka z oceną w prawym górnym rogu – (7.22) we wszystkich motywach, kolory z palety motywu
        rating = StremioUi.posterBadge(c, accentText = false, tag2 = StremioUi.RATING_TAG)
        frame.addView(rating, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(7), Ui.dp(7), 0) })
        // (7.22) odznaka „W KINACH” na dole plakatu (nad paskiem obejrzenia)
        val badge = StremioUi.posterBadge(c, accentText = true, tag2 = StremioUi.BADGE_TAG)
        frame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(Ui.dp(6), 0, 0, Ui.dp(10)) })
        // (7.20) odznaka pozycji „#1”–„#10” w rzędach Top 10: w lewym górnym rogu WEWNĄTRZ plakatu (przycięta razem z nim –
        // przy powiększeniu fokusu nic nie wystaje ani nie jest ucinane), kolory z motywu ([StremioUi.rankBadge])
        val rank = StremioUi.rankBadge(c)
        frame.addView(rank, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(Ui.dp(6), Ui.dp(6), 0, 0) })
        // pasek obejrzenia na dole plakatu
        val barBox = FrameLayout(c).apply { setBackgroundColor(0x99000000.toInt()); visibility = View.GONE }
        val bar = View(c).apply { setBackgroundColor(Ui.accent) }
        barBox.addView(bar, FrameLayout.LayoutParams(0, -1))
        frame.addView(barBox, FrameLayout.LayoutParams(w, Ui.dp(4), Gravity.BOTTOM))
        root.addView(frame, LinearLayout.LayoutParams(w, ph))
        val title = StremioUi.text(c, size = 14f, lines = 1).apply { setPadding(Ui.dp(2), Ui.dp(6), Ui.dp(2), 0) }
        val sub = StremioUi.text(c, size = 12f, tag2 = "text2", lines = 1).apply { setPadding(Ui.dp(2), Ui.dp(1), Ui.dp(2), 0) }
        root.addView(title, LinearLayout.LayoutParams(-1, -2)); root.addView(sub, LinearLayout.LayoutParams(-1, -2))
        if (obsidian) { title.setTextColor(O.TEXT); title.tag = "keepcolor"; sub.setTextColor(O.TEXT2); sub.tag = "keepcolor"; initials.setTextColor(O.TEXT2); initials.tag = "keepcolor" }
        val vh = VH(root, poster, initials, bar, barBox, title, sub, rating, rank, badge, obsidian)
        root.setOnClickListener { items.getOrNull(vh.bindingAdapterPosition)?.let(onClick) }
        root.setOnLongClickListener { items.getOrNull(vh.bindingAdapterPosition)?.let(onLongClick); true }
        root.setOnFocusChangeListener { _, f ->
            if (f) items.getOrNull(vh.bindingAdapterPosition)?.let(onFocus)
            if (obsidian) {
                // skala i poświata tylko we właściwościach widoku (RenderNode – GPU), bez ponownego pomiaru rzędu
                val zoom = StremioUi.posterScale(root.context)
                if (Ui.anim == 0) { val s = if (f) zoom else 1f; root.scaleX = s; root.scaleY = s } else Ui.focusZoom(root, f, zoom)
                // (v2) bez cienia uniesienia – cień prześwitywał przez szkło i ramka „wystawała” poza plakat
                frame.elevation = if (f && !ModernV2.active) Ui.dp(14).toFloat() else 0f
            }
        }
        if (obsidian) root.pivotY = 0f
        Ui.style(root)
        return vh
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = items[position]; val m = t.meta
        h.title.text = m.name
        val obsidian = h.obsidian
        h.sub.text = t.note.ifBlank { null } ?: t.progress?.let { p -> listOfNotNull(p.videoLabel.ifBlank { null }, StremioUi.fmt(p.positionMs)).joinToString(" · ") }
            // (7.17) Obsidian: pod plakatem czysty tytuł i rok produkcji
            ?: if (obsidian) m.releaseInfo.take(4).ifBlank { StremioUi.typeName(m.type) }
            else listOfNotNull(m.releaseInfo.ifBlank { null }, StremioUi.typeName(m.type)).joinToString(" · ")
        h.rating?.let { r ->
            val v = m.imdbRating.takeIf { it.isNotBlank() && it != "0" && it != "0.0" }
            r.text = v?.let { "★ $it" } ?: ""; r.visibility = if (v != null) View.VISIBLE else View.GONE
        }
        h.rank?.let { b -> b.text = if (t.rank > 0) "#${t.rank}" else ""; b.visibility = if (t.rank > 0) View.VISIBLE else View.GONE }
        h.badge?.let { b -> b.text = t.badge; b.visibility = if (t.badge.isNotBlank()) View.VISIBLE else View.GONE }
        h.root.contentDescription = listOfNotNull(if (t.rank > 0) "#${t.rank}" else null, m.name.takeIf { t.rank > 0 || t.badge.isNotBlank() },
            t.badge.ifBlank { null }?.lowercase()).joinToString(" ").ifBlank { null }
        h.initials.text = t.cardText.ifBlank { m.name }
        h.initials.textSize = if (t.cardText.isNotBlank()) 14f else 20f
        coil.util.CoilUtils.dispose(h.poster)
        h.poster.setImageDrawable(null)
        // dokładny rozmiar 2:3 kafelka (EXACT): plakat 2000×3000 px nie trafia do pamięci w pełnej rozdzielczości
        if (m.poster.isNotBlank()) h.poster.load(m.poster) {
            crossfade(false); size(Ui.dp(StremioUi.POSTER_W), Ui.dp(StremioUi.posterH))
            scale(coil.size.Scale.FILL); precision(coil.size.Precision.EXACT)
        }
        val f = t.fraction ?: t.progress?.fraction ?: 0f
        h.barBox.visibility = if (f > 0f) View.VISIBLE else View.GONE
        h.bar.layoutParams = (h.bar.layoutParams as FrameLayout.LayoutParams).apply { width = (Ui.dp(StremioUi.POSTER_W) * f).toInt() }
    }
}

/** Lista wtyczek z przełącznikami (ekran zarządzania). */
class StremioAddonAdapter(var items: List<Pair<StremioAddon, Boolean>>, private val onToggle: (StremioAddon, Boolean) -> Unit,
                          private val onLong: (StremioAddon) -> Unit,
                          /** (7.34) OK na wtyczce – okno ustawień (reguły źródeł); null – OK przełącza włączenie jak dawniej. */
                          private val onConfig: ((StremioAddon) -> Unit)? = null) : RecyclerView.Adapter<StremioAddonAdapter.VH>() {
    class VH(val root: LinearLayout, val name: TextView, val desc: TextView, val state: TextView, val chips: LinearLayout) : RecyclerView.ViewHolder(root)
    /** (7.35) Wąski ekran (telefon pionowo): sam przełącznik bez podpisu „Włączona”, mniejsze odstępy, opis w jednej linii. */
    var compact = false

    /**
     * (7.34) Pigułka reguły źródeł w wierszu wtyczki – kolory z aktywnego motywu (v2: pierścień #38BDF8, inne: akcent motywu),
     * tekst w kolorach wiersza (zmienia się z zaznaczeniem); wyłączona – przygaszona, sam obrys.
     */
    private fun chip(h: VH, t: String, on: Boolean) = TextView(h.root.context).apply {
        text = t; textSize = 12f; alpha = if (on) 1f else 0.4f; maxLines = 1
        setTextColor(h.name.textColors); isDuplicateParentStateEnabled = true
        setPadding(Ui.dp(10), Ui.dp(3), Ui.dp(10), Ui.dp(3))
        val ring = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else Ui.accent
        background = GradientDrawable().apply { cornerRadius = Ui.dp(12).toFloat()
            setColor(if (on) CardSheet.withAlpha(ring, 0x38) else 0); setStroke(Ui.dp(1), if (on) ring else Ui.text2) }
    }
    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val c = parent.context
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; tag = "item"; isFocusable = true; isClickable = true; gravity = Gravity.CENTER_VERTICAL
            if (compact) setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(10), Ui.dp(10)) else setPadding(Ui.dp(18), Ui.dp(12), Ui.dp(18), Ui.dp(12))
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(6) }
        }
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val name = StremioUi.text(c, size = if (compact) 16f else 18f, bold = true, lines = 1)
        val desc = StremioUi.text(c, size = 13f, tag2 = "text2", lines = if (compact) 1 else 2)
        col.addView(name); col.addView(desc)
        val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(6), 0, 0); visibility = View.GONE }
        col.addView(android.widget.HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; addView(chips) })
        root.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val state = StremioUi.text(c, size = 16f).apply { gravity = Gravity.END; setPadding(Ui.dp(14), 0, 0, 0) }
        root.addView(state)
        val vh = VH(root, name, desc, state, chips)
        root.setOnClickListener { items.getOrNull(vh.bindingAdapterPosition)?.let { (a, on) -> onConfig?.invoke(a) ?: onToggle(a, !on) } }
        root.setOnLongClickListener { items.getOrNull(vh.bindingAdapterPosition)?.let { onLong(it.first) }; true }
        // dotyk na pigułkach reguł (przewijany rząd) działa jak dotknięcie wiersza
        chips.setOnClickListener { root.performClick() }
        Ui.style(root)
        return vh
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val (a, on) = items[position]
        h.name.text = a.name + (if (a.version.isNotBlank()) "  v${a.version}" else "")
        val res = a.resourceNames.joinToString(", ") { when (it) { "stream" -> "źródła"; "subtitles" -> "napisy"; "catalog" -> "katalogi"; "meta" -> "metadane"; else -> it } }
        h.desc.text = listOfNotNull(res.ifBlank { null }, a.description.ifBlank { null }).joinToString("  ·  ")
        val obsidian = pl.iptv.tv.ui.theme.ObsidianViews.active
        if (obsidian) {
            // przełącznik „switch” po prawej
            h.state.text = if (compact) "" else if (on) "Włączona" else "Wyłączona"
            h.state.contentDescription = if (on) "Włączona" else "Wyłączona"
            h.state.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, pl.iptv.tv.ui.theme.ObsidianViews.Switch(on), null)
            h.state.compoundDrawablePadding = if (compact) 0 else Ui.dp(12)
        } else {
            h.state.text = if (compact) (if (on) "✔" else "✖") else if (on) "✔ Włączona" else "✖ Wyłączona"
            h.state.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null)
        }
        h.state.alpha = if (on) 1f else 0.6f
        // (7.34) reguły źródeł wtyczki: wyszukiwanie, miejsce w kolejności, rozdzielczości, limit
        h.chips.removeAllViews()
        val R = pl.iptv.tv.data.AddonSearchRules
        val stream = "stream" in a.resourceNames
        h.chips.visibility = if (stream) View.VISIBLE else View.GONE
        if (stream) {
            val r = R.ruleFor(a.transportUrl)
            val labels = buildList {
                add((if (r.enabled) "Źródła: wł." else "Źródła: wył.") to r.enabled)
                if (r.priorityIndex != R.NO_PRIORITY) add("Kolejność: ${r.priorityIndex + 1}" to true)
                R.RESOLUTIONS.forEach { add(R.label(it) to (it in r.allowedResolutions)) }
                // (7.35) filtry rodzaju źródeł / kodeków / dźwięku – pigułka tylko, gdy coś jest ograniczone
                if (r.kinds.size < R.KINDS.size) add("Rodzaj: ${R.summary(R.KINDS, r.kinds, R::kindLabel)}" to true)
                if (r.codecs.size < R.CODECS.size) add("Kodeki: ${R.summary(R.CODECS, r.codecs, R::codecLabel)}" to true)
                if (r.audio.size < R.AUDIO.size) add("Dźwięk: ${R.summary(R.AUDIO, r.audio, R::audioLabel)}" to true)
                add("Limit: ${R.limitLabel(r.maxResultsPerResolution)}" to true)
            }
            labels.forEach { (t, on2) -> h.chips.addView(chip(h, t, on2 && r.enabled || t.startsWith("Źródła") && on2),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(6) }) }
        }
    }
}

/**
 * (7.20) Zwiastun Stremio: z metadanych (YouTube) – odtwarzacz STube w trybie zwiastuna ([YtPlayerActivity.trailerIntent]:
 * wyjście całkowicie zatrzymuje i zwalnia odtwarzacz, bez tła, mini-odtwarzacza i PiP); bez identyfikatora – wyszukiwanie
 * zwiastuna w STube. Zewnętrzny odtwarzacz (SmartTube) – jak dotąd.
 */
object StremioTrailer {
    fun play(a: android.app.Activity, name: String, year: String, trailerId: String?) {
        when {
            trailerId != null -> {
                val v = pl.iptv.tv.data.YtVideo(trailerId, "Zwiastun – $name", name)
                if (pl.iptv.tv.data.Prefs.stubeInternal) a.startActivity(YtPlayerActivity.trailerIntent(a, v)) else SmartTubeIntegrationHelper.play(a, v.url)
            }
            pl.iptv.tv.BuildConfig.FULL_EDITION -> a.startActivity(android.content.Intent(a, STubeActivity::class.java).putExtra(STubeActivity.EXTRA_QUERY, "$name ${year.take(4)} zwiastun".trim()))
        }
    }
}
