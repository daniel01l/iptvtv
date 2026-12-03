package pl.iptv.tv.ui

import android.content.Intent
import android.os.Looper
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
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import java.io.File
import java.time.Duration

/**
 * (Po 7.40) Ekrany menu otwarte z pulpitu (wyszukiwarka, przypomnienia, Program TV…): w tle tło motywu, nie Live TV – kanał
 * wstrzymany jak na pulpicie; te same ekrany otwarte z listy kanałów nadal pokazują kanał w tle.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V741BackdropTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private val K = BaseActivity.EXTRA_THEME_BACKDROP

    @Before fun setup() {
        Playback.stop(); Playback.forgetSuspended()
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.playlistsJson = "[]"; Prefs.mainPreview = false; Prefs.startAction = 0
        val f = File(ctx.filesDir, "bd.m3u").apply { writeText((1..2).joinToString("", "#EXTM3U\n") {
            "#EXTINF:-1 tvg-id=\"b$it\" group-title=\"G\",Kanał $it\nhttp://127.0.0.1:9/live/$it.ts\n" }) }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(f.absolutePath) }
    }
    @After fun tearDown() { Playback.stop(); Playback.forgetSuspended() }

    @Test fun screensOpenedFromDashboardShowThemeBackdropInsteadOfLiveTv() {
        val ch = Repository.channels[0]
        for (cls in listOf(SearchActivity::class.java, EpgSearchActivity::class.java)) {
            // stan na pulpicie: kanał wstrzymany
            Playback.play(ctx, ch, ch.url); idle(); Playback.suspendForApp()
            assertFalse(Playback.active); assertNotNull(Playback.suspended)
            // z pulpitu (znacznik) – kanał nie wraca, w tle tło motywu
            val c = Robolectric.buildActivity(cls, Intent(ctx, cls).putExtra(K, true)).setup(); idle()
            assertTrue(c.get().themeBackdropOnly)
            assertFalse("${cls.simpleName}: bez Live TV w tle", Playback.active)
            assertNotNull("kanał czeka na powrót do telewizji", Playback.suspended)
            // dalsze ekrany menu otwierane stąd też bez Live TV; znacznik tylko dla ekranów tej aplikacji
            c.get().startActivity(Intent(ctx, GuideActivity::class.java))
            assertTrue(shadowOf(c.get()).nextStartedActivity.getBooleanExtra(K, false))
            c.get().startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com")))
            assertFalse(shadowOf(c.get()).nextStartedActivity.getBooleanExtra(K, false))
            c.pause().stop().destroy()
            // ten sam ekran otwarty z listy kanałów (bez znacznika) – jak dotąd: wstrzymany kanał gra w tle menu
            val n = Robolectric.buildActivity(cls).setup(); idle()
            assertFalse(n.get().themeBackdropOnly)
            assertTrue("${cls.simpleName}: kanał w tle", Playback.active)
            n.get().startActivity(Intent(ctx, GuideActivity::class.java))
            assertFalse(shadowOf(n.get()).nextStartedActivity.getBooleanExtra(K, false))
            n.pause().stop().destroy(); Playback.stop(); Playback.forgetSuspended()
        }
    }

    @Test fun channelListNeverLosesLiveTv() {
        // znacznik, który dotarł na listę kanałów (np. kafelek „Telewizja” na pulpicie) – bez znaczenia
        val c = Robolectric.buildActivity(MainActivity::class.java, Intent(ctx, MainActivity::class.java).putExtra(K, true)).setup(); idle()
        assertFalse(c.get().themeBackdropOnly)
        c.get().startActivity(Intent(ctx, SearchActivity::class.java))
        assertFalse(shadowOf(c.get()).nextStartedActivity.getBooleanExtra(K, false))
        c.pause().stop().destroy()
    }
}
