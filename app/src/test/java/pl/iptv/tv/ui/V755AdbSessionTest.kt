package pl.iptv.tv.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import pl.iptv.tv.data.DeviceTools
import pl.iptv.tv.data.LocalAdb
import pl.iptv.tv.data.Prefs
import java.io.DataInputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import kotlin.concurrent.thread

/**
 * (Po 7.45) Narzędzia urządzenia (ADB): jedna zgoda debugowania na sesję ([LocalAdb] – stały klucz, trzymane połączenie,
 * logowanie podpisem po „Zawsze zezwalaj”), okna zostają po czynności (lista aplikacji odświeżana w miejscu), ocena
 * bezpieczeństwa aplikacji systemowych (zielona / czerwona kropka, blokada odinstalowania składników systemu).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V755AdbSessionTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val CNXN = 0x4e584e43; private val AUTH = 0x48545541; private val OPEN = 0x4e45504f
    private val OKAY = 0x59414b4f; private val CLSE = 0x45534c43; private val WRTE = 0x45545257
    private var adb: FakeAdb? = null

    @Before fun setup() { Prefs.init(ctx); LocalAdb.resetForTest(); java.io.File(ctx.filesDir, LocalAdb.KEY_FILE).delete() }
    @After fun tearDown() {
        adb?.stop(); LocalAdb.resetForTest(); LocalAdb.host = "127.0.0.1"; LocalAdb.port = LocalAdb.PORT
        DeviceToolsUi.appListDialog?.dismiss()
    }

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)
    private fun read(i: DataInputStream): Msg {
        val h = ByteArray(24); i.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        val d = ByteArray(len); i.readFully(d)
        return Msg(cmd, a0, a1, d)
    }
    private fun parseKey(text: String): RSAPublicKey {
        val raw = android.util.Base64.decode(text.substringBefore(' '), android.util.Base64.DEFAULT)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN); b.int; b.int
        val n = ByteArray(256); b.get(n); n.reverse()
        b.position(8 + 512); val e = b.int
        return KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, n), BigInteger.valueOf(e.toLong()))) as RSAPublicKey
    }

    /** Usługa debugowania jak na urządzeniu: nieznany klucz → prośba o klucz publiczny (okno zgody, „Zawsze zezwalaj”), znany → logowanie podpisem. */
    private inner class FakeAdb(val answer: (String) -> String) {
        val server = ServerSocket(0)
        @Volatile var connections = 0; @Volatile var keyRequests = 0; @Volatile var signatureLogins = 0
        @Volatile var allowed: RSAPublicKey? = null
        val commands = CopyOnWriteArrayList<String>()
        val sockets = CopyOnWriteArrayList<Socket>()
        private val token = ByteArray(20) { (it * 5 + 3).toByte() }
        init {
            LocalAdb.host = "127.0.0.1"; LocalAdb.port = server.localPort
            thread(isDaemon = true) { while (!server.isClosed) { val s = runCatching { server.accept() }.getOrNull() ?: break; sockets += s; thread(isDaemon = true) { runCatching { handle(s) } } } }
        }
        private fun verified(sig: ByteArray, key: RSAPublicKey) = runCatching {
            val plain = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, key) }.doFinal(sig)
            plain.size == 35 && plain.copyOfRange(15, 35).contentEquals(token)
        }.getOrDefault(false)
        private fun handle(s: Socket) {
            connections++
            val i = DataInputStream(s.getInputStream()); val o = s.getOutputStream()
            if (read(i).cmd != CNXN) return
            o.write(LocalAdb.encode(AUTH, 1, 0, token))
            val sig = read(i)
            val known = allowed
            if (sig.a0 == 2 && known != null && verified(sig.data, known)) signatureLogins++
            else {
                o.write(LocalAdb.encode(AUTH, 1, 0, token))
                val key = read(i); if (key.a0 != 3) return
                keyRequests++; allowed = parseKey(String(key.data).trimEnd('\u0000'))
            }
            o.write(LocalAdb.encode(CNXN, 0x01000000, 4096, "device::\u0000".toByteArray()))
            var remote = 100
            while (true) {
                val open = read(i); if (open.cmd != OPEN) continue
                val cmd = String(open.data).trimEnd('\u0000').removePrefix("shell:")
                commands += cmd; remote++
                o.write(LocalAdb.encode(OKAY, remote, open.a0))
                o.write(LocalAdb.encode(WRTE, remote, open.a0, (answer(cmd) + "\n").toByteArray()))
                read(i)
                o.write(LocalAdb.encode(CLSE, remote, open.a0))
                read(i)
            }
        }
        fun dropConnections() { sockets.forEach { runCatching { it.close() } }; sockets.clear() }
        fun stop() { runCatching { server.close() }; dropConnections() }
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (cond()) return; Thread.sleep(20) }
        fail("Nie doczekano: $what")
    }

    @Test fun oneConsentForWholeSessionAndSignatureLoginAfterAlwaysAllow() {
        val f = FakeAdb { "ok: $it" }.also { adb = it }
        var prompts = 0
        assertEquals(listOf("ok: id"), LocalAdb.shell(ctx, listOf("id")) { prompts++ })
        assertEquals(listOf("ok: a", "ok: b"), LocalAdb.shell(ctx, listOf("a", "b")) { prompts++ })
        assertEquals(listOf("ok: c"), LocalAdb.shell(ctx, listOf("c")) { prompts++ })
        assertEquals(1, f.connections); assertEquals(1, f.keyRequests); assertEquals(1, prompts); assertEquals(1, LocalAdb.connects); assertEquals(1, LocalAdb.keysCreated)
        // nowe połączenie (po przerwie) – ten sam klucz, logowanie podpisem, bez okna zgody
        LocalAdb.close()
        assertEquals(listOf("ok: d"), LocalAdb.shell(ctx, listOf("d")) { prompts++ })
        assertEquals(2, f.connections); assertEquals(1, f.keyRequests); assertEquals(1, f.signatureLogins); assertEquals(1, prompts)
        // nowy proces aplikacji: klucz z pliku, nie nowy
        LocalAdb.resetForTest()
        assertEquals(listOf("ok: e"), LocalAdb.shell(ctx, listOf("e")) { prompts++ })
        assertEquals(1, f.keyRequests); assertEquals(2, f.signatureLogins); assertEquals(1, prompts); assertEquals(0, LocalAdb.keysCreated)
        assertEquals(listOf("id", "a", "b", "c", "d", "e"), f.commands.toList())
    }

    @Test fun brokenKeptConnectionIsReopenedWithoutRepeatingOrPrompting() {
        val f = FakeAdb { "ok: $it" }.also { adb = it }
        var prompts = 0
        LocalAdb.shell(ctx, listOf("first")) { prompts++ }
        f.dropConnections(); Thread.sleep(100)
        assertEquals(listOf("ok: second"), LocalAdb.shell(ctx, listOf("second")) { prompts++ })
        assertEquals(2, f.connections); assertEquals(1, prompts); assertEquals(1, f.keyRequests)
        assertEquals(listOf("first", "second"), f.commands.toList())
        // debugowanie wyłączone: trzymane połączenie zerwane, nowe się nie udaje → jasny błąd
        f.stop(); Thread.sleep(100)
        assertEquals(LocalAdb.Kind.OFF, (runCatching { LocalAdb.shell(ctx, listOf("x")) }.exceptionOrNull() as LocalAdb.AdbException).kind)
    }

    @Test fun signatureMatchesPlatformPkcs1() {
        val kp = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val token = ByteArray(20) { (it + 1).toByte() }
        val sig = LocalAdb.sign(kp.private as java.security.interfaces.RSAPrivateKey, token)
        assertEquals(256, sig.size)
        val plain = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, kp.public) }.doFinal(sig)
        assertEquals(35, plain.size); assertTrue(plain.copyOfRange(15, 35).contentEquals(token)); assertEquals(0x30, plain[0].toInt())
    }

    @Test fun systemAppsAreRatedSafeForbiddenOrUnknown() {
        val D = DeviceTools
        for (p in listOf("android", "com.android.systemui", "com.google.android.gms", "com.android.providers.media", "com.android.networkstack.tethering", "com.android.tv.settings", D.SELF))
            assertEquals(p, DeviceTools.Safety.FORBIDDEN, D.safety(p))
        for (p in listOf("com.netflix.ninja", "com.google.android.youtube.tv", "com.android.printspooler", "com.google.android.videos"))
            assertEquals(p, DeviceTools.Safety.SAFE, D.safety(p))
        for (p in listOf("com.tcl.something", "com.google.android.tvlauncher", "com.android.vending", "com.mediatek.wwtv.tvcenter"))
            assertEquals(p, DeviceTools.Safety.UNKNOWN, D.safety(p))
        assertTrue(D.CRITICAL.intersect(D.REMOVABLE).isEmpty()); assertTrue(D.REMOVABLE.none { r -> D.CRITICAL_PREFIXES.any { r.startsWith(it) } })
        fun color(row: CharSequence): Int? = (row as? android.text.Spanned)?.getSpans(0, row.length, android.text.style.ForegroundColorSpan::class.java)?.firstOrNull()?.foregroundColor
        val safe = DeviceToolsUi.appRow("Netflix", "com.netflix.ninja", true); val bad = DeviceToolsUi.appRow("Interfejs", "com.android.systemui", true)
        assertEquals("Netflix  ●  com.netflix.ninja", safe.toString()); assertEquals(D.SAFE_COLOR, color(safe)); assertEquals(D.FORBIDDEN_COLOR, color(bad))
        val dot = (safe as android.text.Spanned).let { it.getSpanStart(it.getSpans(0, it.length, android.text.style.ForegroundColorSpan::class.java)[0]) }
        assertEquals('●', safe[dot])                                                   // kolor tylko na kropce
        assertNull(color(DeviceToolsUi.appRow("TCL", "com.tcl.something", true))); assertEquals("TCL  •  com.tcl.something", DeviceToolsUi.appRow("TCL", "com.tcl.something", true).toString())
        assertNull(color(DeviceToolsUi.appRow("Netflix", "com.netflix.ninja", false)))          // aplikacje użytkownika – bez oceny
        assertTrue(DeviceToolsUi.rated(DeviceTools.Filter.SYSTEM)); assertFalse(DeviceToolsUi.rated(DeviceTools.Filter.USER))
    }

    @Test fun appListStaysOpenAndRefreshesAfterUninstallSystemBackupAndBlockedComponents() {
        val installed = CopyOnWriteArrayList(listOf("com.android.systemui", "com.netflix.ninja", "com.tcl.demo"))
        val f = FakeAdb { cmd -> when {
            cmd.startsWith("pm list packages") -> installed.joinToString("\n") { "package:$it versionCode:7" }
            cmd.startsWith("pm uninstall --user 0 ") -> { installed.remove(cmd.substringAfterLast(' ')); "Success" }
            else -> "ok"
        } }.also { adb = it }
        val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        DeviceToolsUi.listApps(a, DeviceTools.Filter.SYSTEM)
        waitFor("lista aplikacji") { DeviceToolsUi.appListDialog != null }
        val list = DeviceToolsUi.appListDialog!!
        assertEquals(listOf("com.android.systemui", "com.netflix.ninja", "com.tcl.demo"), DeviceToolsUi.appPackages)
        assertEquals(3, DeviceToolsUi.appRows.size); assertNotNull(list.window!!.decorView.findViewWithTag<android.view.View>(DeviceToolsUi.LEGEND_TAG))
        // składnik systemu (czerwona kropka): odinstalowanie zostaje, ale z ostrzeżeniem i oknem ze skutkami; kopia APK jest
        DeviceToolsUi.appMenu(a, DeviceTools.Pkg("com.android.systemui", 7), DeviceTools.Filter.SYSTEM)
        var keys = DeviceToolsUi.lastAppActions.map { it.key }
        assertTrue("uninstall" in keys); assertTrue("disable" in keys); assertTrue("backup" in keys)
        assertEquals(DeviceToolsUi.RISK_NOTE, DeviceToolsUi.lastAppActions.first { it.key == "uninstall" }.description)
        CardSheet.shownActions!!.findViewById<android.view.View>(android.R.id.content).findViewWithTag<android.view.View>("action:uninstall").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val risk = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val riskText = risk.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
        assertTrue(riskText, riskText.contains("czerwoną kropką") && riskText.contains("Czy na pewno"))
        risk.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(f.commands.none { it.startsWith("pm uninstall") }); assertTrue(list.isShowing)          // „Nie” – nic się nie dzieje
        DeviceToolsUi.appMenu(a, DeviceTools.Pkg("com.tcl.demo", 7), DeviceTools.Filter.SYSTEM)
        assertEquals("", DeviceToolsUi.lastAppActions.first { it.key == "uninstall" }.description)
        CardSheet.shownActions?.dismiss()
        // aplikacja dodatkowa: kopia, potem odinstalowanie – lista zostaje i traci pozycję
        DeviceToolsUi.appMenu(a, DeviceTools.Pkg("com.netflix.ninja", 7), DeviceTools.Filter.SYSTEM)
        keys = DeviceToolsUi.lastAppActions.map { it.key }
        assertTrue("uninstall" in keys); assertTrue("disable" in keys); assertTrue(keys.indexOf("backup") < keys.indexOf("uninstall"))
        val sheet = CardSheet.shownActions!!
        sheet.findViewById<android.view.View>(android.R.id.content).findViewWithTag<android.view.View>("action:backup").performClick()
        waitFor("kopia APK") { f.commands.any { it == DeviceTools.backup("com.netflix.ninja") } }
        waitFor("okno wyniku kopii") { ShadowDialog.getLatestDialog().let { it !== sheet && it !== list && it.isShowing } }
        ShadowDialog.getLatestDialog().dismiss()
        waitFor("menu aplikacji wraca po kopii") { CardSheet.shownActions?.isShowing == true }       // okno nie znika po czynności
        assertTrue(list.isShowing)
        CardSheet.shownActions!!.findViewById<android.view.View>(android.R.id.content).findViewWithTag<android.view.View>("action:uninstall").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        waitFor("lista bez odinstalowanej") { DeviceToolsUi.appPackages == listOf("com.android.systemui", "com.tcl.demo") }
        assertSame(list, DeviceToolsUi.appListDialog); assertTrue(list.isShowing); assertEquals(2, DeviceToolsUi.appRows.size)
        assertEquals(1, f.keyRequests); assertEquals(1, f.connections)                              // cała sesja – jedno logowanie
    }
}
