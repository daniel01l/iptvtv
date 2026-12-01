package pl.iptv.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AutoCompleteTextView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pl.iptv.tv.data.DecadeRange
import pl.iptv.tv.data.DiscoveryRatio
import pl.iptv.tv.data.GeneratedPlaylist
import pl.iptv.tv.data.GeneratedTrack
import pl.iptv.tv.data.OccasionPreset
import pl.iptv.tv.data.PlaylistGeneratorCriteria
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StubeImport
import pl.iptv.tv.data.StubeMixes
import pl.iptv.tv.data.StubePlaylistGeneratorEngine
import pl.iptv.tv.data.StubeTrackSeed
import pl.iptv.tv.data.YtSuggest

/**
 * (Po 7.33) „Kreator playlisty” STube („Mix na okazję”): konfigurator kryteriów ([PlaylistGeneratorCriteria] – okazja, wykonawcy,
 * utwory bazowe, gatunki, dekady, proporcja odkryć, wersje studyjne, długość) i podgląd listy z [StubePlaylistGeneratorEngine].
 *
 * Układ: TV / szeroki ekran – dwie kolumny (konfigurator po lewej, podgląd po prawej); telefon pionowo – formularz z przypiętym
 * na dole „Generuj playlistę”, po wygenerowaniu płynne przejście do listy (WSTECZ / „Zmień kryteria” wraca do formularza).
 * Ekran na widokach w stylu aktywnego motywu ([Ui.style], pigułki [StremioUi.rowChip] – tokeny v2 / v1 / pozostałych motywów,
 * także paleta STube przez [StubeTheme]); wszystko osiągalne pilotem (pigułki, pole z podpowiedziami, wiersze listy z przyciskami
 * „wymień” / „usuń”) i dotykiem. Stan (kryteria i lista) trzymany w pamięci procesu – obrót ekranu i powrót z odtwarzacza go nie gubią.
 */
class StubePlaylistCreatorActivity : BaseActivity() {
    override val pausesLiveTv = true
    override val v2ModuleTitle: String? get() = "STube"

    /** Stan kreatora poza ekranem (odtworzenie po obrocie / ponownym wejściu). */
    private class Session {
        var criteria = PlaylistGeneratorCriteria()
        var generatedFor: PlaylistGeneratorCriteria? = null
        val tracks = ArrayList<GeneratedTrack>()
        val spare = ArrayList<GeneratedTrack>()
        var salt = 0
        var name: String? = null
    }

    companion object {
        const val TITLE = "Kreator playlisty"
        const val SUBTITLE = "Mix na okazję – wybierz dowolną kombinację i wygeneruj listę"
        const val GENERATE = "Generuj playlistę"
        const val PLAY_MUSIC = "Odtwórz (Tryb Muzyczny)"
        const val PLAY_VIDEO = "Odtwórz (Teledyski)"
        const val SAVE = "Zapisz playlistę"
        const val RESHUFFLE = "Wymieszaj ponownie"
        const val EDIT_CRITERIA = "Zmień kryteria"
        const val SWAP = "Wymień na inny utwór"
        const val REMOVE = "Usuń z listy"
        const val STUDIO = "Tylko wersje studyjne"
        const val INPUT_HINT = "Wykonawca albo „Wykonawca – Tytuł”…"
        const val EMPTY_HINT = "Ustaw kryteria i wybierz „Generuj playlistę” – tutaj pojawi się podgląd listy."
        const val NO_SPARE = "Brak zamienników – wybierz „Wymieszaj ponownie”"
        const val SUGGEST_DEBOUNCE_MS = 220L
        /** Tagi widoków (testy). */
        const val LIST_TAG = "gen_list"; const val FORM_TAG = "gen_form"; const val RESULT_TAG = "gen_result"
        fun intent(c: Context) = Intent(c, StubePlaylistCreatorActivity::class.java)

        private var session: Session? = null
        /** Testy: czysty stan kreatora. */
        fun resetForTest() { session = null }
    }

    private lateinit var s: Session
    private var narrow = false
    private var job: Job? = null
    private var suggestJob: Job? = null

    private lateinit var formPage: LinearLayout
    private lateinit var resultPage: LinearLayout
    private lateinit var input: AutoCompleteTextView
    private lateinit var suggest: STubeSuggestAdapter
    private lateinit var seedsFlow: ChipFlow
    private lateinit var recentArtistsTitle: TextView
    private lateinit var recentArtistsFlow: ChipFlow
    private lateinit var recentTracksTitle: TextView
    private lateinit var recentTracksFlow: ChipFlow
    private lateinit var genBtn: TextView
    private lateinit var resultTitle: TextView
    private lateinit var resultStatus: TextView
    private lateinit var bar: ProgressBar
    private lateinit var actions: ChipFlow
    private lateinit var playMusicBtn: TextView
    private lateinit var list: RecyclerView
    private val adapter = TrackAdapter()

    private val occasionChips = ArrayList<Pair<OccasionPreset, TextView>>()
    private val genreChips = ArrayList<Pair<String, TextView>>()
    private val decadeChips = ArrayList<Pair<DecadeRange, TextView>>()
    private val ratioChips = ArrayList<Pair<DiscoveryRatio, TextView>>()
    private val originChips = ArrayList<Pair<pl.iptv.tv.data.TrackOrigin, TextView>>()
    private val countChips = ArrayList<Pair<Int, TextView>>()
    private val recentArtistChips = ArrayList<Pair<String, TextView>>()
    private val recentTrackChips = ArrayList<Pair<StubeTrackSeed, TextView>>()
    private lateinit var studioChip: TextView

    /** Bieżące kryteria i lista (testy). */
    val criteria: PlaylistGeneratorCriteria get() = s.criteria
    val tracks: List<GeneratedTrack> get() = s.tracks

    private val backToForm = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { job?.cancel(); setBusy(false); showResult(focus = false); showPage(result = false) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        StubeTheme.enter()
        super.onCreate(savedInstanceState)
        s = session ?: Session().also { session = it }
        narrow = portraitPhone
        val side = Ui.dp(if (narrow) 12 else 32); val top = Ui.dp(if (narrow) 10 else 16); val bottom = Ui.dp(if (narrow) 8 else 12)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(side, top, side, bottom) }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(StremioUi.text(this, TITLE, if (narrow) 21f else 25f, "accent", bold = true))
        titles.addView(StremioUi.text(this, SUBTITLE, 13f, "text2", lines = 2))
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(StremioUi.button(this, "", PlayerIcon.CLOSE) { finish() }.apply { contentDescription = "Zamknij" })
        root.addView(header)

        formPage = buildForm()
        resultPage = buildResult()
        if (narrow) {
            val pages = FrameLayout(this)
            pages.addView(formPage, FrameLayout.LayoutParams(-1, -1))
            pages.addView(resultPage.apply { visibility = View.GONE }, FrameLayout.LayoutParams(-1, -1))
            root.addView(pages, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = Ui.dp(6) })
        } else {
            val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            body.addView(formPage, LinearLayout.LayoutParams(0, -1, 0.46f).apply { marginEnd = Ui.dp(24) })
            body.addView(resultPage, LinearLayout.LayoutParams(0, -1, 0.54f))
            root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = Ui.dp(8) })
        }
        setThemedContent(root)
        // telefon (ekran od krawędzi do krawędzi): paski systemowe, wycięcie i klawiatura nie zasłaniają formularza ani przypiętego przycisku
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                androidx.core.view.WindowInsetsCompat.Type.ime())
            v.setPadding(side + b.left, top + (if (ModernV2.active) 0 else b.top), side + b.right, bottom + b.bottom); ins
        }
        onBackPressedDispatcher.addCallback(this, backToForm)

        renderSeeds(); markAll(); showResult(focus = false)
        if (narrow && s.tracks.isNotEmpty()) showPage(result = true, animate = false)
        if (!narrow) occasionChips.firstOrNull()?.second?.let { c -> c.post { c.requestFocus() } }
        // szybkie chipy z historii STube (ostatnio słuchani wykonawcy i utwory)
        lifecycleScope.launch {
            val a = try { StubePlaylistGeneratorEngine.recentArtists() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            val t = try { StubePlaylistGeneratorEngine.recentTracks() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            if (isFinishing || isDestroyed) return@launch
            fillRecents(a, t)
        }
    }

    override fun onResume() { super.onResume(); StubeTheme.enter() }
    override fun onPause() { super.onPause(); StubeTheme.exit() }

    private fun toast(t: String) = I18n.makeToast(this, t, Toast.LENGTH_SHORT).show()

    // ---------------- formularz ----------------

    private fun section(t: String) = StremioUi.text(this, t, 16f, "accent", bold = true).apply { setPadding(Ui.dp(4), Ui.dp(14), 0, Ui.dp(6)) }

    /** Pigułka w kolorach aktywnego motywu (fokus / wybrana / spoczynek z tokenów motywu); na telefonie wyższa – wygodny dotyk. */
    private fun chip(label: String, selected: Boolean = false, onClick: (TextView) -> Unit): TextView {
        lateinit var v: TextView
        v = StremioUi.rowChip(this, label, selected) { onClick(v) }
        v.textSize = 14f; v.minHeight = Ui.dp(if (narrow) 42 else 34); v.minimumHeight = v.minHeight
        return v
    }

    private fun flow() = ChipFlow(this).apply { setPadding(Ui.dp(4), Ui.dp(2), Ui.dp(4), Ui.dp(2)) }

    private fun buildForm(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, Ui.dp(4), Ui.dp(8)) }

        // okazja / nastrój – jedna naraz (ponowne OK odznacza)
        col.addView(section("Okazja / nastrój"))
        col.addView(flow().also { f -> OccasionPreset.entries.forEach { p -> f.addView(chip(p.label) { pickOccasion(p) }.also { occasionChips += p to it }) } })

        // wykonawcy i utwory bazowe: jedno pole z podpowiedziami + dwa przyciski dodawania
        col.addView(section("Wykonawcy i piosenki"))
        input = AutoCompleteTextView(this).apply {
            tag = "field"; hint = INPUT_HINT; textSize = 16f; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE; threshold = 1000; contentDescription = "Dodaj wykonawcę lub piosenkę"
            setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10))
        }
        val addArtist = StremioUi.button(this, "Wykonawca", PlayerIcon.PLUS) { addFromInput(track = false) }.apply { contentDescription = "Dodaj jako wykonawcę" }
        val addTrack = StremioUi.button(this, "Piosenka", PlayerIcon.PLUS) { addFromInput(track = true) }.apply { contentDescription = "Dodaj jako piosenkę" }
        if (narrow) {
            col.addView(input, LinearLayout.LayoutParams(-1, -2))
            col.addView(LinearLayout(this).apply {
                addView(addArtist, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = Ui.dp(8) }); addView(addTrack, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        } else col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = Ui.dp(8) })
            addView(addArtist, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(8) }); addView(addTrack)
        }, LinearLayout.LayoutParams(-1, -2))
        setupSuggestions()
        seedsFlow = flow().apply { visibility = View.GONE }
        col.addView(seedsFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        recentArtistsTitle = StremioUi.text(this, "Ostatnio słuchani wykonawcy", 13f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(8), 0, Ui.dp(4)); visibility = View.GONE }
        recentArtistsFlow = flow().apply { visibility = View.GONE }
        recentTracksTitle = StremioUi.text(this, "Ostatnio słuchane utwory", 13f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(8), 0, Ui.dp(4)); visibility = View.GONE }
        recentTracksFlow = flow().apply { visibility = View.GONE }
        listOf(recentArtistsTitle, recentArtistsFlow, recentTracksTitle, recentTracksFlow).forEach { col.addView(it, LinearLayout.LayoutParams(-1, -2)) }

        col.addView(section("Gatunki"))
        col.addView(flow().also { f -> StubePlaylistGeneratorEngine.GENRES.forEach { g -> f.addView(chip(g.name) { v ->
            v.isSelected = !v.isSelected; s.criteria = s.criteria.copy(genres = if (v.isSelected) s.criteria.genres + g.name else s.criteria.genres - g.name)
        }.also { genreChips += g.name to it }) } })

        col.addView(section("Dekady"))
        col.addView(flow().also { f -> DecadeRange.entries.forEach { d -> f.addView(chip(d.label) { v ->
            v.isSelected = !v.isSelected; s.criteria = s.criteria.copy(decades = if (v.isSelected) s.criteria.decades + d else s.criteria.decades - d)
        }.also { decadeChips += d to it }) } })

        col.addView(section("Pochodzenie utworów"))
        col.addView(flow().also { f -> pl.iptv.tv.data.TrackOrigin.entries.forEach { o -> f.addView(chip(o.label) { s.criteria = s.criteria.copy(origin = o); markAll() }.also { originChips += o to it }) } })

        col.addView(section("Baza i odkrycia"))
        col.addView(flow().also { f -> DiscoveryRatio.entries.forEach { r -> f.addView(chip(r.label) { s.criteria = s.criteria.copy(discoveryRatio = r); markAll() }.also { ratioChips += r to it }) } })

        col.addView(section("Wersje i długość listy"))
        col.addView(flow().also { f ->
            studioChip = chip(STUDIO) { v -> v.isSelected = !v.isSelected; s.criteria = s.criteria.copy(preferStudioVersions = v.isSelected) }
            f.addView(studioChip)
            StubePlaylistGeneratorEngine.COUNTS.forEach { n -> f.addView(chip("$n utworów") { s.criteria = s.criteria.copy(targetCount = n); markAll() }.also { countChips += n to it }) }
        })

        val scroll = ScrollView(this).apply { isFillViewport = false; isVerticalScrollBarEnabled = false; clipChildren = false; addView(col, -1, -2) }
        genBtn = StremioUi.button(this, GENERATE, PlayerIcon.MUSIC) { generate(again = false) }
        if (ModernV2.active) {           // (v2) przycisk główny: gradientowa kapsuła z poświatą (jak ZAPISZ / Gotowe w oknach v2)
            genBtn.tag = "keepcolor nozoom"; genBtn.setTextColor(android.graphics.Color.WHITE)
            genBtn.background = pl.iptv.tv.ui.theme.ObsidianGlass.button(true, 40, DevicePerformanceProfile.uiLow)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setTag(pl.iptv.tv.R.id.row_key, FORM_TAG)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            // przypięty na dole (strefa kciuka na telefonie; na TV zawsze widoczny pod konfiguratorem)
            addView(genBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8); if (!narrow) { leftMargin = Ui.dp(4); rightMargin = Ui.dp(8) } })
        }
    }

    /** Wybór okazji: jej domyślne gatunki / dekady zaznaczają się same, o ile użytkownik nie ustawił własnych. */
    private fun pickOccasion(p: OccasionPreset) {
        val c = s.criteria; val old = c.occasionPreset; val now = if (old == p) null else p
        val g = if (c.genres.isEmpty() || c.genres == old?.genres) now?.genres.orEmpty() else c.genres
        val d = if (c.decades.isEmpty() || c.decades == old?.decades) now?.decades.orEmpty() else c.decades
        s.criteria = c.copy(occasionPreset = now, genres = g, decades = d)
        markAll()
    }

    /** Zaznaczenia pigułek z bieżących kryteriów (te same widoki – kursor zostaje). */
    private fun markAll() {
        val c = s.criteria
        occasionChips.forEach { (p, v) -> v.isSelected = c.occasionPreset == p }
        genreChips.forEach { (g, v) -> v.isSelected = g in c.genres }
        decadeChips.forEach { (d, v) -> v.isSelected = d in c.decades }
        ratioChips.forEach { (r, v) -> v.isSelected = c.discoveryRatio == r }
        originChips.forEach { (o, v) -> v.isSelected = c.origin == o }
        countChips.forEach { (n, v) -> v.isSelected = c.targetCount == n }
        studioChip.isSelected = c.preferStudioVersions
        recentArtistChips.forEach { (a, v) -> v.isSelected = hasArtist(a) }
        recentTrackChips.forEach { (t, v) -> v.isSelected = hasTrack(t) }
    }

    private fun hasArtist(a: String) = s.criteria.seedArtists.any { StubePlaylistGeneratorEngine.norm(it) == StubePlaylistGeneratorEngine.norm(a) }
    private fun trackId(t: StubeTrackSeed) = t.videoId.ifBlank { StubePlaylistGeneratorEngine.norm(t.artist + t.title) }
    private fun hasTrack(t: StubeTrackSeed) = s.criteria.seedTracks.any { trackId(it) == trackId(t) }

    private fun toggleArtist(a: String) {
        val name = a.trim(); if (name.isEmpty()) return
        s.criteria = s.criteria.copy(seedArtists = if (hasArtist(name)) s.criteria.seedArtists.filterNot { StubePlaylistGeneratorEngine.norm(it) == StubePlaylistGeneratorEngine.norm(name) }
            else s.criteria.seedArtists + name)
        renderSeeds(); markAll()
    }

    private fun toggleTrack(t: StubeTrackSeed) {
        if (t.title.isBlank() && t.videoId.isBlank()) return
        s.criteria = s.criteria.copy(seedTracks = if (hasTrack(t)) s.criteria.seedTracks.filterNot { trackId(it) == trackId(t) } else s.criteria.seedTracks + t)
        renderSeeds(); markAll()
    }

    private fun addFromInput(track: Boolean) {
        val t = input.text.toString().trim()
        if (t.length < 2) { toast("Wpisz nazwę wykonawcy albo tytuł piosenki"); input.requestFocus(); return }
        if (track) { val seed = StubeTrackSeed.parse(t); if (!hasTrack(seed)) toggleTrack(seed) } else if (!hasArtist(t)) toggleArtist(t)
        input.setText(""); input.dismissDropDown()
    }

    /** Dodani wykonawcy i utwory jako pigułki – OK / dotknięcie usuwa pozycję. */
    private fun renderSeeds() {
        val hadFocus = seedsFlow.findFocus() != null
        seedsFlow.removeAllViews()
        s.criteria.seedArtists.forEach { a -> seedsFlow.addView(chip("✕  $a", selected = true) { toggleArtist(a) }.apply { contentDescription = "Usuń wykonawcę: $a" }) }
        s.criteria.seedTracks.forEach { t -> seedsFlow.addView(chip("✕  ♪ " + t.label.take(48), selected = true) { toggleTrack(t) }.apply { contentDescription = "Usuń piosenkę: ${t.label}" }) }
        seedsFlow.visibility = if (seedsFlow.childCount > 0) View.VISIBLE else View.GONE
        Ui.style(seedsFlow)
        if (hadFocus) input.requestFocus()
    }

    private fun fillRecents(artists: List<String>, tracks: List<StubeTrackSeed>) {
        recentArtistChips.clear(); recentArtistsFlow.removeAllViews()
        artists.forEach { a -> recentArtistsFlow.addView(chip(a) { toggleArtist(a) }.also { recentArtistChips += a to it }) }
        recentTrackChips.clear(); recentTracksFlow.removeAllViews()
        tracks.forEach { t -> recentTracksFlow.addView(chip("♪ " + t.label.take(40)) { toggleTrack(t) }.also { recentTrackChips += t to it }) }
        (if (artists.isEmpty()) View.GONE else View.VISIBLE).let { recentArtistsTitle.visibility = it; recentArtistsFlow.visibility = it }
        (if (tracks.isEmpty()) View.GONE else View.VISIBLE).let { recentTracksTitle.visibility = it; recentTracksFlow.visibility = it }
        Ui.style(recentArtistsFlow); Ui.style(recentTracksFlow)
        markAll()
    }

    // ---------------- podpowiedzi autouzupełniania ----------------

    private fun setupSuggestions() {
        suggest = STubeSuggestAdapter(this)
        input.setAdapter(suggest)
        input.setDropDownBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(Ui.panel or 0xFF000000.toInt()); cornerRadius = Ui.dp(maxOf(Ui.preset.radius, 6)).toFloat()
            setStroke(Ui.dp(1), Ui.withAlpha(Ui.accent, 0x80))
        })
        input.dropDownVerticalOffset = Ui.dp(6)
        input.setOnItemClickListener { _, _, pos, _ -> suggest.items.getOrNull(pos)?.let { q -> input.setText(q); input.setSelection(q.length); input.dismissDropDown() } }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { if (input.hasFocus()) loadSuggestions() }
        })
        input.setOnFocusChangeListener { _, f -> if (!f) { suggestJob?.cancel(); input.dismissDropDown() } }
        // „Gotowe” na klawiaturze: „Wykonawca – Tytuł” → piosenka, inaczej wykonawca
        input.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_DONE || ev?.keyCode == android.view.KeyEvent.KEYCODE_ENTER) {
                if (ev == null || ev.action == android.view.KeyEvent.ACTION_DOWN) addFromInput(track = Regex("""\s[-–—]\s""").containsMatchIn(input.text.toString()))
                true
            } else false
        }
    }

    private fun loadSuggestions() {
        suggestJob?.cancel()
        val typed = input.text.toString()
        if (typed.trim().length < 2) { suggest.set(emptyList()); input.dismissDropDown(); return }
        suggestJob = lifecycleScope.launch {
            delay(SUGGEST_DEBOUNCE_MS)
            val live = YtSuggest.fetch(typed)
            if (!input.hasFocus() || input.text.toString() != typed) return@launch
            suggest.set(live, emptySet())
            if (live.isEmpty()) { input.dismissDropDown(); return@launch }
            input.post {
                if (!isFinishing && input.hasFocus() && suggest.items.isNotEmpty() && window.decorView.windowToken != null) runCatching {
                    input.dropDownWidth = input.width.coerceAtLeast(Ui.dp(240)); input.showDropDown()
                }
            }
        }
    }

    // ---------------- podgląd wygenerowanej listy ----------------

    private fun buildResult(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setTag(pl.iptv.tv.R.id.row_key, RESULT_TAG) }
        resultTitle = StremioUi.text(this, "", if (narrow) 17f else 19f, bold = true, lines = 2).apply { setPadding(Ui.dp(4), Ui.dp(4), 0, Ui.dp(2)) }
        resultStatus = StremioUi.text(this, EMPTY_HINT, 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(2), 0, Ui.dp(6)) }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        col.addView(resultTitle); col.addView(resultStatus); col.addView(bar, LinearLayout.LayoutParams(-1, -2))
        actions = flow().apply { visibility = View.GONE }
        if (narrow) actions.addView(StremioUi.button(this, EDIT_CRITERIA, PlayerIcon.BACK) { showPage(result = false) })
        playMusicBtn = StremioUi.button(this, PLAY_MUSIC, PlayerIcon.MUSIC) { play(music = true) }
        actions.addView(playMusicBtn)
        actions.addView(StremioUi.button(this, PLAY_VIDEO, PlayerIcon.VIDEO) { play(music = false) })
        actions.addView(StremioUi.button(this, SAVE, PlayerIcon.BOOKMARK_ADD) { save() })
        actions.addView(StremioUi.button(this, RESHUFFLE, PlayerIcon.SHUFFLE) { generate(again = true) })
        col.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(6) })
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@StubePlaylistCreatorActivity); adapter = this@StubePlaylistCreatorActivity.adapter
            itemAnimator = null; setTag(pl.iptv.tv.R.id.row_key, LIST_TAG); setItemViewCacheSize(8)
            isFocusable = false                                              // (7.34) kursor tylko na wierszach – pusta lista nie przejmuje fokusu (► z konfiguratora)
        }
        col.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        return col
    }

    private var busy = false
    private fun setBusy(on: Boolean) {
        busy = on
        bar.visibility = if (on) View.VISIBLE else View.GONE
        if (on) { bar.isIndeterminate = true; actions.visibility = View.GONE; resultStatus.text = "Komponowanie playlisty…" }
        genBtn.isEnabled = !on; genBtn.alpha = if (on) 0.5f else 1f
    }

    /** Telefon: płynne przejście formularz ↔ lista (przenikanie z lekkim przesunięciem; bez animacji, gdy wyłączone w motywie). */
    private fun showPage(result: Boolean, animate: Boolean = true) {
        if (!narrow) return
        val show = if (result) resultPage else formPage; val hide = if (result) formPage else resultPage
        backToForm.isEnabled = result
        if (show.visibility == View.VISIBLE && hide.visibility != View.VISIBLE) return
        show.animate().cancel(); hide.animate().cancel()
        hide.visibility = View.GONE
        show.visibility = View.VISIBLE
        if (!animate || Ui.anim == 0 || DevicePerformanceProfile.uiLow) { show.alpha = 1f; show.translationX = 0f; return }
        show.alpha = 0f; show.translationX = Ui.dp(28).toFloat() * (if (result) 1 else -1)
        show.animate().alpha(1f).translationX(0f).setDuration(200).withLayer().start()
    }

    /** Uruchamia generowanie; [again] – „Wymieszaj ponownie”: te same kryteria, świeży zestaw (poprzednie utwory na końcu kolejki wyboru). */
    fun generate(again: Boolean) {
        val c = if (again) s.generatedFor ?: s.criteria else s.criteria
        if (c.isEmpty) { toast(StubePlaylistGeneratorEngine.EMPTY_CRITERIA); return }
        if (busy) return
        val exclude = if (again) s.tracks.mapTo(HashSet()) { it.video.id } else emptySet()
        val salt = if (again) s.salt + 1 else 0
        setBusy(true); showPage(result = true)
        job?.cancel()
        job = lifecycleScope.launch {
            val r = try {
                StubePlaylistGeneratorEngine.generate(c, exclude, salt) { done, total ->
                    runOnUiThread { if (busy) { bar.isIndeterminate = false; bar.max = total.coerceAtLeast(1); bar.progress = done; resultStatus.text = "Komponowanie playlisty… $done / $total" } }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { GeneratedPlaylist(c, emptyList(), emptyList(), e.message ?: StubePlaylistGeneratorEngine.NOTHING_FOUND) }
            if (isFinishing || isDestroyed) return@launch
            setBusy(false)
            if (!r.ok) {
                // poprzednia lista zostaje; komunikat i powrót do kryteriów
                showResult(focus = false); resultStatus.text = r.error ?: StubePlaylistGeneratorEngine.NOTHING_FOUND
                if (s.tracks.isEmpty()) { showPage(result = false); toast(r.error ?: StubePlaylistGeneratorEngine.NOTHING_FOUND); genBtn.requestFocus() }
                return@launch
            }
            s.generatedFor = c; s.salt = salt; s.name = null
            s.tracks.clear(); s.tracks += r.tracks; s.spare.clear(); s.spare += r.spare
            adapter.notifyDataSetChanged(); list.scrollToPosition(0)
            showResult(focus = true)
        }
    }

    private fun name(): String = s.name ?: StubePlaylistGeneratorEngine.autoName(s.generatedFor ?: s.criteria, s.tracks.size)

    /** Nagłówek podglądu (nazwa, liczba i łączny czas) oraz widoczność akcji. */
    private fun showResult(focus: Boolean) {
        val has = s.tracks.isNotEmpty()
        actions.visibility = if (has && !busy) View.VISIBLE else View.GONE
        resultTitle.text = if (has) name() else ""
        resultTitle.visibility = if (has) View.VISIBLE else View.GONE
        if (!busy) resultStatus.text = if (!has) EMPTY_HINT else {
            val min = s.tracks.sumOf { StubeMixes.durationSec(it.video.duration) } / 60
            if (min > 0) "Utworów: ${s.tracks.size} · czas: ok. $min min" else "Utworów: ${s.tracks.size}"
        }
        if (focus && has) playMusicBtn.post { playMusicBtn.requestFocus() }
    }

    // ---------------- akcje ----------------

    /**
     * Lista jako aktywna kolejka STube od utworu [from]: [music] – tryb muzyczny (okładka, kolejka, teksty piosenek),
     * inaczej zwykły odtwarzacz wideo (teledyski). Ten sam silnik i kolejka co playlisty przesłane z telefonu ([StubeImportUi.start]).
     */
    fun play(music: Boolean, from: Int = 0) {
        val vids = s.tracks.map { it.video }
        if (vids.isEmpty()) return
        val i = from.coerceIn(0, vids.size - 1)
        Prefs.ytMusicView = music
        if (music) Prefs.ytLyrics = true
        lifecycleScope.launch { StubeImportUi.start(this@StubePlaylistCreatorActivity, vids.drop(i) + vids.take(i)) }
    }

    /**
     * Zapis do lokalnych playlist STube (Room – ta sama tabela co playlisty przesłane z telefonu: Biblioteka, „Twoje miksy”,
     * menu „Odtwórz jako kolejkę / Dodaj do kolejki / Usuń”). Na telefonie dodatkowo „Udostępnij” – lista „Wykonawca – Tytuł”,
     * którą STube na telewizorze przyjmuje jako playlistę (strona Wi-Fi / okno „＋”).
     */
    fun save() {
        val vids = s.tracks.map { it.video }
        if (vids.isEmpty()) return
        val auto = name()
        val share = if (TvResolution.isTv(this)) null else "Udostępnij" to { ShareLinks.share(this, auto, StubePlaylistGeneratorEngine.shareText(vids)); Unit }
        Dialogs.input(this, "Nazwa playlisty", auto, "Nazwa…", neutral = share) { typed ->
            val n = typed.ifBlank { auto }
            lifecycleScope.launch {
                val saved = StubeImport.save(StubeImport.Preview(n, "", StubePlaylistGeneratorEngine.KIND, vids, emptyList()))
                if (saved == null) { toast("Nie udało się zapisać playlisty"); return@launch }
                s.name = n; showResult(focus = false)
                I18n.makeToast(this@StubePlaylistCreatorActivity, "Zapisano playlistę „$n” (${vids.size} utworów)", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun swap(pos: Int) {
        val r = StubePlaylistGeneratorEngine.replacement(s.tracks, pos, s.spare) ?: run { toast(NO_SPARE); return }
        s.spare.remove(r); s.tracks[pos] = r
        adapter.notifyItemChanged(pos); showResult(focus = false)
    }

    private fun remove(pos: Int) {
        if (pos !in s.tracks.indices) return
        val hadFocus = list.findFocus() != null
        s.tracks.removeAt(pos)
        adapter.notifyItemRemoved(pos); adapter.notifyItemRangeChanged(pos, s.tracks.size - pos)
        showResult(focus = false)
        if (s.tracks.isEmpty()) { if (narrow) showPage(result = false) else genBtn.requestFocus() }
        else if (hadFocus) list.focusPosition(pos.coerceAtMost(s.tracks.size - 1), fallback = playMusicBtn)
    }

    /** OK na utworze: odtwarzanie od tej pozycji, wymiana albo usunięcie. */
    private fun trackMenu(t: GeneratedTrack) {
        fun at() = s.tracks.indexOf(t)
        CardSheet.actions(this, t.video.title, listOf(
            CardSheet.Action("Odtwórz od tego utworu (Tryb Muzyczny)", PlayerIcon.MUSIC, key = "gen_from_music") { at().takeIf { it >= 0 }?.let { play(true, it) } },
            CardSheet.Action("Odtwórz od tego utworu (Teledyski)", PlayerIcon.VIDEO, key = "gen_from_video") { at().takeIf { it >= 0 }?.let { play(false, it) } },
            CardSheet.Action(SWAP, PlayerIcon.REFRESH, key = "gen_swap") { at().takeIf { it >= 0 }?.let { swap(it) } },
            CardSheet.Action(REMOVE, PlayerIcon.CLOSE, key = "gen_remove") { at().takeIf { it >= 0 }?.let { remove(it) } },
        ), subtitle = listOf(t.video.channel, t.source).filter { it.isNotBlank() }.joinToString(" · "))
    }

    // ---------------- lista utworów ----------------

    private class TrackVH(root: View, val main: View, val num: TextView, val thumb: ImageView, val title: TextView, val sub: TextView,
                          val swap: View, val del: View) : RecyclerView.ViewHolder(root)

    /** Wiersz: [nr | miniatura | tytuł / kanał · czas · źródło] + przyciski „wymień” i „usuń” (pilot: ► z wiersza, dotyk: wprost). */
    private inner class TrackAdapter : RecyclerView.Adapter<TrackVH>() {
        override fun getItemCount() = s.tracks.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackVH {
            val c = parent.context
            val tw = Ui.dp(if (narrow) 80 else 96); val th = tw * 9 / 16
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(6) }
            }
            val main = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "item nozoom"; isFocusable = true; isClickable = true
                setPadding(Ui.dp(6), Ui.dp(6), Ui.dp(10), Ui.dp(6))
            }
            val num = StremioUi.text(c, size = 13f, tag2 = "text2").apply { gravity = Gravity.CENTER }
            val thumb = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Ui.withAlpha(Ui.text2, 0x30)) }
            Ui.roundClip(thumb, Ui.dp(8).toFloat())
            val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            val title = StremioUi.text(c, size = 15f, bold = true, lines = 1)
            val sub = StremioUi.text(c, size = 12f, tag2 = "text2", lines = 1).apply { setPadding(0, Ui.dp(2), 0, 0) }
            col.addView(title); col.addView(sub)
            main.addView(num, LinearLayout.LayoutParams(Ui.dp(28), -2))
            main.addView(thumb, LinearLayout.LayoutParams(tw, th).apply { marginEnd = Ui.dp(10) })
            main.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(main, LinearLayout.LayoutParams(0, -2, 1f))
            val swap = StremioUi.button(c, "", PlayerIcon.REFRESH) {}.apply { contentDescription = SWAP }
            val del = StremioUi.button(c, "", PlayerIcon.CLOSE) {}.apply { contentDescription = REMOVE }
            row.addView(swap, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(6) })
            row.addView(del, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(6) })
            val vh = TrackVH(row, main, num, thumb, title, sub, swap, del)
            main.setOnClickListener { s.tracks.getOrNull(vh.bindingAdapterPosition)?.let { trackMenu(it) } }
            main.setOnLongClickListener { s.tracks.getOrNull(vh.bindingAdapterPosition)?.let { trackMenu(it) }; true }
            swap.setOnClickListener { vh.bindingAdapterPosition.takeIf { it >= 0 }?.let { swap(it) } }
            del.setOnClickListener { vh.bindingAdapterPosition.takeIf { it >= 0 }?.let { remove(it) } }
            Ui.style(row)
            return vh
        }

        override fun onBindViewHolder(h: TrackVH, position: Int) {
            val t = s.tracks[position]; val v = t.video
            h.num.text = (position + 1).toString()
            h.title.text = v.title
            h.sub.text = listOf(v.channel, STubeScreen.duration(v.duration), t.source).filter { it.isNotBlank() }.joinToString(" · ")
            h.main.contentDescription = v.title
            coil.util.CoilUtils.dispose(h.thumb); h.thumb.setImageDrawable(null)
            val w = h.thumb.layoutParams.width
            if (v.thumb.isNotBlank()) h.thumb.load(STubeScreen.thumbUrl(v.thumb, w)) { crossfade(false); size(w, w * 9 / 16) }
        }
    }
}

/**
 * Układ „zawijany” pigułek i przycisków: dzieci w wierszach od lewej, nowy wiersz, gdy kolejne nie mieści się w szerokości.
 * Nawigacja pilotem – zwykłe szukanie fokusu po geometrii (◄ ► w wierszu, ▲ ▼ między wierszami); nic nie jest przycinane
 * (ramka / poświata zaznaczenia wychodzi poza pigułkę).
 */
class ChipFlow(c: Context) : ViewGroup(c) {
    var gapX = Ui.dp(8)
    var gapY = Ui.dp(8)

    init { clipChildren = false; clipToPadding = false }

    /** Wspólny przebieg pomiaru i rozmieszczenia; zwraca (najszersza linia, wysokość treści). */
    private fun walk(maxW: Int, place: Boolean): Pair<Int, Int> {
        var x = 0; var y = 0; var rowH = 0; var widest = 0
        for (i in 0 until childCount) {
            val ch = getChildAt(i)
            if (ch.visibility == GONE) continue
            val w = ch.measuredWidth; val h = ch.measuredHeight
            if (x > 0 && x + w > maxW) { x = 0; y += rowH + gapY; rowH = 0 }
            if (place) ch.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + w, paddingTop + y + h)
            x += w + gapX; rowH = maxOf(rowH, h); widest = maxOf(widest, x - gapX)
        }
        return widest to (y + rowH)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val unbounded = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
        val maxW = if (unbounded) Int.MAX_VALUE / 2 else (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val childW = if (unbounded) MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED) else MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
        val childH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) getChildAt(i).let { if (it.visibility != GONE) it.measure(childW, childH) }
        val (w, h) = walk(maxW, place = false)
        setMeasuredDimension(resolveSize(w + paddingLeft + paddingRight, widthMeasureSpec), resolveSize(h + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        walk((r - l - paddingLeft - paddingRight).coerceAtLeast(0), place = true)
    }
}
