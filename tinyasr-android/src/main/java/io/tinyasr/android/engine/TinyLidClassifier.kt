package io.tinyasr.android.engine

import android.os.SystemClock
import io.tinyasr.android.audio.PcmAudioCapture
import io.tinyasr.android.jni.TinyLidNative
import io.tinyasr.android.model.TinyAsrModelManifest
import java.util.Arrays
import java.util.Locale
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
    val normalizedProbability: Float,
    val otherProbability: Float,
    val isConfident: Boolean,
    val speechMs: Int,
    val inferenceMs: Long,
    val scoresSummary: String,
)

/**
 * Runs on-device spoken language identification (`tinylid`) on a dedicated unpinned thread
 * so it never contends with `tinyasr` on big cores. Uses native Silero VAD (`tinylid_speech`)
 * to strip silence, music, and background noise before running the parallel ARM64
 * `tinylid_predict_parallel` path, falling back to an energy gate only if VAD is absent.
 */
internal class TinyLidClassifier {
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TinyLidClassifier").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /**
     * Extracts speech-only audio (via native Silero VAD when attached, otherwise an energy gate),
     * caps at [maxSpeechMs], runs `tinylid_predict_parallel` + `tinylid_restrict`, and returns
     * the top language verdict among [allowedLanguages].
     */
    suspend fun classify(
        loadedLid: LoadedLidModel,
        pcm16: ByteArray,
        allowedLanguages: List<String>,
        minSpeechMs: Int,
        maxSpeechMs: Int = DEFAULT_MAX_SPEECH_MS,
        minConfidenceOverride: Float? = null,
    ): LidVerdict? = withContext(dispatcher) {
        val clampedMaxMs = maxSpeechMs.coerceIn(1_000, 30_000)
        val probs = FloatArray(loadedLid.languages.size)
        val t0 = SystemClock.elapsedRealtime()

        // Prefer native Silero VAD speech extraction + parallel prediction.
        var speechMs = TinyLidNative.nativePredictSpeechPcm16(
            modelHandle = loadedLid.handle,
            pcmBytes = pcm16,
            offset = 0,
            length = pcm16.size,
            minSpeechMs = minSpeechMs,
            maxSpeechMs = clampedMaxMs,
            exact = false,
            probsOut = probs,
        )
        if (speechMs == 0) {
            return@withContext null
        }
        if (speechMs < 0) {
            // Fallback if Silero VAD was not attached to the LID handle.
            val maxBytes = clampedMaxMs * PcmAudioCapture.BYTES_PER_MS
            val speech = extractSpeechOnly(pcm16)
            val len = min(speech.size, maxBytes)
            speechMs = len / PcmAudioCapture.BYTES_PER_MS
            if (speechMs < minSpeechMs || len < 2) {
                return@withContext null
            }
            val ok = TinyLidNative.nativePredictPcm16(
                modelHandle = loadedLid.handle,
                pcmBytes = speech,
                offset = 0,
                length = len,
                exact = false,
                probsOut = probs,
            )
            if (!ok) return@withContext null
        }

        val normalizedAllowed = allowedLanguages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val allowedCsv = normalizedAllowed.joinToString(",")
        if (allowedCsv.isNotEmpty()) {
            TinyLidNative.nativeRestrict(loadedLid.handle, probs, allowedCsv)
        }
        val elapsedMs = SystemClock.elapsedRealtime() - t0

        val allowedExactLower = normalizedAllowed.map { it.lowercase(Locale.US) }.toSet()
        val allowedBaseSet = normalizedAllowed.map(TinyAsrModelManifest::normalizeBaseLang).toSet()
        var topAllowedLang: String? = null
        var topAllowedProb = 0f
        var allowedSum = 0f
        var otherProb = 0f
        val summaryParts = ArrayList<String>(normalizedAllowed.size + 1)

        for (i in loadedLid.languages.indices) {
            val code = loadedLid.languages[i]
            val p = probs[i]
            if (code == "other" || code == "nospeech") {
                otherProb += p
            } else if (allowedExactLower.isEmpty() ||
                code.lowercase(Locale.US) in allowedExactLower ||
                TinyAsrModelManifest.normalizeBaseLang(code) in allowedBaseSet
            ) {
                allowedSum += p
                summaryParts.add(String.format(Locale.US, "%s=%.2f", code, p))
                if (p > topAllowedProb) {
                    topAllowedProb = p
                    topAllowedLang = code
                }
            }
        }
        summaryParts.add(String.format(Locale.US, "other=%.2f", otherProb))
        val summary = summaryParts.joinToString(" ")

        val normalizedTop = if (allowedSum > 1e-4f) topAllowedProb / allowedSum else 0f
        val threshold = minConfidenceOverride ?: minConfidenceForSpeechMs(speechMs)

        val rawConfident = topAllowedLang != null && topAllowedProb >= threshold
        val normalizedConfident = topAllowedLang != null &&
            speechMs >= 1_500 &&
            allowedSum >= MIN_ALLOWED_MASS_FOR_NORMALIZED &&
            topAllowedProb >= MIN_TOP_RAW_FOR_NORMALIZED &&
            normalizedTop >= max(threshold, MIN_NORMALIZED_DOMINANCE)

        val pickedLang = if (topAllowedLang != null && (rawConfident || normalizedConfident || topAllowedProb >= otherProb)) {
            topAllowedLang
        } else {
            "other"
        }
        val pickedRaw = if (pickedLang == "other") otherProb else topAllowedProb

        LidVerdict(
            language = pickedLang,
            probability = pickedRaw,
            normalizedProbability = if (pickedLang == "other") 0f else normalizedTop,
            otherProbability = otherProb,
            isConfident = rawConfident || normalizedConfident,
            speechMs = speechMs,
            inferenceMs = elapsedMs,
            scoresSummary = summary,
        )
    }

    suspend fun measureSpeechMs(
        loadedLid: LoadedLidModel,
        pcm16: ByteArray,
        maxSpeechMs: Int = DEFAULT_MAX_SPEECH_MS,
    ): Int = withContext(dispatcher) {
        val clampedMaxMs = maxSpeechMs.coerceIn(1_000, 30_000)
        val nativeMs = TinyLidNative.nativeSpeechMsPcm16(
            modelHandle = loadedLid.handle,
            pcmBytes = pcm16,
            offset = 0,
            length = pcm16.size,
            maxSpeechMs = clampedMaxMs,
        )
        if (nativeMs >= 0) {
            return@withContext nativeMs
        }
        val maxBytes = clampedMaxMs * PcmAudioCapture.BYTES_PER_MS
        min(extractSpeechOnly(pcm16).size, maxBytes) / PcmAudioCapture.BYTES_PER_MS
    }

    companion object {
        const val DEFAULT_MAX_SPEECH_MS = 10_000
        const val SWITCH_CONFIRMED_THRESHOLD = 0.80f
        private const val MIN_ALLOWED_MASS_FOR_NORMALIZED = 0.12f
        private const val MIN_TOP_RAW_FOR_NORMALIZED = 0.08f
        private const val MIN_NORMALIZED_DOMINANCE = 0.85f
        val STEP_THRESHOLDS_MS = intArrayOf(1_000, 2_000, 5_000, 10_000)

        fun minConfidenceForSpeechMs(speechMs: Int): Float = when {
            speechMs < 1_000 -> 2.0f
            speechMs < 2_000 -> 0.85f
            speechMs < 5_000 -> 0.75f
            speechMs < 10_000 -> 0.60f
            else -> 0.50f
        }

        /**
         * Fallback energy-gate speech extractor used only when Silero VAD is not attached:
         * keeps 30 ms frames louder than `noiseFloor + 12 dB` (minimum `-55 dBFS`),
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
