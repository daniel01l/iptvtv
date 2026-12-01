package pl.iptv.tv.ui

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.math.abs

/**
 * (7.34) Gesty przesuwania wierszy kolejki STube ([RowSwipe]) na ekranie dotykowym: w prawo – „Odtwórz jako następny”
 * (próg 72 dp, opór do 112 dp), w lewo – „Usuń z kolejki” (próg 35 % szerokości), jedna haptyka na gest, strefa krawędzi
 * ekranu, rozdzielenie od przewijania pionowego, wiersze bez akcji.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V734SwipeTest {
    private lateinit var rv: RecyclerView
    private lateinit var swipe: RowSwipe
    private val rows = mutableListOf<String>()
    private val nextCalls = mutableListOf<String>()
    private val removeCalls = mutableListOf<String>()
    private var density = 2f
    private val rowH get() = (60 * density).toInt()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private inner class A : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(TextView(parent.context).apply {
            isClickable = true; layoutParams = RecyclerView.LayoutParams(-1, rowH) }) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) { (holder.itemView as TextView).text = rows[position] }
    }

    @Before fun setup() {
        RowSwipe.instantForTest = true
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        density = a.resources.displayMetrics.density
        rows.clear(); rows += listOf("bieżący", "A", "B", "C", "D"); nextCalls.clear(); removeCalls.clear()
        rv = RecyclerView(a).apply { layoutManager = LinearLayoutManager(a); adapter = A(); itemAnimator = null }
        a.setContentView(rv)
        // wiersz 0 – bieżący utwór (bez akcji), pozostałe – obie akcje
        swipe = RowSwipe.attach(rv, 12, object : RowSwipe.Callback {
            override fun canPlayNext(pos: Int) = pos > 0
            override fun canRemove(pos: Int) = pos > 0
            override fun playNext(pos: Int) { nextCalls += rows[pos] }
            override fun remove(pos: Int) { removeCalls += rows.removeAt(pos); rv.adapter!!.notifyItemRemoved(pos) }
        })
        layout()
    }

    @After fun tearDown() { RowSwipe.instantForTest = false }

    private fun layout() {
        val w = rv.resources.displayMetrics.widthPixels; val h = rv.resources.displayMetrics.heightPixels
        rv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        rv.layout(0, 0, w, h); idle()
    }

    private val width get() = rv.width.toFloat()
    private fun rowY(pos: Int) = pos * rowH + rowH / 2f
    private fun row(pos: Int) = rv.layoutManager!!.findViewByPosition(pos)!!
    private var downAt = 0L
    private fun ev(action: Int, x: Float, y: Float) { val e = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0); rv.dispatchTouchEvent(e); e.recycle() }
    private fun down(x: Float, y: Float) { downAt = SystemClock.uptimeMillis(); ev(MotionEvent.ACTION_DOWN, x, y) }
    /** Ruch palca małymi krokami z ([x0], [y0]) do ([x1], [y1]) – bez puszczenia. */
    private fun move(x0: Float, y0: Float, x1: Float, y1: Float) {
        val n = (maxOf(abs(x1 - x0), abs(y1 - y0)) / 10f).toInt().coerceAtLeast(1)
        for (i in 1..n) ev(MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n)
    }
    private fun up(x: Float, y: Float) { ev(MotionEvent.ACTION_UP, x, y); idle() }

    @Test fun offsetsThresholdsAndSpring() {
        val t = 72f; val max = 112f
        assertEquals(40f, RowSwipe.rightOffset(40f, t, max), 0.01f)                 // do progu za palcem
        assertEquals(t, RowSwipe.rightOffset(t, t, max), 0.01f)
        var prev = t
        for (dx in listOf(80f, 120f, 200f, 400f, 2000f)) {                           // dalej opór: rośnie, nigdy ponad maksimum
            val o = RowSwipe.rightOffset(dx, t, max); assertTrue(o > prev - 0.001f); assertTrue(o <= max); assertTrue(o < dx); prev = o
        }
        assertEquals(0f, RowSwipe.rightOffset(-5f, t, max), 0.01f)
        assertEquals(-300f, RowSwipe.leftOffset(-300f, 800f), 0.01f); assertEquals(-800f, RowSwipe.leftOffset(-2000f, 800f), 0.01f)
        assertTrue(RowSwipe.armedRight(72f, t)); assertFalse(RowSwipe.armedRight(71f, t))
        assertTrue(RowSwipe.armedLeft(-280f, 800f)); assertFalse(RowSwipe.armedLeft(-279f, 800f)); assertFalse(RowSwipe.armedLeft(-10f, 0f))
        assertEquals(RowSwipe.BLOCKED_MAX_DP.toFloat(), RowSwipe.blockedOffset(900f, RowSwipe.BLOCKED_MAX_DP.toFloat()), 0.01f)
        // sprężyna (tłumienie 0,72 – jedno lekkie odbicie): wraca do zera w ułamku sekundy
        var x = 200f; var v = 0f; var crossed = false; var steps = 0
        while (steps < 200 && !(abs(x) < 0.5f && abs(v) < 20f)) { val r = RowSwipe.springStep(x, v, 0.016f); x = r.first; v = r.second; if (x < 0f) crossed = true; steps++ }
        assertTrue("sprężyna się zatrzymuje ($steps klatek)", steps < 80)
        assertTrue("lekkie odbicie", crossed)
    }

    @Test fun swipeRightPlaysNextOnceAndSpringsBack() {
        val y = rowY(1); val x0 = width / 2
        down(x0, y); move(x0, y, x0 + 60 * density, y)                               // przed progiem
        val r = row(1)
        assertTrue(r.translationX > 0f); assertEquals(0, swipe.haptics)
        move(x0 + 60 * density, y, x0 + 260 * density, y)                            // daleko za progiem – opór, najwyżej 112 dp
        assertTrue(r.translationX > RowSwipe.THRESHOLD_DP * density); assertTrue(r.translationX <= RowSwipe.MAX_RIGHT_DP * density)
        assertEquals("haptyka raz na gest", 1, swipe.haptics)
        move(x0 + 260 * density, y, x0 + 100 * density, y); move(x0 + 100 * density, y, x0 + 260 * density, y)   // cofnięcie i ponownie za próg
        assertEquals(1, swipe.haptics)
        assertTrue("akcja dopiero po puszczeniu", nextCalls.isEmpty())
        up(x0 + 260 * density, y)
        assertEquals(listOf("A"), nextCalls); assertTrue(removeCalls.isEmpty())
        assertEquals(0f, r.translationX, 0.01f); assertFalse(swipe.locked)
        assertEquals("wiersz zostaje na liście", 5, rows.size)
    }

    @Test fun shortSwipesDoNothing() {
        val y = rowY(2); val x0 = width / 2
        down(x0, y); move(x0, y, x0 + 50 * density, y); up(x0 + 50 * density, y)       // w prawo przed progiem 72 dp
        down(x0, y); move(x0, y, x0 - width * 0.2f, y); up(x0 - width * 0.2f, y)       // w lewo przed progiem 35 %
        assertTrue(nextCalls.isEmpty()); assertTrue(removeCalls.isEmpty())
        assertEquals(0, swipe.haptics); assertEquals(0f, row(2).translationX, 0.01f)
    }

    @Test fun swipeLeftRemovesRowOnce() {
        val y = rowY(2); val x0 = width * 0.8f; val x1 = width * 0.25f
        down(x0, y); move(x0, y, x1, y)
        assertTrue(row(2).translationX < -width * RowSwipe.REMOVE_FRACTION)
        assertEquals(1, swipe.haptics); assertTrue(removeCalls.isEmpty())
        up(x1, y); layout()
        assertEquals(listOf("B"), removeCalls); assertTrue(nextCalls.isEmpty())
        assertEquals(listOf("bieżący", "A", "C", "D"), rows)
        // pozostałe wiersze na swoich miejscach, żaden nie został z przesunięciem
        for (i in rows.indices) assertEquals(0f, row(i).translationX, 0.01f)
        assertEquals("C", (row(2) as TextView).text.toString()); assertFalse(swipe.locked)
        // następny gest działa od razu na nowym wierszu w tym miejscu
        down(x0, y); move(x0, y, x1, y); up(x1, y); layout()
        assertEquals(listOf("B", "C"), removeCalls)
    }

    @Test fun edgeZoneVerticalScrollAndRowsWithoutActionsAreIgnored() {
        val y = rowY(1)
        // start w pasie 24 dp od lewej / prawej krawędzi ekranu – systemowy gest „wstecz”
        val edge = (RowSwipe.EDGE_DP - 4) * density
        down(edge, y); move(edge, y, edge + 300 * density, y); up(edge + 300 * density, y)
        down(width - edge, y); move(width - edge, y, width * 0.2f, y); up(width * 0.2f, y)
        assertTrue(nextCalls.isEmpty()); assertTrue(removeCalls.isEmpty()); assertEquals(0f, row(1).translationX, 0.01f)
        // ruch pionowy (przewijanie listy), nawet z późniejszym odchyleniem w bok
        val x0 = width / 2
        down(x0, y); move(x0, y, x0 + 6 * density, y + 120 * density); move(x0 + 6 * density, y + 120 * density, x0 + 300 * density, y + 130 * density); up(x0 + 300 * density, y + 130 * density)
        assertTrue(nextCalls.isEmpty()); assertTrue(removeCalls.isEmpty())
        // bieżący utwór (wiersz bez akcji) – gest nie startuje
        val y0 = rowY(0)
        down(x0, y0); move(x0, y0, x0 + 300 * density, y0); up(x0 + 300 * density, y0)
        down(x0, y0); move(x0, y0, x0 - 350 * density, y0); up(x0 - 350 * density, y0)
        assertTrue(nextCalls.isEmpty()); assertTrue(removeCalls.isEmpty()); assertEquals(0, swipe.haptics)
        assertEquals(0f, row(0).translationX, 0.01f); assertEquals(5, rows.size)
    }
}
