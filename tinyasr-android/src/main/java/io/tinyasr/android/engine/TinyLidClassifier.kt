package io.tinyasr.android.engine

import android.os.SystemClock
import io.tinyasr.android.audio.PcmAudioCapture
import io.tinyasr.android.jni.TinyLidNative
import io.tinyasr.android.model.TinyAsrModelManifest
import java.util.Arrays
import java.util.concurrent.Executors
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

data class LidVerdict(
    val language: String,
    val probability: Float,
    val isConfident: Boolean,
    val speechMs: Int,
    val inferenceMs: Long,
)

/**
 * Runs on-device spoken language identification (`tinylid`) on a dedicated unpinned thread
 * so it never contends with `tinyasr` on big cores.
 */
internal class TinyLidClassifier {
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TinyLidClassifier").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /**
     * Filters [pcm16] to speech frames only, caps at 30 s, runs `tinylid_predict` +
     * `tinylid_restrict`, and returns the top class verdict.
     */
    suspend fun classify(
        loadedLid: LoadedLidModel,
        pcm16: ByteArray,
        allowedLanguages: List<String>,
        minSpeechMs: Int,
        minConfidenceOverride: Float? = null,
    ): LidVerdict? = withContext(dispatcher) {
        val speech = extractSpeechOnly(pcm16)
        val len = min(speech.size, MAX_SPEECH_BYTES)
        val speechMs = len / PcmAudioCapture.BYTES_PER_MS
        if (speechMs < minSpeechMs || len < 2) {
            return@withContext null
        }

        val probs = FloatArray(loadedLid.languages.size)
        val t0 = SystemClock.elapsedRealtime()
        val ok = TinyLidNative.nativePredictPcm16(
            modelHandle = loadedLid.handle,
            pcmBytes = speech,
            offset = 0,
            length = len,
            exact = false,
            probsOut = probs,
        )
        if (!ok) return@withContext null

        val allowedCsv = allowedLanguages
            .map(TinyAsrModelManifest::normalizeBaseLang)
            .distinct()
            .joinToString(",")
        if (allowedCsv.isNotEmpty()) {
            TinyLidNative.nativeRestrict(loadedLid.handle, probs, allowedCsv)
        }
        val elapsedMs = SystemClock.elapsedRealtime() - t0

        var topIdx = 0
        for (i in 1 until probs.size) {
            if (probs[i] > probs[topIdx]) topIdx = i
        }
        val lang = loadedLid.languages.getOrNull(topIdx) ?: return@withContext null
        val p = probs[topIdx]
        val isRealLang = lang != "other" && lang != "nospeech"
        val threshold = minConfidenceOverride ?: minConfidenceForSpeechMs(speechMs)

        LidVerdict(
            language = lang,
            probability = p,
            isConfident = isRealLang && p >= threshold,
            speechMs = speechMs,
            inferenceMs = elapsedMs,
        )
    }

    suspend fun measureSpeechMs(pcm16: ByteArray): Int = withContext(dispatcher) {
        min(extractSpeechOnly(pcm16).size, MAX_SPEECH_BYTES) / PcmAudioCapture.BYTES_PER_MS
    }

    companion object {
        private const val MAX_SPEECH_BYTES = 30_000 * PcmAudioCapture.BYTES_PER_MS
        const val SWITCH_CONFIRMED_THRESHOLD = 0.80f
        val STEP_THRESHOLDS_MS = intArrayOf(1_000, 2_000, 5_000, 10_000)

        fun minConfidenceForSpeechMs(speechMs: Int): Float = when {
            speechMs < 1_000 -> 2.0f
            speechMs < 2_000 -> 0.85f
            speechMs < 5_000 -> 0.75f
            speechMs < 10_000 -> 0.60f
            else -> 0.50f
        }

        /**
         * Keeps 30 ms frames louder than `noiseFloor + 12 dB` (minimum `-55 dBFS`),
         * plus 200 ms padding around active speech frames.
         */
        internal fun extractSpeechOnly(pcm: ByteArray): ByteArray {
            val hop = 480 * 2
            val frameCount = pcm.size / hop
            if (frameCount <= 0) return ByteArray(0)

            val db = FloatArray(frameCount)
            for (f in 0 until frameCount) {
                var energy = 0.0
                val start = f * hop
                val end = start + hop
                var i = start
                while (i < end) {
                    val lo = pcm[i].toInt() and 0xFF
                    val hi = pcm[i + 1].toInt()
                    val v = ((hi shl 8) or lo).toShort().toFloat() / 32768f
                    energy += v * v
                    i += 2
                }
                db[f] = (10.0 * log10(energy / 480.0 + 1e-12)).toFloat()
            }

            val sorted = db.clone()
            Arrays.sort(sorted)
            val noiseFloor = sorted[(frameCount * 0.1f).toInt().coerceIn(0, frameCount - 1)]
            val threshold = max(noiseFloor + 12f, -55f)
            val padFrames = (0.2f / 0.03f).roundToInt()

            val keep = BooleanArray(frameCount)
            for (f in 0 until frameCount) {
                if (db[f] <= threshold) continue
                val lo = max(0, f - padFrames)
                val hi = min(frameCount - 1, f + padFrames)
                for (g in lo..hi) keep[g] = true
            }

            var keptCount = 0
            for (k in keep) if (k) keptCount++
            if (keptCount == 0) return ByteArray(0)

            val out = ByteArray(keptCount * hop)
            var offset = 0
            for (f in 0 until frameCount) {
                if (!keep[f]) continue
                System.arraycopy(pcm, f * hop, out, offset, hop)
                offset += hop
            }
            return out
        }
    }
}
