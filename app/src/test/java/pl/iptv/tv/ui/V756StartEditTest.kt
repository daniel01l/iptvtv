package pl.iptv.tv.ui

import android.os.Looper
import android.view.KeyEvent
import androidx.room.Room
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
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StubeDatabase
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.X25Store
import java.time.Duration

/**
 * (Po 7.45) Tryb Edycji Pulpitu: każde ustawienie każdego rodzaju sekcji da się zmienić strzałkami / OK, a „Szybkie akcje” mają
 * listę elementów jak inne sekcje (wybór akcji, kolejność, usuwanie – dawniej stały zestaw kafelków).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V756StartEditTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 150) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private lateinit var db: StubeDatabase
    private val homes = ArrayList<org.robolectric.android.controller.ActivityController<ModernHomeActivity>>()

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
        StubeHistory.useDatabase(db); X25Store.clearCache()
        Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("start_layout"); StartLayout.resetForTest(); StartEditMode.close()
        Prefs.modernHome = true; Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
    }
    @After fun tearDown() {
        StartEditMode.close(); CardSheet.shownActions?.dismiss()
        homes.forEach { c -> runCatching { c.pause().stop().destroy() } }; homes.clear(); runCatching { idle() }
        Prefs.remove("start_layout"); StartLayout.resetForTest(); StubeHistory.useDatabase(null); db.close()
    }
    private fun home(): ModernHomeActivity {
        val c = Robolectric.buildActivity(ModernHomeActivity::class.java).setup().visible(); homes += c
        c.windowFocusChanged(true); idle(300)
        return c.get()
    }

    private val CHOICES = listOf("vis", "scale", "cover", "shape", "ratio", "layout", "labels", "alpha", "gap", "focus", "head", "dot", "max")

    @Test fun everySettingOfEverySectionKindChanges() {
        val a = home()
        val problems = ArrayList<String>()
        val types = (StartLayout.DEFAULT.map { it.type } + StartLayout.KINDS.map { it.type }).distinct()
        assertTrue(StartLayout.MACROS in types)
        for (type in types) {
            val s = StartLayout.sections().firstOrNull { it.type == type } ?: StartLayout.add(type) ?: run { problems += "$type: nie da się dodać"; null } ?: continue
            idle()
            try {
                StartEditMode.open(a, s.id); idle()
                val keys = StartEditMode.rowKeys
                if ("remove" !in keys) problems += "$type: brak strony sekcji ($keys)"
                for (k in CHOICES.filter { it in keys }) for (right in listOf(true, false, false)) {
                    val before = StartLayout.section(s.id)
                    StartEditMode.arrow(k, right); idle()
                    if (before == StartLayout.section(s.id)) problems += "$type/$k ${if (right) "►" else "◄"}: bez zmiany"
                    if (k !in StartEditMode.rowKeys) problems += "$type/$k: wiersz zniknął"
                }
                // klawisz pilota na wierszu z kursorem: zmiana w miejscu, kursor zostaje
                val d = StartEditMode.shown!!
                d.window!!.decorView.findViewWithTag<android.view.View>(StartEditMode.TAG + "head")?.requestFocus(); idle()
                val b = StartLayout.section(s.id)
                d.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)); d.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT)); idle()
                if (b == StartLayout.section(s.id)) problems += "$type/head klawisz ►: bez zmiany (fokus ${StartEditMode.focusedRow})"
                else if (StartEditMode.focusedRow != "head") problems += "$type/head: kursor uciekł na ${StartEditMode.focusedRow}"
                if (StartLayout.hasOwnItems(s)) { StartEditMode.click("items"); idle(); if ("pick" !in StartEditMode.rowKeys) problems += "$type: brak strony elementów (${StartEditMode.rowKeys})" }
            } catch (e: Throwable) { problems += "$type: wyjątek $e @ ${e.stackTrace.take(4).joinToString(" | ")}" }
            StartEditMode.close(); idle()
            if (StartLayout.DEFAULT.none { it.type == type }) { StartLayout.remove(s.id); idle() }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test fun quickActionsHaveEditableItemsLikeOtherSections() {
        val L = StartLayout
        // dawny zapis (kanały w źródle) – ten sam zestaw i kolejność co przed zmianą
        val legacy = StartLayout.Section("x", L.MACROS, L.keysArg(listOf("tvp1", "tvn")))
        assertEquals(listOf("m:last", "c:tvp1", "c:tvn", "m:fav", "m:music", "m:video", "m:resume", "m:guide"), L.macroItems(legacy))
        assertEquals("Ostatni kanał", L.macroLabel("m:last")); assertEquals("TVP 1", L.macroLabel("c:tvp1") { "TVP 1" }); assertEquals("tvn", L.macroLabel("c:tvn"))
        assertEquals(L.MACRO_ITEMS.size, L.MACRO_ITEMS.map { it.first }.toSet().size); assertTrue(L.MACRO_ITEMS.map { it.first }.containsAll(L.MACRO_DEFAULT))

        val a = home()
        val s = L.add(L.MACROS)!!; idle()
        assertTrue(L.hasOwnItems(s))
        StartEditMode.open(a, s.id); idle()
        assertFalse("source" in StartEditMode.rowKeys); assertTrue("items" in StartEditMode.rowKeys)
        StartEditMode.click("items"); idle()
        assertEquals(listOf("pick", "i:m:last", "i:m:fav", "i:m:music", "i:m:video", "i:m:resume", "i:m:guide"), StartEditMode.rowKeys)
        // ◄ ► zmienia kolejność – zapis w elementach sekcji
        StartEditMode.arrow("i:m:guide", false); idle()
        assertEquals(listOf("m:last", "m:fav", "m:music", "m:video", "m:guide", "m:resume"), L.section(s.id)!!.items)
        // strona elementu: na początek, usuń
        StartEditMode.click("i:m:guide"); idle(); StartEditMode.click("first"); idle()
        assertEquals("m:guide", L.itemsOf(L.section(s.id)!!).first())
        StartEditMode.click("remove"); idle()
        assertFalse("m:guide" in L.itemsOf(L.section(s.id)!!)); assertTrue("pick" in StartEditMode.rowKeys)          // powrót na listę elementów
        // „Wybierz elementy” – okno z akcjami i kanałami
        StartEditMode.click("pick"); idle()
        assertEquals(listOf("acts", "channels"), StartCustomizeUi.lastMacroPick.map { it.key })
        CardSheet.shownActions?.dismiss(); idle()
        // nowe akcje i kanały z listy
        L.setItems(s.id, listOf("m:stube", "c:tvp1", "m:settings")); idle()
        assertEquals(listOf("pick", "i:m:stube", "i:c:tvp1", "i:m:settings"), StartEditMode.rowKeys)
        // ostatniego elementu nie da się usunąć (pusta lista = zestaw domyślny)
        L.setItems(s.id, listOf("m:stube")); idle()
        StartEditMode.click("i:m:stube"); idle(); StartEditMode.click("remove"); idle()
        assertEquals(listOf("m:stube"), L.section(s.id)!!.items)
        // zapis przetrwa odczyt z ustawień
        L.resetForTest(); assertEquals(listOf("m:stube"), L.section(s.id)!!.items)
    }
}
