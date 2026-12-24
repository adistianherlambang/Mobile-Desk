package id.mobiledesk.app.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

// ponytail: streams 16 kHz mono PCM16 over an unreliable DataChannel so system audio works without forking libwebrtc.
class SystemAudioSender(
    private val mediaProjection: MediaProjection,
    private val dataChannelProvider: () -> DataChannel?,
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var audioRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!running.compareAndSet(false, true)) return

        thread = Thread({
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(FRAME_BYTES * 2)

                val record = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuf)
                    .build()
                audioRecord = record

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    audioRecord = null
                    return@Thread
                }

                record.startRecording()
                val buf = ByteArray(FRAME_BYTES)
                while (running.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0) continue
                    // Skip silent frames to avoid sending 50 empty packets/sec over Wi-Fi or cellular.
                    if (isSilentPcm16(buf, read)) continue
                    val dc = dataChannelProvider() ?: continue
                    if (dc.state() != DataChannel.State.OPEN) continue
                    val copy = ByteBuffer.allocateDirect(read)
                    copy.put(buf, 0, read)
                    copy.flip()
                    dc.send(DataChannel.Buffer(copy, true))
                }
            } catch (_: Throwable) {
                // Audio capture is optional; ignore ROM-specific denials without dropping video.
            } finally {
                stopInternal()
            }
        }, "MobileDeskAudioSender").apply { start() }
    }

    fun stop() {
        running.set(false)
        thread?.join(300L)
        thread = null
        stopInternal()
    }

    private fun isSilentPcm16(buf: ByteArray, length: Int): Boolean {
        var i = 0
        while (i + 1 < length) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort()
            if (sample > 12 || sample < -12) return false
            i += 2
        }
        return true
    }

    private fun stopInternal() {
        val record = audioRecord ?: return
        audioRecord = null
        try {
            record.stop()
        } catch (_: IllegalStateException) {
            // Ignore if never started.
        }
        record.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        // 20 ms of 16 kHz mono 16-bit PCM.
        const val FRAME_BYTES = 640
    }
}

class SystemAudioReceiver {
    private var track: AudioTrack? = null
    @Volatile
    var muted: Boolean = false

    fun start() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            SystemAudioSender.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(SystemAudioSender.FRAME_BYTES * 4)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SystemAudioSender.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack.play()
        track = audioTrack
    }

    fun write(buffer: ByteBuffer) {
        if (muted) return
        val active = track ?: return
        val len = buffer.remaining()
        if (len <= 0) return
        val bytes = ByteArray(len)
        buffer.get(bytes)
        active.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun stop() {
        val active = track ?: return
        track = null
        try {
            active.stop()
        } catch (_: IllegalStateException) {
            // Already stopped.
        }
        active.release()
    }
}
