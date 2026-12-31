package io.tinyasr.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import io.tinyasr.android.audio.PcmAudioCapture
import io.tinyasr.android.engine.DeviceSpeechConfig
import io.tinyasr.android.engine.DeviceSpeechProfile
import io.tinyasr.android.engine.DeviceSpeechTier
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

/**
 * Optional shallow-fusion context biasing hints passed to `tinyasr_session_set_context` for rare words,
 * names, tags, and custom terms. Common single-token words are filtered automatically using the loaded
 * model's BPE vocabulary.
 */
data class SpeechContextBias(
    val title: String? = null,
    val description: String? = null,
    val caption: String? = null,
    val score: Float = 0f,
)

/** Recognition language selection mode. */
sealed interface SpeechMode {
    /** Fixed single language (fastest, highest reliability on short phrases, skips loading `tinylid`). */
    data class Single(
        val languageCode: String,
        val modelId: String? = null,
    ) : SpeechMode

    /** Automatic language detection using `tinylid` across [allowedLanguages] with full-audio replay. */
    data class Auto(
        val allowedLanguages: List<String> = listOf("en", "fa", "ar"),
        val preferredStartLanguage: String = "en",
        val preferLastDetectedLanguage: Boolean = true,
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
    val deviceConfig: DeviceSpeechConfig? = null,
)

/**
 * High-level, lifecycle-aware Kotlin controller for live on-device speech-to-text using `tinyasr` and `tinylid`.
 *
 * Key guarantees:
 * - Evaluates device RAM and big-core count once on first use and caches the optimal [DeviceSpeechConfig] permanently.
 * - Lazy-loads models on [startListening] while buffering microphone PCM from byte 0 so opening syllables aren't clipped.
 * - Automatically unloads models after idle timeout (30 s on High tier, shorter on low-RAM phones), unless overridden.
 * - Manages transient Android audio focus while recording and cleanly stops dictation if audio focus is lost.
 * - Immediately cancels, wipes recorded PCM audio from RAM, and unloads models on [onAppBackgrounded] / [release].
 *
 * @param manifest Model manifest (defaults to all 37 active packs / 75 languages + VAD + tinylid + tinypar).
 * @param modelSource Where model files are extracted/downloaded from ([AssetModelSource] or [HttpCdnModelSource]).
 * @param idleUnloadDelayOverrideMs Optional override for idle timeout in ms (`0` disables auto-unload; `null` uses [DeviceSpeechProfile]).
 * @param beamWidthOverride Optional override for full-context beam width (`0` = library default 4, `1` = greedy, `2` = fast beam; `null` uses [DeviceSpeechProfile]).
 * @param lowCpuOverride Optional override for `tinyasr`'s low-CPU scheduling mode (`null` uses [DeviceSpeechProfile]).
 */
class TinyAsrController(
    context: Context,
    manifest: TinyAsrModelManifest = TinyAsrModelManifest.allLanguages(),
    modelSource: ModelSource = AssetModelSource(context),
    private val idleUnloadDelayOverrideMs: Long? = null,
    private val beamWidthOverride: Int? = null,
    private val lowCpuOverride: Boolean? = null,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    val registry = TinyAsrModelRegistry(
        context = appContext,
        manifest = manifest,
        source = modelSource,
    )

    private val deviceConfig: DeviceSpeechConfig by lazy {
        DeviceSpeechProfile.resolve(appContext)
    }

    private val modelsManager: TinyAsrModelsManager by lazy {
        TinyAsrModelsManager(
            registry = registry,
            idleUnloadDelayMs = idleUnloadDelayOverrideMs ?: deviceConfig.idleUnloadMs,
        )
    }

    private val lidClassifier = TinyLidClassifier()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Idle)
    val state: StateFlow<SpeechState> = _state.asStateFlow()

    private val _metrics = MutableStateFlow(SpeechMetrics())
    val metrics: StateFlow<SpeechMetrics> = _metrics.asStateFlow()

    private var activeCapture: PcmAudioCapture? = null
    private var activeSession: TinyAsrSession? = null
    private var activeLidLease: LoadedLidModel? = null
    private var activeAudioFocusRequest: AudioFocusRequest? = null
    private var startJob: Job? = null
    private var lidJob: Job? = null

    @Volatile
    private var sessionEpoch = 0

    @Volatile
    private var currentMode: SpeechMode = SpeechMode.Single("en")

    @Volatile
    private var currentContextBias: SpeechContextBias? = null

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

    private var lastDetectedLanguage: String?
        get() = prefs.getString(KEY_LAST_AUTO_LANG, null)
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_LAST_AUTO_LANG).apply()
            } else {
                prefs.edit().putString(KEY_LAST_AUTO_LANG, value).apply()
            }
        }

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
        contextBias: SpeechContextBias? = null,
        onFinalText: ((String) -> Unit)? = null,
    ) {
        if (isActive) {
            stopListening()
            return
        }
        val cfg = deviceConfig
        modelsManager.cancelIdleUnload()
        cleanupActiveHandles(wipeAudio = true)

        val epoch = ++sessionEpoch
        currentMode = mode
        currentContextBias = contextBias
        onFinalTextCallback = onFinalText
        latestText = ""
        latestStableLen = 0
        latestLevel = 0f
        lidConfirmed = false

        val initialLang = when (mode) {
            is SpeechMode.Single -> mode.languageCode.trim().ifEmpty { "en" }
            is SpeechMode.Auto -> {
                val allowedNormalized = mode.allowedLanguages.map { it.trim() }
                val allowedBases = allowedNormalized.map(TinyAsrModelManifest::normalizeBaseLang)
                val remembered = if (mode.preferLastDetectedLanguage) lastDetectedLanguage else null
                if (remembered != null && (
                        allowedNormalized.isEmpty() ||
                            allowedNormalized.any { it.equals(remembered, ignoreCase = true) } ||
                            TinyAsrModelManifest.normalizeBaseLang(remembered) in allowedBases
                        )
                ) {
                    remembered
                } else {
                    mode.preferredStartLanguage.trim().ifEmpty { "en" }
                }
            }
        }
        val explicitModelId = (mode as? SpeechMode.Single)?.modelId
        val initialSpec = explicitModelId?.let { registry.manifest.specById(it) }
            ?: registry.manifest.asrSpecForLanguage(initialLang)
            ?: registry.manifest.asrSpecForLanguage("en")
        if (initialSpec == null) {
            _state.value = SpeechState.Error("No speech model configured for language '$initialLang'")
            return
        }
        currentLanguage = initialLang
        currentModelId = initialSpec.id

        requestTransientAudioFocus(epoch)

        val capture = PcmAudioCapture()
        if (!capture.start { level ->
                latestLevel = level
                val cur = _state.value
                if (cur is SpeechState.Listening && epoch == sessionEpoch) {
                    _state.value = cur.copy(level = level)
                }
            }
        ) {
            abandonAudioFocus()
            capture.wipe()
            _state.value = SpeechState.Error("Unable to open microphone")
            return
        }
        activeCapture = capture
        _state.value = SpeechState.LoadingModel(modelId = initialSpec.id, languageCode = initialLang)

        startJob = scope.launch {
            try {
                if (mode is SpeechMode.Auto) {
                    val lidThreads = if (cfg.tier == DeviceSpeechTier.High) 2 else 1
                    val lid = modelsManager.acquireLid(threads = lidThreads)
                    if (epoch != sessionEpoch) {
                        modelsManager.releaseLid(lid)
                        return@launch
                    }
                    activeLidLease = lid
                    refreshMetrics()
                    launchAutoDetectLoop(epoch, capture, lid, mode, cfg)
                }

                startOrSwitchAsrSession(
                    epoch = epoch,
                    capture = capture,
                    langCode = initialLang,
                    isAuto = mode is SpeechMode.Auto,
                    cfg = cfg,
                    explicitModelId = explicitModelId,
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
        abandonAudioFocus()
        lidJob?.cancel()
        lidJob = null

        val session = activeSession
        val mode = currentMode
        val lid = activeLidLease
        val cfg = deviceConfig

        _state.value = SpeechState.Finalizing(text = latestText, activeLanguage = currentLanguage)

        if (mode is SpeechMode.Auto && !lidConfirmed && lid != null) {
            scope.launch {
                val pcm = capture.copyRange(0, capture.sizeBytes())
                val verdict = lidClassifier.classify(
                    loadedLid = lid,
                    pcm16 = pcm,
                    allowedLanguages = mode.allowedLanguages,
                    minSpeechMs = 500,
                    maxSpeechMs = cfg.maxLidSpeechMs,
                    minConfidenceOverride = 0.60f,
                )
                if (epoch != sessionEpoch) return@launch
                if (verdict != null) {
                    Log.d(
                        TAG,
                        "Final language verdict: lang=${verdict.language} p=${"%.2f".format(verdict.probability)} " +
                            "norm=${"%.2f".format(verdict.normalizedProbability)} sure=${verdict.isConfident} " +
                            "speech=${verdict.speechMs}ms in ${verdict.inferenceMs}ms [${verdict.scoresSummary}]",
                    )
                }
                if (verdict != null && verdict.isConfident) {
                    lastDetectedLanguage = verdict.language
                    if (!verdict.language.equals(currentLanguage, ignoreCase = true)) {
                        Log.d(TAG, "Final language switch $currentLanguage -> ${verdict.language}")
                        try {
                            startOrSwitchAsrSession(
                                epoch = epoch,
                                capture = capture,
                                langCode = verdict.language,
                                isAuto = true,
                                cfg = cfg,
                                finishImmediately = true,
                            )
                            return@launch
                        } catch (t: Throwable) {
                            Log.e(TAG, "Final language switch failed, finishing current session", t)
                        }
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
    fun onAppBackgrounded() {
        sessionEpoch++
        cleanupActiveHandles(wipeAudio = true)
        modelsManager.unloadAll()
        _state.value = SpeechState.Idle
        refreshMetrics()
    }

    /** Alias for [onAppBackgrounded]: cancels active recording, wipes PCM audio, and frees all native models. */
    fun release() {
        onAppBackgrounded()
    }

    /** Unloads all currently loaded native models immediately (cancelling any active session first). */
    fun unloadModelsNow() {
        if (isActive) {
            cancelListening()
        }
        modelsManager.unloadAll()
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
        cfg: DeviceSpeechConfig,
        finishImmediately: Boolean = false,
        explicitModelId: String? = null,
    ) {
        val spec = explicitModelId?.let { registry.manifest.specById(it) }
            ?: registry.manifest.asrSpecForLanguage(langCode)
            ?: return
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

        val baseLang = TinyAsrModelManifest.normalizeBaseLang(langCode)
        val effectiveLang = loaded.languages.firstOrNull {
            it.equals(langCode, ignoreCase = true)
        } ?: loaded.languages.firstOrNull {
            TinyAsrModelManifest.normalizeBaseLang(it) == baseLang
        } ?: langCode

        val bias = currentContextBias
        val session = TinyAsrSession(
            modelsManager = modelsManager,
            loadedModel = loaded,
            capture = capture,
            lang = effectiveLang,
            beam = beamWidthOverride ?: cfg.beamWidth,
            lowCpu = lowCpuOverride ?: cfg.lowCpu,
            contextTitle = bias?.title,
            contextDescription = bias?.description,
            contextCaption = bias?.caption,
            contextScore = bias?.score ?: 0f,
            onUpdate = { update ->
                scope.launch {
                    if (epoch != sessionEpoch) return@launch
                    latestText = update.fullText
                    latestStableLen = update.stableLength
                    val lang = update.activeLanguage ?: currentLanguage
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
            _state.value = SpeechState.Finalizing(text = latestText, activeLanguage = effectiveLang)
            session.requestFinish()
        } else {
            _state.value = SpeechState.Listening(
                text = latestText,
                stableLength = latestStableLen,
                level = latestLevel,
                activeLanguage = effectiveLang,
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
        cfg: DeviceSpeechConfig,
    ) {
        lidJob?.cancel()
        lidJob = scope.launch {
            var lastCheckedBytes = 0
            var nextStepIndex = 0
            var prevSpeechMs = 0
            var lastAnsweredSpeechMs = 0
            var lastConfidentLang: String? = null
            var consecutiveConfidentHits = 0

            while (isActive && epoch == sessionEpoch && !capture.isStopped()) {
                delay(LID_TICK_MS)
                if (epoch != sessionEpoch || capture.isStopped()) break

                val currentSize = capture.sizeBytes()
                if (currentSize - lastCheckedBytes < LID_MIN_NEW_BYTES) continue
                lastCheckedBytes = currentSize

                val pcm = capture.copyRange(0, currentSize)
                val speechMs = lidClassifier.measureSpeechMs(lid, pcm, maxSpeechMs = cfg.maxLidSpeechMs)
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
                    maxSpeechMs = cfg.maxLidSpeechMs,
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
                        "norm=${"%.2f".format(verdict.normalizedProbability)} sure=${verdict.isConfident} " +
                        "speech=${verdict.speechMs}ms in ${verdict.inferenceMs}ms [${verdict.scoresSummary}]",
                )

                if (verdict.isConfident) {
                    if (verdict.language == lastConfidentLang) {
                        consecutiveConfidentHits++
                    } else {
                        lastConfidentLang = verdict.language
                        consecutiveConfidentHits = 1
                    }

                    val effectiveConfidence = maxOf(verdict.probability, verdict.normalizedProbability)
                    if (verdict.language.equals(currentLanguage, ignoreCase = true)) {
                        lidConfirmed = true
                        lastDetectedLanguage = verdict.language
                    } else if (!lidConfirmed || effectiveConfidence >= TinyLidClassifier.SWITCH_CONFIRMED_THRESHOLD) {
                        lidConfirmed = true
                        lastDetectedLanguage = verdict.language
                        Log.d(TAG, "Auto-detect switching $currentLanguage -> ${verdict.language} and replaying audio")
                        try {
                            startOrSwitchAsrSession(
                                epoch = epoch,
                                capture = capture,
                                langCode = verdict.language,
                                isAuto = true,
                                cfg = cfg,
                            )
                        } catch (t: Throwable) {
                            Log.e(TAG, "Auto-detect model switch failed", t)
                        }
                    }

                    val stronglyLocked = (verdict.probability >= 0.85f && verdict.speechMs >= 2_000) ||
                        consecutiveConfidentHits >= 2 ||
                        verdict.speechMs >= cfg.maxLidSpeechMs
                    if (lidConfirmed && stronglyLocked) {
                        Log.d(TAG, "Auto-detect locked on $currentLanguage; stopping further language checks")
                        if (cfg.unloadLidAfterConfirm) {
                            releaseActiveLidLease()
                            modelsManager.unloadLidOnly()
                            refreshMetrics()
                        }
                        break
                    }
                } else if (verdict.speechMs >= cfg.maxLidSpeechMs) {
                    break
                }
            }
        }
    }

    private fun requestTransientAudioFocus(epoch: Int) {
        val am = audioManager ?: return
        abandonAudioFocus()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    scope.launch {
                        if (epoch == sessionEpoch && isActive) {
                            Log.d(TAG, "Audio focus lost ($focusChange); stopping dictation cleanly")
                            stopListening()
                        }
                    }
                }
            }
            .build()
        activeAudioFocusRequest = request
        runCatching { am.requestAudioFocus(request) }
    }

    private fun abandonAudioFocus() {
        val req = activeAudioFocusRequest ?: return
        activeAudioFocusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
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
                deviceConfig = deviceConfig,
            )
        }
        callback?.invoke(finalText.trim())
    }

    private fun releaseActiveLidLease() {
        activeLidLease?.let { lid ->
            modelsManager.releaseLid(lid)
        }
        activeLidLease = null
    }

    private fun cleanupActiveHandles(wipeAudio: Boolean) {
        startJob?.cancel()
        startJob = null
        lidJob?.cancel()
        lidJob = null

        activeSession?.cancel()
        activeSession = null

        releaseActiveLidLease()
        abandonAudioFocus()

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
                deviceConfig = deviceConfig,
            )
        }
    }

    companion object {
        private const val TAG = "TinyAsrController"
        private const val PREFS_NAME = "tinyasr_controller_prefs"
        private const val KEY_LAST_AUTO_LANG = "last_auto_lang"
        private const val LID_TICK_MS = 700L
        private const val LID_MIN_NEW_BYTES = 500 * PcmAudioCapture.BYTES_PER_MS
    }
}
