package pl.iptv.tv.browser

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/** Ikony przeglądarki rysowane w Compose (bez zasobów). */
enum class BIcon { BACK, FORWARD, RELOAD, HOME, MIC, STAR, STAR_ON, CURSOR, DPAD, ADD, SEARCH, GLOBE, TABS, MORE, CLOSE, PLAY, QR, PIN }

@Composable
fun BIconBox(icon: BIcon, color: Color, sizeDp: Int) {
    Canvas(Modifier.size(sizeDp.dp)) { drawBIcon(icon, color) }
}

fun DrawScope.drawBIcon(icon: BIcon, c: Color) {
    val m = minOf(size.width, size.height)
    val st = Stroke(m * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(x: Float, y: Float) = Offset(x * m, y * m)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c, p(x1, y1), p(x2, y2), st.width, StrokeCap.Round)
    fun path(fill: Boolean = false, b: Path.() -> Unit) = drawPath(Path().apply(b), c, style = if (fill) androidx.compose.ui.graphics.drawscope.Fill else st)
    when (icon) {
        BIcon.BACK -> { line(0.2f, 0.5f, 0.8f, 0.5f); path { moveTo(0.45f * m, 0.25f * m); lineTo(0.2f * m, 0.5f * m); lineTo(0.45f * m, 0.75f * m) } }
        BIcon.FORWARD -> { line(0.2f, 0.5f, 0.8f, 0.5f); path { moveTo(0.55f * m, 0.25f * m); lineTo(0.8f * m, 0.5f * m); lineTo(0.55f * m, 0.75f * m) } }
        BIcon.RELOAD -> {
            drawArc(c, -60f, 290f, false, topLeft = p(0.2f, 0.2f), size = androidx.compose.ui.geometry.Size(0.6f * m, 0.6f * m), style = st)
            path(true) { moveTo(0.62f * m, 0.12f * m); lineTo(0.86f * m, 0.24f * m); lineTo(0.64f * m, 0.38f * m); close() }
        }
        BIcon.HOME -> path { moveTo(0.15f * m, 0.5f * m); lineTo(0.5f * m, 0.18f * m); lineTo(0.85f * m, 0.5f * m)
            moveTo(0.27f * m, 0.42f * m); lineTo(0.27f * m, 0.82f * m); lineTo(0.73f * m, 0.82f * m); lineTo(0.73f * m, 0.42f * m) }
        BIcon.MIC -> {
            drawRoundRect(c, p(0.38f, 0.12f), androidx.compose.ui.geometry.Size(0.24f * m, 0.42f * m), androidx.compose.ui.geometry.CornerRadius(0.12f * m))
            drawArc(c, 0f, 180f, false, topLeft = p(0.26f, 0.3f), size = androidx.compose.ui.geometry.Size(0.48f * m, 0.4f * m), style = st)
            line(0.5f, 0.7f, 0.5f, 0.86f); line(0.36f, 0.86f, 0.64f, 0.86f)
        }
        BIcon.STAR, BIcon.STAR_ON -> path(icon == BIcon.STAR_ON) {
            for (i in 0 until 10) {
                val r = if (i % 2 == 0) 0.4f else 0.17f; val a = Math.toRadians(-90.0 + i * 36.0)
                val x = (0.5f + r * cos(a).toFloat()) * m; val y = (0.53f + r * sin(a).toFloat()) * m
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }; close()
        }
        BIcon.CURSOR -> path(true) {
            moveTo(0.28f * m, 0.12f * m); lineTo(0.28f * m, 0.8f * m); lineTo(0.44f * m, 0.64f * m); lineTo(0.56f * m, 0.88f * m)
            lineTo(0.66f * m, 0.83f * m); lineTo(0.54f * m, 0.6f * m); lineTo(0.76f * m, 0.6f * m); close()
        }
        BIcon.DPAD -> {
            drawCircle(c, 0.38f * m, p(0.5f, 0.5f), style = st); drawCircle(c, 0.11f * m, p(0.5f, 0.5f))
            for (k in 0 until 4) { val a = Math.toRadians(k * 90.0); val x = 0.5f + 0.26f * cos(a).toFloat(); val y = 0.5f + 0.26f * sin(a).toFloat()
                drawCircle(c, 0.04f * m, p(x, y)) }
        }
        BIcon.TABS -> {
            drawRoundRect(c, p(0.26f, 0.14f), androidx.compose.ui.geometry.Size(0.6f * m, 0.5f * m), androidx.compose.ui.geometry.CornerRadius(0.08f * m), style = st)
            drawRoundRect(c, p(0.14f, 0.34f), androidx.compose.ui.geometry.Size(0.6f * m, 0.5f * m), androidx.compose.ui.geometry.CornerRadius(0.08f * m), style = st)
        }
        BIcon.MORE -> for (k in 0..2) drawCircle(c, 0.075f * m, p(0.5f, 0.24f + k * 0.26f))
        BIcon.PLAY -> path(true) { moveTo(0.3f * m, 0.18f * m); lineTo(0.3f * m, 0.82f * m); lineTo(0.84f * m, 0.5f * m); close() }
        BIcon.QR -> {
            for ((x, y) in listOf(0.14f to 0.14f, 0.56f to 0.14f, 0.14f to 0.56f)) {
                drawRect(c, p(x, y), androidx.compose.ui.geometry.Size(0.3f * m, 0.3f * m), style = Stroke(m * 0.07f))
                drawRect(c, p(x + 0.1f, y + 0.1f), androidx.compose.ui.geometry.Size(0.1f * m, 0.1f * m))
            }
            drawRect(c, p(0.6f, 0.6f), androidx.compose.ui.geometry.Size(0.1f * m, 0.1f * m)); drawRect(c, p(0.76f, 0.76f), androidx.compose.ui.geometry.Size(0.1f * m, 0.1f * m))
        }
        BIcon.PIN -> {
            drawCircle(c, 0.2f * m, p(0.5f, 0.36f), style = st)
            path { moveTo(0.32f * m, 0.47f * m); lineTo(0.5f * m, 0.88f * m); lineTo(0.68f * m, 0.47f * m) }
        }
        BIcon.CLOSE -> { line(0.25f, 0.25f, 0.75f, 0.75f); line(0.75f, 0.25f, 0.25f, 0.75f) }
        BIcon.ADD -> { line(0.5f, 0.2f, 0.5f, 0.8f); line(0.2f, 0.5f, 0.8f, 0.5f) }
        BIcon.SEARCH -> { drawCircle(c, 0.25f * m, p(0.43f, 0.43f), style = st); line(0.62f, 0.62f, 0.85f, 0.85f) }
        BIcon.GLOBE -> {
            drawCircle(c, 0.4f * m, p(0.5f, 0.5f), style = st)
            drawOval(c, p(0.32f, 0.1f), androidx.compose.ui.geometry.Size(0.36f * m, 0.8f * m), style = st)
            line(0.1f, 0.5f, 0.9f, 0.5f)
            drawArc(c, 200f, 140f, false, topLeft = p(0.14f, 0.26f), size = androidx.compose.ui.geometry.Size(0.72f * m, 0.5f * m), style = Stroke(st.width * 0.7f))
        }
    }
}
