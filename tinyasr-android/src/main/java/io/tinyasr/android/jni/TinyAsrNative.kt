package io.tinyasr.android.jni

internal object TinyAsrNative {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("tinyasr_android")
                loaded = true
            }
        }
    }

    @JvmStatic
    external fun nativeVersion(): Int

    @JvmStatic
    external fun nativeBigCoreCount(): Int

    @JvmStatic
    external fun nativePinFast()

    @JvmStatic
    external fun nativeLoad(asrPath: String, vadPath: String, errOut: Array<String?>?): Long

    @JvmStatic
    external fun nativeSetPara(modelsHandle: Long, paraPath: String?): Boolean

    @JvmStatic
    external fun nativeFree(modelsHandle: Long)

    @JvmStatic
    external fun nativeChunkMs(modelsHandle: Long): Int

    @JvmStatic
    external fun nativeLanguages(modelsHandle: Long): Array<String>?

    @JvmStatic
    external fun nativeSessionNew(
        modelsHandle: Long,
        lang: String,
        beam: Int,
        lowCpu: Boolean,
    ): Long

    @JvmStatic
    external fun nativeSessionSetContext(
        sessionHandle: Long,
        title: String?,
        description: String?,
        caption: String?,
        score: Float,
    )

    @JvmStatic
    external fun nativeSessionPushPcm16(
        sessionHandle: Long,
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray?

    @JvmStatic
    external fun nativeSessionFinish(sessionHandle: Long): ByteArray?

    @JvmStatic
    external fun nativeSessionLang(sessionHandle: Long): String?

    @JvmStatic
    external fun nativeSessionFree(sessionHandle: Long)
}
