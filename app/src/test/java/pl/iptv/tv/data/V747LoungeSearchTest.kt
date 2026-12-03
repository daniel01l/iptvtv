package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import pl.iptv.tv.ui.ColdStartGate
import pl.iptv.tv.ui.StartSearchUi
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * (Po 7.42) STube jako ekran aplikacji YouTube (kod z telewizora): rejestracja ekranu, kod, kanał poleceń, raport stanu;
 * strażnik zamrożonego obrazu po starcie (reguła próbek); sekcje wyszukiwarek na Start.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V747LoungeSearchTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var server: MockWebServer
    private val sent = CopyOnWriteArrayList<String>()
    @Volatile private var pollBody = ""

    private fun chunk(json: String) = "${json.length}\n$json"

    @Before fun setup() {
        Prefs.init(ctx); Prefs.ytLoungeState = ""; Prefs.ytLoungeOn = false; Prefs.startLayout = ""
        StartLayout.resetForTest(); ColdStartGate.resetForTest()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            @Volatile var polled = false
            override fun dispatch(r: RecordedRequest): MockResponse {
                val p = r.path.orEmpty(); val body = r.body.readUtf8()
                return when {
                    p.contains("generate_screen_id") -> MockResponse().setBody("screen123")
                    p.contains("get_lounge_token_batch") -> MockResponse().setBody("""{"screens":[{"screenId":"screen123","loungeToken":"tok-1","expiration":${System.currentTimeMillis() + 14L * 24 * 3600_000}}]}""")
                    p.contains("get_pairing_code") -> { sent += "code:$body"; MockResponse().setBody("123456789012") }
                    p.contains("/bc/bind") && r.method == "POST" && body.startsWith("count=0") ->
                        MockResponse().setBody(chunk("""[[0,["c","SID1","",8]],[1,["S","GS1"]],[2,["loungeStatus",{"devices":"[{\"type\":\"LOUNGE_SCREEN\",\"id\":\"a\"}]"}]]]"""))
                    p.contains("/bc/bind") && r.method == "POST" -> { sent += body; MockResponse().setBody("") }
                    p.contains("RID=rpc") -> if (!polled) { polled = true; MockResponse().setBody(pollBody) } else MockResponse().setBody("").setBodyDelay(30, TimeUnit.SECONDS)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        YtLounge.resetForTest(); YtLounge.base = server.url("/api/lounge").toString().trimEnd('/')
    }

    @After fun tearDown() { YtLounge.resetForTest(); runCatching { server.shutdown() }; Prefs.ytLoungeState = ""; Prefs.startLayout = ""; StartLayout.resetForTest(); ColdStartGate.resetForTest() }

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }; return cond() }

    @Test fun screenIsRegisteredOnceAndPairingCodeHasTwelveDigits() {
        val s = YtLounge.ensureScreen()
        assertEquals("screen123", s.id); assertEquals("tok-1", s.token); assertTrue(s.device.isNotBlank())
        // zapis przeżywa restart: ten sam ekran i urządzenie, bez nowych zapytań
        val before = server.requestCount
        YtLounge.resetForTest(); YtLounge.base = server.url("/api/lounge").toString().trimEnd('/')
        val again = YtLounge.ensureScreen()
        assertEquals(s.id, again.id); assertEquals(s.device, again.device); assertEquals(before, server.requestCount)
        val code = YtLounge.pairingCode(force = true)
        assertEquals("123456789012", code); assertEquals("123 456 789 012", YtLounge.formatCode(code))
        val req = sent.first { it.startsWith("code:") }
        assertTrue(req.contains("access_type=permanent")); assertTrue(req.contains("screen_id=screen123")); assertTrue(req.contains("lounge_token=tok-1"))
        // kod jest pamiętany kilka minut (bez kolejnego zapytania), „Nowy kod” pyta ponownie
        val n = sent.count { it.startsWith("code:") }
        YtLounge.pairingCode(); assertEquals(n, sent.count { it.startsWith("code:") })
        YtLounge.pairingCode(force = true); assertEquals(n + 1, sent.count { it.startsWith("code:") })
    }

    @Test fun chunkedChannelFormatIsParsedAcrossChunksAndBrokenInput() {
        val a = """[[3,["noop"]]]"""; val b = """[[4,["seekTo",{"newTime":"42.5"}]],[5,["pause"]]]"""
        val l = YtLounge.parseChunks(StringReader(chunk(a) + chunk(b)))
        assertEquals(listOf(3, 4, 5), l.map { it.first }); assertEquals("seekTo", l[1].second.getString(0)); assertEquals("42.5", l[1].second.getJSONObject(1).getString("newTime"))
        // polskie znaki liczone jak znaki (długość napisu), ucięta odpowiedź nie daje wyjątku
        val pl = """[[6,["remoteConnected",{"name":"Żółw – telefon","id":"x"}]]]"""
        assertEquals("Żółw – telefon", YtLounge.parseChunks(StringReader(chunk(pl))).single().second.getJSONObject(1).getString("name"))
        assertTrue(YtLounge.parseChunks(StringReader("999\n[[1,[\"no")).isEmpty())
        assertTrue(YtLounge.parseChunks(StringReader("śmieci")).isEmpty())
        assertEquals(mapOf("r1" to "Pixel"), YtLounge.remotesOf("""[{"type":"LOUNGE_SCREEN","id":"s"},{"type":"REMOTE_CONTROL","id":"r1","name":"Pixel"}]"""))
    }

    @Test fun phoneCommandsReachThePlayerAndStateGoesBack() {
        val calls = CopyOnWriteArrayList<String>()
        val ref = java.util.concurrent.atomic.AtomicReference<YtLounge.Snapshot?>(null)
        YtLounge.host = object : YtLounge.Host {
            override fun play(ids: List<String>, index: Int, startSec: Double) { calls += "play:${ids.joinToString("+")}@$index@$startSec"; ref.set(YtLounge.Snapshot(ids[index], startSec, 200.0, YtLounge.ST_PLAYING)) }
            override fun updateQueue(ids: List<String>) { calls += "queue:${ids.size}" }
            override fun resume() { calls += "resume" }
            override fun pause() { calls += "pause"; ref.set(ref.get()?.copy(state = YtLounge.ST_PAUSED)) }
            override fun stop() { calls += "stop"; ref.set(null) }
            override fun seek(sec: Double) { calls += "seek:$sec"; ref.set(ref.get()?.copy(posSec = sec)) }
            override fun next() { calls += "next" }
            override fun previous() { calls += "prev" }
            override fun setVolume(percent: Int) { calls += "vol:$percent" }
            override fun volume() = 40
            override fun snapshot() = ref.get()
            override fun remoteConnected(name: String) { calls += "remote:$name" }
        }
        pollBody = chunk("""[[3,["remoteConnected",{"name":"Pixel","id":"r1"}]],[4,["setPlaylist",{"videoId":"bbb","videoIds":"aaa,bbb,ccc","currentIndex":"1","currentTime":"12","listId":"L1"}]]]""") +
            chunk("""[[5,["seekTo",{"newTime":"90"}]],[6,["pause"]],[7,["setVolume",{"volume":"55"}]],[8,["updatePlaylist",{"videoIds":"bbb,ccc,ddd"}]],[9,["next"]]]""")
        YtLounge.start()
        assertTrue(waitFor(20_000) { calls.contains("next") })
        assertEquals(listOf("remote:Pixel", "play:aaa+bbb+ccc@1@12.0", "seek:90.0", "pause", "vol:55", "queue:3", "next"), calls.toList())
        assertEquals(YtLounge.Phase.LINKED, YtLounge.status.value.phase); assertEquals(listOf("Pixel"), YtLounge.status.value.remotes)
        // raporty: film, stan wstrzymany po pauzie, głośność; numeracja ofs rośnie po kolei, sesja z bind
        assertTrue("sent=" + sent, waitFor(20_000) { sent.any { it.contains("req0__sc=onVolumeChanged") } && sent.any { it.contains("req0__sc=onStateChange") && it.contains("req0_state=2") } })
        assertTrue(sent.any { it.contains("req0__sc=nowPlaying") && it.contains("req0_videoId=bbb") })
        assertTrue(sent.any { it.contains("req0__sc=onVolumeChanged") && it.contains("req0_volume=40") })
        val ofs = sent.filter { it.startsWith("count=1") }.map { Regex("ofs=(\\d+)").find(it)!!.groupValues[1].toInt() }
        assertEquals(ofs.indices.toList(), ofs)
        val post = generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList().first { it.method == "POST" && it.path.orEmpty().contains("SID=SID1") }
        assertTrue(post.path!!.contains("gsessionid=GS1")); assertTrue(post.path!!.contains("loungeIdToken=tok-1")); assertTrue(post.path!!.contains("device=LOUNGE_SCREEN"))
        // wyłączenie zapomina ekran – sparowane telefony tracą dostęp
        YtLounge.setEnabled(false)
        assertEquals(YtLounge.Phase.OFF, YtLounge.status.value.phase); assertEquals("", Prefs.ytLoungeState); assertFalse(Prefs.ytLoungeOn)
    }

    @Test fun frozenPictureRuleNeedsIdenticalNonUniformSamples() {
        val G = ColdStartGate
        fun frame(seed: Int) = IntArray(G.SAMPLE_W * G.SAMPLE_H) { i -> 0xFF000000.toInt() or (((i * 7 + seed * 13) and 0xFF) shl 16) or (((i * 3 + seed) and 0xFF) shl 8) or ((i + seed * 5) and 0xFF) }
        // jednolity obraz (czarny ekran, plansza jednego koloru) nie jest oceniany
        assertNull(G.signature(IntArray(G.SAMPLE_W * G.SAMPLE_H) { 0xFF000000.toInt() }))
        assertNull(G.signature(IntArray(G.SAMPLE_W * G.SAMPLE_H) { 0xFF202428.toInt() + (it and 1) }))
        val a = G.signature(frame(1))!!; val b = G.signature(frame(2))!!
        assertNotEquals(a, b); assertEquals(a, G.signature(frame(1)))
        val j = ColdStartGate.PictureJudge()
        // płynący obraz – nigdy; ta sama klatka PICTURE_SAME razy – zamrożenie; próbka nieczytelna zeruje licznik
        repeat(10) { assertFalse(j.feed(G.signature(frame(it + 10)))) }
        assertFalse(j.feed(a)); assertFalse(j.feed(a)); assertTrue(j.feed(a))
        j.reset(); assertFalse(j.feed(a)); assertFalse(j.feed(a)); assertFalse(j.feed(null)); assertFalse(j.feed(a)); assertFalse(j.feed(a)); assertTrue(j.feed(a))
        // budżet restartów na uruchomienie aplikacji
        assertEquals(G.PICTURE_KICKS, G.pictureKicksLeft)
        repeat(G.PICTURE_KICKS) { assertTrue(G.takePictureKick()) }
        assertFalse(G.takePictureKick()); assertEquals(0, G.pictureKicksLeft)
    }

    @Test fun searchSectionsCanBeAddedOncePerKindAndSuggestionsAreMerged() {
        val SL = StartLayout
        assertNotNull(SL.kind(SL.SEARCH_STUBE)); assertNotNull(SL.kind(SL.SEARCH_STREMIO))
        val s = SL.add(SL.SEARCH_STUBE)!!; val t = SL.add(SL.SEARCH_STREMIO)!!
        assertFalse(SL.canAdd(SL.SEARCH_STUBE)); assertFalse(SL.canAdd(SL.SEARCH_STREMIO))
        SL.resetForTest()
        assertEquals(listOf(SL.SEARCH_STUBE, SL.SEARCH_STREMIO), SL.sections().takeLast(2).map { it.type })
        assertTrue(SL.move(t.id, -1000)); assertEquals(t.id, SL.sections().first().id)
        SL.remove(s.id); assertTrue(SL.canAdd(SL.SEARCH_STUBE))
        // podpowiedzi: bez powtórzeń (wielkość liter), puste pominięte, limit wierszy, kolejność źródeł zachowana
        assertEquals(listOf("Dawid Podsiadło", "dawid kwiatkowski", "dawid"), StartSearchUi.merge(listOf("Dawid Podsiadło", " "), listOf("dawid podsiadło", "dawid kwiatkowski"), listOf("dawid")))
        assertEquals(StartSearchUi.MAX_ROWS, StartSearchUi.merge((1..30).map { "fraza $it" }).size)
        // lista podpowiedzi kończy się nad klawiaturą: okno zmniejszone, wysokość zgłoszona, pływająca klawiatura TV, brak klawiatury
        assertEquals(600, StartSearchUi.bottomLimit(600, 1080, true, 0, false)); assertEquals(680, StartSearchUi.bottomLimit(1080, 1080, true, 400, false))
        assertEquals((1080 * StartSearchUi.TV_FLOATING_IME_TOP).toInt(), StartSearchUi.bottomLimit(1080, 1080, true, 0, true)); assertEquals(583, StartSearchUi.bottomLimit(1080, 1080, false, 0, true)); assertEquals(1080, StartSearchUi.bottomLimit(1080, 1080, false, 0, false))
        assertEquals(StartSearchUi.HINT_STREMIO, StartSearchUi.hint(StartSearchUi.STREMIO)); assertEquals(StartSearchUi.HINT_STUBE, StartSearchUi.hint(StartSearchUi.STUBE))
    }
}
