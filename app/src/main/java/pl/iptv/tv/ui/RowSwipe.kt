package pl.iptv.tv.ui

import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * (7.34) Gesty przesuwania wierszy kolejki STube na ekranach dotykowych (telefon / tablet): w prawo – „Odtwórz jako następny”,
 * w lewo – „Usuń z kolejki”. Listy STube są na widokach (RecyclerView), więc gest jest słuchaczem dotyku listy
 * ([RecyclerView.OnItemTouchListener]) – pilot / D-pad na TV nie generuje zdarzeń dotyku i działa bez zmian.
 *
 * Wiersz przesuwa się wyłącznie przez `translationX` (właściwość warstwy – bez układania i ponownego wiązania treści wiersza),
 * warstwa akcji jest rysowana pod wierszem ([RecyclerView.ItemDecoration.onDraw]) tylko w odsłoniętym pasie.
 * W prawo: opór sprężysty powyżej [THRESHOLD_DP] (najwyżej [MAX_RIGHT_DP]), akcja po puszczeniu i powrocie sprężyną
 * ([SPRING_DAMPING] / [SPRING_STIFFNESS]). W lewo: próg [REMOVE_FRACTION] szerokości, wysunięcie [EXIT_MS] i usunięcie
 * (pozostałe wiersze zsuwają się animacją listy). Start w pasie [EDGE_DP] od krawędzi ekranu jest ignorowany (systemowy gest
 * „wstecz”), ruch pionowy zostaje przewijaniem listy. Jedna haptyka na kierunek gestu; podczas animacji akcji lista jest
 * zablokowana ([locked]) – akcja nie wykona się dwa razy.
 */
class RowSwipe private constructor(private val rv: RecyclerView, private val radiusDp: Int, private val cb: Callback) :
    RecyclerView.ItemDecoration(), RecyclerView.OnItemTouchListener {

    /** Akcje wiersza [pos] (pozycja adaptera w chwili wywołania). [remove] usuwa wiersz z adaptera od razu (`notifyItemRemoved`). */
    interface Callback {
        fun canPlayNext(pos: Int): Boolean
        fun canRemove(pos: Int): Boolean
        fun playNext(pos: Int)
        fun remove(pos: Int)
    }

    companion object {
        const val THRESHOLD_DP = 72
        const val MAX_RIGHT_DP = 112
        const val REMOVE_FRACTION = 0.35f
        const val EDGE_DP = 24
        const val SPRING_DAMPING = 0.72f
        const val SPRING_STIFFNESS = 420f
        const val EXIT_MS = 200L
        const val ICON_REST = 0.8f
        const val ICON_ARMED = 1.12f
        const val REMOVE_COLOR = 0xFFE53935.toInt()
        /** Kierunek bez akcji (np. bieżący utwór): wiersz tylko lekko ustępuje. */
        const val BLOCKED_FACTOR = 0.2f
        const val BLOCKED_MAX_DP = 24

        fun attach(rv: RecyclerView, radiusDp: Int = 14, cb: Callback): RowSwipe =
            RowSwipe(rv, radiusDp, cb).also { rv.addItemDecoration(it); rv.addOnItemTouchListener(it) }

        /** Przesunięcie w prawo: do progu 1 : 1, dalej opór sprężysty zbliżający się do [max] (nigdy go nie przekracza). */
        fun rightOffset(dx: Float, threshold: Float, max: Float): Float {
            if (dx <= threshold) return dx.coerceAtLeast(0f)
            val room = max - threshold
            return threshold + room * (1f - exp(-(dx - threshold) / room))
        }

        /** Przesunięcie w lewo (ujemne): za palcem, najwyżej o szerokość wiersza. */
        fun leftOffset(dx: Float, width: Float): Float = dx.coerceIn(-width, 0f)

        fun blockedOffset(dx: Float, max: Float): Float = (dx * BLOCKED_FACTOR).coerceIn(-max, max)

        /** Próg aktywacji: w prawo – ruch palca ≥ [threshold]; w lewo – wychylenie ≥ [REMOVE_FRACTION] szerokości. */
        fun armedRight(dx: Float, threshold: Float) = dx >= threshold
        fun armedLeft(offset: Float, width: Float) = width > 0f && -offset >= width * REMOVE_FRACTION

        /**
         * Krok sprężyny tłumionej (cel 0): zwraca nową pozycję i prędkość po [dt] sekundach (całkowanie w krokach ≤ 4 ms).
         * Tłumienie [SPRING_DAMPING] < 1 – lekkie odbicie, jak `spring(dampingRatio = 0.72f, stiffness = 420f)`.
         */
        fun springStep(x: Float, v: Float, dt: Float, damping: Float = SPRING_DAMPING, stiffness: Float = SPRING_STIFFNESS): Pair<Float, Float> {
            val c = 2f * damping * sqrt(stiffness)
            var px = x; var pv = v; var left = dt.coerceIn(0f, 0.064f)
            while (left > 0f) {
                val h = minOf(left, 0.004f)
                pv += (-stiffness * px - c * pv) * h
                px += pv * h
                left -= h
            }
            return px to pv
        }

        /** Do testów: bez czekania na klatki animacji (Robolectric) – animacje kończą się od razu. */
        @Volatile var instantForTest = false
    }

    private val density = rv.resources.displayMetrics.density
    private fun dp(v: Int) = v * density
    private val slop = ViewConfiguration.get(rv.context).scaledTouchSlop.toFloat()

    private var child: View? = null
    private var tracking = false
    private var dragging = false
    private var downX = 0f; private var downY = 0f; private var baseX = 0f; private var startTx = 0f
    private var canNext = false; private var canRemove = false
    private var armed = 0                                   // 0 – brak, 1 – „następny”, -1 – „usuń”
    private var hapticRight = false; private var hapticLeft = false
    private var iconScale = ICON_REST
    private var iconAnim: ValueAnimator? = null
    private var spring: TimeAnimator? = null
    /** Trwa animacja zatwierdzonej akcji – nowe gesty są ignorowane (blokada wielokrotnego wywołania). */
    var locked = false; private set
    /** Liczniki do testów. */
    var haptics = 0; private set

    init {
        // wiersz wraca do puli / na ekran zawsze bez przesunięcia (po usunięciu widok jest używany ponownie dla innej pozycji)
        rv.addRecyclerListener { it.itemView.translationX = 0f }
        rv.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) { if (view !== child) view.translationX = 0f }
            override fun onChildViewDetachedFromWindow(view: View) { if (view === child && !locked) { spring?.cancel(); view.translationX = 0f; child = null } }
        })
    }

    // ---------- dotyk ----------

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = false; dragging = false
                if (locked) return false
                val screenW = rv.resources.displayMetrics.widthPixels
                if (e.rawX < dp(EDGE_DP) || e.rawX > screenW - dp(EDGE_DP)) return false       // systemowy gest „wstecz”
                val v = rv.findChildViewUnder(e.x, e.y) ?: return false
                val pos = rv.getChildAdapterPosition(v)
                if (pos < 0) return false
                canNext = cb.canPlayNext(pos); canRemove = cb.canRemove(pos)
                if (!canNext && !canRemove) return false
                if (child !== v) { spring?.cancel(); child?.translationX = 0f }
                spring?.cancel()                                                                // chwycony w trakcie powrotu – od bieżącego położenia
                child = v; startTx = v.translationX
                downX = e.x; downY = e.y; tracking = true
                armed = 0; hapticRight = false; hapticLeft = false; setIconScale(ICON_REST, animate = false)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                val dx = e.x - downX; val dy = e.y - downY
                if (abs(dy) > slop && abs(dy) >= abs(dx)) { tracking = false; settle(); return false }   // pion – przewijanie listy
                if (abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) {
                    dragging = true; baseX = e.x
                    rv.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { if (tracking && !dragging) settle(); tracking = false }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        if (!dragging) return
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag(startTx + e.x - baseX)
            MotionEvent.ACTION_UP -> { dragging = false; tracking = false; release() }
            MotionEvent.ACTION_CANCEL -> { dragging = false; tracking = false; armed = 0; settle() }
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) {}

    private fun drag(dx: Float) {
        val v = child ?: return
        val w = v.width.toFloat()
        val off: Float; val now: Int
        if (dx >= 0f) {
            off = if (canNext) rightOffset(dx, dp(THRESHOLD_DP), dp(MAX_RIGHT_DP)) else blockedOffset(dx, dp(BLOCKED_MAX_DP))
            now = if (canNext && armedRight(dx, dp(THRESHOLD_DP))) 1 else 0
        } else {
            off = if (canRemove) leftOffset(dx, w) else blockedOffset(dx, dp(BLOCKED_MAX_DP))
            now = if (canRemove && armedLeft(off, w)) -1 else 0
        }
        if (now == 1 && !hapticRight) { hapticRight = true; haptic(v) }
        if (now == -1 && !hapticLeft) { hapticLeft = true; haptic(v) }
        if (now != armed) { armed = now; setIconScale(if (now != 0) ICON_ARMED else ICON_REST, animate = true) }
        v.translationX = off
        rv.invalidate()
    }

    private fun haptic(v: View) {
        haptics++
        runCatching { v.performHapticFeedback(if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE else HapticFeedbackConstants.CLOCK_TICK) }
    }

    private fun release() {
        val v = child ?: return
        when (armed) {
            1 -> {
                locked = true
                settle { val pos = rv.getChildAdapterPosition(v); locked = false; if (pos >= 0 && cb.canPlayNext(pos)) cb.playNext(pos) }
            }
            -1 -> {
                locked = true
                val end = {
                    val pos = rv.getChildAdapterPosition(v)
                    if (pos >= 0 && cb.canRemove(pos)) {
                        // pozostałe wiersze zsuwają się płynnie – animator tylko na czas tej zmiany (listy STube są bez animatora)
                        val temp = rv.itemAnimator == null
                        if (temp) rv.itemAnimator = DefaultItemAnimator().apply { removeDuration = 0 }
                        cb.remove(pos)
                        if (temp) rv.postDelayed({ if (!locked) rv.itemAnimator = null }, 400)
                    }
                    // wiersz, którego akcja nie usunęła (np. bieżący utwór – przejście do następnego), wraca na miejsce
                    if (v.parent === rv && rv.getChildAdapterPosition(v) >= 0) v.translationX = 0f
                    child = null; armed = 0; locked = false; rv.invalidate()
                }
                if (instantForTest) { v.translationX = -v.width.toFloat(); end() }
                else v.animate().translationX(-v.width.toFloat()).setDuration(EXIT_MS)
                    .setInterpolator(android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f))            // FastOutSlowIn
                    .setUpdateListener { rv.invalidate() }.withEndAction { v.animate().setUpdateListener(null); end() }.start()
            }
            else -> settle()
        }
    }

    /** Sprężysty powrót wiersza do 0; [after] – po zatrzymaniu. */
    private fun settle(after: (() -> Unit)? = null) {
        val v = child ?: run { after?.invoke(); return }
        spring?.cancel()
        fun done() { v.translationX = 0f; if (child === v) child = null; armed = 0; rv.invalidate(); after?.invoke() }
        if (instantForTest || v.translationX == 0f) { done(); return }
        var x = v.translationX; var vel = 0f
        spring = TimeAnimator().apply {
            setTimeListener { anim, _, dtMs ->
                val (nx, nv) = springStep(x, vel, dtMs / 1000f)
                x = nx; vel = nv
                if (abs(x) < 0.5f && abs(vel) < 20f) { anim.cancel(); spring = null; done() }
                else { v.translationX = x; rv.invalidate() }
            }
            start()
        }
    }

    private fun setIconScale(target: Float, animate: Boolean) {
        iconAnim?.cancel()
        if (!animate || instantForTest) { iconScale = target; return }
        iconAnim = ValueAnimator.ofFloat(iconScale, target).apply {
            duration = 140
            addUpdateListener { iconScale = it.animatedValue as Float; rv.invalidate() }
            start()
        }
    }

    // ---------- warstwa akcji pod wierszem ----------

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = 0xFFFFFFFF.toInt() }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val rect = RectF()
    private val path = Path()

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val v = child ?: return
        val tx = v.translationX
        if (tx == 0f || v.parent !== parent) return
        val top = v.top + v.translationY; val bottom = v.bottom + v.translationY
        val r = dp(radiusDp)
        val icon = dp(26); val pad = dp(22)
        rect.set(v.left.toFloat(), top, v.right.toFloat(), bottom)
        c.save()
        if (tx > 0f) {
            c.clipRect(v.left.toFloat(), top, v.left + tx, bottom)
            fill.color = Ui.accent or 0xFF000000.toInt()
            c.drawRoundRect(rect, r, r, fill)
            if (canNext) drawPlayNext(c, v.left + pad + icon / 2, (top + bottom) / 2, icon * iconScale)
        } else {
            c.clipRect(v.right + tx, top, v.right.toFloat(), bottom)
            fill.color = REMOVE_COLOR
            c.drawRoundRect(rect, r, r, fill)
            if (canRemove) drawTrash(c, v.right - pad - icon / 2, (top + bottom) / 2, icon * iconScale)
        }
        c.restore()
    }

    /** „Odtwórz jako następny”: trzy linie listy i trójkąt odtwarzania. */
    private fun drawPlayNext(c: Canvas, cx: Float, cy: Float, s: Float) {
        stroke.strokeWidth = s * 0.09f
        val l = cx - s / 2; val t = cy - s / 2
        c.drawLine(l, t + s * 0.22f, l + s * 0.62f, t + s * 0.22f, stroke)
        c.drawLine(l, t + s * 0.46f, l + s * 0.62f, t + s * 0.46f, stroke)
        c.drawLine(l, t + s * 0.70f, l + s * 0.36f, t + s * 0.70f, stroke)
        path.reset(); path.moveTo(l + s * 0.56f, t + s * 0.56f); path.lineTo(l + s, t + s * 0.74f); path.lineTo(l + s * 0.56f, t + s * 0.92f); path.close()
        c.drawPath(path, solid)
    }

    /** Kosz: pokrywa z uchwytem i korpus z dwiema liniami. */
    private fun drawTrash(c: Canvas, cx: Float, cy: Float, s: Float) {
        stroke.strokeWidth = s * 0.09f
        val l = cx - s / 2; val t = cy - s / 2
        c.drawLine(l + s * 0.14f, t + s * 0.24f, l + s * 0.86f, t + s * 0.24f, stroke)
        c.drawLine(l + s * 0.38f, t + s * 0.10f, l + s * 0.62f, t + s * 0.10f, stroke)
        c.drawLine(l + s * 0.38f, t + s * 0.10f, l + s * 0.38f, t + s * 0.24f, stroke)
        c.drawLine(l + s * 0.62f, t + s * 0.10f, l + s * 0.62f, t + s * 0.24f, stroke)
        path.reset(); path.moveTo(l + s * 0.24f, t + s * 0.24f); path.lineTo(l + s * 0.30f, t + s * 0.92f); path.lineTo(l + s * 0.70f, t + s * 0.92f); path.lineTo(l + s * 0.76f, t + s * 0.24f)
        c.drawPath(path, stroke)
        c.drawLine(l + s * 0.42f, t + s * 0.40f, l + s * 0.43f, t + s * 0.76f, stroke)
        c.drawLine(l + s * 0.58f, t + s * 0.40f, l + s * 0.57f, t + s * 0.76f, stroke)
    }
}
