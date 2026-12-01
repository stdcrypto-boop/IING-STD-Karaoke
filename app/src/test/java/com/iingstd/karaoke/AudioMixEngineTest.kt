package com.iingstd.karaoke

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioMixEngineTest {
    @get:Rule val folder = TemporaryFolder()

    private fun tone(name: String, rate: Int, hz: Double, amplitude: Double): AudioMixEngine.Pcm {
        val file = folder.newFile(name)
        val pcm = ByteBuffer.allocate(rate * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate * 2) { frame ->
            pcm.putShort((sin(2 * PI * hz * frame / rate) * amplitude * 32767).toInt().toShort())
        }
        file.writeBytes(pcm.array())
        return AudioMixEngine.Pcm(file, rate, 1, rate * 2L)
    }

    @Test fun exportContainsBothTracksWithDelayAndNoIntegerClipping() {
        val backing = tone("backing.pcm", 44100, 440.0, 0.55)
        val voice = tone("voice.pcm", 48000, 700.0, 0.45)
        val out = folder.newFile("karaoke.wav")
        AudioMixEngine.mixPcmToWav(backing, voice, 0, out,
            0.9f, 2f, false, 0f, false, 253, true, false, 1.0)
        val wav = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, wav.getShort(22).toInt())
        assertEquals(48000, wav.getInt(24))
        assertEquals(48000 * 2 * 4, wav.getInt(40))
        fun amplitude(songTimeMs: Int, hz: Double): Double {
            var real = 0.0
            var imaginary = 0.0
            for (i in 0 until 4800) {
                val frame = songTimeMs * 48 + i
                val sample = wav.getShort(44 + frame * 4) / 32768.0
                assertTrue(kotlin.math.abs(sample) < 0.99)
                val angle = 2 * PI * hz * i / 48000
                real += sample * cos(angle)
                imaginary += sample * sin(angle)
            }
            return hypot(real, imaginary) / 2400
        }
        assertTrue(amplitude(50, 440.0) < 0.001)
        assertTrue(amplitude(50, 700.0) > 0.60)
        assertTrue(amplitude(500, 440.0) > 0.32)
        assertTrue(amplitude(500, 700.0) > 0.60)
        assertTrue(amplitude(1600, 440.0) > 0.32)
        assertTrue(amplitude(1600, 700.0) > 0.60)
    }

    @Test fun studioEqProcessesTheRecordedPcmWithBoundedPeaks() {
        val input = ShortArray(4800) { (18000 * sin(2 * PI * 110 * it / 48000)).toInt().toShort() }
        val output = input.copyOf()
        StudioLiveDsp().apply { bassDb = 8f; compressorAmount = 0.3f }.process(output, output.size)
        assertFalse(input.contentEquals(output))
        assertTrue(output.all { it.toInt() in -32766..32766 })
    }
}
