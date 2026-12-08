package pl.iptv.tv.browser

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * (po 7.46, przeglądarka – etap 1) Wirtualny kursor nad stroną:
 * - ruch liczony co klatkę [Choreographer] (60 kl/s; krok skalowany czasem klatki – przy 50 Hz ta sama prędkość), bez kolejki
 *   powtórzeń klawiszy: wciśnięta strzałka = kierunek trzymany do jej puszczenia;
 * - nieliniowa akceleracja: [MIN_STEP] px na klatkę na początku (precyzja), po [ACCEL_FRAMES] klatkach [MAX_STEP] px
 *   (krzywa `t^2.2` – długo wolno, potem szybko);
 * - OK / ENTER = prawdziwe [MotionEvent] (DOWN przy wciśnięciu, UP przy puszczeniu – przytrzymanie = długie dotknięcie,
 *   strzałka przy trzymanym OK = przeciąganie) w czubku kursora, wysyłane do [target];
 * - Edge Auto-Scroll: czubek bliżej niż [EDGE_PX] górnej / dolnej krawędzi przy trzymanej strzałce w tę stronę →
 *   płynne `scrollBy` strony (kursor stoi przy krawędzi); strona przewijana wewnątrz kontenera – zapas przez JS;
 * - [page] – skok o [PAGE_FRACTION] wysokości (CH+/CH−, PageUp/PageDown) z animacją.
 * Warstwa nie przyjmuje dotyku ani fokusu.
 */
@SuppressLint("ViewConstructor")
class VirtualCursorOverlay(context: Context, private val host: Host) : View(context), Choreographer.FrameCallback {

    interface Host {
        /** Widok, który dostaje zdarzenia dotyku (WebView albo pełnoekranowe wideo strony). */
        fun target(): View?
        fun web(): WebView?
        /** Kursor dotknął górnej krawędzi przy stronie na samej górze (pokazanie paska adresu). */
        fun onTopReached() {}
        /** Strona przewinięta przez kursor / skok (+ w dół, − w górę) – pasek adresu immersyjny. */
        fun onScrolledBy(dy: Int) {}
        /** Widok pod punktem okna (np. pasek narzędzi / komunikat w Compose nad stroną); domyślnie [target]. */
        fun targetAt(xWin: Float, yWin: Float): View? = target()
    }

    companion object {
        const val MIN_STEP = 5f
        const val MAX_STEP = 32f
        const val ACCEL_FRAMES = 42
        const val ACCEL_POW = 2.2
        const val EDGE_PX = 48
        const val PAGE_FRACTION = 0.8f
        const val PAGE_MS = 260L
        const val FRAME_NS = 16_666_667L
        const val HIDE_AFTER_MS = 6000L
        const val TAP_UP_MS = 60L
        private const val JS_EVERY = 2

        /** Krok na klatkę po [frames] klatkach trzymania (testy). */
        fun stepAt(frames: Int): Float {
            val t = (frames.toFloat() / ACCEL_FRAMES).coerceIn(0f, 1f)
            return MIN_STEP + (MAX_STEP - MIN_STEP) * Math.pow(t.toDouble(), ACCEL_POW).toFloat()
        }
    }

    var cursorX = -1f; private set
    var cursorY = -1f; private set
    private var dx = 0; private var dy = 0
    private var held = 0
    private var lastFrameNs = 0L
    private var running = false
    private var lastMove = SystemClock.uptimeMillis()
    private var touchDownAt = 0L
    private var touchTarget: View? = null
    private var jsTick = 0

    /** Zdarzenia dotyku wysłane do strony (testy). */
    var taps = 0; private set
    var edgeScrolls = 0; private set

    private val d = resources.displayMetrics.density
    private val arrow = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B1222.toInt(); style = Paint.Style.STROKE; strokeWidth = 1.6f * d; strokeJoin = Paint.Join.ROUND }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000; style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF38BDF8.toInt(); style = Paint.Style.STROKE; strokeWidth = 2.5f * d }

    init {
        isFocusable = false; isClickable = false
        val s = d * 1.15f
        arrow.apply {   // czubek w (0, 0)
            moveTo(0f, 0f); lineTo(0f, 19f * s); lineTo(4.6f * s, 14.6f * s); lineTo(8f * s, 22f * s); lineTo(11f * s, 20.6f * s)
            lineTo(7.6f * s, 13.4f * s); lineTo(13.6f * s, 13.4f * s); close()
        }
    }

    override fun onTouchEvent(event: MotionEvent?) = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (cursorX < 0 && w > 0) { cursorX = w / 2f; cursorY = h / 2f }
        cursorX = cursorX.coerceIn(0f, max(0, w - 1).toFloat()); cursorY = cursorY.coerceIn(0f, max(0, h - 1).toFloat())
    }

    override fun onDraw(c: Canvas) {
        if (cursorX < 0) return
        val idle = SystemClock.uptimeMillis() - lastMove
        if (idle > HIDE_AFTER_MS && touchDownAt == 0L) return
        c.save(); c.translate(cursorX + 1.5f * d, cursorY + 2f * d); c.drawPath(arrow, shadow); c.restore()
        c.save(); c.translate(cursorX, cursorY); c.drawPath(arrow, fill); c.drawPath(arrow, stroke); c.restore()
        if (touchDownAt != 0L) c.drawCircle(cursorX, cursorY, 12f * d, ring)
    }

    /** Klawisze kursora; true – obsłużone. */
    fun onKey(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val (kx, ky) = when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> 0 to -1; KeyEvent.KEYCODE_DPAD_DOWN -> 0 to 1
                    KeyEvent.KEYCODE_DPAD_LEFT -> -1 to 0; else -> 1 to 0
                }
                if (down) {
                    if (e.repeatCount == 0) {
                        if (kx != 0) dx = kx; if (ky != 0) dy = ky
                        if (dx == 0 || dy == 0) held = 0
                        step(MIN_STEP)                  // natychmiastowy pierwszy krok – precyzyjne „puknięcia”
                        start()
                    }
                } else {
                    if (kx != 0 && dx == kx) dx = 0
                    if (ky != 0 && dy == ky) dy = 0
                    if (dx == 0 && dy == 0) held = 0
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down && e.repeatCount == 0) touch(MotionEvent.ACTION_DOWN)
                else if (!down && touchDownAt != 0L) touch(MotionEvent.ACTION_UP)
                return true
            }
        }
        return false
    }

    /** Puszczenie wszystkiego (utrata okna, zmiana trybu). */
    fun release() {
        dx = 0; dy = 0; held = 0
        if (touchDownAt != 0L) touch(MotionEvent.ACTION_CANCEL)
    }

    fun click() { touch(MotionEvent.ACTION_DOWN); postDelayed({ touch(MotionEvent.ACTION_UP) }, TAP_UP_MS) }

    private fun start() {
        if (running) return
        running = true; lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (dx == 0 && dy == 0) { running = false; invalidate(); return }
        val scale = if (lastFrameNs == 0L) 1f else ((frameTimeNanos - lastFrameNs).toFloat() / FRAME_NS).coerceIn(0.5f, 3f)
        lastFrameNs = frameTimeNanos
        held++
        step(stepAt(held) * scale)
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun step(px: Float) {
        if (width == 0) return
        val nx = (cursorX + dx * px).coerceIn(0f, width - 1f)
        var ny = cursorY + dy * px
        if (dy != 0) {
            val edgeTop = dy < 0 && ny < EDGE_PX
            val edgeBottom = dy > 0 && ny > height - EDGE_PX
            if (edgeTop || edgeBottom) {
                val amount = (px * dy).roundToInt().let { if (it == 0) dy else it }
                if (scrollPage(amount)) { edgeScrolls++; ny = if (edgeTop) min(cursorY, EDGE_PX - 1f) else max(cursorY, height - EDGE_PX.toFloat()) }
                else if (edgeTop && ny <= 0f) host.onTopReached()
            }
        }
        ny = ny.coerceIn(0f, height - 1f)
        if (nx != cursorX || ny != cursorY) {
            cursorX = nx; cursorY = ny
            if (touchDownAt != 0L) touch(MotionEvent.ACTION_MOVE)
        }
        lastMove = SystemClock.uptimeMillis()
        invalidate(); postInvalidateDelayed(HIDE_AFTER_MS + 50)
    }

    /** Przewinięcie strony o [dy] px; false – strona nie ma dokąd (wtedy kursor dochodzi do krawędzi). */
    private fun scrollPage(dy: Int): Boolean {
        val w = host.web() ?: return false
        if (host.target() !== w || !w.isAttachedToWindow) return false
        if (w.canScrollVertically(if (dy > 0) 1 else -1)) { w.scrollBy(0, dy); host.onScrolledBy(dy); return true }
        if (++jsTick % JS_EVERY == 0) jsScroll(w, dy * JS_EVERY, false)
        return dy > 0      // w górę bez przewijania natywnego – przy krawędzi pokazujemy pasek
    }

    /** CH+/CH−, PageUp/PageDown: skok o [PAGE_FRACTION] wysokości ekranu. */
    fun page(down: Boolean) {
        val w = host.web() ?: return
        val dist = (height * PAGE_FRACTION).roundToInt() * if (down) 1 else -1
        if (!w.canScrollVertically(if (down) 1 else -1)) { jsScroll(w, dist, true); host.onScrolledBy(dist); return }
        var done = 0
        ValueAnimator.ofInt(0, dist).apply {
            duration = PAGE_MS; interpolator = DecelerateInterpolator()
            addUpdateListener { a -> if (!w.isAttachedToWindow) { a.cancel(); return@addUpdateListener }
                val v = a.animatedValue as Int; runCatching { w.scrollBy(0, v - done) }; done = v }
            start()
        }
        host.onScrolledBy(dist)
    }

    /** Przewinięcie kontenera pod kursorem (strony z własnym przewijaniem – mapy, aplikacje SPA). */
    private fun jsScroll(w: WebView, px: Int, smooth: Boolean) {
        val r = w.width.toFloat().coerceAtLeast(1f)
        val fx = (cursorX / r).coerceIn(0f, 1f); val fy = (cursorY / height.coerceAtLeast(1)).coerceIn(0f, 1f)
        val js = "(function(){var dpr=$px/(window.devicePixelRatio||1);var e=document.elementFromPoint(innerWidth*$fx,innerHeight*$fy);" +
            "while(e&&e!==document.body&&e!==document.documentElement){var s=getComputedStyle(e).overflowY;" +
            "if((s=='auto'||s=='scroll')&&e.scrollHeight>e.clientHeight){e.scrollBy({top:dpr,behavior:'${if (smooth) "smooth" else "auto"}'});return;}e=e.parentElement;}" +
            "window.scrollBy({top:dpr,behavior:'${if (smooth) "smooth" else "auto"}'});})()"
        runCatching { w.evaluateJavascript(js, null) }
    }

    private fun touch(action: Int) {
        val me0 = IntArray(2).also { getLocationInWindow(it) }
        if (action == MotionEvent.ACTION_DOWN) touchTarget = host.targetAt(cursorX + me0[0], cursorY + me0[1])
        val t = touchTarget ?: host.target() ?: return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDownAt = now
        val downAt = if (touchDownAt == 0L) now else touchDownAt
        val loc = IntArray(2); val me = IntArray(2)
        t.getLocationInWindow(loc); getLocationInWindow(me)
        val x = cursorX + me[0] - loc[0]; val y = cursorY + me[1] - loc[1]
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        val ev = MotionEvent.obtain(downAt, now, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        // cel zniszczony / odpięty w trakcie (zamknięta karta, awaria strony) – zdarzenie pomijane zamiast wyjątku
        if (t.isAttachedToWindow) runCatching { t.dispatchTouchEvent(ev) }
        ev.recycle()
        if (action == MotionEvent.ACTION_DOWN) taps++
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) { touchDownAt = 0L; touchTarget = null }
        lastMove = now; invalidate(); postInvalidateDelayed(HIDE_AFTER_MS + 50)
    }

    fun moveToForTest(x: Float, y: Float) { cursorX = x; cursorY = y }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); Choreographer.getInstance().removeFrameCallback(this); running = false }
}
