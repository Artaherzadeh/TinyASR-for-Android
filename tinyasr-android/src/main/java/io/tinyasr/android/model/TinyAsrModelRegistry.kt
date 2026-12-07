package io.tinyasr.android.model

import android.content.Context
import android.util.Log
import io.tinyasr.android.jni.TinyAsrNative
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Abstraction for acquiring an uncompressed model file onto local storage.
 * Swap [AssetModelSource] for [HttpCdnModelSource] without changing the recognizer.
 */
interface ModelSource {
    suspend fun acquire(
        spec: TinyAsrModelSpec,
        targetFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    )
}

/**
 * Extracts model files bundled in Android `assets/`.
 * Handles both raw uncompressed assets and gzip-compressed streams via magic-byte detection.
 */
class AssetModelSource(context: Context) : ModelSource {
    private val appContext = context.applicationContext

    override suspend fun acquire(
        spec: TinyAsrModelSpec,
        targetFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val candidates = buildList {
            val gz = spec.gzipAssetPath
            if (!gz.isNullOrBlank()) {
                val stripped = gz.removeSuffix(".gz")
                if (stripped != gz) add(stripped)
                add(gz)
            }
            add("tinyasr/${spec.fileName}")
        }.distinct()

        var opened: InputStream? = null
        var lastError: Exception? = null
        for (path in candidates) {
            try {
                opened = appContext.assets.open(path)
                break
            } catch (e: FileNotFoundException) {
                lastError = e
            }
        }
        val stream = opened ?: throw IOException(
            "Model ${spec.id} asset not found in $candidates",
            lastError,
        )
        stream.use { raw ->
            writeAtomicallyDetectingGzip(
                inputStream = raw,
                targetFile = targetFile,
                expectedSha256 = spec.sha256,
                totalExpectedBytes = spec.uncompressedBytes,
                onProgress = onProgress,
            )
        }
    }
}

/**
 * HTTPS / CDN model source: streams `.gz` or raw model files over HTTPS, optionally verifies SHA-256,
 * and atomically writes to [targetFile].
 */
class HttpCdnModelSource(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : ModelSource {
    override suspend fun acquire(
        spec: TinyAsrModelSpec,
        targetFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val urlStr = spec.downloadUrl
            ?: throw IOException("Model ${spec.id} has no downloadUrl configured")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code downloading ${spec.id} from $urlStr")
            }
            conn.inputStream.use { raw ->
                writeAtomicallyDetectingGzip(
                    inputStream = raw,
                    targetFile = targetFile,
                    expectedSha256 = spec.sha256,
                    totalExpectedBytes = spec.uncompressedBytes,
                    onProgress = onProgress,
                )
            }
        } finally {
            conn.disconnect()
        }
    }
}

class FallbackModelSource(
    private val primary: ModelSource,
    private val fallback: ModelSource,
) : ModelSource {
    override suspend fun acquire(
        spec: TinyAsrModelSpec,
        targetFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ) {
        try {
            primary.acquire(spec, targetFile, onProgress)
        } catch (e: Exception) {
            Log.w("TinyAsrRegistry", "Primary source failed for ${spec.id}, trying fallback: ${e.message}")
            fallback.acquire(spec, targetFile, onProgress)
        }
    }
}

/**
 * Manages extracted/downloaded model files in `filesDir/tinyasr/` with atomic installation,
 * library version checks, and clean deletion.
 */
class TinyAsrModelRegistry(
    context: Context,
    val manifest: TinyAsrModelManifest = TinyAsrModelManifest.allLanguages(),
    private val source: ModelSource = AssetModelSource(context),
    val storageDir: File = File(context.applicationContext.filesDir, "tinyasr"),
) {
    private val locks = HashMap<String, Mutex>()
    private val locksGuard = Any()

    private fun mutexFor(id: String): Mutex = synchronized(locksGuard) {
        locks.getOrPut(id) { Mutex() }
    }

    fun fileFor(spec: TinyAsrModelSpec): File = File(storageDir, spec.fileName)

    fun isInstalled(modelId: String): Boolean {
        val spec = manifest.specById(modelId) ?: return false
        val f = fileFor(spec)
        return f.isFile && f.length() > 0L
    }

    fun installedSizeBytes(modelId: String): Long {
        val spec = manifest.specById(modelId) ?: return 0L
        val f = fileFor(spec)
        return if (f.isFile) f.length() else 0L
    }

    fun totalInstalledBytes(): Long =
        manifest.models.sumOf { installedSizeBytes(it.id) }

    fun isCompatibleWithNativeLibrary(spec: TinyAsrModelSpec): Boolean {
        return try {
            TinyAsrNative.ensureLoaded()
            TinyAsrNative.nativeVersion() >= spec.minLibVersion
        } catch (_: Throwable) {
            true
        }
    }

    suspend fun ensureReady(
        modelId: String,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        val spec = manifest.specById(modelId)
            ?: throw IllegalArgumentException("Unknown model id: $modelId")
        if (!isCompatibleWithNativeLibrary(spec)) {
            throw IOException("Model ${spec.id} requires tinyasr version >= ${spec.minLibVersion}")
        }
        val target = fileFor(spec)
        if (target.isFile && target.length() > 0L) {
            return target
        }
        return mutexFor(modelId).withLock {
            if (target.isFile && target.length() > 0L) {
                return@withLock target
            }
            storageDir.mkdirs()
            source.acquire(spec, target, onProgress)
            target
        }
    }

    suspend fun deleteModel(modelId: String): Boolean = withContext(Dispatchers.IO) {
        val spec = manifest.specById(modelId) ?: return@withContext false
        mutexFor(modelId).withLock {
            val target = fileFor(spec)
            val part = File(target.parentFile, "${target.name}.part")
            part.delete()
            !target.exists() || target.delete()
        }
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        manifest.models.forEach { spec ->
            deleteModel(spec.id)
        }
    }
}

private fun writeAtomicallyDetectingGzip(
    inputStream: InputStream,
    targetFile: File,
    expectedSha256: String?,
    totalExpectedBytes: Long,
    onProgress: (Long, Long) -> Unit,
) {
    targetFile.parentFile?.mkdirs()
    val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
    if (partFile.exists()) partFile.delete()

    val digest = if (!expectedSha256.isNullOrBlank()) MessageDigest.getInstance("SHA-256") else null
    val baseStream: InputStream = if (digest != null) {
        DigestInputStream(BufferedInputStream(inputStream, 32 * 1024), digest)
    } else {
        BufferedInputStream(inputStream, 32 * 1024)
    }
    val pushback = PushbackInputStream(baseStream, 2)
    val header = ByteArray(2)
    val headerRead = pushback.read(header)
    if (headerRead > 0) {
        pushback.unread(header, 0, headerRead)
    }
    val isGzip = headerRead == 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()

    var written = 0L
    try {
        val decodedStream: InputStream = if (isGzip) GZIPInputStream(pushback, 32 * 1024) else pushback
        decodedStream.use { src ->
            BufferedOutputStream(FileOutputStream(partFile), 32 * 1024).use { out ->
                val buf = ByteArray(32 * 1024)
                var read: Int
                var lastReport = 0L
                while (src.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read)
                    written += read
                    if (written - lastReport >= 256 * 1024) {
                        lastReport = written
                        onProgress(written, totalExpectedBytes)
                    }
                }
                out.flush()
            }
        }
        if (digest != null && !expectedSha256.isNullOrBlank()) {
            val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(expectedSha256.trim(), ignoreCase = true)) {
                throw IOException("SHA-256 mismatch for ${targetFile.name}: expected $expectedSha256, got $actualHex")
            }
        }
        if (targetFile.exists() && !targetFile.delete()) {
            throw IOException("Could not replace existing model file ${targetFile.absolutePath}")
        }
        if (!partFile.renameTo(targetFile)) {
            throw IOException("Could not rename ${partFile.name} to ${targetFile.name}")
        }
        onProgress(written, totalExpectedBytes.coerceAtLeast(written))
    } catch (t: Throwable) {
        partFile.delete()
        throw t
    }
}
