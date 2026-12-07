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
 * (Po 7.45) Pulpit Start: sekcja „Widżety” (zegar cyfrowy i analogowy, data, pogoda, teraz gra, teraz w TV, stan urządzenia,
 * sieć, najbliższe wydarzenie) w siedmiu stylach i „Szybkie akcje” jako przyciski w sześciu wyglądach z nowymi akcjami.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V762StartWidgetsTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 150) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun waitFor(cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < end) { androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); idle(100); Thread.sleep(5); if (cond()) return true }
        return cond()
    }
    private lateinit var db: StubeDatabase
    private val homes = ArrayList<org.robolectric.android.controller.ActivityController<ModernHomeActivity>>()

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
        StubeHistory.useDatabase(db); X25Store.clearCache()
        Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("start_layout"); StartLayout.resetForTest(); StartEditMode.close()
        Prefs.modernHome = true; Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
        StartSystem.statusForTest = StartSystem.Status(net = StartSystem.NET_WIFI, netName = "Dom", ramFree = 1L shl 30, ramTotal = 4L shl 30, diskFree = 8L shl 30, diskTotal = 32L shl 30)
    }
    @After fun tearDown() {
        StartEditMode.close(); CardSheet.shownActions?.dismiss()
        homes.forEach { c -> runCatching { c.pause().stop().destroy() } }; homes.clear(); runCatching { idle() }
        StartSystem.statusForTest = null
        Prefs.remove("start_layout"); StartLayout.resetForTest(); StubeHistory.useDatabase(null); db.close()
    }
    private fun home(): ModernHomeActivity {
        val c = Robolectric.buildActivity(ModernHomeActivity::class.java).setup().visible(); homes += c
        c.windowFocusChanged(true); idle(300)
        return c.get()
    }

    @Test fun widgetAndButtonStylesAreSavedAndPresetsCarryThem() {
        val w = StartLayout.add(StartLayout.WIDGETS)!!
        assertEquals(StartLayout.WIDGET_DEFAULT, StartLayout.itemsOf(w))
        StartLayout.setStyle(w.id) { it.copy(widget = StartLayout.WL_NEON) }
        val m = StartLayout.add(StartLayout.MACROS)!!
        StartLayout.setStyle(m.id) { it.copy(btn = StartLayout.BTN_COLOR) }
        // ponowny odczyt z zapisu
        StartLayout.resetForTest()
        assertEquals(StartLayout.WL_NEON, StartLayout.section(w.id)!!.style.widget)
        assertEquals(StartLayout.BTN_COLOR, StartLayout.section(m.id)!!.style.btn)
        assertTrue(StartLayout.DEFAULT_STYLE.widget == StartLayout.WL_GLASS && StartLayout.DEFAULT_STYLE.btn == StartLayout.BTN_CARDS)
        // gotowe warianty: zegar analogowy z neonem, przyciski okrągłe z nowymi akcjami; kilka sekcji akcji i widżetów
        val clock = StartLayout.KINDS.first { it.key == "widgets:clock" }
        assertEquals(StartLayout.WL_NEON, clock.style?.widget); assertTrue(StartLayout.W_ACLOCK in clock.preset)
        val buttons = StartLayout.KINDS.first { it.key == "macros:buttons" }
        assertEquals(StartLayout.BTN_ROUND, buttons.style?.btn)
        assertTrue(StartLayout.canAdd(StartLayout.MACROS) && StartLayout.canAdd(StartLayout.WIDGETS))
        for (a in listOf("search", "reminders", "recordings", "editor", "random", "boost", "sleep", "wifi", "bt", "update", "editstart"))
            assertNotEquals(a, StartLayout.macroLabel(StartLayout.MACRO_ACT + a).removePrefix(StartLayout.MACRO_ACT))
        assertEquals(StartLayout.WIDGET_ITEMS.size, StartLayout.WIDGET_ITEMS.map { it.first }.distinct().size)
    }

    @Test fun widgetsAndButtonsDrawInEveryStyleAndRunActions() {
        val w = StartLayout.add(StartLayout.WIDGETS, items = StartLayout.WIDGET_ITEMS.map { it.first })!!
        val m = StartLayout.add(StartLayout.MACROS, items = listOf("wifi", "bt", "search", "random", "editstart").map { StartLayout.MACRO_ACT + it })!!
        StartLayout.setStyle(m.id) { it.copy(btn = StartLayout.BTN_ROUND) }
        StartLayout.move(m.id, -1000); StartLayout.move(w.id, -1000)
        val a = home()
        val wKey = "r:${w.id}|w:${StartLayout.W_CLOCK}"
        assertTrue("widżet zegara na pulpicie: ${a.attachedKeys.filter { it.startsWith("r:") }}", waitFor { wKey in a.attachedKeys })
        // każdy styl widżetów i każdy wygląd przycisków – bez awarii, kafelki zostają
        for (look in StartLayout.WIDGET_LOOKS.indices) {
            StartLayout.setStyle(w.id) { it.copy(widget = look) }; idle()
            assertTrue("styl $look", wKey in a.attachedKeys)
        }
        // przyciski: kafelki akcji wczytane (rysowanie rzędów treści nie jest odświeżane w Robolectric – akcja wywołana wprost)
        assertTrue(waitFor { a.startScreen.content.rows[m.id] != null })
        val tiles = a.startScreen.content.rows[m.id]!!.items.filterIsInstance<StartContent.TileItem>().map { it.tile }
        assertEquals(listOf("a:m:wifi", "a:m:bt", "a:m:search", "a:m:random", "a:m:editstart"), tiles.map { it.key })
        for (b in StartLayout.BUTTON_LOOKS.indices) { StartLayout.setStyle(m.id) { it.copy(btn = b) }; idle() }
        shadowOf(a).clearNextStartedActivities()
        tiles.first { it.key == "a:m:search" }.run(); idle()
        assertEquals(SearchActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
        // OK na kartce z datą – okno dnia z kalendarza
        CardSheet.shownActions?.dismiss()
        val net = "r:${w.id}|w:${StartLayout.W_DATE}"
        a.requestFocusKey(net); assertTrue(waitFor { a.focusedKey == net })
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)); idle()
        waitFor { CardSheet.shownActions?.isShowing == true }
        assertTrue("okno dnia", CardSheet.shownActions?.isShowing == true)
    }

    @Test fun editPanelChangesWidgetStyleItemsAndButtonLook() {
        val w = StartLayout.add(StartLayout.WIDGETS)!!
        StartLayout.setStyle(w.id) { it.copy(layout = StartLayout.LAYOUT_GRID, columns = 3, widget = StartLayout.WL_PAPER) }; StartLayout.move(w.id, -1000)
        val m = StartLayout.add(StartLayout.MACROS)!!
        val a = home()
        // siatka widżetów (3 kolumny)
        assertTrue(a.attachedKeys.toString(), waitFor { "r:${w.id}|w:${StartLayout.W_CLOCK}" in a.attachedKeys })
        StartEditMode.open(a, w.id); idle()
        assertTrue("wlook" in StartEditMode.rowKeys && "items" in StartEditMode.rowKeys)
        StartEditMode.arrow("wlook", false); idle()
        assertEquals(StartLayout.WL_OUTLINE, StartLayout.section(w.id)!!.style.widget)
        StartEditMode.close(); idle()
        StartEditMode.open(a, m.id); idle()
        assertTrue("btnlook" in StartEditMode.rowKeys)
        StartEditMode.arrow("btnlook", false); idle()
        assertEquals(StartLayout.BUTTON_LOOKS.size - 1, StartLayout.section(m.id)!!.style.btn)
    }
}
