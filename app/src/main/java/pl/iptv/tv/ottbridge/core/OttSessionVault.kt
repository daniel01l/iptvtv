package pl.iptv.tv.ottbridge.core

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sesja operatora OTT. [deviceId] – identyfikator urządzenia przedstawiany operatorowi (domyślnie stały identyfikator
 * boksa – [OttSessionVault.boxDeviceId], żeby ponowne logowanie nie zajmowało kolejnego miejsca w limicie urządzeń).
 * Szablony endpointów i nagłówki przechwycone w czasie logowania / pierwszego odtwarzania (etap przechwytywania).
 */
data class OttSession(
    val providerId: String,
    val accessToken: String = "",
    val refreshToken: String = "",
    val deviceId: String = "",
    /** Nagłówek Cookie („a=1; b=2”). */
    val cookies: String = "",
    val channelListEndpoint: String = "",
    val playbackEndpoint: String = "",
    val licenseEndpoint: String = "",
    /** Obiekt JSON {nazwa: wartość}. */
    val capturedHeadersJson: String = "",
    val updatedAt: Long = 0L,
    /** (po 7.46) Sesja potwierdzona udanym pobraniem listy kanałów (zapisy sprzed poprawki przechwytywania – false). */
    val verified: Boolean = false,
) {
    val hasCredentials: Boolean get() = accessToken.isNotBlank() || cookies.isNotBlank()

    /**
     * Sesja nadająca się do użycia: poświadczenia + bezwzględny adres http(s) katalogu albo odtwarzania. Dawniej wystarczały
     * same ciasteczka – anonimowe ciasteczka strony (zgody, analityka) i względny adres zasobu (`/_next/…`) dawały fałszywe
     * „Zalogowano”.
     */
    val loggedIn: Boolean get() = verified && hasCredentials && (isHttp(channelListEndpoint) || isHttp(playbackEndpoint))

    /** Bez endpointów, które nie są bezwzględnymi adresami http(s) (zapis sprzed poprawki przechwytywania). */
    fun sanitized(): OttSession = copy(
        channelListEndpoint = channelListEndpoint.takeIf { isHttp(it) } ?: "",
        playbackEndpoint = playbackEndpoint.takeIf { isHttp(it) } ?: "",
        licenseEndpoint = licenseEndpoint.takeIf { isHttp(it) } ?: "")

    /** [capturedHeadersJson] jako mapa (błędny JSON – pusta). */
    fun capturedHeaders(): Map<String, String> = runCatching {
        val o = JSONObject(capturedHeadersJson)
        o.keys().asSequence().associateWith { o.optString(it) }
    }.getOrDefault(emptyMap())

    fun withCapturedHeaders(h: Map<String, String>): OttSession = copy(capturedHeadersJson = JSONObject(h as Map<*, *>).toString())

    internal fun toJson(): String = JSONObject()
        .put("at", accessToken).put("rt", refreshToken).put("dev", deviceId).put("ck", cookies)
        .put("ch", channelListEndpoint).put("pb", playbackEndpoint).put("lic", licenseEndpoint)
        .put("hdr", capturedHeadersJson).put("ts", updatedAt).put("ok", verified).toString()

    /** Nie wypisuje sekretów (dzienniki). */
    override fun toString(): String = "OttSession($providerId, token=${accessToken.isNotEmpty()}, refresh=${refreshToken.isNotEmpty()}, " +
        "cookies=${cookies.isNotEmpty()}, device=$deviceId, endpoints=${listOf(channelListEndpoint, playbackEndpoint, licenseEndpoint).count { it.isNotEmpty() }})"

    internal companion object {
        fun isHttp(u: String) = u.startsWith("https://", true) || u.startsWith("http://", true)
        fun fromJson(providerId: String, s: String?): OttSession? = s?.let {
            runCatching {
                val o = JSONObject(it)
                OttSession(providerId, o.optString("at"), o.optString("rt"), o.optString("dev"), o.optString("ck"),
                    o.optString("ch"), o.optString("pb"), o.optString("lic"), o.optString("hdr"), o.optLong("ts"), o.optBoolean("ok", false))
            }.getOrNull()
        }
    }
}

/**
 * Szyfrowany magazyn sesji OTT.
 *
 * Wszystkie operacje są `suspend` i działają wyłącznie na [Dispatchers.IO] (otwarcie EncryptedSharedPreferences – Keystore,
 * Tink – trwa na słabych boksach do kilkuset ms; nigdy na wątku głównym). Zapisy pod [Mutex] (spójne „odczyt–zmiana–zapis”)
 * i `commit()` w tle.
 *
 * Magazyn: 1) EncryptedSharedPreferences (klucz w Android Keystore); 2) gdy Keystore rzuci wyjątek – plik wyczyszczony
 * i druga próba (uszkodzony zestaw kluczy po aktualizacji / przywróceniu); 3) gdy dalej nie działa (znane na części
 * starszych boksów Android TV) – zapas: wartości AES-256-GCM w prywatnych ustawieniach, klucz losowy w `noBackupFilesDir`.
 * Zapas chroni przed odczytem kopii ustawień, nie przed rootem (bez sprzętowego magazynu kluczy nie da się więcej);
 * stan widać w [backend]. Aplikacja ma `allowBackup=false`.
 *
 * [boxDeviceId] – stały identyfikator boksa w osobnym pliku (`noBackupFilesDir`), poza szyfrowanym magazynem: utrata
 * magazynu (reset Keystore) nie zmienia identyfikatora i nie zużywa nowego miejsca w limicie urządzeń operatora.
 */
class OttSessionVault private constructor(private val app: Context) {

    enum class Backend { ENCRYPTED, FALLBACK, MEMORY }

    /** Magazyn faktycznie użyty (null – jeszcze nieotwarty). */
    @Volatile var backend: Backend? = null; private set

    private val mutex = Mutex()
    private var store: KeyValue? = null
    private val sessions = HashMap<String, OttSession>()
    @Volatile private var boxId: String? = null

    /** Sesja [providerId] (pusta, gdy nie zapisano; [OttSession.deviceId] zawsze uzupełniony). */
    suspend fun load(providerId: String): OttSession = io { mutex.withLock { loadLocked(providerId) } }

    suspend fun save(session: OttSession): OttSession = io {
        mutex.withLock { saveLocked(session) }
    }

    /** Odczyt–zmiana–zapis bez wyścigów (np. odświeżenie tokenu). */
    suspend fun update(providerId: String, change: (OttSession) -> OttSession): OttSession = io {
        mutex.withLock { saveLocked(change(loadLocked(providerId)).copy(providerId = providerId)) }
    }

    /** Wylogowanie: usuwa tokeny, ciasteczka i przechwycone endpointy; [OttSession.deviceId] zostaje. */
    suspend fun clear(providerId: String) = io {
        mutex.withLock {
            val dev = loadLocked(providerId).deviceId
            saveLocked(OttSession(providerId, deviceId = dev))
        }
    }

    /** Usuwa wszystko o operatorze, także jego [OttSession.deviceId] (wtyczka usunięta). */
    suspend fun forget(providerId: String) = io {
        mutex.withLock { sessions.remove(providerId); kv().remove(KEY_PREFIX + providerId) }
    }

    /** Operatorzy z zapisaną sesją. */
    suspend fun providers(): Set<String> = io {
        mutex.withLock { kv().keys().filter { it.startsWith(KEY_PREFIX) }.map { it.removePrefix(KEY_PREFIX) }.toSet() }
    }

    /** Stały identyfikator boksa (UUID tworzony raz). */
    suspend fun boxDeviceId(): String = io { mutex.withLock { boxIdLocked() } }

    // --- wewnętrzne (zawsze pod mutex, na IO) ---

    private fun loadLocked(providerId: String): OttSession {
        sessions[providerId]?.let { return it }
        val s = OttSession.fromJson(providerId, kv().get(KEY_PREFIX + providerId)) ?: OttSession(providerId)
        val withDev = if (s.deviceId.isBlank()) s.copy(deviceId = boxIdLocked()) else s
        sessions[providerId] = withDev
        return withDev
    }

    private fun saveLocked(session: OttSession): OttSession {
        val s = session.copy(
            deviceId = session.deviceId.ifBlank { sessions[session.providerId]?.deviceId?.takeIf { it.isNotBlank() } ?: boxIdLocked() },
            updatedAt = System.currentTimeMillis(),
        )
        kv().put(KEY_PREFIX + s.providerId, s.toJson())
        sessions[s.providerId] = s
        return s
    }

    private fun boxIdLocked(): String {
        boxId?.let { return it }
        val f = File(app.noBackupFilesDir, BOX_ID_FILE)
        val read = runCatching { f.readText().trim() }.getOrNull()?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
        val id = read ?: UUID.randomUUID().toString().also { id ->
            runCatching { writeAtomic(f, id.toByteArray()) }.onFailure { Log.w(TAG, "Nie zapisano identyfikatora boksa", it) }
        }
        boxId = id
        return id
    }

    private fun kv(): KeyValue {
        store?.let { return it }
        assertOffMain()
        val s = openEncrypted()?.let { backend = Backend.ENCRYPTED; Prefs(it) }
            ?: openFallback()?.let { backend = Backend.FALLBACK; it }
            ?: Memory().also { backend = Backend.MEMORY; Log.w(TAG, "Sesje OTT tylko w pamięci") }
        store = s
        return s
    }

    private fun openEncrypted(): SharedPreferences? {
        if (forceFallbackForTest || android.os.Build.FINGERPRINT == "robolectric" && !encryptedInTests) return null
        fun open(): SharedPreferences {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            return EncryptedSharedPreferences.create(app, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
        }
        return runCatching { open() }.recoverCatching {
            Log.w(TAG, "Szyfrowany magazyn nie otworzył się – czyszczenie i druga próba", it)
            app.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().commit()
            open()
        }.onFailure { Log.w(TAG, "Android Keystore niedostępny – magazyn zapasowy", it) }.getOrNull()
    }

    private fun openFallback(): KeyValue? = runCatching {
        val kf = File(app.noBackupFilesDir, FALLBACK_KEY_FILE)
        val key = runCatching { kf.readBytes() }.getOrNull()?.takeIf { it.size == 32 }
            ?: ByteArray(32).also { SecureRandom().nextBytes(it); writeAtomic(kf, it) }
        Sealed(app.getSharedPreferences(FALLBACK_FILE, Context.MODE_PRIVATE), SecretKeySpec(key, "AES"))
    }.onFailure { Log.w(TAG, "Magazyn zapasowy niedostępny", it) }.getOrNull()

    private interface KeyValue {
        fun get(k: String): String?
        fun put(k: String, v: String)
        fun remove(k: String)
        fun keys(): Set<String>
    }

    private class Prefs(val sp: SharedPreferences) : KeyValue {
        override fun get(k: String) = runCatching { sp.getString(k, null) }.getOrNull()
        override fun put(k: String, v: String) { sp.edit().putString(k, v).commit() }
        override fun remove(k: String) { sp.edit().remove(k).commit() }
        override fun keys(): Set<String> = runCatching { sp.all.keys.toSet() }.getOrDefault(emptySet())
    }

    /** Zapas: wartości AES-256-GCM (12 B IV + szyfrogram, Base64); nazwa klucza jako dane uwierzytelniające. */
    private class Sealed(val sp: SharedPreferences, val key: SecretKeySpec) : KeyValue {
        private val rnd = SecureRandom()
        override fun get(k: String): String? = runCatching {
            val raw = Base64.decode(sp.getString(k, null) ?: return null, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
            c.updateAAD(k.toByteArray())
            String(c.doFinal(raw, 12, raw.size - 12))
        }.getOrNull()
        override fun put(k: String, v: String) {
            val iv = ByteArray(12).also { rnd.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(k.toByteArray())
            sp.edit().putString(k, Base64.encodeToString(iv + c.doFinal(v.toByteArray()), Base64.NO_WRAP)).commit()
        }
        override fun remove(k: String) { sp.edit().remove(k).commit() }
        override fun keys(): Set<String> = sp.all.keys.toSet()
    }

    private class Memory : KeyValue {
        val m = HashMap<String, String>()
        override fun get(k: String) = m[k]
        override fun put(k: String, v: String) { m[k] = v }
        override fun remove(k: String) { m.remove(k) }
        override fun keys() = m.keys.toSet()
    }

    companion object {
        private const val TAG = "OttSessionVault"
        const val FILE = "ott_sessions"
        const val FALLBACK_FILE = "ott_sessions_fb"
        const val FALLBACK_KEY_FILE = "ott_vault.key"
        const val BOX_ID_FILE = "ott_box_id"
        private const val KEY_PREFIX = "s:"

        @Volatile private var instance: OttSessionVault? = null

        /** Magazyn aplikacji – utworzenie obiektu nie otwiera plików (otwarcie przy pierwszej operacji, na IO). */
        fun get(c: Context): OttSessionVault = instance ?: synchronized(this) {
            instance ?: OttSessionVault(c.applicationContext).also { instance = it }
        }

        /** Testy: pominięcie Keystore (zapas). W Robolectric Keystore nie istnieje – zapas jest domyślny. */
        @Volatile var forceFallbackForTest = false
        @Volatile var encryptedInTests = false

        fun resetForTest() { synchronized(this) { instance = null }; forceFallbackForTest = false; encryptedInTests = false }

        private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

        private fun assertOffMain() {
            if (Looper.myLooper() == Looper.getMainLooper()) Log.e(TAG, "Magazyn OTT na wątku głównym", IllegalStateException())
        }

        private fun writeAtomic(f: File, bytes: ByteArray) {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "rename ${f.name}" } }
        }
    }
}
