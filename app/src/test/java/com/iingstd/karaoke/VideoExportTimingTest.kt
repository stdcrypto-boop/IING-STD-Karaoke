package com.iingstd.karaoke

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoExportTimingTest {
    @Test fun delaysPictureWithoutChangingTheMix() {
        assertEquals(VideoExportTiming(1500, 4247, 3000, 3000, 253),
            VideoExportTiming.calculate(1500, 9000, 3000, 253))
    }

    @Test fun advancesPictureForNegativeCompensation() {
        assertEquals(VideoExportTiming(253, 4253, 4000, 4000, 0),
            VideoExportTiming.calculate(0, 9000, 4000, -253))
    }

    @Test fun capsVideoAtTheEndOfTheSourceAndRetainsFullMixDuration() {
        assertEquals(VideoExportTiming(2000, 2500, 753, 2000, 253),
            VideoExportTiming.calculate(2000, 2500, 2000, 253))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsARecordingThatEndsBeforeThePictureStarts() {
        VideoExportTiming.calculate(0, 9000, 100, 253)
    }
}
