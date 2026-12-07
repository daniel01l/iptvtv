package pl.iptv.tv.update

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import pl.iptv.tv.ui.TvResolution
import pl.iptv.tv.ui.Ui
import pl.iptv.tv.update.Updater.Stage

/**
 * (7.40) Ekran aktualizacji: pobieranie → sprawdzenie → instalacja, z postępem i bez klikania. Stan trzyma [Updater.state]
 * (ekran tylko go pokazuje – obrót / odtworzenie niczego nie przerywa). Po instalacji system zamyka proces, a nowa wersja
 * wraca na ekran, z którego ruszyła aktualizacja ([UpdateResume]). WSTECZ przerywa pobieranie; w trakcie instalacji jest ignorowany.
 */
class UpdateActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) { super.attachBaseContext(TvResolution.wrap(newBase)) }
    override fun applyOverrideConfiguration(o: android.content.res.Configuration?) { super.applyOverrideConfiguration(TvResolution.adjust(this, o)) }

    companion object {
        const val TITLE = "Aktualizacja aplikacji"
        const val STEP_DOWNLOAD = "Pobieranie"
        const val STEP_VERIFY = "Sprawdzanie"
        const val STEP_INSTALL = "Instalowanie"
        const val TEXT_CHECKING = "Sprawdzanie dostępnej wersji…"
        const val TEXT_DOWNLOADING = "Pobieranie nowej wersji…"
        const val TEXT_VERIFYING = "Sprawdzanie pliku i podpisu…"
        const val TEXT_INSTALLING = "Instalowanie…"
        const val TEXT_FINISHING = "Kończenie instalacji – aplikacja zaraz uruchomi się ponownie"
        const val TEXT_CONFIRM = "System prosi o potwierdzenie instalacji"
        const val TEXT_PERMISSION = "Zezwól tej aplikacji na instalowanie aktualizacji – kolejne zainstalują się same"
        const val TEXT_FAILED = "Aktualizacja nieudana"
        const val HINT = "Nie wyłączaj urządzenia. Po instalacji aplikacja uruchomi się sama i wróci w to samo miejsce."
        const val BTN_RETRY = "Spróbuj ponownie"
        const val BTN_CLOSE = "Zamknij"
        const val BTN_CANCEL = "Anuluj"
        const val BTN_GRANT = "Nadaj zgodę"
        const val BTN_CONFIRM = "Pokaż okno instalacji"
        const val NO_SETTINGS = "To urządzenie nie ma ekranu tej zgody. Nadaj ją z komputera: adb shell appops set {} REQUEST_INSTALL_PACKAGES allow"
        /** Po „Masz najnowszą wersję” ekran zamyka się sam. */
        const val UP_TO_DATE_CLOSE_MS = 2_200L
        /** Instalacja doszła do końca paska – tekst „Kończenie instalacji”. */
        const val FINISHING_AT = 0.97f
        const val TAG_PRIMARY = "update_primary"
        const val TAG_SECONDARY = "update_secondary"
        // (po 7.45) krok 4 – po instalacji i ponownym starcie: lista zmian, „OK” zamyka ekran aktualizacji
        const val STEP_NEW = "Co nowego"
        const val TEXT_DONE = "✔ Aktualizacja zakończona"
        const val NEWS_TITLE = "Zmiany względem poprzedniej wersji:"
        const val NEWS_NONE = "Aplikacja została zaktualizowana do najnowszej wersji."
        const val OK_HINT = "Naciśnij OK, aby zamknąć ekran aktualizacji"
        const val BTN_OK = "OK – zamknij"
        const val TAG_NEWS = "update_news"
        const val TAG_OK_HINT = "update_ok_hint"
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var versionTv: TextView
    private lateinit var stageTv: TextView
    private lateinit var detailTv: TextView
    private lateinit var percentTv: TextView
    private lateinit var bar: ProgressView
    private lateinit var steps: List<TextView>
    private lateinit var notesTv: TextView
    private lateinit var hintTv: TextView
    private lateinit var primary: TextView
    private lateinit var secondary: TextView
    private lateinit var buttons: LinearLayout
    private lateinit var underRow: LinearLayout
    private lateinit var newsTv: TextView
    private lateinit var okHint: TextView
    private var shown: Updater.State? = null
    private var askedPermissionAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        TvResolution.applyMetrics(resources); TvResolution.applyMetrics(applicationContext.resources)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { TvResolution.fullscreen(this, keepScreenOn = true) }
        window.setBackgroundDrawable(Ui.bgDrawable())
        window.statusBarColor = Ui.bg; window.navigationBarColor = Ui.bg
        setContentView(build())
        // telewizja na żywo wstrzymana na czas aktualizacji (łącze i procesor dla pobierania; po anulowaniu ekran pod spodem wznawia)
        if (Updater.state.value.stage != Stage.DONE) runCatching { pl.iptv.tv.ui.Playback.suspendForApp() }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { Updater.state.collect { render(it) } } }
    }

    private fun dp(v: Number) = Ui.dp(v)

    private fun build(): View {
        val narrow = resources.configuration.screenWidthDp < 600
        val root = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(20), dp(24), dp(20)) }
        fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            textSize = size; setTextColor(color); gravity = Gravity.CENTER; if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        col.addView(ImageView(this).apply { runCatching { setImageDrawable(packageManager.getApplicationIcon(packageName)) } }, LinearLayout.LayoutParams(dp(64), dp(64)))
        col.addView(text(22f, Ui.text, true).apply { text = TITLE }, lp(top = 14))
        versionTv = text(14f, Ui.text2); col.addView(versionTv, lp(top = 4))

        // kroki: Pobieranie · Sprawdzanie · Instalowanie
        val stepRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        steps = listOf(STEP_DOWNLOAD, STEP_VERIFY, STEP_INSTALL, STEP_NEW).mapIndexed { i, name ->
            text(if (narrow) 11f else 13f, Ui.text2).apply { text = "${i + 1}. $name"; maxLines = 1; setPadding(dp(if (narrow) 6 else 10), dp(5), dp(if (narrow) 6 else 10), dp(5)) }.also {
                stepRow.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(if (narrow) 1 else 3); marginEnd = dp(if (narrow) 1 else 3) })
            }
        }
        col.addView(stepRow, lp(top = 22))

        stageTv = text(17f, Ui.text, true); col.addView(stageTv, lp(top = 18))
        bar = ProgressView(this); col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(14) })
        val under = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        detailTv = text(13f, Ui.text2).apply { gravity = Gravity.START }
        percentTv = text(13f, Ui.text, true).apply { gravity = Gravity.END }
        under.addView(detailTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        under.addView(percentTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(under, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        underRow = under
        // krok 4: zmiany w punktach (do lewej, czytelna czcionka) i wyraźna informacja, że OK zamyka ekran
        newsTv = text(if (narrow) 14f else 15f, Ui.text).apply {
            tag = TAG_NEWS; gravity = Gravity.START; setLineSpacing(dp(5).toFloat(), 1f); visibility = View.GONE
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Color.argb(28, 255, 255, 255)); setStroke(dp(1), Color.argb(40, 255, 255, 255)) }
        }
        col.addView(newsTv, lp(top = 4))
        okHint = text(if (narrow) 15f else 17f, Color.WHITE, true).apply {
            tag = TAG_OK_HINT; text = OK_HINT; visibility = View.GONE; setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Ui.accent); setStroke(dp(2), Color.WHITE) }
        }
        col.addView(okHint, lp(top = 16))

        buttons = LinearLayout(this).apply { orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE }
        primary = button(true).apply { tag = TAG_PRIMARY }
        secondary = button(false).apply { tag = TAG_SECONDARY }
        val bl = { LinearLayout.LayoutParams(if (narrow) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)).apply { setMargins(dp(6), dp(5), dp(6), dp(5)) } }
        buttons.addView(primary, bl()); buttons.addView(secondary, bl())
        col.addView(buttons, lp(top = 18))

        hintTv = text(12.5f, Ui.text2).apply { text = HINT }; col.addView(hintTv, lp(top = 18))
        notesTv = text(12f, Ui.text2).apply { maxLines = 5; ellipsize = android.text.TextUtils.TruncateAt.END; alpha = 0.85f }
        col.addView(notesTv, lp(top = 14))

        val scroll = android.widget.ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; isFocusable = false }
        val center = FrameLayout(this)
        center.addView(col, FrameLayout.LayoutParams(minOf(dp(560), resources.displayMetrics.widthPixels), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        scroll.addView(center)
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        runCatching {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
                val b = ins.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom); ins
            }
        }
        return root
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun button(main: Boolean) = TextView(this).apply {
        textSize = 15f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
        isFocusable = true; isClickable = true; isFocusableInTouchMode = false
        setPadding(dp(26), 0, dp(26), 0); minWidth = dp(150)
        fun shape(fill: Int, stroke: Int) = GradientDrawable().apply { cornerRadius = dp(23).toFloat(); setColor(fill); setStroke(dp(2), stroke) }
        val rest = if (main) Ui.accent else Color.argb(36, 255, 255, 255)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(Ui.focus, Color.WHITE))
            addState(intArrayOf(android.R.attr.state_pressed), shape(Ui.focus, Color.WHITE))
            addState(intArrayOf(), shape(rest, Color.TRANSPARENT))
        }
        setTextColor(Color.WHITE)
    }

    /** Pokazany stan (testy). */
    val shownStage: Stage? get() = shown?.stage

    private fun render(s: Updater.State) {
        if (s.stage == Stage.IDLE) { if (!isFinishing) finish(); return }
        val before = shown; shown = s
        val current = runCatching { Updater.currentName(this) }.getOrDefault("")
        val done = s.stage == Stage.DONE
        versionTv.text = if (done) (if (s.message.isNotBlank() && s.message != s.version) "${s.message}  →  ${s.version}" else s.version)
            else if (s.version.isNotBlank()) "$current  →  ${s.version}" else current
        val step = when (s.stage) { Stage.DONE -> 3; Stage.CHECKING, Stage.DOWNLOADING -> 0; Stage.VERIFYING, Stage.NEED_PERMISSION -> 1; Stage.INSTALLING, Stage.CONFIRM -> 2; else -> -1 }
        steps.forEachIndexed { i, tv ->
            val on = i == step; val done = step > i
            tv.setTextColor(if (on) Color.WHITE else if (done) Ui.text else Ui.text2)
            tv.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.alpha = if (on || done || step < 0) 1f else 0.6f
            tv.background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); if (on) setColor(Ui.accent) else { setColor(Color.TRANSPARENT); setStroke(dp(1), Color.argb(if (done) 110 else 50, 255, 255, 255)) } }
        }
        val working = s.stage in listOf(Stage.CHECKING, Stage.DOWNLOADING, Stage.VERIFYING, Stage.INSTALLING)
        stageTv.setTextColor(if (s.stage == Stage.FAILED) Ui.live else Ui.text)
        stageTv.text = when (s.stage) {
            Stage.CHECKING -> TEXT_CHECKING
            Stage.DOWNLOADING -> TEXT_DOWNLOADING
            Stage.VERIFYING -> TEXT_VERIFYING
            Stage.INSTALLING -> if (s.progress >= FINISHING_AT) TEXT_FINISHING else TEXT_INSTALLING
            Stage.CONFIRM -> TEXT_CONFIRM
            Stage.NEED_PERMISSION -> TEXT_PERMISSION
            Stage.UP_TO_DATE -> s.message
            Stage.FAILED -> TEXT_FAILED
            Stage.DONE -> TEXT_DONE
            else -> ""
        }
        val points = if (done) Updater.points(s.notes) else emptyList()
        newsTv.text = if (points.isEmpty()) NEWS_NONE else android.text.SpannableStringBuilder().apply {
            append(NEWS_TITLE); setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, length, 0)
            points.forEach { append("\n•  "); append(it) }
        }
        newsTv.visibility = if (done) View.VISIBLE else View.GONE
        okHint.visibility = if (done) View.VISIBLE else View.GONE
        underRow.visibility = if (done) View.GONE else View.VISIBLE
        bar.visibility = if (working) View.VISIBLE else if (done) View.GONE else View.INVISIBLE
        bar.set(if (working) s.progress else 0f)
        percentTv.text = if (working && s.progress >= 0f) "${(s.progress * 100).toInt().coerceIn(0, 100)}%" else ""
        detailTv.setTextColor(if (s.stage == Stage.FAILED) Ui.text else Ui.text2)
        detailTv.gravity = if (s.stage == Stage.FAILED) Gravity.CENTER else Gravity.START
        detailTv.text = when (s.stage) { Stage.DOWNLOADING, Stage.FAILED -> s.message; else -> "" }
        hintTv.visibility = if (working || s.stage == Stage.CONFIRM) View.VISIBLE else View.GONE
        notesTv.text = s.notes; notesTv.visibility = if (s.notes.isNotBlank() && working) View.VISIBLE else View.GONE

        // przyciski tylko tam, gdzie potrzebna decyzja – sam postęp nie ma nic do klikania
        val actions: Pair<Pair<String, () -> Unit>?, Pair<String, () -> Unit>?> = when (s.stage) {
            Stage.FAILED -> (BTN_RETRY to { Updater.retry(this) }) to (BTN_CLOSE to { close() })
            Stage.NEED_PERMISSION -> (BTN_GRANT to { askPermission() }) to (BTN_CANCEL to { close() })
            Stage.CONFIRM -> (BTN_CONFIRM to { Updater.showConfirm(this) }) to (BTN_CANCEL to { close() })
            Stage.UP_TO_DATE -> (BTN_CLOSE to { close() }) to null
            Stage.DONE -> (BTN_OK to { close() }) to null
            else -> null to null
        }
        fun bind(tv: TextView, a: Pair<String, () -> Unit>?) {
            tv.visibility = if (a == null) View.GONE else View.VISIBLE
            if (a != null) { tv.text = a.first; tv.setOnClickListener { a.second() } }
        }
        bind(primary, actions.first); bind(secondary, actions.second)
        buttons.visibility = if (actions.first == null) View.GONE else View.VISIBLE
        if (actions.first != null && before?.stage != s.stage) primary.post { primary.requestFocus() }

        handler.removeCallbacksAndMessages(null)
        if (s.stage == Stage.UP_TO_DATE) handler.postDelayed({ close() }, UP_TO_DATE_CLOSE_MS)
        // zgoda nadana w tle (np. przez adb) – bez powrotu z ustawień
        if (s.stage == Stage.NEED_PERMISSION) pollPermission()
    }

    private fun pollPermission() {
        handler.postDelayed({
            if (shown?.stage != Stage.NEED_PERMISSION) return@postDelayed
            if (Updater.canInstall(this)) Updater.permissionGranted() else pollPermission()
        }, 1_000)
    }

    private fun askPermission() {
        askedPermissionAt = SystemClock.elapsedRealtime()
        val ok = runCatching { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }.isSuccess ||
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) }.isSuccess
        if (!ok) { detailTv.gravity = Gravity.CENTER; detailTv.text = NO_SETTINGS.replace("{}", packageName) }
    }

    override fun onResume() {
        super.onResume()
        if (shown?.stage == Stage.NEED_PERMISSION && Updater.canInstall(this)) Updater.permissionGranted()
    }

    private fun close() { if (shown?.stage == Stage.DONE) Updater.ack() else Updater.cancel(this); if (!isFinishing) finish() }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            // w trakcie instalacji WSTECZ nic nie robi (przerwanie zostawiłoby urządzenie w połowie); wcześniej – rezygnacja
            if (event.action == KeyEvent.ACTION_UP && shown?.stage != Stage.INSTALLING) close()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy() }

    /** Pasek postępu: zaokrąglony tor + wypełnienie w akcencie; postęp nieokreślony (−1) – przesuwający się odcinek. */
    class ProgressView(c: android.content.Context) : View(c) {
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 255, 255, 255) }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private var target = 0f
        private var drawn = 0f
        private var lastNs = 0L
        var value = 0f; private set

        fun set(p: Float) { value = p; target = p; if (p < drawn) drawn = p.coerceAtLeast(0f); invalidate() }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat(); val rad = h / 2
            fill.color = Ui.accent
            r.set(0f, 0f, w, h); canvas.drawRoundRect(r, rad, rad, track)
            val now = System.nanoTime(); val dt = if (lastNs == 0L) 0f else ((now - lastNs) / 1e9f).coerceAtMost(0.1f); lastNs = now
            if (target < 0f) {
                // nieokreślony: odcinek 30 % szerokości przesuwany w pętli
                val t = (SystemClock.uptimeMillis() % 1400L) / 1400f
                val x = -0.3f * w + t * 1.3f * w
                canvas.save(); canvas.clipRect(0f, 0f, w, h)
                r.set(x, 0f, x + 0.3f * w, h); canvas.drawRoundRect(r, rad, rad, fill)
                canvas.restore()
                postInvalidateOnAnimation()
                return
            }
            // płynne dojście do wartości (skoki postępu instalacji nie szarpią paska)
            if (drawn < target) { drawn = minOf(target, drawn + maxOf(dt * 0.9f, (target - drawn) * dt * 6f)); postInvalidateOnAnimation() }
            if (drawn > 0f) { r.set(0f, 0f, maxOf(h, w * drawn), h); canvas.drawRoundRect(r, rad, rad, fill) }
        }
    }
}
