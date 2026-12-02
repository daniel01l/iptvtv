package pl.iptv.tv.data

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * (7.40) Głosy Lektora AI (PL): zamiana tekstu kwestii na plik dźwiękowy. Usługi neuronowe wyłącznie przez oficjalne interfejsy,
 * na klucz użytkownika (jak klucz TMDB):
 *  - [AZURE_MAREK] / [AZURE_ZOFIA] – Microsoft Azure Speech (`pl-PL-MarekNeural`, `pl-PL-ZofiaNeural`; klucz + region zasobu),
 *  - [ELEVEN] – ElevenLabs (klucz i identyfikator głosu, model wielojęzyczny),
 *  - [OPENAI] – OpenAI TTS (klucz),
 *  - [SYSTEM] – systemowy `TextToSpeech` Androida (offline, bez klucza) – także zapas, gdy usługa nie odpowiada albo brak klucza.
 * Do usługi wysyłany jest tylko tekst jednej kwestii napisów. Wszystko poza głównym wątkiem (Dispatchers.IO); systemowy silnik mowy
 * tworzony dopiero przy pierwszym użyciu i zwalniany w [release].
 */
object NarratorTts {
    const val AZURE_MAREK = 0; const val AZURE_ZOFIA = 1; const val ELEVEN = 2; const val OPENAI = 3; const val SYSTEM = 4
    val LABELS = listOf("Marek – męski, neuronowy (Microsoft Azure)", "Zofia – żeński, neuronowy (Microsoft Azure)", "ElevenLabs (własny klucz i głos)", "OpenAI TTS (własny klucz)", "Głos systemowy Androida (offline)")
    val NOTES = listOf(
        "Naturalny głos lektorski pl-PL-MarekNeural – wymaga klucza i regionu zasobu Azure Speech (jest poziom bezpłatny)",
        "Naturalny głos pl-PL-ZofiaNeural – ten sam klucz Azure Speech",
        "Najbardziej ludzkie głosy – płatne od liczby znaków; klucz i identyfikator głosu z konta ElevenLabs",
        "Głos „onyx” – płatny od liczby znaków; klucz z konta OpenAI",
        "Bez internetu i bez klucza – jakość zależy od silnika mowy zainstalowanego w urządzeniu (wymaga polskiego głosu)",
    )
    const val AZURE_VOICE_MAREK = "pl-PL-MarekNeural"; const val AZURE_VOICE_ZOFIA = "pl-PL-ZofiaNeural"
    /** Domyślny głos ElevenLabs, gdy użytkownik nie podał własnego identyfikatora. */
    const val ELEVEN_DEFAULT_VOICE = "pNInz6obpgDQGcFmaJgB"
    const val ELEVEN_MODEL = "eleven_multilingual_v2"
    const val OPENAI_MODEL = "gpt-4o-mini-tts"; const val OPENAI_VOICE = "onyx"
    const val CALL_TIMEOUT_S = 15L
    const val SYSTEM_TIMEOUT_MS = 12_000L

    /** Adresy usług (testy podmieniają). */
    @Volatile var azureBase: String? = null
    @Volatile var elevenBase = "https://api.elevenlabs.io"
    @Volatile var openAiBase = "https://api.openai.com"

    class NoKey(message: String) : Exception(message)

    private val client by lazy { Repository.http.newBuilder().callTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS).build() }

    /** Wybrany głos ma komplet danych (klucz); systemowy – zawsze. */
    fun configured(voice: Int): Boolean = when (voice) {
        AZURE_MAREK, AZURE_ZOFIA -> Prefs.narratorAzureKey.isNotBlank()
        ELEVEN -> Prefs.narratorElevenKey.isNotBlank()
        OPENAI -> Prefs.narratorOpenAiKey.isNotBlank()
        else -> true
    }

    /** Silnik syntezy ([Prefs.narratorEngine]): automatyczny łańcuch / tylko systemowy / wybrany głos na własny klucz. */
    const val ENGINE_AUTO = 0; const val ENGINE_SYSTEM = 1; const val ENGINE_KEY = 2
    const val ENGINE_TITLE = "Silnik syntezy lektora"
    val ENGINE_LABELS = listOf("Automatyczny: głos neuronowy z kluczem → systemowy TTS", "Tylko systemowy TTS (offline)", "Własny klucz API (wybrany głos)")
    val ENGINE_NOTES = listOf(
        "Wybrany głos, potem pozostałe usługi z podanym kluczem, na końcu głos systemowy – lektor nie milknie przy błędzie usługi ani bez sieci",
        "Bez internetu i bez kluczy – najlepszy polski głos zainstalowany w urządzeniu",
        "Tylko głos wybrany w „Głos lektora” (z Twoim kluczem); przy błędzie usługi – chwilowo głos systemowy",
    )

    /**
     * Kolejność głosów dla bieżących ustawień – pierwszy działający czyta kwestię, ostatni jest zawsze systemowy (offline):
     * automatyczny – wybrany głos (gdy ma klucz), potem inne usługi z podanym kluczem (Azure, ElevenLabs, OpenAI);
     * własny klucz – tylko wybrany głos; tylko systemowy – sam [SYSTEM].
     */
    fun chain(): List<Int> {
        val sel = Prefs.narratorVoice.coerceIn(LABELS.indices)
        val keyed = when (Prefs.narratorEngine) {
            ENGINE_SYSTEM -> emptyList()
            ENGINE_KEY -> listOf(sel)
            else -> listOf(sel, AZURE_MAREK, ELEVEN, OPENAI)
        }.filter { it != SYSTEM && configured(it) }.distinct()
        // Marek i Zofia to ta sama usługa (jeden klucz) – w łańcuchu tylko jeden z nich
        val out = ArrayList<Int>()
        for (v in keyed) if (!((v == AZURE_MAREK || v == AZURE_ZOFIA) && out.any { it == AZURE_MAREK || it == AZURE_ZOFIA })) out += v
        return out + SYSTEM
    }

    /** Rozszerzenie pliku głosu (systemowy silnik zapisuje WAV). */
    fun extension(voice: Int) = if (voice == SYSTEM) "wav" else "mp3"

    /** Znacznik głosu do nazwy pliku w pamięci podręcznej (inny głos = inny plik). */
    fun voiceTag(voice: Int): String = when (voice) {
        AZURE_MAREK -> "az-marek"; AZURE_ZOFIA -> "az-zofia"
        ELEVEN -> "el-" + Prefs.narratorElevenVoice.ifBlank { ELEVEN_DEFAULT_VOICE }
        OPENAI -> "oa-$OPENAI_VOICE"
        else -> "sys"
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    /** Tekst [text] głosem [voice] do pliku [out] (zapis przez plik tymczasowy). Błąd usługi / brak klucza – wyjątek. */
    suspend fun synth(ctx: Context, text: String, voice: Int, out: File) {
        when (voice) {
            AZURE_MAREK, AZURE_ZOFIA -> http(azure(text, if (voice == AZURE_ZOFIA) AZURE_VOICE_ZOFIA else AZURE_VOICE_MAREK), out)
            ELEVEN -> http(withContext(Dispatchers.IO) { eleven(text) }, out)
            OPENAI -> http(openAi(text), out)
            else -> system(ctx, text, out)
        }
    }

    private fun azure(text: String, name: String): Request {
        val key = Prefs.narratorAzureKey.ifBlank { throw NoKey("Brak klucza Azure Speech") }
        val base = azureBase ?: "https://${Prefs.narratorAzureRegion.ifBlank { "westeurope" }}.tts.speech.microsoft.com"
        val ssml = "<speak version='1.0' xml:lang='pl-PL'><voice name='$name'>${xml(text)}</voice></speak>"
        return Request.Builder().url("$base/cognitiveservices/v1")
            .header("Ocp-Apim-Subscription-Key", key).header("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3").header("User-Agent", "D-iptv-Player")
            .post(ssml.toRequestBody("application/ssml+xml".toMediaType())).build()
    }

    private val ELEVEN_ID = Regex("(?<![A-Za-z0-9])[A-Za-z0-9]{20}(?![A-Za-z0-9])")
    private val elevenNames = ConcurrentHashMap<String, String>()

    /**
     * Identyfikator głosu ElevenLabs z wpisu użytkownika: sam Voice ID (20 liter / cyfr) – także wklejony z adresem strony,
     * cudzysłowami czy opisem „voice_id: …”; null – wpis nie zawiera identyfikatora (np. to nazwa głosu).
     */
    fun elevenIdFrom(raw: String): String? = ELEVEN_ID.find(raw.trim())?.value

    /**
     * Voice ID do zapytania: pusty wpis – głos domyślny; wpis z identyfikatorem – ten identyfikator; inaczej wpis to nazwa głosu –
     * szukana na liście głosów konta (`/v1/voices`, dokładna nazwa, potem fragment; wynik zapamiętany). Brak takiego głosu – błąd
     * z podpowiedzią (dawniej nazwa szła wprost do adresu zapytania i usługa ją odrzucała).
     */
    private fun elevenVoiceId(key: String): String {
        val raw = Prefs.narratorElevenVoice.trim()
        if (raw.isEmpty()) return ELEVEN_DEFAULT_VOICE
        elevenIdFrom(raw)?.let { return it }
        elevenNames[raw.lowercase()]?.let { return it }
        val list = client.newCall(Request.Builder().url("$elevenBase/v1/voices").header("xi-api-key", key).build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw ServiceError(r.code, errorText(text))
            val arr = JSONObject(text).optJSONArray("voices")
            val out = ArrayList<Pair<String, String>>()
            if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { o -> if (o.optString("voice_id").isNotBlank()) out += o.optString("name") to o.optString("voice_id") }
            out
        }
        val hit = list.firstOrNull { it.first.equals(raw, true) } ?: list.firstOrNull { it.first.contains(raw, true) }
            ?: throw java.io.IOException("nie ma głosu „$raw” na koncie – wpisz Voice ID (20 znaków) głosu dodanego do „My Voices”")
        elevenNames[raw.lowercase()] = hit.second
        return hit.second
    }

    private fun eleven(text: String): Request {
        val key = Prefs.narratorElevenKey.ifBlank { throw NoKey("Brak klucza ElevenLabs") }
        val id = elevenVoiceId(key)
        val body = JSONObject().put("text", text).put("model_id", ELEVEN_MODEL)
        return Request.Builder().url("$elevenBase/v1/text-to-speech/$id?output_format=mp3_44100_64")
            .header("xi-api-key", key).header("Accept", "audio/mpeg")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    /** Odpowiedź usługi z błędem: kod HTTP i jej własny opis (np. „głos wymaga płatnego planu”) – pokazywany użytkownikowi. */
    class ServiceError(val code: Int, val detail: String) : java.io.IOException("HTTP $code" + if (detail.isBlank()) "" else " – $detail")

    private val SPACES = Regex("\\s+")

    /** Opis błędu z treści odpowiedzi (ElevenLabs: `detail.message`, OpenAI / Azure: `error.message`); najwyżej 160 znaków. */
    fun errorText(body: String): String {
        val t = body.trim()
        fun pick(v: Any?): String? = when (v) {
            is JSONObject -> v.optString("message").ifBlank { v.optString("status") }.ifBlank { null }
            is String -> v.ifBlank { null }
            else -> null
        }
        val json = runCatching { JSONObject(t) }.getOrNull()
        val msg = if (json != null) (pick(json.opt("detail")) ?: pick(json.opt("error")) ?: pick(json.opt("message"))).orEmpty()
            else if (t.startsWith("<")) "" else t
        return SPACES.replace(msg, " ").take(160)
    }

    val SHORT = listOf("Azure Speech", "Azure Speech", "ElevenLabs", "OpenAI", "głos systemowy")

    /** Czytelna przyczyna nieudanej syntezy głosem [voice] (komunikat lektora i przycisku testu). */
    fun describe(voice: Int, e: Throwable): String {
        val why = when (e) {
            is NoKey -> "brak klucza"
            is ServiceError -> when (e.code) {
                401, 403 -> "klucz odrzucony albo bez uprawnień"
                402 -> "ten głos / plan wymaga płatnego konta"
                404 -> "nie ma takiego głosu"
                422 -> "nieprawidłowy identyfikator głosu"
                429 -> "limit zapytań albo brak środków na koncie"
                else -> "błąd usługi"
            } + " (" + e.message + ")"
            is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "brak połączenia z siecią"
            else -> e.message?.take(160) ?: e.javaClass.simpleName
        }
        return SHORT.getOrElse(voice) { "" } + ": " + why
    }

    private fun openAi(text: String): Request {
        val key = Prefs.narratorOpenAiKey.ifBlank { throw NoKey("Brak klucza OpenAI") }
        val body = JSONObject().put("model", OPENAI_MODEL).put("voice", OPENAI_VOICE).put("input", text).put("response_format", "mp3")
            .put("instructions", "Mów po polsku, spokojnym, równym głosem telewizyjnego lektora filmowego.")
        return Request.Builder().url("$openAiBase/v1/audio/speech").header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    private suspend fun http(req: Request, out: File) = withContext(Dispatchers.IO) {
        val tmp = File(out.parentFile, out.name + ".part")
        try {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw ServiceError(r.code, errorText(r.body?.string().orEmpty()))
                val body = r.body ?: throw java.io.IOException("pusta odpowiedź")
                tmp.outputStream().use { o -> body.byteStream().copyTo(o) }
            }
            if (tmp.length() < 200) throw java.io.IOException("pusty plik dźwięku")
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        } finally { if (tmp.exists()) tmp.delete() }
    }

    // ---------------- systemowy TextToSpeech (offline) ----------------

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: CompletableDeferred<Boolean>? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private var counter = 0L

    private suspend fun engine(ctx: Context): TextToSpeech {
        val ready = synchronized(this) {
            ttsReady ?: CompletableDeferred<Boolean>().also { d ->
                ttsReady = d
                val t = TextToSpeech(ctx.applicationContext) { status -> d.complete(status == TextToSpeech.SUCCESS) }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { id?.let { pending.remove(it)?.complete(true) } }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { id?.let { pending.remove(it)?.complete(false) } }
                    override fun onError(id: String?, code: Int) { id?.let { pending.remove(it)?.complete(false) } }
                })
                tts = t
            }
        }
        if (withTimeoutOrNull(SYSTEM_TIMEOUT_MS) { ready.await() } != true) { release(); throw java.io.IOException("Silnik mowy urządzenia nie uruchomił się") }
        val t = tts ?: throw java.io.IOException("Silnik mowy niedostępny")
        val lang = t.setLanguage(Locale("pl", "PL"))
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) throw java.io.IOException("Brak polskiego głosu w silniku mowy urządzenia")
        // najlepszy zainstalowany polski głos: najwyższa jakość, przy tej samej – lokalny (działa bez sieci) przed sieciowym
        runCatching {
            t.voices.orEmpty().filter { v -> v.locale?.language == "pl" && v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true }
                .maxWithOrNull(compareBy({ it.quality }, { !it.isNetworkConnectionRequired }, { it.locale?.country == "PL" }))?.let { best -> t.voice = best }
        }
        return t
    }

    private suspend fun system(ctx: Context, text: String, out: File) = withContext(Dispatchers.IO) {
        val t = engine(ctx)
        val id = "narrator-" + synchronized(this@NarratorTts) { ++counter }
        val done = CompletableDeferred<Boolean>()
        pending[id] = done
        val tmp = File(out.parentFile, out.name + ".part")
        try {
            if (t.synthesizeToFile(text, Bundle(), tmp, id) != TextToSpeech.SUCCESS) throw java.io.IOException("Silnik mowy odrzucił tekst")
            if (withTimeoutOrNull(SYSTEM_TIMEOUT_MS) { done.await() } != true || tmp.length() < 100) throw java.io.IOException("Silnik mowy nie zapisał dźwięku")
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        } finally { pending.remove(id); if (tmp.exists()) tmp.delete() }
    }

    /** Systemowy silnik mowy zwolniony (wyjście z odtwarzacza) – bez zajmowania pamięci, gdy lektor nie pracuje. */
    fun release() {
        val t = synchronized(this) { val x = tts; tts = null; ttsReady = null; x }
        pending.values.forEach { it.complete(false) }; pending.clear()
        runCatching { t?.stop(); t?.shutdown() }
    }
}
