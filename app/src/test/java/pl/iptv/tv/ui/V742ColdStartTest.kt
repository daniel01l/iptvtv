package pl.iptv.tv.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/**
 * (Po 7.40) Zimny start kanału: bramka gotowości (sieć potwierdzona + powierzchnia), limity czekania, budżet miękkich
 * restartów strażnika pierwszej klatki wspólny dla Media3 i LibVLC.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V742ColdStartTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun setup() { ColdStartGate.resetForTest() }
    @After fun tearDown() { ColdStartGate.resetForTest() }

    @Test fun gateIsSkippedWhenDisabledAndPassesAtOnceWhenEverythingIsReady() {
        var runs = 0
        ColdStartGate.await(ctx, surface = { false }) { runs++ }          // Robolectric: bramka wyłączona – od razu
        assertEquals(1, runs)
        ColdStartGate.enabledForTest = true; ColdStartGate.validatedForTest = true
        ColdStartGate.await(ctx, surface = { true }) { runs++ }
        assertEquals("sieć i powierzchnia gotowe – bez opóźnienia", 2, runs)
        assertEquals(2, ColdStartGate.passes)
        assertTrue(ColdStartGate.lastNetOk && ColdStartGate.lastSurfaceOk)
    }

    @Test fun gateWaitsForSurfaceAndNetworkButNeverLongerThanTheLimits() {
        ColdStartGate.enabledForTest = true; ColdStartGate.validatedForTest = true
        var ready = false; var runs = 0
        ColdStartGate.await(ctx, surface = { ready }) { runs++ }
        idle(300); assertEquals("powierzchnia niegotowa – czekanie", 0, runs)
        ready = true; idle(200); assertEquals(1, runs)
        // sieć niepotwierdzona tuż po rozruchu: start po pełnym limicie, dokładnie raz
        ColdStartGate.validatedForTest = false; ColdStartGate.uptimeForTest = 20_000L
        ColdStartGate.await(ctx, surface = { true }) { runs++ }
        idle(ColdStartGate.NET_LIMIT_MS - 400); assertEquals(1, runs)
        idle(800); assertEquals(2, runs)
        assertFalse(ColdStartGate.lastNetOk)
        idle(5_000); assertEquals(2, runs)
    }

    @Test fun cancelledGateNeverStartsTheChannel() {
        ColdStartGate.enabledForTest = true; ColdStartGate.validatedForTest = false; ColdStartGate.uptimeForTest = 20_000L
        var runs = 0
        val w = ColdStartGate.await(ctx, surface = { true }) { runs++ }
        idle(500); w.cancel(); idle(6_000)
        assertEquals(0, runs)
        var alive = true
        ColdStartGate.await(ctx, surface = { true }, alive = { alive }) { runs++ }
        idle(300); alive = false; idle(6_000)
        assertEquals("zamknięty ekran – bez startu", 0, runs)
    }

    @Test fun limitsStallRuleAndSharedKickBudget() {
        assertEquals(ColdStartGate.NET_LIMIT_MS, ColdStartGate.netLimitMs(hadNetworkAtStart = false, uptimeMs = 3_600_000L))
        assertEquals(ColdStartGate.NET_LIMIT_MS, ColdStartGate.netLimitMs(hadNetworkAtStart = true, uptimeMs = 30_000L))
        assertEquals(ColdStartGate.NET_SETTLED_LIMIT_MS, ColdStartGate.netLimitMs(hadNetworkAtStart = true, uptimeMs = 3_600_000L))
        assertFalse(ColdStartGate.stalled(10_000, 9_000))
        assertTrue(ColdStartGate.stalled(10_000, 10_000 - ColdStartGate.FIRST_FRAME_STALL_MS))
        assertFalse("brak punktu odniesienia – bez oceny", ColdStartGate.stalled(10_000, 0))
        assertFalse(ColdStartGate.surfaceReady(null))
        assertTrue(ColdStartGate.takeKick()); assertTrue(ColdStartGate.takeKick())
        assertFalse("najwyżej ${ColdStartGate.MAX_KICKS} próby na uruchomienie", ColdStartGate.takeKick())
        assertEquals(0, ColdStartGate.kicksLeft)
    }

    @Test fun zapBufferWatchdogRulesAndLiveBufferSettings() {
        // dane są, zapas stoi – reset; zapas rośnie / brak danych (sprawa ponowień startu) / obsługa błędu / już zresetowano – nie
        assertTrue(Playback.zapStallDue(hasData = true, bufferedBeforeMs = 400, bufferedNowMs = 450, errorHandling = false, done = false))
        assertFalse(Playback.zapStallDue(true, 400, 400 + Playback.ZAP_STALL_GROWTH_MS, false, false))
        assertFalse(Playback.zapStallDue(false, 0, 0, false, false))
        assertFalse(Playback.zapStallDue(true, 400, 450, true, false))
        assertFalse(Playback.zapStallDue(true, 400, 450, false, true))
        assertFalse("bez pierwszego pomiaru – bez oceny", Playback.zapStallDue(true, -1, 0, false, false))
        assertEquals(4_000L, Playback.ZAP_STALL_MS); assertEquals(4_000L, LibVlcEngine.BUFFER_STALL_MS)
        // bufor Live TV: progi startu / po przycięciu mieszczą się w minimum (wymóg DefaultLoadControl)
        assertTrue(Playback.LIVE_START_BUFFER_MS <= Playback.LIVE_MIN_BUFFER_MS && Playback.LIVE_REBUFFER_MS <= Playback.LIVE_MIN_BUFFER_MS)
        assertTrue(Playback.LIVE_MIN_BUFFER_MS < Playback.LIVE_MAX_BUFFER_MS)
        assertEquals(500, LibVlcEngine.CACHING_MS); assertTrue(LibVlcEngine.CACHING_SAFE_MS > LibVlcEngine.CACHING_MS)
        assertEquals(5L, Playback.STREAM_POOL_KEEP_S)
    }
}
