package pl.iptv.tv.gallerycast

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.gallerycast.ui.CastPhotoDecoder
import pl.iptv.tv.gallerycast.ui.GalleryCastActivity
import pl.iptv.tv.remote.RemoteServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.Socket
import java.time.Duration

/** (po 7.46) Galeria z telefonu – etapy 1 i 2: multipart strumieniem, sesja, WebSocket, ekran telewizora z pilotem. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V773GalleryCastTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() {
        Prefs.init(ctx); Prefs.remotePin = "4321"
        GalleryCastServer.resetForTest(); RemoteServer.stop()
        CastMediaStore.freeBytes = { Long.MAX_VALUE }
    }
    @After fun tearDown() { GalleryCastServer.resetForTest(); RemoteServer.stop() }

    private fun jpeg(w: Int, h: Int, color: Int = Color.RED): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    private fun multipart(boundary: String, name: String, data: ByteArray, taken: Long = 0): ByteArray = ByteArrayOutputStream().apply {
        write("--$boundary\r\nContent-Disposition: form-data; name=\"taken\"\r\n\r\n$taken\r\n".toByteArray())
        write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
        write(data)
        write("\r\n--$boundary--\r\n".toByteArray())
    }.toByteArray()

    @Test fun multipartIsStreamedExactlyAcrossBufferBoundaries() {
        val boundary = "----WebKitFormBoundaryAbC123"
        // treść większa niż kilka buforów, z fragmentami podobnymi do granicy (także na styku porcji)
        val data = ByteArray(5 * CastMediaStore.BUFFER + 777) { (it * 31 + 7).toByte() }
        val fake = "\r\n--$boundary".toByteArray(); val near = "\r\n--$boundary".dropLast(1).toByteArray()
        System.arraycopy(near, 0, data, CastMediaStore.BUFFER - 5, near.size)
        System.arraycopy(fake.copyOf(fake.size - 2), 0, data, 3 * CastMediaStore.BUFFER, fake.size - 2)
        val r = MultipartReader(ByteArrayInputStream(multipart(boundary, "a.jpg", data, 99)), boundary)
        val p1 = r.nextPart()!!; assertEquals("taken", p1.name); assertEquals("99", r.readSmall(100))
        val p2 = r.nextPart()!!; assertEquals("a.jpg", p2.filename)
        val out = ByteArrayOutputStream(); assertEquals(data.size.toLong(), r.copyBody(out))
        assertArrayEquals(data, out.toByteArray())
        assertNull(r.nextPart())
    }

    @Test fun storeWritesSessionFilesRejectsUnknownAndCleansUp() {
        GalleryCastServer.begin(ctx)
        val b = "XyZ"
        val it = CastMediaStore.receive(ctx, "multipart/form-data; boundary=$b", ByteArrayInputStream(multipart(b, "IMG_1.JPG", jpeg(640, 480), 1000)), -1)
        assertFalse(it.video); assertTrue(it.file.exists()); assertEquals(File(ctx.cacheDir, CastMediaStore.DIR), it.file.parentFile!!.parentFile); assertEquals("IMG_1.JPG", it.file.name)
        assertNotNull("miniatura", it.thumb); assertEquals(1000, it.taken)
        try { CastMediaStore.receive(ctx, "multipart/form-data; boundary=$b", ByteArrayInputStream(multipart(b, "x.exe", ByteArray(10))), -1); fail() } catch (_: java.io.IOException) {}
        assertTrue(File(ctx.cacheDir, CastMediaStore.DIR).listFiles()!!.none { f -> f.name.endsWith(".part") })
        // za mało miejsca – nic nie zapisane
        CastMediaStore.freeBytes = { 100L * 1024 * 1024 }
        try { CastMediaStore.receive(ctx, "multipart/form-data; boundary=$b", ByteArrayInputStream(multipart(b, "v.mp4", ByteArray(10))), 2000); fail() } catch (_: java.io.IOException) {}
        assertEquals(true, CastMediaStore.kindOf("film.MOV", null)); assertEquals(false, CastMediaStore.kindOf("x", "image/heic")); assertNull(CastMediaStore.kindOf("a.pdf", null))
        GalleryCastServer.end()
        assertFalse("katalog sesji usunięty", File(ctx.cacheDir, CastMediaStore.DIR).exists())
    }

    @Test fun orderByTakenKeepsCurrentItemAndCommandsChangeState() {
        GalleryCastServer.begin(ctx)
        fun item(id: String, t: Long, video: Boolean = false) = CastItem(id, "$id.jpg", File("/x/$id"), video, 1, t, null)
        GalleryCastServer.add(item("b", 200)); GalleryCastServer.add(item("c", 300))
        GalleryCastServer.go(1)
        assertEquals("c", GalleryCastServer.state.value.current!!.id)
        GalleryCastServer.add(item("a", 100))      // starsze zdjęcie – przed bieżącym, bieżący zostaje
        assertEquals(listOf("a", "b", "c"), GalleryCastServer.state.value.items.map { it.id })
        assertEquals("c", GalleryCastServer.state.value.current!!.id)
        GalleryCastServer.step(1); assertEquals("a", GalleryCastServer.state.value.current!!.id)   // zawijanie
        assertTrue(GalleryCastServer.handleMessage(JSONObject().put("t", "slideshow").put("on", true).put("interval", 10)))
        assertTrue(GalleryCastServer.state.value.slideshow); assertEquals(10, GalleryCastServer.state.value.interval)
        GalleryCastServer.handleMessage(JSONObject().put("t", "rotate")); GalleryCastServer.handleMessage(JSONObject().put("t", "rotate"))
        assertEquals(180, GalleryCastServer.state.value.rotationOf("a"))
        GalleryCastServer.add(item("v", 400, video = true)); GalleryCastServer.go(3); GalleryCastServer.rotate()
        assertEquals("film się nie obraca", 0, GalleryCastServer.state.value.rotationOf("v"))
        assertEquals("""dGhlIHNhbXBsZSBub25jZQ==""".let { GalleryCastServer.acceptKey(it) }, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
    }

    // ---------- prawdziwy serwer: wysyłanie i WebSocket ----------

    private fun upload(name: String, data: ByteArray, pin: String = "4321"): Pair<Int, String> {
        val b = "B0und4ry"; val body = multipart(b, name, data, 5)
        Socket("127.0.0.1", RemoteServer.port).use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().apply {
                write(("POST ${GalleryCastServer.UPLOAD} HTTP/1.1\r\nHost: x\r\nx-pin: $pin\r\nContent-Type: multipart/form-data; boundary=$b\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray())
                write(body); flush()
            }
            val resp = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            return resp.substringAfter(" ").take(3).toInt() to resp.substringAfter("\r\n\r\n")
        }
    }

    private class Ws(port: Int) {
        val s = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
        private val inp = DataInputStream(s.getInputStream())
        init {
            s.getOutputStream().write("GET /ws/cast HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n".toByteArray())
            val head = StringBuilder(); while (!head.endsWith("\r\n\r\n")) head.append(inp.read().toChar())
            check(head.startsWith("HTTP/1.1 101")) { head.toString() }
        }
        fun send(j: JSONObject) {
            val p = j.toString().toByteArray(); val mask = byteArrayOf(1, 2, 3, 4)
            val o = ByteArrayOutputStream(); o.write(0x81); o.write(0x80 or p.size); o.write(mask)
            p.forEachIndexed { i, x -> o.write(x.toInt() xor mask[i % 4].toInt()) }
            s.getOutputStream().write(o.toByteArray())
        }
        fun next(): JSONObject {
            while (true) {
                val b0 = inp.readUnsignedByte(); var len = inp.readUnsignedByte() and 0x7F
                if (len == 126) len = inp.readUnsignedShort()
                val p = ByteArray(len); inp.readFully(p)
                if (b0 and 0x0F == 1) return JSONObject(String(p))
            }
        }
        fun until(t: String, ok: (JSONObject) -> Boolean = { true }): JSONObject { repeat(30) { val j = next(); if (j.optString("t") == t && ok(j)) return j }; error("brak $t") }
    }

    @Test fun phoneUploadsOverServerAndControlsViaWebSocket() {
        // bez sesji – odrzucone
        assertTrue(RemoteServer.start(ctx))
        assertEquals(409, upload("a.jpg", jpeg(100, 80)).first)
        GalleryCastServer.begin(ctx)
        assertTrue(GalleryCastPage.html("TV").contains("/ws/cast"))
        assertEquals(403, upload("a.jpg", jpeg(100, 80), pin = "0000").first)
        val ws = Ws(RemoteServer.port)
        ws.send(JSONObject().put("t", "auth").put("pin", "4321"))
        assertEquals(0, ws.until("state").getJSONArray("items").length())
        val (code, body) = upload("Wakacje 1.jpg", jpeg(800, 600))
        assertEquals(body, 200, code)
        val st = ws.until("state") { it.getJSONArray("items").length() == 1 }
        assertEquals("Wakacje 1.jpg", st.getJSONArray("items").getJSONObject(0).getString("name"))
        assertEquals(1, GalleryCastServer.uploads)
        upload("b.jpg", jpeg(400, 300))
        ws.until("state") { it.getJSONArray("items").length() == 2 }
        ws.send(JSONObject().put("t", "next"))
        ws.until("state") { it.getInt("index") == 1 }
        ws.send(JSONObject().put("t", "slideshow").put("on", true))
        ws.until("state") { it.getBoolean("slideshow") }
        // miniatura z kodem PIN
        val id = GalleryCastServer.state.value.items[0].id
        Socket("127.0.0.1", RemoteServer.port).use { s ->
            s.getOutputStream().write("GET ${GalleryCastServer.THUMB}?id=$id&p=4321 HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertTrue(s.getInputStream().readBytes().toString(Charsets.ISO_8859_1).let { it.startsWith("HTTP/1.1 200") && "image/jpeg" in it })
        }
        GalleryCastServer.end()
        assertEquals("ended", ws.until("ended").getString("t"))
        ws.s.close()
    }

    // ---------- ekran telewizora ----------

    @Test fun decoderSamplesLargePhotoToScreenAndAppliesRotation() = runBlocking {
        val f = File(ctx.cacheDir, "big.jpg").apply { writeBytes(jpeg(4000, 3000)) }
        val b = CastPhotoDecoder.decode(ctx, f)!!
        val (tw, th) = CastPhotoDecoder.target(ctx)
        assertTrue("${b.width}x${b.height} ≤ $tw x $th", b.width <= tw && b.height <= th && b.width <= CastPhotoDecoder.MAX_W)
        assertEquals(4, CastMediaStore.sampleFor(8000, 6000, 3840, 2160))
        val r = CastPhotoDecoder.load(ctx, "big", f, 90)!!
        assertEquals("obrót 90° zamienia wymiary", b.width, r.height)
    }

    @Test fun tvScreenRemoteNavigationStripAndExit() {
        val ctl = Robolectric.buildActivity(GalleryCastActivity::class.java).setup()
        val a = ctl.get()
        fun idle() { repeat(4) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)) } }
        fun key(code: Int) { a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0)); a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, code, 0)); idle() }
        idle()
        assertTrue("pusta sesja – kod QR", a.emptyShown)
        val b = "zz"
        for ((i, n) in listOf("p1.jpg", "p2.jpg", "p3.jpg").withIndex())
            GalleryCastServer.add(CastMediaStore.receive(ctx, "multipart/form-data; boundary=$b", ByteArrayInputStream(multipart(b, n, jpeg(320, 240), 100L + i)), -1))
        idle(); Thread.sleep(300); idle()
        assertFalse(a.emptyShown)
        assertEquals(0, a.stateNow.index)
        key(KeyEvent.KEYCODE_DPAD_RIGHT); assertEquals(1, a.stateNow.index)
        key(KeyEvent.KEYCODE_DPAD_LEFT); key(KeyEvent.KEYCODE_DPAD_LEFT); assertEquals("zawija na koniec", 2, a.stateNow.index)
        key(KeyEvent.KEYCODE_DPAD_CENTER); assertTrue("OK – pokaz slajdów", a.stateNow.slideshow)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6)); idle()
        assertEquals("pokaz przeszedł dalej", 0, a.stateNow.index)
        key(KeyEvent.KEYCODE_DPAD_CENTER); assertFalse(a.stateNow.slideshow)
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertTrue("▼ – miniatury", a.stripOpen)
        key(KeyEvent.KEYCODE_BACK); idle(); assertFalse(a.stripOpen)
        assertTrue(a.photo.shown > 0)
        ctl.pause().stop().destroy()
    }
}
