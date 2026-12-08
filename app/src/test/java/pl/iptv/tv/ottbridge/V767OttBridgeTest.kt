package pl.iptv.tv.ottbridge

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.ottbridge.core.OttChannel
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.core.OttSession
import pl.iptv.tv.ottbridge.core.OttSessionVault
import pl.iptv.tv.ottbridge.core.OttStreamPayload
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V767OttBridgeTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() { OttSessionVault.resetForTest(); OttPluginRegistry.resetForTest() }
    @After fun tearDown() { OttSessionVault.resetForTest(); OttPluginRegistry.resetForTest() }

    private class Fake(override val providerId: String) : OttProviderPlugin {
        override val displayName = "Fake"
        override val brandColorHex = "#FF0000"
        override val logoAssetOrUrl = "asset:ott/fake.png"
        override val loginUrl = "https://example.test/login"
        override fun isLoggedIn() = false
        override suspend fun refreshSession() = false
        override suspend fun fetchChannelList() = listOf(OttChannel("1", "Kanał 1", tvgId = "k1"))
        override suspend fun resolveStream(channelId: String) = OttStreamPayload("https://example.test/$channelId.mpd")
    }

    @Test fun registryCreatesPluginsLazilyOnce() {
        var made = 0
        OttPluginRegistry.register("fake", "Fake") { made++; Fake("fake") }
        // (etap 4) rejestr ma też wtyczki wbudowane – ważne, że są listowane bez tworzenia obiektów
        assertTrue(OttPluginRegistry.available().contains("fake" to "Fake"))
        assertEquals(0, made)
        assertEquals(0, OttPluginRegistry.created)
        val p = OttPluginRegistry.get("fake")!!
        assertSame(p, OttPluginRegistry.get("fake"))
        assertEquals(1, made)
        assertNull(OttPluginRegistry.get("brak"))
        OttPluginRegistry.register("zly", "Zły") { Fake("inny") }
        assertTrue(runCatching { OttPluginRegistry.get("zly") }.isFailure)
    }

    @Test fun sessionSurvivesNewInstanceAndClearKeepsDeviceId() = runBlocking {
        val v = OttSessionVault.get(c)
        val s0 = v.load("op")
        assertFalse(s0.hasCredentials)
        val box = v.boxDeviceId()
        assertEquals(box, s0.deviceId)
        UUID.fromString(box)
        v.save(OttSession("op", accessToken = "AT", refreshToken = "RT", cookies = "a=1", channelListEndpoint = "https://x/ch",
            playbackEndpoint = "https://x/pb/{id}", licenseEndpoint = "https://x/lic").withCapturedHeaders(mapOf("X-Api" to "k")))
        assertEquals(OttSessionVault.Backend.FALLBACK, v.backend)

        OttSessionVault.resetForTest()
        val v2 = OttSessionVault.get(c)
        val s = v2.load("op")
        assertEquals("AT", s.accessToken)
        assertEquals("RT", s.refreshToken)
        assertEquals("a=1", s.cookies)
        assertEquals("https://x/pb/{id}", s.playbackEndpoint)
        assertEquals(mapOf("X-Api" to "k"), s.capturedHeaders())
        assertEquals(box, s.deviceId)
        assertEquals(box, v2.boxDeviceId())
        assertEquals(setOf("op"), v2.providers())

        v2.update("op") { it.copy(accessToken = "AT2") }
        assertEquals("AT2", v2.load("op").accessToken)
        v2.clear("op")
        val cleared = v2.load("op")
        assertFalse(cleared.hasCredentials)
        assertEquals("", cleared.playbackEndpoint)
        assertEquals(box, cleared.deviceId)
        assertFalse(cleared.toString().contains("AT2"))
    }

    @Test fun fallbackStoresNoPlainSecretsAndBoxIdSurvivesVaultLoss() = runBlocking {
        val v = OttSessionVault.get(c)
        v.save(OttSession("op", accessToken = "TAJNY-TOKEN"))
        val raw = c.getSharedPreferences(OttSessionVault.FALLBACK_FILE, Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(raw.contains("TAJNY-TOKEN"))
        val box = v.boxDeviceId()

        // utrata magazynu (np. reset kluczy): identyfikator boksa zostaje
        c.getSharedPreferences(OttSessionVault.FALLBACK_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        File(c.noBackupFilesDir, OttSessionVault.FALLBACK_KEY_FILE).delete()
        OttSessionVault.resetForTest()
        val v2 = OttSessionVault.get(c)
        assertEquals("", v2.load("op").accessToken)
        assertEquals(box, v2.load("op").deviceId)

        // inny klucz zapasu = nieczytelne wartości, bez wyjątku
        v2.save(OttSession("op", accessToken = "X"))
        File(c.noBackupFilesDir, OttSessionVault.FALLBACK_KEY_FILE).writeBytes(ByteArray(32) { 7 })
        OttSessionVault.resetForTest()
        assertEquals("", OttSessionVault.get(c).load("op").accessToken)
        assertNotEquals("", box)
    }

    @Test fun operationsRunOffMainThread() = runBlocking {
        var onMain: Boolean? = null
        OttSessionVault.get(c).update("op") { onMain = Looper.myLooper() == Looper.getMainLooper(); it }
        assertEquals(false, onMain)
    }
}
