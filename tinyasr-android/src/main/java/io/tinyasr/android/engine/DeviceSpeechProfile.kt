package io.tinyasr.android.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import io.tinyasr.android.jni.TinyAsrNative

enum class DeviceSpeechTier {
    /** 5+ GB RAM with >= 3 big cores: full beam=4, lowCpu=false, 30 s warm cache. */
    High,

    /** ~4 GB RAM or <= 2 big cores: beam=2, lowCpu=true, 25 s warm cache. */
    Balanced,

    /** <= 3 GB RAM / Android Go: beam=2, lowCpu=true, 12 s warm cache, unload tinylid after confirm. */
    LowRam,
}

/**
 * Hardware-tuned inference configuration computed once per device and cached in SharedPreferences.
 */
data class DeviceSpeechConfig(
    val tier: DeviceSpeechTier,
    val totalRamMb: Long,
    val bigCores: Int,
    val isLowRamDevice: Boolean,
    val beamWidth: Int,
    val lowCpu: Boolean,
    val idleUnloadMs: Long,
    val maxLidSpeechMs: Int,
    val unloadLidAfterConfirm: Boolean,
)

/**
 * Evaluates device RAM and big-core topology once on first use and caches the resulting
 * [DeviceSpeechConfig] permanently (re-evaluating only if [Build.FINGERPRINT] changes).
 */
object DeviceSpeechProfile {
    private const val TAG = "DeviceSpeechProfile"
    private const val PREFS_NAME = "tinyasr_device_profile"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_TIER = "tier"
    private const val KEY_RAM_MB = "ram_mb"
    private const val KEY_BIG_CORES = "big_cores"
    private const val KEY_LOW_RAM = "low_ram"

    @Volatile
    private var cached: DeviceSpeechConfig? = null

    fun resolve(context: Context): DeviceSpeechConfig {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val currentFp = Build.FINGERPRINT ?: "unknown"
            val storedFp = prefs.getString(KEY_FINGERPRINT, null)
            val storedTier = prefs.getString(KEY_TIER, null)

            val config = if (storedFp == currentFp && storedTier != null) {
                val tier = runCatching { DeviceSpeechTier.valueOf(storedTier) }
                    .getOrDefault(DeviceSpeechTier.Balanced)
                val ramMb = prefs.getLong(KEY_RAM_MB, 4096L)
                val bigCores = prefs.getInt(KEY_BIG_CORES, 2)
                val lowRam = prefs.getBoolean(KEY_LOW_RAM, false)
                buildConfig(tier, ramMb, bigCores, lowRam).also {
                    Log.d(
                        TAG,
                        "Loaded cached profile: tier=${it.tier} ram=${it.totalRamMb}MB bigCores=${it.bigCores} " +
                            "beam=${if (it.beamWidth == 0) 4 else it.beamWidth} lowCpu=${it.lowCpu} idle=${it.idleUnloadMs}ms",
                    )
                }
            } else {
                val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(memInfo)
                val totalRamMb = memInfo.totalMem / (1024L * 1024L)
                val isLowRam = am?.isLowRamDevice == true
                val bigCores = runCatching {
                    TinyAsrNative.ensureLoaded()
                    TinyAsrNative.nativeBigCoreCount()
                }.getOrElse {
                    Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                }

                val tier = when {
                    isLowRam || totalRamMb in 1..2999 -> DeviceSpeechTier.LowRam
                    totalRamMb >= 5000 && bigCores >= 3 -> DeviceSpeechTier.High
                    else -> DeviceSpeechTier.Balanced
                }
                val detected = buildConfig(tier, totalRamMb, bigCores, isLowRam)
                prefs.edit()
                    .putString(KEY_FINGERPRINT, currentFp)
                    .putString(KEY_TIER, tier.name)
                    .putLong(KEY_RAM_MB, totalRamMb)
                    .putInt(KEY_BIG_CORES, bigCores)
                    .putBoolean(KEY_LOW_RAM, isLowRam)
                    .apply()
                Log.d(
                    TAG,
                    "Detected & cached device profile: tier=${detected.tier} ram=${detected.totalRamMb}MB " +
                        "bigCores=${detected.bigCores} lowRam=$isLowRam beam=${if (detected.beamWidth == 0) 4 else detected.beamWidth} " +
                        "lowCpu=${detected.lowCpu} idle=${detected.idleUnloadMs}ms maxLid=${detected.maxLidSpeechMs}ms",
                )
                detected
            }
            cached = config
            return config
        }
    }

    private fun buildConfig(
        tier: DeviceSpeechTier,
        totalRamMb: Long,
        bigCores: Int,
        isLowRam: Boolean,
    ): DeviceSpeechConfig = when (tier) {
        DeviceSpeechTier.High -> DeviceSpeechConfig(
            tier = tier,
            totalRamMb = totalRamMb,
            bigCores = bigCores,
            isLowRamDevice = isLowRam,
            beamWidth = 0,
            lowCpu = false,
            idleUnloadMs = TinyAsrModelsManager.DEFAULT_IDLE_UNLOAD_MS,
            maxLidSpeechMs = 10_000,
            unloadLidAfterConfirm = false,
        )
        DeviceSpeechTier.Balanced -> DeviceSpeechConfig(
            tier = tier,
            totalRamMb = totalRamMb,
            bigCores = bigCores,
            isLowRamDevice = isLowRam,
            beamWidth = 2,
            lowCpu = true,
            idleUnloadMs = 25_000L,
            maxLidSpeechMs = 8_000,
            unloadLidAfterConfirm = false,
        )
        DeviceSpeechTier.LowRam -> DeviceSpeechConfig(
            tier = tier,
            totalRamMb = totalRamMb,
            bigCores = bigCores,
            isLowRamDevice = isLowRam,
            beamWidth = 2,
            lowCpu = true,
            idleUnloadMs = 12_000L,
            maxLidSpeechMs = 5_000,
            unloadLidAfterConfirm = true,
        )
    }
}
