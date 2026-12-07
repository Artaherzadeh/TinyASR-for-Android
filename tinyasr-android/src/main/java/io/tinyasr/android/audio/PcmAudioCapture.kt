package io.tinyasr.android.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.util.Arrays
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * In-memory 16 kHz mono PCM16 microphone capture for live streaming and Auto-Detect replay.
 * Audio is never written to disk and is securely zeroed via [wipe].
 */
class PcmAudioCapture(
    maxDurationSeconds: Int = DEFAULT_MAX_SECONDS,
) {
    private val maxBytes = SAMPLE_RATE * BYTES_PER_SAMPLE * maxDurationSeconds
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()

    private var buffer = ByteArray(SAMPLE_RATE * BYTES_PER_SAMPLE * 10)
    private var count = 0
    private var stopped = false

    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(onLevel: (Float) -> Unit): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            return false
        }

        val record = createAudioRecord(max(minBuf, CHUNK_BYTES * 4)) ?: return false
        return try {
            record.startRecording()
            audioRecord = record
            readerThread = Thread({
                val chunk = ByteArray(CHUNK_BYTES)
                while (true) {
                    synchronized(lock) {
                        if (stopped) return@Thread
                    }
                    val read = record.read(chunk, 0, chunk.size)
                    if (read <= 0) {
                        if (read < 0) Log.w(TAG, "AudioRecord.read returned $read")
                        break
                    }
                    append(chunk, read)
                    onLevel(computeNormalizedLevel(chunk, read))
                }
            }, "TinyAsrAudioCapture").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioRecord", e)
            runCatching { record.release() }
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSizeBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes,
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        Log.e(TAG, "Unable to initialize AudioRecord on any audio source")
        return null
    }

    private fun append(chunk: ByteArray, length: Int) {
        synchronized(lock) {
            if (stopped || count + length > maxBytes) return
            if (count + length > buffer.size) {
                val newCap = min(maxBytes, max(buffer.size * 2, count + length))
                buffer = buffer.copyOf(newCap)
            }
            System.arraycopy(chunk, 0, buffer, count, length)
            count += length
            lock.notifyAll()
        }
    }

    fun sizeBytes(): Int = synchronized(lock) { count }

    fun durationMs(): Int = sizeBytes() / BYTES_PER_MS

    fun isStopped(): Boolean = synchronized(lock) { stopped }

    fun readChunk(fromByte: Int, maxLength: Int, waitMs: Long): ByteArray {
        synchronized(lock) {
            if (fromByte >= count && !stopped && waitMs > 0L) {
                try {
                    lock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val available = count - fromByte
            if (available <= 0) return ByteArray(0)
            val len = min(available, maxLength) and 1.inv()
            if (len <= 0) return ByteArray(0)
            return Arrays.copyOfRange(buffer, fromByte, fromByte + len)
        }
    }

    fun copyRange(fromByte: Int, toByte: Int): ByteArray = synchronized(lock) {
        val start = fromByte.coerceIn(0, count)
        val end = toByte.coerceIn(start, count)
        val alignedEnd = start + ((end - start) and 1.inv())
        if (alignedEnd <= start) ByteArray(0) else Arrays.copyOfRange(buffer, start, alignedEnd)
    }

    fun stop() {
        val rec: AudioRecord?
        val thread: Thread?
        synchronized(lock) {
            if (stopped) return
            stopped = true
            rec = audioRecord
            audioRecord = null
            thread = readerThread
            readerThread = null
            lock.notifyAll()
        }
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300) }
        }
    }

    fun wipe() {
        stop()
        synchronized(lock) {
            Arrays.fill(buffer, 0)
            buffer = ByteArray(0)
            count = 0
            lock.notifyAll()
        }
    }

    companion object {
        private const val TAG = "TinyAsrAudioCapture"
        const val SAMPLE_RATE = 16_000
        const val BYTES_PER_SAMPLE = 2
        const val BYTES_PER_MS = SAMPLE_RATE * BYTES_PER_SAMPLE / 1000
        private const val CHUNK_BYTES = 3200
        private const val DEFAULT_MAX_SECONDS = 300

        private fun computeNormalizedLevel(pcm: ByteArray, length: Int): Float {
            val samples = length / 2
            if (samples <= 0) return 0f
            var sumSq = 0.0
            for (i in 0 until samples) {
                val lo = pcm[i * 2].toInt() and 0xFF
                val hi = pcm[i * 2 + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / samples)
            val db = 20.0 * log10(max(1.0, rms))
            return ((db - 42.0) / 30.0).toFloat().coerceIn(0f, 1f)
        }
    }
}
