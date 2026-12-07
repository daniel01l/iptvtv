package pl.iptv.admin

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * (2.5) Zdalne sterowanie urządzeniem z „Moich urządzeń”: kanały (wyszukiwanie, włączenie z diagnostyką albo sama
 * diagnostyka, zatrzymanie), pulpit Start (sekcje: dodawanie, kolejność, widoczność, nazwa, źródło, wygląd; zakładki paska;
 * kopia pulpitu na inne urządzenie; przywrócenie domyślnego), ustawienia (katalog z urządzenia) i stan.
 *
 * Ostatni stan każdej części jest zapamiętany ([Admin.cache]) – ekran otwiera się od razu, a odpowiedzi urządzenia (także na
 * polecenia z innego telefonu z tym samym kodem administratora) odświeżają go na żywo przez strumień skrzynki ([Admin.stream]).
 */
class RemoteActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ID = "id"
        const val TAB_CHANNELS = 0; const val TAB_START = 1; const val TAB_SETTINGS = 2; const val TAB_STATUS = 3
        val TABS = listOf("📺 Kanały", "🏠 Pulpit Start", "⚙ Ustawienia", "🩺 Stan i diagnostyka")
        const val NO_REPLY = "Brak odpowiedzi – urządzenie jest wyłączone, bez Internetu albo ma D-iptv Player starszy niż 7.46 (wyślij aktualizację)"
        const val OLD_APP = "To urządzenie nie zgłosiło jeszcze zdalnego sterowania (D-iptv Player 7.46 lub nowszy). Polecenia mogą pozostać bez odpowiedzi."
        fun intent(c: Context, id: String) = Intent(c, RemoteActivity::class.java).putExtra(EXTRA_ID, id)
        private val ICONS = mapOf(0 to "✅", 1 to "⚠️", 2 to "❌", 3 to "ℹ️")
        private val COLORS = mapOf(0 to "#43A047", 1 to "#FF9800", 2 to "#E53935", 3 to "#64B5F6")
        val AREA_LABELS = mapOf("net" to "Sieć urządzenia", "internet" to "Internet", "link" to "Link kanału", "provider" to "Dostawca",
            "app" to "Aplikacja i ustawienia", "device" to "Urządzenie i odtwarzanie")
        val AREA_ORDER = listOf("net", "internet", "provider", "link", "app", "device")
    }

    lateinit var device: Device; private set
    var tab = TAB_CHANNELS; private set
    private lateinit var content: LinearLayout
    private lateinit var info: TextView
    private lateinit var tabRow: LinearLayout
    private var streamJob: Job? = null
    private var query = ""
    private var searchJob: Job? = null
    /** Ustawienia czekające na potwierdzenie urządzenia (wyświetlane z „⏳”). */
    private val pendingKeys = HashSet<String>()
    /** Polecenia w toku (licznik – wskaźnik w nagłówku). */
    var busy = 0; private set
    /** Testy: ostatni pokazany raport diagnostyki. */
    var lastDiag: JSONObject? = null; private set
    private val ACCENT = Color.parseColor("#2F80ED")
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Admin.init(this)
        device = Admin.device(intent.getStringExtra(EXTRA_ID).orEmpty()) ?: run { finish(); return }
        tab = savedInstanceState?.getInt("tab") ?: TAB_CHANNELS
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(14)); setBackgroundColor(Color.parseColor("#0F1218")) }
        root.addView(text("🎮 " + deviceLabel(device.name, device.displayCode), 20f, ACCENT, bold = true))
        info = text("", 13f, Color.LTGRAY); root.addView(info)
        tabRow = LinearLayout(this)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabRow) })
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        renderTabs(); render()
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putInt("tab", tab) }

    override fun onStart() {
        super.onStart()
        // odpowiedzi i raporty od razu (także na polecenia z innego telefonu z tym samym kodem administratora)
        Admin.listener = { _, id -> if (id == device.id) runOnUiThread { if (!isFinishing) { Admin.device(device.id)?.let { device = it }; render() } } }
        streamJob = lifecycleScope.launch { Admin.stream() }
        // pierwsze wejście w kartę bez zapamiętanego stanu – pobranie
        if (Admin.cache(device.id, partOf(tab)) == null) load(tab)
    }

    override fun onStop() { super.onStop(); streamJob?.cancel(); streamJob = null; Admin.listener = null }

    private fun partOf(t: Int) = when (t) { TAB_START -> "start"; TAB_SETTINGS -> "settings"; TAB_STATUS -> "status"; else -> "channels" }

    // ---------------- widoki ----------------
    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(3), 0, dp(3))
    }
    private fun card(border: Int = Color.parseColor("#2A3140")) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10))
        background = GradientDrawable().apply { setColor(Color.parseColor("#171C25")); cornerRadius = dp(12).toFloat(); setStroke(dp(1), border) }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun row(vararg v: View) = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; v.forEach { addView(it) } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) =
        AlertDialog.Builder(this).setTitle(title).setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }.show()
    private fun input(title: String, initial: String = "", hint: String = "", ok: (String) -> Unit) {
        val e = EditText(this).apply { setText(initial); this.hint = hint; inputType = InputType.TYPE_CLASS_TEXT; setSingleLine() }
        AlertDialog.Builder(this).setTitle(title).setView(LinearLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("OK") { _, _ -> ok(e.text.toString().trim()) }.setNegativeButton("Anuluj", null).show()
    }

    private fun renderTabs() {
        tabRow.removeAllViews()
        TABS.forEachIndexed { i, t ->
            tabRow.addView(Button(this).apply {
                text = t; isAllCaps = false; tag = "tab:$i"
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(if (i == tab) ACCENT else Color.parseColor("#232A36")) }
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(6); topMargin = dp(6) }
                setOnClickListener { selectTab(i) }
            })
        }
    }

    fun selectTab(i: Int) {
        if (i == tab) { load(i); return }
        tab = i; renderTabs(); render()
        if (Admin.cache(device.id, partOf(i)) == null || i == TAB_STATUS) load(i)
    }

    private fun setInfo() {
        val ago = device.j.optLong("seen").coerceAtLeast(device.ts).let { if (it > 0) " • ostatni kontakt " + ago(it) else "" }
        info.text = (if (busy > 0) "⏳ Czekam na urządzenie…  " else "") + (if (Admin.streamAlive) "🟢 połączono na żywo" else "⚪ odpytywanie") + ago
    }
    private fun ago(ts: Long): String { val m = (System.currentTimeMillis() - ts) / 60_000
        return when { m < 1 -> "przed chwilą"; m < 60 -> "$m min temu"; m < 1440 -> "${m / 60} godz. temu"; else -> "${m / 1440} dni temu" } }

    fun render() {
        setInfo()
        content.removeAllViews()
        if (device.rc == 0) content.addView(card(Color.parseColor("#FF9800")).apply { addView(text(OLD_APP, 13f, Color.parseColor("#FFB74D"))) })
        when (tab) {
            TAB_START -> renderStart()
            TAB_SETTINGS -> renderSettings()
            TAB_STATUS -> renderStatus()
            else -> renderChannels()
        }
    }

    // ---------------- polecenia ----------------

    /** Polecenie z oczekiwaniem na odpowiedź; [onOk] – na wątku głównym. */
    fun exec(cmd: String, extra: JSONObject = JSONObject(), label: String = "", timeout: Long = Admin.CALL_TIMEOUT_MS,
             target: Device = device, onFail: () -> Unit = {}, onOk: (Admin.Reply) -> Unit = {}) {
        busy++; setInfo()
        lifecycleScope.launch {
            val r = runCatching { Admin.call(target, cmd, extra, timeout) }
            busy--
            val rep = r.getOrNull()
            when {
                r.isFailure -> { toast("✖ ${r.exceptionOrNull()?.message}"); onFail() }
                rep == null -> { toast(NO_REPLY); onFail() }
                !rep.ok -> { toast("✖ ${rep.msg}"); onOk(rep) }
                else -> { if (label.isNotBlank()) toast("✔ ${rep.msg.ifBlank { label }}"); onOk(rep) }
            }
            if (!isFinishing) render()
        }
    }

    fun load(t: Int) = when (t) {
        TAB_START -> exec("rc_start")
        TAB_SETTINGS -> exec("rc_settings")
        TAB_STATUS -> exec("rc_status")
        else -> exec("rc_channels", JSONObject().put("q", query))
    }

    // ---------------- kanały ----------------

    private fun renderChannels() {
        val search = EditText(this).apply {
            setText(query); hint = "Nazwa, numer albo grupa kanału"; setSingleLine(); imeOptions = EditorInfo.IME_ACTION_SEARCH; tag = "search"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setOnEditorActionListener { v, _, _ -> query = v.text.toString().trim(); searchJob?.cancel(); load(TAB_CHANNELS); true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s.toString().trim(); if (q == query) return
                    query = q; searchJob?.cancel()
                    // wyszukiwanie po chwili bez pisania (bez polecenia na każdą literę)
                    if (q.isEmpty() || q.length >= 2) searchJob = lifecycleScope.launch { delay(600); load(TAB_CHANNELS) }
                }
            })
        }
        content.addView(search, LinearLayout.LayoutParams(-1, -2))
        content.addView(row(button("🔎 Szukaj") { searchJob?.cancel(); load(TAB_CHANNELS) },
            button("⏹ Zatrzymaj odtwarzanie") { exec("rc_stop", label = "Zatrzymano") }))
        val j = Admin.cache(device.id, "channels")?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (j == null) { content.addView(text("Wpisz nazwę kanału albo poczekaj na listę ulubionych i ostatnio oglądanych.", 13f, Color.GRAY)); return }
        val list = j.optJSONArray("list") ?: JSONArray()
        content.addView(text(if (j.optString("q").isBlank()) "Ostatnio oglądane i ulubione (wszystkich: ${j.optInt("total")})"
            else "Wyniki „${j.optString("q")}”: ${list.length()}" + if (list.length() >= 200) " (pierwsze 200)" else "", 13f, Color.GRAY))
        val last = j.optString("last")
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            content.addView(card(if (c.optString("k") == last) ACCENT else Color.parseColor("#2A3140")).apply {
                tag = "ch:" + c.optString("k")
                addView(text("${c.optInt("nr")}. ${c.optString("n")}", 16f, Color.WHITE, bold = true))
                addView(text(listOfNotNull(c.optString("g").takeIf { it.isNotBlank() }, c.optString("now").takeIf { it.isNotBlank() }?.let { "teraz: $it" }).joinToString(" • "), 13f, Color.LTGRAY))
                setOnClickListener { channelMenu(c) }
            })
        }
    }

    fun channelMenu(c: JSONObject) = menu("${c.optInt("nr")}. ${c.optString("n")}", listOf(
        "▶ Włącz na urządzeniu i sprawdź" to { play(c.optString("k"), true) },
        "🩺 Tylko diagnostyka (bez włączania)" to { play(c.optString("k"), false) },
    ))

    fun play(key: String, start: Boolean) {
        toast(if (start) "Włączanie kanału i diagnostyka (do 1 min)…" else "Diagnostyka kanału (do 40 s)…")
        exec(if (start) "rc_play" else "rc_diag", JSONObject().put("key", key), timeout = Admin.DIAG_TIMEOUT_MS) { r ->
            (r.data as? JSONObject)?.let { showDiag(it, r.msg) }
        }
    }

    // ---------------- diagnostyka ----------------

    /** Najgorszy stan sprawdzeń (0 – dobrze, 2 – błąd). */
    fun worst(d: JSONObject): Int { var w = 0; val a = d.optJSONArray("checks") ?: return 0
        for (i in 0 until a.length()) a.getJSONObject(i).optInt("st").takeIf { it in 1..2 }?.let { w = maxOf(w, it) }; return w }

    fun showDiag(d: JSONObject, msg: String) {
        lastDiag = d
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(8)) }
        diagInto(box, d, msg)
        AlertDialog.Builder(this).setTitle("🩺 ${d.optInt("number")}. ${d.optString("name")}")
            .setView(ScrollView(this).apply { addView(box) }).setPositiveButton("OK", null)
            .setNeutralButton("Powtórz") { _, _ -> play(d.optString("key"), false) }.show()
    }

    private fun diagInto(box: LinearLayout, d: JSONObject, msg: String) {
        val w = worst(d)
        if (msg.isNotBlank()) box.addView(text(msg, 13f, Color.LTGRAY))
        box.addView(text((if (w == 0) "✅ " else if (w == 1) "⚠️ " else "❌ ") + d.optString("verdict"), 16f, Color.parseColor(COLORS[w]), bold = true))
        val checks = d.optJSONArray("checks") ?: JSONArray()
        val all = (0 until checks.length()).map { checks.getJSONObject(it) }
        AREA_ORDER.forEach { a ->
            val l = all.filter { it.optString("area") == a }; if (l.isEmpty()) return@forEach
            box.addView(text(AREA_LABELS[a] ?: a, 14f, ACCENT, bold = true).apply { setPadding(0, dp(8), 0, 0) })
            l.forEach { c -> box.addView(text("${ICONS[c.optInt("st")]} ${c.optString("title")}: ${c.optString("d")}", 13f,
                Color.parseColor(if (c.optInt("st") == 3) "#B0BEC5" else COLORS[c.optInt("st")]))) }
        }
    }

    // ---------------- stan ----------------

    private fun renderStatus() {
        content.addView(row(button("⟳ Odśwież stan") { load(TAB_STATUS) }, button("⏹ Zatrzymaj odtwarzanie") { exec("rc_stop", label = "Zatrzymano") }))
        Admin.cache(device.id, "status")?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { s ->
            content.addView(card().apply {
                addView(text("Na ekranie: " + screenName(s.optString("screen")), 15f, Color.WHITE, bold = true))
                addView(text(if (s.optBoolean("playing")) "▶ Gra: ${s.optString("channel")}" else "Ostatni kanał: ${s.optString("channel").ifBlank { "—" }}", 14f, Color.LTGRAY))
                addView(text("Kanały: ${s.optInt("channels")} • z programem TV: ${s.optInt("epg")}", 13f, Color.GRAY))
                if (!s.optBoolean("canShow", true)) addView(text("⚠ Aplikacja jest w tle i nie ma zgody „Wyświetlanie nad innymi aplikacjami” – włączenie kanału zdalnie nie otworzy obrazu.", 13f, Color.parseColor("#FF9800")))
            })
        }
        val d = Admin.cache(device.id, "diag")?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (d == null) { content.addView(text("Ostatnia diagnostyka: brak – wybierz kanał w karcie „Kanały”.", 13f, Color.GRAY)); return }
        content.addView(card(Color.parseColor(COLORS[worst(d)])).apply {
            addView(text("Ostatnia diagnostyka: ${d.optInt("number")}. ${d.optString("name")}", 15f, Color.WHITE, bold = true))
            diagInto(this, d, "")
            addView(row(button("🩺 Powtórz") { play(d.optString("key"), false) }, button("▶ Włącz ponownie") { play(d.optString("key"), true) }))
        })
    }

    private fun screenName(s: String) = when (s) {
        "PlayerActivity" -> "Odtwarzacz Live TV"; "ModernHomeActivity" -> "Pulpit Start"; "MainActivity" -> "Lista kanałów"
        "SettingsActivity" -> "Ustawienia"; "STubeActivity", "YtPlayerActivity" -> "STube"; "StremioActivity", "StremioPlayerActivity", "StremioVlcPlayerActivity" -> "Stremio"
        "GuideActivity" -> "Program TV"; "w tle" -> "aplikacja w tle"; else -> s
    }

    // ---------------- ustawienia ----------------

    fun settings(): List<JSONObject> = Admin.cache(device.id, "settings")?.let { runCatching { JSONArray(it) }.getOrNull() }
        ?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()

    private fun valueText(s: JSONObject): String = when (s.optString("kind")) {
        "b" -> if (s.optBoolean("v")) "Włączone" else "Wyłączone"
        "c" -> s.optJSONArray("o")?.optString(s.optInt("v", -1))?.takeIf { it.isNotBlank() } ?: "własna wartość"
        else -> s.optString("v").ifBlank { "—" }
    }

    private fun renderSettings() {
        val l = settings()
        content.addView(row(button("⟳ Pobierz z urządzenia") { load(TAB_SETTINGS) }))
        if (l.isEmpty()) { content.addView(text("Pobieranie ustawień z urządzenia…", 13f, Color.GRAY)); return }
        var group = ""
        l.forEach { s ->
            if (s.optString("g") != group) { group = s.optString("g"); content.addView(text(group, 15f, ACCENT, bold = true).apply { setPadding(0, dp(10), 0, 0) }) }
            val k = s.optString("k")
            content.addView(card().apply {
                tag = "set:$k"
                addView(text(s.optString("t"), 15f, Color.WHITE, bold = true))
                val on = s.optString("kind") == "b" && s.optBoolean("v")
                addView(text((if (k in pendingKeys) "⏳ " else "") + valueText(s), 14f,
                    if (s.optString("kind") == "b") Color.parseColor(if (on) "#43A047" else "#9E9E9E") else Color.LTGRAY))
                setOnClickListener { editSetting(s) }
            })
        }
    }

    fun editSetting(s: JSONObject) {
        val k = s.optString("k")
        when (s.optString("kind")) {
            "b" -> setValue(k, !s.optBoolean("v"))
            "c" -> { val o = s.optJSONArray("o") ?: return
                AlertDialog.Builder(this).setTitle(s.optString("t"))
                    .setSingleChoiceItems((0 until o.length()).map { o.getString(it) }.toTypedArray(), s.optInt("v", -1)) { dlg, w -> dlg.dismiss(); if (w != s.optInt("v")) setValue(k, w) }
                    .setNegativeButton("Anuluj", null).show() }
            else -> input(s.optString("t"), s.optString("v")) { v -> if (v != s.optString("v")) setValue(k, v) }
        }
    }

    /** Zmiana jednego ustawienia: od razu widoczna (⏳ do potwierdzenia), stan z odpowiedzi urządzenia. */
    fun setValue(k: String, v: Any) {
        pendingKeys += k
        // natychmiastowy podgląd zmiany w zapamiętanym stanie
        Admin.cache(device.id, "settings")?.let { runCatching { JSONArray(it) }.getOrNull() }?.let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).takeIf { it.optString("k") == k }?.put("v", v)
            Admin.putCache(device.id, "settings", a.toString())
        }
        render()
        exec("rc_set", JSONObject().put("values", JSONObject().put(k, v)), onFail = { pendingKeys -= k; load(TAB_SETTINGS) }) { pendingKeys -= k }
    }

    // ---------------- pulpit Start ----------------

    fun start(): JSONObject? = Admin.cache(device.id, "start")?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun renderStart() {
        content.addView(row(button("➕ Dodaj sekcję") { addSection() }, button("☰ Zakładki") { tabsMenu() }))
        content.addView(row(button("⧉ Kopiuj pulpit na…") { copyStart() }, button("↺ Domyślny") { confirmReset() }, button("⟳") { load(TAB_START) }))
        val s = start() ?: run { content.addView(text("Pobieranie pulpitu z urządzenia…", 13f, Color.GRAY)); return }
        val secs = s.optJSONArray("sections") ?: JSONArray()
        content.addView(text("Sekcje: ${secs.length()} z ${s.optInt("max", 24)} (w kolejności na pulpicie)", 13f, Color.GRAY))
        for (i in 0 until secs.length()) {
            val x = secs.getJSONObject(i)
            content.addView(card(if (x.optBoolean("hidden")) Color.parseColor("#455A64") else Color.parseColor("#2A3140")).apply {
                tag = "sec:" + x.optString("id")
                addView(text("${i + 1}. " + x.optString("title").ifBlank { x.optString("label") } + if (x.optBoolean("hidden")) "  (ukryta)" else "", 16f,
                    if (x.optBoolean("hidden")) Color.GRAY else Color.WHITE, bold = true))
                val src = x.optString("src")
                addView(text(x.optString("label") + if (src.isNotBlank()) " • $src" else "", 13f, Color.LTGRAY))
                setOnClickListener { sectionMenu(x, i, secs.length()) }
            })
        }
    }

    /** Operacja na pulpicie; odpowiedź = nowy stan pulpitu (zapamiętany przez [Admin.handle]). */
    fun startOp(op: JSONObject, label: String = "", target: Device = device) = exec("rc_start_op", op, label, target = target)

    fun sectionMenu(x: JSONObject, i: Int, n: Int) {
        val id = x.optString("id")
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (i > 0) { items += "▲ W górę" to { startOp(JSONObject().put("op", "move").put("id", id).put("d", -1)) }
            items += "⏫ Na początek" to { startOp(JSONObject().put("op", "move").put("id", id).put("d", -100)) } }
        if (i < n - 1) { items += "▼ W dół" to { startOp(JSONObject().put("op", "move").put("id", id).put("d", 1)) }
            items += "⏬ Na koniec" to { startOp(JSONObject().put("op", "move").put("id", id).put("d", 100)) } }
        items += (if (x.optBoolean("hidden")) "👁 Pokaż" else "🙈 Ukryj") to { startOp(JSONObject().put("op", "hide").put("id", id).put("v", !x.optBoolean("hidden"))) }
        items += "✎ Zmień nazwę" to { input("Nazwa sekcji (puste – domyślna)", x.optString("title")) { t -> startOp(JSONObject().put("op", "title").put("id", id).put("v", t)) } }
        if (x.optBoolean("hasSrc")) items += "🔗 Źródło sekcji…" to { pickSource(x.optString("type")) { arg -> startOp(JSONObject().put("op", "arg").put("id", id).put("v", arg)) } }
        items += "🎨 Wygląd…" to { styleMenu(x) }
        items += "🗑 Usuń z pulpitu" to {
            AlertDialog.Builder(this).setTitle("Usunąć „${x.optString("title").ifBlank { x.optString("label") }}”?")
                .setPositiveButton("Usuń") { _, _ -> startOp(JSONObject().put("op", "remove").put("id", id), "Usunięto") }.setNegativeButton("Anuluj", null).show()
        }
        menu(x.optString("title").ifBlank { x.optString("label") }, items)
    }

    private val STYLE_FIELDS = listOf("scale" to "Rozmiar kafelków", "ratio" to "Proporcje", "layout" to "Układ", "cover" to "Logo na kafelku",
        "shape" to "Kształt", "head" to "Nagłówek", "max" to "Limit kafelków", "labels" to "Podpisy pod kafelkami")

    fun styleMenu(x: JSONObject) {
        val opts = start()?.optJSONObject("opts") ?: return
        val st = x.optJSONObject("style") ?: JSONObject()
        menu("Wygląd: ${x.optString("title").ifBlank { x.optString("label") }}", STYLE_FIELDS.map { (f, label) -> label to {
            if (f == "labels") startOp(JSONObject().put("op", "style").put("id", x.optString("id")).put("f", f).put("b", !st.optBoolean("labels", true)))
            else opts.optJSONArray(f)?.let { o ->
                // rozmiar: pary [indeks, etykieta] w kolejności od najmniejszego
                val pairs = (0 until o.length()).map { o.get(it).let { e -> if (e is JSONArray) e.getInt(0) to e.getString(1) else it to e.toString() } }
                val cur = when (f) { "max" -> -1; else -> st.optInt(f) }
                AlertDialog.Builder(this).setTitle(label)
                    .setSingleChoiceItems(pairs.map { it.second }.toTypedArray(), pairs.indexOfFirst { it.first == cur }) { d, w ->
                        d.dismiss(); startOp(JSONObject().put("op", "style").put("id", x.optString("id")).put("f", f).put("v", pairs[w].first))
                    }.setNegativeButton("Anuluj", null).show()
            }
            Unit
        } })
    }

    /** Źródła z urządzenia (grupy kanałów, platformy, ligi…) – zawsze aktualne. */
    fun pickSource(type: String, onPick: (String) -> Unit) = exec("rc_sources", JSONObject().put("type", type)) { r ->
        val a = r.data as? JSONArray ?: return@exec
        if (a.length() == 0) { toast("Źródło tej sekcji ustawisz na urządzeniu (wymaga wyszukiwania)"); onPick(""); return@exec }
        val l = (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
        menu("Źródło sekcji", l.map { (arg, label) -> label to { onPick(arg) } })
    }

    fun addSection() {
        val s = start() ?: run { load(TAB_START); return }
        val kinds = s.optJSONArray("kinds") ?: return
        val all = (0 until kinds.length()).map { kinds.getJSONObject(it) }.filter { it.optBoolean("can") }
        if (all.isEmpty()) { toast("Na pulpicie są już wszystkie sekcje (albo limit ${s.optInt("max")})"); return }
        val cats = s.optJSONArray("cats")
        menu("Dodaj sekcję – kategoria", all.map { it.optInt("cat") }.distinct().sorted().map { c ->
            (cats?.optString(c) ?: "Kategoria $c") to {
                menu(cats?.optString(c) ?: "Sekcje", all.filter { it.optInt("cat") == c }.map { k -> k.optString("label") to { addKind(k) } })
            }
        })
    }

    private fun addKind(k: JSONObject) {
        fun add(arg: String, title: String = "") = startOp(JSONObject().put("op", "add").put("kind", k.optString("key")).put("arg", arg).put("title", title), "Dodano")
        when {
            k.optString("type") in setOf("appgroup", "mix") -> input("Nazwa sekcji", "", if (k.optString("type") == "mix") "Moje kafelki" else "Np. Gry") { add("", it) }
            k.optBoolean("src") -> pickSource(k.optString("type")) { add(it) }
            else -> add("")
        }
    }

    fun tabsMenu() {
        val tabs = start()?.optJSONArray("tabs") ?: return
        val l = (0 until tabs.length()).map { tabs.getJSONObject(it) }
        menu("Zakładki paska pulpitu", l.mapIndexed { i, t -> ("${i + 1}. ${t.optString("label")}" + if (t.optBoolean("hidden")) " (ukryta)" else "") to {
            val items = ArrayList<Pair<String, () -> Unit>>()
            if (i > 0) items += "▲ W lewo" to { startOp(JSONObject().put("op", "tab_move").put("id", t.optString("id")).put("d", -1)) }
            if (i < l.size - 1) items += "▼ W prawo" to { startOp(JSONObject().put("op", "tab_move").put("id", t.optString("id")).put("d", 1)) }
            if (t.optString("id") != "home") items += (if (t.optBoolean("hidden")) "👁 Pokaż" else "🙈 Ukryj") to {
                startOp(JSONObject().put("op", "tab_hide").put("id", t.optString("id")).put("v", !t.optBoolean("hidden"))) }
            menu(t.optString("label"), items)
        } })
    }

    private fun confirmReset() = AlertDialog.Builder(this).setTitle("Przywrócić domyślny pulpit?")
        .setMessage("Sekcje, ich wygląd, zakładki i górny pasek wrócą do ustawień fabrycznych.")
        .setPositiveButton("Przywróć") { _, _ -> startOp(JSONObject().put("op", "reset"), "Przywrócono") }.setNegativeButton("Anuluj", null).show()

    /** Kopia pulpitu tego urządzenia na inne „Moje urządzenie” (sekcje, przypięte aplikacje, zakładki). */
    fun copyStart() {
        val export = start()?.optString("export").orEmpty()
        if (export.isBlank()) { toast("Najpierw pobierz pulpit (⟳)"); load(TAB_START); return }
        val others = Admin.devices().filter { it.id != device.id && !it.pending }
        if (others.isEmpty()) { toast("Brak innych urządzeń w „Moich urządzeniach”"); return }
        menu("Kopiuj pulpit na urządzenie", others.map { o -> deviceLabel(o.name, o.displayCode) to {
            AlertDialog.Builder(this).setTitle("Zastąpić pulpit na „${o.name}”?").setMessage("Obecny pulpit tego urządzenia zostanie zastąpiony kopią.")
                .setPositiveButton("Kopiuj") { _, _ -> startOp(JSONObject().put("op", "import").put("v", export), "Skopiowano pulpit na ${o.name}", target = o) }
                .setNegativeButton("Anuluj", null).show()
        } })
    }
}
