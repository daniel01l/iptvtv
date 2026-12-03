package pl.iptv.tv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.onFocusChanged
import pl.iptv.tv.data.Prefs

/*
 * (7.27) Motyw PS5 usunięty (kopia: docs/archiwum_motywy/). Zostały wspólne elementy Compose: kolory z [Ui] dla biblioteki
 * aplikacji ([PS5ThemeProvider] – wartości aktywnego motywu, czyli Nowoczesnego), obwódka [ps5Frame], [TileImage],
 * [SmoothScroll], [focusSpring], [raiseOnFocus], [focusScale].
 */

/** Kolory PS5 dla Compose – z [Ui] (preset PS5 + ewentualne kolory własne z Ustawień → Wygląd). */
@Immutable
data class Ps5Colors(
    val bg: Color, val panel: Color, val accent: Color, val ring: Color, val glow: Color, val text: Color, val text2: Color,
    /** Karta (widget) na tle blueprint: półprzezroczysty granat. */
    val card: Color,
    val lowPerf: Boolean,
) {
    companion object {
        // poświata: błękit PS5, przy innych motywach (ekran główny trybu launchera, biblioteka aplikacji) – akcent motywu
        fun fromUi() = Ps5Colors(Color(Ui.bg), Color(Ui.panel), Color(Ui.accent), Color(Ui.focus), Color(Ui.accent), Color(Ui.text), Color(Ui.text2),
            Color(Ui.panel).copy(alpha = 0.78f), pl.iptv.tv.ui.DevicePerformanceProfile.uiLow)
    }
}

val LocalPs5 = staticCompositionLocalOf {
    Ps5Colors(Color(0xFF050A1E), Color(0xFF0E1736), Color(0xFF3D8BFF), Color(0xFFEAF4FF), Color(0xFF3D8BFF), Color.White, Color(0xFFA9B8DA),
        Color(0xC70E1736), false)
}

/**
 * Dostawca motywu PS5 dla ekranów w Compose . Kolory czytane raz na wersję wyglądu
 * ([Ui.version]) – zmiana w Ustawieniach odświeża ekran bez ponownego uruchamiania.
 */
@Composable
fun PS5ThemeProvider(version: Int = Ui.version, content: @Composable () -> Unit) {
    val colors = remember(version) { Ps5Colors.fromUi() }
    CompositionLocalProvider(LocalPs5 provides colors, content = content)
}

/** Typografia PS5: lekkie, szerokie nagłówki, spokojny tekst (systemowa czcionka „light”). */
object Ps5Type {
    private val light = FontFamily.SansSerif
    val display = TextStyle(fontFamily = light, fontSize = 30.sp, fontWeight = FontWeight.Light, color = Color.White, letterSpacing = 0.3.sp)
    val tab = TextStyle(fontFamily = light, fontSize = 22.sp, fontWeight = FontWeight.Normal, color = Color.White)
    val title = TextStyle(fontFamily = light, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = Color.White)
    val body = TextStyle(fontFamily = light, fontSize = 14.sp, fontWeight = FontWeight.Normal, color = Color.White)
    val small = TextStyle(fontFamily = light, fontSize = 12.sp, fontWeight = FontWeight.Normal, color = Color.White)
    val number = TextStyle(fontFamily = light, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
}

/**
 * Obwódka zaznaczenia PS5: czysta biało-błękitna linia + błękitna poświata (dwa półprzezroczyste pierścienie poza elementem,
 * bez rozmycia). Stały węzeł modyfikatora – zmiana fokusu tylko przerysowuje (bez nowego układu), bez opóźnień.
 */
fun Modifier.ps5Frame(on: Boolean, radius: Dp, ring: Color, glow: Color, halo: Boolean = true): Modifier =
    drawWithCache {
        val r = radius.toPx(); val sw = 2.5.dp.toPx(); val core = Stroke(sw); val gw = Stroke(2.dp.toPx())
        val d1 = 6.dp.toPx(); val d2 = 3.dp.toPx()
        val c1 = glow.copy(alpha = 0.22f); val c2 = glow.copy(alpha = 0.55f)
        onDrawWithContent {
            drawContent()
            if (!on) return@onDrawWithContent
            if (halo) {
                drawRoundRect(c1, Offset(-d1, -d1), Size(size.width + 2 * d1, size.height + 2 * d1), CornerRadius(r + d1), style = gw)
                drawRoundRect(c2, Offset(-d2, -d2), Size(size.width + 2 * d2, size.height + 2 * d2), CornerRadius(r + d2), style = gw)
            }
            drawRoundRect(ring, Offset(sw / 2, sw / 2), Size(size.width - sw, size.height - sw), CornerRadius(r), style = core)
        }
    }

/** Przełącznik „switch” w Compose (panel opcji ekranu głównego Nowoczesny). */
fun DrawScope.ps5Switch(on: Boolean, accent: Color) {
    val h = size.height; val rad = h / 2
    drawRoundRect(if (on) accent else Color.White.copy(alpha = 0.22f), cornerRadius = CornerRadius(rad))
    drawCircle(if (on) Color.White else Color.White.copy(alpha = 0.78f), rad - 3.dp.toPx(), Offset(if (on) size.width - rad else rad, h / 2))
}

/**
 * Obraz (logo kanału, miniatura, plakat) z zastępczym tekstem: inicjały / nazwa tylko, gdy adresu brak albo obrazu nie udało się
 * wczytać – nie pod spodem (wcześniej prześwitywały przez przezroczyste logo). Dekodowanie w rozmiarze kafelka ([sizePx]),
 * bez przenikania – mniej pracy przy przewijaniu rzędów.
 */
@Composable
fun TileImage(url: String, fallback: String, modifier: Modifier, contentScale: androidx.compose.ui.layout.ContentScale,
              fallbackStyle: TextStyle, sizePx: Int = 0, heightPx: Int = 0) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var failed by androidx.compose.runtime.remember(url) { androidx.compose.runtime.mutableStateOf(url.isBlank()) }
    // (7.12) tekstura nigdy nie wychodzi poza kafelek (clip w warstwie – także przy skali fokusu i przejściach)
    androidx.compose.foundation.layout.Box(modifier.clip(androidx.compose.ui.graphics.RectangleShape), contentAlignment = androidx.compose.ui.Alignment.Center) {
        if (failed) androidx.compose.foundation.text.BasicText(fallback, style = fallbackStyle, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        else {
            val req = androidx.compose.runtime.remember(url, sizePx, heightPx, contentScale) {
                coil.request.ImageRequest.Builder(ctx).data(url).crossfade(false)
                    // (7.12) stały rozmiar docelowy + stały klucz w pamięci: bez ponownego dekodowania i migotania przy animacjach
                    .precision(coil.size.Precision.INEXACT).memoryCacheKey("$url@$sizePx×$heightPx")
                    // skala dekodowania jak skala wyświetlania (Crop – wypełnienie, Fit – całe logo w kafelku)
                    .scale(if (contentScale == androidx.compose.ui.layout.ContentScale.Crop) coil.size.Scale.FILL else coil.size.Scale.FIT)
                    // (7.17) [heightPx] – dokładny prostokąt kafelka (np. plakat 2:3), bez dekodowania pełnej rozdzielczości
                    .apply { if (sizePx > 0 && heightPx > 0) size(sizePx, heightPx) else if (sizePx > 0) size(sizePx) }.build()
            }
            coil.compose.AsyncImage(req, null, androidx.compose.ui.Modifier.matchParentSize(), contentScale = contentScale, onError = { failed = true })
        }
    }
}

/**
 * Płynne przewijanie list na pulpitach (X25, PS5, Nowoczesny, biblioteka aplikacji). Domyślnie na TV Compose trzyma zaznaczony
 * element w ~30% szerokości – każdy ruch pilotem przesuwał cały rząd („przeskakiwanie”). (7.17) Tu fokus ma strefę spokoju
 * 25–75 % ([pivotScrollDistance]): w niej lista stoi, poza nią przesuwa się łagodnie do granicy strefy – przy przytrzymanej
 * strzałce zaznaczenie zostaje w stałym miejscu ekranu, a rząd płynie pod nim (bez skoku przy krawędzi).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
object SmoothScroll : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> =
        // (7.3) sprężyna bez odbicia: kolejny krok przejmuje prędkość poprzedniego – ciągły, płynny ruch przy przytrzymaniu strzałki
        androidx.compose.animation.core.spring(dampingRatio = 1f, stiffness = SCROLL_STIFFNESS)

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        pivotScrollDistance(offset, size, containerSize, Ui.dp(28).toFloat())
}

/** Pulpit z płynnym przewijaniem list ([SmoothScroll]). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SmoothScrolling(content: @Composable () -> Unit) =
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides SmoothScroll, content = content)

/** Inicjały nazwy (np. kanału) – zastępstwo logo. */
fun initialsOf(s: String) = s.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1) }.uppercase()

/** (7.3) Sztywność sprężyny przewijania list na pulpitach (ok. 250–300 ms do zatrzymania, bez odbicia). */
const val SCROLL_STIFFNESS = 450f

/**
 * (7.12) Wspólna sprężyna fokusu (skala, obwódka) na wszystkich pulpitach: przejmuje prędkość przerwanej animacji, więc przy
 * szybkim wciskaniu strzałek kursor płynie od elementu do elementu zamiast zaczynać każdą animację od zera (tween).
 */
fun <T> focusSpring(): androidx.compose.animation.core.FiniteAnimationSpec<T> =
    if (DevicePerformanceProfile.lite) androidx.compose.animation.core.snap()   // (7.28) tryb szybki – fokus natychmiast
    else androidx.compose.animation.core.tween(FOCUS_TWEEN_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)

/**
 * (7.28) Animacja fokusu: krótki tween zamiast sprężyny – na Cortex-A55 (np. Realtek RTD1325, Google TV 12) sprężyny uruchamiane
 * naraz na wielu kafelkach (zaznaczany + odznaczany) liczyły fizykę co klatkę i opóźniały reakcję D-pada. Skala – tylko w `graphicsLayer`.
 */
const val FOCUS_TWEEN_MS = 90

/** (7.17) Sztywność sprężyny fokusu we wszystkich motywach – bez odbicia, kursor nadąża przy przytrzymanej strzałce. */
const val FOCUS_STIFFNESS = 500f

/** (7.17) Strefa spokoju fokusu: zaznaczony element trzymany między 25 % a 75 % długości listy (lista nie skacze przy krawędzi). */
const val PIVOT_FRACTION = 0.25f

/**
 * (7.17) Wspólna reguła przewijania za fokusem (Compose i listy na widokach): element w strefie [PIVOT_FRACTION]…1−[PIVOT_FRACTION]
 * – bez ruchu; poza nią – przesunięcie do granicy strefy (najmniejszy ruch). Element większy niż strefa – na środek;
 * większy niż lista – od początku. Margines nie mniejszy niż [minMargin] (miejsce na powiększenie i poświatę).
 */
fun pivotScrollDistance(offset: Float, size: Float, containerSize: Float, minMargin: Float): Float {
    if (size >= containerSize) return offset
    var margin = maxOf(minMargin, containerSize * PIVOT_FRACTION)
    if (size + 2 * margin > containerSize) margin = (containerSize - size) / 2
    val end = offset + size
    return when {
        offset >= margin && end <= containerSize - margin -> 0f
        offset < margin -> offset - margin
        else -> end - containerSize + margin
    }
}

/**
 * (7.17) Zaznaczony element (albo element listy zawierający fokus) rysowany nad sąsiadami – powiększenie, obwódka i poświata
 * nie są zasłaniane przez kolejne kafelki. Działa w obrębie rodzica (element `LazyRow` / `LazyColumn` / `Row`).
 */
@Composable
fun Modifier.raiseOnFocus(): Modifier {
    var raised by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    return this.then(androidx.compose.ui.Modifier.zIndex(if (raised) 1f else 0f))
        .onFocusChanged { if (raised != it.hasFocus) raised = it.hasFocus }
}

/** Animowana skala elementu z fokusem (odczyt tylko w warstwie rysowania, np. `graphicsLayer { scaleX = scale }`). */
@Composable
fun focusScale(focused: Boolean, to: Float, label: String = "fs"): androidx.compose.runtime.State<Float> =
    androidx.compose.animation.core.animateFloatAsState(if (focused) to else 1f, focusSpring(), label = label)


/**
 * (7.45) Przygotowanie list pulpitu z wyprzedzeniem: [ahead] pozycji za ostatnią widoczną i [behind] przed pierwszą jest
 * komponowanych i mierzonych w wolnym czasie między klatkami – także gdy lista stoi (domyślna strategia zaczyna dopiero
 * przy przewijaniu i bierze jedną pozycję). Pierwsze narysowanie rzędu (kafelki, obrazy, teksty) nie wypada wtedy w klatkach
 * animacji przewijania. [nested] – tyle pierwszych kafelków zagnieżdżonego rzędu przygotowywanych razem z nim.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
class DashPrefetch(private val ahead: Int = 2, private val behind: Int = 1, private val nested: Int = 2) : androidx.compose.foundation.lazy.LazyListPrefetchStrategy {
    private val handles = HashMap<Int, androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState.PrefetchHandle>()
    /** Pozycje zlecone do przygotowania (testy). */
    val scheduled: Set<Int> get() = handles.keys

    private fun androidx.compose.foundation.lazy.LazyListPrefetchScope.want(info: androidx.compose.foundation.lazy.LazyListLayoutInfo) {
        val vis = info.visibleItemsInfo
        if (vis.isEmpty()) return
        val wanted = wantedFor(vis.first().index, vis.last().index, info.totalItemsCount, ahead, behind)
        val it = handles.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (e.key !in wanted) { e.value.cancel(); it.remove() } }
        for (i in wanted) if (i !in handles) handles[i] = schedulePrefetch(i)
    }

    override fun androidx.compose.foundation.lazy.LazyListPrefetchScope.onScroll(delta: Float, layoutInfo: androidx.compose.foundation.lazy.LazyListLayoutInfo) = want(layoutInfo)
    override fun androidx.compose.foundation.lazy.LazyListPrefetchScope.onVisibleItemsUpdated(layoutInfo: androidx.compose.foundation.lazy.LazyListLayoutInfo) = want(layoutInfo)
    override fun androidx.compose.foundation.lazy.layout.NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) {
        repeat(nested) { schedulePrefetch(firstVisibleItemIndex + it) }
    }

    companion object {
        /** Kafelki rzędu przygotowywane razem z rzędem spoza ekranu (mniej więcej jeden ekran kafelków). */
        const val ROW_NESTED = 7
        /** Indeksy do przygotowania wokół widocznego zakresu [first]…[last] listy o [total] pozycjach. */
        fun wantedFor(first: Int, last: Int, total: Int, ahead: Int, behind: Int): Set<Int> {
            val out = LinkedHashSet<Int>()
            for (i in 1..ahead) if (last + i < total) out += last + i
            for (i in 1..behind) if (first - i >= 0) out += first - i
            return out
        }
    }
}

/** Stan pionowej listy sekcji pulpitu: dwa rzędy w przód i jeden wstecz gotowe przed przewinięciem. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun dashColumnState() = androidx.compose.foundation.lazy.LazyListState(prefetchStrategy = DashPrefetch(2, 1, DashPrefetch.ROW_NESTED))

/** Stan poziomego rzędu kafelków pulpitu (pozycja zapamiętywana jak dotąd): trzy kafelki w przód, dwa wstecz. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun rememberDashRowState(): androidx.compose.foundation.lazy.LazyListState =
    androidx.compose.foundation.lazy.rememberLazyListState(prefetchStrategy = androidx.compose.runtime.remember { DashPrefetch(3, 2, DashPrefetch.ROW_NESTED) })
