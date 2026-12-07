package io.tinyasr.android

import android.content.Context
import android.util.Log
import io.tinyasr.android.audio.PcmAudioCapture
import io.tinyasr.android.engine.LoadedLidModel
import io.tinyasr.android.engine.SessionStats
import io.tinyasr.android.engine.TinyAsrModelsManager
import io.tinyasr.android.engine.TinyAsrSession
import io.tinyasr.android.engine.TinyLidClassifier
import io.tinyasr.android.model.AssetModelSource
import io.tinyasr.android.model.ModelSource
import io.tinyasr.android.model.TinyAsrModelManifest
import io.tinyasr.android.model.TinyAsrModelRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Recognition language selection mode. */
sealed interface SpeechMode {
    /** Fixed single language (skips loading `tinylid`). */
    data class Single(val languageCode: String) : SpeechMode

    /** Automatic language detection using `tinylid` across [allowedLanguages] with full-audio replay. */
    data class Auto(
        val allowedLanguages: List<String> = listOf("en", "fa", "ar"),
        val preferredStartLanguage: String = "en",
    ) : SpeechMode
}

/** Live state of on-device speech recognition. */
sealed interface SpeechState {
    data object Idle : SpeechState

    data class LoadingModel(
        val modelId: String,
        val languageCode: String,
    ) : SpeechState

    data class Listening(
        val text: String,
        val stableLength: Int,
        val level: Float,
        val activeLanguage: String,
        val isAutoDetect: Boolean,
    ) : SpeechState

    data class Finalizing(
        val text: String,
        val activeLanguage: String,
    ) : SpeechState

    data class Error(
        val message: String,
    ) : SpeechState
}

/** Runtime benchmark & lifecycle telemetry. */
data class SpeechMetrics(
    val loadedAsrModelId: String? = null,
    val isLidLoaded: Boolean = false,
    val lastAsrLoadMs: Long = 0L,
    val lastLidLoadMs: Long = 0L,
    val lastAudioMs: Long = 0L,
    val lastBusyMs: Long = 0L,
    val lastRtf: Float = 0f,
    val lastActiveLanguage: String? = null,
)

/**
 * High-level Kotlin controller for live on-device speech-to-text using `tinyasr` and `tinylid`.
 *
 * @param manifest Model manifest (defaults to all 15 language packs + VAD + tinylid + tinypar).
 * @param modelSource Where model files are extracted/downloaded from ([AssetModelSource] or [HttpCdnModelSource]).
 * @param beamWidth Full-context beam width (`0` = library default 4, `1` = greedy, `2` = fast beam).
 * @param lowCpu Enables `tinyasr`'s low-CPU scheduling mode for slower devices.
 * @param idleUnloadDelayMs Optional idle timeout in ms to unload models automatically (`0` = manual unload).
 */
class TinyAsrController(
    context: Context,
    manifest: TinyAsrModelManifest = TinyAsrModelManifest.allLanguages(),
    modelSource: ModelSource = AssetModelSource(context),
    private val beamWidth: Int = 0,
    private val lowCpu: Boolean = false,
    idleUnloadDelayMs: Long = TinyAsrModelsManager.DEFAULT_IDLE_UNLOAD_MS,
) {
    private val appContext = context.applicationContext

    val registry = TinyAsrModelRegistry(
        context = appContext,
        manifest = manifest,
        source = modelSource,
    )
    private val modelsManager = TinyAsrModelsManager(
        registry = registry,
        idleUnloadDelayMs = idleUnloadDelayMs,
    )
    private val lidClassifier = TinyLidClassifier()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Idle)
    val state: StateFlow<SpeechState> = _state.asStateFlow()

    private val _metrics = MutableStateFlow(SpeechMetrics())
    val metrics: StateFlow<SpeechMetrics> = _metrics.asStateFlow()

    private var activeCapture: PcmAudioCapture? = null
    private var activeSession: TinyAsrSession? = null
    private var activeLidLease: LoadedLidModel? = null
    private var startJob: Job? = null
    private var lidJob: Job? = null

    @Volatile
    private var sessionEpoch = 0

    @Volatile
    private var currentMode: SpeechMode = SpeechMode.Single("en")

    @Volatile
    private var currentLanguage: String = "en"

    @Volatile
    private var currentModelId: String = ""

    @Volatile
    private var lidConfirmed: Boolean = false

    @Volatile
    private var latestText: String = ""

    @Volatile
    private var latestStableLen: Int = 0

    @Volatile
    private var latestLevel: Float = 0f

    @Volatile
    private var onFinalTextCallback: ((String) -> Unit)? = null

    val isActive: Boolean
        get() = _state.value is SpeechState.LoadingModel ||
            _state.value is SpeechState.Listening ||
            _state.value is SpeechState.Finalizing

    /**
     * Begins microphone capture immediately and lazily loads the required model(s).
     * Audio captured during model loading is buffered in RAM and fed from byte 0 so opening words
     * are not clipped.
     */
    fun startListening(
        mode: SpeechMode,
        onFinalText: ((String) -> Unit)? = null,
    ) {
        if (isActive) {
            stopListening()
            return
        }
        modelsManager.cancelIdleUnload()
        cleanupActiveHandles(wipeAudio = true)

        val epoch = ++sessionEpoch
        currentMode = mode
        onFinalTextCallback = onFinalText
        latestText = ""
        latestStableLen = 0
        latestLevel = 0f
        lidConfirmed = false

        val initialLang = when (mode) {
            is SpeechMode.Single -> TinyAsrModelManifest.normalizeBaseLang(mode.languageCode)
            is SpeechMode.Auto -> TinyAsrModelManifest.normalizeBaseLang(mode.preferredStartLanguage)
        }
        val initialSpec = registry.manifest.asrSpecForLanguage(initialLang)
            ?: registry.manifest.asrSpecForLanguage("en")
        if (initialSpec == null) {
            _state.value = SpeechState.Error("No speech model configured for language '$initialLang'")
            return
        }
        currentLanguage = initialLang
        currentModelId = initialSpec.id

        val capture = PcmAudioCapture()
        if (!capture.start { level ->
                latestLevel = level
                val cur = _state.value
                if (cur is SpeechState.Listening && epoch == sessionEpoch) {
                    _state.value = cur.copy(level = level)
                }
            }
        ) {
            capture.wipe()
            _state.value = SpeechState.Error("Unable to open microphone")
            return
        }
        activeCapture = capture
        _state.value = SpeechState.LoadingModel(modelId = initialSpec.id, languageCode = initialLang)

        startJob = scope.launch {
            try {
                if (mode is SpeechMode.Auto) {
                    val lid = modelsManager.acquireLid()
                    if (epoch != sessionEpoch) {
                        modelsManager.releaseLid(lid)
                        return@launch
                    }
                    activeLidLease = lid
                    refreshMetrics()
                    launchAutoDetectLoop(epoch, capture, lid, mode)
                }

                startOrSwitchAsrSession(
                    epoch = epoch,
                    capture = capture,
                    langCode = initialLang,
                    isAuto = mode is SpeechMode.Auto,
                )
            } catch (t: Throwable) {
                if (epoch != sessionEpoch) return@launch
                Log.e(TAG, "Failed to start speech session", t)
                cleanupActiveHandles(wipeAudio = true)
                _state.value = SpeechState.Error(t.message ?: "Failed to load speech model")
                modelsManager.scheduleIdleUnload()
                refreshMetrics()
            }
        }
    }

    /**
     * Stops microphone capture, runs `tinyasr_session_finish()` for the final full-context pass,
     * delivers the final transcript, wipes all recorded PCM from RAM, and schedules optional idle unload.
     */
    fun stopListening(onFinalOverride: ((String) -> Unit)? = null) {
        if (onFinalOverride != null) {
            onFinalTextCallback = onFinalOverride
        }
        val epoch = sessionEpoch
        val capture = activeCapture
        if (capture == null) {
            if (_state.value !is SpeechState.Idle) {
                _state.value = SpeechState.Idle
            }
            return
        }
        capture.stop()
        lidJob?.cancel()
        lidJob = null

        val session = activeSession
        val mode = currentMode
        val lid = activeLidLease

        _state.value = SpeechState.Finalizing(text = latestText, activeLanguage = currentLanguage)

        if (mode is SpeechMode.Auto && !lidConfirmed && lid != null) {
            scope.launch {
                val pcm = capture.copyRange(0, capture.sizeBytes())
                val verdict = lidClassifier.classify(
                    loadedLid = lid,
                    pcm16 = pcm,
                    allowedLanguages = mode.allowedLanguages,
                    minSpeechMs = 500,
                    minConfidenceOverride = 0.60f,
                )
                if (epoch != sessionEpoch) return@launch
                if (verdict != null && verdict.isConfident && verdict.language != currentLanguage) {
                    try {
                        startOrSwitchAsrSession(
                            epoch = epoch,
                            capture = capture,
                            langCode = verdict.language,
                            isAuto = true,
                            finishImmediately = true,
                        )
                        return@launch
                    } catch (t: Throwable) {
                        Log.e(TAG, "Final language switch failed, finishing current session", t)
                    }
                }
                finishCurrentSessionOrComplete(epoch, session)
            }
        } else {
            finishCurrentSessionOrComplete(epoch, session)
        }
    }

    /** Cancels recording immediately and wipes all PCM audio from memory. */
    fun cancelListening() {
        sessionEpoch++
        cleanupActiveHandles(wipeAudio = true)
        _state.value = SpeechState.Idle
        modelsManager.scheduleIdleUnload()
        refreshMetrics()
    }

    /** Cancels active recording, wipes PCM audio, and frees all loaded native models immediately. */
    fun release() {
        sessionEpoch++
        cleanupActiveHandles(wipeAudio = true)
        modelsManager.unloadAll()
        _state.value = SpeechState.Idle
        refreshMetrics()
    }

    private fun finishCurrentSessionOrComplete(epoch: Int, session: TinyAsrSession?) {
        if (session != null) {
            session.requestFinish()
        } else {
            completeSession(epoch, latestText, null)
        }
    }

    private suspend fun startOrSwitchAsrSession(
        epoch: Int,
        capture: PcmAudioCapture,
        langCode: String,
        isAuto: Boolean,
        finishImmediately: Boolean = false,
    ) {
        val spec = registry.manifest.asrSpecForLanguage(langCode) ?: return
        activeSession?.cancel()
        activeSession = null

        currentLanguage = langCode
        currentModelId = spec.id
        if (!finishImmediately) {
            _state.value = SpeechState.LoadingModel(modelId = spec.id, languageCode = langCode)
        }

        val loaded = modelsManager.acquireAsr(spec)
        if (epoch != sessionEpoch) {
            modelsManager.releaseAsr(loaded)
            return
        }
        refreshMetrics()

        val effectiveLang = loaded.languages.firstOrNull {
            TinyAsrModelManifest.normalizeBaseLang(it) == langCode
        } ?: langCode

        val session = TinyAsrSession(
            modelsManager = modelsManager,
            loadedModel = loaded,
            capture = capture,
            langs = effectiveLang,
            startLang = effectiveLang,
            beam = beamWidth,
            lowCpu = lowCpu,
            onUpdate = { update ->
                scope.launch {
                    if (epoch != sessionEpoch) return@launch
                    latestText = update.fullText
                    latestStableLen = update.stableLength
                    val lang = update.activeLanguage?.let(TinyAsrModelManifest::normalizeBaseLang)
                        ?: currentLanguage
                    currentLanguage = lang
                    if (_state.value !is SpeechState.Finalizing) {
                        _state.value = SpeechState.Listening(
                            text = update.fullText,
                            stableLength = update.stableLength,
                            level = latestLevel,
                            activeLanguage = lang,
                            isAutoDetect = isAuto,
                        )
                    } else {
                        _state.value = SpeechState.Finalizing(
                            text = update.fullText,
                            activeLanguage = lang,
                        )
                    }
                }
            },
            onFinished = { finalText, stats ->
                scope.launch {
                    completeSession(epoch, finalText, stats)
                }
            },
        )

        activeSession = session
        if (finishImmediately || capture.isStopped()) {
            _state.value = SpeechState.Finalizing(text = latestText, activeLanguage = langCode)
            session.requestFinish()
        } else {
            _state.value = SpeechState.Listening(
                text = latestText,
                stableLength = latestStableLen,
                level = latestLevel,
                activeLanguage = langCode,
                isAutoDetect = isAuto,
            )
        }
        session.start(fromByte = 0)
    }

    private fun launchAutoDetectLoop(
        epoch: Int,
        capture: PcmAudioCapture,
        lid: LoadedLidModel,
        mode: SpeechMode.Auto,
    ) {
        lidJob?.cancel()
        lidJob = scope.launch {
            var lastCheckedBytes = 0
            var nextStepIndex = 0
            var prevSpeechMs = 0
            var lastAnsweredSpeechMs = 0

            while (isActive && epoch == sessionEpoch && !capture.isStopped()) {
                delay(LID_TICK_MS)
                if (epoch != sessionEpoch || capture.isStopped()) break

                val currentSize = capture.sizeBytes()
                if (currentSize - lastCheckedBytes < LID_MIN_NEW_BYTES) continue
                lastCheckedBytes = currentSize

                val pcm = capture.copyRange(0, currentSize)
                val speechMs = lidClassifier.measureSpeechMs(pcm)
                if (epoch != sessionEpoch || capture.isStopped()) break

                val reachedStep = nextStepIndex < TinyLidClassifier.STEP_THRESHOLDS_MS.size &&
                    speechMs >= TinyLidClassifier.STEP_THRESHOLDS_MS[nextStepIndex]
                val pausedWithNewSpeech = speechMs >= 1_000 &&
                    (speechMs - prevSpeechMs) < 100 &&
                    (speechMs - lastAnsweredSpeechMs) >= 100
                prevSpeechMs = speechMs

                if (!reachedStep && !pausedWithNewSpeech) continue

                val verdict = lidClassifier.classify(
                    loadedLid = lid,
                    pcm16 = pcm,
                    allowedLanguages = mode.allowedLanguages,
                    minSpeechMs = 1_000,
                )
                if (epoch != sessionEpoch || capture.isStopped() || verdict == null) continue

                lastAnsweredSpeechMs = verdict.speechMs
                while (nextStepIndex < TinyLidClassifier.STEP_THRESHOLDS_MS.size &&
                    TinyLidClassifier.STEP_THRESHOLDS_MS[nextStepIndex] <= verdict.speechMs
                ) {
                    nextStepIndex++
                }

                Log.d(
                    TAG,
                    "tinylid verdict: lang=${verdict.language} p=${"%.2f".format(verdict.probability)} " +
                        "sure=${verdict.isConfident} speech=${verdict.speechMs}ms in ${verdict.inferenceMs}ms",
                )

                if (!verdict.isConfident) continue
                if (verdict.language == currentLanguage) {
                    lidConfirmed = true
                    continue
                }
                if (lidConfirmed && verdict.probability < TinyLidClassifier.SWITCH_CONFIRMED_THRESHOLD) {
                    continue
                }
                lidConfirmed = true
                Log.d(TAG, "Auto-detect switching $currentLanguage -> ${verdict.language} and replaying audio")
                try {
                    startOrSwitchAsrSession(
                        epoch = epoch,
                        capture = capture,
                        langCode = verdict.language,
                        isAuto = true,
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "Auto-detect model switch failed", t)
                }
            }
        }
    }

    private fun completeSession(epoch: Int, finalText: String, stats: SessionStats?) {
        if (epoch != sessionEpoch) return
        val callback = onFinalTextCallback
        cleanupActiveHandles(wipeAudio = true)
        _state.value = SpeechState.Idle
        modelsManager.scheduleIdleUnload()
        _metrics.update {
            it.copy(
                loadedAsrModelId = modelsManager.loadedAsrModelId,
                isLidLoaded = modelsManager.isLidLoaded,
                lastAsrLoadMs = modelsManager.lastAsrLoadMs,
                lastLidLoadMs = modelsManager.lastLidLoadMs,
                lastAudioMs = stats?.audioMs ?: it.lastAudioMs,
                lastBusyMs = stats?.busyMs ?: it.lastBusyMs,
                lastRtf = stats?.realTimeFactor ?: it.lastRtf,
                lastActiveLanguage = currentLanguage,
            )
        }
        callback?.invoke(finalText.trim())
    }

    private fun cleanupActiveHandles(wipeAudio: Boolean) {
        startJob?.cancel()
        startJob = null
        lidJob?.cancel()
        lidJob = null

        activeSession?.cancel()
        activeSession = null

        activeLidLease?.let { lid ->
            modelsManager.releaseLid(lid)
        }
        activeLidLease = null

        val cap = activeCapture
        activeCapture = null
        if (cap != null) {
            if (wipeAudio) cap.wipe() else cap.stop()
        }
        onFinalTextCallback = null
    }

    private fun refreshMetrics() {
        _metrics.update {
            it.copy(
                loadedAsrModelId = modelsManager.loadedAsrModelId,
                isLidLoaded = modelsManager.isLidLoaded,
                lastAsrLoadMs = modelsManager.lastAsrLoadMs,
                lastLidLoadMs = modelsManager.lastLidLoadMs,
                lastActiveLanguage = currentLanguage,
            )
        }
    }

    companion object {
        private const val TAG = "TinyAsrController"
        private const val LID_TICK_MS = 700L
        private const val LID_MIN_NEW_BYTES = 500 * PcmAudioCapture.BYTES_PER_MS
    }
}
