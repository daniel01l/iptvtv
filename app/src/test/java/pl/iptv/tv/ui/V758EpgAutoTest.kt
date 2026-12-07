package pl.iptv.tv.ui

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository

/**
 * (Po 7.45) Program TV po starcie systemu: sygnał zmiany EPG dla ekranów, zmiana zegara po rozruchu (boxy bez podtrzymania
 * czasu), okno wczytanych danych, ocena „dane obejmują teraz”, ponawianie pobierania.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class V758EpgAutoTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val E = EpgAuto
    private val DAY = 86_400_000L

    @Before fun setup() { Prefs.init(ctx); E.resetForTest() }
    @After fun tearDown() { E.resetForTest() }

    @Test fun networkOnlyWhenDataIsMissingStaleOrDoesNotCoverNow() {
        assertFalse(E.needsNetwork("http://e", false, empty = false, stale = false, covers = true))
        assertTrue(E.needsNetwork("http://e", false, empty = true, stale = false, covers = true))
        assertTrue(E.needsNetwork("http://e", false, empty = false, stale = true, covers = true))
        // dane z czasu, gdy urządzenie było wyłączone – nic nie trwa „teraz”
        assertTrue(E.needsNetwork("http://e", false, empty = false, stale = false, covers = false))
        assertFalse(E.needsNetwork("", false, empty = true, stale = true, covers = false))
        assertFalse(E.needsNetwork("http://e", true, empty = true, stale = true, covers = false))     // wstrzymane po awariach
        assertTrue(E.covers(60, 12)); assertFalse(E.covers(60, 11)); assertFalse(E.covers(0, 0))
    }

    @Test fun clockSetAfterBootRecountsNowOnScreens() {
        assertFalse(E.jumped(Long.MIN_VALUE, 5_000))                 // pierwszy pomiar
        assertFalse(E.jumped(1_000_000, 1_000_000 + E.CLOCK_JUMP_MS - 1))   // drobna korekta
        assertTrue(E.jumped(1_000_000, 1_000_000 + E.CLOCK_JUMP_MS)); assertTrue(E.jumped(1_000_000, 1_000_000 - 3 * DAY))
        E.init(ctx)
        val v = Repository.epgVersion.value
        val off = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        assertFalse(E.onClockChanged(newOffset = off + 1_000)); assertEquals(v, Repository.epgVersion.value)
        // zegar przestawiony o 2 dni (czas z sieci po rozruchu) – ekrany dostają sygnał
        assertTrue(E.onClockChanged(newOffset = off + 2 * DAY)); assertEquals(1, E.clockJumps)
        assertEquals(v + 1, Repository.epgVersion.value)
        // zmiana strefy – także bez skoku
        assertTrue(E.onClockChanged(zone = true, newOffset = off + 2 * DAY)); assertEquals(v + 2, Repository.epgVersion.value)
    }

    @Test fun loadedWindowMustCoverNowWithADayOfMargin() {
        val now = 1_000 * DAY
        assertTrue(Repository.epgWindowOk(now, null))
        assertTrue(Repository.epgWindowOk(now, (now - 7 * DAY) to (now + 7 * DAY)))
        // zegar ustawiony po rozruchu: okno liczone od starej godziny kończy się za wcześnie / zaczyna za późno
        assertFalse(Repository.epgWindowOk(now, (now - 14 * DAY) to (now + DAY / 2)))
        assertFalse(Repository.epgWindowOk(now, (now - DAY / 2) to (now + 7 * DAY)))
    }

    @Test fun retriesGrowAndStayAtTheLastDelay() {
        assertEquals(20_000L, E.retryDelay(0)); assertEquals(60_000L, E.retryDelay(1))
        assertEquals(E.RETRY_DELAYS.last(), E.retryDelay(99)); assertEquals(E.RETRY_DELAYS.first(), E.retryDelay(-1))
        assertTrue(E.RETRY_DELAYS.zipWithNext().all { (a, b) -> b > a })
        // Robolectric: praca w tle wyłączona
        assertFalse(E.enabled); E.check(force = true); assertEquals(0, E.checks)
    }

    @Test fun mappingEpgSignalsScreens() {
        val v = Repository.epgVersion.value
        Repository.touchEpg(); assertEquals(v + 1, Repository.epgVersion.value)
    }
}
