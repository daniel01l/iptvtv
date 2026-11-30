package pl.iptv.tv.ui

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.lang.ref.WeakReference
import pl.iptv.tv.R

/**
 * (7.28) Pilot Cast / DLNA na telefonie (i TV, z którego przesyłamy): pływający panel w kolorach aktywnego motywu ([CardSheet.palette] –
 * Nowoczesny v2: szkło okien, v1 / inne: panel motywu). Rozwinięty: tytuł i urządzenie, pasek postępu (VOD – przeciąganie = skok),
 * ⏮ −15 s ⏯ +30 s ⏭, głośność − / wycisz / +, Audio, Napisy, lista (kanały / odcinki / kolejka z [CastHub.Local.items]),
 * zwiń, zakończ. Zwinięty: kapsuła z tytułem i ⏯ – na każdym ekranie aplikacji w trakcie sesji ([CastHub.onActivityResumed]).
 * Odświeżanie co [TICK_MS] tylko gdy panel jest na ekranie; polecenia idą do backendu (sieć w jego wątku), wątek główny nie czeka.
 * (7.32) Przyciski [Btn] – równe kapsuły z ikoną / podpisem na środku; panel stoi nad dolną belką ekranu ([bottomOffset]);
 * Live TV – klawiatura cyfr (numer kanału, [CastHub.Local.number]) zamiast skoków w czasie.
 */
object CastRemotePanel {
    const val TAG = "cast_remote"
    const val TICK_MS = 1_000L
    const val BACK_MS = 15_000L
    const val FWD_MS = 30_000L
    const val VOLUME_STEP = 0.1f
    const val MAX_WIDTH_DP = 560
    const val MINIMIZE = "Zwiń"
    const val EXPAND = "Pilot"
    const val AUDIO = "Audio"
    const val SUBS = "Napisy"
    const val SUBS_OFF = "Wyłączone"
    /** (7.28) Wiersz podpowiedzi „Przełącz na tryb DLNA” ([CastHub.dlnaAlternative]). */
    const val DLNA_TAG = "cast_dlna_hint"
    const val DLNA_SWITCH = "Tryb DLNA"
    /** (7.32) Odstęp panelu od dolnej belki ekranu / dołu okna. */
    const val GAP_DP = 10
    const val BUTTON_H_DP = 46
    const val ICON_DP = 22
    const val KEYPAD_TAG = "cast_keypad"
    const val NUMBER_TAG = "cast_number"
    const val NUMBERS = "123"
    /** Po tylu ms od ostatniej cyfry numer kanału zatwierdza się sam. */
    const val NUMBER_COMMIT_MS = 1_800L
    const val NO_TRACKS_AUDIO = "Ten odbiornik odtwarza plik z jedną ścieżką audio – wybierz źródło z polskim dźwiękiem albo zmień ścieżkę pilotem odbiornika"
    const val NO_TRACKS_TEXT = "Brak napisów do przesłania – wbudowanych w plik odbiornik nie pokaże; włącz wtyczkę napisów (np. OpenSubtitles)"
    /** Sesja, dla której podpowiedź DLNA została już zamknięta / użyta (jednorazowo na sesję). */
    private var dlnaHintFor: CastHub.Session? = null

    private val shown = ArrayList<WeakReference<Activity>>()

    fun isShown(a: Activity) = a.findViewById<FrameLayout>(android.R.id.content)?.findViewWithTag<View>(TAG) != null

    /** Panel w [a]; istniejący zostaje (rozwijany, gdy [expanded]). */
    fun show(a: Activity, expanded: Boolean) {
        if (CastHub.session == null) return
        val content = a.findViewById<FrameLayout>(android.R.id.content) ?: return
        val old = content.findViewWithTag<View>(TAG)
        if (old != null) { if (expanded && old.getTag(R.id.ui_dup) != true) { content.removeView(old) } else return }
        val v = build(a, expanded)
        content.addView(v, FrameLayout.LayoutParams(minOf(Ui.dp(MAX_WIDTH_DP), a.resources.displayMetrics.widthPixels - Ui.dp(24)), -2,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = bottomOffset(content) })
        // belka może się dopiero układać (albo zmienić po obrocie) – odstęp liczony ponownie przy każdym układzie treści
        val relayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val lp = v.layoutParams as? FrameLayout.LayoutParams ?: return@OnLayoutChangeListener
            val want = bottomOffset(content)
            if (lp.bottomMargin != want) { lp.bottomMargin = want; v.post { v.requestLayout() } }
        }
        content.addOnLayoutChangeListener(relayout)
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(x: View) {}
            override fun onViewDetachedFromWindow(x: View) { content.removeOnLayoutChangeListener(relayout) }
        })
        shown.removeAll { it.get() == null || it.get() === a }; shown += WeakReference(a)
    }

    /**
     * (7.32) Dolny margines panelu (px): nad widoczną dolną belką ekranu ([PortraitPlayerUi.BAR_TAG] – pasek odtwarzacza w pionie,
     * [MobilePortraitScaffold.TAG] – nawigacja), żeby belka pozostała dostępna; bez belki – stały odstęp od dołu okna.
     */
    fun bottomOffset(content: ViewGroup): Int {
        val gap = Ui.dp(GAP_DP)
        val bar = listOf(PortraitPlayerUi.BAR_TAG, MobilePortraitScaffold.TAG).firstNotNullOfOrNull { t ->
            content.findViewWithTag<View>(t)?.takeIf { it.isShown && it.height > 0 }
        } ?: return gap + Ui.dp(14)
        val cl = IntArray(2); val bl = IntArray(2)
        content.getLocationInWindow(cl); bar.getLocationInWindow(bl)
        val above = (cl[1] + content.height) - bl[1]              // od górnej krawędzi belki do dołu treści
        return if (above in 1..content.height / 2) above + gap else gap + Ui.dp(14)
    }

    fun dismissAll() {
        shown.forEach { r -> r.get()?.findViewById<FrameLayout>(android.R.id.content)?.let { c -> c.findViewWithTag<View>(TAG)?.let { c.removeView(it) } } }
        shown.clear()
    }

    /** (7.32) Przycisk pilota: kapsuła stałej wysokości, ikona albo podpis dokładnie na środku. */
    class Btn(a: Activity, pal: CardSheet.Palette) : FrameLayout(a) {
        private val image = android.widget.ImageView(a)
        private val label = TextView(a).apply { gravity = Gravity.CENTER; textSize = 14f; maxLines = 1; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        private val colors = CardSheet.textColors(pal)
        /** Rodzaj narysowanej ikony ([PlayerIcon]); null – przycisk z podpisem. */
        var kind: String? = null; private set
        init {
            isFocusable = true; isClickable = true; tag = "keepcolor nozoom noclip"      // bez stylu / przycinania / powiększenia motywu
            minimumHeight = Ui.dp(BUTTON_H_DP); minimumWidth = Ui.dp(BUTTON_H_DP)
            background = bg(pal)
            label.setTextColor(colors); label.isDuplicateParentStateEnabled = true; image.isDuplicateParentStateEnabled = true
            addView(image, LayoutParams(Ui.dp(ICON_DP), Ui.dp(ICON_DP), Gravity.CENTER))
            addView(label, LayoutParams(-2, -2, Gravity.CENTER))
        }
        fun icon(k: String) {
            if (k == kind) return
            kind = k; contentDescription = k; label.visibility = View.GONE; image.visibility = View.VISIBLE
            image.setImageDrawable(PlayerIcon(k, colors))
        }
        fun text(t: String) { kind = null; image.visibility = View.GONE; label.visibility = View.VISIBLE; label.text = t; contentDescription = t }
        val caption: CharSequence get() = label.text

        companion object {
            fun bg(pal: CardSheet.Palette) = android.graphics.drawable.StateListDrawable().apply {
                val r = Ui.dp(BUTTON_H_DP).toFloat()
                // (7.33) kapsuła 1,5 dp wewnątrz granic widoku – obramowanie (także grubsze przy fokusie) nigdy nie jest ucinane
                // przez sąsiada ani krawędź rzędu
                fun f(fill: Int, stroke: Int, w: Int): android.graphics.drawable.Drawable = android.graphics.drawable.InsetDrawable(
                    GradientDrawable().apply { cornerRadius = r; setColor(fill); setStroke(Ui.dp(w), stroke) }, Ui.dp(2))
                val ring = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else pal.accent
                addState(intArrayOf(android.R.attr.state_pressed), f(Ui.withAlpha(ring, 0x55), ring, 2))
                addState(intArrayOf(android.R.attr.state_focused), f(Ui.withAlpha(ring, 0x38), ring, 2))
                addState(intArrayOf(), f(0x14FFFFFF, 0x2EFFFFFF, 1))
            }
        }
    }

    private fun build(a: Activity, expanded: Boolean): View {
        val pal = CardSheet.palette()
        val root = LinearLayout(a).apply {
            tag = TAG; orientation = LinearLayout.VERTICAL; isClickable = true
            setTag(R.id.ui_dup, expanded)
            setPadding(Ui.dp(14), Ui.dp(12), Ui.dp(14), Ui.dp(14))
            background = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.glassDialog(24)
                else GradientDrawable().apply { cornerRadius = Ui.dp(20).toFloat(); setColor(pal.panel); setStroke(Ui.dp(1), 0x33FFFFFF) }
            elevation = Ui.dp(8).toFloat()          // nad treścią ekranu
        }
        val title = TextView(a).apply { setTextColor(pal.text); textSize = 15f; maxLines = if (expanded) 2 else 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        val sub = TextView(a).apply { setTextColor(pal.text2); textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(android.widget.ImageView(a).apply { setImageDrawable(PlayerIcon(PlayerIcon.CAST_ON)) }, LinearLayout.LayoutParams(Ui.dp(26), Ui.dp(26)).apply { marginEnd = Ui.dp(10) })
        head.addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(sub) }, LinearLayout.LayoutParams(0, -2, 1f))
        fun headBtn(b: Btn, wide: Boolean) {
            if (wide) b.setPadding(Ui.dp(16), 0, Ui.dp(16), 0)
            head.addView(b, LinearLayout.LayoutParams(if (wide) -2 else Ui.dp(BUTTON_H_DP), Ui.dp(BUTTON_H_DP)).apply { marginStart = Ui.dp(8) })
        }
        val playBtn = icon(a, pal, PlayerIcon.PAUSE) { toggle() }
        if (!expanded) {
            headBtn(playBtn, false)
            headBtn(text(a, pal, EXPAND) { show(a, true) }, true)
            root.addView(head)
            tick(root, title, sub, playBtn, null, null)
            root.setOnClickListener { show(a, true) }
            return root
        }
        headBtn(text(a, pal, MINIMIZE) { (root.parent as? ViewGroup)?.removeView(root); show(a, false) }, true)
        headBtn(icon(a, pal, PlayerIcon.CLOSE) { CastHub.stopCasting() }, false)
        root.addView(head)
        // pasek postępu (VOD) – przeciągnięcie = skok do czasu
        val time = TextView(a).apply { setTextColor(pal.text2); textSize = 12f }
        val bar = SeekBar(a).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(pal.accent); thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { s.setTag(R.id.ui_dup, true) }
                override fun onStopTrackingTouch(s: SeekBar) {
                    s.setTag(R.id.ui_dup, false)
                    val d = CastHub.control?.durationMs() ?: 0L
                    if (d > 0) CastHub.control?.seekTo(d * s.progress / 1000)
                }
            })
        }
        root.addView(LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(bar, LinearLayout.LayoutParams(0, -2, 1f)); addView(time) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        // transport; Live TV – zamiast skoków w czasie klawiatura cyfr (numer kanału)
        val local = { CastHub.sessionLocal }
        val live = CastHub.session?.media?.live == true
        val keypad = if (local()?.hasNumbers == true) keypad(a, pal) else null
        val transport = ArrayList<View>()
        transport += icon(a, pal, PlayerIcon.PREV) { local()?.previous() }
        if (!live) transport += text(a, pal, "−15 s") { seekBy(-BACK_MS) }
        if (keypad != null) transport += text(a, pal, NUMBERS) { keypad.visibility = if (keypad.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        transport += playBtn
        if (!live) transport += text(a, pal, "+30 s") { seekBy(FWD_MS) }
        transport += icon(a, pal, PlayerIcon.NEXT) { local()?.next() }
        root.addView(row(a, *transport.toTypedArray()))
        keypad?.let { root.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        // głośność, ścieżki, lista
        root.addView(row(a,
            text(a, pal, "−") { CastHub.control?.let { c -> c.setVolume((c.volume() - VOLUME_STEP).coerceIn(0f, 1f)) } },
            icon(a, pal, PlayerIcon.MUTE) { CastHub.control?.let { c -> c.setMuted(!c.isMuted()) } },
            text(a, pal, "+") { CastHub.control?.let { c -> c.setVolume((c.volume() + VOLUME_STEP).coerceIn(0f, 1f)) } },
            icon(a, pal, PlayerIcon.AUDIO) { pickTrack(a, CastHub.TRACK_AUDIO) },
            icon(a, pal, PlayerIcon.CC) { pickTrack(a, CastHub.TRACK_TEXT) },
            icon(a, pal, PlayerIcon.QUEUE) { pickItem(a) }))
        // (7.28) Live TV, surowy .ts przez Google Cast, a ten sam TV jest też odbiornikiem DLNA – jednorazowa podpowiedź z przełączeniem
        val dlnaRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; tag = DLNA_TAG }
        dlnaRow.addView(TextView(a).apply { text = CastHub.DLNA_HINT; setTextColor(pal.text2); textSize = 13f; maxLines = 2 }, LinearLayout.LayoutParams(0, -2, 1f))
        dlnaRow.addView(text(a, pal, DLNA_SWITCH) { CastHub.dlnaAlternative()?.let { d -> dlnaHintFor = CastHub.session; CastHub.moveTo(d) } }.apply { setPadding(Ui.dp(14), 0, Ui.dp(14), 0) },
            LinearLayout.LayoutParams(-2, Ui.dp(BUTTON_H_DP)).apply { marginStart = Ui.dp(8) })
        dlnaRow.addView(icon(a, pal, PlayerIcon.CLOSE) { dlnaHintFor = CastHub.session; dlnaRow.visibility = View.GONE },
            LinearLayout.LayoutParams(Ui.dp(BUTTON_H_DP), Ui.dp(BUTTON_H_DP)).apply { marginStart = Ui.dp(8) })
        root.addView(dlnaRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        tick(root, title, sub, playBtn, bar, time, dlnaRow)
        return root
    }

    /** (7.32) Klawiatura cyfr (Live TV): numer kanału z listy – OK albo chwila bez kolejnej cyfry zatwierdza. */
    private fun keypad(a: Activity, pal: CardSheet.Palette): View {
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; tag = KEYPAD_TAG }
        val display = TextView(a).apply { tag = NUMBER_TAG; gravity = Gravity.CENTER; textSize = 22f; setTextColor(pal.text); setTypeface(typeface, android.graphics.Typeface.BOLD); text = "–"; minHeight = Ui.dp(34) }
        box.addView(display, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(8) })
        var typed = ""
        fun refresh() { display.text = typed.ifEmpty { "–" } }
        val commit = Runnable {
            val n = typed.toIntOrNull(); typed = ""
            if (n != null && CastHub.sessionLocal?.number(n) != true) {
                display.text = "Brak kanału $n"; display.postDelayed({ if (typed.isEmpty()) refresh() }, 1500)
            } else refresh()
        }
        fun digit(d: String) = text(a, pal, d) {
            if (typed.length < 5) typed += d
            refresh(); display.removeCallbacks(commit); display.postDelayed(commit, NUMBER_COMMIT_MS)
        }
        box.addView(row(a, digit("1"), digit("2"), digit("3")))
        box.addView(row(a, digit("4"), digit("5"), digit("6")))
        box.addView(row(a, digit("7"), digit("8"), digit("9")))
        box.addView(row(a,
            text(a, pal, "⌫") { typed = typed.dropLast(1); refresh(); display.removeCallbacks(commit); if (typed.isNotEmpty()) display.postDelayed(commit, NUMBER_COMMIT_MS) },
            digit("0"),
            text(a, pal, "OK") { display.removeCallbacks(commit); commit.run() }))
        return box
    }

    private fun seekBy(d: Long) {
        val c = CastHub.control ?: return
        if (CastHub.session?.media?.live == true) return
        val dur = c.durationMs()
        c.seekTo((c.positionMs() + d).coerceAtLeast(0).let { if (dur > 0) it.coerceAtMost(dur) else it })
    }

    private fun toggle() { val c = CastHub.control ?: return; if (c.isPaused()) c.play() else c.pause() }

    private fun pickTrack(a: Activity, type: Int) {
        val c = CastHub.control ?: return
        val t = c.tracks(type)
        if (t.isEmpty()) { I18n.makeToast(a, if (type == CastHub.TRACK_AUDIO) NO_TRACKS_AUDIO else NO_TRACKS_TEXT, android.widget.Toast.LENGTH_LONG).show(); return }
        val names = (if (type == CastHub.TRACK_TEXT) listOf(SUBS_OFF) else emptyList()) + t.map { it.name }
        val off = if (type == CastHub.TRACK_TEXT) 1 else 0
        val cur = t.indexOfFirst { it.active }.let { if (it < 0) 0 else it + off }
        Dialogs.choice(a, if (type == CastHub.TRACK_AUDIO) AUDIO else SUBS, names, cur) { i -> c.selectTrack(type, if (i < off) null else t[i - off].id) }
    }

    private fun pickItem(a: Activity) {
        val l = CastHub.sessionLocal ?: return
        val items = l.items()
        if (items.isEmpty()) { I18n.makeToast(a, "Brak listy dla tego materiału", android.widget.Toast.LENGTH_SHORT).show(); return }
        Dialogs.choice(a, l.itemsTitle, items.map { it.label }, items.indexOfFirst { it.current }.coerceAtLeast(0)) { i -> items.getOrNull(i)?.pick?.invoke() }
    }

    private fun tick(root: View, title: TextView, sub: TextView, play: Btn, bar: SeekBar?, time: TextView?, dlnaRow: View? = null) {
        val r = object : Runnable {
            override fun run() {
                val s = CastHub.session
                if (s == null) { (root.parent as? ViewGroup)?.removeView(root); return }
                if (!root.isAttachedToWindow) return
                title.text = s.media.title
                sub.text = "„${s.device.name}”" + (if (s.media.subtitle.isNotBlank()) " • ${s.media.subtitle}" else "")
                val c = CastHub.control
                play.icon(if (c?.isPaused() == true) PlayerIcon.PLAY else PlayerIcon.PAUSE)
                // podpowiedź DLNA – raz na sesję (zamknięta albo użyta – nie wraca dla tej sesji)
                dlnaRow?.let { r -> val want = if (dlnaHintFor !== s && CastHub.dlnaAlternative() != null) View.VISIBLE else View.GONE; if (r.visibility != want) r.visibility = want }
                if (bar != null && time != null) {
                    val d = c?.durationMs() ?: 0L; val p = c?.positionMs() ?: 0L
                    val vod = !s.media.live && d > 0
                    bar.visibility = if (vod) View.VISIBLE else View.GONE
                    if (vod && bar.getTag(R.id.ui_dup) != true) bar.progress = (p * 1000 / d).toInt().coerceIn(0, 1000)
                    time.text = if (vod) "${Fmt.duration(p)} / ${Fmt.duration(d)}" else "NA ŻYWO"
                }
                root.postDelayed(this, TICK_MS)
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { v.removeCallbacks(r); v.post(r) }
            override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(r) }
        })
    }

    /** Rząd równych przycisków (ta sama szerokość i wysokość, odstęp 4 dp z każdej strony). */
    private fun row(a: Activity, vararg views: View) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false
        views.forEach { addView(it, LinearLayout.LayoutParams(0, Ui.dp(BUTTON_H_DP), 1f).apply { setMargins(Ui.dp(3), Ui.dp(6), Ui.dp(3), 0) }) }
    }

    private fun text(a: Activity, pal: CardSheet.Palette, label: String, onClick: () -> Unit) = Btn(a, pal).apply { text(label); setOnClickListener { onClick() } }

    private fun icon(a: Activity, pal: CardSheet.Palette, kind: String, onClick: () -> Unit) = Btn(a, pal).apply { icon(kind); setOnClickListener { onClick() } }
}
