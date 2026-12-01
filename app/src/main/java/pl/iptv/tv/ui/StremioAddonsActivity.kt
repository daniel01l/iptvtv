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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(40), Ui.dp(20), Ui.dp(40), Ui.dp(12)) }
        val header = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        header.addView(StremioUi.text(this, "Wtyczki Stremio", 26f, "accent", bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(StremioUi.button(this, "Dodaj z adresu", PlayerIcon.PLUS) { addByUrl() })
        // (7.8) odświeżanie zawsze: zmiany we wtyczkach na koncie (dodane / usunięte / nowe manifesty) i ręczne wtyczki
        header.addView(StremioUi.button(this, if (StremioAccount.loggedIn) "Odśwież z konta" else "Odśwież", PlayerIcon.REFRESH) { refreshFromAccount() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
        header.addView(StremioUi.button(this, "", PlayerIcon.CLOSE) { finish() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(8) })
        root.addView(header)
        status = StremioUi.text(this, STATUS_HINT, 14f, "text2").apply { setPadding(Ui.dp(4), Ui.dp(8), 0, Ui.dp(10)) }
        root.addView(status)
        adapter = StremioAddonAdapter(emptyList(), onToggle = { a, on -> toggle(a, on) }, onLong = { a -> removeMenu(a) }, onConfig = { a -> config(a) })
        list = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@StremioAddonsActivity); adapter = this@StremioAddonsActivity.adapter; itemAnimator = null }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setThemedContent(root)
        load(focus = true)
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

    /**
     * OK na wtyczce: okno ustawień w stylu aktywnego motywu ([Dialogs.menuLive] – zostaje otwarte, etykiety odświeżane po każdej
     * zmianie): włączenie wtyczki, udział w wyszukiwaniu źródeł, kolejność, rozdzielczości, limit wyników.
     */
    fun config(a: StremioAddon) {
        var on = adapter.items.firstOrNull { it.first.transportUrl == a.transportUrl }?.second ?: true
        fun mark(b: Boolean) = if (b) "✔" else "✖"
        val d = Dialogs.menuLive(this, a.name) {
            val r = R.ruleFor(a.transportUrl)
            buildList<Pair<String, () -> Unit>> {
                add("${mark(on)}  Wtyczka ${if (on) "włączona" else "wyłączona"} (katalogi, napisy, źródła)" to { on = !on; toggle(a, on); Unit })
                if ("stream" in a.resourceNames) {
                    add("${mark(r.enabled)}  Wyszukiwanie źródeł" to { rule(a) { it.copy(enabled = !it.enabled) } })
                    add("▲  Wyżej w kolejności źródeł" to { move(a, -1) })
                    add("▼  Niżej w kolejności źródeł" to { move(a, 1) })
                    R.RESOLUTIONS.forEach { res ->
                        add("${mark(res in r.allowedResolutions)}  Rozdzielczość ${R.label(res)}" to {
                            rule(a) { x -> x.copy(allowedResolutions = if (res in x.allowedResolutions) x.allowedResolutions - res else x.allowedResolutions + res) } })
                    }
                    add("Limit wyników z rozdzielczości: ${R.limitLabel(r.maxResultsPerResolution)}  ▸" to {
                        rule(a) { x -> x.copy(maxResultsPerResolution = R.LIMITS[(R.LIMITS.indexOf(x.maxResultsPerResolution) + 1) % R.LIMITS.size]) } })
                    if (R.customOrder) add("↺  Kolejność automatyczna (wszystkie wtyczki)" to { R.resetOrder(); refreshRows() })
                }
            }
        }
        d.setOnDismissListener { list.focusPosition(adapter.items.indexOfFirst { it.first.transportUrl == a.transportUrl }.coerceAtLeast(0)) }
    }

    private fun addByUrl() = Dialogs.input(this, "Adres wtyczki (manifest.json)", "", "https://…/manifest.json") { url ->
        if (url.isBlank()) return@input
        lifecycleScope.launch {
            runCatching { StremioStore.addCustom(url) }
                .onSuccess { I18n.makeToast(this@StremioAddonsActivity, "Dodano: ${it.name}", Toast.LENGTH_SHORT).show(); load() }
                .onFailure { I18n.makeToast(this@StremioAddonsActivity, "Nie udało się dodać: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    companion object {
        const val STATUS_HINT = "OK – ustawienia wtyczki (źródła, kolejność, rozdzielczości, limit) · przytrzymaj OK – usuń"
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
            status.text = STATUS_HINT
            load()
        }
    }

    private fun removeMenu(a: StremioAddon) = Dialogs.menu(this, a.name, listOf(
        "✖ Usuń z listy" to { lifecycleScope.launch { StremioStore.remove(a.transportUrl); load() }; Unit },
        "ℹ ${a.transportUrl}" to {},
    ))
}
