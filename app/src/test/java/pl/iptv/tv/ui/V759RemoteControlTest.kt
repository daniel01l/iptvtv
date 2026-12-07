package pl.iptv.tv.ui

import android.os.Looper
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSettings
import pl.iptv.shared.RelayCrypto
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.remote.LiveProbe
import pl.iptv.tv.remote.RemoteControl
import pl.iptv.tv.remote.RemoteDiag
import pl.iptv.tv.remote.RemoteRelay
import pl.iptv.tv.remote.RemoteServer
import java.io.File

/**
 * (Po 7.45) Zdalne sterowanie z D-iptv Admin: katalog ustawień (sprawdzanie wartości), pulpit Start (operacje, kopia),
 * kanały, włączenie z diagnostyką, diagnostyka łącza (HLS, kody HTTP, werdykt), odpowiedź przez przekaźnik (kompresja).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V759RemoteControlTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val R = RemoteControl
    private val D = RemoteDiag

    @Before fun setup() {
        Prefs.init(ctx); RemoteServer.init(ctx)
        Prefs.remove("start_layout"); StartLayout.resetForTest()
        val m3u = File(ctx.filesDir, "rc.m3u").apply { writeText("#EXTM3U\n#EXTINF:-1 group-title=\"Sport\",Sport HD\nhttp://a.test/1\n" +
            "#EXTINF:-1 group-title=\"Info\",TVN24\nhttp://a.test/2\n#EXTINF:-1 group-title=\"Info\",Polsat News\nhttp://a.test/3\n") }
        Repository.resetAllEdits(); runBlocking { Repository.loadPlaylist(m3u.absolutePath) }
    }
    @After fun tearDown() {
        R.launcher = null; R.diag = { c, ch, s, o, n -> RemoteDiag.run(c, ch, s, o, n) }
        Prefs.bootStart = false; Prefs.zapDelayMs = 250; Prefs.relayServer = ""; Prefs.adminCode = ""
        Prefs.remove("start_layout"); StartLayout.resetForTest()
        D.resolver = { h -> java.net.InetAddress.getAllByName(h).map { it.hostAddress.orEmpty() } }
    }

    @Test fun settingsCatalogValidatesKeysTypesAndRanges() {
        val l = R.settingsJson()
        val keys = (0 until l.length()).map { l.getJSONObject(it).getString("k") }
        assertTrue(keys.containsAll(listOf("start_action", "boot_start", "theme", "player_kind", "engine", "epg")))
        assertEquals(keys.size, keys.distinct().size)
        // każda pozycja wyboru ma etykiety i bieżący indeks z zakresu
        for (i in 0 until l.length()) l.getJSONObject(i).takeIf { it.getString("kind") == "c" }?.let { s ->
            assertTrue(s.getString("k"), s.getJSONArray("o").length() > 1); assertTrue(s.getString("k"), s.getInt("v") < s.getJSONArray("o").length())
        }
        val (n, err) = R.applySettings(JSONObject().put("boot_start", true).put("zap_ms", 0).put("nieznane", 1).put("start_action", 999).put("engine", "x"))
        assertEquals(2, n); assertEquals(3, err.size)
        assertTrue(Prefs.bootStart); assertEquals(R.ZAP_VALUES[0], Prefs.zapDelayMs)
        assertTrue(err.any { it.contains("nieznane") })
    }

    @Test fun startLayoutOperationsAndCopy() {
        val before = StartLayout.sections().size
        val s0 = R.startJson()
        assertEquals(before, s0.getJSONArray("sections").length())
        val kinds = s0.getJSONArray("kinds"); assertTrue(kinds.length() > 10)
        R.startOp(JSONObject().put("op", "add").put("kind", StartLayout.NOW).put("arg", StartLayout.SRC_FAV))
        val now = StartLayout.sections().last(); assertEquals(StartLayout.NOW, now.type); assertEquals(StartLayout.SRC_FAV, now.arg)
        assertEquals("Ulubione kanały", R.sourceLabel(now.type, now.arg))
        assertTrue(R.sources(StartLayout.CHANNELS).any { it.second == "Grupa: Sport" })
        R.startOp(JSONObject().put("op", "move").put("id", now.id).put("d", -100))
        assertEquals(now.id, StartLayout.sections().first().id)
        R.startOp(JSONObject().put("op", "hide").put("id", now.id).put("v", true)); assertTrue(StartLayout.section(now.id)!!.hidden)
        R.startOp(JSONObject().put("op", "title").put("id", now.id).put("v", "Teraz w TV")); assertEquals("Teraz w TV", StartLayout.section(now.id)!!.title)
        R.startOp(JSONObject().put("op", "style").put("id", now.id).put("f", "scale").put("v", 3)); assertEquals(3, StartLayout.section(now.id)!!.style.scale)
        R.startOp(JSONObject().put("op", "style").put("id", now.id).put("f", "scale").put("v", 99)); assertEquals(StartLayout.SCALES.size - 1, StartLayout.section(now.id)!!.style.scale)
        // kopia na inne urządzenie = eksport tego pulpitu i import
        val export = StartLayout.exportJson()
        R.startOp(JSONObject().put("op", "remove").put("id", now.id)); assertNull(StartLayout.section(now.id))
        R.startOp(JSONObject().put("op", "import").put("v", export)); assertEquals("Teraz w TV", StartLayout.section(now.id)!!.title)
        // błędy: nieznany rodzaj, brak sekcji
        assertFalse(R.execute(ctx, JSONObject().put("cmd", "rc_start_op").put("op", "add").put("kind", "nie-ma")).ok)
        assertFalse(R.execute(ctx, JSONObject().put("cmd", "rc_start_op").put("op", "move").put("id", "nie-ma").put("d", 1)).ok)
        R.startOp(JSONObject().put("op", "reset")); assertEquals(StartLayout.DEFAULT.map { it.id }, StartLayout.sections().map { it.id })
    }

    @Test fun channelSearchByNameNumberAndGroup() {
        assertEquals(listOf("TVN24"), names(R.channels("tvn")))
        assertEquals("Sport HD", names(R.channels("1")).first())
        assertEquals(listOf("TVN24", "Polsat News"), names(R.channels("Info")))
        assertEquals(3, R.channels("").getInt("total"))
    }
    private fun names(j: JSONObject) = j.getJSONArray("list").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("n") } }

    @Test fun playOpensPlayerOnlyWhenAllowedAndRunsDiagnostics() {
        val ch = Repository.channels.first { it.name == "TVN24" }
        var opened: android.content.Intent? = null
        R.launcher = { _, i -> opened = i }
        R.diag = { _, c, start, ok, note -> JSONObject().put("key", c.key).put("start", start).put("opened", ok).put("note", note) }
        // aplikacja w tle bez zgody na okna – odtwarzacz nie jest otwierany, diagnostyka mówi dlaczego
        ShadowSettings.setCanDrawOverlays(false)
        val r0 = R.execute(ctx, JSONObject().put("cmd", "rc_play").put("key", ch.key))
        assertNull(opened); assertFalse((r0.data as JSONObject).getBoolean("opened"))
        assertTrue((r0.data as JSONObject).getString("note").contains("Wyświetlanie nad innymi"))
        ShadowSettings.setCanDrawOverlays(true)
        val r = R.execute(ctx, JSONObject().put("cmd", "rc_play").put("key", ch.key))
        assertTrue(r.ok); assertEquals(ch.key, opened!!.getStringExtra(PlayerActivity.EXTRA_CHANNEL)); assertEquals(ch.key, Prefs.lastChannel)
        assertTrue((r.data as JSONObject).getBoolean("opened"))
        // sama diagnostyka nie otwiera odtwarzacza; nieznany kanał – błąd
        opened = null
        assertFalse((R.execute(ctx, JSONObject().put("cmd", "rc_diag").put("key", ch.key)).data as JSONObject).getBoolean("start")); assertNull(opened)
        assertFalse(R.execute(ctx, JSONObject().put("cmd", "rc_play").put("key", "brak")).ok)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @Test fun diagnosticRulesHttpHlsAndVerdict() {
        assertEquals(D.A_PROVIDER, D.classifyHttp(403).second); assertEquals(D.FAIL, D.classifyHttp(403).first)
        assertEquals(D.A_LINK, D.classifyHttp(404).second); assertEquals(D.OK, D.classifyHttp(206).first)
        assertEquals(D.A_PROVIDER, D.classifyHttp(503).second)
        val (v, seg) = D.parseHls("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\nhd/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nsd.m3u8\n", "http://x.test/live/master.m3u8")
        assertEquals(listOf("http://x.test/live/hd/index.m3u8" to 5_000_000L, "http://x.test/live/sd.m3u8" to 900_000L), v); assertTrue(seg.isEmpty())
        assertEquals(listOf("http://x.test/a/1.ts", "http://cdn.test/2.ts"), D.parseHls("#EXTM3U\n#EXTINF:6,\n1.ts\n#EXTINF:6,\nhttp://cdn.test/2.ts\n", "http://x.test/a/list.m3u8").second)
        // werdykt: sieć przed dostawcą, błąd przed ostrzeżeniem, brak problemów – null
        val c = listOf(RemoteDiag.Check("a", D.A_LINK, "L", D.WARN, "wolno"), RemoteDiag.Check("b", D.A_PROVIDER, "P", D.FAIL, "403"), RemoteDiag.Check("c", D.A_NET, "N", D.WARN, "słaby"))
        assertEquals(D.A_PROVIDER, D.verdict(c)!!.first)
        assertEquals(D.A_NET, D.verdict(c.filter { it.status == D.WARN })!!.first)
        assertNull(D.verdict(listOf(RemoteDiag.Check("x", D.A_APP, "A", D.INFO, "ok"))))
        assertEquals(8_000L, D.kbps(1_000_000, 1_000))
    }

    @Test fun linkCheckFollowsHlsToSegmentAndExplainsProviderErrors() {
        val s = MockWebServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse = when (r.path) {
                "/live/master.m3u8" -> MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nmedia.m3u8\n")
                "/live/media.m3u8" -> MockResponse().setBody("#EXTM3U\n#EXTINF:6,\nseg1.ts\n#EXTINF:6,\nseg2.ts\n")
                "/live/seg2.ts" -> MockResponse().setBody(Buffer().write(ByteArray(300_000)))
                "/blocked" -> MockResponse().setResponseCode(403)
                "/page" -> MockResponse().setHeader("Content-Type", "text/html").setBody("<html>Konto wygasło</html>")
                else -> MockResponse().setResponseCode(404)
            }
        }
        s.start()
        try {
            D.resolver = { listOf("127.0.0.1") }
            fun checks(path: String): List<RemoteDiag.Check> {
                val ch = pl.iptv.tv.data.Channel("k$path", "K", s.url(path).toString(), "G")
                val out = ArrayList<RemoteDiag.Check>()
                val m = D::class.java.getDeclaredMethod("link", pl.iptv.tv.data.Channel::class.java, MutableList::class.java).apply { isAccessible = true }
                m.invoke(D, ch, out); return out
            }
            val ok = checks("/live/master.m3u8")
            assertTrue(ok.toString(), ok.any { it.id == "hls" && it.status == D.OK })
            assertTrue(ok.first { it.id == "link" }.detail.contains("HTTP 200"))
            val b = checks("/blocked")
            assertEquals(D.A_PROVIDER, b.first { it.id == "link" }.area); assertEquals(D.FAIL, b.first { it.id == "link" }.status)
            assertEquals(D.A_PROVIDER, D.verdict(b)!!.first)
            assertEquals(D.FAIL, checks("/page").first { it.id == "content" }.status)
            assertEquals(D.A_LINK, checks("/nie-ma").first { it.id == "link" }.area)
            // DNS: domena dostawcy nie istnieje
            D.resolver = { throw java.net.UnknownHostException(it) }
            assertEquals(D.FAIL, checks("/live/master.m3u8").first { it.id == "dns" }.status)
        } finally { s.shutdown() }
    }

    /** Włączony kanał, który gra: bez drugiego połączenia ze strumieniem (konta z limitem 1 połączenia), werdykt bez problemów. */
    @Test fun playingChannelIsNotProbedTwice() {
        val s = MockWebServer()
        s.dispatcher = object : Dispatcher() { override fun dispatch(r: RecordedRequest) = if (r.path == "/204") MockResponse().setResponseCode(204) else MockResponse().setBody("x") }
        s.start()
        try {
            D.internetUrl = s.url("/204").toString(); D.resolver = { listOf("127.0.0.1") }
            val ch = pl.iptv.tv.data.Channel("live1", "Kanał", s.url("/stream.ts").toString(), "G")
            LiveProbe.reset(); LiveProbe.frame("Media3")
            val rep = D.run(ctx, ch, start = true, started = true)
            val checks = rep.getJSONArray("checks").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            assertEquals(listOf("/204"), (0 until s.requestCount).map { s.takeRequest().path })        // strumień nie był pobierany drugi raz
            assertTrue(checks.first { it.getString("id") == "link" }.getString("d").contains("Dane płyną"))
            assertEquals("play", checks.last().getString("id"))
            assertTrue(rep.getString("area") !in listOf(D.A_LINK, D.A_PROVIDER, D.A_APP))   // w Robolectric brak sieci urządzenia – obszar „net” możliwy
            // kanał bez obrazu po starcie – wtedy pełna próba łącza (kod HTTP serwera)
            LiveProbe.reset(); LiveProbe.error("Media3", "ERROR_CODE_IO_BAD_HTTP_STATUS")
            val rep2 = D.run(ctx, ch, start = true, started = true)
            assertTrue(rep2.getJSONArray("checks").toString().contains("HTTP 200"))
        } finally { s.shutdown(); D.internetUrl = "http://connectivitycheck.gstatic.com/generate_204" }
    }

    @Test fun playbackWatchUsesEngineIndependentProbe() {
        val out = ArrayList<RemoteDiag.Check>()
        LiveProbe.reset(); LiveProbe.error("LibVLC", "strumień nie odpowiada")
        D.watchPlayback(out, sleep = {}, waitMs = 1_000)
        assertEquals(D.FAIL, out.single().status); assertTrue(out.single().title.contains("LibVLC"))
        out.clear(); LiveProbe.reset(); LiveProbe.frame("LibVLC")
        D.watchPlayback(out, sleep = {}, waitMs = 1_000)
        assertTrue(out.single().status in listOf(D.OK, D.WARN)); assertTrue(out.single().detail.startsWith("Obraz po"))
        out.clear(); LiveProbe.reset()
        D.watchPlayback(out, sleep = {}, waitMs = 500)
        assertEquals(D.FAIL, out.single().status)
    }

    /** Polecenie z Admina przez przekaźnik → odpowiedź „result” z tym samym rid, skompresowana i zaszyfrowana kodem administratora. */
    @Test fun commandOverRelayRepliesWithPackedResult() {
        val store = mutableListOf<Triple<String, String, ByteArray?>>()
        val s = MockWebServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val path = r.path!!
                return when {
                    r.method == "PUT" -> { store += Triple(path.trim('/'), "", r.body.readByteArray()); MockResponse().setBody("{}") }
                    r.method == "POST" -> { store += Triple(path.trim('/'), r.body.readUtf8(), null); MockResponse().setBody("{}") }
                    path.contains("/json?poll=1") -> {
                        val topic = path.substringBefore("/json").trim('/')
                        MockResponse().setBody(store.mapIndexedNotNull { i, (t, msg, att) -> if (t != topic) null else JSONObject().put("id", "q$i").put("event", "message")
                            .put("message", msg).apply { if (att != null) put("attachment", JSONObject().put("url", s.url("/file/$i").toString())) }.toString() }.joinToString("\n"))
                    }
                    path.startsWith("/file/") -> MockResponse().setBody(Buffer().write(store[path.substringAfter("/file/").toInt()].third!!))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        s.start()
        try {
            Prefs.relayServer = s.url("/").toString(); Prefs.relaySince = ""; Prefs.remotePin = "1357"
            val admin = RelayCrypto.newCode(); Prefs.adminCode = admin
            val code = RemoteRelay.ensureCode()
            fun send(cmd: JSONObject) {
                val blob = RelayCrypto.encrypt(code, cmd.put("type", "cmd").put("pin", "1357").toString().toByteArray())
                Repository.http.newCall(okhttp3.Request.Builder().url(s.url("/${RelayCrypto.topic(code)}")).put(okhttp3.RequestBody.create(null, blob)).build()).execute().close()
            }
            send(JSONObject().put("cmd", "rc_settings").put("rid", "r1"))
            send(JSONObject().put("cmd", "rc_set").put("rid", "r2").put("values", JSONObject().put("boot_start", true)))
            assertEquals(2, RemoteRelay.pollOnce()); assertEquals(0, RemoteRelay.lastPollData)
            assertEquals(0, RemoteRelay.pollOnce())                      // te same wiadomości nie są wykonywane drugi raz
            val admTopic = RelayCrypto.adminTopic(admin)
            val replies = store.filter { it.first == admTopic }.map { (_, msg, att) ->
                JSONObject(RelayCrypto.unpack(admin, att ?: Base64.decode(msg, Base64.DEFAULT))) }
            assertEquals(listOf("r1", "r2"), replies.map { it.getString("rid") })
            assertTrue(replies.all { it.getString("type") == "result" && it.getBoolean("ok") && it.getInt("rc") == RemoteControl.VERSION })
            assertTrue(replies[0].get("data") is JSONArray); assertTrue(Prefs.bootStart)
            // katalog ustawień skompresowany (gzip wewnątrz szyfrowania) mieści się w wiadomości tekstowej przekaźnika
            val first = store.first { it.first == admTopic }
            assertNull(first.third); assertTrue(first.second.length <= RemoteRelay.TEXT_MAX)
            val raw = RelayCrypto.decrypt(admin, Base64.decode(first.second, Base64.DEFAULT))
            assertEquals(0x1F.toByte(), raw[0]); assertEquals(0x8B.toByte(), raw[1])
            // raport stanu zgłasza wersję zdalnego sterowania (bez kompresji – czytają go też starsze wersje Admina)
            RemoteRelay.report("test")
            val st = store.last { it.first == admTopic }
            assertEquals(RemoteControl.VERSION, JSONObject(String(RelayCrypto.decrypt(admin, Base64.decode(st.second, Base64.DEFAULT)))).getInt("rc"))
        } finally { s.shutdown() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun packRoundTripsSmallAndLargeTexts() {
        val code = RelayCrypto.newCode()
        val small = "{\"a\":1}"; val big = JSONObject().put("x", "ą".repeat(5_000)).toString()
        assertEquals(small, RelayCrypto.unpack(code, RelayCrypto.pack(code, small)))
        assertEquals(big, RelayCrypto.unpack(code, RelayCrypto.pack(code, big)))
        assertTrue(RelayCrypto.pack(code, big).size < big.toByteArray().size / 4)
        // starsze wiadomości (bez kompresji) czytane tak samo
        assertEquals(small, RelayCrypto.unpack(code, RelayCrypto.encrypt(code, small.toByteArray())))
    }
}
