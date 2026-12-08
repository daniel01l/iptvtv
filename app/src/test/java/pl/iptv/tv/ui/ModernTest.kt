package pl.iptv.tv.ui

import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StubeDatabase
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.WatchProgress
import pl.iptv.tv.data.X25Store
import java.time.Duration

/** Motyw Nowoczesny (7.0): preset, tło, zaznaczenie, panele nakładkowe, ekran główny w Compose (pasek ikon, hero, rzędy). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class ModernTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private var frameView: android.view.View? = null
    private val frameCanvas by lazy { android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888)) }
    private fun idle(ms: Long = 200) {
        repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 3 + 1)); frameView?.let { v -> v.measure(android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1920, 1080); v.draw(frameCanvas) } }
    }
    /** Czeka na pracę w tle (wczytanie aplikacji, treść sekcji): najwyżej 4 s czasu rzeczywistego – zimna maszyna nie mieściła się w dawnych ~0,3 s. */
    private fun waitFor(cond: () -> Boolean) {
        val end = System.nanoTime() + 4_000_000_000L
        while (System.nanoTime() < end) { idle(100); Thread.sleep(5); if (cond()) return }
    }
    private lateinit var db: StubeDatabase

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build()
            .also { it.openHelper.writableDatabase }   // otwarta od razu – zamknięcie w tearDown nie trafia na otwieranie w tle (zakleszczenie Room)
        StubeHistory.useDatabase(db); X25Store.clearCache()
        Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("start_layout"); StartLayout.resetForTest(); StartCustomizeUi.shown?.dismiss(); StartEditMode.close()
        Prefs.modernHome = true; Prefs.modernOverlay = true
        Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
    }

    /** Pulpity otwarte w teście – zamykane w tearDown (pozostawiony ekran reagował na zmianę motywu następnego testu i zabierał kursor kolejnemu). */
    private val homes = ArrayList<org.robolectric.android.controller.ActivityController<ModernHomeActivity>>()

    @After fun tearDown() {
        homes.forEach { c -> runCatching { c.pause().stop().destroy() } }; homes.clear(); runCatching { idle() }
        frameView = null; X25Theme.launcherForTest = null; X25Theme.launcherHome = false
        Prefs.modernHome = true; Prefs.modernOverlay = true; Prefs.lowPerf = false
        Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false; StubeHistory.useDatabase(null); db.close()
    }

    // ---------------- motyw ----------------

    @Test fun presetSurfaceFocusAndBackdrop() {
        assertTrue(ModernTheme.active); assertEquals(Ui.S_MODERN, Ui.surface)
        // (7.27) jedyny motyw: Nowoczesny (Klasyczny dekoder, Xbox, X25 i PS5 – docs/archiwum_motywy/)
        assertEquals(listOf("modern", ModernV2.ID), Ui.PRESETS.map { it.id })   // (v2) + Nowoczesny v2
        assertEquals("Nowoczesny", Ui.PRESETS.first().name)
        // bez nazw zewnętrznych serwisów w motywie
        for (p in Ui.PRESETS) assertFalse(p.name, p.name.contains("VOD", true) || p.name.contains("TVP", true))
        assertTrue(Ui.geo.blur > 0 && Ui.geo.zoomMax > 0.05f)
        // tło: same cieniowania (bez bitmapy), rysowane na całym ekranie
        val bg = Ui.bgDrawable()
        assertTrue(bg is ModernBackdrop)
        bg.setBounds(0, 0, 1920, 1080)
        val bmp = android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888)
        bg.draw(android.graphics.Canvas(bmp))
        assertEquals(android.graphics.PixelFormat.OPAQUE, @Suppress("DEPRECATION") bg.opacity)
        // ciemne tło, niebieskie zaznaczenie z białym tekstem
        assertTrue(android.graphics.Color.red(Ui.bg) < 0x20 && android.graphics.Color.blue(Ui.accent) > 0xC0)
        assertEquals(android.graphics.Color.WHITE, Ui.focusText)
        Prefs.lowPerf = false
        assertTrue(Ui.focusedBg() is android.graphics.drawable.LayerDrawable)
        Prefs.lowPerf = true
        assertTrue(Ui.focusedBg() is android.graphics.drawable.GradientDrawable)
        Prefs.lowPerf = false
        Prefs.remove("info_style"); assertEquals(0, Ui.infoStyle)
    }

    @Test fun menusAsOverlayPanelAndPillButtons() {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get(); idle()
        val menu = Ui.dialog(a).setTitle("Menu").setItems(arrayOf("A", "B", "C")) { _, _ -> }.show(); idle()
        assertTrue(ModernTheme.isOverlay(menu))
        val w = menu.window!!.attributes
        assertEquals(Gravity.END or Gravity.TOP, w.gravity)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, w.height)
        menu.dismiss()
        // komunikat – okno na środku, przyciski-kapsuły: zaznaczony z białym tekstem
        val msg = Ui.dialog(a).setTitle("Pytanie").setMessage("Na pewno?").setPositiveButton("Tak", null).setNegativeButton("Nie", null).show(); idle()
        assertFalse(ModernTheme.isOverlay(msg))
        assertNotEquals(ViewGroup.LayoutParams.MATCH_PARENT, msg.window!!.attributes.height)
        val b = msg.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        assertEquals(android.graphics.Color.WHITE, b.textColors.getColorForState(intArrayOf(android.R.attr.state_focused), 0))
        msg.dismiss()
        Prefs.modernOverlay = false
        val m2 = Ui.dialog(a).setTitle("Menu 2").setItems(arrayOf("A")) { _, _ -> }.show(); idle()
        assertFalse(ModernTheme.isOverlay(m2)); m2.dismiss()
    }

    @Test fun homeScreenRouting() {
        assertTrue(ModernTheme.homeOn); assertTrue(X25Theme.dashboardOn)
        assertEquals(ModernHomeActivity::class.java.name, X25Theme.dashboardIntent(ctx).component?.className)
        // lista kanałów przy starcie otwiera ekran główny Nowoczesny
        val m = Robolectric.buildActivity(MainActivity::class.java).setup(); idle()
        val started = generateSequence { shadowOf(m.get()).nextStartedActivity }.map { it.component?.className }.toList()
        assertTrue(started.toString(), ModernHomeActivity::class.java.name in started)
        // bez ekranu startowego – zwykła lista kanałów; tryb launchera – i tak ekran główny Nowoczesny
        Prefs.modernHome = false
        assertFalse(X25Theme.dashboardOn)
        X25Theme.launcherForTest = true; X25Theme.refreshLauncher(ctx)
        assertTrue(ModernTheme.homeOn)
        assertEquals(ModernHomeActivity::class.java.name, X25Theme.dashboardIntent(ctx).component?.className)
        X25Theme.launcherForTest = false; X25Theme.refreshLauncher(ctx); Prefs.modernHome = true
    }

    /** (7.27) Zapisany motyw usunięty z aplikacji → Nowoczesny, bez zmiany pozostałych ustawień. */
    @Test fun removedThemesFallBackToModernKeepingOtherSettings() {
        for (old in listOf("classic", "xbox", "x25", "ps5dash", "ps5")) {
            Prefs.theme = old; Prefs.mainLayout = if (old == "xbox") Ui.LAYOUT_CARDS else 0
            Prefs.zapDelayMs = 300; Prefs.modernOverlay = false
            assertEquals(old, ModernTheme.ID, Ui.preset.id)                 // odczyt – od razu Nowoczesny, bez błędu
            assertTrue(old, Ui.migrateRemovedThemes())
            assertEquals(ModernTheme.ID, Prefs.theme); assertEquals(0, Prefs.mainLayout)
            assertEquals(300, Prefs.zapDelayMs); assertFalse(Prefs.modernOverlay)   // inne ustawienia bez zmian
            assertFalse(Ui.migrateRemovedThemes())                            // drugi raz – nic
        }
        Prefs.modernOverlay = true
    }

    // ---------------- ekran główny (Compose) ----------------

    private fun home(): ModernHomeActivity {
        val c = Robolectric.buildActivity(ModernHomeActivity::class.java).setup().visible()
        homes += c
        c.windowFocusChanged(true)
        frameView = c.get().window.decorView
        waitFor { c.get().focusedKey != null }
        return c.get()
    }

    private fun key(a: android.app.Activity, code: Int) {
        val t = android.os.SystemClock.uptimeMillis()
        a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        a.dispatchKeyEvent(KeyEvent(t, t + 50, KeyEvent.ACTION_UP, code, 0))
        idle()
    }

    /** (Po 7.40) Start = pulpit launchera: pasek stanu, ulubione aplikacje, filtry, sekcja systemowa; kursor nigdy nie ginie. */
    @Test fun railStatusBarAndLauncherRowsWithFocusThatNeverGetsLost() {
        val a = home()
        // bez aplikacji na urządzeniu testowym: wejście na „Dodaj aplikację” (pierwszy kafelek rzędu ulubionych)
        val add = "r:${StartLayout.FAV}|${StartScreen.ADD_KEY}"
        waitFor { a.focusedKey == add }
        assertEquals(add, a.focusedKey)
        assertEquals(listOf(StartLayout.FAV, StartLayout.APPS, StartLayout.SYSTEM), a.startScreen.sectionIds)
        // ▼ – filtry „Wszystkie aplikacje”, ▼ – sekcja systemowa; ▲ ▲ – z powrotem ten sam kafelek
        key(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:${StartLayout.APPS}|f:"))
        // (po 7.46) siatka ma wbudowane moduły (Galeria, Przeglądarka, Pliki…) – ▼ przez wiersze siatki do sekcji systemowej
        var downs = 1
        while (!a.focusedKey!!.startsWith("r:${StartLayout.SYSTEM}|") && downs < 8) {
            key(a, KeyEvent.KEYCODE_DPAD_DOWN); downs++
            assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:${StartLayout.APPS}|") || a.focusedKey!!.startsWith("r:${StartLayout.SYSTEM}|"))
        }
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:${StartLayout.SYSTEM}|"))
        repeat(downs) { key(a, KeyEvent.KEYCODE_DPAD_UP) }
        assertEquals(add, a.focusedKey)
        // ▲ – pasek stanu (klucze „h:”), kolejne ▲ nie gubi fokusu
        key(a, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("h:"))
        key(a, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue("▲ nad paskiem stanu nie gubi fokusu", a.focusedKey!!.startsWith("h:"))
        key(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(add, a.focusedKey)
        // ◄ z pierwszej kolumny – pasek ikon (rozwinięty, bieżąca sekcja)
        key(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("nav:s0", a.focusedKey); assertTrue(a.railOpenNow)
        // OK na Domku – kursor na pierwszy kafelek pulpitu
        key(a, KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor { a.focusedKey == add }
        assertEquals(add, a.focusedKey); assertFalse(a.railOpenNow)
        key(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("nav:s0", a.focusedKey)
        // ▼ – zaznaczenie „Na żywo”: podgląd sekcji (fokus zostaje w pasku); OK – od razu ekran Live TV
        key(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("nav:s1", a.focusedKey)
        idle(400)
        assertEquals(1, a.sectionNow)
        generateSequence { shadowOf(a).nextStartedActivity }.toList()
        key(a, KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(MainActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
        assertEquals("nav:s1", a.focusedKey)
        // WSTECZ z paska – wyjście
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue(a.isFinishing)
    }

    @Test fun railTapFirstActivatesCategoryThenOpensIt() {
        // 7.23: pierwsze stuknięcie – tylko aktywacja kategorii na pulpicie, drugie na aktywnej – wejście w jej ekran
        val a = home()
        generateSequence { shadowOf(a).nextStartedActivity }.toList()
        assertEquals(0, a.sectionNow)
        a.railTap(2); idle()
        assertEquals(2, a.sectionNow); assertEquals(1, a.railTaps)
        assertNull(shadowOf(a).nextStartedActivity)
        a.railTap(2); idle()
        assertEquals(STubeActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
        // inna kategoria – znowu najpierw aktywacja; Start: aktywacja, potem kursor na rzędach
        a.railTap(3); idle()
        assertEquals(3, a.sectionNow); assertNull(shadowOf(a).nextStartedActivity)
        a.railTap(0); idle()
        assertEquals(0, a.sectionNow); assertEquals(3, a.railTaps)
        a.railTap(0); waitFor { a.focusedKey?.startsWith("r:") == true }
        assertTrue(a.focusedKey!!.startsWith("r:") || a.focusedKey!!.startsWith("h:"))
        assertEquals(DashboardRail.Tap.ACTIVATE, DashboardRail.tap(active = 1, target = 4))
        assertEquals(DashboardRail.Tap.OPEN, DashboardRail.tap(active = 4, target = 4))
    }

    /** (Po 7.40) Sekcje treści dodawane z kreatora: zapis, kolejność, usuwanie; treść z tych samych danych co zakładki. */
    @Test fun startSectionsCanBeAddedMovedAndRemoved() {
        runBlocking { StubeHistory.flush(WatchProgress("v1", "Film 1", "Kanał", positionMs = 300_000, durationMs = 1_200_000, updatedAt = 1)) }
        val a = home()
        val s = StartLayout.add(StartLayout.MACROS)!!; a.startScreen.layoutChanged(s.id); idle()
        assertEquals(s.id, a.startScreen.sectionIds.last())
        waitFor { a.startScreen.content.rows[s.id] != null }
        assertTrue(a.startScreen.content.rows[s.id]!!.items.isNotEmpty())
        // w górę o jedno miejsce; zapis przetrwa odczyt z ustawień
        assertTrue(StartLayout.move(s.id, -1)); a.startScreen.layoutChanged(s.id); idle()
        assertEquals(listOf(StartLayout.FAV, StartLayout.APPS, s.id, StartLayout.SYSTEM), a.startScreen.sectionIds)
        StartLayout.resetForTest()
        assertEquals(listOf(StartLayout.FAV, StartLayout.APPS, s.id, StartLayout.SYSTEM), StartLayout.sections().map { it.id })
        // (Po 7.45) „Szybkie akcje” – kilka sekcji (np. karty i przyciski); usunięcie czyści rząd
        assertTrue(StartLayout.canAdd(StartLayout.MACROS))
        StartLayout.remove(s.id); a.startScreen.layoutChanged(); idle()
        waitFor { a.startScreen.content.rows[s.id] == null }
        assertNull(a.startScreen.content.rows[s.id])
        assertNotNull(a.focusedKey)
        // dawne rzędy Startu nie są już jego stałą treścią – próg „Ostatnio oglądane” bez zmian
        assertEquals(10_000L, PlayerActivity.recentAfterMs())
    }

    @Test fun heldArrowMovesFocusAtSteadyPace() {
        // 7.3: przytrzymana strzałka – równe tempo (powtórzenia pilota co 20 ms nie zalewają przewijania)
        val a = home()
        val t = android.os.SystemClock.uptimeMillis()
        // naciśnięcie + 10 powtórzeń co 20 ms (200 ms): przechodzą tylko te co ≥ 85 ms (2), reszta pominięta
        a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0))
        for (i in 1..10) a.dispatchKeyEvent(KeyEvent(t, t + i * 20L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, i))
        a.dispatchKeyEvent(KeyEvent(t, t + 220, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN, 0)); idle()
        assertEquals(8, a.navRepeatsDropped)
        assertNotNull("fokus nie zgubiony", a.focusedKey)
        // pojedyncze naciśnięcia – bez opóźnień
        val t2 = t + 1000
        a.dispatchKeyEvent(KeyEvent(t2, t2, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP, 0))
        a.dispatchKeyEvent(KeyEvent(t2, t2 + 10, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP, 0)); idle()
        assertEquals(8, a.navRepeatsDropped)
    }

    /** (Po 7.40) Pasek stanu: sieć → ustawienia Wi-Fi systemu, „Dostosuj” → okno zarządzania sekcjami. */
    @Test fun statusBarChipsOpenSystemSettingsAndCustomizeWindow() {
        // ekran Wi-Fi systemu „istnieje” na urządzeniu testowym
        shadowOf(ctx.packageManager).addResolveInfoForIntent(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS), android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply { packageName = "com.android.settings"; name = "S" } })
        val a = home()
        waitFor { a.focusedKey?.startsWith("r:") == true }
        key(a, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("h:"))     // pigułka nad kafelkiem (geometria)
        a.requestFocusKey(ModernHomeActivity.HERO_PLAY); waitFor { a.focusedKey == ModernHomeActivity.HERO_PLAY }
        assertEquals(ModernHomeActivity.HERO_PLAY, a.focusedKey)
        generateSequence { shadowOf(a).nextStartedActivity }.toList()
        key(a, KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(android.provider.Settings.ACTION_WIFI_SETTINGS, shadowOf(a).nextStartedActivity?.action)
        repeat(4) { key(a, KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertEquals(StartScreen.KEY_CUSTOMIZE, a.focusedKey)
        key(a, KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(StartEditMode.shown)      // (Tryb Edycji Pulpitu) ikona „Edytuj pulpit” otwiera panel edycji na żywo
        StartEditMode.close(); idle()
    }

    @Test fun profileOptionsPanelSwitchesAndThemeChange() {
        val a = home()
        key(a, KeyEvent.KEYCODE_MENU)
        assertTrue(a.optionsOpen)
        assertTrue(a.optionLabels.containsAll(listOf("Ekran główny przy starcie", "Menu jako panel nakładkowy", ModernHomeActivity.OPTION_STREMIO)))
        assertFalse(a.optionLabels.any { it.contains("PS5") || it.contains("X25") })
        a.clickOption("Menu jako panel nakładkowy"); idle()
        assertFalse(Prefs.modernOverlay)
        a.clickOption("Menu jako panel nakładkowy"); idle()
        assertTrue(Prefs.modernOverlay)
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertFalse(a.optionsOpen)
        waitFor { a.focusedKey != null }
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:") || a.focusedKey!!.startsWith("h:"))
    }

    @Test @Config(qualifiers = "w890dp-h400dp-land-xxhdpi") fun compactOnLowLandscapeScreen() {
        runBlocking { StubeHistory.flush(WatchProgress("v1", "Film 1", "Kanał", positionMs = 300_000, durationMs = 1_200_000, updatedAt = 1)) }
        val a = home()
        assertTrue(a.dimsNow.compact)
        waitFor { a.focusedKey?.startsWith("r:") == true }
        key(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:${StartLayout.APPS}|"))
        repeat(8) { if (!a.focusedKey!!.startsWith("r:${StartLayout.SYSTEM}|")) key(a, KeyEvent.KEYCODE_DPAD_DOWN) }
        assertTrue(a.focusedKey, a.focusedKey!!.startsWith("r:${StartLayout.SYSTEM}|"))
    }
}
