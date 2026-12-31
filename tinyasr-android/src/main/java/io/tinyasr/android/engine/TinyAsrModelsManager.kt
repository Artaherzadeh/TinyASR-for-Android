package io.tinyasr.android.engine

import android.os.SystemClock
import android.util.Log
import io.tinyasr.android.jni.TinyAsrNative
import io.tinyasr.android.jni.TinyLidNative
import io.tinyasr.android.model.TinyAsrModelRegistry
import io.tinyasr.android.model.TinyAsrModelSpec
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Ref-counted native handle lease for a loaded ASR model. */
class LoadedAsrModel internal constructor(
    val modelId: String,
    val handle: Long,
    val languages: List<String>,
    val chunkMs: Int,
    val loadTimeMs: Long,
)

/** Ref-counted native handle lease for a loaded language-identification model. */
class LoadedLidModel internal constructor(
    val handle: Long,
    val languages: List<String>,
    val loadTimeMs: Long,
)

/**
 * Owns native `tinyasr` and `tinylid` model lifecycles:
 * - Keeps at most **one** ASR model in memory at a time (unloads previous before loading next).
 * - Reference-counts active sessions so models are never freed while still in use.
 * - Automatically unloads idle models after [idleUnloadDelayMs] (default 30 seconds).
 * - Supports immediate full unload via [unloadAll] when the app is backgrounded or closed.
 */
class TinyAsrModelsManager(
    val registry: TinyAsrModelRegistry,
    private val idleUnloadDelayMs: Long = DEFAULT_IDLE_UNLOAD_MS,
) {
    private val loadMutex = Mutex()
    private val stateLock = Any()
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "TinyAsrIdleUnload").apply { isDaemon = true }
    }

    private var currentAsr: LoadedAsrModel? = null
    private var currentAsrUsers = 0
    private val retiredAsr = mutableMapOf<Long, Int>()

    private var currentLid: LoadedLidModel? = null
    private var currentLidUsers = 0
    private val retiredLid = mutableMapOf<Long, Int>()

    private var idleTask: ScheduledFuture<*>? = null

    @Volatile
    var lastAsrLoadMs: Long = 0L
        private set

    @Volatile
    var lastLidLoadMs: Long = 0L
        private set

    val loadedAsrModelId: String?
        get() = synchronized(stateLock) { currentAsr?.modelId }

    val isLidLoaded: Boolean
        get() = synchronized(stateLock) { currentLid != null }

    fun cancelIdleUnload() {
        synchronized(stateLock) {
            idleTask?.cancel(false)
            idleTask = null
        }
    }

    fun scheduleIdleUnload() {
        if (idleUnloadDelayMs <= 0L) return
        synchronized(stateLock) {
            idleTask?.cancel(false)
            if (currentAsr == null && currentLid == null) return
            idleTask = idleScheduler.schedule(
                {
                    Log.d(TAG, "Idle timeout (${idleUnloadDelayMs}ms) reached; unloading models")
                    unloadAll()
                },
                idleUnloadDelayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    suspend fun acquireAsr(
        spec: TinyAsrModelSpec,
        onPrepareProgress: (Long, Long) -> Unit = { _, _ -> },
    ): LoadedAsrModel = loadMutex.withLock {
        cancelIdleUnload()
        synchronized(stateLock) {
            val existing = currentAsr
            if (existing != null && existing.modelId == spec.id) {
                currentAsrUsers++
                return@withLock existing
            }
        }

        retireCurrentAsr()

        val vadSpec = registry.manifest.specById(registry.manifest.vadModelId)
            ?: throw IOException("VAD model spec missing from manifest")
        val vadFile = registry.ensureReady(vadSpec.id)
        val asrFile = registry.ensureReady(spec.id, onPrepareProgress)

        val loaded = withContext(Dispatchers.IO) {
            TinyAsrNative.ensureLoaded()
            val t0 = SystemClock.elapsedRealtime()
            val errOut = arrayOfNulls<String>(1)
            val handle = TinyAsrNative.nativeLoad(asrFile.absolutePath, vadFile.absolutePath, errOut)
            val loadMs = SystemClock.elapsedRealtime() - t0
            if (handle == 0L) {
                val reason = errOut[0] ?: "unknown native load error"
                Log.e(TAG, "tinyasr_load_file rejected ${spec.id}: $reason")
                asrFile.delete()
                throw IOException("Failed to load ASR model ${spec.id}: $reason")
            }
            val langs = TinyAsrNative.nativeLanguages(handle)?.toList().orEmpty()
            val chunkMs = TinyAsrNative.nativeChunkMs(handle)
            lastAsrLoadMs = loadMs
            Log.d(TAG, "Loaded ASR model '${spec.id}' ($langs, chunk=${chunkMs}ms) in ${loadMs}ms")
            LoadedAsrModel(
                modelId = spec.id,
                handle = handle,
                languages = langs,
                chunkMs = chunkMs,
                loadTimeMs = loadMs,
            )
        }

        synchronized(stateLock) {
            currentAsr = loaded
            currentAsrUsers = 1
        }
        loaded
    }

    fun releaseAsr(model: LoadedAsrModel) {
        var handleToFree = 0L
        synchronized(stateLock) {
            if (currentAsr?.handle == model.handle) {
                currentAsrUsers = (currentAsrUsers - 1).coerceAtLeast(0)
            } else {
                val remaining = (retiredAsr[model.handle] ?: 0) - 1
                if (remaining <= 0) {
                    retiredAsr.remove(model.handle)
                    handleToFree = model.handle
                } else {
                    retiredAsr[model.handle] = remaining
                }
            }
        }
        if (handleToFree != 0L) {
            TinyAsrNative.nativeFree(handleToFree)
        }
    }

    suspend fun acquireLid(threads: Int = 2): LoadedLidModel = loadMutex.withLock {
        cancelIdleUnload()
        synchronized(stateLock) {
            val existing = currentLid
            if (existing != null) {
                currentLidUsers++
                return@withLock existing
            }
        }

        val vadSpec = registry.manifest.specById(registry.manifest.vadModelId)
        val vadFile = vadSpec?.let { registry.ensureReady(it.id) }
        val lidSpec = registry.manifest.specById(registry.manifest.lidModelId)
            ?: throw IOException("tinylid spec missing from manifest")
        val lidFile = registry.ensureReady(lidSpec.id)

        val loaded = withContext(Dispatchers.IO) {
            TinyLidNative.ensureLoaded()
            val t0 = SystemClock.elapsedRealtime()
            val clampedThreads = threads.coerceIn(1, 2)
            val handle = TinyLidNative.nativeLoadFile(
                modelPath = lidFile.absolutePath,
                vadPath = vadFile?.absolutePath,
                threads = clampedThreads,
            )
            val loadMs = SystemClock.elapsedRealtime() - t0
            if (handle == 0L) {
                lidFile.delete()
                throw IOException("Failed to load tinylid model from ${lidFile.absolutePath}")
            }
            val langs = TinyLidNative.nativeLanguages(handle)?.toList().orEmpty()
            lastLidLoadMs = loadMs
            Log.d(
                TAG,
                "Loaded tinylid (${langs.size} classes, vad=${vadFile != null}, threads=$clampedThreads) in ${loadMs}ms",
            )
            LoadedLidModel(handle = handle, languages = langs, loadTimeMs = loadMs)
        }

        synchronized(stateLock) {
            currentLid = loaded
            currentLidUsers = 1
        }
        loaded
    }

    fun releaseLid(model: LoadedLidModel) {
        var handleToFree = 0L
        synchronized(stateLock) {
            if (currentLid?.handle == model.handle) {
                currentLidUsers = (currentLidUsers - 1).coerceAtLeast(0)
            } else {
                val remaining = (retiredLid[model.handle] ?: 0) - 1
                if (remaining <= 0) {
                    retiredLid.remove(model.handle)
                    handleToFree = model.handle
                } else {
                    retiredLid[model.handle] = remaining
                }
            }
        }
        if (handleToFree != 0L) {
            TinyLidNative.nativeFree(handleToFree)
        }
    }

    private fun retireCurrentAsr() {
        var handleToFree = 0L
        synchronized(stateLock) {
            val prev = currentAsr ?: return
            currentAsr = null
            if (currentAsrUsers == 0) {
                handleToFree = prev.handle
            } else {
                retiredAsr[prev.handle] = currentAsrUsers
            }
            currentAsrUsers = 0
        }
        if (handleToFree != 0L) {
            Log.d(TAG, "Freed previous ASR model handle")
            TinyAsrNative.nativeFree(handleToFree)
        }
    }

    private fun retireCurrentLid() {
        var handleToFree = 0L
        synchronized(stateLock) {
            val prev = currentLid ?: return
            currentLid = null
            if (currentLidUsers == 0) {
                handleToFree = prev.handle
            } else {
                retiredLid[prev.handle] = currentLidUsers
            }
            currentLidUsers = 0
        }
        if (handleToFree != 0L) {
            Log.d(TAG, "Freed tinylid model handle")
            TinyLidNative.nativeFree(handleToFree)
        }
    }

    fun unloadLidOnly() {
        retireCurrentLid()
    }

    fun unloadAll() {
        cancelIdleUnload()
        retireCurrentAsr()
        retireCurrentLid()
    }

    companion object {
        private const val TAG = "TinyAsrModelsManager"
        const val DEFAULT_IDLE_UNLOAD_MS = 30_000L
    }
}
