package pl.iptv.tv.ottbridge.resolver

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.iptv.tv.ottbridge.core.OttException
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.core.OttStreamPayload
import pl.iptv.tv.ottbridge.export.OttM3uExporter

/**
 * Bramka adresów `iptv-ott://{providerId}/{channelId}`. Zwykłe adresy (M3U, HTTP, UDP, pliki) tu nie trafiają – decyduje
 * [isOtt] w punkcie startu Live TV; dla nich ścieżka odtwarzacza jest nietknięta.
 *
 * Dla strumieni OTT [resolve] pobiera [OttStreamPayload] z wtyczki na [Dispatchers.IO]. Przy błędzie autoryzacji (HTTP
 * 401 / 403 albo [OttException.needsLogin]) wywołuje raz [OttProviderPlugin.refreshSession] i ponawia, a dopiero potem
 * zwraca czytelny komunikat ([Outcome.Error]). Źródło Media3 (DRM Widevine, nagłówki) buduje [Media3DrmFactory].
 */
object OttPlaybackInterceptor {
    private const val TAG = "OttInterceptor"

    const val MSG_SESSION_EXPIRED = "Sesja wygasła — zaloguj się ponownie w ustawieniach OTT"
    const val MSG_CONCURRENCY = "Przekroczono limit jednoczesnych ekranów na koncie"
    const val MSG_NO_PLUGIN = "Brak wtyczki operatora dla tego kanału — usuń listę i dodaj ją ponownie"
    const val MSG_BAD_URI = "Nieprawidłowy adres kanału OTT"
    const val MSG_GENERIC = "Nie udało się pobrać strumienia operatora"

    fun isOtt(url: String?): Boolean = url != null && url.startsWith("${OttM3uExporter.SCHEME}://")

    sealed class Outcome {
        data class Stream(val payload: OttStreamPayload, val providerId: String) : Outcome()
        /** [needsLogin] – ekran odtwarzacza kieruje do logowania OTT w ustawieniach. */
        data class Error(val message: String, val needsLogin: Boolean) : Outcome()
    }

    /** Testy: liczba wywołań refreshSession i ponowień. */
    @Volatile var refreshes = 0; private set
    @Volatile var retries = 0; private set
    fun resetForTest() { refreshes = 0; retries = 0 }

    suspend fun resolve(url: String): Outcome = withContext(Dispatchers.IO) {
        val parsed = OttM3uExporter.parseUri(url) ?: return@withContext Outcome.Error(MSG_BAD_URI, needsLogin = false)
        val (providerId, channelId) = parsed
        val plugin = OttPluginRegistry.get(providerId) ?: return@withContext Outcome.Error(MSG_NO_PLUGIN, needsLogin = false)
        try {
            Outcome.Stream(plugin.resolveStream(channelId), providerId)
        } catch (e: OttException) {
            if (e.isAuth) authRetry(plugin, channelId, e) else errorFor(e)
        } catch (e: Exception) {
            Log.w(TAG, "resolveStream $providerId/$channelId", e)
            Outcome.Error(MSG_GENERIC, needsLogin = false)
        }
    }

    private suspend fun authRetry(plugin: OttProviderPlugin, channelId: String, first: OttException): Outcome {
        val refreshed = runCatching { refreshes++; plugin.refreshSession() }.getOrDefault(false)
        if (refreshed) {
            retries++
            runCatching { return Outcome.Stream(plugin.resolveStream(channelId), plugin.providerId) }
                .onFailure { e -> if (e is OttException) return errorFor(e, authFallbackToLogin = true) }
        }
        return errorFor(first, authFallbackToLogin = true)
    }

    private fun errorFor(e: OttException, authFallbackToLogin: Boolean = false): Outcome.Error = when {
        e.concurrencyLimit || e.httpStatus == 403 && e.message?.containsAny(CONCURRENCY_WORDS) == true ->
            Outcome.Error(MSG_CONCURRENCY, needsLogin = false)
        e.isAuth || authFallbackToLogin -> Outcome.Error(MSG_SESSION_EXPIRED, needsLogin = true)
        !e.message.isNullOrBlank() -> Outcome.Error(e.message!!, needsLogin = false)
        else -> Outcome.Error(MSG_GENERIC, needsLogin = false)
    }

    private val CONCURRENCY_WORDS = listOf("concurrent", "concurrency", "limit", "too many", "max", "device", "stream", "sesj", "ekran")
    private fun String.containsAny(words: List<String>) = lowercase().let { s -> words.any { s.contains(it) } }
}
