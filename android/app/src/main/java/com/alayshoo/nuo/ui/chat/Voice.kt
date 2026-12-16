package com.alayshoo.nuo.ui.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The microphone, as the typing box sees it: whether it is listening, how
 * loud the last moments were (for the waveform), and for how long. What it
 * hears stays in memory, and [stop] hands it over once, as WAV.
 */
@Stable
interface VoiceInput {
    val recording: Boolean

    /** Loudness of the latest stretches, oldest first, each 0 (silence) to 1. At most [MaxLevels]. */
    val levels: List<Float>
    val elapsedMs: Long

    /** Starts listening; false if the microphone can't be had. */
    fun start(): Boolean

    /** Stops and hands over what was said, as WAV; null if nothing was. */
    fun stop(): ByteArray?

    /** Stops and lets go of what was said. */
    fun cancel()

    companion object {
        /** Enough bars for the widest typing box. */
        const val MaxLevels = 96
    }
}

/**
 * Listens through [AudioRecord]: 16 kHz mono, 16-bit, which every
 * speech-to-text model takes as WAV and which is small enough (about 2 MB a
 * minute) to send whole. At [MaxMs], or if the microphone stops giving sound,
 * it lets go of the microphone but keeps what it heard, still [recording] as
 * far as the typing box goes, so it can be sent or cancelled.
 */
class MicRecorder(private val scope: CoroutineScope) : VoiceInput {
    override var recording by mutableStateOf(false)
        private set
    override var levels: List<Float> by mutableStateOf(emptyList())
        private set
    override var elapsedMs by mutableLongStateOf(0L)
        private set

    private var record: AudioRecord? = null
    private var job: Job? = null

    /** This recording's sound. Each recording gets its own, so a late read can't leak into the next. */
    private var pcm = ByteArrayOutputStream()

    @SuppressLint("MissingPermission") // The screen asks for RECORD_AUDIO before starting.
    override fun start(): Boolean {
        if (recording) return true
        val min = AudioRecord.getMinBufferSize(Rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return false
        val r = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, ChunkBytes * 4))
        } catch (e: Exception) {
            return false
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return false
        }
        try {
            r.startRecording()
        } catch (e: Exception) {
            r.release()
            return false
        }
        val heard = ByteArrayOutputStream()
        pcm = heard
        levels = emptyList()
        elapsedMs = 0
        record = r
        recording = true
        job = scope.launch(Dispatchers.IO) {
            // This thread reads, so this thread lets go: stop() from the main
            // thread unblocks the read, and the release waits for it to return.
            try {
                val chunk = ByteArray(ChunkBytes)
                var bytes = 0L
                while (isActive && bytes < MaxMs * Rate / 1000 * 2) {
                    val n = r.read(chunk, 0, chunk.size)
                    if (n <= 0 || !isActive) break
                    synchronized(heard) { heard.write(chunk, 0, n) }
                    bytes += n
                    val level = loudness(chunk, n)
                    val ms = bytes * 1000 / (Rate * 2)
                    withContext(Dispatchers.Main) {
                        if (record === r) {
                            levels = (levels + level).takeLast(VoiceInput.MaxLevels)
                            elapsedMs = ms
                        }
                    }
                }
            } finally {
                runCatching { r.stop() }
                r.release()
                // Done by itself (time up, or the microphone went quiet): the
                // microphone is free, and what was heard waits to be sent.
                withContext(NonCancellable + Dispatchers.Main) { if (record === r) record = null }
            }
        }
        return true
    }

    override fun stop(): ByteArray? {
        if (!recording) return null
        val heard = pcm
        end()
        val data = synchronized(heard) { heard.toByteArray().also { heard.reset() } }
        return if (data.isEmpty()) null else wav(data, Rate)
    }

    override fun cancel() {
        if (!recording) return
        val heard = pcm
        end()
        synchronized(heard) { heard.reset() }
    }

    private fun end() {
        record?.let { runCatching { it.stop() } }
        record = null
        job?.cancel()
        job = null
        pcm = ByteArrayOutputStream()
        recording = false
        levels = emptyList()
    }

    companion object {
        const val Rate = 16_000

        /** A twentieth of a second: one bar of the waveform. */
        private const val ChunkBytes = Rate / 20 * 2

        /** Five minutes; a dictated message rarely runs past one. */
        const val MaxMs = 5 * 60 * 1000L
    }
}

/** How loud 16-bit samples are, 0 to 1: their RMS on a 50 dB scale, so speech fills the bar and room noise doesn't. */
internal fun loudness(pcm: ByteArray, n: Int): Float {
    val samples = n / 2
    if (samples == 0) return 0f
    val buf = ByteBuffer.wrap(pcm, 0, samples * 2).order(ByteOrder.LITTLE_ENDIAN)
    var sum = 0.0
    repeat(samples) { val s = buf.short.toDouble(); sum += s * s }
    val rms = sqrt(sum / samples)
    if (rms < 1) return 0f
    val db = 20 * log10(rms / 32768.0)
    return ((db + 50) / 50).toFloat().coerceIn(0f, 1f)
}

/** 16-bit mono [pcm] at [rate], with the 44-byte header that makes it a WAV file. */
internal fun wav(pcm: ByteArray, rate: Int): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
        put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size)
    }
    return header.array() + pcm
}
