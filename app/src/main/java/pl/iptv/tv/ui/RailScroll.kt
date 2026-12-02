package pl.iptv.tv.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.ScrollView

/**
 * (7.16) Pasek ikon STube: przewijanie za fokusem łagodną animacją (zaznaczona ikona jest utrzymywana w środku widoku, a nie przy
 * samej krawędzi, jak w domyślnym ScrollView), z zanikaniem ikon przy krawędziach – granica widocznych ikon jest miękka.
 */
class RailScrollView(c: Context, a: android.util.AttributeSet? = null) : ScrollView(c, a) {
    private var anim: ObjectAnimator? = null

    init {
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(Ui.dp(44))
    }

    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
        val content = getChildAt(0) ?: return false
        val maxY = (content.height - height + paddingTop + paddingBottom).coerceAtLeast(0)
        if (maxY == 0) return false
        // prostokąt we współrzędnych dziecka (rail) – środek ikony ma trafić w środek widoku
        val target = (child.top + rectangle.centerY() - height / 2).coerceIn(0, maxY)
        if (target != scrollY) scrollSmooth(target)
        return true
    }

    private fun scrollSmooth(y: Int) {
        anim?.cancel()
        anim = ObjectAnimator.ofInt(this, "scrollY", scrollY, y).apply {
            duration = if (pl.iptv.tv.ui.DevicePerformanceProfile.uiLow) 0 else 240; interpolator = DecelerateInterpolator(1.6f); start()
        }
    }
}

/** Poziomy odpowiednik [RailScrollView] (pasek ikon na wąskim ekranie). */
class RailHorizontalScrollView(c: Context) : HorizontalScrollView(c) {
    private var anim: ObjectAnimator? = null

    init {
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(Ui.dp(36))
    }

    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
        val content = getChildAt(0) ?: return false
        val maxX = (content.width - width + paddingLeft + paddingRight).coerceAtLeast(0)
        if (maxX == 0) return false
        val target = (child.left + rectangle.centerX() - width / 2).coerceIn(0, maxX)
        if (target != scrollX) {
            anim?.cancel()
            anim = ObjectAnimator.ofInt(this, "scrollX", scrollX, target).apply {
                duration = if (pl.iptv.tv.ui.DevicePerformanceProfile.uiLow) 0 else 240; interpolator = DecelerateInterpolator(1.6f); start()
            }
        }
        return true
    }
}

/**
 * (7.40) Rząd kafelków funkcji odtwarzacza STube: bez skoku przewijania przy zmianie fokusu (wbudowane „pokaż zaznaczony” wyłączone –
 * `revealOnFocusHint`), zamiast tego łagodne przewinięcie tak, by zaznaczony kafelek stał w środku rzędu (pierwszy / ostatni – przy
 * krawędzi), a kafelki przy granicy rzędu wygaszają się miękko zamiast ostrego ucięcia.
 */
class TileScrollView(c: Context) : HorizontalScrollView(c) {
    private var anim: ObjectAnimator? = null
    private val r = Rect()

    init {
        isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER; isFocusable = false
        isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(Ui.dp(40))
    }

    override fun requestChildFocus(child: View?, focused: View?) {
        focused?.revealOnFocusHint = false
        super.requestChildFocus(child, focused)
        if (focused != null) reveal(focused)
    }

    /** Przewinięcie do [v] (środek kafelka w środku rzędu). */
    fun reveal(v: View) {
        val content = getChildAt(0) ?: return
        val view = width - paddingLeft - paddingRight
        if (view <= 0 || v.width <= 0) return
        val max = (content.width - view).coerceAtLeast(0)
        r.set(0, 0, v.width, v.height)
        if (runCatching { offsetDescendantRectToMyCoords(v, r) }.isFailure) return
        val target = (r.centerX() - paddingLeft - view / 2).coerceIn(0, max)
        if (target == scrollX) return
        anim?.cancel()
        if (pl.iptv.tv.ui.DevicePerformanceProfile.uiLow) { scrollTo(target, 0); return }
        anim = ObjectAnimator.ofInt(this, "scrollX", scrollX, target).apply { duration = 200; interpolator = DecelerateInterpolator(1.6f); start() }
    }
}
