package pl.iptv.tv.ui

import android.content.Intent
import android.os.Looper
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
import pl.iptv.tv.HomeActivity
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StartActions
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.data.StubeDatabase
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.X25Store
import java.time.Duration

/**
 * (Po 7.45) Ustawienia → Pilot: HOME naciśnięty, gdy sekcja Start pulpitu jest już na ekranie, otwiera ekran akcji startowej
 * – wprost z pulpitu; z innej sekcji / przy wyłączonej opcji / przy akcji „Pulpit” – jak dotąd.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V757HomeAgainTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val H = HomeAgain
    private lateinit var db: StubeDatabase
    private val homes = ArrayList<org.robolectric.android.controller.ActivityController<ModernHomeActivity>>()
    private val opened = ArrayList<Intent>()
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
        StubeHistory.useDatabase(db); X25Store.clearCache()
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("start_layout"); StartLayout.resetForTest()
        Prefs.modernHome = true; Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
        X25Theme.launcherForTest = true; X25Theme.refreshLauncher(ctx)
        H.resetForTest(); H.launcher = { _, i -> opened += i }
        HomeActivity.resetForTest(); LauncherOverride.resetForTest()
        Prefs.homeAgainStart = true; Prefs.startAction = StartActions.STUBE
    }

    @After fun tearDown() {
        homes.forEach { c -> runCatching { c.pause().stop().destroy() } }; homes.clear(); runCatching { idle() }
        H.resetForTest(); Prefs.homeAgainStart = false; Prefs.startAction = StartActions.LIST
        HomeActivity.resetForTest(); LauncherOverride.resetForTest()
        X25Theme.launcherForTest = null; X25Theme.launcherHome = false
        StubeHistory.useDatabase(null); db.close()
    }

    private fun dashboard(): org.robolectric.android.controller.ActivityController<ModernHomeActivity> =
        Robolectric.buildActivity(ModernHomeActivity::class.java).setup().also { homes += it; idle() }

    @Test fun ruleNeedsOptionStartSectionAndAnotherScreen() {
        assertTrue(H.due(true, true, StartActions.LAST_CHANNEL))
        assertFalse(H.due(false, true, StartActions.LAST_CHANNEL))
        assertFalse(H.due(true, false, StartActions.LAST_CHANNEL))
        assertFalse(H.due(true, true, StartActions.DASHBOARD))
        assertFalse(Prefs.also { it.remove("home_again_start") }.homeAgainStart)      // domyślnie wyłączone
    }

    @Test fun startActionScreensOpenDirectly() {
        val a = dashboard().get()
        fun cls(action: Int, full: Boolean = true) = H.intentFor(a, action, full)?.component?.className
        assertEquals(STubeActivity::class.java.name, cls(StartActions.STUBE))
        assertEquals(StremioActivity::class.java.name, cls(StartActions.STREMIO))
        assertNull(cls(StartActions.STUBE, full = false)); assertNull(cls(StartActions.STREMIO, full = false))
        assertEquals(GuideActivity::class.java.name, cls(StartActions.GUIDE))
        assertEquals(SettingsActivity::class.java.name, cls(StartActions.SETTINGS))
        assertEquals(AppLibraryActivity::class.java.name, cls(StartActions.APPS))
        assertNull(cls(StartActions.DASHBOARD))
        // lista kanałów: bez powrotu na pulpit i bez ponownej akcji startowej
        val list = H.intentFor(a, StartActions.LIST)!!
        assertEquals(MainActivity::class.java.name, list.component?.className)
        assertTrue(list.getBooleanExtra(MainActivity.EXTRA_FROM_DASHBOARD, false)); assertFalse(list.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false))
        // brak kanału na liście – nie ma czego włączyć
        Prefs.lastChannel = "nie-ma-takiego"; assertNull(cls(StartActions.LAST_CHANNEL))
    }

    @Test fun secondHomeOnStartOpensStartActionOnlyWhileStartIsVisible() {
        assertFalse(H.handle())                                     // pulpitu nie ma na ekranie
        val c = dashboard(); val a = c.get()
        assertSame(a, H.dashboard); assertEquals(0, a.sectionNow)
        assertTrue(H.handle()); assertEquals(1, H.runs); assertEquals(StartActions.STUBE, H.lastAction)
        assertEquals(STubeActivity::class.java.name, opened.single().component?.className)
        // inna sekcja pulpitu – HOME wraca na Start (bez akcji)
        a.sectionForTest(2); assertFalse(H.handle()); a.sectionForTest(0)
        // opcja wyłączona / akcja „Pulpit”
        Prefs.homeAgainStart = false; assertFalse(H.handle()); Prefs.homeAgainStart = true
        Prefs.startAction = StartActions.DASHBOARD; assertFalse(H.handle()); Prefs.startAction = StartActions.STUBE
        // pulpit przykryty innym ekranem (zatrzymany) – zwykłe HOME
        c.pause().stop(); assertNull(H.dashboard); assertFalse(H.handle())
        c.start().resume(); assertTrue(H.handle()); assertEquals(2, H.runs)
    }

    @Test fun bothHomePathsUseItAndKeepTheirGuards() {
        dashboard(); HomeActivity.firstSinceBoot(ctx)               // to nie jest pierwsze HOME po rozruchu
        // tryb launchera: ekran główny systemu
        HomeActivity.guardForTest = true
        val h = Robolectric.buildActivity(HomeActivity::class.java).create()
        assertEquals(1, H.runs); assertTrue(h.get().isFinishing)
        assertNull(shadowOf(h.get()).nextStartedActivity)           // pulpit nie jest otwierany ponownie
        // natychmiastowe powtórzenie – pochłonięte przez ochronę ekranu głównego
        Robolectric.buildActivity(HomeActivity::class.java).create(); assertEquals(1, H.runs)
        // „Zastąp bieżący launcher”: ta sama reguła, z własnym ograniczeniem częstości
        var t = 1_000_000L; LauncherOverride.nowForTest = t
        LauncherOverride.launcher = { _, _ -> fail("pulpit nie powinien być otwierany") }
        assertTrue(LauncherOverride.redirect(ctx)); assertEquals(2, H.runs)
        t += 10; LauncherOverride.nowForTest = t; assertFalse(LauncherOverride.redirect(ctx)); assertEquals(2, H.runs)
        // wyłączone – dawne zachowanie (pulpit)
        Prefs.homeAgainStart = false; t += 5_000; LauncherOverride.nowForTest = t
        var dash = 0; LauncherOverride.launcher = { _, _ -> dash++ }
        assertTrue(LauncherOverride.redirect(ctx)); assertEquals(1, dash); assertEquals(2, H.runs)
    }

    @Test fun pilotTabHasTheSwitch() {
        val s = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra("tab", 9)).setup()
        idle()
        val texts = ArrayList<String>()
        fun walk(v: android.view.View) { if (v is android.widget.TextView) texts += v.text.toString(); if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        walk(s.get().window.decorView)
        assertTrue(texts.toString(), texts.any { it.contains(H.TITLE) })
        s.pause().stop().destroy()
    }
}
