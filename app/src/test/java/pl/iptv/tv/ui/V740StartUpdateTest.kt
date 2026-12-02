package pl.iptv.tv.ui

import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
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
import pl.iptv.tv.IptvApp
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartActions
import pl.iptv.tv.update.UpdateActivity
import pl.iptv.tv.update.UpdateResume
import pl.iptv.tv.update.Updater
import java.io.File
import java.time.Duration

/** (7.40) Zimny start / tryb launchera (akcja startowa bez pulpitu po drodze, czekanie na sieć, HOME systemu po starcie) i aktualizacja z ekranem postępu + powrót na ekran sprzed aktualizacji. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class V740StartUpdateTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun started(a: android.app.Activity): List<String> {
        val out = ArrayList<String>()
        while (true) { val i = shadowOf(a).nextStartedActivity ?: break; out += i.component?.className.orEmpty().substringAfterLast('.') }
        return out.reversed()      // Robolectric oddaje od najnowszego
    }
    private fun startedIntents(a: android.app.Activity): List<Intent> {
        val out = ArrayList<Intent>()
        while (true) { out += shadowOf(a).nextStartedActivity ?: break }
        return out.reversed()
    }
    private fun pendingResume(cls: String, intent: Intent? = null, ageMs: Long = 1_000, fromOffset: Long = -1) {
        Prefs.updateResume = JSONObject().put("cls", cls).put("intent", intent?.toUri(Intent.URI_INTENT_SCHEME).orEmpty())
            .put("from", Updater.currentCode(ctx) + fromOffset).put("at", System.currentTimeMillis() - ageMs).toString()
    }

    @Before fun setup() {
        Playback.stop()
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.playlistsJson = "[]"; Prefs.mainPreview = false; Prefs.weatherEnabled = false
        Prefs.updateResume = ""; Prefs.updateAuto = false
        val f = File(ctx.filesDir, "v740s.m3u").apply { writeText((1..6).joinToString("", "#EXTM3U\n") { "#EXTINF:-1 tvg-id=\"s$it\" group-title=\"G\",S$it\nhttp://v740s/$it\n" }) }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(f.absolutePath) }
        Prefs.lastChannel = Repository.channels[2].key
        Prefs.modernHome = true; Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
        MainActivity.resetStartForTest(); UpdateResume.resetForTest(); Updater.resetForTest(); HomeActivity.resetForTest()
        IptvApp.lastUserInputAt = 0
        // numer rozruchu jak na urządzeniu (bez niego identyfikator rozruchu liczony z zegarów – w testach zegary idą osobno)
        android.provider.Settings.Global.putInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
    }

    @After fun tearDown() {
        Prefs.startAction = 0; Prefs.updateResume = ""; Prefs.homeBootId = ""
        MainActivity.resetStartForTest(); UpdateResume.resetForTest(); Updater.resetForTest(); HomeActivity.resetForTest()
        X25Theme.launcherForTest = null; X25Theme.launcherHome = false; Playback.stop()
    }

    @Test fun channelStartActionSkipsDashboardAndFallsBackToItWhenChannelIsGone() {
        assertTrue(X25Theme.dashboardOn)
        Prefs.startAction = StartActions.LAST_CHANNEL
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        val first = started(c.get())
        assertEquals("kanał bez pulpitu po drodze", listOf("PlayerActivity"), first)
        assertTrue(MainActivity.startActionRan)
        // ponowne otwarcie „po włączeniu urządzenia” (odbiornik rozruchu, alarm), gdy akcja startowa już się wykonała: nic drugi raz
        idle(2_000); c.newIntent(Intent().putExtra(MainActivity.EXTRA_FROM_BOOT, true)); idle(300)
        assertEquals(emptyList<String>(), started(c.get()))
        c.pause().stop().destroy()

        // kanału już nie ma na liście: akcja niczego nie otwiera – pulpit pojawia się wtedy (ekran główny motywu)
        MainActivity.resetStartForTest(); Prefs.lastChannel = "brak-takiego"
        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        assertEquals(listOf("ModernHomeActivity"), started(c2.get()))
        c2.pause().stop().destroy()

        // lista kanałów jako miejsce startu: pulpit od razu, jak dotąd
        MainActivity.resetStartForTest(); Prefs.startAction = StartActions.LIST
        val c3 = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(listOf("ModernHomeActivity"), started(c3.get()))
        c3.pause().stop().destroy()
    }

    @Test fun listIndependentStartActionsOpenImmediately() {
        for ((action, screen) in listOf(StartActions.STUBE to "STubeActivity", StartActions.STREMIO to "StremioActivity")) {
            MainActivity.resetStartForTest(); Prefs.startAction = action
            // bez przepuszczania kolejki głównego wątku: ekran otwarty już w onCreate, przed wczytaniem listy; bez pulpitu po drodze
            val c = Robolectric.buildActivity(MainActivity::class.java).create()
            assertEquals(listOf(screen), started(c.get()))
            c.start().resume(); idle(400)
            assertEquals("akcja startowa nie powtarza się po wczytaniu listy", emptyList<String>(), started(c.get()))
            c.pause().stop().destroy()
        }
        // Ustawienia: pulpit zostaje pod spodem (WSTECZ z Ustawień wraca na pulpit)
        MainActivity.resetStartForTest(); Prefs.startAction = StartActions.SETTINGS
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        assertEquals(listOf("ModernHomeActivity", "SettingsActivity"), started(c.get()))
        c.destroy()
    }

    @Test fun channelWaitsForNetworkAfterBootAndUserKeyCancelsIt() {
        Prefs.startAction = StartActions.LAST_CHANNEL
        MainActivity.coverForTest = true; MainActivity.onlineForTest = false
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        val a = c.get()
        assertEquals("bez sieci kanał jeszcze nie startuje", emptyList<String>(), started(a))
        assertTrue(a.startCoverShown)
        assertEquals(MainActivity.NET_WAIT_TEXT, a.window.decorView.findViewWithTag<android.view.View>(MainActivity.START_COVER_TAG)
            .let { v -> generateSequence(listOf(v)) { l -> l.flatMap { x -> (x as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).map(g::getChildAt) }.orEmpty() }.ifEmpty { null } }
                .flatten().filterIsInstance<TextView>().first().text.toString() })
        a.netAvailableForTest(); idle(100)
        assertEquals(listOf("PlayerActivity"), started(a)); assertEquals(1, a.netWaits)
        c.pause().stop().destroy()

        // limit czasu: po NET_WAIT_MS kanał startuje mimo braku sieci (odtwarzacz ma własne ponowienia)
        MainActivity.resetStartForTest(); MainActivity.coverForTest = true; MainActivity.onlineForTest = false
        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        assertEquals(emptyList<String>(), started(c2.get()))
        idle(MainActivity.NET_WAIT_MS + 200)
        assertEquals(listOf("PlayerActivity"), started(c2.get()))
        c2.pause().stop().destroy()

        // użytkownik przejął pilota w trakcie czekania: bez automatycznego startu, osłona znika
        MainActivity.resetStartForTest(); MainActivity.coverForTest = true; MainActivity.onlineForTest = false
        val c3 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        c3.get().onUserInteraction(); idle(100)
        assertFalse(c3.get().startCoverShown)
        idle(MainActivity.NET_WAIT_MS + 200)
        assertEquals(emptyList<String>(), started(c3.get()))
        c3.pause().stop().destroy()
    }

    @Test fun startCoverHidesListUntilChannelOpens() {
        Prefs.startAction = StartActions.LAST_CHANNEL
        MainActivity.coverForTest = true; MainActivity.onlineForTest = true
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        assertNotNull("osłona od pierwszej klatki", c.get().window.decorView.findViewWithTag<android.view.View>(MainActivity.START_COVER_TAG))
        c.start().resume(); idle(600)
        assertEquals(listOf("PlayerActivity"), started(c.get()))
        idle(MainActivity.COVER_OUT_MS + 100)
        assertNull(c.get().window.decorView.findViewWithTag<android.view.View>(MainActivity.START_COVER_TAG))
        c.pause().stop().destroy()
        // miejsce startu = lista kanałów: bez osłony
        MainActivity.resetStartForTest(); MainActivity.coverForTest = true; Prefs.startAction = StartActions.LIST
        val c2 = Robolectric.buildActivity(MainActivity::class.java).create()
        assertFalse(c2.get().startCoverShown)
        c2.destroy()
    }

    @Test fun systemHomeRepeatRightAfterBootKeepsStartScreen() {
        X25Theme.launcherForTest = true; X25Theme.refreshLauncher(ctx)
        HomeActivity.guardForTest = true; Prefs.homeBootId = ""
        Prefs.startAction = StartActions.LAST_CHANNEL
        idle(2_000)
        val h1 = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val i1 = startedIntents(h1.get()).single()
        assertEquals(MainActivity::class.java.name, i1.component!!.className)
        assertTrue(i1.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false))
        val m = Robolectric.buildActivity(MainActivity::class.java, i1).setup(); idle(600)
        assertEquals(listOf("PlayerActivity"), started(m.get()))
        // system woła ekran główny drugi raz kilka sekund po starcie, pilot nietknięty: nic nie przykrywa kanału
        idle(3_000)
        val h2 = Robolectric.buildActivity(HomeActivity::class.java).setup()
        assertEquals(emptyList<Intent>(), startedIntents(h2.get()))
        assertTrue(h2.get().isFinishing); assertEquals(1, HomeActivity.bootRepeats)
        // użytkownik nacisnął coś w aplikacji, potem HOME: zwykłe zachowanie – pulpit
        IptvApp.lastUserInputAt = android.os.SystemClock.elapsedRealtime(); idle(1_000)
        val h3 = Robolectric.buildActivity(HomeActivity::class.java).setup()
        assertEquals(listOf("ModernHomeActivity"), started(h3.get()))
        // po okresie ochronnym HOME także działa zwykle
        IptvApp.lastUserInputAt = 0; idle(HomeActivity.BOOT_GRACE_MS + 1_000)
        val h4 = Robolectric.buildActivity(HomeActivity::class.java).setup()
        assertEquals(listOf("ModernHomeActivity"), started(h4.get()))
        m.pause().stop().destroy()
    }

    @Test fun bootAlarmIsCancelledOnceAppIsOnScreen() {
        val am = ctx.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        Prefs.bootStart = true
        try {
            // Android 15+: „rozruch” zgłaszany aplikacji uruchomionej po wymuszonym zatrzymaniu to nie włączenie urządzenia – nic nie otwiera
            pl.iptv.tv.BootReceiver.realBootForTest = false
            pl.iptv.tv.BootReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(am.nextAlarmClock); assertNull(shadowOf(ctx).nextStartedActivity)
            pl.iptv.tv.BootReceiver.realBootForTest = true
            pl.iptv.tv.BootReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNotNull("alarm otwarcia ekranu zaplanowany", am.nextAlarmClock)
            // aplikacja pojawia się na ekranie – alarm nie ma już czego otwierać (dawniej 10 s po starcie otwierał drugą listę nad kanałem)
            val c = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra(MainActivity.EXTRA_SKIP_START, true)).setup()
            assertNull(am.nextAlarmClock)
            c.pause().stop().destroy()
        } finally { Prefs.bootStart = false; pl.iptv.tv.BootReceiver.realBootForTest = null }
    }

    // ---------- aktualizacja ----------

    @Test fun manifestPicksApkForDeviceAbiAndStreamsDownloadWithProgress() {
        val body = """{"versionCode":100,"versionName":"7.40","apk":"U.apk","apks":{"arm64-v8a":"A64.apk","armeabi-v7a":"A32.apk"},"notes":"n"}"""
        assertTrue(Updater.parseManifest("https://x.pl/r/iptvtv.json", body, listOf("arm64-v8a", "armeabi-v7a")).apkUrl.endsWith("/r/A64.apk"))
        assertTrue(Updater.parseManifest("https://x.pl/r/iptvtv.json", body, listOf("armeabi-v7a")).apkUrl.endsWith("/r/A32.apk"))
        assertTrue("inna architektura – plik uniwersalny", Updater.parseManifest("https://x.pl/r/iptvtv.json", body, listOf("x86_64", "arm64-v8a")).apkUrl.endsWith("/r/U.apk"))
        assertTrue(Updater.parseManifest("https://x.pl/r/iptvtv.json", """{"versionCode":1,"apk":"U.apk"}""", listOf("arm64-v8a")).apkUrl.endsWith("/r/U.apk"))
        assertEquals("12,5 z 100,0 MB", Updater.sizeText(13_107_200, 104_857_600)); assertEquals("1,0 MB", Updater.sizeText(1_048_576, -1))

        val data = ByteArray(700_000) { (it % 251).toByte() }
        val s = MockWebServer(); s.start()
        val old = Updater.retryDelaysMs; Updater.retryDelaysMs = listOf(10L, 10L)
        try {
            val out = File(ctx.cacheDir, "v740dl.bin")
            // 1. serwer chwilowo niedostępny (503), 2. połączenie zerwane w połowie pliku, 3. całość – plik kompletny, postęp rośnie do 100 %
            s.enqueue(MockResponse().setResponseCode(503))
            s.enqueue(MockResponse().setBody(okio.Buffer().write(data)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            s.enqueue(MockResponse().setBody(okio.Buffer().write(data)))
            val seen = ArrayList<Pair<Long, Long>>()
            Updater.fetchTo(s.url("/a.apk").toString(), out) { d, t -> seen += d to t }
            assertArrayEquals(data, out.readBytes())
            assertEquals(data.size.toLong() to data.size.toLong(), seen.last())
            assertTrue("postęp w wielu krokach", seen.size > 10)
            // przerwanie: bez ponowień i bez obejścia
            val before = s.requestCount
            s.enqueue(MockResponse().setBody(okio.Buffer().write(data)))
            assertNotNull(runCatching { Updater.fetchTo(s.url("/a.apk").toString(), out, alive = { false }) }.exceptionOrNull())
            assertEquals(before + 1, s.requestCount)
            // 404 – od razu błąd
            s.enqueue(MockResponse().setResponseCode(404))
            assertTrue(runCatching { Updater.fetchTo(s.url("/a.apk").toString(), out) }.exceptionOrNull()!!.message!!.contains("404"))
        } finally { s.shutdown(); Updater.retryDelaysMs = old }
    }

    @Test fun resumePointIsValidOnlyForNewerVersionAndShortTime() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java, Intent().putExtra("tab", 3)).create().get()
        UpdateResume.capture(settings); UpdateResume.arm(ctx)
        assertTrue(Prefs.updateResume.contains("SettingsActivity"))
        assertNull("ta sama wersja (instalacja się nie udała) – brak powrotu", UpdateResume.pending(ctx))
        assertEquals("nieważny zapis usunięty", "", Prefs.updateResume)

        pendingResume(SettingsActivity::class.java.name, Intent().putExtra("tab", 3))
        val p = UpdateResume.pending(ctx)!!
        assertEquals("SettingsActivity", p.screen); assertEquals(3, p.extras().getInt("tab"))
        assertEquals(SettingsActivity::class.java.name, UpdateResume.intentFor(ctx, p)!!.component!!.className)
        assertNotNull(UpdateResume.take(ctx)); assertNull("powrót wykonuje się raz", UpdateResume.take(ctx))

        pendingResume(SettingsActivity::class.java.name, ageMs = UpdateResume.MAX_AGE_MS + 5_000)
        assertNull("za stary zapis", UpdateResume.pending(ctx))
        // tylko ekrany menu tej aplikacji z listy – nic spoza niej
        assertNull(UpdateResume.intentFor(ctx, UpdateResume.Point("pl.iptv.tv.ui.LockActivity", "")))
        assertNull(UpdateResume.intentFor(ctx, UpdateResume.Point("com.obcy.SettingsActivity", "")))
        // dwa mechanizmy otwarcia po aktualizacji – działa tylko pierwszy
        assertTrue(UpdateResume.claimLaunch()); assertFalse(UpdateResume.claimLaunch()); assertTrue(UpdateResume.launchingNow)
    }

    @Test fun afterUpdateAppReturnsToScreenWhereUpdateStartedInsteadOfStartAction() {
        Prefs.startAction = StartActions.STUBE
        // Ustawienia (karta 9) – pulpit pod spodem, potem ten sam ekran z tą samą kartą; akcja startowa pominięta
        pendingResume(SettingsActivity::class.java.name, Intent().putExtra("tab", 9))
        val c = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra(MainActivity.EXTRA_AFTER_UPDATE, true)).setup(); idle(600)
        val got = startedIntents(c.get())
        assertEquals(listOf("ModernHomeActivity", "SettingsActivity"), got.map { it.component!!.className.substringAfterLast('.') })
        assertEquals(9, got.last().getIntExtra("tab", -1))
        assertEquals("SettingsActivity", c.get().restoredAfterUpdate); assertEquals("", Prefs.updateResume)
        // spóźniony zapasowy start (alarm): druga lista od razu się zamyka, nic nie przykrywa odtworzonego ekranu
        val late = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra(MainActivity.EXTRA_AFTER_UPDATE, true)).create()
        assertTrue(late.get().isFinishing); assertEquals(emptyList<String>(), started(late.get()))
        c.pause().stop().destroy()

        // kanał na żywo: ostatnio oglądany kanał, bez pulpitu
        MainActivity.resetStartForTest()
        pendingResume(PlayerActivity::class.java.name, Intent().putExtra(PlayerActivity.EXTRA_CHANNEL, Repository.channels[0].key))
        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        val i2 = startedIntents(c2.get()).single()
        assertEquals(PlayerActivity::class.java.name, i2.component!!.className)
        assertEquals("kanał oglądany w chwili aktualizacji (po przełączaniu), nie ten z otwarcia odtwarzacza", Prefs.lastChannel, i2.getStringExtra(PlayerActivity.EXTRA_CHANNEL))
        c2.pause().stop().destroy()

        // szczegóły Stremio: tablica Stremio pod spodem + ten sam tytuł
        MainActivity.resetStartForTest()
        pendingResume(StremioDetailActivity::class.java.name, Intent().putExtra(StremioDetailActivity.EXTRA_ID, "tt123").putExtra(StremioDetailActivity.EXTRA_TYPE, "movie"))
        val c3 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        val g3 = startedIntents(c3.get())
        assertEquals(listOf("StremioActivity", "StremioDetailActivity"), g3.map { it.component!!.className.substringAfterLast('.') })
        assertEquals("tt123", g3.last().getStringExtra(StremioDetailActivity.EXTRA_ID))
        c3.pause().stop().destroy()

        // pulpit → pulpit; lista kanałów → lista (bez pulpitu)
        MainActivity.resetStartForTest(); pendingResume(ModernHomeActivity::class.java.name)
        val c4 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        assertEquals(listOf("ModernHomeActivity"), started(c4.get())); c4.pause().stop().destroy()
        MainActivity.resetStartForTest(); pendingResume(MainActivity::class.java.name)
        val c5 = Robolectric.buildActivity(MainActivity::class.java).setup(); idle(600)
        assertEquals(emptyList<String>(), started(c5.get())); c5.pause().stop().destroy()
    }

    @Test fun homeAfterUpdateReturnsToSavedScreenNotDashboard() {
        X25Theme.launcherForTest = true; X25Theme.refreshLauncher(ctx)
        HomeActivity.guardForTest = true; Prefs.homeBootId = HomeActivity.bootId(ctx)      // ten sam rozruch – zwykłe HOME otwierałoby pulpit
        pendingResume(SettingsActivity::class.java.name)
        idle(2_000)
        val h = Robolectric.buildActivity(HomeActivity::class.java).setup()
        val i = startedIntents(h.get()).single()
        assertEquals(MainActivity::class.java.name, i.component!!.className)
        assertTrue(i.getBooleanExtra(MainActivity.EXTRA_AFTER_UPDATE, false))
        // odbiornik aktualizacji tuż potem: aplikacja już wraca – drugie HOME niczego nie otwiera
        idle(1_000)
        val h2 = Robolectric.buildActivity(HomeActivity::class.java).setup()
        assertEquals(emptyList<Intent>(), startedIntents(h2.get()))
    }

    @Test fun updateScreenShowsStagesFailureAndCancelClearsEverything() {
        Updater.uiForTest = true
        val host = Robolectric.buildActivity(SettingsActivity::class.java).setup(); idle(300)
        assertSame(host.get(), IptvApp.topActivity)
        val junk = File(ctx.cacheDir, "v740junk.apk").apply { writeBytes(ByteArray(4000) { 3 }) }
        assertTrue(Updater.begin(host.get(), Updater.Source.Apk(junk)))
        assertEquals("UpdateActivity", started(host.get()).single())
        assertEquals("SettingsActivity", UpdateResume.capturedPoint!!.screen)
        // plik nie jest poprawnym APK → etap sprawdzania kończy się błędem, bez zapisu punktu powrotu
        repeat(40) { if (Updater.state.value.stage != Updater.Stage.FAILED) { Thread.sleep(50); idle(50) } }
        assertEquals(Updater.Stage.FAILED, Updater.state.value.stage)
        assertEquals("", Prefs.updateResume)
        val u = Robolectric.buildActivity(UpdateActivity::class.java).setup(); idle(300)
        assertEquals(Updater.Stage.FAILED, u.get().shownStage)
        val primary = u.get().window.decorView.findViewWithTag<TextView>(UpdateActivity.TAG_PRIMARY)
        val secondary = u.get().window.decorView.findViewWithTag<TextView>(UpdateActivity.TAG_SECONDARY)
        assertEquals(UpdateActivity.BTN_RETRY, primary.text.toString()); assertEquals(UpdateActivity.BTN_CLOSE, secondary.text.toString())
        assertTrue(primary.isShown)
        // WSTECZ w trakcie instalacji nie działa; „Zamknij” po błędzie zamyka ekran i czyści stan
        secondary.performClick(); idle(200)
        assertEquals(Updater.Stage.IDLE, Updater.state.value.stage); assertTrue(u.get().isFinishing)
        host.pause().stop().destroy()

        // wynik instalacji z systemu: anulowanie = komunikat i brak powrotu po aktualizacji
        UpdateResume.capture(null)
        Updater.onInstallResult(ctx, android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED, "", null)
        assertEquals("", Prefs.updateResume)
        // bez ekranu (aplikacja w tle / testy): dawna cicha ścieżka nadal sprawdza plik
        Updater.resetForTest()
        assertFalse(Updater.handleIncoming(ctx, junk).first)
    }
}
