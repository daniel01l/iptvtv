package pl.iptv.tv.filemanager.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import pl.iptv.tv.filemanager.FileType
import pl.iptv.tv.filemanager.VolumeKind

/** Ikony eksploratora plików rysowane wektorowo w Compose (ostre w każdej rozdzielczości, bez zasobów). */
enum class FmIcon {
    FOLDER, FILE, VIDEO, AUDIO, IMAGE, ARCHIVE, APK, PLAYLIST, SUBTITLE, TEXT, DOC,
    DRIVE, USB, SD, DOWNLOAD, LINK,
    LIST, GRID, SORT, SEARCH, PASTE, NEW_FOLDER, COPY, CUT, RENAME, DELETE, INFO, ZIP, UNZIP, SELECT, CHECK, CLOSE, OPEN, KEY, UP, QR;

    companion object {
        fun of(t: FileType): FmIcon = when (t) {
            FileType.FOLDER -> FOLDER; FileType.VIDEO -> VIDEO; FileType.AUDIO -> AUDIO; FileType.IMAGE -> IMAGE
            FileType.ARCHIVE -> ARCHIVE; FileType.APK -> APK; FileType.PLAYLIST -> PLAYLIST; FileType.SUBTITLE -> SUBTITLE
            FileType.TEXT -> TEXT; FileType.DOC -> DOC; FileType.OTHER -> FILE
        }

        fun of(k: VolumeKind, id: String): FmIcon = when (k) {
            VolumeKind.INTERNAL -> DRIVE; VolumeKind.USB -> USB; VolumeKind.SD -> SD; VolumeKind.SAF -> LINK
            VolumeKind.SHORTCUT -> when {
                id.endsWith("Download") -> DOWNLOAD; id.endsWith("Movies") -> VIDEO; id.endsWith("Music") -> AUDIO
                id.endsWith("Pictures") -> IMAGE; else -> DOC
            }
        }

        /** Kolor ikony rodzaju pliku (rozpoznawalny na odległość, niezależny od motywu). */
        fun tint(t: FileType): Color = when (t) {
            FileType.FOLDER -> Color(0xFFF2B84B); FileType.VIDEO -> Color(0xFF5B9BFF); FileType.AUDIO -> Color(0xFFB57BFF)
            FileType.IMAGE -> Color(0xFF34C38F); FileType.ARCHIVE -> Color(0xFFE88A3C); FileType.APK -> Color(0xFF7ED957)
            FileType.PLAYLIST -> Color(0xFF38BDF8); FileType.SUBTITLE -> Color(0xFFE5E7EB); FileType.TEXT -> Color(0xFFCBD5E1)
            FileType.DOC -> Color(0xFFF87171); FileType.OTHER -> Color(0xFF94A3B8)
        }
    }
}

@Composable
fun FmIconBox(icon: FmIcon, color: Color, sizeDp: Int, modifier: Modifier = Modifier) {
    Canvas(modifier.size(sizeDp.dp)) { drawFmIcon(icon, color) }
}

fun DrawScope.drawFmIcon(icon: FmIcon, c: Color) {
    val m = minOf(size.width, size.height)
    val st = Stroke(m * 0.075f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(x: Float, y: Float) = Offset(x * m, y * m)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c, p(x1, y1), p(x2, y2), st.width, StrokeCap.Round)
    fun path(fill: Boolean = false, b: Path.() -> Unit) = drawPath(Path().apply(b), c, style = if (fill) Fill else st)
    fun rr(x: Float, y: Float, w: Float, h: Float, r: Float, fill: Boolean = false) =
        drawRoundRect(c, p(x, y), Size(w * m, h * m), CornerRadius(r * m), style = if (fill) Fill else st)
    fun page(corner: Boolean = true) = path {
        moveTo(0.22f * m, 0.08f * m); lineTo(0.6f * m, 0.08f * m); lineTo(0.8f * m, 0.28f * m); lineTo(0.8f * m, 0.92f * m)
        lineTo(0.22f * m, 0.92f * m); close()
        if (corner) { moveTo(0.6f * m, 0.08f * m); lineTo(0.6f * m, 0.28f * m); lineTo(0.8f * m, 0.28f * m) }
    }
    fun folderShape(fill: Boolean) = path(fill) {
        moveTo(0.08f * m, 0.22f * m); lineTo(0.38f * m, 0.22f * m); lineTo(0.46f * m, 0.32f * m); lineTo(0.92f * m, 0.32f * m)
        lineTo(0.92f * m, 0.82f * m); lineTo(0.08f * m, 0.82f * m); close()
    }
    when (icon) {
        FmIcon.FOLDER -> { folderShape(true); drawLine(Color(0x33000000), p(0.08f, 0.4f), p(0.92f, 0.4f), m * 0.04f) }
        FmIcon.FILE -> page()
        FmIcon.VIDEO -> { rr(0.08f, 0.22f, 0.84f, 0.56f, 0.08f); path(true) { moveTo(0.42f * m, 0.36f * m); lineTo(0.64f * m, 0.5f * m); lineTo(0.42f * m, 0.64f * m); close() } }
        FmIcon.AUDIO -> {
            drawCircle(c, m * 0.12f, p(0.3f, 0.74f)); drawCircle(c, m * 0.12f, p(0.72f, 0.66f))
            line(0.42f, 0.74f, 0.42f, 0.2f); line(0.84f, 0.66f, 0.84f, 0.12f); line(0.42f, 0.2f, 0.84f, 0.12f)
        }
        FmIcon.IMAGE -> {
            rr(0.08f, 0.16f, 0.84f, 0.68f, 0.08f); drawCircle(c, m * 0.07f, p(0.32f, 0.36f))
            path(true) { moveTo(0.14f * m, 0.78f * m); lineTo(0.4f * m, 0.5f * m); lineTo(0.56f * m, 0.66f * m); lineTo(0.68f * m, 0.54f * m); lineTo(0.86f * m, 0.78f * m); close() }
        }
        FmIcon.ARCHIVE, FmIcon.ZIP -> {
            page(false); for (i in 0..3) rr(0.46f, 0.12f + i * 0.1f, 0.1f, 0.06f, 0.01f, true)
            rr(0.43f, 0.56f, 0.16f, 0.16f, 0.03f)
        }
        FmIcon.UNZIP -> { page(false); line(0.51f, 0.34f, 0.51f, 0.74f); path { moveTo(0.36f * m, 0.6f * m); lineTo(0.51f * m, 0.76f * m); lineTo(0.66f * m, 0.6f * m) } }
        FmIcon.APK -> {
            drawArc(c, 180f, 180f, true, p(0.2f, 0.2f), Size(0.6f * m, 0.6f * m))
            rr(0.2f, 0.52f, 0.6f, 0.34f, 0.06f, true); line(0.3f, 0.2f, 0.36f, 0.3f); line(0.7f, 0.2f, 0.64f, 0.3f)
        }
        FmIcon.PLAYLIST -> { line(0.12f, 0.26f, 0.62f, 0.26f); line(0.12f, 0.46f, 0.62f, 0.46f); line(0.12f, 0.66f, 0.46f, 0.66f)
            path(true) { moveTo(0.62f * m, 0.56f * m); lineTo(0.9f * m, 0.72f * m); lineTo(0.62f * m, 0.88f * m); close() } }
        FmIcon.SUBTITLE -> { rr(0.08f, 0.2f, 0.84f, 0.6f, 0.08f); line(0.2f, 0.56f, 0.44f, 0.56f); line(0.52f, 0.56f, 0.8f, 0.56f); line(0.2f, 0.68f, 0.6f, 0.68f) }
        FmIcon.TEXT -> { page(); line(0.32f, 0.44f, 0.7f, 0.44f); line(0.32f, 0.58f, 0.7f, 0.58f); line(0.32f, 0.72f, 0.56f, 0.72f) }
        FmIcon.DOC -> { page(); rr(0.32f, 0.42f, 0.38f, 0.3f, 0.03f) }
        FmIcon.DRIVE -> { rr(0.08f, 0.3f, 0.84f, 0.4f, 0.08f); drawCircle(c, m * 0.05f, p(0.76f, 0.5f)); line(0.18f, 0.5f, 0.5f, 0.5f) }
        FmIcon.USB -> {
            rr(0.34f, 0.08f, 0.32f, 0.24f, 0.03f); rr(0.26f, 0.32f, 0.48f, 0.6f, 0.08f)
            rr(0.42f, 0.14f, 0.05f, 0.06f, 0.01f, true); rr(0.53f, 0.14f, 0.05f, 0.06f, 0.01f, true)
        }
        FmIcon.SD -> { path { moveTo(0.36f * m, 0.08f * m); lineTo(0.8f * m, 0.08f * m); lineTo(0.8f * m, 0.92f * m); lineTo(0.2f * m, 0.92f * m); lineTo(0.2f * m, 0.24f * m); close() }
            for (i in 0..2) line(0.42f + i * 0.12f, 0.16f, 0.42f + i * 0.12f, 0.3f) }
        FmIcon.DOWNLOAD -> { line(0.5f, 0.12f, 0.5f, 0.62f); path { moveTo(0.3f * m, 0.44f * m); lineTo(0.5f * m, 0.64f * m); lineTo(0.7f * m, 0.44f * m) }; line(0.16f, 0.86f, 0.84f, 0.86f) }
        FmIcon.LINK -> {
            drawArc(c, 90f, 180f, false, p(0.1f, 0.34f), Size(0.32f * m, 0.32f * m), style = st); line(0.26f, 0.34f, 0.5f, 0.34f); line(0.26f, 0.66f, 0.5f, 0.66f)
            drawArc(c, -90f, 180f, false, p(0.58f, 0.34f), Size(0.32f * m, 0.32f * m), style = st); line(0.5f, 0.34f, 0.74f, 0.34f); line(0.5f, 0.66f, 0.74f, 0.66f)
            line(0.36f, 0.5f, 0.64f, 0.5f)
        }
        FmIcon.LIST -> for (i in 0..2) { drawCircle(c, m * 0.05f, p(0.16f, 0.26f + i * 0.24f)); line(0.32f, 0.26f + i * 0.24f, 0.86f, 0.26f + i * 0.24f) }
        FmIcon.GRID -> for (r in 0..1) for (k in 0..1) rr(0.12f + k * 0.42f, 0.12f + r * 0.42f, 0.34f, 0.34f, 0.06f)
        FmIcon.SORT -> { line(0.3f, 0.16f, 0.3f, 0.84f); path { moveTo(0.14f * m, 0.32f * m); lineTo(0.3f * m, 0.16f * m); lineTo(0.46f * m, 0.32f * m) }
            line(0.7f, 0.16f, 0.7f, 0.84f); path { moveTo(0.54f * m, 0.68f * m); lineTo(0.7f * m, 0.84f * m); lineTo(0.86f * m, 0.68f * m) } }
        FmIcon.SEARCH -> { drawCircle(c, m * 0.26f, p(0.42f, 0.42f), style = st); line(0.62f, 0.62f, 0.86f, 0.86f) }
        FmIcon.PASTE -> { rr(0.18f, 0.16f, 0.64f, 0.76f, 0.06f); rr(0.34f, 0.08f, 0.32f, 0.16f, 0.04f, true); line(0.32f, 0.5f, 0.68f, 0.5f); line(0.32f, 0.66f, 0.58f, 0.66f) }
        FmIcon.NEW_FOLDER -> { folderShape(false); line(0.5f, 0.44f, 0.5f, 0.72f); line(0.36f, 0.58f, 0.64f, 0.58f) }
        FmIcon.COPY -> { rr(0.3f, 0.3f, 0.56f, 0.6f, 0.06f); path { moveTo(0.18f * m, 0.7f * m); lineTo(0.14f * m, 0.7f * m); lineTo(0.14f * m, 0.1f * m); lineTo(0.66f * m, 0.1f * m); lineTo(0.66f * m, 0.18f * m) } }
        FmIcon.CUT -> { drawCircle(c, m * 0.12f, p(0.28f, 0.76f), style = st); drawCircle(c, m * 0.12f, p(0.72f, 0.76f), style = st)
            line(0.36f, 0.66f, 0.74f, 0.1f); line(0.64f, 0.66f, 0.26f, 0.1f) }
        FmIcon.RENAME -> { path { moveTo(0.2f * m, 0.8f * m); lineTo(0.24f * m, 0.62f * m); lineTo(0.66f * m, 0.2f * m); lineTo(0.8f * m, 0.34f * m); lineTo(0.38f * m, 0.76f * m); close() }
            line(0.56f, 0.3f, 0.7f, 0.44f) }
        FmIcon.DELETE -> { line(0.16f, 0.24f, 0.84f, 0.24f); rr(0.4f, 0.1f, 0.2f, 0.14f, 0.03f)
            path { moveTo(0.24f * m, 0.24f * m); lineTo(0.3f * m, 0.9f * m); lineTo(0.7f * m, 0.9f * m); lineTo(0.76f * m, 0.24f * m) }
            line(0.42f, 0.38f, 0.43f, 0.76f); line(0.58f, 0.38f, 0.57f, 0.76f) }
        FmIcon.INFO -> { drawCircle(c, m * 0.4f, p(0.5f, 0.5f), style = st); drawCircle(c, m * 0.05f, p(0.5f, 0.3f)); line(0.5f, 0.44f, 0.5f, 0.72f) }
        FmIcon.SELECT -> { rr(0.12f, 0.12f, 0.76f, 0.76f, 0.14f); path { moveTo(0.3f * m, 0.5f * m); lineTo(0.44f * m, 0.64f * m); lineTo(0.72f * m, 0.34f * m) } }
        FmIcon.CHECK -> path { moveTo(0.18f * m, 0.52f * m); lineTo(0.4f * m, 0.74f * m); lineTo(0.84f * m, 0.28f * m) }
        FmIcon.CLOSE -> { line(0.22f, 0.22f, 0.78f, 0.78f); line(0.78f, 0.22f, 0.22f, 0.78f) }
        FmIcon.OPEN -> { path { moveTo(0.5f * m, 0.16f * m); lineTo(0.16f * m, 0.16f * m); lineTo(0.16f * m, 0.84f * m); lineTo(0.84f * m, 0.84f * m); lineTo(0.84f * m, 0.5f * m) }
            line(0.5f, 0.5f, 0.86f, 0.14f); path { moveTo(0.6f * m, 0.14f * m); lineTo(0.86f * m, 0.14f * m); lineTo(0.86f * m, 0.4f * m) } }
        FmIcon.KEY -> { drawCircle(c, m * 0.18f, p(0.32f, 0.5f), style = st); line(0.5f, 0.5f, 0.88f, 0.5f); line(0.76f, 0.5f, 0.76f, 0.66f); line(0.86f, 0.5f, 0.86f, 0.62f) }
        FmIcon.QR -> {
            rr(0.1f, 0.1f, 0.3f, 0.3f, 0.04f); rr(0.6f, 0.1f, 0.3f, 0.3f, 0.04f); rr(0.1f, 0.6f, 0.3f, 0.3f, 0.04f)
            rr(0.19f, 0.19f, 0.12f, 0.12f, 0.02f, true); rr(0.69f, 0.19f, 0.12f, 0.12f, 0.02f, true); rr(0.19f, 0.69f, 0.12f, 0.12f, 0.02f, true)
            rr(0.6f, 0.6f, 0.12f, 0.12f, 0.02f, true); rr(0.78f, 0.78f, 0.12f, 0.12f, 0.02f, true); rr(0.78f, 0.6f, 0.12f, 0.12f, 0.02f, true)
        }
        FmIcon.UP -> { line(0.5f, 0.84f, 0.5f, 0.2f); path { moveTo(0.24f * m, 0.44f * m); lineTo(0.5f * m, 0.18f * m); lineTo(0.76f * m, 0.44f * m) } }
    }
}
