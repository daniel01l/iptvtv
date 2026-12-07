package pl.iptv.tv.ui

import android.graphics.BitmapFactory
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.YtLyrics
import pl.iptv.tv.data.YtVideo

/**
 * (Po 7.45) Android Auto: oś czasu z kolejką (ekran kolejki auta), zdarzenia odtwarzacza z tą osią, tekst wspólny z telefonem
 * i liczony tą samą regułą, korektor na okładce.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V761AutoTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private var exo: ExoPlayer? = null

    private fun setVideo(v: YtVideo?) {
        YtEngine::class.java.getDeclaredField("video").apply { isAccessible = true }.set(null, v)
    }

    @Before fun setUp() { Prefs.init(ctx) }
    @After fun tearDown() { setVideo(null); exo?.release(); exo = null; shadowOf(Looper.getMainLooper()).idle() }

    private fun item(id: String) = MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(id).build()).build()

    @Test fun queueTimelineHasCurrentAndUpcomingWindows() {
        val t = DiPtvAutoMediaService.QueueTimeline(listOf(item("a"), item("b"), item("c")), 180_000_000L, true, false, null)
        assertEquals(3, t.windowCount); assertEquals(3, t.periodCount)
        val w = t.getWindow(0, Timeline.Window())
        assertEquals("a", w.mediaItem.mediaId); assertEquals(180_000_000L, w.durationUs); assertTrue(w.isSeekable)
        val w2 = t.getWindow(2, Timeline.Window())
        assertEquals("c", w2.mediaItem.mediaId); assertEquals(C.TIME_UNSET, w2.durationUs); assertFalse(w2.isSeekable)
        assertEquals(2, w2.firstPeriodIndex)
        val p = t.getPeriod(1, Timeline.Period(), true)
        assertEquals(1, p.windowIndex); assertEquals(1, t.getIndexOfPeriod(p.uid!!))
        assertEquals(C.INDEX_UNSET, t.getIndexOfPeriod("x"))
    }

    @Test fun autoPlayerExposesQueueAndRelaysEventsWithItsTimeline() {
        val e = ExoPlayer.Builder(ctx).build().also { exo = it }
        val picked = ArrayList<Int>()
        val ap = DiPtvAutoMediaService.AutoPlayer(e, ctx) { picked += it }
        setVideo(YtVideo("cur1", "Teraz", "Wykonawca"))
        ap.setUpcoming(listOf(YtVideo("n1", "Następny", "A"), YtVideo("n2", "Potem", "B")))
        val t = ap.currentTimeline
        assertEquals(3, t.windowCount)
        assertEquals("v:cur1", ap.currentMediaItem?.mediaId)
        assertEquals("Następny", ap.getMediaItemAt(1).mediaMetadata.title.toString())
        assertEquals(0, ap.currentMediaItemIndex); assertEquals(1, ap.nextMediaItemIndex)
        assertTrue(ap.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM))

        val timelines = ArrayList<Timeline>(); val volumes = ArrayList<Float>(); var eventsFrom: Player? = null
        val l = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) { timelines += timeline }
            override fun onVolumeChanged(volume: Float) { volumes += volume }
            override fun onEvents(player: Player, events: Player.Events) { eventsFrom = player }
        }
        ap.addListener(l)
        ap.setUpcoming(listOf(YtVideo("n3", "Inny", "C")))
        assertEquals(2, timelines.last().windowCount)
        // zdarzenie ExoPlayera bez nadpisania w Relay – przekazane dalej (delegacja), onEvents z odtwarzaczem auta
        e.volume = 0.5f
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0.5f), volumes)
        assertSame(ap, eventsFrom)
        ap.removeListener(l)
        e.volume = 0.7f; shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, volumes.size)
        // wybór pozycji kolejki na ekranie auta
        ap.seekToDefaultPosition(1); ap.seekTo(1, 0)
        assertEquals(listOf(1, 1), picked)
        assertEquals("n3", ap.videoAt(1)?.id)
        // bez utworu – pusta oś
        setVideo(null)
        assertTrue(ap.currentTimeline.isEmpty)
    }

    @Test fun lyricLineAndArtworkInSessionMetadata() {
        val e = ExoPlayer.Builder(ctx).build().also { exo = it }
        val ap = DiPtvAutoMediaService.AutoPlayer(e, ctx) {}
        setVideo(YtVideo("cur2", "Tytuł", "Kanał"))
        assertTrue(ap.setLyric("Pierwszy wers"))
        assertFalse(ap.setLyric("Pierwszy wers"))
        assertEquals("♪ Pierwszy wers", ap.mediaMetadata.artist.toString())
        ap.setArtwork(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), ap.mediaMetadata.artworkData)
        ap.setArtwork(null)
        assertNull(ap.mediaMetadata.artworkData)
    }

    @Test fun lyricsSharedWithPhoneAndTimedLikePhone() {
        val before = YtLyrics.changes.value
        val r = YtLyrics.Result("", listOf(YtLyrics.Line(1000, "a"), YtLyrics.Line(4000, "b")), 200.0)
        YtLyrics.shown("vidL", r)
        assertSame(r, YtLyrics.shownFor("vidL")); assertNull(YtLyrics.shownFor("inny"))
        assertTrue(YtLyrics.changes.value > before)
        val c = YtLyrics.changes.value
        YtLyrics.saveDelay("vidL", 500)
        assertTrue(YtLyrics.changes.value > c)
        assertEquals(500L, YtLyrics.delayFor("vidL"))
        YtLyrics.saveDelay("vidL", 0)
        // ta sama oś czasu co okno „Tekst”: wyprzedzenie, przesunięcie, SponsorBlock
        assertEquals(10_000 + StubeSaver.LYRIC_LEAD_MS - 500, StubeSaver.songPos(10_000, 500, 0, 0, 0, 0.0))
        val segs = listOf(pl.iptv.tv.data.SbSegment(0.0, 5.0, "intro"))
        assertEquals(5_000L, YtEngine.skippedBefore(20_000, segs))
        // wers zmieniany na granicy kwestii
        val cues = StubeSaver.fromLyrics(r.synced)
        assertEquals(1000L, DiPtvAutoMediaService.nextBoundary(cues, 200))
        assertEquals(4000L, DiPtvAutoMediaService.nextBoundary(cues, 1500))
    }

    @Test fun equalizerArtworkAndPresetIcons() {
        val curve = AutoEqViz.curveDb(YtEq.BASS, AutoEqViz.DEFAULT_BANDS)
        assertTrue(curve.first() > 0f); assertEquals(0f, curve.last(), 0.01f)
        val png = AutoEqViz.presetIcon(YtEq.MUSIC)
        assertNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        val v = AutoEqViz()
        val jpg = v.render(null, FloatArray(40) { it / 40f }, curve, "Bass Boost", "Wers piosenki, który jest dość długi i musi się zawinąć")
        val b = BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
        assertEquals(AutoEqViz.PX, b.width)
        assertEquals(1, v.frames)
        v.release()
        assertEquals("Bass Boost", DiPtvAutoMediaService.presetName(YtEq.BASS))
    }
}
