package pl.iptv.tv.ui

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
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
import pl.iptv.tv.ui.theme.StartLogoView
import pl.iptv.tv.update.UpdateActivity
import pl.iptv.tv.update.Updater
import java.time.Duration

/**
 * (Po 7.45) Ekran aktualizacji – krok 4 „Co nowego” po instalacji (punkty zmian, wyraźne „OK zamyka”), sprawdzenie wersji
 * zaraz po ekranie zgody, logo startowe = ikona aplikacji.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V753UpdateNewsTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val U = Updater
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun saved(from: Long, notes: String, at: Long = System.currentTimeMillis()) =
        JSONObject().put("from", from).put("name", "7.45").put("notes", notes).put("at", at).toString()

    @Before fun setup() { Prefs.init(ctx); U.resetForTest(); Prefs.updateDone = ""; Prefs.language = "pl" }
    @After fun tearDown() { U.resetForTest(); Prefs.updateDone = ""; Prefs.language = "pl" }

    @Test fun notesBecomeAFewClearPointsInInterfaceLanguage() {
        val both = "Smoother dashboard: rows prepared ahead; Device tools (ADB) - compile. STube: look (Modern / Modern v2) for music. / Plynniejszy pulpit: rzedy z wyprzedzeniem. STube: wyglad (Nowoczesny / v2). Stremio: przelacznik."
        assertTrue(U.localized(both, polish = true).startsWith("Plynniejszy pulpit")); assertTrue(U.localized(both, polish = false).endsWith("for music."))
        assertEquals(listOf("Plynniejszy pulpit: rzedy z wyprzedzeniem", "STube: wyglad (Nowoczesny / v2)", "Stremio: przelacznik"), U.points(both))
        Prefs.language = "en"
        assertEquals(listOf("Smoother dashboard: rows prepared ahead", "Device tools (ADB) - compile", "STube: look (Modern / Modern v2) for music"), U.points(both))
        Prefs.language = "pl"
        assertEquals(listOf("Pierwsza zmiana", "Druga zmiana", "Trzecia"), U.points("Player 7.46: pierwsza zmiana;\n- druga zmiana.\n• trzecia"))
        assertEquals(U.POINTS_MAX, U.points((1..20).joinToString("; ") { "zmiana numer $it" }).size)
        val long = U.points("a".repeat(400)).single(); assertEquals(U.POINT_CHARS, long.length); assertTrue(long.endsWith("…"))
        assertTrue(U.points("").isEmpty())
    }

    @Test fun doneStateOnlyAfterRealUpdateAndAckClearsIt() {
        val code = U.currentCode(ctx)
        Prefs.updateDone = saved(code, "a; b")                    // instalacja nieudana – ta sama wersja
        U.loadDone(ctx); assertEquals(Updater.Stage.IDLE, U.state.value.stage)
        U.resetForTest(); Prefs.updateDone = saved(code - 1, "a; b", at = System.currentTimeMillis() - U.DONE_MAX_AGE_MS - 1)
        U.loadDone(ctx); assertEquals(Updater.Stage.IDLE, U.state.value.stage); assertEquals("", Prefs.updateDone)
        U.resetForTest(); Prefs.updateDone = saved(code - 1, "a; b")
        U.loadDone(ctx)
        val s = U.state.value
        assertEquals(Updater.Stage.DONE, s.stage); assertEquals("7.45", s.message); assertEquals(U.currentName(ctx), s.version); assertEquals("a; b", s.notes)
        U.ack(); assertEquals(Updater.Stage.IDLE, U.state.value.stage); assertEquals("", Prefs.updateDone)
    }

    @Test fun stepFourShowsChangesAndOkClosesTheScreen() {
        Prefs.updateDone = saved(U.currentCode(ctx) - 1, "Nowa sekcja pulpitu; Szybszy start kanalu; Poprawki Cast")
        U.loadDone(ctx)
        val c = Robolectric.buildActivity(UpdateActivity::class.java).setup(); val a = c.get(); idle()
        assertEquals(Updater.Stage.DONE, a.shownStage)
        val root = a.window.decorView
        val news = root.findViewWithTag<TextView>(UpdateActivity.TAG_NEWS); val hint = root.findViewWithTag<TextView>(UpdateActivity.TAG_OK_HINT)
        assertEquals(View.VISIBLE, news.visibility); assertEquals(View.VISIBLE, hint.visibility)
        assertEquals(UpdateActivity.OK_HINT, hint.text.toString())
        val text = news.text.toString()
        assertTrue(text.startsWith(UpdateActivity.NEWS_TITLE)); assertEquals(3, text.lines().count { it.startsWith("•") }); assertTrue(text.contains("•  Szybszy start kanalu"))
        val ok = root.findViewWithTag<TextView>(UpdateActivity.TAG_PRIMARY)
        assertEquals(View.VISIBLE, ok.visibility); assertEquals(UpdateActivity.BTN_OK, ok.text.toString())
        assertEquals(View.GONE, root.findViewWithTag<View>(UpdateActivity.TAG_SECONDARY).visibility)
        ok.performClick(); idle()
        assertTrue(a.isFinishing); assertEquals(Updater.Stage.IDLE, U.state.value.stage); assertEquals("", Prefs.updateDone)
    }

    @Test fun backAlsoClosesStepFourAndEmptyNotesGetPlainText() {
        Prefs.updateDone = saved(U.currentCode(ctx) - 1, "")
        U.loadDone(ctx)
        val a = Robolectric.buildActivity(UpdateActivity::class.java).setup().get(); idle()
        assertEquals(UpdateActivity.NEWS_NONE, a.window.decorView.findViewWithTag<TextView>(UpdateActivity.TAG_NEWS).text.toString())
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)); idle()
        assertTrue(a.isFinishing); assertEquals("", Prefs.updateDone)
    }

    @Test fun firstRunCheckNeedsScreenAndStartLogoIsTheAppIcon() {
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).get()
        U.firstRunCheck(a); assertEquals(0, U.firstRunChecks)       // bez ekranu postępu (testy) – nic
        for (theme in listOf(ModernV2.ID, ModernTheme.ID)) { Ui.applyPreset(theme); assertTrue(StartLogoView(a).usesAppIcon) }
        assertEquals(0xFF2F80ED.toInt(), StartLogoView.ICON_COLOR)
    }
}
