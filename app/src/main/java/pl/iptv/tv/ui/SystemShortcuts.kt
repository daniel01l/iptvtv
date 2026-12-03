package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * (Po 7.40) Panel zarządzania w „Profil i opcje”: skróty do ustawień systemu (Wi-Fi, Bluetooth, dźwięk, obraz, pamięć, data
 * i czas, język, ułatwienia dostępu). Każdy skrót próbuje kolejno swoje ekrany ([Item.actions] – Android TV / Google TV
 * i telefon), a gdy urządzenie żadnego nie ma – ogólne ustawienia systemu. Ikony rysowane wektorowo ([draw]) w kolorze
 * podanym przez motyw.
 */
object SystemShortcuts {
    class Item(val key: String, val label: String, val actions: List<String>)

    const val WIFI = "wifi"; const val BLUETOOTH = "bt"; const val SOUND = "sound"; const val DISPLAY = "display"
    const val STORAGE = "storage"; const val DATE = "date"; const val LANGUAGE = "lang"; const val ACCESS = "access"
    const val HEADER = "Urządzenie"

    val ITEMS = listOf(
        Item(WIFI, "Wi-Fi", listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)),
        Item(BLUETOOTH, "Bluetooth", listOf(Settings.ACTION_BLUETOOTH_SETTINGS, "com.google.android.intent.action.CONNECT_INPUT")),
        Item(SOUND, "Dźwięk", listOf(Settings.ACTION_SOUND_SETTINGS)),
        Item(DISPLAY, "Obraz", listOf(Settings.ACTION_DISPLAY_SETTINGS)),
        Item(STORAGE, "Pamięć", listOf(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_MEMORY_CARD_SETTINGS)),
        Item(DATE, "Data i czas", listOf(Settings.ACTION_DATE_SETTINGS)),
        Item(LANGUAGE, "Język", listOf(Settings.ACTION_LOCALE_SETTINGS, Settings.ACTION_INPUT_METHOD_SETTINGS)),
        Item(ACCESS, "Ułatwienia", listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS)),
    )

    /** Ostatnio otwarta akcja (testy). */
    @Volatile var lastAction: String? = null

    /** Otwiera ustawienia skrótu; false – urządzenie nie ma żadnego pasującego ekranu ani ustawień systemu. */
    fun open(a: Activity, item: Item): Boolean {
        for (action in item.actions + Settings.ACTION_SETTINGS) {
            val i = Intent(action)
            if (runCatching { i.resolveActivity(a.packageManager) != null }.getOrDefault(false) && runCatching { a.startActivity(i) }.isSuccess) {
                lastAction = action; return true
            }
        }
        I18n.makeToast(a, "Brak ustawień systemu", android.widget.Toast.LENGTH_SHORT).show()
        return false
    }

    /** Ikona skrótu w obrysie [DrawScope] (linie o zaokrąglonych końcach). */
    fun draw(s: DrawScope, key: String, c: Color) = with(s) {
        val w = size.minDimension
        val ox = (size.width - w) / 2; val oy = (size.height - w) / 2
        fun p(x: Float, y: Float) = Offset(ox + x * w, oy + y * w)
        val st = Stroke(w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c, p(x1, y1), p(x2, y2), st.width, StrokeCap.Round)
        fun arc(cx: Float, cy: Float, r: Float, start: Float, sweep: Float) =
            drawArc(c, start, sweep, false, p(cx - r, cy - r), Size(r * 2 * w, r * 2 * w), style = st)
        when (key) {
            WIFI -> { arc(0.5f, 0.78f, 0.62f, 225f, 90f); arc(0.5f, 0.78f, 0.42f, 225f, 90f); arc(0.5f, 0.78f, 0.22f, 225f, 90f); drawCircle(c, w * 0.06f, p(0.5f, 0.78f)) }
            BLUETOOTH -> drawPath(Path().apply {
                val a = p(0.28f, 0.3f); val b = p(0.7f, 0.7f); val d = p(0.5f, 0.9f); val e = p(0.5f, 0.1f); val f = p(0.7f, 0.3f); val g = p(0.28f, 0.7f)
                moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(d.x, d.y); lineTo(e.x, e.y); lineTo(f.x, f.y); lineTo(g.x, g.y)
            }, c, style = st)
            SOUND -> {
                drawPath(Path().apply {
                    val q = listOf(p(0.1f, 0.4f), p(0.28f, 0.4f), p(0.5f, 0.2f), p(0.5f, 0.8f), p(0.28f, 0.6f), p(0.1f, 0.6f))
                    moveTo(q[0].x, q[0].y); q.drop(1).forEach { lineTo(it.x, it.y) }; close()
                }, c)
                arc(0.5f, 0.5f, 0.2f, -45f, 90f); arc(0.5f, 0.5f, 0.38f, -45f, 90f)
            }
            DISPLAY -> {
                drawRoundRect(c, p(0.08f, 0.16f), Size(0.84f * w, 0.52f * w), CornerRadius(w * 0.06f), style = st)
                line(0.5f, 0.68f, 0.5f, 0.84f); line(0.3f, 0.84f, 0.7f, 0.84f)
            }
            STORAGE -> {
                drawRoundRect(c, p(0.12f, 0.2f), Size(0.76f * w, 0.6f * w), CornerRadius(w * 0.08f), style = st)
                line(0.12f, 0.56f, 0.88f, 0.56f); drawCircle(c, w * 0.045f, p(0.72f, 0.68f)); line(0.26f, 0.68f, 0.46f, 0.68f)
            }
            DATE -> { drawCircle(c, w * 0.4f, p(0.5f, 0.5f), style = st); line(0.5f, 0.5f, 0.5f, 0.26f); line(0.5f, 0.5f, 0.67f, 0.6f) }
            LANGUAGE -> {
                drawCircle(c, w * 0.4f, p(0.5f, 0.5f), style = st)
                drawOval(c, p(0.33f, 0.1f), Size(0.34f * w, 0.8f * w), style = st)
                line(0.1f, 0.5f, 0.9f, 0.5f)
            }
            ACCESS -> {
                drawCircle(c, w * 0.09f, p(0.5f, 0.16f))
                line(0.2f, 0.38f, 0.8f, 0.38f); line(0.5f, 0.38f, 0.5f, 0.6f); line(0.5f, 0.6f, 0.33f, 0.88f); line(0.5f, 0.6f, 0.67f, 0.88f)
            }
        }
    }
}
