package pl.iptv.tv.gallerycast.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import pl.iptv.tv.gallerycast.CastStats
import pl.iptv.tv.ui.CardSheet
import pl.iptv.tv.ui.DevicePerformanceProfile
import pl.iptv.tv.ui.ModernV2
import pl.iptv.tv.ui.QrCode
import pl.iptv.tv.ui.Ui
import pl.iptv.tv.ui.theme.ObsidianGlass

/**
 * (po 7.46) Galeria z telefonu – etap 3: wygląd ekranu w motywie aplikacji.
 * Te same elementy co reszta aplikacji: paleta okien [CardSheet.palette] (v1 – panel / akcent / fokus motywu, v2 „Obsidian Glass” –
 * szkło, ramka #38BDF8), tła okien [CardSheet.panelBg], tło ekranu [Ui.bgDrawable], czcionka motywu [Ui.typeface], promienie okien.
 * Ekran oczekiwania: kod QR (generowany lokalnie, czarny na białym ze strefą ciszy, skala całkowita – ostre moduły), 3 kroki,
 * adres w sieci lokalnej, PIN, liczniki telefonów i plików. Tryb galerii: dyskretna plakietka QR w rogu (drugi telefon), postęp
 * odbierania, pasek miniatur na pływającym panelu, komunikaty w kapsułach motywu.
 */
class GalleryCastScreen(private val c: Context) {
    val pal: CardSheet.Palette = CardSheet.palette()
    val v2 = ModernV2.active
    val radius = if (v2) ObsidianGlass.DIALOG_RADIUS_DP else CardSheet.PANEL_RADIUS_DP
    /** Kolor ramki fokusu (v2 – #38BDF8, v1 – fokus motywu). */
    val focusColor: Int = if (v2) ObsidianGlass.FOCUS_RING else Ui.focus
    val animate = !DevicePerformanceProfile.uiLow && !ModernV2.animationsOff

    private fun font(bold: Boolean) = runCatching { Ui.typeface(if (bold) Typeface.BOLD else Typeface.NORMAL) }.getOrDefault(if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)

    fun text(s: String, sp: Float, color: Int = pal.text, bold: Boolean = false) = TextView(c).apply {
        text = s; textSize = sp; setTextColor(color); typeface = font(bold); includeFontPadding = false
    }

    fun panel(): Drawable = CardSheet.panelBg(pal)
    fun backdrop(): Drawable = Ui.bgDrawable()

    private fun round(fill: Int, r: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = Ui.dp(r).toFloat(); if (stroke > 0) setStroke(stroke, strokeColor)
    }

    fun chip(s: String, accent: Boolean = false) = text(s, 15f, if (accent) Color.WHITE else pal.text, bold = accent).apply {
        setPadding(Ui.dp(14), Ui.dp(7), Ui.dp(14), Ui.dp(7))
        background = if (accent) round(pal.accent, 40) else round(pal.rest, 40, Ui.dp(1), pal.specular)
    }

    /** Kapsuła komunikatu / informacji (nad zdjęciem – ciemniejsza, czytelna na jasnych zdjęciach). */
    fun pill() = text("", 15f).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = Ui.dp(620)
        setPadding(Ui.dp(16), Ui.dp(9), Ui.dp(16), Ui.dp(9))
        background = round(CardSheet.withAlpha(pal.panel, 0xD9), 40, Ui.dp(1), pal.specular)
    }

    /** Biały kafelek z kodem QR (strefa ciszy w bitmapie + biała ramka). */
    fun qr(url: String?, sizeDp: Int): ImageView = ImageView(c).apply {
        val px = Ui.dp(sizeDp)
        if (url != null) setImageBitmap(QrCode.bitmap(url, px))
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = round(Color.WHITE, if (sizeDp > 100) 18 else 10)
        val pad = Ui.dp(if (sizeDp > 100) 10 else 4); setPadding(pad, pad, pad, pad)
        contentDescription = "Kod QR"
    }

    // ---------------- ekran oczekiwania ----------------

    class Waiting(val view: View, val stats: TextView, val address: TextView)

    fun waiting(url: String?, pin: String, narrow: Boolean): Waiting {
        val box = LinearLayout(c).apply {
            orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(Ui.dp(32), Ui.dp(28), Ui.dp(32), Ui.dp(28)); background = panel()
            elevation = if (v2) 0f else Ui.dp(8).toFloat()
        }
        val qrDp = if (narrow) 200 else 232
        box.addView(qr(url, qrDp), LinearLayout.LayoutParams(Ui.dp(qrDp + 20), Ui.dp(qrDp + 20)))
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL
            setPadding(if (narrow) 0 else Ui.dp(32), if (narrow) Ui.dp(20) else 0, 0, 0) }
        col.addView(text("Galeria z telefonu (Cast)", 26f, bold = true))
        col.addView(text("Zdjęcia i filmy z wyjazdu prosto na telewizor – kilka telefonów naraz", 15f, pal.text2).apply { setPadding(0, Ui.dp(6), 0, Ui.dp(16)); maxWidth = Ui.dp(460) })
        val steps = listOf("Połącz telefon z tą samą siecią Wi-Fi co telewizor", "Zeskanuj kod QR aparatem telefonu", "Wybierz zdjęcia i wideo – pokaz ruszy sam")
        steps.forEachIndexed { i, s ->
            val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(5), 0, Ui.dp(5)) }
            row.addView(text("${i + 1}", 16f, Color.WHITE, bold = true).apply { gravity = Gravity.CENTER; background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(pal.accent) } }, LinearLayout.LayoutParams(Ui.dp(30), Ui.dp(30)))
            row.addView(text(s, 17f).apply { setPadding(Ui.dp(14), 0, 0, 0); maxWidth = Ui.dp(420) })
            col.addView(row)
        }
        val address = text(url?.substringBefore('#') ?: "Brak sieci – połącz telewizor z Wi-Fi", 15f, if (url != null) pal.accent else 0xFFF87171.toInt()).apply { setPadding(0, Ui.dp(16), 0, Ui.dp(8)) }
        col.addView(address)
        val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        chips.addView(chip("PIN  $pin", accent = true))
        val stats = chip(statsText(CastStats())).apply { tag = STATS_TAG }
        chips.addView(stats, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(10) })
        col.addView(chips)
        col.addView(text("◄ ► zmiana ujęcia · OK pokaz / pauza · ▼ miniatury · ▲ opcje", 13f, pal.text2).apply { setPadding(0, Ui.dp(16), 0, 0) })
        box.addView(col)
        return Waiting(box, stats, address)
    }

    fun statsText(s: CastStats) = "Telefony: ${s.phones}  ·  Odebrane pliki: ${s.received}"

    // ---------------- plakietka w rogu ----------------

    class Corner(val view: View, val title: TextView, val line: TextView, val bar: ProgressBar)

    fun corner(url: String?): Corner {
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(8), Ui.dp(8), Ui.dp(14), Ui.dp(8)); background = round(CardSheet.withAlpha(pal.panel, 0xD9), 18, Ui.dp(1), pal.specular)
        }
        box.addView(qr(url, 64), LinearLayout.LayoutParams(Ui.dp(72), Ui.dp(72)))
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(10), 0, 0, 0) }
        val title = text("Dodaj z telefonu", 14f, bold = true)
        val line = text("", 12f, pal.text2).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = Ui.dp(220) }
        val bar = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; visibility = View.GONE; progressTintList = ColorStateList.valueOf(focusColor)
            progressBackgroundTintList = ColorStateList.valueOf(CardSheet.withAlpha(pal.text, 0x33))
        }
        col.addView(title); col.addView(line, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(3) })
        col.addView(bar, LinearLayout.LayoutParams(Ui.dp(180), Ui.dp(6)).apply { topMargin = Ui.dp(6) })
        box.addView(col)
        return Corner(box, title, line, bar)
    }

    // ---------------- miniatury ----------------

    /** Pływający panel paska miniatur. */
    fun stripPanel(): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Ui.dp(18), Ui.dp(10), Ui.dp(18), Ui.dp(12)); background = panel(); clipChildren = false; clipToPadding = false
    }

    /** Ramka miniatury: fokus – ramka w kolorze fokusu motywu (v2 + szklany tint), bieżące ujęcie – cienka ramka. */
    fun thumbFrame(current: Boolean): Drawable = StateListDrawable().apply {
        val r = 12
        addState(intArrayOf(android.R.attr.state_focused), round(if (v2) ObsidianGlass.FOCUS_TINT else CardSheet.withAlpha(focusColor, 0x33), r, Ui.dp(3), focusColor))
        addState(intArrayOf(), if (current) round(Color.TRANSPARENT, r, Ui.dp(2), pal.text) else round(Color.TRANSPARENT, r))
    }

    /** Fokus D-pad: powiększenie jak w kafelkach aplikacji (bez animacji w trybie szybkim). */
    fun focusZoom(v: View, focused: Boolean) {
        val s = if (focused) 1.08f else 1f
        if (animate) v.animate().scaleX(s).scaleY(s).setDuration(140).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        else { v.scaleX = s; v.scaleY = s }
    }

    companion object { const val STATS_TAG = "gc_stats" }
}
