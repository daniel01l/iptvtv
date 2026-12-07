package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.AddonSearchRules
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StremioTmdb
import pl.iptv.tv.data.StremioTop10

/**
 * (7.35) Ustawienia Stremio – jedna definicja pozycji ([items]) dla dwóch miejsc:
 *  - Ustawienia → karta „Stremio” ([SettingsActivity] rysuje je swoimi wierszami),
 *  - okno „Ustawienia Stremio” ([show]) otwierane z paska Stremio i z menedżera wtyczek – bez przechodzenia do Ustawień.
 * Obie strony czytają i zapisują te same wartości ([Prefs], [AddonSearchRules]), więc są zawsze zgodne; okno po każdej zmianie
 * rysuje pozycje od nowa (bez przeskoku kursora – [Ui.parkFocus]), a karta Ustawień buduje się z bieżących wartości przy wejściu.
 * Wygląd okna – paleta aktywnego motywu ([CardSheet.palette]: Nowoczesny / Nowoczesny v2).
 */
object StremioSettingsUi {
    const val TITLE = "Ustawienia Stremio"
    const val ENGINE_TITLE = "Silnik odtwarzacza Stremio"
    const val ENGINE_AUTO = 0
    const val ENGINE_SOFTWARE = 1
    const val ENGINE_EXTERNAL = 2
    /** (7.36) Wbudowany LibVLC ([StremioVlcPlayerActivity]). */
    const val ENGINE_VLC = 3
    // (po 7.45) sekcja „Obraz i kolory”
    const val PIC_KEY = "pic_"
    val PIC_BRIGHTNESS = (-50..50 step 10).toList()
    val PIC_CONTRAST = (50..150 step 10).toList()
    val PIC_SATURATION = (0..200 step 20).toList()
    val PIC_WARMTH = (-50..50 step 10).toList()
    const val PIC_RESET_TITLE = "Resetuj obraz i kolory"
    const val PIC_NOTE = "Ustawienia kolorów są wspólne z oknem „Obraz i kolory” w odtwarzaczu (dokładniejsze suwaki, podgląd na żywo). Działają w odtwarzaczu Media3; LibVLC ich nie stosuje."
    val ENGINE_LABELS = listOf("Automatyczny (Media3)", "Media3 – tryb zgodności", "Odtwarzacz zewnętrzny", "LibVLC (wbudowany)")
    val ENGINE_NOTES = listOf(
        "Dekodery sprzętowe telewizora, FFmpeg dla dźwięku; przy błędzie dekodera sam przechodzi w tryb zgodności",
        "Dekodery programowe i FFmpeg od początku, dźwięk jako PCM – dla źródeł bez obrazu / dźwięku na dekoderach sprzętowych",
        "Każde źródło otwierane w wybranej aplikacji (np. VLC, Just Player) – postęp oglądania nie jest wtedy zapisywany",
        "Własne dekodery i demuksery VLC (nietypowe pliki, dźwięk DTS / TrueHD, napisy w pliku); prostszy pasek – bez Cast i obrazu w obrazie",
    )
    const val ADDONS_TITLE = "Menedżer wtyczek (źródła, kolejność, filtry)"
    const val TORRENT_TITLE = "Serwer źródeł P2P (TorrServer / serwer Stremio)"
    const val TMDB_TITLE = "Klucz TMDB i sekcje TOP 10"
    const val TOP10_HOURS = "Odświeżanie Top 10"
    const val TOP10_NOW = "Odśwież Top 10 teraz"
    const val TASTE_TITLE = "Dopasuj rekomendacje („Dopasowane dla Ciebie”)"
    const val SUB_SIZE = "Rozmiar napisów"
    const val SUB_COLOR = "Kolor napisów"
    const val SUB_POS = "Położenie napisów"
    const val ORDER_RESET = "Kolejność wtyczek: automatyczna"
    const val GROUPS_TITLE = "Układ listy źródeł"
    val GROUPS_LABELS = listOf("Według rozdzielczości", "Według wtyczek")
    val GROUPS_NOTES = listOf(
        "Grupy 4K, 1080p, 720p… – w każdej źródła wszystkich wtyczek",
        "Grupy z nazwami wtyczek w kolejności z Menedżera Wtyczek – po wejściu źródła tej wtyczki od najwyższej rozdzielczości",
    )
    const val ITEM_TAG = "stremio_set:"

    sealed class Item {
        class Header(val title: String) : Item()
        class Note(val text: String) : Item()
        class Toggle(val key: String, val title: String, val get: () -> Boolean, val set: (Boolean) -> Unit) : Item()
        class Choice(val key: String, val title: String, val options: List<String>, val descriptions: List<String> = emptyList(),
                     val get: () -> Int, val set: (Int) -> Unit) : Item()
        /** [run] dostaje ekran i funkcję odświeżenia widoku (wywołać po zmianie wartości). */
        class Action(val key: String, val title: String, val value: () -> String? = { null }, val run: (Activity, () -> Unit) -> Unit) : Item()
    }

    private fun hourLabel(h: Int) = if (h % 24 == 0) (h / 24).let { d -> if (d == 1) "co 1 dzień" else "co $d dni" } + " ($h h)" else "co $h h"

    /** Stan klucza usługi głosu (bez pokazywania całego klucza). */
    private fun keyState(k: String) = if (k.isBlank()) "brak" else "zapisany (…" + k.takeLast(4) + ")"

    private fun toast(a: Activity, s: String) = I18n.makeToast(a, s, Toast.LENGTH_SHORT).show()

    /** Pozycje w kolejności wyświetlania; [host] – ekran, z którego otwarto (menedżer wtyczek nie pokazuje odnośnika do siebie). */
    /** (Po 7.40) Konto Stremio w oknie ustawień otwartym z pulpitu („Profil i opcje”). */
    const val ACCOUNT_HEADER = "Konto"; const val ACCOUNT_TITLE = "Konto Stremio"
    const val ACCOUNT_NONE = "niezalogowane – OK otwiera logowanie"
    const val ACCOUNT_SYNC_ON = "Synchronizacja historii: włączona"; const val ACCOUNT_SYNC_OFF = "Synchronizacja historii: wyłączona"
    const val ACCOUNT_LOGOUT = "Wyloguj"
    /** Ostatnio pokazane pozycje okna konta (testy). */
    var accountActions: List<String> = emptyList(); private set

    /** Niezalogowany – ekran Stremio z logowaniem (kod QR / e-mail); zalogowany – okno konta: synchronizacja, wylogowanie. */
    fun account(a: Activity, refresh: () -> Unit) {
        if (!pl.iptv.tv.data.StremioAccount.loggedIn) { accountActions = emptyList(); a.startActivity(Intent(a, StremioActivity::class.java)); return }
        val scope = (a as? LifecycleOwner)?.lifecycleScope
        val entries = listOf<Pair<String, () -> Unit>>(
            (if (Prefs.stremioSync == 1) ACCOUNT_SYNC_ON else ACCOUNT_SYNC_OFF) to {
                Prefs.stremioSync = if (Prefs.stremioSync == 1) 0 else 1
                if (Prefs.stremioSync == 1) scope?.launch { runCatching { pl.iptv.tv.data.StremioStore.syncLibrary() } }
                refresh()
            },
            ACCOUNT_LOGOUT to {
                scope?.launch {
                    runCatching { pl.iptv.tv.data.StremioApi.logout(pl.iptv.tv.data.StremioAccount.authKey) }
                    pl.iptv.tv.data.StremioAccount.clear(); pl.iptv.tv.data.StremioStore.forgetAccount(); Prefs.stremioGuest = false
                    refresh()
                }
                Unit
            })
        accountActions = entries.map { it.first }
        Dialogs.menu(a, "$ACCOUNT_TITLE – ${pl.iptv.tv.data.StremioAccount.email}", entries)
    }

    fun items(host: Activity? = null): List<Item> = buildList {
        if (host is ModernHomeActivity) {
            add(Item.Header(ACCOUNT_HEADER))
            add(Item.Action("account", ACCOUNT_TITLE, { if (pl.iptv.tv.data.StremioAccount.loggedIn) pl.iptv.tv.data.StremioAccount.email else ACCOUNT_NONE }) { a, refresh -> account(a, refresh) })
        }
        add(Item.Header("Odtwarzacz"))
        add(Item.Choice("engine", ENGINE_TITLE, ENGINE_LABELS, ENGINE_NOTES, { Prefs.stremioPlayerKind.coerceIn(ENGINE_LABELS.indices) }) { Prefs.stremioPlayerKind = it })
        val P = StremioPlayerActivity
        add(Item.Choice("sub_size", SUB_SIZE, P.SUB_SIZES.map { it.second }, emptyList(), { Prefs.stremioSubSize.coerceIn(P.SUB_SIZES.indices) }) { Prefs.stremioSubSize = it })
        add(Item.Choice("sub_color", SUB_COLOR, P.SUB_COLORS.map { it.second }, emptyList(), { Prefs.stremioSubColor.coerceIn(P.SUB_COLORS.indices) }) { Prefs.stremioSubColor = it })
        add(Item.Choice("sub_pos", SUB_POS, P.SUB_POSITIONS.map { it.second }, emptyList(), { Prefs.stremioSubPos.coerceIn(P.SUB_POSITIONS.indices) }) { Prefs.stremioSubPos = it })

        add(Item.Toggle("sub_translate", pl.iptv.tv.data.SubTranslate.TOGGLE, { Prefs.stremioSubTranslate }) { Prefs.stremioSubTranslate = it })
        add(Item.Note("Bez polskich napisów w menu „Napisy” odtwarzacza (Media3 i LibVLC) pojawia się „Polski – tłumaczenie AI (z angielskiego)”. Do usługi tłumaczenia wysyłany jest tylko tekst napisów; wynik jest zapamiętywany na urządzeniu."))


        // (7.40) Lektor AI (PL): tryb, głos, napisy na ekranie, ściszanie filmu, klucze usług głosu
        val N = AiNarrator; val T = pl.iptv.tv.data.NarratorTts
        add(Item.Header(N.TITLE))
        add(Item.Choice("narrator_mode", N.TITLE, N.MODE_LABELS, N.MODE_NOTES, { Prefs.narratorMode }) { Prefs.narratorMode = it })
        add(Item.Choice("narrator_voice", N.VOICE_TITLE, T.LABELS, T.NOTES, { Prefs.narratorVoice.coerceIn(T.LABELS.indices) }) { Prefs.narratorVoice = it })
        add(Item.Choice("narrator_engine", T.ENGINE_TITLE, T.ENGINE_LABELS, T.ENGINE_NOTES, { Prefs.narratorEngine }) { Prefs.narratorEngine = it })
        add(Item.Action("narrator_test", N.TEST_TITLE, { T.LABELS.getOrElse(T.chain().first()) { "" } }) { a, _ ->
            (a as? LifecycleOwner)?.lifecycleScope?.let { N.test(a, it) } })
        add(Item.Toggle("narrator_subs", N.SHOW_SUBS, { Prefs.narratorShowSubs }) { Prefs.narratorShowSubs = it })
        add(Item.Choice("narrator_duck", N.DUCK_TITLE, N.DUCK_LEVELS.map { "$it %" }, emptyList(),
            { N.duckIndex(Prefs.narratorDuck) }) { Prefs.narratorDuck = N.DUCK_LEVELS[it] })
        add(Item.Action("narrator_az_key", "Klucz Azure Speech (głosy Marek / Zofia)", { keyState(Prefs.narratorAzureKey) }) { a, refresh ->
            Dialogs.input(a, "Klucz Azure Speech", Prefs.narratorAzureKey, "klucz zasobu Speech z portalu Azure") { v -> Prefs.narratorAzureKey = v; refresh() } })
        add(Item.Action("narrator_az_region", "Region zasobu Azure Speech", { Prefs.narratorAzureRegion }) { a, refresh ->
            Dialogs.input(a, "Region Azure Speech", Prefs.narratorAzureRegion, "np. westeurope, polandcentral") { v -> Prefs.narratorAzureRegion = v; refresh() } })
        add(Item.Action("narrator_el_key", "Klucz ElevenLabs", { keyState(Prefs.narratorElevenKey) }) { a, refresh ->
            Dialogs.input(a, "Klucz ElevenLabs", Prefs.narratorElevenKey, "klucz API z konta ElevenLabs") { v -> Prefs.narratorElevenKey = v; refresh() } })
        add(Item.Action("narrator_el_voice", "Głos ElevenLabs (identyfikator)", { Prefs.narratorElevenVoice.ifBlank { "domyślny" } }) { a, refresh ->
            Dialogs.input(a, "Identyfikator głosu ElevenLabs", Prefs.narratorElevenVoice, "Voice ID (20 znaków) albo nazwa głosu z „My Voices”; puste – domyślny") { v -> Prefs.narratorElevenVoice = v; refresh() } })
        add(Item.Action("narrator_oa_key", "Klucz OpenAI (TTS)", { keyState(Prefs.narratorOpenAiKey) }) { a, refresh ->
            Dialogs.input(a, "Klucz OpenAI", Prefs.narratorOpenAiKey, "klucz API z konta OpenAI") { v -> Prefs.narratorOpenAiKey = v; refresh() } })
        add(Item.Note(N.NOTE))

        // (po 7.45) obraz i kolory odtwarzacza – te same wartości co okno „Obraz i kolory” w odtwarzaczu ([PictureAdjust])
        add(Item.Header(PictureAdjust.TITLE))
        run {
            val A = PictureAdjust
            fun near(l: List<Int>, v: Int) = l.indices.minByOrNull { kotlin.math.abs(l[it] - v) } ?: 0
            add(Item.Choice(PIC_KEY + "profile", StremioPlayerActivity.PIC_PROFILE, PictureAdjust.Profile.entries.map { it.label },
                get = { A.current().profile.ordinal }, set = { A.save(A.current().copy(profile = PictureAdjust.Profile.entries[it])) }))
            add(Item.Choice(PIC_KEY + "brightness", StremioPlayerActivity.PIC_BRIGHTNESS, PIC_BRIGHTNESS.map { A.signed(it) },
                get = { near(PIC_BRIGHTNESS, A.current().brightness) }, set = { A.save(A.current().copy(brightness = PIC_BRIGHTNESS[it])) }))
            add(Item.Choice(PIC_KEY + "contrast", StremioPlayerActivity.PIC_CONTRAST, PIC_CONTRAST.map { A.percent(it) },
                get = { near(PIC_CONTRAST, A.current().contrast) }, set = { A.save(A.current().copy(contrast = PIC_CONTRAST[it])) }))
            add(Item.Choice(PIC_KEY + "saturation", StremioPlayerActivity.PIC_SATURATION, PIC_SATURATION.map { A.percent(it) },
                get = { near(PIC_SATURATION, A.current().saturation) }, set = { A.save(A.current().copy(saturation = PIC_SATURATION[it])) }))
            add(Item.Choice(PIC_KEY + "warmth", A.WARMTH_LABEL, PIC_WARMTH.map { A.signed(it) },
                get = { near(PIC_WARMTH, A.current().warmth) }, set = { A.save(A.current().copy(warmth = PIC_WARMTH[it])) }))
            add(Item.Action(PIC_KEY + "reset", PIC_RESET_TITLE, { if (A.current().isDefault) "domyślne" else null }) { _, refresh -> A.save(A.DEFAULT); refresh() })
            add(Item.Note(PIC_NOTE))
        }

        add(Item.Header("Wtyczki i źródła"))
        if (host !is StremioAddonsActivity) add(Item.Action("addons", ADDONS_TITLE) { a, _ -> a.startActivity(Intent(a, StremioAddonsActivity::class.java)) })
        add(Item.Choice("src_groups", GROUPS_TITLE, GROUPS_LABELS, GROUPS_NOTES, { Prefs.stremioSourceGroups }) { Prefs.stremioSourceGroups = it })
        if (AddonSearchRules.customOrder) add(Item.Action("order_reset", ORDER_RESET, { "ustawiona ręcznie – OK przywraca" }) { a, refresh ->
            AddonSearchRules.resetOrder(); toast(a, "Kolejność wtyczek – automatyczna"); refresh() })
        add(Item.Action("torrent", TORRENT_TITLE, { Prefs.torrentServer.ifBlank { "na tym urządzeniu" } }) { a, refresh ->
            Dialogs.input(a, "Serwer torrent (P2P)", Prefs.torrentServer, "np. 192.168.1.10:11470 albo 127.0.0.1:8090") { v -> Prefs.torrentServer = v.trim(); refresh() } })
        add(Item.Note("Filtry źródeł (rozdzielczości, rodzaj źródeł, kodeki, dźwięk, limit) i kolejność ustawiasz dla każdej wtyczki w menedżerze – lista źródeł tytułu od razu je stosuje."))

        add(Item.Header("Tablica i Top 10"))
        add(Item.Action("tmdb", TMDB_TITLE, { if (StremioTmdb.available) "${StremioTop10.enabledPlatforms.size} z ${StremioTop10.PLATFORMS.size} platform" else "brak klucza" }) { a, refresh ->
            TmdbKeyUi.show(a, onTop10Changed = { refresh() }) { refresh() } })
        val hours = StremioTop10.HOUR_CHOICES
        add(Item.Choice("top10_hours", TOP10_HOURS, hours.map(::hourLabel), hours.map { if (it == StremioTop10.DEFAULT_HOURS) "Zalecane – trendy tygodnia zmieniają się w ciągu dnia" else "" },
            { hours.indexOf(Prefs.stremioTop10Hours).let { if (it < 0) hours.indexOf(StremioTop10.DEFAULT_HOURS) else it } }) { Prefs.stremioTop10Hours = hours[it] })
        add(Item.Action("top10_now", TOP10_NOW) { a, _ ->
            if (!StremioTmdb.available) { toast(a, "Top 10 wymaga klucza TMDB (Stremio → ★ Klucz TMDB)"); return@Action }
            StremioTop10.init(a); toast(a, "Pobieranie Top 10…")
            (a as? LifecycleOwner)?.lifecycleScope?.launch {
                val changed = runCatching { StremioTop10.refreshStale(StremioTop10.rows(null), force = true) }.getOrDefault(emptyList())
                toast(a, "Top 10 odświeżone (${changed.size} z ${StremioTop10.rows(null).size} rzędów zmienionych)")
            }
        })
        add(Item.Action("taste", TASTE_TITLE) { a, _ -> a.startActivity(Intent(a, StremioTasteActivity::class.java)) })

        add(Item.Header(SettingsActivity.VOD_HEADER))
        add(Item.Toggle("vod_separate", SettingsActivity.VOD_SEPARATE_TOGGLE, { Prefs.vodSeparate }) { Prefs.vodSeparate = it; pl.iptv.tv.data.Repository.reapply() })
    }

    /** Wartość pozycji wyboru jako tekst. */
    fun valueOf(c: Item.Choice): String = c.options.getOrElse(c.get()) { "" }

    /** Ostatnio otwarte okno (testy / zamknięcie przy wyjściu z ekranu). */
    var shown: android.app.Dialog? = null; private set

    /**
     * Okno „Ustawienia Stremio” nad bieżącym ekranem (bez otwierania Ustawień): karty w palecie motywu, przełączniki w miejscu,
     * wybory w oknie kart ([Dialogs.choiceCards]); [onClose] – po zamknięciu (ekran pod spodem odświeża to, co zależy od ustawień).
     */
    fun show(a: Activity, onClose: () -> Unit = {}): android.app.Dialog = sheet(a, TITLE, { items(it) }, "engine", onClose)

    /**
     * (7.39) Wspólne okno ustawień modułu (Stremio, STube): tytuł, pozycje z [itemsOf] (rysowane od nowa po każdej zmianie – wartości
     * zawsze aktualne), kursor startowy na [firstKey].
     */
    fun sheet(a: Activity, title: String, itemsOf: (Activity) -> List<Item>, firstKey: String?, onClose: () -> Unit = {}): android.app.Dialog {
        val p = CardSheet.palette()
        val d = android.app.Dialog(a)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = CardSheet.panelBg(p); setPadding(Ui.dp(20), Ui.dp(18), Ui.dp(20), Ui.dp(16)) }
        root.addView(TextView(a).apply { text = title; textSize = 20f; setTextColor(p.text); setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(Ui.dp(4), 0, 0, Ui.dp(10)) })
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; clipToPadding = false; clipChildren = false
            setPadding(Ui.dp(CardSheet.ROOM_X_DP), Ui.dp(CardSheet.ROOM_Y_DP), Ui.dp(CardSheet.ROOM_X_DP), Ui.dp(CardSheet.ROOM_Y_DP)) }
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipToPadding = false; addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val done = CardSheet.pill(a, "Gotowe", p) { d.dismiss() }.apply { id = View.generateViewId(); CardSheet.focusScale(this) }
        root.addView(done, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END; topMargin = Ui.dp(10) })

        var firstCard = ""
        fun render(focusKey: String?) {
            val keeper = if (d.isShowing && list.findFocus() != null) Ui.parkFocus(d.window?.decorView as? ViewGroup) else null
            list.removeAllViews()
            val cards = ArrayList<View>()
            fun card(key: String, title: String, value: String?, switch: Boolean?, onClick: () -> Unit): View = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                isFocusable = true; isClickable = true; id = View.generateViewId(); tag = ITEM_TAG + key
                background = CardSheet.cardBg(p); setPadding(Ui.dp(16), Ui.dp(11), Ui.dp(16), Ui.dp(11))
                val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true }
                col.addView(TextView(a).apply { text = title; textSize = 15f; setTextColor(CardSheet.textColors(p)); isDuplicateParentStateEnabled = true; setTypeface(typeface, android.graphics.Typeface.BOLD) })
                if (!value.isNullOrBlank()) col.addView(TextView(a).apply { text = value; textSize = 13f; setTextColor(CardSheet.textColors(p, secondary = true)); isDuplicateParentStateEnabled = true })
                addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                if (switch != null) addView(ImageView(a).apply { setImageDrawable(CardSheet.Switch(switch, p)); isDuplicateParentStateEnabled = true },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(12) })
                contentDescription = title + (if (switch != null) (if (switch) ": włączone" else ": wyłączone") else value?.let { ": $it" }.orEmpty())
                setOnClickListener { onClick() }
                CardSheet.focusScale(this)
            }
            itemsOf(a).forEach { it ->
                when (it) {
                    is Item.Header -> list.addView(TextView(a).apply { text = it.title.uppercase(); textSize = 12f; setTextColor(p.text2); letterSpacing = 0.08f
                        setPadding(Ui.dp(6), Ui.dp(if (list.childCount == 0) 0 else 12), 0, Ui.dp(6)) })
                    is Item.Note -> list.addView(TextView(a).apply { text = it.text; textSize = 12.5f; setTextColor(p.text2); setPadding(Ui.dp(6), Ui.dp(2), Ui.dp(6), Ui.dp(6)) })
                    is Item.Toggle -> cards += card(it.key, it.title, null, it.get()) { it.set(!it.get()); render(it.key) }
                    is Item.Choice -> cards += card(it.key, it.title, valueOf(it), null) {
                        Dialogs.choiceCards(a, it.title, it.options, it.get(), it.descriptions) { i -> it.set(i); render(it.key) }
                    }
                    is Item.Action -> cards += card(it.key, it.title, it.value(), null) { it.run(a) { if (d.isShowing) render(it.key) } }
                }
                if (it !is Item.Header && it !is Item.Note) list.addView(cards.last(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(8) })
            }
            cards.firstOrNull()?.let { it.nextFocusUpId = it.id; firstCard = (it.tag as? String)?.removePrefix(ITEM_TAG).orEmpty() }
            cards.lastOrNull()?.let { last -> last.nextFocusDownId = done.id; done.nextFocusUpId = last.id; done.nextFocusDownId = done.id }
            if (d.isShowing) (cards.firstOrNull { it.tag == ITEM_TAG + focusKey } ?: if (done.isFocused) null else cards.firstOrNull())?.requestFocus()
            Ui.releaseFocus(keeper, null)
            I18n.attach(d.window)
        }
        d.setContentView(root)
        CardSheet.window(d, a, maxWidthDp = 620)
        // wysokość: najwyżej 86 % ekranu (lista przewijana w środku, „Gotowe” zawsze widoczne)
        d.window?.let { w -> val dm = a.resources.displayMetrics
            w.setLayout(minOf(Ui.dp(620), (dm.widthPixels * 0.92f).toInt()), (dm.heightPixels * 0.86f).toInt()) }
        d.setOnShowListener { render(null); (firstKey?.let { list.findViewWithTag<View>(ITEM_TAG + it) } ?: list.findViewWithTag<View>(ITEM_TAG + firstCard) ?: done).requestFocus() }
        d.setOnDismissListener { if (shown === d) shown = null; onClose() }
        // powrót z okna podrzędnego / innego ekranu (menedżer wtyczek, klucz TMDB): wartości aktualne
        d.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { has -> if (has && d.isShowing && list.childCount > 0) {
            val k = (list.findFocus()?.tag as? String)?.removePrefix(ITEM_TAG); if (k != null) render(k) } }
        shown = d
        d.show()
        return d
    }
}
