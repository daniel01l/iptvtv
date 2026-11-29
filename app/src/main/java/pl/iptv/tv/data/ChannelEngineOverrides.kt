package pl.iptv.tv.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * (7.28) Ręczne ustawienia silnika i akceleracji dla jednego kanału – te same pola co Ustawienia → Odtwarzanie → „Silnik
 * odtwarzania i akceleracja” oraz (7.29+) AFR kanału [afrMode] (Domyślny – globalne / Włączony / Wyłączony).
 */
data class ChannelEngineConfig(
    val engine: Int, val hwAccel: Boolean, val asyncDecoder: Int, val surfaceMode: Int, val bufMinS: Int,
    val lowLatency: Boolean, val loudness: Boolean, val decoderFallback: Boolean, val autoStutter: Boolean, val maxVideoRes: Int,
    /** (7.29+) AFR tego kanału: [AFR_DEFAULT] – globalne, [AFR_ENABLED] – wymuszone, [AFR_DISABLED] – bez zmiany odświeżania. */
    val afrMode: Int = AFR_DEFAULT,
    /** (7.29+) Odtwarzacz kanału: [KIND_DEFAULT] – globalny (Ustawienia), [KIND_MEDIA3], [KIND_LIBVLC], [KIND_EXTERNAL]. */
    val playerKind: Int = KIND_DEFAULT,
    /** (7.29+) Opóźnienie dźwięku kanału w ms; [DELAY_DEFAULT] – globalne (`Prefs.audioDelayMs`). */
    val audioDelayMs: Int = DELAY_DEFAULT,
) {
    fun toJson(): JSONObject = JSONObject().put("e", engine).put("hw", hwAccel).put("a", asyncDecoder).put("s", surfaceMode).put("b", bufMinS)
        .put("ll", lowLatency).put("ld", loudness).put("df", decoderFallback).put("st", autoStutter).put("mr", maxVideoRes).put("afr", afrMode)
        .put("pk", playerKind).put("ad", audioDelayMs)

    /** Efektywne AFR kanału ([global] – Ustawienia → Odtwarzanie). */
    fun afrOn(global: Boolean) = when (afrMode) { AFR_ENABLED -> true; AFR_DISABLED -> false; else -> global }

    companion object {
        const val AFR_DEFAULT = 0
        const val AFR_ENABLED = 1
        const val AFR_DISABLED = 2
        val AFR_LABELS = listOf("Domyślny", "Włączony", "Wyłączony")

        const val KIND_DEFAULT = 0
        const val KIND_MEDIA3 = 1
        const val KIND_LIBVLC = 2
        const val KIND_EXTERNAL = 3
        /** Etykiety rodzaju odtwarzacza (kanał: 0 = „Domyślny”; Ustawienia: 0 = „Auto (Media3)”). */
        val KIND_LABELS = listOf("Domyślny", "Media3 / ExoPlayer", "LibVLC (wbudowany)", "Odtwarzacz zewnętrzny")
        const val DELAY_DEFAULT = Int.MIN_VALUE

        // zapis sprzed 7.29 bez pól „afr” / „pk” / „ad” – DEFAULT
        fun fromJson(o: JSONObject) = ChannelEngineConfig(o.optInt("e").coerceIn(0, 2), o.optBoolean("hw", true), o.optInt("a").coerceIn(0, 2),
            o.optInt("s").coerceIn(0, 2), o.optInt("b"), o.optBoolean("ll"), o.optBoolean("ld"), o.optBoolean("df", true), o.optBoolean("st", true),
            o.optInt("mr").coerceAtLeast(0), o.optInt("afr", AFR_DEFAULT).takeIf { it in AFR_DEFAULT..AFR_DISABLED } ?: AFR_DEFAULT,
            o.optInt("pk", KIND_DEFAULT).takeIf { it in KIND_DEFAULT..KIND_EXTERNAL } ?: KIND_DEFAULT,
            if (o.has("ad")) o.optInt("ad", DELAY_DEFAULT) else DELAY_DEFAULT)

        /** Bieżące ustawienia globalne (punkt wyjścia okna „Silnik kanału”, gdy kanał nie ma własnych). */
        fun global() = ChannelEngineConfig(Prefs.playerEngine.coerceIn(0, 2), Prefs.hwAccel, Prefs.asyncDecoder.coerceIn(0, 2),
            Prefs.surfaceMode.coerceIn(0, 2), Prefs.bufMinS, Prefs.lowLatency, Prefs.loudnessLeveling, Prefs.decoderFallback,
            Prefs.dropWatchdog, Prefs.maxVideoRes)
    }
}

/**
 * (7.28) Magazyn nadpisań silnika per kanał: mapa {klucz kanału → [ChannelEngineConfig]} w `Prefs.channelEngineOverrides` (JSON),
 * wczytywana raz do pamięci, zapis w tle (Dispatchers.IO). Klucz ([keyFor]): `tvg-id` (gdy niepusty), inaczej znormalizowany
 * adres strumienia, inaczej nazwa – zapis dla tego samego kanału zawsze zastępuje poprzedni (bez duplikatów).
 *
 * Kolejność w odtwarzaczu: 1) ręczne ustawienie kanału ([active]) → 2) Ustawienia globalne → 3) automatyczny dobór
 * ([ChannelEngines] – profil kanału nadal działa w obrębie wybranego silnika). Zmiana kanału kosztuje jedno wyszukanie w mapie;
 * odtwarzacz jest przebudowywany tylko, gdy efektywne parametry budowy się różnią ([pl.iptv.tv.ui.PlayerEngineConfig.playerKey]).
 */
object ChannelEngineOverrides {
    private val map = ConcurrentHashMap<String, ChannelEngineConfig>()
    /** Przesunięcie dźwięku per kanał (ms) – wspólne dla okna przesunięcia dźwięku i „Silnik kanału” (w JSON pod [DELAYS_KEY]). */
    private val delays = ConcurrentHashMap<String, Int>()
    private const val DELAYS_KEY = "__ad"
    @Volatile private var loaded = false
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Nadpisanie kanału, który właśnie gra ([bind] z `Playback.play`); null – ustawienia globalne. */
    @Volatile var active: ChannelEngineConfig? = null; private set
    @Volatile var activeKey: String? = null; private set
    /** Po zapisie / usunięciu (odświeżenie [pl.iptv.tv.ui.EngineConfigRepository]). */
    @Volatile var onChanged: (() -> Unit)? = null

    fun keyFor(ch: Channel): String {
        ch.tvgId.trim().takeIf { it.isNotEmpty() }?.let { return "id:" + it.lowercase() }
        val u = ch.url.trim().lowercase().substringBefore('#').removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (u.isNotEmpty()) return "url:$u"
        return "name:" + ch.name.trim().lowercase()
    }

    private fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val s = Prefs.channelEngineOverrides
                if (s.isNotBlank()) { val o = JSONObject(s); o.keys().forEach { k ->
                    if (k == DELAYS_KEY) o.optJSONObject(k)?.let { d -> d.keys().forEach { dk -> delays[dk] = d.optInt(dk) } }
                    else o.optJSONObject(k)?.let { map[k] = ChannelEngineConfig.fromJson(it) }
                } }
            }
            loaded = true
        }
    }

    fun get(ch: Channel): ChannelEngineConfig? { load(); return map[keyFor(ch)] }
    fun has(ch: Channel) = get(ch) != null
    /** (7.29+) Nadpisanie po kluczu [keyFor] (resolver silnika). */
    fun getByKey(key: String): ChannelEngineConfig? { load(); return map[key] }

    /** (7.29+) Efektywne AFR kanału: nadpisanie (Włączony / Wyłączony) albo globalne `Prefs.autoFrameRate`. */
    fun afrFor(ch: Channel?): Boolean {
        val g = runCatching { Prefs.autoFrameRate }.getOrDefault(false)
        return ch?.let { get(it) }?.afrOn(g) ?: g
    }

    /** Kanał odtwarzacza (wywoływane przy każdym starcie / przełączeniu – tylko odczyt z pamięci). */
    fun bind(ch: Channel?) {
        load()
        val k = ch?.let(::keyFor)
        activeKey = k; active = k?.let { map[it] }
        AudioDelay.bindKey(k)
    }

    /** Zapisane przesunięcie dźwięku kanału ([keyFor]); brak – globalne `Prefs.audioDelayMs` (domyślnie 0 ms). */
    fun delayForKey(key: String?): Int {
        load()
        return key?.let { k -> delays[k] ?: map[k]?.audioDelayMs?.takeIf { it != ChannelEngineConfig.DELAY_DEFAULT } }
            ?: runCatching { Prefs.audioDelayMs }.getOrDefault(0)
    }
    fun savedDelay(ch: Channel) = delayForKey(keyFor(ch))

    /** Trwały zapis przesunięcia dźwięku kanału (bez przebudowy odtwarzacza – parametr działa w locie). */
    fun setDelay(ch: Channel, ms: Int) {
        load(); val k = keyFor(ch); delays[k] = ms
        map[k]?.let { if (it.audioDelayMs != ms) { val c = it.copy(audioDelayMs = ms); map[k] = c; if (k == activeKey) active = c } }
        persist(); AudioDelay.refresh()
    }

    /**
     * (7.32) „Zastosuj dla wszystkich kanałów”: wartość globalna (`Prefs.audioDelayMs`) + usunięcie przesunięć zapisanych osobno
     * dla kanałów (inaczej kanał z własnym zapisem dalej grałby po swojemu). Pozostałe ustawienia „Silnik kanału” bez zmian.
     */
    fun setDelayForAll(ms: Int) {
        load(); delays.clear()
        map.entries.toList().forEach { e -> if (e.value.audioDelayMs != ChannelEngineConfig.DELAY_DEFAULT) {
            val c = e.value.copy(audioDelayMs = ChannelEngineConfig.DELAY_DEFAULT); map[e.key] = c; if (e.key == activeKey) active = c } }
        runCatching { Prefs.audioDelayMs = ms }
        persist(); AudioDelay.refresh()
    }

    /** Zapis dla kanału – zastępuje poprzedni wpis tego kanału. */
    fun put(ch: Channel, cfg: ChannelEngineConfig) {
        load(); val k = keyFor(ch); map[k] = cfg
        if (cfg.audioDelayMs != ChannelEngineConfig.DELAY_DEFAULT) delays[k] = cfg.audioDelayMs else delays.remove(k)
        if (k == activeKey) active = cfg
        persist(); onChanged?.invoke()
    }

    /** „Przywróć domyślne” – usunięcie nadpisania kanału (wracają ustawienia globalne). */
    fun remove(ch: Channel) {
        load(); val k = keyFor(ch)
        val hadDelay = delays.remove(k) != null
        if (map.remove(k) == null) { if (hadDelay) { persist(); AudioDelay.refresh() }; return }
        if (k == activeKey) active = null
        persist(); onChanged?.invoke()
    }

    private fun persist() {
        val snapshot = HashMap(map); val ds = HashMap(delays)
        val write = { runCatching { Prefs.channelEngineOverrides = JSONObject().apply {
            snapshot.forEach { (k, v) -> put(k, v.toJson()) }
            if (ds.isNotEmpty()) put(DELAYS_KEY, JSONObject().apply { ds.forEach { (k, v) -> put(k, v) } })
        }.toString() } }
        if (android.os.Build.FINGERPRINT == "robolectric") write() else io.launch { write() }
    }

    fun resetForTest() { map.clear(); delays.clear(); loaded = false; active = null; activeKey = null; AudioDelay.resetForTest() }
}

/**
 * Przesunięcie dźwięku aktywnego odtwarzacza Live TV w czasie rzeczywistym: [liveMs] czyta procesor PCM Media3
 * (`AudioDelayProcessor`) przy każdym buforze, a [onLive] przekazuje zmianę do LibVLC (`setAudioDelay`, µs).
 * [preview] – podgląd z okna (bez zapisu), [endPreview] – powrót do zapisanej wartości kanału (Anuluj / WSTECZ albo po zapisie).
 */
object AudioDelay {
    @Volatile var key: String? = null; private set
    @Volatile var previewMs: Int? = null; private set
    @Volatile var liveMs: Int = 0; private set
    /** Wywoływane na wątku głównym przy każdej zmianie [liveMs] (LibVLC). */
    @Volatile var onLive: ((Int) -> Unit)? = null

    /** Kanał odtwarzacza (przy każdym starcie / przełączeniu) – wczytuje jego zapisane przesunięcie (brak – 0 / globalne). */
    fun bindKey(k: String?) { if (k != key) previewMs = null; key = k; refresh() }
    fun refresh() {
        liveMs = previewMs ?: ChannelEngineOverrides.delayForKey(key)
        runCatching { onLive?.invoke(liveMs) }
    }
    fun preview(ms: Int) { previewMs = ms; refresh() }
    fun endPreview() { previewMs = null; refresh() }
    fun resetForTest() { key = null; previewMs = null; liveMs = 0 }
}

/**
 * (7.28) Efektywne ustawienia silnika Live TV dla budowy odtwarzacza ([pl.iptv.tv.ui.Playback]): nadpisanie bieżącego kanału
 * ([ChannelEngineOverrides.active]) albo wartość globalna z [Prefs]. Te same nazwy co w [Prefs] (podmiana `val P = Prefs`).
 * AFR i parametry trybu słabszych urządzeń – zawsze globalne.
 */
object EngineEff {
    private val o get() = ChannelEngineOverrides.active
    val playerEngine: Int get() = o?.engine ?: Prefs.playerEngine
    val hwAccel: Boolean get() = o?.hwAccel ?: Prefs.hwAccel
    val asyncDecoder: Int get() = o?.asyncDecoder ?: Prefs.asyncDecoder
    val surfaceMode: Int get() = o?.surfaceMode ?: Prefs.surfaceMode
    val bufMinS: Int get() = o?.bufMinS ?: Prefs.bufMinS
    val lowLatency: Boolean get() = o?.lowLatency ?: Prefs.lowLatency
    val loudnessLeveling: Boolean get() = o?.loudness ?: Prefs.loudnessLeveling
    val decoderFallback: Boolean get() = o?.decoderFallback ?: Prefs.decoderFallback
    val dropWatchdog: Boolean get() = o?.autoStutter ?: Prefs.dropWatchdog
    val maxVideoRes: Int get() = o?.maxVideoRes ?: Prefs.maxVideoRes
    /** (7.29+) AFR – nadpisanie kanału (Włączony / Wyłączony) albo globalne. */
    val autoFrameRate: Boolean get() = o?.afrOn(Prefs.autoFrameRate) ?: Prefs.autoFrameRate
    // zawsze globalne
    val lowPerf: Boolean get() = Prefs.lowPerf
    val lowBufMinS: Int get() = Prefs.lowBufMinS
    val lowBufMaxS: Int get() = Prefs.lowBufMaxS
    val lowBufMb: Int get() = Prefs.lowBufMb
    val lowMaxHeight: Int get() = Prefs.lowMaxHeight
}
