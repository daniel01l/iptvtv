package pl.iptv.tv.ui

import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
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
import pl.iptv.tv.HomeActivity
import pl.iptv.tv.data.GlobalKeys
import pl.iptv.tv.data.GlobalKeys.Act
import pl.iptv.tv.data.GlobalKeys.Press
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartLayout
import java.io.File
import java.time.Duration

/**
 * (po 7.46) Dwa szybkie HOME → ostatni kanał, przypisania klawiszy w całej aplikacji (pojedyncze / podwójne / przytrzymanie),
 * „Moje playlisty” domyślnie ukryte, ukrywany górny pasek, własny wygląd widżetów, wejścia HDMI, otwieranie ustawień systemu.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V763KeysHomeTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        Prefs.remove("start_layout"); Prefs.remove("start_nav_hidden"); Prefs.remove("start_nav_lists"); Prefs.remove("start_bar_hidden")
        StartLayout.resetForTest()
        HomeAgain.resetForTest(); HomeActivity.resetForTest(); GlobalKeyDispatcher.resetForTest()
        GlobalKeys.jsonForTest = ""
        Prefs.remove("home_double_live")
    }

    @After fun tearDown() {
        HomeAgain.resetForTest(); HomeActivity.resetForTest(); GlobalKeyDispatcher.resetForTest()
        GlobalKeys.jsonForTest = null; TvInputs.inputsForTest = null
        Prefs.remove("start_nav_lists"); Prefs.remove("start_bar_hidden")
    }

    private fun channels() {
        val f = File(ctx.filesDir, "v763.m3u").apply { writeText("#EXTM3U\n#EXTINF:-1 group-title=\"A\",Kanał Jeden\nhttp://x/1.ts\n#EXTINF:-1 group-title=\"A\",Kanał Dwa\nhttp://x/2.ts\n") }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(f.absolutePath) }
        Prefs.lastChannel = Repository.allChannels.last().key
    }

    @Test fun twoQuickHomePressesOpenLastChannel() {
        channels()
        assertTrue("domyślnie włączone", Prefs.homeDoubleLive)
        // reguła czasu: drugie w 1,5 s – tak; trzecie zaczyna nową parę; po przerwie – nie
        assertFalse(HomeAgain.isDouble(10_000)); assertTrue(HomeAgain.isDouble(11_400)); assertFalse(HomeAgain.isDouble(11_600))
        assertFalse(HomeAgain.isDouble(20_000)); assertFalse(HomeAgain.isDouble(21_600))
        Prefs.homeDoubleLive = false; assertFalse(HomeAgain.isDouble(30_000)); assertFalse(HomeAgain.isDouble(30_500)); Prefs.homeDoubleLive = true
        HomeAgain.resetForTest()
        // tryb launchera: dwa naciśnięcia HOME – drugie otwiera odtwarzacz z ostatnim kanałem (bez pulpitu); HOME z rozruchu już obsłużone
        HomeActivity.firstSinceBoot(ctx)
        val first = Robolectric.buildActivity(HomeActivity::class.java, Intent(ctx, HomeActivity::class.java)).setup().get()
        shadowOf(first).nextStartedActivity
        idle(600)
        val second = Robolectric.buildActivity(HomeActivity::class.java, Intent(ctx, HomeActivity::class.java)).setup().get()
        val i = shadowOf(second).nextStartedActivity
        assertEquals("kanał: ${Prefs.lastChannel} → ${Repository.byKey(Prefs.lastChannel)?.name}, intent $i", PlayerActivity::class.java.name, i?.component?.className)
        assertEquals(Prefs.lastChannel, i?.getStringExtra(PlayerActivity.EXTRA_CHANNEL))
        assertEquals(1, HomeActivity.doubleOpens)
        assertTrue("ekran HOME zawsze się kończy", second.isFinishing)
    }

    @Test fun detectorSingleDoubleLongAndPlainKey() {
        val G = GlobalKeys
        G.set(Press.SINGLE, KeyEvent.KEYCODE_PROG_RED, Act.GUIDE)
        G.set(Press.DOUBLE, KeyEvent.KEYCODE_PROG_GREEN, Act.STUBE)
        G.set(Press.LONG, KeyEvent.KEYCODE_PROG_GREEN, Act.INPUTS)
        G.set(Press.SINGLE, KeyEvent.KEYCODE_HOME, Act.STUBE)                      // HOME nie do przypisania
        assertNull(G.get(Press.SINGLE, KeyEvent.KEYCODE_HOME))
        assertTrue(G.has(KeyEvent.KEYCODE_PROG_RED)); assertFalse(G.has(KeyEvent.KEYCODE_PROG_BLUE))
        assertFalse(G.systemAllowed(KeyEvent.KEYCODE_DPAD_CENTER)); assertTrue(G.systemAllowed(KeyEvent.KEYCODE_PROG_RED))
        val ran = ArrayList<Act>(); val plain = ArrayList<Int>()
        val timers = ArrayList<Pair<Long, () -> Unit>>()
        val d = GlobalKeys.Detector({ ms, f -> val p = ms to f; timers += p; { timers.remove(p) } }, { ran += it }, { plain += it })
        // pojedyncze z przypisaniem – od razu przy puszczeniu
        d.onKey(KeyEvent.KEYCODE_PROG_RED, true, 0, 0); d.onKey(KeyEvent.KEYCODE_PROG_RED, false, 0, 80)
        assertEquals(listOf(Act.GUIDE), ran)
        // podwójne
        d.onKey(KeyEvent.KEYCODE_PROG_GREEN, true, 0, 1000); d.onKey(KeyEvent.KEYCODE_PROG_GREEN, false, 0, 1080)
        d.onKey(KeyEvent.KEYCODE_PROG_GREEN, true, 0, 1200); d.onKey(KeyEvent.KEYCODE_PROG_GREEN, false, 0, 1260)
        assertEquals(Act.STUBE, ran.last())
        // pojedyncze bez przypisania przy klawiszu z podwójnym – po czasie zwykłe działanie klawisza
        timers.clear()
        d.onKey(KeyEvent.KEYCODE_PROG_GREEN, true, 0, 5000); d.onKey(KeyEvent.KEYCODE_PROG_GREEN, false, 0, 5080)
        timers.toList().forEach { it.second() }
        assertEquals(listOf(KeyEvent.KEYCODE_PROG_GREEN), plain)
        // przytrzymanie (powtórzenia klawisza po czasie)
        d.onKey(KeyEvent.KEYCODE_PROG_GREEN, true, 0, 9000); d.onKey(KeyEvent.KEYCODE_PROG_GREEN, true, 5, 9000 + G.LONG_MS + 10)
        d.onKey(KeyEvent.KEYCODE_PROG_GREEN, false, 0, 9800)
        assertEquals(Act.INPUTS, ran.last())
        assertEquals("puszczenie po przytrzymaniu nie dodaje pojedynczego", listOf(KeyEvent.KEYCODE_PROG_GREEN), plain)
        // klawisz bez przypisań – nieobsłużony (bez opóźnienia)
        assertFalse(d.onKey(KeyEvent.KEYCODE_PROG_BLUE, true, 0, 12_000))
        // zapis JSON zostaje po odczycie
        val saved = G.jsonForTest!!
        G.jsonForTest = saved
        assertEquals(Act.INPUTS, G.get(Press.LONG, KeyEvent.KEYCODE_PROG_GREEN))
        assertEquals(3, G.entries().size)
    }

    @Test fun keysWorkOnAppScreensAndOpenScreens() {
        val G = GlobalKeys
        G.set(Press.SINGLE, KeyEvent.KEYCODE_PROG_RED, Act.SEARCH)
        G.set(Press.SINGLE, KeyEvent.KEYCODE_PROG_YELLOW, Act.DASHBOARD)
        val opened = ArrayList<Intent>()
        GlobalKeyDispatcher.starter = { _, i -> opened += i }
        val a = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        fun press(code: Int) { a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0)); a.dispatchKeyEvent(KeyEvent(0, 50, KeyEvent.ACTION_UP, code, 0)); idle() }
        press(KeyEvent.KEYCODE_PROG_RED); press(KeyEvent.KEYCODE_PROG_YELLOW)
        assertEquals(listOf(SearchActivity::class.java.name, ModernHomeActivity::class.java.name), opened.map { it.component?.className })
        // akcje docelowe – każda ma ekran albo działanie
        for (act in Act.values()) if (act !in setOf(Act.BACK, Act.MUTE, Act.POWER, Act.SLEEP, Act.EDIT_START, Act.INPUTS, Act.HDMI_NEXT, Act.LAST_CHANNEL))
            assertTrue(act.name, GlobalKeyDispatcher.run(a, act))
    }

    @Test fun playlistsTabHiddenByDefaultAndBarCanBeHidden() {
        assertTrue(StartLayout.TAB_LISTS in StartLayout.navHidden())
        assertFalse(StartLayout.TAB_LISTS in StartLayout.navVisible())
        StartLayout.setTabHidden(StartLayout.TAB_LISTS, false)
        assertTrue(StartLayout.TAB_LISTS in StartLayout.navVisible())
        val exported = StartLayout.exportJson()
        StartLayout.setTabHidden(StartLayout.TAB_LISTS, true)
        assertFalse(StartLayout.TAB_LISTS in StartLayout.navVisible())
        assertTrue(StartLayout.importJson(exported)); assertTrue(StartLayout.TAB_LISTS in StartLayout.navVisible())
        // górny pasek
        assertFalse(StartLayout.barHidden)
        StartLayout.barHidden = true
        assertTrue(StartLayout.exportJson().contains("\"barHidden\": true"))
        StartLayout.resetAll(); assertFalse(StartLayout.barHidden); assertFalse(StartLayout.TAB_LISTS in StartLayout.navVisible())
        // HDMI w pasku i w szybkich akcjach
        assertTrue(StartLayout.BAR_ITEMS.any { it.first == StartLayout.BAR_INPUTS })
        assertTrue(StartLayout.MACRO_ITEMS.any { it.first == "inputs" } && StartLayout.MACRO_ITEMS.any { it.first == "hdmi" })
    }

    @Test fun widgetsHaveTheirOwnSizeRatioShapeAndStyle() {
        val s = StartLayout.add(StartLayout.WIDGETS, items = listOf(StartLayout.W_CLOCK, StartLayout.W_WEATHER))!!
        StartLayout.setLook(s.id, StartLayout.W_CLOCK) { it.copy(size = 2, ratio = 4, shape = StartLayout.SHAPE_CIRCLE, look = StartLayout.WL_NEON) }
        val back = StartLayout.section(s.id)!!
        assertEquals(StartLayout.ItemLook(2, 4, StartLayout.SHAPE_CIRCLE, StartLayout.WL_NEON), back.looks[StartLayout.W_CLOCK])
        assertNull("inne widżety – jak sekcja", back.looks[StartLayout.W_WEATHER])
        // zapis i odczyt (kopia pulpitu)
        val json = StartLayout.exportJson()
        StartLayout.setLook(s.id, StartLayout.W_CLOCK) { StartLayout.ItemLook() }
        assertTrue(StartLayout.section(s.id)!!.looks.isEmpty())
        assertTrue(StartLayout.importJson(json))
        assertEquals(StartLayout.WL_NEON, StartLayout.section(s.id)!!.looks[StartLayout.W_CLOCK]?.look)
    }

    @Test fun staleScreenOffRecordDoesNotJumpToStartActionLater() {
        val W = pl.iptv.tv.WakeStart
        W.resetForTest(); W.enabledForTest = true; W.interactiveForTest = true; W.tvForTest = true
        Prefs.startAction = pl.iptv.tv.data.StartActions.LAST_CHANNEL; Prefs.bootStart = true
        try {
            // wygaszenie zapisane, proces uruchomiony dawno temu, włączenia ekranu nie odebrano – późniejszy ekran nie uruchamia akcji
            W.processStartForTest = 0; W.onScreenOff(ctx, 100_000)
            assertFalse(W.take(ctx, 100_000 + W.WINDOW_MS + W.MIN_OFF_MS + 1))
            // proces dopiero co wystartował (zabity w uśpieniu) – akcja startowa jak dotąd
            W.processStartForTest = 300_000; W.onScreenOff(ctx, 100_000)
            assertTrue(W.take(ctx, 310_000))
        } finally { W.resetForTest(); Prefs.wakeOff = ""; Prefs.startAction = pl.iptv.tv.data.StartActions.LIST; Prefs.bootStart = false }
    }

    @Test fun tvInputsAndSettingsLauncher() {
        TvInputs.inputsForTest = listOf(TvInputs.Input("hw1", "HDMI 1", true), TvInputs.Input("hw2", "HDMI 2", true))
        Prefs.lastTvInput = "hw1"
        TvInputs.next(ctx)
        assertEquals("hw2", TvInputs.lastOpened)
        TvInputs.next(ctx)
        assertEquals("następne w kółko", "hw1", TvInputs.lastOpened)
        assertTrue(TvInputs.intentFor("hw1").data.toString().contains("passthrough"))
        // ustawienia systemu: na urządzeniu bez ekranu ustawień – komunikat, bez wyjątku
        val a = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        assertFalse(SettingsLauncher.open(a, listOf(android.provider.Settings.ACTION_SOUND_SETTINGS, SettingsLauncher.ACTION_VOLUME_PANEL)))
    }
}
