package pl.iptv.tv.ui

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import pl.iptv.tv.HomeActivity
import pl.iptv.tv.WakeStart
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StartActions

/**
 * (Po 7.45) Akcja startowa po wybudzeniu urządzenia z uśpienia (box „wyłączony” pilotem nie startuje systemu od nowa):
 * zapis wygaszenia, przerwa minimalna, okno po włączeniu ekranu, tylko tryb launchera / TV z autostartem, jedno wybudzenie
 * = jedna akcja.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class V752WakeStartTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val W = WakeStart

    @Before fun setup() {
        Prefs.init(ctx); W.resetForTest(); W.enabledForTest = true; W.interactiveForTest = true; W.tvForTest = true
        W.processStartForTest = 10_000_000L      // proces „właśnie wystartował” (reguła braku zapisu włączenia ekranu – osobny test)
        Prefs.wakeOff = ""; Prefs.setupDone = true; Prefs.bootStart = false
        Prefs.startAction = StartActions.LAST_CHANNEL; X25Theme.launcherForTest = true; X25Theme.refreshLauncher(ctx)
    }
    @After fun tearDown() {
        W.resetForTest(); Prefs.wakeOff = ""; Prefs.startAction = StartActions.LIST; Prefs.bootStart = false
        X25Theme.launcherForTest = null; X25Theme.refreshLauncher(ctx)
    }

    @Test fun wakeAfterSleepRunsStartActionOnce() {
        assertFalse(W.take(ctx, 50_000))                       // nie było wygaszenia
        W.onScreenOff(ctx, 100_000)
        assertTrue(Prefs.wakeOff.startsWith(HomeActivity.bootId(ctx) + "|"))
        assertTrue(W.take(ctx, 100_000 + W.MIN_OFF_MS))
        assertEquals("", Prefs.wakeOff)
        assertFalse(W.take(ctx, 200_000))                      // jedno wybudzenie = jedna akcja
    }

    @Test fun shortBlankScreenOffAndOtherBootAreIgnored() {
        W.onScreenOff(ctx, 100_000)
        assertFalse(W.take(ctx, 100_000 + W.MIN_OFF_MS - 1)); assertEquals("", Prefs.wakeOff)
        W.onScreenOff(ctx, 100_000); W.interactiveForTest = false
        assertFalse(W.take(ctx, 900_000)); assertNotEquals("", Prefs.wakeOff)      // ekran nadal wygaszony – zapis zostaje
        W.interactiveForTest = true
        assertTrue(W.take(ctx, 900_000))
        Prefs.wakeOff = "inny-rozruch|100000"
        assertFalse(W.take(ctx, 900_000))
        Prefs.wakeOff = "śmieci"; assertFalse(W.take(ctx, 900_000))
    }

    @Test fun lateReturnToAppIsNotAStart() {
        W.onScreenOff(ctx, 100_000); W.onScreenOn(ctx, 500_000)
        assertFalse(W.take(ctx, 500_000 + W.WINDOW_MS + 1))
        W.onScreenOff(ctx, 100_000); W.onScreenOn(ctx, 500_000)
        assertTrue(W.take(ctx, 500_000 + W.WINDOW_MS - 1))
    }

    @Test fun onlyLauncherOrTvAutostartAndChosenAction() {
        fun woke(): Boolean { W.onScreenOff(ctx, 100_000); return W.take(ctx, 400_000) }
        assertTrue(woke())
        Prefs.startAction = StartActions.LIST; assertFalse(woke())
        Prefs.startAction = StartActions.CHANNEL; assertTrue(woke())
        X25Theme.launcherForTest = false; assertFalse(woke())                      // zwykła aplikacja bez autostartu
        Prefs.bootStart = true; assertTrue(woke())                                 // TV z „Uruchamiaj po włączeniu”
        W.tvForTest = false; assertFalse(woke())                                   // telefon – nigdy przy samym autostarcie
        W.tvForTest = true; W.enabledForTest = false; assertFalse(woke())
    }

    @Test fun launchReopensChannelListWithBootFlagAndRearmsStart() {
        W.launch(ctx)
        val i = W.lastIntent!!
        assertEquals(MainActivity::class.java.name, i.component!!.className)
        assertTrue(i.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false))
        assertFalse(MainActivity.startActionRan); assertEquals(1, W.launches)
    }
}
