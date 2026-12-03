package pl.iptv.tv.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView

/**
 * Minimalistyczne ikony odtwarzaczy (STube w stylu YouTube na TV, Stremio w stylu jego odtwarzacza): cienkie, zaokrąglone linie
 * rysowane na płótnie – ostre w każdym rozmiarze, bez emoji (różnie wyglądających na różnych TV) i bez bitmap.
 * Kolor z [ColorStateList] (stan widoku) – na zaznaczonej kapsule ikona ciemna, na zwykłej biała.
 */
class PlayerIcon(private val kind: String, private val tint: ColorStateList = ColorStateList.valueOf(Color.WHITE)) : Drawable() {
    companion object {
        const val SPEED = "speed"; const val QUALITY = "quality"; const val AUDIO = "audio"; const val CC = "cc"; const val EQ = "eq"
        const val CHAPTERS = "chapters"; const val QUEUE = "queue"; const val PIP = "pip"; const val AUTOPLAY = "autoplay"; const val NEXT = "next"
        const val DELAY = "delay"; const val STYLE = "style"; const val ASPECT = "aspect"; const val INFO = "info"; const val RELATED = "related"
        // (7.5) sterowanie odtwarzaczem Stremio (dolny pasek) i tryb samego dźwięku STube
        const val PLAY = "play"; const val PAUSE = "pause"; const val PREV = "prev"; const val REW = "rew"; const val FWD = "fwd"; const val AUDIO_ONLY = "audio_only"
        // (7.9) widok muzyczny STube: losowo, powtarzanie, tekst piosenki, teledysk
        const val SHUFFLE = "shuffle"; const val REPEAT = "repeat"; const val REPEAT_ONE = "repeat_one"; const val LYRICS = "lyrics"; const val VIDEO = "video"; const val MUSIC = "music"; const val STOP = "stop"
        // (7.10) pasek ikon STube
        const val SEARCH = "search"; const val HOME = "home"; const val PHONE = "phone"; const val REFRESH = "refresh"; const val CLOSE = "close"; const val USER = "user"
        // (7.11) kategorie STube na pasku bocznym
        const val PLUG = "plug"; const val CINEMA = "cinema"; const val CHECK = "check"; const val STAR = "star"; const val TVSET = "tvset"; const val FILM = "film"; const val EYE = "eye"; const val PLUS = "plus"; const val EDIT = "edit"
        const val NEWS = "news"; const val TRENDING = "trending"; const val SPORT = "sport"; const val KIDS = "kids"; const val HEADLINES = "headlines"; const val GAMES = "games"
        // (7.17) wyszukiwanie głosowe
        const val MIC = "mic"
        /** (7.35) Zębatka – „Ustawienia Stremio” w pasku Stremio i w menedżerze wtyczek. */
        const val SETTINGS = "settings"
        // (7.20) „Do obejrzenia” (odpowiedniki BookmarkAdd / BookmarkAdded)
        const val BOOKMARK_ADD = "bookmark_add"; const val BOOKMARK_ADDED = "bookmark_added"
        // (7.22) odtwarzacz w pionie: obrót do pełnego ekranu (poziomo)
        const val ROTATE = "rotate"
        // (7.25) przesyłanie na urządzenia w pobliżu (Cast); CAST_ON – trwa przesyłanie
        const val CAST = "cast"; const val CAST_ON = "cast_on"
        // (v2) STube – tryb muzyczny w pionie: wstecz, udostępnij, wyciszenie
        const val BACK = "back"; const val SHARE = "share"; const val MUTE = "mute"
        // (Po 7.40) pulpit Start – menu aplikacji i sekcji: strzałki przesuwania, kosz, przypięcie, siatka, suwaki
        const val UP = "up"; const val DOWN = "down"; const val LEFT = "left"; const val RIGHT = "right"; const val TRASH = "trash"
        const val PIN = "pin"; const val UNPIN = "unpin"; const val GRID = "grid"; const val TUNE = "tune"; const val POWER = "power"; const val SLEEP = "sleep"
        // (Po 7.40) wygaszacz STube z equalizerem: ekran ze słupkami
        const val SAVER = "saver"
        val ALL = listOf(SPEED, QUALITY, AUDIO, CC, EQ, CHAPTERS, QUEUE, PIP, AUTOPLAY, NEXT, DELAY, STYLE, ASPECT, INFO, RELATED,
            PLAY, PAUSE, PREV, REW, FWD, AUDIO_ONLY, SHUFFLE, REPEAT, REPEAT_ONE, LYRICS, VIDEO, MUSIC, STOP, SEARCH, HOME, PHONE, REFRESH, CLOSE, USER, NEWS, TRENDING, SPORT, KIDS, HEADLINES, GAMES, PLUG, CINEMA, CHECK, STAR, TVSET, FILM, EYE, PLUS, EDIT, MIC, BOOKMARK_ADD, BOOKMARK_ADDED, ROTATE, CAST, CAST_ON, BACK, SHARE, MUTE, SETTINGS,
            UP, DOWN, LEFT, RIGHT, TRASH, PIN, UNPIN, GRID, TUNE, POWER, SLEEP, SAVER)
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path(); private val r = RectF()
    private var color = tint.defaultColor

    override fun isStateful() = tint.isStateful
    override fun onStateChange(state: IntArray): Boolean {
        val c = tint.getColorForState(state, tint.defaultColor)
        if (c == color) return false
        color = c; return true
    }
    override fun getIntrinsicWidth() = Ui.dp(22)
    override fun getIntrinsicHeight() = Ui.dp(22)

    override fun draw(c: Canvas) {
        val b = bounds; val s = minOf(b.width(), b.height()).toFloat()
        val ox = b.left + (b.width() - s) / 2; val oy = b.top + (b.height() - s) / 2
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s
        p.color = color; f.color = color; p.strokeWidth = s * 0.085f
        fun line(a: Float, b2: Float, cc: Float, d: Float) = c.drawLine(x(a), y(b2), x(cc), y(d), p)
        fun rect(l: Float, t: Float, rr: Float, bb: Float, rad: Float) { r.set(x(l), y(t), x(rr), y(bb)); c.drawRoundRect(r, rad * s, rad * s, p) }
        fun tri(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float) {
            path.reset(); path.moveTo(x(ax), y(ay)); path.lineTo(x(bx), y(by)); path.lineTo(x(cx), y(cy)); path.close(); c.drawPath(path, f)
        }
        when (kind) {
            SPEED -> { r.set(x(0.1f), y(0.18f), x(0.9f), y(0.98f)); c.drawArc(r, 160f, 220f, false, p); line(0.5f, 0.58f, 0.7f, 0.36f); c.drawCircle(x(0.5f), y(0.58f), s * 0.06f, f) }
            QUALITY -> { rect(0.08f, 0.22f, 0.92f, 0.78f, 0.1f); f.textSize = s * 0.34f; f.isFakeBoldText = true; f.textAlign = Paint.Align.CENTER
                c.drawText("HD", x(0.5f), y(0.62f), f) }
            AUDIO -> { path.reset(); path.moveTo(x(0.12f), y(0.38f)); path.lineTo(x(0.3f), y(0.38f)); path.lineTo(x(0.5f), y(0.18f)); path.lineTo(x(0.5f), y(0.82f))
                path.lineTo(x(0.3f), y(0.62f)); path.lineTo(x(0.12f), y(0.62f)); path.close(); c.drawPath(path, p)
                r.set(x(0.5f), y(0.3f), x(0.78f), y(0.7f)); c.drawArc(r, -60f, 120f, false, p); r.set(x(0.5f), y(0.16f), x(0.94f), y(0.84f)); c.drawArc(r, -55f, 110f, false, p) }
            CC -> { rect(0.08f, 0.2f, 0.92f, 0.8f, 0.12f); f.textSize = s * 0.32f; f.isFakeBoldText = true; f.textAlign = Paint.Align.CENTER; c.drawText("CC", x(0.5f), y(0.61f), f) }
            EQ -> { for ((i, k) in listOf(0.35f, 0.65f, 0.45f).withIndex()) { val xx = 0.22f + i * 0.28f; line(xx, 0.14f, xx, 0.86f); c.drawCircle(x(xx), y(k), s * 0.09f, f) } }
            CHAPTERS -> { for (i in 0..2) { line(0.32f, 0.26f + i * 0.24f, 0.88f, 0.26f + i * 0.24f); c.drawCircle(x(0.15f), y(0.26f + i * 0.24f), s * 0.05f, f) } }
            QUEUE, RELATED -> { line(0.1f, 0.24f, 0.62f, 0.24f); line(0.1f, 0.5f, 0.62f, 0.5f); line(0.1f, 0.76f, 0.46f, 0.76f); tri(0.62f, 0.6f, 0.62f, 0.92f, 0.92f, 0.76f) }
            PIP -> { rect(0.06f, 0.16f, 0.94f, 0.84f, 0.08f); r.set(x(0.5f), y(0.5f), x(0.84f), y(0.74f)); c.drawRect(r, f) }
            AUTOPLAY -> { r.set(x(0.1f), y(0.1f), x(0.9f), y(0.9f)); c.drawArc(r, -60f, 300f, false, p); tri(0.62f, 0.02f, 0.62f, 0.3f, 0.86f, 0.16f); tri(0.4f, 0.32f, 0.4f, 0.68f, 0.68f, 0.5f) }
            NEXT -> { tri(0.12f, 0.18f, 0.12f, 0.82f, 0.62f, 0.5f); line(0.8f, 0.2f, 0.8f, 0.8f) }
            DELAY -> { c.drawCircle(x(0.5f), y(0.54f), s * 0.38f, p); line(0.5f, 0.54f, 0.5f, 0.32f); line(0.5f, 0.54f, 0.66f, 0.62f); line(0.4f, 0.06f, 0.6f, 0.06f) }
            STYLE -> { f.textSize = s * 0.62f; f.isFakeBoldText = false; f.textAlign = Paint.Align.CENTER; c.drawText("Aa", x(0.5f), y(0.74f), f) }
            BACK -> { line(0.64f, 0.16f, 0.32f, 0.5f); line(0.32f, 0.5f, 0.64f, 0.84f) }
            UP -> { line(0.5f, 0.84f, 0.5f, 0.18f); line(0.22f, 0.46f, 0.5f, 0.18f); line(0.78f, 0.46f, 0.5f, 0.18f) }
            DOWN -> { line(0.5f, 0.16f, 0.5f, 0.82f); line(0.22f, 0.54f, 0.5f, 0.82f); line(0.78f, 0.54f, 0.5f, 0.82f) }
            LEFT -> { line(0.84f, 0.5f, 0.18f, 0.5f); line(0.46f, 0.22f, 0.18f, 0.5f); line(0.46f, 0.78f, 0.18f, 0.5f) }
            RIGHT -> { line(0.16f, 0.5f, 0.82f, 0.5f); line(0.54f, 0.22f, 0.82f, 0.5f); line(0.54f, 0.78f, 0.82f, 0.5f) }
            TRASH -> { line(0.16f, 0.26f, 0.84f, 0.26f); line(0.4f, 0.14f, 0.6f, 0.14f); line(0.26f, 0.26f, 0.32f, 0.86f); line(0.74f, 0.26f, 0.68f, 0.86f)
                line(0.32f, 0.86f, 0.68f, 0.86f); line(0.42f, 0.42f, 0.44f, 0.7f); line(0.58f, 0.42f, 0.56f, 0.7f) }
            PIN, UNPIN -> { path.reset(); path.moveTo(x(0.34f), y(0.12f)); path.lineTo(x(0.66f), y(0.12f)); path.lineTo(x(0.62f), y(0.44f)); path.lineTo(x(0.78f), y(0.6f))
                path.lineTo(x(0.22f), y(0.6f)); path.lineTo(x(0.38f), y(0.44f)); path.close(); c.drawPath(path, p); line(0.5f, 0.6f, 0.5f, 0.9f)
                if (kind == UNPIN) line(0.14f, 0.14f, 0.86f, 0.86f) }
            POWER -> { r.set(x(0.16f), y(0.2f), x(0.84f), y(0.88f)); c.drawArc(r, -55f, 290f, false, p); line(0.5f, 0.1f, 0.5f, 0.48f) }
            SLEEP -> { path.reset(); r.set(x(0.14f), y(0.14f), x(0.86f), y(0.86f)); path.addArc(r, 50f, 260f)
                r.set(x(0.38f), y(0.02f), x(0.98f), y(0.62f)); path.arcTo(r, 196f, -212f, false); c.drawPath(path, p) }
            SAVER -> { rect(0.1f, 0.14f, 0.9f, 0.74f, 0.06f); line(0.34f, 0.9f, 0.66f, 0.9f)
                line(0.3f, 0.6f, 0.3f, 0.46f); line(0.43f, 0.6f, 0.43f, 0.3f); line(0.57f, 0.6f, 0.57f, 0.4f); line(0.7f, 0.6f, 0.7f, 0.34f) }
            GRID -> { rect(0.14f, 0.14f, 0.44f, 0.44f, 0.05f); rect(0.56f, 0.14f, 0.86f, 0.44f, 0.05f); rect(0.14f, 0.56f, 0.44f, 0.86f, 0.05f); rect(0.56f, 0.56f, 0.86f, 0.86f, 0.05f) }
            TUNE -> { for (i in 0..2) { val yy = 0.24f + i * 0.26f; line(0.12f, yy, 0.88f, yy); c.drawCircle(x(if (i == 1) 0.34f else 0.64f), y(yy), s * 0.085f, f) } }
            SHARE -> { c.drawCircle(x(0.74f), y(0.2f), s * 0.11f, f); c.drawCircle(x(0.26f), y(0.5f), s * 0.11f, f); c.drawCircle(x(0.74f), y(0.8f), s * 0.11f, f)
                line(0.26f, 0.5f, 0.74f, 0.2f); line(0.26f, 0.5f, 0.74f, 0.8f) }
            MUTE -> { tri(0.08f, 0.38f, 0.56f, 0.12f, 0.56f, 0.88f); tri(0.08f, 0.62f, 0.08f, 0.38f, 0.56f, 0.88f); line(0.7f, 0.36f, 0.94f, 0.64f); line(0.94f, 0.36f, 0.7f, 0.64f) }
            CAST, CAST_ON -> { line(0.1f, 0.34f, 0.1f, 0.22f); line(0.1f, 0.22f, 0.9f, 0.22f); line(0.9f, 0.22f, 0.9f, 0.8f); line(0.9f, 0.8f, 0.6f, 0.8f)
                r.set(x(0.1f) - s * 0.2f, y(0.84f) - s * 0.2f, x(0.1f) + s * 0.2f, y(0.84f) + s * 0.2f); c.drawArc(r, 270f, 90f, false, p)
                r.set(x(0.1f) - s * 0.38f, y(0.84f) - s * 0.38f, x(0.1f) + s * 0.38f, y(0.84f) + s * 0.38f); c.drawArc(r, 270f, 90f, false, p)
                c.drawCircle(x(0.12f), y(0.82f), s * 0.05f, f)
                if (kind == CAST_ON) { r.set(x(0.5f), y(0.34f), x(0.8f), y(0.68f)); c.drawRect(r, f) } }
            ROTATE -> { rect(0.3f, 0.08f, 0.7f, 0.66f, 0.08f); r.set(x(0.12f), y(0.38f), x(0.92f), y(0.96f)); c.drawArc(r, 200f, -160f, false, p); tri(0.06f, 0.6f, 0.26f, 0.62f, 0.12f, 0.78f) }
            ASPECT -> { rect(0.06f, 0.2f, 0.94f, 0.8f, 0.08f); line(0.2f, 0.36f, 0.2f, 0.5f); line(0.2f, 0.36f, 0.34f, 0.36f); line(0.8f, 0.64f, 0.8f, 0.5f); line(0.8f, 0.64f, 0.66f, 0.64f) }
            INFO -> { c.drawCircle(x(0.5f), y(0.5f), s * 0.4f, p); line(0.5f, 0.46f, 0.5f, 0.72f); c.drawCircle(x(0.5f), y(0.3f), s * 0.055f, f) }
            PLAY -> tri(0.3f, 0.14f, 0.3f, 0.86f, 0.9f, 0.5f)   // środek ciężkości trójkąta w środku ikony (dawniej optycznie przesunięty w lewo)
            PAUSE -> { r.set(x(0.22f), y(0.16f), x(0.42f), y(0.84f)); c.drawRoundRect(r, s * 0.04f, s * 0.04f, f); r.set(x(0.58f), y(0.16f), x(0.78f), y(0.84f)); c.drawRoundRect(r, s * 0.04f, s * 0.04f, f) }
            PREV -> { tri(0.88f, 0.18f, 0.88f, 0.82f, 0.38f, 0.5f); line(0.2f, 0.2f, 0.2f, 0.8f) }
            REW -> { tri(0.52f, 0.2f, 0.52f, 0.8f, 0.1f, 0.5f); tri(0.92f, 0.2f, 0.92f, 0.8f, 0.5f, 0.5f) }
            FWD -> { tri(0.08f, 0.2f, 0.08f, 0.8f, 0.5f, 0.5f); tri(0.48f, 0.2f, 0.48f, 0.8f, 0.9f, 0.5f) }
            AUDIO_ONLY -> { r.set(x(0.14f), y(0.14f), x(0.86f), y(0.86f)); c.drawArc(r, 180f, 180f, false, p); rect(0.1f, 0.5f, 0.3f, 0.86f, 0.06f); rect(0.7f, 0.5f, 0.9f, 0.86f, 0.06f) }
            SHUFFLE -> { line(0.08f, 0.28f, 0.34f, 0.28f); line(0.34f, 0.28f, 0.62f, 0.72f); line(0.62f, 0.72f, 0.78f, 0.72f); line(0.08f, 0.72f, 0.34f, 0.72f); line(0.34f, 0.72f, 0.62f, 0.28f); line(0.62f, 0.28f, 0.78f, 0.28f)
                tri(0.78f, 0.14f, 0.78f, 0.42f, 0.95f, 0.28f); tri(0.78f, 0.58f, 0.78f, 0.86f, 0.95f, 0.72f) }
            REPEAT, REPEAT_ONE -> { rect(0.1f, 0.26f, 0.9f, 0.74f, 0.2f); tri(0.62f, 0.1f, 0.62f, 0.42f, 0.84f, 0.26f); tri(0.38f, 0.58f, 0.38f, 0.9f, 0.16f, 0.74f)
                if (kind == REPEAT_ONE) { f.textSize = s * 0.34f; f.isFakeBoldText = true; f.textAlign = Paint.Align.CENTER; c.drawText("1", x(0.5f), y(0.62f), f) } }
            LYRICS -> { line(0.1f, 0.2f, 0.9f, 0.2f); line(0.1f, 0.42f, 0.9f, 0.42f); line(0.1f, 0.64f, 0.66f, 0.64f); line(0.1f, 0.86f, 0.48f, 0.86f) }
            VIDEO -> { rect(0.06f, 0.2f, 0.94f, 0.8f, 0.1f); tri(0.42f, 0.34f, 0.42f, 0.66f, 0.7f, 0.5f) }
            SEARCH -> { c.drawCircle(x(0.42f), y(0.42f), s * 0.28f, p); line(0.63f, 0.63f, 0.9f, 0.9f) }
            MIC -> { rect(0.36f, 0.06f, 0.64f, 0.58f, 0.14f); r.set(x(0.22f), y(0.26f), x(0.78f), y(0.72f)); c.drawArc(r, 0f, 180f, false, p); line(0.5f, 0.72f, 0.5f, 0.9f); line(0.34f, 0.9f, 0.66f, 0.9f) }
            HOME -> { line(0.08f, 0.5f, 0.5f, 0.12f); line(0.5f, 0.12f, 0.92f, 0.5f); line(0.2f, 0.42f, 0.2f, 0.88f); line(0.8f, 0.42f, 0.8f, 0.88f); line(0.2f, 0.88f, 0.8f, 0.88f); line(0.42f, 0.88f, 0.42f, 0.62f); line(0.42f, 0.62f, 0.58f, 0.62f); line(0.58f, 0.62f, 0.58f, 0.88f) }
            PHONE -> { rect(0.28f, 0.06f, 0.72f, 0.94f, 0.1f); line(0.44f, 0.82f, 0.56f, 0.82f) }
            REFRESH -> { r.set(x(0.14f), y(0.14f), x(0.86f), y(0.86f)); c.drawArc(r, 40f, 290f, false, p); tri(0.78f, 0.04f, 0.78f, 0.36f, 0.5f, 0.2f) }
            CLOSE -> { line(0.2f, 0.2f, 0.8f, 0.8f); line(0.8f, 0.2f, 0.2f, 0.8f) }
            USER -> { c.drawCircle(x(0.5f), y(0.33f), s * 0.18f, p); r.set(x(0.16f), y(0.58f), x(0.84f), y(1.2f)); c.drawArc(r, 180f, 180f, false, p) }
            STOP -> { r.set(x(0.2f), y(0.2f), x(0.8f), y(0.8f)); c.drawRoundRect(r, s * 0.08f, s * 0.08f, f) }
            MUSIC -> { line(0.38f, 0.2f, 0.38f, 0.72f); line(0.38f, 0.2f, 0.84f, 0.1f); line(0.84f, 0.1f, 0.84f, 0.6f); c.drawCircle(x(0.28f), y(0.76f), s * 0.12f, f); c.drawCircle(x(0.74f), y(0.66f), s * 0.12f, f) }
            NEWS -> { rect(0.16f, 0.2f, 0.84f, 0.8f, 0.08f); line(0.3f, 0.4f, 0.7f, 0.4f); line(0.3f, 0.54f, 0.7f, 0.54f); line(0.3f, 0.68f, 0.52f, 0.68f) }
            TRENDING -> { line(0.12f, 0.72f, 0.38f, 0.46f); line(0.38f, 0.46f, 0.55f, 0.62f); line(0.55f, 0.62f, 0.86f, 0.28f); line(0.62f, 0.28f, 0.86f, 0.28f); line(0.86f, 0.28f, 0.86f, 0.52f) }
            SPORT -> {
                c.drawCircle(x(0.5f), y(0.5f), s * 0.36f, p)
                path.reset()
                for (i in 0 until 5) { val a = Math.toRadians(-90.0 + i * 72.0); val px = x(0.5f) + Math.cos(a).toFloat() * s * 0.12f; val py = y(0.5f) + Math.sin(a).toFloat() * s * 0.12f
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    c.drawLine(px, py, x(0.5f) + Math.cos(a).toFloat() * s * 0.36f, y(0.5f) + Math.sin(a).toFloat() * s * 0.36f, p) }
                path.close(); c.drawPath(path, p)
            }
            KIDS -> { c.drawCircle(x(0.5f), y(0.5f), s * 0.36f, p); c.drawCircle(x(0.38f), y(0.42f), s * 0.05f, f); c.drawCircle(x(0.62f), y(0.42f), s * 0.05f, f); r.set(x(0.3f), y(0.34f), x(0.7f), y(0.7f)); c.drawArc(r, 25f, 130f, false, p) }
            HEADLINES -> { rect(0.12f, 0.3f, 0.88f, 0.74f, 0.08f); line(0.36f, 0.14f, 0.5f, 0.3f); line(0.64f, 0.14f, 0.5f, 0.3f); line(0.34f, 0.86f, 0.66f, 0.86f) }
            GAMES -> { rect(0.08f, 0.32f, 0.92f, 0.72f, 0.2f); line(0.26f, 0.52f, 0.44f, 0.52f); line(0.35f, 0.43f, 0.35f, 0.61f); c.drawCircle(x(0.62f), y(0.47f), s * 0.05f, f); c.drawCircle(x(0.74f), y(0.57f), s * 0.05f, f) }
            PLUG -> { rect(0.2f, 0.34f, 0.8f, 0.74f, 0.1f); line(0.38f, 0.12f, 0.38f, 0.34f); line(0.62f, 0.12f, 0.62f, 0.34f); line(0.5f, 0.74f, 0.5f, 0.9f) }
            CINEMA -> { rect(0.1f, 0.38f, 0.9f, 0.86f, 0.06f); rect(0.1f, 0.16f, 0.9f, 0.38f, 0.04f); line(0.3f, 0.16f, 0.22f, 0.38f); line(0.52f, 0.16f, 0.44f, 0.38f); line(0.74f, 0.16f, 0.66f, 0.38f) }
            CHECK -> { line(0.16f, 0.54f, 0.4f, 0.76f); line(0.4f, 0.76f, 0.86f, 0.26f) }
            STAR -> { path.reset(); for (i in 0 until 10) { val a = Math.toRadians(-90.0 + i * 36.0); val rr = if (i % 2 == 0) 0.42f else 0.18f; val px = x(0.5f) + Math.cos(a).toFloat() * s * rr; val py = y(0.54f) + Math.sin(a).toFloat() * s * rr; if (i == 0) path.moveTo(px, py) else path.lineTo(px, py) }; path.close(); c.drawPath(path, p) }
            TVSET -> { rect(0.08f, 0.26f, 0.92f, 0.78f, 0.08f); line(0.34f, 0.9f, 0.66f, 0.9f); line(0.36f, 0.1f, 0.5f, 0.26f); line(0.64f, 0.1f, 0.5f, 0.26f) }
            FILM -> { rect(0.16f, 0.1f, 0.84f, 0.9f, 0.06f); line(0.34f, 0.1f, 0.34f, 0.9f); line(0.66f, 0.1f, 0.66f, 0.9f); line(0.16f, 0.34f, 0.34f, 0.34f); line(0.16f, 0.5f, 0.34f, 0.5f); line(0.16f, 0.66f, 0.34f, 0.66f); line(0.66f, 0.34f, 0.84f, 0.34f); line(0.66f, 0.5f, 0.84f, 0.5f); line(0.66f, 0.66f, 0.84f, 0.66f) }
            SETTINGS -> { c.drawCircle(x(0.5f), y(0.5f), s * 0.14f, p); c.drawCircle(x(0.5f), y(0.5f), s * 0.3f, p)
                for (i in 0 until 8) { val an = Math.toRadians(i * 45.0); val cx = Math.cos(an).toFloat(); val sy = Math.sin(an).toFloat()
                    line(0.5f + cx * 0.3f, 0.5f + sy * 0.3f, 0.5f + cx * 0.44f, 0.5f + sy * 0.44f) } }
            EYE -> { r.set(x(0.06f), y(0.26f), x(0.94f), y(0.74f)); c.drawOval(r, p); c.drawCircle(x(0.5f), y(0.5f), s * 0.12f, f) }
            PLUS -> { line(0.5f, 0.18f, 0.5f, 0.82f); line(0.18f, 0.5f, 0.82f, 0.5f) }
            // zakładka (wstążka z wcięciem u dołu): pusta z „+” / wypełniona z „✓”
            BOOKMARK_ADD, BOOKMARK_ADDED -> {
                path.reset(); path.moveTo(x(0.24f), y(0.1f)); path.lineTo(x(0.76f), y(0.1f)); path.lineTo(x(0.76f), y(0.92f)); path.lineTo(x(0.5f), y(0.72f)); path.lineTo(x(0.24f), y(0.92f)); path.close()
                if (kind == BOOKMARK_ADDED) {
                    c.drawPath(path, f)
                    val k = android.graphics.Paint(p).apply { color = if (androidx.core.graphics.ColorUtils.calculateLuminance(this@PlayerIcon.color) > 0.6) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
                    c.drawLine(x(0.36f), y(0.42f), x(0.47f), y(0.53f), k); c.drawLine(x(0.47f), y(0.53f), x(0.66f), y(0.32f), k)
                } else { c.drawPath(path, p); line(0.5f, 0.26f, 0.5f, 0.54f); line(0.36f, 0.4f, 0.64f, 0.4f) }
            }
            EDIT -> { line(0.2f, 0.78f, 0.3f, 0.5f); line(0.3f, 0.5f, 0.68f, 0.12f); line(0.68f, 0.12f, 0.88f, 0.32f); line(0.88f, 0.32f, 0.5f, 0.7f); line(0.5f, 0.7f, 0.2f, 0.78f); line(0.12f, 0.92f, 0.88f, 0.92f) }
            else -> c.drawCircle(x(0.5f), y(0.5f), s * 0.3f, p)
        }
    }

    override fun setAlpha(a: Int) { p.alpha = a; f.alpha = a }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf; f.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Kapsuły przycisków w nakładkach odtwarzaczy: półprzezroczyste, zaznaczona – biała z ciemną ikoną i tekstem (jak YouTube na TV). */
object PlayerChrome {
    val INK = Color.parseColor("#0F0F0F")
    /** Czerwień paska postępu (styl YouTube). */
    val YT_RED = Color.parseColor("#FF0033")
    /** Fiolet Stremio (pasek postępu, akcent). */
    val STREMIO = Color.parseColor("#7B5BF5")

    fun colors() = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
        intArrayOf(if (ModernV2.active) Color.WHITE else INK, if (ModernV2.active) Color.WHITE else INK, Color.WHITE))   // (v2) biały tekst na tincie fokusu

    fun pillBg(): Drawable = if (ModernV2.active) glassPill() else StateListDrawable().apply {
        val rad = Ui.dp(24).toFloat()
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { cornerRadius = rad; setColor(Color.WHITE) })
        addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { cornerRadius = rad; setColor(Color.WHITE) })
        addState(intArrayOf(), GradientDrawable().apply { cornerRadius = rad; setColor(0x33FFFFFF) })
        setEnterFadeDuration(90); setExitFadeDuration(90)
    }

    /**
     * (v2) Nowoczesny v2: pigułki odtwarzaczy STube / Stremio (prędkość, jakość, dźwięk, następne, autoodtwarzanie, okno, tylko
     * dźwięk…) – spoczynek szkło z krawędzią, fokus biały z wyraźną niebieską ramką (tekst ciemny – [colors]).
     */
    private fun glassPill(): Drawable = StateListDrawable().apply {
        val G = pl.iptv.tv.ui.theme.ObsidianGlass
        val rad = Ui.dp(24).toFloat()
        addState(intArrayOf(android.R.attr.state_focused), G.focus(24, pl.iptv.tv.ui.DevicePerformanceProfile.uiLow))   // tint + błękitna ramka + poświata
        addState(intArrayOf(android.R.attr.state_pressed), G.focus(24, true))
        addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply { cornerRadius = rad; setColor(G.withAlpha(G.ACCENT, 0x55)); setStroke(Ui.dp(1), G.FOCUS_RING) })
        addState(intArrayOf(), GradientDrawable().apply { cornerRadius = rad; setColor(G.withAlpha(G.SURFACE_TOP, pl.iptv.tv.ui.theme.ObsidianGlass.Opacity.current().surfaceAlpha)); setStroke(Ui.dp(1), G.BORDER) })
        val ms = if (Ui.anim == 0) 0 else 90
        setEnterFadeDuration(ms); setExitFadeDuration(ms)
    }

    /**
     * Przycisk-kapsuła z ikoną i podpisem. Zaznaczony – lekko powiększony (animacja w warstwie, bez nowego układu).
     * [label] puste – sama okrągła ikona.
     */
    fun button(c: Context, icon: String, label: String, onClick: () -> Unit): TextView = TextView(c).apply {
        text = label; textSize = 15f; isFocusable = true; isClickable = true; maxLines = 1; gravity = Gravity.CENTER_VERTICAL
        setTextColor(colors()); typeface = Ui.typeface(android.graphics.Typeface.BOLD)
        background = pillBg()
        val d = PlayerIcon(icon, colors()).apply { setBounds(0, 0, Ui.dp(20), Ui.dp(20)) }
        setCompoundDrawables(d, null, null, null); compoundDrawablePadding = if (label.isEmpty()) 0 else Ui.dp(9)
        setPadding(Ui.dp(if (label.isEmpty()) 12 else 16), Ui.dp(9), Ui.dp(if (label.isEmpty()) 12 else 18), Ui.dp(9))
        tag = "keepcolor nozoom"
        setOnClickListener { onClick() }
        // (v2) bez powiększenia – powiększona pigułka była przycinana przez przewijany rząd panelu
        setOnFocusChangeListener { v, has -> if (!ModernV2.active) Ui.focusZoom(v, has, 1.06f) }
    }

    /**
     * (7.4) Okrągła ikona, która po zaznaczeniu wysuwa swój podpis (np. „Napisy”), a po przejściu na inną ikonę go chowa –
     * zawsze widać nazwę tylko zaznaczonej funkcji. Płynna zmiana szerokości: [LayoutTransition] rodzica ([expandingRow]).
     */
    fun expandingButton(c: Context, icon: String, label: String, onClick: () -> Unit): TextView = button(c, icon, "", onClick).apply {
        contentDescription = label
        val base = onFocusChangeListener
        setOnFocusChangeListener { v, has ->
            base?.onFocusChange(v, has)
            text = if (has) (contentDescription?.toString() ?: label) else ""      // podpis z opisu – zmienny (np. ⏯ Pauza / Odtwórz)
            compoundDrawablePadding = if (has) Ui.dp(9) else 0
            setPadding(Ui.dp(if (has) 16 else 12), Ui.dp(9), Ui.dp(if (has) 18 else 12), Ui.dp(9))
        }
    }

    /** Rząd na [expandingButton]: animowana zmiana szerokości przycisków (wysuwanie / chowanie podpisu). */
    fun expandingRow(row: android.view.ViewGroup) {
        row.layoutTransition = android.animation.LayoutTransition().apply {
            enableTransitionType(android.animation.LayoutTransition.CHANGING)
            setDuration(android.animation.LayoutTransition.CHANGING, 160)
        }
    }

    /** Kolory paska postępu PlayerView (DefaultTimeBar) i krok przewijania pilotem na pasku. */
    /** (7.40) Kolor rysowanych ikon na plakietkach odtwarzaczy: Nowoczesny v2 – błękit ramki fokusu, inne motywy – akcent motywu. */
    fun overlayTint(): Int = if (ModernV2.active) pl.iptv.tv.ui.theme.ObsidianGlass.FOCUS_RING else (Ui.accent or 0xFF000000.toInt())

    /**
     * (7.40) Rysowana ikona ([PlayerIcon]) przed tekstem plakietki – zamiast kolorowych emoji systemu (⏪ ⏩ ⏭), które nie pasowały do
     * żadnego motywu; [icon] null – bez ikony.
     */
    fun badgeIcon(tv: TextView, icon: String?, sizeDp: Int = 18) {
        if (icon == null) { tv.setCompoundDrawables(null, null, null, null); tv.compoundDrawablePadding = 0; return }
        tv.setCompoundDrawables(PlayerIcon(icon, android.content.res.ColorStateList.valueOf(overlayTint())).apply { setBounds(0, 0, Ui.dp(sizeDp), Ui.dp(sizeDp)) }, null, null, null)
        tv.compoundDrawablePadding = Ui.dp(8)
    }

    fun styleTimeBar(root: View, played: Int, stepMs: Long = 10_000) {
        (root.findViewById<View>(androidx.media3.ui.R.id.exo_progress) as? androidx.media3.ui.DefaultTimeBar)?.apply {
            setPlayedColor(played); setScrubberColor(played); setBufferedColor(0x66FFFFFF); setUnplayedColor(0x33FFFFFF)
            setKeyTimeIncrement(stepMs)
        }
    }
}
