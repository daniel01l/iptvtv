package pl.iptv.tv.data

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher

/**
 * (Po 7.41) Połączenie z debugowaniem tego samego urządzenia (adbd na 127.0.0.1:[PORT]) – „Pełna konfiguracja launchera” bez
 * komputera. Po włączeniu przez użytkownika „Debugowania USB” w opcjach programisty i potwierdzeniu systemowego okna
 * „Zezwolić na debugowanie?” aplikacja wykonuje kilka poleceń powłoki dotyczących wyłącznie siebie (nadanie zgód, ustawienie
 * ekranu głównego). Protokół ADB (CNXN / AUTH / OPEN / WRTE / CLSE) z kluczem RSA zapisanym w danych aplikacji ([KEY_FILE]).
 */
object LocalAdb {
    const val PORT = 5555
    const val KEY_FILE = "adbkey"
    const val CONNECT_MS = 3_000
    /** Czas na potwierdzenie okna „Zezwolić na debugowanie?” pilotem. */
    const val AUTH_WAIT_MS = 90_000
    const val READ_MS = 20_000

    private const val A_CNXN = 0x4e584e43; private const val A_AUTH = 0x48545541; private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f; private const val A_CLSE = 0x45534c43; private const val A_WRTE = 0x45545257
    private const val A_STLS = 0x534c5453
    private const val VERSION = 0x01000000; private const val MAX_DATA = 4096
    private val SHA1_PREFIX = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

    /** Adres debugowania (testy podmieniają). */
    @Volatile var host = "127.0.0.1"
    @Volatile var port = PORT

    class AdbException(message: String, val kind: Kind) : Exception(message)
    enum class Kind { OFF, DENIED, TLS, IO }

    class Message(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    // ---------------- klucz ----------------

    private fun key(c: Context): RSAPrivateCrtKey {
        val f = File(c.filesDir, KEY_FILE)
        runCatching { if (f.length() > 0) return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(f.readBytes())) as RSAPrivateCrtKey }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        runCatching { f.writeBytes(kp.private.encoded) }
        return kp.private as RSAPrivateCrtKey
    }

    /** Klucz publiczny w formacie adb (struktura RSAPublicKey: 64 słowa, n0inv, n, rr, wykładnik – little-endian, Base64) + nazwa. */
    fun publicKeyText(n: BigInteger, e: BigInteger, name: String = "d-iptv@tv"): String {
        val words = 64
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32)
        val rr = BigInteger.ONE.shiftLeft(words * 32).pow(2).mod(n)
        val b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(words); b.putInt(n0inv.toInt())
        fun put(v: BigInteger) { var x = v; repeat(words) { b.putInt(x.mod(r32).toInt()); x = x.shiftRight(32) } }
        put(n); put(rr); b.putInt(e.toInt())
        return android.util.Base64.encodeToString(b.array(), android.util.Base64.NO_WRAP) + " " + name
    }

    /** Podpis żetonu jak w adb: RSA PKCS#1 v1.5 z nagłówkiem SHA-1 (żeton jest traktowany jak gotowy skrót). */
    private fun sign(k: RSAPrivateCrtKey, token: ByteArray): ByteArray =
        Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, k) }.doFinal(SHA1_PREFIX + token)

    // ---------------- ramki ----------------

    fun encode(cmd: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)): ByteArray {
        var sum = 0; for (x in data) sum += x.toInt() and 0xff
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(cmd); b.putInt(arg0); b.putInt(arg1); b.putInt(data.size); b.putInt(sum); b.putInt(cmd xor -1); b.put(data)
        return b.array()
    }

    private fun read(i: DataInputStream): Message {
        val h = ByteArray(24); i.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        if (len < 0 || len > 1 shl 20) throw AdbException("Niepoprawna odpowiedź debugowania", Kind.IO)
        val d = ByteArray(len); i.readFully(d)
        return Message(cmd, a0, a1, d)
    }

    // ---------------- sesja ----------------

    /**
     * Wykonuje polecenia powłoki po kolei w jednym połączeniu; wynik = wyjście każdego polecenia. [onAuthPrompt] – chwila, w której
     * na ekranie pojawia się systemowe okno zgody (pierwsze połączenie). Blokujące – wywoływać poza głównym wątkiem.
     * Debugowanie wyłączone → [Kind.OFF]; brak zgody w czasie [AUTH_WAIT_MS] → [Kind.DENIED].
     */
    fun shell(c: Context, commands: List<String>, readMs: Int = READ_MS, onAuthPrompt: () -> Unit = {}): List<String> {
        val k = key(c)
        val s = Socket()
        try {
            try { s.connect(InetSocketAddress(host, port), CONNECT_MS) }
            catch (e: Exception) { throw AdbException("Debugowanie jest wyłączone (${e.javaClass.simpleName})", Kind.OFF) }
            s.tcpNoDelay = true; s.soTimeout = READ_MS
            val out = s.getOutputStream(); val inp = DataInputStream(s.getInputStream())
            out.write(encode(A_CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())); out.flush()
            var signed = false; var keySent = false
            while (true) {
                val m = try { read(inp) } catch (e: java.net.SocketTimeoutException) {
                    throw AdbException(if (keySent) "Nie potwierdzono okna „Zezwolić na debugowanie?”" else "Brak odpowiedzi debugowania", if (keySent) Kind.DENIED else Kind.IO)
                }
                when (m.cmd) {
                    A_CNXN -> break
                    A_STLS -> throw AdbException("To urządzenie wymaga parowania debugowania bezprzewodowego", Kind.TLS)
                    A_AUTH -> {
                        if (m.arg0 != 1) continue
                        if (!signed) { signed = true; out.write(encode(A_AUTH, 2, 0, sign(k, m.data))) }
                        else if (!keySent) {
                            keySent = true; s.soTimeout = AUTH_WAIT_MS
                            out.write(encode(A_AUTH, 3, 0, (publicKeyText(k.modulus, k.publicExponent) + "\u0000").toByteArray()))
                            runCatching { onAuthPrompt() }
                        } else throw AdbException("Odmowa debugowania", Kind.DENIED)
                        out.flush()
                    }
                }
            }
            s.soTimeout = readMs            // długie polecenia (instalacja, nagrywanie ekranu) – bez wyjścia dłużej niż [READ_MS]
            var local = 0
            return commands.map { cmd -> run(out, inp, ++local, cmd) }
        } catch (e: AdbException) { throw e }
        catch (e: Exception) { throw AdbException("Przerwane połączenie debugowania (${e.javaClass.simpleName})", Kind.IO) }
        finally { runCatching { s.close() } }
    }

    private fun run(out: OutputStream, inp: DataInputStream, local: Int, cmd: String): String {
        out.write(encode(A_OPEN, local, 0, ("shell:$cmd\u0000").toByteArray())); out.flush()
        val buf = java.io.ByteArrayOutputStream()
        var remote = 0
        while (true) {
            val m = read(inp)
            if (m.arg1 != local && m.cmd != A_CLSE) continue
            when (m.cmd) {
                A_OKAY -> remote = m.arg0
                A_WRTE -> { remote = m.arg0; if (buf.size() < 64 * 1024) buf.write(m.data); out.write(encode(A_OKAY, local, remote)); out.flush() }
                A_CLSE -> { if (m.arg1 == local || m.arg1 == 0) { runCatching { out.write(encode(A_CLSE, local, m.arg0)); out.flush() }; break } }
            }
        }
        return buf.toString("UTF-8").trim()
    }

    /** Czy port debugowania odpowiada (debugowanie włączone) – szybkie sprawdzenie bez logowania. */
    fun reachable(): Boolean = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 800); true } }.getOrDefault(false)
}
