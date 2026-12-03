package pl.iptv.tv.ui

import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.iptv.tv.data.LocalAdb
import pl.iptv.tv.data.Prefs
import java.io.DataInputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import kotlin.concurrent.thread

/**
 * (Po 7.41) „Pełna konfiguracja launchera”: połączenie z debugowaniem własnego urządzenia ([LocalAdb] – ramki, klucz, logowanie,
 * polecenia), lista poleceń konfiguracji i samonaprawa usługi ułatwień dostępu po nadaniu WRITE_SECURE_SETTINGS.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V745LauncherSetupTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val SECURE = "android.permission.WRITE_SECURE_SETTINGS"
    private val CNXN = 0x4e584e43; private val AUTH = 0x48545541; private val OPEN = 0x4e45504f
    private val OKAY = 0x59414b4f; private val CLSE = 0x45534c43; private val WRTE = 0x45545257

    @Before fun setup() { Prefs.init(ctx); LauncherOverride.resetForTest(); LauncherSetup.resetForTest(); Prefs.launcherOverride = false }
    @After fun tearDown() {
        LocalAdb.host = "127.0.0.1"; LocalAdb.port = LocalAdb.PORT
        LauncherOverride.resetForTest(); LauncherSetup.resetForTest(); Prefs.launcherOverride = false
    }

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)
    private fun read(i: DataInputStream): Msg {
        val h = ByteArray(24); i.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int; val sum = b.int; val magic = b.int
        val d = ByteArray(len); i.readFully(d)
        assertEquals(cmd xor -1, magic); assertEquals(d.sumOf { it.toInt() and 0xff }, sum)
        return Msg(cmd, a0, a1, d)
    }
    /** Klucz publiczny z formatu adb (64 słowa little-endian, wykładnik na końcu). */
    private fun parseKey(text: String): RSAPublicKey {
        val raw = android.util.Base64.decode(text.substringBefore(' '), android.util.Base64.DEFAULT)
        assertEquals(4 + 4 + 256 + 256 + 4, raw.size)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, b.int); b.int
        val n = ByteArray(256); b.get(n); n.reverse()
        b.position(8 + 512); val e = b.int
        return KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, n), BigInteger.valueOf(e.toLong()))) as RSAPublicKey
    }

    @Test fun publicKeyAndFramesFollowAdbFormat() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        val text = LocalAdb.publicKeyText(pub.modulus, pub.publicExponent)
        assertTrue(text.endsWith(" d-iptv@tv"))
        assertEquals(pub.modulus, parseKey(text).modulus); assertEquals(pub.publicExponent, parseKey(text).publicExponent)
        // n0inv: n * n0inv ≡ -1 (mod 2^32)
        val raw = android.util.Base64.decode(text.substringBefore(' '), android.util.Base64.DEFAULT)
        val n0inv = BigInteger.valueOf(ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(4).toLong() and 0xffffffffL)
        val r32 = BigInteger.ONE.shiftLeft(32)
        assertEquals(r32.subtract(BigInteger.ONE), pub.modulus.multiply(n0inv).mod(r32))
        val f = ByteBuffer.wrap(LocalAdb.encode(OPEN, 1, 0, "ab".toByteArray())).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(26, f.capacity()); assertEquals(OPEN, f.int); assertEquals(1, f.int); assertEquals(0, f.int)
        assertEquals(2, f.int); assertEquals('a'.code + 'b'.code, f.int); assertEquals(OPEN xor -1, f.int)
    }

    @Test fun shellLogsInWithSignatureThenKeyAndRunsCommands() {
        val server = ServerSocket(0); LocalAdb.host = "127.0.0.1"; LocalAdb.port = server.localPort
        val token = ByteArray(20) { (it * 7 + 1).toByte() }
        val seen = ArrayList<String>(); var signatureOk = false; var prompted = 0
        val t = thread {
            server.accept().use { s ->
                val i = DataInputStream(s.getInputStream()); val o = s.getOutputStream()
                assertEquals(CNXN, read(i).cmd)
                o.write(LocalAdb.encode(AUTH, 1, 0, token))
                val sig = read(i); assertEquals(2, sig.a0)
                o.write(LocalAdb.encode(AUTH, 1, 0, token))                      // nieznany klucz – prośba o klucz publiczny
                val key = read(i); assertEquals(3, key.a0)
                val pub = parseKey(String(key.data).trimEnd('\u0000'))
                val plain = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, pub) }.doFinal(sig.data)
                signatureOk = plain.size == 35 && plain.copyOfRange(15, 35).contentEquals(token)
                o.write(LocalAdb.encode(CNXN, 0x01000000, 4096, "device::\u0000".toByteArray()))
                repeat(2) { n ->
                    val open = read(i); assertEquals(OPEN, open.cmd)
                    seen += String(open.data).trimEnd('\u0000')
                    val remote = 50 + n
                    o.write(LocalAdb.encode(OKAY, remote, open.a0))
                    o.write(LocalAdb.encode(WRTE, remote, open.a0, "wynik $n\n".toByteArray()))
                    assertEquals(OKAY, read(i).cmd)
                    o.write(LocalAdb.encode(CLSE, remote, open.a0))
                    assertEquals(CLSE, read(i).cmd)
                }
            }
        }
        val out = LocalAdb.shell(ctx, listOf("id", "pm grant x y")) { prompted++ }
        t.join(5000); server.close()
        assertEquals(listOf("wynik 0", "wynik 1"), out); assertEquals(listOf("shell:id", "shell:pm grant x y"), seen)
        assertTrue(signatureOk); assertEquals(1, prompted)
        assertTrue(java.io.File(ctx.filesDir, LocalAdb.KEY_FILE).length() > 0)      // klucz zostaje – następne połączenie bez okna
    }

    @Test fun debuggingOffAndRefusalAreReportedClearly() {
        val closed = ServerSocket(0).let { val p = it.localPort; it.close(); p }
        LocalAdb.port = closed
        assertFalse(LocalAdb.reachable())
        assertEquals(LocalAdb.Kind.OFF, (runCatching { LocalAdb.shell(ctx, listOf("id")) }.exceptionOrNull() as LocalAdb.AdbException).kind)
        val server = ServerSocket(0); LocalAdb.port = server.localPort
        val t = thread {
            server.accept().use { s ->
                val i = DataInputStream(s.getInputStream()); val o = s.getOutputStream()
                read(i); repeat(3) { o.write(LocalAdb.encode(AUTH, 1, 0, ByteArray(20))); if (it < 2) read(i) }
                runCatching { i.read() }
            }
        }
        assertEquals(LocalAdb.Kind.DENIED, (runCatching { LocalAdb.shell(ctx, listOf("id")) }.exceptionOrNull() as LocalAdb.AdbException).kind)
        t.join(5000); server.close()
    }

    @Test fun commandsCoverHomeSpecialAccessAndService() {
        val p = ctx.packageName
        val all = LauncherSetup.commands(ctx, sdk = 34, services = "a.b/.C").map { it.cmd }
        assertEquals("pm grant $p $SECURE", all.first())
        assertTrue(all.contains("cmd package set-home-activity $p/pl.iptv.tv.HomeActivity"))
        for (op in listOf("ACCESS_RESTRICTED_SETTINGS", "SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS", "GET_USAGE_STATS", "MANAGE_EXTERNAL_STORAGE",
            "SCHEDULE_EXACT_ALARM", "TURN_SCREEN_ON", "REQUEST_INSTALL_PACKAGES", "RUN_ANY_IN_BACKGROUND")) assertTrue(op, all.contains("appops set $p $op allow"))
        assertTrue(all.contains("dumpsys deviceidle whitelist +$p"))
        val flat = LauncherOverride.component(ctx).flattenToString()
        assertTrue(all.contains("settings put secure enabled_accessibility_services 'a.b/.C:$flat'"))
        assertEquals("settings put secure accessibility_enabled 1", all.last())
        // starszy system – bez operacji, których nie zna; wariant bez usługi
        val old = LauncherSetup.commands(ctx, sdk = 28, withService = false).map { it.cmd }
        assertFalse(old.any { it.contains("ACCESS_RESTRICTED_SETTINGS") || it.contains("MANAGE_EXTERNAL_STORAGE") || it.contains("SCHEDULE_EXACT_ALARM") || it.contains("accessibility") })
        // lista usług bez powtórzeń (także zapis skrócony / pełny tej samej usługi)
        assertEquals(flat, LauncherSetup.withService(null, flat))
        assertEquals("x/.Y:$flat", LauncherSetup.withService("x/.Y:$flat", flat))
        assertFalse(LauncherSetup.failed("Success")); assertFalse(LauncherSetup.failed("")); assertFalse(LauncherSetup.failed("Added: $p"))
        assertTrue(LauncherSetup.failed("Error: Unknown operation string: TURN_SCREEN_ON"))
        assertTrue(LauncherSetup.failed("\nException occurred while executing 'grant':\njava.lang.SecurityException"))
    }

    @Test fun serviceIsSwitchedBackOnOnlyWithPermissionAndWhenWanted() {
        val flat = LauncherOverride.component(ctx).flattenToString()
        fun list() = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "x/.Y")
        // opcja wyłączona – nic
        shadowOf(ctx).grantPermissions(SECURE)
        assertFalse(LauncherSetup.ensureService(ctx)); assertEquals("x/.Y", list())
        // opcja włączona, bez uprawnienia – nic
        Prefs.launcherOverride = true; shadowOf(ctx).denyPermissions(SECURE)
        assertFalse(LauncherSetup.ensureService(ctx)); assertEquals("x/.Y", list()); assertEquals(0, LauncherSetup.heals)
        // z uprawnieniem – usługa wraca na listę, inne zostają
        shadowOf(ctx).grantPermissions(SECURE)
        assertTrue(LauncherSetup.ensureService(ctx)); assertEquals("x/.Y:$flat", list()); assertEquals(1, LauncherSetup.heals)
        assertEquals("1", Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED))
        assertTrue(LauncherOverride.serviceEnabled(ctx))
        // już włączona – bez kolejnego zapisu
        assertTrue(LauncherSetup.ensureService(ctx)); assertEquals(1, LauncherSetup.heals)
        // system wyłącza od razu ponownie – nie częściej niż raz na HEAL_MIN_MS (bez pętli)
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        assertFalse(LauncherSetup.ensureService(ctx)); assertEquals(1, LauncherSetup.heals)
    }

    @Test fun stockHomeScreenCanBeDisabledAndRestored() {
        val p = ctx.packageName
        LauncherOverride.homesForTest = mapOf("com.google.android.apps.tv.launcherx" to setOf("x.Home"), "zły pakiet; rm" to setOf("y"))
        assertEquals(listOf("com.google.android.apps.tv.launcherx"), LauncherSetup.stockPackages(ctx))        // tylko poprawne nazwy pakietów
        assertEquals(listOf("pm disable-user --user 0 com.google.android.apps.tv.launcherx", "cmd package set-home-activity $p/pl.iptv.tv.HomeActivity"),
            LauncherSetup.stockOffCommands(ctx, LauncherSetup.stockPackages(ctx)))
        Prefs.launcherStockOff = ""
        assertTrue(LauncherSetup.stockOff().isEmpty())
        Prefs.launcherStockOff = "com.google.android.apps.tv.launcherx,a b"
        assertEquals(listOf("com.google.android.apps.tv.launcherx"), LauncherSetup.stockOff())
        assertEquals(listOf("pm enable com.google.android.apps.tv.launcherx"), LauncherSetup.stockOnCommands(LauncherSetup.stockOff()))
        Prefs.launcherStockOff = ""
    }
}
