package pl.iptv.tv.ui

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import pl.iptv.tv.data.StremioAccount
import pl.iptv.tv.data.StremioAddon
import pl.iptv.tv.data.StremioApi
import pl.iptv.tv.data.StremioStore

/**
 * Zarządzanie wtyczkami Stremio: lista wtyczek z konta (i dodanych z adresu) z przełącznikiem Włączona / Wyłączona.
 * Tylko włączone wtyczki biorą udział w wyszukiwaniu, katalogach, źródłach i napisach. Stan zapisany w bazie (Room).
 */
class StremioAddonsActivity : BaseActivity() {
    override val pausesLiveTv = true
    lateinit var adapter: StremioAddonAdapter; private set
    private lateinit var list: RecyclerView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // (7.35) telefon pionowo: wąskie marginesy, tytuł w osobnym wierszu, przyciski na całą szerokość (równe części, podpis w jednej
        // linii), wiersze wtyczek z samym przełącznikiem – dawniej nagłówek z trzema przyciskami nie mieścił się i ściskał tytuł
        val narrow = portraitPhone || resources.configuration.screenWidthDp < 600
        val side = Ui.dp(if (narrow) 12 else 40)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(side, Ui.dp(if (narrow) 10 else 20), side, Ui.dp(12)) }
        val header = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val title = StremioUi.text(this, "Wtyczki Stremio", if (narrow) 22f else 26f, "accent", bold = true)
        val add = StremioUi.button(this, if (narrow) "Dodaj" else "Dodaj z adresu", PlayerIcon.PLUS) { addByUrl() }
        // (7.8) odświeżanie zawsze: zmiany we wtyczkach na koncie (dodane / usunięte / nowe manifesty) i ręczne wtyczki
        val refresh = StremioUi.button(this, if (narrow) "Odśwież" else if (StremioAccount.loggedIn) "Odśwież z konta" else "Odśwież", PlayerIcon.REFRESH) { refreshFromAccount() }
        val settings = StremioUi.button(this, if (narrow) "Opcje" else StremioSettingsUi.TITLE, PlayerIcon.SETTINGS) { StremioSettingsUi.show(this) }
        val close = StremioUi.button(this, "", PlayerIcon.CLOSE) { finish() }.apply { contentDescription = "Zamknij" }
        if (narrow) {
            val top = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            top.addView(title, LinearLayout.LayoutParams(0, -2, 1f)); top.addView(close)
            root.addView(top)
            listOf(add, refresh, settings).forEachIndexed { i, b ->
                b.maxLines = 1; b.ellipsize = android.text.TextUtils.TruncateAt.END; b.textSize = 14f; b.setPadding(Ui.dp(8), Ui.dp(10), Ui.dp(8), Ui.dp(10))
                header.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = Ui.dp(6) })
            }
            root.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        } else {
            header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(add)
            listOf(refresh, settings, close).forEach { header.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) }) }
            root.addView(header)
        }
        status = StremioUi.text(this, if (narrow) STATUS_HINT_TOUCH else STATUS_HINT, if (narrow) 13f else 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(8), 0, Ui.dp(10)) }
        root.addView(status)
        adapter = StremioAddonAdapter(emptyList(), onToggle = { a, on -> toggle(a, on) }, onLong = { a -> removeMenu(a) }, onConfig = { a -> config(a) })
        adapter.compact = narrow
        list = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@StremioAddonsActivity); adapter = this@StremioAddonsActivity.adapter; itemAnimator = null
            clipToPadding = false; setPadding(0, 0, 0, Ui.dp(if (narrow) 24 else 8)) }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setThemedContent(root)
        if (narrow) androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            v.setPadding(side + b.left, Ui.dp(10) + b.top, side + b.right, Ui.dp(12) + b.bottom); ins
        }
        hintNarrow = narrow
        load(focus = true)
    }
    private var hintNarrow = false

    /** (7.35) Reguły zmienione poza tym ekranem (okno „Ustawienia Stremio”) – wiersze od razu aktualne. */
    private var seenRules = -1
    override fun onResume() {
        super.onResume()
        if (seenRules != R.version && ::adapter.isInitialized && adapter.items.isNotEmpty()) refreshRows()
        seenRules = R.version
    }

    private fun load(focus: Boolean = false) = lifecycleScope.launch {
        adapter.items = ordered(StremioStore.addons()); adapter.notifyDataSetChanged()
        if (adapter.items.isEmpty()) status.text = "Brak wtyczek – dodaj z adresu manifestu albo zaloguj się do konta Stremio."
        if (focus) list.focusPosition(0)
    }

    fun toggle(a: StremioAddon, on: Boolean) = lifecycleScope.launch {
        StremioStore.setEnabled(a.transportUrl, on)
        val i = adapter.items.indexOfFirst { it.first.transportUrl == a.transportUrl }
        adapter.items = ordered(StremioStore.addonsCache)
        if (i >= 0) adapter.notifyItemChanged(i) else adapter.notifyDataSetChanged()
    }

    // ---------------- (7.34) reguły wyszukiwania źródeł wtyczki ----------------

    private val R get() = pl.iptv.tv.data.AddonSearchRules

    /** Wtyczki w ręcznej kolejności źródeł (bez niej – kolejność konta). */
    private fun ordered(l: List<Pair<StremioAddon, Boolean>>) = R.sorted(l) { it.first.transportUrl }

    /** Wiersze od razu pokazują nowe reguły (zapis i [pl.iptv.tv.data.AddonSearchRules.rules] – już w `update`). */
    private fun refreshRows() { adapter.items = ordered(StremioStore.addonsCache); adapter.notifyDataSetChanged() }

    private fun rule(a: StremioAddon, change: (pl.iptv.tv.data.AddonSearchRule) -> pl.iptv.tv.data.AddonSearchRule) { R.update(a.transportUrl, change); refreshRows() }

    /** Przesunięcie wtyczki w kolejności źródeł (ta sama kolejność w każdej rozdzielczości). */
    private fun move(a: StremioAddon, d: Int) {
        val l = adapter.items.map { it.first.transportUrl }.toMutableList()
        val i = l.indexOf(a.transportUrl); val j = (i + d).coerceIn(0, l.size - 1)
        if (i < 0 || i == j) return
        l.add(j, l.removeAt(i))
        R.setOrder(l); refreshRows()
    }

    /** Przesunięcie wtyczki na sam początek / sam koniec kolejności źródeł. */
    private fun moveEdge(a: StremioAddon, top: Boolean) { R.moveToEdge(adapter.items.map { it.first.transportUrl }, a.transportUrl, top); refreshRows() }

    /** (7.35) Okno wielokrotnego wyboru (rodzaj źródeł / kodeki / dźwięk): pozycje ✔ / ✖, zostaje otwarte, zmiana od razu w regułach. */
    private fun pickSet(a: StremioAddon, title: String, all: List<String>, label: (String) -> String,
                        get: (pl.iptv.tv.data.AddonSearchRule) -> Set<String>, set: (pl.iptv.tv.data.AddonSearchRule, Set<String>) -> pl.iptv.tv.data.AddonSearchRule,
                        presets: List<Pair<String, Set<String>>> = emptyList(), onClose: () -> Unit) {
        fun mark(b: Boolean) = if (b) "✔" else "✖"
        val d = Dialogs.menuLive(this, title) {
            val cur = get(R.ruleFor(a.transportUrl))
            buildList<Pair<String, () -> Unit>> {
                // gotowe wybory (●  – bieżący): jedno OK zamiast zaznaczania pozycji po kolei
                presets.forEach { (name, keys) -> add("${if (cur == keys) "●" else "○"}  $name" to { rule(a) { x -> set(x, keys) } }) }
                all.forEach { k -> add("${mark(k in cur)}  ${label(k)}" to { rule(a) { x -> set(x, if (k in get(x)) get(x) - k else get(x) + k) } }) }
                if (presets.isEmpty()) add("Zaznacz wszystkie" to { rule(a) { x -> set(x, all.toSet()) } })
            }
        }
        d.setOnDismissListener { onClose() }
    }

    /**
     * OK na wtyczce: okno ustawień w stylu aktywnego motywu ([Dialogs.menuLive] – zostaje otwarte, etykiety odświeżane po każdej
     * zmianie): włączenie wtyczki, udział w wyszukiwaniu źródeł, kolejność (wyżej / niżej / na samą górę / na sam dół),
     * rozdzielczości, limit wyników oraz (7.35) rodzaj źródeł, kodeki obrazu i rodzaje dźwięku.
     */
    fun config(a: StremioAddon) {
        var on = adapter.items.firstOrNull { it.first.transportUrl == a.transportUrl }?.second ?: true
        fun mark(b: Boolean) = if (b) "✔" else "✖"
        var sub = false
        var dialog: androidx.appcompat.app.AlertDialog? = null
        fun open() {
            val d = Dialogs.menuLive(this, a.name) {
                val r = R.ruleFor(a.transportUrl)
                buildList<Pair<String, () -> Unit>> {
                    add("${mark(on)}  Wtyczka ${if (on) "włączona" else "wyłączona"} (katalogi, napisy, źródła)" to { on = !on; toggle(a, on); Unit })
                    if ("stream" in a.resourceNames) {
                        add("${mark(r.enabled)}  Wyszukiwanie źródeł" to { rule(a) { it.copy(enabled = !it.enabled) } })
                        add(MOVE_TOP to { moveEdge(a, true) })
                        add("▲  Wyżej w kolejności źródeł" to { move(a, -1) })
                        add("▼  Niżej w kolejności źródeł" to { move(a, 1) })
                        add(MOVE_BOTTOM to { moveEdge(a, false) })
                        R.RESOLUTIONS.forEach { res ->
                            add("${mark(res in r.allowedResolutions)}  Rozdzielczość ${R.label(res)}" to {
                                rule(a) { x -> x.copy(allowedResolutions = if (res in x.allowedResolutions) x.allowedResolutions - res else x.allowedResolutions + res) } })
                        }
                        add("Limit wyników z rozdzielczości: ${R.limitLabel(r.maxResultsPerResolution)}  ▸" to {
                            rule(a) { x -> x.copy(maxResultsPerResolution = R.LIMITS[(R.LIMITS.indexOf(x.maxResultsPerResolution) + 1) % R.LIMITS.size]) } })
                        add("$KINDS_TITLE: ${R.summary(R.KINDS, r.kinds, R::kindLabel)}  ▸" to {
                            sub = true; dialog?.dismiss()
                            pickSet(a, "$KINDS_TITLE – ${a.name}", R.KINDS, R::kindLabel, { it.kinds }, { x, s -> x.copy(kinds = s) },
                                presets = listOf(KINDS_ALL to R.KINDS.toSet(), KINDS_CLOUD to setOf(R.KIND_CACHED))) { sub = false; open() } })
                        add("$CODECS_TITLE: ${R.summary(R.CODECS, r.codecs, R::codecLabel)}  ▸" to {
                            sub = true; dialog?.dismiss()
                            pickSet(a, "$CODECS_TITLE – ${a.name}", R.CODECS, R::codecLabel, { it.codecs }, { x, s -> x.copy(codecs = s) }) { sub = false; open() } })
                        add("$AUDIO_TITLE: ${R.summary(R.AUDIO, r.audio, R::audioLabel)}  ▸" to {
                            sub = true; dialog?.dismiss()
                            pickSet(a, "$AUDIO_TITLE – ${a.name}", R.AUDIO, R::audioLabel, { it.audio }, { x, s -> x.copy(audio = s) }) { sub = false; open() } })
                        if (R.customOrder) add("↺  Kolejność automatyczna (wszystkie wtyczki)" to { R.resetOrder(); refreshRows() })
                    }
                }
            }
            dialog = d
            d.setOnDismissListener { if (!sub) list.focusPosition(adapter.items.indexOfFirst { it.first.transportUrl == a.transportUrl }.coerceAtLeast(0)) }
        }
        open()
    }

    private fun addByUrl()
 = Dialogs.input(this, "Adres wtyczki (manifest.json)", "", "https://…/manifest.json") { url ->
        if (url.isBlank()) return@input
        lifecycleScope.launch {
            runCatching { StremioStore.addCustom(url) }
                .onSuccess { I18n.makeToast(this@StremioAddonsActivity, "Dodano: ${it.name}", Toast.LENGTH_SHORT).show(); load() }
                .onFailure { I18n.makeToast(this@StremioAddonsActivity, "Nie udało się dodać: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    companion object {
        const val STATUS_HINT = "OK – ustawienia wtyczki (źródła, kolejność, rozdzielczości, kodeki, dźwięk, limit) · przytrzymaj OK – usuń"
        const val STATUS_HINT_TOUCH = "Dotknij – ustawienia wtyczki · przytrzymaj – usuń"
        const val MOVE_TOP = "⤒  Przesuń na samą górę"
        const val MOVE_BOTTOM = "⤓  Przesuń na sam dół"
        const val KINDS_TITLE = "Rodzaj źródeł"
        const val KINDS_ALL = "Wszystkie rodzaje"
        const val KINDS_CLOUD = "Tylko chmura (debrid – gotowe od razu)"
        const val CODECS_TITLE = "Kodeki obrazu"
        const val AUDIO_TITLE = "Rodzaje dźwięku"
    }

    private var refreshing = false

    private fun refreshFromAccount() {
        if (refreshing) return
        refreshing = true
        status.text = "Odświeżanie wtyczek…"
        lifecycleScope.launch {
            runCatching { StremioStore.refreshAddons() }
                .onSuccess { n -> I18n.makeToast(this@StremioAddonsActivity, "Wtyczki odświeżone ($n)", Toast.LENGTH_SHORT).show() }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                    I18n.makeToast(this@StremioAddonsActivity, "Błąd odświeżania: ${it.message}", Toast.LENGTH_LONG).show() }
            refreshing = false
            status.text = if (hintNarrow) STATUS_HINT_TOUCH else STATUS_HINT
            load()
        }
    }

    private fun removeMenu(a: StremioAddon) = Dialogs.menu(this, a.name, listOf(
        "✖ Usuń z listy" to { lifecycleScope.launch { StremioStore.remove(a.transportUrl); load() }; Unit },
        "ℹ ${a.transportUrl}" to {},
    ))
}
