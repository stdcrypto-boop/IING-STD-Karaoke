package com.iingstd.karaoke

import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Environment
import java.io.File
import java.io.RandomAccessFile
import android.os.Process
import android.os.Build
import kotlin.math.sqrt
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Single AudioRecord input feeds both a WAV vocal take and a wired AudioTrack.
 * No competing MediaRecorder capture session. WAV is readable by Android's decoder
 * and can be passed to AudioMixEngine like the existing M4A vocal recording.
 */
class WiredCaptureRecorder(private val context: Context) {
    private val running = AtomicBoolean(false)
    @Volatile var studioDsp: StudioLiveDsp? = null
    private val paused = AtomicBoolean(false)
    @Volatile private var monitorGain = 0.5f
    @Volatile private var peak = 0f
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var playback: AudioTrack? = null
    private var file: File? = null
    @Volatile private var failure: Throwable? = null
    @Volatile var firstPcmNanos = 0L
        private set
    @Volatile var inputNotice = ""
        private set
    @Volatile var capturedSignalFrames = 0L
        private set
    val captureFailure: String? get() = failure?.message
    var stopNotice = ""
        private set
    @Volatile private var monitorSmoothGain = 1f

    fun setMonitorVolume(gain: Float) { monitorGain = gain.coerceIn(0f, 2f)
            monitorSmoothGain = 1f }
    fun peakLevel() = peak
    fun isActive() = running.get()
    fun isPaused() = paused.get()

    private fun wiredOutput(): AudioDeviceInfo? {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    fun start(gain: Float, microphoneSource: String = "auto", monitoring: Boolean = true): Uri {
        check(!running.get()) { "Capture already running" }
        // A failed worker may have stopped itself while its WAV and audio handles
        // still await stop() cleanup. Never overwrite that session or open a
        // competing microphone capture before it has been finalized.
        check(thread == null && file == null) { "Sesi rekaman sebelumnya belum diselesaikan" }
        val device = if (monitoring) wiredOutput() ?: error("Headphone kabel tidak terdeteksi") else null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val rate = 48000
        val inputMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val outputMin = if (monitoring) AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) else 1
        check(inputMin > 0 && outputMin > 0) { "Format audio tidak didukung" }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "IING STD Karaoke")
        check(dir.exists() || dir.mkdirs()) { "Tidak dapat membuat folder rekaman" }
        val destination = File(dir, "IING-WIRED-${System.currentTimeMillis()}.wav")
        var input: AudioRecord? = null
        var output: AudioTrack? = null
        try {
            // LIVE USB capture without software monitoring uses the MIC source
            // from the physical-test baseline. The advertised raw source is a
            // device-wide capability and can select a different vendor path.
            val raw = (monitoring || microphoneSource != "usb") &&
                manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            val source = if (raw) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
            input = AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(inputMin * 2, 8192))
            check(input.state == AudioRecord.STATE_INITIALIZED) { "Mikrofon tidak tersedia" }
            val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val preferred = when (microphoneSource) {
                "usb" -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                "headset" -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                "phone" -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                "system" -> null
                else -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                    ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            }
            if (microphoneSource != "auto" && microphoneSource != "system" && preferred == null) error("Sumber mikrofon tidak terdeteksi")
            // Do not silently fall back to the phone mic when USB was preferred.
            if (preferred != null && !input.setPreferredDevice(preferred)) {
                error("Gagal memilih mikrofon ${preferred.productName}; rekaman dibatalkan agar tidak memakai input yang salah")
            }
            if (device != null) {
            output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(outputMin * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            check(output.state == AudioTrack.STATE_INITIALIZED && output.setPreferredDevice(device)) { "Tidak bisa mengarahkan suara ke headphone" }
            }
            val raf = RandomAccessFile(destination, "rw")
            try { raf.setLength(0); raf.write(ByteArray(44)) } finally { raf.close() }
            file = destination
            record = input
            playback = output
            monitorGain = gain.coerceIn(0f, 2f)
            failure = null
            firstPcmNanos = 0L
            capturedSignalFrames = 0L
            inputNotice = ""
            stopNotice = ""
            paused.set(false)
            running.set(true)
            val capture = requireNotNull(input)
            val monitor = output
            thread = Thread {
                var bytes = 0L
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    RandomAccessFile(destination, "rw").use { wav ->
                        wav.seek(44)
                        capture.startRecording()
                        check(capture.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            "Mikrofon tidak mulai merekam"
                        }
                        // Restore the tested path: USB drivers may report routing only after PCM arrives.
                        var captureStarted = android.os.SystemClock.elapsedRealtimeNanos()
                        val samples = ShortArray(480)
                        var firstRead = capture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                        var routed = capture.routedDevice
                        // A USB route can settle after the first read. Don't write
                        // any frames captured before the selected input is confirmed.
                        var remaining = 24
                        while (firstRead > 0 && preferred != null && routed?.id != preferred.id &&
                            running.get() && remaining-- > 0) {
                            captureStarted = android.os.SystemClock.elapsedRealtimeNanos()
                            firstRead = capture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                            routed = capture.routedDevice
                        }
                        check(firstRead > 0) { "Input tidak mengirim PCM (kode $firstRead)" }
                        check(Build.VERSION.SDK_INT < 29 || capture.activeRecordingConfiguration?.isClientSilenced != true) {
                            "Android membisukan input rekaman"
                        }
                        inputNotice = "Input aktif: ${routed?.productName ?: "Android"}. PCM 48 kHz mono, " +
                            if (raw) "UNPROCESSED." else "MIC."
                        if (preferred != null) {
                            check(routed?.id == preferred.id) {
                                "Input mikrofon berubah: dipilih ${preferred.productName}, aktif ${routed?.productName ?: "tidak diketahui"}"
                            }
                        }
                        if (monitor != null && device != null) {
                        monitor.play()
                        check(monitor.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            "Output monitor gagal mulai saat rekaman"
                        }
                        check(monitor.routedDevice?.id == device.id) {
                            "Output monitor bukan earphone/USB yang dipilih"
                        }
                        }
                        // Block I/O avoids thousands of tiny file writes per second,
                        // which previously starved the audio callback and caused crackling.
                        val listen = ShortArray(samples.size)
                        val pcm = ByteArray(samples.size * 2)
                        var routeCheck = 0
                        while (running.get()) {
                            val n = if (firstRead > 0) firstRead.also { firstRead = 0 }
                                else capture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                            if (n <= 0) {
                                if (running.get()) failure = IllegalStateException("Pembacaan mikrofon LIVE gagal (kode $n)")
                                break
                            }
                            if (paused.get()) continue
                            // Studio mode: process once, then write and monitor identical PCM.
                            studioDsp?.process(samples, n)
                            var max = 0
                            var signalFrames = 0
                            for (i in 0 until n) {
                                val value = samples[i].toInt()
                                max = maxOf(max, abs(value))
                                if (abs(value) >= AudioMixEngine.MIC_SIGNAL_FLOOR) signalFrames++
                                pcm[i * 2] = (value and 255).toByte()
                                pcm[i * 2 + 1] = ((value shr 8) and 255).toByte()
                            }
                            // Use fixed monitoring gain: the previous per-buffer auto gain
                            // made quiet/loud syllables pump and sound like a wavering echo.
                            // Recorded PCM remains unmodified.
                            val effectiveGain = monitorGain
                            for (i in 0 until n) {
                                val value = samples[i].toInt() * effectiveGain
                                listen[i] = (value / (1f + abs(value) / 30000f)).toInt()
                                    .coerceIn(-32768, 32767).toShort()
                            }
                            wav.write(pcm, 0, n * 2)
                            bytes += n * 2L
                            peak = max / 32768f
                            capturedSignalFrames += signalFrames
                            if (firstPcmNanos == 0L) firstPcmNanos = captureStarted
                            // Check physical output route periodically, not on every buffer.
                            if (++routeCheck >= 20) {
                                routeCheck = 0
                                if (monitor != null && wiredOutput() == null) {
                                    failure = IllegalStateException("Output earphone/USB terputus")
                                    break
                                }
                                if (Build.VERSION.SDK_INT >= 29 && capture.activeRecordingConfiguration?.isClientSilenced == true) {
                                    failure = IllegalStateException("Android membisukan input saat rekaman")
                                    break
                                }
                                if (preferred != null && capture.routedDevice?.id != preferred.id) {
                                    failure = IllegalStateException("Input mikrofon LIVE OTG berpindah saat rekaman")
                                    break
                                }
                                if (monitor != null && monitor.routedDevice?.id != device?.id) {
                                    failure = IllegalStateException("Output monitor LIVE berpindah dari earphone/USB")
                                    break
                                }
                            }
                            if (monitor != null) {
                            var offset = 0
                            while (offset < n && running.get()) {
                                val written = monitor.write(listen, offset, n - offset, AudioTrack.WRITE_BLOCKING)
                                if (written <= 0) {
                                    if (running.get()) failure = IllegalStateException("Output monitoring LIVE gagal (kode $written)")
                                    break
                                }
                                offset += written
                            }
                            if (offset < n) {
                                if (running.get() && failure == null) failure = IllegalStateException("Output monitoring LIVE terputus sebelum seluruh audio dikirim")
                                break
                            }
                            }
                        }
                    }
                } catch (t: Throwable) { failure = t }
                finally {
                    if (bytes > 0L) {
                        runCatching {
                            RandomAccessFile(destination, "rw").use { wav ->
                                wav.setLength(44L + bytes)
                                writeHeader(wav, bytes, rate)
                            }
                        }.onFailure { failure = it }
                    }
                    running.set(false)
                    runCatching { capture.stop() }
                    runCatching { monitor?.pause() }
                    runCatching { monitor?.flush() }
                    runCatching { capture.release() }
                    runCatching { monitor?.release() }
                    peak = 0f
                }
            }.apply { name = "IING-Wired-Record-Monitor"; start() }
            return Uri.fromFile(destination)
        } catch (t: Throwable) {
            running.set(false)
            runCatching { input?.release() }
            runCatching { output?.release() }
            destination.delete()
            file = null; record = null; playback = null
            throw t
        }
    }

    fun pause() { check(running.get()); paused.set(true) }
    fun resume() { check(running.get()); paused.set(false) }
    fun stop(): Uri? {
        running.set(false)
        runCatching { record?.stop() }
        thread?.join(5000)
        check(thread?.isAlive != true) { "Perekam belum berhenti" }
        thread = null; record = null; playback = null
        val finished = file
        file = null
        stopNotice = failure?.message.orEmpty()
        if (finished == null || finished.length() <= 44L) return null
        val validHeader = runCatching { RandomAccessFile(finished, "r").use { it.readInt() == 0x52494646 } }
            .getOrDefault(false)
        return if (validHeader) Uri.fromFile(finished) else null
    }

    private fun writeHeader(wav: RandomAccessFile, dataBytes: Long, sampleRate: Int) {
        require(dataBytes in 1..(0xFFFFFFFFL - 36L)) { "Rekaman WAV terlalu panjang" }
        wav.seek(0)
        fun ascii(v: String) = wav.write(v.toByteArray(Charsets.US_ASCII))
        fun le16(v: Int) { wav.write(v and 255); wav.write((v shr 8) and 255) }
        fun le32(v: Long) { for (i in 0..3) wav.write(((v shr (8 * i)) and 255).toInt()) }
        ascii("RIFF"); le32(dataBytes + 36); ascii("WAVEfmt ")
        le32(16); le16(1); le16(1); le32(sampleRate.toLong()); le32(sampleRate * 2L)
        le16(2); le16(16); ascii("data"); le32(dataBytes)
    }
}
