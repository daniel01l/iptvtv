package pl.iptv.tv.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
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
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StremioSubLayout
import java.time.Duration

/**
 * (Po 7.45) Okna odtwarzacza Stremio w stylu motywu ([PlayerSheet]), kolejność napisów ([StremioSubLayout]), kolory obrazu
 * ([PictureAdjust] – temperatura barw, jeden pędzel na zestaw wartości) i sekcja „Obraz i kolory” w Ustawieniach Stremio.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V754PlayerSheetTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private val L = StremioSubLayout

    @Before fun setup() { Prefs.init(ctx); PictureAdjust.save(PictureAdjust.DEFAULT) }
    @After fun tearDown() { PlayerSheet.closeAll(); PictureAdjust.save(PictureAdjust.DEFAULT) }

    private fun slot(id: String, pl: Boolean = false, en: Boolean = false, emb: Boolean = false, offer: String? = null) = StremioSubLayout.Slot(id, pl, en, emb, offer)

    @Test fun subtitlesPolishFirstThenEmbeddedEnglishThenOtherEnglishRestCollapsed() {
        val slots = listOf(slot("emb-de", emb = true), slot("emb-en1", en = true, emb = true, offer = "ai-emb-en1"), slot("emb-pl", pl = true, emb = true),
            slot("emb-en2", en = true, emb = true), slot("emb-en3", en = true, emb = true), slot("emb-en4", en = true, emb = true),
            slot("pl1", pl = true), slot("pl2", pl = true), slot("pl3", pl = true), slot("en1", en = true, offer = "ai-en1"), slot("en2", en = true), slot("en3", en = true), slot("fr"))
        val r = L.arrange(slots)
        assertEquals(listOf("emb-pl", "pl1", "pl2", "emb-en1", "ai-emb-en1", "emb-en2", "emb-en3", "en1", "ai-en1", "en2"), r.top)
        assertEquals(listOf("pl3", "emb-en4", "en3", "emb-de", "fr"), r.rest)
        val none = L.arrange(listOf(slot("fr"), slot("de")))
        assertTrue(none.top.isEmpty()); assertEquals(listOf("fr", "de"), none.rest)
        assertEquals(3 to 0, L.offers(5, 4)); assertEquals(1 to 2, L.offers(1, 4)); assertEquals(0 to 2, L.offers(0, 9)); assertEquals(2 to 1, L.offers(2, 1))
    }

    @Test fun pictureWarmthChangesMatrixAndPaintIsReused() {
        val A = PictureAdjust
        assertNull(A.paint(A.DEFAULT)); assertTrue(A.DEFAULT.isDefault)
        val warm = PictureAdjust.Values(warmth = 40); val cold = PictureAdjust.Values(warmth = -40)
        assertFalse(warm.isDefault)
        val mw = A.matrix(warm).array; val mc = A.matrix(cold).array
        assertTrue(mw[4] > 0f && mw[14] < 0f); assertTrue(mc[4] < 0f && mc[14] > 0f); assertEquals(0f, mw[9], 0.001f)
        val p1 = A.paint(warm); assertSame(p1, A.paint(PictureAdjust.Values(warmth = 40))); assertNotSame(p1, A.paint(cold))
        A.save(PictureAdjust.Values(PictureAdjust.Profile.CINEMA, 10, 110, 120, -20)); assertEquals(PictureAdjust.Values(PictureAdjust.Profile.CINEMA, 10, 110, 120, -20), A.current())
        assertEquals("+10", A.signed(10)); assertEquals("-5", A.signed(-5)); assertEquals("0", A.signed(0)); assertEquals("110%", A.percent(110))
    }

    @Test fun stremioSettingsHavePictureSectionSharedWithThePlayer() {
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).get()
        val items = StremioSettingsUi.items(a)
        assertTrue(items.any { it is StremioSettingsUi.Item.Header && it.title == PictureAdjust.TITLE })
        val S = StremioSettingsUi
        fun choice(k: String) = items.filterIsInstance<StremioSettingsUi.Item.Choice>().first { it.key == S.PIC_KEY + k }
        choice("profile").set(PictureAdjust.Profile.VIVID.ordinal); assertEquals(PictureAdjust.Profile.VIVID, PictureAdjust.current().profile)
        val w = choice("warmth"); w.set(S.PIC_WARMTH.indexOf(30)); assertEquals(30, PictureAdjust.current().warmth); assertEquals(S.PIC_WARMTH.indexOf(30), w.get())
        PictureAdjust.save(PictureAdjust.current().copy(brightness = 13)); assertEquals(S.PIC_BRIGHTNESS.indexOf(10), choice("brightness").get())     // wartość z suwaka – najbliższy poziom
        items.filterIsInstance<StremioSettingsUi.Item.Action>().first { it.key == S.PIC_KEY + "reset" }.run(a) {}
        assertTrue(PictureAdjust.current().isDefault)
    }

    @Test fun otherSourcesWindowUsesThemedSheetAndCancelCallbackWorks() {
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        fun src(n: String, q: String) = pl.iptv.tv.data.StremioStream(n, "http://a/manifest.json", "a", "$q film", url = "http://x/$n.mkv")
        val list = listOf(src("Torrentio", "2160p"), src("Comet", "1080p"))
        StremioSourceSwitch.resetForTest(); StremioSourceSwitch.sourceForTest = { _, _ -> list }
        var picked: pl.iptv.tv.data.StremioStream? = null
        StremioSourceSwitch.show(a, "movie", "tt1", list[0]) { picked = it }; idle()
        val s = StremioSourceSwitch.sheet!!
        assertTrue(s.isShowing); assertEquals(listOf("s0", "s1"), s.keys)
        assertTrue(s.row("s0")!!.selected); assertFalse(s.row("s1")!!.selected); assertEquals(PlayerIcon.PLUG, s.row("s1")!!.icon)
        assertEquals(StremioSourceSwitch.head(list[1]), s.row("s1")!!.label); assertFalse(s.row("s1")!!.label.startsWith("✔"))
        s.click("s0"); idle(); assertNull(picked)                    // bieżące źródło tylko zamyka okno
        StremioSourceSwitch.show(a, "movie", "tt1", list[0]) { picked = it }; idle()
        StremioSourceSwitch.sheet!!.click("s1"); idle(); assertSame(list[1], picked)
        StremioSourceSwitch.resetForTest()
        // WSTECZ (anulowanie) woła onCancel, wybór wiersza – nie; okno „przyklejone” zostaje przy closeAll
        var cancelled = 0
        val f = PlayerSheet(a, "Błąd", PlayerIcon.CLOSE) { message("Opis błędu"); row("ok", "Dalej") {} }.also { it.onCancel = { cancelled++ }; it.sticky = true }.show(); idle()
        assertEquals(listOf("Opis błędu"), f.notes)
        PlayerSheet.closeAll(); assertTrue(f.isShowing)
        f.cancel(); idle(); assertEquals(1, cancelled); assertFalse(f.isShowing)
    }

    @Test fun sheetRowsSlidersCollapsibleGroupAndRefreshInPlace() {
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        for (theme in listOf(ModernTheme.ID, ModernV2.ID)) {
            Ui.applyPreset(theme)
            var open = false; var picked = ""; var level = 10; var changes = 0
            val s = PlayerSheet(a, "Napisy", PlayerIcon.CC) {
                header("Sekcja")
                row("pl", "Polski", PlayerIcon.CC, selected = true) { picked = "pl" }
                row("rest", "Pozostałe napisy (2)", PlayerIcon.QUEUE, value = if (open) "▲" else "▼", close = false) { open = !open }
                if (open) { row("r0", "Niemiecki", indent = true) { picked = "de" }; row("r1", "Francuski", indent = true) { picked = "fr" } }
                slider("lvl", "Jasność", null, 0, 20, 5, level, { "$it" }) { level = it; changes++ }
                note("Uwaga")
            }.show()
            idle()
            assertSame(s, PlayerSheet.current); assertTrue(s.isShowing)
            assertEquals(listOf("pl", "rest", "lvl"), s.keys); assertEquals(listOf("Sekcja"), s.headers); assertTrue(s.row("pl")!!.selected)
            s.click("rest"); idle()
            assertTrue(s.isShowing); assertEquals(listOf("pl", "rest", "r0", "r1", "lvl"), s.keys); assertEquals("▲", s.row("rest")!!.value)
            s.arrow("lvl", true); s.arrow("lvl", true); s.arrow("lvl", true)          // 15, 20, (koniec zakresu)
            assertEquals(20, level); assertEquals(2, changes); assertEquals(20, s.sliderValue("lvl"))
            s.arrow("lvl", false); assertEquals(15, level)
            s.click("r1"); idle()
            assertEquals("fr", picked); assertFalse(s.isShowing); assertNull(PlayerSheet.current)
        }
    }
}
