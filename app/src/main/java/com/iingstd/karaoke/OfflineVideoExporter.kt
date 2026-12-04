package com.iingstd.karaoke

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(UnstableApi::class)
internal object OfflineVideoExporter {
    private data class Range(val endMs: Long, val mixDurationMs: Long)

    suspend fun export(
        context: Context,
        source: Uri,
        mix: File,
        startMs: Long,
        title: String?,
        recordedAtMs: Long,
        progress: (Int) -> Unit
    ): File {
        require(source.scheme == "content" || source.scheme == "file") { "Pilih video karaoke lokal" }
        val range = withContext(Dispatchers.IO) {
            val videoDurationMs = videoDurationMs(context, source)
            val mixDurationMs = mixDurationMs(mix)
            require(startMs >= 0 && startMs < videoDurationMs) { "Posisi mulai melewati durasi video" }
            Range(startMs + minOf(mixDurationMs, videoDurationMs - startMs), mixDurationMs)
        }
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "IING STD Karaoke")
        check(directory.isDirectory || directory.mkdirs()) { "Folder video tidak tersedia" }
        val safeTitle = title.orEmpty().substringBeforeLast('.')
            .replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().take(65).ifBlank { "Karaoke" }
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(recordedAtMs))
        val output = File(directory, "IING-STD-${safeTitle}-${timestamp}.mp4")
        val partial = File.createTempFile("export-", ".mp4", directory)
        try {
            // An arbitrary cut can start between keyframes. Let the encoder trim
            // that case instead of moving the video earlier than the recording.
            if (startMs == 0L) {
                try {
                    transform(context, source, mix, startMs, range, partial, true, progress)
                } catch (failure: ExportException) {
                    partial.delete()
                    transform(context, source, mix, startMs, range, partial, false, progress)
                }
            } else {
                transform(context, source, mix, startMs, range, partial, false, progress)
            }
            withContext(Dispatchers.IO) {
                verifyTracks(context, partial)
                check(!output.exists() && partial.renameTo(output)) { "Gagal menyimpan MP4" }
            }
            progress(100)
            return output
        } finally {
            partial.delete()
        }
    }

    private suspend fun transform(
        context: Context,
        source: Uri,
        mix: File,
        startMs: Long,
        range: Range,
        output: File,
        transmux: Boolean,
        progress: (Int) -> Unit
    ) = withContext(Dispatchers.Main.immediate) {
        val video = EditedMediaItem.Builder(clipped(source, startMs, range.endMs))
            .setRemoveAudio(true).build()
        val durationMs = range.endMs - startMs
        val audioItem = if (durationMs < range.mixDurationMs) clipped(Uri.fromFile(mix), 0, durationMs)
            else MediaItem.fromUri(Uri.fromFile(mix))
        val audio = EditedMediaItem.Builder(audioItem).setRemoveVideo(true).build()
        val composition = Composition.Builder(
            listOf(EditedMediaItemSequence(listOf(video)), EditedMediaItemSequence(listOf(audio)))
        ).setTransmuxVideo(transmux).build()
        var done = false
        var error: ExportException? = null
        val transformer = Transformer.Builder(context.applicationContext)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    done = true
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    error = exportException
                    done = true
                }
            }).build()
        val value = ProgressHolder()
        try {
            transformer.start(composition, output.absolutePath)
            while (!done) {
                if (transformer.getProgress(value) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    progress(value.progress.coerceIn(0, 99))
                }
                delay(250)
            }
            error?.let { throw it }
        } finally {
            if (!done) transformer.cancel()
        }
    }

    private fun clipped(uri: Uri, startMs: Long, endMs: Long): MediaItem =
        MediaItem.Builder().setUri(uri).setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(endMs).build()
        ).build()

    // AudioMixEngine writes a fixed 44-byte stereo PCM16 WAV header.
    private fun mixDurationMs(file: File): Long = RandomAccessFile(file, "r").use {
        require(it.length() > 44) { "Mix WAV kosong" }
        it.seek(24)
        val sampleRate = Integer.reverseBytes(it.readInt())
        require(sampleRate > 0) { "Sample rate WAV tidak valid" }
        ((it.length() - 44) / 4 * 1000 / sampleRate).also { duration ->
            require(duration > 0) { "Mix WAV terlalu singkat" }
        }
    }

    private fun videoDurationMs(context: Context, uri: Uri): Long = extract(context, uri) { extractor ->
        (0 until extractor.trackCount).map(extractor::getTrackFormat)
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
            ?.getLong(MediaFormat.KEY_DURATION)?.div(1000)?.takeIf { it > 0 }
            ?: error("Sumber tidak memiliki video dengan durasi yang dapat dibaca")
    }

    private fun verifyTracks(context: Context, file: File) = extract(context, Uri.fromFile(file)) { extractor ->
        val tracks = (0 until extractor.trackCount).map {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
        }
        check(tracks.count { it.startsWith("video/") } == 1 &&
            tracks.count { it == MediaFormat.MIMETYPE_AUDIO_AAC } == 1 &&
            tracks.count { it.startsWith("audio/") } == 1) { "Track hasil MP4 tidak valid" }
    }

    private inline fun <T> extract(context: Context, uri: Uri, block: (MediaExtractor) -> T): T {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            return block(extractor)
        } finally {
            extractor.release()
        }
    }
}
