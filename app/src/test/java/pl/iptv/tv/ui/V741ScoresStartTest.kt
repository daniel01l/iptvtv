package pl.iptv.tv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.Scores
import pl.iptv.tv.data.StartActions
import pl.iptv.tv.ui.theme.StartLogoView
import java.io.File
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * (Po 7.40) Wyniki: wynik przy kanałach liczony raz dla wszystkich meczów na żywo i poza głównym wątkiem (dawniej zawieszenie
 * po dodaniu ligi z wieloma trwającymi meczami). Ekran startowy: samo animowane logo, osobny wariant dla Nowoczesnego i v2.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V741ScoresStartTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private val H = 3_600_000L
    private val TEAMS = listOf("Leeds United" to "Tottenham Hotspur", "Arsenal" to "Chelsea", "Everton" to "Fulham", "Brentford" to "Burnley")

    @Before fun setup() {
        Playback.stop(); Prefs.init(ctx)
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.playlistsJson = "[]"; Prefs.scoresEnabled = true; Prefs.scoreHideResults = false
        val f = File(ctx.filesDir, "v741.m3u").apply { writeText((1..8).joinToString("", "#EXTM3U\n") { "#EXTINF:-1 tvg-id=\"c$it\" group-title=\"G\",K$it\nhttp://v741/$it\n" }) }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(f.absolutePath) }
        val now = System.currentTimeMillis(); val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        // kanały 1–4: trwające mecze; reszta – zwykłe audycje; długa ramówka (wyszukiwanie binarne)
        val xml = "<tv>" + (1..8).joinToString("") { c -> (-60..60).joinToString("") { h ->
            val title = if (c <= 4 && h == 0) "Piłka nożna: ${TEAMS[c - 1].first} - ${TEAMS[c - 1].second}" else "P$c $h"
            "<programme start=\"${fmt.format(Date(now / H * H + h * H))}\" stop=\"${fmt.format(Date(now / H * H + (h + 1) * H))}\" channel=\"c$c\"><title>$title</title></programme>" } } + "</tv>"
        runBlocking { Repository.loadEpg(File(ctx.filesDir, "v741.xml").apply { writeText(xml) }.absolutePath) }
        Scores.asyncForTest = null; Scores.onLiveRebuilt = null
    }
    @After fun tearDown() { Scores.asyncForTest = null; Scores.onLiveRebuilt = null; Scores.setLastForTest(emptyList()); StartLogoView.animateForTest = null }

    private fun matches(): List<Scores.Match> = TEAMS.mapIndexed { i, (h, a) ->
        Scores.Match("m$i", "eng.1", "PL", h.substringBefore(' '), a.substringBefore(' '), "h$i", "a$i", 1, 0, Scores.State.LIVE, "30'",
            System.currentTimeMillis() - H / 2, homeFull = h, awayFull = a)
    }

    @Test fun manyLiveMatchesReadTheGuideOnce() {
        val before = Scores.airingScans
        val live = Scores.buildLive(matches())
        assertEquals("program wszystkich kanałów czytany raz, nie raz na mecz", 1, Scores.airingScans - before)
        assertEquals(4, live.size)
        (0..3).forEach { assertTrue(live[Repository.channels[it].key]!!.contains(TEAMS[it].first.substringBefore(' '))) }
        // pojedynczy mecz (szczegóły meczu) – ten sam wynik co dawniej: pewna transmisja na swoim kanale
        val b = Scores.broadcasts(matches()[1])
        assertEquals(1, b.size); assertTrue(b[0].sure); assertEquals(Repository.channels[1].key, b[0].channel.key)
        // bez meczów na żywo – bez czytania programu
        val scans = Scores.airingScans
        assertTrue(Scores.buildLive(matches().map { it.copy(state = Scores.State.POST) }).isEmpty())
        assertEquals(scans, Scores.airingScans)
    }

    @Test fun rowsNeverComputeScoresOnTheMainThread() {
        // stan po dodaniu ligi: mecze na żywo są, mapa przy kanałach pusta i dawno nieliczona
        Scores.setLastForTest(matches(), System.currentTimeMillis())
        Scores::class.java.getDeclaredField("liveByChannel").apply { isAccessible = true }.set(Scores, emptyMap<String, String>())
        Scores::class.java.getDeclaredField("liveBuiltAt").apply { isAccessible = true }.setLong(Scores, 0L)
        Scores.asyncForTest = true
        val done = CountDownLatch(1); var thread: Thread? = null
        Scores.onLiveRebuilt = { thread = Thread.currentThread(); done.countDown() }
        val main = Thread.currentThread()
        val scans = Scores.airingScans; val rebuilds = Scores.backgroundRebuilds
        // wiersze listy pytają o wynik – odpowiedź od razu (jeszcze bez wyniku), nic nie liczone w tym wątku
        Repository.channels.forEach { assertNull(Scores.liveFor(it)) }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertNotSame(main, thread)
        assertEquals("jedno przeliczenie mimo wielu wierszy", 1, Scores.backgroundRebuilds - rebuilds)
        assertEquals(1, Scores.airingScans - scans)
        assertTrue(Scores.liveFor(Repository.channels[0])!!.startsWith("⚽ Leeds 1:0 Tottenham"))
        assertNull(Scores.liveFor(Repository.channels[6]))
    }

    @Test fun startScreenIsOnlyAnAnimatedLogoPerTheme() {
        val a = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).get()
        val shots = HashMap<StartLogoView.Variant, Bitmap>()
        for ((theme, variant) in listOf(ModernV2.ID to StartLogoView.Variant.V2, ModernTheme.ID to StartLogoView.Variant.V1)) {
            Ui.applyPreset(theme)
            val v = StartLogoView(a)
            assertEquals(variant, v.variant); assertEquals(StartLogoView.TAG, v.tag); assertFalse(v.isFocusable)
            val s = Ui.dp(StartLogoView.SIZE_DP)
            v.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertEquals(s, v.measuredWidth); assertEquals(s, v.measuredHeight)
            v.layout(0, 0, s, s)
            // łuk obraca się z czasem (pełny obrót = SPIN_MS), znak pulsuje
            v.setTime(0); val a0 = v.angle
            v.setTime(StartLogoView.SPIN_MS / 4); assertEquals(90f, v.angle - a0, 0.5f)
            v.setTime(StartLogoView.SPIN_MS); assertEquals(a0, v.angle, 0.5f)
            v.setTime(StartLogoView.PULSE_MS / 2); assertEquals(0.5f, v.pulse, 0.01f)
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); v.draw(Canvas(bmp))
            assertTrue(v.frames > 0)
            shots[variant] = bmp
        }
        assertEquals(2, shots.size)
        // osłona startu listy kanałów: samo logo, żadnego napisu
        Ui.applyPreset(ModernV2.ID)
        MainActivity.coverForTest = true; MainActivity.onlineForTest = false
        Prefs.startAction = StartActions.LAST_CHANNEL; Prefs.lastChannel = Repository.channels[0].key
        try {
            val c = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
            val cover = c.get().window.decorView.findViewWithTag<android.view.ViewGroup>(MainActivity.START_COVER_TAG)
            assertNotNull(cover)
            assertEquals(1, cover.childCount)
            val logo = cover.getChildAt(0) as StartLogoView
            assertEquals(StartLogoView.Variant.V2, logo.variant)
            assertFalse("animacja nie działa w testach (kolejka)", logo.running)
            c.pause().stop().destroy()
        } finally { MainActivity.resetStartForTest(); Prefs.startAction = 0 }
    }
}
