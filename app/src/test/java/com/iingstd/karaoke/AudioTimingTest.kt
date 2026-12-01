package com.iingstd.karaoke

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTimingTest {
    @Test fun requestCanPrecedeFirstCapturedSample() {
        assertEquals(-25L, AudioTiming.startDelayMs(2_000_000_000L, 1_975_000_000L))
    }

    @Test fun captureClockCorrectionKeepsMusicAlignedNearEnd() {
        val scale = AudioTiming.captureTimeScale(48_000L * 180, 180_090_000_000L, 48_000)!!
        val delayedStart = 0.253 * 48_000
        assertEquals(0.0, AudioTiming.backingPosition(0, 12138, 44100.0 / 48000,
            delayedStart, scale), 1.0)
        val position = AudioTiming.backingPosition(0, 48_000L * 180, 44100.0 / 48000,
            delayedStart, scale)
        assertEquals((180.090 - 0.253) * 44100, position, 0.01)
    }

    @Test fun shortOrImplausibleCaptureClocksAreIgnored() {
        assertEquals(null, AudioTiming.captureTimeScale(48000L, 1_000_000_000L, 48000))
        assertEquals(null, AudioTiming.captureTimeScale(48000L * 20, 21_000_000_000L, 48000))
    }

    @Test fun offsetAtZero() {
        assertEquals(0L, AudioTiming.backingOffsetFrames(0L, 48000, 480000L))
    }

    @Test fun negativeOffsetClampsToZero() {
        assertEquals(0L, AudioTiming.backingOffsetFrames(-100L, 48000, 480000L))
    }

    @Test fun millisecondOffset() {
        assertEquals(24000L, AudioTiming.backingOffsetFrames(500L, 48000, 480000L))
    }

    @Test fun tinyAudioAllowsSubMillisecondStart() {
        assertEquals(0L, AudioTiming.backingOffsetFrames(0L, 48000, 1L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun offsetBeyondBackingRejected() {
        AudioTiming.backingOffsetFrames(1000L, 48000, 48000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun hugeOffsetRejectedWithoutOverflow() {
        AudioTiming.backingOffsetFrames(Long.MAX_VALUE, 48000, 48000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nearLongMaxOffsetCannotWrapIntoValidRange() {
        AudioTiming.backingOffsetFrames(Long.MAX_VALUE, 1000, Long.MAX_VALUE)
    }

    @Test fun offsetNearLongMaxWithoutOverflow() {
        assertEquals(Long.MAX_VALUE - 2L,
            AudioTiming.backingOffsetFrames(Long.MAX_VALUE - 2L, 1000, Long.MAX_VALUE))
    }

    @Test fun sameRateNeedsSameNumberOfFrames() {
        assertEquals(48000L, AudioTiming.requiredBackingFrames(48000L, 48000, 48000))
    }

    @Test fun resamplingRoundsUpRequiredFrames() {
        assertEquals(2L, AudioTiming.requiredBackingFrames(1L, 44100, 48000))
    }

    @Test fun downsamplingRoundsUpRequiredFrames() {
        assertEquals(1L, AudioTiming.requiredBackingFrames(1L, 48000, 44100))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidSampleRateRejected() {
        AudioTiming.requiredBackingFrames(100L, 0, 48000)
    }

    @Test fun maximumFramesAtSameRateDoNotOverflow() {
        assertEquals(Long.MAX_VALUE,
            AudioTiming.requiredBackingFrames(Long.MAX_VALUE, 1, 1))
    }

    @Test fun maximumFramesWithDownsamplingAreAccepted() {
        assertEquals(Long.MAX_VALUE / 2L + 1L,
            AudioTiming.requiredBackingFrames(Long.MAX_VALUE, 2, 1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun resamplingOverflowIsRejected() {
        AudioTiming.requiredBackingFrames(Long.MAX_VALUE, 1, 2)
    }

    @Test fun fractionalFramesRoundUpWithoutOverflow() {
        assertEquals(3L, AudioTiming.requiredBackingFrames(2L, 3, 4))
    }
}
