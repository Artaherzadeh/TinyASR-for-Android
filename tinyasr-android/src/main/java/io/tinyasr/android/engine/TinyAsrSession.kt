package io.tinyasr.android.engine

import android.os.SystemClock
import android.util.Log
import io.tinyasr.android.audio.PcmAudioCapture
import io.tinyasr.android.jni.TinyAsrNative
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray

/**
 * Snapshot emitted whenever the speech engine produces new committed or partial transcript words.
 *
 * [stableLength] is the prefix length inside [fullText] produced by final commits + full-context
 * open pass; characters after [stableLength] come from the fast streaming pass and may refine.
 */
data class TranscriptUpdate(
    val committed: String,
    val partialOpen: String,
    val partialTail: String,
    val fullText: String,
    val stableLength: Int,
    val activeLanguage: String?,
    val endOfUtterance: Boolean,
)

data class SessionStats(
    val audioMs: Long,
    val busyMs: Long,
    val realTimeFactor: Float,
)

/**
 * Drives a single native `tinyasr` recognition session on its own big-core-pinned worker thread.
 */
internal class TinyAsrSession(
    private val modelsManager: TinyAsrModelsManager,
    private val loadedModel: LoadedAsrModel,
    private val capture: PcmAudioCapture,
    private val lang: String,
    private val beam: Int = 0,
    private val lowCpu: Boolean = false,
    private val contextTitle: String? = null,
    private val contextDescription: String? = null,
    private val contextCaption: String? = null,
    private val contextScore: Float = 0f,
    private val onUpdate: (TranscriptUpdate) -> Unit,
    private val onFinished: (finalText: String, stats: SessionStats) -> Unit,
) {
    private val cancelled = AtomicBoolean(false)
    private val finishRequested = AtomicBoolean(false)

    private val committed = StringBuilder()
    private var partialOpen = ""
    private var partialTail = ""
    private var partialJoin = false
    private var tailJoin = false
    private var activeLang: String? = lang.ifBlank { null }
    private var endOfUtterance = false

    private var worker: Thread? = null

    fun start(fromByte: Int = 0) {
        worker = Thread({
            runLoop(fromByte)
        }, "TinyAsrSession").apply {
            start()
        }
    }

    fun requestFinish() {
        finishRequested.set(true)
    }

    fun cancel() {
        cancelled.set(true)
        worker?.interrupt()
    }

    private fun runLoop(startByte: Int) {
        var sessionHandle = 0L
        var position = startByte
        var totalBusyMs = 0L
        try {
            TinyAsrNative.nativePinFast()
            sessionHandle = TinyAsrNative.nativeSessionNew(
                modelsHandle = loadedModel.handle,
                lang = lang,
                beam = beam,
                lowCpu = lowCpu,
            )
            if (sessionHandle == 0L) {
                Log.e(TAG, "tinyasr_session_new returned 0 for model=${loadedModel.modelId} lang=$lang")
                if (!cancelled.get()) {
                    onFinished("", SessionStats(0L, 0L, 0f))
                }
                return
            }
            if (!contextTitle.isNullOrBlank() || !contextDescription.isNullOrBlank() || !contextCaption.isNullOrBlank()) {
                TinyAsrNative.nativeSessionSetContext(
                    sessionHandle = sessionHandle,
                    title = contextTitle,
                    description = contextDescription,
                    caption = contextCaption,
                    score = contextScore,
                )
            }

            while (!cancelled.get()) {
                val finishing = finishRequested.get()
                val chunk = capture.readChunk(
                    fromByte = position,
                    maxLength = MAX_PUSH_BYTES,
                    waitMs = if (finishing) 0L else POLL_WAIT_MS,
                )
                if (chunk.isNotEmpty()) {
                    position += chunk.size
                    val t0 = SystemClock.elapsedRealtime()
                    val jsonBytes = TinyAsrNative.nativeSessionPushPcm16(
                        sessionHandle = sessionHandle,
                        pcmBytes = chunk,
                        offset = 0,
                        length = chunk.size,
                    )
                    totalBusyMs += SystemClock.elapsedRealtime() - t0
                    if (!cancelled.get() && jsonBytes != null) {
                        handleEvents(jsonBytes, sessionHandle)
                    }
                    continue
                }
                if (finishing && capture.isStopped()) {
                    break
                }
            }

            if (!cancelled.get()) {
                val t0 = SystemClock.elapsedRealtime()
                val finishBytes = TinyAsrNative.nativeSessionFinish(sessionHandle)
                totalBusyMs += SystemClock.elapsedRealtime() - t0
                if (finishBytes != null) {
                    handleEvents(finishBytes, sessionHandle)
                }
                val audioMs = (position / PcmAudioCapture.BYTES_PER_MS).toLong()
                val rtf = if (audioMs > 0L) totalBusyMs.toFloat() / audioMs.toFloat() else 0f
                val finalText = buildFullText().first
                Log.d(
                    TAG,
                    "Session finished (${loadedModel.modelId}/$lang): audio=${audioMs}ms busy=${totalBusyMs}ms rtf=${"%.2f".format(rtf)} chars=${finalText.length}",
                )
                onFinished(finalText, SessionStats(audioMs = audioMs, busyMs = totalBusyMs, realTimeFactor = rtf))
            }
        } catch (t: Throwable) {
            if (!cancelled.get()) {
                Log.e(TAG, "Session loop failed", t)
                onFinished(buildFullText().first, SessionStats(0L, totalBusyMs, 0f))
            }
        } finally {
            if (sessionHandle != 0L) {
                TinyAsrNative.nativeSessionFree(sessionHandle)
            }
            modelsManager.releaseAsr(loadedModel)
        }
    }

    private fun handleEvents(utf8Bytes: ByteArray, sessionHandle: Long) {
        if (utf8Bytes.size <= 2) return
        val json = String(utf8Bytes, StandardCharsets.UTF_8)
        var changed = false
        try {
            val events = JSONArray(json)
            for (i in 0 until events.length()) {
                val obj = events.optJSONObject(i) ?: continue
                when (obj.optString("type")) {
                    "commit" -> {
                        appendWords(committed, obj.optJSONArray("words"))
                        changed = true
                    }
                    "replace" -> {
                        committed.setLength(0)
                        appendWords(committed, obj.optJSONArray("words"))
                        partialOpen = ""
                        partialTail = ""
                        changed = true
                    }
                    "partial" -> {
                        val openArr = obj.optJSONArray("open")
                        val tailArr = obj.optJSONArray("tail")
                        partialJoin = firstWordJoins(openArr ?: tailArr)
                        tailJoin = firstWordJoins(tailArr)
                        val openBuf = StringBuilder()
                        appendWords(openBuf, openArr)
                        val tailBuf = StringBuilder()
                        appendWords(tailBuf, tailArr)
                        partialOpen = openBuf.toString()
                        partialTail = tailBuf.toString()
                        changed = true
                    }
                    "eou" -> {
                        endOfUtterance = obj.optDouble("p", 0.0) > 0.5
                        changed = true
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse tinyasr event JSON (${json.length} chars)", e)
        }
        if (changed && !cancelled.get()) {
            val nativeLang = TinyAsrNative.nativeSessionLang(sessionHandle)
            if (!nativeLang.isNullOrBlank()) {
                activeLang = nativeLang
            }
            val (fullText, stableLen) = buildFullText()
            onUpdate(
                TranscriptUpdate(
                    committed = committed.toString(),
                    partialOpen = partialOpen,
                    partialTail = partialTail,
                    fullText = fullText,
                    stableLength = stableLen,
                    activeLanguage = activeLang,
                    endOfUtterance = endOfUtterance,
                ),
            )
        }
    }

    private fun buildFullText(): Pair<String, Int> {
        val committedStr = committed.toString()
        val withOpen = concatWords(committedStr, partialOpen, partialJoin)
        val stableLen = withOpen.length
        val joinBeforeTail = if (partialOpen.isEmpty()) partialJoin else tailJoin
        val full = concatWords(withOpen, partialTail, joinBeforeTail)
        return full to stableLen
    }

    companion object {
        private const val TAG = "TinyAsrSession"
        private const val POLL_WAIT_MS = 40L
        private const val MAX_PUSH_BYTES = 320 * PcmAudioCapture.BYTES_PER_MS

        internal fun concatWords(left: String, right: String, join: Boolean): String = when {
            left.isEmpty() -> right
            right.isEmpty() -> left
            join -> left + right
            else -> "$left $right"
        }

        private fun firstWordJoins(words: JSONArray?): Boolean {
            if (words == null || words.length() == 0) return false
            return words.optJSONObject(0)?.optBoolean("join", false) == true
        }

        private fun appendWords(out: StringBuilder, words: JSONArray?) {
            if (words == null) return
            for (i in 0 until words.length()) {
                val w = words.optJSONObject(i) ?: continue
                val text = w.optString("text")
                if (text.isEmpty()) continue
                if (out.isNotEmpty() && !w.optBoolean("join", false)) {
                    out.append(' ')
                }
                out.append(text)
            }
        }
    }
}
