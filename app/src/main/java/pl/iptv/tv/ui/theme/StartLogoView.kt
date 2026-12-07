package pl.iptv.tv.ui.theme

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import android.view.animation.LinearInterpolator
import pl.iptv.tv.ui.DevicePerformanceProfile
import pl.iptv.tv.ui.ModernV2
import pl.iptv.tv.ui.Ui

/**
 * (Po 7.40) Ekran startowy: samo animowane logo – bez napisów. Obracający się łuk wokół znaku „odtwórz” sygnalizuje ładowanie.
 *
 * Dwa warianty, wg motywu w chwili utworzenia:
 * - [Variant.V2] (Nowoczesny v2 „Obsidian Glass”): zaokrąglony kwadrat z gradientem `#2F80ED` → `#6D28D9`, szklana krawędź,
 *   pulsująca poświata i łuk z gradientem `#38BDF8` → fiolet po zaokrąglonym torze;
 * - [Variant.V1] (Nowoczesny): koło w kolorze akcentu motywu, cienki tor i łuk w kolorze akcentu, delikatne „oddychanie” znaku.
 *
 * Wszystkie pędzle i ścieżki powstają raz przy zmianie rozmiaru; rysowanie bez alokacji. Animacja działa tylko, gdy widok jest
 * na ekranie; w trybie szybkiego interfejsu – sam obrót (bez poświaty i pulsu).
 */
class StartLogoView(c: Context, val variant: Variant = current()) : View(c) {
    enum class Variant { V1, V2 }

    companion object {
        const val TAG = "start_logo"
        const val SIZE_DP = 132
        /** Pełny obrót łuku. */
        const val SPIN_MS = 1400L
        /** Okres pulsu znaku / poświaty. */
        const val PULSE_MS = 1800L
        const val ARC_SWEEP = 96f
        /** Tło ikony aplikacji (`ic_launcher_full`) i promień rogów względem boku. */
        const val ICON_COLOR = 0xFF2F80ED.toInt()
        const val ICON_RADIUS = 0.2f
        fun current(): Variant = if (ModernV2.active) Variant.V2 else Variant.V1
        /** Animacja włączona (Robolectric – wył.: nieskończona animacja blokuje opróżnianie kolejki w testach). */
        var animateForTest: Boolean? = null
        val animate: Boolean get() = animateForTest ?: (android.os.Build.FINGERPRINT != "robolectric")
    }

    private val lite = runCatching { DevicePerformanceProfile.uiLow }.getOrDefault(false)
    private val accent = if (variant == Variant.V2) ObsidianGlass.FOCUS else Ui.accent
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tile = RectF(); private val ring = RectF()
    private val tri = Path()
    private val icon = runCatching { androidx.core.content.ContextCompat.getDrawable(c, pl.iptv.tv.R.drawable.ic_launcher_fg)?.mutate() }.getOrNull()
    /** Czy znak rysowany jest ikoną aplikacji (testy). */
    val usesAppIcon: Boolean get() = icon != null
    private val sweepMatrix = Matrix()
    private var sweep: SweepGradient? = null
    private var tileRadius = 0f
    private var anim: ValueAnimator? = null
    private var startedAt = 0L
    /** Kąt łuku (stopnie) i faza pulsu 0…1 – z czasu, więc płynne także przy zgubionych klatkach. */
    var angle = 0f; private set
    var pulse = 0f; private set
    /** Liczba narysowanych klatek (testy). */
    var frames = 0; private set
    val running: Boolean get() = anim?.isRunning == true

    init { tag = TAG; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isFocusable = false }

    override fun onMeasure(w: Int, h: Int) {
        val s = Ui.dp(SIZE_DP)
        setMeasuredDimension(resolveSize(s, w), resolveSize(s, h))
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val s = minOf(w, h).toFloat(); if (s <= 0f) return
        val cx = w / 2f; val cy = h / 2f
        val stroke = s * 0.035f
        ring.set(cx - s * 0.44f, cy - s * 0.44f, cx + s * 0.44f, cy + s * 0.44f)
        val t = s * (if (variant == Variant.V2) 0.27f else 0.29f)
        tile.set(cx - t, cy - t, cx + t, cy + t)
        // (po 7.45) znak = ikona aplikacji (niebieski zaokrąglony kwadrat z literą „D” i trójkątem odtwarzania) – w obu motywach
        tileRadius = tile.width() * ICON_RADIUS
        tri.reset(); tri.addRoundRect(tile, tileRadius, tileRadius, Path.Direction.CW)
        // pierwszy plan ikony adaptacyjnej: widoczne środkowe 72 / 108 – rysowany powiększony i przycięty do kafelka
        val grow = tile.width() * (108f / 72f - 1f) / 2f
        icon?.setBounds((tile.left - grow).toInt(), (tile.top - grow).toInt(), (tile.right + grow).toInt(), (tile.bottom + grow).toInt())
        track.strokeWidth = stroke; arc.strokeWidth = stroke
        if (variant == Variant.V2) {
            fill.color = ICON_COLOR
            edge.strokeWidth = maxOf(1f, s * 0.012f); edge.color = ObsidianGlass.withAlpha(Color.WHITE, 0x40)
            track.color = ObsidianGlass.withAlpha(Color.WHITE, 0x1A)
            // łuk: przezroczysty ogon → #38BDF8 na czole (gradient obracany macierzą razem z łukiem)
            sweep = SweepGradient(cx, cy, intArrayOf(ObsidianGlass.withAlpha(ObsidianGlass.WAVE_VIOLET, 0), ObsidianGlass.WAVE_VIOLET, ObsidianGlass.FOCUS_RING),
                floatArrayOf(0f, ARC_SWEEP / 720f, ARC_SWEEP / 360f))
            arc.shader = sweep
            glow.shader = RadialGradient(cx, cy, s * 0.5f, intArrayOf(ObsidianGlass.withAlpha(ObsidianGlass.FOCUS, 0x66), ObsidianGlass.withAlpha(ObsidianGlass.WAVE_VIOLET, 0x22), 0),
                floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        } else {
            fill.color = ICON_COLOR
            track.color = ObsidianGlass.withAlpha(Ui.text2, 0x33)
            arc.color = accent
        }
    }

    override fun onDraw(c: Canvas) {
        frames++
        val cx = width / 2f; val cy = height / 2f
        // 0…1…0 łagodnie
        val wave = if (lite) 0f else (0.5f - 0.5f * Math.cos(2.0 * Math.PI * pulse).toFloat())
        if (variant == Variant.V2 && !lite) { glow.alpha = (120 + 135 * wave).toInt(); c.drawCircle(cx, cy, minOf(width, height) * 0.5f, glow) }
        c.drawOval(ring, track)
        if (variant == Variant.V2) {
            sweepMatrix.setRotate(angle, cx, cy); sweep?.setLocalMatrix(sweepMatrix)
            c.drawArc(ring, angle, ARC_SWEEP, false, arc)
        } else c.drawArc(ring, angle, ARC_SWEEP, false, arc)
        val scale = 1f + 0.05f * wave
        c.save(); c.scale(scale, scale, cx, cy)
        c.drawRoundRect(tile, tileRadius, tileRadius, fill)
        if (variant == Variant.V2) c.drawRoundRect(tile, tileRadius, tileRadius, edge)
        icon?.let { d -> c.save(); c.clipPath(tri); d.draw(c); c.restore() }
        c.restore()
    }

    /** Stan animacji dla czasu [elapsedMs] od startu (także testy). */
    fun setTime(elapsedMs: Long) {
        angle = (elapsedMs % SPIN_MS) * 360f / SPIN_MS - 90f
        pulse = (elapsedMs % PULSE_MS) / PULSE_MS.toFloat()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setTime(0)
        if (!animate) return
        startedAt = android.os.SystemClock.uptimeMillis()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SPIN_MS; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { setTime(android.os.SystemClock.uptimeMillis() - startedAt) }
            start()
        }
    }

    override fun onDetachedFromWindow() { anim?.cancel(); anim = null; super.onDetachedFromWindow() }
}
