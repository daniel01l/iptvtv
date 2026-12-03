package pl.iptv.tv.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.LruCache
import pl.iptv.tv.R
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.ui.ModernV2
import pl.iptv.tv.ui.PlayerIcon

/**
 * (Po 7.40) Zdjęcia profilu (awatary) – wybierane w panelu „Profil i opcje”, widoczne na pulpicie (górny pasek v2, pasek boczny
 * Nowoczesnego), w nagłówku panelu i w belce modułów v2.
 *
 * Trzy rodzaje, wszystkie rysowane w kole:
 * - [PHOTO] – ilustracje (`res/drawable-nodpi/avatar_*.jpg`, 224 px; neonowy styl pasujący do Nowoczesnego v2),
 * - [SILHOUETTE] – sylwetka na gradiencie (kolory „Obsidian Glass”),
 * - [GLYPH] – płaskie koło w kolorze palety Nowoczesnego (v1) z białym znakiem ([PlayerIcon]) – rysowane wektorowo, ostre
 *   w każdym rozmiarze.
 *
 * Bez zapisanego wyboru awatar domyślny zależy od motywu ([defaultId]). Obrazy dekodowane raz ([bitmap], pamięć [cache]),
 * [preload] wczytuje je w tle przed otwarciem okna wyboru.
 */
object Avatars {
    const val PHOTO = 0; const val SILHOUETTE = 1; const val GLYPH = 2

    class Avatar(val id: String, val label: String, val kind: Int, val res: Int = 0, val top: Int = 0, val bottom: Int = 0, val glyph: String = "")

    private fun photo(id: String, label: String, res: Int) = Avatar("p:$id", label, PHOTO, res)
    private fun sil(id: String, label: String, top: Long, bottom: Long) = Avatar("s:$id", label, SILHOUETTE, top = top.toInt(), bottom = bottom.toInt())
    private fun glyph(id: String, label: String, icon: String, color: Long) = Avatar("m:$id", label, GLYPH, top = color.toInt(), bottom = shade(color.toInt()), glyph = icon)
    private fun shade(c: Int) = Color.rgb((Color.red(c) * 0.72f).toInt(), (Color.green(c) * 0.72f).toInt(), (Color.blue(c) * 0.72f).toInt())

    /** Nowoczesny v2: sylwetki na gradientach szkła i neonowe ilustracje. */
    val V2: List<Avatar> = listOf(
        sil("0", "Profil – błękit", 0xFF2F80ED, 0xFF6D28D9), sil("1", "Profil – koral", 0xFFF43F5E, 0xFFFB923C),
        sil("2", "Profil – morski", 0xFF14B8A6, 0xFF3B82F6), sil("3", "Profil – fiolet", 0xFF7C3AED, 0xFFEC4899),
        sil("4", "Profil – zieleń", 0xFF10B981, 0xFF0EA5E9),
        photo("vr", "Gogle VR", R.drawable.avatar_vr), photo("pink", "Różowe włosy", R.drawable.avatar_pink),
        photo("gamer", "Słuchawki", R.drawable.avatar_gamer), photo("red", "Gracz", R.drawable.avatar_red),
        photo("buns", "Błękit i róż", R.drawable.avatar_buns), photo("astro_white", "Astronauta", R.drawable.avatar_astro_white),
        photo("astro_orange", "Astronauta – pomarańcz", R.drawable.avatar_astro_orange), photo("astro_pad", "Astronauta z padem", R.drawable.avatar_astro_pad),
        photo("galaxy", "Galaktyka", R.drawable.avatar_galaxy), photo("planets", "Planety", R.drawable.avatar_planets),
        photo("saturn", "Planeta z pierścieniem", R.drawable.avatar_saturn), photo("wave", "Fala dźwięku", R.drawable.avatar_wave),
        photo("pad", "Pad", R.drawable.avatar_pad), photo("tv", "Telewizor", R.drawable.avatar_tv),
        photo("deck", "Magnetowid", R.drawable.avatar_deck), photo("phones", "Słuchawki – neon", R.drawable.avatar_phones),
        photo("camera", "Kamera", R.drawable.avatar_camera), photo("popcorn", "Popcorn", R.drawable.avatar_popcorn),
        photo("cool", "Okulary", R.drawable.avatar_cool), photo("d_wave", "D – fala", R.drawable.avatar_d_wave),
        photo("d_red", "D – czerwień", R.drawable.avatar_d_red), photo("d_blue", "D – błękit", R.drawable.avatar_d_blue),
        photo("d_violet", "D – fiolet", R.drawable.avatar_d_violet),
    )

    /** Nowoczesny (v1): płaskie koła w kolorach palety motywu z białym znakiem. */
    val V1: List<Avatar> = listOf(
        glyph("user", "Profil", PlayerIcon.USER, 0xFF3B82F6), glyph("user_red", "Profil – czerwień", PlayerIcon.USER, 0xFFEF4444),
        glyph("user_green", "Profil – zieleń", PlayerIcon.USER, 0xFF10B981), glyph("user_gray", "Profil – grafit", PlayerIcon.USER, 0xFF64748B),
        glyph("play", "Odtwarzanie", PlayerIcon.PLAY, 0xFF3B82F6), glyph("tv", "Telewizja", PlayerIcon.TVSET, 0xFF0EA5E9),
        glyph("film", "Film", PlayerIcon.FILM, 0xFF8B5CF6), glyph("cinema", "Kino", PlayerIcon.CINEMA, 0xFFEF4444),
        glyph("music", "Muzyka", PlayerIcon.MUSIC, 0xFFEC4899), glyph("games", "Gry", PlayerIcon.GAMES, 0xFF10B981),
        glyph("sport", "Sport", PlayerIcon.SPORT, 0xFFF59E0B), glyph("star", "Gwiazda", PlayerIcon.STAR, 0xFFF59E0B),
        glyph("kids", "Uśmiech", PlayerIcon.KIDS, 0xFF14B8A6), glyph("mic", "Mikrofon", PlayerIcon.MIC, 0xFF6366F1),
    )

    private val byId: Map<String, Avatar> by lazy { (V2 + V1).associateBy { it.id } }

    /** Wszystkie awatary: najpierw pasujące do motywu, potem pozostałe. */
    fun all(v2: Boolean = ModernV2.active): List<Avatar> = if (v2) V2 + V1 else V1 + V2
    fun themed(v2: Boolean = ModernV2.active): List<Avatar> = if (v2) V2 else V1
    fun others(v2: Boolean = ModernV2.active): List<Avatar> = if (v2) V1 else V2

    fun defaultId(v2: Boolean = ModernV2.active) = if (v2) "s:0" else "m:user"
    fun find(id: String): Avatar? = byId[id]
    /** Wybrany awatar; bez zapisu (albo zapis nieznany) – domyślny dla motywu. */
    fun currentId(): String = runCatching { Prefs.profileAvatar }.getOrDefault("").takeIf { it in byId } ?: defaultId()
    fun select(id: String) { if (id in byId) Prefs.profileAvatar = id }

    private val cache = LruCache<Int, Bitmap>(32)
    /** Liczba dekodowań obrazów (testy). */
    @Volatile var decodes = 0; private set

    fun bitmap(c: Context, res: Int): Bitmap? = cache.get(res) ?: runCatching {
        BitmapFactory.decodeResource(c.applicationContext.resources, res, BitmapFactory.Options().apply { inScaled = false })
    }.getOrNull()?.also { decodes++; cache.put(res, it) }

    /** Obrazy do pamięci (wątek w tle) – okno wyboru otwiera się bez dekodowania przy rysowaniu. */
    fun preload(c: Context) { V2.forEach { if (it.kind == PHOTO) bitmap(c, it.res) } }

    fun drawable(c: Context, id: String = currentId()): Drawable = AvatarDrawable(c.applicationContext, find(id) ?: find(defaultId())!!)
}

/** Awatar w kole wpisanym w granice; pędzle i gradienty tworzone raz na rozmiar – rysowanie bez alokacji. */
class AvatarDrawable(private val ctx: Context, val avatar: Avatars.Avatar) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val m = Matrix(); private val body = RectF()
    private var glyph: PlayerIcon? = null
    private var cx = 0f; private var cy = 0f; private var rad = 0f

    override fun onBoundsChange(b: Rect) {
        cx = b.exactCenterX(); cy = b.exactCenterY(); rad = minOf(b.width(), b.height()) / 2f
        val l = cx - rad; val t = cy - rad; val d = rad * 2
        when (avatar.kind) {
            Avatars.PHOTO -> Avatars.bitmap(ctx, avatar.res)?.let { bmp ->
                m.setScale(d / bmp.width, d / bmp.height); m.postTranslate(l, t)
                fill.shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(m) }
            } ?: run { fill.shader = null; fill.color = 0xFF1E293B.toInt() }
            Avatars.SILHOUETTE -> {
                fill.shader = LinearGradient(l, t, l + d, t + d, avatar.top, avatar.bottom, Shader.TileMode.CLAMP)
                body.set(l + d * 0.24f, t + d * 0.58f, l + d * 0.76f, t + d * 1.2f)
            }
            else -> {
                fill.shader = LinearGradient(0f, t, 0f, t + d, avatar.top, avatar.bottom, Shader.TileMode.CLAMP)
                val g = glyph ?: PlayerIcon(avatar.glyph).also { glyph = it }
                val s = (d * 0.25f).toInt()
                g.setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt())
            }
        }
    }

    override fun draw(c: Canvas) {
        if (rad <= 0f) return
        c.drawCircle(cx, cy, rad, fill)
        when (avatar.kind) {
            Avatars.SILHOUETTE -> {
                val save = c.save(); c.clipRect(cx - rad, cy - rad, cx + rad, cy + rad * 0.84f)
                c.drawCircle(cx, cy - rad * 0.2f, rad * 0.32f, ink)
                c.drawArc(body, 180f, 180f, true, ink)
                c.restoreToCount(save)
            }
            Avatars.GLYPH -> glyph?.draw(c)
        }
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; ink.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { fill.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
