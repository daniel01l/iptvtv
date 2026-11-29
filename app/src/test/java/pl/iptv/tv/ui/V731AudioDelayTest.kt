package pl.iptv.tv.ui

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.collect.ImmutableList
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import pl.iptv.tv.data.AudioDelay
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * (7.31) Regresja 7.30: [AudioDelayProcessor] w potoku Media3 dostaje też pusty, wspólny `EMPTY_BUFFER` – ten sam obiekt
 * zwracał `replaceOutputBuffer(0)`, więc `put` kończył się wyjątkiem i żaden kanał Live TV na Media3 nie startował.
 */
@RunWith(AndroidJUnit4::class)
class V731AudioDelayTest {
    private val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
    private val bpf = 4

    @After fun tearDown() { runCatching { AudioDelay.endPreview() } }

    private fun pipeline(): AudioProcessingPipeline =
        AudioProcessingPipeline(ImmutableList.of<AudioProcessor>(AudioDelayProcessor())).also { it.configure(format); it.flush() }

    private fun pcm(frames: Int): ByteBuffer =
        ByteBuffer.allocateDirect(frames * bpf).order(ByteOrder.nativeOrder()).also { b -> repeat(frames * bpf) { b.put(1) }; b.flip() }

    /** Podaje bufor do potoku i zwraca liczbę bajtów na wyjściu. */
    private fun feed(p: AudioProcessingPipeline, input: ByteBuffer): Int {
        var out = 0
        do {
            p.queueInput(input)
            val o = p.output; out += o.remaining(); o.position(o.limit())
        } while (input.hasRemaining())
        return out
    }

    @Test fun emptyBufferNeverThrowsAndDataPassesThrough() {
        val p = pipeline()
        assertTrue(p.isOperational)
        // pusty bufor przed danymi, między nimi i po nich – dokładnie to robi DefaultAudioSink
        assertEquals(0, feed(p, AudioProcessor.EMPTY_BUFFER))
        assertEquals(480 * bpf, feed(p, pcm(480)))
        assertEquals(0, feed(p, AudioProcessor.EMPTY_BUFFER))
        assertEquals(480 * bpf, feed(p, pcm(480)))
        p.queueEndOfStream()
        assertEquals(0, p.output.remaining())
    }

    @Test fun positiveDelayAddsSilenceNegativeDropsFrames() {
        val p = pipeline()
        AudioDelay.preview(100)                                  // 100 ms = 4800 ramek ciszy
        assertEquals((4800 + 480) * bpf, feed(p, pcm(480)))
        assertEquals(480 * bpf, feed(p, pcm(480)))               // przesunięcie zastosowane raz
        AudioDelay.preview(0)                                    // powrót: 4800 ramek do pominięcia
        assertEquals(0, feed(p, pcm(480)))                       // cały bufor pominięty – bez wyjątku
        assertEquals(0, feed(p, AudioProcessor.EMPTY_BUFFER))
        var dropped = 480
        while (dropped < 4800) { assertEquals(0, feed(p, pcm(480))); dropped += 480 }
        assertEquals(480 * bpf, feed(p, pcm(480)))
    }
}
