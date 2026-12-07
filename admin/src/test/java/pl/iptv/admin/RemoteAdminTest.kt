package pl.iptv.admin

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import android.util.Base64
import android.widget.TextView
import androidx.core.app.NotificationCompat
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
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import pl.iptv.shared.ActivationFormat
import pl.iptv.shared.RelayCrypto

/**
 * Admin 2.5: zdalne sterowanie (polecenie z rid → odpowiedź urządzenia, załączniki i kompresja, zapamiętany stan, ekran),
 * sortowanie urządzeń, powiadomienia o aktywacji z akcją „Aktywuj” (telefon i zegarek).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RemoteAdminTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var srv: MockWebServer
    /** Wiadomości przekaźnika: temat, tekst, załącznik. */
    private val store = mutableListOf<Triple<String, String, ByteArray?>>()
    /** Polecenia odebrane przez „urządzenie”. */
    private val commands = mutableListOf<JSONObject>()
    private val devCode = RelayCrypto.newCode()
    /** Odpowiedź symulowanego urządzenia na polecenie (null – urządzenie milczy). */
    private var answer: (JSONObject) -> JSONObject? = { null }

    @Before fun setup() {
        Admin.init(ctx); Activations.init(ctx)
        Admin.devices().forEach { Admin.remove(it) }
        srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val path = r.path!!
                val topic = path.substringBefore("/json").substringBefore("?").trim('/')
                return when {
                    r.method == "PUT" && topic == RelayCrypto.topic(devCode) -> {
                        val cmd = JSONObject(String(RelayCrypto.decrypt(devCode, r.body.readByteArray()))); synchronized(store) { commands += cmd }
                        answer(cmd)?.let { reply(it) }
                        MockResponse().setBody("{}")
                    }
                    r.method == "PUT" -> { synchronized(store) { store += Triple(topic, "", r.body.readByteArray()) }; MockResponse().setBody("{}") }
                    r.method == "POST" -> { synchronized(store) { store += Triple(topic, r.body.readUtf8(), null) }; MockResponse().setBody("{}") }
                    path.contains("/json") -> {
                        val since = path.substringAfter("since=", "all").substringBefore("&")
                        val all = synchronized(store) { store.mapIndexedNotNull { i, (t, msg, att) -> if (t != topic) null else
                            JSONObject().put("id", "x$i").put("event", "message").put("message", msg).apply {
                                if (att != null) put("attachment", JSONObject().put("url", srv.url("/file/$i").toString())) }.toString() } }
                        val out = if (all.none { JSONObject(it).getString("id") == since }) all else all.dropWhile { JSONObject(it).getString("id") != since }.drop(1)
                        MockResponse().setBody(out.joinToString("\n"))
                    }
                    path.startsWith("/file/") -> MockResponse().setBody(Buffer().write(synchronized(store) { store[path.substringAfter("/file/").toInt()].third!! }))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        Admin.server = srv.url("/").toString()
        Admin.saveDeviceForTest(JSONObject().put("type", "status").put("id", "tv1").put("name", "Salon").put("code", devCode).put("pin", "1111")
            .put("act", "AAAA-BBBB").put("rc", 1).put("ts", System.currentTimeMillis()).put("ver", "7.46"))
    }

    @After fun tearDown() { srv.shutdown(); Admin.listener = null; Admin.devices().forEach { Admin.remove(it) }; Admin.server = ""; Admin.sortMode = Admin.SORT_NAME }

    /** Odpowiedź urządzenia do skrzynki administratora – duża jako załącznik (jak w D-iptv Player). */
    private fun reply(j: JSONObject) {
        val blob = RelayCrypto.pack(Admin.code, j.toString())
        val b64 = Base64.encodeToString(blob, Base64.NO_WRAP)
        synchronized(store) { store += if (b64.length <= 3_800) Triple(RelayCrypto.adminTopic(Admin.code), b64, null) else Triple(RelayCrypto.adminTopic(Admin.code), "", blob) }
    }
    private fun result(cmd: JSONObject, data: Any?, ok: Boolean = true, msg: String = "OK") = JSONObject().put("type", "result").put("id", "tv1")
        .put("rid", cmd.getString("rid")).put("cmd", cmd.getString("cmd")).put("ok", ok).put("msg", msg).put("rc", 1).put("ts", System.currentTimeMillis())
        .apply { if (data != null) put("data", data) }

    private fun settings(boot: Boolean) = JSONArray().put(JSONObject().put("k", "boot_start").put("g", "Start").put("t", "Uruchamiaj po włączeniu").put("kind", "b").put("v", boot))
        .put(JSONObject().put("k", "theme").put("g", "Wygląd").put("t", "Motyw").put("kind", "c").put("v", 0).put("o", JSONArray().put("Nowoczesny").put("Nowoczesny v2")))
        // dużo danych – odpowiedź idzie załącznikiem
        .apply { repeat(200) { put(JSONObject().put("k", "x$it").put("g", "Inne").put("t", java.util.UUID.randomUUID().toString()).put("kind", "t").put("v", java.util.UUID.randomUUID().toString())) } }

    @Test fun commandWithRidGetsReplyFromAttachmentAndStateIsCached() = runBlocking {
        answer = { c -> if (c.getString("cmd") == "rc_settings") result(c, settings(true)) else null }
        val d = Admin.device("tv1")!!
        assertEquals(1, d.rc)
        val r = Admin.call(d, "rc_settings", timeoutMs = 10_000)!!
        assertTrue(r.ok); assertEquals(202, (r.data as JSONArray).length())
        val cmd = commands.single()
        assertEquals("cmd", cmd.getString("type")); assertEquals("1111", cmd.getString("pin")); assertEquals(10, cmd.getString("rid").length)
        assertTrue(store.any { it.third != null })                                  // odpowiedź przyszła załącznikiem
        assertEquals(202, JSONArray(Admin.cache("tv1", "settings")!!).length())     // zapamiętany stan – ekran otwiera się od razu
        assertNotEquals(Admin.newRid(), Admin.newRid())
    }

    @Test fun silentDeviceGivesNoReply() = runBlocking {
        answer = { null }
        val t0 = System.currentTimeMillis()
        assertNull(Admin.call(Admin.device("tv1")!!, "rc_status", timeoutMs = 1_500))
        assertTrue(System.currentTimeMillis() - t0 < 6_000)
    }

    @Test fun oldCommandsAreAnsweredByStatusReportWithRid() = runBlocking {
        // dawne polecenie (np. odświeżenie listy) – urządzenie odpowiada raportem stanu z tym samym rid
        answer = { c -> JSONObject().put("type", "status").put("id", "tv1").put("name", "Salon").put("code", devCode).put("pin", "1111")
            .put("rid", c.getString("rid")).put("msg", "Odświeżono: 120 kanałów").put("ts", System.currentTimeMillis()).put("rc", 1) }
        val r = Admin.call(Admin.device("tv1")!!, "refresh", timeoutMs = 10_000)!!
        assertEquals("Odświeżono: 120 kanałów", r.msg)
    }

    private fun idleUntil(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end && !cond()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun texts(v: android.view.View, out: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView) out += v.text.toString()
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }

    @Test fun remoteScreenChangesSettingAndShowsDeviceState() {
        Admin.putCache("tv1", "channels", JSONObject().put("q", "").put("total", 3).put("list", JSONArray()).toString())
        Admin.putCache("tv1", "settings", settings(false).toString())
        answer = { c -> when (c.getString("cmd")) {
            "rc_set" -> result(c, settings(c.getJSONObject("values").getBoolean("boot_start")), msg = "Zmieniono ustawienia: 1")
            "rc_play" -> result(c, JSONObject().put("key", "k1").put("name", "TVN24").put("number", 2).put("area", "provider")
                .put("verdict", "Dostawca: HTTP 403").put("checks", JSONArray().put(JSONObject().put("id", "link").put("area", "provider").put("title", "Serwer").put("st", 2).put("d", "HTTP 403"))))
            else -> null
        } }
        val c = Robolectric.buildActivity(RemoteActivity::class.java, RemoteActivity.intent(ctx, "tv1")).setup()
        val a = c.get()
        try {
            a.selectTab(RemoteActivity.TAB_SETTINGS)
            val row = a.window.decorView.findViewWithTag<android.view.View>("set:boot_start")
            assertTrue(texts(row).contains("Wyłączone"))
            row.performClick()
            // od razu widać zmianę (⏳ do potwierdzenia), potem stan z odpowiedzi urządzenia
            assertTrue(texts(a.window.decorView.findViewWithTag("set:boot_start")).any { it.startsWith("⏳") })
            idleUntil { a.busy == 0 }
            assertEquals(true, commands.single { it.getString("cmd") == "rc_set" }.getJSONObject("values").getBoolean("boot_start"))
            assertTrue(texts(a.window.decorView.findViewWithTag("set:boot_start")).contains("Włączone"))
            // włączenie kanału z diagnostyką – werdykt i sprawdzenia w oknie, zapamiętane w karcie „Stan”
            a.play("k1", true)
            idleUntil { a.busy == 0 }
            assertEquals("Dostawca: HTTP 403", a.lastDiag!!.getString("verdict")); assertEquals(2, a.worst(a.lastDiag!!))
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
            a.selectTab(RemoteActivity.TAB_STATUS)
            assertTrue(texts(a.window.decorView).any { it.contains("HTTP 403") })
        } finally { c.pause().stop().destroy() }
    }

    @Test fun remoteStartEditorSendsOperationsAndShowsNewLayout() {
        fun layout(vararg ids: String) = JSONObject().put("max", 24).put("sections", JSONArray().apply { ids.forEach { put(JSONObject().put("id", it).put("type", it).put("label", it.uppercase()).put("title", "")) } })
            .put("kinds", JSONArray().put(JSONObject().put("key", "now").put("type", "now").put("label", "Co teraz leci").put("cat", 0).put("can", true).put("src", false)))
            .put("cats", JSONArray().put("Funkcje")).put("tabs", JSONArray()).put("opts", JSONObject()).put("export", "{\"format\":\"d-iptv-start\"}")
        Admin.putCache("tv1", "channels", JSONObject().put("list", JSONArray()).toString())
        Admin.putCache("tv1", "start", layout("fav", "apps").toString())
        answer = { c -> if (c.getString("cmd") == "rc_start_op") result(c, layout("fav", "apps", "now"), msg = "Dodano") else null }
        val c = Robolectric.buildActivity(RemoteActivity::class.java, RemoteActivity.intent(ctx, "tv1")).setup()
        val a = c.get()
        try {
            a.selectTab(RemoteActivity.TAB_START)
            assertNotNull(a.window.decorView.findViewWithTag<android.view.View>("sec:fav")); assertNull(a.window.decorView.findViewWithTag<android.view.View>("sec:now"))
            a.startOp(JSONObject().put("op", "add").put("kind", "now").put("arg", ""))
            idleUntil { a.busy == 0 }
            assertEquals("add", commands.last().getString("op"))
            assertNotNull(a.window.decorView.findViewWithTag<android.view.View>("sec:now"))
        } finally { c.pause().stop().destroy() }
    }

    @Test fun devicesSortModes() {
        fun dev(id: String, name: String, ts: Long, days: Int, ver: String, pending: Boolean = false) = Device(JSONObject().put("id", id).put("name", name).put("ts", ts)
            .put("days", days).put("ver", ver).put("act", id.uppercase()).put("pending", pending))
        val l = listOf(dev("b", "Babcia", 300, 40, "7.9"), dev("a", "Salon", 100, 2, "7.46"), dev("c", "Kuchnia", 200, -999, "7.10"), dev("p", "Nowy", 999, 1, "", pending = true))
        fun ids(m: Int) = Admin.sortDevices(l, m).map { it.id }
        assertEquals(listOf("b", "c", "a", "p"), ids(Admin.SORT_NAME))                // oczekujące zawsze na końcu
        assertEquals(listOf("b", "c", "a", "p"), ids(Admin.SORT_REPORT))
        assertEquals(listOf("a", "b", "c", "p"), ids(Admin.SORT_EXPIRY))              // bez daty – za listami z datą
        assertEquals(listOf("a", "b", "c", "p"), ids(Admin.SORT_CODE))
        assertEquals(listOf("b", "c", "a", "p"), ids(Admin.SORT_VERSION))             // 7.9 < 7.10 < 7.46 (liczbowo, nie tekstowo)
    }

    @Test fun activationSortModes() {
        val e = mapOf("AAAA-AAAA" to ActivationFormat.Entry(ActivationFormat.BLOCKED, note = "Zenek"),
            "BBBB-BBBB" to ActivationFormat.Entry("", note = "Adam", full = ActivationFormat.ACTIVE, admin = "x"),
            "CCCC-CCCC" to ActivationFormat.Entry(ActivationFormat.ACTIVE, note = "Basia"))
        val ts = mapOf("AAAA-AAAA" to 300L, "BBBB-BBBB" to 100L, "CCCC-CCCC" to 200L)
        fun s(m: Int) = Activations.sortCodes(e, m, { e.getValue(it).note }, { ts.getValue(it) })
        assertEquals(listOf("AAAA-AAAA", "CCCC-CCCC", "BBBB-BBBB"), s(Activations.ASORT_RECENT))
        assertEquals(listOf("BBBB-BBBB", "CCCC-CCCC", "AAAA-AAAA"), s(Activations.ASORT_NAME))
        assertEquals(listOf("AAAA-AAAA", "BBBB-BBBB", "CCCC-CCCC"), s(Activations.ASORT_CODE))
        assertEquals(listOf("CCCC-CCCC", "BBBB-BBBB", "AAAA-AAAA"), s(Activations.ASORT_STATUS))
        assertEquals("BBBB-BBBB", s(Activations.ASORT_MINE).first())
        assertEquals("BBBB-BBBB", s(Activations.ASORT_EDITION).first())
    }

    @Test fun activationAlertOnceWithActivateActionOnPhoneAndWatch() {
        if (!Activations.hasKey) Activations.generateKey()
        Activations.token = "gh-token"; Activations.repo = "u/r"
        Activations.relay = srv.url("/").toString().trimEnd('/')
        Activations.remember(mapOf("DONE-0001" to ActivationFormat.Entry(ActivationFormat.ACTIVE)))
        val topic = ActivationFormat.checkinTopic(Activations.publicKey)
        fun checkin(code: String, inst: String, ed: String) = synchronized(store) { store += Triple(topic,
            JSONObject().put("code", code).put("inst", inst).put("ts", System.currentTimeMillis()).put("ver", "7.46").put("model", "TCL 55C").put("ed", ed).toString(), null) }
        checkin("NEW1-2345", "i1", "full"); checkin("DONE-0001", "i2", "test")
        assertEquals(1, Alerts.check(ctx))
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val n = shadowOf(nm).allNotifications.single()
        assertEquals("Nowe urządzenie czeka na aktywację", n.extras.getString(NotificationCompat.EXTRA_TITLE))
        assertTrue(n.extras.getString(NotificationCompat.EXTRA_TEXT)!!.contains("NEW1-2345"))
        assertEquals(1, n.actions.size)                                                  // „Aktywuj” na telefonie
        assertEquals(1, NotificationCompat.WearableExtender(n).actions.size)             // i na zegarku
        // ta sama instalacja nie powiadamia drugi raz
        checkin("NEW1-2345", "i1", "full")
        assertEquals(0, Alerts.check(ctx))
        // wyłączone powiadomienia – nic
        Alerts.setEnabled(ctx, false); checkin("NEW2-2345", "i3", "test"); assertEquals(0, Alerts.check(ctx)); Alerts.setEnabled(ctx, true)
    }

    @Test fun activateFromNotificationWritesSignedList() {
        if (!Activations.hasKey) Activations.generateKey()
        Activations.token = "gh-token"; Activations.repo = "u/r"
        var saved: String? = null
        val gh = MockWebServer()
        gh.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse = when (r.method) {
                "GET" -> MockResponse().setResponseCode(404)
                else -> { saved = r.body.readUtf8(); MockResponse().setBody(JSONObject().put("content", JSONObject().put("sha", "s1")).toString()) }
            }
        }
        gh.start()
        try {
            Activations.api = gh.url("/").toString().trimEnd('/')
            ActivateReceiver().onReceive(ctx, android.content.Intent(ctx, ActivateReceiver::class.java).setAction(Alerts.ACTION_ACTIVATE)
                .putExtra(Alerts.EXTRA_CODE, "NEW1-2345").putExtra(Alerts.EXTRA_FULL, true))
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val end = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < end && shadowOf(nm).allNotifications.none { it.extras.getString(NotificationCompat.EXTRA_TITLE)?.startsWith("Aktywowano") == true }) Thread.sleep(20)
            assertTrue(shadowOf(nm).allNotifications.any { it.extras.getString(NotificationCompat.EXTRA_TITLE) == "Aktywowano NEW1-2345" })
            val file = String(Base64.decode(JSONObject(saved!!).getString("content"), Base64.DEFAULT))
            val (payload, _) = ActivationFormat.unwrap(file)
            assertEquals(ActivationFormat.ACTIVE, ActivationFormat.entries(payload).getValue("NEW1-2345").full)
            assertTrue(Activations.decided("NEW1-2345", "full"))                         // kolejne zgłoszenia już bez powiadomienia
        } finally { gh.shutdown(); Activations.api = "https://api.github.com" }
    }

    @Test fun pickSeparatesWaitingAndCopies() {
        val s = listOf(Activations.Seen("AAAA-AAAA", "i1", 1, "1", "m"), Activations.Seen("AAAA-AAAA", "i1", 5, "1", "m"), Activations.Seen("BBBB-BBBB", "i2", 2, "1", "m", "full"))
        val (w, cp) = Alerts.pick(s, emptySet(), { code, _ -> code == "BBBB-BBBB" }, { _, _ -> 2 })
        assertEquals(listOf("AAAA-AAAA"), w.map { it.code }); assertEquals(5L, w.single().ts)
        assertEquals(listOf("BBBB-BBBB"), cp.map { it.code })
        assertTrue(Alerts.pick(s, setOf(Alerts.key(w.single()), Alerts.dupKey(cp.single())), { c, _ -> c == "BBBB-BBBB" }, { _, _ -> 2 }).let { it.first.isEmpty() && it.second.isEmpty() })
    }
}
