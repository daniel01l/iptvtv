package pl.iptv.tv.ui

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * (7.34) Widmo dźwięku odtwarzacza STube w czasie rzeczywistym – bez uprawnienia mikrofonu (bez `android.media.audiofx.Visualizer`):
 * próbki PCM podaje [StubeSpectrumProcessor] wpięty w potok audio Media3 ([YtEngine]), a energia [BANDS] pasm (od głębokiego
 * basu po wysokie tony, skala logarytmiczna) jest liczona dopiero wtedy, gdy ktoś o nią prosi ([frame] – raz na klatkę
 * wygaszacza). Poza wygaszaczem ([active] = false) procesor niczego nie kopiuje – zero kosztu podczas zwykłego odtwarzania.
 *
 * Wątek audio: tylko zapis do pierścienia [ring] (bez alokacji). Klatka: okno Hanna + FFT [FFT_SIZE] w tablicach roboczych,
 * poziom pasm w dB z wygładzaniem ([smooth]: szybkie narastanie, wolne opadanie). Wynik w dwóch naprzemiennych tablicach –
 * [spectrum] (StateFlow) dostaje za każdym razem inną referencję (powiadamia obserwatorów) bez tworzenia obiektów.
 * Bez próbek PCM (przesyłanie Cast, silnik bez dostępu do dźwięku) – symulacja harmoniczna ([simulate]), paski pracują zawsze.
 */
object StubeAudioSpectrumAnalyzer {
    const val BANDS = 40
    const val FFT_SIZE = 2048
    const val MIN_HZ = 40f
    const val MAX_HZ = 16_000f
    /** Brak próbek dłużej niż tyle – źródło uznane za niedostępne (symulacja). */
    const val STALE_NS = 350_000_000L
    /** Wygładzanie: udział celu przy narastaniu (na klatkę 60 Hz) i opadanie poziomu na sekundę. */
    const val ATTACK = 0.55f
    const val DECAY_PER_S = 1.9f
    /** Zakres poziomu: [FLOOR_DB] → 0, 0 dB (pełna skala) → 1; [TILT_DB] – wyrównanie wysokich tonów (mają mniej energii). */
    const val FLOOR_DB = -48f
    const val TILT_DB = 12f

    /** Wygaszacz na ekranie – procesor zapisuje próbki do pierścienia. */
    @Volatile var active = false
    /** (Po 7.45) Wizualizacja korektora na ekranie Android Auto – próbki kopiowane także bez wygaszacza. */
    @Volatile var autoActive = false

    private val ring = FloatArray(FFT_SIZE)
    @Volatile private var ringPos = 0
    @Volatile private var sampleRate = 48_000
    @Volatile private var lastFeedNs = 0L

    private val window = FloatArray(FFT_SIZE) { (0.5 - 0.5 * cos(2.0 * PI * it / (FFT_SIZE - 1))).toFloat() }
    private val re = FloatArray(FFT_SIZE); private val im = FloatArray(FFT_SIZE)
    private val cosT = FloatArray(FFT_SIZE / 2) { cos(-2.0 * PI * it / FFT_SIZE).toFloat() }
    private val sinT = FloatArray(FFT_SIZE / 2) { sin(-2.0 * PI * it / FFT_SIZE).toFloat() }
    private val target = FloatArray(BANDS)
    private val bufA = FloatArray(BANDS); private val bufB = FloatArray(BANDS)
    private var front = bufA
    private var lastFrameNs = 0L
    private val flow = MutableStateFlow(bufA)

    /** Poziomy pasm 0..1 (od basu do sopranu), aktualizowane przez [frame]. */
    val spectrum: StateFlow<FloatArray> get() = flow

    /** Ostatnia klatka z prawdziwych próbek (false – symulacja / cisza) – do testów i diagnostyki. */
    @Volatile var fromPcm = false; private set

    // ---------- wątek audio ----------

    fun configure(rate: Int) { if (rate > 0) sampleRate = rate }

    /** Jedna próbka mono (−1..1) – wołane z procesora dla każdej ramki; bez alokacji. */
    fun push(sample: Float) {
        val p = ringPos
        ring[p] = sample
        ringPos = if (p + 1 == FFT_SIZE) 0 else p + 1
    }

    fun fed(nowNs: Long) { lastFeedNs = nowNs }

    /** Do testów / źródeł spoza potoku: blok próbek mono. */
    fun feed(samples: FloatArray, rate: Int, nowNs: Long = System.nanoTime()) {
        configure(rate); for (s in samples) push(s); fed(nowNs)
    }

    // ---------- klatka (wątek interfejsu) ----------

    /** Dolna częstotliwość pasma [i] (skala logarytmiczna [MIN_HZ]…[MAX_HZ]). */
    fun bandHz(i: Int): Float = MIN_HZ * (MAX_HZ / MIN_HZ).pow(i.toFloat() / BANDS)

    /** Poziom 0..1 z amplitudy (1 = pełna skala) w paśmie [band]. */
    fun level(amp: Float, band: Int): Float {
        val db = 20f * log10(amp + 1e-7f) + TILT_DB * band / (BANDS - 1)
        return ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f)
    }

    /** Wygładzanie pasma: narastanie o część różnicy (skalowaną czasem klatki), opadanie liniowe [DECAY_PER_S]. */
    fun smooth(prev: Float, target: Float, dtS: Float): Float {
        if (target >= prev) {
            val k = 1f - (1f - ATTACK).pow(dtS * 60f)
            return prev + (target - prev) * k.coerceIn(0f, 1f)
        }
        return maxOf(target, prev - DECAY_PER_S * dtS)
    }

    /**
     * Zapasowa symulacja harmoniczna (bez próbek PCM): każde pasmo to suma dwóch wolnych sinusów o własnej fazie, a bas pulsuje
     * w rytmie ok. 120 uderzeń / min. Deterministyczna dla [tS] – paski płyną płynnie.
     */
    fun simulate(tS: Float, out: FloatArray) {
        val beat = exp(-((tS * 2f) % 1f) * 5f)                               // impuls co 0,5 s
        for (i in 0 until out.size) {
            val f = i.toFloat() / out.size
            val wave = 0.5f + 0.5f * sin(tS * (1.3f + f * 2.1f) + i * 0.9f) * sin(tS * (0.37f + f * 0.9f) + i * 1.7f)
            val bass = if (f < 0.2f) beat * (1f - f / 0.2f) * 0.55f else 0f
            out[i] = ((0.16f + 0.5f * wave) * (1f - 0.45f * f) + bass).coerceIn(0f, 1f)
        }
    }

    /**
     * Nowa klatka widma: z pierścienia próbek (gdy świeże) albo z symulacji ([playing] bez próbek); bez odtwarzania pasma
     * opadają do zera. Zwraca tablicę [BANDS] poziomów (ta sama referencja co [spectrum].value) – nie przechowywać między klatkami.
     */
    fun frame(nowNs: Long, playing: Boolean): FloatArray {
        val dt = if (lastFrameNs == 0L) 1f / 60f else ((nowNs - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastFrameNs = nowNs
        val fresh = playing && nowNs - lastFeedNs < STALE_NS
        fromPcm = fresh
        when {
            fresh -> analyze()
            playing -> simulate(nowNs / 1e9f, target)
            else -> java.util.Arrays.fill(target, 0f)
        }
        val prev = front
        val next = if (prev === bufA) bufB else bufA
        for (i in 0 until BANDS) next[i] = smooth(prev[i], target[i], dt)
        front = next
        flow.value = next
        return next
    }

    /** FFT ostatnich [FFT_SIZE] próbek → [target] (szczyt amplitudy w każdym paśmie). */
    private fun analyze() {
        val start = ringPos
        for (i in 0 until FFT_SIZE) { re[i] = ring[(start + i) and (FFT_SIZE - 1)] * window[i]; im[i] = 0f }
        fft(re, im)
        val binHz = sampleRate.toFloat() / FFT_SIZE
        val half = FFT_SIZE / 2
        for (b in 0 until BANDS) {
            val lo = (bandHz(b) / binHz).toInt().coerceIn(1, half - 1)
            val hi = (bandHz(b + 1) / binHz).toInt().coerceIn(lo + 1, half)
            var peak = 0f
            for (k in lo until hi) { val m = re[k] * re[k] + im[k] * im[k]; if (m > peak) peak = m }
            // amplituda sinusa pełnej skali = 1 (okno Hanna: wzmocnienie koherentne 0,5 → mnożnik 4 / N)
            target[b] = level(sqrt(peak) * 4f / FFT_SIZE, b)
        }
    }

    /** FFT w miejscu (radix-2, tablice sinusów wyliczone raz) – bez alokacji. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti }
        }
        var len = 2
        while (len <= n) {
            val step = n / len; val half = len / 2
            var i = 0
            while (i < n) {
                var k = 0
                for (m in 0 until half) {
                    val wr = cosT[k]; val wi = sinT[k]
                    val a = i + m; val b = a + half
                    val xr = re[b] * wr - im[b] * wi; val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    k += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    fun resetForTest() {
        active = false; ringPos = 0; lastFeedNs = 0; lastFrameNs = 0; fromPcm = false; sampleRate = 48_000
        java.util.Arrays.fill(ring, 0f); java.util.Arrays.fill(bufA, 0f); java.util.Arrays.fill(bufB, 0f); java.util.Arrays.fill(target, 0f)
        front = bufA; flow.value = bufA
    }
}

/**
 * (7.34) Procesor w potoku audio Media3 odtwarzacza STube: dźwięk przechodzi bez zmian (kopia bufora), a gdy wygaszacz jest
 * na ekranie ([StubeAudioSpectrumAnalyzer.active]) – próbki (średnia kanałów) trafiają do analizatora. PCM 16-bit i float;
 * inne formaty (passthrough) – procesor nieaktywny, dźwięk go omija, wygaszacz korzysta z symulacji.
 */
class StubeSpectrumProcessor : BaseAudioProcessor() {
    private var channels = 0
    private var float = false
    private var bytesPerFrame = 0

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (f.encoding != C.ENCODING_PCM_16BIT && f.encoding != C.ENCODING_PCM_FLOAT) return AudioProcessor.AudioFormat.NOT_SET
        channels = f.channelCount; float = f.encoding == C.ENCODING_PCM_FLOAT; bytesPerFrame = f.bytesPerFrame
        StubeAudioSpectrumAnalyzer.configure(f.sampleRate)
        return f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // pusty bufor (wspólny EMPTY_BUFFER potoku – ten sam obiekt, który zwraca replaceOutputBuffer(0)) – nic do zrobienia
        if (!inputBuffer.hasRemaining()) return
        if ((StubeAudioSpectrumAnalyzer.active || StubeAudioSpectrumAnalyzer.autoActive) && channels > 0 && bytesPerFrame > 0) {
            val a = StubeAudioSpectrumAnalyzer
            var p = inputBuffer.position(); val end = inputBuffer.limit() - bytesPerFrame
            val inv = 1f / channels
            while (p <= end) {
                var sum = 0f
                if (float) for (c in 0 until channels) sum += inputBuffer.getFloat(p + c * 4)
                else for (c in 0 until channels) sum += inputBuffer.getShort(p + c * 2) * (1f / 32768f)
                a.push(sum * inv)
                p += bytesPerFrame
            }
            a.fed(System.nanoTime())
        }
        val out = replaceOutputBuffer(inputBuffer.remaining())
        out.put(inputBuffer)
        out.flip()
    }

    override fun onReset() { channels = 0; bytesPerFrame = 0 }
}
