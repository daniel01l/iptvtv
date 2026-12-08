package pl.iptv.tv.gallerycast

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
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
import pl.iptv.tv.data.StartLayout
import pl.iptv.tv.filemanager.FileRepository
import pl.iptv.tv.filemanager.ui.FileManagerActivity
import pl.iptv.tv.gallerycast.ui.GalleryCastActivity
import pl.iptv.tv.remote.RemoteServer
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** (po 7.46) Galeria z telefonu – etap 3: dwa telefony naraz, tryb galerii od pierwszego pliku, zapis sesji do folderu, sprzątanie. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V774GalleryCastStage3Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setup() {
        Prefs.init(ctx); Prefs.remotePin = "4321"
        GalleryCastServer.resetForTest(); RemoteServer.stop()
        CastMediaStore.freeBytes = { Long.MAX_VALUE }
        FileRepository.init(ctx)
    }
    @After fun tearDown() { GalleryCastServer.resetForTest(); RemoteServer.stop() }

    private fun jpeg(color: Int): ByteArray {
        val b = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    private fun body(b: String, name: String, data: ByteArray, taken: Long) = ByteArrayOutputStream().apply {
        write("--$b\r\nContent-Disposition: form-data; name=\"taken\"\r\n\r\n$taken\r\n".toByteArray())
        write("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
        write(data); write("\r\n--$b--\r\n".toByteArray())
    }.toByteArray()

    /** Wysyłanie jak przeglądarka telefonu; [pauseAfter] – część treści, potem czekanie na [go] (plik „w drodze”). */
    private fun upload(name: String, data: ByteArray, taken: Long, pauseAfter: Int = -1, sent: CountDownLatch? = null, go: CountDownLatch? = null): Int {
        val b = "phone$taken"; val all = body(b, name, data, taken)
        Socket("127.0.0.1", RemoteServer.port).use { s ->
            s.soTimeout = 15_000
            val o = s.getOutputStream()
            o.write("POST ${GalleryCastServer.UPLOAD} HTTP/1.1\r\nHost: x\r\nx-pin: 4321\r\nContent-Type: multipart/form-data; boundary=$b\r\nContent-Length: ${all.size}\r\n\r\n".toByteArray())
            if (pauseAfter > 0) { o.write(all, 0, pauseAfter); o.flush(); sent?.countDown(); go?.await(10, TimeUnit.SECONDS); o.write(all, pauseAfter, all.size - pauseAfter) }
            else o.write(all)
            o.flush()
            return s.getInputStream().readBytes().toString(Charsets.UTF_8).substringAfter(" ").take(3).toInt()
        }
    }

    private class Ws(port: Int) {
        val s = Socket("127.0.0.1", port).apply { soTimeout = 8000 }
        private val inp = DataInputStream(s.getInputStream())
        init {
            s.getOutputStream().write("GET /ws/cast HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n".toByteArray())
            val head = StringBuilder(); while (!head.endsWith("\r\n\r\n")) head.append(inp.read().toChar())
            send(JSONObject().put("t", "auth").put("pin", "4321"))
        }
        fun send(j: JSONObject) {
            val p = j.toString().toByteArray(); val mask = byteArrayOf(9, 8, 7, 6)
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
        fun untilItems(n: Int): JSONObject { repeat(60) { val j = next(); if (j.optString("t") == "state" && j.getJSONArray("items").length() == n) return j }; error("brak $n") }
    }

    @Test fun twoPhonesUploadAtTheSameTimeIntoOneSharedShow() {
        GalleryCastServer.begin(ctx)
        val a = Ws(RemoteServer.port); val b = Ws(RemoteServer.port)
        val deadline = System.currentTimeMillis() + 5000
        while (GalleryCastServer.stats.value.phones < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("dwa telefony połączone", 2, GalleryCastServer.stats.value.phones)
        // każdy telefon wysyła po 3 zdjęcia, po 2 naraz – razem do 4 równoczesnych wysyłek
        val codes = java.util.Collections.synchronizedList(ArrayList<Int>())
        val threads = (0 until 4).map { t -> Thread { for (k in 0 until if (t < 2) 2 else 1) {
            val phone = if (t % 2 == 0) "A" else "B"
            codes += upload("tel$phone-$t-$k.jpg", jpeg(if (phone == "A") Color.RED else Color.BLUE), 1000L * t + k)
        } } }
        threads.forEach { it.start() }; threads.forEach { it.join(30_000) }
        assertEquals(List(6) { 200 }, codes.toList())
        val sa = a.untilItems(6); val sb = b.untilItems(6)
        // ostatni stan rozesłany = stan bieżący (rozsyłanie po kolei – bez nieaktualnych stanów na końcu)
        assertEquals(6, GalleryCastServer.stateJson().getJSONArray("items").length())
        assertEquals("oba telefony widzą ten sam pokaz", sa.getJSONArray("items").toString(), sb.getJSONArray("items").toString())
        val st = GalleryCastServer.state.value
        assertEquals("kolejność wg daty wykonania", st.items.sortedBy { it.taken }.map { it.id }, st.items.map { it.id })
        assertEquals(6, GalleryCastServer.stats.value.received)
        assertTrue(GalleryCastServer.stats.value.incoming.isEmpty())
        // telefon B steruje, telefon A widzi zmianę
        val target = (GalleryCastServer.state.value.index + 3) % 6   // inny niż bieżący (wstawianie starszych zdjęć przesuwa indeks)
        b.send(JSONObject().put("t", "go").put("index", target))
        var seen = false
        for (k in 0 until 20) { val j = a.next(); if (j.optString("t") == "state" && j.getInt("index") == target) { seen = true; break } }
        assertTrue("telefon A widzi wybór telefonu B", seen)
        assertEquals(target, GalleryCastServer.state.value.index)
        a.s.close()
        val until = System.currentTimeMillis() + 5000
        while (GalleryCastServer.stats.value.phones != 1 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals("rozłączony telefon odliczony", 1, GalleryCastServer.stats.value.phones)
        b.s.close()
    }

    @Test fun firstIncomingFileSwitchesWaitingScreenToGalleryWithCornerQr() {
        val ctl = Robolectric.buildActivity(GalleryCastActivity::class.java).setup()
        val act = ctl.get()
        fun idle() { repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300)) } }
        idle()
        assertTrue("ekran oczekiwania z kodem QR", act.emptyShown); assertFalse(act.cornerShown)
        assertTrue(act.statsText, act.statsText.contains("Telefony: 0"))
        val data = ByteArray(600_000) { (it % 251).toByte() } + jpeg(Color.GREEN)
        val sent = CountDownLatch(1); val go = CountDownLatch(1)
        var code = 0
        val t = Thread { code = upload("Plaza.jpg", data, 5, pauseAfter = 300_000, sent = sent, go = go) }.apply { start() }
        assertTrue(sent.await(10, TimeUnit.SECONDS))
        val until = System.currentTimeMillis() + 5000
        while (!GalleryCastServer.stats.value.receiving && System.currentTimeMillis() < until) Thread.sleep(20)
        Thread.sleep(300); idle()
        assertFalse("pierwszy plik w drodze – karta oczekiwania znika", act.emptyShown)
        assertTrue("plakietka QR w rogu", act.cornerShown)
        assertTrue(act.receivingShown); assertTrue(act.cornerText, act.cornerText.startsWith("Odbieranie: Plaza.jpg"))
        go.countDown(); t.join(15_000)
        assertEquals(200, code)
        idle(); Thread.sleep(200); idle()
        assertFalse(act.receivingShown)
        assertTrue("galeria zostaje, QR w rogu dla kolejnego telefonu", act.cornerShown)
        assertTrue(act.cornerText, act.cornerText.contains("pliki: 1"))
        ctl.pause().stop().destroy()
    }

    @Test fun wholeSessionIsSavedToFolderChosenInFileManagerWithPhoneNames() {
        GalleryCastServer.begin(ctx)
        val b = "s"
        for ((i, n) in listOf("IMG_2001.jpg", "Wideo z plaży.mp4").withIndex()) {
            val data = if (n.endsWith("jpg")) jpeg(Color.YELLOW) else ByteArray(5000) { 1 }
            GalleryCastServer.add(CastMediaStore.receive(ctx, "multipart/form-data; boundary=$b", java.io.ByteArrayInputStream(body(b, n, data, i.toLong())), -1))
        }
        val ctl = Robolectric.buildActivity(GalleryCastActivity::class.java).setup()
        val act = ctl.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        act.saveToFolder()
        val i = act.lastSaveIntent!!
        assertTrue(i.getBooleanExtra(FileManagerActivity.EXTRA_IMPORT, false))
        val usb = File(ctx.cacheDir, "pendrive").apply { deleteRecursively(); mkdirs() }
        val fm = Robolectric.buildActivity(FileManagerActivity::class.java, i.putExtra(FileManagerActivity.EXTRA_PATH, usb.path)).setup().get()
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)); Thread.sleep(30) }
        assertNotNull("pasek „Zapisz tutaj”", fm.pendingImport)
        assertEquals(usb.path, fm.dir?.trimEnd('/'))
        fm.importHere()
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)); Thread.sleep(30) }
        runBlocking { FileRepository.joinForTest() }
        assertEquals(setOf("IMG_2001.jpg", "Wideo z plaży.mp4"), usb.list()!!.toSet())
        assertNull(fm.pendingImport)
        // pliki w cache zostają (pokaz trwa) – kopia, a sesja sprząta je przy końcu
        assertTrue(GalleryCastServer.sessionFiles().all { it.exists() })
        act.finish(); ctl.pause().stop().destroy()
        assertNull("brak odwołania do zamkniętego ekranu", GalleryCastActivity.current)
        assertFalse(GalleryCastServer.active)
        assertFalse(File(ctx.cacheDir, CastMediaStore.DIR).exists())
        assertEquals(0, GalleryCastServer.stats.value.received)
    }

    @Test fun launcherTileAndShortcutAreAvailable() {
        assertEquals("Galeria z telefonu (Cast)", StartLayout.sysLabel(StartLayout.SYS_GALLERY))
        assertTrue(StartLayout.KINDS.any { it.key == "shortcuts:gallery" })
        assertTrue(StartLayout.MACRO_ITEMS.any { it.first == "gallery" })
        assertTrue(StartLayout.BAR_ITEMS.any { it.first == StartLayout.BAR_GALLERY })
        assertTrue(pl.iptv.tv.ui.X25Icons.GALLERY in pl.iptv.tv.ui.X25Icons.ALL)
    }
}
