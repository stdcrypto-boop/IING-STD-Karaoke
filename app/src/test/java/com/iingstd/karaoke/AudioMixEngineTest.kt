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

    @Test fun exportSoftensVocalBassAndPreservesBackingAndVocalPresence() {
        val backing = tone("bass-music.pcm", 48000, 165.0, 0.24)
        val silence = tone("silent.pcm", 48000, 165.0, 0.0)
        val bass = tone("bass-vocal.pcm", 48000, 165.0, 0.24)
        val presence = tone("presence-vocal.pcm", 48000, 1200.0, 0.24)
        fun energy(music: AudioMixEngine.Pcm, vocal: AudioMixEngine.Pcm, name: String): Double {
            val out = folder.newFile(name)
            AudioMixEngine.mixPcmToWav(music, vocal, 0, out,
                0.8f, 0.8f, false, 0f, false, 0, true, false, 1.0)
            val samples = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            var sum = 0.0
            for (frame in 24000 until 72000) {
                val sample = samples.getShort(44 + frame * 4) / 32768.0
                sum += sample * sample
            }
            return kotlin.math.sqrt(sum / 48000)
        }
        val musicLevel = energy(backing, silence, "music-only.wav")
        val bassLevel = energy(silence, bass, "bass-only.wav")
        val presenceLevel = energy(silence, presence, "presence-only.wav")
        assertEquals(0.24 * 0.8 * 0.78 / kotlin.math.sqrt(2.0), musicLevel, 0.0001)
        assertEquals(-2.0, 20.0 * kotlin.math.log10(bassLevel / musicLevel), 0.02)
        assertTrue(presenceLevel / musicLevel > 0.99)
    }

    @Test fun dryUsbCaptureHasNoStudioEchoEvenWithReverbEnabled() {
        val direct = ShortArray(9600).apply { this[0] = 16000 }
        val dry = direct.copyOf()
        val wet = direct.copyOf()
        StudioLiveDsp().process(direct, direct.size)
        StudioLiveDsp().apply { reverbMix = 0.35f }.process(dry, dry.size, allowReverb = false)
        StudioLiveDsp().apply { reverbMix = 0.35f }.process(wet, wet.size)
        assertArrayEquals(direct, dry)
        assertTrue(kotlin.math.abs(wet[4080].toInt()) > 1000)
    }

    @Test fun bassEqLeavesNoDelayedVocalCopy() {
        val frames = 9600
        val source = folder.newFile("impulse.pcm")
        val bytes = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putShort(0, 16000)
        source.writeBytes(bytes.array())
        val voice = AudioMixEngine.Pcm(source, 48000, 1, frames.toLong())
        val music = tone("silent-impulse.pcm", 48000, 165.0, 0.0)
        val output = folder.newFile("impulse.wav")
        AudioMixEngine.mixPcmToWav(music, voice, 0, output,
            0.8f, 0.8f, false, 0f, false, 0, true, false, 1.0)
        val wav = ByteBuffer.wrap(output.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue((1 until 1000).any { wav.getShort(44 + it * 4).toInt() != 0 })
        assertTrue((1200 until frames).all { kotlin.math.abs(wav.getShort(44 + it * 4).toInt()) <= 1 })
    }

    @Test fun studioEqProcessesTheRecordedPcmWithBoundedPeaks() {
        val input = ShortArray(4800) { (18000 * sin(2 * PI * 110 * it / 48000)).toInt().toShort() }
        val output = input.copyOf()
        StudioLiveDsp().apply { bassDb = 8f; compressorAmount = 0.3f }.process(output, output.size)
        assertFalse(input.contentEquals(output))
        assertTrue(output.all { it.toInt() in -32766..32766 })
    }
}
