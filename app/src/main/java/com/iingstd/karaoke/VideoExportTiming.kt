package com.iingstd.karaoke

internal data class VideoExportTiming(
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    val mixDurationMs: Long,
    val videoLeadMs: Long
) {
    companion object {
        fun calculate(startMs: Long, videoDurationMs: Long, mixDurationMs: Long, delayMs: Long): VideoExportTiming {
            val musicDelay = delayMs.coerceIn(-2000, 2000)
            require(startMs in 0 until videoDurationMs && mixDurationMs > 0) { "Durasi video atau mix tidak valid" }
            val advance = (-musicDelay).coerceAtLeast(0)
            val lead = musicDelay.coerceAtLeast(0)
            require(advance < videoDurationMs - startMs && lead < mixDurationMs) {
                "Rekaman terlalu singkat untuk offset sinkronisasi"
            }
            val visualStart = startMs + advance
            val visualDuration = minOf(mixDurationMs - lead, videoDurationMs - visualStart)
            return VideoExportTiming(visualStart, visualStart + visualDuration, visualDuration + lead, mixDurationMs, lead)
        }
    }
}
